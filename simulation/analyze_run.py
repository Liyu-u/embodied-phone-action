"""Check a returned Isaac run against its source bundle and report tool-relative motion."""
import argparse
import csv
import json
import math
from pathlib import Path
import sys
import tarfile
from bisect import bisect_left
from statistics import median
from types import SimpleNamespace

from ka_replay import IDENTITY, TRACKS, Plan, angle, normalized
sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "analysis"))
from compare_filters import crossing_times, jitter, p95


def relative(base, world):
    w, x, y, z = base
    a, b, c, d = world
    return normalized([w*a+x*b+y*c+z*d, w*b-x*a-y*d+z*c,
                       w*c+x*d-y*a-z*b, w*d-x*c+y*b-z*a])


def describe(root, case, row):
    track, mode = row["track"], row["mode"]
    if row["source_sha256"] != case["source_sha256"]:
        raise ValueError("Source archive mismatch")
    rec = dict(session=case["id"], track=track, mode=mode, status=row["status"],
               reason=row.get("reason", ""))
    try:
        plan = Plan(case, track, mode)
    except ValueError as exc:
        if rec["status"] == "REJECTED" and rec["reason"] == str(exc):
            return rec
        raise
    if row["status"] != "MEASURED":
        raise ValueError(rec)
    path = root / f'{case["id"]}-{track}' / "trace.csv"
    times, actual, errors, offsets = [0.], [IDENTITY], [], []
    with path.open(newline="") as stream:
        for i, sample in enumerate(csv.DictReader(stream), 1):
            def local(prefix):
                return relative(row["base_wxyz"], [float(sample[prefix+"_"+x]) for x in "wxyz"])
            t = float(sample["input_s"])
            sim = float(sample["simulation_s"])
            if (not sim > times[-1] or not math.isfinite(t) or abs(sim-i*row["dt_s"]) > .001
                    or abs(t - min(i*row["dt_s"], plan.duration)) > 1e-7):
                raise ValueError("Unexpected timing")
            right = bisect_left(plan.times, t)
            if (int(sample["seq_left"]) != plan.frames[right-1]["seq"]
                    or int(sample["seq_right"]) != plan.frames[right]["seq"]):
                raise ValueError("Input sequence mismatch")
            target, measured = local("target"), local("actual")
            if angle(target, plan.sample(t)) > 1e-5:
                raise ValueError("Requested rotation is inconsistent with the input")
            errors.append(angle(target, measured))
            offsets.append(1000*math.dist(row["start_xyz_m"], [float(sample[a+"_m"]) for a in "xyz"]))
            if not math.isclose(errors[-1], float(sample["angle_error_deg"]), abs_tol=1e-6):
                raise ValueError("Angular error mismatch")
            if not math.isfinite(offsets[-1]) or not math.isclose(
                    offsets[-1], float(sample["tcp_offset_mm"]), abs_tol=1e-6):
                raise ValueError("Position offset mismatch")
            times.append(sim)
            actual.append(measured)
    if (not errors or len(errors) != row["steps"] or t != plan.duration
            or abs(max(offsets)-row["max_offset_mm"]) > 1e-5
            or abs(max(errors)-row["max_error_deg"]) > 1e-5):
        raise ValueError("Incomplete or inconsistent run")
    rec.update(steps=len(errors), max_mm=max(offsets), peak_error_deg=max(errors),
               p95_error_deg=p95(errors), final_error_deg=errors[-1], end_from_start_deg=angle(actual[-1]))
    marker = case["markers"]
    if "confirm" not in marker:
        rec.update(jitter_deg=jitter(actual[1:]), peak_drift_deg=max(map(angle, actual)))
        return rec
    c = marker["confirm"]
    raw = plan.frames[c]["raw"]
    axis = max(range(1, 4), key=lambda i: abs(raw[i]))
    def signed(q):
        return math.degrees(2*math.atan2(q[axis]*math.copysign(1,q[0]), abs(q[0])))
    def index(n):
        return min(len(times)-1, bisect_left(times, plan.times[n]))
    ci = index(c)
    q = actual[ci]
    rec.update(axis="XYZ"[axis-1]+("+" if signed(raw)>0 else "-"),
               confirm_target_deg=signed(plan.frames[c][track]), confirm_actual_deg=signed(q),
               confirm_error_deg=angle(q, plan.frames[c][track]),
               off_axis_deg=math.degrees(2*math.asin(math.hypot(*(q[i] for i in range(1,4) if i!=axis)))),
               jitter_deg=jitter(actual[bisect_left(times,plan.times[c]-.8):ci+1]))
    if mode == "full" and "home" in marker:
        h = marker["home"]
        hi = index(h)
        rec["home_from_start_deg"] = angle(actual[hi])
        rec["home_error_deg"] = angle(actual[hi], plan.frames[h][track])
        src = SimpleNamespace(session_id=case["id"], ns=[f["ns"] for f in plan.frames],
                              raw=[f["raw"] for f in plan.frames], confirm=c, home=h)
        ref = crossing_times(src, list(map(angle, src.raw)))
        sim = SimpleNamespace(session_id=case["id"], ns=[t*1e9 for t in times],
                              raw={0:IDENTITY,ci:raw}, confirm=ci, home=hi)
        obs = crossing_times(sim, list(map(angle, actual)))
        for n, (a,b) in enumerate(zip(obs[1:],ref[1:])):
            rec[f"lag{n}_ms"] = a-b
    return rec


