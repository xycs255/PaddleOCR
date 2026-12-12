package com.xycs.vmbench;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * RunMode（运行模式的参数逻辑）的测试：
 * javac -encoding UTF-8 -d /tmp/runmode app/src/main/java/com/xycs/vmbench/RunMode.java tools/RunModeTest.java
 * java -cp /tmp/runmode com.xycs.vmbench.RunModeTest
 */
public final class RunModeTest {
  static int fail;

  static void eq(Object got, Object want, String what) {
    if (!String.valueOf(got).equals(String.valueOf(want))) {
      fail++;
      System.out.println("FAIL " + what + ": got " + got + ", want " + want);
    }
  }

  static List<String> l(String s) {
    return new ArrayList<>(Arrays.asList(s.trim().split("\\s+")));
  }

  /** 模拟开机：返回最终命令行 */
  static List<String> boot(int mode, String base, String extra) {
    List<String> cmd = l(base), ex = l(extra);
    RunMode.inject(mode, cmd, ex);
    for (String a : ex) if (!a.isEmpty() && !cmd.contains(a)) cmd.add(a);
    return cmd;
  }

  public static void main(String[] a) {
    eq(RunMode.argKey("cohost=all"), "cohost", "argKey");
    eq(RunMode.argKey("reboot_exit"), "reboot_exit", "argKey 无等号");
    eq(RunMode.hasKey(l("cohost_layout=1 x"), "cohost"), false, "cohost 不等于 cohost_layout");
    eq(RunMode.hasKey(l("cohost=off"), "cohost"), true, "hasKey 带值");
    eq(RunMode.hasKey(l("cohost"), "cohost"), true, "hasKey 不带值");
    eq(RunMode.hasKey(l("cohost_test=20"), "cohost"), false, "cohost_test 不算");

    // 客户机 vsync：最后一个 androidboot.qemu.vsync=N，没有或不合法就是 60
    eq(RunMode.vsyncHz(l("mem=1M seccomp=on")), 60, "没写 vsync 是 60");
    eq(RunMode.vsyncHz(l("androidboot.qemu.vsync=30")), 30, "vsync=30");
    eq(RunMode.vsyncHz(l("androidboot.qemu.vsync=40 x androidboot.qemu.vsync=45")), 45, "取最后一个");
    eq(RunMode.vsyncHz(l("androidboot.qemu.vsync=0")), 60, "0 不合法，回到 60");
    eq(RunMode.vsyncHz(l("androidboot.qemu.vsync=abc")), 60, "不是数字，回到 60");
    eq(RunMode.vsyncHz(l("androidboot.qemu.vsync=999")), 60, "太大，回到 60");
    eq(RunMode.vsyncHz(l("androidboot.qemu.vsync=30 androidboot.qemu.vsync=x")), 60, "最后一个坏了就是 60（不沿用前面的）");
    eq(RunMode.vsyncHz(l("qemu.vsync=30")), 60, "没有 androidboot. 前缀的不算");

    // 安全模式：什么都不加
    List<String> c = boot(0, "mem=1M seccomp=on", "");
    eq(c, "[mem=1M, seccomp=on]", "安全模式不加东西");
    eq(RunMode.label(c, l("")), "安全模式（seccomp）", "安全模式名");
    // 同址模式、附加参数为空
    c = boot(1, "mem=1M seccomp=on", "");
    eq(c, "[mem=1M, seccomp=on, kimage=shared, cohost_layout=1, cohost=all]", "同址模式补三个");
    eq(RunMode.label(c, l("")), "同址模式（cohost=all）", "同址模式名");
    eq(RunMode.overrideNote(1, c, l("")), "null", "没有覆盖说明");
    // 附加参数里已经写了完整三个：各只留一份
    c = boot(1, "mem=1M", "kimage=shared cohost_layout=1 cohost=all");
    eq(c, "[mem=1M, kimage=shared, cohost_layout=1, cohost=all]", "不重复");
    eq(RunMode.label(c, l("kimage=shared cohost_layout=1 cohost=all")), "同址模式（cohost=all，来自附加内核参数）", "来源");
    // cohost=off 优先
    c = boot(1, "mem=1M", "cohost=off");
    eq(c, "[mem=1M, cohost=off]", "off 时整套都不补，命令行就是安全模式的");
    eq(RunMode.label(c, l("cohost=off")), "安全模式（seccomp）", "off 是安全模式");
    eq(RunMode.overrideNote(1, c, l("cohost=off")).contains("没起作用"), true, "覆盖说明");
    // 自定义策略
    c = boot(1, "mem=1M", "cohost=/cohost-hello");
    eq(RunMode.label(c, l("cohost=/cohost-hello")), "自定义同址（cohost=/cohost-hello，来自附加内核参数）", "自定义");
    eq(c.contains("cohost=all"), false, "不会有两个 cohost=");
    // 同址测试开关已带 kimage/cohost_layout
    c = boot(1, "mem=1M kimage=shared cohost_layout=1 cohost_test=20", "");
    eq(c, "[mem=1M, kimage=shared, cohost_layout=1, cohost_test=20, cohost=all]", "和测试开关不重复");
    // wantsCohost
    eq(RunMode.wantsCohostAll(0, l("")), false, "安全不要同址");
    eq(RunMode.wantsCohostAll(1, l("")), true, "同址要");
    eq(RunMode.wantsCohostAll(1, l("cohost=off")), false, "同址但 off");
    eq(RunMode.wantsCohostAll(0, l("cohost=all")), true, "安全但手写 cohost=all");
    eq(RunMode.wantsCohostAll(0, l("loglevel=7")), false, "无关参数");
    eq(RunMode.wantsCohostAll(0, l("cohost=/cohost-hello")), false, "自检用的 cohost=/路径 不算整个安卓进同址");
    eq(RunMode.wantsCohostAll(1, l("cohost=/cohost-hello")), false, "同址选项被自检参数覆盖也不算");

    // 摘要第一行的「内核用户态」不能用运行模式的名字
    eq(RunMode.userModeHeader("seccomp"), "内核用户态：seccomp", "摘要头：seccomp");
    eq(RunMode.userModeHeader("cohost=all"), "内核用户态：cohost=all", "摘要头：cohost");
    eq(RunMode.userModeHeader("seccomp").contains("安全模式"), false, "摘要头里没有「安全模式」");

    if (fail == 0) System.out.println("RunModeTest: all passed");
    else System.exit(1);
  }
}
