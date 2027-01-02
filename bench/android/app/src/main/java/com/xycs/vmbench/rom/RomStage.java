package com.xycs.vmbench.rom;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 里面压缩着、不能随机读的刷机包：从头到尾读一遍，解到一个目录里，再拿解出来的去查、去导入。
 * 一层套一层的自己往里找。super 直接拆成一个个分区；固件和用不到的不写。
 * 里面套着的是能随机读的包（payload.bin、不压缩的 zip）时，只把它拿出来，别的不动。
 * 出错、取消时写了一半的文件留着，由叫的人删整个目录。
 */
public final class RomStage {
  /** 最多用多久 */
  public static final long LIMIT_MS = 4 * 3600_000L;
  /** 一个镜像最大多少。再大的没见过，多半是坏的 */
  private static final long MAX_IMAGE = 1L << 36;
  private static final int MAX_DEPTH = 6, CHUNK = 1 << 20;
  private static final int MAX_LIST = 32 << 20;
  /** 每写这么多看一次手机还有没有地方 */
  private static final long ASK = 64L << 20;

  /** 还要再写这么多，放得下吗；放不下就抛 */
  public interface Room {
    void need(long bytes) throws IOException;
  }

  /** 读了包里的多少字节。几个线程会同时叫 */
  public interface Progress {
    void at(String what, long done, long all);
  }

  private final Guard guard;
  private final int threads;
  private final Runnable onThread;
  private final File dir;
  private final Room room;
  private final Progress progress;
  private final AtomicLong done = new AtomicLong(), written = new AtomicLong();
  private volatile long all;
  private volatile String what = "";

  /** 给人看的格式名、包自己写的说明：解开以后就没有了，查的时候用这里的 */
  String format = "";
  final Map<String, String> meta = new LinkedHashMap<>();

  private final Map<String, Target> targets = new TreeMap<>();
  private final Map<String, File> dats = new TreeMap<>();
  private final Map<String, String> lists = new TreeMap<>();
  private String ops = "";
  private boolean locked;
  /** 里面套着的、能直接查的包 */
  private File keep;
  private int temps;

  /** 正在写的一个镜像，可能由好几份拼成 */
  private final class Target {
    final String part;
    final boolean slotB;
    final File tmp = temp("raw");
    final RandomAccessFile f = new RandomAccessFile(tmp, "rw");
    final FileChannel ch = f.getChannel();
    /** 有编号的、没编号的：没编号的只要第一份 */
    boolean whole;
    /** 写到一半坏了，见 {@link #beside} */
    volatile RomException bad;
    long size, end;
    final List<Integer> got = new ArrayList<>();
    /** 几份稀疏镜像各写了哪些地方：从哪里到哪里 */
    private final TreeMap<Long, Long> taken = new TreeMap<>();

    Target(String part, boolean slotB) throws IOException {
      this.part = part;
      this.slotB = slotB;
    }

    void put(long pos, byte[] b, int off, int len) throws IOException {
      if (pos < 0 || pos > MAX_IMAGE - len) throw RomException.big("镜像太大");
      guard.tick();
      long n = written.addAndGet(len);
      if (n / ASK != (n - len) / ASK) room.need(0);
      RomExtract.put(ch, pos, b, off, len);
    }

    /** 两份不许写同一处：几个线程一起写，谁后写说不准 */
    synchronized void take(long from, long to) throws IOException {
      if (from >= to) return;
      Map.Entry<Long, Long> a = taken.lowerEntry(to);
      if (a != null && a.getValue() > from) throw RomException.broken("几份稀疏镜像互相重叠");
      if (taken.size() >= SparseSrc.MAX_CHUNKS) throw RomException.big("稀疏镜像分的段太多");
      taken.put(from, to);
    }

    synchronized void grow(long n) throws IOException {
      if (n < 0 || n > MAX_IMAGE) throw RomException.big("镜像太大");
      size = Math.max(size, n);
    }
  }

