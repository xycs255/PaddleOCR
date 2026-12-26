package com.xycs.vmbench;

import java.io.IOException;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 让虚拟机的屏幕刷新率跟着设置和手机走（docs/refresh-rate.md §2.3、§2.5）。该是多少由 {@link RefreshRate} 算，这里在一个后台线程里照做：
 * 开机总是 60，到桌面以后、画面在前台时才换；换完问合成服务现在真正的周期，对上了才算成。
 *
 * <p>换不成绝不动别的：不重启、不停机，说一次就不再试，直到改了设置或者下次开机。
 *
 * <p>虚拟机里存的是 min / peak_refresh_rate 两个设置，在 /data 里：没关好就停了的、从快照或备份来的，一开机就可能是上次的高刷新率。
 * 所以每次到桌面先对一遍；正常关机时先放回 60。
 */
final class GuestRefresh {
  /** 虚拟机（引擎实现，测试里换成假的） */
  interface Guest {
    /** 这次开机的标识；没在跑返回 null */
    Object session();

    /** 现在不能往里送命令的原因（正在测流畅度……）；null = 可以 */
    String busy();

    GuestShell.Res run(String script, long timeoutMs) throws IOException;
  }

  /** 手机这边 */
  interface Host {
    long now();

    /** 告诉渲染器虚拟机现在的刷新率（异步合成的栅栏按它放行）：升之前先说，降完了再说 */
    void vsync(int hz);

    void note(String msg);

    /** 只能重启生效时：下次开机该用的 */
    void next(String vm, int hz);

    void changed();
  }

  private static final long TIMEOUT_MS = 30_000;
  static final String CLEAR = "service call SurfaceFlinger 1035 i32 -1 >/dev/null 2>&1\n";
  /** 屏幕真正的刷新率：合成服务向 hwc3 问来的周期（--latency 的第一行，纳秒）。mksh 的整数只有 32 位，10^9 加半个周期还放得下 */
  static final String HZ = "hz() { v=$(dumpsys SurfaceFlinger --latency 2>/dev/null | head -n 1); case \"$v\" in ''|0*|*[!0-9]*|??????????*) echo 0;; *) echo $(((1000000000 + v / 2) / v));; esac; }\n";

  private final Guest guest;
  private final Host host;
  /** 等命令回来时隔多久再试（测试里调小） */
  long retryMs = 30_000, busyMs = 2000;

  private final ScheduledThreadPoolExecutor ex = new ScheduledThreadPoolExecutor(1, r -> {
    Thread t = new Thread(r, "vm-refresh");
    t.setDaemon(true);
    return t;
  });
  /** 排着的下一次检查；只留一个 */
  private Future<?> due;

  // 下面的都归 this 管
  private final RefreshRate rate = new RefreshRate();
  private String vm;
  private int[] table = {RefreshRate.BASE};
  private int how = RefreshRate.LIVE;
  /** vinit 说补丁打上了；null = 还没说 */
  private Boolean patched;
  private boolean booted;
  /** 虚拟机里存的设置还没对过（见类的说明） */
  private boolean dirty;
  /** 用过 1035：合成服务从此不理设置，下次换之前要先让它放手 */
  private boolean backdoor;
  private String problem;
  /** 说过的原因：同一个不说第二遍 */
  private String said;
  /** problem 是命令没回话，不是系统不肯换：回到画面时可以再试 */
  private boolean silent;
  /** 上次没回话，这之前不再试（手机那边的事件会不停地叫醒 step） */
  private long notBefore;
  private int lost, switches;
  /** 自检时临时换的；0 = 没有 */
  private int trial;

  GuestRefresh(Guest guest, Host host) {
    this.guest = guest;
    this.host = host;
    ex.setKeepAliveTime(20, TimeUnit.SECONDS);
    ex.allowCoreThreadTimeOut(true);
    ex.setRemoveOnCancelPolicy(true);
  }

  // ---- 引擎告诉的 ----

  /** 新的一次开机（虚拟机还没起来）。auto 是自动时最高到多少，table 是这次给渲染器的，hz 是开机时的刷新率 */
  synchronized void boot(String vm, int setting, int auto, int[] table, int how, int hz) {
    this.vm = vm;
    this.table = table;
    this.how = how;
    booted = backdoor = false;
    patched = null;
    problem = said = null;
    silent = false;
    notBefore = 0;
    lost = switches = trial = 0;
    dirty = true;
    rate.auto(auto);
    rate.setting(setting);
    rate.boot(table, hz);
  }

