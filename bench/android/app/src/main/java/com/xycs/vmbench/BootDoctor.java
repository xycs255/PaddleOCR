package com.xycs.vmbench;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * 没到桌面以后怎么办：看原因（{@link BootVerdict}）决定再开一次时先不带哪一样，还是停下来说清楚。用户点一次开机一个对象，只有纯逻辑。
 * 第一次总是原样再开：碰巧失败一次，不能就把 KernelSU 之类的去掉、还一直记着。
 *
 * <p>只会少带 App 自己加上去的东西（{@link Remedy}），而且只管那一次的命令行和临时的 ramdisk：不写 /data、init_boot 和用户的设置，
 * 不格式化，不听系统的「清空数据」。所以每一样不用它就退回去了。
 *
 * <p>和另外两个看护的分工：GPU 直通开着时，看不出是系统自己的毛病就总是先怪它（{@link GpuGuard} 自己记，之后一直用兼容图形）；{@link CohostGuard} 只管
 * 到过桌面的那次；其余没到桌面的都归这里。
 */
final class BootDoctor {
  /** 能少带的东西。ADRENO 是直通还在、只把手机自带的驱动换成 Turnip；AGAIN 是什么都不变再开一次，看是不是碰巧；BACK 是什么都带上，只在平时用的是记着的办法时才有 */
  enum Remedy {
    ADRENO("换回 Turnip 驱动"), GPU("兼容图形"), DIRECT("不带「系统文件直接映射」"), ACCEL("不带同址加速"), BATTERY("不带虚拟电池"), JIT("不编译 bpf 程序"), MODEM("不带虚拟基带"), PARTS("不带底层分区"), AGAIN("原样再开"), SAFE("安全模式"), RAMDISK("不带 KernelSU"), ARGS("不带附加内核参数"), BACK("原来的方式");

    final String title;

    Remedy(String title) {
      this.title = title;
    }
  }

  /** 用户点一次开机，最多自动再开这么多次，不管每次开了多久 */
  static final int MAX = 3;
  static final String TAG = "自动恢复：", ASK = "请复制诊断摘要发给开发者";

  /** 接着怎么办。again = 再开一次；remedy = 换哪一样（again 是 false 时：还没轮到试的下一样）；text 给人看 */
  static final class Plan {
    final boolean again;
    final Remedy remedy;
    final String text;
    /** 换的是上次能开以后改过的那几样（{@link #changed}）：直通那次就带着，这次不怪它 */
    boolean whole;

    Plan(boolean again, Remedy remedy, String text) {
      this.again = again;
      this.remedy = remedy;
      this.text = text;
    }
  }

  /** 这次先不带的 */
  final Set<Remedy> off = EnumSet.noneOf(Remedy.class);
  final Set<Remedy> tried = EnumSet.noneOf(Remedy.class);
  /** 每次没开成的情况，一次一行 */
  final List<String> steps = new ArrayList<>();
  String evidence = "";
  /** 带着模拟的 Wi-Fi 没开到桌面：这一路再开都不带（{@link WifiSet#skip}），所以后面几次换的、怪的都和它无关 */
  boolean noWifi;
  /** 第一次没开成的那次的完整日志（logs 里的文件名）：后面几次多半已经换过东西，要看的是它 */
  String log = "";
  private int boots;
  /**
   * 这次能去掉的加速只有默认就开着的通用加速（{@link CommonTune}），没有用户自己打开的。每台原版都带着它，所以：不带它再开的那一次
   * 不占 MAX 的次数（不然不带 KernelSU、换兼容图形的再加上它，次数就用完了，轮不到安全模式）；系统自检没过也不怪它。
   */
  boolean onlyTune;
  /** 不占次数的用过几次 */
  private int free;
  /** 上一次没开成是只崩过一次就停了的，崩在哪儿（{@link CrashBlame#key}）；不是是空串 */
  private String crashed = "";
  /** 实验室、测速对比开的：要的就是这种开法，不自动换方式再开，也不往记录里写 */
  boolean measured;
  /** 厂商系统：还在试，开不成就停下看日志，不自动换方式再开（带着 GPU 直通没开成的例外，见 {@link #gpuOnce}）；没开成照样记下来。停掉崩的那个组件再开是 {@link com.xycs.vmbench.rom.RomTrial} 的事，次数也归它数 */
  boolean trial;
  /** 这一路用的附加内核参数；已经不带参数的，是被去掉的那些 */
  String args = "";
  /** 用户点开机时要的一次性选项（KernelSU 安全模式、跳过 bpf 加载）：到桌面之前，自动再开的也照样带 */
  boolean ksuSafe, bpfSkip;
  /** 这一路里 SELinux 严格没开成的原因；有了它就不再用严格，哪怕没记进文件（存储满了）。没有是 null */
  String strictWhy;
  /** 还什么都没换过 */
  private boolean fresh = true;
  /** 原来的方式不用再试了：平时用的就是它，或者这一路已经开过 */
  private boolean plain = true;
  /** 上次没试完的：这一次先按平时的方式开，不行才从那里接着试（不然碰巧连着失败几次，就把好好的 KernelSU 去掉了） */
  private Memory later;
  /** 上次能开的整套里带着的每一样和它的值（{@link KernelTrust.Record#goodOf}），没有过是 null；这次带着的 */
  java.util.Map<Remedy, String> good, now = new java.util.EnumMap<>(Remedy.class);
  /** 换上最近这一样之前的 off、tried */
  private Set<Remedy> offWas, triedWas;

