package com.xycs.vmbench;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * 开到桌面以后，让虚拟机连上那个模拟的 Wi-Fi，并且保证最后一定有网：
 * 连不上就再连一次，再不行关开一次 Wi-Fi，还不行就关掉 Wi-Fi、让内核多给一块以太网卡（um_wifi 的 rescue）。
 * 连续两次开机都没连上，以后直接用以太网。连上以后接着看着：断了又没自己连回来就再连；手机换到按流量计费的网络，虚拟机里的 Wi-Fi 也跟着标。
 *
 * <p>只看拿没拿到地址、是不是走了以太网，不看能不能上外网：手机自己没网时不该折腾；虚拟机里开着 VPN 时默认走的是 VPN，那也算连着。命令都走 {@link GuestShell}（不靠虚拟机的网络）；
 * {@code cmd wifi connect-network} 不等结果、退出码也不可信，所以每一步都是发完再看。
 *
 * <p>这里只有步骤，和引擎、和时间打交道的都在 {@link Io}，测试里换成假的。一次开机用一个。
 */
final class GuestWifi {
  static final String TAG = "Wi-Fi：";
  static final String IF = "wlan0", SPARE = "eth2", ADDR = "192.168.127.2";
  private static final String RESCUE = "/sys/module/um_wifi/parameters/rescue";

  interface Io {
    /** 在虚拟机里以 root 跑一段脚本（{@link GuestShell#raw} 过的） */
    GuestShell.Res run(String script, long ms) throws IOException;

    /** 连上以后到点再看的那几眼，没人等着：让着别的跑。{@link #easy} 是 false 就和 run 一样 */
    GuestShell.Res low(String script, long ms) throws IOException;

    /** 「自动脚本让路」开着：到点看的让着别的跑，等「能上网」时也少看几遍 */
    boolean easy();

    /** 往控制台敲一行：上面那条路不通时用 */
    void send(String line);

    /** 还是这次开机，也没在关机、重启 */
    boolean alive();

    long now();

    /** 等这么久；手机的网络变了（{@link #phone}）或者虚拟机停了会提前回来 */
    void nap(long ms) throws InterruptedException;

    /** 定时看的那一眼该在 since 那时跑：正在滑、正在测的话还要让多久（毫秒）；0 = 现在就能跑 */
    long busy(long since);

    /** 这次开机里网络程序给过虚拟机地址（手机这边看到的） */
    boolean leased();

    /** 告诉网络程序按不按流量计费 */
    void meter(boolean on);

    /** 改这台的记录并存盘 */
    void edit(Consumer<WifiSet> change);

    /** 让安卓在「没有互联网」时也留着这个网络；返回助手说了什么 */
    String keep() throws IOException;

    void note(String s);

    /** 状态变了，界面要重画 */
    void changed();
  }

  /** 走到哪了 */
  enum State {
    WAIT("开到桌面后自动连"), JOINING("正在连"), OK("已连上"), BLIND("看不了虚拟机里的情况，不过它拿到了地址"),
    USER_OFF("虚拟机里的 Wi-Fi 是你关的，App 没去打开它。要上网，在虚拟机里打开"), AIRPLANE("虚拟机里开着飞行模式，App 没去连。要上网，在虚拟机里关掉飞行模式"),
    WIRED("这次用的是以太网"), LOST("Wi-Fi 没连上，备用的以太网也没接上：关机再开就会用以太网");

    final String text;

    State(String text) {
      this.text = text;
    }
  }

  private static final long POLL = 3000, AUTOJOIN = 15_000, FIRST = 60_000, AGAIN = 20_000, SPARE_WAIT = 30_000, CMD = 40_000;
  /** 手机换了网络，这么久没再变才改虚拟机里的标记 */
  static final long SETTLE = 10_000;
  /** 连上以后再看两眼：系统有时过一会儿才把它断开 */
  private static final long[] LATER = {60_000, 300_000};
  /** 再往后隔这么久轻看一眼：只看地址和路由，不问系统服务 */
  static final long EVERY = 600_000;
  /** 设置页开着时最多隔这么久看一眼 */
  private static final long PEEK = 20_000;
  /** 等安卓确认「能上网」：隔这么久轻看一眼，一共和以前那五遍差不多久 */
  private static final long[] CONFIRM = {3000, 6000, 12_000};

