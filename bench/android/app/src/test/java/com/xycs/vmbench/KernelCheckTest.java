package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.junit.Test;

/** 内核能力：读 kcheck 的输出、说成人话、存盘再读、测试内核不正常时怎么说 */
public class KernelCheckTest {
  private static final String PART = "KC miss part sched.uclamp api=31-99 sched_setattr uclamp errno=95 | 按任务调频提示";
  private static final String ASHMEM = "KC miss fatal sys.memfd_ashmem_size api=36-99 ASHMEM_GET_SIZE errno=25 | libcutils 认不出 memfd";
  private static final String GUESS = "KC miss fatal net.bpf4_new api=35-99 connect4 never ran | netd 挂着程序时（推断）";
  private static final String EXIT = "vinit: kcheck exit 0\nvinit: kcheck 完，关机";

  /** 和 kcheck 打的一样：每项先 run，再说结果；给几行就是几项 */
  private static String out(String... results) {
    StringBuilder b = new StringBuilder("[    0.100000] Linux version 7.2\nvinit: kcheck 开始\nKC begin api=0 rows=" + (results.length + 1) + "\nKC run a.ok \n");
    for (String r : results) b.append("KC run ").append(r.split(" ")[3]).append(" \n").append(r).append('\n');
    return b.toString();
  }

  /** 最后那行：各种结果的项数，接着是 vinit 的话 */
  private static String end(String... results) {
    int[] n = new int[4];
    for (String r : results) n[r.startsWith("KC skip") ? 2 : r.startsWith("KC stuck") ? 3 : r.startsWith("KC miss fatal") ? 0 : 1]++;
    return "KC done api=0 ok=1 fatal=" + n[0] + " part=" + n[1] + " skip=" + n[2] + " stuck=" + n[3] + " ms=900\n" + EXIT;
  }

  private static String all(String... results) {
    return out(results) + end(results);
  }

  private static KernelCheck.Report read(String text, String end, int code) {
    KernelCheck.Report r = new KernelCheck.Report(1_700_000_000_000L, "140", "安全模式");
    for (String l : text.split("\n")) r.line(l + "\r");
    r.end = end;
    r.code = code;
    return r;
  }

  private static KernelCheck.Report ended(String text) {
    return read(text, KernelCheck.Report.ENDED, 0);
  }

  @Test public void onlyFunctionsMissing() {
    KernelCheck.Report r = ended(all(PART));
    assertTrue(r.complete());
    assertFalse(r.bad());
    assertEquals("[没发现缺开机必需的（只查清单里的，不保证一定能开机）, 另外缺 1 项，只少一部分功能（或者说不准）]", r.lines().toString());
    String t = r.full();
    assertTrue(t, t.contains("试了 2/2 项") && t.contains("sched.uclamp（安卓 12 起）按任务调频提示：sched_setattr uclamp errno=95"));
    assertFalse("摘要里不放只少功能的", r.section().contains("uclamp"));
  }

  @Test public void saysWhichVersionsCannotBoot() {
    KernelCheck.Report r = ended(all(ASHMEM, GUESS, PART));
    assertTrue(r.bad());
    assertEquals("安卓 16、17 缺开机必需的内核能力，多半开不了机", r.summary());
    // 16、17 已经说过了，推断的那句只说剩下的
    assertEquals("安卓 15 缺的可能让它开不了机（照代码推断的，没有实例）", r.lines().get(1));
    assertFalse(r.lines().toString(), r.lines().toString().contains("安卓 14"));
    assertTrue(r.section(), r.section().contains("sys.memfd_ashmem_size（安卓 16 起）"));
    r = ended(all("KC miss fatal init.x api=29-33 write errno=5 | init 写不成就重启"));
    assertEquals("安卓 10、11、12、12L、13 缺开机必需的内核能力，多半开不了机", r.summary());
    assertTrue(r.full(), r.full().contains("init.x（安卓 10–13）"));
  }

