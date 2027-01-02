package com.xycs.vmbench;

import android.view.Surface;
import java.io.File;
import java.util.Map;
import java.util.TreeMap;

/**
 * 虚拟机的「主机端 GPU」：gfxstream 渲染器（libvmgfx.so，android/gfx）在 App 进程里用手机自己的 GPU
 * 执行虚拟机发来的 OpenGL ES 指令。虚拟机内核的 goldfish_pipe 驱动连到这里的 unix socket。
 *
 * <p>渲染器每个 App 进程只起一次，之后每次启动虚拟机都连同一个 socket。
 */
final class VmGfx {
  private static native int run(String addr, int width, int height);

  private static native void stop();

  private static native void logFile(String path);

  private static native void setSurfaceNative(Surface surface, int width, int height);

  private static native int inputNative(int[] events, int count);

  // 「和真机对比」（v161）。同样可能没有
  private static native long inputProbeNative(int[] events, int count, int quietMs, int timeoutMs);

  private static native String statsNative();

  // 下面两个是后加的：libvmgfx.so 可能比界面旧（只重编了 App），没有它们时抛 UnsatisfiedLinkError，当作不支持
  private static native int capsNative();

  private static native long setRecordSurfaceNative(Surface surface, int width, int height);

  // GPU 直通的画面缓冲服务（v134）：虚拟机内核连这个 socket 要画面缓冲。同样可能没有
  private static native int nativeVmbufListen(String path);

  private static native void nativeVmbufStop();

  private static native String nativeVmbufStats();

  // 刷新率（v134）：给虚拟机的显示模式表、虚拟机现在的刷新率。同样可能没有
  private static native int nativeSetDisplayModes(int width, int height, int[] fps, boolean now);

  private static native void nativeSetVsync(int hz);

  // 传感器、定位（v146）。同样可能没有
  private static native void nativeDevSensors(int mask);

  private static native int nativeDevSend(int id, byte[] data, int len);

  // 相机（v146）。同样可能没有
  private static native int nativeCamFrame(int id, long offset, int w, int h, boolean rgba, java.nio.ByteBuffer y, java.nio.ByteBuffer u,
      java.nio.ByteBuffer v, int sw, int sh, int yStride, int uvStride, int uvStep, int rotate, boolean fit);

  // 虚拟机那边收到多少画面缓冲的更新（v150）。同样可能没有
  private static native String nativeCamStats();

  /** 着色器编了几个、花了多久、存下的二进制读回来成没成（vmgfx.h）。老的渲染器库没有，会抛 UnsatisfiedLinkError */
  private static native String nativeShaderStats();

  // 跟着手机的 vsync、直接送显时截图（v161）。同样可能没有
  private static native int nativeVsync(long deadline, long period, long lead);

  private static native int nativePaintWindow();
  /** 老的库没有这两个 */
  private static native void nativeSlideOn(int on, int phoneMilliHz, int guestHz);

  private static native String nativeSlides();

  // 现场改渲染器的一个数（v174）。同样可能没有
  private static native int nativeTune(String key, int value);

  // 图形上下文快用完了（v169）。同样可能没有
  private static native String nativeCtxWait(int timeoutMs);

  // 视频硬件解码（v181）。同样可能没有
  private static native int nativeMediaSet(String list);

  private static native String nativeMediaState();

  private static native void nativeMediaLive(String path);

  // 虚拟基带（v161）。同样可能没有
  private static native int nativeSetModem(String imei);

  /** 虚拟机的传感器、定位、相机驱动说的话交给谁 */
  static volatile DevHub devices;
  static volatile CamHub camera;
  static volatile VibHub vibrator;

  /** 渲染器的线程调（vmgfx_jni.cpp 按名字找它）：拿着锁，不能等 */
  private static void onDev(int id, int what, String text) {
    VibHub v = vibrator;
    if (v != null && v.on(id, what, text)) return;
    CamHub c = camera;
    if (c != null && c.on(id, what, text)) return;
    DevHub d = devices;
    if (d != null) d.on(id, what, text);
  }

