package lab.motion;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONObject;

/** Read-only, one outstanding frame. Never queues work on the control executor. */
final class SimView extends FrameLayout {
    private final ImageView image;
    private final TextView status;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService decoder = Executors.newSingleThreadExecutor();
    private volatile int generation;
    private volatile boolean active;
    private volatile long displayed;
    private volatile int videoEpoch;
    Runnable onFrameLoss = () -> {};

    int epoch() { return videoEpoch; }

    boolean fresh(int epoch) {
        long at = displayed;
        return active && epoch == videoEpoch && at != 0 &&
                SystemClock.elapsedRealtime()-at < 1200;
    }

    private void invalidateStream() {
        if (displayed == 0) return;
        displayed=0;
        videoEpoch++;
        onFrameLoss.run();
    }
    Experiment experiment;
    private boolean stale;
    private long last, window, replayUntil;
    private int count, fps;

    SimView(Context context) {
        super(context);
        setVisibility(GONE);
        setBackgroundColor(0xff081620);
        image = new ImageView(context);
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        addView(image, new LayoutParams(-1,-1));
        status = new TextView(context);
        status.setTextSize(13);
        status.setPadding(16,8,16,8);
        status.setBackgroundColor(0xd0102230);
        addView(status, new LayoutParams(-1,-2,Gravity.BOTTOM));
    }

    @Override protected void onMeasure(int width, int height) {
        int w = MeasureSpec.getSize(width);
        super.onMeasure(width, MeasureSpec.makeMeasureSpec(w*9/16,MeasureSpec.EXACTLY));
    }

    void startStream() {
        if (active) return;
        active = true;
        stale = false;
        status.setTextColor(0xffc3e8eb);
        status.setText("Isaac Sim  ·  等待画面");
        window = SystemClock.elapsedRealtime();
        replayUntil = last = 0;
        count = fps = 0;
        request(++generation,0);
        ui.postDelayed(watch,300);
    }

    private final Runnable watch = new Runnable() {
        @Override public void run() {
            if (!active) return;
            long now = SystemClock.elapsedRealtime();
            if (now > replayUntil && now - (last == 0 ? window : last) >= 1200) {
                if (!stale && experiment!=null) {
                    experiment.frame(SystemClock.elapsedRealtimeNanos(),null,0,0,true);
                    stale=true;
                }
                invalidateStream();
                status.setTextColor(0xffffcc80);
                status.setText(last == 0 ? "未收到画面 · 请检查连接" : "画面中断 · 请松手并检查停止回执");
            }
            ui.postDelayed(this,100);
        }
    };

    void stopStream() {
        active = false;
        displayed=0;
        videoEpoch++;
        generation++;
        ui.removeCallbacksAndMessages(null);
        image.setImageDrawable(null);
    }

    void close() {
        stopStream();
        decoder.shutdownNow();
    }

    private void request(int token, long after) {
        if (token != generation) return;
        decoder.execute(() -> {
            if (token != generation) return;
            HttpURLConnection c = null;
            try {
                URL url = new URL("http://127.0.0.1:18764/frame/" + after);
                c = (HttpURLConnection)url.openConnection(Proxy.NO_PROXY);
                c.setInstanceFollowRedirects(false);
                c.setUseCaches(false);
                c.setRequestProperty("Accept-Encoding","identity");
                c.setConnectTimeout(750);
                c.setReadTimeout(1800);
                int code = c.getResponseCode();
                if (code == 204 || code == 409) {
                    // A restarted simulation has its own sequence starting at one.
                    ui.post(() -> {
                        if(token!=generation) return;
                        if(code==409) invalidateStream();
                        request(token,code == 409 ? 0 : after);
                    });
                    return;
                }
                int n = c.getContentLength();
                if (code != 200 || n < 4 || n > 2000000 || !"image/jpeg".equals(c.getContentType()))
                    throw new IOException("HTTP " + code + " size=" + n + " type=" + c.getContentType());
                JSONObject meta = new JSONObject(c.getHeaderField("X-Frame"));
                long seq = meta.getLong("seq");
                if (meta.optBoolean("replay",false)) {
                    ui.post(() -> {
                        if (token != generation) return;
                        replayUntil = SystemClock.elapsedRealtime()+1600;
                        invalidateStream();
                        status.setTextColor(0xffffcc80);
                        status.setText("历史回放占用端口 · 请关闭回放并松手");
                    });
                    ui.postDelayed(() -> request(token,0),1000);
                    return;
                }
                if (seq <= after) throw new IOException("Old frame");
                String label = meta.optBoolean("fixture") ? "测试图像 · 未连接云端" :
                        String.format(Locale.CHINA,"Isaac Sim  ·  %s  ·  %.1f°",
                        meta.getBoolean("tracking") ? "跟随中" : "保持中",meta.getDouble("deg"));
                byte[] data = new byte[n];
                try (InputStream in = c.getInputStream()) {
                    new java.io.DataInputStream(in).readFully(data);
                }
                long begin=SystemClock.elapsedRealtimeNanos();
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(data,0,n,opts);
                if (opts.outWidth <= 0 || opts.outHeight <= 0 ||
                        opts.outWidth > 1920 || opts.outHeight > 1080 ||
                        !"image/jpeg".equals(opts.outMimeType)) throw new IOException("Invalid JPEG bounds "+opts.outWidth+"x"+opts.outHeight+" "+opts.outMimeType);
                if (opts.outWidth > 1280) opts.inSampleSize = 2;
                opts.inJustDecodeBounds = false;
                Bitmap frame = BitmapFactory.decodeByteArray(data,0,n,opts);
                if (frame == null) throw new IOException();
                long decoded=SystemClock.elapsedRealtimeNanos();
                ui.post(() -> {
                    if (token != generation) return;
                    if (displayed!=0 && !fresh(videoEpoch)) invalidateStream();
                    displayed=SystemClock.elapsedRealtime();
                    image.setImageBitmap(frame);
                    long applied=SystemClock.elapsedRealtimeNanos();
                    if (experiment!=null) experiment.frame(applied,meta,(decoded-begin)/1e6,
                            (applied-decoded)/1e6,false);
                    stale=false;
                    replayUntil = 0;
                    last = SystemClock.elapsedRealtime();
                    count++;
                    if (last-window >= 1000) {
                        fps = Math.round(count*1000f/(last-window));
                        count = 0;
                        window = last;
                    }
                    status.setTextColor(0xffa3f0db);
                    status.setText(label + (fps > 0 ? "  ·  "+fps+" FPS" : ""));
                    request(token,seq);
                });
            } catch (Exception unavailable) {
                ui.postDelayed(() -> request(token,after),500);
            } finally {
                if (c != null) c.disconnect();
            }
        });
    }
}
