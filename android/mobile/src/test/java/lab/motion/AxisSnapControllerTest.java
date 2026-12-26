package lab.motion;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class AxisSnapControllerTest {
    private final AxisSnapController snap = new AxisSnapController();
    private static final float[] ZERO = {1, 0, 0, 0};

    // A signed X twist with a known perpendicular Y swing.
    private static float[] pose(double x, double y) {
        double a = Math.toRadians(x / 2), b = Math.toRadians(y / 2);
        return new float[] {(float) (Math.cos(a) * Math.cos(b)), (float) (Math.sin(a) * Math.cos(b)),
                (float) (Math.cos(a) * Math.sin(b)), (float) (-Math.sin(a) * Math.sin(b))};
    }

    private AxisSnapController.Output hold(float[] q, boolean enabled) {
        snap.reset(0, ZERO, enabled);
        AxisSnapController.Output last = null;
        for (int i = 1; i <= 20; i++) last = snap.update(i * 20_000_000L, q);
        return last;
    }

    @Test
    public void waitsThenBlendsAndPreservesSignedTwist() {
        float[] q = pose(-15, 1.5);
        snap.reset(0, ZERO, true);
        float previous = 0;
        for (int i = 1; i <= 20; i++) {
            AxisSnapController.Output out = snap.update(i * 20_000_000L, q);
            if (i <= 9) assertArrayEquals(q, out.pose, 0f);
            if (i == 13) assertTrue(out.weight > 0 && out.weight < 1);
            assertTrue(out.weight >= previous);
            previous = out.weight;
            if (i == 20) {
                assertEquals("X", out.state);
                assertEquals(1f, out.weight, 0f);
                assertArrayEquals(pose(-15, 0), out.pose, 1e-6f);
            }
        }
    }

    @Test
    public void leavesFreeMotionAndDisabledModeUntouched() {
        for (float[] q : new float[][] {ZERO, pose(1, 0.1), pose(15, 4), pose(35, 1),
                pose(179.99, 1), pose(10, 10)}) {
            AxisSnapController.Output out = hold(q, true);
            assertEquals("free", out.state);
            assertArrayEquals(q, out.pose, 0f);
        }
        float[] q = pose(15, 1);
        AxisSnapController.Output off = hold(q, false);
        assertEquals("off", off.state);
        assertArrayEquals(q, off.pose, 0f);
    }

    @Test
    public void neverLocksFastMotionEvenAlongAnAxis() {
        snap.reset(0, ZERO, true);
        for (int i = 1; i <= 20; i++) {
            float[] q = pose(i * 1.2, 0.5);
            assertArrayEquals(q, snap.update(i * 20_000_000L, q).pose, 0f);
        }
    }

    @Test
    public void releasesOnCompoundMotionOrGapAndIgnoresOldSamples() {
        float[] q = pose(15, 1);
        AxisSnapController.Output locked = hold(q, true);
        assertEquals("X", locked.state);
        assertEquals(locked, snap.update(390_000_000, ZERO));
        float[] mixed = pose(15, 8);
        assertArrayEquals(mixed, snap.update(420_000_000, mixed).pose, 0f);
        hold(q, true);
        assertEquals("free", snap.update(600_000_000, q).state);
        assertArrayEquals(ZERO, snap.reset(700_000_000, ZERO, true).pose, 0f);
    }

    @Test public void deliberateSecondaryAdjustmentSurvivesHoldAndResets() {
        hold(pose(15,0),true);
        float[] target=pose(15,-1.5);
        boolean sawBlend=false;
        for (int i=1;i<=350;i++) {
            float[] q=pose(15,-1.5*Math.min(i/250.,1));
            if(i%2==0) for(int j=0;j<4;j++) q[j]=-q[j];
            AxisSnapController.Output out=snap.update(400_000_000L+i*20_000_000L,q);
            if(out.weight>0 && out.weight<1) sawBlend=true;
        }
        assertTrue(sawBlend);
        assertTrue(snap.preservingCompound());
        assertArrayEquals(target,snap.update(7_420_000_000L,target).pose,0f);
        snap.update(7_440_000_000L,ZERO);
        assertTrue(!snap.preservingCompound());
    }

    @Test public void fineAdjustmentAndReacquisition() {
        hold(pose(15,0),true);
        long ns=400_000_000L;
        for(int i=1;i<=600;i++) snap.update(ns+=20_000_000L,pose(15,.4*i/600));
        assertTrue(snap.preservingCompound());
        for(int i=1;i<=100;i++) snap.update(ns+=20_000_000L,pose(15,.4*(1-i/100.)));
        for(int i=1;i<=60;i++) snap.update(ns+=20_000_000L,pose(15,.02*Math.sin(i)));
        assertTrue(!snap.preservingCompound());
        assertEquals(1,snap.update(ns+=20_000_000L,pose(15,.02)).weight,0);
        for(int i=1;i<=100;i++) snap.update(ns+=20_000_000L,pose(15,-.5*i/100));
        assertTrue(snap.preservingCompound());
        for(int i=1;i<=20;i++) snap.update(ns+=20_000_000L,pose(15,0));
        assertTrue(snap.preservingCompound());
        assertEquals(0,snap.update(ns+20_000_000L,pose(15,.32)).weight,0);
    }

    @Test public void coupledBiasOnShortTurnCannotUseHoldAsMotionTime() {
        snap.reset(0,ZERO,true);
        AxisSnapController.Output out=null;
        for (int i=1;i<=500;i++) {
            double u=Math.min(1,i/100.);
            out=snap.update(20_000_000L*i,pose(14*u,.42*u));
        }
        assertEquals(1,out.weight,0);
        assertTrue(!snap.preservingCompound());
    }

    @Test public void longHoldWithBiasAndNoiseRemainsLocked() {
        hold(pose(15,.45),true);
        for(int i=1;i<=800;i++) {
            double y=.45+.06*Math.sin(.6*i)+.04*Math.sin(.01*i);
            assertEquals("X",snap.update(400_000_000L+20_000_000L*i,pose(15,y)).state);
        }
    }

    @Test public void slowDiagonalIsNotFlattened() {
        snap.reset(0,ZERO,true);
        for(int i=1;i<=200;i++) snap.update(i*20_000_000L,pose(-15*i/200.,1.5*i/200.));
        assertTrue(snap.preservingCompound());
        assertArrayEquals(pose(-15,1.5),snap.update(4_020_000_000L,pose(-15,1.5)).pose,0f);
        snap.update(4_220_000_000L,pose(-15,1.5));
        assertTrue(!snap.preservingCompound());
    }

    @Test public void ordinarySingleAxisWithCoupledBiasStillSnaps() {
        snap.reset(0,ZERO,true);
        AxisSnapController.Output out=null;
        for(int i=1;i<=150;i++) {
            double level=.5-.5*Math.cos(Math.PI*Math.min(1,i*1.4/150));
            out=snap.update(i*20_000_000L,pose(15*level,1.2*level));
        }
        assertEquals("X",out.state);
        assertEquals(1f,out.weight,0);
    }

    @Test public void constantBiasAndAlternatingNoiseRemainSnapped() {
        hold(pose(15,1),true);
        for(int i=1;i<=200;i++) {
            double side=1+.08*Math.sin(.6*i);
            assertEquals("X",snap.update(400_000_000L+i*20_000_000L,pose(15,side)).state);
        }
        assertTrue(!snap.preservingCompound());
    }

    @Test
    public void quaternionSignAndSlowReleaseAreContinuous() {
        float[] q = pose(15, 2.4);
        hold(q, true);
        float[] flipped = q.clone();
        for (int i = 0; i < 4; i++) flipped[i] *= -1;
        assertEquals("X", snap.update(420_000_000, flipped).state);
        AxisSnapController.Output partial = snap.update(440_000_000, pose(15, 2.8));
        assertTrue(partial.weight > 0 && partial.weight < 1);
        snap.update(460_000_000, pose(15, 3.2));
        assertEquals("free", snap.update(480_000_000, pose(15, 3.6)).state);
    }
}
