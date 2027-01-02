package com.xycs.vmbench;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * GPU 直通的第二种驱动：手机自带的高通 Vulkan 驱动（在 {@link #proven} 的芯片上默认先用它，别的是试验，android/docs/gpu-adreno.md）。这里是开机前看手机上那五个文件能不能用，
 * 和开机时听包装驱动（android/gpu/adreno/hal.c）说做到了哪一步。不依赖 Android，没在手机上跑过。
 *
 * <p>厂商文件每次开机从这部手机的 /vendor 现读，只进那一次的 ramdisk（App 私有目录），虚拟机停了就删；不改内容，不进备份、日志和安装包。
 */
final class GpuAdreno {
  static final String TITLE = "手机自带驱动（试验）", TURNIP_NAME = "Turnip";
  /** 我们自己的小库（android/build-app.sh），在虚拟机里是 /gpu/adreno/ */
  static final String SHIMS = "adreno.cpio", GUEST = "gpu/adreno/";
  /** 内核按哪张规则表放行（补丁 0230）；在附加内核参数里写同名的可以换掉 */
  static final String PROFILE_ARG = "kgslpt_profile=qcom";

  /** 手机上的哪几个文件，相对 /vendor/lib64 */
  static final List<String> FILES = Arrays.asList("hw/vulkan.adreno.so", "libgsl.so", "libadreno_utils.so", "libllvm-glnext.so", "libllvm-qgl.so");
  /** 它们要的别的库里，虚拟机能给的：系统自带的，和我们的小库。没见过的不挡（{@link Check#odd}）：虚拟机里多半也有，真没有的话包装驱动加载时会说 */
  private static final Set<String> KNOWN = new HashSet<>(Arrays.asList(
      "libc.so", "libm.so", "libdl.so", "libc++.so", "liblog.so", "libz.so", "libcutils.so", "libsync.so", "libdmabufheap.so", "libnativewindow.so", "libhardware.so", "libbase.so",
      "libhidlbase.so", "libutils.so", "libbinder_ndk.so", "libvndksupport.so", "android.hardware.graphics.mapper@2.0.so", "android.hardware.graphics.mapper@3.0.so",
      "android.hardware.graphics.mapper@4.0.so", "android.hardware.graphics.allocator-V2-ndk.so", "libmapperutils.so", "vendor.qti.hardware.display.mapper@2.0.so",
      "vendor.qti.hardware.display.mapper@3.0.so", "vendor.qti.hardware.display.mapper@4.0.so", "vendor.qti.hardware.display.mapperextensions@1.1.so",
      "libgsl.so", "libadreno_utils.so", "libllvm-glnext.so", "libllvm-qgl.so"));
  private static final long MAX = 96L << 20;

  private GpuAdreno() {}

  /** 测试用：换掉手机报的芯片型号 */
  static String socForTest;

  /**
   * 这颗芯片上真用过、能正常用的：打开直通时就先用它，不行再自己换回 Turnip。骁龙 8 Elite（Adreno 830）在安卓 17 和一加 OxygenOS 16 上画面正常，
   * 一加上 Turnip 的花屏也没了（2027-01-02）。第二代骁龙 8（Adreno 740）以前进不了系统，v185 补了它要的接口，还没在手机上试过，所以别的芯片照旧先用 Turnip，想试的自己选
   */
  static boolean proven() {
    String s = socForTest != null ? socForTest : android.os.Build.VERSION.SDK_INT >= 31 ? android.os.Build.SOC_MODEL : null;
    return s != null && s.startsWith("SM8750");
  }

  /** 打开直通时先用哪个驱动 */
  static String first() {
    return proven() ? GpuPass.ADRENO : GpuPass.TURNIP;
  }

  // ---- 开机前：手机上的文件 ----

  static final class Check {
    /** 用不了的原因；null = 可以试 */
    final String why;
    /** 五个文件的 build-id 连在一起：手机升级换了驱动就不一样，以前记的「没成」不算 */
    final String build;
    /** 虚拟机里的路径 → 手机上的文件 */
    final Map<String, File> files = new LinkedHashMap<>();
    /** 它们要的库里没见过的（「库名（哪个文件要的）」），全列出来，一趟就看得全 */
    final List<String> odd = new ArrayList<>();

    private Check(String why, String build) {
      this.why = why;
      this.build = build;
    }

    /** 接在「用手机自带的驱动」「… 开机」后面；都见过是空串 */
    String oddText() {
      return odd.isEmpty() ? "" : "（要的库里没见过：" + String.join("、", odd) + "）";
    }
  }

  /** lib = 手机的 /vendor/lib64。只读每个文件的头和动态段。shims = 安装包里有没有我们的小库 */
  static Check check(File lib, boolean shims) {
    if (!shims) return new Check("这个安装包里没有这种驱动要的小库", "");
    StringBuilder build = new StringBuilder();
    Map<String, File> files = new LinkedHashMap<>();
    Map<String, List<String>> odd = new LinkedHashMap<>();
    for (String path : FILES) {
      File f = new File(lib, path);
      String name = f.getName();
      if (!f.isFile()) return new Check(path.equals(FILES.get(0)) ? "手机里没有高通的 Vulkan 驱动" : "手机里没有 " + name, "");
      try {
        Elf e = Elf.read(f);
        if (!name.equals(e.soname)) return new Check(name + " 的名字对不上（" + GpuPass.clean(e.soname) + "）", "");
        for (String n : e.needed) if (!KNOWN.contains(n)) odd.computeIfAbsent(GpuPass.clean(n), k -> new ArrayList<>()).add(name);
        build.append(build.length() > 0 ? "," : "").append(e.buildId);
      } catch (IOException | RuntimeException e) {
        return new Check(name + " 读不了（" + GpuPass.clean(String.valueOf(e.getMessage())) + "）", "");
      }
      files.put(GUEST + name, f);
    }
    Check c = new Check(null, build.toString());
    c.files.putAll(files);
    for (Map.Entry<String, List<String>> o : odd.entrySet()) c.odd.add(o.getKey() + "（" + String.join("、", o.getValue()) + "）");
    return c;
  }

  /** 一个 64 位 ARM 的动态库：名字、要哪些库、build-id。什么都可能是坏的，所以每个偏移都核对 */
  static final class Elf {
    String soname = "", buildId = "";
    final List<String> needed = new ArrayList<>();

    static Elf read(File f) throws IOException {
      try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
        long len = r.length();
        if (len < 64 || len > MAX) throw new IOException("大小不对");
        ByteBuffer h = at(r, 0, 64);
        if (h.getInt(0) != 0x464c457f || h.get(4) != 2 || h.get(5) != 1 || h.getShort(16) != 3 || h.getShort(18) != 183) throw new IOException("不是 64 位 ARM 的库");
        int n = h.getShort(56) & 0xffff;
        if (h.getShort(54) != 56 || n == 0 || n > 64) throw new IOException("段表不对");
        ByteBuffer ph = at(r, h.getLong(32), n * 56);
        Elf e = new Elf();
        long dyn = -1, dynLen = 0;
        for (int i = 0; i < n; i++) {
          int p = i * 56, type = ph.getInt(p);
          long off = ph.getLong(p + 8), size = ph.getLong(p + 32);
          if (type == 2) {
            dyn = off;
            dynLen = size;
          } else if (type == 4 && size > 0 && size <= 4096 && e.buildId.isEmpty()) e.buildId = note(at(r, off, (int) size));
        }
        if (dyn < 0 || dynLen <= 0 || dynLen > 64 << 10) throw new IOException("没有动态段");
        ByteBuffer d = at(r, dyn, (int) dynLen);
        List<Long> want = new ArrayList<>();
        long str = -1, strLen = 0, so = -1;
        for (int i = 0; i + 16 <= dynLen; i += 16) {
          long tag = d.getLong(i), v = d.getLong(i + 8);
          if (tag == 0) break;
          if (tag == 1) want.add(v);
          else if (tag == 5) str = v;
          else if (tag == 10) strLen = v;
          else if (tag == 14) so = v;
        }
        // 动态段里写的是内存地址，换成文件里的位置
        long at = -1;
        for (int i = 0; i < n; i++) {
          int p = i * 56;
          long va = ph.getLong(p + 16);
          if (ph.getInt(p) == 1 && str >= va && str - va < ph.getLong(p + 32)) at = ph.getLong(p + 8) + (str - va);
        }
        if (at < 0 || strLen <= 0 || strLen > 8 << 20) throw new IOException("没有名字表");
        byte[] names = at(r, at, (int) strLen).array();
        if (so >= 0) e.soname = text(names, so);
        for (long w : want) e.needed.add(text(names, w));
        return e;
      }
    }

    private static ByteBuffer at(RandomAccessFile r, long off, int n) throws IOException {
      if (off < 0 || off > r.length() - n) throw new IOException("文件不完整");
      byte[] b = new byte[n];
      r.seek(off);
      r.readFully(b);
      return ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static String text(byte[] b, long at) throws IOException {
      if (at < 0 || at >= b.length) throw new IOException("名字的位置不对");
      int e = (int) at;
      while (e < b.length && b[e] != 0) e++;
      return new String(b, (int) at, e - (int) at, StandardCharsets.UTF_8);
    }

    private static String note(ByteBuffer b) {
      for (int p = 0; p + 12 <= b.capacity(); ) {
        int n = b.getInt(p), d = b.getInt(p + 4), type = b.getInt(p + 8);
        if (n < 0 || d < 0 || n > 4096 || d > 4096) break;
        int at = p + 12 + (n + 3 & ~3), next = at + (d + 3 & ~3);
        if (at + d > b.capacity()) break;
        if (type == 3 && n == 4 && b.getInt(p + 12) == 0x554e47) {
          StringBuilder s = new StringBuilder();
          for (int i = 0; i < d; i++) s.append(String.format(java.util.Locale.ROOT, "%02x", b.get(at + i)));
          return s.toString();
        }
        p = next;
      }
      return "";
    }
  }

  // ---- 开机时：包装驱动说的话 ----

  /** 图形服务以外的程序，这么久里有这么多次丢了显卡才算它不行 */
  static final int LOST = 3;
  static final long LOST_MS = 300_000;
  private static final Pattern SAID = Pattern.compile("kgslpt: note of pid \\d+ \\(.{0,32}?\\) of \\d+: vmadreno: (\\S+) (.*)$");
  private static final Pattern REFUSED = Pattern.compile("kgslpt: qcom refused (cmd=\\S+ (\\S+) why=\\S+)(.*)$");
  /** 每条都一样的、是 0 的不抄：摘要里地方不多 */
  private static final Pattern DULL = Pattern.compile(" (?:err|pid)=\\S+| (?:arg|list|aux)=0x0(?= |$)");
  /** 内核一次开机最多说这么多种（补丁 0230 的 KGSLPT_REFUSALS） */
  private static final int REFUSALS = 64;
  /** 摘要里最多给这么多字 */
  private static final int DETAILS = 2400;
  /** 别的程序出错的原因留几种 */
  private static final int REASONS = 3;
  /** 这几种被拒，驱动多半就用不了：说原因时先说它们，摘要里也排前面 */
  private static final List<String> VITAL = Arrays.asList("GPU_COMMAND", "DRAWCTXT_CREATE", "GPUOBJ_ALLOC", "GPUOBJ_IMPORT");
  private static final Pattern FAIL = Pattern.compile("^ok=(\\S*) fail=(\\S+) r=(-?\\d+) why=(.*)$");
  private static final String SF = "surfaceflinger";
  /** 「名字」是它的：虚拟机开完机以后截屏看的那一眼说的（vinit.c 的 gpu_look_rc），不是哪个程序 */
  private static final String SCREEN = "screen";
  /** 缓冲的形状最多留几种（包装驱动自己也只说这么多） */
  private static final int SHAPES = 6;

  /** 一次开机。桌面归图形服务画，所以它那几步单独记 */
  static final class Progress {
    private String device = "", driver = "", step, why;
    private boolean loaded, ready, buffer, frame;
    private int apps, lost, refusals;
    /** 驱动接手、第一块缓冲、第一帧、出错各在虚拟机开机第几秒 */
    private double readyAt, bufferAt, frameAt, whyAt;
    private String odd = "";
    /** 接手前试画的一块：ok、bad:错了几个点、skip:没试成；开完机截屏看的：ok、black、空 = 没说 */
    private String draw = "", screen = "";
    /** 驱动给每种缓冲定的形状 */
    private final Set<String> shapes = new LinkedHashSet<>();
    /** 内核按规则没放行的命令：哪种、为什么 → 带的是什么。一种不落，一趟真机就看得全 */
    private final Map<String, Set<String>> refused = new LinkedHashMap<>();
    /** 最近一条没放行的，和 {@link #VITAL} 里最近的一条：驱动说不清为什么时，多半就是它 */
    private String last = "", vital = "";
    /** 图形服务以外的程序：原因 → 头一个碰到的 */
    private final Map<String, String> others = new LinkedHashMap<>();
    private boolean news;
    private final java.util.ArrayDeque<Double> when = new java.util.ArrayDeque<>();

    /** 控制台的一行。返回不行的原因；没事、或者已经说过是 null */
    synchronized String line(String raw, double sec) {
      if (raw.contains("kgslpt: qcom refused ")) {
        Matcher m = REFUSED.matcher(raw);
        if (m.find()) refuse(GpuPass.clean(m.group(1)), m.group(2), cut(GpuPass.clean(DULL.matcher(m.group(3)).replaceAll(""))));
        return null;
      }
      if (!raw.contains("vmadreno: ")) return null;
      Matcher m = SAID.matcher(raw);
      if (!m.find()) return null;
      boolean sf = m.group(1).equals(SF);
      String s = m.group(2), who = GpuPass.clean(m.group(1));
      if (s.startsWith("lost at=")) {
        String at = GpuPass.clean(s.substring(8));
        lost++;
        news = true;
        if (sf) return fail(sec, "lost", "图形服务用着的时候显卡出错了（" + at + "）" + also());
        when.addLast(sec);
        while (sec - when.peekFirst() > LOST_MS / 1000.0) when.removeFirst();
        return when.size() < LOST ? null : fail(sec, "lost", who + " 这些程序在 " + LOST_MS / 60_000 + " 分钟里有 " + LOST + " 次显卡出错（" + at + "）" + also());
      }
      if (who.equals(SCREEN)) return ready ? screen(sec, s.trim()) : null;  // 图形服务早就是 Turnip 在画的，不怪它
      if (s.startsWith("badshape ")) {
        if (!sf) return other(who, s);
        return fail(sec, "buffer", "驱动给画面缓冲定的行距和真的不一样，会画歪、画黑（" + GpuPass.clean(s) + "）" + also());
      }
      // 接手以后建设备、提交没成：命令没到显卡，画面出不来。别的程序的只记下
      if (s.startsWith("submit r=") || s.startsWith("device r=") && !s.equals("device r=0")) {
        if (!sf) return other(who, s);
        boolean submit = s.startsWith("submit");
        return fail(sec, submit ? "submit" : "open", (submit ? "图形服务交给显卡的画面没被收下" : "驱动打不开显卡") + "（" + GpuPass.clean(s) + "）" + also());
      }
      Matcher f = FAIL.matcher(s);
      if (f.matches()) {
        if (!sf) {
          apps++;
          return other(who, f.group(2) + " r=" + f.group(3) + " " + f.group(4));
        }
        loaded = Arrays.asList(f.group(1).split(",")).contains("hmi");
        return fail(sec, f.group(2), stepText(f.group(2)) + "（" + GpuPass.clean(f.group(2) + (f.group(3).equals("0") ? "" : " r=" + f.group(3)) + (f.group(4).isEmpty() ? "" : " " + f.group(4))) + "）" + also());
      }
      if (!sf) return null;
      if (s.startsWith("ok=all ")) {
        loaded = ready = news = true;
        readyAt = sec;
        int v = s.indexOf(" v="), d = s.indexOf(" device=");
        if (v > 0) driver = GpuPass.clean(s.substring(v + 3).split(" ", 2)[0]);
        if (d > 0) device = GpuPass.clean(s.substring(d + 8));
        int w = s.indexOf(" draw=");
        if (w > 0) draw = GpuPass.clean(s.substring(w + 6).split(" ", 2)[0]);
      } else if (s.startsWith("buf ")) {
        buffer = news = true;
        bufferAt = sec;
        shape(s.substring(4));
      } else if (s.startsWith("shape ")) {
        shape(s.substring(6));
      } else if (s.startsWith("image ") && !s.contains(" r=0 ")) {
        return fail(sec, "buffer", "图形服务的画面缓冲用不了（" + GpuPass.clean(s) + "）" + also());
      } else if (s.startsWith("image ") || s.startsWith("ahb ")) {
        odd = GpuPass.clean(s);  // 个别格式的缓冲它不认，不一定碍事：只写进摘要
        news = true;
      } else if (s.equals("firstframe")) {
        frame = news = true;
        frameAt = sec;
      }
      return null;
    }

    private void shape(String s) {
      if (s.contains(" pitch=") && shapes.size() < SHAPES) shapes.add(cut(GpuPass.clean(s)));
      news = true;
    }

    /** 开完机以后看的那一眼。全黑和丢了显卡一样处理：图形服务自己不知道，只能替用户重启 */
    private String screen(double sec, String s) {
      if (!s.equals("ok") && !s.equals("black")) return null;
      screen = s;
      news = true;
      return s.equals("ok") ? null : fail(sec, "black", "到了桌面，可是画面一直是全黑的" + also());
    }

    private void refuse(String what, String cmd, String with) {
      Set<String> l = refused.get(what);
      if (l != null && l.contains(with) || refusals == REFUSALS) return;
      if (l == null) refused.put(what, l = new LinkedHashSet<>());
      l.add(with);
      refusals++;
      last = what + " " + with;
      if (VITAL.contains(cmd)) vital = last;
      news = true;
    }

    private String other(String who, String why) {
      if (others.size() < REASONS) others.putIfAbsent(cut(GpuPass.clean(why)), who);
      news = true;
      return null;
    }

    private static String cut(String s) {
      return LogDigest.cut(s, 120);
    }

    /** 从上次问到现在，{@link #summary} 或 {@link #details} 有没有变 */
    synchronized boolean takeNews() {
      boolean n = news;
      news = false;
      return n;
    }

    /** 是用着用着出错的（显卡出错、画面全黑），不是一开始就没用上：到了桌面也要替用户重启 */
    synchronized boolean lost() {
      return "lost".equals(step) || "black".equals(step);
    }

    /**
     * 驱动接手以后才坏的（缓冲、提交、建设备、显卡出错、全黑）：那句原因；没有是 null。试画画错的也算：图形服务自己换成了 Turnip，
     * 可是别的程序不试画，还会用它，画出来一样是错的，所以也要马上重启
     */
    synchronized String dead() {
      return "buffer".equals(step) || "submit".equals(step) || "open".equals(step) || "pitch".equals(step) || "draw".equals(step) || lost() ? why : null;
    }

    private String also() {
      return last.isEmpty() ? "" : "；内核没放行 " + (vital.isEmpty() ? last : vital);
    }

    private String fail(double sec, String step, String why) {
      news = true;
      // 提交、缓冲有一次没成，后来真丢了显卡、画面全黑：说后面这个更要紧的
      if (this.why != null && !((step.equals("lost") || step.equals("black")) && dead() != null && !lost())) return null;
      whyAt = sec;
      this.step = step;
      this.why = why;
      return why;
    }

    /** 一句话，进诊断摘要；每一步后面是虚拟机开机第几秒。ended = 已经因为别的没成（图形服务反复退出之类） */
    synchronized String summary(String ended) {
      boolean[] ok = {loaded, ready, ready, buffer, frame};
      String[] names = {"加载", "实例", "设备", "缓冲", "第一帧"};
      double[] at = {0, 0, readyAt, bufferAt, frameAt};  // 前三步是一行说的
      if (!ready && step != null && !step.equals("instance") && loaded) ok[1] = true;
      StringBuilder b = new StringBuilder("手机自带驱动：");
      int i = 0;
      while (i < ok.length && ok[i]) b.append(i > 0 ? " " : "").append(names[i]).append('✓').append(at(at[i++]));
      String w = why != null ? why : ended;
      if (i < ok.length) b.append(i > 0 ? " " : "").append(names[i]).append(w == null ? "…" : "✗").append(w == null ? "" : at(whyAt));
      else if (why != null) b.append(" 后来✗").append(at(whyAt));
      if (w != null) b.append("（").append(w).append("）");
      if (why != null && !ready) b.append("，已改用 Turnip");  // 包装驱动自己换的，不用等重启
      if (!device.isEmpty()) b.append("；").append(device).append("，驱动 ").append(driver);
      if (!draw.isEmpty() && !draw.equals("ok")) b.append("；试画：").append(draw);
      if (screen.equals("ok")) b.append("；到桌面后看过，不是全黑");
      if (apps > 0) b.append("；").append(apps).append(" 个程序自己换成了 Turnip");
      if (lost > 0 && !"lost".equals(step)) b.append("；有 ").append(lost).append(" 次显卡出错");
      if (!odd.isEmpty()) b.append("；有的缓冲不认：").append(odd);
      if (why == null) b.append(also());
      return b.toString();
    }

    private static String at(double sec) {
      return sec <= 0 ? "" : String.format(java.util.Locale.ROOT, " %.1fs", sec);
    }

    /** 摘要里接在那一句后面的几行，每行前面带换行：内核没放行的全部，别的程序出错的原因。都没有是空串 */
    synchronized String details() {
      StringBuilder b = new StringBuilder();
      if (!shapes.isEmpty()) b.append("\n画面缓冲（行距是 驱动定的/真正的）：").append(String.join("；", shapes));
      if (refusals > 0) b.append("\n内核没放行的 ").append(refusals).append(" 种：");
      int left = refusals;
      for (boolean first : new boolean[] {true, false})
        for (Map.Entry<String, Set<String>> r : refused.entrySet()) {
          if (VITAL.contains(r.getKey().split(" ")[1]) != first) continue;
          String sep = "\n  " + r.getKey() + "：";
          for (String with : r.getValue()) {
            if (b.length() > DETAILS) break;
            b.append(sep).append(with);
            sep = "；";
            left--;
          }
        }
      if (left > 0) b.append("\n  还有 ").append(left).append(" 种没列");
      if (!others.isEmpty()) b.append("\n别的程序出的错（前 ").append(REASONS).append(" 种）：");
      for (Map.Entry<String, String> o : others.entrySet()) b.append("\n  ").append(o.getValue()).append("：").append(o.getKey());
      return b.toString();
    }
  }

  private static String stepText(String step) {
    switch (step) {
      case "instance": return "驱动起不来";
      case "device": case "name": return "驱动没认出显卡";
      case "create": return "驱动打不开显卡";
      case "pitch": return "驱动把画面缓冲的行距弄错了";
      case "draw": return "让驱动试画一块，画出来不对";
      default: return "驱动在虚拟机里加载不了";
    }
  }

  /** 图形服务那一行说明画面真是手机自带的驱动画的 */
  static boolean glesLine(String l) {
    return l.contains("GLES:") && l.contains("Adreno") && !l.contains("Turnip");
  }

  /** 现场（{@link GpuPass#LIVE_SCRIPT} 的输出）里桌面是谁画的，一行；没问到是空串 */
  static String drawnBy(String out) {
    for (String l : out == null ? new String[0] : out.split("\n"))
      if (l.contains("GLES:")) return glesLine(l) ? "桌面是手机自带的驱动画的\n" : "桌面不是手机自带的驱动画的\n";
    return "";
  }
}