  /**
   * 没开成不自动换方式再开。只回答这一件事：厂商系统平常开机也是真的，拿它定「这次带不带某样功能」，厂商系统就永远带不上
   * （v169 的震动、跟着手机的刷新、编译 bpf 程序、虚拟电池都这么漏过）。那个要问 VmEngine.everyday()。
   */
  boolean noRetry() {
    return measured || trial;
  }

  /**
   * 厂商系统唯一会自动换的一样：带着 GPU 直通没开到桌面，换成兼容图形再开一次。直通是用户自己打开的，开不成就卡在那儿的话，他不知道该关哪一样；
   * 兼容图形那次没有直通可换，所以只有一次，再不行照厂商系统的规矩停下。看得出和图形没关系的不换。用手机自带驱动的，中间多一步 Turnip。
   */
  private Remedy gpuOnce(BootVerdict v, Set<Remedy> on) {
    if (!trial || measured || boots >= MAX || v.notGpu()) return null;
    for (Remedy r : new Remedy[] {Remedy.ADRENO, Remedy.GPU}) if (on.contains(r) && !tried.contains(r)) return r;
    return null;
  }

  /** m = 这台记着的办法，没有是 null */
  BootDoctor(Memory m) {
    if (m == null) return;
    off.addAll(m.way());
    tried.addAll(off);
    args = m.wayArgs();
    plain = m.good.isEmpty();
    if (Memory.MORE.equals(m.state)) later = m;
    if (!Memory.NEXT.equals(m.state)) return;
    tried.addAll(m.tried);
    steps.addAll(m.steps);
    evidence = m.evidence;
    log = m.log;
    fresh = false;
  }

  /** 这一样照原来的带上（用户改过它了） */
  void allow(Remedy r) {
    off.remove(r);
    tried.remove(r);
    if (later == null) return;
    later.off.remove(r);
    later.tried.remove(r);
  }

  /**
   * 上次能开以后才带上、或者改过值的，还没退回去过的：没开成最先怪它们，一次全退，就回到上次能开的整套。图形不在里面：{@link GpuGuard} 自己先退、自己记；
   * 底层分区也不在：不带的那次会把它删掉，里面有东西。
   */
  private Set<Remedy> changed(Set<Remedy> on) {
    Set<Remedy> l = EnumSet.noneOf(Remedy.class);
    if (good != null && !measured) for (Remedy r : on)
      if (!gfx(r) && r != Remedy.PARTS && !tried.contains(r) && !off.contains(r) && (later == null || !later.tried.contains(r)) && !java.util.Objects.equals(good.get(r), now.get(r))) l.add(r);
    return l;
  }

  /** 不带附加内核参数的那次实际带什么：用户改过它才开不成的，退回上次能开的那几个，不是一个都不带 */
  String keptArgs() {
    String g = good == null ? null : good.get(Remedy.ARGS);
    return g == null || g.equals(args) ? "" : g;
  }

  /** 定了要换一样再开，却没开得起来：那一样不算试过 */
  void undo() {
    if (offWas == null) return;
    set(off, offWas);
    set(tried, triedWas);
    offWas = null;
  }

