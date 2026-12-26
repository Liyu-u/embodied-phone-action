"""Windows, Python 3.11, Pillow, imageio-ffmpeg, JDK 17. Offline use only."""
import csv, json, math, subprocess, zipfile
from functools import lru_cache
from pathlib import Path
from PIL import Image, ImageDraw, ImageFont
import imageio_ffmpeg
import plan11 as baseline

root = Path(__file__).resolve().parents[2]
runs = root/'isaac-franka-control/runs'
out = root/'项目分支/docs/答辩材料'
out.mkdir(exist_ok=True)
ink, muted, teal, blue, orange = '#102b40','#496376','#007b70','#3455c1','#c14a18'

@lru_cache(None)
def font(size,bold):
    return ImageFont.truetype('C:/Windows/Fonts/msyh'+('bd' if bold else '')+'.ttc',size)

def label(x,y,t,n=23,c=ink,b=False):
    d.text((x,y),str(t),font=font(n,b),fill=c,anchor='lm')

def page(k,title,sub):
    global im,d
    im=Image.new('RGB',(1440,810),'#f7fafb')
    d=ImageDraw.Draw(im)
    label(56,44,'知行合一    /    动作示教                                        '+k,22,teal,True)
    label(54,111,title,44,ink,True)
    label(56,170,sub,24,muted)

def graph(lines,tmax,ymax,top,bottom,now=None):
    X=lambda x:105+1250*x/tmax
    Y=lambda y:bottom-(bottom-top)*y/ymax
    for i in range(5):
        y=Y(i*ymax/4)
        d.line((105,y,1355,y),'#c6d6dc',2)
        label(28,y,f'{i*ymax/4:g}°',20,muted)
    for i in range(6):
        t=tmax*i/5
        label(X(t)-20,bottom+33,f'{t:.1f}s',20,muted)
    for j,(name,col,pts) in enumerate(lines):
        label(120+j*411,top-58,name,24,col,True)
        xy=[(X(x),Y(y)) for x,y in pts if now is None or x<=now]
        if len(xy)>1:d.line(xy,col,4)
        if now is not None and xy:
            a,b=xy[-1]
            d.ellipse((a-7,b-7,a+7,b+7),fill=col)
    if now is not None:d.line((X(now),top,X(now),bottom),muted,2)

def diagrams():
    for k,title,sub,rows in [
        ('01','软件架构','联机时，姿态命令和视频分开传输。断开连接后，手机仍能独立录制。',[
        ('Android  动作实验室','传感器 → 相对姿态 → One Euro → 可选轴吸附','显示、录制与 ZIP 导出共用最终姿态'),
        ('电脑  USB 调试桥','18763  转发控制与回执     /     18764  提供最新 JPEG','仅监听本机回环地址，分别经 SSH 连接云端'),
        ('云端  Isaac Sim','会话检查 → 离合与限幅 → 逆解 → Franka 仿真','回传腕部读数与相机图像')]),
        ('02','按住跟随，松开保持','每次接管都更新手持基准。累计角度始终相对同一个安全初始姿态计算。',[
        ('01   按下','检查画面与传感器 → 申请会话 → 读取当前腕姿','缺首帧或控制权已占用时拒绝联机运动'),
        ('02   保持','最新相对旋转 → 检查时效与限幅 → 更新仿真','超过 200 ms 无有效控制输入，服务端撤销控制'),
        ('03   释放','松手或滑出 → STOP → 核验冻结状态与残余速度','停止未确认时暂停操作，恢复连接后需重新按下')])]:
        page(k,title,sub)
        for j,(a,b,c) in enumerate(rows):
            y=250+j*190
            label(60,y,a,29,teal,True)
            label(490,y,b,28,ink,True)
            label(490,y+53,c,24,muted)
            if j<2:
                label(95,y+95,'↓  控制      ↑  反馈' if k=='01' else '↓',25,blue)
                d.line((490,y+120,1370,y+120),'#c2d4dc',2)
        im.save(out/('软件架构.png' if k=='01' else '实时控制流程.png'))

