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

  /**
   * 视图内坐标 → 虚拟机面板的触摸坐标 {x, y}（0..32767）。面板永远是竖的：虚拟机横过来（ROTATION_90）时它自己会把面板坐标
   * 再转成横屏坐标，所以这里要先换回面板上的位置。横屏时视图左上角是面板右上角，和渲染器转画面的方向
   * （android/gfx/vmgfx.cpp applyWindowLocked 的 270 度）互逆，两边要一起改。
   */
  public static int[] panelTouch(float px, float py, int w, int h, boolean land) {
    if (!land) return new int[] {touch(px, w), touch(py, h)};
    return new int[] {TOUCH_MAX - touch(py, h), touch(px, w)};
  }

  /** 画中画窗口的宽高比 {宽, 高}：系统只收 1:2.39 到 2.39:1，超长的屏夹到边上（两边留一点黑） */
  public static int[] pipRatio(int w, int h) {
    if (w <= 0 || h <= 0) return new int[] {9, 16};
    double r = (double) w / h;
    if (r < 0.42) return new int[] {42, 100};
    if (r > 2.38) return new int[] {238, 100};
    return new int[] {w, h};
  }

  /** 录像的尺寸：编码器按 16×16 的块算，取最近的 16 的倍数（最多差 8 像素，看不出拉伸） */
  public static int[] recordSize(int w, int h) {
    return new int[] {Math.max(16, (w + 8) / 16 * 16), Math.max(16, (h + 8) / 16 * 16)};
  }

  /**
   * 编码器实际给的尺寸和要的不一样（这台手机的上限更小，系统会单独砍掉一边，画面就变形了）：
   * 返回按原比例缩到放得下的尺寸，用它重新开一次；一样（或者只是大一点）就返回 null。
   */
  public static int[] recordRetry(int[] want, int[] got) {
    if (got[0] == want[0] && got[1] == want[1]) return null;
    double k = Math.min((double) got[0] / want[0], (double) got[1] / want[1]);
    if (k >= 1) return null;
    int w = (int) (want[0] * k) / 16 * 16, h = (int) (want[1] * k) / 16 * 16;
    return new int[] {Math.max(16, w), Math.max(16, h)};
  }

  /** 录像码率（比特 / 秒）：约每像素 4 比特，夹在 4–16 Mbps */
  public static int recordBitrate(int w, int h) {
    return (int) Math.max(4_000_000L, Math.min(16_000_000L, 4L * w * h));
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
