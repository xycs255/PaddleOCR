package com.xycs.vmbench;

/**
 * 客户机屏幕几何（纯 Java，不依赖 Android，离线可测：tools/GuestGeometryTest.java）。
 * 三件事：按手机屏幕算客户机分辨率、按手机 dp 宽度算客户机密度、把触摸/视图尺寸按精确比例换算。
 */
public final class GuestGeometry {
  private GuestGeometry() {}

  /** 质量档：宽 720 / 900 / 1080 / 手机原生 */
  public static final int Q_SMOOTH = 0, Q_BALANCED = 1, Q_SHARP = 2, Q_NATIVE = 3, Q_COUNT = 4;
  /** 没记录过手机屏幕时的回退值 */
  public static final int DEF_W = 1080, DEF_H = 2340, DEF_DPI = 420;
  /** 内核触摸屏的绝对坐标范围 0..32767，和分辨率无关 */
  public static final int TOUCH_MAX = 32767;

  private static final int[] TARGET_W = {720, 900, 1080, Integer.MAX_VALUE};
  private static final long CAP_NORMAL = 2_700_000L, CAP_NATIVE = 3_700_000L;
  private static final int MIN_W = 256, MAX_W = 2048, MAX_H = 4096;

  /** 手机竖屏像素 → 客户机 {宽, 高}（宽对齐 8、高取偶数、总像素有上限）。方向无关，≤0 用默认值 */
  public static int[] guestSize(int hostW, int hostH, int q) {
    int pw = Math.min(hostW, hostH), ph = Math.max(hostW, hostH);
    if (pw <= 0 || ph <= 0) { pw = Math.min(DEF_W, DEF_H); ph = Math.max(DEF_W, DEF_H); }
    q = clampQ(q);
    long cap = q == Q_NATIVE ? CAP_NATIVE : CAP_NORMAL;
    int w = (int) Math.min((long) TARGET_W[q], pw);
    if ((long) w * evenH(w, pw, ph) > cap) w = (int) Math.floor(Math.sqrt((double) cap * pw / ph));
    w = Math.min(MAX_W, Math.max(MIN_W, w & ~7));
    int h = evenH(w, pw, ph);
    // 高取偶数可能多出一行，保证总像素不越限
    while (w > MIN_W && (long) w * h > cap) { w -= 8; h = evenH(w, pw, ph); }
    return new int[] {w, Math.min(h, MAX_H)};
  }

  private static int evenH(int w, int pw, int ph) {
    return (int) Math.round((double) w * ph / pw / 2.0) * 2;
  }

  /** 客户机密度：和手机同样的 dp 宽度（hostDpi * guestW / 手机宽），取 4 的倍数，夹到 [120, 640] */
  public static int dpiFor(int hostDpi, int hostW, int hostH, int guestW) {
    int pw = Math.min(hostW, hostH);
    if (hostDpi <= 0) hostDpi = DEF_DPI;
    if (pw <= 0) pw = Math.min(DEF_W, DEF_H);
    double d = (double) hostDpi * guestW / pw;
    int v = (int) Math.round(d / 4.0) * 4;
    return Math.max(120, Math.min(640, v));
  }

  /**
   * 在可用空间里放一个 gw:gh 的视图。比例差 ≤ tol 就铺满（消除取整造成的 1px 黑边），
   * 否则按比例取最大（整数向下取整，和旧 onMeasure 一致）。
   */
  public static int[] fitView(int availW, int availH, int gw, int gh, double tol) {
    availW = Math.max(0, availW);
    availH = Math.max(0, availH);
    if (availW == 0 || availH == 0 || gw <= 0 || gh <= 0) return new int[] {availW, availH};
    double ra = (double) availW / availH, rg = (double) gw / gh;
    if (Math.abs(ra - rg) / rg <= tol) return new int[] {availW, availH};
    int h = (int) ((long) availW * gh / gw);
    if (h <= availH) return new int[] {availW, h};
    return new int[] {(int) ((long) availH * gw / gh), availH};
  }

  /** 视图内坐标（px）→ 0..32767，越界夹紧 */
  public static int touch(float p, int extent) {
    float f = p / Math.max(1, extent);
    if (!(f > 0f)) f = 0f; // 含 NaN
    if (f > 1f) f = 1f;
    return Math.round(f * TOUCH_MAX);
  }

  public static int clampQ(int q) {
    return Math.max(0, Math.min(Q_COUNT - 1, q));
  }

  public static String qualityLabel(int q) {
    switch (clampQ(q)) {
      case Q_SMOOTH: return "流畅";
      case Q_BALANCED: return "均衡";
      case Q_SHARP: return "清晰";
      default: return "原生";
    }
  }
}
