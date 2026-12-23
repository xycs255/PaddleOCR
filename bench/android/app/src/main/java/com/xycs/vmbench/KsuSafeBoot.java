package com.xycs.vmbench;

/**
 * KernelSU 安全模式（一次性）：开机时替用户按三下音量下。
 *
 * <p>kernelsu.ko 从加载起数音量下，到 post-fs-data 为止，满三下 ksud 就给每个模块写 disable 文件（所以以后开机也停着，要到管理器里
 * 重新打开；KernelSU 本身和 root 不受影响）。按键走画面通道，客户机第一次用到它才连上来：连上之前送的会丢，post-fs-data 之后的不算，
 * 所以时机是控制台出现「goldfish_pipe: connected to」的那一刻，人手很难按准。
 *
 * <p>不用 ro.sys.safemode 之类的属性：安卓自己也看它，会把第三方 App（包括管理器）全停掉。
 */
final class KsuSafeBoot {
  /** 要一次安全模式的设置项：开机时取走并立刻写回关 */
  static final String PREF = "ksuSafeOnce";
  static final int OFF = 0, ARMED = 1, SENT = 2, ACTIVE = 3, MISSED = 4;

  interface Io {
    /** 送 evdev 事件（VmGfx.input）；还没连上返回 false */
    boolean input(int[] ev, int count);

    /** 记进日志并弹提示 */
    void say(String msg);
  }

  private static final String CONNECTED = "goldfish_pipe: connected to";
  private static final String DETECTED = "KEY_VOLUMEDOWN pressed max times, safe mode detected";

  private final Io io;
  private volatile int state;
  private volatile int boot;
  private volatile boolean done;
  /** 内核那边已经连上、渲染器线程可能还没登记好这条连接：没送出去就隔一会儿再送。测试里调小 */
  long retryMs = 10;
  int retries = 300;

  KsuSafeBoot(Io io) {
    this.io = io;
  }

  int state() {
    return state;
  }

  /** 每次开机前调：on = 这次要进安全模式。上一次没送完的作废 */
  void arm(boolean on) {
    boot++;
    done = false;
    state = on ? ARMED : OFF;
  }

  /** 控制台的每一行 */
  void line(String l) {
    if (done) return;  // 开完机以后只可能是有人在控制台里翻日志
    if (state == ARMED && l.contains(CONNECTED)) {
      state = SENT;
      int b = boot;
      Thread t = new Thread(() -> press(b), "ksu-safe");
      t.setDaemon(true);
      t.start();
    } else if (state != ACTIVE && l.contains(DETECTED)) {
      // 用户自己按出来的也算
      state = ACTIVE;
      io.say("进了 KernelSU 安全模式：所有模块都停用了，以后开机也停着，要用哪个到管理器里重新打开");
    }
  }

  /** 安卓启动完成：还没看到内核说进了安全模式，就是没进成 */
  void booted() {
    done = true;
    if (state != ARMED && state != SENT) return;
    state = MISSED;
    io.say("这次没进成 KernelSU 安全模式，模块照常加载了（日志里没有「safe mode detected」）");
  }

  private void press(int b) {
    int[] ev = threePresses();
    for (int i = 0; i < retries && boot == b && state == SENT; i++) {
      if (io.input(ev, ev.length / 3)) return;
      try {
        Thread.sleep(retryMs);
      } catch (InterruptedException e) {
        return;
      }
    }
  }

  /** 三下音量下放在一条消息里：要么都到，要么都没到 */
  static int[] threePresses() {
    int[] one = {VmScreen.EV_KEY, VmScreen.KEY_VOLUMEDOWN, 1, VmScreen.EV_SYN, VmScreen.SYN_REPORT, 0,
        VmScreen.EV_KEY, VmScreen.KEY_VOLUMEDOWN, 0, VmScreen.EV_SYN, VmScreen.SYN_REPORT, 0};
    int[] all = new int[one.length * 3];
    for (int i = 0; i < 3; i++) System.arraycopy(one, 0, all, i * one.length, one.length);
    return all;
  }
}
