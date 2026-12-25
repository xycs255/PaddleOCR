package com.xycs.vmbench;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 虚拟机的声音（只有放音，没有录音）。虚拟机内核的声卡 vmsnd（补丁 0080）把安卓写进来的 PCM 经 unix socket 送到这里，用 AudioTrack 放出来。
 *
 * <p>一个打开着的放音流 = 一条连接，SOCK_SEQPACKET，一次读正好一条消息（格式见 {@link Player}）。虚拟机那边从不等我们：
 * 这里不读、断开、重启，它都照常跑，只是没声音；断开后它最多每秒重连一次。所以这里出什么错都不影响虚拟机。
 *
 * <p>监听每个 App 进程只起一次（和 {@link VmGfx} 一样），每次开机用同一个 socket。
 */
public final class VmSound {
  /** 断流后垫的静音、最多积压的声音（毫秒）：加上虚拟机自己 45 毫秒的缓冲，平时约晚 85 毫秒，最多 120 */
  static final int CUSHION_MS = 40, MAX_MS = 120;
  /** 虚拟机的媒体音量初值（满格 15）。安卓默认 5，再乘上手机自己的媒体音量就几乎听不见；只对没调过音量的虚拟机有用 */
  private static final String VOL_PROP = "vm.prop.ro.config.media_vol_default=";

  private static final Object LOCK = new Object();
  private static FileDescriptor listenFd;
  private static LocalSocket listenSocket;  // LocalServerSocket 只借它的 fd，它被回收 fd 就关了
  private static String path;
  private static final List<Conn> conns = new ArrayList<>();
  private static volatile String error;
  private static volatile boolean muted;
  /** 开机时设置里的「声音」；这次开机给了内核 vmsnd= 参数没有；给了而且虚拟机还没停 */
  private static volatile boolean wanted = true, given, live;
  private static volatile Stats stats = new Stats();

  private VmSound() {}

  // ---- 给引擎和界面用 ----

  /**
   * 开机前调：清掉上次的统计和静音，确保在 socket 上等连接，返回 socket 路径；enabled = false（设置里关了声音）或起不来时返回 null，
   * 原因见 {@link #error()}。
   */
  static String prepare(Context ctx, boolean enabled) {
    stats = new Stats();
    muted = zeroTold = false;
    wanted = enabled;
    given = live = false;
    error = null;
    if (!enabled) return null;
    try {
      return listen(ctx.getApplicationContext(), new File(ctx.getCacheDir(), "vmsnd.sock"));
    } catch (Exception | LinkageError e) {
      error = "声音服务没起来：" + e;
      return null;
    }
  }

  /**
   * 要加的内核参数。extra 是「附加内核参数」：里面自己写了的就不加；写一个空的 {@code vmsnd=} 等于这台不要声卡。
   */
  static List<String> args(String sock, List<String> extra) {
    List<String> out = new ArrayList<>();
    boolean vol = false;
    String own = null;
    for (String a : extra) {
      if (a.startsWith("vmsnd=")) own = a;
      if (a.startsWith(VOL_PROP)) vol = true;
    }
    given = live = own != null ? own.length() > 6 : sock != null;
    if (own == null && sock != null) out.add("vmsnd=" + sock);
    if (live && !vol) out.add(VOL_PROP + "12");
    return out;
  }

  /** 虚拟机停了：断开还连着的放音（内核进程没了，对端本来也会断，这里不等它） */
  static void vmStopped() {
    live = false;
    synchronized (LOCK) {
      for (Conn c : conns) shutdown(c.socket.getFileDescriptor());
    }
  }

  /** 这次开机的统计；没有声卡返回 null */
  static Stats current() {
    return live ? stats : null;
  }

  static String error() {
    return error;
  }

  /** 手机的播放器现在打不开的原因；能打开就是 null（别的出错、已经过去的不算） */
  static String openError() {
    String e = error;
    return e != null && e.startsWith(Player.OPEN_FAILED) ? e : null;
  }

  /** 这次开机有没有声音通道：没有的话「静音」没有意义，工具面板不放那一格 */
  public static boolean live() {
    return live;
  }

  public static boolean muted() {
    return muted;
  }

  static final String PHONE_ZERO = "手机的媒体音量是 0，你听不到。在 App 的普通页面按音量键调大（在虚拟机画面里按，调的是虚拟机的）";
  private static volatile boolean zeroTold;

