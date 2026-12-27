package com.xycs.vmbench.labapp.proc;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.xycs.vmbench.lab.EngineLink;
import com.xycs.vmbench.lab.LabHold;
import com.xycs.vmbench.lab.LabLog;
import com.xycs.vmbench.lab.LabSession;
import com.xycs.vmbench.lab.LabSleeper;
import com.xycs.vmbench.lab.Redactor;
import com.xycs.vmbench.labapp.LabSettings;
import com.xycs.vmbench.labapp.LabWire;
import com.xycs.vmbench.labapp.SessionInfo;
import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** 会话生命周期：假 Loop / 假引擎连接 / 假外壳，真 LabSession 与真 WakeableSleeper。 */
public class SessionControllerTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    // ------------------------------------------------------------ 假件

    static final class FakeEnv implements SessionController.Env {
        int sdk = 35, battery = 80, thermal = 0;
        boolean charging, notifOk = true;
        final List<String> events = Collections.synchronizedList(new ArrayList<String>());
        final List<Long> wakeTimeouts = Collections.synchronizedList(new ArrayList<Long>());
        final AtomicInteger releases = new AtomicInteger(), kills = new AtomicInteger(), finishedCount = new AtomicInteger();
        final List<SessionInfo> infos = Collections.synchronizedList(new ArrayList<SessionInfo>());
        volatile String finishedCode;
        final CountDownLatch finished = new CountDownLatch(1);
        final List<Runnable> scheduled = Collections.synchronizedList(new ArrayList<Runnable>());
        final AtomicInteger cancelledSchedules = new AtomicInteger();
        final List<Long> scheduleDelays = Collections.synchronizedList(new ArrayList<Long>());
        final int pid = 4242;

        @Override public int sdk() { return sdk; }
        @Override public int batteryPct() { return battery; }
        @Override public boolean charging() { return charging; }
        @Override public int thermalStatus() { return thermal; }
        @Override public boolean notificationsOk() { return notifOk; }
        @Override public void acquireWake(long timeoutMs) { events.add("wake"); wakeTimeouts.add(timeoutMs); }
        @Override public void releaseWake() { releases.incrementAndGet(); }
        @Override public LabHold execHold() { return LabHold.NONE; }
        @Override public void publish(SessionInfo info) { infos.add(info); }
        @Override public void finished(String endCode) {
            finishedCount.incrementAndGet();
            finishedCode = endCode;
            finished.countDown();
        }
        @Override public Runnable schedule(long delayMs, Runnable r) {
            scheduled.add(r);
            scheduleDelays.add(delayMs);
            return new Runnable() { @Override public void run() { cancelledSchedules.incrementAndGet(); } };
        }
        @Override public void hardKill() { kills.incrementAndGet(); }
        @Override public int pid() { return pid; }
    }

    static final class FakeConn implements EngineConn {
        final List<String> events;
        final List<LabWire.Hello> hellos = Collections.synchronizedList(new ArrayList<LabWire.Hello>());
        final List<String> sessionEnds = Collections.synchronizedList(new ArrayList<String>());
        final AtomicInteger disconnects = new AtomicInteger();
        volatile boolean linked = true;

        FakeConn(List<String> events) { this.events = events; }

        @Override public boolean connect(long waitMs) { events.add("connect"); return true; }
        @Override public void hello(LabWire.Hello h) { events.add("hello"); hellos.add(h); }
        @Override public void sessionEnd(String reason) { sessionEnds.add(reason); }
        @Override public void disconnect() { disconnects.incrementAndGet(); }
        @Override public boolean isLinked() { return linked; }
        @Override public Result run(Request req, Cancel cancel) { return Result.failed("x", ""); }
        @Override public void cancel(String id) {}
        @Override public boolean foreground() { return true; }
        @Override public String mutexBusy(String g) { return null; }
        @Override public Device device() { return null; }
    }

    static class FakeLoop implements Loop {
        final LabSession s;
        final List<String> events;
        volatile String startResult;
        final AtomicInteger endNowCalls = new AtomicInteger(), closes = new AtomicInteger(), runs = new AtomicInteger();
        volatile LabSession.EndReason firstReason;
        volatile boolean finished;

        FakeLoop(TestSupport.FakeClock clock, List<String> events) {
            s = new LabSession(clock, new LabSession.IdSource() {
                int n;
                @Override public String next() { return String.format("s-%06x", 0xabc + n++); }
            });
            this.events = events;
        }

        @Override public String start(int minutes, Set<String> tiers) {
            events.add("start");
            if (startResult != null) return startResult;
            s.start(minutes, tiers);
            return null;
        }

        @Override public void runUntilFinished(LabSleeper sl) throws InterruptedException {
            runs.incrementAndGet();
            while (s.isActive()) sl.sleep(20_000);
            finished = true;
        }

        @Override public void endNow(LabSession.EndReason why) {
            endNowCalls.incrementAndGet();
            if (s.end(why)) firstReason = why;
        }

        @Override public boolean isFinished() { return finished; }
        @Override public void close() { closes.incrementAndGet(); }
        @Override public LabSession session() { return s; }
        @Override public int pendingWrites() { return 0; }
        @Override public int queued() { return 0; }
        @Override public String lastError() { return ""; }
    }

    // ------------------------------------------------------------ 装配

    FakeEnv env;
    FakeConn conn;
    FakeLoop loop;
    TestSupport.FakeClock clock;
    MemSecretStore secrets;
    LabConfigStore config;
    LabHistory history;
    ActiveMarker marker;
    SessionController ctl;
    final List<byte[]> keysSeen = Collections.synchronizedList(new ArrayList<byte[]>());
    final List<String> tokensSeen = Collections.synchronizedList(new ArrayList<String>());
    volatile boolean factoryThrows;
    volatile CountDownLatch factoryGate;
    final AtomicInteger factoryCalls = new AtomicInteger();
    final List<String> logLines = Collections.synchronizedList(new ArrayList<String>());
    volatile LabLog logSeen;

    @Before
    public void setUp() throws Exception {
        env = new FakeEnv();
        clock = new TestSupport.FakeClock();
        conn = new FakeConn(env.events);
        loop = new FakeLoop(clock, env.events);
        secrets = new MemSecretStore();
        File dir = tmp.newFolder();
        config = new LabConfigStore(dir);
        history = new LabHistory(dir);
        marker = new ActiveMarker(dir);
        secrets.putToken(TestSupport.CANARY_TOKEN);
        secrets.newKey();
        config.save(LabSettings.defaults().withRepo("me", "private-lab"));
        ctl = new SessionController(env, secrets, config, new SessionController.LoopFactory() {
            @Override
            public Loop create(LabSettings s, String token, byte[] key, File ledger, EngineLink link, LabSleeper sleeper, LabHold hold, LabLog log, Redactor red) {
                factoryCalls.incrementAndGet();
                env.events.add("create");
                keysSeen.add(key);
                tokensSeen.add(token);
                logSeen = log;
                CountDownLatch g = factoryGate;
                if (g != null) {
                    try {
                        g.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                if (factoryThrows) throw new IllegalArgumentException("bad_token");
                return loop;
            }
        }, conn, null, null, history, marker, new LabLog() {
            @Override public void log(String line) { logLines.add(line); }
        }, clock, new File(dir, "ledger"));
    }

    private static Set<String> tiers(String... t) {
        return new LinkedHashSet<String>(Arrays.asList(t));
    }

    private void awaitFinished() throws Exception {
        assertTrue("没有收尾", env.finished.await(10, TimeUnit.SECONDS));
    }

    private void awaitOn() throws Exception {
        for (int i = 0; i < 200 && ctl.phase() != SessionInfo.Phase.ON; i++) Thread.sleep(25);
        assertEquals(SessionInfo.Phase.ON, ctl.phase());
    }

    // ------------------------------------------------------------ 前置检查

    private void expectStartFailure(String code) throws Exception {
        assertNull(ctl.begin(15, tiers("T1"), false));
        awaitFinished();
        assertEquals(code, env.finishedCode);
        assertEquals(1, env.finishedCount.get());
        assertEquals(0, factoryCalls.get());
        assertFalse("检查失败时不能碰引擎连接", env.events.contains("connect"));
        assertFalse(env.events.contains("start"));
        assertFalse(env.events.contains("wake"));
        assertEquals(SessionInfo.Phase.OFF, ctl.phase());
        assertEquals(code, ctl.info().endReason);
        assertEquals(0, conn.disconnects.get());
    }

    @Test public void failsSdkTooOld() throws Exception { env.sdk = 25; expectStartFailure("sdk_too_old"); }
    @Test public void failsNotifOff() throws Exception { env.notifOk = false; expectStartFailure("notif_off"); }
    @Test public void failsNoToken() throws Exception { secrets.clearToken(); expectStartFailure("no_token"); }
    @Test public void failsNoKey() throws Exception { secrets.clearKey(); expectStartFailure("no_key"); }
    @Test public void failsBadSettings() throws Exception { config.clear(); expectStartFailure("bad_settings"); }
    @Test public void failsLowBattery() throws Exception { env.battery = 19; expectStartFailure("low_battery"); }
    @Test public void failsThermalSevere() throws Exception { env.thermal = 3; expectStartFailure("thermal"); }

    @Test
    public void batteryBoundaryAndCharging() throws Exception {
        env.battery = 20;
        assertNull(ctl.begin(15, tiers(), false));
        awaitOn();
        ctl.requestEnd(LabSession.EndReason.USER_OFF, "ui");
        awaitFinished();
    }

    @Test
    public void lowBatteryWhileChargingIsFine() throws Exception {
        env.battery = 5;
        env.charging = true;
        assertNull(ctl.begin(15, tiers(), false));
        awaitOn();
        ctl.requestEnd(LabSession.EndReason.USER_OFF, "ui");
        awaitFinished();
    }

    @Test
    public void failsBadArgs() throws Exception {
        assertNull(ctl.begin(20, tiers("T1"), false));
        awaitFinished();
        assertEquals("bad_args", env.finishedCode);
        assertEquals(0, factoryCalls.get());
    }

    @Test
    public void unknownTierIsBadArgs() throws Exception {
        assertNull(ctl.begin(15, tiers("T9"), false));
        awaitFinished();
        assertEquals("bad_args", env.finishedCode);
    }

    // ------------------------------------------------------------ 成功路径

    @Test
    public void successPathOrderAndSideEffects() throws Exception {
        assertNull(ctl.begin(30, tiers("T1", "T2"), true));
        awaitOn();
        assertEquals(Arrays.asList("connect", "create", "start", "hello", "wake"), new ArrayList<String>(env.events));
        assertEquals(1, conn.hellos.size());
        LabWire.Hello h = conn.hellos.get(0);
        assertEquals("s-000abc", h.session);
        assertTrue(h.tiers.containsAll(Arrays.asList("T0", "T1", "T2")));
        assertTrue(h.ramp);
        assertFalse(h.headless);
        assertFalse(h.textReturn);
        assertFalse(h.guestNet);
        assertEquals(30 * 60_000L + SessionController.WAKE_EXTRA_MS, (long) env.wakeTimeouts.get(0));
        ActiveMarker.Marker m = marker.read();
        assertNotNull(m);
        assertEquals("s-00", m.session4);
        assertEquals(env.pid, m.pid);
        SessionInfo i = ctl.info();
        assertEquals(SessionInfo.Phase.ON, i.phase);
        assertEquals("s-000abc", i.sessionId);
        assertTrue(i.tokenSet && i.keySet);
        assertEquals("k1", i.kid);
        assertTrue(i.engineLinked);
        assertTrue(i.rampOk);
        assertEquals(30 * 60_000L, i.durationMs);
        ctl.requestEnd(LabSession.EndReason.USER_OFF, "ui");
        awaitFinished();
    }

    @Test
    public void rampOnlyWithT2() throws Exception {
        assertNull(ctl.begin(15, tiers("T1"), true));
        awaitOn();
        assertFalse(conn.hellos.get(0).ramp);
        ctl.requestEnd(LabSession.EndReason.USER_OFF, "ui");
        awaitFinished();
    }

    @Test
    public void keyCopyIsZeroedAfterHandOver() throws Exception {
        assertNull(ctl.begin(15, tiers(), false));
        awaitOn();
        byte[] k = keysSeen.get(0);
        assertArrayEquals(new byte[32], k);
        assertEquals(TestSupport.CANARY_TOKEN, tokensSeen.get(0));
        ctl.requestEnd(LabSession.EndReason.USER_OFF, "ui");
        awaitFinished();
    }

    @Test
    public void secondBeginIsAlreadyOnAndDoesNotRenew() throws Exception {
        assertNull(ctl.begin(15, tiers(), false));
        awaitOn();
        long dur = ctl.info().durationMs;
        assertEquals("already_on", ctl.begin(60, tiers("T2"), true));
        assertEquals(dur, ctl.info().durationMs);
        assertEquals(1, factoryCalls.get());
        ctl.requestEnd(LabSession.EndReason.USER_OFF, "ui");
        awaitFinished();
    }

    @Test
    public void beginWhileStartingIsAlreadyOn() throws Exception {
        factoryGate = new CountDownLatch(1);
        assertNull(ctl.begin(15, tiers(), false));
        assertEquals("already_on", ctl.begin(15, tiers(), false));
        factoryGate.countDown();
        awaitOn();
        ctl.requestEnd(LabSession.EndReason.USER_OFF, "ui");
        awaitFinished();
        assertEquals(1, factoryCalls.get());
    }

    // ------------------------------------------------------------ 开始中途失败

    @Test
    public void coreStartFailureDisconnectsAndReportsCode() throws Exception {
        loop.startResult = "not_private";
        assertNull(ctl.begin(15, tiers(), false));
        awaitFinished();
        assertEquals("not_private", env.finishedCode);
        assertEquals(1, loop.closes.get());
        assertEquals(1, conn.disconnects.get());
        assertEquals(0, conn.hellos.size());
        assertFalse(env.events.contains("wake"));
        assertNull(marker.read());
        assertEquals("not_private", ctl.info().endReason);
    }

    @Test
    public void badTokenFromFactory() throws Exception {
        factoryThrows = true;
        assertNull(ctl.begin(15, tiers(), false));
        awaitFinished();
        assertEquals("bad_token", env.finishedCode);
        assertEquals(1, conn.disconnects.get());
    }

    @Test
    public void endRequestedWhileStartingEndsRightAfterStart() throws Exception {
        factoryGate = new CountDownLatch(1);
        assertNull(ctl.begin(15, tiers(), false));
        ctl.requestEnd(LabSession.EndReason.USER_OFF, "ui");
        factoryGate.countDown();
        awaitFinished();
        assertEquals(1, env.finishedCount.get());
        assertTrue(env.finishedCode.equals("user_off"));
        assertEquals(SessionInfo.Phase.OFF, ctl.phase());
    }

    // ------------------------------------------------------------ 关闭

    @Test
    public void requestEndIsIdempotentUnderContention() throws Exception {
        assertNull(ctl.begin(15, tiers("T1"), false));
        awaitOn();
        final CountDownLatch go = new CountDownLatch(1);
        List<Thread> ts = new ArrayList<Thread>();
        for (int i = 0; i < 8; i++) {
            final String src = i % 3 == 0 ? "ui" : i % 3 == 1 ? "notif" : "safety";
            Thread t = new Thread(new Runnable() {
                @Override public void run() {
                    try { go.await(); } catch (InterruptedException e) { return; }
                    ctl.requestEnd(LabSession.EndReason.USER_OFF, src);
                }
            });
            t.start();
            ts.add(t);
        }
        go.countDown();
        for (Thread t : ts) t.join(5000);
        awaitFinished();
        Thread.sleep(150);
        assertEquals(1, loop.endNowCalls.get());
        assertEquals(1, env.finishedCount.get());
        assertEquals(1, conn.sessionEnds.size());
        assertEquals("user_off", conn.sessionEnds.get(0));
        assertEquals(1, conn.disconnects.get());
        assertEquals(1, loop.closes.get());
        assertEquals(1, env.releases.get());
        assertEquals(1, env.scheduled.size());
        assertEquals(SessionController.HARD_STOP_MS, (long) env.scheduleDelays.get(0));
        assertEquals("看门狗要在收尾后被取消", 1, env.cancelledSchedules.get());
        assertEquals(0, env.kills.get());
        assertNull(marker.read());
        assertEquals("user_off", ctl.info().endReason);
        List<LabHistory.Row> rows = history.recent(10);
        assertEquals(1, rows.size());
        assertEquals("session", rows.get(0).action);
        assertEquals("user_off", rows.get(0).code);
    }

    @Test
    public void everySourceEndsThroughTheSameFinish() throws Exception {
        for (String src : new String[] {"ui", "notif", "safety"}) {
            setUp();
            assertNull(ctl.begin(15, tiers(), false));
            awaitOn();
            ctl.requestEnd(LabSession.EndReason.LOW_BATTERY, src);
            awaitFinished();
            assertEquals(src, "low_battery", env.finishedCode);
            assertEquals(src, 1, env.finishedCount.get());
            assertEquals(src, 1, loop.closes.get());
            assertEquals(src, 1, loop.runs.get());
        }
    }

    @Test
    public void hardStopFiresWhenFinishNeverComes() throws Exception {
        // 轮询线程卡住：runUntilFinished 不返回 -> 35 秒看门狗
        final CountDownLatch stuck = new CountDownLatch(1);
        loop = new FakeLoop(clock, env.events) {
            @Override public void runUntilFinished(LabSleeper sl) throws InterruptedException { stuck.await(); }
        };
        assertNull(ctl.begin(15, tiers(), false));
        awaitOn();
        ctl.requestEnd(LabSession.EndReason.USER_OFF, "ui");
        assertEquals(1, env.scheduled.size());
        assertEquals(0, env.kills.get());
        assertEquals(1, conn.sessionEnds.size());
        assertEquals(SessionInfo.Phase.ENDING, ctl.phase());
        env.scheduled.get(0).run();
        assertEquals(1, env.kills.get());
        stuck.countDown();
        awaitFinished();
    }

    @Test
    public void coreEndedSessionsFinishOnceAndNotifyEngine() throws Exception {
        assertNull(ctl.begin(15, tiers(), false));
        awaitOn();
        // 到期：不经 requestEnd
        clock.advance(15 * 60_000L + 1);
        ctl.onSlice();   // 外壳每秒会做的事：发现会话已结束 -> 叫醒轮询线程
        awaitFinished();
        assertEquals("expired", env.finishedCode);
        assertEquals(1, env.finishedCount.get());
        assertEquals(Arrays.asList("expired"), new ArrayList<String>(conn.sessionEnds));
        assertEquals(0, loop.endNowCalls.get());
        assertEquals(0, env.scheduled.size());
        assertEquals(1, loop.closes.get());
    }

    @Test
    public void remoteOffEndsThroughFinishToo() throws Exception {
        assertNull(ctl.begin(15, tiers(), false));
        awaitOn();
        loop.s.end(LabSession.EndReason.REMOTE);   // 核心的 lab.off
        ctl.onSlice();
        awaitFinished();
        assertEquals("remote", env.finishedCode);
        assertEquals(1, conn.sessionEnds.size());
    }

    @Test
    public void infoShowsEndingWhenCoreEnded() throws Exception {
        assertNull(ctl.begin(15, tiers(), false));
        awaitOn();
        loop.s.end(LabSession.EndReason.TOKEN_INVALID);
        // 轮询线程可能已经收尾；只断言：要么还显示 ENDING，要么已 OFF 且 endReason 正确
        SessionInfo i = ctl.info();
        assertTrue(i.phase == SessionInfo.Phase.ENDING || i.phase == SessionInfo.Phase.OFF);
        ctl.onSlice();
        awaitFinished();
        assertEquals("token_invalid", ctl.info().endReason);
    }

    // ------------------------------------------------------------ 安全监控

    @Test
    public void safetyMonitorEndsOnLowBatteryAndNotifOff() throws Exception {
        assertNull(ctl.begin(15, tiers(), false));
        awaitOn();
        env.battery = 10;
        ctl.onSlice();
        awaitFinished();
        assertEquals("low_battery", env.finishedCode);
    }

    @Test
    public void safetyMonitorNotifOffEndsWithErrorAndCode() throws Exception {
        assertNull(ctl.begin(15, tiers(), false));
        awaitOn();
        env.notifOk = false;
        ctl.onSlice();
        awaitFinished();
        assertEquals("error", env.finishedCode);
        assertEquals("notif_off", ctl.info().lastError);
    }

    @Test
    public void thermalSevereEndsSession() throws Exception {
        assertNull(ctl.begin(15, tiers(), false));
        awaitOn();
        env.thermal = 3;
        ctl.onSlice();
        awaitFinished();
        assertEquals("thermal", env.finishedCode);
    }

    // ------------------------------------------------------------ 崩溃与恢复

    @Test
    public void loopCrashEndsSessionWithError() throws Exception {
        loop = new FakeLoop(clock, env.events) {
            int n;
            @Override public void runUntilFinished(LabSleeper sl) throws InterruptedException {
                if (n++ == 0) throw new IllegalStateException("boom " + TestSupport.CANARY_TOKEN);
                super.runUntilFinished(sl);
            }
        };
        assertNull(ctl.begin(15, tiers(), false));
        awaitFinished();
        assertEquals("error", env.finishedCode);
        for (String l : logLines) assertFalse(l, l.contains("canary"));
        assertEquals("loop_crash", ctl.info().lastError);
    }

    @Test
    public void recoverFromDeathMarksProcessDied() throws Exception {
        assertFalse(ctl.recoverFromDeath());
        marker.write("s-abc123", clock.wallSec(), 1111);   // 别的进程写的
        assertTrue(ctl.recoverFromDeath());
        assertNull(marker.read());
        assertEquals("process_died", ctl.info().endReason);
        List<LabHistory.Row> rows = history.recent(5);
        assertEquals(1, rows.size());
        assertEquals("process_died", rows.get(0).code);
        assertEquals("s-ab", rows.get(0).session);
        assertFalse("标记已清，第二次不再报", ctl.recoverFromDeath());
    }

    @Test
    public void recoverDoesNotTouchOwnLiveSession() throws Exception {
        assertNull(ctl.begin(15, tiers(), false));
        awaitOn();
        assertFalse(ctl.recoverFromDeath());
        assertNotNull(marker.read());
        ctl.requestEnd(LabSession.EndReason.USER_OFF, "ui");
        awaitFinished();
    }

    // ------------------------------------------------------------ 计数与日志

    @Test
    public void rejectLinesAreCounted() throws Exception {
        assertNull(ctl.begin(15, tiers(), false));
        awaitOn();
        assertEquals(0, ctl.info().badCmds);
        logSeen.log("reject stage=3 code=bad_sig write=false");
        logSeen.log("poll error kind=X status=500");
        logSeen.log("reject stage=5 code=expired write=true");
        assertEquals(2, ctl.info().badCmds);
        assertTrue(logLines.contains("poll error kind=X status=500"));
        ctl.requestEnd(LabSession.EndReason.USER_OFF, "ui");
        awaitFinished();
    }

    /** 计数依赖核心日志行的前缀：核心改了前缀这条就红。 */
    @Test
    public void coreStillLogsRejectLines() throws Exception {
        File f = new File("../lab/src/com/xycs/vmbench/lab/LabRunner.java");
        if (!f.isFile()) f = new File("bench/android/lab/src/com/xycs/vmbench/lab/LabRunner.java");
        assertTrue("找不到核心源码：" + f.getAbsolutePath(), f.isFile());
        String src = new String(java.nio.file.Files.readAllBytes(f.toPath()), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(src.contains("log.log(\"reject stage=\""));
    }

    @Test
    public void handledCountComesFromSession() throws Exception {
        assertNull(ctl.begin(15, tiers(), false));
        awaitOn();
        loop.s.countCommand();
        loop.s.countCommand();
        assertEquals(2, ctl.info().handled);
        ctl.requestEnd(LabSession.EndReason.USER_OFF, "ui");
        awaitFinished();
    }

    @Test
    public void publishesInfoOnTransitions() throws Exception {
        assertNull(ctl.begin(15, tiers(), false));
        awaitOn();
        // 状态先变、通知后到：等通知到了再结束，不然偶尔会漏掉 ON 这一次
        for (long end = System.nanoTime() + 10_000_000_000L; !published(SessionInfo.Phase.ON) && System.nanoTime() < end;) Thread.sleep(2);
        ctl.requestEnd(LabSession.EndReason.USER_OFF, "ui");
        awaitFinished();
        List<SessionInfo.Phase> seen = new ArrayList<SessionInfo.Phase>();
        synchronized (env.infos) {
            for (SessionInfo i : env.infos) seen.add(i.phase);
        }
        assertTrue(seen.toString(), seen.contains(SessionInfo.Phase.STARTING));
        assertTrue(seen.toString(), seen.contains(SessionInfo.Phase.ON));
        assertTrue(seen.toString(), seen.contains(SessionInfo.Phase.ENDING));
        assertEquals(SessionInfo.Phase.OFF, seen.get(seen.size() - 1));
    }

    private boolean published(SessionInfo.Phase p) {
        synchronized (env.infos) {
            for (SessionInfo i : env.infos) if (i.phase == p) return true;
        }
        return false;
    }
}
