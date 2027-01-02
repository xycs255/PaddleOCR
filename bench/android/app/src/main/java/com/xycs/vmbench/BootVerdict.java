package com.xycs.vmbench;

import java.util.regex.Pattern;

/**
 * 一次开机为什么没到桌面：一行行喂控制台，进程结束时给结论。只有纯逻辑，认不出来就说认不出来，不猜。
 *
 * <p>哪个服务让 init 重启、哪个服务反复退出，和诊断摘要用同一份解析（{@link LogDigest.Reboots}、{@link LogDigest.Loops}），两边不会说出两个答案。
 * 崩在哪儿控制台里没有，由引擎取到墓碑以后交进来（{@link #crashes}）。
 * 只认内核和 init 自己打在行首的话，控制台回显的命令不算；第一个原因才是原因，后面的多半是它引出来的。
 */
final class BootVerdict {
  /**
   * ASKED = 虚拟机里有程序自己要求重启 / 关机（装完模块、敲了 reboot），不是出了错；LOOP = 开机少不了的服务反复退出，一直到不了桌面；
   * CRASH = 日志里没说为什么停，但这次开机有这样的进程崩过（不一定是它引起的）
   */
  enum Kind { SERVICE, CRITICAL, INIT_FATAL, DATA_ERROR, WIPE_REQUEST, PANIC, HOST_KILLED, STALLED, NO_START, ASKED, LOOP, CRASH, UNKNOWN }

  /** 系统开机时的自检：看的是内核能力、分区和加密，和 App 换哪种开机方式多半没关系 */
  private static final Pattern SELF_TEST = Pattern.compile("bpfloader|netbpfload|netd1shot|apexd|vold|boringssl");
  private static final Pattern WIPE = Pattern.compile("(?:reboot,)?recovery(?:[,-].*)?");
  /** ubdq1 这样带分区号的：只有底层分区（{@link Parts}）那块盘有 */
  private static final Pattern PARTITION = Pattern.compile("\\(device ubd[a-z]\\d");
  private static final Pattern DATA = Pattern.compile("mount_userdata|userdata_fail");
  /** 程序要求重启，但说的理由是出了事：不能当成用户要的 */
  private static final Pattern BAD = Pattern.compile("fail|missing|error|crash|panic|watchdog|rescue|corrupt", Pattern.CASE_INSENSITIVE);

  /** init 停下以前自己说的出了什么错 */
  private static final Pattern FAILED = Pattern.compile("fail|could not|cannot|unable|error|No such file", Pattern.CASE_INSENSITIVE);

  /** vinit 的 die()：说完原因就一直等着，不会退出（vinit.c） */
  private static final String VINIT_DIE = "vinit: 失败：";

  private final LogDigest.Reboots init = new LogDigest.Reboots();
  private final LogDigest.Loops loops = new LogDigest.Loops();
  private Tombstones.Found found;
  private CrashBlame blame = CrashBlame.NONE;
  /** 进程是用户或者 App 停的：被杀掉的退出码说明不了什么 */
  boolean ours;
  /** 只崩过一次就停了的（{@link Kind#CRASH}），上一次没开成也崩在同一处：由 {@link BootDoctor} 填，这里只看得到一次开机 */
  boolean again;
  /** 厂商系统带着 GPU 直通，直通在这台上还没到过桌面：系统自己反复崩的也先怪它，换一次兼容图形 */
  volatile boolean gpuNew;
  private boolean ext4;
  private String hint;
  /** init 自己上一句说的，它停下时就是原因 */
  private String said = "";
  private boolean stuck, reached;

  /** 结论；{@link #end} 之前可能是 null */
  Kind kind;
  /** 出事的服务；不知道是空串 */
  String service = "";
  /** init 说的重启原因；没有是空串 */
  String reason = "";
  /** 日志里说明原因的那一行；没有是空串 */
  String evidence = "";

  /** 返回 true = 开机少不了的服务刚刚自己退出了一次：值得去看看它崩在哪儿 */
  synchronized boolean line(String raw, double sec) {
    if (raw.contains("$(") || raw.contains("grep -")) return false;
    String l = raw.startsWith("[") ? CohostCheck.strip(raw) : raw;
    init.add(l, 0, sec);
    boolean died = loops.add(l, 0, sec);
    if (died) look();
    if (kind == null) first(l);
    return died;
  }

