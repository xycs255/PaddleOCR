package com.xycs.vmbench;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 一键自检：开着机，把传文件、剪贴板、声音、横屏这些功能挨个真做一遍，每项给出通过 / 没过和原因。用户点一次、复制一次，
 * 不用照着清单一条条试。
 *
 * <p>只用和正式功能同一套代码（{@link GuestShell}、{@link GuestFiles}、{@link GuestClip}、{@link GuestRotation}），
 * 这里通过了才说明那个功能能用。做完不留东西：临时文件删掉、横屏转回、剪贴板放回原来的。
 * 一项失败不影响后面的；命令通道不通、或者虚拟机中途停了，剩下的都标「没测」。
 *
 * <p>阻塞，在后台线程里跑。引擎和手机那边都从 {@link Host} 进来，单测里换成假的。
 */
final class SelfCheck {
  static final int OK = 0, WARN = 1, FAIL = 2, SKIP = 3;
  static final String[] MARK = {"通过", "留意", "没过", "没测"};
  static final String FILE = "selfcheck.txt", TITLE = "一键自检";
  /** 摘要里这一节最多这么多字 */
  static final int BUDGET = 1800;
  /** 崩溃的调用栈最多这么多字 */
  private static final int DETAIL_MAX = 150, CRASH_BUDGET = 6000;

  /** 引擎和手机那边 */
  interface Host {
    /** 这次开机的标识，没在跑返回 null */
    Object session();

    GuestShell guest();

    /** 放一段字进虚拟机的剪贴板再把原来的放回去；false = 原来的没能放回去 */
    boolean clip(String text) throws IOException;

    void pressBack();

    /** 渲染器统计，取一次清零一次 */
    String gfxStats();

    /** 在虚拟机里跑的小助手（vmclip.jar），拷到 dst */
    void helper(File dst) throws IOException;

    /** 这次开机的声音统计；没有声卡返回 null */
    VmSound.Stats sound();

    /** 是从 App 里要求关机、重启的（不是虚拟机自己崩了、自己重启了） */
    boolean asked();

    /** 手机的播放器打不开的原因；null = 没有问题 */
    String soundError();

    /** 手机这边点了静音 */
    boolean soundMuted();

    /** 手机自己的媒体音量是 0 */
    boolean phoneVolumeZero();

    /** 等开机后自动跑的诊断都发出去（它们占着控制台）；开机早就过了就马上返回 */
    void settle() throws IOException;

    /** 转成横屏以后又被别人转回去了（或者正在转） */
    boolean turnedBack();

    /** 换一档屏幕刷新率再换回来：{状态, 说明} */
    Object[] refresh() throws IOException;

    /** 型号、序列号这些改成了没有：{状态, 说明}，说明里只有项名 */
    Object[] identity(GuestShell.Tick tick) throws IOException;

    /** 手机现在的电量；「电量跟随手机」关着、手机没报、用户自己写了 vmbatt= 是 null */
    GuestDefaults.Battery battery();

    /** 这次开机的原生崩溃（{@link Tombstones#script}），顺便记下来给诊断摘要用 */
    Tombstones.Found crashes(GuestShell.Tick tick) throws IOException;

    /** 模拟的 Wi-Fi 连着没有：{状态, 说明} */
    Object[] wifi() throws IOException;

    /** 上不了网时问：是不是虚拟机里的 Wi-Fi 关着、还在连。是就返回 {状态, 说明}，不是（或者用的是以太网）返回 null */
    Object[] noNet() throws IOException;

    /** 现在不能试横屏的原因；null = 可以 */
    String cannotRotate();

    /** 转成横屏 / 转回，等它做完；返回失败原因，null = 成功 */
    String rotate(boolean land) throws IOException;

    boolean net();

    /** 域名解析不了时多说两句：手机自己能不能解析这几个名字，网络程序那边是什么情况。最多等几秒，能取消 */
    String netDetail(List<String> names) throws IOException;

    /** 依次试着连的主机，前一个不行才试下一个 */
    List<String> netHosts();

    /** 虚拟机的磁盘所在的目录 */
    File disk();

    long now();

    /** 报进度（done = -1：还是那一项，只看看要不要取消）；用户取消了就抛 {@link GuestShell.Cancelled} */
    void step(int done, int all, String what) throws IOException;
  }

  static final class Item {
    /** 稳定的短名字，远程实验室回传用 */
    final String id;
    final String name;
    final int state;
    final String detail;
    /** 很多行的详情（崩溃的调用栈）；没有是空的。诊断摘要里另有一节，所以 {@link Report#section} 不带它 */
    final String more;

    Item(String id, String name, int state, String detail) {
      this(id, name, state, detail, "");
    }

    Item(String id, String name, int state, String detail, String more) {
      this.id = id;
      this.name = name;
      this.state = state;
      this.detail = detail;
      this.more = more;
    }
  }

  static final class Report {
    final long time;
    final String version;
    final List<Item> items;
    /** 没做完就取消了，后面的都是「没测」 */
    final boolean partial;

    Report(long time, String version, List<Item> items) {
      this(time, version, items, false);
    }

    Report(long time, String version, List<Item> items, boolean partial) {
      this.partial = partial;
      this.time = time;
      this.version = version;
      this.items = Collections.unmodifiableList(new ArrayList<>(items));
    }

