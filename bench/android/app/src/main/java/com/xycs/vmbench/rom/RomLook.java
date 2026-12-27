package com.xycs.vmbench.rom;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 认文件：用户选的是手机厂商的刷机包，还是通用系统（GSI）。只看开头和 zip 的目录，不解压，几十毫秒。
 * 它只决定走哪条路（先检查，还是直接导入）；能不能导入归 {@link RomSlot} 和导入系统的那段代码说。
 */
public final class RomLook {
  public enum Kind {
    /** 手机厂商的包：先检查 */
    ROM,
    /** 通用系统，或者只有导入系统的那段代码才说得清的（各种压缩包） */
    SYSTEM,
    /** 是 zip，里面两样都没有 */
    NOTHING
  }

  /** zip 里的这一项像不像 system 镜像；size 不知道是 -1 */
  public interface IsSystem {
    boolean test(String name, long size);
  }

  public final Kind kind;
  /** NOTHING 时：zip 里有哪些文件 */
  public final List<String> names;

  private RomLook(Kind kind, List<String> names) {
    this.kind = kind;
    this.names = names;
  }

  private static RomLook of(Kind k) {
    return new RomLook(k, new ArrayList<String>());
  }

  /** 说不清的：交给导入系统的那段代码，它会说原因 */
  public static RomLook system() {
    return of(Kind.SYSTEM);
  }

  private static final long LIMIT_MS = 60_000;

  /** 能随机读的。不能随机读时抛 {@link RomException.Kind#NOT_SEEKABLE}，改用 {@link #head} */
  public static RomLook at(FileChannel ch, String name, IsSystem sys) throws IOException {
    Guard g = new Guard(LIMIT_MS);
    Src f = Src.file(ch, g);
    String low = name.toLowerCase(Locale.ROOT);
    try {
      RomPackage.encrypted(f, low);
    } catch (RomException e) {  // 加密的刷机包：检查那边会说清楚
      return of(Kind.ROM);
    }
    if (PayloadBin.is(f)) return of(Kind.ROM);
    byte[] h = f.upTo(0, 4);
    if (h.length == 4 && h[0] == 'P' && h[1] == 'K' && (h[2] == 3 || h[2] == 5)) return zip(new RomZip(f, g), sys);
    if (samsung(low)) return of(Kind.ROM);
    if (SparseSrc.is(f)) {
      try {
        f = new SparseSrc(new Src[] {f}, g);
      } catch (RomException e) {  // 坏的：导入时会说哪里不对
        return of(Kind.SYSTEM);
      }
    }
    return of(SuperImg.isGpt(f) || SuperImg.is(f) ? Kind.ROM : Kind.SYSTEM);
  }

  private static RomLook zip(RomZip z, IsSystem sys) {
    List<String> names = new ArrayList<>();
    boolean rom = false, system = false;
    for (RomZip.Entry e : z.entries.values()) {
      names.add(e.name);
      Kind k = e.encrypted ? Kind.ROM : entry(e.name, e.size, sys);
      if (k == Kind.ROM && sure(e.name)) return of(Kind.ROM);
      rom |= k == Kind.ROM;
      system |= k == Kind.SYSTEM;
    }
    return system ? of(Kind.SYSTEM) : rom ? of(Kind.ROM) : new RomLook(Kind.NOTHING, names);
  }

  private static String base(String name) {
    return name.substring(name.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
  }

  private static boolean samsung(String base) {
    return base.endsWith(".tar.md5") || base.matches("(ap|bl|cp|csc|home_csc)_.*\\.tar");
  }

  /** 有它就一定是刷机包，旁边有没有 system.img 都一样 */
  private static boolean sure(String name) {
    String b = base(name);
    return b.equals("payload.bin") || b.startsWith("super") && !b.startsWith("super_empty") && b.matches("super[^/]*(\\.img|chunk)[^/]*");
  }

  /** 这一项说明是哪一种；说明不了是 NOTHING */
  private static Kind entry(String name, long size, IsSystem sys) {
    String b = base(name);
    if (sure(name) || b.endsWith(".ozip") || b.endsWith(".ofp") || samsung(b) || b.startsWith("system.new.dat") || b.equals("system.transfer.list")
        || b.endsWith(".zip") && (b.startsWith("image-") || b.startsWith("update") || b.contains("_ota") || b.contains("-ota"))) return Kind.ROM;
    return sys.test(name, size) ? Kind.SYSTEM : Kind.NOTHING;
  }

  /** 顺着读最多看这么多：再往后都是网络流量 */
  private static final long HEAD = 64L << 20;

  /** 只能从头读的（多半在网盘里）：看开头，zip 就看前面几项。整包看完一样也没有的是 NOTHING；没看完、看不出来的当成系统文件，导入时会说清楚 */
  public static RomLook head(InputStream raw, String name, IsSystem sys) throws IOException {
    BufferedInputStream in = new BufferedInputStream(raw, 1 << 16);
    String low = name.toLowerCase(Locale.ROOT);
    in.mark(16);
    byte[] h = new byte[12];
    int n = 0;
    for (int r; n < h.length && (r = in.read(h, n, h.length - n)) > 0; ) n += r;
    in.reset();
    String s = new String(h, 0, n, java.nio.charset.StandardCharsets.ISO_8859_1);
    if (s.startsWith("CrAU") || s.startsWith("OPPOENCRYPT!") || samsung(low) || low.endsWith(".ozip") || low.endsWith(".ofp") || low.endsWith(".ops")) return of(Kind.ROM);
    if (!s.startsWith("PK")) return of(Kind.SYSTEM);
    byte[] skip = new byte[1 << 16];
    long got = 0;
    List<String> names = new ArrayList<>();
    ZipInputStream z = new ZipInputStream(in);  // 不关：外面的流归调用的人
    try {
      for (ZipEntry e; (e = z.getNextEntry()) != null; ) {
        Kind k = e.isDirectory() ? Kind.NOTHING : entry(e.getName(), e.getSize(), sys);
        if (k != Kind.NOTHING) return of(k);
        names.add(e.getName());
        for (int r; (r = z.read(skip)) > 0; ) if ((got += r) > HEAD) return of(Kind.SYSTEM);
      }
    } catch (java.util.zip.ZipException | IllegalArgumentException e) {  // 顺着读不了的 zip
      return of(Kind.SYSTEM);
    }
    return names.isEmpty() ? of(Kind.SYSTEM) : new RomLook(Kind.NOTHING, names);
  }
}
