"""Offline session comparison. Python standard library, no remote resources."""
import argparse
import csv
import json
import math
import statistics as st
from pathlib import Path
from zipfile import ZipFile
from compare_filters import distance, unit


def quantile(values, fraction):
    if not values:
        return None
    return round(sorted(values)[math.ceil(len(values)*fraction)-1], 4)


def rotation(q):
    if len(q)!=4 or abs(math.hypot(*q)-1)>0.001:
        raise ValueError("Invalid quaternion")
    return distance((1,0,0,0),unit(q))


def analyze(path):
    with ZipFile(path) as z:
        def read(name):
            if z.getinfo(name).file_size>64*1024*1024:
                raise ValueError("Session member too large")
            return z.read(name)
        def lines(name):
            return [json.loads(r) for r in read(name).splitlines() if r.strip()] if name in z.namelist() else []
        meta=json.loads(read("meta.json"))
        result=json.loads(read("result.json"))
        frames=lines("frames.jsonl")
        sim=json.loads(read("simulation.json")) if "simulation.json" in z.namelist() else {}
        feedback=lines("feedback.jsonl")
        net=lines("network.jsonl")
        if sim.get("metrics_version") and not {"network.jsonl","feedback.jsonl"}<=set(z.namelist()):
            raise ValueError("Incomplete telemetry")
    sid=meta["session"]
    if (meta.get("quaternion_order")!="wxyz" or result["session"]!=sid or
            (sim and sim.get("session_id")!=sid) or len(frames)!=result["event_count"] or
            any(r["session"]!=sid for r in frames+feedback+net)):
        raise ValueError(f"{path}: inconsistent session")
    phone=[r for r in frames if r["event"]=="sample"]
    origin=sim.get("origin_ns",frames[0]["raw_timestamp_ns"])
    video=sorted((r for r in net if r["event"]=="video"),key=lambda r:r["received_ns"])
    shown=[r for r in video if not r["stale"]]
    control=[r for r in net if r["event"]!="video"]
    source=", ".join(sorted({r.get("source","unknown") for r in feedback}))
    row=dict(file=path.name,session=sid,source=source or ("旧版反馈" if sim else "手机"),
             pending=sim.get("pending_requests"),algorithm=meta.get("axis_snap",{}).get("algorithm"),
             drift_dps=meta.get("calibration_quality",{}).get("drift_dps"),
             stop_reason=result.get("stop_reason","legacy"),capture_complete=result.get("capture_complete"),
             superseded=sum(r.get("failure")=="SUPERSEDED" for r in control),
             samples=len(phone),feedback=len(feedback),requests=len(control),
             omitted=sim.get("omitted_rows",0),fixture=any(r.get("fixture") for r in shown))
    plots={}
    def plot(name,points):
        if points:
            step=max(1,len(points)//1000)
            plots[name]=[[round(t,4),round(v,4)] for t,v in points[::step]]
    signals=[]
    for name,key in (("原始相对角","q_wxyz"),("滤波","q_filtered_wxyz"),("吸附输出","q_output_wxyz")):
        pts=[(r["t_ns"]/1e9,rotation(r[key])) for r in phone if key in r]
        signals.append(pts)
        plot(name,pts)
    # First rising crossing of half the raw excursion. Do not estimate for static trials.
    peak=max((a for _,a in signals[0]),default=0)
    def crossing(points):
        for (t,a),(u,b) in zip(points,points[1:]):
            if a<peak/2<=b:
                return t+(u-t)*(peak/2-a)/(b-a)
    raw=crossing(signals[0])
    for key,pts in zip(("filter_lag_ms","output_lag_ms"),signals[1:]):
        at=crossing(pts)
        row[key]=round(1000*(at-raw),3) if peak>=3 and raw is not None and at is not None else None
    def series(rows,key,name=None):
        pairs=[((r["received_ns"]-origin)/1e9,r[key]) for r in rows if r.get(key) is not None]
        if name:
            plot(name,pairs)
        vals=[v for _,v in pairs]
        row[key+"_median"]=round(st.median(vals),4) if vals else None
        row[key+"_p95"]=quantile(vals,.95)
    for key,label in [("error_deg","跟随误差"),("off_axis_deg","偏轴角"),("offset_mm","末端偏移"),
                      ("first_motion_ms",None),("hold_drift_mm",None),("hold_drift_deg",None),
                      ("hold_ms",None),("total_deg","腕姿角")]:
        series(feedback,key,label)
    teach=[r for r in control if r.get("phase")=="teach" and r["event"]=="pose"]
    valid=[r for r in teach if not r.get("failure") and r.get("status")=="ack"
           and r.get("ack_seq")==r["seq"]]
    row["teach_pose_requests_logged"]=len(teach)
    row["teach_pose_responses"]=sum("rtt_ms" in r for r in teach)
    row["teach_pose_accepted"]=len(valid)
    row["teach_pose_rtt_ms_median"]=st.median(r["rtt_ms"] for r in valid) if valid else None
    row["teach_pose_rtt_ms_p95"]=quantile([r["rtt_ms"] for r in valid],.95)
    series(control,"rtt_ms","控制 RTT")
    series(control,"release_ack_ms")
    for field,n,prefix,convert in (("joints_rad",7,"J",math.degrees),("position_m",3,"XYZ",lambda x:x*1000)):
        for i in range(n):
            name="J"+str(i+1) if n==7 else prefix[i]
            plot(name,[((r["received_ns"]-origin)/1e9,convert(r[field][i]))
                       for r in feedback if field in r])
    series([dict(r,stop_ms=r["rtt_ms"]) for r in control if r["event"]=="stop" and
            not r.get("failure") and "rtt_ms" in r],"stop_ms")
    for key in ("render_ms","encode_ms","age_ms","decode_ms","ui_queue_ms"):
        series(shown,key,"解码" if key=="decode_ms" else None)
    for name in ("confirm","home"):
        q=next((r.get("actual") for r in reversed(sim.get("samples",[])) if r["event"]==name),None)
        base=next((r.get("actual") for r in sim.get("samples",[]) if r["event"]=="calibrate"),None)
        row[name+"_deg"]=round(distance(unit(q),unit(base)),4) if q and base else None
    row["fps"]=None
    spans=[(b["received_ns"]-a["received_ns"])/1e9 for a,b in zip(video,video[1:])
           if not a["stale"] and not b["stale"] and 0<b["received_ns"]-a["received_ns"]<1200000000]
    if spans:
        row["fps"]=round(1/st.mean(spans),2)
    row["stale"]=sum(r["stale"] for r in video) if video else None
    row["video_gaps"]=sum(max(0,b["seq"]-a["seq"]-1) for a,b in zip(shown,shown[1:])) if shown else None
    row["no_ack"]=sum("rtt_ms" not in r for r in control) if control else None
    row["no_ack_pct"]=round(100*row["no_ack"]/len(control),3) if control else None
    row["order"]=sum(r.get("reason")=="ORDER" or r.get("ack_seq",r["seq"])!=r["seq"] for r in control) if control else None
    row["disconnects"]=sum(r.get("failure")=="DISCONNECT" or r.get("reason")=="DISCONNECT" for r in control) if control else None
    row["rejections"]=", ".join(sorted({r.get("last") or r.get("reason") or r.get("failure") or "UNKNOWN"
                            for r in control if r.get("failure") or r.get("status")=="error"}))
    return dict(summary=row,plots=plots)


def generate(inputs,out):
    paths=[p for src in inputs for p in (sorted(src.glob("*.zip")) if src.is_dir() else [src])]
    if not paths:
        raise ValueError("No ZIP sessions")
    data=[analyze(p) for p in paths]
    out.mkdir(parents=True,exist_ok=True)
    with (out/"summary.csv").open("w",encoding="utf-8-sig",newline="") as f:
        writer=csv.DictWriter(f,fieldnames=list(data[0]["summary"]))
        writer.writeheader()
        for item in data:
            writer.writerow({k:("'"+v if isinstance(v,str) and v.startswith(("=","+","-","@")) else v)
                             for k,v in item["summary"].items()})
    html=Path(__file__).with_name("experiment.html").read_text(encoding="utf8")
    payload=json.dumps(data,ensure_ascii=False,allow_nan=False).replace("<","\\u003c")
    (out/"index.html").write_text(html.replace("/*SESSIONS*/",payload),encoding="utf8")
    print(len(data),"sessions:",out/"index.html")


if __name__=="__main__":
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("inputs",type=Path,nargs="+")
    parser.add_argument("--out",type=Path,default=Path("report"))
    args=parser.parse_args()
    generate(args.inputs,args.out)
