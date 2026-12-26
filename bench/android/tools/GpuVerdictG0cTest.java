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
 * javac -encoding UTF-8 -d /tmp/g0ct app/src/main/java/com/xycs/vmbench/{GpuVerdict,LogDigest,HostProcs,SlideLog,RunMode,PerfCompare,GuestGeometry}.java tools/GpuVerdictTest.java tools/GpuVerdictG0cTest.java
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

  /** -Dqti.vectors=<文件>（只对 qti-vectors.txt）优先；否则从当前目录往上逐级找 bench/native/tools/<name>（或 native/tools/…），不写死绝对路径 */
  static File findVec(String name, String prop) {
    File f = null;
    String pv = prop == null ? "" : System.getProperty(prop, "");
    if (!pv.isEmpty() && new File(pv).isFile()) f = new File(pv);
    String[] rels = {"bench/native/tools/" + name, "native/tools/" + name};
    File dir = new File(System.getProperty("user.dir", ".")).getAbsoluteFile();
    for (int up = 0; f == null && dir != null && up < 8; up++, dir = dir.getParentFile())
      for (String r : rels) {
        File c = new File(dir, r);
        if (f == null && c.isFile()) f = c;
      }
    return f;
  }

  static void qtiVectors() {
    File f = findVec("qti-vectors.txt", "qti.vectors");
    ok(f != null, "找不到 qti-vectors.txt");
    if (f == null) return;
    int n = 0;
    try {
      for (String ln : Files.readAllLines(f.toPath(), StandardCharsets.UTF_8)) {
        String s = ln.trim();
        if (s.isEmpty() || s.startsWith("#")) continue;
        String[] sides = s.split("=>");
        String[] a = sides[0].trim().split("\\s+"), b = sides[1].trim().split("\\s+");
        ok(a.length == 19 && b.length == 7, "向量列数 " + s);
        GpuVerdict.G0c.QtiIn in = new GpuVerdict.G0c.QtiIn();
        in.useMode = a[1].equals("imp") ? GpuVerdict.G0c.UM_IMPORT : a[1].equals("lock") ? GpuVerdict.G0c.UM_LOCK : a[1].equals("gl") ? GpuVerdict.G0c.UM_GLR : 0;
        in.prodOk = a[2].equals("1");
        in.ctrl1 = code(a[3]);
        in.ctrl2 = code(a[4]);
        in.xproc = a[5].equals("1");
        in.relPlanned = Integer.parseInt(a[6]);
        in.relDone = Integer.parseInt(a[7]);
        in.nPid = Integer.parseInt(a[8]);
        in.nId = Integer.parseInt(a[9]);
        in.rOk = Integer.parseInt(a[10]);
        in.rStableBad = Integer.parseInt(a[11]);
        in.rOdd = Integer.parseInt(a[12]);
        in.rFlakyBad = Integer.parseInt(a[13]);
        in.crash = a[14].equals("1");
        in.gpi = grp(a[15]);
        in.magDone = Integer.parseInt(a[16]);
        in.magOk = Integer.parseInt(a[17]);
        in.rejects = a[18];
        GpuVerdict.G0c.QtiOut o = GpuVerdict.G0c.qtiVerdict(in);
        boolean same = o.verdict.equals(b[0]) && o.reason.equals(b[1]) && o.strong == b[2].equals("1") && o.crash == b[3].equals("1") && o.rejects.equals(b[4])
            && GpuVerdict.G0c.LV[o.level].equals(b[5]) && o.strength.equals(b[6]);
        ok(same, "向量 " + a[0] + "：期望 " + String.join(" ", b) + "，实际 " + o.verdict + " " + o.reason + " " + (o.strong ? 1 : 0) + " " + (o.crash ? 1 : 0) + " " + o.rejects + " "
            + GpuVerdict.G0c.LV[o.level] + " " + o.strength);
        n++;
      }
    } catch (Exception e) {
      ok(false, "读向量出错 " + e);
    }
    ok(n >= 40, "向量条数 " + n);
  }

  static GpuVerdict.G0c.QtiOut readOut(String[] t, int at) {
    GpuVerdict.G0c.QtiOut o = new GpuVerdict.G0c.QtiOut();
    if (t[at].equals("ABSENT")) return null;
    o.verdict = t[at];
    o.reason = t[at + 1];
    o.level = GpuVerdict.G0c.levelOf(t[at + 2]);
    o.strength = t[at + 3];
    o.strong = t[at + 4].equals("1");
    o.crash = t[at + 5].equals("1");
    o.rejects = t[at + 6];
    return o;
  }

  /** 合并 / 诊断向量（C 的 gq_combine / gq_diag 读同一份） */
  static void qtiCombineVectors() {
    File f = findVec("qti-combine-vectors.txt", "qti.combine.vectors");
    ok(f != null, "找不到 qti-combine-vectors.txt");
    if (f == null) return;
    int nc = 0, nd = 0;
    try {
      for (String ln : Files.readAllLines(f.toPath(), StandardCharsets.UTF_8)) {
        String s = ln.trim();
        if (s.isEmpty() || s.startsWith("#")) continue;
        String[] t = s.split("\\s+");
        if (t[0].equals("C")) {
          ok(t.length == 27 && t[16].equals("=>"), "合并向量列数 " + s);
          GpuVerdict.G0c.QtiComb c = GpuVerdict.G0c.qtiCombine(readOut(t, 2), readOut(t, 9));
          boolean same = c.verdict.equals(t[17]) && c.reason.equals(t[18]) && c.pass.equals(t[19]) && GpuVerdict.G0c.LV[c.level].equals(t[20]) && c.strength.equals(t[21]) && c.strong == t[22].equals("1")
              && c.crash == t[23].equals("1") && GpuVerdict.G0c.LV[c.lvlA].equals(t[24]) && GpuVerdict.G0c.LV[c.lvlQ].equals(t[25]) && c.rejects.equals(t[26]);
          ok(same, "合并向量 " + t[1] + "：实际 " + c.verdict + " " + c.reason + " " + c.pass + " " + GpuVerdict.G0c.LV[c.level] + " " + c.strength + " " + c.strong + " " + c.crash + " "
              + GpuVerdict.G0c.LV[c.lvlA] + " " + GpuVerdict.G0c.LV[c.lvlQ] + " " + c.rejects);
          nc++;
        } else if (t[0].equals("D")) {
          int nrg = GpuVerdict.G0c.NRG;
          ok(t.length == 2 + nrg + 1 + 2 && t[2 + nrg].equals("=>"), "诊断向量列数 " + s);
          String[] st = new String[nrg];
          for (int k = 0; k < nrg; k++) st[k] = t[2 + k].equals("-") ? "" : t[2 + k];
          String[] d = GpuVerdict.G0c.qtiDiag(st);
          ok(d[0].equals(t[3 + nrg]) && d[1].equals(t[4 + nrg]), "诊断向量 " + t[1] + "：实际 " + d[0] + " " + d[1] + "，期望 " + t[3 + nrg] + " " + t[4 + nrg]);
          nd++;
        } else ok(false, "未知向量行 " + s);
      }
    } catch (Exception e) {
      ok(false, "读合并向量出错 " + e);
    }
    ok(nc >= 12 && nd >= 8, "合并 / 诊断向量条数 " + nc + " / " + nd);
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
    // 只死了一次（遍被中断，rep 2 没跑）：不是稳定拒绝；CRASH 和 TMO 都一样
    for (int dc : new int[] {GpuVerdict.G0c.R_CRASH, GpuVerdict.G0c.R_TMO}) {
      t = GpuVerdict.G0c.QtiTrials.parse(plan() + "B 1 1\nE 1 1 OK - 5\nB 2 1\n");
      t.death(dc, "SIGSEGV");
      s = GpuVerdict.G0c.summarize(t, 1, 1, true, true);
      o = GpuVerdict.G0c.qtiVerdict(s.in);
      ok(!o.verdict.equals("REJECTS_REWRITE") && s.in.rStableBad == 0 && s.in.rFlakyBad == 1 && !o.crash && o.reason.equals("flaky"), "单次死亡 " + dc + "（没复测）不是稳定拒绝：" + o.verdict + o.reason + o.strength);
    }
    // 死一次、复测 OK = flaky
    t = GpuVerdict.G0c.QtiTrials.parse(plan() + "B 1 1\nE 1 1 OK - 5\nB 2 1\n");
    t.death(GpuVerdict.G0c.R_CRASH, "SIGSEGV");
    t = GpuVerdict.G0c.QtiTrials.parse(plan() + "B 1 1\nE 1 1 OK - 5\nB 2 2\nE 2 2 OK - 5\n");
    t.applyDeath(2, 1, GpuVerdict.G0c.R_CRASH, "SIGSEGV");
    s = GpuVerdict.G0c.summarize(t, 1, 1, true, true);
    ok(s.in.rFlakyBad == 1 && s.in.rStableBad == 0, "死一次复测 OK = flaky");
    // 干净的 REJ 只跑一次仍算稳定拒绝
    t = GpuVerdict.G0c.QtiTrials.parse(plan() + "B 1 1\nE 1 1 OK - 5\nB 2 1\nE 2 1 REJ EINVAL 7\n");
    s = GpuVerdict.G0c.summarize(t, 1, 1, true, true);
    ok(s.in.rStableBad == 1 && !s.in.crash, "干净 REJ（rep 2 没跑）仍稳定");
    // 本地管道失败（send_EMFILE / socketpair）的 REJ 两次也不是 mapper 拒绝
    for (String pe : new String[] {"send_EMFILE", "socketpair"}) {
      t = GpuVerdict.G0c.QtiTrials.parse(plan() + "B 1 1\nE 1 1 OK - 5\nB 2 1\nE 2 1 REJ " + pe + " 7\nB 2 2\nE 2 2 REJ " + pe + " 7\n");
      s = GpuVerdict.G0c.summarize(t, 1, 1, true, true);
      o = GpuVerdict.G0c.qtiVerdict(s.in);
      ok(s.in.rStableBad == 0 && s.in.rFlakyBad == 1 && !o.verdict.equals("REJECTS_REWRITE"), "管道失败 " + pe + " 不算拒绝：" + o.verdict + o.reason);
    }
    // 对照的管道失败不是 ctrl_rejected_xproc
    t = GpuVerdict.G0c.QtiTrials.parse(plan() + "B 1 1\nE 1 1 REJ send_EPIPE 7\n");
    s = GpuVerdict.G0c.summarize(t, 1, 1, true, true);
    o = GpuVerdict.G0c.qtiVerdict(s.in);
    ok(o.reason.equals("ctrl_fail:TMO"), "对照管道失败 -> ctrl_fail:TMO：" + o.reason);
    // 正对照只被一次性的 NOUSE 满足：不算有效（no_pos_control，不强）
    b = new StringBuilder(plan());
    for (int i = 1; i <= 12; i++) b.append("B ").append(i).append(" 1\nE ").append(i).append(i == 10 ? " 1 NOUSE egl 12\n" : " 1 OK - 12\n");
    t = GpuVerdict.G0c.QtiTrials.parse(b.toString());
    s = GpuVerdict.G0c.summarize(t, 1, 1, true, true);
    o = GpuVerdict.G0c.qtiVerdict(s.in);
    ok(o.verdict.equals("ACCEPTS_REWRITE") && !o.strong && o.reason.equals("no_pos_control") && s.in.magOk == s.in.magDone, "魔数只有一次性 NOUSE：no_pos_control：" + o.reason + " mag=" + s.in.magOk + "/" + s.in.magDone);
    // 魔数只有一次性的 TMO / CRASH 也不算
    for (int dc : new int[] {GpuVerdict.G0c.R_CRASH, GpuVerdict.G0c.R_TMO}) {
      b = new StringBuilder(plan());
      for (int i = 1; i <= 9; i++) b.append("B ").append(i).append(" 1\nE ").append(i).append(" 1 OK - 12\n");
      b.append("B 10 1\n");
      t = GpuVerdict.G0c.QtiTrials.parse(b.toString());
      t.death(dc, "SIGSEGV");
      t.applyDeath(11, 1, GpuVerdict.G0c.R_OK, "-");
      t.applyDeath(12, 1, GpuVerdict.G0c.R_OK, "-");
      s = GpuVerdict.G0c.summarize(t, 1, 1, true, true);
      o = GpuVerdict.G0c.qtiVerdict(s.in);
      ok(o.reason.equals("no_pos_control") && !o.strong, "魔数一次性死亡 " + dc + " 不算正对照：" + o.reason);
    }
  }

  static GpuVerdict.G0c.QtiPass allOkPass(int mode, String meta) {
    StringBuilder b = new StringBuilder(plan());
    for (int i = 1; i <= 12; i++) b.append("B ").append(i).append(" 1\nE ").append(i).append(" 1 OK - 12\n");
    GpuVerdict.G0c.QtiPass ps = new GpuVerdict.G0c.QtiPass();
    ps.t = GpuVerdict.G0c.QtiTrials.parse(b.toString());
    ps.run.spawns = 1;
    ps.mode = mode;
    ps.meta = meta;
    return ps;
  }

  static void qtiFlow() {
    // 梯子解析：B 没有 E = 死在里面；dead 盖上去；坏行不抛
    String lt = "L p.self B\nL p.self E ok 0 0 - 12 -\nL c.self B\nL c.self E ok 0 0 3f3f3f3f 20 -\nL c.imp B\nL c.imp E okv1 0 0 41414141 30 -\nL c.nocl B\n"
        + "L junk B\nL c.dma B x\nL c.lock E lock 3000 0 - 5 x\ngarbage\n";
    GpuVerdict.G0c.QtiLadder l = GpuVerdict.G0c.QtiLadder.parse(lt, null);
    int rSelf = GpuVerdict.G0c.rungId("p.self"), rImp = GpuVerdict.G0c.rungId("c.imp"), rNocl = GpuVerdict.G0c.rungId("c.nocl");
    ok(l.st[rSelf].equals("ok") && l.st[rImp].equals("okv1") && l.openRung == rNocl, "梯子解析：" + l.st[rSelf] + l.st[rImp] + l.openRung);
    ok(l.px[GpuVerdict.G0c.rungId("c.self")].equals("3f3f3f3f"), "梯子 px");
    String[] dead = new String[GpuVerdict.G0c.NRG];
    dead[rNocl] = "crash";
    l = GpuVerdict.G0c.QtiLadder.parse(lt, dead);
    ok(l.st[rNocl].equals("crash"), "死亡盖在没有 E 的级上");
    ok(GpuVerdict.G0c.QtiLadder.parse(null, null).openRung == -1 && GpuVerdict.G0c.QtiLadder.parse("L c.imp E ok\n\0\n", null).st[rImp].isEmpty(), "梯子坏输入");

    // 整个流程：梯子 + A（gl 级）+ Q（lock 级）
    GpuVerdict.G0c.QtiFlow f = new GpuVerdict.G0c.QtiFlow();
    f.prodText = "G0 PASS qti.prod alloc=ok layout=ok pid=100\nG0 INFO qti.prodq alloc=ok usage=0x333\n";
    f.ladderText = lt + "G0 INFO qti.gl.open.cons egl=3000 gl=0 v=1\nG0 INFO qti.gl.c.imp.v1 st=okv1 px=41414141\n";
    f.ladder = GpuVerdict.G0c.QtiLadder.parse(f.ladderText, dead);
    f.ladSpawns = 3;
    f.ladCrashes = 1;
    f.a = allOkPass(GpuVerdict.G0c.UM_IMPORT, "");
    f.q = allOkPass(GpuVerdict.G0c.UM_LOCK | GpuVerdict.G0c.MODE_QPLAN, "");
    List<String> out = GpuVerdict.G0c.qtiLines(f);
    java.util.Set<String> ids = new java.util.HashSet<>();
    boolean dup = false, lad = false, diag = false, evid = false, av = false, qv = false, rung = false, verdict = false;
    for (String ln : out) {
      ok(ln.startsWith("G0 ") && ln.length() <= 200, "flow 行格式 " + ln);
      String id = ln.split(" ")[2];
      if (!ids.add(id)) dup = true;
      if (id.equals("qti.lad")) lad = true;
      if (id.equals("qti.diag")) diag = true;
      if (id.equals("qti.evid")) evid = true;
      if (id.equals("qti.a.verdict")) av = true;
      if (id.equals("qti.q.verdict")) qv = true;
      if (id.startsWith("qti.rung.")) rung = true;
      if (id.equals("qti.verdict")) verdict = true;
      ok(!id.startsWith("qti.q.t.") || !ln.contains(" r=OK"), "Q 遍只写非 OK 试验：" + ln);
    }
    ok(!dup, "行 id 不重复（parse 会合并同 id）：" + out);
    ok(lad && diag && evid && av && qv && rung && verdict, "flow 行齐全：" + out);
    GpuVerdict.G0c.Result r = decide(fixtureWith(out));
    ok(r.qtiLevel != null && r.qtiStrength != null && r.qtiPass != null, "Result 有 level/strength/pass");
    ok(r.qtiLadder, "Result 认得梯子");
    ok(r.qtiCause != null && !r.qtiCause.isEmpty(), "Result 有 diag：" + r.qtiCause);

    // A 在 import 级全 OK = 弱；Q 的 lock 级通过也不会让合并变强
    ok(!r.qtiStrength.equals("strong"), "import/lock 级接受不能是 strong：" + r.qtiStrength);
    ok(r.qti.equals("ACCEPTS_REWRITE") || r.qti.length() > 0, "有判决");

    // 没有梯子（QTI-only 之外的旧路径）和没有 Q 都不抛
    f.q = null;
    f.ladder = null;
    f.ladderText = "";
    out = GpuVerdict.G0c.qtiLines(f);
    ok(!out.isEmpty(), "无梯子无 Q 也有输出");
    for (String ln : out) ok(ln.length() <= 200, "行长 " + ln);
    ok(GpuVerdict.G0c.qtiLines((GpuVerdict.G0c.QtiFlow) null) != null, "null flow 不抛");
  }

  static void qtiOnly() {
    GpuVerdict.G0c.QtiFlow f = new GpuVerdict.G0c.QtiFlow();
    f.prodText = "G0 PASS qti.prod alloc=ok layout=ok pid=100\n";
    f.a = allOkPass(GpuVerdict.G0c.UM_IMPORT, "");
    List<String> ql = GpuVerdict.G0c.qtiLines(f);
    List<String> body = new ArrayList<>();
    body.add("G0 INFO g0c.preflight mem_total_mb=16000 sdk=36");
    body.add("G0 PASS g0c.stage.qti spawns=1 crashes=0 timeouts=0 ms=900");
    body.addAll(ql);
    body.add("G0 INFO g0cq.run scope=qti_only ms=1000");
    String qtxt = String.join("\n", body) + "\nG0 done checks=1 pass=1 fail=0 skip=0\n";
    Map<String, GpuVerdict.Rec> m = GpuVerdict.parse(qtxt);
    GpuVerdict.G0c.Result r = GpuVerdict.G0c.decide(m);
    String sum = GpuVerdict.G0c.qtiOnlySummary(m, r, "dev");
    ok(sum.contains("QTI 句柄单项测试") && sum.contains("QTI 句柄：") && !sum.contains("null"), "单项结果文字：" + sum);
    ok(GpuVerdict.G0c.qtiOnlySummary(null, r, null) != null && GpuVerdict.G0c.qtiOnlySummary(new java.util.LinkedHashMap<String, GpuVerdict.Rec>(), r, "").length() > 0, "单项文字空输入不抛");
    // 并进全量：qti.* 换成单项的，其余保留；旧的 g0c.verdict 不留
    List<String> full = fixture("G0 INFO g0c.verdict gate=X qti=OLD");
    String merged = GpuVerdict.G0c.mergeQtiOnly(String.join("\n", full), qtxt);
    Map<String, GpuVerdict.Rec> mm = GpuVerdict.parse(merged);
    ok(mm.containsKey("trace.g0c.gl") && mm.containsKey("vk.dev") && mm.containsKey("lib.abi.sum"), "全量的别的块保留");
    ok(!mm.containsKey("g0c.verdict") && mm.containsKey("qti.a.verdict") && mm.containsKey("g0cq.run"), "qti 行换成单项的");
    ok(mm.get("qti.verdict").get("reason").length() > 0 && !mm.get("qti.verdict").get("verdict").equals("ACCEPTS_REWRITE") || mm.get("qti.verdict").get("level").equals("import"), "合并后的 qti.verdict 是单项的：" + mm.get("qti.verdict"));
    GpuVerdict.G0c.Result rm = GpuVerdict.G0c.decide(mm);
    ok(!rm.abi.equals("SKIP") || rm.abi.equals("OK"), "合并后别的块照常判");
    ok(GpuVerdict.G0c.mergeQtiOnly("G0 PASS x.y a=1\n", "").equals("G0 PASS x.y a=1\n") && GpuVerdict.G0c.mergeQtiOnly(null, null).isEmpty(), "空单项原样返回");
    ok(!GpuVerdict.G0c.mergeQtiOnly("", qtxt).isEmpty() && GpuVerdict.G0c.mergeQtiOnly("", qtxt).contains("qti.verdict"), "没有全量只有单项");
    // 单项被跳过（只有 SKIP 阶段行、没有 qti.prod / qti.a.verdict）：不覆盖已有的好结果
    String skipped = "G0 INFO g0c.preflight sdk=36\nG0 SKIP g0c.stage.qti reason=thermal\nG0 done checks=1 pass=0 fail=0 skip=1\n";
    ok(!GpuVerdict.G0c.qtiStageRan(skipped) && GpuVerdict.G0c.qtiStageRan(qtxt), "qtiStageRan 区分跑了 / 没跑");
    String keep = String.join("\n", full);
    ok(GpuVerdict.G0c.mergeQtiOnly(keep, skipped).equals(keep), "跳过的单项不替换全量里的 qti 行");
  }

  static List<String> fixtureWith(List<String> qtiLines) {
    List<String> l = fixture("-qti.verdict");
    l.addAll(l.size() - 1, qtiLines);
    return l;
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
      // 本例带崩溃，合并后 reason 为 unsafe；post_alloc_failed 留在 A 轮自己的判决行里
      if (l.contains(" qti.a.verdict ") && l.contains("reason=post_alloc_failed") && !l.contains("ACCEPTS_REWRITE")) postFail = true;
      if (l.contains(" qti.verdict ") && l.contains("ACCEPTS_REWRITE")) postFail = false;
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

  /** v120：NO_ID_INTS 正面标签（总览 / 中文说明 / 注意事项 / 三个级别 / 旧日志） */
  static void noIdInts() {
    String[] lvs = {"gl", "lock", "import"};
    String[] stg = {"weak", "weak", "weak"};  // 强度恒 weak：证据只有「对照通过」，不比同级 ACCEPTS 的弱档强
    for (int i = 0; i < 3; i++) {
      GpuVerdict.G0c.Result r = decide(fixture("G0 INFO qti.verdict verdict=NO_ID_INTS reason=no_id_ints strong=0 rejects=none level=" + lvs[i] + " strength=" + stg[i] + " pass=a"));
      ok(r.qti.equals("NO_ID_INTS") && r.qtiLevel.equals(lvs[i]) && r.qtiStrength.equals(stg[i]) && !r.qtiStrong, "NO_ID_INTS 解析 " + lvs[i] + "：" + r.qti + r.qtiLevel + r.qtiStrength);
      ok(r.gate.equals("G0C_COMPLETE"), "NO_ID_INTS 算跑完：" + r.gate);
      String ov = GpuVerdict.G0c.overview(r);
      ok(ov.contains("QTI=NO_ID_INTS(" + lvs[i] + "/" + stg[i] + ")"), "overview：" + ov);
      String zh = GpuVerdict.G0c.qtiZh(r);
      ok(zh.contains("没认出") && zh.contains("可能不需要改写") && zh.contains("E1 验证"), "qtiZh 写「没认出」而不是「没有」：" + zh);
      ok(!zh.contains("无需改写") && !zh.contains("没有需要改写") && !zh.contains("只剩 fd 的翻译：") && !zh.contains("读写已经通过") && !zh.contains("没有结论"), "qtiZh 不把没找到写成没有：" + zh);
      ok(zh.contains("启发式") && zh.contains("fd"), "qtiZh 保留启发式 / fd：" + zh);
      if (i == 0) ok(zh.contains("GPU 读写通过"), "gl 级才说 GPU 读写：" + zh);
      if (i == 1) ok(zh.contains("CPU 读出固定像素") && zh.contains("没有验证 GPU") && !zh.contains("GPU 读写通过"), "lock 级只说 CPU 读固定像素：" + zh);
      if (i == 2) ok(zh.contains("只到「导入」") && !zh.contains("读写通过") && !zh.contains("读出固定像素"), "import 级强调只到导入、不说读写：" + zh);
      boolean noConcl = false;
      for (String w : r.warnings) if (w.contains("QTI 没有结论")) noConcl = true;
      ok(!noConcl, "warnings 不含「QTI 没有结论」：" + r.warnings);
      boolean note = false;
      for (String w : r.notes) if (w.contains("pid/id 样整数")) note = true;
      ok(note, "notes 里有一条记录：" + r.notes);
      String sum = GpuVerdict.G0c.summary(GpuVerdict.parse(String.join("\n", fixture("G0 INFO qti.verdict verdict=NO_ID_INTS reason=no_id_ints strong=0 rejects=none level=" + lvs[i] + " strength=" + stg[i] + " pass=a"))), r, "d");
      ok(sum.contains("△ ") && !sum.contains("✓ QTI") && sum.contains("NO_ID_INTS"), "summary 标记恒为 △（启发式「没找到」不给 ✓）" + lvs[i]);
    }
    // 缺 level 字段（旧日志 / `-`）：不给正面结论
    GpuVerdict.G0c.Result rl = decide(fixture("G0 INFO qti.verdict verdict=NO_ID_INTS reason=no_id_ints strong=0 rejects=none level=- strength=weak pass=a"));
    ok(GpuVerdict.G0c.qtiZh(rl).contains("没有可靠结论") || GpuVerdict.G0c.qtiZh(rl).contains("没认出"), "缺级别不给 gl 路径的正面句：" + GpuVerdict.G0c.qtiZh(rl));
    // A 的 gl 级证据被 Q 的 lock 级结论盖住时，段落里补一句
    GpuVerdict.G0c.Result rq = decide(fixture("G0 INFO qti.verdict verdict=ACCEPTS_REWRITE reason=none strong=0 rejects=none level=lock strength=medium pass=q",
        "G0 INFO qti.evid use_a=glr use_q=lock lvl_a=gl lvl_q=lock"));
    String para = GpuVerdict.G0c.qtiParagraphZh(new java.util.HashMap<>(), rq);
    ok(para.contains("GPU 缓冲那一遍的级别是 gl"), "pass=q 且 lvl_a > lvl_q 时补一句：" + para);
    // 旧日志没有 strength / level 字段：强度按 weak 兜底
    GpuVerdict.G0c.Result r = decide(fixture("G0 INFO qti.verdict verdict=NO_ID_INTS reason=no_id_ints strong=0 rejects=none"));
    ok(r.qti.equals("NO_ID_INTS") && r.qtiStrength.equals("weak"), "无 strength 字段兜底 weak：" + r.qtiStrength);
    // v119 的旧日志（INCONCLUSIVE + no_id_ints）：仍按「没有结论」显示，不回溯
    r = decide(fixture("G0 INFO qti.verdict verdict=INCONCLUSIVE reason=no_id_ints strong=0 rejects=none"));
    String zh = GpuVerdict.G0c.qtiZh(r);
    ok(r.qti.equals("INCONCLUSIVE") && zh.contains("没有结论") && zh.contains("弱利好") || zh.contains("没有结论"), "旧日志仍显示没有结论：" + zh);
    // 其它判决的总览没有被动到
    ok(GpuVerdict.G0c.overview(decide(fixture())).contains("QTI=ACCEPTS_REWRITE"), "ACCEPTS 总览不变");
    // qtiVerdict 直接调用：预算没做完仍 INCONCLUSIVE（顺序）；REJECTS 优先
    GpuVerdict.G0c.QtiIn in = new GpuVerdict.G0c.QtiIn();
    in.prodOk = true;
    in.ctrl1 = in.ctrl2 = GpuVerdict.G0c.R_OK;
    in.xproc = true;
    in.relPlanned = 17;
    in.relDone = 17;
    in.useMode = GpuVerdict.G0c.UM_IMPORT;
    GpuVerdict.G0c.QtiOut o = GpuVerdict.G0c.qtiVerdict(in);
    ok(o.verdict.equals("NO_ID_INTS") && o.reason.equals("no_id_ints") && o.level == GpuVerdict.G0c.L_IMPORT && o.strength.equals("weak") && !o.strong, "qtiVerdict import 级：" + o.verdict + o.strength);
    in.useMode = GpuVerdict.G0c.UM_GLR;
    o = GpuVerdict.G0c.qtiVerdict(in);
    ok(o.verdict.equals("NO_ID_INTS") && o.level == GpuVerdict.G0c.L_GL && o.strength.equals("weak") && !o.strong, "qtiVerdict gl 级强度也是 weak：" + o.strength);
    in.xproc = false;  // NO_ID_INTS 不看 xproc（真实消费者恒为独立进程；防御性）
    o = GpuVerdict.G0c.qtiVerdict(in);
    ok(o.verdict.equals("NO_ID_INTS"), "xproc=0 + 无整数：判决不看 xproc：" + o.verdict);
    in.xproc = true;
    in.magDone = 3;
    in.magOk = 3;  // 魔数改写全被接受也不降级（没有整数、没有改写对象，强度本来就是 weak）
    o = GpuVerdict.G0c.qtiVerdict(in);
    ok(o.verdict.equals("NO_ID_INTS") && o.strength.equals("weak"), "魔数全被接受 + 无整数：仍 weak：" + o.verdict + o.strength);
    in.relDone = 11;
    o = GpuVerdict.G0c.qtiVerdict(in);
    ok(o.verdict.equals("INCONCLUSIVE") && o.reason.equals("budget"), "预算没做完仍 INCONCLUSIVE：" + o.verdict + o.reason);
    // 两遍合并：A 做了但没结论（budget / too_few / produce_failed / layout），Q 的「没找到」不能翻成正面；A 没做才用 Q
    GpuVerdict.G0c.QtiOut qn = new GpuVerdict.G0c.QtiOut();
    qn.verdict = "NO_ID_INTS";
    qn.reason = "no_id_ints";
    qn.strength = "weak";
    qn.level = GpuVerdict.G0c.L_LOCK;
    for (String rs : new String[] {"budget", "too_few", "produce_failed", "layout"}) {
      GpuVerdict.G0c.QtiOut ai = new GpuVerdict.G0c.QtiOut();
      ai.reason = rs;
      ai.level = GpuVerdict.G0c.L_GL;
      GpuVerdict.G0c.QtiComb cb = GpuVerdict.G0c.qtiCombine(ai, qn);
      ok(cb.verdict.equals("INCONCLUSIVE") && cb.reason.equals(rs), "A " + rs + " + Q NO_ID_INTS -> INCONCLUSIVE：" + cb.verdict + cb.reason);
    }
    GpuVerdict.G0c.QtiComb cq = GpuVerdict.G0c.qtiCombine(null, qn);
    ok(cq.verdict.equals("NO_ID_INTS") && cq.pass.equals("q") && cq.strength.equals("weak"), "A 没做 + Q NO_ID_INTS -> NO_ID_INTS pass=q：" + cq.verdict + cq.pass);
  }

  public static void main(String[] args) {
    complete();
    states();
    quota();
    qtiVectors();
    qtiCombineVectors();
    trials();
    qtiLines();
    qtiFlow();
    qtiOnly();
    noIdInts();
    robust();
    regression();
    System.out.println("GpuVerdictG0cTest: " + pass + " 通过，" + fail + " 失败");
    if (fail > 0) System.exit(1);
  }
}
