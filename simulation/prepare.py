"""Build a self-contained replay bundle from the phone recordings and the main project's driver."""

import argparse
from hashlib import sha256
import io
import json
import math
from pathlib import Path
import sys
import tarfile
from zipfile import ZipFile

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / "analysis"))
from compare_filters import run_java, unit
from ka_replay import check, stats


def decode_archive(path):
    with ZipFile(path) as archive:
        meta = json.loads(archive.read("meta.json"))
        result = json.loads(archive.read("result.json"))
        rows = list(map(json.loads, archive.read("frames.jsonl").splitlines()))
    if (meta["capture_mode"] != "sensor_events" or meta["quaternion_order"] != "wxyz"
            or meta["frame"] != "phone_calibrated" or meta["rotation"] != "active"
            or meta["handedness"] != "right" or meta["v"] != 1):
        raise ValueError(f"{path.name}: unsupported coordinate convention")
    if (result["session"] != meta["session"] or len(rows) != result["event_count"]
            or rows[0]["event"] != "calibrate" or rows[-1]["event"] != "stop"):
        raise ValueError(f"{path.name}: incomplete session")
    fields = ["q_wxyz"]
    for field in ("q_filtered_wxyz", "q_output_wxyz"):
        if any(field in row for row in rows):
            fields.append(field)
    if fields[-1] == "q_output_wxyz" and len(fields) != 3:
        raise ValueError("Missing intermediate filtered poses")
    frames = []
    markers = {}
    for i, r in enumerate(rows):
        event = r["event"]
        ns = r["t_ns"]
        if (r["session"] != meta["session"] or r["seq"] != i or r["frame"] != meta["frame"]
                or r["raw_timestamp_ns"] - rows[0]["raw_timestamp_ns"] != ns):
            raise ValueError(f"{path.name}: inconsistent event {i}")
        for key in fields:
            q = r[key]
            if len(q) != 4 or not abs(math.hypot(*q) - 1) < 1e-4:
                raise ValueError(f"{path.name}: invalid pose at {i}")
        if i == 0 or event == "sample":
            if event == "sample" and not r["enabled"]:
                raise ValueError(f"{path.name}: disabled sample {i}")
            frames.append(dict(ns=ns, seq=i, raw=r["q_wxyz"]))
            if "q_filtered_wxyz" in fields:
                frames[-1]["filtered"] = r["q_filtered_wxyz"]
            if "q_output_wxyz" in fields:
                frames[-1].update(output=r["q_output_wxyz"], snap=r["snap_state"])
        elif event in ("confirm", "home", "stop"):
            if ns != frames[-1]["ns"] or any(r[k] != rows[i-1][k] for k in fields):
                raise ValueError(f"{path.name}: marker not tied to a sensor sample at {i}")
            if event == "stop" and (i != len(rows)-1 or r["enabled"]):
                raise ValueError(f"{path.name}: invalid stop")
            markers[event] = len(frames)-1
            if event == "confirm":
                confirm_seq = i
        else:
            raise ValueError(f"{path.name}: unexpected event {event}")
    if (len(frames) - 1 != result["sample_count"] or ("confirm" in markers) != result["confirm_present"]
            or ("home" in markers) != result["home_marked"]):
        raise ValueError(f"{path.name}: mismatched summary")
    if "confirm" in markers:
        for k in fields:
            if result["confirm_seq"] != confirm_seq or result["confirm_" + k] != rows[confirm_seq][k]:
                raise ValueError(f"{path.name}: inconsistent confirmation")
    return dict(id=meta["session"], source_sha256=sha256(path.read_bytes()).hexdigest(),
                origin=("raw", "filtered", "output")[len(fields)-1], markers=markers, frames=frames)


def complete_tracks(cases):
    # Use branch Java code only for tracks absent from an earlier archive.
    requests, pending = [], []
    for case in cases:
        if case["origin"] == "output":
            continue
        frames = case["frames"]
        frames[0].update(filtered=[1, 0, 0, 0], output=[1, 0, 0, 0], snap="free")
        requests.append("0")
        for frame in frames[1:]:
            q = frame[case["origin"]]
            suffix = " filtered" if case["origin"] == "filtered" else ""
            requests.append(str(frame["ns"]) + " " + " ".join(map(str, q)) + suffix)
            pending.append(frame)
    if pending:
        for frame, line in zip(pending, run_java(requests, "--snap"), strict=True):
            values = line.split()
            frame.setdefault("filtered", list(unit(tuple(map(float, values[:4])))))
            frame["output"] = list(unit(tuple(map(float, values[4:8]))))
            frame["snap"] = values[8]


def package(data, main, out):
    cases = [decode_archive(p) for p in sorted(data.glob("*.zip"))]
    if not cases or len({c["id"] for c in cases}) != len(cases):
        raise ValueError("No sessions or duplicate session IDs")
    complete_tracks(cases)
    summary = []
    for case in cases:
        check(case)
        summary.append(stats(case))
    out.mkdir(parents=True, exist_ok=True)
    files = {"ka_replay.py": HERE / "ka_replay.py", "run_isaac.py": HERE / "run_isaac.py",
             "run_server.sh": HERE / "run_server.sh",
             "motion.py": main / "motion.py", "modules/__init__.py": main / "modules/__init__.py",
             "modules/executor/__init__.py": main / "modules/executor/__init__.py",
             "modules/executor/isaac_driver.py": main / "modules/executor/isaac_driver.py"}
    payloads = {name: path.read_bytes() for name, path in files.items()}
    payloads["run_server.sh"] = payloads["run_server.sh"].replace(b"\r\n", b"\n")
    java = HERE.parent / "android/mobile/src/main/java/lab/motion"
    local = [java / "OneEuroQuaternionFilter.java", java / "AxisSnapController.java",
             HERE.parent / "analysis/ReplayFilter.java", HERE.parent / "analysis/compare_filters.py",
             HERE / "prepare.py"]
    payloads["source-hashes.json"] = json.dumps(
        {p.name: sha256(p.read_bytes()).hexdigest() for p in local}, indent=2).encode()
    payloads["sessions.json"] = json.dumps(cases, separators=(",", ":"), allow_nan=False).encode()
    payloads["SHA256SUMS"] = "".join(f"{sha256(v).hexdigest()}  {k}\n" for k, v in payloads.items()).encode()
    with tarfile.open(out / "ka-franka.tar.gz", "w:gz") as archive:
        for key, content in payloads.items():
            item = tarfile.TarInfo(key)
            item.size = len(content)
            archive.addfile(item, io.BytesIO(content))
    (out / "preflight.json").write_text(json.dumps(summary, indent=2), encoding="utf-8")
    print(len(cases), "sessions,", sum(r["samples"] for r in summary), "samples,",
          sum(r["eligible"] for r in summary), "full replays within angle limit")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("data", type=Path)
    parser.add_argument("main", type=Path)
    parser.add_argument("out", type=Path)
    args = parser.parse_args()
    package(args.data, args.main, args.out)
