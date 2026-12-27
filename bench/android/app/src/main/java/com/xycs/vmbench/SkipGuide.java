package com.xycs.vmbench;

import com.xycs.vmbench.rom.RomTrial;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 跳过开机引导：引导程序走不下去、又占着桌面的位置时，用户自己点一下进桌面。哪种系统都能用，只有纯逻辑，跑脚本的是引擎。
 *
 * <p>做的就是引导走完时它自己会做的那两件事：记上「设置过了」（device_provisioned、user_setup_complete），再把它占着桌面位置的那几个界面停掉。
 * 只对正在用的那个用户，包不停、不删；改以前的样子先记在 {@link #record}，能放回去。那份记录在虚拟机的 /data 里，跟着快照、备份走。
 *
 * <p>不做的（{@link Plan#why} 说原因）：另外没有能当桌面的；没问全；系统正要人登录原来的账号（恢复出厂保护、激活锁、账号锁）。
 * 最后这一种，跳过引导就等于绕过它，所以看到一点样子就不做，宁可错认：开着的界面都看，不只看最上面的；看不到最上面是哪个也不做。
 */
final class SkipGuide {
  static final String TITLE = "跳过开机引导", AT = RomTrial.SKIP_AT;
  /** 改以前的样子。只有 root 读写得到。测试换成别处 */
  static String record = "/data/.vm-guide";
  private static final String HOME = "-a android.intent.action.MAIN -c android.intent.category.HOME";

  private SkipGuide() {}

  /** 只问引导是哪个、真的桌面是哪个（{@link #guides}、{@link #desks} 用得到的）。不慢，到桌面以后引擎也问 */
  static String who() {
    return "u=$(am get-current-user 2>/dev/null); case \"$u\" in ''|*[!0-9]*) u=0;; esac\n"
        + "echo \"gU $u\"\n"
        + "echo \"gD $(settings get global device_provisioned 2>/dev/null)\"\n"
        + "echo \"gS $(settings get --user $u secure user_setup_complete 2>/dev/null)\"\n"
        + "cmd package query-activities --brief --user $u " + HOME + " 2>/dev/null | sed 's/^/gH /'\n"
        + "cmd package query-activities --brief --user $u " + HOME.replace("HOME", "SETUP_WIZARD") + " 2>/dev/null | sed 's/^/gW /'\n";
  }

  /** 问现在怎么样。每行开头的两个字母是哪一样，看 {@link #read} */
  static String look() {
    return who()
        + "echo \"gF $(settings get secure secure_frp_mode 2>/dev/null) $(settings get global secure_frp_mode 2>/dev/null)\"\n"
        // 恢复出厂保护的那块分区：32 字节校验，再是记号和里面有多少东西。没有这块分区就没有这一行
        + "p=$(getprop ro.frp.pst 2>/dev/null); if [ -n \"$p\" ] && [ -e \"$p\" ]; then echo gB $(dd if=\"$p\" bs=1 skip=32 count=8 2>/dev/null | od -An -tu1); fi\n"
        + "echo \"gN $(cmd package resolve-activity --brief --user $u " + HOME + " 2>/dev/null | tail -n 1)\"\n"
        // 最上面的一个；还开着的全部（要原来账号的那页可能被别的页盖着，灭了屏就没有最上面的）
        + "a=$(dumpsys activity activities 2>/dev/null | grep 'ActivityRecord{')\n"
        + "echo \"gT $(echo \"$a\" | grep -m 1 ResumedActivity)\"\n"
        + "echo \"$a\" | grep -oE '[A-Za-z][A-Za-z0-9_.]*/[A-Za-z0-9_.$]+' | sort -u | sed 's/^/gA /'\n"
        + "[ -r " + record + " ] && sed 's/^/gR /' " + record + "\ntrue\n";
  }

  private static final Pattern NAME = Pattern.compile("[A-Za-z][\\w]*(?:\\.\\w+)+/[\\w.$]{1,200}"), PRIORITY = Pattern.compile("priority=(-?\\d{1,9})\\b.*");
  /** 界面的名字像在要原来的账号：恢复出厂保护、激活、账号锁、找回手机 */
  private static final Pattern LOCKED = Pattern.compile("(?i)frp|factoryreset|reactivat|activat(?:e|ion)|(?:account|device|phone|findmy\\w*).{0,12}(?:lock|verif)|(?:lock|verif\\w*).{0,12}(?:account|device|phone)|antitheft");
  /** 名字像桌面的，优先级再高也不当成引导 */
  private static final Pattern DESK = Pattern.compile("(?i)launcher|desktop|\\.home\\b");
  /** 系统自己垫底的那几个：解锁以前的空白页、「选哪个打开」 */
  private static final Pattern NOT_DESK = Pattern.compile("(?i).*/.*(?:FallbackHome|ResolverActivity|CtsShim\\w*|SecondaryHome\\w*)|android/.*");

  /** 一个能占桌面位置的界面 */
  static final class Home {
    final String name;
    final int priority;

    Home(String name, int priority) {
      this.name = name;
      this.priority = priority;
    }

    String pkg() {
      return SkipGuide.pkg(name);
    }
  }

  static final class State {
    int user;
    /** 「设置过了」的两样，原样：0、1、null，没问到是空串 */
    String device = "", setup = "";
    /** 正在要原来的账号；恢复出厂保护的分区里有东西，或者读不出来 */
    boolean locked, block;
    /** 现在按主屏幕键会到哪、最上面是哪个界面，不知道是空串 */
    String now = "", top = "";
    /** 开着的全部界面，压在后面的也在 */
    final Set<String> pages = new LinkedHashSet<>();
    final List<Home> homes = new ArrayList<>();
    final Set<String> wizards = new LinkedHashSet<>();
    /** 以前跳过时记下的，没有是空的；两样的原值 */
    final List<String> off = new ArrayList<>();
    boolean skipped;
    String oldDevice = "0", oldSetup = "0";

    boolean done() {
      return device.equals("1") && setup.equals("1");
    }
  }

  /** 要做什么。why 不是 null = 不做，原因 */
  static final class Plan {
    String why;
    /** 引导是哪个（没有是空串）、以后的桌面是哪个 */
    String guide = "", desk = "";
    /** 要停的界面 */
    final List<String> off = new ArrayList<>();
    /** 已经跳过了，现在能做的是放回去 */
    boolean back;

    private Plan no(String s) {
      why = s;
      return this;
    }
  }

  private static String pkg(String name) {
    return name.substring(0, Math.max(0, name.indexOf('/')));
  }

  /** 「com.a.b/.C」→「com.a.b/com.a.b.C」；不像是空串。虚拟机说的话，要写进脚本的都从这里过 */
  private static String full(String s) {
    s = s.trim();
    if (!NAME.matcher(s).matches()) return "";
    int cut = s.indexOf('/');
    return s.charAt(cut + 1) == '.' ? s.substring(0, cut + 1) + s.substring(0, cut) + s.substring(cut + 1) : s;
  }

  static State read(String out) {
    State s = new State();
    int priority = 0;
    for (String l : out.split("\n")) {
      if (l.length() < 2 || l.charAt(0) != 'g') continue;
      String v = l.substring(2).trim(), name = full(v);
      Matcher p = PRIORITY.matcher(v);
      switch (l.charAt(1)) {
        case 'U':
          if (v.matches("\\d{1,4}")) s.user = Integer.parseInt(v);
          break;
        case 'D':
          s.device = v;
          break;
        case 'S':
          s.setup = v;
          break;
        case 'F':
          s.locked = (" " + v + " ").contains(" 1 ");
          break;
        case 'B':
          s.block = block(v);
          break;
        case 'N':
          s.now = name;
          break;
        case 'H':
          if (p.matches()) priority = Integer.parseInt(p.group(1));
          else if (!name.isEmpty()) s.homes.add(new Home(name, priority));
          break;
        case 'W':
          if (!name.isEmpty()) s.wizards.add(pkg(name));
          break;
        case 'T':
          for (String w : v.split(" ")) if (s.top.isEmpty()) s.top = full(w.replace("}", ""));
          break;
        case 'A':
          if (!name.isEmpty()) s.pages.add(name);
          break;
        case 'R':
          record(s, v);
          break;
        default:
      }
    }
    return s;
  }

  /** 恢复出厂保护的分区里有没有东西。记号不对 = 从来没写过；读不全的按有算 */
  private static boolean block(String v) {
    String[] b = v.split("\\s+");
    if (b.length != 8) return true;
    boolean written = v.startsWith("25 144 24 115 ");  // 0x19901873
    return written && !v.endsWith(" 0 0 0 0");
  }

  private static void record(State s, String v) {
    if (v.equals("v 1")) s.skipped = true;
    else if (v.matches("d (?:0|1|null)")) s.oldDevice = v.substring(2);
    else if (v.matches("s (?:0|1|null)")) s.oldSetup = v.substring(2);
    else if (v.startsWith("c ") && !full(v.substring(2)).isEmpty()) s.off.add(full(v.substring(2)));
  }

  /** 这个包是不是引导：系统说它是（SETUP_WIZARD）、名字像，或者还没设置完时有东西以更高的优先级占着桌面 */
  private static boolean guide(Home h, State s) {
    if (NOT_DESK.matcher(h.name).matches()) return false;
    return s.wizards.contains(h.pkg()) || RomTrial.guideName(h.pkg()) || h.priority > 0 && !s.done() && !DESK.matcher(h.name).find();
  }

  /** 是引导的那些包。只看能占桌面位置的 */
  static Set<String> guides(State s) {
    Set<String> l = new LinkedHashSet<>();
    for (Home h : s.homes) if (guide(h, s)) l.add(h.pkg());
    return l;
  }

  /** 真的桌面，没有是空的 */
  static Set<String> desks(State s) {
    Set<String> l = new LinkedHashSet<>(), g = guides(s);
    for (Home h : s.homes) if (!g.contains(h.pkg()) && !NOT_DESK.matcher(h.name).matches()) l.add(h.pkg());
    return l;
  }

  static Plan plan(State s) {
    Plan p = new Plan();
    Set<String> guides = guides(s), desks = desks(s);
    if (s.skipped && guides.isEmpty()) {
      p.back = true;
      return p;
    }
    if (s.homes.isEmpty() || s.device.isEmpty() || s.setup.isEmpty()) return p.no("没问全这个系统的桌面是哪个、设置过没有，先不动。等它忙完再试一次");
    if (s.locked || !s.done() && s.block) return p.no("这个系统正处在恢复出厂保护里，要登录原来的账号。App 不绕过它");
    for (String a : s.pages) if (LOCKED.matcher(a).find()) return p.no("开着的界面里有一页（" + a.substring(a.lastIndexOf('.') + 1) + "）像是在要原来的账号。App 不绕过账号锁和激活锁，要先在虚拟机里登录原来的账号");
    if (guides.isEmpty() && s.done()) return p.no("它不在开机引导里：已经设置完了，占着桌面位置的也不是引导");
    if (desks.isEmpty()) return p.no("这个系统里除了引导，没有找到别的能当桌面的程序。跳过去就没有桌面了，所以不做");
    // 灭了屏、锁着屏时没有最上面的一个。看不到就不知道是不是正在要原来的账号
    if (s.top.isEmpty() || !s.pages.contains(s.top)) return p.no("没看到虚拟机屏幕上是哪一页。先进画面把屏幕点亮，看得到引导了再试");
    p.desk = desks.iterator().next();
    for (Home h : s.homes) if (guides.contains(h.pkg()) && p.off.size() < 16 && !p.off.contains(h.name)) p.off.add(h.name);
    p.guide = guides.contains(pkg(s.now)) ? pkg(s.now) : guides.isEmpty() ? "" : guides.iterator().next();
    return p;
  }

  /** 做以前给用户看的 */
  static String say(Plan p) {
    return (p.guide.isEmpty() ? "引导不在桌面的位置上，只差系统没记上「设置过了」。" : "现在占着桌面位置的是引导程序 " + p.guide + "。")
        + "会把系统记成「设置过了」" + (p.guide.isEmpty() ? "" : "，停用它占着桌面位置的界面（只对现在这个用户，程序留着）") + "，再打开桌面 " + p.desk + "。\n\n"
        + "引导里没走完的（语言、账号、锁屏、同意条款这些）不会替你做，以后在系统设置里自己设。不会登录账号，也不绕过恢复出厂保护和账号锁。\n\n"
        + "想接着走引导，再点这一行就能放回去。";
  }

  static final String SAY_BACK = "会把引导程序重新启用，「设置过了」改回跳过以前的样子，再打开它。你后来装的应用和文件不动。";

  private static String undo(State s, List<String> off, String device, String setup) {
    StringBuilder b = new StringBuilder("undo() {\n");
    for (String c : off) {
      String q = GuestShell.sq(c);
      // 厂商写的默认可能就是关着的，回到默认不够就明着打开
      b.append("pm default-state --user ").append(s.user).append(' ').append(q).append(" >/dev/null 2>&1\n")
          .append("cmd package query-activities --brief --user ").append(s.user).append(' ').append(HOME).append(" 2>/dev/null | grep -qF ").append(GuestShell.sq(brief(c)))
          .append(" || pm enable --user ").append(s.user).append(' ').append(q).append(" 2>&1 | grep -q 'new state: enabled' || bad=1\n");
    }
    b.append(put("global device_provisioned", "", device)).append(put("secure user_setup_complete", "--user " + s.user + " ", setup));
    return b.append("}\n").toString();
  }

  /** query-activities --brief 里的写法 */
  private static String brief(String c) {
    String p = pkg(c);
    return c.startsWith(p + "/" + p + ".") ? p + "/" + c.substring(2 * p.length() + 1) : c;
  }

  private static String put(String key, String user, String v) {
    String k = user + key;
    return v.equals("null") ? "settings delete " + k + " >/dev/null 2>&1\n" : "settings put " + k + " " + (v.equals("1") ? "1" : "0") + " || bad=1\n";
  }

  /** 退出码：3 = 记不下来，4 = 停不掉引导，5 = 停了以后没有桌面，6 = 记不上「设置过了」。4、5、6 会放回原样，没放全的话记录留着 */
  static String skip(State s, Plan p) {
    List<String> off = new ArrayList<>(p.off);
    for (String c : s.off) if (!off.contains(c)) off.add(c);  // 上次跳过的，引导又自己回来了：原值照上次的
    String device = s.skipped ? s.oldDevice : value(s.device), setup = s.skipped ? s.oldSetup : value(s.setup);
    StringBuilder b = new StringBuilder("umask 077\nr=").append(record).append("\n{ echo 'v 1'; echo 'd ").append(device).append("'; echo 's ").append(setup).append("'");
    for (String c : off) b.append("; echo ").append(GuestShell.sq("c " + c));
    b.append("; } >$r.new && mv -f $r.new $r || { echo '改以前的样子记不下来（虚拟机空间满了？）' >&2; exit 3; }\n");
    b.append(undo(s, off, device, setup));
    b.append("bad=\nfail() { undo; if [ -z \"$bad\" ]; then rm -f $r; w=已经放回原样; else w=有的没放回去，再点一次放回去; fi; echo \"$2，$w\" >&2; exit $1; }\n");
    for (String c : p.off) b.append("pm disable --user ").append(s.user).append(' ').append(GuestShell.sq(c)).append(" 2>&1 | grep -q 'new state: disabled' || fail 4 '停不掉引导的界面'\n");
    b.append("n=$(cmd package resolve-activity --brief --user ").append(s.user).append(' ').append(HOME).append(" 2>/dev/null | tail -n 1)\n");
    b.append("case \"$n\" in *FallbackHome*) fail 5 '停了引导以后没有桌面';; */*) ;; *) fail 5 '停了引导以后没有桌面';; esac\n");
    b.append("settings put global device_provisioned 1; settings put --user ").append(s.user).append(" secure user_setup_complete 1\n");
    b.append("[ \"$(settings get global device_provisioned)$(settings get --user ").append(s.user).append(" secure user_setup_complete)\" = 11 ] || fail 6 '系统没记上「设置过了」'\n");
    Set<String> pkgs = new LinkedHashSet<>();
    for (String c : p.off) pkgs.add(pkg(c));
    for (String k : pkgs) b.append("am force-stop --user ").append(s.user).append(' ').append(k).append("\n");
    return GuestShell.raw(b + home(s) + "exit 0\n");
  }

  /** 退出码 7 = 有的没放回去，记录留着，可以再点一次 */
  static String back(State s) {
    return GuestShell.raw("bad=\n" + undo(s, s.off, s.oldDevice, s.oldSetup) + "undo\n[ -z \"$bad\" ] || { echo '有的没放回去，再试一次' >&2; exit 7; }\nrm -f " + record + "\n" + home(s) + "exit 0\n");
  }

  private static String value(String v) {
    return v.equals("1") || v.equals("null") ? v : "0";
  }

  private static String home(State s) {
    return "am start --user " + s.user + " " + HOME + " >/dev/null 2>&1\n";
  }
}
