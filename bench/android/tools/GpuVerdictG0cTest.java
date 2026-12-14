package com.xycs.vmbench;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * GpuVerdict.G0c（GPU 直通 G0C 的判决、QTI 试验文件、配额公式）的测试：普通 main 程序，不用 JUnit，不用 Android。数据全是编的。
 *
 * <pre>
 * cd bench/android
 * javac -encoding UTF-8 -d /tmp/g0ct app/src/main/java/com/xycs/vmbench/{GpuVerdict,LogDigest,RunMode,PerfCompare,GuestGeometry}.java tools/GpuVerdictG0cTest.java
 * java -cp /tmp/g0ct com.xycs.vmbench.GpuVerdictG0cTest
 * </pre>
 * QTI 判决向量读 bench/native/tools/qti-vectors.txt（C 的 host 测试读同一份）；找不到文件算失败。
 */
public final class GpuVerdictG0cTest {
  static int pass, fail;

  static void ok(boolean cond, String what) {
    if (cond) {
      pass++;
    } else {
      fail++;
      System.out.println("  失败：" + what);
    }
  }

  static GpuVerdict.G0c.Result decide(List<String> lines) {
    return GpuVerdict.G0c.decide(GpuVerdict.parse(String.join("\n", lines)));
  }

  /** 编的完整 G0C 输出（全是编的数字）；mods 里的行会按 id 替换掉同 id 的行（"-id" 前缀是删除） */
  static List<String> fixture(String... mods) {
    List<String> l = new ArrayList<>();
    l.add("G0 PASS g0c.preflight mem_total_mb=16000 sdk=36");
    for (String api : new String[] {"gl", "vk"}) {
      l.add("G0 PASS trace.g0c." + api + " frames=120");
      l.add("G0 INFO trace.frame." + api + ".steady n=55 nk_min=20 nk_p50=30 nk_p95=40 nk_max=60 nf_p50=45 nf_p95=80 nf_max=100");
      l.add("G0 INFO trace.frame." + api + ".pipe n=55 nk_p50=31 nk_p95=41 nf_p50=46 nf_p95=82");
      l.add("G0 INFO trace.frame." + api + ".all nk_max=200 nf_max=250");
      l.add("G0 INFO trace.frame." + api + ".first nk=200,3 nf=250,3");
      l.add("G0 INFO trace.frame." + api + ".setup nk=500 nf=600 alloc=10 import=2 top=GPUOBJ_ALLOC");
      l.add("G0 INFO bo.sum." + api + " alloc=40 import=3 free=38 info=5 live_max_n=100 import_live_max=3 live_end_n=1 live_max_mb=20.5 live_end_mb=0.5 steady_alloc_p95=0");
      l.add("G0 INFO bo.size." + api + " max_mb=4.0 total_mb=30.0");
    }
    l.add("G0 PASS lib.abi.sum total=40 parsed=40 bad=0 ms=800 truncated_libs=0");
    l.add("G0 INFO lib.abi.sum2 ll_max=29 ll_by=libfake.so relr_std=0 relr_android=2 apacked=1 tls=3 unres_phone=0");
    l.add("G0 INFO lib.abi.sum3 sys_und_unique=10 by_prov=sys:10");
    l.add("G0 PASS g0c.stage.abi ms=800");
    l.add("G0 PASS g0c.stage.trace ms=30000");
    l.add("G0 PASS g0c.stage.qti ms=9000");
    l.add("G0 PASS vk.dev name=Fake dev_ext_n=100 inst_ext_n=20");
    l.add("G0 INFO vk.chk.e0 present=20 miss=none");
    l.add("G0 INFO vk.ext.n dev_n=100 inst_n=20");
    l.add("G0 PASS qti.verdict verdict=ACCEPTS_REWRITE reason=none strong=1 rejects=none");
    l.add("G0 done lines=30");
    for (String mod : mods) {
      boolean del = mod.startsWith("-");
      String id = del ? mod.substring(1) : mod.split(" ")[2];
      for (int i = l.size() - 1; i >= 0; i--) {
        String[] tk = l.get(i).split(" ");
        if (tk.length > 2 && tk[2].equals(id)) l.remove(i);
        else if (tk.length > 1 && tk[1].equals(id)) l.remove(i);  // "G0 done"
      }
      if (!del) l.add(l.size() - 1, mod);
    }
    return l;
  }

