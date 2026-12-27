package com.xycs.vmbench;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 虚拟机跟着手机走的几样东西：语言、时区、电量。这里只算「该传什么参数、该跑什么脚本」，不碰系统；什么时候跑见 {@link PhoneSync}。
 */
final class GuestDefaults {
  /** 设置项：新系统跟随手机的语言和时区 / 电量跟随手机（都默认开） */
  static final String PREF_LOCALE = "followLocale", PREF_BATTERY = "followBattery";
  /**
   * 「虚拟电池」（开发者选项，默认关）：电量改由内核里的一块电池给（补丁 0125），不用 cmd battery。没在手机上跑过，
   * 而现在的办法已经能显示电量，所以先不默认开；真机试过再改 {@link #BATTERY_DEV_DEF}。只在「电量跟随手机」开着时有用。
   */
  static final String PREF_BATTERY_DEV = "vmBattery", BATTERY_TITLE = "虚拟电池";
  static final boolean BATTERY_DEV_DEF = false;

  private GuestDefaults() {}

  // ---- 语言、时区（开机参数） ----

  private static final Pattern TAG = Pattern.compile("[A-Za-z0-9-]{2,35}");
  private static final Pattern ZONE = Pattern.compile("[A-Za-z0-9_+/-]{1,64}");

  /** 手机的语言写成 zh-Hans-CN 这种样子；-u- 开头的地区偏好（数字、历法）不要。认不出来返回 null（那就用系统默认的英文） */
  static String localeTag(Locale l) {
    if (l == null || l.getLanguage().isEmpty()) return null;
    String t;
    try {
      t = new Locale.Builder().setLocale(l).clearExtensions().build().toLanguageTag();
    } catch (RuntimeException e) {  // 有的老地区带着不合规范的变体
      return null;
    }
    return TAG.matcher(t).matches() && !t.startsWith("und") ? t : null;
  }

  /** 时区名（Asia/Shanghai）；「GMT+08:00」这种自定义偏移虚拟机里存不了，返回 null */
  static String zone(String id) {
    return id != null && ZONE.matcher(id).matches() ? id : null;
  }

  /**
   * 写进 build.prop 的默认值：/data 里存过的优先，所以在虚拟机里自己改过语言的不会被盖掉。
   * 时区只对没开过机的有用（第一次开机安卓就把 GMT 存进 /data 了），开过机的靠 {@link #zoneScript}。
   */
  static List<String> localeProps(Locale l, String zoneId) {
    List<String> out = new ArrayList<>();
    String t = localeTag(l), z = zone(zoneId);
    if (t != null) out.add("vm.prop.persist.sys.locale=" + t);
    if (z != null) out.add("vm.prop.persist.sys.timezone=" + z);
    return out;
  }

  /** 内核命令行上限 4096（vinit 读它的缓冲也是），留一点给内核自己加的 */
  private static final int MAX_CMDLINE = 3900;
  /** vinit 把 vm.prop 攒在 2048 字节的缓冲里，放不下就停机不开了；它自己先放 46 字节 */
  private static final int MAX_PROPS = 2048 - 46 - 1;

  /**
   * 把可有可无的参数补进命令行：已经写了同样的 key（包括附加内核参数里）就不补；放不下的也不补（少个语言总比开不了机好）。
   * extra 是还没放进 cmd 的附加内核参数，算长度时要带上。返回因为放不下而没补的。
   */
  static List<String> addOptional(List<String> want, List<String> cmd, List<String> extra) {
    List<String> left = new ArrayList<>();
    int len = 0, props = 0;
    for (List<String> l : java.util.Arrays.asList(cmd, extra)) {
      for (String a : l) {
        len += bytes(a) + 1;
        props += propBytes(a);
      }
    }
    for (String a : want) {
      String k = RunMode.argKey(a);
      if (RunMode.hasKey(cmd, k) || RunMode.hasKey(extra, k)) continue;
      if (len + bytes(a) + 1 > MAX_CMDLINE || props + propBytes(a) > MAX_PROPS) {
        left.add(a);
        continue;
      }
      cmd.add(a);
      len += bytes(a) + 1;
      props += propBytes(a);
    }
    return left;
  }

  /** 几个要在一起才对的：哪一个放不下就都不补，返回 false。已经写了同样的 key 的那个不补，不算放不下 */
  static boolean addGroup(List<String> want, List<String> cmd, List<String> extra) {
    List<String> all = new ArrayList<>(cmd);
    if (!addOptional(want, all, extra).isEmpty()) return false;
    cmd.addAll(all.subList(cmd.size(), all.size()));
    return true;
  }

  private static int bytes(String s) {
    return s.getBytes(StandardCharsets.UTF_8).length;
  }

  private static int propBytes(String a) {
    return a.startsWith("vm.prop.") && a.indexOf('=') > 0 ? bytes(a) - 8 + 1 : 0;
  }

  // ---- 时区（开机后） ----

  /** zoneScript 的退出码：虚拟机的时区不是 GMT（用户设过，或者开机参数已经管用），没动 */
  static final int ZONE_KEPT = 3;

  /** 开过机的虚拟机里存着 GMT：只在这时改成手机的。手机自己就是 GMT / 认不出时区时返回 null（不用跑） */
  static String zoneScript(String zoneId) {
    String z = zone(zoneId);
    if (z == null || z.equals("GMT") || z.equals("UTC") || z.startsWith("Etc/")) return null;
    return "[ \"$(getprop persist.sys.timezone)\" = GMT ] || exit " + ZONE_KEPT + "\n"
        + "cmd alarm set-timezone " + z + " || exit 1\n"
        + "[ \"$(getprop persist.sys.timezone)\" = " + z + " ]";
  }