  /** @param onThread 每个干活的线程开头先跑它（调优先级），可以是 null */
  public RomStage(File dir, int threads, Runnable onThread, Room room, Progress progress) {
    guard = new Guard(LIMIT_MS);
    this.dir = dir;
    this.threads = Math.max(1, threads);
    this.onThread = onThread;
    this.room = room;
    this.progress = progress;
  }

  /** 尽快停下，run 会抛 {@link RomException.Kind#CANCELLED}。哪个线程都能调 */
  public void cancel() {
    guard.cancel();
  }

  /** 返回解出来的文件，交给 {@link RomCheck#run(List, RomStage, RomCheck.Progress)} */
  public List<File> run(List<RomInput> in) throws RomException, IOException {
    try {
      Bag b = Bag.files(in, guard, n -> step(n));
      for (Bag.Item i : b.items) all += i.src.size();
      if (b.items.size() == 1) src(b.items.get(0).src, b.items.get(0).name, 0);
      else bag(b, 0);
      if (keep == null) finish();
      guard.tick();
      return keep != null ? Collections.singletonList(keep) : images();
    } catch (OutOfMemoryError e) {
      throw Unpack.tooMuch();
    } catch (IndexOutOfBoundsException | NegativeArraySizeException | ArithmeticException | StackOverflowError e) {
      throw RomException.broken("解不开");
    } finally {
      for (Target t : targets.values()) t.f.close();
    }
  }

  /** lz4、zstd 的文件，顺着读解开。导入通用系统也用它 */
  public static InputStream plain(InputStream in) throws IOException {
    BufferedInputStream b = Unpack.buffer(in);
    return Unpack.open(Unpack.kind(Unpack.peek(b)), b, new Guard(LIMIT_MS));
  }

  private void step(long n) {
    progress.at(what, Math.min(all, done.addAndGet(n)), all);
  }

  private File[] files() {
    File[] l = dir.listFiles();
    return l == null ? new File[0] : l;
  }

  private List<File> images() throws IOException {
    List<File> r = new ArrayList<>();
    for (File f : files()) if (f.getName().endsWith(".img")) r.add(f);
    if (r.isEmpty()) throw locked ? RomPackage.locked() : RomPackage.notRom();
    Collections.sort(r);
    return r;
  }

  private synchronized File temp(String kind) {
    return new File(dir, "tmp" + temps++ + "." + kind);
  }

  // ---- 一层一层往里找 ----

  private static void deep(int depth) throws IOException {
    if (depth > MAX_DEPTH) throw RomException.unsupported("压缩包套得太多层，请先解压");
  }

  private void src(Src f, String name, int depth) throws IOException {
    deep(depth);
    Bag b = Bag.open(f, guard);
    if (b != null) bag(b, depth);
    else stream(f.stream(), name, depth);
  }

  private void stream(InputStream in, String name, int depth) throws IOException {
    deep(depth);
    BufferedInputStream b = Unpack.buffer(in);
    byte[] h = Unpack.peek(b);
    Unpack.Kind k = Unpack.kind(h);
    if (k != Unpack.Kind.NONE) {
      try (InputStream x = Unpack.open(k, b, guard)) {
        stream(x, name.replaceAll(RomName.PACKED, ""), depth + 1);
      }
      return;
    }
    Bag.refuse(h);
    if (Tar.is(h)) {
      Bag.tar(b, guard, (i, x) -> item(i, x, depth + 1));
      Unpack.drain(b, guard);  // 外面那层压缩的校验在最后
      if (format.isEmpty()) format = targets.containsKey("super") ? "刷机包（super.img）" : dats.isEmpty() ? "刷机包（一个分区一个镜像）" : "卡刷包（system.new.dat）";
    } else if (Bag.is(h) || Unpack.starts(h, 'C', 'r', 'A', 'U')) {
      spool(b, depth);
    } else {
      RomName n = RomName.of(name);
      byte[] x = Unpack.head(h);
      if (format.isEmpty()) format = Unpack.isSuper(x) ? "super 镜像" : Unpack.isGpt(x) ? "整块磁盘镜像" : "单个分区镜像";
      if (n.kind == RomName.Kind.SUPER || Unpack.isSuper(x) || Unpack.isGpt(x)) write("super", false, n.no, b, -1);
      else if (!Unpack.fs(x).isEmpty()) write(n.kind == RomName.Kind.IMAGE && RomName.good(n.part) ? n.part : "image", n.slotB, n.no, b, -1);
      else Unpack.drain(b, guard);
    }
  }

