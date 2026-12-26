"""Collect only reviewed plan 12 deliverables. Run after plan12_media.py."""
import csv
import re
from pathlib import Path
from zipfile import ZipFile, ZIP_DEFLATED

docs=Path(__file__).resolve().parents[1]/'docs'
media=docs/'答辩材料'
sim=docs.parents[1]/'isaac-franka-control'
runs=sim/'runs'
names=['计划12交付索引','实时陀螺仪控制系统架构','IsaacSim实时仿真部署说明','机械臂跟随控制器优化实验',
       '实时通信协议设计','仿真视频回传技术方案','实时控制综合实验报告','异常处理与安全验证','总项目移植与接口说明']
copies={'云端保持.png':runs/'plan06/check-1798099302120/hold.png',
        '会话分析.html':runs/'plan09/report/index.html','plan02-results.csv':sim/'docs/plan02-results.csv'}
counts={'history.csv':24,'cloud.csv':5,'rehearsal.csv':71}
copies.update({n:runs/'plan11'/n for n in counts})
assets=['离线演示.html','技术创新点与答辩讲稿.md','软件架构.png','实时控制流程.png',
        '偏轴曲线.png','偏轴曲线.csv','实时性能.png','示教与仿真回放.mp4',*copies]

def package(dest):
    for n,p in copies.items():
        (media/n).write_bytes(p.read_bytes())
    for n,count in {**counts,'偏轴曲线.csv':1033}.items():
        with (media/n).open(encoding='utf-8-sig') as handle:
            rows=list(csv.DictReader(handle))
            if len(rows)!=count:
                raise ValueError((n,len(rows),count))
            if n=='history.csv' and sum(int(r['samples']) for r in rows)!=26837:
                raise ValueError('unexpected sample count')
    paths=[docs/(n+'.md') for n in names]+[media/n for n in assets]
    with ZipFile(dest,'x',ZIP_DEFLATED) as archive:
        for p in paths:
            archive.write(p,p.relative_to(docs).as_posix())
    with ZipFile(dest) as archive:
        if archive.testzip():
            raise ValueError('archive CRC')
        refs=0
        for n in archive.namelist():
            if not n.endswith(('.md','.html')):
                continue
            body=archive.read(n).decode('utf8')
            if re.search(r'(?i)password\s*=|BEGIN .*PRIVATE KEY|[a-z]:[\\/](?:Users|学习)|\.podtcp\.',body):
                raise ValueError('check sensitive data in '+n)
            links=re.findall(r'\]\(([^)]+)\)' if n.endswith('.md') else r'(?:href|src)="([^"]+)"',body)
            for link in links:
                if link.startswith('#'):continue
                target=(Path(n).parent/link).as_posix()
                if target not in archive.namelist():raise ValueError(target)
                refs+=1
        print(dest,len(paths),'files',refs,'local references verified')

if __name__=='__main__':
    from datetime import datetime
    package(docs.parents[1]/('计划12-知行合一答辩与技术资料-'+datetime.now().strftime('%Y%m%d-%H%M%S')+'.zip'))
