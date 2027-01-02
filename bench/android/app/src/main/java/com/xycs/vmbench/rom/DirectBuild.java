package com.xycs.vmbench.rom;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.CRC32;

/**
 * 做「系统文件直接映射」的仓库（{@link DirectStore}）：从一台虚拟机要挂的几个只读镜像里挑文件（{@link DirectPick}），解开、对齐、
 * 写成一个大文件。先写临时文件，写完从头读一遍核对，最后才写头和改名；半路断电、取消、出错，留下的都不会被当成仓库。
 */
public final class DirectBuild {
  /** 一块只读的盘：名字和内核参数 vm.disks 里的一样 */
  public static final class Disk {
    public final String name;
    public final File file;

    public Disk(String name, File file) {
      this.name = name;
      this.file = file;
    }
  }

  /** 做到哪了（字节）。写和核对各算一遍 */
  public interface Progress {
    void at(long done, long total);
  }

  /** 要这么多字节，放不放得下。每解一个压缩过的 APEX 之前问一次，挑好了、还没开始写时再问一次 */
  public interface Space {
    boolean ok(long bytes);
  }

  public static final class NoSpace extends IOException {
    NoSpace(long need) {
      super("存储余量不够，要 " + (need >> 20) + " MB");
    }
  }

  public static final long LIMIT = 1536L << 20;
  private static final int CHUNK = 1 << 20, DEPTH = 40, MAX_WALK = 400_000;
  /** 每写这么多就落一次盘，免得攒出一大堆没写完的页，把别的应用挤卡 */
  private static final long SYNC = 128L << 20;
  /** 压缩过的 APEX 解出来的临时文件，一次最多一共这么多 */
  long tempLimit = 2L << 30;

  /** 一个文件系统在哪：一块盘，或者某个文件里的一段 */
  private static final class Where {
    int disk;
    /** 放在 parent 的哪个文件里、从哪开始、多长；parent 是 null 就是整个 disk 或 temp */
    Where parent;
    long ino, off, len;
    /** 压缩过的 APEX 先解到这里 */
    File temp;
    String name;
    final List<Pick> picks = new ArrayList<>();
    DirectStore.Img img;
    int index = -1;

    boolean apex() {
      return parent != null || temp != null;
    }
  }

  private static final class Pick {
    Where in;
    long ino, size, at;
    int tier, inodeCrc;
    String path;
    byte[] sha;
    /** 内容和它一样，共用它的数据 */
    Pick same;
    boolean bad;
  }

  /** 一个线程自己的一套读法：{@link ErofsFs} 和 {@link Cache} 不能几个线程一起用 */
  private final class Reader implements Closeable {
    private final Cache cache = new Cache(16 << 20);
    private final List<RandomAccessFile> open = new ArrayList<>();
    private final Map<Where, RomFs> fs = new HashMap<>();
    private final Map<File, Src> files = new HashMap<>();

    Src file(File f) throws IOException {
      Src s = files.get(f);
      if (s == null) {
        RandomAccessFile r = new RandomAccessFile(f, "r");
        open.add(r);
        files.put(f, s = Src.file(r.getChannel(), guard));
      }
      return s;
    }

    Src raw(Where w) throws IOException {
      if (w.parent == null) {
        Src s = file(w.temp != null ? w.temp : disks.get(w.disk).file);
        return w.temp != null ? s.slice(w.off, w.len) : s;
      }
      RomFs p = fs(w.parent);
      return p.data(p.node(w.ino)).slice(w.off, w.len);
    }

    RomFs fs(Where w) throws IOException {
      RomFs f = fs.get(w);
      if (f == null) {
        f = RomFs.open(raw(w), cache, guard);
        if (f == null) throw RomException.unsupported("「" + w.name + "」不是认得的文件系统");
        fs.put(w, f);
      }
      return f;
    }

    @Override
    public void close() throws IOException {
      for (RandomAccessFile r : open) r.close();
    }
  }

