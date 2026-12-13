package com.xycs.vmbench;

/**
 * GuestGeometry（客户机尺寸、密度、视图比例、触摸映射）的测试：
 * javac -encoding UTF-8 -d /tmp/gg app/src/main/java/com/xycs/vmbench/GuestGeometry.java tools/GuestGeometryTest.java
 * java -cp /tmp/gg com.xycs.vmbench.GuestGeometryTest
 */
public final class GuestGeometryTest {
  static int fail;

  static void eq(Object got, Object want, String what) {
    if (!String.valueOf(got).equals(String.valueOf(want))) {
      fail++;
      System.out.println("FAIL " + what + ": got " + got + ", want " + want);
    }
  }

  static String s(int[] a) { return a[0] + "x" + a[1]; }

  static void ok(boolean c, String what) {
    if (!c) { fail++; System.out.println("FAIL " + what); }
  }

  public static void main(String[] args) {
    // 1. PJZ110
    eq(s(GuestGeometry.guestSize(1264, 2780, 0)), "720x1584", "pjz q0");
    eq(s(GuestGeometry.guestSize(1264, 2780, 1)), "896x1970", "pjz q1");
    eq(s(GuestGeometry.guestSize(1264, 2780, 2)), "1080x2376", "pjz q2");
    eq(s(GuestGeometry.guestSize(1264, 2780, 3)), "1264x2780", "pjz q3");
    for (int q = 0; q < 4; q++)
      eq(s(GuestGeometry.guestSize(2780, 1264, q)), s(GuestGeometry.guestSize(1264, 2780, q)), "landscape input q" + q);
    // 2. 1080x2340
    eq(s(GuestGeometry.guestSize(1080, 2340, 0)), "720x1560", "1080 q0");
    eq(s(GuestGeometry.guestSize(1080, 2340, 3)), "1080x2340", "1080 q3");
    // 3. 超大屏
    int[] big = GuestGeometry.guestSize(1440, 3200, 3);
    eq(s(big), "1288x2862", "1440x3200 q3");
    ok((long) big[0] * big[1] <= 3_700_000L && big[0] % 8 == 0 && big[1] % 2 == 0, "1440x3200 q3 limits");
    // 4. 性质
    int cnt = 0;
    for (int hw = 480; hw <= 1600; hw += 8) {
      for (double k = 1.7; k <= 2.3001; k += 0.05) {
        int hh = (int) Math.round(hw * k);
        for (int q = 0; q < 4; q++) {
          int[] g = GuestGeometry.guestSize(hw, hh, q);
          int[] g2 = GuestGeometry.guestSize(hh, hw, q);
          long cap = q == 3 ? 3_700_000L : 2_700_000L;
          String t = hw + "x" + hh + " q" + q + " -> " + s(g);
          double pr = (double) hw / hh;
          cnt++;
          if (g[0] % 8 != 0) { fail++; System.out.println("FAIL W%8 " + t); }
          if (g[1] % 2 != 0) { fail++; System.out.println("FAIL H even " + t); }
          if ((long) g[0] * g[1] > cap) { fail++; System.out.println("FAIL cap " + t); }
          if (Math.abs((double) g[0] / g[1] - pr) / pr > 0.002) { fail++; System.out.println("FAIL aspect " + t); }
          if (g[0] > Math.min(hw, 2048)) { fail++; System.out.println("FAIL W<=pw " + t); }
          if (!s(g).equals(s(g2))) { fail++; System.out.println("FAIL orientation " + t); }
        }
      }
    }
    ok(cnt > 1000, "property count " + cnt);
    // 5. 异常
    eq(s(GuestGeometry.guestSize(0, 2340, 0)), s(GuestGeometry.guestSize(1080, 2340, 0)), "bad host w");
    eq(s(GuestGeometry.guestSize(1080, -1, 2)), s(GuestGeometry.guestSize(1080, 2340, 2)), "bad host h");
    eq(s(GuestGeometry.guestSize(1264, 2780, -3)), s(GuestGeometry.guestSize(1264, 2780, 0)), "q low clamp");
    eq(s(GuestGeometry.guestSize(1264, 2780, 99)), s(GuestGeometry.guestSize(1264, 2780, 3)), "q high clamp");
    // 6. dpi
    eq(GuestGeometry.dpiFor(480, 1264, 2780, 720), 272, "dpi pjz");
    eq(GuestGeometry.dpiFor(420, 1080, 2340, 720), 280, "dpi 1080");
    eq(GuestGeometry.dpiFor(420, 1080, 2340, 1080), 420, "dpi native");
    eq(GuestGeometry.dpiFor(0, 1080, 2340, 720), 280, "dpi host<=0");
    eq(GuestGeometry.dpiFor(2000, 1080, 2340, 1080), 640, "dpi clamp hi");
    eq(GuestGeometry.dpiFor(10, 1080, 2340, 256), 120, "dpi clamp lo");
    for (int d = 160; d <= 640; d += 10) {
      int v = GuestGeometry.dpiFor(d, 1264, 2780, 900);
      ok(v % 4 == 0 && v >= 120 && v <= 640, "dpi sane " + d + " -> " + v);
    }
    // 7. fitView
    eq(s(GuestGeometry.fitView(1264, 2780, 720, 1584, 0.015)), "1264x2780", "fit full");
    eq(s(GuestGeometry.fitView(2780, 1264, 720, 1584, 0.015)), "574x1264", "fit landscape");
    eq(s(GuestGeometry.fitView(1264, 2780, 720, 1280, 0.015)), "1264x2247", "fit old 9:16");
    eq(s(GuestGeometry.fitView(1263, 2780, 720, 1584, 0.0)), "1263x2778", "fit tol0");
    eq(s(GuestGeometry.fitView(0, 0, 720, 1584, 0.015)), "0x0", "fit zero");
    eq(s(GuestGeometry.fitView(100, 100, 0, 0, 0.015)), "100x100", "fit bad guest");
    eq(s(GuestGeometry.fitView(-5, 100, 720, 1584, 0.0)), "0x100", "fit negative");
    // 8. touch
    eq(GuestGeometry.touch(0, 1264), 0, "touch 0");
    eq(GuestGeometry.touch(1264, 1264), 32767, "touch max");
    eq(GuestGeometry.touch(632, 1264), 16384, "touch mid");
    eq(GuestGeometry.touch(-5, 1264), 0, "touch neg");
    eq(GuestGeometry.touch(9999, 1264), 32767, "touch over");
    eq(GuestGeometry.touch(5, 0), 32767, "touch extent0");
    eq(GuestGeometry.touch(Float.NaN, 100), 0, "touch NaN");
    // 9. 往返
    int[][] areas = {{1264, 2780}, {2780, 1264}, {1263, 2780}, {1000, 1000}, {2000, 700}};
    int[][] guests = {{720, 1584}, {720, 1280}, {1080, 2340}, {1264, 2780}};
    for (int[] a : areas) for (int[] g : guests) {
      int[] v = GuestGeometry.fitView(a[0], a[1], g[0], g[1], 0.015);
      for (int i = 0; i <= 20; i++) {
        float fx = i / 20f * v[0], fy = i / 20f * v[1];
        int tx = GuestGeometry.touch(fx, v[0]), ty = GuestGeometry.touch(fy, v[1]);
        double wx = (double) fx / v[0] * 32767, wy = (double) fy / v[1] * 32767;
        if (Math.abs(tx - wx) > 1 || Math.abs(ty - wy) > 1) { fail++; System.out.println("FAIL roundtrip " + s(a) + " " + s(g) + " " + i); }
      }
      // 视图比例与客户机比例的偏差（不铺满时是精确取整，铺满时 <=1.5%）
      double e = Math.abs((double) v[0] / v[1] - (double) g[0] / g[1]) / ((double) g[0] / g[1]);
      ok(e <= 0.015 + 1e-9 || v[0] == 0, "view aspect " + s(a) + " " + s(g) + " e=" + e);
      ok(v[0] <= a[0] && v[1] <= a[1], "view in bounds " + s(a));
    }
    eq(GuestGeometry.qualityLabel(0) + GuestGeometry.qualityLabel(1) + GuestGeometry.qualityLabel(2) + GuestGeometry.qualityLabel(3), "流畅均衡清晰原生", "labels");
    if (fail > 0) System.exit(1);
    System.out.println("OK");
  }
}
