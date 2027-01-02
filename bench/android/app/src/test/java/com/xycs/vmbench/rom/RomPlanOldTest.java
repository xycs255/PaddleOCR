package com.xycs.vmbench.rom;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.Test;

/**
 * 以前导入的一加系统：ROM 文件照样能读，开机清单一字不差。
 *
 * <p>resources/rom/v170 里的东西是拿 v170 的代码（9f44a65）写出来的，不是现在的代码写的：facts 是当时写的 ROM 文件（内容是编的，样子照
 * CPH2649 和 PLR110），plan 是当时拼的清单（两个开关都开），sums 是每一种开关组合的 SHA-256。以后故意改了一加的做法，这几份要跟着重新写，说明里写清楚改了什么。
 * v188 重写过两份 sums：减负关着的清单多了四行因为没有这个硬件的（标准布局一行，{@link RomSlot#TRUTH}），来由里那几条不再算减负的。plan 一个字没动。
 */
public class RomPlanOldTest {
  private static final List<String> OFF = Arrays.asList("com.a.b com.a.b.C$D", "bad name here", "com.oplus.x com.oplus.x.Y"), PROPS = Arrays.asList("ro.a.b=1 2", "media.x=", "bad name=1");

  static String res(String n) throws Exception {
    return new String(RomKit.res("v170/" + n), StandardCharsets.UTF_8);
  }

  /** 每一种组合一行 */
  /** 同样的包用现在的代码查一遍：ROM 文件要和 v182 写的一样 */
  static void same(String name, RomSlot now) throws Exception {
    assertNull(now.why, now.why);
    assertEquals(name, res("../v182/" + name + ".facts"), now.text());
    assertEquals(name, res("../v182/" + name + ".plan"), now.plan(true, true));
  }

  static String sums(String name) throws Exception {
    RomSlot s = RomSlot.parse(res(name + ".facts"));
    assertNotNull(name, s);
    StringBuilder b = new StringBuilder();
    Set<String> skip = new HashSet<>();
    for (RomFix x : s.found()) skip.add(x.id());
    for (int k = 0; k < 4; k++) {
      boolean lean = (k & 1) != 0, few = (k & 2) != 0;
      String at = name + " lean=" + lean + " few=" + few;
      b.append(at).append(" plan ").append(sum(s.plan(lean, few))).append('\n');
      b.append(at).append(" skip ").append(sum(s.plan(lean, few, skip))).append('\n');
      b.append(at).append(" nostops ").append(sum(s.plan(lean, few, Collections.singleton(RomSlot.NO_STOPS)))).append('\n');
      b.append(at).append(" adapt ").append(sum(s.plan(lean, few, skip, OFF, PROPS))).append('\n');
      b.append(at).append(" fixes ").append(sum(s.fixes(lean, few).toString())).append('\n');
    }
    return b.append(name).append(" note ").append(sum(s.note())).append('\n').append(name).append(" title ").append(s.title()).append('\n').toString();
  }

  private static String sum(String s) throws Exception {
    return RomExtract.hex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
  }

  private static final String[] ALL = {"cph2649", "plr110", "plr110-noinit"};
  /** v182 导入的：魅族 22 的样子、标准布局什么都占上的、一加 13、一加 15。另外那几个类里拿同样的包重新查一遍，记下来的也要一字不差 */
  private static final String[] V182 = {"flyme", "flyme-more", "op13", "op15"};

  @Test
  public void romsFromV182BootExactlyAsBefore() throws Exception {
    StringBuilder b = new StringBuilder();
    for (String n : V182) {
      String facts = res("../v182/" + n + ".facts");
      RomSlot s = RomSlot.parse(facts);
      assertEquals(n, facts, s.text());
      assertEquals(n, res("../v182/" + n + ".plan"), s.plan(true, true));
      assertFalse(n, s.plan(true, true).matches("(?s).*\n(part|link) .*"));
      b.append(sums("../v182/" + n).replace("../v182/", ""));
    }
    assertEquals(res("../v182/sums.txt"), b.toString());
  }

  @Test
  public void oldRomsBootExactlyAsBefore() throws Exception {
    StringBuilder b = new StringBuilder();
    for (String n : ALL) {
      RomSlot s = RomSlot.parse(res(n + ".facts"));
      assertEquals(n, res(n + ".facts"), s.text());
      assertEquals(n, res(n + ".plan"), s.plan(true, true));  // 不一样时看得出差在哪一行
      b.append(sums(n));
    }
    assertEquals(res("sums.txt"), b.toString());
    assertTrue(res("plr110-noinit.plan").contains("\noverlay ") && res("plr110.plan").contains("\ndisable "));
  }
}
