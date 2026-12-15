package com.xycs.vmbench;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * GPU 直通 G0A 探路的判决（纯 Java，不依赖 Android，tools/GpuVerdictTest.java 用 javac 直接编）。
 *
 * <p>输入是探针输出的行，格式 {@code G0 <PASS|FAIL|INFO|SKIP> <id> [key=value ...]}（行格式契约见 android/docs/gpu-passthrough.md
 * 第 14.7 节）；这里只按 id 和 key 查表，读不到的当「未知」，永远不抛异常、不递归、字符串操作有界。
 *
 * <p>范围：只有 G0A 的行时结论最多是 PASSTHROUGH_CANDIDATE，不等于过 G0 门槛；有 {@code trace.real} 行（跑过 G0B）时 scope=G0B，
 * 另外给 display（P1 / P2 / NONE / UNKNOWN）、g0b（PASS / PARTIAL / FAIL / NA）和 fwd（OK / NEEDS_RULES / BLOCKER / NA），
 * 规则见 android/docs/gpu-passthrough.md 第 14.8.5、14.8.6 节。
 */
final class GpuVerdict {
  private GpuVerdict() {}

  static final String NO_GO = "NO_GO", GFXSTREAM_ONLY = "GFXSTREAM_ONLY", CANDIDATE = "PASSTHROUGH_CANDIDATE", UNKNOWN = "UNKNOWN";
  /** 一份输入最多看这么多行（探针自己的上限：G0A 子进程 260 行 + G0B 子进程 260 行 + 进程内约 120 行 + 追踪 80 行 + 出图 / 斜坡几十行 + Java 几行） */
  static final int MAX_LINES = 1000;
  static final int MAX_LINE = 200;

  /** 一个 id 的合并记录：同 id 多行时状态取最差（FAIL > SKIP > PASS > INFO），key 合并（后面的覆盖前面的） */
  static final class Rec {
    String status = "INFO";
    final Map<String, String> kv = new LinkedHashMap<>();
    String line = "";

    String get(String k) {
      String v = kv.get(k);
      return v == null ? "" : v;
    }

    boolean fail() {
      return status.equals("FAIL");
    }
  }

  static final class Decision {
    /** 纯枚举：NO_GO / GFXSTREAM_ONLY / PASSTHROUGH_CANDIDATE / UNKNOWN（探路没跑完用 {@link #complete} = false 表示，不改这个字符串） */
    String gate = UNKNOWN;
    /** 命中的第一条理由（纯 ASCII，没有空格，进 G0 行里用） */
    String reason = "none";
    /** 同一条理由的中文说法（弹窗用） */
    String reasonZh = "";
    /** OK / NO / UNKNOWN：AHardwareBuffer 的 dma-buf 能不能导入 kgsl（路线 H 的前提） */
    String routeH = "UNKNOWN";
    boolean complete = true;
    /** G0A（只有 G0A 的行）或 G0B（出现了 trace.real 行） */
    String scope = "G0A";
    /** G0A 范围内是 unmeasured；G0B 范围内是 P1 / P2 / NONE / UNKNOWN */
    String display = "unmeasured";
    /** PASS / PARTIAL / FAIL / NA（NA = 没跑 G0B） */
    String g0b = "NA";
    /** 追踪给的转发初判：OK / NEEDS_RULES / BLOCKER / NA */
    String fwd = "NA";
    /** g0b 不是 PASS 时哪些门槛没达标（纯 ASCII 短词，进摘要用） */
    final List<String> g0bMissing = new ArrayList<>();
    final List<String> failed = new ArrayList<>();
    final List<String> warnings = new ArrayList<>();
    /** 只是记录、不算问题的说明（比如 kgsl 不支持对导入对象 CPU mmap，预期） */
    final List<String> notes = new ArrayList<>();
  }

  private static int rank(String s) {
    switch (s) {
      case "FAIL":
        return 3;
      case "SKIP":
        return 2;
      case "PASS":
        return 1;
      default:
        return 0;
    }
  }

  /** 解析：只认以「G0 」开头的行；「G0 done …」记在 id「done」下。永远不抛异常。 */
  static Map<String, Rec> parse(String text) {
    Map<String, Rec> m = new LinkedHashMap<>();
    if (text == null || text.isEmpty()) return m;
    try {
      int n = 0, from = 0, len = text.length();
      while (from <= len && n < MAX_LINES) {
        int nl = text.indexOf('\n', from);
        String raw = nl < 0 ? text.substring(from) : text.substring(from, nl);
        from = nl < 0 ? len + 1 : nl + 1;
        n++;
        if (!raw.startsWith("G0 ")) continue;
        String line = sanitize(raw);
        String[] t = line.split(" +");
        if (t.length < 2 || !t[0].equals("G0")) continue;
        String status, id;
        int kvFrom;
        if (t[1].equals("done")) {
          status = "INFO";
          id = "done";
          kvFrom = 2;
        } else {
          if (t.length < 3 || !(t[1].equals("PASS") || t[1].equals("FAIL") || t[1].equals("INFO") || t[1].equals("SKIP"))) continue;
          status = t[1];
          id = t[2];
          kvFrom = 3;
        }
        Rec r = m.get(id);
        if (r == null) {
          r = new Rec();
          r.line = line;
          m.put(id, r);
        }
        if (rank(status) > rank(r.status)) r.status = status;
        for (int i = kvFrom; i < t.length; i++) {
          int eq = t[i].indexOf('=');
          if (eq <= 0) continue;
          r.kv.put(t[i].substring(0, eq), t[i].substring(eq + 1));
        }
      }
    } catch (RuntimeException e) {
      // 解析不出来就用已有的
    }
    return m;
  }

  /** 只留可见 ASCII（其余变 ?，控制字符变空格），「==」拆成「= =」（不让探针输出冒充摘要标题），截到 200 字 */
  static String sanitize(String line) {
    if (line == null) return "";
    int n = Math.min(line.length(), MAX_LINE * 4);
    StringBuilder b = new StringBuilder(Math.min(n, MAX_LINE + 8));
    for (int i = 0; i < n && b.length() < MAX_LINE; i++) {
      char c = line.charAt(i);
      if (c >= 0x20 && c <= 0x7e) b.append(c);
      else if (c < 0x20 || c == 0x7f) b.append(' ');
      else b.append('?');
    }
    String s = b.toString();
    for (int k = 0; k < 8 && s.contains("=="); k++) s = s.replace("==", "= =");
    if (s.length() > MAX_LINE) s = s.substring(0, MAX_LINE);
    int e = s.length();
    while (e > 0 && s.charAt(e - 1) == ' ') e--;
    return s.substring(0, e);
  }

  /** 把几份探针输出（和 Java 自己的行）合成一份：去掉各自的 G0 done，另加一行总的；只收「G0 」开头的行，每行清洗 */
  static String compose(String... parts) {
    return composeCap(MAX_LINES - 4, Integer.MAX_VALUE, false, parts);
  }

  /** 同 {@link #compose}，行数 / 字节数上限由调用方给（G0C 的合成上限是 900 行 / 140 KB）；note = 丢了行就补一行 {@code G0 INFO truncated lines=N part=compose} */
  static String composeCap(int maxLines, int maxBytes, boolean note, String... parts) {
    StringBuilder out = new StringBuilder();
    int lines = 0, dropped = 0;
    if (parts != null) {
      for (String p : parts) {
        if (p == null) continue;
        for (String l : p.split("\n", -1)) {
          boolean junk = l.startsWith("? ");  // 子进程启动失败时的 linker / abort 消息（GpuProbe 最多留 5 行）
          if (!(l.startsWith("G0 ") || junk) || l.startsWith("G0 done")) continue;
          String s = sanitize(l);
          if (s.isEmpty()) continue;
          if (lines >= maxLines || out.length() + s.length() + 1 > maxBytes) {
            dropped++;
            continue;
          }
          out.append(s).append('\n');
          lines++;
        }
      }
    }
    if (note && dropped > 0) out.append("G0 INFO truncated lines=").append(dropped).append(" part=compose\n");
    Map<String, Rec> m = parse(out.toString());
    int pass = 0, fail = 0, skip = 0, checks = 0;
    for (Map.Entry<String, Rec> e : m.entrySet()) {
      Rec r = e.getValue();
      if (r.status.equals("INFO")) continue;
      checks++;
      if (r.status.equals("PASS")) pass++;
      else if (r.status.equals("FAIL")) fail++;
      else skip++;
    }
    out.append("G0 done checks=").append(checks).append(" pass=").append(pass).append(" fail=").append(fail).append(" skip=").append(skip).append('\n');
    return out.toString();
  }

  private static boolean gpuaddrKnown(Rec mem) {
    String g = mem.get("gpuaddr");
    return !g.isEmpty() && !g.equals("0x0") && !g.equals("0");
  }

  /** 缺哪一项正面证据（null = 齐了） */
  private static String missingEvidence(Rec open, Rec prop, Rec xperm, Rec mem, Rec ctx, Rec core) {
    if (open == null || !open.status.equals("PASS")) return "kgsl.open";
    // GPU_MODEL 读失败只是警告（老内核没有），所以这里看 devinfo=ok 而不是整行 PASS
    if (prop == null || !prop.get("devinfo").equals("ok") || !sigOf(prop).isEmpty() || !prop.get("reason").isEmpty()) return "kgsl.prop";
    if (xperm == null || !xperm.status.equals("PASS")) return "kgsl.xperm";
    if (mem == null || !mem.status.equals("PASS")) return "kgsl.mem";
    if (ctx == null || !ctx.status.equals("PASS")) return "kgsl.ctx";
    if (core == null || !core.status.equals("PASS")) return "lib.core";
    return null;
  }

  /** 真正的信号名（SIGSYS / SIGSEGV…）；kgsl.sync 的 signal=<errno> 之类的键不是信号，返回空串 */
  private static String sigOf(Rec r) {
    String v = r.get("signal");
    return v.startsWith("SIG") ? v : "";
  }

  private static boolean perm(String e) {
    return e.equals("EACCES") || e.equals("EPERM");
  }

  private static boolean has(String list, String name) {
    for (String s : list.split(",")) if (s.equals(name)) return true;
    return false;
  }

  /** 判决规则（和 doc 第 14 节的差别：去掉 G0B 的项，kgsl.ioctls 换成 kgsl.xperm，库名漂移不算 NO_GO） */
  static Decision decide(Map<String, Rec> m) {
    Decision d = new Decision();
    if (m == null) m = new LinkedHashMap<>();
    try {
      decideInner(m, d);
    } catch (RuntimeException e) {
      d.warnings.add("判决出错：" + e.getClass().getSimpleName());
      d.complete = false;
    }
    return d;
  }

  private static void noGo(Decision d, String reason, String zh) {
    if (!d.gate.equals(NO_GO)) {
      d.gate = NO_GO;
      d.reason = reason;
      d.reasonZh = zh;
    }
  }

  private static void decideInner(Map<String, Rec> m, Decision d) {
    for (Map.Entry<String, Rec> e : m.entrySet()) if (e.getValue().fail()) d.failed.add(e.getKey());

    // 探路本身有没有跑完
    boolean done = m.containsKey("done");
    for (String st : new String[] {"jni.stage", "exe.stage", "exe.g0b.stage", "trace.stage", "surf.stage"}) {
      Rec r = m.get(st);
      if (r == null) continue;
      if (r.fail() || r.status.equals("SKIP")) {
        d.complete = false;
        String why = r.get("reason");
        if (why.isEmpty()) why = r.get("exit");
        d.warnings.add(st + (r.fail() ? " 失败" : " 没跑") + (why.isEmpty() ? "" : "：" + why));
      }
    }
    if (!done) {
      d.complete = false;
      d.warnings.add("没有看到结束行（G0 done），输出可能被截断");
    }
    for (Map.Entry<String, Rec> e : m.entrySet()) {
      Rec r = e.getValue();
      String sig = sigOf(r);
      String id = e.getKey();
      if (!sig.isEmpty() && !(id.startsWith("kgsl.") && sig.equals("SIGSYS"))) {
        d.warnings.add(id + " 被信号 " + sig + (r.get("nr").isEmpty() ? "" : "（系统调用 " + r.get("nr") + "）") + " 终止");
        // 追踪（trace.* / ahb.egl_import）在 :gputrace 进程里跑，不用重启 App；出图环路（surf.*）在主进程里
        boolean inMain = id.startsWith("egl.") || id.startsWith("vk.") || id.startsWith("asurf.") || id.startsWith("jni.") || id.startsWith("surf.")
            || (id.startsWith("ahb.") && !id.equals("ahb.egl_import"));
        if (inMain) d.warnings.add("进程内探针出过信号，建议重启 App 再测");
        d.complete = false;
      }
      if (r.get("reason").equals("timeout") && r.fail() && !id.endsWith(".stage")) {
        d.warnings.add(id + " 超时");
        d.complete = false;
      }
      if (r.get("reason").equals("budget") || r.get("reason").equals("guard_tripped") || r.get("reason").equals("guard_tripped_earlier")
          || r.get("reason").equals("prior_hang")) {
        d.warnings.add(id + " 没做（" + r.get("reason") + "）");
        d.complete = false;
      }
    }

    Rec page = m.get("env.page"), open = m.get("kgsl.open"), prop = m.get("kgsl.prop"), xperm = m.get("kgsl.xperm");
    Rec ctx = m.get("kgsl.ctx"), mem = m.get("kgsl.mem"), core = m.get("lib.core");

    // ---- NO_GO ----
    if (page != null && page.fail()) {
      String pg = page.get("page");
      if (!pg.isEmpty() && !pg.equals("4096") && sigOf(page).isEmpty() && page.get("reason").isEmpty())
        noGo(d, "env.page_" + pg.replaceAll("[^0-9]", ""), "手机内存页不是 4 KB（page=" + pg + "）");
      else if (pg.isEmpty() && sigOf(page).isEmpty() && page.get("reason").isEmpty()) {
        d.warnings.add("env.page 检查没出结果（" + (page.get("exit").isEmpty() ? "原因不明" : "exit=" + page.get("exit")) + "），页大小未确认");
        d.complete = false;
      }
    }
    if (open != null && open.fail() && (!open.get("err").isEmpty() || sigOf(open).equals("SIGSYS"))) {
      if (sigOf(open).equals("SIGSYS")) noGo(d, "kgsl.open_SIGSYS", "打开 /dev/kgsl-3d0 被系统调用过滤器拦下（SIGSYS）");
      else noGo(d, "kgsl.open_" + open.get("err"), "不能打开 /dev/kgsl-3d0：" + open.get("err"));
    }
    if (prop != null) {
      String di = prop.get("devinfo"), md = prop.get("model");
      if (!di.isEmpty() && !di.equals("ok")) noGo(d, "kgsl.prop_devinfo_" + di, "读 GPU 设备信息失败：" + di);
      if (!md.isEmpty() && !md.equals("ok")) d.warnings.add("读 GPU 型号（GPU_MODEL）失败：" + md + "（老内核没有这个属性，不影响结论）");
      if (!prop.get("open").isEmpty() && prop.fail()) noGo(d, "kgsl.prop_open_" + prop.get("open"), "读属性前打开设备失败：" + prop.get("open"));
    }
    if (xperm != null) {
      for (String name : xperm.get("denied").split(",")) {
        if (name.isEmpty() || name.equals("none") || name.endsWith("(optional)")) continue;
        noGo(d, "kgsl.xperm_denied_" + name, "SELinux 拒绝了 ioctl " + name);
      }
      if (xperm.fail() && !xperm.get("unexpected_ok").isEmpty())
        d.warnings.add("ioctl 对无效参数返回了成功：" + xperm.get("unexpected_ok") + "（探针对它的假设不对，要人看）");
      if (xperm.get("denied").contains("(optional)")) d.warnings.add("可选 ioctl 被拒：" + xperm.get("denied"));
      if (!xperm.get("notty").isEmpty() && !xperm.get("notty").equals("none")) d.warnings.add("内核没实现这些 ioctl（ENOTTY）：" + xperm.get("notty"));
      Rec tr0 = m.get("trace.real");
      if (tr0 != null && num(tr0.get("kgsl_calls")) > 0) d.notes.add("提交（GPU_COMMAND）、申请（GPUOBJ_ALLOC）、同步对象创建的 SELinux 放行由追踪回答（有没有被拒看 trace.denied）");
      else d.warnings.add("xperm 只覆盖了销毁 / 查询类 ioctl；提交（GPU_COMMAND）、申请（GPUOBJ_ALLOC）、同步对象创建的放行没测");
    }
    if (ctx != null && ctx.fail() && perm(ctx.get("err"))) noGo(d, "kgsl.ctx_" + ctx.get("err"), "建 GPU 上下文被拒：" + ctx.get("err"));
    if (mem != null && (perm(mem.get("alloc")) || perm(mem.get("map"))))
      noGo(d, "kgsl.mem_" + (perm(mem.get("alloc")) ? "alloc_" + mem.get("alloc") : "map_" + mem.get("map")),
          "申请 / 映射 GPU 内存被拒：" + (perm(mem.get("alloc")) ? mem.get("alloc") : mem.get("map")));
    if (core != null && !core.get("unreadable").isEmpty() && !core.get("unreadable").equals("none"))
      noGo(d, "lib.core_unreadable_" + core.get("unreadable").replace(' ', '_'), "核心 GPU 库读不了：" + core.get("unreadable"));
    for (Map.Entry<String, Rec> e : m.entrySet()) {
      if (e.getKey().startsWith("kgsl.") && e.getValue().fail() && sigOf(e.getValue()).equals("SIGSYS"))
        noGo(d, e.getKey() + "_SIGSYS", e.getKey() + " 被系统调用过滤器拦下（SIGSYS，系统调用 " + e.getValue().get("nr") + "）");
    }

    // ---- 警告：不改结论 ----
    if (core != null && !core.get("absent").isEmpty() && !core.get("absent").equals("none"))
      d.warnings.add("核心库没找到（可能是名字变了）：" + core.get("absent"));
    if (core != null && core.status.equals("SKIP")) {
      d.warnings.add("核心 GPU 库一个都没找到 / 不齐（" + (core.get("reason").isEmpty() ? "not_found" : core.get("reason")) + "），库可读性没测到");
      d.complete = false;
    }
    if (ctx != null && ctx.fail() && ctx.get("err").equals("ENODEV")) d.warnings.add("建上下文返回 ENODEV（可能被拒的另一种说法）");
    if (mem != null && "ENODEV".equals(mem.get("alloc"))) d.warnings.add("申请 GPU 内存返回 ENODEV（可能被拒的另一种说法）");
    if (mem != null && mem.get("in_window").equals("0") && !mem.fail()) d.warnings.add("GPU 内存的地址不在 [0x1000000000, 0x4000000000) 里");
    if (mem != null && !mem.get("remap_same_addr").isEmpty() && !mem.get("remap_same_addr").equals("EBUSY"))
      d.warnings.add("munmap 后同址再映射的结果是 " + mem.get("remap_same_addr") + "（预期 EBUSY）");
    if (m.containsKey("truncated")) d.warnings.add("输出被截断");

    if (!d.gate.equals(NO_GO)) {
      // ---- GFXSTREAM_ONLY ----
      boolean memFail = mem != null && mem.fail() && !mem.get("stage").isEmpty();
      boolean ctxFail = ctx != null && ctx.fail() && !ctx.get("err").isEmpty();
      if (memFail) {
        d.gate = GFXSTREAM_ONLY;
        d.reason = "kgsl.mem_fail_stage_" + mem.get("stage");
        d.reasonZh = "GPU 内存申请 / 映射 / 读写失败（阶段 " + mem.get("stage") + "）";
      } else if (mem != null && !mem.fail() && mem.get("map").equals("ok") && mem.get("svm_identity").equals("unsupp")) {
        d.gate = GFXSTREAM_ONLY;
        d.reason = "kgsl.mem_svm_unsupported";
        d.reasonZh = "内核清掉了 USE_CPU_MAP 标志（不支持 SVM，直通的大前提落空）";
      } else if (mem != null && !mem.fail() && mem.get("map").equals("ok") && mem.get("svm_identity").equals("0") && gpuaddrKnown(mem)) {
        d.gate = GFXSTREAM_ONLY;
        d.reason = "kgsl.mem_svm_identity_0";
        d.reasonZh = "CPU 地址和 GPU 地址不一样（直通的大前提落空）";
      } else if (ctxFail && !perm(ctx.get("err")) && !ctx.get("err").equals("ENODEV")) {
        d.gate = GFXSTREAM_ONLY;
        d.reason = "kgsl.ctx_" + ctx.get("err");
        d.reasonZh = "GPU 上下文建不了：" + ctx.get("err");
      } else if (ctx != null && ctx.fail() && ctx.get("err").isEmpty() && !ctx.get("destroy").isEmpty() && !ctx.get("destroy").equals("ok")
          && sigOf(ctx).isEmpty() && ctx.get("reason").isEmpty()) {
        d.gate = GFXSTREAM_ONLY;
        d.reason = "kgsl.ctx_destroy_" + ctx.get("destroy");
        d.reasonZh = "GPU 上下文销毁失败：" + ctx.get("destroy");
      } else {
        // PASSTHROUGH_CANDIDATE 要有正面证据：kgsl.open / prop(devinfo) / xperm / mem / ctx 和 lib.core 都明确 PASS
        String missing = missingEvidence(open, prop, xperm, mem, ctx, core);
        if (missing != null) {
          d.gate = UNKNOWN;
          d.reason = "no_evidence_" + missing;
          d.reasonZh = "没有拿到「" + missing + "」的通过结果（超时 / 被信号杀 / 没跑 / 没找到），不能下结论";
          d.complete = false;
        } else {
          d.gate = CANDIDATE;
          d.reason = "none";
          d.reasonZh = "G0A 的项都通过（G0B 的追踪和出图循环还没测）";
        }
      }
      if (mem != null && !mem.fail() && mem.get("map").equals("ok")) {
        String sv = mem.get("svm_identity");
        if (sv.equals("na") || sv.isEmpty()) {
          d.warnings.add("svm_identity 没测出来（mmap 之后 GPUOBJ_INFO 失败或 GPU 地址为 0）；CPU 地址 = GPU 地址这个前提未确认");
          d.complete = false;
        }
      }
    }

    // ---- routeH：看字段，不看整行 PASS/FAIL ----
    // OK：import=ok info=ok free=ok（CPU 侧 mmap 和内容对比不算，它们另报）。NO：子进程跑完且 import 是明确的 errno。
    // 其余（信号、超时、没结果、跳过、dma-buf 内容对不上、socket 阶段出错）都是 UNKNOWN，不下「不行」。
    Rec ki = m.get("ahb.kgsl_import");
    d.routeH = "UNKNOWN";
    if (ki != null) {
      String imp = ki.get("import");
      boolean clean = sigOf(ki).isEmpty() && ki.get("reason").isEmpty() && ki.get("stage").isEmpty();
      if (imp.equals("ok") && ki.get("info").equals("ok") && ki.get("free").equals("ok")) d.routeH = "OK";
      else if (clean && (imp.equals("EACCES") || imp.equals("EPERM") || imp.equals("EINVAL") || imp.equals("ENOTTY") || imp.equals("ENODEV"))) d.routeH = "NO";
      // 勘误（doc 14.8.7）：导入对象经 kgsl fd 的 CPU mmap 永远 EINVAL（V10，预期）；只看 import / info / free，这条只是记录，不是警告
      if (imp.equals("ok") && ki.get("info").equals("ok") && ki.get("free").equals("ok") && (!ki.get("map").isEmpty() && !ki.get("map").equals("ok")))
        d.notes.add("kgsl 不支持对导入对象做 CPU mmap（预期，V10；map=" + ki.get("map") + "），内容对比留给 ahb.dmabuf 与 G4");
      else if (imp.equals("ok") && (!ki.get("map").equals("ok") || ki.get("content").equals("0")))
        d.warnings.add("dma-buf 已导入 kgsl，但 CPU 侧映射 / 内容对比没过（map=" + ki.get("map") + " content=" + ki.get("content") + "），路线 H 不受影响，另行记录");
    }
    g0bRules(m, d);
    Rec dm = m.get("ahb.dmabuf");
    if (dm != null && dm.fail() && dm.get("row_match").equals("0") && dm.get("fd0_dmabuf").equals("1"))
      d.warnings.add("图形缓冲导出的 dma-buf 内容对不上（可能是 UBWC / 平铺布局），布局存疑，不据此下结论");
  }

