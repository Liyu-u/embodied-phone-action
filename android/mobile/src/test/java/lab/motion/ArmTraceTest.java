package lab.motion;

import static org.junit.Assert.*;
import java.io.IOException;
import java.util.List;
import org.junit.Test;

public class ArmTraceTest {
    static float[] q(double degrees) {
        double h=Math.toRadians(degrees)/2;
        return new float[]{(float)Math.cos(h),(float)Math.sin(h),0,0};
    }
    static ArmTrace record() {
        ArmTrace trace=new ArmTrace("demo",0);
        String[] names={"calibrate","start","pose","stop","confirm","start","pose","stop","home"};
        int[] angles={0,0,10,15,15,15,8,0,0};
        for(int i=0;i<names.length;i++)
            trace.add(false,names[i],i*100000000L,i*100000000L,q(angles[i]),i,null);
        return trace;
    }
    static class Wrist implements ArmPlayer.Link {
        int stops, poses;
        float[] base,actual=q(7);
        Runnable action=()->{};
        public float[] actual(){return actual;}
        public String start(long ns){base=actual;return "session";}
        public void pose(String id,int seq,long ns,float[] relative) {
            float[] next=Main.relativeQuaternion(new float[]{base[0],-base[1],0,0},relative);
            assertTrue(ArmPlayer.distance(next,actual)<3.6);
            assertTrue(ArmPlayer.distance(base,next)<45);
            actual=next;
            poses++;
            action.run();
        }
        public void stop(String id){stops++;}
    }
    long now;
    ArmPlayer player=new ArmPlayer(()->now+=100000000L);
    @Test public void distinctEndpointsAfterSave() throws Exception {
        ArmTrace saved=new ArmTrace(record().json());
        Wrist wrist=new Wrist();
        player.play(saved.path(true),wrist);
        assertEquals(0,ArmPlayer.distance(q(15),wrist.actual),0.01);
        player.play(saved.path(false),wrist);
        assertEquals(0,ArmPlayer.distance(q(0),wrist.actual),0.01);
        assertEquals(2,wrist.stops);
    }
    @Test public void missingLatestMarkerFailsClosed() throws Exception {
        ArmTrace trace=record();
        trace.add(false,"confirm",0,0,null,0,null);
        assertThrows(IOException.class,()->trace.path(true));
        assertThrows(IOException.class,()->trace.path(false));
    }
    @Test public void cancelReleasesControl() throws Exception {
        Wrist wrist=new Wrist();
        wrist.action=player::cancel;
        assertThrows(IOException.class,()->player.play(record().path(false),wrist));
        assertEquals(1,wrist.stops);
        assertEquals(1,wrist.poses);
    }
    @Test public void timeoutDoesNotSendLatePose() throws Exception {
        Wrist wrist=new Wrist();
        ArmPlayer slow=new ArmPlayer(()->now+=205000000L);
        assertThrows(IOException.class,()->slow.play(record().path(false),wrist));
        assertEquals(0,wrist.poses);
        assertEquals(1,wrist.stops);
    }
    @Test public void denseSamplesPreserveMarkerAndDuration() throws Exception {
        Wrist wrist=new Wrist();
        wrist.actual=q(0);
        java.util.ArrayList<ArmPlayer.Point> path=new java.util.ArrayList<>();
        path.add(new ArmPlayer.Point(0,q(0)));
        for (int i=1;i<=50;i++) path.add(new ArmPlayer.Point(20000000L,q(i/5.0),true));
        path.add(new ArmPlayer.Point(0,q(10)));
        player.play(path,wrist);
        assertTrue(wrist.poses<=13);
        assertEquals(0,ArmPlayer.distance(wrist.actual,q(10)),0.01);
    }
    @Test public void crossesClutchBoundary() throws Exception {
        Wrist wrist=new Wrist();
        wrist.actual=q(-40);
        player.play(List.of(new ArmPlayer.Point(0,q(40))),wrist);
        assertEquals(2,wrist.stops);
        assertEquals(0,ArmPlayer.distance(wrist.actual,q(40)),0.01);
    }
}
