package lab.motion;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Builds the self-contained, versioned P0 session archive. */
public final class P0SessionExporter {
    private P0SessionExporter() {}

    public static final class Meta {
        public String manufacturer = "";
        public String model = "";
        public String androidRelease = "";
        String calibrationJson, stopReason;
        int snapVersion = 3;
        public String sensorName = "";
        public String sensorVendor = "";
        public String captureMode = "sensor_events";
        public int sdkInt;
        public int sensorType;
        public int sensorDelayUs;
        public float sensorMaxRange;
        public float sensorResolution;
        public boolean sensorFallback;
    }

    public static final class Event {
        public final long tNs;
        public final long rawTimestampNs;
        public final String event;
        public final boolean enabled;
        public final int accuracy;
        public final float[] qWxyz;
        public final float[] qRawWxyz;
        public final float[] qFilteredWxyz;
        final AxisSnapController.Output output;
        // Null for legacy recordings whose press/ACK history cannot be recovered.
        final Boolean held, tracking;

        public Event(
                long tNs,
                long rawTimestampNs,
                String event,
                boolean enabled,
                int accuracy,
                float[] qWxyz,
                float[] qRawWxyz) {
            this(tNs, rawTimestampNs, event, enabled, accuracy, qWxyz, qRawWxyz, null);
        }

        public Event(
                long tNs,
                long rawTimestampNs,
                String event,
                boolean enabled,
                int accuracy,
                float[] qWxyz,
                float[] qRawWxyz,
                float[] qFilteredWxyz) {
            this(tNs, rawTimestampNs, event, enabled, accuracy, qWxyz, qRawWxyz, qFilteredWxyz, null);
        }

        Event(long tNs, long rawTimestampNs, String event, boolean enabled, int accuracy,
                float[] qWxyz, float[] qRawWxyz, float[] qFilteredWxyz,
                AxisSnapController.Output output) {
            this(tNs, rawTimestampNs, event, enabled, accuracy, qWxyz, qRawWxyz,
                    qFilteredWxyz, output, null, null);
        }

        Event(long tNs, long rawTimestampNs, String event, boolean enabled, int accuracy,
                float[] qWxyz, float[] qRawWxyz, float[] qFilteredWxyz,
                AxisSnapController.Output output, Boolean held, Boolean tracking) {
            if (Boolean.TRUE.equals(tracking) && !Boolean.TRUE.equals(held))
                throw new IllegalArgumentException("Tracking without a press");
            this.held = held;
            this.tracking = tracking;
            this.tNs = Math.max(0L, tNs);
            this.rawTimestampNs = rawTimestampNs;
            this.event = event;
            this.enabled = enabled;
            this.accuracy = accuracy;
            this.qWxyz = qWxyz.clone();
            this.qRawWxyz = qRawWxyz.clone();
            this.qFilteredWxyz = qFilteredWxyz == null ? null : qFilteredWxyz.clone();
            this.output = output;
        }

        void appendLocalRow(StringBuilder data) {
            data.append(tNs).append(';').append(rawTimestampNs).append(';').append(event)
                    .append(';').append(enabled ? '1' : '0').append(';').append(accuracy);
            appendPose(data, qWxyz);
            appendPose(data, qRawWxyz);
            if (qFilteredWxyz != null) appendPose(data, qFilteredWxyz);
            if (output != null) {
                appendPose(data, output.pose);
                data.append(';').append(output.state).append(';').append(output.weight);
            }
            if (held != null && tracking != null && output != null)
                data.append(';').append(held ? 1 : 0).append(';').append(tracking ? 1 : 0);
            data.append('\n');
        }

        private static void appendPose(StringBuilder data, float[] q) {
            data.append(';').append(q[0]).append(',').append(q[1])
                    .append(',').append(q[2]).append(',').append(q[3]);
        }

        private static float[] parsePose(String text) {
            String[] parts = text.split(",");
            if (parts.length != 4) throw new IllegalArgumentException();
            float[] pose = new float[4];
            for (int i = 0; i < 4; i++) pose[i] = Float.parseFloat(parts[i]);
            return pose;
        }

