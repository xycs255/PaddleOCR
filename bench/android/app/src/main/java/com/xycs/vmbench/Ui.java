package com.xycs.vmbench;

import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 「虚拟安卓」界面的配色和控件样式（纯代码，没有资源文件）。跟随手机的深色模式。
 * 状态分四级：空闲（灰）、进行中（琥珀）、完成（绿）、出错（红）。
 */
final class Ui {
  static final int IDLE = 0, WORK = 1, OK = 2, ERR = 3;

  final Context c;
  final boolean dark;
  final float density;
  final int bg, surface, surfaceHi, text, text2, outline, primary, onPrimary, primaryContainer, onPrimaryContainer;
  final int danger, dangerContainer, onDangerContainer;
  final int termBg = 0xFF0E1116, termText = 0xFFC9D1D9, keyBar = 0xFF161A21, keyFg = 0xFFE6E8EC;

  Ui(Context c) {
    this.c = c;
    density = c.getResources().getDisplayMetrics().density;
    dark = (c.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
    if (dark) {
      bg = 0xFF111318; surface = 0xFF1C1F26; surfaceHi = 0xFF262A33; text = 0xFFE6E8EC; text2 = 0xFF9AA0AA; outline = 0xFF343944;
      primary = 0xFF8AB4F8; onPrimary = 0xFF0B1F44; primaryContainer = 0xFF24324D; onPrimaryContainer = 0xFFD6E3FF;
      danger = 0xFFF28B82; dangerContainer = 0xFF4A2326; onDangerContainer = 0xFFFFDAD6;
    } else {
      bg = 0xFFF4F6FA; surface = 0xFFFFFFFF; surfaceHi = 0xFFEDF0F5; text = 0xFF1B1D22; text2 = 0xFF5F6670; outline = 0xFFE0E4EA;
      primary = 0xFF2F6FED; onPrimary = 0xFFFFFFFF; primaryContainer = 0xFFE3ECFF; onPrimaryContainer = 0xFF0B3A8F;
      danger = 0xFFD93025; dangerContainer = 0xFFFCE4E2; onDangerContainer = 0xFF8C1D18;
    }
  }

  int dp(float v) {
    return Math.round(v * density);
  }

  /** 状态灯颜色 */
  int stateColor(int level) {
    switch (level) {
      case WORK: return dark ? 0xFFFDD663 : 0xFFE8A000;
      case OK: return dark ? 0xFF81C995 : 0xFF1E9E5A;
      case ERR: return danger;
      default: return dark ? 0xFF6B717C : 0xFFB0B6BF;
    }
  }

  /** 状态行的底色（很淡，和状态灯同色系） */
  int stateTint(int level) {
    int col = stateColor(level);
    if (level == IDLE) return surfaceHi;
    return blend(surface, col, dark ? 0.16f : 0.10f);
  }

  static int blend(int a, int b, float t) {
    int r = Math.round(Color.red(a) + (Color.red(b) - Color.red(a)) * t);
    int g = Math.round(Color.green(a) + (Color.green(b) - Color.green(a)) * t);
    int bl = Math.round(Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t);
    return Color.rgb(r, g, bl);
  }

  GradientDrawable round(int color, float radiusDp) {
    GradientDrawable d = new GradientDrawable();
    d.setColor(color);
    d.setCornerRadius(dp(radiusDp));
    return d;
  }

  GradientDrawable outlined(int fill, int stroke, float radiusDp) {
    GradientDrawable d = round(fill, radiusDp);
    d.setStroke(Math.max(1, dp(1)), stroke);
    return d;
  }

  Drawable ripple(Drawable content, float radiusDp) {
    int rc = dark ? 0x33FFFFFF : 0x1F000000;
    return new RippleDrawable(ColorStateList.valueOf(rc), content, round(0xFF000000, radiusDp));
  }

  /** 卡片：圆角 20dp 的面板 */
  LinearLayout card() {
    LinearLayout l = new LinearLayout(c);
    l.setOrientation(LinearLayout.VERTICAL);
    l.setBackground(dark ? round(surface, 20) : outlined(surface, outline, 20));
    l.setPadding(dp(16), dp(14), dp(16), dp(16));
    return l;
  }

  TextView text(String s, float sp, int color, boolean bold) {
    TextView t = new TextView(c);
    t.setText(s);
    t.setTextSize(sp);
    t.setTextColor(color);
    if (bold) t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
    return t;
  }

  /** 按钮的四种样式：实心主按钮、浅色（tonal）、危险（停止）、纯文字 */
  static final int FILLED = 0, TONAL = 1, DANGER = 2, PLAIN = 3;

  Button button(String s, int style) {
    Button b = new Button(c);
    b.setText(s);
    b.setAllCaps(false);
    b.setStateListAnimator(null);
    b.setElevation(0);
    b.setMinHeight(0);
    b.setMinimumHeight(0);
    b.setMinWidth(0);
    b.setMinimumWidth(0);
    b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
    b.setGravity(Gravity.CENTER);
    style(b, style);
    return b;
  }

  void style(Button b, int style) {
    int fill, fg;
    switch (style) {
      case FILLED: fill = primary; fg = onPrimary; break;
      case DANGER: fill = dangerContainer; fg = onDangerContainer; break;
      case PLAIN: fill = Color.TRANSPARENT; fg = primary; break;
      default: fill = primaryContainer; fg = onPrimaryContainer; break;
    }
    boolean big = style == FILLED || style == DANGER;
    b.setTextSize(big ? 16 : 14);
    b.setPadding(dp(14), dp(big ? 13 : 9), dp(14), dp(big ? 13 : 9));
    b.setBackground(ripple(round(fill, 100), 100));
    // 不可用时整体变淡
    int disabledFg = blend(fg, fill == Color.TRANSPARENT ? surface : fill, 0.55f);
    b.setTextColor(new ColorStateList(new int[][] {{-android.R.attr.state_enabled}, {}}, new int[] {disabledFg, fg}));
  }

  /** 不可用时整个按钮变淡（光改字色在实心按钮上看不出来） */
  static void enable(View v, boolean on) {
    v.setEnabled(on);
    v.setAlpha(on ? 1f : 0.4f);
  }

  /** 纯代码画的小图标（不依赖字体里有没有这些符号） */
  static final class Icon extends View {
    static final int BACK = 0, HOME = 1, RECENT = 2, POWER = 3, FULL = 4, SEND = 5, MORE = 6, CHEVRON = 7, TIMER = 8;
    final int kind;
    final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

    Icon(Context c, int kind, int color) {
      super(c);
      this.kind = kind;
      p.setColor(color);
      p.setStyle(Paint.Style.STROKE);
      p.setStrokeCap(Paint.Cap.ROUND);
      p.setStrokeJoin(Paint.Join.ROUND);
    }

    void setColor(int color) {
      p.setColor(color);
      invalidate();
    }

    @Override
    protected void onDraw(Canvas cv) {
      float w = getWidth(), h = getHeight(), s = Math.min(w, h) * (kind <= FULL || kind == TIMER ? 0.27f : 0.42f), cx = w / 2, cy = h / 2;
      p.setStrokeWidth(Math.max(2f, s * 0.16f));
      p.setStyle(Paint.Style.STROKE);
      Path path = new Path();
      switch (kind) {
        case BACK:
          path.moveTo(cx + s * 0.55f, cy - s * 0.75f);
          path.lineTo(cx - s * 0.65f, cy);
          path.lineTo(cx + s * 0.55f, cy + s * 0.75f);
          path.close();
          cv.drawPath(path, p);
          break;
        case HOME:
          cv.drawCircle(cx, cy, s * 0.72f, p);
          break;
        case RECENT:
          cv.drawRoundRect(new RectF(cx - s * 0.65f, cy - s * 0.65f, cx + s * 0.65f, cy + s * 0.65f), s * 0.18f, s * 0.18f, p);
          break;
        case POWER:
          cv.drawArc(new RectF(cx - s * 0.75f, cy - s * 0.68f, cx + s * 0.75f, cy + s * 0.82f), -60, 300, false, p);
          cv.drawLine(cx, cy - s * 0.95f, cx, cy - s * 0.05f, p);
          break;
        case FULL: {
          float a = s * 0.8f, b = s * 0.35f;
          for (int sx = -1; sx <= 1; sx += 2)
            for (int sy = -1; sy <= 1; sy += 2) {
              path.moveTo(cx + sx * a, cy + sy * (a - b));
              path.lineTo(cx + sx * a, cy + sy * a);
              path.lineTo(cx + sx * (a - b), cy + sy * a);
            }
          cv.drawPath(path, p);
          break;
        }
        case SEND:
          s *= 0.6f;
          cx += s * 0.1f;
          p.setStyle(Paint.Style.FILL);
          path.moveTo(cx - s * 0.8f, cy - s * 0.8f);
          path.lineTo(cx + s * 0.9f, cy);
          path.lineTo(cx - s * 0.8f, cy + s * 0.8f);
          path.lineTo(cx - s * 0.45f, cy);
          path.close();
          cv.drawPath(path, p);
          break;
        case MORE:
          p.setStyle(Paint.Style.FILL);
          for (int i = -1; i <= 1; i++) cv.drawCircle(cx, cy + i * s * 0.62f, s * 0.15f, p);
          break;
        case CHEVRON:
          path.moveTo(cx - s * 0.25f, cy - s * 0.5f);
          path.lineTo(cx + s * 0.25f, cy);
          path.lineTo(cx - s * 0.25f, cy + s * 0.5f);
          cv.drawPath(path, p);
          break;
        case TIMER:
          cv.drawCircle(cx, cy + s * 0.12f, s * 0.68f, p);
          cv.drawLine(cx, cy + s * 0.12f, cx + s * 0.3f, cy - s * 0.2f, p);
          cv.drawLine(cx - s * 0.25f, cy - s * 0.88f, cx + s * 0.25f, cy - s * 0.88f, p);
          break;
      }
    }
  }
}