  static void complete() {
    GpuVerdict.G0c.Result r = decide(fixture());
    ok(r.gate.equals("G0C_COMPLETE"), "完整夹具应 G0C_COMPLETE，实际 " + r.gate + " " + r.reason + " " + r.warnings);
    ok(r.complete, "complete");
    ok(r.abi.equals("OK") && r.vk.equals("OK") && r.frames.equals("OK") && r.qti.equals("ACCEPTS_REWRITE"), "四项状态 " + r.abi + r.vk + r.frames + r.qti);
    ok(r.qtiStrong, "strong");
    ok(r.gl.nkP50 == 30 && r.gl.nkP95 == 40 && r.gl.nfP95 == 80, "gl N");
    ok(r.vkn.pNkP95 == 41, "vk pipe");
    ok(r.quotaObj == 1024 && r.quotaBytesMb == 256 && r.globalMb == 369, "配额 " + r.quotaObj + "/" + r.quotaBytesMb + "/" + r.globalMb);
    String v = GpuVerdict.G0c.verdictLine(r);
    ok(v.startsWith("G0 INFO g0c.verdict gate=G0C_COMPLETE complete=1 scope=G0C abi=OK vk=OK frames=OK qti=ACCEPTS_REWRITE nk_gl_p50=30 nk_gl_p95=40 nf_gl_p95=80 nk_vk_p50=30"), "判决行 " + v);
    ok(v.length() <= 200, "判决行长度 " + v.length());
    ok(v.endsWith("reason=none"), "reason none：" + v);
    for (int i = 0; i < v.length(); i++) if (v.charAt(i) > 126) ok(false, "判决行含非 ASCII");
    ok(GpuVerdict.G0c.summary(GpuVerdict.parse(String.join("\n", fixture())), r, "fake device").length() <= 6000, "弹窗 ≤ 6000 字");
  }

