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
    StringBuilder out = new StringBuilder();
    int lines = 0;
    if (parts != null) {
      for (String p : parts) {
        if (p == null) continue;
        for (String l : p.split("\n", -1)) {
          boolean junk = l.startsWith("? ");  // 子进程启动失败时的 linker / abort 消息（GpuProbe 最多留 5 行）
          if (!(l.startsWith("G0 ") || junk) || l.startsWith("G0 done") || lines >= MAX_LINES - 4) continue;
          String s = sanitize(l);
          if (s.isEmpty()) continue;
          out.append(s).append('\n');
          lines++;
        }
      }
    }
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
}
