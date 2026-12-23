package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** 声音缓冲策略：垫、丢的边界，和两边时钟有偏差时延迟不会越积越多 */
public class PcmPacerTest {
  private static final int RATE = 48000, PKT = 544, MAX = RATE * 120 / 1000, CUSHION = RATE * 40 / 1000;

  @Test public void padsAtStartAndAfterAnUnderrunOnly() {
    PcmPacer p = new PcmPacer(RATE, 40, 120);
    assertEquals(CUSHION, p.onPacket(PKT, 0, 0, 0));
    assertEquals("开头不算断流", 0, p.underrunEvents);
    assertEquals(0, p.onPacket(PKT, CUSHION, 0, 0));
    assertEquals("系统报了断流，里面还剩一点：只垫差的那些", CUSHION - 100, p.onPacket(PKT, 100, 1, 0));
    assertEquals(1, p.underrunEvents);
    assertEquals("同一次断流不重复垫", 0, p.onPacket(PKT, CUSHION, 1, 0));
    assertEquals("计数拿不到时看空没空", CUSHION, p.onPacket(PKT, 0, 1, 0));
    p.reset();
    assertEquals(CUSHION, p.onPacket(PKT, 0, 0, 0));
    assertEquals("换了播放器不算断流", 2, p.underrunEvents);
  }

  @Test public void dropsOnlyWhatDoesNotFit() {
    PcmPacer p = new PcmPacer(RATE, 40, 120);
    p.onPacket(PKT, 0, 0, 0);
    assertEquals(0, p.onPacket(PKT, MAX - PKT, 0, 0));
    assertEquals(-1, p.onPacket(PKT, MAX - PKT + 1, 0, 0));
    assertEquals("最多丢掉整包", -PKT, p.onPacket(PKT, MAX * 5L, 0, 0));
    assertEquals(PKT + 1, p.droppedFrames);
  }

  /**
   * 10 分钟：虚拟机开头一口气送满自己的缓冲（4 包），之后每包一个周期；手机时钟差 ppm，每分钟被晾住 stallMs（缓冲外的声音虚拟机那边已经没了）。
   */
  private static PcmPacer run(int ppm, int stallMs, long[] maxQueued) {
    PcmPacer p = new PcmPacer(RATE, 40, 120);
    double played = 0;
    long written = 0, underruns = 0;
    int n = RATE * 600 / PKT, minute = n / 10;
    for (int i = 0; i < n; i++) {
      double dt = i < 4 ? 0 : PKT * (1 + ppm / 1e6);
      if (i > 0 && i % minute == 0) dt += stallMs * RATE / 1000.0;
      played += dt;
      if (played > written) {
        if (written > 0) underruns++;
        played = written;
      }
      int act = p.onPacket(PKT, (long) (written - played), underruns, 0);
      written += act >= 0 ? act + PKT : PKT + act;
      maxQueued[0] = Math.max(maxQueued[0], (long) (written - played));
    }
    return p;
  }

  @Test public void clockDriftNeverBuildsUpDelay() {
    for (int ppm : new int[] {0, 200, -200, 2000, -2000}) {
      for (int stall : new int[] {0, 30, 100}) {
        long[] max = new long[1];
        PcmPacer p = run(ppm, stall, max);
        String at = ppm + " ppm，晾 " + stall + " ms";
        assertTrue(at + "：积压 " + max[0], max[0] <= MAX);
        // 每断一次都补回至少 40 ms，所以断流次数有上限；丢掉的不会比虚拟机多送的还多
        double shortMs = 10 * stall + Math.max(0, ppm) * 0.6, extraMs = Math.max(0, -ppm) * 0.6;
        assertTrue(at + "：断流 " + p.underrunEvents, p.underrunEvents <= shortMs / 40 + 1);
        assertTrue(at + "：丢 " + p.droppedFrames, p.droppedFrames <= extraMs * RATE / 1000);
      }
    }
  }
}