  static void states() {
    // abi
    GpuVerdict.G0c.Result r = decide(fixture("-lib.abi.sum"));
    ok(r.abi.equals("SKIP") || r.abi.equals("FAIL"), "abi 缺 sum：" + r.abi);
    ok(r.gate.equals("G0C_PARTIAL"), "abi 缺 → PARTIAL：" + r.gate);
    ok(r.reason.startsWith("abi_"), "abi 理由 " + r.reason);
    r = decide(fixture("G0 INFO lib.abi.sum2 ll_max=29 ll_by=x unres_phone=3"));
    ok(r.abi.equals("OK") && r.abiWhy.isEmpty() || r.abi.equals("OK"), "unres_phone 小值（3）不降级：" + r.abi + r.abiWhy);
    ok(r.notes.toString().contains("近似值") && !r.warnings.toString().contains("不可信"), "小值只记一笔 note，不当警告");
    r = decide(fixture("G0 INFO lib.abi.sum2 ll_max=29 ll_by=x unres_phone=" + (GpuVerdict.G0c.UNRES_PHONE_MAX + 1)));
    ok(r.abi.equals("PARTIAL") && r.abiWhy.equals("unres_phone") && r.warnings.toString().contains("不可信"), "unres_phone 超阈值 → abi PARTIAL + 警告：" + r.abi + r.abiWhy);
    r = decide(fixture("G0 FAIL lib.abi.sum total=0 parsed=0 bad=0 reason=no_libs"));
    ok(r.abi.equals("FAIL"), "abi FAIL");
    r = decide(fixture("G0 FAIL g0c.stage.abi reason=timeout", "-lib.abi.sum"));
    ok(r.abi.equals("FAIL") && r.abiWhy.startsWith("stage_"), "abi stage 失败：" + r.abi + r.abiWhy);
    // vk
    r = decide(fixture("-vk.dev"));
    ok(r.vk.equals("SKIP"), "vk 无 dev → SKIP");
    r = decide(fixture("G0 FAIL vk.dev stage=create_instance"));
    ok(r.vk.equals("FAIL") && r.vkWhy.equals("create_instance"), "vk FAIL " + r.vkWhy);
    r = decide(fixture("-vk.chk.e0"));
    ok(r.vk.equals("PARTIAL"), "vk 缺 e0 → PARTIAL");
    r = decide(fixture("G0 INFO vk.chk.e0 present=18 miss=VK_FAKE_a,VK_FAKE_b"));
    ok(r.vk.equals("OK") && r.e0Missing.size() == 2, "E0 缺只是警告：" + r.vk);
    boolean w = false;
    for (String s : r.warnings) if (s.startsWith("E0 缺")) w = true;
    ok(w, "E0 缺的警告");
    // frames
    r = decide(fixture("G0 FAIL trace.g0c.vk reason=no_vulkan"));
    ok(r.frames.equals("PARTIAL") && r.framesWhy.startsWith("vk_"), "frames PARTIAL " + r.framesWhy);
    r = decide(fixture("G0 FAIL trace.g0c.vk reason=no_vulkan", "G0 FAIL trace.g0c.gl reason=no_egl"));
    ok(r.frames.equals("FAIL"), "frames FAIL");
    r = decide(fixture("G0 SKIP trace.g0c.vk reason=a", "G0 SKIP trace.g0c.gl reason=b"));
    ok(r.frames.equals("SKIP"), "frames SKIP " + r.frames);
    r = decide(fixture("-trace.g0c.vk", "-trace.g0c.gl"));
    ok(r.frames.equals("SKIP"), "frames 无行 → SKIP");
    // qti
    r = decide(fixture("-qti.verdict"));
    ok(r.qti.equals("NA") && r.gate.equals("G0C_PARTIAL") && r.reason.startsWith("qti_"), "qti NA → PARTIAL " + r.gate + r.reason);
    r = decide(fixture("G0 INFO qti.verdict verdict=INCONCLUSIVE reason=ctrl_drift strong=0 rejects=none"));
    ok(r.qti.equals("INCONCLUSIVE") && r.gate.equals("G0C_COMPLETE"), "qti INCONCLUSIVE 仍算跑完");
    r = decide(fixture("G0 INFO qti.verdict verdict=REJECTS_REWRITE reason=unsafe strong=0 rejects=pid,gpid"));
    ok(r.qti.equals("REJECTS_REWRITE") && r.qtiCrash && r.qtiRejects.equals("pid,gpid"), "qti REJECTS+unsafe");
    // 全死
    r = decide(fixture("-lib.abi.sum", "-vk.dev", "-trace.g0c.gl", "-trace.g0c.vk", "-qti.verdict"));
    ok(r.gate.equals("G0C_PARTIAL") || r.gate.equals("G0C_FAILED"), "全缺：" + r.gate);
    List<String> dead = new ArrayList<>();
    dead.add("G0 SKIP g0c.stage.abi reason=x");
    dead.add("G0 FAIL trace.g0c.run reason=hang");
    dead.add("G0 SKIP g0c.stage.qti reason=prior_hang");
    dead.add("G0 done lines=3");
    r = decide(dead);
    ok(r.gate.equals("G0C_FAILED"), "只有失败行 → FAILED：" + r.gate);
    ok(GpuVerdict.G0c.verdictLine(r).length() <= 200, "FAILED 判决行长度");
    // 没有 done / truncated
    List<String> nd = fixture("-done");
    r = decide(nd);
    ok(!r.complete && r.gate.equals("G0C_COMPLETE"), "没有 done：gate 保持，complete=0");
    r = decide(fixture("G0 INFO truncated reason=cap"));
    ok(!r.complete, "truncated → complete=0");
    // 稳态新分配 / 尖峰警告 + 配额翻倍
    r = decide(fixture("G0 INFO bo.sum.gl alloc=400 import=3 free=38 info=5 live_max_n=100 import_live_max=3 live_end_n=1 live_max_mb=20.5 live_end_mb=0.5 steady_alloc_p95=4"));
    ok(r.quotaObj == 2048, "稳态还在分配 → 配额 ×2：" + r.quotaObj);
    r = decide(fixture("G0 INFO trace.frame.gl.steady n=55 nk_min=20 nk_p50=30 nk_p95=40 nk_max=200 nf_p50=45 nf_p95=80 nf_max=100"));
    boolean spike = false;
    for (String s : r.warnings) if (s.contains("尖峰")) spike = true;
    ok(spike, "尖峰警告");
  }