  /** 安卓 14 能开机，所以它也要的报了缺就是标错了：第一句（提示和通知只有这句）就要这么说，不能说哪版开不了机 */
  @Test public void aMissThatCoversAndroid14IsProbablyAWrongLabel() {
    String wrong = "KC miss fatal sys.memfd api=29-99 F_SEAL_FUTURE_WRITE errno=22 | 共享内存", said = "说不准：有 1 项标成开机必需的报了缺，可安卓 14 也要它、又能在这个内核上开机，多半是标错了，请复制结果发给开发者";
    KernelCheck.Report r = ended(all(wrong));
    assertEquals("[" + said + "]", r.lines().toString());
    assertTrue(r.bad());
    assertTrue(r.section(), r.section().contains("报了缺，多半是标错了\n  sys.memfd（安卓 10 起）") && !r.section().contains("缺的：开机必需"));
    // 真缺的还在前面，而且不带上 14 和别的版本
    r = ended(all(wrong, ASHMEM));
    assertEquals("[安卓 16、17 缺开机必需的内核能力，多半开不了机, " + said + "]", r.lines().toString());
    assertTrue(r.section(), r.section().contains("缺的：开机必需\n  sys.memfd_ashmem_size"));
  }

  /** 没试成的、卡住的开机必需项：不能说「没发现缺」，也不能说成缺 */
  @Test public void unjudgedBootItemsAreNotGoodNews() {
    String skip = "KC skip fatal net.bpf4 api=29-99 no private network | netd 挂着程序时（推断）", hung = "KC stuck fatal sys.memfd api=29-99 hung 3s | 共享内存";
    KernelCheck.Report r = ended(all(skip));
    assertTrue(r.complete() && r.bad());
    assertEquals("[有 1 项开机必需的没法判断，不知道缺不缺]", r.lines().toString());
    assertTrue(r.section(), r.section().contains("没法判断的：开机必需\n  net.bpf4（安卓 10 起）netd 挂着程序时（推断）：no private network"));
    r = ended(all(hung, skip, PART));
    assertTrue(r.complete());
    assertEquals("[有 2 项开机必需的没法判断（其中 1 项卡住了），不知道缺不缺, 另外缺 1 项，只少一部分功能（或者说不准）]", r.lines().toString());
    assertTrue(r.full(), r.full().contains("卡住的：开机必需\n  sys.memfd（安卓 10 起）共享内存：hung 3s") && !r.full().contains("缺的：开机必需"));
    // 真缺的先说
    assertEquals("安卓 16、17 缺开机必需的内核能力，多半开不了机", ended(all(skip, ASHMEM)).summary());
    // 只影响功能的没判断出来：还是好消息
    r = ended(all("KC skip part sys.x api=33-99 no x | 某功能", "KC stuck part sys.y api=33-99 hung 3s | 某功能"));
    assertFalse(r.bad());
    assertEquals("[没发现缺开机必需的（只查清单里的，不保证一定能开机）, 还有 2 项只影响一部分功能的没法判断]", r.lines().toString());
    assertTrue(r.full(), r.full().contains("sys.x（安卓 13 起）某功能：no x"));
  }

