package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import org.junit.Test;

/** 摘要里的「画面窗口」不写首页小图借窗口的那几行 */
public class WindowLogTest {
  private static final String REAL = "显示窗口 1240x2772（客户机画面 1080x2400 拉伸铺满，转 0 度）：已接上（连上后 3 秒）";
  private static final String STILL = "显示窗口 400x880（客户机画面 1080x2400 拉伸铺满，转 0 度）：已接上（连上后 60 秒）";
  private static final String GONE = "显示窗口已断开（连上后 61 秒）";

  private static List<String> run(String... lines) {
    return VmEngine.realWindows(Arrays.asList(lines), new HashSet<>(Collections.singleton("400x880")));
  }

  @Test
  public void stillPictureIsLeftOut() {
    assertEquals(Arrays.asList("虚拟机已连接", REAL, GONE), run("虚拟机已连接", REAL, GONE, STILL, GONE, STILL, GONE));
  }

  @Test
  public void realWindowTakesOverWhileBorrowed() {
    // 小图还没还，画面页就接上了：中间没有「断开」，后面那次断开是画面页的
    assertEquals(Arrays.asList(REAL, GONE), run(STILL, REAL, GONE));
  }

  @Test
  public void nothingBorrowedKeepsAll() {
    assertEquals(Arrays.asList(STILL, GONE), VmEngine.realWindows(Arrays.asList(STILL, GONE), Collections.emptySet()));
  }
}
