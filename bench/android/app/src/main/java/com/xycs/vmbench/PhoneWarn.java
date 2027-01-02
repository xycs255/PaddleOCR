package com.xycs.vmbench;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import java.util.Locale;

/**
 * 一加、OPPO、realme 自带的清理在关一个应用以前会先说一声（「公平运行内存机制」）。格式和先后是反编译同型号公开系统查实的，用户手机上发不发要看日志：
 * <ul>
 * <li>{@link #TRIM}：头一次发现占得太多。大约 5 秒以后再量一次，降下来了就不关。
 * <li>{@link #KILL}：要关了，等我们回一句，最多等 5 秒。回不回都会关，所以先让虚拟机把数据写下去再回。
 * </ul>
 * 广播谁都能伪造，所以收到了只记一行、少用一点内存，不改设置。
 */
final class PhoneWarn extends BroadcastReceiver {
  static final String TRIM = "itgsa.intent.action.TRIM", KILL = "itgsa.intent.action.KILL";
  /** 通知的种类里 Java 堆的那种：和虚拟机的内存没有关系 */
  private static final int HEAP = 2000;
  /** 让虚拟机写数据最多等多久 */
  private static final long SAVE_MS = 3_500;

  interface Io {
    /** pss = 它量到的 MB，没说、说的是 Java 堆是 -1；heap = 说的是 Java 堆 */
    void warned(boolean kill, boolean heap, long pss, String say);

    /** 让虚拟机把没写的写下去。在单独的线程里调 */
    void save() throws Exception;
  }

  private final Io io;

  PhoneWarn(Io io) {
    this.io = io;
  }

  /** 虚拟机开着时才听。听不了就算了 */
  void listen(Context c) {
    IntentFilter f = new IntentFilter(TRIM);
    f.addAction(KILL);
    try {
      // 发的人不一定是系统用户，不放开就收不到
      if (Build.VERSION.SDK_INT >= 33) c.registerReceiver(this, f, Context.RECEIVER_EXPORTED);
      else c.registerReceiver(this, f);
    } catch (RuntimeException ignored) {
      // 少一个提醒
    }
  }

  void stop(Context c) {
    try {
      c.unregisterReceiver(this);
    } catch (RuntimeException ignored) {
      // 没注册上
    }
  }

  @Override
  public void onReceive(Context c, Intent i) {
    String a = i.getAction();
    boolean kill = KILL.equals(a);
    if (!kill && !TRIM.equals(a)) return;
    int type = 0, id = 0;
    long pss = -1, limit = -1;
    String why = "";
    IBinder back = null;
    try {
      Bundle b = i.getBundleExtra("common"), x = i.getBundleExtra("extra");
      if (b != null) {
        type = b.getInt("notifyType");
        id = b.getInt("notifyId");
        why = String.valueOf(b.getString("reason")).replaceAll("[^\\w .,:%-]", "");
        back = b.getBinder("callback");
      }
      if (x != null) {
        pss = number(x, "pss") / 1024;
        limit = number(x, "pssLimit") / 1024;
      }
    } catch (RuntimeException e) {
      why = "读不懂";  // 别人伪造的，或者格式变了
    }
    boolean heap = type == HEAP;
    if (heap || pss < 500 || pss > 100_000) pss = -1;
    io.warned(kill, heap, pss, String.format(Locale.ROOT, "%s，种类 %d%s%s", LogDigest.cut(why, 60), type, pss > 0 ? "，量到 " + pss + " MB" : "", limit > 0 ? "，上限写着 " + limit : ""));
    if (kill) answer(back, type, id);
  }

  private static long number(Bundle b, String k) {
    Object o = b.get(k);
    return o instanceof Number ? ((Number) o).longValue() : -1024;
  }

  private void answer(IBinder back, int type, int id) {
    Thread save = new Thread(() -> {
      try {
        io.save();
      } catch (Exception ignored) {
        // 没写完也要回
      }
    }, "mem-save");
    save.setDaemon(true);
    save.start();
    if (back == null) return;
    Thread t = new Thread(() -> {
      Parcel p = Parcel.obtain(), r = Parcel.obtain();
      try {
        save.join(SAVE_MS);
        p.writeInt(type);
        p.writeInt(id);
        p.writeInt(0);
        back.transact(1, p, r, 0);
      } catch (RemoteException | RuntimeException | InterruptedException ignored) {
        // 它等够了自己会往下走
      } finally {
        p.recycle();
        r.recycle();
      }
    }, "mem-answer");
    t.setDaemon(true);
    t.start();
  }
}
