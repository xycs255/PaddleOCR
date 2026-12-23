package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.os.Looper;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** 剪贴板开关、输入文字、打开管理器接到引擎上：控制台换成「看到那一行就在本机 sh 里跑」，客户机命令是假的 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class ClipEngineTest {
  private VmEngine e;
  private VmConfig c;
  private File bin;
  private final ByteArrayOutputStream console = new ByteArrayOutputStream();
  private final List<String> toasts = new ArrayList<>();

  @Before public void setUp() throws Exception {
    for (Class<?> k : new Class<?>[] {VmEngine.class, VmStore.class}) {
      Field f = k.getDeclaredField("inst");
      f.setAccessible(true);
      f.set(null, null);
    }
    e = VmEngine.get(RuntimeEnvironment.getApplication());
    e.guest.pollMs = 10;
    e.addListener(new VmEngine.Listener() {
      @Override public void onChange() {}
      @Override public void onToast(String msg) { toasts.add(msg); }
      @Override public void onResult(String title, String text) {}
      @Override public void onBooted(VmConfig c) {}
    });
    c = e.store.create("a");
    e.current = c;
    e.stage = VmEngine.DONE;
    bin = new File(e.shareDir(), "bin");
    bin.mkdirs();
    OutputStream out = new OutputStream() {
      @Override public void write(int b) {
        console.write(b);
        if (b == '\n') line();
      }
    };
    set("vm", new Process() {
      @Override public OutputStream getOutputStream() { return out; }
      @Override public InputStream getInputStream() { return null; }
      @Override public InputStream getErrorStream() { return null; }
      @Override public int waitFor() { return 0; }
      @Override public int exitValue() { return 0; }
      @Override public void destroy() {}
    });
    set("console", new java.io.OutputStreamWriter(out, StandardCharsets.UTF_8));
  }

  @After public void tearDown() throws Exception {
    set("vm", null);
    e.clip.gone();
  }

  private void set(String n, Object v) throws Exception {
    Field f = VmEngine.class.getDeclaredField(n);
    f.setAccessible(true);
    f.set(e, v);
  }

  private void line() {
    String s = new String(console.toByteArray(), StandardCharsets.UTF_8);
    java.util.regex.Matcher m = java.util.regex.Pattern.compile("/\\.run/([0-9a-f]{8})/go\\.sh").matcher(s);
    String id = null;
    while (m.find()) id = m.group(1);
    if (id == null) return;
    try {
      ProcessBuilder pb = new ProcessBuilder("setsid", "sh", new File(e.shareDir(), ".run/" + id + "/go.sh").getPath());
      pb.environment().put("PATH", bin.getPath() + ":" + System.getenv("PATH"));
      pb.start();
    } catch (java.io.IOException x) {
      throw new RuntimeException(x);
    }
  }

  private void fake(String name, String body) throws Exception {
    File x = new File(bin, name);
    Files.write(x.toPath(), ("#!/bin/sh\n" + body + "\n").getBytes(StandardCharsets.UTF_8));
    x.setExecutable(true);
  }

  private String waitToast() throws Exception {
    for (int i = 0; i < 500 && toasts.isEmpty(); i++) {
      Thread.sleep(10);
      shadowOf(Looper.getMainLooper()).idle();
    }
    return toasts.toString();
  }

  @Test public void switchIsSavedAndPutsTheHelperInPlace() throws Exception {
    assertFalse(c.clipSync);
    e.setClipSync(c, true);
    assertTrue(VmConfig.load(c.dir).clipSync);
    assertTrue(e.clip.state != GuestClip.OFF);
    File jar = new File(e.shareDir(), ".clip/vmclip.jar"), session = new File(e.shareDir(), ".clip/session");
    for (int i = 0; i < 500 && !session.exists(); i++) Thread.sleep(10);
    assertTrue(new String(Files.readAllBytes(session.toPath()), StandardCharsets.UTF_8).endsWith(" 1"));
    // APK 里真的带着编好的助手
    java.util.zip.ZipFile z = new java.util.zip.ZipFile(jar);
    assertTrue(z.getEntry("classes.dex").getSize() > 1000);
    z.close();
    e.setClipSync(c, false);
    assertFalse(VmConfig.load(c.dir).clipSync);
    assertFalse(e.clip.listening());
  }

  @Test public void typedTextNeverReachesTheConsoleOrTheLog() throws Exception {
    File got = new File(e.shareDir(), "got");
    fake("input", "printf '%s ' \"$@\" >> " + got.getPath());
    assertEquals("已输入", VmInput.type(e.guest, e.clip, "hunter2 'x'\ny"));
    assertEquals("text hunter2%s'x' keyevent 66 text y ", new String(Files.readAllBytes(got.toPath()), StandardCharsets.UTF_8));
    fake("input", "echo Exception occurred while executing: hunter2; exit 255");
    try {
      VmInput.type(e.guest, e.clip, "hunter2");
      org.junit.Assert.fail();
    } catch (java.io.IOException x) {
      assertTrue(x.getMessage(), x.getMessage().contains("255") && !x.getMessage().contains("hunter2"));
    }
    assertFalse(console.toString("UTF-8").contains("hunter2"));
    assertFalse(e.exportLog().contains("hunter2"));
    assertEquals(0, new File(e.shareDir(), ".run").list().length);
  }

  @Test public void openManagerReportsFailure() throws Exception {
    e.openManager();
    assertTrue(waitToast(), waitToast().contains("还没装管理器"));
    toasts.clear();
    e.ksuManager = "me.weishu.kernelsu";
    fake("cmd", "echo 'No activity found'");
    e.openManager();
    assertTrue(waitToast(), waitToast().contains("管理器没打开：它没有能打开的界面"));
    toasts.clear();
    e.sceneBusy = true;
    e.openManager();
    assertTrue(waitToast(), waitToast().contains("正在抓"));
  }
}
