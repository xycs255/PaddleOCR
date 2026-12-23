package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.net.Uri;
import android.os.Looper;
import android.os.PersistableBundle;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowClipboardManager;
import org.robolectric.shadows.ShadowSystemClock;

/** 手机这一头：什么时候才去读剪贴板（每读一次手机都会弹提示），哪些不传 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, shadows = PhoneClipTest.Counting.class)
public class PhoneClipTest {
  static int reads;
  static boolean noStamp;

  @Implements(ClipboardManager.class)
  public static class Counting extends ShadowClipboardManager {
    @Override @Implementation protected ClipData getPrimaryClip() {
      reads++;
      return super.getPrimaryClip();
    }

    @Override @Implementation protected ClipDescription getPrimaryClipDescription() {
      ClipDescription d = super.getPrimaryClipDescription();
      if (noStamp) org.robolectric.util.ReflectionHelpers.callInstanceMethod(d, "setTimestamp",
          org.robolectric.util.ReflectionHelpers.ClassParameter.from(long.class, 0L));
      return d;
    }
  }

  private final List<String> sent = new ArrayList<>();
  private boolean on = true;
  private ClipboardManager cm;
  private PhoneClip p;

  @Before public void setUp() {
    Application app = RuntimeEnvironment.getApplication();
    cm = (ClipboardManager) app.getSystemService(Context.CLIPBOARD_SERVICE);
    p = new PhoneClip(app, new PhoneClip.Sink() {
      @Override public boolean listening() { return on; }
      @Override public void push(String t, boolean secret) { sent.add((secret ? "s:" : "") + t); }
    });
    reads = 0;
    noStamp = false;
  }

  private void copy(String s) {
    copy(ClipData.newPlainText("别的应用", s));
  }

  /** 时间戳是 Robolectric 按它的时钟填的，监听要等界面线程转一圈 */
  private void copy(ClipData c) {
    ShadowSystemClock.advanceBy(Duration.ofMillis(5));
    cm.setPrimaryClip(c);
    shadowOf(Looper.getMainLooper()).idle();
  }

  @Test public void readsOnlyWithFocusAndOnlyWhenChanged() {
    copy("a");
    p.fresh();
    assertEquals(0, reads);  // 没焦点
    p.focus(true);
    assertEquals("[a]", sent.toString());
    p.focus(false);
    p.focus(true);
    p.focus(true);
    assertEquals("时间戳没变还去读了", 1, reads);
    p.focus(false);
    copy("b");
    assertEquals(1, reads);
    p.focus(true);
    copy("c");  // 有焦点时靠监听
    copy("c");  // 又复制了一次同样的：虚拟机那边可能已经换了，照传
    assertEquals("[a, b, c, c]", sent.toString());
  }

  @Test public void switchedOffNeverReads() {
    on = false;
    copy("a");
    p.focus(true);
    copy("b");
    assertEquals(0, reads);
    on = true;
    p.fresh();  // 助手连通：现有的传过去
    assertEquals("[b]", sent.toString());
  }

  @Test public void ourOwnCopiesAndTheLabKeyStayOut() throws Exception {
    p.focus(true);
    p.set("虚拟机来的", true);
    shadowOf(Looper.getMainLooper()).idle();
    assertEquals("虚拟机来的", cm.getPrimaryClip().getItemAt(0).getText().toString());
    assertTrue(cm.getPrimaryClipDescription().getExtras().getBoolean("android.content.extra.IS_SENSITIVE"));
    java.lang.reflect.Field f = Class.forName("com.xycs.vmbench.RemoteLabSecretsScreenKt").getDeclaredField("CLIP_LABEL");
    f.setAccessible(true);
    assertEquals(PhoneClip.LAB_LABEL, f.get(null));
    ClipData key = ClipData.newPlainText((String) f.get(null), "k");
    copy(key);
    assertTrue(sent.toString(), sent.isEmpty());
  }

  @Test public void imagesEmptyAndSensitive() {
    p.focus(true);
    ClipData img = new ClipData("x", new String[] {"image/png"}, new ClipData.Item(Uri.parse("content://a/1")));
    copy(img);
    assertEquals(0, reads);
    copy("");
    ClipData c = ClipData.newPlainText("x", "pw");
    PersistableBundle e = new PersistableBundle();
    e.putBoolean("android.content.extra.IS_SENSITIVE", true);
    c.getDescription().setExtras(e);
    copy(c);
    assertEquals("[s:pw]", sent.toString());
  }

  /** 安卓 7 及以前没有时间戳（读出来是 0） */
  @Test public void withoutTimestampsItComparesText() {
    noStamp = true;
    copy("a");
    p.focus(true);
    p.focus(false);
    p.focus(true);
    assertEquals("[a]", sent.toString());
    copy("b");
    assertEquals("[a, b]", sent.toString());
  }
}
