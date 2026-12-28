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
    VmGfx.binFmtZero = false;
    assertTrue(env(), env().contains("VMGFX_PICK_OLD=0") && env().contains("VMGFX_BINFMT=1"));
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
