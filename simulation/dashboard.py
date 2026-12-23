"""Build a self-contained offline viewer for a measured three-track run."""
import argparse
import base64
import csv
import json
from pathlib import Path
import tarfile

from analyze_run import relative
from ka_replay import TRACKS, angle


def collect(root, bundle):
    with tarfile.open(bundle) as archive:
        cases = json.load(archive.extractfile("sessions.json"))
    with (root / "metrics.csv").open(encoding="utf8", newline="") as f:
        metrics = {(r["session"], r["track"]): r for r in csv.DictReader(f)}
    rows = [json.loads(s) for s in (root / "results.jsonl").read_text().splitlines()]
    runs = {(r["session"], r["track"]): r for r in rows}
    if len(runs) != len(rows) or len(runs) != len(cases)*len(TRACKS):
        raise ValueError("Expected a complete three-track run")
    data = []
    for c in cases:
        key = c["id"]
        t = {k:c["frames"][i]["ns"]/1e9 for k,i in c["markers"].items()}
        item = dict(id=key, marker=t, axis=metrics[key,"output"]["axis"], tracks=[])
        for name in TRACKS:
            row = runs[key,name]
            if row["source_sha256"] != c["source_sha256"] or row["mode"] != "full":
                raise ValueError("Input mismatch")
            if row["status"] == "REJECTED" and row["reason"] == "ANGLE_LIMIT":
                item["peak"] = max(angle(x["raw"]) for x in c["frames"])
                continue
            item["dt"] = row["dt_s"]
            trace = []
            with (root / f"{key}-{name}" / "trace.csv").open(newline="") as f:
                for s in csv.DictReader(f):
                    def turn(prefix):
                        return angle(relative(row["base_wxyz"], [float(s[prefix+"_"+a]) for a in "wxyz"]))
                    trace.append([round(v,5) for v in (turn("target"),turn("actual"),
                                  float(s["angle_error_deg"]),float(s["tcp_offset_mm"]))])
            if len(trace) != row["steps"]:
                raise ValueError("Trace is incomplete")
            item["tracks"].append(dict(trace=trace, metrics=metrics[key,name]))
        if len(item["tracks"]) not in (0,3):
            raise ValueError("Inconsistent limits")
        data.append(item)
    return sorted(data, key=lambda c: (not c["axis"], not c["tracks"]))