  static void quota() {
    ok(GpuVerdict.G0c.quotaObj(0, 0, 0, false) == 1024, "obj 下限 1024");
    ok(GpuVerdict.G0c.quotaObj(512, 0, 0, false) == 1024, "obj 512 → 1024");
    ok(GpuVerdict.G0c.quotaObj(513, 0, 0, false) == 2048, "obj 513 → 2048（2×513=1026 → 2048）");
    ok(GpuVerdict.G0c.quotaObj(100, 3, 2000, false) == 3000, "obj 被 setup×1.5 抬高");
    ok(GpuVerdict.G0c.quotaObj(100, 3, 0, true) == 2048, "稳态分配 ×2");
    ok(GpuVerdict.G0c.quotaBytesMb(0) == 256, "bytes 下限 256");
    ok(GpuVerdict.G0c.quotaBytesMb(128) == 256, "bytes 128 → 256");
    ok(GpuVerdict.G0c.quotaBytesMb(128.5) == 320, "bytes 128.5 → 320");
    ok(GpuVerdict.G0c.quotaGlobalMb(100, 16000) == 1800, "global 取小的（按进程 1800）");
    ok(GpuVerdict.G0c.quotaGlobalMb(1000, 8000) == 1200, "global 取 0.15×总内存 = 1200");
    ok(GpuVerdict.G0c.quotaGlobalMb(10, -1) == 180, "总内存未知 → 只用按进程");
  }

  static void qtiVectors() {
    // -Dqti.vectors=<文件> 优先；否则从当前目录往上逐级找 bench/native/tools/qti-vectors.txt（或 native/tools/…、tools/…），不写死绝对路径
    File f = null;
    String prop = System.getProperty("qti.vectors", "");
    if (!prop.isEmpty() && new File(prop).isFile()) f = new File(prop);
    String[] rels = {"bench/native/tools/qti-vectors.txt", "native/tools/qti-vectors.txt"};
    File dir = new File(System.getProperty("user.dir", ".")).getAbsoluteFile();
    for (int up = 0; f == null && dir != null && up < 8; up++, dir = dir.getParentFile())
      for (String r : rels) {
        File c = new File(dir, r);
        if (f == null && c.isFile()) f = c;
      }
    ok(f != null, "找不到 qti-vectors.txt");
    if (f == null) return;
    int n = 0;
    try {
      for (String ln : Files.readAllLines(f.toPath(), StandardCharsets.UTF_8)) {
        String s = ln.trim();
        if (s.isEmpty() || s.startsWith("#")) continue;
        String[] sides = s.split("=>");
        String[] a = sides[0].trim().split("\\s+"), b = sides[1].trim().split("\\s+");
        ok(a.length == 18 && b.length == 5, "向量列数 " + s);
        GpuVerdict.G0c.QtiIn in = new GpuVerdict.G0c.QtiIn();
        in.prodOk = a[1].equals("1");
        in.ctrl1 = code(a[2]);
        in.ctrl2 = code(a[3]);
        in.xproc = a[4].equals("1");
        in.relPlanned = Integer.parseInt(a[5]);
        in.relDone = Integer.parseInt(a[6]);
        in.nPid = Integer.parseInt(a[7]);
        in.nId = Integer.parseInt(a[8]);
        in.rOk = Integer.parseInt(a[9]);
        in.rStableBad = Integer.parseInt(a[10]);
        in.rOdd = Integer.parseInt(a[11]);
        in.rFlakyBad = Integer.parseInt(a[12]);
        in.crash = a[13].equals("1");
        in.gpi = grp(a[14]);
        in.magDone = Integer.parseInt(a[15]);
        in.magOk = Integer.parseInt(a[16]);
        in.rejects = a[17];
        GpuVerdict.G0c.QtiOut o = GpuVerdict.G0c.qtiVerdict(in);
        boolean same = o.verdict.equals(b[0]) && o.reason.equals(b[1]) && o.strong == b[2].equals("1") && o.crash == b[3].equals("1") && o.rejects.equals(b[4]);
        ok(same, "向量 " + a[0] + "：期望 " + String.join(" ", b) + "，实际 " + o.verdict + " " + o.reason + " " + (o.strong ? 1 : 0) + " " + (o.crash ? 1 : 0) + " " + o.rejects);
        n++;
      }
    } catch (Exception e) {
      ok(false, "读向量出错 " + e);
    }
    ok(n >= 30, "向量条数 " + n);
  }

  static int code(String s) {
    if (s.equals("-")) return 0;
    for (int i = 1; i < GpuVerdict.G0c.RN.length; i++) if (GpuVerdict.G0c.RN[i].equals(s)) return i;
    return -1;
  }

  static int grp(String s) {
    return s.equals("ok") ? 1 : s.equals("bad") ? 2 : 0;
  }