  /** 手机自己的媒体音量是不是 0：虚拟机放得再响也听不到 */
  static boolean phoneZero(Context ctx) {
    try {
      AudioManager am = ctx.getSystemService(AudioManager.class);
      return am != null && am.getStreamVolume(AudioManager.STREAM_MUSIC) == 0;
    } catch (RuntimeException e) {
      return false;
    }
  }

  /** 虚拟机放了一阵有声的东西：手机音量是 0 就提示一句，一次开机只说一次 */
  private static void tellZero(Context ctx) {
    if (zeroTold || !phoneZero(ctx)) return;
    zeroTold = true;
    new Handler(Looper.getMainLooper()).post(() -> VmEngine.get(ctx).toast("虚拟机在放声音，但" + PHONE_ZERO));
  }

  /** 静音：只管手机这边放不放，虚拟机不知道；下次开机自动恢复有声 */
  public static void setMuted(boolean m) {
    muted = m;
  }

  /** 用户回到 App：声音刚才让给了别的 App 的话，拿回来（没有正在放的就什么也不做） */
  public static void onForeground() {
    synchronized (LOCK) {
      for (Conn c : conns) c.focus.regain();
    }
  }

  /** 诊断摘要里的一段（虚拟机停了以后说的还是刚才那次） */
  static String section(Context ctx) {
    StringBuilder sb = new StringBuilder("==声音==\n");
    if (!wanted) sb.append("设置里关了声音");
    else if (!given) sb.append("这次开机没有声卡");
    else sb.append("声卡已交给内核；").append(stats.text(SystemClock.elapsedRealtime()));
    if (given && muted) sb.append("；现在静音（工具面板里关的）");
    if (given && phoneZero(ctx)) sb.append("；手机的媒体音量现在是 0，听不到");
    synchronized (LOCK) {
      for (Conn c : conns) if (c.focus.quiet()) sb.append("；声音让给了别的 App，这边暂时不出声");
    }
    String e = error;
    if (e != null) sb.append("；").append(e);
    return sb.append('\n').toString();
  }

  // ---- 监听 ----

  private static String listen(Context ctx, File sock) throws Exception {
    synchronized (LOCK) {
      if (listenFd != null && sock.getPath().equals(path) && sock.exists()) return path;
      if (listenFd != null) shutdown(listenFd);  // socket 文件被清缓存删了：旧的那个再也没人连得上，叫醒它的线程让它退出
      listenFd = null;
      sock.delete();
      LocalSocket s = new LocalSocket(LocalSocket.SOCKET_SEQPACKET);
      LocalServerSocket srv;
      try {
        s.bind(new LocalSocketAddress(sock.getPath(), LocalSocketAddress.Namespace.FILESYSTEM));
        srv = new LocalServerSocket(s.getFileDescriptor());
      } catch (IOException e) {
        s.close();
        throw e;
      }
      FileDescriptor fd = s.getFileDescriptor();
      listenSocket = s;
      listenFd = fd;
      path = sock.getPath();
      Thread t = new Thread(() -> acceptLoop(ctx, srv, s, fd), "vmsnd");
      t.setDaemon(true);
      t.start();
      return path;
    }
  }

  private static void acceptLoop(Context ctx, LocalServerSocket srv, LocalSocket own, FileDescriptor fd) {
    while (true) {
      try {
        Conn c = new Conn(ctx, srv.accept());
        synchronized (LOCK) {
          conns.add(c);
        }
        Thread t = new Thread(c, "vmsnd-play");
        t.setDaemon(true);
        t.start();
      } catch (IOException | RuntimeException e) {
        synchronized (LOCK) {
          if (listenFd != fd) {  // 换了新的监听，这个用不着了
            try {
              own.close();
            } catch (IOException ignored) {
            }
            return;
          }
        }
        error = "收不到虚拟机的声音：" + e;
        SystemClock.sleep(1000);  // 比如文件句柄暂时用光：别空转，过会儿再试
      }
    }
  }

  private static void shutdown(FileDescriptor fd) {
    try {
      if (fd != null) Os.shutdown(fd, OsConstants.SHUT_RDWR);
    } catch (ErrnoException | RuntimeException ignored) {
    }
  }

  /** 一条连接 = 虚拟机里一个打开着的放音流，自己一个线程 */
  private static final class Conn implements Runnable {
    final LocalSocket socket;
    final Focus focus;

    Conn(Context ctx, LocalSocket s) {
      socket = s;
      focus = new Focus(ctx);
    }

