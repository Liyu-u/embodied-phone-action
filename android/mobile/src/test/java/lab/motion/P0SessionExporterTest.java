package lab.motion;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.junit.Test;

public class P0SessionExporterTest {
    private static Map<String, String> unzip(byte[] archive) throws IOException {
        Map<String, String> files = new HashMap<>();
        try (ZipInputStream zip =
                new ZipInputStream(new ByteArrayInputStream(archive), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                files.put(entry.getName(), new String(zip.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        try {
            org.json.JSONArray listed = new org.json.JSONObject(files.get("result.json")).getJSONArray("files");
            assertEquals(files.size(), listed.length());
            for (int i=0;i<listed.length();i++) assertTrue(files.containsKey(listed.getString(i)));
        } catch (org.json.JSONException invalid) { throw new AssertionError(invalid); }
        return files;
    }

    @Test
    public void pendingResponsesAndConfirmationAreTraceable() throws Exception {
        Experiment e=new Experiment("s");
        e.beginRequest();
        assertEquals(1,e.attach(new org.json.JSONObject()).getInt("pending_requests"));
        var ack=new org.json.JSONObject("{\"boot\":\"run1\",\"actual\":[1,0,0,0],\"session\":\"secret\"}");
        e.exchange("confirm","start",0,10,11,ack,null,"g-10",9);
        var evidence=e.attach(new org.json.JSONObject());
        assertEquals(0,evidence.getInt("pending_requests"));
        var row=new org.json.JSONObject(evidence.getString("feedback_lines"));
        assertEquals(9,row.getLong("marker_ns"));
        assertEquals("run1",row.getString("boot"));
        assertEquals("g-10",row.getString("gesture_id"));
        assertFalse(evidence.toString().contains("secret"));
    }

    @Test public void experimentZip() throws Exception {
        ArmTrace t=ArmTraceTest.record();
        t.experiment.exchange("teach","pose",1,1000,2000,new org.json.JSONObject(
                "{\"actual\":[1,0,0,0],\"seq\":1,\"session\":\"secret\",\"error_deg\":0}"),null);
        t.experiment.frame(3000,null,0,0,true);
        t.experiment.exchange("teach","stop",0,4000,5000,null,"TIMEOUT");
        String evidence=new ArmTrace(t.json()).json();
        float[] q={1,0,0,0};
        List<P0SessionExporter.Event> events=List.of(
                new P0SessionExporter.Event(0,100,"calibrate",false,3,q,q),
                new P0SessionExporter.Event(10,110,"sample",true,3,q,q));
        Map<String,String> files=unzip(P0SessionExporter.buildZip("demo",123,
                new P0SessionExporter.Meta(),events,evidence));
        assertEquals(6,files.size());
        assertTrue(files.get("feedback.jsonl").contains("error_deg"));
        assertTrue(files.get("network.jsonl").contains("TIMEOUT"));
        assertTrue(files.get("network.jsonl").contains("stale"));
        assertFalse(files.toString().contains("secret"));
    }

    @Test
    public void simulationEvidenceIsOptional() throws IOException {
        float[] q={1,0,0,0};
        List<P0SessionExporter.Event> events=List.of(
                new P0SessionExporter.Event(0,100,"calibrate",false,3,q,q),
                new P0SessionExporter.Event(10,110,"sample",true,3,q,q));
        String evidence=ArmTraceTest.record().json();
        Map<String,String> files=unzip(P0SessionExporter.buildZip("demo",123,
                new P0SessionExporter.Meta(),events,evidence));
        assertEquals(4,files.size());
        assertEquals(evidence,files.get("simulation.json"));
    }

    @Test
    public void exportsCompleteSession() throws IOException {
        P0SessionExporter.Meta meta = new P0SessionExporter.Meta();
        meta.manufacturer = "Xiaomi";
        meta.model = "test-device";
        meta.androidRelease = "15";
        meta.sdkInt = 35;
        meta.sensorType = 15;
        meta.sensorName = "game rotation vector";
        meta.sensorDelayUs = 20_000;

        float[] identity = {1, 0, 0, 0};
        float[] rotated = {0.99144486f, 0.13052619f, 0, 0};
        List<P0SessionExporter.Event> events =
                List.of(
                        new P0SessionExporter.Event(
                                0, 1000, "calibrate", false, 3, identity, identity),
                        new P0SessionExporter.Event(
                                250_000_000L, 251_000_000L, "sample", true, 3, rotated, rotated),
                        new P0SessionExporter.Event(
                                500_000_000L, 501_000_000L, "confirm", true, 3, rotated, rotated),
                        new P0SessionExporter.Event(
                                750_000_000L, 751_000_000L, "home", false, 3, identity, identity),
                        new P0SessionExporter.Event(
                                1_000_000_000L, 1_001_000_000L, "stop", false, 3, identity, identity));

        byte[] archive =
                P0SessionExporter.buildZip("ka-test", 1_700_000_000_000L, meta, events);
        Map<String, String> files = unzip(archive);

        assertEquals(3, files.size());
        assertTrue(files.get("meta.json").contains("\"quaternion_order\": \"wxyz\""));
        assertTrue(files.get("meta.json").contains("\"model\": \"test-device\""));
        assertTrue(files.get("meta.json").contains("\"max_recording_ms\": 60000"));
        assertEquals(5, files.get("frames.jsonl").lines().count());
        assertTrue(files.get("frames.jsonl").contains("\"event\":\"confirm\""));
        assertTrue(files.get("result.json").contains("\"sample_count\": 1"));
        assertTrue(files.get("result.json").contains("\"confirm_present\": true"));
        assertTrue(files.get("result.json").contains("\"home_marked\": true"));
        assertTrue(files.get("result.json").contains("\"median\": 0"));
        assertFalse(files.get("meta.json").contains("pose_filter"));
        assertFalse(files.get("frames.jsonl").contains("q_filtered_wxyz"));
        assertFalse(files.get("result.json").contains("confirm_filtered_q_wxyz"));
    }

    @Test
    public void preservesBothTargetsAfterHome() throws IOException {
        float[] identity = {1, 0, 0, 0};
        float[] measured = {0.8f, 0.6f, 0, 0};
        float[] smoothed = {1, 0, 0, 0};
        P0SessionExporter.Event confirm = new P0SessionExporter.Event(
                20, 120, "confirm", true, 3, measured, measured, smoothed);
        smoothed[0] = 0;
        P0SessionExporter.Event home = new P0SessionExporter.Event(
                40, 140, "home", false, 3, identity, identity, measured);
        Map<String, String> files = unzip(P0SessionExporter.buildZip(
                "filtered", 0, new P0SessionExporter.Meta(), List.of(confirm, home)));
        assertTrue(files.get("meta.json").contains("\"algorithm\": \"one_euro_slerp_v1\""));
        assertTrue(files.get("frames.jsonl").contains("\"q_filtered_wxyz\":[1.00000000,0,0,0]"));
        assertTrue(files.get("result.json").contains("\"confirm_q_wxyz\": [0.80000001,0.60000002,0,0]"));
        assertTrue(files.get("result.json").contains("\"confirm_filtered_q_wxyz\": [1.00000000,0,0,0]"));
    }

    @Test
    public void oldRowsDoNotAcquireSyntheticSnapData() throws IOException {
        String old = "10;110;sample;1;3;1,0,0,0;1,0,0,0";
        for (String line : List.of(old, old + ";1,0,0,0")) {
            P0SessionExporter.Event event = P0SessionExporter.Event.fromLocalRow(line);
            Map<String, String> files = unzip(P0SessionExporter.buildZip(
                    "old", 0, new P0SessionExporter.Meta(), List.of(event)));
            assertFalse(files.get("meta.json").contains("axis_snap"));
            assertFalse(files.get("frames.jsonl").contains("q_output_wxyz"));
            assertFalse(files.get("result.json").contains("confirm_snap_state"));
        }
    }

    @Test
    public void restoresAndExportsSnapTargetIndependentlyOfHome() throws IOException {
        float[] identity = {1, 0, 0, 0};
        float[] original = {0.99f, 0.12f, 0.01f, 0};
        float[] filtered = {0.99f, 0.12f, 0.005f, 0};
        float[] projected = {0.99f, 0.12f, 0, 0};
        P0SessionExporter.Event confirm = new P0SessionExporter.Event(20, 120, "confirm", true, 3,
                original, original, filtered, new AxisSnapController.Output(projected, "X", 1));
        StringBuilder local = new StringBuilder();
        confirm.appendLocalRow(local);
        P0SessionExporter.Event restored = P0SessionExporter.Event.fromLocalRow(local.toString().trim());
        assertArrayEquals(original, restored.qWxyz, 0f);
        assertArrayEquals(filtered, restored.qFilteredWxyz, 0f);
        assertArrayEquals(projected, restored.output.pose, 0f);
        P0SessionExporter.Event home = new P0SessionExporter.Event(40, 140, "home", false, 3,
                identity, identity, identity, new AxisSnapController.Output(identity, "free", 0));
        Map<String, String> files = unzip(P0SessionExporter.buildZip(
                "axis", 0, new P0SessionExporter.Meta(), List.of(restored, home)));
        assertTrue(files.get("meta.json").contains("axis_twist_v3"));
        P0SessionExporter.Meta legacy = new P0SessionExporter.Meta();
        legacy.snapVersion = 2;
        String prior = unzip(P0SessionExporter.buildZip("old",0,legacy,List.of(restored, home))).get("meta.json");
        assertTrue(prior.contains("axis_twist_v2"));
        assertFalse(prior.contains("fine_side_deg"));
        legacy.snapVersion = 1;
        String old = unzip(P0SessionExporter.buildZip("old",0,legacy,List.of(restored, home))).get("meta.json");
        assertTrue(old.contains("axis_twist_v1"));
        assertFalse(old.contains("trend_ns"));
        assertTrue(files.get("frames.jsonl").contains("\"snap_state\":\"free\""));
        assertTrue(files.get("result.json").contains("\"confirm_snap_state\": \"X\""));
        assertTrue(files.get("result.json").contains("\"confirm_output_q_wxyz\": [0.99000001,0.12000000,0,0]"));
    }

    @Test public void explicitPressSurvivesRestartAndOldRowsStayUnknown() throws Exception {
        float[] q={1,0,0,0};
        AxisSnapController.Output pose=new AxisSnapController.Output(q,"free",0);
        for (int state=0;state<3;state++) {
            P0SessionExporter.Event e=new P0SessionExporter.Event(1,2,"sample",true,3,
                    q,q,q,pose,state!=0,state==2);
            StringBuilder row=new StringBuilder();
            e.appendLocalRow(row);
            P0SessionExporter.Event saved=P0SessionExporter.Event.fromLocalRow(row.toString().trim());
            String json=unzip(P0SessionExporter.buildZip("a",0,new P0SessionExporter.Meta(),
                    List.of(saved))).get("frames.jsonl");
            org.json.JSONObject frame=new org.json.JSONObject(json);
            assertTrue(frame.getBoolean("enabled"));
            assertTrue(frame.getBoolean("recording"));
            assertEquals(state!=0,frame.getBoolean("preview_held"));
            assertEquals(state==2,frame.getBoolean("control_enabled"));
            assertTrue(P0SessionExporter.Event.fromLocalRow(row.toString().trim()
                    .replaceFirst(";[01];[01]$","")).tracking==null);
        }
    }

    @Test
    public void emptySessionStillHasValidEntries() throws IOException {
        Map<String, String> files =
                unzip(
                        P0SessionExporter.buildZip(
                                "ka-empty",
                                1_700_000_000_000L,
                                new P0SessionExporter.Meta(),
                                List.of()));
        assertEquals(3, files.size());
        assertEquals(0, files.get("frames.jsonl").length());
        assertTrue(files.get("result.json").contains("\"sample_count\": 0"));
    }
    @Test public void restoredDraftIsDiagnosticOnly() throws Exception {
        float[] q={1,0,0,0};
        var rows=new java.util.ArrayList<P0SessionExporter.Event>();
        rows.add(new P0SessionExporter.Event(0,100,"calibrate",false,3,q,q));
        assertFalse(P0SessionExporter.recover(rows));
        rows.add(new P0SessionExporter.Event(20,120,"sample",true,3,q,q));
        assertTrue(P0SessionExporter.recover(rows));
        assertFalse(P0SessionExporter.recover(rows));
        P0SessionExporter.validate(rows);
        var meta=new P0SessionExporter.Meta();
        meta.stopReason="recovered";
        var result=new org.json.JSONObject(unzip(P0SessionExporter.buildZip("s",123,meta,rows)).get("result.json"));
        assertFalse(result.getBoolean("capture_complete"));
        assertTrue(result.getBoolean("recovered"));
        assertTrue(result.getBoolean("interrupted"));
        assertEquals(20,result.getLong("last_valid_sample_ns"));
        for (String reason:List.of("manual","duration_limit","export")) {
            meta.stopReason=reason;
            result=new org.json.JSONObject(unzip(P0SessionExporter.buildZip("s",123,meta,rows)).get("result.json"));
            assertTrue(result.getBoolean("capture_complete"));
            assertFalse(result.getBoolean("interrupted"));
        }
    }

    @Test public void exportRejectsInvalidBoundaries() {
        float[] q={1,0,0,0};
        var first=new P0SessionExporter.Event(0,100,"calibrate",false,3,q,q);
        for (long gap:new long[]{0,199999999,200000000}) {
            var sample=new P0SessionExporter.Event(gap,100+gap,"sample",true,3,q,q);
            var rows=List.of(first,sample,P0SessionExporter.stopAfter(sample));
            if (gap==199999999) P0SessionExporter.validate(rows);
            else org.junit.Assert.assertThrows(IllegalArgumentException.class,
                    ()->P0SessionExporter.validate(rows));
        }
    }
}
