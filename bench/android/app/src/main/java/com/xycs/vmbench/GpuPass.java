package com.xycs.vmbench;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * GPU 直通（实验，android/docs/gpu-turnip.md）的纯文字逻辑：每台虚拟机选哪种图形、内核参数、渲染器特性、能不能走、摘要里那一段。
 * 不依赖 Android。std = 兼容图形（gfxstream，默认），turnip = 虚拟机里的 Vulkan 驱动直接用手机的 GPU。
 */
final class GpuPass {
  static final String STD = "std", TURNIP = "turnip";
  static final String TITLE = "GPU 直通（实验）", SECTION = "==GPU 直通==";
  /** 摘要里现场那几行最多这么多字（{@link GpuCheck} 的结果另算） */
  static final int LIVE_BUDGET = 2200;

  /** 装在原生库目录里的驱动和测试程序（android/build-app.sh 放进去的） */
  static final String DRIVER = "libvulkan_vm.so", HELLO = "libgpuhello.so";
  /** 渲染器特性：画面缓冲改用能分享给虚拟机的那种（AHardwareBuffer）。和别的特性一样，渲染器起来以后就不能改 */
  static final String FEATURE = "AhbColorBuffer:enabled";

  /** 开发者选项里的驱动调试选项。属性名是 Mesa 定的（环境变量 TU_DEBUG → debug.mesa.tu.debug），debug. 开头的属性所有应用都能读 */
  static final String DEBUG_PREF = "gpuTuDebug", DEBUG_KEY = "vm.prop.debug.mesa.tu.debug";
  static final String SKIAVK_ARG = "androidboot.debug.hwui.renderer=skiavk";

  private GpuPass() {}

  /** 存盘的值 → 认识的值；不认识的（以后的版本写的）当兼容图形 */
  static String mode(String s) {
    return TURNIP.equals(s) ? TURNIP : STD;
  }

  /** 这次开机要加的内核参数；附加内核参数里写了的 key 由 {@link RunMode#injectKnobs} 让开 */
  static List<String> args(String vmbufSock, boolean skiaVk) {
    List<String> l = new ArrayList<>(Arrays.asList("kgslpt=1", "vmbuf=" + vmbufSock, "vm.gpu=turnip", "androidboot.hardwareegl=angle"));
    if (skiaVk) l.add(SKIAVK_ARG);
    return l;
  }

  /** 调试选项写法对不对：TU_DEBUG 的词用逗号隔开。不对返回 null，空的返回空串 */
  static String debug(String s) {
    String t = s == null ? "" : s.trim().replaceAll("[\\s,]+", ",").replaceAll("^,|,$", "");
    return t.matches("[a-z0-9_,]{0,80}") ? t : null;
  }

  static boolean hasFeature(String features) {
    return features != null && Arrays.asList(features.split(",")).contains(FEATURE);
  }

  static String withFeature(String base, boolean on) {
    return !on ? base : base.isEmpty() ? FEATURE : base + "," + FEATURE;
  }

  /** 去掉直通用的那个特性，剩下的才能和「渲染方式」比 */
  static String base(String features) {
    StringBuilder b = new StringBuilder();
    for (String f : features.split(",")) if (!f.isEmpty() && !f.equals(FEATURE)) b.append(b.length() > 0 ? "," : "").append(f);
    return b.toString();
  }

  static final String NO_COHOST = "没在用同址模式", NO_DRIVER = "这个安装包里没有直通用的驱动";

  /** 选了直通、开机前就知道走不了的原因；null = 可以试 */
  static String blocked(boolean cohostAll, boolean driver, String failure) {
    if (failure != null) return "上次没成：" + failure;
    if (!driver) return NO_DRIVER;
    return cohostAll ? null : NO_COHOST;
  }

  // ---- 运行中的虚拟机：问一次图形服务和内核的计数 ----

  /** 只读、几百毫秒：图形服务用的是哪个驱动（GLES 那行）、漏掉的帧、转发和缓冲的计数 */
  static final String LIVE_SCRIPT = "dumpsys SurfaceFlinger 2>/dev/null | grep -E '^ *GLES:|[Mm]issed frame count' | head -n 6\n"
      + "echo \"egl=$(getprop ro.hardware.egl) hwui=$(getprop debug.hwui.renderer)\"\n"
      + "[ -r /proc/kgslpt ] && sed 's/^/kgslpt: /' /proc/kgslpt | head -n 50; true";

  /** 图形服务那一行说明画面真是 Turnip 画的（ANGLE 会把下面的 Vulkan 驱动名带出来） */
  static boolean turnipLine(String l) {
    return l.contains("GLES:") && l.contains("Turnip");
  }

  /** 摘要里一节的现场部分：一行行清洗过，超了就截 */
  static String live(String out, String rendererStats, int budget) {
    StringBuilder b = new StringBuilder();
    int left = 0;
    List<String> l = new ArrayList<>(Arrays.asList((out == null ? "" : out).split("\n")));
    if (rendererStats != null) for (String s : rendererStats.split("\n")) l.add("渲染器：" + s);
    for (String raw : l) {
      String s = clean(raw);
      if (s.isEmpty() || s.equals("渲染器：")) continue;
      if (left > 0 || b.length() + s.length() + 1 > budget) left++;
      else b.append(s).append('\n');
    }
    if (left > 0) b.append("（还有 ").append(left).append(" 行略）\n");
    return b.toString();
  }

  private static final Pattern CTRL = Pattern.compile("\\p{Cntrl}+");

  /** 虚拟机里来的字不能冒充摘要的标题（==…==），也不能太长 */
  static String clean(String s) {
    Matcher m = CTRL.matcher(s);
    String t = m.replaceAll(" ").trim().replace("==", "= =");
    return t.length() > 240 ? t.substring(0, 239) + "…" : t;
  }
}
