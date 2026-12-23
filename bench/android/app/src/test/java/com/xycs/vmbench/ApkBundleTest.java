package com.xycs.vmbench;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.TreeSet;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** 认 APK / 拆分包、挑架构、分组，以及安装脚本（假的 pm，在本机 sh 里真跑） */
public class ApkBundleTest {
  private static final List<String> ARM64 = Collections.singletonList("arm64-v8a");
  private GuestKit k;
  private File dir;

  @Before public void setUp() throws Exception {
    k = new GuestKit(null);
    dir = new File(k.base, "work");
    dir.mkdirs();
  }

  @After public void tearDown() {
    k.close();
  }

  private ApkBundle.Src src(String name, byte[] b) throws IOException {
    File f = new File(dir, "in" + System.nanoTime());
    Files.write(f.toPath(), b);
    return new ApkBundle.Src(f, name);
  }

  private List<ApkBundle.Plan> plan(ApkBundle.Src... s) throws IOException {
    return ApkBundle.plan(Arrays.asList(s), dir, 34, ARM64, 1 << 30, n -> {});
  }

  private static TreeSet<String> splits(ApkBundle.Plan p) throws IOException {
    TreeSet<String> l = new TreeSet<>();
    for (File f : p.apks)
      try (java.util.zip.ZipFile z = new java.util.zip.ZipFile(f)) {
        java.io.InputStream in = z.getInputStream(z.getEntry("AndroidManifest.xml"));
        java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
        for (int c; (c = in.read()) >= 0; ) o.write(c);
        ApkBundle.Manifest m = ApkBundle.manifest(o.toByteArray());
        l.add(m.split == null ? "base" : m.split);
      }
    return l;
  }

  private static TreeSet<String> set(String... s) {
    return new TreeSet<>(Arrays.asList(s));
  }

  @Test public void readsBothStringPoolKinds() throws Exception {
    for (boolean utf8 : new boolean[] {false, true}) {
      ApkBundle.Manifest m = ApkBundle.manifest(GuestKit.manifest("com.a.b", "config.zh", 77, 26, utf8));
      assertEquals("com.a.b", m.pkg);
      assertEquals("config.zh", m.split);
      assertEquals(77, m.versionCode);
      assertEquals(26, m.minSdk);
      assertNull(ApkBundle.manifest(GuestKit.manifest("com.a.b", null, 1, 1, utf8)).split);
    }
  }

  /** 加固过的、坏的清单：只许抛异常，不许卡住或者撑爆内存 */
  @Test(timeout = 60_000) public void mangledManifestsOnlyThrow() throws Exception {
    byte[] good = GuestKit.manifest("com.a.b", "x", 1, 1, true);
    Random r = new Random(5);
    for (int i = 0; i < 20000; i++) {
      byte[] b = Arrays.copyOf(good, i % 3 == 0 ? r.nextInt(good.length) : good.length);
      for (int j = 0; j < 4 && b.length > 0; j++) b[r.nextInt(b.length)] = (byte) r.nextInt();
      try {
        ApkBundle.manifest(b);
      } catch (IOException | RuntimeException ignored) {
      }
    }
  }

  @Test public void singleApk() throws Exception {
    ApkBundle.Plan p = plan(src("微信.apk", GuestKit.apk("com.a.b", null, 1, 21))).get(0);
    assertNull(p.problem);
    assertEquals("微信.apk", p.name);
    assertEquals(1, p.apks.size());
  }

  @Test public void unreadableManifestIsLeftToTheSystem() throws Exception {
    ApkBundle.Plan p = plan(src("x.apk", GuestKit.zip("AndroidManifest.xml", new byte[] {9, 9, 9, 9, 9, 9, 9, 9, 9}))).get(0);
    assertNull(p.problem);
    assertEquals(1, p.apks.size());
  }

  @Test public void looseSplitsAreGroupedByAppAndVersion() throws Exception {
    List<ApkBundle.Plan> l = plan(
        src("split_config.zh.apk", GuestKit.apk("com.a", "config.zh", 5, 21)),
        src("别的.apk", GuestKit.apk("com.other", null, 5, 21)),
        src("base.apk", GuestKit.apk("com.a", null, 5, 21)),
        src("旧版.apk", GuestKit.apk("com.a", null, 4, 21)));
    assertEquals(3, l.size());
    assertEquals("base.apk 等 2 个文件", l.get(0).name);
    assertEquals(set("base", "config.zh"), splits(l.get(0)));
    assertEquals(set("0", "2"), new TreeSet<>(Arrays.asList(l.get(0).srcs.toString().replaceAll("[\\[\\] ]", "").split(","))));
    assertEquals("别的.apk", l.get(1).name);
    assertEquals("旧版.apk", l.get(2).name);
  }

  @Test public void splitsWithoutABaseOrWithTwo() throws Exception {
    byte[] split = GuestKit.apk("com.a", "config.zh", 5, 21), base = GuestKit.apk("com.a", null, 5, 21);
    assertTrue(plan(src("s.apk", split)).get(0).problem.contains("没有主 APK"));
    assertTrue(plan(src("s.apk", split), src("a.apk", base), src("b.apk", base)).get(0).problem.contains("2 个"));
    // 没有拆分包时，同一个 App 选了两份就各装各的
    assertEquals(2, plan(src("a.apk", base), src("b.apk", base)).size());
  }