  static final DevHub.Out DEV_OUT = new DevHub.Out() {
    @Override
    public void sensors(int mask) {
      if (fake != null || !canDevices()) return;
      nativeDevSensors(mask);
    }

    @Override
    public boolean send(int id, byte[] data, int len) {
      return fake == null && canDevices() && nativeDevSend(id, data, len) == 0;
    }
  };

  static final CamHub.Out CAM_OUT = new CamHub.Out() {
    @Override
    public boolean send(int id, byte[] data, int len) {
      return DEV_OUT.send(id, data, len);
    }

    @Override
    public boolean frame(int id, long offset, int w, int h, boolean rgba, CamHub.Pic p) {
      if (fake != null || !canCamera()) return false;
      return (p == null ? nativeCamFrame(id, offset, w, h, rgba, null, null, null, 0, 0, 0, 0, 0, 0, false)
          : nativeCamFrame(id, offset, w, h, rgba, p.y, p.u, p.v, p.w, p.h, p.yStride, p.uvStride, p.uvStep, p.rotate, p.fit)) == 0;
    }
  };

  /** 渲染器会接虚拟机的相机驱动（老的库不会） */
  static boolean canCamera() {
    return (caps() & CAP_CAMERA) != 0;
  }

  /** 渲染器会接虚拟机的传感器、定位驱动（老的库不会） */
  static boolean canDevices() {
    return (caps() & CAP_DEVICES) != 0;
  }

  private static final int CAP_RECORD = 1, CAP_ROTATE = 2, CAP_MODES = 4, CAP_DEVICES = 8, CAP_CAMERA = 16, CAP_MODEM = 32,
      CAP_VSYNC = 64, CAP_AGES = 128, CAP_SLIDES = 256, CAP_VIB = 512, CAP_CTX = 1024, CAP_TUNE = 2048, CAP_MEDIA = 4096;

  static final String DIRECT_PREF = "directPresent", ONE_GO_PREF = "oneGo", CTX_GUARD_PREF = "ctxGuard",
      POST_ASYNC_PREF = "postAsync", PICK_FOUR_PREF = "pickFour", PRESENT_AT_PREF = "presentAt", BIN_FMT_PREF = "binFmtZero";
  /** oneGo 这一套的名字，和给 vinit 的参数：让 hwc3 平常也把图层交给手机合成 */
  static final String ONE_GO_TITLE = "图层直接在手机上合成", COMPOSE_ARG = "vm.hwc.compose=";
  /** 和 {@link #COMPOSE_ARG} 一起带，只在 GPU 直通时：合成服务把虚拟机显卡的栅栏交给渲染器，自己不等（v185）。附加内核参数写 0 单独关 */
  static final String FENCE_ARG = "vm.hwc.fence=";
  /** 和 {@link #COMPOSE_ARG} 一起带：普通视频（不是 HDR）的图层也由手机画，不再为它整屏退回虚拟机（v186）。附加内核参数写 0 单独关 */
  static final String VIDEO_ARG = "vm.hwc.video=";
  /** 直接送手机的合成器（默认开）、图层直接在手机上合成（默认开：hwc3 的 compose 补丁、合成和送显一次做完、不等显卡读完图层就回话，三样一起开一起关；开机时先关着，vinit 说补丁打上了才用 {@link #tune} 的 one_go 打开）、手机建不出图形上下文时重试并照实说（默认开）、快用完时请虚拟机后台的应用放掉（默认开，{@link CtxRelief}）、直接送时不等手机的显卡画完（默认开，只有客户机的 GPU 直接画的整屏才用得上）、直接送时先挑手机真的用完了的缓冲、不够再多建一块（默认开）、告诉虚拟机没有程序二进制格式（默认开，只有转发的应用用得上）。渲染器库装进来的时候读一次，之后整个进程都不变 */
  static volatile boolean direct = true, oneGo = true, ctxGuard = true, ctxSave = true, postAsync = true, pickFour = true, presentAt = true, binFmtZero = true;
  /** 兼容图形里视频的缓冲也用手机显卡画得进去的那种。装渲染器库时「视频硬件解码」开着才要，之后整个进程都不变 */
  static volatile boolean yuvAhb = true;
  /** 画面接上、断开、换尺寸（可能在界面线程，拿着锁：不能等） */
  static volatile Runnable onSurface;

