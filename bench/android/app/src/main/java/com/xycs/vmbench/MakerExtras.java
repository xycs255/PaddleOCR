package com.xycs.vmbench;

import android.content.SharedPreferences;
import java.util.ArrayList;
import java.util.List;

/**
 * 厂商系统平常开机时带的三样开关：跟着手机的屏幕刷新、编译 bpf 程序、虚拟电池。v169 以前这三样在厂商系统里打开了也没带上，
 * 以前打开过的人升级以后会突然生效，而厂商系统没开成不会自动换方式再开，所以这里单独看着。「合成多留一个周期」写错会开不了机，也归这里管，后来的「应用优先用核」「图层直接在手机上合成」「视频硬件解码」「底层分区」「不申请远程证书」一样：
 *
 * <p>头一次没开成，就放下这台没带着到过桌面的那几样，并且马上自己再开一次；带着的都到过桌面的，连着 {@link BadBoots#MAX} 次才算，全放下。
 * 只是厂商系统不带，不改用户的开关（原版系统照带）；用户再动一次其中哪个开关就重新试。安全模式不带，所以那条退路和 v169 一样。
 *
 * <p>传感器、相机（v186）是每台自己选的，放下也只管这一台（{@link #OWN}）；别的几样是整个 App 一份。
 */
final class MakerExtras {
  static final int VSYNC = 1, JIT = 2, BATTERY = 4, SF = 8, TOP = 16, COMPOSE = 32, MEDIA = 64, PARTS = 128, RKP = 256, SENSORS = 512, CAMERA = 1024;
  /** 每台自己选的；别的是 {@link #SHARED} */
  private static final int OWN = SENSORS | CAMERA, SHARED = RKP * 2 - 1;
  /** 日志里的开头 */
  static final String TAG = "厂商系统的几个开关：";
  private static final String PREF = "makerExtras", OK = PREF + "Ok", FIRST = PREF + "First",
      /** 放下了 SHARED 里的哪几样；有 Off 没有它是 v185 以前记的，那时一放就是全部 */
      BITS = PREF + "OffBits",
      /** 每台放下了 OWN 里的哪几样；正带着开机的是哪台 */
      OFF_VM = PREF + "OffVm", VM = PREF + "Vm";

  private final SharedPreferences prefs;
  private final BadBoots bad;
  private String vm;

  MakerExtras(SharedPreferences prefs) {
    this.prefs = prefs;
    bad = new BadBoots(prefs, PREF);
    vm = prefs.getString(VM, "");
  }

  /** 整个 App 一份的那几样，没有因为开不成先放下 */
  boolean allowed() {
    return bad.off() == null;
  }

  /** 整个 App 一份的里面，bit 这样没放下 */
  boolean allowed(int bit) {
    return bad.off() == null || (prefs.getInt(BITS, SHARED) & bit) == 0;
  }

  /** 这台可以带 bit 这样 */
  boolean allowed(VmConfig c, int bit) {
    return (bit & OWN) == 0 ? allowed(bit) : (of(OFF_VM, c.id) & bit) == 0;
  }

  /** 整个 App 一份的那几样放下了的话，为什么；没有是 null */
  String off() {
    return bad.off();
  }

  /** 接在这几个开关说明后面的 */
  String note() {
    return "。厂商系统只在同址模式里带" + (allowed() ? "，头一次带着没开到桌面就先不带" : "。" + bad.off());
  }

  /** 用户动了其中一个开关：重新试 */
  void forget() {
    bad.forget();
    prefs.edit().remove(BITS).apply();
  }

  /** 用户给这台重新打开了传感器或者相机：只重新试它 */
  void forget(VmConfig c, int bit) {
    if (!allowed(c, bit)) put(OFF_VM, c.id, of(OFF_VM, c.id) & ~bit);
  }

  /** 这次开机带了哪几样（没带是 0） */
  void begin(VmConfig c, int with) {
    if (with == 0) {
      bad.without();
      return;
    }
    vm = c.id;
    prefs.edit().putString(VM, vm).putBoolean(FIRST, (with & ~proven(vm)) != 0).commit();
    bad.begin(with);
  }

  private int proven(String id) {
    return of(OK, id);
  }

