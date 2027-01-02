package com.xycs.vmbench;

import java.util.ArrayList;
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

  /** GSI 应急开关传给 vinit 的内核参数（vinit.c 的 bpf_skip_on：1 / on / true 或只写 key 为开，其余为关） */
  static final String BPF_SKIP_ARG = "vm.bpf_skip=1";

  /**
   * 开发者选项「GSI 应急：跳过 bpf 加载」：选项开着就补 vm.bpf_skip=1（vinit 把 init.rc 里的 exec_start bpfloader 换成 setprop bpf.progs_loaded 1）。
   * 不是修复，默认关，也不会自动打开。cmd 或附加内核参数里已经写了 vm.bpf_skip 的就不补（附加参数优先：写 vm.bpf_skip=0 就是关）。
   * 返回补了没有。
   */
  static boolean injectBpfSkip(boolean on, List<String> cmd, List<String> extra) {
    if (!on || hasKey(cmd, "vm.bpf_skip") || hasKey(extra, "vm.bpf_skip")) return false;
    cmd.add(BPF_SKIP_ARG);
    return true;
  }

  /** 最终命令行里 vinit 会不会跳过 bpfloader：和 vinit.c 的 bpf_skip_on 一致，取第一个 vm.bpf_skip（1 / on / true 或不带 = 为开） */
  static boolean bpfSkipOn(List<String> cmd) {
    for (String a : cmd) {
      if (!"vm.bpf_skip".equals(argKey(a))) continue;
      int i = a.indexOf('=');
      if (i < 0) return true;
      String v = a.substring(i + 1);
      return v.equals("1") || v.equals("on") || v.equals("true");
    }
    return false;
  }

  /**
   * v121 fork 实验开关传给内核的参数（补丁 0076 / 0077，都是内核命令行，不用重编；默认关）：
   * cohost_spawn_spin=<us>：spawn 握手两边在睡 futex 之前先自旋这么久；cohost_spawn_cpus=-1：spawner 线程绑到最大频率的核；
   * um_tlb_batch=1：同址 mm 的连续物理页合成一次宿主 mmap。
   */
  // 两个分开：审查指出 spawner 钉到大核时，请求方（也在大核上）自旋会和它抢同一个核，两个一起开未必好；各自开，各自量
  static final List<String> FORK_SPIN_ARGS = Arrays.asList("cohost_spawn_spin=2000");
  static final List<String> FORK_PIN_ARGS = Arrays.asList("cohost_spawn_cpus=-1");
  static final List<String> TLB_BATCH_ARGS = Arrays.asList("um_tlb_batch=1");

  /**
   * 「详细开机日志」：内核的调试级也打到控制台、dmesg 缓冲从 16 KB 加到 1 MB、init 的调试级（镜像的 init.rc 看 sys.init_log_level）。
   * 不加 printk.time=1：它在每行前面加时间，VmEngine 有几处按行首认内核的话（reboot: …、Linux version），会认不出来。
   */
  static final List<String> VERBOSE_LOG_ARGS = Arrays.asList("loglevel=8", "log_buf_len=1M", "vm.prop.sys.init_log_level=7");

  /**
   * 同址模式里开机都带的内核参数（v160 起厂商系统，治桌面卡顿；v170 起原版也带，见 {@link CommonTune}）：踢映射时跳过没在跑这个进程的核；多余的缺页不再踢一遍；自旋锁等久了睡一会，
   * 把手机的核让出去；连续写按线程认；改权限没收走什么就不拆映射；应用一启动必写的页，fork 时就抄好（后两样 v179，没在手机上跑过）；
   * um_fork_copy=2（v184，没在手机上跑过）：zygote 被压走的页，孩子读回来过、还在内存里的，顺手接回 zygote，下一个应用不用再缺页。
   * 不认识它们的内核当没看见。附加内核参数里写了同名的以它为准。
   */
  static final List<String> TUNE_ARGS = Arrays.asList("cohost_shoot_skip=1", "cohost_spurious_flush=0", "um_lock_nap_us=100", "um_stream_task=1", "um_mprot_keep=1", "um_fork_copy=2");
  /**
   * 应用回收 Java 内存时少停一会（v184，给安卓 14 起的 CMC 回收；后两样没在手机上跑过）：搬堆时目标位置已经整段拆空，不用再一页页记账；回收时抄过去的页成块拿，
   * 下次搬堆手机要拆的映射少；应用全停着的那一小段，回收线程不排队等处理器。第一样要「新进程按需映射」开着才起作用，以前在新加速第 2 档里，
   * 一加的日志里带着它跑过。和上面那组分开：启动参数太长时只少这几个。
   */
  static final List<String> GC_ARGS = Arrays.asList("um_mremap_lazy=1", "um_uffd_contig=1", "um_gc_pause=1");
  /**
   * 文件名的两张表改小（v181，没在手机上跑过）：内核按内存大小给了 104 万格、52 万格，12 MB，开机就占着、从不还；改成 26 万、13 万格，3 MB。
   * 和上面那组分开：启动参数太长时只少这两个，不连累上面的。
   */
  static final List<String> TABLE_ARGS = Arrays.asList("dhash_entries=262144", "ihash_entries=131072");
  /**
   * 读压缩的系统分区（EROFS 的 LZ4）时先解到一块现成的缓冲，再拷到各页，不再为每一簇建、拆一段内核映射（补丁 0158、0166；v187 起默认带，没在手机上跑过）：
   * 那段映射在这里是一页一次宿主 mmap、一次 munmap，每个同址进程还要再拆一遍。分区是 ext4 的，带着它不起作用。
   */
  static final List<String> EROFS_ARGS = Arrays.asList("erofs.bounce=1");
  /**
   * 交接时不原地空转（v162，厂商系统；v170 起原版也是，自己打开了「少睡多等」的原版不换）。一加 13 上的探针：换一次人平均 60 → 26.7 微秒，最慢的百分之一 371 → 84。
   * 比「少睡多等」里的 cohost_park_us=150 优先，它的另外两样（um_idle_poll_us、cohost_prewake）照带；附加内核参数里写了的还是听它的。
   */
  static final String TUNE_PARK = "cohost_park_us=0";

  /**
   * 开发者选项里的 fork 实验开关：开着就把 args 里 cmd 和附加内核参数都没写的 key 补上（附加参数优先：
   * 写 cohost_spawn_spin=0 就是关）。返回补了几个。
   */
  static int injectKnobs(boolean on, List<String> args, List<String> cmd, List<String> extra) {
    if (!on) return 0;
    int n = 0;
    for (String a : args) {
      String k = argKey(a);
      if (hasKey(cmd, k) || hasKey(extra, k)) continue;
      cmd.add(a);
      n++;
    }
    return n;
  }

  // ---- 同址加速（开发者选项 → 同址加速）：内核里各自独立的开关，默认都关，只在 cohost=all 时有作用 ----

  /** 一项加速：pref = 开关存在 prefs 里的名字，args = 开着时补的内核参数 */
  static final class Accel {
    final String pref, title, shortName, desc;
    final List<String> args;

    Accel(String pref, String title, String shortName, String desc, String... args) {
      this.pref = pref;
      this.title = title;
      this.shortName = shortName;
      this.desc = desc;
      this.args = Arrays.asList(args);
    }
  }

  /** 顺序就是界面和逐项测试里的顺序。um_tlb_batch 和「fork 实验：宿主 mmap 批量」是同一个参数，两边都开也只补一份（injectKnobs 按 key 去重） */
  static final List<Accel> ACCEL = Arrays.asList(
      new Accel("accelSvc", "系统调用直达", "直达", "把程序里的系统调用指令改成直接跳进内核，少绕一次宿主信号", "cohost_svc=1"),
      new Accel("accelLazy", "新进程按需映射", "按需", "新进程先不搬整张内存表，用到哪页再补哪页，一次补一小片", "cohost_lazy=1", "cohost_around=16", "um_tlb_batch=1"),
      new Accel("accelTmpl", "模板进程", "模板", "新进程从一个很小的宿主进程复制，不从装满内存表的进程复制", "cohost_tmpl=1"),
      new Accel("accelWait", "少睡多等", "多等", "交接前先原地等一小会儿再睡，少等宿主叫醒；会多费一点电", "cohost_park_us=150", "um_idle_poll_us=150", "cohost_prewake=1"),
      new Accel("accelIpi", "关中断不问宿主", "软关", "内核开关中断时只记一笔，不再每次让手机内核改一遍信号", "um_soft_ipi=1"),
      new Accel("accelContig", "内存整块给", "整块", "程序连着用新内存时，一次给一整块，少让手机内核一页一页映射；用的内存不变多", "um_anon_contig=1"),
      new Accel("accelHuge", "内核用大页", "大页", "请手机用 2 MB 的大页装虚拟机内核自己的内存，新进程少补很多页；手机不肯就和以前一样", "um_host_huge=1"));

  /** 旧的「fork 实验：宿主 mmap 批量」开关：它的参数已经包在「新进程按需映射」里，出问题时一起关 */
  static final String TLB_BATCH_PREF = "tlbBatch", TLB_BATCH_TITLE = "宿主 mmap 批量";

  /** 哪些开关开着（引擎里是 prefs，测试里是假的） */
  interface Switches {
    boolean on(String pref);
  }

  /** 命令行和附加内核参数合起来最后生效的 cohost= 的值（附加参数排在后面，它优先）；没写是 null */
  static String finalPolicy(List<String> cmd, List<String> extra) {
    String p = policy(extra);
    return p != null ? p : policy(cmd);
  }

  /**
   * 最后是同址模式（cohost=all）时，把开着的加速补进 cmd；附加内核参数里写了的 key 不补。安全模式、自定义同址一个都不补。
   * 返回真的由开关带进来的那几项的名字：开机出了问题要关的就是它们（全被附加参数盖掉的不算，关开关没用）。
   */
  static List<String> injectAccel(Switches sw, List<String> cmd, List<String> extra) {
    List<String> names = new ArrayList<>();
    if (!"all".equals(finalPolicy(cmd, extra))) return names;
    boolean batch = sw.on(TLB_BATCH_PREF) && !hasKey(extra, argKey(TLB_BATCH_ARGS.get(0)));
    for (Accel a : ACCEL) if (injectKnobs(sw.on(a.pref), a.args, cmd, extra) > 0) names.add(a.title);
    if (batch) names.add(TLB_BATCH_TITLE);
    return names;
  }

  /**
   * 补上 {@link #TUNE_ARGS}、{@link #GC_ARGS}、{@link #TABLE_ARGS}、{@link #EROFS_ARGS}，把 {@link #TUNE_PARK} 换上，只在最后是 cohost=all 时：um_lock_nap_us 在内核里不看是不是同址，带着它，安全模式就不是原来那种最稳的开法了。
   * 返回补了几个。
   */
  static int injectTune(List<String> cmd, List<String> extra) {
    if (!"all".equals(finalPolicy(cmd, extra))) return 0;
    String k = argKey(TUNE_PARK);
    if (!hasKey(extra, k)) cmd.removeIf(a -> k.equals(argKey(a)));
    return injectKnobs(true, TUNE_ARGS, cmd, extra) + injectKnobs(true, GC_ARGS, cmd, extra) + injectKnobs(true, TABLE_ARGS, cmd, extra) + injectKnobs(true, EROFS_ARGS, cmd, extra)
        + injectKnobs(true, Arrays.asList(TUNE_PARK), cmd, extra);
  }

  // ---- 压缩内存（vinit 的 vm.zram、内核里的 zram，默认关） ----

  static final String ZRAM_PREF = "makerZram", ZRAM_TITLE = "压缩虚拟机里很久没用的内存", ZRAM_ARG = "vm.zram";
  /** 和 zram.h 的 ZRAM_MAX_MB 一样 */
  private static final int ZRAM_MAX = 16384;

  /**
   * 交换区建多大（MB，压缩前的大小）：虚拟机内存的一半，1–3 GB。给 4608 MB 时是 2304。
   * 真机日志里 2002 MB 匿名内存估计有 1000–1300 MB 是冷的，放得下；再大也只是多占登记表（每 4 KB 16 字节，2304 MB 是 9 MB）。
   * 全用满，按 lz4 大约 2.7 倍算，占 850 MB；都是压不动的数据时，最坏占到差不多一样大。没有设 zram 的 mem_limit：到了上限写交换区会报错，
   * 内核过一会儿又拿同一批页再试，只会更费。厂商自己在 6 GB 的手机上建 3072，它没有别的应用要分。
   *
   * <p>厂商的内存管理会看它：MemoryDecisionMaker.checkZramThreshold 和 OplusOsenseKillAction 按「交换区用了百分之几」关后台应用，数字由
   * Athena 服务给（日志里它在跑）。没有交换区时一直是 0，建了就第一次有了真的数；我们建得比 3072 小，同样的用量百分比更高。线是多少没查到
   * （在厂商的配置里），所以会不会真的多关应用不知道，这是默认关的原因之一。romlog.sh 的「压缩内存」一节会把线和用量记下来；
   * 嫌高就在附加内核参数里写 vm.zram=3072。
   */
  static int zramMb(long mem) {
    return (int) Math.max(1024, Math.min(3072, mem / 2 / 256 * 256));
  }

  /**
   * 三个参数是一套，缺一个都不行：没有 num_devices 内核里没有 zram；没有 vm.zram 没人建，厂商的脚本等开机完成以后按自己的大小建；
   * swappiness 不改是 60，内核仍然偏向丢文件缓存，可是在这里把一页文件再读进来（约 10–14 微秒，要解压、要宿主给内存）不比换出再换入一页便宜，
   * 所以两边一样看待，是 100。这一条只管没进 memcg 的（根组）；应用和系统那两组，厂商的 init.rc 自己写了 100。
   * on 只管同址模式。附加内核参数里写了 vm.zram 的以它为准：0 = 这一套都不带，别的 = 哪种系统、哪种模式都带上，大小用写的那个；
   * 看不懂的、太大的也不带，不然 vinit 不肯建，却留下一个空的 zram0，厂商的脚本会拿去按它自己的大小建。
   * 返回带了没有。
   */
  static boolean injectZram(boolean on, long mem, List<String> cmd, List<String> extra) {
    String own = knobValue(extra, ZRAM_ARG);
    if (own != null ? own.matches("0*") || zramOdd(extra) : !on || !"all".equals(finalPolicy(cmd, extra))) return false;
    injectKnobs(true, Arrays.asList("zram.num_devices=1", ZRAM_ARG + "=" + zramMb(mem), "sysctl.vm.swappiness=100"), cmd, extra);
    return true;
  }

  /** 手写了 vm.zram，但是看不懂或者太大 */
  static boolean zramOdd(List<String> extra) {
    String own = knobValue(extra, ZRAM_ARG);
    return own != null && !own.matches("0*") && (!own.matches("0*[1-9]\\d{0,4}") || Integer.parseInt(own) > ZRAM_MAX);
  }

  // ---- 同址：只同步改过的页（内核 v129 的修复，默认开；不是加速，不进逐项测试，同址保护也不动它） ----

  static final String SYNC_PREF = "cohostSync", SYNC_TITLE = "同址：只同步改过的页（v129）", SYNC_OFF_ARG = "cohost_sync=0";

  /**
   * 开关关着就补 cohost_sync=0；开着什么都不带（内核默认就是开）。最后不是同址模式（没有 cohost= 或者是 off）不补，附加内核参数里写了
   * cohost_sync 的以它为准。返回补了没有。
   */
  static boolean injectSyncOff(boolean on, List<String> cmd, List<String> extra) {
    String p = finalPolicy(cmd, extra);
    return !on && p != null && !p.equals("off") && injectKnobs(true, Arrays.asList(SYNC_OFF_ARG), cmd, extra) > 0;
  }

  /** 日志里写的一行：最终命令行里关掉了「只同步改过的页」（开关关的或手写的）；没关返回 null */
  static String syncNote(List<String> cmd) {
    return "0".equals(knobValue(cmd, argKey(SYNC_OFF_ARG))) ? "同址同步：「只同步改过的页」关着（" + SYNC_OFF_ARG + "），和 v128 一样整段同步" : null;
  }

  // ---- 编译 bpf 程序（内核补丁 0129，默认关） ----

  /** 设置项的值就是内核参数的值：0 = 关（不带参数）、test = 开机时只自测、1 = 自测过了就用 */
  static final String JIT_PREF = "bpfJit", JIT_TITLE = "编译 bpf 程序", JIT_ARG = "um_bpf_jit";
  static final String[] JIT_VALUES = {"0", "test", "1"}, JIT_NAME = {"关", "只自测", "开"};

  /** 设置里是第几个；没设过、认不出来的算关 */
  static int jitMode(String pref) {
    return Math.max(0, Arrays.asList(JIT_VALUES).indexOf(pref));
  }

  /** 日志里写的一行：最终命令行里它不是关着的；关着是 null */
  static String jitNote(List<String> cmd) {
    String v = knobValue(cmd, JIT_ARG);
    return v == null || v.equals("0") ? null : JIT_TITLE + "：" + JIT_NAME[jitMode(v)] + "（" + JIT_ARG + "=" + v + "）。结果看内核日志里 um_bpf_jit: 开头的行";
  }

  // ---- 系统文件直接映射（内核补丁 um_direct，仓库见 DirectMap；默认关） ----

  /** 设置项的值（整数）就是内核参数的值：0 = 关（不带参数）、1 = 只映射数据、2 = 数据和程序 */
  static final String DIRECT_PREF = "directMap", DIRECT_TITLE = "系统文件直接映射", DIRECT_ARG = "um_direct", DIRECT_STORE_ARG = "um_direct_store";
  static final String[] DIRECT_NAME = {"关", "只映射数据", "数据和程序"};

  /** 认不出来的算关 */
  static int directMode(int pref) {
    return pref == 1 || pref == 2 ? pref : 0;
  }

  /** 日志里写的一行：最终命令行里哪些加速是开着的（值不是 0），不管是开关带的还是手写的；一项都没有返回 null */
  static String accelNote(List<String> cmd) {
    StringBuilder sb = new StringBuilder();
    for (Accel a : ACCEL) {
      StringBuilder on = new StringBuilder();
      boolean own = false;  // 只有 um_tlb_batch 不算「新进程按需映射」开着：那是旧开关单独开的，写在 fork 实验那行里
      for (String x : a.args) {
        String k = argKey(x), v = knobValue(cmd, k);
        if (v == null || v.isEmpty() || v.equals("0")) continue;
        if (!TLB_BATCH_ARGS.contains(x)) own = true;
        on.append(on.length() > 0 ? " " : "").append(k).append('=').append(v);
      }
      if (own) sb.append(sb.length() > 0 ? "、" : "").append(a.title).append("（").append(on).append("）");
    }
    return sb.length() == 0 ? null : sb.toString();
  }

  /** key 在最终命令行里的值（第一个）；没写返回 null，只写 key 返回 "" */
  static String knobValue(List<String> cmd, String key) {
    for (String a : cmd) {
      if (!key.equals(argKey(a))) continue;
      int i = a.indexOf('=');
      return i < 0 ? "" : a.substring(i + 1);
    }
    return null;
  }

  /** 日志里写的一行：最终命令行里哪些 fork 实验开关是开着的（值不是 0）；都没开返回 null */
  static String forkTuneNote(List<String> cmd) {
    StringBuilder sb = new StringBuilder();
    String[] keys = {"cohost_spawn_spin", "cohost_spawn_cpus", "um_tlb_batch"};
    for (String k : keys) {
      String v = knobValue(cmd, k);
      if (v == null || v.isEmpty() || v.equals("0")) continue;
      if (sb.length() > 0) sb.append(' ');
      sb.append(k).append('=').append(v);
    }
    return sb.length() == 0 ? null : sb.toString();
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
