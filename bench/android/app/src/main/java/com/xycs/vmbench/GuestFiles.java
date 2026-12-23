package com.xycs.vmbench;

import static com.xycs.vmbench.GuestShell.raw;
import static com.xycs.vmbench.GuestShell.show;
import static com.xycs.vmbench.GuestShell.sq;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * 手机和虚拟机之间拷文件用的脚本，和它们输出的解析。只拼文字、解析字节，不碰界面和引擎，单测里直接拿本机的 sh 跑。
 *
 * <p>脚本给 {@link GuestShell} 跑：当前目录是这次的共享目录，f0 是要拷的内容，f0 不经过控制台。
 * 只用 mksh + toybox（A14 里是 0.8.9）都认的写法：mksh 的整数是 32 位，超过 2 GB 的字节数不能拿来算术，
 * 所以大小要么在 App 里算好、要么按「砍掉后三位」当千字节比。
 */
public final class GuestFiles {
  /** 虚拟机的内部存储。测试里换成临时目录 */
  static String root = "/sdcard";
  /** 列目录最多读这么多字节（约一万个文件）：再多手机上也翻不动 */
  static final int LIST_MAX = 1_000_000;
  /** 发文件时先写成这种名字，写完再改名：中途断了不会留下一个看着正常、其实是半截的文件 */
  private static final String PART = ".vmsend-";
  /** 虚拟机和手机各留这么多空间不用（写满了 /data，安卓会不停报错） */
  public static final long SPARE = 64L << 20;

  private GuestFiles() {}

  public static String downloadDir() {
    return root + "/Download";
  }

  /** {名字, 目录}：取文件页的快捷入口 */
  public static String[][] shortcuts() {
    return new String[][] {
      {"下载", root + "/Download"}, {"内部存储", root}, {"相册", root + "/DCIM"}, {"图片", root + "/Pictures"},
      {"视频", root + "/Movies"}, {"音乐", root + "/Music"}, {"文档", root + "/Documents"},
    };
  }

  // ---- 列目录 ----

  public static final class Entry {
    /** 完整路径，原始字节（见 {@link GuestShell#raw}）：文件名不一定是合法的 UTF-8，原样送回去才找得到 */
    public final String path;
    /** 给人看的名字 */
    public final String name;
    /** d 目录，- 文件，其余（链接、管道……）取不了 */
    public final char type;
    public final long size;
    /** 毫秒 */
    public final long time;

    Entry(String path, String name, char type, long size, long time) {
      this.path = path;
      this.name = name;
      this.type = type;
      this.size = size;
      this.time = time;
    }

    public boolean dir() {
      return type == 'd';
    }

    public boolean file() {
      return type == '-';
    }
  }

  public static final class Listing {
    /** 目录在前（按名字），文件在后（新的在前） */
    public final List<Entry> items = new ArrayList<>();
    /** 东西太多，只列出了一部分 */
    public boolean truncated;
  }

  /** 列一个目录（dir 是原始字节）。每条「权限 大小 时间 路径\0」：文件名里不可能有 \0，换行、空格都不会解析错 */
  public static String listScript(String dir) {
    // 类型看 %M 的第一个字母：toybox 0.8.9 的 -printf 不认 %y
    return "D=" + sq(dir) + "\n[ -d \"$D/\" ] || exit 3\n"
        + "find \"$D/\" -mindepth 1 -maxdepth 1 -printf '%M %s %T@ ' -print0 | head -c " + LIST_MAX;
  }

  /** 解析 {@link #listScript} 的输出。dir = 列的那个目录（原始字节） */
  public static Listing parse(String dir, byte[] out) {
    Listing l = new Listing();
    l.truncated = out.length >= LIST_MAX;
    String s = new String(out, StandardCharsets.ISO_8859_1);
    int at = 0;
    for (int end; (end = s.indexOf('\0', at)) >= 0; at = end + 1) {  // 最后没有 \0 的半条不要
      String[] f = s.substring(at, end).split(" ", 4);
      if (f.length < 4 || f[0].isEmpty()) continue;
      String name = f[3].substring(f[3].lastIndexOf('/') + 1);
      if (name.isEmpty() || name.startsWith(PART)) continue;
      long size, time;
      try {
        size = Long.parseLong(f[1]);
        int dot = f[2].indexOf('.');
        time = Long.parseLong(dot < 0 ? f[2] : f[2].substring(0, dot)) * 1000;
      } catch (NumberFormatException e) {
        continue;
      }
      l.items.add(new Entry((dir.equals("/") ? "" : dir) + "/" + name, show(name), f[0].charAt(0), size, time));
    }
    Collections.sort(l.items, (a, b) -> {
      if (a.dir() != b.dir()) return a.dir() ? -1 : 1;
      if (!a.dir() && a.time != b.time) return a.time > b.time ? -1 : 1;
      return a.name.compareToIgnoreCase(b.name);
    });
    return l;
  }

