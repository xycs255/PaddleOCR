package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

/** KernelSU 安全模式：在「画面通道连上」那一刻送三下音量下，只送一次；进没进成按内核打的那行说 */
public class KsuSafeBootTest {
  private static final String CONNECTED = "goldfish_pipe: connected to /data/user/0/x/cache/vmgfx.sock";
  private static final String DETECTED = "KernelSU: KEY_VOLUMEDOWN pressed max times, safe mode detected!";
  private final List<int[]> sent = new ArrayList<>();
  private final List<String> said = new ArrayList<>();
  /** 前几次送都当作还没连上 */
  private final AtomicInteger notYet = new AtomicInteger();
  private final KsuSafeBoot k = new KsuSafeBoot(new KsuSafeBoot.Io() {
    @Override public boolean input(int[] ev, int count) {
      if (notYet.getAndDecrement() > 0) return false;
      synchronized (sent) {
        assertEquals(count * 3, ev.length);
        sent.add(ev);
      }
      return true;
    }

    @Override public void say(String msg) {
      said.add(msg);
    }
  });

  private int sentAfter(int ms) throws Exception {
    Thread.sleep(ms);
    synchronized (sent) {
      return sent.size();
    }
  }

  @Test public void pressesOnceWhenThePipeConnects() throws Exception {
    k.arm(true);
    k.line("Linux version 7.2.0");
    assertEquals(0, sentAfter(30));
    k.line(CONNECTED);
    k.line(CONNECTED);
    assertEquals(1, sentAfter(100));
    // 内核那边数的是「按下」（value 非 0）的次数，要正好三下，每下都松开
    int down = 0, up = 0;
    int[] ev = sent.get(0);
    for (int i = 0; i < ev.length; i += 3) {
      if (ev[i] != 1) continue;
      assertEquals(114, ev[i + 1]);
      if (ev[i + 2] != 0) down++;
      else up++;
    }
    assertEquals(3, down);
    assertEquals(3, up);
    k.line(DETECTED);
    assertEquals(KsuSafeBoot.ACTIVE, k.state());
    k.booted();
    assertEquals(KsuSafeBoot.ACTIVE, k.state());
    assertEquals(1, said.size());
    assertTrue(said.get(0).startsWith("进了"));
  }

  @Test public void retriesUntilTheRendererHasTheConnection() throws Exception {
    notYet.set(5);
    k.arm(true);
    k.line(CONNECTED);
    assertEquals(1, sentAfter(300));
  }

  @Test public void notAskedForMeansNoKeysAndNoMessage() throws Exception {
    k.arm(false);
    k.line(CONNECTED);
    k.booted();
    assertEquals(0, sentAfter(50));
    assertTrue(said.isEmpty());
  }

  @Test public void saysSoWhenItDidNotWork() {
    k.arm(true);
    k.booted();  // 画面通道一直没连上
    assertEquals(KsuSafeBoot.MISSED, k.state());
    assertTrue(said.get(0).startsWith("这次没进成"));
    k.line(DETECTED);  // 开完机后在控制台里翻日志，不能当成进了安全模式
    assertEquals(KsuSafeBoot.MISSED, k.state());
    assertEquals(1, said.size());
  }

  @Test public void pressedByHandCountsToo() {
    k.arm(false);
    k.line(DETECTED);
    assertEquals(KsuSafeBoot.ACTIVE, k.state());
    k.arm(false);  // 下一次开机是新的
    assertEquals(KsuSafeBoot.OFF, k.state());
  }

  @Test public void aNewBootDropsKeysStillWaiting() throws Exception {
    notYet.set(1000);
    k.arm(true);
    k.line(CONNECTED);
    Thread.sleep(50);
    k.arm(false);
    Thread.sleep(50);
    notYet.set(0);
    assertEquals(0, sentAfter(100));
  }
}