  private static long num(String s) {
    if (s == null || s.isEmpty() || s.length() > 12) return -1;
    try {
      return Long.parseLong(s);
    } catch (NumberFormatException e) {
      return -1;
    }
  }

  private static double dbl(String s) {
    if (s == null || s.isEmpty() || s.length() > 16) return Double.NaN;
    try {
      return Double.parseDouble(s);
    } catch (NumberFormatException e) {
      return Double.NaN;
    }
  }

  /** trace.denied.<n> 里这些 kgsl 号被拒就是 NO_GO（GL / Vulkan 必需）；可选的（性能计数器、校准时间戳、属性设置）只记录 */
  private static boolean requiredCmd(String name) {
    switch (name) {
      case "GPU_COMMAND":
      case "GPU_AUX_COMMAND":
      case "SUBMIT_COMMANDS":
      case "GPUOBJ_ALLOC":
      case "GPUMEM_ALLOC_ID":
      case "GPUOBJ_FREE":
      case "GPUMEM_FREE_ID":
      case "GPUOBJ_INFO":
      case "GPUOBJ_IMPORT":
      case "GPUOBJ_SYNC":
      case "GPUOBJ_SET_INFO":
      case "DRAWCTXT_CREATE":
      case "DRAWCTXT_DESTROY":
      case "GETPROPERTY":
        return true;
      default:
        return false;
    }
  }

  /** 窗口上下界：0x<hex>（二分得到的精确值）或 le_0x / ge_0x（二分起点就越界，只知道一侧）；"na" / 空 = 没测到，不算「已记录」 */
  private static boolean boundOk(String v) {
    return v != null && v.matches("(le_|ge_)?0x[0-9a-f]{1,16}");
  }

  private static boolean hexOk(String v) {
    return v != null && v.matches("0x[0-9a-f]{1,16}");
  }

  /** G0B：出现 trace.real 行才是 G0B 范围；NO_GO / GFXSTREAM_ONLY 的新条件、display、g0b、fwd（doc 14.8.5 / 14.8.6） */
  private static void g0bRules(Map<String, Rec> m, Decision d) {
    Rec tr = m.get("trace.real");
    if (tr == null) return;
    d.scope = "G0B";
    Rec tv = m.get("trace.verdict");
    String fv = tv == null ? "" : tv.get("fwd");
    d.fwd = fv.equals("OK") || fv.equals("NEEDS_RULES") || fv.equals("BLOCKER") ? fv : "NA";
    boolean traced = tr.status.equals("PASS");

    // 新增的 NO_GO：GL / VK 必需的号被 SELinux 拒（EACCES）。EPERM 不一定是 SELinux（驱动自己的逻辑也会给 EPERM，
    // 例如对象 / 上下文状态不对），所以只记 note 要人看，不直接 NO_GO
    for (Map.Entry<String, Rec> e : m.entrySet()) {
      if (!e.getKey().startsWith("trace.denied.")) continue;
      Rec r = e.getValue();
      String name = r.get("cmd");
      if (!requiredCmd(name)) continue;
      if (r.get("err").equals("EACCES")) noGo(d, "trace.denied_" + name, "追踪里 " + name + " 被 SELinux 拒绝（" + r.get("err") + "）");
      else if (r.get("err").equals("EPERM"))
        d.notes.add("追踪里 " + name + " 返回 EPERM（不一定是 SELinux，也可能是驱动自己的状态检查）：要人工看，不据此判 NO_GO");
    }
    // 新增的 GFXSTREAM_ONLY：转发层无法转发的东西（kgsl fd 上的 MAP_USER_MEM 等）
    if (d.fwd.equals("BLOCKER") && !d.gate.equals(NO_GO) && !d.gate.equals(GFXSTREAM_ONLY)) {
      d.gate = GFXSTREAM_ONLY;
      d.reason = "trace.verdict_BLOCKER";
      d.reasonZh = "追踪发现转发层转发不了的东西（" + (tv.get("reason").isEmpty() ? "BLOCKER" : tv.get("reason")) + "）";
    }

    // display
    Rec sl = m.get("surf.loop"), ei = m.get("ahb.egl_import");
    boolean slOk = sl != null && sl.status.equals("PASS") && sl.get("default").equals("ok");
    boolean slMeasured = sl != null && !sl.status.equals("SKIP") && !sl.get("default").isEmpty();
    boolean eiOk = ei != null && ei.get("cpu").equals("ok");
    boolean eiMeasured = ei != null && !ei.status.equals("SKIP") && !ei.get("cpu").isEmpty() && !ei.get("cpu").equals("na");
    // 原因句只在「追踪真的跑成了（trace.real PASS）且出图环路测过」时才说「也跑了」；否则如实写没跑全，不让标题和明细互相打架
    if (d.gate.equals(CANDIDATE)) {
      if (traced && slMeasured)
        d.reasonZh = "G0A 的项都通过，G0B 的追踪和出图循环也跑了（trace.unknown / trace.verdict 还要人工评审，不等于过门槛）";
      else
        d.reasonZh = "G0A 通过；G0B 没跑全（trace.real=" + tr.status + (tr.get("reason").isEmpty() ? "" : "/" + tr.get("reason")) + "，surf.loop=" + (sl == null ? "无" : sl.status + (sl.get("reason").isEmpty() ? "" : "/" + sl.get("reason"))) + "）";
    }
    if (slOk && d.routeH.equals("OK")) d.display = "P1";
    else if (eiOk) d.display = "P2";
    else if (((slMeasured && !slOk) || d.routeH.equals("NO")) && eiMeasured) d.display = "NONE";
    else d.display = "UNKNOWN";

    // g0b
    if (!traced) {
      d.g0b = "FAIL";
      String why = tr.get("reason").isEmpty() ? (tr.status.equals("SKIP") ? "skipped" : "failed") : tr.get("reason");
      d.g0bMissing.add("trace.real_" + why);
      return;
    }
    List<String> miss = d.g0bMissing;
    if (!(d.gate.equals(CANDIDATE) && d.complete)) miss.add(d.gate.equals(CANDIDATE) ? "incomplete" : "gate_" + d.gate);
    if (num(tr.get("kgsl_calls")) < 100) miss.add("kgsl_calls<100");
    // gl_gpucmd / vk_gpucmd 只数成功（ret >= 0）的 GPU_COMMAND；尝试数另有 trace.gpucmd gl_try / vk_try
    if (num(tr.get("gl_gpucmd")) <= 0) miss.add("gl_gpucmd");
    if (num(tr.get("vk_gpucmd")) <= 0) miss.add("vk_gpucmd");
    // 两个绘制自己也得成功（readback 校验过），不能只看到过 GPU_COMMAND
    Rec tgl = m.get("trace.gl"), tvk = m.get("trace.vk");
    if (tgl == null || !tgl.status.equals("PASS") || !tgl.get("result").equals("ok")) miss.add("trace.gl");
    if (tvk == null || !tvk.status.equals("PASS") || !tvk.get("result").equals("ok")) miss.add("trace.vk");
    if (num(tr.get("events_dropped")) != 0) miss.add("events_dropped");
    Rec svm = m.get("kgsl.svm");
    if (svm == null || !svm.status.equals("PASS") || !svm.get("in_ok").equals("5/5") || num(svm.get("id_ok")) != 5) miss.add("kgsl.svm");
    else if (!boundOk(svm.get("lo")) || !boundOk(svm.get("hi")) || !hexOk(svm.get("va64"))) miss.add("svm_bounds");
    if (!slOk) miss.add("surf.loop");
    Rec fw = m.get("trace.fwd");
    if (fw == null || Double.isNaN(dbl(fw.get("est_p50_us"))) || Double.isNaN(dbl(fw.get("frame_est_ms")))) miss.add("trace.fwd");
    d.g0b = miss.isEmpty() ? "PASS" : "PARTIAL";
    if (fw != null && fw.get("review").equals("1"))
      d.notes.add("转发开销估计超过门槛（est_p50 > 10 us 或 frame_est_ms > 4 ms，模型 v1 的系数是占位）：G2 开工前要先讨论");
  }

  /** 一行判决（纯 ASCII）：G0A 范围 G0 INFO verdict gate=… complete=0|1 scope=G0A routeH=… display=unmeasured reason=…；G0B 范围多 g0b= fwd= */
  static String verdictLine(Decision d) {
    String why = d.reason.isEmpty() ? "none" : d.reason;
    if (!d.scope.equals("G0B"))
      return "G0 INFO verdict gate=" + d.gate + " complete=" + (d.complete ? 1 : 0) + " scope=G0A routeH=" + d.routeH + " display=unmeasured reason=" + why;
    return "G0 INFO verdict gate=" + d.gate + " complete=" + (d.complete ? 1 : 0) + " scope=G0B routeH=" + d.routeH + " display=" + d.display + " g0b=" + d.g0b
        + " fwd=" + d.fwd + " reason=" + why;
  }

  private static final String[][] ITEMS = {
    // id, 中文名, 要给的 key（逗号隔开）
    {"env.page", "页大小", "page,kernel,selinux,seccomp"},
    {"kgsl.open", "打开 /dev/kgsl-3d0", "err,rdev,mode"},
    {"kgsl.prop", "读 GPU 属性", "devinfo,model"},
    {"kgsl.prop.gpu_model", "GPU 型号", "model"},
    {"kgsl.xperm", "SELinux 放行 ioctl", "denied,notty,allowed,covered"},
    {"kgsl.ctx", "GL 上下文", "err,ctx_id,destroy"},
    {"kgsl.mem", "4 KB GPU 内存", "alloc,map,rw,svm_identity,gpuaddr,addr,in_window,hint_honored,remap_same_addr,remap_any,free"},
    {"lib.core", "核心 GPU 库可读", "unreadable,absent,mapper"},
    {"egl.info", "EGL / GLES", "gl_version,renderer,es32"},
    {"vk.info", "Vulkan", "inst,dev,api"},
    {"asurf.api", "ASurfaceControl 接口", "createFromWindow,setBuffer,setBufferWithRelease"},
    // overlay 是旧版的键名（现在叫 overlay_usage_ok：带 COMPOSER_OVERLAY 用途位的申请成功了）；pitch_eq / stride 只是宽度按 64 像素对齐，不代表 UBWC
    {"ahb.alloc", "图形缓冲分配", "variant,w,h,stride,pitch_eq,stride_mod64,overlay_usage_ok,overlay"},
    {"ahb.dmabuf", "图形缓冲导出 dma-buf", "fds,fd0_dmabuf,row_match,sync"},
    {"ahb.roundtrip", "图形缓冲往返", "same_desc,same_id,content"},
    {"ahb.kgsl_import", "dma-buf 导入 kgsl", "import,info,map,content,free"},
  };

  /** G0B 的项：第四个元素 1 = 跑过 G0B 就一定要列（没数据也写「没数据」），0 = 有才列 */
  private static final String[][] ITEMS_G0B = {
    {"ahb.alloc.gpu", "图形缓冲分配（无 CPU 位）", "w,h,stride,usage_ok,stride_mod64", "0"},
    {"ahb.dmabuf.gpu", "无 CPU 位缓冲导出 dma-buf", "fds,num_ints,fd0_size,fd1_size", "0"},
    {"ahb.kgsl_import.gpu", "无 CPU 位缓冲导入 kgsl", "import,info,free,gpuaddr_in_va,size", "0"},
    {"kgsl.mem.matrix", "GPU 内存小矩阵", "ok,cpu_wb_4k,nocpu_ok", "0"},
    {"kgsl.svm", "SVM 窗口", "in_ok,id_ok,lo,hi,va64,allocs,out_below,out_above,cross,unaligned,align4k,align64k,align1m,align2m,remap_same,remap_any", "1"},
    {"kgsl.sync", "软件同步对象（fence）", "src_create,fence,signal,poll_p50_us,poll_p99_us,tl_create,tl_fence,tl_signal,tl_poll_p50_us,raced,denied", "1"},
    {"kgsl.wait", "阻塞等待", "to1_p50_ms,to5_p50_ms,tv0,wake_p50_us", "0"},
    {"heap.matrix", "dma-heap 节点", "nodes,alloc_ok,import_ok,shim_backend", "0"},
    {"ahb.egl_import", "缓冲 → EGLImage → 纹理", "cpu,gpu,dmabuf_direct", "1"},
    {"trace.real", "真实 ioctl 追踪", "proc,filt,kgsl_calls,total_calls,threads,dur_ms,events_dropped,gl_gpucmd,vk_gpucmd", "1"},
    {"trace.gl", "追踪：GL 绘制", "result,ver,draws,readback", "1"},
    {"trace.vk", "追踪：Vulkan 绘制", "result,ver,draws,readback,timeline", "1"},
    {"trace.ahb", "追踪：缓冲采样", "result,readback,gpu", "0"},
    {"trace.cost", "陷入单次开销", "trap_p50_ns,trap_p99_ns,svc_p50_ns,via", "0"},
    {"trace.fwd", "转发开销估计（模型 v1，系数是占位；gate_proxy 不是通过线）", "est_p50_us,est_p99_us,basis,gate_proxy,frame_est_ms,frame_gate_proxy,review", "0"},
    {"trace.verdict", "追踪初判（fwd=OK 是有条件的）", "fwd,unknown,denied,useaddr,heap_direct,map_user_mem,reason", "0"},
    {"trace.gpucmd", "追踪：GPU_COMMAND 成功 / 尝试", "gl_ok,gl_try,vk_ok,vk_try", "0"},
    {"trace.cover", "追踪没覆盖到的", "fwd_conditional,not_observed,slot_overflow,open_overflow,tslot_overflow,ring_n,dropped", "0"},
    {"surf.loop", "出图环路（ASurfaceControl）", "default,fps60,reason,reason_fps60", "1"},
    {"surf.loop.default", "出图：默认刷新率", "hz,frames,completes,releases,latch_p50_ms,latch_p95_ms,latch_p99_ms,over2x,p2r_p50_ms,p2r_p99_ms,eff_hz", "0"},
    {"surf.loop.fps60", "出图：60 Hz 提示", "hz,frames,latch_p50_ms,latch_p95_ms,over2x,fr_ret,eff_hz,pass60", "0"},
    {"mem.ramp", "内存斜坡", "peak_mb,freed,avail_recovered,killed,stop", "0"},
  };

  private static void item(StringBuilder b, Map<String, Rec> m, String id, String zh, String keys, boolean must, Decision d) {
    Rec r = m.get(id);
    if (r == null) {
      if (must) b.append("？ ").append(zh).append("（没数据）\n");
      return;
    }
    String st = r.status;
    // 勘误 14.8.7：ahb.kgsl_import 只看 import / info / free；CPU 侧 mmap 不支持是预期，旧版日志里它被记成 FAIL 也不显示 ✗
    if (id.equals("ahb.kgsl_import") && r.get("import").equals("ok") && r.get("info").equals("ok") && r.get("free").equals("ok")) st = "PASS";
    b.append(st.equals("PASS") ? "✓ " : st.equals("FAIL") ? "✗ " : "· ").append(zh);
    if (st.equals("SKIP")) b.append("（跳过）");
    StringBuilder kv = new StringBuilder();
    int n = 0;
    for (String k : keys.split(",")) {
      String v = r.kv.get(k);
      if (v == null || n >= 16) continue;
      kv.append(n++ == 0 ? "" : " ").append(k).append('=').append(v.length() > 40 ? v.substring(0, 40) + "…" : v);
    }
    for (String k : new String[] {"signal", "nr", "reason", "stage"}) {
      String v = r.kv.get(k);
      if (v != null && !keys.contains(k)) kv.append(kv.length() == 0 ? "" : " ").append(k).append('=').append(v);
    }
    if (kv.length() > 0) b.append("　").append(kv);
    b.append('\n');
  }

  private static void unknownDenied(StringBuilder b, Map<String, Rec> m) {
    int n = 0;
    for (Map.Entry<String, Rec> e : m.entrySet()) {
      String id = e.getKey();
      if (!(id.startsWith("trace.unknown.") || id.startsWith("trace.denied."))) continue;
      if (n++ >= 8) {
        b.append("  …还有更多（看日志文件）\n");
        break;
      }
      Rec r = e.getValue();
      b.append("  ").append(id.startsWith("trace.unknown.") ? "未知 cmd：" : "被拒：").append(r.line.length() > 10 ? r.line.substring(r.line.indexOf(id) + id.length()).trim() : "").append('\n');
    }
  }

  /** 中文总结（弹窗用；G0A ≤ 3500 字，G0B ≤ 6000 字） */
  static String summary(Map<String, Rec> m, Decision d, String deviceLine) {
    if (m == null) m = new LinkedHashMap<>();
    boolean g0b = d.scope.equals("G0B");
    StringBuilder b = new StringBuilder();
    b.append(g0b ? "GPU 直通 G0B 探路：" : "GPU 直通 G0A 探路：").append(d.gate).append(d.complete ? "" : "（不完整）").append('\n');
    if (!d.reasonZh.isEmpty()) b.append("原因：").append(d.reasonZh).append('\n');
    b.append("路线 H（图形缓冲导入 GPU 驱动）：").append(d.routeH);
    if (g0b) {
      String disp = d.display.equals("P1") ? "P1（缓冲直接交给宿主合成，出图环路通）"
          : d.display.equals("P2") ? "P2（EGLImage 采样路线，P1 没成立）" : d.display.equals("NONE") ? "NONE（两条都不成立）" : "UNKNOWN（没测全）";
      b.append("　显示面：").append(disp).append('\n');
      b.append("G0 门槛（14.8.6 的硬项）：").append(d.g0b.equals("PASS") ? "PASS（只表示硬项满足，人工评审还没做）" : d.g0b);
      if (!d.g0bMissing.isEmpty()) b.append("　没达标：").append(String.join(",", d.g0bMissing));
      b.append("　转发初判：").append(d.fwd).append('\n');
      b.append("trace.unknown / trace.verdict 要人工评审（fwd=OK 只表示出现过的 cmd 都有规则，perf_event_open / ion 私有语义追踪看不到）；转发开销数字是估计（系数是占位），不是验收数字。\n\n");
    } else {
      b.append("　显示面：未测（G0B）\n");
      b.append("G0A 通过只说明「读得到、申请得到」，不等于过 G0 门槛。\n\n");
    }
    for (String[] it : ITEMS) item(b, m, it[0], it[1], it[2], true, d);
    if (g0b) {
      b.append("\n— G0B —\n");
      for (String[] it : ITEMS_G0B) item(b, m, it[0], it[1], it[2], it[3].equals("1"), d);
      StringBuilder ud = new StringBuilder();
      unknownDenied(ud, m);
      if (ud.length() > 0) b.append("追踪里要看的：\n").append(ud);
    }
    if (!d.notes.isEmpty()) {
      b.append("\n记录：\n");
      for (String w : d.notes) b.append("  · ").append(w).append('\n');
    }
    if (!d.warnings.isEmpty()) {
      b.append("\n注意：\n");
      int n = 0;
      for (String w : d.warnings) {
        if (n++ >= 12) {
          b.append("  …还有 ").append(d.warnings.size() - 12).append(" 条\n");
          break;
        }
        b.append("  - ").append(w).append('\n');
      }
    }
    if (!g0b) b.append("\n没做的（G0B）：真实 ioctl 追踪、出图循环、内存斜坡、fence、dma-heap、帧率提示。\n");
    else if (!m.containsKey("mem.ramp")) b.append("\n没跑内存斜坡（可选，要用户确认）。客户机侧的问题（A16 库加载、QTI mapper 句柄、帧率）不在 G0 里。\n");
    if (deviceLine != null && !deviceLine.isEmpty()) b.append(deviceLine).append('\n');
    String s = b.toString();
    int cap = g0b ? 6000 : 3500;
    return s.length() > cap ? s.substring(0, cap - 10) + "\n…（略）\n" : s;
  }

