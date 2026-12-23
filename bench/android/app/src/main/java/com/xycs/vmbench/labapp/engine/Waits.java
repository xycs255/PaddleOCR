package com.xycs.vmbench.labapp.engine;

import android.os.SystemClock;

/**
 * 处理器的等待工具：按固定间隔轮询一个条件，同时盯着三件事——取消、内部期限、这一步自己的最长等待。
 * 每一步睡眠不超过 500 ms（所以取消最迟半秒内被看到）；条件先于取消、期限判断，条件满足就算满足。
 * 时间走 SystemClock.elapsedRealtime（和 ActionCtx.deadlineElapsedMs 同一个基准）；测试里换一个假时钟。
 */
public class Waits {
  /** 时钟与睡眠（可替换，测试用） */
  public interface Clock {
    /** 单调毫秒，基准同 ActionCtx.deadlineElapsedMs */
    long nowMs();

    /** 墙钟毫秒（只用来和落盘文件 / 记录的时间戳比） */
    long wallMs();

    void sleepMs(long ms) throws InterruptedException;
  }

  /** 要等的条件 */
  public interface Cond {
    boolean met();
  }

  /** 等待的结局 */
  public enum Outcome {
    /** 条件满足 */
    MET,
    /** 这一步自己的最长等待到了 */
    TIMEOUT,
    /** 调用被取消（用户 / 超时 / 会话结束） */
    CANCELLED,
    /** 整条命令的内部期限到了 */
    DEADLINE
  }

  /** 单步睡眠上限：取消最迟这么久之后被看到 */
  public static final long MAX_SLICE_MS = 500;

  private static final Clock SYSTEM = new Clock() {
    @Override
    public long nowMs() {
      return SystemClock.elapsedRealtime();
    }

    @Override
    public long wallMs() {
      return System.currentTimeMillis();
    }

    @Override
    public void sleepMs(long ms) throws InterruptedException {
      Thread.sleep(ms);
    }
  };

  private final Clock clock;

  public Waits() {
    this(SYSTEM);
  }

  public Waits(Clock clock) {
    this.clock = clock == null ? SYSTEM : clock;
  }

  public long now() {
    return clock.nowMs();
  }

  public long wallMs() {
    return clock.wallMs();
  }

  /** 等条件：最多 maxMs，每 pollMs（≤500）查一次。 */
  public Outcome until(ActionCtx ctx, long maxMs, long pollMs, Cond cond) throws InterruptedException {
    long start = clock.nowMs();
    long poll = Math.max(10, Math.min(pollMs, MAX_SLICE_MS));
    while (true) {
      if (cond != null && cond.met()) return Outcome.MET;
      if (ctx.cancelled()) return Outcome.CANCELLED;
      long t = clock.nowMs();
      if (t >= ctx.deadlineElapsedMs()) return Outcome.DEADLINE;
      long left = Math.min(start + maxMs - t, ctx.deadlineElapsedMs() - t);
      if (start + maxMs - t <= 0) return Outcome.TIMEOUT;
      clock.sleepMs(Math.max(1, Math.min(poll, left)));
    }
  }

  /** 收尾用：已经取消了也接着等 cond，最多 maxMs，也不超过期限。等到了返回 true。 */
  public boolean settle(ActionCtx ctx, long maxMs, long pollMs, Cond cond) throws InterruptedException {
    long end = Math.min(clock.nowMs() + maxMs, ctx.deadlineElapsedMs());
    while (!cond.met()) {
      if (clock.nowMs() >= end) return false;
      clock.sleepMs(Math.max(1, Math.min(pollMs, end - clock.nowMs())));
    }
    return true;
  }

  /** 纯等：满 ms 后返回 TIMEOUT（等够了）；中途被取消 / 到期限就提前返回对应的结局。 */
  public Outcome pause(ActionCtx ctx, long ms) throws InterruptedException {
    return until(ctx, ms, MAX_SLICE_MS, null);
  }
}
