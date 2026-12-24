package com.xycs.vmbench;

import java.io.IOException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 让虚拟机里的系统转成横屏 / 转回竖屏。
 *
 * <p>虚拟机没有传感器，自己不会转，只能用 {@code cmd window} 把方向钉住。只锁 user-rotation 不够：桌面这类要求竖屏的应用
 * 会把屏幕又转回去，手机这边的画面就歪了，所以同时开 fixed-to-user-rotation（不管应用要什么方向）。
 * 代价是只支持竖屏的应用在横屏里会居中、两边留黑。
 *
 * <p>这两个设置存在虚拟机的 /data 里：横着的时候异常退出，下次开机会一直是歪的。所以动手之前先在手机这边记一笔，
 * 转回来才擦掉；开机完成时看到还记着就再转回一次。
 *
 * <p>请求在一个后台线程里按顺序做：刚点横屏就退出画面页时，「转回」一定排在「转横」后面。
 */
public final class GuestRotation {
  /** 虚拟机（引擎实现，测试里换成假的） */
  interface Guest {
    /** 这次开机的标识；没在跑返回 null */
    Object session();

    GuestShell.Res run(String script, long timeoutMs) throws IOException;

    /** 安卓的 API 级别；0 = 不知道，按新的来 */
    default int api() {
      return 0;
    }
  }

  /** 「这台横着」的记号，存盘；值是转之前的方式（free / lock），没有返回 null，写 null 是擦掉 */
  interface Marks {
    String get(String vm);

    void put(String vm, String was);
  }

  /** 后台线程里回调；why = null 是成功，否则是能直接给人看的原因 */
  public interface Done {
    void on(String why);
  }

  static final String TO_LAND = "cmd window user-rotation\n"
      + "cmd window fixed-to-user-rotation enabled && cmd window user-rotation lock 1 && exit 0\n"
      + "cmd window fixed-to-user-rotation default\nexit 1";
  private static final String TO_PORT = "cmd window user-rotation lock 0; r=$?; cmd window fixed-to-user-rotation default || r=1";
  /** 安卓 10、11 的命令名不一样，也不能问现在是哪种方式（改看设置） */
  private static final String OLD_FIX = "cmd window set-fix-to-user-rotation ", OLD_USER = "cmd window set-user-rotation ";
  static final String OLD_TO_LAND = "[ \"$(settings get --user 0 system accelerometer_rotation)\" = 1 ] && echo free || echo lock\n"
      + OLD_FIX + "enabled && " + OLD_USER + "lock 1 && exit 0\n" + OLD_FIX + "disabled\nexit 1";
  private static final long TIMEOUT_MS = 20_000;

  private final Guest guest;
  private final Marks marks;
  private final Runnable changed;
  private final ThreadPoolExecutor ex = new ThreadPoolExecutor(1, 1, 20, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), r -> {
    Thread t = new Thread(r, "vm-rotate");
    t.setDaemon(true);
    return t;
  });
  private final AtomicInteger pending = new AtomicInteger();
  /** 哪一次开机里转成了横的。跟着那次开机走：虚拟机停了、自己重启了就自动不算 */
  private volatile Object land;
  /** 转回失败时隔多久再试（测试里调小） */
  long retryMs = 3000;

  GuestRotation(Guest guest, Marks marks, Runnable changed) {
    this.guest = guest;
    this.marks = marks;
    this.changed = changed;
    ex.allowCoreThreadTimeOut(true);
  }

  private boolean old() {
    int a = guest.api();
    return a > 0 && a <= 30;
  }

  /** 虚拟机现在是横的 */
  public boolean landscape() {
    Object s = land;
    return s != null && s == guest.session();
  }

  /** 有转屏的请求还没做完 */
  public boolean busy() {
    return pending.get() > 0;
  }

  public void set(String vm, boolean on, Done done) {
    pending.incrementAndGet();
    changed.run();
    ex.execute(() -> {
      String why;
      try {
        why = on ? toLandscape(vm) : toPortrait(vm);
      } catch (RuntimeException e) {
        why = String.valueOf(e.getMessage());
      }
      pending.decrementAndGet();
      changed.run();
      if (done != null) done.on(why);
    });
  }

  /** 开机完成：上次横着就没了（异常退出、横着时重启），先把虚拟机转回竖屏 */
  void onBooted(String vm) {
    if (marks.get(vm) != null) set(vm, false, null);
  }

  /**
   * 关机 / 重启的命令前面加的一段：横着就先转回，下次开机不用歪着等。记号留着（设置可能没来得及写进磁盘，开机后再转一次兜底）。
   */
  String beforePowerOff() {
    if (!landscape()) return "";
    land = null;
    changed.run();
    // 有时限：system_server 卡死时 cmd 会一直等，后面的 reboot 就轮不到了
    if (old()) return "timeout 3 " + OLD_USER + "lock 0; timeout 3 " + OLD_FIX + "disabled; ";
    return "timeout 3 cmd window user-rotation lock 0; timeout 3 cmd window fixed-to-user-rotation default; ";
  }

  private String toLandscape(String vm) {
    Object ses = guest.session();
    if (ses == null) return "虚拟机没在运行";
    if (landscape()) return null;
    boolean fresh = marks.get(vm) == null;
    if (fresh) marks.put(vm, "lock");  // 先记再动手：命令发出去之后随时可能断
    GuestShell.Res r;
    try {
      r = guest.run(old() ? OLD_TO_LAND : TO_LAND, TIMEOUT_MS);
    } catch (IOException e) {
      set(vm, false, null);  // 不知道做到哪一步了（可能只是回得慢）：排一次转回，保证虚拟机和手机这边一致
      return e.getMessage();
    }
    if (r.rc != 0) {
      if (fresh) marks.put(vm, null);  // 脚本自己已经退回去了
      return "这个系统不认转屏命令" + brief(r);
    }
    if (fresh && r.outText().startsWith("free")) marks.put(vm, "free");
    land = ses;
    return null;
  }

  private String toPortrait(String vm) {
    String was = marks.get(vm);
    if (was == null && !landscape()) return null;  // 本来就是竖的，不去打扰虚拟机
    boolean free = "free".equals(was);
    String script = (old() ? OLD_USER + "lock 0; r=$?; " + OLD_FIX + "disabled || r=1" + (free ? "; " + OLD_USER + "free" : "")
        : TO_PORT + (free ? "; cmd window user-rotation free" : "")) + "; exit $r";
    String why = null;
    for (int i = 0; i < 2; i++) {
      Object ses = guest.session();
      if (ses == null) return "虚拟机没在运行";  // 记号留着，下次开机完成再转
      try {
        if (i > 0) Thread.sleep(retryMs);
        GuestShell.Res r = guest.run(script, TIMEOUT_MS);
        if (r.rc == 0) {
          land = null;
          marks.put(vm, null);
          return null;
        }
        why = "这个系统不认转屏命令" + brief(r);
      } catch (IOException e) {
        why = e.getMessage();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return "被打断了";
      }
    }
    return why;
  }

  private static String brief(GuestShell.Res r) {
    String e = r.errText();
    if (e.isEmpty()) e = r.outText();
    int nl = e.indexOf('\n');
    if (nl > 0) e = e.substring(0, nl);
    return e.isEmpty() ? "" : "（" + (e.length() > 60 ? e.substring(0, 60) + "…" : e) + "）";
  }
}
