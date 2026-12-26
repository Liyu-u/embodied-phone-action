package lab.motion;

import org.json.JSONException;
import org.json.JSONObject;

/** Session-local telemetry. No control tokens or JPEG payloads are retained. */
final class Experiment {
    private static final String[] FIELDS={"source","boot","goal","actual","steps","total_deg","joints_rad",
            "position_m","offset_mm","error_deg","off_axis_deg","hold_ms","hold_drift_deg",
            "hold_drift_mm","first_motion_ms","response_seq","stop_verified","stop_drift_deg",
            "stop_drift_mm","stop_speed_rad_s","stop_error"};
    private final String id;
    private final StringBuilder feedback=new StringBuilder(), network=new StringBuilder();
    private final StringBuilder video=new StringBuilder();
    private int dropped, pending;
    synchronized void beginRequest() { pending++; }
    Experiment(String id) { this.id=id; }
    void restore(JSONObject o) {
        feedback.append(o.optString("feedback_lines",""));
        network.append(o.optString("network_lines",""));
        video.append(o.optString("video_lines",""));
        dropped=o.optInt("omitted_rows")+o.optInt("pending_requests");
    }
    private void append(StringBuilder dest,JSONObject row) {
        if (dest.length()>=4000000) { dropped++; return; }
        dest.append(row).append('\n');
    }
    synchronized void exchange(String phase,String event,int seq,long sent,long received,JSONObject ack,String failure) {
        exchange(phase,event,seq,sent,received,ack,failure,null,0);
    }
    synchronized void exchange(String phase,String event,int seq,long sent,long received,JSONObject ack,
                               String failure,String gestureId,long markerNs) {
        if (pending>0) pending--;
        try {
            JSONObject row=new JSONObject().put("session",id).put("phase",phase).put("event",event)
                    .put("gesture_id",gestureId).put("seq",seq).put("sent_ns",sent).put("received_ns",received)
                    .put("elapsed_ms",(received-sent)/1e6);
            if (markerNs>0) row.put("marker_ns",markerNs);
            if (ack!=null) {
                row.put("rtt_ms",(received-sent)/1e6).put("status",ack.optString("status"))
                        .put("release_ack_ms",ack.opt("release_ack_ms"))
                        .put("ack_seq",ack.opt("seq")).put("reason",ack.opt("reason"))
                        .put("last",ack.opt("last"));
            }
            row.put("failure",failure);
            append(network,row);
            if (!"SUPERSEDED".equals(failure) && ack!=null && (ack.has("actual") || ack.has("stop_verified"))) {
                for(String key:FIELDS) if(ack.has(key)) row.put(key,ack.get(key));
                append(feedback,row);
            }
        } catch (JSONException invalid) { dropped++; }
    }
    synchronized void frame(long ns,JSONObject meta,double decode,double queue,boolean stale) {
        try {
            JSONObject row=new JSONObject().put("session",id).put("event","video")
                    .put("received_ns",ns).put("stale",stale);
            if (meta!=null) {
                row.put("seq",meta.optLong("seq")).put("decode_ms",decode).put("ui_queue_ms",queue)
                        .put("tracking",meta.optBoolean("tracking"));
                for(String key:new String[]{"render_ms","encode_ms","age_ms","fixture"})
                    if(meta.has(key)) row.put(key,meta.get(key));
            }
            append(video,row);
        } catch (JSONException invalid) { dropped++; }
    }
    synchronized JSONObject attach(JSONObject o) throws JSONException {
        return o.put("pending_requests",pending).put("feedback_lines",feedback.toString()).put("network_lines",network.toString())
                .put("video_lines",video.toString()).put("omitted_rows",dropped);
    }
}