  /** 编一份计划：ctrl、pid ×2、id ×2、hid、gpid、gid、gpi、magic ×2、ctrl（共 12 行，和真实的类顺序一致）；相关类（pid id gpid gid gpi）共 7 个 */
  static String plan() {
    String[][] p = {{"ctrl", "none"}, {"pid", "zero"}, {"pid", "inc"}, {"id", "zero"}, {"id", "inc"}, {"hid", "zero"}, {"gpid", "zero"}, {"gid", "zero"}, {"gpi", "zero"}, {"magic", "xor1"}, {"magic", "zero"}, {"ctrl", "none"}};
    StringBuilder b = new StringBuilder();
    for (int i = 0; i < p.length; i++) b.append("P ").append(i + 1).append(' ').append(p[i][0]).append(" t").append(i).append(' ').append(p[i][1]).append(" 0x1\n");
    return b.toString();
  }

  static void trials() {
    // 全 OK
    StringBuilder b = new StringBuilder(plan());
    for (int i = 1; i <= 12; i++) b.append("B ").append(i).append(" 1\nE ").append(i).append(" 1 OK - 12\n");
    GpuVerdict.G0c.QtiTrials t = GpuVerdict.G0c.QtiTrials.parse(b.toString());
    ok(t.nplan == 12 && t.doneCount() == 12 && t.badLines == 0, "全 OK 解析 " + t.nplan + " " + t.doneCount() + " " + t.badLines);
    int[] nx = t.next();
    ok(nx[0] == 13 && nx[1] == 1, "全做完 next = nplan+1：" + nx[0] + "," + nx[1]);
    // 末尾没闭合的 B：崩溃
    b = new StringBuilder(plan());
    for (int i = 1; i <= 4; i++) b.append("B ").append(i).append(" 1\nE ").append(i).append(" 1 OK - 12\n");
    b.append("B 5 1\n");
    t = GpuVerdict.G0c.QtiTrials.parse(b.toString());
    ok(t.pendIdx == 5 && t.pendRep == 1, "挂起 5/1：" + t.pendIdx + "/" + t.pendRep);
    int[] nxt = t.death(GpuVerdict.G0c.R_CRASH, "SIGSEGV");
    ok(nxt != null && nxt[0] == 5 && nxt[1] == 2, "rep1 死 → (5,2)");
    ok(t.r[5][1] == GpuVerdict.G0c.R_CRASH && t.err[5][1].equals("SIGSEGV"), "死亡记成 CRASH");
    ok(t.death(1, "-") == null, "没有挂起时 death 返回 null");
    // rep2 死
    b.append("B 5 2\n");
    t = GpuVerdict.G0c.QtiTrials.parse(b.toString());
    t.applyDeath(5, 1, GpuVerdict.G0c.R_CRASH, "SIGSEGV");
    ok(t.pendIdx == 5 && t.pendRep == 2, "applyDeath 不清别的挂起");
    nxt = t.death(GpuVerdict.G0c.R_TMO, "-");
    ok(nxt != null && nxt[0] == 6 && nxt[1] == 1, "rep2 死 → (6,1)");
    // 第一次非 OK 且只跑了一次：next 续 rep 2
    t = GpuVerdict.G0c.QtiTrials.parse(plan() + "B 1 1\nE 1 1 OK - 5\nB 2 1\nE 2 1 REJ EINVAL 7\n");
    nx = t.next();
    ok(nx[0] == 2 && nx[1] == 2, "非 OK 只跑一次 → 续 rep 2：" + nx[0] + "," + nx[1]);
    // 半行、乱码、越界
    String junk = plan() + "B 1 1\nE 1 1 OK - 5\nE 2 1 FOO bar 1\nzzzzzz\nP 999 pid t zero 0x1\nB 0 1\nE 3 9 OK - 1\n" + new String(new char[500]).replace('\0', 'x') + "\nE 4 1 OK - 1";
    t = GpuVerdict.G0c.QtiTrials.parse(junk);
    ok(t.nplan == 12 && t.doneCount() == 1 && t.badLines >= 5, "乱码：nplan=" + t.nplan + " done=" + t.doneCount() + " bad=" + t.badLines);
    ok(GpuVerdict.G0c.QtiTrials.parse(null).nplan == 0 && GpuVerdict.G0c.QtiTrials.parse("").nplan == 0, "空输入");
    // 汇总 → 判决
    b = new StringBuilder(plan());
    for (int i = 1; i <= 12; i++) b.append("B ").append(i).append(" 1\nE ").append(i).append(" 1 OK - 12\n");
    t = GpuVerdict.G0c.QtiTrials.parse(b.toString());
    GpuVerdict.G0c.QtiSum s = GpuVerdict.G0c.summarize(t, 1, 1, true, true);
    GpuVerdict.G0c.QtiOut o = GpuVerdict.G0c.qtiVerdict(s.in);
    ok(o.verdict.equals("ACCEPTS_REWRITE") && !o.strong && o.reason.equals("no_pos_control"), "全 OK（魔数也全被接受）→ ACCEPTS 但没有正对照，不强：" + o.verdict + o.reason + o.strong);
    // 魔数改写被拒（正对照有效）+ 其余全 OK → 强
    b = new StringBuilder(plan());
    for (int i = 1; i <= 12; i++) {
      boolean mg = i == 10;
      b.append("B ").append(i).append(" 1\nE ").append(i).append(mg ? " 1 REJ EINVAL 12\nB 10 2\nE 10 2 REJ EINVAL 12\n" : " 1 OK - 12\n");
    }
    t = GpuVerdict.G0c.QtiTrials.parse(b.toString());
    s = GpuVerdict.G0c.summarize(t, 1, 1, true, true);
    o = GpuVerdict.G0c.qtiVerdict(s.in);
    ok(o.verdict.equals("ACCEPTS_REWRITE") && o.strong && s.in.magDone == 2 && s.in.magOk == 1, "魔数被拒 + 其余全 OK → ACCEPTS strong：" + o.verdict + o.reason + " mag=" + s.in.magOk + "/" + s.in.magDone);
    // hid 的稳定拒绝不进判决（只测 GraphicBuffer 解析器）：hid 拒、其余全 OK → 仍是 ACCEPTS
    b = new StringBuilder(plan());
    for (int i = 1; i <= 12; i++) {
      boolean hid = i == 6, mg = i == 10;
      b.append("B ").append(i).append(" 1\nE ").append(i).append(hid || mg ? " 1 REJ EINVAL 12\nB " + i + " 2\nE " + i + " 2 REJ EINVAL 12\n" : " 1 OK - 12\n");
    }
    t = GpuVerdict.G0c.QtiTrials.parse(b.toString());
    s = GpuVerdict.G0c.summarize(t, 1, 1, true, true);
    o = GpuVerdict.G0c.qtiVerdict(s.in);
    ok(o.verdict.equals("ACCEPTS_REWRITE") && s.in.relPlanned == 7 && s.in.rStableBad == 0, "hid 被拒不进判决：" + o.verdict + " rel=" + s.in.relPlanned);
    // 接受了但读回不对（NOUSE 两次）= 既不是 REJECTS 也不是 ACCEPTS
    b = new StringBuilder(plan());
    for (int i = 1; i <= 12; i++) {
      boolean bad = i == 4;
      b.append("B ").append(i).append(" 1\nE ").append(i).append(bad ? " 1 NOUSE egl 12\nB 4 2\nE 4 2 NOUSE egl 12\n" : " 1 OK - 12\n");
    }
    t = GpuVerdict.G0c.QtiTrials.parse(b.toString());
    s = GpuVerdict.G0c.summarize(t, 1, 1, true, true);
    o = GpuVerdict.G0c.qtiVerdict(s.in);
    ok(o.verdict.equals("INCONCLUSIVE") && o.reason.equals("accepted_unusable") && s.in.rOdd == 1 && s.in.rStableBad == 0, "NOUSE 稳定 → accepted_unusable：" + o.verdict + o.reason);
    // small / other 里稳定拒绝：只记 rej_so，不影响判决
    t = GpuVerdict.G0c.QtiTrials.parse("P 1 ctrl - none -\nP 2 other i40 inc 00000001\nB 1 1\nE 1 1 OK - 1\nB 2 1\nE 2 1 REJ x 1\nB 2 2\nE 2 2 REJ x 1\n");
    s = GpuVerdict.G0c.summarize(t, 1, 1, true, true);
    ok(s.in.rejSo == 1 && s.in.rStableBad == 0, "other 类稳定拒绝只记 rej_so：" + s.in.rejSo);
    // pid 稳定被拒 + 崩溃
    t = GpuVerdict.G0c.QtiTrials.parse(plan() + "B 1 1\nE 1 1 OK - 5\nB 2 1\nE 2 1 REJ EINVAL 7\nB 2 2\nE 2 2 REJ EINVAL 7\nB 3 1\n");
    t.death(GpuVerdict.G0c.R_CRASH, "SIGABRT");
    t.applyDeath(3, 2, GpuVerdict.G0c.R_CRASH, "SIGABRT");
    t.applyDeath(12, 1, GpuVerdict.G0c.R_OK, "-");
    s = GpuVerdict.G0c.summarize(t, 1, 1, true, true);
    o = GpuVerdict.G0c.qtiVerdict(s.in);
    ok(o.verdict.equals("REJECTS_REWRITE") && o.crash && o.reason.equals("unsafe") && o.rejects.contains("pid"), "pid 被拒 + 崩溃：" + o.verdict + o.reason + o.rejects);
  }