  @Test public void bundletoolApksKeepOneAbiAndOneVariant() throws Exception {
    byte[] b = GuestKit.zip(
        "toc.pb", new byte[] {1},
        "splits/base-master_2.apk", GuestKit.apk("com.a", null, 1, 23),
        "splits/base-master.apk", GuestKit.apk("com.a", null, 1, 21),
        "splits/base-arm64_v8a.apk", GuestKit.apk("com.a", "config.arm64_v8a", 1, 21, "arm64-v8a"),
        "splits/base-arm64_v8a_2.apk", GuestKit.apk("com.a", "config.arm64_v8a", 1, 23, "arm64-v8a"),
        "splits/base-armeabi_v7a.apk", GuestKit.apk("com.a", "config.armeabi_v7a", 1, 21, "armeabi-v7a"),
        "splits/base-zh.apk", GuestKit.apk("com.a", "config.zh", 1, 21),
        "splits/base-xxhdpi.apk", GuestKit.apk("com.a", "config.xxhdpi", 1, 21),
        "splits/feature-master.apk", GuestKit.apk("com.a", "feature", 1, 21),
        "standalones/standalone-arm64_v8a.apk", GuestKit.apk("com.a", null, 1, 21, "arm64-v8a"));
    ApkBundle.Src s = src("a.apks", b);
    ApkBundle.Plan p = plan(s).get(0);
    assertNull(p.problem);
    assertEquals(set("base", "config.arm64_v8a", "config.zh", "config.xxhdpi", "feature"), splits(p));
    assertEquals(5, p.apks.size());
    assertFalse("解开以后原文件要删掉", s.file.exists());
    // 目录里只剩要装的
    assertEquals(5, dir.list().length);
  }

  @Test public void standaloneOnlyPicksTheRightOne() throws Exception {
    ApkBundle.Plan p = plan(src("a.apks", GuestKit.zip(
        "standalones/standalone-x86.apk", GuestKit.apk("com.a", null, 1, 21, "x86"),
        "standalones/standalone-arm64_v8a_hdpi.apk", GuestKit.apk("com.a", null, 1, 21, "arm64-v8a"),
        "standalones/standalone-arm64_v8a_xhdpi.apk", GuestKit.apk("com.a", null, 1, 21, "arm64-v8a")))).get(0);
    assertNull(p.problem);
    assertEquals(1, p.apks.size());
  }

  @Test public void xapkWithObb() throws Exception {
    ApkBundle.Plan p = plan(src("游戏.xapk", GuestKit.zip(
        "manifest.json", "{}".getBytes(), "icon.png", new byte[] {1},
        "com.game.x.apk", GuestKit.apk("com.game.x", null, 9, 21),
        "config.arm64_v8a.apk", GuestKit.apk("com.game.x", "config.arm64_v8a", 9, 21, "arm64-v8a"),
        "Android/obb/com.game.x/main.9.com.game.x.obb", "OBB".getBytes()))).get(0);
    assertNull(p.problem);
    assertEquals(set("base", "config.arm64_v8a"), splits(p));
    assertEquals("com.game.x", p.pkg);
    assertEquals(Collections.singletonList("main.9.com.game.x.obb"), p.obbNames);
    assertArrayEquals("OBB".getBytes(), Files.readAllBytes(p.obbs.get(0).toPath()));
  }

  @Test public void zipSlipNamesNeverLeaveTheFolder() throws Exception {
    byte[] apk = GuestKit.apk("com.a", null, 1, 21);
    ApkBundle.Plan p = plan(src("a.apks", GuestKit.zip("../../evil.apk", apk))).get(0);
    assertNull(p.problem);
    assertEquals(dir, p.apks.get(0).getParentFile());
    assertTrue(p.apks.get(0).getName(), p.apks.get(0).getName().matches("x\\d+\\.apk"));
    assertFalse(new File(k.base.getParentFile(), "evil.apk").exists());
    p = plan(src("a.xapk", GuestKit.zip("a.apk", apk, "obb/..\\'; rm -rf x;'.obb", new byte[1]))).get(0);
    assertTrue(p.problem, p.problem.contains("OBB"));
  }

