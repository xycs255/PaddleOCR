package com.xycs.vmbench;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 开不到桌面时崩的是什么：从取到的崩溃记录（{@link Tombstones}）里找开机少不了的那几个进程，看是不是每次都一样、调用栈里有没有图形的东西。
 * 只有纯逻辑。栈里没有图形、每次又都一样，换图形方式就没有用；认不出来就说不知道，照原来的办法一样样换。
 */
final class CrashBlame {
  /** UNKNOWN = 没有记录，或者每次不一样；SYSTEM = 和图形没有关系；GRAPHICS = 栈里有图形的库 */
  enum Where { UNKNOWN, SYSTEM, GRAPHICS }

  static final CrashBlame NONE = new CrashBlame(Where.UNKNOWN, "", "", "", false);
  /** 反复退出时，最近这么多次都一样才算「每次都一样」（init 拉起第 {@link LogDigest.Loops#N} 次时，最后那次的记录可能还没取到） */
  static final int SAME = LogDigest.Loops.N - 1;
  /** 比几帧：再往外多半是 ART 和消息循环，JIT 编没编过都会不一样 */
  private static final int KEY = 4;

  final Where where;
  /** 崩的进程；没有是空串 */
  final String process;
  /** 给人看的：在哪个库的哪个函数、说了什么 */
  final String text;
  /** 两次是不是同一处，看它 */
  final String key;
  /** 是访问内存出的错，不是程序自己中止的 */
  final boolean memory;

  private CrashBlame(Where where, String process, String text, String key, boolean memory) {
    this.where = where;
    this.process = process;
    this.text = text;
    this.key = key;
    this.memory = memory;
  }

  private static final Pattern FRAME = Pattern.compile("#\\d+ pc ([0-9a-f]+)  (.+?)(?: \\(deleted\\))?(?: \\(offset 0x[0-9a-f]+\\))?(?: \\((.+)\\+\\d+\\))?(?: \\(BuildId: [^)]*\\))?");
  /** 只是把程序中止掉、不说明问题的库 */
  private static final Pattern PLUMBING = Pattern.compile("libc\\.so|libbase\\.so|liblog\\.so|libc\\+\\+(?:abi)?\\.so|linker64");
  private static final Pattern GFX = Pattern.compile("libGLES.*|libEGL.*|libvulkan.*|vulkan\\..*|.*gralloc.*|mapper\\..*|libui\\.so|libgui\\.so|libhwui\\.so|libskia.*|librenderengine.*"
      + "|(?:lib)?surfaceflinger.*|.*composer.*|android\\.hardware\\.graphics\\..*|libOpenglSystemCommon.*|lib_renderControl.*|libnativewindow\\.so|libminigbm.*|libgbm.*|.*turnip.*|.*freedreno.*|libgsl\\.so|libllvm-(?:glnext|qgl)\\.so|libadreno_utils\\.so");
  private static final Pattern JAVA_GFX = Pattern.compile("SurfaceControl|SurfaceFlinger|GraphicBuffer|HardwareRenderer|ThreadedRenderer|android\\.opengl|\\bEGL|gralloc");

  /** 这一次是不是停在图形的库里 */
  static boolean graphics(Tombstones.Crash c) {
    return of(c).where == Where.GRAPHICS;
  }

  /** 服务 → 它跑的进程（墓碑里的名字）。zygote 是因为 system_server 没了才退出的 */
  private static boolean runs(String service, String process) {
    String base = process.substring(process.lastIndexOf('/') + 1);
    if (service.startsWith("zygote")) return process.equals("system_server") || base.matches("zygote(?:32|64)?(?:_secondary)?|app_process(?:32|64)?");
    if (service.startsWith("vendor.")) return base.contains(service.contains("composer") ? "composer" : "allocator") || base.contains("gralloc");
    return base.equals(service);
  }

  /** 只崩过一次就算数的：它们一崩，整个安卓都要重来。别的（installd、netd 这些）init 会单独拉起来，说明不了虚拟机为什么停 */
  private static final String[] SERVICES = {"zygote", "surfaceflinger"};

