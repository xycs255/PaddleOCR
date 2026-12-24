package com.xycs.vmclip;

import android.content.ClipData;
import android.content.ClipDescription;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.os.Parcel;
import android.os.PersistableBundle;
import android.os.Process;
import android.os.RemoteException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;

/**
 * 虚拟机里的剪贴板助手：app_process 以 root 跑，和 App 用共享目录里的几个小文件互通（宿主这边是 GuestClip.java）。
 * 安卓没有命令行能读写剪贴板（cmd clipboard 没实现），只能起一个 Java 进程直接调系统服务。
 *
 * <p>文件都是写 .tmp 再改名，第一行是头：
 * <ul>
 *   <li>session（App 写）：「会话号 同步开关」。会话号变了或文件没了，助手自己退出；
 *   <li>h2g（App 写）：「会话号 序号 命令 标志」+ 正文。命令 c = 手机上复制了新内容；p = 借剪贴板输入文字（先记住原来的）；
 *       r = 把原来的放回去。标志 s = 敏感内容；
 *   <li>ack（助手写）：「会话号 序号 ok」或「会话号 序号 ! 原因」；
 *   <li>g2h（助手写）：「会话号 序号 标志」+ 正文，虚拟机里复制了新内容；
 *   <li>hello（助手写）：「会话号 心跳数 进程号」，几秒变一次；note：「会话号 序号 种类 …」，出错或太长没传。
 * </ul>
 * 共享目录传不了 inotify，所以这边只能轮询。剪贴板正文绝不写进标准输出和 note。
 *
 * <p>身份：读剪贴板时系统会核对「调用者的 uid 真的是这个包」（addActiveOwnerLocked），root 冒充别的包名会被拒绝。
 * 所以每次调用前把本线程的 euid 换成那个包的 uid，调完换回来（bionic 的 seteuid 只管本线程，binder 驱动按发起线程的 euid 记）。
 */
public final class Main {
  /** 一次最多传这么多字：再多会碰到 binder 一次 1 MB 的上限 */
  static final int MAX = 128 * 1024;
  /** 读用它：有后台读剪贴板的权限，而且读了不弹「已粘贴」提示。安卓 13 起才有这个权限，见 {@link #reader} */
  static final String READER = "com.android.systemui";
  /** 写用它：来源是 shell 并带着下面那个 extra 时，系统界面不弹左下角的剪贴板预览 */
  static final String SHELL = "com.android.shell";
  static final int SHELL_UID = 2000;
  static final String NO_OVERLAY = "com.android.systemui.SUPPRESS_CLIPBOARD_OVERLAY";
  static final String SENSITIVE = "android.content.extra.IS_SENSITIVE";
  static final String LISTENER = "android.content.IOnPrimaryClipChangedListener";
  static long pollMs = 300;
  private static final int BEAT_POLLS = 10;

  interface Euid {
    void set(int uid) throws Exception;
  }

  static int sdk = Build.VERSION.SDK_INT;
  static Euid euid = android.system.Os::seteuid;
  static File packages = new File("/data/system/packages.list");

  static File dir;
  static String session;
  static volatile boolean sync;
  static Object clip;  // IClipboard
  static IBinder binder;

  // 下面几个由 LOCK 保护：监听回调在 binder 线程
  private static final Object LOCK = new Object();
  /** 我们最近放进去的 / 已经传出去的文字：监听回调读到一样的就不往外传（防回环，也防输入的文字漏到手机上） */
  static String last;
  /** 正在借剪贴板输入文字：原来的内容 */
  static boolean holding;
  static ClipData saved;
  static long outSeq, noteSeq;
  private static int readerUid;
  private static String lastErr;

  public static void main(String[] a) throws Exception {
    dir = new File(a[0]);
    session = a[1];
    loop();
    System.exit(0);  // binder 线程还在，光从 main 返回不会退出
  }

  /** 会话还是自己的就一直跑 */
  static void loop() throws InterruptedException {
    String seen = null;
    int miss = 0;
    long up = 0;
    while (true) {
      String[] s = head("session");
      if (s == null) {
        if (++miss >= 3) break;
      } else if (!session.equals(s[0])) {
        break;
      } else {
        miss = 0;
        sync = s.length > 1 && "1".equals(s[1]);
        // system_server 重启后旧的 binder 就死了：重连
        if (binder != null && binder.isBinderAlive() || connect()) {
          if (up++ % BEAT_POLLS == 0) write("hello", session + " " + up + " " + Process.myPid());
          String[] h = head("h2g");
          if (h != null && h.length >= 3 && session.equals(h[0]) && !h[1].equals(seen)) {
            seen = h[1];
            handle(read("h2g", MAX * 4 + 256));
          }
        }
      }
      Thread.sleep(pollMs);
    }
  }

