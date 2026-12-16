package com.xycs.vmbench.labapp.proc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class ActiveMarkerTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void writeReadClear() throws Exception {
        File dir = tmp.newFolder();
        ActiveMarker m = new ActiveMarker(dir);
        assertNull(m.read());
        m.write("s-abcdef", 1_800_000_123L, 777);
        ActiveMarker.Marker r = new ActiveMarker(dir).read();
        assertNotNull(r);
        assertEquals("s-ab", r.session4);
        assertEquals(1_800_000_123L, r.wallSec);
        assertEquals(777, r.pid);
        String raw = new String(Files.readAllBytes(new File(dir, "active.json").toPath()), StandardCharsets.US_ASCII);
        assertFalse("标记里只有会话前 4 位", raw.contains("abcdef"));
        m.clear();
        assertNull(m.read());
        assertFalse(new File(dir, "active.json").exists());
    }

    @Test
    public void corruptMarkerIsDropped() throws Exception {
        File dir = tmp.newFolder();
        ActiveMarker m = new ActiveMarker(dir);
        File f = new File(dir, "active.json");
        for (String bad : new String[] {"", "x", "{\"s\":1,\"t\":2,\"p\":3}", "{\"s\":\"a\"}", "[1]"}) {
            Files.write(f.toPath(), bad.getBytes(StandardCharsets.US_ASCII));
            assertNull(bad, m.read());
            assertFalse(f.exists());
        }
    }
}
