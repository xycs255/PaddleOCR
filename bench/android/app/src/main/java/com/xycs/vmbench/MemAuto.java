package com.xycs.vmbench;

/**
 * 厂商系统的内存「自动」：按开机那一刻手机可用多少来给，不再只看手机一共多少。只算数，不碰系统。普通系统、用户自己定的不走这里
 * （{@link VmStore#memMb}）。
 *
 * <p>数字从哪来（「日志」= v157–v160 一加 13 真机，手机共 15107 MB，一加的安卓 16）：
 * <ul>
 * <li>虚拟机要多少：给 4608 MB 那次，开机 120 秒时匿名 2002、slab 249、页表 123、映射着的文件 992、线程的栈和别的 514、开机就留走的 136，
 *     合计 4016 MB，这些一点也省不掉。所以至少给 {@link #LEAST} = 4096。读过的文件那时一共约 4100 MB，全放下要 7 GB 多；
 *     那一分钟里丢了又读回来的是 2095 MB，常用的那部分再多 1.5 GB 左右就放得下，所以最多 {@link #MOST} = 6144。
 * <li>手机要留多少：总数的 1/8（1888 MB），归还内存那边叫「紧张」的线（{@link MemGive.Gate#tight}）。给 6144 那次手机只剩 1069 MB，之前一次切到后台 85 秒
 *     就被杀了；给 4608 的两次剩 1874–2829 MB，没有被杀。
 * <li>虚拟机以外还要多少（{@link #AROUND}）：App 自己、画面缓冲、一百多个宿主进程的页表和线程。开机时可用 7159 MB，120 秒时 1967 MB，虚拟机占 4597 MB：
 *     差 595 MB。60 秒时的两次差 903 和 −357 MB（手机自己在压缩内存），取中间稳定下来的那个。
 * </ul>
 * 照这个算，开机时可用 7.1 GB（日志里的那两次）还是给 4.5 GB，和以前一样；手机只剩 4 GB 时给 4 GB，可用 8.5 GB 以上才给 6 GB。
 */
final class MemAuto {
  /** 开关，默认开；关着就是 v161 的「手机内存的 1/3」 */
  static final String PREF = "makerMem", TITLE = "厂商系统按手机剩的内存给";
  static final int LEAST = 4096, MOST = 6144, AROUND = 600;
  private static final int STEP = 512;

  private MemAuto() {}

  /** 至少给多少：手机小的，和以前的「自动」一样就行，不逼它多给 */
  static long least(long total) {
    return Math.min(LEAST, VmStore.autoMemMb(total));
  }

  /** 最多给多少：不超过设置里提醒的那条线（手机内存的 45%）；以前就给得更多的大内存手机照旧 */
  static long most(long total) {
    return Math.max(VmStore.autoMemMb(total), Math.min(MOST, total * 45 / 100 / STEP * STEP));
  }

  /** 没取整的 */
  static long raw(long total, long avail) {
    return avail - AROUND - total / 8;
  }

  /**
   * 给多少 MB。avail 是手机现在可用的 MB，不知道是 0 或负数：和以前一样只看总数。shown 是上次算出来的（界面上正写着的），0 = 没有：
   * 差得不多就还用它，免得手机可用的内存在分界线上晃，写着 4.5 GB 一点开机却给了 4 GB。
   */
  static long pick(long total, long avail, long shown) {
    if (avail <= 0) return shown > 0 ? shown : VmStore.autoMemMb(total);
    long lo = least(total), hi = most(total), raw = Math.min(hi, Math.max(lo, raw(total, avail)));
    if (Math.abs(raw - shown) <= STEP * 3 / 4) return shown;
    return Math.min(hi, Math.max(lo, (raw + STEP / 2) / STEP * STEP));
  }
}
