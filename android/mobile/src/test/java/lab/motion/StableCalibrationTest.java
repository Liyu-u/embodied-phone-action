package lab.motion;
import org.junit.Test;
import static org.junit.Assert.*;

public class StableCalibrationTest {
    StableCalibration w=new StableCalibration();
    void add(int i,double deg) {
        double x=Math.toRadians(deg/2);
        int s=i%2==0?1:-1;
        w.offer(i*20_000_000L,new float[]{s*(float)Math.cos(x),s*(float)Math.sin(x),0,0});
    }
    @Test public void signFlipsAndSmallJitter() throws Exception {
        for(int i=0;i<20;i++) add(i,12+(i%2==0?.05:-.05));
        StableCalibration.Result r=w.evaluate(390000000L);
        assertTrue(r.stable());
        assertEquals(.05,r.rms,.001);
        assertEquals(12,Math.toDegrees(2*Math.atan(r.base[1]/r.base[0])),.001);
        assertEquals(20,new org.json.JSONObject(r.json()).getInt("samples"));
    }
    @Test public void rejectMotionAndRecover() {
        for(int i=0;i<20;i++) add(i,i*.1);
        assertFalse(w.evaluate(390000000L).stable());
        for(int i=20;i<=40;i++) add(i,2);
        assertTrue(w.evaluate(800000000L).stable());
        add(41,2.5);
        assertFalse(w.evaluate(820000000L).stable());
    }
    @Test public void driftInsideFormerSpreadLimits() throws Exception {
        for(double speed:new double[]{-1,-.6,0,.25,.6,1}) {
            w.clear();
            for(int i=0;i<=20;i++) add(i,12+speed*i*.02+.005*Math.sin(i));
            var result=w.evaluate(400000000L);
            assertTrue(result.peak<.35 && result.rms<.15);
            assertEquals(Math.abs(speed),result.driftDps,.02);
            assertEquals(Math.abs(speed)<.45,result.stable());
            assertEquals(!result.stable(),new org.json.JSONObject(result.json()).getBoolean("drifting"));
        }
    }
    @Test public void gapsAndAge() {
        for(int i=0;i<15;i++) add(i,0);
        assertNull(w.evaluate(280000000L));
        add(15,0);
        assertNotNull(w.evaluate(499999999L));
        assertNull(w.evaluate(500000000L));
        add(21,0);
        assertNull(w.evaluate(420000000L));
    }
}
