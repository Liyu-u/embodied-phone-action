package lab.motion;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Only device loopback. adb reverse maps this port to the PC receiver. */
final class PreviewHttp implements ArmPlayer.Link {
    @Override public float[] actual() { return actual; }
    interface Feedback {
        void accept(String event, long ns, float[] actual, long steps, float[] command);
    }
    private final Feedback feedback;
    interface Observer {
        void record(String event,int seq,long start,long end,JSONObject ack,String failure);
    }
    Observer observer;
    Runnable onRequest;
    long markerNs;
    StopGate gate;
    boolean probeOnly;
    private Object token;
    private volatile int issued;
    private volatile String gestureId;
    String gestureId() { return gestureId; }
    static final class Superseded extends IOException {
        Superseded() { super("SUPERSEDED"); }
    }

    static boolean superseded(JSONObject ack,String id,int seq,long ns,int issued) {
        long newer=ack.optLong("latest_seq",-1);
        return "error".equals(ack.optString("status")) && "ORDER".equals(ack.optString("reason"))
                && id!=null && id.equals(ack.optString("session")) && ack.optLong("seq",-1)==seq
                && newer>seq && newer<=issued && ack.optLong("latest_ns",-1)>ns;
    }
    java.util.function.BooleanSupplier videoReady=()->false;
    private boolean requiresVideo, verifyStop, receiverOnly, wrongSource;
    private String boot;
    private volatile long requested;
    private int window=1, lastPose;
    private final Object delivery = new Object();
    private volatile String active;
    private volatile boolean closing;
    private java.util.concurrent.FutureTask<Void> stopTask;
    boolean closed() { return closing; }
    @Override public int poseWindow() { return window; }
    @Override public synchronized void requestStop() {
        requested=clock.getAsLong();
        if (active!=null && stopTask==null) {
            String id=active;
            closing=true;
            stopTask=new java.util.concurrent.FutureTask<>(()->{ post("stop",id,0,0,null); return null; });
            new Thread(stopTask,"motion-stop").start();
        }
    }
    java.util.function.LongSupplier clock=System::nanoTime;
    float[] actual;
    long steps;
    PreviewHttp() { this(null); }
    private final String origin;
    PreviewHttp(Feedback feedback) { this(feedback,18763); }
    PreviewHttp(Feedback feedback, int port) {
        this.feedback = feedback;
        origin = "http://127.0.0.1:"+port;
    }

    static final class Rejected extends IOException {
        Rejected(String reason) { super(reason); }
    }

    private JSONObject post(String event, String session, int seq, long ns, float[] q)
            throws IOException {
        if (onRequest!=null) onRequest.run();
        long start=clock.getAsLong();
        JSONObject[] reply=new JSONObject[1];
        String failure=null;
        try {
            return exchange(event,session,seq,ns,q,reply);
        } catch (IOException e) {
            failure=e instanceof Superseded ? "SUPERSEDED" : e instanceof Rejected ? e.getMessage() :
                    e instanceof java.net.SocketTimeoutException ? "TIMEOUT" :
                    reply[0]==null ? "DISCONNECT" : "INVALID_ACK";
            throw e;
        } finally {
            long received=clock.getAsLong();
            if ("stop".equals(event) && requested!=0 && failure==null && reply[0]!=null) {
                try { reply[0].put("release_ack_ms",(received-requested)/1e6); }
                catch (JSONException ignored) { /* Metrics cannot invalidate a STOP. */ }
            }
            synchronized (delivery) {
                if(observer!=null)
                    observer.record(event,seq,start,received,reply[0],failure);
            }
        }
    }