  /** vinit 说 hwc3 的补丁打上了没有；没打上这次就只有开机时的那一种（返回 true）。这次开机没要它打就不听 */
  synchronized boolean patched(boolean ok) {
    if (how != RefreshRate.LIVE) return false;
    patched = ok;
    if (!ok) how = RefreshRate.REBOOT;
    return !ok;
  }

  /** 到桌面了 */
  void booted() {
    int hz;
    synchronized (this) {
      booted = true;
      hz = rate.guest();
    }
    if (hz != RefreshRate.BASE) host.vsync(hz);
    kick();
  }

  void setting(int hz) {
    synchronized (this) {
      rate.setting(hz);
      forgive();
    }
    host.changed();
    kick();
  }

  private void forgive() {
    problem = said = null;
    silent = false;
    notBefore = 0;
    lost = 0;
  }

  /** 开机时看一眼手机的屏幕：画面页可能还没打开过 */
  synchronized void screen(float[] rates, float now) {
    rate.phone(rates, now, rate.visible(), host.now());
  }

  /** 手机的屏幕变了、画面到了前台或离开了 */
  void phone(float[] rates, float now, boolean front) {
    boolean ch;
    synchronized (this) {
      ch = rate.granted() != now || rate.visible() != front;
      if (front && !rate.visible() && silent) {
        String s = said;
        forgive();
        said = s;
      }
      rate.phone(rates, now, front, host.now());
    }
    if (ch) host.changed();
    kick();
  }

  // ---- 问的 ----

  /** 虚拟机现在的刷新率（开着的时候才有意义） */
  synchronized int hz() {
    return trial > 0 ? trial : rate.guest();
  }

  /** 画面在前台时向手机要多少；0 = 别管手机（只有一种刷新率） */
  synchronized int hint() {
    if (how == RefreshRate.LIVE) return table.length > 1 ? rate.want() : 0;
    return rate.guest() > RefreshRate.BASE ? RefreshRate.pick(rate.choices(), rate.guest()) : 0;
  }

  synchronized RefreshRate.View view(boolean running) {
    RefreshRate.View v = new RefreshRate.View();
    v.setting = rate.setting();
    v.auto = rate.auto();
    v.want = rate.want();
    v.granted = rate.granted();
    v.guest = running ? hz() : 0;
    v.booted = booted;
    v.visible = rate.visible();
    v.how = how;
    v.patched = patched;
    v.problem = problem;
    v.table = table;
    v.choices = rate.choices();
    v.switches = switches;
    return v;
  }

  /** 关机 / 重启的命令前面加的一段：放回 60，下次开机不用一上来就高刷新率 */
  synchronized String beforePowerOff() {
    if (vm == null || !booted || rate.guest() <= RefreshRate.BASE) return "";
    // 有时限：system_server 卡死时会一直等，后面的 reboot 就轮不到了
    return "timeout 3 settings put --user 0 system min_refresh_rate 60; timeout 3 settings put --user 0 system peak_refresh_rate 60; ";
  }

  // ---- 做的 ----

  private void kick() {
    later(0);
  }

  private synchronized void later(long ms) {
    if (due != null) due.cancel(false);
    due = ex.schedule(this::step, ms, TimeUnit.MILLISECONDS);
  }

  private void step() {
    Object ses = guest.session();
    int to;
    synchronized (this) {
      if (ses == null || !booted) return;
      long wait = rate.next(host.now());
      if (how == RefreshRate.REBOOT && rate.visible()) {
        if (wait > 0) later(wait);
        else host.next(vm, rate.target());
      }
      if (problem != null) return;
      if (how != RefreshRate.LIVE) {
        // 开机就定死的：屏幕已经是这个刷新率，但系统默认只按 60 画（90 的话只有 45），设置还是要写一次
        if (!dirty || rate.guest() <= RefreshRate.BASE) return;
        to = rate.guest();
      } else {
        if (table.length < 2) return;
        to = dirty && !rate.visible() ? RefreshRate.BASE : rate.target();
      }
      if (dirty) wait = 0;
      if (wait < 0) return;
      wait = Math.max(wait, notBefore - host.now());
      if (wait > 0) {
        later(wait);
        return;
      }
    }
    if (guest.busy() != null) {
      later(busyMs);
      return;
    }
    change(ses, to);
  }

