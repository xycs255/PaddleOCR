package com.xycs.vmbench.lab;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;

/**
 * 注意：超时与卡死判断用 System.nanoTime（JVM 单调时钟）。Android 上它在设备深度休眠时可能不走；
 * 实验室运行期间 :lab 前台服务持有 WakeLock（LabHold），所以不影响，但不要拿它给跨休眠的长时间计时（会话计时走注入的 LabClock.elapsedMs）。
 *
 * 动作执行器：一个工作线程按先进先出执行，一个看门狗线程盯超时，互斥组由它兼做校验器的闸门（Gate）。
 *
 * - 单工作线程：任何时刻最多一个动作在引擎里跑；队列最多 {@link CommandVerifier#MAX_QUEUE} 条（不含正在跑的）；
 * - 互斥：同一互斥组（动作表里的 vm / gpu / root）正在跑或已排队时，新命令在校验第 12 步被拒（busy）；
 *   引擎侧自己占着某组（比如用户在界面手点了开机）也算 busy；组为 none 的动作不互斥，排队即可；
 * - 取消是协作式的：置位 Cancel、调 link.cancel；引擎不理会也没关系，看门狗在宽限时间后强行把这条命令结掉，
 *   并把执行器标成「卡死」，由上层结束会话（engine_stuck）。工作线程如果后来自己返回了，卡死标记解除，结果作废；
 * - 每条命令恰好一个结果（结掉用 CAS 保证）：done/failed 来自引擎，timeout/cancelled 来自看门狗或取消，
 *   engine_died 来自 EngineDiedException（队列里的下一条照常执行），expired 是排队期间命令自己过期了；
 * - 有活（运行中或队列非空）时持有 LabHold，空闲或关闭时释放，次数一一对应。
 * 回调（Listener）在工作线程 / 看门狗线程 / 调用 cancel、shutdown 的线程里被调用，不持有执行器的锁。
 */
public final class Executor implements CommandVerifier.Gate {
    public static final class Job {
        public final CommandVerifier.Command cmd;
        public final long queuedWallSec;
        final EngineLink.Cancel cancel = new EngineLink.Cancel();
        volatile long startNs, deadlineNs, cancelAtNs;
        volatile long startedWallSec;
        volatile boolean finished;
        volatile boolean running;
        volatile String cancelWhy;

        Job(CommandVerifier.Command cmd, long queuedWallSec) {
            this.cmd = cmd;
            this.queuedWallSec = queuedWallSec;
        }

        public String id() {
            return cmd.id;
        }
    }

    /** 一条命令的最终结果。state 取值同 ResultEnvelope.STATES 的子集。 */
    public static final class Outcome {
        public final String state, code, detail;
        public final Map<String, Object> metrics;
        public final String digestText;
        public final long startedWallSec, finishedWallSec;
        /** 实际占用引擎的毫秒数（排队不算）；没跑过为 0。 */
        public final long ranMs;

        Outcome(String state, String code, String detail, Map<String, Object> metrics, String digestText, long started, long finished, long ranMs) {
            this.state = state;
            this.code = code;
            this.detail = detail == null ? "" : detail;
            this.metrics = metrics == null ? Collections.<String, Object>emptyMap() : metrics;
            this.digestText = digestText;
            this.startedWallSec = started;
            this.finishedWallSec = finished;
            this.ranMs = ranMs;
        }
    }

    public interface Listener {
        /** 命令离开队列、即将交给引擎（写「已领取」标记用）。 */
        void started(Job job);

        void finished(Job job, Outcome outcome);
    }

    public interface TimeoutPolicy {
        long timeoutMs(ActionSpec spec);
    }

    public static final TimeoutPolicy SPEC_TIMEOUTS = new TimeoutPolicy() {
        @Override
        public long timeoutMs(ActionSpec spec) {
            return spec.timeoutS * 1000L;
        }
    };

    public enum CancelResult { NOT_FOUND, QUEUED_REMOVED, RUNNING_REQUESTED }

