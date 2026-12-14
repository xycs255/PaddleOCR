package com.xycs.vmbench;

import android.app.Service;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.Process;

/**
 * 在独立进程 {@code :gputrace}（AndroidManifest 声明，exported=false）里跑 {@link GpuTraceNative#run}。
 * 为什么不在主进程：seccomp 过滤器装上就卸不掉、会被线程继承，SIGSYS 处理函数是进程级的；主进程里 EGL / Vulkan 已经初始化过。
 *
 * <p>协议（Messenger）：主进程发 {@link #MSG_RUN}（Bundle：outDir / budgetMs / flags，replyTo 是主进程的 Messenger）；
 * 这里先回 {@link #MSG_HELLO}（Bundle：pid，主进程超时按 pid 杀），工作线程跑完再回 {@link #MSG_DONE}（Bundle：lines）。
 * Bundle 里的 K_MODE：0 = G0B 的 {@link GpuTraceNative#run}（默认，G0B 不发这个键），1 = G0C 的 {@link GpuTraceNative#runG0c}。
 * 进程崩溃 / 看门狗收尾时没有 MSG_DONE，主进程在 Service 断开或超时后读 outDir/trace-lines.txt。
 */
public final class GpuTraceService extends Service {
  static final int MSG_RUN = 1, MSG_HELLO = 2, MSG_DONE = 3;
  static final String K_OUT = "outDir", K_BUDGET = "budgetMs", K_FLAGS = "flags", K_PID = "pid", K_LINES = "lines", K_MODE = "mode";
  /** K_MODE：0 = G0B（run，默认），1 = G0C（runG0c） */
  static final int MODE_G0B = 0, MODE_G0C = 1;

  private final Handler handler = new Handler(Looper.getMainLooper()) {
    @Override
    public void handleMessage(Message msg) {
      if (msg.what != MSG_RUN) return;
      final Messenger to = msg.replyTo;
      Bundle b = msg.getData();
      final String out = b == null ? "" : b.getString(K_OUT, "");
      final int budget = b == null ? 25_000 : b.getInt(K_BUDGET, 25_000);
      final int flags = b == null ? GpuTraceNative.FLAGS_DEFAULT : b.getInt(K_FLAGS, GpuTraceNative.FLAGS_DEFAULT);
      final int mode = b == null ? MODE_G0B : b.getInt(K_MODE, MODE_G0B);
      send(to, MSG_HELLO, K_PID, String.valueOf(Process.myPid()));
      // 不在主线程里阻塞：run 要几十秒，期间 binder / Looper 要能继续
      Thread t = new Thread(() -> {
        String lines;
        try {
          String id = mode == MODE_G0C ? "trace.g0c.run" : "trace.real";
          if (!GpuTraceNative.available()) lines = "G0 SKIP " + id + " reason=no_lib detail=" + GpuVerdict.sanitize(String.valueOf(GpuTraceNative.loadError)).replace(' ', '_');
          else if (mode == MODE_G0C) lines = GpuTraceNative.hasG0c() ? GpuTraceNative.runG0c(out, budget, flags) : "G0 SKIP trace.g0c.run reason=old_lib";
          else lines = GpuTraceNative.run(out, budget, flags);
        } catch (Throwable e) {
          lines = "G0 FAIL " + (mode == MODE_G0C ? "trace.g0c.run" : "trace.real") + " reason=" + e.getClass().getSimpleName();
        }
        send(to, MSG_DONE, K_LINES, lines == null ? "" : lines);
      }, "gputrace-run");
      t.setDaemon(true);
      t.start();
    }
  };

  private final Messenger messenger = new Messenger(handler);

  private static void send(Messenger to, int what, String key, String value) {
    if (to == null) return;
    try {
      Message m = Message.obtain(null, what);
      Bundle b = new Bundle();
      b.putString(key, value);
      m.setData(b);
      to.send(m);
    } catch (Throwable ignored) {
      // 主进程已经不等了
    }
  }

  @Override
  public IBinder onBind(Intent intent) {
    return messenger.getBinder();
  }
}
