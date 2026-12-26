package com.xycs.vmbench;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES30;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Process;
import android.os.ResultReceiver;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;
import android.view.Choreographer;
import android.view.Display;
import android.view.FrameMetrics;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.BaseAdapter;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.window.OnBackInvokedDispatcher;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Random;


/**
 * 「和真机对比」里用户能感觉到的几样：冷启动、开界面、滑动漏帧、GPU、触摸。这一份源码编进两个地方：主 App 自己（手机这一侧，跑在
 * :gap 和 :gapcold 两个单独的进程里，不用在手机上另装应用），和 near.apk（App 装进虚拟机，做完就删）。
 *
 * <p>虚拟机里：{@code am start -n com.xycs.vmbench.near/com.xycs.vmbench.NearBenchActivity --es run cold --ez file true}，可以用逗号写
 * 好几项（cold,heavy,hot,scroll,gl），{@code --ei n 次数}、{@code --ei sec 滑几秒} 能改。每行 {@code GAP <键> <数值> <单位>}，最后一行
 * GAP-DONE，写进 files/gap.txt 和 logcat 的 VmGap 标签。手机上：App 带一个 {@link #TO}，出一行送一行。
 *
 * <p>按返回键是停（GAP-STOP）；切到别的应用这一次不算（GAP-AWAY）：不在前台时手机会把活挪到慢的核上。
 *
 * <p>冷启动：{@link Target} 在自己的进程（:gapcold）里，每次开始前那个进程都已经退掉。从这边调 startActivity 之前到对方第一帧画完，
 * 两个进程的 System.nanoTime 是同一个钟。FrameMetrics 的时间也是这个钟。对方第一帧画完后把时刻送回来，自己结束进程。
 */
public class NearBenchActivity extends Activity {
  static final String TAG = "VmGap", T0 = "t0", HEAVY = "heavy", RUN = "run", END = "end", PID = "pid", BORN = "born", MADE = "made";
  /** 要几次、滑几秒、把结果写进文件、把结果交给谁（ResultReceiver，内容在 LINE 里） */
  static final String N = "n", SEC = "sec", FILE = "file", TO = "to", LINE = "line", AUTO = "auto";
  private static final int REQ = 7;

  private static ResultReceiver to;
  private static File file;

  private final Handler main = new Handler(Looper.getMainLooper());
  private final ArrayList<String> todo = new ArrayList<>();
  private final List<Double> times = new ArrayList<>(), born = new ArrayList<>(), made = new ArrayList<>(), drawn = new ArrayList<>(), rest = new ArrayList<>();
  private HandlerThread metricsThread;
  private long hotT0;
  /** 做了几次；其中几次不算（进程不是新的、没有结果） */
  private int round, dropped, rounds, scrollSec;
  private int lastPid;
  private String now = "";
  private boolean over;

  static void out(String key, double v, String unit) {
    say(String.format(Locale.ROOT, "GAP %s %.3f %s", key, v, unit));
  }

  /** 漏帧这类：带上次数和总帧数，GapScore 把几轮加在一起数 */
  static void outCount(String key, long bad, long all) {
    say(String.format(Locale.ROOT, "GAP %s %.3f pct %d %d", key, 100.0 * bad / all, bad, all));
  }

  static synchronized void say(String s) {
    Log.i(TAG, s);
    ResultReceiver r = to;
    if (r != null) {
      Bundle b = new Bundle();
      b.putString(LINE, s);
      r.send(0, b);
    }
    File f = file;
    if (f == null) return;
    try (FileOutputStream o = new FileOutputStream(f, true)) {
      o.write((s + "\n").getBytes(StandardCharsets.UTF_8));
    } catch (IOException e) {
      Log.w(TAG, "写不了 " + f, e);
    }
  }

