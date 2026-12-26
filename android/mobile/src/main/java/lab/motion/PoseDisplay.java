package lab.motion;

import java.util.Locale;

/** Shortest rotation vector in calibrated phone coordinates, in degrees. */
final class PoseDisplay {
    static double[] degrees(float[] q) {
        if (q == null || q.length != 4) throw new IllegalArgumentException();
        double n = Math.hypot(q[1], Math.hypot(q[2], q[3]));
        if (!(Math.abs(Math.hypot(q[0], n)-1) < .001)) throw new IllegalArgumentException();
        if (n == 0) return new double[4];
        double angle = Math.toDegrees(2*Math.atan2(n, Math.abs(q[0])));
        // Resolve q vs -q, including the ambiguous half turn.
        int pivot = 0;
        while (q[pivot] == 0) pivot++;
        double factor = Math.copySign(angle/n, q[pivot]);
        return new double[]{angle, q[1]*factor, q[2]*factor, q[3]*factor};
    }

    private static String component(double x) {
        return Math.abs(x)<.005 ? "0°" : String.format(Locale.US,"%+.2f°",x);
    }

    static String format(float[] q, boolean replay) {
        double[] d = degrees(q);
        return String.format(Locale.US,"%s %.2f° · 旋转向量\nX %s   Y %s   Z %s",
                replay ? "回放角度" : "偏移角度", d[0],
                component(d[1]), component(d[2]), component(d[3]));
    }

    static String replay(String frame) {
        try {
            String[] values=frame.replace("[","").replace("]","").trim().split("\\s*,\\s*");
            if (values.length!=4) return "回放姿态无效";
            float[] q=new float[4];
            for(int i=0;i<4;i++) q[i]=Float.parseFloat(values[i]);
            return format(q,true);
        } catch(IllegalArgumentException e) {
            return "回放姿态无效";
        }
    }
}
