package com.xycs.vmbench.rom;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 厂商自己读波形文件的触感：系统打开自己目录里叫某个名字的文件，再交给自己的驱动，不走安卓的振动接口。虚拟机里两样都没有，所以不振。
 * vinit 替它放一个这样的目录（android/vinit/hapfile.h），要先知道会打开哪些名字：没放的名字一打开就失败，内核不会告诉任何人。
 *
 * <p>v174 在魅族 22 的 Flyme 上会振：真机日志里系统打开了 23 次，22 次转给了手机的马达。别的机型没有试过。
 *
 * <p>名字从三处来：真机日志里见过的（{@link Kind#seen}）；用户自己导入的系统里，框架的 dex 里写着的字符串；开着机时系统抱怨没有的
 * （{@link #script}），下次开机就有。找到的记在导入目录的 {@link #FILE} 里，跟着那套系统走。只记名字，波形文件本身没有、也不需要。
 */
public final class HapFiles {
  public static final String FILE = "HAPFILES";
  /** 改了找法就加一，旧的作废重找 */
  private static final String HEAD = "vmhap 1 ";
  /** 一条清单最多这么多名字：每个是内存盘上的一个空目录 */
  static final int MAX = 400;
  private static final int NAME_MAX = 60, FILE_MAX = 64 << 10;

  /** 「试震动」打开的名字：vinit（hapfile.h）总会放上，振动服务（vmvib-hapfile.h）、VibHub 都认得，不和系统自己打开的混在一起 */
  public static final String TRY = "vm_try";

  /** 一家厂商的一套。要加别家就在 {@link #KINDS} 里加一行，vinit 和 vmvib 不用改 */
  static final class Kind {
    final String dir, ext, tag;
    /** 框架里只写着名字、后缀另外拼上去的，长什么样 */
    final Pattern bare;
    final List<String> seen;

    Kind(String dir, String ext, String tag, String bare, String... seen) {
      this.dir = dir;
      this.ext = ext;
      this.tag = tag;
      this.bare = Pattern.compile(bare);
      this.seen = Arrays.asList(seen);
    }
  }

  /** 魅族 Flyme：RealityTapManager 打开 /vendor/etc/awa/名字.he。三个名字是 v171、v173 真机日志里的 */
  static final List<Kind> KINDS = Collections.singletonList(
      new Kind("/vendor/etc/awa", ".he", "RealityTapManager", "(?:[0-9]{1,2}|[A-Z])_[a-z][A-Za-z0-9_]{1,42}", "10_back", "A_simple_password", "D_click"));

  private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_-][A-Za-z0-9_.-]{0," + (NAME_MAX - 1) + "}");

  /** null = 这套系统里没有这种东西 */
  final Kind kind;
  /** 从头找到尾了；false = 没找完，或者只是从日志里认出来的 */
  public final boolean whole;
  private final TreeSet<String> names = new TreeSet<>();

  private HapFiles(Kind kind, boolean whole, Collection<String> l) {
    this.kind = kind;
    this.whole = whole;
    if (kind == null) return;
    names.addAll(kind.seen);
    add(l);
  }

  public boolean any() {
    return kind != null;
  }

  public int size() {
    return names.size();
  }

  /** 合进来几个新的 */
  private int add(Collection<String> l) {
    int n = names.size();
    for (String s : l) if (names.size() < MAX && NAME.matcher(s).matches()) names.add(s);
    return names.size() - n;
  }

  /** 清单（rom.h）里的一行；没有这种东西是 null */
  public String line() {
    return kind == null ? null : "hapfiles " + kind.dir + " " + kind.ext + " " + String.join(",", names);
  }

  /** 接在清单最后，end 前面。放不下（rom.h 的 ROM_LINES、ROM_BYTES）就不放：清单超了整台都开不了 */
  public static String into(String plan, String line) {
    if (line == null || !plan.endsWith("\nend\n") || !plan.startsWith("vmrom 1\nlayout standard\n")) return plan;
    String s = plan.substring(0, plan.length() - 4) + line + "\nend\n";
    int lines = 0;
    for (int i = 0; i < s.length(); i++) if (s.charAt(i) == '\n') lines++;
    return lines > 256 || s.length() > 64 << 10 ? plan : s;
  }

  // ---- 记在哪 ----

  /** 没找过、读不懂是 null */
  public static HapFiles read(File dir) {
    File f = new File(dir, FILE);
    try {
      if (f.length() == 0 || f.length() > FILE_MAX) return null;
      String[] l = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).split("\n");
      if (l.length < 2 || !l[0].startsWith(HEAD)) return null;
      boolean whole = l[0].substring(HEAD.length()).equals("whole");
      if (l[1].equals("-")) return new HapFiles(null, whole, Collections.emptyList());
      for (Kind k : KINDS) if (k.dir.equals(l[1])) return new HapFiles(k, whole, Arrays.asList(l).subList(2, l.length));
    } catch (IOException | RuntimeException ignored) {
    }
    return null;
  }

  private void write(File dir) {
    File to = new File(dir, FILE), tmp = new File(dir, FILE + ".tmp");
    StringBuilder b = new StringBuilder(HEAD).append(whole ? "whole" : "part").append('\n').append(kind == null ? "-" : kind.dir).append('\n');
    for (String s : names) b.append(s).append('\n');
    try {
      if (!dir.isDirectory()) return;  // 这套系统刚被删掉
      try (FileOutputStream o = new FileOutputStream(tmp)) {
        o.write(b.toString().getBytes(StandardCharsets.UTF_8));
      }
      Files.move(tmp.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING);
    } catch (IOException e) {
      tmp.delete();  // 记不下来：下次开机再找
    }
  }

  /**
   * 开着机时 {@link #script} 打出来的：新的记下来，下次开机用。返回新的那几个。以前没看出来是哪一家的，这时也能补上，
   * 但当作没找完：那时系统界面、桌面没有翻，扫到的名字也没留下，下次开机再找一遍
   */
  public static synchronized List<String> learned(File dir, String text) {
    List<String> news = new ArrayList<>();
    HapFiles h = read(dir);
    for (Kind k : KINDS) {
      LinkedHashSet<String> l = in(k, text);
      if (l.isEmpty() || h != null && h.kind != null && h.kind != k) continue;
      if (h == null || h.kind == null) h = new HapFiles(k, false, Collections.emptyList());
      for (String s : l) if (h.add(Collections.singletonList(s)) > 0) news.add(s);
      if (!news.isEmpty() || read(dir) == null || read(dir).kind == null) h.write(dir);
    }
    return news;
  }

  // ---- 从日志里学 ----

  /** 虚拟机里跑的：系统说没有的那几个，当场补上，再打出来，补上马上就管用。SELinux 严格时照规则也补得上（控制台那个域是宽容的），没在手机上看过 */
  public static String script() {
    StringBuilder b = new StringBuilder();
    for (Kind k : KINDS)
      b.append("for f in $(logcat -d -b system,main -v raw -s ").append(k.tag).append(" 2>/dev/null | grep -oE '").append(k.dir).append("/[A-Za-z0-9_-][A-Za-z0-9_.-]*\\").append(k.ext)
          .append("' | sort -u | head -n ").append(MAX).append("); do\n  [ -e $f ] || mkdir $f 2>/dev/null\n  echo $f\ndone\n");
    return b.toString();
  }

  /** 虚拟机里跑的：像系统那样打开一个，用自己的名字 {@link #TRY}。放的都是空目录，列一下就是打开一次 */
  public static String tryScript() {
    StringBuilder b = new StringBuilder("for f in");
    for (Kind k : KINDS) b.append(' ').append(k.dir).append('/').append(TRY).append(k.ext);
    return b + "; do [ ! -d $f ] || { ls $f; exit; }; done; echo 目录没放上 >&2; exit 3";
  }

  /** 一段文字里的 <目录>/<名字><后缀> */
  private static LinkedHashSet<String> in(Kind k, String text) {
    LinkedHashSet<String> l = new LinkedHashSet<>();
    for (int i = text.indexOf(k.dir); i >= 0; i = text.indexOf(k.dir, i + 1)) {
      Matcher m = Pattern.compile("/([A-Za-z0-9_-][A-Za-z0-9_.-]*?)" + Pattern.quote(k.ext) + "(?![A-Za-z0-9_-])").matcher(text).region(i + k.dir.length(), text.length());
      if (m.lookingAt() && NAME.matcher(m.group(1)).matches()) l.add(m.group(1));
    }
    return l;
  }

  /** 以前开机留下的系统日志。认出来是哪一家就记进 found */
  private static void logs(List<File> logs, Map<Kind, LinkedHashSet<String>> found) {
    for (File f : logs)
      try (BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
        for (String s; (s = r.readLine()) != null;)
          for (Kind k : KINDS) {
            LinkedHashSet<String> l = s.contains(k.dir) ? in(k, s) : null;
            if (l != null && !l.isEmpty()) found.computeIfAbsent(k, x -> new LinkedHashSet<>()).addAll(l);
          }
      } catch (IOException ignored) {
      }
  }

  // ---- 从系统里找 ----

  /**
   * 在导入的系统里找，记下来，返回找到的。parts = 分区名和它的镜像；logs = 以前开机留下的系统日志，先看：里面有的话哪怕没找完也知道是它。
   * 最多用 limitMs。别在界面线程调
   */
  public static HapFiles find(File dir, Map<String, File> parts, List<File> logs, long limitMs) {
    Guard guard = new Guard(limitMs);
    Cache cache = new Cache(16 << 20);
    List<RandomAccessFile> open = new ArrayList<>();
    Map<String, RomFs> fs = new HashMap<>();
    try {
      for (Map.Entry<String, File> e : parts.entrySet()) {
        RandomAccessFile r = new RandomAccessFile(e.getValue(), "r");
        open.add(r);
        RomFs f = RomFs.open(Src.file(r.getChannel(), guard), cache, guard);
        if (f != null) fs.put(e.getKey(), f);
      }
    } catch (IOException | RuntimeException ignored) {  // 打不开的当没有
    }
    try {
      return find(dir, fs, logs, guard);
    } finally {
      for (RandomAccessFile r : open)
        try {
          r.close();
        } catch (IOException ignored) {
        }
    }
  }

  static HapFiles find(File dir, Map<String, RomFs> fs, List<File> logs, Guard guard) {
    Map<Kind, LinkedHashSet<String>> found = new HashMap<>();
    logs(logs, found);
    synchronized (HapFiles.class) {  // 日志里已经有了：先记下，这次开机不等下面慢慢找
      if (read(dir) == null) for (Map.Entry<Kind, LinkedHashSet<String>> e : found.entrySet()) new HapFiles(e.getKey(), false, e.getValue()).write(dir);
    }
    HapFiles before = read(dir);
    Scan s = new Scan(guard, !found.isEmpty() || before != null && before.any());
    boolean whole = true;
    try {
      s.run(fs);
    } catch (RomException e) {
      whole = e.kind != RomException.Kind.TIMEOUT;  // 读不懂的再找一次也一样；时间不够的下次接着
    } catch (IOException | RuntimeException | OutOfMemoryError ignored) {
    }
    synchronized (HapFiles.class) {
      HapFiles old = read(dir), h = new HapFiles(null, whole, Collections.emptyList());
      for (Kind k : KINDS) {
        LinkedHashSet<String> l = found.get(k);
        if (l == null && !s.dirs.contains(k) && (old == null || old.kind != k)) continue;
        h = new HapFiles(k, whole, l == null ? Collections.emptyList() : l);
        if (old != null && old.kind == k) h.add(old.names);
        h.add(s.files.getOrDefault(k, new LinkedHashSet<>()));
        h.add(s.bare.getOrDefault(k, new LinkedHashSet<>()));
        break;
      }
      h.write(dir);
      return h;
    }
  }

  private static final class Scan {
    private final Guard guard;
    final LinkedHashSet<Kind> dirs = new LinkedHashSet<>();
    final Map<Kind, LinkedHashSet<String>> files = new HashMap<>(), bare = new HashMap<>();

    private final boolean known;

    /** known = 从日志里、以前记下的已经知道是哪一家 */
    Scan(Guard guard, boolean known) {
      this.guard = guard;
      this.known = known;
    }

    /** 最可能的两个先看，再是别的框架。哪里都没提到那个目录就不翻应用了：不是这一家的系统只花这一点时间 */
    void run(Map<String, RomFs> fs) throws IOException {
      RomFs sys = fs.get("system"), ext = fs.get("system_ext");
      if (sys == null) return;
      String root = at(sys, "system/framework") >= 0 ? "system/" : "";
      jar(sys, root + "framework/framework.jar");
      jar(sys, root + "framework/services.jar");
      jars(sys, root + "framework");
      jars(ext, "framework");
      if (dirs.isEmpty() && !known) return;
      for (String d : new String[] {"priv-app", "app"}) {
        apks(ext, d);
        apks(sys, root + d);
      }
    }

    /** 没有是 -1。不跟链接 */
    private long at(RomFs f, String path) throws IOException {
      long ino = f.rootIno();
      for (String p : path.split("/")) {
        long next = -1;
        for (RomFs.Ent e : f.list(ino)) if (e.name.equals(p)) next = e.ino;
        if (next < 0) return -1;
        ino = next;
      }
      return ino;
    }

    private void jars(RomFs f, String dir) throws IOException {
      long d = f == null ? -1 : at(f, dir);
      if (d < 0) return;
      for (RomFs.Ent e : f.list(d))
        if (e.name.endsWith(".jar") && !e.name.equals("framework.jar") && !e.name.equals("services.jar")) read(f, e.ino);
    }

    /** 应用太多，只看系统界面、锁屏、桌面：手势、密码、点按多半是它们叫的 */
    private void apks(RomFs f, String dir) throws IOException {
      long d = f == null ? -1 : at(f, dir);
      if (d < 0) return;
      for (RomFs.Ent e : f.list(d)) {
        if (!e.name.matches("(?i).*(systemui|keyguard|launcher).*")) continue;
        for (RomFs.Ent a : f.list(e.ino)) if (a.name.endsWith(".apk")) read(f, a.ino);
      }
    }

    private void jar(RomFs f, String path) throws IOException {
      long i = at(f, path);
      if (i >= 0) read(f, i);
    }

    private void read(RomFs f, long ino) throws IOException {
      RomFs.Node n = f.node(ino);
      if (!n.file()) return;
      // 只到第一个读不懂的地方为止：一个包坏了不耽误别的
      try (ZipInputStream z = new ZipInputStream(f.data(n).stream())) {
        for (ZipEntry e; (e = z.getNextEntry()) != null;) if (e.getName().matches("classes\\d*\\.dex")) dex(z);
      } catch (java.util.zip.ZipException | IllegalArgumentException ignored) {
      }
    }

    /**
     * dex 的字符串表：一个字节的长度（短的都是），内容，再一个 0。不照格式解，就找「前面那个字节正好等于长度、后面是 0」的一段。
     * 长度到 45 以上时那个字节自己也像内容，算进了这一段的头一个字
     */
    private void dex(InputStream in) throws IOException {
      byte[] b = new byte[1 << 16], run = new byte[128];
      int len = 0, before = -1, last = -1;
      for (int n; (n = in.read(b)) > 0;) {
        guard.tick();
        for (int i = 0; i < n; i++) {
          int c = b[i];
          if (c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '-' && c <= '9' || c == '_') {
            if (len == 0) before = last;
            if (len < run.length) run[len] = (byte) c;
            len++;
          } else {
            if (len > 3 && len <= run.length) text(run, len, before, c == 0);
            len = 0;
          }
          last = c;
        }
      }
    }

    private void text(byte[] run, int len, int before, boolean ends) {
      for (Kind k : KINDS) {
        // 一大半是别的东西：先看一眼最后几个字、第二第三个字，再变成字符串
        boolean slash = run[0] == '/' || run[1] == '/', he = ends && k.ext.charAt(k.ext.length() - 1) == run[len - 1] && k.ext.charAt(0) == run[len - k.ext.length()];
        boolean under = ends && len <= 44 && before == len && (run[1] == '_' || run[2] == '_');
        if (!slash && !he && !under) continue;
        String s = new String(run, 0, len, StandardCharsets.US_ASCII);
        if (slash && s.contains(k.dir)) dirs.add(k);
        if (!ends) continue;
        if (before != len) {
          if (s.charAt(0) != len - 1) continue;
          s = s.substring(1);
        }
        if (s.endsWith(k.ext)) {
          String name = s.substring(s.lastIndexOf('/') + 1, s.length() - k.ext.length());
          if (NAME.matcher(name).matches()) files.computeIfAbsent(k, x -> new LinkedHashSet<>()).add(name);
        } else if (k.bare.matcher(s).matches()) bare.computeIfAbsent(k, x -> new LinkedHashSet<>()).add(s);
      }
    }
  }
}
