package com.xycs.vmbench;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 每次开机往日志里写一行「这次带没带」：有好几样是看情况自己定带不带的（通用加速、几个开关、震动……），以前没带的时候什么都不说。
 * v169 的震动、厂商系统里打开了没生效的三个开关，就是这么过了好几版没人发现。诊断摘要的「启动信息」里有这一行（LogDigest.INFO_KEYS）。
 *
 * <p>带没带只看最后的命令行，不看「打算带」。加新的可选功能，要在 VmEngine.carried 里加一项。
 */
final class Carried {
  static final String TAG = "这次带没带：";
  /** 摘要里最多留这么长 */
  static final int MAX = 700;

  private final List<String> with = new ArrayList<>();
  /** 没带的按原因合在一起，短一些 */
  private final Map<String, List<String>> without = new LinkedHashMap<>();

  /** given = 命令行里有它；why = 没有的话为什么 */
  Carried add(String name, boolean given, String why) {
    if (given) with.add(clean(name));
    else without.computeIfAbsent(clean(why == null || why.isEmpty() ? "原因不明" : why), k -> new ArrayList<>()).add(clean(name));
    return this;
  }

  /** 摘要按「名字：」认别的行，这一行里不能有 */
  private static String clean(String s) {
    return s.replace('：', '，').replace('\n', ' ');
  }

  /** 第一个不是 null 的；都是 null 就是 null */
  static String first(String... why) {
    for (String w : why) if (w != null) return w;
    return null;
  }

  String line() {
    StringBuilder b = new StringBuilder(TAG).append("带了 ").append(with.isEmpty() ? "（没有）" : String.join("、", with));
    String sep = "。没带 ";
    for (Map.Entry<String, List<String>> e : without.entrySet()) {
      b.append(sep).append(String.join("、", e.getValue())).append("（").append(e.getKey()).append("）");
      sep = "，";
    }
    return b.toString();
  }
}
