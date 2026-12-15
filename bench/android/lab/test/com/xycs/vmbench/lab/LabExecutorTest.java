package com.xycs.vmbench.lab;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

/**
 * Executor 的单元测试（FakeEngineLink + 真线程，毫秒级时长）：
 * 先进先出与单工作线程、队列上限、互斥组（含引擎侧占用）、超时（协作 / 不理会）、取消（排队 / 在跑 / 不存在）、
 * 引擎死亡后队列继续、运行时异常、排队期间命令过期、会话结束作废队列、关闭后线程退出、LabHold 次数对应、
 * 每条命令恰好一个结果（随机压力）、回调抛异常不弄死工作线程。
 */
public final class LabExecutorTest {
    static final LabTestKit t = new LabTestKit("LabExecutorTest");
    static int seq;

    static final class Rec implements Executor.Listener {
        final List<String> started = new CopyOnWriteArrayList<String>();
        final Map<String, List<Executor.Outcome>> out = new HashMap<String, List<Executor.Outcome>>();
        final List<String> order = new CopyOnWriteArrayList<String>();
        volatile boolean throwOnFinish;

        @Override
        public void started(Executor.Job job) {
            started.add(job.id());
        }

        @Override
        public synchronized void finished(Executor.Job job, Executor.Outcome o) {
            List<Executor.Outcome> l = out.get(job.id());
            if (l == null) {
                l = new ArrayList<Executor.Outcome>();
                out.put(job.id(), l);
            }
            l.add(o);
            order.add(job.id());
            if (throwOnFinish) throw new IllegalStateException("listener boom");
        }

        synchronized Executor.Outcome one(String id) {
            List<Executor.Outcome> l = out.get(id);
            return l == null || l.size() != 1 ? null : l.get(0);
        }

        synchronized int count(String id) {
            List<Executor.Outcome> l = out.get(id);
            return l == null ? 0 : l.size();
        }

        boolean await(String id, long ms) throws InterruptedException {
            long end = System.nanoTime() + ms * 1000000L;
            while (System.nanoTime() < end) {
                if (count(id) > 0) return true;
                Thread.sleep(2);
            }
            return false;
        }
    }

    static CommandVerifier.Command cmd(String action, long expires, Object... kv) {
        ActionSpec spec = ActionRegistry.get(action);
        Map<String, Object> raw = new LinkedHashMap<String, Object>();
        for (int i = 0; i + 1 < kv.length; i += 2) raw.put((String) kv[i], kv[i + 1]);
        String id = String.format("20261215T031500Z-%06x", ++seq);
        try {
            return new CommandVerifier.Command(id, String.format("%032x", seq), "s-000001", "k1", spec, Params.validate(spec, raw), 1800000000L, expires);
        } catch (Params.Bad e) {
            throw new IllegalStateException(e.detail);
        }
    }

    static CommandVerifier.Command cmd(String action) {
        return cmd(action, 1800000600L);
    }

    static Executor.TimeoutPolicy ms(final long dflt) {
        return new Executor.TimeoutPolicy() {
            @Override
            public long timeoutMs(ActionSpec spec) {
                return dflt;
            }
        };
    }

    static boolean waitIdle(Executor ex, long ms) throws InterruptedException {
        long end = System.nanoTime() + ms * 1000000L;
        while (System.nanoTime() < end) {
            if (ex.isIdle()) return true;
            Thread.sleep(2);
        }
        return false;
    }

    public static void main(String[] args) throws Exception {
        int before = LabNetKit.threadsNamed("lab-");
        fifoAndSingleWorker();
        queueLimit();
        mutex();
        timeouts();
        stubbornTimeout();
        cancels();
        engineDeath();
        expiryInQueue();
        cancelAllAndShutdown();
        listenerThrows();
        stress();
        Thread.sleep(50);
        t.eq("全部测试结束后没有残留的 lab- 线程", before, LabNetKit.threadsNamed("lab-"));
        t.done();
    }

