"""Plan 11: separate historical baselines, virtual rehearsals and formal intake."""
import argparse
import csv
import json
import math
from pathlib import Path
from statistics import median
from zipfile import ZipFile, BadZipFile

import compare_filters as filters
import compare_axis_snap as snap
from experiment_report import analyze

ROOT = Path(__file__).resolve().parents[2]
RUNS = ROOT/"isaac-franka-control"/"runs"
AXES = ("X+","X-","Y+","Y-","Z+","Z-")


def write(path, rows):
    if not rows:
        return
    with path.open("w",encoding="utf-8-sig",newline="") as f:
        w=csv.DictWriter(f, fieldnames=list(dict.fromkeys(k for r in rows for k in r)))
        w.writeheader()
        for row in rows:
            w.writerow({k:("'"+v if isinstance(v,str) and v.startswith(("=","+","-","@")) else v)
                        for k,v in row.items()})


def matrix():
    rows=[]
    def add(group,trial,axis="",mode="on",pair=""):
        rows.append(dict(id=f"T{len(rows)+1:02}",group=group,trial=trial,axis=axis,
                         snap=mode,pair=pair,zip="",e2e_ms="",notes=""))
    for i in range(1,4):
        add("static",i)
    for i in range(1,6):
        for axis in AXES:
            add("axis",i,axis)
    for i in range(9):
        for mode in (("off","on") if i%2==0 else ("on","off")):
            add("snap",i+1,"XYZ"[i%3]+("+" if i%2==0 else "-"),mode,f"P{i+1}")
    for group in ("slow","fast","clutch","replay"):
        for i in range(1,6):
            add(group,i)
    return rows


def java_tracks(sessions):
    lines=[]
    for s in sessions:
        lines.append(str(s.ns[0]))
        lines.extend(f"{t} "+" ".join(map(str,q)) for t,q in zip(s.ns[1:],s.raw[1:]))
    output=iter(filters.run_java(lines,"--snap"))
    for s in sessions:
        part=[next(output) for _ in s.ns[1:]]
        cols=[line.split() for line in part]
        tracks=[[snap.IDENTITY]+[filters.unit(list(map(float,r[k:k+4]))) for r in cols] for k in (0,4)]
        yield s,part,*tracks
    if next(output,None) is not None:
        raise ValueError("JVM length mismatch")


def sign_ok(q,axis):
    q=filters.align(snap.IDENTITY,q)
    i=" XYZ".index(axis[0])
    return abs(q[i])==max(map(abs,q[1:])) and q[i]*(1 if axis[1]=="+" else -1)>0


def history():
    folder=ROOT/"数据"
    cases=filters.load_all(folder)
    cases.extend(snap.load_fast(folder,k)[0] for k in snap.FAST)
    rows=[]
    for s,part,filtered,output in java_tracks(cases):
        row=snap.measure(s,part)
        row["sensor_hz"]=(len(s.ns)-1)*1e9/(s.ns[-1]-s.ns[0])
        if s.name not in snap.FAST:
            raw=filters.measure(s,s.raw)
            smooth=filters.measure(s,filtered)
            row.update(raw_jitter=raw["jitter_deg"],filtered_jitter=smooth["jitter_deg"],
                       reduction_pct=100*(1-smooth["jitter_deg"]/raw["jitter_deg"]))
            if s.confirm:
                row["direction_ok"]=sign_ok(output[s.confirm],s.name)
                row["filter_lag_ms"]=median(b-a for a,b in zip(raw["crossings"],smooth["crossings"]))
                row["filter_confirm_delta_deg"]=smooth["confirm_delta_deg"]
        else:
            row["over45"]=sum(filters.distance(q,snap.IDENTITY)>45 for q in output)
            row["over60dps"]=sum(filters.distance(a,b)*1e9/(v-u)>60 for a,b,u,v in
                                 zip(output,output[1:],s.ns,s.ns[1:]))
        rows.append(row)
    return rows


