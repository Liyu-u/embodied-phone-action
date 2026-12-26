"""Formal phone archive contract. Keep identical in both standalone repositories."""
import json
import math
from zipfile import ZipFile


def read_capture(path):
    try:
        with ZipFile(path) as archive:
            if len(set(archive.namelist())) != len(archive.namelist()):
                raise ValueError("Duplicate ZIP entry")
            def read(name):
                if archive.getinfo(name).file_size > 64*1024*1024:
                    raise ValueError("Oversized session member")
                return archive.read(name)
            meta = json.loads(read("meta.json"))
            result = json.loads(read("result.json"))
            rows = list(map(json.loads, read("frames.jsonl").splitlines()))
        frames, markers, fields = validate(meta,result,rows)
        return meta, result, rows, frames, markers, fields
    except (IndexError, KeyError, TypeError, AttributeError, OverflowError) as exc:
        raise ValueError("Malformed session") from exc


def validate(meta,result,rows):
    if not meta["session"] or len(rows)<3 or result.get("status")!="exported":
        raise ValueError("Incomplete archive")
    flags = {"stop_reason","capture_complete","interrupted","recovered","last_valid_sample_ns"}
    if meta.get("capture_contract",1) not in (1,2):
        raise ValueError("Unknown archive contract")
    if (meta.get("capture_contract")==2 or flags.intersection(result)) and not (
            result["stop_reason"] in ("manual","export","duration_limit")
            and result["capture_complete"] is True and result["interrupted"] is False
            and result["recovered"] is False and result["last_valid_sample_ns"]==rows[-1]["t_ns"]):
        raise ValueError("Interrupted or inconsistent capture")
    if (meta["capture_mode"] != "sensor_events" or meta["quaternion_order"] != "wxyz"
            or meta["frame"] != "phone_calibrated" or meta["rotation"] != "active"
            or meta["handedness"] != "right" or meta["v"] != 1):
        raise ValueError("unsupported coordinate convention")
    if (result["session"] != meta["session"] or len(rows) != result["event_count"]
            or rows[0]["event"] != "calibrate" or rows[-1]["event"] != "stop"):
        raise ValueError("incomplete session")
    fields = ["q_wxyz"]
    for field in ("q_filtered_wxyz", "q_output_wxyz"):
        if any(field in row for row in rows):
            fields.append(field)
    if fields[-1] == "q_output_wxyz" and len(fields) != 3:
        raise ValueError("Missing intermediate filtered poses")
    if meta.get("capture_contract")==2 and (
            fields[-1]!="q_output_wxyz" or "q_raw_wxyz" not in rows[0]
            or meta["axis_snap"]["algorithm"] not in ("axis_twist_v1","axis_twist_v2","axis_twist_v3")
            or meta["pose_filter"]["algorithm"]!="one_euro_slerp_v1"):
        raise ValueError("Missing or unsupported pose pipeline")
    frames = []
    markers = {}
    for i, r in enumerate(rows):
        event = r["event"]
        ns = r["t_ns"]
        if "q_output_wxyz" in fields and (r["snap_state"] not in ("free","off","X","Y","Z")
                or not 0<=r["snap_weight"]<=1):
            raise ValueError("Invalid snap state")
        if (r["session"] != meta["session"] or r["seq"] != i or r["frame"] != meta["frame"]
                or r["raw_timestamp_ns"] - rows[0]["raw_timestamp_ns"] != ns):
            raise ValueError(f"inconsistent event {i}")
        if (type(ns) is not int or type(r["raw_timestamp_ns"]) is not int
                or type(r["seq"]) is not int or type(r["enabled"]) is not bool
                or (i==0 and (ns!=0 or r["enabled"]))
                or (event=="sample" and not 0 < ns-frames[-1]["ns"] < 200_000_000)
                or (i and event!="sample" and len(frames)<2)
                or (r.get("control_enabled") and r.get("preview_held") is not True)
                or any(k in r and type(r[k]) is not bool for k in
                       ("recording","preview_held","control_enabled"))):
            raise ValueError(f"Invalid event state or timestamp {i}")
        for key in fields + (["q_raw_wxyz"] if "q_raw_wxyz" in rows[0] or "q_raw_wxyz" in r else []):
            q = r[key]
            if (not isinstance(q,list) or len(q)!=4 or any(type(x) not in (float,int) for x in q)
                    or (i==0 and key!="q_raw_wxyz" and math.hypot(*q[1:])>8.72e-6)
                    or not abs(math.hypot(*q) - 1) < 1e-4):
                raise ValueError(f"invalid pose at {i}")
        if i == 0 or event == "sample":
            if event == "sample" and not r["enabled"]:
                raise ValueError(f"disabled sample {i}")
            frames.append(dict(ns=ns, seq=i, raw=r["q_wxyz"]))
            if "q_filtered_wxyz" in fields:
                frames[-1]["filtered"] = r["q_filtered_wxyz"]
            if "q_output_wxyz" in fields:
                frames[-1].update(output=r["q_output_wxyz"], snap=r["snap_state"])
        elif event in ("confirm", "home", "stop"):
            if ns != frames[-1]["ns"] or any(r[k] != rows[i-1][k] for k in fields + (["q_raw_wxyz"] if "q_raw_wxyz" in r else [])):
                raise ValueError(f"marker not tied to a sensor sample at {i}")
            if event == "stop" and (i != len(rows)-1 or r["enabled"]):
                raise ValueError("invalid stop")
            markers[event] = len(frames)-1
            if event == "confirm":
                confirm_seq = i
        else:
            raise ValueError("unexpected event {event}")
    if ("confirm" not in markers and result.get("confirm_seq",-1)!=-1
            or result.get("last_sample_t_ns",frames[-1]["ns"])!=frames[-1]["ns"]):
        raise ValueError("Invalid summary")
    if (type(result["confirm_present"]) is not bool or type(result["home_marked"]) is not bool
            or type(result["sample_count"]) is not int or type(result["event_count"]) is not int):
        raise ValueError("Invalid summary fields")
    if (len(frames) - 1 != result["sample_count"] or ("confirm" in markers) != result["confirm_present"]
            or ("home" in markers) != result["home_marked"]):
        raise ValueError("mismatched summary")
    if "confirm" in markers:
        for k in fields:
            # Android stores q_output_wxyz under confirm_output_q_wxyz.
            key = {"q_wxyz": "confirm_q_wxyz", "q_filtered_wxyz": "confirm_filtered_q_wxyz",
                   "q_output_wxyz": "confirm_output_q_wxyz"}[k]
            values = [result[name] for name in {key, "confirm_" + k} if name in result]
            if result["confirm_seq"] != confirm_seq or not values or any(
                    value != rows[confirm_seq][k] for value in values):
                raise ValueError("inconsistent confirmation")
    return frames,markers,fields
