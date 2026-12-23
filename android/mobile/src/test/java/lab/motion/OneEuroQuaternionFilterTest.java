package lab.motion;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class OneEuroQuaternionFilterTest {
    private final OneEuroQuaternionFilter filter = new OneEuroQuaternionFilter();

    private static float[] axisAngle(int axis, double degrees) {
        double radians = Math.toRadians(degrees) / 2;
        float[] q = {(float) Math.cos(radians), 0, 0, 0};
        q[axis] = (float) Math.sin(radians);
        return q;
    }

    @Test
    public void matchesPythonWithUnevenIntervalsAndMultipleAxes() {
        filter.reset(0);
        float[] first = filter.update(19_000_000, axisAngle(1, 0.05));
        assertEquals(0.00003719736f, first[1], 1e-9f);
        filter.update(39_000_000, axisAngle(2, 0.5));
        filter.update(60_000_000, axisAngle(3, 5));
        float[] result = filter.update(82_000_000, axisAngle(3, -3));
        assertArrayEquals(new float[] {0.99978878f, 0.000000463263f, 0.00002427027f, -0.020552233f},
                result, 1e-7f);
    }

    @Test
    public void handlesQuaternionSignAndRepeatedOrReorderedTimestamps() {
        filter.reset(0);
        float[] pose = axisAngle(2, 15);
        float[] first = filter.update(20_000_000, pose);
        assertArrayEquals(first, filter.update(20_000_000, axisAngle(1, 90)), 0f);
        assertArrayEquals(first, filter.update(10_000_000, axisAngle(1, 90)), 0f);
        for (int i = 0; i < pose.length; i++) pose[i] *= -1;
        float[] next = filter.update(40_000_000, pose);
        assertTrue(next[2] > first[2] && next[2] < -pose[2]);
        assertEquals(1, Math.hypot(next[0], next[2]), 1e-7);
    }

    @Test
    public void gapAndCalibrationDiscardHistory() {
        filter.reset(0);
        filter.update(20_000_000, axisAngle(1, 30));
        float[] next = axisAngle(3, 10);
        assertArrayEquals(next, filter.update(220_000_000, next), 1e-7f);
        filter.reset(230_000_000);
        float[] identity = {1, 0, 0, 0};
        assertArrayEquals(identity, filter.update(250_000_000, identity), 0f);
        assertThrows(IllegalArgumentException.class, () -> filter.update(270_000_000, new float[4]));
        assertArrayEquals(identity, filter.update(270_000_000, identity), 0f);
    }
}