  private static void set(Set<Remedy> to, Set<Remedy> from) {
    to.clear();
    to.addAll(from);
  }

  /** 平时的方式也没成：从上次没试完的地方接着 */
  private void resume() {
    Memory m = later;
    later = null;
    if (m == null) return;
    if (!m.args.equals(args)) {  // 附加参数改过了：没试过的
      m.off.remove(Remedy.ARGS);
      m.tried.remove(Remedy.ARGS);
    }
    set(off, m.off);
    set(tried, m.tried);
    steps.addAll(0, m.steps);
    if (!m.evidence.isEmpty()) evidence = m.evidence;
    if (!m.log.isEmpty()) log = m.log;
    fresh = false;
  }

  /**
   * 一次开机结束，不是用户让它停的。reached = 到过桌面，restart = 虚拟机要求重启（不是停了），on = 这次带着哪些能不带的，
   * at = 停在哪一步。
   */
  Plan next(BootVerdict v, boolean reached, boolean restart, Set<Remedy> on, String at) {
    offWas = null;
    if (v.kind == BootVerdict.Kind.DATA_ERROR)
      return stop(v, at, v.cause() + "。没有再开，免得更糟。可以恢复快照或备份，或者" + ASK);
    if (reached) {
      if (boots >= MAX) return new Plan(false, null, v.cause() + "，已经自动重启过 " + (MAX + free) + " 次，停下了。" + ASK);
      boots++;
      return new Plan(true, null, v.cause() + "，照原样再开");
    }
    switch (v.kind) {
      case WIPE_REQUEST:
        return stop(v, at, v.cause() + "，App 没有照做，数据没动。可以恢复快照或备份，或者" + ASK);
      case HOST_KILLED:
        if (v.looping()) return stop(v, at, v.cause() + "。" + (v.systemFault() ? faultText(trial ? null : faultRemedy(v, on, false)) : trial ? "" : MAYBE) + ASK);  // 刚被手机关掉，马上再开多半又被关掉
        return stop(v, at, v.cause() + "，多半是内存不够，或者没停用子进程限制。关掉别的 App 再开");
      case ASKED:
        if (!restart) return new Plan(false, null, v.cause());
        if (boots >= MAX) return stop(v, at, v.cause() + "，没到桌面就重启了 " + (MAX + free + 1) + " 次，停下了。" + ASK);
        boots++;
        return new Plan(true, null, v.cause() + "，照原样再开");
      default:
    }
    boolean crash = v.kind == BootVerdict.Kind.CRASH && v.blame().where == CrashBlame.Where.SYSTEM;
    v.again = crash && v.blame().key.equals(crashed);
    crashed = crash ? v.blame().key : "";
    note(v, at);
    Set<Remedy> ch = boots >= MAX || v.stuck() || v.gpuNew && !v.notGpu() ? EnumSet.noneOf(Remedy.class) : changed(on);
    if (!ch.isEmpty()) {
      use(ch);
      boots++;
      Plan p = new Plan(true, ch.iterator().next(), v.cause() + "。这就再开一次：" + String.join("、", names(ch)));
      p.whole = true;
      return p;
    }
    if (v.systemFault()) {
      Remedy r = noRetry() ? gpuOnce(v, on) : faultRemedy(v, on, boots < MAX);
      if (v.blame().memory) resume();
      if (r != null && boots < MAX) return more(v, r);
      String t = tried.isEmpty() ? "" : tried.equals(EnumSet.of(Remedy.AGAIN)) ? "原样再开过一次，还是不行。" : "试过" + String.join("、", names(tried)) + "，还是不行。";
      return new Plan(false, r, v.cause() + "。" + t + faultText(r) + (r == null ? "" : later(r)) + ASK);
    }
    // 只崩过一次，不一定是它弄停的：先原样再开一次看看，什么都不怪；下次崩在别处或者没崩，照样一样样换
    if (crash && fresh && !noRetry() && boots < MAX) return more(v, Remedy.AGAIN);
    Remedy r = noRetry() ? gpuOnce(v, on) : pick(v, on, at);
    if (r != null && boots < MAX) return more(v, r);
    String t = fresh ? "" : "试过" + String.join("、", names(tried)) + "，还是不行。";
    if (noRetry()) t += trial ? "厂商的系统还在试，不自动换方式再开。" : "这次是测试开的机，不自动换方式再开。";
    else if (boots >= MAX) t += "已经自动再开过 " + (MAX + free) + " 次，停下了。" + (r != null ? later(r) : "");
    else if (fresh) t = pointless(v) ? "换开机方式没有用，没有再试。" : "没有可换的开机方式。";
    return new Plan(false, r, v.cause() + "。" + t + ASK);
  }