  /** 自测的子进程被信号打死：不是缺，也不是标错了。这几行就是 kcheck-test.sh 里真程序打的 */
  @Test public void aCrashedProbeIsNotAMissingOne() {
    String t = "KC begin api=0 rows=6\nKC run a.ok \nKC run b.die \nKC crash fatal b.die api=29-99 signal 9 | 乙\nKC run c.miss \nKC miss fatal c.miss api=36-99 errno=1 | 丙\n"
        + "KC run d.die \nKC crash part d.die api=31-99 signal 11 | 丁\nKC run e.miss \nKC miss part e.miss api=29-99 errno=1 | 戊\nKC run f.skip \nKC skip fatal f.skip api=29-99 no x | 己\n"
        + "KC done api=0 ok=1 fatal=1 part=1 skip=1 stuck=0 crash=2 ms=9\n" + EXIT;
    KernelCheck.Report r = ended(t);
    assertTrue(r.complete() && r.bad());
    assertEquals("[安卓 16、17 缺开机必需的内核能力，多半开不了机, 有 2 项开机必需的没法判断（其中 1 项把自测程序弄崩了），不知道缺不缺, 另外缺 1 项，只少一部分功能（或者说不准）, 还有 1 项只影响一部分功能的没法判断]", r.lines().toString());
    assertTrue(r.full(), r.full().contains("把自测程序弄崩了的：开机必需\n  b.die（安卓 10 起）乙：signal 9\n") && r.full().contains("把自测程序弄崩了的：只影响一部分功能\n  d.die（安卓 12 起）丁：signal 11\n"));
    assertTrue(r.section(), r.section().contains("b.die") && !r.section().contains("d.die"));
    // 崩溃的那行丢了也要看得出来
    assertFalse(ended(t.replace("KC crash part d.die api=31-99 signal 11 | 丁\n", "")).complete());
    // 只有崩溃的：只说这个。安卓 15 起才要的不说开不了机，安卓 14 也要的不说标错了
    for (String api : new String[] {"35-99", "29-99"}) {
      r = ended("KC begin api=0 rows=1\nKC run a.b \nKC crash fatal a.b api=" + api + " signal 11 | 说明\nKC done api=0 ok=0 fatal=0 part=0 skip=0 stuck=0 crash=1 ms=9\n" + EXIT);
      assertTrue(r.complete() && r.bad());
      assertEquals("[有 1 项开机必需的没法判断（其中 1 项把自测程序弄崩了），不知道缺不缺]", r.lines().toString());
    }
    r = ended("KC begin api=0 rows=2\nKC run a.b \nKC crash fatal a.b api=29-99 signal 11 | x\nKC run c.d \nKC stuck fatal c.d api=29-99 hung 3s | y\nKC done api=0 ok=0 fatal=0 part=0 skip=0 stuck=1 crash=1 ms=9\n" + EXIT);
    assertEquals("有 2 项开机必需的没法判断（其中 1 项卡住了，1 项把自测程序弄崩了），不知道缺不缺", r.summary());
  }

  /** 有意不做的：不算缺，不提一句「缺几项」，单独放在最后。这几行也是 kcheck-test.sh 里真程序打的 */
  @Test public void leftOutOnPurposeIsNotMissing() {
    String t = "KC begin api=0 rows=4\nKC trace 0\nKC run a.ok \nKC run e.miss \nKC miss part e.miss api=29-99 errno=1 | 戊\nKC run g.off \nKC miss off g.off api=31-99 errno=1 | 庚\n"
        + "KC run h.off \nKC miss off h.off api=29-99 no x | 辛\nKC done api=0 ok=1 fatal=0 part=1 skip=0 stuck=0 crash=0 off=2 ms=9\n" + EXIT;
    KernelCheck.Report r = ended(t);
    assertTrue(r.complete());
    assertFalse(r.bad());
    assertEquals("[没发现缺开机必需的（只查清单里的，不保证一定能开机）, 另外缺 1 项，只少一部分功能（或者说不准）]", r.lines().toString());
    assertEquals(2, r.groups().size());
    KernelCheck.Group last = r.groups().get(1);
    assertTrue(last.off && last.list.size() == 2 && !last.fatal && !r.groups().get(0).off);
    assertTrue(r.full(), r.full().endsWith("有意不做的，不算缺\n  g.off（安卓 12 起）庚：errno=1\n  h.off（安卓 10 起）辛：no x\n"));
    assertFalse(r.section(), r.section().contains("有意不做"));
    // 只有它们：一项都不缺
    r = ended(t.replace("KC miss part e.miss api=29-99 errno=1 | 戊\n", "").replace("ok=1 fatal=0 part=1", "ok=2 fatal=0 part=0"));
    assertEquals("[没发现缺开机必需的（只查清单里的，不保证一定能开机）]", r.lines().toString());
    // 丢了一行也要看得出来
    assertFalse(ended(t.replace("KC miss off h.off api=29-99 no x | 辛\n", "")).complete());
    // 卡住、崩溃的照样说没法判断
    r = ended("KC begin api=0 rows=1\nKC run g.off \nKC crash off g.off api=29-99 signal 11 | 庚\nKC done api=0 ok=0 fatal=0 part=0 skip=0 stuck=0 crash=1 off=0 ms=9\n" + EXIT);
    assertTrue(r.complete());
    assertEquals("还有 1 项只影响一部分功能的没法判断", r.lines().get(1));
  }