  /** 8 位十六进制（给 dev.build 里的 fp_hash 用） */
  static String hex8(int v) {
    return String.format(Locale.ROOT, "%08x", v);
  }

  // ====================================================================================================================
  // G0C（契约：android/docs/gpu-passthrough.md §14.9；规格 android/docs/gpu-all-versions.md §5.1 S0 / §7.2 E0）
  // 只加这一个嵌套类，不改 decide / summary 等 G0A / G0B 的任何方法。输入同样是 {@link #parse} 的结果；读不到当未知，永不抛异常。
  // ====================================================================================================================

  /** G0C：五项测量（库 ABI、Vulkan 能力、每帧 kgsl 调用 N、显存对象 BO、QTI 句柄改写）的判决 / 中文读数 / QTI 试验文件的解析与判决 */
  static final class G0c {
    private G0c() {}

    /** 合成后的行 / 字节上限（计划 §4.0）；存盘封顶 150 KB 在 GpuProbeC 里 */
    static final int MAX_LINES = 900, MAX_BYTES = 140 * 1024;
    /** 结果码（试验文件里的字，下标就是码） */
    static final String[] RN = {"-", "OK", "REJ", "DESC", "NOUSE", "BADC", "CRASH", "TMO"};
    static final int R_OK = 1, R_REJ = 2, R_DESC = 3, R_NOUSE = 4, R_BADC = 5, R_CRASH = 6, R_TMO = 7;
    /** 试验类（和 gpuqti_core.h 的 GQ_CLS 同序）和变异名（GQ_MUT） */
    static final String[] CLS = {"ctrl", "magic", "pid", "id", "hid", "geom", "size", "small", "other", "hdr", "gpid", "gid", "gpi", "gmin"};
    static final String[] MUT = {"none", "zero", "inc", "dec", "xor1", "ones", "max", "one", "other_pid", "fid_hi", "fid_lo", "swapb", "all0", "self_pid"};
    static final int MAX_PLAN = 150;
    /** 消费者进程最多重启这么多次（每个非 OK 结果后、每 20 次试验后、崩溃 / 超时 / 准备阶段死亡合计） */
    static final int MAX_RESPAWN = 60;
    /** 手机自己系统库里解不出的符号超过这个数才把 ABI 判成 PARTIAL（计数是近似值） */
    static final int UNRES_PHONE_MAX = 100;
    /** 每次转发调用的代价参照（微秒）：悲观加性 / G2 内核循环实测 / D2 直调；引用 gpu-all-versions §2.1，不是 G0C 的测量 */
    static final double[] COST_US = {6.7, 3.9, 0.55};
    /** 120 Hz 一帧的毫秒数 */
    static final double FRAME_MS_120 = 8.33;

    /** 使用级别（gpuqti_core.h GQ_UM_*：导入之后做什么）。传给原生 consume 的 mode = 使用级别 | GL 变体 << 4 | Q 计划 << 8 */
    static final int UM_NONE = 0, UM_IMPORT = 1, UM_LOCK = 2, UM_GLR = 3, UM_GLW = 4;
    static final int MODE_VAR_SHIFT = 4, MODE_QPLAN = 1 << 8;
    /** 判决里的级别（GQ_L_*）：import 只做 recv + describe + id；lock 再做 CPU lock 读固定像素；gl 再做 EGLImage + FBO 读回 */
    static final int L_NONE = 0, L_IMPORT = 1, L_LOCK = 2, L_GL = 3;
    static final String[] LV = {"-", "import", "lock", "gl"};
    /** 梯子的级（gpuqti_core.h GQ_RG_*，下标 = 编号）。p.* 在主进程（生产者），c.* / imp.chg 在消费者进程 */
    static final String[] RG = {"p.self", "p.reimp", "c.self", "c.imp", "c.nocl", "c.lock", "c.dma", "c.vk", "imp.chg"};
    static final int RG_PSELF = 0, RG_PREIMP = 1, RG_CSELF = 2, RG_CIMP = 3, RG_CNOCL = 4, RG_CLOCK = 5, RG_CDMA = 6, RG_CVK = 7, RG_IMPCHG = 8, NRG = 9;
    /** 消费者进程里梯子的执行顺序（下标 = 原生 ladder() 的 startRung） */
    static final int[] CRUNG = {RG_IMPCHG, RG_CDMA, RG_CLOCK, RG_CSELF, RG_CNOCL, RG_CIMP};

    static int modeLevel(int mode) {
      switch (mode & 0xf) {
        case UM_IMPORT:
          return L_IMPORT;
        case UM_LOCK:
          return L_LOCK;
        case UM_GLR:
        case UM_GLW:
          return L_GL;
        default:
          return L_NONE;
      }
    }

    static String modeName(int mode) {
      int m = mode & 0xf;
      return m == UM_IMPORT ? "imp" : m == UM_LOCK ? "lock" : (m == UM_GLR || m == UM_GLW) ? "gl" : "-";
    }

    static int levelOf(String s) {
      for (int i = 0; i < LV.length; i++) if (LV[i].equals(s)) return i;
      return -1;
    }

    static int rungId(String s) {
      for (int i = 0; i < NRG; i++) if (RG[i].equals(s)) return i;
      return -1;
    }

    static boolean isG0cId(String id) {
      return id.startsWith("g0c.") || id.startsWith("trace.g0c.") || id.startsWith("trace.frame.") || id.startsWith("bo.") || id.startsWith("ctx.sum.") || (id.startsWith("vk.") && !id.equals("vk.info"))
          || id.startsWith("lib.abi.") || id.startsWith("qti.");
    }

    // ------------------------------------------------------------ 取值小工具

    static int iv(Rec r, String k) {
      return r == null ? -1 : (int) Math.max(-1, Math.min(Integer.MAX_VALUE, num(r.get(k))));
    }

    static double dv(Rec r, String k) {
      return r == null ? Double.NaN : dbl(r.get(k));
    }

    private static String f1(double v) {
      return Double.isNaN(v) ? "?" : String.format(Locale.ROOT, "%.1f", v);
    }

    private static String f2(double v) {
      return Double.isNaN(v) ? "?" : String.format(Locale.ROOT, "%.2f", v);
    }

    private static String nv(int v) {
      return v < 0 ? "na" : String.valueOf(v);
    }

    private static String orQ(String v) {
      return v == null || v.isEmpty() ? "?" : v;
    }

    private static String q(int v) {
      return v < 0 ? "?" : String.valueOf(v);
    }

    private static String cut(String s, int max) {
      return s == null ? "" : s.length() <= max ? s : s.substring(0, Math.max(0, max - 1)) + "~";
    }

    /** 逗号列表里的名字（空串 / "-" / "none" = 没有） */
    static List<String> list(String v) {
      List<String> out = new ArrayList<>();
      if (v == null || v.isEmpty() || v.equals("-") || v.equals("none")) return out;
      for (String s : v.split(",")) if (!s.isEmpty()) out.add(s);
      return out;
    }

    // ------------------------------------------------------------ 结果

    /** 一个图形 API（gl / vk）的每帧数字（来自 trace.frame.<api>.*、bo.sum.<api>、ctx.sum.<api>）；读不到的是 -1 / NaN */
    static final class Api {
      final String name;
      /** 有没有 trace.g0c.<api> 行；status：PASS FAIL SKIP 或 "-" */
      boolean seen;
      String status = "-", reason = "";
      /** 稳态（同步套第 5..59 帧）的 nk（kgsl ioctl 次数）/ nf（转发层要处理的总数）分位 */
      int nkP50 = -1, nkP95 = -1, nkMax = -1, nkMin = -1, nfP50 = -1, nfP95 = -1, nfMax = -1, steadyN = -1;
      /** 流水线套（第 5..59 帧） */
      int pNkP50 = -1, pNkP95 = -1, pNfP50 = -1, pNfP95 = -1;
      /** 含首帧的全部 60 帧 */
      int allNkMax = -1, allNfMax = -1;
      /** 首帧（同步套第 0 帧）的 nk / nf；setup 阶段的 nk / nf / BO 次数 */
      int firstNk = -1, firstNf = -1, setupNk = -1, setupNf = -1, setupAlloc = -1, setupImport = -1;
      String setupTop = "";
      /** 稳态每帧新分配 BO 的 p95；PERFCOUNTER 在稳态里的次数 */
      int steadyAllocP95 = -1, perfInSteady = -1, perfErr = -1;
      /** BO：整个阶段的次数、存活峰值、导入峰值 */
      int boAlloc = -1, boImport = -1, boFree = -1, boInfo = -1, liveMaxN = -1, importLiveMax = -1, liveEndN = -1;
      double liveMaxMb = Double.NaN, liveEndMb = Double.NaN, maxMb = Double.NaN, totalMb = Double.NaN;
      /** 前几个 cmd（"名 每帧p50"），按稳态总次数 */
      final List<String> topCmds = new ArrayList<>();

      Api(String name) {
        this.name = name;
      }

      boolean hasN() {
        return nfP95 >= 0 || nkP95 >= 0;
      }
    }

    static final class Result {
      /** G0C_COMPLETE / G0C_PARTIAL / G0C_FAILED */
      String gate = "G0C_FAILED";
      /** abi / vk / frames：OK PARTIAL FAIL SKIP；qti：ACCEPTS_REWRITE REJECTS_REWRITE NO_ID_INTS（v120）INCONCLUSIVE NA */
      String abi = "SKIP", vk = "SKIP", frames = "SKIP", qti = "NA";
      boolean complete;
      /** 第一条未达标理由（ASCII 单词） */
      String reason = "none";
      String abiWhy = "", vkWhy = "", framesWhy = "";
      String qtiReason = "none", qtiRejects = "none";
      boolean qtiStrong, qtiCrash;
      /** v118：判决级别（import / lock / gl / -）、证据强度（none weak medium strong conclusive）、哪几遍（a / q / aq / -）；旧日志没有这些字段，级别按 gl 算（旧版只做 GL 读回） */
      String qtiLevel = "gl", qtiStrength = "none", qtiPass = "-";
      /** 梯子诊断：原因词 + A–E 提示；没有梯子 = 空 */
      String qtiCause = "", qtiHint = "-";
      /** 梯子每级的状态（RG 下标；"" = 没有）和是否跑过梯子 */
      final String[] qtiLad = new String[NRG];
      boolean qtiLadder;
      /** 各遍用的使用级别 / 级别 / 降级情况（来自 qti.evid） */
      String qtiUseA = "", qtiUseQ = "", qtiLvlA = "", qtiLvlQ = "", qtiAFirst = "-", qtiAErr = "-", qtiQFirst = "-", qtiQErr = "-";
      boolean qtiAFb, qtiQFb;
      final Api gl = new Api("gl"), vkn = new Api("vk");
      // abi 汇总
      int abiTotal = -1, abiParsed = -1, abiBad = -1, llMax = -1, relrStd = -1, relrAndroid = -1, apacked = -1, tls = -1, unresPhone = -1, llUnk = -1, incompleteExt = 0, sysUndUnique = -1, ms = -1;
      String llBy = "", noteHist = "", alHist = "", byProv = "";
      // vk 汇总
      int e0Present = -1, devExtN = -1, instExtN = -1;
      final List<String> e0Missing = new ArrayList<>(), xMissing = new ArrayList<>(), iMissing = new ArrayList<>();
      // 配额建议（计划 §13.3，建议，不是门槛）
      int quotaObj = -1, quotaBytesMb = -1, globalMb = -1;
      final List<String> warnings = new ArrayList<>(), notes = new ArrayList<>();
      /** 手机总内存 MB（g0c.preflight 里的 mem_total_mb），算全局上限用；未知 -1 */
      int memTotalMb = -1;

      Result() {
        java.util.Arrays.fill(qtiLad, "");
      }
    }

    // ------------------------------------------------------------ 判决

    static Result decide(Map<String, Rec> m) {
      Result r = new Result();
      if (m == null) m = new LinkedHashMap<>();
      try {
        decideInner(m, r);
      } catch (RuntimeException e) {
        r.warnings.add("判决出错：" + e.getClass().getSimpleName());
        r.complete = false;
      }
      return r;
    }

    private static boolean anyG0c(Map<String, Rec> m) {
      for (String id : m.keySet()) if (isG0cId(id)) return true;
      return false;
    }

    private static void readApi(Map<String, Rec> m, Api a) {
      String n = a.name;
      Rec run = m.get("trace.g0c." + n);
      if (run != null) {
        a.seen = true;
        a.status = run.status.equals("INFO") ? "PASS" : run.status;
        a.reason = run.get("reason");
      }
      Rec st = m.get("trace.frame." + n + ".steady");
      a.nkP50 = iv(st, "nk_p50");
      a.nkP95 = iv(st, "nk_p95");
      a.nkMax = iv(st, "nk_max");
      a.nkMin = iv(st, "nk_min");
      a.nfP50 = iv(st, "nf_p50");
      a.nfP95 = iv(st, "nf_p95");
      a.nfMax = iv(st, "nf_max");
      a.steadyN = iv(st, "n");
      Rec pp = m.get("trace.frame." + n + ".pipe");
      a.pNkP50 = iv(pp, "nk_p50");
      a.pNkP95 = iv(pp, "nk_p95");
      a.pNfP50 = iv(pp, "nf_p50");
      a.pNfP95 = iv(pp, "nf_p95");
      Rec al = m.get("trace.frame." + n + ".all");
      a.allNkMax = iv(al, "nk_max");
      a.allNfMax = iv(al, "nf_max");
      Rec fi = m.get("trace.frame." + n + ".first");
      if (fi != null) {
        a.firstNk = firstOf(fi.get("nk"));
        a.firstNf = firstOf(fi.get("nf"));
      }
      Rec su = m.get("trace.frame." + n + ".setup");
      a.setupNk = iv(su, "nk");
      a.setupNf = iv(su, "nf");
      a.setupAlloc = iv(su, "alloc");
      a.setupImport = iv(su, "import");
      a.setupTop = su == null ? "" : su.get("top");
      Rec pf = m.get("trace.frame." + n + ".perf");
      a.perfInSteady = iv(pf, "in_steady");
      a.perfErr = iv(pf, "err");
      Rec bo = m.get("bo.sum." + n);
      a.boAlloc = iv(bo, "alloc");
      a.boImport = iv(bo, "import");
      a.boFree = iv(bo, "free");
      a.boInfo = iv(bo, "info");
      a.liveMaxN = iv(bo, "live_max_n");
      a.importLiveMax = iv(bo, "import_live_max");
      a.liveEndN = iv(bo, "live_end_n");
      a.liveMaxMb = dv(bo, "live_max_mb");
      a.liveEndMb = dv(bo, "live_end_mb");
      a.steadyAllocP95 = iv(bo, "steady_alloc_p95");
      Rec bs = m.get("bo.size." + n);
      a.maxMb = dv(bs, "max_mb");
      a.totalMb = dv(bs, "total_mb");
      // 前 3 个 cmd
      for (int i = 1; i <= 3; i++) {
        Rec c = m.get(String.format(Locale.ROOT, "trace.frame.%s.cmd.%02d", n, i));
        if (c == null || c.get("cmd").isEmpty()) break;
        a.topCmds.add(c.get("cmd") + " " + c.get("per_p50") + "/帧");
      }
    }

    private static int firstOf(String csv) {
      if (csv == null || csv.isEmpty()) return -1;
      int c = csv.indexOf(',');
      return (int) Math.max(-1, num(c < 0 ? csv : csv.substring(0, c)));
    }

    private static void decideInner(Map<String, Rec> m, Result r) {
      readApi(m, r.gl);
      readApi(m, r.vkn);
      Rec pre = m.get("g0c.preflight");
      r.memTotalMb = iv(pre, "mem_total_mb");
      boolean done = m.containsKey("done");
      boolean truncated = m.containsKey("truncated");
      if (!anyG0c(m)) {
        r.reason = "no_g0c";
        r.complete = false;
        r.warnings.add("没有 G0C 的数据（这份输入是 G0A / G0B 的，或者 G0C 一步都没跑成）");
        return;
      }
      // ---- abi ----
      Rec sum = m.get("lib.abi.sum"), sum2 = m.get("lib.abi.sum2"), sum3 = m.get("lib.abi.sum3"), stA = m.get("g0c.stage.abi");
      r.abiTotal = iv(sum, "total");
      r.abiParsed = iv(sum, "parsed");
      r.abiBad = iv(sum, "bad");
      r.ms = iv(sum, "ms");
      r.llMax = iv(sum2, "ll_max");
      r.llBy = sum2 == null ? "" : sum2.get("ll_by");
      r.relrStd = iv(sum2, "relr_std");
      r.relrAndroid = iv(sum2, "relr_android");
      r.apacked = iv(sum2, "apacked");
      r.tls = iv(sum2, "tls");
      r.unresPhone = iv(sum2, "unres_phone");
      r.llUnk = iv(sum2, "ll_unk");
      r.incompleteExt = Math.max(0, iv(m.get("vk.ext.n"), "incomplete"));
      r.noteHist = sum2 == null ? "" : sum2.get("note_hist");
      r.alHist = sum2 == null ? "" : sum2.get("al_hist");
      r.sysUndUnique = iv(sum3, "sys_und_unique");
      r.byProv = sum3 == null ? "" : sum3.get("by_prov");
      if (sum == null) {
        if (stA != null && stA.fail()) {
          r.abi = "FAIL";
          r.abiWhy = "stage_" + (stA.get("reason").isEmpty() ? "fail" : stA.get("reason"));
        } else {
          r.abi = "SKIP";
          r.abiWhy = stA != null && !stA.get("reason").isEmpty() ? stA.get("reason") : "no_data";
        }
      } else if (sum.fail()) {
        r.abi = r.abiParsed >= 1 ? "PARTIAL" : "FAIL";
        r.abiWhy = sum.get("reason").isEmpty() ? "fail" : sum.get("reason");
      } else if (stA != null && stA.fail()) {
        r.abi = "PARTIAL";
        r.abiWhy = "stage_" + (stA.get("reason").isEmpty() ? "fail" : stA.get("reason"));
      } else if (r.unresPhone > UNRES_PHONE_MAX) {  // 小的非零值（近似值，常是良性的）不降级，只在报告里记一笔
        r.abi = "PARTIAL";
        r.abiWhy = "unres_phone";
      } else if (sum.get("truncated_libs").length() > 0 && iv(sum, "truncated_libs") > 0) {
        r.abi = "PARTIAL";
        r.abiWhy = "truncated_libs";
      } else {
        r.abi = "OK";
      }
      // ---- vk ----
      Rec dev = m.get("vk.dev"), e0 = m.get("vk.chk.e0"), extn = m.get("vk.ext.n");
      r.devExtN = iv(extn, "dev_n") >= 0 ? iv(extn, "dev_n") : iv(dev, "dev_ext_n");
      r.instExtN = iv(extn, "inst_n") >= 0 ? iv(extn, "inst_n") : iv(dev, "inst_ext_n");
      r.e0Present = iv(e0, "present");
      if (dev == null) {
        r.vk = "SKIP";
        r.vkWhy = "no_data";
      } else if (dev.fail()) {
        r.vk = "FAIL";
        r.vkWhy = !dev.get("stage").isEmpty() ? dev.get("stage") : (dev.get("reason").isEmpty() ? "fail" : dev.get("reason"));
      } else if (e0 == null || extn == null) {
        r.vk = "PARTIAL";
        r.vkWhy = "no_e0_list";
      } else {
        r.vk = "OK";
      }
      if (e0 != null) for (String s : list(e0.get("miss"))) r.e0Missing.add(s);
      for (int i = 1; i <= 18; i++) {
        Rec x = m.get(String.format(Locale.ROOT, "vk.chk.x.%02d", i));
        if (x != null && x.get("ok").equals("0")) r.xMissing.add(x.get("name").startsWith("VK_") ? x.get("name").substring(3) : x.get("name"));
      }
      for (int i = 1; i <= 6; i++) {
        Rec x = m.get(String.format(Locale.ROOT, "vk.chk.i.%02d", i));
        if (x != null && x.get("ok").equals("0")) r.iMissing.add(x.get("name").startsWith("VK_") ? x.get("name").substring(3) : x.get("name"));
      }
      // ---- frames ----
      int pass = 0, ran = 0;
      for (Api a : new Api[] {r.gl, r.vkn}) {
        if (!a.seen) continue;
        if (a.status.equals("PASS")) pass++;
        if (!a.status.equals("SKIP")) ran++;
      }
      Rec tr = m.get("trace.g0c.run");
      if (pass == 2) {
        r.frames = "OK";
      } else if (pass == 1) {
        r.frames = "PARTIAL";
        Api bad = r.gl.status.equals("PASS") ? r.vkn : r.gl;
        r.framesWhy = bad.seen ? bad.name + "_" + (bad.reason.isEmpty() ? "fail" : bad.reason) : bad.name + "_missing";
      } else if (ran > 0) {
        r.frames = "FAIL";
        Api bad = r.gl.seen && !r.gl.status.equals("SKIP") ? r.gl : r.vkn;
        r.framesWhy = bad.name + "_" + (bad.reason.isEmpty() ? "fail" : bad.reason);
      } else {
        r.frames = "SKIP";
        r.framesWhy = tr != null && !tr.get("reason").isEmpty() ? tr.get("reason") : "no_data";
      }
      if (tr != null && tr.fail() && !tr.get("reason").isEmpty() && !r.frames.equals("OK")) r.framesWhy = tr.get("reason") + (r.framesWhy.isEmpty() ? "" : "," + r.framesWhy);
      // ---- qti ----
      Rec qv = m.get("qti.verdict");
      if (qv != null && !qv.get("verdict").isEmpty()) {
        r.qti = qv.get("verdict");
        r.qtiReason = qv.get("reason").isEmpty() ? "none" : qv.get("reason");
        r.qtiRejects = qv.get("rejects").isEmpty() ? "none" : qv.get("rejects");
        r.qtiStrong = qv.get("strong").equals("1");
        r.qtiCrash = qv.get("reason").equals("unsafe");
        if (levelOf(qv.get("level")) >= 0 && !qv.get("level").isEmpty()) r.qtiLevel = qv.get("level");
        r.qtiStrength = qv.get("strength").isEmpty() ? (r.qti.equals("REJECTS_REWRITE") ? "conclusive" : r.qtiStrong ? "strong" : r.qti.equals("ACCEPTS_REWRITE") || r.qti.equals("NO_ID_INTS") ? "weak" : "none") : qv.get("strength");
        r.qtiPass = qv.get("pass").isEmpty() ? "a" : qv.get("pass");
        qtiLadderInto(m, r);
      } else {
        r.qti = "NA";
        Rec stQ = m.get("g0c.stage.qti");
        r.qtiReason = stQ != null && !stQ.get("reason").isEmpty() ? stQ.get("reason") : "no_data";
        qtiLadderInto(m, r);
      }
      // ---- gate ----
      boolean abiOk = r.abi.equals("OK"), vkOk = r.vk.equals("OK"), frOk = r.frames.equals("OK");
      boolean dead = (r.abi.equals("FAIL") || r.abi.equals("SKIP")) && (r.vk.equals("FAIL") || r.vk.equals("SKIP")) && (r.frames.equals("FAIL") || r.frames.equals("SKIP")) && r.qti.equals("NA");
      if (abiOk && vkOk && frOk && !r.qti.equals("NA")) r.gate = "G0C_COMPLETE";
      else if (dead) r.gate = "G0C_FAILED";
      else r.gate = "G0C_PARTIAL";
      r.complete = r.gate.equals("G0C_COMPLETE") && !truncated && done;
      if (!done) r.warnings.add("没有看到结束行（G0 done），输出可能被截断");
      if (truncated) r.warnings.add("输出被截断过（truncated 行），个别明细不全");
      if (!abiOk) r.reason = "abi_" + (r.abiWhy.isEmpty() ? r.abi.toLowerCase(Locale.ROOT) : r.abiWhy);
      else if (!vkOk) r.reason = "vk_" + (r.vkWhy.isEmpty() ? r.vk.toLowerCase(Locale.ROOT) : r.vkWhy);
      else if (!frOk) r.reason = "frames_" + (r.framesWhy.isEmpty() ? r.frames.toLowerCase(Locale.ROOT) : r.framesWhy);
      else if (r.qti.equals("NA")) r.reason = "qti_" + r.qtiReason;
      r.reason = reasonWord(r.reason);
      stageWarnings(m, r);
      readingWarnings(m, r);
      quota(m, r);
    }