def charts():
    s=next(s for s in baseline.filters.load_all(root/'数据') if s.name=='X+' and s.trial==1)
    _,_,filtered,output=next(baseline.java_tracks([s]))
    ts=[(v-s.ns[0])/1e9 for v in s.ns]
    tracks=[[baseline.snap.swing(q,1) for q in qs] for qs in (s.raw,filtered,output)]
    with (out/'偏轴曲线.csv').open('w',encoding='utf-8-sig',newline='') as f:
        csv.writer(f).writerows([['seconds','raw_deg','one_euro_deg','output_deg'],*zip(ts,*tracks)])
    page('03','单轴示教时，吸附修正了偏离 X 轴的旋转','历史真机 X+ 第 1 次  /  同一组原始四元数经分支 Java 算法重算  /  纵轴为偏轴角')
    graph([(n,c,list(zip(ts,v))) for n,c,v in zip(['原始','One Euro 防抖','防抖后开启轴吸附'],[orange,blue,teal],tracks)],ts[-1],math.ceil(max(map(max,tracks))),298,655)
    label(65,760,f'确认时刻 {ts[s.confirm]:.2f} s     防抖后偏轴 {tracks[1][s.confirm]:.3f}°，吸附后 {tracks[2][s.confirm]:.3f}°。三次静止实验另测得抖动降幅中位数 86.29%。',23)
    im.save(out/'偏轴曲线.png')
    with (runs/'plan11/cloud.csv').open(encoding='utf-8-sig') as f: rows=list(csv.DictReader(f))
    page('04','云端控制回包仍需提速','计划 6 电脑端历史记录  /  每行一轮  /  各列从零开始，刻度上限分别为 120 ms、10 Hz、24 FPS')
    for j,(field,title,cap,col) in enumerate([('pose_rtt_ms','姿态往返中位数 (ms)',120,orange),('pc_pose_hz','电脑姿态频率 (Hz)',10,blue),('active_fps','活动画面 (FPS)',24,teal)]):
        x=200+j*412
        label(x,254,title,24,col,True)
        for i,row in enumerate(rows):
            y=330+76*i
            if not j: label(55,y,'第 '+row['run']+' 轮')
            v=float(row[field])
            d.line((x,y,x+255,y),'#dae5eb',15)
            d.line((x,y,x+255*v/cap,y),col,15)
            label(x+270,y,f'{v:.2f}',22)
    label(56,737,'20 次按住中 19 次正常，1 次超时。后三轮的往返中位数均超过暂定目标 80 ms，画面均低于 20 FPS。',24)
    im.save(out/'实时性能.png')

def movie():
    with zipfile.ZipFile(runs/'plan09/Pixel6a-plan09.zip') as z:
        a,b=([json.loads(x) for x in z.read(n+'.jsonl').splitlines()] for n in ('frames','feedback'))
    start=a[0]['raw_timestamp_ns']
    phone=[(r['t_ns']/1e9,math.degrees(2*math.acos(min(1,abs(r['q_output_wxyz'][0]))))) for r in a]
    wrist=[((r['received_ns']-start)/1e9,r['total_deg']) for r in b]
    assert all(r['source']=='virtual' for r in b)
    path=runs/'20261223-212309/001-preview'
    _,state,points=json.loads((path/'progress.js').read_text().strip().removeprefix('window.updateVideo(').removesuffix(');'))
    assert state=='done' and len(points)==73
    exe=imageio_ffmpeg.get_ffmpeg_exe()
    dest=str(out/'示教与仿真回放.mp4')
    writer=imageio_ffmpeg.write_frames(dest,(1440,810),fps=12,codec='libx264',macro_block_size=2,output_params=['-movflags','+faststart'])
    writer.send(None)
    try:
        for i in range(156):
            t=min(i/12,11)
            page('01   /   02','Pixel 6a 模拟器与虚拟腕部同步回放','计划 9 同一份 APK 记录  ·  按手机采样与回包时间对齐  ·  本段不含云端物理仿真')
            graph([('手机输出角',blue,phone),('虚拟腕部累计角',teal,wrist)],11,6,308,650,t)
            label(60,755,'两条曲线的起点不同。松开后手机可重新握持，腕部保持原角度。',24)
            label(1170,750,f'{t:05.2f}  s',34,blue,True)
            writer.send(im.tobytes())
        for i,(t,deg) in enumerate(points):
            page('02   /   02','Isaac Sim 中的 Franka 转腕','独立历史实验  ·  合成 X 轴正向 15° 输入  ·  strong 控制器  ·  本段与前段分开录制')
            with Image.open(path/f'{i}.jpg') as frame:
                assert frame.size==(960,540)
                im.paste(frame,(56,218))
            label(1080,314,'仿真时间',25,muted)
            label(1078,380,f'{t:.2f} s',48,ink,True)
            label(1080,518,'腕部转角',25,muted)
            label(1078,590,f'{deg:.2f}°',54,teal,True)
            writer.send(im.tobytes())
    finally:writer.close()
    subprocess.run([exe,'-v','error','-xerror','-i',dest,'-f','null','-'],check=True)

if __name__=='__main__':
    diagrams()
    charts()
    movie()
