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
    RomPackage pkg = RomPackage.open(Src.file(ch, guard), name, new Cache(RomCheck.CACHE), guard);
    if (!pkg.ota || !pkg.id.equals(want.fact("id"))) throw new IOException("这个文件和刚才检查的不是同一个，请重新选、重新检查");
    long all = want.bytes() * 2;
    AtomicLong done = new AtomicLong();
    for (RomSlot.Part w : want.parts) {
      RomPackage.Part x = pkg.parts.get(w.name);
      if (x == null || x.src == null || x.size != w.size || x.sha == null || !RomExtract.hex(x.sha).equals(w.sha))
        throw new IOException("分区 " + w.name + " 和刚才检查的对不上，请重新检查");
      long t = System.nanoTime();
      boolean ok = new RomExtract(guard, threads, onThread).write(x.src, new File(dir, w.name + ".img"), n -> p.at(w.name, done.addAndGet(n), all));
      if (!ok) throw new IOException("包里没写分区 " + w.name + " 的校验");
      double s = Math.max(0.001, (System.nanoTime() - t) / 1e9);
      notes.add(String.format(Locale.ROOT, "%s %.0f MB，%.1f 秒（%.0f MB/s）", w.name, w.size / 1048576.0, s, w.size / 1048576.0 / s));
    }
  }
}