        static Event fromLocalRow(String line) {
            String[] parts = line.split(";");
            if (parts.length != 7 && parts.length != 8 && parts.length != 11 && parts.length != 13) {
                throw new IllegalArgumentException("Unexpected local event length: "+parts.length+" fields, "+line.length()+" chars");
            }
            AxisSnapController.Output output = parts.length >= 11
                    ? new AxisSnapController.Output(parsePose(parts[8]), parts[9], Float.parseFloat(parts[10]))
                    : null;
            return new Event(Long.parseLong(parts[0]), Long.parseLong(parts[1]), parts[2],
                    "1".equals(parts[3]), Integer.parseInt(parts[4]), parsePose(parts[5]),
                    parsePose(parts[6]), parts.length >= 8 ? parsePose(parts[7]) : null, output,
                    parts.length == 13 ? "1".equals(parts[11]) : null,
                    parts.length == 13 ? "1".equals(parts[12]) : null);
        }
    }

    public static String newSessionId(long epochMs) {
        SimpleDateFormat format = new SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.US);
        format.setTimeZone(TimeZone.getTimeZone("UTC"));
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        return "ka-" + format.format(new Date(epochMs)) + "-" + suffix;
    }

    public static String exportFileName(long epochMs) {
        SimpleDateFormat format = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US);
        return "ka-motion-" + format.format(new Date(epochMs)) + ".zip";
    }

    static boolean complete(String reason) {
        return "manual".equals(reason) || "export".equals(reason) || "duration_limit".equals(reason);
    }

    static Event stopAfter(Event e) {
        return new Event(e.tNs,e.rawTimestampNs,"stop",false,e.accuracy,e.qWxyz,e.qRawWxyz,
                e.qFilteredWxyz,e.output,false,false);
    }

    static boolean recover(List<Event> events) {
        if (events.stream().noneMatch(e -> "sample".equals(e.event)) ||
                "stop".equals(events.get(events.size()-1).event)) return false;
        events.add(stopAfter(events.get(events.size()-1)));
        return true;
    }

    private static void unit(float[] q) {
        double n=0;
        for (float x:q) n+=(double)x*x;
        if (q.length!=4 || !(Math.abs(Math.sqrt(n)-1)<1e-4))
            throw new IllegalArgumentException("无效姿态");
    }

    static void validate(List<Event> events) {
        if (events.size()<3) throw new IllegalArgumentException("记录不完整");
        Event first=events.get(0), last=null;
        if (!"calibrate".equals(first.event) || first.enabled || first.tNs!=0 ||
                !"stop".equals(events.get(events.size()-1).event))
            throw new IllegalArgumentException("记录边界错误");
        for (int i=0; i<events.size(); i++) {
            Event e=events.get(i);
            unit(e.qWxyz);
            unit(e.qRawWxyz);
            if (e.qFilteredWxyz!=null) unit(e.qFilteredWxyz);
            if (e.output!=null) unit(e.output.pose);
            if ((first.output==null)!=(e.output==null) ||
                    (first.qFilteredWxyz==null)!=(e.qFilteredWxyz==null) ||
                    (e.output!=null && e.qFilteredWxyz==null) ||
                    e.rawTimestampNs-first.rawTimestampNs!=e.tNs)
                throw new IllegalArgumentException("姿态字段或时间戳不一致");
            if (i==0) {
                for (float[] q:new float[][]{e.qWxyz,e.qFilteredWxyz,e.output==null?null:e.output.pose})
                    if (q!=null && Math.hypot(q[1],Math.hypot(q[2],q[3]))>8.72e-6)
                        throw new IllegalArgumentException("校准帧不是零姿态");
                continue;
            }
            if ("sample".equals(e.event)) {
                long gap=e.tNs-(last==null ? 0 : last.tNs);
                if (!e.enabled || gap<=0 || gap>=200_000_000L)
                    throw new IllegalArgumentException("采样中断");
                last=e;
            } else if (last==null || e.tNs!=last.tNs ||
                    !("home".equals(e.event) || "confirm".equals(e.event) ||
                    ("stop".equals(e.event) && !e.enabled && i==events.size()-1)) ||
                    !Arrays.equals(e.qWxyz,last.qWxyz) || !Arrays.equals(e.qRawWxyz,last.qRawWxyz) ||
                    !Arrays.equals(e.qFilteredWxyz,last.qFilteredWxyz) ||
                    (e.output!=null && !Arrays.equals(e.output.pose,last.output.pose)))
                throw new IllegalArgumentException("标记与采样不一致");
        }
    }

    public static byte[] buildZip(
            String sessionId, long createdEpochMs, Meta meta, List<Event> events) throws IOException {
        return buildZip(sessionId, createdEpochMs, meta, events, null);
    }

    static byte[] buildZip(String sessionId, long createdEpochMs, Meta meta,
            List<Event> events, String evidence) throws IOException {
        boolean filtered = events.stream().anyMatch(e -> e.qFilteredWxyz != null);
        boolean hasOutput = events.stream().anyMatch(e -> e.output != null);
        String metaJson = buildMeta(sessionId, createdEpochMs, meta, filtered, hasOutput);
        String framesJsonl = buildFrames(sessionId, events);
        String extraFiles = "";

        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes, StandardCharsets.UTF_8)) {
            put(zip, "meta.json", metaJson);
            put(zip, "frames.jsonl", framesJsonl);
            if (evidence != null) {
                try {
                    org.json.JSONObject sim=new org.json.JSONObject(evidence);
                    if (!sessionId.equals(sim.getString("session_id"))) throw new IOException("Session mismatch");
                    String feedback=sim.optString("feedback_lines","");
                    String network=sim.optString("network_lines","")+sim.optString("video_lines","");
                    sim.remove("feedback_lines");
                    sim.remove("network_lines");
                    sim.remove("video_lines");
                    extraFiles = ", \"simulation.json\"";
                    if (!network.isEmpty() || !feedback.isEmpty()) {
                        put(zip,"feedback.jsonl",feedback);
                        put(zip,"network.jsonl",network);
                        extraFiles += ", \"feedback.jsonl\", \"network.jsonl\"";
                        sim.put("metrics_version",sim.has("pending_requests") ? 2 : 1);
                        put(zip,"simulation.json",sim.toString());
                    } else put(zip,"simulation.json",evidence);
                } catch (org.json.JSONException invalid) { throw new IOException(invalid); }
            }
            put(zip, "result.json", buildResult(sessionId, meta, events, extraFiles));
        }
        return bytes.toByteArray();
    }

    private static void put(ZipOutputStream zip, String name, String content) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    private static String buildMeta(String sessionId, long createdEpochMs, Meta meta,
            boolean filtered, boolean hasOutput) {
        StringBuilder out = new StringBuilder(1024);
        out.append("{\n");
        out.append("  \"v\": 1,\n");
        out.append("  \"session\": ").append(quote(sessionId)).append(",\n");
        out.append("  \"created_utc\": ").append(quote(isoUtc(createdEpochMs))).append(",\n");
        out.append("  \"capture_mode\": ").append(quote(meta.captureMode)).append(",\n");
        out.append("  \"device\": {")
                .append("\"manufacturer\": ").append(quote(meta.manufacturer)).append(", ")
                .append("\"model\": ").append(quote(meta.model)).append(", ")
                .append("\"android_release\": ").append(quote(meta.androidRelease)).append(", ")
                .append("\"sdk_int\": ").append(meta.sdkInt)
                .append("},\n");
        if (meta.calibrationJson != null)
            out.append("  \"calibration_quality\": ").append(meta.calibrationJson).append(",\n");
        String sensorName =
                meta.sensorType == 15
                        ? "TYPE_GAME_ROTATION_VECTOR"
                        : "TYPE_ROTATION_VECTOR";
        if (meta.captureMode.equals("legacy_ui_samples")) {
            sensorName = "legacy_preview_samples";
        }
        out.append("  \"sensor\": {")
                .append("\"type_code\": ").append(meta.sensorType).append(", ")
                .append("\"type_name\": ").append(quote(sensorName)).append(", ")
                .append("\"name\": ").append(quote(meta.sensorName)).append(", ")
                .append("\"vendor\": ").append(quote(meta.sensorVendor)).append(", ")
                .append("\"delay_us\": ").append(meta.sensorDelayUs).append(", ")
                .append("\"max_range\": ").append(number(meta.sensorMaxRange)).append(", ")
                .append("\"resolution\": ").append(number(meta.sensorResolution)).append(", ")
                .append("\"fallback\": ").append(meta.sensorFallback)
                .append("},\n");
        if (meta.stopReason!=null) out.append("  \"capture_contract\": 2,\n");
        out.append("  \"frame\": \"phone_calibrated\",\n");
        out.append("  \"quaternion_order\": \"wxyz\",\n");
        if (filtered) {
            out.append("  \"pose_filter\": {\"algorithm\": \"one_euro_slerp_v1\", ")
                    .append("\"min_cutoff_hz\": ").append(OneEuroQuaternionFilter.MIN_CUTOFF_HZ)
                    .append(", \"beta_hz_per_deg_s\": ").append(OneEuroQuaternionFilter.BETA_HZ_PER_DEG_S)
                    .append(", \"speed_cutoff_hz\": ").append(OneEuroQuaternionFilter.SPEED_CUTOFF_HZ)
                    .append(", \"reset_gap_ns\": ").append(OneEuroQuaternionFilter.RESET_GAP_NS)
                    .append("},\n");
        }
        if (hasOutput) {
            out.append("  \"axis_snap\": {\"algorithm\":")
                    .append(quote("axis_twist_v"+meta.snapVersion));
            if (meta.snapVersion==3) {
                out.append(",\"fine_window_ns\":").append(AxisSnapController.FINE_WINDOW_NS)
                        .append(",\"fine_min_ns\":").append(AxisSnapController.FINE_MIN_NS)
                        .append(",\"fine_side_deg\":").append(AxisSnapController.FINE_SIDE_DEG)
                        .append(",\"diagonal_moving_ns\":").append(AxisSnapController.DIAGONAL_MOVING_NS)
                        .append(",\"steady_side_deg\":").append(AxisSnapController.STEADY_SIDE_DEG)
                        .append(",\"return_deg\":").append(AxisSnapController.RETURN_DEG)
                        .append(",\"return_ns\":").append(AxisSnapController.RETURN_NS);
            }
            if (meta.snapVersion>=2) {
                out.append(",\"trend_ns\":").append(AxisSnapController.TREND_NS)
                        .append(",\"diagonal_ns\":").append(AxisSnapController.DIAGONAL_NS)
                        .append(",\"diagonal_max_dps\":").append(AxisSnapController.DIAGONAL_MAX_DPS)
                        .append(",\"side_deg\":").append(AxisSnapController.SIDE_DEG)
                        .append(",\"main_range_deg\":").append(AxisSnapController.MAIN_RANGE_DEG)
                        .append(",\"line_error_deg\":").append(AxisSnapController.LINE_ERROR_DEG);
            }
            out.append(",\"dwell_ns\":").append(AxisSnapController.DWELL_NS)
                    .append(",\"ramp_ns\":").append(AxisSnapController.RAMP_NS)
                    .append(",\"enter_min_deg\":").append(AxisSnapController.ENTER_MIN_DEG)
                    .append(",\"exit_min_deg\":").append(AxisSnapController.EXIT_MIN_DEG)
                    .append(",\"enter_max_deg\":").append(AxisSnapController.ENTER_MAX_DEG)
                    .append(",\"exit_max_deg\":").append(AxisSnapController.EXIT_MAX_DEG)
                    .append(",\"enter_dominance\":").append(AxisSnapController.ENTER_DOMINANCE)
                    .append(",\"exit_dominance\":").append(AxisSnapController.EXIT_DOMINANCE)
                    .append(",\"enter_swing_deg\":").append(AxisSnapController.ENTER_SWING_DEG)
                    .append(",\"exit_swing_deg\":").append(AxisSnapController.EXIT_SWING_DEG)
                    .append(",\"enter_speed_dps\":").append(AxisSnapController.ENTER_SPEED_DPS)
                    .append(",\"exit_speed_dps\":").append(AxisSnapController.EXIT_SPEED_DPS)
                    .append("},\n");
        }
        out.append("  \"rotation\": \"active\",\n");
        out.append("  \"handedness\": \"right\",\n");
        out.append("  \"phone_axes\": \"portrait: X right, Y top, Z out of screen\",\n");
        out.append("  \"mapping\": {")
                .append("\"type\": \"identity_local_preview\", ")
                .append("\"matrix_B\": null, ")
                .append("\"confirmed\": false")
                .append("},\n");
        out.append("  \"time\": {\"unit\": \"nanoseconds\", \"origin\": \"calibration\"},\n");
        out.append("  \"limits\": {\"max_recording_ms\": 60000}\n");
        out.append("}\n");
        return out.toString();
    }

    private static String buildFrames(String sessionId, List<Event> events) {
        StringBuilder out = new StringBuilder(Math.max(256, events.size() * 180));
        int seq = 0;
        for (Event event : events) {
            out.append("{\"v\":1,\"session\":").append(quote(sessionId));
            out.append(",\"seq\":").append(seq++);
            out.append(",\"t_ns\":").append(event.tNs);
            out.append(",\"raw_timestamp_ns\":").append(event.rawTimestampNs);
            out.append(",\"event\":").append(quote(event.event));
            out.append(",\"frame\":\"phone_calibrated\"");
            out.append(",\"q_wxyz\":").append(array(event.qWxyz));
            out.append(",\"q_raw_wxyz\":").append(array(event.qRawWxyz));
            if (event.qFilteredWxyz != null) {
                out.append(",\"q_filtered_wxyz\":").append(array(event.qFilteredWxyz));
            }
            if (event.output != null) {
                out.append(",\"q_output_wxyz\":").append(array(event.output.pose))
                        .append(",\"snap_state\":").append(quote(event.output.state))
                        .append(",\"snap_weight\":").append(number(event.output.weight));
            }
            out.append(",\"enabled\":").append(event.enabled);
            if (event.held != null) {
                out.append(",\"recording\":").append(!"stop".equals(event.event));
                out.append(",\"preview_held\":").append(event.held);
                out.append(",\"control_enabled\":").append(event.tracking);
            }
            out.append(",\"quality\":").append(event.accuracy);
            out.append("}\n");
        }
        return out.toString();
    }

    private static String buildResult(String sessionId, Meta meta, List<Event> events, String extraFiles) {
        int sampleCount = 0;
        int confirmSeq = -1;
        float[] confirmQ = null;
        float[] confirmFiltered = null;
        AxisSnapController.Output confirmOutput = null;
        boolean homeMarked = false;
        long firstSample = -1;
        long lastSample = -1;
        ArrayList<Long> deltas = new ArrayList<>();
        long previous = -1;

        for (int i = 0; i < events.size(); i++) {
            Event event = events.get(i);
            if ("sample".equals(event.event)) {
                sampleCount++;
                if (firstSample < 0) firstSample = event.tNs;
                lastSample = event.tNs;
                if (previous >= 0) deltas.add(Math.max(0L, event.tNs - previous));
                previous = event.tNs;
            } else if ("confirm".equals(event.event)) {
                confirmSeq = i;
                confirmQ = event.qWxyz;
                confirmFiltered = event.qFilteredWxyz;
                confirmOutput = event.output;
            } else if ("home".equals(event.event) || "rezero".equals(event.event)) {
                homeMarked = true;
            }
        }

        Collections.sort(deltas);
        double[] sampling = {0, 0, 0};
        if (!deltas.isEmpty()) {
            sampling[0] = deltas.get(0) / 1_000_000.0;
            sampling[1] =
                    (deltas.size() % 2 == 1
                                    ? deltas.get(deltas.size() / 2)
                                    : (deltas.get(deltas.size() / 2 - 1)
                                                    + deltas.get(deltas.size() / 2))
                                            / 2.0)
                            / 1_000_000.0;
            sampling[2] = deltas.get(deltas.size() - 1) / 1_000_000.0;
        }

        long durationNs =
                sampleCount > 0
                        ? Math.max(0L, lastSample - firstSample)
                        : (events.isEmpty() ? 0L : events.get(events.size() - 1).tNs);

        StringBuilder out = new StringBuilder(1024);
        out.append("{\n");
        out.append("  \"v\": 1,\n");
        out.append("  \"session\": ").append(quote(sessionId)).append(",\n");
        out.append("  \"status\": \"exported\",\n");
        out.append("  \"capture_mode\": ").append(quote(meta.captureMode)).append(",\n");
        out.append("  \"event_count\": ").append(events.size()).append(",\n");
        if (meta.stopReason!=null) {
            boolean ok=complete(meta.stopReason);
            out.append("  \"stop_reason\": ").append(quote(meta.stopReason)).append(",\n")
                    .append("  \"capture_complete\": ").append(ok).append(",\n")
                    .append("  \"interrupted\": ").append(!ok).append(",\n")
                    .append("  \"recovered\": ").append("recovered".equals(meta.stopReason)).append(",\n")
                    .append("  \"last_valid_sample_ns\": ").append(lastSample).append(",\n");
        }
        out.append("  \"sample_count\": ").append(sampleCount).append(",\n");
        out.append("  \"first_sample_t_ns\": ").append(Math.max(0L, firstSample)).append(",\n");
        out.append("  \"last_sample_t_ns\": ").append(Math.max(0L, lastSample)).append(",\n");
        out.append("  \"duration_ms\": ").append(number(durationNs / 1_000_000.0)).append(",\n");
        out.append("  \"sampling_interval_ms\": {")
                .append("\"min\": ").append(number(sampling[0])).append(", ")
                .append("\"median\": ").append(number(sampling[1])).append(", ")
                .append("\"max\": ").append(number(sampling[2]))
                .append("},\n");
        out.append("  \"confirm_present\": ").append(confirmSeq >= 0).append(",\n");
        out.append("  \"confirm_seq\": ").append(confirmSeq).append(",\n");
        out.append("  \"confirm_q_wxyz\": ")
                .append(confirmQ == null ? "null" : array(confirmQ))
                .append(",\n");
        if (confirmFiltered != null) {
            out.append("  \"confirm_filtered_q_wxyz\": ").append(array(confirmFiltered)).append(",\n");
        }
        if (confirmOutput != null) {
            out.append("  \"confirm_output_q_wxyz\": ").append(array(confirmOutput.pose)).append(",\n")
                    .append("  \"confirm_snap_state\": ").append(quote(confirmOutput.state)).append(",\n")
                    .append("  \"confirm_snap_weight\": ").append(number(confirmOutput.weight)).append(",\n");
        }
        out.append("  \"home_marked\": ").append(homeMarked).append(",\n");
        out.append("  \"files\": [\"meta.json\", \"frames.jsonl\", \"result.json\"").append(extraFiles).append("],\n");
        out.append("  \"measurement_quality\": ")
                .append("\"not_evaluated_without_independent_reference\"\n");
        out.append("}\n");
        return out.toString();
    }

    private static String array(float[] values) {
        StringBuilder out = new StringBuilder("[");
        for (int i = 0; i < values.length; i++) {
            if (i > 0) out.append(',');
            out.append(number(values[i]));
        }
        return out.append(']').toString();
    }

    private static String number(double value) {
        if (!Double.isFinite(value) || Math.abs(value) < 5e-10) return "0";
        return String.format(Locale.US, "%.8f", value);
    }

    private static String isoUtc(long epochMs) {
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US);
        format.setTimeZone(TimeZone.getTimeZone("UTC"));
        return format.format(new Date(epochMs));
    }

    private static String quote(String value) {
        if (value == null) return "null";
        StringBuilder out = new StringBuilder(value.length() + 2).append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"':
                    out.append("\\\"");
                    break;
                case '\\':
                    out.append("\\\\");
                    break;
                case '\n':
                    out.append("\\n");
                    break;
                case '\r':
                    out.append("\\r");
                    break;
                case '\t':
                    out.append("\\t");
                    break;
                default:
                    if (c < 0x20) {
                        out.append(String.format(Locale.US, "\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
            }
        }
        return out.append('"').toString();
    }
}