    static void fifoAndSingleWorker() throws Exception {
        FakeEngineLink link = new FakeEngineLink();
        Rec rec = new Rec();
        LabNetKit.CountingHold hold = new LabNetKit.CountingHold();
        AssistantSim.SimClock clk = new AssistantSim.SimClock();
        Executor ex = new Executor(link, clk, rec, ms(5000), 200, hold, LabLog.NONE);
        List<String> ids = new ArrayList<String>();
        link.on("history.list").dur(15).metric("n", Integer.valueOf(3)).digest("摘要 abc");
        for (int i = 0; i < 6; i++) {
            CommandVerifier.Command c = cmd("history.list", 1800000600L, "n", Integer.valueOf(5 + i));
            ids.add(c.id);
            t.check("入队 " + i, ex.submit(c));
        }
        for (String id : ids) t.check("结果 " + id, rec.await(id, 3000));
        t.eq("先进先出", ids, new ArrayList<String>(rec.order));
        t.eq("引擎调用顺序同提交顺序", 6, link.calls.size());
        t.eq("最大并发恒为 1", 1, link.maxConcurrent.get());
        Executor.Outcome o = rec.one(ids.get(0));
        t.eq("state", "done", o.state);
        t.eq("code", "ok", o.code);
        t.eq("metrics 原样", Integer.valueOf(3), o.metrics.get("n"));
        t.eq("digest 原样", "摘要 abc", o.digestText);
        t.check("started 在 finished 之前被回调", rec.started.size() == 6);
        t.eq("参数类型化后原样传给引擎", "history.list {n=5}", link.reqs.get(0));
        t.check("空闲后释放 LabHold", waitIdle(ex, 1000));
        Thread.sleep(30);
        t.eq("hold 次数对应：acquire", hold.acquired, hold.released);
        t.check("至少 acquire 过 1 次", hold.acquired >= 1);
        t.check("关闭成功", ex.shutdown());
        t.eq("关闭后 hold 仍然对应", hold.acquired, hold.released);
        t.check("关闭后不再接收", !ex.submit(cmd("history.list")));
    }

    static void queueLimit() throws Exception {
        FakeEngineLink link = new FakeEngineLink();
        Rec rec = new Rec();
        AssistantSim.SimClock clk = new AssistantSim.SimClock();
        Executor ex = new Executor(link, clk, rec, ms(10000), 200, LabHold.NONE, LabLog.NONE);
        link.on("history.list").dur(400);
        CommandVerifier.Command first = cmd("history.list");
        t.check("第 1 个", ex.submit(first));
        long end = System.nanoTime() + 2000000000L;
        while (link.calls.isEmpty() && System.nanoTime() < end) Thread.sleep(2);
        t.eq("第 1 个已经在引擎里（不占队列）", 0, ex.queued());
        List<CommandVerifier.Command> rest = new ArrayList<CommandVerifier.Command>();
        for (int i = 0; i < CommandVerifier.MAX_QUEUE; i++) {
            CommandVerifier.Command c = cmd("history.list");
            rest.add(c);
            t.check("排队 " + i, ex.submit(c));
        }
        t.eq("队列满 8", CommandVerifier.MAX_QUEUE, ex.queued());
        t.check("第 9 个排队被拒", !ex.submit(cmd("history.list")));
        t.eq("Gate.queued 同步", CommandVerifier.MAX_QUEUE, ex.queued());
        t.eq("排队顺序", ids(rest), ex.queuedIds());
        // 取消第一个在跑的 + 全部排队的，别白等
        ex.cancelAll("session_end");
        t.check("全部结掉", rec.await(rest.get(7).id, 3000) && rec.await(first.id, 3000));
        t.eq("排队的被作废", "cancelled", rec.one(rest.get(0).id).state);
        t.eq("作废原因", "session_end", rec.one(rest.get(0).id).code);
        t.eq("在跑的被取消（协作式）", "cancelled", rec.one(first.id).state);
        t.eq("排队的没有交给引擎", 1, link.calls.size());
        t.check("关闭", ex.shutdown());
    }

    static List<String> ids(List<CommandVerifier.Command> l) {
        List<String> r = new ArrayList<String>();
        for (CommandVerifier.Command c : l) r.add(c.id);
        return r;
    }

