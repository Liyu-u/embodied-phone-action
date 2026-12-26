"""Compare the actual v1 and working-tree phone algorithms, no APK or device needed."""
import csv
import math
from pathlib import Path
from statistics import median
import subprocess
import tempfile
import compare_axis_snap as snap
import compare_filters as filters

ROOT=Path(__file__).resolve().parents[1]
JAVA=ROOT/"android/mobile/src/main/java/lab/motion"
BASE="9f8ae44"


def trial(axis, sign, mode, seconds, lateral):
    steps=int(seconds*50)
    for i in range(steps+126):
        t=min(i/steps,1)
        if mode=="ease":
            t=(1-math.cos(math.pi*t))/2
        main=15*sign*(min(i/75,1) if mode=="staged" else t)
        side=lateral*(min(1,max(0,(i-100)/steps)) if mode=="staged" else t)
        # Perpendicular swing followed by main twist, with small bounded disturbance.
        side+=.012*math.sin(i*.82)
        x,y=math.radians(main/2),math.radians(side/2)
        q=[math.cos(x)*math.cos(y),0,0,0]
        q[axis]=math.sin(x)*math.cos(y)
        q[axis%3+1]=math.cos(x)*math.sin(y)
        q[(axis+1)%3+1]=-math.sin(x)*math.sin(y)
        yield q


def previous(lines,version="v1"):
    with tempfile.TemporaryDirectory() as d:
        src=Path(d)/"AxisSnapController.java"
        if version=="v2":
            src=ROOT/"analysis/baselines/v2/AxisSnapController.java"
        else:
            src.write_bytes(subprocess.check_output(["git","show",BASE+":"+
            (JAVA/src.name).relative_to(ROOT).as_posix()],cwd=ROOT))
        subprocess.run(["javac","-encoding","UTF-8","-d",d,src,JAVA/"OneEuroQuaternionFilter.java",
                        ROOT/"analysis/ReplayFilter.java"],check=True)
        return subprocess.check_output(["java","-cp",d,"lab.motion.ReplayFilter","--snap"],
                                        input="\n".join(lines),text=True).splitlines()


def run():
    cases=[]
    lines=[]
    for axis in (1,2,3):
        for sign in (-1,1):
            for mode in ("staged","diagonal","ease"):
                for seconds in (3,6):
                    for side in (-1.5,1.5,0.0):
                        poses=list(trial(axis,sign,mode,seconds,side))
                        cases.append((axis,sign,mode,seconds,side,len(poses)-1))
                        lines.append("0")
                        lines.extend(str(i*20000000)+" "+" ".join(map(str,q))
                                     for i,q in enumerate(poses[1:],1))
    before=iter(previous(lines))
    after=iter(previous(lines,"v2"))
    rows=[]
    for axis,sign,mode,seconds,side,n in cases:
        row=dict(axis=" XYZ"[axis],sign=sign,mode=mode,seconds=seconds,side_deg=side)
        for label,stream in (("v1",before),("v2",after)):
            track=[next(stream).split() for _ in range(n)]
            inp=[list(map(float,t[:4])) for t in track]
            out=[list(map(float,t[4:8])) for t in track]
            row[label+"_final_swing"]=snap.swing(out[-1],axis)
            row[label+"_final_error"]=filters.distance(inp[-1],out[-1])
            row[label+"_peak_error"]=max(map(filters.distance,inp,out))
            row[label+"_weight"]=float(track[-1][-1])
        rows.append(row)
    for mode in ("staged","diagonal","ease"):
        subset=[r for r in rows if r["side_deg"] and r["mode"]==mode]
        for v in ("v1","v2"):
            print(mode,v,len(subset),"final within 0.1 deg",sum(r[v+"_final_error"]<=.1 for r in subset),
                  "median final",round(median(r[v+"_final_error"] for r in subset),4),
                  "max transient",round(max(r[v+"_peak_error"] for r in subset),4))
    single=[r for r in rows if not r["side_deg"]]
    print("single-axis controls, locked",sum(r["v2_weight"]==1 for r in single),"/",len(single))
    dest=ROOT/"docs/axis-snap/slow-compound-v2.csv"
    with dest.open("w",encoding="utf-8-sig",newline="") as f:
        writer=csv.DictWriter(f,fieldnames=rows[0])
        writer.writeheader()
        writer.writerows(rows)


if __name__=="__main__":
    run()