  /** v141 的日志：没有 off= 和 KC trace，当时算「缺」的还是照当时的说 */
  @Test public void aLogOfV141StillReads() {
    KernelCheck.Report r = ended("KC begin api=0 rows=3\nKC run a.ok \nKC run fs.pstore \nKC miss part fs.pstore api=29-99 not registered | 上次崩溃的日志\n"
        + "KC run bpf.fn.kp.ktime_get_ns \nKC skip part bpf.fn.kp.ktime_get_ns api=35-99 prog type itself missing | 统计用的 bpf 程序要它\n"
        + "KC done api=0 ok=1 fatal=0 part=1 skip=1 stuck=0 crash=0 ms=9\n" + EXIT);
    assertTrue(r.complete());
    assertFalse(r.bad());
    assertEquals("[没发现缺开机必需的（只查清单里的，不保证一定能开机）, 另外缺 1 项，只少一部分功能（或者说不准）, 还有 1 项只影响一部分功能的没法判断]", r.lines().toString());
  }

  /** 跟踪类的 bpf 只在测试里开着：要说清楚平时是关的，没真跑过就不能说能用，空的表没试好也不能说靠它 */
  @Test public void tracingIsOnlyOnInTheTest() {
    String map = "KC run bpf.gpu_mem_map \n", run = "KC run bpf.run.tracepoint \n", on = "KC begin api=0 rows=2\nKC trace 1\n" + map + run;
    String done = "KC done api=0 ok=2 fatal=0 part=0 skip=0 stuck=0 crash=0 off=0 ms=9\n" + EXIT;
    String off = "跟踪类的 bpf 程序和性能分析（perf_event_open，simpleperf 要它）只在这次测试里打开，平时开机默认关着";
    String ran = "。跟踪程序真跑过了，能用", empty = "。安卓 16 QPR2 起要的 GPU 内存统计，平时靠一张空的表顶替";
    KernelCheck.Report r = ended(on + done);
    assertEquals("没发现缺开机必需的（只查清单里的，不保证一定能开机）", r.summary());
    assertEquals(off + ran + empty, r.lines().get(1));
    r = ended(on + "KC miss part bpf.run.tracepoint api=30-99 sched/sched_switch ran 0 times in 20 sleeps | x\n" + done.replace("ok=2 fatal=0 part=0", "ok=1 fatal=0 part=1"));
    assertEquals(off + empty, r.lines().get(2));
    // 开关关着，或者内核不认它：不提
    assertEquals(1, ended(on.replace("KC trace 1", "KC trace 0") + done).lines().size());
    // 内核停在它上面：两样都没试完，都不说
    r = read(on + "Kernel panic - not syncing: z", KernelCheck.Report.ENDED, 134);
    assertEquals("没测完：内核停了（panic），停在 bpf.run.tracepoint（第 2 项，共 2 项）", r.summary());
    assertEquals(off, r.lines().get(2));
    // 空表也补不成：安卓 16 QPR2 起开不了机，后面那句不能还说靠它
    String none = "KC miss fatal bpf.gpu_mem_map api=36-99 /bpf/bpfmaps errno=2 | GPU 内存统计的表\n";
    r = ended(on.replace(map, map + none) + done.replace("ok=2 fatal=0", "ok=1 fatal=1"));
    assertTrue(r.complete());
    assertEquals("[安卓 16、17 缺开机必需的内核能力，多半开不了机, " + off + ran + "。安卓 16 QPR2 起要靠一张空的表顶替，可这张表没补成]", r.lines().toString());
    // 没判断出来的：不说靠它
    r = ended(on.replace(map, map + none.replace("miss", "stuck")) + done.replace("ok=2", "ok=1").replace("stuck=0", "stuck=1"));
    assertTrue(r.complete());
    assertEquals(off + ran, r.lines().get(1));
  }