  // ---- 取回 ----

  /**
   * 取一个文件或文件夹（打成 tar）到 f0。先把大小（字节，文件夹是估计的）写进 size，App 据此显示进度；
   * freeBytes = 手机这边最多能放多少。
   */
  public static String fetchScript(Entry e, long freeBytes) {
    String free = Long.toString(Math.max(0, freeBytes / 1000));
    String room = "k=${s%???}\n[ \"${k:-0}\" -le " + free + " ] || exit 4\n";
    if (!e.dir()) {
      return "p=" + sq(e.path) + "\n[ -f \"$p\" ] || exit 3\ns=$(stat -L -c %s \"$p\") || exit 3\n"
          + "echo \"$s\" >size.tmp && mv size.tmp size\n" + room + "cat \"$p\" >f0 || exit 5";
    }
    int i = e.path.lastIndexOf('/');
    // 名字前面加 ./：以 - 开头的文件夹不会被当成选项。du 按块算，比实际内容略大，正好当上限用
    return "p=" + sq(e.path) + "\n[ -d \"$p\" ] || exit 3\ns=$(du -sk \"$p\") || exit 5\ns=${s%%[!0-9]*}000\n"
        + "echo \"$s\" >size.tmp && mv size.tmp size\n" + room
        + "tar -cf f0 -C " + sq(i == 0 ? "/" : e.path.substring(0, i)) + " ./" + sq(e.path.substring(i + 1)) + " || exit 5";
  }

  /** 取回来在手机上叫什么 */
  public static String phoneName(Entry e) {
    return e.dir() ? safeName(e.name + ".tar") : safeName(e.name);
  }

  // ---- 发过去 ----

  /**
   * 把 f0（size 字节）放进 Download：同名的不覆盖，加 (1)。成功时标准输出是最后用的名字。
   * 边拷边把已经写了多少记进 n（App 据此显示进度）。
   */
  public static String sendScript(String name, long size) {
    String safe = safeName(name);
    int dot = safe.lastIndexOf('.');
    String stem = dot > 0 ? safe.substring(0, dot) : safe, ext = dot > 0 ? safe.substring(dot) : "";
    String copy = "cat f0 >\"$p\" || { rm -f \"$p\"; exit 5; }\n";
    if (size > (16 << 20)) {
      copy = "{ cat f0 >\"$p\"; echo $? >c.tmp; mv c.tmp c; } &\n"
          + "while [ ! -e c ]; do stat -c %s \"$p\" >n.tmp 2>/dev/null && mv n.tmp n; sleep 0.5; done\n"
          + "[ \"$(cat c)\" = 0 ] || { rm -f \"$p\"; exit 5; }\n";
    }
    return "d=" + sq(raw(downloadDir())) + "\nmkdir -p \"$d\" || exit 3\n" + CLEAN_SEND
        + room("$d", size)
        + "p=\"$d/" + PART + "$$\"\n" + copy
        + "[ \"$(stat -c %s \"$p\")\" = " + size + " ] || { rm -f \"$p\"; exit 6; }\n"
        + "a=" + sq(raw(stem)) + "; b=" + sq(raw(ext)) + "; t=\"$a$b\"; u=" + sq(percent(safe)) + "; i=1\n"
        + "while [ -e \"$d/$t\" ]; do t=\"$a ($i)$b\"; u=" + sq(percent(stem)) + "%20\\($i\\)" + sq(percent(ext)) + "; i=$((i+1)); done\n"
        + "mv \"$p\" \"$d/$t\" || { rm -f \"$p\"; exit 5; }\n"
        + "printf %s \"$t\"\n"
        // 让相册、文件管理器早点看到它；发不出去、没人理都不算错，也不等它
        + "am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d \"file:///storage/emulated/0/Download/$u\" >/dev/null 2>&1 &\n"
        + "exit 0";
  }

