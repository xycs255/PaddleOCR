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
 * <p>范围只到 G0A：结论最多是 PASSTHROUGH_CANDIDATE，不等于过 G0 门槛（门槛还要 G0B 的真实 ioctl 追踪和出图循环）。
 */
final class GpuVerdict {
  private GpuVerdict() {}

  static final String NO_GO = "NO_GO", GFXSTREAM_ONLY = "GFXSTREAM_ONLY", CANDIDATE = "PASSTHROUGH_CANDIDATE", UNKNOWN = "UNKNOWN";
  /** 一份输入最多看这么多行（探针自己的上限：子进程 260 行 + 进程内约 100 行 + Java 几行） */
  static final int MAX_LINES = 600;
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
    final List<String> failed = new ArrayList<>();
    final List<String> warnings = new ArrayList<>();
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
    if (prop == null || !prop.get("devinfo").equals("ok") || !prop.get("signal").isEmpty() || !prop.get("reason").isEmpty()) return "kgsl.prop";
    if (xperm == null || !xperm.status.equals("PASS")) return "kgsl.xperm";
    if (mem == null || !mem.status.equals("PASS")) return "kgsl.mem";
    if (ctx == null || !ctx.status.equals("PASS")) return "kgsl.ctx";
    if (core == null || !core.status.equals("PASS")) return "lib.core";
    return null;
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
    for (String st : new String[] {"jni.stage", "exe.stage"}) {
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
      String sig = r.get("signal");
      String id = e.getKey();
      if (!sig.isEmpty() && !(id.startsWith("kgsl.") && sig.equals("SIGSYS"))) {
        d.warnings.add(id + " 被信号 " + sig + (r.get("nr").isEmpty() ? "" : "（系统调用 " + r.get("nr") + "）") + " 终止");
        if (id.startsWith("egl.") || id.startsWith("vk.") || id.startsWith("ahb.") || id.startsWith("asurf.") || id.startsWith("jni."))
          d.warnings.add("进程内探针出过信号，建议重启 App 再测");
        d.complete = false;
      }
      if (r.get("reason").equals("timeout") && r.fail() && !id.endsWith(".stage")) {
        d.warnings.add(id + " 超时");
        d.complete = false;
      }
      if (r.get("reason").equals("budget") || r.get("reason").equals("guard_tripped") || r.get("reason").equals("guard_tripped_earlier")) {
        d.warnings.add(id + " 没做（" + r.get("reason") + "）");
        d.complete = false;
      }
    }

    Rec page = m.get("env.page"), open = m.get("kgsl.open"), prop = m.get("kgsl.prop"), xperm = m.get("kgsl.xperm");
    Rec ctx = m.get("kgsl.ctx"), mem = m.get("kgsl.mem"), core = m.get("lib.core");