  /**
   * service = 反复退出的那个服务，要最近 {@link #SAME} 次都崩在同一处才认；空串 = 没有反复，只看这次开机最近崩的那个（{@link #SERVICES}）。
   */
  static CrashBlame of(Tombstones.Found f, String service) {
    if (f == null) return NONE;
    boolean loop = !service.isEmpty();
    List<CrashBlame> l = new ArrayList<>();
    List<Tombstones.Crash> cs = new ArrayList<>(f.crashes);
    cs.addAll(f.older);
    for (Tombstones.Crash c : cs) {
      boolean vital = loop && runs(service, c.process);
      for (int i = 0; !loop && !vital && i < SERVICES.length; i++) vital = runs(SERVICES[i], c.process);
      if (vital) l.add(of(c));
    }
    CrashBlame b = pick(l, loop);
    if (b != NONE || loop && !service.startsWith("zygote")) return b;
    l.clear();
    for (Tombstones.JavaCrash j : f.javas) l.add(of(j));
    return pick(l, loop);
  }

  private static CrashBlame pick(List<CrashBlame> l, boolean loop) {
    if (l.size() < (loop ? SAME : 1)) return NONE;
    CrashBlame a = l.get(0);
    for (int i = 1; loop && i < SAME; i++) if (!l.get(i).key.equals(a.key)) return NONE;
    return a;
  }

  private static CrashBlame of(Tombstones.Crash c) {
    boolean gfx = c.thread.equals("RenderThread") || GFX.matcher(c.process.substring(c.process.lastIndexOf('/') + 1)).matches();  // 图形服务自己崩的，栈里不一定有图形的库
    List<String> own = new ArrayList<>();
    String any = "";
    for (String s : c.frames) {
      Matcher m = FRAME.matcher(s);
      if (!m.matches()) continue;
      String lib = m.group(2).substring(m.group(2).lastIndexOf('/') + 1), fn = m.group(3) == null ? "" : name(m.group(3));
      gfx |= GFX.matcher(lib).matches();
      String at = fn.isEmpty() ? lib + " 的 0x" + m.group(1).replaceFirst("^0+(?=.)", "") : lib + " 的 " + fn;
      if (any.isEmpty()) any = at;
      if (own.size() < KEY && !PLUMBING.matcher(lib).matches() && !(lib.startsWith("libart") && fn.contains("Abort"))) own.add(at);
    }
    if (own.isEmpty() && !any.isEmpty()) own.add(any);
    if (own.isEmpty()) return new CrashBlame(Where.UNKNOWN, c.process, "", c.process + "|" + c.signalName(), false);
    String said = c.abort.startsWith("Abort message: ") ? c.abort.substring(15).replaceAll("^'|'$", "") : "";
    return new CrashBlame(gfx ? Where.GRAPHICS : Where.SYSTEM, c.process, text(own.get(0), said), c.process + "|" + c.signalName() + "|" + own, c.signalName().matches("SIG(?:SEGV|BUS|ILL)"));
  }

  private static CrashBlame of(Tombstones.JavaCrash j) {
    String e = j.cause.isEmpty() ? j.error : j.cause, at = j.at.isEmpty() ? "" : j.at.get(0);
    if (e.isEmpty()) return new CrashBlame(Where.UNKNOWN, "system_server", "", "system_server|java", false);
    int colon = e.indexOf(": ");
    String type = colon < 0 ? e : e.substring(0, colon);
    boolean gfx = JAVA_GFX.matcher(e + "\n" + j.error + "\n" + j.at).find();
    return new CrashBlame(gfx ? Where.GRAPHICS : Where.SYSTEM, "system_server", text(at.isEmpty() ? type : at.replaceFirst("\\(.*", ""), e),
        "system_server|" + type + "|" + j.at.subList(0, Math.min(KEY, j.at.size())), false);
  }

  /** 会写进 last.log：不能带着摘要当成崩溃的字样，带了就少说一点 */
  private static String text(String at, String said) {
    String t = LogDigest.cut(at, 140);
    for (String s : new String[] {said.isEmpty() ? t : t + "（" + LogDigest.cut(said, 120) + "）", t, LogDigest.cut(at.replaceFirst(" 的 .*", ""), 60)}) if (!LogDigest.isCrash(s)) return s;
    return "";
  }

  /** C++ 的函数名去掉参数和模板，看得清是谁 */
  static String name(String fn) {
    String s = fn.replace("(anonymous namespace)::", "").replaceAll(" \\(\\.__uniq.*", "");
    int p = s.indexOf('(');
    if (p > 0) s = s.substring(0, p);
    for (String old = ""; !old.equals(s); ) s = (old = s).replaceAll("<[^<>]*>", "");
    return s.trim();
  }

  boolean known() {
    return where != Where.UNKNOWN;
  }
}