  private static Thread thread;
  private static String error;
  private static boolean loaded;
  // 当前的显示窗口：渲染器库可能还没加载，先记下，加载后再交过去
  private static Surface surface;
  private static int surfaceWidth, surfaceHeight;
  /** 接着的是 {@link #borrowSurface} 借的，不是人看的画面 */
  private static boolean borrowed;
  /** 借过的尺寸（「宽x高」），摘要里的窗口记录要跳过它们 */
  private static final java.util.Set<String> borrowedSizes = new java.util.HashSet<>();

  private static volatile String applied;
  /** 渲染器按这个尺寸起的（整个进程只起一次）；0 = 还没起 */
  static volatile int startedWidth, startedHeight;

  /** 单测里没有手机的渲染器库：不是 null 就当渲染器总能起来，缓冲服务返回这个数 */
  private static Integer fake;

  /** 单测看：最后一次给的模式表、说的刷新率；null / 0 = 没给过 */
  static volatile String testModes;
  static volatile int testVsync;
  /** 单测看：最后一次给虚拟基带的 IMEI；null = 关着 */
  static volatile String testModem;
  /** 单测看：现在写哪份日志 */
  static volatile File testLog;
  /** 测试用：开机时会设给渲染器的环境变量 */
  static volatile String testEnv;
  /** 单测看：送进虚拟机的每一批事件；null = 不记 */
  static volatile java.util.List<int[]> testInput;
  /** 单测：slideOn 收到的，和 {@link #slides()} 要答的 */
  static final java.util.List<String> testSlideOn = new java.util.concurrent.CopyOnWriteArrayList<>();
  static volatile String testSlides = "", testSlideStats = "";
  /** 测试给的可以现场改的数；空的 = 老的渲染器库 */
  static final Map<String, Integer> testTune = new java.util.concurrent.ConcurrentHashMap<>();
  /** 单测：{@link #vmbufStats} 要答的；null = 问真的 */
  static volatile String testStats;
  /** 单测：最后一次给渲染器的解码器名单（null = 没给过），和 {@link #mediaState} 要答的 */
  static volatile String testMedia, testMediaState = "";

  static synchronized void setForTest(Integer listen, String features) {
    fake = listen;
    applied = features;
    testModes = null;
    testVsync = 0;
    testLog = null;
    testEnv = null;
    testInput = null;
    testSlideOn.clear();
    testTune.clear();
    testSlides = testSlideStats = "";
    testStats = null;
    testMedia = null;
    testMediaState = "";
  }

  private VmGfx() {}

  /** 渲染器启动时用的附加特性；还没启动过返回 null */
  static String appliedFeatures() {
    return applied;
  }

  /**
   * 确保渲染器在 socket 上等连接，返回 socket 路径；这个 APK 里没有渲染器或启动失败时返回 null，
   * 原因见 {@link #error()}。
   */
  static synchronized String ensureStarted(File dir, File log, int width, int height, String features) {
    File sock = new File(dir, "vmgfx.sock");
    if (thread != null && thread.isAlive()) return sock.getPath();
    if (fake != null) {
      if (applied == null) applied = features;
      testEnv = env().toString();
      return sock.getPath();
    }
    // 渲染器在第一次有虚拟机连上时读这个环境变量初始化，之后整个进程都不变
    try {
      android.system.Os.setenv("VMGFX_FEATURES", features, true);
      applied = features;
    } catch (Exception e) {
      applied = "";
    }
    if (!load()) return null;
    logFile(log.getPath());
    sock.delete();
    startedWidth = width;
    startedHeight = height;
    thread = new Thread(() -> {
      int r = run(sock.getPath(), width, height);
      if (r != 0) error = "图形渲染器启动失败（" + r + "）";
    }, "vmgfx");
    thread.setDaemon(true);
    thread.start();
    // 等 socket 建好（bind 很快）
    for (int i = 0; i < 100 && !sock.exists() && thread.isAlive(); i++) {
      try {
        Thread.sleep(20);
      } catch (InterruptedException ignored) {
      }
    }
    if (!sock.exists()) {
      if (error == null) error = "图形渲染器没建好 socket";
      return null;
    }
    error = null;
    return sock.getPath();
  }

