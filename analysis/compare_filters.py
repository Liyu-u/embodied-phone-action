"""Replay the 21 P0 archives using only the Python standard library (3.10+)."""

import argparse
from bisect import bisect_left
import csv
from dataclasses import dataclass
from itertools import product
import json
import math
from pathlib import Path
import re
from statistics import mean, median, quantiles
import subprocess
import tempfile
from zipfile import ZipFile


@dataclass(frozen=True)
class Params:
    min_hz: float
    beta: float  # Hz per degree/second
    speed_hz: float


@dataclass
class Session:
    name: str
    trial: int
    session_id: str
    ns: list[int]
    raw: list[tuple]
    confirm: int | None
    home: int | None


def unit(q):
    norm = math.hypot(*q)
    if not math.isfinite(norm) or norm < 1e-8:
        raise ValueError("Invalid quaternion")
    return tuple(x / norm for x in q)


def align(a, b):
    if sum(x * y for x, y in zip(a, b)) < 0:
        return tuple(-x for x in b)
    return b


def distance(a, b):
    # Chord length retains tiny rotations even when the dot product rounds to 1.
    return math.degrees(4 * math.asin(min(1, math.dist(a, align(a, b)) / 2)))


def slerp(a, b, weight):
    b = align(a, b)
    theta = 2 * math.asin(min(1, math.dist(a, b) / 2))
    if theta < 1e-6:
        left, right = 1 - weight, weight
    else:
        left = math.sin((1 - weight) * theta) / math.sin(theta)
        right = math.sin(weight * theta) / math.sin(theta)
    return unit([left * x + right * y for x, y in zip(a, b)])


def alpha(hz, dt):
    k = math.tau * hz * dt
    return k / (1 + k)


def replay(session, params):
    if params is None:
        return session.raw
    output = [session.raw[0]]
    speed = 0.0
    for i in range(1, len(session.raw)):
        dt = (session.ns[i] - session.ns[i - 1]) * 1e-9
        current = session.raw[i]
        if dt >= 0.2:
            speed = 0.0
            output.append(current)
            continue
        instant = distance(session.raw[i - 1], current) / dt
        speed += alpha(params.speed_hz, dt) * (instant - speed)
        cutoff = params.min_hz + params.beta * speed
        output.append(slerp(output[-1], current, alpha(cutoff, dt)))
    return output


def load(path):
    with ZipFile(path) as archive:
        meta = json.loads(archive.read("meta.json"))
        rows = list(map(json.loads, archive.read("frames.jsonl").splitlines()))
        result = json.loads(archive.read("result.json"))
    if meta["capture_mode"] != "sensor_events" or meta["quaternion_order"] != "wxyz":
        raise ValueError(f"{path}: expected sensor events in wxyz order")
    ns, poses, markers = [], [], {}
    for i, row in enumerate(rows):
        event = row["event"]
        t = row["raw_timestamp_ns"]
        q = row["q_wxyz"]
        if row["session"] != meta["session"] or row["seq"] != i or len(q) != 4:
            raise ValueError(f"{path}: invalid frame {i}")
        if not abs(math.hypot(*q) - 1) < 1e-4:
            raise ValueError(f"{path}: invalid rotation at {i}")
        if event in ("calibrate", "sample"):
            if (i == 0) != (event == "calibrate") or (ns and t <= ns[-1]):
                raise ValueError(f"{path}: invalid calibration or timestamp at {i}")
            ns.append(t)
            poses.append(align(poses[-1], unit(q)) if poses else unit(q))
        else:
            if event in markers or ns[-1] != t or distance(poses[-1], unit(q)) > 1e-5:
                raise ValueError(f"{path}: unexpected marker at {i}")
            markers[event] = len(ns) - 1
    if result["sample_count"] != len(poses) - 1 or markers.get("stop") != len(ns) - 1:
        raise ValueError(f"{path}: incomplete session")
    trial = int(re.search(r"第(\d+)次", path.stem)[1])
    name = "static"
    if "动态" in path.stem:
        axis, sign = re.search(r"([XYZ])轴([正负])向", path.stem).groups()
        name = axis + ("+" if sign == "正" else "-")
        if not 0 < markers["confirm"] < markers["home"]:
            raise ValueError(f"{path}: invalid markers")
    elif "静止" not in path.stem or "confirm" in markers:
        raise ValueError(f"{path}: unexpected trial")
    return Session(name, trial, meta["session"], ns, poses, markers.get("confirm"), markers.get("home"))


