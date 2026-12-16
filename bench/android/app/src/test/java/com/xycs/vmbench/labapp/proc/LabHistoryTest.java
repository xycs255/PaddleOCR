package com.xycs.vmbench.labapp.proc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class LabHistoryTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static LabHistory.Row row(int i) {
        return new LabHistory.Row(1_800_000_000L + i, "s-000001", "device.facts", "done", "ok", i, "line " + i);
    }

    @Test
    public void appendAndRecentOldToNew() throws Exception {
        LabHistory h = new LabHistory(tmp.newFolder());
        for (int i = 0; i < 5; i++) h.append(row(i));
        List<LabHistory.Row> r = h.recent(3);
        assertEquals(3, r.size());
        assertEquals(2, r.get(0).ms);
        assertEquals(4, r.get(2).ms);
        assertEquals("line 4", r.get(2).first);
        assertEquals(5, h.recent(100).size());
    }

    @Test
    public void rollsAt200Lines() throws Exception {
        File dir = tmp.newFolder();
        LabHistory h = new LabHistory(dir);
        for (int i = 0; i < 230; i++) h.append(row(i));
        List<LabHistory.Row> r = h.recent(1000);
        assertEquals(200, r.size());
        assertEquals(30, r.get(0).ms);
        assertEquals(229, r.get(199).ms);
        // 新实例读到同样的内容
        assertEquals(200, new LabHistory(dir).recent(1000).size());
    }

    @Test
    public void rollsByBytes() throws Exception {
        LabHistory h = new LabHistory(tmp.newFolder(), 10_000, 4_000);
        for (int i = 0; i < 100; i++) h.append(row(i));
        List<LabHistory.Row> r = h.recent(1000);
        assertTrue(r.size() < 100);
        assertEquals(99, r.get(r.size() - 1).ms);
    }

    @Test
    public void badLinesAreSkippedAndLongLinesDropped() throws Exception {
        File dir = tmp.newFolder();
        LabHistory h = new LabHistory(dir);
        h.append(row(1));
        File f = new File(dir, "history.jsonl");
        FileOutputStream o = new FileOutputStream(f, true);
        o.write("not json\n{\"t\":1}\n\n".getBytes(StandardCharsets.US_ASCII));
        byte[] big = new byte[3000];
        java.util.Arrays.fill(big, (byte) 'x');
        o.write(big);
        o.write('\n');
        o.write(new byte[] {(byte) 0xe4, (byte) 0xb8, (byte) 0xad, '\n'});
        o.close();
        h.append(row(2));
        List<LabHistory.Row> r = h.recent(10);
        assertEquals(2, r.size());
        assertEquals(1, r.get(0).ms);
        assertEquals(2, r.get(1).ms);
    }

    @Test
    public void rowsAreAsciiOnlyAndBounded() throws Exception {
        File dir = tmp.newFolder();
        LabHistory h = new LabHistory(dir);
        String zh = "中文错误 " + "y".repeat(300) + "\"q\\";
        h.append(new LabHistory.Row(5, "s-000001", "digest.collect", "done", "ok", 7, zh));
        LabHistory.Row r = h.recent(1).get(0);
        assertTrue(r.first.length() <= LabHistory.FIRST_MAX);
        for (char c : r.first.toCharArray()) assertTrue(c >= 0x20 && c <= 0x7e);
        assertTrue(r.first.startsWith("????"));
        String s = new String(Files.readAllBytes(new File(dir, "history.jsonl").toPath()), StandardCharsets.ISO_8859_1);
        for (char c : s.toCharArray()) assertTrue(c == '\n' || (c >= 0x20 && c <= 0x7e));
    }

    @Test
    public void quotesAndBackslashesRoundTrip() throws Exception {
        LabHistory h = new LabHistory(tmp.newFolder());
        h.append(new LabHistory.Row(5, "s-000001", "log.tail", "done", "ok", 7, "say \"hi\" \\ there"));
        assertEquals("say \"hi\" \\ there", h.recent(1).get(0).first);
    }

    @Test
    public void clearRemovesEverything() throws Exception {
        File dir = tmp.newFolder();
        LabHistory h = new LabHistory(dir);
        h.append(row(1));
        h.clear();
        assertEquals(0, h.recent(10).size());
        assertFalse(new File(dir, "history.jsonl").exists());
        h.append(row(2));
        assertEquals(1, h.recent(10).size());
    }

    @Test
    public void concurrentAppendsAreAllKept() throws Exception {
        final LabHistory h = new LabHistory(tmp.newFolder());
        List<Thread> ts = new ArrayList<Thread>();
        for (int t = 0; t < 4; t++) {
            final int base = t * 40;
            Thread th = new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        for (int i = 0; i < 40; i++) h.append(row(base + i));
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
            });
            th.start();
            ts.add(th);
        }
        for (Thread t : ts) t.join();
        List<LabHistory.Row> r = h.recent(1000);
        assertEquals(160, r.size());
        boolean[] seen = new boolean[160];
        for (LabHistory.Row x : r) seen[x.ms] = true;
        for (boolean b : seen) assertTrue(b);
    }

    @Test
    public void formatLinesIsAscii() throws Exception {
        LabHistory h = new LabHistory(tmp.newFolder());
        h.append(row(3));
        String t = LabHistory.formatLines(h.recent(5));
        assertEquals("1800000003|device.facts|done|ok|3ms\n", t);
    }
}
