package com.xycs.vmbench.rom;

import java.io.File;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 把检查过的包里要用的分区解到一个目录里，一个分区一个 .img。重新打开包，和检查时记下的（{@link RomSlot}）对：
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
   * dir 里已经有解好的（{@link RomStage} 解到了同一个目录）就不再写，只算校验。做完以后 dir 里只剩要用的分区。
   * 包里没写校验的，写完读回来核对，算出来的填进 want。
   */
  public void run(List<RomInput> in, RomSlot want, File dir, Progress p) throws IOException {
    RomPackage pkg = RomPackage.open(in, new Cache(RomCheck.CACHE), guard, new StringBuilder());
    if (!pkg.id.equals(want.fact("id"))) throw new IOException("这个文件和刚才检查的不是同一个，请重新选、重新检查");
    long sum = want.bytes() * 2;
    for (Bag.Item i : pkg.proof) sum += i.size;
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
    File[] l = dir.listFiles();
    if (l != null) for (File f : l) if (!keep.contains(f.getName()) && f.getName().matches("tmp\\d+\\..*|[a-z0-9_]+\\.img")) f.delete();
  }
}
