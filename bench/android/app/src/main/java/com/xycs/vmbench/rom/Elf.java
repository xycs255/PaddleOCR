package com.xycs.vmbench.rom;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** ELF 里检查要用的：几位的、什么处理器、要哪些库、有哪些节 */
final class Elf {
  final boolean is64;
  final int machine;
  final List<String> needed = new ArrayList<>();
  final List<String> sections = new ArrayList<>();
  private final Src in;
  /** 表最大多少、最多几节、名字最长多少。名字可以全指着同一处，不限长就能把内存撑满 */
  private static final int MAX_TABLE = 1 << 20, MAX_SECTIONS = 4096, MAX_NAME = 256;

  static boolean is(Src s) throws IOException {
    return s.size() >= 52 && s.le32(0) == 0x464c457f;
  }

  /** deps：要不要读它依赖的库；secs：要不要读节的名字 */
  Elf(Src in, boolean deps, boolean secs) throws IOException {
    this.in = in;
    byte[] h = in.upTo(0, 64);
    if (h.length < 52 || Src.le32(h, 0) != 0x464c457f || h[5] != 1) throw RomException.broken("ELF");
    is64 = h[4] == 2;
    machine = Src.le16(h, 18);
    if (!is64 || h.length < 64) return;
    if (deps) deps(h);
    if (secs) secs(h);
  }

  private void deps(byte[] h) throws IOException {
    int es = Src.le16(h, 54), n = Src.le16(h, 56);
    if (n == 0) return;
    if (es < 56 || (long) es * n > MAX_TABLE) throw RomException.broken("ELF");
    byte[] ph = in.bytes(Src.le64(h, 32), es * n);
    int dyn = -1;
    for (int i = 0; i < n; i++) if (Src.le32(ph, i * es) == 2) dyn = i * es;
    if (dyn < 0) return;
    long size = Src.le64(ph, dyn + 32);
    if (size < 0 || size > 1 << 20) throw RomException.broken("ELF");
    byte[] d = in.bytes(Src.le64(ph, dyn + 8), (int) size);
    long str = -1, len = 0;
    for (int p = 0; p + 16 <= d.length && Src.le64(d, p) != 0; p += 16) {
      if (Src.le64(d, p) == 5) str = Src.le64(d, p + 8);
      if (Src.le64(d, p) == 10) len = Src.le64(d, p + 8);
    }
    if (str < 0) return;
    long at = -1;
    for (int i = 0; i < n; i++) {
      long va = Src.le64(ph, i * es + 16), fs = Src.le64(ph, i * es + 32);
      if (Src.le32(ph, i * es) == 1 && str >= va && str - va < fs) at = Src.le64(ph, i * es + 8) + str - va;
    }
    if (at < 0 || len <= 0 || len > 64 << 20) throw RomException.broken("ELF");
    for (int p = 0; p + 16 <= d.length && Src.le64(d, p) != 0; p += 16) {
      if (Src.le64(d, p) != 1) continue;
      long o = Src.le64(d, p + 8);
      if (o < 0 || o >= len || needed.size() > 2000) throw RomException.broken("ELF");
      needed.add(name(in.upTo(at + o, (int) Math.min(MAX_NAME, len - o)), 0));
    }
  }

  private void secs(byte[] h) throws IOException {
    long at = Src.le64(h, 40);
    int es = Src.le16(h, 58), n = Src.le16(h, 60), si = Src.le16(h, 62);
    if (at == 0 || n == 0) return;
    if (es < 64 || si >= n || n > MAX_SECTIONS || (long) es * n > MAX_TABLE) throw RomException.broken("ELF");
    byte[] sh = in.bytes(at, es * n);
    long so = Src.le64(sh, si * es + 24), sl = Src.le64(sh, si * es + 32);
    if (sl < 0 || sl > 1 << 20) throw RomException.broken("ELF");
    byte[] names = in.bytes(so, (int) sl);
    for (int i = 1; i < n; i++) {
      long o = Src.u32(sh, i * es);
      if (o < names.length) sections.add(name(names, (int) o));
    }
  }

  private static String name(byte[] b, int p) {
    int e = p;
    while (e < b.length && b[e] != 0 && e - p < MAX_NAME) e++;
    return new String(b, p, e - p, StandardCharsets.UTF_8);
  }
}
