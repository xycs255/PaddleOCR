package com.xycs.vmbench.rom;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 属性里写着 /vendor、/odm 的路径，而我们换了底座，那里没有这个文件：读它的程序有的会直接退出（一加 13 的 media.settings.xml 就让 zygote 起不来）。
 * 这里按底座的文件清单（{@link RomBase}）看缺不缺，再定怎么办。
 *
 * <p>会自动改的只有两种：知道是谁读、空着会怎样的（{@link #KNOWN}），和底座里有同一类文件可以指过去的（{@link #KINDS}）。
 * 别的只写进报告：不知道谁读它，清空以后会不会更糟就说不准。
 */
public final class RomProps {
  private RomProps() {}

  /** 一个属性指到的文件缺了，怎么办 */
  static final class Gap {
    /** 属性名、包里写的值 */
    final String name, had;
    /** 改成什么；null = 不改 */
    final String to;
    /** 这一处 {@link RomSlot#PROPS} 本来就一直写着，不用再加 */
    final boolean fixed;
    /** 来由，或者为什么不改 */
    final String why;

    Gap(String name, String had, String to, boolean fixed, String why) {
      this.name = name;
      this.had = had;
      this.to = to;
      this.fixed = fixed;
      this.why = why;
    }

    /** 报告里的一行。包里的值可能很长 */
    @Override
    public String toString() {
      String v = had.length() > 80 ? had.substring(0, 79) + "…" : had;
      return name + "=" + v + (to == null ? "：没有改，" : to.isEmpty() ? " → 清空：" : " → " + to + "：") + why;
    }

    RomFix fix() {
      return new RomFix(RomFix.Kind.PROP, RomFix.From.ROM, name, to, to.isEmpty() ? "把 " + name + " 清空" : "把 " + name + " 指到 " + to, why);
    }
  }

  private static final String PATH = "/(system/)?(vendor|odm)(/[A-Za-z0-9_.@+-]+)+/?";
  /** 值里哪儿出现都算；/mnt/vendor 里的不算 */
  private static final Pattern IN = Pattern.compile("(?<![A-Za-z0-9_.@+/-])" + PATH);
  /** 一个包最多记多少条、最多自动改几条 */
  private static final int MANY = 64, FIXES = 24;

  // ---- 不许碰的 ----

  /** 名字里含着就不行。宁可多拦：拦错了只是不自动改，报告里照样写 */
  private static final Pattern NEVER = Pattern.compile("(^|[._-])(adb|adbd|frp|usb|mac|imei|meid|esn|cid|dns|dns\\d|proxy|vpn|vbmeta|oem|pay|cert|certs|keys?|sim|tee|qsee|dpm|knox|tags|root|su)([._-]|$)"
      + "|fingerprint|signature|signing|attest|crypt|crypto|verity|verified|verify|keystore|keymaster|keymint|gatekeeper|weaver|strongbox|biometric|secur|debuggable|unlock|bootloader|flash\\.locked|serial|bdaddr|androidid"
      + "|account|alipay|unionpay|findmy|find_|lost|theft|payment|wallet|widevine|drm|licen[cs]e|selinux|sepolicy|usbconfig|password|token|provision");
  private static final String[] NEVER_TOP = {"ro.boot.", "ro.build.", "ro.product.", "ro.vendor.build.", "ro.system.build.", "ro.system_ext.build.", "ro.odm.build.", "ro.bootimage.", "ro.bootmode", "ro.serialno",
      "ro.oem", "ro.radio.", "persist.radio.", "ro.ril.", "ril.", "rild.", "gsm.", "net.", "ctl.", "init.", "sys.boot", "selinux.", "vold.", "ro.vold.", "service.adb", "persist.sys.usb", "sys.usb", "ro.zygote", "ro.setupwizard.",
      "ro.vndk.", "ro.treble.", "ro.apex.", "ro.kernel.", "ro.hardware", "ro.config.maker"};

  /**
   * 自动规则和试开机能不能改这个属性。不许的是：开机参数和锁状态、指纹和签名、机型、恢复出厂保护、加密、adb、调试和安全开关、
   * 证书、账号、支付、授权，还有基带、网络和开机用的那些。名字样子不对的也不行。
   * App 自己写死的（{@link RomSlot#PROPS}）是一条条看过的，不走这里。
   */
  public static boolean mayTouch(String name) {
    if (name.length() > 100 || !name.matches("[A-Za-z][A-Za-z0-9_-]*(\\.[A-Za-z0-9_-]+)+")) return false;
    String n = name.toLowerCase(java.util.Locale.ROOT);
    for (String t : NEVER_TOP) if (n.startsWith(t)) return false;
    return !NEVER.matcher(n).find();
  }

  // ---- 底座里有没有 ----

  private static Set<String> files;

  private static boolean isPath(String v) {
    return v.length() <= 200 && v.matches(PATH) && !v.contains("..");
  }

  /** 虚拟机里有没有这个文件或目录。/odm 我们没有，只有底座 vendor 里那个 odm */
  static synchronized boolean exists(String path) {
    String p = RomRoots.clean(path);
    if (p == null) return false;
    if (p.startsWith("/system/vendor/")) p = p.substring(7);
    if (p.startsWith("/odm/")) p = "/vendor" + p;
    if (files == null) {
      Set<String> l = new HashSet<>();
      String dir = "";
      for (String w : RomBase.FILES.trim().split("\\s+")) {
        if (w.endsWith(":")) dir = w.substring(0, w.length() - 1);
        else l.add("/vendor" + dir + "/" + w);
      }
      files = l;
    }
    return files.contains(p);
  }

  // ---- 怎么办 ----

  /** 知道是谁读、空着会怎样的：{属性, 改成什么, 来由} */
  static final String[][] KNOWN = {
      {"media.settings.xml", "", "相机录像的配置，打不开 zygote 就退出（一加 13 的真机日志）。空着就按原版的办法自己找，底座里有默认的"},
  };

  /** 底座里有同一类文件的：{原来文件名的样子, 指到哪, 是什么}。同一类 = 安卓自己定的格式，厂商只是换了名字和内容 */
  static final String[][] KINDS = {
      {"media_profiles[A-Za-z0-9_.-]*\\.xml", "/vendor/etc/media_profiles_V1_0.xml", "相机录像的配置"},
      {"media_codecs_performance[A-Za-z0-9_.-]*\\.xml", "/vendor/etc/media_codecs_performance.xml", "编解码器的性能表"},
      {"media_codecs(_vendor|_[a-z0-9]+)?\\.xml", "/vendor/etc/media_codecs.xml", "编解码器清单"},
      {"audio_policy_configuration[A-Za-z0-9_.-]*\\.xml", "/vendor/etc/audio_policy_configuration.xml", "声音的路由配置"},
      {"audio_effects[A-Za-z0-9_.-]*\\.xml", "/vendor/etc/audio_effects.xml", "音效清单"},
  };

  /** 这个属性指到的文件缺了怎么办；没有指到 vendor、odm，或者文件都在，是 null */
  static Gap of(String name, String value) {
    Matcher m = IN.matcher(value);
    int n = 0;
    String gone = null;
    while (m.find()) {
      n++;
      if (gone == null && !exists(m.group())) gone = m.group();
    }
    if (gone == null) return null;
    for (String p : RomSlot.PROPS) if (p.startsWith(name + "=")) {
      for (String[] k : KNOWN) if (k[0].equals(name)) return new Gap(name, value, k[1], true, k[2]);
      return new Gap(name, value, p.substring(name.length() + 1), true, "App 一直都会写它");
    }
    if (!mayTouch(name)) return new Gap(name, value, null, false, "这一类（开机、身份、安全、基带、网络）不自动改");
    if (n > 1 || !isPath(value)) return new Gap(name, value, null, false, "不是单独一个路径，拿不准");
    for (String[] k : KNOWN) if (k[0].equals(name)) return new Gap(name, value, k[1], false, k[2]);
    String file = value.substring(value.lastIndexOf('/') + 1);
    for (String[] k : KINDS)
      if (file.matches(k[0])) return new Gap(name, value, k[1], false, k[2] + "，底座没有 " + file + "，有同一类的 " + k[1].substring(k[1].lastIndexOf('/') + 1));
    return new Gap(name, value, null, false, "不知道谁读它，清空会怎样拿不准");
  }

  /** 包里要记下的事实：「名字=值」，和我们的底座放在一起时真的会生效、又指到 vendor 或 odm 的。缺不缺、怎么办每次开机再定 */
  static List<String> scan(RomFacts f) {
    List<String> l = new ArrayList<>();
    if (f.ownBase) return l;  // 用它自己的 vendor
    Set<String> ours = RomKnow.set(RomBase.PROPS);
    for (Map.Entry<String, String> e : f.props.entrySet()) {
      String k = e.getKey(), v = e.getValue();
      if (l.size() >= MANY || k.length() > 100 || v.length() > 400 || k.matches(".*[\\s=].*") || !IN.matcher(v).find()) continue;
      if (!f.late(k) && ours.contains(k)) continue;  // 底座自己写了，盖得过它
      l.add(k + "=" + v);
    }
    return l;
  }

  /** 上面那些里真的缺的。自动改的有个头，多出来的不改 */
  static List<Gap> gaps(List<String> facts) {
    List<Gap> l = new ArrayList<>();
    Set<String> seen = new HashSet<>();
    int n = 0;
    for (String s : facts) {
      int at = s.indexOf('=');
      if (at <= 0 || !seen.add(s.substring(0, at))) continue;
      Gap g = of(s.substring(0, at), s.substring(at + 1));
      if (g == null) continue;
      if (g.to != null && !g.fixed && ++n > FIXES) g = new Gap(g.name, g.had, null, false, "太多了，后面的不自动改");
      l.add(g);
    }
    return l;
  }
}
