package com.xycs.vmbench.rom;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/** 动态分区 super（liblp 的格式）和整块 GPT 磁盘，随机读。边下边拆的那份在 AndroidImage，它只能从头往后读 */
final class SuperImg {
  static final int GEOMETRY = 0x616c4467;
  private static final int MAX_TABLES = 16 << 20;
  /** 分区和段一共最多几个。几个分区可以指着同样的段，所以要数加起来的 */
  private static final int MAX_PARTS = 256, MAX_EXTENTS = 1 << 18;

  private SuperImg() {}

  static boolean is(Src s) throws IOException {
    return s.size() > 16384 && s.le32(4096) == GEOMETRY;
  }

  static boolean isGpt(Src s) throws IOException {
    return s.size() > 1024 && s.le64(512) == 0x5452415020494645L;  // "EFI PART"
  }

  /** GPT 里每个分区的位置 */
  static Map<String, Src> gpt(Src s) throws IOException {
    byte[] h = s.bytes(512, 92);
    long at = Src.le64(h, 72);
    int count = Src.le32(h, 80), each = Src.le32(h, 84);
    if (at < 0 || at > s.size() / 512 || count < 0 || count > 1024 || each < 128 || each > 4096) throw RomException.broken("GPT 分区表");
    Map<String, Src> r = new LinkedHashMap<>();
    byte[] t = s.bytes(at * 512, count * each);
    for (int i = 0; i < count; i++) {
      int p = i * each;
      long a = Src.le64(t, p + 32), b = Src.le64(t, p + 40);
      String name = new String(t, p + 56, 72, StandardCharsets.UTF_16LE).replace("\0", "");
      if (name.isEmpty() || a <= 0 || b < a || b > s.size() / 512) continue;
      r.put(name, s.slice(a * 512, Math.min((b - a + 1) * 512, s.size() - a * 512)));
    }
    return r;
  }

  /** 分区名 → 内容。空的（A/B 里没用的那一半）不给 */
  static Map<String, Src> parts(Src s, Guard g) throws IOException {
    byte[] geo = s.bytes(4096, 52);
    long max = Src.u32(geo, 40);
    if (Src.le32(geo, 0) != GEOMETRY || max < 4096 || max > MAX_TABLES) throw RomException.broken("super 的几何信息");
    byte[] h = s.bytes(12288, 128);
    if (Src.le32(h, 0) != 0x414c5030) throw RomException.broken("super 的元数据");
    long hs = Src.u32(h, 8), ts = Src.u32(h, 44);
    if (hs < 128 || hs > 4096 || ts > MAX_TABLES) throw RomException.broken("super 的元数据");
    byte[] t = s.bytes(12288 + hs, (int) ts);
    int pn = table(t, h, 80, 52), en = table(t, h, 92, 24);
    int po = Src.le32(h, 80), ps = Src.le32(h, 88), eo = Src.le32(h, 92), es = Src.le32(h, 100);
    if (pn > MAX_PARTS) throw RomException.broken("super 的分区太多");
    Map<String, Src> r = new LinkedHashMap<>();
    long all = 0;
    for (int i = 0; i < pn; i++) {
      g.tick();
      int p = po + i * ps;
      String name = new String(t, p, 36, StandardCharsets.US_ASCII).replace("\0", "");
      long first = Src.u32(t, p + 40), num = Src.u32(t, p + 44);
      if (first + num > en) throw RomException.broken("super 的分区表");
      if (num == 0 || name.isEmpty()) continue;
      if ((all += num) > MAX_EXTENTS) throw RomException.big("super 分的段太多，不检查");
      long[] len = new long[(int) num], at = new long[(int) num];
      Src[] from = new Src[(int) num];
      for (int k = 0; k < num; k++) {
        int e = eo + (int) (first + k) * es;
        long sec = Src.le64(t, e), data = Src.le64(t, e + 12);
        int type = Src.le32(t, e + 8);
        if (sec < 0 || sec > 1L << 40 || type == 0 && (data < 0 || data > 1L << 40)) throw RomException.broken("super 的分区表");
        if (type == 0 && Src.le32(t, e + 20) != 0) throw RomException.unsupported("super 分在几个设备上，现在不会读");
        len[k] = sec * 512;
        at[k] = data * 512;
        from[k] = type == 0 ? s : null;
      }
      r.put(name, new Src.Pieces(len, from, at));
    }
    return r;
  }

  /** 查一张表放得下，返回有几项 */
  private static int table(byte[] t, byte[] h, int at, int min) throws IOException {
    long off = Src.u32(h, at), num = Src.u32(h, at + 4), each = Src.u32(h, at + 8);
    if (each < min || each > 4096 || num > 65536 || off + num * each > t.length) throw RomException.broken("super 的分区表");
    return (int) num;
  }
}
