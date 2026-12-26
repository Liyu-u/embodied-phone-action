package lab.motion;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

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
    long start;
    volatile float[] base, q;
    float[] previousRaw;
    private final OneEuroQuaternionFilter poseFilter = new OneEuroQuaternionFilter();
    private float[] filteredRelative = IDENTITY;
    private final AxisSnapController axisSnap = new AxisSnapController();
    private AxisSnapController.Output output;
    private Switch snapSwitch;
    private Switch liveSwitch;
    private SimView simView;
    private TextView feedbackLine;
    private Button targetButton;
    private ArmTrace trace;
    private ArmPlayer armPlayer;
    private boolean exporting;
    private Button previewButton;
    private final ExecutorService sender = Executors.newSingleThreadExecutor();
    private LivePreview press;
    private static StopGate stopGate;
    private Button verifyButton;
    private boolean checkingStop;
    private volatile PreviewHttp currentFeedback;

    private boolean remoteBlocked() {
        return checkingStop || stopGate.locked() || stopGate.busy() || press!=null || armPlayer!=null;
    }

    private void verifyStopped() {
        if (!liveSwitch.isChecked() || !stopGate.locked() || stopGate.busy() ||
                checkingStop || held || playing || press!=null || armPlayer!=null) return;
        checkingStop=true;
        sender.execute(()->{
            PreviewHttp probe=new PreviewHttp();
            probe.gate=stopGate;
            probe.probeOnly=true;
            try {
                String id=probe.start(SystemClock.elapsedRealtimeNanos());
                probe.stop(id);
            } catch (IOException | RuntimeException ignored) {
                // The gate remains locked on every failed verification.
            } finally {
                timer.post(()->{
                    checkingStop=false;
                    link=stopGate.locked() ? "停止未确认" : "停止已核验，请重新按住";
                });
            }
        });
    }
    private final BroadcastReceiver screenOff = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                stop("screen_off");
                simView.stopStream();
            }
        }
    };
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
        if (stopGate==null) {
            android.content.SharedPreferences prefs=getPreferences(0);
            stopGate=new StopGate(prefs.getBoolean("stop_pending",false),
                    prefs.getString("stop_source",""),
                    (pending,source) -> prefs.edit().putBoolean("stop_pending",pending)
                            .putString("stop_source",source).apply());
        }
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
        angles = label("等待姿态传感器", 18);
        angles.setMinLines(2);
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
        liveSwitch = new Switch(this);
        simView = new SimView(this);
        simView.onFrameLoss = () -> {
            if (held || armPlayer!=null) {
                stop("video_loss");
                link="画面中断 · 已请求停止";
            }
        };
        liveSwitch.setText("联机预览（USB）");
        liveSwitch.setTextColor(0xffc3e8eb);
        liveSwitch.setOnCheckedChangeListener((view, enabled) -> {
            stop("mode_change");
            targetButton.setVisibility(enabled ? View.VISIBLE : View.GONE);
            link = enabled ? "联机待命" : "本地示教";
            simView.setVisibility(enabled ? View.VISIBLE : View.GONE);
            feedbackLine.setText("等待机械臂反馈");
            feedbackLine.setVisibility(enabled ? View.VISIBLE : View.GONE);
            if (enabled) simView.startStream();
            else simView.stopStream();
        });
        box.addView(liveSwitch);
        box.addView(simView);
        verifyButton=button("重新核验停止",this::verifyStopped);
        verifyButton.setVisibility(View.GONE);
        previewButton = button("按住预览姿态", () -> {});
        previewButton.setOnTouchListener((view, event) -> {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN && !playing) beginPreview();
            if ((action == MotionEvent.ACTION_MOVE && outside(view, event)) ||
                    action == MotionEvent.ACTION_OUTSIDE ||
                    action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL ||
                    action == MotionEvent.ACTION_POINTER_DOWN) releasePreview();
            view.setPressed(held);
            return true;
        });

        feedbackLine = label("等待机械臂反馈",13);
        feedbackLine.setSingleLine(true);
        feedbackLine.setVisibility(View.GONE);
        clip = label("", 16);
        button("录制新动作（最长 60 秒）", () -> startSafely(this::startRecording));
        button("保存录制", this::stop);
        button("确认当前朝向", this::confirmTarget);
        button("标记归零", this::markHome);
        button("回放上次动作", this::replay);
        targetButton = button("仅执行确认目标", () -> replayArm(true));
        targetButton.setVisibility(View.GONE);
        button("停止示教与回放", this::stop);
        button("导出会话（ZIP）", this::requestExport);

        String data = getPreferences(0).getString("motion", "");
        if (!data.isEmpty()) Collections.addAll(frames, data.split("\n"));
        loadEvents();
        try {
            String storedArm = getPreferences(0).getString("arm_current","");
            if (!storedArm.isEmpty()) {
                ArmTrace loaded = new ArmTrace(storedArm);
                if (loaded.id.equals(sessionId)) trace = loaded;
            }
        } catch (org.json.JSONException ignored) { link = "仿真记录损坏"; }
    }

    private static boolean outside(View view, MotionEvent event) {
        for (int i = 0; i <= event.getHistorySize(); i++) {
            float x = i == event.getHistorySize() ? event.getX() : event.getHistoricalX(i);
            float y = i == event.getHistorySize() ? event.getY() : event.getHistoricalY(i);
            if (x < 0 || y < 0 || x >= view.getWidth() || y >= view.getHeight()) return true;
        }
        return false;
    }

    private void beginPreview() {
        if (!liveSwitch.isChecked()) {
            held = true;
            return;
        }
        if (remoteBlocked()) { toast("请等待控制结束或重新核验停止"); return; }
        if (output == null || !freshPose()) {
            link = "等待有效姿态";
            return;
        }
        held = true;
        snapSwitch.setEnabled(false);
        link = "正在连接";
        ArmTrace active = recording ? trace : null;
        press = new LivePreview(active != null ? wire(active,false) : observe(new PreviewHttp(),null,"preview"), this::onPreviewResponse,
                SystemClock::elapsedRealtimeNanos, lastSensorTimestampNs, output.pose);
        LivePreview gesture = press;
        sender.execute(() -> {
            gesture.run();
            if (active != null && !gesture.completed()) {
                long now = SystemClock.elapsedRealtimeNanos();
                active.add(false,"interrupted",now,now,null,0,null);
            }
        });
    }

    private void onPreviewResponse(LivePreview source, int count, String reason) {
        timer.post(() -> {
            if (source != press || isDestroyed()) return;
            if (reason == null) {
                if (held) link = "已接收 #" + count;
                return;
            }
            press = null;
            if (!liveSwitch.isChecked()) return;
            if (held && "连接中断".equals(reason)) {
                // Continue the local display only. Never reconnect mid-gesture.
                link = "已断连 · 本地预览";
                return;
            }
            releasePreview();
            link = ("VIDEO_STALE".equals(reason) ? "画面过期，已中断" : reason)
                    + " · " + count + " 帧";
        });
    }

    private void releasePreview() {
        if (press != null && held) {
            link = "停止中";
            press.cancel("STOP");
        }
        if (held) {
            frame = "stop";
            if (press == null && liveSwitch.isChecked()) link = "已断连";
        }
        held = false;
        previewButton.setPressed(false);
        snapSwitch.setEnabled(!playing && !recording);
    }

    private boolean freshPose() {
        return q != null && freshSample(SystemClock.elapsedRealtimeNanos(), lastSensorTimestampNs);
    }

    static boolean freshSample(long now, long ns) {
        return ns > 0 && now >= ns && now - ns < 200_000_000L;
    }

    private void startSafely(Runnable action) {
        if (exporting || pendingExport != null) { toast("请等待导出完成"); return; }
        if (!freshPose()) { toast("等待有效姿态"); return; }
        stop("replaced");
        if (!sessionId.isEmpty() && !sessionId.equals(getPreferences(0).getString("exported_id", ""))
                && (targetConfirmed || events.stream().anyMatch(e -> "sample".equals(e.event)))) {
            new android.app.AlertDialog.Builder(this)
                    .setMessage("新会话会替换未导出的记录，是否继续？")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("继续", (dialog, which) -> action.run()).show();
        } else action.run();
    }

    private final StableCalibration window = new StableCalibration();
    private String calibrationJson, stopReason;
    private String pendingId;
    private int snapVersion;

    private boolean setStableBase(boolean startingRecord) {
        StableCalibration.Result result = window.evaluate(SystemClock.elapsedRealtimeNanos());
        if (!freshPose() || result == null) {
            toast("请握稳手机约半秒后重试");
            return false;
        }
        if (!result.stable()) {
            if (result.drifting()) toast(String.format(Locale.US,"检测到持续转动 %.2f°/s，请握稳后重试",result.driftDps));
            else toast(String.format(Locale.US,"姿态不稳，最大偏差 %.2f°，请重试", result.peak));
            return false;
        }
        stop();
        base = result.base.clone();
        if (startingRecord) calibrationJson = result.json();
        toast(String.format(Locale.US,"校准稳定 · %d 帧 · 均方根偏差 %.3f°",result.count,result.rms));
        return true;
    }

    private void calibrate() {
        if (recording || playing || held) { toast("请先结束当前操作"); return; }
        if (setStableBase(false)) resetFilter(lastSensorTimestampNs);
    }

    private void startRecording() {
        if (!setStableBase(true)) return;
        stopReason = null;
        frames.clear();
        start = SystemClock.elapsedRealtime();
        beginSession(System.currentTimeMillis(), lastSensorTimestampNs, q);
        recording = true;
        simView.experiment = trace == null ? null : trace.experiment;
        snapSwitch.setEnabled(false);
    }

    private void confirmTarget() {
        if (playing || held) { toast("请先停止回放或松手"); return; }
        if (!recording || frames.isEmpty()) { toast("请先录制有效动作"); return; }
        if (base == null || !freshPose()) {
            toast("姿态数据无效，无法确认");
            return;
        }
        float[] relative = relativeQuaternion(base, q);
        addEvent("confirm", true, relative, q, lastSensorTimestampNs, lastAccuracy);
        targetConfirmed = true;
        checkpoint("confirm");
        persistEvents();
        toast("已确认当前目标朝向");
    }

    private void markHome() {
        if (playing || held) { toast("请先停止回放或松手"); return; }
        if (!recording || frames.isEmpty()) { toast("请先录制有效动作"); return; }
        if (base == null || !freshPose()) {
            toast("姿态数据无效，无法标记归零");
            return;
        }
        addEvent("home", false, relativeQuaternion(base, q), q,
                lastSensorTimestampNs, lastAccuracy);
        persistEvents();
        checkpoint("home");
        toast("已记录归零事件");
    }

    private PreviewHttp wire(ArmTrace track, boolean replay) {
        return observe(new PreviewHttp((event,ns,actual,steps,command) ->
                track.add(replay,event,ns,SystemClock.elapsedRealtimeNanos(),actual,steps,command)),
                track,replay ? "playback" : "teach");
    }

    private PreviewHttp observe(PreviewHttp http,ArmTrace track,String phase) {
        http.gate=stopGate;
        currentFeedback=http;
        int epoch=simView.epoch();
        http.videoReady=()->simView.fresh(epoch);
        http.clock=SystemClock::elapsedRealtimeNanos;
        if (track!=null) http.onRequest=track.experiment::beginRequest;
        http.observer=(event,seq,sent,received,ack,failure)->{
            if (track!=null) track.experiment.exchange(phase,event,seq,sent,received,ack,failure,http.gestureId(),http.markerNs);
            if ("SUPERSEDED".equals(failure) || ("pose".equals(event) && http.closed())) return;
            if ("pose".equals(event) && seq%3!=1 && failure==null) return;
            StringBuilder text=new StringBuilder();
            if (failure!=null) text.append("反馈异常 · ").append(failure);
            else if (ack!=null) {
                text.append("RTT ").append(Math.round((received-sent)/1e6)).append(" ms");
                if (ack.has("error_deg")) text.append(String.format(Locale.US," · 误差 %.2f°",ack.optDouble("error_deg")));
                if (ack.has("offset_mm")) text.append(String.format(Locale.US," · 偏移 %.2f mm",ack.optDouble("offset_mm")));
                if ("stop".equals(event)) text.append("receiver".equals(ack.optString("stop_scope"))
                        ? " · 接收已停止" : ack.optBoolean("stop_verified")
                        ? " · 停止已核验" : " · 已收到停止回执");
            }
            timer.post(()->{if(!isDestroyed() && currentFeedback==http) feedbackLine.setText(text.toString());});
        };
        return http;
    }

    private void saveArm(ArmTrace track, boolean saved) {
        String data = track.json();
        android.content.SharedPreferences prefs = getPreferences(0);
        android.content.SharedPreferences.Editor edit = prefs.edit();
        if (track.id.equals(prefs.getString("p0_session_id",""))) edit.putString("arm_current",data);
        if (saved || track.id.equals(prefs.getString("arm_saved_id",""))) {
            edit.putString("arm_saved_id",track.id).putString("arm_saved",data);
        }
        edit.apply();
    }

    private void checkpoint(String event) {
        ArmTrace track = trace;
        if (track == null) return;
        long ns = lastSensorTimestampNs;
        boolean online = liveSwitch.isChecked();
        sender.execute(() -> {
            PreviewHttp probe = observe(new PreviewHttp(),track,event);
            probe.markerNs=ns;
            try {
                if (!online) throw new IOException();
                // WAITING followed by STOP samples the held wrist without sending a pose.
                String id = probe.start(SystemClock.elapsedRealtimeNanos());
                probe.stop(id);
                if (probe.actual == null) throw new IOException();
                track.add(false,event,ns,SystemClock.elapsedRealtimeNanos(),probe.actual,probe.steps,null);
            } catch (IOException failure) {
                track.add(false,event,ns,SystemClock.elapsedRealtimeNanos(),null,0,null);
                timer.post(() -> {
                    if (trace == track && !isDestroyed()) toast("手机事件已保存，仿真反馈缺失");
                });
            }
            saveArm(track,false);
        });
    }

    private void replayArm(boolean target) {
        if (playing || held || !liveSwitch.isChecked()) return;
        if (remoteBlocked()) { toast("请等待控制结束或重新核验停止"); return; }
        stop();
        if (sessionId.isEmpty() || frames.isEmpty()) { toast("没有可回放的录制"); return; }
        if (stopReason!=null && !P0SessionExporter.complete(stopReason)) {
            toast("中断记录不可联机回放"); return;
        }
        String playbackId=sessionId;
        ArmTrace current = trace;
        ArmPlayer player = new ArmPlayer(SystemClock::elapsedRealtimeNanos);
        armPlayer = player;
        playing = true;
        snapSwitch.setEnabled(false);
        link = target ? "执行确认目标" : "完整动作回放";
        boolean currentTarget = target && (current != null || targetConfirmed);
        sender.execute(() -> {
            String result = "已完成";
            try {
                String savedId = getPreferences(0).getString("arm_saved_id","");
                ArmTrace selected;
                if (currentTarget || (current != null && current.id.equals(savedId))) selected = current;
                else {
                    if (!playbackId.equals(savedId))
                        throw new IOException("会话与机械臂记录不一致");
                    String data = getPreferences(0).getString("arm_saved","");
                    if (data.isEmpty()) throw new IOException("没有已保存的联机录制");
                    selected = new ArmTrace(data);
                }
                if (selected == null || !playbackId.equals(selected.id)) throw new IOException("没有对应的仿真记录");
                List<ArmPlayer.Point> path = selected.path(target);
                selected.beginRun(target);
                timer.post(()->{ if (armPlayer==player) simView.experiment=selected.experiment; });
                try {
                    player.play(path,wire(selected,true));
                    selected.finish("completed");
                } catch (Exception failure) {
                    selected.finish("interrupted");
                    throw failure;
                } finally {
                    saveArm(selected,false);
                }
            } catch (Exception error) {
                result = "回放中止 · " + ("VIDEO_STALE".equals(error.getMessage()) ? "画面过期" :
                        error.getMessage()==null ? "通信异常" : error.getMessage());
            }
            String message = result;
            timer.post(() -> {
                if (isDestroyed()) return;
                if (armPlayer != player) return;
                boolean cancelled=!playing;
                armPlayer = null;
                simView.experiment=null;
                playing = false;
                snapSwitch.setEnabled(!recording);
                link = cancelled ? "已中断回放" : message;
            });
        });
    }

    private void replay() {
        if (liveSwitch.isChecked()) { replayArm(false); return; }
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

    void stop() { stop("manual"); }

    private void stop(String reason) {
        simView.experiment=null;
        if (armPlayer != null) {
            armPlayer.cancel();
            link = "停止中";
        }
        releasePreview();
        snapSwitch.setEnabled(true);
        held = false;
        playing = false;
        frame = "stop";
        if (recording) {
            if (P0SessionExporter.complete(reason) && !freshPose()) reason="sensor_timeout";
            stopReason = reason;
            boolean validRecording = !frames.isEmpty() && P0SessionExporter.complete(reason);
            if (!frames.isEmpty()) events.add(P0SessionExporter.stopAfter(events.get(events.size()-1)));
            recording = false;
            ArmTrace saved = trace;
            sender.execute(() -> {
                if (saved != null && validRecording) saveArm(saved,true);
                else getPreferences(0).edit().remove("arm_saved").remove("arm_saved_id").apply();
            });
            persistEvents();
        }
    }

    private void beginSession(long createdMs, long rawTimestampNs, float[] rawQ) {
        snapVersion = 3;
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
                            output, false, false));
            targetConfirmed = false;
        }
        trace = liveSwitch.isChecked() ? new ArmTrace(sessionId,rawTimestampNs) : null;
        persistEvents();
        checkpoint("calibrate");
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
                            output, held, held && press != null && press.trackingAt(rawTimestampNs)));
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
                .putString("motion", String.join("\n",frames))
                .putString("p0_stop_reason",stopReason)
                .putString("p0_calibration", calibrationJson)
                .putInt("p0_snap_version", snapVersion)
                .apply();
    }

    private void loadEvents() {
        String stored = getPreferences(0).getString("p0_events", "");
        if (stored.isEmpty()) return;
        try {
            ArrayList<P0SessionExporter.Event> loaded = new ArrayList<>();
            for (int from=0; from<stored.length();) {
                int to=stored.indexOf('\n',from);
                if (to<0) to=stored.length();
                String line=stored.substring(from,to).trim();
                from=to+1;
                if (line.isEmpty()) continue;
                loaded.add(P0SessionExporter.Event.fromLocalRow(line));
            }
            frames.clear();
            for (P0SessionExporter.Event e : loaded) {
                if ("sample".equals(e.event)) frames.add(e.tNs/1_000_000L+" "+
                        Arrays.toString(e.output!=null ? e.output.pose :
                                e.qFilteredWxyz!=null ? e.qFilteredWxyz : e.qWxyz));
            }
            stopReason = getPreferences(0).getString("p0_stop_reason",null);
            if (P0SessionExporter.recover(loaded)) {
                stopReason = "recovered";
                toast("已恢复中断记录，仅供诊断");
            }
            if (!frames.isEmpty()) P0SessionExporter.validate(loaded);
            synchronized (sessionLock) {
                events.clear();
                events.addAll(loaded);
                sessionId = getPreferences(0).getString("p0_session_id", "");
                calibrationJson = getPreferences(0).getString("p0_calibration", null);
                snapVersion = getPreferences(0).getInt("p0_snap_version",
                        getPreferences(0).getBoolean("p0_trend_v2", false) ? 2 : 1);
                sessionCreatedMs = getPreferences(0).getLong("p0_session_created", 0L);
                if (!loaded.isEmpty()) {
                    sessionCalibRawNs = loaded.get(0).rawTimestampNs;
                    targetConfirmed =
                            loaded.stream().anyMatch(event -> "confirm".equals(event.event));
                }
            }
        } catch (RuntimeException failure) {
            android.util.Log.w("ActionLab","Cannot restore phone events",failure);
            synchronized (sessionLock) {
                events.clear();
                sessionId = "";
            }
            frames.clear();
            toast("读取示教记录失败，原记录已保留");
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
        if (id.isEmpty() || created<=0 || copy.stream().noneMatch(e -> "sample".equals(e.event)))
            return null;
        return new ExportSnapshot(id, created, "sensor_events", copy);
    }

    private P0SessionExporter.Meta currentMeta(String captureMode) {
        P0SessionExporter.Meta meta = new P0SessionExporter.Meta();
        meta.manufacturer = Build.MANUFACTURER;
        meta.model = Build.MODEL;
        meta.androidRelease = Build.VERSION.RELEASE;
        meta.sdkInt = Build.VERSION.SDK_INT;
        meta.captureMode = captureMode;
        meta.stopReason = stopReason;
        meta.snapVersion = snapVersion;
        if ("sensor_events".equals(captureMode)) meta.calibrationJson = calibrationJson;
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
        if (exporting || pendingExport!=null) return;
        stop("export");
        ExportSnapshot snapshot = prepareExportSnapshot();
        if (snapshot == null) {
            toast("暂无可导出的姿态样本");
            return;
        }
        if (stopReason!=null && !P0SessionExporter.complete(stopReason))
            toast("记录已中断，仅导出诊断数据");
        ArmTrace saved = trace;
        pendingId = snapshot.sessionId;
        exporting = true;
        P0SessionExporter.Meta meta = currentMeta(snapshot.captureMode);
        // The sender finishes the last STOP and any pending marker before serialization.
        sender.execute(() -> {
            try {
                String evidence = saved != null && saved.id.equals(snapshot.sessionId)
                        && "sensor_events".equals(snapshot.captureMode) ? saved.json() : null;
                P0SessionExporter.validate(snapshot.events);
                byte[] archive=P0SessionExporter.buildZip(snapshot.sessionId,snapshot.createdMs,
                        meta,snapshot.events,evidence);
                timer.post(() -> {
                    exporting = false;
                    if (!isDestroyed() && !isFinishing() && hasWindowFocus()) export(archive);
                });
            } catch (IOException | RuntimeException error) {
                timer.post(()->{exporting=false; toast("生成会话包失败："+error.getMessage());});
            }
        });
    }

    private void export(byte[] archive) {
        try {
            pendingExport = archive;
            pendingExportName =
                    P0SessionExporter.exportFileName(System.currentTimeMillis());
            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("application/zip");
            intent.putExtra(Intent.EXTRA_TITLE, pendingExportName);
            startActivityForResult(intent, EXPORT_REQUEST);
        } catch (RuntimeException error) {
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
            getPreferences(0).edit().putString("exported_id", pendingId).apply();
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
                                    : held ? (press == null ? "预览中" : "控制中")
                                            : targetConfirmed ? "目标已确认" : "待机";
            boolean locked=stopGate.locked();
            verifyButton.setVisibility(locked && liveSwitch.isChecked() ? View.VISIBLE : View.GONE);
            verifyButton.setEnabled(!checkingStop && !stopGate.busy());
            String display=checkingStop ? "核验中" : locked ? "停止未确认 · 联机已锁定"
                    : !held && !playing && (press!=null || armPlayer!=null) ? "停止中" : link;
            state.setText(display + "   ·   " + status);
            boolean snapped = !playing && freshPose() && output.weight > 0;
            String snapLabel = snapped ? "智能轴吸附 · " + output.state
                    : !playing && freshPose() && axisSnap.preservingCompound()
                    ? "智能轴吸附 · 保留复合旋转" : "智能轴吸附";
            if (!snapLabel.contentEquals(snapSwitch.getText())) snapSwitch.setText(snapLabel);
            if (armPlayer != null) {
                angles.setText("仿真回放 · 查看机械臂反馈");
            } else if (playing) {
                while (index < frames.size()) {
                    String[] pair = frames.get(index).split(" ", 2);
                    if (Long.parseLong(pair[0]) > t) break;
                    frame = pair[1];
                    angles.setText(PoseDisplay.replay(frame));
                    index++;
                }
                if (index == frames.size()
                        && t > Long.parseLong(frames.get(index - 1).split(" ")[0]) + 60) {
                    stop();
                }
            } else if (freshPose()) {
                float[] relative = output.pose;
                String value = Arrays.toString(relative);
                angles.setText(PoseDisplay.format(relative, false));
                if (held) frame = value;
                if (recording && t >= 60000) stop("duration_limit");
            } else {
                stop("sensor_timeout");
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
        if (liveSwitch.isChecked()) simView.startStream();
        registerReceiver(screenOff, new IntentFilter(Intent.ACTION_SCREEN_OFF));
        if (sensor != null) sm.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME);
        timer.removeCallbacks(tick);
        timer.post(tick);
    }

    @Override
    protected void onPause() {
        simView.stopStream();
        stop("background");
        unregisterReceiver(screenOff);
        generation++;
        timer.removeCallbacks(tick);
        if (sensor != null) sm.unregisterListener(this);
        base = null;
        q = null;
        previousRaw = null;
        window.clear();
        lastSensorTimestampNs = 0;
        super.onPause();
    }

    @Override
    public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (!focused && armPlayer != null) stop();
        if (!focused && held) releasePreview();
    }

    @Override
    protected void onDestroy() {
        simView.close();
        releasePreview();
        sender.shutdown();
        super.onDestroy();
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (event.values.length < 3 || event.timestamp <= 0) return;
        float[] raw = new float[4];
        SensorManager.getQuaternionFromVector(raw, event.values);
        if (!normalize(raw)) return;
        long rawTimestamp = event.timestamp;
        if (rawTimestamp <= lastSensorTimestampNs ||
                !freshSample(SystemClock.elapsedRealtimeNanos(), rawTimestamp)) return;
        if (recording && (rawTimestamp - lastSensorTimestampNs >= 200_000_000L
                || rawTimestamp - sessionCalibRawNs > 60_000_000_000L)) {
            stop(rawTimestamp - lastSensorTimestampNs >= 200_000_000L ? "sensor_timeout" : "duration_limit");
            toast("采样中断或达到时长上限，已保存录制");
        }
        if (previousRaw != null && dot(previousRaw, raw) < 0f) negate(raw);
        previousRaw = raw.clone();
        window.offer(rawTimestamp, raw);
        q = raw;
        lastSensorTimestampNs = rawTimestamp;
        lastAccuracy = event.accuracy;
        if (base == null) {
            base = raw.clone();
            resetFilter(rawTimestamp);
            return;
        }
        float[] relative = relativeQuaternion(base, raw);
        filteredRelative = poseFilter.update(rawTimestamp, relative);
        output = axisSnap.update(rawTimestamp, filteredRelative);
        if (held && press != null) press.offer(rawTimestamp, output.pose);
        if (recording) {
            frames.add((rawTimestamp - sessionCalibRawNs) / 1_000_000L + " " + Arrays.toString(output.pose));
            addEvent(
                    "sample",
                    true,
                    relative,
                    raw,
                    rawTimestamp,
                    event.accuracy);
            if (frames.size()==1 || frames.size()%250==0) persistEvents();
        }
    }

    private void resetFilter(long timestampNs) {
        poseFilter.reset(timestampNs);
        filteredRelative = IDENTITY;
        output = axisSnap.reset(timestampNs, filteredRelative, snapSwitch.isChecked());
    }

    @Override
    public void onAccuracyChanged(Sensor changedSensor, int accuracy) {
        lastAccuracy = accuracy;
    }

    static float[] relativeQuaternion(float[] start, float[] current) {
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
