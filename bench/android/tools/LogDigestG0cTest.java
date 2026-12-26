package com.xycs.vmbench;

import java.util.ArrayList;
import java.util.List;

/**
 * LogDigest.GpuC（摘要里「GPU 直通 G0C」一段）的测试：普通 main 程序，不用 JUnit，不用 Android。数据全是编的。
 *
 * <pre>
 * cd bench/android
 * javac -encoding UTF-8 -d /tmp/g0ct app/src/main/java/com/xycs/vmbench/{GpuVerdict,LogDigest,HostProcs,SlideLog,RunMode,PerfCompare,GuestGeometry}.java tools/GpuVerdictTest.java tools/GpuVerdictG0cTest.java tools/LogDigestG0cTest.java
 * java -cp /tmp/g0ct com.xycs.vmbench.LogDigestG0cTest
 * </pre>
 */
public final class LogDigestG0cTest {
  static int pass, fail;

  static void ok(boolean cond, String what) {
    if (cond) {
      pass++;
    } else {
      fail++;
      System.out.println("  失败：" + what);
    }
  }

  static String join(List<String> l) {
    return String.join("\n", l);
  }

  static LogDigest.GpuC load(String raw) {
    LogDigest.GpuC g = new LogDigest.GpuC();
    g.set(raw);
    return g;
  }

  static int count(String s, String sub) {
    int n = 0, i = 0;
    while ((i = s.indexOf(sub, i)) >= 0) {
      n++;
      i += sub.length();
    }
    return n;
  }

