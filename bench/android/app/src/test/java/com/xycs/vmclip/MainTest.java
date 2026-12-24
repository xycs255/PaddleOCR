package com.xycs.vmclip;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.content.ClipData;
import android.net.Uri;
import android.os.Parcel;
import java.io.File;
import java.nio.file.Files;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** 剪贴板助手的逻辑（真机上跑在虚拟机里）：身份、防回环、借剪贴板输入、跨版本填参 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class MainTest {
  private File base;
  private FakeGuest g;

  @Before public void setUp() throws Exception {
    base = Files.createTempDirectory("vmclip").toFile();
    g = new FakeGuest(base);
    Main.dir = base;
    Main.session = "s1";
    Main.sync = true;
  }

  @After public void tearDown() throws Exception {
    g.settle();
    for (File f : base.listFiles()) f.delete();
    base.delete();
  }

  private static ClipData text(String s) {
    return ClipData.newPlainText("", s);
  }

  @Test public void guestCopyGoesOutReadWithTheOwnersUid() throws Exception {
    g.copy(text("第一行\n第二行 😀"));
    g.settle();
    assertEquals("s1 1 -\n第一行\n第二行 😀", Main.read("g2h", 1000));
    assertTrue(g.calls.toString(), g.calls.contains("getPrimaryClip " + FakeGuest.SYSTEMUI + " com.android.systemui"));
    assertNull(Main.read("note", 1000));
  }

  @Test public void withoutSystemUiItReadsAsShell() throws Exception {
    Main.packages = new File(base, "none");
    g.copy(text("x"));
    g.settle();
    assertEquals("s1 1 -\nx", Main.read("g2h", 1000));
    assertTrue(g.calls.toString(), g.calls.contains("getPrimaryClip 2000 com.android.shell"));
  }

  /** 安卓 10 到 12L 的系统界面没有后台读的权限：用 shell */
  @Test public void olderSystemsReadAsShell() throws Exception {
    Main.sdk = 32;
    g.copy(text("x"));
    g.settle();
    assertEquals("s1 1 -\nx", Main.read("g2h", 1000));
    assertTrue(g.calls.toString(), g.calls.contains("getPrimaryClip 2000 com.android.shell") && !g.calls.toString().contains(FakeGuest.SYSTEMUI + " "));
  }

  @Test public void sensitiveFlagIsKeptBothWays() throws Exception {
    Main.handle("s1 1 c s\npw");
    assertTrue(g.clip.getDescription().getExtras().getBoolean(Main.SENSITIVE));
    assertTrue(g.clip.getDescription().getExtras().getBoolean(Main.NO_OVERLAY));
    ClipData c = text("pw2");
    android.os.PersistableBundle e = new android.os.PersistableBundle();
    e.putBoolean(Main.SENSITIVE, true);
    c.getDescription().setExtras(e);
    g.copy(c);
    g.settle();
    assertEquals("s1 1 s\npw2", Main.read("g2h", 1000));
  }

  @Test public void phoneTextDoesNotEchoBack() throws Exception {
    Main.handle("s1 7 c -\n你好\n");
    g.settle();
    assertEquals("你好\n", g.text());
    assertEquals("s1 7 ok", Main.read("ack", 1000));
    assertNull(Main.read("g2h", 1000));
    // 之后在虚拟机里复制别的、再复制回同样的字，都算新的
    g.copy(text("b"));
    g.settle();
    g.copy(text("你好\n"));
    g.settle();
    assertEquals("s1 2 -\n你好\n", Main.read("g2h", 1000));
  }

  @Test public void typingBorrowsAndGivesBack() throws Exception {
    ClipData image = new ClipData("", new String[] {"image/png"}, new ClipData.Item(Uri.parse("content://a/1")));
    for (ClipData before : new ClipData[] {text("原来的"), image, null}) {
      g.clip = before;
      Main.last = null;
      Main.handle("s1 1 p -\n密码123");
      g.settle();
      assertEquals("密码123", g.text());
      Main.handle("s1 2 r -\n");
      g.settle();
      assertEquals("s1 2 ok", Main.read("ack", 1000));
      if (before == null) assertNull(g.clip);
      else assertSame(before, g.clip);
      assertNull("输入的文字漏到手机上了", Main.read("g2h", 1000));
    }
  }

  @Test public void copyMadeWhileTypingWins() throws Exception {
    g.clip = text("旧");
    Main.handle("s1 1 p -\n输入");
    g.settle();
    g.copy(text("用户刚复制的"));
    g.settle();
    Main.handle("s1 2 r -\n");
    g.settle();
    assertEquals("用户刚复制的", g.text());
    assertEquals("s1 1 -\n用户刚复制的", Main.read("g2h", 1000));
  }

  @Test public void withSyncOffNothingLeaves() throws Exception {
    Main.sync = false;
    g.copy(text("x"));
    g.settle();
    assertNull(Main.read("g2h", 1000));
    assertTrue(g.calls.toString(), g.calls.isEmpty());
  }

  @Test public void imagesEmptyAndClearedAreNotSent() throws Exception {
    g.copy(new ClipData("", new String[] {"image/png"}, new ClipData.Item(Uri.parse("content://a/1"))));
    g.settle();
    g.copy(text(""));
    g.settle();
    g.copy(null);
    g.settle();
    assertNull(Main.read("g2h", 1000));
    assertNull(Main.read("note", 1000));
  }

  @Test public void tooLongIsReportedNotCut() throws Exception {
    char[] c = new char[Main.MAX + 1];
    java.util.Arrays.fill(c, '字');
    g.copy(text(new String(c)));
    g.settle();
    assertNull(Main.read("g2h", 1000));
    assertEquals("s1 1 long " + (Main.MAX + 1), Main.read("note", 1000));
    g.copy(text(new String(c, 0, Main.MAX)));
    g.settle();
    assertEquals(Main.MAX * 3 + "s1 1 -\n".length(), new File(base, "g2h").length());
  }

  @Test public void refusedWriteIsAnswered() throws Exception {
    g.refuseWrites = true;
    Main.handle("s1 3 c -\nx");
    assertEquals("s1 3 ! SecurityException：no", Main.read("ack", 1000));
    Main.handle("other 4 c -\nx");  // 别的会话的：不理
    assertEquals("s1 3 ! SecurityException：no", Main.read("ack", 1000));
  }

  /** 安卓 10、11、13、14 的签名，外加一个厂商多塞了开关和不认识的类型 */
  @Test public void argumentsAreFilledByType() {
    ClipData c = text("x");
    Class<?> s = String.class, i = int.class, d = ClipData.class;
    assertArrayEquals(new Object[] {c, "p", 0}, Main.fill(new Class<?>[] {d, s, i}, c, "p"));
    assertArrayEquals(new Object[] {c, "p", null, 0, 0}, Main.fill(new Class<?>[] {d, s, s, i, i}, c, "p"));
    assertArrayEquals(new Object[] {"p", null, 0, 0}, Main.fill(new Class<?>[] {s, s, i, i}, null, "p"));
    assertArrayEquals(new Object[] {c, "p", false, 0L, null}, Main.fill(new Class<?>[] {d, s, boolean.class, long.class, Uri.class}, c, "p"));
  }

  /** 系统回调的就是这个 binder：事务号 1 = 剪贴板变了 */
  @Test public void listenerBinderReactsToTheCallback() throws Exception {
    g.clip = text("从回调来");
    Parcel in = Parcel.obtain(), out = Parcel.obtain();
    Main.Listener l = new Main.Listener();
    assertTrue(l.transact(1, in, out, 0));
    assertEquals("s1 1 -\n从回调来", Main.read("g2h", 1000));
    assertNotNull(Class.forName(Main.LISTENER + "$Stub").getMethod("asInterface", android.os.IBinder.class).invoke(null, l));
  }

  @Test public void loopQuitsWhenTheSessionIsReplacedOrGone() throws Exception {
    for (String next : new String[] {"other 1", null}) {
      Main.write("session", "s1 1");
      Thread t = FakeGuest.boot(base, "s1");
      for (int n = 0; n < 200 && Main.read("hello", 100) == null; n++) Thread.sleep(10);
      assertTrue(Main.read("hello", 100).startsWith("s1 "));
      assertTrue(t.isAlive());
      if (next != null) Main.write("session", next);
      else new File(base, "session").delete();
      t.join(5000);
      assertFalse(t.isAlive());
      new File(base, "hello").delete();
    }
  }
}