  private final Guard guard;
  private final List<Disk> disks;
  private final File dir;
  private final long limit;
  private final int threads;
  private final Runnable onThread;
  private final List<Where> places = new ArrayList<>();
  private final List<Pick> picks = new ArrayList<>();
  /** 读不了、没放进去的，写日志用 */
  private final List<String> skipped = Collections.synchronizedList(new ArrayList<>());
  private long candidates, candidateBytes, unpacked;
  private Space space;

  /**
   * @param dir 仓库放哪（{@link DirectStore#FILE}）
   * @param limit 数据区最多多大
   * @param onThread 每个干活的线程开头先跑它（调优先级），可以是 null
   */
  public DirectBuild(List<Disk> disks, File dir, long limit, int threads, long timeMs, Runnable onThread) {
    this.disks = disks;
    this.dir = dir;
    this.limit = Math.min(limit, DirectStore.MAX_DATA);
    this.threads = Math.max(1, threads);
    this.onThread = onThread;
    guard = new Guard(timeMs);
  }

  public void cancel() {
    guard.cancel();
  }

  /** 是取消了，不是坏了 */
  public static boolean cancelled(Throwable e) {
    return e instanceof RomException && ((RomException) e).kind == RomException.Kind.CANCELLED;
  }

  /** 挑的结果、没放进去的，写日志用 */
  public String note() {
    synchronized (skipped) {
      return "合适的有 " + candidates + " 个 " + (candidateBytes >> 20) + " MB" + (skipped.isEmpty() ? "" : "；读不了、没放进去的 " + skipped.size() + " 处：" + String.join("、", skipped.subList(0, Math.min(5, skipped.size()))));
    }
  }

  /** 做一份，换掉旧的。出错时旧的还在，临时文件已经删了 */
  public DirectStore build(Space space, Progress p) throws IOException {
    this.space = space;
    DirectStore.deleteTemp(dir);
    File tmp = new File(dir, DirectStore.TMP);
    try {
      List<String> stamps = stamps();
      try (Reader r = new Reader()) {
        find(r);
        choose();
        share(r);
      }
      if (picks.isEmpty()) throw RomException.unsupported("镜像里没有能放的文件");
      return write(tmp, stamps, p);
    } finally {
      DirectStore.deleteTemp(dir);
    }
  }

  private List<String> stamps() throws IOException {
    List<String> l = new ArrayList<>();
    for (Disk d : disks) l.add(DirectStore.stamp(d.file));
    return l;
  }

  // ---- 挑 ----

  private void find(Reader r) throws IOException {
    for (int i = 0; i < disks.size(); i++) {
      Where w = new Where();
      w.disk = i;
      w.name = disks.get(i).name;
      try {
        List<Pick> apex = new ArrayList<>();
        add(r, w, apex);
        for (Pick a : apex) apex(r, w, a);
      } catch (RomException e) {
        skip(w.name, e);
      }
    }
  }

  private void skip(String what, RomException e) throws RomException {
    if (e.kind == RomException.Kind.CANCELLED || e.kind == RomException.Kind.TIMEOUT) throw e;
    skipped.add(what + "（" + e.getMessage() + "）");
  }

  /** 把一个文件系统里合适的文件记下来，里面的 APEX 放进 apex */
  private void add(Reader r, Where w, List<Pick> apex) throws IOException {
    RomFs fs = r.fs(w);
    if (fs.type().equals("f2fs")) throw RomException.unsupported("是 F2FS，现在不会读");  // 内核那一半只认 ext4、erofs
    if (fs.fsBytes() <= 0 || fs.fsBytes() > r.raw(w).size()) throw RomException.broken("文件系统的大小");
    DirectStore.Img m = new DirectStore.Img();
    m.type = fs.type().equals("erofs") ? DirectStore.EROFS : DirectStore.EXT4;
    m.id = RomExtract.sha256(r.raw(w).bytes(0, 4096));
    m.fsSize = fs.fsBytes();
    m.name = w.name;
    if (!w.apex()) m.flags = DirectStore.STRONG;
    else if (w.parent != null) m.flags = DirectStore.IN_FILE;
    w.img = m;
    walk(fs, fs.rootIno(), "", 0, w, apex, new HashSet<>());
    places.add(w);
  }

