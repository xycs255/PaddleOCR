package com.xycs.vmbench.labapp.engine.handlers;

import com.xycs.vmbench.labapp.engine.Waits;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/** 假时钟 + 定时事件：睡眠只是把虚拟时间往前推，并按时间顺序触发到点的事件。测试里没有真实等待。 */
final class World implements Waits.Clock {
  private static final class Ev {
    final long at;
    final int seq;
    final Runnable r;

    Ev(long at, int seq, Runnable r) {
      this.at = at;
      this.seq = seq;
      this.r = r;
    }
  }

  long now = 1_000_000L;
  long wall = 1_700_000_000_000L;
  private final List<Ev> evs = new ArrayList<Ev>();
  private int seq;
  /** 睡眠总次数（测不会无限循环用） */
  int sleeps;
  /** 每次睡眠的最大时长（验证单步 ≤ 500ms） */
  long maxSlice;

  /** 从现在起 delayMs 毫秒后执行 */
  void at(long delayMs, Runnable r) {
    evs.add(new Ev(now + delayMs, seq++, r));
  }

  long elapsed(long since) {
    return now - since;
  }

  @Override
  public long nowMs() {
    return now;
  }

  @Override
  public long wallMs() {
    return wall;
  }

  @Override
  public void sleepMs(long ms) {
    sleeps++;
    if (sleeps > 2_000_000) throw new IllegalStateException("等待没有收敛");
    maxSlice = Math.max(maxSlice, ms);
    long target = now + ms;
    while (true) {
      Ev next = null;
      for (Ev e : evs) {
        if (e.at <= target && (next == null || e.at < next.at || (e.at == next.at && e.seq < next.seq))) next = e;
      }
      if (next == null) break;
      evs.remove(next);
      wall += Math.max(0, next.at - now);
      now = Math.max(now, next.at);
      next.r.run();
    }
    wall += Math.max(0, target - now);
    now = target;
  }
}