  private final Io io;
  private final WifiSet set;
  private final int api, ver;
  volatile State state = State.WAIT;
  /** 手机现在的网络按不按流量计费；什么时候变的 */
  private volatile boolean phone;
  private volatile long phoneAt;
  private volatile String meter;
  /** 连上以后看到的；自检和界面用 */
  private volatile Look last;
  private volatile long lastAt;
  /** 有人在看设置页，想知道现在怎样 */
  private volatile boolean asked;
  /** 该让安卓留着这个网络，那时开着 VPN 没法做 */
  private boolean owed;

  /** set 是这次开机用的那一份；api = 0 是原版安卓 14 */
  GuestWifi(WifiSet set, int api, int ver, boolean phoneMetered, Io io) {
    this.set = set;
    this.meter = set.meter;
    this.api = api == 0 ? 34 : api;
    this.ver = ver;
    this.phone = phoneMetered;
    this.io = io;
    io.meter(metered());
  }

  /** 虚拟机里该不该标成按流量计费 */
  private boolean metered() {
    return meter.equals(WifiSet.YES) || meter.equals(WifiSet.PHONE) && phone;
  }

  /** 手机换了网络。网络程序马上知道（下一次分配地址就对），虚拟机里的标记等它稳下来再改 */
  void phone(boolean metered) {
    if (metered == phone) return;
    phone = metered;
    phoneAt = io.now();
    io.meter(metered());
  }

  /** 设置页开着：离上次看够久了就再看一眼。返回 true = 要叫醒 {@link #run} */
  boolean peek() {
    if (state == State.WAIT || state == State.JOINING || state == State.WIRED || asked || io.now() - lastAt < PEEK) return false;
    return asked = true;
  }

  /** 用户改了「按流量计费」 */
  void meter(String how) {
    meter = how;
    phoneAt = io.now() - SETTLE;
    io.meter(metered());
  }

  // ---- 命令 ----

  /** 一眼看全：有哪些网卡、开关、地址、默认走哪块、连着没有、存着哪些网络 */
  static final String LOOK = "for d in /sys/class/net/*; do echo \"if=${d##*/}\"; done\n"
      + "echo \"on=$(timeout 8 settings get global wifi_on)\"\necho \"air=$(timeout 8 settings get global airplane_mode_on)\"\n"
      + "for i in wlan0 eth1 eth2; do a=$(ip -4 addr show $i 2>/dev/null | sed -n 's/.*inet \\([0-9.]*\\).*/\\1/p' | head -n 1); [ -n \"$a\" ] && echo \"addr.$i=$a\"; done\n"
      + "r=$(ip -4 route get 1.1.1.1 2>/dev/null | sed -n 's/.* dev \\([^ ]*\\).*/\\1/p' | head -n 1)\n"
      + "[ -n \"$r\" ] || { n=$(timeout 8 dumpsys connectivity 2>/dev/null | sed -n 's/^Active default network: *\\([0-9][0-9]*\\).*/\\1/p' | head -n 1)\n"
      + "[ -n \"$n\" ] && r=$(timeout 8 dumpsys connectivity 2>/dev/null | grep \"network{$n}\" | sed -n 's/.*InterfaceName: \\([^ ]*\\).*/\\1/p' | head -n 1); }\necho \"dev=$r\"\n"
      + "s=$(timeout 8 cmd wifi status 2>/dev/null)\ncase \"$s\" in *'Wifi is connected'*) echo up=1;; esac\n"
      + "echo \"caps=$(echo \"$s\" | sed -n 's/.*Capabilities: \\([A-Z0-9_&]*\\).*/\\1/p' | head -n 1)\"\n"
      + "timeout 8 cmd wifi list-networks 2>/dev/null | sed 's/^/net=/'\nexit 0";

