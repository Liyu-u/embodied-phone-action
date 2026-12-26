package lab.motion;

import java.util.List;

/** Run only via the virtual wrist harness, outside the Android unit test suite. */
public final class ArmLoopback {
    public static void main(String[] args) throws Exception {
        ArmTrace source = new ArmTrace(ArmTraceTest.record().json());
        for (boolean target : new boolean[]{true,false}) {
            ArmTrace recorded = new ArmTrace("roundtrip",System.nanoTime());
            PreviewHttp probe = new PreviewHttp();
            String session = probe.start(System.nanoTime());
            probe.stop(session);
            recorded.add(false,"calibrate",System.nanoTime(),System.nanoTime(),
                    probe.actual(),probe.steps,null);
            PreviewHttp wire = new PreviewHttp((event,ns,actual,steps,cmd) ->
                    recorded.add(false,event,ns,System.nanoTime(),actual,steps,cmd));
            new ArmPlayer(System::nanoTime).play(source.path(target),wire);
            List<ArmPlayer.Point> result = new ArmTrace(recorded.json()).path(false);
            float[] end = result.get(result.size()-1).q;
            double degrees = ArmPlayer.distance(end,ArmTraceTest.q(0));
            System.out.println((target?"confirmed":"full")+" samples="+result.size()+" end="+degrees);
            if (Math.abs(degrees-(target?15:0))>0.5) throw new AssertionError("endpoint");
        }
    }
}
