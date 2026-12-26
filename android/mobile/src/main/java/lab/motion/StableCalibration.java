package lab.motion;

import java.util.ArrayDeque;
import java.util.Locale;

/** Only accessed on the sensor/UI thread. Angular spread is in degrees. */
final class StableCalibration {
    private static final class Point {
        final long ns;
        final float[] q;
        Point(long t,float[] pose) { ns=t; q=pose.clone(); }
    }
    private final ArrayDeque<Point> samples = new ArrayDeque<>();
    void clear() { samples.clear(); }

    void offer(long ns,float[] q) {
        if (!samples.isEmpty()) {
            long gap=ns-samples.getLast().ns;
            if (gap<=0) return;
            if (gap>80_000_000L) clear();
        }
        samples.addLast(new Point(ns,q));
        while (samples.size()>256 || ns-samples.getFirst().ns>400_000_000L)
            samples.removeFirst();
    }

    private static double dot(float[] a,float[] b) {
        double sum=0;
        for (int i=0;i<4;i++) sum+=(double)a[i]*b[i];
        return sum;
    }

    static final class Result {
        final float[] base;
        final double rms, peak, spanMs, driftDps, trendFit;
        final int count;
        Result(float[] q,double r,double p,double ms,int n,double drift,double fit) {
            driftDps=drift; trendFit=fit;
            base=q; rms=r; peak=p; spanMs=ms; count=n;
        }
        boolean drifting() { return driftDps>=.45 && trendFit>=.70; }
        boolean stable() { return rms<=0.15 && peak<=0.35 && !drifting(); }
        String json() {
            return String.format(Locale.US,
                    "{\"method\":\"aligned_mean_trend_v2\",\"samples\":%d,\"span_ms\":%.3f,"+
                    "\"rms_deg\":%.6f,\"peak_deg\":%.6f,\"stable\":%b,"+
                    "\"drift_dps\":%.6f,\"trend_fit\":%.6f,\"drifting\":%b,"+
                    "\"base_wxyz\":[%.9f,%.9f,%.9f,%.9f]}",
                    count,spanMs,rms,peak,stable(),driftDps,trendFit,drifting(),base[0],base[1],base[2],base[3]);
        }
    }

    Result evaluate(long now) {
        if (samples.size()<8) return null;
        long end=samples.getLast().ns, span=end-samples.getFirst().ns;
        if (span<300_000_000L || now<end || now-end>=200_000_000L) return null;
        float[] ref=samples.getLast().q, mean=new float[4];
        double[] sum=new double[4];
        for (Point s:samples) {
            int sign=dot(ref,s.q)<0?-1:1;
            for(int i=0;i<4;i++) sum[i]+=sign*s.q[i];
        }
        double norm=0;
        for(double v:sum) norm+=v*v;
        if (!(norm>1e-9)) return null;
        for(int i=0;i<4;i++) mean[i]=(float)(sum[i]/Math.sqrt(norm));
        double squares=0, peak=0;
        for (Point s:samples) {
            double cosine=Math.abs(dot(mean,s.q))/Math.sqrt(dot(mean,mean)*dot(s.q,s.q));
            double deg=Math.toDegrees(2*Math.acos(Math.min(1,cosine)));
            if (!Double.isFinite(deg)) return null;
            squares+=deg*deg;
            peak=Math.max(peak,deg);
        }
        // Fit sign-aligned quaternion components against actual sample times.
        // At calibration-scale angles, twice the chord slope is angular speed in rad/s.
        double center=0;
        for (Point p:samples) center+=(p.ns-end)*1e-9;
        center/=samples.size();
        double xx=0, yy=0, xy2=0;
        double[] xy=new double[4];
        for (Point p:samples) {
            double x=(p.ns-end)*1e-9-center;
            xx+=x*x;
            int sign=dot(mean,p.q)<0 ? -1 : 1;
            for (int i=0;i<4;i++) {
                double y=sign*p.q[i]-sum[i]/samples.size();
                yy+=y*y;
                xy[i]+=x*y;
            }
        }
        for (double v:xy) xy2+=v*v;
        double drift=Math.toDegrees(2*Math.sqrt(xy2)/xx);
        double fit=yy>1e-18 ? Math.min(1,xy2/(xx*yy)) : 0;
        return new Result(mean,Math.sqrt(squares/samples.size()),peak,span/1e6,samples.size(),drift,fit);
    }
}
