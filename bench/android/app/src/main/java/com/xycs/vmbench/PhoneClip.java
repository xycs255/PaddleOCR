package com.xycs.vmbench;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Build;
import android.os.PersistableBundle;

/**
 * 剪贴板同步的手机这一头。安卓 10 起只有在前台有焦点的 App 能读剪贴板，写不受限。
 *
 * <p>每次真的去读内容，手机都会弹一次「已粘贴」提示，所以先看描述里的时间戳（不弹提示），变了才读。都在界面线程调。
 */
public final class PhoneClip implements ClipboardManager.OnPrimaryClipChangedListener {
  /** 我们写进手机剪贴板时的标签：自己写的不再传回虚拟机 */
  static final String LABEL = "虚拟安卓里复制的";
  /** 远程测试页复制密钥时用的标签（RemoteLabSecretsScreen.CLIP_LABEL）：那把钥匙绝不能进虚拟机 */
  static final String LAB_LABEL = "远程测试密钥";
  private static final String SENSITIVE = "android.content.extra.IS_SENSITIVE";

  /** 虚拟机那一头 */
  interface Sink {
    /** 现在要不要手机上的内容（同步开着，助手也连通了） */
    boolean listening();

    void push(String text, boolean secret);
  }

  private final Sink guest;
  private final ClipboardManager cm;
  private boolean focused;
  private long seenAt;
  private String seenText;

  PhoneClip(Context c, Sink guest) {
    this.guest = guest;
    cm = (ClipboardManager) c.getSystemService(Context.CLIPBOARD_SERVICE);
  }

  /** 界面拿到 / 失去窗口焦点。readable = 有焦点，并且不在远程测试那几页（人正把令牌贴进来） */
  public void focus(boolean readable) {
    if (readable != focused && cm != null) {
      focused = readable;
      if (readable) cm.addPrimaryClipChangedListener(this);
      else cm.removePrimaryClipChangedListener(this);
    }
    check();
  }

  /** 助手刚连通：虚拟机那边是空的，手机上现有的内容算新的 */
  void fresh() {
    seenAt = 0;
    seenText = null;
    check();
  }

  @Override
  public void onPrimaryClipChanged() {
    check();
  }

  private void check() {
    if (!focused || cm == null || !guest.listening()) return;
    try {
      ClipDescription d = cm.getPrimaryClipDescription();
      if (d == null) return;
      CharSequence label = d.getLabel();
      if (label != null && (LABEL.contentEquals(label) || LAB_LABEL.contentEquals(label))) return;
      long t = Build.VERSION.SDK_INT >= 26 ? d.getTimestamp() : 0;
      if (t != 0 && t == seenAt) return;
      if (!d.hasMimeType("text/*")) return;
      ClipData c = cm.getPrimaryClip();
      if (c == null || c.getItemCount() == 0) return;
      seenAt = t;
      CharSequence s = c.getItemAt(0).getText();  // 不用 coerceToText：那会去打开别的 App 给的文件
      if (s == null || s.length() == 0) return;
      String text = s.toString();
      if (t == 0 && text.equals(seenText)) return;  // 老系统没有时间戳，只好比内容
      seenText = t == 0 ? text : null;
      PersistableBundle e = Build.VERSION.SDK_INT >= 24 ? d.getExtras() : null;
      guest.push(text, e != null && e.getBoolean(SENSITIVE));
    } catch (RuntimeException e) {  // 有的手机系统会拦剪贴板，抛 SecurityException
      android.util.Log.w("PhoneClip", "read failed: " + e.getClass().getSimpleName());
    }
  }

  /** 虚拟机里复制的 → 手机剪贴板 */
  void set(String text, boolean secret) {
    if (cm == null) return;
    try {
      ClipData c = ClipData.newPlainText(LABEL, text);
      if (secret && Build.VERSION.SDK_INT >= 24) {
        PersistableBundle e = new PersistableBundle();
        e.putBoolean(SENSITIVE, true);
        c.getDescription().setExtras(e);
      }
      cm.setPrimaryClip(c);
    } catch (RuntimeException e) {
      android.util.Log.w("PhoneClip", "write failed: " + e.getClass().getSimpleName());
    }
  }
}
