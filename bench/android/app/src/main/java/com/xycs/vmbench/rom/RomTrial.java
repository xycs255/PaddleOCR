package com.xycs.vmbench.rom;

import com.xycs.vmbench.rom.RomAdapt.Act;
import com.xycs.vmbench.rom.RomAdapt.Item;
import com.xycs.vmbench.rom.RomAdapt.Run;
import com.xycs.vmbench.rom.RomAdapt.State;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * 让 App 自己适配厂商系统：开机、看症状、停掉反复崩的那一个组件、再开、比一比、留下或者撤掉。一轮一个对象，只有纯逻辑，不碰界面和虚拟机；
 * 学到的记在 {@link RomAdapt}，什么时候开机、怎么停由引擎做。
 *
 * <p>规矩：
 * <ul>
 * <li>只在刚建的、没有用户数据的那台上自动试；已经在用的只给建议（{@link #observe}）。
 * <li>只有两种改动：不启动一个组件（同一个类、同一句异常，一次开机里崩过两次，或者连着两次开机都崩）；清空指到没有的文件、让程序一打开就退出的属性（{@link #ABORTS}）。
 * <li>整机的原因（系统服务死了、建不出线程、磁盘满、BPF 写不进、三个以上的应用同一句）是我们的缺口，不停任何应用。
 * <li>{@link #GUARD} 里的怎么崩都不停，桌面和输入法另外按这个 ROM 自己说的认。
 * <li>一次开机只怪一个原因。先后：用户停的、手机杀的 → SELinux 严格 → 自己试。前面的认了，这次开机就不算数（{@link #redo}、{@link #broken}），
 *     正在试的原样再开一次。自己试的开机不带同址加速、厂商新加速这些还在试的东西，所以轮不到怪它们。
 * <li>不管什么原因，一轮最多开 {@link #STARTS} 次机，算数的最多 {@link #MAX} 次。
 * </ul>
 */
public final class RomTrial {
  public static final String TAG = "自己试：";
  /** 算数的最多几次；连不算数的一起最多几次；一次最多试几样；连着被手机关掉几次就停 */
  public static final int MAX = 3, STARTS = 6, GROUP = 3, BROKEN = 2;
  /** 一轮最多开着这么久；剩下不到一次的时间就不再开 */
  public static final long TOTAL_MS = 15 * 60_000L, ROOM_MS = 4 * 60_000L;
  /** 停在同一步这么久就算没成 */
  public static final long STILL_MS = 4 * 60_000L;
  /** 到桌面以后看多久才下结论；最后一次再看到多久 */
  public static final long WATCH_MS = 2 * 60_000L, LAST_MS = 5 * 60_000L;
  /** 等手机凉下来、等 App 回到前台，最多等多久 */
  public static final long COOL_MS = 3 * 60_000L, AWAY_MS = 10 * 60_000L;
  /** 发热等级（PowerManager 的）：到前一个先不开下一次，到后一个就结束 */
  public static final int HOT = 2, TOO_HOT = 3;
  public static final int BATTERY = 30;
  /** 手机至少再留这么多。/data 要占多少没有量过，开始时先按 2 GB 算 */
  public static final long SPARE = 1L << 30, DATA = 2L << 30;
  /** 反复等同一个服务，一共等了这么久，才算长时间等待 */
  public static final long WAIT_MS = 5000;

  // ---- 看到的 ----

  /** 一种崩溃。同一个进程、同一个组件、同一句话合成一条 */
  public static final class Crash {
    /** 进程名（日志里自己说的） */
    public final String proc;
    /** 崩在哪个组件上；异常里没说、或者和系统记的对不上，是空串，就只报告、不动手 */
    public final String pkg, cls;
    /** 最里面那句异常，数字抹平了，看是不是同一件事 */
    public final String what;
    /** 给人看的那句，抹过网址、邮箱、文件名 */
    public final String say;
    /** 系统服务自己 */
    public final boolean system;
    /** 不怪它的整机原因，没有是 null */
    public String machine;
    /** 占着桌面位置的开机引导：它的组件不停。好坏的比较里照样算：可能是停了别的才把它弄崩的 */
    public boolean guide;
    public int n = 1;

    public Crash(String proc, String pkg, String cls, String what, String say, boolean system, String machine) {
      this.proc = proc;
      this.pkg = pkg;
      this.cls = cls;
      this.what = what;
      this.say = say;
      this.system = system;
      this.machine = machine;
    }

    public String key() {
      return (cls.isEmpty() ? proc : pkg + " " + cls) + "|" + what;
    }
  }

  /** 一次开机的结果 */
  public static final class Boot {
    public final List<Crash> crashes = new ArrayList<>();
    /** 进程自己中止时说的那句（标签：原文），给 {@link #ABORTS} 认 */
    public final Set<String> aborts = new LinkedHashSet<>();
    /** 反复等的服务 → 一共等了多少毫秒，只有到了 {@link #WAIT_MS} 的 */
    public final Map<String, Long> waits = new TreeMap<>();
    /** 系统服务重来过几次 */
    public int sysDied;
    /** 最能说明原因的一句，没有是空串 */
    public String evidence = "";
    /** 日志里系统服务起来过几次，看没看到 zygote */
    public int runs;
    public boolean zygote;
    /** 走到第几步，到没到桌面，开机少不了的服务有几个在反复退出，虚拟机是不是自己停了，到桌面以后看了多久：引擎填 */
    public int stage, loops;
    public boolean desk, died;
    public long watched;
    /** 撤回去以后又会崩的，比下一次时先算上 */
    int owed;
    public String at = "";

    public void add(Crash c) {
      for (Crash o : crashes) {
        if ((o.machine == null) != (c.machine == null) || !o.key().equals(c.key())) continue;  // 整机原因带出来的那几回分开数
        o.n++;
        return;
      }
      if (crashes.size() < 400) crashes.add(c);
    }

    /** 三个以上的包都是同一句：整机的原因 */
    public void fold() {
      Map<String, Set<String>> by = new LinkedHashMap<>();
      for (Crash c : crashes) if (!c.system) by.computeIfAbsent(c.what, k -> new HashSet<>()).add(base(c.proc));
      for (Crash c : crashes) if (c.machine == null && !c.system && by.get(c.what).size() >= 3) c.machine = "好几个应用同一句";
    }

    /** 系统日志收到了。没收到时一处崩溃也看不到，不能当成好了 */
    boolean read() {
      return runs > 0 || zygote && !desk;
    }

    /** 几处不同的崩溃，不算整机原因的和系统服务自己的（那个另外数） */
    int spots() {
      int k = owed;
      for (Crash c : crashes) if (c.machine == null && !c.system) k++;
      return k;
    }

    /** 这一条改动要治的症状还在 */
    boolean still(Act a) {
      if (a.kind.equals(Act.PROP)) {
        for (String[] r : ABORTS) if (r[2].equals(a.name)) for (String s : aborts) if (s.startsWith(r[0]) && s.contains(r[1])) return true;
        return false;
      }
      for (Crash c : crashes) if (a.whole() ? c.proc.equals(a.name) : c.pkg.equals(a.pkg()) && c.cls.equals(a.cls())) return true;
      return false;
    }

    private String machines() {
      Set<String> s = new LinkedHashSet<>();
      for (Crash c : crashes) if (c.machine != null) s.add(c.machine);
      return String.join("、", s);
    }
  }

  static String base(String proc) {
    int i = proc.indexOf(':');
    return i < 0 ? proc : proc.substring(0, i);
  }

  // ---- 能动谁 ----

  /** 一打开就退出的：中止时谁说的、话里有什么 → 哪个属性、改成什么。属性名只许是这里写死的 */
  private static final String[][] ABORTS = {{"MediaProfiles", "fopen(", "media.settings.xml", ""}};
  private static final Pattern PKG = Pattern.compile("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+"), CLS = Pattern.compile("[A-Za-z0-9_$]+(\\.[A-Za-z0-9_$]+)+");
  /** 怎么崩都不停的包 */
  private static final Pattern GUARD = Pattern.compile("(?:android|com\\.android\\.(?:systemui|phone|settings|keychain|managedprovisioning|launcher\\w*|server\\..*|providers\\..*|inputmethod\\..*|packageinstaller|permissioncontroller|shell|se|nfc|bluetooth|networkstack.*|vending)"
      + "|com\\.google\\..*|com\\.oplus\\.(?:subsys|athena|exsystemservice|romupdate))(?:\\..*)?");
  /** 包名、类名里带这些的也不停：桌面、输入法、电话、短信、闹钟（clock 里有 lock）、网页内核、账号、查找手机、支付、金融、安全、认证、权限、系统更新、设备管理。宁可多挡 */
  private static final Pattern GUARD_WORD = Pattern.compile(
      "systemui|launcher|\\.home\\b|\\binput|inputmethod|\\.ime\\b|keyboard|pinyin|account|find|wallet|pay|bank|secur|safe|lock|auth|cert|attest|integrity|drm|credential|passw|permission|finger|face|biometr|key(?:store|guard|mint|master)"
          + "|crypt|identity|fido|simcard|uicc|telephon|installer|usim"
          + "|soter|ifaa|keychain|usercenter|finshell|financ|trust|token|strongbox|widevine|\\bota|\\bsau|systemupdat|\\bupdater|provision|devicepolicy|deviceadmin|emergency|incall|dialer|contacts|\\.mms\\b|webview");

  /** 是不是保护名单里的。home = 这个 ROM 自己说的桌面和输入法 */
  static boolean guarded(String pkg, String cls, Collection<String> home) {
    String s = (pkg + " " + cls).toLowerCase(java.util.Locale.ROOT);
    return GUARD.matcher(pkg).matches() || GUARD_WORD.matcher(s).find() || home.contains(pkg);
  }

  /** 整个包不能停的，在上面那些以外再加：安卓、谷歌、芯片厂商自己的，和一加那一家的（它们按组件停，规矩不变） */
  private static final Pattern WHOLE_GUARD = Pattern.compile("(?:android|com\\.android|com\\.google|com\\.qualcomm|com\\.qti|com\\.mediatek|com\\.sprd|com\\.unisoc|vendor|org\\.codeaurora"
      + "|com\\.oplus|com\\.coloros|com\\.oppo|com\\.realme|com\\.heytap|com\\.nearme|com\\.oneplus|net\\.oneplus|com\\.vm|com\\.xycs)(?:\\..*)?");
  /**
   * 包名里有哪一段是这样的，整个包就不停：电话、网络、蓝牙、设置、权限、装应用、系统框架、声音画面、KernelSU 这些管理器。
   * 按段认：com.upuphone.starrynet 里有 phone 也有 net，可它不是电话也不是网络
   */
  private static final Pattern WHOLE_WORD = Pattern.compile("(?:^|[._])(?:phone|tele|network|net(?:d|work\\w*)?(?:$|[._])|connect|wifi|wlan|blue|bt(?:$|[._])|nfc|ims(?:$|[._])|radio|sim(?:$|[._])|stk|sms|call|perm|package|pkg|instal|setting|system(?:$|[._]|ui|serv)|frame|core(?:$|[._])"
      + "|server|service|provider|shell|su(?:$|[._])|superuser|kernelsu|ksu|sukisu|magisk|apatch|xposed|lsposed|media|audio|camera|display|graphic|power|therm|locat|gps|vpn|update|ota(?:$|[._])|setup|desk|theme|wallpaper)");

  /** 整个包能不能停。{@link #guarded} 里不能停的它都不能停，另外还多挡一批 */
  static boolean whole(String pkg, Collection<String> keep) {
    return PKG.matcher(pkg).matches() && !guarded(pkg, "", keep) && !WHOLE_GUARD.matcher(pkg).matches() && !WHOLE_WORD.matcher(pkg.toLowerCase(java.util.Locale.ROOT)).find();
  }

  /** 像不像包名。把停过的放回去只看这个，不看能不能停 */
  static boolean pkg(String s) {
    return s.length() <= 150 && PKG.matcher(s).matches();
  }

  /** 这一条能不能做。存着的文件读回来也要过一遍 */
  static boolean allowed(Act a) {
    if (a.kind.equals(Act.PROP)) {
      for (String[] r : ABORTS) if (r[2].equals(a.name) && r[3].equals(a.value)) return RomProps.mayTouch(a.name);
      return false;
    }
    if (a.whole()) return pkg(a.name) && whole(a.name, Collections.emptyList());
    if (!a.kind.equals(Act.STOP) || a.name.length() > 300 || a.name.indexOf(' ') < 0) return false;
    return PKG.matcher(a.pkg()).matches() && CLS.matcher(a.cls()).matches() && !guarded(a.pkg(), a.cls(), Collections.emptyList());
  }

  /** 清单里本来就有这一条（写死的那几个） */
  static boolean already(String plan, Act a) {
    if (a.kind.equals(Act.PROP)) return plan.contains("\nprop " + a.name + "=");
    for (String l : plan.split("\n")) if (l.startsWith("file ") && l.contains("\"" + a.pkg() + "\"") && (l.contains("\"" + a.cls() + "\"") || l.contains("<disable "))) return true;
    return false;
  }

  /** 引擎知道的：开机清单（不含自己加的）、用户手写的属性、这个 ROM 的桌面和输入法、用户自己装的应用 */
  public static final class Known {
    public String plan = "";
    public final Set<String> typed = new HashSet<>(), home = new HashSet<>(), own = new HashSet<>();
    /** 正占着桌面位置的开机引导，不在 {@link #home} 里，好说清楚是引导卡住了。别的都和桌面一样：不能停，停了别的以后它才崩就放回 */
    public final Set<String> guide = new HashSet<>();
    /** 在虚拟机里问到过桌面、输入法和装了哪些应用。没问到时按 {@link #GUARD_WORD} 猜 */
    public boolean asked;
    /** 系统是哪一版安卓（API），不知道是 0 */
    public int sdk;

    /** 不能动的：桌面、输入法、开机引导 */
    Set<String> keep() {
      Set<String> s = new HashSet<>(home);
      s.addAll(guide);
      return s;
    }
  }

  // ---- 开机引导 ----

  /** 在哪点。界面上搬了地方，这里也要改 */
  public static final String SKIP_AT = "这台的「设置 → 系统 → 跳过开机引导」";
  private static final Pattern GUIDE = Pattern.compile("(?i)setup(?:wizard|guide)?(?:\\..*)?$|setupwizard|startupguide|provision|\\boobe|bootreg|bootwizard|\\bwizard");

  /** 包名像不像开机引导。只用在占着桌面位置的那个上，或者反复崩的时候决定要不要去问 */
  public static boolean guideName(String pkg) {
    return GUIDE.matcher(pkg).find();
  }

  /** 是引导的记上。日志里认出来的（谁占着桌面位置）RomWhy 已经记过了 */
  private static void mark(Boot b, Known k) {
    for (Crash c : b.crashes) c.guide |= k.guide.contains(base(c.proc));
  }

  /** 看这次开机，有哪些值得试：症状够不够、能不能动。seen = 上一次开机（不是这一次）里崩过的 */
  private static Map<Act, String> picks(Boot b, Set<String> seen, Known k) {
    Map<Act, String> l = new LinkedHashMap<>();
    for (String[] r : ABORTS) {
      Act a = Act.prop(r[2], r[3]);
      if (b.still(a) && !k.typed.contains(r[2]) && !already(k.plan, a)) l.put(a, "指到一个没有的文件，程序打不开它就退出");
    }
    for (Crash c : b.crashes) {
      if (c.machine != null || c.system || c.guide || c.cls.isEmpty() || c.n < 2 && !seen.contains(c.key())) continue;
      Act a = Act.stop(c.pkg, c.cls);
      if (!allowed(a) || guarded(c.pkg, c.cls, k.keep()) || k.own.contains(c.pkg) || already(k.plan, a)) continue;
      l.put(a, (c.n < 2 ? "连着两次开机一起来就崩：" : "一起来就崩，这次 " + c.n + " 回：") + c.say);
    }
    return l;
  }

  private static void remember(RomAdapt a, Boot b) {
    synchronized (a) {  // 用户同时在拨开关，存盘时会遍历它
      a.seen.clear();
      for (Crash c : b.crashes) if (c.machine == null && !c.cls.isEmpty() && a.seen.size() < 64) a.seen.add(c.key());
    }
  }

  /**
   * 已经在用的那台，平常开机停了以后看一眼：带着的还有没有用，有没有新的可以建议。什么都不自动打开。
   * full = 到了桌面、又看够了 {@link #WATCH_MS}。返回新提了几条建议
   */
  public static int observe(RomAdapt a, Boot b, Known k, boolean full) {
    if (!b.read()) return 0;  // 什么也看不出来，上次的症状也留着
    mark(b, k);
    synchronized (a) {
      for (Item i : a.on()) if (!i.fresh && a.fromStart(i.act)) proof(i, b, full);  // 这次开着的时候才停的：日志里那几次崩溃在停它以前
      int n = 0;
      for (Map.Entry<Act, String> e : picks(b, a.seen, k).entrySet()) {
        if (!a.free(e.getKey())) continue;
        if (a.all().stream().anyMatch(i -> i.state == State.HINT && i.act.id().equals(e.getKey().id()))) continue;
        // 用不用由用户定：没开到桌面时问不到哪些是他自己装的
        a.put(e.getKey(), State.HINT, e.getValue() + (k.asked ? "" : "（没问到是不是你自己装的应用）"));
        n++;
      }
      remember(a, b);
      return n;
    }
  }

  private static void proof(Item i, Boot b, boolean full) {
    if (b.still(i.act)) i.note = "停了以后还看得到同样的崩溃";
    else if (full) {
      i.note = "";
      i.proof = Math.min(2, i.proof + 1);
    }
  }

  // ---- 比较 ----

  /** b 比 a 好是正数，差是负数。按先后，前面的分出高低就不看后面。开机快慢不参与 */
  static int compare(Boot a, Boot b, StringBuilder why) {
    if (a.desk != b.desk || a.stage != b.stage) {
      boolean up = b.desk != a.desk ? b.desk : b.stage > a.stage;
      why.append(up ? "走得更远了" : "停得更早了").append(b.at.isEmpty() ? "" : "：" + b.at);
      return up ? 1 : -1;
    }
    boolean both = a.read() && b.read();
    int x = (both ? a.sysDied : 0) + (a.died ? 1 : 0), y = (both ? b.sysDied : 0) + (b.died ? 1 : 0);
    if (x != y) return say(why, x - y, "系统服务重来了 " + y + " 次，上次 " + x + " 次");
    if (a.loops != b.loops) return say(why, a.loops - b.loops, "反复退出的服务 " + b.loops + " 个，上次 " + a.loops + " 个");
    if (!both) return 0;  // 有一次没有日志，后面的比不了
    x = a.spots();
    y = b.spots();
    if (x != y) return say(why, x - y, "有 " + y + " 处崩溃，上次 " + x + " 处");
    for (Map.Entry<String, Long> e : b.waits.entrySet())
      if (!a.waits.containsKey(e.getKey())) return say(why, -1, "新冒出来的等待：" + name(e.getKey()) + "，一共 " + e.getValue() / 1000 + " 秒");
    return a.waits.size() - b.waits.size();
  }

  private static int say(StringBuilder b, int v, String s) {
    b.append(s);
    return v;
  }

  private static String name(String service) {
    return service.length() <= 60 ? service : service.substring(service.length() - 60);
  }

  // ---- 手机现在怎么样 ----

  public static final class Phone {
    /** 发热等级；电量百分比，不知道是 -1；手机还剩多少字节 */
    public int hot, battery = -1;
    public long free = Long.MAX_VALUE;
    public boolean plugged, front = true;
  }

  /** 现在不能开始的原因，null = 可以 */
  public static String cannotBegin(Phone p) {
    if (p.battery >= 0 && p.battery < BATTERY && !p.plugged) return "电量低于 " + BATTERY + "%，充上电再试";
    if (p.hot >= HOT) return "手机有点热，凉一会儿再试";
    if (p.free < SPARE + DATA) return "手机空间不够：试的时候要新建数据，至少空出 3 GB";
    return null;
  }

  /** 正开着时要马上结束的原因，null = 接着 */
  public static String mustStop(Phone p) {
    return p.hot >= TOO_HOT ? "手机太热了" : p.free < SPARE ? "手机只剩不到 1 GB" : null;
  }

  /** 接下来做什么。AGAIN = 再开一次；WATCH = 接着看到 {@link #LAST_MS}；END = 这一轮结束；WAIT = 先等一等（只有 {@link #between} 会给） */
  public enum Do { AGAIN, WATCH, END, WAIT }

  public static final class Step {
    public final Do go;
    public final String text;

    Step(Do go, String text) {
      this.go = go;
      this.text = text;
    }
  }

  // ---- 一轮 ----

  public final RomAdapt adapt;
  /** 引擎可以往里补（到了桌面以后才问得到桌面和输入法是谁） */
  public final Known known;
  private int tries, starts, killed;
  private long used;
  private Boot base;
  /** 这次开机刚留下的，看到五分钟时还可能撤 */
  private final List<Item> fresh = new ArrayList<>();
  /** 一起试变差了，要拆开单独试的 */
  private final List<Item> alone = new ArrayList<>();
  /** 上次怎么样，给人看 */
  private String last = "";
  /** 这次开机已经算过一次了，在接着看 */
  private boolean watching;
  /** 这次开机带着的里面，有不该停的，已经撤了 */
  private boolean undone;
  private Step end;
  /** 这次开机以前，上一次里崩过的 */
  private Set<String> prior = new HashSet<>();

  public RomTrial(RomAdapt a, Known k) {
    adapt = a;
    known = k;
    a.again();
    a.drop("还没试出结果");
    a.asked = true;
    a.mine = true;
    a.checked();
    a.seen.clear();
    a.run = Run.RUNNING;
    a.result = "";
    a.told = false;
    a.boots.clear();
    sync();
  }

  private void sync() {
    adapt.tries = tries;
    adapt.starts = starts;
    adapt.usedMs = used;
  }

  /** 这就要开一次了；先把 {@link #adapt} 存好再开。返回这次要带的 */
  public synchronized List<Item> boot() {
    starts++;
    watching = undone = false;
    fresh.clear();
    prior = new HashSet<>(adapt.seen);
    sync();
    return adapt.both();
  }

  /** 虚拟机又开着过了这么久 */
  public synchronized void spent(long ms) {
    used += Math.max(0, ms);
    sync();
  }

  public synchronized boolean late() {
    return used >= TOTAL_MS;
  }

  /** 已经结束了；没有是 null */
  public synchronized Step over() {
    return end;
  }

  private Step again(String text) {
    if (starts >= STARTS) return finish(base != null && base.desk ? Run.USABLE : Run.PAUSED, "一共开了 " + starts + " 次机，停下了");
    if (used + ROOM_MS > TOTAL_MS) return finish(base != null && base.desk ? Run.USABLE : Run.PAUSED, "快到 " + TOTAL_MS / 60_000 + " 分钟了，不再开");
    return new Step(Do.AGAIN, text);
  }

  private Step finish(Run r, String text) {
    if (end != null) return end;
    adapt.drop("还没试出结果");
    adapt.run = r;
    adapt.result = text;
    sync();
    return end = new Step(Do.END, text);
  }

  /** 虚拟机留着给用户用了：从这时起 /data 是他的，不能再自动试。中途停下、没成的都不算，还可以重来 */
  public synchronized void handOver() {
    adapt.mine = false;
  }

  /** 到桌面以后才问得到桌面、输入法是谁，哪些是用户装的：先前按名字没认出来的，这时撤回来 */
  private void recheck() {
    for (Item i : adapt.both()) {
      boolean own = known.own.contains(i.act.pkg());
      if (!i.act.kind.equals(Act.STOP) || i.byUser || !own && !guarded(i.act.pkg(), i.act.cls(), known.keep())) continue;
      adapt.state(i, State.HINT, own ? "撤掉了：是你自己装的应用" : "撤掉了：是桌面、输入法这类不能停的");
      fresh.remove(i);
      base.owed++;
      undone = true;
    }
  }

  private static final String NO_LOG = "没收到系统日志";

  /**
   * 看完了一次开机（到桌面以后看了 {@link #WATCH_MS}，或者没开成）：正在试的留还是撤，再定接下来做什么。算一次。
   */
  public synchronized Step judge(Boot b) {
    if (end != null) return end;
    mark(b, known);
    tries++;
    killed = 0;
    adapt.broke = 0;
    sync();
    List<Item> group = adapt.trying();
    StringBuilder why = new StringBuilder();
    boolean worse = false, far = base == null || b.desk && !base.desk || b.desk == base.desk && b.stage > base.stage;
    // 「没再出现」要看得到日志、看够了时间才能说
    String blind = !b.read() ? NO_LOG : b.desk && b.watched < WATCH_MS ? "没看够时间" : null;
    if (!group.isEmpty() && compare(base, b, why) < 0) {
      worse = true;
      alone.clear();
      if (group.size() == 1) adapt.state(group.get(0), State.NO, "带着它变差了（" + why + "）");
      else {
        alone.addAll(group);
        for (Item i : group) adapt.state(i, State.HINT, "和别的一起试变差了，没单独试过");
      }
    } else {
      if (far || b.read()) base = b;
      for (Item i : adapt.on()) if (adapt.fromStart(i.act)) proof(i, b, blind == null);
      for (Item i : group) {
        if (b.still(i.act)) adapt.state(i, State.NO, "停了以后还是一样");
        else if (blind != null && !far) adapt.state(i, State.HINT, blind + "，看不出有没有用");
        else {
          adapt.state(i, State.ON, blind == null ? "" : "带着它走得更远了，" + blind + "，还不能算有效");
          if (i.state != State.ON) continue;  // 用户刚关掉
          i.proof = blind == null ? 1 : 0;
          fresh.add(i);
        }
      }
    }
    String gone = group.isEmpty() || worse ? "" : blind != null ? "，" + blind : healed(group);
    recheck();
    last = (b.desk ? "到了桌面" : "停在「" + b.at + "」") + (worse ? "，变差了（" + why + "）" : "") + gone;
    adapt.boot(last);
    Step s = next(b, worse);
    if (s != null) return s;
    if (!base.desk) return finish(Run.FAILED, failed(base));
    if (worse) return finish(Run.USABLE, "能开到桌面。最后试的那一样没有好处，已经撤掉，关机再开一次就是撤掉以后的样子");
    if (b.died) return finish(Run.USABLE, "到过桌面，后来虚拟机自己停了");
    watching = true;
    return new Step(Do.WATCH, "到桌面了，再看几分钟");
  }

  /** 到桌面满 {@link #LAST_MS}，或者看的中间虚拟机停了 */
  public synchronized Step settle(Boot b) {
    if (end != null) return end;
    mark(b, known);
    boolean back = false;
    recheck();
    for (Item i : fresh) {
      if (b.still(i.act)) adapt.state(i, State.NO, "停了以后过一阵还是一样");
      else if (b.died || b.read() && base.read() && b.sysDied > base.sysDied) {
        adapt.state(i, State.NO, "到桌面以后系统又停过，不知道是不是它，先撤掉");
        back = true;
      } else if (i.proof == 0) proof(i, b, b.read() && b.watched >= WATCH_MS);
    }
    fresh.clear();
    if (!b.died) {
      Step s = next(b, false);
      if (s != null) return s;
    }
    List<String> bad = bad(b);
    if (undone) bad.add("停过不该停的（桌面、输入法、你自己装的）");
    else if (back && bad.isEmpty()) bad.add("系统又停过");
    if (!bad.isEmpty())
      return finish(Run.USABLE, "能用，还有 " + bad.size() + " 处问题：" + String.join("；", bad.subList(0, Math.min(3, bad.size()))) + (back || undone ? "。刚才改的撤掉了，关机再开一次生效" : ""));
    if (!b.read()) return finish(Run.USABLE, "能开到桌面，" + NO_LOG + "，看不出有没有东西反复崩");
    if (b.watched < LAST_MS) return finish(Run.USABLE, "能开到桌面，只看了" + (b.watched < 60_000 ? "不到 1" : " " + b.watched / 60_000) + " 分钟，时间到了，还没看到大问题");
    return finish(Run.GOOD, "能用了，到桌面以后看了 " + LAST_MS / 60_000 + " 分钟没有大问题");
  }

  /** 还有没有要试的。没有、次数用完了是 null */
  private Step next(Boot b, boolean worse) {
    Map<Act, String> l = new LinkedHashMap<>();
    if (worse && !alone.isEmpty()) {
      Item i = alone.remove(0);
      l.put(i.act, i.why);
    } else {
      for (Map.Entry<Act, String> e : (worse ? picks(base, Collections.emptySet(), known) : picks(b, prior, known)).entrySet()) if (adapt.free(e.getKey())) l.put(e.getKey(), e.getValue());
    }
    if (!worse && b.read()) remember(adapt, b);
    if (tries >= MAX) {
      for (Map.Entry<Act, String> e : l.entrySet()) if (adapt.free(e.getKey())) adapt.put(e.getKey(), State.HINT, e.getValue());  // 来不及试了，留给用户
      return null;
    }
    Set<String> pkgs = new HashSet<>();
    List<String> say = new ArrayList<>();
    for (Map.Entry<Act, String> e : l.entrySet()) {
      if (say.size() >= GROUP || !adapt.free(e.getKey()) || !pkgs.add(e.getKey().pkg())) continue;
      adapt.put(e.getKey(), State.TRYING, e.getValue());
      say.add(e.getKey().title());
    }
    return say.isEmpty() ? null : again("这次先" + String.join("、", say));
  }

  /** 崩一次就看得见的：系统界面、电话、桌面、输入法、占着桌面位置的引导 */
  static boolean core(String proc, Known k) {
    return k.home.contains(base(proc)) || k.guide.contains(base(proc)) || proc.matches("system_server|com\\.android\\.(systemui|phone|launcher\\w*)(:.*)?");
  }

  /** 离「好了」还差什么 */
  private List<String> bad(Boot b) {
    List<String> l = new ArrayList<>();
    if (b.died) l.add("虚拟机自己停了");
    if (b.sysDied > 0) l.add("系统服务重来过 " + b.sysDied + " 次");
    for (Crash c : b.crashes) {
      if (c.machine != null || c.system) continue;
      if (!core(c.proc, known) && c.n < 3 || adapt.justStopped(c.proc)) continue;  // 到桌面以后停好了：那些回是停它以前的
      l.add((c.guide ? "开机引导 " : "") + c.proc + " 崩了 " + c.n + " 次" + (c.guide && c.n > 1 ? "，卡在引导里（在" + SKIP_AT + "跳过）" : ""));
    }
    if (!b.machines().isEmpty()) l.add("虚拟机的缺口：" + b.machines());
    for (Map.Entry<String, Long> e : b.waits.entrySet()) if (base.read() && !base.waits.containsKey(e.getKey())) l.add("反复等 " + name(e.getKey()) + "，" + e.getValue() / 1000 + " 秒");
    return l;
  }

  /** 刚试的几样，症状还在不在 */
  private static String healed(List<Item> group) {
    int n = 0;
    for (Item i : group) if (i.state == State.NO) n++;
    return n == 0 ? "，原来那处崩溃没再出现" : n == group.size() ? "，原来那处崩溃还在" : "，原来的崩溃有的还在";
  }

  /** 还有没有别的办法：单子上有没试过的，不能说都试过了 */
  private String can(Boot b) {
    if (adapt.all().isEmpty()) return b.read() ? "没有看到 App 能自己改的" : NO_LOG + "，看不出 App 能改什么";
    int left = 0;
    for (Item i : adapt.all()) if (i.state == State.HINT) left++;
    return left == 0 ? "能自己改的都试过了" : (tries >= MAX ? "次数用完了，" : "") + "还有 " + left + " 处没试，在「App 自己改的地方」";
  }

  private String failed(Boot b) {
    String m = b.machines();
    return "没开到桌面，停在「" + b.at + "」。" + (m.isEmpty() ? "" : "这是虚拟机的缺口（" + m + "），不是你的包坏了，换设置没有用。") + can(b) + (b.evidence.isEmpty() ? "" : "。关键的一句：" + b.evidence);
  }

  /** 这次开机不算数，原样再开：怪的是别的（SELinux 严格），或者系统自己要重启一次 */
  public synchronized Step redo(String why) {
    if (end != null) return end;
    last = why;
    adapt.boot("不算，" + why);
    return again(why + "。这次不算，再开一次");
  }

  /** 虚拟机被手机关掉了 */
  public synchronized Step broken() {
    if (end != null) return end;
    last = "被手机关掉了，不算";
    adapt.boot("不算，被手机关掉了");
    if (++killed >= BROKEN) {
      adapt.broke = killed;
      return finish(Run.PAUSED, "连着 " + killed + " 次被手机关掉，停下了。关掉别的 App 腾出内存再接着试");
    }
    return again("虚拟机被手机关掉了，不算这个系统的错");
  }

  /** 用户停的、手机太热这些：停在这儿，以后可以重新来一轮，到过桌面也一样。能用的那几条留着 */
  public synchronized Step stop(String why) {
    return end != null ? end : finish(Run.PAUSED, why + "，没有试完" + (base != null && base.desk ? "。到过桌面" : ""));
  }

  /** 开不下去、再开只会更糟的（数据分区坏了、系统要清空数据） */
  public synchronized Step fail(String why) {
    return end != null ? end : finish(Run.FAILED, why);
  }

  /** 两次开机之间：AGAIN = 可以开了。hotMs、awayMs = 已经为这两样等了多久 */
  public synchronized Step between(Phone p, long hotMs, long awayMs) {
    if (end != null) return end;
    String why = mustStop(p);
    if (why != null) return stop(why);
    if (!p.front) return awayMs >= AWAY_MS ? stop("App 在后台太久") : new Step(Do.WAIT, "App 在后台，回来以后接着试");
    if (p.hot >= HOT) return hotMs >= COOL_MS ? stop("手机一直没凉下来") : new Step(Do.WAIT, "手机有点热，凉一会儿再开下一次");
    return new Step(Do.AGAIN, "");
  }

  // ---- 给人看 ----

  /** 第几次。算数的 */
  public synchronized int round() {
    return Math.min(MAX, watching ? tries : tries + 1);
  }

  public synchronized String progress() {
    return "第 " + round() + " 次，最多 " + MAX + " 次 · 已用 " + used / 60_000 + " 分钟";
  }

  /** 上次怎么样；第一次是空串。已经到桌面、在接着看时说的是这一次的 */
  public synchronized String last() {
    return watching ? "" : last;
  }

  /** 这次改什么 */
  public synchronized String doing() {
    if (watching) return "到桌面了，再看几分钟";
    List<String> l = new ArrayList<>();
    for (Item i : adapt.trying()) l.add(i.act.title());
    return l.isEmpty() ? last.isEmpty() ? "先原样开一次，看它自己怎么样" : "和上次一样，再开一次" : "先" + String.join("、", l);
  }

  /** 上面两句连成一句，日志和通知用；第一次是空串 */
  public synchronized String about() {
    String a = last();
    return watching ? doing() : a.isEmpty() ? "" : "上次：" + a + " → 这次" + doing();
  }
}