  public static void main(String[] args) {
    List<String> fx = GpuVerdictG0cTest.fixture();
    String raw = join(fx);

    // 没数据 → null
    ok(new LogDigest.GpuC().section(LogDigest.GPU_C_BUDGET) == null, "空 → null");
    ok(load(null).section(LogDigest.GPU_C_BUDGET) == null, "null → null");
    ok(load("没有 G0 行\nabc").section(LogDigest.GPU_C_BUDGET) == null, "无 G0 行 → null");
    // G0A 的输出：不放空标题
    StringBuilder a = new StringBuilder();
    for (String s : GpuVerdictTest.BASE) a.append(s).append('\n');
    ok(load(a.toString()).section(LogDigest.GPU_C_BUDGET) == null, "G0A 输入 → null");

    // 完整夹具
    LogDigest.GpuC g = load(raw);
    ok(!g.isEmpty(), "非空");
    String sec = g.section(LogDigest.GPU_C_BUDGET);
    ok(sec != null && sec.startsWith("==GPU 直通 G0C==\n"), "标题");
    if (sec == null) {
      System.out.println("GpuC 段为 null，后面的检查跳过");
      System.exit(1);
    }
    ok(sec.length() <= LogDigest.GPU_C_BUDGET + 40, "总长 ≤ 预算+40：" + sec.length());
    for (String t : new String[] {"每帧调用 N", "显存对象 BO", "Vulkan", "库 ABI", "QTI 句柄"}) ok(sec.contains("--" + t + "--"), "块 " + t);
    // 标题行之外不能再出现「==」（会被解析成新的段）
    ok(sec.indexOf("==", 3) < 0 || sec.substring(sec.indexOf('\n')).indexOf("==") < 0, "正文没有 ==");
    ok(sec.contains("G0C="), "有总览");

    // 每块上限
    int[] caps = {1000, 550, 800, 850, 650};
    String[] titles = {"每帧调用 N", "显存对象 BO", "Vulkan", "库 ABI", "QTI 句柄"};
    for (int i = 0; i < 5; i++) {
      int st = sec.indexOf("--" + titles[i] + "--\n");
      int en = i + 1 < 5 ? sec.indexOf("--" + titles[i + 1] + "--\n") : sec.length();
      ok(st >= 0 && en > st && en - st <= caps[i] + 40, "块 " + titles[i] + " 长度 " + (en - st) + " ≤ " + caps[i]);
    }

    // 预算很小：不炸，有标题
    // 可选段合起来的预算：流畅度 11500 + 现场 2500 都在时，两个 GPU 段被压小，基础摘要至少 8000 字；单独存在时不压
    int[] b0 = LogDigest.gpuBudgets(0, 0, 3000, 3000);
    ok(b0[0] == LogDigest.GPU_BUDGET && b0[1] == LogDigest.GPU_C_BUDGET, "放得下：原预算");
    int[] b1 = LogDigest.gpuBudgets(2500, 11500, 4600, 4400);
    ok(b1[0] >= 1000 && b1[1] >= 1000 && b1[0] + b1[1] <= Math.max(2000, LogDigest.MAX_CHARS - 8000 - 2500 - 11500) + 1000, "全都在：两个 GPU 段被压小 " + b1[0] + "," + b1[1]);
    int[] b2 = LogDigest.gpuBudgets(2500, 0, 0, 4400);
    ok(b2[1] >= 1000 && b2[1] <= LogDigest.GPU_C_BUDGET, "只有 G0C：" + b2[1]);
    String smallB = load(raw).section(b1[1]);
    ok(smallB != null && smallB.length() <= b1[1] + 400, "压小后的 G0C 段长度 " + (smallB == null ? -1 : smallB.length()) + " 预算 " + b1[1]);
    String small = g.section(600);
    ok(small != null && small.startsWith("==GPU 直通 G0C=="), "小预算仍有标题");
    ok(g.section(0) != null, "预算 0 不抛");

    // FAIL / SKIP 排在前面
    List<String> bad = GpuVerdictG0cTest.fixture("G0 FAIL trace.g0c.vk reason=no_vulkan", "G0 FAIL g0c.stage.qti reason=timeout", "-qti.verdict");
    String sb = load(join(bad)).section(LogDigest.GPU_C_BUDGET);
    ok(sb != null && sb.contains("G0C=") && (sb.contains("部分") || sb.contains("PARTIAL") || sb.contains("没跑完")), "失败时总览说部分：" + (sb == null ? "null" : sb.substring(0, Math.min(200, sb.length()))));
    if (sb != null) {
      int iq = sb.indexOf("--QTI 句柄--");
      ok(iq > 0 && sb.indexOf("qti", iq) > 0 || sb.indexOf("QTI", iq) > 0, "QTI 块有内容");
    }

    // 新版 QTI 流程（梯子 + A + Q）：摘要里有梯子 / 诊断 / 证据，原始试验行和 qti.gl.* 不进摘要，仍在预算内
    {
      GpuVerdict.G0c.QtiFlow ff = new GpuVerdict.G0c.QtiFlow();
      ff.prodText = "G0 PASS qti.prod alloc=ok layout=ok pid=100\n";
      ff.ladderText = "L c.imp B\nL c.imp E img 3000 0 - 5 x\nG0 INFO qti.gl.c.imp.v0 st=img\n";
      ff.ladder = GpuVerdict.G0c.QtiLadder.parse(ff.ladderText, null);
      ff.a = GpuVerdictG0cTest.allOkPass(GpuVerdict.G0c.UM_IMPORT, "");
      List<String> fl = GpuVerdictG0cTest.fixtureWith(GpuVerdict.G0c.qtiLines(ff));
      String sf = load(join(fl)).section(LogDigest.GPU_C_BUDGET);
      ok(sf != null && sf.length() <= LogDigest.GPU_C_BUDGET + 400, "流程摘要长度");
      if (sf != null) {
        int iq = sf.indexOf("--QTI 句柄--");
        ok(iq > 0, "有 QTI 块");
        ok(sf.indexOf("qti.t.0") < 0 && sf.indexOf("qti.q.t.") < 0 && sf.indexOf("qti.gl.") < 0, "原始试验行 / GL 行不进摘要");
        ok(sf.indexOf("梯子", iq) > 0 || sf.indexOf("c.imp", iq) > 0, "摘要有梯子信息：" + sf.substring(iq, Math.min(sf.length(), iq + 600)));
      }
    }

    // 清洗：非 ASCII 控制字符、== 拆开
    List<String> dirty = GpuVerdictG0cTest.fixture("G0 INFO vk.chk.e0 present=20 miss=VK_a==b\u0001\u0007,VK_c");
    String sd = load(join(dirty)).section(LogDigest.GPU_C_BUDGET);
    ok(sd != null, "脏数据不抛");
    if (sd != null) {
      ok(sd.indexOf('\u0001') < 0 && sd.indexOf('\u0007') < 0, "控制字符被清掉");
      ok(sd.substring(sd.indexOf('\n')).indexOf("==") < 0, "== 被拆开");
    }

    // 旧版本标记 / 时间
    LogDigest.GpuC g2 = load(raw);
    g2.setMeta("2026-12-14 10:00", true);
    String s2 = g2.section(LogDigest.GPU_C_BUDGET);
    ok(s2 != null && s2.contains("旧版本") && s2.contains("2026-12-14 10:00"), "旧版本和时间");
    g2.setMeta("2026-12-14 10:00", false);
    ok(!g2.section(LogDigest.GPU_C_BUDGET).contains("旧版本"), "不是旧版本就不标");
    g2.set(raw);
    ok(!g2.section(LogDigest.GPU_C_BUDGET).contains("2026-12-14"), "set 清掉 meta");

    // 1500 行输入：不抛，不超预算
    List<String> big = GpuVerdictG0cTest.fixture();
    for (int i = 0; i < 1500; i++) big.add(big.size() - 1, "G0 INFO trace.frame.gl.cmd." + String.format("%02d", i % 40) + " cmd=CMD" + i + " per_p50=" + i + " pad=" + "x".repeat(60));
    String sbig = load(join(big)).section(LogDigest.GPU_C_BUDGET);
    ok(sbig != null && sbig.length() <= LogDigest.GPU_C_BUDGET + 40, "1500 行：" + (sbig == null ? -1 : sbig.length()));
    // 超长一行
    String sl = load(join(GpuVerdictG0cTest.fixture("G0 INFO vk.ext.n dev_n=100 inst_n=20 junk=" + "y".repeat(5000)))).section(LogDigest.GPU_C_BUDGET);
    ok(sl != null && sl.length() <= LogDigest.GPU_C_BUDGET + 40, "超长一行");

    // 乱码全是垃圾
    try {
      LogDigest.GpuC gg = load("G0 \nG0 PASS\nG0 INFO trace.frame.gl.steady n=-1 nk_p95=zz\nG0 FAIL g0c.stage.abi\n\u0000G0 PASS x");
      gg.section(LogDigest.GPU_C_BUDGET);
      ok(true, "");
    } catch (Throwable e) {
      ok(false, "垃圾输入抛：" + e);
    }

    // clear
    g.clear();
    ok(g.isEmpty() && g.section(LogDigest.GPU_C_BUDGET) == null, "clear");

    System.out.println("LogDigestG0cTest: " + pass + " 通过，" + fail + " 失败");
    if (fail > 0) System.exit(1);
  }
}