  /** 要随机读才打得开的包在压缩流里：先放成文件 */
  private void spool(InputStream in, int depth) throws IOException {
    File f = temp("pack");
    copy(in, f);
    try (FileInputStream x = new FileInputStream(f)) {
      Src s = Src.file(x.getChannel(), guard);
      try {
        RomPackage p = RomPackage.open(s, "", new Cache(RomCheck.CACHE), guard);
        if (keep != null) throw RomException.unsupported("里面有好几个刷机包，请只留一个");
        format = p.format;
        meta.putAll(p.meta);
        keep = f;
        return;
      } catch (RomException e) {
        if (e.kind != RomException.Kind.UNPACK) throw e;
      }
      all += s.size();
      src(Src.counted(s, this::step), "", depth + 1);
    }
    if (!f.delete()) throw new IOException("删不掉临时文件");
  }

  private void copy(InputStream in, File to) throws IOException {
    byte[] b = new byte[CHUNK];
    try (RandomAccessFile f = new RandomAccessFile(to, "rw"); FileChannel ch = f.getChannel()) {
      long at = 0;
      for (int n; (n = Unpack.full(in, b, 0, b.length)) > 0; at += n) {
        guard.tick();
        if (at > MAX_IMAGE) throw RomException.big("压缩包里的文件太大");
        if (at / ASK != (at + n) / ASK) room.need(0);
        RomExtract.put(ch, at, b, 0, n);
      }
      f.setLength(at);
    }
  }

  private boolean made() {
    return keep != null || !targets.isEmpty() || !dats.isEmpty();
  }

  private interface Job {
    void run() throws IOException;
  }

  private void bag(Bag b, int depth) throws IOException {
    RomPick p = new RomPick(b, guard);
    p.beside = made();
    List<Bag.Item> use = p.use();
    meta.putAll(p.meta);
    if (format.isEmpty()) format = p.label(b);
    if (p.nested) {
      for (Bag.Item i : use) {
        try {
          if (b.apart) inner(i, depth);
          else b.walk((x, in) -> {
            if (x == i) stream(in, x.name, depth + 1);
          });
        } catch (RomException e) {  // 旁边可能还有别的包：Magisk、运营商的那份
          if (e.kind != RomException.Kind.NOT_ROM) throw e;
        }
        if (!p.every && made()) return;
      }
      if (!made()) throw RomPackage.notRom();
      return;
    }
    long need = 0;
    for (Bag.Item i : use) need += Math.max(0, i.size);
    room.need(need);
    if (!b.apart) {
      java.util.Set<Bag.Item> want = Collections.newSetFromMap(new java.util.IdentityHashMap<>());
      want.addAll(use);
      b.walk((i, in) -> {
        if (want.contains(i)) item(i, in, depth + 1);
      });
      return;
    }
    List<Job> jobs = new ArrayList<>();
    if (p.payload != null) {
      jobs.add(() -> inner(p.payload, depth));
    } else {
      pieces(jobs, "super", p.supers, p.places(p.supers));
      for (Map.Entry<String, List<Bag.Item>> e : p.images.entrySet()) if (RomName.wanted(e.getKey())) pieces(jobs, e.getKey(), e.getValue(), null);
      for (Map.Entry<String, List<Bag.Item>> e : p.odd.entrySet()) {
        if (!RomName.wanted(e.getKey()) || !holdsFiles(e.getValue().get(0), guard)) continue;
        pieces(jobs, e.getKey(), e.getValue(), null);
      }
      if (p.ops != null) ops = RomPick.text(p.ops, MAX_LIST);
      for (Map.Entry<String, Bag.Item> e : p.dats.entrySet()) {
        String n = e.getKey();
        if (!RomName.wanted(n) || p.images.containsKey(n)) continue;
        NewDat d = new NewDat(list(p, n), guard);  // 增量的、坏的，写之前就要知道
        jobs.add(() -> {
          try (InputStream in = dat(e.getValue().open(), e.getValue().name)) {
            dat(n, d, in);
          }
        });
      }
    }
    pool(jobs);
  }

