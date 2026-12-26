package lab.motion;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class StopGateTest {
    @Test public void onlyOwnerMayReleaseAndOnlyProbeMayRecover() throws Exception {
        AtomicBoolean stored=new AtomicBoolean();
        StopGate gate=new StopGate(false,"",(v,k)->stored.set(v));
        Object a=new Object(), b=new Object();
        gate.begin(a,false);
        assertTrue(stored.get());
        assertThrows(IOException.class,()->gate.begin(b,false));
        assertThrows(IOException.class,()->gate.begin(b,true));
        assertTrue(gate.bind(a,"isaac"));
        gate.finish(a,false);
        assertTrue(gate.locked());
        assertThrows(IOException.class,()->gate.begin(b,false));
        gate.begin(b,true);
        assertFalse(gate.bind(b,"virtual"));
        gate.finish(b,true);
        assertTrue(gate.locked());
        gate.begin(b,true);
        assertTrue(gate.bind(b,"isaac"));
        gate.finish(a,true);
        assertTrue(gate.busy());
        assertTrue(gate.locked());
        gate.finish(b,true);
        assertFalse(gate.locked());
        assertFalse(stored.get());
        gate.begin(a,false);
        StopGate restored=new StopGate(stored.get(),"",(v,k)->stored.set(v));
        assertThrows(IOException.class,()->restored.begin(b,false));
    }

    @Test public void onlySameSessionOlderPoseCanBeIgnored() throws Exception {
        JSONObject ack=new JSONObject().put("status","error").put("reason","ORDER")
                .put("session","a").put("seq",1).put("latest_seq",2).put("latest_ns",120);
        assertTrue(PreviewHttp.superseded(ack,"a",1,100,2));
        assertFalse(PreviewHttp.superseded(ack,"b",1,100,2));
        assertFalse(PreviewHttp.superseded(ack,"a",1,100,1));
        assertFalse(PreviewHttp.superseded(ack,"a",1,120,2));
        assertFalse(PreviewHttp.superseded(ack,"a",2,100,2));
        ack.remove("latest_ns");
        assertFalse(PreviewHttp.superseded(ack,"a",1,100,2));
    }
}