  /** JIT 和回调只在测试里开着：都好了也要说平时是关的，不好的那项本来就列在缺的里面 */
  @Test public void theJitIsOnlyOnInTheTest() {
    String len = "KC run bpf.jited_len \n", jit = "KC run bpf.jit \n", cb = "KC run bpf.callback \n", on = "KC begin api=0 rows=3\n" + len + jit + cb;
    String done = "KC done api=0 ok=3 fatal=0 part=0 skip=0 stuck=0 crash=0 off=0 ms=9\n" + EXIT, one = done.replace("ok=3", "ok=2").replace("part=0", "part=1");
    String off = "只在这次测试里打开，平时开机默认关着（开发与测试「编译 bpf 程序」）";
    assertEquals("[没发现缺开机必需的（只查清单里的，不保证一定能开机）, 编译 bpf 程序、bpf 回调" + off + "]", ended(on + done).lines().toString());
    // 名字开头一样的另一项缺了，不相干
    KernelCheck.Report r = ended(on.replace(len, len + "KC miss part bpf.jited_len api=36-99 jited_prog_len=0 | x\n") + one);
    assertEquals("编译 bpf 程序、bpf 回调" + off, r.lines().get(2));
    r = ended(on + "KC miss part bpf.callback api=37-99 callback returned 3, not 15 | bpf 的回调\n" + one);
    assertEquals("编译 bpf 程序" + off, r.lines().get(2));
    // 自测没过、内核没有这个开关、旧的自测程序没有这一项、没测完：都没打开过，或者说不准，不提
    for (String t : new String[] {on.replace(jit, jit + "KC miss part bpf.jit api=29-99 errno=5 off, the self test crashed | x\n") + one,
        on.replace(jit, jit + "KC skip part bpf.jit api=29-99 no um_bpf_jit | x\n") + done.replace("ok=3", "ok=2").replace("skip=0", "skip=1"),
        on.replace(jit, "KC run a.ok \n") + done, on}) {
      assertFalse(t, ended(t).lines().toString().contains(off));
    }
  }

  /** 跟踪程序数得对、也摘下来了，可内核那时报了错或者警告：不能说能用 */
  @Test public void tracingThatUpsetsTheKernelIsNotFine() {
    String head = "KC begin api=0 rows=3\nKC trace 1\nKC run sys.x \n", mid = "KC run bpf.run.tracepoint \n", tail = "KC run bpf.run.raw_tracepoint \n";
    String done = "KC done api=0 ok=3 fatal=0 part=0 skip=0 stuck=0 crash=0 off=0 ms=9\n", warn = "WARNING: CPU: 0 PID: 9 at kernel/x.c:1\n", bug = "BUG: scheduling while atomic: kcheck/9\n";
    for (String t : new String[] {head + mid + warn + tail + done, head + mid + tail + bug + done, head + mid + tail + done + warn}) {
      KernelCheck.Report r = ended(t + EXIT);
      assertTrue(r.complete());
      String l = r.lines().get(1);
      assertTrue(l, l.contains("内核报了错或者警告，先别当成能用") && !l.contains("真跑过了"));
    }
    // 前面的警告说过太多，这一句没记进清单，也要算
    StringBuilder b = new StringBuilder(head);
    for (int i = 0; i < 9; i++) b.append(warn);
    assertTrue(ended(b + mid + warn + tail + done + EXIT).lines().get(1).contains("先别当成能用"));
    // 更早的警告和它无关；更早的错误（BUG）之后就不好说了，两边都不说
    assertTrue(ended(head + warn + mid + tail + done + EXIT).lines().get(1).contains("真跑过了，能用"));
    String l = ended(head + bug + mid + tail + done + EXIT).lines().get(1);
    assertFalse(l, l.contains("能用"));
  }

  /** 能力有，内存里的内容却不对：不能混在「只少一部分功能」里 */
  @Test public void wrongDataComesFirst() {
    KernelCheck.Report r = ended(all("KC miss part sys.uffd_move api=36-99 DATA old place not empty, round 0 page 3 | ART 的 GC 搬内存页", PART));
    assertTrue(r.complete() && r.bad());
    assertEquals("内存里的内容不对（sys.uffd_move）：用到它的系统会把 App 的数据弄坏，请复制结果发给开发者", r.summary());
    assertTrue(r.lines().toString(), r.lines().contains("另外缺 1 项，只少一部分功能（或者说不准）"));
    assertTrue(r.section(), r.section().contains("内存里的内容不对\n  sys.uffd_move（安卓 16 起）"));
    // 只是没有这个能力：和别的一样
    r = ended(all("KC miss part sys.uffd_move api=36-99 UFFD_FEATURE_MOVE errno=22 | ART 的 GC 搬内存页"));
    assertFalse(r.bad());
  }