  /** 连着的时候隔一阵看的：不起 cmd、dumpsys */
  static final String GLANCE = "a=$(ip -4 addr show wlan0 2>/dev/null | sed -n 's/.*inet \\([0-9.]*\\).*/\\1/p' | head -n 1)\n[ -n \"$a\" ] && echo \"addr.wlan0=$a\"\n"
      + "echo \"dev=$(ip -4 route get 1.1.1.1 2>/dev/null | sed -n 's/.* dev \\([^ ]*\\).*/\\1/p' | head -n 1)\"\nexit 0";

  /** 等它确认能上网时看的：只问一句还连着没有、确认了没有。Capabilities 前面有空格，别认成同一行里的 NetworkCapabilities */
  static final String STATUS = "s=$(timeout 8 cmd wifi status 2>/dev/null)\ncase \"$s\" in *'Wifi is connected'*) echo up=1;; esac\n"
      + "case \"$s\" in *' Capabilities: '*) c=${s#*' Capabilities: '}; echo \"caps=${c%%[!A-Z0-9_&]*}\";; esac\nexit 0";

  static final class Look {
    final List<String> ifs = new ArrayList<>();
    final Map<String, String> v = new LinkedHashMap<>();
    /** 存着的网络：编号 → 名字 */
    final Map<String, String> saved = new LinkedHashMap<>();

    static Look of(String text) {
      Look l = new Look();
      for (String s : text.split("\n")) {
        int k = s.indexOf('=');
        if (k < 0) continue;
        String a = s.substring(0, k), b = s.substring(k + 1);
        if (a.equals("if")) l.ifs.add(b.trim());
        else if (a.equals("net")) l.net(b);
        else l.v.put(a, b.trim());
      }
      return l;
    }

    /** 「编号  名字  安全方式」：名字里可以有空格，所以两头各去掉一个词 */
    private void net(String s) {
      java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d+) +(.*?) +\\S+\\s*").matcher(s);
      if (m.matches()) saved.put(m.group(1), m.group(2));
    }

    String get(String k) {
      String s = v.get(k);
      return s == null ? "" : s;
    }

    /** 默认走的是 tun、ppp 这类，也就是开着 VPN（整机的 VPN 连 root 也管）。底下是哪个网络要看谁有地址 */
    boolean vpn() {
      return !get("dev").isEmpty() && !get("dev").matches("(?:lo|dummy|eth|wlan|p2p|rmnet).*");
    }

    /** 拿到了地址，系统也走它（或者走 VPN） */
    boolean good() {
      return get("addr." + IF).equals(ADDR) && (get("dev").equals(IF) || vpn());
    }

    boolean wired() {
      if (vpn()) return get("addr." + IF).isEmpty() && !(get("addr.eth1") + get("addr.eth2")).isEmpty();
      return get("dev").startsWith("eth") && !get("addr." + get("dev")).isEmpty();
    }

    private boolean cap(String c) {
      return ("&" + get("caps") + "&").contains("&" + c + "&");
    }

    boolean valid() {
      return cap("VALIDATED");
    }

    /** 按不按流量计费；看不出来是 null */
    Boolean metered() {
      return get("caps").isEmpty() ? null : !cap("NOT_METERED");
    }