  private void inner(Bag.Item i, int depth) throws IOException {
    if (i.src != null) src(i.src, i.name, depth + 1);
    else try (InputStream in = i.open()) {
      stream(in, i.name, depth + 1);
    }
  }

  private static String list(RomPick p, String part) throws IOException {
    Bag.Item l = p.lists.get(part);
    if (l == null) throw RomException.broken("没有 " + part + ".transfer.list");
    return RomPick.text(l, MAX_LIST);
  }

  /** 稀疏的几份各写各的位置，可以同时做；不稀疏的一份接一份 */
  private void pieces(List<Job> jobs, String part, List<Bag.Item> l, long[] at) throws IOException {
    if (l.isEmpty()) return;
    boolean apart = at != null || sparse(l.get(0));
    List<Job> one = new ArrayList<>();
    for (int i = 0; i < l.size(); i++) {
      Bag.Item x = l.get(i);
      long base = at == null ? -1 : at[i];
      (apart ? jobs : one).add(() -> {
        try (InputStream in = x.open()) {
          RomName n = RomName.of(x.name);
          write(part, n.slotB, n.no, in, base);
        }
      });
    }
    if (!apart) jobs.add(() -> {
      for (Job j : one) j.run();
    });
  }

  private static byte[] peek(Bag.Item i, Guard g) throws IOException {
    try (InputStream in = i.open()) {
      return Unpack.peek(peel(in, g));
    }
  }

  private boolean sparse(Bag.Item i) throws IOException {
    byte[] h = peek(i, guard);
    return h.length >= 28 && Src.le32(h, 0) == SparseSrc.MAGIC;
  }

  /** 名字不认识的：压缩着也先看开头，不是文件系统的（固件、图标）就不解。开头就坏了的也不要 */
  static boolean holdsFiles(Bag.Item i, Guard g) throws IOException {
    try {
      return !Unpack.fs(Unpack.head(peek(i, g))).isEmpty();
    } catch (RomException e) {
      if (e.stops()) throw e;
      return false;
    }
  }

  /** 把外面的几层压缩都去掉 */
  private static BufferedInputStream peel(InputStream in, Guard guard) throws IOException {
    BufferedInputStream b = Unpack.buffer(in);
    for (int i = 0; i < 3; i++) {
      Unpack.Kind k = Unpack.kind(Unpack.peek(b));
      if (k == Unpack.Kind.NONE) break;
      b = Unpack.buffer(Unpack.open(k, b, guard));
    }
    return b;
  }

  private void pool(List<Job> jobs) throws IOException {
    AtomicInteger next = new AtomicInteger();
    Throwable[] bad = new Throwable[1];
    Runnable work = () -> {
      try {
        if (onThread != null) onThread.run();
        for (int i; (i = next.getAndIncrement()) < jobs.size(); ) {
          synchronized (bad) {
            if (bad[0] != null) return;
          }
          jobs.get(i).run();
        }
      } catch (Throwable e) {  // 也接 OutOfMemoryError
        synchronized (bad) {
          if (bad[0] == null) bad[0] = e;
        }
      }
    };
    RomExtract.together(Math.min(threads, jobs.size()), "rom-stage-", work, guard);
    if (bad[0] instanceof IOException) throw (IOException) bad[0];
    if (bad[0] instanceof Error) throw (Error) bad[0];
    if (bad[0] != null) throw (RuntimeException) bad[0];
  }

  // ---- 一项 ----

