package com.xycs.vmbench;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.TreeSet;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** 列目录、取回、发过去的脚本在本机 sh 里真跑一遍（目录是临时的，am 是假的），和解析 */
public class GuestFilesTest {
  private GuestKit k;
  private GuestShell sh;
  private String dl;

  @Before public void setUp() throws Exception {
    k = new GuestKit(null);
    sh = k.sh();
    dl = GuestFiles.downloadDir();
  }

  @After public void tearDown() {
    k.close();
  }

  private GuestFiles.Listing list(String dir) throws Exception {
    GuestShell.Res r = sh.run(GuestFiles.listScript(GuestShell.raw(dir)), 20_000);
    assertEquals(r.errText(), 0, r.rc);
    return GuestFiles.parse(GuestShell.raw(dir), r.out);
  }

  private GuestFiles.Entry find(String dir, String name) throws Exception {
    for (GuestFiles.Entry e : list(dir).items) if (e.name.equals(name)) return e;
    throw new AssertionError("没列出来：" + name);
  }

  private static byte[] bytes(String s) {
    return s.getBytes(StandardCharsets.UTF_8);
  }

  private static final String TRICKY = "cd \"$D\"; printf a >'a b.txt'; printf bb >\"it's \\\"q\\\" \\$(id).txt\"; printf ccc >'中文 名.pdf'; printf d >'new\nline.txt'; "
      + "printf e >./-rf; printf f >'back\\slash'; printf g >'trail '; mkdir '目录 1' ./-x; ln -s a\\ b.txt link";

  @Test public void listsTrickyNamesWithSizesAndTypes() throws Exception {
    k.guest("D='" + dl + "'; " + TRICKY);
    GuestFiles.Listing l = list(dl);
    TreeSet<String> names = new TreeSet<>();
    for (GuestFiles.Entry e : l.items) names.add(e.type + e.name);
    assertEquals(new TreeSet<>(Arrays.asList("-a b.txt", "-it's \"q\" $(id).txt", "-中文 名.pdf", "-new\nline.txt", "--rf", "-back\\slash", "-trail ", "d目录 1", "d-x", "llink")), names);
    assertFalse(l.truncated);
    assertTrue(l.items.get(0).dir() && l.items.get(1).dir() && !l.items.get(2).dir());  // 目录在前
    GuestFiles.Entry e = find(dl, "中文 名.pdf");
    assertEquals(3, e.size);
    assertTrue(Math.abs(e.time - System.currentTimeMillis()) < 60_000);
    // 点进子目录：路径原样送回去要找得到
    assertEquals(0, list(dl + "/目录 1").items.size());
  }

  @Test public void missingFolderIsNotAnEmptyOne() throws Exception {
    assertEquals(3, sh.run(GuestFiles.listScript(GuestShell.raw(dl + "/没有")), 20_000).rc);
  }

  @Test public void parseHandlesBadBytesAndTruncation() {
    byte[] head = bytes("-rw-rw---- 12 1700000000.123 /sdcard/x/ok.txt\0-rw 5 1700000001 /sdcard/x/");
    byte[] all = Arrays.copyOf(head, head.length + 4);
    all[head.length] = (byte) 0xff;  // 不是 UTF-8 的文件名
    all[head.length + 1] = 'z';
    all[head.length + 2] = 0;
    all[head.length + 3] = '-';  // 截断的最后一条
    GuestFiles.Listing l = GuestFiles.parse("/sdcard/x", all);
    assertEquals(2, l.items.size());
    assertEquals("/sdcard/x/\u00ffz", l.items.get(0).path);  // 新的在前；字节原样留着
    assertEquals(1700000000000L, l.items.get(1).time);
    byte[] big = new byte[GuestFiles.LIST_MAX];
    assertTrue(GuestFiles.parse("/", big).truncated);
    assertEquals(0, GuestFiles.parse("/", new byte[0]).items.size());
  }

  @Test public void fetchesFilesByteForByte() throws Exception {
    k.guest("D='" + dl + "'; " + TRICKY);
    for (String n : new String[] {"it's \"q\" $(id).txt", "new\nline.txt", "-rf", "中文 名.pdf"}) {
      GuestFiles.Entry e = find(dl, n);
      try (GuestShell.Task t = sh.open()) {
        assertEquals(0, t.exec(GuestFiles.fetchScript(e, 1 << 30), 20_000, null).rc);
        assertEquals(e.size, t.file("f0").length());
        assertEquals("" + e.size, new String(Files.readAllBytes(t.file("size").toPath())).trim());
      }
    }
  }

  @Test public void foldersBecomeATar() throws Exception {
    k.guest("cd '" + dl + "'; mkdir -p './-x y/子'; printf hello >'./-x y/子/a.txt'");
    GuestFiles.Entry e = find(dl, "-x y");
    assertEquals("-x y.tar", GuestFiles.phoneName(e));
    try (GuestShell.Task t = sh.open()) {
      GuestShell.Res r = t.exec(GuestFiles.fetchScript(e, 1 << 30), 20_000, null);
      assertEquals(r.errText(), 0, r.rc);
      assertEquals(0, t.file("f0").length() % 512);
      assertTrue(k.guest("tar -xOf '" + t.file("f0") + "' './-x y/子/a.txt'"), k.guest("tar -xOf '" + t.file("f0") + "' './-x y/子/a.txt'").contains("hello"));
    }
  }

