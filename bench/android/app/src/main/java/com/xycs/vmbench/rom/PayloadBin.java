package com.xycs.vmbench.rom;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * OTA 里的 payload.bin（update_engine 的格式）。每个分区切成一段段分别压缩（一般一段 2 MB），
 * 读到哪里就只解哪一段，解出来的放共用缓存。每段的 SHA-256 都核对。
 * 是不是增量只看有没有要从旧版本里取的段（{@link Part#delta}），不看清单里的版本号。
 */
final class PayloadBin {
  /** 一段压缩前后都不许超过这么多：同时在内存里的最多是压缩的一段加解开的一段 */
  static final int MAX_OP = 16 << 20;
  /** xz 解压自己最多占多少（KB） */
  static final int XZ_KB = 20 << 10;
  private static final int MAX_MANIFEST = 16 << 20;
  /** 一共最多几个操作、几段输出。10 GB 的包约 5000 个 */
  private static final int MAX_OPS = 1 << 17, MAX_PIECES = 1 << 18;
  /** 最多几个分区；放在 super 里的那张名单最多记几个 */
  private static final int MAX_PARTS = 256, MAX_NAMES = 1024;

  static final class Part extends Src {
    private String name = "";
    private final PayloadBin pay;
    private long size;
    // 每一段输出：从分区的哪里开始、多长、属于第几个操作、在这个操作的输出里从哪开始
    private long[] start = new long[64], len = new long[64];
    private int[] op = new int[64], skip = new int[64];
    private int n;
    private int ops;
    /** 一共几段；其中几段要有旧版本才能还原。后一个不是 0 就不能读 */
    int all, delta;
    private int[] type = new int[64], packed = new int[64], out = new int[64];
    private long[] at = new long[64];
    private byte[][] sha = new byte[64][];
    /** 清单里写的整个分区的 SHA-256；没写是 null */
    byte[] whole;

    private Part(PayloadBin pay) {
      this.pay = pay;
    }

    String name() {
      return name;
    }

    @Override
    long size() {
      return size;
    }

    @Override
    void at(long pos, byte[] b, int off, int want) throws IOException {
      while (want > 0) {
        int i = floor(start, n, pos);
        if (i < 0 || pos >= start[i] + len[i]) throw RomException.broken("分区 " + name + " 有一段没有数据");
        long in0 = pos - start[i];
        int k = (int) Math.min(want, len[i] - in0);
        pay.copy(this, op[i], skip[i] + (int) in0, b, off, k);
        pos += k;
        off += k;
        want -= k;
      }
    }

    int ops() {
      return ops;
    }

    /** 解这一段时大约要占多少内存 */
    int weight(int k) {
      return packed[k] + out[k];
    }

    /** 每个字节都有数据：段不重叠（{@link #sort} 查过），所以加起来够长就是没有缺口 */
    void full() throws IOException {
      long sum = 0;
      for (int i = 0; i < n; i++) sum += Math.max(0, Math.min(size, start[i] + len[i]) - start[i]);
      if (delta > 0 || sum != size) throw RomException.broken("分区 " + name + " 有一段没有数据");
    }

    /** 每一段操作的输出在 start 里是哪几个：of[first[k]] 到 of[first[k + 1]] */
    int[][] byOp() {
      int[] first = new int[ops + 1], of = new int[n];
      for (int i = 0; i < n; i++) first[op[i] + 1]++;
      for (int k = 0; k < ops; k++) first[k + 1] += first[k];
      int[] at = first.clone();
      for (int i = 0; i < n; i++) of[at[op[i]]++] = i;
      return new int[][] {first, of};
    }

    /** 解开第 k 段，写到该在的地方。几个线程可以同时做不同的段。不经过缓存。返回处理了多少字节 */
    long write(int k, int[][] byOp, RomExtract.Out to) throws IOException {
      boolean zero = type[k] == 6 || type[k] == 7;
      byte[] b = zero ? null : pay.open(this, k);
      long done = 0;
      for (int j = byOp[0][k]; j < byOp[0][k + 1]; j++) {
        int i = byOp[1][j];
        long l = Math.max(0, Math.min(size, start[i] + len[i]) - start[i]);
        if (!zero) to.put(start[i], b, skip[i], (int) l);
        done += l;
      }
      return done;
    }

    private void piece(long s, long l, int skipped) {
      if (n == start.length) {
        start = Arrays.copyOf(start, n * 2);
        len = Arrays.copyOf(len, n * 2);
        op = Arrays.copyOf(op, n * 2);
        skip = Arrays.copyOf(skip, n * 2);
      }
      start[n] = s;
      len[n] = l;
      op[n] = ops;
      skip[n++] = skipped;
    }

    private void sort() throws IOException {
      boolean ok = true;
      for (int i = 1; i < n; i++) ok &= start[i - 1] + len[i - 1] <= start[i];
      if (ok) return;
      Integer[] o = new Integer[n];
      for (int i = 0; i < n; i++) o[i] = i;
      final long[] st = start;
      Arrays.sort(o, (x, y) -> Long.compare(st[x], st[y]));
      long[] s = new long[n], l = new long[n];
      int[] p = new int[n], k = new int[n];
      for (int i = 0; i < n; i++) {
        s[i] = start[o[i]];
        l[i] = len[o[i]];
        p[i] = op[o[i]];
        k[i] = skip[o[i]];
        if (i > 0 && s[i - 1] + l[i - 1] > s[i]) throw RomException.broken("分区 " + name + " 的段互相重叠");
      }
      start = s;
      len = l;
      op = p;
      skip = k;
    }
  }

  private final Src in;
  private final Cache cache;
  private final Guard guard;
  private final long data;
  private long block = 4096;
  final List<Part> parts = new ArrayList<>();
  /** 清单里写着放在 super 里的分区；老一点的包没写，是空的 */
  final java.util.Set<String> dynamic = new java.util.LinkedHashSet<>();
  /** 解过多少段（测试用） */
  volatile int decoded;
  private int allOps, allPieces;
  /** 清单里写的，只用来说明 */
  long minor;
  boolean partial;
  /** 清单的 SHA-256：认是不是同一个包 */
  final String id;

  static boolean is(Src s) throws IOException {
    return s.size() > 24 && s.le32(0) == 0x55417243;  // "CrAU"
  }

  PayloadBin(Src in, Cache cache, Guard guard) throws IOException {
    this(in, cache, guard, new StringBuilder());
  }

  /** @param seen 清单里写了什么记在这里，读到一半读不下去也记 */
  PayloadBin(Src in, Cache cache, Guard guard, StringBuilder seen) throws IOException {
    this.in = in;
    this.cache = cache;
    this.guard = guard;
    byte[] h = in.bytes(0, 24);
    long ver = be64(h, 4), man = be64(h, 12), sig = be64(h, 16) & 0xffffffffL;
    if (ver != 2) throw RomException.unsupported("payload.bin 的版本是 " + ver + "，现在只会读版本 2");
    if (man <= 0 || sig < 0) throw RomException.broken("payload.bin 的开头");
    if (man > MAX_MANIFEST) throw RomException.big("payload.bin 的清单太大");
    data = 24 + man + sig;
    if (data > in.size()) throw RomException.broken("payload.bin 不完整");
    byte[] list = in.bytes(24, (int) man);
    id = RomExtract.hex(RomExtract.sha256(list));
    try {
      manifest(new Pb(list));
    } finally {
      seen.append(summary());
    }
  }

  private String summary() {
    StringBuilder d = new StringBuilder();
    int n = 0;
    for (Part x : parts) if (x.delta > 0 && n++ < 20) d.append(' ').append(RomReport.plain(x.name)).append(' ').append(x.delta).append('/').append(x.all);
    return "payload：" + parts.size() + " 个分区，minor=" + minor + "，partial=" + partial + "，要旧版本的 " + n + " 个" + d + "\n";
  }

  private static long be64(byte[] b, int o) {
    long v = 0;
    for (int i = 0; i < 8; i++) v = v << 8 | b[o + i] & 0xff;
    return v;
  }

  private void manifest(Pb m) throws IOException {
    List<Pb> ps = new ArrayList<>();
    for (int i = 0; m.next(); i++) {
      if ((i & 1023) == 0) guard.tick();
      if (m.field == 3) block = m.value;
      // 这两个不能用来认增量包：只更新一部分分区的完整包（ColorOS 17）也写 minor_version 9、partial_update 1
      else if (m.field == 12) minor = m.value;
      else if (m.field == 16) partial = m.value != 0;
      else if (m.field == 13) {
        if (ps.size() == MAX_PARTS) throw RomException.broken("payload.bin 的分区太多");
        ps.add(m.sub());
      }
      else if (m.field == 15) groups(m.sub());
    }
    if (block < 512 || block > 1 << 20) throw RomException.broken("payload.bin 的块大小");
    for (Pb p : ps) part(p);
  }

  /** 动态分区的清单：group → partition_names */
  private void groups(Pb d) throws IOException {
    while (d.next()) {
      if (d.field != 1) continue;
      Pb g = d.sub();
      guard.tick();
      while (g.next()) {
        if (g.field != 3 || g.length() > 64) continue;  // liblp 的名字最长 36
        if (dynamic.size() == MAX_NAMES) throw RomException.broken("payload.bin 的分区太多");
        dynamic.add(g.text());
      }
    }
  }

  private void part(Pb p) throws IOException {
    guard.tick();
    Part r = new Part(this);
    parts.add(r);
    long size = -1;
    while (p.next()) {
      if (p.field == 1) {
        if (p.length() > 64) throw RomException.broken("payload.bin 里分区的名字");
        r.name = p.text();
      }
      else if (p.field == 8) {
        if ((r.all & 1023) == 1023) guard.tick();
        op(r, p.sub());
      }
      else if (p.field == 7) {
        Pb i = p.sub();
        while (i.next()) {
          if (i.field == 1) size = i.value;
          else if (i.field == 2 && i.length() == 32) r.whole = i.raw();
        }
      }
    }
    r.sort();
    long end = r.n == 0 ? 0 : r.start[r.n - 1] + r.len[r.n - 1];
    r.size = size >= 0 ? size : end;
  }

  private static boolean delta(int type) {
    return type >= 2 && type <= 5 || type >= 9 && type <= 13;
  }

  private void op(Part r, Pb o) throws IOException {
    long at = 0, len = 0, sum = 0;
    int type = 0, k = r.ops;
    List<long[]> to = new ArrayList<>(1);
    byte[] sha = null;
    boolean src = false;
    while (o.next()) {
      if (o.field == 1) type = (int) o.value;
      else if (o.field == 2) at = o.value;
      else if (o.field == 3) len = o.value;
      else if (o.field == 4) src = true;
      else if (o.field == 8) sha = o.raw();
      else if (o.field == 6) {
        if (src || delta(type)) continue;
        Pb e = o.sub();
        long s = 0, c = 0;
        while (e.next()) {
          if (e.field == 1) s = e.value;
          else if (e.field == 2) c = e.value;
        }
        if (allPieces + to.size() == MAX_PIECES) throw RomException.big("payload.bin 分的段太多");
        if (s < 0 || c < 0 || s > (1L << 44) / block || c > (1L << 44) / block) throw RomException.broken("payload.bin 里的位置");
        to.add(new long[] {s * block, c * block});
        sum += c * block;
      }
    }
    r.all++;
    if (src || delta(type)) {  // 要从旧版本里取：这个分区读不出来，别的分区不受影响。不占下面的上限，增量包的段特别多
      r.delta++;
      return;
    }
    if (++allOps > MAX_OPS) throw RomException.big("payload.bin 分的段太多");
    allPieces += to.size();
    if (type != 0 && type != 1 && type != 8 && type != 14 && type != 6 && type != 7) {
      throw RomException.unsupported("payload.bin 里有不认识的压缩方法（" + type + "）");
    }
    if (len < 0 || at < 0 || len > in.size() || at > in.size() - data - len) throw RomException.broken("payload.bin 不完整");
    // 字段的先后是别人定的：全读完、知道是哪一种了，才能判大小
    boolean zero = type == 6 || type == 7;
    if (!zero && sum > MAX_OP || len > MAX_OP) throw RomException.big("payload.bin 的一段超过 " + (MAX_OP >> 20) + " MB，不检查");
    long done = 0;
    for (long[] e : to) {
      r.piece(e[0], e[1], zero ? 0 : (int) done);
      done += e[1];
    }
    if (k == r.type.length) {
      r.type = Arrays.copyOf(r.type, k * 2);
      r.packed = Arrays.copyOf(r.packed, k * 2);
      r.out = Arrays.copyOf(r.out, k * 2);
      r.at = Arrays.copyOf(r.at, k * 2);
      r.sha = Arrays.copyOf(r.sha, k * 2);
    }
    r.type[k] = type;
    r.packed[k] = (int) len;
    r.out[k] = zero ? 0 : (int) sum;
    r.at[k] = data + at;
    r.sha[k] = sha;
    r.ops++;
  }

  private void copy(Part p, int k, int from, byte[] b, int off, int len) throws IOException {
    if (p.type[k] == 6 || p.type[k] == 7) {  // 全零、不要了的
      Arrays.fill(b, off, off + len, (byte) 0);
      return;
    }
    byte[] all = cache.get(p, k);
    if (all == null) {
      all = open(p, k);
      cache.put(p, k, all);
    }
    System.arraycopy(all, from, b, off, len);
  }

  private byte[] open(Part p, int k) throws IOException {
    guard.tick();
    decoded++;
    byte[] z = in.bytes(p.at[k], p.packed[k]);
    if (p.sha[k] != null && p.sha[k].length == 32) {
      try {
        if (!Arrays.equals(MessageDigest.getInstance("SHA-256").digest(z), p.sha[k]))
          throw RomException.broken("分区 " + p.name + " 的校验对不上");
      } catch (NoSuchAlgorithmException e) {
        throw new IOException(e);
      }
    }
    int want = p.out[k];
    if (p.type[k] == 0) return z.length == want ? z : Arrays.copyOf(z, want);
    byte[] out = new byte[want];
    int n = 0;
    if (p.type[k] == 14) {
      n = Zstd.decode(z, 0, z.length, out, want, guard);
    } else {
      if (p.type[k] == 8) trimDict(z, want);
      try (InputStream s = p.type[k] == 8 ? new org.tukaani.xz.XZInputStream(guard.watch(z), XZ_KB)
          : new org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream(guard.watch(z), true)) {
        while (n < want) {
          int r = s.read(out, n, want - n);
          if (r < 0) break;
          n += r;
        }
      } catch (org.tukaani.xz.MemoryLimitException e) {
        throw RomException.big("payload.bin 解压要的内存太多，不检查");
      } catch (RomException e) {
        throw e;
      } catch (IOException | RuntimeException e) {
        guard.tick();  // 取消、超时可能被解压器包成了别的
        throw RomException.broken("分区 " + p.name + " 解不开");
      }
    }
    // 最后一段可能不满一块，后面补零
    if (want - n >= block) throw RomException.broken("分区 " + p.name + " 解出来的不够");
    return out;
  }

  /**
   * xz 每一块的开头写的字典常常有 64 MB，解压时要一次占满；其实用不着比这一段的输出还大。改小，再把那里的 CRC 补对。
   * 后面几块在哪，看末尾的目录。看不懂的不动，由 {@link #XZ_KB} 拦。
   */
  static void trimDict(byte[] z, int want) {
    trimBlock(z, 12, want);  // 目录坏了也先改第一块
    int end = z.length;
    while (end >= 32) {  // 可能是几个 xz 接在一起，中间补着零
      if (Src.le32(z, end - 4) == 0) {
        end -= 4;
        continue;
      }
      if (z[end - 2] != 'Y' || z[end - 1] != 'Z') return;
      long dir = ((Src.le32(z, end - 8) & 0xffffffffL) + 1) * 4;
      if (dir > end - 24) return;
      int foot = end - 12, at = foot - (int) dir;
      int[] p = {at};
      if (z[p[0]++] != 0) return;
      long n = vli(z, p, foot), all = 0;
      if (n < 0 || n > dir / 2) return;
      int recs = p[0];
      for (long i = 0; i < n; i++) {
        long len = vli(z, p, foot);
        if (len <= 0 || len > at || vli(z, p, foot) < 0) return;
        all += len + 3 & ~3L;
        if (all > at - 12) return;
      }
      int pos = at - (int) all;
      end = pos - 12;
      p[0] = recs;
      for (long i = 0; i < n; i++) {
        trimBlock(z, pos, want);
        pos += (int) (vli(z, p, foot) + 3 & ~3L);
        vli(z, p, foot);
      }
    }
  }

  /** xz 的变长整数；不对是 -1 */
  private static long vli(byte[] z, int[] p, int end) {
    long v = 0;
    for (int s = 0; s < 63 && p[0] < end; s += 7) {
      byte c = z[p[0]++];
      v |= (long) (c & 0x7f) << s;
      if (c >= 0) return v;
    }
    return -1;
  }

  private static void trimBlock(byte[] z, int head, int want) {
    if (head + 12 > z.length) return;
    int size = ((z[head] & 0xff) + 1) * 4;
    if (z[head] == 0 || head + size > z.length) return;
    int flags = z[head + 1] & 0xff, p = head + 2, end = head + size - 4;
    for (int i = 0; i < (flags >> 6 & 1) + (flags >> 7 & 1); i++) {
      while (p < end && z[p] < 0) p++;
      p++;
    }
    for (int f = 0; f <= (flags & 3); f++) {
      if (p + 2 > end || z[p] < 0 || z[p + 1] < 0) return;
      int id = z[p], n = z[p + 1];
      if (id == 0x21 && n == 1 && p + 2 < end) {
        int d = 0;
        while (d < 40 && (2L | d & 1) << (d >> 1) + 11 < want) d++;
        if (d >= (z[p + 2] & 0xff)) return;
        z[p + 2] = (byte) d;
        java.util.zip.CRC32 c = new java.util.zip.CRC32();
        c.update(z, head, size - 4);
        for (int i = 0; i < 4; i++) z[end + i] = (byte) (c.getValue() >>> 8 * i);
        return;
      }
      p += 2 + n;
    }
  }

  /** 够用的 protobuf 读法：一项一项往后走。不认识的跳过 */
  static final class Pb {
    private final byte[] b;
    private int p;
    private final int end;
    int field;
    long value;
    private int from, to;

    Pb(byte[] b) {
      this(b, 0, b.length);
    }

    private Pb(byte[] b, int p, int end) {
      this.b = b;
      this.p = p;
      this.end = end;
    }

    private long var() throws IOException {
      long v = 0;
      for (int s = 0; s < 64; s += 7) {
        if (p >= end) throw RomException.broken("清单");
        byte c = b[p++];
        v |= (long) (c & 0x7f) << s;
        if (c >= 0) return v;
      }
      throw RomException.broken("清单");
    }

    boolean next() throws IOException {
      if (p >= end) return false;
      long t = var();
      field = (int) (t >>> 3);
      from = to = p;
      value = 0;
      switch ((int) (t & 7)) {
        case 0:
          value = var();
          return true;
        case 1:
        case 5:
          int w = (t & 7) == 1 ? 8 : 4;
          if (end - p < w) throw RomException.broken("清单");
          p += w;
          return true;
        case 2:
          long n = var();
          if (n < 0 || n > end - p) throw RomException.broken("清单");
          from = p;
          to = p += (int) n;
          return true;
        default:
          throw RomException.broken("清单");
      }
    }

    Pb sub() {
      return new Pb(b, from, to);
    }

    int length() {
      return to - from;
    }

    byte[] raw() {
      return Arrays.copyOfRange(b, from, to);
    }

    String text() {
      return new String(b, from, to - from, StandardCharsets.UTF_8);
    }
  }
}