    // ---- NO_GO ----
    if (page != null && page.fail()) {
      String pg = page.get("page");
      if (!pg.isEmpty() && !pg.equals("4096") && page.get("signal").isEmpty() && page.get("reason").isEmpty())
        noGo(d, "env.page_" + pg.replaceAll("[^0-9]", ""), "手机内存页不是 4 KB（page=" + pg + "）");
      else if (pg.isEmpty() && page.get("signal").isEmpty() && page.get("reason").isEmpty()) {
        d.warnings.add("env.page 检查没出结果（" + (page.get("exit").isEmpty() ? "原因不明" : "exit=" + page.get("exit")) + "），页大小未确认");
        d.complete = false;
      }
    }
    if (open != null && open.fail() && (!open.get("err").isEmpty() || open.get("signal").equals("SIGSYS"))) {
      if (open.get("signal").equals("SIGSYS")) noGo(d, "kgsl.open_SIGSYS", "打开 /dev/kgsl-3d0 被系统调用过滤器拦下（SIGSYS）");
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
      d.warnings.add("xperm 只覆盖了销毁 / 查询类 ioctl；提交（GPU_COMMAND）、申请（GPUOBJ_ALLOC）、同步对象创建的放行没测");
    }
    if (ctx != null && ctx.fail() && perm(ctx.get("err"))) noGo(d, "kgsl.ctx_" + ctx.get("err"), "建 GPU 上下文被拒：" + ctx.get("err"));
    if (mem != null && (perm(mem.get("alloc")) || perm(mem.get("map"))))
      noGo(d, "kgsl.mem_" + (perm(mem.get("alloc")) ? "alloc_" + mem.get("alloc") : "map_" + mem.get("map")),
          "申请 / 映射 GPU 内存被拒：" + (perm(mem.get("alloc")) ? mem.get("alloc") : mem.get("map")));
    if (core != null && !core.get("unreadable").isEmpty() && !core.get("unreadable").equals("none"))
      noGo(d, "lib.core_unreadable_" + core.get("unreadable").replace(' ', '_'), "核心 GPU 库读不了：" + core.get("unreadable"));
    for (Map.Entry<String, Rec> e : m.entrySet()) {
      if (e.getKey().startsWith("kgsl.") && e.getValue().fail() && e.getValue().get("signal").equals("SIGSYS"))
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
          && ctx.get("signal").isEmpty() && ctx.get("reason").isEmpty()) {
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
      boolean clean = ki.get("signal").isEmpty() && ki.get("reason").isEmpty() && ki.get("stage").isEmpty();
      if (imp.equals("ok") && ki.get("info").equals("ok") && ki.get("free").equals("ok")) d.routeH = "OK";
      else if (clean && (imp.equals("EACCES") || imp.equals("EPERM") || imp.equals("EINVAL") || imp.equals("ENOTTY") || imp.equals("ENODEV"))) d.routeH = "NO";
      if (imp.equals("ok") && (!ki.get("map").equals("ok") || ki.get("content").equals("0")))
        d.warnings.add("dma-buf 已导入 kgsl，但 CPU 侧映射 / 内容对比没过（map=" + ki.get("map") + " content=" + ki.get("content") + "），路线 H 不受影响，另行记录");
    }
    Rec dm = m.get("ahb.dmabuf");
    if (dm != null && dm.fail() && dm.get("row_match").equals("0") && dm.get("fd0_dmabuf").equals("1"))
      d.warnings.add("图形缓冲导出的 dma-buf 内容对不上（可能是 UBWC / 平铺布局），布局存疑，不据此下结论");
  }

  /** 一行判决（纯 ASCII）：G0 INFO verdict gate=… complete=0|1 scope=G0A routeH=… display=unmeasured reason=… */
  static String verdictLine(Decision d) {
    return "G0 INFO verdict gate=" + d.gate + " complete=" + (d.complete ? 1 : 0) + " scope=G0A routeH=" + d.routeH + " display=unmeasured reason="
        + (d.reason.isEmpty() ? "none" : d.reason);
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
    {"ahb.alloc", "图形缓冲分配", "w,h,stride,pitch_eq,overlay"},
    {"ahb.dmabuf", "图形缓冲导出 dma-buf", "fds,fd0_dmabuf,row_match,sync"},
    {"ahb.roundtrip", "图形缓冲往返", "same_desc,same_id,content"},
    {"ahb.kgsl_import", "dma-buf 导入 kgsl", "import,info,map,content,free"},
  };

  /** 中文总结（弹窗用，≤ 3500 字） */
  static String summary(Map<String, Rec> m, Decision d, String deviceLine) {
    if (m == null) m = new LinkedHashMap<>();
    StringBuilder b = new StringBuilder();
    b.append("GPU 直通 G0A 探路：").append(d.gate).append(d.complete ? "" : "（不完整）").append('\n');
    if (!d.reasonZh.isEmpty()) b.append("原因：").append(d.reasonZh).append('\n');
    b.append("路线 H（图形缓冲导入 GPU 驱动）：").append(d.routeH).append("　显示面：未测（G0B）\n");
    b.append("G0A 通过只说明「读得到、申请得到」，不等于过 G0 门槛。\n\n");
    for (String[] it : ITEMS) {
      Rec r = m.get(it[0]);
      if (r == null) {
        b.append("？ ").append(it[1]).append("（没数据）\n");
        continue;
      }
      b.append(r.status.equals("PASS") ? "✓ " : r.status.equals("FAIL") ? "✗ " : "· ").append(it[1]);
      if (r.status.equals("SKIP")) b.append("（跳过）");
      StringBuilder kv = new StringBuilder();
      int n = 0;
      for (String k : it[2].split(",")) {
        String v = r.kv.get(k);
        if (v == null || n >= 12) continue;
        kv.append(n++ == 0 ? "" : " ").append(k).append('=').append(v.length() > 40 ? v.substring(0, 40) + "…" : v);
      }
      for (String k : new String[] {"signal", "nr", "reason", "stage"}) {
        String v = r.kv.get(k);
        if (v != null && !it[2].contains(k)) kv.append(kv.length() == 0 ? "" : " ").append(k).append('=').append(v);
      }
      if (kv.length() > 0) b.append("　").append(kv);
      b.append('\n');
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
    b.append("\n没做的（G0B）：真实 ioctl 追踪、出图循环、内存斜坡、fence、dma-heap、帧率提示。\n");
    if (deviceLine != null && !deviceLine.isEmpty()) b.append(deviceLine).append('\n');
    String s = b.toString();
    return s.length() > 3500 ? s.substring(0, 3490) + "\n…（略）\n" : s;
  }

  /** 8 位十六进制（给 dev.build 里的 fp_hash 用） */
  static String hex8(int v) {
    return String.format(Locale.ROOT, "%08x", v);
  }
}