    String stuck() {
      return get("up").isEmpty() ? "虚拟机里没有连上它" : get("addr." + IF).isEmpty() ? "连上了，但没拿到地址" : "拿到了地址，但系统没有走它";
    }
  }

  /** 连接命令：11 没有 -r；12 起用它关掉随机网卡地址，少一次关开网卡 */
  static String connect(String ssid, String sec, String pass, int api) {
    return "timeout 15 cmd wifi connect-network " + GuestShell.sq(GuestShell.raw(ssid))
        + (sec.equals(WifiSet.OPEN) ? " open" : " wpa2 " + GuestShell.sq(pass)) + (api >= 31 ? " -r none" : "") + " 2>&1";
  }

  static String meterScript(String ssid, boolean on) {
    return "timeout 15 cmd netpolicy set metered-network " + GuestShell.sq(GuestShell.raw(ssid)) + " " + on + "\nexit 0";  // 它做成了也返回 -1
  }

  private static String power(boolean on) {
    return "timeout 15 cmd wifi set-wifi-enabled " + (on ? "enabled" : "disabled") + " >/dev/null 2>&1";
  }

  /** 起小助手 KeepNet（vmclip.jar 里的），和自检放声音那个一样 */
  static final String KEEP = GuestShell.raw("J=/data/local/tmp/vmwifi.jar\ntrap 'rm -f $J' EXIT\n" + GuestClip.BOOTCP
      + "cat j.jar >$J && chmod 444 $J || exit 1\ncd /\nCLASSPATH=$J timeout 20 app_process /system/bin --nice-name=vmwifi com.xycs.vmclip.KeepNet\nexit $?");

  // ---- 步骤 ----

  /** 开到桌面以后在后台线程里跑，直到虚拟机停下 */
  void run() throws InterruptedException {
    set(State.JOINING);
    if (join()) after(false, last);
    long from = io.now(), next = from + LATER[0];
    int i = 0;
    // 换成以太网的不用再看；没连着的别的几种（你关的、飞行模式……）不去动它，可是你打开以后要认得
    while (io.alive() && state != State.WIRED) {
      long at = phoneAt, now = io.now();
      boolean moved = at != 0 && now - at >= SETTLE;
      if (moved) phoneAt = 0;
      long hold = moved || asked || now < next ? 0 : io.busy(next);  // 那段脚本要起十几个进程。开完机头一回连不让：用户等着用网
      if (hold > 0) {
        io.nap(hold);
        continue;
      }
      if (moved && state == State.OK) after(true, null);
      else if (moved || asked || now >= next) {
        boolean low = !asked;  // 设置页开着的，有人在等
        asked = false;
        if (state != State.OK) still(low);
        else if (now < next || i >= LATER.length ? !glance(low) : true) back(low);
        if (now >= next) next = ++i < LATER.length ? from + LATER[i] : io.now() + EVERY;
      } else io.nap(Math.min(next, at != 0 ? at + SETTLE : next) - now);
    }
  }

  /** 轻看一眼：看不清的算没连着，后面会仔细看 */
  private boolean glance(boolean low) throws InterruptedException {
    try {
      Look l = Look.of((low ? io.low(GLANCE, CMD) : io.run(GLANCE, CMD)).outText());
      lastAt = io.now();
      if (!l.good()) return false;
      if (owed && !l.vpn()) after(false, null);
      return true;
    } catch (IOException e) {
      return true;  // 命令通道正忙，说明不了什么
    }
  }

  /** 现在没连着，而且说好了不去动它：看看你是不是打开了、它自己是不是好了 */
  private void still(boolean low) throws InterruptedException {
    Look l = look(low);
    if (l == null || !io.alive()) return;
    if (l.good()) {
      if (done()) after(false, last);
      return;
    }
    if (state == State.LOST) return;
    State off = userOff(l);
    if (off != null) {
      set(off);
      return;
    }
    set(State.JOINING);
    if (join()) after(false, last);
  }

  private void set(State s) {
    if (state == s) return;
    state = s;
    io.changed();
  }

  private Look look() {
    return look(false);
  }

  private Look look(boolean low) {
    for (int i = 0; i < 2 && io.alive(); i++) {
      try {
        Look l = Look.of((low ? io.low(LOOK, CMD) : io.run(LOOK, CMD)).outText());
        lastAt = io.now();
        if (!l.ifs.isEmpty()) return last = l;
      } catch (IOException ignored) {
      }
    }
    return null;
  }

  /** 发一条命令；没发成也不要紧，后面都是再看一眼才算 */
  private String quiet(String script) {
    try {
      GuestShell.Res r = io.run(script, CMD);
      return r.outText() + r.errText();
    } catch (IOException e) {
      return "";
    }
  }

  private void connect() throws InterruptedException {
    // 刚到桌面那几秒 Wi-Fi 服务还不收命令
    for (int i = 0; i < 5 && io.alive() && quiet(connect(set.ssid, set.sec, set.pass, api)).contains("boot is not complete"); i++) io.nap(POLL);
  }

  /** 用户自己关的：尊重他，不去打开，也不换以太网。从没连上过、或者是我们关的，不算 */
  private State userOff(Look l) {
    String on = l.get("on");
    if (l.get("air").equals("1") && !on.equals("2")) return State.AIRPLANE;
    return on.equals("0") && set.joined && !set.appOff ? State.USER_OFF : null;
  }

  /** 等到 end 之前连上；返回最后看到的（{@link Look#good} 或者用户关了就提前回来），最后一眼没看成是 null：命令通道会有一阵不通，接着看 */
  private Look until(long end) throws InterruptedException {
    for (; ; ) {
      Look l = look();
      if (l != null && (l.good() || userOff(l) != null) || !io.alive() || io.now() >= end) return l;
      io.nap(Math.min(POLL, Math.max(1, end - io.now())));
    }
  }

  /** 刚到桌面时控制台常被自动诊断占着，命令通道不通：等它通。手机这边已经看到虚拟机拿了地址就不等了 */
  private Look wake(long end) throws InterruptedException {
    Look l = null;
    while (l == null && io.alive() && !io.leased() && io.now() < end) {
      io.nap(POLL);
      l = look();
    }
    return l;
  }

  /** 连上了、或者用户不要，就返回；没连上就换以太网 */
  private boolean join() throws InterruptedException {
    long t0 = io.now();
    // 连上过的，系统自己会连，手机这边看得到它拿没拿到地址：拿到以前不进去看，看一遍要起十几个进程，正赶上刚到桌面
    if (set.joined && set.had.equals(set.ssid) && !io.leased()) {
      while (io.alive() && !io.leased() && io.now() - t0 < AUTOJOIN) io.nap(500);
      if (io.leased()) io.nap(POLL);  // 让系统改走它
    }
    Look l = look();
    if (l == null) {
      l = wake(t0 + FIRST);
      if (l == null) return blind();
      t0 = io.now();
    }
    if (!l.ifs.contains(IF)) {
      if (!l.ifs.contains("eth1")) return spare("内核没有给出 Wi-Fi 网卡");
      return giveUp("内核没有给出 Wi-Fi 网卡", State.WIRED, false);  // 注册不成时内核给的就是以太网卡
    }
    if (l.good()) return done();
    if (userOff(l) != null) return stop(userOff(l));
    if (!set.had.isEmpty() && !set.had.equals(set.ssid)) {
      for (Map.Entry<String, String> e : l.saved.entrySet()) if (e.getValue().equals(set.had)) quiet("timeout 15 cmd wifi forget-network " + e.getKey());
    }
    if (l.get("on").equals("0") || l.get("on").equals("null")) quiet(power(true));
    if (l.saved.containsValue(set.ssid) && (l = until(t0 + AUTOJOIN)) != null && (l.good() || userOff(l) != null)) return end(l);
    connect();
    l = until(t0 + FIRST);
    if (end(l)) return true;
    if (over(l)) return false;
    connect();
    l = until(io.now() + AGAIN);
    if (end(l)) return true;
    if (over(l)) return false;
    io.edit(w -> w.appOff = true);  // 关到一半虚拟机停了，下次开机知道不是用户关的
    set.appOff = true;
    quiet(power(false) + "; sleep 2; " + power(true));
    connect();
    l = until(io.now() + AGAIN);
    if (end(l)) return true;
    if (over(l)) return false;
    return spare(l == null ? "虚拟机里没有回应" : l.stuck());
  }

  /** 看到的是不是已经有结果了 */
  private boolean end(Look l) {
    if (l == null || !io.alive()) return false;
    State off = l.good() ? null : userOff(l);
    return off != null ? stop(off) : l.good() && done();
  }

  private boolean over(Look l) {
    if (l == null && io.alive() && io.leased()) stop(State.BLIND);  // 看不到里面，可是它拿到过地址：别去关它
    return !io.alive() || state != State.JOINING;
  }

  private boolean stop(State s) {
    set(s);
    io.note(TAG + s.text);
    return false;
  }

  private boolean done() {
    set.joined = true;
    set.appOff = false;
    set.had = set.ssid;
    io.edit(w -> {
      w.joined = true;
      w.appOff = false;
      w.had = set.ssid;
      w.worked();
    });
    set(State.OK);
    io.note(TAG + "已连上，地址 " + ADDR);
    return true;
  }

  /** 命令通道一直不通：靠手机这边看到的。拿到过地址就当连上了，不去动它 */
  private boolean blind() throws InterruptedException {
    if (!io.alive()) return false;
    return io.leased() ? stop(State.BLIND) : spare("虚拟机里没有回应");
  }

  /** 关掉 Wi-Fi，让内核多给一块以太网卡，等系统接管 */
  private boolean spare(String why) throws InterruptedException {
    io.edit(w -> w.appOff = true);
    set.appOff = true;
    boolean before = io.leased();
    String cmd = power(false) + "; echo 1 >" + RESCUE;
    try {
      io.run(cmd, CMD);
    } catch (IOException e) {
      if (!io.alive()) return false;
      io.send("su 0 sh -c '" + cmd + "'");
    }
    long t0 = io.now(), end = t0 + SPARE_WAIT;
    boolean nudged = false;
    while (io.alive()) {
      Look l = look();
      // 命令通道不通时看不到里面，就看网络程序有没有给过地址
      if (l != null ? l.wired() : !before && io.leased()) return giveUp(why, State.WIRED, false);
      if (io.now() >= end) break;
      if (!nudged && io.now() - t0 >= SPARE_WAIT / 3) {
        nudged = true;
        quiet("ip link set " + SPARE + " up");
      }
      io.nap(POLL);
    }
    if (!io.alive()) return false;
    // 备用的也没接上：Wi-Fi 开回去，说不定一会儿就好；下次开机直接用以太网，不再等第二次
    quiet(power(true));
    connect();
    Look l = until(io.now() + AGAIN);
    return end(l) || io.alive() && state == State.JOINING && giveUp(why, State.LOST, true);
  }

  private boolean giveUp(String why, State s, boolean atOnce) {
    io.edit(w -> w.failed(why, ver, atOnce));
    set(s);
    io.note(TAG + (s == State.WIRED ? "没连上（" + why + "），这次先用以太网" : "没连上（" + why + "）。" + State.LOST.text));
    return false;
  }

  /** 后来断了（系统自己断的）：再连一次。用户关的不管；还连不上就换以太网 */
  private void back(boolean low) throws InterruptedException {
    Look l = look(low);
    if (l == null || l.good() || !io.alive()) return;
    State off = userOff(l);
    if (off != null || l.wired()) {
      if (off != null) set(off);
      return;
    }
    set(State.JOINING);
    io.note(TAG + "断开了，再连一次");
    if (join()) after(false, last);
  }

  /** 连上以后：按流量计费的标记对不对；安卓认定「没有互联网」的，让它留着。fix = 看到断了就再连（手机刚换过网络）；l = 刚看过的那一眼，没有就看 */
  private void after(boolean fix, Look l) throws InterruptedException {
    if (state != State.OK || !io.alive()) return;
    if (l == null) l = look(true);
    if (l == null) return;
    if (!l.good()) {
      if (fix) back(true);
      return;
    }
    boolean want = metered();
    if (!meter.equals(WifiSet.KEEP) && l.metered() != null && l.metered() != want) {
      quiet(meterScript(set.ssid, want));
      // 改成计费时系统会断开再连一次；没自己连回来就帮它连。网络程序那边已经先标好了，重连以后还是计费的
      l = until(io.now() + AGAIN);
      if (l != null && !l.good() && io.alive() && userOff(l) == null) {
        connect();
        l = until(io.now() + AGAIN);
      }
      Boolean m = l == null || !l.good() ? null : l.metered();
      io.note(TAG + (m == null || m != want ? "按流量计费的标记没改成" : want ? "手机在用流量，虚拟机里也标成按流量计费" : "虚拟机里标成不按流量计费"));
    }
    if (io.easy()) l = confirm(l);
    else for (int i = 0; i < 5 && io.alive() && l != null && l.good() && !l.valid(); i++) {
      io.nap(POLL);
      l = look();
    }
    // 看不到能力那一行的，不能说它没有互联网
    if (l == null || !l.good() || l.valid() || l.get("caps").isEmpty() || !io.alive()) return;
    owed = l.vpn();  // 助手管的是默认网络，这时是 VPN
    if (owed) return;
    String say;
    try {
      say = io.keep();
    } catch (IOException e) {
      say = "" + e.getMessage();
    }
    io.note(TAG + "安卓说它没有互联网（多半是检测地址连不上）；" + (say.contains("keep=ok") ? "已经让它留着这个网络" : "没能让它留着这个网络：" + (say.isEmpty() ? "没有回答" : say)));
  }

  /** 等安卓确认能上网：中间只问一句，说断了、没问成的才完整看；一直没确认，动手以前再完整看一遍。返回 null = 不用做什么了 */
  private Look confirm(Look l) throws InterruptedException {
    boolean light = false;
    for (int i = 0; i < CONFIRM.length && l != null && l.good() && !l.valid(); i++) {
      io.nap(CONFIRM[i]);
      if (!io.alive()) return null;
      String s = "";
      try {
        s = io.low(STATUS, CMD).outText();
      } catch (IOException ignored) {
        // 下面完整看一遍
      }
      Look q = Look.of(s);
      light = !q.get("up").isEmpty();
      if (!light) l = look(true);
      else if (q.valid()) return null;
    }
    return light ? look(true) : l;
  }

  // ---- 给自检、界面 ----

  /** 上不了网是因为 Wi-Fi 没开着、还没连上：说出来；和它没关系是 null */
  Object[] noNet() throws IOException {
    Object[] r = check();
    return r[0].equals(SelfCheck.SKIP) || r[0].equals(SelfCheck.WARN) && state == State.JOINING ? r : null;
  }

  /** {状态, 说明} */
  Object[] check() throws IOException {
    Look l = Look.of(io.run(LOOK, CMD).outText());
    if (state == State.WIRED) return new Object[] {l.wired() ? SelfCheck.WARN : SelfCheck.FAIL, l.wired() ? "没连上 Wi-Fi，现在用的是以太网，拿到了地址（能不能上网看「网络」那项）" : "没连上 Wi-Fi，以太网也没有地址"};
    if (!l.ifs.contains(IF)) return new Object[] {SelfCheck.FAIL, "虚拟机里没有 Wi-Fi 网卡"};
    State off = userOff(l);
    if (l.good()) {
      Boolean m = l.metered();
      String t = "连着，地址 " + ADDR + (m == null ? "" : m ? "，按流量计费" : "，不按流量计费") + (l.valid() ? "" : "；安卓还没确认它能上网");
      return new Object[] {m != null && !meter.equals(WifiSet.KEEP) && m != metered() ? SelfCheck.WARN : SelfCheck.OK,
          m != null && !meter.equals(WifiSet.KEEP) && m != metered() ? t + "，和设置的不一样：手机刚换过网络的话等一分钟再测" : t};
    }
    if (off != null) return new Object[] {SelfCheck.SKIP, off.text};
    return new Object[] {state == State.JOINING ? SelfCheck.WARN : SelfCheck.FAIL, l.stuck() + (state == State.JOINING ? "，还在连" : "")};
  }
}
