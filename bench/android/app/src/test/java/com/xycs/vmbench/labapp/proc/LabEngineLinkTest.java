package com.xycs.vmbench.labapp.proc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.xycs.vmbench.lab.ActionRegistry;
import com.xycs.vmbench.lab.ActionSpec;
import com.xycs.vmbench.lab.EngineDiedException;
import com.xycs.vmbench.lab.EngineLink;
import com.xycs.vmbench.lab.Hmac;
import com.xycs.vmbench.lab.Params;
import com.xycs.vmbench.lab.Redactor;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class LabEngineLinkTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    static final class Down implements EngineLink {
        final AtomicInteger runs = new AtomicInteger();
        volatile Result next = Result.done(new LinkedHashMap<String, Object>(), "line1\nline2");
        volatile boolean die;
        volatile String sawCurrent;
        LabEngineLink link;
        String fg = "x";

        @Override public Result run(Request req, Cancel cancel) throws EngineDiedException {
            runs.incrementAndGet();
            sawCurrent = link == null ? null : link.currentAction();
            if (die) throw new EngineDiedException("binder_died");
            return next;
        }
        @Override public void cancel(String id) {}
        @Override public boolean foreground() { return true; }
        @Override public String mutexBusy(String g) { return "busy:" + g; }
        @Override public Device device() { return new Device(1, 2, 3, "down"); }
    }

    final SafetyMonitorTest.Src dev = new SafetyMonitorTest.Src();
    final TestSupport.FakeClock clock = new TestSupport.FakeClock();
    Down down;
    LabHistory history;
    File histDir;
    Redactor red;
    final AtomicInteger rootRuns = new AtomicInteger();
    volatile EngineLink.Result rootResult = EngineLink.Result.done(new LinkedHashMap<String, Object>(), "root text");

    @Before
    public void setUp() throws Exception {
        down = new Down();
        histDir = tmp.newFolder();
        history = new LabHistory(histDir);
        red = new Redactor().addSecret(TestSupport.CANARY_TOKEN);
    }

    private LabEngineLink make(boolean textReturn, LabEngineLink.RootRunner root) {
        LabEngineLink l = new LabEngineLink(down, root, history, red, dev, null, clock, textReturn);
        down.link = l;
        l.setSession("s-000001");
        return l;
    }

    private LabEngineLink make(boolean textReturn) {
        return make(textReturn, new LabEngineLink.RootRunner() {
            @Override public EngineLink.Result run(ActionSpec spec, Params p, EngineLink.Cancel cancel) {
                rootRuns.incrementAndGet();
                return rootResult;
            }
        });
    }

    private static EngineLink.Request req(String action, Object... kv) throws Exception {
        ActionSpec spec = ActionRegistry.get(action);
        Map<String, Object> raw = new HashMap<String, Object>();
        for (int i = 0; i < kv.length; i += 2) raw.put((String) kv[i], kv[i + 1]);
        return new EngineLink.Request("20260101T000000Z-" + String.format("%06x", Math.abs(action.hashCode()) & 0xffffff), spec, Params.validate(spec, raw));
    }

    @Test
    public void rootAndHistoryNeverReachEngine() throws Exception {
        LabEngineLink l = make(false);
        EngineLink.Result r = l.run(req("root.virt"), new EngineLink.Cancel());
        assertEquals("root text", r.digestText);
        assertEquals(1, rootRuns.get());
        r = l.run(req("history.list"), new EngineLink.Cancel());
        assertEquals("done", r.state);
        assertEquals(0, down.runs.get());
        l.run(req("device.facts"), new EngineLink.Cancel());
        assertEquals(1, down.runs.get());
    }

    @Test
    public void everyRootActionRoutesToRootRunner() throws Exception {
        LabEngineLink l = make(false);
        int n = 0;
        for (ActionSpec s : ActionRegistry.all()) {
            if (!s.name.startsWith("root.")) continue;
            l.run(req(s.name), new EngineLink.Cancel());
            n++;
        }
        assertEquals(5, n);
        assertEquals(5, rootRuns.get());
        assertEquals(0, down.runs.get());
    }

    @Test
    public void noRootRunnerMeansNoRoot() throws Exception {
        LabEngineLink l = make(false, null);
        EngineLink.Result r = l.run(req("root.selinux"), new EngineLink.Cancel());
        assertEquals("failed", r.state);
        assertEquals("blocked:no_root", r.code);
    }

    @Test
    public void heavyActionsBlockedAtModerateThermal() throws Exception {
        LabEngineLink l = make(false);
        dev.thermal = 2;
        EngineLink.Result r = l.run(req("gpu.g0c"), new EngineLink.Cancel());
        assertEquals("blocked:thermal", r.code);
        assertEquals("failed", r.state);
        assertEquals(0, down.runs.get());
        r = l.run(req("gpu.g0a"), new EngineLink.Cancel());   // T1 不受这条限制
        assertEquals("done", r.state);
        dev.thermal = 1;
        l.run(req("gpu.g0c"), new EngineLink.Cancel());
        assertEquals(2, down.runs.get());
    }

    @Test
    public void lowBatteryBlocksEverythingButHistory() throws Exception {
        LabEngineLink l = make(false);
        dev.pct = 19;
        assertEquals("blocked:low_battery", l.run(req("device.facts"), new EngineLink.Cancel()).code);
        assertEquals("blocked:low_battery", l.run(req("root.virt"), new EngineLink.Cancel()).code);
        assertEquals("done", l.run(req("history.list"), new EngineLink.Cancel()).state);
        assertEquals(0, down.runs.get());
        assertEquals(0, rootRuns.get());
        dev.charging = true;
        assertEquals("done", l.run(req("device.facts"), new EngineLink.Cancel()).state);
        assertTrue("code 长度要满足核心的 [a-z0-9_.:-]{1,32}", LabEngineLink.B_LOW_BATTERY.matches("[a-z0-9_.:-]{1,32}"));
    }

    @Test
    public void textGateDropsGatedText() throws Exception {
        LabEngineLink l = make(false);
        for (String a : new String[] {"digest.collect", "log.tail", "vm.netdiag", "vm.scene", "vm.check"}) {
            EngineLink.Result r = l.run(req(a), new EngineLink.Cancel());
            assertNull(a, r.digestText);
            assertEquals(a, Integer.valueOf(1), r.metrics.get("text_off"));
            assertEquals("done", r.state);
        }
        EngineLink.Result r = l.run(req("device.facts"), new EngineLink.Cancel());
        assertEquals("line1\nline2", r.digestText);
        assertFalse(r.metrics.containsKey("text_off"));
        r = l.run(req("vm.boot", "digest", false), new EngineLink.Cancel());
        assertNotNull(r.digestText);
        r = l.run(req("vm.boot", "digest", true), new EngineLink.Cancel());
        assertNull(r.digestText);
        assertEquals(Integer.valueOf(1), r.metrics.get("text_off"));
    }

    @Test
    public void textGateOffWhenTextReturnEnabled() throws Exception {
        LabEngineLink l = make(true);
        EngineLink.Result r = l.run(req("digest.collect"), new EngineLink.Cancel());
        assertEquals("line1\nline2", r.digestText);
        assertFalse(r.metrics.containsKey("text_off"));
    }

    @Test
    public void textGateKeepsOtherMetricsAndDoesNotMutateDownResult() throws Exception {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("chars", Integer.valueOf(9));
        down.next = EngineLink.Result.done(m, "secret text");
        LabEngineLink l = make(false);
        EngineLink.Result r = l.run(req("digest.collect"), new EngineLink.Cancel());
        assertEquals(Integer.valueOf(9), r.metrics.get("chars"));
        assertEquals(Integer.valueOf(1), r.metrics.get("text_off"));
        assertFalse("原结果不能被改", m.containsKey("text_off"));
    }

    @Test
    public void failedResultsPassThroughTextGate() throws Exception {
        down.next = EngineLink.Result.failed("blocked:no_vm", "none");
        LabEngineLink l = make(false);
        EngineLink.Result r = l.run(req("digest.collect"), new EngineLink.Cancel());
        assertSame(down.next, r);
    }

    @Test
    public void historyRecordsRedactedFirstLineButNoParams() throws Exception {
        down.next = EngineLink.Result.done(new LinkedHashMap<String, Object>(),
                "\n  token " + TestSupport.CANARY_TOKEN + " ip 192.168.1.77 mac 11:22:33:44:55:66 中文\nsecond line");
        LabEngineLink l = make(true);
        clock.advance(0);
        l.run(req("vm.boot", "vm", "abcd1234", "waitSec", 45), new EngineLink.Cancel());
        List<LabHistory.Row> rows = history.recent(5);
        assertEquals(1, rows.size());
        LabHistory.Row r = rows.get(0);
        assertEquals("vm.boot", r.action);
        assertEquals("done", r.state);
        assertEquals("ok", r.code);
        assertEquals("s-000001", r.session);
        assertFalse(r.first, r.first.toLowerCase().contains("canary"));
        assertFalse(r.first, r.first.contains("192.168.1.77"));
        assertFalse(r.first, r.first.contains("11:22:33:44:55:66"));
        assertFalse(r.first.contains("second"));
        assertTrue(r.first, r.first.length() <= 120);
        String file = new String(Files.readAllBytes(new File(histDir, "history.jsonl").toPath()), StandardCharsets.ISO_8859_1);
        assertFalse(file.contains("abcd1234"));
        assertFalse(file.toLowerCase().contains("canary"));
    }

    @Test
    public void historyUsesDetailWhenNoText() throws Exception {
        down.next = EngineLink.Result.failed("blocked:no_vm", "no vm here");
        LabEngineLink l = make(true);
        l.run(req("vm.stop"), new EngineLink.Cancel());
        LabHistory.Row r = history.recent(1).get(0);
        assertEquals("failed", r.state);
        assertEquals("blocked:no_vm", r.code);
        assertEquals("no vm here", r.first);
    }

    @Test
    public void engineDiedIsRecordedAndRethrown() throws Exception {
        down.die = true;
        LabEngineLink l = make(true);
        try {
            l.run(req("vm.stop"), new EngineLink.Cancel());
            fail();
        } catch (EngineDiedException e) {
            assertEquals("binder_died", e.getMessage());
        }
        LabHistory.Row r = history.recent(1).get(0);
        assertEquals("engine_died", r.state);
        assertEquals("", l.currentAction());
    }

    @Test
    public void currentActionVisibleWhileRunning() throws Exception {
        LabEngineLink l = make(true);
        assertEquals("", l.currentAction());
        l.run(req("vm.stop"), new EngineLink.Cancel());
        assertEquals("vm.stop", down.sawCurrent);
        assertEquals("", l.currentAction());
    }

    @Test
    public void historyListShowsPastRowsAndRespectsN() throws Exception {
        LabEngineLink l = make(true);
        for (int i = 0; i < 4; i++) l.run(req("vm.stop"), new EngineLink.Cancel());
        EngineLink.Result r = l.run(req("history.list", "n", 3), new EngineLink.Cancel());
        assertEquals(Integer.valueOf(3), r.metrics.get("rows"));
        assertEquals(3, r.digestText.trim().split("\n").length);
        assertTrue(r.digestText.contains("|vm.stop|done|ok|"));
        for (char c : r.digestText.toCharArray()) assertTrue(c == '\n' || (c >= 0x20 && c <= 0x7e));
    }

    @Test
    public void historyListIsNotTextGated() throws Exception {
        LabEngineLink l = make(false);
        l.run(req("vm.stop"), new EngineLink.Cancel());
        EngineLink.Result r = l.run(req("history.list"), new EngineLink.Cancel());
        assertNotNull(r.digestText);
    }

    @Test
    public void delegatesFgMutexAndDevice() throws Exception {
        LabEngineLink l = make(false);
        assertTrue(l.foreground());
        assertEquals("busy:vm", l.mutexBusy("vm"));
        assertEquals(3, l.device().thermal);
        LabEngineLink l2 = new LabEngineLink(down, null, history, red, dev, new LabEngineLink.DeviceReader() {
            @Override public EngineLink.Device read() { return new EngineLink.Device(50, 300, 0, "on"); }
        }, clock, false);
        assertEquals(50, l2.device().batteryPct);
    }

    @Test
    public void keyNeverInHistory() throws Exception {
        byte[] k = new byte[32];
        java.util.Arrays.fill(k, (byte) 7);
        red.addKey(k);
        down.next = EngineLink.Result.done(new LinkedHashMap<String, Object>(), "key=" + Hmac.encodeKey(k));
        LabEngineLink l = make(true);
        l.run(req("vm.stop"), new EngineLink.Cancel());
        String file = new String(Files.readAllBytes(new File(histDir, "history.jsonl").toPath()), StandardCharsets.ISO_8859_1);
        assertFalse(file.contains(Hmac.encodeKey(k).substring(0, 20)));
    }
}
