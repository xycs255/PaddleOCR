package com.xycs.vmbench.rom;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.List;

/**
 * ROM 检查：读用户选的刷机包，说出是什么系统、有哪些分区、缺什么。不开机、不写任何文件、不联网。
 * 这个包（com.xycs.vmbench.rom）不用安卓的类，电脑上的命令行（tools/RomCheckCli.java）跑的是同一份。
 *
 * <p>用法：一次检查新建一个，在后台线程调 {@link #run}；别的线程调 {@link #cancel}。不要用中断线程来取消，那会把文件通道关掉。
 * content Uri：openFileDescriptor(uri, "r")，再用 ParcelFileDescriptor.AutoCloseInputStream 的 getChannel()。
 *
 * <p>内存：解开的块都在一个 {@link #CACHE} 字节的缓存里；目录的清单和压缩索引另有 12 MB（{@link Cache.Keep}）。
 * 这两样以外，同时最多还有：压缩的一段、解开的一段（各不超过 16 MB）、解压用的字典（不超过 20 MB）；正在看的一个
 * 文本文件或 libui（不超过 8 MB）；包自己的目录或清单（不超过 16 MB）；查出来的名单。真的包一段是 2 MB，
 * 给 64 MB 够用（tools/romcheck.sh 就只给这么多）；每段都是 16 MB 的包要 80 MB 左右。故意做坏的包会多一些，
 * 但每一样都有上限，见 RomHostileTest。
 */
public final class RomCheck {
  /** 解开的块最多留这么多 */
  public static final long CACHE = 32L << 20;
  /** 最多查多久 */
  public static final long LIMIT_MS = 20 * 60000L;

  /** 在调 run 的那个线程上回调。percent 只增不减，0 到 100 */
  public interface Progress {
    void step(String what, int percent);
  }

  private final Guard guard;
  final Cache cache;
  private final StringBuilder seen = new StringBuilder();

  public RomCheck() {
    this(CACHE, LIMIT_MS);
  }

  RomCheck(long cacheBytes, long limitMs) {
    guard = new Guard(limitMs);
    cache = new Cache(cacheBytes);
  }

  /** 尽快停下，run 会抛 {@link RomException.Kind#CANCELLED}。哪个线程都能调 */
  public void cancel() {
    guard.cancel();
  }

  /** 认格式时看到了什么：大小、压缩包里有哪些文件、payload 的清单。没查成时给「复制」用；没有用户的文件名。run 结束以后再调 */
  public String seen() {
    return seen.length() > 8000 ? seen.substring(0, 8000) + "……\n" : seen.toString();
  }

  public RomReport run(File f, Progress p) throws RomException {
    try (FileInputStream in = new FileInputStream(f)) {
      return run(in.getChannel(), f.getName(), p);
    } catch (RomException e) {
      throw e;
    } catch (IOException e) {
      throw new RomException(RomException.Kind.NOT_SEEKABLE, "打不开这个文件");
    }
  }

  /**
   * @param ch 能随机读的文件通道，由调用的人关
   * @param name 文件名，只看扩展名来认加密包，不会写进结果
   * @param progress 可以是 null
   */
  public RomReport run(FileChannel ch, String name, final Progress progress) throws RomException {
    return run(java.util.Collections.singletonList(new RomInput(name, ch)), null, progress);
  }