  static void qtiLines() {
    StringBuilder b = new StringBuilder(plan());
    for (int i = 1; i <= 6; i++) b.append("B ").append(i).append(" 1\nE ").append(i).append(" 1 OK - 12\n");
    b.append("B 7 1\n");
    GpuVerdict.G0c.QtiTrials t = GpuVerdict.G0c.QtiTrials.parse(b.toString());
    t.death(GpuVerdict.G0c.R_CRASH, "SIGSEGV");
    GpuVerdict.G0c.QtiRun run = new GpuVerdict.G0c.QtiRun();
    run.spawns = 3;
    run.crashes = 1;
    run.ms = 4000;
    run.resumedAt.add(7);
    String prod = "G0 PASS qti.prod pid=100 ok=1\nG0 INFO qti.ints n_pid=1 n_id=1\nG0 PASS secret.line x=1\n";
    List<String> out = GpuVerdict.G0c.qtiLines(prod, "G0 INFO qti.hdr size=64\nG0 INFO qti.ctrl x=1\nG0 INFO other.x y=1\n", t, run);
    boolean verdict = false, prodSeen = false, other = false;
    for (String l : out) {
      ok(l.startsWith("G0 ") && l.length() <= 200, "行格式 " + l);
      if (l.contains(" qti.verdict ")) verdict = true;
      if (l.contains(" qti.prod ")) prodSeen = true;
      if (l.contains("secret.line") || l.contains("other.x")) other = true;
    }
    ok(verdict, "有 qti.verdict");
    ok(prodSeen, "转发 qti.prod");
    ok(!other, "不转发别的 id");
    // 重启次数用完
    run = new GpuVerdict.G0c.QtiRun();
    run.spawns = GpuVerdict.G0c.MAX_RESPAWN + 1;
    run.respawnCap = true;
    out = GpuVerdict.G0c.qtiLines(prod, "", t, run);
    ok(!out.isEmpty(), "重启用完也有输出");
    // 新进程里原样句柄都导不进（prime 失败）：不报 ACCEPTS，reason=prime_fail
    run = new GpuVerdict.G0c.QtiRun();
    run.spawns = 3;
    run.primeFail = true;
    String prod2 = "G0 PASS qti.prod alloc=ok layout=ok pid=100\n";
    out = GpuVerdict.G0c.qtiLines(prod2, "", t, run);
    boolean pfail = false;
    for (String l : out) if (l.contains(" qti.verdict ") && l.contains("reason=prime_fail")) pfail = true;
    ok(pfail, "prime 失败进判决：" + out);
    // 试验后新分配失败：qti.post FAIL，判决不再是 ACCEPTS，reason=post_alloc_failed
    run = new GpuVerdict.G0c.QtiRun();
    run.spawns = 2;
    run.post = "fail";
    out = GpuVerdict.G0c.qtiLines(prod2, "", t, run);
    boolean postFail = false, postLine = false;
    for (String l : out) {
      if (l.contains(" qti.verdict ") && l.contains("reason=post_alloc_failed") && !l.contains("ACCEPTS_REWRITE")) postFail = true;
      if (l.startsWith("G0 FAIL qti.post ") && l.contains("alloc=fail")) postLine = true;
    }
    ok(postFail && postLine, "post 失败：" + out);
    // 试验行带 u=gl|skip
    boolean uf = false;
    for (String l : out) if (l.contains(" qti.t.001 ") && l.contains(" u=gl")) uf = true;
    ok(uf, "试验行有 u= 字段");
    // 乱码输入不抛
    out = GpuVerdict.G0c.qtiLines("\u0000￿垃圾\n\n", "G0 \nG0 INFO\n", GpuVerdict.G0c.QtiTrials.parse("P x y\n\n\nE\n"), null);
    ok(out != null, "乱码不抛");
    out = GpuVerdict.G0c.qtiLines(null, null, null, null);
    ok(out != null, "全 null 不抛");
    // 生产者失败
    out = GpuVerdict.G0c.qtiLines("G0 FAIL qti.prod reason=alloc_failed\n", "", new GpuVerdict.G0c.QtiTrials(), new GpuVerdict.G0c.QtiRun());
    boolean pf = false;
    for (String l : out) if (l.contains("qti.verdict") && l.contains("produce_failed")) pf = true;
    ok(pf, "produce_failed 进判决：" + out);
  }

