package lab.motion;

import java.io.IOException;
import java.util.List;
import java.util.function.LongSupplier;

/** Replay actual wrist orientations through the same guarded clutch protocol. */
final class ArmPlayer {
    static final class Point {
        final long duration;
        final float[] q;
        final boolean sample;
        Point(long duration, float[] q) { this(duration,q,false); }
        Point(long duration,float[] q,boolean sample) {
            this.duration=duration;
            this.q=q;
            this.sample=sample;
        }
    }
    interface Link extends LivePreview.Wire {
        float[] actual();
    }
    private final LongSupplier clock;
    private volatile boolean cancelled;
    ArmPlayer(LongSupplier clock) { this.clock=clock; }
    private volatile Link current;
    void cancel() {
        cancelled=true;
        Link active=current;
        if (active!=null) active.requestStop();
    }
    private void check() throws IOException {
        if (cancelled) throw new IOException("已停止");
    }
    static double distance(float[] a,float[] b) {
        float[] d=Main.relativeQuaternion(a,b);
        return Math.toDegrees(2*Math.atan2(Math.hypot(d[1],Math.hypot(d[2],d[3])),Math.abs(d[0])));
    }
    static float[] blend(float[] a,float[] b,double fraction) {
        double dot=0, norm=0;
        for(int i=0;i<4;i++) dot+=(double)a[i]*b[i];
        float[] out=new float[4];
        for(int i=0;i<4;i++) {
            out[i]=(float)((1-fraction)*a[i]+fraction*(dot<0?-b[i]:b[i]));
            norm+=(double)out[i]*out[i];
        }
        for(int i=0;i<4;i++) out[i]/=Math.sqrt(norm);
        return out;
    }

    void play(List<Point> path, Link link) throws IOException,InterruptedException {
        int index=0;
        long began=clock.getAsLong(), elapsed=0;
        while(index<path.size()) {
            check();
            long previous=clock.getAsLong();
            current=link;
            String session=link.start(previous);
            try {
                float[] base=link.actual(), command=base;
                if(base==null) throw new IOException("缺少机械臂反馈");
                int seq=0;
                while(index<path.size()) {
                    check();
                    long now=clock.getAsLong(), dt=now-previous;
                    if(now-began>150_000_000_000L) throw new IOException("回放超时");
                    if(dt>=200_000_000L) throw new IOException("回放通信超时");
                    if(dt<50_000_000L) { Thread.sleep(5); continue; }
                    elapsed+=dt;
                    double limit=35*dt/1e9;
                    // Merge only overdue samples, preserving every marker and the arc budget.
                    double budget=limit;
                    float[] cursor=command;
                    while(index>0 && index+1<path.size() && path.get(index).sample) {
                        Point here=path.get(index), next=path.get(index+1);
                        if (elapsed<here.duration+next.duration) break;
                        budget-=distance(cursor,here.q);
                        if (budget<distance(here.q,next.q)) break;
                        elapsed-=here.duration;
                        cursor=here.q;
                        index++;
                    }
                    Point point=path.get(index);
                    // Return to the recorded base before starting the demonstration clock.
                    long duration=index==0 ? 0 : point.duration;
                    float[] desired=elapsed>=duration ? point.q :
                            blend(path.get(index-1).q,point.q,(double)elapsed/duration);
                    double delta=distance(command,desired);
                    command=delta<=limit ? desired : blend(command,desired,limit/delta);
                    if(distance(base,command)>42) break; // re-engage, preserving the fixed safety limit
                    check();
                    link.pose(session,++seq,now,Main.relativeQuaternion(base,command));
                    previous=now;
                    if(link.actual()==null) throw new IOException("缺少机械臂反馈");
                    if(elapsed>=duration && delta<=limit &&
                            ((index>0 && index<path.size()-1) || distance(link.actual(),point.q)<0.25)) {
                        elapsed=index==0 ? 0 : Math.min(dt,elapsed-duration);
                        index++;
                    }
                }
            } finally {
                current=null;
                link.stop(session);
            }
            check();
            if(link.actual()==null || (index==path.size() &&
                    distance(link.actual(),path.get(index-1).q)>0.5)) throw new IOException("未到达目标");
        }
    }
}
