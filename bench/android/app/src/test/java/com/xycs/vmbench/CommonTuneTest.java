package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.SharedPreferences;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** 通用加速：堆选哪一组、放不下怎么办、什么时候自己关掉。命令行上到底带什么见 RecoveryEngineTest */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class CommonTuneTest {
  private static final List<String> NONE = Collections.emptyList();
  private SharedPreferences prefs;
  private CommonTune t;

  @Before public void open() {
    prefs = RuntimeEnvironment.getApplication().getSharedPreferences("tune", 0);
    prefs.edit().clear().commit();
    t = new CommonTune(prefs);
  }

  private static List<String> cmd(String... more) {
    List<String> l = new ArrayList<>(Arrays.asList("cohost=all"));
    l.addAll(Arrays.asList(more));
    return l;
  }

  @Test public void theHeapFollowsTheMemoryOfTheVm() {
    for (int api : new int[] {0, 30, 31, 32, 33, 34, 35, 36, 37}) {
      assertEquals(0, CommonTune.heapOf(2048, api));
      assertEquals(0, CommonTune.heapOf(3583, api));
      assertEquals(2, CommonTune.heapOf(3584, api));
      assertEquals(2, CommonTune.heapOf(5631, api));
      assertEquals(3, CommonTune.heapOf(5632, api));
      assertEquals(3, CommonTune.heapOf(8192, api));
    }
    assertEquals("安卓 10 自带的比 2 GB 的那组还小", 1, CommonTune.heapOf(2048, 29));
    assertEquals(0, CommonTune.heapOf(1024, 29));
    assertEquals(2, CommonTune.heapOf(4096, 29));
    assertTrue(CommonTune.heapArgs(0).isEmpty());
    assertEquals("[androidboot.dalvik.vm.heapsize=512m, vm.prop.dalvik.vm.heapsize=512m, vm.prop.dalvik.vm.heapstartsize=8m, vm.prop.dalvik.vm.heapgrowthlimit=192m, "
        + "vm.prop.dalvik.vm.heaptargetutilization=0.75, vm.prop.dalvik.vm.heapminfree=512k, vm.prop.dalvik.vm.heapmaxfree=8m]", CommonTune.heapArgs(1).toString());
  }

  /** 放不下：堆是整组不带，别的加速照带；连那几样也放不下就都不带。已经在里面的一个也不挤掉 */
  @Test public void whenThereIsNoRoom() {
    for (int[] c : new int[][] {{3000, 1, 1}, {3700, 1, 0}, {3890, 0, 0}}) {
      List<String> l = cmd("x=" + new String(new char[c[0]]).replace('\0', 'a')), was = new ArrayList<>(l);
      String say = t.boot(true, false, 4096, 34, l, NONE);
      assertEquals(was, l.subList(0, was.size()));
      assertEquals(say, c[1] == 1, l.contains(CommonTune.BG) && l.containsAll(RunMode.TUNE_ARGS));
      assertEquals("两张表最后才补：放不下只少它们", c[2] == 1, l.containsAll(RunMode.TABLE_ARGS));
      assertEquals(say, c[2] == 1 ? 7 : 0, l.stream().filter(a -> a.contains("dalvik")).count());
      assertTrue(say, c[2] == 1 || say.contains("放不下") || say.contains("太长"));
      assertEquals(c[1] == 1, t.active());
    }
  }

  @Test public void onlyWhereItBelongs() {
    List<String> l = new ArrayList<>(Arrays.asList("mem=1M"));
    assertNull("安全模式", t.boot(true, false, 8192, 34, l, NONE));
    assertNull("厂商系统、自动恢复、自检", t.boot(false, false, 8192, 34, l, NONE));
    assertNull(t.boot(true, false, 8192, 34, l, Arrays.asList("cohost=off")));
    assertEquals("[mem=1M]", l.toString());
    assertFalse(t.active());
    l = cmd("cohost_park_us=150");
    t.boot(true, true, 8192, 34, l, NONE);
    assertTrue(l.toString(), l.contains("cohost_park_us=150") && !l.contains("cohost_park_us=0"));
  }

  @Test public void twoCrashesInARowTurnItOff() {
    for (int i = 0; i < 5; i++) {
      t.boot(true, false, 4096, 34, cmd(), NONE);
      assertNull("没到桌面归自动恢复", t.ended(false, false, true, false));
    }
    t.boot(true, false, 4096, 34, cmd(), NONE);
    assertNull("App 整个没了：数一次", new CommonTune(prefs).killed(false));
    t.boot(true, false, 4096, 34, cmd(), NONE);
    t.reached();
    assertTrue(t.ended(true, false, true, false).startsWith("通用加速连着 2 次没开好"));
    assertFalse(t.on());
    List<String> l = cmd();
    assertTrue("每次开机说一声", t.boot(true, false, 4096, 34, l, NONE).contains("连着 2 次没开好"));
    assertEquals(cmd(), l);
    t.set(true);
    assertFalse(t.desc().contains("没开好"));
  }
}
