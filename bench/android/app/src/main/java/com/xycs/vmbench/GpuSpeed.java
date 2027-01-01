package com.xycs.vmbench;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * 「分块快不快」：同样的画面，显卡分块画（gmem）和不分块、直接画到内存（sysmem）各要多久。只量快慢，不改任何设置；哪种显卡默认分块见 {@link GpuPass#TILED}。
 *
 * <p>流程和「GPU 直通测试」同一套（{@link GpuCheck}，kind = SPEED），只有手机上那一步：虚拟机里画的也是这块 GPU，再量一遍要改 init、多开一次机，没做。
 * 量和下结论都在 gpu-hello（speed.h）里；这里只把它的话翻成人话。
 */
final class GpuSpeed {
  static final String TITLE = "分块快不快", FILE = "gpuspeed.txt";
  /** 量多久。准备和收尾另算几秒 */
  static final int MS = 60_000;
  static final String LIMIT = "只量快慢，不看画得对不对，也量不到费不费电。";
  static final String NOTE = "快 30% 就是显卡每帧少用三成时间。快慢以「不停地画」那几行为准；一秒 120 帧时显卡会降频，那几行只作参考。"
      + "「模糊」是每一小步都强制分块，算分块最吃亏的情形，真用起来不一定慢这么多。" + LIMIT
      + "会不会花屏看「" + GpuCheck.GLYPH_TITLE + "」，它没说改好，就把这台的「分块画」选成「关」。「驱动调试选项」里填的词不算在内。没在虚拟机里量。";
  /** 一共几轮（speed.h 的 SP_ROUNDS）。没画够的轮不算，少于五轮不下结论 */
  private static final String ROUNDS = "6";

  private static final String[][] SCENES = {{"list", "列表"}, {"shade", "半透明叠层"}, {"blur", "模糊"}};
  private static final String[][] PACES = {{"busy", "不停地画"}, {"paced", "一秒 120 帧"}};

  /** 接在测试程序和驱动后面的参数。host = {宽, 高, …}，手机屏幕多大就按多大画；太怪的不带，用它默认的 1440x3168 */
  static List<String> args(int[] host) {
    List<String> l = new ArrayList<>(Arrays.asList("--speed-only"));
    if (host != null && host.length > 1 && Math.min(host[0], host[1]) >= 128 && Math.max(host[0], host[1]) <= 4096) Collections.addAll(l, "--size", host[0] + "x" + host[1]);
    Collections.addAll(l, "--speed-ms", String.valueOf(MS));
    return l;
  }

  private static String value(GpuCheck.Part p, String step, String key) {
    return GpuCheck.value(p, "speed" + step, key);
  }

  private static String name(String[][] of, String key) {
    for (String[] s : of) if (s[0].equals(key)) return s[1];
    return key;
  }

  /** 「快 30%」「慢 10%」「差不多」「说不准」「没量够」 */
  private static String verdict(String say) {
    if (say.matches("fast:\\d+")) return "快 " + say.substring(5) + "%";
    if (say.matches("slow:\\d+")) return "慢 " + say.substring(5) + "%";
    return say.equals("same") ? "差不多" : say.equals("few") ? "没量够" : say.equals("split") ? "说不准（两种节奏正好相反）" : "说不准";
  }

  /** 分块比不分块：每样一句；一样也没量出来是空串 */
  private static String said(GpuCheck.Part p) {
    List<String> l = new ArrayList<>();
    boolean any = false;
    for (String[] s : SCENES) {
      String v = value(p, "", s[0]);
      if (v.isEmpty()) return "";
      any |= !v.equals("few");
      l.add(s[1] + verdict(v));
    }
    return any ? "分块画：" + String.join("，", l) : "";
  }

  /** 没量完的原因；量完了、连那一行都没有就是 null（后一种由 GpuCheck 按退出码说） */
  static String trouble(GpuCheck.Part p) {
    String reason = value(p, "", "reason"), err = value(p, "", "err"), at = value(p, "", "when"), info = value(p, "", "info");
    String how = value(p, "", "mode").equals("sysmem") ? "不分块" : "分块";
    switch (reason) {
      case "": break;
      case "not_turnip": return "驱动不是直通用的那个，没有分块不分块可以选";
      case "no_timestamp": return "显卡不给计时，量不了";
      case "not_gmem": return "驱动没有照着分块画，比不了";
      case "not_sysmem": return "驱动没有照着不分块画，比不了";
      case "mixed": return "驱动只有一部分照着做，快慢说不准";
      default: return "量不了（" + reason + "）";
    }
    if (!err.isEmpty()) {
      String[] w = at.split("\\.");
      return how + (w.length == 2 && !name(SCENES, w[0]).equals(w[0]) ? "画" + name(SCENES, w[0]) + "的时候" : "的那边还没开始画就")
          + (err.equals("hang") ? "卡死了" : err.equals("crash") ? "崩溃了" : "出错了（" + err + "）");
    }
    return info.equals("few") ? "画得太慢，一样也没量够" : null;
  }

  /** 结论，一句大白话 */
  static String summary(GpuCheck.Part p) {
    String s = said(p);
    if (p.state == GpuCheck.OK) return s.isEmpty() ? "没量出来" : s;
    return "没量完：" + p.why + (s.isEmpty() ? "" : "。停之前量到的，" + s);
  }

  /** 附的数，每样每种节奏一行。没量到的不写 */
  static List<String> rows(GpuCheck.Part p) {
    List<String> l = new ArrayList<>();
    for (String[] s : SCENES)
      for (String[] w : PACES) {
        String at = "." + s[0] + "." + w[0], say = value(p, at, "say"), gain = value(p, at, "gain"), noise = value(p, at, "noise");
        String[] gm = value(p, at, "gm").split("/"), sys = value(p, at, "sys").split("/"), hz = value(p, at, "mhz").split("/"), over = value(p, at, "over").split("/"), n = value(p, at, "frames").split("/");
        if (say.isEmpty() || say.equals("few") || gm.length != 2 || sys.length != 2) continue;
        l.add(s[1] + "，" + w[1] + "：分块 " + gm[0] + " 毫秒，不分块 " + sys[0] + " 毫秒，" + verdict(say.matches("fast|slow") ? say + ":" + gain.replace("-", "") : say)
            + "（" + (value(p, at, "rounds").matches(ROUNDS + "|") ? "" : "只量够 " + value(p, at, "rounds") + " 轮，") + "各轮相差 " + noise + " 个百分点）；九成的帧在 " + gm[1] + " / " + sys[1] + " 毫秒以内"
            + (over.length == 2 && n.length == 2 && !(over[0].equals("0") && over[1].equals("0")) ? "，超过 8.3 毫秒的 " + over[0] + "/" + n[0] + " 帧、" + over[1] + "/" + n[1] + " 帧" : "")
            + (hz.length == 2 ? "；显卡 " + hz[0] + " / " + hz[1] + " 兆赫" : ""));
      }
    return l;
  }
}