    int count(int state) {
      int n = 0;
      for (Item i : items) if (i.state == state) n++;
      return n;
    }

    /** 没过的那几项的短名字，逗号隔开 */
    String ids(int state) {
      StringBuilder b = new StringBuilder();
      for (Item i : items) if (i.state == state) b.append(b.length() > 0 ? "," : "").append(i.id);
      return b.toString();
    }

    String summary() {
      StringBuilder b = new StringBuilder("通过 " + count(OK) + " 项");
      if (count(FAIL) > 0) b.append("，没过 ").append(count(FAIL)).append(" 项");
      if (count(WARN) > 0) b.append("，留意 ").append(count(WARN)).append(" 项");
      if (count(SKIP) > 0) b.append("，没测 ").append(count(SKIP)).append(" 项");
      if (partial) b.append("（中途取消，没做完）");
      return b.toString();
    }

    /** 诊断摘要里的一节。没过的放前面，字数不够时先略掉通过的 */
    String section() {
      StringBuilder b = new StringBuilder("==" + TITLE + "==\n");
      b.append(new java.text.SimpleDateFormat("MM-dd HH:mm", Locale.ROOT).format(new java.util.Date(time)))
          .append("，App ").append(version).append("：").append(summary()).append('\n');
      int left = 0;
      for (int st : new int[] {FAIL, WARN, SKIP, OK}) {
        for (Item i : items) {
          if (i.state != st) continue;
          String l = MARK[st] + " " + i.name + "：" + i.detail + "\n";
          if (b.length() + l.length() > BUDGET - 20) left++;
          else b.append(l);
        }
      }
      if (left > 0) b.append("（还有 ").append(left).append(" 项略）\n");
      return b.toString();
    }

    /** 单独复制自检结果时用：后面带上详情 */
    String full() {
      StringBuilder b = new StringBuilder(section());
      for (Item i : items) if (!i.more.isEmpty()) b.append("--").append(i.name).append("--\n").append(i.more);
      return b.toString();
    }

    void save(File f) throws IOException {
      StringBuilder b = new StringBuilder("v1\t" + time + "\t" + version + (partial ? "\tpartial" : "") + "\n");
      for (Item i : items) b.append(i.id).append('\t').append(i.state).append('\t').append(i.name).append('\t').append(i.detail)
          .append(i.more.isEmpty() ? "" : "\t" + i.more.replace('\t', ' ').replace('\n', '\u0001')).append('\n');
      File t = new File(f.getPath() + ".tmp");
      try (FileOutputStream o = new FileOutputStream(t)) {
        o.write(b.toString().getBytes(StandardCharsets.UTF_8));
      }
      if (!t.renameTo(f)) throw new IOException("自检结果没存成");
    }

