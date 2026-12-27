package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import org.junit.Test;

/** 「这次带没带」那一行 */
public class CarriedTest {
  @Test public void sameReasonsShareOneBracket() {
    assertEquals("这次带没带：带了 通用加速、震动。没带 传感器、相机（这台没打开），虚拟电池（自动恢复，这台这样开）",
        new Carried().add("通用加速", true, "不该出现").add("传感器", false, "这台没打开").add("震动", true, null).add("相机", false, "这台没打开").add("虚拟电池", false, "自动恢复：这台这样开").line());
    assertEquals("这次带没带：带了 （没有）。没带 甲（原因不明）", new Carried().add("甲", false, null).line());
    assertEquals("乙", Carried.first(null, "乙", "丙"));
    assertNull(Carried.first(null, null));
  }

  /** 摘要里有这一行，不把别的行挤错；不带冒号，免得被认成「同址加速：」那几行 */
  @Test public void theDigestShowsIt() {
    String line = new Carried().add("同址加速 7 项", true, null).add(CommonTune.TITLE, false, "以前出过错：自动关掉了").line();
    String d = LogDigest.digest(Arrays.asList("运行模式：同址模式", line, "启动：mem=4096M ncpus=8", "[    1.000000] vinit: bg cpus=0-3"), "机", VmEngine.ERR_LINE);
    assertTrue(d, d.contains(line) && d.contains("vinit: bg cpus=0-3"));
    assertFalse("没被认成别的行", d.contains("\n同址加速："));
    assertEquals("启动信息、最后几行各一次", 2, d.split(Carried.TAG, -1).length - 1);
  }
}
