package com.xycs.vmbench;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;

/**
 * 剪贴板同步的宿主这一半：在虚拟机里起助手（assets/vmclip.jar，源码 bench/android/vmclip，文件协议写在它的类注释里），
 * 经共享目录的 .clip/ 来回传文字。也给「输入文字」借道用（{@link #paste}）：中文只能走剪贴板 + 粘贴键。
 *
 * <p>剪贴板内容不写日志，文件读完就删（共享目录里同一个 uid 的客户机应用也读得到，别让密码躺在那儿）。
 *
 * <p>一次「起助手」对应一个 {@link Run}，它自己的线程负责拉起、心跳、收发；虚拟机停了、重启了、关了开关，那个线程自己收尾。
 */
public final class GuestClip implements PhoneClip.Sink {
  /** 引擎和手机那边（测试里换成假的） */
  public interface Io {
    /** 这次开机的标识，见 {@link GuestShell.Io#session} */
    Object session();

    /** 现在不能往虚拟机里送命令的原因，null = 可以 */
    String busy();

    GuestShell.Res run(String script, long timeoutMs) throws IOException;

    /** 把助手的 jar 拷到 dst */
    void helper(File dst) throws IOException;

    /** 虚拟机里复制了 text：放进手机剪贴板 */
    void toPhone(String text, boolean secret);

    /** 助手连通了：手机这边看看有没有要送过去的 */
    void ready();

    /** 状态变了，刷新界面 */
    void changed();
  }

  /** 借剪贴板输入时，剪贴板已经放好、该按粘贴键了 */
  public interface Paste {
    void press() throws IOException;
  }

  public static final int OFF = 0, STARTING = 1, ON = 2, FAILED = 3;
  static final String DIR = ".clip";
  /** 和助手里的 MAX 一样 */
  static final int MAX = 128 * 1024;
  /** 中途没了 / 没起来，自己再试几次（只在开着同步时） */
  private static final int RETRIES = 2;

  private final File dir;
  private final Io io;

  // 测试里调小
  long pollMs = 300, helloMs = 45_000, ackMs = 10_000, retryMs = 8_000;
  /** 只为输入文字起的助手，用完再留这么多轮（约一分钟），连着输几句不用每次重起 */
  int lingerPolls = 200;
  /** 这么多轮没见心跳变化就当助手没了。按轮数不按时间：手机冻结 App 时两边一起停，不能一醒来就误判 */
  int deadPolls = 100;

  /** 同步开着（开关打开、并且这次开机里没被停掉） */
  private volatile boolean wanted;
  private volatile Run cur;

  public volatile int state = OFF;
  /** STARTING / FAILED 时：在等什么 / 为什么没起来 */
  public volatile String why;
  /** 最近一次传了什么（只有方向和字数）或者为什么没传 */
  public volatile String note;
  public volatile boolean noteBad;
  public volatile long noteAt;

  public GuestClip(File share, Io io) {
    dir = new File(share, DIR);
    this.io = io;
  }

  /** 打开同步：开机完成、或者开着机时拨了开关。没起来过、失败了再点也是它 */
  public synchronized void start() {
    wanted = true;
    Run r = cur;
    if (r != null && r.dead == null) {  // 为输入文字起的那个还在：直接转正
      if (state == ON) io.ready();
      r.wake();
    } else {
      launch();
    }
    io.changed();
  }

  /** 关掉同步：助手看到会话没了就自己退出 */
  public synchronized void stop() {
    wanted = false;
    note = null;
    Run r = cur;
    if (r != null) r.leave();
    else set(OFF, null);
  }

  /** 虚拟机停了 / 重启了：助手已经没了，把目录清掉（里面可能有没来得及删的内容）。重启完由 onBooted 再 start */
  public synchronized void gone() {
    wanted = false;
    note = null;
    Run r = cur;
    cur = null;
    if (r != null) r.wake();
    VmStore.deleteTree(dir);
    set(OFF, null);
  }

  @Override
  public boolean listening() {
    return wanted && state == ON;
  }

  /** 手机上复制了新内容。哪个线程调都行，马上返回；还没送走又来一条就只送新的 */
  @Override
  public void push(String text, boolean secret) {
    Run r = cur;
    if (!wanted || r == null || text.isEmpty()) return;
    if (text.length() > MAX) {
      say("手机上复制的内容太长（" + text.length() + " 字），没传过去；一次最多 " + MAX / 1024 + "K 字", true);
      return;
    }
    r.push(new Msg(text, secret));
  }

  /**
   * 借虚拟机的剪贴板输入一段文字：放进去 → press 按粘贴键 → 把原来的放回去。阻塞，在后台线程调。
   * 助手没在跑就临时起一个。没输进去抛 IOException，消息能直接给人看；返回 false = 输了，但原来的剪贴板没能放回去。
   */
  public boolean paste(String text, Paste press) throws IOException {
    return paste(text, press, null);
  }

