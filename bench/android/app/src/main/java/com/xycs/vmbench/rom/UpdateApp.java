package com.xycs.vmbench.rom;

import java.io.IOException;
import java.util.Locale;

/**
 * 华为、荣耀的 UPDATE.APP：开头 92 个零，后面一段一段，每段一个小头（55 AA 5A A5、头多长、数据多长、分区的名字），按 4 字节对齐。
 * 照公开的字段位置写的，没有拿真包验过。
 */
final class UpdateApp {
  private static final int MAGIC = 0xa55aaa55, START = 92, HEAD = 98, MAX = 1024;

  private UpdateApp() {}

  static boolean is(byte[] h) {
    if (h.length < START + 4 || Src.le32(h, START) != MAGIC) return false;
    for (int i = 0; i < START; i++) if (h[i] != 0) return false;
    return true;
  }

  static Bag bag(Src f, Guard g) throws IOException {
    Bag b = new Bag.Files("UPDATE.APP");
    java.util.List<String> names = new java.util.ArrayList<>();
    java.util.List<Src> body = new java.util.ArrayList<>();
    for (long p = START; p <= f.size() - HEAD; ) {
      g.tick();
      byte[] h = f.bytes(p, HEAD);
      if (Src.le32(h, 0) != MAGIC) break;
      long head = Src.u32(h, 4), len = Src.u32(h, 24);
      if (head < HEAD || head > 1 << 24 || len > f.size() - p - head) throw RomException.broken("UPDATE.APP 不完整");
      if (body.size() == MAX) throw RomException.broken("UPDATE.APP");
      int n = 0;
      while (n < 16 && h[60 + n] != 0) n++;
      names.add(new String(h, 60, n, java.nio.charset.StandardCharsets.ISO_8859_1).trim().toLowerCase(Locale.ROOT));
      body.add(f.slice(p + head, len));
      p += head + len;
      p += -p & 3;
    }
    java.util.Map<String, Integer> at = new java.util.HashMap<>();
    for (int i = 0; i < body.size(); i++) {  // 同一个名字有几段的，按先后当成分开的几份
      String s = names.get(i);
      int k = at.merge(s, 1, Integer::sum);
      b.add(new Bag.Item(s + ".img" + (names.indexOf(s) == names.lastIndexOf(s) ? "" : "." + (k - 1)), body.get(i).size(), body.get(i).size(), body.get(i)));
    }
    return b;
  }
}