  private void change(Object ses, int to) {
    int was;
    boolean again = false;
    synchronized (this) {
      was = rate.guest();
    }
    if (to > was) host.vsync(to);
    Got g = null;
    String why = null;
    try {
      g = run(to, false);
      if (g.hz != to) why = g.why(to);
    } catch (IOException e) {
      why = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
      synchronized (this) {
        again = ++lost < 2;  // 可能只是忙，回得慢：再试一次
      }
    }
    if (guest.session() != ses) return;  // 等的时候停了或者重启了
    int now;
    boolean say;
    synchronized (this) {
      if (again) {
        notBefore = host.now() + retryMs;
        later(retryMs);
        return;
      }
      now = g != null && g.hz > 0 ? g.hz : was;
      if (now != was) {
        rate.switched(now, host.now());
        switches++;
      }
      if (why == null) {
        lost = 0;
        dirty = false;
        say = now != was;
        said = null;
      } else {
        problem = why;
        silent = g == null;
        say = !why.equals(said);
        said = why;
      }
    }
    host.vsync(now);
    if (say) host.note(why == null ? "屏幕刷新率：虚拟机换到 " + to + " Hz" + ("1035".equals(g.how) ? "（设置不管用，直接让合成服务换的）" : "")
        : "屏幕刷新率：没换成 " + to + " Hz，还是 " + now + " Hz：" + why);
    host.changed();
    kick();  // 换的时候手机可能又变了
  }

  /** 脚本说的结果 */
  private static final class Got {
    int hz, later;
    String how = "", modes = "", render = "";

    String why(int to) {
      if (modes.isEmpty()) return "查不到虚拟机有哪些显示模式";
      return (" " + modes + " ").contains(" " + to + " ") ? "虚拟机有这个模式，但系统没换过去" : "虚拟机里没有 " + to + " Hz 的模式（只有 " + modes + "）";
    }
  }

  private Got run(int to, boolean stay) throws IOException {
    boolean clear;
    synchronized (this) {
      clear = backdoor;
    }
    GuestShell.Res r = guest.run((clear ? CLEAR : "") + script(to) + (stay ? "sleep 3\necho later=$(hz)\n" : "") + "exit 0", TIMEOUT_MS);
    Got g = new Got();
    for (String l : r.outText().split("\n")) {
      int eq = l.indexOf('=');
      if (eq < 0) continue;
      String v = l.substring(eq + 1).trim();
      switch (l.substring(0, eq)) {
        case "hz": g.hz = num(v); break;
        case "later": g.later = num(v); break;
        case "how": g.how = v; break;
        case "modes": g.modes = v; break;
        case "render": g.render = v; break;
        default:
      }
    }
    synchronized (this) {
      if (clear) backdoor = false;
      if (!"settings".equals(g.how)) backdoor = true;  // 试过 1035，哪怕没换成
    }
    // 合成服务给应用的帧率可能被压在屏幕刷新率以下（省电模式），那也不算换成了
    int fr = num(g.render.contains(".") ? g.render.substring(0, g.render.indexOf('.')) : g.render);
    if (g.hz == to && fr > 0 && Math.abs(fr - to) > 1) throw new IOException("屏幕换到了 " + to + " Hz，但系统只按 " + fr + " 帧画（虚拟机里开了省电模式？）");
    return g;
  }

  private static int num(String s) {
    try {
      return Integer.parseInt(s.trim());
    } catch (NumberFormatException e) {
      return 0;
    }
  }

