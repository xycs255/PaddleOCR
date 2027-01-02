package com.xycs.vmbench.rom;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 把包里的一个分区写成能直接挂的原始镜像。全是零的 4 KB 不写，文件里留着洞。
 * OTA 包里每一段单独压缩，几个线程同时解；写完再从头读一遍，和包里写的整个分区的 SHA-256 核对。
 */
final class RomExtract {
  /** 往镜像的某个位置写。几个线程会同时叫 */
  interface Out {
    void put(long pos, byte[] b, int off, int len) throws IOException;
  }

  /** 又做完了多少字节。写和核对各算一遍。几个线程会同时叫 */
  interface Progress {
    void add(long bytes);
  }

  /** 同时解的几段一共最多占多少内存；比它还大的一段单独解 */
  static final int BUDGET = 64 << 20;
  private static final int BLOCK = 4096, CHUNK = 1 << 20;

  private final Guard guard;
  private final int threads;
  private final Runnable onThread;
  private int used;
  /** 上一次 write 写出来的里面有不是零的 */
  volatile boolean any;

  /** @param onThread 每个干活的线程开头先跑它（调优先级） */
  RomExtract(Guard guard, int threads, Runnable onThread) {
    this.guard = guard;
    this.threads = Math.max(1, threads);
    this.onThread = onThread;
  }

  /**
   * 写成 out，再从头读一遍核对：和包里写的整个分区的 SHA-256；包里没写就和读的时候算的。返回这个 SHA-256。
   * 出错、取消时文件留着，由叫的人删
   */
  String write(Src s, File out, Progress p) throws IOException {
    try (RandomAccessFile f = new RandomAccessFile(out, "rw"); FileChannel ch = f.getChannel()) {
      f.setLength(0);
      f.setLength(s.size());
      any = false;
      Out to = (pos, b, off, len) -> {
        if (put(ch, pos, b, off, len)) any = true;
      };
      byte[] whole = null;
      if (s instanceof PayloadBin.Part) {
        whole = ((PayloadBin.Part) s).whole;
        payload((PayloadBin.Part) s, to, p);
      } else {
        whole = copy(s, to, p);
      }
      ch.force(true);
      byte[] got = read(ch, s.size(), p);
      if (!(s instanceof PayloadBin.Part) && !Arrays.equals(got, whole)) throw new IOException("写好的镜像读回来不一样");
      if (whole != null && !Arrays.equals(got, whole)) throw RomException.broken("分区 " + ((PayloadBin.Part) s).name() + " 解出来的和包里写的校验对不上");
      return hex(got);
    }
  }

  /** 已经写好的：只算校验。一样报两遍的进度 */
  String hash(File f, Progress p) throws IOException {
    try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
      return hex(read(r.getChannel(), r.length(), n -> p.add(n * 2)));
    }
  }

  private byte[] copy(Src s, Out to, Progress p) throws IOException {
    byte[] b = new byte[CHUNK];
    MessageDigest d = digest();
    for (long pos = 0; pos < s.size(); ) {
      guard.tick();
      int n = (int) Math.min(b.length, s.size() - pos);
      s.read(pos, b, 0, n);
      d.update(b, 0, n);
      to.put(pos, b, 0, n);
      pos += n;
      p.add(n);
    }
    return d.digest();
  }

  private void payload(PayloadBin.Part s, Out to, Progress p) throws IOException {
    s.full();
    int[][] by = s.byOp();
    AtomicInteger next = new AtomicInteger();
    Throwable[] bad = new Throwable[1];
    Runnable work = () -> {
      try {
        if (onThread != null) onThread.run();
        for (int k; (k = next.getAndIncrement()) < s.ops(); ) {
          int w = take(s.weight(k));
          try {
            synchronized (bad) {
              if (bad[0] != null) return;
            }
            guard.tick();
            p.add(s.write(k, by, to));
          } finally {
            give(w);
          }
        }
      } catch (Throwable e) {  // 也接 OutOfMemoryError
        synchronized (bad) {
          if (bad[0] == null) bad[0] = e;
        }
      }
    };
    together(Math.min(threads, Math.max(1, s.ops())), "rom-extract-", work, guard);
    if (bad[0] instanceof IOException) throw (IOException) bad[0];
    if (bad[0] instanceof Error) throw (Error) bad[0];
    if (bad[0] != null) throw (RuntimeException) bad[0];
  }

  /** 几个线程做同一件事，都停了才回来 */
  static void together(int n, String name, Runnable work, Guard g) {
    Thread[] t = new Thread[Math.max(1, n)];
    for (int i = 0; i < t.length; i++) (t[i] = new Thread(work, name + i)).start();
    boolean stopped = false;
    for (Thread x : t) {
      while (true) {
        try {
          x.join();
          break;
        } catch (InterruptedException e) {  // 等它们停下来再走：文件还开着
          stopped = true;
          g.cancel();
        }
      }
    }
    if (stopped) Thread.currentThread().interrupt();
  }

  private synchronized int take(int want) {
    int w = Math.min(want, BUDGET);
    boolean cut = false;
    while (used + w > BUDGET) {
      try {
        wait();
      } catch (InterruptedException e) {
        cut = true;
      }
    }
    if (cut) Thread.currentThread().interrupt();
    used += w;
    return w;
  }

  private synchronized void give(int w) {
    used -= w;
    notifyAll();
  }

  static MessageDigest digest() throws IOException {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IOException(e);
    }
  }

  static byte[] sha256(byte[] b) throws IOException {
    return digest().digest(b);
  }

  static String hex(byte[] b) {
    StringBuilder s = new StringBuilder(b.length * 2);
    for (byte x : b) s.append(Character.forDigit(x >> 4 & 15, 16)).append(Character.forDigit(x & 15, 16));
    return s.toString();
  }

  /** 写完从头读一遍：解错了、存储写坏了都看得出来 */
  private byte[] read(FileChannel ch, long size, Progress p) throws IOException {
    MessageDigest d = digest();
    ByteBuffer b = ByteBuffer.allocate(CHUNK);
    for (long pos = 0; pos < size; ) {
      guard.tick();
      b.clear();
      b.limit((int) Math.min(CHUNK, size - pos));
      int n = ch.read(b, pos);
      if (n <= 0) throw new IOException("写好的镜像读不回来");
      d.update(b.array(), 0, n);
      pos += n;
      p.add(n);
    }
    return d.digest();
  }

  /** 相邻的非零块一起写。全是零、什么都没写是 false */
  static boolean put(FileChannel ch, long pos, byte[] b, int off, int len) throws IOException {
    int end = off + len;
    boolean wrote = false;
    for (int i = off; i < end; ) {
      int j = i;
      while (j < end && !zero(b, j, Math.min(BLOCK, end - j))) j += Math.min(BLOCK, end - j);
      if (j == i) {
        i += Math.min(BLOCK, end - i);
        continue;
      }
      ByteBuffer x = ByteBuffer.wrap(b, i, j - i);
      for (long at = pos + i - off; x.hasRemaining(); ) at += ch.write(x, at);
      wrote = true;
      i = j;
    }
    return wrote;
  }

  private static boolean zero(byte[] b, int off, int len) {
    for (int i = off; i < off + len; i++) if (b[i] != 0) return false;
    return true;
  }
}