  /**
   * 下一台连上的虚拟机有没有虚拟基带：给 IMEI 就开，null 就关。每次开机都要说一次，免得上一台的留着。
   * 返回这次真的开了没有（老的渲染器库没有，或者号码不对，就是没开）
   */
  static synchronized boolean setModem(String imei) {
    testModem = (caps() & CAP_MODEM) == 0 ? null : imei;
    if (fake != null || (caps() & CAP_MODEM) == 0) return testModem != null;
    return nativeSetModem(imei) == 0 && imei != null;
  }

  /** 库装着，可是没有视频硬件解码 */
  static boolean mediaTooOld() {
    return (loaded || fake != null) && !canMedia();
  }

  static boolean canMedia() {
    return (caps() & CAP_MEDIA) != 0;
  }

  /** 下一台连上的虚拟机能用哪些解码器（{@link HwVideo#list}，空串 = 不解）；live = 有解码器开着时在的那个文件。每次开机都要说一次，免得上一台的留着 */
  static boolean setMedia(String list, File live) {
    if (!canMedia()) return false;
    if (fake != null) {
      testMedia = list;
      return true;
    }
    try {
      nativeMediaLive(live.getPath());
      return nativeMediaSet(list) == 0;
    } catch (UnsatisfiedLinkError e) {
      return false;
    }
  }

  /** 视频解码的账（vmgfx.h 的 vmgfx_media_state），从虚拟机上次连上起；没有是空串 */
  static String mediaState() {
    if (fake != null) return testMediaState;
    if (!canMedia()) return "";
    try {
      String s = nativeMediaState();
      return s == null ? "" : s;
    } catch (UnsatisfiedLinkError e) {
      return "";
    }
  }

  /** 渲染器（和画面缓冲服务）的日志从现在起接着写这个文件。没有渲染器库时不做事 */
  static synchronized void logTo(File f) {
    testLog = f;
    if (fake == null && load()) logFile(f.getPath());
  }

  /** 装渲染器库以前要设的环境变量 */
  private static Map<String, String> env() {
    Map<String, String> m = new TreeMap<>();
    m.put("VMGFX_DIRECT", direct ? "1" : "0");
    m.put("VMGFX_ONE_GO", oneGo ? "1" : "0");
    m.put("VMGFX_CTX_GUARD", ctxGuard ? "1" : "0");
    m.put("VMGFX_CTX_SAVE", ctxSave ? "1" : "0");
    m.put("VMGFX_POST_ASYNC", postAsync ? "1" : "0");
    m.put("VMGFX_PICK_OLD", pickFour ? "0" : "1");
    m.put("VMGFX_PRESENT_AT", presentAt ? "1" : "0");
    m.put("VMGFX_BINFMT", binFmtZero ? "0" : "1");
    m.put("VMGFX_YUV_AHB", yuvAhb ? "1" : "0");
    return m;
  }

  private static boolean load() {
    if (loaded) return true;
    try {
      for (Map.Entry<String, String> v : env().entrySet()) android.system.Os.setenv(v.getKey(), v.getValue(), true);
    } catch (Exception ignored) {  // 设不上就是默认的
    }
    try {
      System.loadLibrary("vmgfx");
      loaded = true;
      if (surface != null) setSurfaceNative(surface, surfaceWidth, surfaceHeight);
      return true;
    } catch (Throwable t) {
      error = "没有图形渲染器（" + t.getMessage() + "）";
      return false;
    }
  }

  static final int VMBUF_NO_LIB = -1000, VMBUF_OLD_LIB = -1001;

  /**
   * 开始等虚拟机内核来要画面缓冲（内核参数 vmbuf= 就是这个路径）。每次开机重新来一遍：上一台留下的连接不能接着用。
   * 0 = 好了；负数是没起来。渲染器不用先起（GPU 直通测试那次没有画面，只用它分配缓冲）。
   */
  static synchronized int vmbufListen(String path) {
    if (fake != null) return fake;
    if (!load()) return VMBUF_NO_LIB;
    try {
      nativeVmbufStop();
      return nativeVmbufListen(path);
    } catch (UnsatisfiedLinkError e) {
      return VMBUF_OLD_LIB;
    }
  }