  @Test public void theCheckItselfCannotGoOn() {
    KernelCheck.Report r = ended(out(PART).replace("rows=2", "rows=9") + "KC stop sched.uclamp fork errno=11\nvinit: kcheck exit 1\nvinit: kcheck 完，关机");
    assertEquals("没测完：自测程序开不了子进程，后面的没试（sched.uclamp fork errno=11），停在 sched.uclamp（第 2 项，共 9 项）", r.summary());
    // vinit 起不了自测程序时的原话（gpu_said）
    r = ended("vinit: kcheck 开始\nvinit: kcheck fork 失败（Try again）\nvinit: kcheck 完，关机");
    assertEquals("[没测完：自测程序没能启动（fork 失败（Try again））]", r.lines().toString());
  }

  /** 控制台把换行分开写，别的 CPU 上内核的话会插到名字后面 */
  @Test public void aKernelMessageBehindTheNameIsNotPartOfIt() {
    String t = "KC begin api=0 rows=3\nKC run a.b \nKC run c.d[    2.100000] random: crng init done\n\nKC run e.f \nKC done api=0 ok=3 fatal=0 part=0 skip=0 stuck=0 ms=9\n" + EXIT;
    assertTrue(ended(t).complete());
    KernelCheck.Report r = ended(t.replace("[    2.100000] random: crng init done", " BUG: Bad page state"));
    assertEquals("[BUG: Bad page state（正在试 c.d）]", r.kernel.toString());
    r = read("KC begin api=0 rows=3\nKC run a.b Kernel panic - not syncing: z", KernelCheck.Report.ENDED, 134);
    assertTrue(r.panicked);
    assertEquals("没测完：内核停了（panic），停在 a.b（第 1 项，共 3 项）", r.summary());
    assertTrue(ended(t.replace("rows=3\n", "rows=3 random: x\n")).complete());
  }

  /** 最后那行说的项数和收到的对不上：有一行丢了，丢的可能就是缺的那项 */
  @Test public void aLostResultLineIsNoticed() {
    KernelCheck.Report r = ended(all(ASHMEM, PART).replace(ASHMEM + "\n", ""));
    assertEquals("没测完：自测程序的输出不全（收到 3 项，共 3 项）", r.summary());
    assertEquals("试过的里面，没有缺开机必需的", r.lines().get(1));
  }

  @Test public void linesTheResultNeedsAreKeptPastTheLimit() {
    KernelCheck.Keep k = new KernelCheck.Keep();
    for (String l : new String[] {"KC run a.b \r", "KC done api=0", "vinit: kcheck exit 0", "[    3.0] Kernel panic - not syncing: z", "xKC miss fatal a"}) assertTrue(l, k.keep(l));
    assertFalse(k.keep("WARNING: CPU: 0 PID: 9 at kernel/x.c:1"));
    assertTrue(k.keep("[    3.0] BUG: Bad page state\r"));
    assertFalse("刷屏的可能就是它，只留第一句", k.keep("[    3.0] BUG: Bad page state\r"));
    assertTrue(k.keep("KC run c.d "));
    // 跟踪程序真跑时的警告决定能不能说能用：也留第一句
    assertTrue(k.keep("KC run bpf.run.tracepoint "));
    assertTrue(k.keep("[    3.0] WARNING: CPU: 0 PID: 9 at kernel/x.c:1\r"));
    assertFalse(k.keep("[    3.0] WARNING: CPU: 0 PID: 9 at kernel/x.c:1\r"));
    assertFalse(k.keep("random: x"));
  }

