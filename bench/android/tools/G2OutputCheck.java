package com.xycs.vmbench;

import java.io.BufferedReader;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 客户机自检程序（android/gpu/kgslpt-selftest.c）真实输出的解析测试：把程序在 host 上（假转发层 / 无设备 / --format-test）打出的文本喂给
 * {@link LogDigest.G2}，看摘要里的结论和程序自己的 done 行对得上。由 android/gpu/check-kgslpt-selftest.sh 调用（不用 JUnit，不用 Android）。
 *
 * <pre>
 * javac -encoding UTF-8 -d /tmp/g2out app/src/main/java/com/xycs/vmbench/{LogDigest,HostProcs,SlideLog}.java app/src/main/java/com/xycs/vmbench/GpuVerdict.java tools/G2OutputCheck.java
 * java -cp /tmp/g2out com.xycs.vmbench.G2OutputCheck PASS 输出1.txt FAIL 输出2.txt SKIP 输出3.txt ...   # 每对：期望的 gate() 和文件
 * </pre>
 * 每个文件都检查：每个 G2 行（加上 App 的 "[ 41.2] " 时间戳之后）都被收进去；done 行的计数 = 收到的步骤行的计数；
 * 摘要整节 <= 2600 字。
 */
public final class G2OutputCheck {
  private G2OutputCheck() {}

  static int fail;

  static void ok(boolean c, String what) {
    if (!c) {
      fail++;
      System.out.println("  失败：" + what);
    }
  }

  public static void main(String[] args) throws Exception {
    System.setOut(new java.io.PrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.out), true, "UTF-8"));
    if (args.length == 0 || args.length % 2 != 0) {
      System.out.println("用法：G2OutputCheck <PASS|FAIL|SKIP|INCOMPLETE> <文件> ...");
      System.exit(2);
    }
    for (int k = 0; k < args.length; k += 2) {
      String want = args[k], file = args[k + 1];
      List<String> lines = new ArrayList<>();
      try (BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
        String l;
        while ((l = r.readLine()) != null) lines.add(l);
      }
      // 摘要读到的是带时间戳的行；这里的 G2 收集器收的是已经去掉时间戳的正文，所以直接喂行本身，再用 Builder 路径喂带时间戳的版本
      LogDigest.G2 g = new LogDigest.G2();
      int pass = 0, failN = 0, skip = 0, steps = 0;
      for (String l : lines) {
        g.add(l);
        String[] t = l.split(" ");
        if (t.length >= 3 && t[0].equals("G2") && !t[1].equals("done")) {
          steps++;
          if (t[2].equals("PASS")) pass++;
          else if (t[2].equals("FAIL")) failN++;
          else if (t[2].equals("SKIP")) skip++;
        }
      }
      String name = file.substring(file.lastIndexOf('/') + 1);
      ok(g.gate().equals(want), name + "：gate()=" + g.gate() + "，期望 " + want);
      ok(steps > 0 && lines.get(lines.size() - 1).equals("G2 done pass=" + pass + " fail=" + failN + " skip=" + skip), name + "：done 行与步骤行计数一致");
      ok(g.passCount() == pass && g.failCount() == failN && g.skipCount() == skip, name + "：G2 的计数 " + g.passCount() + "/" + g.failCount() + "/" + g.skipCount() + " 对得上");
      String sec = g.section();
      ok(sec != null && sec.length() <= LogDigest.G2.G2_BUDGET, name + "：节存在且 <= 2600 字");
      // 带时间戳走 Builder 路径（整份摘要）
      List<String> stamped = new ArrayList<>();
      for (String l : lines) stamped.add("[ 41.2] " + l);
      String dg = LogDigest.digest(stamped, "dev", null);
      ok(dg.contains("==G2 自检=="), name + "：摘要里有 G2 自检一节");
      System.out.println(name + "：gate=" + g.gate() + " 通过 " + g.passCount() + " 失败 " + g.failCount() + " 跳过 " + g.skipCount());
    }
    System.out.println(fail == 0 ? "G2OutputCheck PASSED 全部通过" : "G2OutputCheck FAILED 有失败：" + fail);
    if (fail != 0) System.exit(1);
  }
}
