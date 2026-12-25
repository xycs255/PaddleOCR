package com.xycs.vmbench;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 磁盘加密测速：开一次很短的虚拟机，不进安卓，比三种盘的速度（android/perf/vmperf_disk.h），看加密会不会慢超过 10 %。
 *
 * <p>三个盘都是临时建的 256 MB 空文件，和这台虚拟手机的盘没有关系，测完就删；密钥也是临时抽的，只在内存里。
 * 测完以后 App 自己打开这三个文件再看一遍：加密盘里不能找到明文，用 Java 解出来又得是对的。
 * 起进程、取消和 {@link KernelCheck} 用同一套，**那次的日志就是结果**，看结果时重新读一遍。
 *
 * <p>这里只有读日志、判断、核对文件，不依赖 Android；设计在 android/docs/disk-crypt.md。
 */
final class DiskCheck {
  static final String TITLE = "磁盘加密测速", FILE = "diskcheck.log", DIR = "disktest";
  static final long IMG = 256L << 20;
  /** 程序自己最多测一分半；再加上内核起来、最后核对的时间 */
  static final long LIMIT_MS = 180_000;
  /** 测试用不了多少内存，不用给到虚拟机平时那么多 */
  static final long MEM_MB = 1024;
  static final int LOG_MAX = 1 << 20;
  /** 慢多少算没过（android/docs/disk-crypt.md 的关口 1） */
  static final double GATE = 0.10;
  /** 少于这么多轮不下结论 */
  static final int MIN_ROUNDS = 10;
  /** 合并读写：范围整个在 SLOWER 以上才算变慢，整个在 NOT_SLOWER 以内才算没变慢，别的都是说不准 */
  private static final double SLOWER = 0.02, NOT_SLOWER = 0.05;
  /** 第一种情况里，测读的数据至少要有百分之几真的在手机内存里 */
  static final int CACHED_MIN = 95;
  /** 有读写出错、手机空间又只剩这么一点（MB）：是写不下了，不是盘的问题（老的读写方式只会说「读写出错」） */
  private static final int FREE_MIN = 64;
  /** 内核没收下密钥时的退出码：客户机还没起来就停；它说的那句话（内核补丁 0142 的 ubd_crypt_boot） */
  static final int NO_KEY = 98;
  private static final String NO_KEY_SAYS = "ubd: no disk key, not starting: ";
  static final int PLAIN = 0, MERGED = 1, ENC = 2;
  /** vmperf 里三个盘的叫法，也是文件名 */
  private static final String[] DEV = {"plain", "merged", "enc"};
  static final String[] NAME = {"现在的盘", "合并读写", "加密盘"};
  static final int OK = 0, FAIL = 1, UNSURE = 2;
  static final String[] MARK = {"能过", "没过", "不准"};
  private static final String HEAD = "#disk\t1\t", TAIL = "#end\t";
  private static final int LINE_MAX = 200, MAX_BAD = 6, BUDGET = 1800;
  /** 两种情况各有几项：第二种只测读。各 12 轮 */
  private static final int[] EXPECT = {8, 4};
  private static final int ALL_ROWS = 12 * (8 + 4);

  private static final String[][] ITEMS = {
      {"rand_read_4k_q1", "随机读 4 KB"}, {"rand_read_4k_q16", "随机读 4 KB，16 个一起"}, {"rand_write_4k_q1", "随机写 4 KB"}, {"rand_write_4k_q16", "随机写 4 KB，16 个一起"},
      {"seq_read_128k", "连续读 128 KB"}, {"seq_write_128k", "连续写 128 KB"}, {"seq_read_1m", "连续读 1 MB"}, {"seq_write_1m", "连续写 1 MB"}};
  static final String[] PHASE = {"warm", "cold"}, PHASE_NAME = {"数据已经在手机内存里", "数据要从手机存储里读"};

  private DiskCheck() {}

  // ---------------------------------------------------------------- 文件和命令行

  static File[] images(File dir) {
    File[] f = new File[DEV.length];
    for (int i = 0; i < f.length; i++) f[i] = new File(dir, DEV[i] + ".img");
    return f;
  }

  /** 建三个空的稀疏文件。以前没删干净的先删掉：vmperf 不肯往有东西的盘上写 */
  static void create(File dir) throws IOException {
    delete(dir);
    if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("建不了临时文件夹");
    for (File f : images(dir)) {
      try (RandomAccessFile r = new RandomAccessFile(f, "rw")) {
        r.setLength(IMG);
      }
    }
  }

