"""Replay real static windows plus deterministic angular drift in the APK calibration code."""
import os
from pathlib import Path
import subprocess
import tempfile

ROOT=Path(__file__).resolve().parents[1]


def run():
    paths=sorted((ROOT.parent/"数据").glob("*静止*.zip"))
    if len(paths)!=3:
        raise ValueError("Expected three static archives")
    jar=next((Path.home()/".gradle/caches/modules-2/files-2.1/org.json/json").rglob("json-20160810.jar"))
    with tempfile.TemporaryDirectory() as temp:
        cp=os.pathsep.join([temp,str(jar)])
        subprocess.run(["javac","-encoding","UTF-8","-cp",cp,"-d",temp,
                        ROOT/"analysis/CalibrationBench.java",
                        ROOT/"android/mobile/src/main/java/lab/motion/StableCalibration.java"],check=True)
        body=subprocess.check_output(["java","-Dfile.encoding=UTF-8","-cp",cp,
                                      "lab.motion.CalibrationBench",*paths],encoding="utf8")
    header="file,drift_dps,windows,spread_pass,drift_flag,accepted,max_rms,max_peak"
    dest=ROOT/"docs/axis-snap/calibration-v2.csv"
    dest.write_text(header+chr(10)+body,encoding="utf-8-sig")
    print(body)


if __name__=="__main__":
    run()
