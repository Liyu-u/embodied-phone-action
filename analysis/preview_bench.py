"""Windows desktop test. Uses local compiled APK classes with a mock delayed SSH wire."""
import io
import json
import os
from pathlib import Path
from queue import Queue
import subprocess
import sys
import threading
import time

root=Path(__file__).resolve().parents[1]
sys.path.insert(0,str(root.parent/'isaac-franka-control/simulation'))
from drive import AppOnly, Bridge, Remote
from phone import LocalServer
from live import Receiver
from ka_replay import angle


class Delayed:
    def __init__(self):
        self.rx=Receiver()
        self.queue=Queue()
        self.samples=[]
        self.round=0

    def sendall(self,data):
        msg=json.loads(data)
        t=time.monotonic()
        reply=self.rx.receive(msg)
        if msg["event"]=="start":
            self.round+=1
            self.samples=[]
        elif msg["event"]=="pose" and reply["status"]=="ack":
            self.samples.append(t)
            self.goal=angle(reply["goal"])
        elif msg["event"]=="stop" and len(self.samples)>1:
            hz=(len(self.samples)-1)/(self.samples[-1]-self.samples[0])
            print(f"{len(self.samples)} accepted, {hz:.2f} Hz, last target {self.goal:.2f} deg",flush=True)
        self.queue.put((t+.109,json.dumps(dict(reply,event="drive"))))

    def readline(self,size):
        due,data=self.queue.get(timeout=.19)
        time.sleep(max(0,due-time.monotonic()))
        return data

    def close(self):
        self.rx.stop("DISCONNECT")


def run():
    classes=root/"android/mobile/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes"
    jsonjar=next((Path.home()/".gradle/caches/modules-2/files-2.1/org.json/json").rglob("json-20160810.jar"))
    sdk=Path(os.environ.get("ANDROID_HOME","D:/Dev/Android/Sdk"))/"platforms/android-36/android.jar"
    out=root/"android/mobile/build/preview-bench"
    cp=os.pathsep.join(map(str,[out,classes,jsonjar,sdk]))
    subprocess.run(["javac","-cp",cp,"-d",str(out),str(root/"analysis/PreviewBench.java")],check=True)
    wire=Delayed()
    bridge=Bridge(Remote(wire,wire).exchange,io.StringIO(),pipeline=True)

    class Compare:
        def receive(self,msg):
            result=bridge.receive(msg)
            if wire.round==1:
                result.pop("pose_window",None)
            return result

    with wire.rx.watching(), LocalServer(("127.0.0.1",0),AppOnly) as server:
        server.receiver=Compare()
        threading.Thread(target=server.serve_forever,daemon=True).start()
        try:
            subprocess.run(["java","-Dsun.net.http.allowRestrictedHeaders=true","-Dfile.encoding=UTF-8","-cp",cp,"lab.motion.PreviewBench",str(server.server_port)],check=True,timeout=15)
        finally:
            server.shutdown()


if __name__=="__main__":
    run()