  @Test public void fetchSaysWhyItCannot() throws Exception {
    k.guest("cd '" + dl + "'; head -c 5000 /dev/zero >big; mkdir d; head -c 5000 /dev/zero >d/x");
    for (String n : new String[] {"big", "d"}) {
      GuestFiles.Entry e = find(dl, n);
      try (GuestShell.Task t = sh.open()) {
        assertEquals(4, t.exec(GuestFiles.fetchScript(e, 2000), 20_000, null).rc);  // 手机放不下：不开始拷
        assertFalse(t.file("f0").exists());
      }
      k.guest("rm -rf '" + dl + "/" + n + "'");
      assertEquals(3, sh.run(GuestFiles.fetchScript(e, 1 << 30), 20_000).rc);  // 列完以后被删了
    }
    assertTrue(GuestFiles.why(4, "", false).contains("手机空间不够"));
  }

  private String send(String name, byte[] body) throws Exception {
    try (GuestShell.Task t = sh.open()) {
      Files.write(t.file("f0").toPath(), body);
      GuestShell.Res r = t.exec(GuestFiles.sendScript(name, body.length), 60_000, null);
      return r.rc == 0 ? new String(r.out, StandardCharsets.UTF_8) : "rc" + r.rc + r.errText();
    }
  }

  @Test public void sendNeverOverwrites() throws Exception {
    assertEquals("照 片's.tar.gz", send("照 片's.tar.gz", bytes("1")));
    assertEquals("照 片's.tar (1).gz", send("照 片's.tar.gz", bytes("22")));
    assertEquals("照 片's.tar (2).gz", send("照 片's.tar.gz", bytes("333")));
    assertEquals("没扩展名", send("没扩展名", bytes("")));
    assertEquals("没扩展名 (1)", send("没扩展名", bytes("x")));
    assertEquals(".隐藏", send(".隐藏", bytes("x")));
    assertEquals("1-22-333", k.guest("cd '" + dl + "'; cat *tar.gz; printf -; cat *'(1).gz'; printf -; cat *'(2).gz'"));
    assertEquals("", k.guest("ls -A '" + dl + "' | grep vmsend"));
    // 通知媒体扫描：路径要编码
    String c = k.waitCalls("%20(2).gz");
    assertTrue(c, c.contains("-d file:///storage/emulated/0/Download/%E7%85%A7%20%E7%89%87%27s.tar%20(2).gz"));
    for (String l : k.console) assertTrue(l, l.matches("[\\x20-\\x7e]+") && !l.contains("Download"));
  }

  @Test public void scanFailureIsNotASendFailure() throws Exception {
    k.fake("am", "exit 1");
    assertEquals("a.txt", send("a.txt", bytes("x")));
  }

  @Test public void bigSendReportsProgressAndIsExact() throws Exception {
    byte[] b = new byte[(16 << 20) + 12345];
    new java.util.Random(1).nextBytes(b);
    assertEquals("大.bin", send("大.bin", b));
    k.guest("mv '" + dl + "/大.bin' '" + dl + "/big.bin'");
    assertArrayEquals(b, Files.readAllBytes(new File(dl, "big.bin").toPath()));
  }

  @Test public void fullGuestIsRefusedBeforeWriting() throws Exception {
    k.fake("stat", "[ \"$1\" = -f ] && echo '100 4096'");
    String r = send("a.txt", bytes("x"));
    assertTrue(r, r.startsWith("rc4"));
    assertTrue(GuestFiles.why(4, "", true).contains("虚拟机空间不够"));
    assertEquals("", k.guest("ls -A '" + dl + "'"));
  }

  @Test public void aShortWriteLeavesNothingBehind() throws Exception {
    k.fake("cat", "case $1 in f0) printf half; echo 'cat: write: No space left on device' >&2; exit 1;; esac; exec /bin/cat \"$@\"");
    String r = send("a.txt", bytes("whole"));
    assertTrue(r, r.startsWith("rc5"));
    assertEquals("虚拟机空间不够", GuestFiles.why(5, r, true));
    assertEquals("", k.guest("ls -A '" + dl + "'"));
  }

  @Test public void obbGoesToItsFolder() throws Exception {
    try (GuestShell.Task t = sh.open()) {
      Files.write(t.file("o3").toPath(), bytes("obb"));
      GuestShell.Res r = t.exec(GuestFiles.obbScript("com.a.b", "o3", "main.1.com.a.b.obb", 3), 20_000, null);
      assertEquals(r.errText(), 0, r.rc);
    }
    assertEquals("obb", k.guest("cat '" + k.sd + "/Android/obb/com.a.b/main.1.com.a.b.obb'"));
  }

  @Test public void names() {
    assertEquals("a_b_c.txt", GuestFiles.safeName("a/b\nc.txt"));
    assertEquals("文件", GuestFiles.safeName(".."));
    assertEquals("文件", GuestFiles.safeName(" "));
    StringBuilder b = new StringBuilder();
    for (int i = 0; i < 100; i++) b.append("长😀");
    String s = GuestFiles.safeName(b + ".jpeg");
    assertTrue(s.endsWith(".jpeg"));
    assertTrue(s.getBytes(StandardCharsets.UTF_8).length <= 230);
    assertEquals(s, new String(s.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8));  // 没有切开表情
    assertEquals("a%20b%23%E4%B8%AD.txt", GuestFiles.percent("a b#中.txt"));
  }
}