  /** 一台一段的「id:位」，逗号隔开（v185 以前的 OK 只有一段，照样认） */
  private int of(String key, String id) {
    for (String s : prefs.getString(key, "").split(",")) {
      String[] w = s.split(":");
      try {
        if (w.length == 2 && w[0].equals(id)) return Integer.parseInt(w[1]);
      } catch (NumberFormatException e) {
        return 0;
      }
    }
    return 0;
  }

  private void put(String key, String id, int bits) {
    List<String> l = new ArrayList<>();
    for (String s : prefs.getString(key, "").split(",")) if (!s.isEmpty() && !s.startsWith(id + ":")) l.add(s);
    if (bits != 0) l.add(id + ":" + bits);
    prefs.edit().putString(key, String.join(",", l)).apply();
  }

  /** 没开成的话怪哪几样：有没到过桌面的就是它们，不连累早就好用的 */
  private int blamed(int with) {
    int fresh = prefs.getBoolean(FIRST, true) ? with & ~proven(vm) : 0;
    return fresh != 0 ? fresh : with;
  }

  boolean active() {
    return bad.now() != 0;
  }

  /** 带着的里面有这台没带着到过桌面的 */
  boolean first() {
    return active() && prefs.getBoolean(FIRST, true);
  }

  /** 这次没开成的话，要放下的那几样的名字 */
  String names() {
    return names(blamed(bad.now()));
  }

  private static String names(int with) {
    List<String> l = new ArrayList<>();
    if ((with & VSYNC) != 0) l.add("「" + PhoneVsync.TITLE + "」");
    if ((with & JIT) != 0) l.add("「" + RunMode.JIT_TITLE + "」");
    if ((with & BATTERY) != 0) l.add("「" + GuestDefaults.BATTERY_TITLE + "」");
    if ((with & SF) != 0) l.add("「" + SfTiming.TITLE + "」");
    if ((with & TOP) != 0) l.add("「" + VmEngine.TOP_SHARE_TITLE + "」");
    if ((with & COMPOSE) != 0) l.add("「" + VmGfx.ONE_GO_TITLE + "」");
    if ((with & MEDIA) != 0) l.add("「" + HwVideo.Say.TITLE + "」");
    if ((with & PARTS) != 0) l.add("「" + Parts.TITLE + "」");
    if ((with & RKP) != 0) l.add("「" + VmEngine.RKP_TITLE + "」");
    if ((with & SENSORS) != 0) l.add("「传感器」");
    if ((with & CAMERA) != 0) l.add("「相机」");
    return String.join("、", l);
  }

  void reached() {
    if (!active()) return;
    bad.reached();
    put(OK, vm, proven(vm) | bad.now());
    prefs.edit().putBoolean(FIRST, false).apply();
  }

  /** 虚拟机停了，参数和 {@link BadBoots#ended} 一样。返回放下它们时要说的话，没有是 null */
  String ended(boolean desktop, boolean asked, boolean crash, boolean innocent) {
    int n = bad.now();
    bad.max = prefs.getBoolean(FIRST, true) ? 1 : BadBoots.MAX;
    return off(n, bad.ended(desktop, asked, crash, innocent));
  }

  /** App 刚起来：上次带着它们开机，还没到桌面整个 App 就没了 */
  String killed(boolean innocent) {
    int n = bad.left();
    bad.max = prefs.getBoolean(FIRST, true) ? 1 : BadBoots.MAX;
    return off(n, bad.killed(innocent));
  }

  private String off(int with, String how) {
    if (how == null) return null;
    int drop = blamed(with), shared = drop & SHARED;
    String t = "厂商系统带着" + names(drop) + (shared == 0 ? how.replace("自动关掉了", "以后这台先不带") + "。想再试，在「隐私权限」里再选一次"
        : how.replace("自动关掉了", "以后厂商系统先不带") + "；原版系统照旧。想再试，把其中一项关掉再打开");
    if (shared != 0) {
      prefs.edit().putInt(BITS, shared | (allowed() ? 0 : prefs.getInt(BITS, SHARED))).apply();
      bad.off(t);
    } else {
      prefs.edit().remove(PREF + "Bad").apply();  // 剩下的从头数
    }
    if ((drop & OWN) != 0) put(OFF_VM, vm, of(OFF_VM, vm) | drop & OWN);
    return t;
  }
}