    static void mutex() throws Exception {
        FakeEngineLink link = new FakeEngineLink();
        Rec rec = new Rec();
        AssistantSim.SimClock clk = new AssistantSim.SimClock();
        Executor ex = new Executor(link, clk, rec, ms(10000), 200, LabHold.NONE, LabLog.NONE);
        t.eq("空闲时 gpu 组不忙", null, ex.mutexBusy("gpu"));
        link.on("gpu.g0a").dur(300);
        link.on("vm.netdiag").dur(10);
        CommandVerifier.Command g = cmd("gpu.g0a");
        t.check("提交 gpu", ex.submit(g));
        long end = System.nanoTime() + 2000000000L;
        while (link.calls.isEmpty() && System.nanoTime() < end) Thread.sleep(2);
        t.eq("gpu 在跑 -> gpu_busy", "gpu_busy", ex.mutexBusy("gpu"));
        t.eq("vm 组不受影响", null, ex.mutexBusy("vm"));
        CommandVerifier.Command v = cmd("vm.netdiag");
        t.check("不同组可以排队", ex.submit(v));
        t.eq("vm 已排队 -> vm_queued", "vm_queued", ex.mutexBusy("vm"));
        t.check("gpu 结果", rec.await(g.id, 3000));
        t.check("vm 结果", rec.await(v.id, 3000));
        t.check("vm 在 gpu 之后执行（单工作线程）", rec.order.indexOf(g.id) < rec.order.indexOf(v.id));
        t.eq("都结束后不忙", null, ex.mutexBusy("gpu"));
        link.uiBusyGroup = "vm";
        t.eq("引擎侧（UI）占着 vm 组 -> vm_ui", "vm_ui", ex.mutexBusy("vm"));
        t.eq("其他组仍空闲", null, ex.mutexBusy("gpu"));
        link.uiBusyGroup = null;
        link.foreground = false;
        t.eq("foreground 透传 false", false, ex.foreground());
        link.foreground = true;
        t.eq("foreground 透传 true", true, ex.foreground());
        t.eq("最大并发 1", 1, link.maxConcurrent.get());
        t.check("关闭", ex.shutdown());
    }

    static void timeouts() throws Exception {
        FakeEngineLink link = new FakeEngineLink();
        Rec rec = new Rec();
        AssistantSim.SimClock clk = new AssistantSim.SimClock();
        Executor ex = new Executor(link, clk, rec, ms(150), 500, LabHold.NONE, LabLog.NONE);
        link.on("bench.m0").dur(5000);                     // 协作式：看到取消就返回
        CommandVerifier.Command a = cmd("bench.m0");
        CommandVerifier.Command b = cmd("history.list");
        link.on("history.list").dur(10);
        ex.submit(a);
        ex.submit(b);
        t.check("超时结果出现", rec.await(a.id, 3000));
        Executor.Outcome o = rec.one(a.id);
        t.eq("超时 state", "timeout", o.state);
        t.eq("超时 code", "timeout", o.code);
        t.eq("引擎收到取消", Arrays.asList(a.id), link.cancels);
        t.check("协作取消不算卡死", !ex.isStuck());
        t.check("队列里的下一条照常执行", rec.await(b.id, 3000));
        t.eq("下一条 done", "done", rec.one(b.id).state);
        t.check("占用时长大于 100ms", o.ranMs >= 100);
        t.check("关闭", ex.shutdown());
    }

    static void stubbornTimeout() throws Exception {
        FakeEngineLink link = new FakeEngineLink();
        Rec rec = new Rec();
        AssistantSim.SimClock clk = new AssistantSim.SimClock();
        Executor ex = new Executor(link, clk, rec, ms(100), 150, LabHold.NONE, LabLog.NONE);
        link.on("gpu.g0a").hang();                           // 不理会取消和中断
        link.on("history.list").dur(5);
        CommandVerifier.Command a = cmd("gpu.g0a");
        CommandVerifier.Command b = cmd("history.list");
        ex.submit(a);
        ex.submit(b);
        t.check("强制结掉后有结果", rec.await(a.id, 3000));
        t.eq("state timeout", "timeout", rec.one(a.id).state);
        t.eq("code timeout_stuck", "timeout_stuck", rec.one(a.id).code);
        t.check("标记卡死", ex.isStuck());
        t.check("卡死时不再接收新命令", !ex.submit(cmd("history.list")));
        t.check("队列里的命令不会越过卡住的引擎", rec.count(b.id) == 0);
        link.release();
        t.check("引擎终于返回后继续处理队列", rec.await(b.id, 3000));
        long end = System.nanoTime() + 2000000000L;
        while (ex.isStuck() && System.nanoTime() < end) Thread.sleep(2);
        t.check("卡死标记解除", !ex.isStuck());
        t.eq("被结掉的命令不会有第二个结果", 1, rec.count(a.id));
        t.check("关闭", ex.shutdown());
    }