  private void first(String l) {
    if (l.startsWith("EXT4-fs error (device ")) ext4 |= !PARTITION.matcher(l).find();  // 底层分区坏了会自己重建，和 /data 没关系
    else if (l.startsWith("Kernel panic - not syncing")) first(ext4 || l.contains(": EXT4-fs (") ? Kind.DATA_ERROR : Kind.PANIC, l);
    else if (init.blamed()) {
      first(init.critical() ? Kind.CRITICAL : Kind.SERVICE, l);
      service = init.service();
    } else if (l.startsWith("init: InitFatalReboot")) first(Kind.INIT_FATAL, said.isEmpty() ? l : said);
    else if (l.startsWith(VINIT_DIE)) {
      stuck = true;
      first(Kind.NO_START, l);
    } else if (hint == null) hint = l.startsWith("vinit: VMGPU FAIL ") ? "虚拟机里 GPU 直通走不通" : CohostCheck.fatal(l);
    if (l.startsWith("init: ")) said = FAILED.matcher(l).find() ? l : "";
  }

  private void first(Kind k, String l) {
    kind = k;
    evidence = l.length() > 200 ? l.substring(0, 200) : l;
  }

  /** 取到了这次开机的崩溃记录 */
  synchronized void crashes(Tombstones.Found f) {
    found = f;
    look();
  }

  private void look() {
    blame = CrashBlame.of(found, kind == Kind.CRITICAL ? service : loops.service());
  }

  /** 到桌面了：之前退过几次都不算 */
  synchronized void booted() {
    gpuNew = false;
    loops.booted();
  }

  /** 开机少不了的服务反复退出：等多久都到不了桌面 */
  synchronized boolean looping() {
    return loops.looping();
  }

  /** 图形服务退了这么多次还没取到崩在哪儿，就不等了 */
  private static final int BLIND = 6;

  /** 反复崩溃，而且是图形的东西：崩在图形的库里；或者退的就是图形服务自己，等了几次也没取到记录 */
  synchronized boolean graphicsLoop() {
    if (!loops.looping()) return false;
    return blame.where == CrashBlame.Where.GRAPHICS || !blame.known() && loops.count() >= BLIND && GpuGuard.GFX.matcher(loops.service()).matches();
  }

  /** 崩在哪儿；还不知道是 {@link CrashBlame#NONE} */
  synchronized CrashBlame blame() {
    return blame;
  }

  /**
   * 系统自己的毛病：崩的地方和图形没有关系，而且每次都一样。反复退出时比这次开机里的几次，只崩过一次就停了的比上一次开机（崩过不等于就是它弄停的）。
   * 反复退出时虚拟机又被手机关掉的，原因还是它。
   */
  synchronized boolean systemFault() {
    if (blame.where != CrashBlame.Where.SYSTEM) return false;
    if (kind == Kind.CRASH) return again;
    return kind == Kind.CRITICAL || loops.looping() && (kind == null || kind == Kind.LOOP || kind == Kind.HOST_KILLED);
  }

  /** 进程结束了。exit = 退出码，stage = 走到第几步，stalled = 开了很久没到桌面、被用户停掉的 */
  synchronized BootVerdict end(int exit, int stage, boolean stalled) {
    reason = init.said();
    reached = stage >= VmEngine.DONE;
    if (WIPE.matcher(reason).matches()) kind = Kind.WIPE_REQUEST;  // 不管是谁引起的，都不能照做
    look();
    if (kind != null) return this;
    boolean killed = exit == 137 || exit == 9;
    if (loops.looping() && !DATA.matcher(reason).find()) kind = killed && !ours ? Kind.HOST_KILLED : Kind.LOOP;
    else if (stalled) kind = Kind.STALLED;
    else if (killed) kind = Kind.HOST_KILLED;
    else if (DATA.matcher(reason).find()) kind = Kind.DATA_ERROR;
    else if (SELF_TEST.matcher(reason).find()) kind = Kind.SERVICE;
    else if (init.asker() != null && !BAD.matcher(reason).find()) kind = Kind.ASKED;
    else if (stage == 0 && reason.isEmpty()) kind = Kind.NO_START;
    else kind = !reached && reason.isEmpty() && blame.known() ? Kind.CRASH : Kind.UNKNOWN;
    return this;
  }

