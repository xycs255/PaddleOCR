package com.xycs.vmbench;

/**
 * 从 ui/Actions.kt 的 phantomLimitOff 原样搬来的公开外观：引擎（Java）和远程实验室（labapp）不必反向依赖 Kotlin 界面文件。
 * 行为不变：反射读系统属性，"false" -> true，"true" -> false，其它 -> null。
 */
public final class HostFacts {
  private HostFacts() {}

  private static final String PHANTOM_KEY = "persist.sys.fflag.override.settings_enable_monitor_phantom_procs";
  private static volatile java.lang.reflect.Method sysPropGet;
  private static volatile boolean sysPropTried;
  private static volatile Reader reader;

  /** 系统属性读取器（不用 java.util.function.Function：它是 API 24，minSdk 是 23）。 */
  interface Reader {
    String get(String key);
  }

  /** 安卓 14「停用子进程限制」= 特性开关 settings_enable_monitor_phantom_procs 设成 false；停用了返回 true，没停用 false，查不到 null。 */
  public static Boolean phantomLimitOff() {
    String v = read(PHANTOM_KEY);
    if ("false".equals(v)) return Boolean.TRUE;
    if ("true".equals(v)) return Boolean.FALSE;
    return null;
  }

  private static String read(String key) {
    Reader r = reader;
    if (r != null) {
      try {
        String s = r.get(key);
        return s == null ? "" : s;
      } catch (RuntimeException e) {
        return "";
      }
    }
    try {
      java.lang.reflect.Method m = sysPropGet;
      if (m == null && !sysPropTried) {
        sysPropTried = true;
        try {
          m = Class.forName("android.os.SystemProperties").getMethod("get", String.class);
        } catch (Exception e) {
          m = null;
        }
        sysPropGet = m;
      }
      if (m == null) return "";
      Object o = m.invoke(null, key);
      return o == null ? "" : (String) o;
    } catch (Exception e) {
      return "";
    }
  }

  /** 测试注入读取器（Robolectric 里没有真的 SystemProperties）；传 null 还原。 */
  static void setReaderForTest(Reader r) {
    reader = r;
  }
}