def segments(rows):
    group=[]
    for r in rows:
        if r["request"]=="start":
            group=[]
        if r["request"]=="pose":
            group.append(r)
        if r["request"]=="stop":
            yield group,r
            group=[]


def rate(times):
    return (len(times)-1)/(times[-1]-times[0]) if len(times)>1 and times[-1]>times[0] else None


def cloud():
    folder=RUNS/"plan06/check-1798099302120"
    data=[json.loads(line) for line in (folder/"video3.jsonl").read_text().splitlines()]
    rows=[]
    for i in range(3,8):
        frames=json.loads((folder/f"run{i}/bench.json").read_text())
        packets=[x for x in data if frames[0]["read"]<=x["time"]<=frames[-1]["read"]]
        groups=list(segments(packets))
        active=[(a,b) for a,b in zip(frames,frames[1:]) if a["tracking"] and b["tracking"]]
        rows.append(dict(run=i,holds=len(groups),normal=sum(s.get("reason")=="STOP" for _,s in groups),
            pose_rtt_ms=median(r["rtt_ms"] for g,_ in groups for r in g if r["status"]=="ack"),
            pc_pose_hz=median(rate([r["time"]-r["rtt_ms"]/1000 for r in g]) for g,_ in groups),
            active_fps=len(active)/sum(b["read"]-a["read"] for a,b in active),
            active_steps_per_s=sum(b["steps"]-a["steps"] for a,b in active)/sum(b["read"]-a["read"] for a,b in active)))
    return rows


def pose_intervals(poses):
    # Old files have no gesture id. Never connect two holds across a sequence reset.
    groups = {}
    for r in poses:
        groups.setdefault(r.get("gesture_id"), []).append(r)
    intervals = []
    for key,group in groups.items():
        group.sort(key=lambda r:r["sent_ns"])
        for a,b in zip(group,group[1:]):
            if key or b["seq"]==a["seq"]+1:
                intervals.append((b["sent_ns"]-a["sent_ns"])/1e9)
    return intervals


def audit_gestures(feed,net):
    starts=[r for r in feed if r["event"]=="start"]
    if not starts or len({r.get("boot") for r in starts})!=1 or not starts[0].get("boot"):
        raise ValueError("缺少仿真实例标识或混入不同实例")
    groups={}
    for r in net:
        if r["event"]=="video": continue
        key=r.get("gesture_id")
        if not key: raise ValueError("缺少按压编号")
        if r["received_ns"]<r["sent_ns"]: raise ValueError("负通信延迟")
        groups.setdefault(key,[]).append(r)
    if (len(starts)!=len(groups) or {r.get("gesture_id") for r in starts}!=set(groups)
            or any(r.get("gesture_id") not in groups for r in feed)):
        raise ValueError("会话起点数量不一致")
    for key,rows in groups.items():
        events=[r["event"] for r in rows]
        related=[r for r in feed if r.get("gesture_id")==key]
        stops=[r for r in related if r["event"]=="stop"]
        if (events.count("start")!=1 or events.count("stop")!=1 or len(stops)!=1
                or stops[0].get("stop_verified") is not True or stops[0].get("failure")
                or len({r["phase"] for r in rows+related})!=1):
            raise ValueError("按压边界或停止核验不完整")
        seq=sorted(r["seq"] for r in rows if r["event"]=="pose")
        if seq!=list(range(1,len(seq)+1)):
            raise ValueError("姿态序号重复或缺失")
        if sorted(r["seq"] for r in related if r["event"]=="pose")!=sorted(
                r["seq"] for r in rows if r["event"]=="pose" and r.get("failure")!="SUPERSEDED"):
            raise ValueError("反馈与通信指令不一致")
        for r in rows:
            if r["event"]=="pose" and not r.get("failure") and (
                    r.get("ack_seq")!=r["seq"] or r.get("status")!="ack"):
                raise ValueError("姿态回执不匹配")