  /** 数据分区出事，而且内核自己说了盘上有错（EXT4-fs error、因为它停的）。init 只说「没挂上」的不算：也可能是碰盘的程序被拦了 */
  synchronized boolean diskErrors() {
    return kind == Kind.DATA_ERROR && (ext4 || evidence.startsWith("Kernel panic"));
  }

  boolean selfTest() {
    return kind == Kind.SERVICE && SELF_TEST.matcher(service + " " + reason).find();
  }

  /** vinit 自己说走不下去了，停在那儿等：换开机方式没有用 */
  synchronized boolean stuck() {
    return stuck;
  }

  /** 原因很清楚，和图形方式没关系：不记到 GPU 直通头上，也不用换兼容图形。看到过系统自己反复崩溃的，后来怎么停的都一样；直通还没到过桌面的（{@link #gpuNew}）这一条不算数，说得太早 */
  synchronized boolean notGpu() {
    return selfTest() || stuck || !gpuNew && (systemFault() || loops.looping() && blame.where == CrashBlame.Where.SYSTEM) || kind == Kind.ASKED || kind == Kind.WIPE_REQUEST || kind == Kind.DATA_ERROR;
  }

  /** 给人看的一句。会写进 last.log：不能出现摘要当成崩溃的字样 */
  synchronized String cause() {
    if (kind == null) return loop();  // 还开着
    String asker = init.asker(), who = service.isEmpty() ? "一个服务" : "服务「" + LogDigest.cut(service, 60) + "」", why = reason.isEmpty() ? "" : "（" + reason + "）";
    switch (kind) {
      case SERVICE: return selfTest() ? "系统自检没通过：" + (service.isEmpty() ? reason : LogDigest.cut(service, 60)) : "系统的" + who + "没启动成功" + why;
      case CRITICAL: return "系统的" + who + "反复退出" + (blame.text.isEmpty() ? "" : "，每次都在同一处：" + blame.text);
      case LOOP: return loop();
      case CRASH: return "没到桌面就停了，日志里没说原因；停之前 " + LogDigest.cut(blame.process, 60) + " 崩溃过" + (blame.text.isEmpty() ? "" : "：" + blame.text);
      case INIT_FATAL: return "安卓的 init 自己停了" + why;
      case DATA_ERROR: return "这台的数据分区读写有问题" + why;
      case WIPE_REQUEST: return (looping() ? loop() + "。接着" : "") + "系统要求进恢复模式（多半是想清空数据）";
      case PANIC: return "虚拟机的内核停了";
      case HOST_KILLED: return (looping() ? loop() + "。后来" : "") + "虚拟机被手机系统关掉了";
      case STALLED: return "开了很久没到桌面";
      case NO_START: return "虚拟机没能运行起来" + (stuck ? "：" + evidence.substring(VINIT_DIE.length()) : "");
      case ASKED: return "虚拟机里的程序" + (asker == null || asker.isEmpty() ? "" : "（" + LogDigest.cut(asker, 40) + "）") + "要求重启或关机" + why;
      default: return !reason.isEmpty() ? "系统自己要求重启" + why : hint != null ? hint : (reached ? "虚拟机自己重启了" : "没到桌面就停了") + "，日志里没看出原因";
    }
  }

  private String loop() {
    if (!loops.looping()) return "没到桌面";
    String s = loops.service(), n = "（" + loops.count() + " 次）";
    if (blame.known()) return "安卓开机要用的 " + LogDigest.cut(blame.process, 60) + " 反复崩溃" + n + "，每次都在同一处" + (blame.text.isEmpty() ? "" : "：" + blame.text);
    return "安卓开机要用的服务「" + LogDigest.cut(s, 60) + "」反复退出" + n + "，到不了桌面";
  }
}