  private int walked, temps;

  private void room(long need) throws NoSpace {
    if (space != null && !space.ok(need)) throw new NoSpace(need);
  }

  private void walk(RomFs fs, long ino, String at, int depth, Where w, List<Pick> apex, Set<Long> seen) throws IOException {
    if (depth > DEPTH) return;
    for (RomFs.Ent e : fs.list(ino)) {
      guard.tick();
      if (++walked > MAX_WALK) throw RomException.big("镜像里的文件太多");
      RomFs.Node n = fs.node(e.ino);
      String path = at + e.name;
      if (n.dir()) {
        if (seen.add(e.ino)) walk(fs, e.ino, path + "/", depth + 1, w, apex, seen);
        continue;
      }
      if (!n.file()) continue;
      boolean pack = !w.apex() && ("/" + at).endsWith("/apex/") && path.matches(".*\\.(apex|capex)") && n.size > 0;
      int tier = pack ? DirectPick.apex(e.name) : DirectPick.tier(path, n.size, w.apex());
      if (tier == DirectPick.NONE || !seen.add(e.ino)) continue;  // 硬链接只要一份
      // 大小是镜像自己写的，可以写成 2^63：后面要相加、要从头读到尾，先在这里挡掉
      if (n.size > (pack ? DirectStore.MAX_DATA : limit)) {
        skipped.add(w.name + " 的 " + path + "（太大，" + (n.size >> 20) + " MB）");
        continue;
      }
      Pick p = new Pick();
      p.in = w;
      p.ino = e.ino;
      p.size = n.size;
      p.path = path;
      p.tier = tier;
      if (pack) {
        apex.add(p);
        continue;
      }
      p.inodeCrc = fs.inodeCrc(n);
      picks.add(p);
    }
  }

  /** APEX 是个 zip，里面有一个 4 KB 对齐、没压缩的小镜像。压缩过的 APEX（CAPEX）外面还套一层，开机时解到 /data，内容一样 */
  private void apex(Reader r, Where parent, Pick a) throws IOException {
    String file = a.path.substring(a.path.lastIndexOf('/') + 1);
    int from = picks.size();
    Where w = new Where();
    w.disk = parent.disk;
    w.name = "apex:" + DirectPick.apexName(file);
    try {
      RomFs fs = r.fs(parent);
      Src s = fs.data(fs.node(a.ino));
      RomZip z = new RomZip(s, guard);
      RomZip.Entry o = z.entries.get("original_apex");
      if (o == null) {
        w.parent = parent;
        w.ino = a.ino;
      } else {
        if (o.size <= 0) throw RomException.broken("压缩的 APEX");
        if (o.size > DirectStore.MAX_DATA / 4 || o.size > tempLimit - unpacked) throw RomException.big("压缩的 APEX 太大");
        // 解出来的要留到最后才删，那时仓库也写好了：现在就按两样都在算，别占掉几百 MB 才说不够
        long known = 0;
        for (Pick p : picks) known += round(p.size);
        room(o.size + Math.min(known, limit));
        unpacked += o.size;
        w.temp = new File(dir, DirectStore.TMP + "." + temps++);
        try (InputStream i = z.stream(o)) {
          copy(i, w.temp, o.size);
        }
        s = r.file(w.temp);
        z = new RomZip(s, guard);
      }
      RomZip.Entry e = z.entries.get("apex_payload.img");
      if (e == null) throw RomException.broken("APEX 里没有 payload");
      if (!e.stored() || e.packed != e.size) throw RomException.unsupported("payload 是压缩的");
      w.off = z.offset(e);
      w.len = e.size;
      if (w.off % 4096 != 0) throw RomException.unsupported("payload 没有对齐");
      add(r, w, null);
      for (Pick p : picks.subList(from, picks.size())) p.tier = Math.max(p.tier, a.tier);
    } catch (RomException x) {
      picks.subList(from, picks.size()).clear();
      skip(w.name, x);
    }
  }

