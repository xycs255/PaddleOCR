package com.xycs.vmbench.labapp.proc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.xycs.vmbench.lab.EngineLink;
import com.xycs.vmbench.lab.LabHold;
import com.xycs.vmbench.lab.LabLog;
import com.xycs.vmbench.lab.LabSession;
import com.xycs.vmbench.lab.LabSleeper;
import com.xycs.vmbench.lab.Redactor;
import com.xycs.vmbench.labapp.LabSettings;
import java.io.File;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * 真实的接线（不联网）：构造、令牌格式、会话结束与执行器关闭。真 GitHub 的行为在云端无法验证。
 */
public class RunnerLoopTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final EngineLink NOP = new EngineLink() {
        @Override public Result run(Request req, Cancel cancel) { return Result.failed("x", ""); }
        @Override public void cancel(String id) {}
        @Override public boolean foreground() { return false; }
        @Override public String mutexBusy(String g) { return null; }
        @Override public Device device() { return null; }
    };

    private RunnerLoop make(String token) throws Exception {
        TestSupport.FakeClock clock = new TestSupport.FakeClock();
        File dir = tmp.newFolder();
        return new RunnerLoop(LabSettings.defaults().withRepo("me", "lab"), token, new byte[32], new File(dir, "ledger"), clock, LabSleeper.SYSTEM,
                NOP, LabHold.NONE, LabLog.NONE, new Redactor());
    }

    @Test
    public void constructsWithoutNetworkAndStartsOff() throws Exception {
        RunnerLoop l = make(TestSupport.CANARY_TOKEN);
        assertEquals(LabSession.State.OFF, l.session().state());
        assertEquals(0, l.pendingWrites());
        assertEquals(0, l.queued());
        assertEquals("", l.lastError());
        assertFalse(l.isFinished());
        l.close();
    }

    @Test
    public void badTokenGivesFixedMessage() throws Exception {
        for (String t : new String[] {null, "", "ghp_" + "a".repeat(36), "github_pat_ bad"}) {
            try {
                make(t);
                fail("应拒绝");
            } catch (IllegalArgumentException e) {
                assertEquals("bad_token", e.getMessage());
            }
        }
    }

    @Test
    public void endNowEndsAnActiveSessionWithTheGivenReason() throws Exception {
        RunnerLoop l = make(TestSupport.CANARY_TOKEN);
        // 不经 start()（会联网）：直接用会话对象开一个，再检查 endNow 的效果
        l.session().start(15, new java.util.HashSet<String>());
        assertTrue(l.session().isActive());
        l.endNow(LabSession.EndReason.THERMAL);
        assertFalse(l.session().isActive());
        assertEquals(LabSession.EndReason.THERMAL, l.session().endReason());
        l.endNow(LabSession.EndReason.USER_OFF);   // 幂等：第一个原因算数
        assertEquals(LabSession.EndReason.THERMAL, l.session().endReason());
        l.close();
    }

    @Test
    public void settingsErrorsSurfaceAsIllegalArgument() throws Exception {
        TestSupport.FakeClock clock = new TestSupport.FakeClock();
        try {
            new RunnerLoop(LabSettings.defaults().withRepo("a b", "lab"), TestSupport.CANARY_TOKEN, new byte[32], new File(tmp.newFolder(), "l"), clock,
                    LabSleeper.SYSTEM, NOP, LabHold.NONE, LabLog.NONE, new Redactor());
            fail();
        } catch (IllegalArgumentException e) {
            assertNotNull(e.getMessage());
            assertNull(null);
        }
    }
}
