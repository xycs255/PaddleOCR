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

    // 厂商系统的几个参数只跟着同址模式走：um_lock_nap_us 在安全模式里也会起作用
    List<String> mk = boot(0, "reboot_exit", "");
    eq(RunMode.injectMaker(mk, l("")), 0, "安全模式：不带");
    eq(mk, "[reboot_exit]", "安全模式的命令行不变");
    eq(RunMode.injectMaker(boot(1, "reboot_exit", "cohost=off"), l("cohost=off")), 0, "手写 cohost=off：不带");
    mk = boot(1, "reboot_exit", "um_lock_nap_us=0");
    eq(RunMode.injectMaker(mk, l("um_lock_nap_us=0")), 4, "同址模式：写了的那个不补");
    // 交接不原地空转：盖过「少睡多等」的 150，它另外两样不动；手写的最优先
    mk = boot(1, "reboot_exit", "");
    RunMode.injectAccel(k -> k.equals("accelWait"), mk, l(""));
    eq(RunMode.injectMaker(mk, l("")), 5, "五个都补");
    eq(mk.contains("cohost_park_us=0") && !mk.contains("cohost_park_us=150") && mk.contains("um_idle_poll_us=150") && mk.contains("cohost_prewake=1"), true, "只换 cohost_park_us");
    mk = boot(1, "reboot_exit", "cohost_park_us=80");
    RunMode.injectAccel(k -> k.equals("accelWait"), mk, l("cohost_park_us=80"));
    RunMode.injectMaker(mk, l("cohost_park_us=80"));
    eq(mk.contains("cohost_park_us=80") && !mk.contains("cohost_park_us=0") && !mk.contains("cohost_park_us=150"), true, "手写了 cohost_park_us：用手写的");
    mk = boot(1, "reboot_exit", "um_lock_nap_us=0");
    RunMode.injectMaker(mk, l("um_lock_nap_us=0"));
    eq(mk.contains("um_lock_nap_us=100"), false, "附加参数优先");
    eq(mk.contains("cohost_shoot_skip=1"), true, "别的照补");

    // v121 fork 实验开关：cohost_spawn_spin / cohost_spawn_cpus / um_tlb_batch（开发者选项，默认关）
    List<String> fk = l("mem=1M");
    eq(RunMode.injectKnobs(false, RunMode.FORK_SPIN_ARGS, fk, l("")), 0, "fork 实验关：不补");
    eq(RunMode.injectKnobs(false, RunMode.FORK_PIN_ARGS, fk, l("")), 0, "fork 绑核实验关：不补");
    eq(fk, "[mem=1M]", "fork 实验关：命令行不变");
    eq(RunMode.injectKnobs(true, RunMode.FORK_SPIN_ARGS, fk, l("")), 1, "spin 开：补一个");
    eq(fk, "[mem=1M, cohost_spawn_spin=2000]", "只开 spin：不带 cpus（两个分开开关）");
    eq(RunMode.injectKnobs(true, RunMode.FORK_SPIN_ARGS, fk, l("")), 0, "已经有了：不补第二份");
    eq(RunMode.injectKnobs(true, RunMode.FORK_PIN_ARGS, fk, l("")), 1, "绑核开：补一个");
    eq(fk, "[mem=1M, cohost_spawn_spin=2000, cohost_spawn_cpus=-1]", "两个都开：spin 和 cpus");
    fk = l("mem=1M");
    eq(RunMode.injectKnobs(true, RunMode.FORK_SPIN_ARGS, fk, l("cohost_spawn_spin=0 loglevel=7")), 0, "附加参数里写了 spin=0：不补");
    eq(RunMode.injectKnobs(true, RunMode.FORK_PIN_ARGS, fk, l("cohost_spawn_spin=0 loglevel=7")), 1, "绑核另一个照补");
    eq(fk, "[mem=1M, cohost_spawn_cpus=-1]", "附加参数优先");
    fk = l("mem=1M");
    eq(RunMode.injectKnobs(true, RunMode.TLB_BATCH_ARGS, fk, l("")), 1, "um_tlb_batch 开：补");
    eq(fk, "[mem=1M, um_tlb_batch=1]", "um_tlb_batch=1");
    eq(RunMode.injectKnobs(true, RunMode.TLB_BATCH_ARGS, l("mem=1M"), l("um_tlb_batch=0")), 0, "附加参数里写 um_tlb_batch=0：优先，不补");
    eq(RunMode.knobValue(l("a=1 cohost_spawn_spin=500 cohost_spawn_spin=9"), "cohost_spawn_spin"), "500", "第一个为准");
    eq(RunMode.knobValue(l("a=1"), "cohost_spawn_spin"), null, "没写：null");
    eq(RunMode.knobValue(l("xcohost_spawn_spin=5"), "cohost_spawn_spin"), null, "key 要整个相等");
    eq(RunMode.forkTuneNote(l("mem=1M")), null, "没开：没有说明行");
    eq(RunMode.forkTuneNote(l("cohost_spawn_spin=0 cohost_spawn_cpus=0 um_tlb_batch=0")), null, "都写 0：没有说明行");
    eq(RunMode.forkTuneNote(l("cohost_spawn_spin=2000 cohost_spawn_cpus=-1 um_tlb_batch=1")), "cohost_spawn_spin=2000 cohost_spawn_cpus=-1 um_tlb_batch=1", "三个都开");
    eq(RunMode.forkTuneNote(l("um_tlb_batch=1")), "um_tlb_batch=1", "只开批量");
    fk = l("mem=1M kimage=shared cohost_layout=1 cohost=all");
    RunMode.injectKnobs(true, RunMode.FORK_SPIN_ARGS, fk, l(""));
    eq(RunMode.label(fk, l("")), "同址模式（cohost=all）", "fork 实验不改运行模式名");

    // GSI 应急：vm.bpf_skip（开发者选项，默认关）
    List<String> cm = l("mem=1M seccomp=on");
    eq(RunMode.injectBpfSkip(false, cm, l("")), false, "bpf_skip 选项关：不补");
    eq(cm, "[mem=1M, seccomp=on]", "bpf_skip 选项关：命令行不变");
    eq(RunMode.injectBpfSkip(true, cm, l("loglevel=7")), true, "bpf_skip 选项开：补");
    eq(cm, "[mem=1M, seccomp=on, vm.bpf_skip=1]", "bpf_skip 选项开：补 vm.bpf_skip=1");
    eq(RunMode.injectBpfSkip(true, cm, l("")), false, "命令行里已经有了：不补第二个");
    cm = l("mem=1M");
    eq(RunMode.injectBpfSkip(true, cm, l("vm.bpf_skip=0")), false, "附加内核参数里写了 vm.bpf_skip=0：优先，不补");
    eq(cm, "[mem=1M]", "附加参数优先时命令行不变");
    eq(RunMode.injectBpfSkip(true, l("mem=1M vm.bpf_skip_x=1"), l("")), true, "别的 vm.bpf_skip_x 不算同一个 key");
    // bpfSkipOn 和 vinit.c 的 bpf_skip_on 一致：取第一个，1 / on / true 或不带 = 为开
    eq(RunMode.bpfSkipOn(l("mem=1M")), false, "没写：关");
    eq(RunMode.bpfSkipOn(l("vm.bpf_skip=1")), true, "=1 开");
    eq(RunMode.bpfSkipOn(l("vm.bpf_skip=on")), true, "=on 开");
    eq(RunMode.bpfSkipOn(l("vm.bpf_skip=true")), true, "=true 开");
    eq(RunMode.bpfSkipOn(l("vm.bpf_skip")), true, "只写 key 开");
    eq(RunMode.bpfSkipOn(l("vm.bpf_skip=0")), false, "=0 关");
    eq(RunMode.bpfSkipOn(l("vm.bpf_skip=2")), false, "=2 不认识：关");
    eq(RunMode.bpfSkipOn(l("vm.bpf_skip=0 vm.bpf_skip=1")), false, "第一个为准");
    eq(RunMode.bpfSkipOn(l("xvm.bpf_skip=1 vm.bpf_skip_x=1")), false, "key 要整个相等");
    // 和运行模式互不影响：同址模式 + 应急，两组参数都在
    c = boot(1, "mem=1M", "");
    RunMode.injectBpfSkip(true, c, l(""));
    eq(c, "[mem=1M, kimage=shared, cohost_layout=1, cohost=all, vm.bpf_skip=1]", "同址模式 + bpf_skip");
    eq(RunMode.label(c, l("")), "同址模式（cohost=all）", "bpf_skip 不改运行模式名");

    // 同址加速（开发者选项，默认都关）：最后是 cohost=all 才补，附加参数按 key 优先，和旧的 um_tlb_batch 开关不重复
    c = boot(1, "mem=1M", "");
    eq(RunMode.injectAccel(k -> false, c, l("")), "[]", "加速都关：没有");
    eq(c, "[mem=1M, kimage=shared, cohost_layout=1, cohost=all]", "加速都关：命令行不变");
    RunMode.injectKnobs(true, RunMode.TLB_BATCH_ARGS, c, l(""));
    eq(RunMode.injectAccel(k -> k.equals("accelLazy"), c, l("cohost_around=4")), "[新进程按需映射]", "开一项");
    eq(c, "[mem=1M, kimage=shared, cohost_layout=1, cohost=all, um_tlb_batch=1, cohost_lazy=1]", "um_tlb_batch 不重复，附加参数里写的不补");
    c = l("mem=1M");
    eq(RunMode.injectAccel(k -> true, c, l("")), "[]", "安全模式不补");
    c = l("mem=1M cohost=all");
    eq(RunMode.injectAccel(k -> true, c, l("cohost=off")), "[]", "附加参数关了同址：不补");
    eq(c, "[mem=1M, cohost=all]", "不补时命令行不变");
    eq(RunMode.accelNote(l("cohost_svc=1 cohost_tmpl=0 um_idle_poll_us=150")), "系统调用直达（cohost_svc=1）、少睡多等（um_idle_poll_us=150）", "日志里写开着哪些");
    eq(RunMode.accelNote(l("um_tlb_batch=1")), null, "只有旧开关：写在 fork 实验那行");

    // 只同步改过的页（默认开，不是加速）：关掉才带 cohost_sync=0，只在同址模式
    c = boot(1, "mem=1M", "");
    eq(RunMode.injectSyncOff(true, c, l("")), false, "开：什么都不带");
    eq(RunMode.injectSyncOff(false, c, l("")), true, "关：带");
    eq(c, "[mem=1M, kimage=shared, cohost_layout=1, cohost=all, cohost_sync=0]", "cohost_sync=0");
    eq(RunMode.injectSyncOff(false, l("mem=1M"), l("")), false, "安全模式不带");
    eq(RunMode.injectSyncOff(false, l("mem=1M cohost=all"), l("cohost_sync=1")), false, "附加参数优先");

    // 系统文件直接映射（默认关）：认不出来的算关；附加参数优先；它和加速一起关，但不在加速的清单里（逐项测试不会打开它）
    eq(RunMode.directMode(0) + " " + RunMode.directMode(1) + " " + RunMode.directMode(2) + " " + RunMode.directMode(3) + " " + RunMode.directMode(-1), "0 1 2 0 0", "directMode");
    eq(RunMode.DIRECT_NAME.length, 3, "每个值一个名字");
    c = l("mem=1M");
    eq(RunMode.injectKnobs(true, l("um_direct=1 um_direct_store=/x"), c, l("um_direct=0")), 1, "写了 um_direct=0 就是关");
    eq(c, "[mem=1M, um_direct_store=/x]", "附加参数里写的不补");
    for (RunMode.Accel x : RunMode.ACCEL) eq(RunMode.hasKey(x.args, RunMode.DIRECT_ARG), false, "不在加速里：" + x.title);

    if (fail == 0) System.out.println("RunModeTest: all passed");
    else System.exit(1);
  }
}
