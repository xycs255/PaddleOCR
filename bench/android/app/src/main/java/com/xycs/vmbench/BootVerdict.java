package com.xycs.vmbench;

import java.util.regex.Pattern;

/**
 * 一次开机为什么没到桌面：一行行喂控制台，进程结束时给结论。只有纯逻辑，认不出来就说认不出来，不猜。
 *
 * <p>哪个服务让 init 重启，和诊断摘要用同一份解析（{@link LogDigest.Reboots}），两边不会说出两个答案。
 * 只认内核和 init 自己打在行首的话，控制台回显的命令不算；第一个原因才是原因，后面的多半是它引出来的。
 */
final class BootVerdict {
  /** ASKED = 虚拟机里有程序自己要求重启 / 关机（装完模块、敲了 reboot），不是出了错 */
  enum Kind { SERVICE, CRITICAL, INIT_FATAL, DATA_ERROR, WIPE_REQUEST, PANIC, HOST_KILLED, STALLED, NO_START, ASKED, UNKNOWN }

  /** 系统开机时的自检：看的是内核能力、分区和加密，和 App 换哪种开机方式多半没关系 */
  private static final Pattern SELF_TEST = Pattern.compile("bpfloader|netbpfload|netd1shot|apexd|vold|boringssl");
  private static final Pattern WIPE = Pattern.compile("(?:reboot,)?recovery(?:[,-].*)?");
  private static final Pattern DATA = Pattern.compile("mount_userdata|userdata_fail");
  /** 程序要求重启，但说的理由是出了事：不能当成用户要的 */
  private static final Pattern BAD = Pattern.compile("fail|missing|error|crash|panic|watchdog|rescue|corrupt", Pattern.CASE_INSENSITIVE);

  /** vinit 的 die()：说完原因就一直等着，不会退出（vinit.c） */
  private static final String VINIT_DIE = "vinit: 失败：";

  private final LogDigest.Reboots init = new LogDigest.Reboots();
  private boolean ext4;
  private String hint;
  private boolean stuck, reached;

  /** 结论；{@link #end} 之前可能是 null */
  Kind kind;
  /** 出事的服务；不知道是空串 */
  String service = "";
  /** init 说的重启原因；没有是空串 */
  String reason = "";
  /** 日志里说明原因的那一行；没有是空串 */
  String evidence = "";

  synchronized void line(String raw, double sec) {
    if (raw.contains("$(") || raw.contains("grep -")) return;
    String l = raw.startsWith("[") ? CohostCheck.strip(raw) : raw;
    init.add(l, 0, sec);
    if (kind != null) return;
    if (l.startsWith("EXT4-fs error (device ")) ext4 = true;
    else if (l.startsWith("Kernel panic - not syncing")) first(ext4 || l.contains(": EXT4-fs (") ? Kind.DATA_ERROR : Kind.PANIC, l);
    else if (init.blamed()) {
      first(init.critical() ? Kind.CRITICAL : Kind.SERVICE, l);
      service = init.service();
    } else if (l.startsWith("init: InitFatalReboot")) first(Kind.INIT_FATAL, l);
    else if (l.startsWith(VINIT_DIE)) {
      stuck = true;
      first(Kind.NO_START, l);
    } else if (hint == null) hint = l.startsWith("vinit: VMGPU FAIL ") ? "虚拟机里 GPU 直通走不通" : CohostCheck.fatal(l);
  }

  private void first(Kind k, String l) {
    kind = k;
    evidence = l.length() > 200 ? l.substring(0, 200) : l;
  }

  /** 进程结束了。exit = 退出码，stage = 走到第几步，stalled = 开了很久没到桌面、被用户停掉的 */
  synchronized BootVerdict end(int exit, int stage, boolean stalled) {
    reason = init.said();
    reached = stage >= VmEngine.DONE;
    if (WIPE.matcher(reason).matches()) kind = Kind.WIPE_REQUEST;  // 不管是谁引起的，都不能照做
    if (kind != null) return this;
    if (stalled) kind = Kind.STALLED;
    else if (exit == 137 || exit == 9) kind = Kind.HOST_KILLED;
    else if (DATA.matcher(reason).find()) kind = Kind.DATA_ERROR;
    else if (SELF_TEST.matcher(reason).find()) kind = Kind.SERVICE;
    else if (init.asker() != null && !BAD.matcher(reason).find()) kind = Kind.ASKED;
    else if (stage == 0 && reason.isEmpty()) kind = Kind.NO_START;
    else kind = Kind.UNKNOWN;
    return this;
  }

  boolean selfTest() {
    return kind == Kind.SERVICE && SELF_TEST.matcher(service + " " + reason).find();
  }

  /** vinit 自己说走不下去了，停在那儿等：换开机方式没有用 */
  synchronized boolean stuck() {
    return stuck;
  }

  /** 原因很清楚，和图形方式没关系：不记到 GPU 直通头上 */
  boolean notGpu() {
    return selfTest() || stuck || kind == Kind.ASKED || kind == Kind.WIPE_REQUEST || kind == Kind.DATA_ERROR;
  }

  /** 给人看的一句。会写进 last.log：不能出现摘要当成崩溃的字样 */
  String cause() {
    String asker = init.asker(), who = service.isEmpty() ? "一个服务" : "服务「" + LogDigest.cut(service, 60) + "」", why = reason.isEmpty() ? "" : "（" + reason + "）";
    switch (kind) {
      case SERVICE: return selfTest() ? "系统自检没通过：" + (service.isEmpty() ? reason : LogDigest.cut(service, 60)) : "系统的" + who + "没启动成功" + why;
      case CRITICAL: return "系统的" + who + "反复退出";
      case INIT_FATAL: return "安卓的 init 自己停了" + why;
      case DATA_ERROR: return "这台的数据分区读写有问题" + why;
      case WIPE_REQUEST: return "系统要求进恢复模式（多半是想清空数据）";
      case PANIC: return "虚拟机的内核停了";
      case HOST_KILLED: return "虚拟机被手机系统关掉了";
      case STALLED: return "开了很久没到桌面";
      case NO_START: return "虚拟机没能运行起来" + (stuck ? "：" + evidence.substring(VINIT_DIE.length()) : "");
      case ASKED: return "虚拟机里的程序" + (asker == null || asker.isEmpty() ? "" : "（" + LogDigest.cut(asker, 40) + "）") + "要求重启或关机" + why;
      default: return !reason.isEmpty() ? "系统自己要求重启" + why : hint != null ? hint : (reached ? "虚拟机自己重启了" : "没到桌面就停了") + "，日志里没看出原因";
    }
  }
}