def compare(data, root):
    """Pair the same motion, direction and crossing threshold before differencing."""
    groups = {}
    for d in data:
        if d["status"] == "MEASURED":
            groups.setdefault(d["session"], {})[d["track"]] = d
    if not groups or set().union(*(set(g) for g in groups.values())) != set(TRACKS):
        return
    if any(set(g) != set(TRACKS) for g in groups.values()):
        raise ValueError("Incomplete set of paired tracks")
    paired = []
    for first, second in [("raw","filtered"), ("filtered","output"), ("raw","output")]:
        for session, tracks in groups.items():
            a, b = tracks[first], tracks[second]
            if a["steps"] != b["steps"]:
                raise ValueError("Unequal trial lengths")
            d = dict(session=session, before=first, after=second, axis=a.get("axis","static"),
                     jitter_change_deg=b["jitter_deg"]-a["jitter_deg"])
            if a["jitter_deg"]:
                d["jitter_reduction_pct"] = 100*(1-b["jitter_deg"]/a["jitter_deg"])
            if "axis" in a:
                d["off_axis_change_deg"] = b["off_axis_deg"]-a["off_axis_deg"]
            for i in range(6):
                k = f"lag{i}_ms"
                if k in a:
                    d[f"added_{k}"] = b[k]-a[k]
            paired.append(d)
        current = [d for d in paired if d["before"]==first and d["after"]==second]
        print(first, "->", second)
        for name in ("static", "dynamic"):
            group = [d for d in current if (d["axis"]=="static") == (name=="static")]
            reductions = [d["jitter_reduction_pct"] for d in group if "jitter_reduction_pct" in d]
            if reductions:
                print(name, "jitter reduction % median, improved/n", median(reductions),
                      sum(v>0 for v in reductions), len(reductions))
        added = [d[f"added_lag{i}_ms"] for d in current if "added_lag0_ms" in d for i in range(6)]
        if added:
            print("added ms n/median/p95", len(added), median(added), p95(added))
    with (root / "paired.csv").open("w", newline="", encoding="utf8") as stream:
        out = csv.DictWriter(stream, fieldnames=list(dict.fromkeys(k for d in paired for k in d)))
        out.writeheader()
        out.writerows(paired)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("bundle", type=Path)
    parser.add_argument("run", type=Path)
    args = parser.parse_args()
    with tarfile.open(args.bundle) as archive:
        cases = {c["id"]: c for c in json.load(archive.extractfile("sessions.json"))}
    rows = [json.loads(s) for s in (args.run / "results.jsonl").read_text().splitlines()]
    if not rows or len(set((r["session"],r["track"]) for r in rows)) != len(rows):
        raise ValueError("Empty or duplicate results")
    data = [describe(args.run, cases[r["session"]], r) for r in rows]
    with (args.run / "metrics.csv").open("w", newline="", encoding="utf8") as stream:
        out = csv.DictWriter(stream, fieldnames=list(dict.fromkeys(k for d in data for k in d)))
        out.writeheader()
        out.writerows(data)
    for track in sorted(set(d["track"] for d in data)):
        measured = [d for d in data if d["track"]==track and d["status"]=="MEASURED"]
        moving = [d for d in measured if "axis" in d]
        static = [d for d in measured if "peak_drift_deg" in d]
        lags = [d[f"lag{i}_ms"] for d in moving if "lag0_ms" in d for i in range(6)]
        print(track, "measured", len(measured), "dynamic", len(moving), "static", len(static))
        if measured:
            print("max mm", max(d["max_mm"] for d in measured), "peak err", max(d["peak_error_deg"] for d in measured))
        if moving:
            print("sign matches", sum(d["confirm_actual_deg"]*d["confirm_target_deg"]>0 for d in moving))
            for key in ("confirm_error_deg","off_axis_deg","jitter_deg","home_from_start_deg","home_error_deg","end_from_start_deg","p95_error_deg"):
                values = [d[key] for d in moving if key in d]
                if values:
                    print(key, "median/max", round(median(values),6), round(max(values),6))
        if static:
            print("static jitter", median(d["jitter_deg"] for d in static))
        if lags:
            print("lag ms n/median/p95", len(lags), median(lags), p95(lags))
    compare(data, args.run)


if __name__ == "__main__":
    main()