  /**
   * 换到 w 并核对。安卓 14 的 DisplayModeDirector：min_refresh_rate 是下限、peak_refresh_rate 是上限，两个都设成 w，
   * 画面不动时也停在 w（系统默认的 60 优先级最低，和下限冲突就不算）。升的时候先放上限，降的时候先放下限，中间不会有一刻是空的范围。
   * 3 秒还没换过去就用调试口 1035 直接让合成服务换（参数是它自己的模式编号，不是 hwc 的）；再不行把两个设置放回实际的值。
   */
  static String script(int w) {
    return HZ + "w=" + w + "\n"
        + "put() { settings put --user 0 system $1_refresh_rate $2 >/dev/null 2>&1; }\n"
        + "ok() { n=0; while [ $n -lt 12 ]; do h=$(hz); [ \"$h\" = $w ] && return 0; n=$((n + 1)); sleep 0.25; done; return 1; }\n"
        + "h=$(hz)\nif [ \"$h\" -gt $w ]; then put min $w; put peak $w; else put peak $w; put min $w; fi\n"
        + "how=settings; m=\n"
        + "if ! ok; then\n"
        + "  how=no\n"
        + "  m=$(dumpsys SurfaceFlinger 2>/dev/null | tr '}' '\\n' | sed -n 's/.*{id=\\([0-9]*\\), hwcId=[0-9]*, resolution=[0-9x]*, refreshRate=\\([0-9]*\\)\\.[0-9]* Hz.*/\\1 \\2/p' | sort -u)\n"
        + "  id=$(echo \"$m\" | sed -n \"s/ $w\\$//p\" | head -n 1)\n"
        + "  if [ -n \"$id\" ]; then service call SurfaceFlinger 1035 i32 $id >/dev/null 2>&1; how=1035; ok || how=no; fi\n"
        + "  if [ $how = no ] && [ \"$h\" -ge 60 ]; then put min $h; put peak $h; fi\n"
        + "fi\n"
        + "echo hz=$h\necho how=$how\necho modes=$(echo \"$m\" | sed 's/.* //' | sort -un)\n"
        // 设置是异步生效的：屏幕已经对了，系统按多少帧画可能要再等一下
        + "n=0; while [ $n -lt 12 ]; do\n"
        + "  r=$(dumpsys display 2>/dev/null | sed -n 's/.*mActiveRenderFrameRate=\\([0-9.]*\\).*/\\1/p' | head -n 1)\n"
        + "  [ \"$h\" = $w ] && [ -n \"$r\" ] && [ ${r%%.*} -lt $((w - 1)) ] || break\n"
        + "  n=$((n + 1)); sleep 0.25\ndone\necho render=$r\n";
  }

  /** 自检：换到另一档、停 3 秒看它还在不在、再换回来。返回 {SelfCheck 的状态, 说明} */
  Object[] test() throws IOException {
    int[] t;
    int from;
    synchronized (this) {
      if (how == RefreshRate.OLD) return new Object[] {SelfCheck.SKIP, "这个安装包里的图形渲染器太旧，换不了"};
      if (how == RefreshRate.GUEST) return new Object[] {SelfCheck.SKIP, "这个系统只有 60 Hz（安卓 14 以上才能换）"};
      if (how == RefreshRate.FIXED) return new Object[] {SelfCheck.SKIP, "附加内核参数里写死了 " + hz() + " Hz"};
      if (table.length < 2) return new Object[] {SelfCheck.SKIP, "手机只有 60 Hz，不用换"};
      if (how == RefreshRate.REBOOT) return new Object[] {SelfCheck.WARN, "这个系统不能边开边换（合成服务没打上补丁），要重启虚拟机才能换；现在 " + hz() + " Hz"};
      if (problem != null) return new Object[] {SelfCheck.FAIL, "没换成：" + problem};
      t = table;
    }
    try {
      return ex.submit((Callable<Object[]>) () -> {
        int a, b;
        synchronized (this) {
          a = rate.guest();
        }
        b = a == RefreshRate.BASE ? t[t.length - 1] : RefreshRate.BASE;
        Got x = trial(b, true), y;
        try {
          y = trial(a, false);
        } finally {
          int now;
          synchronized (this) {  // 没换回来（或者中途断了）：照实记，回到画面时会再按设置换
            now = trial > 0 ? trial : a;
            trial = 0;
            if (now != a) rate.switched(now, host.now());
          }
          host.vsync(now);
          if (now != a) kick();
        }
        if (x.hz != b) return new Object[] {SelfCheck.FAIL, "换不到 " + b + " Hz：" + x.why(b)};
        if (y.hz != a) return new Object[] {SelfCheck.FAIL, "换到了 " + b + " Hz，但换不回 " + a + " Hz：" + y.why(a)};
        if (x.later != b) return new Object[] {SelfCheck.WARN, "换到了 " + b + " Hz，画面不动 3 秒后自己变成了 " + x.later + " Hz"};
        return new Object[] {SelfCheck.OK, a + " Hz 换到 " + b + " Hz，停住 3 秒没变，又换回来了"
            + ("1035".equals(x.how) || "1035".equals(y.how) ? "（用的是合成服务的调试口）" : "")};
      }).get(3 * TIMEOUT_MS, TimeUnit.MILLISECONDS);
    } catch (ExecutionException e) {
      if (e.getCause() instanceof IOException) throw (IOException) e.getCause();
      throw new IOException(e.getCause());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("被打断了");
    } catch (java.util.concurrent.TimeoutException e) {
      throw new IOException("等太久没回话");
    }
  }

  private Got trial(int to, boolean stay) throws IOException {
    host.vsync(Math.max(to, hz()));
    Got g = run(to, stay);
    synchronized (this) {
      if (g.hz > 0) trial = g.hz;
    }
    return g;
  }
}
