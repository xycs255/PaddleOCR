package com.xycs.vmbench;

import android.app.Activity;
import android.app.LocaleManager;
import android.content.Context;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.os.Build;
import android.os.LocaleList;
import java.util.Locale;

/**
 * 界面文字的语言，和不在 Compose 里的代码拿文字的统一入口：服务、通知、引擎给人看的话、界面里点击以后才拼的话都用 {@link #get}。
 * Compose 里直接 stringResource。写日志、诊断摘要、发给我们看的报告不走这里，一直是中文。
 *
 * <p>文字在 res/values（英文，别的语言的手机也用它）和 res/values-zh（中文）。选的语言：安卓 13 起交给系统（LocaleManager，
 * 系统设置里也能改），以下存在 prefs 的 lang 里、自己包 Context。换语言不动引擎，开着的虚拟机不受影响。
 */
public final class Words {
  /** 安卓 12 及以下存选的语言：空 = 跟随系统 */
  static final String PREF = "lang";
  public static final String SYSTEM = "", ZH = "zh-CN", EN = "en";

  private static volatile Context app;
  /** 安卓 12 及以下：按选的语言包好的，和包它时的系统设置 */
  private static Context wrapped;
  private static String wrappedTag;
  private static Configuration wrappedOn;
  /** {@link #both} 用的中文、英文 */
  private static Resources[] pair;

  private Words() {}

  /** VmStore 建的时候调；没有 VmStore 的进程（重新打开、远程测试）自己先调一次。一个进程只有一个 App，重复调没关系 */
  public static void init(Context c) {
    Context a = c.getApplicationContext() != null ? c.getApplicationContext() : c;
    if (a != app) pair = null;
    app = a;
  }

  /** init 过没有：没有时拿不到文字 */
  static boolean ready() {
    return app != null;
  }

  /** 现在的语言的一段文字；没有占位符时不要传 args */
  public static String get(int id, Object... args) {
    Resources r = res();
    return r == null ? "" : args.length == 0 ? r.getString(id) : r.getString(id, args);
  }

  /** 数量词（plurals）：n 决定单复数，也是第一个占位符时要在 args 里再写一次 */
  public static String count(int id, int n, Object... args) {
    Resources r = res();
    return r == null ? "" : r.getQuantityString(id, n, args);
  }

  /** 中文和英文两种写法都要：搜索用，界面是哪种语言都搜得到 */
  public static String[] both(int id) {
    Context c = app;
    if (c == null) return new String[] {"", ""};
    synchronized (Words.class) {
      if (pair == null) {
        pair = new Resources[2];
        String[] tags = {ZH, EN};
        for (int i = 0; i < 2; i++) {
          Configuration k = new Configuration(c.getResources().getConfiguration());
          k.setLocales(LocaleList.forLanguageTags(tags[i]));
          pair[i] = c.createConfigurationContext(k).getResources();
        }
      }
      return new String[] {pair[0].getString(id), pair[1].getString(id)};
    }
  }

  private static Resources res() {
    Context c = app;
    return c == null ? null : ctx(c).getResources();
  }

  private static synchronized Context ctx(Context c) {
    String tag = Build.VERSION.SDK_INT >= 33 ? SYSTEM : chosen(c);
    if (tag.isEmpty()) return c;
    Configuration now = c.getResources().getConfiguration();
    if (wrapped == null || !tag.equals(wrappedTag) || !now.equals(wrappedOn)) {
      wrappedOn = new Configuration(now);
      Configuration k = new Configuration(now);
      k.setLocales(LocaleList.forLanguageTags(tag));
      wrapped = c.createConfigurationContext(k);
      wrappedTag = tag;
    }
    return wrapped;
  }

  /** 选的语言：{@link #SYSTEM} / {@link #ZH} / {@link #EN} */
  public static String chosen(Context c) {
    String t;
    if (Build.VERSION.SDK_INT >= 33) {
      LocaleManager m = c.getSystemService(LocaleManager.class);
      LocaleList l = m == null ? null : m.getApplicationLocales();
      t = l == null || l.isEmpty() ? "" : l.get(0).getLanguage();
    } else {
      t = prefs(c).getString(PREF, "");
    }
    return t == null || t.isEmpty() ? SYSTEM : t.startsWith("zh") ? ZH : EN;
  }

  private static android.content.SharedPreferences prefs(Context c) {
    return c.getSharedPreferences(VmStore.PREFS, Context.MODE_PRIVATE);
  }

  /** 换语言，马上生效。安卓 13 起系统改好配置后界面自己重画；以下重建一次窗口（页面栈、滚动位置都在，引擎不动） */
  public static void choose(Activity a, String tag) {
    if (tag.equals(chosen(a))) return;
    if (Build.VERSION.SDK_INT >= 33) {
      a.getSystemService(LocaleManager.class).setApplicationLocales(LocaleList.forLanguageTags(tag));
      return;
    }
    prefs(a).edit().putString(PREF, tag).apply();
    a.recreate();
  }

  /** 安卓 12 及以下：Activity 的 attachBaseContext 里调，只改语言，方向、字号这些照旧跟着系统 */
  static void attach(Activity a, Context base) {
    if (Build.VERSION.SDK_INT >= 33) return;
    String tag = chosen(base);
    if (tag.isEmpty()) return;
    Configuration k = new Configuration();
    k.fontScale = 0;  // 0 = 不改
    k.setLocales(LocaleList.forLanguageTags(tag));
    a.applyOverrideConfiguration(k);
  }

  /** 手机自己的语言，不管 App 里选了什么：给虚拟机设语言、写「当前为简体中文」用 */
  static Locale phone(Context c) {
    if (Build.VERSION.SDK_INT >= 33 && !chosen(c).isEmpty()) {
      LocaleList l = c.getSystemService(LocaleManager.class).getSystemLocales();
      if (!l.isEmpty()) return l.get(0);
    }
    return Resources.getSystem().getConfiguration().locale;
  }

  /** 现在显示的是不是中文 */
  public static boolean zh() {
    Resources r = res();
    return r != null && "zh".equals(r.getConfiguration().getLocales().get(0).getLanguage());
  }
}