  /** 顺着读的包里的一项（tar、7z）：前后还有什么不知道，来一个处理一个 */
  private void item(Bag.Item i, InputStream in, int depth) throws IOException {
    RomName n = RomName.of(i.name);
    switch (n.kind) {
      case ARCHIVE:
        if (!n.likely && i.size < RomPick.INNER_MIN) break;
        // 下面一样
      case PAYLOAD:
      case AP:
      case CSC:
        try {
          stream(in, i.name, depth);
        } catch (RomException e) {
          if (e.kind != RomException.Kind.NOT_ROM) throw e;
        }
        break;
      case SUPER:
        if (!RomName.base(i.name).startsWith("super_empty")) write("super", false, n.no, in, -1);
        break;
      case IMAGE:
        if (i.size == 0 || !RomName.wanted(n.part)) break;
        BufferedInputStream b = peel(in, guard);
        boolean more = n.no >= 0 && RomKnow.isFilePart(n.part);  // 拆开的，后面几份的开头不是文件系统
        byte[] h = Unpack.head(Unpack.peek(b));
        if (more || !Unpack.fs(h).isEmpty() || Unpack.isSuper(h) || Unpack.isGpt(h)) write(n.part, n.slotB, n.no, b, -1);
        break;
      case DAT:
        if (!RomName.wanted(n.part) || dats.containsKey(n.part)) break;
        File f = temp("dat");
        try (InputStream x = dat(in, i.name)) {
          copy(x, f);
        }
        dats.put(n.part, f);
        break;
      case LIST:
        lists.put(n.part, RomPick.text(in, MAX_LIST, i.name));
        break;
      case OPS:
        ops = RomPick.text(in, MAX_LIST, i.name);
        break;
      case LOCKED:
        locked = true;
        break;
      default:
        if (i.name.endsWith("META-INF/com/android/metadata")) RomPick.meta(RomPick.text(in, 1 << 16, i.name), meta);
    }
  }

  private InputStream dat(InputStream in, String name) throws IOException {
    return RomName.of(name).br ? Unpack.brotli(in) : peel(in, guard);
  }

  /** 这一份要写到哪里；已经有了、不用再写的是 null */
  private synchronized Target claim(String part, boolean slotB, int no) throws IOException {
    Target t = targets.get(part);
    if (t != null && t.slotB != slotB) {
      if (slotB) return null;
      t.f.close();  // 先看到的是 B：换成 A
      t.tmp.delete();
      t = null;
    }
    if (t == null) targets.put(part, t = new Target(part, slotB));
    else if (no < 0 || t.whole || t.got.contains(no)) return null;
    if (no < 0) t.whole = true;
    else t.got.add(no);
    return t;
  }

  /** @param base 不稀疏的从哪里开始写；-1 是接在前面那份的后面 */
  private void write(String part, boolean slotB, int no, InputStream in, long base) throws IOException {
    BufferedInputStream b = peel(in, guard);
    byte[] h = Unpack.peek(b), x0 = Unpack.head(h);
    if (no < 0 && (Unpack.isSuper(x0) || Unpack.isGpt(x0))) part = "super";  // 名字是 system.img，里面却是整块磁盘（模拟器镜像）
    Target t = claim(part, slotB, no);
    if (t == null) return;
    what = part;
    try {
      fill(t, no, b, h, base);
    } catch (RomException e) {
      if (e.stops() || RomKnow.isFilePart(part) || part.equals("super")) throw e;
      t.bad = e;  // 有没有别的能用，全读完才知道
    }
  }

  private void fill(Target t, int no, BufferedInputStream b, byte[] h, long base) throws IOException {
    if (h.length >= 28 && Src.le32(h, 0) == SparseSrc.MAGIC) {
      sparse(b, t);
    } else {
      if (base < 0 && no >= 0 && t.got.size() > 1 && no != t.got.get(t.got.size() - 2) + 1)
        throw RomException.unsupported("镜像拆成的几份不是按顺序放的，请先解压");
      long pos = base < 0 ? t.end : base;
      byte[] x = new byte[CHUNK];
      for (int n; (n = Unpack.full(b, x, 0, x.length)) > 0; pos += n) t.put(pos, x, 0, n);
      synchronized (t) {
        t.end = Math.max(t.end, pos);
      }
      t.grow(pos);
    }
    Unpack.drain(b, guard);
  }