    static void cancels() throws Exception {
        FakeEngineLink link = new FakeEngineLink();
        Rec rec = new Rec();
        LabNetKit.CountingHold hold = new LabNetKit.CountingHold();
        AssistantSim.SimClock clk = new AssistantSim.SimClock();
        Executor ex = new Executor(link, clk, rec, ms(10000), 500, hold, LabLog.NONE);
        link.on("gpu.g0a").dur(5000);
        link.on("history.list").dur(10);
        CommandVerifier.Command run = cmd("gpu.g0a");
        CommandVerifier.Command q1 = cmd("history.list");
        CommandVerifier.Command q2 = cmd("history.list");
        ex.submit(run);
        long end = System.nanoTime() + 2000000000L;
        while (link.calls.isEmpty() && System.nanoTime() < end) Thread.sleep(2);
        ex.submit(q1);
        ex.submit(q2);
        t.eq("取消不存在的", Executor.CancelResult.NOT_FOUND, ex.cancel("20261215T031500Z-ffffff", "user_cancel"));
        t.eq("取消排队的", Executor.CancelResult.QUEUED_REMOVED, ex.cancel(q1.id, "user_cancel"));
        t.eq("排队的被取消 state", "cancelled", rec.one(q1.id).state);
        t.eq("排队的被取消 code", "cancelled_queued", rec.one(q1.id).code);
        t.eq("取消在跑的", Executor.CancelResult.RUNNING_REQUESTED, ex.cancel(run.id, "user_cancel"));
        t.eq("重复取消仍是 RUNNING（幂等）", Executor.CancelResult.RUNNING_REQUESTED, ex.cancel(run.id, "user_cancel"));
        t.check("在跑的结果", rec.await(run.id, 3000));
        t.eq("在跑的被取消 state", "cancelled", rec.one(run.id).state);
        t.eq("在跑的被取消 code", "user_cancel", rec.one(run.id).code);
        t.eq("引擎只收到一次取消", 1, link.cancels.size());
        t.check("后面的 q2 照常执行", rec.await(q2.id, 3000));
        t.eq("q2 done", "done", rec.one(q2.id).state);
        t.eq("被取消的排队命令没进过引擎", 2, link.calls.size());
        t.eq("取消已结束的命令 -> NOT_FOUND", Executor.CancelResult.NOT_FOUND, ex.cancel(run.id, "user_cancel"));
        t.check("空闲", waitIdle(ex, 1000));
        Thread.sleep(30);
        t.eq("hold 对应", hold.acquired, hold.released);
        t.check("关闭", ex.shutdown());
    }

    static void engineDeath() throws Exception {
        FakeEngineLink link = new FakeEngineLink();
        Rec rec = new Rec();
        AssistantSim.SimClock clk = new AssistantSim.SimClock();
        Executor ex = new Executor(link, clk, rec, ms(5000), 200, LabHold.NONE, LabLog.NONE);
        link.on("engine.status").dies();
        link.on("history.list").dur(5);
        CommandVerifier.Command a = cmd("engine.status");
        CommandVerifier.Command b = cmd("history.list");
        CommandVerifier.Command c = cmd("engine.status");
        ex.submit(a);
        ex.submit(b);
        ex.submit(c);
        t.check("c 有结果", rec.await(c.id, 3000));
        t.eq("引擎死 -> engine_died", "engine_died", rec.one(a.id).state);
        t.eq("code engine_died", "engine_died", rec.one(a.id).code);
        t.eq("队列里的下一条照常 done", "done", rec.one(b.id).state);
        t.eq("引擎恢复后第三条 done", "done", rec.one(c.id).state);
        t.check("引擎死亡不算卡死", !ex.isStuck());
        // 运行时异常
        FakeEngineLink bad = new FakeEngineLink() {
            @Override
            public Result run(Request req, Cancel cancel) throws EngineDiedException, InterruptedException {
                throw new IllegalStateException("secret-looking text github_pat_SHOULDNOTLEAK0000000000");
            }
        };
        Rec rec2 = new Rec();
        Executor ex2 = new Executor(bad, clk, rec2, ms(5000), 200, LabHold.NONE, LabLog.NONE);
        CommandVerifier.Command d = cmd("engine.status");
        ex2.submit(d);
        t.check("异常也有结果", rec2.await(d.id, 3000));
        t.eq("异常 -> failed", "failed", rec2.one(d.id).state);
        t.eq("异常 code engine_error", "engine_error", rec2.one(d.id).code);
        t.eq("detail 只有异常类名", "IllegalStateException", rec2.one(d.id).detail);
        t.check("关闭 1", ex.shutdown());
        t.check("关闭 2", ex2.shutdown());
    }

