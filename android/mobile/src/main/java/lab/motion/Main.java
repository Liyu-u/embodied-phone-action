package lab.motion;

import android.app.Activity;
import android.content.Intent;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

public class Main extends Activity implements SensorEventListener {
    private static final int EXPORT_REQUEST = 1001;
    private static final int SENSOR_DELAY_US = 20_000;
    private static final float[] IDENTITY = {1f, 0f, 0f, 0f};

    SensorManager sm;
    Sensor sensor;
    boolean sensorFallback;
    TextView state, angles, clip;
    volatile String frame = "stop";
    String link = "本地示教";
    volatile int generation;
    volatile boolean held, recording, playing;
    boolean targetConfirmed;
    long last, start;
    volatile float[] base, q;
    float[] previousRaw;
    private final OneEuroQuaternionFilter poseFilter = new OneEuroQuaternionFilter();
    private float[] filteredRelative = IDENTITY;
    private final AxisSnapController axisSnap = new AxisSnapController();
    private AxisSnapController.Output output;
    private Switch snapSwitch;
    int index;
    ArrayList<String> frames = new ArrayList<>();
    LinearLayout box;
    Handler timer = new Handler(Looper.getMainLooper());

    final Object sessionLock = new Object();
    final ArrayList<P0SessionExporter.Event> events = new ArrayList<>();
    String sessionId = "";
    long sessionCreatedMs;
    long sessionCalibRawNs;
    volatile long lastSensorTimestampNs;
    volatile int lastAccuracy;
    byte[] pendingExport;
    String pendingExportName = "";

