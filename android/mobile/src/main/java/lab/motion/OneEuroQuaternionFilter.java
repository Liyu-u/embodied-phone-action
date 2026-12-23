package lab.motion;

/** Causal One Euro adaptation on unit rotations. Speed is in degrees per second. */
final class OneEuroQuaternionFilter {
    static final double MIN_CUTOFF_HZ = 0.5;
    static final double BETA_HZ_PER_DEG_S = 1.0;
    static final double SPEED_CUTOFF_HZ = 1.0;
    static final long RESET_GAP_NS = 200_000_000L;

    private double[] previous;
    private double[] filtered;
    private double speed;
    private long timestampNs;

    void reset(long calibrationNs) {
        timestampNs = calibrationNs;
        previous = filtered = new double[] {1, 0, 0, 0};
        speed = 0;
    }

    float[] update(long sampleNs, float[] relativeWxyz) {
        if (previous != null && sampleNs <= timestampNs) return snapshot();
        double[] current = {relativeWxyz[0], relativeWxyz[1], relativeWxyz[2], relativeWxyz[3]};
        normalize(current);
        long elapsed = sampleNs - timestampNs;
        if (previous == null || elapsed >= RESET_GAP_NS) {
            filtered = current;
            speed = 0;
        } else {
            double dt = elapsed * 1e-9;
            align(previous, current);
            double instant = Math.toDegrees(2 * arc(previous, current)) / dt;
            speed += alpha(SPEED_CUTOFF_HZ, dt) * (instant - speed);
            double cutoff = MIN_CUTOFF_HZ + BETA_HZ_PER_DEG_S * speed;
            filtered = slerp(filtered, current, alpha(cutoff, dt));
        }
        previous = current;
        timestampNs = sampleNs;
        return snapshot();
    }

    private float[] snapshot() {
        return new float[] {(float) filtered[0], (float) filtered[1],
                (float) filtered[2], (float) filtered[3]};
    }

    private static double alpha(double hz, double dt) {
        double k = 2 * Math.PI * hz * dt;
        return k / (1 + k);
    }

    private static void normalize(double[] q) {
        double squared = 0;
        for (double v : q) squared += v * v;
        if (!Double.isFinite(squared) || squared < 1e-16) {
            throw new IllegalArgumentException("Invalid quaternion");
        }
        double norm = Math.sqrt(squared);
        for (int i = 0; i < 4; i++) q[i] /= norm;
    }

    private static void align(double[] reference, double[] q) {
        double dot = 0;
        for (int i = 0; i < 4; i++) dot += reference[i] * q[i];
        if (dot < 0) {
            for (int i = 0; i < 4; i++) q[i] = -q[i];
        }
    }

    // Half the physical angle. Chord length keeps sub-degree changes near identity.
    private static double arc(double[] a, double[] b) {
        double squared = 0;
        for (int i = 0; i < 4; i++) {
            double delta = a[i] - b[i];
            squared += delta * delta;
        }
        return 2 * Math.asin(Math.min(1, Math.sqrt(squared) / 2));
    }

    static double[] slerp(double[] from, double[] target, double weight) {
        double[] next = target.clone();
        align(from, next);
        double theta = arc(from, next);
        double left = 1 - weight;
        double right = weight;
        if (theta >= 1e-6) {
            double denominator = Math.sin(theta);
            left = Math.sin((1 - weight) * theta) / denominator;
            right = Math.sin(weight * theta) / denominator;
        }
        for (int i = 0; i < 4; i++) next[i] = left * from[i] + right * next[i];
        normalize(next);
        return next;
    }
}
