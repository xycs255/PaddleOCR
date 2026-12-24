package com.xycs.vmclip;

import android.content.ClipData;
import android.os.Binder;
import java.io.File;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 假的虚拟机剪贴板服务，给助手（Main）用。照安卓 14 ClipboardService 的规则核对身份：读的时候调用者的 uid 必须真的是那个包
 * （addActiveOwnerLocked）；有变化就从另一个线程回调监听（真的是 oneway binder）。
 */
public final class FakeGuest {
  public static final int SYSTEMUI = 10123;
  public final List<String> calls = new ArrayList<>();
  public final List<ClipData> history = new ArrayList<>();
  public ClipData clip;
  public int uid;
  public boolean refuseWrites;
  private final ThreadLocal<Integer> euid = ThreadLocal.withInitial(() -> 0);
  private ExecutorService callbacks = Executors.newSingleThreadExecutor();

  public FakeGuest(File base) throws Exception {
    File list = new File(base, "packages.list");
    Files.write(list.toPath(), ("com.android.systemui.plugin 10999 0 /x\ncom.android.systemui " + SYSTEMUI
        + " 0 /data/user_de/0/com.android.systemui platform:privapp 3003 0\n").getBytes(StandardCharsets.UTF_8));
    Main.packages = list;
    Main.euid = euid::set;
    Main.pollMs = 10;
    Main.last = null;
    Main.holding = false;
    Main.saved = null;
    Main.outSeq = Main.noteSeq = 0;
    java.lang.reflect.Field f = Main.class.getDeclaredField("readerUid");
    f.setAccessible(true);
    f.set(null, 0);
    f = Main.class.getDeclaredField("lastErr");
    f.setAccessible(true);
    f.set(null, null);
    Class<?> k = Class.forName("android.content.IClipboard");
    Main.clip = Proxy.newProxyInstance(k.getClassLoader(), new Class<?>[] {k}, (p, m, a) -> invoke(m, a));
    Main.binder = new Binder();
    Main.sdk = 34;
  }

  private synchronized Object invoke(Method m, Object[] a) {
    int who = euid.get();
    String name = m.getName();
    String pkg = (String) (name.equals("setPrimaryClip") ? a[1] : a[0]);
    calls.add(name + " " + who + " " + pkg);
    if (name.equals("getPrimaryClip")) {
      if (who != (pkg.equals(Main.READER) ? SYSTEMUI : 2000)) throw new SecurityException("Calling uid " + who + " does not own package " + pkg);
      return clip;
    }
    if (refuseWrites) throw new SecurityException("no");
    if (name.equals("setPrimaryClip")) copy((ClipData) a[0]);
    else if (name.equals("clearPrimaryClip")) copy(null);
    else throw new AssertionError(name);
    return null;
  }

  /** 剪贴板换成 c（虚拟机里的应用复制也是它） */
  public synchronized void copy(ClipData c) {
    clip = c;
    history.add(c);
    callbacks.execute(Main::changed);
  }

  public synchronized String text() {
    return clip == null || clip.getItemAt(0).getText() == null ? null : clip.getItemAt(0).getText().toString();
  }

  /** 等回调都跑完 */
  public void settle() throws Exception {
    ExecutorService c = callbacks;
    callbacks = Executors.newSingleThreadExecutor();
    c.shutdown();
    if (!c.awaitTermination(5, TimeUnit.SECONDS)) throw new AssertionError("回调卡住了");
  }

  /** 当成 app_process 起了助手 */
  public static Thread boot(File dir, String id) {
    Thread t = new Thread(() -> {
      Main.dir = dir;
      Main.session = id;
      try {
        Main.loop();
      } catch (InterruptedException ignored) {
      }
    }, "vmclip");
    t.start();
    return t;
  }
}