    static void expiryInQueue() throws Exception {
        FakeEngineLink link = new FakeEngineLink();
        Rec rec = new Rec();
        AssistantSim.SimClock clk = new AssistantSim.SimClock();
        Executor ex = new Executor(link, clk, rec, ms(5000), 200, LabHold.NONE, LabLog.NONE);
        link.on("gpu.g0a").dur(150);
        link.on("history.list").dur(5);
        CommandVerifier.Command a = cmd("gpu.g0a");
        CommandVerifier.Command b = cmd("history.list", clk.wallSec() + 60);
        ex.submit(a);
        long end = System.nanoTime() + 2000000000L;
        while (link.calls.isEmpty() && System.nanoTime() < end) Thread.sleep(2);
        ex.submit(b);
        clk.advanceSec(120);                  // 排队期间 b 过期了
        t.check("b 有结果", rec.await(b.id, 3000));
        t.eq("过期 state", "expired", rec.one(b.id).state);
        t.eq("过期 code", "expired_in_queue", rec.one(b.id).code);
        t.eq("过期的没有进引擎", 1, link.calls.size());
        t.check("关闭", ex.shutdown());
    }

    static void cancelAllAndShutdown() throws Exception {
        FakeEngineLink link = new FakeEngineLink();
        Rec rec = new Rec();
        LabNetKit.CountingHold hold = new LabNetKit.CountingHold();
        AssistantSim.SimClock clk = new AssistantSim.SimClock();
        int before = LabNetKit.threadsNamed("lab-");
        Executor ex = new Executor(link, clk, rec, ms(10000), 300, hold, LabLog.NONE);
        t.eq("构造后多 2 条线程（工作 + 看门狗）", before + 2, LabNetKit.threadsNamed("lab-"));
        link.on("gpu.g0a").dur(5000);
        CommandVerifier.Command a = cmd("gpu.g0a");
        CommandVerifier.Command b = cmd("history.list");
        CommandVerifier.Command c = cmd("history.list");
        ex.submit(a);
        long end = System.nanoTime() + 2000000000L;
        while (link.calls.isEmpty() && System.nanoTime() < end) Thread.sleep(2);
        ex.submit(b);
        ex.submit(c);
        t.eq("hold 已持有", 1, hold.acquired - hold.released);
        t.check("shutdown 返回 true（线程都退出）", ex.shutdown());
        t.eq("在跑的被取消", "cancelled", rec.one(a.id).state);
        t.eq("排队的被作废", "cancelled", rec.one(b.id).state);
        t.eq("排队的被作废 2", "cancelled", rec.one(c.id).state);
        t.eq("原因 session_end", "session_end", rec.one(c.id).code);
        t.eq("hold 对应", hold.acquired, hold.released);
        t.eq("线程全部退出", before, LabNetKit.threadsNamed("lab-"));
        t.check("重复 shutdown 无害", ex.shutdown());

        // shutdown 遇到不理会取消的引擎：不能无限等，也不能漏结果
        FakeEngineLink link2 = new FakeEngineLink();
        Rec rec2 = new Rec();
        Executor ex2 = new Executor(link2, clk, rec2, ms(10000), 100, LabHold.NONE, LabLog.NONE);
        link2.on("gpu.g0a").hang();
        CommandVerifier.Command h = cmd("gpu.g0a");
        ex2.submit(h);
        end = System.nanoTime() + 2000000000L;
        while (link2.calls.isEmpty() && System.nanoTime() < end) Thread.sleep(2);
        long t0 = System.nanoTime();
        ex2.shutdown();
        t.check("shutdown 在宽限内返回（不无限等）", (System.nanoTime() - t0) < TimeUnit.SECONDS.toNanos(4));
        t.eq("卡住的命令也有结果", 1, rec2.count(h.id));
        t.eq("code 带 stuck", "session_end_stuck", rec2.one(h.id).code);
        link2.release();
        end = System.nanoTime() + 2000000000L;
        while (LabNetKit.threadsNamed("lab-") > before && System.nanoTime() < end) Thread.sleep(5);
        t.eq("放行后线程也退出了", before, LabNetKit.threadsNamed("lab-"));
    }