def load_all(folder):
    sessions = [load(path) for path in sorted(folder.glob("P0*.zip"))]
    keys = {(s.name, s.trial) for s in sessions}
    expected = set(product(("static", "X+", "X-", "Y+", "Y-", "Z+", "Z-"), (1, 2, 3)))
    if keys != expected or len(sessions) != 21 or len({s.session_id for s in sessions}) != 21:
        raise ValueError("Expected three distinct trials per P0 condition")
    return sessions


def jitter(poses):
    # Centered mean is an offline measurement only. All replay filters are causal.
    residuals = []
    for i in range(5, len(poses) - 5):
        center = unit([sum(col) for col in zip(*poses[i - 5:i + 6])])
        residuals.append(distance(poses[i], center))
    return math.sqrt(mean(x * x for x in residuals))


def crossing_times(s, angles):
    target = distance(s.raw[0], s.raw[s.confirm])
    times = []
    for start, end, direction in ((0, s.confirm, 1), (s.confirm, s.home, -1)):
        # Outgoing 10% is a separate slow-start diagnostic, excluded from tuning.
        levels = (0.10, 0.25, 0.50, 0.75) if direction == 1 else (0.25, 0.50, 0.75)
        for fraction in levels:
            level = fraction * target
            for i in range(start + 1, end + 1):
                a, b = angles[i - 1], angles[i]
                if direction * (a - level) < 0 <= direction * (b - level):
                    t = (s.ns[i - 1] - s.ns[0]) + (s.ns[i] - s.ns[i - 1]) * (level - a) / (b - a)
                    times.append(t * 1e-6)
                    break
            else:
                raise ValueError(f"{s.session_id}: missing crossing at {level}")
    return times


def measure(s, poses):
    angles = [distance(s.raw[0], q) for q in poses]
    if s.confirm is None:
        return dict(jitter_deg=jitter(poses[1:]), drift_max_deg=max(angles),
                    drift_end_deg=angles[-1])
    start = bisect_left(s.ns, s.ns[s.confirm] - 800_000_000)
    times = crossing_times(s, angles)
    return dict(jitter_deg=jitter(poses[start:s.confirm + 1]),
                peak_deg=max(angles[:s.confirm + 1]),
                confirm_deg=angles[s.confirm], home_deg=angles[s.home],
                confirm_delta_deg=distance(poses[s.confirm], s.raw[s.confirm]),
                start_time=times[0], crossings=times[1:])


def p95(values):
    return quantiles(values, n=100, method="inclusive")[94]


def summarize(rows, raw):
    dynamic = [i for i, r in enumerate(raw) if "crossings" in r]
    static = [i for i, r in enumerate(raw) if "crossings" not in r]
    delays = [b - a for i in dynamic
              for a, b in zip(raw[i]["crossings"], rows[i]["crossings"])]
    changes = [rows[i]["confirm_delta_deg"] for i in dynamic]
    losses = [raw[i]["peak_deg"] - rows[i]["peak_deg"] for i in dynamic]
    starts = [rows[i]["start_time"] - raw[i]["start_time"] for i in dynamic]

    def gain(indices):
        return median(100 * (1 - rows[i]["jitter_deg"] / raw[i]["jitter_deg"]) for i in indices)

    return dict(hold_gain_pct=gain(dynamic), static_gain_pct=gain(static),
                lag_ms=median(delays), lag_p95_ms=p95(delays), lag_max_ms=max(delays),
                confirm_med_deg=median(changes), confirm_max_deg=max(changes),
                peak_loss_med_deg=median(losses), peak_loss_max_deg=max(losses),
                start10_ms=median(starts), start10_p95_ms=p95(starts))


def evaluate(sessions, params):
    return [measure(s, replay(s, params)) for s in sessions]


def select(sessions):
    baseline = evaluate(sessions, None)
    grid = product((0.5, 1, 1.5, 2, 2.5, 3), (0.1, 0.25, 0.5, 0.75, 1, 1.5, 2), (1, 2, 4))
    results = []
    for values in grid:
        params = Params(*values)
        metrics = summarize(evaluate(sessions, params), baseline)
        ok = (metrics["lag_p95_ms"] <= 50 and metrics["confirm_max_deg"] <= 0.25
              and metrics["peak_loss_max_deg"] <= 0.5)
        results.append(dict(**vars(params), **metrics, eligible=ok))
    eligible = [r for r in results if r["eligible"]]
    if not eligible:
        raise ValueError("No setting met the P0 screening criteria")
    best = max(eligible, key=lambda r: r["hold_gain_pct"])
    print(f"Grid: {len(eligible)}/{len(results)} passed")
    return Params(best["min_hz"], best["beta"], best["speed_hz"]), results


