package com.xycs.vmbench;

import android.app.Service;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import java.util.ArrayList;

/**
 * 在独立进程 {@code :gpuqti}（AndroidManifest 声明，exported=false）里跑 {@link GpuQtiNative#consume}（试验）或 {@link GpuQtiNative#ladder}（梯子，v118）。
 * 为什么独立进程：句柄被改写后 mapper / gralloc 可能崩溃（试验的目的就是看它认不认），崩的只能是这个进程；主进程按 pid 杀掉它、读试验文件、换一个新进程续跑。
 *
 * <p>协议（Messenger）同 {@link GpuTraceService}：主进程发 {@link #MSG_RUN}（Bundle：op（OP_CONSUME 默认 / OP_LADDER）/ outDir / payload / fds（ParcelFileDescriptor 列表）/ prodInfo / startIdx / startRep（梯子里 startIdx = 起始级）/ budgetMs / mode（试验）/ flags、payQ、fdsQ（梯子），
 * replyTo 是主进程的 Messenger）；这里先回 {@link #MSG_HELLO}（pid），工作线程跑完回 {@link #MSG_DONE}（consume 的返回行）。进程死了就没有 MSG_DONE，主进程在服务断开后读 qti-trials.txt。
 */
public final class GpuQtiService extends Service {
  static final int MSG_RUN = 1, MSG_HELLO = 2, MSG_DONE = 3;
  static final String K_OUT = "outDir", K_PAY = "payload", K_FDS = "fds", K_INFO = "prodInfo", K_SIDX = "startIdx", K_SREP = "startRep", K_BUDGET = "budgetMs", K_PID = "pid", K_LINES = "lines",
      K_OP = "op", K_MODE = "mode", K_FLAGS = "flags", K_PAYQ = "payloadQ", K_FDSQ = "fdsQ";
  static final int OP_CONSUME = 0, OP_LADDER = 1;

  /** 进程级（不是实例级）：服务被解绑销毁再重建时进程可能还在，同一个进程里不再跑第二遍 */
  private static volatile boolean started;

  private final Handler handler = new Handler(Looper.getMainLooper()) {
    @Override
    @SuppressWarnings("deprecation")  // getParcelableArrayList(String)：minSdk 23，带 Class 的重载要 API 33
    public void handleMessage(Message msg) {
      if (msg.what != MSG_RUN) return;
      final Messenger to = msg.replyTo;
      Bundle b = msg.getData();
      send(to, MSG_HELLO, K_PID, String.valueOf(Process.myPid()));
      if (started || b == null) {  // 一个进程只跑一次（主进程每次换新进程）；再来的当作失败，别在同一个进程里再碰一遍 mapper
        closeAll(b);
        send(to, MSG_DONE, K_LINES, started ? "G0 FAIL qti.cons reason=reentry" : "G0 FAIL qti.cons reason=args");
        return;
      }
      started = true;
      final String out = b.getString(K_OUT, "");
      final byte[] pay = b.getByteArray(K_PAY);
      final byte[] payq = b.getByteArray(K_PAYQ);
      final int[] info = b.getIntArray(K_INFO);
      final int op = b.getInt(K_OP, OP_CONSUME), mode = b.getInt(K_MODE, 0), flags = b.getInt(K_FLAGS, 0);
      final int sidx = b.getInt(K_SIDX, 0), srep = b.getInt(K_SREP, 1), budget = b.getInt(K_BUDGET, 30_000);
      ArrayList<ParcelFileDescriptor> pfds = null, qfdsl = null;
      try {
        pfds = b.getParcelableArrayList(K_FDS);
        qfdsl = b.getParcelableArrayList(K_FDSQ);
      } catch (Throwable ignored) {
      }
      // 把 fd 的所有权取出来交给原生（原生用完会关；detachFd 之后 ParcelFileDescriptor 不再管它）
      final int[] fds = detach(pfds), qfds = detach(qfdsl);
      Thread t = new Thread(() -> {
        String lines;
        try {
          if (!GpuQtiNative.available()) lines = "G0 SKIP qti.cons reason=no_lib detail=" + GpuVerdict.sanitize(String.valueOf(GpuQtiNative.loadError)).replace(' ', '_');
          else if (op == OP_LADDER) lines = GpuQtiNative.ladder(out, pay, fds, payq, qfds, info, sidx, flags, budget);
          else lines = GpuQtiNative.consume(out, pay, fds, info, sidx, srep, budget, mode);
        } catch (Throwable e) {
          lines = "G0 FAIL qti.cons reason=" + e.getClass().getSimpleName();
        }
        send(to, MSG_DONE, K_LINES, lines == null ? "" : lines);
      }, "gpuqti-run");
      t.setDaemon(true);
      t.start();
    }
  };

  private static int[] detach(ArrayList<ParcelFileDescriptor> l) {
    int[] r = new int[l == null ? 0 : Math.min(8, l.size())];
    for (int i = 0; i < r.length; i++) {
      try {
        r[i] = l.get(i).detachFd();
      } catch (Throwable e) {
        r[i] = -1;
      }
    }
    return r;
  }

  @SuppressWarnings("deprecation")
  private static void closeAll(Bundle b) {
    try {
      if (b == null) return;
      for (String k : new String[] {K_FDS, K_FDSQ}) {
        ArrayList<ParcelFileDescriptor> l = b.getParcelableArrayList(k);
        if (l != null) for (ParcelFileDescriptor p : l) if (p != null) p.close();
      }
    } catch (Throwable ignored) {
    }
  }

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