    /** 梯子 / 诊断 / 证据行（v118）读进 Result；旧日志没有就保持空 */
    static void qtiLadderInto(Map<String, Rec> m, Result r) {
      Rec lad = m.get("qti.lad");
      if (lad != null) {
        r.qtiLadder = true;
        for (int i = 0; i < NRG; i++) {
          String v = lad.get(RG[i]);
          r.qtiLad[i] = v.equals("-") || v.equals("open") ? "" : v;
        }
      }
      Rec dg = m.get("qti.diag");
      if (dg != null) {
        r.qtiCause = dg.get("cause");
        r.qtiHint = dg.get("hint").isEmpty() ? "-" : dg.get("hint");
      }
      Rec ev = m.get("qti.evid");
      if (ev != null) {
        r.qtiUseA = ev.get("use_a");
        r.qtiUseQ = ev.get("use_q");
        r.qtiLvlA = ev.get("lvl_a");
        r.qtiLvlQ = ev.get("lvl_q");
        r.qtiAFb = ev.get("a_fb").equals("1");
        r.qtiQFb = ev.get("q_fb").equals("1");
        r.qtiAFirst = ev.get("a_first").isEmpty() ? "-" : ev.get("a_first");
        r.qtiAErr = ev.get("a_err").isEmpty() ? "-" : ev.get("a_err");
        r.qtiQFirst = ev.get("q_first").isEmpty() ? "-" : ev.get("q_first");
        r.qtiQErr = ev.get("q_err").isEmpty() ? "-" : ev.get("q_err");
      }
    }