  private static String later(Remedy r) {
    return "再点开机先按平时的方式开一次，还不行就接着试：" + r.title + "。";
  }

  private Plan more(BootVerdict v, Remedy r) {
    use(r);
    if (r == Remedy.ACCEL && onlyTune || r == Remedy.ADRENO || r == Remedy.PARTS) free++;  // 试验的驱动、底层分区是多出来的一步，不能挤掉后面的
    else boots++;
    return new Plan(true, r, v.cause() + "。这就再开一次：" + r.title);
  }

  /** 原因很清楚，换开机方式多半没有用 */
  private static boolean pointless(BootVerdict v) {
    return v.selfTest() || v.stuck();
  }

  private static final String MAYBE = "再开机时 App 会看有没有别的方式可以试。";

  /** 系统自己的毛病。r = 还有哪一样值得换，没有是 null */
  static String faultText(Remedy r) {
    return "看起来和图形没有关系" + (r == null ? "，换开机方式多半没有用。" : r == Remedy.BATTERY ? "，可能和虚拟电池有关。" : r == Remedy.MODEM ? "，可能和虚拟基带有关。" : r == Remedy.JIT ? "，可能和编译 bpf 程序有关。" : r == Remedy.PARTS ? "，可能和底层分区有关。" : r == Remedy.DIRECT ? "，可能和「系统文件直接映射」有关。" : "，可能和快速模式有关。");
  }

  /**
   * 系统自己的毛病还能怎么办：换图形没有用。自己中止的、Java 异常换什么都是它，最多原样再开一次，看是不是碰巧；
   * 访问内存出的错说不死，同址模式和加速都会动内存（zygote 的 JIT 线程反复段错误就是这么来的），这两样还没去掉的先去掉。
   * 虚拟电池例外：它给的数 system_server 自己要读，读了就崩的话每次都在同一处，所以两种错最后都不带它试一次。
   * 系统文件直接映射也是：给错了内容，什么错都可能出。编译 bpf 程序也是：编译错了，写坏内存、给系统错的数都可能。虚拟基带也是：打开以后系统的电话服务走的是平时没有的一条路。
   * again = 还可以原样再开一次；一次开机里已经崩了好几次、都一样的，不用。
   */
  private Remedy faultRemedy(BootVerdict v, Set<Remedy> on, boolean again) {
    Set<Remedy> t = EnumSet.copyOf(tried);
    if (later != null) t.addAll(later.tried);
    if (v.blame().memory) {
      for (Remedy r : FAULT) if (on.contains(r) && !t.contains(r)) return r;
      if (!java.util.Collections.disjoint(t, java.util.Arrays.asList(FAULT))) again = false;
    }
    if (again && !tried.contains(Remedy.AGAIN)) return Remedy.AGAIN;
    for (Remedy r : LAST) if (on.contains(r) && !t.contains(r)) return r;
    return null;
  }

  /** 还开着，但已经看得出开不成了：马上说，虚拟机留着（停不停用户定）。on = 这次带着哪些能不带的 */
  String loopText(BootVerdict v, Set<Remedy> on) {
    Set<Remedy> ch = v.gpuNew && !v.notGpu() ? EnumSet.noneOf(Remedy.class) : changed(on);
    if (!ch.isEmpty()) return v.cause() + "。再等也开不到桌面，可以关机了。关掉再开机时会先用：" + String.join("、", names(ch)) + "。" + ASK;
    Remedy r = !v.systemFault() || noRetry() ? null : faultRemedy(v, on, false);
    // 带着直通、还不知道崩在哪儿：查出来是图形的，App 会马上自己换兼容图形重启，先别说没救了
    boolean looking = !v.blame().known() && (on.contains(Remedy.GPU) || on.contains(Remedy.ADRENO)) && !measured && boots < MAX && !tried.contains(Remedy.GPU);
    return v.cause() + (looking ? "。App 还在查崩在哪儿，过一两分钟还是这样就可以关机了。" : "。再等也开不到桌面，可以关机了。") + (v.systemFault() ? faultText(r) + (r == null ? "" : "关掉再开机时会先用：" + r.title + "。") : noRetry() ? "" : MAYBE) + ASK;
  }

