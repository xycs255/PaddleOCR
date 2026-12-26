package com.xycs.vmbench.rom;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 照开机脚本看，一个后台服务会不会被起来。只看 rc 里写的：程序自己去起别的服务的，这里看不到。
 *
 * <p>条件里的属性按虚拟机里的值算。原来的 vendor、odm 我们不用，它们写的 ro. 属性一律没有。
 */
final class RomStart {
  /** 数大的更可能 */
  enum When {
    /** 没有脚本会去起，或者条件在虚拟机里不成立 */
    NEVER,
    /** 开机时不起，要等某个属性变了、有人来要它的接口，或者看不出来 */
    LATER,
    BOOT
  }

  /** 虚拟机里一定是这个值的 */
  private static final Map<String, String> OURS = new HashMap<>();

  static {
    for (String p : RomSlot.PROPS) OURS.put(p.substring(0, p.indexOf('=')), p.substring(p.indexOf('=') + 1));
    OURS.put("ro.boot.hardware", "ranchu");
    OURS.put("ro.hardware", "ranchu");
    OURS.put("sys.boot_completed", "1");
    OURS.put("ro.persistent_properties.ready", "true");
  }

  /** 开机途中由 init、vold 这些写的。是什么值这里不去猜，都当成会等到：多停一个本来就跑不了的，没有坏处 */
  private static final java.util.regex.Pattern SOON = java.util.regex.Pattern.compile(
      "ro\\.crypto\\..*|init\\.svc\\..*|apexd\\.status|dev\\.bootcomplete|service\\.bootanim\\.exit|sys\\.user\\..*");

  private final RomFacts f;
  private final Map<String, List<RomText.Act>> starts = new HashMap<>(), sets = new HashMap<>();
  private final Set<String> busy = new HashSet<>();
  /** 刚才那个结论的原因：LATER 是等什么，NEVER 是差什么 */
  String why = "";

  RomStart(RomFacts f) {
    this.f = f;
    for (RomText.Act a : f.rc.acts) {
      if (a.unused) continue;
      for (String[] c : a.cmds) {
        boolean set = c[0].equals("setprop");
        List<RomText.Act> l = (set ? sets : starts).computeIfAbsent(c[1], k -> new ArrayList<>());
        if (l.size() < 200 && !l.contains(a)) l.add(a);
      }
    }
  }

  When when(RomText.Service s) {
    why = "";
    if (s.unused) return When.NEVER;
    if (!s.disabled) return When.BOOT;
    When best = s.onDemand ? When.LATER : When.NEVER;
    String say = s.onDemand ? "有别的程序来要它的接口才起" : null;
    for (RomText.Act a : starts.getOrDefault(s.name, java.util.Collections.emptyList())) {
      When w = act(a);
      if (w == When.BOOT) return w;
      if (say == null || w.compareTo(best) > 0) say = why;
      if (w.compareTo(best) > 0) best = w;
    }
    why = say == null ? "没有脚本会去起它" : say;
    return best;
  }

  private When act(RomText.Act a) {
    When w = When.BOOT;
    String say = "";
    if (a.event.equals("charger")) {
      w = When.NEVER;
      say = "只在关机充电时起";
    } else if (a.event.equals("onrestart")) {
      w = When.LATER;
      say = "别的服务重启时才会带起它";
    }
    for (String[] c : a.props) {
      When x = prop(c[0], c[1]);
      if (x.compareTo(w) < 0) {
        w = x;
        say = why;
      }
    }
    why = say;
    return w;
  }

  private static When same(String have, String want) {
    return want.equals("*") || have.equals(want) ? When.BOOT : When.NEVER;
  }

  private When prop(String k, String want) {
    String cond = k + "=" + want, v = OURS.get(k);
    boolean ro = k.startsWith("ro.");
    if (SOON.matcher(k).matches()) return When.BOOT;
    if (k.equals("ro.zygote")) v = f.zygote;
    if (v == null && ro && !(RomKnow.OUR_VALUES.contains(k) && !f.late(k))) v = f.props.get(k);
    if (v != null) {
      why = "要 " + cond + "，虚拟机里是 " + v;
      return same(v, want);
    }
    if (!ro && f.props.containsKey(k) && same(f.props.get(k), want) == When.BOOT) return When.BOOT;
    if (!busy.add(cond)) return When.NEVER;  // 绕回来了
    When best = When.NEVER;
    for (RomText.Act a : sets.getOrDefault(k, java.util.Collections.emptyList())) {
      for (String[] c : a.cmds) {
        if (!c[0].equals("setprop") || !c[1].equals(k)) continue;
        When w = c[2].contains("$") ? When.LATER : same(c[2], want);
        if (w != When.NEVER) {
          When x = act(a);
          if (x.compareTo(w) < 0) w = x;
        }
        if (w.compareTo(best) > 0) best = w;
      }
    }
    busy.remove(cond);
    if (best == When.BOOT) return best;
    if (ro && f.vendorProps.containsKey(k)) why = "要 " + cond + "，它写在原来的 vendor 里，我们不用那个 vendor";
    else if (k.startsWith("ro.vendor.")) why = "要 " + cond + "，那是 vendor 写的，我们的没有";
    else if (!sets.containsKey(k) || best == When.LATER) {  // 可能由程序写
      why = "等 " + cond + " 才起";
      return When.LATER;
    } else why = "要 " + cond + "，照脚本看不会有";
    return best;
  }
}
