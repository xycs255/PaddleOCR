package com.xycs.vmbench;

import android.content.SharedPreferences;
import android.os.SystemClock;

/**
 * 还在试的功能，带着它开机连着几次没开好就该自动关掉：这里只数次数、记住关掉时说的话，关什么由用它的人做
 * （{@link MakerBoost}、{@link DirectMap}、{@link CommonTune}、{@link MakerExtras}）。没到桌面、整个 App 没了、到了桌面以后内核出错停了，都算一次；
 * 手机杀的、用户一会儿就停掉的不算；好好开到桌面、好好停了就从头数。
 */
final class BadBoots {
  static final int MAX = 2;
  /** 连着几次没开好就关；{@link MakerExtras} 头一次带着的，一次就算 */
  int max = MAX;
  /** 用户自己停的：等了这么久还没到桌面，也算没开起来 */
  static final long WAITED_MS = 90_000;

  private final SharedPreferences prefs;
  /** 设置名的开头，后面接 Bad（坏了几次）、Off（自动关掉时说的话）、Booting（正带着哪一档开机） */
  private final String name;
  /** 这次开机带的是哪一档；0 = 没带 */
  private int now;
  /** 到桌面以前记着的坏次数：好好停了就作废，又出错停了接着数 */
  private int before;
  private long began;

  BadBoots(SharedPreferences prefs, String name) {
    this.prefs = prefs;
    this.name = name;
  }

  int now() {
    return now;
  }

  /** 这次开机不带它 */
  void without() {
    now = 0;
    prefs.edit().remove(name + "Booting").apply();
  }

  /** 这次带着第 level 档开机 */
  void begin(int level) {
    now = level;
    before = 0;
    began = SystemClock.elapsedRealtime();
    prefs.edit().putInt(name + "Booting", level).commit();  // 手机可能跟着一起重启，不等
  }

  /** 上一次带着它没开好 */
  boolean warned() {
    return prefs.getInt(name + "Bad", 0) > 0;
  }

  /** 自动关掉时说的话；没有是 null */
  String off() {
    return prefs.getString(name + "Off", null);
  }

  /** 已经关掉了，记住为什么 */
  void off(String text) {
    prefs.edit().remove(name + "Bad").putString(name + "Off", text).apply();
  }

  /** 用户自己选过了：从头数，以前自动关掉的事也不提了 */
  void forget() {
    prefs.edit().remove(name + "Bad").remove(name + "Off").apply();
  }

  /** 到桌面了：前面没开好的先不算了，除非这次接着内核出错停 */
  void reached() {
    if (now == 0) return;
    before = prefs.getInt(name + "Bad", 0);
    prefs.edit().remove(name + "Booting").remove(name + "Bad").apply();
  }

  /**
   * 虚拟机停了。desktop = 到过桌面；asked = 用户停的；crash = 内核自己出错停的；innocent = 手机杀的，或者已经知道是别的弄的。
   * 该关掉了就返回为什么，不用是 null
   */
  String ended(boolean desktop, boolean asked, boolean crash, boolean innocent) {
    int n = now;
    now = 0;
    if (n == 0) return null;
    prefs.edit().remove(name + "Booting").commit();
    if (innocent) return null;
    if (!desktop) return asked && SystemClock.elapsedRealtime() - began < WAITED_MS ? null : count("没开到桌面");
    if (!crash || asked) return null;
    prefs.edit().putInt(name + "Bad", before).apply();
    return count("开着时内核出错停了");
  }

  /** App 刚起来：上次带着第几档开机，还没到桌面整个 App 就没了；没有是 0 */
  int left() {
    return prefs.getInt(name + "Booting", 0);
  }

  /** App 刚起来，{@link #left} 不是 0 时怎么算。返回的和 {@link #ended} 一样 */
  String killed(boolean innocent) {
    int n = left();
    if (n == 0) return null;
    prefs.edit().remove(name + "Booting").apply();
    return innocent ? null : count("没开到桌面，整个 App 就没了");
  }

  private String count(String how) {
    int bad = prefs.getInt(name + "Bad", 0) + 1;
    if (bad >= max) return (bad == 1 ? "头一次带着就没开好（" : "连着 " + bad + " 次没开好（这次") + how + "），自动关掉了，不确定是不是它的错";
    prefs.edit().putInt(name + "Bad", bad).apply();
    return null;
  }
}
