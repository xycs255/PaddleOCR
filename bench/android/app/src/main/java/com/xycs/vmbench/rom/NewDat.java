package com.xycs.vmbench.rom;

import java.io.IOException;
import java.io.InputStream;

/**
 * 老式卡刷包的一个分区：system.transfer.list 一行一条，说明 system.new.dat 里的数据按顺序放到哪些块。
 * 完整包只有 new、zero、erase；有 move、bsdiff 之类的要有旧版本才还原得了，是增量包。
 */
final class NewDat {
  private static final int BLOCK = 4096, MAX_RANGES = 1 << 18;

  /** 放到哪里：一对一对的块号，左闭右开，按数据的先后 */
  private long[] at = new long[64];
  private int n;
  /** 一共多大 */
  long size;
  /** new.dat 该有多长 */
  long data;

  NewDat(String list, Guard g) throws IOException {
    String[] l = list.split("\n");
    if (l.length < 2 || !l[0].trim().matches("[1-4]")) throw RomException.broken("transfer.list");
    for (int i = l[0].trim().equals("1") ? 2 : 4; i < l.length; i++) {
      if ((i & 255) == 0) g.tick();
      String[] w = l[i].trim().split(" ");
      if (w[0].isEmpty()) continue;
      boolean put = w[0].equals("new");
      if (!put && !w[0].equals("zero") && !w[0].equals("erase")) {
        if (w[0].matches("move|bsdiff|imgdiff|stash|free|compute_hash_tree")) {
          if (w[0].equals("compute_hash_tree") || w[0].equals("free")) continue;
          throw RomPackage.incremental("");
        }
        throw RomException.broken("transfer.list");
      }
      if (w.length != 2) throw RomException.broken("transfer.list");
      ranges(w[1], put);
    }
    if (data == 0) throw RomException.broken("transfer.list");
  }

  /** 「个数,开始,结束,开始,结束……」 */
  private void ranges(String s, boolean put) throws IOException {
    String[] v = s.split(",");
    if (v.length < 3 || v.length % 2 == 0 || !v[0].equals("" + (v.length - 1))) throw RomException.broken("transfer.list");
    for (int i = 1; i < v.length; i += 2) {
      if (!v[i].matches("\\d{1,9}") || !v[i + 1].matches("\\d{1,9}")) throw RomException.broken("transfer.list");
      long a = Long.parseLong(v[i]), b = Long.parseLong(v[i + 1]);
      if (b <= a) throw RomException.broken("transfer.list");
      size = Math.max(size, b * BLOCK);
      if (!put) continue;
      if (n / 2 >= MAX_RANGES) throw RomException.big("transfer.list 分的段太多");
      if (n + 2 > at.length) at = java.util.Arrays.copyOf(at, n * 2);
      at[n++] = a;
      at[n++] = b;
      data += (b - a) * BLOCK;
    }
  }

  /** dynamic_partitions_op_list 里写的这个分区的大小；没写是 0 */
  static long resize(String ops, String part) {
    long r = 0;
    for (String l : ops.split("\n")) {
      String[] w = l.trim().split("\\s+");
      if (w.length == 3 && w[0].equals("resize") && RomPackage.bare(w[1]).equals(part) && w[2].matches("\\d{1,12}")) r = Long.parseLong(w[2]);
    }
    return r;
  }

  void write(InputStream in, RomExtract.Out to) throws IOException {
    byte[] b = new byte[1 << 20];
    for (int i = 0; i < n; i += 2) {
      for (long p = at[i] * BLOCK, end = at[i + 1] * BLOCK; p < end; ) {
        int k = (int) Math.min(b.length, end - p);
        Unpack.must(in, b, 0, k);
        to.put(p, b, 0, k);
        p += k;
      }
    }
    if (in.read() >= 0) throw RomException.broken("new.dat 和 transfer.list 对不上");
  }
}
