package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** 开机时给多少（{@link MemAuto}）和开着时要回多少（{@link MemPlan}）用的是同一条线：多给的不会转头又被要回去。数字是推算，不是真机结果 */
public class MemAutoPlanTest {
  private static final long PHONE = 15107, TH = 400;

  /** 虚拟机把给它的用满以后，前台十分钟里 MemPlan 觉得手机最多缺多少；大于 0 就会来要 */
  private static long lack(long avail, long mb) {
    MemPlan plan = new MemPlan();
    MemPlan.Host h = new MemPlan.Host(new MemGive.Phone(avail - mb - MemAuto.AROUND, PHONE, TH, false, false), 6000);
    MemPlan.Guest g = new MemPlan.Guest();
    g.cache = 3000;
    g.file = 4000;
    g.mapped = 1000;
    g.bfree = 100;
    g.refault = 0;
    long most = Long.MIN_VALUE;
    for (long t = 0; t < 600_000; t += 2000) {
      plan.next(h, g, t);
      most = Math.max(most, plan.lack);
    }
    return most;
  }

  @Test public void oneLineForBoth() {
    for (long total : new long[] {7500, 11400, PHONE, 23500}) assertEquals(MemPlan.goal(new MemGive.Phone(0, total, TH, false, false)), MemAuto.leave(total));
  }

  @Test public void whatWasGivenIsNotAskedBack() {
    int more = 0;
    for (long avail = 4000; avail < PHONE; avail += 50) {
      long mb = MemAuto.pick(PHONE, avail, 0);
      if (mb == VmStore.autoMemMb(PHONE)) continue;
      more++;
      assertTrue(avail + "/" + mb, lack(avail, mb) <= 0);
    }
    assertTrue(more > 50);
    // 以前的算法（手机只留总数的 1/8、别的只算 600）：可用 8632 就给 6144，用满以后一直被要
    assertTrue(lack(8632, 6144) > 1000);
  }
}
