"""Extract phone-frame teaching evidence only. No command transport."""
import argparse
import json
import math
from pathlib import Path
from zipfile import ZipFile
from capture_contract import read_capture


def check(ok, message):
    if not ok:
        raise ValueError(message)


def rotation(q):
    check(isinstance(q, list) and len(q) == 4 and
          all(type(x) in (int, float) and math.isfinite(x) for x in q)
          and abs(math.hypot(*q)-1) < 1e-4, "无效四元数")
    scale = math.copysign(math.hypot(*q), q[0])
    w, *xyz = [x/scale for x in q]
    n = math.hypot(*xyz)
    return dict(q_wxyz=[w, *xyz], axis_xyz=[x/n for x in xyz] if n else None,
                angle_deg=math.degrees(2*math.atan2(n, w)))


def wrist_target(feed, marker_ns):
    """World-frame goal includes all earlier clutches. Never extrapolate a missing goal."""
    marks=[r for r in feed if r["phase"]=="confirm" and r["event"]=="stop"
           and r.get("marker_ns")==marker_ns]
    if not marks: return None
    mark=max(marks,key=lambda r:r["received_ns"])
    if mark.get("stop_verified") is not True or mark.get("failure"): return None
    rows=[r for r in feed if r["sent_ns"]<=mark["sent_ns"]]
    starts=[r for r in rows if r["event"]=="start"]
    boots={r.get("boot") for r in starts}
    if (len(boots)!=1 or not next(iter(boots)) or len({r.get("source") for r in rows})!=1
            or not any(r["phase"]=="confirm" and r.get("gesture_id")==mark.get("gesture_id")
                       for r in starts)):
        return None
    holds=[r for r in starts if r["phase"]=="teach"]
    if not holds: return None
    key=max(holds,key=lambda r:r["sent_ns"]).get("gesture_id")
    hold=[r for r in rows if key and r.get("gesture_id")==key]
    if not any(r["event"]=="stop" and r.get("stop_verified") is True for r in hold): return None
    poses=[r for r in hold if r["event"]=="pose" and not r.get("failure") and r.get("goal")]
    if not poses or any(r.get("failure") for r in hold): return None
    latest=max(poses,key=lambda r:r["seq"])
    return dict(reference_frame="simulation_world_wxyz",source=mark["source"],
                gesture_id=key,seq=latest["seq"],marker_ns=marker_ns,
                cumulative_goal=rotation(latest["goal"]),actual_at_confirm=rotation(mark["actual"]),
                executable=False)


def convert(path):
    meta, result, rows, _, _, fields = read_capture(path)
    sid = meta["session"]
    field = fields[-1]
    header = dict(version=1, demonstration_id=sid, reference_frame=meta["frame"],
                  stop_reason=result.get("stop_reason","legacy"),
                  axis_snap=meta.get("axis_snap",{}).get("algorithm"),
                  source=field, rotation="active", handedness="right",
                  tool_mapping_verified=False, executable=False)
    target = None
    samples = []
    for seq, r in enumerate(rows):
        t, event = r["t_ns"], r["event"]
        pose = rotation(r[field])
        item = dict(seq=seq, t_ns=t, event=event, q_wxyz=r[field])
        for name in ("recording", "preview_held", "control_enabled"):
            item[name] = r.get(name)
            check(item[name] is None or type(item[name]) is bool, "状态字段类型不正确")
        samples.append(item)
        if event == "confirm":
            target = dict(seq=seq, t_ns=t, **pose)
    wrist=None
    if target:
        with ZipFile(path) as z:
            if {"feedback.jsonl","simulation.json"}<=set(z.namelist()):
                sim=json.loads(z.read("simulation.json"))
                check(sim["session_id"]==sid and sim["frame"]=="simulation_world_wxyz","仿真会话不匹配")
                if sim.get("pending_requests")==0 and not sim.get("omitted_rows"):
                    feed=list(map(json.loads,z.read("feedback.jsonl").splitlines()))
                    check(all(r["session"]==sid for r in feed),"反馈会话不匹配")
                    wrist=wrist_target(feed,rows[target["seq"]]["raw_timestamp_ns"])
    return dict(**header, samples=samples), dict(**header, confirmed=target is not None, target=target,
                                                  simulation_target=wrist)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="导出手机轨迹和确认目标，不连接仿真")
    parser.add_argument("zip", type=Path)
    parser.add_argument("--out", type=Path)
    args = parser.parse_args()
    track, target = convert(args.zip)
    folder = args.out or args.zip.with_suffix(".handoff")
    folder.mkdir(parents=True, exist_ok=False)
    for name, value in (("trajectory", track), ("target", target)):
        (folder/(name+".json")).write_text(json.dumps(value, ensure_ascii=False, allow_nan=False,
                                                     indent=2), encoding="utf-8")
    print(folder, "已确认" if target["confirmed"] else "未确认，请勿执行")