  /** 顺着读的稀疏镜像，{@link SparseSrc} 是随机读的那份 */
  private void sparse(InputStream in, Target t) throws IOException {
    byte[] h = new byte[28], x = new byte[CHUNK];
    Unpack.must(in, h, 0, 28);
    int fh = Src.le16(h, 8), ch = Src.le16(h, 10);
    long blk = Src.u32(h, 12), blocks = Src.u32(h, 16), chunks = Src.u32(h, 20), b = 0;
    if (Src.le16(h, 4) != 1 || fh < 28 || ch < 12 || ch > 4096 || blk == 0 || blk % 4 != 0 || blk > 1 << 20) throw RomException.broken("稀疏镜像的文件头");
    t.grow(blk * blocks);
    Unpack.skip(in, fh - 28);
    long from = 0, to = 0;  // 连着的一段，攒到一起再记
    for (long c = 0; c < chunks; c++) {
      if ((c & 255) == 0) guard.tick();
      Unpack.must(in, x, 0, ch);
      int type = Src.le16(x, 0);
      long cnt = Src.u32(x, 4), data = Src.u32(x, 8) - ch, pos = b * blk, end = (b + cnt) * blk;
      if (data < 0) throw RomException.broken("稀疏镜像的段长度");
      if (type == 0xcac4) {
        Unpack.skip(in, data);
        continue;
      }
      if (cnt > blocks - b) throw RomException.broken("稀疏镜像的段超出了总大小");
      if (type == 0xcac1 || type == 0xcac2) {
        if (pos != to) {
          t.take(from, to);
          from = pos;
        }
        to = end;
      }
      if (type == 0xcac1) {
        if (data != cnt * blk) throw RomException.broken("稀疏镜像的段长度");
        while (pos < end) {
          int n = (int) Math.min(x.length, end - pos);
          Unpack.must(in, x, 0, n);
          t.put(pos, x, 0, n);
          pos += n;
        }
      } else if (type == 0xcac2) {
        if (data != 4) throw RomException.broken("稀疏镜像的填充段");
        Unpack.must(in, x, 0, 4);
        if (Src.le32(x, 0) != 0) {
          for (int i = 4; i < x.length; i++) x[i] = x[i - 4];
          for (; pos < end; pos += x.length) t.put(pos, x, 0, (int) Math.min(x.length, end - pos));
        }
      } else if (type != 0xcac3) {
        throw RomException.broken("稀疏镜像里有不认识的段");
      } else {
        Unpack.skip(in, data);
      }
      b += cnt;
    }
    t.take(from, to);
  }

  private void dat(String part, NewDat d, InputStream in) throws IOException {
    Target t = claim(part, false, -1);
    if (t == null) return;
    what = part;
    t.grow(Math.max(d.size, NewDat.resize(ops, part)));
    d.write(in, t::put);
  }

  // ---- 收尾：一个分区一个 .img ----

  private void finish() throws IOException {
    for (Map.Entry<String, File> e : dats.entrySet()) {
      String l = lists.get(e.getKey());
      if (l == null) throw RomException.broken("没有 " + e.getKey() + ".transfer.list");
      try (InputStream in = new FileInputStream(e.getValue())) {
        dat(e.getKey(), new NewDat(l, guard), new BufferedInputStream(in, CHUNK));
      }
      e.getValue().delete();
    }
    Target sup = targets.remove("super");
    for (Target t : targets.values()) {
      try {
        if (t.bad != null) throw t.bad;
        whole(t);
      } catch (RomException e) {
        if (!beside(t.part, sup)) throw e;
        t.f.close();
        t.tmp.delete();
        continue;
      }
      t.f.setLength(t.size);
      t.ch.force(true);
      t.f.close();
      name(t.tmp, t.part);
    }
    targets.clear();
    if (sup == null) return;
    try (RandomAccessFile f = sup.f) {
      whole(sup);
      f.setLength(sup.size);
      split(sup);
    }
    sup.tmp.delete();
  }

