package com.xycs.vmbench;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

/**
 * 看懂要装的文件：单个 APK、一起选的好几个（可能是同一个 App 的拆分包）、.apks / .xapk / .apkm。
 * 输出「装哪几个 App、每个用哪些文件」。纯 Java。
 *
 * <p>只按内容认，不看扩展名（文件管理器给的名字和类型都靠不住）。包里的路径一概不用：解出来的文件叫
 * {@code x0.apk、x1.apk…}，所以带 ../ 的条目写不到别处去。
 */
public final class ApkBundle {
  /** 边解包边报进度 / 查取消 */
  public interface Step {
    void step(long bytes) throws IOException;
  }

  /** 选的一个文件：已经拷进来的内容 + 原来的名字 */
  static final class Src {
    final File file;
    final String name;

    Src(File file, String name) {
      this.file = file;
      this.name = name;
    }
  }

  /** 二进制 AndroidManifest.xml 里我们要的几项 */
  static final class Manifest {
    String pkg = "";
    /** null = 主 APK（base） */
    String split;
    int versionCode, minSdk;
  }

  private static final class Apk {
    final File file;
    /** 读不出来是 null：交给系统去判断 */
    final Manifest m;
    /** lib/ 下有哪些架构（没有原生库就是空的） */
    final Set<String> libs;
    /** 来自第几个选的文件 */
    final int src;

    Apk(File file, Manifest m, Set<String> libs, int src) {
      this.file = file;
      this.m = m;
      this.libs = libs;
      this.src = src;
    }

    boolean base() {
      return m == null || m.split == null;
    }
  }

  /** 要装的一个 App；problem 不为空就是装不了 */
  static final class Plan {
    /** 给人看的名字 */
    String name;
    String problem;
    final List<File> apks = new ArrayList<>();
    String pkg;
    final List<File> obbs = new ArrayList<>();
    final List<String> obbNames = new ArrayList<>();
    /** 用了选的第几个文件 */
    final Set<Integer> srcs = new LinkedHashSet<>();

    long bytes() {
      long n = 0;
      for (File f : apks) n += f.length();
      return n;
    }
  }

