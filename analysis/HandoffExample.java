package lab.motion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;

/** Offline synthetic fixture for the real phone exporter. No device or server. */
public final class HandoffExample {
    public static void main(String[] args) throws Exception {
        var events = new ArrayList<P0SessionExporter.Event>();
        float[] zero = {1,0,0,0};
        var filter = new OneEuroQuaternionFilter();
        var snap = new AxisSnapController();
        long start = 1_000_000_000L;
        filter.reset(start);
        events.add(new P0SessionExporter.Event(0,start,"calibrate",false,3,zero,zero,zero,
                snap.reset(start,zero,true),false,false));
        for (int i=1;i<=200;i++) {
            long ns = i*20_000_000L;
            double progress = Math.min(1,Math.max(0,Math.min(i-10,170-i)/50.0));
            double half = Math.toRadians(7.5*progress);
            float[] raw = {(float)Math.cos(half),(float)Math.sin(half),0,0};
            float[] filtered = filter.update(start+ns,raw);
            var output = snap.update(start+ns,filtered);
            boolean held = (i>=5 && i<=80) || (i>=110 && i<=185);
            events.add(new P0SessionExporter.Event(ns,start+ns,"sample",true,3,
                    raw,raw,filtered,output,held,false));
            if (i==95 || i==195 || i==200)
                events.add(new P0SessionExporter.Event(ns,start+ns,
                        i==95?"confirm":i==195?"home":"stop",i==95,3,
                        raw,raw,filtered,output,false,false));
        }
        var meta = new P0SessionExporter.Meta();
        meta.stopReason=args.length>1 ? args[1] : "manual";
        P0SessionExporter.validate(events);
        meta.model="SYNTHETIC-OFFLINE";
        meta.sensorType=15;
        Files.write(Path.of(args[0]),P0SessionExporter.buildZip("synthetic-phone-x15",0,meta,events),
                StandardOpenOption.CREATE_NEW);
    }
}
