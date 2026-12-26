package lab.motion;

import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

/** Desktop, loopback only. Synthetic 15-degree turn and 50 Hz sample clock. */
public final class PreviewBench {
    public static void main(String[] args) throws Exception {
        int port=Integer.parseInt(args[0]);
        float[] q={1,0,0,0};
        for (int i=0;i<2;i++) {
            PreviewHttp http=new PreviewHttp(null,port);
            AtomicReference<String> outcome=new AtomicReference<>();
            LivePreview gesture=new LivePreview(http,(g,n,r)->outcome.set(r),System::nanoTime,System.nanoTime(),q);
            Thread worker=new Thread(gesture);
            worker.start();
            long began=System.nanoTime(), until=began+2_500_000_000L;
            for (long next=System.nanoTime()+20_000_000L;next<until && worker.isAlive();next+=20_000_000L) {
                while (System.nanoTime()<next) LockSupport.parkNanos(next-System.nanoTime());
                long now=System.nanoTime();
                double u=Math.max(0,Math.min(1,((now-began)/1e9-.30)/1.7));
                double half=Math.toRadians(7.5*(3*u*u-2*u*u*u));
                gesture.offer(now,new float[]{(float)Math.cos(half),(float)Math.sin(half),0,0});
            }
            long release=System.nanoTime();
            gesture.cancel("STOP");
            worker.join(1000);
            System.out.printf("window=%d release-to-result=%.1f ms status=%s%n",
                    http.poseWindow(),(System.nanoTime()-release)/1e6,outcome.get());
            if (!gesture.completed()) throw new AssertionError(outcome.get());
        }
    }
}