  /** 图形的库反复崩、又带着 GPU 直通：换成兼容图形走的是另一套驱动，值得马上重启换一次。直通还没到过桌面的，崩在哪儿都先换 */
  boolean gpuFirst(BootVerdict v) {
    return (v.graphicsLoop() || v.gpuNew && v.looping() && !v.notGpu()) && !measured && boots < MAX && !tried.contains(Remedy.GPU);
  }

  /** 开了很久没到桌面、或者反复崩溃，被用户停掉的：不自动再开，只定下次先换哪一样。没有可换的是 null */
  Remedy stalled(BootVerdict v, Set<Remedy> on, String at) {
    boolean data = v.kind == BootVerdict.Kind.DATA_ERROR || v.kind == BootVerdict.Kind.WIPE_REQUEST;
    note(v, at);
    Set<Remedy> ch = data || v.stuck() || v.gpuNew && !v.notGpu() ? EnumSet.noneOf(Remedy.class) : changed(on);
    if (!ch.isEmpty()) {
      use(ch);
      return ch.iterator().next();
    }
    Remedy r = data ? null : trial ? gpuOnce(v, on) : v.systemFault() ? faultRemedy(v, on, false) : pick(v, on, at);
    if (v.systemFault() && v.blame().memory) resume();
    if (r != null) use(r);
    return r;
  }

  // 系统文件直接映射、编译 bpf 程序、虚拟基带是还在试的功能，默认关：开着就先怪它们，最新的在前。底层分区默认开，排在直接映射后面：不带的那次会把它删掉，里面留下的东西一起清了
  private static final Remedy[] USUAL = {Remedy.ADRENO, Remedy.GPU, Remedy.AGAIN, Remedy.DIRECT, Remedy.PARTS, Remedy.JIT, Remedy.MODEM, Remedy.ACCEL, Remedy.BATTERY, Remedy.SAFE, Remedy.RAMDISK, Remedy.ARGS, Remedy.BACK},
      // 安卓的 init 都没起来：先看改过启动过程的两样。虚拟基带是 init 起来以后才用的，但 vinit 要先换它的库
      EARLY = {Remedy.ADRENO, Remedy.GPU, Remedy.AGAIN, Remedy.DIRECT, Remedy.PARTS, Remedy.JIT, Remedy.BATTERY, Remedy.MODEM, Remedy.RAMDISK, Remedy.ARGS, Remedy.ACCEL, Remedy.SAFE, Remedy.BACK},
      // 等了十分钟才停掉的、一次开机里反复崩溃的，不像是碰巧：先不带加速
      SLOW = {Remedy.ADRENO, Remedy.GPU, Remedy.DIRECT, Remedy.PARTS, Remedy.JIT, Remedy.MODEM, Remedy.ACCEL, Remedy.AGAIN, Remedy.BATTERY, Remedy.SAFE, Remedy.RAMDISK, Remedy.ARGS, Remedy.BACK},
      // 系统自检里有装 bpf 程序的（bpfloader）和试它们的（netd1shot）；读写 /metadata 的是 vold、apexd，只有它们没过才怪底层分区
      SELF_TEST = {Remedy.PARTS, Remedy.DIRECT, Remedy.JIT, Remedy.ACCEL}, FAULT = {Remedy.DIRECT, Remedy.JIT, Remedy.ACCEL, Remedy.SAFE}, LAST = {Remedy.DIRECT, Remedy.PARTS, Remedy.JIT, Remedy.MODEM, Remedy.BATTERY};

  /** 换的是图形那条路 */
  static boolean gfx(Remedy r) {
    return r == Remedy.GPU || r == Remedy.ADRENO;
  }

