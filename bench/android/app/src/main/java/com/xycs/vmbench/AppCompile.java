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
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 给虚拟机里没编过的应用补编译。
 *
 * <p>厂商系统为了开机快带着 {@code androidboot.skip_dex2oat=1}：第一次开机不编译，以后也没人补，系统自己的后台编译要充电又空闲很久，
 * 虚拟机里几乎等不到。没编过的应用每次启动都直接从 APK 解释着跑。这里等到了桌面、手机在充电、没人碰、虚拟机也闲着，一次编一个；
 * 一碰屏幕就取消正在编的那个，过一会儿再接着。也能由用户点「优化应用」马上开始。
 *
 * <p>哪些没编过以系统说的为准（{@code art dump}），不靠自己的记录：恢复出厂、恢复快照以后记录会比系统新。记录只管三件事：
 * 编不过的不再试（到应用或系统更新为止）、没有使用记录只做了校验的过一天再试、给人看的数字。/data 换掉的时候（恢复出厂、恢复快照）
 * 由 {@link VmStore#adaptData} 删掉，复制一台不带过去。
 *
 * <p>安卓 13 及以前的编译停不下来，编的时候还占着装应用的锁：自动的不做，只在用户点了以后编。
 *
 * <p>用 {@code speed-profile}：有使用记录就编常用的那部分，没有就由系统自己退成 {@code verify}（只校验，不用再从 APK 里解开）。
 * {@code speed} 全编，占地方和内存没量过，不用。
 *
 * <p>和引擎、时间打交道的都在 {@link Io}，测试里换成假的。一次开机一个，自己一条线程（{@link #run}）。
 */
public final class AppCompile {
  public static final String TITLE = "应用编译";
  static final String TAG = TITLE + "：";
  /** 自动编译开着没有，默认开 */
  static final String PREF = "appCompile";
  /** 记录，在这台自己的目录里 */
  static final String FILE = "appcompile.txt";

  interface Io {
    /** 以 root 跑一段脚本。跑的时候常常问 stop：说停就在脚本的目录里放一个叫 stop 的空文件，由脚本自己收尾 */
    GuestShell.Res run(String script, long ms, BooleanSupplier stop) throws IOException;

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

    /** 虚拟机用了百分之多少 CPU；不知道是 -1 */
    int cpu();

    boolean auto();

    void note(String s);

    void changed();
  }

  /** 手机现在怎样 */
  static final class Phone {
    boolean plugged = true, saver, tight;
    /** 电量，不知道是 -1；热到第几级（{@link PowerManager} 的）；手机还剩多少 MB 存储，不知道是 -1 */
    int level = -1, hot;
    long freeMb = -1;
  }

  public enum State {
    /** 自动关着，也没人点 */
    OFF,
    /** 有要编的，在等合适的时候（{@link View#line} 里有原因） */
    WAIT,
    /** 正在看哪些没编过 */
    LOOK,
    RUN,
    PAUSED,
    /** 没有要编的了 */
    DONE,
    /** 这次开机不再自动做了：连着失败，或者用户取消了 */
    STOPPED
  }

  /** 给界面看的一份，拿到就不变 */
  public static final class View {
    public final State state;
    /** 一句话：正在干什么、为什么停着 */
    public final String line;
    /** 这一轮做了几个、一共几个；都是 0 = 还没看过 */
    public final int done, total;
    /** 正在编的包名；没有是 null */
    public final String now;
    /** 自动开着；这一轮是用户点的 */
    public final boolean auto, manual;
    public final boolean canStart, canPause, canResume, canCancel;
    /** 编不过、跳过了的：包名和原因 */
    public final List<String> failed;

    View(State state, String line, int done, int total, String now, boolean auto, boolean manual, boolean on, List<String> failed) {
      this.state = state;
      this.line = line;
      this.done = done;
      this.total = total;
      this.now = now;
      this.auto = auto;
      this.manual = manual;
      boolean going = state == State.RUN || state == State.LOOK || state == State.WAIT && manual;
      canStart = on && !going && state != State.PAUSED;
      canPause = on && going;
      canResume = on && state == State.PAUSED;
      canCancel = on && (going || state == State.PAUSED);
      this.failed = failed;
    }
  }

  // ---- 门槛 ----

  /** 到桌面满这么久才开始：开机后那一阵系统自己最忙，我们的诊断也在这段时间里 */
  static final long SETTLE = 180_000;
  /** 多久没碰才算闲着：自动的、用户点的 */
  static final long QUIET = 120_000, QUIET_MANUAL = 5_000;
  /** 虚拟机自己用到这么多就不算闲（只在自动的停了一会儿以后看，不然量到的是我们自己） */
  static final int CPU_BUSY = 40;
  private static final long CPU_AFTER = 15_000;
  /** 自动的一口气编这么久就歇一下：CPU 只有停着的时候才量得准，也让手机散散热 */
  static final long SPELL = 300_000, REST = 20_000;
  /** 热过以后至少凉这么久：不然会贴着热的那条线一停一编 */
  static final long COOL = 300_000;
  /** 开机后看哪些没编过之前，先等这么久没碰：系统要把每个应用都查一遍，查起来停不下 */
  static final long PEEK_QUIET = 30_000;
  /** 能中途取消的头一个版本（安卓 14） */
  static final int CAN_CANCEL = 34;
  /** 手机存储至少剩这么多 MB；用户点的时候没插电至少要这么多电 */
  static final long PHONE_FREE = 2048;
  static final int LEVEL = 15;
  /** 虚拟机的可用内存：开始前至少要有、编着的时候低过就取消（MB）；/data 至少剩这么多 MB */
  int memStart = 1000, memStop = 400, dataFree = 1024;
  /** 一个应用最多编这么久（秒） */
  int limitSec = 480;
  /** 编着的时候脚本隔多久看一眼（毫秒） */
  int stepMs = 500;
  /** 连着这么多个没编成就不编了 */
  static final int FAILS = 3;
  /** 内存不够、存储不够以后隔多久再看 */
  private static final String LOOKING = "正在看哪些应用没编过", RUNNING = "正在编译 ", PAUSED = "已暂停";
  private static final long LOW_MEM = 120_000, LOW_DISK = 600_000;
  /** 都编好以后隔多久再看一遍；只做了校验的隔多久再试一次 */
  static final long AGAIN = 6 * 3600_000L, VERIFY_AGAIN = 20 * 3600_000L;
  /** dex2oat 用几条线：自动、用户点的 */
  static final int THREADS = 2, THREADS_MANUAL = 4;

  static String meminfo = "/proc/meminfo", data = "/data";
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
    /** 最近几次开机：{什么时候, 没编过就启动几次, 一共看到几次启动}，新的在后 */
    final List<long[]> boots = new ArrayList<>();

    static Book load(File f) {
      Book b = new Book();
      try {
        for (String l : new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).split("\n")) {
          String[] x = l.split("\t", -1);
          if (x[0].equals("sys") && x.length > 1) b.sys = x[1];
          else if (x[0].equals("boot") && x.length > 3) b.boots.add(new long[] {Long.parseLong(x[1]), Long.parseLong(x[2]), Long.parseLong(x[3])});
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
    String name, path = "", ver = "";
    int rank = GOOD, order;
    boolean known;
  }

  /** 看一遍的结果 */
  static final class Look {
    int sdk;
    String sys = "", home = "", ime = "";
    final Map<String, App> apps = new LinkedHashMap<>();
    final Set<String> icons = new HashSet<>();
    /** 应用启动时系统记的行（只有 OPPO、一加、realme 的系统有） */
    final List<String> starts = new ArrayList<>();
    /** 旁边有 odex 或者 vdex 的应用目录 */
    final Set<String> oats = new HashSet<>();
    /** 系统肯说每个应用编成什么样 */
    boolean told;
  }

  /**
   * 列应用、有图标的、桌面、输入法、每个应用编成什么样、这次开机的启动记录。段与段之间用 == 隔开；哪一段没有就空着。
   * 包和版本：停用了的不列。
   */
  static String lookScript() {
    StringBuilder oat = new StringBuilder();
    for (String p : parts) oat.append(' ').append(p).append("/*app/*/oat/*/*dex");
    return "echo \"==sdk\"; getprop ro.build.version.sdk\n"
        + "echo \"==sys\"; getprop ro.build.fingerprint; getprop ro.build.date.utc; cmd package list packages --apex-only --show-versioncode 2>/dev/null | grep '[.]android[.]art '\n"
        + "echo \"==pkg\"; cmd package list packages -e -f --show-versioncode 2>/dev/null\n"
        + "echo \"==icon\"; cmd package query-activities --brief --components -a android.intent.action.MAIN -c android.intent.category.LAUNCHER 2>/dev/null\n"
        + "echo \"==home\"; cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME 2>/dev/null\n"
        + "echo \"==ime\"; settings get secure default_input_method 2>/dev/null\n"
        + "echo \"==start\"; logcat -d -s Quality:I 2>/dev/null | grep -F 'Odex status' | tail -n 400\n"
        + "echo \"==oat\"; ls -d" + oat + " 2>/dev/null\n"
        + "echo \"==art\"\n"
        + "if [ \"$(getprop ro.build.version.sdk)\" -ge " + CAN_CANCEL + " ]; then cmd package art dump 2>/dev/null; else dumpsys package dexopt 2>/dev/null; fi\n"
        + "echo \"==end\"";
  }

  private static final Pattern PKG = Pattern.compile("package:(.+)=([\\w.]+)\\s+versionCode:(\\d+).*"), STATUS = Pattern.compile("\\S+: \\[status=([^\\]]*)\\].*"),
      START = Pattern.compile(".*Odex status:(\\S*) filter:(\\S*) reason:.* location:(\\S+).*"), NAME = Pattern.compile("[A-Za-z][\\w]*(\\.[\\w]+)*");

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
        case "icon":
          if (l.indexOf('/') > 0) k.icons.add(l.substring(0, l.indexOf('/')));
          break;
        case "home":
          if (l.matches("[\\w.]+/\\S+")) k.home = l.substring(0, l.indexOf('/'));
          break;
        case "ime":
          if (l.matches("[\\w.]+/\\S+")) k.ime = l.substring(0, l.indexOf('/'));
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

  /** 桌面、设置、系统界面、输入法，这次开机没编过就启动过的，常用的，有图标的，别的 */
  static int order(App a, Look k, Set<String> cold) {
    if (a.name.equals(k.home)) return 0;
    if (a.name.equals("com.android.settings")) return 1;
    if (a.name.equals("com.android.systemui")) return 2;
    if (a.name.equals(k.ime)) return 3;
    boolean icon = k.icons.contains(a.name);
    String n = a.name.toLowerCase(Locale.ROOT);
    if (icon) for (int i = 0; i < COMMON.length; i++) if (n.contains(COMMON[i])) return 10 + i;
    return cold.contains(a.path) ? 50 : icon ? 60 : 70;
  }

  // ---- 编一个 ----

  /**
   * 编一个应用。先看内存和存储，不够就不动。编的时候每半秒看一眼 stop 文件和可用内存，该停就让系统取消（安卓 14 起；以前的没有取消，只能等它编完）。
   *
   * <p>{@code pm.dexopt.shared}：厂商的开机脚本见到 skip_dex2oat=1 会把它设成 skip。这个值是给「别的应用也要用的代码」当编译方式的，skip 不是编译方式，
   * 系统会报「Failed to parse compiler filter」。换成 verify；每次开机厂商脚本会再设一遍。
   */
  String compileScript(String pkg, int sdk, int threads) {
    boolean art = sdk >= CAN_CANCEL;
    // 时间看开机以来的秒数，不数圈数：每圈要起一个 sleep，忙的时候一圈比 stepMs 长得多，会拖过宿主那边的时限
    return "now() { read -r n u </proc/uptime; n=${n%%.*}; }\n"
        + "mem() { while read -r k v u; do if [ \"$k\" = MemAvailable: ]; then m=$((v / 1024)); break; fi; done <" + meminfo + "; }\n"
        + "m=99999; mem; echo \"mem=$m\"\n"
        + "set -- $(stat -f -c '%a %S' " + data + " 2>/dev/null) 0 4096; f=$(($1 / (1048576 / $2))); echo \"free=$f\"\n"
        + "[ \"$m\" -ge " + memStart + " ] && [ \"$f\" -ge " + dataFree + " ] || exit 0\n"
        + "[ \"$(getprop pm.dexopt.shared)\" = skip ] && setprop pm.dexopt.shared verify\n"
        + (art ? "t=$(getprop dalvik.vm.background-dex2oat-threads); [ -z \"$t\" ] && setprop dalvik.vm.background-dex2oat-threads " + threads + "\n" : "")
        + "cmd package compile " + (art ? "-v -p PRIORITY_BACKGROUND " : "") + "-m speed-profile " + pkg + " >log 2>&1 & c=$!\n"
        + "now; b=$n; w=; x=0\n"
        + "while kill -0 $c 2>/dev/null; do\n"
        + "  now\n"
        + "  if [ -z \"$w\" ]; then mem; if [ -f stop ]; then w=stop; elif [ \"$m\" -lt " + memStop + " ]; then w=mem; elif [ $((n - b)) -ge " + limitSec + " ]; then w=time; fi; fi\n"
        + (art ? "  if [ -n \"$w\" ] && [ $x = 0 ]; then j=$(sed -n 's/.*art cancel \\([0-9a-f-]*\\).*/\\1/p' log | head -n 1); [ -n \"$j\" ] && cmd package art cancel $j 2>/dev/null | grep -q cancelled && x=1; fi\n" : "")
        + "  [ $((n - b)) -ge " + (limitSec + 60) + " ] && { w=stuck; kill $c; break; }\n"
        + "  sleep " + stepMs / 1000.0 + "\ndone\n"
        + "wait $c; echo \"rc=$?\"; echo \"stop=$w\"\n"
        + (art ? "[ -z \"$t\" ] && setprop dalvik.vm.background-dex2oat-threads ''\n" : "")
        + "echo ==log; tail -c 100000 log";
  }

  /** LOST：脚本没跑起来、系统服务不在，不怪这个应用 */
  static final class Out {
    enum Kind { OK, SAME, NO_CODE, STOPPED, CANCELLED, LOW_MEM, LOW_DISK, FAILED, STUCK, LOST }

    Kind kind = Kind.FAILED;
    String filter = "", why = "";
    long bytes, mem = -1, free = -1;
    /** 开始编了：不是因为内存、存储不够一开始就没动 */
    boolean begun;
  }

  private static final Pattern RESULT = Pattern.compile(".*actualCompilerFilter=([\\w-]+), status=(\\w+),.*?sizeBytes=(\\d+).*");

  Out parseOut(String pkg, String s) {
    Out o = new Out();
    String stop = "", fin = "", err = "", sec = "", rc = "";
    boolean log = false, low = false, bare = false, done = false, gone = false;
    for (String raw : s.split("\n")) {
      String l = raw.trim();
      if (!log) {
        if (l.startsWith("mem=")) o.mem = num(l);
        else if (l.startsWith("free=")) o.free = num(l);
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
      o.kind = o.mem >= 0 && o.mem < memStart ? Out.Kind.LOW_MEM : o.free >= 0 && o.free < dataFree ? Out.Kind.LOW_DISK : Out.Kind.LOST;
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
  private String line = "";
  private volatile boolean manual, paused, stopped, looked;
  private String now;
  private int done, total, fails, made;
  /** 上次编完（或取消）、上次看完的时刻 */
  private long lastRun = Long.MIN_VALUE / 2, lookAt;
  private long holdUntil;
  /** 上次看到手机热的时刻；中间没歇过、连着编了多久 */
  private long hotAt = Long.MIN_VALUE / 2, spell;
  private String holdWhy = "";
  private int sdk;
  private List<App> queue = new ArrayList<>();
  /** 这次开机里编成过的和什么时刻：再看一遍时系统还说没编过，就是编了没用，不再试 */
  private final Map<String, Long> fresh = new HashMap<>();
  /** 编到一半内存不够、被系统取消，停过几次 */
  private final Map<String, Integer> heavy = new HashMap<>();
  /** 这次开机里看到的启动（整行，去重）；{没编过的次数, 总次数}在 book.boots 最后一项 */
  private final Set<String> starts = new LinkedHashSet<>();
  private final long[] boot;
  /** 这次开机头一眼：没编过的有几个，其中自己带着 odex 或 vdex、系统却没用上的 */
  private int raw = -1;
  private final List<String> unused = new ArrayList<>();

  AppCompile(String vm, File dir, Io io) {
    this.vm = vm;
    this.io = io;
    file = new File(dir, FILE);
    book = Book.load(file);
    boot = new long[] {io.wall(), 0, 0};
  }

  /** 用户点「优化应用」：不等充电、不等闲着；上次没编成的也再试一次 */
  synchronized void start() {
    manual = true;
    paused = stopped = false;
    fails = 0;
    looked = false;
    holdUntil = 0;
    hotAt = Long.MIN_VALUE / 2;
    book.apps.values().removeIf(r -> r.kind.equals(Rec.FAIL));
    fresh.clear();
    heavy.clear();
    done = total = 0;
    line = now == null ? LOOKING : RUNNING + now;
    set(now == null ? State.LOOK : State.RUN);
    io.wake();
  }

  synchronized void pause() {
    if (stopped) return;
    paused = true;
    line = PAUSED;  // 马上要给人看，不等那条线程转过来
    set(State.PAUSED);
    io.wake();
  }

  synchronized void resume() {
    paused = false;
    line = now == null ? "马上接着编" : RUNNING + now;
    set(now == null ? State.WAIT : State.RUN);
    io.wake();
  }

  /** 这次开机不再编了；下次开机自动的照常 */
  synchronized void cancel() {
    stop("你取消了，这次开机不再编");
    io.wake();
  }

  private synchronized void stop(String why) {
    paused = manual = false;
    stopped = true;
    line = why;
    set(State.STOPPED);
  }

  private void set(State s) {
    state = s;
    io.changed();
  }

  /** 改了自动的开关 */
  void poke() {
    io.wake();
  }

  /** 现在为什么不能编；null = 可以。编着的时候（running）也用它：不是 null 就取消 */
  private synchronized String hold(boolean running) {
    if (!io.alive()) return "虚拟机停了";
    if (paused) return PAUSED;
    if (stopped) return line;
    if (!manual && !io.auto()) return "「充电时自动优化」关着";
    if (!manual && io.desk() < SETTLE) return "到桌面满 " + SETTLE / 60_000 + " 分钟再开始";
    if (cannotStop()) return "这个安卓版本编着的时候停不下来，不自动编，要编就自己点";
    String b = io.busy();
    if (b != null) return b;
    if (io.quiet() < (manual ? QUIET_MANUAL : QUIET)) return manual ? "你在用虚拟机，停手几秒后接着编" : "你在用虚拟机，停手 " + QUIET / 60_000 + " 分钟后接着编";
    if (!manual && io.playing()) return "虚拟机在放声音";
    Phone p = io.phone();
    if (!manual && !p.plugged) return "等手机充电";
    if (manual && !p.plugged && p.level >= 0 && p.level < LEVEL) return "电量低于 " + LEVEL + "%，充上电再编";
    if (!manual && p.saver) return "手机开着省电模式";
    if (p.hot >= (manual ? RomTrial.TOO_HOT : RomTrial.HOT)) {
      hotAt = io.now();
      return "手机有点热，等它凉下来";
    }
    if (io.now() - hotAt < COOL) return "手机刚热过，再凉几分钟";
    if (p.tight) return "手机内存紧张";
    if (p.freeMb >= 0 && p.freeMb < PHONE_FREE) return "手机存储不到 " + PHONE_FREE / 1024 + " GB";
    if (running) return null;
    if (io.now() < holdUntil) return holdWhy;
    if (!manual && io.now() - lastRun > CPU_AFTER && io.cpu() > CPU_BUSY) return "虚拟机正忙";
    return null;
  }

  /** 自动的不做：安卓 13 及以前没有取消，用户一碰也停不下来，而且编的时候别的应用装不了 */
  private boolean cannotStop() {
    return !manual && sdk > 0 && sdk < CAN_CANCEL;
  }

  void run() throws InterruptedException {
    io.nap(Math.max(0, SETTLE - io.desk()));
    String said = "";
    while (io.alive()) {
      boolean peek = !looked && !manual && !paused && !stopped && io.auto() && io.desk() >= SETTLE;
      if (peek && (io.busy() != null || io.quiet() < PEEK_QUIET)) {  // 开机后看一眼不用充电，只给用户和测试让路
        io.nap(5_000);
        continue;
      }
      String why = peek ? null : hold(false);
      if (why != null) {
        synchronized (this) {
          State s = paused ? State.PAUSED : stopped ? State.STOPPED : !manual && !io.auto() ? State.OFF : looked && queue.isEmpty() ? State.DONE : State.WAIT;
          if (!stopped) line = s == State.DONE ? doneLine() : why;
          if (s != state || !why.equals(said)) set(s);
          if (made > 0 && s == State.WAIT && !why.equals(said)) {
            io.note(TAG + "先停下，" + why + "。这次开机编了 " + made + " 个，还剩 " + queue.size() + " 个");
            made = 0;
          }
        }
        said = why;
        spell = 0;
        io.nap(paused || stopped || !manual && !io.auto() || cannotStop() ? 600_000 : manual ? 2_000 : 20_000);
        continue;
      }
      said = "";
      if (!looked || queue.isEmpty() && io.now() - lookAt >= AGAIN) {
        if (!look()) continue;
        if (peek || paused || stopped) continue;  // 编不编要重新看条件；看的那一阵里用户可能点了暂停、取消
      }
      App a;
      synchronized (this) {
        a = queue.isEmpty() ? null : queue.get(0);
      }
      if (a == null) {
        finish();
        io.nap(600_000);
        continue;
      }
      if (!manual && spell > SPELL) {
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
      set(State.OFF);
    }
  }

  /** 没有要编的了 */
  private synchronized void finish() {
    line = doneLine();
    if (manual || made > 0) io.note(TAG + line + "。这次编了 " + made + " 个");
    manual = false;
    made = 0;
    set(State.DONE);
  }

  private String doneLine() {
    int bad = book.count(Rec.FAIL);
    return bad == 0 ? "应用都编好了" : "编好了，有 " + bad + " 个没编成，跳过了";
  }

  private boolean look() throws InterruptedException {
    synchronized (this) {
      line = LOOKING;
      set(State.LOOK);
    }
    Look k;
    try {
      k = parseLook(io.run(lookScript(), 120_000, () -> !io.alive()).outText());
    } catch (IOException e) {
      if (!io.alive()) return false;
      synchronized (this) {
        holdFor(LOW_MEM, "没看成：" + e.getMessage());
        looked = false;
        if (++fails >= FAILS) stop(line = "看不了虚拟机里的应用：" + e.getMessage());
      }
      io.nap(manual ? 5_000 : LOW_MEM);
      return false;
    }
    synchronized (this) {
      fails = 0;
      take(k);
      looked = true;
      lookAt = io.now();
    }
    return true;
  }

  private void holdFor(long ms, String why) {
    holdUntil = io.now() + ms;
    holdWhy = why;
    if (!paused && !stopped) line = why;  // 用户刚点了暂停、取消，那一句留着
  }

  /** 按系统说的和以前的记录排出要编的 */
  private void take(Look k) {
    sdk = k.sdk;
    if (!k.sys.equals(book.sys)) {
      if (!book.apps.isEmpty()) io.note(TAG + "系统更新过，以前的记录作废，重新编");
      book.apps.clear();
      book.sys = k.sys;
    }
    book.apps.keySet().retainAll(k.apps.keySet());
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
    List<App> q = new ArrayList<>();
    int no = 0;
    for (App a : k.apps.values()) {
      Rec r = book.apps.get(a.name);
      if (r != null && !r.ver.equals(a.ver)) {
        book.apps.remove(a.name);
        r = null;
      }
      a.order = order(a, k, cold);
      if (k.told && !a.known || a.name.equals("android")) continue;  // 系统没提它：没有代码（主题、资源包）
      if (raw < 0 && k.told && a.rank == RAW && a.path.lastIndexOf('/') > 0) {
        no++;
        if (k.oats.contains(a.path.substring(0, a.path.lastIndexOf('/')))) unused.add(a.name);
      }
      boolean did = r != null && (r.kind.equals(Rec.OK) || r.kind.equals(Rec.SAME));
      if (r != null && !did) continue;
      int rank = k.told ? a.rank : did ? GOOD : RAW;  // 系统不肯说：只好信自己的记录
      if (rank == GOOD || rank == RAW && did && r.kind.equals(Rec.SAME) && recent(a, r)) continue;
      if (rank == RAW && did) {
        if (fresh.containsKey(a.name)) {
          r.kind = Rec.FAIL;
          r.why = "编完了，系统仍说没编过";
          continue;
        }
        book.apps.remove(a.name);  // 恢复过出厂或者快照
      }
      if (rank == VERIFIED && (a.order > 60 || recent(a, did ? r : null))) continue;
      if (rank == VERIFIED) a.order += 100;  // 没编过的先来
      q.add(a);
    }
    if (raw < 0 && k.told) raw = no;
    Collections.sort(q, (x, y) -> Integer.compare(x.order, y.order));  // 稳定：同一档照系统列的先后
    queue = q;
    if (!q.isEmpty()) done = 0;
    total = done + q.size();
    book.save(file);
    if (!q.isEmpty()) {
      int n = 0;
      for (App a : q) if (a.order < 100) n++;
      io.note(TAG + "没编过的 " + n + " 个" + (q.size() > n ? "，只校验过、可能有使用记录了的 " + (q.size() - n) + " 个" : ""));
    }
  }

  /** 一天之内编过。这次开机的看 {@link #fresh}：手机的时钟可能往回调 */
  private boolean recent(App a, Rec r) {
    return r != null && io.wall() >= r.wall && io.wall() - r.wall < VERIFY_AGAIN || fresh.containsKey(a.name) && io.now() - fresh.get(a.name) < VERIFY_AGAIN;
  }

  private void one(App a) throws InterruptedException {
    long t0 = io.now();
    boolean mine;
    synchronized (this) {
      now = a.name;
      mine = manual;
      line = RUNNING + a.name;
      set(State.RUN);
    }
    Out o;
    long[] next = {t0 + 1000};
    boolean[] halt = {false};
    try {
      GuestShell.Res r = io.run(compileScript(a.name, sdk, mine ? THREADS_MANUAL : THREADS), (limitSec + 120) * 1000L, () -> {
        if (halt[0] || io.now() < next[0]) return halt[0];
        next[0] = io.now() + 1000;
        return halt[0] = hold(true) != null;
      });
      o = parseOut(a.name, r.outText());
    } catch (IOException e) {
      if (!io.alive()) return;
      o = new Out();
      // 等到了时限：脚本没了，系统那边可能还在编
      o.kind = io.now() - t0 >= (limitSec + 120) * 1000L ? Out.Kind.STUCK : Out.Kind.LOST;
      o.why = LogDigest.cut(String.valueOf(e.getMessage()), 120);
    }
    synchronized (this) {
      now = null;
      long ms = io.now() - t0;
      lastRun = io.now();
      spell += ms;
      switch (o.kind) {
        case STOPPED:  // 不算失败，还排在最前面
          return;
        case LOST:  // 不记在应用头上
          if (++fails >= FAILS) {
            stop("虚拟机里跑不了编译的命令，这次开机不再编了：" + o.why);
            io.note(TAG + line);
          } else {
            holdFor(LOW_MEM, "没跑起来：" + o.why);
          }
          return;
        case CANCELLED:
        case LOW_MEM:
          boolean sys = o.kind == Out.Kind.CANCELLED;
          if (o.begun && heavy.merge(a.name, 1, Integer::sum) >= 2) {
            o.why = sys ? "两次都被系统取消了" : "虚拟机内存不够，两次都编到一半停下";
            break;
          }
          holdFor(LOW_MEM, sys ? "刚才被系统取消了，过一会儿再编" : "虚拟机内存不够（可用 " + o.mem + " MB）");
          return;
        case LOW_DISK:
          holdFor(LOW_DISK, "虚拟机存储不够" + (o.free >= 0 ? "（剩 " + o.free + " MB）" : ""));
          return;
        default:
      }
      Rec r = new Rec();
      r.ver = a.ver;
      r.wall = io.wall();
      r.ms = ms;
      r.filter = o.filter;
      queue.remove(a);
      done++;
      if (o.kind == Out.Kind.FAILED || o.kind == Out.Kind.STUCK || o.kind == Out.Kind.LOW_MEM || o.kind == Out.Kind.CANCELLED) {
        r.kind = Rec.FAIL;
        r.why = o.why;
        fails++;
        io.note(TAG + a.name + " 没编成，以后跳过：" + o.why);
      } else {
        fails = 0;
        r.kind = o.kind == Out.Kind.NO_CODE ? Rec.NONE : o.kind == Out.Kind.SAME ? Rec.SAME : Rec.OK;
        r.bytes = o.bytes;
        fresh.put(a.name, io.now());
        if (r.kind.equals(Rec.OK)) {
          made++;
          io.note(TAG + a.name + "，" + kind(r.filter) + String.format(Locale.ROOT, "，%.1f 秒，%.1f MB", ms / 1000.0, r.bytes / 1048576.0));
        }
      }
      book.apps.put(a.name, r);
      book.save(file);
      if (o.kind == Out.Kind.STUCK) stop(a.name + " 一直没编完，这次开机不再编了");  // 它可能还在跑，别再加一个
      else if (fails >= FAILS) stop("连着 " + FAILS + " 个没编成，这次开机不再编了：" + o.why);
      if (stopped) io.note(TAG + line);
      else if (queue.isEmpty()) looked = false;  // 最后再看一遍，核对是不是真编成了
      io.changed();
    }
  }

  private static String kind(String filter) {
    return filter.equals("verify") ? "只校验（还没有使用记录）" : filter.isEmpty() ? "编好了" : filter.equals("speed-profile") ? "常用的部分编好了" : filter;
  }

  synchronized View view() {
    boolean on = io.alive();
    return new View(state, line(state, line), done, total, now, io.auto(), manual, on, failed(book));
  }

  private String line(State s, String l) {
    if (s == State.WAIT && l.isEmpty()) l = "到桌面满 " + SETTLE / 60_000 + " 分钟再开始";
    if (now != null && (paused || stopped) && sdk > 0 && sdk < CAN_CANCEL) return l + "；正在编的 " + now + " 停不下来，要等它编完";
    if (s == State.WAIT || s == State.PAUSED) return l + (looked && !queue.isEmpty() ? "，还剩 " + queue.size() + " 个" : "");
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
    int part = 0, check = 0;
    long ms = 0, bytes = 0;
    String slow = null;
    long most = 0;
    for (Map.Entry<String, Rec> e : b.apps.entrySet()) {
      Rec r = e.getValue();
      ms += r.ms;
      bytes += r.bytes;
      if (r.kind.equals(Rec.OK)) {
        if (r.filter.equals("verify")) check++;
        else part++;
      }
      if (r.ms > most) {
        most = r.ms;
        slow = e.getKey();
      }
    }
    s.append("这个系统上我们编了 ").append(part + check).append(" 个（常用部分 ").append(part).append("，只校验 ").append(check).append("），共 ").append(ms / 1000)
        .append(" 秒，").append(bytes >> 20).append(" MB").append(slow == null ? "" : "；最久 " + slow + " " + most / 1000 + " 秒").append("；还剩 ").append(left < 0 ? "?" : "" + left).append(" 个\n");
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
    String how = io.auto() ? "自动开着；" : "自动关着；";
    if (raw >= 0) how = "开机后头一眼：没编过的 " + raw + " 个，其中自己带着 odex 或 vdex、系统却没用上的 " + unused.size() + " 个"
        + (unused.isEmpty() ? "" : "：" + LogDigest.cut(String.join("、", unused), 200)) + "\n" + how;  // 放前面：摘要太长时从尾上砍
    return section(book, how + line(state, line), looked ? queue.size() : -1, starts);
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
    int n = b.count(Rec.OK);
    return new View(State.OFF, "开机到桌面后才能编" + (n > 0 ? "；这台编过 " + n + " 个应用" : ""), 0, 0, null, auto(e.store.prefs()), false, false, failed(b));
  }

  /** 界面：「优化应用」。false = 这台没开着，或者还没到桌面 */
  public static boolean start(VmEngine e, VmConfig c) {
    AppCompile a = of(e, c);
    if (a != null) a.start();
    return a != null;
  }

  public static void pause(VmEngine e, VmConfig c) {
    AppCompile a = of(e, c);
    if (a != null) a.pause();
  }

  public static void resume(VmEngine e, VmConfig c) {
    AppCompile a = of(e, c);
    if (a != null) a.resume();
  }

  public static void cancel(VmEngine e, VmConfig c) {
    AppCompile a = of(e, c);
    if (a != null) a.cancel();
  }

  public static boolean isAuto(VmEngine e) {
    return auto(e.store.prefs());
  }

  /** 界面：自动编译的开关，对所有虚拟机 */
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

  private static final class Live implements Io {
    private final VmEngine e;
    private final Object ses;
    private boolean woken;
    /** 上次看的时候一共响过多久；-1 = 还没看过。最近一次发现又响了的时刻 */
    private long heard = -1, heardAt = Long.MIN_VALUE / 2;

    Live(VmEngine e, Object ses) {
      this.e = e;
      this.ses = ses;
    }

    @Override
    public GuestShell.Res run(String script, long ms, BooleanSupplier stop) throws IOException {
      PowerManager.WakeLock wl = e.workLock(ms);
      try (GuestShell.Task t = e.guest.open()) {
        boolean[] told = {false};
        return t.exec(script, ms, () -> {
          if (told[0] || !stop.getAsBoolean()) return;
          told[0] = true;
          new FileOutputStream(t.file("stop")).close();
        });
      } finally {
        VmEngine.unlock(wl);
      }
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
        MemGive.Phone m = MemGive.Phone.now(e.store.ctx, PhoneMem.availMb(new File("/proc")));
        p.tight = m.low || m.avail < MemGive.Gate.tight(m);
        p.freeMb = e.store.ctx.getFilesDir().getUsableSpace() >> 20;
      } catch (RuntimeException x) {  // 问不出来：自动的当没充电，不做
        p.plugged = false;
      }
      return p;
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