    private final EngineLink link;
    private final LabClock clock;
    private final Listener listener;
    private final TimeoutPolicy policy;
    private final long graceMs;
    private final long watchMs;
    private final LabHold hold;
    private final LabLog log;
    private final Object lock = new Object();
    private final LinkedList<Job> queue = new LinkedList<Job>();
    private Job running;
    private boolean closed, held, stuck;
    private Thread worker, watchdog;
    private final String tag;
    private static int seq;

    public Executor(EngineLink link, LabClock clock, Listener listener, TimeoutPolicy policy, long graceMs, LabHold hold, LabLog log) {
        this(link, clock, listener, policy, graceMs, 10, hold, log);
    }

    public Executor(EngineLink link, LabClock clock, Listener listener, TimeoutPolicy policy, long graceMs, long watchMs, LabHold hold, LabLog log) {
        this.link = link;
        this.clock = clock;
        this.listener = listener;
        this.policy = policy;
        this.graceMs = graceMs;
        this.watchMs = Math.max(1, watchMs);
        this.hold = hold == null ? LabHold.NONE : hold;
        this.log = log == null ? LabLog.NONE : log;
        int n;
        synchronized (Executor.class) {
            n = ++seq;
        }
        this.tag = "lab-" + n;
        worker = new Thread(new Runnable() {
            @Override
            public void run() {
                workLoop();
            }
        }, tag + "-worker");
        watchdog = new Thread(new Runnable() {
            @Override
            public void run() {
                watchLoop();
            }
        }, tag + "-watchdog");
        worker.setDaemon(true);
        watchdog.setDaemon(true);
        worker.start();
        watchdog.start();
    }

    // ------------------------------------------------------------------ Gate

    @Override
    public int queued() {
        synchronized (lock) {
            return queue.size();
        }
    }

    @Override
    public boolean foreground() {
        return link.foreground();
    }

    @Override
    public String mutexBusy(String group) {
        synchronized (lock) {
            if (running != null && !running.finished && group.equals(running.cmd.spec.mutex)) return group + "_busy";
            for (Job j : queue) if (group.equals(j.cmd.spec.mutex)) return group + "_queued";
        }
        String ui = link.mutexBusy(group);
        return ui;
    }

    // ------------------------------------------------------------------ 提交 / 取消

    /** 入队。队列满、已关闭、卡死时返回 false（上层写 rejected 结果）。 */
    public boolean submit(CommandVerifier.Command cmd) {
        Job j = new Job(cmd, clock.wallSec());
        synchronized (lock) {
            if (closed || stuck || queue.size() >= CommandVerifier.MAX_QUEUE) return false;
            queue.addLast(j);
            if (!held) {
                held = true;
                hold.acquire();
            }
            lock.notifyAll();
        }
        return true;
    }

    public CancelResult cancel(String id, String why) {
        Job found = null;
        boolean removed = false;
        synchronized (lock) {
            for (Iterator<Job> it = queue.iterator(); it.hasNext();) {
                Job j = it.next();
                if (j.cmd.id.equals(id)) {
                    it.remove();
                    found = j;
                    removed = true;
                    break;
                }
            }
            if (found == null && running != null && running.cmd.id.equals(id) && !running.finished) found = running;
            if (found == null) return CancelResult.NOT_FOUND;
            if (removed) {
                maybeRelease();
            }
        }
        if (removed) {
            finish(found, new Outcome("cancelled", "cancelled_queued", "", null, null, 0, clock.wallSec(), 0));
            return CancelResult.QUEUED_REMOVED;
        }
        requestCancel(found, why);
        return CancelResult.RUNNING_REQUESTED;
    }

    /** 会话结束：排队的全部作废（cancelled / session_end），正在跑的请求取消。不关闭执行器。 */
    public void cancelAll(String why) {
        List<Job> drop;
        Job run;
        synchronized (lock) {
            drop = new ArrayList<Job>(queue);
            queue.clear();
            run = running;
            maybeRelease();
        }
        for (Job j : drop) finish(j, new Outcome("cancelled", why, "", null, null, 0, clock.wallSec(), 0));
        if (run != null && !run.finished) requestCancel(run, why);
    }

