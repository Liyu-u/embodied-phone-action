package lab.motion;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import static org.junit.Assert.*;

public class LivePreviewTest implements LivePreview.Wire {
    final float[] zero = {1,0,0,0};
    final List<float[]> sent = new ArrayList<>();
    long now = 1000000000L;
    int starts, stops;
    String reason;
    boolean early, fail, gap;
    boolean slow;
    LivePreview press = new LivePreview(this, (source, count, end) -> reason=end, () -> now, now, zero);

    @Override public String start(long ns) {
        starts++;
        if (early) press.cancel("STOP");
        if (slow) {
            now += 105000000L;
            press.offer(now,new float[]{.9999619f,.008726535f,0,0});
        }
        return "test";
    }

    @Override public void pose(String id, int seq, long ns, float[] q) throws IOException {
        assertEquals("test", id);
        if (seq==1) assertFalse(press.trackingAt(now));
        else {
            assertTrue(press.trackingAt(now));
            assertFalse(press.trackingAt(now+200000000L));
        }
        assertEquals(sent.size()+1, seq);
        sent.add(q);
        if (slow) {
            assertEquals(now,ns);
            press.cancel("STOP");
            return;
        }
        if (fail) throw new IOException();
        if (seq == 1) {
            now += gap ? 200000000L : 40000000L;
            if (!gap) press.offer(now-20000000L, zero);
            press.offer(now, new float[]{.9999619f,.008726535f,0,0});
        } else {
            press.cancel("STOP");
        }
    }

    @Override public void stop(String session) { stops++; }

    @Test(timeout=2000) public void neutralThenLatestOnly() {
        press.run();
        assertEquals(2, sent.size());
        assertArrayEquals(zero, sent.get(0), 0);
        assertEquals(.008726535f, sent.get(1)[1], .000001f);
        assertEquals("STOP", reason);
        assertEquals(1, stops);
    }

    @Test public void rejectStaleOrFutureSensorTime() {
        assertTrue(Main.freshSample(now,now-199999999L));
        assertFalse(Main.freshSample(now,now-200000000L));
        assertFalse(Main.freshSample(now,now+1));
        assertFalse(Main.freshSample(now,0));
    }

    @Test public void fastReleaseBeforeStart() {
        press.cancel("STOP");
        press.run();
        assertEquals(0, starts);
        assertTrue(sent.isEmpty());
    }

    @Test(timeout=2000) public void cloudAckUsesFreshSensorTimeAndOriginalReference() {
        slow = true;
        press.run();
        assertEquals(1,sent.size());
        assertEquals(.008726535f,sent.get(0)[1],.000001f);
        assertEquals(1,stops);
    }

    @Test public void releaseDuringStart() {
        early = true;
        press.run();
        assertTrue(sent.isEmpty());
        assertEquals(1, stops);
    }

    @Test public void sensorGapDoesNotResume() {
        gap = true;
        press.run();
        assertEquals("SENSOR_TIMEOUT", reason);
        assertEquals(1, sent.size());
        assertEquals(1, stops);
    }

    @Test public void lostConnectionDoesNotRetryPose() {
        fail = true;
        press.run();
        assertEquals("连接中断", reason);
        assertEquals(1, sent.size());
        assertEquals(1, stops);
    }

    @Test(timeout=2000) public void newHoldUsesItsOwnOrigin() {
        float[] tilted = {.9999619f,.008726535f,0,0};
        press = new LivePreview(this, (s,n,r) -> reason=r, () -> now, now, tilted);
        press.run();
        assertArrayEquals(zero, sent.get(1), .000001f);
    }
}
