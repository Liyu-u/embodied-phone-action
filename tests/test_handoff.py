import json
import sys
from pathlib import Path
from zipfile import ZipFile

import pytest

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "analysis"))
sys.path.insert(0, str(ROOT / "simulation"))
from handoff import convert, rotation
from prepare import decode_archive
from ka_replay import check

SAMPLE = ROOT / "docs/示教交接样例.zip"


def test_android_archive():
    track, summary = convert(SAMPLE)
    assert summary["target"]["angle_deg"] == pytest.approx(15)
    assert summary["target"]["axis_xyz"] == [1, 0, 0]
    assert not summary["executable"]
    assert track["samples"][-1]["q_wxyz"][1] < .001
    assert any(r["preview_held"] for r in track["samples"])
    assert not any(r["control_enabled"] for r in track["samples"])
    check(decode_archive(SAMPLE))


def test_axis_sign():
    assert rotation([-.8,.6,0,0]) == rotation([.8,-.6,0,0])
    assert rotation([1,0,0,0])["axis_xyz"] is None


def test_inconsistent_target(tmp_path):
    dest = tmp_path / "bad.zip"
    with ZipFile(SAMPLE) as original, ZipFile(dest, "w") as z:
        for name in original.namelist():
            data = original.read(name)
            if name == "result.json":
                result = json.loads(data)
                result["confirm_output_q_wxyz"] = [1,0,0,0]
                data = json.dumps(result)
            z.writestr(name, data)
    for parse in (convert, decode_archive):
        with pytest.raises(ValueError):
            parse(dest)

@pytest.mark.parametrize("issue",["disabled","home","raw","filtered","zero","gap","stop",
                                  "interrupted","recovered","partial","missing","marker","open"])
def test_contract(tmp_path,issue):
    dest = tmp_path/"bad.zip"
    with ZipFile(SAMPLE) as z:
        files={name:z.read(name) for name in z.namelist()}
    result=json.loads(files["result.json"])
    rows=list(map(json.loads,files["frames.jsonl"].splitlines()))
    sample=rows[1]
    if issue=="disabled": sample["enabled"]=False
    if issue=="home": result["home_marked"]=not result["home_marked"]
    if issue=="raw": sample["q_raw_wxyz"]=[0]*4
    if issue=="filtered": sample["q_filtered_wxyz"]=[0]*4
    if issue=="zero": sample["q_wxyz"]=[0]*4
    if issue=="gap":
        for r in rows[1:]:
            r["t_ns"]+=200_000_000
            r["raw_timestamp_ns"]+=200_000_000
        result["last_sample_t_ns"]=rows[-1]["t_ns"]
    if issue=="stop": rows[-1]["enabled"]=True
    if issue in ("interrupted","recovered"):
        result.update(stop_reason=issue,capture_complete=False,recovered=issue=="recovered",
                      interrupted=True,last_valid_sample_ns=rows[-1]["t_ns"])
    if issue=="partial": del result["stop_reason"]
    if issue=="missing": del sample["q_output_wxyz"]
    if issue=="marker": rows[-1]["q_wxyz"]=[0,1,0,0]
    if issue=="open": rows.pop()
    files["result.json"]=json.dumps(result)
    files["frames.jsonl"]="\n".join(map(json.dumps,rows))
    with ZipFile(dest,"w") as z:
        for k,v in files.items(): z.writestr(k,v)
    for parse in (convert,decode_archive):
        with pytest.raises(ValueError): parse(dest)

def test_clutch_world_goal_and_confirm_readback():
    from handoff import wrist_target
    def row(phase,gesture,event,time,**kw):
        return dict(phase=phase,gesture_id=gesture,event=event,sent_ns=time,received_ns=time+1,
                    source="virtual",**kw)
    feed=[row("teach","a","start",0,boot="run"),row("teach","a","pose",1,seq=1,goal=[1,0,0,0]),
          row("teach","a","stop",2,stop_verified=True),row("teach","b","start",3,boot="run"),
          row("teach","b","pose",5,seq=2,goal=[.8,.6,0,0]),
          row("teach","b","pose",4,seq=1,goal=[1,0,0,0]),
          row("teach","b","stop",6,stop_verified=True),
          row("confirm","c","start",7,boot="run"),
          row("confirm","c","stop",8,marker_ns=100,stop_verified=True,actual=[.6,.8,0,0])]
    result=wrist_target(feed,100)
    assert result["cumulative_goal"]["q_wxyz"]==[.8,.6,0,0]
    assert result["actual_at_confirm"]["q_wxyz"]==[.6,.8,0,0]
    assert not result["executable"]
    assert wrist_target(feed,99) is None
    feed[3]["boot"]="different"
    assert wrist_target(feed,100) is None

def test_legacy_and_current_versions():
    legacy=ROOT/"tests/fixtures/legacy-v1.zip"
    assert convert(legacy)[0]["axis_snap"]=="axis_twist_v1"
    assert convert(SAMPLE)[0]["axis_snap"]=="axis_twist_v3"
    assert decode_archive(SAMPLE)["snap_algorithm"]=="axis_twist_v3"
