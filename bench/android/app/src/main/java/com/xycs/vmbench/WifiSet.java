package com.xycs.vmbench;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * 一台虚拟机的 Wi-Fi：用不用、叫什么名字、按不按流量计费，加上最近几次连得怎样（config.json 的 wifi）。
 * 名字、密码、热点地址都是随机生成的，或者用户自己写的；从来不读真手机的 Wi-Fi。改的时候用 {@link VmStore#wifi} 换一份新的，不直接改字段。
 */
final class WifiSet {
  /** 联网方式：AUTO = 按系统（{@link #byDefault}） */
  static final String AUTO = "", ON = "wifi", ETH = "eth";
  static final String WPA2 = "wpa2", OPEN = "open";
  /** 按流量计费：跟着手机 / 不计费 / 计费 / 不管（由用户在虚拟机里自己设） */
  static final String PHONE = "phone", NO = "no", YES = "yes", KEEP = "keep";
  static final List<String> METERS = Arrays.asList(PHONE, NO, YES, KEEP);
  /** 连续这么多次开机没连上就改用以太网 */
  static final int TRIES = 2;
  private static final int PAST = 12;
  private static final SecureRandom RND = new SecureRandom();

  String mode = AUTO, ssid, pass, bssid, sec = WPA2, meter = PHONE;
  /** 连续几次开机没连上；那是哪个版本的 App（换了版本重新试）；最近一次为什么 */
  int fails, failVer;
  String why = "";
  /** 上次带着 Wi-Fi 没开到桌面：下一次先不带，免得自动恢复怪错了别的东西 */
  boolean skip;
  /** 现在的 /data 里连成过；{@link #had} 是那时的名字，改名以后要忘掉它 */
  boolean joined;
  String had = "";
  /** 虚拟机里的 Wi-Fi 是 App 关的（退回以太网时），不是用户关的 */
  boolean appOff;
  /** 用过的名字、密码、热点地址：旧日志里还有，导出时要打码 */
  final Set<String> past = new LinkedHashSet<>();

  private WifiSet() {}

  static WifiSet fresh() {
    WifiSet w = new WifiSet();
    w.renew();
    return w;
  }

  /** 换新的名字、密码、热点地址；had 留着：/data 里存的还是旧的那个 */
  void renew() {
    keepPast();
    ssid = String.format(Locale.ROOT, "Home-%04X", RND.nextInt(1 << 16));
    StringBuilder p = new StringBuilder();
    for (int i = 0; i < 10; i++) p.append((char) ('0' + RND.nextInt(10)));
    pass = p.toString();
    bssid = randomBssid();
  }

  void keepPast() {
    if (ssid == null) return;
    past.addAll(Arrays.asList(ssid, pass, bssid));
    while (past.size() > PAST) past.remove(past.iterator().next());
  }

  /** 首字节最低两位是 10：自己定的、单播的。厂商号对不上任何路由器，应用拿它查不到位置 */
  private static String randomBssid() {
    byte[] b = new byte[6];
    RND.nextBytes(b);
    b[0] = (byte) (b[0] & 0xfc | 2);
    StringBuilder s = new StringBuilder();
    for (byte x : b) s.append(s.length() > 0 ? ":" : "").append(String.format("%02x", x & 0xff));
    return s.toString();
  }

  /** 不能和网卡地址、网关地址一样 */
  void bssidApart(String mac) {
    while (bssid.equalsIgnoreCase(mac) || bssid.equals("5a:94:ef:e4:0c:dd")) bssid = randomBssid();
  }

  // ---- 能写什么 ----

  /** 名字能不能用：能用返回 null，不能用返回原因 */
  static String badName(String s) {
    if (s == null || s.isEmpty()) return "名字不能空着。";
    if (s.getBytes(StandardCharsets.UTF_8).length > 32) return "太长了：最多 32 个字母，或者 10 个汉字。";
    if (!s.equals(new String(s.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8))) return "里面有写不出来的字。";
    for (int i = 0; i < s.length(); i++) if (Character.isISOControl(s.charAt(i))) return "不能有换行这样的控制字符。";
    return s.trim().equals(s) ? null : "开头和结尾不能是空格。";
  }

  static String badPass(String s) {
    if (s == null || s.length() < 8 || s.length() > 63) return "密码要 8 到 63 位。";
    for (int i = 0; i < s.length(); i++) if (s.charAt(i) < 0x20 || s.charAt(i) > 0x7e) return "密码只能用英文字母、数字和符号。";
    return null;
  }

  static boolean goodBssid(String s) {
    return s != null && s.matches("[0-9a-f][26ae](:[0-9a-f]{2}){5}");
  }

  // ---- 用不用 ----

  /** 这个系统默认用 Wi-Fi：原版安卓 14、安卓 14 以上的厂商系统。别的导入系统没有把握，先用以太网，可以自己选 */
  static boolean byDefault(boolean stock, boolean maker, int api) {
    return stock || maker && api >= 34;
  }

  /** 安卓 10 的 cmd wifi 没有连接这个命令；api = 0 是原版安卓 14 或者看不出来 */
  static boolean can(int api) {
    return api == 0 || api >= 30;
  }

  /** 用户要的（或者默认的）是 Wi-Fi，不管最近连没连上 */
  boolean wanted(boolean def, int api) {
    return can(api) && (mode.equals(ON) || mode.equals(AUTO) && def);
  }

  /** 连着几次没连上，改用以太网了。换了 App 版本就再试 */
  boolean gaveUp(int ver) {
    return fails >= TRIES && failVer == ver;
  }

  void failed(String because, int ver, boolean atOnce) {
    fails = atOnce ? TRIES : failVer == ver ? fails + 1 : 1;
    failVer = ver;
    why = because;
  }

  /** 用户改了设置、点了「再试一次」 */
  void again() {
    fails = 0;
    why = "";
    skip = false;
  }

  /** /data 清空了：里面存的网络没了，关着的 Wi-Fi 也回到默认 */
  void dataGone() {
    had = "";
    olderData();
    again();
  }

  /** /data 换成了以前的：里面的 Wi-Fi 是开是关说不准，下次开机先打开 */
  void olderData() {
    joined = appOff = false;
  }

  // ---- 交给内核 ----

  /** 内核参数。名字用十六进制：里面有空格、中文也不会被拆开 */
  List<String> args() {
    return new ArrayList<>(Arrays.asList("um_wifi.ssid=" + hex(ssid), "um_wifi.bssid=" + bssid, "um_wifi.sec=" + (sec.equals(OPEN) ? 0 : 1)));
  }

  static String hex(String s) {
    StringBuilder b = new StringBuilder();
    for (byte x : s.getBytes(StandardCharsets.UTF_8)) b.append(String.format("%02x", x & 0xff));
    return b.toString();
  }

  /** 日志里要遮住的：名字（连同十六进制的写法）、密码、热点地址，用过的也算。两个字母以内的名字不遮，不然满篇都是遮住的 */
  Set<String> secrets() {
    Set<String> from = new LinkedHashSet<>(past), l = new LinkedHashSet<>();
    from.addAll(Arrays.asList(ssid, pass, bssid, had));
    for (String s : from) {
      if (s.isEmpty()) continue;
      l.add(hex(s));
      if (s.getBytes(StandardCharsets.UTF_8).length < 3) continue;
      l.add(s);
      l.add(GuestShell.raw(s));  // 虚拟机写的文件是一个字节一个字符地过一遍的
      if (goodBssid(s)) l.add(s.toUpperCase(Locale.ROOT));
    }
    return l;
  }

  boolean clashes(WifiSet o) {
    return o != null && o != this && (ssid.equals(o.ssid) || bssid.equals(o.bssid));
  }

  // ---- 存取 ----

  WifiSet copy() {
    try {
      return load(json());
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  JSONObject json() throws JSONException {
    return new JSONObject().put("mode", mode).put("ssid", ssid).put("pass", pass).put("bssid", bssid).put("sec", sec).put("meter", meter)
        .put("fails", fails).put("failVer", failVer).put("why", why).put("skip", skip).put("joined", joined).put("had", had).put("appOff", appOff)
        .put("past", new JSONArray(past));
  }

  /** 备份谁都能改，配置文件也可能坏：每一项都重新查，不对的换成新的 */
  static WifiSet load(JSONObject o) {
    WifiSet w = fresh();
    w.mode = one(o, "mode", AUTO, ON, ETH);
    w.sec = one(o, "sec", WPA2, OPEN);
    w.meter = one(o, "meter", PHONE, NO, YES, KEEP);
    String s = o.optString("ssid"), p = o.optString("pass"), b = o.optString("bssid"), h = o.optString("had");
    if (badName(s) == null) w.ssid = s;
    if (badPass(p) == null) w.pass = p;
    if (goodBssid(b)) w.bssid = b;
    if (badName(h) == null) w.had = h;
    w.fails = Math.max(0, Math.min(TRIES, o.optInt("fails")));
    w.failVer = o.optInt("failVer");
    String y = o.optString("why").replaceAll("\\p{Cntrl}", " ");
    w.why = y.length() > 200 ? y.substring(0, 200) : y;
    w.skip = o.optBoolean("skip");
    w.joined = o.optBoolean("joined");
    w.appOff = o.optBoolean("appOff");
    JSONArray a = o.optJSONArray("past");
    for (int i = 0; a != null && i < a.length() && i < PAST; i++) if (badName(a.optString(i)) == null || badPass(a.optString(i)) == null) w.past.add(a.optString(i));
    return w;
  }

  private static String one(JSONObject o, String k, String... ok) {
    String v = o.optString(k);
    return Arrays.asList(ok).contains(v) ? v : ok[0];
  }
}