  @Test public void refusesWhatCannotWork() throws Exception {
    String[][] want = {{"32", "只有 armeabi-v7a 的版本"}, {"sdk", "API 35"}, {"text", "不是 APK"}, {"zip", "没有 APK"}, {"aab", ".aab"}, {"cut", "坏了"}, {"two", "不止一个 App"}, {"inner", "坏了"}};
    byte[] good = GuestKit.apk("com.a", null, 1, 21);
    byte[][] b = {GuestKit.apk("com.a", null, 1, 21, "armeabi-v7a"), GuestKit.apk("com.a", null, 1, 35), "hello world".getBytes(), GuestKit.zip("a.txt", new byte[1]),
        GuestKit.zip("BundleConfig.pb", new byte[1], "base/manifest/AndroidManifest.xml", new byte[1]), Arrays.copyOf(good, good.length / 2),
        GuestKit.zip("a.apk", good, "b.apk", GuestKit.apk("com.b", null, 1, 21)), GuestKit.zip("base.apk", "PKjunk".getBytes())};
    ApkBundle.Src[] s = new ApkBundle.Src[b.length];
    for (int i = 0; i < b.length; i++) s[i] = src(want[i][0], b[i]);
    // 一起选：坏的各说各的原因，不连累别的
    List<ApkBundle.Plan> l = plan(s);
    for (int i = 0; i < b.length; i++) {
      ApkBundle.Plan p = null;
      for (ApkBundle.Plan x : l) if (x.srcs.contains(i)) p = x;
      assertTrue(want[i][0] + "：" + p.problem, p.problem != null && p.problem.contains(want[i][1]));
    }
  }

  @Test public void unpackingStopsWhenThePhoneIsFullOrCanceled() throws Exception {
    byte[] b = GuestKit.zip("a.apk", GuestKit.zip("AndroidManifest.xml", GuestKit.manifest("com.a", null, 1, 1, true), "assets/x", new byte[300_000]));
    try {
      ApkBundle.plan(Collections.singletonList(src("a.apks", b)), dir, 34, ARM64, 100, n -> {});
      fail();
    } catch (IOException e) {
      assertTrue(e.getMessage(), e.getMessage().contains("手机空间不够"));
    }
    try {
      ApkBundle.plan(Collections.singletonList(src("a.apks", b)), dir, 34, ARM64, 1 << 30, n -> { throw new GuestShell.Cancelled(); });
      fail();
    } catch (GuestShell.Cancelled ignored) {
    }
  }

  // ---- 安装脚本 ----

  private String install(int n) throws Exception {
    GuestShell sh = k.sh();
    try (GuestShell.Task t = sh.open()) {
      List<File> l = new ArrayList<>();
      for (int i = 0; i < n; i++) {
        File f = t.file("x" + i + ".apk");
        Files.write(f.toPath(), new byte[10 + i]);
        l.add(f);
      }
      GuestShell.Res r = t.exec(ApkBundle.installScript(l, t.guestDir()), 20_000, null);
      assertEquals("1234567890", new String(Files.readAllBytes(t.file("sid").toPath())).trim());
      return ApkBundle.verdict(r.rc, r.outText());
    }
  }

  @Test public void scriptWritesEveryPartThenCommits() throws Exception {
    assertNull(install(3));
    String c = k.calls();
    assertTrue(c, c.matches("(?s)pm install-create -r -S 33\npm install-write -S 10 1234567890 0\\.apk /mnt/vmshare/\\.run/[0-9a-f]{8}/x0\\.apk\n"
        + "pm install-write -S 11 .*x1\\.apk\npm install-write -S 12 .*x2\\.apk\npm install-commit 1234567890\n"));
    assertEquals(12, new File(k.base, "got-2.apk").length());
  }

  @Test public void commitFailureIsTranslated() throws Exception {
    k.put("commit", "Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE: Existing package com.a signatures do not match]\n");
    assertTrue(install(1).contains("先把它卸载"));
  }

  @Test public void failedWriteAbandonsTheSession() throws Exception {
    k.fake("stat", "echo 1");  // 假 pm 会觉得大小对不上
    String why = install(1);
    assertTrue(why, why.contains("系统拒绝了"));
    assertTrue(k.calls(), k.calls().endsWith("pm install-abandon 1234567890\n"));
    assertFalse(k.calls().contains("commit"));
  }

  @Test public void noPackageService() throws Exception {
    k.put("nocreate", "cmd: Can't find service: package\n");
    GuestShell.Res r;
    try (GuestShell.Task t = k.sh().open()) {
      r = t.exec(ApkBundle.installScript(new ArrayList<>(), t.guestDir()), 20_000, null);
    }
    assertTrue(ApkBundle.verdict(r.rc, r.outText()).contains("系统服务还没起来"));
    assertFalse(k.calls().contains("abandon"));  // 没建成会话就没有可收尾的
  }

  @Test public void verdictNeedsRealSuccess() {
    assertNull(ApkBundle.verdict(0, "Success\n"));
    assertTrue(ApkBundle.verdict(1, "Success") != null);
    assertTrue(ApkBundle.verdict(0, "Success: created install session [1]") != null);
    assertTrue(ApkBundle.verdict(0, "") != null);
    assertTrue(ApkBundle.reason("Failure [INSTALL_FAILED_NO_MATCHING_ABIS: Failed to extract]").contains("架构"));
    assertTrue(ApkBundle.reason("Failure [INSTALL_FAILED_SOMETHING_NEW]").contains("INSTALL_FAILED_SOMETHING_NEW"));
    assertEquals("INSTALL_FAILED_MISSING_SPLIT", ApkBundle.code("Failure [INSTALL_FAILED_MISSING_SPLIT: Missing split for com.secret]"));
  }
}