  void copy(InputStream i, File to, long size) throws IOException {
    byte[] b = new byte[CHUNK];
    long n = 0;
    try (java.io.FileOutputStream o = new java.io.FileOutputStream(to)) {
      for (int k; (k = i.read(b)) > 0; ) {
        guard.tick();
        if ((n += k) > size) throw RomException.broken("压缩的 APEX");
        o.write(b, 0, k);
      }
    } catch (java.util.zip.ZipException | java.io.EOFException e) {  // 截断的只跳过这一个，别的照做
      throw RomException.broken("压缩的 APEX");
    }
    if (n != size) throw RomException.broken("压缩的 APEX");
  }

  private static long round(long size) {
    return DirectStore.pagesOf(size) * DirectStore.PAGE;
  }

  /** 一等一等放，同一等里小的先放，放不下的跳过 */
  private void choose() {
    twins();
    candidates = picks.size();
    for (Pick p : picks) candidateBytes += p.size;
    picks.sort((a, b) -> a.tier != b.tier ? Integer.compare(a.tier, b.tier) : a.size != b.size ? Long.compare(a.size, b.size) : a.path.compareTo(b.path));
    List<Pick> in = new ArrayList<>();
    long used = 0;
    for (Pick p : picks) {
      long n = round(p.size) + align(p.size) - DirectStore.PAGE;  // 对齐最多浪费这么多
      if (n > limit - used || in.size() >= DirectStore.MAX_FILES) continue;
      used += n;
      in.add(p);
    }
    picks.clear();
    picks.addAll(in);
  }

  /** 开头一样大小也一样的两个镜像，内核分不清谁是谁：两个都不要。镜像太多也砍掉后面的 */
  private void twins() {
    Map<String, Integer> n = new HashMap<>();
    for (Where w : places) n.merge(key(w), 1, Integer::sum);
    Set<Where> used = new HashSet<>(), keep = new HashSet<>();
    for (Pick p : picks) used.add(p.in);
    for (Where w : places) {
      if (!used.contains(w)) continue;
      if (n.get(key(w)) > 1) skipped.add(w.name + "（和另一个镜像的开头一模一样，分不清）");
      else if (keep.size() < DirectStore.MAX_IMAGES) keep.add(w);
    }
    picks.removeIf(p -> !keep.contains(p.in));
  }

  private static String key(Where w) {
    return w.img.type + " " + RomExtract.hex(w.img.id) + " " + w.img.fsSize;
  }

  /** 一样大的才可能一样：先把它们的 SHA-256 算出来，内容一样的共用一份 */
  private void share(Reader r) throws IOException {
    Map<Long, List<Pick>> by = new HashMap<>();
    for (Pick p : picks) by.computeIfAbsent(p.size, k -> new ArrayList<>()).add(p);
    byte[] buf = new byte[CHUNK];
    for (List<Pick> l : by.values()) {
      if (l.size() < 2) continue;
      Map<String, Pick> seen = new HashMap<>();
      for (Pick p : l) {
        MessageDigest d = RomExtract.digest();
        try {
          RomFs fs = r.fs(p.in);
          Src s = fs.data(fs.node(p.ino));
          for (long at = 0; at < p.size; ) {
            guard.tick();
            int n = (int) Math.min(buf.length, p.size - at);
            s.read(at, buf, 0, n);
            d.update(buf, 0, n);
            at += n;
          }
        } catch (RomException e) {
          bad(p, e);
          continue;
        }
        p.same = seen.putIfAbsent(RomExtract.hex(d.digest()), p);
      }
    }
    picks.removeIf(p -> p.bad);
  }