def intake(path):
    with ZipFile(path) as z:
        if sum(i.file_size for i in z.infolist())>96*1024*1024:
            raise ValueError("记录过大")
        if z.testzip() is not None:
            raise ValueError("CRC")
        rows=lambda k:[json.loads(line) for line in z.read(k).splitlines()]
        feed=rows("feedback.jsonl")
        net=rows("network.jsonl")
        frames=rows("frames.jsonl")
        sim=json.loads(z.read("simulation.json"))
        meta=json.loads(z.read("meta.json"))
    if meta.get("capture_mode")!="sensor_events" or "sdk_gphone" in str(meta.get("device","")).lower():
        raise ValueError("非真机传感器会话")
    if not feed or any(r.get("source")!="isaac" for r in feed) or any(r.get("fixture") for r in net):
        raise ValueError("缺少 Isaac 反馈或含测试帧")
    if sim.get("omitted_rows") or sim.get("pending_requests")!=0 or sim.get("metrics_version")!=2:
        raise ValueError("指标不完整")
    audit_gestures(feed,net)
    quality=meta.get("calibration_quality",{})
    if (not 8<=quality.get("samples",0)<=256 or not 300<=quality.get("span_ms",0)<=400
            or not 0<=quality.get("rms_deg",-1)<=.15 or not 0<=quality.get("peak_deg",-1)<=.35
            or not 0<=quality.get("trend_fit",-1)<=1 or not 0<=quality.get("drift_dps",-1)<math.inf
            or (quality["trend_fit"]>=.70 and quality["drift_dps"]>=.45)):
        raise ValueError("校准质量与阈值不符")
    if (quality.get("method")!="aligned_mean_trend_v2" or quality.get("stable") is not True
            or quality.get("drifting") is not False or meta.get("axis_snap",{}).get("algorithm")!="axis_twist_v3"):
        raise ValueError("正式第五轮需 v3 姿态与稳定校准数据")
    from capture_contract import read_capture
    read_capture(path)
    summary=analyze(path)["summary"]
    poses=[r for r in net if r.get("phase")=="teach" and r["event"]=="pose"]
    if not poses:
        raise ValueError("无联机示教指令")
    intervals=pose_intervals(poses)
    video=[r for r in net if r["event"]=="video"]
    spans=[(b["received_ns"]-a["received_ns"])/1e9 for a,b in zip(video,video[1:])
           if a.get("tracking") and b.get("tracking") and not a["stale"] and not b["stale"]]
    current=goal=base=None
    errors=[]
    targets=[]
    latest=0
    gesture=None
    for r in sorted(feed,key=lambda row:row["sent_ns"]):
        if r["phase"]=="teach" and r["event"]=="start":
            gesture=r.get("gesture_id")
            latest=0
            goal=None
            if base is None:
                base=r["actual"]
        if r["phase"]=="teach" and r["event"]=="pose" and "goal" in r:
            if r.get("gesture_id")==gesture and r["seq"]>latest and not r.get("failure"):
                goal=r["goal"]
                latest=r["seq"]
        if r["phase"]=="confirm" and r["event"]=="stop" and goal and base:
            current=r["actual"]
            errors.append(filters.distance(filters.unit(goal),filters.unit(current)))
            targets.append(snap.relative(base,current))
    teaching=[r for r in feed if r["phase"]=="teach" and not r.get("failure")]
    offsets=[r["offset_mm"] for r in teaching if "offset_mm" in r]
    onset=[r["first_motion_ms"] for r in teaching if r.get("first_motion_ms") is not None]
    rtts=[r["rtt_ms"] for r in poses if "rtt_ms" in r and not r.get("failure")]
    switches={r.get("snap_state")!="off" for r in frames if r["event"]=="sample" and "snap_state" in r}
    return dict(session=summary["session"],snap_observed=("on" if True in switches else "off") if len(switches)==1 else "",
                pose_hz=len(intervals)/sum(intervals) if sum(intervals)>0 else None,
                rtt_ms=median(rtts) if rtts else None,tracking_fps=len(spans)/sum(spans) if sum(spans)>0 else None,
                motion_onset_ms=median(onset) if onset else None,offset_max_mm=max(offsets,default=None),
                confirm_max_deg=max(errors,default=None),faults=sum((bool(r.get("failure")) or r.get("status")=="error")
                    and r.get("failure")!="SUPERSEDED" for r in net),
                stops_verified=sum(r.get("stop_verified") is True and r["phase"]=="teach" for r in feed),
                holds=sum(r["event"]=="start" and r["phase"]=="teach" for r in feed),
                outcome=sim["outcome"],home=any(r["event"]=="home" for r in sim["samples"])),targets