  static void delete(File dir) {
    File[] l = dir.listFiles();
    if (l != null) for (File f : l) f.delete();
    dir.delete();
  }

  /** App 刚起来：上次测到一半 App 没了，临时文件还在就删掉。返回 false = 测试内核还活着（占着锁），过一会儿再来 */
  static boolean sweep(File dir) {
    if (!dir.exists()) return true;
    for (File f : images(dir)) if (SparseFiles.locked(f)) return false;
    delete(dir);
    return true;
  }

  /** 第一个和现在正式开机的盘一样；d 是不认 COW 文件头，m 是合并读写，e 是加密（也合并） */
  static CohostCheck.Step step(File dir, boolean cohost) {
    File[] f = images(dir);
    return new CohostCheck.Step("disk", TITLE, null, "/vmperf,--disk,/dev/ubda,/dev/ubdb,/dev/ubdc", cohost,
        Arrays.asList("ubd0d=" + f[PLAIN].getPath(), "ubd1dm=" + f[MERGED].getPath(), "ubd2de=" + f[ENC].getPath(), "ubd_key=stdin"));
  }

  /** /proc/cpuinfo 里说清楚了没有 AES 指令；认不出来的不算没有，内核自己还会查 */
  static boolean noAes(String cpuinfo) {
    boolean seen = false;
    for (String l : cpuinfo.split("\n")) {
      if (!l.startsWith("Features")) continue;
      seen = true;
      if ((l + " ").contains(" aes ")) return false;
    }
    return seen;
  }

  // ---------------------------------------------------------------- 测完以后核对文件

  /** 和 vmperf_disk.h 的 dk_pat 一样：一个扇区该是什么样 */
  static void pattern(byte[] to, int at, long sector, long gen) {
    ByteBuffer b = ByteBuffer.wrap(to).order(ByteOrder.LITTLE_ENDIAN);
    b.putLong(at, MAGIC).putLong(at + 8, sector).putLong(at + 16, gen);
    long x = sector ^ gen << 32;
    for (int i = 24; i < DiskXts.SECTOR; i += 8) {
      long z = x += 0x9e3779b97f4a7c15L;
      z = (z ^ z >>> 30) * 0xbf58476d1ce4e5b9L;
      z = (z ^ z >>> 27) * 0x94d049bb133111ebL;
      b.putLong(at + i, z ^ z >>> 31);
    }
  }

  static final long MAGIC = 0x314b534944424d56L;
  private static final int BLOCK = 1 << 20;

  /**
   * 看文件里实际存的是什么：不加密的两个里图样照原样在，加密的那个里一处明文也没有、解出来又全对。
   * 每个文件一行，接在日志后面。测速时从头到尾没再写过的那一片也抽几处解开看看。
   */
  static List<String> verify(File dir, byte[] key, Report r) {
    List<String> l = new ArrayList<>();
    File[] f = images(dir);
    for (int i = 0; i < f.length; i++) {
      String why;
      try {
        why = look(f[i], i == ENC ? new DiskXts(key) : null, r.markAt, r.markLen, r.markGen);
      } catch (IOException | GeneralSecurityException | RuntimeException e) {
        why = "读不了（" + cut(String.valueOf(e.getMessage())) + "）";
      }
      l.add("DISK-FILE " + DEV[i] + (why == null ? " ok" : " bad " + why));
    }
    return l;
  }

