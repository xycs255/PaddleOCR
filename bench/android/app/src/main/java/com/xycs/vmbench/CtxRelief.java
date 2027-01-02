package com.xycs.vmbench;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * 手机给每个 App 的图形上下文有数（主力机上 32 个就建不出来），虚拟机里所有应用的都算在我们一个 App 头上。
 * 渲染器快用完时说一声（{@link VmGfx#ctxWait}），这里请虚拟机里后台的应用把自己的放掉：
 * 系统自己的 send-trim-memory，应用的画图线程收到就销毁上下文，回到前台画第一帧时自己重建，不丢东西。
 * 只是快到了的时候只请缓存着的：上一个应用（700）最可能马上切回来，收了它反而每次切都要重建。
 *
 * <p>有应用正因为建不出来在等（最多 4 秒）、请了还是腾不出来时，结束一两个系统缓存着的进程（oom_score_adj 900 以上，
 * 系统内存紧时本来就会这样）。前台、桌面、系统界面、常驻的、有服务在跑的都不动；正在出声的也不结束。
 */
final class CtxRelief {
  static final String PREF = "ctxSave", LOG = "图形上下文回收：";
  /** 从这里起算后台：700 上一个应用，800 旧的服务，900 以上缓存着的。桌面 600、有服务的 500 不动 */
  static final int BACK_ADJ = 700, CACHED_ADJ = 900;
  /** 一次请几个，最久没用的先来。URGENT：有应用在等，几个一起请 */
  static final int SOFT = 6, URGENT = 8;
  private static final int KILL = 2, WAIT_MS = 10_000, TIRED = 4;

  interface Io {
    /** {@link VmGfx#ctxWait}。0 只看一眼：有人在等也看得到，但不拿走 */
    String wait(int ms);

    /** 现在不能打扰虚拟机的原因，没有是 null（只管「快到了」；有应用在等的时候照做） */
    String busy();

    GuestShell.Res run(String script) throws IOException;

    void log(String msg);
  }

  /** 渲染器的账（vmgfx.h 的 vmgfx_ctx_wait） */
  static final class Table {
    static final class Proc {
      long puid;
      int n, pid;
      String name = "";
    }

    /** 0 没事，1 快到了，2 有应用在等 */
    int want;
    boolean save;
    int live, peak, cap, guess, hits, saved, lost, shared, sync, readback, window, nowindow, video;
    final List<Proc> procs = new ArrayList<>();

    int own() {
      return shared + sync + readback + window + nowindow + video;
    }

    /** 上限：碰到过的，没碰到过就是猜的，0 = 不知道 */
    int most() {
      return cap > 0 ? cap : guess;
    }

    /** 看不懂是 null */
    static Table of(String s) {
      if (s == null || s.isEmpty() || s.charAt(0) < '0' || s.charAt(0) > '2') return null;
      Table t = new Table();
      t.want = s.charAt(0) - '0';
      try {
        for (String l : s.substring(1).split("\n")) {
          String[] w = l.split(" ");
          if (w[0].equals("p") && w.length == 5) {
            Proc p = new Proc();
            p.puid = Long.parseLong(w[1]);
            p.n = Integer.parseInt(w[2]);
            p.pid = Integer.parseInt(w[3]);
            p.name = w[4];
            t.procs.add(p);
            continue;
          }
          for (int i = w[0].equals("own") ? 1 : 0; i + 1 < w.length; i += 2) t.set(w[i], Integer.parseInt(w[i + 1]));
        }
      } catch (NumberFormatException e) {
        return null;
      }
      t.procs.sort((a, b) -> b.n - a.n);
      return t;
    }

    private void set(String k, int v) {
      switch (k) {
        case "save": save = v != 0; break;
        case "live": live = v; break;
        case "peak": peak = v; break;
        case "cap": cap = v; break;
        case "guess": guess = v; break;
        case "hits": hits = v; break;
        case "saved": saved = v; break;
        case "lost": lost = v; break;
        case "shared": shared = v; break;
        case "sync": sync = v; break;
        case "readback": readback = v; break;
        case "window": window = v; break;
        case "nowindow": nowindow = v; break;
        case "video": video = v; break;
        default:
      }
    }

    String who() {
      StringBuilder sb = new StringBuilder();
      int guest = 0;
      for (Proc p : procs) guest += p.n;
      sb.append("渲染器自己 ").append(own()).append(" 个（公用 ").append(shared).append("、等栅栏 ").append(sync).append("、读回 ").append(readback)
          .append("、显示窗口 ").append(window).append("、没有窗口时 ").append(nowindow).append(video > 0 ? "、画视频 " + video : "").append("），虚拟机 ").append(guest).append(" 个");
      for (int i = 0; i < procs.size() && i < 30; i++) {
        Proc p = procs.get(i);
        sb.append(i == 0 ? "：" : "、").append(p.pid > 0 ? p.name + "(" + p.pid + ")" : "第 " + p.puid + " 个进程").append(' ').append(p.n);
      }
      return sb.toString();
    }
  }

  private final Io io;
  private int gen, round, useless;
  private int trims, trimmed, killed, freed;
  private final List<String> last = new ArrayList<>();

  CtxRelief(Io io) {
    this.io = io;
  }

  /** 到桌面了（任何线程） */
  synchronized void booted() {
    int g = ++gen;
    round = useless = trims = trimmed = killed = freed = 0;
    last.clear();
    Thread t = new Thread(() -> loop(g), "ctx-relief");
    t.setDaemon(true);
    t.start();
  }

  synchronized void stopped() {
    gen++;
    io.wait(-1);
  }

  private synchronized boolean on(int g) {
    return g == gen;
  }

  private void loop(int g) {
    while (on(g)) {
      Table t = Table.of(io.wait(WAIT_MS));
      if (t == null || !t.save) return;  // 老的渲染器库，或者开关关着
      if (t.want == 0 || !on(g)) continue;
      try {
        try {
          step(g, t);
        } catch (IOException e) {  // 控制台没反应、虚拟机停了
          if (!on(g)) break;
          say("没做成：" + e.getMessage(), "");
          if (t.want == 2) useless++;
        }
        if (useless >= TIRED) {  // 都在用，收不出来：歇一会儿，别一直折腾虚拟机
          useless = 0;
          Thread.sleep(WAIT_MS);
        }
      } catch (InterruptedException e) {
        return;
      }
    }
    // 停的时候这个线程可能正要再去等，那会让渲染器以为还有人管
    synchronized (this) {
      if (gen == g + 1) io.wait(-1);
    }
  }

  /** 收一轮 */
  void step(int g, Table t) throws IOException, InterruptedException {
    boolean urgent = t.want == 2;
    if (!urgent && io.busy() != null) return;
    GuestShell.Res r = io.run(trim(pids(t), ++round, urgent));
    List<String> asked = names(r.outText(), "trim ");
    Table now = settle(t, urgent, asked.isEmpty() ? 0 : urgent ? 1200 : 3000);
    List<String> dead = new ArrayList<>();
    if (urgent && now.most() > 0 && now.live >= now.most() - 1 && on(g)) {
      dead = names(io.run(kill(pids(now))).outText(), "kill ");
      if (!dead.isEmpty()) now = settle(now, true, 1200);
    }
    if (!on(g)) return;
    int gave = Math.max(0, t.live - now.live);
    if (gave > 0) useless = 0;
    else if (urgent) useless++;  // 「快到了」渲染器自己 20 秒才说一次；算进来的话，歇着的时候真有应用在等就没人管了
    synchronized (this) {
      trims++;
      trimmed += asked.size();
      killed += dead.size();
      freed += gave;
    }
    String most = t.most() > 0 ? " / " + t.most() : "";
    say((urgent ? "有应用建不出来，在等" : "快用完了") + "（" + t.live + most + "）；"
        + (asked.isEmpty() ? "没有后台应用可以请" + (r.rc != 0 ? "（退出码 " + r.rc + "）" : "") : "请 " + asked.size() + " 个后台应用放掉：" + String.join("、", asked))
        + (dead.isEmpty() ? "" : "；还不够，结束了缓存着的 " + String.join("、", dead)) + "；现在 " + now.live + " 个，少了 " + gave + " 个", "。" + now.who());
  }

  /** who：谁占着，只进日志：摘要里另有一行，字数有限 */
  private synchronized void say(String s, String who) {
    last.add(s);
    if (last.size() > 4) last.remove(0);
    io.log(LOG + s + who);
  }

  /** 应用收到以后自己的线程才去放：等到不再满，最多 ms。不急的那种，等的时候有应用建不出来了就马上回去，它只等 4 秒 */
  private Table settle(Table was, boolean urgent, int ms) throws InterruptedException {
    Table now = was;
    for (int i = 0; ; i++) {
      Table t = Table.of(io.wait(0));
      if (t != null) now = t;
      if (i * 100 >= ms || (urgent ? now.live < was.live - 2 : now.want == 2)) return now;
      Thread.sleep(100);
    }
  }

  /** 摘要里「图形上下文」那一节开头几行。没到过上限附近、也没收过，就是空串 */
  synchronized String summary() {
    Table t = Table.of(io.wait(0));
    if (t == null || t.hits == 0 && trims == 0 && t.peak < 24) return "";
    StringBuilder sb = new StringBuilder("现在 ").append(t.live).append(" 个，最多有过 ").append(t.peak).append(" 个，")
        .append(t.cap > 0 ? "手机的上限 " + t.cap + " 个" : t.guess > 0 ? "没碰到过上限（按 GPU 猜是 " + t.guess + "）" : "没碰到过上限")
        .append("；应用要的时候已经满了 ").append(t.hits).append(" 次：等到了 ").append(t.saved).append("，没等到 ").append(t.lost)
        .append(t.save ? "" : "（回收关着）").append("\n占着的：").append(t.who()).append('\n');
    if (trims > 0) sb.append("回收 ").append(trims).append(" 轮：请后台应用放掉 ").append(trimmed).append(" 个次，结束缓存着的 ").append(killed).append(" 个，一共少了 ").append(freed).append(" 个\n");
    for (String s : last) sb.append("  ").append(s).append('\n');
    return sb.toString();
  }

  /** 占着上下文的进程；内核没说是谁（没有补丁 0196）就是空的，脚本自己找 */
  static String pids(Table t) {
    StringBuilder sb = new StringBuilder();
    for (Table.Proc p : t.procs) if (p.pid > 0) sb.append(sb.length() > 0 ? " " : "").append(p.pid);
    return sb.toString();
  }

  private static List<String> names(String out, String head) {
    List<String> l = new ArrayList<>();
    for (String s : out.split("\n")) if (s.startsWith(head)) l.add(s.substring(head.length()).trim());
    return l;
  }

  /**
   * 列出后台的：「adj pid 名字」，adj 大的在前。没给 pid 时找开着 /dev/goldfish_pipe 的；
   * 一个个看 fd 慢，先按 adj 筛
   */
  private static String list(String pids, int adj) {
    return "back() {\n"
        + "  for p in " + (pids.isEmpty() ? "$(ls /proc)" : pids) + "; do\n"
        + "    case $p in *[!0-9]*) continue;; esac\n"
        + "    a=; read a < /proc/$p/oom_score_adj || continue\n"
        + "    [ \"$a\" -ge " + adj + " ] || continue\n"
        + (pids.isEmpty() ? "    ls -l /proc/$p/fd | grep -q goldfish_pipe || continue\n" : "")
        + "    n=; IFS= read -r -d '' n < /proc/$p/cmdline\n"
        + "    n=${n##*/}\n"
        + "    case $n in ''|*[!A-Za-z0-9._:-]*) n=?;; esac\n"
        + "    echo \"$a $p $n\"\n"
        + "  done 2>/dev/null | sort -rn\n"
        + "}\n";
  }

  /**
   * 请后台应用放掉上下文。hwui 认的等级各版不一样：12、13 要 80 以上，14 只认正好 40，15 起 40 以上都认。
   * 系统记着每个进程上次的等级，不比它大就不送，所以每一轮加一（14 不能加，同一个进程只送得到一次）。
   * 系统会把缓存着的冻住（v168 日志里 Freezer enabled，10 秒以后）：冻着的收不到，要攒到它回前台才放，那时反而添乱。
   * 所以先请系统解开（过一会儿系统自己再冻上），解不开的不请，留给 {@link #kill}。
   * 急的时候一起请：虚拟机里起一个 cmd 要一两百毫秒，一个个来，等着的应用先等不及了。
   */
  static String trim(String pids, int round, boolean urgent) {
    String one = "warm $p && cmd activity send-trim-memory $p $l >/dev/null 2>&1 </dev/null && echo \"trim $n($p)\"";
    return list(pids, urgent ? BACK_ADJ : CACHED_ADJ)
        + "cold() { grep -q '^frozen 1' \"/sys/fs/cgroup$(sed -n 's/^0:://p' /proc/$1/cgroup)/cgroup.events\"; } 2>/dev/null\n"
        + "warm() {\n"
        + "  cold $1 || return 0\n"
        + "  cmd activity unfreeze $1 >/dev/null 2>&1 </dev/null\n"
        + "  ! cold $1\n"
        + "}\n"
        + "s=$(getprop ro.build.version.sdk)\n"
        + "l=" + (40 + round) + "\n"
        + "[ \"$s\" = 34 ] && l=40\n"
        + "[ \"$s\" -le 33 ] && l=" + (80 + round) + "\n"
        + (urgent ? "back | head -n " + URGENT + " | {\n"
            + "  while read a p n; do\n"
            + "    { " + one + "; } &\n"
            + "  done\n"
            + "  wait\n"
            + "}\n"
            : "i=0\n"
            + "back | while read a p n; do\n"
            + "  [ $i -lt " + SOFT + " ] || break\n"
            + "  " + one + " && i=$((i+1))\n"
            + "done\n")
        + "exit 0\n";
  }

  /**
   * 结束最久没用的几个缓存着的。动手前再看一眼：刚被切到前台的不算；正在出声的也不算（放音乐没有挂前台服务的，系统照样当它是缓存着的）。
   * 声音服务一秒没答就不等了
   */
  static String kill(String pids) {
    return list(pids, CACHED_ADJ)
        + "s=\" $(dumpsys -t 1 audio 2>/dev/null </dev/null | sed -n 's|.* u/pid:[0-9]*/\\([0-9]*\\) .*state:started.*|\\1|p' | tr '\\n' ' ') \"\n"
        + "i=0\n"
        + "back | while read a p n; do\n"
        + "  [ $i -lt " + KILL + " ] || break\n"
        + "  case $s in *\" $p \"*) continue;; esac\n"
        + "  read a < /proc/$p/oom_score_adj && [ \"$a\" -ge " + CACHED_ADJ + " ] && kill -9 $p && echo \"kill $n($p)\" && i=$((i+1))\n"
        + "done 2>/dev/null\n"
        + "exit 0\n";
  }
}
