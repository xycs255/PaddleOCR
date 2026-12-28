package com.xycs.vmbench;

/**
 * 厂商系统的内存「自动」：手机现在空得多时，比「手机内存的 1/3」多给一点。默认关，关着就是 v161 的。只算数，不碰系统；
 * 普通系统、用户自己定的不走这里（{@link VmStore#memMb}）。
 *
 * <p>只往上，不往下。数字从哪来（「日志」= v157–v161 一加 13 真机，手机共 15107 MB，一加的安卓 16）：
 * <ul>
 * <li>不少给：给 4608 MB 那次，开机 120 秒时匿名 2002、slab 249、页表 123、映射着的文件 992、线程的栈和别的 514、开机就留走的 136，合计 4016 MB
 *     一点也省不掉，内核还要留 156–221 MB 空闲。再少一档（4096）就一点文件缓存也放不下了；手机紧张时要由归还内存去管。
 * <li>最多 {@link #MOST}：那一分钟丢了又读回来的是 2095 MB，再多 1.5 GB 左右就放得下。v161 手动给 6144 的那次用户说顺畅了很多（同时还改了别的参数，分不开）。
 * <li>手机要留 {@link #leave}：归还内存那边叫「宽松」的线（{@link MemGive.Gate#relaxed}），前台低于它就要开始向虚拟机要内存。两边必须是同一条：
 *     这里留得比它少，多给的转头就被要回去，丢掉的文件还得再读一遍。改了一边，另一边要跟着改。
 * <li>虚拟机以外还要 {@link #AROUND}：App 自己、画面缓冲、一百多个宿主进程的页表和线程。日志里三次算出来是 903、595、−357 MB（手机自己在压缩内存），取最大的。
 * </ul>
 * v169 那台 15 GB 手机在厂商系统上给的是 4608（开机时可用 8088，算出来 4353，就用最少的那档），以前手动给 6144：4608 时开机后第一、二分钟手机可用 1566、2189 MB，
 * 6144 的几次最低 1141–1546，有一次手机说整体内存很紧（onLowMemory，发给所有应用的，不是说马上杀我们）。代价是头三分半多读回约 1.8 GB 文件（6144 是 0.1–1.2 GB）。所以不改，想用内存换流畅的自己选 6 GB。
 * 那次别的一共用了 1911（60 秒）、1288（120 秒），超过 {@link #AROUND}；{@link #leave} 比「紧张」那条线多留了 944，盖得住，还是用 903。
 * 照这个算，15 GB 的手机开机时可用 8.6 GB 以上才多给，可用 9.6 GB 以上给到 6 GB；日志里可用 7.1 GB 的那几次还是 4.5 GB。
 */
final class MemAuto {
  /** 开关，默认关：给得多，手机剩得就少，v160 给 6144 的一次切到后台 85 秒被杀了 */
  static final String PREF = "makerMem", TITLE = "厂商系统：手机空得多时多给内存";
  static final int MOST = 6144, AROUND = 903;
  private static final int STEP = 512;

  private MemAuto() {}

  /** 给完以后手机至少还剩多少才不会马上被要回去（MB） */
  static long leave(long total) {
    return MemGive.Gate.tight(new MemGive.Phone(0, total, 0, false, false)) * 3 / 2;
  }

  /** 最多给多少：不超过设置里提醒的那条线（手机内存的 45%）；以前就给得更多的大内存手机照旧 */
  static long most(long total) {
    return most(total, VmStore.autoMemMb(total));
  }

  private static long most(long total, long least) {
    return Math.max(least, Math.min(MOST, total * 45 / 100 / STEP * STEP));
  }

  /**
   * 给多少 MB。avail 是手机现在可用的 MB，不知道是 0 或负数。shown 是上次算出来的（界面上正写着的），0 = 没有：
   * 差得不多就还用它，免得手机可用的内存在分界线上晃，写着 5 GB 一点开机却给了 4.5 GB。往下取整，不越过 {@link #leave} 的线。
   */
  static long pick(long total, long avail, long shown) {
    return pick(total, avail, shown, VmStore.autoMemMb(total));
  }

  /** lo = 不看可用多少时「自动」给的（{@link VmStore#autoFast}），再少不给 */
  static long pick(long total, long avail, long shown, long lo) {
    long hi = most(total, lo);
    if (avail <= 0) return shown >= lo && shown <= hi ? shown : lo;
    long raw = avail - AROUND - leave(total);
    if (shown >= lo && shown <= hi && raw >= shown - STEP / 4 && raw < shown + STEP * 5 / 4) return shown;
    return Math.min(hi, Math.max(lo, raw / STEP * STEP));
  }
}
