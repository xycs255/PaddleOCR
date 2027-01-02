package com.xycs.vmbench;

import android.content.SharedPreferences;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * 通用加速：厂商系统里早就一直带着、在手机上跑稳了的几样，v170 起原版安卓和 GSI 用同址模式开时也带（默认开，可以关）。
 * v179 加的 um_mprot_keep、um_fork_copy，v181 加的 {@link RunMode#TABLE_ARGS}，v184 加的 {@link RunMode#GC_ARGS}，v187 加的 {@link RunMode#EROFS_ARGS} 是例外：哪种系统都还没在手机上带着跑过（GC_ARGS 里的 um_mremap_lazy 在厂商系统上跑过）。
 * 七个内核参数（{@link RunMode#TUNE_ARGS} 和 {@link RunMode#TUNE_PARK}）、早一点回收内存、后台应用只用一半的核、按虚拟机内存放大 Java 堆。
 *
 * <p>厂商系统不归这里管：它有自己的一份（RunMode.injectTune、RomSlot.PROPS、rom.h 的 rom_bg），数一个没动，关掉这个开关也照带。
 * 安全模式一个字都不加，命令行和 v169 一样。两种模式对比、实验室开的同址模式都带着它：对比的第一次就是平常开的那次，
 * 第二次不带的话，先测哪边会影响结果。
 *
 * <p>没开到桌面归自动恢复管（和同址加速一起去掉，按虚拟机记着）；App 整个没了、到了桌面内核却出错停了，连着 {@link BadBoots#MAX} 次就关掉。
 * 原版系统带着它还没在手机上跑过。
 */
final class CommonTune {
  static final String PREF = "commonTune", TITLE = "通用加速";
  /** 日志里的开头 */
  static final String TAG = TITLE + "：";
  /** 空闲内存剩到 1%、2% 就开始回收、回收够（内核默认 0.1%）：后台慢慢收，少让正在用的应用停下来等。和 RomSlot.PROPS 里给厂商系统的一样 */
  static final String WATERMARK = "sysctl.vm.watermark_scale_factor=100";
  /** vinit 看到它才给 init.rc 加几行（vinit.c 的 bg_half）。附加内核参数里写 vm.bg=0 就是不要 */
  static final String BG = "vm.bg=1";

  private static final String HEAP = "vm.prop.dalvik.vm.heap", HEAP_SIZE = "androidboot.dalvik.vm.heapsize";
  static final String[] HEAP_NAME = {"没改", "AOSP 给 2 GB 手机的那组", "AOSP 给 4 GB 手机的那组", "AOSP 给 6 GB 手机的那组"};
  /**
   * 数照 AOSP 的 frameworks/native/build/phone-xhdpi-2048、-4096、-6144-dalvik-heap.mk 抄（谷歌的源码站从这里连不上，
   * 核对用的是 GitHub 上 LineageOS/android_frameworks_native 的 lineage-21.0、22.2，文件头是 AOSP 原来的）。
   * 顺序：heapstartsize、heapgrowthlimit、heaptargetutilization、heapminfree、heapmaxfree；heapsize 三组都是 512m。
   */
  private static final String[][] HEAPS = {{"8m", "192m", "0.75", "512k", "8m"}, {"8m", "192m", "0.6", "8m", "16m"}, {"16m", "256m", "0.5", "8m", "32m"}};
  private static final String[] HEAP_KEY = {"startsize", "growthlimit", "targetutilization", "minfree", "maxfree"};

  private final SharedPreferences prefs;
  private final BadBoots bad;

  CommonTune(SharedPreferences prefs) {
    this.prefs = prefs;
    bad = new BadBoots(prefs, PREF);
  }

  boolean on() {
    return prefs.getBoolean(PREF, true);
  }

  /** 用户自己选的：以前自动关掉的事也不提了 */
  void set(boolean on) {
    prefs.edit().putBoolean(PREF, on).apply();
    bad.forget();
  }

  String desc() {
    String off = bad.off();
    return "原版安卓和 GSI 用同址模式开时，带上厂商系统一直带着的几样：进程交接少等、早一点回收内存、后台应用只用一半的核、按内存大小放大应用的内存上限。"
        + "原版系统带着它还没在手机上跑过；开不到桌面，App 会自动不带它再开。厂商系统一直带着，不归它管。下次开机生效" + (off == null ? "" : "。" + off);
  }

  /** 是出过错自动关掉的，不是用户关的 */
  boolean autoOff() {
    return bad.off() != null;
  }

  /** 正开着的这次带着它 */
  boolean active() {
    return bad.now() != 0;
  }

  /**
   * 选哪一组 Java 堆（{@link #HEAP_NAME} 的第几个）。12 起到 17，官方模拟器的 vendor 都写着 2 GB 的那组，11 也是；内存小的不用动。
   * 只有 10 的那组还要小（每个应用最多 48 MB），2 GB 起就值得换。分界比 AOSP 的手机内存小一点：虚拟机没有手机那些占内存的固件。
   */
  static int heapOf(long mem, int api) {
    return mem >= 5632 ? 3 : mem >= 3584 ? 2 : api == 29 && mem >= 2048 ? 1 : 0;
  }

  /** 这一组的参数。heapsize 要写两遍：vendor 的 init.ranchu.rc 开机时把它压成 192m，再听 androidboot 的（10、11 听的是 ro.kernel.qemu.*，由 vinit 写） */
  static List<String> heapArgs(int which) {
    if (which == 0) return Collections.emptyList();
    List<String> l = new ArrayList<>(Arrays.asList(HEAP_SIZE + "=512m", HEAP + "size=512m"));
    for (int i = 0; i < HEAP_KEY.length; i++) l.add(HEAP + HEAP_KEY[i] + "=" + HEAPS[which - 1][i]);
    return l;
  }

  /** 附加内核参数里写了堆的随便哪一样，整组就不带：几个数是配着用的 */
  private static boolean ownHeap(List<String> extra) {
    for (String a : extra) if (a.startsWith(HEAP) || a.startsWith(HEAP_SIZE + "=")) return true;
    return false;
  }

  /**
   * 开机时补参数，排在别的可有可无的参数后面：放不下就不带，不挤掉它们。want = 是原版安卓，这次也没有别的原因不能带。
   * waits = 用户自己开了「少睡多等」：它要的 cohost_park_us 不换。返回写进日志的一行；没什么可说是 null。
   */
  String boot(boolean want, boolean waits, long mem, int api, List<String> cmd, List<String> extra) {
    bad.without();
    if (!want || !"all".equals(RunMode.finalPolicy(cmd, extra))) return null;
    if (!on()) return bad.off() == null ? null : TAG + bad.off();
    List<String> args = new ArrayList<>(RunMode.TUNE_ARGS);
    if (!waits) args.add(RunMode.TUNE_PARK);
    args.add(WATERMARK);
    args.add(BG);
    if (!GuestDefaults.addGroup(args, cmd, extra)) return TAG + "启动参数太长，这次没带";
    bad.begin(1);
    int heap = heapOf(mem, api);
    boolean own = ownHeap(extra), fits = own || GuestDefaults.addGroup(heapArgs(heap), cmd, extra);
    GuestDefaults.addGroup(RunMode.GC_ARGS, cmd, extra);
    GuestDefaults.addGroup(RunMode.TABLE_ARGS, cmd, extra);  // 放不下就用内核自己定的大小，只是多占 9 MB
    GuestDefaults.addGroup(RunMode.EROFS_ARGS, cmd, extra);
    return TAG + "带着。Java 堆" + (own ? "照附加内核参数里写的" : !fits ? "没改（启动参数太长，放不下）" : heap == 0 ? "没改（虚拟机内存 " + mem + " MB，用系统自带的）" : "用 " + HEAP_NAME[heap] + "（虚拟机内存 " + mem + " MB）");
  }

  void reached() {
    bad.reached();
  }

  /** 虚拟机停了。没到桌面的不数：那归自动恢复。返回自动关掉时要说的话，没关是 null */
  String ended(boolean desktop, boolean asked, boolean crash, boolean innocent) {
    return off(bad.ended(desktop, asked, crash, innocent || !desktop));
  }

  /** App 刚起来：上次带着它开机，还没到桌面整个 App 就没了 */
  String killed(boolean innocent) {
    return off(bad.killed(innocent));
  }

  private String off(String how) {
    if (how == null) return null;
    prefs.edit().putBoolean(PREF, false).apply();
    bad.off(how);
    return TITLE + how;
  }
}