  /** wait 在等助手起来的时候反复调，抛出来就不等了；文字放进去以后不再调（一定要把原来的放回去） */
  boolean paste(String text, Paste press, GuestShell.Tick wait) throws IOException {
    if (text.length() > MAX) throw new IOException("太长了，一次最多 " + MAX / 1024 + "K 字");
    Run r;
    synchronized (this) {
      if (cur == null || cur.dead != null) launch();  // dead = 上一个正在收尾
      r = cur;
      r.users++;
    }
    try {
      r.await(wait);
      synchronized (r.sendLock) {
        // 虚拟机那边敏感标志由助手自己加，这里的标志没用
        boolean ok = false;
        try {
          r.post("p", text, false);
          press.press();
          ok = true;
        } finally {
          try {
            r.post("r", "", false);
          } catch (IOException e) {  // 上面已经在抛的话，让上面那个出去
            if (ok) return false;
          }
        }
        return true;
      }
    } finally {
      synchronized (this) {
        r.users--;
      }
      r.idle = 0;
    }
  }

  private void launch() {
    Run r = new Run(io.session());
    cur = r;
    set(STARTING, null);
    Thread t = new Thread(r, "clip");
    t.setDaemon(true);
    t.start();
  }

  private void set(int s, String w) {
    boolean diff = state != s || (w == null ? why != null : !w.equals(why));
    why = w;
    state = s;
    if (diff) io.changed();
  }

  private void say(String s, boolean bad) {
    note = s;
    noteBad = bad;
    noteAt = System.currentTimeMillis();
    io.changed();
  }

  private static final class Msg {
    final String text;
    final boolean secret;

    Msg(String text, boolean secret) {
      this.text = text;
      this.secret = secret;
    }
  }

  /** 虚拟机没了 / 换了会话 / 关了开关：不是出错，安静收尾 */
  private static final class Gone extends IOException {
    Gone() {
      super("虚拟机停了，没做完");
    }
  }

  private final class Run implements Runnable {
    final Object vm;
    /** 一次只有一条在途：输入文字的「放进去 … 放回去」中间不能插进同步的内容 */
    final Object sendLock = new Object();
    int users;  // GuestClip.this 保护
    volatile int idle;
    private volatile Msg pending;
    private volatile boolean up;
    private volatile String dead;
    private volatile String id = "";
    private long seq;
    private String sentFlag, gotSeq, noteSeq;

    Run(Object vm) {
      this.vm = vm;
    }

    // ---- 别的线程调 ----

    synchronized void push(Msg m) {
      pending = m;
      notifyAll();
    }

    synchronized void wake() {
      notifyAll();
    }

    synchronized void leave() {
      idle = lingerPolls;  // 正在输入文字的话等它输完（users > 0 时不走）
      pending = null;
      notifyAll();
    }

    /** 等助手连通 */
    void await(GuestShell.Tick tick) throws IOException {
      long end = System.nanoTime() + (30_000 + helloMs) * 1_000_000;
      synchronized (this) {
        while (!up) {
          if (tick != null) tick.tick();
          if (dead != null) throw new IOException(dead);
          // 先设 dead 再摘 cur，所以这里要再看一次 dead
          if (!alive()) throw dead != null ? new IOException(dead) : new Gone();
          if (System.nanoTime() > end) throw new IOException("剪贴板助手没起来" + (why != null ? "：" + why : ""));
          pause(pollMs);
        }
      }
    }

    /** 送一条过去，等助手说收到 */
    void post(String kind, String text, boolean secret) throws IOException {
      synchronized (sendLock) {
        String head = id + " " + ++seq + " ";
        write("h2g", head + kind + (secret ? " s\n" : " -\n") + text);
        try {
          long end = System.nanoTime() + ackMs * 1_000_000;
          while (true) {
            String a = read("ack");
            if (a != null && a.startsWith(head)) {
              if (a.startsWith("!", head.length())) throw new IOException("虚拟机的剪贴板不让写（" + a.substring(head.length() + 1).trim() + "）");
              return;
            }
            if (!alive()) throw new Gone();
            if (System.nanoTime() > end) throw new IOException("剪贴板助手没有回应");
            nap(Math.min(pollMs, 100));
          }
        } finally {
          new File(dir, "h2g").delete();
        }
      }
    }

    // ---- 自己的线程 ----

