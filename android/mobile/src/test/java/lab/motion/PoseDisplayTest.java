package lab.motion;

import org.junit.Test;
import static org.junit.Assert.*;

public class PoseDisplayTest {
    @Test public void signedAxesAndReplay() {
        for(int i=1;i<=3;i++) for(int sign:new int[]{-1,1}) {
            float[] q={.99144486f,0,0,0};
            q[i]=sign*.13052619f;
            double[] d=PoseDisplay.degrees(q);
            assertEquals(15,d[0],.0001);
            assertEquals(sign*15,d[i],.0001);
            String label=" XYZ".charAt(i)+(sign>0?" +15.00°":" -15.00°");
            assertTrue(PoseDisplay.format(q,false).contains(label));
            assertTrue(PoseDisplay.replay(java.util.Arrays.toString(q)).contains(label));
        }
    }
    @Test public void compositeAndEquivalentSigns() {
        double[] a=PoseDisplay.degrees(new float[]{.8f,.36f,-.48f,0});
        assertEquals(a[0],Math.hypot(a[1],a[2]),1e-6);
        assertArrayEquals(a,PoseDisplay.degrees(new float[]{-.8f,-.36f,.48f,0}),1e-6);
        assertEquals(180,PoseDisplay.degrees(new float[]{0,0,-1,0})[2],0);
        assertFalse(PoseDisplay.format(new float[]{-1,0,0,0},false).contains("-0"));
        assertEquals("回放姿态无效",PoseDisplay.replay("[NaN,0,0,0]"));
    }
}