  @Test public void aCrashNamesTheProbe() {
    String t = out(PART) .replace("rows=2", "rows=214") + "KC run bpf.sk_storage\n[    3.200000] Unable to handle kernel paging request\n[    3.210000] Internal error: Oops: 96000004\n"
        + "[    3.300000] Kernel panic - not syncing: Fatal exception";
    KernelCheck.Report r = read(t, KernelCheck.Report.ENDED, 134);
    assertTrue(r.bad());
    assertEquals("没测完：内核出错（BUG / Oops），停在 bpf.sk_storage（第 3 项，共 214 项）", r.summary());
    assertEquals("试过的里面，没有缺开机必需的", r.lines().get(1));
    assertEquals("[Internal error: Oops: 96000004（正在试 bpf.sk_storage）, Kernel panic - not syncing: Fatal exception（正在试 bpf.sk_storage）]", r.kernel.toString());
    // 探测完才出的错不赖最后一项
    r = ended(all(PART) + "\n[    9.000000] BUG: Bad page state");
    assertEquals("[BUG: Bad page state]", r.kernel.toString());
    assertTrue(r.lines().toString(), r.lines().toString().contains("测完了，但中途内核报过错"));
    // 只警告：留着，不算没测完
    r = ended(out(PART).replace("KC miss", "WARNING: CPU: 0 PID: 9 at kernel/x.c:1\nKC miss") + end(PART));
    assertFalse(r.bad());
    assertEquals("[WARNING: CPU: 0 PID: 9 at kernel/x.c:1（正在试 sched.uclamp）]", r.kernel.toString());
  }

  @Test public void otherWaysNotToFinish() {
    String some = out(PART).replace("rows=2", "rows=9"), at = "，停在 sched.uclamp（第 2 项，共 9 项）";
    assertEquals("没测完：3 分钟没有结果，停掉了（多半是内核卡住了）" + at, read(some, KernelCheck.Report.LATE, -1).summary());
    assertEquals("没测完：自测程序 2 分钟没跑完" + at, ended(some + "vinit: kcheck timeout").summary());
    assertEquals("没测完：自测程序被信号 11 结束了" + at, ended(some + "vinit: kcheck signal 11").summary());
    assertEquals("没测完：测试内核被手机系统杀掉了" + at, read(some, KernelCheck.Report.ENDED, 137).summary());
    assertEquals("没测完：测试内核自己停了（退出码 1）" + at, read(some, KernelCheck.Report.ENDED, 1).summary());
    assertEquals("没测完：中途取消了" + at, read(some, KernelCheck.Report.CANCEL, 0).summary());
    assertEquals("没测完：中途 App 没了" + at, read(some, null, 0).summary());
    assertEquals("说完了，可中间少了几项", "没测完：自测程序的输出不全（收到 2 项，共 9 项）", ended(some + end(PART)).summary());
    // 一项都没试：不说「没有缺的」
    KernelCheck.Report r = ended("vinit: kcheck 开始\nvinit: exec /kcheck 失败\nvinit: kcheck exit 127");
    assertEquals("[没测完：这个 APK 里的测试内核没带自测程序]", r.lines().toString());
    assertEquals("[没测完：内核停了（panic）]", ended("Kernel panic - not syncing: No working init found").lines().toString());
    r = read(some, null, 0);
    r.running = true;
    assertEquals("[正在测" + at + "]", r.lines().toString());
    assertFalse(r.bad());
    // 测完了只是关不了机：结果照样算
    r = read(all(PART), KernelCheck.Report.STUCK, -1);
    assertEquals("没发现缺开机必需的（只查清单里的，不保证一定能开机）", r.summary());
    assertTrue(r.lines().toString(), r.lines().toString().contains("关不了机"));
  }