  static void robust() {
    // 垃圾 / 截断 / 700+ 行不抛
    List<String> big = fixture();
    for (int i = 0; i < 800; i++) big.add(big.size() - 1, "G0 INFO trace.frame.gl.cmd." + (i % 100) + " cmd=X" + i + " per_p50=" + i);
    GpuVerdict.G0c.Result r = decide(big);
    ok(r != null && r.gate != null, "800+ 行");
    String[] garbage = {"", "G0", "G0 ", "G0 PASS", "G0 PASS trace.g0c.gl nk_p50=zzz", "G0 INFO trace.frame.gl.steady n=-5 nk_p95=999999999999999999999 nf_p95=--", "\u0000\u0001垃圾 ￿", "G0 PASS vk.dev " + new String(new char[5000]).replace('\0', 'a')};
    for (String g : garbage) {
      try {
        GpuVerdict.G0c.Result x = decide(java.util.Collections.singletonList(g));
        GpuVerdict.G0c.verdictLine(x);
        GpuVerdict.G0c.summary(GpuVerdict.parse(g), x, "");
        GpuVerdict.G0c.digestBlocks(GpuVerdict.parse(g), x);
        ok(true, "");
      } catch (Throwable e) {
        ok(false, "垃圾输入抛异常：" + e);
      }
    }
    // 截断：每个前缀都不抛
    List<String> fx = fixture();
    String all = String.join("\n", fx);
    for (int cut = 0; cut < all.length(); cut += 37) {
      try {
        Map<String, GpuVerdict.Rec> m = GpuVerdict.parse(all.substring(0, cut));
        GpuVerdict.G0c.Result x = GpuVerdict.G0c.decide(m);
        ok(GpuVerdict.G0c.verdictLine(x).length() <= 200, "截断判决行长度 " + cut);
        GpuVerdict.G0c.summary(m, x, "d");
        GpuVerdict.G0c.digestBlocks(m, x);
      } catch (Throwable e) {
        ok(false, "截断 " + cut + " 抛异常：" + e);
        break;
      }
    }
    try {
      GpuVerdict.G0c.decide(null);
      ok(true, "");
    } catch (Throwable e) {
      ok(false, "decide(null) 抛");
    }
  }