PAGE = """<!doctype html><html lang="zh-CN"><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>手机示教 · Franka 仿真回放</title>
<style>
*{box-sizing:border-box}body{background:#f1f5f6;color:#183247;font:15px/1.65 system-ui,sans-serif;margin:0}
main{width:min(1080px,96%);margin:28px auto}header,article,section,aside{background:white;border-radius:14px;padding:20px;margin:12px 0}
header{background:#122e44;color:#fff;display:flex;align-items:center;justify-content:space-between;gap:15px}
h1,h2,p{margin:3px 0}h1{font-size:clamp(20px,3.5vw,32px)}h2{font-size:18px}img{width:34%;border-radius:9px}
small{color:#58707f}header small{color:#acd6df}select,button{padding:8px;border:1px solid #abc;border-radius:7px;background:white;color:#15344a;font:inherit;max-width:100%}
button{cursor:pointer}select{margin:5px 12px 5px 0}table{width:100%;border-collapse:collapse;text-align:right;white-space:nowrap;font-variant-numeric:tabular-nums}
td,th{padding:8px;border-bottom:1px solid #dce5eb}td:first-child,th:first-child{text-align:left}article{overflow:auto}
canvas{display:block;width:100%;height:260px}input{width:100%;accent-color:#137e77}#point{font-variant-numeric:tabular-nums}
.teal{color:#087e75}.blue{color:#3959c4}#blocked{color:#913811}footer{margin:16px 2px}
@media(max-width:660px){header{display:block}img{width:100%;margin-top:10px}section,article{padding:12px}}
</style><main>
<header><div><small>KNOWLEDGE ACTION　 /　 ISAAC SIM 6.0　 /　 PHYSX</small>
<h1>手机示教与机械臂转腕</h1><p>24 条录制 · 三路对照 · 60 Hz 物理步进</p>
<small>离线数据查看器　配图为 X 正向第 2 次确认时的服务器截图</small></div>
<img src="data:image/png;base64,__PNG__" alt="服务器上的 Franka 机械臂"></header>
<section><label>录制　<select id="case"></select></label><label>处理方式　<select id="track">
<option>原始</option><option>One Euro</option><option selected>防抖 + 智能轴吸附</option></select></label>
<p id="source"></p></section><aside id="blocked"></aside>
<div id="result"><section><h2>相对起始姿态的总转角（°）</h2>
<span class="blue">━ 下发目标</span>　<span class="teal">━ 仿真实际</span>　<small>虚线表示手机标记</small>
<canvas id="plot"></canvas><input type="range" min="0" value="0" id="time" aria-label="物理步">
<div id="point"></div><button id="confirm">定位确认</button> <button id="home">定位归零</button> <button id="stop">定位结束</button>
</section><article><h2>同一条录制的实际表现</h2><table><thead><tr>
<th>处理方式</th><th>确认主轴角 °</th><th>确认误差 °</th><th>归零残差 °</th><th>短时波动 °</th><th>最大跟随误差 °</th><th>最大位置偏移 mm</th>
</tr></thead><tbody id="table"></tbody></table>
<small>短时波动取确认前 0.8 秒或整段静止的角度残差 RMS。归零残差相对仿真起点计算。静止记录没有确认和归零事件。</small></article></div>
<footer>误差采用四元数最短角距离。位置取 panda_hand 原点，手机到工具的坐标映射暂用单位矩阵。这里展示离线仿真数据，页面不会向服务器发送控制指令。</footer></main>
<script>
const cases=__DATA__, $=id=>document.getElementById(id), pick=$('case'), track=$('track'), slider=$('time');
const labels={confirm:'确认',home:'归零',stop:'结束'}, count={};
cases.forEach((s,i)=>{let k=s.axis||(s.peak?'快速多轴':'静止');count[k]=(count[k]||0)+1;pick.add(new Option(k+' · 第 '+count[k]+' 次',i))});
let current,points;
function jump(k){slider.value=Math.min(points.length-1,Math.ceil(current.marker[k]/current.dt)-1);draw()}
function refresh(){
 current=cases[pick.selectedIndex];const reject=!current.tracks.length;
 $('source').textContent=current.id+'　时长 '+current.marker.stop.toFixed(2)+' 秒';
 $('blocked').hidden=!reject;$('result').hidden=track.disabled=reject;
 if(reject){$('blocked').textContent='拒绝执行 · 原始峰值 '+current.peak.toFixed(2)+'°，超过 45°。三路均未下发，保留原始动作。';return}
 points=current.tracks[track.selectedIndex].trace;slider.max=points.length-1;
 for(const k of Object.keys(labels))$(k).disabled=!(k in current.marker);
 $('table').replaceChildren();
 current.tracks.forEach(({metrics:m},i)=>{let tr=$('table').insertRow();tr.insertCell().textContent=track.options[i].text;
 for(const k of ['confirm_actual_deg','confirm_error_deg','home_from_start_deg','jitter_deg','peak_error_deg','max_mm'])
 tr.insertCell().textContent=m[k]===''?'—':Number(m[k]).toFixed(k==='jitter_deg'?6:3)});
 jump(current.axis?'confirm':'stop')
}
function draw(){
 if(!current||!current.tracks.length)return;
 const cv=$('plot'),w=cv.clientWidth,h=cv.clientHeight,d=devicePixelRatio||1,ctx=cv.getContext('2d');
 cv.width=w*d;cv.height=h*d;ctx.scale(d,d);ctx.font='12px system-ui';ctx.fillStyle='#58707f';
 const peak=Math.max(...points.map(p=>Math.max(p[0],p[1]))),top=peak<1?Math.ceil(peak*10)/10:Math.ceil(peak/4)*4;
 const X=i=>48+(w-68)*i/(points.length-1),Y=a=>h-30-(h-60)*a/top;
 function line(x,y,x2,y2,c){ctx.strokeStyle=c;ctx.beginPath();ctx.moveTo(x,y);ctx.lineTo(x2,y2);ctx.stroke()}
 for(let i=0;i<=4;i++){let a=i*top/4;line(48,Y(a),w-20,Y(a),'#dfebee');ctx.fillText(a.toFixed(top<1?2:0),5,Y(a)+4);
 ctx.fillText((current.marker.stop*i/4).toFixed(1)+'s',X(i*(points.length-1)/4)-15,h-8)}
 ctx.setLineDash([4,4]);for(let k of ['confirm','home'])if(k in current.marker){let x=X(current.marker[k]/current.dt-1);
 line(x,23,x,h-30,'#8e9aa3');ctx.fillText(labels[k],x-12,17)}ctx.setLineDash([]);
 ['#3959c4','#087e75'].forEach((c,j)=>{ctx.lineWidth=2;ctx.strokeStyle=c;ctx.beginPath();
 points.forEach((p,i)=>ctx.lineTo(X(i),Y(p[j])));ctx.stroke()});
 let i=+slider.value,p=points[i];ctx.lineWidth=1;line(X(i),20,X(i),h-30,'#172c3e');
 $('point').textContent=((i+1)*current.dt).toFixed(3)+' s　目标 '+p[0].toFixed(3)+'°　实际 '+p[1].toFixed(3)+'°　跟随误差 '+p[2].toFixed(3)+'°　偏移 '+p[3].toFixed(3)+' mm'
}
pick.onchange=track.onchange=refresh;slider.oninput=window.onresize=draw;
for(const k of Object.keys(labels))$(k).onclick=()=>jump(k);refresh();
</script></html>"""


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("bundle", type=Path)
    parser.add_argument("run", type=Path)
    parser.add_argument("preview", type=Path)
    args = parser.parse_args()
    data = json.dumps(collect(args.run, args.bundle), separators=(",",":"), allow_nan=False)
    picture = base64.b64encode(args.preview.read_bytes()).decode()
    (args.run / "index.html").write_text(PAGE.replace("__PNG__", picture).replace(
        "__DATA__", data.replace("<", "\\u003c")), encoding="utf8")