  static boolean connect() {
    try {
      IBinder b = (IBinder) Class.forName("android.os.ServiceManager").getMethod("checkService", String.class).invoke(null, "clipboard");
      if (b == null) return false;
      clip = Class.forName("android.content.IClipboard$Stub").getMethod("asInterface", IBinder.class).invoke(null, b);
      Object l = Class.forName(LISTENER + "$Stub").getMethod("asInterface", IBinder.class).invoke(null, new Listener());
      int uid = reader();
      if (uid > 0) call(uid, "addPrimaryClipChangedListener", l, READER);
      else call(SHELL_UID, "addPrimaryClipChangedListener", l, SHELL);
      binder = b;
      return true;
    } catch (Exception e) {
      fail(e);
      return false;
    }
  }

  /** 处理 App 送来的一条 */
  static void handle(String in) {
    int nl = in == null ? -1 : in.indexOf('\n');
    if (nl < 0) return;
    String[] h = in.substring(0, nl).split(" ");
    if (h.length < 4 || !session.equals(h[0])) return;
    String text = in.substring(nl + 1), res = "ok";
    try {
      synchronized (LOCK) {
        switch (h[2]) {
          case "c":
            holding = false;
            saved = null;
            put(text, h[3].equals("s"));
            break;
          case "p":
            if (!holding) {
              try {
                saved = get();
              } catch (Exception e) {  // 读不到原来的：照样输入，之后清空，不把输入的文字留在剪贴板里
                saved = null;
              }
              holding = true;
            }
            put(text, true);
            break;
          case "r":
            restore();
            break;
          default:
            res = "! 不认识的命令 " + h[2];
        }
      }
    } catch (Exception e) {
      res = "! " + why(e);
    }
    write("ack", session + " " + h[1] + " " + res);
  }

  private static void put(String text, boolean secret) throws Exception {
    last = text;  // 先记再放：回调可能在 call 返回之前就到了（它等 LOCK）
    ClipData c = ClipData.newPlainText("", text);
    extra(c, secret);
    call(SHELL_UID, "setPrimaryClip", c, SHELL);
  }

  private static void restore() throws Exception {
    if (!holding) return;  // 输入期间用户自己又复制了东西：别盖掉
    ClipData c = saved;
    holding = false;
    saved = null;
    String t = text(c);
    last = t;
    if (c != null) {
      try {
        extra(c, false);
        // 用 root 放：内容里有别的应用的文件地址时，shell 没资格转授，会被拒绝
        call(0, "setPrimaryClip", c, SHELL);
        return;
      } catch (Exception e) {
        if (t != null) {
          put(t, false);
          return;
        }
      }
    }
    call(SHELL_UID, "clearPrimaryClip", null, SHELL);
  }

  private static void extra(ClipData c, boolean secret) {
    ClipDescription d = c.getDescription();
    PersistableBundle e = d.getExtras() == null ? new PersistableBundle() : new PersistableBundle(d.getExtras());
    e.putBoolean(NO_OVERLAY, true);
    if (secret) e.putBoolean(SENSITIVE, true);
    d.setExtras(e);
  }

  /** 虚拟机里的剪贴板变了 */
  static void changed() {
    try {
      synchronized (LOCK) {
        if (!sync && !holding) return;
        ClipData c = get();
        if (c == null) return;  // 清空（安卓约一小时自动清一次）、锁屏时读不到：不往手机上清
        String s = text(c);
        if (s != null && s.equals(last)) return;
        holding = false;  // 真的是新复制的：之前替用户留着的那份作废
        saved = null;
        if (s == null) return;  // 图片、文件：只传文字
        last = s;
        if (!sync) return;
        if (s.length() > MAX) {
          note("long " + s.length());
          return;
        }
        PersistableBundle e = c.getDescription() == null ? null : c.getDescription().getExtras();
        write("g2h", session + " " + ++outSeq + (e != null && e.getBoolean(SENSITIVE) ? " s\n" : " -\n") + s);
      }
    } catch (Exception e) {
      fail(e);
    }
  }

  private static String text(ClipData c) {
    CharSequence t = c == null || c.getItemCount() == 0 ? null : c.getItemAt(0).getText();
    return t == null || t.length() == 0 ? null : t.toString();
  }

  private static ClipData get() throws Exception {
    Exception first = null;
    int uid = reader();
    if (uid > 0) {
      try {
        return (ClipData) call(uid, "getPrimaryClip", null, READER);
      } catch (Exception e) {
        first = e;
      }
    }
    try {
      return (ClipData) call(SHELL_UID, "getPrimaryClip", null, SHELL);  // 能读，但虚拟机里会弹「已粘贴」提示
    } catch (Exception e) {
      throw first != null ? first : e;
    }
  }