    private JSONObject exchange(String event,String session,int seq,long ns,float[] q,JSONObject[] reply)
            throws IOException {
        HttpURLConnection c = (HttpURLConnection)
                new URL(origin + "/live").openConnection(Proxy.NO_PROXY);
        try {
            JSONObject data = new JSONObject().put("event", event);
            if (session != null) data.put("session", session);
            if (!event.equals("stop")) {
                data.put("version", 1).put("frame", "phone_relative")
                        .put("cal", calibration).put("seq", seq).put("ns", ns);
            }
            if (q != null) data.put("q", new JSONArray(q));
            byte[] body = data.toString().getBytes(StandardCharsets.UTF_8);
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(150);
            c.setReadTimeout(150);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("Origin", origin);
            c.setFixedLengthStreamingMode(body.length);
            try (OutputStream out = c.getOutputStream()) { out.write(body); }
            if (c.getResponseCode() != 200) throw new IOException("HTTP");
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (InputStream in = c.getInputStream()) {
                byte[] buffer = new byte[512];
                int n;
                while ((n = in.read(buffer)) != -1) {
                    if (bytes.size() + n > 4096) throw new IOException("Size");
                    bytes.write(buffer, 0, n);
                }
            }
            JSONObject ack = new JSONObject(bytes.toString("UTF-8"));
            reply[0]=ack;
            if (event.equals("stop")) {
                if (wrongSource || receiverOnly!="receiver".equals(ack.optString("stop_scope"))) throw new Rejected("STOP_UNVERIFIED");
                if (((gate!=null || ack.has("session")) && !session.equals(ack.optString("session"))) ||
                        ((verifyStop || gate!=null) && !Boolean.TRUE.equals(ack.opt("stop_verified"))))
                    throw new Rejected("STOP_UNVERIFIED");
                if (!"stopped".equals(ack.optString("status")) ||
                        !"STOP".equals(ack.optString("reason"))) throw new IOException("Stop");
            } else {
                if (!"ack".equals(ack.optString("status"))) {
                    if ("pose".equals(event) && window>1 && !closing &&
                            superseded(ack,session,seq,ns,issued)) throw new Superseded();
                    String reason = ack.optString("reason", "FORMAT");
                    if ("SESSION".equals(reason)) reason = ack.optString("last", reason);
                    throw new Rejected(reason.matches("[A-Z_]{1,32}") ? reason : "FORMAT");
                }
                String id = ack.getString("session");
                if (!id.matches("[a-f0-9]{32}") || ack.getLong("seq") != seq ||
                        (session != null && !session.equals(id)) ||
                        !(q == null ? "WAITING" : "TRACKING").equals(ack.getString("state")))
                    throw new IOException("ACK");
            }
            synchronized (delivery) {
                if ("pose".equals(event)) {
                    if (closing || seq<=lastPose || !session.equals(active)) throw new Superseded();
                    lastPose=seq;
                }
                actual = null;
                if (ack.has("actual")) {
                    actual = ArmTrace.read(ack.getJSONArray("actual"));
                    steps = ack.getLong("steps");
                    if (feedback != null) feedback.accept(event, ns, actual, steps, q);
                }
            }
            return ack;
        } catch (JSONException invalid) {
            throw new IOException(invalid);
        } finally {
            c.disconnect();
        }
    }

    private String calibration;

    @Override public String start(long ns) throws IOException {
        token=new Object();
        if (gate!=null) gate.begin(token,probeOnly);
        gestureId="g-"+ns; // Monotonic start within the recording, never the control token.
        issued=0;
        try {
            return open(ns);
        } catch (IOException | RuntimeException error) {
            if (gate!=null) gate.finish(token,false);
            throw error;
        }
    }

    private String open(long ns) throws IOException {
        calibration = "hold-" + ns;
        JSONObject ack=post("start", null, 0, ns, null);
        String id=ack.optString("session");
        requiresVideo=ack.optBoolean("video_required",false);
        receiverOnly="receiver".equals(ack.optString("stop_scope"));
        verifyStop=ack.optBoolean("verify_stop",false);
        synchronized (this) {
            window=Math.max(1,Math.min(8,ack.optInt("pose_window",1)));
            lastPose=0;
            stopTask=null;
            requested=0;
            closing=false;
            active=id;
        }
        String server=ack.optString("boot","");
        String source=receiverOnly ? "receiver" : ack.optString("source","");
        wrongSource=gate!=null && (!verifyStop || !gate.bind(token,source));
        if (gate!=null && (!verifyStop || wrongSource)) {
            stop(id);
            throw new Rejected("STOP_UNVERIFIED");
        }
        if (boot!=null && !boot.equals(server)) {
            stop(id);
            throw new Rejected("SERVER_RESTART");
        }
        boot=server;
        return id;
    }

    @Override public void pose(String id, int seq, long ns, float[] q) throws IOException {
        if (probeOnly) throw new Rejected("VERIFY_ONLY");
        synchronized (this) { issued=Math.max(seq,issued); }
        if (closing || !id.equals(active)) throw new Rejected("SESSION");
        if (requiresVideo && !videoReady.getAsBoolean()) throw new Rejected("VIDEO_STALE");
        post("pose", id, seq, ns, q);
    }

    @Override public void stop(String id) throws IOException {
        boolean verified=false;
        try {
            awaitStop(id);
            verified=true;
        } finally {
            if (gate!=null) gate.finish(token,verified);
        }
    }

    private void awaitStop(String id) throws IOException {
        java.util.concurrent.FutureTask<Void> task;
        synchronized (this) {
            closing=true;
            active=null;
            task=stopTask;
        }
        if (task==null) post("stop", id, 0, 0, null);
        else try {
            task.get(190,java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (Exception error) {
            if (error instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new IOException("STOP_UNVERIFIED",error);
        }
    }
}