  static synchronized void vmbufStop() {
    if (!loaded) return;
    try {
      nativeVmbufStop();
    } catch (UnsatisfiedLinkError ignored) {
    }
  }

  /** 画面缓冲服务的统计；没有是空串 */
  static String vmbufStats() {
    if (testStats != null) return testStats;
    if (!loaded) return "";
    try {
      String s = nativeVmbufStats();
      return s == null ? "" : s.trim();
    } catch (UnsatisfiedLinkError e) {
      return "";
    }
  }

  private static final java.util.regex.Pattern PRESENT = java.util.regex.Pattern.compile("present_stuck=(\\d+) present_stuck_ms=(\\d+) present_fourth=([01]) present_direct=(\\d+)(?: present_at=(\\d+))?");

  /** 诊断摘要的「直接送显」一节：等缓冲等了多少。不管直通还是转发都有；没开、老的渲染器库是空串 */
  static String presentSection() {
    return direct ? presentSection(vmbufStats()) : "";
  }

  static String presentSection(String stats) {
    java.util.regex.Matcher m = PRESENT.matcher(stats);
    if (!m.find()) return "";
    if (m.group(4).equals("0")) return "==直接送显==\n开关开着，但 App 起来以后还没有一帧这样送成，画面都画在窗口上（原因看日志里「直接送手机的合成器」那行）\n";
    return "==直接送显==\n这样送成了 " + m.group(4) + " 帧" + (m.group(5) == null ? "" : "，写明哪次刷新上屏的 " + m.group(5) + " 帧") + "。挑中的缓冲手机还没用完 " + m.group(1) + " 次，一共等了 " + m.group(2) + " 毫秒，第四块缓冲" + (m.group(3).equals("1") ? "在" : "不在") + "（App 起来以后的总数；没走成、退回画窗口的不算）\n";
  }

  /** 画面缓冲更新的统计（从虚拟机上次连上渲染器起），一行；没有是空串 */
  static String camStats() {
    if (!loaded) return "";
    try {
      String s = nativeCamStats();
      return s == null ? "" : s.trim();
    } catch (UnsatisfiedLinkError e) {
      return "";
    }
  }

  /** 着色器的账（从虚拟机上次连上渲染器起），一两行，开头都是「着色器」；没有是空串 */
  static String shaderStats() {
    if (!loaded) return "";
    try {
      String s = nativeShaderStats();
      return s == null ? "" : s.trim();
    } catch (UnsatisfiedLinkError e) {
      return "";
    }
  }

  /** 设置显示窗口（null 表示断开；返回时渲染器已不再用旧窗口）。UI 线程调用。 */
  static synchronized void setSurface(Surface s, int width, int height) {
    surface = s;
    borrowed = false;
    surfaceWidth = width;
    surfaceHeight = height;
    if (loaded) setSurfaceNative(s, width, height);
    Runnable r = onSurface;
    if (r != null) r.run();
  }

  /** 画面窗口现在接着没有（详情页的 SurfaceView 在屏幕上）；测流畅度要它为真，不然渲染器没有地方送帧 */
  static synchronized boolean hasSurface() {
    return surface != null && !borrowed && loaded;
  }

  /** 现在能不能 {@link #borrowSurface} */
  static synchronized boolean canBorrow() {
    return loaded && fake == null && surface == null;
  }

  /** 首页的静态小图：没有别的窗口接着时接上 s，渲染器马上画一帧；已经有窗口、或渲染器没起来就不接，返回 false。用完 {@link #releaseSurface} */
  static synchronized boolean borrowSurface(Surface s, int width, int height) {
    if (!canBorrow()) return false;
    borrowedSizes.add(width + "x" + height);
    setSurface(s, width, height);
    borrowed = true;
    return true;
  }

  static synchronized java.util.Set<String> borrowedSizes() {
    return new java.util.HashSet<>(borrowedSizes);
  }

  /** 只在当前用的还是这个 surface 时断开（换页时新画面可能已经先接上了） */
  static synchronized void releaseSurface(Surface s) {
    if (surface == s) setSurface(null, 0, 0);
  }

