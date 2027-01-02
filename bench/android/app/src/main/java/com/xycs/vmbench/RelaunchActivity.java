package com.xycs.vmbench;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.view.Gravity;
import android.widget.TextView;
import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * 「重开 App」的跳板：渲染器每个进程只能按一种分辨率起一次，换分辨率要换掉整个主进程。
 * 主进程自己退出以后没有谁能把它拉起来（安卓 10 起后台不让开界面，用闹钟也不行），所以先在另一个进程里
 * 打开这一页，它在前台，由它结束主进程、等干净了再打开 {@link VmActivity}。
 *
 * <p>在自己的 :relaunch 进程里跑：这里绝不能碰 VmEngine / VmStore 这些单例，不然这个进程也会各自初始化一份。
 */
public final class RelaunchActivity extends Activity {
  static final String EXTRA_PID = "pid", EXTRA_BOOT = "boot";
  /** 主进程和虚拟机进程最多等这么久；再久也照样打开（那台开机会报错，总比卡在这一页强） */
  private static final long WAIT_MS = 6000, POLITE_MS = 1500;
  /** 我们自己起的程序（在原生库目录里）：主进程没了它们还可能活一会儿，占着 /data 和网络 */
  private static final String[] CHILDREN = {KernelTrust.LIB, KernelTrust.STUB, KernelTrust.PREV_LIB, KernelTrust.PREV_STUB, "libvmnet.so"};

  static Intent intent(Context c, int mainPid, String bootId) {
    return new Intent(c, RelaunchActivity.class).putExtra(EXTRA_PID, mainPid).putExtra(EXTRA_BOOT, bootId);
  }

  @Override
  protected void onCreate(Bundle state) {
    super.onCreate(state);
    TextView t = new TextView(this);
    Words.init(this);  // 这个进程里没有 VmStore
    t.setText(Words.get(R.string.engine_relaunch));
    t.setTextSize(16);
    t.setTextColor(0xFFF2F3F5);
    t.setBackgroundColor(0xE60B0C0F);
    t.setGravity(Gravity.CENTER);
    setContentView(t);
    int pid = getIntent().getIntExtra(EXTRA_PID, 0);
    String boot = getIntent().getStringExtra(EXTRA_BOOT);
    new Thread(() -> {
      // state 不为空 = 系统把这一页重建了，编号是上一次的，别再拿它去杀进程
      if (state == null && pid > 0 && pid != Process.myPid()) clean(new File("/proc"), pid, Process::killProcess, WAIT_MS, POLITE_MS);
      new Handler(Looper.getMainLooper()).post(() -> next(boot));
    }, "relaunch").start();
  }

  private void next(String boot) {
    Intent i = new Intent(this, VmActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
    if (boot != null) i.putExtra(EXTRA_BOOT, boot);
    startActivity(i);
    finish();
    // 这个进程没别的事了；留一秒让系统把界面切过去
    new Handler(Looper.getMainLooper()).postDelayed(() -> Process.killProcess(Process.myPid()), 1000);
  }

  interface Killer {
    void kill(int pid);
  }

  /** 结束主进程，等它和它起的虚拟机进程都没了；子进程过了 politeMs 还在就直接杀。全没了返回 true */
  static boolean clean(File proc, int mainPid, Killer k, long waitMs, long politeMs) {
    long t0 = SystemClock.elapsedRealtime();
    k.kill(mainPid);
    boolean forced = false;
    while (true) {
      List<Integer> left = children(proc);
      if (left.isEmpty() && !new File(proc, String.valueOf(mainPid)).exists()) return true;
      long t = SystemClock.elapsedRealtime() - t0;
      if (t >= waitMs) return false;
      if (!forced && t >= politeMs) {
        forced = true;
        for (int p : left) k.kill(p);
      }
      SystemClock.sleep(50);
    }
  }

  /** 还活着的虚拟机进程：看 /proc/&lt;pid&gt;/exe 指向哪（同一个 App 的进程才读得到，读不到的不是我们的） */
  static List<Integer> children(File proc) {
    List<Integer> out = new ArrayList<>();
    String[] ps = proc.list();
    if (ps == null) return out;
    for (String n : ps) {
      if (n.isEmpty() || n.charAt(0) < '0' || n.charAt(0) > '9') continue;
      String exe;
      try {
        exe = new File(proc, n + "/exe").getCanonicalFile().getName();
      } catch (Exception e) {  // 刚退出、不是我们的、已经是僵尸
        continue;
      }
      for (String c : CHILDREN) if (exe.equals(c)) out.add(Integer.parseInt(n));
    }
    return out;
  }
}
