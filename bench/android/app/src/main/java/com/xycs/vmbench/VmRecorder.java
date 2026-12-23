package com.xycs.vmbench;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.Surface;
import java.io.IOException;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 录屏：渲染器把显示的每一帧再画一份到视频编码器的输入 surface（只有虚拟机的画面，没有手机的通知，也没有声音）。
 *
 * <p>这里只有状态和先后顺序，编码器、渲染器都从外面传进来，可以离线测。顺序是固定的：
 * <ul>
 *   <li>开始：编码器先跑起来，再接到渲染器上（编码器没跑时收到的帧会被丢掉，静止的画面就只有那一帧）；
 *   <li>停止：先让渲染器放开 surface，再停编码器。前一步在调用者的线程里做完才返回，之后就能拆窗口、转屏；
 *       写完文件要零点几秒，放后台。
 * </ul>
 */
public final class VmRecorder {
  public static final int IDLE = 0, STARTING = 1, RECORDING = 2, STOPPING = 3;

  /** 一个视频文件和写它的编码器 */
  interface Encoder {
    Surface surface();

    void start() throws Exception;

    /** 把文件写完；一帧都没有时抛异常 */
    void finish() throws Exception;

    /** 收尾（每个 Encoder 都要调一次）：keep = true 公开到相册，返回给人看的位置；false 删掉文件 */
    String close(boolean keep) throws IOException;
  }

  interface Encoders {
    /** 尺寸是 16 的倍数；trouble 在编码器自己停下（出错、录到上限）时调，参数是原因 */
    Encoder open(int w, int h, int bitrate, Trouble trouble) throws Exception;
  }

  interface Trouble {
    void on(String why);
  }

  /** 渲染器 */
  interface Link {
    /** 返回编码器 surface 的真实尺寸 */
    int[] attach(Surface s, int w, int h) throws IOException;

    void detach();
  }

  /** 界面线程回调；msg 不为空时是要告诉用户的一句话 */
  public interface Listener {
    void on(int state, String msg);
  }

  private final Encoders encoders;
  private final Link link;
  private final Executor bg, ui;
  private volatile Listener listener;

  private volatile int state = IDLE;
  private Encoder enc;
  private volatile long startedNs;
  /** 还在开始的时候就要停：开始完马上停 */
  private String stopAsked;

  VmRecorder(Encoders encoders, Link link, Executor bg, Executor ui) {
    this.encoders = encoders;
    this.link = link;
    this.bg = bg;
    this.ui = ui;
  }

  public void setListener(Listener l) {
    listener = l;
  }

  public int state() {
    return state;
  }

  /** 录了多少秒；没在录是 0 */
  public long seconds() {
    return state == RECORDING ? (System.nanoTime() - startedNs) / 1_000_000_000L : 0;
  }

  private void tell(int st, String msg) {
    ui.execute(() -> {
      Listener l = listener;
      if (l != null) l.on(st, msg);
    });
  }

  /** 开始录，画面尺寸 gw×gh（横屏时是横的）；已经在录 / 还没收完返回 false */
  public boolean start(int gw, int gh) {
    synchronized (this) {
      if (state != IDLE) return false;
      state = STARTING;
      stopAsked = null;
    }
    tell(STARTING, null);
    bg.execute(() -> begin(gw, gh));
    return true;
  }

  private void begin(int gw, int gh) {
    Encoder e = null;
    String why = null;
    try {
      int[] size = GuestGeometry.recordSize(gw, gh);
      for (boolean retried = false; ; retried = true) {
        e = encoders.open(size[0], size[1], GuestGeometry.recordBitrate(size[0], size[1]), this::stop);
        e.start();
        int[] next = GuestGeometry.recordRetry(size, link.attach(e.surface(), size[0], size[1]));
        if (next == null || retried) break;  // 第二次还对不上就这样录：画面稍微变形，但不会缺
        link.detach();
        e.close(false);
        e = null;
        size = next;
      }
    } catch (Throwable t) {  // MediaRecorder 出错时各种 RuntimeException 都有
      why = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
      if (e != null) {
        link.detach();
        discard(e);
      }
    }
    String asked;
    synchronized (this) {
      if (why == null) {
        enc = e;
        startedNs = System.nanoTime();
        state = RECORDING;
      } else {
        state = IDLE;
      }
      asked = stopAsked;
    }
    if (why != null) {
      tell(IDLE, "录不了：" + why);
      return;
    }
    if (asked != null) stop(asked);
    else tell(RECORDING, "开始录屏：只有画面，没有声音。再打开工具点「停止」");
  }

  private static void discard(Encoder e) {
    try {
      e.close(false);
    } catch (Exception ignored) {
    }
  }

  /** 停止并保存，哪个线程调都行，重复调没关系。why = 自动停的原因（会写在提示里），用户自己点的传空串 */
  public void stop(String why) {
    Encoder e;
    synchronized (this) {
      if (state == STARTING) {
        stopAsked = why;
        return;
      }
      if (state != RECORDING) return;
      state = STOPPING;
      e = enc;
      enc = null;
    }
    link.detach();
    tell(STOPPING, null);
    bg.execute(() -> end(e, why));
  }

  private void end(Encoder e, String why) {
    String pre = why.isEmpty() ? "" : why + "，录屏停了。";
    String msg;
    boolean ok = false;
    try {
      e.finish();
      ok = true;
    } catch (Throwable ignored) {
    }
    try {
      String at = e.close(ok);
      msg = pre + (ok ? "录像已存到相册：" + at : "没录到画面，没有保存");
    } catch (Exception x) {
      msg = pre + "录像没存成：" + x.getMessage();
    }
    state = IDLE;
    tell(IDLE, msg);
  }

  // ---- 整个 App 一个 ----

  private static VmRecorder inst;

  public static synchronized VmRecorder get(Context c) {
    if (inst == null) {
      Context app = c.getApplicationContext();
      ThreadPoolExecutor ex = new ThreadPoolExecutor(1, 1, 20, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), r -> new Thread(r, "vm-record"));
      ex.allowCoreThreadTimeOut(true);
      Handler ui = new Handler(Looper.getMainLooper());
      inst = new VmRecorder((w, h, rate, trouble) -> new Mp4Encoder(app, w, h, rate, trouble), new Link() {
        @Override
        public int[] attach(Surface s, int w, int h) throws IOException {
          return VmGfx.startRecord(s, w, h);
        }

        @Override
        public void detach() {
          VmGfx.stopRecord();
        }
      }, ex, ui::post);
    }
    return inst;
  }

  /** 从没录过就什么也不做 */
  static void stopActive(String why) {
    VmRecorder r;
    synchronized (VmRecorder.class) {
      r = inst;
    }
    if (r != null) r.stop(why);
  }

  static synchronized boolean active() {
    return inst != null && inst.state != IDLE;
  }
}