    @Override public void run() {
      Player p = new Player(TrackSink::new, focus, stats);
      try {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO);
        byte[] buf = new byte[Player.MAX_MSG + 1];
        while (true) {
          int n = Os.read(socket.getFileDescriptor(), buf, 0, buf.length);
          if (n <= 0) break;  // 流关了，或者虚拟机没了
          if (!p.onMessage(buf, n, muted, SystemClock.elapsedRealtime())) {
            error = "声音数据的格式不对（内核和 App 不是同一次编的？）";
            break;
          }
        }
      } catch (ErrnoException e) {
        if (e.errno != OsConstants.ECONNRESET) error = "收声音出错：" + e;
      } catch (Exception e) {
        error = "放声音出错：" + e;
      } finally {
        synchronized (LOCK) {
          conns.remove(this);
        }
        p.close();
        focus.release();
        try {
          socket.close();
        } catch (IOException ignored) {
        }
      }
    }
  }

  // ---- 播放（和安卓类隔开，单测用假的 Sink 跑） ----

  /** 放声音的出口：真的是 {@link TrackSink}，测试里换成假的 */
  interface Sink {
    /** 不等，返回写进去的字节数；负数 = 出错，这个出口不能用了 */
    int write(byte[] b, int off, int len);

    /** 已经播出去的帧数，32 位会绕回 */
    int head();

    int underruns();

    /** 积到多少帧系统才开始出声 */
    int startFrames();

    void volume(float v);

    void play();

    void release();
  }

  interface Factory {
    Sink open(int rate, int channels) throws Exception;
  }

  /** 音频焦点（测试里换成假的） */
  interface Gate {
    float volume();

    /** 刚收到 ms 毫秒声音；audible = 真的有声（不是全零、没静音） */
    void played(int ms, boolean audible);
  }

  /** 一次开机的统计（诊断摘要用）。只有放音线程写，读的人看个大概就行，所以不加锁 */
  static final class Stats {
    volatile int opens, rate, channels, underruns, reopens;
    /** 微秒：几次放音的采样率可能不一样，不能直接加帧数 */
    volatile long played, silence, dropped;
    /** played 里不是全零的部分 */
    volatile long heard;
    volatile long lost, lastMs;
    volatile int peak;

    String text(long nowMs) {
      if (opens == 0) return "虚拟机还没放过声音";
      String s = String.format(Locale.ROOT, "%d Hz %s，放了 %d 次、共 %.1f 秒，最近一次在 %d 秒前，最大音量 %d%%%s，断流 %d 次，垫静音 %d 毫秒，丢 %d 毫秒，路上丢 %d 包",
          rate, channels == 1 ? "单声道" : "立体声", opens, played / 1e6, Math.max(0, nowMs - lastMs) / 1000,
          (int) Math.ceil(peak * 100 / 32768.0), peak == 0 ? "（收到的全是静音）" : "", underruns, silence / 1000, dropped / 1000, lost);
      return reopens > 0 ? s + "，重开播放器 " + reopens + " 次" : s;
    }
  }

  /**
   * 一条连接的收包和播放。消息：16 字节头（小端：魔数、类型、后面的字节数、序号），类型 1 = 格式（0、采样率、声道数、周期帧数、缓冲帧数，
   * 连上后第一条，之后每次重新准备都再来一条），类型 2 = 16 位小端交织的 PCM。对应内核 arch/um/drivers/vmsnd.h。
   */
  static final class Player {
    static final int MAGIC = 0x31444e53, HDR = 16, CONFIG = 1, DATA = 2, MAX_MSG = 8192;
    private static final int REOPEN_MS = 1000;

    private final Factory factory;
    private final Gate gate;
    private final Stats st;
    private Sink sink;
    private PcmPacer pace;
    private int rate, ch, written, nextSeq;
    private boolean configured, playing, seqKnown;
    private float vol = 1f;
    private long retryAt;
    private byte[] zeros = new byte[0];

    Player(Factory f, Gate g, Stats s) {
      factory = f;
      gate = g;
      st = s;
    }

    /** 收到一条消息；返回 false = 不是我们的格式，该断开了 */
    boolean onMessage(byte[] buf, int n, boolean muted, long nowMs) {
      if (n < HDR || n > MAX_MSG) return false;
      ByteBuffer b = ByteBuffer.wrap(buf, 0, n).order(ByteOrder.LITTLE_ENDIAN);
      if (b.getInt(0) != MAGIC || b.getInt(8) != n - HDR) return false;
      int seq = b.getInt(12);
      if (seqKnown) st.lost += Math.max(0, seq - nextSeq);
      seqKnown = true;
      nextSeq = seq + 1;
      switch (b.getInt(4)) {
        case CONFIG:
          return n >= HDR + 20 && config(b.getInt(16), b.getInt(20), b.getInt(24), nowMs);
        case DATA:
          if (!configured || (n - HDR) % (2 * ch) != 0) return false;
          data(buf, n, muted, nowMs);
          return true;
        default:
          return true;  // 以后的内核可能多几种消息，不认识就跳过
      }
    }

    private boolean config(int capture, int r, int k, long nowMs) {
      if (capture != 0 || r < 8000 || r > 48000 || k < 1 || k > 2) return false;
      if (!configured) st.opens++;
      if (configured && r == rate && k == ch) return true;  // 虚拟机那边断流后重新准备：接着放
      configured = true;
      close();
      rate = r;
      ch = k;
      st.rate = r;
      st.channels = k;
      pace = new PcmPacer(r, CUSHION_MS, MAX_MS);
      retryAt = nowMs;
      open(nowMs);
      return true;
    }

    /** 播放器开不出来（比如系统的音频服务正在重启）就先丢声音，最多每秒再试一次 */
    private void open(long nowMs) {
      if (nowMs < retryAt) return;
      retryAt = nowMs + REOPEN_MS;
      try {
        sink = factory.open(rate, ch);
        vol = 1f;
        written = 0;
        playing = false;
        pace.reset();
        if (error != null && error.startsWith(OPEN_FAILED)) error = null;
      } catch (Exception e) {
        sink = null;
        error = OPEN_FAILED + e;
      }
    }

    private static final String OPEN_FAILED = "手机的播放器开不了：";

    private void data(byte[] buf, int n, boolean muted, long nowMs) {
      int fb = 2 * ch, frames = (n - HDR) / fb;
      if (frames == 0) return;
      int peak = peak(buf, n);
      if (peak > st.peak) st.peak = peak;
      if (peak > 0) st.heard += us(frames);
      st.played += us(frames);
      st.lastMs = nowMs;
      gate.played((int) (frames * 1000L / rate), peak > 0 && !muted);
      if (sink == null) open(nowMs);
      if (sink == null) return;
      float v = muted ? 0f : gate.volume();
      if (v != vol) sink.volume(vol = v);

      int queued = written - sink.head();  // 两个都会绕回，差是对的
      long silence0 = pace.silenceFrames, dropped0 = pace.droppedFrames;
      int under0 = pace.underrunEvents;
      int act = pace.onPacket(frames, queued, sink.underruns(), sink.startFrames());
      st.silence += us(pace.silenceFrames - silence0);
      st.dropped += us(pace.droppedFrames - dropped0);
      st.underruns += pace.underrunEvents - under0;
      if (act > 0) {
        if (zeros.length < act * fb) zeros = new byte[act * fb];
        if (!put(zeros, 0, act, fb)) return;
      }
      int skip = act < 0 ? -act : 0;
      if (skip < frames && !put(buf, HDR + skip * fb, frames - skip, fb)) return;
      if (!playing) {  // 先有东西再开始放：反过来会一开始就断流
        playing = true;
        sink.play();
      }
    }

    /** 写不进去的部分算丢；出错（换了输出设备、音频服务重启）就扔掉这个播放器，下一包重开 */
    private boolean put(byte[] b, int off, int frames, int fb) {
      int w = sink.write(b, off, frames * fb);
      if (w < 0) {
        sink.release();
        sink = null;
        st.reopens++;
        return false;
      }
      written += w / fb;
      st.dropped += us(frames - w / fb);
      return true;
    }

    private long us(long frames) {
      return frames * 1_000_000L / rate;
    }

    private static int peak(byte[] b, int n) {
      int m = 0;
      for (int i = HDR; i + 1 < n; i += 2) {
        int s = Math.abs((b[i] & 0xff) | b[i + 1] << 8);
        if (s > m) m = s;
      }
      return m;
    }

    void close() {
      if (sink != null) sink.release();
      sink = null;
    }
  }

  private static final class TrackSink implements Sink {
    private final AudioTrack t;

    TrackSink(int rate, int ch) {
      int mask = ch == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
      int min = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT);
      AudioTrack.Builder b = new AudioTrack.Builder()
          .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
              .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
          .setAudioFormat(new AudioFormat.Builder().setSampleRate(rate).setChannelMask(mask)
              .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
          .setBufferSizeInBytes(Math.max(min, rate * MAX_MS / 1000 * 2 * ch))
          .setTransferMode(AudioTrack.MODE_STREAM);
      // 媒体声音默认走省电的大缓冲输出，要再晚几十毫秒，和画面对不上；系统不给低延迟时会自己退回普通的
      if (Build.VERSION.SDK_INT >= 26) b.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY);
      t = b.build();
      if (t.getState() != AudioTrack.STATE_INITIALIZED) {
        t.release();
        throw new IllegalStateException("AudioTrack 没初始化好");
      }
      // 默认要把整个缓冲（至少 120 毫秒，蓝牙耳机会更大）填满才出声，改成垫够那一小段就开始。安卓 12 以前没有这个方法：
      // 把缓冲压到 120 毫秒；压不下去或者中途换了输出设备，由 startFrames 让积压跟着放宽
      if (Build.VERSION.SDK_INT >= 31) t.setStartThresholdInFrames(Math.max(1, rate * CUSHION_MS / 1000));
      else if (Build.VERSION.SDK_INT >= 24) t.setBufferSizeInFrames(rate * MAX_MS / 1000);
    }

    /** 每包现查：换输出设备时系统会重建音轨，值会变 */
    @Override public int startFrames() {
      return Build.VERSION.SDK_INT >= 31 ? t.getStartThresholdInFrames() : t.getBufferSizeInFrames();
    }

    @Override public int write(byte[] b, int off, int len) {
      return t.write(b, off, len, AudioTrack.WRITE_NON_BLOCKING);
    }

    @Override public int head() {
      return t.getPlaybackHeadPosition();
    }

    @Override public int underruns() {
      return Build.VERSION.SDK_INT >= 24 ? t.getUnderrunCount() : 0;
    }

    @Override public void volume(float v) {
      t.setVolume(v);
    }

    @Override public void play() {
      t.play();
    }

    @Override public void release() {
      t.release();
    }
  }

  /**
   * 音频焦点。点按音这种短声音不抢（免得每点一下手机上的音乐就停）；连着有声 3 秒才要。来电、别的 App 放音时这边不出声，虚拟机照跑；
   * 临时的（来电、导航）结束后系统会还回来，长期的（开了音乐 App）等用户回到这里，或者虚拟机停过 3 秒再放。
   */
  static final class Focus implements Gate, AudioManager.OnAudioFocusChangeListener {
    private static final int AFTER_MS = 3000, TELL_MS = 2000;
    private final AudioManager am;
    private final Context ctx;
    private AudioFocusRequest req;  // 不为空 = 要过、还没交回
    private long loud, quiet, told;
    private volatile float vol = 1f;
    private volatile boolean lost;

    Focus(Context c) {
      ctx = c;
      am = c.getSystemService(AudioManager.class);
    }

    @Override public float volume() {
      return vol;
    }

    boolean quiet() {
      return vol == 0f;
    }

    @Override public synchronized void played(int ms, boolean audible) {
      if (!audible) {
        quiet += ms;
        if (quiet >= AFTER_MS) {
          loud = told = 0;
          release();
        }
        return;
      }
      quiet = 0;
      loud += ms;
      told += ms;
      if (told >= TELL_MS) {  // 问音量要等系统服务，这里是放音线程：两秒才问一次
        told = 0;
        if (!muted) tellZero(ctx);
      }
      if (req == null && loud >= AFTER_MS) request();
    }

    synchronized void regain() {
      if (req != null && lost) {
        release();
        request();
      }
    }

    private void request() {
      loud = 0;  // 没要到就再过 3 秒试
      if (Build.VERSION.SDK_INT < 26 || am == null) return;
      AudioFocusRequest r = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
          .setOnAudioFocusChangeListener(this, new Handler(Looper.getMainLooper())).build();
      if (am.requestAudioFocus(r) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
        req = r;
        vol = 1f;
      } else {
        // 不给：正在打电话就先别出声；不是的话（安卓 15 起在后台又没有前台服务也不给）照常放，别变成莫名其妙没声音
        vol = am.getMode() == AudioManager.MODE_NORMAL ? 1f : 0f;
      }
    }

    @Override public synchronized void onAudioFocusChange(int c) {
      if (req == null) return;  // 已经交回去了，晚到的通知不算
      lost = c == AudioManager.AUDIOFOCUS_LOSS;
      vol = c == AudioManager.AUDIOFOCUS_GAIN ? 1f : c == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK ? 0.3f : 0f;
    }

    synchronized void release() {
      if (req != null) am.abandonAudioFocusRequest(req);
      req = null;
      lost = false;
      vol = 1f;
    }
  }
}
