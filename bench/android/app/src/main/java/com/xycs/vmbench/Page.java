package com.xycs.vmbench;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

/**
 * 盖满屏幕的一页（设置、开发者选项、KernelSU、存储……）：顶上返回 + 标题，下面一组组的行。
 * 纯代码，配色跟 {@link Ui}。行分三种：点了做事 / 弹单选的、带开关的、只显示的。
 */
final class Page {
  /** 单选的回调 */
  interface Pick {
    void on(int which);
  }

  /** 开关的回调 */
  interface Flip {
    void on(boolean checked);
  }

  final Activity a;
  final Ui u;
  final Dialog dialog;
  final LinearLayout body;
  private LinearLayout group;

  Page(Activity a, Ui u, String title) {
    this.a = a;
    this.u = u;
    dialog = new Dialog(a, u.dark ? android.R.style.Theme_Material_NoActionBar : android.R.style.Theme_Material_Light_NoActionBar);
    LinearLayout root = new LinearLayout(a);
    root.setOrientation(LinearLayout.VERTICAL);
    root.setBackgroundColor(u.bg);
    root.setOnApplyWindowInsetsListener((v, ins) -> {
      v.setPadding(ins.getSystemWindowInsetLeft(), ins.getSystemWindowInsetTop(), ins.getSystemWindowInsetRight(),
          ins.getSystemWindowInsetBottom());
      return ins.consumeSystemWindowInsets();
    });

    LinearLayout bar = new LinearLayout(a);
    bar.setGravity(Gravity.CENTER_VERTICAL);
    bar.setPadding(u.dp(4), u.dp(6), u.dp(16), u.dp(6));
    Ui.Icon back = new Ui.Icon(a, Ui.Icon.CHEVRON, u.text);
    back.setScaleX(-1f);  // 向右的箭头翻过来当返回
    back.setContentDescription("返回");
    back.setBackground(u.ripple(u.round(0, 100), 100));
    back.setOnClickListener(v -> dialog.dismiss());
    bar.addView(back, new LinearLayout.LayoutParams(u.dp(48), u.dp(48)));
    TextView t = u.text(title, 20, u.text, true);
    LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
    tl.setMarginStart(u.dp(4));
    bar.addView(t, tl);
    root.addView(bar);

    body = new LinearLayout(a);
    body.setOrientation(LinearLayout.VERTICAL);
    body.setPadding(u.dp(16), u.dp(4), u.dp(16), u.dp(24));
    ScrollView sv = new ScrollView(a);
    sv.addView(body);
    root.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
    dialog.setContentView(root);
    Window w = dialog.getWindow();
    if (w != null) {
      w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
      w.setStatusBarColor(u.bg);
      w.setNavigationBarColor(u.bg);
      if (!u.dark) {
        w.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
      }
    }
  }

  /** 新起一组：小标题 + 一张卡片，之后加的行都放进这张卡片 */
  Page section(String title) {
    TextView h = u.text(title, 13, u.primary, true);
    h.setPadding(u.dp(8), u.dp(18), 0, u.dp(8));
    body.addView(h);
    group = new LinearLayout(a);
    group.setOrientation(LinearLayout.VERTICAL);
    group.setBackground(u.dark ? u.round(u.surface, 20) : u.outlined(u.surface, u.outline, 20));
    group.setPadding(0, u.dp(4), 0, u.dp(4));
    body.addView(group);
    return this;
  }

  /** 组下面的一段说明（灰色小字，卡片外） */
  Page note(String s) {
    TextView n = u.text(s, 12, u.text2, false);
    n.setPadding(u.dp(8), u.dp(6), u.dp(8), 0);
    n.setLineSpacing(u.dp(2), 1f);
    body.addView(n);
    return this;
  }

  /** 一行：标题、下面一行说明（可空）、右边的值（可空）。返回值那一栏，方便以后改字 */
  TextView row(String title, String sub, String value, View.OnClickListener click) {
    LinearLayout r = new LinearLayout(a);
    r.setGravity(Gravity.CENTER_VERTICAL);
    r.setPadding(u.dp(16), u.dp(12), u.dp(12), u.dp(12));
    r.setMinimumHeight(u.dp(52));
    LinearLayout texts = new LinearLayout(a);
    texts.setOrientation(LinearLayout.VERTICAL);
    texts.addView(u.text(title, 15, u.text, false));
    if (sub != null && !sub.isEmpty()) {
      TextView s = u.text(sub, 12, u.text2, false);
      s.setPadding(0, u.dp(2), 0, 0);
      texts.addView(s);
    }
    r.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    TextView v = u.text(value == null ? "" : value, 14, click != null ? u.primary : u.text2, click != null);
    v.setGravity(Gravity.END);
    LinearLayout.LayoutParams vl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    vl.setMarginStart(u.dp(12));
    r.addView(v, vl);
    if (click != null) {
      r.setBackground(u.ripple(u.round(0, 0), 0));
      r.setOnClickListener(click);
      r.addView(new Ui.Icon(a, Ui.Icon.CHEVRON, u.text2), new LinearLayout.LayoutParams(u.dp(18), u.dp(18)));
    }
    group.addView(r);
    return v;
  }

  /** 弹单选框选一项，行上显示选中的那项 */
  TextView choice(String title, String sub, String[] items, int current, boolean enabled, Pick pick) {
    TextView[] holder = new TextView[1];
    int[] cur = {current};
    holder[0] = row(title, sub, items[current], v -> {
      if (!enabled) return;
      new AlertDialog.Builder(a).setTitle(title).setSingleChoiceItems(items, cur[0], (d, w) -> {
        d.dismiss();
        cur[0] = w;
        holder[0].setText(items[w]);
        pick.on(w);
      }).setNegativeButton("取消", null).show();
    });
    if (!enabled) disable(holder[0]);
    return holder[0];
  }

  /** 带开关的行 */
  Switch toggle(String title, String sub, boolean on, boolean enabled, Flip flip) {
    LinearLayout r = new LinearLayout(a);
    r.setGravity(Gravity.CENTER_VERTICAL);
    r.setPadding(u.dp(16), u.dp(10), u.dp(12), u.dp(10));
    r.setMinimumHeight(u.dp(52));
    LinearLayout texts = new LinearLayout(a);
    texts.setOrientation(LinearLayout.VERTICAL);
    texts.addView(u.text(title, 15, u.text, false));
    if (sub != null && !sub.isEmpty()) {
      TextView s = u.text(sub, 12, u.text2, false);
      s.setPadding(0, u.dp(2), 0, 0);
      texts.addView(s);
    }
    r.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    Switch sw = new Switch(a);
    sw.setChecked(on);
    sw.setEnabled(enabled);
    sw.setOnCheckedChangeListener((b, c) -> flip.on(c));
    r.addView(sw);
    if (enabled) {
      r.setBackground(u.ripple(u.round(0, 0), 0));
      r.setOnClickListener(v -> sw.toggle());
    } else {
      r.setAlpha(0.5f);
    }
    group.addView(r);
    return sw;
  }

  private static void disable(TextView valueView) {
    View r = (View) valueView.getParent();
    r.setAlpha(0.5f);
    r.setClickable(false);
  }

  void show() {
    dialog.show();
  }
}
