package com.xycs.vmbench.lab;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 手机一侧的编排（纯 Java）：通道 -> 校验器 -> 执行器 -> 引擎，结果经签名写回通道。
 * 真机上 :lab 进程的 LabService 在前台服务里循环调用 {@link #tick()}；测试里直接手动调 tick。
 *
 * 一次 tick = 一个轮询周期（只能由一条线程调用）：
 *   会话已结束 -> 收尾（作废队列、取消在跑的、写最终 status）；
 *   否则：执行器卡死 -> 结束会话；每小时复查仓库私有；冲刷待写结果；轮询新命令并逐条处理；到点写 status。
 * 命令处理：校验器先验签再解释；lab.ping / lab.selftest / lab.off / cancel 就地处理（不进队列，不碰引擎），
 * 其余交给 Executor。结果由执行器回调线程构建、签名后只放进待写队列（回调线程、看门狗线程不做任何网络 IO）；
 * 真正的写出只发生在 tick / runUntilFinished 所在的那一条线程，写失败的留在队列里下个周期重试。
 * lab.off 之后同一批里剩下的命令不再处理。
 *
 * 通道错误策略：401 立即结束会话（token_invalid）；限额按 retry-after 退避，连续 5 次结束会话（rate_limited）；
 * 404（分支 / 队列没了）降到 5 分钟轮询；其他错误指数退避（5 秒起，上限 2 分钟），不结束会话。
 */
public final class LabRunner {
    public static final long POLL_IDLE_MS = 20000, POLL_RECENT_MS = 10000, POLL_BUSY_MS = 15000, POLL_NOT_FOUND_MS = 300000;
    public static final long RECENT_WINDOW_MS = 120000;
    public static final long STATUS_MIN_GAP_MS = 30000, STATUS_IDLE_MS = 300000;
    /** 仓库私有性复查间隔。SPEC 写每小时，但会话最长 60 分钟，每小时一次等于从不复查，所以改成 10 分钟。 */
    public static final long REPO_RECHECK_MS = 600000;
    private static final int MAX_WRITE_TRIES = 5;

    public static final class Options {
        public Executor.TimeoutPolicy timeouts = Executor.SPEC_TIMEOUTS;
        public long graceMs = 5000;
        public long watchMs = 10;
        public LabHold hold = LabHold.NONE;
        public LabLog log = LabLog.NONE;
        public Redactor redactor = new Redactor();
    }

    private interface Pending {
        void write() throws GithubApi.ApiException;

        String what();

        boolean isResult();
    }

    private final byte[] key;
    private final LabClock clock;
    private final LabSession session;
    private final GithubChannel ch;
    private final EngineLink link;
    private final LabLog log;
    private final Redactor red;
    private final CommandVerifier verifier;
    private final Executor exec;

    private final Object outLock = new Object();
    private final ArrayDeque<Pending> outbox = new ArrayDeque<Pending>();
    private final Map<Pending, Integer> tries = new java.util.IdentityHashMap<Pending, Integer>();

    private volatile boolean endedHandled, finalStatusDone, offRequested;
    private volatile int finalStatusTries;
    /** 命令 id 里的时间戳早于会话开始这么久（秒）、或晚于现在这么久的文件名，不去 GET（队列洪泛防护）。 */
    static final long NAME_PAST_SEC = 1200, NAME_FUTURE_SEC = 1800;
    /** 一轮里被忽略的文件数达到这个值，status.last_error 报 queue_flood。 */
    static final int FLOOD_IGNORED = 50;
    private long backoffUntilMs = Long.MIN_VALUE / 2, notFoundUntilMs = Long.MIN_VALUE / 2;
    private long writeBackoffUntilMs = Long.MIN_VALUE / 2;
    private int errStreak, rateStreak;
    private long lastRepoCheckMs, lastStatusMs = Long.MIN_VALUE / 2, lastCmdMs = Long.MIN_VALUE / 2;
    private String lastStatusKey = "";
    private final java.util.concurrent.atomic.AtomicInteger droppedWrites = new java.util.concurrent.atomic.AtomicInteger();
    private volatile int writtenResults;
    /** 上一次写出失败（还有东西没写出去）：此时不要把轮询间隔压到 1 秒，免得 5 次重试在几秒内用光。 */
    private volatile boolean writeFailing;
    /** 执行器线程 / 看门狗线程只往这里放（无锁），写出线程在 outLock 里把它们搬进 outbox：入队永远不会被网络写堵住。 */
    private final java.util.concurrent.ConcurrentLinkedQueue<Pending> incoming = new java.util.concurrent.ConcurrentLinkedQueue<Pending>();
    private final java.util.concurrent.atomic.AtomicInteger outCount = new java.util.concurrent.atomic.AtomicInteger();
    private volatile String lastError = "";

    public LabRunner(String kid, byte[] key, LabClock clock, LabSession session, ReplayLedger ledger, GithubChannel ch, EngineLink link, Options o) {
        this.key = key.clone();
        this.clock = clock;
        this.session = session;
        this.ch = ch;
        this.link = link;
        this.log = o.log;
        this.red = o.redactor;
        this.red.addKey(key);
        this.exec = new Executor(link, clock, new Executor.Listener() {
            @Override
            public void started(Executor.Job job) {
                onStarted(job);
            }

            @Override
            public void finished(Executor.Job job, Executor.Outcome out) {
                onFinished(job, out);
            }
        }, o.timeouts, o.graceMs, o.watchMs, o.hold, o.log);
        this.verifier = new CommandVerifier(kid, key, clock, session, ledger, exec);
        ch.setNameFilter(new GithubChannel.NameFilter() {
            @Override
            public boolean accept(String name) {
                return nameInWindow(name);
            }
        });
    }

    /** 命令文件名里的 UTC 时间戳（YYYYMMDDTHHMMSS）是否落在 [会话开始-20 分钟, 现在+30 分钟]；解析不了就不收。 */
    private boolean nameInWindow(String name) {
        try {
            long ts = java.time.LocalDateTime.parse(name.substring(0, 15), java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss"))
                    .toEpochSecond(java.time.ZoneOffset.UTC);
            return ts >= session.startWallSec() - NAME_PAST_SEC && ts <= clock.wallSec() + NAME_FUTURE_SEC;
        } catch (RuntimeException e) {
            return false;
        }
    }

    public Executor executor() {
        return exec;
    }

    public CommandVerifier verifier() {
        return verifier;
    }

    public int droppedWrites() {
        return droppedWrites.get();
    }

    public int writtenResults() {
        return writtenResults;
    }

    /** 待写队列长度。不拿 outLock（写网络时 outLock 被占着，UI / 轮询线程不能被它堵住）。 */
    public int pendingWrites() {
        return outCount.get();
    }

    public String lastError() {
        return lastError;
    }

    // ------------------------------------------------------------------ 开关

    /** 用户在 UI 里点开。成功返回 null；失败返回原因码（not_private / name_mismatch / not_found / unauthorized / rate_limited / error / bad_args）。 */
    public String start(int minutes, Set<String> tiers) {
        GithubChannel.RepoCheck rc = ch.checkRepo();
        if (!rc.ok) return rc.code;
        try {
            session.start(minutes, tiers);
        } catch (RuntimeException e) {
            return "bad_args";
        }
        endedHandled = false;
        finalStatusDone = false;
        finalStatusTries = 0;
        offRequested = false;
        lastRepoCheckMs = clock.elapsedMs();
        lastStatusKey = "";
        writeStatus(true);
        log.log("session start id=" + session.id() + " tiers=" + session.tiers());
        return null;
    }

    /** 用户点「立即关闭」。 */
    public void stop() {
        session.end(LabSession.EndReason.USER_OFF);
        exec.cancelAll("session_end");     // 立刻取消在跑的和排队的，不等下一个 tick（tick 线程可能正卡在网络调用里）
    }

    /** 彻底关闭（线程退出）。返回线程是否都退出了。 */
    public boolean close() {
        return exec.shutdown();
    }

    /** 会话已结束、收尾（最终 status、待写结果）都做完了。 */
    public boolean isFinished() {
        return !session.isActive() && endedHandled && outCount.get() == 0 && exec.isIdle() && (finalStatusDone || finalStatusTries >= MAX_WRITE_TRIES);
    }

    /** 建议的下次轮询间隔（毫秒）。 */
    public long pollDelayMs() {
        long now = clock.elapsedMs();
        long wait = Math.max(backoffUntilMs, notFoundUntilMs) - now;
        if (wait > 0) return wait;
        if (pendingWrites() > 0 && !writeFailing) return 1000;       // 有结果等着写：1 秒后再来（写本身还受 1 秒间隔和退避约束）
        if (!exec.isIdle()) return POLL_BUSY_MS;
        if (now - lastCmdMs < RECENT_WINDOW_MS) return POLL_RECENT_MS;
        return POLL_IDLE_MS;
    }

    /** 阻塞循环：直到会话结束并收尾完。给真机的前台服务用（测试用 tick）。 */
    public void runUntilFinished(LabSleeper sleeper) throws InterruptedException {
        while (!isFinished()) {
            tick();
            if (isFinished()) break;
            long left = pollDelayMs();
            if (exec.isIdle() && pendingWrites() == 0) {      // 没有动作在跑、没有结果等着写：整段一次睡完
                sleeper.sleep(left);
                continue;
            }
            while (left > 0 && !isFinished()) {
                long slice = Math.min(left, 1000L);
                sleeper.sleep(slice);
                left -= slice;
                if (pendingWrites() > 0) flushOutbox();     // 执行器线程只入队：结果由这条线程在 1 秒内写出，不等整个轮询周期
            }
        }
    }

    // ------------------------------------------------------------------ 一个周期

    public void tick() {
        if (!session.isActive()) {
            handleEnded();
            return;
        }
        if (exec.isStuck()) {
            session.end(LabSession.EndReason.ENGINE_STUCK);
            handleEnded();
            return;
        }
        long now = clock.elapsedMs();
        if (now - lastRepoCheckMs >= REPO_RECHECK_MS) {
            lastRepoCheckMs = now;
            GithubChannel.RepoCheck rc = ch.checkRepo();
            if (!rc.ok) {
                if ("unauthorized".equals(rc.code)) session.end(LabSession.EndReason.TOKEN_INVALID);
                else if ("not_private".equals(rc.code) || "name_mismatch".equals(rc.code) || "not_found".equals(rc.code)) session.end(LabSession.EndReason.REPO_GONE);
                if (!session.isActive()) {
                    handleEnded();
                    return;
                }
            }
        }
        flushOutbox();
        if (!session.isActive()) {
            handleEnded();
            return;
        }
        if (now >= Math.max(backoffUntilMs, notFoundUntilMs)) {
            try {
                GithubChannel.Poll p = ch.poll();
                errStreak = 0;
                rateStreak = 0;
                if (p.ignored >= FLOOD_IGNORED) lastError = "queue_flood";
                for (GithubChannel.Inbound in : p.files) {
                    handle(in.name, in.data);
                    if (!session.isActive() || offRequested) break;      // lab.off 之后同一批里的命令不再处理（也不进引擎）
                }
                flushOutbox();
            } catch (GithubApi.ApiException e) {
                onApiError(e);
            }
        }
        if (!session.isActive()) {
            handleEnded();
            return;
        }
        if (offRequested) {
            flushOutbox();
            session.end(LabSession.EndReason.REMOTE);
            handleEnded();
            return;
        }
        writeStatus(false);
    }

    private void onApiError(GithubApi.ApiException e) {
        long now = clock.elapsedMs();
        lastError = e.kind.name().toLowerCase(java.util.Locale.ROOT);
        log.log("poll error kind=" + e.kind + " status=" + e.status);
        switch (e.kind) {
            case UNAUTHORIZED:
                session.end(LabSession.EndReason.TOKEN_INVALID);
                break;
            case RATE_LIMITED:
                backoffUntilMs = now + Math.max(1, e.retryAfterSec) * 1000L;
                if (++rateStreak >= 5) session.end(LabSession.EndReason.RATE_LIMITED);
                break;
            case NOT_FOUND:
                notFoundUntilMs = now + POLL_NOT_FOUND_MS;
                break;
            default:
                errStreak++;
                backoffUntilMs = now + Math.min(120000L, 5000L << Math.min(errStreak - 1, 5));
        }
    }

    // ------------------------------------------------------------------ 命令

    private void handle(String name, byte[] data) {
        if (offRequested) return;
        CommandVerifier.Verdict v = verifier.verify(name, data);
        if (!v.ok()) {
            CommandVerifier.Reject r = v.reject;
            lastError = r.code;
            log.log("reject stage=" + r.stage + " code=" + r.code + " write=" + r.write);
            if (r.write) {
                ResultEnvelope.Builder b = builder().forReject(r).times(clock.wallSec(), 0, clock.wallSec());
                device(b);
                addResult(b);
            }
            return;
        }
        lastCmdMs = clock.elapsedMs();
        CommandVerifier.Command c = v.command;
        String a = c.spec.name;
        long now = clock.wallSec();
        if ("lab.ping".equals(a)) {
            ResultEnvelope.Builder b = base(c).state("done").code("ok").times(now, now, now).metric("pong", true).metric("queued", exec.queued());
            device(b);
            addResult(b);
        } else if ("lab.selftest".equals(a)) {
            SelfTest.Report rep = SelfTest.run();
            ResultEnvelope.Builder b = base(c).times(now, now, now).metric("rejected", rep.rejectedAsExpected).metric("expected", SelfTest.FIXTURES)
                    .metric("baseline", rep.baselineAccepted);
            if (rep.passed()) b.state("done").code("ok");
            else b.state("failed").code("selftest_failed");
            device(b);
            addResult(b);
        } else if ("lab.off".equals(a)) {
            ResultEnvelope.Builder b = base(c).state("done").code("ok").times(now, now, now);
            device(b);
            addResult(b);
            offRequested = true;
        } else if ("cancel".equals(a)) {
            Executor.CancelResult r = exec.cancel(c.params.getStr("target"), "user_cancel");
            ResultEnvelope.Builder b = base(c).times(now, now, now).metric("found", r != Executor.CancelResult.NOT_FOUND)
                    .metric("where", r == Executor.CancelResult.QUEUED_REMOVED ? "queued" : r == Executor.CancelResult.RUNNING_REQUESTED ? "running" : "none");
            if (r == Executor.CancelResult.NOT_FOUND) b.state("failed").code("not_found");
            else b.state("done").code("ok");
            device(b);
            addResult(b);
        } else if (exec.isStuck()) {
            ResultEnvelope.Builder b = base(c).state("failed").code("engine_stuck").times(now, now, now);
            device(b);
            addResult(b);
        } else if (!exec.submit(c)) {
            ResultEnvelope.Builder b = base(c).state("rejected").code("queue_full").times(now, now, now);
            device(b);
            addResult(b);
        }
    }

    private ResultEnvelope.Builder builder() {
        return new ResultEnvelope.Builder(key, red);
    }

    private ResultEnvelope.Builder base(CommandVerifier.Command c) {
        return builder().id(c.id).action(c.spec.name).session(c.session).nonce(c.nonce);
    }

    private void device(ResultEnvelope.Builder b) {
        EngineLink.Device d = null;
        try {
            d = link.device();
        } catch (RuntimeException e) {
            // 没有设备摘要也照样回结果
        }
        if (d != null) b.device(d.batteryPct, d.tempC10, d.thermal, d.screen);
    }

    // ------------------------------------------------------------------ 执行器回调

    private void onStarted(Executor.Job job) {
        final String id = job.cmd.id;
        final String sess = job.cmd.session;
        final long wall = job.startedWallSec;
        addPending(new Pending() {
            @Override
            public void write() throws GithubApi.ApiException {
                Map<String, Object> m = new LinkedHashMap<String, Object>();
                m.put("v", Integer.valueOf(1));
                m.put("id", id);
                m.put("session", sess);
                m.put("started", Integer.valueOf((int) wall));
                ch.putClaim(id, Canon.canonical(m));
            }

            @Override
            public String what() {
                return "claim " + id;
            }

            @Override
            public boolean isResult() {
                return false;
            }
        });
    }

    private void onFinished(Executor.Job job, Executor.Outcome o) {
        if (ActionRegistry.T2.equals(job.cmd.spec.tier)) session.addHeavyMs(o.ranMs);
        ResultEnvelope.Builder b = base(job.cmd).state(o.state).code(o.code).detail(o.detail)
                .times(job.queuedWallSec, o.startedWallSec, o.finishedWallSec).digestText(o.digestText);
        device(b);
        try {
            for (Map.Entry<String, Object> e : o.metrics.entrySet()) {
                Object v = e.getValue();
                if (v instanceof Integer) b.metric(e.getKey(), ((Integer) v).intValue());
                else if (v instanceof Boolean) b.metric(e.getKey(), ((Boolean) v).booleanValue());
                else if (v instanceof String) b.metric(e.getKey(), (String) v);
                else throw new IllegalArgumentException("metrics 类型不对");
            }
            addResult(b);
        } catch (IllegalArgumentException | IllegalStateException e) {
            // 引擎给的 metrics 不合格：只回一个失败结果，不带任何引擎文字
            ResultEnvelope.Builder f = base(job.cmd).state("failed").code("bad_result")
                    .times(job.queuedWallSec, o.startedWallSec, o.finishedWallSec);
            device(f);
            addResult(f);
        }
    }

    // ------------------------------------------------------------------ 写出

    private void addResult(ResultEnvelope.Builder b) {
        final ResultEnvelope.Built built;
        try {
            built = b.build();
        } catch (IllegalArgumentException | IllegalStateException e) {
            droppedWrites.incrementAndGet();
            log.log("result build failed " + e.getClass().getSimpleName());
            return;
        }
        addPending(new Pending() {
            @Override
            public void write() throws GithubApi.ApiException {
                ch.putResult(built);
                writtenResults++;
            }

            @Override
            public String what() {
                return "result " + built.id;
            }

            @Override
            public boolean isResult() {
                return true;
            }
        });
    }

    /** 只入队，不写：可以被执行器的工作线程 / 看门狗线程安全调用（不做网络 IO、不等 outLock 里的写）。 */
    private void addPending(Pending p) {
        incoming.add(p);
        outCount.incrementAndGet();
    }

    /** 按顺序写，遇到网络类错误就停（保持先后顺序），下个 tick 再来。 */
    private void flushOutbox() {
        synchronized (outLock) {
            long now = clock.elapsedMs();
            for (Pending q; (q = incoming.poll()) != null; ) outbox.addLast(q);
            if (now < writeBackoffUntilMs) return;
            while (!outbox.isEmpty()) {
                Pending p = outbox.peekFirst();
                try {
                    p.write();
                    writeFailing = false;
                    outbox.removeFirst();
                    outCount.decrementAndGet();
                    tries.remove(p);
                } catch (GithubApi.ApiException e) {
                    writeFailing = true;
                    lastError = e.kind.name().toLowerCase(java.util.Locale.ROOT);
                    log.log("write failed " + p.what() + " kind=" + e.kind + " status=" + e.status);
                    if (e.kind == GithubApi.Kind.UNAUTHORIZED) {
                        // 令牌没了，再写也是白写：结束会话，待写的全部放弃（云端看不到这些结果，会按超时处理）
                        session.end(LabSession.EndReason.TOKEN_INVALID);
                        droppedWrites.addAndGet(outbox.size());
                        outCount.addAndGet(-outbox.size());
                        outbox.clear();
                        tries.clear();
                        return;
                    }
                    if (e.kind == GithubApi.Kind.RATE_LIMITED) {
                        writeBackoffUntilMs = now + Math.max(1, e.retryAfterSec) * 1000L;
                        return;
                    }
                    Integer n = tries.get(p);
                    int k = n == null ? 1 : n + 1;
                    tries.put(p, Integer.valueOf(k));
                    boolean permanent = e.kind == GithubApi.Kind.CONFLICT && e.getMessage() != null && e.getMessage().contains("exists_different");
                    if (permanent || k >= MAX_WRITE_TRIES) {
                        outbox.removeFirst();
                        outCount.decrementAndGet();
                        tries.remove(p);
                        droppedWrites.incrementAndGet();
                        if (p.isResult() && e.getMessage() != null && e.getMessage().contains("exists_different_all")) {
                            // 结果路径（含 .r1/.r2）全被别人占了：有人在往 res 分支写东西，结束会话，让用户查仓库
                            lastError = "write_blocked";
                            session.end(LabSession.EndReason.WRITE_BLOCKED);
                        }
                        continue;
                    }
                    return;
                }
            }
            writeFailing = false;      // 队列写空了
        }
    }

    // ------------------------------------------------------------------ status / 收尾

    private String statusKey() {
        return session.id() + "|" + session.isActive() + "|" + exec.runningId() + "|" + exec.queued() + "|" + verifier.badCmds() + "|" + lastError;
    }

    private void writeStatus(boolean force) {
        long now = clock.elapsedMs();
        String key2 = statusKey();
        boolean changed = !key2.equals(lastStatusKey);
        if (!force) {
            if (changed && now - lastStatusMs < STATUS_MIN_GAP_MS) return;
            if (!changed && now - lastStatusMs < STATUS_IDLE_MS) return;
        }
        if (putStatus()) {
            lastStatusMs = now;
            lastStatusKey = key2;
        }
    }

    private boolean putStatus() {
        boolean on = session.isActive();
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("v", Integer.valueOf(1));
        m.put("lab", on ? "on" : "off");
        m.put("session", session.id() == null ? "" : session.id());
        m.put("expires_at", Integer.valueOf((int) (on ? session.expiresAtWallSec() : 0)));
        List<Object> tiers = new ArrayList<Object>(session.tiers());
        Collections.sort(tiers, new java.util.Comparator<Object>() {
            @Override
            public int compare(Object a, Object b) {
                return ((String) a).compareTo((String) b);
            }
        });
        m.put("tiers", tiers);
        m.put("phone_time", Integer.valueOf((int) clock.wallSec()));
        String run = exec.runningId();
        m.put("busy", Boolean.valueOf(run != null));
        m.put("running", run == null ? "" : run);
        m.put("queued", Integer.valueOf(exec.queued()));
        m.put("bad_cmds", Integer.valueOf(verifier.badCmds()));
        m.put("last_error", asciiCode(lastError));
        LabSession.EndReason er = session.endReason();
        m.put("end_reason", on || er == null ? "" : er.code);
        try {
            ch.putStatus(Canon.canonical(m));
            return true;
        } catch (GithubApi.ApiException e) {
            log.log("status write failed kind=" + e.kind + " status=" + e.status);
            if (e.kind == GithubApi.Kind.UNAUTHORIZED) session.end(LabSession.EndReason.TOKEN_INVALID);
            return false;
        }
    }

    private static String asciiCode(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length() && sb.length() < 32; i++) {
            char c = s.charAt(i);
            sb.append(c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '_' || c == '.' || c == ':' || c == '-' ? c : '_');
        }
        return sb.toString();
    }

    private void handleEnded() {
        if (!endedHandled) {
            endedHandled = true;
            LabSession.EndReason er = session.endReason();
            log.log("session ended reason=" + (er == null ? "?" : er.code));
            exec.cancelAll("session_end");
        }
        flushOutbox();
        if (!finalStatusDone && finalStatusTries < MAX_WRITE_TRIES && exec.isIdle()) {
            finalStatusTries++;
            if (putStatus()) finalStatusDone = true;
        }
    }
}
