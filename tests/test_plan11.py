import csv
import json
import sys
from pathlib import Path
from zipfile import ZipFile
import pytest

sys.path.insert(0,str(Path(__file__).resolve().parents[1]/"analysis"))
import plan11 as plan


def test_matrix():
    groups=plan.matrix()
    assert len(groups)==len({g["id"] for g in groups})==71
    for axis in plan.AXES:
        assert sum(g["axis"]==axis and g["group"]=="axis" for g in groups)==5
    for i in range(1,10):
        pair=[g for g in groups if g["pair"]=="P"+str(i)]
        assert len(pair)==2 and pair[0]["axis"]==pair[1]["axis"]
        assert {g["snap"] for g in pair}=={"on","off"}


def test_sign():
    assert plan.sign_ok([-.99,0,.1,0],"Y-")
    assert not plan.sign_ok([1,0,0,0],"Y+")
    assert not plan.sign_ok([.99,.1,.01,0],"Y+")


def test_no_simulated_acceptance(tmp_path):
    for source,fixture in [("virtual",False),("isaac",True)]:
        path=tmp_path/"s.zip"
        with ZipFile(path,"w") as z:
            z.writestr("feedback.jsonl",json.dumps({"source":source}))
            z.writestr("network.jsonl",json.dumps({"fixture":fixture}))
            z.writestr("frames.jsonl","")
            z.writestr("simulation.json","{}")
            z.writestr("meta.json",'{"capture_mode":"sensor_events"}')
        with pytest.raises(ValueError):
            plan.intake(path)


def test_audit_preserves_form(tmp_path,monkeypatch):
    monkeypatch.setattr(sys,"argv",["plan11","--audit-only","--out",str(tmp_path)])
    plan.main()
    rows=plan.matrix()
    rows[0]["zip"]="bad.zip"
    (tmp_path/"bad.zip").write_bytes(b"not zip")
    plan.write(tmp_path/"trials.csv",rows)
    original=(tmp_path/"trials.csv").read_bytes()
    plan.main()
    assert original==(tmp_path/"trials.csv").read_bytes()
    with (tmp_path/"audit.csv").open(encoding="utf-8-sig") as f:
        checked=list(csv.DictReader(f))
    assert checked[0]["status"].startswith("拒收")
    assert sum(r["status"]=="待采集" for r in checked)==70

def test_interval_order_and_regrip():
    rows=[dict(seq=i,gesture_id=g,sent_ns=t*1_000_000)
          for i,g,t in [(2,"a",20),(1,"a",0),(1,"b",500),(3,"a",40),(2,"b",520)]]
    assert plan.pose_intervals(rows)==[.02,.02,.02]

def test_gesture_audit():
    def r(event,seq=0):
        return dict(event=event,phase="teach",gesture_id="g",seq=seq,ack_seq=seq,
                    status="ack",sent_ns=0,received_ns=2)
    net=[r("start"),r("pose",2),r("pose",1),r("stop")]
    feed=[dict(net[0],boot="run"),net[1],net[2],dict(net[-1],stop_verified=True)]
    plan.audit_gestures(feed,net)
    for broken in (net[:-1],net+[net[1]],net[:2]+net[3:],net+[dict(net[-1],gesture_id="x")]):
        with pytest.raises(ValueError): plan.audit_gestures(feed,broken)
    with pytest.raises(ValueError): plan.audit_gestures(feed[:1]+feed[2:],net)
    with pytest.raises(ValueError): plan.audit_gestures(feed[:-1]+[dict(feed[-1],stop_verified=False)],net)
