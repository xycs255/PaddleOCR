package com.xycs.vmbench;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * 一台虚拟机的「手机信息」：型号这一组名字、序列号、网卡地址、IMEI。空的 = 用系统自带的。编号都是随机的，从来不读真手机的。
 *
 * <p>老虚拟机的 {@link VmConfig#ident} 是 null：没动过，启动参数和以前逐字一样；第一次改时 {@link #legacy} 把旧的编号填进来。
 * 开机时 {@link #props} 拼成 /id/props 放进 initrd，格式和白名单见 android/vinit/id.h，两边要一起改。
 * 没有「指纹」这一项：改了品牌、代号时由 vinit 固定成系统原来的，认证检查看得出来，这是有意的。
 */
public final class Identity {
  /** 模拟器里的旧地址：没有手机信息的虚拟机都用它 */
  static final String OLD_MAC = "5a:94:ef:e4:0c:ee";
  private static final String GATEWAY_MAC = "5a:94:ef:e4:0c:dd";
  static final String FILE = "id/props";

  /** 每一项：存盘的名字（也是核对时的短名）、给人看的名字、能写什么、写错了怎么说 */
  enum Field {
    MODEL("model", "型号", "[\\x21-\\x7e]([\\x20-\\x7e]{0,38}[\\x21-\\x7e])?", "型号只能用英文、数字和常见符号，最多 40 个，不能有 $。中文会让有的应用连不上网"),
    BRAND("brand", "品牌", Re.WORDS, "品牌只能用英文、数字、空格和 . _ -，最多 32 个"),
    MAKER("maker", "厂商", Re.WORDS, "厂商只能用英文、数字、空格和 . _ -，最多 32 个"),
    DEVICE("device", "代号", Re.NAME, "代号只能用英文、数字和 . _ -，最多 32 个"),
    PRODUCT("product", "产品名", Re.NAME, "产品名只能用英文、数字和 . _ -，最多 32 个，里面不能有 car、auto，系统会当成车机"),
    BOARD("board", "主板名", Re.NAME, "主板名只能用英文、数字和 . _ -，最多 32 个，不能是 cutf"),
    MARKET("market", "市场名", Re.TEXT, "市场名只能用英文、数字和常见符号，最多 60 个，不能有 $"),
    SOC_MODEL("socModel", "处理器型号", Re.WORDS, "处理器型号只能用英文、数字、空格和 . _ -，最多 32 个"),
    SOC_MAKER("socMaker", "处理器厂商", Re.WORDS, "处理器厂商只能用英文、数字、空格和 . _ -，最多 32 个"),
    DISPLAY("displayId", "版本号显示", Re.TEXT, "版本号只能用英文、数字和常见符号，最多 60 个，不能有 $"),
    BASEBAND("baseband", "基带版本显示", Re.TEXT, "基带版本只能用英文、数字和常见符号，最多 60 个，不能有 $"),
    BOOTLOADER("bootloader", "引导程序版本", "[A-Za-z0-9._-]{1,60}", "引导程序版本只能用英文、数字和 . _ -，最多 60 个"),
    SERIAL("serial", "序列号", "[A-Z0-9]{6,20}", "序列号要 6 到 20 位字母或数字"),
    MAC("mac", "网卡地址", "([0-9a-f]{2}:){5}[0-9a-f]{2}", "网卡地址是 6 组两位的十六进制数，用冒号隔开"),
    IMEI("imei", "IMEI", "[0-9]{15}", "IMEI 是 15 位数字，写 14 位会补上最后一位"),
    NAME("deviceName", "设备名", null, "设备名最多 32 个字");

    final String key, title, wrong;
    private final Pattern re;

    Field(String key, String title, String re, String wrong) {
      this.key = key;
      this.title = title;
      this.wrong = wrong;
      this.re = re == null ? null : Pattern.compile(re);
    }

    static Field of(String key) {
      for (Field f : values()) if (f.key.equals(key)) return f;
      return null;
    }
  }

  private static final class Re {
    static final String NAME = "[A-Za-z0-9._-]{1,32}", WORDS = "[A-Za-z0-9._-]([A-Za-z0-9._ -]{0,30}[A-Za-z0-9._-])?",
        TEXT = "[\\x21-\\x7e]([\\x20-\\x7e]{0,58}[\\x21-\\x7e])?";
  }

  /** 机型那一组：选机型时一起换，都空着就是「跟随系统」 */
  private static final Field[] KIND = {Field.MODEL, Field.BRAND, Field.MAKER, Field.DEVICE, Field.PRODUCT, Field.MARKET, Field.BOARD};

  private final Map<Field, String> v = new java.util.EnumMap<>(Field.class);
  /** 虚拟基带：打开才有 IMEI */
  boolean modem;
  /** 下次开机把 android_id 换掉；做成了才清掉 */
  boolean resetIds;
  /** App 上次往虚拟机里写的设备名：用户后来在虚拟机里自己改过的，不再去盖 */
  String nameDone = "";
  /** 以前用过的编号，只用来给旧日志打码 */
  private final List<String> past = new ArrayList<>();

  // ---- 读写 ----

  String get(Field f) {
    String s = v.get(f);
    return s == null ? "" : s;
  }

  /** 整理好再存；不合格就不改，返回该怎么写。空 = 用系统自带的（序列号、网卡地址不能空） */
  String set(Field f, String text) {
    String s = clean(f, text);
    String why = s.isEmpty() ? (f == Field.SERIAL || f == Field.MAC ? f.wrong : null) : wrong(f, s);
    if (why == null) put(f, s);
    return why;
  }

  private void put(Field f, String s) {
    String was = get(f);
    if (!was.isEmpty() && !was.equals(s) && (f == Field.SERIAL || f == Field.MAC || f == Field.IMEI)) {
      past.remove(was);
      past.add(was);
      while (past.size() > 12) past.remove(0);
    }
    if (s.isEmpty()) v.remove(f);
    else v.put(f, s);
  }

  /** 去掉首尾空格、多余的分隔符，大小写统一 */
  static String clean(Field f, String text) {
    String s = text.trim();
    switch (f) {
      case SERIAL: return s.toUpperCase(Locale.ROOT);
      case MAC: return s.replace('-', ':').toLowerCase(Locale.ROOT);
      case IMEI:
        s = s.replaceAll("[\\s-]", "");
        return s.matches("[0-9]{14}") ? s + luhn(s) : s;
      case NAME: return s.replaceAll("\\p{Cntrl}", "").trim();
      default: return s;
    }
  }

  /** 整理过的不合格返回原因；null = 可以 */
  static String wrong(Field f, String s) {
    if (f == Field.NAME) return s.codePointCount(0, s.length()) > 32 ? f.wrong : null;
    if (!f.re.matcher(s).matches() || s.indexOf('$') >= 0) return f.wrong;  // $ 会被 init 当成变量展开
    String low = s.toLowerCase(Locale.ROOT);
    switch (f) {
      case PRODUCT: return low.contains("car") || low.contains("auto") ? f.wrong : null;
      case BOARD: return low.equals("cutf") ? f.wrong : null;
      case MAC:
        // 单播、本地管理的地址：不会撞上真的网卡厂商
        if ((Integer.parseInt(s.substring(0, 2), 16) & 3) != 2) return "网卡地址的第二个字要是 2、6、a 或 e";
        return s.equals(GATEWAY_MAC) ? "这个地址虚拟机的网关在用，换一个" : null;
      case IMEI:
        if (s.matches("0+")) return "IMEI 不能全是 0";
        char want = luhn(s.substring(0, 14));
        return s.charAt(14) == want ? null : "最后一位应该是 " + want;
      default: return null;
    }
  }

  /** 前 14 位的校验位 */
  static char luhn(String d14) {
    int sum = 0;
    for (int i = 0; i < 14; i++) {
      int d = d14.charAt(i) - '0';
      if (i % 2 == 1) d = d * 2 > 9 ? d * 2 - 9 : d * 2;
      sum += d;
    }
    return (char) ('0' + (10 - sum % 10) % 10);
  }

  static Identity load(JSONObject o, String vmId) {
    Identity x = new Identity();
    for (Field f : Field.values()) {
      String s = clean(f, o.optString(f.key));
      // 不合格的那一项当没有，不让整台坏掉。老虚拟机的序列号（VMVM3）不到 6 位，照样认
      if (!s.isEmpty() && (wrong(f, s) == null || f == Field.SERIAL && s.matches("VMVM\\d{1,8}"))) x.v.put(f, s);
    }
    if (x.get(Field.SERIAL).isEmpty()) x.v.put(Field.SERIAL, oldSerial(vmId));
    if (x.get(Field.MAC).isEmpty()) x.v.put(Field.MAC, OLD_MAC);
    x.modem = o.optBoolean("modem") && !x.get(Field.IMEI).isEmpty();
    x.resetIds = o.optBoolean("resetIds");
    x.nameDone = clean(Field.NAME, o.optString("nameDone"));
    org.json.JSONArray a = o.optJSONArray("past");
    for (int i = 0; a != null && i < Math.min(12, a.length()); i++) if (a.optString(i).matches("[0-9A-Za-z:]{5,20}")) x.past.add(a.optString(i));
    return x;
  }

  JSONObject json() throws JSONException {
    JSONObject o = new JSONObject();
    for (Map.Entry<Field, String> e : v.entrySet()) o.put(e.getKey().key, e.getValue());
    if (modem) o.put("modem", true);
    if (resetIds) o.put("resetIds", true);
    if (!nameDone.isEmpty()) o.put("nameDone", nameDone);
    if (!past.isEmpty()) o.put("past", new org.json.JSONArray(past));
    return o;
  }

  Identity copy() {
    Identity x = new Identity();
    x.v.putAll(v);
    x.modem = modem;
    x.resetIds = resetIds;
    x.nameDone = nameDone;
    x.past.addAll(past);
    return x;
  }

  // ---- 编号 ----

  /** 老虚拟机一直用的序列号 */
  static String oldSerial(String vmId) {
    return "VM" + vmId.toUpperCase(Locale.ROOT);
  }

  /** 老虚拟机第一次改手机信息：编号先照旧，点了「换」才变 */
  static Identity legacy(String vmId) {
    Identity x = new Identity();
    x.v.put(Field.SERIAL, oldSerial(vmId));
    x.v.put(Field.MAC, OLD_MAC);
    return x;
  }

  private static final SecureRandom RND = new SecureRandom();
  /** 没有 0 和 O、1 和 I：念出来、抄下来不会错 */
  private static final String LETTERS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

  static String randomSerial() {
    StringBuilder b = new StringBuilder();
    do {
      b.setLength(0);
      for (int i = 0; i < 12; i++) b.append(LETTERS.charAt(RND.nextInt(LETTERS.length())));
    } while (b.indexOf("VM") == 0);
    return b.toString();
  }

  static String randomMac() {
    while (true) {
      byte[] b = new byte[6];
      RND.nextBytes(b);
      b[0] = (byte) (b[0] & 0xfc | 2);
      StringBuilder s = new StringBuilder();
      for (byte x : b) s.append(s.length() > 0 ? ":" : "").append(String.format(Locale.ROOT, "%02x", x & 0xff));
      if (!s.toString().equals(OLD_MAC) && wrong(Field.MAC, s.toString()) == null) return s.toString();
    }
  }

  /** 00 开头的是留给测试设备的，不会是谁的手机 */
  static String randomImei() {
    String s = String.format(Locale.ROOT, "00100100%06d", RND.nextInt(1_000_000));
    return s + luhn(s);
  }

  void renew(Field f) {
    put(f, f == Field.SERIAL ? randomSerial() : f == Field.MAC ? randomMac() : randomImei());
  }

  /** 整套换掉；没用过虚拟基带的不生成 IMEI */
  void renewAll() {
    renew(Field.SERIAL);
    renew(Field.MAC);
    if (!get(Field.IMEI).isEmpty()) renew(Field.IMEI);
  }

  /** 和 o 有一样的编号；老虚拟机共用的那个网卡地址不算 */
  boolean clashes(Identity o) {
    for (Field f : new Field[] {Field.SERIAL, Field.MAC, Field.IMEI}) if (!get(f).isEmpty() && !get(f).equals(OLD_MAC) && get(f).equals(o.get(f))) return true;
    return false;
  }

  /** 复制、导出用的：以前用过的编号不带 */
  Identity forCopy() {
    Identity x = copy();
    x.past.clear();
    return x;
  }

  void setModem(boolean on) {
    modem = on;
    if (on && get(Field.IMEI).isEmpty()) renew(Field.IMEI);
  }

  /** 虚拟基带只有安卓 13 和 14 的 vendor 上有；api 见 {@link VmStore#apiOf}（0 = 用的是安卓 14 原版的 vendor） */
  static boolean canModem(boolean maker, int api) {
    return !maker && (api == 0 || api == 33);
  }

  // ---- 机型 ----

  /** null = 跟随系统。主板名没有公开资料可对，都用系统自带的 */
  void use(DeviceModels.Model m) {
    for (Field f : KIND) v.remove(f);
    if (m == null) return;
    String[] s = kind(m);
    for (int i = 0; i < KIND.length; i++) if (!s[i].isEmpty()) v.put(KIND[i], s[i]);
  }

  /** 和 {@link #KIND} 同一个顺序 */
  private static String[] kind(DeviceModels.Model m) {
    return new String[] {m.model, m.brand, m.maker, m.device, m.product, m.title, ""};
  }

  /** 现在正好是哪一款内置机型；改过哪怕一项就不是了 */
  DeviceModels.Model preset() {
    next:
    for (DeviceModels.Model m : DeviceModels.ALL) {
      String[] s = kind(m);
      for (int i = 0; i < KIND.length; i++) if (!get(KIND[i]).equals(s[i])) continue next;
      return m;
    }
    return null;
  }

  /** 机型那一组都没改 */
  boolean follows() {
    for (Field f : KIND) if (v.containsKey(f)) return false;
    return true;
  }

  /** 「跟随系统」「Pixel 8」「自定义」 */
  static String title(Identity x) {
    if (x == null || x.follows()) return "跟随系统";
    DeviceModels.Model m = x.preset();
    return m != null ? m.title : "自定义";
  }

  // ---- 开机 ----

  /** 只有一加、OPPO、realme 的系统看；别家的由引擎放进 typed，不写 */
  static final String OPLUS_MARKET = "ro.vendor.oplus.market.name";
  private static final String[] PARTS = {"product", "odm", "vendor", "system_ext"};

  /**
   * 这台能改的，按属性的名字排好；maker = 厂商系统：它按品牌、代号开关功能，芯片名不对会崩，所以只给型号、市场名和序列号。
   * typed：用户在附加内核参数里自己写了的属性（{@link #typedProps}），听他的，这边不写。两边都写的话，init 会把被盖掉的值打进日志
   */
  private Map<String, String> wants(boolean maker, Set<String> typed, boolean modemOn) {
    Map<String, String> p = new LinkedHashMap<>();
    spread(p, "model", Field.MODEL);
    if (maker) {
      put(p, "ro.product.bootimage.model", Field.MODEL);
      put(p, OPLUS_MARKET, Field.MARKET);
    } else {
      spread(p, "brand", Field.BRAND);
      spread(p, "manufacturer", Field.MAKER);
      spread(p, "device", Field.DEVICE);
      spread(p, "name", Field.PRODUCT);
      put(p, "ro.build.product", Field.DEVICE);
      put(p, "ro.product.board", Field.BOARD);
      put(p, "ro.soc.model", Field.SOC_MODEL);
      put(p, "ro.soc.manufacturer", Field.SOC_MAKER);
      put(p, "ro.build.display.id", Field.DISPLAY);
      if (!modemOn) put(p, "gsm.version.baseband", Field.BASEBAND);  // 开了的由虚拟基带自己报
    }
    put(p, "ro.product.marketname", Field.MARKET);
    put(p, "ro.serialno", Field.SERIAL);
    put(p, "ro.boot.serialno", Field.SERIAL);
    p.keySet().removeAll(typed);
    return p;
  }

  private void put(Map<String, String> p, String name, Field f) {
    if (!get(f).isEmpty()) p.put(name, get(f));
  }

  private void spread(Map<String, String> p, String what, Field f) {
    put(p, "ro.product." + what, f);
    for (String x : PARTS) put(p, "ro.product." + x + "." + what, f);
  }

  /** 改了品牌、代号、产品名：vinit 要先把指纹固定成系统原来的，不然每改一次安卓都当成升级了系统 */
  private boolean touchesFingerprint(boolean maker) {
    return !maker && !(get(Field.BRAND) + get(Field.DEVICE) + get(Field.PRODUCT)).isEmpty();
  }

  /** /id/props 的内容。modemOn：这次真的开虚拟基带（系统支持，渲染器那边也开了） */
  String props(boolean maker, Set<String> typed, boolean modemOn) {
    StringBuilder b = new StringBuilder("vmid 1\n");
    for (Map.Entry<String, String> e : wants(maker, typed, modemOn).entrySet()) b.append("prop ").append(e.getKey()).append('=').append(e.getValue()).append('\n');
    if (touchesFingerprint(maker)) b.append("fpr-keep\n");
    if (modemOn && !get(Field.IMEI).isEmpty()) b.append("imei ").append(get(Field.IMEI)).append('\n');
    if (resetIds) b.append("reset-ssaid\n");
    return b.append("end\n").toString();
  }

  /** 两台开机时有没有不一样（要不要重启才生效）。没有手机信息的按老编号比 */
  static boolean sameBoot(Identity a, Identity b, String vmId) {
    Identity x = a != null ? a : legacy(vmId), y = b != null ? b : legacy(vmId);
    return x.v.equals(y.v) && x.modem == y.modem;
  }

  // ---- 开机后 ----

  /** 一项一项比对，只打印没改成的那几项的短名（bad=…）和没法知道的（unk=…），不打印值 */
  String checkScript(boolean maker, Set<String> typed, boolean modemOn, boolean net) {
    StringBuilder b = new StringBuilder("g() { [ \"$(getprop $1)\" = \"$2\" ] || echo bad=$3; }\n");
    Map<String, String> p = wants(maker, typed, modemOn);
    String[][] one = {{"ro.product.model", "model"}, {"ro.product.brand", "brand"}, {"ro.product.manufacturer", "maker"}, {"ro.product.device", "device"},
        {"ro.product.name", "product"}, {"ro.product.board", "board"}, {"ro.product.marketname", "market"}, {"ro.soc.model", "socModel"}, {"ro.soc.manufacturer", "socMaker"},
        {"ro.build.display.id", "displayId"}, {"gsm.version.baseband", "baseband"}, {"ro.serialno", "serial"}};
    for (String[] x : one) if (p.containsKey(x[0])) b.append("g ").append(x[0]).append(' ').append(GuestShell.sq(p.get(x[0]))).append(' ').append(x[1]).append('\n');
    if (!maker && !get(Field.BOOTLOADER).isEmpty() && !typed.contains("ro.bootloader")) b.append("g ro.bootloader ").append(GuestShell.sq(get(Field.BOOTLOADER))).append(" bootloader\n");
    if (net) b.append("m=$(cat /sys/class/net/*/address 2>/dev/null)\n[ -z \"$m\" ] && echo unk=mac || case \"$m\" in *").append(get(Field.MAC)).append("*) ;; *) echo bad=mac;; esac\n");
    // 基带要过一阵才答得出来
    if (modemOn) b.append("i=; for n in 1 2 3 4 5 6; do i=$(timeout 8 cmd phone get-imei 2>/dev/null); case \"$i\" in *[0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9]*) break;; esac; sleep 3; done\n"
        + "case \"$i\" in *").append(get(Field.IMEI)).append("*) ;; *[0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9]*) echo bad=imei;; *) echo unk=imei;; esac\n");
    return GuestShell.raw(b.append("exit 0\n").toString());
  }

  /** 附加内核参数里自己写了的属性：vm.prop.x=、androidboot.serialno=（命令行先设，文件盖不住）、androidboot.bootloader= */
  static Set<String> typedProps(Iterable<String> extra) {
    Set<String> s = new LinkedHashSet<>();
    for (String a : extra) {
      String k = RunMode.argKey(a);
      if (k.startsWith("vm.prop.")) s.add(k.substring(8));
    }
    if (RunMode.hasKey(extra, "androidboot.serialno")) Collections.addAll(s, "ro.serialno", "ro.boot.serialno");
    if (RunMode.hasKey(extra, "androidboot.bootloader")) s.add("ro.bootloader");
    return s;
  }

  /** 附加内核参数里自己写的序列号，给日志打码用。太短的不算：会把日志里不相干的字也盖掉 */
  static Set<String> typedSerials(Iterable<String> extra) {
    Set<String> s = new LinkedHashSet<>();
    for (String a : extra) {
      String k = RunMode.argKey(a), v = a.substring(Math.min(a.length(), k.length() + 1)).replace("\"", "");
      if (k.endsWith("serialno") && v.length() >= 4) s.add(v);
    }
    return s;
  }

  /** /data 换成了旧的（恢复快照、导出快照）：自己填的设备名跟着退回去了，下次开机再写一次 */
  void olderData() {
    if (!get(Field.NAME).isEmpty()) nameDone = "";
  }

  // 系统自己的默认设备名就是它原来的型号或市场名。build.prop 里还查得到：我们改的接在后面，原来的那行没删
  private static final String OWN_NAMES = "cat /system/build.prop /system_ext/etc/build.prop /vendor/build.prop /odm/etc/build.prop /odm/build.prop /product/etc/build.prop /product/build.prop"
      + " /my_*/build.prop /my_*/etc/build.prop 2>/dev/null | grep -E '^ro\\.(product|vendor)\\..*(model|market\\.?(en)?name)=' | cut -d= -f2-";

  /**
   * 设备名：自己填了的，写一次，以后在虚拟机里改了就不再动；没填的跟着型号，只换掉还是默认的那个（系统自己的、内置机型的、
   * App 上次写的）。没什么可做的返回 null。写好以后打印 name=…，存进 {@link #nameDone}；看着像用户自己起的不动，打印 kept
   */
  String nameScript() {
    String want = get(Field.NAME);
    if (want.isEmpty() && get(Field.MODEL).isEmpty() && nameDone.isEmpty() || !want.isEmpty() && want.equals(nameDone)) return null;
    String b = want.isEmpty() ? "w=$(getprop ro.product.model)\n" : "w=" + GuestShell.sq(want) + "\n";
    b += "c=$(timeout 10 settings get global device_name) || exit 1\n";
    if (want.isEmpty()) {
      Set<String> ours = new LinkedHashSet<>();
      if (!nameDone.isEmpty()) ours.add(nameDone);
      for (DeviceModels.Model m : DeviceModels.ALL) Collections.addAll(ours, m.model, m.title);
      StringBuilder l = new StringBuilder();
      for (String s : ours) l.append('|').append(GuestShell.sq(s));
      b += "case \"$c\" in null|''|sdk_*|'Android SDK built'*|AOSP*|*GSI*|[Ee]mulator*|\"$w\"" + l + ") ;;\n*) " + OWN_NAMES + " | grep -qxF -e \"$c\" || { echo kept; exit 0; };;\nesac\n";
    }
    return GuestShell.raw(b + "[ -n \"$w\" ] || exit 1\n[ \"$c\" = \"$w\" ] || timeout 10 settings put global device_name \"$w\" || exit 1\necho \"name=$w\"\n");
  }

  // ---- 日志打码 ----

  static final String HIDDEN = "（已隐去）";
  private static final Pattern ARG = Pattern.compile("((?:serialno|[ ,]mac)=|-mac )[^\\s,（]+");

  /** init 说一条属性被盖掉、设不上时，值写在后面的引号里：'ro.serialno':'…' with new value '…'、'ro.serialno' to '…'。后面的文件名留着 */
  private static final Pattern QUOTED = Pattern.compile("(?<=serialno'.{1,160})'(?!/)[^']*'");

  /** 把这台的编号从文字里拿掉：序列号、网卡地址、IMEI，连同以前用过的 */
  static final class Mask {
    static final Mask NONE = new Mask(Collections.<String>emptyList());
    private final List<String> all;
    private final Pattern re;

    private Mask(List<String> all) {
      this.all = all;
      StringBuilder b = new StringBuilder();
      for (String s : all) b.append(b.length() > 0 ? "|" : "").append(Pattern.quote(s));
      re = all.isEmpty() ? null : Pattern.compile("(?<![A-Za-z0-9])(?:" + b + ")(?![A-Za-z0-9])");
    }

    static Mask of(Identity x) {
      return of(x, Collections.<String>emptySet());
    }

    /** typed：{@link #typedSerials} */
    static Mask of(Identity x, Set<String> typed) {
      Set<String> l = new LinkedHashSet<>(typed);
      List<String> from = new ArrayList<>(x.past);
      for (Field f : new Field[] {Field.SERIAL, Field.MAC, Field.IMEI}) from.add(x.get(f));
      for (String s : from) {
        if (s.isEmpty()) continue;
        l.add(s);
        if (Field.IMEI.re.matcher(s).matches()) l.add(s.substring(0, 14));
        if (!Field.MAC.re.matcher(s).matches()) continue;
        l.add(s.toUpperCase(Locale.ROOT));
        l.add(s.replace(":", ""));
        l.add(eui64(s));
      }
      return new Mask(new ArrayList<>(l));
    }

    String hide(String s) {
      if (s.contains("serialno=") || s.contains("mac")) s = ARG.matcher(s).replaceAll("$1" + HIDDEN);
      if (s.contains("serialno'")) s = QUOTED.matcher(s).replaceAll("'" + HIDDEN + "'");
      if (re == null) return s;
      for (String x : all) if (s.contains(x)) return re.matcher(s).replaceAll(Matcher.quoteReplacement(HIDDEN));
      return s;
    }

    /** 一行一行打码再写给 out。用完要 flush，最后一行才出得去 */
    java.io.OutputStream stream(java.io.OutputStream out) {
      return new java.io.OutputStream() {
        private final java.io.ByteArrayOutputStream line = new java.io.ByteArrayOutputStream();

        @Override
        public void write(int b) throws java.io.IOException {
          line.write(b);
          if (b == '\n' || line.size() > 1 << 16) flush();
        }

        @Override
        public void flush() throws java.io.IOException {
          // 一个字节一个字符来回：日志里不是 UTF-8 的字节也原样留着
          java.nio.charset.Charset raw = java.nio.charset.StandardCharsets.ISO_8859_1;
          String s = new String(line.toByteArray(), raw), h = hide(s);
          line.reset();
          out.write(h.equals(s) ? s.getBytes(raw) : h.replace(HIDDEN, GuestShell.raw(HIDDEN)).getBytes(raw));
        }
      };
    }
  }

  /** 用这个网卡地址算出来的 IPv6 后半截，能倒推出地址 */
  private static String eui64(String mac) {
    String[] p = mac.split(":");
    int a = Integer.parseInt(p[0], 16) ^ 2;
    int[] g = {a << 8 | Integer.parseInt(p[1], 16), Integer.parseInt(p[2], 16) << 8 | 0xff, 0xfe00 | Integer.parseInt(p[3], 16), Integer.parseInt(p[4] + p[5], 16)};
    return String.format(Locale.ROOT, "%x:%x:%x:%x", g[0], g[1], g[2], g[3]);
  }
}