  /** 清掉发到一半留下的（取消、断了） */
  static final String CLEAN_SEND = "rm -f \"$d\"/" + PART + "*\n";

  public static String cleanSendScript() {
    return "d=" + sq(raw(downloadDir())) + "\n" + CLEAN_SEND;
  }

  /** 虚拟机里 dir（shell 里的写法）那个分区放不下 size 字节就 exit 4；查不出来就不拦 */
  static String room(String dir, long size) {
    long kb = (size + SPARE) / 1024 + 1;
    return "set -- $(stat -f -c '%a %S' \"" + dir + "\" 2>/dev/null)\n"
        + "if [ \"${2:-0}\" -ge 1024 ] && [ $(($1 * ($2 / 1024))) -lt " + kb + " ]; then exit 4; fi\n";
  }

  /** 把 obb/&lt;包名&gt;/&lt;名字&gt; 放好：f 是当前目录里的文件。包名和名字已经查过只有安全字符 */
  static String obbScript(String pkg, String f, String name, long size) {
    return "d=" + sq(root + "/Android/obb/" + pkg) + "\nmkdir -p \"$d\" || exit 3\n" + room("$d", size)
        + "cat " + f + " >\"$d/" + name + "\" && [ \"$(stat -c %s \"$d/" + name + "\")\" = " + size + " ] || { rm -f \"$d/" + name + "\"; exit 5; }";
  }

  // ---- 失败原因 ----

  /** 退出码 → 给人看的原因。send = 往虚拟机里放 */
  public static String why(int rc, String err, boolean send) {
    if (rc == 3) return send ? "打不开虚拟机的 Download" : "虚拟机里已经没有它了";
    if (rc == 4) return send ? "虚拟机空间不够" : "手机空间不够（取回要先中转一份，得有两倍大小的空闲）";
    if (rc == 6) return "写进虚拟机的大小对不上";
    String e = err.toLowerCase(Locale.ROOT);
    if (e.contains("no space left")) return send ? "虚拟机空间不够" : "手机空间不够";
    if (e.contains("permission denied")) return "虚拟机里没有权限";
    if (e.contains("input/output error") || e.contains("i/o error")) return "虚拟机读写出错（手机空间满了也会这样）";
    return (send ? "虚拟机里没写成" : "虚拟机里没读成") + "（代码 " + rc + "）";
  }

  // ---- 文件名 ----

  /**
   * 两边都能用的文件名：去掉路径分隔、控制字符和存储卡不许用的符号，太长就截短（留着扩展名）。
   * 上限 230 字节：文件系统是 255，要给「 (12)」留地方。
   */
  public static String safeName(String s) {
    StringBuilder b = new StringBuilder();
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      boolean lone = Character.isHighSurrogate(c) ? i + 1 >= s.length() || !Character.isLowSurrogate(s.charAt(i + 1))
          : Character.isLowSurrogate(c) && (i == 0 || !Character.isHighSurrogate(s.charAt(i - 1)));
      b.append(lone || c < 0x20 || c == 0x7f || "/\\:*?\"<>|".indexOf(c) >= 0 ? '_' : c);
    }
    String n = b.toString().trim();
    if (n.isEmpty() || n.equals(".") || n.equals("..")) return "文件";
    int dot = n.lastIndexOf('.');
    String ext = dot > 0 && bytes(n.substring(dot)) <= 24 ? n.substring(dot) : "";
    String stem = n.substring(0, n.length() - ext.length());
    while (bytes(stem) + bytes(ext) > 230) {
      int end = stem.length() - 1;
      if (end > 0 && Character.isLowSurrogate(stem.charAt(end))) end--;
      stem = stem.substring(0, end);
    }
    return stem + ext;
  }

  private static int bytes(String s) {
    return s.getBytes(StandardCharsets.UTF_8).length;
  }

  /** file:// 地址里的百分号编码（只留最保险的字符） */
  static String percent(String s) {
    StringBuilder b = new StringBuilder();
    for (byte x : s.getBytes(StandardCharsets.UTF_8)) {
      int c = x & 0xff;
      if (c >= '0' && c <= '9' || c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c == '.' || c == '-' || c == '_') b.append((char) c);
      else b.append(String.format(Locale.ROOT, "%%%02X", c));
    }
    return b.toString();
  }
}
