package com.xycs.vmbench;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.graphics.Color;
import android.os.Bundle;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * GPU 直通 G0B 的 surf.loop 要一个真的 Surface：全屏竖屏、黑底、屏幕常亮、不进最近任务，只有一个 SurfaceView。
 * 不用 Compose 对话框（和将来 VmScreen 的 SurfaceView 路径一致）。
 *
 * <p>握手：{@link GpuProbe} 工作线程调 {@link #open}（起 Activity，最多等 {@code waitMs} 毫秒 surfaceCreated），拿到 {@link Session}，
 * 把 {@code session.surface} 交给原生 {@code GpuProbeNative.surfLoop}，跑完调 {@link Session#close}（finish）。
 * 用户中途切走 / Surface 被销毁：{@code session.lost} 置位，销毁回调里最多等 1.5 秒让原生那边收尾；原生持有自己的
 * ANativeWindow 引用，缓冲队列被放弃后提交会报错，这些错误原生按 fill_err / 超时处理，不会崩。
 */
public final class GpuSurfActivity extends Activity implements SurfaceHolder.Callback {
  /** 一次 surf.loop 用的 Surface 句柄；线程安全 */
  static final class Session {
    private final CountDownLatch ready = new CountDownLatch(1);
    private final CountDownLatch workDone = new CountDownLatch(1);
    volatile Surface surface;
    volatile int width, height;
    /** Surface 被销毁 / 用户切走了 */
    volatile boolean lost;
    private volatile Activity activity;
    /** 随机令牌（非 0）：Intent 里带上，Activity 只认令牌对得上的那个 Session；起得太晚的旧 Activity（等待超时后才被系统拉起）拿不到后来的 Session */
    final long token = nextToken();

    private static long nextToken() {
      long t;
      do {
        t = new java.security.SecureRandom().nextLong();
      } while (t == 0);
      return t;
    }

    /** 等 surfaceCreated；false = 超时（用户没让它到前台 / 被切走） */
    boolean awaitSurface(int ms) {
      try {
        return ready.await(ms, TimeUnit.MILLISECONDS) && surface != null && surface.isValid() && !lost;
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return false;
      }
    }

    /** 原生那一边用完了（销毁回调里等它）；幂等 */
    void workFinished() {
      workDone.countDown();
    }

    /** 收尾：通知销毁回调、关掉 Activity；幂等，任何线程都能调 */
    void close() {
      workDone.countDown();
      final Activity a = activity;
      if (a != null) {
        try {
          a.runOnUiThread(a::finish);
        } catch (Throwable ignored) {
        }
      }
    }
  }

  private static final String EXTRA_TOKEN = "tok";

  /** 起 Activity 到 surfaceCreated 之间的交接；一次只有一个 */
  private static volatile Session pending;

  /**
   * 起全屏测试画面并等 Surface 就绪。拿不到返回 null（SKIP surf.loop reason=no_surface）；工作线程调。
   * 前台才起得来：App 在前台时用户点的按钮，起 Activity 不受后台启动限制。
   */
  static Session open(Context ctx, int waitMs) {
    Session s = new Session();
    pending = s;
    try {
      Intent in = new Intent(ctx, GpuSurfActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION).putExtra(EXTRA_TOKEN, s.token);
      ctx.startActivity(in);
    } catch (Throwable t) {
      pending = null;
      return null;
    }
    if (!s.awaitSurface(waitMs)) {
      s.lost = true;
      s.close();
      pending = null;
      return null;
    }
    return s;
  }

  private Session session;

  @Override
  protected void onCreate(Bundle b) {
    super.onCreate(b);
    Session p = pending;
    long tok = getIntent() != null ? getIntent().getLongExtra(EXTRA_TOKEN, 0L) : 0L;
    if (p == null || tok == 0L || p.token != tok) {  // 不是这次探路起的（系统恢复了旧实例，或起得太晚、探路早已放弃等待）：立刻关，不碰 pending
      finish();
      return;
    }
    session = p;
    pending = null;
    session.activity = this;
    try {
      setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
    } catch (Throwable ignored) {
    }
    getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON | WindowManager.LayoutParams.FLAG_FULLSCREEN);
    getWindow().getDecorView().setBackgroundColor(Color.BLACK);
    SurfaceView sv = new SurfaceView(this);
    sv.getHolder().addCallback(this);
    FrameLayout root = new FrameLayout(this);
    root.setBackgroundColor(Color.BLACK);
    root.addView(sv, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
    setContentView(root);
    hideBars();
  }

  @SuppressWarnings("deprecation")  // systemUiVisibility 在 30 起过时；minSdk 23 要用它
  private void hideBars() {
    try {
      View v = getWindow().getDecorView();
      v.setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
          | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    } catch (Throwable ignored) {
    }
  }

  @Override
  public void surfaceCreated(SurfaceHolder holder) {
    // 尺寸要等 surfaceChanged；这里先不放行
  }

  @Override
  public void surfaceChanged(SurfaceHolder holder, int format, int w, int h) {
    Session s = session;
    if (s == null) return;
    if (s.surface == null && w > 0 && h > 0) {
      s.width = w;
      s.height = h;
      s.surface = holder.getSurface();
      s.ready.countDown();
    }
  }

  @Override
  public void surfaceDestroyed(SurfaceHolder holder) {
    Session s = session;
    if (s == null) return;
    s.lost = true;
    s.ready.countDown();  // 还在等 Surface 的那一边别傻等
    try {
      // 原生那边还在用就让它先收尾（主线程最多卡 1.5 秒；它持有自己的窗口引用，缓冲队列被放弃后的错误它自己处理）
      if (s.surface != null) s.workDone.await(1500, TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  @Override
  protected void onStop() {
    super.onStop();
    Session s = session;
    if (s != null && !isFinishing()) {
      s.lost = true;  // 用户切走了：这一遍结果不可信，让原生的预算自己跑完
    }
  }

  @Override
  protected void onDestroy() {
    super.onDestroy();
    Session s = session;
    if (s != null) {
      s.lost = true;
      s.ready.countDown();
      s.activity = null;
    }
  }

  @Override
  public void onWindowFocusChanged(boolean hasFocus) {
    super.onWindowFocusChanged(hasFocus);
    if (hasFocus) hideBars();
  }
}
