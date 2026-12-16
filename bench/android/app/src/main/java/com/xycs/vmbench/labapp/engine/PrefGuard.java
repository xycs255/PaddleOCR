package com.xycs.vmbench.labapp.engine;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.io.FileInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 还原日志：处理器要临时改引擎的三个选项（运行模式、同址测试、GPU 自检）之前，先把旧值写进
 * noBackupFilesDir/lab/prefs-undo.txt（临时文件 + 改名，原子）。正常路径由处理器自己还原并删日志；
 * 进程在中途被杀时，下次主进程里引擎命令服务启动（onCreate）调 {@link #recover}，把旧值写回去，
 * 免得「改完选项、进程被杀」把 cohostTest / gpuSelftest / runMode 永久留在被改的值。
 * 日志里只有这三个键和它们的旧值，没有任何用户数据。选项文件名与引擎存放选项的文件一致（测试里对拍）。
 */
public final class PrefGuard {
  private PrefGuard() {}

  /** 选项文件名，必须等于引擎存放选项的那个文件（"vm"） */
  static final String PREFS = "vm";
  static final String KEY_RUN_MODE = "runMode", KEY_COHOST = "cohostTest", KEY_G2 = "gpuSelftest";
  static final List<String> KEYS = Arrays.asList(KEY_RUN_MODE, KEY_COHOST, KEY_G2);

  private static final Object LOCK = new Object();
  /** 本进程里有一份没还原的 begin */
  private static boolean active;

  static File file(Context app) {
    return new File(new File(app.getNoBackupFilesDir(), "lab"), "prefs-undo.txt");
  }

  /** 旧值表：键只能是 {@link #KEYS}；runMode 的值 "0"/"1"，其余 "true"/"false" */
  public static Map<String, String> snapshot(int runMode, boolean cohost, boolean g2) {
    Map<String, String> m = new LinkedHashMap<String, String>();
    m.put(KEY_RUN_MODE, runMode == 1 ? "1" : "0");
    m.put(KEY_COHOST, String.valueOf(cohost));
    m.put(KEY_G2, String.valueOf(g2));
    return m;
  }

  /**
   * 写还原日志。已经有一份没还原的（嵌套）返回 false，调用方不许再改选项。
   * 上一个进程留下的日志（本进程里还没有 begin）先回滚再开始。
   */
  public static boolean begin(Context app, Map<String, String> old) {
    synchronized (LOCK) {
      try {
        if (active) return false;
        if (!valid(old)) return false;
        File f = file(app);
        if (f.exists()) applyAndDelete(app, f);  // 上个进程被杀留下的
        File dir = f.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) return false;
        File tmp = new File(dir, "prefs-undo.tmp");
        StringBuilder sb = new StringBuilder();
        for (String k : KEYS) if (old.containsKey(k)) sb.append(k).append('=').append(old.get(k)).append('\n');
        try (FileOutputStream o = new FileOutputStream(tmp)) {
          o.write(sb.toString().getBytes(StandardCharsets.UTF_8));
          o.getFD().sync();
        }
        if (!tmp.renameTo(f)) {  // 同一个目录里改名：在 Android 上会覆盖已有文件
          //noinspection ResultOfMethodCallIgnored
          tmp.delete();
          return false;
        }
        active = true;
        return true;
      } catch (IOException | RuntimeException e) {
        return false;
      }
    }
  }

  /** 把日志里的旧值写回并删日志；没有日志什么也不做（可重复调用，不抛异常）。 */
  public static void restore(Context app) {
    synchronized (LOCK) {
      try {
        File f = file(app);
        if (f.exists()) applyAndDelete(app, f);
      } catch (RuntimeException ignore) {
        // 尽力
      } finally {
        active = false;
      }
    }
  }

  /**
   * 引擎命令服务启动时、主界面 onCreate 时调：上次被杀时没还原的选项在这里回滚。不碰引擎，只写选项文件。
   * 本进程里正有一份没还原的 begin（会话还在改选项）时什么也不做，免得把进行中的会话的选项提前还原。
   */
  public static void recover(Context app) {
    synchronized (LOCK) {
      if (active) return;
      restore(app);
    }
  }

  private static boolean valid(Map<String, String> old) {
    if (old == null || old.isEmpty()) return false;
    for (Map.Entry<String, String> e : old.entrySet()) {
      if (!KEYS.contains(e.getKey())) return false;
      String v = e.getValue();
      if (KEY_RUN_MODE.equals(e.getKey())) {
        if (!"0".equals(v) && !"1".equals(v)) return false;
      } else if (!"true".equals(v) && !"false".equals(v)) {
        return false;
      }
    }
    return true;
  }

  private static byte[] readAll(File f) throws IOException {
    try (FileInputStream in = new FileInputStream(f)) {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buf = new byte[512];
      int n;
      while ((n = in.read(buf)) > 0 && out.size() < 4096) out.write(buf, 0, n);
      return out.toByteArray();
    }
  }

  private static void applyAndDelete(Context app, File f) {
    Map<String, String> m = new HashMap<String, String>();
    try {
      for (String line : new String(readAll(f), StandardCharsets.UTF_8).split("\n")) {
        int i = line.indexOf('=');
        if (i > 0) m.put(line.substring(0, i), line.substring(i + 1));
      }
    } catch (IOException e) {
      // 读不出来就当没有；下面照样删掉，免得每次启动都卡在一份坏文件上
    }
    if (valid(m)) {
      SharedPreferences.Editor ed = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit();
      if (m.containsKey(KEY_RUN_MODE)) ed.putInt(KEY_RUN_MODE, "1".equals(m.get(KEY_RUN_MODE)) ? 1 : 0);
      if (m.containsKey(KEY_COHOST)) ed.putBoolean(KEY_COHOST, "true".equals(m.get(KEY_COHOST)));
      if (m.containsKey(KEY_G2)) ed.putBoolean(KEY_G2, "true".equals(m.get(KEY_G2)));
      ed.commit();
    }
    //noinspection ResultOfMethodCallIgnored
    f.delete();
  }
}
