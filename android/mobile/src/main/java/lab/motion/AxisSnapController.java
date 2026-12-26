package lab.motion;

/** Soft, optional projection of a slow relative rotation onto one calibrated phone axis. */
final class AxisSnapController {
    static final double ENTER_MIN_DEG = 3, EXIT_MIN_DEG = 2;
    static final double ENTER_MAX_DEG = 25, EXIT_MAX_DEG = 30;
    static final double ENTER_DOMINANCE = 0.98, EXIT_DOMINANCE = 0.96;
    static final double ENTER_SWING_DEG = 2.5, EXIT_SWING_DEG = 3.5;
    static final double ENTER_SPEED_DPS = 30, EXIT_SPEED_DPS = 50;
    static final long DWELL_NS = 150_000_000L, RAMP_NS = 150_000_000L;
    private static final String[] AXES = {"free", "X", "Y", "Z"};

    static final class Output {
        final float[] pose;
        final String state;
        final float weight;

        Output(float[] pose, String state, float weight) {
            this.pose = pose.clone();
            this.state = state;
            this.weight = weight;
        }
    }

    // A moving secondary component can be intentional even inside the swing gate.
    static final long TREND_NS = 400_000_000L;
    static final double SIDE_DEG = .50;
    static final double MAIN_RANGE_DEG = .45;
    static final double LINE_ERROR_DEG = .070;
    static final double DIAGONAL_MAX_DPS = 9.0;
    static final long DIAGONAL_NS = 900_000_000L;
    static final long FINE_WINDOW_NS=12_000_000_000L, FINE_MIN_NS=1_200_000_000L;
    static final double FINE_SIDE_DEG=.26, RETURN_DEG=.12;
    static final long RETURN_NS=600_000_000L;
    static final long DIAGONAL_MOVING_NS=2_100_000_000L;
    static final double STEADY_SIDE_DEG=.16;
    private long returnSince=-1;
    boolean preservingCompound() { return compound; }
    private static final class Point {
        final long ns;
        final double main, u, v;
        Point(long t, int axis, float[] q, double angle, double norm) {
            ns=t;
            double scale=Math.copySign(angle/norm,q[0]);
            main=scale*q[axis];
            u=scale*q[axis%3+1];
            v=scale*q[(axis+1)%3+1];
        }
    }
    private final java.util.ArrayDeque<Point> history=new java.util.ArrayDeque<>();
    private int observedAxis;
    private boolean compound;

    private void clearTrend() {
        history.clear();
        observedAxis=0;
        compound=false;
        returnSince=-1;
    }

    // Insist on progress mid-window: a step followed by a long hold is not a slow turn.
    private boolean progressed(Point a, Point b) {
        double x=b.u-a.u, y=b.v-a.v;
        for (Point m:history) {
            double t=(double)(m.ns-a.ns)/(b.ns-a.ns);
            if (t<.25) break;
            if (t>.75) continue;
            double progress=((m.u-a.u)*x+(m.v-a.v)*y)/(x*x+y*y);
            if (progress>.20 && progress<.80) return true;
        }
        return false;
    }

    private boolean observe(long ns,int axis,float[] q,double angle,double vector) {
        if (axis!=observedAxis) {
            clearTrend();
            observedAxis=axis;
        }
        Point now=new Point(ns,axis,q,angle,vector);
        if (compound) {
            if (Math.hypot(now.u,now.v)>RETURN_DEG) returnSince=-1;
            else if (returnSince<0) returnSince=ns;
            else if (ns-returnSince>=RETURN_NS) clearTrend();
            return compound;
        }
        while (!history.isEmpty() && ns-history.getLast().ns>FINE_WINDOW_NS)
            history.removeLast();
        double lo=now.main, hi=lo, path=0, lineError=0, peakRate=0;
        // Use sparse increments for fine motion so jitter does not accumulate at sensor rate.
        Point newer=now, coarse=now;
        double coarsePath=0;
        long movingNs=0;
        for (Point a:history) {
            lo=Math.min(lo,a.main);
            hi=Math.max(hi,a.main);
            path+=Math.hypot(newer.u-a.u,newer.v-a.v);
            if (newer.ns-a.ns>=40_000_000L)
                peakRate=Math.max(peakRate,Math.abs(newer.main-a.main)*1e9/(newer.ns-a.ns));
            // Count actual main-axis progress, not the stationary tail of a short turn.
            if (Math.abs(newer.main-a.main)*1e9>.5*(newer.ns-a.ns)) movingNs+=newer.ns-a.ns;
            newer=a;
            if (coarse.ns-a.ns>=240_000_000L) {
                coarsePath+=Math.hypot(coarse.u-a.u,coarse.v-a.v);
                coarse=a;
            }
            double ratio=a.main/now.main;
            lineError=Math.max(lineError,Math.hypot(a.u-ratio*now.u,a.v-ratio*now.v));
            if (ns-a.ns<TREND_NS) continue;
            double side=Math.hypot(now.u-a.u,now.v-a.v);
            boolean regular=ns-a.ns<=3_000_000_000L && side>=SIDE_DEG && side>=.85*path;
            boolean fine=ns-a.ns>=FINE_MIN_NS && side>=FINE_SIDE_DEG &&
                    side>=.88*(coarsePath+Math.hypot(coarse.u-a.u,coarse.v-a.v));
            boolean steady=ns-a.ns>=2_500_000_000L && hi-lo<=.15 && side>=STEADY_SIDE_DEG
                    && side>=.95*(coarsePath+Math.hypot(coarse.u-a.u,coarse.v-a.v));
            if (!regular && !fine && !steady) continue;
            // A lateral adjustment after settling, or a sustained diagonal from near zero.
            double growth=Math.hypot(now.u,now.v)-Math.hypot(a.u,a.v);
            if (growth<.8*side) continue;
            boolean diagonal=ns-a.ns>=DIAGONAL_NS && ratio>0 && ratio<=.35 && Math.abs(now.main-a.main)>=4
                    && peakRate<=DIAGONAL_MAX_DPS
                    && ((regular && side>=.06*Math.abs(now.main-a.main) && lineError<=LINE_ERROR_DEG)
                    || (fine && movingNs>=DIAGONAL_MOVING_NS && side>=.022*Math.abs(now.main-a.main) && lineError<=.035));
            if ((hi-lo<=MAIN_RANGE_DEG || diagonal) && progressed(a,now)) {
                compound=true;
                break;
            }
        }
        if (history.isEmpty() || ns-history.getFirst().ns>=50_000_000L)
            history.addFirst(now);
        return compound;
    }

