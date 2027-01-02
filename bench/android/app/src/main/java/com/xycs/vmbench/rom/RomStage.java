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
 * 一层套一层的自己往里找。super 直接拆成一个个分区；开机用不到的（固件、*_dlkm）也留下，放在 {@link #MORE} 里，
 * 它们坏了、放不下都不耽误系统，只在 {@link #lost}、{@link #missed} 里记下来。
 * 里面套着的是能随机读的包（payload.bin、不压缩的 zip）时，只把它拿出来，别的不动。
 * 出错、取消时写了一半的文件留着，由叫的人删整个目录。
 */
public final class RomStage {
  /** 最多用多久 */
  public static final long LIMIT_MS = 4 * 3600_000L;
  /** 一个镜像最大多少。再大的没见过，多半是坏的 */
  private static final long MAX_IMAGE = 1L << 36;
  /** 留着不用的那些：userdata 写着的大小可以和手机一样大，里面几乎是空的 */
  private static final long MAX_REST = 1L << 41;
  /** 系统目录里放「留着、开机不用」的分区的子目录。开机、挂盘只看上一层，不会碰到它们 */
  public static final String MORE = "more";
  /** targets 里这些分区的名字前面加它，不会和要用的混 */
  private static final String REST = "+";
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
  final File dir;
  private final Room room;
  private final Progress progress;
  private final AtomicLong done = new AtomicLong(), written = new AtomicLong();
  private volatile long all;
  private volatile String what = "";

  /** 给人看的格式名、包自己写的说明：解开以后就没有了，查的时候用这里的 */
  String format = "";
  final Map<String, String> meta = new LinkedHashMap<>();

  /** 没留下来的 → 原因 */
  final Map<String, String> lost = new TreeMap<>();
  private final AtomicLong missed = new AtomicLong(), rest = new AtomicLong();
  /** 放进 MORE 里的 → 真占多少字节。userdata 写着一百多 GB，里面几乎是空的，不能看文件多长 */
  final Map<String, Long> kept = new TreeMap<>();
  /** 正在拆三星的 BL、CP：里面的全是固件，有文件系统的（dspso）也不当系统的分区 */
  private boolean aside;
  /** 手机放不下：MORE 里的都不要了，先保系统 */
  private volatile boolean shed;
  /** 拆 super 时写着的、MORE 里的那几个 */
  private final List<FileChannel> moving = new ArrayList<>();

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
    /** 留着不用的，见 {@link #MORE} */
    final boolean extra;
    /** 不是零的内容有多少字节 */
    final AtomicLong data = new AtomicLong();
    long size, end;
    final List<Integer> got = new ArrayList<>();
    /** 几份稀疏镜像各写了哪些地方：从哪里到哪里 */
    private final TreeMap<Long, Long> taken = new TreeMap<>();

    Target(String part, boolean slotB) throws IOException {
      this.part = part;
      this.slotB = slotB;
      extra = part.startsWith(REST);
    }

    long max() {
      return extra ? MAX_REST : MAX_IMAGE;
    }

    void put(long pos, byte[] b, int off, int len) throws IOException {
      if (pos < 0 || pos > max() - len) throw RomException.big("镜像太大");
      guard.tick();
      if (extra && !keeps(len)) return;
      long n = written.addAndGet(len);
      if (n / ASK != (n - len) / ASK) space(0);
      if (extra && shed) return;
      data.addAndGet(RomExtract.put(ch, pos, b, off, len));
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
      if (n < 0 || n > max()) throw RomException.big("镜像太大");
      size = Math.max(size, n);
    }
  }

  /** @param onThread 每个干活的线程开头先跑它（调优先级），可以是 null */
  public RomStage(File dir, int threads, Runnable onThread, Room room, Progress progress) {
    this(new Guard(LIMIT_MS), dir, threads, onThread, room, progress);
  }

  RomStage(Guard g, File dir, int threads, Runnable onThread, Room room, Progress progress) {
    guard = g;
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

  /** 因为放不下没留的分区一共多少字节；0 是都留下了 */
  long missed() {
    return missed.get();
  }

  /** 留在 {@link #MORE} 里的：名字 → 多大 */
  static Map<String, Long> more(File dir) {
    Map<String, Long> m = new TreeMap<>();
    File[] l = new File(dir, MORE).listFiles();
    if (l != null) for (File f : l) if (f.getName().endsWith(".img")) m.put(f.getName().substring(0, f.getName().length() - 4), f.length());
    return m;
  }

  /** 只解这些，全放进 {@link #MORE}。能直接查的包导入时，旁边的镜像走这里。add：又做完了多少字节 */
  void loose(Map<String, List<Bag.Item>> l, RomExtract.Progress add) throws IOException {
    try {
      List<Job> jobs = new ArrayList<>();
      rest(jobs, l, add);
      pool(jobs);
      finish();
    } finally {
      for (Target t : targets.values()) t.f.close();
    }
  }

  // ---- 留着不用的那些 ----

  /** 手机放得下吗。放不下先把留着不用的都丢掉，再问一次 */
  private void space(long n) throws IOException {
    try {
      room.need(n);
    } catch (RomException e) {
      throw e;
    } catch (IOException e) {
      if (!shed && !drops()) throw e;
      room.need(n);
    }
  }

  /** 丢掉这次放进 {@link #MORE} 的。本来就没有的是 false */
  private synchronized boolean drops() throws IOException {
    if (shed) return true;
    boolean any = !moving.isEmpty();
    for (Target t : targets.values()) any |= t.extra;
    for (String n : kept.keySet()) any |= new File(dir, MORE + "/" + n + ".img").delete();
    kept.clear();
    if (!any) return false;
    shed = true;
    missed.addAndGet(rest.getAndSet(0));
    for (Target t : targets.values()) if (t.extra) t.ch.truncate(0);
    for (FileChannel c : moving) c.truncate(0);
    return true;
  }

  /** 又有这么多要留的。已经说了放不下的只记数 */
  private boolean keeps(long len) {
    if (shed) missed.addAndGet(len);
    else rest.addAndGet(len);
    return !shed;
  }

  private void lost(String part, RomException e) {
    synchronized (lost) {
      if (lost.size() < 256) lost.putIfAbsent(part.replace(REST, ""), RomReport.plain(e.getMessage()));
    }
  }

  private void rest(List<Job> jobs, Map<String, List<Bag.Item>> l, RomExtract.Progress add) {
    for (Map.Entry<String, List<Bag.Item>> e : l.entrySet()) {
      String n = spare(e.getKey());
      jobs.add(() -> rest(n, e.getValue(), add));
    }
  }

  /** 还没人用的名字：三星的 AP、BL 里都有 vbmeta，内容不一样 */
  private synchronized String spare(String n) {
    String p = n;
    for (int c = 2; targets.containsKey(REST + p); c++) p = n + "_" + c;
    return p;
  }

  private void rest(String name, List<Bag.Item> l, RomExtract.Progress add) throws IOException {
    for (Bag.Item i : l) try (InputStream in = i.open()) {
      write(REST + name, false, l.size() == 1 ? -1 : RomName.of(i.name).no, in, -1);
      if (add != null) add.add(Math.max(0, i.size));
    } catch (RomException x) {
      if (x.stops()) throw x;
      lost(name, x);
      return;
    }
  }

  /** 顺着读的包里的一项，开机用不到 */
  private void rest(RomName n, InputStream in) throws IOException {
    String k = RomName.spare(n), p = n.no < 0 ? spare(k) : k;
    try {
      write(REST + p, false, n.no, in, -1);
    } catch (RomException x) {  // 开头就解不开的
      if (x.stops()) throw x;
      lost(p, x);
    }
  }

  /** 顺着读的包里没选上的一项：不是重复的就留着 */
  private void side(Bag.Item i, InputStream in, List<Bag.Item> use) throws IOException {
    RomName n = RomName.of(i.name);
    if (i.size == 0 || n.kind != RomName.Kind.IMAGE && n.kind != RomName.Kind.FIRM) return;
    for (Bag.Item u : use) if (u == i || n.kind == RomName.Kind.IMAGE && RomName.of(u.name).part.equals(n.part)) return;
    rest(n, in);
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
      if (aside) throw RomException.broken("tar");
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
        if (at / ASK != (at + n) / ASK) space(0);
        RomExtract.put(ch, at, b, 0, n);
      }
      f.setLength(at);
    }
  }

  private boolean made() {
    boolean any = keep != null || !dats.isEmpty();
    synchronized (this) {
      for (Target t : targets.values()) any |= !t.extra;
    }
    return any;
  }

  private interface Job {
    void run() throws IOException;
  }

  private void bag(Bag b, int depth) throws IOException {
    RomPick p = new RomPick(b, guard);
    p.beside = made();
    if (aside) {
      List<Job> l = new ArrayList<>();
      if (b.apart) rest(l, p.rest(Collections.emptySet(), Collections.emptyList()), null);
      else b.walk((i, in) -> side(i, in, Collections.emptyList()));
      pool(l);
      return;
    }
    List<Bag.Item> use = p.use();
    meta.putAll(p.meta);
    if (format.isEmpty()) format = p.label(b);
    if (p.nested) {
      List<Job> side = new ArrayList<>();
      if (b.apart) rest(side, p.rest(Collections.emptySet(), use), null);
      pool(side);
      for (Bag.Item i : use) {
        if (p.aside(i)) {  // 只能顺着读的，第一遍就一起做了
          if (b.apart) aside(i, () -> inner(i, depth));
          continue;
        }
        try {
          if (b.apart) inner(i, depth);
          else b.walk((x, in) -> {
            if (x == i) stream(in, x.name, depth + 1);
            else if (i == use.get(0) && p.aside(x)) aside(x, () -> stream(in, x.name, depth + 1));
            else if (i == use.get(0)) side(x, in, use);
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
        else side(i, in, use);
      });
      return;
    }
    List<Job> jobs = new ArrayList<>();
    if (p.payload != null) {
      jobs.add(() -> inner(p.payload, depth));
    } else {
      java.util.Set<String> names = new java.util.HashSet<>();
      pieces(jobs, "super", p.supers, p.places(p.supers));
      for (Map.Entry<String, List<Bag.Item>> e : p.images.entrySet()) if (RomName.wanted(e.getKey())) {
        pieces(jobs, e.getKey(), e.getValue(), null);
        names.add(e.getKey());
      }
      for (Map.Entry<String, List<Bag.Item>> e : p.odd.entrySet()) {
        if (!RomName.wanted(e.getKey()) || !holdsFiles(e.getValue().get(0), guard)) continue;
        pieces(jobs, e.getKey(), e.getValue(), null);
        names.add(e.getKey());
      }
      if (p.ops != null) ops = RomPick.text(p.ops, MAX_LIST);
      for (Map.Entry<String, Bag.Item> e : p.dats.entrySet()) {
        String n = e.getKey();
        if (p.images.containsKey(n)) continue;
        names.add(n);
        boolean w = RomName.wanted(n);
        NewDat d;
        try {
          d = new NewDat(list(p, n), guard);  // 增量的、坏的，写之前就要知道
        } catch (RomException x) {
          if (w || x.stops()) throw x;
          lost(n, x);
          continue;
        }
        jobs.add(() -> {
          try (InputStream in = dat(e.getValue().open(), e.getValue().name)) {
            dat(w ? n : REST + n, d, in);
          } catch (RomException x) {
            if (w || x.stops()) throw x;
            lost(n, x);
          }
        });
      }
      Map<String, List<Bag.Item>> side = p.rest(names, Collections.emptyList());
      long more = 0;
      for (List<Bag.Item> l : side.values()) for (Bag.Item i : l) more += Math.max(0, i.size);
      try {
        if (more > 0) room.need(need + more);
        rest(jobs, side, null);
      } catch (RomException e) {
        throw e;
      } catch (IOException e) {  // 一开始就知道放不下
        shed = true;
        missed.addAndGet(more);
      }
    }
    pool(jobs);
  }

  /** 三星的 BL、CP：坏了不耽误系统 */
  private void aside(Bag.Item i, Job j) throws IOException {
    aside = true;
    try {
      j.run();
    } catch (RomException e) {
      if (e.stops()) throw e;
      lost(RomName.tidy(RomName.base(i.name)), e);
    } finally {
      aside = false;
    }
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
    if (aside && n.kind != RomName.Kind.IMAGE && n.kind != RomName.Kind.FIRM) return;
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
      case FIRM:
        if (i.size != 0) rest(n, in);
        break;
      case IMAGE:
        if (i.size == 0) break;
        if (aside || !RomName.wanted(n.part)) {
          rest(n, in);
          break;
        }
        BufferedInputStream b;
        byte[] h;
        try {
          b = peel(in, guard);
          h = Unpack.head(Unpack.peek(b));
        } catch (RomException e) {  // 名字不认识的固件坏了，不耽误系统
          if (e.stops() || RomKnow.isFilePart(n.part)) throw e;
          lost(RomName.tidy(n.part), e);
          break;
        }
        boolean more = n.no >= 0 && RomKnow.isFilePart(n.part);  // 拆开的，后面几份的开头不是文件系统
        if (more || !Unpack.fs(h).isEmpty() || disk(n.part, h)) write(n.part, n.slotB, n.no, b, -1);
        else rest(n, b);
        break;
      case DAT:
        if (!RomName.good(n.part) || dats.containsKey(n.part)) break;
        File f = temp("dat");
        try (InputStream x = dat(in, i.name)) {
          copy(x, f);
        } catch (RomException e) {
          if (e.stops() || RomName.wanted(n.part)) throw e;
          lost(n.part, e);
          f.delete();
          break;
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

  /** 开头是动态分区或者整块磁盘。gpt_main0.bin 只有一张分区表，不是 */
  private static boolean disk(String part, byte[] h) {
    return Unpack.isSuper(h) || Unpack.isGpt(h) && !part.startsWith("gpt");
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
    if (no < 0 && !part.startsWith(REST) && disk(part, x0)) part = "super";  // 名字是 system.img，里面却是整块磁盘（模拟器镜像）
    Target t = claim(part, slotB, no);
    if (t == null) return;
    what = part.replace(REST, "");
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
    String n = what = part.replace(REST, "");
    t.grow(Math.max(d.size, NewDat.resize(ops, n)));
    d.write(in, t::put);
  }

  // ---- 收尾：一个分区一个 .img ----

  private void finish() throws IOException {
    for (Map.Entry<String, File> e : dats.entrySet()) {
      String l = lists.get(e.getKey());
      boolean w = RomName.wanted(e.getKey());
      try (InputStream in = new FileInputStream(e.getValue())) {
        if (l == null) throw RomException.broken("没有 " + e.getKey() + ".transfer.list");
        dat(w ? e.getKey() : REST + e.getKey(), new NewDat(l, guard), new BufferedInputStream(in, CHUNK));
      } catch (RomException x) {
        if (w || x.stops()) throw x;
        lost(e.getKey(), x);
      }
      e.getValue().delete();
    }
    dats.clear();
    Target sup = targets.remove("super");
    for (Target t : targets.values()) {
      try {
        if (t.bad != null) throw t.bad;
        whole(t);
      } catch (RomException e) {
        if (!t.extra && !beside(t.part, sup)) throw e;
        lost(t.part, e);
        t.f.close();
        t.tmp.delete();
        continue;
      }
      if (t.extra && (shed || t.data.get() == 0 || lost.containsKey(t.part.replace(REST, "")))) {  // 全是零的不算
        t.f.close();
        t.tmp.delete();
        continue;
      }
      t.f.setLength(t.size);
      t.ch.force(true);
      t.f.close();
      name(t.tmp, t.part, t.data.get());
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

  private void name(File f, String part, long data) throws IOException {
    File to = new File(part.startsWith(REST) ? new File(dir, MORE) : dir, part.replace(REST, "") + ".img");
    to.getParentFile().mkdirs();
    to.delete();
    if (!f.renameTo(to)) throw new IOException("改不了临时文件的名字");
    if (part.startsWith(REST)) kept.put(part.replace(REST, ""), data);
  }

  /** 从后往前搬，搬走一段就把尾巴截掉：同时占的地方只多出一段 */
  private void split(Target sup) throws IOException {
    Src s = Src.file(sup.ch, guard);
    boolean disk = SuperImg.isGpt(s);
    if (disk) {
      Map<String, Src> g = SuperImg.gpt(s);
      s = g.remove("super");
      if (s == null) throw RomPackage.notRom();
      disk(g);
    } else if (!SuperImg.is(s)) {
      throw RomException.broken("super 的元数据");
    }
    Map<String, Src> in = SuperImg.parts(s, guard), m = new LinkedHashMap<>();
    for (Map.Entry<String, Src> e : RomPackage.active(in).entrySet()) m.put(RomName.wanted(e.getKey()) ? e.getKey() : REST + RomName.tidy(e.getKey()), e.getValue());
    for (Map.Entry<String, Src> e : RomPackage.other(in).entrySet()) m.put(REST + RomName.tidy(e.getKey()), e.getValue());
    List<FileChannel> open = new ArrayList<>();
    List<long[]> jobs = new ArrayList<>();  // 第几个分区、写到哪里、从 super 的哪里、多长
    List<File> tmp = new ArrayList<>();
    List<String> names = new ArrayList<>();
    long[] used;
    try {
      for (Map.Entry<String, Src> e : m.entrySet()) {
        boolean extra = e.getKey().startsWith(REST);
        Src.Pieces p = (Src.Pieces) e.getValue();
        if (extra && p.size() == 0) continue;
        if (p.size() > MAX_IMAGE) throw RomException.big("镜像太大");
        File f = temp("part");
        @SuppressWarnings("resource")
        RandomAccessFile r = new RandomAccessFile(f, "rw");
        open.add(r.getChannel());
        if (extra) synchronized (this) {
          moving.add(r.getChannel());
        }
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
      long[] data = new long[names.size()];
      for (int i = jobs.size() - 1; i >= 0; i--) {
        long[] j = jobs.get(i);
        String n0 = names.get((int) j[0]);
        what = n0.replace(REST, "");
        space(0);
        if (n0.startsWith(REST) && !keeps(j[3])) continue;
        for (long k = 0; k < j[3]; k += b.length) {
          int n = (int) Math.min(b.length, j[3] - k);
          s.read(j[2] + k, b, 0, n);
          data[(int) j[0]] += RomExtract.put(open.get((int) j[0]), j[1] + k, b, 0, n);
          step(n / 4);
        }
        if (!disk) sup.f.setLength(Math.min(sup.size, end[i]));
      }
      for (FileChannel c : open) c.force(true);
      for (int i = 0; i < data.length; i++) if (names.get(i).startsWith(REST) && (shed || data[i] == 0)) tmp.get(i).delete();
      used = data;
    } finally {
      moving.clear();
      for (FileChannel c : open) c.close();
    }
    for (int i = 0; i < tmp.size(); i++) if (tmp.get(i).exists()) name(tmp.get(i), names.get(i), used[i]);
  }

  /** 整块磁盘里 super 旁边的别的分区 */
  private void disk(Map<String, Src> g) throws IOException {
    Map<String, List<Bag.Item>> l = new TreeMap<>();
    for (Map.Entry<String, Src> e : g.entrySet()) if (e.getValue().size() > 0) l.put(RomName.tidy(e.getKey()), Collections.singletonList(new Bag.Item(e.getKey() + ".img", e.getValue().size(), e.getValue().size(), e.getValue())));
    loose(l, null);
  }
}
