package lab.motion;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipFile;
import org.json.JSONObject;
import org.json.JSONArray;

/** Evaluate disjoint static windows, without involving Android or simulation. */
public final class CalibrationBench {
    public static void main(String[] paths) throws Exception {
        for (String path:paths)
            for (double dps:new double[]{0,.25,-.6,.6,-1,1}) evaluate(path,dps);
    }

    private static void evaluate(String path,double dps) throws Exception {
            var w=new StableCalibration();
            int total=0,pass=0,spread=0,drifting=0;
            long next=400_000_000L;
            double rms=0,peak=0;
            try(var z=new ZipFile(path);
                var reader=new BufferedReader(new InputStreamReader(z.getInputStream(
                        z.getEntry("frames.jsonl")),StandardCharsets.UTF_8))) {
                for(String line;(line=reader.readLine())!=null;) {
                    JSONObject r=new JSONObject(line);
                    if(!"sample".equals(r.getString("event"))) continue;
                    long ns=r.getLong("t_ns");
                    JSONArray raw=r.getJSONArray("q_raw_wxyz");
                    float[] q=new float[4];
                    for(int i=0;i<4;i++) q[i]=(float)raw.getDouble(i);
                    // Left-multiply a known X drift onto the recorded absolute orientation.
                    double a=Math.toRadians(dps*ns*1e-9)/2;
                    double c=Math.cos(a),s=Math.sin(a);
                    w.offer(ns,new float[]{(float)(c*q[0]-s*q[1]),(float)(c*q[1]+s*q[0]),
                            (float)(c*q[2]-s*q[3]),(float)(c*q[3]+s*q[2])});
                    if(ns>=next) {
                        var result=w.evaluate(ns);
                        total++;
                        if(result!=null) {
                            rms=Math.max(rms,result.rms);
                            peak=Math.max(peak,result.peak);
                            if(result.rms<=.15 && result.peak<=.35) spread++;
                            if(result.drifting()) drifting++;
                            if(result.stable()) pass++;
                        }
                        next=ns+400_000_000L;
                        w.clear();
                    }
                }
            }
            System.out.printf(java.util.Locale.US,"%s,%.2f,%d,%d,%d,%d,%.6f,%.6f%n",
                    new java.io.File(path).getName(),dps,total,spread,drifting,pass,rms,peak);
    }
}