  private static int caps() {
    if (fake != null) return CAP_MODES | CAP_DEVICES | CAP_CAMERA | CAP_MODEM | CAP_VSYNC | CAP_AGES | CAP_SLIDES | CAP_VIB | CAP_MEDIA;
    if (!loaded) return 0;
    try {
      return capsNative();
    } catch (UnsatisfiedLinkError e) {
      return 0;
    }
  }

  /**
   * 现场改渲染器的一个数（vmgfx.h 的 vmgfx_tune：pick_old、vsync_margin_us），不存，换了进程就没了。
   * 返回改以前的值；value = -1 只看。老的渲染器库、不认的键、不合适的数是 -1
   */
  static int tune(String key, int value) {
    if (fake != null) {
      Integer was = testTune.get(key);
      if (was != null && value >= 0) testTune.put(key, value);
      return was == null ? -1 : was;
    }
    if (key == null || (caps() & CAP_TUNE) == 0) return -1;
    try {
      return nativeTune(key, value);
    } catch (UnsatisfiedLinkError e) {
      return -1;
    }
  }

  /** 渲染器会在横的窗口里把画面转正（老的库不会：那时不能让虚拟机转，画面会是歪的） */
  static boolean canRotate() {
    return (caps() & CAP_ROTATE) != 0;
  }

  /** 渲染器能给虚拟机好几种刷新率 */
  static boolean canModes() {
    return (caps() & CAP_MODES) != 0;
  }

  /** 渲染器会把手机的 vsync 告诉虚拟机 */
  static boolean canVsync() {
    return (caps() & CAP_VSYNC) != 0;
  }

  /** 渲染器认得触摸的时刻（{@link VmScreen} 的 EV_AGE） */
  static boolean canAges() {
    return (caps() & CAP_AGES) != 0;
  }

  /** 渲染器会逐帧记滑动（{@link SlideWatch}） */
  static boolean canSlides() {
    return (caps() & CAP_SLIDES) != 0;
  }

  /** 渲染器会接虚拟机的振动服务（vmvib.c） */
  static boolean canVib() {
    return (caps() & CAP_VIB) != 0;
  }

  /** 每次按下以前说一次。on：1 记、0 不记、-1 不改；phoneMilliHz 手机屏幕现在的刷新率（毫赫），guestHz 虚拟机的，0 = 不知道 */
  static void slideOn(int on, int phoneMilliHz, int guestHz) {
    if (fake != null) testSlideOn.add(on + " " + phoneMilliHz + " " + guestHz);
    if (fake != null || !canSlides()) return;
    try {
      nativeSlideOn(on, phoneMilliHz, guestHz);
    } catch (UnsatisfiedLinkError ignored) {
    }
  }

  /** 滑完了、还没取过的，一次滑动一行（vmgfx.h 的 vmgfx_slides）。渲染器在这个线程上算账，别在界面线程叫 */
  static String slides() {
    if (fake != null) {
      String s = testSlides;
      testSlides = "";
      return s;
    }
    if (!canSlides()) return "";
    try {
      return nativeSlides();
    } catch (UnsatisfiedLinkError e) {
      return "";
    }
  }

  /**
   * 等到图形上下文快用完了，最多 ms 毫秒；0 = 马上返回，只看一眼，「有人在等」还留给等着的那条线程；负数 = 不听了。答的给 {@link CtxRelief.Table} 看。
   * 老的库没有，是空串。会一直等，别在界面线程叫，也别拿着锁叫
   */
  static String ctxWait(int ms) {
    if (fake != null || (caps() & CAP_CTX) == 0) return "";
    try {
      return nativeCtxWait(ms);
    } catch (UnsatisfiedLinkError e) {
      return "";
    }
  }

  /** 手机的节奏，意思见 {@link PhoneVsync.Got} */
  static void phoneVsync(long deadline, long period, long lead) {
    if (fake != null || !canVsync()) return;
    try {
      nativeVsync(deadline, period, lead);
    } catch (UnsatisfiedLinkError ignored) {
    }
  }

  /** 截图以前叫：直接送显时画面不经过 SurfaceView 自己的缓冲，截到的会是旧的，让渲染器往那里也画一次。返回时已经画好 */
  static void paintWindow() {
    if (fake != null || !loaded || !direct) return;
    try {
      nativePaintWindow();
    } catch (UnsatisfiedLinkError ignored) {
    }
  }

