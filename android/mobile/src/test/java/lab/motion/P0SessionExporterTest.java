package lab.motion;

import static org.junit.Assert.assertEquals;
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
        return files;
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
}