  // ---- 电量 ----

  /** 有虚拟电池时（内核命令行有这个参数）手机的数写进这个文件；写 none = 没有电池。文件名、格式见补丁 0125 */
  static final String BATTERY_ARG = "vmbatt", BATTERY_FILE = "/sys/devices/platform/9020000.goldfish_battery/vmbatt";

  /** 这次开机的电量由谁给：用命令告诉安卓；写进虚拟电池；用户自己在附加内核参数里写了 vmbatt=，就一直是他写的，不去改 */
  enum BatteryBy { COMMAND, DEVICE, TYPED }

  /** cmd = 最后的命令行，typed = 附加内核参数。vmbatt=0、off 是不要虚拟电池，照旧用命令 */
  static BatteryBy batteryBy(List<String> cmd, List<String> typed) {
    for (String a : typed) if (a.startsWith(BATTERY_ARG + "=") && !a.equals(BATTERY_ARG + "=0") && !a.equals(BATTERY_ARG + "=off")) return BatteryBy.TYPED;
    return RunMode.hasKey(typed, BATTERY_ARG) || !RunMode.hasKey(cmd, BATTERY_ARG) ? BatteryBy.COMMAND : BatteryBy.DEVICE;
  }

  /** 有虚拟电池就写它，没有才用命令：两样不能一起用，cmd battery set 过以后安卓就不看电池了 */
  private static String battery(String line, String cmd) {
    return "if [ -e " + BATTERY_FILE + " ]; then echo " + line + " >" + BATTERY_FILE + "; else " + cmd + "; fi";
  }

  /** 关掉「电量跟随手机」时：恢复成虚拟机自己读到的（没有电池） */
  static final String BATTERY_RESET = battery("none", "cmd battery reset");

  /** 手机电池的一次读数（已经整理成虚拟机能收的样子） */
  static final class Battery {
    final int level, status, plugged, temp;
    /** 毫伏、微安时；手机没报是 0，虚拟电池自己按电量估一个 */
    final int mv, uah;

    private Battery(int level, int status, int plugged, int temp, int mv, int uah) {
      this.mv = mv;
      this.uah = uah;
      this.level = level;
      this.status = status;
      this.plugged = plugged;
      this.temp = temp;
    }

    /** 参数是 ACTION_BATTERY_CHANGED 里的原始值；手机没报电量返回 null */
    static Battery of(int level, int scale, int status, int plugged, int temp, int mv) {
      if (level < 0 || scale <= 0) return null;
      // 夹到 1–100：安卓看到「有电池、没充电、0%」会自己关机
      int pct = Math.max(1, Math.min(100, (int) Math.round(level * 100.0 / scale)));
      // 2 充电 3 放电 4 没在充 5 充满；别的（未知）按插没插电算
      int st = status >= 2 && status <= 5 ? status : plugged != 0 ? 2 : 3;
      // 单位 0.1 度。虚拟机里电池超过 68 度安卓会关机，传感器偶尔报的离谱值别带进去
      return new Battery(pct, st, plugged, Math.max(-200, Math.min(600, temp)), Math.max(0, mv), 0);
    }

    /** 带上剩余容量（{@link PhoneSync#charge}）：不在广播里，要另外问手机，所以只在有虚拟电池时问 */
    Battery withCharge(int uah) {
      return new Battery(level, status, plugged, temp, mv, Math.max(0, uah));
    }

    /** 内核参数 vmbatt= 的值，也是写进 {@link #BATTERY_FILE} 的一行 */
    String line() {
      return level + "," + status + "," + plugged + "," + temp + "," + mv + "," + uah;
    }

    /** 值得再告诉虚拟机一次的变化（温度一直在跳，不算） */
    boolean same(Battery o) {
      return o != null && level == o.level && status == o.status && plugged == o.plugged;
    }

    String script() {
      return battery(line(), command());
    }

    /** present 放最后：先说有电池、电量还是 0 的那一瞬间，安卓会关机 */
    private String command() {
      return set("level", level) + " && " + set("status", status)
          + " && " + set("ac", (plugged & ~6) != 0 ? 1 : 0)  // 1 充电器，8 底座：虚拟机里都算充电器
          + " && " + set("usb", (plugged & 2) != 0 ? 1 : 0)
          + " && " + set("wireless", (plugged & 4) != 0 ? 1 : 0)
          + " && " + set("temp", temp) + " && " + set("present", 1);
    }

    private static String set(String k, int v) {
      return "cmd battery set " + k + " " + v;
    }
  }

  /** 什么时候再送一次电量：变了才送，两次至少隔 60 秒；连着三次没成就不送了（多半是这个系统没有这个命令） */
  static final class Throttle {
    static final long GAP_MS = 60_000;
    private static final int GIVE_UP = 3;
    private Battery last;
    private long at;
    private boolean any;
    private int fails;

    /** 0 = 现在就送，大于 0 = 再等这么多毫秒，-1 = 不用送 */
    long waitMs(Battery now, long nowMs) {
      if (now == null || fails >= GIVE_UP || now.same(last)) return -1;
      return any ? Math.max(0, at + GAP_MS - nowMs) : 0;
    }

    void tried(Battery b, long nowMs, boolean ok) {
      any = true;
      at = nowMs;
      fails = ok ? 0 : fails + 1;
      if (ok) last = b;
    }
  }
}
