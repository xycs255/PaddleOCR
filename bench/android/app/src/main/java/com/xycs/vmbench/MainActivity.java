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
import android.text.TextUtils;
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
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.GZIPInputStream;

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
  private Button boot;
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
    title.setText("虚拟机机制测试（版本 16）");
    title.setTextSize(22);
    title.setTypeface(Typeface.DEFAULT_BOLD);
    root.addView(title);

    TextView hint = new TextView(this);
    hint.setText("「机制测试」：测这台手机上，普通 App 拦截系统调用、进程间交接、处理缺页各要多少时间，约一分钟。\n"
        + "「启动虚拟机内核」：把 Linux 内核当普通程序启动，进入一个最小系统，并在虚拟机里再测一遍，约两三分钟。\n"
        + "测试时请插上电源、别切到别的 App、别锁屏。测完点「分享」把结果发过来。");
    hint.setTextSize(14);
    hint.setPadding(0, dp(6), 0, dp(10));
    root.addView(hint);

    // 「虚拟安卓」页面：下载系统、启动安卓（有的桌面不显示第二个图标，所以这里也放一个入口）
    Button android = new Button(this);
    android.setText("打开「虚拟安卓」：下载系统 / 启动安卓");
    android.setAllCaps(false);
    android.setOnClickListener(v -> startActivity(new Intent(this, AndroidVmActivity.class)));
    root.addView(android, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

    LinearLayout buttons = new LinearLayout(this);
    buttons.setOrientation(LinearLayout.HORIZONTAL);
    start = button("机制测试");
    boot = button("启动虚拟机内核");
    buttons.addView(start);
    buttons.addView(boot);
    root.addView(buttons);
    LinearLayout buttons2 = new LinearLayout(this);
    buttons2.setOrientation(LinearLayout.HORIZONTAL);
    copy = button("复制结果");
    share = button("分享");
    buttons2.addView(copy);
    buttons2.addView(share);
    root.addView(buttons2);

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

    start.setOnClickListener(v -> run(false));
    boot.setOnClickListener(v -> run(true));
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

  private void run(boolean uml) {
    start.setEnabled(false);
    boot.setEnabled(false);
    copy.setEnabled(false);
    share.setEnabled(false);
    log.setLength(0);
    out.setText("");
    getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    String libDir = getApplicationInfo().nativeLibraryDir;
    new Thread(() -> {
      String end;
      try {
        end = uml ? bootKernel(libDir) : exec(Arrays.asList(new File(libDir, "libvmbench.so").getPath(), "7"), 300, null);
      } catch (Exception e) {
        end = "（运行失败：" + e + "）";
      }
      running = null;
      String e = end;
      ui.post(() -> {
        if (e != null) append(e);
        append("App 版本 16，Android " + Build.VERSION.RELEASE + "（API " + Build.VERSION.SDK_INT + "），"
            + Build.MANUFACTURER + " " + Build.MODEL + "，" + Build.HARDWARE);
        start.setEnabled(true);
        boot.setEnabled(true);
        copy.setEnabled(true);
        share.setEnabled(true);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
      });
    }).start();
  }

  /** 解压虚拟机磁盘，启动用户态内核（libuml.so），输出就是虚拟机的控制台。 */
  private String bootKernel(String libDir) throws Exception {
    File kernel = new File(libDir, "libuml.so");
    if (!kernel.exists()) return "（这个 APK 里没有虚拟机内核：编译时没运行 bench/uml/build.sh）";
    File disk = new File(getFilesDir(), "guest.ext4");
    post("准备虚拟机磁盘……");
    // 打包时 AGP 会把 .gz 资源解开存（APK 本身仍压缩），所以两个名字都试
    InputStream src;
    try {
      src = getAssets().open("guest.ext4");
    } catch (java.io.IOException notPlain) {
      src = new GZIPInputStream(getAssets().open("guest.ext4.gz"));
    }
    try (InputStream in = src; OutputStream os = new FileOutputStream(disk)) {
      byte[] buf = new byte[1 << 16];
      int n;
      while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
    }
    // 经 vmbench --run-pinned 启动：先绑到最快的两个核，再 exec 内核（子进程继承）
    List<String> cmd = new ArrayList<>(Arrays.asList(
        new File(libDir, "libvmbench.so").getPath(), "--run-pinned", kernel.getPath(), "mem=256M", "ubd0=" + disk.getPath(), "root=/dev/ubda", "rw",
        "init=/sbin/ginit", "VMB_ROUNDS=3", "con=null", "con0=null,fd:1", "seccomp=on"));
    post("启动：" + TextUtils.join(" ", cmd.subList(3, cmd.size())));
    return exec(cmd, 600, getCacheDir().getPath());
  }

  private void post(String line) {
    ui.post(() -> append(line));
  }

  /** 运行一个程序，逐行显示输出；超时就结束它。返回结束说明（正常结束为 null）。 */
  private String exec(List<String> cmd, int timeoutSec, String tmpDir) throws Exception {
    ProcessBuilder pb = new ProcessBuilder(cmd);
    pb.redirectErrorStream(true);
    if (tmpDir != null) pb.environment().put("TMPDIR", tmpDir);
    long t0 = System.nanoTime();
    Process p = pb.start();
    running = p;
    Thread reader = new Thread(() -> {
      try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
        String line;
        while ((line = r.readLine()) != null) {
          String l = line;
          double s = (System.nanoTime() - t0) / 1e9;
          post(l.startsWith("GUEST_") ? String.format("[%.1f 秒] %s", s, l) : l);
        }
      } catch (Exception ignored) {
      }
    });
    reader.start();
    // Process.waitFor(超时) 要 API 26，这里自己轮询
    long deadline = t0 + timeoutSec * 1_000_000_000L;
    Integer code = null;
    while (code == null) {
      try {
        code = p.exitValue();
      } catch (IllegalThreadStateException stillRunning) {
        if (System.nanoTime() > deadline) {
          p.destroy();
          reader.join(2000);
          return "（超过 " + timeoutSec + " 秒没结束，已强制停止）";
        }
        Thread.sleep(200);
      }
    }
    reader.join(2000);
    String took = String.format("（用时 %.1f 秒", (System.nanoTime() - t0) / 1e9);
    return code == 0 ? took + "）" : took + "，退出码 " + code + "）";
  }

  @Override
  protected void onDestroy() {
    Process p = running;
    if (p != null) p.destroy();
    super.onDestroy();
  }
}