  /** 名字不认识、旁边又有系统的：它坏了不耽误系统 */
  private boolean beside(String part, Target sup) {
    return !RomKnow.isFilePart(part) && !part.equals("super") && !part.equals("image") && (sup != null || targets.containsKey("system"));
  }

  /** 少了一份的：编号要从 0 或者 1 开始，一个不缺 */
  private static void whole(Target t) throws IOException {
    RomPick.numbers(t.part, t.got);
  }

  private void name(File f, String part) throws IOException {
    File to = new File(dir, part + ".img");
    to.delete();
    if (!f.renameTo(to)) throw new IOException("改不了临时文件的名字");
  }

  /** 从后往前搬，搬走一段就把尾巴截掉：同时占的地方只多出一段 */
  private void split(Target sup) throws IOException {
    Src s = Src.file(sup.ch, guard);
    boolean disk = SuperImg.isGpt(s);
    if (disk) {
      s = SuperImg.gpt(s).get("super");
      if (s == null) throw RomPackage.notRom();
    } else if (!SuperImg.is(s)) {
      throw RomException.broken("super 的元数据");
    }
    Map<String, Src> m = RomPackage.active(SuperImg.parts(s, guard));
    List<FileChannel> open = new ArrayList<>();
    List<long[]> jobs = new ArrayList<>();  // 第几个分区、写到哪里、从 super 的哪里、多长
    List<File> tmp = new ArrayList<>();
    List<String> names = new ArrayList<>();
    try {
      for (Map.Entry<String, Src> e : m.entrySet()) {
        if (!RomName.wanted(e.getKey())) continue;
        Src.Pieces p = (Src.Pieces) e.getValue();
        if (p.size() > MAX_IMAGE) throw RomException.big("镜像太大");
        File f = temp("part");
        @SuppressWarnings("resource")
        RandomAccessFile r = new RandomAccessFile(f, "rw");
        open.add(r.getChannel());
        r.setLength(p.size());
        int no = tmp.size();
        p.each((to, from, len) -> {
          for (long i = 0; i < len; i += ASK) jobs.add(new long[] {no, to + i, from + i, Math.min(ASK, len - i)});
        });
        tmp.add(f);
        names.add(e.getKey());
        if (jobs.size() > 1 << 20) throw RomException.big("super 分的段太多，不检查");
      }
      Collections.sort(jobs, (a, b) -> Long.compare(a[2], b[2]));
      long[] end = new long[jobs.size() + 1];  // 前 i 段用到 super 的哪里。几个分区可以指着同样的地方
      long sum = 0;
      for (int i = 0; i < jobs.size(); i++) {
        end[i + 1] = Math.max(end[i], jobs.get(i)[2] + jobs.get(i)[3]);
        sum += jobs.get(i)[3];
      }
      all += sum / 4;  // 搬比解压快得多
      byte[] b = new byte[CHUNK];
      for (int i = jobs.size() - 1; i >= 0; i--) {
        long[] j = jobs.get(i);
        what = names.get((int) j[0]);
        room.need(0);
        for (long k = 0; k < j[3]; k += b.length) {
          int n = (int) Math.min(b.length, j[3] - k);
          s.read(j[2] + k, b, 0, n);
          RomExtract.put(open.get((int) j[0]), j[1] + k, b, 0, n);
          step(n / 4);
        }
        if (!disk) sup.f.setLength(Math.min(sup.size, end[i]));
      }
      for (FileChannel c : open) c.force(true);
    } finally {
      for (FileChannel c : open) c.close();
    }
    for (int i = 0; i < tmp.size(); i++) name(tmp.get(i), names.get(i));
  }
}