  static void regression() {
    // G0A / G0B 的输出给 G0c.decide：no_g0c，FAILED
    String[] g0a = GpuVerdictTest.BASE;
    List<String> l = new ArrayList<>(java.util.Arrays.asList(g0a));
    GpuVerdict.G0c.Result r = decide(l);
    ok(r.gate.equals("G0C_FAILED") && r.reason.equals("no_g0c"), "G0A 输入 → no_g0c：" + r.gate + r.reason);
    String v = GpuVerdict.G0c.verdictLine(r);
    ok(v.contains("reason=no_g0c") && v.length() <= 200, "no_g0c 判决行");
    // 老的 decide 不受影响
    GpuVerdict.Decision d = GpuVerdict.decide(GpuVerdict.parse(String.join("\n", g0a)));
    ok(d != null && d.gate != null, "老 decide 仍可用");
    // compose 老行为
    String c = GpuVerdict.compose(String.join("\n", g0a));
    ok(c != null && c.contains("G0 PASS kgsl.open") && GpuVerdict.parse(c).containsKey("done"), "compose 仍合成并补 done 行");
    // G0C 夹具给老 decide 不抛
    try {
      GpuVerdict.decide(GpuVerdict.parse(String.join("\n", fixture())));
      ok(true, "");
    } catch (Throwable e) {
      ok(false, "老 decide 吃 G0C 夹具抛：" + e);
    }
  }

  public static void main(String[] args) {
    complete();
    states();
    quota();
    qtiVectors();
    trials();
    qtiLines();
    robust();
    regression();
    System.out.println("GpuVerdictG0cTest: " + pass + " 通过，" + fail + " 失败");
    if (fail > 0) System.exit(1);
  }
}