  /**
   * 给虚拟机的显示模式：都是 width×height，fps[0] 是开机用的。渲染器在下一次有虚拟机连上时换成这张表；
   * now = 正连着的也马上换（合成服务已经问过了的话它看不到）。false = 渲染器不收
   */
  static boolean setDisplayModes(int width, int height, int[] fps, boolean now) {
    if (!canModes()) return false;
    if (fake != null) {
      testModes = width + "x" + height + "@" + RefreshRate.join(fps) + (now ? "!" : "");
      return true;
    }
    try {
      return nativeSetDisplayModes(width, height, fps, now) >= 0;
    } catch (UnsatisfiedLinkError e) {
      return false;
    }
  }

  /** 虚拟机现在的刷新率：渲染器按它放行合成的栅栏，不说就一直是 60，虚拟机换到 120 也只有 60 帧 */
  static void setVsync(int hz) {
    if (fake != null) testVsync = hz;
    if (fake != null || !canModes()) return;
    try {
      nativeSetVsync(hz);
    } catch (UnsatisfiedLinkError ignored) {
    }
  }

  static boolean canRecord() {
    return (caps() & CAP_RECORD) != 0;
  }

  /** 每一帧再画一份到编码器的 surface；返回它真实的尺寸 {宽, 高}（编码器可能改小）。接不上抛异常，消息能直接给人看 */
  static synchronized int[] startRecord(Surface s, int width, int height) throws java.io.IOException {
    if (!canRecord()) throw new java.io.IOException("这个安装包里的图形渲染器太旧，不支持录屏");
    if (surface == null) throw new java.io.IOException("画面没开着");
    long r = setRecordSurfaceNative(s, width, height);
    if (r <= 0) throw new java.io.IOException(r == -1 ? "渲染器还没起来" : "这台手机的图形驱动不支持边显示边录");
    return new int[] {(int) (r >>> 32), (int) r};
  }

  /** 停止往编码器画；返回时渲染器已不再用它的 surface。没在录也可以调 */
  static synchronized void stopRecord() {
    if (canRecord()) setRecordSurfaceNative(null, 0, 0);
  }

  /** 往虚拟机触摸屏送 count 个 evdev 事件（每个 3 个 int：type, code, value）。没连上时返回 false。 */
  static boolean input(int[] events, int count) {
    java.util.List<int[]> seen = testInput;
    if (seen != null) return seen.add(java.util.Arrays.copyOf(events, count * 3));
    return loaded && count > 0 && inputNative(events, count) == 0;
  }

  static final long PROBE_OLD_LIB = -10;

  interface Probe {
    long go(int[] events, int count);
  }

  /** 单测里装作渲染器答的；null = 用真的 */
  static volatile Probe testProbe;

  /**
   * 送一次触摸，等虚拟机的下一帧合成好、交给手机，返回隔了多少纳秒。负数是没量成：-1 画面还在动，-2 没连上，-3 没有新画面，{@link #PROBE_OLD_LIB} 库太旧。
   * 最多等 timeoutMs，别在界面线程调。
   */
  static long inputProbe(int[] events, int count, int quietMs, int timeoutMs) {
    Probe t = testProbe;
    if (t != null) return t.go(events, count);
    if (!loaded) return -2;
    try {
      return inputProbeNative(events, count, quietMs, timeoutMs);
    } catch (UnsatisfiedLinkError e) {
      return PROBE_OLD_LIB;
    }
  }

  /** 渲染器统计（opengles 收发量、往返时间），取一次清零一次。 */
  static String stats() {
    SlideWatch.statsTaken();
    return loaded ? statsNative() : "（渲染器没加载）";
  }

  /** 滑完顺便取的（{@link SlideWatch}）：不记线程表，不然渲染器的日志全是它。没有是空串 */
  static String slideStats() {
    if (fake != null) return testSlideStats;
    if (!loaded) return "";
    int was = tune("thread_table", 0);
    try {
      return statsNative();
    } finally {
      if (was > 0) tune("thread_table", was);
    }
  }

  static String error() {
    return error;
  }
}
