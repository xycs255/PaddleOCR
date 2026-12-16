package com.xycs.vmbench.labapp.proc;

import com.xycs.vmbench.lab.LabClock;
import com.xycs.vmbench.lab.LabSleeper;

/**
 * 可叫醒的睡眠：核心的 runUntilFinished 空闲时会整段 sleep(20000)。这里切成最多 1 秒一片，每片结束回调一次
 * （安全监控、会话是否已结束），{@link #poke()} 让当前或下一次 sleep 立刻返回（先 poke 后 sleep 也不会漏）。
 * 时间用注入的单调时钟（真机是 elapsedRealtime，不是 nanoTime）。
 */
public final class WakeableSleeper implements LabSleeper {
    public static final long SLICE_MS = 1000;

    private final LabClock clock;
    private final Runnable onSlice;
    private final long sliceMs;
    private final Object mon = new Object();
    private boolean poked;

    public WakeableSleeper(LabClock clock, Runnable onSlice) {
        this(clock, onSlice, SLICE_MS);
    }

    public WakeableSleeper(LabClock clock, Runnable onSlice, long sliceMs) {
        this.clock = clock;
        this.onSlice = onSlice;
        this.sliceMs = Math.max(1, sliceMs);
    }

    @Override
    public void sleep(long ms) throws InterruptedException {
        long end = clock.elapsedMs() + Math.max(0, ms);
        while (true) {
            synchronized (mon) {
                if (poked) {
                    poked = false;
                    return;
                }
                long left = end - clock.elapsedMs();
                if (left <= 0) return;
                mon.wait(Math.min(left, sliceMs));
                if (poked) {
                    poked = false;
                    return;
                }
            }
            if (Thread.interrupted()) throw new InterruptedException();
            if (onSlice != null) {
                try {
                    onSlice.run();
                } catch (RuntimeException e) {
                    // 监控出错不能把轮询线程带走
                }
            }
        }
    }

    @Override
    public long nowMs() {
        return clock.elapsedMs();
    }

    /** 叫醒睡眠中的线程（幂等；可在任何线程调用）。 */
    public void poke() {
        synchronized (mon) {
            poked = true;
            mon.notifyAll();
        }
    }
}
