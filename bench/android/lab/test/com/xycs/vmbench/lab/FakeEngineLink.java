package com.xycs.vmbench.lab;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 假引擎：每个动作按脚本（Behavior）行为，记录调用顺序、最大并发数、收到的取消。
 * 行为：跑 durMs 毫秒（期间每 2 ms 看一次取消，coop=true 时看到取消就返回 cancelled）；
 * dies=true 抛 EngineDiedException（只死一次，之后恢复）；hang=true 忽略取消和中断，卡到测试放行 release()。
 */
class FakeEngineLink implements EngineLink {
    static final class Behavior {
        long durMs = 20;
        boolean coop = true;
        boolean dies, hang;
        String state = "done", code = "ok";
        Map<String, Object> metrics = new LinkedHashMap<String, Object>();
        String digest;

        Behavior dur(long ms) { this.durMs = ms; return this; }
        Behavior stubborn() { this.coop = false; return this; }
        Behavior dies() { this.dies = true; return this; }
        Behavior hang() { this.hang = true; this.coop = false; return this; }
        Behavior metric(String k, Object v) { metrics.put(k, v); return this; }
        Behavior digest(String d) { this.digest = d; return this; }
        Behavior fail(String code) { this.state = "failed"; this.code = code; return this; }
    }

    private final Map<String, Behavior> script = new ConcurrentHashMap<String, Behavior>();
    final List<String> calls = new CopyOnWriteArrayList<String>();
    final List<String> cancels = new CopyOnWriteArrayList<String>();
    final AtomicInteger concurrent = new AtomicInteger();
    final AtomicInteger maxConcurrent = new AtomicInteger();
    volatile boolean foreground = true;
    volatile String uiBusyGroup;
    volatile Device device = new Device(87, 312, 0, "on");
    private final CountDownLatch released = new CountDownLatch(1);
    volatile CountDownLatch entered = new CountDownLatch(1);
    /** 记录每次 run 的参数摘要（action + params），验证参数类型化后原样传到引擎。 */
    final List<String> reqs = new CopyOnWriteArrayList<String>();

    Behavior on(String action) {
        Behavior b = new Behavior();
        script.put(action, b);
        return b;
    }

    /** 放行所有 hang 的调用（测试收尾必须调，否则线程残留）。 */
    void release() {
        released.countDown();
    }

    @Override
    public Result run(Request req, Cancel cancel) throws EngineDiedException, InterruptedException {
        int c = concurrent.incrementAndGet();
        int m;
        while ((m = maxConcurrent.get()) < c && !maxConcurrent.compareAndSet(m, c)) { /* 自旋取最大 */ }
        calls.add(req.action);
        reqs.add(req.action + " " + req.params);
        CountDownLatch e = entered;
        e.countDown();
        try {
            Behavior b = script.get(req.action);
            if (b == null) b = new Behavior();
            if (b.dies) {
                b.dies = false;
                throw new EngineDiedException("fake died");
            }
            if (b.hang) {
                while (true) {
                    try {
                        if (released.await(10, TimeUnit.MILLISECONDS)) break;
                    } catch (InterruptedException ignore) {
                        // 故意不理会中断
                    }
                }
                return Result.failed("released", "");
            }
            long end = System.nanoTime() + b.durMs * 1000000L;
            while (System.nanoTime() < end) {
                if (cancel.isCancelled() && b.coop) return new Result("cancelled", String.valueOf(cancel.reason()), "", null, null);
                Thread.sleep(2);
            }
            Map<String, Object> mm = new LinkedHashMap<String, Object>(b.metrics);
            return new Result(b.state, b.code, "", mm, b.digest);
        } finally {
            concurrent.decrementAndGet();
        }
    }

    @Override
    public void cancel(String id) {
        cancels.add(id);
    }

    @Override
    public boolean foreground() {
        return foreground;
    }

    @Override
    public String mutexBusy(String group) {
        String g = uiBusyGroup;
        return g != null && g.equals(group) ? group + "_ui" : null;
    }

    @Override
    public Device device() {
        return device;
    }

    List<String> callsCopy() {
        return Collections.unmodifiableList(calls);
    }
}
