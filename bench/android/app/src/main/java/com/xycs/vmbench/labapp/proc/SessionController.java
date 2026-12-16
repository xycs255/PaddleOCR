package com.xycs.vmbench.labapp.proc;

import com.xycs.vmbench.lab.ActionRegistry;
import com.xycs.vmbench.lab.EngineLink;
import com.xycs.vmbench.lab.LabClock;
import com.xycs.vmbench.lab.LabHold;
import com.xycs.vmbench.lab.LabLog;
import com.xycs.vmbench.lab.LabSession;
import com.xycs.vmbench.lab.LabSleeper;
import com.xycs.vmbench.lab.Redactor;
import com.xycs.vmbench.labapp.LabSettings;
import com.xycs.vmbench.labapp.LabWire;
import com.xycs.vmbench.labapp.SessionInfo;
import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 会话生命周期（纯 Java，没有 android 类，JVM 里可测）；LabService 只是 Android 外壳。
 *
 * 状态：OFF -> STARTING -> ON -> ENDING -> OFF。
 * 开始：前置检查（每个失败给一个 ASCII 码，且这时还没有碰网络）-> 取令牌与 K -> 连主进程 -> 核心 start（私有仓库检查）->
 *       HELLO -> 标记文件 + 带超时的 WakeLock -> 起 lab-poll 线程。
 * 结束只有一条路：任何来源（界面 / 通知按钮 / 安全监控）都调 {@link #requestEnd}；云端 lab.off、到期、令牌失效等由核心自己结束会话，
 * 最后都在 {@link #onLoopFinished()} 会合，那里只做一次收尾。
 * 令牌与 K 只在 {@link #runStart} 的局部变量和核心对象里；K 的拷贝在交给核心后立刻清零。
 */
public final class SessionController {
    public static final long HARD_STOP_MS = 35_000;
    public static final long WAKE_EXTRA_MS = 120_000;
    public static final long CONNECT_WAIT_MS = 10_000;
    public static final long INFO_MIN_GAP_MS = 1_000;
    public static final int MIN_SDK = 26;

    /** Android 外壳（LabService）提供的东西。 */
    public interface Env extends SafetyMonitor.Source {
        int sdk();

        void acquireWake(long timeoutMs);

        void releaseWake();

        LabHold execHold();

        /** 状态有变化 / 每秒一次：推给界面、更新通知（通知自己限速）。任何线程。 */
        void publish(SessionInfo info);

        /** 收尾末尾：外壳去掉前台通知、发「已结束」通知、stopSelf。任何线程，恰好一次。 */
        void finished(String endCode);

        /** 延迟执行（看门狗用）；返回取消器。 */
        Runnable schedule(long delayMs, Runnable r);

        /** 35 秒还没收尾：结束本进程（外壳里唯一允许这么做的地方）。 */
        void hardKill();

        int pid();
    }

    /** 造核心 Loop 的工厂（真实现 RunnerLoop，测试里换假的）。令牌格式不对抛 IllegalArgumentException。 */
    public interface LoopFactory {
        Loop create(LabSettings s, String token, byte[] key, File ledgerFile, EngineLink link, LabSleeper sleeper, LabHold hold, LabLog log,
                Redactor red);
    }

    /** 数「被拒的命令」：核心每拒一条命令会写一行以 "reject " 开头的日志（没有别的计数出口）。 */
    static final class CountingLog implements LabLog {
        private final LabLog inner;
        final AtomicInteger rejects = new AtomicInteger();

        CountingLog(LabLog inner) {
            this.inner = inner;
        }

        @Override
        public void log(String line) {
            if (line != null && line.startsWith("reject ")) rejects.incrementAndGet();
            inner.log(line);
        }
    }

    private final Env env;
    private final SecretStore secrets;
    private final LabConfigStore config;
    private final LoopFactory factory;
    private final EngineConn conn;
    private final LabEngineLink.RootRunner root;
    private final LabEngineLink.DeviceReader deviceReader;
    private final LabHistory history;
    private final ActiveMarker marker;
    private final LabLog baseLog;
    private final LabClock clock;
    private final File ledgerFile;
    private final CountingLog log;

    private final Object lock = new Object();
    private SessionInfo.Phase phase = SessionInfo.Phase.OFF;
    private Loop loop;
    private LabEngineLink link;
    private WakeableSleeper sleeper;
    private SafetyMonitor safety;
    private Set<String> tiers = new LinkedHashSet<String>();
    private boolean rampOk;
    private long durationMs;
    private String lastEnd = "";
    private volatile String lastError = "";
    private LabSession.EndReason endPending;
    private boolean sentEnd;
    private Runnable hardStop;
    private Thread pollThread;
    private final AtomicBoolean finishing = new AtomicBoolean();
    private volatile long lastPublishMs = Long.MIN_VALUE / 2;
    private volatile boolean secretsKnown;
    private volatile boolean tokenSet, keySet;
    private volatile String tokenLast4 = "", kid = "k1";
    private volatile boolean notifOk;
    private volatile long notifAtMs = Long.MIN_VALUE / 2;

    public SessionController(Env env, SecretStore secrets, LabConfigStore config, LoopFactory factory, EngineConn conn,
            LabEngineLink.RootRunner root, LabEngineLink.DeviceReader deviceReader, LabHistory history, ActiveMarker marker,
            LabLog log, LabClock clock, File ledgerFile) {
        this.env = env;
        this.secrets = secrets;
        this.config = config;
        this.factory = factory;
        this.conn = conn;
        this.root = root;
        this.deviceReader = deviceReader;
        this.history = history;
        this.marker = marker;
        this.baseLog = log;
        this.clock = clock;
        this.ledgerFile = ledgerFile;
        this.log = new CountingLog(log);
    }

    // ---------------------------------------------------------------- 状态

    public boolean isActive() {
        synchronized (lock) {
            return phase != SessionInfo.Phase.OFF;
        }
    }

    public SessionInfo.Phase phase() {
        synchronized (lock) {
            return phase;
        }
    }

    /** 令牌 / K / 配置变了以后调用，让快照里的「已设置 / 末 4 位 / kid」刷新。 */
    public void refreshSecrets() {
        try {
            tokenSet = secrets.hasToken();
            keySet = secrets.hasKey();
            tokenLast4 = tokenSet ? secrets.tokenLast4() : "";
            kid = config.load().kid;
            if (secrets.takeLost()) {
                // 令牌 / K 被静默丢掉了（换机还原、密钥库换了）：留一条历史，界面上才看得出原因
                try {
                    history.append(new LabHistory.Row(clock.wallSec(), "", "secrets", "lost", "secrets_lost", 0, ""));
                } catch (IOException | RuntimeException e) {
                    // 历史写不进去不影响
                }
            }
        } catch (RuntimeException e) {
            // 读不到就保持旧值
        }
        secretsKnown = true;
    }

    /** 开始之前就失败了（比如系统不让开前台服务）：记原因并推给界面。外壳自己负责收尾。 */
    public void noteStartFailure(String code) {
        synchronized (lock) {
            if (phase == SessionInfo.Phase.OFF) lastEnd = code;
        }
        publish(true);
    }

    public String lastEndReason() {
        synchronized (lock) {
            return lastEnd;
        }
    }

    /** 给界面的快照。任何线程。 */
    public SessionInfo info() {
        if (!secretsKnown) refreshSecrets();
        SessionInfo.Builder b = new SessionInfo.Builder();
        Loop l;
        LabEngineLink k;
        SessionInfo.Phase ph;
        synchronized (lock) {
            ph = phase;
            l = loop;
            k = link;
            b.tiers = new LinkedHashSet<String>(tiers);
            b.rampOk = rampOk;
            b.durationMs = durationMs;
            b.endReason = ph == SessionInfo.Phase.OFF ? lastEnd : "";
        }
        b.phase = ph;
        if (l != null && ph != SessionInfo.Phase.OFF) {
            LabSession s = l.session();
            b.sessionId = s.id() == null ? "" : s.id();
            b.remainingMs = s.remainingMs();
            b.handled = s.commandsCounted();
            b.queued = l.queued();
            b.pendingWrites = l.pendingWrites();
            if (ph == SessionInfo.Phase.ON && !s.isActive()) b.phase = SessionInfo.Phase.ENDING;
            String le = lastError;
            b.lastError = le.isEmpty() ? l.lastError() : le;
        } else {
            b.lastError = lastError;
        }
        b.currentAction = k == null ? "" : k.currentAction();
        b.badCmds = log.rejects.get();
        b.engineLinked = conn.isLinked();
        b.tokenSet = tokenSet;
        b.keySet = keySet;
        b.tokenLast4 = tokenLast4;
        b.kid = kid;
        long now = clock.elapsedMs();
        if (now - notifAtMs > 5_000) {
            notifOk = env.notificationsOk();
            notifAtMs = now;
        }
        b.notificationsOk = notifOk;
        return b.build();
    }

    private void publish(boolean force) {
        long now = clock.elapsedMs();
        if (!force && now - lastPublishMs < INFO_MIN_GAP_MS) return;
        lastPublishMs = now;
        try {
            env.publish(info());
        } catch (RuntimeException e) {
            // 外壳出错不能影响会话
        }
    }

    // ---------------------------------------------------------------- 开始

    /**
     * UI 点开启（经 ACTION_START）。接受返回 null，已经有会话返回 "already_on"（不续期、不重开）。
     * 真正的检查和启动在 lab-start 线程里做，失败原因经 {@link SessionInfo#endReason} 回来，并回调 Env.finished。
     */
    public String begin(final int minutes, final Set<String> wanted, final boolean ramp) {
        synchronized (lock) {
            if (phase != SessionInfo.Phase.OFF) return "already_on";
            phase = SessionInfo.Phase.STARTING;
            endPending = null;
            sentEnd = false;
            finishing.set(false);
            lastEnd = "";
            lastError = "";
            tiers = new LinkedHashSet<String>(wanted);
            tiers.add(ActionRegistry.T0);
            rampOk = ramp;
            durationMs = minutes * 60_000L;
        }
        publish(true);
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                runStart(minutes, wanted, ramp);
            }
        }, "lab-start");
        t.setDaemon(true);
        t.start();
        return null;
    }

    /** 前置检查；返回 null=通过，否则 ASCII 码。每一项都不联网。 */
    String precheck(int minutes, Set<String> wanted, LabSettings s) {
        if (minutes != 15 && minutes != 30 && minutes != 60) return "bad_args";
        for (String x : wanted) if (!ActionRegistry.TIERS.contains(x)) return "bad_args";
        if (env.sdk() < MIN_SDK) return "sdk_too_old";
        if (!env.notificationsOk()) return "notif_off";
        if (!secrets.hasToken()) return "no_token";
        if (!secrets.hasKey()) return "no_key";
        if (s.validate() != null) return "bad_settings";
        if (SafetyMonitor.lowBattery(env.batteryPct(), env.charging())) return "low_battery";
        if (SafetyMonitor.thermalSevere(env.thermalStatus())) return "thermal";
        return null;
    }

    void runStart(int minutes, Set<String> wanted, boolean ramp) {
        String token = null;
        byte[] key = null;
        Loop l = null;
        boolean connected = false;
        try {
            LabSettings s = config.load();
            String bad = precheck(minutes, wanted, s);
            if (bad != null) {
                failStart(bad, false);
                return;
            }
            token = secrets.token();
            key = secrets.key();
            if (token == null) {
                failStart("no_token", false);
                return;
            }
            if (key == null) {
                failStart("no_key", false);
                return;
            }
            Redactor red = new Redactor();
            red.addSecret(token);
            final WakeableSleeper sl = new WakeableSleeper(clock, new Runnable() {
                @Override
                public void run() {
                    onSlice();
                }
            });
            LabEngineLink k = new LabEngineLink(conn, root, history, red, env, deviceReader, clock, s.textReturn);
            if (startCancelled()) {
                failStart("user_off", false);
                return;
            }
            connected = true;
            conn.connect(CONNECT_WAIT_MS);
            if (startCancelled()) {
                failStart("user_off", true);
                return;
            }
            try {
                l = factory.create(s, token, key, ledgerFile, k, sl, env.execHold(), log, red);
            } catch (IllegalArgumentException e) {
                failStart("bad_token", true);
                return;
            }
            Arrays.fill(key, (byte) 0);
            key = null;
            String err = l.start(minutes, wanted);
            if (err != null) {
                l.close();
                failStart(err, true);
                return;
            }
            LabSession ses = l.session();
            k.setSession(ses.id());
            LabWire.Hello h = new LabWire.Hello();
            h.session = ses.id();
            h.tiers = new LinkedHashSet<String>(ses.tiers());
            h.headless = s.headlessBoot;
            h.textReturn = s.textReturn;
            h.ramp = ramp && ses.tiers().contains(ActionRegistry.T2);
            h.guestNet = s.allowGuestNet;
            conn.hello(h);
            try {
                marker.write(ses.id(), clock.wallSec(), env.pid());
            } catch (IOException e) {
                lastError = "marker_failed";
            }
            env.acquireWake(ses.durationMs() + WAKE_EXTRA_MS);
            LabSession.EndReason pend;
            synchronized (lock) {
                loop = l;
                link = k;
                sleeper = sl;
                safety = new SafetyMonitor(env, clock);
                durationMs = ses.durationMs();
                tiers = new LinkedHashSet<String>(ses.tiers());
                phase = SessionInfo.Phase.ON;
                pend = endPending;
                endPending = null;
            }
            final Loop fl = l;
            pollThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    pollBody(fl, sl);
                }
            }, "lab-poll");
            pollThread.setDaemon(true);
            pollThread.start();
            publish(true);
            if (pend != null) requestEnd(pend, "ui");
            l = null;   // 交给 poll 线程了
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (l == null) failStart("error", connected);
        } catch (RuntimeException | Error e) {
            lastError = "start_crash";
            baseLog.log("start crash " + e.getClass().getSimpleName());
            if (l != null) {
                try {
                    l.endNow(LabSession.EndReason.ERROR);
                    l.close();
                } catch (RuntimeException ignore) {
                    // 尽力而为
                }
            }
            failStart("error", connected);
        } finally {
            if (key != null) Arrays.fill(key, (byte) 0);
        }
    }

    private boolean startCancelled() {
        synchronized (lock) {
            return endPending != null;
        }
    }

    /** 开始失败：把状态收回 OFF，记原因，通知外壳收尾。 */
    private void failStart(String code, boolean disconnect) {
        if (disconnect) {
            try {
                conn.disconnect();
            } catch (RuntimeException e) {
                // 尽力而为
            }
        }
        if (pollThread == null || !pollThread.isAlive()) {
            // 轮询线程还没起：没有会话在跑，唤醒锁和活动标记（若已经拿了 / 写了）现在就放掉，不等超时
            try {
                env.releaseWake();
                marker.clear();
            } catch (RuntimeException e) {
                // 尽力而为
            }
        }
        synchronized (lock) {
            phase = SessionInfo.Phase.OFF;
            loop = null;
            link = null;
            lastEnd = code;
            endPending = null;
        }
        lastError = "";
        publish(true);
        env.finished(code);
    }

    // ---------------------------------------------------------------- 轮询线程与收尾

    private void pollBody(Loop l, WakeableSleeper sl) {
        try {
            try {
                l.runUntilFinished(sl);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                l.endNow(LabSession.EndReason.ERROR);
            } catch (RuntimeException | Error e) {
                lastError = "loop_crash";
                baseLog.log("loop crash " + e.getClass().getSimpleName());
                l.endNow(LabSession.EndReason.ERROR);
                try {
                    l.runUntilFinished(sl);   // 再跑一轮，把最终 status 写出去（尽力而为）
                } catch (InterruptedException | RuntimeException | Error again) {
                    // 放弃
                }
            }
        } finally {
            onLoopFinished();
        }
    }

    /** 所有结束原因的会合点：恰好执行一次。 */
    void onLoopFinished() {
        if (!finishing.compareAndSet(false, true)) return;
        Loop l;
        boolean needEnd;
        Runnable hs;
        synchronized (lock) {
            l = loop;
            needEnd = !sentEnd;
            sentEnd = true;
            hs = hardStop;
            hardStop = null;
        }
        if (hs != null) hs.run();
        LabSession.EndReason er = l == null ? null : l.session().endReason();
        String code = er == null ? "error" : er.code;
        String sid = l == null || l.session().id() == null ? "" : l.session().id();
        long dur = l == null ? 0 : Math.max(0, durationMs - l.session().remainingMs());
        try {
            if (l != null) l.close();
        } catch (RuntimeException e) {
            // 尽力而为
        }
        try {
            if (needEnd) conn.sessionEnd(code);
            conn.disconnect();
        } catch (RuntimeException e) {
            // 尽力而为
        }
        try {
            env.releaseWake();
        } catch (RuntimeException e) {
            // 尽力而为
        }
        marker.clear();
        try {
            history.append(new LabHistory.Row(clock.wallSec(), sid, "session", "ended", code, (int) Math.min(Integer.MAX_VALUE, dur), ""));
        } catch (IOException | RuntimeException e) {
            // 历史写不进去不影响收尾
        }
        synchronized (lock) {
            phase = SessionInfo.Phase.OFF;
            lastEnd = code;
            loop = null;
            link = null;
            sleeper = null;
            safety = null;
        }
        publish(true);
        env.finished(code);
    }

    // ---------------------------------------------------------------- 结束

    /** 唯一的关闭入口（幂等）。来源 source 只用于日志：ui / notif / safety。 */
    public void requestEnd(LabSession.EndReason why, String source) {
        Loop l;
        WakeableSleeper sl;
        synchronized (lock) {
            if (phase == SessionInfo.Phase.OFF || phase == SessionInfo.Phase.ENDING) return;
            if (phase == SessionInfo.Phase.STARTING) {
                if (endPending == null) endPending = why;
                return;
            }
            phase = SessionInfo.Phase.ENDING;
            l = loop;
            sl = sleeper;
            sentEnd = true;
        }
        baseLog.log("end requested why=" + why.code + " src=" + source);
        // 先挂上看门狗再通知循环收尾：循环可能瞬间跑完 onLoopFinished，它必须能看到并取消看门狗。
        Runnable cancel = env.schedule(HARD_STOP_MS, new Runnable() {
            @Override
            public void run() {
                env.hardKill();
            }
        });
        synchronized (lock) {
            hardStop = cancel;
        }
        l.endNow(why);
        try {
            conn.sessionEnd(why.code);
        } catch (RuntimeException e) {
            // 尽力而为
        }
        if (sl != null) sl.poke();
        if (finishing.get()) {
            // 收尾与本次请求并发完成：看门狗可能是在收尾之后才挂上的，补取消，免得它之后误杀进程。
            Runnable hs;
            synchronized (lock) {
                hs = hardStop;
                hardStop = null;
            }
            if (hs != null) hs.run();
        }
        publish(true);
    }

    /** WakeableSleeper 每个切片（<= 1 秒）在 lab-poll 线程里回调一次。 */
    void onSlice() {
        Loop l;
        SafetyMonitor sm;
        WakeableSleeper sl;
        synchronized (lock) {
            l = loop;
            sm = safety;
            sl = sleeper;
        }
        if (l == null) return;
        if (sm != null) {
            SafetyMonitor.Verdict v = sm.check();
            if (v != null) {
                lastError = v.lastError;
                requestEnd(v.reason, "safety");
            }
        }
        // 核心自己结束的会话（到期、云端 lab.off、令牌失效…）：叫醒轮询线程，马上收尾，不等一个空闲周期
        if (!l.session().isActive() && sl != null) sl.poke();
        publish(false);
    }

    // ---------------------------------------------------------------- 进程被杀的恢复

    /** 新进程起来时调用：标记文件还在、而且不是本进程写的 -> 上次会话是被杀掉的。返回是否发生。 */
    public boolean recoverFromDeath() {
        ActiveMarker.Marker m = marker.read();
        if (m == null) return false;
        if (m.pid == env.pid() && isActive()) return false;
        try {
            history.append(new LabHistory.Row(clock.wallSec(), m.session4, "session", "ended", "process_died", 0, ""));
        } catch (IOException | RuntimeException e) {
            // 历史写不进去不影响恢复
        }
        marker.clear();
        synchronized (lock) {
            if (phase == SessionInfo.Phase.OFF) lastEnd = "process_died";
        }
        return true;
    }
}
