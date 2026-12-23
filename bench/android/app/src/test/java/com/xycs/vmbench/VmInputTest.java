package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** 输入文字：怎么分步、脚本真的交给 sh 跑一遍，再按安卓 input text 的规则解回来，要和原文一样；还有「打开应用」的脚本 */
public class VmInputTest {
  private File base, bin;

  @Before public void setUp() throws Exception {
    base = Files.createTempDirectory("vmin").toFile();
    bin = new File(base, "bin");
    bin.mkdirs();
  }

  @After public void tearDown() {
    VmStore.deleteTree(base);
  }

  private void fake(String name, String body) throws Exception {
    File x = new File(bin, name);
    Files.write(x.toPath(), ("#!/bin/sh\n" + body + "\n").getBytes(StandardCharsets.UTF_8));
    x.setExecutable(true);
  }

  private int sh(String script) throws Exception {
    File f = new File(base, "cmd");
    Files.write(f.toPath(), script.getBytes(StandardCharsets.ISO_8859_1));
    ProcessBuilder pb = new ProcessBuilder("sh", f.getPath());
    pb.environment().put("PATH", bin.getPath() + ":" + System.getenv("PATH"));
    pb.redirectError(new File(base, "err"));
    pb.redirectOutput(new File(base, "out"));
    return pb.start().waitFor();
  }

  private String file(String n) throws Exception {
    File f = new File(base, n);
    return f.exists() ? new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8) : "";
  }

  /** InputShellCommand.sendText 里那段「%s → 空格」，照安卓 14 的写法 */
  private static String android(String text) {
    StringBuilder b = new StringBuilder(text);
    boolean esc = false;
    for (int i = 0; i < b.length(); i++) {
      if (esc) {
        esc = false;
        if (b.charAt(i) == 's') {
          b.setCharAt(i, ' ');
          b.deleteCharAt(--i);
        }
      }
      if (b.charAt(i) == '%') esc = true;
    }
    return b.toString();
  }

  private String typed(String s) throws Exception {
    new File(base, "log").delete();
    fake("input", "printf '%s\\0' \"$#\" \"$@\" >> " + base.getPath() + "/log");
    assertEquals(0, sh(VmInput.script(VmInput.plan(s))));
    StringBuilder b = new StringBuilder();
    String[] a = file("log").split("\0", -1);
    for (int i = 0; i + 2 < a.length; ) {
      assertEquals("参数被拆开了", "2", a[i]);
      if (a[i + 1].equals("text")) b.append(android(a[i + 2]));
      else {
        assertEquals("keyevent66", a[i + 1] + a[i + 2]);
        b.append('\n');
      }
      i += 3;
    }
    return b.toString();
  }

  @Test public void asciiArrivesExactly() throws Exception {
    StringBuilder all = new StringBuilder();
    for (char c = ' '; c <= '~'; c++) all.append(c);
    StringBuilder many = new StringBuilder();
    for (int i = 0; i < 3000; i++) many.append("a %s'\"".charAt(i % 6));
    for (String s : new String[] {"hello world", "it's \"q\" $(id) `id` \\n $HOME ; rm *", "50%sure", "%s", "%%s%", "100% sure", "a%s%sb", "-rf",
        " lead and trail ", "line1\nline2\n\nx", "'", all.toString(), many.toString()})
      assertEquals(s, typed(s));
    assertEquals("a\nb\nc", typed("a\r\nb\rc"));
  }

  @Test public void nonAsciiGoesThroughPasteAsOnePiece() {
    for (String s : new String[] {"你好", "abc 你好\nx", "😀", "café", "a\tb"}) {
      List<VmInput.Step> p = VmInput.plan(s);
      assertEquals(1, p.size());
      assertEquals(VmInput.PASTE, p.get(0).kind);
      assertEquals(s, p.get(0).text);
    }
    assertEquals("你好\n", VmInput.plan("你\u0000好\u001b\r\n").get(0).text);
  }

  @Test public void emptyAndControlOnlyDoNothing() {
    assertTrue(VmInput.plan("").isEmpty());
    assertTrue(VmInput.plan("\u0000\u0007\u007f").isEmpty());
  }

  @Test public void firstFailureStopsTheRest() throws Exception {
    fake("input", "echo x >> " + base.getPath() + "/log; exit 1");
    assertFalse(0 == sh(VmInput.script(VmInput.plan("a\nb"))));
    assertEquals("x\n", file("log"));
  }

  // ---- 打开应用 ----

  @Test public void launchUsesTheResolvedActivity() throws Exception {
    fake("cmd", "[ \"$*\" = 'package resolve-activity --brief me.weishu.kernelsu' ] && printf 'priority=0 match=0x108000\\nme.weishu.kernelsu/.ui.Main$A\\n'");
    fake("am", "printf '%s' \"$*\" > " + base.getPath() + "/am; echo 'Starting: Intent { }'");
    assertEquals(0, sh(VmEngine.launchScript("me.weishu.kernelsu")));
    assertEquals("start -n me.weishu.kernelsu/.ui.Main$A", file("am"));
  }

  @Test public void launchSkipsTheChooserWindow() throws Exception {
    fake("cmd", "case \"$2\" in resolve-activity) printf 'x\\nandroid/com.android.internal.app.ResolverActivity\\n';; "
        + "*) printf '2 activities found:\\n  Activity #0:\\n    priority=0\\n    a.b/.One\\n  Activity #1:\\n    a.b/.Two\\n';; esac");
    fake("am", "printf '%s' \"$*\" > " + base.getPath() + "/am");
    assertEquals(0, sh(VmEngine.launchScript("a.b")));
    assertEquals("start -n a.b/.One", file("am"));
  }

  @Test public void launchFailuresAreReported() throws Exception {
    fake("cmd", "echo 'No activity found'");
    assertEquals(2, sh(VmEngine.launchScript("a.b")));
    assertTrue(file("err"), file("err").contains("没有能打开的界面"));
    fake("cmd", "echo a.b/.One");
    fake("am", "echo 'Starting: Intent'; echo 'Error type 3'; exit 0");
    assertEquals(3, sh(VmEngine.launchScript("a.b")));
    assertEquals("Error type 3", file("err").trim());
  }
}