  private void bad(Pick p, RomException e) throws RomException {
    skip(p.in.name + " 的 " + p.path, e);
    p.bad = true;
  }

  /** 大文件对齐得大一点，手机内核能用大页块 */
  private static int align(long size) {
    return size >= 1 << 20 ? 1 << 16 : size >= 1 << 18 ? 1 << 14 : 1 << 12;
  }

  // ---- 写 ----

  private DirectStore write(File tmp, List<String> stamps, Progress p) throws IOException {
    // 同一等里大的在前：对齐要的空隙少
    List<Pick> own = new ArrayList<>();
    for (Pick x : picks) if (x.same == null) own.add(x);
    own.sort((a, b) -> a.tier != b.tier ? Integer.compare(a.tier, b.tier) : a.size != b.size ? Long.compare(b.size, a.size) : a.path.compareTo(b.path));
    long at = 0;
    for (Pick x : own) {
      x.at = (at + align(x.size) - 1) / align(x.size) * align(x.size);
      at = x.at + round(x.size);
    }
    int pages = (int) (at / DirectStore.PAGE);
    // 表的大小按最多的算好，写的途中有文件读不了，条数只会变少
    long fileAt = DirectStore.HEAD + Math.min(places.size(), DirectStore.MAX_IMAGES) * (long) DirectStore.IMAGE, crcAt = fileAt + picks.size() * (long) DirectStore.ENTRY;
    long dataAt = (crcAt + pages * 4L + (1 << 16) - 1) >> 16 << 16, total = dataAt + pages * (long) DirectStore.PAGE;
    room(total);
    long work = 0;
    for (Pick x : own) {
      x.at += dataAt;
      work += 2 * x.size;
    }
    int[] crcs = new int[pages];
    Arrays.fill(crcs, DirectStore.ZERO_CRC);
    try (RandomAccessFile f = new RandomAccessFile(tmp, "rw"); FileChannel ch = f.getChannel()) {
      f.setLength(total);
      AtomicLong done = new AtomicLong(), dirty = new AtomicLong();
      final long all = work;
      each(own, (r, x, buf) -> {
        try {
          fill(r, x, buf, ch, dataAt, crcs, n -> {
            step(done, n, all, p);
            if (dirty.addAndGet(n) > SYNC) {
              dirty.set(0);
              ch.force(false);
            }
          });
        } catch (RomException e) {  // 这一个读不了：当没挑过它，占的地方清成零
          bad(x, e);
          Arrays.fill(buf, (byte) 0);
          for (long q = 0; q < round(x.size); q += CHUNK) put(ch, x.at + q, buf, (int) Math.min(CHUNK, round(x.size) - q));
          Arrays.fill(crcs, (int) ((x.at - dataAt) / DirectStore.PAGE), (int) ((x.at - dataAt + round(x.size)) / DirectStore.PAGE), DirectStore.ZERO_CRC);
        }
      });
      own.removeIf(x -> x.bad);
      picks.removeIf(x -> x.bad || x.same != null && x.same.bad);
      if (picks.isEmpty()) throw RomException.unsupported("镜像里没有能放的文件");
      ch.force(true);
      each(own, (r, x, buf) -> {
        DirectStore.Ent e = new DirectStore.Ent();
        e.at = x.at;
        e.size = x.size;
        e.sha = x.sha;
        DirectStore.verify(ch, dataAt, crcAt, crcs, e, buf, guard);
        step(done, x.size, all, p);
      });
      byte[] store = new byte[16];
      new SecureRandom().nextBytes(store);
      byte[] head = tables(ch, store, fileAt, crcAt, dataAt, total, crcs);
      ch.force(true);
      put(ch, 0, head, head.length);
      ch.force(true);
      if (!stamps.equals(stamps())) throw new IOException("做的时候镜像文件变了");
      guard.tick();
      Files.write(new File(dir, DirectStore.TMP + ".txt").toPath(), DirectStore.facts(RomExtract.hex(store), disks, stamps).getBytes(StandardCharsets.UTF_8));
      try (RandomAccessFile t = new RandomAccessFile(new File(dir, DirectStore.TMP + ".txt"), "rw")) {
        t.getFD().sync();
      }
    }
    DirectStore.open(tmp);
    tmp.setReadOnly();
    // 说明里写着仓库的编号，两次改名之间断电，编号对不上，就当没有
    Files.move(tmp.toPath(), new File(dir, DirectStore.FILE).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    Files.move(new File(dir, DirectStore.TMP + ".txt").toPath(), new File(dir, DirectStore.FACTS).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    return DirectStore.open(new File(dir, DirectStore.FILE));
  }

  private static void step(AtomicLong done, long n, long all, Progress p) {
    long now = done.addAndGet(n);
    if (p != null) p.at(Math.min(now, all), all);
  }

  private interface Work {
    void run(Reader r, Pick x, byte[] buf) throws IOException;
  }

  private interface Wrote {
    void add(long n) throws IOException;
  }

  private static void fill(Reader r, Pick x, byte[] buf, FileChannel ch, long dataAt, int[] crcs, Wrote w) throws IOException {
    RomFs fs = r.fs(x.in);
    Src s = fs.data(fs.node(x.ino));
    if (s.size() != x.size) throw RomException.broken("文件大小");
    MessageDigest d = RomExtract.digest();
    int page = (int) ((x.at - dataAt) / DirectStore.PAGE);
    CRC32 c = new CRC32();
    for (long at = 0; at < x.size; ) {
      int n = (int) Math.min(buf.length, x.size - at), whole = (int) round(n);
      s.read(at, buf, 0, n);
      Arrays.fill(buf, n, whole, (byte) 0);
      d.update(buf, 0, n);
      for (int i = 0; i < whole; i += DirectStore.PAGE) {
        c.reset();
        c.update(buf, i, DirectStore.PAGE);
        crcs[page++] = (int) c.getValue();
      }
      put(ch, x.at + at, buf, whole);
      at += n;
      w.add(n);
    }
    x.sha = d.digest();
  }

  private static void put(FileChannel ch, long at, byte[] b, int len) throws IOException {
    ByteBuffer x = ByteBuffer.wrap(b, 0, len);
    while (x.hasRemaining()) at += ch.write(x, at);
  }

  /** 几个线程分着做，大的先做。有一个出错，别的做完手上这个就停 */
  private void each(List<Pick> l, Work work) throws IOException {
    List<Pick> todo = new ArrayList<>(l);
    todo.sort((a, b) -> Long.compare(b.size, a.size));
    AtomicInteger next = new AtomicInteger();
    Throwable[] bad = new Throwable[1];
    Runnable run = () -> {
      try (Reader r = new Reader()) {
        if (onThread != null) onThread.run();
        byte[] buf = new byte[CHUNK];
        for (int k; (k = next.getAndIncrement()) < todo.size(); ) {
          synchronized (bad) {
            if (bad[0] != null) return;
          }
          guard.tick();
          work.run(r, todo.get(k), buf);
        }
      } catch (Throwable e) {  // 也接 OutOfMemoryError
        synchronized (bad) {
          if (bad[0] == null) bad[0] = e;
        }
      }
    };
    Thread[] t = new Thread[Math.min(threads, Math.max(1, todo.size()))];
    for (int i = 0; i < t.length; i++) (t[i] = new Thread(run, "direct-" + i)).start();
    boolean stopped = false;
    for (Thread x : t) {
      while (true) {
        try {
          x.join();
          break;
        } catch (InterruptedException e) {  // 等它们停下来再走：文件还开着
          stopped = true;
          guard.cancel();
        }
      }
    }
    if (stopped) Thread.currentThread().interrupt();
    if (bad[0] instanceof IOException) throw (IOException) bad[0];
    if (bad[0] instanceof Error) throw (Error) bad[0];
    if (bad[0] != null) throw (RuntimeException) bad[0];
  }

  /** 写三张表，返回头（最后才写） */
  private byte[] tables(FileChannel ch, byte[] store, long fileAt, long crcAt, long dataAt, long total, int[] crcs) throws IOException {
    for (Pick x : picks) x.in.picks.add(x);
    List<Where> in = new ArrayList<>();
    for (Where w : places) if (!w.picks.isEmpty()) in.add(w);
    for (int i = 0; i < in.size(); i++) in.get(i).index = i;
    byte[] it = new byte[in.size() * DirectStore.IMAGE], ft = new byte[picks.size() * DirectStore.ENTRY], ct = new byte[crcs.length * 4];
    ByteBuffer a = DirectStore.le(it), b = DirectStore.le(ft), c = DirectStore.le(ct);
    int no = 0;
    for (int i = 0; i < in.size(); i++) {
      Where w = in.get(i);
      DirectStore.Img m = w.img;
      int p = i * DirectStore.IMAGE;
      boolean inFile = w.parent != null && w.parent.index >= 0;  // 装着它的镜像一个文件都没挑中，就说不出是第几个
      a.putInt(p, m.type).putInt(p + 4, inFile || w.parent == null ? m.flags : m.flags & ~DirectStore.IN_FILE).putInt(p + 8, no).putInt(p + 12, w.picks.size());
      System.arraycopy(m.id, 0, it, p + 16, 32);
      a.putLong(p + 48, m.fsSize);
      if (inFile) a.putInt(p + 56, w.parent.index).putLong(p + 64, w.ino).putLong(p + 72, w.off);
      byte[] n = m.name.getBytes(StandardCharsets.UTF_8);
      System.arraycopy(n, 0, it, p + 80, Math.min(n.length, DirectStore.NAME));
      w.picks.sort((x, y) -> Long.compare(x.ino, y.ino));
      for (Pick x : w.picks) {
        Pick d = x.same == null ? x : x.same;
        int q = no++ * DirectStore.ENTRY;
        b.putLong(q, x.ino).putLong(q + 8, x.size).putLong(q + 16, d.at).putInt(q + 24, x.inodeCrc);
        System.arraycopy(d.sha, 0, ft, q + 32, 32);
        x.at = d.at;
        x.sha = d.sha;
      }
    }
    for (int i = 0; i < crcs.length; i++) c.putInt(i * 4, crcs[i]);
    put(ch, DirectStore.HEAD, it, it.length);
    put(ch, fileAt, ft, ft.length);
    put(ch, crcAt, ct, ct.length);
    byte[] head = new byte[DirectStore.HEAD];
    ByteBuffer h = DirectStore.le(head);
    h.put(DirectStore.MAGIC);
    h.putInt(8, DirectStore.VERSION).putInt(12, DirectStore.HEAD).putInt(16, DirectStore.PAGE).putInt(20, 0);
    h.putLong(24, total).putInt(32, in.size()).putInt(36, picks.size());
    h.putLong(40, DirectStore.HEAD).putLong(48, fileAt).putLong(56, crcAt).putLong(64, crcs.length).putLong(72, dataAt);
    System.arraycopy(store, 0, head, 80, 16);
    h.putLong(96, System.currentTimeMillis() / 1000);
    h.putInt(104, DirectStore.crc(it, 0, it.length)).putInt(108, DirectStore.crc(ft, 0, ft.length)).putInt(112, DirectStore.crc(ct, 0, ct.length));
    h.putInt(4092, DirectStore.crc(head, 0, 4092));
    return head;
  }

  /** 每个文件一行：镜像下标 ino size data_off sha256 路径。测试和电脑上的工具用 */
  List<String> list() {
    List<String> l = new ArrayList<>();
    for (Where w : places)
      for (Pick x : w.picks) l.add(w.index + " " + x.ino + " " + x.size + " " + x.at + " " + RomExtract.hex(x.sha) + " " + x.path);
    return l;
  }
}
