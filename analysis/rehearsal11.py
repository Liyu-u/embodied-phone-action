"""Deterministic software rehearsal, not a physical or network measurement."""
import math
import sys
from pathlib import Path
from plan11 import AXES, ROOT, RUNS, matrix, java_tracks, sign_ok, write, filters, snap

sys.path.insert(0,str(ROOT/"isaac-franka-control"/"simulation"))
from clutch import Clutch, VirtualWrist
from live import product


def rotation(axis,deg):
    h=math.radians(deg)/2
    q=[math.cos(h),0.,0.,0.]
    q[axis]=math.sin(h)
    return q


def profile(row):
    group=row["group"]
    n=int(row["trial"])
    ticks=60 if group=="fast" else 150
    if group=="static":
        ticks=200
    raw=[snap.IDENTITY]
    for i in range(1,ticks+1):
        t=i/ticks
        level=0.5-0.5*math.cos(math.pi*min(1,t*1.4))
        if group=="static":
            q=rotation(n,.015*math.sin(2*math.pi*7*i/50))
        elif group in ("fast","slow"):
            q=product(rotation(1,(10+n)*level),rotation(2,(6+n)*level))
        else:
            axis=row["axis"] or AXES[n-1]
            k=" XYZ".index(axis[0])
            deg=(1 if axis[1]=="+" else -1)*level*15
            q=rotation(k,deg)
            if group=="snap":
                q=product(q,rotation(k%3+1,1.2*level))
        raw.append(q)
    raw.extend(raw[-2::-1])
    return filters.Session(group,n,row["id"],[i*20000000 for i in range(len(raw))],raw,None,None)


class Rehearsal:
    def __init__(self):
        self.now=0
        self.next_tick=0
        self.c=Clutch(VirtualWrist(),lambda:self.now/1e9)
        self.h=dict(version=1,cal="hold-plan11",frame="phone_relative")
        self.stops=0

    def advance(self,ns):
        end=self.now+ns
        while self.next_tick<=end:
            self.now=self.next_tick
            self.c.tick()
            self.next_tick+=16666667
        self.now=end

    def follow(self,path):
        start=self.c.receive(dict(self.h,event="start",seq=0,ns=self.now))
        if start.get("status")!="ack":
            raise ValueError(start.get("reason"))
        sid=start["session"]
        actual=[]
        for i,q in enumerate(path,1):
            self.advance(20000000)
            ack=self.c.receive(dict(self.h,event="pose",seq=i,ns=self.now,session=sid,q=q))
            if ack.get("status")!="ack":
                raise ValueError(ack.get("last") or ack.get("reason"))
            actual.append(ack["actual"])
        self.advance(20000000)
        stop=self.c.receive(dict(event="stop",session=sid))
        if not stop.get("stop_verified"):
            raise ValueError("STOP_UNVERIFIED")
        self.stops+=1
        self.advance(250000000)
        if self.c.actual!=stop["actual"]:
            raise ValueError("HOLD")
        return actual


def run():
    rows=matrix()
    for row,(s,part,before,after) in zip(rows,java_tracks(list(map(profile,rows))),strict=True):
        sim=Rehearsal()
        path=before if row["snap"]=="off" else after
        mid=len(path)//2
        label=s.name
        try:
            if label=="clutch":
                # Three incremental strokes with a new neutral phone origin each time.
                for _ in range(3):
                    sim.follow(path[:mid+1])
                row["cumulative_deg"]=filters.distance(sim.c.actual,snap.IDENTITY)
            else:
                actual=sim.follow(path)
                row["confirmed_deg"]=filters.distance(snap.IDENTITY,actual[mid])
                row["error_deg"]=filters.distance(actual[mid],path[mid])
                if row["axis"]:
                    row["direction_ok"]=sign_ok(actual[mid],row["axis"])
                    row["swing_deg"]=snap.swing(actual[mid]," XYZ".index(row["axis"][0]))
                if label=="replay":
                    # Replay the same measured path on fresh neutral virtual scenes.
                    for name,track in (("full",actual),("target",actual[:mid+1])):
                        replay=Rehearsal()
                        replay.follow(track)
                        row[name+"_delta_deg"]=filters.distance(replay.c.actual,track[-1])
                        sim.stops+=replay.stops
            row["result"]="completed"
        except ValueError as error:
            row["result"]=str(error)
        row["verified_stops"]=sim.stops
        row["source"]="synthetic_virtual"
    return rows


if __name__=="__main__":
    from collections import Counter
    out=RUNS/"plan11"
    out.mkdir(parents=True,exist_ok=True)
    trials=run()
    write(out/"rehearsal.csv",trials)
    print(Counter((r["group"],r["result"]) for r in trials))
