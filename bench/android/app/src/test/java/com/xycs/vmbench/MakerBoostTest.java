package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.SharedPreferences;
import java.time.Duration;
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
import org.robolectric.shadows.ShadowSystemClock;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class MakerBoostTest {
  private static final List<String> NONE = Collections.emptyList();
  private SharedPreferences prefs;
  private MakerBoost b;

  @Before public void open() {
    prefs = RuntimeEnvironment.getApplication().getSharedPreferences("boost", 0);
    prefs.edit().clear().commit();
    b = new MakerBoost(prefs);
  }

  private List<String> cmd(String... more) {
    List<String> l = new ArrayList<>(Arrays.asList("cohost=all", "cohost_around=16"));
    l.addAll(Arrays.asList(more));
    return l;
  }

  private String boot() {
    return b.boot(true, true, cmd(), NONE);
  }

  @Test public void eachStepAddsToTheOneBefore() {
    assertEquals(0, b.level());
    assertEquals(MakerBoost.MAX + 1, MakerBoost.NAME.length);
    assertEquals(MakerBoost.NAME.length, MakerBoost.MORE.length);
    assertEquals(MakerBoost.NAME.length, MakerBoost.choices().size());
    for (int i = 1; i <= 3; i++) assertTrue(MakerBoost.args(i).containsAll(MakerBoost.args(i - 1)) && MakerBoost.args(i).size() > MakerBoost.args(i - 1).size());
    // 碰内存的不能混进第 1 档；没在推荐单子里的一个也不带
    assertEquals("[cohost_pin=1, binder.wake_here=1]", MakerBoost.args(1).toString());
    assertEquals("[cohost_pin=1, binder.wake_here=1, um_mremap_lazy=1, um_file_order=4, um_stackwin=1]", MakerBoost.args(MakerBoost.MAX).toString());
    assertEquals("随时归还那一档自己没有参数", MakerBoost.args(3), MakerBoost.args(4));
    for (int i = 0; i <= MakerBoost.MAX; i++) {
      b.set(i);
      assertEquals(i, b.level());
      assertEquals(i >= 4, prefs.getBoolean(MemFlow.PREF, false));
      assertEquals(i >= 5, prefs.getBoolean(RunMode.ZRAM_PREF, false));
      for (int k = 1; k <= MakerBoost.MAX; k++) assertEquals(b.desc(), k <= i, b.desc().contains(MakerBoost.MORE[k]));
    }
  }

  @Test public void onlySameAddressMakerSystems() {
    b.set(3);
    List<String> l = cmd();
    assertNull(b.boot(false, true, l, NONE));
    assertEquals(cmd(), l);
    l = new ArrayList<>(Arrays.asList("mem=1M"));
    assertNull("安全模式", b.boot(true, true, l, NONE));
    assertEquals("[mem=1M]", l.toString());
    l = cmd();
    assertNull("手写 cohost=off", b.boot(true, true, l, Arrays.asList("cohost=off")));
    assertEquals(cmd(), l);
    assertEquals(MakerBoost.TAG + "第 3 档（cohost_pin=1 binder.wake_here=1 um_mremap_lazy=1 um_file_order=4）", b.boot(true, true, l, NONE));
    assertTrue(l.containsAll(MakerBoost.args(3)));
  }

  /** 原版系统单独一个开关、单独数：它没开好，只关它自己，厂商系统选的那一档不动 */
  @Test public void stockSystemsAreCountedApart() {
    b.set(3);
    assertFalse("以前在厂商系统上选过档的，升级后原版不跟着变", b.stock());
    b.setStock(true);
    for (int i = 0; i < 2; i++) {
      assertTrue(b.boot(b.stock(), false, cmd(), NONE).startsWith(MakerBoost.TAG + "第 3 档"));
      assertTrue(b.active() && b.now() == 3);
      if (i == 0) assertNull(b.ended(false, false, false, false));
    }
    assertTrue("App 整个没了也算", b.left());
    String t = new MakerBoost(prefs).killed(false);
    assertTrue(t, t.contains("原版系统带着第 3 档连着 2 次没开好") && t.contains("厂商系统照旧"));
    b = new MakerBoost(prefs);
    assertFalse(b.stock());
    assertEquals(3, b.level());
    assertTrue(b.stockDesc(), b.stockDesc().contains("连着 2 次没开好"));
    assertTrue("每次开机都说一声", b.boot(b.stock(), false, cmd(), NONE).contains("原版系统带着"));
    assertTrue("厂商系统照带", boot().startsWith(MakerBoost.TAG + "第 3 档"));
    b.setStock(true);
    assertFalse(b.stockDesc().contains("没开好"));
  }

  @Test public void theUsersOwnComeFirst() {
    b.set(2);
    List<String> l = cmd();
    String t = b.boot(true, true, l, Arrays.asList("cohost_pin=2", "cohost_around=0"));
    assertFalse(l.toString(), l.contains("cohost_pin=1"));
    assertTrue(t, t.contains("cohost_pin=2 ") && t.contains("第 2 档那一样不起作用"));
    b.set(1);
    assertFalse(b.boot(true, true, new ArrayList<>(Arrays.asList("cohost=all")), NONE).contains("不起作用"));
    b.set(MakerBoost.MAX);
    l = cmd();
    t = b.boot(true, true, l, Arrays.asList("um_stackwin=0"));
    assertTrue("单独退线程栈那一样：" + l, !l.contains("um_stackwin=1") && l.contains("um_file_order=4") && t.contains(" um_stackwin=0，加上随时归还、压缩内存）"));
  }

  @Test public void twoBadBootsInARow() {
    b.set(5);
    boot();
    assertNull(b.ended(false, false, false, false));
    assertTrue(boot().endsWith("再有一次就自动关掉"));
    b.reached();  // 开到了：从头数
    assertNull(b.ended(true, true, false, false));
    boot();
    assertNull(b.ended(false, false, false, false));
    boot();
    String t = b.ended(false, false, false, false);
    assertTrue(t, t.contains("第 5 档连着 2 次没开好（这次没开到桌面）"));
    assertEquals(0, b.level());
    assertFalse("后两档也一起关", prefs.getBoolean(MemFlow.PREF, false) || prefs.getBoolean(RunMode.ZRAM_PREF, false));
    assertTrue("以后每次开机都说一声", boot().contains("连着 2 次没开好"));
    assertNull(b.ended(false, false, false, false));
    b.set(1);
    assertFalse(boot().contains("没开好"));
  }

  @Test public void whatDoesNotCount() {
    b.set(1);
    for (int i = 0; i < 4; i++) {
      boot();
      assertNull("手机杀的", b.ended(false, false, false, true));
      boot();
      assertNull("又是手机杀的", b.ended(false, false, false, true));
      boot();
      ShadowSystemClock.advanceBy(Duration.ofSeconds(20));
      assertNull("一会儿就按了停止", b.ended(false, true, false, false));
      boot();
      assertNull("划掉的", b.killed(true));
      b.reached();
      assertNull("到过桌面，好好停的", b.ended(true, false, false, false));
      assertNull("没带着它", b.ended(false, false, true, false));
    }
    assertEquals(1, b.level());
    boot();
    ShadowSystemClock.advanceBy(Duration.ofMillis(BadBoots.WAITED_MS));
    assertNull(b.ended(false, true, false, false));
    boot();
    b.reached();
    assertNull("到过桌面、好好停的，前面的作废", b.ended(true, true, false, false));
    boot();
    assertNull("从头数", new MakerBoost(prefs).killed(false));
    boot();
    assertNotNull("App 整个没了：新的进程里数", new MakerBoost(prefs).killed(false));
    assertEquals(0, b.level());
  }

  /** 每次都到得了桌面、每次都内核出错停的，也要自动关 */
  @Test public void crashesAfterTheDesktopCountToo() {
    b.set(3);
    for (int i = 0; i < 2; i++) {
      boot();
      b.reached();
      assertNull(b.ended(true, false, true, false));
      boot();
      b.reached();
      if (i == 0) assertNull(b.ended(true, true, false, false));  // 中间好好停过一次：从头数
    }
    String t = b.ended(true, false, true, false);
    assertTrue(t, t.contains("第 3 档连着 2 次没开好（这次开着时内核出错停了）"));
    assertEquals(0, b.level());
  }
}