  private static final Pattern PKG = Pattern.compile("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+");
  private static final Pattern OBB = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9._-]*\\.obb");
  /** config.arm64_v8a、split_config.x86_64、base-armeabi_v7a_2 里的架构 */
  private static final Pattern ABI = Pattern.compile("(?:^|[^a-z0-9])(arm64[_-]v8a|armeabi[_-]v7a|armeabi|x86[_-]64|x86|mips64|mips|riscv64)(?:$|[^a-z0-9])");
  static final String NOT_APK = "不是 APK，也不是能认的拆分包（旧版加密的 .apkm 也打不开）";
  static final String BROKEN = "文件坏了，或者没下载完整";

  private ApkBundle() {}

  /**
   * @param dir 解出来的 APK 放哪（宿主这边的共享目录）；拆分包解完就把原文件删掉，省一份空间
   * @param sdk 虚拟机的 API 级别，0 = 不知道（不查）
   * @param abis 虚拟机支持的架构，按优先顺序
   * @param room 解包最多写多少字节
   */
  static List<Plan> plan(List<Src> in, File dir, int sdk, List<String> abis, long room, Step step) throws IOException {
    List<Plan> out = new ArrayList<>();
    // 同一个 App 同一个版本的归一组：拆分包和主 APK 的版本号必须一样，系统才收
    Map<String, List<Apk>> loose = new LinkedHashMap<>();
    int[] seq = {0};
    long[] left = {room};
    for (int i = 0; i < in.size(); i++) {
      Src s = in.get(i);
      Plan p = new Plan();
      p.name = s.name;
      p.srcs.add(i);
      try {
        if (!isZip(s.file)) throw new Bad(NOT_APK);
        boolean single;
        try (ZipFile z = open(s.file)) {
          single = z.getEntry("AndroidManifest.xml") != null;
          if (!single) bundle(z, i, dir, sdk, abis, seq, left, step, p);
        }
        if (single) {
          Apk a = read(s.file, i);
          String key = a.m == null ? "?" + i : a.m.pkg + "/" + a.m.versionCode;
          List<Apk> g = loose.get(key);
          if (g == null) loose.put(key, g = new ArrayList<>());
          g.add(a);
          continue;
        }
        s.file.delete();
      } catch (Bad e) {
        p.problem = e.getMessage();
      }
      out.add(p);
    }
    for (List<Apk> g : loose.values()) {
      List<Apk> bases = new ArrayList<>();
      for (Apk a : g) if (a.base()) bases.add(a);
      if (bases.size() == g.size()) {  // 没有拆分包：各装各的（同一个 App 选了两份也照装，后一份覆盖前一份）
        for (Apk a : g) out.add(group(Collections.singletonList(a), a, in, sdk, abis));
      } else if (bases.size() == 1) {
        out.add(group(g, bases.get(0), in, sdk, abis));
      } else {
        Plan p = new Plan();
        name(p, g, g.get(0), in);
        p.problem = bases.isEmpty() ? "只有拆分包，没有主 APK（base.apk），要一起选上" : "选了 " + bases.size() + " 个同一个 App 的主 APK，不知道拆分包该配哪个";
        out.add(p);
      }
    }
    // 按选的顺序装
    Collections.sort(out, (a, b) -> a.srcs.iterator().next() - b.srcs.iterator().next());
    return out;
  }

  /** 这个文件装不了（消息给人看）。和真正的读写错误分开：读写错误要让整件活停下 */
  private static final class Bad extends IOException {
    Bad(String m) {
      super(m);
    }
  }

  private static void name(Plan p, List<Apk> g, Apk first, List<Src> in) {
    for (Apk a : g) p.srcs.add(a.src);
    p.name = in.get(first.src).name + (g.size() > 1 ? " 等 " + g.size() + " 个文件" : "");
  }

  private static Plan group(List<Apk> g, Apk base, List<Src> in, int sdk, List<String> abis) {
    Plan p = new Plan();
    name(p, g, base, in);
    pick(p, g, base, sdk, abis);
    return p;
  }

  /** 从一组 APK 里挑要装的：同名拆分只留一个，去掉别的架构 */
  private static void pick(Plan p, List<Apk> g, Apk base, int sdk, List<String> abis) {
    p.pkg = base.m != null ? base.m.pkg : null;
    if (base.m != null && sdk > 0 && base.m.minSdk > sdk) {
      p.problem = "这个 App 要更新的安卓（API " + base.m.minSdk + " 以上），虚拟机是 API " + sdk;
      return;
    }
    Set<String> all = new LinkedHashSet<>(), splitAbis = new LinkedHashSet<>();
    for (Apk a : g) {
      all.addAll(a.libs);
      String x = a.base() || a.m == null ? null : abiOf(a.m.split);
      if (x != null) {
        all.add(x);
        splitAbis.add(x);
      }
    }
    String best = null;
    for (String x : abis) if (best == null && all.contains(x)) best = x;
    if (!all.isEmpty() && best == null) {
      p.problem = "这个 App 只有 " + join(all) + " 的版本，虚拟机只能装 " + join(abis);
      return;
    }
    String bestSplit = null;
    for (String x : abis) if (bestSplit == null && splitAbis.contains(x)) bestSplit = x;
    Set<String> seen = new LinkedHashSet<>();
    p.apks.add(base.file);
    for (Apk a : g) {
      if (a == base) continue;
      String split = a.m == null ? null : a.m.split;
      if (split != null) {
        String x = abiOf(split);
        if (x != null && !x.equals(bestSplit)) continue;
        // bundletool 会给不同的安卓版本各出一份（base-xxhdpi、base-xxhdpi_2…），split 名字一样；g 里靠前的是最基本的那份
        if (!seen.add(split)) continue;
      }
      p.apks.add(a.file);
    }
  }

  private static final Pattern VARIANT = Pattern.compile("_(\\d+)\\.apk$");

  /** .apks / .xapk / .apkm：解出里面的 APK 和 OBB，挑好放进 p */
  private static void bundle(ZipFile z, int src, File dir, int sdk, List<String> abis, int[] seq, long[] left, Step step, Plan p) throws IOException {
    List<ZipEntry> apks = new ArrayList<>(), obbs = new ArrayList<>();
    boolean splits = false, aab = false;
    ZipEntry universal = null;
    for (Enumeration<? extends ZipEntry> en = z.entries(); en.hasMoreElements(); ) {
      ZipEntry e = en.nextElement();
      String n = e.getName().toLowerCase(Locale.ROOT);
      if (n.equals("bundleconfig.pb")) aab = true;
      if (e.isDirectory()) continue;
      if (n.endsWith(".apk")) {
        apks.add(e);
        if (n.startsWith("splits/")) splits = true;
        if (leaf(n).equals("universal.apk")) universal = e;
      } else if (n.endsWith(".obb")) obbs.add(e);
    }
    if (apks.isEmpty()) throw new Bad(aab ? "这是开发者用的 .aab，不能直接装；要 .apk 或 .apks" : "这个压缩包里没有 APK");
    // bundletool 的包里三种摆法只用一种：拆分的 > 通用的 > 单独打好的（各架构各一个，挑一个）
    boolean pickOne = false;
    if (splits) {
      keep(apks, "splits/");
    } else if (universal != null) {
      apks = new ArrayList<>(Collections.singletonList(universal));
    } else {
      List<ZipEntry> alone = new ArrayList<>(apks);
      keep(alone, "standalones/");
      if (!alone.isEmpty()) {
        apks = alone;
        pickOne = true;
      }
    }
    // 带 _2、_3 的是给别的安卓版本的变体，排到后面：同名的留最前面那个
    Collections.sort(apks, (a, b) -> variant(a.getName()) - variant(b.getName()));
    // 名字里写明是别的架构、又确实有我们要的架构：不用解出来（大游戏一份就几百 MB）
    String best = null;
    for (String x : abis) for (ZipEntry e : apks) if (best == null && x.equals(abiOf(leaf(e.getName())))) best = x;
    List<Apk> g = new ArrayList<>();
    for (ZipEntry e : apks) {
      String x = abiOf(leaf(e.getName()));
      if (best != null && x != null && !x.equals(best)) continue;
      if (pickOne && best != null && x == null) continue;
      File f = new File(dir, "x" + seq[0]++ + ".apk");
      extract(z, e, f, left, step);
      if (!isZip(f)) throw new Bad(BROKEN);
      g.add(read(f, src));
      if (pickOne && best != null) break;
    }
    Apk base = null, blind = null;
    int blinds = 0;
    for (Apk a : g) {
      if (a.m == null) {
        blind = a;
        blinds++;
      } else if (base == null && a.base()) base = a;
    }
    if (base == null && blinds == 1) base = blind;  // 只有一个读不懂清单的：那就是它（加固过的）
    if (base == null) throw new Bad("这个包里没有主 APK（base.apk）");
    // 几个主 APK：同一个 App 的变体只用最前面的；不同的 App 装在一个包里的不认，免得悄悄只装一个
    List<Apk> same = new ArrayList<>();
    for (Apk a : g) {
      if (a != base && a.m != null && base.m != null && !a.m.pkg.equals(base.m.pkg)) throw new Bad("这个包里不止一个 App，解开以后分别装");
      if (a == base || a.m == null || !a.base()) same.add(a);
    }
    pick(p, same, base, sdk, abis);
    for (Apk a : g) if (p.problem != null || !p.apks.contains(a.file)) a.file.delete();
    if (p.problem != null || obbs.isEmpty()) return;
    if (p.pkg == null || !PKG.matcher(p.pkg).matches()) throw new Bad("读不出包名，数据包（OBB）没法放");
    for (ZipEntry e : obbs) {
      String n = leaf(e.getName());
      if (!OBB.matcher(n).matches()) throw new Bad("数据包（OBB）的名字不对");
      File f = new File(dir, "o" + seq[0]++);
      extract(z, e, f, left, step);
      p.obbs.add(f);
      p.obbNames.add(n);
    }
  }

  private static void keep(List<ZipEntry> l, String prefix) {
    for (int i = l.size() - 1; i >= 0; i--) if (!l.get(i).getName().toLowerCase(Locale.ROOT).startsWith(prefix)) l.remove(i);
  }

  private static int variant(String n) {
    Matcher m = VARIANT.matcher(n);
    return m.find() && m.group(1).length() < 4 ? Integer.parseInt(m.group(1)) : 0;
  }

  private static String leaf(String n) {
    return n.substring(Math.max(n.lastIndexOf('/'), n.lastIndexOf('\\')) + 1);
  }

  /** 名字里写的架构，换成标准写法；没写返回 null */
  static String abiOf(String s) {
    // 下划线也可能是分隔符（split_config.arm64_v8a_2），所以先换成 -，架构自己的下划线在正则里两种都认
    Matcher m = ABI.matcher(s.toLowerCase(Locale.ROOT).replace('_', '-'));
    if (!m.find()) return null;
    String a = m.group(1);
    return a.equals("x86-64") ? "x86_64" : a;
  }

  private static void extract(ZipFile z, ZipEntry e, File f, long[] left, Step step) throws IOException {
    if (e.getSize() > left[0]) throw new IOException("手机空间不够：要先在手机上解开");
    long t = System.nanoTime();
    try (InputStream in = z.getInputStream(e); OutputStream o = new FileOutputStream(f)) {
      if (in == null) throw new Bad(BROKEN);
      byte[] b = new byte[1 << 16];
      while (true) {
        int n;
        try {
          n = in.read(b);
        } catch (IOException x) {  // 解压出错（数据坏了、加密了）；写不进去的不算这个
          throw new Bad(BROKEN);
        }
        if (n <= 0) break;
        if ((left[0] -= n) < 0) throw new IOException("手机空间不够：要先在手机上解开");  // 不信条目自己写的大小
        o.write(b, 0, n);
        if (System.nanoTime() - t > 100_000_000L) {
          t = System.nanoTime();
          step.step(f.length());
        }
      }
    }
    step.step(f.length());
    f.setReadable(true, false);
  }

  static boolean isZip(File f) throws IOException {
    try (InputStream in = new java.io.FileInputStream(f)) {
      return in.read() == 'P' && in.read() == 'K';
    }
  }

  private static ZipFile open(File f) throws IOException {
    try {
      return new ZipFile(f);
    } catch (ZipException | IllegalArgumentException e) {  // 后一个：条目名不是合法的 UTF-8
      throw new Bad(BROKEN);
    }
  }

  private static Apk read(File f, int src) throws IOException {
    Set<String> libs = new LinkedHashSet<>();
    Manifest m = null;
    try (ZipFile z = open(f)) {
      for (Enumeration<? extends ZipEntry> en = z.entries(); en.hasMoreElements(); ) {
        String[] p = en.nextElement().getName().split("/");
        if (p.length == 3 && p[0].equals("lib") && p[2].endsWith(".so")) libs.add(p[1]);
      }
      ZipEntry e = z.getEntry("AndroidManifest.xml");
      if (e != null)
        try (InputStream in = z.getInputStream(e)) {
          m = manifest(all(in, 8 << 20));
        } catch (IOException | RuntimeException ignored) {  // 加固过的清单会故意写歪：读不懂就当不知道
        }
    }
    return new Apk(f, m, libs, src);
  }

  private static byte[] all(InputStream in, int max) throws IOException {
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    byte[] b = new byte[1 << 14];
    for (int n; (n = in.read(b)) > 0; ) {
      o.write(b, 0, n);
      if (o.size() > max) throw new IOException("清单太大");
    }
    return o.toByteArray();
  }

  // ---- 二进制 AndroidManifest.xml ----

  private static final int ATTR_VERSION_CODE = 0x0101021b, ATTR_MIN_SDK = 0x0101020c;

  /** 只读到要的几项为止。格式见 AOSP 的 ResourceTypes.h；读不懂抛异常 */
  static Manifest manifest(byte[] raw) throws IOException {
    ByteBuffer b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
    if (raw.length < 8 || b.getShort(0) != 3) throw new IOException("不是二进制清单");
    Manifest m = new Manifest();
    int[] ids = new int[0];
    int pool = -1;
    for (int at = b.getShort(2) & 0xffff; at + 8 <= raw.length; ) {
      int type = b.getShort(at) & 0xffff, head = b.getShort(at + 2) & 0xffff, size = b.getInt(at + 4);
      if (size < 8 || size > raw.length - at) break;
      if (type == 0x0001 && pool < 0) {
        pool = at;
      } else if (type == 0x0180) {
        ids = new int[(size - head) / 4];
        for (int i = 0; i < ids.length; i++) ids[i] = b.getInt(at + head + i * 4);
      } else if (type == 0x0102) {  // 元素开始：头后面是 ns、name、属性区的偏移 / 每条大小 / 条数
        int ext = at + head;
        String tag = str(b, pool, b.getInt(ext + 4));
        int first = ext + (b.getShort(ext + 8) & 0xffff), each = b.getShort(ext + 10) & 0xffff, n = b.getShort(ext + 12) & 0xffff;
        for (int i = 0; i < n; i++) {
          int a = first + i * each, name = b.getInt(a + 4), rawValue = b.getInt(a + 8);
          int valueType = b.get(a + 15) & 0xff, data = b.getInt(a + 16);
          int id = name >= 0 && name < ids.length ? ids[name] : 0;
          boolean num = valueType >= 0x10 && valueType <= 0x1f;
          if (tag.equals("manifest")) {
            if (id == ATTR_VERSION_CODE && num) m.versionCode = data;
            else if (id == 0) {
              String k = str(b, pool, name);
              if (k.equals("package")) m.pkg = str(b, pool, valueType == 3 ? data : rawValue);
              else if (k.equals("split")) m.split = str(b, pool, valueType == 3 ? data : rawValue);
            }
          } else if (tag.equals("uses-sdk") && id == ATTR_MIN_SDK && num) {
            m.minSdk = data;
          }
        }
        if (tag.equals("application")) break;  // 要的都在它前面
      }
      at += size;
    }
    if (m.pkg.isEmpty()) throw new IOException("清单里没有包名");
    if (m.split != null && m.split.isEmpty()) m.split = null;
    return m;
  }

  /** 字符串池里的第 i 条 */
  private static String str(ByteBuffer b, int pool, int i) throws IOException {
    if (pool < 0 || i < 0 || i >= b.getInt(pool + 8)) return "";
    boolean utf8 = (b.getInt(pool + 16) & 0x100) != 0;
    int p = pool + b.getInt(pool + 20) + b.getInt(pool + (b.getShort(pool + 2) & 0xffff) + i * 4);
    if (utf8) {
      if ((b.get(p) & 0x80) != 0) p++;  // 先是字符数，再是字节数；最高位为 1 就多占一个字节
      p++;
      int n = b.get(p++) & 0xff;
      if ((n & 0x80) != 0) n = (n & 0x7f) << 8 | b.get(p++) & 0xff;
      if (n > b.limit() - p) throw new IOException("字符串越界");
      return new String(b.array(), p, n, StandardCharsets.UTF_8);
    }
    int n = b.getShort(p) & 0xffff;
    p += 2;
    if ((n & 0x8000) != 0) {
      n = (n & 0x7fff) << 16 | b.getShort(p) & 0xffff;
      p += 2;
    }
    if (n > (b.limit() - p) / 2) throw new IOException("字符串越界");
    return new String(b.array(), p, n * 2, StandardCharsets.UTF_16LE);
  }

  // ---- 安装脚本 ----

  /**
   * 装一个 App：开一个安装会话，把每个 APK 写进去，提交。单个和拆分的都走这一条。
   * guestDir 是这些文件在虚拟机里的目录：pm 自己打开文件，不看脚本的当前目录。
   * 写完第几个记进 n；会话编号记进 sid（中途断了用它收尾）。输出的最后一行是 pm 的结论。
   */
  static String installScript(List<File> apks, String guestDir) {
    long total = 0;
    for (File f : apks) total += f.length();
    StringBuilder b = new StringBuilder("s=\n"
        + "bad() { echo \"$1\"; [ -n \"$s\" ] && pm install-abandon $s >/dev/null 2>&1; exit 1; }\n"
        + "o=$(pm install-create -r -S " + total + " 2>&1) || bad \"$o\"\n"
        + "s=${o##*\\[}; s=${s%%]*}\n"
        + "case \"$s\" in ''|*[!0-9]*) s=; bad \"$o\";; esac\necho $s >sid\n");
    for (int i = 0; i < apks.size(); i++) {
      File f = apks.get(i);
      b.append("o=$(pm install-write -S ").append(f.length()).append(" $s ").append(i).append(".apk ")
          .append(guestDir).append('/').append(f.getName()).append(" 2>&1) || bad \"$o\"\necho ").append(i + 1).append(" >n\n");
    }
    return b + "o=$(pm install-commit $s 2>&1); r=$?\necho \"$o\"\nexit $r";
  }

  /** 装好了返回 null，否则是给人看的原因 */
  static String verdict(int rc, String out) {
    if (rc == 0)
      for (String l : out.split("\n")) if (l.trim().equals("Success")) return null;
    return reason(out);
  }

  private static final Pattern CODE = Pattern.compile("INSTALL_[A-Z_]+");

  /** 失败代码（进日志、进诊断用；不含文件名） */
  static String code(String out) {
    Matcher m = CODE.matcher(out);
    return m.find() ? m.group() : "没有代码";
  }

  private static final String[][] REASONS = {
    {"NO_MATCHING_ABIS", "这个 App 没有虚拟机能用的架构（只能装 64 位 arm 的）"},
    {"UPDATE_INCOMPATIBLE", "虚拟机里已经有签名不一样的同一个 App，先把它卸载再装"},
    {"SHARED_USER_INCOMPATIBLE", "和已经装着的相关 App 签名对不上"},
    {"VERSION_DOWNGRADE", "虚拟机里装的版本更新，要装旧版得先卸载"},
    {"INSUFFICIENT_STORAGE", "虚拟机空间不够"},
    {"MEDIA_UNAVAILABLE", "虚拟机空间不够"},
    {"OLDER_SDK", "这个 App 要更新的安卓版本"},
    {"DEPRECATED_SDK_VERSION", "这个 App 太老了，安卓 14 起系统不让装"},
    {"MISSING_SPLIT", "少了拆分包：把同一个 App 的 APK 全部一起选上，或者用 .apks / .xapk"},
    {"DUPLICATE_PERMISSION", "它要的权限已经被另一个 App 占了（多半是同一家的另一个版本，先卸载那个）"},
    {"CONFLICTING_PROVIDER", "它的数据接口和已经装着的另一个 App 冲突（多半是同一个 App 的改名版，先卸载那个）"},
    {"MISSING_SHARED_LIBRARY", "缺它要用的系统组件（比如谷歌服务里的库）"},
    {"TEST_ONLY", "这是开发测试用的包，系统不让这样装"},
    {"VERIFICATION_FAILURE", "被虚拟机里的安装检查拦下了"},
    {"USER_RESTRICTED", "虚拟机不让安装 App"},
    {"NO_CERTIFICATES", "没有签名，或者签名坏了（也可能没下载完整）"},
    {"INCONSISTENT_CERTIFICATES", "这几个拆分包的签名不一样，不是同一个来源"},
    {"PARSE_FAILED", BROKEN},
    {"INVALID_APK", "APK 不合格（多半没下载完整，或者拆分包不是同一个版本）"},
    {"DEXOPT", "虚拟机处理它的代码时出错（多半是空间不够）"},
    {"ABORTED", "安装被中止"},
  };

  static String reason(String out) {
    String code = code(out);
    for (String[] r : REASONS) if (code.contains(r[0])) return r[1];
    if (out.contains("Can't find service")) return "虚拟机里的系统服务还没起来，等一会儿再试";
    if (out.contains("not enough space") || out.contains("No space left")) return "虚拟机空间不够";
    // 不认识的原样给出来（截短），好拿去搜
    String last = "";
    for (String l : out.split("\n")) if (!l.trim().isEmpty()) last = l.trim();
    if (last.isEmpty()) return "虚拟机没说原因";
    return "系统拒绝了：" + (last.length() > 160 ? last.substring(0, 160) + "…" : last);
  }

  private static String join(Iterable<String> s) {
    StringBuilder b = new StringBuilder();
    for (String x : s) b.append(b.length() > 0 ? "、" : "").append(x);
    return b.toString();
  }
}
