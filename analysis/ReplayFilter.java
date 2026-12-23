package lab.motion;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/** Plain JVM bridge for offline comparisons. A timestamp alone starts a new session. */
public final class ReplayFilter {
    public static void main(String[] args) throws Exception {
        OneEuroQuaternionFilter filter = new OneEuroQuaternionFilter();
        AxisSnapController snap = new AxisSnapController();
        boolean withSnap = args.length == 1 && "--snap".equals(args[0]);
        BufferedReader input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.US_ASCII));
        String line;
        while ((line = input.readLine()) != null) {
            String[] fields = line.split(" ");
            long ns = Long.parseLong(fields[0]);
            if (fields.length == 1) {
                filter.reset(ns);
                snap.reset(ns, new float[] {1, 0, 0, 0}, true);
                continue;
            }
            float[] pose = new float[4];
            for (int i = 0; i < 4; i++) pose[i] = Float.parseFloat(fields[i + 1]);
            // A fifth field marks an already filtered phone recording.
            float[] q = fields.length == 6 && "filtered".equals(fields[5]) ? pose : filter.update(ns, pose);
            String row = values(q);
            if (withSnap) {
                AxisSnapController.Output out = snap.update(ns, q);
                row += " " + values(out.pose) + " " + out.state + " " + out.weight;
            }
            System.out.println(row);
        }
    }

    private static String values(float[] q) {
        return q[0] + " " + q[1] + " " + q[2] + " " + q[3];
    }
}
