package com.xycs.vmbench;

import android.content.SharedPreferences;

/**
 * 一次性：184 的内核一写满 16 MB 就崩（补丁 0235 调错了函数），{@link BadBoots} 会把当时开着的加速当成原因，一样一样自动关掉。升上来时把自动关掉的放回原来那一档。
 * 用户自己关的不动：自己动过开关，「自动关掉」的话就已经抹掉了。真有问题的，再没开好两次还会自己关。
 */
final class Undo184 {
  private Undo184() {}

  static void run(SharedPreferences p) {
    if (p.getBoolean("undo184", false)) return;
    SharedPreferences.Editor e = p.edit().putBoolean("undo184", true);
    String direct = take(p, e, RunMode.DIRECT_PREF), maker = take(p, e, MakerBoost.PREF);
    if (direct != null) e.putInt(RunMode.DIRECT_PREF, level(direct, RunMode.DIRECT_NAME, 2));
    if (maker != null) e.putInt(MakerBoost.PREF, level(maker, MakerBoost.NAME, MakerBoost.MAX));
    for (String k : new String[] {MakerBoost.STOCK_PREF, CommonTune.PREF, MemCap.PREF}) if (take(p, e, k) != null) e.putBoolean(k, true);
    take(p, e, "makerExtras");
    if (p.getInt(MemFlow.BAD_PREF, 0) >= MemFlow.MAX_BAD) e.putBoolean(MemFlow.PREF, true).putBoolean(MemCap.PREF, true);
    e.remove(MemFlow.BAD_PREF);
    if (p.getBoolean(MemGive.PREF_OFF, false)) e.putBoolean(MemGive.PREF, true).remove(MemGive.PREF_OFF);
    e.commit();
  }

  /** 自动关掉时说的话，没关是 null；连次数一起清掉 */
  private static String take(SharedPreferences p, SharedPreferences.Editor e, String name) {
    String s = p.getString(name + "Off", null);
    e.remove(name + "Off").remove(name + "Bad").remove(name + "Booting");
    return s;
  }

  /** 关掉时开的是哪一档：那句话里写着 */
  private static int level(String said, String[] names, int other) {
    for (int i = names.length - 1; i > 0; i--) if (said.contains(names[i])) return i;
    return other;
  }
}