  /** 这一次的结果给谁 */
  @SuppressWarnings("deprecation")
  static void begin(Activity a) {
    Intent i = a.getIntent();
    to = i.getParcelableExtra(TO);
    file = i.getBooleanExtra(FILE, false) ? new File(a.getFilesDir(), "gap.txt") : null;
    if (file != null && file.exists() && !file.delete()) Log.w(TAG, "删不掉旧的 gap.txt");
    Runnable stop = () -> {
      say("GAP-STOP");
      a.finish();
    };
    if (Build.VERSION.SDK_INT >= 33) a.getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, stop::run);
  }

  static void done(Activity a) {
    say("GAP-DONE");
    a.finish();
  }

  /** 这份代码有没有被系统提前编译过：只有一边编译过的话，冷启动就不能怪虚拟机 */
  static boolean compiled() {
    try (BufferedReader r = new BufferedReader(new FileReader("/proc/self/maps"))) {
      for (String l; (l = r.readLine()) != null; ) if (l.contains("r-xp") && l.endsWith("/base.odex")) return true;
    } catch (IOException e) {
      return false;
    }
    return false;
  }

  /** 安卓 12 以下，和没打开新式返回的系统 */
  @Override
  @SuppressWarnings("deprecation")
  public void onBackPressed() {
    say("GAP-STOP");
    finish();
  }

  @Override
  protected void onUserLeaveHint() {
    if (over || isFinishing()) return;
    say("GAP-AWAY");
    finish();
  }

  static double pct(List<Double> v, double p) {
    double[] a = new double[v.size()];
    for (int i = 0; i < a.length; i++) a[i] = v.get(i);
    Arrays.sort(a);
    return a.length == 0 ? -1 : a[(int) (p * (a.length - 1) + 0.5)];
  }

  @Override
  protected void onCreate(Bundle b) {
    super.onCreate(b);
    getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    fastest(this);
    metricsThread = new HandlerThread("gap-metrics");
    metricsThread.start();
    begin(this);
    String run = getIntent().getStringExtra(RUN);
    rounds = Math.max(1, getIntent().getIntExtra(N, 8));
    scrollSec = Math.max(1, getIntent().getIntExtra(SEC, 30));
    todo.addAll(Arrays.asList((run == null ? "cold,heavy,hot,scroll,gl" : run).split(",")));
    setContentView(new TextView(this));
    main.postDelayed(this::next, 1500);  // 自己的启动先过去
  }

  /** 要这个分辨率下最高的刷新率：不要的话，手机会自己降到 60，两边就不是一回事了 */
  static void fastest(Activity a) {
    Display d = a.getWindowManager().getDefaultDisplay();
    Display.Mode m = d.getMode();
    for (Display.Mode x : d.getSupportedModes())
      if (x.getPhysicalWidth() == m.getPhysicalWidth() && x.getPhysicalHeight() == m.getPhysicalHeight() && x.getRefreshRate() > m.getRefreshRate()) m = x;
    WindowManager.LayoutParams p = a.getWindow().getAttributes();
    p.preferredDisplayModeId = m.getModeId();
    a.getWindow().setAttributes(p);
  }

  @Override
  protected void onDestroy() {
    over = true;
    main.removeCallbacksAndMessages(null);
    metricsThread.quitSafely();
    super.onDestroy();
  }

  private void next() {
    if (over) return;
    round = dropped = lastPid = 0;
    times.clear();
    born.clear();
    made.clear();
    drawn.clear();
    rest.clear();
    if (todo.isEmpty()) {
      done(this);
      return;
    }
    now = todo.remove(0);
    switch (now) {
      case "cold":
      case "heavy":
        cold();
        break;
      case "hot":
        hot();
        break;
      case "scroll":
        scroll();
        break;
      case "gl":
        new Thread(() -> {
          try {
            gl();
          } catch (RuntimeException e) {
            say("GAP-ERR gl " + e.getMessage());
          }
          main.post(this::next);
        }, "gap-gl").start();
        break;
      default:
        say("GAP-ERR run 不认识 " + now);
        next();
    }
  }

  // ---- 冷启动、热启动 ----

  /** 自己开下一个界面，不算用户切走（onUserLeaveHint） */
  private static final int QUIET = Intent.FLAG_ACTIVITY_NO_ANIMATION | Intent.FLAG_ACTIVITY_NO_USER_ACTION;

  private void cold() {
    Intent i = new Intent(this, Target.class).putExtra(HEAVY, now.equals("heavy")).addFlags(QUIET);
    i.putExtra(T0, System.nanoTime());
    startActivityForResult(i, REQ);
  }

  /** 进程还在、新开一个界面（系统叫它「温启动」，应用里点进下一页也是这条路）：同一个进程里的 {@link Warm} */
  private void hot() {
    hotT0 = System.nanoTime();
    startActivityForResult(new Intent(this, Warm.class).addFlags(QUIET), REQ);
  }

  @Override
  protected void onActivityResult(int req, int res, Intent data) {
    super.onActivityResult(req, res, data);
    if (req != REQ || over) return;
    long end = data == null ? 0 : data.getLongExtra(END, 0), t0 = data == null ? 0 : data.getLongExtra(T0, hotT0);
    boolean hot = now.equals("hot");
    int pid = data == null ? 0 : data.getIntExtra(PID, 0);
    // 真的是冷的：进程换过了，而且是这次开始以后才起来的。不是的话量到的是温启动，偏好看，只会出现在慢的那边
    long b = data == null ? 0 : data.getLongExtra(BORN, 0), m = data == null ? 0 : data.getLongExtra(MADE, 0);
    boolean fresh = hot || pid != 0 && pid != lastPid && b >= t0 / 1_000_000;
    if (end <= t0 || !fresh) dropped++;
    else if (round > 0) {  // 第一次不算：冷启动要从存储读文件，热启动要加载类
      times.add((end - t0) / 1e6);
      if (!hot) {
        born.add(b - t0 / 1e6);
        made.add((double) m - b);
        drawn.add(end / 1e6 - m);
        rest.add((end - t0) / 1e6 - (m - b));
      }
    }
    round++;
    int want = rounds;
    if (times.size() < want && round <= want + 6) {
      if (hot) main.postDelayed(this::hot, 1200);
      else {
        lastPid = pid;
        gone(pid, SystemClock.uptimeMillis());
      }
      return;
    }
    String k = now.equals("heavy") ? "cold_heavy" : now;
    say(String.format(Locale.ROOT, "GAP-INFO %s 算数 %d 次，作废 %d 次，最长 %.0f ms", k, times.size(), dropped, times.isEmpty() ? 0 : pct(times, 1)));
    if (!born.isEmpty())
      say(String.format(Locale.ROOT, "GAP-INFO %s 分三段：起进程 %.0f，进程起来到界面开始建 %.0f，建到画完第一帧 %.0f ms；代码%s", k, pct(born, 0.5), pct(made, 0.5), pct(drawn, 0.5), compiled() ? "提前编译过" : "没提前编译"));
    if (times.size() >= Math.min(5, rounds)) {
      out(k + "_p50", pct(times, 0.5), "ms");
      // 去掉第二段：那一段要装载整个应用，手机这边是主 App 的大安装包，虚拟机里是小包，本来就不一样长
      if (!rest.isEmpty()) out(k + "_rest_p50", pct(rest, 0.5), "ms");
    } else say("GAP-ERR " + k + " 只有 " + times.size() + " 次算数");
    next();
  }

  /** 等上一次的进程真的没了，再歇一会儿，才开下一次。固定等一段时间不行：虚拟机慢的时候它可能还活着 */
  private void gone(int pid, long since) {
    if (over) return;
    if (!alive(pid)) {
      main.postDelayed(this::cold, 800);
      return;
    }
    long waited = SystemClock.uptimeMillis() - since;
    if (waited > 10_000) {
      say("GAP-ERR " + now + " 上一次的进程 10 秒还没退");
      next();
      return;
    }
    if (waited > 5_000) Process.killProcess(pid);  // 自己没退成；同一个应用的进程，杀得了
    main.postDelayed(() -> gone(pid, since), 50);
  }

  private static boolean alive(int pid) {
    if (pid <= 0) return false;
    try {
      Os.kill(pid, 0);
      return true;
    } catch (ErrnoException e) {
      return e.errno != OsConstants.ESRCH;
    }
  }

  /** 第一帧画完的时刻（纳秒，System.nanoTime 的钟）；只叫一次 */
  interface FirstFrame {
    void done(long ns);
  }

  static void firstFrame(Activity a, FirstFrame f) {
    Handler h = new Handler(Looper.getMainLooper());
    a.getWindow().addOnFrameMetricsAvailableListener(new Window.OnFrameMetricsAvailableListener() {
      boolean got;

      @Override
      public void onFrameMetricsAvailable(Window w, FrameMetrics m, int dropped) {
        if (got) return;
        got = true;
        long end = m.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP) + m.getMetric(FrameMetrics.TOTAL_DURATION);
        w.removeOnFrameMetricsAvailableListener(this);
        f.done(end);
      }
    }, h);
  }

  /** 冷启动的对象，清单里写 android:process=":gapcold"。heavy：像一个大应用那样多起线程、多要内存、多铺控件 */
  public static class Target extends Activity {
    static byte[][] keep;

    @Override
    protected void onCreate(Bundle b) {
      final long made = SystemClock.uptimeMillis();
      super.onCreate(b);
      LinearLayout l = new LinearLayout(this);
      l.setOrientation(LinearLayout.VERTICAL);
      boolean heavy = getIntent().getBooleanExtra(HEAVY, false);
      if (heavy) {
        keep = new byte[384][];
        for (int i = 0; i < keep.length; i++) {  // 48 MB，每页都写到
          keep[i] = new byte[128 << 10];
          for (int j = 0; j < keep[i].length; j += 4096) keep[i][j] = 1;
        }
        Thread[] t = new Thread[16];
        for (int i = 0; i < t.length; i++) {
          final int n = i;
          t[i] = new Thread(() -> getSharedPreferences("gap" + n, 0).edit().putInt("n", n).commit(), "gap-load");
          t[i].start();
        }
        for (Thread x : t) {
          try {
            x.join();
          } catch (InterruptedException e) {
            return;
          }
        }
      }
      for (int i = 0; i < (heavy ? 300 : 20); i++) l.addView(row(this, null, i));
      setContentView(l);
      firstFrame(this, ns -> {
        setResult(RESULT_OK, new Intent().putExtra(T0, getIntent().getLongExtra(T0, 0)).putExtra(END, ns).putExtra(PID, Process.myPid()).putExtra(BORN, Process.getStartUptimeMillis()).putExtra(MADE, made));
        finish();
      });
    }

    @Override
    protected void onDestroy() {
      super.onDestroy();
      new Handler(Looper.getMainLooper()).post(() -> Process.killProcess(Process.myPid()));  // 下一次又是冷启动；那头等到它没了才开
    }
  }

  public static class Warm extends Activity {
    @Override
    protected void onCreate(Bundle b) {
      super.onCreate(b);
      LinearLayout l = new LinearLayout(this);
      l.setOrientation(LinearLayout.VERTICAL);
      for (int i = 0; i < 20; i++) l.addView(row(this, null, i));
      setContentView(l);
      firstFrame(this, ns -> {
        setResult(RESULT_OK, new Intent().putExtra(END, ns));
        finish();
      });
    }
  }

  // ---- 滑动 ----

  static View row(Activity a, View old, int i) {
    LinearLayout r = old instanceof LinearLayout ? (LinearLayout) old : null;
    float d = a.getResources().getDisplayMetrics().density;
    if (r == null) {
      r = new LinearLayout(a);
      r.setPadding((int) (16 * d), (int) (10 * d), (int) (16 * d), (int) (10 * d));
      View icon = new View(a);
      GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[] {Color.HSVToColor(new float[] {i * 37 % 360, .6f, .9f}), Color.DKGRAY});
      g.setCornerRadius(14 * d);
      icon.setBackground(g);
      icon.setElevation(3 * d);
      r.addView(icon, new LinearLayout.LayoutParams((int) (48 * d), (int) (48 * d)));
      LinearLayout t = new LinearLayout(a);
      t.setOrientation(LinearLayout.VERTICAL);
      t.setPadding((int) (12 * d), 0, 0, 0);
      for (int k = 0; k < 3; k++) t.addView(new TextView(a));
      r.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
    }
    LinearLayout t = (LinearLayout) r.getChildAt(1);
    for (int k = 0; k < 3; k++) ((TextView) t.getChildAt(k)).setText("第 " + i + " 行 " + (i * 7919L + k) + " 滑动测试 scroll test " + Long.toHexString(i * 2654435761L));
    return r;
  }

  /**
   * 数帧。系统忙的时候帧的统计会丢几条没送到（missed），丢的多半就是卡的那几帧，所以不能把那一段跳过去：漏了几个 vsync 照样从前后两帧的
   * 时刻算，减去没送到的那几帧。那一段里漏了三个以上就算一次长帧（分不清是一次还是几次）。每一帧用了多久补不出来，所以丢得多的 GapScore 不判。
   */
  static final class Frames {
    private final double period;
    private long last;
    /** 画了几帧（没送到统计的也算）、漏了几个 vsync、几次连着漏三个以上、几帧没送到统计 */
    long drawn, lost, big, missed;
    final List<Double> ms = new ArrayList<>();

    Frames(double period) {
      this.period = period;
    }

    /** missed：上一次叫这里到现在，有几帧的统计没送到 */
    void add(long vsync, double took, int missed) {
      if (last != 0) {
        long gone = Math.max(0, Math.round((vsync - last) / period) - 1 - missed);
        drawn += 1 + missed;
        lost += gone;
        this.missed += missed;
        if (gone >= 3) big++;  // 连着少三帧以上：眼睛看得出停了一下
        ms.add(took);
      }
      last = vsync;
    }
  }

  /** 自己按固定速度滚，每个 vsync 一步，不靠手指，两边滚的一样 */
  private void scroll() {
    ListView list = new ListView(this);
    list.setAdapter(new BaseAdapter() {
      @Override
      public int getCount() {
        return 100000;
      }

      @Override
      public Object getItem(int i) {
        return i;
      }

      @Override
      public long getItemId(int i) {
        return i;
      }

      @Override
      public View getView(int i, View old, ViewGroup p) {
        return row(NearBenchActivity.this, old, i);
      }
    });
    setContentView(list);
    final double hz = getWindowManager().getDefaultDisplay().getRefreshRate(), period = 1e9 / hz;
    final Frames f = new Frames(period);
    final boolean[] on = new boolean[1];
    Window.OnFrameMetricsAvailableListener l = (w, m, dropped) -> {
      synchronized (f) {
        if (on[0]) f.add(m.getMetric(FrameMetrics.VSYNC_TIMESTAMP), m.getMetric(FrameMetrics.TOTAL_DURATION) / 1e6, dropped);
      }
    };
    getWindow().addOnFrameMetricsAvailableListener(l, new Handler(metricsThread.getLooper()));
    final float px = getResources().getDisplayMetrics().density * 2400;  // 每秒 2400 dp：快滑
    final long[] t = new long[2];
    Choreographer.getInstance().postFrameCallback(new Choreographer.FrameCallback() {
      @Override
      public void doFrame(long ns) {
        if (over) return;
        if (t[0] == 0) t[0] = ns;
        double at = (ns - t[0]) / 1e9;
        // 按时间走，不按帧数走：漏了帧就要一次滚得更远，和真的滑动一样
        if (t[1] != 0) list.scrollListBy((int) (px * (ns - t[1]) / 1e9));
        t[1] = ns;
        if (at > 2) {  // 前两秒是第一次铺出来，不算
          synchronized (f) {
            on[0] = at <= scrollSec + 2;
          }
        }
        if (at <= scrollSec + 2) {
          Choreographer.getInstance().postFrameCallback(this);
          return;
        }
        getWindow().removeOnFrameMetricsAvailableListener(l);
        synchronized (f) {
          if (f.drawn > 100) {
            outCount("scroll_miss", f.lost, f.drawn + f.lost);
            outCount("scroll_big", f.big, f.drawn);
            out("scroll_p95", pct(f.ms, 0.95), "ms");
            say(String.format(Locale.ROOT, "GAP-HZ %.0f", hz));
            say("GAP-DROP " + f.missed + " " + f.drawn);
            say(String.format(Locale.ROOT, "GAP-INFO scroll %.0f Hz 帧 %d 漏 %d 长 %d 统计丢 %d", hz, f.drawn, f.lost, f.big, f.missed));
          } else {
            say("GAP-ERR scroll 只有 " + f.drawn + " 帧");
          }
        }
        next();
      }
    });
  }

  // ---- GPU：不上屏，画到自己的缓冲里，两边都不受刷新率限制 ----

  private static int program(String fs) {
    String vs = "#version 300 es\nuniform vec4 o;out vec2 p;void main(){vec2 v=vec2(float(gl_VertexID&1),float(gl_VertexID>>1&1))*2.-1.;p=v;gl_Position=vec4(v*o.xy+o.zw,0.,1.);}";
    int p = GLES30.glCreateProgram();
    String[] src = {vs, "#version 300 es\nprecision highp float;in vec2 p;out vec4 c;" + fs};
    for (int i = 0; i < 2; i++) {
      int s = GLES30.glCreateShader(i == 0 ? GLES30.GL_VERTEX_SHADER : GLES30.GL_FRAGMENT_SHADER);
      GLES30.glShaderSource(s, src[i]);
      GLES30.glCompileShader(s);
      GLES30.glAttachShader(p, s);
    }
    GLES30.glLinkProgram(p);
    int[] ok = new int[1];
    GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0);
    if (ok[0] == 0) throw new RuntimeException("着色器：" + GLES30.glGetProgramInfoLog(p));
    return p;
  }

  private static void gl() {
    final int w = 1920, h = 1080;
    EGLDisplay d = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
    int[] v = new int[2], n = new int[1];
    EGLConfig[] c = new EGLConfig[1];
    if (!EGL14.eglInitialize(d, v, 0, v, 1)
        || !EGL14.eglChooseConfig(d, new int[] {EGL14.EGL_RENDERABLE_TYPE, 0x40, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8, EGL14.EGL_NONE}, 0, c, 0, 1, n, 0)
        || n[0] < 1) throw new RuntimeException("没有能用的 EGL 配置");
    EGLContext x = EGL14.eglCreateContext(d, c[0], EGL14.EGL_NO_CONTEXT, new int[] {EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE}, 0);
    EGLSurface s = EGL14.eglCreatePbufferSurface(d, c[0], new int[] {EGL14.EGL_WIDTH, w, EGL14.EGL_HEIGHT, h, EGL14.EGL_NONE}, 0);
    if (!EGL14.eglMakeCurrent(d, s, s, x)) throw new RuntimeException("eglMakeCurrent " + EGL14.eglGetError());
    try {
      say("GAP-INFO gl " + GLES30.glGetString(GLES30.GL_RENDERER));
      // 填充：一帧 8 层整屏、每个像素算一会儿，几乎全是 GPU 的活
      int heavy = program("void main(){vec2 z=p*1.3;for(int i=0;i<40;i++)z=vec2(z.x*z.x-z.y*z.y,2.*z.x*z.y)+p.yx*.7;c=vec4(z,1.,.5);}");
      // 多次绘制：一帧 2000 次小绘制、每次都换参数，几乎全是驱动和提交的活
      int light = program("void main(){c=vec4(p*.5+.5,1.,1.);}");
      for (int k = 0; k < 2; k++) {
        int p = k == 0 ? heavy : light, loc = GLES30.glGetUniformLocation(p, "o"), frames = 0;
        GLES30.glUseProgram(p);
        GLES30.glViewport(0, 0, w, h);
        GLES30.glEnable(GLES30.GL_BLEND);
        long[] fence = new long[2];
        long t0 = 0, end = 0;
        for (int f = -10; ; f++) {  // 前 10 帧热身
          if (f == 0) {
            GLES30.glFinish();
            t0 = System.nanoTime();
            end = t0 + 5_000_000_000L;
          }
          if (f > 0 && System.nanoTime() > end) break;
          GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT);
          for (int i = 0; i < (k == 0 ? 8 : 2000); i++) {
            if (k == 0) GLES30.glUniform4f(loc, 1, 1, i * .001f, 0);
            else GLES30.glUniform4f(loc, .01f, .01f, i % 50 / 25f - 1, i / 50 / 20f - 1);
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4);
          }
          // 最多两帧在路上，和真的游戏一样；不用 glFinish，那样量的是往返
          int q = (f + 10) % 2;
          if (fence[q] != 0) {
            GLES30.glClientWaitSync(fence[q], GLES30.GL_SYNC_FLUSH_COMMANDS_BIT, 2_000_000_000L);
            GLES30.glDeleteSync(fence[q]);
          }
          fence[q] = GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
          if (f >= 0) frames++;
        }
        GLES30.glFinish();
        double fps = frames / ((System.nanoTime() - t0) / 1e9);
        for (long q : fence) if (q != 0) GLES30.glDeleteSync(q);
        int e = GLES30.glGetError();
        if (e != 0) say("GAP-ERR gl 错误 0x" + Integer.toHexString(e));
        else out(k == 0 ? "gl_fill" : "gl_draws", fps, "fps");
      }
    } finally {
      EGL14.eglMakeCurrent(d, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
      EGL14.eglDestroySurface(d, s);
      EGL14.eglDestroyContext(d, x);
    }
  }

  /**
   * 触摸延迟的靶子：按下变白、抬起变黑，别的什么都不动，所以下一次送显一定是它。
   *
   * <p>虚拟机里：只开着它，App 那头点、App 那头计时（tap_probe.h），到 App 把客户机的这一帧合成好、交给手机为止。手机上：带 {@link #AUTO}，
   * 自己点自己，量「事件送进应用 → 这一帧交给系统、GPU 画完」。两边后面都还要过一次手机的 SurfaceFlinger 和屏幕，相减就是虚拟机多出来的，
   * 只少算一点：虚拟机那边没等手机的 GPU 把最后那次合成画完。触摸屏扫描、屏幕发光都不在里面。
   */
  public static class Tap extends Activity {
    private final Handler h = new Handler(Looper.getMainLooper());
    private final List<Double> ms = new ArrayList<>();
    private final Random rnd = new Random(1);
    private long t0;
    private int tries, taps;
    private boolean down;

    @Override
    protected void onCreate(Bundle b) {
      super.onCreate(b);
      getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
      fastest(this);
      View v = new View(this);
      v.setBackgroundColor(Color.BLACK);
      v.setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
      v.setOnTouchListener((w, e) -> {
        int a = e.getActionMasked();
        if (a == MotionEvent.ACTION_DOWN) w.setBackgroundColor(Color.WHITE);
        if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) w.setBackgroundColor(Color.BLACK);
        return true;
      });
      setContentView(v);
      taps = Math.max(1, getIntent().getIntExtra(N, 60));
      begin(this);
      if (!getIntent().getBooleanExtra(AUTO, false)) return;
      getWindow().addOnFrameMetricsAvailableListener((w, m, dropped) -> {
        // 开始画的时刻早于这一下的是上一帧，不要
        if (t0 == 0 || m.getMetric(FrameMetrics.VSYNC_TIMESTAMP) + m.getMetric(FrameMetrics.UNKNOWN_DELAY_DURATION) < t0) return;
        ms.add((m.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP) + m.getMetric(FrameMetrics.TOTAL_DURATION) - t0) / 1e6);
        t0 = 0;
      }, h);
      h.postDelayed(this::tap, 1500);
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
      say("GAP-STOP");
      finish();
    }

    @Override
    protected void onUserLeaveHint() {
      if (isFinishing()) return;
      say("GAP-AWAY");
      finish();
    }

    private void tap() {
      if (ms.size() < taps && ++tries > 3 * taps) {
        say("GAP-ERR touch 点了 " + tries + " 下只有 " + ms.size() + " 下有画面");
        done(this);
        return;
      }
      if (ms.size() >= taps) {
        out("touch_p50", pct(ms, 0.5), "ms");
        out("touch_p95", pct(ms, 0.95), "ms");
        done(this);
        return;
      }
      down = !down;
      long now = SystemClock.uptimeMillis();
      MotionEvent e = MotionEvent.obtain(now, now, down ? MotionEvent.ACTION_DOWN : MotionEvent.ACTION_UP, 200, 400, 0);
      t0 = System.nanoTime();
      getWindow().getDecorView().dispatchTouchEvent(e);
      e.recycle();
      // 间隔随机：落在一个刷新周期里的哪一点都有
      h.postDelayed(this::tap, 250 + rnd.nextInt(40));
    }

    @Override
    protected void onDestroy() {
      h.removeCallbacksAndMessages(null);
      super.onDestroy();
    }
  }
}