    /** 理由进 G0 行里：只留字母数字和 _ : , . -，截 40 */
    static String reasonWord(String s) {
      if (s == null || s.isEmpty()) return "none";
      StringBuilder b = new StringBuilder();
      for (int i = 0; i < s.length() && b.length() < 40; i++) {
        char c = s.charAt(i);
        b.append((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_' || c == ':' || c == ',' || c == '.' || c == '-' ? c : '_');
      }
      return b.toString();
    }

    private static void stageWarnings(Map<String, Rec> m, Result r) {
      for (String st : new String[] {"g0c.stage.trace", "g0c.stage.qti", "g0c.stage.abi"}) {
        Rec s = m.get(st);
        if (s == null) continue;
        if (s.fail() || s.status.equals("SKIP")) {
          String why = s.get("reason");
          r.warnings.add(st.substring("g0c.".length()) + (s.fail() ? " 失败" : " 没跑") + (why.isEmpty() ? "" : "：" + why));
        }
      }
      Rec run = m.get("trace.g0c.run");
      if (run != null && run.fail() && !run.get("signal").isEmpty()) r.warnings.add("追踪进程被信号 " + run.get("signal") + " 终止（只丢这一次追踪，主 App 不受影响）");
    }

    private static void readingWarnings(Map<String, Rec> m, Result r) {
      for (Api a : new Api[] {r.gl, r.vkn}) {
        String nm = a.name.equals("gl") ? "GL" : "Vulkan";
        if (a.steadyAllocP95 > 0) r.warnings.add(nm + " 稳态每帧还在新分配显存对象（p95=" + a.steadyAllocP95 + "），配额要按分配频率限速，不能只限总量");
        if (a.nkP50 > 0 && a.nkMax > 3 * a.nkP50) r.warnings.add(nm + " 稳态里有尖峰（最大 " + a.nkMax + "，是中位数 " + a.nkP50 + " 的 " + (a.nkMax / a.nkP50) + " 倍以上）");
        if (a.perfInSteady > 0) r.warnings.add(nm + " 稳态里出现 PERFCOUNTER 调用（" + a.perfInSteady + " 次）：D1 的规则表要给它");
        // GL 场景结束时没有 eglTerminate（EGL 上下文自己的显存对象本来就还在），这条对 GL 没有信息量，只对 Vulkan（对象都是显式销毁的）提示
        if (a.liveEndN > 2 && !a.name.equals("gl")) r.notes.add(nm + " 场景销毁后还有 " + a.liveEndN + " 个显存对象没释放（可能是驱动自己缓存的，也可能泄漏）");
      }
      if (m.containsKey("trace.g0c.def")) r.notes.add("N 是下界：场景是离屏渲染（没有 eglSwapBuffers / vkQueuePresent / BufferQueue 的 binder 往来），Vulkan 实例和物理设备枚举发生在追踪过滤器安装之前，那部分 kgsl 调用不在统计里");
      Rec sem = m.get("vk.sem");
      if (sem != null && iv(sem, "fails") > 0) r.notes.add("Vulkan 二进制信号量导出 sync_fd 失败 " + sem.get("fails") + " 次，之后不再用信号量（那几帧没有跨进程栅栏）");
      Rec cov = m.get("trace.g0c.cover");
      if (cov != null) {
        if (iv(cov, "dropped") > 0 || iv(cov, "slot_overflow") > 0 || iv(cov, "tslot_overflow") > 0)
          r.warnings.add("追踪不完整（events_dropped=" + cov.get("dropped") + " slot_overflow=" + cov.get("slot_overflow") + "），N 是下限");
        int out = iv(cov, "outside"), og = iv(cov, "outside_gpu");
        Rec runL = m.get("trace.g0c.run");
        int kgslCalls = runL == null ? -1 : iv(runL, "kgsl_calls");
        if (out > 0 && og > 0) {
          // 分母是 kgsl 调用总数（事件环封顶 65536 且含非 kgsl 事件，不能当分母）；没有它才退回事件数
          int tot = Math.max(1, kgslCalls > 0 ? kgslCalls : iv(cov, "events"));
          if (og * 10 > tot) r.warnings.add("帧窗口外的 GPU 调用占 " + (og * 100 / tot) + "%（异步线程干的），N 要读成下限");
        }
        if (iv(cov, "events") >= 65536) r.notes.add("事件环写满（65536 条），trace.txt 的逐事件明细被截断；帧直方图和计数不受影响");
        if (cov.get("mem_cap_hit").equals("1")) r.warnings.add("显存封顶（192 MB）被碰到过，场景被中止");
      }
      if (!r.e0Missing.isEmpty()) r.warnings.add("E0 缺：" + String.join(",", r.e0Missing));
      // unres_phone 是近似值（只解析 DT_NEEDED 找得到的提供者，LF_DIRS 不含 vndk / vndk-sp，宿主进程自己提供的符号没建模）：小的非零值常常是良性的，只在占比大时才降级
      if (r.unresPhone > UNRES_PHONE_MAX) r.warnings.add("闭包在手机自己的系统库里有 " + r.unresPhone + " 个符号解不出（>" + UNRES_PHONE_MAX + "）：ABI 结论不可信，先查探针");
      else if (r.unresPhone > 0) r.notes.add("闭包在手机自己的系统库里有 " + r.unresPhone + " 个符号解不出（近似值：只解析 DT_NEEDED 找得到的提供者，宿主进程自己提供的符号没建模；见 un.NNN 样本和 unres_libs）");
      if (r.relrStd > 0) r.warnings.add(r.relrStd + " 个库用标准 DT_RELR 重定位：旧客户机 bionic 可能静默漏重定位，E1 要先在 A14 上 dlopen 验证");
      if (r.llMax > 30) r.warnings.add("闭包要 API " + r.llMax + "（" + r.llBy + "）：高于 30，决定最低可行客户机版本");
      if (r.llMax >= 0) r.notes.add("LL-NDK 最大 API 只是下界：只统计 NDK 公开的 LL-NDK 符号" + (r.llUnk >= 0 ? "，另有 " + r.llUnk + " 个提供者符号不在表里（按 21 记）" : "") + (r.llMax <= 21 ? "；=21 并不表示 ABI 在 21 就够用" : ""));
      if (r.incompleteExt > 0) r.warnings.add("Vulkan 扩展清单不完整（缓冲放不下，incomplete=" + r.incompleteExt + "）：E0 清单可能漏项");
      if (r.qti.equals("INCONCLUSIVE") && !r.qtiReason.equals("none")) r.warnings.add("QTI 没有结论：" + r.qtiReason);
      else if (r.qti.equals("NO_ID_INTS")) r.notes.add("QTI：本探针没在句柄里认出 pid/id 样整数（只认等于本进程 pid / 头里 id 的值，认不出就是 0；启发式），可能不需要改写，仍要 E1 验证");
      if (r.qti.equals("REJECTS_REWRITE")) r.warnings.add("QTI：手机的图形缓冲管理器校验了句柄里的整数（" + r.qtiRejects + "）");
    }

    /** 配额建议（计划 §13.3 的公式；建议，不是门槛，S1 实施时仍要人工评审） */
    private static void quota(Map<String, Rec> m, Result r) {
      int ln = -1, li = 0, setup = 0;
      double lm = Double.NaN;
      boolean any = false;
      for (Api a : new Api[] {r.gl, r.vkn}) {
        if (a.liveMaxN < 0) continue;
        any = true;
        ln = Math.max(ln, a.liveMaxN);
        li = Math.max(li, Math.max(0, a.importLiveMax));
        if (!Double.isNaN(a.liveMaxMb)) lm = Double.isNaN(lm) ? a.liveMaxMb : Math.max(lm, a.liveMaxMb);
        setup = Math.max(setup, Math.max(0, a.setupAlloc) + Math.max(0, a.setupImport));
      }
      if (!any || Double.isNaN(lm)) return;
      boolean steadyAlloc = r.gl.steadyAllocP95 > 0 || r.vkn.steadyAllocP95 > 0;
      r.quotaObj = quotaObj(ln, li, setup, steadyAlloc);
      r.quotaBytesMb = quotaBytesMb(lm);
      r.globalMb = quotaGlobalMb(lm, r.memTotalMb);
    }

    /** Q_obj = max(1024, 2^ceil(log2(2 × (Ln + Li))))，且不低于 setup 的 alloc+import 的 1.5 倍；稳态还在分配则再乘 2 */
    static int quotaObj(int ln, int li, int setup, boolean steadyAlloc) {
      long x = 2L * (Math.max(0, ln) + Math.max(0, li));
      long p = 1;
      while (p < x && p < (1L << 30)) p <<= 1;
      long q = Math.max(1024, p);
      q = Math.max(q, (long) Math.ceil(1.5 * Math.max(0, setup)));
      if (steadyAlloc) q *= 2;
      return (int) Math.min(q, Integer.MAX_VALUE);
    }

    /** Q_bytes = max(256 MB, ceil(2 × Lm / 64) × 64 MB） */
    static int quotaBytesMb(double lm) {
      return (int) Math.max(256, Math.ceil(2 * Math.max(0, lm) / 64.0) * 64);
    }

    /** Q_global = min(0.15 × MemTotal, 1.5 × P × Lm)，P = 12；MemTotal 不知道就只用后一项 */
    static int quotaGlobalMb(double lm, int memTotalMb) {
      double byProc = 1.5 * 12 * Math.max(0, lm);
      double g = memTotalMb > 0 ? Math.min(0.15 * memTotalMb, byProc) : byProc;
      return (int) Math.max(0, Math.round(g));
    }

    /**
     * 一行判决（纯 ASCII，≤ 200 字节）：
     * {@code G0 INFO g0c.verdict gate=… complete=0|1 scope=G0C abi=… vk=… frames=… qti=… nk_gl_p50=… nk_gl_p95=… nf_gl_p95=… nk_vk_p50=… nk_vk_p95=… nf_vk_p95=… reason=…}
     */
    static String verdictLine(Result r) {
      StringBuilder b = new StringBuilder("G0 INFO g0c.verdict gate=").append(r.gate).append(" complete=").append(r.complete ? 1 : 0).append(" scope=G0C abi=").append(r.abi)
          .append(" vk=").append(r.vk).append(" frames=").append(r.frames).append(" qti=").append(r.qti);
      b.append(" nk_gl_p50=").append(nv(r.gl.nkP50)).append(" nk_gl_p95=").append(nv(r.gl.nkP95)).append(" nf_gl_p95=").append(nv(r.gl.nfP95));
      b.append(" nk_vk_p50=").append(nv(r.vkn.nkP50)).append(" nk_vk_p95=").append(nv(r.vkn.nkP95)).append(" nf_vk_p95=").append(nv(r.vkn.nfP95));
      b.append(" reason=").append(r.reason.isEmpty() ? "none" : r.reason);
      return b.toString();
    }

    // ------------------------------------------------------------ 中文读数（弹窗和摘要共用）

    /** 一帧转发 nf 次的耗时读数：按三个每次代价（µs）算毫秒和占 120 Hz 帧的比例 */
    static String costLine(String who, int nf) {
      if (nf < 0) return "";
      StringBuilder b = new StringBuilder("读数: 按每次 ").append(f1(COST_US[0])).append("µs，").append(who).append(" p95 一帧多花 ");
      for (int i = 0; i < COST_US.length; i++) {
        double ms = nf * COST_US[i] / 1000.0;
        if (i == 0) b.append(f2(ms)).append("ms（占 120Hz 帧 ").append(f1(ms / FRAME_MS_120 * 100)).append("%）");
        else b.append("；按").append(i == 1 ? "3.9µs " : "直调 0.55µs ").append(f2(ms)).append("ms");
      }
      return b.append("。").toString();
    }

    /** 按 §13.2 的阈值读 nf_p95 */
    static String nfReading(int nfP95) {
      if (nfP95 < 0) return "";
      if (nfP95 <= 100) return "每帧 ≤100 次：最坏约 0.7ms，转发层不需要批量化";
      if (nfP95 <= 300) return "每帧 100–300 次：按 6.7µs 是 0.7–2.0ms，要靠直调或确认可并行才够，G4 之前做 E8";
      return "每帧 >300 次：超过 2ms，转发调用要批量化 / 减少陷入，否则 UI 路径仍应走 R1";
    }

    // ------------------------------------------------------------ QTI：试验文件、判决

    /** QTI 判决的输入（计数；和 tools/qti-vectors.txt 的列一一对应） */
    static final class QtiIn {
      boolean prodOk, xproc, crash;
      /** 这一遍请求的使用级别（UM_*）；0 = 没给，按 GL 算 */
      int useMode;
      /** 结果码 1..7，0 = 没有 */
      int ctrl1, ctrl2;
      int relPlanned, relDone, nPid, nId, rOk, rStableBad, rOdd, rFlakyBad;
      /** gpi（pid 与 id 整组归零）的第一次结果：0 没跑 1 OK 2 bad */
      int gpi;
      /** magic 类（正对照）：做了几个 / 其中被接受（OK）几个 */
      int magDone, magOk;
      /** 信息：small / other 类里稳定的拒绝类个数（不进判决；pid 样整数多半落在 other 类里） */
      int rejSo;
      /** 稳态非 OK 的类，逗号分隔，没有是 "none" */
      String rejects = "none";
    }

    static final class QtiOut {
      String verdict = "INCONCLUSIVE", reason = "none", rejects = "none";
      /** none weak medium strong conclusive：import 级的拒绝是 conclusive，import 级的接受只是必要条件（weak）；strong 只在 gl 级 + 正对照 + gpi ok；lock 级最多 medium */
      String strength = "none";
      boolean strong, crash;
      /** 判决依据的级别（L_*；对照没通过时 0） */
      int level;
      /** 对照导入通过但 GPU / lock 使用失败（NOUSE / BADC）：整遍降成 import 级判 */
      boolean useUnavail;
    }

    /** import 级比较对照用：OK / NOUSE / BADC 都算「导入通过」 */
    static int ctrlClass(int c) {
      return (c == R_NOUSE || c == R_BADC) ? R_OK : c;
    }

    /** 进判决的类：pid id gpid gid gpi（手机 mapper 层面的身份整数）。hid 只测 GraphicBuffer 自己的解析器，gmin 已取消，几何 / 大小 / 头 / 小值 / 其它只做 recv + describe，都只作信息 */
    static boolean relevantCls(int c) {
      return c == 2 || c == 3 || c == 10 || c == 11 || c == 12;
    }

    /** 哪些类的接受者还要拿去 EGL 导入 + 读回（GPU 使用）：ctrl magic pid id hid gpid gid gpi；其余只到 describe（和 gpuqti_core.h gq_cls_gl_use 一致） */
    static boolean glUseCls(int c) {
      return c == 0 || c == 1 || c == 2 || c == 3 || c == 4 || c == 10 || c == 11 || c == 12;
    }

    /**
     * 按顺序判，先命中先出（Java 权威；C 版 gq_verdict 只给 host 测试对拍，共享向量 tools/qti-vectors.txt）。
     * 对照 OK -> 级别 = 请求的使用级别；对照 NOUSE / BADC（导入通过、GPU / lock 使用失败）-> 级别降成 import、useUnavail，后面照常判；
     * import 级的「拒绝」是确凿的；import 级的「接受」只是必要条件（weak，strong 恒假）；strong 只在 gl 级；lock 级最多 medium。
     * v120：对照通过、没有稳定拒绝 / 抖动 / 不可用、预算做完，而句柄里找不到 pid / id 样整数（nPid + nId == 0，启发式）-> NO_ID_INTS
     * （reason 仍写 no_id_ints；强度恒 weak、strong 恒假：证据只有「对照通过」，相关试验可以一个都没做，不能比同级 ACCEPTS 的弱档还强）。
     * 顺序在 budget 之后、ACCEPTS 之前，所以预算没做完仍是 INCONCLUSIVE。
     */
    static QtiOut qtiVerdict(QtiIn in) {
      QtiOut o = new QtiOut();
      if (in == null || !in.prodOk) {
        o.reason = "produce_failed";
        return o;
      }
      int lv = in.useMode != 0 ? modeLevel(in.useMode) : L_GL;
      if (in.ctrl1 == R_NOUSE || in.ctrl1 == R_BADC) {
        lv = L_IMPORT;
        o.useUnavail = true;
      } else if (in.ctrl1 != R_OK) {
        if (in.ctrl1 <= 0 || in.ctrl1 >= RN.length) o.reason = "ctrl_missing";
        else if (in.ctrl1 == R_REJ && in.xproc) o.reason = "ctrl_rejected_xproc";
        else o.reason = "ctrl_fail:" + RN[in.ctrl1];
        return o;
      }
      o.level = lv;
      if (in.ctrl2 > 0 && (lv == L_IMPORT ? ctrlClass(in.ctrl2) != ctrlClass(in.ctrl1) : in.ctrl2 != in.ctrl1)) {
        o.reason = "ctrl_drift";
        return o;
      }
      if (in.rStableBad > 0) {
        o.verdict = "REJECTS_REWRITE";
        o.strength = "conclusive";
        o.rejects = in.rejects == null || in.rejects.isEmpty() ? "none" : in.rejects;
        o.crash = in.crash;
        if (in.crash) o.reason = "unsafe";
        return o;
      }
      if (in.rFlakyBad > 0) {
        o.reason = "flaky";
        return o;
      }
      if (in.rOdd > 0) {  // 接受了但描述 / 读回不对：不是拒绝，也不是干净的接受
        o.rejects = in.rejects == null || in.rejects.isEmpty() ? "none" : in.rejects;
        o.reason = "accepted_unusable";
        return o;
      }
      if (in.relDone < in.relPlanned) {
        o.reason = "budget";
        return o;
      }
      if (in.nPid + in.nId == 0) {  // hid 不算：它只测 GraphicBuffer 自己的解析器
        // v120：对照通过、没有拒绝 / 抖动、预算做完，而句柄里找不到 pid / id 样整数 -> 正面标签 NO_ID_INTS（启发式，强度恒 weak）
        o.verdict = "NO_ID_INTS";
        o.reason = "no_id_ints";
        o.strength = "weak";
        return o;
      }
      if (in.relDone >= 6 && in.rOk == in.relDone) {
        boolean posCtrl = in.magDone > 0 && in.magOk < in.magDone;  // 正对照：至少有一个魔数改写被拒，说明改写真的碰到了 mapper 解析的字节
        o.verdict = "ACCEPTS_REWRITE";
        o.strong = lv == L_GL && in.gpi == 1 && posCtrl;
        o.strength = o.strong ? "strong" : (lv == L_LOCK && in.gpi == 1 && posCtrl) ? "medium" : "weak";
        if (!posCtrl) o.reason = "no_pos_control";
        else if (in.gpi == 0) o.reason = "group_untested";
        return o;
      }
      o.reason = "too_few";
      return o;
    }

    /** 两遍合并的结果（和 gpuqti_core.h gq_combine 一致，共享向量 tools/qti-combine-vectors.txt） */
    static final class QtiComb {
      String verdict = "INCONCLUSIVE", reason = "none", rejects = "none", strength = "none", pass = "-";
      boolean strong, crash;
      int level, lvlA, lvlQ;
    }

    private static void listAdd(StringBuilder b, String csv) {
      for (String w : list(csv)) {
        boolean have = false;
        for (String x : b.toString().split(",")) if (x.equals(w)) have = true;
        if (!have) b.append(b.length() > 0 ? "," : "").append(w);
      }
    }

    /**
     * A = GPU 缓冲（D1 真正要用的那类缓冲，A 决定级别），Q = 可锁缓冲（只到 lock 级，额外证据）。null = 这一遍没做。
     * 1 任一遍稳定拒绝 -> REJECTS（pass = a / q / aq，确凿）；2 A 接受 -> ACCEPTS（Q 也接受则 aq），级别 / 强度取 A 的；
     * 3 A 没结论（reason 不是 accepted_unusable / flaky 这类反面证据）而 Q 接受 -> ACCEPTS pass=q，级别 Q 的、强度 <= medium；4 其它 -> INCONCLUSIVE，理由取 A 的（A 没做取 Q 的）。
     */
    /** A 遍有反面证据 / 自己的前提没成立（对照导入失败、漂移、prime_fail、事后分配失败）：不能靠 Q 翻成接受 */
    static boolean aEvidenceAgainst(String r) {
      return r.equals("accepted_unusable") || r.equals("flaky") || r.startsWith("ctrl_") || r.equals("prime_fail") || r.equals("post_alloc_failed");
    }

    static QtiComb qtiCombine(QtiOut a, QtiOut q) {
      QtiComb o = new QtiComb();
      boolean ra = a != null && a.verdict.equals("REJECTS_REWRITE"), rq = q != null && q.verdict.equals("REJECTS_REWRITE");
      boolean aa = a != null && a.verdict.equals("ACCEPTS_REWRITE"), aq = q != null && q.verdict.equals("ACCEPTS_REWRITE");
      boolean na = a != null && a.verdict.equals("NO_ID_INTS"), nq = q != null && q.verdict.equals("NO_ID_INTS");
      o.lvlA = a == null ? 0 : a.level;
      o.lvlQ = q == null ? 0 : q.level;
      if (a == null && q == null) {
        o.reason = "no_pass";
        return o;
      }
      if (ra || rq) {
        QtiOut f = ra ? a : q;
        o.verdict = "REJECTS_REWRITE";
        o.strength = "conclusive";
        o.pass = ra && rq ? "aq" : ra ? "a" : "q";
        StringBuilder rj = new StringBuilder();
        if (ra) listAdd(rj, a.rejects);
        if (rq) listAdd(rj, q.rejects);
        if (rj.length() > 0) o.rejects = rj.toString();
        o.crash = (ra && a.crash) || (rq && q.crash);
        if (o.crash) o.reason = "unsafe";
        o.level = f.level;
        return o;
      }
      if (aa) {
        o.verdict = "ACCEPTS_REWRITE";
        o.reason = a.reason;
        o.strength = a.strength;
        o.pass = aq ? "aq" : "a";
        o.level = a.level;
        o.strong = a.strong;
        return o;
      }
      if (aq && !(a != null && aEvidenceAgainst(a.reason))) {
        o.verdict = "ACCEPTS_REWRITE";
        o.reason = q.reason;
        o.strength = q.strength.equals("medium") ? "medium" : "weak";
        o.pass = "q";
        o.level = q.level;
        return o;
      }
      if (na) {  // NO_ID_INTS 低于 ACCEPTS、高于 INCONCLUSIVE；级别 / 强度取 A 的
        o.verdict = "NO_ID_INTS";
        o.reason = a.reason;
        o.strength = a.strength;
        o.pass = nq ? "aq" : "a";
        o.level = a.level;
        return o;
      }
      // NO_ID_INTS 的 Q 回退只在 A 这一遍没做时成立：A 做了但没结论（budget / too_few / produce_failed / layout…）时，
      // A 的句柄里可能有整数而没测完，Q 的「没找到」不能把它翻成正面（A 才是 D1 要用的缓冲）。强度恒 weak
      if (nq && a == null) {
        o.verdict = "NO_ID_INTS";
        o.reason = q.reason;
        o.strength = "weak";
        o.pass = "q";
        o.level = q.level;
        return o;
      }
      QtiOut f = a != null ? a : q;
      o.reason = f.reason;
      o.rejects = f.rejects;
      o.pass = a != null && q != null ? "aq" : a != null ? "a" : "q";
      o.level = f.level;
      return o;
    }

    // ------------------------------------------------------------ 梯子：互相独立的观测，一级失败不影响后面

    /**
     * qti-ladder.txt 的解析结果（{@code L <级> B} 开始、{@code L <级> E <状态> <egl> <gl> <px> <ms> <det>} 结束；进程死在某一级里就只有 B）。
     * 状态字：ok / okv1 / okv2（某个 GL 变体才通）/ nogl img tex fbo clear read mism（GL 使用的失败阶段）/ rej desc lock alloc dma / na / crash tmo（Java 补的）；"" = 没有。
     */
    static final class QtiLadder {
      final String[] st = new String[NRG], det = new String[NRG], px = new String[NRG];
      final int[] egl = new int[NRG], gl = new int[NRG], ms = new int[NRG];
      final boolean[] begun = new boolean[NRG], ended = new boolean[NRG];
      /** 最后一个只有 B 没有 E 的级；没有 -1 */
      int openRung = -1;

      QtiLadder() {
        for (int i = 0; i < NRG; i++) {
          st[i] = "";
          det[i] = "-";
          px[i] = "-";
          ms[i] = -1;
        }
      }

      private static int hex(String s) {
        if (s == null || s.isEmpty() || s.length() > 8) return -1;
        try {
          return (int) Long.parseLong(s, 16);
        } catch (NumberFormatException e) {
          return -1;
        }
      }

      /** dead[r] 非空 = 之前的进程死在 r 里（"crash" / "tmo"），盖在解析结果上 */
      static QtiLadder parse(String text, String[] dead) {
        QtiLadder l = new QtiLadder();
        if (text != null) {
          try {
            int from = 0, lines = 0;
            while (from < text.length() && lines < 2000) {
              int nl = text.indexOf('\n', from);
              if (nl < 0) break;
              String ln = text.substring(from, nl);
              from = nl + 1;
              lines++;
              if (ln.length() > 190 || !ln.startsWith("L ")) continue;
              String[] p = ln.trim().split(" +");
              if (p.length < 3) continue;
              int r = rungId(p[1]);
              if (r < 0) continue;
              if (p[2].equals("B") && p.length == 3) {
                l.begun[r] = true;
                l.ended[r] = false;
                l.st[r] = "";
                l.openRung = r;
              } else if (p[2].equals("E") && p.length == 9) {
                l.end(r, p);
              }
            }
          } catch (RuntimeException e) {
            // 解析不出来就用已有的
          }
        }
        if (dead != null) for (int r = 0; r < NRG && r < dead.length; r++) if (dead[r] != null && !dead[r].isEmpty()) l.st[r] = dead[r];
        return l;
      }

      private void end(int r, String[] p) {
        // L <级> E <st> <egl> <gl> <px> <ms> <det>  = 9 个词
        st[r] = cut(p[3], 7);
        egl[r] = hex(p[4]);
        gl[r] = hex(p[5]);
        px[r] = cut(p[6], 8);
        int m = -1;
        try {
          m = Integer.parseInt(p[7]);
        } catch (NumberFormatException ignored) {
        }
        ms[r] = m;
        det[r] = cut(p[8], 23);
        ended[r] = true;
        begun[r] = true;
        if (openRung == r) openRung = -1;
      }

      /** 所有已有状态字（没有的是 ""），按 RG 下标 */
      String[] states() {
        return st.clone();
      }
    }

    private static boolean stOk(String s) {
      return s != null && s.startsWith("ok");
    }

    private static boolean stNa(String s) {
      return s == null || s.isEmpty() || s.equals("na");
    }

    /**
     * 诊断：把梯子读成「NOUSE 的原因在哪一类」（g0cf-qti §2 的 A / B / C / D）。只是推断，不是证明。返回 {cause, hint}（hint = A 到 E，没有写 "-"）。
     * 和 gpuqti_core.h gq_diag 一一对应（共享向量 tools/qti-combine-vectors.txt 的 D 行）。
     */
    static String[] qtiDiag(String[] st) {
      String ps = st[RG_PSELF], cs = st[RG_CSELF], ci = st[RG_CIMP];
      if (ps == null) ps = "";
      if (cs == null) cs = "";
      if (ci == null) ci = "";
      String ca, hi = "-";
      if (stOk(ci)) {
        boolean plain = ci.equals("ok");
        ca = plain ? "gl_use_ok" : "gl_variant_needed";
        hi = plain ? "-" : "B";
      } else if (stNa(ci) && stNa(cs) && stNa(ps)) {
        ca = "no_gl_rungs";
      } else if (cs.equals("nogl") || ps.equals("nogl")) {
        ca = "gl_open_failed";
        hi = "A";
      } else if (stOk(cs)) {  // 消费者自己分配的缓冲能用，recv 导入的不能
        ca = stNa(ci) ? "import_gl_not_run" : "imported_handle_gpu_use";
        hi = stNa(ci) ? "-" : "C";
      } else if (stOk(ps) && !stNa(cs)) {  // 生产者自用能用，消费者自分配不能
        ca = "consumer_env";
        hi = "A";
      } else if (!stNa(cs) && !stNa(ps)) {  // 两个进程里同一函数在自己分配的缓冲上都不通
        ca = "recipe_or_platform";
        hi = "B";
      } else {
        ca = "unknown";
      }
      return new String[] {ca, hi};
    }

    /** qti-trials.txt 的解析结果（计划 §7.3 的 P / B / E 三种行）。容错：丢半行、乱码行、越界序号 */
    static final class QtiTrials {
      int nplan, pendIdx, pendRep, badLines;
      final int[] cls = new int[MAX_PLAN + 1], mut = new int[MAX_PLAN + 1];
      final String[] target = new String[MAX_PLAN + 1], newhex = new String[MAX_PLAN + 1];
      /** [idx][rep]：结果码（0 = 没有）、errno / 信号名、毫秒（-1 = 没有）、有没有开始过 */
      final int[][] r = new int[MAX_PLAN + 1][3], ms = new int[MAX_PLAN + 1][3];
      final String[][] err = new String[MAX_PLAN + 1][3];
      final boolean[][] started = new boolean[MAX_PLAN + 1][3];

      QtiTrials() {
        for (int i = 0; i <= MAX_PLAN; i++) {
          target[i] = "-";
          newhex[i] = "-";
          err[i][1] = err[i][2] = "-";
          ms[i][1] = ms[i][2] = -1;
        }
      }

      static QtiTrials parse(String text) {
        QtiTrials t = new QtiTrials();
        if (text == null) return t;
        try {
          int from = 0, len = text.length(), lines = 0;
          while (from < len && lines < 4000) {
            int nl = text.indexOf('\n', from);
            if (nl < 0) break;  // 最后的半行（被杀时正在写的）不要
            String ln = text.substring(from, nl);
            from = nl + 1;
            lines++;
            if (ln.length() > 190) {
              t.badLines++;
              continue;
            }
            t.line(ln);
          }
        } catch (RuntimeException e) {
          // 解析不出来就用已有的
        }
        return t;
      }

      private static int toInt(String s) {
        if (s == null || s.isEmpty() || s.length() > 9) return -1;
        try {
          return Integer.parseInt(s);
        } catch (NumberFormatException e) {
          return -1;
        }
      }

      private static int rcode(String s) {
        for (int i = 1; i < RN.length; i++) if (RN[i].equals(s)) return i;
        return 0;
      }

      private static int indexOf(String[] a, String s) {
        for (int i = 0; i < a.length; i++) if (a[i].equals(s)) return i;
        return -1;
      }

      private void line(String ln) {
        if (ln.length() < 3) {
          if (!ln.isEmpty()) badLines++;
          return;
        }
        String[] p = ln.trim().split(" +");
        char k = ln.charAt(0);
        if (k == 'P' && p.length == 6 && p[0].equals("P")) {
          int idx = toInt(p[1]), c = indexOf(CLS, p[2]), mu = indexOf(MUT, p[4]);
          if (idx >= 1 && idx <= MAX_PLAN && c >= 0 && mu >= 0) {
            cls[idx] = c;
            mut[idx] = mu;
            target[idx] = cut(p[3], 15);
            newhex[idx] = cut(p[5], 15);
            if (idx > nplan) nplan = idx;
          } else badLines++;
        } else if (k == 'B' && p.length == 3 && p[0].equals("B")) {
          int idx = toInt(p[1]), rep = toInt(p[2]);
          if (idx >= 1 && idx <= MAX_PLAN && (rep == 1 || rep == 2)) {
            started[idx][rep] = true;
            pendIdx = idx;
            pendRep = rep;
          } else badLines++;
        } else if (k == 'E' && p.length == 6 && p[0].equals("E")) {
          int idx = toInt(p[1]), rep = toInt(p[2]), code = rcode(p[3]), msv = toInt(p[5]);
          if (idx >= 1 && idx <= MAX_PLAN && (rep == 1 || rep == 2) && code >= R_OK && code <= R_BADC) {
            r[idx][rep] = code;
            err[idx][rep] = cut(p[4], 15);
            ms[idx][rep] = msv;
            started[idx][rep] = true;
            if (pendIdx == idx && pendRep == rep) pendIdx = pendRep = 0;
          } else badLines++;
        } else badLines++;
      }

      /**
       * Java 看到消费者死了：把挂起的 (idx, rep) 记成 CRASH / TMO（err 是信号名或 "-"）。返回下一步 {idx, rep}；没有挂起的返回 null。
       * 第一次死了就再试一次（rep 2：崩溃能不能复现），第二次死了就跳到下一个试验。
       */
      int[] death(int code, String errName) {
        int i = pendIdx, rep = pendRep;
        if (i <= 0) return null;
        r[i][rep] = code;
        err[i][rep] = errName == null || errName.isEmpty() ? "-" : cut(errName, 15);
        ms[i][rep] = -1;
        pendIdx = pendRep = 0;
        return rep == 1 ? new int[] {i, 2} : new int[] {i + 1, 1};
      }

      /** 没有挂起时从哪继续：第一个没有任何结果的序号（第一次非 OK 且只跑了一次的，续跑 rep 2）；全做完是 {nplan + 1, 1} */
      int[] next() {
        for (int i = 1; i <= nplan; i++) {
          if (r[i][1] == 0) return new int[] {i, 1};
          if (r[i][1] != R_OK && r[i][2] == 0) return new int[] {i, 2};
        }
        return new int[] {nplan + 1, 1};
      }

      /** 把别处已经判定的死亡（序号 idx 第 rep 次）并进来（重新解析文件之后用） */
      void applyDeath(int idx, int rep, int code, String errName) {
        if (idx < 1 || idx > MAX_PLAN || (rep != 1 && rep != 2)) return;
        r[idx][rep] = code;
        err[idx][rep] = errName == null || errName.isEmpty() ? "-" : cut(errName, 15);
        ms[idx][rep] = -1;
        started[idx][rep] = true;
        if (pendIdx == idx && pendRep == rep) pendIdx = pendRep = 0;
      }

      /** 目前有多少个序号有结果 */
      int doneCount() {
        int n = 0;
        for (int i = 1; i <= nplan; i++) if (r[i][1] != 0) n++;
        return n;
      }
    }

    /** 试验汇总：每类计划数 / 做了几个 / 各结果的个数，加判决输入 */
    static final class QtiSum {
      final QtiIn in = new QtiIn();
      final int[] planned = new int[CLS.length], trials = new int[CLS.length];
      final int[][] n = new int[CLS.length][RN.length];
      int done, reps;
    }

    /** gq_import 的本地管道失败（和 mapper 的拒绝区分开）：err 以 socketpair / send_ 开头 */
    static boolean plumbingErr(String e) {
      return e != null && (e.startsWith("socketpair") || e.startsWith("send_"));
    }

    /** 序号 i 第一次的结果码；本地管道失败的 REJ 当 TMO（基础设施失败，不是 mapper 的拒绝） */
    private static int ctrlCode(QtiTrials t, int i) {
      int r = t.r[i][1];
      return r == R_REJ && plumbingErr(t.err[i][1]) ? R_TMO : r;
    }

    static QtiSum summarize(QtiTrials t, int nPid, int nId, boolean prodOk, boolean xproc) {
      return summarize(t, nPid, nId, prodOk, xproc, UM_GLR);
    }

    static QtiSum summarize(QtiTrials t, int nPid, int nId, boolean prodOk, boolean xproc, int useMode) {
      QtiSum s = new QtiSum();
      QtiIn in = s.in;
      in.useMode = useMode;
      in.prodOk = prodOk;
      in.xproc = xproc;
      in.nPid = Math.max(0, nPid);
      in.nId = Math.max(0, nId);
      in.ctrl1 = ctrlCode(t, 1);
      in.ctrl2 = t.nplan > 1 ? ctrlCode(t, t.nplan) : 0;
      StringBuilder rej = new StringBuilder();
      for (int i = 1; i <= t.nplan; i++) {
        int c = t.cls[i], r1 = t.r[i][1], r2 = t.r[i][2];
        boolean bad = r1 > R_OK, rejectLike = r1 == R_REJ || r1 == R_CRASH || r1 == R_TMO;
        // 本地管道失败（socketpair / send_*）不是 mapper 的拒绝，是基础设施失败：永远算不稳定（INCONCLUSIVE），不进 REJECTS
        boolean infra = (r1 == R_REJ && plumbingErr(t.err[i][1])) || (r2 == R_REJ && plumbingErr(t.err[i][2]));
        // 稳定：死亡（CRASH / TMO）必须有第二次同样的结果才算（试验只跑了一次就被中断时 r2 == 0，不能当拒绝）；其它第一次非 OK 的没有第二次也算稳定
        boolean stable = !infra && ((r1 == R_CRASH || r1 == R_TMO) ? (r2 != 0 && r2 == r1) : (r2 == 0 || r2 == r1));
        s.planned[c]++;
        if (r1 != 0) {
          s.done++;
          s.trials[c]++;
          s.n[c][r1]++;
        }
        if (r2 != 0) s.reps++;
        if (c == 1 && r1 != 0) {
          in.magDone++;
          // 正对照只认确认过的拒绝：干净的 REJ，或第二次同样的 DESC / CRASH；一次性的 NOUSE / BADC / TMO / 死亡 / 管道失败都不算（magOk = 没有被确认拒绝的个数）
          boolean pos = bad && !infra && (r1 == R_REJ ? stable : ((r1 == R_DESC || r1 == R_CRASH) && r2 == r1));
          if (!pos) in.magOk++;
        }
        if ((c == 7 || c == 8) && bad && rejectLike && stable) in.rejSo++;
        if (!relevantCls(c)) continue;
        in.relPlanned++;
        if (r1 == 0) continue;
        in.relDone++;
        if (c == 12) in.gpi = bad ? 2 : 1;
        if (!bad) {
          in.rOk++;
          continue;
        }
        if (!stable) {
          in.rFlakyBad++;
          continue;
        }
        if (!rejectLike) in.rOdd++;
        else {
          in.rStableBad++;
          if (r1 == R_CRASH || r1 == R_TMO) in.crash = true;
        }
        String nm = CLS[c];
        boolean have = false;
        for (String w : rej.toString().split(",")) if (w.equals(nm)) have = true;
        if (!have) rej.append(rej.length() > 0 ? "," : "").append(nm);
      }
      if (rej.length() > 0) in.rejects = rej.toString();
      return s;
    }

    /** 消费者阶段的运行情况（GpuProbeC 填，qtiLines 用） */
    static final class QtiRun {
      int spawns, crashes, timeouts;
      long ms;
      /** 每次续跑的起点（序号） */
      final List<Integer> resumedAt = new ArrayList<>();
      /** 消费者自己返回的失败 / 跳过行（G0 FAIL|SKIP qti.cons ...），没有就空 */
      String consLine = "";
      /** 重启次数用完了（剩下的试验没跑） */
      boolean respawnCap;
      /** 新进程里原样句柄（prime）都导不进 / 读不回：停了，不在不干净的状态上继续 */
      boolean primeFail;
      /** 杀不掉的消费者进程（/proc 里还在）：不再起新的 */
      boolean unkillable;
      /** 阶段结束后的健康检查（新分配 + 释放一块 AHardwareBuffer）：""=没做 "ok" "fail" */
      String post = "";
      long postMs;
    }

    /** 一遍试验（A = GPU 缓冲 / Q = 可锁缓冲）的输入：试验文件解析结果、进程运行情况、用的使用级别 */
    static final class QtiPass {
      QtiTrials t = new QtiTrials();
      QtiRun run = new QtiRun();
      /** 用的使用级别 UM_*（降级重跑后是 UM_IMPORT）和 GL 变体 */
      int mode = UM_GLR, variant;
      /** qti-meta.txt 的内容 */
      String meta = "";
      /** 对照失败（NOUSE / BADC）后从原级别降成 import 重跑的：降级前第一次对照的结果码和 err */
      boolean fellBack;
      int firstCtrl;
      String firstErr = "-";
    }

    /** 整个 QTI 阶段：生产者信息、梯子、A 遍、Q 遍（可空） */
    static final class QtiFlow {
      String prodText = "", ladderText = "";
      /** 梯子：null = 没跑；进程死在某级里的记录（"crash" / "tmo"）、消费者进程数 / 崩溃 / 超时 */
      QtiLadder ladder;
      int ladSpawns, ladCrashes, ladTimeouts;
      QtiPass a = new QtiPass();
      QtiPass q;
    }

    /**
     * 把 qti.prod 文本（生产者 info()）+ qti-meta.txt + 试验文件解析结果（已经并进了死亡）变成 G0 行（只有 A 遍，旧接口）。永不抛异常。
     */
    static List<String> qtiLines(String prodText, String metaText, QtiTrials t, QtiRun run) {
      QtiFlow f = new QtiFlow();
      f.prodText = prodText;
      f.a.meta = metaText == null ? "" : metaText;
      f.a.t = t == null ? new QtiTrials() : t;
      f.a.run = run == null ? new QtiRun() : run;
      return qtiLines(f);
    }

    /**
     * 整个 QTI 阶段的 G0 行：qti.prod / qti.prodq、梯子（qti.gl.*、qti.lad、qti.rung.<级>、qti.diag）、A 遍（qti.hdr / ints / map / ctrl / cons / t.NNN / cls.<类> / run / a.verdict）、
     * Q 遍（qti.q.ctrl / cons / t.NNN（只有非 OK 的）/ cls.<类> / run / verdict）、合并判决 qti.verdict 和证据 qti.evid。永不抛异常。
     */
    static List<String> qtiLines(QtiFlow f) {
      List<String> out = new ArrayList<>();
      try {
        qtiLinesInner(out, f);
      } catch (RuntimeException e) {
        out.add("G0 FAIL qti.verdict reason=internal_" + e.getClass().getSimpleName());
      }
      return out;
    }

    private static void passThrough(List<String> out, String text, String... prefixes) {
      if (text == null || text.isEmpty()) return;
      int n = 0;
      for (String l : text.split("\n", -1)) {
        if (!l.startsWith("G0 ") || n >= 40) continue;
        String s = sanitize(l);
        String[] tk = s.split(" ", 4);
        if (tk.length < 3) continue;
        boolean ok = false;
        for (String p : prefixes) if (tk[2].equals(p) || (p.endsWith(".") && tk[2].startsWith(p))) ok = true;
        if (!ok) continue;
        out.add(s);
        n++;
      }
    }

    /** 一遍的评估结果 */
    private static final class PassEval {
      QtiSum s;
      QtiOut v;
      boolean heuristic, prodOk;
      int nPid, nId;
    }

    private static PassEval evalPass(QtiPass ps, Map<String, Rec> meta, Rec pr) {
      PassEval e = new PassEval();
      QtiRun run = ps.run;
      e.prodOk = pr != null && !pr.fail() && pr.get("alloc").equals("ok") && pr.get("reason").isEmpty();
      boolean layoutOk = pr != null && pr.get("layout").equals("ok");
      Rec ints = meta.get("qti.ints"), ctrl = meta.get("qti.ctrl");
      e.nPid = Math.max(0, iv(ints, "pid"));
      e.nId = Math.max(0, iv(ints, "id"));
      boolean xproc = ctrl == null || !ctrl.get("xproc").equals("0");
      e.s = summarize(ps.t, e.nPid, e.nId, e.prodOk, xproc, ps.mode);
      QtiOut v = qtiVerdict(e.s.in);
      if (!layoutOk && e.prodOk) {
        // 序列化头布局对不上 GB01 的假设（整数区靠猜）：控制试验两次都通过且有 pid / id 样整数才照常判并标 basis=heuristic；否则没有结论
        // （对照试验本身的失败理由更具体，保留）
        if (ctrlClass(e.s.in.ctrl1) == R_OK && ctrlClass(e.s.in.ctrl2) == R_OK && e.nPid + e.nId >= 1) {
          e.heuristic = true;
        } else if (!v.reason.startsWith("ctrl_")) {
          v = new QtiOut();
          v.reason = "layout";
        }
      }
      // 阶段中途停了 / 事后健康检查没过：数据不再可信，不报接受
      if (run.primeFail && !v.reason.startsWith("ctrl_") && !v.reason.equals("produce_failed")) {
        boolean rej = v.verdict.equals("REJECTS_REWRITE") && !v.crash;
        if (!rej) {
          int lv = v.level;
          v = new QtiOut();
          v.level = lv;
          v.reason = "prime_fail";
        }
      }
      if (run.post.equals("fail")) {
        if (v.verdict.equals("ACCEPTS_REWRITE") || v.verdict.equals("NO_ID_INTS")) {
          int lv = v.level;
          v = new QtiOut();
          v.level = lv;
        }
        v.reason = "post_alloc_failed";
      }
      e.v = v;
      return e;
    }

    private static String verdictLine(String id, QtiOut v, PassEval e, String pass) {
      return "G0 INFO " + id + " verdict=" + v.verdict + " strong=" + (v.strong ? 1 : 0) + " level=" + LV[v.level & 3] + " strength=" + v.strength + " pass=" + pass + " rejects=" + v.rejects
          + " reason=" + reasonWord(v.reason) + " n_pid=" + e.nPid + " n_id=" + e.nId + " basis=" + (e.heuristic ? "heuristic" : "use") + " rej_so=" + e.s.in.rejSo + " mag=" + e.s.in.magOk + "/"
          + e.s.in.magDone;
    }

    private static String clsNote(String t) {
      return t == null || t.isEmpty() ? "-" : cut(t, 15);
    }

    private static void passLines(List<String> out, String px, QtiPass ps, PassEval e, Map<String, Rec> meta, boolean onlyBad, String[] ints4names) {
      QtiRun run = ps.run;
      QtiTrials t = ps.t;
      StringBuilder res = new StringBuilder();
      for (int i = 0; i < run.resumedAt.size() && i < 12; i++) res.append(i > 0 ? "," : "").append(run.resumedAt.get(i));
      out.add("G0 INFO " + px + "cons spawns=" + run.spawns + " crashes=" + run.crashes + " timeouts=" + run.timeouts + " resumed_at=" + (res.length() == 0 ? "-" : res) + " ms=" + run.ms
          + (run.respawnCap ? " reason=respawn_cap" : "") + " mode=" + modeName(ps.mode) + (ps.variant > 0 ? " var=" + ps.variant : ""));
      // 试验行（按计划序号，不按执行顺序）
      for (int i = 1; i <= t.nplan && i <= MAX_PLAN; i++) {
        int r1 = t.r[i][1], r2 = t.r[i][2];
        if (onlyBad && r1 <= R_OK && r2 <= R_OK) continue;
        String er = r1 > R_OK ? t.err[i][1] : r2 > R_OK ? t.err[i][2] : "-";
        if (er == null || er.isEmpty()) er = "-";
        out.add(String.format(Locale.ROOT, "G0 INFO %st.%03d c=%s t=%s m=%s v=%s r=%s r2=%s e=%s ms=%s u=%s", px, i, CLS[t.cls[i]], t.target[i], MUT[t.mut[i]], t.newhex[i], RN[r1], RN[r2], er,
            r1 != 0 && t.ms[i][1] >= 0 ? String.valueOf(t.ms[i][1]) : "-", glUseCls(t.cls[i]) ? modeName(ps.mode) : "skip"));
      }
      Rec ints = meta.get("qti.ints");
      int[] ints4 = new int[CLS.length];
      ints4[1] = Math.max(0, iv(ints, "magic"));
      ints4[2] = e.nPid;
      ints4[3] = e.nId;
      ints4[5] = Math.max(0, iv(ints, "geom"));
      ints4[6] = Math.max(0, iv(ints, "size"));
      ints4[7] = Math.max(0, iv(ints, "small"));
      ints4[8] = Math.max(0, iv(ints, "other"));
      QtiSum s = e.s;
      for (int c = 0; c < CLS.length; c++) {
        if (s.planned[c] == 0) continue;
        out.add("G0 INFO " + px + "cls." + CLS[c] + " ints=" + ints4[c] + " trials=" + s.trials[c] + " ok=" + s.n[c][R_OK] + " rej=" + s.n[c][R_REJ] + " desc=" + s.n[c][R_DESC] + " nouse="
            + s.n[c][R_NOUSE] + " badc=" + s.n[c][R_BADC] + " crash=" + s.n[c][R_CRASH] + " tmo=" + s.n[c][R_TMO]);
      }
      out.add("G0 INFO " + px + "run planned=" + t.nplan + " done=" + s.done + " relevant_planned=" + s.in.relPlanned + " relevant_done=" + s.in.relDone + " reps=" + s.reps + " respawns="
          + Math.max(0, run.spawns - 1) + " ms=" + run.ms);
    }

    private static void qtiLinesInner(List<String> out, QtiFlow f) {
      Map<String, Rec> prod = parse(f.prodText == null ? "" : f.prodText);
      Map<String, Rec> metaA = parse(f.a.meta == null ? "" : f.a.meta);
      Map<String, Rec> metaQ = f.q == null ? new LinkedHashMap<>() : parse(f.q.meta == null ? "" : f.q.meta);
      passThrough(out, f.prodText, "qti.prod", "qti.prodq");
      Rec prQ = prod.get("qti.prodq");
      // ---- 梯子 ----
      String[] st = new String[NRG];
      for (int i = 0; i < NRG; i++) st[i] = "";
      if (f.ladder != null) {
        QtiLadder l = f.ladder;
        passThrough(out, f.ladderText, "qti.gl.");
        StringBuilder lb = new StringBuilder("G0 INFO qti.lad");
        for (int i = 0; i < NRG; i++) {
          String v = l.st[i].isEmpty() ? (i == RG_CVK ? "na" : l.begun[i] ? "open" : "-") : l.st[i];
          if (i == RG_CVK && l.st[i].isEmpty()) v = "na";
          st[i] = l.st[i];
          lb.append(' ').append(RG[i]).append('=').append(v);
        }
        lb.append(" spawns=").append(f.ladSpawns).append(" crashes=").append(f.ladCrashes).append(" timeouts=").append(f.ladTimeouts);
        out.add(lb.toString());
        for (int i = 0; i < NRG; i++) {
          if (l.st[i].isEmpty()) continue;
          out.add("G0 INFO qti.rung." + RG[i] + " st=" + l.st[i] + " egl=" + Integer.toHexString(Math.max(0, l.egl[i])) + " gl=" + Integer.toHexString(Math.max(0, l.gl[i])) + " px=" + l.px[i] + " ms=" + l.ms[i]
              + " det=" + l.det[i]);
        }
        String[] dg = qtiDiag(st);
        out.add("G0 INFO qti.diag cause=" + dg[0] + " hint=" + dg[1] + " mode_a=" + modeName(f.a.mode) + (f.a.variant > 0 ? "v" + f.a.variant : "") + " mode_q=" + (f.q == null ? "na" : modeName(f.q.mode)));
      }
      // ---- A 遍 ----
      passThrough(out, f.a.meta, "qti.hdr", "qti.ints", "qti.map.", "qti.ctrl");
      if (!f.a.run.consLine.isEmpty()) passThrough(out, f.a.run.consLine, "qti.cons");
      PassEval ea = evalPass(f.a, metaA, prod.get("qti.prod"));
      passLines(out, "qti.", f.a, ea, metaA, false, null);
      if (!f.a.run.post.isEmpty()) out.add((f.a.run.post.equals("ok") ? "G0 PASS" : "G0 FAIL") + " qti.post alloc=" + f.a.run.post + " ms=" + f.a.run.postMs);
      out.add(verdictLine("qti.a.verdict", ea.v, ea, "a"));
      // ---- Q 遍 ----
      PassEval eq = null;
      if (f.q != null) {
        // Q 的 qti.ctrl 改名成 qti.q.ctrl（A 的 qti.ctrl 已经转发过，同名会被合并）
        if (f.q.meta != null) {
          int n = 0;
          for (String l : f.q.meta.split("\n", -1)) {
            if (n >= 2 || !l.startsWith("G0 ")) continue;
            String z = sanitize(l);
            String[] tk = z.split(" ", 4);
            if (tk.length >= 3 && tk[2].equals("qti.ctrl")) {
              out.add(tk[0] + " " + tk[1] + " qti.q.ctrl" + (tk.length > 3 ? " " + tk[3] : ""));
              n++;
            }
          }
        }
        if (!f.q.run.consLine.isEmpty()) passThrough(out, f.q.run.consLine, "qti.cons");
        f.q.run.post = f.a.run.post;
        f.q.run.postMs = f.a.run.postMs;
        eq = evalPass(f.q, metaQ, prQ);
        passLines(out, "qti.q.", f.q, eq, metaQ, true, null);
        out.add(verdictLine("qti.q.verdict", eq.v, eq, "q"));
      }
      // ---- 合并 ----
      QtiComb c = qtiCombine(ea.v, eq == null ? null : eq.v);
      PassEval base = ea;
      out.add("G0 INFO qti.verdict verdict=" + c.verdict + " strong=" + (c.strong ? 1 : 0) + " level=" + LV[c.level & 3] + " strength=" + c.strength + " pass=" + c.pass + " rejects=" + c.rejects
          + " reason=" + reasonWord(c.reason) + " n_pid=" + base.nPid + " n_id=" + base.nId + " basis=" + (base.heuristic ? "heuristic" : "use") + " rej_so=" + base.s.in.rejSo + " mag=" + base.s.in.magOk
          + "/" + base.s.in.magDone);
      out.add("G0 INFO qti.evid use_a=" + modeName(f.a.mode) + (f.a.variant > 0 ? "v" + f.a.variant : "") + " use_q=" + (f.q == null ? "na" : modeName(f.q.mode)) + " lvl_a=" + LV[c.lvlA & 3] + " lvl_q=" + LV[c.lvlQ & 3]
          + " a_fb=" + (f.a.fellBack ? 1 : 0) + " q_fb=" + (f.q != null && f.q.fellBack ? 1 : 0) + " a_first=" + (f.a.fellBack ? RN[Math.max(0, Math.min(RN.length - 1, f.a.firstCtrl))] : "-") + " a_err="
          + clsNote(f.a.firstErr) + " q_first=" + (f.q != null && f.q.fellBack ? RN[Math.max(0, Math.min(RN.length - 1, f.q.firstCtrl))] : "-") + " q_err=" + (f.q == null ? "-" : clsNote(f.q.firstErr)));
    }

    // ------------------------------------------------------------ 中文：弹窗总结与摘要块

    static String gateZh(Result r) {
      return r.gate.equals("G0C_COMPLETE") ? (r.complete ? "完整" : "不完整") : r.gate.equals("G0C_FAILED") ? "失败" : "不完整";
    }

    private static String mark(String st) {
      return st.equals("OK") ? "✓ " : st.equals("FAIL") ? "✗ " : "？ ";
    }

    private static final String[][] CLS_ZH = {
      {"ctrl", "对照"}, {"magic", "魔数"}, {"pid", "pid"}, {"id", "id"}, {"hid", "头id"}, {"geom", "几何"}, {"size", "大小"}, {"small", "小值"}, {"other", "其它"}, {"hdr", "头字段"},
      {"gpid", "组pid"}, {"gid", "组id"}, {"gpi", "组pid+id"}, {"gmin", "最小重建"},
    };

    static String clsZh(String c) {
      for (String[] z : CLS_ZH) if (z[0].equals(c)) return z[1];
      return c;
    }

    /** 类 × 结果矩阵一行：{@code pid:5/5 id:8/8 魔数:0/3(拒3)}（做了几个里 OK 几个，括号里是各种坏结果） */
    static String qtiMatrix(Map<String, Rec> m) {
      StringBuilder b = new StringBuilder();
      for (String[] z : CLS_ZH) {
        Rec c = m.get("qti.cls." + z[0]);
        if (c == null || iv(c, "trials") <= 0) continue;
        if (z[0].equals("ctrl")) continue;
        int tr = iv(c, "trials"), ok = Math.max(0, iv(c, "ok"));
        b.append(b.length() > 0 ? " " : "").append(z[1]).append(':').append(ok).append('/').append(tr);
        StringBuilder bad = new StringBuilder();
        String[][] kk = {{"rej", "拒"}, {"desc", "描述不符"}, {"nouse", "不能用"}, {"badc", "读回色错"}, {"crash", "崩溃"}, {"tmo", "超时"}};
        for (String[] k : kk) {
          int v = iv(c, k[0]);
          if (v > 0) bad.append(bad.length() > 0 ? "," : "").append(k[1]).append(v);
        }
        if (bad.length() > 0) b.append('(').append(bad).append(')');
      }
      return b.toString();
    }

    static String strengthZh(String st) {
      switch (st == null ? "" : st) {
        case "weak":
          return "弱";
        case "medium":
          return "中";
        case "strong":
          return "强";
        case "conclusive":
          return "确凿";
        default:
          return "无";
      }
    }

    static int lvRank(String lv) {
      for (int i = 0; i < LV.length; i++) if (LV[i].equals(lv)) return i;
      return 0;
    }

    static String levelZh(String lv) {
      switch (lv == null ? "" : lv) {
        case "import":
          return "只到导入（recv + 描述 + id）";
        case "lock":
          return "导入 + CPU 读固定像素";
        case "gl":
          return "导入 + GPU（EGLImage）读回";
        default:
          return "无";
      }
    }

    /** QTI 结论的中文一句话（不写比证据更强的话：import 级的接受只是必要条件） */
    static String qtiZh(Result r) {
      switch (r.qti) {
        case "ACCEPTS_REWRITE": {
          boolean qAlso = r.qtiPass.contains("q");
          String qs = qAlso ? "；可锁缓冲上 CPU 读固定像素也通过" : "";
          if (r.qtiLevel.equals("import"))
            return "改写句柄里像 pid / id 的整数后，另一个进程照样能导入（证据只到「导入」这一级，强度：弱）。这只说明图形缓冲管理器导入时不校验这些整数，不说明导入后 GPU 真能用"
                + (r.qtiUseA.equals("imp") && !r.qtiCause.isEmpty() && !r.qtiCause.equals("gl_use_ok") ? "（这台手机上导入的句柄 GPU 读写没通，见下面的梯子诊断）" : "") + qs + "：B-1 现在不能下结论，要 E1 才行";
          if (r.qtiLevel.equals("lock"))
            return "改写句柄里像 pid / id 的整数后，另一个进程照样能导入并用 CPU 读出生产者写的固定像素（证据强度：" + strengthZh(r.qtiStrength) + "，只到 lock 级，没有验证 GPU）：B-1 现在不能下结论，要 E1 才行";
          return "改写句柄里像 pid / id 的整数后，另一个进程照样能导入并用 GPU 读写" + (r.qtiStrong ? "（魔数改写被拒、整组改写也通过，对照有效）" : r.qtiReason.equals("no_pos_control") ? "（但魔数改写也都被接受：改写可能没碰到 mapper 解析的字节，对照无效，只能当很弱的参考）" : "（整组改写没测全，弱结论）") + qs
              + (r.qtiStrong ? "：这台手机的图形缓冲管理器看来不校验这些身份整数，D1 的最大未知（B-1）可能降为 E1 的动态加载；仍要 E1 才能下结论" : "：现在不能据此判断 B-1");
        }
        case "REJECTS_REWRITE":
          return "改写后被拒 / 崩溃的类：" + r.qtiRejects + (r.qtiCrash ? "（有崩溃，那个独立进程已自动重启）" : "")
              + "：手机的图形缓冲管理器对这些改写有反应（证据确凿" + (r.qtiLevel.equals("import") ? "；在「导入」这一级就被拒，与 GPU 能不能用无关" : "") + "）。待复核（同样的类再测一遍、对照真实 pid / id 字段）；若确认是 pid / id 被校验，D1 倾向要自带 mapper 或补丁，A10–A16 倾向走 D2，但这一次的结果不单独决定";
        case "NO_ID_INTS": {
          String qs = r.qtiPass.contains("q") ? "；可锁缓冲上也一样" : "";
          String did;  // 按级别分别写：import 级没有读写，lock 级是 CPU 读固定像素，不是 GPU 读写
          if (r.qtiLevel.equals("import")) did = "另一个进程原样导入句柄通过（证据只到「导入」这一级，导入后 GPU 能不能用没验证）";
          else if (r.qtiLevel.equals("lock")) did = "另一个进程原样导入句柄并用 CPU 读出固定像素通过（只到 lock 级，没有验证 GPU）";
          else if (r.qtiLevel.equals("gl")) did = "另一个进程原样导入句柄并用 GPU 读写通过";
          else return "这次没有可靠结论（缺少证据级别，可能是旧日志）";
          return "这台手机上，" + did + qs + "（强度：" + strengthZh(r.qtiStrength) + "），而且本探针没认出句柄里 pid / id 样的整数"
              + "（只认等于本进程 pid / 头里 id 的值，认不出就是 0）：可能不需要改写整数、D1 可能只剩 fd 的翻译，但这是启发式的弱利好，不是对 D1 的证明："
              + "c.vk、客户机里的 mapper、A14 客户机上的 gralloc 协议、同址下的 fd 表都没测，仍要 E1 验证";
        }
        case "INCONCLUSIVE":
          return "这次没有结论（" + qtiReasonZh(r.qtiReason) + "）";
        default:
          return "没跑（" + qtiReasonZh(r.qtiReason) + "）";
      }
    }

    /** 梯子诊断的中文（推断，不是证明） */
    static String diagZh(Result r) {
      String c = r.qtiCause == null ? "" : r.qtiCause;
      String h = r.qtiHint == null || r.qtiHint.equals("-") ? "" : "（假设 " + r.qtiHint + "）";
      switch (c) {
        case "gl_use_ok":
          return "导入后的缓冲能被 GPU 读写";
        case "gl_variant_needed":
          return "导入的缓冲要换一种 GL 用法（过滤 / renderbuffer）才读得通，默认写法不行" + h + "：读回方法的问题，不是句柄的问题";
        case "gl_open_failed":
          return "EGL 环境没起来" + h + "：这是进程环境问题，不能据此说句柄不能用";
        case "imported_handle_gpu_use":
          return "自己分配的缓冲 GPU 读写正常，但经句柄导入的缓冲不行" + h + "：导入的句柄在这台手机上 GPU 用不了（跨进程 GPU 使用是 D1 的关键，要单独查）";
        case "consumer_env":
          return "生产者进程里 GPU 读写正常，消费者进程里不行" + h + "：消费者进程的环境问题";
        case "recipe_or_platform":
          return "两个进程里对自己分配的缓冲 GPU 读回都失败" + h + "：读回配方或平台问题，和句柄无关";
        case "import_gl_not_run":
          return "消费者自己分配的缓冲能读写，导入的那一级没跑出结果";
        case "no_gl_rungs":
          return "GL 梯子没有数据";
        case "unknown":
          return "梯子结果对不上已知类型";
        default:
          return "";
      }
    }

    /** 对照试验（qti.ctrl）的一句话：哪一步失败（阶段 / egl / gl）；ctrl 行可空 */
    static String ctrlZh(Rec ctrl) {
      if (ctrl == null) return "";
      StringBuilder b = new StringBuilder("对照：").append(ctrl.get("r1").isEmpty() ? "?" : ctrl.get("r1"));
      b.append("，跨进程=").append(ctrl.get("xproc"));
      String sst = ctrl.get("st");
      if (!sst.isEmpty() && !sst.equals("-")) b.append("，失败阶段 ").append(sst).append(" egl=").append(ctrl.get("eglE")).append(" gl=").append(ctrl.get("glE"));
      String mode = ctrl.get("mode");
      if (!mode.isEmpty()) b.append("，级别 ").append(mode);
      return b.toString();
    }

    static String qtiReasonZh(String reason) {
      if (reason == null) return "";
      if (reason.startsWith("ctrl_fail:")) return "对照试验（原样导入）就失败了：" + reason.substring("ctrl_fail:".length());
      switch (reason) {
        case "none":
          return "无";
        case "produce_failed":
          return "分配 / 序列化图形缓冲失败";
        case "ctrl_missing":
          return "对照试验没有结果";
        case "ctrl_rejected_xproc":
          return "同一份没改动的句柄在另一个进程里就被拒了——手机的 mapper 拒绝非分配者进程，D1 几乎必须自带 mapper（重要结果）";
        case "ctrl_no_gpu_use":
          return "原样导入后 EGL 读写不通，别的结果都不可信（v117 的旧日志；v118 起这种情况自动降到 import 级继续判）";
        case "ctrl_drift":
          return "前后两次对照结果不一致";
        case "flaky":
          return "有试验时好时坏";
        case "budget":
          return "时间 / 重启次数用完，试验没做完";
        case "respawn_cap":
          return "消费者进程重启次数用完";
        case "no_id_ints":
          return "本探针没认出句柄里 pid / id 样的整数（启发式：只认等于本进程 pid / 头里 id 的值；跨进程原样导入是通的）";
        case "too_few":
          return "相关试验太少（<6）";
        case "layout":
          return "序列化布局和假设的 GB01 对不上";
        case "group_untested":
          return "整组改写没测全";
        case "unsafe":
          return "有崩溃";
        case "prior_hang":
          return "前面的 GPU 步骤卡住了，没敢继续";
        case "accepted_unusable":
          return "有改写被接受了，但导入后描述不符 / 不能读写（既不是干净的拒绝也不是干净的接受）";
        case "no_pos_control":
          return "魔数改写没有一个被拒（或没有魔数整数）：对照无效，改写可能没碰到 mapper 解析的字节";
        case "prime_fail":
          return "重启后的新进程里原样句柄都导不进去，没敢继续";
        case "post_alloc_failed":
          return "试验后新分配一块图形缓冲失败：系统分配器可能被弄坏了，先别用这台手机的图形功能，重启一下手机";
        case "unkillable":
          return "有试验进程杀不掉，没敢再起新的";
        case "backgrounded":
          return "App 被切到后台，中止了";
        case "thermal":
          return "手机太烫，没敢继续";
        case "no_lib":
          return "这个 App 版本里没有 libgpuqti.so";
        case "no_data":
          return "没有数据";
        default:
          return reason;
      }
    }

    /** 中文的 API 名 */
    private static String apiZh(Api a) {
      return a.name.equals("gl") ? "GL" : "Vulkan";
    }

    private static String apiLine(Api a) {
      StringBuilder b = new StringBuilder();
      if (!a.seen && !a.hasN()) return "？ " + apiZh(a) + " 每帧调用 N：没数据";
      boolean ok = a.status.equals("PASS");
      b.append(ok ? "✓ " : "✗ ").append(apiZh(a)).append(" 每帧调用 N");
      if (!ok) b.append("（").append(a.status.equals("FAIL") ? "失败：" : "没跑：").append(a.reason.isEmpty() ? "?" : a.reason).append("）");
      if (a.hasN()) {
        b.append("：稳态（同步，").append(q(a.steadyN)).append(" 帧）kgsl 调用 p50=").append(q(a.nkP50)).append(" p95=").append(q(a.nkP95)).append(" max=").append(q(a.nkMax));
        b.append("；含 mmap / dma-buf / fence 的转发总数 p50=").append(q(a.nfP50)).append(" p95=").append(q(a.nfP95)).append(" max=").append(q(a.nfMax));
        if (a.pNfP50 >= 0) b.append("；流水线 kgsl p50=").append(q(a.pNkP50)).append(" p95=").append(q(a.pNkP95)).append(" 转发 p50=").append(q(a.pNfP50));
        if (a.firstNk >= 0) b.append("；首帧 ").append(a.firstNk).append(" 次，setup 阶段 ").append(q(a.setupNk)).append(" 次（不进帧预算，进启动期配额）");
        if (!a.topCmds.isEmpty()) b.append("；主要：").append(String.join("、", a.topCmds));
      }
      return b.toString();
    }

    /** 弹窗中文总结（计划 §9.4）；deviceLine 可空 */
    static String summary(Map<String, Rec> m, Result r, String deviceLine) {
      if (m == null) m = new LinkedHashMap<>();
      StringBuilder b = new StringBuilder();
      b.append("GPU 直通 G0C：").append(gateZh(r)).append("（QTI 句柄：").append(r.qti).append("）\n");
      if (r.reason.equals("no_g0c")) {
        b.append("没有 G0C 的数据。\n");
        return b.toString();
      }
      // ABI
      b.append(mark(r.abi)).append("库 ABI");
      if (r.abi.equals("OK") || r.abi.equals("PARTIAL")) {
        b.append("：闭包 ").append(q(r.abiTotal)).append(" 个库，读懂 ").append(q(r.abiParsed)).append(" 个");
        if (r.llMax >= 0) b.append("；要求的最高系统接口 API ≥").append(r.llMax).append(r.llBy.isEmpty() || r.llBy.equals("-") ? "" : "（" + r.llBy + "）");
        if (r.relrStd >= 0) b.append("；标准 RELR ").append(r.relrStd).append(" 个、Android RELR ").append(q(r.relrAndroid)).append(" 个");
        if (r.tls >= 0) b.append("；PT_TLS ").append(r.tls).append(" 个");
        if (r.unresPhone >= 0) b.append("；手机自己系统库里解不出的符号 ").append(r.unresPhone).append(" 个");
        if (r.sysUndUnique >= 0) b.append("；系统导入（去重）").append(r.sysUndUnique).append(" 个");
        if (!r.abiWhy.isEmpty()) b.append("（").append(r.abiWhy).append("）");
        b.append("。可比较摘录（哈希）在日志文件里，云端拿它和 A14 的 libc / libc++ / libm 导出表求差集");
      } else {
        b.append("：").append(r.abi.equals("FAIL") ? "失败" : "没跑").append("（").append(r.abiWhy.isEmpty() ? "?" : r.abiWhy).append("）");
      }
      b.append('\n');
      // Vulkan
      Rec dev = m.get("vk.dev");
      b.append(mark(r.vk)).append("Vulkan 扩展");
      if (dev != null && !dev.fail()) {
        b.append("：实例 ").append(orQ(dev.get("inst"))).append("，设备 ").append(orQ(dev.get("dev"))).append(" API ").append(orQ(dev.get("api"))).append("，设备扩展 ").append(q(r.devExtN)).append(" 个");
        b.append("；E0 清单 ").append(r.e0Present >= 0 ? r.e0Present + "/8" : "?").append(r.e0Missing.isEmpty() ? " 齐全" : " 缺 " + String.join("、", r.e0Missing));
        Rec core = m.get("vk.feat.core");
        if (core != null) b.append("；timeline 信号量=").append(core.get("timeline_sem")).append(" sync2=").append(core.get("sync2")).append(" dynamic_rendering=").append(core.get("dyn_render"));
        Rec em = m.get("vk.feat.extmem.img");
        if (em != null) b.append("；图像外部内存 dma_buf=").append(em.get("dma_buf")).append(" ahb=").append(em.get("ahb")).append(" host_ptr=").append(em.get("host_ptr")).append("（E=可导出 I=可导入 d=仅专用分配）");
        Rec drm = m.get("vk.feat.drm");
        if (drm != null) b.append("；DRM modifier ").append(drm.get("n")).append(" 个");
        if (!r.xMissing.isEmpty()) b.append("；额外清单缺 ").append(String.join("、", r.xMissing.subList(0, Math.min(6, r.xMissing.size()))));
      } else {
        b.append("：").append(dev != null ? "失败（" + r.vkWhy + "）" : "没数据");
      }
      b.append('\n');
      // 帧
      b.append(apiLine(r.gl)).append('\n').append(apiLine(r.vkn)).append('\n');
      int nf = Math.max(r.gl.nfP95, r.vkn.nfP95);
      if (nf >= 0) {
        String who = r.gl.nfP95 >= r.vkn.nfP95 ? "GL" : "Vulkan";
        b.append("  ").append(costLine(who, nf)).append('\n');
        b.append("  ").append(nfReading(nf)).append('\n');
      }
      // BO
      boolean anyBo = r.gl.liveMaxN >= 0 || r.vkn.liveMaxN >= 0;
      b.append(anyBo ? "✓ " : "？ ").append("显存对象（BO）");
      if (anyBo) {
        for (Api a : new Api[] {r.gl, r.vkn}) {
          if (a.liveMaxN < 0) continue;
          b.append("；").append(apiZh(a)).append(" 新分配 ").append(q(a.boAlloc)).append("、导入 ").append(q(a.boImport)).append("、释放 ").append(q(a.boFree)).append("，同时存活最多 ").append(a.liveMaxN).append(" 个 / ")
              .append(f1(a.liveMaxMb)).append(" MB，稳态每帧新分配 p95=").append(q(a.steadyAllocP95));
        }
        if (r.quotaObj > 0) b.append("；").append(quotaText(r));
      } else {
        b.append("：没数据");
      }
      b.append('\n');
      // QTI
      b.append(qtiParagraphZh(m, r));
      b.append("没测：真实窗口 Surface 的 dequeue / queue、HWUI 真实帧、SurfaceFlinger / HWC、多进程并发、功耗 / 降频；N 是「界面样子」的代理数字，只定数量级。\n");
      if (!r.notes.isEmpty()) {
        b.append("\n记录：\n");
        for (String w : r.notes) b.append("  · ").append(w).append('\n');
      }
      if (!r.warnings.isEmpty()) {
        b.append("\n注意：\n");
        int n = 0;
        for (String w : r.warnings) {
          if (n++ >= 12) {
            b.append("  …还有 ").append(r.warnings.size() - 12).append(" 条\n");
            break;
          }
          b.append("  - ").append(w).append('\n');
        }
      }
      if (deviceLine != null && !deviceLine.isEmpty()) b.append(deviceLine).append('\n');
      String s = b.toString();
      return s.length() > 6000 ? s.substring(0, 5990) + "\n…（略）\n" : s;
    }

    /** QTI 一段（弹窗和 QTI 单项测试共用）：结论、各类矩阵、对照、消费者进程、梯子 + 诊断、两遍的级别；末尾带换行 */
    static String qtiParagraphZh(Map<String, Rec> m, Result r) {
      StringBuilder b = new StringBuilder();
      String mk = r.qti.equals("ACCEPTS_REWRITE") ? (r.qtiStrength.equals("strong") ? "✓ " : "△ ") : r.qti.equals("REJECTS_REWRITE") ? "✗ " : r.qti.equals("NO_ID_INTS") ? "△ " : "？ ";
      b.append(mk).append("QTI 句柄：").append(qtiZh(r));
      if (!r.qti.equals("NA")) b.append("；证据强度：").append(strengthZh(r.qtiStrength)).append("，级别：").append(levelZh(r.qtiLevel)).append(r.qtiPass.equals("-") ? "" : "，来自 " + passZh(r.qtiPass));
      // 合并结果来自 Q 遍（可锁缓冲）而 A 遍（GPU 缓冲）的级别更高：A 的信息只在 qti.evid 里，别让人以为 A 只到 Q 的级别
      if (r.qtiPass.equals("q") && lvRank(r.qtiLvlA) > lvRank(r.qtiLevel)) b.append("（GPU 缓冲那一遍的级别是 ").append(r.qtiLvlA).append("，但没拿到这个结论，见 qti.evid）");
      String mx = qtiMatrix(m);
      if (!mx.isEmpty()) b.append("；各类（OK 数/试验数）").append(mx);
      b.append('；').append(ctrlZh(m.get("qti.ctrl")));
      Rec cons = m.get("qti.cons");
      if (cons != null && (iv(cons, "crashes") > 0 || iv(cons, "timeouts") > 0)) b.append("；消费者进程崩溃 ").append(q(iv(cons, "crashes"))).append(" 次、超时 ").append(q(iv(cons, "timeouts"))).append(" 次，已自动重启续跑");
      b.append('\n');
      if (r.qtiAFb) b.append("  · A 遍（GPU 缓冲）：对照在 GPU 读回那一级失败（").append(r.qtiAFirst).append("，").append(r.qtiAErr).append("），自动降到「导入」级重跑，所以上面的结论只到导入级\n");
      if (r.qtiQFb) b.append("  · Q 遍（可锁缓冲）：对照在 CPU 读那一级失败（").append(r.qtiQFirst).append("，").append(r.qtiQErr).append("），自动降到「导入」级重跑\n");
      if (r.qtiLadder) {
        StringBuilder lb = new StringBuilder();
        for (int i = 0; i < NRG; i++) lb.append(i > 0 ? " " : "").append(RG[i]).append('=').append(r.qtiLad[i].isEmpty() ? (i == RG_CVK ? "na" : "-") : r.qtiLad[i]);
        b.append("  · 梯子（各级独立观测）：").append(lb).append('\n');
        String dz = diagZh(r);
        if (!dz.isEmpty()) b.append("  · 诊断（推断，不是证明）：").append(dz).append('\n');
      }
      Rec qa = m.get("qti.a.verdict"), qq = m.get("qti.q.verdict");
      if (qa != null && qq != null) b.append("  · 两遍：A（GPU 缓冲）").append(qa.get("verdict")).append("/").append(qa.get("level")).append("/").append(qa.get("strength")).append("；Q（可锁缓冲）").append(qq.get("verdict")).append("/").append(qq.get("level")).append("/").append(qq.get("strength")).append('\n');
      return b.toString();
    }

    private static String idOfLine(String l) {
      if (l == null || !l.startsWith("G0 ")) return "";
      String[] tk = l.split(" ", 4);
      return tk.length >= 3 ? tk[2] : "";
    }

    /** 这份输出里 QTI 阶段真的产出了数据（有 qti.prod / qti.a.verdict 行） */
    static boolean qtiStageRan(String raw) {
      if (raw == null) return false;
      for (String l : raw.split("\n", -1)) {
        String id = idOfLine(l);
        if (id.equals("qti.prod") || id.equals("qti.a.verdict")) return true;
      }
      return false;
    }

    private static boolean isQtiId(String id) {
      return id.startsWith("qti.") || id.equals("g0c.stage.qti") || id.startsWith("g0cq.");
    }

    /**
     * 把「QTI 单项测试」的输出并进一份 G0C 全量输出：全量里的 qti.* / g0c.stage.qti 行换成单项的（单项更新、同一套代码跑出来的），其余（trace / abi / vk / bo）原样保留；
     * 全量为空就只有单项的行。去掉旧的 g0c.verdict / G0 done（判决由 decide 现算）。永不抛异常，输入为空返回另一个。
     */
    static String mergeQtiOnly(String full, String qonly) {
      if (qonly == null || qonly.isEmpty()) return full == null ? "" : full;
      // QTI 阶段没真正跑（只有 SKIP / FAIL 的阶段行：切后台、过热、没有库……）：不拿它覆盖已有的好结果
      if (full != null && !full.isEmpty() && !qtiStageRan(qonly)) return full;
      try {
        StringBuilder b = new StringBuilder();
        if (full != null) {
          for (String l : full.split("\n", -1)) {
            String id = idOfLine(l);
            if (id.isEmpty() || isQtiId(id) || id.equals("g0c.verdict")) continue;
            b.append(l).append('\n');
          }
        }
        for (String l : qonly.split("\n", -1)) {
          String id = idOfLine(l);
          if (id.isEmpty() || !isQtiId(id)) continue;
          b.append(l).append('\n');
        }
        return b.toString();
      } catch (RuntimeException e) {
        return full == null ? "" : full;
      }
    }

    /** 「QTI 单项测试」弹窗的结果文字（只含 QTI 一段 + 怎么读；G0C 其余几项这次没测） */
    static String qtiOnlySummary(Map<String, Rec> m, Result r, String deviceLine) {
      if (m == null) m = new LinkedHashMap<>();
      StringBuilder b = new StringBuilder("GPU 直通 QTI 句柄单项测试（只测句柄这一项，G0C 的 Vulkan / 帧调用 / 库 ABI 这次没测）\n");
      Rec st = m.get("g0c.stage.qti");
      if (st != null && st.fail()) b.append("这一项没跑完：").append(orQ(st.get("reason"))).append("。下面是已经拿到的部分。\n");
      if (r.qti.equals("NA") && !r.qtiLadder) {
        b.append("没有拿到 QTI 数据（").append(st == null ? "没有阶段行" : orQ(st.get("reason"))).append("）。\n");
        return b.toString();
      }
      b.append(qtiParagraphZh(m, r));
      b.append("证据强度的意思：强 = 在 GPU 读写那一级有正向对照且被拒；中 = 只到可锁缓冲（CPU 读写）那一级；弱 = 只说明「导入」这一步没拦，不说明 GPU 真能用；结论性 = 在导入这一步就被拒了。\n");
      if (deviceLine != null && !deviceLine.isEmpty()) b.append(deviceLine.replace('\n', ' ')).append('\n');
      return b.toString();
    }

    static String passZh(String p) {
      return p.equals("aq") ? "GPU 缓冲和可锁缓冲两遍" : p.equals("q") ? "可锁缓冲这一遍" : "GPU 缓冲这一遍";
    }

    static String quotaText(Result r) {
      if (r.quotaObj <= 0) return "";
      return "配额建议: 每 open ≤" + r.quotaObj + " 个 / ≤" + r.quotaBytesMb + " MB，全局 ≤" + r.globalMb + " MB（现 256 个 / 256 MB / 1 GiB；S1 先放 4096 / 1 GiB / 4 GiB 再收紧；只是建议）";
    }

    // ------------------------------------------------------------ 摘要里的块（LogDigest.GpuC 只排版）

    /** 摘要总览的后半句（时间和「旧版本」由调用方加在前面）：QTI / N / E0 / 闭包 / LL-NDK */
    static String overview(Result r) {
      StringBuilder b = new StringBuilder();
      b.append("QTI=").append(r.qti);
      if (r.qti.equals("ACCEPTS_REWRITE") || r.qti.equals("REJECTS_REWRITE") || r.qti.equals("NO_ID_INTS")) b.append('(').append(r.qtiLevel).append('/').append(r.qtiStrength).append(')');
      if (r.qti.equals("INCONCLUSIVE") && !r.qtiReason.equals("none")) b.append('(').append(r.qtiReason).append(')');
      b.append(" N(GL)=").append(r.gl.nkP50 >= 0 ? r.gl.nkP50 + "/" + q(r.gl.nkP95) : "无").append(" N(VK)=").append(r.vkn.nkP50 >= 0 ? r.vkn.nkP50 + "/" + q(r.vkn.nkP95) : "无");
      b.append(" E0=").append(r.e0Present >= 0 ? r.e0Present + "/8" : "无");
      if (r.abiTotal >= 0) b.append(" 闭包=").append(r.abiTotal).append("库");
      if (r.llMax >= 0) b.append(" LL-NDK最大API(下界)=").append(r.llMax);
      b.append(" abi=").append(r.abi).append(" vk=").append(r.vk).append(" frames=").append(r.frames);
      if (!r.reason.equals("none")) b.append(" 原因=").append(r.reason);
      return b.toString();
    }

    static final String LEGEND =
        "读法：N=每帧要转发给 GPU 驱动的调用数（kgsl ioctl；转发总数另含 mmap / dma-buf / fence）；负载是「界面样子」的代理（22 次 draw、每帧上传字形），不是真实 App 的一帧；QTI=改写句柄里的 pid / id 后另一个进程还能不能用。";

    /** FAIL / SKIP 的记录压成一行一条：id + 理由（给每块最前面用） */
    private static void badLines(StringBuilder b, Map<String, Rec> m, String... prefixes) {
      int n = 0;
      for (Map.Entry<String, Rec> e : m.entrySet()) {
        Rec r = e.getValue();
        if (!(r.status.equals("FAIL") || r.status.equals("SKIP"))) continue;
        boolean hit = false;
        for (String p : prefixes) if (e.getKey().startsWith(p)) hit = true;
        if (!hit || n >= 6) continue;
        n++;
        StringBuilder kv = new StringBuilder();
        for (String k : new String[] {"reason", "stage", "signal", "vkresult", "result"}) {
          String v = r.get(k);
          if (!v.isEmpty()) kv.append(' ').append(k).append('=').append(cut(v, 40));
        }
        b.append(r.status).append(' ').append(e.getKey()).append(kv).append('\n');
      }
    }

    /**
     * 摘要的块文字：{0 N、1 BO、2 Vulkan、3 库 ABI、4 QTI}；每块先放 FAIL / SKIP，再放要人看的，最后放明细（字数不够时 {@link LogDigest.Scene#fitLines} 丢后面的）。
     * 总览行 / 读法由调用方用 {@link #overview} / {@link #LEGEND} 放在最前面。
     */
    static String[] digestBlocks(Map<String, Rec> m, Result r) {
      String[] o = new String[5];
      for (int i = 0; i < o.length; i++) o[i] = "";
      try {
        o[0] = blockN(m, r);
        o[1] = blockBo(m, r);
        o[2] = blockVk(m, r);
        o[3] = blockAbi(m, r);
        o[4] = blockQti(m, r);
      } catch (RuntimeException e) {
        o[0] = "（摘要出错：" + e.getClass().getSimpleName() + "）";
      }
      return o;
    }

    private static String blockN(Map<String, Rec> m, Result r) {
      StringBuilder b = new StringBuilder();
      badLines(b, m, "trace.g0c.", "g0c.stage.trace");
      for (Api a : new Api[] {r.gl, r.vkn}) {
        String nm = apiZh(a);
        if (!a.hasN()) {
          if (a.seen && !a.status.equals("PASS")) b.append(nm).append(" 没出数: ").append(a.reason.isEmpty() ? a.status : a.reason).append('\n');
          continue;
        }
        b.append(nm).append(" 稳态(同步,").append(q(a.steadyN)).append("帧): kgsl p50=").append(q(a.nkP50)).append(" p95=").append(q(a.nkP95)).append(" max=").append(q(a.nkMax)).append(" | 含mmap/fence转发 p50=")
            .append(q(a.nfP50)).append(" p95=").append(q(a.nfP95)).append(" | 首帧 ").append(q(a.firstNk)).append(" setup ").append(q(a.setupNk)).append('\n');
        if (!a.topCmds.isEmpty()) b.append("  主要: ").append(String.join(" ", a.topCmds)).append('\n');
        if (a.pNfP50 >= 0) b.append(nm).append(" 流水线(55帧): kgsl p50=").append(q(a.pNkP50)).append(" p95=").append(q(a.pNkP95)).append(" 转发p50=").append(q(a.pNfP50)).append('\n');
      }
      int nf = Math.max(r.gl.nfP95, r.vkn.nfP95);
      if (nf >= 0) {
        b.append(costLine(r.gl.nfP95 >= r.vkn.nfP95 ? "GL" : "VK", nf)).append('\n');
        b.append(nfReading(nf)).append('\n');
      }
      for (Api a : new Api[] {r.gl, r.vkn}) {
        Rec pf = m.get("trace.frame." + a.name + ".perf");
        if (pf != null && a.perfInSteady >= 0) b.append(apiZh(a)).append(" PERFCOUNTER: 全程 get=").append(pf.get("get")).append(" put=").append(pf.get("put")).append(" 稳态里=").append(a.perfInSteady).append('\n');
      }
      for (String w : r.warnings) if (w.contains("尖峰") || w.contains("追踪不完整") || w.contains("窗口外")) b.append("⚠ ").append(w).append('\n');
      Rec cost = m.get("trace.g0c.cost");
      if (cost != null) b.append("陷入代价参照: trap_p50=").append(cost.get("trap_p50_ns")).append("ns p99=").append(cost.get("trap_p99_ns")).append("ns\n");
      return b.toString().trim();
    }

    private static String blockBo(Map<String, Rec> m, Result r) {
      StringBuilder b = new StringBuilder();
      for (Api a : new Api[] {r.gl, r.vkn}) {
        if (a.liveMaxN < 0 && a.boAlloc < 0) continue;
        b.append(apiZh(a)).append(": alloc=").append(q(a.boAlloc)).append(" import=").append(q(a.boImport)).append(" free=").append(q(a.boFree)).append(" | 活跃峰值 ").append(q(a.liveMaxN)).append("个/")
            .append(f1(a.liveMaxMb)).append("MB 导入峰值").append(q(a.importLiveMax)).append(" | 稳态新分配p95=").append(q(a.steadyAllocP95));
        Rec bs = m.get("bo.size." + a.name);
        if (bs != null) b.append(" | 最大").append(f1(a.maxMb)).append("MB 累计").append(f1(a.totalMb)).append("MB 桶(4K/64K/1M/16M/>)=").append(bs.get("b4k")).append('/').append(bs.get("b64k")).append('/').append(bs.get("b1m")).append('/')
            .append(bs.get("b16m")).append('/').append(bs.get("bmax"));
        b.append('\n');
      }
      for (Api a : new Api[] {r.gl, r.vkn}) {
        Rec c = m.get("ctx.sum." + a.name);
        if (c == null) continue;
        b.append(apiZh(a)).append(" ctx=").append(c.get("ctx_create")).append(" 同步源=").append(c.get("syncsrc_create")).append(" timeline=").append(c.get("timeline_create")).append(" fence_fd=").append(c.get("fence_fd_out"))
            .append(" ts_event=").append(c.get("ts_event")).append(" gpucmd=").append(c.get("gpucmd")).append(" waitts=").append(c.get("waitts")).append('\n');
      }
      String qt = quotaText(r);
      if (!qt.isEmpty()) b.append(qt).append('\n');
      for (String w : r.warnings) if (w.contains("新分配") || w.contains("封顶") || w.contains("PERFCOUNTER")) b.append("⚠ ").append(w).append('\n');
      return b.toString().trim();
    }

    private static String blockVk(Map<String, Rec> m, Result r) {
      StringBuilder b = new StringBuilder();
      badLines(b, m, "vk.");
      Rec dev = m.get("vk.dev");
      if (dev != null && !dev.fail()) {
        b.append("实例 ").append(orQ(dev.get("inst"))).append(" 设备 ").append(orQ(dev.get("dev"))).append(" API ").append(orQ(dev.get("api"))).append(" 驱动 ").append(orQ(dev.get("drv"))).append(" 设备扩展 ").append(q(r.devExtN)).append(" 实例扩展 ")
            .append(q(r.instExtN)).append('\n');
      }
      if (r.e0Present >= 0) {
        b.append("E0 ").append(r.e0Present).append("/8:");
        String[] short8 = {"AHB", "dma_buf", "mem_fd", "foreign", "drm_mod", "mem_host", "timeline", "sem_fd"};
        for (int i = 1; i <= 8; i++) {
          Rec e = m.get(String.format(Locale.ROOT, "vk.chk.e0.%02d", i));
          b.append(' ').append(short8[i - 1]).append(e == null ? "?" : e.get("ok").equals("1") ? "✓" : "缺");
        }
        b.append('\n');
      }
      if (!r.xMissing.isEmpty()) b.append("额外清单缺: ").append(String.join(",", r.xMissing)).append('\n');
      if (!r.iMissing.isEmpty()) b.append("实例扩展缺: ").append(String.join(",", r.iMissing)).append('\n');
      Rec core = m.get("vk.feat.core");
      if (core != null)
        b.append("特性: timeline=").append(core.get("timeline_sem")).append(" sync2=").append(core.get("sync2")).append(" dynrender=").append(core.get("dyn_render")).append(" ycbcr=").append(core.get("sampler_ycbcr"))
            .append(" buffer_addr=").append(core.get("buffer_addr")).append(" maint4=").append(core.get("maint4")).append('\n');
      Rec em = m.get("vk.feat.extmem.img");
      if (em != null)
        b.append("图像外部内存: dma_buf=").append(em.get("dma_buf")).append(" ahb=").append(em.get("ahb")).append(" host_ptr=").append(em.get("host_ptr")).append(" opaque_fd=").append(em.get("opaque_fd")).append('\n');
      Rec eml = m.get("vk.feat.extmem.img.lin"), emd = m.get("vk.feat.extmem.img.drm");
      if (eml != null) b.append("  线性平铺: dma_buf=").append(eml.get("dma_buf")).append(" ahb=").append(eml.get("ahb")).append(emd != null && !emd.get("dma_buf").isEmpty() ? " 带修饰符平铺: dma_buf=" + emd.get("dma_buf") + " ahb=" + emd.get("ahb") : "").append('\n');
      Rec es = m.get("vk.feat.extsem"), ef = m.get("vk.feat.extfence");
      if (es != null) b.append("信号量 sync_fd=").append(es.get("sync_fd")).append(ef != null ? " 栅栏 sync_fd=" + ef.get("sync_fd") : "").append('\n');
      Rec drm = m.get("vk.feat.drm");
      if (drm != null) {
        String mods = drm.get("mods");
        b.append("DRM modifier ").append(drm.get("n")).append(" 个: ").append(cut(mods, 90)).append('\n');
      }
      Rec mem = m.get("vk.feat.mem");
      if (mem != null) b.append("内存 堆").append(mem.get("heaps")).append(" 类型").append(mem.get("types")).append(" h0=").append(mem.get("h0_mb")).append("MB").append('\n');
      Rec lim = m.get("vk.feat.limits");
      if (lim != null) b.append("限制: max_alloc_count=").append(lim.get("max_alloc_count")).append(" min_map_align=").append(lim.get("min_map_align")).append(" ts_valid_bits=").append(lim.get("ts_valid_bits")).append('\n');
      Rec qf = m.get("vk.feat.qf");
      if (qf != null) b.append("队列族 ").append(qf.get("n")).append(" 个 foreign_ext=").append(qf.get("foreign_ext")).append('\n');
      Rec ai = m.get("vk.ahb.import");
      if (ai != null) b.append("AHB 代理: import=").append(ai.get("import")).append(" bind=").append(ai.get("bind")).append(" clear=").append(ai.get("clear")).append('\n');
      return b.toString().trim();
    }

    private static String blockAbi(Map<String, Rec> m, Result r) {
      StringBuilder b = new StringBuilder();
      badLines(b, m, "lib.abi.sum", "g0c.stage.abi");
      if (r.abiTotal >= 0) {
        b.append("闭包 ").append(r.abiTotal).append(" 库 读懂 ").append(q(r.abiParsed)).append(" 坏 ").append(q(r.abiBad));
        if (r.ms >= 0) b.append(" ").append(r.ms).append("ms");
        b.append('\n');
      }
      if (r.llMax >= 0) b.append("LL-NDK 最大 API(下界，仅 NDK 公开符号)=").append(r.llMax).append(r.llBy.isEmpty() || r.llBy.equals("-") ? "" : "（由 " + r.llBy + "）").append('\n');
      if (!r.noteHist.isEmpty()) b.append("api_note 分布: ").append(cut(r.noteHist, 60)).append('\n');
      if (r.relrStd >= 0) b.append("RELR 标准=").append(r.relrStd).append(" android=").append(q(r.relrAndroid)).append(" packed=").append(q(r.apacked)).append(" PT_TLS=").append(q(r.tls)).append('\n');
      if (!r.alHist.isEmpty()) b.append("p_align: ").append(cut(r.alHist, 60)).append('\n');
      if (r.unresPhone >= 0) b.append("手机未解析=").append(r.unresPhone).append('\n');
      if (r.sysUndUnique >= 0) b.append("系统导入去重 ").append(r.sysUndUnique).append(" 个（按提供方 ").append(cut(r.byProv, 50)).append("）\n");
      StringBuilder sh = new StringBuilder();
      for (String p : new String[] {"c", "x", "m", "d"}) {
        Rec s = m.get("lib.abi.shs." + p);
        if (s != null) sh.append(sh.length() > 0 ? " " : "").append(p).append('=').append(s.get("n")).append('(').append(s.get("h")).append(')');
      }
      if (sh.length() > 0) b.append("B层摘录 ").append(sh).append("（集合哈希；明细进文件）\n");
      int n = 0;
      for (Map.Entry<String, Rec> e : m.entrySet()) {
        if (!e.getKey().startsWith("lib.abi.f5.") || n >= 5) continue;
        n++;
        b.append(e.getValue().get("n")).append(" u5=").append(cut(e.getValue().get("u5"), 50)).append(" s5=").append(cut(e.getValue().get("s5"), 60)).append('\n');
      }
      b.append("完整明细在 logs/gpu-g0c-<时间>.txt");
      return b.toString().trim();
    }

    private static String blockQti(Map<String, Rec> m, Result r) {
      StringBuilder b = new StringBuilder();
      badLines(b, m, "qti.prod", "g0c.stage.qti", "qti.cons");
      Rec v = m.get("qti.verdict");
      if (v != null) {
        b.append("判决 ").append(r.qti).append(" level=").append(r.qtiLevel).append(" strength=").append(r.qtiStrength).append(" pass=").append(r.qtiPass).append(" strong=").append(r.qtiStrong ? 1 : 0).append(" rejects=").append(r.qtiRejects).append(" reason=").append(r.qtiReason).append(" basis=").append(v.get("basis")).append(" 魔数被接受=").append(v.get("mag")).append(" 小值/其它被拒=").append(v.get("rej_so")).append('\n');
        b.append(qtiZh(r)).append('\n');
      } else {
        b.append("没有判决：").append(qtiReasonZh(r.qtiReason)).append('\n');
      }
      if (r.qtiLadder) {
        StringBuilder lb = new StringBuilder();
        for (int i = 0; i < NRG; i++) lb.append(i > 0 ? " " : "").append(RG[i]).append('=').append(r.qtiLad[i].isEmpty() ? (i == RG_CVK ? "na" : "-") : r.qtiLad[i]);
        b.append("梯子 ").append(lb).append('\n');
        for (int i = 0; i < NRG; i++) {
          Rec rg = m.get("qti.rung." + RG[i]);
          if (rg == null || rg.get("st").equals("ok")) continue;
          b.append("  ").append(RG[i]).append(" st=").append(rg.get("st")).append(" egl=").append(rg.get("egl")).append(" gl=").append(rg.get("gl")).append(" det=").append(cut(rg.get("det"), 23)).append('\n');
        }
        if (!r.qtiCause.isEmpty()) b.append("诊断(推断) ").append(r.qtiCause).append(" 假设=").append(r.qtiHint).append(" A遍级别=").append(r.qtiUseA).append(" Q遍=").append(r.qtiUseQ).append(" 降级A=").append(r.qtiAFb ? 1 : 0).append(" 降级Q=").append(r.qtiQFb ? 1 : 0).append('\n');
        String dz = diagZh(r);
        if (!dz.isEmpty()) b.append(dz).append('\n');
      }
      if (r.qtiAFb) b.append("A遍降级前对照 ").append(r.qtiAFirst).append(" err=").append(r.qtiAErr).append('\n');
      Rec qa = m.get("qti.a.verdict"), qq = m.get("qti.q.verdict");
      if (qa != null) b.append("A遍 ").append(qa.get("verdict")).append(" level=").append(qa.get("level")).append(" strength=").append(qa.get("strength")).append(" reason=").append(qa.get("reason")).append('\n');
      if (qq != null) b.append("Q遍 ").append(qq.get("verdict")).append(" level=").append(qq.get("level")).append(" strength=").append(qq.get("strength")).append(" reason=").append(qq.get("reason")).append('\n');
      Rec ints = m.get("qti.ints");
      if (ints != null)
        b.append("句柄整数 n=").append(ints.get("n")).append(": 魔数").append(ints.get("magic")).append(" pid").append(ints.get("pid")).append(" id").append(ints.get("id")).append(" 几何").append(ints.get("geom")).append(" 大小")
            .append(ints.get("size")).append(" 小值").append(ints.get("small")).append(" 其它").append(ints.get("other")).append('\n');
      String mx = qtiMatrix(m);
      if (!mx.isEmpty()) b.append("试验(OK/总): ").append(mx).append('\n');
      Rec ctrl = m.get("qti.ctrl");
      if (ctrl != null) b.append("对照 r1=").append(ctrl.get("r1")).append(" r2=").append(ctrl.get("r2")).append(" 跨进程=").append(ctrl.get("xproc")).append(" 描述=").append(ctrl.get("desc")).append(" id=").append(ctrl.get("id"))
          .append(" 读写=").append(ctrl.get("use")).append(" lock无CPU位=").append(ctrl.get("lock_cpu")).append(" 失败阶段=").append(ctrl.get("st")).append(" egl=").append(ctrl.get("eglE")).append(" gl=").append(ctrl.get("glE")).append(" 级别=").append(ctrl.get("mode")).append('\n');
      Rec cons = m.get("qti.cons");
      if (cons != null) b.append("消费者进程: 起了").append(cons.get("spawns")).append("次 崩溃").append(cons.get("crashes")).append(" 超时").append(cons.get("timeouts")).append(" 续跑点").append(cons.get("resumed_at"))
          .append(' ').append(cons.get("ms")).append("ms\n");
      Rec run = m.get("qti.run");
      if (run != null) b.append("计划").append(run.get("planned")).append(" 做完").append(run.get("done")).append(" 相关").append(run.get("relevant_done")).append('/').append(run.get("relevant_planned")).append('\n');
      return b.toString().trim();
    }
  }
}