    static void listenerThrows() throws Exception {
        FakeEngineLink link = new FakeEngineLink();
        Rec rec = new Rec();
        rec.throwOnFinish = true;
        AssistantSim.SimClock clk = new AssistantSim.SimClock();
        Executor ex = new Executor(link, clk, rec, ms(5000), 200, LabHold.NONE, LabLog.NONE);
        link.on("history.list").dur(3);
        CommandVerifier.Command a = cmd("history.list");
        CommandVerifier.Command b = cmd("history.list");
        ex.submit(a);
        ex.submit(b);
        t.check("回调抛异常后后面的命令照样有结果", rec.await(b.id, 3000));
        t.check("a 也有", rec.count(a.id) == 1);
        t.check("关闭", ex.shutdown());
    }

    /** 随机压力：随机提交、随机取消、随机引擎行为；每条命令恰好一个结果，并发恒为 1。 */
    static void stress() throws Exception {
        Random rnd = new Random(20261215L);
        FakeEngineLink link = new FakeEngineLink();
        Rec rec = new Rec();
        LabNetKit.CountingHold hold = new LabNetKit.CountingHold();
        AssistantSim.SimClock clk = new AssistantSim.SimClock();
        Executor ex = new Executor(link, clk, rec, ms(60), 80, 3, hold, LabLog.NONE);
        link.on("history.list").dur(5);
        link.on("engine.status").dur(40);
        link.on("frame.stats").dur(200);             // 会超时（协作）
        link.on("device.facts").dies();              // 只死一次
        String[] acts = {"history.list", "engine.status", "frame.stats", "device.facts"};
        List<String> submitted = new ArrayList<String>();
        for (int i = 0; i < 120; i++) {
            CommandVerifier.Command c = cmd(acts[rnd.nextInt(acts.length)]);
            if (ex.submit(c)) submitted.add(c.id);
            else Thread.sleep(20);
            if (rnd.nextInt(5) == 0 && !submitted.isEmpty()) ex.cancel(submitted.get(rnd.nextInt(submitted.size())), "user_cancel");
            if (rnd.nextInt(7) == 0) Thread.sleep(rnd.nextInt(10));
        }
        long end = System.nanoTime() + 20000000000L;
        while (!ex.isIdle() && System.nanoTime() < end) Thread.sleep(5);
        t.check("压力后空闲", ex.isIdle());
        for (String id : submitted) {
            if (rec.count(id) != 1) {
                t.check("命令恰好一个结果 " + id + " 实际 " + rec.count(id), false);
                break;
            }
        }
        t.check("提交了足够多: " + submitted.size(), submitted.size() > 30);
        t.eq("最大并发 1", 1, link.maxConcurrent.get());
        int done = 0, to = 0, can = 0, died = 0;
        for (String id : submitted) {
            String s = rec.one(id).state;
            if ("done".equals(s)) done++;
            else if ("timeout".equals(s)) to++;
            else if ("cancelled".equals(s)) can++;
            else if ("engine_died".equals(s)) died++;
        }
        t.check("几种结果都出现过", done > 0 && to > 0 && can > 0 && died > 0);
        t.check("没有卡死", !ex.isStuck());
        Thread.sleep(30);
        t.eq("hold 对应", hold.acquired, hold.released);
        t.check("关闭", ex.shutdown());
    }
}
