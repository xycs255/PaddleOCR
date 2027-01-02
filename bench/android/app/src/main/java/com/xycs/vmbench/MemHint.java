package com.xycs.vmbench;

/**
 * 开着虚拟机时手机内存不够、App 被关了（{@link AppExit}）：下次打开 App 说一句，给一个改小内存的按钮。
 * 只提醒，不替用户改；一次事只记一条，改了内存或者点了「知道了」就没了。
 */
final class MemHint {
  /** 设置名的开头，后面接这台的编号；值是「时刻 类型 那时给了多少 MB」，占得太多的末尾有 big */
  static final String PREF = "memHint.";

  final long at;
  final AppExit.Kind kind;
  /** 那时给了虚拟机多少 MB */
  final long mem;
  /** 手机的清理写明是占得太多（{@link MemCap#tooBig}） */
  final boolean big;
  /** 一加、OPPO、realme 的游戏助手。在它的「游戏管理」里添加过的应用，清理程序按游戏算：前台不按占多少来关，后台的线也高一点（反编译公开系统查实，没在手机上试过） */
  static final String GAMES = "com.oplus.games";

  private MemHint(long at, AppExit.Kind kind, long mem, boolean big) {
    this.big = big;
    this.at = at;
    this.kind = kind;
    this.mem = mem;
  }

  /** 这次值不值得说；不说是 null。手机自带的清理（o-kill）没写是不是内存，给得超过提醒线才说；写明占得太多的（{@link MemCap#tooBig}）都说 */
  static MemHint of(AppExit x, long mem, long total) {
    if (x.raw == null) return null;
    boolean oem = AppExit.okill(x.raw) != null && (MemCap.tooBig(x.raw) || mem > total * 0.45);
    return x.kind == AppExit.Kind.MEMORY || oem ? new MemHint(x.raw.at, x.kind, mem, MemCap.tooBig(x.raw)) : null;
  }

  String toText() {
    return at + " " + kind.name() + " " + mem + (big ? " big" : "");
  }

  static MemHint parse(String s) {
    String[] p = s == null ? new String[0] : s.split(" ");
    try {
      return p.length != 3 && p.length != 4 ? null : new MemHint(Long.parseLong(p[0]), AppExit.Kind.valueOf(p[1]), Long.parseLong(p[2]), p.length == 4);
    } catch (IllegalArgumentException e) {
      return null;
    }
  }

  /** 建议改成多少 MB：0 = 自动；-1 = 已经最小，没有可改的。auto = 「自动」现在会给多少，isAuto = 那次就是自动给的 */
  static int advice(long mem, long auto, boolean isAuto) {
    if (!isAuto && mem > auto) return 0;
    if (mem <= VmStore.MIN_MEM_MB) return -1;
    return (int) Math.max(VmStore.MIN_MEM_MB, mem * 3 / 4 / 512 * 512);
  }

  String text(String name, long total) {
    String big = "它设了 " + VmStore.memText(mem) + " 内存，手机一共 " + VmStore.memText(total / 512 * 512);
    return "开着「" + name + "」时，" + (kind == AppExit.Kind.MEMORY ? "手机内存不够，系统把 App 关了：" + big : "手机自带的清理把 App 关了，没写原因，可能是内存：" + big)
        + (mem <= VmStore.MIN_MEM_MB ? "。内存已经是最小的，开着时少开别的 App" : "");
  }

  static String button(int advice, long auto) {
    return advice == 0 ? "改成自动（" + VmStore.memText(auto) + "）" : "改成 " + VmStore.memText(advice);
  }
}
