package com.xycs.vmbench;

import java.util.Arrays;
import java.util.List;

/**
 * 运行模式（开发者选项 → 开机参数）的纯文字逻辑，不依赖 Android，tools/RunModeTest.java 测它。
 * 0 = 安全模式：什么都不加（命令行和以前一样）；1 = 同址模式：加 kimage=shared cohost_layout=1 cohost=all。
 * 优先级：「附加内核参数」里写了的词按 key 管，比这个选项优先（例如写了 cohost=off 就是安全模式）。
 */
final class RunMode {
  static final String[] NAME = {"安全模式", "同址模式"};
  static final String[] DESC = {"seccomp：每次系统调用都跨进程，最稳", "cohost=all：内核在进程里直接运行，更快，验证中"};
  static final List<String> COHOST_ARGS = Arrays.asList("kimage=shared", "cohost_layout=1", "cohost=all");

  private RunMode() {}

  /** 参数的 key：等号前面的部分 */
  static String argKey(String a) {
    int i = a.indexOf('=');
    return i < 0 ? a : a.substring(0, i);
  }

  /** toks 里有没有 key（词等于 key，或以 key= 开头） */
  static boolean hasKey(Iterable<String> toks, String key) {
    for (String t : toks) if (key.equals(argKey(t))) return true;
    return false;
  }

  /** 同址模式时，把 cmd 和 extra 里都没有的 key 补上；附加内核参数里写了 cohost=off 就整套不补（那是安全模式的命令行，和 v105 一样） */
  static void inject(int mode, List<String> cmd, List<String> extra) {
    if (mode != 1 || "off".equals(policy(extra))) return;
    for (String a : COHOST_ARGS) {
      String k = argKey(a);
      if (!hasKey(cmd, k) && !hasKey(extra, k)) cmd.add(a);
    }
  }

  /** 最后一个 cohost= 的值；没有就是 null */
  static String policy(List<String> cmd) {
    String p = null;
    for (String a : cmd) if (a.startsWith("cohost=")) p = a.substring(7);
    return p;
  }

  /** 按最终命令行算出的模式名（日志和摘要里用，不看选项） */
  static String label(List<String> cmd, List<String> extra) {
    String p = policy(cmd);
    if (p == null || p.equals("off")) return "安全模式（seccomp）";
    String src = hasKey(extra, "cohost") ? "，来自附加内核参数" : "";
    return p.equals("all") ? "同址模式（cohost=all" + src + "）" : "自定义同址（cohost=" + p + src + "）";
  }

  /**
   * 诊断摘要第一行里写的「内核用户态」：tag 是 seccomp / cohost=…（VmEngine.bootTag）。
   * 不叫「安全模式」：那是运行模式的名字（摘要里「运行模式：…」那一行），两个说法放一起容易看混。
   */
  static String userModeHeader(String tag) {
    return "内核用户态：" + tag;
  }

  /** 选了同址模式但附加内核参数里的 cohost= 改了结果，给一句说明；否则 null */
  static String overrideNote(int mode, List<String> cmd, List<String> extra) {
    if (mode != 1 || !hasKey(extra, "cohost") || "all".equals(policy(cmd))) return null;
    return "（附加内核参数里写了 cohost=，运行模式选项没起作用）";
  }

  /** 这次开机会不会把整个安卓放进同址（cohost=all：选了同址模式，或附加内核参数里写了 cohost=all）。自检用的 cohost=/路径 不算 */
  static boolean wantsCohostAll(int mode, List<String> extra) {
    String p = policy(extra);
    return p != null ? p.equals("all") : mode == 1;
  }

  /**
   * 客户机的 vsync 频率：命令行里最后一个 androidboot.qemu.vsync=N（合成 HAL 读它当刷新率，没写就是 60）。
   * VmScreen 用它给 SurfaceView 的 surface 报「我这个画面是 N 帧/秒」。N 不在 1..240 就当没写。
   */
  static int vsyncHz(List<String> args) {
    int hz = 60;
    for (String a : args) {
      if (!a.startsWith("androidboot.qemu.vsync=")) continue;
      try {
        int n = Integer.parseInt(a.substring(23).trim());
        hz = n >= 1 && n <= 240 ? n : 60;
      } catch (NumberFormatException e) {
        hz = 60;
      }
    }
    return hz;
  }
}