    private boolean enabled;
    private long lastNs, candidateSince;
    private float[] previous;
    private int candidate;
    private Output last;

    Output reset(long ns, float[] pose, boolean enabled) {
        clearTrend();
        this.enabled = enabled;
        lastNs = ns;
        previous = pose.clone();
        return release(pose);
    }

    private Output release(float[] pose) {
        candidate = 0;
        last = new Output(pose, enabled ? "free" : "off", 0);
        return last;
    }

    // Each gate has a narrower entry range and a wider, tapered release range.
    private static double gate(double value, double exit, double enter) {
        return Math.max(0, Math.min(1, (value - exit) / (enter - exit)));
    }

    Output update(long ns, float[] q) {
        if (last == null) return reset(ns, q, true);
        if (ns <= lastNs) return last;
        long dt = ns - lastNs;
        if (!enabled || dt >= OneEuroQuaternionFilter.RESET_GAP_NS) return reset(ns, q, enabled);
        double speed = angleBetween(previous, q) * 1e9 / dt;
        lastNs = ns;
        previous = q.clone();
        double vector = Math.hypot(q[1], Math.hypot(q[2], q[3]));
        double angle = Math.toDegrees(2 * Math.atan2(vector, Math.abs(q[0])));
        if (angle <= EXIT_MIN_DEG || angle >= EXIT_MAX_DEG || speed >= EXIT_SPEED_DPS) {
            clearTrend();
            return release(q);
        }

        int axis = 1;
        for (int i = 2; i <= 3; i++) {
            if (Math.abs(q[i]) > Math.abs(q[axis])) axis = i;
        }
        boolean preserve = observe(ns,axis,q,angle,vector);
        double dominance = Math.abs(q[axis]) / vector;
        double offAxis = Math.hypot(q[axis % 3 + 1], q[(axis + 1) % 3 + 1]);
        double twistNorm = Math.hypot(q[0], q[axis]);
        double swing = Math.toDegrees(2 * Math.atan2(offAxis, twistNorm));
        double limit = gate(angle, EXIT_MIN_DEG, ENTER_MIN_DEG);
        limit = Math.min(limit, gate(angle, EXIT_MAX_DEG, ENTER_MAX_DEG));
        limit = Math.min(limit, gate(dominance, EXIT_DOMINANCE, ENTER_DOMINANCE));
        limit = Math.min(limit, gate(swing, EXIT_SWING_DEG, ENTER_SWING_DEG));
        limit = Math.min(limit, gate(speed, EXIT_SPEED_DPS, ENTER_SPEED_DPS));

        if (limit == 0 || (limit < 1 && (candidate != axis || last.weight == 0))) {
            return release(q);
        }
        if (preserve && (candidate!=axis || last.weight==0)) return release(q);
        if (axis != candidate) {
            candidate = axis;
            candidateSince = ns;
            last = new Output(q, "free", 0);
            return last;
        }
        long activeNs = ns - candidateSince - DWELL_NS;
        if (activeNs <= 0) {
            last = new Output(q, "free", 0);
            return last;
        }

        double weight = Math.min(limit, last.weight + (double) Math.min(dt, activeNs) / RAMP_NS);
        if (preserve) {
            weight=Math.min(limit,last.weight-(double)dt/RAMP_NS);
            if (weight<=0) return release(q);
        }
        // The closest single-axis twist is normalize([w, 0, ..., q_axis, ...]).
        // Both endpoints have the same twist; blending only shortens the swing.
        double[] twist = new double[4];
        twist[0] = q[0] / twistNorm;
        twist[axis] = q[axis] / twistNorm;
        double[] input = {q[0], q[1], q[2], q[3]};
        double[] blended = OneEuroQuaternionFilter.slerp(input, twist, weight);
        float[] pose = new float[4];
        for (int i = 0; i < 4; i++) pose[i] = (float) blended[i];
        last = new Output(pose, AXES[axis], (float) weight);
        return last;
    }

    private static double angleBetween(float[] a, float[] b) {
        double minus = 0, plus = 0;
        for (int i = 0; i < 4; i++) {
            double diff = (double) a[i] - b[i], sum = (double) a[i] + b[i];
            minus += diff * diff;
            plus += sum * sum;
        }
        return Math.toDegrees(4 * Math.asin(Math.min(1, Math.sqrt(Math.min(minus, plus)) / 2)));
    }
}
