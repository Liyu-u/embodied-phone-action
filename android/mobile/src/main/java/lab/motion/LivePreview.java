package lab.motion;

import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.LongSupplier;

/** One press, one receiver session. Only the worker performs network I/O. */
final class LivePreview implements Runnable {
    interface Wire {
        String start(long ns) throws IOException;
        void pose(String session, int seq, long ns, float[] q) throws IOException;
        void stop(String session) throws IOException;
        default void requestStop() {}
        default int poseWindow() { return 0; }
    }

    interface Listener {
        void update(LivePreview press, int accepted, String endReason);
    }

    private static final long EXPIRE_NS = 200_000_000L;
    private static final long INTERVAL_NS = 20_000_000L;
    private final Wire wire;
    private final Listener listener;
    private final LongSupplier clock;
    private final long startNs;
    private final float[] origin;
    private float[] latest;
    private long latestNs;
    private volatile String end;
    private volatile long acknowledgedSample = -1;

    // Local observation only. Never used as authority to send a pose.
    boolean trackingAt(long sampleNs) {
        long at = acknowledgedSample;
        return end == null && at >= 0 && sampleNs >= at && sampleNs - at < EXPIRE_NS;
    }

    private int inFlight, accepted;
    private static final ExecutorService SEND = Executors.newFixedThreadPool(8, r -> {
        Thread t = new Thread(r,"motion-pose");
        t.setDaemon(true);
        return t;
    });

    private void dispatch(String session, int seq, long ns, float[] q) {
        inFlight++;
        SEND.execute(() -> {
            try {
                if (end != null) return;
                if (clock.getAsLong()-ns >= EXPIRE_NS) { cancel("SENSOR_TIMEOUT"); return; }
                wire.pose(session,seq,ns,q);
                synchronized (this) {
                    if (end != null) return;
                    acknowledgedSample=Math.max(acknowledgedSample,ns);
                    accepted++;
                    if (accepted==1 || accepted%5==0) listener.update(this,accepted,null);
                }
            } catch (PreviewHttp.Superseded ignored) {
                // No new ACK, no renewal of the tracking window.
            } catch (IOException | RuntimeException error) {
                cancel(error instanceof PreviewHttp.Rejected ? error.getMessage() : "连接中断");
            } finally {
                synchronized (this) { inFlight--; notifyAll(); }
            }
        });
    }

    // No unsent sample queue. A full window leaves just the latest sensor value.
    private synchronized void stream(String id,int window,long firstNs,float[] first)
            throws InterruptedException {
        long sent=firstNs, next=clock.getAsLong()+INTERVAL_NS;
        int seq=1;
        dispatch(id,seq,firstNs,first);
        while (valid()) {
            long now=clock.getAsLong();
            if (inFlight>=window || latestNs<=sent || now<next) {
                wait(now<next ? Math.max(1,(next-now+999999)/1000000) : 10);
                continue;
            }
            if (latestNs-sent>=EXPIRE_NS) { cancel("SENSOR_TIMEOUT"); break; }
            sent=latestNs;
            next=now+INTERVAL_NS;
            dispatch(id,++seq,sent,Main.relativeQuaternion(origin,latest));
        }
    }

    private boolean completed;
    boolean completed() { return completed; }

    LivePreview(Wire wire, Listener listener, LongSupplier clock, long ns, float[] pose) {
        this.wire = wire;
        this.listener = listener;
        this.clock = clock;
        startNs = latestNs = ns;
        origin = latest = pose.clone();
    }

    synchronized void offer(long ns, float[] pose) {
        if (end != null || ns <= latestNs) return;
        if (ns - latestNs >= EXPIRE_NS) {
            cancel("SENSOR_TIMEOUT");
            return;
        }
        latestNs = ns;
        latest = pose.clone();
        notifyAll();
    }

    synchronized void cancel(String reason) {
        if (end == null) {
            end = reason;
            wire.requestStop();
        }
        notifyAll();
    }

    private synchronized boolean valid() {
        if (clock.getAsLong() - latestNs >= EXPIRE_NS) cancel("SENSOR_TIMEOUT");
        return end == null;
    }

    @Override public void run() {
        String session = null;
        int count = 0;
        long sent = startNs;
        String failure = null;
        try {
            if (!valid() || clock.getAsLong() - startNs >= EXPIRE_NS) {
                cancel("SENSOR_TIMEOUT");
                return;
            }
            session = wire.start(startNs);
            // A cloud ACK can consume most of the sensor freshness budget.
            // Use a sample actually taken during the handshake if available.
            if (!valid() || clock.getAsLong() - startNs >= EXPIRE_NS) {
                cancel("SENSOR_TIMEOUT");
                return;
            }
            float[] first;
            synchronized (this) {
                if (!valid()) return;
                if (latestNs - startNs >= INTERVAL_NS) {
                    sent = latestNs;
                    first = Main.relativeQuaternion(origin, latest);
                } else {
                    first = new float[]{1,0,0,0};
                }
            }
            if (end != null) return;
            int window=wire.poseWindow();
            if (window>0) {
                stream(session,Math.min(8,window),Math.max(startNs+1,sent),first);
                count=accepted;
                return;
            }
            wire.pose(session, 1, Math.max(startNs + 1, sent), first);
            acknowledgedSample = sent;
            count = 1;
            listener.update(this, count, null);
            while (true) {
                float[] pose;
                synchronized (this) {
                    while (valid() && latestNs - sent < INTERVAL_NS) wait(20);
                    if (!valid()) break;
                    if (latestNs - sent >= EXPIRE_NS) {
                        cancel("SENSOR_TIMEOUT");
                        break;
                    }
                    sent = latestNs;
                    pose = latest;
                }
                float[] delta = Main.relativeQuaternion(origin, pose);
                if (end != null) break;
                wire.pose(session, count + 1, sent, delta);
                acknowledgedSample = sent;
                count++;
                if (count % 5 == 0) listener.update(this, count, null);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            failure = "INTERRUPTED";
        } catch (IOException | RuntimeException error) {
            failure = error instanceof PreviewHttp.Rejected ? error.getMessage() : "连接中断";
        } finally {
            acknowledgedSample = -1;
            if (session != null) {
                try {
                    wire.stop(session);
                } catch (IOException | RuntimeException error) {
                    failure = "停止未确认";
                }
            }
            completed = failure == null && "STOP".equals(end) && count > 0;
            listener.update(this, count, failure == null ? end : failure);
        }
    }
}
