package com.xycs.vmbench;

import android.content.SharedPreferences;
import android.os.PowerManager;
import android.os.SystemClock;
import com.xycs.vmbench.rom.RomTrial;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.IntSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 空闲时给虚拟机里的应用提前编译，第一次打开不再解释着跑。
 *
 * <p>厂商系统为了开机快带着 {@code androidboot.skip_dex2oat=1}：第一次开机不编译，以后也没人补；系统自己的后台编译要充电、息屏又空闲很久，
 * 虚拟机里等不到。没有使用记录的应用，系统只做校验（verify），一行机器码也没有。这里等到了桌面、手停了一会儿就编，不用等充电，
 * 一次一个：桌面、系统界面、设置、输入法先来，再按打开过的次数。
 *
 * <p>一碰屏幕就停：先把 dex2oat 冻住（SIGSTOP，{@link #STEP_SEC} 秒看一眼），一分钟里又停手了接着编，不然取消，让出内存，下次从头编。
 * 系统等它结束的办法（{@code waitid} 不带 WSTOPPED、对 pidfd 的 poll）看不见它被冻住；它自己和 artd 都是 570 秒算超时，所以一个最多 {@link #limitSec} 秒。
 *
 * <p>怎么编：先用 {@code speed-profile}，有使用记录就只编启动和常用的那部分（还带一份类的快照），真机上一个 1.4–8.7 秒、2–94 MB。
 * 没有使用记录时系统自己退成 {@code verify}，等于没编，所以常用的、有图标的再用 {@code speed} 全编一次；代码特别大的不全编，等它有使用记录。
 *
 * <p>哪些没编过以系统说的为准（{@code art dump}），不靠自己的记录：恢复出厂、恢复快照以后记录会比系统新，厂商系统自己编过的也不会再编。记录只管：
 * 编不过的不再试（到应用或系统更新为止）、占了多少地方、上次都编好时装着哪些应用。/data 换掉的时候（恢复出厂、恢复快照）
 * 由 {@link VmStore#adaptData} 删掉，复制一台不带过去。
 *
 * <p>安卓 13 及以前的编译停不下来，编的时候还占着装应用的锁：不做。安全模式照 v183 以前的规矩（{@link Pace#SAFE}）。
 *
 * <p>和引擎、时间打交道的都在 {@link Io}，测试里换成假的。一次开机一个，自己一条线程（{@link #run}）。
 */
public final class AppCompile {
  public static final String TITLE = "应用编译";
  static final String TAG = TITLE + "：";
  /** 开关，默认开 */
  static final String PREF = "appCompile";
  /** 记录，在这台自己的目录里 */
  static final String FILE = "appcompile.txt";

  interface Io {
    /**
     * 以 root 跑一段脚本。跑的时候常常问 want：{@link #HOLD} 就在脚本的目录里放一个叫 hold 的空文件，{@link #GO} 就拿掉，
     * {@link #STOP} 就放一个叫 stop 的，由脚本自己收尾
     */
    GuestShell.Res run(String script, long ms, IntSupplier want) throws IOException;

    /** 上一次 {@link #run} 里，从手指按下到放好 hold 最慢多少毫秒；没按过是 -1 */
    long lag();

    /** 还是这次开机，也没在关机、重启 */
    boolean alive();

    long now();

    long wall();

    /** 等这么久；{@link #wake} 或者虚拟机停了会提前回来 */
    void nap(long ms) throws InterruptedException;

    void wake();

    /** 到桌面多久了（毫秒） */
    long desk();

    /** 多久没碰虚拟机的画面了（毫秒）；0 = 正按着，没碰过是很大的数 */
    long quiet();

    /** 虚拟机在放声音：看视频、听歌的时候不碰屏幕，也算有人用 */
    boolean playing();

    /** 现在不能打扰虚拟机的原因（测试、快照、复制、关机……）；null = 可以 */
    String busy();

    Phone phone();

    /** 再用 need MB 内存行不行（{@link MemFlow#crowded}）；null = 行。running = 已经在编，只看过没过线 */
    String crowded(int need, boolean running);

    Pace pace();

    /** 虚拟机用了百分之多少 CPU；不知道是 -1 */
    int cpu();

    boolean auto();

    void note(String s);

    void changed();
  }

  /** 接着编、先冻住、取消 */
  static final int GO = 0, HOLD = 1, STOP = 2;

  /** 手机现在怎样 */
  static final class Phone {
    /** back = App 在后台（息屏也算）；low = 系统自己说内存低了，tight = 有点紧（只有安全模式看） */
    boolean plugged = true, saver, low, tight, back;
    /** 电量，不知道是 -1；热到第几级（{@link PowerManager} 的）；电池多少度（0.1 度） */
    int level = -1, hot, temp;
    /** 手机还剩多少 MB 存储；内存可用多少、少到多少算很紧。不知道是 -1 */
    long freeMb = -1, avail = -1, urgent;
  }

  /** 多积极 */
  static final class Pace {
    /** 到桌面多久才开始；多久没碰才算闲着；冻住以后多久没碰就接着编 */
    final long settle, quiet, resume;
    /** 一定要插着电；没有使用记录的也全编；碰了先冻住，不马上取消 */
    final boolean plug, full, freeze;
    /** dex2oat 用几条线：在前台、在后台 */
    final int threads, threadsBack;

    private Pace(long settle, long quiet, long resume, boolean fast, int threads, int threadsBack) {
      this.settle = settle;
      this.quiet = quiet;
      this.resume = resume;
      plug = !fast;
      full = freeze = fast;
      this.threads = threads;
      this.threadsBack = threadsBack;
    }

    /**
     * 平常。停下只要零点几秒，猜错了（刚停手又碰）没什么代价，所以等得短；到桌面的头一分钟系统自己最忙。
     * 线多：人停手的空当短，同样多的活早点干完，能在一个空当里编完的就多，也少占一会儿内存
     */
    static final Pace FAST = new Pace(60_000, 20_000, 10_000, true, 4, 2);
    /** 安全模式：v183 以前的规矩 */
    static final Pace SAFE = new Pace(180_000, 120_000, 120_000, false, 2, 2);
  }

  /** 为什么停着。界面照这个选字，不看 {@link View#line} */
  public enum Why { NONE, OFF, VM, OLD, SOON, TEST, USED, SOUND, CHARGE, BATTERY, SAVER, HOT, RAM, AWAY, SPACE, VM_BUSY, VM_RAM, VM_SPACE, SYSTEM, TROUBLE }

  private static final class Hold {
    final Why why;
    final String say;

    Hold(Why why, String say) {
      this.why = why;
      this.say = say;
    }
  }

  public enum State {
    /** 自动关着，或者没开机 */
    OFF,
    /** 有要编的，在等合适的时候（原因在 {@link View#why}） */
    WAIT,
    /** 正在看哪些没编过 */
    LOOK,
    RUN,
    /** 没有要编的了 */
    DONE,
    /** 这次开机不再做了：连着失败 */
    STOPPED
  }

  /** 给界面看的一份，拿到就不变 */
  public static final class View {
    public final State state;
    public final Why why;
    /** 一句话：正在干什么、为什么停着。写进摘要用，界面不显示 */
    public final String line;
    /** 这一轮做了几个、一共几个；都是 0 = 还没看过 */
    public final int done, total;
    /** 这个系统上一共编好了几个 */
    public final int made;
    /** 正在编的包名；没有是 null */
    public final String now;
    public final boolean auto;
    /** 编不过、跳过了的：包名和原因 */
    public final List<String> failed;

    View(State state, Why why, String line, int done, int total, int made, String now, boolean auto, List<String> failed) {
      this.state = state;
      this.why = why;
      this.line = line;
      this.done = done;
      this.total = total;
      this.made = made;
      this.now = now;
      this.auto = auto;
      this.failed = failed;
    }
  }

  // ---- 门槛 ----

  /** 虚拟机自己用到这么多就不算闲（只在停了一会儿以后看，不然量到的是我们自己） */
  static final int CPU_BUSY = 40;
  private static final long CPU_AFTER = 15_000;
  /** 一口气编这么久就歇一下：CPU 只有停着的时候才量得准，也让手机散散热 */
  static final long SPELL = 300_000, REST = 20_000;
  /** 热过以后至少凉这么久：不然会贴着热的那条线一停一编。电池到这个温度（0.1 度）也算热：有的手机发热等级报得很晚 */
  static final long COOL = 300_000;
  static final int WARM = 420;
  /** 能中途取消的头一个版本（安卓 14） */
  static final int CAN_CANCEL = 34;
  /** 手机存储至少剩这么多 MB；没插电时至少要这么多电。编一轮十来分钟约 1%–2% 的电（按三四瓦算的，没量过），30% 以下留给人用，一加自己补编译也是这条线 */
  static final long PHONE_FREE = 2048;
  static final int LEVEL = 30;
  /** 还不知道应用多大的时候，按一个中等的估 dex2oat 要多少内存（MB） */
  static final int NEED = 400;
  /** 虚拟机的可用内存编着时低过 memStop 就取消，冻着时低过 memHeld 就取消（人在用，冻着的也占地方）；/data 至少剩这么多（MB） */
  int memStop = 300, memHeld = 500, dataFree = 1536;
  /**
   * 编出来的最多占多少（MB）：全编的用到 FULL_MB 就不再加，一共到 ALL_MB 就停。备份、快照里也有它们，不能没有边。
   * 一个应用全编预计超过 ONE_MB 就不全编：时间和地方都跟着代码的大小走，打开时用到的只有一小块
   */
  static final int FULL_MB = 2048, ALL_MB = 3072, ONE_MB = 450;
  /** 全编出来约是代码的几倍（机器码两倍多，加上解开的那份）。没量过 */
  static final int GROW = 3;
  /** 一个应用最多编这么久（秒），冻着的不算 */
  int limitSec = 480;
  /** 冻住最多多久（秒）：再久就取消，它占着的内存给人用 */
  int heldSec = 60;
  /** 脚本多久看一眼（秒）；sh 的 read 不会等的时候改用 sleep，慢一点 */
  static final String STEP_SEC = "0.05";
  String slowSec = "0.5";
  /** 连着这么多个没编成就不编了 */
  static final int FAILS = 3;
  /** 不超过这么多个就一个一个问编成什么样；再多，把全部应用查一遍反而快 */
  static final int FEW = 20;
  /** 被人打断这么多次，就先编别的 */
  static final int CUTS = 3;
  private static final String LOOKING = "正在看哪些应用没编过", RUNNING = "正在编译 ";
  /** 内存不够、存储不够以后隔多久再看 */
  private static final long LOW_MEM = 120_000, LOW_DISK = 600_000;
  /** 都编好以后隔多久从头看一遍；用过以后隔多久看一眼有没有新装的；只做了校验的隔多久再试一次 */
  static final long AGAIN = 6 * 3600_000L, NEWS = 120_000, VERIFY_AGAIN = 20 * 3600_000L;
  static final String PROFILE = "speed-profile", FULL = "speed";

  static String meminfo = "/proc/meminfo", data = "/data", tmp = "/dev", proc = "/proc", profiles = "/data/misc/profiles";
  /** 应用目录所在的分区，看哪些应用自己带着 odex */
  static String[] parts = {"/system", "/system_ext", "/product", "/data"};

  // ---- 记录 ----

  /** 一个应用编的结果 */
  static final class Rec {
    /** 编了；本来就不用编；没编成；没有代码 */
    static final String OK = "ok", SAME = "same", FAIL = "fail", NONE = "none";
    String ver = "", kind = OK, filter = "", why = "";
    long ms, bytes, wall;
  }

  /** 存在这台目录里的。只在 {@link AppCompile} 的锁里改 */
  static final class Book {
    /** 系统和 ART 的版本：变了就全部重来 */
    String sys = "";
    final Map<String, Rec> apps = new LinkedHashMap<>();
    /** 上次都编好时装着哪些（{@link #sign}）、什么时候从头看的：没变就不用再问系统一遍 */
    String sign = "";
    long signAt;
    /** 最近几次开机：{什么时候, 没编过就启动几次, 一共看到几次启动}，新的在后 */
    final List<long[]> boots = new ArrayList<>();

    static Book load(File f) {
      Book b = new Book();
      try {
        for (String l : new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).split("\n")) {
          String[] x = l.split("\t", -1);
          if (x[0].equals("sys") && x.length > 1) b.sys = x[1];
          else if (x[0].equals("all") && x.length > 2) {
            b.signAt = Long.parseLong(x[2]);
            b.sign = x[1];
          } else if (x[0].equals("boot") && x.length > 3) b.boots.add(new long[] {Long.parseLong(x[1]), Long.parseLong(x[2]), Long.parseLong(x[3])});
          else if (x[0].equals("app") && x.length > 8) {
            Rec r = new Rec();
            r.ver = x[2];
            r.kind = x[3];
            r.filter = x[4];
            r.ms = Long.parseLong(x[5]);
            r.bytes = Long.parseLong(x[6]);
            r.wall = Long.parseLong(x[7]);
            r.why = x[8];
            b.apps.put(x[1], r);
          }
        }
      } catch (IOException | RuntimeException e) {  // 没有、坏了：当没编过，最多再问系统一遍
        return b;
      }
      return b;
    }

    void save(File f) {
      StringBuilder s = new StringBuilder("sys\t" + flat(sys) + "\n");
      if (!sign.isEmpty()) s.append("all\t").append(sign).append('\t').append(signAt).append('\n');
      for (long[] b : boots) s.append("boot\t").append(b[0]).append('\t').append(b[1]).append('\t').append(b[2]).append('\n');
      for (Map.Entry<String, Rec> e : apps.entrySet()) {
        Rec r = e.getValue();
        s.append("app\t").append(e.getKey()).append('\t').append(flat(r.ver)).append('\t').append(r.kind).append('\t').append(flat(r.filter)).append('\t')
            .append(r.ms).append('\t').append(r.bytes).append('\t').append(r.wall).append('\t').append(flat(r.why)).append('\n');
      }
      File t = new File(f.getPath() + ".tmp");
      try (FileOutputStream o = new FileOutputStream(t)) {
        o.write(s.toString().getBytes(StandardCharsets.UTF_8));
      } catch (IOException e) {  // 存不了只是下次再问一遍
        t.delete();
        return;
      }
      if (!t.renameTo(f)) t.delete();
    }

    private static String flat(String s) {
      return s.replaceAll("[\\t\\r\\n]+", " ");
    }

    /** 编出来的一共占多少 MB；卸载了的已经不在这里 */
    long mb() {
      long n = 0;
      for (Rec r : apps.values()) n += r.bytes;
      return n >> 20;
    }

    /** 编好了几个；只做了校验的没有机器码，不算 */
    int made() {
      int n = 0;
      for (Rec r : apps.values()) if (r.kind.equals(Rec.OK) && !r.filter.equals("verify")) n++;
      return n;
    }

    int count(String kind) {
      int n = 0;
      for (Rec r : apps.values()) if (r.kind.equals(kind)) n++;
      return n;
    }
  }

  // ---- 看哪些没编过 ----

  /** 系统说的：没编过、只校验过、编过 */
  static final int RAW = 0, VERIFIED = 1, GOOD = 2;

  static final class App {
    String name, path = "", ver = "", how = PROFILE;
    int rank = GOOD, order;
    /** 打开过几次（系统记的）；有使用记录 */
    int used;
    boolean known, prof;

    String dir() {
      int i = path.lastIndexOf('/');
      return i > 0 ? path.substring(0, i) : path;
    }
  }

  /** 看一遍的结果 */
  static final class Look {
    int sdk;
    String sys = "", id = "", home = "", ime = "";
    final Map<String, App> apps = new LinkedHashMap<>();
    final Set<String> icons = new HashSet<>();
    /** 应用启动时系统记的行（只有 OPPO、一加、realme 的系统有） */
    final List<String> starts = new ArrayList<>();
    /** 旁边有 odex 或者 vdex 的应用目录 */
    final Set<String> oats = new HashSet<>();
    /** 系统肯说每个应用编成什么样 */
    boolean told;

    /** 应用 → 版本 */
    Map<String, String> vers() {
      Map<String, String> m = new java.util.TreeMap<>();
      for (App a : apps.values()) m.put(a.name, a.ver);
      return m;
    }
  }

  /** 是不是同一份 /data、装着哪些应用、各是什么版本，缩成一小段 */
  private static String sign(String id, Map<String, String> vers) {
    java.util.zip.CRC32 c = new java.util.zip.CRC32();
    c.update(id.getBytes(StandardCharsets.UTF_8));
    for (Map.Entry<String, String> e : vers.entrySet()) c.update((e.getKey() + ' ' + e.getValue() + '\n').getBytes(StandardCharsets.UTF_8));
    return vers.size() + "-" + Long.toHexString(c.getValue());
  }

  /** 只看装着哪些应用、这次开机的启动记录：几百毫秒的事，不惊动 ART */
  static String newsScript() {
    return HEAD + "echo \"==end\"";
  }

  /** id 是这份 /data 的编号：在虚拟机自己的设置里恢复出厂，我们的记录删不到，它会变 */
  private static final String HEAD = "echo \"==sdk\"; getprop ro.build.version.sdk\necho \"==sys\"; getprop ro.build.fingerprint; getprop ro.build.date.utc; cmd package list packages --apex-only --show-versioncode 2>/dev/null | grep '[.]android[.]art '\n"
      + "echo \"==id\"; settings get secure android_id 2>/dev/null\n"
      + "echo \"==pkg\"; cmd package list packages -e -f --show-versioncode 2>/dev/null\n"
      + "echo \"==start\"; logcat -d -s Quality:I 2>/dev/null | grep -F 'Odex status' | tail -n 400\n";

  /**
   * 列应用、有图标的、桌面、输入法、打开过几次、有没有使用记录、每个应用编成什么样、这次开机的启动记录。段与段之间用 == 隔开；哪一段没有就空着。
   * 包和版本：停用了的不列。only 不为空 = 只问这几个编成什么样（新装的、更新了的），不把全部应用查一遍（主力机上那要 12 秒）。
   */
  static String lookScript(java.util.Collection<String> only) {
    StringBuilder oat = new StringBuilder(), art = new StringBuilder();
    for (String p : parts) oat.append(' ').append(p).append("/*app/*/oat/*/*dex");
    if (only == null) art.append("if [ \"$(getprop ro.build.version.sdk)\" -ge " + CAN_CANCEL + " ]; then cmd package art dump 2>/dev/null; else dumpsys package dexopt 2>/dev/null; fi\n");
    else for (String p : only) art.append("cmd package art dump ").append(p).append(" 2>/dev/null\n");
    return HEAD
        + "echo \"==icon\"; cmd package query-activities --brief --components -a android.intent.action.MAIN -c android.intent.category.LAUNCHER 2>/dev/null\n"
        + "echo \"==home\"; cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME 2>/dev/null\n"
        + "echo \"==ime\"; settings get secure default_input_method 2>/dev/null\n"
        + "echo \"==use\"; dumpsys usagestats 2>/dev/null | grep -o 'package=[^ ]* .*appLaunchCount=[1-9][0-9]*' | sed 's/ .*=/ /' | sort -u\n"
        + "echo \"==prof\"; for f in " + profiles + "/cur/*/*/primary.prof " + profiles + "/ref/*/primary.prof; do [ -s \"$f\" ] && echo \"$f\"; done\n"
        + "echo \"==oat\"; ls -d" + oat + " 2>/dev/null\n"
        + "echo \"==art\"\n" + art + "echo \"==end\"";
  }

  private static final Pattern PKG = Pattern.compile("package:(.+)=([\\w.]+)\\s+versionCode:(\\d+).*"), STATUS = Pattern.compile("\\S+: \\[status=([^\\]]*)\\].*"),
      START = Pattern.compile(".*Odex status:(\\S*) filter:(\\S*) reason:.* location:(\\S+).*"), NAME = Pattern.compile("[A-Za-z][\\w]*(\\.[\\w]+)*"), USE = Pattern.compile("package=(\\S+) (\\d{1,9})");

  static Look parseLook(String out) throws IOException {
    Look k = new Look();
    String sec = "", pkg = null;
    boolean main = false, all = false;
    int files = 0;
    StringBuilder sys = new StringBuilder();
    for (String raw : out.split("\n")) {
      String l = raw.trim();
      if (l.startsWith("==")) {
        sec = l.substring(2);
        all |= sec.equals("end");
        continue;
      }
      if (l.isEmpty()) continue;
      Matcher m;
      switch (sec) {
        case "sdk":
          if (l.matches("\\d{1,3}")) k.sdk = Integer.parseInt(l);
          break;
        case "sys":
          sys.append(sys.length() > 0 ? "|" : "").append(l);
          break;
        case "pkg":
          if ((m = PKG.matcher(l)).matches()) {
            App a = new App();
            a.name = m.group(2);
            a.path = m.group(1);
            a.ver = m.group(3) + "@" + a.path;
            k.apps.put(a.name, a);
          }
          break;
        case "id":
          k.id = l;
          break;
        case "icon":
          if (l.indexOf('/') > 0) k.icons.add(l.substring(0, l.indexOf('/')));
          break;
        case "home":
          if (l.matches("[\\w.]+/\\S+")) k.home = l.substring(0, l.indexOf('/'));
          break;
        case "ime":
          if (l.matches("[\\w.]+/\\S+")) k.ime = l.substring(0, l.indexOf('/'));
          break;
        case "use":  // 今天、这周、这个月、今年各说一遍，取最多的
          if ((m = USE.matcher(l)).matches() && k.apps.containsKey(m.group(1))) {
            App a = k.apps.get(m.group(1));
            a.used = Math.max(a.used, Integer.parseInt(m.group(2)));
          }
          break;
        case "prof":
          String[] d = l.split("/");
          if (d.length > 2 && k.apps.containsKey(d[d.length - 2])) k.apps.get(d[d.length - 2]).prof = true;
          break;
        case "start":
          if (START.matcher(l).matches()) k.starts.add(l);
          break;
        case "oat":
          if (l.indexOf("/oat/") > 0) k.oats.add(l.substring(0, l.indexOf("/oat/")));
          break;
        case "art":
          if (l.startsWith("path:")) files++;
          if (l.startsWith("[") && l.endsWith("]") && NAME.matcher(l.substring(1, l.length() - 1)).matches()) {
            pkg = l.substring(1, l.length() - 1);
            main = true;
            files = 0;
          } else if (l.startsWith("known secondary dex files")) {
            main = false;  // 应用自己另外下载的代码，不算在它头上
          } else if (main && (m = STATUS.matcher(l)).matches()) {
            App a = k.apps.get(pkg);
            k.told = true;
            // 只看主 APK、主指令集：拆出来的包里可能没有代码，用不着的指令集系统也不编，算进来就永远编不完
            if (a == null || files > 1 || k.sdk >= CAN_CANCEL && !l.contains("[primary-abi]")) break;
            int r = rank(m.group(1));
            a.rank = a.known ? Math.min(a.rank, r) : r;
            a.known = true;
          }
          break;
        default:
      }
    }
    k.sys = sys.toString();
    if (!all || k.sdk == 0 || k.apps.isEmpty()) throw new IOException("问不到虚拟机里装了哪些应用");
    return k;
  }

  private static int rank(String filter) {
    if (filter.startsWith("speed") || filter.startsWith("everything") || filter.startsWith("space")) return GOOD;
    return filter.equals("verify") || filter.startsWith("assume-verified") || filter.equals("quicken") ? VERIFIED : RAW;
  }

  /** 常用的：包名最后几节里有这些词的，排在别的应用前面；先后就是这里的先后 */
  private static final String[] COMMON = {"calendar", "weather", "clock", "alarm", "calculator", "contacts", "dialer", "incallui", "mms", "messaging",
      "gallery", "photos", "camera", "filemanager", "documentsui", "note", "browser", "chrome", "market", "vending", "music"};

  /** 第一次打开就要等的系统界面：授权的框、装应用、选文件、分享 */
  private static final String[] DIALOG = {"permissioncontroller", "packageinstaller", "documentsui", "intentresolver"};
  /** 打开过的排在这一档；到 ICON 为止的值得全编；再往后是没图标的 */
  static final int USED = 10, ICON = 60, REST_OF = 70;

  /** 桌面、系统界面、设置、输入法、系统的框；打开过的（按次数）；常用的；这次开机没编过就启动过的；有图标的；别的 */
  static int order(App a, Look k, Set<String> cold) {
    if (a.name.equals(k.home)) return 0;
    if (a.name.equals("com.android.systemui")) return 1;
    if (a.name.equals("com.android.settings")) return 2;
    if (a.name.equals(k.ime)) return 3;
    String n = a.name.toLowerCase(Locale.ROOT);
    for (String d : DIALOG) if (n.endsWith(d)) return 4;
    if (a.used > 0) return USED;
    boolean icon = k.icons.contains(a.name);
    if (icon) for (int i = 0; i < COMMON.length; i++) if (n.contains(COMMON[i])) return 20 + i;
    return cold.contains(a.path) ? 50 : icon ? ICON : REST_OF;
  }

  /** 先看哪一档，再看打开过几次，一样时没编过的在只校验过的前面；都一样照系统列的先后 */
  static int compare(App x, App y) {
    int c = Integer.compare(x.order, y.order);
    if (c == 0) c = Integer.compare(y.used, x.used);
    return c != 0 ? c : Integer.compare(x.rank, y.rank);
  }

  // ---- 编一个 ----

  /**
   * 编一个应用。先看内存和存储，不够就不动。编的时候每 {@link #STEP_SEC} 秒看一眼：有 hold 就把 dex2oat 冻住（sh 自己的 kill，不起进程），
   * 没了就放开；有 stop、内存不够、冻太久、编太久就让系统取消。room = 全编还能用多少 MB。
   *
   * <p>只冻编这个应用的：人在用的时候可能正好在装应用，那也是 dex2oat，冻了就装不上。认命令行里的 {@code --zip-location=}；没找到（还没起来、正在编它用的库）就直接取消。
   * 一开始就有别的 dex2oat 在跑（系统自己在编、在装应用）就不凑热闹；顺便叫它继续一下，脚本上次没收好尾的话不会一直冻着。
   *
   * <p>要多少内存：装着运行时和系统的那些约 200，加上代码的一倍（只编一部分）或三倍（全编，没写出去以前都在内存里；两个 dex 以上又超过 20 MB 的 dex2oat 自己会用文件垫着，
   * 所以封顶 900）。是估的，真的用了多少记在 peak 里。
   *
   * <p>{@code pm.dexopt.shared}：厂商的开机脚本见到 skip_dex2oat=1 会把它设成 skip。这个值是给「别的应用也要用的代码」当编译方式的，skip 不是编译方式，
   * 系统会报「Failed to parse compiler filter」。换成 verify；每次开机厂商脚本会再设一遍。
   */
  String compileScript(App a, int threads, long room) {
    boolean full = a.how.equals(FULL), safe = io.pace().plug;
    // 安全模式的几个数也是 v183 以前的
    int low = safe ? 400 : memStop, disk = safe ? 1024 : dataFree;
    String need = safe ? "1000" : "$((N + " + low + "))", want = safe ? "1024" : "$((" + disk + " + e))";
    // 时间都是开机以来的百分之几秒
    return "D=" + GuestShell.sq(GuestShell.raw(a.dir())) + "\n"
        + "cs() { read -r n u <" + "/proc/uptime; n=${n%.*}${n#*.}; }\n"
        + "mem() { while read -r k v u; do if [ \"$k\" = MemAvailable: ]; then m=$((v / 1024)); break; fi; done <" + meminfo + "; }\n"
        + "all() { pidof dex2oat64 dex2oat32 dex2oat 2>/dev/null; }\n"
        + "mine() { P=; for p in $(all); do grep -qaF -e \"--zip-location=$D/\" " + proc + "/$p/cmdline 2>/dev/null && P=\"$P $p\"; done; }\n"
        + "live() { for p in $P; do is $p && return 0; done; return 1; } 2>/dev/null\n"
        + "is() { v=; read -r v <" + proc + "/$1/comm; case $v in dex2oat*) return 0;; esac; return 1; }\n"
        + "sig() { o=; for p in $P; do is $p && kill -$1 $p && o=1; done; } 2>/dev/null\n"
        + "top() { for p in $P; do while read -r k v u; do if [ \"$k\" = VmHWM: ]; then [ $((v / 1024)) -gt $h ] && h=$((v / 1024)); break; fi; done <" + proc + "/$p/status; done; } 2>/dev/null\n"
        + "O=$(all); [ -n \"$O\" ] && { kill -CONT $O 2>/dev/null; echo other=1; exit 0; }\n"
        + "X=$(for f in \"$D\"/*.apk; do unzip -l \"$f\" 'classes*.dex' 2>/dev/null; done | awk '/[.]dex$/ {s += $1} END {print int(s / 1048576)}'); X=${X:-0}\n"
        + "e=$((X * " + (full ? GROW : 1) + ")); N=$((200 + e)); [ $N -gt 900 ] && N=900\n"
        + "m=99999; mem; echo \"mem=$m\"; echo \"need=" + need + "\"\n"
        + "set -- $(stat -f -c '%a %S' " + data + " 2>/dev/null) 0 4096; f=$(($1 / (1048576 / $2))); echo \"free=$f\"; echo \"want=" + want + "\"\n"
        + (full ? "if [ $e -gt " + ONE_MB + " ] || [ $e -gt " + Math.max(0, room) + " ]; then echo \"big=$e\"; exit 0; fi\n" : "")
        + "[ \"$m\" -ge " + need + " ] && [ \"$f\" -ge " + want + " ] || exit 0\n"
        + "[ \"$(getprop pm.dexopt.shared)\" = skip ] && setprop pm.dexopt.shared verify\n"
        + "t=$(getprop dalvik.vm.background-dex2oat-threads); [ -z \"$t\" ] && setprop dalvik.vm.background-dex2oat-threads " + threads + "\n"
        // 等的时候不起进程：对一根谁也不写的管子 read -t。不会 -t 的 sh 马上返回，那就用 sleep
        + "F=" + tmp + "/.vmapps$$; q=; rm -f $F; mkfifo -m 600 $F 2>/dev/null && exec 3<>$F && { (read -r -t 0.01 _ <&3) 2>/dev/null; [ $? -gt 128 ] && q=1; }; rm -f $F\n"
        + "zz() { if [ -n \"$q\" ]; then read -r -t " + STEP_SEC + " _ <&3; else sleep " + slowSec + "; fi; }\n"
        + "cmd package compile -v -p PRIORITY_BACKGROUND -m " + a.how + " " + a.name + " >log 2>&1 & c=$!\n"
        // b 开始，z 一共冻了多久，y 从什么时候冻着，w 为什么停，x 取消了没有，i 第几圈，h 内存最多，j 冻过几次，g 冻住花了多久
        + "cs; b=$n; s=$n; z=0; y=; w=; W=; x=; i=0; h=0; j=0; g=0; P=\n"
        + "while kill -0 $c 2>/dev/null; do\n"
        + "  cs; i=$((i + 1))\n"
        + "  if [ -z \"$w\" ]; then\n"
        + "    if [ -f stop ]; then w=stop\n"
        + "    elif [ -f hold ]; then\n"
        + "      if [ -z \"$y\" ]; then\n"
        + "        y=$n; sig STOP; [ -z \"$o\" ] && { mine; sig STOP; }\n"
        + "        if [ -n \"$o\" ]; then cs; j=$((j + 1)); [ $((n - y)) -gt $g ] && g=$((n - y)); else w=stop; fi\n"
        + "      elif [ $((n - y)) -ge " + heldSec * 100 + " ]; then w=stop; fi\n"
        + "    elif [ -n \"$y\" ]; then z=$((z + n - y)); y=; sig CONT; fi\n"
        + "    if [ -z \"$w\" ] && [ $((i % 8)) = 0 ]; then mem; if [ \"$m\" -lt " + low + " ]; then w=mem; elif [ -n \"$y\" ] && [ \"$m\" -lt " + memHeld + " ]; then w=stop; fi; fi\n"
        // 系统和 dex2oat 自己的 570 秒连冻着的也算：快到了就先取消，是人打断的不怪它
        + "    if [ -z \"$w\" ] && [ -z \"$y\" ]; then if [ $((n - b - z)) -ge " + limitSec * 100 + " ]; then w=time; elif [ $z -gt 0 ] && [ $((n - b)) -ge " + (limitSec + 60) * 100 + " ]; then w=stop; fi; fi\n"
        + "  fi\n"
        + "  if [ -n \"$w\" ]; then\n"
        + "    [ -z \"$W\" ] && W=$n\n"
        + "    if [ -z \"$x\" ]; then J=$(sed -n 's/.*art cancel \\([0-9a-f-]*\\).*/\\1/p' log | head -n 1); [ -n \"$J\" ] && cmd package art cancel $J 2>/dev/null | grep -q cancelled && x=1; fi\n"
        // 说了取消两秒还在：自己结束它
        + "    if [ $((n - W)) -ge 200 ] && [ $((n - s)) -ge 100 ]; then s=$n; mine; sig KILL; fi\n"
        + "  elif [ -z \"$y\" ] && [ $((n - s)) -ge 100 ]; then s=$n; live || mine; top; fi\n"
        + "  [ $((n - b)) -ge " + (limitSec + 90) * 100 + " ] && { w=stuck; kill $c; break; }\n"
        + "  zz\ndone\n"
        + "wait $c; echo \"rc=$?\"; echo \"stop=$w\"; [ -n \"$y\" ] && { cs; z=$((z + n - y)); sig CONT; }\n"
        + "echo \"held=$j\"; echo \"frozen=$((z * 10))\"; echo \"slow=$((g * 10))\"; echo \"peak=$h\"; echo \"dex=$X\"\n"
        + "[ -z \"$t\" ] && setprop dalvik.vm.background-dex2oat-threads ''\n"
        + "echo ==log; tail -c 100000 log";
  }

  /** LOST：脚本没跑起来、系统服务不在，不怪这个应用 */
  static final class Out {
    enum Kind { OK, SAME, NO_CODE, STOPPED, CANCELLED, LOW_MEM, LOW_DISK, FAILED, STUCK, LOST,
      /** 系统自己在编；全编太大，没编 */
      OTHER, BIG }

    Kind kind = Kind.FAILED;
    String filter = "", why = "";
    /** 虚拟机的可用内存、要多少才开始；/data 剩多少、要多少才开始（MB） */
    long bytes, mem = -1, need = -1, free = -1, want = -1;
    /** 冻过几次、一共多少毫秒、冻住最慢多少毫秒；dex2oat 最多用了多少内存、代码多大、全编预计多大（MB） */
    long held, frozen, slow, peak, dex, big;
    /** 开始编了：不是因为内存、存储不够一开始就没动 */
    boolean begun;
  }

  private static final Pattern RESULT = Pattern.compile(".*actualCompilerFilter=([\\w-]+), status=(\\w+),.*?sizeBytes=(\\d+).*");

  Out parseOut(String pkg, String s) {
    Out o = new Out();
    String stop = "", fin = "", err = "", sec = "", rc = "";
    boolean log = false, low = false, bare = false, done = false, gone = false, other = false;
    for (String raw : s.split("\n")) {
      String l = raw.trim();
      if (!log) {
        if (l.startsWith("mem=")) o.mem = num(l);
        else if (l.startsWith("need=")) o.need = num(l);
        else if (l.startsWith("free=")) o.free = num(l);
        else if (l.startsWith("want=")) o.want = num(l);
        else if (l.startsWith("held=")) o.held = num(l);
        else if (l.startsWith("frozen=")) o.frozen = num(l);
        else if (l.startsWith("slow=")) o.slow = num(l);
        else if (l.startsWith("peak=")) o.peak = num(l);
        else if (l.startsWith("dex=")) o.dex = num(l);
        else if (l.startsWith("big=")) o.big = num(l);
        else if (l.equals("other=1")) other = true;
        else if (l.startsWith("stop=")) stop = l.substring(5);
        else if (l.startsWith("rc=")) rc = l.substring(3);
        log = l.equals("==log");
        continue;
      }
      if (l.startsWith("[") && l.endsWith("]")) sec = l.substring(1, l.length() - 1);
      low |= l.contains("EXTENDED_SKIPPED_STORAGE_LOW");
      Matcher m = RESULT.matcher(l);
      if (m.matches()) {
        if (m.group(2).equals("PERFORMED")) {
          o.bytes += Long.parseLong(m.group(3));
          done = true;
        }
        if (sec.equals(pkg)) {
          if (o.filter.isEmpty()) o.filter = m.group(1);
          bare |= l.contains("EXTENDED_SKIPPED_NO_DEX_CODE");
        }
      } else if (l.startsWith("Final Status:")) fin = l.substring(13).trim();
      else if (l.equals("Success")) fin = "PERFORMED";
      else if (l.startsWith("Failure") || l.startsWith("Error") || l.contains("Exception")) {
        if (err.isEmpty()) err = l;
      } else if (l.startsWith("cmd: ")) {  // cmd 自己的话：找不到服务、说到一半系统服务没了
        gone = true;
        if (err.isEmpty()) err = l;
      }
    }
    if (rc.isEmpty()) {  // 没开始编
      o.kind = other ? Out.Kind.OTHER : o.big > 0 ? Out.Kind.BIG : o.mem >= 0 && o.mem < o.need ? Out.Kind.LOW_MEM : o.free >= 0 && o.free < o.want ? Out.Kind.LOW_DISK : Out.Kind.LOST;
      o.why = o.kind == Out.Kind.LOST ? "脚本没跑完" : "";
      return o;
    }
    o.begun = true;
    if (fin.equals("PERFORMED") || fin.equals("SKIPPED") && !low) {  // 说停的时候刚好编完，也算编成了
      o.kind = bare && !done ? Out.Kind.NO_CODE : fin.equals("PERFORMED") ? Out.Kind.OK : Out.Kind.SAME;
      return o;
    }
    if (low) o.kind = Out.Kind.LOW_DISK;
    else if (stop.equals("stop")) o.kind = Out.Kind.STOPPED;
    else if (stop.equals("mem")) o.kind = Out.Kind.LOW_MEM;
    else if (stop.equals("stuck")) o.kind = Out.Kind.STUCK;
    else if (gone && fin.isEmpty() && stop.isEmpty()) o.kind = Out.Kind.LOST;
    else if (stop.isEmpty() && fin.equals("CANCELLED")) o.kind = Out.Kind.CANCELLED;  // 厂商的系统自己也会取消
    o.why = stop.equals("time") || stop.equals("stuck") ? "编了 " + limitSec / 60 + " 分钟还没完" : !err.isEmpty() ? LogDigest.cut(err, 120)
        : fin.isEmpty() ? "系统没说结果（退出码 " + rc + "）" : "系统说没编成";
    return o;
  }

  private static long num(String l) {
    try {
      return Long.parseLong(l.substring(l.indexOf('=') + 1).trim());
    } catch (NumberFormatException e) {
      return -1;
    }
  }

  // ---- 这次开机 ----

  private final Io io;
  private final File file;
  private final Book book;
  /** 这台虚拟机的编号 */
  final String vm;

  private State state = State.WAIT;
  private Why why = Why.SOON;
  private String line = "";
  private boolean stopped, looked;
  private String now;
  private int done, total, fails, made;
  /** 上次编完（或取消）、上次从头看、上次看有没有新装的 */
  private long lastRun = Long.MIN_VALUE / 2, lookAt, newsAt;
  private Hold wait, full;
  private long waitUntil;
  /** 上次看到手机热的时刻；中间没歇过、连着编了多久 */
  private long hotAt = Long.MIN_VALUE / 2, spell;
  private int sdk;
  private List<App> queue = new ArrayList<>();
  /** 上次看过以后动过的：编完只核对它们 */
  private final Set<String> round = new LinkedHashSet<>();
  /** 上次看到的应用和版本 */
  private Map<String, String> vers = Collections.emptyMap();
  private String id = "";
  /** 这次开机里编成过的和什么时刻：再看一遍时系统还说没编过，就是编了没用，不再试 */
  private final Map<String, Long> fresh = new HashMap<>();
  /** 编到一半内存不够、被系统取消，停过几次；被人打断过几次 */
  private final Map<String, Integer> heavy = new HashMap<>(), cuts = new HashMap<>();
  /** 内存、存储不够它用的，到什么时候再试：大的编不了，不挡着后面小的 */
  private final Map<String, Long> lean = new HashMap<>();
  /** 这次开机里看到的启动（整行，去重）；{没编过的次数, 总次数}在 book.boots 最后一项 */
  private final Set<String> starts = new LinkedHashSet<>();
  private final long[] boot;
  /** 这次开机头一眼：没编过的有几个，其中自己带着 odex 或 vdex、系统却没用上的 */
  private int raw = -1;
  private final List<String> unused = new ArrayList<>();
  /** 这次开机的账：冻住几次、接着编的几次、从头来的几次；从按下到停住最慢多少毫秒；dex2oat 最多用了多少 MB、是谁 */
  private long holds, went, redo, slowest = -1, peak;
  private String peakBy = "";

  AppCompile(String vm, File dir, Io io) {
    this.vm = vm;
    this.io = io;
    file = new File(dir, FILE);
    book = Book.load(file);
    boot = new long[] {io.wall(), 0, 0};
  }

  private synchronized void stop(String say) {
    stopped = true;
    line = say;
    set(State.STOPPED, Why.TROUBLE);
  }

  private void set(State s, Why w) {
    state = s;
    why = w;
    io.changed();
  }

  /** 改了开关 */
  void poke() {
    io.wake();
  }

  /** 现在为什么不能编；null = 可以。编着的时候（running）也用它：不是 null 就取消，碰没碰屏幕另外看（{@link #one}） */
  private synchronized Hold hold(boolean running) {
    Pace c = io.pace();
    if (!io.alive()) return new Hold(Why.VM, "虚拟机停了");
    if (stopped) return new Hold(Why.TROUBLE, line);
    if (!io.auto()) return new Hold(Why.OFF, "开关关着");
    if (sdk > 0 && sdk < CAN_CANCEL) return new Hold(Why.OLD, "这个安卓版本编着的时候停不下来，不编");
    if (io.desk() < c.settle) return new Hold(Why.SOON, soon(c));
    String b = io.busy();
    if (b != null) return new Hold(Why.TEST, b);
    if (!running && io.quiet() < c.quiet) return new Hold(Why.USED, "你在用虚拟机，停手 " + c.quiet / 1000 + " 秒后接着编");
    if (io.playing()) return new Hold(Why.SOUND, "虚拟机在放声音");
    Phone p = io.phone();
    if (c.plug && !p.plugged) return new Hold(Why.CHARGE, "等手机充电");
    if (!p.plugged && p.back) return new Hold(Why.AWAY, "灵卓在后台，没在充电");  // 在后台一直占着处理器，手机的清理最爱挑这种
    if (!p.plugged && p.level >= 0 && p.level < LEVEL) return new Hold(Why.BATTERY, "电量低于 " + LEVEL + "%");
    if (p.saver) return new Hold(Why.SAVER, "手机开着省电模式");
    if (p.hot >= RomTrial.HOT || !c.plug && p.temp >= WARM) {
      hotAt = io.now();
      return new Hold(Why.HOT, "手机有点热，等它凉下来");
    }
    if (io.now() - hotAt < COOL) return new Hold(Why.HOT, "手机刚热过，再凉几分钟");
    if (c.plug && p.tight) return new Hold(Why.RAM, "手机内存紧张");
    // 手机紧不紧按「很紧」那条看，不按「有点紧」：16 GB 的主力机开着虚拟机平常就剩 1.2–2.4 GB，一直算有点紧，等于永远不编
    if (p.low || !c.plug && p.avail >= 0 && p.avail < p.urgent + (running ? 0 : NEED)) return new Hold(Why.RAM, "手机内存紧张");
    String r = c.plug ? null : io.crowded(running ? 0 : NEED, running);
    if (r != null) return new Hold(Why.RAM, r);
    if (p.freeMb >= 0 && p.freeMb < PHONE_FREE) return new Hold(Why.SPACE, "手机存储不到 " + PHONE_FREE / 1024 + " GB");
    if (running) return null;
    if (io.now() < waitUntil) return wait;
    if (io.now() - lastRun > CPU_AFTER && io.cpu() > CPU_BUSY) return new Hold(Why.VM_BUSY, "虚拟机正忙");
    return null;
  }

  private static String soon(Pace c) {
    return "到桌面满 " + c.settle / 60_000 + " 分钟再开始";
  }

  /** 停着的时候多久再看一眼 */
  private long nap(Hold h) {
    if (h.why == Why.OFF || h.why == Why.OLD || h.why == Why.TROUBLE) return 600_000;
    if (h.why == Why.USED) return Math.max(1_000, Math.min(20_000, io.pace().quiet - io.quiet()));
    return 20_000;
  }

  void run() throws InterruptedException {
    io.nap(Math.max(0, io.pace().settle - io.desk()));
    String said = "";
    while (io.alive()) {
      Hold h = hold(false);
      if (h != null) {
        synchronized (this) {
          State s = stopped ? State.STOPPED : h.why == Why.OFF || h.why == Why.VM ? State.OFF : looked && queue.isEmpty() && h.why != Why.OLD ? State.DONE : State.WAIT;
          if (!stopped) line = s == State.DONE ? doneLine() : h.say;
          if (s != state || why != h.why || !h.say.equals(said)) set(s, s == State.DONE ? Why.NONE : h.why);
          if (made > 0 && s == State.WAIT && !h.say.equals(said)) {
            io.note(TAG + "先停下，" + h.say + "。这次开机编了 " + made + " 个，还剩 " + queue.size() + " 个");
            made = 0;
          }
        }
        said = h.say;
        spell = 0;
        io.nap(nap(h));
        continue;
      }
      said = "";
      if (!looked) {
        if (round.isEmpty() || round.size() > FEW) first();
        else look(new ArrayList<>(round));
        continue;  // 看的那一阵里人可能又碰了，条件重新看
      }
      App a;
      boolean none;
      synchronized (this) {
        none = queue.isEmpty();
        a = next();
      }
      if (a == null && !none) continue;  // 哪个都放不下，next 里说过等多久了
      if (none) {
        finish();
        if (io.now() - lookAt >= AGAIN) look(null);
        else if (io.pace().full && io.now() - newsAt >= NEWS && io.now() - io.quiet() > newsAt) news();
        else io.nap(NEWS);
        continue;
      }
      if (spell > SPELL) {
        spell = 0;
        io.nap(REST);
        continue;  // 歇过了，条件重新看
      }
      one(a);
      if (!looked) io.nap(5_000);
    }
    synchronized (this) {
      now = null;
      line = "虚拟机关了";
      set(State.OFF, Why.VM);
    }
  }

  /** 排在最前、又放得下的。一个也放不下就等，是 null */
  private App next() {
    long end = Long.MAX_VALUE;
    for (App a : queue) {
      long t = lean.getOrDefault(a.name, 0L);
      if (t <= io.now()) return a;
      end = Math.min(end, t);
    }
    if (!queue.isEmpty()) holdFor(end - io.now(), full.why, full.say);
    return null;
  }

  /** 没有要编的了 */
  private synchronized void finish() {
    line = doneLine();
    if (made > 0) io.note(TAG + line + "。这次编了 " + made + " 个");
    made = 0;
    set(State.DONE, Why.NONE);
  }

  private String doneLine() {
    int bad = book.count(Rec.FAIL);
    return bad == 0 ? "应用都编好了" : "编好了，有 " + bad + " 个没编成，跳过了";
  }

  /** 这次开机头一次：上次都编好了、系统没更新、应用没变，就不从头看。隔了一天还是从头看：只校验过的可能有使用记录了 */
  private void first() throws InterruptedException {
    if (io.pace().full && !book.sign.isEmpty() && io.wall() >= book.signAt && io.wall() - book.signAt < VERIFY_AGAIN) {
      Look k = ask(newsScript());
      if (k == null) return;
      if (k.sys.equals(book.sys) && sign(k.id, k.vers()).equals(book.sign)) {
        synchronized (this) {
          sdk = k.sdk;
          vers = k.vers();
          id = k.id;
          cold(k);
          book.save(file);
          looked = true;
          lookAt = newsAt = io.now();
        }
        return;
      }
    }
    look(null);
  }

  /** 用过以后看一眼有没有新装的、更新了的，只把它们加进来 */
  private void news() throws InterruptedException {
    Look k = ask(newsScript());
    if (k == null) return;
    List<String> more = new ArrayList<>();
    synchronized (this) {
      newsAt = io.now();
      for (Map.Entry<String, String> e : k.vers().entrySet()) if (!e.getValue().equals(vers.get(e.getKey()))) more.add(e.getKey());
      if (more.isEmpty()) return;  // 没有新的；卸载了的等下次从头看时再算
    }
    look(more.size() > FEW ? null : more);
  }

  private void look(List<String> only) throws InterruptedException {
    Look k = ask(lookScript(only));
    if (k == null) return;
    synchronized (this) {
      take(k, only == null ? null : new HashSet<>(only));
      looked = true;
      round.clear();
      newsAt = io.now();
      if (only == null) lookAt = newsAt;
    }
  }

  /** 问系统；问不出来是 null，已经说过、等过了 */
  private Look ask(String script) throws InterruptedException {
    synchronized (this) {
      line = LOOKING;
      set(State.LOOK, Why.NONE);
    }
    try {
      Look k = parseLook(io.run(script, 120_000, () -> io.alive() ? GO : STOP).outText());
      fails = 0;
      return k;
    } catch (IOException e) {
      if (!io.alive()) return null;
      synchronized (this) {
        holdFor(LOW_MEM, Why.SYSTEM, "没看成：" + e.getMessage());
        looked = false;
        if (++fails >= FAILS) stop("看不了虚拟机里的应用：" + e.getMessage());
      }
      io.nap(LOW_MEM);
      return null;
    }
  }

  private void holdFor(long ms, Why w, String say) {
    waitUntil = io.now() + ms;
    wait = new Hold(w, say);
    if (!stopped) line = say;
  }

  /** 按系统说的和以前的记录排出要编的。only 不为空 = 只把这几个加进来 */
  private void take(Look k, Set<String> only) {
    sdk = k.sdk;
    Map<String, String> was = vers;
    vers = k.vers();
    // 就在这一会儿里又装的：没问过它，留着下次当新的
    if (only != null) vers.entrySet().removeIf(e -> !only.contains(e.getKey()) && !e.getValue().equals(was.get(e.getKey())));
    id = k.id;
    if (!k.sys.equals(book.sys)) {
      if (!book.apps.isEmpty()) io.note(TAG + "系统更新过，以前的记录作废，重新编");
      book.apps.clear();
      book.sys = k.sys;
    }
    book.sign = "";  // 都编好了才写（seal）
    book.apps.keySet().retainAll(k.apps.keySet());
    Set<String> cold = cold(k);
    boolean full = io.pace().full;
    List<App> q = new ArrayList<>();
    if (only != null) for (App a : queue) if (!only.contains(a.name) && k.apps.containsKey(a.name)) q.add(a);
    int no = 0;
    for (App a : k.apps.values()) {
      if (only != null && !only.contains(a.name)) continue;
      Rec r = book.apps.get(a.name);
      if (r != null && !r.ver.equals(a.ver)) {
        book.apps.remove(a.name);
        fresh.remove(a.name);
        r = null;
      }
      a.order = order(a, k, cold);
      if (k.told && !a.known || a.name.equals("android")) continue;  // 系统没提它：没有代码（主题、资源包）
      if (raw < 0 && k.told && a.rank == RAW && a.path.lastIndexOf('/') > 0) {
        no++;
        if (k.oats.contains(a.dir())) unused.add(a.name);
      }
      boolean did = r != null && (r.kind.equals(Rec.OK) || r.kind.equals(Rec.SAME));
      if (r != null && !did) continue;
      int rank = k.told ? a.rank : did ? GOOD : RAW;  // 系统不肯说：只好信自己的记录
      if (rank == GOOD || rank == RAW && did && r.kind.equals(Rec.SAME) && recent(a, r)) continue;
      if (did && (rank == RAW || r.filter.equals(FULL))) {
        if (fresh.containsKey(a.name)) {
          r.kind = Rec.FAIL;
          r.why = "编完了，系统仍说没编过";
          continue;
        }
        book.apps.remove(a.name);  // 恢复过出厂或者快照，或者系统自己换掉了
        r = null;
      }
      if (rank == VERIFIED) {
        if (a.order > ICON) continue;
        boolean tried = recent(a, did ? r : null);
        if (!full && tried) continue;
        if (tried && !r.why.isEmpty()) continue;  // 试过全编，代码太大、地方用满了：过一天再看有没有使用记录
        // 没有使用记录，只编一部分又会退成只校验：直接全编。有记录、刚试过还是只校验的也一样
        if (full && (!a.prof || tried)) a.how = FULL;
      }
      q.add(a);
    }
    if (raw < 0 && k.told && only == null) raw = no;
    Collections.sort(q, AppCompile::compare);
    queue = q;
    if (!q.isEmpty() && only == null) done = 0;
    total = done + q.size();
    if (q.isEmpty()) seal(only == null);
    book.save(file);
    if (!q.isEmpty()) {
      int n = 0;
      for (App a : q) if (a.rank == RAW) n++;
      io.note(TAG + (only == null ? "" : "有新装或者更新了的，") + "没编过的 " + n + " 个" + (q.size() > n ? "，只校验过的 " + (q.size() - n) + " 个" : ""));
    }
  }

  /** 这次开机里没编过就启动的是哪些（APK 的路径），次数记下来 */
  private Set<String> cold(Look k) {
    Set<String> cold = new HashSet<>();
    starts.addAll(k.starts);
    boot[1] = boot[2] = 0;
    for (String l : starts) {
      Matcher m = START.matcher(l);
      if (!m.matches()) continue;
      boot[2]++;
      if (!m.group(2).startsWith("run-from-apk")) continue;
      boot[1]++;
      cold.add(m.group(3));
    }
    if (boot[2] > 0 && !book.boots.contains(boot)) {
      book.boots.add(boot);
      while (book.boots.size() > 5) book.boots.remove(0);
    }
    return cold;
  }

  /** 都编好了：记下装着哪些，下次开机没变就不用从头看 */
  private void seal(boolean all) {
    book.sign = sign(id, vers);
    if (all || book.signAt == 0) book.signAt = io.wall();
  }

  /** 一天之内编过。这次开机的看 {@link #fresh}：手机的时钟可能往回调 */
  private boolean recent(App a, Rec r) {
    return r != null && (io.wall() >= r.wall && io.wall() - r.wall < VERIFY_AGAIN || fresh.containsKey(a.name) && io.now() - fresh.get(a.name) < VERIFY_AGAIN);
  }

  private void one(App a) throws InterruptedException {
    long t0 = io.now();
    Pace c = io.pace();
    long room;
    synchronized (this) {
      if (book.mb() >= ALL_MB) {
        io.note(TAG + "编出来的已经占了 " + book.mb() + " MB，不再加了，还有 " + queue.size() + " 个没编");
        queue.clear();
        total = done;
        seal(false);
        book.save(file);
        return;
      }
      now = a.name;
      line = RUNNING + a.name;
      room = FULL_MB - book.mb();
      set(State.RUN, Why.NONE);
    }
    Out o;
    long[] next = {t0 + 1000};
    int[] want = {GO};
    try {
      // 屏幕每次都看；别的要问手机的系统服务，一秒看一次
      GuestShell.Res r = io.run(compileScript(a, io.phone().back ? c.threadsBack : c.threads, room), (limitSec + 150) * 1000L, () -> {
        if (want[0] == STOP) return STOP;
        if (io.now() >= next[0]) {
          next[0] = io.now() + 1000;
          if (hold(true) != null) return want[0] = STOP;
        }
        boolean used = io.quiet() < (c.freeze ? c.resume : c.quiet);
        return want[0] = !used ? GO : c.freeze ? HOLD : STOP;
      });
      o = parseOut(a.name, r.outText());
    } catch (IOException e) {
      if (!io.alive()) return;
      o = new Out();
      // 等到了时限：脚本没了，系统那边可能还在编
      o.kind = io.now() - t0 >= (limitSec + 150) * 1000L ? Out.Kind.STUCK : Out.Kind.LOST;
      o.why = LogDigest.cut(String.valueOf(e.getMessage()), 120);
    }
    synchronized (this) {
      now = null;
      long ms = Math.max(0, io.now() - t0 - o.frozen);
      lastRun = io.now();
      spell += ms;
      bill(a, o);
      switch (o.kind) {
        case STOPPED:  // 不算失败，还排在最前面；老是被打断的先让别的来
          redo++;
          if (cuts.merge(a.name, 1, Integer::sum) >= CUTS && queue.size() > 1) {
            cuts.remove(a.name);
            queue.remove(a);
            queue.add(a);
          }
          return;
        case OTHER:
          holdFor(60_000, Why.SYSTEM, "系统自己在编译或者装应用，等它做完");
          return;
        case LOST:  // 不记在应用头上
          if (++fails >= FAILS) {
            stop("虚拟机里跑不了编译的命令，这次开机不再编了：" + o.why);
            io.note(TAG + line);
          } else {
            holdFor(LOW_MEM, Why.SYSTEM, "没跑起来：" + o.why);
          }
          return;
        case CANCELLED:
        case LOW_MEM:
          boolean sys = o.kind == Out.Kind.CANCELLED;
          if (o.begun && heavy.merge(a.name, 1, Integer::sum) >= 2) {
            o.why = sys ? "两次都被系统取消了" : "虚拟机内存不够，两次都编到一半停下";
            break;
          }
          if (!o.begun) {
            lean.put(a.name, io.now() + LOW_MEM);
            full = new Hold(Why.VM_RAM, "虚拟机内存不够（可用 " + o.mem + " MB，要 " + o.need + "）");
            return;
          }
          holdFor(LOW_MEM, sys ? Why.SYSTEM : Why.VM_RAM, sys ? "刚才被系统取消了，过一会儿再编" : "编到一半虚拟机内存不够了，过一会儿再编");
          return;
        case LOW_DISK:
          lean.put(a.name, io.now() + LOW_DISK);
          full = new Hold(Why.VM_SPACE, "虚拟机存储不够" + (o.free >= 0 ? "（剩 " + o.free + " MB）" : ""));
          return;
        default:
      }
      Rec was = book.apps.get(a.name), r = new Rec();
      r.ver = a.ver;
      r.wall = io.wall();
      r.ms = ms + (was == null ? 0 : was.ms);
      r.filter = o.filter;
      boolean bad = o.kind == Out.Kind.FAILED || o.kind == Out.Kind.STUCK || o.kind == Out.Kind.LOW_MEM || o.kind == Out.Kind.CANCELLED, again = false;
      if (bad) {
        r.kind = Rec.FAIL;
        r.why = o.why;
        r.bytes = was == null ? 0 : was.bytes;
        fails++;
        io.note(TAG + a.name + " 没编成，以后跳过：" + o.why);
      } else if (o.kind == Out.Kind.BIG) {
        fails = 0;
        r.filter = "verify";
        r.bytes = was == null ? 0 : was.bytes;
        r.why = "全编预计要 " + o.big + " MB，等有使用记录";
        io.note(TAG + a.name + " 不全编：" + r.why);
      } else {
        fails = 0;
        r.kind = o.kind == Out.Kind.NO_CODE ? Rec.NONE : o.kind == Out.Kind.SAME ? Rec.SAME : Rec.OK;
        r.bytes = o.bytes > 0 || was == null ? o.bytes : was.bytes;
        fresh.put(a.name, io.now());
        again = c.full && a.how.equals(PROFILE) && o.filter.equals("verify") && !r.kind.equals(Rec.NONE) && a.order <= ICON;
        if (r.kind.equals(Rec.OK) && !again) {
          made++;
          io.note(TAG + a.name + "，" + kind(r.filter) + String.format(Locale.ROOT, "，%.1f 秒，%.1f MB", ms / 1000.0, r.bytes / 1048576.0)
              + (o.dex > 0 ? "，代码 " + o.dex + " MB" : "") + (o.peak > 0 ? "，用内存 " + o.peak + " MB" : "") + (o.held > 0 ? "，中间停过 " + o.held + " 次" : ""));
        }
      }
      if (again) {  // 没有使用记录，等于没编：接着全编
        a.how = FULL;
      } else {
        queue.remove(a);
        cuts.remove(a.name);
        round.add(a.name);
        done++;
      }
      book.apps.put(a.name, r);
      if (o.kind == Out.Kind.STUCK) stop(a.name + " 一直没编完，这次开机不再编了");  // 它可能还在跑，别再加一个
      else if (fails >= FAILS) stop("连着 " + FAILS + " 个没编成，这次开机不再编了：" + o.why);
      if (stopped) io.note(TAG + line);
      else if (queue.isEmpty()) looked = false;  // 最后再看一遍，核对是不是真编成了
      book.save(file);
      io.changed();
    }
  }

  /** 停下来要多久、接没接上、用了多少内存 */
  private void bill(App a, Out o) {
    if (o.held > 0) {
      holds += o.held;
      if (o.kind == Out.Kind.OK || o.kind == Out.Kind.SAME) went += o.held;
      else went += o.held - 1;
      long l = io.lag();
      slowest = Math.max(slowest, o.slow + Math.max(0, l) + Math.round(Double.parseDouble(STEP_SEC) * 1000));
    }
    if (o.peak > peak) {
      peak = o.peak;
      peakBy = a.name;
    }
  }

  private static String kind(String filter) {
    return filter.equals("verify") ? "只校验（还没有使用记录）" : filter.isEmpty() ? "编好了" : filter.equals(PROFILE) ? "常用的部分编好了" : filter.equals(FULL) ? "全部编好了" : filter;
  }

  synchronized View view() {
    return new View(state, why, line(state, line), done, total, book.made(), now, io.auto(), failed(book));
  }

  private String line(State s, String l) {
    if (s == State.WAIT && l.isEmpty()) l = soon(io.pace());
    if (s == State.WAIT) return l + (looked && !queue.isEmpty() ? "，还剩 " + queue.size() + " 个" : "");
    return s == State.RUN && total > 0 ? l + "（" + Math.min(done + 1, total) + "/" + total + "）" : l;
  }

  private static List<String> failed(Book b) {
    List<String> l = new ArrayList<>();
    for (Map.Entry<String, Rec> e : b.apps.entrySet()) if (e.getValue().kind.equals(Rec.FAIL)) l.add(e.getKey() + "：" + e.getValue().why);
    return l;
  }

  // ---- 诊断摘要 ----

  static String section(Book b, String status, int left, Set<String> starts) {
    if (b.apps.isEmpty() && b.boots.isEmpty() && status == null) return "";
    StringBuilder s = new StringBuilder("==" + TITLE + "==\n");
    if (status != null) s.append(status).append('\n');
    int part = 0, all = 0, check = 0;
    long ms = 0;
    String slow = null;
    long most = 0;
    for (Map.Entry<String, Rec> e : b.apps.entrySet()) {
      Rec r = e.getValue();
      ms += r.ms;
      if (r.kind.equals(Rec.OK)) {
        if (r.filter.equals("verify")) check++;
        else if (r.filter.equals(FULL)) all++;
        else part++;
      }
      if (r.ms > most) {
        most = r.ms;
        slow = e.getKey();
      }
    }
    s.append("这个系统上我们编了 ").append(part + all + check).append(" 个（常用部分 ").append(part).append("，全部 ").append(all).append("，只校验 ").append(check).append("），共 ").append(ms / 1000)
        .append(" 秒，").append(b.mb()).append(" MB（最多 ").append(ALL_MB).append("）").append(slow == null ? "" : "；最久 " + slow + " " + most / 1000 + " 秒").append("；还剩 ").append(left < 0 ? "?" : "" + left).append(" 个\n");
    List<String> f = failed(b);
    if (!f.isEmpty()) s.append("没编成 ").append(f.size()).append(" 个：").append(LogDigest.cut(String.join("；", f), 240)).append('\n');
    if (b.boots.isEmpty()) {
      s.append("没编过就启动的次数：这个系统的日志里不写，或者还没看\n");
    } else {
      s.append("没编过就启动（次数 / 看到的启动）：");
      for (int i = b.boots.size() - 1; i >= 0; i--) {
        long[] x = b.boots.get(i);
        s.append(i == b.boots.size() - 1 ? "最近一次 " : "，再前 ").append(x[1]).append('/').append(x[2]);
      }
      s.append('\n');
      Map<String, Integer> n = new LinkedHashMap<>();
      for (String l : starts) {
        Matcher m = START.matcher(l);
        if (m.matches() && m.group(2).startsWith("run-from-apk")) n.merge(m.group(3).replaceAll(".*/", ""), 1, Integer::sum);
      }
      if (!n.isEmpty()) s.append(LogDigest.cut(n.toString(), 240)).append('\n');
    }
    return s.toString();
  }

  synchronized String report() {
    String how = io.auto() ? "开着；" : "关着；";
    if (raw >= 0) how = "开机后头一眼：没编过的 " + raw + " 个，其中自己带着 odex 或 vdex、系统却没用上的 " + unused.size() + " 个"
        + (unused.isEmpty() ? "" : "：" + LogDigest.cut(String.join("、", unused), 200)) + "\n" + how;  // 放前面：摘要太长时从尾上砍
    String bill = (holds == 0 ? "" : "；编着的时候碰到屏幕停过 " + holds + " 次（接着编完 " + went + "），从按下到停住最慢 " + slowest + " 毫秒") + (redo == 0 ? "" : "；没编完就取消 " + redo + " 次")
        + (peak == 0 ? "" : "；最多用内存 " + peak + " MB（" + peakBy + "）");
    return section(book, how + line(state, line) + bill, looked ? queue.size() : -1, starts);
  }

  // ---- 引擎这边 ----

  /** 到桌面了：起一条线程。自己试的、实验室和自检开的机不做 */
  static AppCompile booted(VmEngine e, VmConfig c) {
    Object ses = e.guestSession();
    if (ses == null || c == null) return null;
    AppCompile a = new AppCompile(c.id, c.dir, new Live(e, ses));
    Thread t = new Thread(() -> {
      try {
        a.run();
      } catch (InterruptedException ignored) {
      }
    }, "vm-apps");
    t.setDaemon(true);
    t.setPriority(Thread.MIN_PRIORITY);
    t.start();
    return a;
  }

  /** 正在编、而且开着的就是这台；别的情况是 null */
  private static AppCompile of(VmEngine e, VmConfig c) {
    AppCompile a = e.apps;
    return a != null && c != null && a.vm.equals(c.id) && a.io.alive() ? a : null;
  }

  static boolean auto(SharedPreferences p) {
    return p.getBoolean(PREF, true);
  }

  /** 界面：这台现在怎样。没开机时只有以前的结果。会读文件，别在界面线程调 */
  public static View view(VmEngine e, VmConfig c) {
    AppCompile a = of(e, c);
    if (a != null) return a.view();
    Book b = c == null ? new Book() : Book.load(new File(c.dir, FILE));
    return new View(State.OFF, Why.VM, "没开机", 0, 0, b.made(), null, auto(e.store.prefs()), failed(b));
  }

  public static boolean isAuto(VmEngine e) {
    return auto(e.store.prefs());
  }

  /** 界面：开关，对所有虚拟机 */
  public static void setAuto(VmEngine e, boolean on) {
    e.store.prefs().edit().putBoolean(PREF, on).apply();
    AppCompile a = e.apps;
    if (a != null) a.poke();
  }

  /** 诊断摘要里的一段；没有可写的是空串 */
  static String section(VmEngine e, VmConfig c) {
    AppCompile a = e.apps;
    if (a != null && a.vm.equals(c.id)) return a.report();
    return section(Book.load(new File(c.dir, FILE)), null, -1, Collections.emptySet());
  }

  /** 把 hold、stop 放进脚本的目录：手指按下的那条线程和 200 毫秒一次的那条都会来 */
  static final class Mark {
    private final File hold, stop;
    private int now = GO;
    /** 按下到放好最慢多少毫秒 */
    long lag = -1;

    Mark(File hold, File stop) {
      this.hold = hold;
      this.stop = stop;
    }

    /** ago = 手指按下多久了，不是因为按下是 -1 */
    synchronized void set(int want, long ago) throws IOException {
      if (now == want || now == STOP) return;
      if (want == GO) hold.delete();
      else new FileOutputStream(want == HOLD ? hold : stop).close();
      if (want == HOLD && ago >= 0) lag = Math.max(lag, ago);
      now = want;
    }

    synchronized int now() {
      return now;
    }
  }

  private static final class Live implements Io {
    private final VmEngine e;
    private final Object ses;
    private final Pace pace;
    private boolean woken;
    private volatile long lag = -1;
    /** 上次看的时候一共响过多久；-1 = 还没看过。最近一次发现又响了的时刻 */
    private long heard = -1, heardAt = Long.MIN_VALUE / 2;

    Live(VmEngine e, Object ses) {
      this.e = e;
      this.ses = ses;
      pace = e.bootMode() == 1 ? Pace.FAST : Pace.SAFE;
    }

    @Override
    public GuestShell.Res run(String script, long ms, IntSupplier want) throws IOException {
      PowerManager.WakeLock wl = e.workLock(ms);
      Thread w = null;
      lag = -1;
      try (GuestShell.Task t = e.guest.open()) {
        Mark m = new Mark(t.file("hold"), t.file("stop"));
        boolean[] over = {false};
        if (pace.freeze) {  // 手指一按下就放 hold，不等下面 200 毫秒一次的那一眼
          w = new Thread(() -> {
            for (int n = SlideWatch.downs(); !over[0]; ) {
              try {
                int k = SlideWatch.awaitDown(n, 1_000);
                if (k == n) continue;
                n = k;
                if (!over[0]) m.set(HOLD, now() - SlideWatch.downAt());
                lag = m.lag;
              } catch (InterruptedException | IOException x) {  // 放不了：下一眼再放
                if (x instanceof InterruptedException) return;
              }
            }
          }, "vm-apps-touch");
          w.setDaemon(true);
          w.setPriority(Thread.NORM_PRIORITY);  // 不然跟着建它的那条，最低
          w.start();
        }
        try {
          return t.exec(script, ms, () -> {
            int k = want.getAsInt();
            m.set(k, k == HOLD && SlideWatch.quiet(now()) == 0 ? now() - SlideWatch.downAt() : -1);
            lag = m.lag;
          });
        } finally {
          over[0] = true;
          if (w != null) w.interrupt();
        }
      } finally {
        VmEngine.unlock(wl);
      }
    }

    @Override
    public long lag() {
      return lag;
    }

    @Override
    public boolean alive() {
      return e.guestSession() == ses;
    }

    @Override
    public long now() {
      return SystemClock.elapsedRealtime();
    }

    @Override
    public long wall() {
      return System.currentTimeMillis();
    }

    @Override
    public synchronized void nap(long ms) throws InterruptedException {
      for (long end = now() + ms, left; !woken && (left = end - now()) > 0 && alive(); ) wait(Math.min(left, 10_000));
      woken = false;
    }

    @Override
    public synchronized void wake() {
      woken = true;
      notifyAll();
    }

    @Override
    public long desk() {
      return e.bootedFor();
    }

    @Override
    public long quiet() {
      return SlideWatch.quiet(now());
    }

    @Override
    public boolean playing() {
      VmSound.Stats s = VmSound.current();
      long h = s == null ? 0 : s.heard;  // 只算真有声的：有的应用一直放静音
      if (heard >= 0 && h != heard) heardAt = now();
      heard = h;
      return now() - heardAt < 30_000;
    }

    @Override
    public String busy() {
      String b = e.memBusy();
      return b != null ? b : e.measuring() ? "正在测试" : e.downloading ? "正在下载" : null;
    }

    @Override
    public Phone phone() {
      Phone p = new Phone();
      try {
        PowerManager pm = e.store.ctx.getSystemService(PowerManager.class);
        if (pm != null && android.os.Build.VERSION.SDK_INT >= 29) p.hot = pm.getCurrentThermalStatus();
        if (pm != null) p.saver = pm.isPowerSaveMode();
        GuestDefaults.Battery b = PhoneSync.read(e.store.ctx);
        p.plugged = b != null && b.plugged != 0;
        p.level = b == null ? -1 : b.level;
        p.temp = b == null ? 0 : b.temp;
        MemGive.Phone m = MemGive.Phone.now(e.store.ctx, PhoneMem.availMb(new File("/proc")));
        p.low = m.low;
        p.back = m.back;
        p.avail = m.avail;
        p.urgent = MemGive.Gate.urgent(m);
        p.tight = m.low || m.avail < MemGive.Gate.tight(m);
        p.freeMb = e.store.ctx.getFilesDir().getUsableSpace() >> 20;
      } catch (RuntimeException x) {  // 问不出来：当内存紧张，不做
        p.low = true;
      }
      return p;
    }

    @Override
    public String crowded(int need, boolean running) {
      return e.memFlow.crowded(need, running);
    }

    @Override
    public Pace pace() {
      return pace;
    }

    @Override
    public int cpu() {
      return e.cpuPct;
    }

    @Override
    public boolean auto() {
      return AppCompile.auto(e.store.prefs());
    }

    @Override
    public void note(String s) {
      e.note(s);
    }

    @Override
    public void changed() {
      e.changed();
    }
  }
}