def write_csv(path, rows):
    with path.open("w", newline="", encoding="utf-8") as f:
        fields = list(dict.fromkeys(k for row in rows for k in row))
        writer = csv.DictWriter(f, fields, lineterminator="\n")
        writer.writeheader()
        for row in rows:
            writer.writerow({k: round(v, 9) if isinstance(v, float) else v for k, v in row.items()})


def run_java(lines, *options):
    folder = Path(__file__).resolve().parent
    source = folder.parent / "android/mobile/src/main/java/lab/motion"
    with tempfile.TemporaryDirectory() as classes:
        subprocess.run(["javac", "-encoding", "UTF-8", "-d", classes,
                        source / "OneEuroQuaternionFilter.java", source / "AxisSnapController.java",
                        folder / "ReplayFilter.java"], check=True)
        result = subprocess.run(["java", "-cp", classes, "lab.motion.ReplayFilter", *options],
                                input="\n".join(lines), text=True, stdout=subprocess.PIPE, check=True)
    return result.stdout.splitlines()


def verify_java(sessions, params):
    lines, expected = [], []
    for s in sessions:
        lines.append(str(s.ns[0]))
        lines.extend(f"{t} " + " ".join(map(str, q)) for t, q in zip(s.ns[1:], s.raw[1:]))
        expected.extend(replay(s, params)[1:])
    actual = [unit(tuple(map(float, line.split()))) for line in run_java(lines)]
    errors = [distance(a, b) for a, b in zip(actual, expected, strict=True)]
    print(f"Java vs Python: {len(errors)} samples, max {max(errors):.9f} deg")
    if max(errors) > 1e-5:
        raise ValueError("Android filter diverges from the offline selection")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("data", type=Path, help="Directory containing the original 21 P0 ZIPs")
    parser.add_argument("--out", type=Path, help="Write grid, summary and per-trial CSV files")
    parser.add_argument("--verify-java", action="store_true", help="Compare the Android implementation (JDK 17)")
    parser.add_argument("--report",action="store_true",help="Analyze exported ZIP files without retuning")
    args = parser.parse_args()
    if args.report:
        from experiment_report import generate
        generate([args.data],args.out or Path("report"))
        return
    sessions = load_all(args.data)
    print(len(sessions), "sessions,", sum(len(s.ns) - 1 for s in sessions), "samples")
    tuning = [s for s in sessions if s.trial < 3]
    best, grid = select(tuning)
    print("Selected:", best)
    if args.verify_java:
        verify_java(sessions, best)
    methods = {"raw": None, "fixed_2": Params(2, 0, 1), "fixed_3.5": Params(3.5, 0, 1),
               "one_euro": best}
    summaries, details = [], []
    for split, group in (("tune", tuning), ("check", [s for s in sessions if s.trial == 3]),
                         ("all", sessions)):
        raw = evaluate(group, None)
        for method, params in methods.items():
            rows = evaluate(group, params) if params else raw
            metrics = summarize(rows, raw)
            summaries.append(dict(split=split, method=method, **metrics))
            print(split, method, " ".join(f"{k}={v:.4f}" for k, v in metrics.items()))
            if split != "all":
                continue
            for s, base, row in zip(group, raw, rows):
                detail = dict(condition=s.name, trial=s.trial, session=s.session_id,
                              samples=len(s.ns) - 1, method=method,
                              gain_pct=100 * (1 - row["jitter_deg"] / base["jitter_deg"]))
                if "crossings" in row:
                    detail["out10_ms"] = row["start_time"] - base["start_time"]
                    detail["peak_loss_deg"] = base["peak_deg"] - row["peak_deg"]
                    for label, a, b in zip(("out25", "out50", "out75", "back25", "back50", "back75"),
                                           base["crossings"], row["crossings"]):
                        detail[label + "_ms"] = b - a
                detail.update({k: v for k, v in row.items() if k not in ("crossings", "start_time")})
                details.append(detail)
    if args.out:
        args.out.mkdir(parents=True, exist_ok=True)
        for name, rows in (("grid", grid), ("summary", summaries), ("trials", details)):
            write_csv(args.out / (name + ".csv"), rows)


if __name__ == "__main__":
    main()