    /** 没测过、文件坏了返回 null */
    static Report load(File f) {
      try {
        if (!f.isFile() || f.length() > 64 << 10) return null;
        byte[] raw = new byte[(int) f.length()];
        try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
          r.readFully(raw);
        }
        String[] l = new String(raw, StandardCharsets.UTF_8).split("\n");
        String[] h = l[0].split("\t", -1);
        if (!h[0].equals("v1")) return null;
        List<Item> items = new ArrayList<>();
        for (int i = 1; i < l.length; i++) {
          String[] p = l[i].split("\t", -1);
          int st = Integer.parseInt(p[1]);
          if (st < OK || st > SKIP) return null;
          items.add(new Item(p[0], p[2], st, p[3], p.length > 4 ? p[4].replace('\u0001', '\n') : ""));
        }
        return new Report(Long.parseLong(h[1]), h[2], items, h.length > 3);
      } catch (IOException | RuntimeException e) {
        return null;
      }
    }
  }

  /** 一项：做完返回结果；抛 IOException 就是没过，消息是原因 */
  private interface Body {
    Item run() throws IOException;
  }

  private static final class Check {
    final String id, name;
    final Body body;
    /** 不用虚拟机也能做 */
    final boolean local;

    Check(String id, String name, boolean local, Body body) {
      this.id = id;
      this.name = name;
      this.local = local;
      this.body = body;
    }
  }

  private final Host h;
  private String id, name;
  private int total;
  // 测试里调小
  long toneWaitMs = 5000, settleMs = 90_000;
  String tmp = "/data/local/tmp", bootcp = GuestClip.BOOTCP, battery = GuestDefaults.BATTERY_FILE;
  int payload = 1 << 20;

  SelfCheck(Host h) {
    this.h = h;
  }

  private Check[] checks() {
    return new Check[] {
      new Check("shell", "命令通道", false, this::shell),
      new Check("system", "系统服务和时间", false, this::system),
      new Check("tee", "安全密钥", false, this::tee),
      new Check("space", "内存和空间", false, this::space),
      new Check("keys", "按键和画面刷新", false, this::keys),
      new Check("screen", "画面内容", false, this::screen),
      new Check("clip", "剪贴板和输入", false, this::clip),
      new Check("files", "传文件", false, this::files),
      new Check("install", "安装服务", false, this::install),
      new Check("sound", "声音", false, this::sound),
      new Check("net", "网络", false, this::net),
      new Check("wifi", "Wi-Fi 连接", false, this::wifi),
      new Check("rotate", "横屏", false, this::rotate),
      new Check("refresh", "屏幕刷新率", false, this::refresh),
      new Check("battery", "电量", false, this::battery),
      new Check("ident", "手机信息", false, this::ident),
      new Check("sparse", "快照用的磁盘拷贝", true, this::sparse),
    };
  }

  /** 一共几项（界面上写的数） */
  static final int COUNT = new SelfCheck(null).checks().length;

  /** 取消了也返回（partial = true）：已经测出来的留着，没做的标「没测」 */
  Report run(String version) {
    Check[] all = checks();
    List<Item> items = new ArrayList<>();
    Object ses = h.session();
    String stop = ses == null ? "虚拟机没在运行" : null;
    boolean cancelled = false;
    total = all.length;
    for (int i = 0; i < all.length; i++) {
      Check c = all[i];
      id = c.id;
      name = c.name;
      if (stop == null && h.session() != ses) stop = STOPPED;
      if (cancelled || stop != null && !c.local) {
        items.add(item(SKIP, stop != null ? stop : "取消了"));
        continue;
      }
      Item r;
      try {
        h.step(i, all.length, c.name);
        r = c.body.run();
      } catch (GuestShell.Cancelled e) {
        cancelled = true;
        r = item(SKIP, "取消了");
      } catch (IOException | RuntimeException e) {
        r = item(FAIL, e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
      }
      if (!c.local && stop == null && h.session() != ses) {
        // 是我们要它停的，这一项的失败说明不了什么；不是的话，很可能就是这一项把虚拟机弄崩的，一定要算没过
        stop = STOPPED;
        if (!h.asked()) r = item(FAIL, "测这一项时虚拟机自己停了或重启了（不是从 App 里关的）");
        else if (r.state != OK) r = item(SKIP, STOPPED);
      }
      items.add(r);
      if (c.id.equals("shell") && r.state == FAIL) stop = "命令通道不通，做不了";
    }
    return new Report(h.now(), version, items, cancelled);
  }

  private static final String STOPPED = "虚拟机中途停了或重启了";

  /** 每条命令都带着它跑：点了取消马上停，不用等命令自己结束 */
  private final GuestShell.Tick tick = this::tick;

  private void tick() throws IOException {
    h.step(-1, 0, null);
  }

  private GuestShell.Res guest(String script, long ms) throws IOException {
    try (GuestShell.Task t = h.guest().open()) {
      return t.exec(script, ms, tick);
    }
  }

  private void nap(long ms) throws IOException {
    tick();
    try {
      Thread.sleep(ms);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new GuestShell.Cancelled();
    }
  }

  private Item item(int state, String detail) {
    String d = detail.replaceAll("[\\t\\r\\n]+", " ").trim();
    return new Item(id, name, state, d.length() > DETAIL_MAX ? d.substring(0, DETAIL_MAX - 1) + "…" : d);
  }

  private String sec(long from) {
    return String.format(Locale.ROOT, "%.1f 秒", Math.max(0, h.now() - from) / 1000.0);
  }

  /** 跑一段脚本，非 0 就抛 */
  private String sh(String script, long ms, String what) throws IOException {
    GuestShell.Res r = guest(GuestShell.raw(script), ms);
    if (r.rc != 0) throw new IOException(what + "（代码 " + r.rc + "）" + tail(r));
    return r.outText();
  }

  private static String tail(GuestShell.Res r) {
    String s = r.errText().isEmpty() ? r.outText() : r.errText();
    s = s.substring(s.lastIndexOf('\n') + 1);
    return s.isEmpty() ? "" : "：" + s;
  }

  /** 「名=值」一行一个的输出里取一个；没有返回空 */
  static String val(String out, String key) {
    for (String l : out.split("\n")) if (l.startsWith(key + "=")) return l.substring(key.length() + 1).trim();
    return "";
  }

  private static long num(String s, long def) {
    try {
      return Long.parseLong(s);
    } catch (NumberFormatException e) {
      return def;
    }
  }

  // ---- 各项 ----

  /** 刚开完机时自动诊断占着控制台，命令要排队：等到有一条能跑为止，免得把好的虚拟机说成不通 */
  private void waitConsole() throws IOException {
    h.settle();
    Object ses = h.session();
    long end = h.now() + settleMs;
    while (true) {
      try {
        guest("exit 0", 30_000);
        break;
      } catch (GuestShell.Cancelled e) {
        throw e;
      } catch (IOException e) {
        if (h.session() != ses || h.now() >= end) throw e;
        nap(300);
      }
    }
    h.step(0, total, name);
  }

  private Item shell() throws IOException {
    waitConsole();
    long t = h.now();
    String o = sh("echo uid=$(id -u); echo rel=$(getprop ro.build.version.release); echo boot=$(getprop sys.boot_completed)", 30_000, "命令没跑成");
    String took = sec(t);
    if (!val(o, "uid").equals("0")) return item(FAIL, "不是 root 身份（uid " + val(o, "uid") + "）");
    if (!val(o, "boot").equals("1")) return item(FAIL, "系统说自己还没开完机");
    return item(OK, "root 身份，安卓 " + val(o, "rel") + "，来回 " + took);
  }

  private Item system() throws IOException {
    String o = sh("u=$(cut -d. -f1 /proc/uptime)\necho now=$(date +%s)\necho up=$u\n"
        + "echo bad=$(getprop | sed -n 's/^\\[init\\.svc\\.\\(.*\\)\\]: \\[restarting\\]$/\\1/p' | head -n 8)\n"
        + "m=; for p in system_server surfaceflinger; do pidof $p >/dev/null || m=\"$m $p\"; done; echo gone=$m\nexit 0", 30_000, "查不了系统状态");
    if (!val(o, "gone").isEmpty()) return item(FAIL, "没在跑：" + val(o, "gone"));
    String bad = val(o, "bad");
    long off = num(val(o, "now"), 0) - h.now() / 1000;
    List<String> w = new ArrayList<>();
    if (!bad.isEmpty()) w.add("反复重启的服务：" + bad);
    if (Math.abs(off) > 30) w.add("虚拟机的时间" + (off > 0 ? "快" : "慢") + " " + Math.abs(off) + " 秒");
    String more = "";
    try {
      Tombstones.Found f = h.crashes(tick);
      if (f.count > 0) {
        w.add(f.brief());
        if (!f.video().isEmpty()) w.add(f.video());
        more = f.details(CRASH_BUDGET);
      }
    } catch (GuestShell.Cancelled e) {
      throw e;
    } catch (IOException e) {
      w.add("没查成有没有原生进程崩溃：" + e.getMessage());
    }
    if (!w.isEmpty()) {
      Item i = item(WARN, join(w));
      return new Item(i.id, i.name, i.state, i.detail, more);
    }
    return item(OK, "服务都在，时间差 " + Math.abs(off) + " 秒，开机 " + num(val(o, "up"), 0) / 60 + " 分钟没有原生进程崩溃");
  }

  private static String join(List<String> l) {
    StringBuilder b = new StringBuilder();
    for (String s : l) b.append(b.length() > 0 ? "；" : "").append(s);
    return b.toString();
  }

  private Item space() throws IOException {
    String o = sh("echo mem=$(sed -n 's/^MemAvailable: *\\([0-9]*\\).*/\\1/p' /proc/meminfo)\necho all=$(sed -n 's/^MemTotal: *\\([0-9]*\\).*/\\1/p' /proc/meminfo)\n"
        + "set -- $(df -k /data | tail -n 1)\necho free=$4", 20_000, "查不了内存和空间");
    long mem = num(val(o, "mem"), -1), all = num(val(o, "all"), -1), free = num(val(o, "free"), -1);
    if (mem < 0 || all < 0 || free < 0) return item(WARN, "没查全：" + o.trim().replace('\n', '，'));
    mem /= 1024;
    all /= 1024;
    free /= 1024;
    String s = "可用内存 " + mem + " / " + all + " MB，/data 剩 " + free + " MB";
    return item(mem < 150 || free < 500 ? WARN : OK, s + (mem < 150 ? "，内存很紧" : "") + (free < 500 ? "，空间快满了" : ""));
  }

  private static final Pattern POSTS = Pattern.compile("(rcFBPost|rcCompose|rcComposeAsync|rcComposeWithoutPost) (\\d+) 次，平均 ([0-9.]+) ms");

  /**
   * 渲染器收到的帧数和平均间隔（毫秒）。合成器每帧走哪条指令看有没有要客户机自己合成的层（模糊、省电模式都会变），
   * 所以几条都算；rcComposeWithoutPost 可能和送显成对出现，只在没有别的时才算。
   */
  static String[] frames(String gfx) {
    Matcher m = POSTS.matcher(gfx);
    int sum = 0, best = 0, alone = 0;
    String gap = "0", aloneGap = "0";
    while (m.find()) {
      int n = Integer.parseInt(m.group(2));
      if (m.group(1).equals("rcComposeWithoutPost")) {
        alone = n;
        aloneGap = m.group(3);
        continue;
      }
      sum += n;
      if (n > best) {
        best = n;
        gap = m.group(3);
      }
    }
    return sum > 0 ? new String[] {"" + sum, gap} : new String[] {"" + alone, aloneGap};
  }

  /** 拉下通知栏，用返回键收起：按键走的是和手指一样的触摸屏设备，动画期间渲染器应该收到很多帧 */
  private Item keys() throws IOException {
    String o;
    String gfx;
    boolean closed = false;
    try (GuestShell.Task t = h.guest().open()) {
      h.gfxStats();  // 清零
      File ready = t.file("ready");
      boolean[] sent = new boolean[1];
      GuestShell.Res r = t.exec("timeout 8 getevent -l -c 4 >ev 2>&1 &\np=$!\ncmd statusbar expand-notifications\nsleep 1.5\necho 1 >ready\nwait $p\n"
          + "sleep 0.7\ncmd statusbar collapse\ncat ev", 40_000, () -> {
        tick();
        if (!sent[0] && ready.exists()) {
          sent[0] = true;
          h.pressBack();
        }
      });
      o = r.outText();
      gfx = String.valueOf(h.gfxStats());
      if (r.rc != 0) throw new IOException("脚本没跑成" + tail(r));
      closed = true;
    } finally {
      if (!closed) quiet("cmd statusbar collapse");  // 取消、超时：别让通知栏一直挂着
    }
    boolean key = o.contains("KEY_BACK") || o.contains("009e");
    String[] fr = frames(gfx);
    int frames = Integer.parseInt(fr[0]);
    String f = frames > 0 ? "通知栏动画出了 " + frames + " 帧，平均间隔 " + fr[1] + " 毫秒" : "通知栏动画期间渲染器没收到画面";
    if (!key && o.contains("ABS_MT")) return item(WARN, "测的时候有人碰了虚拟机的画面，按键没看清：别碰再测一次；" + f);
    if (!key) return item(FAIL, "手机按了返回，虚拟机没收到按键；" + f);
    return item(frames < 5 ? WARN : OK, "返回键收到了；" + f);
  }

  /** 截一张虚拟机自己的屏幕，看是不是只有一种颜色（全黑） */
  private Item screen() throws IOException {
    try (GuestShell.Task t = h.guest().open()) {
      GuestShell.Res r = t.exec("screencap f0 || exit 1\ndumpsys power | grep -m1 -o 'mWakefulness=[A-Za-z]*'\nexit 0", 40_000, tick);
      if (r.rc != 0) throw new IOException("虚拟机里截不了屏" + tail(r));
      boolean asleep = r.outText().contains("Asleep") || r.outText().contains("Dozing");
      int[] s = pixels(t.file("f0"));
      String size = s[0] + "×" + s[1];
      if (s[2] > 1) return item(OK, size + "，画面正常（抽样有" + (s[2] >= MANY ? "很多" : " " + s[2] + " ") + "种颜色）");
      return asleep ? item(WARN, size + "，虚拟机的屏幕是关着的：点亮后再测一次") : item(FAIL, size + "，整个画面只有一种颜色（黑屏？）");
    }
  }

  private static final int MANY = 32;

  /** screencap 的原始格式：宽、高、像素格式（、色域），后面每像素 4 字节。返回 {宽, 高, 抽样到的颜色数} */
  static int[] pixels(File f) throws IOException {
    try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
      if (r.length() < 16) throw new IOException("截图是空的");
      byte[] b = new byte[8];
      r.readFully(b);
      ByteBuffer n = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);
      long w = n.getInt(), hh = n.getInt(), body = w * hh * 4, head = r.length() - body;
      if (w <= 0 || hh <= 0 || w > 16384 || hh > 16384 || head != 12 && head != 16) throw new IOException("截图的大小不对（" + w + "×" + hh + "，" + r.length() + " 字节）");
      Set<Integer> seen = new HashSet<>();
      byte[] row = new byte[(int) w * 4];
      for (int y = 0; y < 40 && seen.size() < MANY; y++) {
        r.seek(head + (hh - 1) * y / 39 * w * 4);
        r.readFully(row);
        for (int x = 0; x + 2 < row.length && seen.size() < MANY; x += 28) seen.add((row[x] & 0xff) << 16 | (row[x + 1] & 0xff) << 8 | row[x + 2] & 0xff);
      }
      return new int[] {(int) w, (int) hh, seen.size()};
    }
  }

  private Item clip() throws IOException {
    long t = h.now();
    boolean back = h.clip("自检 café 123");
    String took = sec(t);
    // 键码 0 什么也不做，只看 input 命令自己起不起得来
    String o = sh("input keyevent 0 2>&1", 30_000, "剪贴板好了，但模拟按键的 input 命令没跑成");
    if (o.contains("Exception") || o.contains("Error")) return item(FAIL, "剪贴板好了，但 input 命令报错：" + o);
    if (!back) return item(WARN, "文字放进去了（" + took + "），但原来的剪贴板没能放回去");
    return item(OK, "中文放进虚拟机的剪贴板又放回了原来的（" + took + "），模拟按键能用");
  }

  private static final String NAME = "自检 ~vmcheck.bin";

  /** 上次测到一半断了留在 Download 里的（重名时会加 (1)） */
  private static String oldFiles(String dir) {
    String d = GuestShell.sq(GuestShell.raw(dir + "/自检 ~vmcheck"));
    return "rm -f " + d + ".bin " + d + "' ('[0-9]*').bin'\n";
  }

  /** 发一个随机内容的文件过去、列目录找到它、取回来逐字节比 */
  private Item files() throws IOException {
    byte[] data = new byte[payload];
    new Random(h.now()).nextBytes(data);
    String dir = GuestFiles.downloadDir(), got = null;
    long t = h.now(), sent, back;
    try {
      try (GuestShell.Task k = h.guest().open()) {
        try (FileOutputStream o = new FileOutputStream(k.file("f0"))) {
          o.write(data);
        }
        GuestShell.Res r = k.exec(oldFiles(dir) + GuestFiles.sendScript(NAME, data.length), 60_000, tick);
        if (r.rc != 0) throw new IOException("发过去没成：" + GuestFiles.why(r.rc, r.errText(), true));
        got = new String(r.out, StandardCharsets.UTF_8);
      }
      sent = h.now();
      GuestShell.Res l = guest(GuestFiles.listScript(GuestShell.raw(dir)), 30_000);
      if (l.rc != 0) throw new IOException("列不出虚拟机的 Download（代码 " + l.rc + "）");
      GuestFiles.Entry e = null;
      for (GuestFiles.Entry x : GuestFiles.parse(GuestShell.raw(dir), l.out).items) if (x.name.equals(got)) e = x;
      if (e == null) throw new IOException("发过去了，但目录里没列出来");
      if (e.size != data.length) throw new IOException("虚拟机里的大小不对：" + e.size);
      try (GuestShell.Task k = h.guest().open()) {
        GuestShell.Res r = k.exec(GuestFiles.fetchScript(e, 1L << 30), 60_000, tick);
        if (r.rc != 0) throw new IOException("取回来没成：" + GuestFiles.why(r.rc, r.errText(), false));
        if (!Arrays.equals(data, Files.readAllBytes(k.file("f0").toPath()))) throw new IOException("取回来的内容和发过去的不一样");
      }
      back = h.now();
    } finally {
      quiet(got != null ? "rm -f " + GuestShell.sq(GuestShell.raw(dir + "/" + got)) : oldFiles(dir) + GuestFiles.cleanSendScript());
    }
    return item(OK, String.format(Locale.ROOT, "%.1f MB 来回一致，发 %.1f 秒，列目录加取回 %.1f 秒", data.length / 1048576.0, (sent - t) / 1000.0, (back - sent) / 1000.0));
  }

  private void quiet(String script) {
    try {
      h.guest().run(script, 20_000);
    } catch (IOException ignored) {
    }
  }

  private Item install() throws IOException {
    String o;
    try (GuestShell.Task t = h.guest().open()) {
      File sid = t.file("sid");
      boolean clean = false;
      try {
        GuestShell.Res r = t.exec("o=$(pm install-create -S 1 2>&1)\necho \"o=$o\" | head -n 1\ni=${o##*\\[}; i=${i%%\\]*}\n"
            + "case $i in ''|*[!0-9]*) exit 1;; esac\necho $i >sid\npm install-abandon $i >/dev/null 2>&1 || exit 2\nrm -f sid\necho n=$(pm list packages 2>/dev/null | wc -l)", 60_000, tick);
        if (r.rc != 0) throw new IOException("装应用的服务没答应（代码 " + r.rc + "）" + tail(r));
        o = r.outText();
        clean = true;
      } finally {
        if (!clean && sid.isFile()) {  // 取消、超时：开始了还没撤销的那次安装补着撤掉
          String i = new String(Files.readAllBytes(sid.toPath()), StandardCharsets.UTF_8).trim();
          if (i.matches("[0-9]{1,12}")) quiet("pm install-abandon " + i);
        }
      }
    }
    return item(OK, "能开始安装也能撤销，现在有 " + val(o, "n") + " 个应用");
  }

  /** vmclip 的 Tone 放多长（微秒） */
  private static final long TONE_US = 600_000;

  /** 在虚拟机里放一声「滴」，看手机这边收到没有 */
  private Item sound() throws IOException {
    VmSound.Stats s = h.sound();
    if (s == null) return item(SKIP, "这次开机没有声卡（设置里关了声音，或者附加参数里去掉了）");
    int opens = s.opens, under = s.underruns;
    long played = s.played, heard = s.heard, lost = s.lost;
    boolean clean = false;
    try (GuestShell.Task t = h.guest().open()) {
      h.helper(t.file("j.jar"));
      GuestShell.Res r = t.exec(toneScript(), 60_000, tick);
      clean = true;  // 脚本自己删掉了
      if (r.rc != 0) {
        String dev = guest("ls /dev/snd 2>/dev/null | tr '\\n' ' '", 20_000).outText();
        return item(FAIL, "虚拟机里放不出声音" + tail(r) + (dev.contains("pcm") ? "" : "；内核里没有声卡设备"));
      }
    } finally {
      if (!clean) quiet("rm -f " + tmp + "/vmcheck.jar");
    }
    long end = h.now() + toneWaitMs;
    while (s.played - played < TONE_US * 3 / 4 && h.now() < end) nap(100);
    if (s.opens == opens && s.played == played) {
      return item(FAIL, "虚拟机里放了，手机这边没收到（虚拟机的声音服务没用上这张声卡？）");
    }
    String d = String.format(Locale.ROOT, "放了一声「滴」，手机收到 %.1f 秒，断流 %d 次，路上丢 %d 包", (s.played - played) / 1e6, s.underruns - under, s.lost - lost);
    if (h.soundError() != null) return item(FAIL, "虚拟机的声音送到了，但" + h.soundError());
    if (h.soundMuted()) return item(WARN, d + "；但手机这边点了静音，你听不到");
    if (h.phoneVolumeZero()) return item(WARN, d + "；但" + VmSound.PHONE_ZERO);
    if (s.heard == heard) return item(WARN, d + "；但全是静音，虚拟机的媒体音量是 0？");
    return item(s.played - played < TONE_US / 2 ? WARN : OK, d + "。没听到的话看看手机的媒体音量");
  }

  private String toneScript() {
    return GuestShell.raw("J=" + tmp + "/vmcheck.jar\ntrap 'rm -f $J' EXIT\n" + bootcp
        + "cat j.jar >$J && chmod 444 $J || exit 1\ncd /\nCLASSPATH=$J timeout 30 app_process /system/bin --nice-name=vmtone com.xycs.vmclip.Tone\nexit $?");
  }

  /**
   * 先连安卓自己的联网检测用的那个地址；连不上再换别的：有的网络就是解析不了某一个，不能算虚拟机没网。
   * 安卓自己已经确认能上网（VALIDATED）的，就以它为准。
   * toybox 的 nc 一读完标准输入就关掉发送方向，有的服务器见了直接断开、不答；所以发完请求让标准输入多开 3 秒。
   */
  private Item net() throws IOException {
    if (!h.net()) return item(SKIP, "这台没开网络");
    List<String> hosts = h.netHosts();
    String o = sh("ip= http= bad= r= err= tls= up=\nfor H in " + String.join(" ", hosts) + "; do\n"
        + "p=$(timeout 6 sh -c \"exec ping -c 1 -W 3 $H\" 2>&1 | head -n 1)\ni=$(echo \"$p\" | sed -n 's/^PING [^(]*(\\([^)]*\\)).*/\\1/p')\n"
        + "r=$({ printf 'GET /generate_204 HTTP/1.1\\r\\nHost: %s\\r\\nConnection: close\\r\\n\\r\\n' $H; sleep 3; } | timeout 10 sh -c \"exec nc -w 8 $H 80\" 2>&1 | head -n 1)\n"
        // ping 说不出地址不等于解析不了（v167 在安卓 17 上：安卓确认能上网，ping 却一个都说不出）：连得上，或者 nc 的错误不是「没有这个名字」，就算解析到了
        + "case $r in HTTP/*) [ -n \"$i\" ] || i=$H;; '') ;; *[Nn]o\\ address*|*[Uu]nknown\\ host*|*bad\\ address*|*[Nn]ame\\ or\\ service*|*[Tt]emporary\\ failure*|*not\\ known*) i=;; *) [ -n \"$i\" ] || i=$H;; esac\n"
        + "[ -n \"$i\" ] || { bad=$bad,$H; [ -n \"$err\" ] || err=\"$H ${r:-没有答复}；ping：${p:-没有输出}\"; continue; }\nip=$i up=$H\n"
        + "case $r in HTTP/*) http=$r;; '') err=\"$H 没有答复\";; *) err=\"$H $r\";; esac\ncase $r in HTTP/1.?\" 204\"*) break;; esac\ndone\n"
        + "[ -z \"$http\" ] && [ -n \"$up\" ] && timeout 8 sh -c \"exec nc -w 6 -q 1 $up 443\" </dev/null >/dev/null 2>&1 && tls=1\n"
        + "echo tls=$tls\necho ip=$ip\necho \"http=$http\"\necho \"err=$err\"\necho bad=${bad#,}\n"
        + "echo url=$(settings get global captive_portal_https_url 2>/dev/null)\n"
        + "echo \"probe=$(logcat -d -s NetworkMonitor 2>/dev/null | grep PROBE_HTTPS | tail -n 1 | sed 's/.*PROBE_HTTPS //' | cut -c1-160)\"\n"
        + "echo ok=$(dumpsys connectivity 2>/dev/null | grep 'NetworkAgentInfo{' | grep -cE '(IS_|[&: ])VALIDATED')\nexit 0", 90_000, "查不了网络");
    String http = val(o, "http"), bad = val(o, "bad"), err = val(o, "err"), probe = val(o, "probe");
    boolean valid = num(val(o, "ok"), 0) > 0;
    String more = bad.isEmpty() ? "" : "；这几个域名解析不了：" + bad.replace(",", "、");
    if (valid) return item(OK, "安卓确认能上网" + (http.isEmpty() ? "；不过自检自己没连上（" + err + "）" : "，自检也连得上外网") + more);
    String android = "安卓还没确认能上网（检测地址 " + val(o, "url") + (probe.isEmpty() ? "" : "，最近一次：" + probe) + "）";
    if (!http.isEmpty()) {
      return item(WARN, "连得上外网，但" + android + "：刚开机的话等一分钟再测；还这样就重启虚拟机，会换一个检测地址"
          + (http.matches("HTTP/1\\.\\d 204.*") ? "" : "；检测地址答的不是 204（" + http + "），这个网络可能要先登录") + more);
    }
    if (!val(o, "tls").isEmpty()) return item(WARN, "网页用的 443 端口连得上，检测用的 80 端口不行（" + err + "）；" + android + more);
    Object[] off = h.noNet();  // 你自己关的 Wi-Fi 不是故障，也别叫人去查手机的网络
    if (off != null) return item((Integer) off[0], "现在没有网：" + off[1]);
    return item(FAIL, (val(o, "ip").isEmpty() ? "域名解析不了；" + h.netDetail(hosts) : "域名能解析，但连不上外网（" + err + "）") + "；" + android + more);
  }

  private Item rotate() throws IOException {
    String no = h.cannotRotate();
    if (no != null) return item(SKIP, no);
    // 前台的应用自己要横屏时，「转回」只是把方向还给它，还是横的：不是转屏坏了
    String was = rotation(0);
    if (!was.isEmpty() && !was.equals("0")) return item(SKIP, "虚拟机里现在就是横的（前台的应用要横屏？）：回到桌面再测");
    String why, back, at = "";
    boolean other = false;
    try {
      why = h.rotate(true);
      if (why == null) at = rotation(1);
      other = h.turnedBack();
    } finally {
      back = h.rotate(false);  // 不管上面怎么出来的（取消、超时）都要转回来
    }
    if (back != null) return item(FAIL, "转不回竖屏：" + back);
    if (why != null) return item(FAIL, "转不成横屏：" + why);
    if (other && at.equals("0")) return item(WARN, "转过去以后又被转回来了（测的时候离开了画面页？）：别碰再测一次");
    String now = rotation(1);
    if (at.isEmpty() || now.isEmpty()) return item(WARN, "转屏命令都成功了，但查不到虚拟机现在的方向");
    if (at.equals("0") || !now.equals("0")) return item(FAIL, "命令成功了，方向却不对（横屏时是 " + at + "°，转回后是 " + now + "°）");
    return item(OK, "转成横屏（" + at + "°）又转回来了");
  }

  private Item refresh() throws IOException {
    Object[] r = h.refresh();
    return item((Integer) r[0], (String) r[1]);
  }

  private Item ident() throws IOException {
    Object[] r = h.identity(tick);
    return item((Integer) r[0], (String) r[1]);
  }

  /** 密钥服务、门卫、钥匙串都在跑；这台用的是不是自己的密钥（TeeKeys），安全级别照实说 */
  private Item tee() throws IOException {
    String o = sh("s() { getprop init.svc.$1; }\necho ks=$(s keystore2)$(s keystore)\necho km=$(s vendor.keymint-default)\necho gk=$(s vendor.gatekeeper-1-0)\n"
        + "echo own=$([ -e /dev/vmkeys/km ] && echo 1)\nexit 0", 30_000, "查不了安全密钥");
    List<String> bad = new ArrayList<>();
    if (!"running".equals(val(o, "ks"))) bad.add("钥匙串");
    if (!val(o, "km").isEmpty() && !"running".equals(val(o, "km"))) bad.add("密钥服务");
    if (!val(o, "gk").isEmpty() && !"running".equals(val(o, "gk"))) bad.add("锁屏密码的核对");
    if (!bad.isEmpty()) return item(FAIL, "没在跑：" + String.join("、", bad));
    return item(OK, val(o, "own").equals("1") ? "在跑，用这台自己的密钥，软件实现" : "在跑，用底座的密钥，软件实现");
  }

  private Item wifi() throws IOException {
    Object[] r = h.wifi();
    return item((Integer) r[0], (String) r[1]);
  }

  private String rotation(int wait) throws IOException {
    return guest("sleep " + wait + "; r=$(dumpsys window displays | grep -m1 -o 'mDisplayRotation=ROTATION_[0-9]*' | head -n 1 | sed 's/.*_//')\n"
        // 老版本里没有上面那个，屏幕信息里写的是转了几个 90 度
        + "[ -n \"$r\" ] || { r=$(dumpsys display | sed -n 's/.*mOverrideDisplayInfo=.*, rotation \\([0-3]\\).*/\\1/p' | head -n 1); [ -n \"$r\" ] && r=$((r * 90)); }\necho $r", 30_000).outText();
  }

  /** 安卓看到的电量和手机的对一下。手机变了以后最多一分钟才送过去，所以差一点不算；电量到不了 0 也不算 */
  private Item battery() throws IOException {
    GuestDefaults.Battery p = h.battery();
    if (p == null) return item(SKIP, "没有跟着手机：设置里的「电量跟随手机」关着，附加内核参数里写了 vmbatt=，或者手机没有报电量");
    String o = sh("dumpsys battery | sed -n 's/^ *\\([A-Za-z ]*[a-z]\\): */\\1=/p'\n[ -e " + battery + " ] && echo vmbatt=$(cat " + battery + ")\nexit 0", 30_000, "查不了电量");
    String how = val(o, "vmbatt").isEmpty() ? "用命令告诉安卓的" : "虚拟电池给的";
    long level = num(val(o, "level"), -1);
    if (level < 0) return item(FAIL, "安卓没有报电量");
    if (!val(o, "present").equals("true")) return item(WARN, "安卓当作没有电池（" + how + "）。刚开机的话等一分钟再测");
    boolean plug = false;
    for (String k : new String[] {"AC", "USB", "Wireless", "Dock"}) plug |= val(o, k + " powered").equals("true");
    String t = "虚拟机 " + level + "%、" + plug(plug) + "，手机 " + p.level + "%、" + plug(p.plugged != 0) + "，" + how;
    return Math.abs(level - p.level) > 2 || plug != (p.plugged != 0) ? item(WARN, t + "。刚变过的话等一分钟再测") : item(OK, t);
  }

  private static String plug(boolean on) {
    return on ? "插着电" : "没插电";
  }

  /** 快照和备份靠它省空间：建一个中间空着的小文件，拷一份，看内容一样、空的地方没占空间 */
  private Item sparse() throws IOException {
    File a = new File(h.disk(), ".vmcheck.a"), b = new File(h.disk(), ".vmcheck.b");
    try {
      byte[] x = new byte[1 << 16];
      new Random(7).nextBytes(x);
      try (RandomAccessFile f = new RandomAccessFile(a, "rw")) {
        f.setLength(64L << 20);
        f.write(x);
        f.seek(48L << 20);
        f.write(x);
        f.getFD().sync();
      }
      SparseFiles.Progress none = (d, t) -> {};
      long crc = SparseFiles.copy(a, b, none);
      if (b.length() != a.length() || SparseFiles.crc(b, none) != crc) return item(FAIL, "拷出来的内容不一样");
      // 查不出来时拷贝会从头读到尾（全零的块照样不写），不占更多空间，只是慢
      if (SparseFiles.dataBytes(b) > 32L << 20) return item(WARN, "内容一致，但查不出文件里哪些地方是空的：拍快照会慢很多");
      return item(OK, "内容一致，空的地方不占空间（真拍快照要关机后试）");
    } finally {
      a.delete();
      b.delete();
    }
  }
}