    @Override
    public void run() {
      String err = null;
      for (int n = 0; ; ) {
        try {
          open();
          long t0 = System.nanoTime();
          try {
            serve();
          } finally {
            synchronized (this) {
              up = false;
            }
            if (System.nanoTime() - t0 > 600_000_000_000L) n = 0;  // 跑了十分钟才没的，不算连着失败
          }
          break;
        } catch (Gone e) {
          break;
        } catch (IOException | RuntimeException e) {
          err = e.getMessage() != null ? e.getMessage() : e.toString();
          if (!wanted || !alive() || n++ >= RETRIES) break;
          synchronized (GuestClip.this) {
            if (cur == this) set(STARTING, err + "；马上再试");
          }
          pauseQuiet(retryMs);
          if (!alive()) break;
          err = null;
        }
      }
      dead = err != null ? err : io.session() != vm || vm == null ? new Gone().getMessage() : "剪贴板助手已经退出";
      synchronized (GuestClip.this) {
        if (cur == this) {
          boolean on = alive();
          cur = null;
          clean();
          if (err != null && wanted) set(FAILED, err);
          else if (wanted && on) GuestClip.this.launch();  // 正收尾时又把开关打开了
          else set(OFF, null);
        }
      }
      wake();
    }

    private boolean alive() {
      return cur == this && io.session() == vm && vm != null;
    }

    private void check() throws Gone {
      if (!alive()) throw new Gone();
    }

    private void checkOpen() throws Gone {
      check();
      synchronized (GuestClip.this) {
        if (!wanted && users == 0) throw new Gone();
      }
    }

    private void open() throws IOException {
      String b;
      while ((b = io.busy()) != null) {  // 开机后正好在测速、抓现场：等它们完
        checkOpen();
        if (!wanted) throw new IOException(b);
        synchronized (GuestClip.this) {
          if (cur == this) set(STARTING, b);
        }
        pauseQuiet(2000);
      }
      checkOpen();
      synchronized (GuestClip.this) {
        if (cur == this) set(STARTING, null);
      }
      dir.mkdirs();
      clean();
      new File(dir, "log").delete();
      id = Long.toHexString(System.nanoTime() ^ System.identityHashCode(this) * 0x9E3779B97F4A7C15L);
      sentFlag = null;
      gotSeq = noteSeq = "";
      io.helper(new File(dir, "vmclip.jar"));
      flag();
      GuestShell.Res r = io.run(script(id), 40_000);
      if (r.rc != 0) throw new IOException("助手放不进虚拟机：" + tail(r.errText()));
      long end = System.nanoTime() + helloMs * 1_000_000;
      while (true) {
        checkOpen();
        String h = read("hello");
        if (h != null && h.startsWith(id + " ")) break;
        if (System.nanoTime() > end) {
          String n = read("note"), log = readTail("log");
          throw new IOException("助手没有回应" + (n != null && n.startsWith(id + " ") ? "：" + tail(n.substring(id.length() + 1))
              : log.isEmpty() ? "（没有输出）" : "：" + tail(log)));
        }
        pauseQuiet(pollMs);
      }
      idle = 0;
      synchronized (this) {
        up = true;
        notifyAll();
      }
      synchronized (GuestClip.this) {
        check();
        set(ON, null);
      }
      if (wanted) io.ready();
    }

    private void serve() throws IOException {
      String beat = "";
      int still = 0;
      while (true) {
        check();
        flag();
        synchronized (GuestClip.this) {
          if (!wanted && users == 0 && idle++ >= lingerPolls) return;
        }
        Msg m;
        synchronized (this) {
          m = pending;
          pending = null;
        }
        if (m != null && wanted) {
          try {
            post("c", m.text, m.secret);
            say("手机 → 虚拟机，" + m.text.length() + " 字", false);
          } catch (Gone e) {
            throw e;
          } catch (IOException e) {  // 一次没传过去不等于助手没了，那个看心跳
            say("没传到虚拟机：" + e.getMessage(), true);
          }
        }
        take();
        notes();
        String h = read("hello");
        if (h != null && !h.equals(beat)) {
          beat = h;
          still = 0;
        } else if (++still > deadPolls) {
          throw new IOException("助手中途停了：" + tail(readTail("log")));
        }
        synchronized (this) {
          if (pending == null) pauseQuiet(pollMs);
        }
      }
    }

    /** 收虚拟机那边复制的内容。先改名再读：读完再删原名的话，中间新来的一条会被一起删掉 */
    private void take() {
      File f = new File(dir, "g2h"), t = new File(dir, "g2h.in");
      if (!f.exists() || !f.renameTo(t)) return;
      String s = read("g2h.in");
      t.delete();
      int nl = s == null ? -1 : s.indexOf('\n');
      if (nl < 0) return;
      String[] h = s.substring(0, nl).split(" ");
      String text = s.substring(nl + 1);
      if (h.length < 3 || !h[0].equals(id) || h[1].equals(gotSeq) || !wanted || text.isEmpty() || text.length() > MAX) return;
      gotSeq = h[1];
      io.toPhone(text, h[2].equals("s"));
      say("虚拟机 → 手机，" + text.length() + " 字", false);
    }