  private Remedy pick(BootVerdict v, Set<Remedy> on, String at) {
    if (v.stuck()) return null;
    if (!v.selfTest()) resume();
    boolean early = at.equals(VmEngine.STAGES[0][1]) || at.equals(VmEngine.STAGES[1][1]);
    for (Remedy r : v.selfTest() ? SELF_TEST : v.kind == BootVerdict.Kind.STALLED || v.kind == BootVerdict.Kind.LOOP && v.ours ? SLOW : early ? EARLY : USUAL)
      if (!tried.contains(r) && !(gfx(r) && v.notGpu()) && !(r == Remedy.ACCEL && onlyTune && v.selfTest()) && !(r == Remedy.PARTS && v.selfTest() && !String.valueOf(v.service).matches("vold|apexd.*")) && (r == Remedy.AGAIN ? fresh : r == Remedy.BACK ? !plain : on.contains(r))) return r;
    return null;
  }

  private void use(Set<Remedy> rs) {
    for (Remedy r : rs) use(r);
    offWas.removeAll(rs);
    triedWas.removeAll(rs);
  }

  private void use(Remedy r) {
    offWas = EnumSet.noneOf(Remedy.class);
    offWas.addAll(off);
    triedWas = EnumSet.noneOf(Remedy.class);
    triedWas.addAll(tried);
    tried.add(r);
    if (r == Remedy.BACK) off.clear();
    else if (r != Remedy.AGAIN) off.add(r);
    fresh = false;
  }

  private Plan stop(BootVerdict v, String at, String text) {
    note(v, at);
    return new Plan(false, null, text);
  }

  private void note(BootVerdict v, String at) {
    plain |= off.isEmpty();
    steps.add((off.isEmpty() ? "原来的方式" : String.join("、", names(off))) + "：" + v.cause() + "，停在「" + at + "」");
    while (steps.size() > 2 * (MAX + 1)) steps.remove(0);
    if (evidence.isEmpty()) evidence = v.evidence;
  }

  static List<String> names(Collection<Remedy> rs) {
    List<String> l = new ArrayList<>();
    for (Remedy r : Remedy.values()) if (rs.contains(r)) l.add(r.title);
    return l;
  }

  static String stuckText(BootVerdict v) {
    return v.cause() + "。它停在这里不会再往下走，关机就行。" + ASK;
  }

  static String slowText() {
    return "开了 " + CohostGuard.SLOW_MS / 60_000 + " 分钟还没到桌面。第一次开机可能更久，App 不会停它；不想等就关机再开";
  }

  /**
   * 这台记着的事：vms/编号/recovery.json。复制和备份都不带它，/data 换过（恢复出厂、恢复快照）就删掉。
   * 最近一次的经过和「能到桌面的办法」分开记：后来又失败多少次都不忘，只有别的方式到了桌面才换掉它（全试过还不行会再试一次原来的方式）。
   */
  static final class Memory {
    static final String FILE = "recovery.json";
    /** 正在试；这样能到桌面，以后都这样开；开得太慢被用户停掉的，下次先这样开；次数用完了还没试完，下次先按平时的开；都试过了 */
    static final String TRYING = "trying", WORKS = "works", NEXT = "next", MORE = "more", FAILED = "failed";
    /** 系统和它的版本、App 的版本：变了就当没记过 */
    final String key;
    final String state, text, evidence, args;
    final Set<Remedy> off = EnumSet.noneOf(Remedy.class), tried = EnumSet.noneOf(Remedy.class);
    final List<String> steps = new ArrayList<>();
    final long time;
    /** 上次这样能到桌面，和那时去掉的附加内核参数；没有是空的 */
    private final Set<Remedy> good = EnumSet.noneOf(Remedy.class);
    private String goodArgs = "";
    /** 第一次没开成的日志（logs 里的文件名）；没有是空串 */
    String log = "";

    /** before = 之前的记录，没有是 null：能到桌面的办法从它那里接过来 */
    Memory(String key, String state, BootDoctor d, String text, Memory before, long time) {
      this(key, state, text, d.evidence, d.args, time);
      off.addAll(d.off);
      tried.addAll(d.tried);
      steps.addAll(d.steps);
      log = d.log;
      if (state.equals(WORKS)) keep(off, args);
      else if (before != null) keep(before.good, before.goodArgs);
    }

    private void keep(Set<Remedy> g, String a) {
      good.addAll(g);
      goodArgs = a;
    }

    private Memory(String key, String state, String text, String evidence, String args, long time) {
      this.key = key;
      this.state = state;
      this.text = text;
      this.evidence = evidence;
      this.args = args;
      this.time = time;
    }

