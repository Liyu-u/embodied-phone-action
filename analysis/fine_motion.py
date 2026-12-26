"""JVM replay with frozen baselines. All angles are degrees, no device required."""
import csv
import math
import random
from itertools import product
from slow_compound import trial, previous, filters, snap, ROOT


def cases():
    for mode,sec,side in product(("staged","diagonal","ease"),(3,6,12),(.4,.6,1.,1.5)):
        yield "development",1,1,mode,sec,side
    for axis,sign,mode,sec,side in product((2,3),(-1,1),("staged","diagonal","ease"),(5,10),(-.45,.75,0.)):
        yield "transfer",axis,sign,mode,sec,side
    for axis,sign,mode,sec,side in product((1,2,3),(-1,1),("staged","diagonal","ease"),(3,6),(-1.5,1.5,0.)):
        yield "regression",axis,sign,mode,sec,side


def stress():
    # Separate checks at previously unused sampling rates, both swing signs and unsteady holds.
    rng=random.Random(503)
    for hz,axis,side in product((30,60,100),(1,2,3),(-.55,.35,.9,0)):
        for i in range(17*hz+1):
            t=i/hz
            main=14*min(1,t/2)
            fraction=min(1,max(0,(t-3)/9))*min(1,max(0,(15-t)/2))
            lateral=side*fraction if side else .42*min(1,t/2)
            lateral+=rng.gauss(0,.018)+.012*math.sin(t*32)
            a,b=math.radians(main/2),math.radians(lateral/2)
            q=[math.cos(a)*math.cos(b),0,0,0]
            q[axis]=math.sin(a)*math.cos(b)
            q[axis%3+1]=math.cos(a)*math.sin(b)
            q[(axis+1)%3+1]=-math.sin(a)*math.sin(b)
            if i==0:
                yield hz,axis,side,"0"
            else:
                yield hz,axis,side,str(round(t*1e9))+" "+" ".join(map(str,q))