    private void requestCancel(Job j, String why) {
        synchronized (lock) {
            if (j.cancelWhy != null) return;
            j.cancelWhy = why;
            j.cancelAtNs = System.nanoTime();
        }
        j.cancel.request(why);
        try {
            link.cancel(j.cmd.id);
        } catch (RuntimeException e) {
            log.log("link.cancel threw " + e.getClass().getSimpleName());
        }
    }

    public boolean isStuck() {
        synchronized (lock) {
            return stuck;
        }
    }

    public boolean isIdle() {
        synchronized (lock) {
            return queue.isEmpty() && (running == null || running.finished);
        }
    }

    public String runningId() {
        synchronized (lock) {
            return running == null || running.finished ? null : running.cmd.id;
        }
    }

    /** 排队的命令 id（先后顺序）。 */
    public List<String> queuedIds() {
        synchronized (lock) {
            List<String> l = new ArrayList<String>();
            for (Job j : queue) l.add(j.cmd.id);
            return l;
        }
    }

    /** 终止：作废队列、取消在跑的、等线程退出（最多 2 倍宽限 + 1 秒）。返回两条线程是否都退出了。 */
    public boolean shutdown() {
        cancelAll("session_end");
        synchronized (lock) {
            closed = true;
            lock.notifyAll();
        }
        long until = System.nanoTime() + (2 * graceMs + 1000) * 1000000L;
        join(worker, until);
        join(watchdog, until);
        if (worker.isAlive()) worker.interrupt();
        join(worker, System.nanoTime() + 500 * 1000000L);
        synchronized (lock) {
            maybeRelease();
        }
        return !worker.isAlive() && !watchdog.isAlive();
    }