    /** 这一次的就是下次要用的；不然用以前能到桌面的 */
    boolean usable() {
      return state.equals(WORKS) || state.equals(NEXT);
    }

    /** 下次开机不带哪些 */
    Set<Remedy> way() {
      return usable() ? off : good;
    }

    /** 那时的附加内核参数：用户改过了就照新的带 */
    String wayArgs() {
      return usable() ? args : goodArgs;
    }

    boolean has(Remedy r) {
      return off.contains(r) || good.contains(r);
    }

    void save(File f) throws IOException {
      try {
        JSONObject j = new JSONObject().put("key", key).put("state", state).put("text", text).put("evidence", evidence).put("args", args).put("time", time)
            .put("off", ids(off)).put("tried", ids(tried)).put("steps", new JSONArray(steps)).put("good", ids(good)).put("goodArgs", goodArgs).put("log", log);
        SparseFiles.writeAtomic(f, j.toString().getBytes(StandardCharsets.UTF_8));
      } catch (JSONException e) {
        throw new IOException(e);
      }
    }

    /** /data 换过了：以前开不开得了（比如装坏了一个模块）和现在的没有关系 */
    static void forget(File vmDir) {
      new File(vmDir, FILE).delete();
    }

    private static JSONArray ids(Set<Remedy> s) {
      JSONArray a = new JSONArray();
      for (Remedy r : s) a.put(r.name());
      return a;
    }

    /** 没有、读不出来都是 null：照原来的方式开 */
    static Memory load(File f) {
      if (!f.isFile()) return null;
      try {
        JSONObject j = new JSONObject(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
        Memory m = new Memory(j.getString("key"), j.getString("state"), j.optString("text"), j.optString("evidence"), j.optString("args"), j.optLong("time"));
        for (Remedy r : Remedy.values()) {
          if (has(j.optJSONArray("off"), r)) m.off.add(r);
          if (has(j.optJSONArray("tried"), r)) m.tried.add(r);
          if (has(j.optJSONArray("good"), r)) m.good.add(r);
        }
        m.goodArgs = j.optString("goodArgs");
        m.log = new File(j.optString("log")).getName();
        JSONArray s = j.optJSONArray("steps");
        for (int i = 0; s != null && i < s.length(); i++) m.steps.add(s.getString(i));
        return m;
      } catch (IOException | JSONException | RuntimeException e) {
        return null;
      }
    }

    private static boolean has(JSONArray a, Remedy r) {
      for (int i = 0; a != null && i < a.length(); i++) if (r.name().equals(a.optString(i))) return true;
      return false;
    }

    /** 上次没开成的原因，放在摘要第一行；现在能开就是空串 */
    String headline() {
      return state.equals(WORKS) || steps.isEmpty() ? "" : "上次没开成，" + steps.get(steps.size() - 1);
    }

    /** 诊断摘要里的一节。trying = 现在就在试：用户停掉、App 被杀以后，记着的还是「正在试」 */
    String section(boolean trying) {
      StringBuilder b = new StringBuilder("==自动恢复==\n").append(new java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.ROOT).format(new java.util.Date(time))).append(' ');
      String way = off.isEmpty() ? "原来的方式" : String.join("、", names(off));
      b.append(state.equals(WORKS) ? "到桌面了，用的是：" + way : state.equals(NEXT) ? "下次开机用：" + way : state.equals(MORE) ? "没试完，下次开机先按平时的方式，不行再接着试。最后用的是：" + way : state.equals(TRYING) ? (trying ? "正在试：" : "试到一半就停了：") + way : "停下了：" + text).append('\n');
      if (!usable() && !good.isEmpty()) b.append("  以前能到桌面的：").append(String.join("、", names(good))).append("，下次开机还用它\n");
      for (int i = 0; i < steps.size(); i++) b.append("  ").append(i + 1).append(". ").append(LogDigest.cut(steps.get(i), 200)).append('\n');
      if (!log.isEmpty()) b.append("  第一次没开成的完整日志：日志页「历史」里的 ").append(log).append("（请一起发来）\n");
      if (!evidence.isEmpty()) b.append("  第一次的日志里说明原因的一行：").append(evidence).append('\n');
      return b.toString();
    }
  }
}