    private void notes() {
      String s = read("note");
      if (s == null) return;
      String[] h = s.split(" ", 4);
      if (h.length < 4 || !h[0].equals(id) || h[1].equals(noteSeq)) return;
      noteSeq = h[1];
      if (!wanted) return;
      if (h[2].equals("long")) say("虚拟机里复制的内容太长（" + h[3] + " 字），没传过来；一次最多 " + MAX / 1024 + "K 字", true);
      else say("虚拟机的剪贴板读不了：" + tail(h[3]), true);
    }

    /** session 文件：助手靠它知道该不该继续跑、要不要往外传 */
    private void flag() throws IOException {
      String f = id + (wanted ? " 1" : " 0");
      if (f.equals(sentFlag)) return;
      synchronized (GuestClip.this) {
        check();  // 虚拟机停了以后别再把目录写回来
        write("session", f);
      }
      sentFlag = f;
    }

    private synchronized void pauseQuiet(long ms) {
      try {
        pause(ms);
      } catch (IOException e) {  // 没人会打断自己的线程；真被打断就当睡醒了
      }
    }

    private void pause(long ms) throws IOException {
      try {
        wait(ms);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new GuestShell.Cancelled();
      }
    }
  }

  private static void nap(long ms) throws IOException {
    try {
      Thread.sleep(ms);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new GuestShell.Cancelled();
    }
  }

  /**
   * 控制台的环境里没有 BOOTCLASSPATH（它起得比 init 的 load_exports 早），没有它 app_process 起不来，所以从系统生成的文件里补。
   * 那个文件每行是「export 名 值」，不是 sh 语法，不能直接 source。安卓 10、11 没有这个文件，同样的行写在 /init.environ.rc 里。
   */
  static final String BOOTCP = "for F in /data/system/environ/classpath /init.environ.rc; do\n"
      + "[ -z \"$BOOTCLASSPATH\" ] && [ -r $F ] && while read -r e k v; do [ \"$e\" = export ] && export \"$k=$v\"; done <$F\ndone\n"
      + "[ -n \"$BOOTCLASSPATH\" ] || { echo 找不到 BOOTCLASSPATH >&2; exit 1; }\n";

  /**
   * 起助手的脚本，经 GuestShell 跑（它会 nsenter 进 pid 1 的挂载空间，那里才有完整的 /apex）。
   */
  static String script(String id) {
    return GuestShell.raw("S=" + GuestShell.GUEST_SHARE + "/" + DIR + "; J=/data/local/tmp/vmclip.jar\n"
        + "cat $S/vmclip.jar >$J.n && chmod 644 $J.n && mv $J.n $J || exit 1\n"
        + BOOTCP
        + "cd /\n"
        + "CLASSPATH=$J setsid app_process /system/bin --nice-name=vmclip com.xycs.vmclip.Main $S " + id + " </dev/null >$S/log 2>&1 &\n");
  }

  // ---- 文件 ----

  /** 除了日志和 jar 都删掉；助手看不到 session 就退出 */
  private void clean() {
    for (String n : new String[] {"session", "h2g", "g2h", "g2h.in", "ack", "hello", "note", "h2g.tmp", "g2h.tmp"}) new File(dir, n).delete();
  }

  /** 给人看的一小段：最后一行有字的，最多 160 字 */
  private static String tail(String s) {
    String t = s.trim();
    t = t.substring(t.lastIndexOf('\n') + 1).trim();
    return t.isEmpty() ? "没有更多信息" : t.length() > 160 ? t.substring(0, 160) + "…" : t;
  }

  private void write(String name, String s) throws IOException {
    File t = new File(dir, name + ".tmp");
    try (FileOutputStream o = new FileOutputStream(t)) {
      o.write(s.getBytes(StandardCharsets.UTF_8));
    }
    if (!t.renameTo(new File(dir, name))) throw new IOException("共享目录写不了");
  }

  private String read(String name) {
    File f = new File(dir, name);
    if (!f.exists()) return null;
    try (FileInputStream in = new FileInputStream(f)) {
      byte[] b = new byte[(int) Math.min(MAX * 4L + 256, in.getChannel().size())];
      int n = 0, r;
      while (n < b.length && (r = in.read(b, n, b.length - n)) > 0) n += r;
      return new String(b, 0, n, StandardCharsets.UTF_8);
    } catch (IOException e) {
      return null;
    }
  }

  private String readTail(String name) {
    try (RandomAccessFile r = new RandomAccessFile(new File(dir, name), "r")) {
      long from = Math.max(0, r.length() - 4000);
      byte[] b = new byte[(int) (r.length() - from)];
      r.seek(from);
      r.readFully(b);
      return new String(b, StandardCharsets.UTF_8);
    } catch (IOException e) {
      return "";
    }
  }
}