def audit(out):
    with (out/"trials.csv").open(encoding="utf-8-sig") as f:
        entries=list(csv.DictReader(f))
    if [r["id"] for r in entries]!=[r["id"] for r in matrix()]:
        raise ValueError("场次编号不完整或顺序错误")
    seen=set()
    rows=[]
    for row,expected in zip(entries,matrix()):
        if any(str(row[k])!=str(expected[k]) for k in ("group","axis","snap","pair","trial")):
            raise ValueError(row["id"]+" 实验条件改变")
        result=dict(id=row["id"],status="待采集")
        if row["zip"]:
            try:
                values,targets=intake(out/row["zip"])
                if values["session"] in seen:
                    raise ValueError("重复会话")
                seen.add(values["session"])
                issues=[]
                if values["snap_observed"]!=row["snap"]: issues.append("吸附状态")
                if row["axis"]:
                    values["direction_ok"]=bool(targets) and all(sign_ok(q,row["axis"]) for q in targets)
                    if not values["direction_ok"]: issues.append("方向或确认缺失")
                if row["group"]=="clutch" and values["holds"]<3: issues.append("离合不足")
                if row["group"]=="replay" and values["outcome"]!="completed": issues.append("回放未完成")
                if values["faults"] or values["stops_verified"]<values["holds"]: issues.append("停止或通信异常")
                if any(values[k] is None for k in ("tracking_fps","rtt_ms","pose_hz","offset_max_mm")):
                    issues.append("指标缺失")
                if row["e2e_ms"]:
                    ms=float(row["e2e_ms"])
                    if not math.isfinite(ms) or ms<=0: raise ValueError("外测延迟无效")
                    values["external_e2e_ms"]=ms
                result.update(values,status="需复核："+"/".join(issues) if issues else "待人工核对")
            except (ValueError,KeyError,OSError,TypeError,IndexError,BadZipFile) as e:
                result["status"]="拒收："+str(e)
        rows.append(result)
    write(out/"audit.csv",rows)
    with (out/"safety.csv").open(encoding="utf-8-sig") as f:
        safety=list(csv.DictReader(f))
    if [r["id"] for r in safety]!=[f"S{i:02}" for i in range(1,15)]:
        raise ValueError("安全场景编号不完整或顺序错误")
    verified=[r for r in safety if r["status"]=="通过" and r["evidence"] and
              (out/r["evidence"]).is_file()]
    print("可人工核对",sum(r["status"]=="待人工核对" for r in rows),
          "待采集",sum(r["status"]=="待采集" for r in rows),
          "标为通过且有证据的安全项",len(verified),"/ 14")


def main():
    p=argparse.ArgumentParser()
    p.add_argument("--out",type=Path,default=RUNS/"plan11")
    p.add_argument("--audit-only",action="store_true")
    out_args=p.parse_args()
    out=out_args.out
    out.mkdir(parents=True,exist_ok=True)
    if not (out/"trials.csv").exists():
        write(out/"trials.csv",matrix())
    if not (out/"safety.csv").exists():
        names="松手 滑出 锁屏 后台 断网 延迟 乱序 非法四元数 断帧 限幅 不可达 多端互斥 任务互斥 重启".split()
        write(out/"safety.csv",[dict(id=f"S{i:02}",scenario=n,status="待测",evidence="",notes="") for i,n in enumerate(names,1)])
    audit(out)
    if out_args.audit_only:
        return
    write(out/"history.csv",history())
    write(out/"cloud.csv",cloud())


if __name__=="__main__":
    main()