  @Test public void theLogIsTheResult() throws Exception {
    File f = File.createTempFile("kcheck", ".log");
    try {
      KernelCheck.Report h = new KernelCheck.Report(5, "1\t40", "x");
      String body = h.headLine() + "\n启动：mem=1M\n" + all(ASHMEM) + "\n";
      h.end = KernelCheck.Report.ENDED;
      h.ms = 1234;
      Files.write(f.toPath(), (body + h.tailLine() + "\n").getBytes(StandardCharsets.UTF_8));
      KernelCheck.Report r = KernelCheck.Report.load(f);
      assertNotNull(r);
      assertEquals("5 1 40 x ended 0 1234", r.time + " " + r.app + " " + r.env + " " + r.end + " " + r.code + " " + r.ms);
      assertTrue(r.complete());
      assertEquals(1, r.misses.size());
      // 没有末尾那行 = 中途没了
      Files.write(f.toPath(), body.getBytes(StandardCharsets.UTF_8));
      assertNull(KernelCheck.Report.load(f).end);
      Files.write(f.toPath(), "别的文件\n".getBytes(StandardCharsets.UTF_8));
      assertNull(KernelCheck.Report.load(f));
      Files.write(f.toPath(), new byte[0]);
      assertNull(KernelCheck.Report.load(f));
    } finally {
      f.delete();
    }
    assertNull(KernelCheck.Report.load(f));
  }

  // ---- 起进程那一层：内核换成 sh ----

  private static final class Fake implements CohostCheck.Host {
    final String sh;
    boolean cancel;
    Process p;

    Fake(String sh) {
      this.sh = sh;
    }

    @Override public Process start(CohostCheck.Step s) throws IOException {
      if (sh == null) throw new IOException("exec 被拒绝");
      assertEquals("[vm.kcheck=only, um_bpf_trace=1, vmbatt=1, um_cpu_policy=4320000, um_psi_any=1]", s.args.toString());
      return p = new ProcessBuilder("sh", "-c", sh).redirectErrorStream(true).start();
    }
    @Override public void kill(Process p, boolean hard) {
      if (hard) p.destroyForcibly();
      else p.destroy();
    }
    @Override public void progress(int i, CohostCheck.Step s) throws IOException {
      if (cancel) throw new GuestShell.Cancelled();
    }
    @Override public void save(CohostCheck.Report r) {}
    @Override public void line(int i, CohostCheck.Step s, String line) {}
    @Override public long now() { return System.nanoTime() / 1_000_000; }
  }

  private static KernelCheck.Report run(Fake f) {
    CohostCheck c = KernelCheck.runner(f);
    assertEquals(KernelCheck.LIMIT_MS, c.stepMs);
    c.stepMs = 1500;
    c.offMs = 400;
    c.softMs = 300;
    c.tick = 20;
    KernelCheck.Report r = KernelCheck.run(c, new KernelCheck.Judge(new KernelCheck.Report(1, "140", "")));
    if (f.p != null) assertFalse("进程不能留着", f.p.isAlive());
    return r;
  }

  @Test public void theProcessAlwaysEnds() {
    String some = "echo 'KC begin api=0 rows=2'; echo 'KC run a.b'; ";
    KernelCheck.Report r = run(new Fake(some + "echo 'KC run c.d'; echo 'KC done api=0 ok=2 fatal=0 part=0 skip=0 stuck=0 ms=1'; echo 'vinit: kcheck exit 0'"));
    assertTrue(r.lines().toString(), r.complete() && r.end.equals(KernelCheck.Report.ENDED));
    r = run(new Fake(some + "trap '' TERM; while :; do sleep 0.1; done"));
    assertEquals(KernelCheck.Report.LATE, r.end);
    assertTrue(r.summary(), r.summary().endsWith("停在 a.b（第 1 项，共 2 项）"));
    r = run(new Fake(some + "echo 'Kernel panic - not syncing: z'; exec sleep 30"));
    assertEquals("没测完：内核停了（panic），停在 a.b（第 1 项，共 2 项）", r.summary());
    r = run(new Fake(some + "echo 'KC run c.d'; echo 'KC done api=0 ok=2 fatal=0 part=0 skip=0 stuck=0 ms=1'; echo 'vinit: kcheck exit 0'; exec sleep 30"));
    assertTrue(r.complete() && r.end.equals(KernelCheck.Report.STUCK));
    r = run(new Fake(null));
    assertEquals("[没测完：测试内核起不来：exec 被拒绝]", r.lines().toString());
    Fake f = new Fake("exec sleep 30");
    f.cancel = true;
    assertEquals(KernelCheck.Report.CANCEL, run(f).end);
  }
}