    TextView label(String value, int size) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(0xffc3e8eb);
        view.setPadding(8, 22, 8, 22);
        box.addView(view);
        return view;
    }

    Button button(String value, Runnable action) {
        Button button = new Button(this);
        button.setText(value);
        button.setOnClickListener(view -> action.run());
        box.addView(button);
        return button;
    }

    @Override
    public void onCreate(Bundle saved) {
        super.onCreate(saved);
        sm = getSystemService(SensorManager.class);
        sensor = sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR);
        sensorFallback = sensor == null;
        if (sensor == null) sensor = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);

        ScrollView scroll = new ScrollView(this);
        box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(44, 120, 44, 120);
        scroll.setBackgroundColor(0xff102230);
        scroll.addView(box);
        setContentView(scroll);

        label("知行合一   /   动作实验室", 24);
        state = label("", 16);
        angles = label("等待姿态传感器", 22);
        snapSwitch = new Switch(this);
        snapSwitch.setText("智能轴吸附");
        snapSwitch.setTextColor(0xffc3e8eb);
        snapSwitch.setChecked(getPreferences(0).getBoolean("axis_snap", true));
        snapSwitch.setOnCheckedChangeListener((view, enabled) -> {
            getPreferences(0).edit().putBoolean("axis_snap", enabled).apply();
            output = axisSnap.reset(lastSensorTimestampNs, filteredRelative, enabled);
        });
        box.addView(snapSwitch);

        button("以当前姿态校准", this::calibrate);
        button("按住预览姿态", () -> {}).setOnTouchListener((view, event) -> {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN && !playing) held = true;
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                held = false;
                frame = "stop";
            }
            view.setPressed(held);
            return true;
        });

        clip = label("", 16);
        button("录制新动作（最长 60 秒）", this::startRecording);
        button("保存录制", this::stop);
        button("确认当前朝向", this::confirmTarget);
        button("标记归零", this::markHome);
        button("回放上次动作", this::replay);
        button("停止示教与回放", this::stop);
        button("导出会话（ZIP）", this::requestExport);

        String data = getPreferences(0).getString("motion", "");
        if (!data.isEmpty()) Collections.addAll(frames, data.split("\n"));
        loadEvents();
    }

    private void calibrate() {
        if (q == null) {
            toast("等待有效姿态后再校准");
            return;
        }
        stop();
        base = q.clone();
        beginSession(System.currentTimeMillis(), lastSensorTimestampNs, q);
        toast("已校准，已开启新的会话");
    }

    private void startRecording() {
        if (q == null) return;
        stop();
        frames.clear();
        base = q.clone();
        start = SystemClock.elapsedRealtime();
        beginSession(System.currentTimeMillis(), lastSensorTimestampNs, q);
        recording = true;
        snapSwitch.setEnabled(false);
    }

    private void confirmTarget() {
        if (base == null || q == null || SystemClock.elapsedRealtime() - last >= 200) {
            toast("姿态数据无效，无法确认");
            return;
        }
        float[] relative = relativeQuaternion(base, q);
        addEvent("confirm", true, relative, q, lastSensorTimestampNs, lastAccuracy);
        targetConfirmed = true;
        persistEvents();
        toast("已确认当前目标朝向");
    }

    private void markHome() {
        if (base == null || q == null || SystemClock.elapsedRealtime() - last >= 200) {
            toast("姿态数据无效，无法标记归零");
            return;
        }
        addEvent("home", false, relativeQuaternion(base, q), q,
                lastSensorTimestampNs, lastAccuracy);
        persistEvents();
        toast("已记录归零事件");
    }

    private void replay() {
        stop();
        if (frames.isEmpty()) {
            toast("没有可回放的本地录制");
            return;
        }
        index = 0;
        playing = true;
        snapSwitch.setEnabled(false);
        start = SystemClock.elapsedRealtime();
    }

    void stop() {
        snapSwitch.setEnabled(true);
        held = false;
        playing = false;
        frame = "stop";
        if (recording) {
            getPreferences(0)
                    .edit()
                    .putString("motion", String.join("\n", frames))
                    .apply();
            float[] relative = base == null || q == null ? IDENTITY : relativeQuaternion(base, q);
            float[] raw = q == null ? IDENTITY : q;
            addEvent("stop", false, relative, raw,
                    lastSensorTimestampNs == 0 ? SystemClock.elapsedRealtimeNanos()
                            : lastSensorTimestampNs,
                    lastAccuracy);
            recording = false;
            persistEvents();
        }
    }

    private void beginSession(long createdMs, long rawTimestampNs, float[] rawQ) {
        resetFilter(rawTimestampNs);
        float[] safeRaw = rawQ == null ? IDENTITY.clone() : rawQ.clone();
        if (!normalize(safeRaw)) safeRaw = IDENTITY.clone();
        synchronized (sessionLock) {
            sessionId = P0SessionExporter.newSessionId(createdMs);
            sessionCreatedMs = createdMs;
            sessionCalibRawNs = rawTimestampNs;
            lastSensorTimestampNs = rawTimestampNs;
            events.clear();
            events.add(
                    new P0SessionExporter.Event(
                            0,
                            rawTimestampNs,
                            "calibrate",
                            false,
                            lastAccuracy,
                            IDENTITY,
                            safeRaw,
                            filteredRelative,
                            output));
            targetConfirmed = false;
        }
        persistEvents();
    }

    private void addEvent(
            String event, boolean enabled, float[] relative, float[] raw,
            long rawTimestampNs, int accuracy) {
        synchronized (sessionLock) {
            if (sessionId.isEmpty()) return;
            events.add(
                    new P0SessionExporter.Event(
                            Math.max(0L, rawTimestampNs - sessionCalibRawNs),
                            rawTimestampNs,
                            event,
                            enabled,
                            accuracy,
                            relative,
                            raw,
                            filteredRelative,
                            output));
        }
    }

    private void persistEvents() {
        ArrayList<P0SessionExporter.Event> copy;
        String id;
        long created;
        synchronized (sessionLock) {
            id = sessionId;
            created = sessionCreatedMs;
            copy = new ArrayList<>(events);
        }
        StringBuilder data = new StringBuilder(copy.size() * 96);
        for (P0SessionExporter.Event event : copy) {
            event.appendLocalRow(data);
        }
        getPreferences(0)
                .edit()
                .putString("p0_session_id", id)
                .putLong("p0_session_created", created)
                .putString("p0_events", data.toString())
                .apply();
    }

    private void loadEvents() {
        String stored = getPreferences(0).getString("p0_events", "");
        if (stored.isEmpty()) return;
        try {
            ArrayList<P0SessionExporter.Event> loaded = new ArrayList<>();
            for (String line : stored.split("\n")) {
                if (line.isEmpty()) continue;
                loaded.add(P0SessionExporter.Event.fromLocalRow(line));
            }
            synchronized (sessionLock) {
                events.clear();
                events.addAll(loaded);
                sessionId = getPreferences(0).getString("p0_session_id", "");
                sessionCreatedMs = getPreferences(0).getLong("p0_session_created", 0L);
                if (!loaded.isEmpty()) {
                    sessionCalibRawNs = loaded.get(0).rawTimestampNs;
                    targetConfirmed =
                            loaded.stream().anyMatch(event -> "confirm".equals(event.event));
                }
            }
        } catch (RuntimeException ignored) {
            synchronized (sessionLock) {
                events.clear();
                sessionId = "";
            }
            getPreferences(0).edit().remove("p0_events").apply();
        }
    }

    private static final class ExportSnapshot {
        final String sessionId;
        final long createdMs;
        final String captureMode;
        final List<P0SessionExporter.Event> events;

        ExportSnapshot(
                String sessionId, long createdMs, String captureMode,
                List<P0SessionExporter.Event> events) {
            this.sessionId = sessionId;
            this.createdMs = createdMs;
            this.captureMode = captureMode;
            this.events = events;
        }
    }

    private ExportSnapshot prepareExportSnapshot() {
        ArrayList<P0SessionExporter.Event> copy;
        String id;
        long created;
        synchronized (sessionLock) {
            copy = new ArrayList<>(events);
            id = sessionId;
            created = sessionCreatedMs;
        }
        if (copy.stream().anyMatch(event -> "sample".equals(event.event))) {
            if (id.isEmpty()) id = P0SessionExporter.newSessionId(System.currentTimeMillis());
            if (created == 0L) created = System.currentTimeMillis();
            return new ExportSnapshot(id, created, "sensor_events", copy);
        }
        if (frames.isEmpty()) return null;

        ArrayList<P0SessionExporter.Event> legacy = new ArrayList<>();
        legacy.add(
                new P0SessionExporter.Event(
                        0, 0, "calibrate", false, -1, IDENTITY, IDENTITY));
        long lastT = 0;
        for (String line : frames) {
            try {
                String[] pair = line.split(" ", 2);
                long tNs = Long.parseLong(pair[0]) * 1_000_000L;
                String[] values =
                        pair[1].replace("[", "").replace("]", "").trim().split("\\s*,\\s*");
                if (values.length != 4) continue;
                float[] quaternion = {
                    Float.parseFloat(values[0]),
                    Float.parseFloat(values[1]),
                    Float.parseFloat(values[2]),
                    Float.parseFloat(values[3])
                };
                normalize(quaternion);
                legacy.add(
                        new P0SessionExporter.Event(
                                tNs, tNs, "sample", true, -1, quaternion, quaternion));
                lastT = tNs;
            } catch (RuntimeException ignored) {
                // Ignore malformed legacy rows while preserving valid samples.
            }
        }
        if (legacy.size() == 1) return null;
        legacy.add(
                new P0SessionExporter.Event(
                        lastT, lastT, "stop", false, -1, IDENTITY, IDENTITY));
        if (id.isEmpty()) id = P0SessionExporter.newSessionId(System.currentTimeMillis());
        if (created == 0L) created = System.currentTimeMillis();
        return new ExportSnapshot(id, created, "legacy_ui_samples", legacy);
    }

    private P0SessionExporter.Meta currentMeta(String captureMode) {
        P0SessionExporter.Meta meta = new P0SessionExporter.Meta();
        meta.manufacturer = Build.MANUFACTURER;
        meta.model = Build.MODEL;
        meta.androidRelease = Build.VERSION.RELEASE;
        meta.sdkInt = Build.VERSION.SDK_INT;
        meta.captureMode = captureMode;
        meta.sensorDelayUs = SENSOR_DELAY_US;
        meta.sensorFallback = sensorFallback;
        if (sensor != null) {
            meta.sensorType = sensor.getType();
            meta.sensorName = sensor.getName();
            meta.sensorVendor = sensor.getVendor();
            meta.sensorMaxRange = sensor.getMaximumRange();
            meta.sensorResolution = sensor.getResolution();
        }
        return meta;
    }

    private void requestExport() {
        stop();
        ExportSnapshot snapshot = prepareExportSnapshot();
        if (snapshot == null) {
            toast("暂无可导出的姿态样本");
            return;
        }
        try {
            pendingExport =
                    P0SessionExporter.buildZip(
                            snapshot.sessionId,
                            snapshot.createdMs,
                            currentMeta(snapshot.captureMode),
                            snapshot.events);
            pendingExportName =
                    P0SessionExporter.exportFileName(System.currentTimeMillis());
            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("application/zip");
            intent.putExtra(Intent.EXTRA_TITLE, pendingExportName);
            startActivityForResult(intent, EXPORT_REQUEST);
        } catch (IOException | RuntimeException error) {
            pendingExport = null;
            toast("生成会话包失败：" + error.getMessage());
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != EXPORT_REQUEST) return;
        try {
            if (resultCode != RESULT_OK || data == null || data.getData() == null
                    || pendingExport == null) {
                toast("已取消导出");
                return;
            }
            Uri uri = data.getData();
            try (OutputStream output = getContentResolver().openOutputStream(uri, "w")) {
                if (output == null) throw new IOException("无法打开目标文件");
                output.write(pendingExport);
                output.flush();
            }
            Toast.makeText(this, "已导出 " + pendingExportName, Toast.LENGTH_LONG).show();
        } catch (IOException | RuntimeException error) {
            toast("导出失败：" + error.getMessage());
        } finally {
            pendingExport = null;
            pendingExportName = "";
        }
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    Runnable tick = new Runnable() {
        @Override
        public void run() {
            long now = SystemClock.elapsedRealtime();
            long t = now - start;
            String status =
                    playing ? "回放中"
                            : recording ? "录制中"
                                    : held ? "控制中"
                                            : targetConfirmed ? "目标已确认" : "待机";
            state.setText(link + "   ·   " + status);
            boolean snapped = !playing && q != null && now - last < 200 && output.weight > 0;
            String snapLabel = snapped ? "智能轴吸附 · " + output.state : "智能轴吸附";
            if (!snapLabel.contentEquals(snapSwitch.getText())) snapSwitch.setText(snapLabel);
            if (playing) {
                while (index < frames.size()) {
                    String[] pair = frames.get(index).split(" ", 2);
                    if (Long.parseLong(pair[0]) > t) break;
                    frame = pair[1];
                    angles.setText("回放四元数 · w x y z\n" + frame);
                    index++;
                }
                if (index == frames.size()
                        && t > Long.parseLong(frames.get(index - 1).split(" ")[0]) + 60) {
                    stop();
                }
            } else if (q != null && now - last < 200) {
                float[] relative = output.pose;
                String value = Arrays.toString(relative);
                angles.setText(
                        String.format(
                                Locale.US,
                                "偏移角度 %.2f° \nX %.3f   Y %.3f   Z %.3f",
                                angleDegrees(relative),
                                relative[1],
                                relative[2],
                                relative[3]));
                if (held) frame = value;
                if (recording) {
                    frames.add(t + " " + value);
                    if (t >= 60000) stop();
                }
            } else {
                stop();
                angles.setText("无有效姿态数据");
            }
            int sampleCount;
            synchronized (sessionLock) {
                sampleCount = 0;
                for (P0SessionExporter.Event event : events) {
                    if ("sample".equals(event.event)) sampleCount++;
                }
            }
            clip.setText(
                    (recording ? "正在录制" : "本地动作")
                            + " · "
                            + frames.size()
                            + " 回放帧 · "
                            + sampleCount
                            + " 传感器样本");
            timer.postDelayed(this, 40);
        }
    };

    @Override
    protected void onResume() {
        super.onResume();
        if (sensor != null) sm.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME);
        timer.removeCallbacks(tick);
        timer.post(tick);
    }

    @Override
    protected void onPause() {
        stop();
        generation++;
        timer.removeCallbacks(tick);
        if (sensor != null) sm.unregisterListener(this);
        base = null;
        q = null;
        previousRaw = null;
        lastSensorTimestampNs = 0;
        super.onPause();
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (event.values.length < 3) return;
        float[] raw = new float[4];
        SensorManager.getQuaternionFromVector(raw, event.values);
        if (!normalize(raw)) return;
        long rawTimestamp =
                event.timestamp > 0 ? event.timestamp : SystemClock.elapsedRealtimeNanos();
        if (rawTimestamp <= lastSensorTimestampNs) return;
        if (previousRaw != null && dot(previousRaw, raw) < 0f) negate(raw);
        previousRaw = raw.clone();
        q = raw;
        lastSensorTimestampNs = rawTimestamp;
        lastAccuracy = event.accuracy;
        last = SystemClock.elapsedRealtime();
        if (base == null) {
            base = raw.clone();
            resetFilter(rawTimestamp);
            return;
        }
        float[] relative = relativeQuaternion(base, raw);
        filteredRelative = poseFilter.update(rawTimestamp, relative);
        output = axisSnap.update(rawTimestamp, filteredRelative);
        if (recording) {
            addEvent(
                    "sample",
                    true,
                    relative,
                    raw,
                    rawTimestamp,
                    event.accuracy);
        }
    }

    private void resetFilter(long timestampNs) {
        poseFilter.reset(timestampNs);
        filteredRelative = IDENTITY;
        output = axisSnap.reset(timestampNs, filteredRelative, snapSwitch.isChecked());
    }

    private static double angleDegrees(float[] rotation) {
        double vector = Math.hypot(rotation[1], Math.hypot(rotation[2], rotation[3]));
        return Math.toDegrees(2 * Math.atan2(vector, Math.abs(rotation[0])));
    }

    @Override
    public void onAccuracyChanged(Sensor changedSensor, int accuracy) {
        lastAccuracy = accuracy;
    }

    private static float[] relativeQuaternion(float[] start, float[] current) {
        if (start == null || current == null) return IDENTITY.clone();
        float w = start[0], x = -start[1], y = -start[2], z = -start[3];
        float a = current[0], b = current[1], c = current[2], d = current[3];
        float[] relative = {
            w * a - x * b - y * c - z * d,
            w * b + x * a + y * d - z * c,
            w * c - x * d + y * a + z * b,
            w * d + x * c - y * b + z * a
        };
        if (!normalize(relative)) return IDENTITY.clone();
        return relative;
    }

    private static boolean normalize(float[] q) {
        if (q == null || q.length != 4) return false;
        for (float value : q) {
            if (!Float.isFinite(value)) return false;
        }
        double norm = Math.sqrt(
                (double) q[0] * q[0]
                        + (double) q[1] * q[1]
                        + (double) q[2] * q[2]
                        + (double) q[3] * q[3]);
        if (!(norm > 1e-8) || !Double.isFinite(norm)) return false;
        for (int i = 0; i < 4; i++) q[i] = (float) (q[i] / norm);
        return true;
    }

    private static float dot(float[] left, float[] right) {
        return left[0] * right[0] + left[1] * right[1]
                + left[2] * right[2] + left[3] * right[3];
    }

    private static void negate(float[] q) {
        for (int i = 0; i < 4; i++) q[i] = -q[i];
    }
}