  /** 用系统界面的身份读时它的 uid；0 = 用 shell。安卓 10 到 12L 的系统界面没有后台读的权限，读到的只会是空的，也不报错 */
  static int reader() {
    return sdk < 33 ? 0 : uidOf(READER);
  }

  /** 包的 uid，从系统的 packages.list 查（「包名 uid …」一行一个）；没有返回 0 */
  static int uidOf(String pkg) {
    if (readerUid > 0) return readerUid;
    String s = read(packages, 4 << 20);
    if (s == null) return 0;
    for (String l : s.split("\n")) {
      if (!l.startsWith(pkg + " ")) continue;
      try {
        return readerUid = Integer.parseInt(l.split(" ")[1]);
      } catch (RuntimeException e) {
        return 0;
      }
    }
    return 0;
  }

  static Object call(int uid, String name, Object first, String pkg) throws Exception {
    for (Method m : Class.forName("android.content.IClipboard").getMethods()) {
      if (!m.getName().equals(name)) continue;
      Object[] v = fill(m.getParameterTypes(), first, pkg);
      if (uid != 0) euid.set(uid);
      try {
        return m.invoke(clip, v);
      } catch (InvocationTargetException e) {
        throw e.getCause() instanceof Exception ? (Exception) e.getCause() : e;
      } finally {
        if (uid != 0) euid.set(0);
      }
    }
    throw new NoSuchMethodException(name);
  }

  /**
   * 按参数类型填，不写死签名（安卓 10 到 16 陆续加了 attributionTag、deviceId）：第一个 String 是包名，其余 null；
   * 数字是 0（用户 0、默认设备），开关是 false，类型对得上的放主参数，不认识的放 null。
   */
  static Object[] fill(Class<?>[] p, Object first, String pkg) {
    Object[] v = new Object[p.length];
    boolean named = false;
    for (int i = 0; i < p.length; i++) {
      if (p[i] == String.class) {
        v[i] = named ? null : pkg;
        named = true;
      } else if (p[i] == int.class) v[i] = 0;
      else if (p[i] == long.class) v[i] = 0L;
      else if (p[i] == boolean.class) v[i] = false;
      else v[i] = p[i].isInstance(first) ? first : null;
    }
    return v;
  }

  static final class Listener extends Binder {
    Listener() {
      attachInterface(null, LISTENER);
    }

    @Override
    protected boolean onTransact(int code, Parcel in, Parcel out, int flags) throws RemoteException {
      if (code == FIRST_CALL_TRANSACTION) {  // dispatchPrimaryClipChanged，这个接口只有它一个方法
        changed();
        return true;
      }
      return super.onTransact(code, in, out, flags);
    }
  }

  // ---- 文件 ----

  private static String why(Exception e) {
    String s = (e.getClass().getSimpleName() + "：" + e.getMessage()).replace('\n', ' ');
    return s.length() > 200 ? s.substring(0, 200) : s;
  }

  private static void fail(Exception e) {
    String s = why(e);
    if (s.equals(lastErr)) return;  // 服务没起来时每 0.3 秒失败一次，只说一遍
    lastErr = s;
    note("err sdk" + Build.VERSION.SDK_INT + " " + s);
  }

  private static synchronized void note(String s) {
    write("note", session + " " + ++noteSeq + " " + s);
  }

  /** 第一行按空格切开；没有这个文件返回 null。每次轮询都读，所以只读开头一小块 */
  static String[] head(String name) {
    String s = read(name, 200);
    if (s == null) return null;
    int nl = s.indexOf('\n');
    return (nl < 0 ? s : s.substring(0, nl)).split(" ");
  }

  static String read(String name, int max) {
    return read(new File(dir, name), max);
  }

  private static String read(File f, int max) {
    try (FileInputStream in = new FileInputStream(f)) {
      java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
      byte[] b = new byte[Math.min(max, 1 << 16)];
      int r;
      while (o.size() < max && (r = in.read(b, 0, Math.min(b.length, max - o.size()))) > 0) o.write(b, 0, r);
      return new String(o.toByteArray(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      return null;
    }
  }

  static synchronized void write(String name, String s) {
    File t = new File(dir, name + ".tmp");
    try (FileOutputStream o = new FileOutputStream(t)) {
      o.write(s.getBytes(StandardCharsets.UTF_8));
    } catch (IOException e) {
      return;
    }
    t.renameTo(new File(dir, name));
  }
}