  private static String look(File f, DiskXts x, long at, long len, long gen) throws IOException, GeneralSecurityException {
    byte[] b = new byte[BLOCK], want = new byte[DiskXts.SECTOR];
    try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
      if (x != null) {
        ByteBuffer w = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);
        for (long pos = 0; pos < r.length(); pos += BLOCK) {
          r.seek(pos);
          r.readFully(b);
          for (int s = 0; s < BLOCK; s += DiskXts.SECTOR) if (w.getLong(s) == MAGIC) return "加密盘的文件里有没加密的数据，扇区 " + (pos + s) / DiskXts.SECTOR;
        }
      }
      for (long pos = at; pos < at + len; pos += BLOCK) {
        r.seek(pos);
        r.readFully(b);
        if (x != null) x.decrypt(b, 0, BLOCK, pos);
        for (int s = 0; s < BLOCK; s += DiskXts.SECTOR) {
          pattern(want, 0, (pos + s) / DiskXts.SECTOR, gen);
          if (!same(want, b, s)) return (x != null ? "解出来不对，扇区 " : "内容不对，扇区 ") + (pos + s) / DiskXts.SECTOR;
        }
      }
      for (long sec = (64 << 11) + 3; sec < 224 << 11; sec += 20011) {
        r.seek(sec * DiskXts.SECTOR);
        r.readFully(b, 0, DiskXts.SECTOR);
        if (x != null) x.decrypt(b, 0, DiskXts.SECTOR, sec * DiskXts.SECTOR);
        pattern(want, 0, sec, 1);
        if (!same(want, b, 0)) return (x != null ? "解出来不对，扇区 " : "内容不对，扇区 ") + sec;
      }
    }
    return null;
  }

  private static boolean same(byte[] want, byte[] b, int at) {
    for (int i = 0; i < want.length; i++) if (want[i] != b[at + i]) return false;
    return true;
  }

  // ---------------------------------------------------------------- 结果

  /** 慢了多少（0.1 = 慢 10 %，负的是快了）：每一轮三个盘挨着测，先算每一轮的，再取中间那个；lo、hi 是去掉两头以后的范围 */
  static final class Slow {
    final double mid, lo, hi;

    Slow(double[] v) {
      Arrays.sort(v);
      int n = v.length, k = trim(n);
      mid = (v[(n - 1) / 2] + v[n / 2]) / 2;
      lo = v[k];
      hi = v[n - 1 - k];
    }

    /** 两头各去掉几个：剩下的范围至少有 95 % 的把握包住真正的中位数（二项分布，不管波动是什么形状）。12 轮去 2 个 */
    static int trim(int n) {
      double p = Math.pow(0.5, n), sum = 0;
      int k = -1;
      for (int i = 0; i < n; i++) {
        sum += p;
        if (2 * sum > 0.05) break;
        k = i;
        p = p * (n - i) / (i + 1);
      }
      return Math.max(0, k);
    }

    int state(int rounds) {
      return rounds < MIN_ROUNDS ? UNSURE : hi <= GATE ? OK : lo > GATE ? FAIL : UNSURE;
    }

    String text() {
      return pct(mid) + "（" + signed(lo) + " 到 " + signed(hi) + "）";
    }

    private static String signed(double v) {
      long p = Math.round(v * 100);
      return (p > 0 ? "+" : p < 0 ? "−" : "") + Math.abs(p) + " %";
    }
  }

  static String pct(double v) {
    long p = Math.round(v * 100);
    return p == 0 ? "一样快" : (p > 0 ? "慢 " : "快 ") + Math.abs(p) + " %";
  }

  static final class Item {
    final int phase;
    final String id, name;
    private final List<double[]> rows = new ArrayList<>();
    /** 加密盘这一项里：加解密了多少字节、花了多少时间，整段多少时间；内核没给就是 0 */
    long aesBytes;
    double aesNs, allNs;
    /** 数字不能作数的原因：测的不是说好的那种情况；空串 = 整次测试出了错，上面已经说了；没问题是 null */
    String doubt;

    Item(int phase, String id) {
      this.phase = phase;
      this.id = id;
      String n = id;
      for (String[] x : ITEMS) if (x[0].equals(id)) n = x[1];
      name = n;
    }

    int rounds() {
      return rows.size();
    }

    Slow slow(int dev, int than) {
      double[] v = new double[rows.size()];
      for (int i = 0; i < v.length; i++) v[i] = rows.get(i)[dev] / rows.get(i)[than] - 1;
      return new Slow(v);
    }

    /** 过不过只看「加密盘比现在的盘」：用户感觉到的就是这个 */
    int state() {
      return doubt != null ? UNSURE : slow(ENC, PLAIN).state(rounds());
    }

    String title() {
      return phase == 0 ? name : name + "（从存储里读）";
    }

    /** 三个盘各自的中位数：小块说一次要多久，大块说每秒多少 */
    String speeds() {
      StringBuilder b = new StringBuilder();
      int kb = id.contains("128k") ? 128 : id.contains("1m") ? 1024 : 0;
      for (int d = 0; d < NAME.length; d++) {
        double[] v = new double[rows.size()];
        for (int i = 0; i < v.length; i++) v[i] = rows.get(i)[d];
        double ns = new Slow(v).mid;
        b.append(d == 0 ? "" : "，").append(NAME[d]).append(' ').append(kb == 0 ? String.format(Locale.ROOT, "%.1f 微秒", ns / 1e3) : String.format(Locale.ROOT, "%.0f MB/s", kb / 1024.0 / (ns / 1e9)));
      }
      return b.toString();
    }

    String why() {
      return "加密后" + slow(ENC, PLAIN).text() + "；光合并读写" + slow(MERGED, PLAIN).text() + (doubt != null && !doubt.isEmpty() ? "；" + doubt : "");
    }
  }

  static final class Report {
    long time, ms;
    String app = "", env = "";
    /** 怎么结束的（{@link KernelCheck.Report} 同样的几个值）；null = 还在测，或者中途 App 没了 */
    String end;
    int code;
    String error = "";
    boolean running, old;

    long markAt, markLen, markGen;
    int rows;
    private boolean begun, finished, saysOk, exited, panicked, away;
    private String fatal, notRun, coldWhy, noKey;
    /** 测速程序自己的退出码；-1 = 没看到 */
    private int selfExit = -1;
    /** 第一个读写出错的地方、是哪个盘；测完时手机还剩多少 MB */
    private String err;
    private int errDev = -1;
    private long free = -1;
    /** 测读的数据最少的时候有百分之几在手机内存里；-1 = 没问，或者看不出来 */
    private int cached = -1;
    private boolean cachedBad;
    private final Map<String, Item> items = new LinkedHashMap<>();
    /** 数据核对：盘的名字 → 哪里不对；对的是空串。vmperf 从里面看两次，App 从外面看一次 */
    private final Map<String, String> inside = new LinkedHashMap<>(), kept = new LinkedHashMap<>(), files = new LinkedHashMap<>();
    private final List<String> bad = new ArrayList<>(), last = new ArrayList<>();

    Report() {}

    Report(long time, String app, String env) {
      this.time = time;
      this.app = app;
      this.env = env;
    }

    void line(String raw) {
      String l = CohostCheck.strip(raw.trim());
      if (l.isEmpty()) return;
      if (l.startsWith("DISK-")) {
        try {
          disk(l, l.split("\\s+"));
        } catch (RuntimeException e) {
          bad(l);  // 被内核的话冲断了：少一行数字，轮数会对不上
        }
        return;
      }
      if (l.startsWith(NO_KEY_SAYS)) noKey = cut(l.substring(NO_KEY_SAYS.length()));
      last.add(cut(l));
      if (last.size() > MAX_BAD) last.remove(0);
      if (l.startsWith("vinit: selftest exit ") || l.startsWith("vinit: selftest signal ")) {
        exited = true;
        String n = l.substring(l.lastIndexOf(' ') + 1);
        selfExit = l.contains(" exit ") && n.matches("\\d{1,3}") ? Integer.parseInt(n) : 255;
      }
      if (l.startsWith("vinit: selftest") && l.contains("失败")) {
        exited = true;
        notRun = "测速程序没起来";
      }
      String f = CohostCheck.fatal(l);
      if (f == null) f = CohostCheck.stuck(l);
      if (f == null && (l.startsWith("BUG: ") || l.startsWith("Oops") || l.startsWith("Internal error: "))) f = "内核出错（BUG / Oops）";
      if (l.startsWith("Kernel panic")) panicked = true;
      if (f != null && fatal == null) fatal = f;
      if (f != null || l.startsWith("WARNING: ") || l.startsWith("Failed to initialize device with")) bad(l);
    }

    private void bad(String l) {
      if (bad.size() < MAX_BAD) bad.add(cut(l));
    }

    private void disk(String l, String[] w) {
      switch (w[0]) {
        case "DISK-BEGIN":
          begun = true;
          break;
        case "DISK-R": {
          double[] v = {Double.parseDouble(w[4]), Double.parseDouble(w[5]), Double.parseDouble(w[6])};
          if (!(v[0] > 0 && v[1] > 0 && v[2] > 0)) throw new NumberFormatException();
          item(w[1], w[2]).rows.add(v);
          rows++;
          break;
        }
        case "DISK-AES": {
          Item i = item(w[1], w[2]);
          i.aesBytes = Long.parseLong(w[3]);
          i.aesNs = Double.parseDouble(w[4]);
          i.allNs = Double.parseDouble(w[5]);
          break;
        }
        case "DISK-DATA":
          if (w[2].equals("bad")) {
            inside.put(w[1], cut(l.substring(10)));
            bad(l);
          } else if (w[2].equals("kept")) kept.put(w[1], "");
          else if (!inside.containsKey(w[1])) inside.put(w[1], "");
          break;
        case "DISK-FILE":
          files.put(w[1], w[2].equals("ok") ? "" : l.substring(l.indexOf(" bad ") + 5));
          if (!w[2].equals("ok")) bad(l);
          break;
        case "DISK-MARK":
          markGen = Long.parseLong(w[3]);
          markAt = Long.parseLong(w[1]);
          markLen = Long.parseLong(w[2]);
          break;
        case "DISK-ERR":
          if (w[1].startsWith("cold")) coldWhy = cut(l.substring(l.indexOf('：') + 1));
          else {
            bad(l);
            if (err != null) break;
            err = cut(l.substring(9));
            for (int d = 0; d < DEV.length; d++) if (w.length > 2 && w[2].matches(DEV[d] + "(：.*)?")) errDev = d;
          }
          break;
        case "DISK-CACHED": {
          int n = Integer.parseInt(w[2]);
          if (n < 0) cachedBad = true;
          else cached = cached < 0 ? n : Math.min(cached, n);
          break;
        }
        case "DISK-FREE":
          free = Long.parseLong(w[1]);
          break;
        case "DISK-AWAY":
          away = true;
          break;
        case "DISK-DONE":
          saysOk = w[1].equals("ok");
          finished = true;
          break;
        default:
          break;
      }
    }

    private Item item(String phase, String id) {
      int p = Arrays.asList(PHASE).indexOf(phase);
      if (p < 0) throw new IllegalArgumentException();
      Item i = items.get(phase + " " + id);
      if (i == null) items.put(phase + " " + id, i = new Item(p, id));
      return i;
    }

    List<Item> items() {
      List<Item> l = new ArrayList<>();
      boolean broken = !running && (wrong() != null || why() != null);
      for (Item i : items.values()) {
        if (i.rows.isEmpty()) continue;
        // 写不看数据在不在内存里，第二种情况本来就不在
        i.doubt = broken ? "" : i.phase == 0 && !i.id.contains("write") ? notCached() : null;
        l.add(i);
      }
      return l;
    }

    /** 「数据已经在手机内存里」这句话不成立的原因；成立是 null */
    private String notCached() {
      if (cachedBad || cached < 0) return "没能确认测读的数据在不在手机内存里";
      return cached < CACHED_MIN ? "手机内存不够，测读的数据有时只剩 " + cached + " % 在内存里" : null;
    }

    /** 读写出错是因为手机写不下了 */
    private boolean noRoom() {
      return begun && err != null && (err.contains("No space left") || free >= 0 && free < FREE_MIN);
    }

    /** 哪个盘的数据不对，或者读写出错，先说加密盘；都没有是 null */
    String wrong() {
      for (int d = DEV.length - 1; d >= 0; d--) {
        for (Map<String, String> m : Arrays.asList(inside, files)) {
          String s = m.get(DEV[d]);
          if (s != null && !s.isEmpty()) return NAME[d] + "上读回来的数据不对（" + s + "）";
        }
      }
      return begun && errDev >= 0 && !noRoom() ? NAME[errDev] + (errDev == MERGED ? "的盘" : "") + "读写出错（" + err + "）" : null;
    }

    /** 三个盘里面外面都核对过了 */
    boolean checked() {
      for (Map<String, String> m : Arrays.asList(inside, kept, files)) for (String d : DEV) if (!"".equals(m.get(d))) return false;
      return true;
    }

    /** 没测完的原因；测完了是 null */
    String why() {
      if (running) return null;
      if (KernelCheck.Report.CANCEL.equals(end)) return "中途取消了";
      if (KernelCheck.Report.ERROR.equals(end)) return "起不来：" + error;
      if (code == NO_KEY && !begun) return noKey != null && noKey.contains("no AES") ? "这台手机的处理器没有 AES 指令，用不了加密盘" : "内核没收下密钥（" + (noKey != null ? noKey : "退出码 " + NO_KEY) + "）";
      if (fatal != null) return fatal;
      if (notRun != null) return notRun;
      if (end == null) return "中途 App 没了";
      if (noRoom()) return "手机空间不够，测到一半写不下了";
      if (finished && saysOk && selfExit <= 0 && checked()) return null;
      if (finished) return "测速程序自己说没做完";
      if (KernelCheck.Report.LATE.equals(end)) return LIMIT_MS / 60_000 + " 分钟没有结果，停掉了";
      if (code == 137 || code == 9) return "测试内核被手机系统杀掉了";
      return begun ? "测到一半就停了（退出码 " + code + "）" : exited ? "测速程序没能开始" : "测试内核自己停了（退出码 " + code + "）";
    }

    /** 给人看的几句，第一句是结论 */
    List<String> lines() {
      List<String> l = new ArrayList<>();
      if (running) {
        l.add("正在测");
        return l;
      }
      String w = wrong();
      if (w != null) l.add("不能用：" + w + "。请复制结果发给开发者");
      else if (why() != null) l.add("没测完：" + why());
      if (away) l.add("测的时候离开过 App 或者锁过屏，手机可能降了速，数字不一定准");
      List<Item> all = items();
      // 出过错、没测完的，数字只列在下面，不下结论
      if (w != null || why() != null) return l;
      if (all.isEmpty()) {
        l.add(0, "说不准：一项数字也没有");
        return l;
      }
      String v = verdict(all);
      l.add(0, v);
      l.add(merged(all));
      Item over = null, aes = null;
      for (Item i : all) {
        if (i.slow(ENC, MERGED).state(i.rounds()) == FAIL && (over == null || i.slow(ENC, MERGED).mid > over.slow(ENC, MERGED).mid)) over = i;
        if (i.allNs > 0 && (aes == null || i.aesNs / i.allNs > aes.aesNs / aes.allNs)) aes = i;
      }
      if (over != null) l.add("单看加密这一步（和合并读写比），最多" + pct(over.slow(ENC, MERGED).mid) + "：「" + over.title() + "」");
      if (aes != null && aes.aesNs > 0) l.add(String.format(Locale.ROOT, "处理器加解密每秒 %.1f GB；占时间最多的是「%s」，占 %.0f %%", aes.aesBytes / aes.aesNs, aes.title(), 100 * aes.aesNs / aes.allNs));
      if (coldMissing(all) != null && !v.contains(COLD_NONE)) l.add(COLD_NONE + "：" + coldMissing(all));
      l.add("三个盘的数据都核对过，全对；加密盘的文件里找不到明文");
      if (KernelCheck.Report.STUCK.equals(end)) l.add("测试内核关不了机，已经强行停掉");
      return l;
    }

    private static final String COLD_NONE = "从手机存储里读没测成";

    /** 这种情况有几项测够了轮数；少一项、少几轮都不能当成测过了 */
    private static int enough(List<Item> all, int phase) {
      int n = 0;
      for (Item i : all) if (i.phase == phase && i.rounds() >= MIN_ROUNDS) n++;
      return n;
    }

    private static int fewest(List<Item> all, int phase) {
      int few = Integer.MAX_VALUE;
      for (Item i : all) if (i.phase == phase) few = Math.min(few, i.rounds());
      return few == Integer.MAX_VALUE ? 0 : few;
    }

    /** 第二种情况没测全的原因；测全了是 null */
    private String coldMissing(List<Item> all) {
      if (enough(all, 1) == EXPECT[1]) return null;
      int few = fewest(all, 1);
      return (coldWhy != null ? coldWhy : "少了数据") + (few > 0 && few < MIN_ROUNDS ? "，只有 " + few + " 轮（要 " + MIN_ROUNDS + " 轮）" : "");
    }

    /** 两种情况各算各的：第二种没测成，不能说「每一项都能过」，也不拖累第一种 */
    private String verdict(List<Item> all) {
      Item worst = null;
      int fail = 0, unsure = 0, doubt = 0, few = fewest(all, 0);
      boolean cold = coldMissing(all) == null;
      for (Item i : all) {
        if (i.state() == FAIL) fail++;
        else if (i.phase == 1 && !cold) continue;
        if (i.state() == UNSURE) unsure++;
        if (i.doubt != null) doubt++;
        if (worst == null || i.slow(ENC, PLAIN).mid > worst.slow(ENC, PLAIN).mid) worst = i;
      }
      if (worst == null) return "说不准：有几项没有数";
      String most = "「" + worst.title() + "」" + pct(worst.slow(ENC, PLAIN).mid);
      if (fail > 0) return "过不了 10 %：加密后有 " + fail + " 项慢得更多，最慢的是" + most;
      if (few > 0 && few < MIN_ROUNDS) return "说不准：手机太慢，只测了 " + few + " 轮（要 " + MIN_ROUNDS + " 轮）；目前最慢的是" + most;
      if (enough(all, 0) < EXPECT[0]) return "说不准：有几项没有数";
      if (doubt > 0) return "说不准：" + notCached() + "。关掉别的 App 再测一次；目前最慢的是" + most;
      if (unsure > 0) return "说不准：有 " + unsure + " 项忽快忽慢，让手机凉一会儿再测一次；目前最慢的是" + most;
      if (!cold) return "数据在手机内存里时能过 10 %，最慢的是" + most + "；" + COLD_NONE + "（" + coldMissing(all) + "）";
      return "能过 10 %：加密后每一项都没有慢过 10 %，最慢的是" + most;
    }

    /** 光是合并读写有没有变慢：以后要不要给所有的盘用上，就看这一句 */
    private String merged(List<Item> all) {
      List<String> slower = new ArrayList<>(), l = new ArrayList<>();
      Item worst = null;
      int faster = 0, unsure = 0;
      if (enough(all, 0) + enough(all, 1) == 0) return "合并读写（不加密）：轮数不够，说不准";
      for (Item i : all) {
        if (i.phase == 1 && i.rounds() < MIN_ROUNDS) continue;  // 下面单独说
        Slow s = i.slow(MERGED, PLAIN);
        boolean ok = i.doubt == null && i.rounds() >= MIN_ROUNDS;
        if (ok && s.lo > SLOWER) slower.add("「" + i.title() + "」" + pct(s.mid));
        else if (!ok || s.hi > NOT_SLOWER) {
          unsure++;
          if (worst == null || s.mid > worst.slow(MERGED, PLAIN).mid) worst = i;
        } else if (s.hi < -SLOWER) faster++;
      }
      if (!slower.isEmpty()) l.add("变慢的有 " + String.join("、", slower));
      if (unsure > 0) l.add("说不准的有 " + unsure + " 项，中间值最差的是「" + worst.title() + "」" + pct(worst.slow(MERGED, PLAIN).mid));
      if (l.isEmpty()) l.add("测过的每一项都没有慢过 5 %");
      if (faster > 0) l.add("变快的有 " + faster + " 项");
      if (enough(all, 1) < EXPECT[1]) l.add(COLD_NONE);
      return "合并读写（不加密）：" + String.join("；", l);
    }

    String summary() {
      return lines().get(0);
    }

    boolean failed() {
      if (running) return false;
      if (wrong() != null || why() != null) return true;
      for (Item i : items()) if (i.state() == FAIL) return true;
      return false;
    }

    /** 出了问题时要看的那几行：有不对的就是不对的，没有就是最后几行 */
    List<String> raw() {
      return !bad.isEmpty() ? bad : why() != null ? last : Collections.emptyList();
    }

    /** 「复制」的内容 */
    String full() {
      StringBuilder b = new StringBuilder("==" + TITLE + "==\n");
      b.append(new java.text.SimpleDateFormat("MM-dd HH:mm", Locale.ROOT).format(new java.util.Date(time))).append("，App ").append(app).append(env.isEmpty() ? "" : "，" + env).append('\n');
      if (old) b.append(CohostCheck.OLD).append('\n');
      for (String l : lines()) b.append(l).append('\n');
      int p = -1;
      for (Item i : items()) {
        if (i.phase != p) b.append(PHASE_NAME[p = i.phase]).append("（").append(i.rounds()).append(" 轮）\n");
        b.append("  ").append(MARK[i.state()]).append(' ').append(i.name).append("：").append(i.why()).append("。").append(i.speeds()).append('\n');
      }
      for (String l : raw()) b.append("  | ").append(l).append('\n');
      return b.toString();
    }

    /** 诊断摘要里的 */
    String section() {
      String s = full();
      return s.length() <= BUDGET ? s : s.substring(0, BUDGET - 2) + "…\n";
    }

    // ---- 日志头尾两行 ----

    String headLine() {
      return HEAD + time + "\t" + cut(app) + "\t" + cut(env);
    }

    String tailLine() {
      return TAIL + end + "\t" + code + "\t" + ms + "\t" + cut(error);
    }

    /** 不是我们写的日志返回 null */
    static Report parse(String text) {
      String[] l = text.split("\n");
      if (!l[0].startsWith(HEAD)) return null;
      try {
        String[] h = l[0].split("\t", -1);
        Report r = new Report(Long.parseLong(h[2]), h[3], h[4]);
        for (int i = 1; i < l.length; i++) {
          if (i < l.length - 1 || !l[i].startsWith(TAIL)) {
            r.line(l[i]);
            continue;
          }
          String[] t = l[i].split("\t", -1);
          r.code = Integer.parseInt(t[2]);
          r.ms = Long.parseLong(t[3]);
          r.error = t[4];
          r.end = t[1];
        }
        return r;
      } catch (RuntimeException e) {
        return null;
      }
    }

    static Report load(File f) {
      try {
        if (!f.isFile() || f.length() > LOG_MAX * 4L) return null;
        byte[] raw = new byte[(int) f.length()];
        try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
          r.readFully(raw);
        }
        return parse(new String(raw, StandardCharsets.UTF_8));
      } catch (IOException e) {
        return null;
      }
    }
  }

  // ---------------------------------------------------------------- 跑一次

  /** vmperf 请手机这边做的事：清掉页缓存、看测读的数据在不在页缓存里。读日志的线程调，回话以前它一直等着 */
  interface Phone {
    void drop(int n);

    void cached(int n);
  }

  static final class Judge extends CohostCheck.Judge {
    private final Report r;
    private final Phone d;
    private boolean closed;

    Judge(CohostCheck.Step s, Report r, Phone d) {
      super(s, Collections.emptySet());
      this.r = r;
      this.d = d;
    }

    @Override
    void line(String raw) {
      synchronized (this) {
        if (closed) return;
        r.line(raw);
      }
      String l = CohostCheck.strip(raw.trim());
      if (l.matches("DISK-DROP \\d{1,4}")) d.drop(Integer.parseInt(l.substring(10)));
      if (l.matches("DISK-CACHE \\d{1,4}")) d.cached(Integer.parseInt(l.substring(11)));
    }

    @Override
    synchronized boolean finished() {
      return r.exited;
    }

    @Override
    synchronized boolean dead() {
      return r.panicked;
    }

    @Override
    synchronized CohostCheck.Result result(int end, int code, long ms) {
      return end(end == CohostCheck.LATE ? KernelCheck.Report.LATE : end == CohostCheck.STUCK ? KernelCheck.Report.STUCK : KernelCheck.Report.ENDED, code, ms, "");
    }

    private synchronized CohostCheck.Result end(String end, int code, long ms, String error) {
      closed = true;
      r.end = end;
      r.code = code;
      r.ms = ms;
      r.error = error;
      return null;
    }

    synchronized int rows() {
      return Math.min(r.rows, ALL_ROWS);
    }

    int all() {
      return ALL_ROWS;
    }
  }

  /** 跑一次，结果写进报告，不抛异常 */
  static void run(CohostCheck c, CohostCheck.Step s, Judge j) {
    try {
      c.one(0, s, j);
    } catch (GuestShell.Cancelled | InterruptedException e) {
      j.end(KernelCheck.Report.CANCEL, 0, 0, "");
    } catch (IOException | RuntimeException e) {
      j.end(KernelCheck.Report.ERROR, 0, 0, reason(e));
    }
  }

  /** 建文件、起内核时出的错，给人看的话 */
  static String reason(Exception e) {
    String s = String.valueOf(e.getMessage() != null ? e.getMessage() : e);
    return s.contains("ENOSPC") || s.contains("No space left") ? "手机空间不够" : cut(s);
  }

  static CohostCheck runner(CohostCheck.Host h) {
    CohostCheck c = new CohostCheck(h);
    c.stepMs = LIMIT_MS;
    return c;
  }

  private static String cut(String s) {
    String t = s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
    return t.length() > LINE_MAX ? t.substring(0, LINE_MAX - 1) + "…" : t;
  }
}
