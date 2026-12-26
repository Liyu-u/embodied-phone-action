package lab.motion;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Owned by the serial sender. Time is measured on the phone, never on the SSH host. */
final class ArmTrace {
    final String id;
    final Experiment experiment;
    final long origin;
    private final JSONArray samples;
    private JSONArray execution;
    private String outcome = "not_run", mode = "";

    ArmTrace(String id, long origin) {
        this.id = id;
        experiment=new Experiment(id);
        this.origin = origin;
        samples = new JSONArray();
        execution = new JSONArray();
    }

    ArmTrace(String data) throws JSONException {
        JSONObject o = new JSONObject(data);
        id = o.getString("session_id");
        experiment=new Experiment(id);
        experiment.restore(o);
        origin = o.getLong("origin_ns");
        samples = o.getJSONArray("samples");
        execution = o.getJSONArray("execution");
        outcome = o.getString("outcome");
        mode = o.getString("mode");
    }

    static float[] read(JSONArray a) throws JSONException {
        if (a.length()!=4) throw new JSONException("wxyz");
        double norm = 0;
        float[] q = new float[4];
        for (int i=0;i<4;i++) {
            q[i]=(float)a.getDouble(i);
            norm += (double)q[i]*q[i];
        }
        if (!(Math.abs(norm-1)<0.0002)) throw new JSONException("norm");
        return q;
    }

    String json() {
        try {
            return experiment.attach(new JSONObject().put("session_id",id).put("origin_ns",origin)
                    .put("frame","simulation_world_wxyz").put("samples",samples)
                    .put("mode",mode).put("outcome",outcome).put("execution",execution)).toString();
        } catch (JSONException e) { throw new IllegalStateException(e); }
    }

    void add(boolean replay,String event,long ns,long received,float[] actual,long steps,float[] cmd) {
        try {
            JSONObject row = new JSONObject().put("event",event).put("received_ns",received)
                    .put("phone_ns",ns==0 ? received : ns);
            if (actual != null) row.put("actual",new JSONArray(actual)).put("steps",steps);
            if (cmd != null) row.put("command_relative",new JSONArray(cmd));
            (replay ? execution : samples).put(row);
        } catch (JSONException e) { throw new IllegalArgumentException(e); }
    }

    void beginRun(boolean target) {
        execution = new JSONArray();
        mode = target ? "confirmed" : "full";
        outcome = "running";
    }

    void finish(String result) { outcome = result; }

    List<ArmPlayer.Point> path(boolean target) throws JSONException, IOException {
        int end = samples.length()-1;
        if (target) {
            while (end>=0 && !"confirm".equals(samples.getJSONObject(end).getString("event"))) end--;
            if (end<0) throw new IOException("没有确认目标");
        }
        List<ArmPlayer.Point> path = new ArrayList<>();
        boolean moving = false, pose = false;
        long previous = origin;
        for (int i=0;i<=end;i++) {
            JSONObject row = samples.getJSONObject(i);
            String event = row.getString("event");
            if (!row.has("actual") || (i==0 && !event.equals("calibrate")))
                throw new IOException("仿真反馈不完整");
            if ("start".equals(event)) {
                if (moving) throw new IOException("缺少停止反馈");
                moving = true;
            }
            if ("pose".equals(event)) pose = true;
            if ("stop".equals(event)) moving = false;
            long time = Math.max(previous,row.getLong("received_ns"));
            // A marker may be added well after saving. Don't replay time spent in menus.
            long duration = time-previous;
            if ("home".equals(event) || "confirm".equals(event))
                duration = Math.min(duration,500_000_000L);
            path.add(new ArmPlayer.Point(duration,read(row.getJSONArray("actual")),"pose".equals(event)));
            previous = time;
        }
        if (moving || path.isEmpty() || (!pose && !target)) throw new IOException("没有完整仿真轨迹");
        return path;
    }
}