    private static void join(Thread t, long untilNs) {
        try {
            long ms = Math.max(1, (untilNs - System.nanoTime()) / 1000000L);
            t.join(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 持锁调用：没活了就放掉持有器。 */
    private void maybeRelease() {
        if (held && queue.isEmpty() && (running == null || running.finished)) {
            held = false;
            hold.release();
        }
    }

    // ------------------------------------------------------------------ 结果只出一次

    private void finish(Job j, Outcome o) {
        synchronized (lock) {
            if (j.finished) return;
            j.finished = true;
        }
        try {
            listener.finished(j, o);
        } catch (RuntimeException e) {
            log.log("listener.finished threw " + e.getClass().getSimpleName());
        }
    }

    // ------------------------------------------------------------------ 工作线程

    private void workLoop() {
        while (true) {
            Job j;
            synchronized (lock) {
                while (queue.isEmpty() && !closed) {
                    try {
                        lock.wait();
                    } catch (InterruptedException e) {
                        if (closed) return;
                    }
                }
                if (queue.isEmpty()) return;      // closed 且没活了
                j = queue.removeFirst();
                running = j;
            }
            runOne(j);
            synchronized (lock) {
                running = null;
                if (stuck) {
                    stuck = false;                // 卡住的引擎终于返回了
                    log.log("executor recovered id=" + j.cmd.id);
                }
                maybeRelease();
            }
        }
    }

    private void runOne(Job j) {
        long wall = clock.wallSec();
        if (wall > j.cmd.expires) {
            finish(j, new Outcome("expired", "expired_in_queue", "", null, null, 0, wall, 0));
            return;
        }
        if (j.cancel.isCancelled()) {
            finish(j, new Outcome("cancelled", String.valueOf(j.cancel.reason()), "", null, null, 0, wall, 0));
            return;
        }
        j.startedWallSec = wall;
        try {
            listener.started(j);       // 先通知（只入队，不做网络 IO），再开始计时：超时预算不被回调吃掉
        } catch (RuntimeException e) {
            log.log("listener.started threw " + e.getClass().getSimpleName());
        }
        j.startNs = System.nanoTime();
        j.deadlineNs = j.startNs + policy.timeoutMs(j.cmd.spec) * 1000000L;
        j.running = true;
        Outcome o;
        try {
            EngineLink.Result r = link.run(new EngineLink.Request(j.cmd.id, j.cmd.spec, j.cmd.params), j.cancel);
            o = fromEngine(j, r);
        } catch (EngineDiedException e) {
            o = out(j, "engine_died", "engine_died", "", null, null);
        } catch (InterruptedException e) {
            o = out(j, cancelledState(j), j.cancelWhy == null ? "interrupted" : j.cancelWhy, "", null, null);
        } catch (RuntimeException e) {
            o = out(j, "failed", "engine_error", e.getClass().getSimpleName(), null, null);
        } finally {
            j.running = false;
        }
        finish(j, o);
    }

    private static String cancelledState(Job j) {
        return "timeout".equals(j.cancelWhy) ? "timeout" : "cancelled";
    }

    private Outcome fromEngine(Job j, EngineLink.Result r) {
        String st = r == null ? "failed" : r.state;
        String why = j.cancelWhy;
        if (why != null && !"done".equals(st)) {
            // 取消请求之后引擎返回了：超时算 timeout，其他（用户 / 会话结束）算 cancelled
            return out(j, cancelledState(j), why, r == null ? "" : r.detail, r == null ? null : r.metrics, r == null ? null : r.digestText);
        }
        if (!"done".equals(st) && !"failed".equals(st) && !"cancelled".equals(st)) st = "failed";
        return out(j, st, r.code, r.detail, r.metrics, r.digestText);
    }

    private Outcome out(Job j, String state, String code, String detail, Map<String, Object> metrics, String digest) {
        long ran = j.startNs == 0 ? 0 : (System.nanoTime() - j.startNs) / 1000000L;
        Map<String, Object> m = metrics == null ? null : new LinkedHashMap<String, Object>(metrics);
        // 引擎给的 code 不合格式（大写 / 过长 / 带空白）：换成 bad_result，不然结果构造会抛异常、整条结果被丢，助手只看到超时
        String c = code == null || code.isEmpty() ? "error" : ResultEnvelope.CODE_RE.matcher(code).matches() ? code : "bad_result";
        return new Outcome(state, c, detail, m, digest, j.startedWallSec, clock.wallSec(), ran);
    }

    // ------------------------------------------------------------------ 看门狗

    private void watchLoop() {
        while (true) {
            synchronized (lock) {
                if (closed && queue.isEmpty() && (running == null || running.finished)) return;
            }
            try {
                Thread.sleep(watchMs);
            } catch (InterruptedException e) {
                // 继续看着
            }
            Job j;
            synchronized (lock) {
                j = running;
            }
            if (j == null || j.finished || !j.running) continue;
            long now = System.nanoTime();
            if (j.cancelWhy == null && now > j.deadlineNs) {
                log.log("timeout id=" + j.cmd.id + " action=" + j.cmd.spec.name);
                requestCancel(j, "timeout");
            } else if (j.cancelWhy != null && now > j.cancelAtNs + graceMs * 1000000L) {
                forceFinish(j);
            }
        }
    }

    /** 引擎对取消没反应：先把命令结掉，并标成卡死，打断工作线程。 */
    private void forceFinish(Job j) {
        synchronized (lock) {
            if (j.finished) return;
            stuck = true;
        }
        String why = j.cancelWhy;
        long ran = (System.nanoTime() - j.startNs) / 1000000L;
        log.log("engine stuck id=" + j.cmd.id + " why=" + why);
        finish(j, new Outcome("timeout".equals(why) ? "timeout" : "cancelled", why + "_stuck", "", null, null, j.startedWallSec, clock.wallSec(), ran));
        synchronized (lock) {
            if (running == j) worker.interrupt();       // 工作线程已经去干别的了就别打扰它
        }
    }
}