def challenge():
    lines=[]
    rows=[]
    for hz,axis,side,line in stress():
        if line=="0":
            rows.append(dict(hz=hz,axis=axis,side=side))
        lines.append(line)
    stream=iter(filters.run_java(lines,"--snap"))
    for row in rows:
        hz=row["hz"]
        track=[next(stream).split() for _ in range(hz*17)]
        weights=[float(t[-1]) for t in track]
        row["release_s"]=next((i/hz for i,w in enumerate(weights[3*hz:12*hz]) if w==0),None)
        at=track[12*hz-1]
        row["hold_error"]=filters.distance(list(map(float,at[:4])),list(map(float,at[4:8])))
        row["relocked"]=all(w==1 for w in weights[-hz//2:])
    print("stress",sum(r["hold_error"]<=.1 and r["side"]!=0 for r in rows),"/27",
          "biased locks",sum(r["release_s"] is None and not r["side"] for r in rows),"/9",
          "final locks",sum(r["relocked"] for r in rows),"/36")
    with (ROOT/"docs/axis-snap/stress-v3.csv").open("w",encoding="utf-8-sig",newline="") as f:
        writer=csv.DictWriter(f,fieldnames=rows[0])
        writer.writeheader()
        writer.writerows(rows)


def holdout():
    """Frozen additional test. Do not use these cases for parameter selection."""
    rng=random.Random(52379)
    lines=[]
    rows=[]
    for k in range(90):
        hz=rng.choice([40,75,90])
        axis=rng.randint(1,3)
        main=rng.choice([-1,1])*rng.uniform(9,21)
        turn=rng.uniform(1.6,2.6)
        side=rng.choice([-1,1])*rng.uniform(.32,.88)
        duration=rng.uniform(7,14)
        noise=rng.uniform(.01,.04)
        bias=k%3==0
        lines.append("0")
        n=round(hz*(duration+9))
        for i in range(1,n+1):
            t=i/hz
            u=min(1,t/turn)
            v=min(1,max(0,(t-4)/duration))*min(1,max(0,(duration+7-t)/2))
            offset=side*(u if bias else v)+rng.gauss(0,noise)
            a,b=math.radians(main*u/2),math.radians(offset/2)
            q=[math.cos(a)*math.cos(b),0,0,0]
            q[axis]=math.sin(a)*math.cos(b)
            q[axis%3+1]=math.cos(a)*math.sin(b)
            q[(axis+1)%3+1]=-math.sin(a)*math.sin(b)
            lines.append(str(round(t*1e9))+" "+" ".join(map(str,q)))
        rows.append(dict(case=k,hz=hz,axis=axis,main=main,turn=turn,side=side,duration=duration,
                         noise=noise,bias=bias,n=n))
    for v in ("v2","v3"):
        stream=iter(previous(lines,v) if v=="v2" else filters.run_java(lines,"--snap"))
        for r in rows:
            track=[next(stream).split() for _ in range(r["n"])]
            x=track[round((r["duration"]+4.7)*r["hz"])-1]
            r[v+"_error"]=filters.distance(list(map(float,x[:4])),list(map(float,x[4:8])))
            r[v+"_pass"]=float(x[-1])==1 if r["bias"] else r[v+"_error"]<=.1
            r[v+"_lock"]=all(float(x[-1])==1 for x in track[-r["hz"]//2:])
        for bias in (True,False):
            part=[r for r in rows if r["bias"]==bias]
            print(v,"bias" if bias else "fine",len(part),"pass",sum(r[v+"_pass"] for r in part),
                  "final lock",sum(r[v+"_lock"] for r in part))
    with (ROOT/"docs/axis-snap/holdout-v3.csv").open("w",encoding="utf-8-sig",newline="") as f:
        writer=csv.DictWriter(f,fieldnames=rows[0])
        writer.writeheader()
        writer.writerows(rows)


def run():
    lines=[]
    rows=[]
    for group,axis,sign,mode,sec,side in cases():
        poses=list(trial(axis,sign,mode,sec,side))[1:]
        rows.append(dict(group=group,axis=axis,sign=sign,mode=mode,seconds=sec,
                         side=side,n=len(poses),raw_swing=snap.swing(poses[-1],axis)))
        lines.append("0")
        lines.extend(str(i*20000000)+" "+" ".join(map(str,q)) for i,q in enumerate(poses,1))
    for version in ("v1","v2","v3"):
        stream=iter(filters.run_java(lines,"--snap") if version=="v3" else previous(lines,version))
        for row in rows:
            track=[next(stream).split() for _ in range(row["n"])]
            inp=[list(map(float,t[:4])) for t in track]
            out=[list(map(float,t[4:8])) for t in track]
            row["filtered_swing"]=snap.swing(inp[-1],row["axis"])
            row[version+"_swing"]=snap.swing(out[-1],row["axis"])
            row[version+"_error"]=filters.distance(inp[-1],out[-1])
            row[version+"_peak"]=max(map(filters.distance,inp,out))
            row[version+"_weight"]=float(track[-1][-1])
            if version=="v3" and row["mode"]=="staged" and row["side"]:
                row["free_s_from_side_start"]=next((i/50 for i,t in enumerate(track[99:])
                                                       if float(t[-1])==0),None)
        assert next(stream,None) is None
    for group in ("development","transfer","regression"):
        subset=[r for r in rows if r["group"]==group and r["side"]]
        controls=[r for r in rows if r["group"]==group and not r["side"]]
        print(group,len(subset),[(v,sum(r[v+"_error"]<=.1 for r in subset),
              round(max(r[v+"_peak"] for r in subset),3)) for v in ("v1","v2","v3")],
              "locked",sum(r["v3_weight"]==1 for r in controls),len(controls))
    dest=ROOT/"docs/axis-snap/fine-v3.csv"
    with dest.open("w",encoding="utf-8-sig",newline="") as f:
        writer=csv.DictWriter(f,fieldnames=rows[0])
        writer.writeheader()
        writer.writerows(rows)


if __name__=="__main__":
    run()
    challenge()
    holdout()
