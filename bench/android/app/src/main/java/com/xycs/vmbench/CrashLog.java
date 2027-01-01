package com.xycs.vmbench;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Build;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;

/**
 * 闪退记录：没接住的异常写进 files/crash.txt（再交给系统照常闪退），下次打开 App 先弹出来，可以复制发给开发者。
 * 手机上没有 adb 时，这是唯一能看到「死在哪一行」的办法。
 */
final class CrashLog {
  private static boolean installed;

  private CrashLog() {}

  static File file(Context c) {
    return new File(c.getFilesDir(), "crash.txt");
  }

  static synchronized void install(Context c) {
    if (installed) return;
    installed = true;
    Context app = c.getApplicationContext();
    Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
    Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
      try {
        StringWriter sw = new StringWriter();
        e.printStackTrace(new PrintWriter(sw));
        String s = "时间：" + new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.ROOT).format(new java.util.Date())
            + "\nApp 版本：" + version(app)
            + "\n手机：" + Build.MANUFACTURER + " " + Build.MODEL + "，Android " + Build.VERSION.RELEASE + "（API " + Build.VERSION.SDK_INT + "）"
            + "\n线程：" + t.getName() + "\n\n" + sw;
        try (FileOutputStream o = new FileOutputStream(file(app))) {
          o.write(s.getBytes(StandardCharsets.UTF_8));
        }
      } catch (Throwable ignored) {
      }
      if (prev != null) prev.uncaughtException(t, e);
      else {  // 只有电脑上的单元测试会走到这里：不写出来，就只剩一句「退出码 10」
        e.printStackTrace(new java.io.PrintStream(new FileOutputStream(java.io.FileDescriptor.err), true));
        System.exit(10);
      }
    });
  }

  /** 上次闪退留下的记录：弹出来（复制 / 关闭），看过就删 */
  static void showIfAny(Activity a) {
    File f = file(a);
    if (!f.exists()) return;
    String s;
    try (FileInputStream in = new FileInputStream(f)) {
      byte[] b = new byte[(int) Math.min(f.length(), 64 * 1024)];
      int n = in.read(b);
      s = n > 0 ? new String(b, 0, n, StandardCharsets.UTF_8) : "";
    } catch (Exception e) {
      s = "";
    }
    f.delete();
    if (s.isEmpty()) return;
    final String text = s;
    Words.init(a);
    new AlertDialog.Builder(a)
        .setTitle(Words.get(R.string.engine_crash_title))
        .setMessage(Words.get(R.string.engine_crash_body) + "\n\n" + text)
        .setPositiveButton(Words.get(R.string.engine_crash_copy), (d, w) -> {
          ((ClipboardManager) a.getSystemService(Context.CLIPBOARD_SERVICE)).setPrimaryClip(ClipData.newPlainText("crash", text));
          android.widget.Toast.makeText(a, Words.get(R.string.engine_crash_copied), android.widget.Toast.LENGTH_SHORT).show();
        })
        .setNegativeButton(Words.get(R.string.engine_crash_close), null)
        .show();
  }

  private static String version(Context c) {
    try {
      return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
    } catch (Exception e) {
      return "?";
    }
  }
}
