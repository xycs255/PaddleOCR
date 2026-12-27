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
 *
 * <p>一加、OPPO、realme 的系统里另有两样东西会自己换刷新率，都不看上面两个设置（docs/refresh-rate.md §2.6）。{@link #maker} 说是厂商系统时，
 * 换的时候先把厂商自己的两个设置定死，换完以后还要隔一阵看一眼：被它改掉了就改回来，改不回来就跟着它走。别的系统不看也不碰。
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

  /** 开发者选项，只管厂商系统，下次开机生效 */
  static final String PIN_PREF = "romFpsPin", PIN_TITLE = "厂商系统锁定刷新率";

  /**
   * 默认开，只管厂商系统，下次开机生效。开着：实际刷新率换几种办法读；画面不在前台时只读不写；换成没有只看屏幕那一档；没换成先记一行再试；
   * 没锁定时系统自己换了，不去改它，渲染器跟着它。
   * 关掉就是 v166 的做法
   */
  static final String ADOPT_PREF = "fpsAdopt", ADOPT_TITLE = "厂商系统：跟上实际的刷新率";

  /**
   * 默认开，只管厂商系统，要 {@link #ADOPT_PREF} 开着、{@link #PIN_PREF} 关着才起作用（锁定比它管得多），下次开机生效。
   * ColorOS 按前台是哪个应用换刷新率：它的「屏幕刷新率」是自动时，桌面和设置 120，很多别的应用 90（docs/refresh-rate.md §2.7）。
   * 手机屏不跟着变，90 帧放在 120 的屏上就一步长一步短。开着：换档时把厂商那个设置从自动改成同一档，别的都不动；手机短时间降到 90 又回来的也不跟。
   * 虚拟机里自己选过刷新率、开着省电的不碰，改了以后系统还要换也不抢。关掉就放回去
   */
  static final String HOLD_PREF = "romFpsHold", HOLD_TITLE = "厂商系统：不按应用降刷新率";

  private static final long TIMEOUT_MS = 30_000;
  static final String CLEAR = "service call SurfaceFlinger 1035 i32 -1 >/dev/null 2>&1\n";
  /** 屏幕真正的刷新率：合成服务向 hwc3 问来的周期（--latency 的第一行，纳秒）。mksh 的整数只有 32 位，10^9 加半个周期还放得下 */
  static final String HZ = "hz() { v=$(dumpsys SurfaceFlinger --latency 2>/dev/null | head -n 1); case \"$v\" in ''|0*|*[!0-9]*|??????????*) echo 0;; *) echo $(((1000000000 + v / 2) / v));; esac; }\n";

  /**
   * 一加安卓 16：--latency 说的是「按多少帧画」，屏幕在 120、它只按 60 画时也说 60，看不出屏幕换了没有。
   * 屏幕的模式（vsyncRate）要到 --displays 里找。sf 输出「屏幕 画」，hz 只认屏幕：节拍、渲染器和手机都跟屏幕走。没有这一行就照旧看 --latency。
   */
  static final String MAKER_HZ = HZ.replace("hz()", "hz0()")
      + "sf() { dumpsys SurfaceFlinger --displays 2>/dev/null | sed -n 's/.*activeMode[^{]*{fps=\\([0-9]*\\)[^{]*{id=[0-9]*, .*vsyncRate=\\([0-9]*\\).*/\\2 \\1/p' | head -n 1; }\n"
      + "hz() { set -- $(sf); if [ -z \"$2\" ]; then hz0; else echo $1; fi; }\n";
  /**
   * {@link #ADOPT_PREF}：上面那一行在有的厂商系统上什么也读不出（v166，PLR110），所以多两条路，开头先看用哪条，免得每问一次都白试：
   * 显示服务（dumpsys display）的 mActiveSfDisplayMode 和 mActiveRenderFrameRate；再不行只有 --latency，它说的可能只是「按多少帧画」，
   * 所以后面多写一个 latency。都没有就什么也不输出。
   */
  static final String ADOPT_HZ = MAKER_HZ.replace("sf() {", "sfa() {").replace("hz() { set -- $(sf)", "sfb() { a= b=\n"
          + "  for x in $(dumpsys display 2>/dev/null | sed -n 's/.*mActiveSfDisplayMode=.*vsyncRate=\\([0-9]*\\).*/a\\1/p;s/.*mActiveSfDisplayMode=.*efreshRate=\\([0-9]*\\).*/a\\1/p;s/.*mActiveRenderFrameRate=\\([0-9]*\\).*/b\\1/p'); do\n"
          + "    case $x in a[1-9]*) [ -n \"$a\" ] || a=${x#a};; b[1-9]*) [ -n \"$b\" ] || b=${x#b};; esac\n  done\n"
          + "  [ -z \"$a\" ] || [ -z \"$b\" ] || echo $a $b; }\n"
          + "sfc() { v=$(hz0); [ $v = 0 ] || echo $v $v latency; }\n"
          + "src=a; [ -n \"$(sfa)\" ] || { src=b; [ -n \"$(sfb)\" ] || src=c; }\n"
          + "sf() { sf$src; }\n"
          + "hz() { set -- $(sf)");
  /** 厂商的设置：屏幕刷新率（0 自动、1 90、2 60、3 120、4 144、7 165）；省帧的几样关掉哪些（1 = 触摸和空闲、2 = ADFR、4 = PW，可以加起来） */
  private static final String RATE = "oplus_customize_screen_refresh_rate", SAVE = "settings_shutdown_adfr_oti";
  /** 我们动它之前这两个设置是什么（「0,null」），记在虚拟机里 */
  private static final String WAS = "vmbench_fps_was";
  /** {@link #HOLD_PREF}：「原来的,我们写的」；user = 我们写了以后又在虚拟机里改过，不再碰 */
  private static final String HELD = "vmbench_fps_hold";
  /** 换完以后过多久看一眼系统有没有自己又换掉。越看越稀：每看一次要在虚拟机里起几个进程 */
  static final long[] LOOK_MS = {5000, 30_000, 120_000, 300_000};
  /** 连着改回几次还是被换掉，就不抢了 */
  static final int FIX_MAX = 3;

  private final Guest guest;
  private final Host host;
  /** 等命令回来时隔多久再试（测试里调小） */
  long retryMs = 30_000, busyMs = 2000;
  /** {@link #ADOPT_PREF}：第一次没换成以后隔多久再试；一共试几次 */
  long firstRetryMs = 2000;
  static final int TRIES = 3;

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
  /** 是厂商系统；要不要锁定 */
  private boolean maker, pin, adopt, hold;
  /** 安卓 13：开机时定，自动是 60 */
  private boolean plain;
  /** {@link RefreshRate.View#needFast} */
  private boolean needFast;
  /** {@link #HOLD_PREF} 最近一次怎么样：ours 定住了、theirs 虚拟机里自己选过、low 开着省电；空的 = 没做 */
  private String held = "";
  /** 画面在前台时看见虚拟机和手机不是同一档几次，最近一次的情况 */
  private int apart;
  private String apartSaid;
  /** 画面不在前台时已经看过实际的了；读不出来时的原文记过了 */
  private boolean peeked, rawSaid;
  /** 这次开机写过刷新率的设置，哪怕没换成 */
  private boolean wrote;
  /** 上次看的时候系统实际的：屏幕、按多少帧画；0 = 没看过或者看不出来 */
  private int seen, paint;
  /** 看见它自己换掉几次；连着改回了几次；看到第几档了 */
  private int drifts, fixes, looks;
  private long nextLook;
  /** 改不回来，跟着系统走 */
  private boolean follow;
  /** 那时候的目标 */
  private int followFrom;
  private String driftSaid;

  GuestRefresh(Guest guest, Host host) {
    this.guest = guest;
    this.host = host;
    ex.setKeepAliveTime(20, TimeUnit.SECONDS);
    ex.allowCoreThreadTimeOut(true);
    ex.setRemoveOnCancelPolicy(true);
  }

  // ---- 引擎告诉的 ----

  /** 新的一次开机（虚拟机还没起来）。table 是这次给渲染器的，hz 是开机时的刷新率 */
  synchronized void boot(String vm, int setting, int[] table, int how, int hz) {
    plain = needFast = maker = pin = adopt = hold = peeked = rawSaid = wrote = follow = false;
    seen = paint = drifts = fixes = looks = apart = 0;
    driftSaid = apartSaid = null;
    held = "";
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
    rate.setting(setting);
    rate.boot(table, hz);
  }

  /** 自动就是 60（{@link RefreshRate#plain}）。在 {@link #boot} 之后说 */
  synchronized void plain() {
    plain = true;
    rate.plain(true);
  }

  /** 是安卓 13，这次用安全模式开的。在 {@link #boot} 之后说 */
  synchronized void needFast() {
    needFast = true;
  }

  /** 自动封不封顶（{@link RefreshRate#cap}）。在 {@link #boot} 之后说 */
  synchronized void cap(boolean on) {
    rate.cap(on);
  }

  /** 这次开的是一加、OPPO、realme 的系统；pin = {@link #PIN_PREF}，adopt = {@link #ADOPT_PREF}。在 {@link #boot} 之后说，不说就不是。别家的厂商系统不说：定的、放的都是 OPLUS 自己的设置 */
  synchronized void maker(boolean pin, boolean adopt) {
    maker(pin, adopt, false);
  }

  /** hold = {@link #HOLD_PREF} */
  synchronized void maker(boolean pin, boolean adopt, boolean hold) {
    maker = true;
    this.pin = pin;
    this.adopt = adopt;
    this.hold = hold && adopt && !pin;
    rate.patient(this.hold);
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
    lost = fixes = 0;
    follow = false;
  }

  /** 从头开始隔一阵看一眼 */
  private void lookSoon() {
    looks = 0;
    nextLook = host.now() + LOOK_MS[0];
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
      if (front && !rate.visible() && (silent || follow)) {
        String s = said;
        forgive();
        said = s;
      }
      if (front && !rate.visible()) lookSoon();
      rate.phone(rates, now, front, host.now());
      // 跟着系统走的时候手机又降了（省电、发热）：再试一次，不然手机显示不出来的帧白画，还不匀
      if (front && follow && rate.target() != followFrom && rate.target() < rate.guest()) forgive();
    }
    if (ch) host.changed();
    kick();
  }

  // ---- 问的 ----

  /** 虚拟机现在的刷新率（开着的时候才有意义） */
  synchronized int hz() {
    return trial > 0 ? trial : rate.guest();
  }

  /** 画面在前台时向手机要多少；0 = 别管手机（只有一种刷新率）。没锁定时跟着系统走的只有渲染器：手机还是按用户选的，系统一换回来就对上 */
  synchronized int hint() {
    if (how == RefreshRate.LIVE) return table.length < 2 ? 0 : follow && locks() ? RefreshRate.pick(rate.choices(), rate.guest()) : rate.want();
    return rate.guest() > RefreshRate.BASE ? RefreshRate.pick(rate.choices(), rate.guest()) : 0;
  }

  synchronized RefreshRate.View view(boolean running) {
    RefreshRate.View v = new RefreshRate.View();
    v.setting = rate.setting();
    v.want = rate.want();
    v.granted = rate.granted();
    v.guest = running ? hz() : 0;
    v.booted = booted;
    v.visible = rate.visible();
    v.how = how;
    v.plain = plain;
    v.needFast = needFast;
    v.patched = patched;
    v.problem = problem;
    v.table = table;
    v.choices = rate.choices();
    v.switches = switches;
    v.maker = maker;
    v.pin = pin;
    v.seen = running ? seen : 0;
    v.paint = running ? paint : 0;
    v.drifts = drifts;
    v.hold = hold;
    v.held = held;
    v.apart = apart;
    v.apartSaid = apartSaid;
    v.dips = rate.dips();
    return v;
  }

  /** 关机 / 重启的命令前面加的一段：放回 60，下次开机不用一上来就高刷新率 */
  synchronized String beforePowerOff() {
    if (vm == null || !booted || rate.guest() <= RefreshRate.BASE) return "";
    if (adopt && !wrote && how == RefreshRate.LIVE) return "";  // 是系统自己的，我们还没写过
    // 有时限：system_server 卡死时会一直等，后面的 reboot 就轮不到了
    return (locks() ? "timeout 3 settings put --user 0 secure " + RATE + " 2; " : "")
        + "timeout 3 settings put --user 0 system min_refresh_rate 60; timeout 3 settings put --user 0 system peak_refresh_rate 60; ";
  }

  // ---- 做的 ----

  private void kick() {
    later(0);
  }

  private synchronized void later(long ms) {
    if (due != null) due.cancel(false);
    due = ex.schedule(this::step, ms, TimeUnit.MILLISECONDS);
  }

  /** 归我们锁：厂商系统、开关开着、又能边开边换 */
  private boolean locks() {
    return maker && pin && how == RefreshRate.LIVE;
  }

  /** 拿系统没办法时渲染器跟着它走 */
  private boolean follows() {
    return locks() || adopt && how == RefreshRate.LIVE;
  }

  private void step() {
    Object ses = guest.session();
    if (!stepRate(ses)) stepLook(ses);
  }

  /** 该换就换。返回 true = 换过了，或者排好了什么时候再来 */
  private boolean stepRate(Object ses) {
    int to;
    boolean peek = false;
    synchronized (this) {
      if (ses == null || !booted) return true;
      long wait = rate.next(host.now());
      if (how == RefreshRate.REBOOT && rate.visible()) {
        if (wait > 0) later(wait);
        else host.next(vm, rate.target());
      }
      if (problem != null) return false;
      if (how != RefreshRate.LIVE) {
        // 开机就定死的：屏幕已经是这个刷新率，但系统默认只按 60 画（90 的话只有 45），设置还是要写一次
        if (!dirty || rate.guest() <= RefreshRate.BASE) return false;
        to = rate.guest();
      } else {
        if (table.length < 2) return true;
        peek = adopt && dirty && !rate.visible();
        if (peek && peeked) return true;
        to = dirty && !rate.visible() ? RefreshRate.BASE : rate.target();
      }
      // 刚回到前台时手机可能还没升上来：系统已经比它高，就按平常的规矩等手机稳住，不先压下去
      if (dirty && !peek && adopt && peeked && to < rate.guest()) wait = Math.max(wait, 0);
      else if (dirty) wait = 0;
      if (wait < 0) return false;
      wait = Math.max(wait, notBefore - host.now());
      if (wait > 0) {
        later(wait);
        return true;
      }
    }
    if (guest.busy() != null) {
      later(busyMs);
      return true;
    }
    if (peek) peek(ses);
    else change(ses, to);
    return true;
  }

  /** 厂商系统、画面不在前台：不写，只看它实际是多少，渲染器跟着它。还算没对过，回到前台再按目标写 */
  private void peek(Object ses) {
    String[] l;
    try {
      l = guest.run(LOOK_ADOPT, TIMEOUT_MS).outText().split("\n");
    } catch (IOException e) {
      l = new String[0];  // 没回话：回到前台时反正要写
    }
    if (guest.session() != ses) return;
    int[] is = l.length == 0 ? new int[2] : pair(l[0]);
    String say = null;
    synchronized (this) {
      peeked = true;
      if (is[0] > 0) {
        seen = is[0];
        paint = is[1];
        if (is[0] != rate.guest()) {
          say = "屏幕刷新率：画面不在前台，不改系统的，跟着它实际的 " + is[0] + " Hz";
          rate.switched(is[0], host.now());
        }
      }
    }
    if (is[0] > 0) host.vsync(is[0]);
    else raw(l);
    if (say != null) host.note(say);
    host.changed();
    kick();  // 看的时候画面可能回来了
  }

  /** 哪条路都读不出屏幕实际多少：把系统的原文记一行，每次开机一次 */
  private void raw(String[] l) {
    synchronized (this) {
      if (l.length == 0 || rawSaid) return;
      rawSaid = true;
    }
    String s = "";
    for (String x : l) if (x.startsWith("raw=")) s = x.substring(4).trim();
    host.note("屏幕刷新率：读不出系统实际的，原文：" + (s.isEmpty() ? "空的" : s.substring(0, Math.min(160, s.length()))));
  }

  /** 「屏幕 画」；不是这样的都是 0 */
  private static int[] pair(String line) {
    String[] w = line.trim().split(" ");
    return w.length < 2 || num(w[0]) == 0 || num(w[1]) == 0 ? new int[2] : new int[] {num(w[0]), num(w[1])};
  }

  // ---- 厂商系统：看它有没有自己换掉 ----

  private void stepLook(Object ses) {
    synchronized (this) {
      if (!maker || how == RefreshRate.REBOOT || !rate.visible()) return;
      long wait = nextLook - host.now();
      if (wait > 0) {
        later(wait);
        return;
      }
    }
    if (guest.busy() != null) {
      later(busyMs);
      return;
    }
    GuestShell.Res r;
    try {
      r = guest.run(adopt ? LOOK_ADOPT : LOOK, TIMEOUT_MS);
    } catch (IOException e) {
      r = null;  // 没回话：下次再看
    }
    if (guest.session() != ses) return;
    looked(ses, r == null ? "" : r.outText());
  }

  /** 看完了。out 的第一行是「屏幕 画」，第二行是几个设置 */
  private void looked(Object ses, String out) {
    String[] l = out.split("\n");
    int[] p = pair(l[0]);
    int is = p[0], fr = p[1], was;
    boolean guess = l[0].endsWith(" latency");  // 可能只是「按多少帧画」：只记，不为它去改
    if (is == 0 && adopt && !out.isEmpty()) raw(l);
    boolean fix = false, say = false, moved = false;
    String msg = null;
    synchronized (this) {
      int phone = RefreshRate.round(rate.granted());
      looks = Math.min(looks + 1, LOOK_MS.length - 1);
      nextLook = host.now() + LOOK_MS[looks];
      was = rate.guest();
      if (is > 0) {
        seen = is;
        paint = fr;
        boolean screen = Math.abs(is - was) <= 1;
        if (!screen || Math.abs(fr - was) > 1) {
          // 屏幕没变、只是少画：节拍没错，只改回一次，不为它跟着走
          fix = locks() && !guess && fixes < (screen ? 1 : FIX_MAX) && !follow;
          msg = "屏幕刷新率：系统自己换了：以为是 " + was + " Hz，实际屏幕 " + is + " Hz、按 " + fr + " 帧画" + (l.length > 1 ? "（系统里的设置 " + l[1].trim() + "）" : "");
          if (fix) {
            fixes++;
            msg += "，改回来（第 " + fixes + " 次）";
          } else if (screen) {
            msg += "，屏幕没变，不管它";
          } else if (guess) {
            msg += "（只问得到合成服务的周期，不一定是屏幕的），不改它";
          } else if (locks()) {
            // 不抢了：渲染器和手机都跟着它，总比两边各走各的强
            follow = true;
            followFrom = rate.target();
            problem = "系统总是自己换（屏幕 " + is + " Hz、按 " + fr + " 帧画）";
            msg += "，改回过 " + fixes + " 次还是这样，跟着它走";
          } else {
            msg += pin ? "" : "。" + (hold ? heldText(rate.target()) : "「" + PIN_TITLE + "」关着，不改它");
            if (follows()) {
              follow = true;
              followFrom = rate.target();
              problem = "系统自己换到了 " + is + " Hz";  // 有这个就不再写，回到画面时才重新试
              msg += "，渲染器跟着它";
            }
            if (hold && !screen) msg += "；手机 " + phone + " Hz，不跟着变";
          }
          if (fix || follow) {
            moved = is != was;
            if (moved) rate.switched(is, host.now());
          }
          say = !msg.equals(driftSaid);
          if (say) drifts++;  // 一直没变的只算一次
          if (say && phone >= RefreshRate.BASE && Math.abs(phone - is) > 1) {
            apart++;
            apartSaid = "虚拟机 " + is + "、手机 " + phone + "，" + (fix ? "把虚拟机改回来" : locks() ? "手机跟着虚拟机" : (hold ? heldText(rate.target()) + "，" : "") + (follow ? "渲染器跟着虚拟机，手机不变" : "没有动"));
          }
          driftSaid = msg;
        } else {
          driftSaid = null;
          if (looks == LOOK_MS.length - 1 && !follow) fixes = 0;  // 稳住好几分钟了
        }
        if (follow && Math.abs(is - rate.target()) <= 1) {  // 它自己又回来了
          follow = false;
          problem = said = null;
        }
      }
    }
    if (say) host.note(msg);
    if (moved) host.vsync(is);
    if (msg != null) host.changed();
    if (fix) change(ses, target(), true);
    else kick();
  }

  /** {@link #HOLD_PREF} 开着，系统还是自己换了：为什么不改 */
  private String heldText(int to) {
    switch (held) {
      case "ours": return "厂商的设置已经定在 " + to + " 了还是这样，不抢";
      case "theirs": return "虚拟机里自己选过刷新率，不改它";
      case "low": return "虚拟机开着省电，不改它";
      default: return "厂商的设置没有定住，不改它";
    }
  }

  private synchronized int target() {
    return rate.target();
  }

  private void change(Object ses, int to) {
    change(ses, to, false);
  }

  /** force = 设置没变也要让系统重新算一遍 */
  private void change(Object ses, int to, boolean force) {
    int was;
    boolean again = false, down;
    synchronized (this) {
      was = rate.guest();
      down = hold && rate.setting() == 0 && to < was;
    }
    if (to > was) host.vsync(to);
    Got g = null;
    String why = null;
    try {
      g = run(to, false, force);
      if (g.hz != to) why = g.why(to);
    } catch (IOException e) {
      why = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
      if (!adopt) synchronized (this) {
        again = ++lost < 2;  // 可能只是忙，回得慢：再试一次
      }
    }
    if (guest.session() != ses) return;  // 等的时候停了或者重启了
    if (adopt && why != null && !(locks() && g != null) && retry(to, g, why)) return;  // 锁定时系统不肯换，由 stepLook 去管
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
        lookSoon();
        if (hold) driftSaid = null;  // 写过一次又变回去，要再记一行，不然日志里看不出来
        say = now != was || adopt && g.from > 0 && g.from != to;
        said = null;
      } else {
        problem = why;
        silent = g == null;
        follow = follows() && g != null;
        followFrom = to;
        say = !why.equals(said);
        said = why;
      }
    }
    host.vsync(now);
    if (say) host.note(why == null ? "屏幕刷新率：虚拟机换到 " + to + " Hz" + (adopt && g.from > 0 && g.from != was && g.from != to ? "（系统本来在 " + g.from + " Hz）" : "") + ("1035".equals(g.how) ? "（设置不管用，直接让合成服务换的）" : "") + (down ? "（手机降到 " + to + " Hz 了）" : "")
        : "屏幕刷新率：没换成 " + to + " Hz，还是 " + now + " Hz：" + why);
    host.changed();
    kick();  // 换的时候手机可能又变了
  }

  /** {@link #ADOPT_PREF}：没换成。第一次记一行、很快再试，后面隔久一点；次数用完了返回 false。渲染器先跟着系统实际的 */
  private boolean retry(int to, Got g, String why) {
    boolean first, say;
    int now;
    synchronized (this) {
      if (++lost >= TRIES) return false;
      first = lost == 1;
      say = first && !why.equals(said);  // 每次回到画面都从头试，同一个原因不重复说
      now = g != null && g.hz > 0 ? g.hz : rate.guest();
      if (now != rate.guest()) {
        rate.switched(now, host.now());
        switches++;
      }
      long ms = first ? firstRetryMs : retryMs;
      notBefore = host.now() + ms;
      later(ms);
    }
    if (g != null) host.vsync(now);
    if (say) host.note("屏幕刷新率：没换成 " + to + " Hz，过一会儿再试：" + why);
    host.changed();
    return true;
  }

  /** 脚本说的结果 */
  private static final class Got {
    int hz, later, from;
    String how = "", modes = "", render = "", hold = "";

    String why(int to) {
      if (modes.isEmpty()) return "查不到虚拟机有哪些显示模式";
      return (" " + modes + " ").contains(" " + to + " ") ? "虚拟机有这个模式，但系统没换过去" : "虚拟机里没有 " + to + " Hz 的模式（只有 " + modes + "）";
    }
  }

  private Got run(int to, boolean stay, boolean force) throws IOException {
    boolean clear, locked, adopt, hold;
    String script;
    synchronized (this) {
      clear = backdoor;
      locked = locks();
      adopt = this.adopt;
      hold = this.hold;
      wrote = true;
      script = locked ? UNHOLD + pinned(to, force, adopt) : hold ? UNPIN + held(to) : adopt ? UNPIN + UNHOLD + bigger(to, true) : maker ? UNPIN + UNHOLD + script(to) : script(to);
    }
    GuestShell.Res r = guest.run((clear ? CLEAR : "") + script + (stay ? "sleep 3\necho later=$(hz)\n" : "") + "exit 0", TIMEOUT_MS);
    Got g = new Got();
    for (String l : r.outText().split("\n")) {
      int eq = l.indexOf('=');
      if (eq < 0) continue;
      String v = l.substring(eq + 1).trim();
      switch (l.substring(0, eq)) {
        case "hz": g.hz = num(v); break;
        case "later": g.later = num(v); break;
        case "from": g.from = num(v); break;
        case "how": g.how = v; break;
        case "modes": g.modes = v; break;
        case "render": g.render = v; break;
        case "hold": g.hold = v; break;
        default:
      }
    }
    synchronized (this) {
      if (hold && !g.hold.isEmpty()) held = g.hold;
      if (clear) backdoor = false;
      if (!"settings".equals(g.how)) backdoor = true;  // 试过 1035，哪怕没换成
    }
    // 合成服务给应用的帧率可能被压在屏幕刷新率以下（省电模式），那也不算换成了。锁定时、厂商系统按屏幕算时（ADOPT_PREF）不在这里挑：屏幕对了就行，画多少过一会儿再看
    int fr = num(g.render.contains(".") ? g.render.substring(0, g.render.indexOf('.')) : g.render);
    if (!locked && !adopt && g.hz == to && fr > 0 && Math.abs(fr - to) > 1) throw new IOException("屏幕换到了 " + to + " Hz，但系统只按 " + fr + " 帧画（虚拟机里开了省电模式？）");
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

  /** {@link #script}，屏幕和模式都照安卓 16 的写法读；adopt 时多读几处，并说出换之前是多少 */
  private static String bigger(int w, boolean adopt) {
    return script(w).replace(HZ, adopt ? ADOPT_HZ + "echo from=$(hz)\n" : MAKER_HZ)
        .replace("m=$(dumpsys SurfaceFlinger 2>", "m=$(dumpsys SurfaceFlinger --displays 2>").replace("refreshRate=", "vsyncRate=");
  }

  /**
   * 厂商系统、要锁定时的 {@link #script}。先把厂商自己的两个设置定死，再写 min / peak：厂商那个一变，它自己会去写 peak、把大于 60 的 min 清掉，
   * 所以等它写完我们再写，最后再看一眼 peak 有没有又被改掉。
   *
   * <p>省帧的只关「触摸和空闲」（第 0 位）：ADFR 要有面板才起作用，不碰。没有对应档位的（72、100……）厂商那个设成自动，换完靠隔一阵看一眼。
   * force：两个设置和上次一样时系统不会重新算（DisplayModeDirector 只在结果变了时才告诉合成服务），所以先让范围变一下。
   */
  static String pinned(int w, boolean force, boolean adopt) {
    int id = makerId(w);
    String s = bigger(w, adopt);
    int at = s.indexOf("h=$(hz)\n");
    return s.substring(0, at) + SGET
        + "a=$(sget secure " + RATE + "); b=$(sget secure " + SAVE + ")\n"
        + "case \"$(sget global " + WAS + ")\" in *,*) ;; *) settings put --user 0 global " + WAS + " \"$a,$b\" >/dev/null 2>&1;; esac\n"
        + "case \"$b\" in ''|*[!0-9]*) b=0;; esac\n"
        + "[ $((b & 1)) = 1 ] || sput " + SAVE + " $((b | 1))\n"
        + "[ \"$a\" = " + id + " ] || { sput " + RATE + " " + id + "; sleep 1; }\n"
        + (force ? "put min 0; put peak " + (w == RefreshRate.BASE ? 2 * w : RefreshRate.BASE) + "; sleep 0.5\n" : "")
        + s.substring(at) + PEAK_AGAIN;
  }

  /** 厂商「屏幕刷新率」设置里对应的编号；0 = 没有这一档 */
  private static int makerId(int w) {
    return w == 60 ? 2 : w == 90 ? 1 : w == 120 ? 3 : w == 144 ? 4 : w == 165 ? 7 : 0;
  }

  private static final String SGET = "sget() { settings get --user 0 $1 $2 2>/dev/null; }\nsput() { settings put --user 0 secure $1 $2 >/dev/null 2>&1; }\n",
      PEAK_AGAIN = "if [ $how = settings ]; then p=$(sget system peak_refresh_rate); [ \"${p%%.*}\" = $w ] || put peak $w; fi\n",
      BACK = "back() { case \"$2\" in ''|*[!0-9]*) settings delete --user 0 secure $1;; *) settings put --user 0 secure $1 $2;; esac >/dev/null 2>&1; }\n";

  /**
   * {@link #HOLD_PREF}：{@link #script} 前面把厂商的「屏幕刷新率」从自动改成 w 那一档，它就不再按应用挑。只动这一个，OTI 省帧、高温、相机这些照旧。
   * 原来就不是自动的（虚拟机里选过）、我们写了以后又被改过的不碰；开着省电时把我们写的放回去，那时系统自己改的不算用户改的。先记后写：中间断了，下次看见还是没设过的就重来。
   */
  static String held(int w) {
    int id = makerId(w);
    String s = bigger(w, true);
    int at = s.indexOf("h=$(hz)\n");
    return s.substring(0, at) + SGET
        + "a=$(sget secure " + RATE + "); o=$(sget global " + HELD + "); was= low=0\n"
        + "[ \"$(sget global low_power)\" = 1 ] && low=1\n"
        + "keep() { settings put --user 0 global " + HELD + " \"$1\" >/dev/null 2>&1; }\n"
        + "case \"$o\" in\n"
        + "  user) hold=theirs;;\n"
        + "  *,*) if [ \"$a\" = \"${o#*,}\" ]; then hold=ours was=${o%%,*}; elif [ $low = 1 ]; then hold=low\n"
        + "    else case \"$a\" in ''|null) hold=ours was=null;; *) hold=theirs; keep user;; esac; fi;;\n"
        + "  *) case \"$a\" in ''|null|0) hold=ours was=$a;; *) hold=theirs;; esac; o=;;\n"
        + "esac\n"
        + "if [ $hold = ours ]; then\n"
        + "  [ $low = 1 ] && hold=low\n"
        + (id == 0 ? "  [ $hold = ours ] && hold=none\n" : "")
        + "  if [ $hold != ours ]; then case \"$o\" in *,*) back " + RATE + " \"$was\"; settings delete --user 0 global " + HELD + " >/dev/null 2>&1; sleep 1;; esac\n"
        + "  elif [ \"$a\" != " + id + " ]; then keep \"$was," + id + "\"; sput " + RATE + " " + id + "; sleep 1; fi\n"
        + "fi\n"
        + "echo hold=$hold\n"
        + s.substring(at) + PEAK_AGAIN;
  }

  /** {@link #HOLD_PREF} 不起作用了：我们写的还在就放回原来的，没写过什么也不做 */
  static final String UNHOLD = BACK + "o=$(settings get --user 0 global " + HELD + " 2>/dev/null)\n"
      + "case \"$o\" in user|*,*) [ \"$(settings get --user 0 secure " + RATE + " 2>/dev/null)\" != \"${o#*,}\" ] || { back " + RATE + " \"${o%%,*}\"; sleep 1; }\n"
      + "  settings delete --user 0 global " + HELD + " >/dev/null 2>&1;; esac\n";

  /** 锁定关着：以前锁过就把厂商的两个设置放回原来的，没锁过什么也不做 */
  static final String UNPIN = "o=$(settings get --user 0 global " + WAS + " 2>/dev/null)\n"
      + BACK
      + "case \"$o\" in *,*) back " + RATE + " \"${o%%,*}\"; back " + SAVE + " \"${o#*,}\"; settings delete --user 0 global " + WAS + " >/dev/null 2>&1; sleep 1;; esac\n";

  /** 看一眼：第一行「屏幕 画」，第二行几个设置（写日志用） */
  static final String LOOK = MAKER_HZ + "sf\nfor k in 'secure " + RATE + "' 'secure " + SAVE + "' 'system min_refresh_rate' 'system peak_refresh_rate'; do\n"
      + "  o=\"$o${o:+/}$(settings get --user 0 $k 2>/dev/null)\"\ndone\necho \"$o\"\n";

  /** {@link #ADOPT_PREF}：同上，读不出时第一行是「?」，第三行是原文 */
  static final String LOOK_ADOPT = LOOK.replace(MAKER_HZ + "sf\n", ADOPT_HZ + "r=$(sf); echo \"${r:-?}\"\n")
      + "[ -n \"$r\" ] || echo \"raw=$(echo $(dumpsys SurfaceFlinger --displays 2>/dev/null | grep -m 1 activeMode; dumpsys display 2>/dev/null | grep -m 1 mActiveSfDisplayMode) | cut -c 1-160)\"\n";

  /** 自检：换到另一档、停 3 秒看它还在不在、再换回来。返回 {SelfCheck 的状态, 说明} */
  Object[] test() throws IOException {
    int[] t;
    int from;
    synchronized (this) {
      if (how == RefreshRate.OLD) return new Object[] {SelfCheck.SKIP, "这个安装包里的图形渲染器太旧，换不了"};
      if (how == RefreshRate.GUEST) return new Object[] {SelfCheck.SKIP, needFast ? "安卓 13 用安全模式开时只有 60 Hz" : "这个系统只有 60 Hz（安卓 13 以上才能换）"};
      if (how == RefreshRate.FIXED) return new Object[] {SelfCheck.SKIP, "附加内核参数里写死了 " + hz() + " Hz"};
      if (table.length < 2) return new Object[] {SelfCheck.SKIP, "手机只有 60 Hz，不用换"};
      if (how == RefreshRate.REBOOT) return new Object[] {SelfCheck.WARN, "这个系统不能边开边换" + (plain ? "" : "（合成服务没打上补丁）") + "，要重启虚拟机才能换；现在 " + hz() + " Hz"};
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
    Got g = run(to, stay, false);
    synchronized (this) {
      if (g.hz > 0) trial = g.hz;
    }
    return g;
  }
}
