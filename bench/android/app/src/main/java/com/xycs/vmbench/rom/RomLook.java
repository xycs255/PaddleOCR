package com.xycs.vmbench.rom;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 认文件：用户选的是手机厂商的刷机包，还是通用系统（GSI）。只看开头和压缩包的目录；外面压着一层的解开头一小段，几十毫秒。
 * 它只决定走哪条路（先检查，还是直接导入）；能不能导入归 {@link RomSlot} 和导入系统的那段代码说。
 */
public final class RomLook {
  public enum Kind {
    /** 手机厂商的包：先检查 */
    ROM,
    /** 通用系统，或者只有导入系统的那段代码才说得清的（各种压缩包） */
    SYSTEM,
    /** 是压缩包，里面两样都没有 */
    NOTHING
  }

  /** 压缩包里的这一项像不像 system 镜像；size 不知道是 -1 */
  public interface IsSystem {
    boolean test(String name, long size);
  }

  public final Kind kind;
  /** NOTHING 时：里面有哪些文件 */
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

  /** 一次选了几个文件的只能是刷机包 */
  public static RomLook rom() {
    return of(Kind.ROM);
  }

  private static final long LIMIT_MS = 60_000;

  /** 能随机读的。不能随机读时抛 {@link RomException.Kind#NOT_SEEKABLE}，改用 {@link #head} */
  public static RomLook at(FileChannel ch, String name, IsSystem sys) throws IOException {
    Guard g = new Guard(LIMIT_MS);
    Src f = Src.file(ch, g);
    try {
      RomPackage.sealed(f);
    } catch (RomException e) {  // 加密的刷机包：检查那边会说清楚
      return of(Kind.ROM);
    }
    if (PayloadBin.is(f)) return of(Kind.ROM);
    byte[] h = f.upTo(0, 16);
    Bag b = null;
    try {
      b = Bag.open(f, g);
    } catch (RomException e) {
      if (e.stops() || h[0] == 'P') throw e;
      return of(e.kind == RomException.Kind.ENCRYPTED ? Kind.ROM : Kind.SYSTEM);
    }
    if (b != null) return bag(b, sys, g);
    if (Unpack.kind(h) != Unpack.Kind.NONE) return stream(f.stream(), name, sys, g, 0);
    if (SparseSrc.is(f)) {
      try {
        f = new SparseSrc(new Src[] {f}, g);
      } catch (RomException e) {  // 坏的：导入时会说哪里不对
        return of(Kind.SYSTEM);
      }
    }
    if (SuperImg.isGpt(f) || SuperImg.is(f)) return of(Kind.ROM);
    return of(maker(RomName.of(name)) && RomFs.kind(f).isEmpty() ? Kind.ROM : Kind.SYSTEM);
  }

  private static RomLook bag(Bag b, IsSystem sys, Guard g) throws IOException {
    RomPick p = new RomPick(b, g);
    if (p.secret || p.maker()) return of(Kind.ROM);
    List<String> names = new ArrayList<>();
    boolean system = false;
    for (Bag.Item i : b.items) {
      names.add(i.name);
      system |= sys.test(i.name, i.size);
    }
    return system ? of(Kind.SYSTEM) : p.inner.isEmpty() ? new RomLook(Kind.NOTHING, names) : of(Kind.ROM);
  }

  /** 看名字就是厂商的包才有的 */
  private static boolean maker(RomName n) {
    switch (n.kind) {
      case PAYLOAD:
      case SUPER:
      case DAT:
      case LIST:
      case AP:
      case CSC:
      case HOME_CSC:
      case SAM:
      case LOCKED:
      case SUPERMAP:
      case RAWPROGRAM:
        return true;
      case ARCHIVE:
        return n.likely;
      default:
        return false;
    }
  }

  /** 这一项说明是哪一种；说明不了是 NOTHING */
  private static Kind entry(String name, long size, IsSystem sys) {
    return maker(RomName.of(name)) ? Kind.ROM : sys.test(name, size) ? Kind.SYSTEM : Kind.NOTHING;
  }

  private static final class Found extends IOException {
    final Kind kind;

    Found(Kind kind) {
      this.kind = kind;
    }
  }

  /** 顺着读：把外面的压缩一层层去掉，看里面开头是什么；tar 看前面几项 */
  private static RomLook stream(InputStream raw, String name, IsSystem sys, Guard g, int depth) throws IOException {
    BufferedInputStream in = Unpack.buffer(raw);
    byte[] h;
    try {
      h = Unpack.peek(in);
      Unpack.Kind k = Unpack.kind(h);
      if (k != Unpack.Kind.NONE) return depth > 4 ? of(Kind.SYSTEM) : stream(Unpack.open(k, in, g), name, sys, g, depth + 1);
    } catch (RomException e) {
      if (e.stops()) throw e;
      return of(maker(RomName.of(name)) ? Kind.ROM : Kind.SYSTEM);
    }
    if (Unpack.starts(h, 'C', 'r', 'A', 'U') || Unpack.starts(h, 'O', 'P', 'P', 'O', 'E', 'N', 'C') || depth > 0 && Bag.is(h) || UpdateApp.is(h)) return of(Kind.ROM);
    if (Tar.is(h)) return tar(in, name, sys, g);
    byte[] x = Unpack.head(h);
    return of(Unpack.isSuper(x) || Unpack.isGpt(x) || maker(RomName.of(name)) && Unpack.fs(x).isEmpty() ? Kind.ROM : Kind.SYSTEM);
  }

  private static RomLook tar(InputStream in, String name, IsSystem sys, Guard g) throws IOException {
    List<String> names = new ArrayList<>();
    if (maker(RomName.of(name.replaceAll("(?i)" + RomName.PACKED, "")))) return of(Kind.ROM);  // AP_….tar.md5
    boolean[] script = {false};
    try {
      long[] got = {0};
      Bag.tar(in, g, (i, x) -> {
        names.add(i.name);
        script[0] |= RomName.of(i.name).kind == RomName.Kind.SIGN;  // 小米的 .tgz：flash_all 在最前面
        Kind k = script[0] && i.name.contains("images/") ? Kind.ROM : entry(i.name, i.size, sys);
        if (k != Kind.NOTHING) throw new Found(k);
        if ((got[0] += i.size) > HEAD) throw new Found(script[0] ? Kind.ROM : Kind.SYSTEM);
      });
    } catch (Found f) {
      return of(f.kind);
    } catch (RomException e) {
      if (e.stops()) throw e;
      return of(script[0] ? Kind.ROM : Kind.SYSTEM);
    }
    return script[0] ? of(Kind.ROM) : new RomLook(Kind.NOTHING, names);
  }

  /** 顺着读最多看这么多：再往后都是网络流量 */
  private static final long HEAD = 64L << 20;

  /** 只能从头读的（多半在网盘里）：看开头，zip 就看前面几项。整包看完一样也没有的是 NOTHING；没看完、看不出来的当成系统文件，导入时会说清楚 */
  public static RomLook head(InputStream raw, String name, IsSystem sys) throws IOException {
    BufferedInputStream in = new BufferedInputStream(raw, 1 << 16);
    in.mark(16);
    byte[] h = new byte[4];
    int n = Unpack.full(in, h, 0, 4);
    in.reset();
    if (n < 4 || h[0] != 'P' || h[1] != 'K') return stream(in, name, sys, new Guard(LIMIT_MS), 0);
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
