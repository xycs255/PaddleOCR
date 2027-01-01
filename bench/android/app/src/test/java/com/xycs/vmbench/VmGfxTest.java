package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** 渲染器的开关和现场改的数 */
public class VmGfxTest {
  @Rule public TemporaryFolder tmp = new TemporaryFolder();

  @After public void off() {
    VmGfx.pickFour = VmGfx.binFmtZero = true;
    VmGfx.setForTest(null, null);
  }

  private String env() {
    VmGfx.setForTest(0, null);
    VmGfx.ensureStarted(tmp.getRoot(), new File(tmp.getRoot(), "log"), 320, 640, "");
    return VmGfx.testEnv;
  }

  /** 两个开关默认都开：渲染器那边的名字是反着的 */
  @Test public void switchesReachTheRenderer() {
    assertTrue(env(), env().contains("VMGFX_PICK_OLD=0") && env().contains("VMGFX_BINFMT=0"));
    VmGfx.pickFour = false;
    assertTrue(env(), env().contains("VMGFX_PICK_OLD=1") && env().contains("VMGFX_BINFMT=0"));
    VmGfx.pickFour = true;
    assertTrue(env(), env().contains("VMGFX_PRESENT_AT=1"));
    VmGfx.presentAt = false;
    assertTrue(env(), env().contains("VMGFX_PRESENT_AT=0"));
    VmGfx.presentAt = true;
    VmGfx.binFmtZero = false;
    assertTrue(env(), env().contains("VMGFX_PICK_OLD=0") && env().contains("VMGFX_BINFMT=1"));
  }

  /** vmbuf_ahb.cpp 打的那一行 → 摘要的「直接送显」；「比一比」的 SlideTest.stuck 认的是同一段 */
  @Test public void waitingForABuffer() {
    String s = VmGfx.presentSection("AHB 缓冲：feature=1 post_timeout=0 present_stuck=12 present_stuck_ms=34 present_fourth=1 present_direct=567 present_at=500；vmbuf：x");
    assertTrue(s, s.startsWith("==直接送显==\n这样送成了 567 帧，写明哪次刷新上屏的 500 帧。挑中的缓冲手机还没用完 12 次，一共等了 34 毫秒，第四块缓冲在（") && s.endsWith("\n"));
    assertEquals("", VmGfx.presentSection("AHB 缓冲：feature=1 post_timeout=0；vmbuf：x"));
    s = VmGfx.presentSection("AHB 缓冲：feature=1 post_timeout=0 present_stuck=0 present_stuck_ms=0 present_fourth=0 present_direct=0；vmbuf：x");
    assertTrue("开着、没在用要说出来：" + s, s.contains("还没有一帧这样送成") && !s.contains("还没用完"));
    assertEquals("没开", "", VmGfx.presentSection());
  }

  /** 老的渲染器库、还没装进来：-1，不抛 */
  @Test public void tuneAnOldLibrary() {
    VmGfx.setForTest(null, null);
    assertEquals(-1, VmGfx.tune("pick_old", 1));
    assertEquals(-1, VmGfx.tune(null, -1));
    VmGfx.setForTest(0, null);
    assertEquals(-1, VmGfx.tune("pick_old", 1));
  }

  @Test public void tuneGivesBackTheOldValue() {
    VmGfx.setForTest(0, null);
    VmGfx.testTune.put("pick_old", 0);
    assertEquals(0, VmGfx.tune("pick_old", -1));
    assertEquals(0, VmGfx.tune("pick_old", 1));
    assertEquals(1, VmGfx.tune("pick_old", -1));
    assertEquals(1, VmGfx.tune("pick_old", 0));
    assertEquals(-1, VmGfx.tune("vsync_margin_us", 2000));
  }
}