  /**
   * 一次选的几个文件。里面压缩着的抛 {@link RomException.Kind#UNPACK}：用 {@link RomStage} 解开，再拿解出来的文件来查一次。
   *
   * @param from 这些文件是它解出来的；不是就是 null
   */
  public RomReport run(List<RomInput> in, RomStage from, final Progress progress) throws RomException {
    long t = System.nanoTime();
    try {
      final int[] last = {-1};
      final String[] said = {""};
      RomFacts.Step st = (what, pct) -> {
        int v = Math.max(last[0], Math.min(100, pct));
        if (v == last[0] && what.equals(said[0])) return;
        last[0] = v;
        said[0] = what;
        if (progress != null) progress.step(what, v);
      };
      st.step("认格式", 0);
      RomPackage pkg = RomPackage.open(in, cache, guard, seen);
      if (from != null) {  // 解开以后看不出原来是什么包
        if (!from.format.isEmpty()) pkg.format = from.format;
        for (java.util.Map.Entry<String, String> e : from.meta.entrySet()) pkg.meta.putIfAbsent(e.getKey(), e.getValue());
      }
      st.step("读分区", 5);
      RomFacts f = new RomFacts(pkg, guard, st);
      f.gather();
      List<RomReport.Item> items = RomRules.run(f, RomRules.TABLE);
      RomReport.Result r = RomRules.result(items, RomRules.TABLE);
      guard.tick();
      st.step("完成", 100);
      long ms = (System.nanoTime() - t) / 1000000;
      RomReport rep = report(f, items, r, ms);
      RomSlot slot = RomSlot.of(f, rep);
      slot.spare(pkg, from);
      if (!slot.spare().isEmpty()) rep = report(f, items, r, ms, slot.spare());  // 固件之类，检查时没看
      rep.slot = slot;
      return rep;
    } catch (RomException e) {
      throw e;
    } catch (OutOfMemoryError e) {
      throw RomException.big("内存不够，查不了这个包");
    } catch (IOException | RuntimeException | StackOverflowError e) {
      throw new RomException(RomException.Kind.BROKEN, "这个包读到一半读不下去了，可能没下完整");
    }
  }

  static RomReport report(RomFacts f, List<RomReport.Item> items, RomReport.Result r, long ms) {
    return report(f, items, r, ms, java.util.Collections.emptyMap());
  }

  private static RomReport report(RomFacts f, List<RomReport.Item> items, RomReport.Result r, long ms, java.util.Map<String, Long> more) {
    List<RomReport.Part> parts = new ArrayList<>();
    java.util.Set<String> has = new java.util.HashSet<>();
    for (String n : f.pkg.parts.keySet()) has.add(RomName.tidy(n));
    for (RomPackage.Part p : f.pkg.parts.values()) parts.add(new RomReport.Part(p.name, p.size, p.kind, f.used(p), !f.unknown.contains(p.name)));
    for (java.util.Map.Entry<String, Long> e : more.entrySet()) if (!has.contains(e.getKey())) parts.add(new RomReport.Part(e.getKey(), e.getValue(), "", false, true));
    String rel = f.prop("ro.build.version.release");
    if (rel.isEmpty()) rel = f.prop("ro.system.build.version.release");
    String android = f.sdk == 0 ? "不确定" : "安卓 " + (rel.isEmpty() ? "?" : clean(rel)) + "（API " + f.sdk + "）";
    return new RomReport(r, RomRules.headline(r, items), system(f), model(f), android, f.sdk, f.pkg.format, RomRules.bytes(f), parts, items, ms);
  }

  private static String system(RomFacts f) {
    String[] m = f.maker();
    if (m != null) return m[0] + " " + clean(m[1]);
    return f.google() ? "安卓原版（" + clean(f.prop("ro.system.build.fingerprint")) + "）" : "";
  }

  private static String model(RomFacts f) {
    // 直接写了 ro.product.model 的最准（OPLUS 写在 my_manifest 里）；没写时开机从 product 那几个里挑
    for (String k : new String[] {"ro.product", "ro.product.product", "ro.product.odm", "ro.product.vendor", "ro.product.system"}) {
      String m = f.prop(k + ".model"), b = f.prop(k + ".brand");
      if (!m.isEmpty() && !RomKnow.NO_MODEL.contains(m.toLowerCase(java.util.Locale.ROOT))) return clean((b.isEmpty() ? "" : b + " ") + m);
    }
    String d = f.pkg.meta.get("pre-device");
    return d == null ? "" : clean(d);
  }

  private static String clean(String s) {
    s = RomReport.plain(s).trim();
    return s.length() > 100 ? s.substring(0, 100) : s;
  }
}
