package com.xycs.vmbench;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * 每台虚拟机自己选的 SELinux：严格（违反规则的真的拦下）还是宽容（只记不拦）。默认宽容。严格在手机上开到过桌面的是安卓 14 和 17 的
 * GSI，厂商系统还没有。只有纯逻辑，引擎那边的几处接法在 {@link VmEngine} 里叫 sel… 的方法里。
 *
 * <p>宽容靠两个启动参数（内核补丁 0018 的 selinux_permissive=1，和 init 认的 androidboot.selinux=permissive）；严格就是两个都不带，另外带上
 * {@link #ARG}，让 vinit 把我们的规则和标签加进去（android/vinit/sel.h）。界面上「实际」写的是在虚拟机里跑 getenforce 得到的，不按选的猜。
 *
 * <p>厂商系统的严格（v189）：它们的系统服务要的规则在自家手机的 vendor 策略里，我们的底座没有。应用和 shell 的域真的拦，其余的域由 vinit 从策略里算出来、
 * 标成只记录（android/vinit/sel_soft.h），getenforce 照样答 Enforcing。有多少个照实写出来（{@link Watch#soft}）。
 *
 * <p>保险：选了严格却没开到桌面（自己停了、反复崩溃、卡住不动，或者到了桌面以后系统服务反复崩溃），记一份 {@link Record}，下一次用宽容。只换这一次、不算
 * {@link BootDoctor} 的次数，也不怪到直通和加速头上；宽容还是开不成，才轮到它从头数起。用户再点一次「严格」就清掉记录。
 */
final class SelinuxMode {
  static final String PERMISSIVE = "permissive", STRICT = "strict", FILE = "selinux.json", ARG = "vm.selinux=strict";
  static final String TAG = "SELinux：", SECTION = "==SELinux==";
  private static final List<String> LOOSE = Arrays.asList("selinux_permissive=1", "androidboot.selinux=permissive");
  private static final String NOW = "VMSEL_NOW=";
  /** 到桌面以后往控制台敲的 */
  static final String PROBE = "echo VMSEL_NOW$(echo =)$(getenforce 2>/dev/null)";

  /** 弹窗里的说明。要短：下面还有两个选项，太长就把它们挤到要滚动才看得见的地方 */
  static final String ABOUT = "安卓自己的一道防线：每个程序只准碰规则里写明的东西。\n\n"
      + "宽容：违反的只记录、不拦截，最不挑系统。坏处是程序被攻破、拿到 root 以后少一层阻拦，少数应用会拒绝运行。\n\n"
      + "严格：违反的真的拦下，和真手机一样。坏处是有的系统可能开不了机，个别功能可能用不了。App 自己的管理通道不受限制。\n\n"
      + "厂商系统用严格时，应用真的拦，系统服务只记录。\n\n"
      + "默认宽容。开不成、或者一直卡住，会自动改用宽容重开。下次开机生效。";

  /** 严格开了这么久还没到桌面、用户等不下去自己关掉的，算没开成（平时十几秒到一两分钟）；更早关掉的说明不了什么 */
  static final long WAIT_MS = 2 * 60_000L;
  /** 开了 {@link CohostGuard#SLOW_MS} 以后，开机步骤又有这么久没往前走，就是卡住了 */
  static final long STILL_MS = 3 * 60_000L;

  /**
   * 厂商系统、以前开过机的（{@link Watch#known}）：平常半分钟上下就到桌面，第一次开也就一分多钟。按上面的数要黑着等十分钟，等不到的人关掉、划掉再开，
   * 两分钟不到又不算，就一直是严格、一直进不去。所以停住这么久就换，自己关掉的过了 {@link #KNOWN_WAIT_MS} 就算。算错了也只是用宽容开一次
   */
  static final long KNOWN_STILL_MS = 2 * 60_000L, KNOWN_WAIT_MS = 60_000L;

  /**
   * 厂商系统用严格到了桌面这么久以后，问一次系统界面和桌面崩了几次：应用是真拦的，它们反复崩的话 init 那边看不出来，人还是进不去。
   * 到了 {@link #UI_N} 次下次用宽容。只认这两样：别的应用宽容时也有反复崩的
   */
  static final long UI_MS = 60_000L;
  private static final int UI_N = 3;
  static final String UI_PROBE = "echo VMSEL_UI$(echo =)$(logcat -d -b crash -s AndroidRuntime:E 2>/dev/null | grep -oE 'Process: [A-Za-z0-9_.]+' | sort | uniq -c | sort -rn"
      + " | grep -m1 -E '[.]systemui$|launcher[A-Za-z0-9_.]*$')";

  private SelinuxMode() {}

  static String mode(String s) {
    return STRICT.equals(s) ? STRICT : PERMISSIVE;
  }

  static String title(boolean strict) {
    return strict ? "严格" : "宽容";
  }

  /** 用户在附加内核参数里写了让内核一直宽容的（补丁 0018）：选了严格也一定严格不了。没有是 null */
  static String forced(String extra) {
    for (String a : extra.trim().split("\\s+"))
      if (a.startsWith("selinux_permissive=") && Pattern.matches("1|[yYtT].*|[oO][nN].*", a.substring(19))) return a;
    return null;
  }

  /**
   * 用户写了 androidboot.selinux=permissive 的：userdebug 的 init 认它，user 版的不认、照样打开严格。所以只能说「有的系统会」，
   * 当成严格来看护，实际是什么听 getenforce 的。没有是 null
   */
  static String maybe(String extra) {
    return Arrays.asList(extra.trim().split("\\s+")).contains(LOOSE.get(1)) ? LOOSE.get(1) : null;
  }

  /** 用户在里面写了想要宽容，不管管不管用 */
  static boolean asksLoose(String extra) {
    return forced(extra) != null || maybe(extra) != null;
  }

  /** 把启动参数改成这次要用的。宽容时一个字都不动，和以前一模一样 */
  static void apply(boolean strict, List<String> cmd) {
    if (!strict) return;
    cmd.removeAll(LOOSE);
    cmd.add(ARG);
  }

  /** why = 选了严格却用宽容的原因，没有是 null */
  static String bootLine(boolean chosen, boolean strict, String why, String extra) {
    String b = TAG + "选的是" + title(chosen) + "，这次用" + title(strict), f = forced(extra), m = maybe(extra);
    if (chosen && !strict && why != null) b += "（" + why + "）";
    if (!strict) return b;
    return f != null ? b + "，但附加内核参数里有 " + f + "，实际还是宽容" : m != null ? b + "，附加内核参数里有 " + m + "，" + MAYBE : b;
  }

  private static final String MAYBE = "有的系统会因此保持宽容，以开到桌面后问到的 getenforce 为准";

  // ---- 一次开机 ----

  /** 看着这次开机的日志：vinit 有没有把规则加上、实际是什么模式、拦了些什么。只留类型，不留名字和路径 */
  static final class Watch {
    private static final Pattern AVC = Pattern.compile(
        "avc:\\s+denied\\s+\\{ ([a-z0-9_ ]+) \\}.* scontext=u:(?:object_)?r:([\\w-]+):\\S* tcontext=u:(?:object_)?r:([\\w-]+):\\S* tclass=([a-z0-9_]+)(.*)");
    private static final Pattern STATUS = Pattern.compile("\\benforcing=([01]) old_enforcing=[01]\\b");
    private static final Pattern LABELS = Pattern.compile("VMSEL labels ok=(\\d+) bad=(\\d+)");
    private static final Pattern SOFT = Pattern.compile("VMSEL soft=(\\d+)(?: hard=(\\d+))?");
    private static final Pattern UI = Pattern.compile("VMSEL_UI=\\s*(\\d+) Process: ([\\w.]+)");
    private static final int KINDS = 600;

    private static final class Hit {
      final TreeSet<String> perms = new TreeSet<>();
      int n;
    }

    boolean chosen, strict;
    /** 附加参数里一定让它宽容的那个，和有的系统才认的那个 */
    final String forced, maybe;
    /** vinit 说做不到的原因（它的英文代号），没有是 null */
    String failed;
    boolean loaded;
    int labels = -1, bad;
    /** 厂商系统里只记录不拦的域、真拦的域各多少个。-1 = 没有这一行（不是厂商系统，或者旧的 vinit）；0 = 没算出来，全都拦 */
    int soft = -1, hard;
    /** 厂商系统；known = 而且这台以前开过机：见 {@link #KNOWN_STILL_MS} */
    boolean maker, known;
    /** 到了桌面还反复崩溃的系统界面或桌面（{@link #UI_PROBE}），没有是空串 */
    private String ui = "";
    /** 在虚拟机里问到的 getenforce，没问到是空串 */
    String now = "";
    /** 内核自己记的最后一次切换：-1 没见过 */
    int kernel = -1;
    /** 真拦下的、只记录的各多少条 */
    int blocked, logged;
    /** 引擎决定这次重启是为了换成宽容（没到桌面、服务反复退出）：原因 */
    volatile String giveUp;
    boolean crashSaid;
    private final Map<String, Hit> hits = new LinkedHashMap<>();
    private final LogDigest.Loops after = new LogDigest.Loops();

    /** extra = 这次开机的附加内核参数 */
    Watch(boolean chosen, boolean strict, String extra) {
      this.chosen = chosen;
      this.strict = strict;
      forced = SelinuxMode.forced(extra);
      maybe = SelinuxMode.maybe(extra);
    }

    /** 要当成真的会拦的：选了、这次用了、内核没被要求一直宽容，也没有问到它其实是宽容 */
    boolean enforcing() {
      return strict && forced == null && !now.equals("Permissive");
    }

    synchronized void line(String l) {
      if (l.contains("$(") || l.contains("grep -")) return;  // 控制台回显的命令
      int i = l.indexOf("avc:");
      if (i >= 0) {
        avc(l, i);
        return;
      }
      if ((i = l.indexOf("VMSEL")) >= 0) {
        String s = l.substring(i);
        Matcher m;
        if (s.startsWith("VMSEL FAIL ")) failed = s.substring(11).split(" ")[0];
        else if (s.startsWith("VMSEL on ") || s.startsWith("VMSEL begin")) loaded = true;
        else if (s.startsWith(NOW)) {
          String v = s.substring(NOW.length()).trim();
          if (v.matches("Enforcing|Permissive|Disabled")) now = v;
        } else if ((m = UI.matcher(s)).lookingAt()) {
          if (Integer.parseInt(m.group(1)) >= UI_N) ui = m.group(2);
        } else if ((m = LABELS.matcher(s)).lookingAt()) {
          labels = Integer.parseInt(m.group(1));
          bad = Integer.parseInt(m.group(2));
        } else if ((m = SOFT.matcher(s)).lookingAt()) {
          soft = Integer.parseInt(m.group(1));
          hard = m.group(2) == null ? 0 : Integer.parseInt(m.group(2));
        }
        return;
      }
      if (l.contains("old_enforcing=")) {
        Matcher m = STATUS.matcher(l);
        if (m.find()) kernel = m.group(1).charAt(0) - '0';
      }
    }

    private void avc(String l, int at) {
      Matcher m = AVC.matcher(l).region(at, l.length());
      if (!m.lookingAt()) return;
      if (m.group(5).contains("permissive=1")) {  // 宽容、或者单个宽容的域（我们的控制台）：没有真拦
        logged++;
        return;
      }
      blocked++;
      String key = m.group(2) + " → " + m.group(3) + "：" + m.group(4);
      Hit h = hits.get(key);
      if (h == null) {
        if (hits.size() >= KINDS) return;
        hits.put(key, h = new Hit());
      }
      h.n++;
      Collections.addAll(h.perms, m.group(1).trim().split(" +"));
    }

    /** 到了桌面以后的每一行：返回 true = 系统服务刚好数到反复崩溃，只说一次 */
    synchronized boolean crashes(String l, double sec) {
      if (crashSaid || !enforcing() || l.contains("$(") || l.contains("(sys.boot_completed=1")) return false;
      after.add(l, 0, sec);
      return crashSaid = after.looping() || !ui.isEmpty();
    }

    synchronized String crashText() {
      return "到了桌面以后「" + (ui.isEmpty() ? after.service() : ui) + "」反复退出";
    }

    /** 拦得最多的几种，合并同类 */
    synchronized List<String> top(int n) {
      List<Map.Entry<String, Hit>> l = new ArrayList<>(hits.entrySet());
      l.sort((a, b) -> b.getValue().n - a.getValue().n);
      List<String> out = new ArrayList<>();
      for (Map.Entry<String, Hit> e : l.subList(0, Math.min(n, l.size())))
        out.add(e.getKey() + " { " + String.join(" ", e.getValue().perms) + " } ×" + e.getValue().n);
      return out;
    }

    synchronized int kinds() {
      return hits.size();
    }

    /** 实际是什么：问到的算数，没问到看内核记的切换；都没有就说不知道 */
    String actual() {
      if (!now.isEmpty()) return "getenforce 答 " + now + "（" + (now.equals("Enforcing") ? "严格" : now.equals("Permissive") ? "宽容" : "没开") + "）";
      if (kernel >= 0) return "内核记的是" + title(kernel == 1) + "（没到桌面，没问 getenforce）";
      return "还不知道（开到桌面以后才问）";
    }

    /** 和选的不一样：要说出来 */
    boolean differs() {
      return !now.isEmpty() && strict != now.equals("Enforcing");
    }
  }

  /** 从日志文件里重新数一遍（App 重开过、看的是别的那台） */
  static Watch read(Reader in) throws IOException {
    Watch w = new Watch(false, false, "");
    BufferedReader r = new BufferedReader(in);
    for (String l; (l = r.readLine()) != null;) {
      int i = l.indexOf(TAG + "选的是");
      if (i >= 0) {  // 同一个文件里可能有几次开机：只要最后一次
        String s = l.substring(i + TAG.length());
        w = new Watch(s.startsWith("选的是严格"), s.contains("这次用严格"), s.contains("实际还是宽容") ? LOOSE.get(0) : s.contains(MAYBE) ? LOOSE.get(1) : "");
      } else w.line(l);
    }
    return w;
  }

  // ---- 没开成 ----

  /**
   * 这次没开成要不要算到严格头上；不算是 null。只看是不是严格、有没有别的说法，不猜是哪条规则：算错了也只是下次用宽容开一次，用户随时能选回来。
   * asked = 用户停的；ms = 开了多久。
   */
  static String blame(Watch w, BootVerdict v, boolean reached, boolean asked, long ms) {
    if (w == null || !w.strict) return null;
    if (w.failed != null) return failText(w.failed);
    if (w.giveUp != null) return w.giveUp;
    if (!w.enforcing()) return null;
    if (reached) return w.crashSaid ? w.crashText() : null;
    if (!w.loaded) return null;  // 还没到装规则那一步就停了：和它没关系
    if (v.diskErrors()) return null;  // 盘上真的有错：换成宽容也一样，再开只会更糟
    if (asked) return v.stuck() || v.looping() ? v.cause() : ms >= waitMs(w.known) ? closedText(ms) : null;
    if (v.kind == BootVerdict.Kind.ASKED) return null;
    if (v.kind == BootVerdict.Kind.HOST_KILLED && !v.looping()) return null;
    // init 说挂不上，盘上却没有出错的记录：多半是检查、挂载磁盘的程序被规则拦了。别说成数据坏了
    if (v.kind == BootVerdict.Kind.DATA_ERROR) return "数据分区没挂上，但没看到磁盘出错，多半是被规则拦了";
    return v.cause();
  }

  /** 退回来以后说的 */
  static final String BACK = "SELinux 严格没开成，改用宽容";

  /** 没到桌面就自己关掉的，等了多久才算没开成 */
  static long waitMs(boolean known) {
    return known ? KNOWN_WAIT_MS : WAIT_MS;
  }

  static String closedText(long ms) {
    return "开了 " + ms / 60_000 + " 分钟没到桌面，被你关掉了";
  }

  static String slowText(String stage) {
    return slowText(stage, CohostGuard.SLOW_MS);
  }

  static String slowText(String stage, long ms) {
    return "开了 " + ms / 60_000 + " 分钟还没到桌面，卡在「" + stage + "」";
  }

  /** 厂商系统那些只记录的：一行。没有是 "" */
  static String softText(Watch w) {
    return w.soft > 0 ? w.soft + " 类系统服务只记录不拦截" : "";
  }

  /** 开了很久，可是还在往前走 */
  static String movingText() {
    return "SELinux 严格：开了 " + CohostGuard.SLOW_MS / 60_000 + " 分钟还没到桌面，还在往前走。要是卡住 " + STILL_MS / 60_000 + " 分钟不动，App 会重启它，改用宽容";
  }

  static String failText(String code) {
    if (code.equals("nosplit")) return "这个系统里没有策略的源文件，加不了我们的规则，做不到严格";
    return "这个系统的文件和预料的不一样（" + code + "），加不了我们的规则，做不到严格";
  }

  /** 上一次严格没开成的记录，在这台的目录里。没有它、或者系统和 App 换过了，就照用户选的来 */
  static final class Record {
    final String key, why;
    final long time;
    /** 不是没开成，是这个系统做不到 */
    final boolean cannot;
    final int blocked;
    final List<String> denied;

    Record(String key, String why, long time, boolean cannot, int blocked, List<String> denied) {
      this.key = key;
      this.why = why;
      this.time = time;
      this.cannot = cannot;
      this.blocked = blocked;
      this.denied = denied;
    }

    static Record of(String key, String why, long time, Watch w) {
      return new Record(key, why, time, w.failed != null, w.blocked, w.top(20));
    }

    /** 读不懂就当没有 */
    static Record load(File f) {
      try {
        JSONObject o = new JSONObject(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
        List<String> d = new ArrayList<>();
        JSONArray a = o.optJSONArray("denied");
        for (int i = 0; a != null && i < a.length(); i++) d.add(a.getString(i));
        String why = o.optString("why");
        return why.isEmpty() ? null : new Record(o.optString("key"), why, o.optLong("time"), o.optBoolean("cannot"), o.optInt("blocked"), d);
      } catch (IOException | JSONException | RuntimeException e) {
        return null;
      }
    }

    void save(File f) throws IOException {
      try {
        String s = new JSONObject().put("key", key).put("why", why).put("time", time).put("cannot", cannot).put("blocked", blocked)
            .put("denied", new JSONArray(denied)).toString(2);
        SparseFiles.writeAtomic(f, s.getBytes(StandardCharsets.UTF_8));
      } catch (JSONException e) {
        throw new IOException(e);
      }
    }

    String text() {
      return cannot ? why : "用严格没开成：" + why;
    }
  }

  // ---- 给人看的 ----

  /** 设置里那一行下面的小字；没什么要说的是 null */
  static String status(boolean chosen, Record r, String extra, boolean running, Watch w) {
    if (chosen && r != null) return r.text() + "。" + (r.cannot ? "开机用的是宽容" : "现在用宽容开，想再试就重新选一次严格");
    String f = forced(extra), m = maybe(extra);
    if (chosen && f != null) return "附加内核参数里有 " + f + "，开出来还是宽容";
    if (running && w != null) {
      if (w.differs()) return "注意：这次开机用的是" + title(w.strict) + "，虚拟机里实际是 " + w.now + (w.strict && w.maybe != null ? "（附加内核参数里有 " + w.maybe + "）" : "");
      if (chosen != w.strict) return "现在开着的是" + title(w.strict) + "，下次开机换成" + title(chosen);
      if (!w.now.isEmpty()) return "下次开机生效。现在实际是" + title(w.now.equals("Enforcing")) + "（getenforce 答 " + w.now + "）" + (w.soft > 0 && w.now.equals("Enforcing") ? "。" + softText(w) : "");
    }
    return chosen && m != null ? "附加内核参数里有 " + m + "，" + MAYBE : null;
  }

  /** 诊断摘要的一节 */
  static String section(boolean chosen, Record r, Watch w) {
    StringBuilder b = new StringBuilder(SECTION).append("\n选的：").append(title(chosen));
    if (w != null) {
      b.append("；最近一次开机用的：").append(title(w.strict));
      if (w.forced != null) b.append("（附加内核参数让它一直宽容）");
      else if (w.strict && w.maybe != null) b.append("（附加内核参数里有 ").append(w.maybe).append("，有的系统会因此保持宽容）");
      b.append("；实际：").append(w.actual()).append('\n');
      if (w.differs()) b.append("注意：实际的和用的不一样\n");
      if (w.failed != null) b.append("vinit 没加上规则：").append(w.failed).append('\n');
      else if (w.strict) {
        b.append("我们的规则：").append(w.loaded ? "加上了" : "没看到 vinit 加上的记录");
        if (w.labels >= 0) b.append("，标签改好 ").append(w.labels).append(" 个").append(w.bad > 0 ? "，没改成 " + w.bad + " 个" : "");
        else if (w.loaded) b.append("，没看到改标签的记录");
        b.append('\n');
        if (w.soft > 0) b.append("厂商系统：").append(softText(w)).append("，应用和 shell 照拦（").append(w.hard).append(" 类）\n");
        else if (w.soft == 0) b.append("厂商系统：没算出哪些只记录，全部照拦\n");
      }
      if (w.blocked > 0) {
        b.append("真拦下 ").append(w.blocked).append(" 条，").append(w.kinds()).append(" 种，最多的：\n");
        for (String s : w.top(15)) b.append("  ").append(s).append('\n');
      }
      if (w.logged > 0) b.append("只记录没拦的：").append(w.logged).append(" 条\n");
    } else b.append('\n');
    if (r != null) {
      b.append(r.cannot ? "做不到严格：" : "上次用严格没开成（下次用宽容）：").append(r.why).append("；那次拦下 ").append(r.blocked).append(" 条\n");
      if (w == null || !w.strict) for (String s : r.denied.subList(0, Math.min(15, r.denied.size()))) b.append("  ").append(s).append('\n');
    }
    return b.toString();
  }

  /** 给远程实验室的：只有固定的几个词，不到 64 个字符 */
  static String fact(boolean chosen, Watch w) {
    return "chosen=" + (chosen ? STRICT : PERMISSIVE) + " boot=" + (w == null ? "?" : w.strict ? STRICT : PERMISSIVE)
        + " actual=" + (w == null || w.now.isEmpty() ? "?" : w.now.toLowerCase(java.util.Locale.ROOT));
  }
}
