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

    private boolean enabled;
    private long lastNs, candidateSince;
    private float[] previous;
    private int candidate;
    private Output last;

    Output reset(long ns, float[] pose, boolean enabled) {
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
            return release(q);
        }

        int axis = 1;
        for (int i = 2; i <= 3; i++) {
            if (Math.abs(q[i]) > Math.abs(q[axis])) axis = i;
        }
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
