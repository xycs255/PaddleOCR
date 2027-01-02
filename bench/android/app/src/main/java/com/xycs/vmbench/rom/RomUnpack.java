package com.xycs.vmbench.rom;

import java.io.File;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 把检查过的包里的分区解到一个目录里，一个分区一个 .img：开机要用的直接放，别的（vendor、odm、*_dlkm、固件）放在
 * {@link RomStage#MORE} 里，只是留着，哪里都不挂、不写。重新打开包，和检查时记下的（{@link RomSlot}）对：
 * 不是同一个包、少了分区、校验不对都停下。出错、取消时写了一半的文件留着，由叫的人删整个目录。
 */
public final class RomUnpack {
  /** 解一个包最多用多久 */
  public static final long LIMIT_MS = 2 * 3600_000L;

  /** 几个线程会同时叫。done、all 是字节，写和核对各算一遍 */
  public interface Progress {
    void at(String part, long done, long all);
  }

  private final Guard guard;
  private final int threads;
  private final Runnable onThread;
  /** 只留开机要用的 */
  public volatile boolean lean;
  /** 留着不用的那些写之前问一次手机还有没有地方 */
  public volatile RomStage.Room room = n -> { };
  /** 每个分区用了多久，给日志看 */
  public final List<String> notes = new ArrayList<>();

  /** @param onThread 每个干活的线程开头先跑它（调优先级），可以是 null */
  public RomUnpack(int threads, Runnable onThread) {
    guard = new Guard(LIMIT_MS);
    this.threads = threads;
    this.onThread = onThread;
  }

  /** 尽快停下，run 会抛 {@link RomException.Kind#CANCELLED}。哪个线程都能调 */
  public void cancel() {
    guard.cancel();
  }

  public void run(FileChannel ch, String name, RomSlot want, File dir, Progress p) throws IOException {
    run(java.util.Collections.singletonList(new RomInput(name, ch)), want, dir, p);
  }

  /**
   * dir 里已经有解好的（{@link RomStage} 解到了同一个目录）就不再写，只算校验。做完以后 dir 里只剩要用的分区、{@link RomStage#MORE} 和 {@link RomGive#DIR}。
   * 留着不用的那些坏了、是增量的，不耽误导入，连同原因记进 want。
   * 包里没写校验的，写完读回来核对，算出来的填进 want。
   */
  public void run(List<RomInput> in, RomSlot want, File dir, Progress p) throws IOException {
    RomPackage pkg = RomPackage.open(in, new Cache(RomCheck.CACHE), guard, new StringBuilder());
    if (!pkg.id.equals(want.fact("id"))) throw new IOException("这个文件和刚才检查的不是同一个，请重新选、重新检查");
    long sum = want.bytes() * 2;
    for (Bag.Item i : pkg.proof) sum += i.size;
    List<RomPackage.Part> rest = new ArrayList<>();
    for (RomPackage.Part x : pkg.parts.values()) if (x.size > 0 && x.raw != null && !want.names().contains(x.name)) rest.add(x);
    if (!lean) {
      for (RomPackage.Part x : rest) if (!here(dir, x)) sum += x.size * 2;
      for (List<Bag.Item> l : pkg.loose.values()) for (Bag.Item i : l) sum += Math.max(0, i.size);
    }
    long all = sum;
    AtomicLong done = new AtomicLong();
    java.util.Set<String> keep = new java.util.HashSet<>();
    for (RomSlot.Part w : want.parts) {
      RomPackage.Part x = pkg.parts.get(w.name);
      if (x == null || x.src == null || x.size != w.size || !w.sha.equals(x.sha == null ? "" : RomExtract.hex(x.sha)) && x.sha != null)
        throw new IOException("分区 " + w.name + " 和刚才检查的对不上，请重新检查");
      long t = System.nanoTime();
      File f = new File(dir, w.name + ".img");
      RomExtract e = new RomExtract(guard, threads, onThread);
      RomExtract.Progress step = n -> p.at(w.name, done.addAndGet(n), all);
      w.sha = f.isFile() && f.length() == w.size ? e.hash(f, step) : e.write(x.src, f, step);
      keep.add(f.getName());
      double s = Math.max(0.001, (System.nanoTime() - t) / 1e9);
      notes.add(String.format(Locale.ROOT, "%s %.0f MB，%.1f 秒（%.0f MB/s）", w.name, w.size / 1048576.0, s, w.size / 1048576.0 / s));
    }
    byte[] b = new byte[1 << 20];
    for (Bag.Item i : pkg.proof) try (java.io.InputStream x = i.open()) {  // zip 自己的校验
      for (int n; (n = x.read(b)) >= 0; p.at("", done.addAndGet(n), all)) guard.tick();
    }
    RomGive.take(pkg, dir, guard, notes);
    if (lean) {
      File[] l = new File(dir, RomStage.MORE).listFiles();
      if (l != null) for (File f : l) f.delete();
      new File(dir, RomStage.MORE).delete();
      want.kept("lean", Collections.emptyMap());
    } else {
      rest(pkg, rest, want, dir, n -> p.at("", done.addAndGet(n), all));
    }
    File[] l = dir.listFiles();
    if (l != null) for (File f : l) if (!keep.contains(f.getName()) && f.getName().matches("tmp\\d+\\..*|[a-z0-9_]+\\.img")) f.delete();
  }

  private static final String FULL = "手机空间不够";

  /** {@link RomStage} 已经解好了的 */
  private static boolean here(File dir, RomPackage.Part x) {
    File f = new File(dir, x.name + ".img");
    return RomName.good(x.name) && f.isFile() && f.length() == x.size;
  }

  private void rest(RomPackage pkg, List<RomPackage.Part> l, RomSlot want, File dir, RomExtract.Progress step) throws IOException {
    File to = new File(dir, RomStage.MORE);
    if (!to.isDirectory() && !to.mkdirs()) throw new IOException("建不了目录 " + to);
    java.util.Map<String, String> sha = new java.util.HashMap<>();
    long t = System.nanoTime(), miss = want.missed();
    for (RomPackage.Part x : l) {
      String n = RomName.tidy(x.name);
      File f = new File(to, n + ".img");
      if (here(dir, x) && new File(dir, x.name + ".img").renameTo(f)) continue;
      RomExtract e = new RomExtract(guard, threads, onThread);
      try {
        room.need(x.size);
      } catch (IOException a) {
        miss += x.size;
        want.lost(n, FULL);
        continue;
      }
      try {
        String s = e.write(x.src == null ? x.raw : x.src, f, step);
        if (e.any) sha.put(n, s);
        else f.delete();  // 全是零的不算
      } catch (IOException | RuntimeException a) {  // 系统已经解好了，别的出什么错都不该让它白做
        f.delete();
        guard.tick();
        want.lost(n, x.why == null ? RomReport.plain("" + a.getMessage()) : x.why);
      }
    }
    java.util.Map<String, List<Bag.Item>> loose = new java.util.TreeMap<>();
    for (java.util.Map.Entry<String, List<Bag.Item>> x : pkg.loose.entrySet()) {
      long n = 0;
      for (Bag.Item i : x.getValue()) n += Math.max(0, i.size);
      try {
        room.need(n);
        loose.put(x.getKey(), x.getValue());
      } catch (IOException a) {
        miss += n;
        want.lost(x.getKey(), FULL);
      }
    }
    RomStage s = new RomStage(guard, dir, threads, onThread, room, (w, d, a) -> { });
    try {
      s.loose(loose, step);
    } catch (IOException | RuntimeException a) {
      guard.tick();
      for (String n : loose.keySet()) if (!s.kept.containsKey(n)) want.lost(n, RomReport.plain("" + a.getMessage()));
    }
    if (s.missed() > 0) {
      miss += s.missed();
      for (String n : loose.keySet()) want.lost(n, FULL);
    }
    for (java.util.Map.Entry<String, String> e : s.lost.entrySet()) want.lost(e.getKey(), e.getValue());
    java.util.Map<String, Long> got = RomStage.more(dir);
    java.util.Map<String, String> lines = new java.util.TreeMap<>();
    long sum = 0;
    for (java.util.Map.Entry<String, Long> e : got.entrySet()) {
      lines.put(e.getKey(), e.getValue() + " " + sha.getOrDefault(e.getKey(), "-"));
      sum += Math.min(e.getValue(), s.kept.getOrDefault(e.getKey(), want.spare().getOrDefault(e.getKey(), e.getValue())));
    }
    to.delete();  // 一个也没有：空目录不留
    want.kept(miss > 0 ? "short" : "all", lines);
    notes.add(String.format(Locale.ROOT, "另外留下 %d 个分区 %.0f MB，%.1f 秒", got.size(), sum / 1048576.0, (System.nanoTime() - t) / 1e9));
  }
}
