"""Check three rapid multi-axis ZIPs and replay the Android snap controller on all 24 trials."""

import argparse
import json
import math
from pathlib import Path
from statistics import median
from zipfile import ZipFile

from compare_filters import (Params, Session, distance, load_all, p95, replay,
                             run_java, unit, write_csv)


IDENTITY = (1, 0, 0, 0)
FAST = ("204630", "204743", "204830")


def relative(start, current):
    w, x, y, z = start
    a, b, c, d = current
    return unit((w*a + x*b + y*c + z*d, w*b - x*a - y*d + z*c,
                 w*c + x*d - y*a - z*b, w*d - x*c + y*b - z*a))


def load_fast(folder, stamp):
    path = folder / f"ka-motion-20261221-{stamp}.zip"
    with ZipFile(path) as z:
        if z.testzip() is not None:
            raise ValueError(f"{path}: CRC failure")
        meta = json.loads(z.read("meta.json"))
        rows = list(map(json.loads, z.read("frames.jsonl").splitlines()))
        result = json.loads(z.read("result.json"))
    n = result["sample_count"]
    if (meta["capture_mode"] != "sensor_events" or meta["quaternion_order"] != "wxyz"
            or meta["frame"] != "phone_calibrated" or meta["session"] != result["session"]
            or result["event_count"] != len(rows) or result["confirm_present"] or result["home_marked"]
            or [r["event"] for r in rows] != ["calibrate"] + ["sample"] * n + ["stop"]):
        raise ValueError(f"{path}: unexpected event structure")
    ns = [r["raw_timestamp_ns"] for r in rows[:-1]]
    for i, r in enumerate(rows):
        if (r["seq"] != i or r["session"] != meta["session"] or r["frame"] != meta["frame"]
                or r["raw_timestamp_ns"] - ns[0] != r["t_ns"]
                or r["enabled"] != (r["event"] == "sample")):
            raise ValueError(f"{path}: bad event {i}")
        for k in ("q_raw_wxyz", "q_wxyz", "q_filtered_wxyz"):
            q = r[k]
            if len(q) != 4 or not abs(math.hypot(*q) - 1) < 1e-5:
                raise ValueError(f"{path}: invalid {k} at {i}")
    intervals = [(b-a) / 1e6 for a, b in zip(ns, ns[1:])]
    if min(intervals) <= 0 or max(intervals) > 1.5 * median(intervals):
        raise ValueError(f"{path}: discontinuous timestamps")
    raw = [unit(r["q_wxyz"]) for r in rows[:-1]]
    filtered = [unit(r["q_filtered_wxyz"]) for r in rows[:-1]]
    s = Session(stamp, 0, meta["session"], ns, raw, None, None)
    cfg = meta["pose_filter"]
    if cfg["algorithm"] != "one_euro_slerp_v1":
        raise ValueError(f"{path}: unsupported filter")
    params = Params(cfg["min_cutoff_hz"], cfg["beta_hz_per_deg_s"], cfg["speed_cutoff_hz"])
    first = rows[0]["q_raw_wxyz"]
    rel_error = max(distance(unit(r["q_wxyz"]), relative(first, r["q_raw_wxyz"])) for r in rows)
    filter_error = max(map(distance, replay(s, params), filtered))
    if max(rel_error, filter_error) > 0.0001:
        raise ValueError(f"{path}: raw/relative/filtered tracks disagree")
    speeds = [distance(a, b) * 1000 / dt for a, b, dt in zip(raw, raw[1:], intervals)]
    angles = [distance(IDENTITY, q) for q in raw[1:]]
    return s, filtered, dict(duration_s=(ns[-1]-ns[1])/1e9, interval_ms=median(intervals),
                             max_interval_ms=max(intervals), quality_min=min(r["quality"] for r in rows),
                             relative_error_deg=rel_error, filter_error_deg=filter_error,
                             max_angle_deg=max(angles), over45=sum(a > 45 for a in angles),
                             speed_median_dps=median(speeds), speed_p95_dps=p95(speeds),
                             speed_max_dps=max(speeds))


def swing(q, axis):
    return math.degrees(2 * math.asin(min(1, math.hypot(*(q[i] for i in (1, 2, 3) if i != axis)))))


def twist(q, axis):
    return math.degrees(2 * math.atan2(q[axis], q[0]))


def naive(q):
    # Instantaneous projection baseline, without dwell, speed or range protection.
    return distance(IDENTITY, q) >= 2 and max(map(abs, q[1:])) >= 0.98 * math.hypot(*q[1:])


def measure(s, lines):
    before, after, states, weights = [], [], [], []
    for line in lines:
        parts = line.split()
        before.append(unit(tuple(map(float, parts[:4]))))
        after.append(unit(tuple(map(float, parts[4:8]))))
        states.append(parts[8])
        weights.append(float(parts[9]))
    changes = list(map(distance, before, after))
    result = dict(condition=s.name, trial=s.trial, session=s.session_id, samples=len(lines),
                  naive_frames=sum(map(naive, before)), snap_frames=sum(w > 0 for w in weights),
                  max_change_deg=max(changes))
    if s.confirm is not None:
        axis = " XYZ".index(s.name[0])
        i = s.confirm - 1  # calibration has no output row
        result.update(confirm_state=states[i], confirm_weight=weights[i],
                      swing_before_deg=swing(before[i], axis), swing_after_deg=swing(after[i], axis),
                      twist_before_deg=twist(before[i], axis), twist_after_deg=twist(after[i], axis),
                      wrong_axis_frames=sum(x not in ("free", s.name[0]) for x in states))
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("data", type=Path)
    parser.add_argument("--out", type=Path)
    args = parser.parse_args()
    cases = [load_fast(args.data, stamp) for stamp in FAST]
    cases.extend((s, None, {}) for s in load_all(args.data))
    requests = []
    for s, stored, _ in cases:
        requests.append(str(s.ns[0]))
        track = stored if stored is not None else s.raw
        suffix = " filtered" if stored is not None else ""
        requests.extend(f"{t} " + " ".join(map(str, q)) + suffix for t, q in zip(s.ns[1:], track[1:]))
    outputs = run_java(requests, "--snap")
    if len(outputs) != len(requests) - len(cases):
        raise ValueError("JVM replay length mismatch")
    rows = []
    offset = 0
    for s, _, checks in cases:
        end = offset + len(s.ns) - 1
        row = measure(s, outputs[offset:end])
        rows.append({**row, **checks})
        offset = end
    dynamic = [r for r in rows if "confirm_state" in r]
    protected = [r for r in rows if "confirm_state" not in r]
    for row in rows[:len(FAST)]:
        print(row)
    print("Single-axis confirmations:", sum(r["confirm_state"] == r["condition"][0] for r in dynamic),
          "/", len(dynamic))
    print("Median swing (deg):", median(r["swing_before_deg"] for r in dynamic), "->",
          median(r["swing_after_deg"] for r in dynamic))
    print("Max twist change (deg):", max(abs(r["twist_before_deg"] - r["twist_after_deg"]) for r in dynamic))
    if args.out:
        args.out.parent.mkdir(parents=True, exist_ok=True)
        write_csv(args.out, rows)
    if any(r["snap_frames"] or r["max_change_deg"] > 1e-6 for r in protected):
        raise ValueError("Rapid compound or static motion modified")
    if any(r["wrong_axis_frames"] or r["swing_after_deg"] > r["swing_before_deg"] + 1e-5
           or abs(r["twist_before_deg"] - r["twist_after_deg"]) > 1e-4 for r in dynamic):
        raise ValueError("Unexpected single-axis correction")


if __name__ == "__main__":
    main()
