package com.xycs.vmbench;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * 一个按钮：运行 vmbench（编在 APK 的 native 库目录里），把输出显示出来，可以复制、分享。
 * 测试在普通 App 的权限下运行——和将来的虚拟机 App 完全一样，所以测出来的就是虚拟机能用到的。
 */
public class MainActivity extends Activity {
  private final Handler ui = new Handler(Looper.getMainLooper());
  private final StringBuilder log = new StringBuilder();
  private TextView out;
  private ScrollView scroll;
  private Button start;
  private Button copy;
  private Button share;
  private volatile Process running;

  @Override
  protected void onCreate(Bundle state) {
    super.onCreate(state);
    int pad = dp(16);

    LinearLayout root = new LinearLayout(this);
    root.setOrientation(LinearLayout.VERTICAL);
    root.setPadding(pad, pad, pad, pad);
    if (Build.VERSION.SDK_INT >= 20) root.setFitsSystemWindows(true);

    TextView title = new TextView(this);
    title.setText("虚拟机机制测试");
    title.setTextSize(22);
    title.setTypeface(Typeface.DEFAULT_BOLD);
    root.addView(title);

    TextView hint = new TextView(this);
    hint.setText("测这台手机上，普通 App 拦截系统调用、进程间交接、处理缺页各要多少时间。"
        + "大约一分钟。测试时请插上电源、别切到别的 App、别锁屏。测完点「分享」把结果发过来。");
    hint.setTextSize(14);
    hint.setPadding(0, dp(6), 0, dp(10));
    root.addView(hint);

    LinearLayout buttons = new LinearLayout(this);
    buttons.setOrientation(LinearLayout.HORIZONTAL);
    start = button("开始测试");
    copy = button("复制结果");
    share = button("分享");
    buttons.addView(start);
    buttons.addView(copy);
    buttons.addView(share);
    root.addView(buttons);

    out = new TextView(this);
    out.setTypeface(Typeface.MONOSPACE);
    out.setTextSize(11);
    out.setTextIsSelectable(true);
    out.setPadding(0, dp(10), 0, dp(10));
    out.setGravity(Gravity.START);

    HorizontalScrollView hs = new HorizontalScrollView(this);
    hs.addView(out);
    scroll = new ScrollView(this);
    scroll.addView(hs);
    root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

    setContentView(root);

    start.setOnClickListener(v -> run());
    copy.setOnClickListener(v -> {
      ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
      cm.setPrimaryClip(ClipData.newPlainText("vmbench", log.toString()));
      Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show();
    });
    share.setOnClickListener(v -> {
      Intent i = new Intent(Intent.ACTION_SEND);
      i.setType("text/plain");
      i.putExtra(Intent.EXTRA_TEXT, log.toString());
      startActivity(Intent.createChooser(i, "分享测试结果"));
    });
    copy.setEnabled(false);
    share.setEnabled(false);
  }

  private Button button(String text) {
    Button b = new Button(this);
    b.setText(text);
    b.setAllCaps(false);
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
    lp.setMargins(0, 0, dp(6), 0);
    b.setLayoutParams(lp);
    return b;
  }

  private int dp(int v) {
    return Math.round(v * getResources().getDisplayMetrics().density);
  }

  private void append(String line) {
    log.append(line).append('\n');
    out.setText(log);
    scroll.post(() -> scroll.fullScroll(ScrollView.FOCUS_DOWN));
  }

  private void run() {
    start.setEnabled(false);
    copy.setEnabled(false);
    share.setEnabled(false);
    log.setLength(0);
    out.setText("");
    getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    String exe = new File(getApplicationInfo().nativeLibraryDir, "libvmbench.so").getPath();
    new Thread(() -> {
      String end;
      try {
        ProcessBuilder pb = new ProcessBuilder(exe, "7");
        pb.redirectErrorStream(true);
        Process p = pb.start();
        running = p;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
          String line;
          while ((line = r.readLine()) != null) {
            String l = line;
            ui.post(() -> append(l));
          }
        }
        int code = p.waitFor();
        end = code == 0 ? null : "（测试程序退出码 " + code + "）";
      } catch (Exception e) {
        end = "（运行失败：" + e + "）";
      }
      running = null;
      String e = end;
      ui.post(() -> {
        if (e != null) append(e);
        append("App 版本 1，Android " + Build.VERSION.RELEASE + "，" + Build.MANUFACTURER + " " + Build.MODEL);
        start.setEnabled(true);
        start.setText("再测一次");
        copy.setEnabled(true);
        share.setEnabled(true);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
      });
    }).start();
  }

  @Override
  protected void onDestroy() {
    Process p = running;
    if (p != null) p.destroy();
    super.onDestroy();
  }
}
