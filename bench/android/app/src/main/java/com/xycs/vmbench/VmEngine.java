package com.xycs.vmbench;

import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import com.xycs.vmbench.rom.RomAdapt;
import com.xycs.vmbench.rom.RomFix;
import com.xycs.vmbench.rom.RomSlot;
import com.xycs.vmbench.rom.RomTrial;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.RandomAccessFile;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 运行虚拟机的部分（v83 从界面里拆出来）：开机、关机、重启，控制台和日志，下载 / 导入系统，
 * KernelSU，测速和各种测试。一个 App 进程一份，同时只开一台虚拟手机；界面通过 {@link Listener} 看状态变化。
 *
 * <p>虚拟机是用户态内核（libumlandroid.so）作为子进程跑，控制台接在它的标准输入输出上；
 * 画面走 gfxstream 渲染器（{@link VmGfx}），网络走 vmnet 子进程。
 */
public final class VmEngine {
  public interface Listener {
    /** 状态变了（主线程，合并后最多每 0.2 秒一次） */
    void onChange();

    void onToast(String msg);

    /** 测试结果之类要弹出来给人看的 */
    void onResult(String title, String text);

    /** 安卓启动完成 */
    void onBooted(VmConfig c);

    /** 该开这台了，但分辨率 / 渲染方式和这个进程里用过的不一样，要重开 App 再开它 */
    default void onNeedRelaunch(VmConfig c) {}
  }

  public static final int IDLE = 0, WORK = 1, OK = 2, ERR = 3;

  // 启动进度：控制台里出现这些字样，说明走到了对应阶段（init 会把每个动作写进内核日志）
  public static final String[][] STAGES = {
    {"", "内核"},
    {"vinit: 第一阶段开始", "挂载分区"},
    {"init second stage started", "安卓 init 启动"},
    {"started service 'servicemanager'", "servicemanager（进程间通信）"},
    {"Userdata mounted", "/data 已挂载"},
    {"apexd: Activated", "系统模块（APEX）已激活"},
    {"started service 'zygote'", "zygote（Java 层）"},
    {"starting service 'surfaceflinger'", "图形服务（手机 GPU）"},
    {"starting service 'bootanim'", "开机动画"},
    {"sys.boot_completed=1", "启动完成"},
  };
  /** 安卓 10 到 13 的 init 只说「starting」，不说「started … has pid」；10、11 也不报 /data 挂好，用挂完后的下一个动作 */
  static final String[] OLD_STAGES = {
    null, null, null, "starting service 'servicemanager'", "processing action (post-fs-data)", null, "starting service 'zygote'", null, null, null,
  };
  public static final int DONE = STAGES.length - 1;

  /** 看到这一行以后走到哪一步，不倒退；api = 0 时只认新的说法 */
  static int stageAt(String line, int stage, int api) {
    for (int i = STAGES.length - 1; i > stage; i--)
      if (line.contains(STAGES[i][0]) || api > 0 && OLD_STAGES[i] != null && line.contains(OLD_STAGES[i])) return i;
    return stage;
  }

  /** 到这一步安卓 init 第二阶段已经在跑，控制台 shell（vinit 让它 on init 就起）能收 reboot 命令；/data 在这之后才挂 */
  private static final int SHELL_STAGE = 3;
  /** 到这一步 /data 挂好了、APEX 都激活了：GuestShell 的脚本跑得起来，也有墓碑可看 */
  private static final int ZYGOTE_STAGE = 6;

  // 开发者选项里「同址模式测试」打开时加的开机参数
  public static final String COHOST_TEST_ARGS = "kimage=shared cohost_layout=1 cohost_test=20 cohost_exec=2";
  private volatile int bootMode;  // 这次开机的运行模式：选的那种，自动恢复要用安全模式时是 0
  private volatile int wantMode;  // start() 时选着的运行模式：reboot_exit 循环里不变，自动再开也不变（不然不知道是哪一样起了作用）
  private volatile String bootModeLabel, bootModeVm;
  private volatile boolean expectCohostAll;
  /** 这次开机真的是同址模式：要的是它，内核也没说别的。expectCohostAll 内核一说话就清掉了，到桌面时要看这个 */
  private volatile boolean bootCohostAll;
  /** 这次开机实际用的模式（按最终命令行）：seccomp / cohost=<值>；测速记录按它打标签 */
  private volatile String bootTag = "seccomp";
  /** 这次开机 boot_completed 的时刻（elapsedRealtime），0 = 还没开完；测速要等它过了 60 秒 */
  private volatile long bootDoneAt;
  /** 虚拟机的进程什么时候没的；0 = 这次打开 App 还没开过 */
  private volatile long offAt;
  /** 「两种模式对比」要在下一次 reboot_exit 重启时换模式（普通的重启不换，见 start()） */
  private volatile boolean remodeOnReboot;
  /** restart() 已让虚拟机重启、reboot_exit 循环还没接手：这段时间引擎仍报「开完机」，但测速不该开始 */
  private volatile long rebootReqAt;  // elapsedRealtime，0 = 没有
  public static final String[] GFX_MODE_NAME = {"省往返（默认）", "异步", "同步"};
  public static final String[] GFX_MODE_DESC = {"异步交换、异步合成、glBufferData 不等回话", "异步交换、异步合成", "同步交换、同步合成"};

  private static final int MAX_LINES = 6000;
  private static final int MAX_LOG_CHARS = 300_000;
  private static final int BOOT_HEAD_CHARS = 40_000;
  private static final java.util.regex.Pattern KEY_LINE = java.util.regex.Pattern.compile(
      "运行模式：|cohost_test|cohost-hello|cohost-android|selftest|cohost: |Calibrating delay loop|sys\\.boot_completed=1\\) from \\(/(?:system/etc/init/hw|init\\.rc)|Co-hosted layout|Address space|Kernel image shared|Kernel command line|vmsnd: |Kernel panic|BUG:|Oops|G2 [a-z0-9_.]+ (?:PASS|FAIL|SKIP)|G2 done|VMGPU |图形方式：|vinit: GPU 直通|kgslpt: |vinit: (?:fps|hwc3|vsync|rom|sf) |vinit: 失败|屏幕刷新率：|系统文件直接映射：|um_direct: |um_stackwin: ");
  /** 日志页「出错」里列的行 */
  public static final java.util.regex.Pattern ERR_LINE = java.util.regex.Pattern.compile(
      "Kernel panic|BUG:|Oops|FATAL|InitFatalReboot|received signal|exited with status [1-9]|失败|出错|崩溃|注意：|Segmentation fault|Unable to|cannot |Failed to mount|G2 [a-z0-9_.]+ FAIL|VMGPU FAIL");

  private static VmEngine inst;

  /** 远程实验室（labapp）用：引擎单例建好了没（只读，不创建；无头拉起主进程时不该为了看状态就把引擎建出来）。 */
  public static synchronized boolean exists() {
    return inst != null;
  }

  public static synchronized VmEngine get(Context c) {
    if (inst == null) inst = new VmEngine(c.getApplicationContext());
    return inst;
  }

  private final Context ctx;
  public final VmStore store;
  /** 这次开的安卓是哪个 API 级别；只有自带 vendor 的老系统（安卓 10 到 13）知道，别的是 0 */
  private volatile int guestApi;
  final Handler ui = new Handler(Looper.getMainLooper());
  private final List<Listener> listeners = new CopyOnWriteArrayList<>();

  // ---- 状态（界面直接读） ----
  public volatile VmConfig current;
  public volatile boolean busy;
  public volatile int stage;
  public final double[] stageAt = new double[STAGES.length];
  public volatile String status = "未启动";
  public volatile int level = IDLE;
  public volatile boolean shuttingDown;
  public volatile long startedAt;
  public volatile int bootedAfter;
  public volatile int cpuPct = -1;
  public volatile long rssMb;
  /** 这次开机 KernelSU 有没有加载（null = 还不知道） */
  public volatile Boolean ksuLoaded;
  /** 这次开机 init_boot 里的 kernelsu.ko 换成了 APK 里的 */
  public volatile boolean koReplaced;
  /** 虚拟机里装了哪家的管理器（包名），null = 没装或不知道 */
  public volatile String ksuManager;
  /** 到桌面了，但管理器装没装推后了还没问到：界面别说「没装」 */
  public volatile boolean ksuManagerLate;
  public volatile String kernelVersion;
  /** 这次开机的日志里见过 kernelsu.ko 自己打的招呼：确实加载了，别的检测再说没有也不算 */
  private volatile boolean ksuGreeted;

  // 下载系统
  public volatile boolean downloading;
  public volatile String dlWhat = "";
  public volatile long dlDone, dlTotal;
  public volatile String dlError;
  public volatile long dlStartedAt;
  /** 这次（这一段连接）开始时已经有多少：速度只算之后下的 */
  public volatile long dlStartBytes;
  /** 网络断了、正在等着自动重试：「网络断了，12 秒后重试（第 2 次）」；没在等是 null */
  public volatile String dlNote;
  /** 下好（装好）一次加一：准备页靠它认出「重新下载」做完了（旧镜像一直在，看 ready() 看不出来） */
  public volatile int dlOkSeq;
  private volatile boolean dlCancelling;
  // 导入系统镜像
  public volatile boolean importingSys;
  public volatile String sysWhat = "";
  public volatile long sysDone, sysAll;
  /** 上次导入没成的原因（中文）；留到下次开始导入，页面一直能看到 */
  public volatile String sysError;
  volatile SystemImport sysSlot;
  /** 下载好的系统正在导入（{@link #claimImport}）：后台活先别开始 */
  private boolean gsiImport;
  /** 下载 GSI */
  public final GsiDownloads gsi;
  /** 「ROM 检查」：只读一个文件，和虚拟机、后台活都不冲突，只和测速错开 */
  public final RomScan rom;
  /** 开发者选项的「性能探针」 */
  public final KPerfRun kperf = new KPerfRun(this);
  /** 开发者选项的「和真机对比」。有它自己的线程，不占 job：中间要开虚拟机 */
  public final GapBench gap = new GapBench(this);
  public final SlideTest slideTest = new SlideTest(this);
  final SfTiming.Watch sf = new SfTiming.Watch(this);
  private final AppOpens.Watch opens = new AppOpens.Watch(this);
  public final RomImport romImport;
  // 复制 / 修补等后台活：同时只有一件（runJob）。jobAll > 0 时有进度；jobCancel 由做事的代码在循环里看
  public volatile String job;
  public volatile long jobDone, jobAll;
  /** 这件活支持取消（界面据此画「取消」） */
  public volatile boolean jobCancelable;
  private volatile boolean jobCancel;
  /** 在虚拟机里跑脚本拿结果（发文件、取文件、装 APK……） */
  public final GuestShell guest;
  /** 开机后把手机的时区、电量送进虚拟机 */
  final PhoneSync phone;
  /** 这次开机的电量由谁给 */
  private volatile GuestDefaults.BatteryBy batteryBy = GuestDefaults.BatteryBy.COMMAND;
  /** 手机内存紧张时让虚拟机还一些内存 */
  final MemGive memGive;
  /** 给没编过的应用补编译，一次开机一个；没到过桌面是 null */
  volatile AppCompile apps;
  final CtxRelief ctxRelief;
  final MemFlow memFlow;
  /** 开发者选项「新加速（试验）」 */
  final MakerBoost boost;
  /** 开发者选项「通用加速」：原版系统的 */
  final CommonTune tune;
  /** 厂商系统带着的三个开关，没开成就先不带 */
  final MakerExtras extras;
  /** KernelSU 安全模式（一次性，开机时替用户按音量下） */
  private final KsuSafeBoot ksuSafe = new KsuSafeBoot(new KsuSafeBoot.Io() {
    @Override
    public boolean input(int[] ev, int count) {
      return VmGfx.input(ev, count);
    }

    @Override
    public void say(String msg) {
      note(msg);
      toast(msg);
      changed();
    }
  });
  /** 虚拟机的横竖屏 */
  public final GuestRotation rotation;
  /** 虚拟机的屏幕刷新率 */
  final GuestRefresh refresh;
  final PhoneVsync phoneVsync;
  /** 剪贴板同步（和「输入文字」借道） */
  public final GuestClip clip;
  /** 手机的传感器、定位给虚拟机用（隐私权限，默认都关） */
  final DevHub dev;
  final CamHub cam;
  final VibHub vib;
  /** 剪贴板的手机这一头，界面线程用 */
  public final PhoneClip phoneClip;

  public volatile boolean importing, ksuBusy, perfBusy, benchBusy, m1Busy;
  /** 「GPU 直通 G0 探路」在跑着（不开虚拟机，只读手机 GPU 驱动） */
  public volatile boolean gpuBusy;
  /** 正在跑的探路是不是 G0B（给界面选「约 20 秒 / 约 1 到 2 分钟」；gpuBusy 为 false 时无意义） */
  public volatile boolean gpuRunG0b;
  /** 正在跑的探路是哪一种：0 = G0A，1 = G0B，2 = G0C 全量，3 = QTI 句柄单项测试（G0C 里的 QTI 阶段单独跑，同一份代码）（gpuRunG0b 保留，等于 gpuRunKind == 1；gpuBusy 为 false 时无意义） */
  public volatile int gpuRunKind;
  /** G0B 里「同时跑内存斜坡」：默认关，只在这次运行里有效（不存盘，重开 App 就回到关），打开前要在界面上确认 */
  public volatile boolean gpuRamp;
  /** 「Settings 复现并抓崩溃」在虚拟机里跑着 */
  public volatile boolean sceneBusy;
  /** 「测流畅度」在跑着（脚本在虚拟机里、App 在合成手势） */
  public volatile boolean smoothBusy;
  public volatile String smoothLabel;
  /** 一键自检在跑（同时也占着 job） */
  public volatile boolean checkBusy;
  /** 自检已经占了位子，但还在等开机后自动跑的那两次诊断发出去 */
  private volatile boolean checkSettling;
  /** 自检现在做到哪一项 */
  public volatile String checkLabel;
  /** 同址逐项测试在跑（同时也占着 job） */
  public volatile boolean cohostBusy;
  /** 它现在做到哪一步 */
  public volatile String cohostLabel;
  /** 这一轮的结果存过几次；0 = 还在准备，盘上的是上一轮的 */
  public volatile int cohostSeq;
  /** 内核能力自测在跑（同时也占着 job） */
  volatile boolean kernelCheckBusy;
  /** 磁盘加密测速在跑（同时也占着 job） */
  volatile boolean diskCheckBusy;
  /** 这次开机的看护（CohostGuard）：每次起内核进程换一个；没起来时是 null */
  private volatile CohostGuard guard;
  public final StringBuilder benchLog = new StringBuilder();

  private final ArrayDeque<String> lines = new ArrayDeque<>();
  private final ArrayDeque<String> errLines = new ArrayDeque<>();
  public volatile int rev;
  private final StringBuilder log = new StringBuilder();
  private final StringBuilder bootHead = new StringBuilder();
  private final StringBuilder keyLines = new StringBuilder();

  private volatile Process vm;
  private volatile Writer console;
  private volatile boolean stopping, restartPending;
  /** 「关掉这台并开那台」：正在关机，关好以后接着开这台（编号） */
  private volatile String startNext;
  private volatile int vmPid;
  private volatile int lastExit;
  /** 内核打过「reboot: Power down」：虚拟机自己关的机（安卓里点关机），不是意外停止 */
  private volatile boolean sawPowerDown;
  /** 手机杀掉了虚拟机的一个借用进程，内核只好停下：退出码看不出来，日志里有 */
  private volatile boolean hostKilled;
  static final String HOST_KILLED = "is gone under a live task (signal 9)";
  private volatile int zygoteDeaths, sfDeaths;
  private Writer logFile;

  // 调试开关（开发者选项）
  public int gfxMode;
  public boolean trace;
  public boolean autoSwipe = true;

  private VmEngine(Context c) {
    ctx = c;
    store = VmStore.get(c);
    gfxMode = store.prefs().getInt("gfxMode", 0);
    guest = new GuestShell(shareDir(), new GuestShell.Io() {
      @Override
      public void send(String line) {
        VmEngine.this.send(line);
      }

      @Override
      public Object session() {
        return vm;
      }
    });
    phone = new PhoneSync(ctx, store.prefs(), new PhoneSync.Io() {
      @Override
      public String busy() {
        return guestBusy();
      }

      @Override
      public GuestShell.Res run(String script) throws IOException {
        return guest.run(script, 60_000);
      }

      @Override
      public void note(String msg) {
        VmEngine.this.note(msg);
      }
    });
    memGive = new MemGive(ctx, store.prefs(), new MemGive.Io() {
      @Override
      public String busy() {
        return memBusy();
      }

      @Override
      public MemGive.Phone phone() {
        return MemGive.Phone.now(ctx, avail());
      }

      @Override
      public long avail() {
        return PhoneMem.availMb(new File("/proc"));
      }

      private PhoneMem mem;
      private int memPid;

      @Override
      public long held() {
        int pid = vmPid;
        if (mem == null || memPid != pid) mem = new PhoneMem(memPid = pid);
        return mem.heldMb();
      }

      @Override
      public boolean flow() {
        return memFlow.live();
      }

      @Override
      public boolean freeing() {
        return memFlow.working();
      }

      @Override
      public void hush() {
        memFlow.hush();
      }

      @Override
      public GuestShell.Res run(String script) throws IOException {
        return guest.run(script, 30_000);
      }

      @Override
      public void log(String msg) {
        HostWatch.event(msg);  // 诊断摘要的「宿主状态」里也有
        note(msg);
        flushLogFile();
      }
    }, null);
    ctxRelief = new CtxRelief(new CtxRelief.Io() {
      @Override
      public String wait(int ms) {
        return VmGfx.ctxWait(ms);
      }

      @Override
      public String busy() {
        return memBusy();
      }

      @Override
      public GuestShell.Res run(String script) throws IOException {
        return guest.run(script, 15_000);
      }

      @Override
      public void log(String msg) {
        HostWatch.event(msg);
        note(msg);
      }
    });
    Undo184.run(store.prefs());
    boost = new MakerBoost(store.prefs());
    tune = new CommonTune(store.prefs());
    extras = new MakerExtras(store.prefs());
    video = new HwVideo(store.prefs(), appVersion(), new File(ctx.getFilesDir(), "hwvideo.live"));
    new Thread(() -> {  // 要问系统服务，先看好：设置里要说能不能用，开机也要用
      HwVideo.look();
      changed();
    }, "codecs").start();
    capBad = new BadBoots(store.prefs(), MemCap.PREF);
    direct = new DirectMap(this);
    memFlow = new MemFlow(store.prefs(), new MemFlow.Io() {
      private PhoneMem mem;
      private int memPid;

      @Override
      public MemGive.Phone phone() {
        return MemGive.Phone.now(ctx, PhoneMem.availMb(new File("/proc")));
      }

      @Override
      public String busy() {
        return flowBusy();
      }

      @Override
      public boolean desktop() {
        return booted();
      }

      @Override
      public long held() {
        int pid = vmPid;
        if (mem == null || memPid != pid) mem = new PhoneMem(memPid = pid);
        return mem.heldMb();
      }

      @Override
      public long app() {
        return MemCap.app(new File("/proc"));
      }

      @Override
      public boolean direct() {
        return memDirect;
      }

      private final MemWeigh scale = new MemWeigh(new File("/proc"), new File("/sys"));
      private PhoneMem weighMem;
      private int weighPid;

      /** 在 {@link MemFlow} 的另一条线程里：不和上面那个共用 */
      @Override
      public MemWeigh.Now weigh() {
        int pid = vmPid;
        if (weighMem == null || weighPid != pid) weighMem = new PhoneMem(weighPid = pid);
        return scale.weigh(pid, weighMem.heldMb());
      }

      @Override
      public GuestShell.Res run(String script) throws IOException {
        return guest.run(script, 30_000);
      }

      @Override
      public void log(String msg) {
        writeLog(String.format(Locale.ROOT, "[%6.1f] %s", (System.nanoTime() - memFlowT0) / 1e9, msg));
        if (!msg.startsWith(LogDigest.FLOW) && !msg.startsWith(LogDigest.CAP) && !msg.startsWith(LogDigest.WEIGH)) HostWatch.event(msg);
        flushLogFile();  // App 随时可能被杀，这几行正是要留下的
      }
    }, new File("/proc"));
    rotation = new GuestRotation(new GuestRotation.Guest() {
      @Override
      public Object session() {
        return vm;
      }

      @Override
      public GuestShell.Res run(String script, long timeoutMs) throws IOException {
        return guest.run(script, timeoutMs);
      }

      @Override
      public int api() {
        return guestApi;
      }
    }, new GuestRotation.Marks() {
      @Override
      public String get(String vm) {
        return store.prefs().getString("land." + vm, null);
      }

      @Override
      @android.annotation.SuppressLint("ApplySharedPref")  // 要赶在命令发出去之前落盘
      public void put(String vm, String was) {
        store.prefs().edit().putString("land." + vm, was).commit();
      }
    }, this::changed);
    refresh = new GuestRefresh(new GuestRefresh.Guest() {
      @Override
      public Object session() {
        return vm;
      }

      @Override
      public String busy() {
        return guestBusy();
      }

      @Override
      public GuestShell.Res run(String script, long timeoutMs) throws IOException {
        return guest.run(script, timeoutMs);
      }
    }, new GuestRefresh.Host() {
      @Override
      public long now() {
        return SystemClock.elapsedRealtime();
      }

      @Override
      public void vsync(int hz) {
        VmGfx.setVsync(hz);
      }

      @Override
      public void note(String msg) {
        VmEngine.this.note(msg);
      }

      @Override
      public void next(String vm, int hz) {
        if (store.prefs().getInt(FPS_NEXT + vm, 0) != hz) store.prefs().edit().putInt(FPS_NEXT + vm, hz).apply();
      }

      @Override
      public void changed() {
        VmEngine.this.changed();
      }
    });
    phoneVsync = new PhoneVsync(PhoneVsync.phone(ctx), new PhoneVsync.Out() {
      @Override
      public boolean shown() {
        return VmGfx.hasSurface();
      }

      @Override
      public void vsync(long deadline, long period, long lead) {
        VmGfx.phoneVsync(deadline, period, lead);
      }
    });
    vib = new VibHub(new PhoneVibrator(c));
    VmGfx.vibrator = vib;
    VmGfx.onSurface = () -> {
      phoneVsync.kick();
      vib.look();
    };
    VmGfx.direct = store.prefs().getBoolean(VmGfx.DIRECT_PREF, true);
    VmGfx.oneGo = store.prefs().getBoolean(VmGfx.ONE_GO_PREF, true);
    VmGfx.ctxGuard = store.prefs().getBoolean(VmGfx.CTX_GUARD_PREF, true);
    VmGfx.ctxSave = store.prefs().getBoolean(CtxRelief.PREF, true);
    VmGfx.postAsync = store.prefs().getBoolean(VmGfx.POST_ASYNC_PREF, true);
    VmGfx.pickFour = store.prefs().getBoolean(VmGfx.PICK_FOUR_PREF, true);
    VmGfx.presentAt = store.prefs().getBoolean(VmGfx.PRESENT_AT_PREF, true);
    VmGfx.yuvAhb = video.on();
    VmGfx.binFmtZero = store.prefs().getBoolean(VmGfx.BIN_FMT_PREF, true);
    clip = new GuestClip(shareDir(), new GuestClip.Io() {
      @Override
      public Object session() {
        return vm;
      }

      @Override
      public String busy() {
        return guestBusy();
      }

      @Override
      public GuestShell.Res run(String script, long timeoutMs) throws IOException {
        return guest.run(script, timeoutMs);
      }

      @Override
      public void helper(File dst) throws IOException {
        BootLoader.copyAsset(ctx, "vmclip.jar", dst);
      }

      @Override
      public void toPhone(String text, boolean secret) {
        ui.post(() -> phoneClip.set(text, secret));
      }

      @Override
      public void ready() {
        ui.post(() -> phoneClip.fresh());
      }

      @Override
      public void changed() {
        VmEngine.this.changed();
      }
    });
    phoneClip = new PhoneClip(c, clip);
    PhoneDevices pd = new PhoneDevices(c);
    dev = new DevHub(pd, VmGfx.DEV_OUT, this::changed);
    pd.attach(dev);
    VmGfx.devices = dev;
    PhoneCamera pc = new PhoneCamera(c);
    cam = new CamHub(pc, VmGfx.CAM_OUT, () -> rotation.landscape(), this::changed, this::note);
    pc.attach(cam);
    VmGfx.camera = cam;
    diskCheckSweep();
    // App 被杀时「两种模式对比」可能做到一半：运行模式选项还停在对比换过去的那个，这里还原
    PerfCompare.Plan left = loadPlan();
    if (left != null) {
      clearPlan();
      setRunMode(left.restore);
    }
    AppExit gone = appGone();
    boolean capped = capBad.left() != 0;
    MemBox.Last box = gone == null ? null : memBox(gone);
    if (box != null && gone.trace.isEmpty() && (gone.kind == AppExit.Kind.MEMORY || gone.okill() || gone.raw == null)) gone = gone.with(box.say(), false);
    boolean game = store.prefs().getBoolean(MemCap.GAME_PREF, false);
    MemCap.killed(store.prefs(), gone, box, memLimits(), store.totalRamMb());  // 因为内存被关的，下次多让一点
    if (game && !store.prefs().getBoolean(MemCap.GAME_PREF, false)) capSay = "当它已加入游戏助手来用内存，还是因为占得太多被关了，先把「已加入游戏助手」关掉";
    capOff(capBad.killed(gone != null && (gone.kind == AppExit.Kind.MEMORY || gone.innocentBoot())));
    boolean byGpu = gpuKilled(gone);
    if (byGpu) store.prefs().edit().remove(ACCEL_BOOT).apply();  // 一次只怪一样：先不带直通试，还不行再轮到加速
    selKilled(gone, byGpu);
    boolean innocent = byGpu || gone != null && gone.innocentBoot();
    innocent |= extras.killed(innocent) != null;  // 关掉了的话，设置里和以后每次开机都会说
    videoSay = video.opened(gone != null && gone.kind == AppExit.Kind.NATIVE, innocent);
    boolean byDirect = !innocent && direct.left();
    direct.killed(innocent);
    if (byDirect) store.prefs().edit().remove(ACCEL_BOOT).apply();  // 也是一次只怪一样，它最新，先怪它
    boolean others = boost.left() || store.prefs().contains(ACCEL_BOOT);
    boost.killed(innocent || byDirect || capped);
    tune.killed(innocent || byDirect || others);  // 通用加速最后才怪：厂商系统里跑稳了的
    gpuLeft(gone);
    accelKilled(gone);
    quickOpen();
    makerAskAgain();
    for (VmConfig v : store.list()) {  // 换了 App 版本：以前换过开机方式的，按原来的再试
      recoveryExpire(v);
      adrenoExpire(v);
    }
    perfTable = compareText();
    dlDone = store.image.downloaded();
    dlTotal = AndroidImage.ZIP_SIZE;
    if (dlDone > 0) dlError = DownloadRetry.PAUSED;  // 上次下到一半 App 没了：当成暂停，别一打开就自己用流量接着下
    gsi = new GsiDownloads(this);
    rom = new RomScan(this);
    romImport = new RomImport(this);
    romLog = new RomLog(shareDir());
    store.release = direct::release;
    ui.postDelayed(direct::poke, 20_000);  // 上次没做完的接着做；刚打开 App 时不抢
    if (gone != null) {
      memHintKeep(gone);
      appGoneKeep(gone);
    }
    // 上次开着时改的、还没轮到用 App 就没了：现在合进去。刚才没了的那台要等它的摘要写好（appGoneKeep 做完会合）
    Thread keeping = goneWork;
    for (VmConfig v : store.list()) if (keeping == null || !v.id.equals(gone.run.vm)) applyNext(v, false);
  }

  // ---- App 上次是怎么没的（AppExit） ----

  /** 正在存上次的现场（{@link #appGoneKeep}）：开机要等它，不然 last.log 就清空了 */
  private volatile Thread goneWork;

  /** App 刚起来：上次开着虚拟机时 App 就没了的话，问系统是怎么没的。没有这回事是 null */
  private AppExit appGone() {
    AppExit.Run r = AppExit.Run.parse(store.prefs().getString(AppExit.PREF, null));
    if (r == null) return null;
    store.prefs().edit().remove(AppExit.PREF).commit();
    AppExit x = AppExit.find(ctx, r);
    if (x.raw != null && AppExit.relaunched(store.prefs(), x.raw)) return null;  // 等虚拟机停等太久，App 自己先重开了
    if (x.kind == AppExit.Kind.CRASH) x = x.with(AppExit.javaTrace(CrashLog.file(ctx), r), false);  // 界面弹过一次就删
    return x;
  }

  /** 是内存不够没的：记下来，界面上说一句（{@link MemHint}）。{@link #appGone} 每件事只认一次，所以也只记一次 */
  private void memHintKeep(AppExit x) {
    VmConfig c = store.find(x.run.vm);
    MemHint m = c == null ? null : MemHint.of(x, store.memGiven(c), store.totalRamMb());
    if (m != null) store.prefs().edit().putString(MemHint.PREF + c.id, m.toText()).apply();
  }

  /** 要对这台说的；没有是 null。内存已经改过、是以前同编号的那台的：顺手删掉，以后改回来也不再提 */
  MemHint memHint(VmConfig c) {
    String s = store.prefs().getString(MemHint.PREF + c.id, null);
    if (s == null) return null;
    MemHint m = MemHint.parse(s);
    if (m != null && m.mem == store.memGiven(c) && m.at >= c.created) return m;
    store.prefs().edit().remove(MemHint.PREF + c.id).apply();
    return null;
  }

  void memHintClear(VmConfig c) {
    if (!store.prefs().contains(MemHint.PREF + c.id)) return;
    store.prefs().edit().remove(MemHint.PREF + c.id).apply();
    changed();
  }

  private MemBox.Last memBox(AppExit x) {
    VmConfig c = store.find(x.run.vm);
    File f = c == null ? null : MemBox.file(MemFlow.file(c.dir));
    return f == null || f.lastModified() < x.run.start ? null : MemBox.read(f);  // 更早的哪次留下的：那次没带着它开
  }

  /** 这家手机会按一个应用一共占多少来关 */
  static boolean memLimits() {
    return MemCap.limits(Build.MANUFACTURER) || MemCap.limits(Build.BRAND);
  }

  private static File exitFile(VmConfig c) {
    return new File(c.logs(), AppExit.FILE);
  }

  /** 那次开机没机会存摘要：现在补一份进「历史」，带上原因。读崩溃现场和日志都放后台 */
  private void appGoneKeep(AppExit x) {
    VmConfig c = store.find(x.run.vm);
    if (c == null) return;
    try {
      x.save(exitFile(c));  // 先存：后台那一步没做完，摘要里也有
    } catch (IOException ignored) {
      // 手机空间满了：提示里还有
    }
    Thread t = new Thread(() -> {
      try {
        List<String> tr = AppExit.trace(ctx, x);
        if (!tr.isEmpty()) x.with(tr, false).save(exitFile(c));
        // 已经点了关机、又是被划掉或清理的：和好好关机一样，不用存
        if (!(x.run.stopping && x.kind.innocent()) && new File(c.logs(), "last.log").length() > 0) saveBootDigest(c);
      } catch (IOException ignored) {
        // 同上
      } finally {
        if (!live(c)) applyNext(c, false);
        goneWork = null;
      }
    }, "app-exit");
    goneWork = t;
    t.start();
  }

  /** 读改写 {@link AppExit#PREF} 时拿着：虚拟机线程和按停止的线程都会改 */
  private final Object runSync = new Object();

  /** 虚拟机进程起来了：记下开着它的是这个进程 */
  private void runMark(VmConfig c) {
    synchronized (runSync) {
      store.prefs().edit().putString(AppExit.PREF, AppExit.Run.now(ctx, c.id, stopping).toText()).commit();
    }
  }

  /** 按了关机或停止（stopping 已经是 true）：从这起 App 没了不算「没关机」 */
  private void runStopping() {
    synchronized (runSync) {
      AppExit.Run r = AppExit.Run.parse(store.prefs().getString(AppExit.PREF, null));
      if (r != null && !r.stopping) store.prefs().edit().putString(AppExit.PREF, r.stop().toText()).apply();
    }
  }

  private void runEnded() {
    synchronized (runSync) {
      store.prefs().edit().remove(AppExit.PREF).apply();
    }
  }

  /** 等上次的现场存好；卡住了也不拦着开机 */
  private void appGoneWait() throws InterruptedException {
    Thread t = goneWork;
    if (t != null) t.join(15_000);
  }

  public void addListener(Listener l) {
    listeners.add(l);
  }

  public void removeListener(Listener l) {
    listeners.remove(l);
  }

  private volatile boolean changePosted;

  void changed() {
    if (changePosted) return;
    changePosted = true;
    ui.postDelayed(() -> {
      changePosted = false;
      for (Listener l : listeners) l.onChange();
    }, 200);
  }

  void toast(String msg) {
    ui.post(() -> {
      for (Listener l : listeners) l.onToast(msg);
    });
  }

  private void result(String title, String text) {
    ui.post(() -> {
      for (Listener l : listeners) l.onResult(title, text);
    });
  }

  public boolean running() {
    return vm != null;
  }

  public boolean isRunning(VmConfig c) {
    return vm != null && current != null && c != null && current.id.equals(c.id);
  }

  public boolean booted() {
    return vm != null && stage >= DONE;
  }

  public boolean hasConsole() {
    return console != null;
  }

  /**
   * 已经定了要接着开、还没开始的那一次：自动再开、用户要的重启、关掉这台换另一台，都是它。上一个进程一结束（vm 变空的同时）就有，到 {@link #start} 接手或者放弃才没有；
   * 这中间 {@link #busy} 一直是 true，所以开机、删除、后台活、实验室、前台服务都当它正在开机。按停止就是把它清掉。
   */
  private static final class Retry {
    final VmConfig c;
    /** 接着用的那个；用户要的重启是 null（从头数，运行模式也重新读） */
    final BootDoctor doctor;
    final int mode;
    final boolean lab;
    /** 上一次为什么没开成；用户要的重启、换一台是空串 */
    final String cause;
    /** {@link #switchTo}、{@link #reopen} 要的：可能得换进程（重开 App）才能开 */
    final boolean next;
    /** 上一次开机的唤醒锁已经放了，下一次的还没拿 */
    final android.os.PowerManager.WakeLock lock;

    Retry(VmConfig c, BootDoctor doctor, int mode, boolean lab, String cause, boolean next, android.os.PowerManager.WakeLock lock) {
      this.c = c;
      this.doctor = doctor;
      this.mode = mode;
      this.lab = lab;
      this.cause = cause;
      this.next = next;
      this.lock = lock;
    }
  }

  private volatile Retry retry;

  /** 这就要接着开（还没开始，按停止就不开了） */
  public boolean retrying() {
    return retry != null;
  }

  /** 开着的、正在开的、这就要开的那台；没有是 null。换一台时它比 {@link #current} 早变 */
  public VmConfig active() {
    Retry r = retry;
    return r != null ? r.c : vm != null || busy ? current : null;
  }

  /** 按「关机」有用：开着还没在关，或者正在开机（进程起没起来都行） */
  boolean stoppable() {
    return vm != null ? !shuttingDown : busy;
  }

  private static final String RETRYING = "正在启动：刚才停了，这就接着开";

  /** 有活要在后台接着做：前台服务和通知看它（虚拟机开着、下载、导入系统、复制 / 备份……） */
  public boolean working() {
    return running() || busy || downloading || importingSys || job != null || gsi.active || rom.busy() || gap.busy || direct.active();
  }

  /** 没有虚拟机开着，也没有别的活、没在测速、没在两次开机之间（自己试、自动恢复，retry 不是空的）：能在后台慢慢准备「系统文件直接映射」 */
  boolean quiet() {
    return vm == null && !busy && retry == null && !downloading && !importingSys && job == null && !gsi.active && !romImport.active && !rom.busy() && !GpuProbe.busy() && !measuring();
  }

  /**
   * 现在不能动这台的磁盘（删除、恢复出厂、换系统、快照、复制、修补 init_boot……）的原因；null = 可以。
   * 会改 /data 或 init_boot 的入口都先问它：点了开机、进程还没起来的那一两秒 isRunning 还是 false。
   */
  public String cannotModify(VmConfig c) {
    String why = cannotDelete(c);
    if (why == null && c != null && SnapshotStore.pending(c)) why = RESTORE_PENDING;
    return why;
  }

  private static final String RESTORE_PENDING = "上次恢复快照没做完，先到「快照」页接着做完";

  /** 同上，但删除整台不管「恢复快照做到一半」：要删掉的东西不用先恢复完 */
  public String cannotDelete(VmConfig c) {
    if (isRunning(c)) return "先关机";
    VmConfig a = active();
    if (busy && a != null && c != null && a.id.equals(c.id)) return "正在准备开机，稍后再试";
    if (job != null) return job + "，等它做完";
    if (importingSys) return "正在导入系统，等导入完";
    return null;
  }

  /**
   * 现在不能往虚拟机里送命令（发文件、取文件、装 APK、输入文字……）的原因；null = 可以。
   * 抓现场、测流畅度、测速、KSU 的脚本在控制台前台跑着，这时发的命令会排在后面，还会混进它们的输出。
   */
  public String guestBusy() {
    if (!booted()) return "等安卓启动完成";
    if (stopping || shuttingDown) return "虚拟机正在关机";
    if (rebootReqAt != 0 && SystemClock.elapsedRealtime() - rebootReqAt < 90000) return "虚拟机正在重启";
    if (sceneBusy) return "正在抓 Settings 崩溃现场，等它结束";
    if (smoothBusy) return "正在测流畅度，等它结束";
    if (gap.guestPart) return "正在" + Gap.TITLE + "，等它做完";
    if (perfBusy && !perfHostRunning) return "正在测速，等它结束";
    if (ksuBusy) return "KernelSU 操作还没完，等它结束";
    return null;
  }

  /** 这次开机的起点（System.nanoTime），{@link MemFlow} 的行按它写时间 */
  private volatile long memFlowT0;
  /** 这次开机用的是直通：显存记在虚拟机名下 */
  private volatile boolean memDirect;
  private final PhoneWarn phoneWarn = new PhoneWarn(new PhoneWarn.Io() {
    @Override
    public void warned(boolean kill, boolean heap, long pss, String say) {
      if (heap) note(LogDigest.WARN + "说 App 自己的 Java 内存太多（" + say + "）");
      else memFlow.warned(kill, pss, say);
    }

    @Override
    public void save() throws IOException {
      if (booted()) guest.run("sync", 3_000);
    }
  });

  /** 现在不能让虚拟机归还内存的原因：除了 {@link #guestBusy}，后台活（快照、备份、自检、各种测试）、测速、对比、实验室开的机也不能打扰 */
  String memBusy() {
    String b = guestBusy();
    return b != null ? b : memTesting();
  }

  /** 给 {@link MemFlow} 用的：它开机时就在干活，「等安卓启动完成」不算，正在测试、对比、实验室开的机从第一秒起就算 */
  String flowBusy() {
    return booted() ? memBusy() : memTesting();
  }

  /** 按手机的余量给内存（{@link MemCap}）连着没开好就自动关 */
  private final BadBoots capBad;
  /** 自动关掉时说的话，下次开机写进日志 */
  private String capSay;

  private void capOff(String t) {
    if (t == null) return;
    capBad.off(t);
    store.prefs().edit().putBoolean(MemCap.PREF, false).apply();
    capSay = t;
  }

  /** 用户自己选的：以前自动关掉的事也不提了 */
  void setMemCap(boolean on) {
    store.prefs().edit().putBoolean(MemCap.PREF, on).apply();
    capBad.forget();
  }

  /** 这台下次开机会少用内存（{@link MemHint} 那一句用）：开关开着，而且它带得上 */
  boolean memCapNext(VmConfig c) {
    return store.prefs().getBoolean(MemCap.PREF, true) && (store.isMaker(c) || boost.stock());
  }

  /**
   * 这次开机虚拟机先用多少内存，不管是 null。只在平常开机、同址模式里；附加内核参数里写 um_mem_hold=-1 就是不要，写别的数就是一开始扣多少 MB。
   * 压缩内存一起带上：少给的那一截靠它补，写了 vm.zram=0 的听用户的
   */
  private MemCap.Plan memCap(VmConfig c, boolean on, boolean gpu, List<String> cmd, List<String> ex) {
    String own = RunMode.knobValue(ex, MemCap.ARG);
    long want = -1;
    if (own != null) {
      try {
        want = Long.parseLong(own);
      } catch (NumberFormatException e) {
        return null;
      }
    }
    if (!on || own != null && want < 0 || !store.prefs().getBoolean(MemCap.PREF, true) || !"all".equals(RunMode.finalPolicy(cmd, ex)) || RunMode.hasKey(ex, MemFlow.ARG)) return null;
    String z = RunMode.knobValue(ex, RunMode.ZRAM_ARG);
    return new MemCap.Plan(store.memMb(c), store.totalRamMb(), PhoneMem.availMb(new File("/proc")), MemCap.lines(store.prefs(), memLimits(), store.totalRamMb()),
        gpu, z == null || !z.matches("0*") && !RunMode.zramOdd(ex), MemCap.strict(store.prefs()), want);
  }

  /** {@link #memBusy} 里和开没开完机没关系的那几条 */
  private String memTesting() {
    if (stopping || shuttingDown) return "虚拟机正在关机";
    String j = job;
    if (j != null) return j + "，等它做完";
    if (perfBusy || benchBusy || m1Busy || gpuBusy || checkBusy || labBoot || gap.busy || perfPlanActive()) return "正在测试";
    return null;
  }

  private void setStatus(String text, int lv) {
    status = text;
    level = lv;
    changed();
  }

  // ---- 日志 ----

  public synchronized List<String> lines() {
    return new ArrayList<>(lines);
  }

  public synchronized List<String> errorLines() {
    return new ArrayList<>(errLines);
  }

  public synchronized int errorCount() {
    return errLines.size();
  }

  /** 界面上和日志文件里各一份 */
  public void post(String text) {
    String line = mask.hide(text);
    synchronized (this) {
      for (String l : line.split("\n", -1)) {
        lines.addLast(l);
        if (lines.size() > MAX_LINES) lines.removeFirst();
        if (ERR_LINE.matcher(l).find() && !l.contains("$(echo")) {
          errLines.addLast(l);
          if (errLines.size() > 500) errLines.removeFirst();
        }
      }
      log.append(line).append('\n');
      if (log.length() > MAX_LOG_CHARS * 2) log.delete(0, log.length() - MAX_LOG_CHARS);
      keep(line + "\n");
      rev++;
    }
    changed();
  }

  /** 日志里不留编号（序列号、网卡地址、IMEI）：写之前就拿掉，不等到分享的时候 */
  private volatile Identity.Mask mask = Identity.Mask.NONE;

  /** 连同附加内核参数里自己写的序列号：现在的，和这次（上次）开机用的 */
  private Identity.Mask maskOf(VmConfig c) {
    if (c == null) return Identity.Mask.NONE;
    Set<String> also = new java.util.LinkedHashSet<>(Identity.typedSerials(Arrays.asList((extraArgs() + " " + bootExtra).split("\\s+"))));
    if (c.wifi != null) also.addAll(c.wifi.secrets());
    return Identity.Mask.of(c.ident == null ? Identity.legacy(c.id) : c.ident, also);
  }

  private void keep(String s) {
    if (bootHead.length() < BOOT_HEAD_CHARS)
      bootHead.append(s, 0, Math.min(s.length(), BOOT_HEAD_CHARS - bootHead.length()));
    if (keyLines.length() > 50_000) return;  // 内核的现场报告（cohost: fault #）一次就有两千多字
    for (String l : s.split("\n")) if (KEY_LINE.matcher(l).find()) keyLines.append(l).append('\n');
  }

  private static String tail(CharSequence s, int n) {
    return s.length() <= n ? s.toString() : s.subSequence(s.length() - n, s.length()).toString();
  }

  /** 复制 / 分享用的日志：日志太长时，前面先放关键行和开机前段，再放最后的部分。 */
  public synchronized String exportLog() {
    if (vm != null) appendGfxLog();
    String head = bootHead.substring(0, Math.min(200, bootHead.length()));
    String body;
    if (bootHead.length() == 0 || (log.length() <= 100_000 && log.indexOf(head) == 0)) body = tail(log, 100_000);
    else body = "==关键行==\n" + keyLines + "==开机前段==\n" + bootHead + "\n==最后部分==\n" + tail(log, 80_000);
    return body + "\n" + deviceLine();
  }

  public String deviceLine() {
    return "App 版本 " + version() + "，Android " + Build.VERSION.RELEASE + "（API " + Build.VERSION.SDK_INT + "），"
        + Build.MANUFACTURER + " " + Build.MODEL + "，" + Build.HARDWARE;
  }

  public String version() {
    try {
      return ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionName;
    } catch (Exception e) {
      return "?";
    }
  }

  private synchronized void clearLog() {
    lines.clear();
    errLines.clear();
    log.setLength(0);
    bootHead.setLength(0);
    keyLines.setLength(0);
    rev++;
  }

  private synchronized void openLogFile(VmConfig c) {
    closeLogFile();
    try {
      logFile = new OutputStreamWriter(new FileOutputStream(new File(c.logs(), "last.log")), StandardCharsets.UTF_8);
    } catch (Exception ignored) {
      logFile = null;
    }
  }

  private synchronized void writeLog(String l) {
    if (logFile == null) return;
    try {
      logFile.write(mask.hide(l));
      logFile.write('\n');
    } catch (Exception ignored) {
    }
  }

  private synchronized void closeLogFile() {
    try {
      if (logFile != null) logFile.close();
    } catch (Exception ignored) {
    }
    logFile = null;
  }

  /** 开机失败：把这次的完整日志留一份（logs/fail-时间-s步骤.log），最多留 10 份 */
  private String saveFailedLog(VmConfig c) {
    File last = new File(c.logs(), "last.log");
    if (!last.exists()) return null;
    String name = "fail-" + new java.text.SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new java.util.Date())
        + "-s" + stage + ".log";
    try (InputStream in = new java.io.FileInputStream(last); OutputStream os = new FileOutputStream(new File(c.logs(), name))) {
      byte[] buf = new byte[1 << 16];
      int n;
      while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
      // 崩在哪儿控制台里没有：一起存，不然下一次开机就换掉了
      Tombstones.Record r = crashRecord(c);
      os.write(("\n" + deviceLine() + "\n" + (r == null ? "" : maskOf(c).hide(r.section(Tombstones.BUDGET, false)))).getBytes(StandardCharsets.UTF_8));
    } catch (IOException e) {
      return null;
    }
    BootDoctor.Memory m = recovery(c);
    File[] fs = c.logs().listFiles((d, n) -> n.startsWith("fail-") && !n.equals(name) && (m == null || !n.equals(m.log)));  // 第一次没开成的那份留着
    if (fs != null && fs.length > 9) {
      Arrays.sort(fs, (a, b) -> a.getName().compareTo(b.getName()));
      for (int i = 0; i < fs.length - 9; i++) fs[i].delete();
    }
    return name;
  }

  /** 没开成：留一份日志；这一路第一次没成的，记下是哪份（d = 这次开机用的那个，可能是 null） */
  private void keepFailedLog(VmConfig c, BootDoctor d) {
    String name = saveFailedLog(c);
    if (name == null || d == null || d.measured || !d.log.isEmpty() || d.steps.isEmpty()) return;
    d.log = name;
    BootDoctor.Memory m = recovery(c);
    if (m == null || !m.log.isEmpty() || !m.steps.equals(d.steps)) return;  // 不是这一路记的（被手机杀掉的那种不改记录）：别把它的那份换掉
    m.log = name;
    try {
      m.save(recoveryFile(c));
    } catch (IOException ignored) {
      // 只是少一行提示，日志在
    }
  }

  private synchronized void flushLogFile() {
    try {
      if (logFile != null) logFile.flush();
    } catch (Exception ignored) {
    }
  }

  // ---- 诊断摘要（LogDigest）：一次复制就能发的短日志 ----

  /** 做摘要 / 存成文件时，日志文件只看最后这么多 */
  public static final long DIGEST_TAIL_BYTES = 40L << 20;
  private static final int MAX_BOOT_DIGESTS = 10;
  /** 现场段（LogDigest.Scene）：控制台里收进缓冲、不写 last.log，摘要里按 LogDigest.SCENE_BUDGET 放最前面 */
  private final LogDigest.Scene scene = new LogDigest.Scene();
  private volatile String sceneVm;
  /** 每次开始 / 结束 / 作废一次手动抓取就加一（看门狗靠它认出自己等的那次已经过去了）；几个线程都会改，所以用原子的 */
  private final AtomicInteger sceneSeq = new AtomicInteger();
  private static final String SCENE_ASSET = "vmscene.sh";
  /** 画面流畅度（LogDigest.Smooth）：脚本 vmsmooth.sh 的输出，加上 App 补的渲染器统计和手机侧探针 */
  private final LogDigest.Smooth smooth = new LogDigest.Smooth();
  private volatile String smoothVm;
  /** GPU 直通探路（LogDigest.Gpu）：最近一次的 G0 行；digestNow 里放进摘要（不属于哪台虚拟机） */
  private final LogDigest.Gpu gpu = new LogDigest.Gpu();
  private volatile boolean gpuLoaded;
  /** GPU 直通 G0C（LogDigest.GpuC）：最近一次的 G0 行；digestNow 里放在 GPU 直通探路后面（G0C 自己的文件，不和 G0A / G0B 混） */
  private final LogDigest.GpuC gpuc = new LogDigest.GpuC();
  private volatile boolean gpucLoaded;
  /** gpuc 里现在放的原始文本（G0C 全量，可能已经并进了 QTI 单项的行）；QTI 单项跑完要在它上面换 qti.* 行 */
  private volatile String gpucRaw = "";
  /** 这次开机（或刚停的那次）的原生崩溃和设置（{@link Tombstones}）；不属于 crashVm 的那几台从它们自己的文件里读 */
  private volatile Tombstones.Record crashes;
  private volatile String crashVm;
  /** 换 crashes、crashBoot、crashDue 时拿着它；crashBoot 每次开机加 1，取到的东西只存进它自己那次开机 */
  private final Object crashSync = new Object();
  private int crashBoot;
  /** 排好的下一次自动去取的时间（elapsedRealtime），0 = 没排 */
  private long crashDue;
  /** 同时只取一次；拿不到就用现有的 */
  private final ReentrantLock crashLock = new ReentrantLock();
  /** 这次开机因为控制台里的崩溃字样自动取过几次 */
  private final AtomicInteger crashAuto = new AtomicInteger();
  private static final int CRASH_AUTO_MAX = 10;
  /** 这次开机的加速（没开是 null）和图形方式后面的说明，崩溃记录里用 */
  private volatile String bootAccel, bootGpuNote;
  /** 这次开机带的、会影响滑动的设置（{@link SlideTest#bootSet}），滑动测试拿来和上次比 */
  volatile String bootSlide = "";
  private volatile boolean bootLean;
  private final Object digestLock = new Object();
  /** 性能探针在摘要里最多占多少字：结论约一千字，其余是原始数字；放不下的在它自己那一页复制 */
  private static final int KPERF_BUDGET = 6000;
  /** 「和真机对比」：一项一行，约二十行 */
  private static final int GAP_BUDGET = 2500;
  /** 开机后存的那份摘要和它属于哪个虚拟机进程（digestLock 保护）：晚一点那次要换掉早的那份 */
  private File lastDigest;
  private Process lastDigestOwner;

  /** 「系统文件直接映射」的仓库 */
  final DirectMap direct;

  /** 正在跑（或刚跑过）的那台的诊断摘要。要读日志文件，别在界面线程调。 */
  public String digestNow() {
    return digestNow(current);
  }

  /** 这台最近一次开机的诊断摘要：读 logs/last.log（正在跑就先把缓冲写进去）；没有文件就用内存里的行。别在界面线程调。 */
  public String digestNow(VmConfig c) {
    VmConfig cur = current;
    boolean mine = c != null && cur != null && cur.id.equals(c.id);
    crashCollect(c, 8_000);
    if (mine) flushLogFile();
    // 这里写「内核用户态」（seccomp / cohost=…），不写「安全模式」：那是运行模式的名字，两个说法放一起容易看混
    String dev = deviceLine() + (c != null ? "，虚拟机 " + c.id : "")
        + (c != null && bootModeLabel != null && c.id.equals(bootModeVm) ? "，" + RunMode.userModeHeader(bootTag) : "");
    // 现场（自动诊断 + 「Settings 复现并抓崩溃」收到的）放最前面；没抓过就不放
    // 画面流畅度（「测流畅度」收到的）接在现场后面；没测过就不放。有流畅度这一段时现场只留头几段，总长才放得下
    String sm = c != null && c.id.equals(smoothVm) ? smooth.section(LogDigest.SMOOTH_BUDGET) : null;
    String sc = c != null && c.id.equals(sceneVm) ? scene.section(sm != null ? LogDigest.SCENE_BUDGET_WITH_SMOOTH : LogDigest.SCENE_BUDGET) : null;
    SelfCheck.Report cr = c != null ? selfCheckReport(c) : null;
    String ck = cr != null ? cr.section() : null;
    // 原生崩溃放最前面，这次开机的刷新率、直通、加速设置就写在它里面
    Tombstones.Record tr = crashRecord(c);
    String cs = tr != null ? tr.section(sm != null ? Tombstones.BUDGET_WITH_SMOOTH : Tombstones.BUDGET, isRunning(c)) : "";
    BootDoctor.Memory rm = c != null ? BootDoctor.Memory.load(recoveryFile(c)) : null;
    if (rm != null) cs = rm.section(mine && trying()) + cs;
    if (c != null) cs = kernRecord(c).section(kernHave()) + cs;
    AppExit gone = c != null ? AppExit.load(exitFile(c)) : null;
    cs = AppExit.section(gone, AppExit.recent(ctx, store.prefs())) + cs;
    if (c != null) cs = romLog.why(c) + cs;
    RomAdapt ad = c != null ? adaptOf(c) : null;
    if (ad != null && !ad.line().isEmpty()) cs = "==自己试==\n" + ad.line() + "\n" + cs;
    if (c != null) cs = crashSection(c) + cs;
    // 同址逐项测试（它有自己的日志，不在 last.log 里）和同址保护的说明；别的段多时逐项测试少放一点
    CohostCheck.Report cor = c != null ? cohostCheckReport(c) : null;
    CohostGuard.Note gn = guardNote();
    String co = (gn != null ? gn.section() : "")
        + (cor != null ? cor.section(LogDigest.MAX_CHARS - 8000 - cs.length() - (sc != null ? sc.length() : 0) - (sm != null ? sm.length() : 0) - (ck != null ? ck.length() : 0)) : "");
    KernelCheck.Report kr = c != null ? kernelCheckReport(c) : null;
    if (kr != null && !kr.running) co += kr.section();
    DiskCheck.Report dr = c != null ? diskCheckReport(c) : null;
    if (dr != null && !dr.running) co += dr.section();
    if (!gap.busy) co += gap.section(GAP_BUDGET);
    if (!kperf.busy) co += kperf.section(KPERF_BUDGET);
    if (c != null) co = selinuxSection(c) + AppCompile.section(this, c) + co;
    String ds = mine ? direct.section(vm != null ? vmPid : 0) : "";
    String gs = gpuPassSection(c, LogDigest.MAX_CHARS - 9000 - ds.length() - cs.length() - co.length() - (sc != null ? sc.length() : 0) - (sm != null ? sm.length() : 0) - (ck != null ? ck.length() : 0));
    if (gs != null) co = gs + co;
    co = ds + co;
    if (mine && c.id.equals(refreshVm)) co = RefreshRate.digest(refresh.view(vm != null)) + sf.section() + VmGfx.presentSection() + co;
    co = cs + co;
    String gp = gpuSection(LogDigest.GPU_BUDGET);
    String gc = gpuCSection(LogDigest.GPU_C_BUDGET);
    {
      // 可选段合起来不能把基础摘要（至少 8000 字）挤掉：现场 + 流畅度之外剩下的字数分给两个 GPU 段
      int[] bud = LogDigest.gpuBudgets((sc != null ? sc.length() : 0) + (ck != null ? ck.length() : 0) + co.length(), sm != null ? sm.length() : 0, gp != null ? gp.length() : 0, gc != null ? gc.length() : 0);
      if (gc != null && bud[1] < LogDigest.GPU_C_BUDGET) gc = gpuCSection(bud[1]);
      if (gp != null && bud[0] < LogDigest.GPU_BUDGET) gp = gpuSection(bud[0]);
    }
    // 后面要插的几段先写好，按真的长度给基础摘要留地方。宿主状态带不带进程扫描要看摘要里有没有「开机慢在哪」，先按带的算
    String wt = (mine ? videoSection() : "") + windowTimeline(mine ? ctxRelief.summary() : "");
    String snd = mine ? VmSound.section(ctx) + cam.section(c.camera, VmGfx.camStats()) + vib.section() : "";
    String hw = HostWatch.section(mine);
    String m0 = PerfCompare.section(loadRec("seccomp"), loadRec("cohost"), loadRec("partial"), loadRec("host"), System.currentTimeMillis());
    int reserve = 100 + wt.length() + snd.length() + (hw != null ? hw.length() : 0) + (m0 != null ? m0.length() : 0) + co.length() + (ck != null ? ck.length() : 0) + (sc != null ? sc.length() : 0) + (sm != null ? sm.length() : 0) + (gp != null ? gp.length() : 0) + (gc != null ? gc.length() : 0);
    File last = c != null ? new File(c.logs(), "last.log") : null;
    // 开机慢的话摘要里有「开机慢在哪」，宿主进程的扫描放那里。HostWatch 里的是正在跑 / 刚跑过的那台的，别台的从它自己的日志里读
    List<String> scans = mine ? HostWatch.procScans() : null;
    int scanTotal = mine ? HostWatch.scanTotal() : 0;
    String d = last != null && last.length() > 0 ? LogDigest.digest(last, DIGEST_TAIL_BYTES, dev, ERR_LINE, reserve, scans, scanTotal)
        : LogDigest.digest(mine ? lines() : new ArrayList<String>(), dev, ERR_LINE, reserve, scans, scanTotal);
    boolean slow = d.contains(LogDigest.SLOW_TITLE);
    if (mine && slow) hw = HostWatch.section(false);
    String mid = wt + snd + (hw != null ? hw : "") + (m0 != null ? m0 : "");
    if (!mid.isEmpty()) {
      int at = d.indexOf("==里程碑==");
      d = at < 0 ? d + "\n" + mid : d.substring(0, at) + mid + d.substring(at);
    }
    d = LogDigest.insertTop(d, co);
    d = LogDigest.insertTop(d, ck);
    d = LogDigest.insertTop(d, sc);
    d = LogDigest.insertTop(d, sm);  // 都插在「启动信息」前面，后插的在后面：现场 → 画面流畅度 → GPU 直通探路 → G0C → 启动信息
    d = LogDigest.insertTop(d, gp);
    d = LogDigest.insertTop(d, gc);  // 现场 → 画面流畅度 → GPU 直通探路 → GPU 直通 G0C → 启动信息
    d = LogDigest.front(d);
    d = LogDigest.headline(d, gone != null && !gone.old ? gone.headline() : failCause(c, mine, rm));
    return maskOf(c).hide(LogDigest.fit(d));
  }

  /** 没到桌面的原因，给摘要第一行；这次好好的就是空串 */
  private String failCause(VmConfig c, boolean mine, BootDoctor.Memory rm) {
    BootVerdict v = verdict;
    if (mine && vm != null) {
      if (booted()) return "";
      if (v != null && (v.looping() || v.stuck())) return "这次开不到桌面：" + v.cause();
    } else if (mine && level == ERR) return status;
    return rm == null || !rm.key.equals(recoveryKey(c)) ? "" : rm.headline();
  }

  /**
   * 摘要里「里程碑」前面的「画面窗口」（没有就是空串）：渲染器日志里的窗口接上/断开，带「虚拟机连上渲染器后第几秒」。
   * 开机被卡住和窗口有没有接上有关，没有这段就没法对照。
   */
  private String windowTimeline(String ctxHead) {
    try {
      File f = new File(ctx.getFilesDir(), "vmgfx.log");
      if (!f.isFile() || f.length() == 0) return "";
      ArrayList<String> keep = new ArrayList<>(), ctxs = new ArrayList<>(), shaders = new ArrayList<>();
      try (BufferedReader r = new BufferedReader(new InputStreamReader(new java.io.FileInputStream(f), StandardCharsets.UTF_8))) {
        String l;
        while ((l = r.readLine()) != null) {
          l = gfxText(l);
          if (l.startsWith("图形上下文：")) ctxs.add(l);
          if (l.startsWith("着色器")) shaders.add(l);
          if (l.startsWith("虚拟机已连接")) shaders.clear();  // 又一台：只要最近这一台的
          if (l.contains("显示窗口") || l.contains("虚拟机已连接") || l.contains("bootcomplete")) keep.add(l);
        }
      }
      keep = realWindows(keep, VmGfx.borrowedSizes());
      String cs = gfxContexts(ctxHead, ctxs) + shaderLines(shaders, VmGfx.shaderStats());
      if (keep.isEmpty()) return cs;
      StringBuilder sb = new StringBuilder(cs).append("==画面窗口==\n（虚拟机连上渲染器大约在开机的第 5 秒；没有「连上后」字样说明那时还没连）\n");
      int from = Math.max(0, keep.size() - 40);
      if (from > 0) sb.append("（前面 ").append(from).append(" 行没放）\n");
      for (int i = from; i < keep.size(); i++) sb.append(keep.get(i)).append('\n');
      return sb.toString();
    } catch (Exception | OutOfMemoryError e) {
      return "";
    }
  }

  /** 渲染器日志的一行去掉开头的时刻和「vmgfx: 」 */
  static String gfxText(String l) {
    if (l.length() > 13 && l.charAt(2) == ':' && l.charAt(5) == ':' && l.charAt(8) == '.' && l.charAt(12) == ' ') l = l.substring(13);
    return l.startsWith("vmgfx: ") ? l.substring(7) : l;
  }

  /** 手机建不出图形上下文、切不过去的记录（vmgfx.cpp 的 ctxEvent 写的）：应用的画图线程崩了时对照时间。head：{@link CtxRelief#summary}。都没有就是空串，多了留头 4 行和最后 8 行 */
  static String gfxContexts(String head, java.util.List<String> lines) {
    if (lines.isEmpty() && head.isEmpty()) return "";
    StringBuilder sb = new StringBuilder("==图形上下文==\n").append(head).append("（手机的图形驱动没答应的那几次，和个数每多 32 个时的底；「第几个用图形的进程」按连上渲染器的先后数）\n");
    int n = lines.size();
    for (int i = 0; i < n; i++) {
      if (n > 12 && i == 4) {
        sb.append("（中间 ").append(n - 12).append(" 行没放）\n");
        i = n - 8;
      }
      sb.append(lines.get(i)).append('\n');
    }
    return sb.toString();
  }

  /** 手机驱动编着色器的账：live = 渲染器现在的数，没有就用日志里最近一台的（关机时写的）。没有就是空串 */
  static String shaderLines(java.util.List<String> logged, String live) {
    String s = live.isEmpty() ? String.join("\n", logged) : live;
    return s.isEmpty() ? "" : "==着色器==\n（手机的图形驱动编的，时间算到驱动答出成没成为止；存下的二进制读不回来，应用每次冷启动都要重编）\n" + s + "\n";
  }

  /** 去掉首页小图借窗口的那几行（接上、断开各一行，20 秒一次，会把开机那段挤掉）；borrowed = 借过的「宽x高」 */
  static ArrayList<String> realWindows(java.util.List<String> lines, java.util.Set<String> borrowed) {
    ArrayList<String> out = new ArrayList<>();
    boolean still = false;  // 现在接着的是小图
    for (String l : lines) {
      int i = l.indexOf("显示窗口 "), j = i < 0 ? -1 : l.indexOf('（', i);
      if (j > 0) {
        still = borrowed.contains(l.substring(i + 5, j));
        if (still) continue;
      } else if (still && l.contains("显示窗口已断开")) {
        still = false;
        continue;
      }
      out.add(l);
    }
    return out;
  }

  /** 把这台的完整日志（最后约 40MB）写到 out：给「存成文件」用，摘要由调用的人先写。别在界面线程调。 */
  public void writeFullLog(VmConfig c, OutputStream to) throws IOException {
    OutputStream out = maskOf(c).stream(to);  // 旧版 App 存下的、虚拟机自己写的文件，都没打过码
    VmConfig cur = current;
    boolean mine = c != null && cur != null && cur.id.equals(c.id);
    if (mine) flushLogFile();
    File last = c != null ? new File(c.logs(), "last.log") : null;
    if (last != null && last.length() > 0) {
      long len = last.length(), from = Math.max(0, len - DIGEST_TAIL_BYTES);
      if (from > 0) out.write(("（日志共 " + VmStore.sizeText(len) + "，这里是最后 " + VmStore.sizeText(len - from) + "）\n").getBytes(StandardCharsets.UTF_8));
      try (InputStream in = new java.io.FileInputStream(last)) {
        long skip = from;
        while (skip > 0) {
          long k = in.skip(skip);
          if (k <= 0) break;
          skip -= k;
        }
        byte[] buf = new byte[1 << 16];
        long left = len - from;
        int n;
        while (left > 0 && (n = in.read(buf, 0, (int) Math.min(buf.length, left))) > 0) {
          out.write(buf, 0, n);
          left -= n;
        }
      }
    } else if (mine) {
      for (String l : lines()) out.write((l + "\n").getBytes(StandardCharsets.UTF_8));
    }
    if (c != null) WifiDrops.write(new File(c.logs(), WifiDrops.FILE), out);
    if (c != null) romLog.write(c, out);
    File gfx = new File(ctx.getFilesDir(), "vmgfx.log");
    if (mine && gfx.length() > 0) {
      try (RandomAccessFile r = new RandomAccessFile(gfx, "r")) {
        long len = r.length(), from = Math.max(0, len - 20_000);
        byte[] b = new byte[(int) (len - from)];
        r.seek(from);
        r.readFully(b);
        out.write("\n—— 图形渲染器日志 ——\n".getBytes(StandardCharsets.UTF_8));
        out.write(b);
      } catch (Exception ignored) {
      }
    }
    out.flush();
  }

  /** 开机结束（开完了，或者虚拟机自己退出了）：存一份诊断摘要到 logs/boot-时间.txt，最多留 10 份。在后台线程调。 */
  private void saveBootDigest(VmConfig c) {
    saveBootDigest(c, null, false);
  }

  // ---- 原生崩溃（Tombstones）----

  private static File crashFile(VmConfig c) {
    return new File(c.logs(), Tombstones.FILE);
  }

  /** 新的一次开机：先记下这次的设置（没来得及取就停了，摘要里也有）。是重启的话，重启前崩过的带过来 */
  private void crashBoot(VmConfig c) {
    String set = crashSettings(c);
    synchronized (crashSync) {
      crashBoot++;
      crashDue = 0;
      crashAuto.set(0);
      Tombstones.Record old = c.id.equals(crashVm) ? crashes : null;
      crashVm = c.id;
      crashes = old != null ? old.next(set) : new Tombstones.Record(0, set, null, null);
      crashSave(c);
    }
  }

  private interface CrashChange {
    Tombstones.Record apply(Tombstones.Record now);
  }

  /** 换一份新的，存盘。boot 那次开机已经过去了就算了 */
  private void crashPut(VmConfig c, int boot, CrashChange change) {
    synchronized (crashSync) {
      Tombstones.Record r = crashes;
      if (boot != crashBoot || r == null || !c.id.equals(crashVm)) return;
      crashes = change.apply(r);
      if (crashes != r) crashSave(c);
    }
  }

  private void crashSave(VmConfig c) {
    try {
      crashes.save(crashFile(c));
    } catch (IOException ignored) {
      // 手机空间满了：内存里还有
    }
  }

  /** 崩溃旁边放这次开机实际用的设置（不是现在选着的） */
  private String crashSettings(VmConfig c) {
    StringBuilder b = new StringBuilder("运行模式：" + bootModeLabel + "\n图形方式：" + (gpuNow ? "GPU 直通" : "兼容图形") + (bootGpuNote == null ? "" : bootGpuNote)
        + "\n同址加速：" + (bootAccel == null ? "都没开" : bootAccel) + "\n");
    String dn = direct.bootNote();
    if (dn != null) b.append(dn).append('\n');
    if (c.id.equals(refreshVm)) b.append("屏幕刷新率：").append(RefreshRate.digest(refresh.view(vm != null)).split("\n")[1]).append('\n');
    return b.toString();
  }

  /** 现在不能去虚拟机里取崩溃记录的原因；null = 可以。没开完机也能取（zygote 起来以后），开机时的崩溃才最要紧 */
  private String crashBusy() {
    if (vm == null) return "虚拟机没在运行";
    if (booted()) return guestBusy();
    return stopping || shuttingDown ? "虚拟机正在关机" : stage < ZYGOTE_STAGE ? "还没开到能查的那一步" : null;
  }

  /** 取一次，存起来。阻塞（一般不到一秒，最多 timeoutMs）；取不成记下原因，原来取到的留着 */
  private void crashCollect(VmConfig c, long timeoutMs) {
    if (c == null || vm == null || !c.id.equals(crashVm) || !isRunning(c)) return;
    final int boot;
    final Tombstones.Found had;
    synchronized (crashSync) {
      boot = crashBoot;
      had = crashes != null ? crashes.found : null;
    }
    String busy = crashBusy();
    if (busy == null) {
      try {
        crashRun(c, timeoutMs, null);
        return;
      } catch (IOException e) {
        busy = e.getMessage();
      }
    }
    final String why = busy;
    crashPut(c, boot, r -> r.failed(why, had));
  }

  /** 在虚拟机里跑脚本，结果存起来 */
  private Tombstones.Found crashRun(VmConfig c, long timeoutMs, GuestShell.Tick tick) throws IOException {
    boolean mine = false;
    try {
      mine = crashLock.tryLock(timeoutMs, TimeUnit.MILLISECONDS);
      if (!mine) throw new IOException("上一次还没查完");
      final int boot;
      synchronized (crashSync) {
        boot = crashBoot;
      }
      final Tombstones.Found f;
      try (GuestShell.Task t = guest.open()) {
        GuestShell.Res r = t.exec(Tombstones.script(), timeoutMs, tick);
        f = Tombstones.parse(r.outText());
      }
      String set = crashSettings(c);
      crashPut(c, boot, r -> r.got(System.currentTimeMillis(), set, f));
      BootVerdict v = verdict;
      synchronized (crashSync) {
        if (boot != crashBoot || v == null) return f;
      }
      if (stage < DONE) {
        v.crashes(f);
        loopSay(c, v);
      } else {
        GpuGuard gg = gpuGuard;
        if (gg != null) gpuSeen(c, gg, gg.crashes(f, bootedAfter));
      }
      return f;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new GuestShell.Cancelled();
    } finally {
      if (mine) crashLock.unlock();
    }
  }

  /**
   * 控制台里看到有进程崩了：等墓碑写完去取一次，不等用户来复制（那时虚拟机可能已经停了）。正忙就晚点再来；
   * 已经排了更早的就不再排，排的是更晚的（忙的时候那种）就提前。
   */
  private void crashSoon(VmConfig c, long delayMs) {
    final int boot;
    final long due = SystemClock.elapsedRealtime() + delayMs;
    synchronized (crashSync) {
      if (crashAuto.get() >= CRASH_AUTO_MAX || crashDue != 0 && crashDue <= due) return;
      crashDue = due;
      boot = crashBoot;
    }
    ui.postDelayed(() -> {
      synchronized (crashSync) {
        if (boot != crashBoot || crashDue != due) return;  // 又开了一次机，或者改到别的时间了
        crashDue = 0;
      }
      if (vm == null) return;
      if (crashBusy() != null) {
        crashSoon(c, 30_000);
        return;
      }
      crashAuto.incrementAndGet();
      new Thread(() -> crashCollect(c, 30_000), "crash-look").start();
    }, delayMs);
  }

  /**
   * 关机、重启前最后取一次：脚本那一行先敲进控制台（在后台跑，不拖慢关机），紧接着就发关机（重启）命令 off。
   * 返回 false = 没有取，off 要调用的人自己发。
   */
  private boolean crashLast(VmConfig c, String off) {
    if (c == null || !booted() || !c.id.equals(crashVm) || sceneBusy || smoothBusy || perfBusy || ksuBusy || crashLock.isLocked()) return false;
    new Thread(() -> {
      boolean[] sent = new boolean[1];
      try {
        crashRun(c, 8_000, () -> {
          if (!sent[0]) send(off);
          sent[0] = true;
        });
      } catch (IOException | RuntimeException ignored) {
        // 关机比它快：用上一次取到的
      } finally {
        if (!sent[0]) send(off);
      }
    }, "crash-last").start();
    return true;
  }

  private Tombstones.Record crashRecord(VmConfig c) {
    if (c == null) return null;
    Tombstones.Record r = crashes;
    return r != null && c.id.equals(crashVm) ? r : Tombstones.Record.load(crashFile(c));
  }

  /** 分享日志时放在最前面的一段：先去取一次新的。没有记录是空串。别在界面线程调 */
  public String crashText(VmConfig c) {
    crashCollect(c, 8_000);
    Tombstones.Record r = crashRecord(c);
    return r == null ? "" : maskOf(c).hide(r.section(Tombstones.BUDGET, isRunning(c))) + "\n";
  }

  /**
   * replace = true（开机后约 100 秒那次，这时第二次自动诊断的「现场」收完了）：把同一台虚拟机（owner）早先存的那份换掉，历史里不留两份差不多的。
   * 最早那份（开机后 20 秒）留着当兜底：虚拟机在 100 秒之前就退出，还是有一份。
   */
  private void saveBootDigest(VmConfig c, Process owner, boolean replace) {
    synchronized (digestLock) {
      try {
        String text = digestNow(c);
        String name = "boot-" + new java.text.SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new java.util.Date()) + ".txt";
        File out = new File(c.logs(), name);
        try (OutputStream os = new FileOutputStream(out)) {
          os.write(text.getBytes(StandardCharsets.UTF_8));
        }
        File prev = lastDigest;
        if (replace && owner != null && prev != null && lastDigestOwner == owner && !prev.equals(out)) prev.delete();
        lastDigest = out;
        lastDigestOwner = owner;
        File[] fs = c.logs().listFiles((d, n) -> n.startsWith("boot-") && n.endsWith(".txt"));
        if (fs != null && fs.length > MAX_BOOT_DIGESTS) {
          Arrays.sort(fs, (a, b) -> a.getName().compareTo(b.getName()));
          for (int i = 0; i < fs.length - MAX_BOOT_DIGESTS; i++) fs[i].delete();
        }
      } catch (Exception | OutOfMemoryError ignored) {
      }
    }
    changed();
  }

  /** 自动存的开机摘要，新的在前 */
  public static List<File> bootDigests(VmConfig c) {
    File[] fs = c.logs().listFiles((d, n) -> n.startsWith("boot-") && n.endsWith(".txt"));
    List<File> out = new ArrayList<>();
    if (fs != null) out.addAll(Arrays.asList(fs));
    java.util.Collections.sort(out, (a, b) -> b.getName().compareTo(a.getName()));
    return out;
  }

  /** 失败记录，新的在前 */
  public static List<File> failedLogs(VmConfig c) {
    File[] fs = c.logs().listFiles((d, n) -> n.startsWith("fail-"));
    List<File> out = new ArrayList<>();
    if (fs != null) out.addAll(Arrays.asList(fs));
    out.sort((a, b) -> b.getName().compareTo(a.getName()));
    return out;
  }

  /** 渲染器自己的日志（文件）附在控制台日志后面，分享日志时一起带上。 */
  private void appendGfxLog() {
    File f = new File(ctx.getFilesDir(), "vmgfx.log");
    if (!f.exists() || f.length() == 0) return;
    try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
      long len = r.length(), from = Math.max(0, len - 20_000);
      byte[] b = new byte[(int) (len - from)];
      r.seek(from);
      r.readFully(b);
      synchronized (this) {
        log.append("—— 图形渲染器日志 ——\n").append(new String(b, StandardCharsets.UTF_8)).append('\n');
      }
    } catch (Exception ignored) {
    }
  }

  // ---- 下载系统 ----

  /** 下载 + 拆包要多少空间（已经下好的那部分不用再算）：下载包 0.7 GB，拆完 1.5 GB，留点余量 */
  static long imageNeed(long have) {
    return Math.max(2L << 30, (3L << 30) - have);
  }

  /** 空间不够返回原因，够返回 null */
  static String imageSpace(long free, long have) {
    long need = imageNeed(have);
    return free >= need ? null : String.format(Locale.ROOT, "手机剩余空间 %.1f GB，下载和拆包还要约 %.1f GB", free / 1e9, need / 1e9);
  }

  public long imageFree() {
    return new android.os.StatFs(ctx.getFilesDir().getPath()).getAvailableBytes();
  }

  /** 下载（或重新下载）系统镜像。旧的留着照常能用，新的全好了才换上（见 {@link AndroidImage}） */
  public void install() {
    if (downloading || dlCancelling) return;
    if (store.image.pending()) {  // 已经下好，只差换上
      swapImage();
      if (dlError == null) dlOkSeq++;
      return;
    }
    String why = diskCheckBusy ? DiskCheck.TITLE + "，等它做完" : gsi.active ? "正在下载「" + gsi.name() + "」，等它下完或者先暂停它" : imageSpace(imageFree(), store.image.downloaded());
    if (why != null) {
      dlError = why;
      changed();
      return;
    }
    downloading = true;
    AndroidImage.pause = false;
    dlError = null;
    dlNote = null;
    dlWhat = "下载";
    dlDone = store.image.downloaded();
    dlTotal = store.image.zipSize;
    dlStartBytes = dlDone;
    dlStartedAt = SystemClock.elapsedRealtime();
    changed();
    VmService.update(ctx);
    post("开始下载：" + AndroidImage.URL);
    new Thread(() -> {
      String end = null;
      android.os.PowerManager.WakeLock wl = workLock(2 * 3600_000L);
      try {
        store.image.install((what, done, total) -> {
          dlNote = null;
          dlWhat = what;
          dlDone = done;
          dlTotal = total;
          changed();
          VmService.progress(ctx);
        }, dlEnv);
      } catch (Throwable e) {
        end = FriendlyError.of(e);
        post("下载没做完：" + end);
      }
      String err = end;
      // 换上镜像和「开机」都在界面线程，不会撞在一起
      ui.post(() -> {
        dlError = err;
        dlNote = null;
        dlWhat = "下载";  // 停在校验 / 拆包时，显示的还是下载包下了多少
        dlDone = store.image.downloaded();
        dlTotal = store.image.zipSize;
        downloading = false;
        if (err == null) {
          post("系统下载完成");
          dlOkSeq++;
          swapImage();
          VmService.notifyDone(ctx, "系统下好了", store.image.pending() ? "虚拟机关机后换上新的" : "点这里回到灵卓");
        }
        unlock(wl);
        VmService.update(ctx);
        changed();
      });
    }, "download").start();
  }

  private final DownloadRetry.Env dlEnv = new DownloadRetry.Env() {
    @Override
    public boolean stopped() {
      return AndroidImage.pause;
    }

    @Override
    public long have() {
      return store.image.downloaded();
    }

    @Override
    public void broke(String why, int secs) {
      post("下载断了：" + why + "，" + secs + " 秒后重试");
    }

    @Override
    public void waiting(String why, int secs, int tryNo) {
      dlNote = secs > 0 ? why + "，" + secs + " 秒后自动重试（第 " + tryNo + " 次）" : "正在重新连接……";
      // 速度从接上那一刻重新算，等的时间不算进去
      dlStartBytes = have();
      dlStartedAt = SystemClock.elapsedRealtime();
      changed();
    }

    @Override
    public void sleepSecond() throws InterruptedException {
      Thread.sleep(1000);
    }
  };

  /** 把下好的新镜像换上；有虚拟机开着就等它关机（那时再调一次）。界面线程调 */
  private void swapImage() {
    if (!store.image.pending()) return;
    if (vm != null || busy && !retrying()) {  // 两次开机之间没人用着镜像
      toast("新的系统镜像下好了，虚拟机关机后换上");
      return;
    }
    direct.cancel();
    try {
      store.image.commit();
      dlError = null;
      dlDone = 0;
      post("系统镜像换好了");
      direct.swapped(store.image.dir);
      new Thread(store.image::dropOld, "image-old").start();
    } catch (IOException e) {
      dlError = e.getMessage();
      post("系统镜像没换上：" + e.getMessage());
    }
    changed();
  }

  /** 现在能不能暂停：校验和拆包只有一两分钟，停了还得从头来 */
  public boolean canPause() {
    return downloading && "下载".equals(dlWhat);
  }

  public void pauseDownload() {
    if (canPause()) store.image.stop();
  }

  /** 取消：下了一半的删掉（正在用的旧镜像不动），状态回到「没下载过」 */
  public void cancelDownload() {
    if (dlCancelling) return;
    dlCancelling = true;
    store.image.stop();
    new Thread(() -> {
      while (downloading) SystemClock.sleep(50);
      store.image.discardPartial();
      ui.post(() -> {
        dlDone = 0;
        dlError = null;
        dlNote = null;
        dlCancelling = false;
        changed();
      });
    }, "download-cancel").start();
  }

  // ---- 导入系统镜像（GSI） ----

  /** 导入成另一个系统（以前导入的都留着）；成功后在界面线程回调新系统的编号 */
  public interface Imported {
    void done(String id);
  }

  private java.io.FileInputStream openForSeek(Uri uri) {
    try {
      android.os.ParcelFileDescriptor pfd = ctx.getContentResolver().openFileDescriptor(uri, "r");
      return pfd == null ? null : new android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd);
    } catch (Exception e) {
      return null;
    }
  }

  public void importSystem(Uri uri, Imported done) {
    if (gpuBusy || GpuProbe.busy()) {  // 导入是大块读写 + 大内存，GPU 探路的看门狗 / 计时会被它拖乱
      toast("GPU 探路在跑，等它做完再导入");
      return;
    }
    if (gsi.active) {  // 都要占好几 GB，空间是各算各的
      toast("正在下载「" + gsi.name() + "」，等它做完或者先暂停它");
      return;
    }
    String name = displayName(uri);
    long size = -1;
    try (android.database.Cursor c = ctx.getContentResolver().query(uri,
        new String[] {android.provider.OpenableColumns.SIZE}, null, null, null)) {
      if (c != null && c.moveToFirst() && !c.isNull(0)) size = c.getLong(0);
    } catch (Exception ignored) {
    }
    sysError = null;
    if (ctx.getFilesDir().getUsableSpace() < (4L << 30)) {
      sysError = "手机剩余空间不到 4 GB，导入不了";
      toast(sysError);
      changed();
      return;
    }
    importingSys = true;
    sysWhat = "导入 " + name;
    sysDone = 0;
    sysAll = size;
    changed();
    VmService.update(ctx);
    long total = size;
    SystemImport slot = store.newGsiSlot();
    sysSlot = slot;
    new Thread(() -> {
      android.os.PowerManager.WakeLock wl = workLock(2 * 3600_000L);
      // 7z 要随机读：能拿到文件描述符就顺便给一个通道（拿不到也照样能导别的格式）
      // （AutoCloseInputStream 管着描述符，只关一次：两边各关一次会被 fdsan 当成错误直接杀掉）
      try (java.io.FileInputStream seekIn = openForSeek(uri);
          InputStream in = ctx.getContentResolver().openInputStream(uri)) {
        if (in == null) throw new IOException("读不到文件");
        String line = slot.importFrom(in, name, total, (what, d, all) -> {
          sysWhat = what;
          sysDone = d;
          sysAll = all;
          changed();
          VmService.progress(ctx);
        }, seekIn == null ? null : seekIn.getChannel());
        post("导入系统完成：" + line);
        store.relinkGsis();  // 删掉过又导回来的：原来用它的虚拟手机接着用，/data 不动
        importingSys = false;
        direct.poke();
        changed();
        if (done != null) ui.post(() -> done.done(slot.id()));
      } catch (Exception | OutOfMemoryError e) {
        // OutOfMemoryError：7z / xz 极限压缩的字典可以上百 MB 到 1.5 GB，解压要一样大的内存。
        // 不接住的话整个 App 闪退
        String why = e instanceof OutOfMemoryError
            ? "压缩包用的字典太大，手机给 App 的内存不够解（7z 极限压缩常见），请在电脑上解压成 .img 或重新压成 .img.xz 再导入"
            : FriendlyError.of(e);
        slot.delete();  // 只删这次新建的位置，以前导入的都不动
        boolean canceled = slot.cancel;
        sysError = canceled ? new GuestShell.Cancelled().getMessage() : why;
        importingSys = false;
        post(canceled ? "导入系统：已取消" : "导入系统失败：" + why);
        toast(canceled ? "已取消导入" : "导入失败：" + why);
        changed();
      } finally {
        sysSlot = null;
        unlock(wl);
        VmService.update(ctx);
      }
    }, "import-system").start();
  }

  /**
   * 下载好的系统要导入了：和后台活、别的导入错开。占到了返回 null（之后要 {@link #releaseImport}），没占到返回正在做的那件。
   * 哪个线程调都行。
   */
  synchronized String claimImport(String name) {
    if (job != null) return job;
    if (importingSys) return "导入系统";
    if (GpuProbe.busy()) return "GPU 探路";
    gsiImport = true;  // sysError 不动：那是手动导入的，下载的错误在 GsiDownloads.error
    sysWhat = "导入 " + name;
    sysDone = 0;
    sysAll = 0;
    importingSys = true;
    return null;
  }

  synchronized void releaseImport() {
    gsiImport = false;
    sysSlot = null;
    importingSys = false;
    ui.post(direct::poke);  // 等叫的那边也收完尾
  }

  /** 取消正在做的导入（读到下一块时停，删掉没做完的这份） */
  public void cancelImport() {
    SystemImport s = sysSlot;
    if (s != null) s.cancel = true;
  }

  public String displayName(Uri uri) {
    try (android.database.Cursor c = ctx.getContentResolver().query(uri,
        new String[] {android.provider.OpenableColumns.DISPLAY_NAME}, null, null, null)) {
      if (c != null && c.moveToFirst() && !c.isNull(0)) return c.getString(0);
    } catch (Exception ignored) {
    }
    String s = uri.getLastPathSegment();
    return s != null ? s : "文件";
  }

  // ---- 后台活（建新机、复制、修补） ----

  public interface Job {
    void run() throws Exception;
  }

  public interface Failed {
    /** 界面线程；why 是给人看的原因（取消时是「已取消」） */
    void on(String why);
  }

  /** 后台活超过这么久还没完才起前台服务（很快做完的不闪一下通知） */
  static final long JOB_FG_DELAY_MS = 1500;

  /**
   * 在后台做一件活，做完回界面线程调 done。同时只做一件：已经有别的在做就提示并返回 false，什么也不做。
   * 做的过程中不能开机（见 cannotStart）。抛 {@link GuestShell.Cancelled} 算取消，不算失败。
   */
  public boolean runJob(String what, Job j, Runnable done) {
    return runJob(what, false, j, done, null);
  }

  /** cancelable = true：界面上给「取消」，j 要在循环里调 {@link #jobStep}；failed 在失败 / 取消时回界面线程调，参数是原因 */
  public boolean runJob(String what, boolean cancelable, Job j, Runnable done, Failed failed) {
    String other;
    synchronized (this) {
      other = retry != null ? "正在开机" : job == null && gsiImport ? "导入系统" : gap.busy ? "正在" + Gap.TITLE : job;
      if (other == null) {
        jobDone = 0;
        jobAll = 0;
        jobCancel = false;
        jobCancelable = cancelable;
        job = what;
      }
    }
    if (other != null) {
      toast(other + "，等它做完");
      return false;
    }
    changed();
    ui.postDelayed(fgLater, JOB_FG_DELAY_MS);
    new Thread(() -> {
      String why = null;
      android.os.PowerManager.WakeLock wl = workLock(3600_000L);
      try {
        j.run();
      } catch (GuestShell.Cancelled e) {
        why = "已取消";
        toast(what + "：已取消");
      } catch (Throwable e) {  // 也接 OutOfMemoryError 之类：不然 job 一直不清，之后再也开不了机
        why = e instanceof OutOfMemoryError ? "手机内存不够" : e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
        if (why.contains("ENOSPC")) why = "手机空间不够";
        toast(what + "失败：" + why);
        post(what + "失败：" + why);
      } finally {
        unlock(wl);
        ui.removeCallbacks(fgLater);  // 要在 job 清空之前：清空之后别的活可能已经开始、排了它自己的
        jobCancelable = false;
        job = null;
        direct.poke();
        VmService.update(ctx);
        changed();
      }
      String w = why;
      if (w == null) {
        if (done != null) ui.post(done);
      } else if (failed != null) {
        ui.post(() -> failed.on(w));
      }
    }, "job").start();
    return true;
  }

  private final Runnable fgLater = new Runnable() {
    @Override
    public void run() {
      if (job != null) VmService.update(ctx);
    }
  };

  /** 直接在手机上跑的测速不能和后台活（别的测试、复制、快照）一起跑：抢 CPU 和存储，两边都不准。有就提示并返回 true */
  private boolean jobInTheWay() {
    String j = job != null ? job : romInTheWay();
    if (j != null) toast(j + "，等它做完");
    return j != null;
  }

  /** 「ROM 检查」在跑时，测速的数字不准：正在做的那件；没在跑是 null */
  private String romInTheWay() {
    return rom.busy() ? "正在做 " + RomScan.TITLE : null;
  }

  /** 这一次开机：换了就是重开过；关着、正在关、正在重启是 null */
  Object guestSession() {
    Process p = vm;
    if (p == null || stopping || shuttingDown || rebootReqAt != 0 && SystemClock.elapsedRealtime() - rebootReqAt < 90000) return null;
    try {
      p.exitValue();
      return null;  // 进程已经没了，只是 vm 还没换
    } catch (IllegalThreadStateException on) {
      return p;
    }
  }

  /** 虚拟机关了多久、到桌面多久（毫秒）；没开过是很久，没到桌面是 0 */
  long offFor() {
    return vm != null ? 0 : offAt == 0 ? Long.MAX_VALUE : SystemClock.elapsedRealtime() - offAt;
  }

  long bootedFor() {
    long t = bootDoneAt;
    return t == 0 ? 0 : SystemClock.elapsedRealtime() - t;
  }

  /** 数虚拟机全部进程的 CPU；没开着是 null */
  HostProcs procs() {
    int pid = vmPid;
    return pid > 0 ? new HostProcs(pid, SystemClock::currentThreadTimeMillis) : null;
  }

  /** 正在测速、测画面，或者做别的怕打扰的测试 */
  boolean measuring() {
    return perfBusy || benchBusy || m1Busy || gpuBusy || smoothBusy || checkBusy || cohostBusy || diskCheckBusy || gpuCheckBusy || kperf.busy || gap.busy || perfPlanActive();
  }

  /** 后台活报进度；用户点了取消就抛 {@link GuestShell.Cancelled} */
  public void jobStep(long done, long all) throws IOException {
    if (jobCancel) throw new GuestShell.Cancelled();
    jobDone = done;
    jobAll = all;
    changed();
    VmService.progress(ctx);
  }

  public void cancelJob() {
    if (job != null && jobCancelable) jobCancel = true;
  }

  /** 下载、导入、复制时息屏也别让 CPU 睡（带超时，进程死了系统会放）；拿不到返回 null */
  android.os.PowerManager.WakeLock workLock(long ms) {
    try {
      android.os.PowerManager.WakeLock w = ctx.getSystemService(android.os.PowerManager.class)
          .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "vmbench:work");
      w.setReferenceCounted(false);
      w.acquire(ms);
      return w;
    } catch (Exception e) {
      return null;
    }
  }

  static void unlock(android.os.PowerManager.WakeLock w) {
    try {
      if (w != null && w.isHeld()) w.release();
    } catch (Exception ignored) {
    }
  }

  // ---- 开机 ----

  /** 开不了机的原因（null = 能开） */
  public String cannotStart(VmConfig c) {
    if (vm != null) return current != null && current.id.equals(c.id) ? "已经在运行" : "「" + current.name + "」还开着，先关掉它";
    if (busy) return retrying() ? RETRYING : "正在启动";
    if (gap.phoneOnly) return "正在" + Gap.TITLE + "，先量手机自己，量完它会开";
    return notReady(c);
  }

  /** 除了「另一台还开着」，这台自己开不了的原因（null = 能开） */
  private String notReady(VmConfig c) {
    if (GpuProbe.busy()) return gpuBusy ? "GPU 探路在跑，等它做完" : "上次 GPU 探路卡住了，请先重启 App";
    if (!new File(ctx.getApplicationInfo().nativeLibraryDir, "libumlandroid.so").exists())
      return "这个 APK 里没有安卓版内核（编译时没运行 android/build-app.sh）";
    if (!store.image.ready() && store.needsStock(c.system)) return "还没下载系统";
    if (c.isGsi() && store.gsiOf(c) == null) return "它用的导入系统已经删了，在设置里换一个系统或重新导入";
    if (job != null) return job + "，等它做完";
    if (romImport.active) return "正在导入厂商系统，等它做完再开机";  // 它占着所有大核和不少内存
    if (SnapshotStore.pending(c)) return RESTORE_PENDING;
    if (wantsCohostAll() && Boolean.FALSE.equals(HostFacts.phantomLimitOff()))
      return "同址模式（cohost=all）要先在系统「开发者选项」里停用子进程限制（不然进程一多就被杀）；也可以把运行模式改回安全模式，并把附加内核参数里的 cohost=all 去掉";
    return null;
  }

  /**
   * 渲染器已经按别的尺寸起了（这个进程里开过另一种分辨率的机）：要重开 App 才能用这台的分辨率。
   * 这台要走 GPU 直通、渲染器却是按兼容图形起的，也一样；反过来不用：直通的渲染器照样能给兼容图形用。
   */
  public boolean needsRelaunch(VmConfig c) {
    c = c.after();
    int[] r = c.resolution();
    if (VmGfx.appliedFeatures() != null && !GpuPass.hasFeature(VmGfx.appliedFeatures()) && gpuWanted(c)) return true;
    return VmGfx.startedWidth != 0 && (VmGfx.startedWidth != r[0] || VmGfx.startedHeight != r[1]);
  }

  // ---- 开着时改的设置（VmPending） ----

  /** 开着、正在开，或者停了马上接着开：这时改的要等下次开机 */
  boolean live(VmConfig c) {
    VmConfig a = active();
    return isRunning(c) || a != null && a.id.equals(c.id);
  }

  /** 改一项要重启才生效的设置（{@link VmPending} 里的那几项）。这台没开着就直接存；开着就先放着，下次开机前合进去，这之前能撤销 */
  void setNext(VmConfig c, String key, Object value) {
    synchronized (c) {
      boolean was = value.equals(VmPending.get(c.after(), key));
      c.next.put(key, value.equals(VmPending.get(c, key)) ? null : value);
      if (!live(c)) applyNext(c, false);
      if (key.equals(VmPending.MEM) && !was) memHintClear(c);
    }
    changed();
  }

  /** 开着时改的全都不要了，还是原来的 */
  void undoNext(VmConfig c) {
    synchronized (c) {
      if (live(c)) c.next.clear();
    }
    changed();
  }

  /** 合进去。here = 这个进程、这个渲染器接着开：换不了的（画面尺寸、第一次用直通）留着，等重开 App */
  private Set<String> applyNext(VmConfig c, boolean here) {
    synchronized (c) {
      Set<String> done = c.applyNext(here ? needApp(c) : java.util.Collections.emptySet());
      if (done.contains(VmPending.SELINUX)) selForget(c);
      if (done.contains(VmPending.GPU)) gpuTryAgain(c);
      return done;
    }
  }

  /** 改了的里面哪几项要重开 App 才用得上；没有就是普通重启就行 */
  Set<String> needApp(VmConfig c) {
    Set<String> l = new java.util.HashSet<>();
    VmConfig a = c.after();
    int[] r = a.resolution();
    if (c.next.has(VmPending.RES) && VmGfx.startedWidth != 0 && (VmGfx.startedWidth != r[0] || VmGfx.startedHeight != r[1])) {
      l.add(VmPending.RES);
      l.add(VmPending.DPI);  // 是照新的画面选的
    }
    if (c.next.has(VmPending.GPU) && VmGfx.appliedFeatures() != null && !GpuPass.hasFeature(VmGfx.appliedFeatures()) && gpuWanted(a)) l.add(VmPending.GPU);
    return l;
  }

  public int[] screenSize(VmConfig c) {
    if (VmGfx.startedWidth != 0 && isRunning(c)) return new int[] {VmGfx.startedWidth, VmGfx.startedHeight};
    return c.resolution();
  }

  public void start(VmConfig c) {
    String why = cannotStart(c);
    if (why != null) toast(why);
    else start(c, null, false, null);
  }

  /** 远程实验室开的：没成就是没成，不自动换方式再开，也不记成这台的办法 */
  public void startByLab(VmConfig c) {
    String why = cannotStart(c);
    if (why == null && trialAsk(c)) why = TRIAL_FIRST;
    if (why != null) toast(why);
    else start(c, null, true, null);
  }

  /** 界面线程上开始那一次。以前就在做的后台活（比如正在复制别的一台）等它做完：新的在这期间开始不了 */
  private void retryRun(Retry r) {
    if (retry != r) return;  // 按了停止
    if (job != null || checkBusy) {
      ui.postDelayed(() -> retryRun(r), 100);
      return;
    }
    if (trialWait(r)) return;
    boolean gone = store.find(r.c.id) != r.c;
    String why = gone ? "这台已经删了" : notReady(r.c);
    if (r.next && (why != null || relaunchFirst(r.c))) {  // 状态说的还是关掉的那台，它没出错
      if (!dropRetry(OFF, IDLE)) return;
      if (why != null) toast("「" + r.c.name + "」没有开：" + why);
      else needRelaunch(r.c);
    } else if (why == null) start(r.c, r, r.lab, null);
    else if (dropRetry((r.cause.isEmpty() ? "" : "开机失败：" + r.cause + "。") + "没有再开：" + why, ERR)) {
      toast(why);
      if (gone || r.doctor == null || r.doctor.steps.isEmpty()) return;
      r.doctor.undo();
      recoverySave(r.c, r.doctor, BootDoctor.Memory.MORE, r.cause);
    }
  }

  /** 要换进程才开得了（渲染器在一个进程里只能起一次） */
  private boolean relaunchFirst(VmConfig c) {
    return needsRelaunch(c) || gfxModeStale();
  }

  /** 换进程只有界面能做 */
  private void needRelaunch(VmConfig c) {
    for (Listener l : listeners) l.onNeedRelaunch(c);
  }

  /** 不再开了。返回本来有没有要开的 */
  private boolean dropRetry(String text, int lv) {
    Retry r;
    synchronized (this) {
      r = retry;
      if (r == null) return false;
      retry = null;
      busy = false;
      setStatus(text, lv);
    }
    unlock(r.lock);
    trialEnd("没有再开");
    VmService.update(ctx);
    return true;
  }

  /** r = 自动再开的这一次，用户点的是 null。t = 这就开始自己试的那一轮，平常是 null。能不能开，调用的先问过了 */
  private void start(VmConfig c, Retry r, boolean lab, RomTrial t) {
    synchronized (this) {
      if (retry != r || r == null && (busy || vm != null)) return;  // 刚好按了停止；或者两处同时点了开机
      retry = null;
      busy = true;
      stopping = false;
      restartPending = false;
      if (r == null || r.next) trial = t;
    }
    File kernel = new File(ctx.getApplicationInfo().nativeLibraryDir, "libumlandroid.so");
    current = c;
    labBoot = lab;
    wantMode = r != null && r.doctor != null ? r.mode : runMode();
    bootMode = wantMode;
    remodeOnReboot = false;
    rebootReqAt = 0;
    bootDoneAt = 0;
    clearLog();
    mask = maskOf(c);
    stage = 0;
    Arrays.fill(stageAt, 0);
    zygoteDeaths = 0;
    sfDeaths = 0;
    shuttingDown = false;
    lastExit = -1;
    sawPowerDown = false;
    hostKilled = false;
    guard = null;
    doctor = r != null ? r.doctor : null;
    plan = null;
    startNext = null;
    guest.clear();
    clip.gone();
    dev.gone();
    vib.gone();
    cam.begin();
    startedAt = 0;
    bootedAfter = 0;
    cpuPct = -1;
    rssMb = 0;
    ksuLoaded = null;
    ksuManager = null;
    ksuManagerLate = false;
    koReplaced = false;
    kernelVersion = null;
    setStatus("启动中：内核", WORK);
    c.lastRun = System.currentTimeMillis();
    c.save();
    VmService.update(ctx);
    new Thread(() -> {
      String end;
      try {
        end = runVm(c, kernel, r);
      } catch (Exception e) {
        end = stopping ? "（已停止）" : "（运行失败：" + e + "）";
      } catch (Error e) {
        end = "（运行出错：" + e + "）";
      }
      store.memStop();
      // 收尾和自动再开之前的空档也别让 CPU 睡
      android.os.PowerManager.WakeLock lock = workLock(STEADY_MS);
      if (r != null) unlock(r.lock);  // 还没轮到 bootKernel 放就停了
      HostWatch.stop();
      runEnded();
      phone.stop();
      String e = end;
      writeLog(e);
      post(e);
      boolean asked = stopping;
      boolean failed = !asked && stage < DONE;
      long deskMs = stage >= DONE ? SystemClock.elapsedRealtime() - bootDoneAt : 0;
      int kind = endKind(stage, asked, lastExit, sawPowerDown);
      ctxRelief.stopped();
      videoLook();
      memGive.stopped(kind == END_CRASHED && lastExit != 137 && lastExit != 9 && !hostKilled && !kernDoubt);  // 手机杀的不怪它
      memFlow.judge(!asked && !sawPowerDown && lastExit != 137 && lastExit != 9 && !hostKilled, explained() || kernDoubt || (wifiRan != null || extras.active() || quickBoot(c, doctor) || verdict != null && verdict.gpuNew) && stage < DONE);  // 它从开机就在干活，没到桌面就停的也算（带着 Wi-Fi 的先怪 Wi-Fi）
      BootDoctor d = doctor;
      guardEnded(c, asked);
      videoEnded(asked, lastExit == 137 || lastExit == 9 || hostKilled);
      boostEnded(asked, lastExit == 137 || lastExit == 9 || hostKilled);
      abortPlan("测速：虚拟机停了，两种模式对比没做完");
      BootDoctor.Plan pl = plan;
      // 自己试的：停下来是说好的，不算意外；还没试完就接着开，不管走到哪一步、怎么停的
      boolean tried = trialStep != null && pl != null && !asked;
      if (tried) kind = stage < DONE && (pl.again || trial.adapt.run == RomAdapt.Run.FAILED) ? END_BOOT_FAILED : END_OFF;  // 太热、时间到了、以前到过桌面的，不能说成没开起来
      else if (trialing(c) != null) trialEnd("虚拟机没开起来");
      Retry nr = null;
      synchronized (this) {  // 接不接着开和「虚拟机没了」要一起定：中间不能有一刻看着像闲着
        boolean restart = restartPending;
        restartPending = false;
        // 退出码 99 的在 runVm 的循环里已经接着开了，这里只管停掉的：换个方式再开一次
        boolean again = pl != null && pl.again && (tried || (kind == END_BOOT_FAILED || kernBlamed) && lastExit != REBOOT_EXIT);
        boolean late = again && stopping != asked;  // 定下来的这一小会儿里按了停止
        VmConfig next = startNext != null ? store.find(startNext) : null;
        startNext = null;
        if (next != null) nr = new Retry(next, null, 0, false, "", true, lock);
        else if (restart || again && !late) nr = new Retry(c, restart ? null : doctor, wantMode, labBoot, restart ? "" : verdict.cause(), false, lock);
        if (next != null && next != c && kind == END_OFF) setStatus("已关机，接着开「" + next.name + "」……", WORK);
        else if (nr != null && (restart || next != null)) setStatus("重启中……", WORK);
        else if (tried && !late && (again || kind == END_OFF)) setStatus(RomTrial.TAG + pl.text, again ? WORK : IDLE);
        else if (kind == END_OFF || late) setStatus(late ? STOPPED : OFF, IDLE);
        else if (kind == END_BOOT_FAILED) setStatus("开机失败：" + (pl != null ? pl.text : "停在「" + STAGES[stage][1] + "」"), ERR);
        else setStatus("意外停止：" + (pl != null ? pl.text : exitReason(lastExit)), ERR);
        retry = nr;
        busy = nr != null;
        shuttingDown = false;
        vm = null;
      }
      vmPid = 0;
      offAt = SystemClock.elapsedRealtime();
      console = null;
      clip.gone();
      dev.gone();
      cam.gone();
      vib.gone();
      if (ksuBusy) ksuDone("KSU：虚拟机已停止");
      if (!perfHostRunning) perfBusy = false;  // 只测手机的那个进程和虚拟机无关，别因为虚拟机退出就放开互斥（会同时起第二个测速互相污染）
      if (sceneBusy) {
        scene.abort();
        sceneBusy = false;
        sceneSeq.incrementAndGet();
      }
      if (smoothBusy) {
        smooth.abort();
        smoothEnd(null);
      }
      VmScreen.flushInput();
      VmScreen.kernelTakesAges = false;
      phoneVsync.stop();
      appendGfxLog();
      post(deviceLine());
      closeLogFile();
      crashEnd();
      if (romLogs) romLog.settle(store);
      // 严格模式没开成的那次不看：崩的多半是它弄的
      if (nr == null && adaptKnown != null && !trialBoot && !selBlamed && !wifiBlamed && !extrasBlamed && !gpuBlamed && !bootMeasured) adaptObserve(c, adaptKnown, deskMs >= RomTrial.WATCH_MS);
      if (failed || kind == END_CRASHED || asked && gaveUp()) keepFailedLog(c, stage < DONE ? d : null);
      if (tried && failed && kind == END_OFF) notFailed(c);
      if (kind == END_CRASHED && !(kernBlamed && nr != null)) {  // 换上一版内核马上再开的，已经说过了
        toast("「" + c.name + "」" + status);
        VmService.notifyStopped(ctx, c, status);
      }
      if (nr == null) direct.afterVm();
      VmService.update(ctx);  // 要接着开的也算有活，前台服务不会停（停了再请求时 App 可能在后台，安卓 12 起会被拒绝）
      changed();
      // 虚拟机自己退出的（开机失败，或者开完机后才崩）：存一份诊断摘要进「历史」。这里已经在后台线程；
      // 要在下面重新开机之前做完（重新开机会清空 last.log）
      if (!stopping || failed) saveBootDigest(c);
      if (nr != null || !live(c)) applyNext(c, nr != null && !nr.next);  // 摘要写好以后：里面说的是这一次用的
      changed();
      ui.post(this::swapImage);  // 新镜像下好了在等关机：要排在下面重新开机之前
      if (nr != null) {
        Retry go = nr;
        ui.post(() -> retryRun(go));
      }
      if (nr == null) unlock(lock);
    }, "vm").start();
  }

  /**
   * 关掉正在开的那台，关好以后开这台。返回做不了的原因（null = 已经开始关）。
   * 那台走安卓正常关机（和点「关机」一样，30 秒没关掉就强制停）。
   */
  public String switchTo(VmConfig c) {
    String why = isRunning(c) ? "已经在运行" : vm == null && busy ? cannotStart(c) : notReady(c);
    if (why != null) return why;
    if (queueNext(c)) return null;
    if (relaunchFirst(c)) needRelaunch(c);
    else start(c);
    return null;
  }

  /** 关掉正在开的，关好了接着开 c；已经没有开着的了返回 false */
  private boolean queueNext(VmConfig c) {
    synchronized (this) {  // 虚拟机线程也在锁里看它：不会刚好错过
      if (vm == null) return false;
      startNext = c.id;
    }
    if (!shuttingDown) shutdown();
    changed();
    return true;
  }

  /**
   * 改了要重开 App 才生效的东西（图形方式、分辨率）后的重启：正常关机，关好以后重开 App 再开这台。
   * 普通的重启不换进程，渲染器还是老样子，改的不会生效。返回做不了的原因（null = 已经开始关）。
   */
  public String reopen(VmConfig c) {
    return isRunning(c) && queueNext(c) ? null : "已经关机了";
  }

  /** 正等着那台关机、接下来要开的（编号）；没有是 null */
  public String startNext() {
    return startNext;
  }

  private static final String STOPPED = "已停止，没有再开", OFF = "已关机";

  static final int END_OFF = 0, END_BOOT_FAILED = 1, END_CRASHED = 2;

  /**
   * 虚拟机进程结束了，算哪一种：App 让它停的、安卓里自己关机的（内核打过 Power down，或者退出码 0）= 已关机；
   * 没开完机就停 = 开机失败；开完机以后被系统杀掉、内核崩溃 = 意外停止（以前也写「已关机」，看不出问题）。
   */
  static int endKind(int stage, boolean stopping, int exit, boolean sawPowerDown) {
    if (stopping) return END_OFF;
    if (stage < DONE) return END_BOOT_FAILED;
    return exit == 0 || sawPowerDown ? END_OFF : END_CRASHED;
  }

  static String exitReason(int exit) {
    if (exit == 137 || exit == 9) return "被手机系统杀掉了（多半是子进程数超限，或者手机内存不够）";
    return exit < 0 ? "没能运行" : "内核退出码 " + exit;
  }

  private String gfxFeatures(int mode) {
    return mode == 0 ? "GlAsyncSwap:enabled,AsyncComposeSupport:enabled,SyncBufferData:disabled"
        : mode == 1 ? "GlAsyncSwap:enabled,AsyncComposeSupport:enabled" : "";
  }

  /** 渲染方式和已经起来的渲染器不一样（要重开 App） */
  public boolean gfxModeStale() {
    String applied = VmGfx.appliedFeatures();
    return applied != null && !GpuPass.base(applied).equals(gfxFeatures(gfxMode));
  }

  public void setGfxMode(int m) {
    gfxMode = m;
    store.prefs().edit().putInt("gfxMode", m).apply();
  }

  /** 没有 /data 就建一个空的 */
  private void newData(VmConfig c) throws IOException {
    if (c.userdata().exists()) return;
    Parts.drop(c.dir);  // 是旧的 /data 那时的
    try (RandomAccessFile f = new RandomAccessFile(c.userdata(), "rw")) {
      f.setLength(VmStore.USERDATA_BYTES);
    }
    post("新建 /data（" + (VmStore.USERDATA_BYTES >> 30) + " GB 稀疏文件），第一次启动会格式化");
  }

  // ---- 底层分区（Parts）：默认带，只在同址模式里；没带的那次顺手删掉 ----

  private volatile boolean partsOn, partsWipe;
  /** 这次为什么没带；带着是 null */
  private volatile String partsNo;
  /** 厂商系统没开成、{@link MakerExtras} 放下了的，写在日志里的原因 */
  private static final String DROPPED = "上次带着没开好，厂商系统先不带";

  /** 定这次带不带，带就把盘加进命令行。建不成、放不下都不拦开机，照以前的样子开 */
  private void partsBoot(VmConfig c, boolean selftest, boolean maker, List<String> cmd, List<String> ex) {
    BootDoctor d = doctor;
    partsWipe = false;
    String no = selftest ? "GPU 自检那次不带" : !"all".equals(RunMode.finalPolicy(cmd, ex)) ? "只在同址模式里带" : !store.prefs().getBoolean(Parts.PREF, true) ? "开关没开"
        : ex.contains(Parts.OFF_ARG) ? "附加内核参数里关了" : trialBoot ? "自己试的那几次不带" : d.off.contains(BootDoctor.Remedy.PARTS) ? "自动恢复让这台这样开，点「按原来的方式再试」才会再带"
        : maker && !extras.allowed(c, MakerExtras.PARTS) ? DROPPED : null;
    File f = Parts.file(c);
    try {
      if (no == null) {
        String did = Parts.prepare(f, () -> ctx.getAssets().open(Parts.ASSET));
        if (did != null) note(Parts.TAG + did);
        String[] old = Parts.takeMessage(f);  // 上次停的时候没来得及看的，过时了
        if (old != null) note(Parts.messageText(old, false));
        if (!Parts.addDisk(cmd, f)) no = "启动命令里没有盘";
      }
    } catch (IOException | RuntimeException e) {
      no = "没建成（" + e.getMessage() + "）";
      note(Parts.TAG + no + "，这次不带");
    }
    partsNo = no;
    partsOn = no == null;
    if (!partsOn && !selftest) partsDrop(c);
  }

  private void partsDrop(VmConfig c) {
    try {
      Parts.drop(c.dir);
    } catch (IOException e) {
      note(Parts.TAG + e.getMessage());
    }
  }

  private void partsLine(String line) {
    String why = partsOn ? Parts.failed(line) : null;
    if (why == null) return;
    partsNo = "虚拟机里没用上：" + why;
    note(Parts.TAG + "没用上（" + why + "），这次用内存里的，下次开机重建");
  }

  /** 这次开机结束了：没用上的删掉重建；要求重启的，看看它给引导程序留了什么话 */
  private void partsEnded(VmConfig c, boolean restart) {
    if (!partsOn) return;
    partsOn = false;
    if (partsNo != null) {
      partsDrop(c);
      return;
    }
    if (!restart) return;
    try {
      String[] m = Parts.takeMessage(Parts.file(c));
      if (m == null) return;
      partsWipe = Parts.userWipe(m) && !trialBoot;
      note(Parts.messageText(m, partsWipe));
    } catch (IOException e) {
      note(Parts.TAG + "misc 读不出来（" + e.getMessage() + "）");
    }
  }

  /** r 是停掉马上再开的（重启没反应、换个方式再开）：上一次的崩溃要带到这一次的记录里。换一台的（next）不用 */
  private String runVm(VmConfig c, File kernel, Retry r) throws Exception {
    File dir = c.dir;
    direct.stopAndWait();
    appGoneWait();
    applyNext(c, true);
    openLogFile(c);
    if (r == null || r.next) AppExit.age(exitFile(c));
    if (r == null || r.next) synchronized (crashSync) {  // 和 last.log 一起换：上一次开机的崩溃不能留到这一次
      crashBoot++;
      crashes = null;
      crashFile(c).delete();
    }
    // init_boot 分区：没有就按 Root 选项准备（修补好 KernelSU 或原厂）
    File ib = BootLoader.initBoot(dir);
    if (!ib.exists() || ib.length() < 4096) {
      store.prepareInitBoot(c);
      post("新建 init_boot 分区（" + (BootLoader.patchedFamily(dir) != null ? "已装 " + VmStore.rootName(c.root) : "原厂") + "）");
    }
    SystemImport gsi = store.gsiOf(c);
    guestApi = gsi == null ? 0 : gsi.api();
    final RomSlot rom = gsi == null ? null : gsi.rom();
    romLogs = rom != null;
    romOplus = rom != null && rom.oplus();
    trialBoot = false;
    trialStep = null;
    adaptKnown = rom == null ? null : known(c);
    File userdata = c.userdata();
    romLog.settle(store);  // 上次 App 被杀了、没来得及搬走的
    if (rom != null) romLog.begin(ctx, c.id);
    long avail = PhoneMem.availMb(store.proc);
    boolean same = store.memStart(c, r != null);
    post("「" + c.name + "」：" + store.systemName(c) + " · " + store.summary(c));
    if (rom != null && c.memMb == 0) note("内存自动：手机现在可用 " + avail + " MB，给 " + store.memMb(c) + " MB" + (same ? "（停了接着再开，和上一次一样）" : store.autoByFree(c.system) ? "" : "（只看手机一共多少；「" + MemAuto.TITLE + "」关着）"));
    if (rom != null) note(rom.note() + "；" + LEAN_TITLE + (lean() ? "开着" : "关着"));
    else if (gsi != null) post("系统：导入的 " + gsi.info() + (gsi.ownVendor() ? "（安卓 API " + gsi.api() + "，自带 vendor，内核用 App 的）" : "（vendor、内核用原版的）"));
    newData(c);
    File gfxLog = new File(ctx.getFilesDir(), "vmgfx.log");
    // 清空而不是删除：渲染线程在第二次以后启动时还活着，它一直握着旧文件的句柄，删掉的话新日志就空了
    try { new java.io.FileOutputStream(gfxLog, false).close(); } catch (Exception ignored) { gfxLog.delete(); }
    VmStore.freezeHost();
    int[] res = c.resolution();
    int gw = VmGfx.startedWidth != 0 ? VmGfx.startedWidth : res[0], gh = VmGfx.startedWidth != 0 ? VmGfx.startedHeight : res[1];
    String gfxSock = VmGfx.ensureStarted(ctx.getCacheDir(), gfxLog, gw, gh, GpuPass.withFeature(gfxFeatures(gfxMode), gpuWanted(c)));
    if (gw != res[0] || gh != res[1]) post("注意：这台的分辨率 " + res[0] + "×" + res[1] + " 要重开 App 才生效，这次还是 " + gw + "×" + gh);
    {
      int[] hi = VmStore.hostInfo();
      post("屏幕：" + VmStore.resText(c.res) + "，客户机 " + gw + "×" + gh + " @ " + VmStore.autoDpiForWidth(c, gw)
          + "dpi（手机 " + hi[0] + "×" + hi[1] + " @ " + hi[2] + "）");
    }
    String applied = VmGfx.appliedFeatures();
    int am = 2;
    for (int m = 0; m < 3; m++) if (applied != null && gfxFeatures(m).equals(GpuPass.base(applied))) am = m;
    post("渲染器：" + GFX_MODE_DESC[am] + (gfxModeStale() ? "（和开发与测试里选的不一样：要把 App 划掉重开）" : ""));
    post(gfxSock != null ? "图形渲染器已就绪" : "注意：" + VmGfx.error() + "，图形服务会起不来");
    boolean sound = store.prefs().getBoolean("sound", true);
    String sndSock = VmSound.prepare(ctx, sound);
    if (!sound) post("声音：设置里关了");
    else if (sndSock == null) post("注意：" + VmSound.error() + "，虚拟机没有声音");
    File netSock = new File(ctx.getCacheDir(), "vmnet.sock");
    Process net = null;
    String mac = c.ident == null ? null : c.ident.get(Identity.Field.MAC);
    boolean netOn = c.net, adbOn = c.adbForward;
    if (c.net) net = startNet(new File(kernel.getParentFile(), "libvmnet.so"), netSock, c.adbForward, mac);
    else post("网络：这台关了网络");
    NetDns dns = netDns = net != null ? NetDns.start(ctx, net, this::note, this::phoneMeter) : null;
    try {
      // 「bootloader」：每次开机从 init_boot 取 ramdisk，拼上 APK 里的 vinit 交给内核。
      // 安卓里重启（比如 KernelSU 刷完要重启）时内核退出码 99（内核参数 reboot_exit），重新取一遍再开机
      File initrd = ramdisk();
      while (true) {
        lastExit = -1;  // 上一次的退出码不能算到这一次头上（准备、读日志时出了错的）
        final Identity id = c.ident == null ? null : c.ident.copy();  // 这次开机就用这一份；开着时改的下次才算
        mask = maskOf(c);
        Set<String> neu = applyNext(c, true);  // 第一圈在上面合过了；这里是虚拟机自己重启的
        if (!neu.isEmpty()) note("开着时改的设置，从这次开机起用上了：" + c.cpus + " 核，内存 " + (c.memMb == 0 ? "自动" : c.memMb + " MB") + "，上网" + (c.net ? "开" : "关"));
        if (neu.contains(VmPending.MEM)) store.memStart(c, true);
        boolean newMac = id != null && !id.get(Identity.Field.MAC).equals(mac);
        // 开着时换过网卡地址、改过上网或 adb，又在虚拟机里点了重启：网络程序也要认新的
        if (c.net != netOn || c.net && (adbOn != c.adbForward || net != null && newMac)) {
          if (newMac) mac = id.get(Identity.Field.MAC);
          netOn = c.net;
          adbOn = c.adbForward;
          if (dns != null) dns.stop();
          if (net != null) net.destroy();
          net = netOn ? startNet(new File(kernel.getParentFile(), "libvmnet.so"), netSock, adbOn, mac) : null;
          if (!netOn) post("网络：这台关了网络");
          dns = netDns = net != null ? NetDns.start(ctx, net, this::note, this::phoneMeter) : null;
        }
        if (net != null) pickProbe();
        adrenoChanged(c);
        if (doctor == null) doctor = newDoctor(c);
        final BootDoctor d = doctor;
        d.measured = labBoot || comparing();
        d.trial = rom != null;
        boolean noArgs = d.off.contains(BootDoctor.Remedy.ARGS);
        if (!noArgs) d.args = extraArgs();
        final KernelTrust.Record kr = kernRecord(c);
        d.good = kr.goodOf(kernSys(c));
        bootExtra = noArgs ? d.keptArgs() : d.args;
        bootMode = d.off.contains(BootDoctor.Remedy.SAFE) ? 0 : wantMode;
        if (!RunMode.wantsCohostAll(bootMode, Arrays.asList(bootExtra.split("\\s+")))) store.memSafe(c);
        kernPick(c, kr);
        if (!teePrepare(c, gsi)) return "（密钥打不开，没有开）";
        if (quickBoot(c, d)) note(BootDoctor.TAG + "第一次用快速模式，开不成会换回安全模式");
        if (!d.off.isEmpty()) note(BootDoctor.TAG + "这次开机：" + String.join("、", BootDoctor.names(d.off)));
        final boolean gpu = gpuPrepare(c, gfxSock != null);
        // 虚拟机里自己点的重启也走到这：换不了渲染器，至少说一声，不然看着像打开了却没用
        Set<String> wait = needApp(c);
        if (wait.contains(VmPending.RES)) toast("画面大小这次没换：重开 App 以后才生效");
        if (GPU_STALE.equals(gpuWhy) || wait.contains(VmPending.GPU)) {
          note(GpuGuard.TAG + "这次没用上，" + GPU_STALE);
          toast("GPU 直通这次没用上：关机，重开 App 以后再开机才生效");
        }
        List<RomAdapt.Item> with = rom == null ? new ArrayList<>() : adaptBoot(c);
        if (with == null) return "（自己试：手机存不进去，没有开）";
        java.util.Set<String> typed = Identity.typedProps(Arrays.asList(bootExtra.split("\\s+")));
        if (rom != null && noStops()) note("开发与测试「" + NO_STOPS_TITLE + "」开着");
        for (RomAdapt.Item i : with) note((adaptOf(c).waits(i.act) ? "到桌面以后再做一遍：" : "这次开机") + i.act.title() + (i.state == RomAdapt.State.TRYING ? "（正在试）" : ""));
        String buzzFiles = MakerBuzz.line(gsi, rom, RomLog.old(c), this::note);
        boolean noKsu = d.off.contains(BootDoctor.Remedy.RAMDISK);
        String romPlan = rom == null ? null : com.xycs.vmbench.rom.HapFiles.into(rom.plan(bootLean = lean(), store.prefs().getBoolean(QUEUES_PREF, false), romSkip(c), RomAdapt.names(with, RomAdapt.Act.STOP, typed), RomAdapt.names(with, RomAdapt.Act.PROP, typed), adaptOf(c).backs()), buzzFiles);
        // 相机开着才带；真放不放由 vinit 看这次有没有 vm.camera（自动恢复把相机放下了，这份也跟着放下）
        Map<String, byte[]> give = rom == null || CamHub.OFF.equals(c.camera) ? java.util.Collections.emptyMap() : com.xycs.vmbench.rom.RomGive.read(gsi.dir);
        if (romPlan != null) romPlan = com.xycs.vmbench.rom.RomGive.into(romPlan, give);
        String who = identPrepare(c, id, rom != null, gfxSock != null, d), desc;
        try {
          desc = BootLoader.prepareInitrd(ctx, dir, initrd, gpu ? nativeLib(GpuPass.DRIVER) : null, null, gpuAdreno == null ? java.util.Collections.emptyMap() : gpuAdreno.files, noKsu, romPlan, who, tee, give, kernPrev);
        } catch (IOException | OutOfMemoryError e) {
          // 手机的驱动三十来 MB：读到一半出错、手机存不下、内存不够，都别连累开机，这次用 Turnip；不是它的错的话，下面照样报出来
          if (gpuAdreno == null) throw e;
          initrd.delete();
          gpuAdreno = null;
          gpuAdrenoNo = "手机的驱动带不进虚拟机：" + GpuPass.clean(String.valueOf(e.getMessage()));
          desc = BootLoader.prepareInitrd(ctx, dir, initrd, nativeLib(GpuPass.DRIVER), null, java.util.Collections.emptyMap(), noKsu, romPlan, who, tee, give, kernPrev);
        }
        if (stopping) return "（准备开机时按了停止）";
        koReplaced = desc.contains("换成 APK 里的");
        post(desc);
        String end;
        try {
          end = bootKernel(c, kernelFile(), initrd, userdata, gfxSock, net != null ? netSock : null, sndSock, gsi, gw, gh, gpu, d, r);
        } finally {
          bootCohostAll = false;
          if (gpuAdreno != null) initrd.delete();  // 里面有手机厂商的文件，用完不留
          opens.boot();
          wifiStop();
        }
        final boolean wiped = partsWipe;
        partsWipe = false;
        if (wiped) {  // 在虚拟机的「设置」里清除了所有数据：和在灵卓里恢复出厂一样。快照不动
          store.factoryReset(c);
          store.memStart(c, true);  // 开着时改的内存，恢复出厂时一起用上了
          newData(c);
        }
        // 自己试的不在这里接着开：回到 start() 末尾，那里会看手机热不热、App 在不在前台，日志也从头收
        if (lastExit != REBOOT_EXIT || stopping || trialStep != null || trialing(c) != null) return end;
        writeLog(end);
        post(end);
        boolean asked = rebootReqAt != 0 || wiped;
        guardEnded(c, asked);
        boostEnded(verdict.kind == BootVerdict.Kind.ASKED, hostKilled);
        ctxRelief.stopped();
        memGive.stopped(stage >= DONE && verdict.kind != BootVerdict.Kind.ASKED && !hostKilled && !kernBlamed);
        memFlow.judge(verdict.kind != BootVerdict.Kind.ASKED && !hostKilled, explained() || kernBlamed || wifiBlamed || extrasBlamed || gpuBlamed || quickBlamed);
        hostKilled = false;  // 系统自己重启的不走 start() 末尾那条路
        BootDoctor.Plan pl = plan;
        if (pl != null && !pl.again) return "（" + pl.text + "）";
        // 日志接着写同一个文件，开好以后再关机就没了。用户点的重启也一样：重启的就是开不成的那次
        if (stage < DONE && (pl != null ? verdict.kind != BootVerdict.Kind.ASKED : asked && gaveUp())) {
          flushLogFile();
          keepFailedLog(c, d);
          c.lastRun = System.currentTimeMillis();
          c.save();
        }
        plan = null;
        post("—— 虚拟机里要求重启：重新读 init_boot，再开机 ——");
        bootDoneAt = 0;
        rebootReqAt = 0;
        if (remodeOnReboot) {  // 两种模式对比的第二步：这次重启换成运行模式选项里现在的值
          remodeOnReboot = false;
          wantMode = runMode();
        }
        stage = 0;
        Arrays.fill(stageAt, 0);
        zygoteDeaths = 0;
        sfDeaths = 0;
        ksuLoaded = null;
        ksuManagerLate = false;
        setStatus("重启中：内核", WORK);
      }
    } finally {
      if (gpuAdreno != null) ramdisk().delete();  // 没走到开机那一步的（准备时按了停止、出了错）
      VmSound.vmStopped();
      netDns = null;
      if (dns != null) dns.stop();
      if (net != null) net.destroy();
    }
  }

  // ---- 每台自己的密钥（TeeKeys，android/docs/tee.md） ----

  static final String TEE_PREF = "teeKeys", RKP_PREF = "teeNoRkp", RKP_ARG = "vm.rkp", RKP_TITLE = "不申请远程证书";
  /** 密钥服务、门卫、钥匙串这几个在到桌面以前一共退出这么多次，就是起不来 */
  private static final int TEE_DEATHS = 4;
  private static final java.util.regex.Pattern TEE_SERVICE = java.util.regex.Pattern.compile("Service '(?:vendor\\.keymint-default|vendor\\.gatekeeper-1-0|keystore2)'");
  /** 这次开机带着的；null = 这台没有自己的密钥，和以前一样 */
  private volatile TeeKeys.Boot tee;
  private int teeDeaths;
  /** 这次因为它开不下去的原因；新的一台会换成不用它再开，老的停下来说清楚 */
  private volatile String teeWhy;
  private volatile boolean teeSkipped;

  /** 已经有密钥的每次都带，哪种模式都一样；没有的只在快速模式、空白的 /data 上新建。false = 打不开，不能开机，原因在 {@link #plan} 里 */
  private boolean teePrepare(VmConfig c, SystemImport gsi) {
    tee = null;
    teeWhy = null;
    teeDeaths = 0;
    teeSkipped = false;
    try {
      if (TeeKeys.drop(c)) {
        note(TeeKeys.TAG + "上次它没起来，那时还没到过桌面。/data 重新建一份，这台不再用它");
        newData(c);
      }
      boolean make = store.prefs().getBoolean(TEE_PREF, true) && RunMode.wantsCohostAll(bootMode, Arrays.asList(bootExtra.split("\\s+"))) && (gsi == null || !gsi.ownVendor());
      tee = TeeKeys.boot(c, make, this::note);
    } catch (IOException e) {
      plan = new BootDoctor.Plan(false, null, e.getMessage());
      note(TeeKeys.TAG + e.getMessage());
      return false;
    }
    logOnly(TeeKeys.TAG + (tee == null ? "这台没有自己的，用底座的" : tee.rescue ? "换了新的，这次清掉锁屏密码和旧密钥" : "这台自己的"));
    return true;
  }

  /** 虚拟机来要就给，给的那一行不进日志（{@link #send} 不写） */
  private void teeLine(VmConfig c, String line) {
    TeeKeys.Boot b = tee;
    if (b == null) return;
    boolean vinit = !b.over();
    String l = line.startsWith("[") ? CohostCheck.strip(line) : line, say = b.line(l);
    if (say != null) send(say);
    if (vinit && l.startsWith("vinit: TEE no ")) {
      try {
        if (!teeSkipped && !(teeSkipped = TeeKeys.skip(c))) teeStop(TeeKeys.BASE);
        else send("tee-skip");
      } catch (IOException e) {
        teeStop(TeeKeys.BASE);
      }
    } else if (vinit && l.startsWith("vinit: TEE rescued")) TeeKeys.rescued(c.dir);
    else if (vinit && l.startsWith("vinit: TEE ok")) logOnly(TeeKeys.TAG + "这台自己的，软件实现（" + b.ok + "）");
    else if (vinit && l.startsWith("vinit: TEE FAIL ")) teeFailed("no key".equals(b.fail) ? TeeKeys.FAILED : "unsupported".equals(b.fail) ? TeeKeys.BASE : TeeKeys.ODD);
    else if (stage < DONE && teeWhy == null && TEE_SERVICE.matcher(l).find() && LogDigest.Reboots.ENDED.matcher(l).find() && ++teeDeaths >= TEE_DEATHS && TeeKeys.fresh(c)) teeStop(TeeKeys.ODD);
  }

  /** 不是别的毛病：加速、直通、严格模式这些都不怪，也不记 */
  private void teeFailed(String why) {
    teeWhy = why;
    bootTest = true;
  }

  private void teeStop(String why) {
    teeFailed(why);
    Process p = vm;
    if (p != null) p.destroy();
  }

  private static final String TEE_AGAIN = "安全密钥在这个系统上没起来，这台不用它，再开一次", TEE_LAST = "这台还没用过，这次不用安全密钥，再开一次";
  /** 刚结束的这次带着它，这台又还没到过桌面：别的办法都用完了，最后不用它再开一次 */
  private boolean teeFresh;

  /** 一次开机结束：因为它没开成的接下来怎么办；不是因为它是 null */
  private BootDoctor.Plan teeEnded(VmConfig c, boolean reached) {
    TeeKeys.Boot b = tee;
    String why = teeWhy;
    teeFresh = b != null && !reached && TeeKeys.fresh(c);
    tee = null;
    teeWhy = null;
    if (b != null) b.end();
    if (b == null || why == null || reached) return null;
    return TeeKeys.bad(c) ? new BootDoctor.Plan(true, null, TEE_AGAIN) : new BootDoctor.Plan(false, null, why);
  }

  /** 密钥打不开了：换新的，开机时清掉锁屏密码和旧密钥，应用和照片都在。放得下就先拍一份快照 */
  void teeRescue(VmConfig c, SparseFiles.Progress pr, String snap) throws IOException {
    if (!TeeKeys.lost(c.dir)) throw new IOException("这台的密钥没有坏");
    if (SparseFiles.ext4State(c.userdata()) >= 0 && VmStore.noSpace(c.dir, SnapshotStore.need(c.dir)) == null) SnapshotStore.take(store, c, snap, pr);
    TeeKeys.rescue(c);
    Parts.drop(c.dir);  // frp 里有照旧密钥算的锁屏凭据，留着会要一个谁也对不上的密码；空的系统自己会建好
  }

  /** 虚拟机进程和渲染器线程在手机上的 nice 值（安卓的 THREAD_PRIORITY_URGENT_DISPLAY，和系统合成线程一样） */
  private static final int VM_HOST_NICE = -8;
  /** 内核参数 reboot_exit：虚拟机里重启时内核以这个退出码结束，App 重新读 init_boot 再开机（内核补丁 0015） */
  private static final int REBOOT_EXIT = 99;

  private static String hostNice(int pid) {
    try (BufferedReader r = new BufferedReader(new java.io.FileReader("/proc/" + pid + "/stat"))) {
      String st = r.readLine();
      return st.substring(st.lastIndexOf(')') + 2).split(" ")[16];
    } catch (Exception e) {
      return "?";
    }
  }

  static int pidOf(Process p) {
    java.util.regex.Matcher m = java.util.regex.Pattern.compile("pid=(\\d+)").matcher(p.toString());
    return m.find() ? Integer.parseInt(m.group(1)) : 0;
  }

  /** 「允许 adb 连接」时手机本机的端口（转到虚拟机的 5555） */
  public static final int ADB_PORT = 15555;

  /**
   * 网卡一次收发多少（附加内核参数 vm.net=0|1|2，不认识的当没写）：0 = v166 那样，一帧一帧；1 = 网络程序自己切大段、一次发一批（不写就是它，内核不用变）；
   * 2 = 再让虚拟机的网卡一次收发一大段（vec0 的 vnet=1，补丁 0191；内核或网络程序不认识就自己退回一帧一帧）
   */
  static final String NET_ARG = "vm.net=";

  static int netLevel(String extra) {
    int v = 1;
    for (String a : extra.split("\\s+")) if (a.matches("vm\\.net=[012]")) v = a.charAt(NET_ARG.length()) - '0';
    return v;
  }

  /** mac 是 null：没有手机信息的老虚拟机，网络程序用它自己记着的旧地址；level 见 {@link #netLevel} */
  static List<String> netCommand(File exe, File sock, boolean adb, String mac, int level) {
    List<String> l = new ArrayList<>(Arrays.asList(exe.getPath(), sock.getPath()));
    if (mac != null) l.addAll(Arrays.asList("-mac", mac));
    if (level == 0) l.addAll(Arrays.asList("-gso", "0", "-vnet", "0", "-bulk", "0"));
    // 只听 127.0.0.1（网络程序也不认别的地址）：虚拟机里的 adbd 不要授权
    if (adb) l.addAll(Arrays.asList("-L", "127.0.0.1:" + ADB_PORT + "=192.168.127.2:5555"));
    return l;
  }

  /** 网络程序最近一次说的域名解析情况（它只在变了的时候说）；还没解析过是 null。给一键自检用 */
  private volatile String netDnsState;
  /** 在跑的网络程序；它退出了就是 null */
  private volatile Process netProc;
  /** 改上面两个时拿着：上一个网络程序的日志线程可能还没退出 */
  private final Object netLock = new Object();

  /** 启动网络程序，等它建好 socket；没有或失败时返回 null（虚拟机照样启动，只是没网）。 */
  private Process startNet(File exe, File sock, boolean adb, String mac) {
    if (!exe.exists()) {
      post("注意：这个 APK 里没有网络程序（libvmnet.so），虚拟机没有网");
      return null;
    }
    sock.delete();
    try {
      ProcessBuilder pb = new ProcessBuilder(netCommand(exe, sock, adb, mac, netLevel(extraArgs())));
      pb.redirectErrorStream(true);
      Process p = pb.start();
      synchronized (netLock) {
        netProc = p;
        netDnsState = null;
      }
      Thread t = new Thread(() -> {
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
          String line;
          while ((line = r.readLine()) != null) {
            // 一加/OPPO 的系统 libc 解析域名时往 stderr 打调试行（DNS_CACHE: ...），不是 vmnet 的日志
            if (line.isEmpty() || line.startsWith("DNS_CACHE:")) continue;
            String l = "vmnet: " + line;
            writeLog(l);
            post(l);
            if (line.contains("DHCP：给了虚拟机地址")) netLeased = true;
            int dns = line.indexOf("DNS：");
            if (dns >= 0 && !line.startsWith("手机网络", dns + 4)) {
              synchronized (netLock) {
                if (netProc == p) netDnsState = line.substring(dns + 4);
              }
            }
            if (line.contains("端口转发失败")) toast("adb 连接没开成：多半是手机的端口 " + ADB_PORT + " 被别的 App 占着。虚拟机照常上网");
          }
        } catch (IOException ignored) {
        }
        synchronized (netLock) {
          if (netProc == p) netProc = null;
        }
      }, "vmnet-log");
      t.setDaemon(true);
      t.start();
      for (int i = 0; i < 150 && !sock.exists() && p.isAlive(); i++) Thread.sleep(20);
      if (!sock.exists()) {
        post("注意：网络程序没起来" + (p.isAlive() ? "" : "（退出码 " + p.exitValue() + "）") + "，虚拟机没有网");
        p.destroy();
        return null;
      }
      return p;
    } catch (Exception e) {
      post("注意：网络程序启动失败（" + e.getMessage() + "），虚拟机没有网");
      return null;
    }
  }

  /** 往日志里记一行（界面和日志文件各一份）；VmScreen 的「帧率提示」用 */
  public void note(String msg) {
    writeLog(msg);
    post(msg);
  }

  /** 只进日志文件，不上界面 */
  void logOnly(String msg) {
    writeLog(msg);
  }

  /** 客户机的 vsync 频率（Hz）：开着机就是它现在真正的（换刷新率会变），没开机按「附加内核参数」；没写 androidboot.qemu.vsync= 就是 60 */
  public int guestVsyncHz() {
    return vm != null && refreshVm != null ? refresh.hz() : RunMode.vsyncHz(Arrays.asList(extraArgs().split("\\s+")));
  }

  // ---- 屏幕刷新率（docs/refresh-rate.md）：该多少、怎么换在 RefreshRate / GuestRefresh，这里是开机那一头 ----

  /** 打不上 hwc3 补丁的 vendor 镜像（记的是哪个文件、哪个 App 版本）；这种系统的刷新率只能开机时定 */
  private static final String FPS_NOPATCH = "fpsNoPatch", FPS_NEXT = "fpsNext.", FPS_ARG = "vm.fps.modes=", VSYNC_ARG = "androidboot.qemu.vsync=";
  /** 最近一次开机的是哪台、多大（refresh 里的状态属于它） */
  private volatile String refreshVm;
  private volatile int refreshW, refreshH;

  private String vendorKey() {
    File f = store.image.part("vendor");
    return f.length() + ":" + f.lastModified() + ":" + appVersion();
  }

  private static boolean fpsFixed(List<String> ex) {
    for (String a : ex) if (a.startsWith(VSYNC_ARG) || a.startsWith(FPS_ARG) && !a.equals(FPS_ARG + "1")) return true;
    return false;
  }

  /** 这次开机的刷新率：把模式表给渲染器，命令行里加上要加的 */
  private void refreshBoot(VmConfig c, List<String> cmd, List<String> ex, boolean gfx, int w, int h) {
    // 安全模式和 v169 一字不差：安卓 13 不带刷新率，自动也不封顶
    final boolean all = "all".equals(RunMode.finalPolicy(cmd, ex));
    android.view.Display d = PhoneScreen.main(ctx);
    float[] rates = PhoneScreen.rates(d);
    refresh.screen(rates, d == null ? 0 : d.getRefreshRate());
    int[] table = RefreshRate.table(rates);
    int how, hz = RefreshRate.BASE;
    int[] give = table;
    if (fpsFixed(ex)) {
      how = RefreshRate.FIXED;
      hz = RunMode.vsyncHz(ex);
      give = table = new int[] {hz};
    } else if (!gfx || !VmGfx.canModes()) {
      how = RefreshRate.OLD;
      give = table = new int[] {hz};
    } else if (guestApi == RefreshRate.BY_START && all) {
      how = RefreshRate.REBOOT;
      // 自动恢复换着方式再开的时候不带：高刷新率还没在这个系统上试过，开不成时别让它跟着
      if (c.refresh != 0 && doctor.off.isEmpty()) hz = RefreshRate.pick(table, c.refresh);
      else if (c.refresh > RefreshRate.BASE) note("屏幕刷新率：这次在自动恢复，先用 60 Hz");
      give = new int[] {hz};
      if (hz != RefreshRate.BASE) cmd.add(VSYNC_ARG + hz);
    } else if (guestApi > 0) {
      how = RefreshRate.GUEST;
      give = table = new int[] {hz};
    } else if (vendorKey().equals(store.prefs().getString(FPS_NOPATCH, null))) {
      how = RefreshRate.REBOOT;
      hz = c.refresh != 0 ? RefreshRate.pick(table, c.refresh) : RefreshRate.pick(table, Math.min(RefreshRate.auto(table, all), store.prefs().getInt(FPS_NEXT + c.id, RefreshRate.MAX)));
      give = new int[] {hz};
      if (hz != RefreshRate.BASE) cmd.add(VSYNC_ARG + hz);
    } else {
      how = RefreshRate.LIVE;
    }
    if (gfx && VmGfx.canModes() && !VmGfx.setDisplayModes(w, h, give, false)) {
      note("注意：渲染器不收这张显示模式表（" + w + "×" + h + "，" + RefreshRate.join(give) + "）");
      if (how != RefreshRate.FIXED) {
        if (how == RefreshRate.REBOOT) cmd.remove(VSYNC_ARG + hz);
        how = RefreshRate.OLD;
        hz = RefreshRate.BASE;
        table = new int[] {hz};
      }
    }
    if (how == RefreshRate.LIVE && table.length > 1 && !ex.contains(FPS_ARG + "1")) cmd.add(FPS_ARG + "1");
    refreshW = w;
    refreshH = h;
    refreshVm = c.id;
    refresh.boot(c.id, c.refresh, table, how, hz);
    refresh.cap(all);
    if (how == RefreshRate.REBOOT && guestApi == RefreshRate.BY_START) refresh.plain();
    if (how == RefreshRate.GUEST && guestApi == RefreshRate.BY_START) refresh.needFast();
    SystemImport s = store.gsiOf(c);
    // 定的、放的都是 OPLUS 自己的设置；别家的和原版一样只写 min / peak_refresh_rate
    if (s != null && s.rom() != null && s.rom().oplus()) refresh.maker(store.prefs().getBoolean(GuestRefresh.PIN_PREF, true), store.prefs().getBoolean(GuestRefresh.ADOPT_PREF, true), store.prefs().getBoolean(GuestRefresh.HOLD_PREF, true));
  }

  /** vinit 的一行：hwc3 的补丁打上了没有 */
  private void refreshLine(String line) {
    int at = line.indexOf("vinit: fps patch ");
    if (at < 0) return;
    boolean ok = line.startsWith("ok", at + 17);
    if (!refresh.patched(ok)) return;
    // 合成服务还没起来：给它一种就好，不然它会看到几种一样快的
    VmGfx.setDisplayModes(refreshW, refreshH, new int[] {RefreshRate.BASE}, true);
    store.prefs().edit().putString(FPS_NOPATCH, vendorKey()).apply();
    note("屏幕刷新率：这个系统的合成服务打不上补丁（" + line.substring(at + 17).trim() + "），不能边开边换；下次开机按选的来");
  }

  /** vinit 说图层直接在手机上合成的补丁打上了：渲染器那一半也打开，下一帧起算 */
  private void composeLine(String line) {
    if (line.contains("vinit: compose patch ok")) VmGfx.tune("one_go", 1);
  }

  /** 手机屏幕的情况：画面页在前台时跟着报（界面线程） */
  void phoneScreen(android.view.Display d, boolean front) {
    if (d != null) refresh.phone(PhoneScreen.rates(d), d.getRefreshRate(), front);
    phoneVsync.kick();  // 刷新率可能变了
  }

  /** 换这台的刷新率；开着就马上生效 */
  public void setRefresh(VmConfig c, int hz) {
    c.refresh = hz;
    c.save();
    if (c.id.equals(refreshVm)) refresh.setting(hz);
    else changed();
  }

  RefreshRate.View refreshView(VmConfig c) {
    if (c.id.equals(refreshVm) && isRunning(c)) return refresh.view(vm != null);
    RefreshRate r = new RefreshRate();
    r.setting(c.refresh);
    int api = store.apiOf(c);
    boolean all = wantsCohostAll(), start = api == RefreshRate.BY_START && all;
    r.cap(all);
    r.plain(start);
    android.view.Display d = PhoneScreen.main(ctx);
    r.phone(PhoneScreen.rates(d), d == null ? 0 : d.getRefreshRate(), false, 0);
    RefreshRate.View v = new RefreshRate.View();
    v.setting = c.refresh;
    v.want = r.want();
    v.choices = r.choices();
    v.needFast = api == RefreshRate.BY_START && !all;
    if (fpsFixed(Arrays.asList(extraArgs().split("\\s+")))) v.how = RefreshRate.FIXED;
    else if (start) {
      v.how = RefreshRate.REBOOT;
      v.plain = true;
    } else if (api > 0) v.how = RefreshRate.GUEST;
    else if (vendorKey().equals(store.prefs().getString(FPS_NOPATCH, null))) v.how = RefreshRate.REBOOT;
    return v;
  }


  public String extraArgs() {
    return store.prefs().getString("extraArgs", "").trim();
  }

  public int runMode() {
    return store.prefs().getInt("runMode", 0) == 1 ? 1 : 0;
  }

  public void setRunMode(int m) {
    store.prefs().edit().putInt("runMode", m == 1 ? 1 : 0).apply();
  }

  public int bootMode() {
    return bootMode;
  }

  /** 现在跑的这次开机用的模式和选项不一样（选项下次开机才生效） */
  public boolean runModeStale() {
    return vm != null && runMode() != bootMode && !recoverySafe(current);
  }

  /** 选的是快速模式，自动恢复却让这台先用安全模式：以后每次都这样，不是等下次开机就生效 */
  boolean recoverySafe(VmConfig c) {
    return c != null && runMode() == 1 && RunMode.policy(Arrays.asList(extraArgs().split("\\s+"))) == null && recoveryNow(c).contains(BootDoctor.Remedy.SAFE);
  }

  boolean wantsCohostAll() {
    return RunMode.wantsCohostAll(runMode(), Arrays.asList(extraArgs().split("\\s+")));
  }

  /** 这次开机要不要进 KernelSU 安全模式：开关取走就写回关掉，哪怕这次用不上（不然哪天忽然生效，模块全停了） */
  private boolean takeKsuSafe(File dir, boolean gfx) {
    if (!store.prefs().getBoolean(KsuSafeBoot.PREF, false)) return false;
    store.prefs().edit().putBoolean(KsuSafeBoot.PREF, false).apply();
    String why = BootLoader.patchedFamily(dir) == null ? "这台的 init_boot 里没有 KernelSU" : !gfx ? "渲染器没起来，按键送不进去" : null;
    note(why == null ? "KernelSU 安全模式：这次开机会替你按三下音量下（只这一次，开关已自动关掉）" : "这次不进 KernelSU 安全模式：" + why);
    if (why != null) toast("这次不进 KernelSU 安全模式：" + why);
    return why == null;
  }

  /**
   * 挂哪些盘：有哪些分区就挂哪些（只读），最后是 /data 和 init_boot；vinit 按 vm.disks 里的名字认，不看第几个。
   * GSI 的 system 里自带 product 和 system_ext，不挂这两个盘。user 版 GSI 的 init 会强制打开 SELinux，
   * 内核参数 selinux_permissive=1 让它保持宽容模式（内核补丁 0018），和原版一样；老系统也带着，多一道保险。
   * 这台选了严格时由 {@link SelinuxMode#apply} 去掉。
   * 都带 d：不许内核把文件开头当成 COW 文件头去认。/data 和 init_boot 里写什么由虚拟机说了算，导入的系统是别人给的，
   * 不带的话它们能在开头写一个文件名，让内核去开 App 的别的文件。
   */
  static List<String> diskArgs(AndroidImage image, SystemImport gsi, File userdata, File initBoot) {
    RomSlot rom = gsi == null ? null : gsi.rom();
    if (rom != null) return romDisks(image, gsi, rom, userdata, initBoot);
    List<File> ro = new ArrayList<>();
    if (gsi == null) for (String p : AndroidImage.PARTS) ro.add(image.part(p));
    else if (gsi.ownVendor()) for (String p : gsi.parts()) ro.add(gsi.part(p));
    else ro.addAll(Arrays.asList(gsi.system(), image.part("vendor"), image.part("system_dlkm")));
    List<String> l = new ArrayList<>();
    StringBuilder names = new StringBuilder("vm.disks=");
    int n = 0;
    for (File f : ro) {
      l.add("ubd" + n++ + "rd=" + f.getPath());
      names.append(f.getName().replace(".img", "")).append(',');
    }
    l.add("ubd" + n++ + "d=" + userdata.getPath());
    l.add("ubd" + n + "d=" + initBoot.getPath());
    l.add(names + "userdata,init_boot");
    if (gsi != null) l.add("selinux_permissive=1");
    return l;
  }

  /**
   * 厂商系统的盘：包里的分区都在，vendor 是原版的；不带 system_dlkm。包里没有 VNDK 34 或 hwservicemanager 的，把安卓 14 原版的
   * system.img 也挂上，vinit 从里面拿；它在 vm.disks 里不能也叫 system。my_* 挂在哪由 /rom/plan 说（{@link RomSlot#plan}）。
   */
  private static List<String> romDisks(AndroidImage image, SystemImport gsi, RomSlot rom, File userdata, File initBoot) {
    List<String> names = new ArrayList<>(), files = new ArrayList<>();
    for (String p : rom.names()) {
      names.add(p);
      files.add(gsi.part(p).getPath());
      if (!p.equals("system")) continue;
      names.add("vendor");
      files.add(image.part("vendor").getPath());
    }
    if (rom.needsBase()) {
      names.add(RomSlot.VNDK_DISK);
      files.add(image.part("system").getPath());
    }
    int ro = names.size();
    names.addAll(Arrays.asList("userdata", "init_boot"));
    files.addAll(Arrays.asList(userdata.getPath(), initBoot.getPath()));
    List<String> l = new ArrayList<>();
    for (int i = 0; i < files.size(); i++) l.add("ubd" + i + (i < ro ? "rd=" : "d=") + files.get(i));
    l.add("vm.disks=" + TextUtils.join(",", names));
    l.add("selinux_permissive=1");
    return l;
  }

  /**
   * 正在用的应用先排上核，默认开。vinit 给 top-app 四倍的份额，开机完成后再留四分之一的核不给别的应用和系统服务用；内核让份额大的一醒就能接手，不等别人那一片跑完（补丁 0204）；
   * 一片是 2.8 毫秒，调度时钟原来 4 毫秒才走一格，要换成准的（补丁 0200）。核没排满时谁也不让谁。
   * um_fifo_ui（补丁 0210）：正在用的应用的主线程和画图线程成了实时线程，完全不排队；上面几样还管着它别的线程，和不认这个开关的系统。
   * 同一个参数还让 KernelSU 模块的脚本在开机完成时进后台组，不占留出来的核；没装 KernelSU 的没有这一样
   */
  static final String TOP_SHARE_PREF = "topShare", TOP_SHARE_TITLE = "应用优先用核", TOP_SHARE_ARG = "vm.topshare";
  static final List<String> TOP_SHARE_ARGS = Arrays.asList(TOP_SHARE_ARG + "=4096", "um_wake_heavy=1", "um_sched_clock=1", "um_fifo_ui=1");

  /** 「这次带没带」那一行（{@link Carried}）。cmd 是最后的命令行，看它有没有；没有的说为什么 */
  private String carried(VmConfig c, boolean maker, boolean selftest, boolean gfx, int accels, String noBuzz, List<String> cmd) {
    BootDoctor d = doctor;
    android.content.SharedPreferences p = store.prefs();
    boolean all = "all".equals(RunMode.policy(cmd));
    String test = selftest ? "GPU 自检那次不带" : trialBoot ? "自己试的那几次不带" : d.measured ? "测速、对比、实验室开的那几次不带" : null;
    String mode = all ? null : "只在同址模式里带";
    // 记着的办法以后每次都用，说清楚怎么才会再带上
    String back = d.off.isEmpty() ? null : "自动恢复让这台这样开，点「按原来的方式再试」才会再带";
    String accel = Carried.first(mode, d.off.contains(BootDoctor.Remedy.ACCEL) ? back : null, selftest || trialBoot ? test : null);
    Carried l = new Carried();
    if (quickBoot(c, d)) l.add("第一次用快速模式", true, null);
    if (maker) l.add("厂商系统自己那份通用加速", RunMode.hasKey(cmd, RunMode.argKey(RunMode.TUNE_ARGS.get(0))), Carried.first(accel, "附加内核参数里写了别的"));
    else l.add(CommonTune.TITLE, tune.active(), Carried.first(accel, tune.on() ? "启动参数太长" : tune.autoOff() ? "以前出过错，自动关掉了" : "开关关着"));
    l.add("同址加速" + (accels > 0 ? " " + accels + " 项" : ""), accels > 0, Carried.first(accel, "开关没开"));
    if (direct.mode() != 0) l.add(RunMode.DIRECT_TITLE, RunMode.hasKey(cmd, RunMode.DIRECT_ARG), Carried.first(accel, "没准备好，原因见摘要里它自己那一节"));
    l.add(MemCap.TITLE, RunMode.hasKey(cmd, MemCap.ARG), !p.getBoolean(MemCap.PREF, true) ? capBad.off() != null ? "以前没开好，自动关掉了" : "开关关着"
        : Carried.first(accel, test, maker || boost.stock() ? "附加内核参数里关了" : "原版没打开新加速"));
    l.add("新加速" + (boost.now() > 0 ? "第 " + boost.now() + " 档" : ""), boost.now() > 0, Carried.first(accel, boost.level() == 0 ? "开关没开" : maker ? null : "原版没打开"));
    // 跟着手机走的几样：厂商系统另外要过 MakerExtras 那一关
    java.util.function.IntFunction<String> sw = bit -> Carried.first(test, maker ? Carried.first(mode, extras.allowed(c, bit) ? null : DROPPED) : null);
    l.add(PhoneVsync.TITLE, "1".equals(RunMode.knobValue(cmd, VSYNC_KEY)), !p.getBoolean(PhoneVsync.PREF, true) ? "开关没开" : Carried.first(sw.apply(MakerExtras.VSYNC), mode, back, !gfx || !VmGfx.canVsync() ? "图形渲染器不支持" : "附加内核参数里写了别的"));
    l.add(RunMode.JIT_TITLE, RunMode.hasKey(cmd, RunMode.JIT_ARG), bpfJit() == 0 ? "开关没开" : Carried.first(sw.apply(MakerExtras.JIT), back));
    l.add(GuestDefaults.BATTERY_TITLE, RunMode.hasKey(cmd, GuestDefaults.BATTERY_ARG), !wantsBattery() ? "开关没开" : Carried.first(sw.apply(MakerExtras.BATTERY), d.off.contains(BootDoctor.Remedy.BATTERY) ? back : null, leftOut(GuestDefaults.BATTERY_ARG) ? "启动参数太长" : "读不到手机的电量"));
    l.add(SfTiming.TITLE, !SfTiming.off(cmd), !p.getBoolean(SfTiming.PREF, false) ? "开关没开" : Carried.first(sw.apply(MakerExtras.SF), mode, back, !d.tried.isEmpty() ? "这次在自动恢复" : null, leftOut(SfTiming.ARG) ? "启动参数太长" : "刷新率不高于 " + SfTiming.MIN_HZ + "，或者不到安卓 14"));
    java.util.function.IntFunction<String> trying = bit -> Carried.first(sw.apply(bit), mode, back, !d.tried.isEmpty() ? "这次在自动恢复" : null, "启动参数太长");
    l.add(TOP_SHARE_TITLE, !"0".equals(Carried.first(RunMode.knobValue(cmd, TOP_SHARE_ARG), "0")), !p.getBoolean(TOP_SHARE_PREF, true) ? "开关没开" : trying.apply(MakerExtras.TOP));
    l.add(VmGfx.ONE_GO_TITLE, "1".equals(RunMode.knobValue(cmd, COMPOSE_KEY)), !VmGfx.oneGo ? "开关没开" : trying.apply(MakerExtras.COMPOSE));
    l.add(HwVideo.Say.TITLE + "（" + HwVideo.names(video.now() == 0 ? HwVideo.ALL : video.now()) + "）", video.now() != 0, Carried.first(videoNo, "原因见「视频解码」那行"));
    l.add("传感器", dev.mask != 0, !DevHub.REAL.equals(c.sensors) ? "这台没打开" : Carried.first(sw.apply(MakerExtras.SENSORS), test, back, leftOut("vm.sensors") ? "启动参数太长" : "手机没有，或者图形渲染器不支持"));
    l.add("相机", cam.lens != 0, CamHub.OFF.equals(c.camera) ? "这台没打开" : Carried.first(sw.apply(MakerExtras.CAMERA), test, back, leftOut("vm.camera") ? "启动参数太长" : !CamHub.works(guestApi) ? "这个安卓版本不支持" : "手机没有，或者图形渲染器不支持"));
    l.add("震动", RunMode.hasKey(cmd, VibHub.ARG), Carried.first(test, back, noBuzz, "启动参数太长"));
    l.add(RKP_TITLE, "0".equals(RunMode.knobValue(cmd, RKP_ARG)), !p.getBoolean(RKP_PREF, true) ? "开关没开" : trying.apply(MakerExtras.RKP));
    l.add(Parts.TITLE, partsOn, partsNo);
    l.add("自动内存" + (c.memMb == 0 ? " " + store.memMb(c) + " MB" : ""), c.memMb == 0, "自己选了 " + c.memMb + " MB");
    return l.line();
  }

  private String bootKernel(VmConfig c, File kernel, File initrd, File userdata, String gfxSock, File netSock,
      String sndSock, SystemImport gsi, int guestW, int guestH, boolean gpu, BootDoctor doctor, Retry r) throws Exception {
    AndroidImage image = store.image;
    File dir = c.dir;
    phone.stop();  // 虚拟机里重启时也走到这：等这次开完机再重新送
    ksuGreeted = false;
    // 两个一次性的选项（另一个是下面的 bpfSkip）记在 doctor 上：没到桌面自动再开时还要带，不然就不是用户要的那次开机了
    doctor.ksuSafe |= takeKsuSafe(dir, gfxSock != null);
    ksuSafe.arm(doctor.ksuSafe && !doctor.off.contains(BootDoctor.Remedy.RAMDISK));
    List<String> cmd = new ArrayList<>(Arrays.asList(
        kernel.getPath(),
        "mem=" + store.memMb(c) + "M",
        "ncpus=" + Math.max(1, Math.min(c.cpus, VmStore.KERNEL_MAX_CPUS)),
        "initrd=" + initrd.getPath(),
        "reboot_exit"));
    cmd.addAll(diskArgs(image, gsi, userdata, BootLoader.initBoot(dir)));
    cmd.addAll(Arrays.asList(
        "androidboot.hardware=ranchu",
        "androidboot.selinux=permissive",
        "androidboot.logcat=*:S",
        "androidboot.serialno=" + Identity.oldSerial(c.id),
        "printk.devkmsg=on",
        "con=null",
        "con0=fd:0,fd:1",
        "hostfs=" + shareDir().getPath(),
        "seccomp=on",
        // 屏幕密度：模拟器镜像里没设，安卓按 160 算。跟随手机时和手机同 dp 宽度；预设 720×1280 用 320（360dp 宽）
        "vm.prop.ro.sf.lcd_density=" + VmStore.autoDpiForWidth(c, guestW),
        // 导航栏：模拟器靠这个属性打开（0 = 没有实体键、显示导航栏）
        "vm.prop.qemu.hw.mainkeys=0"));
    final RomSlot rom = gsi == null ? null : gsi.rom();
    final Identity id = bootId;
    if (id != null) cmd.remove("androidboot.serialno=" + Identity.oldSerial(c.id));  // 在 /id/props 里；命令行先设，带着文件就盖不住了
    if (rom != null) cmd.addAll(rom.bootArgs(VmStore.autoDpiForWidth(c, guestW)));
    if (gfxSock != null) {
      cmd.add("goldfish_pipe=" + gfxSock);
      cmd.add("androidboot.opengles.version=196608");
    }
    if (netSock != null) cmd.add("vec0:transport=bess,dst=" + netSock.getPath() + ",mac=" + (id == null ? Identity.OLD_MAC : id.get(Identity.Field.MAC)) + (netLevel(bootExtra) == 2 ? ",vnet=1" : ""));
    cmd.addAll(VmSound.args(sndSock, Arrays.asList(bootExtra.split("\\s+"))));  // 声卡 vmsnd（补丁 0080）
    if (store.prefs().getBoolean("cohostTest", false)) cmd.addAll(Arrays.asList(COHOST_TEST_ARGS.split(" ")));
    // GPU 转发自检（G2，开发者选项里的一次性开关）：本次开机用同址模式、vinit 跑 /kgslpt-selftest、跑完关机；开关立刻写回关掉，
    // 所以哪怕这次开机失败，下次也是正常开机。附加内核参数里自己写了 cohost= 的照旧按它走（那时自检会得到 SKIP）
    boolean gpuSelftest = store.prefs().getBoolean("gpuSelftest", false);
    if (gpuSelftest) {
      store.prefs().edit().putBoolean("gpuSelftest", false).apply();
      cmd.add("vm.gpu.selftest=only");
      cmd.add("kgslpt=1");  // 内核侧开关（默认关）：只有自检 / 直通模式才让 /dev/kgsl-3d0 转发和 /proc/kgslpt-test 出现
    }
    // 运行模式：安全模式什么都不加；同址模式补 kimage/cohost_layout/cohost，附加内核参数里写了的 key 不补
    List<String> ex = Arrays.asList(bootExtra.split("\\s+"));
    final int bm = gpuSelftest ? 1 : bootMode;  // 本次开机实际用的运行模式（字段 bootMode 不动）
    int n0 = cmd.size();
    RunMode.inject(bm, cmd, ex);
    List<String> injected = new ArrayList<>(cmd.subList(n0, cmd.size()));
    partsBoot(c, gpuSelftest, rom != null, cmd, ex);
    // GSI 应急（开发者选项，默认关，不会自动打开）：跳过 init 里的 exec_start bpfloader。不是修复：没有 bpf map / prog，联网多半不可用
    // 一次性：只管这一次开机，取走就写回关掉（和 gpuSelftest 一样）。它对所有虚拟机生效，A14 的 bpfloader 也会被跳过，不能留着；
    // GSI 要连续几次都跳过，在附加内核参数里写 vm.bpf_skip=1（那个是这台机器自己的、一直有效）
    if (store.prefs().getBoolean("bpfSkip", false)) {
      store.prefs().edit().putBoolean("bpfSkip", false).apply();
      doctor.bpfSkip = true;
    }
    RunMode.injectBpfSkip(doctor.bpfSkip, cmd, ex);
    // 自己试的那几次也不带：还在试的加速、还内存都不带，出了事只会是系统自己的。厂商系统平常就带的（injectTune）照带
    boolean noAccel = gpuSelftest || trialBoot || doctor.off.contains(BootDoctor.Remedy.ACCEL);
    // fork 实验（开发者选项，默认关，内核命令行，不用重编）：spawn 握手自旋 + spawner 绑最快核（补丁 0076）、同址 mm 宿主 mmap 批量（补丁 0077）
    RunMode.injectKnobs(store.prefs().getBoolean("forkTune", false), RunMode.FORK_SPIN_ARGS, cmd, ex);
    RunMode.injectKnobs(store.prefs().getBoolean("forkPin", false), RunMode.FORK_PIN_ARGS, cmd, ex);
    RunMode.injectKnobs(!noAccel && store.prefs().getBoolean("tlbBatch", false), RunMode.TLB_BATCH_ARGS, cmd, ex);
    // 只同步改过的页（v129 的修复，默认开）：关掉时告诉内核照旧整段同步；不是同址模式就不带。它不是加速，出问题时不会自动关
    RunMode.injectSyncOff(store.prefs().getBoolean(RunMode.SYNC_PREF, true), cmd, ex);
    // 跟着手机的刷新、编译 bpf 程序、虚拟电池：平常开机才带。厂商系统另外只在同址模式里带，没开成就先放下（MakerExtras）
    final boolean everyday = everyday(doctor, gpuSelftest), switches = everyday && (rom == null || "all".equals(RunMode.finalPolicy(cmd, ex)));
    final java.util.function.IntPredicate may = bit -> rom == null || extras.allowed(c, bit);
    if (rom != null && everyday && !extras.allowed()) note(MakerExtras.TAG + extras.off());
    // 编译 bpf 程序（开发者选项，默认关）：出了问题自动恢复会先去掉它
    int jit = !switches || !may.test(MakerExtras.JIT) || doctor.off.contains(BootDoctor.Remedy.JIT) ? 0 : bpfJit();
    RunMode.injectKnobs(jit > 0, Arrays.asList(RunMode.JIT_ARG + "=" + RunMode.JIT_VALUES[jit]), cmd, ex);
    // 同址加速（开发者选项，默认关）：最后真是 cohost=all 才补。GPU 转发自检那次不带，免得结果说不清是谁的
    List<String> accel = noAccel ? new ArrayList<>() : RunMode.injectAccel(k -> store.prefs().getBoolean(k, false), cmd, ex);
    // 系统文件直接映射（开发者选项，默认关）：准备好了、核对过了才带。放进 accel 是给同址保护看的：到了桌面却丢过进程，和加速一起关
    if (direct.inject(c, gpuSelftest ? "GPU 转发自检不带它" : trialBoot ? "自己试的这几次不带还在试的加速"
        : doctor.off.contains(BootDoctor.Remedy.DIRECT) ? "自动恢复这次没带它" : noAccel ? "自动恢复这次不带同址加速" : null, cmd, ex)) accel.add(RunMode.DIRECT_TITLE);
    refreshBoot(c, cmd, ex, gfxSock != null, guestW, guestH);
    // 跟着手机的 vsync（开发者选项，默认开）：自动恢复、自检、测速那几次、安全模式不带；自己写了 vm.vsync= 的听他的
    boolean vsyncGiven = false;
    for (String x : ex) vsyncGiven |= x.startsWith(PhoneVsync.ARG);
    if (!vsyncGiven && gfxSock != null && VmGfx.canVsync() && switches && may.test(MakerExtras.VSYNC) && asUsual(doctor.off, rom != null)
        && "all".equals(RunMode.finalPolicy(cmd, ex)) && store.prefs().getBoolean(PhoneVsync.PREF, true)) cmd.add(PhoneVsync.ARG + "1");
    // 新加速、压缩内存、随时归还：选了档就管厂商系统，原版的要另外打开
    final boolean boosted = !noAccel && (rom != null || boost.stock());
    if (gpu) RunMode.injectKnobs(true, GpuPass.args(vmbufSock().getPath(), c.gpuSkiaVk, gpuAdreno != null), cmd, ex);
    final MemCap.Plan cap = memCap(c, boosted && everyday, gpu, cmd, ex);
    if (RunMode.injectZram(cap != null || boosted && store.prefs().getBoolean(RunMode.ZRAM_PREF, false), store.memMb(c), cmd, ex))
      note(RunMode.ZRAM_TITLE + "：开着。建成了没有，看内核日志里「vinit: 压缩内存」那行；用了多少，看 cohost: profile mem2 的 swap");
    else if (RunMode.zramOdd(ex)) note("附加内核参数里的 " + RunMode.ZRAM_ARG + " 要写 1–16384 的整数（MB），或者 0 不用：这次没建");
    RunMode.injectKnobs(rom != null || store.prefs().getBoolean("verboseBoot", false), RunMode.VERBOSE_LOG_ARGS, cmd, ex);
    // 厂商系统开不成不会自动换方式（BootDoctor.trial），怀疑是这几个惹的，就用安全模式开，或者在附加内核参数里写同名的关掉
    if (rom != null && (!noAccel || trialBoot)) RunMode.injectTune(cmd, ex);
    String bn = boost.boot(boosted, rom != null, cmd, ex);
    if (bn != null) note(bn);
    File memCtl = MemFlow.file(dir);
    // 和上一行一样只在同址模式：安全模式要的就是什么都不多做
    if (boosted && "all".equals(RunMode.finalPolicy(cmd, ex)) && (cap != null || store.prefs().getBoolean(MemFlow.PREF, false))) {
      MemFlow.prepare(memCtl);
      RunMode.injectKnobs(true, MemFlow.args(memCtl), cmd, ex);
      if (cap != null) RunMode.injectKnobs(true, Arrays.asList(MemCap.ARG + "=" + cap.hold()), cmd, ex);
    }
    if (capSay != null) note(MemCap.TITLE + "：" + capSay);
    capSay = null;
    // 手机宽裕、一点也没扣的那次不算它的：没开好多半是别的
    if (cap != null && cap.hold() > 0) capBad.begin(1);
    else capBad.without();
    if (cap != null) note(MemCap.TITLE + "：给 " + cap.mem + " MB，先用 " + cap.use + "，以后有余量再放开" + (cap.lines == null ? "" : "；整个 App 的线：前台 " + cap.lines.front + "、后台 " + cap.lines.back + (cap.lines.game ? "；已加入游戏助手，前台最多用到 " + Math.min(cap.mem, MemCap.GAME_MB) : "")) + (cap.strict > 0 ? "；手机内存不够关过，给手机多留 " + cap.strict * MemCap.STRICT_MB : ""));
    // 内核默认把 stub 写进 memfd 再 exec；有的系统（例如更新后的 Android 16）会拒绝 exec memfd，
    // 日志里就是「stub is gone」。stub 的副本随 APK 装在原生库目录，内核直接从文件 exec 它，两边都能走。
    // 想退回 memfd 方式：在「附加内核参数」里写 stub_exe=memfd（这个词只给 App 看，不会传给内核）
    File stubExe = kernPrev != null ? kernPrev.stub : nativeLib(KernelTrust.STUB);
    boolean stubArgGiven = false;
    for (String a : bootExtra.split("\\s+")) if (a.startsWith("stub_exe=")) stubArgGiven = true;
    if (stubExe.isFile() && !stubArgGiven) cmd.add("stub_exe=" + stubExe.getPath());
    // 宿主看门狗：进程被冻结/限速时内核会打 "cohost: watchdog: host paused N s"，分清是宿主晾着还是客户机自己卡住
    boolean wdGiven = false;
    for (String a : bootExtra.split("\\s+")) if (a.startsWith("cohost_watchdog=")) wdGiven = true;
    if (!wdGiven) cmd.add("cohost_watchdog=30");
    List<String> opt = new ArrayList<>();
    // 「分块画」选了关也走它（带 sysmem）。排在最前面：启动参数太长时先放它，那是画面不对时的退路
    String words = gpu ? GpuPass.bootDebug(gpuDebug(), c.gpuTileOff) : "";
    if (!words.isEmpty()) opt.add(GpuPass.DEBUG_KEY + "=" + words);
    if (netSock != null && c.adbForward) opt.add("vm.prop.service.adb.tcp.port=5555");
    // 给合成服务多留一个周期（开发者选项，默认关）。原版和厂商系统都带，厂商系统没开成就先放下（MakerExtras）；自己试、自检、测速、自动恢复和安全模式不带。
    // 「原样再开」那次也不带（它只记在 tried 里）：合成服务要是因为这个中止，自动恢复就只会原样再开一次
    sf.boot();
    boolean retry = !asUsual(doctor.off, rom != null) || !asUsual(doctor.tried, rom != null);
    String depth = SfTiming.arg(store.prefs().getBoolean(SfTiming.PREF, false) && everyday && may.test(MakerExtras.SF)
        && gfxSock != null && "all".equals(RunMode.finalPolicy(cmd, ex)), guestApi, SfTiming.top(refresh.view(true)));
    if (depth != null && retry) note(SfTiming.TITLE + "：这次在自动恢复，不带它。这样能开、平常又开不了，就把它关掉");
    else if (depth != null) opt.add(depth);
    // 「应用优先用核」：默认开，带不带和上面那个一样的规矩
    if (store.prefs().getBoolean(TOP_SHARE_PREF, true) && everyday && may.test(MakerExtras.TOP) && "all".equals(RunMode.finalPolicy(cmd, ex))) {
      if (!retry) opt.addAll(TOP_SHARE_ARGS);
      else note(TOP_SHARE_TITLE + "：这次在自动恢复，不带。这样能开、平常又开不了，就关掉");
    }
    // 不去远程领认证密钥：虚拟机领不到，不带的话系统每次都要等它失败。规矩和上面的一样
    if (store.prefs().getBoolean(RKP_PREF, true) && everyday && !retry && may.test(MakerExtras.RKP) && (gsi == null || !gsi.ownVendor()) && "all".equals(RunMode.finalPolicy(cmd, ex))) opt.add(RKP_ARG + "=0");
    // 图层直接在手机上合成：默认开，带不带也是那样的规矩。看进程起来时的开关，渲染器那一半也是那时定的
    if (VmGfx.oneGo && everyday && !retry && may.test(MakerExtras.COMPOSE) && gfxSock != null && "all".equals(RunMode.finalPolicy(cmd, ex))) {
      opt.add(VmGfx.COMPOSE_ARG + "1");
      opt.add(VmGfx.VIDEO_ARG + "1");
      // 合成不干等显卡：GPU 直通才有这种栅栏；上面那个没带上的话，vinit 也不打它
      if (gpu) opt.add(VmGfx.FENCE_ARG + "1");
    }
    // 视频硬件解码：默认开，带不带还是那样的规矩，另外要手机和这个系统都有解码的那一头
    videoNo = Carried.first(!video.on() ? HwVideo.Say.OFF : null, gpuSelftest ? "GPU 自检那次不带" : !everyday ? "测速、对比、自己试的那几次不带" : null,
        !"all".equals(RunMode.finalPolicy(cmd, ex)) ? HwVideo.Say.SAFE : null, !may.test(MakerExtras.MEDIA) ? DROPPED : null, retry ? "这次在自动恢复" : null,
        gfxSock == null ? "图形渲染器没起来" : !VmGfx.canMedia() ? HwVideo.Say.OLD_LIB : null, gsi != null && gsi.ownVendor() ? HwVideo.Say.OWN_VENDOR : null);
    List<HwVideo.Dec> codecs = HwVideo.look();
    List<String> videoArgs = HwVideo.args(video.want(videoNo, codecs));
    // 这一项只能走命令行：init 没看到它就先设成 unknown，文件盖不住
    if (id != null && rom == null && !id.get(Identity.Field.BOOTLOADER).isEmpty()) opt.add("androidboot.bootloader=" + id.get(Identity.Field.BOOTLOADER));
    if (store.prefs().getBoolean(GuestDefaults.PREF_LOCALE, true)) {
      opt.addAll(GuestDefaults.localeProps(Words.phone(ctx), java.util.TimeZone.getDefault().getID()));
    }
    if (switches && may.test(MakerExtras.BATTERY) && !doctor.off.contains(BootDoctor.Remedy.BATTERY) && wantsBattery()) {
      GuestDefaults.Battery b = PhoneSync.read(ctx);
      if (b != null) opt.add(GuestDefaults.BATTERY_ARG + "=" + b.withCharge(PhoneSync.charge(ctx)).line());
    }
    // 传感器：用户给这台打开了才有。自动恢复、测速那几次不带；厂商系统还只在同址模式里带，没开成就先放下（MakerExtras），安全模式的命令行不变
    final boolean asks = switches && asUsual(doctor.off, rom != null);
    int sensors = !asks || !may.test(MakerExtras.SENSORS) || gfxSock == null || !VmGfx.canDevices() ? 0 : dev.maskFor(c);
    if (sensors != 0 && guestApi != 29) opt.add("vm.sensors=1");  // vinit 装上 vmsens.so；安卓 10 的驱动不用它
    // 相机也一样：vinit 看到它才留着虚拟机里的相机驱动
    int lens = !asks || !may.test(MakerExtras.CAMERA) || gfxSock == null || !VmGfx.canCamera() ? 0 : cam.lensFor(c, guestApi);
    if (lens != 0) opt.add(CamHub.arg(lens));
    // 振动：开关关着也带，开着虚拟机时能马上打开。安卓 10 的振动服务是另一种，换不了。
    // 厂商系统也带：不能问 doctor.noRetry()，它对厂商系统一直是真的（BootDoctor.trial），v169 就因为这个在厂商系统里一下也不振
    String noBuzz = VibHub.whyNot(gpuSelftest, trialBoot, doctor.measured, !doctor.off.isEmpty(), gfxSock != null, gfxSock != null && VmGfx.canVib(), guestApi), buzz = noBuzz == null ? vib.arg() : null;
    if (noBuzz == null && buzz == null) noBuzz = "手机没有马达";
    // v169 在厂商系统里一直没带它；安全模式要和 v169 一字不差，是厂商系统开不成时用户自己换过去的退路
    if (buzz != null && rom != null && !"all".equals(RunMode.finalPolicy(cmd, ex))) {
      buzz = null;
      noBuzz = "厂商系统只在同址模式里带";
    }
    if (buzz != null) opt.add(buzz);
    WifiSet air = netSock == null ? null : wifiPlan(c, gpuSelftest, doctor);
    wifiAt = netSock == null ? null : new WifiAt(c.id, c.wifi.copy(), store.wifiByDefault(c), store.wifiApi(c));
    List<String> airArgs = air == null ? new ArrayList<>() : air.args();
    opt.addAll(airArgs);
    opt.addAll(videoArgs);  // 最后：放不下时先放下它，虚拟机自己会解
    List<String> noRoom = GuestDefaults.addOptional(opt, cmd, ex);
    // 没放进去的就当没有：不然虚拟机里列着传感器却永远没有数据
    leftOut = noRoom;
    if (air != null && !java.util.Collections.disjoint(noRoom, airArgs)) {
      cmd.removeAll(airArgs);
      air = null;
      wifiNo = "启动参数太长，放不下";
    }
    if (!VmGfx.setMedia(video.boot(cmd, ex, codecs, rom == null, videoNo), video.live()) && video.now() != 0) note(HwVideo.TAG + "渲染器没收下解码器的名单，视频放不出来就把「" + HwVideo.Say.TITLE + "」关掉再开机");
    logOnly(HwVideo.TAG + "这次" + video.planned());
    if (videoSay != null) note(HwVideo.TAG + videoSay);
    videoSay = null;
    if (rom != null) extras.begin(c, !switches ? 0 : (vsyncGiven || !RunMode.hasKey(cmd, VSYNC_KEY) ? 0 : MakerExtras.VSYNC)
        | (jit == 0 || RunMode.hasKey(ex, RunMode.JIT_ARG) ? 0 : MakerExtras.JIT) | (RunMode.hasKey(ex, SfTiming.ARG) || !RunMode.hasKey(cmd, SfTiming.ARG) ? 0 : MakerExtras.SF)
        | (RunMode.hasKey(ex, TOP_SHARE_ARG) || !RunMode.hasKey(cmd, TOP_SHARE_ARG) ? 0 : MakerExtras.TOP)
        | (RunMode.hasKey(ex, COMPOSE_KEY) || !RunMode.hasKey(cmd, COMPOSE_KEY) ? 0 : MakerExtras.COMPOSE)
        | (video.mine() == 0 ? 0 : MakerExtras.MEDIA) | (partsOn ? MakerExtras.PARTS : 0)
        | (sensors == 0 || RunMode.hasKey(ex, "vm.sensors") || !RunMode.hasKey(cmd, "vm.sensors") ? 0 : MakerExtras.SENSORS)
        | (lens == 0 || RunMode.hasKey(ex, "vm.camera") || !RunMode.hasKey(cmd, "vm.camera") ? 0 : MakerExtras.CAMERA)
        | (RunMode.hasKey(ex, RKP_ARG) || !RunMode.hasKey(cmd, RKP_ARG) ? 0 : MakerExtras.RKP)
        | (RunMode.hasKey(ex, GuestDefaults.BATTERY_ARG) || !RunMode.hasKey(cmd, GuestDefaults.BATTERY_ARG) ? 0 : MakerExtras.BATTERY));
    else extras.begin(c, 0);
    String tn = tune.boot(rom == null && !noAccel, store.prefs().getBoolean("accelWait", false), store.memMb(c), guestApi, cmd, ex);
    if (tn != null) note(tn);
    if (air != null) cmd.replaceAll(a -> a.startsWith("vec0:transport=bess,") ? a + ",wifi=1" : a);  // 内核（um_wifi）把这块网卡变成 wlan0；注册不成就还是 eth1
    wifiStart(c, air);
    dev.start(c, guestApi, leftOut("vm.sensors") ? 0 : sensors);
    cam.start(c, leftOut("vm.camera") ? 0 : lens);
    vib.start(c, noBuzz == null && leftOut(VibHub.ARG) ? "启动参数太长，放不下" : noBuzz);
    if (!noRoom.isEmpty()) note("注意：启动参数太长，这几个没放进去：" + TextUtils.join(" ", noRoom));
    selStart(c, cmd);
    // 额外参数里和上面重复的（比如开了「同址模式测试」又手写了同样的参数）只留一份
    for (String a : bootExtra.split("\\s+"))
      if (!a.isEmpty() && !cmd.contains(a) && !a.equals("stub_exe=memfd") && !a.equals(Parts.OFF_ARG)) cmd.add(a);
    if (kernPrev != null) {
      List<String> gone = kernPrev.strip(cmd);
      if (!gone.isEmpty()) note(KernelTrust.TAG + KernelTrust.TITLE + "不认识的参数没有带：" + TextUtils.join(" ", gone));
    }
    VmGfx.tune("one_go", 0);  // vinit 说补丁打上了才走新路（composeLine）：没带、认不出这个系统的合成服务，渲染器这边照旧
    batteryBy = GuestDefaults.batteryBy(cmd, ex);
    String carried = carried(c, rom != null, gpuSelftest, gfxSock != null, accel.size() - (accel.contains(RunMode.DIRECT_TITLE) ? 1 : 0), noBuzz, cmd);
    writeLog(carried);
    post(carried);
    // 模式名按最终命令行算（不是按选项），日志里写的就是实际跑的
    bootModeLabel = RunMode.label(cmd, ex);
    boolean co = RunMode.policy(cmd) != null && !"off".equals(RunMode.policy(cmd));
    bootModeVm = c.id;
    expectCohostAll = bootCohostAll = "all".equals(RunMode.policy(cmd));
    bootTag = co ? "cohost=" + RunMode.policy(cmd) : "seccomp";
    String note = RunMode.overrideNote(bm, cmd, ex);
    String modeLine = "运行模式：" + bootModeLabel + "，" + Math.max(1, Math.min(c.cpus, VmStore.KERNEL_MAX_CPUS)) + " 核" + (note != null ? note : "");
    writeLog(modeLine);
    post(modeLine);
    gpuNow = gpu;
    gpuVm = c.id;
    bootGpuNote = gpu ? (gpuAdreno != null ? "，用手机自带的驱动" + gpuAdreno.oddText() : gpuAdrenoNo != null ? "，驱动用 Turnip（选了手机自带的，但" + gpuAdrenoNo + "）" : "") + (c.gpuSkiaVk ? "，界面用 Vulkan 画" : "") + (c.gpuTileOff && !GpuPass.saysTiling(gpuDebug()) ? "，分块画 关" : "") + (gpuDebug().isEmpty() ? "" : "，驱动调试选项 " + GpuPass.debugShown(gpuDebug()))
        : gpuWhy != null ? "（选了 GPU 直通，但" + gpuWhy + "）" : "";
    String gpuLine = "图形方式：" + (gpu ? "GPU 直通" : "兼容图形") + bootGpuNote;
    if (c.gpuPass()) {
      writeLog(gpuLine);
      post(gpuLine);
    }
    if (gpuSelftest) {
      post("GPU 转发自检（G2）：本次开机用同址模式，只跑自检、跑完自动关机，结果在诊断摘要的「G2 自检」；这个开关已自动关掉");
      if (!co) post("注意：GPU 转发自检需要同址模式，本次会得到 SKIP");
    }
    // 实际生效的附加内核参数：用户写的 + 运行模式补的（诊断摘要放在运行模式后面）
    String xs = bootExtra.trim();
    String exLine = "附加内核参数：" + (xs.isEmpty() ? "（无）" : xs) + (injected.isEmpty() ? "" : "；运行模式补的：" + TextUtils.join(" ", injected));
    writeLog(exLine);
    post(exLine);
    String forkNote = RunMode.forkTuneNote(cmd);
    if (forkNote != null) {
      String fl = "fork 实验开关：" + forkNote + "（只改同址 fork 的等待方式 / 宿主 mmap 次数；对比 /proc/umlstat 的 spawn_ns 和 tlb_mmaps，关掉在开发与测试）" + (co ? "" : "；注意：这次不是同址模式，这些参数不起作用");
      writeLog(fl);
      post(fl);
    }
    String an = RunMode.accelNote(cmd);
    bootAccel = an == null ? null : an + (co ? "" : "；注意：这次不是同址模式，这些参数不起作用");
    bootSlide = SlideTest.bootSet(cmd, rom != null, boost.now(), refresh.view(true).pin, bootLean, bootExtra) + SfTiming.note(cmd)
        + (RunMode.hasKey(cmd, TOP_SHARE_ARG) ? "、" + TOP_SHARE_TITLE + " " + RunMode.knobValue(cmd, TOP_SHARE_ARG) : "");
    if (an != null) {
      String al = "同址加速：" + bootAccel;
      writeLog(al);
      post(al);
    }
    String sn = RunMode.syncNote(cmd);
    if (sn != null) {
      String sl = sn + (co ? "" : "；注意：这次不是同址模式，这个参数不起作用");
      writeLog(sl);
      post(sl);
    }
    String jn = RunMode.jitNote(cmd);
    if (jn != null) {
      writeLog(jn);
      post(jn);
    }
    String dn = direct.bootNote();
    if (dn != null) {
      writeLog(dn);
      post(dn);
    }
    if (RunMode.bpfSkipOn(cmd)) {
      String bl = "GSI 应急：vm.bpf_skip=1，vinit 会跳过 init 里的 exec_start bpfloader（不是修复：没有 bpf map / prog，联网多半不可用；开发与测试里的开关只管这一次开机，已自动关掉）";
      writeLog(bl);
      post(bl);
    }
    crashBoot(c);
    scene.clear();  // 新的一次开机，上一次的现场作废
    sceneVm = c.id;
    sceneBusy = false;
    sceneSeq.incrementAndGet();
    smooth.clear();  // 流畅度同理
    VmScreen.resetHint();
    smoothVm = c.id;
    smoothBusy = false;
    smoothLabel = null;
    smoothSeq.incrementAndGet();
    smoothRun.incrementAndGet();  // 上一次还没结束的动作线程补的数不要了
    if (co && !stubExe.isFile()) post("注意：APK 里没有 libstubexe.so，同址模式在新系统上可能起不来（stub is gone）");
    if (co && gfxSock == null) post("注意：渲染器没起来，开机会卡在开机动画");
    String bootLine = "启动：" + TextUtils.join(" ", cmd.subList(1, cmd.size())).replace(dir.getPath() + "/", "")
        .replace(image.dir.getPath() + "/", "");
    // 日志文件里也记一行（诊断摘要读的是文件）
    writeLog(bootLine);
    post(bootLine);

    ProcessBuilder pb = new ProcessBuilder(cmd);
    pb.redirectErrorStream(true);
    pb.environment().put("TMPDIR", ctx.getCacheDir().getPath());
    long t0 = System.nanoTime();
    // 宿主状态记录（前后台、亮灭屏、心跳）+ WakeLock；虚拟机线程结束时在 start() 里 stop
    if (stopping) throw new IOException("按了停止");
    Process p = startNice(pb);
    try {
      guardArm(c, bm, cmd, ex, accel, p, gpu);
      vm = p;
      vmPid = pidOf(p);
      if (stopping) p.destroy();  // 按停止和进程起来撞在一起：forceStop 那时 vm 还是空的
      HostWatch.start(ctx, t0, vmPid, new HostWatch.Sink() {
        @Override
        public void line(String l) {
          writeLog(l);
        }

        @Override
        public void flush() {
          flushLogFile();
        }
      });
      memFlowT0 = t0;
      memDirect = gpu;
      if ("all".equals(RunMode.finalPolicy(cmd, ex))) phoneWarn.listen(ctx);  // 安全模式照旧
      if (memCtl.getPath().equals(RunMode.knobValue(cmd, MemFlow.ARG))) memFlow.start(memCtl, cap);
      else if (rom != null || boost.stock()) memFlow.sayOff();
      if (r != null) unlock(r.lock);
      post("宿主调度优先级：虚拟机进程 nice " + hostNice(vmPid) + "（目标 " + VM_HOST_NICE + "）");
      console = new OutputStreamWriter(p.getOutputStream(), StandardCharsets.UTF_8);
      busy = false;
      if (startedAt == 0) startedAt = SystemClock.elapsedRealtime();
      ui.removeCallbacks(tick);
      ui.post(tick);
      startCpuSampler();
      if (romLogs) romWatch(p);
      changed();
      try (BufferedReader in = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
        String line;
        while ((line = in.readLine()) != null) {
          double s = (System.nanoTime() - t0) / 1e9;
          String l = String.format(Locale.ROOT, "[%6.1f] %s", s, line);
          if (checkScene(line)) {  // 现场的输出收进缓冲，不写 last.log（界面上照常显示）
            post(l);
            continue;
          }
          if (checkSmooth(line)) {  // 流畅度的输出同样收进缓冲，不写 last.log
            post(l);
            continue;
          }
          writeLog(l);
          checkStage(c, line, s);
          checkProbe(line);
          if (ksuBusy) checkKsu(line);
          if (perfBusy) checkPerf(line);
          // SELinux 的 avc 拒绝（permissive 下只是记录）刷屏太多，界面上不显示，日志文件里有
          if (line.contains("avc:  denied")) continue;
          post(l);
        }
      }
      lastExit = p.waitFor();
      partsEnded(c, lastExit == REBOOT_EXIT);
    } finally {
      memFlow.end();
      phoneWarn.stop(ctx);
      // 中途出错（比如内存不够）：不能留着它，自动再开的会和它同时用一个 /data
      if (p.isAlive()) {
        p.destroyForcibly();
        p.waitFor();
      }
    }
    int code = lastExit;
    clip.gone();
    dev.gone();
    cam.gone();
    vib.gone();
    if (code == REBOOT_EXIT) return String.format(Locale.ROOT, "（虚拟机重启，这次运行了 %.1f 秒）", (System.nanoTime() - t0) / 1e9);
    String took = String.format(Locale.ROOT, "（虚拟机结束，运行 %.1f 秒，退出码 %d", (System.nanoTime() - t0) / 1e9, code);
    if (code == 137 || code == 9) took += "：被系统杀掉了，可能是子进程限制没关，或者手机内存不够";
    return took + "）";
  }

  /** 起内核进程。宿主调度优先级：子进程都继承 fork 它的线程的 nice 值，所以只在 start() 前后临时把当前线程调高 */
  Process startNice(ProcessBuilder pb) throws IOException {
    int tid = android.os.Process.myTid();
    int oldPrio = android.os.Process.getThreadPriority(tid);
    try {
      android.os.Process.setThreadPriority(VM_HOST_NICE);
    } catch (Exception e) {
      post("注意：调不了虚拟机进程优先级（" + e.getMessage() + "）");
    }
    try {
      return pb.start();
    } finally {
      try {
        android.os.Process.setThreadPriority(oldPrio);
      } catch (Exception ignored) {
      }
    }
  }

  // ---- 同址保护（CohostGuard）：带加速开到桌面、内核却停过或丢过同址进程，就关掉加速 ----

  private static final String VSYNC_KEY = RunMode.argKey(PhoneVsync.ARG), COMPOSE_KEY = RunMode.argKey(VmGfx.COMPOSE_ARG), GUARD_NOTE = "cohostGuardNote", ACCEL_BOOT = "accelBooting";

  /** 最近一次同址保护做了什么；没有返回 null */
  CohostGuard.Note guardNote() {
    return CohostGuard.Note.parse(store.prefs().getString(GUARD_NOTE, null));
  }

  void clearGuardNote() {
    store.prefs().edit().remove(GUARD_NOTE).apply();
    changed();
  }

  /** 测试都过了、用户点了带加速开机：以前换过的开机方式也不要了，不然加速带不上 */
  void clearGuard(VmConfig c) {
    recoveryDrop(c);
    clearGuardNote();
  }

  /** 开关几项同址加速（开发者选项、「用这些加速正常开机」） */
  void setAccel(boolean on, List<String> prefs) {
    android.content.SharedPreferences.Editor ed = store.prefs().edit();
    for (String k : prefs) ed.putBoolean(k, on);
    ed.apply();
    changed();
  }

  /** 还在试的几样，一次只怪一个：带着系统文件直接映射的先怪它（最新），然后是新加速、同址加速（{@link CohostGuard} 自己看），都没带才怪通用加速 */
  private void boostEnded(boolean asked, boolean host) {
    boolean crash = !sawPowerDown && !explained(), innocent = host || bootTest || kernBlamed || selBlamed || wifiBlamed || extrasBlamed || gpuBlamed || quickBlamed, mapped = direct.used(), boosted = boost.active();
    directOff(direct.ended(stage >= DONE, asked, crash, innocent));
    boolean capped = capBad.now() != 0;
    String w = capBad.ended(stage >= DONE, asked, crash, innocent || mapped);
    if (w != null) note(MemCap.TITLE + "：" + w);
    capOff(w);
    String t = boost.ended(stage >= DONE, asked, crash, innocent || mapped || capped), u = tune.ended(stage >= DONE, asked, crash && lastExit != 0, innocent || mapped || boosted || accelerated || capped);
    if (t != null) note(MakerBoost.TAG + t);
    if (u != null) note(CommonTune.TAG + u);
    if (t == null && u == null) return;
    toast(t != null ? t : u);
    changed();
  }

  /** t = 系统文件直接映射自动关掉了要说的话，没关是 null */
  private void directOff(String t) {
    if (t == null) return;
    note(t);
    toast(t);
    changed();
  }

  // ---- 视频硬件解码（HwVideo）。界面接 hwVideo、setHwVideo、hwVideoWhyNot、hwVideoOff、hwVideoNow 五个 ----

  final HwVideo video;
  /** App 刚起来时就定了的退回，等下次开机写进日志 */
  private String videoSay;
  /** 这次开机没带的原因；null = 该带 */
  private volatile String videoNo;

  /** 开关，默认开 */
  boolean hwVideo() {
    return video.on();
  }

  /** 下次开机生效。打开时，以前自动退回过的、厂商系统放下的都重新试 */
  void setHwVideo(boolean on) {
    video.set(on);
    if (on) extras.forget();
    changed();
  }

  /** 这台下次开机为什么不带，能直接显示；会带是 null */
  String hwVideoWhyNot(VmConfig c) {
    if (!video.on()) return HwVideo.Say.OFF;
    if (VmGfx.mediaTooOld()) return HwVideo.Say.OLD_LIB;
    SystemImport g = store.gsiOf(c);
    if (g != null && g.ownVendor()) return HwVideo.Say.OWN_VENDOR;
    List<String> ex = Arrays.asList(extraArgs().split("\\s+"));
    if (!wantsCohostAll() || recoverySafe(c)) return HwVideo.Say.SAFE;
    if (store.isMaker(c) && !extras.allowed(c, MakerExtras.MEDIA)) return extras.off();
    if (!asUsual(recoveryOff(c), store.isMaker(c))) return HwVideo.Say.RECOVERY;
    List<HwVideo.Dec> l = HwVideo.known();
    if (l == null) return HwVideo.Say.LOOKING;
    int have = HwVideo.hardware(l);
    if (have == 0) return HwVideo.Say.NO_DECODER;
    if ((have & ~HwVideo.typed(ex)) == 0) return HwVideo.given(new ArrayList<>(), ex) != 0 ? null : HwVideo.Say.TYPED;
    return (have & ~video.offMask()) == 0 ? video.offWhy() : null;
  }

  /** 上次自动退回的原因；没有是 null */
  String hwVideoOff() {
    return video.offWhy();
  }

  /** 设置里那一行写的：和哪台虚拟机无关的，自动退回过、这台手机没有硬件解码器；都没有是 null */
  String hwVideoCant() {
    List<HwVideo.Dec> l = HwVideo.known();
    return l != null && HwVideo.hardware(l) == 0 ? HwVideo.Say.NO_DECODER : video.offWhy();
  }

  /** 正在用什么解，几个用换行隔开；没在放是 null */
  String hwVideoNow() {
    HwVideo.State s = vm == null ? null : HwVideo.State.of(VmGfx.mediaState());
    return s == null || s.now.isEmpty() ? null : String.join("\n", s.now);
  }

  /** 看一眼账：新开过解码器就记一行；解不了的当场说，重启以后换掉，不替用户重启 */
  private HwVideo.State videoLook() {
    HwVideo.State s = HwVideo.State.of(VmGfx.mediaState());
    String l = video.toLog(s);
    if (l != null) logOnly(HwVideo.TAG + "这次" + video.planned() + "。到现在：" + l);
    videoTell(video.look(s), true);
    return s;
  }

  private void videoTell(String t, boolean loud) {
    if (t == null) return;
    note(HwVideo.TAG + t);
    if (loud) toast(t);
    changed();
  }

  /** 到桌面以后每分钟看一眼 */
  private void videoWatch(Process p) {
    if (video.now() == 0) return;
    ui.postDelayed(() -> {
      if (vm != p || p == null) return;
      videoLook();
      videoWatch(p);
    }, 60_000);
  }

  private void videoEnded(boolean asked, boolean host) {
    boolean other = bootTest || kernBlamed || selBlamed || wifiBlamed || extrasBlamed || gpuBlamed || quickBlamed;
    videoTell(video.ended(stage >= DONE, asked, !sawPowerDown && !explained(), host || other), true);
  }

  /** 摘要的「视频」一节，带上渲染器日志里最近一台的那几行。每次开机都说，没带的写为什么 */
  private String videoSection() {
    ArrayList<String> log = new ArrayList<>();
    if (video.now() != 0) {
      try (BufferedReader r = new BufferedReader(new InputStreamReader(new java.io.FileInputStream(new File(ctx.getFilesDir(), "vmgfx.log")), StandardCharsets.UTF_8))) {
        for (String l; (l = r.readLine()) != null; ) {
          l = gfxText(l);
          if (l.startsWith("虚拟机已连接")) log.clear();
          if (l.startsWith(HwVideo.TAG)) log.add(l.substring(HwVideo.TAG.length()));
        }
      } catch (IOException ignored) {  // 没有日志：只写账
      }
    }
    return video.section(video.now() == 0 ? null : videoLook(), log);
  }

  /** 只关同址加速。系统文件直接映射自己数、自己关，这里不碰 */
  private void accelOff() {
    List<String> all = new ArrayList<>();
    for (RunMode.Accel a : RunMode.ACCEL) all.add(a.pref);
    all.add(RunMode.TLB_BATCH_PREF);
    setAccel(false, all);
  }

  /** App 刚起来：上次带着加速开机，还没开完整个 App 就没了。多半是手机内存被吃光或者手机重启，下次不带加速 */
  private void accelKilled(AppExit x) {
    String names = store.prefs().getString(ACCEL_BOOT, null);
    if (names == null) return;
    if (x != null && x.innocentBoot()) {  // 划掉的、被清理的、装新版本的：不是加速的错
      store.prefs().edit().remove(ACCEL_BOOT).apply();
      return;
    }
    VmConfig q = quickVm();
    if (q != null) {  // 正在试快速模式的那台：连快速模式一起换回来
      quickBack(q, QuickStart.backText("还没开完 App 就没了：" + (x == null || x.raw == null ? "被系统杀掉，或者手机重启了" : x.words)));
      return;
    }
    accelOff();
    store.prefs().edit().remove(ACCEL_BOOT)
        .putString(GUARD_NOTE, new CohostGuard.Note(System.currentTimeMillis(), "", CohostGuard.killedText(names, x)).toText()).apply();
  }

  private void guardSay(VmConfig c, String text) {
    store.prefs().edit().putString(GUARD_NOTE, new CohostGuard.Note(System.currentTimeMillis(), c.id, text).toText()).apply();
    note(CohostGuard.TAG + text);
    toast(text);
    changed();
  }

  /** 内核进程起来了：开始看护这次开机 */
  private void guardArm(VmConfig c, int mode, List<String> cmd, List<String> ex, List<String> accel, Process p, boolean gpu) {
    boolean test = CohostGuard.testBoot(cmd);
    CohostGuard g = new CohostGuard(test ? new ArrayList<>() : accel);
    guard = g;
    runMark(c);
    List<String> old = new ArrayList<>(accel);  // 系统文件直接映射自己数（BadBoots），自动恢复也单独怪它
    boolean mapped = old.remove(RunMode.DIRECT_TITLE);
    if (!old.isEmpty() && !test) store.prefs().edit().putString(ACCEL_BOOT, CohostGuard.join(old)).apply();
    final boolean adreno = gpuAdreno != null;
    GpuGuard gg = gpu && !test ? new GpuGuard(adreno) : null;
    gpuGuard = gg;
    if (gg != null) gpuStepsVm = c.id;
    gpuSteps = gg == null ? null : gg.adreno;
    gpuStepsAt = System.currentTimeMillis();
    // 手机可能跟着 GPU 一起重启，apply 的那一点点延迟也不留
    if (gg != null) store.prefs().edit().putString(GPU_BOOT, c.id).putBoolean(GPU_BOOT_ADRENO, adreno).commit();
    // 做到哪一步也从头记：这次一步没走就被关掉的，摘要里不能是上一次的话
    if (gg != null && adreno) store.prefs().edit().putString(ADRENO_BUILD + c.id, adrenoKey(gpuAdreno)).putString(ADRENO_STEPS + c.id, adrenoText(gg.adreno, null)).commit();
    gpuArmedAt = SystemClock.elapsedRealtime();
    java.util.EnumSet<BootDoctor.Remedy> on = java.util.EnumSet.noneOf(BootDoctor.Remedy.class);
    if (gg != null) on.add(adreno ? BootDoctor.Remedy.ADRENO : BootDoctor.Remedy.GPU);
    if (mapped) on.add(BootDoctor.Remedy.DIRECT);
    accelerated = !old.isEmpty();
    // 新加速、通用加速也归「不带同址加速」：原版没开成时一次全去掉，不用一样样试
    if (accelerated || boost.active() || tune.active()) on.add(BootDoctor.Remedy.ACCEL);
    doctor.onlyTune = tune.active() && !accelerated && !boost.active();
    if (mode == 1 && RunMode.policy(ex) == null) on.add(BootDoctor.Remedy.SAFE);  // 手写了 cohost= 的，改模式管不了它
    if (!bootExtra.isEmpty()) on.add(BootDoctor.Remedy.ARGS);
    if (RunMode.hasKey(cmd, GuestDefaults.BATTERY_ARG) && !RunMode.hasKey(ex, GuestDefaults.BATTERY_ARG)) on.add(BootDoctor.Remedy.BATTERY);
    if (RunMode.hasKey(cmd, RunMode.JIT_ARG) && !RunMode.hasKey(ex, RunMode.JIT_ARG)) on.add(BootDoctor.Remedy.JIT);
    if (bootIdModem) on.add(BootDoctor.Remedy.MODEM);
    if (partsOn) on.add(BootDoctor.Remedy.PARTS);
    bootOn = on;
    doctor.now = kernSet(on, old);
    kernGiveUp = null;
    bootTest = test;
    bootMeasured = doctor.measured;
    bootSlow = false;
    quickGiveUp = null;
    extrasGiveUp = null;
    quickMoving = false;
    loopSaid = "";
    BootVerdict v = new BootVerdict();
    v.gpuNew = gg != null && doctor.trial && !doctor.measured && !gpuReached(c, adreno);
    verdict = v;
    trialAt = SystemClock.elapsedRealtime();
    trialLooking = false;
    if (trialBoot) trialTick(c, p, g);
    kernTicks = kernStill = kernStage = 0;
    if (kernDoubt) kernWatch(p);
    SelinuxMode.Watch sw = sel;
    if (sw != null && sw.known) selStill(c, p, v, SelinuxMode.KNOWN_STILL_MS);
    ui.postDelayed(() -> {
      if (vm != p || guard != g || test || stopping || shuttingDown || stage >= DONE || verdict.stuck() || verdict.looping()) return;
      bootSlow = true;
      if (kernCanRestart(verdict) || quickSlow(c, p) || selSlow(c, p) || trialing(c) != null) return;  // 内核还没转正的，停没停住由 kernWatch 看
      boolean first = gpuCanRestart(verdict);  // 先怪直通，不怪厂商系统那几个开关，也不怪 Wi-Fi
      if (first ? gpuSlow(c, p, gg) : extrasSlow(p)) return;
      note(BootDoctor.TAG + BootDoctor.slowText());
      toast(BootDoctor.slowText());
      if (gg != null && wifi == null && !first) gpuAct(c, gg, gg.slow(), false);  // 带着 Wi-Fi 的先怪 Wi-Fi
    }, CohostGuard.SLOW_MS);
  }

  private void guardLine(VmConfig c, String line, double sec) {
    direct.line(line);
    selLine(c, line, sec);
    BootVerdict v = verdict;
    if (v != null && !v.stuck()) {
      boolean died = v.line(line, sec) && stage < DONE && !stopping && !shuttingDown && rebootReqAt == 0;
      if (died) {
        if (stage >= ZYGOTE_STAGE) crashSoon(c, 2500);  // Java 异常没有别的行能看出来
        loopSay(c, v);
      }
      if (v.stuck() && !kernLoop(c, v) && !quickLoop(c, v) && !bootTest && trialing(c) == null) {  // 进程还在，等多久都没用：马上说，但不替用户停
        note(BootDoctor.TAG + BootDoctor.stuckText(v));
        setStatus("开机失败：" + BootDoctor.stuckText(v), ERR);
      }
    }
    GpuGuard gg = gpuGuard;
    if (gg != null) {
      int act = gg.line(line, sec, stopping || shuttingDown || rebootReqAt != 0);
      // 每走一步就存：开机途中 App 被关掉的，最要紧的就是走到了哪
      if (gg.adreno != null && gg.adreno.takeNews()) store.prefs().edit().putString(ADRENO_STEPS + c.id, adrenoText(gg.adreno, gg.why())).apply();
      gpuSeen(c, gg, act);
    }
    CohostGuard g = guard;
    if (g != null) guardAct(c, g, g.line(line, stopping || shuttingDown || rebootReqAt != 0));
  }

  // ---- SELinux（SelinuxMode）：每台自己选严格还是宽容；严格没开成就退回宽容，和自动恢复分开记 ----

  private volatile SelinuxMode.Watch sel;
  private volatile String selVm;
  /** 没能写进 selinux.json 的记录（存储满了）：App 开着时照样算数，不然会一直用严格重开 */
  private final java.util.Map<String, SelinuxMode.Record> selUnsaved = new java.util.concurrent.ConcurrentHashMap<>();
  /** 看到过的开机步骤，和它变了的时间 */
  private volatile int selStage;
  private volatile long selStageAt;
  /** 这次开机已经说过「还在往前走」 */
  private volatile boolean selMoving;

  private static File selFile(VmConfig c) {
    return new File(c.dir, SelinuxMode.FILE);
  }

  /** 上次用严格没开成的记录；系统或 App 换过了不算（再试一次）。要读文件 */
  SelinuxMode.Record selinuxRecord(VmConfig c) {
    SelinuxMode.Record r = selUnsaved.get(c.id);
    if (r == null) r = SelinuxMode.Record.load(selFile(c));
    return r != null && r.key.equals(recoveryKey(c)) ? r : null;
  }

  /** 用户选的，下次开机生效。再选一次严格 = 再试一次 */
  void setSelinux(VmConfig c, String mode) {
    if (SelinuxMode.STRICT.equals(SelinuxMode.mode(mode))) selForget(c);
    setNext(c, VmPending.SELINUX, SelinuxMode.mode(mode));
  }

  private void selForget(VmConfig c) {
    selUnsaved.remove(c.id);
    selFile(c).delete();
  }

  private static boolean strictChosen(VmConfig c) {
    return SelinuxMode.STRICT.equals(c.selinux);
  }

  private void selStart(VmConfig c, List<String> cmd) {
    boolean want = strictChosen(c);
    SelinuxMode.Record r = want ? selinuxRecord(c) : null;
    String why = r != null ? r.why : doctor.strictWhy;
    // 自动恢复这次没带附加参数，可用户在里面写了要宽容：照宽容开，别在恢复途中反倒变严
    boolean strict = want && why == null && (SelinuxMode.asksLoose(bootExtra) || !SelinuxMode.asksLoose(extraArgs()));
    SelinuxMode.apply(strict, cmd);
    selStage = 0;
    selMoving = false;
    selStageAt = SystemClock.elapsedRealtime();
    SelinuxMode.Watch w = new SelinuxMode.Watch(want, strict, bootExtra);
    w.maker = strict && store.isMaker(c);
    w.known = w.maker && selKnown(c);
    sel = w;
    selVm = c.id;
    if (w.maker && !bootTest && !doctor.measured) store.prefs().edit().putString(SEL_BOOT, c.id).commit();
    String line = SelinuxMode.bootLine(want, strict, why, bootExtra);
    writeLog(line);
    post(line);
  }

  private void selLine(VmConfig c, String line, double sec) {
    SelinuxMode.Watch w = sel;
    if (w == null) return;
    selStep();
    String was = w.now;
    w.line(line);
    if (!was.equals(w.now)) changed();
    if (stage < DONE || stopping || shuttingDown || rebootReqAt != 0) return;
    if (!w.crashes(line.startsWith("[") ? CohostCheck.strip(line) : line, sec) || bootTest) return;
    selSave(c, w, w.crashText());
    String t = "SELinux 严格：" + w.crashText() + "，下次开机改用宽容";
    note(BootDoctor.TAG + t);
    toast("「" + c.name + "」" + t);
    changed();
  }

  /** 正用严格开着一台厂商系统，还没到桌面：那台的编号 */
  private static final String SEL_BOOT = "selBooting";

  /** 这台的 /data 以前用过 */
  private static boolean selKnown(VmConfig c) {
    return !TeeKeys.fresh(c) && !TeeKeys.blank(c.userdata());
  }

  /**
   * App 刚起来：上次用严格开厂商系统，还没到桌面就把 App 划掉了。等了一会儿的，和按停止一样算没开成，下一次用宽容。一加划掉时常常只记一个
   * o-kill，分不出是谁关的，也算；写明占内存太多的不算。other = 已经怪了别的
   */
  private void selKilled(AppExit x, boolean other) {
    String id = store.prefs().getString(SEL_BOOT, null);
    if (id == null) return;
    store.prefs().edit().remove(SEL_BOOT).apply();
    VmConfig c = store.find(id);
    if (other || c == null || x == null || x.kind != AppExit.Kind.USER && !(x.okill() && !MemCap.tooBig(x.raw)) || x.ms() < SelinuxMode.waitMs(selKnown(c))) return;
    SelinuxMode.Watch w = new SelinuxMode.Watch(true, true, "");
    selSave(c, w, SelinuxMode.closedText(x.ms()));
  }

  /** 以前开过机的厂商系统，严格时停住 {@link SelinuxMode#KNOWN_STILL_MS} 就换成宽容，不等 {@link CohostGuard#SLOW_MS}。该先怪新内核、快速模式的，照它们的来 */
  private void selStill(VmConfig c, Process p, BootVerdict v, long in) {
    ui.postDelayed(() -> {
      if (vm != p || verdict != v || v.ours || stopping || shuttingDown || rebootReqAt != 0 || stage >= DONE || bootSlow || bootTest || trialBoot) return;
      selStep();
      long left = SelinuxMode.KNOWN_STILL_MS - (SystemClock.elapsedRealtime() - selStageAt);
      if (left > 0) selStill(c, p, v, left);
      else if (!kernCanRestart(v) && !quickCanRestart(c, v) && selCanRestart())
        selRestart(v, SelinuxMode.slowText(STAGES[stage][1], SystemClock.elapsedRealtime() - gpuArmedAt));
    }, in);
  }

  /** 到桌面了。刚从严格退回来的说一声，不然用户只看到它自己重启过 */
  private void selDesk(VmConfig c) {
    SelinuxMode.Watch w = sel;
    BootDoctor d = doctor;
    if (w == null) return;
    if (w.maker) {
      store.prefs().edit().remove(SEL_BOOT).apply();
      Process p = vm;
      if (!bootTest && !trialBoot && !bootMeasured) ui.postDelayed(() -> {
        if (vm == p && p != null && sel == w && w.enforcing() && !stopping && !shuttingDown && rebootReqAt == 0) send(SelinuxMode.UI_PROBE);
      }, SelinuxMode.UI_MS);
    }
    if (w.chosen && !w.strict && d != null && d.strictWhy != null) toast("「" + c.name + "」" + SelinuxMode.BACK);
  }

  private void selStep() {
    if (stage == selStage) return;
    selStage = stage;
    selStageAt = SystemClock.elapsedRealtime();
  }

  private void selSave(VmConfig c, SelinuxMode.Watch w, String why) {
    SelinuxMode.Record r = SelinuxMode.Record.of(recoveryKey(c), why, System.currentTimeMillis(), w);
    selUnsaved.put(c.id, r);
    try {
      r.save(selFile(c));
      selUnsaved.remove(c.id);
    } catch (IOException e) {
      note("注意：记不下 SELinux 的情况（" + e.getMessage() + "）。App 重开以后会再用严格试一次");
    }
  }

  /** 严格、没到桌面、系统服务反复退出：替用户重启一次，换成宽容 */
  private boolean selLoop(VmConfig c, BootVerdict v) {
    if (!selCanRestart()) return false;
    selRestart(v, v.cause());
    return true;
  }

  /** 严格、开了很久没到桌面：卡住了就换成宽容；步骤还在往前走就先不动它，过一会儿再看。false = 和严格没关系，照平常的说 */
  private boolean selSlow(VmConfig c, Process p) {
    BootVerdict v = verdict;
    if (v == null || !selCanRestart()) return false;
    selStep();
    long left = SelinuxMode.STILL_MS - (SystemClock.elapsedRealtime() - selStageAt);
    if (left <= 0) {
      selRestart(v, SelinuxMode.slowText(STAGES[stage][1]));
      return true;
    }
    String t = SelinuxMode.movingText();
    if (!selMoving) {  // 只说一次
      selMoving = true;
      note(BootDoctor.TAG + t);
      toast(t);
    }
    ui.postDelayed(() -> {
      if (vm == p && verdict == v && !stopping && !shuttingDown && rebootReqAt == 0 && stage < DONE && !v.stuck() && !v.looping()) selSlow(c, p);
    }, left);
    return true;
  }

  private boolean selCanRestart() {
    SelinuxMode.Watch w = sel;
    BootDoctor d = doctor;
    return w != null && w.enforcing() && w.loaded && w.giveUp == null && d != null && !d.measured;
  }

  /** 替用户重启一次，改用宽容。还没到过桌面，没有做了一半的事 */
  private void selRestart(BootVerdict v, String why) {
    sel.giveUp = why;
    v.ours = true;
    String t = "SELinux 严格：" + why + "。这就重启一次，改用宽容";
    note(BootDoctor.TAG + t);
    toast(t);
    setStatus(t, WORK);
    rebootOurs(trialBoot);
  }

  /** 替用户重启一次：让它自己重启，/data 正常卸掉；30 秒没动静就停掉再开。等的时候自己开到桌面了就不停它（desk = 到了也停） */
  private void rebootOurs(boolean desk) {
    Process p = vm;
    send("su 0 reboot");
    ui.postDelayed(() -> {
      if (vm != p || p == null || stage >= DONE && !desk || stopping || shuttingDown || rebootReqAt != 0) return;
      post("（30 秒没重启，停掉再开）");
      p.destroy();
    }, 30_000);
  }

  /** 是 App 替用户重启的，为了换成宽容 */
  private boolean selGaveUp() {
    SelinuxMode.Watch w = sel;
    return w != null && w.giveUp != null;
  }

  /** 刚结束的这次怪的是厂商系统那几个开关（{@link MakerExtras}）：别的不算没开好 */
  private boolean extrasBlamed;
  /** 正开着（或刚停）的这次带着用户打开的同址加速 */
  private volatile boolean accelerated;

  /**
   * 一次开机结束了：要不要把厂商系统的三个开关放下。放下就马上不带它们再开一次：厂商系统没开成平常是停下来等用户的，可这几样是升级以后
   * 突然生效的，不能让人卡在开不了机。只有这一次，再不行照平常的规矩停下。gpu = 这次带着 GPU 直通，而且更该怪它（直通还没到过桌面、它们以前带着到过桌面，或者崩在图形里）
   */
  private BootDoctor.Plan extrasEnded(BootVerdict v, boolean reached, boolean asked, boolean gpu) {
    boolean gave = extrasGiveUp != null && !reached;  // App 自己重启它的：不管它最后是怎么停的
    extrasGiveUp = null;
    if (!extras.active()) return null;
    boolean gone = asked && (reached || !bootSlow && !v.looping() && !v.stuck());  // 用户自己不想等了的不算，等了很久、已经看得出开不成的算
    boolean host = hostKilled || v.kind == BootVerdict.Kind.HOST_KILLED || !asked && (lastExit < 0 || lastExit == 137 || lastExit == 9);
    boolean other = bootTest || selBlamed || wifiBlamed || gpu || v.kind == BootVerdict.Kind.DATA_ERROR || v.kind == BootVerdict.Kind.WIPE_REQUEST || !asked && v.kind == BootVerdict.Kind.ASKED;
    String t = gave ? extras.ended(false, false, true, false) : extras.ended(reached, gone, !sawPowerDown && !explained(), host || other);
    if (t == null) return null;
    extrasBlamed = true;
    note(MakerExtras.TAG + t);
    changed();
    if (reached || asked) toast(t);
    return reached ? null : new BootDoctor.Plan(true, null, t + "。这就不带它们再开一次");
  }

  /** App 自己重启它、好放下那几个开关的原因；没有是 null */
  private volatile String extrasGiveUp;

  /**
   * 这台头一次带着那几个开关、已经看得出开不成（反复崩、等了很久不动）：替用户重启，不带它们再开。它们是升级以后突然生效的，用户不知道该关什么，
   * 等不到十分钟就关机的话又不算数，下次还带着，会一直开不了机。还没到过桌面，没有做了一半的事。带着到过桌面的不替他动。
   */
  private boolean extrasCanRestart(BootVerdict v) {
    return v != null && !v.ours && extrasGiveUp == null && extras.first() && !bootTest && !trialBoot && stage < DONE && !stopping && !shuttingDown && rebootReqAt == 0;
  }

  private void extrasRestart(BootVerdict v, String why) {
    extrasGiveUp = why;
    v.ours = true;
    String t = "厂商系统头一次带着" + extras.names() + "没开成：" + why + "。这就重启一次，不带它们";
    note(BootDoctor.TAG + t);
    toast(t);
    setStatus(t, WORK);
    failedGone();
    rebootOurs(false);
  }

  /** 开了很久没到桌面：停住了才重启，还在往前走就过一会儿再看，和 {@link #selSlow} 一样 */
  private boolean extrasSlow(Process p) {
    BootVerdict v = verdict;
    if (!extrasCanRestart(v)) return false;
    selStep();
    long left = SelinuxMode.STILL_MS - (SystemClock.elapsedRealtime() - selStageAt);
    if (left <= 0) {
      extrasRestart(v, SelinuxMode.slowText(STAGES[stage][1]));
      return true;
    }
    ui.postDelayed(() -> {
      if (vm == p && verdict == v) extrasSlow(p);
    }, left);
    return false;  // 「等了很久」那句照说
  }

  /** 刚结束的这次没到桌面，怪的是严格模式：厂商系统的加速（{@link #boostEnded}）不算没开好 */
  private boolean selBlamed;

  /** 一次开机结束了：要不要算到严格头上。算就记下来，下一次用宽容 */
  private BootDoctor.Plan selEnded(VmConfig c, BootVerdict v, boolean reached, boolean asked) {
    SelinuxMode.Watch w = sel;
    BootDoctor d = doctor;
    if (bootTest || d == null || d.measured) return null;
    String why = SelinuxMode.blame(w, v, reached, asked, SystemClock.elapsedRealtime() - gpuArmedAt);
    if (why == null) return null;
    d.strictWhy = why;
    selSave(c, w, why);
    if (asked) {
      String t = "SELinux 严格：" + why + "，下次开机改用宽容";
      note(BootDoctor.TAG + t);
      toast("「" + c.name + "」" + t);
    }
    return new BootDoctor.Plan(true, null, reached ? "SELinux 严格：" + why + "，改用宽容开" : "SELinux 严格没开成（" + why + "），改用宽容再开一次");
  }

  /** 这台最近一次开机的情况；不是引擎记着的那台就从日志里数。要读文件 */
  private SelinuxMode.Watch selWatch(VmConfig c) {
    SelinuxMode.Watch w = sel;
    if (w != null && c.id.equals(selVm)) return w;
    try (java.io.Reader r = new InputStreamReader(new java.io.FileInputStream(new File(c.logs(), "last.log")), StandardCharsets.UTF_8)) {
      return SelinuxMode.read(r);
    } catch (IOException e) {
      return null;
    }
  }

  private String selinuxSection(VmConfig c) {
    return SelinuxMode.section(strictChosen(c), selinuxRecord(c), selWatch(c));
  }

  /** 设置里那一行下面的话；没有是 null。要读文件 */
  String selinuxStatus(VmConfig c) {
    return SelinuxMode.status(strictChosen(c.after()), selinuxRecord(c), extraArgs(), isRunning(c), c.id.equals(selVm) ? sel : null);
  }

  /** 正开着（或刚开过）的那台：选的和实际的，给远程实验室 */
  public String selinuxFact() {
    VmConfig c = current;
    return c == null ? "" : SelinuxMode.fact(strictChosen(c), c.id.equals(selVm) ? sel : null);
  }

  /** 说过的那次反复崩溃（崩在哪儿）；空串 = 这次开机还没说过 */
  private String loopSaid = "";

  /**
   * 开机少不了的服务反复退出：马上把原因写到状态里，不用等。虚拟机留着，停不停用户定：它自己不会坏得更厉害，留着还能取到崩在哪儿。
   * 替用户重启的：第一次用快速模式（{@link #quickLoop}）、SELinux 严格（{@link #selLoop}），还有带着 GPU 直通、每次都崩在图形的库里，换成兼容图形走的是另一套驱动。还没到过桌面，没有做了一半的事。
   */
  private synchronized void loopSay(VmConfig c, BootVerdict v) {
    if (v != verdict || !v.looping() || stage >= DONE || stopping || shuttingDown || rebootReqAt != 0 || v.ours || bootTest) return;
    BootDoctor d = doctor;
    if (d == null || kernLoop(c, v) || quickLoop(c, v) || selLoop(c, v) || trialing(c) != null) return;  // 自己试的由 trialTick 看
    boolean gpu = gpuGuard != null && d.gpuFirst(v);  // 崩在图形的库里，或者直通还没到过桌面：先怪直通，不怪厂商系统那几个开关
    if (!gpu && extrasCanRestart(v)) {
      extrasRestart(v, v.cause());
      return;
    }
    if (gpu) {
      v.ours = true;
      String t = v.cause() + "。这就重启一次：" + gpuOther().title;
      note(BootDoctor.TAG + t);
      toast(t);
      setStatus(t, WORK);
      failedGone();
      rebootOurs(false);
      return;
    }
    String t = wifi != null && (v.blame().known() || gpuGuard == null) && wifiSuspect(v)
        ? v.cause() + "。再等也开不到桌面，可以关机了。下次开机先不带 Wi-Fi。" + BootDoctor.ASK
        : d.loopText(v, bootOn), key = v.blame().known() ? v.blame().key : "?";
    setStatus("开机失败：" + t, ERR);
    if (key.equals(loopSaid) || key.equals("?") && !loopSaid.isEmpty()) return;  // 又崩了一次：只改次数
    boolean first = loopSaid.isEmpty();
    loopSaid = key;
    if (v.systemFault()) {  // 原因知道了，虚拟机还会一直开着：这时 App 被清掉，下次打开别怪到直通、加速头上。访问内存出的错，加速还有嫌疑
      android.content.SharedPreferences.Editor ed = store.prefs().edit().remove(GPU_BOOT);
      if (!v.blame().memory) ed.remove(ACCEL_BOOT);
      ed.apply();
    }
    note(BootDoctor.TAG + t);
    if (first) toast("「" + c.name + "」" + v.cause());
    failedShown = true;
    VmService.notifyFailed(ctx, c, t);
  }

  /** 「开不到桌面」的通知还挂着 */
  private volatile boolean failedShown;

  /** 说过开不到桌面，后来又有办法、或者开到了：把那条通知收回来 */
  private void failedGone() {
    if (!failedShown) return;
    failedShown = false;
    VmService.cancelFailed(ctx);
  }

  /**
   * 一次开机结束了，接着怎么办放在 {@link #plan}（null = 不归这里管）。先看原因，再问 {@link BootDoctor}；GPU 直通开着又说不清是谁的错时，
   * 由 {@link GpuGuard} 记下来，一次只怪一样。asked = 用户让它停 / 重启的：不算没成，也不用什么办法。
   */
  private void guardEnded(VmConfig c, boolean asked) {
    kernBlamed = selBlamed = wifiBlamed = extrasBlamed = gpuBlamed = quickBlamed = false;
    BootDoctor.Plan key = teeEnded(c, stage >= DONE);
    store.prefs().edit().remove(SEL_BOOT).apply();
    CohostGuard g = guard;
    guard = null;
    GpuGuard gg = gpuGuard;
    gpuGuard = null;
    if (g == null) {
      wifiRan = null;
      wifiSkipped = false;
      if (asked) doctor = null;  // 两次开机之间按了停止
      return;
    }
    if (!g.accel.isEmpty()) store.prefs().edit().remove(ACCEL_BOOT).apply();
    boolean reached = stage >= DONE, restart = lastExit == REBOOT_EXIT;
    if (reached && restart && SystemClock.elapsedRealtime() - bootDoneAt >= STEADY_MS) doctor = newDoctor(c);  // 好好用了一阵：以前自动重启过几次不算了
    BootDoctor d = doctor;
    BootVerdict v = verdict;
    if (asked) v.ours = true;
    long ms = SystemClock.elapsedRealtime() - gpuArmedAt;
    boolean waited = asked && v.gpuNew && !bootTest && !hostKilled && gg != null && gg.hung(true, ms);  // 直通头一次就卡住，用户等了很久才停的
    if (waited) bootSlow = true;
    Tombstones.Record cr = c.id.equals(crashVm) ? crashes : null;
    if (!reached && cr != null && cr.found != null) v.crashes(cr.found);
    v.end(lastExit, stage, bootSlow && (asked || kernGiveUp != null || selGaveUp() || quickGiveUp != null || extrasGiveUp != null || gg != null && gg.gaveUp) || gg != null && gg.gaveUp && gg.dead());
    boolean late = gpuLate && reached;
    gpuLate = false;
    if (bootTest || late) v.kind = BootVerdict.Kind.ASKED;  // 测完就关机，没到桌面是对的；到了桌面以后 App 自己重启的，也不是又出了错
    if (late && !asked && lastExit != REBOOT_EXIT) restartPending = true;  // 30 秒没重启、被停掉的：照样接着开
    String at = STAGES[stage][1];
    BootDoctor.Plan pl = null;
    // 要解开整个 ramdisk 才知道，没到桌面时才看
    if (!reached && !d.off.contains(BootDoctor.Remedy.RAMDISK) && BootLoader.patchedFamily(c.dir) != null) bootOn.add(BootDoctor.Remedy.RAMDISK);
    if (bootOn.contains(BootDoctor.Remedy.RAMDISK)) d.now.put(BootDoctor.Remedy.RAMDISK, String.valueOf(BootLoader.patchedFamily(c.dir)));
    BootDoctor.Plan kp = kernEnded(c, d, v, gg, reached, restart, asked, at);  // 内核还没转正：先换上一版，别的都不怪
    if (kp != null) quickGiveUp = extrasGiveUp = null;
    BootDoctor.Plan se = kp != null ? kp : quickEnded(c, d, v, reached, restart, asked, at);  // 第一次用快速模式的：先换回安全模式，别的都不怪
    if (se != null) {
      wifiRan = null;
      wifiSkipped = false;
    } else {
      boolean byGpu = gg != null && !reached && (gg.failed() || v.gpuNew && !v.notGpu());  // 已经看出是直通的错，或者直通还没到过桌面
      se = selEnded(c, v, reached, asked);  // 严格模式先退回宽容：不算自动恢复的次数，也不怪别的
      selBlamed = se != null && !reached;
      BootDoctor.Plan air = wifiEnded(c, d, v, reached, asked, byGpu);  // 然后是 Wi-Fi，规矩一样
      if (se == null) se = air;
      BootDoctor.Plan ex = extrasEnded(v, reached, asked, byGpu || gg != null && !reached && (!extras.first() || v.blame().where == CrashBlame.Where.GRAPHICS));  // 厂商系统头一次带上的几个开关，也一样
      if (se == null) se = ex;
    }
    if (asked) {
      if (se == null && (bootSlow || (v.stuck() || v.looping()) && !bootTest) && !reached && !d.measured) {
        BootDoctor.Remedy r = d.stalled(v, bootOn, at);
        recoverySave(c, d, r != null ? BootDoctor.Memory.NEXT : BootDoctor.Memory.FAILED, r == null && v.systemFault() ? v.cause() + "。" + BootDoctor.faultText(null) + BootDoctor.ASK : v.cause());
        if (r != null && r != BootDoctor.Remedy.AGAIN) note(BootDoctor.TAG + v.cause() + "，下次开机先用：" + String.join("、", BootDoctor.names(d.off)));
        if (r == null && teeFresh && !hostKilled && TeeKeys.bad(c)) note(TeeKeys.TAG + "没有别的可换了，这台还没用过，下次开机不用它");
        if (gg != null && BootDoctor.gfx(r) && v.kind == BootVerdict.Kind.LOOP) gpuAct(c, gg, gg.loop(v.cause()), false);
        else if (waited && BootDoctor.gfx(r)) gpuAct(c, gg, gg.waited(ms), false);
      }
      doctor = null;  // 下一次是新的一次，从头数
    } else if (trialStep != null || trialing(c) != null) {
      pl = trialEnded(c, d, v, key != null && key.again ? key.text : kp != null ? kp.text : se != null ? SelinuxMode.BACK : null, restart, at);
    } else if (kp != null) {
      pl = kp;
      note(BootDoctor.TAG + pl.text);
      toast("「" + c.name + "」" + pl.text);
    } else if (reached && (!restart || v.kind == BootVerdict.Kind.ASKED)) {
      doctor = null;  // 到过桌面以后有人要的重启不是没开成；停了的不自动再开。说不清谁要的、出了事的、想清数据的都接着数
    } else if (se != null && !d.measured) {
      pl = se;
      note(BootDoctor.TAG + pl.text);
      toast("「" + c.name + "」" + pl.text);
    } else if (!bootTest || restart) {
      pl = d.next(v, reached, restart, bootOn, at);
      if (!pl.again && !reached && restart && v.kind == BootVerdict.Kind.ASKED && quickBoot(c, d)) pl = quickAgain(c, d, QuickStart.backText(v.cause()));  // 一直自己重启，次数用完了
      // 没看出是密钥服务的错，也可能是系统里别处不认它。没到过桌面的 /data 里没有用户的东西，重新建一份不丢什么
      if (!pl.again && key == null && teeFresh && !d.measured && !bootTest && !hostKilled && v.kind != BootVerdict.Kind.HOST_KILLED && (restart || v.kind != BootVerdict.Kind.ASKED) && TeeKeys.bad(c)) pl = new BootDoctor.Plan(true, null, TEE_LAST);
      // 系统文件直接映射、新加速开着就先怪它们（boostEnded）
      boolean plain = v.kind != BootVerdict.Kind.HOST_KILLED && v.kind != BootVerdict.Kind.ASKED && v.kind != BootVerdict.Kind.DATA_ERROR && v.kind != BootVerdict.Kind.WIPE_REQUEST;
      String back = reached || d.measured ? "" : adaptBooted(c, false, plain && !hostKilled && !direct.used() && !boost.active() && !extras.active() && !BootDoctor.gfx(pl.remedy));
      if (!back.isEmpty()) pl = new BootDoctor.Plan(pl.again, pl.remedy, pl.text + "。" + back);
      note(BootDoctor.TAG + pl.text);
      if (!reached && !d.measured) recoveryNote(c, d, v, pl);
      if (pl.again && !reached) toast("「" + c.name + "」" + pl.text);
    }
    if (key != null && !asked && trialStep == null && trialing(c) == null) {
      pl = key;
      note(TeeKeys.TAG + pl.text);
      if (pl.again) toast("「" + c.name + "」" + pl.text);
    }
    plan = pl;
    kernBoth(c, d, v, reached, asked, pl);
    if (gg == null) return;
    if (!asked && se == null && v.looping() && !v.notGpu()) gpuAct(c, gg, gg.loop(v.cause()), pl != null && pl.again && BootDoctor.gfx(pl.remedy));
    boolean plainAgain = pl != null && pl.again && (pl.remedy == BootDoctor.Remedy.AGAIN || pl.whole);  // 还要带着它原样再开：这次先不怪
    boolean spared = gg.adreno != null && !asked && se == null && !gg.reached() && !gg.failed() && !bootMeasured && v.kind == BootVerdict.Kind.HOST_KILLED && !v.looping() && adrenoSpare(c.id);
    gpuAct(c, gg, gg.ended(asked || se != null || plainAgain || v.notGpu() || spared, at), pl != null && pl.again && BootDoctor.gfx(pl.remedy));
    gpuBlamed = !reached && se == null && v.gpuNew && gg.failed();
    android.content.SharedPreferences.Editor ed = store.prefs().edit().remove(GPU_BOOT).remove(GPU_RUN);
    if (gg.adreno != null) ed.putString(ADRENO_STEPS + c.id, adrenoText(gg.adreno, gg.why()));
    gpuSteps = null;  // 开完了：看存着的那句
    if (gg.reached()) ed.remove(GPU_SOFT + c.id);  // 开完了、也好好停了：以前那点疑问不用再提
    else if (se == null && !bootMeasured && !v.stuck() && !v.systemFault() && gg.hung(asked, ms)) ed.putString(GPU_SOFT + c.id, new CohostGuard.Note(System.currentTimeMillis(), c.id, GpuGuard.hungText(ms, at)).toText());
    ed.apply();
  }

  private void guardAct(VmConfig c, CohostGuard g, int act) {
    if (act == CohostGuard.NONE) return;
    if (kernDoubt && !bootMeasured && !hostKilled) {  // 丢过进程的新内核不能转正；加速先不怪
      kernOut(c, g.why());
      return;
    }
    store.prefs().edit().remove(ACCEL_BOOT).apply();
    // 只关这次真的带着的，提示里也只写关掉了的
    List<String> off = new ArrayList<>(g.accel);
    boolean mapped = off.remove(RunMode.DIRECT_TITLE);
    if (!off.isEmpty()) accelOff();
    if (mapped && direct.guarded(g.why())) off.add(RunMode.DIRECT_TITLE);
    if (!off.isEmpty()) guardSay(c, CohostGuard.accelText(c.name, g.why(), off));
  }

  // ---- 用快速模式开吗（QuickStart）：第一台建好时问一次；同意了的第一次没开成就换回安全模式 ----

  /** App 自己重启它、好换回安全模式的原因；没有是 null */
  private volatile String quickGiveUp;
  /** 刚结束的这次怪的是快速模式：别的都不记 */
  private boolean quickBlamed;
  /** 这次开机已经说过「还在往前走」 */
  private volatile boolean quickMoving;

  private String quickState() {
    return store.prefs().getString(QuickStart.PREF, null);
  }

  private void quickSet(String s) {
    store.prefs().edit().putString(QuickStart.PREF, s).apply();
  }

  /** 用户自己选过运行方式、打开过加速，或者手写了 cohost= */
  private boolean quickChosen() {
    boolean on = store.prefs().contains("runMode") || store.prefs().getBoolean(RunMode.TLB_BATCH_PREF, false);
    for (RunMode.Accel a : RunMode.ACCEL) on |= store.prefs().getBoolean(a.pref, false);
    return on || RunMode.policy(Arrays.asList(extraArgs().split("\\s+"))) != null;
  }

  /** App 刚打开：以前就有虚拟机的，一次也不问 */
  private void quickOpen() {
    String was = quickState(), s = QuickStart.atOpen(was, !store.list().isEmpty(), quickChosen());
    if (s != null && !s.equals(was)) quickSet(s);
  }

  /** 界面上新建好了一台 */
  void quickMade(VmConfig c) {
    String was = quickState(), s = QuickStart.made(was, c.id, store.list().size(), quickChosen());
    if (!s.equals(was)) quickSet(s);
  }

  /** 开这台之前要不要先问用不用快速模式 */
  boolean quickAsk(VmConfig c) {
    String s = quickState();
    if (s == null || !QuickStart.asks(s, c.id)) return false;
    QuickStart.Facts f = new QuickStart.Facts();
    f.arm64 = QuickStart.arm64();
    f.limitOff = HostFacts.phantomLimitOff();
    f.chosen = quickChosen();
    f.maker = store.isMaker(c);
    f.gpuPass = c.gpuPass();
    f.booted = c.lastRun > 0;
    f.failed = guardNote() != null || recovery(c) != null;
    return QuickStart.ask(s, c.id, f);
  }

  /** 用户同意了：快速模式和七项加速一起打开。没开成时一起关（{@link #quickBack}） */
  void quickYes(VmConfig c) {
    android.content.SharedPreferences.Editor ed = store.prefs().edit().putInt("runMode", 1).putString(QuickStart.PREF, QuickStart.tryOn(c.id));
    for (RunMode.Accel a : RunMode.ACCEL) ed.putBoolean(a.pref, true);
    ed.apply();
    changed();
  }

  /** 不用：什么都不改，以后也不问 */
  void quickNo() {
    quickSet(QuickStart.NO);
  }

  /** 用户在设置里自己选了运行方式：照他的，不再问，开不成也不替他换 */
  void quickSettled() {
    if (QuickStart.open(quickState())) quickSet(QuickStart.DONE);
  }

  /** 换回了安全模式，还没看过的那句话；没有是 null。c = 只要这台的，null = 不管哪台 */
  String quickSay(VmConfig c) {
    CohostGuard.Note n = QuickStart.BACK.equals(quickState()) ? guardNote() : null;
    return n == null || c != null && !n.vm.equals(c.id) ? null : n.text;
  }

  void quickSeen() {
    if (QuickStart.BACK.equals(quickState())) quickSet(QuickStart.SEEN);
    changed();
  }

  /** 正在试快速模式的那台；没有是 null */
  private VmConfig quickVm() {
    if (runMode() != 1 || RunMode.policy(Arrays.asList(extraArgs().split("\\s+"))) != null) return null;
    String s = quickState();
    if (s != null) for (VmConfig v : store.list()) if (QuickStart.trying(s, v.id)) return v;
    return null;
  }

  /** 这次开机是不是在试快速模式：实验室、测速、自检开的不算 */
  private boolean quickBoot(VmConfig c, BootDoctor d) {
    VmConfig q = quickVm();
    return q != null && q.id.equals(c.id) && bootMode == 1 && !bootTest && d != null && !d.noRetry();
  }

  /** 换回安全模式：只关同意时打开的那些，用户自己已经关掉的本来就是关的 */
  private void quickBack(VmConfig c, String text) {
    wantMode = 0;
    android.content.SharedPreferences.Editor ed = store.prefs().edit().putInt("runMode", 0).remove(ACCEL_BOOT).putString(QuickStart.PREF, QuickStart.BACK)
        .putString(GUARD_NOTE, new CohostGuard.Note(System.currentTimeMillis(), c.id, text).toText());
    for (RunMode.Accel a : RunMode.ACCEL) ed.putBoolean(a.pref, false);
    ed.apply();
    quickBlamed = true;
    changed();
  }

  /** 换回安全模式马上再开。用一个新的 doctor：安全模式的这次要和一直用安全模式的一字不差，再有事也从头数 */
  private BootDoctor.Plan quickAgain(VmConfig c, BootDoctor d, String text) {
    quickBack(c, text);
    BootDoctor n = newDoctor(c);
    n.ksuSafe = d.ksuSafe;
    n.bpfSkip = d.bpfSkip;
    doctor = n;
    return new BootDoctor.Plan(true, null, text + "，这就再开一次");
  }

  /** 一次开机结束了。返回接着怎么办；null = 不怪快速模式，照平常的 */
  private BootDoctor.Plan quickEnded(VmConfig c, BootDoctor d, BootVerdict v, boolean reached, boolean restart, boolean asked, String at) {
    String gave = quickGiveUp;
    quickGiveUp = null;
    if (!quickBoot(c, d)) return null;
    boolean early = reached && SystemClock.elapsedRealtime() - bootDoneAt < STEADY_MS;
    QuickStart.After a = QuickStart.after(hostKilled ? BootVerdict.Kind.HOST_KILLED : v.kind, reached, restart, asked, bootSlow || v.stuck() || v.looping(), gave != null, sawPowerDown || lastExit == 0, early);
    if (a == QuickStart.After.DONE) quickSet(QuickStart.DONE);
    if (a == QuickStart.After.DONE || a == QuickStart.After.KEEP) return null;
    String why = gave != null ? gave : v.cause(), text = reached ? QuickStart.brokeText(why) : QuickStart.backText(why);
    if (a == QuickStart.After.AGAIN) return quickAgain(c, d, text);
    if (!asked && !reached) {  // 不马上再开的：要说清楚接着该做什么
      quickBack(c, text);
      return new BootDoctor.Plan(false, null, d.next(v, false, restart, bootOn, at).text + "。已经换回安全模式");
    }
    quickBack(c, text);
    note(BootDoctor.TAG + text);
    toast(text);
    return new BootDoctor.Plan(false, null, text);
  }

  private boolean quickCanRestart(VmConfig c, BootVerdict v) {
    return v != null && !v.ours && quickGiveUp == null && quickBoot(c, doctor) && stage < DONE && !stopping && !shuttingDown && rebootReqAt == 0;
  }

  /** 看得出开不成了（反复崩、停住不动）：替用户重启，换回安全模式。还没到过桌面，没有做了一半的事 */
  private boolean quickLoop(VmConfig c, BootVerdict v) {
    if (!quickCanRestart(c, v)) return false;
    quickRestart(v, v.cause());
    return true;
  }

  /** 开了很久没到桌面：停住了就换回安全模式，还在往前走就过一会儿再看，和 {@link #selSlow} 一样 */
  private boolean quickSlow(VmConfig c, Process p) {
    BootVerdict v = verdict;
    if (!quickCanRestart(c, v)) return false;
    selStep();
    long left = SelinuxMode.STILL_MS - (SystemClock.elapsedRealtime() - selStageAt);
    if (left <= 0) {
      quickRestart(v, SelinuxMode.slowText(STAGES[stage][1]));
      return true;
    }
    if (!quickMoving) {
      quickMoving = true;
      note(BootDoctor.TAG + QuickStart.movingText());
      toast(QuickStart.movingText());
    }
    ui.postDelayed(() -> {
      if (vm == p && verdict == v) quickSlow(c, p);
    }, left);
    return true;
  }

  private void quickRestart(BootVerdict v, String why) {
    quickGiveUp = why;
    v.ours = true;
    String t = "快速模式没开成：" + why + "。这就重启，换回安全模式";
    note(BootDoctor.TAG + t);
    toast(t);
    setStatus(t, WORK);
    failedGone();
    rebootOurs(false);
  }

  /** 到桌面了：好好用了一阵才算开好 */
  private void quickBooted(VmConfig c) {
    Process p = vm;
    if (quickBoot(c, doctor)) ui.postDelayed(() -> {
      if (vm == p && p != null && stage >= DONE && quickBoot(c, doctor)) quickSet(QuickStart.DONE);
    }, STEADY_MS);
  }

  // ---- 内核转正（KernelTrust）：新内核没转正就开不成，换包里的上一版再开，排在所有别的退路前面 ----

  /** 这次（没开着就是上次）开机用的上一版内核；用自带的是 null */
  private volatile KernelTrust.Prev kernPrev;
  /** 这次用的是自带的内核，它还没转正，而且有上一版可换 */
  private volatile boolean kernDoubt;
  /** 这台的这个系统以前到过桌面：什么样的开不成都先怪新内核；没到过的（自带的系统除外，见 kernStock）只认内核自己停了的 */
  private volatile boolean kernHad;
  /** App 自带的系统：没到过桌面也知道它是好的，反复崩、自己重启的也先怪新内核。第一次开机可能很久，光是慢不算 */
  private volatile boolean kernStock;
  /** 每 10 秒一格：这次开了几格、开机步骤几格没动。手机把 App 冻住、睡着的时候不走，解冻也只补一格，不会算成卡住 */
  private volatile int kernTicks, kernStill, kernStage;
  private static final int KERN_TICK_MS = 10_000;
  private volatile String kernMode = KernelTrust.SAFE;
  /** App 自己重启它、好换上一版内核的原因；没有是 null */
  private volatile String kernGiveUp;
  /** 刚结束的这次怪的是新内核：别的一样都不记 */
  private volatile boolean kernBlamed;
  /** 没能写进 kernel.json 的（存储满了）：App 开着时照样算数 */
  private final java.util.Map<String, KernelTrust.Record> kernUnsaved = new java.util.concurrent.ConcurrentHashMap<>();
  private final Object kernSync = new Object();

  /** 正在跑（没开着就是上次用）的内核 */
  File kernelFile() {
    KernelTrust.Prev p = kernPrev;
    return p != null ? p.kernel : nativeLib(KernelTrust.LIB);
  }

  /** 包里能用的上一版；没带、和自带的是同一份都是 null */
  private KernelTrust.Prev kernHave() {
    KernelTrust.Prev p = KernelTrust.Prev.load(ctx);
    String sha = p == null ? null : KernelTrust.sha(nativeLib(KernelTrust.LIB));
    return sha == null || sha.equals(p.sha) ? null : p;
  }

  private static File kernFile(VmConfig c) {
    return new File(c.dir, KernelTrust.FILE);
  }

  /** 这台的记录。要读文件 */
  private KernelTrust.Record kernRecord(VmConfig c) {
    KernelTrust.Record r = kernUnsaved.get(c.id);
    return r != null ? r : KernelTrust.Record.load(kernFile(c), KernelTrust.sha(nativeLib(KernelTrust.LIB)));
  }

  private void kernSave(VmConfig c, KernelTrust.Record r) {
    try {
      r.save(kernFile(c));
      kernUnsaved.remove(c.id);
    } catch (IOException e) {
      kernUnsaved.put(c.id, r);
      note("注意：记不下内核的情况（" + e.getMessage() + "）");
    }
  }

  private String kernSys(VmConfig c) {
    return c.system + "|" + store.infoOf(c);
  }

  /** 这台现在（没开着就是下次）用上一版内核；点过「按原来的方式再试」的，开着时也不算了 */
  private boolean kernOld(VmConfig c) {
    return (!isRunning(c) || kernPrev != null) && kernRecord(c).old && kernHave() != null;
  }

  /** 这次开机用哪份内核 */
  private void kernPick(VmConfig c, KernelTrust.Record r) {
    KernelTrust.Prev p = kernHave();
    kernMode = RunMode.wantsCohostAll(bootMode, Arrays.asList(bootExtra.split("\\s+"))) ? KernelTrust.ALL : KernelTrust.SAFE;
    kernPrev = r.old ? p : null;
    kernDoubt = p != null && !r.old && !r.ok.contains(kernMode);
    kernStock = !c.isGsi();
    kernHad = r.good != null ? r.sys.equals(kernSys(c)) : c.bootSec > 0;
    String t = KernelTrust.TAG + (kernPrev != null ? "这次用上一版（" + p.from + " 的 " + KernelTrust.cut(p.sha) + "），App 自带的 " + KernelTrust.cut(r.sha) + " 没开成过：" + r.why
        : "App 自带的 " + KernelTrust.cut(r.sha) + (kernDoubt ? "，还没转正" + (r.oldFailed ? "（上次两份都没开成，从自带的重新试）" : "") + "，开不成就换上一版（" + p.from + "）" : p == null ? "，包里没有上一版" : "，已转正"));
    writeLog(t);
    post(t);
  }

  /** 这次带着的每一样和它的值，转正时存成「上次能开的整套」 */
  private java.util.Map<BootDoctor.Remedy, String> kernSet(java.util.Set<BootDoctor.Remedy> on, List<String> accel) {
    java.util.Map<BootDoctor.Remedy, String> m = new java.util.EnumMap<>(BootDoctor.Remedy.class);
    for (BootDoctor.Remedy r : on) m.put(r, "");
    if (on.contains(BootDoctor.Remedy.ACCEL)) m.put(BootDoctor.Remedy.ACCEL, String.join("、", accel) + "|" + boost.now() + "|" + tune.active());
    if (on.contains(BootDoctor.Remedy.ARGS)) m.put(BootDoctor.Remedy.ARGS, bootExtra);
    if (on.contains(BootDoctor.Remedy.JIT)) m.put(BootDoctor.Remedy.JIT, String.valueOf(bpfJit()));
    return m;
  }

  /** 到桌面了：稳这么久就转正 */
  private void kernBooted(VmConfig c) {
    Process p = vm;
    BootDoctor d = doctor;
    ui.postDelayed(() -> {
      if (vm != p || p == null || d == null || stage < DONE || stopping || shuttingDown || rebootReqAt != 0) return;
      new Thread(() -> {
        if (vm == p) kernSteady(c, d);
      }, "kernel-ok").start();  // 要解开 ramdisk、写文件
    }, KernelTrust.STEADY_MS);
  }

  /** 这样能开：自带的内核在这种模式里转正，这一整套记下来。测试、自己试的那几次不算 */
  private void kernSteady(VmConfig c, BootDoctor d) {
    if (bootTest || trialBoot || d.measured) return;
    synchronized (kernSync) {
      KernelTrust.Record r = kernRecord(c);
      KernelTrust.Prev p = kernPrev;
      if (p != null) r.oldWorks = true;
      else if (r.old) return;  // 这次丢过进程（kernOut），或者用户刚换了主意
      else {
        r.again();  // 以前两份都没开成的那段过去了
        if (r.ok.add(kernMode) && kernHave() != null) logOnly(KernelTrust.TAG + "App 自带的 " + KernelTrust.cut(r.sha) + " 转正了");
      }
      r.sys = kernSys(c);
      r.good = new java.util.EnumMap<>(BootDoctor.Remedy.class);
      r.good.putAll(d.now);
      String ksu = d.off.contains(BootDoctor.Remedy.RAMDISK) ? null : BootLoader.patchedFamily(c.dir);
      if (ksu != null) r.good.put(BootDoctor.Remedy.RAMDISK, ksu);
      r.goodSha = p != null ? p.sha : r.sha;
      r.goodTime = System.currentTimeMillis();
      kernSave(c, r);
      kernDoubt = false;
    }
  }

  /** 新内核不行：以后用上一版 */
  private void kernOut(VmConfig c, String why) {
    synchronized (kernSync) {
      KernelTrust.Record r = kernRecord(c);
      if (r.old) return;
      r.bad(why, STAGES[stage][1], System.currentTimeMillis());
      kernSave(c, r);
    }
    note(KernelTrust.TAG + why + "，以后开机用上一版");
  }

  /**
   * 一次开机结束了：没转正的新内核没开成（或者到了桌面没稳住）就换上一版。返回接着怎么办；null = 不怪内核，照平常的。
   * 手机杀的、虚拟机里要求重启的、看得出是直通的错的不算；用户自己停的，要等得够久、或者已经看得出开不成才算。
   */
  private BootDoctor.Plan kernEnded(VmConfig c, BootDoctor d, BootVerdict v, GpuGuard gg, boolean reached, boolean restart, boolean asked, String at) {
    boolean gave = kernGiveUp != null && !reached;
    kernGiveUp = null;
    if (reached && (restart ? asked || v.kind == BootVerdict.Kind.ASKED : sawPowerDown || lastExit == 0)) {  // 干净关机
      kernSteady(c, d);
      return null;
    }
    if (kernPrev != null && !reached && !bootTest && !d.measured && !hostKilled && (asked ? bootSlow || v.looping() || v.stuck() : v.kind != BootVerdict.Kind.HOST_KILLED && v.kind != BootVerdict.Kind.ASKED)) {
      synchronized (kernSync) {
        KernelTrust.Record r = kernRecord(c);
        if (r.old && !r.oldWorks && !r.oldFailed) {
          r.oldFailed = true;
          kernSave(c, r);
        }
      }
    }
    if (!kernDoubt || bootTest || d.measured || v.kind == BootVerdict.Kind.ASKED) return null;
    if (!gave) {
      if (hostKilled || v.kind == BootVerdict.Kind.HOST_KILLED || !asked && (lastExit < 0 || lastExit == 137 || lastExit == 9)) return null;
      if (!reached && gg != null && gg.failed()) return null;
      if (asked && (reached || !kernKnown(v) || !bootSlow && !v.looping() && !v.stuck() && !kernWaited(c))) return null;
      if (!asked && !reached && !kernHad && !kernStock && !KernelTrust.died(v)) return null;
    }
    String why = v.kind == BootVerdict.Kind.UNKNOWN && v.reason.isEmpty() && !asked ? v.cause() + "（" + exitReason(lastExit) + "）" : asked && !v.looping() && !v.stuck() ? "开了很久没到桌面" : v.cause();
    kernOut(c, why);
    if (v.kind == BootVerdict.Kind.DATA_ERROR || v.kind == BootVerdict.Kind.WIPE_REQUEST) return null;  // 照平常的停下来说清楚，下次用上一版
    kernBlamed = true;
    if (asked) {
      String t = why + "，下次开机用上一版内核";
      note(BootDoctor.TAG + t);
      toast("「" + c.name + "」" + t);
    }
    return new BootDoctor.Plan(true, null, why + "。这就再开一次：" + KernelTrust.TITLE);
  }

  /** 现在这个样子怪得到内核：连 vinit 都没起来的；以前到过桌面的；App 自带的系统反复崩、停住的 */
  private boolean kernKnown(BootVerdict v) {
    return kernHad || stage == 0 || kernStock && (v.looping() || v.stuck());
  }

  /** 用户停掉它以前等得够久了：内核那一步 90 秒；后面的要比平时久三倍，而且半分钟没往前走。平时要多久都不知道的不算 */
  private boolean kernWaited(VmConfig c) {
    long ms = (long) kernTicks * KERN_TICK_MS;
    return ms >= BadBoots.WAITED_MS && (stage == 0 || c.bootSec > 0 && ms >= 3000L * c.bootSec && kernStill >= 3);
  }

  private boolean kernCanRestart(BootVerdict v) {
    BootDoctor d = doctor;
    return kernDoubt && v != null && kernKnown(v) && !v.ours && kernGiveUp == null && d != null && !d.measured && !bootTest && stage < DONE && !stopping && !shuttingDown && rebootReqAt == 0;
  }

  /** 看得出开不成了（反复崩、停住不动）：替用户重启，换上一版内核 */
  private boolean kernLoop(VmConfig c, BootVerdict v) {
    if (!kernCanRestart(v)) return false;
    kernRestart(v, v.cause());
    return true;
  }

  /** 卡住不动了就换上一版内核：内核那一步平常几秒，2 分钟就算；后面的要先开了 {@link CohostGuard#SLOW_MS}，又有 3 分钟没往前走 */
  private void kernWatch(Process p) {
    ui.postDelayed(() -> {
      BootVerdict v = verdict;
      if (vm != p || stage >= DONE || v == null) return;
      kernTicks++;
      kernStill = stage == kernStage ? kernStill + 1 : 0;
      kernStage = stage;
      if (kernCanRestart(v) && (stage == 0 ? kernStill >= 12 : bootSlow && kernStill >= SelinuxMode.STILL_MS / KERN_TICK_MS)) {
        bootSlow = true;
        kernRestart(v, "开了 " + kernTicks * KERN_TICK_MS / 60_000 + " 分钟还没到桌面，卡在「" + STAGES[stage][1] + "」");
        return;
      }
      kernWatch(p);
    }, KERN_TICK_MS);
  }

  private void kernRestart(BootVerdict v, String why) {
    kernGiveUp = why;
    v.ours = true;
    String t = why + "。这就重启一次：" + KernelTrust.TITLE;
    note(BootDoctor.TAG + t);
    toast(t);
    setStatus(t, WORK);
    failedGone();
    Process p = vm;
    if (p == null) return;
    boolean deaf = v.stuck() || stage < SHELL_STAGE;  // 里面还没有人接重启，/data 也没挂
    if (deaf) p.destroy();
    else rebootOurs(false);
    ui.postDelayed(() -> {  // 卡死的内核可能连停也不理
      if (vm == p && stage < DONE) killCheck(p, true);
    }, deaf ? 10_000 : 45_000);
  }

  /** 上一版从没到过桌面，能自动试的也都试完了：下次点开机从自带的重新开始。不然错怪了一次、上一版又配不上，这台就再也开不了；一次点开机里还是不来回换 */
  private void kernBoth(VmConfig c, BootDoctor d, BootVerdict v, boolean reached, boolean asked, BootDoctor.Plan pl) {
    if (kernPrev == null || reached || bootTest || d.measured || hostKilled || trialStep != null || trialing(c) != null || (pl != null ? pl.again : !asked)) return;
    if (asked ? !bootSlow && !v.looping() && !v.stuck() : v.kind == BootVerdict.Kind.HOST_KILLED || v.kind == BootVerdict.Kind.ASKED) return;
    if (v.kind == BootVerdict.Kind.DATA_ERROR || v.kind == BootVerdict.Kind.WIPE_REQUEST) return;
    synchronized (kernSync) {
      KernelTrust.Record r = kernRecord(c);
      if (!r.old || r.oldWorks || !r.oldFailed) return;
      r.old = false;
      kernSave(c, r);
    }
    note(KernelTrust.TAG + "两份都没开成，下次开机从 App 自带的重新试");
  }

  // ---- 自动恢复（BootVerdict / BootDoctor）：没到桌面就看原因，少带一样再开一次；能到桌面的办法按虚拟机记着 ----

  private volatile BootVerdict verdict;
  /**
   * 用户点一次开机一个；一路自动再开都是它，两次之间由 {@link Retry} 带着。只有 start() 接了的那次、和它的虚拟机线程（到 vm 变空为止）会换它，
   * 别处只读：没开成的请求碰不到别人的。
   */
  private volatile BootDoctor doctor;
  /** 在桌面上好好用了这么久，再出事就从头数 */
  static final long STEADY_MS = 10 * 60_000L;
  private volatile BootDoctor.Plan plan;
  /** 这次开机带着哪些能不带的 */
  private volatile java.util.Set<BootDoctor.Remedy> bootOn;
  private volatile boolean bootTest, bootSlow;
  /** 实验室、两种模式对比开的这一次：没成也不记成这台以后怎么开 */
  private volatile boolean bootMeasured;
  /** 实验室要的那次开机（或重启），和它后面接着开的 */
  private volatile boolean labBoot;
  /** 这次开机用的附加内核参数 */
  private volatile String bootExtra = "";

  private static File recoveryFile(VmConfig c) {
    return new File(c.dir, BootDoctor.Memory.FILE);
  }

  /** 换了系统、换了 App 版本就不一样 */
  String recoveryKey(VmConfig c) {
    return c.system + "|" + store.infoOf(c) + "|" + appCode();
  }

  private int appCode() {
    try {
      return ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionCode;
    } catch (Exception e) {
      return 0;
    }
  }

  private void recoverySave(VmConfig c, BootDoctor d, String state, String text) {
    try {
      new BootDoctor.Memory(recoveryKey(c), state, d, text, recovery(c), System.currentTimeMillis()).save(recoveryFile(c));
    } catch (IOException e) {
      note("注意：记不下这次的开机情况（" + e.getMessage() + "）");
    }
  }

  /** 没到桌面：记下经过。被手机杀掉的、自己要求关机的说明不了开机方式，已经有办法就不动它 */
  private void recoveryNote(VmConfig c, BootDoctor d, BootVerdict v, BootDoctor.Plan pl) {
    if (v.kind == BootVerdict.Kind.ASKED && pl.again) return;
    BootDoctor.Memory m = recovery(c);
    if ((v.kind == BootVerdict.Kind.ASKED || v.kind == BootVerdict.Kind.HOST_KILLED && !v.looping()) && m != null && (m.usable() || BootDoctor.Memory.MORE.equals(m.state))) return;
    recoverySave(c, d, pl.again ? BootDoctor.Memory.TRYING : pl.remedy != null ? BootDoctor.Memory.MORE : BootDoctor.Memory.FAILED, pl.text);
  }

  /** 这台上次没开成、或者换了方式才开成的记录；没有是 null */
  BootDoctor.Memory recovery(VmConfig c) {
    BootDoctor.Memory m = BootDoctor.Memory.load(recoveryFile(c));
    return m != null && m.key.equals(recoveryKey(c)) ? m : null;
  }

  /** 系统或 App 换过了：以前记的不算，按原来的方式再试。直通是那时一起关的，也放开 */
  private void recoveryExpire(VmConfig c) {
    BootDoctor.Memory m = BootDoctor.Memory.load(recoveryFile(c));
    if (m == null || m.key.equals(recoveryKey(c))) return;
    if (m.has(BootDoctor.Remedy.GPU)) store.prefs().edit().remove(GPU_FAIL + c.id).apply();
    if (m.has(BootDoctor.Remedy.ADRENO)) store.prefs().edit().remove(ADRENO_FAIL + c.id).apply();
    recoveryFile(c).delete();
  }

  /** 用户点了「按原来的方式再试一次」：换成上一版内核的，也重新试自带的 */
  void recoveryForget(VmConfig c) {
    KernelTrust.Record r = kernRecord(c);
    if (r.old) {
      r.again();
      kernSave(c, r);
    }
    recoveryDrop(c);
  }

  /** 某一样换过了，记着的办法不算：内核是另一回事，不动 */
  private void recoveryDrop(VmConfig c) {
    BootDoctor.Memory m = recovery(c);
    recoveryFile(c).delete();
    if (m != null && (m.has(BootDoctor.Remedy.GPU) || m.has(BootDoctor.Remedy.ADRENO))) gpuTryAgain(c);
    changed();
  }

  /** init_boot 换过了：以前记着「不带 KernelSU」的，按原来的方式再试，不然新装的加载不上 */
  private void recoveryRamdisk(VmConfig c) {
    BootDoctor.Memory m = recovery(c);
    if (m != null && m.has(BootDoctor.Remedy.RAMDISK)) recoveryDrop(c);
  }

  /** 用户重新打开了这一样：记着「不带它」的那几台，按原来的方式再试 */
  void recoveryAllow(BootDoctor.Remedy r) {
    for (VmConfig c : store.list()) {
      BootDoctor.Memory m = recovery(c);
      if (m != null && m.has(r)) recoveryDrop(c);
    }
  }

  /** 下次开机照记着的办法开时，哪些不带 */
  private java.util.Set<BootDoctor.Remedy> recoveryOff(VmConfig c) {
    BootDoctor.Memory m = recovery(c);
    java.util.EnumSet<BootDoctor.Remedy> off = java.util.EnumSet.noneOf(BootDoctor.Remedy.class);
    if (m == null) return off;
    off.addAll(m.way());
    if (!m.wayArgs().equals(extraArgs())) off.remove(BootDoctor.Remedy.ARGS);  // 参数改过了：就是要试新的
    if (gpuFailure(c) == null) off.remove(BootDoctor.Remedy.GPU);
    if (gpuAdrenoFailure(c) == null) off.remove(BootDoctor.Remedy.ADRENO);
    return off;
  }

  private BootDoctor newDoctor(VmConfig c) {
    recoveryExpire(c);
    BootDoctor.Memory m = recovery(c);
    BootDoctor d = new BootDoctor(m);
    java.util.Set<BootDoctor.Remedy> off = recoveryOff(c);
    for (BootDoctor.Remedy r : BootDoctor.Remedy.values()) if (d.off.contains(r) && !off.contains(r)) d.allow(r);
    if (gpuFailure(c) == null) d.allow(BootDoctor.Remedy.GPU);
    if (gpuAdrenoFailure(c) == null) d.allow(BootDoctor.Remedy.ADRENO);
    // 用户点了用 KernelSU 安全模式开：得把 KernelSU 带上
    if (store.prefs().getBoolean(KsuSafeBoot.PREF, false)) d.allow(BootDoctor.Remedy.RAMDISK);
    return d;
  }

  /** 到桌面了：换过方式的记下来，以后都这样开；按原来的方式开成的，把旧记录删掉 */
  private void doctorBooted(VmConfig c) {
    BootDoctor d = doctor;
    if (d == null) return;
    d.ksuSafe = d.bpfSkip = false;  // 一次性的用过了
    if (bootTest || d.measured) return;
    if (d.steps.isEmpty() && d.off.isEmpty()) {
      recoveryFile(c).delete();
      return;
    }
    BootDoctor.Memory m = recovery(c);
    if (!d.steps.isEmpty() || m != null && !BootDoctor.Memory.WORKS.equals(m.state)) recoverySave(c, d, BootDoctor.Memory.WORKS, "");
  }

  /** 换着方式再开的过程还没完 */
  private boolean trying() {
    BootDoctor d = doctor;
    return (running() || busy) && d != null && !d.steps.isEmpty();
  }

  /** 这台正开着、或者这就要自动再开的那次用的；没有是 null */
  private BootDoctor doctorOf(VmConfig c) {
    Retry r = retry;
    return isRunning(c) ? doctor : r != null && r.c == c ? r.doctor : null;
  }

  /** 这台现在（没开着就是下次）不带哪些；用户点过「按原来的方式再试」的，开着时也不算了 */
  private java.util.Set<BootDoctor.Remedy> recoveryNow(VmConfig c) {
    BootDoctor d = doctorOf(c);
    java.util.Set<BootDoctor.Remedy> off = java.util.EnumSet.noneOf(BootDoctor.Remedy.class);
    off.addAll(d != null ? recovery(c) != null ? d.off : off : recoveryOff(c));
    return off;
  }

  /** 这台装了 KernelSU，但这次（没开着就是下次）自动恢复没带它：不是没装好，别让用户去重刷 init_boot */
  boolean ksuLeftOut(VmConfig c) {
    BootDoctor d = doctorOf(c);
    return c.hasRoot() && (d != null ? d.off : recoveryOff(c)).contains(BootDoctor.Remedy.RAMDISK);
  }

  /** 这台现在（没开着就是下次）换了什么方式开机，给界面；和现在的设置比没差别、按原来的方式开的是 null */
  String recoveryWay(VmConfig c) {
    java.util.Set<BootDoctor.Remedy> off = recoveryNow(c);
    List<String> ex = Arrays.asList(extraArgs().split("\\s+"));
    boolean accel = store.prefs().getBoolean(RunMode.TLB_BATCH_PREF, false) || tune.on() || boost.stock() && boost.level() > 0;
    for (RunMode.Accel a : RunMode.ACCEL) accel |= store.prefs().getBoolean(a.pref, false);
    if (!c.gpuPass()) off.remove(BootDoctor.Remedy.GPU);
    if (!c.gpuAdreno()) off.remove(BootDoctor.Remedy.ADRENO);
    if (!accel || !wantsCohostAll()) off.remove(BootDoctor.Remedy.ACCEL);
    if (direct.mode() == 0 || !wantsCohostAll() || RunMode.hasKey(ex, RunMode.DIRECT_ARG)) off.remove(BootDoctor.Remedy.DIRECT);
    if (runMode() != 1 || RunMode.policy(ex) != null) off.remove(BootDoctor.Remedy.SAFE);
    if (!c.hasRoot()) off.remove(BootDoctor.Remedy.RAMDISK);
    if (extraArgs().isEmpty()) off.remove(BootDoctor.Remedy.ARGS);
    if (!wantsBattery() || RunMode.hasKey(ex, GuestDefaults.BATTERY_ARG)) off.remove(BootDoctor.Remedy.BATTERY);
    if (bpfJit() == 0 || RunMode.hasKey(ex, RunMode.JIT_ARG)) off.remove(BootDoctor.Remedy.JIT);
    if (c.ident == null || !c.ident.modem) off.remove(BootDoctor.Remedy.MODEM);
    List<String> l = BootDoctor.names(off);
    if (kernOld(c)) l.add(0, KernelTrust.TITLE);
    return l.isEmpty() ? null : String.join("、", l);
  }

  /** 设置里的「编译 bpf 程序」：{@link RunMode#JIT_VALUES} 的第几个 */
  int bpfJit() {
    return RunMode.jitMode(store.prefs().getString(RunMode.JIT_PREF, "0"));
  }

  /** 设置里要不要虚拟电池 */
  private boolean wantsBattery() {
    return store.prefs().getBoolean(GuestDefaults.PREF_BATTERY, true) && store.prefs().getBoolean(GuestDefaults.PREF_BATTERY_DEV, GuestDefaults.BATTERY_DEV_DEF);
  }

  /** 开了很久还没到桌面 */
  boolean bootSlow(VmConfig c) {
    return bootSlow && isRunning(c) && !booted();
  }

  /** 开了很久没到桌面时，这台页面上说的话：严格模式下 App 会自己换，不能说「不会停它」 */
  String slowText() {
    return selGaveUp() ? "SELinux 严格：" + sel.giveUp + "。正在重启，改用宽容" : selCanRestart() ? SelinuxMode.movingText() : BootDoctor.slowText();
  }

  // ---- 自己试（rom/RomTrial、RomAdapt）：厂商系统开机反复崩的那个组件先不启动，再开一次比一比。学到的在 vms/编号/adapt.json ----

  /** 多久看一眼；到了桌面以后先问桌面和输入法是谁的那段脚本 */
  private static final long TRIAL_TICK_MS = 5000;
  private static final String ADAPT_ASK = "echo \"H $(cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME 2>/dev/null | tail -n 1)\"\n"
      + "echo \"I $(settings get secure default_input_method 2>/dev/null)\"\npm list packages -3 2>/dev/null | sed 's/^package:/O /'\n";

  /** 正在试的那一轮，和是哪台的。两次开机之间也在；结束了（{@link RomTrial#over}）还留着给界面看，直到下一次用户点开机 */
  private volatile RomTrial trial;
  private volatile VmConfig trialVm;
  /** 定下来要停掉虚拟机的那一步（再开一次，或者结束）；null = 还没定，或者不用停 */
  private volatile RomTrial.Step trialStep;
  /** 这次开机是自己试的；到桌面看过两分钟了；正在读日志 */
  private volatile boolean trialBoot, trialSeen, trialLooking;
  /** 上次记到用了多久是什么时候；两次开机之间，等手机变凉、等 App 回到前台各等了多久 */
  private long trialAt, trialHot, trialAway;
  /** 判断和「虚拟机停了」只能有一个先来 */
  private final Object trialLock = new Object();
  /** 每台一份，文件变了（恢复快照这些）重新读 */
  private final java.util.Map<String, Object[]> adapts = new java.util.HashMap<>();

  private RomSlot romOf(VmConfig c) {
    SystemImport gsi = c == null || !c.isGsi() ? null : store.gsiOf(c);
    return gsi == null ? null : gsi.rom();
  }

  /** 这台学到的改动；不是厂商系统是 null。第一次要读文件 */
  RomAdapt adaptOf(VmConfig c) {
    RomTrial t = trialing(c);
    if (t != null) return t.adapt;
    if (c == null || !c.isGsi()) return null;
    synchronized (adapts) {
      File f = new File(c.dir, RomAdapt.FILE);
      String stamp = c.system + " " + f.lastModified() + " " + f.length();
      Object[] old = adapts.get(c.id);
      if (old != null && old[0].equals(stamp)) return (RomAdapt) old[1];
      RomSlot rom = romOf(c);
      if (rom == null) return null;
      String text = null;
      try {
        if (f.length() > 0 && f.length() < 1 << 20) text = new String(java.nio.file.Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
      } catch (IOException ignored) {
        // 当没有这份
      }
      RomAdapt a = RomAdapt.of(text, RomAdapt.key(rom.text()), appCode());
      adapts.put(c.id, new Object[] {stamp, a});
      if (a.interrupted()) adaptSave(c, a);
      return a;
    }
  }

  /** false = 没存下 */
  private boolean adaptSave(VmConfig c, RomAdapt a) {
    synchronized (adapts) {
      File f = new File(c.dir, RomAdapt.FILE);
      try {
        SparseFiles.writeAtomic(f, a.text().getBytes(StandardCharsets.UTF_8));
        adapts.put(c.id, new Object[] {c.system + " " + f.lastModified() + " " + f.length(), a});
        return true;
      } catch (IOException e) {
        note("注意：记不下自己试的结果（" + e.getMessage() + "）");
        return false;
      }
    }
  }

  /** 这台正在试的那一轮；没有、已经结束了是 null */
  private RomTrial trialing(VmConfig c) {
    RomTrial t = trial;
    return t != null && c != null && trialVm == c && t.over() == null ? t : null;
  }

  /** 进度变了：页面和通知一起换 */
  private void trialSay() {
    changed();
    VmService.update(ctx);
  }

  // 给界面的

  /** 正在自己试（两次开机之间也算）。只看内存 */
  public boolean trialOn(VmConfig c) {
    return trialing(c) != null;
  }

  /** 这一轮自己试刚完，这台还没重新开过机。只看内存 */
  public boolean trialOver(VmConfig c) {
    return trial != null && c != null && trialVm == c && trialing(c) == null;
  }

  /** 正在自己试时的 {进度, 上次怎么样, 这次改什么}；没在试是 null。只看内存，通知用 */
  String[] trialLine(VmConfig c) {
    RomTrial t = trialing(c);
    return t == null ? null : new String[] {t.progress(), t.last(), t.doing()};
  }

  /** 这台不能自己试的原因；null = 可以。要读文件 */
  public String trialCannot(VmConfig c) {
    RomAdapt a = adaptOf(c);
    if (a == null) return "只有导入的厂商系统才用得上";
    if (!a.mine && c.userdata().exists()) return "这台已经在用了。App 只给建议，要不要用你来定";
    String why = cannotStart(c);
    return why != null ? why : RomTrial.cannotBegin(trialPhone(c));
  }

  /** 刚导入、还没问过的那台，不能被测试或远程先开掉：平常开过一次就不能再自动试了 */
  static final String TRIAL_FIRST = "这是刚导入的厂商系统，先在它自己的页面上开一次";

  /** 要不要问用户一次「要不要让 App 自己试」：刚导入、还没开过、也没问过。要读文件 */
  public boolean trialAsk(VmConfig c) {
    RomAdapt a = adaptOf(c);
    return a != null && !a.asked && !c.userdata().exists();
  }

  /** 用户说不用：以后不再问，照平常开机就行 */
  public void trialNo(VmConfig c) {
    RomAdapt a = adaptOf(c);
    if (a == null || trialing(c) != null) return;
    a.asked = true;
    adaptSave(c, a);
    changed();
  }

  /** 结果看过了，不再摆在这台的页面上 */
  public void trialRead(VmConfig c) {
    RomAdapt a = adaptOf(c);
    if (a == null) return;
    a.told = true;
    adaptSave(c, a);
    changed();
  }

  /** 用户同意了，开始试。返回做不了的原因，null = 已经开始 */
  public String trialStart(VmConfig c) {
    String why = trialCannot(c);
    if (why != null) return why;
    RomTrial t = new RomTrial(adaptOf(c), known(c));
    if (!adaptSave(c, t.adapt)) {
      t.stop("手机存不进去");
      return "手机存不进去，没有开始";
    }
    trialVm = c;
    start(c, null, false, t);
    changed();
    return null;
  }

  /** 停下，不再试（虚拟机一起关掉）。能用的那几条留着，以后可以重新来一轮 */
  public void trialStop(VmConfig c) {
    if (trialing(c) != null) shutdown();
  }

  /** 界面上的一条改动 */
  public static final class AdaptRow {
    public final String id, title, why, effect;
    /** auto = 到桌面以后看着反复崩，自动停的 */
    public final boolean on, byUser, auto;
    public final RomAdapt.State state;

    AdaptRow(RomAdapt.Item i) {
      id = i.act.id();
      title = i.act.title();
      why = i.why;
      effect = i.effect();
      on = i.state == RomAdapt.State.ON || i.state == RomAdapt.State.TRYING;
      byUser = i.byUser;
      auto = i.auto;
      state = i.state;
    }

    @Override
    public String toString() {
      return id + "\n" + title + "\n" + why + "\n" + effect + "\n" + on + auto + "\n" + state;
    }
  }

  /** 自己试的情况，给界面。不会变，每次刷新重新取 */
  public static final class TrialView {
    /** NONE 没试过；RUNNING 正在试；GOOD 能用；USABLE 能用但还有问题；FAILED 没成；PAUSED 停下了，没试完 */
    public final RomAdapt.Run state;
    /** 正在试时：第几次、用了多久；上次怎么样、这次改了什么。别的时候是空串 */
    public final String progress, about, last, doing;
    /** 结束以后的一句话；没有是空串 */
    public final String result;
    /** 能复制的短报告；没试过是空串 */
    public final String report;
    /** 用户看过这一轮的结果了；问过要不要自己试了；/data 还是自己试时建的，用户没用过（平常开一次机就不是了，也就不能再自动试） */
    public final boolean told, asked, mine;
    /** 开机前就定好、没被用户关掉的有几处 */
    public final int fixes;
    public final int tries, starts;
    public final List<AdaptRow> rows = new ArrayList<>();

    TrialView(RomAdapt a, RomTrial t, String system, int fixes) {
      this.fixes = fixes;
      mine = a.mine;
      state = a.run;
      last = t == null ? "" : t.last();
      doing = t == null ? "" : t.doing();
      report = a.report(system);
      told = a.told;
      asked = a.asked;
      progress = t == null ? "" : t.progress();
      about = t == null ? "" : t.about();
      result = a.result;
      tries = a.tries;
      starts = a.starts;
      for (RomAdapt.Item i : a.all()) rows.add(new AdaptRow(i));
    }

    /** 一样就不重画 */
    @Override
    public boolean equals(Object o) {
      return o instanceof TrialView && o.toString().equals(toString());
    }

    @Override
    public int hashCode() {
      return toString().hashCode();
    }

    @Override
    public String toString() {
      return state + "\n" + progress + "\n" + last + "\n" + doing + "\n" + report + "\n" + told + asked + mine + fixes + "\n" + rows;
    }
  }

  /** 不是厂商系统是 null。要读文件（读过一次就在内存里） */
  public TrialView trialView(VmConfig c) {
    RomAdapt a = adaptOf(c);
    RomSlot rom = a == null ? null : romOf(c);
    if (rom == null) return null;
    java.util.Set<String> off = a.skipped();
    return new TrialView(a, trialing(c), rom.title(), (int) romFixes(c).stream().filter(x -> !off.contains(x.id())).count());
  }

  /** 开机前就定好的每一处改动，不含试出来的；不是厂商系统是空的。要读文件 */
  public List<RomFix> romFixes(VmConfig c) {
    RomSlot rom = romOf(c);
    if (rom == null) return new ArrayList<>();
    List<RomFix> l = new ArrayList<>(rom.fixes(lean(), store.prefs().getBoolean(QUEUES_PREF, false), romSkip(c)));
    if (noStops()) l.removeIf(x -> x.kind == RomFix.Kind.COMPONENT);
    return l;
  }

  /** 这台是不是「有蓝牙适配器、状态一直是关」的（vinit 的 rom_keeps_bt）：标准布局的厂商系统，附加内核参数没有写 vm.rom.bt=0 */
  public boolean btOff(VmConfig c) {
    RomSlot rom = romOf(c);
    return rom != null && !rom.oplus() && !Arrays.asList(extraArgs().split("\\s+")).contains("vm.rom.bt=0");
  }

  /** 上面那些里用户关掉的，放的是 {@link RomFix#id} */
  public java.util.Set<String> romFixesOff(VmConfig c) {
    RomAdapt a = adaptOf(c);
    return a == null ? new java.util.HashSet<>() : a.skipped();
  }

  /**
   * 拨一条改动的开关，下次开机生效。id = {@link AdaptRow#id}，用户关掉的，App 不会再自己打开；
   * 也认 {@link RomFix#id}（只有能单独关的）。返回做不了的原因
   */
  public String adaptSwitch(VmConfig c, String id, boolean on) {
    RomAdapt a = adaptOf(c);
    boolean fix = a != null && romFixes(c).stream().anyMatch(x -> x.canTurnOff() && x.id().equals(id));
    if (!fix && a != null && on && !a.may(id)) return "这个程序不能停：系统可能离不开它";
    if (fix) a.fix(id, on);
    else if (a == null || !a.set(id, on)) return "没有这一条了";
    if (!fix && a.unstop(id) != null && isRunning(c) && stage >= DONE && !trialBoot)  // 开着的时候停的，现在就能放回来
      new Thread(() -> {
        if (CrashWatch.clean(a, s -> guest.run(s, 30_000))) adaptSave(c, a);
      }, "crash-back").start();
    if (!adaptSave(c, a)) return "手机存不进去，这次开着 App 时算数，重开 App 就没了";
    changed();
    return null;
  }

  // 引擎里

  private RomTrial.Known known(VmConfig c) {
    RomTrial.Known k = new RomTrial.Known();
    RomSlot rom = romOf(c);
    if (rom != null) k.plan = rom.plan(lean(), store.prefs().getBoolean(QUEUES_PREF, false), romSkip(c));
    if (rom != null) k.sdk = rom.sdk();
    k.typed.addAll(Identity.typedProps(Arrays.asList(extraArgs().split("\\s+"))));
    return k;
  }

  /** 问虚拟机：桌面和输入法是哪个包，用户自己装了什么。没问到就按名字猜 */
  private void known(RomTrial.Known k) {
    try {
      for (String l : guest.run(ADAPT_ASK, 30_000).outText().split("\n")) {
        String p = l.length() > 2 ? l.substring(2).trim() : "";
        int cut = p.indexOf('/');
        if (cut > 0) p = p.substring(0, cut);
        if (!p.matches("[A-Za-z0-9_.]{3,200}")) continue;
        if (l.startsWith("O ")) k.own.add(p);
        else if (l.startsWith("H ") || l.startsWith("I ")) k.home.add(p);
        if (l.startsWith("H ")) k.asked = true;
      }
    } catch (Exception e) {
      note("自己试：没问到桌面和输入法是哪个，按名字认（" + e.getMessage() + "）");
      return;
    }
    // 占着桌面位置的是开机引导：它不是桌面，真的那个另外记。分开问：问不成时上面问到的照样算，引导还当成桌面
    try {
      SkipGuide.State s = SkipGuide.read(guest.run(SkipGuide.who(), 15_000).outText());
      java.util.Set<String> guides = SkipGuide.guides(s);
      guides.retainAll(k.home);
      if (guides.isEmpty()) return;
      k.guide.addAll(guides);
      k.home.removeAll(guides);
      k.home.addAll(SkipGuide.desks(s));
    } catch (Exception e) {
      note("没问到占着桌面位置的是不是开机引导（" + e.getMessage() + "）");
    }
  }

  /**
   * 开发者选项：不带写死的停用名单，看自己试能不能把它们找回来。默认关。只管「自己试」的那几次开机：平常开机也不带的话，
   * 电池调度会一直崩、一直被拉起来（PLR110 的包 165 秒 95 次），整台跟着卡
   */
  static final String NO_STOPS_PREF = "romNoStops", NO_STOPS_TITLE = "厂商系统：不带写死的停用名单";

  private boolean noStops() {
    return trialBoot && store.prefs().getBoolean(NO_STOPS_PREF, false);
  }

  /** 这台的清单里不写哪些：用户关掉的，加上开发者选项 */
  private java.util.Set<String> romSkip(VmConfig c) {
    java.util.Set<String> s = romFixesOff(c);
    if (noStops()) s.add(RomSlot.NO_STOPS);
    if (Arrays.asList(extraArgs().split("\\s+")).contains(RomSlot.BASE_OFF_ARG)) s.add(RomSlot.NO_TRUTH);
    return s;
  }

  private RomTrial.Phone trialPhone(VmConfig c) {
    RomTrial.Phone p = new RomTrial.Phone();
    android.os.PowerManager pm = ctx.getSystemService(android.os.PowerManager.class);
    if (pm != null && Build.VERSION.SDK_INT >= 29) p.hot = pm.getCurrentThermalStatus();
    GuestDefaults.Battery b = PhoneSync.read(ctx);
    if (b != null) {
      p.battery = b.level;
      p.plugged = b.plugged != 0;
    }
    p.free = VmStore.disk.free(c.dir);
    p.front = VmService.visible;
    return p;
  }

  /**
   * 这次开机带哪些改动。自己试的带上正在试的，先存好再开，存不下就不试；平常的只带能用的，从这时起 /data 就是用户的了。
   * 返回 null = 不开了
   */
  private List<RomAdapt.Item> adaptBoot(VmConfig c) {
    trialStep = null;
    trialSeen = false;
    trialHot = trialAway = 0;
    RomTrial t = trialing(c);
    trialBoot = t != null;
    RomAdapt a = adaptOf(c);
    a.booting();
    if (t == null) {
      if (a.plain()) adaptSave(c, a);
      return a.on();
    }
    List<RomAdapt.Item> l = t.boot();
    if (!adaptSave(c, a)) {
      t.stop("手机存不进去");
      return null;
    }
    note(RomTrial.TAG + t.progress() + (t.about().isEmpty() ? "。先原样开一次" : "。" + t.about()));
    trialSay();
    return l;
  }

  private void trialClock(RomTrial t) {
    long now = SystemClock.elapsedRealtime();
    if (trialAt > 0) t.spent(now - trialAt);
    trialAt = now;
  }

  /** 每五秒看一眼这次开机：该下结论了没有。严格模式的退回（{@link #selLoop}、{@link #selSlow}）排在前面 */
  private void trialTick(VmConfig c, Process p, CohostGuard g) {
    ui.postDelayed(() -> {
      RomTrial t = trialing(c);
      if (t == null || vm != p || guard != g || trialStep != null || stopping || shuttingDown) return;
      String was = t.progress();
      synchronized (trialLock) {
        trialClock(t);
      }
      if (!was.equals(t.progress())) trialSay();  // 又过了一分钟
      BootVerdict v = verdict;
      SelinuxMode.Watch w = sel;
      long now = SystemClock.elapsedRealtime();
      boolean desk = stage >= DONE, look;
      String must = RomTrial.mustStop(trialPhone(c));
      if (!v.ours && !trialLooking) {
        if (must != null) {
          synchronized (trialLock) {
            if (guard == g && trialStep == null) trialDo(c, p, t.stop(must), true);
          }
          return;
        }
        if (desk && w != null && w.enforcing() && w.crashSaid) {  // 已经记下来了，下一次用宽容
          synchronized (trialLock) {
            if (guard == g && trialStep == null) trialDo(c, p, t.redo("SELinux 严格：" + w.crashText()), true);
          }
          return;
        }
        if (desk) look = now - bootDoneAt >= (trialSeen ? RomTrial.LAST_MS : RomTrial.WATCH_MS) || t.late();
        else {
          selStep();
          boolean still = now - selStageAt >= RomTrial.STILL_MS;
          if (still && selCanRestart()) {
            selRestart(v, SelinuxMode.slowText(STAGES[stage][1]));
            return;
          }
          look = still || v.looping() || v.stuck() || t.late();
        }
        if (look) {
          trialLooking = true;
          new Thread(() -> trialLook(c, p, g, t), "rom-trial").start();
        }
      }
      trialTick(c, p, g);
    }, TRIAL_TICK_MS);
  }

  private void trialLook(VmConfig c, Process p, CohostGuard g, RomTrial t) {
    try {
      if (stage >= DONE && !t.known.asked) known(t.known);
      RomTrial.Boot b = trialResult(c, false);
      synchronized (trialLock) {
        // 读日志的时候停了、或者用户按了停止：由 guardEnded 看
        if (vm != p || guard != g || trialStep != null || stopping || shuttingDown || t.over() != null) return;
        trialDo(c, p, trialSeen ? t.settle(b) : t.judge(b), false);
      }
    } finally {
      trialLooking = false;
    }
  }

  private RomTrial.Boot trialResult(VmConfig c, boolean died) {
    RomTrial.Boot b = romLog.look(c);
    BootVerdict v = verdict;
    b.desk = stage >= DONE;
    b.stage = stage;
    b.at = STAGES[stage][1];
    b.died = died;
    b.watched = b.desk ? SystemClock.elapsedRealtime() - bootDoneAt : 0;
    if (v != null) {
      b.loops = v.looping() ? 1 : 0;
      if (b.evidence.isEmpty() && !b.desk) b.evidence = LogDigest.cut(Tombstones.mask(v.evidence.isEmpty() ? v.cause() : v.evidence), 200);
    }
    return b;
  }

  /** 虚拟机还开着，定下来了：接着看、留着给用户用，或者停掉（再开一次由 {@link #start} 的末尾做）。down = 结束了也要关 */
  private void trialDo(VmConfig c, Process p, RomTrial.Step s, boolean down) {
    RomTrial t = trial;
    if (s.go == RomTrial.Do.WATCH) {
      trialSeen = true;
      note(RomTrial.TAG + s.text);
      adaptSave(c, t.adapt);
      trialSay();
      return;
    }
    if (s.go == RomTrial.Do.END && !down && stage >= DONE) {
      t.handOver();
      trialDone(c, s.text);
      memGive.booted();  // 试的时候没带的，这个不用重新开机
      VmService.update(ctx);  // 常驻的通知变回「运行中」
      VmService.notifyDone(ctx, "「" + c.name + "」自己试完了", s.text);
      ui.post(() -> {
        for (Listener l : listeners) l.onBooted(c);
      });
      return;
    }
    adaptSave(c, t.adapt);
    trialStep = s;
    verdict.ours = true;
    String say = RomTrial.TAG + s.text;
    note(say);
    setStatus(say, WORK);
    if (console == null || stage < SHELL_STAGE) {
      p.destroy();
      return;
    }
    send("su 0 reboot");  // 让它自己停，/data 正常卸掉
    ui.postDelayed(() -> {
      if (vm != p) return;
      post("（30 秒没停下，直接停掉）");
      p.destroy();
    }, 30_000);
  }

  private void trialDone(VmConfig c, String text) {
    RomAdapt a = trial.adapt;
    adaptSave(c, a);
    note(RomTrial.TAG + text);
    note(a.line() + "。/data 实际占 " + (VmStore.disk.used(c.userdata()) >> 20) + " MB");
    toast("「" + c.name + "」" + text);
    changed();
  }

  /** 一次自己试的开机结束了，不是用户停的。严格模式没开成的不算这一次；手机杀的不怪系统 */
  private BootDoctor.Plan trialEnded(VmConfig c, BootDoctor d, BootVerdict v, String redo, boolean restart, String at) {
    RomTrial t = trial;
    RomTrial.Boot b = trialStep == null ? trialResult(c, true) : null;
    RomTrial.Step s;
    synchronized (trialLock) {
      if (t.over() == null) trialClock(t);
      s = trialStep;
      if (s != null || t.over() != null) s = s != null ? s : t.over();
      else if (redo != null) s = t.redo(redo);
      else if (v.kind == BootVerdict.Kind.HOST_KILLED || hostKilled || lastExit == 137 || lastExit == 9) s = t.broken();
      else if (v.kind == BootVerdict.Kind.DATA_ERROR || v.kind == BootVerdict.Kind.WIPE_REQUEST) s = t.fail(v.cause() + "，没有再开");
      else if (v.kind == BootVerdict.Kind.ASKED && restart) s = t.redo("系统自己要重启");
      else s = trialSeen ? t.settle(b) : t.judge(b);
      trialStep = s;
    }
    boolean again = s.go == RomTrial.Do.AGAIN;
    if (again) {
      note(RomTrial.TAG + s.text);
      adaptSave(c, t.adapt);
    } else {
      trialDone(c, s.text);
      VmService.notifyDone(ctx, "「" + c.name + "」自己试完了", s.text);
      if (t.adapt.run == RomAdapt.Run.FAILED) {
        d.stalled(v, bootOn, at);
        recoverySave(c, d, BootDoctor.Memory.FAILED, s.text);
      }
      doctor = null;
    }
    return new BootDoctor.Plan(again, null, s.text);
  }

  /** 没试完就停下的不算「上次没开起来」，日志照留。界面看的是失败记录有没有比 lastRun 新（VmFacts.lastBootFailed） */
  private static void notFailed(VmConfig c) {
    c.lastRun = System.currentTimeMillis() + 1;
    c.save();
  }

  /** 用户停的、重启的、开不下去的：这一轮到此为止。没在试就什么都不做 */
  private void trialEnd(String why) {
    VmConfig c = trialVm;
    synchronized (trialLock) {
      RomTrial t = trialing(c);
      if (t == null) return;
      t.stop(why);
      trialStep = null;
      if (vm == null) notFailed(c);  // 停在两次开机中间
      trialDone(c, t.adapt.result);
    }
  }

  /** 两次开机之间：手机太热、App 在后台就先等着。true = 先不开（在等，或者不开了） */
  private boolean trialWait(Retry r) {
    RomTrial t = trialing(r.c);
    if (t == null || r.next) return false;
    RomTrial.Phone p = trialPhone(r.c);
    RomTrial.Step s = t.between(p, trialHot, trialAway);
    if (s.go == RomTrial.Do.AGAIN) return false;
    if (s.go == RomTrial.Do.END) {
      notFailed(r.c);
      trialDone(r.c, s.text);
      VmService.notifyDone(ctx, "「" + r.c.name + "」没有试完", s.text);
      dropRetry(RomTrial.TAG + s.text, IDLE);
      return true;
    }
    if (p.front) trialHot += TRIAL_TICK_MS;
    else trialAway += TRIAL_TICK_MS;
    setStatus(RomTrial.TAG + s.text, WORK);
    ui.postDelayed(() -> retryRun(r), TRIAL_TICK_MS);
    return true;
  }

  /** App 更新以后头一次开机：别的都怪不上，带着自动加的改动没开到桌面，就先不用它们。返回要告诉用户的话，没有是空串 */
  private String adaptBooted(VmConfig c, boolean reached, boolean bad) {
    RomAdapt a = romLogs ? adaptOf(c) : null;
    if (a == null || trialBoot || !a.stale()) return "";
    String s = a.booted(reached, bad);
    if (!a.stale()) adaptSave(c, a);
    if (s != null) note(RomTrial.TAG + s);
    return s == null ? "" : s + "。";
  }

  // 到桌面以后看着反复崩的（CrashWatch）

  private volatile CrashWatch crashWatch;
  private volatile String crashWatchVm;
  private static final String CRASH_TOLD = "crashTold.";

  /** 刚到桌面，{@link #adaptBooted} 以前。自己试的那几次不看：那边有自己的规矩；测试用的开机也不看，免得多一样变数 */
  private void crashBegin(VmConfig c) {
    if (labBoot) return;
    RomAdapt a = romLogs ? adaptOf(c) : null;
    Process p = vm;
    if (trialBoot || !store.prefs().getBoolean(CrashWatch.PREF, true)) {
      crashAgain(c, a, p);
      return;
    }
    CrashWatch w = new CrashWatch(shareDir(), new CrashWatch.Io() {
      @Override
      public GuestShell.Res run(String script) throws IOException {
        return guest.run(script, 30_000);
      }

      @Override
      public long now() {
        return SystemClock.elapsedRealtime();
      }

      @Override
      public RomTrial.Known known() {
        RomTrial.Known k = VmEngine.this.known(c);
        VmEngine.this.known(k);
        return k;
      }

      @Override
      public List<String> head() {
        return romLog.head();
      }

      @Override
      public boolean save(RomAdapt x) {
        changed();
        return adaptSave(c, x);
      }

      @Override
      public void note(String msg) {
        VmEngine.this.note(msg);
      }

      @Override
      public void log(String msg) {
        logOnly(msg);
      }

      @Override
      public void tell(String title, String text) {
        VmService.notifyCrash(ctx, c, title, text);
      }

      @Override
      public boolean first(String proc) {
        java.util.Set<String> s = new java.util.HashSet<>(store.prefs().getStringSet(CRASH_TOLD + c.id, new java.util.HashSet<>()));
        if (s.size() >= 200 || !s.add(proc)) return false;
        store.prefs().edit().putStringSet(CRASH_TOLD + c.id, s).apply();
        return true;
      }
    }, a, a == null ? new ArrayList<>() : a.fresh());
    if (!w.begin()) return;
    crashWatch = w;
    crashWatchVm = c.id;
    ui.postDelayed(() -> {
      if (vm != p || p == null || stopping || shuttingDown) return;
      send(CrashWatch.command());
      crashTick(w, p);
    }, CrashWatch.START_MS);
  }

  /** 不看着的那几次（自己试、开关关着）：以前停过、用户放回的整个包记在 /data 里，清单管不了停，到了桌面照现在的状态做一遍。没有这样的就什么都不做 */
  private void crashAgain(VmConfig c, RomAdapt a, Process p) {
    if (a == null || a.live().stream().allMatch(n -> n.indexOf(' ') >= 0)) return;
    ui.postDelayed(() -> {
      if (vm != p || p == null || stopping || shuttingDown) return;
      new Thread(() -> {
        if (CrashWatch.clean(a, s -> guest.run(s, 30_000), new ArrayList<>(), s -> note("反复崩：" + s))) adaptSave(c, a);
      }, "crash-back").start();
    }, CrashWatch.START_MS);
  }

  /** 每 10 秒看一眼文件长没长；上一眼做完才排下一眼 */
  private void crashTick(CrashWatch w, Process p) {
    ui.postDelayed(() -> new Thread(() -> {
      if (vm != p || crashWatch != w || stopping || shuttingDown) return;
      try {
        w.step();
      } catch (RuntimeException x) {  // 日志是虚拟机写的，再怪也不能让 App 跟着没了
        note("反复崩：看不下去了，这次不再看（" + x + "）");
        return;
      }
      ui.post(() -> crashTick(w, p));
    }, "crash-watch").start(), CrashWatch.TICK_MS);
  }

  private void crashEnd() {
    CrashWatch w = crashWatch;
    if (w != null) w.end();
  }

  private String crashSection(VmConfig c) {
    CrashWatch w = crashWatch;
    return w == null || !c.id.equals(crashWatchVm) ? "" : "==反复崩==\n" + w.line() + "\n";
  }

  /** 平常开机停了以后看一眼日志：带着的改动还有没有用，有没有新的可以建议。什么都不自动打开 */
  private void adaptObserve(VmConfig c, RomTrial.Known k, boolean full) {
    RomAdapt a = adaptOf(c);
    if (a == null) return;
    int n = RomTrial.observe(a, romLog.look(c), k, full);
    adaptSave(c, a);
    if (n > 0) note(RomTrial.TAG + "有 " + n + " 条新的建议，在这台的页面上看");
  }

  // ---- GPU 直通（GpuPass / GpuGuard，android/docs/gpu-turnip.md）：每台自己选；没成就记下原因，之后自动用兼容图形，直到用户点「再试一次」 ----

  private static final String GPU_FAIL = "gpuFail.", GPU_BOOT = "gpuBooting";
  /** 直通开到桌面以后一直留着（「编号 时刻」），虚拟机停了才删：App 起来时还在 = 开着直通时 App 没了 */
  private static final String GPU_RUN = "gpuRunning";
  /** 说不准是不是直通的错：只提一句，不改下次怎么开 */
  private static final String GPU_SOFT = "gpuSoft.";
  /** 手机自带的驱动（{@link GpuAdreno}）没成：和上面那个分开记，之后还是直通，只是驱动用 Turnip。旁边记着那时是哪个驱动、哪版 App（{@link #adrenoKey}），换了就不算了 */
  private static final String ADRENO_FAIL = "gpuFailAdreno.", ADRENO_BUILD = "gpuFailAdrenoBuild.", ADRENO_STEPS = "gpuAdrenoSteps.";
  /** {@link #GPU_BOOT} 那次用的是手机自带的驱动 */
  private static final String GPU_BOOT_ADRENO = "gpuBootingAdreno";
  /** 用手机自带的驱动开机途中被手机关掉过一次：那时的 {@link #ADRENO_BUILD}。到了桌面就清掉 */
  private static final String ADRENO_KILLED = "gpuAdrenoKilled.";
  private static final String GPU_STALE = "渲染器是按兼容图形起的，要重开 App";
  /** 试的是系统里的程序：图形换来换去，就分不清是谁弄崩的了 */
  private static final String GPU_TRIAL = "正在自己试，试的时候用兼容图形";
  private volatile GpuGuard gpuGuard;
  /** 手机放驱动的地方。测试换成临时目录 */
  static File phoneLibs = new File("/vendor/lib64");
  /** 这次开机用手机自带的驱动：带了哪些文件；不用是 null。选了却没用的原因在 gpuAdrenoNo */
  private volatile GpuAdreno.Check gpuAdreno;
  private volatile String gpuAdrenoNo;
  /** 最近一次直通开机，包装驱动做到了哪一步（用的是 Turnip 就是 null），和是哪台 */
  private volatile GpuAdreno.Progress gpuSteps;
  private volatile String gpuStepsVm;
  private volatile long gpuStepsAt;
  private volatile long gpuArmedAt;
  /** 上次开着直通时 App 没了的那台：这次打开 App 不自动开它（用掉就清） */
  private volatile String gpuHold;
  /** 这次直通开机，hwc3 的栅栏补丁没打上的原因；打上了、不是直通是 null */
  private volatile String gpuFence;
  /** 这次开机走没走直通、是哪台；选了却没走是为什么 */
  private volatile boolean gpuNow;
  private volatile String gpuVm, gpuWhy;
  /** 到了桌面以后直通反复崩，App 正在替用户重启它 */
  private volatile boolean gpuLate;
  /** 刚结束的这次怪的是还没到过桌面的直通：别的都不算没开好 */
  private boolean gpuBlamed;

  private static File gpuReachedFile(VmConfig c) {
    return new File(c.dir, GpuGuard.REACHED);
  }

  private String gpuReachedKey(VmConfig c, boolean adreno) {
    return c.system + "|" + store.infoOf(c) + (adreno ? "|" + GpuPass.ADRENO : "");
  }

  /** 这次直通没成的话换成什么 */
  private BootDoctor.Remedy gpuOther() {
    return gpuAdreno != null ? BootDoctor.Remedy.ADRENO : BootDoctor.Remedy.GPU;
  }

  /** 这台现在的系统带着直通到过桌面。换了系统就不算；恢复快照、恢复出厂时删掉。要读文件 */
  private boolean gpuReached(VmConfig c, boolean adreno) {
    try {
      String s = new String(java.nio.file.Files.readAllBytes(gpuReachedFile(c).toPath()), StandardCharsets.UTF_8);
      return s.equals(gpuReachedKey(c, true)) || !adreno && s.equals(gpuReachedKey(c, false));  // 手机自带的驱动头一次用，从头算
    } catch (IOException e) {
      return false;
    }
  }

  /** 直通还没到过桌面、正停在半路的这次：能不能替用户重启，换成兼容图形 */
  private boolean gpuCanRestart(BootVerdict v) {
    return v != null && v.gpuNew && !v.ours && !v.notGpu() && !bootTest && stage < DONE && !stopping && !shuttingDown && rebootReqAt == 0;
  }

  /** 开了很久没到桌面，直通又没到过：停住了就换兼容图形，还在往前走就过一会儿再看，和 {@link #extrasSlow} 一样。true = 重启了 */
  private boolean gpuSlow(VmConfig c, Process p, GpuGuard g) {
    BootVerdict v = verdict;
    if (!gpuCanRestart(v)) return false;
    selStep();
    long left = SelinuxMode.STILL_MS - (SystemClock.elapsedRealtime() - selStageAt);
    if (left <= 0) {
      g.gaveUp = v.ours = true;
      gpuAct(c, g, g.slow(), true);
      setStatus(SelinuxMode.slowText(STAGES[stage][1]) + "。这就重启一次：" + gpuOther().title, WORK);
      failedGone();
      rebootOurs(false);
      return true;
    }
    ui.postDelayed(() -> {
      if (vm == p && verdict == v) gpuSlow(c, p, g);
    }, left);
    return false;  // 「等了很久」那句照说
  }

  private File nativeLib(String name) {
    return new File(ctx.getApplicationInfo().nativeLibraryDir, name);
  }

  private File vmbufSock() {
    return new File(ctx.getCacheDir(), "vmbuf.sock");
  }

  /** 驱动的调试选项（开发者选项，对所有虚拟机）；没设是空串 */
  String gpuDebug() {
    String s = GpuPass.debug(store.prefs().getString(GpuPass.DEBUG_PREF, ""));
    return s == null ? "" : s;
  }

  void setGpuDebug(String s) {
    store.prefs().edit().putString(GpuPass.DEBUG_PREF, s).apply();
    changed();
  }

  /** 这台上次直通没成的原因和时间；没有是 null */
  CohostGuard.Note gpuFailure(VmConfig c) {
    return CohostGuard.Note.parse(store.prefs().getString(GPU_FAIL + c.id, null));
  }

  /** 说不准是不是直通的错的那种记录；没有是 null */
  CohostGuard.Note gpuSoft(VmConfig c) {
    return CohostGuard.Note.parse(store.prefs().getString(GPU_SOFT + c.id, null));
  }

  void gpuSoftClear(VmConfig c) {
    store.prefs().edit().remove(GPU_SOFT + c.id).apply();
    changed();
  }

  /** 打开 App 时这台先别自动开（上次开着直通时 App 没了，手机可能跟着重启过）。只拦一次 */
  boolean takeGpuHold(VmConfig c) {
    if (!c.id.equals(gpuHold)) return false;
    gpuHold = null;
    return c.gpuPass();
  }

  /** hwc3 的栅栏补丁没打上的原因（正在跑的这台）；没事是 null */
  String gpuFence(VmConfig c) {
    return gpuPassNow(c) ? gpuFence : null;
  }

  /** vinit 说栅栏补丁打没打上（vinit.c 的 hwc_patch）。没打上照样能开机，但图形服务自己合成的画面可能闪、缺块 */
  private void gpuFenceLine(String line) {
    String tag = "vinit: hwc3 fence patch skipped ";
    int at = line.indexOf(tag);
    if (at < 0 || gpuFence != null) return;
    gpuFence = GpuPass.clean(line.substring(at + tag.length()));
    note(GpuGuard.TAG + "这个系统的合成服务打不上补丁" + gpuFence + "，画面可能闪或缺块");
  }

  /** 清掉「上次没成」，下次开机再试直通；手机自带的驱动没成的也清掉 */
  void gpuTryAgain(VmConfig c) {
    store.prefs().edit().remove(GPU_FAIL + c.id).remove(GPU_SOFT + c.id).remove(ADRENO_FAIL + c.id).remove(ADRENO_KILLED + c.id).apply();  // ADRENO_BUILD 留着：可能正开着，没成的时候还要靠它认是哪版
    changed();
  }

  /** 这台上次用手机自带的驱动没成的原因和时间，之后都用 Turnip；没有是 null */
  CohostGuard.Note gpuAdrenoFailure(VmConfig c) {
    return CohostGuard.Note.parse(store.prefs().getString(ADRENO_FAIL + c.id, null));
  }

  /** 手机上的驱动能不能用：null = 可以试。要读几个文件的头 */
  String gpuAdrenoUnfit() {
    return adrenoCheck().why;
  }

  private GpuAdreno.Check adrenoCheck() {
    boolean shims;
    try {
      shims = BootLoader.shims(ctx).length > 0;
    } catch (IOException e) {
      shims = false;
    }
    return GpuAdreno.check(phoneLibs, shims);
  }

  /** 选了手机自带的驱动、下次开机却会用 Turnip 的原因；没选、或者会用它，返回 null。能不能走直通另外看 {@link #gpuBlockedWhy(VmConfig)}。要读文件 */
  String gpuAdrenoWhy(VmConfig c) {
    if (!c.gpuAdreno()) return null;
    GpuAdreno.Check k = adrenoCheck();
    return k.why != null ? k.why : adrenoFailed(c, k);
  }

  /** 「没成」是哪个驱动、哪版 App 的事：两样都可能是它没成的原因 */
  private String adrenoKey(GpuAdreno.Check k) {
    return k.build + "|" + appCode();
  }

  /** App 换了版本：以前记的「没成」不算 */
  private void adrenoExpire(VmConfig c) {
    String k = store.prefs().getString(ADRENO_BUILD + c.id, null);
    if (k != null && !k.endsWith("|" + appCode())) store.prefs().edit().remove(ADRENO_FAIL + c.id).remove(ADRENO_BUILD + c.id).apply();
  }

  /** 开机途中被手机关掉：头一次不怪驱动（换 Turnip 省不下多少内存），连着第二次才算没成，免得一直这样关下去。true = 这次不算 */
  private boolean adrenoSpare(String id) {
    String k = store.prefs().getString(ADRENO_BUILD + id, "");
    if (k.equals(store.prefs().getString(ADRENO_KILLED + id, null))) return false;
    store.prefs().edit().putString(ADRENO_KILLED + id, k).commit();
    return true;
  }

  /** 上次没成、而且手机的驱动没换过 */
  private String adrenoFailed(VmConfig c, GpuAdreno.Check k) {
    CohostGuard.Note n = gpuAdrenoFailure(c);
    return n == null || !store.prefs().getString(ADRENO_BUILD + c.id, adrenoKey(k)).equals(adrenoKey(k)) ? null : "上次没成：" + n.text;
  }

  /** 手机升级换了驱动：以前记的「没成」不算，自动恢复也别再记着不带它 */
  private void adrenoChanged(VmConfig c) {
    if (!c.gpuAdreno() || gpuAdrenoFailure(c) == null) return;
    GpuAdreno.Check k = adrenoCheck();
    if (k.why == null && adrenoFailed(c, k) == null) store.prefs().edit().remove(ADRENO_FAIL + c.id).remove(ADRENO_BUILD + c.id).apply();
  }

  /** 没见过的库也写在这里：换成 Turnip 再开以后、App 重开以后还看得到 */
  private String adrenoText(GpuAdreno.Progress p, String ended) {
    GpuAdreno.Check k = gpuAdreno;
    return stamp(gpuStepsAt) + " 开机" + (k == null ? "" : k.oddText()) + "，" + p.summary(ended) + p.details();
  }

  /** 最近一次用手机自带的驱动是什么时候开的机、做到了哪一步，后面几行是没放行的命令；没用过是 null。给摘要的 */
  String gpuAdrenoSteps(VmConfig c) {
    GpuAdreno.Progress p = gpuSteps;
    if (p == null || !c.id.equals(gpuStepsVm)) return store.prefs().getString(ADRENO_STEPS + c.id, null);
    GpuGuard g = gpuGuard;
    return adrenoText(p, g == null || g.adreno != p ? null : g.why());
  }

  void setGpuMode(VmConfig c, String mode) {
    boolean on = !GpuPass.STD.equals(GpuPass.mode(mode));
    setNext(c, VmPending.GPU, GpuPass.mode(mode));
    if (on || !live(c)) gpuTryAgain(c);  // 重新打开就是想再试；编号给过别的虚拟机的话，那台的记录也在这里清掉
  }

  /** 选了直通、下次开机却会用兼容图形的原因；没选直通、或者会走直通，返回 null */
  String gpuBlockedWhy(VmConfig c) {
    java.util.Set<BootDoctor.Remedy> off = recoveryOff(c);
    return gpuBlockedWhy(c, off.contains(BootDoctor.Remedy.SAFE) ? 0 : runMode(), off.contains(BootDoctor.Remedy.ARGS) ? "" : extraArgs());
  }

  private String gpuBlockedWhy(VmConfig c, int mode, String extra) {
    if (!c.gpuPass()) return null;
    if (store.apiOf(c) > 0) return GpuPass.OLD_SYSTEM;
    CohostGuard.Note n = gpuFailure(c);
    List<String> ex = Arrays.asList(extra.split("\\s+"));
    return GpuPass.blocked(RunMode.wantsCohostAll(mode, ex), nativeLib(GpuPass.DRIVER).isFile(), n != null ? n.text : null);
  }

  private boolean gpuWanted(VmConfig c) {
    return c.gpuPass() && gpuBlockedWhy(c) == null;
  }

  /** 正在跑的这台是不是 GPU 直通 */
  public boolean gpuPassNow(VmConfig c) {
    return gpuNow && c != null && c.id.equals(gpuVm) && isRunning(c);
  }

  /** 每次开机现做的 ramdisk。用手机自带的驱动时里面有厂商的文件：不在 vms/ 里，不进备份、分享和日志，用完就删 */
  private File ramdisk() {
    return new File(ctx.getFilesDir(), "boot-ramdisk.img");
  }

  /** 开机前定下这次走不走直通，顺便把渲染器那头的缓冲服务起好。走不了时原因在 gpuWhy */
  private boolean gpuPrepare(VmConfig c, boolean renderer) {
    gpuWhy = null;
    gpuFence = null;
    gpuAdreno = null;
    gpuAdrenoNo = null;
    if (!c.gpuPass() || store.prefs().getBoolean("gpuSelftest", false)) return false;
    gpuWhy = trialing(c) != null ? GPU_TRIAL : gpuBlockedWhy(c, bootMode, bootExtra);
    if (gpuWhy == null && !renderer) gpuWhy = "渲染器没起来";
    if (gpuWhy == null && !GpuPass.hasFeature(VmGfx.appliedFeatures())) gpuWhy = GPU_STALE;
    if (gpuWhy == null) {
      int r = VmGfx.vmbufListen(vmbufSock().getPath());
      if (r != 0) gpuWhy = r == VmGfx.VMBUF_OLD_LIB ? "这个安装包里的渲染器太旧" : "渲染器的缓冲服务没起来（" + r + "）";
    }
    if (gpuWhy == null && c.gpuAdreno()) {
      GpuAdreno.Check k = adrenoCheck();
      gpuAdrenoNo = k.why != null ? k.why : adrenoFailed(c, k);
      if (gpuAdrenoNo == null) gpuAdreno = k;
    }
    return gpuWhy == null;
  }

  /** 看护说这次直通没成：记下来，告诉用户。again = 马上就用兼容图形再开 */
  private void gpuAct(VmConfig c, GpuGuard g, int act, boolean again) {
    if (act != GpuGuard.FAIL) return;
    if (bootMeasured) {
      note(GpuGuard.TAG + "没成：" + g.why() + "。这次是测试开的机，不记下来，下次还用" + (g.adreno != null ? "它" : "直通"));
      return;
    }
    gpuFail(c.id, g.why(), g.adreno != null);
    String t = GpuGuard.failText(c.name, g.why(), again, g.adreno != null);
    note(GpuGuard.TAG + t);
    toast(t);
    changed();
  }

  /** 看护刚看到了什么。已经到了桌面的：图形服务每崩一次，开着的应用就全没了，留着也用不了，替用户重启一次，换成兼容图形 */
  private void gpuSeen(VmConfig c, GpuGuard g, int act) {
    if (act != GpuGuard.FAIL) return;
    BootVerdict v = verdict;
    if (!g.reached() && g.dead() && v != null && !v.ours && !bootMeasured && !bootTest && !stopping && !shuttingDown && rebootReqAt == 0) {
      g.gaveUp = v.ours = true;
      gpuAct(c, g, act, true);
      setStatus("手机自带的驱动画不出来，这就重启一次：" + gpuOther().title, WORK);
      failedGone();
      rebootOurs(false);
      return;
    }
    gpuAct(c, g, act, g.retry());
    if (!g.reached() || g.adreno != null && !g.retry() || bootMeasured || stopping || shuttingDown || rebootReqAt != 0) return;
    gpuLate = true;
    setStatus("图形反复崩溃，这就重启一次，" + (g.adreno != null ? "驱动换回 Turnip" : "换成兼容图形"), WORK);
    rebootOurs(true);
  }

  /** adreno：怪手机自带的驱动，下次还是直通，驱动用 Turnip。是哪一份驱动，开机时就记下了（{@link #ADRENO_BUILD}） */
  private void gpuFail(String id, String why, boolean adreno) {
    store.prefs().edit().putString((adreno ? ADRENO_FAIL : GPU_FAIL) + id, new CohostGuard.Note(System.currentTimeMillis(), id, why).toText()).remove(GPU_BOOT).commit();
  }

  /** App 刚起来：上次直通开机还没开完整个 App 就没了，多半是手机跟着重启了。true = 别的都不用怪了 */
  private boolean gpuKilled(AppExit x) {
    String id = store.prefs().getString(GPU_BOOT, null);
    ramdisk().delete();  // 上次没来得及删的：里面可能有手机厂商的文件
    if (id == null) return false;
    boolean adreno = store.prefs().getBoolean(GPU_BOOT_ADRENO, false);
    if (x != null && x.innocentBoot()) {  // 和用户自己停的一样：不算没成，等了很久的才提一句
      VmConfig c = store.find(id);
      if (x.kind == AppExit.Kind.USER && x.ms() >= GpuGuard.HUNG_MS && c != null && store.isMaker(c) && !gpuReached(c, adreno)) {  // 划掉 App 也是自己停的
        gpuFail(id, GpuGuard.waitedText(x.ms()), adreno);
        return true;
      }
      android.content.SharedPreferences.Editor ed = store.prefs().edit().remove(GPU_BOOT);
      if (x.ms() >= GpuGuard.HUNG_MS) ed.putString(GPU_SOFT + id, new CohostGuard.Note(System.currentTimeMillis(), id, GpuGuard.closedText(x.ms(), x.words)).toText());
      ed.commit();
      gpuHold = id;  // 没开完就被划掉的可能是画面卡住了：这次打开 App 先不自动开
      return false;
    }
    if (adreno && x != null && (x.kind == AppExit.Kind.MEMORY || x.okill()) && adrenoSpare(id)) {
      store.prefs().edit().remove(GPU_BOOT).putString(GPU_SOFT + id, new CohostGuard.Note(System.currentTimeMillis(), id, GpuGuard.closedText(x.ms(), x.words)).toText()).commit();
      gpuHold = id;
      return true;
    }
    gpuFail(id, GpuGuard.killedText(x), adreno);
    return true;
  }

  /** App 刚起来：上次直通已经开到桌面，开着的时候 App 没了。不一定怪它（手机杀后台也这样），只记一句，这次不自动开 */
  private void gpuLeft(AppExit x) {
    String s = store.prefs().getString(GPU_RUN, null);
    if (s == null) return;
    if (x != null && x.kind.innocent()) {  // 用户划掉的、手机清理的、装新版本的：没什么可怀疑的，也不拦自动开机
      store.prefs().edit().remove(GPU_RUN).commit();
      return;
    }
    String[] p = s.split(" ");
    long t = 0;
    try {
      t = Long.parseLong(p[p.length - 1]);
    } catch (NumberFormatException ignored) {
    }
    long now = System.currentTimeMillis();
    boolean reboot = t > 0 && now - SystemClock.elapsedRealtime() > t || x != null && x.kind == AppExit.Kind.REBOOT;  // 手机是在那之后才开的机
    store.prefs().edit().remove(GPU_RUN).putString(GPU_SOFT + p[0], new CohostGuard.Note(now, p[0], GpuGuard.leftText(x, reboot)).toText()).commit();
    gpuHold = p[0];
  }

  private String gpuLiveText;
  private long gpuLiveAt;
  private Process gpuLiveOwner;
  private final GpuPass.Missed gpuMissed = new GpuPass.Missed();  // 归 this 锁管

  /** 正在跑的直通虚拟机：图形服务用的驱动、漏帧、内核和渲染器的计数。半分钟内问过就用那次的；虚拟机正忙就不打扰 */
  private String gpuLive(VmConfig c) {
    if (!gpuPassNow(c)) return "";
    Process p = vm;
    synchronized (this) {
      if (gpuLiveText != null && gpuLiveOwner == p && SystemClock.elapsedRealtime() - gpuLiveAt < 30_000) return gpuLiveText;
    }
    String busy = guestBusy(), out;
    if (busy != null) return GpuPass.live("（没问虚拟机：" + busy + "）", VmGfx.vmbufStats(), GpuPass.LIVE_BUDGET);
    try {
      out = guest.run(GpuPass.LIVE_SCRIPT, 10_000).outText();
    } catch (IOException e) {
      out = "（问不到虚拟机：" + e.getMessage() + "）";
    }
    String t = (gpuAdreno != null ? GpuAdreno.drawnBy(out) : "") + GpuPass.live(out, VmGfx.vmbufStats(), GpuPass.LIVE_BUDGET);
    synchronized (this) {
      if (gpuLiveOwner != p) gpuMissed.clear();  // 换了一次开机
      t = gpuMissed.add(out) + t;
      gpuLiveText = t;
      gpuLiveAt = SystemClock.elapsedRealtime();
      gpuLiveOwner = p;
    }
    return t;
  }

  /** 诊断摘要的「GPU 直通」一节：选了什么、这次走没走、没成的原因、现场、最近一次测试。和直通没关系就是 null */
  String gpuPassSection(VmConfig c, int budget) {
    if (c == null) return null;
    CohostGuard.Note n = gpuFailure(c), soft = gpuSoft(c), ad = gpuAdrenoFailure(c);
    GpuCheck.Report r = gpuCheckReport(c);
    boolean booted = c.id.equals(gpuVm);
    GpuCheck.Report gl = gpuCheckReport(c, true);
    GpuCheck.Report sp = gpuCheckReport(c, GpuCheck.SPEED);
    if (!c.gpuPass() && n == null && soft == null && r == null && gl == null && sp == null && !(booted && gpuNow)) return null;
    StringBuilder b = new StringBuilder(GpuPass.SECTION + "\n设置：" + (c.gpuPass() ? "GPU 直通" + (c.gpuAdreno() ? "，" + GpuAdreno.TITLE : "") + (c.gpuSkiaVk ? "，界面用 Vulkan 画" : "") + (c.gpuTileOff ? "，分块画 关" : "") : "兼容图形"));
    if (booted) b.append("；最近一次开机：").append(gpuNow ? "GPU 直通" + (gpuAdreno != null ? "，手机自带的驱动" : gpuAdrenoNo != null ? "，Turnip（" + gpuAdrenoNo + "）" : "") : "兼容图形" + (gpuWhy != null ? "（" + gpuWhy + "）" : ""));
    b.append('\n');
    if (!gpuDebug().isEmpty()) b.append("驱动调试选项：").append(GpuPass.debugShown(gpuDebug())).append('\n');
    String steps = gpuAdrenoSteps(c);
    if (steps != null) b.append(steps).append('\n');
    if (ad != null) b.append("手机自带的驱动上次没成（").append(stamp(ad.time)).append("），现在用 Turnip：").append(ad.text).append('\n');
    if (n != null) b.append("上次没成（").append(stamp(n.time)).append("）：").append(n.text).append('\n');
    if (soft != null) b.append("没算失败的（").append(stamp(soft.time)).append("）：").append(soft.text).append('\n');
    if (booted && gpuNow && gpuFence != null) b.append("hwc3 的栅栏补丁没打上").append(gpuFence).append("：画面可能闪、缺块\n");
    b.append(gpuLive(c));
    if (sp != null) b.append(sp.speedSection());
    if (gl != null) b.append(gl.glyphSection(budget - b.length(), r != null));
    if (r != null) b.append(r.section(budget - b.length()));
    return b.toString();
  }

  // ---- GPU 直通测试（GpuCheck）：和同址逐项测试一样，单独起进程，占着 job ----

  volatile boolean gpuCheckBusy;
  /** 正在做的是「字形图三分钟」 */
  volatile boolean gpuCheckGlyph;
  /** 正在做的是哪一种：GpuCheck.STD、GLYPH、SPEED */
  volatile int gpuCheckKind;
  /** 正在做哪一步（给界面） */
  volatile int gpuCheckPart;
  volatile int gpuCheckSeq;

  /** 现在不能做 GPU 直通测试的原因；null = 可以 */
  public String cannotGpuCheck(VmConfig c) {
    if (!nativeLib(GpuPass.DRIVER).isFile() || !nativeLib(GpuPass.HELLO).isFile()) return GpuPass.NO_DRIVER;
    if (store.apiOf(c) > 0) return GpuPass.OLD_SYSTEM;
    if (store.isMaker(c) && !store.image.ready()) return "要先下载自带的系统，这个测试用它开虚拟机";
    return cannotCohostCheck(c);
  }

  /** 现在不能做「分块快不快」的原因；null = 可以。它只在手机上跑：不要系统，也不管子进程限制；但显卡上不能有别的在画 */
  public String cannotGpuSpeed() {
    if (!nativeLib(GpuPass.DRIVER).isFile() || !nativeLib(GpuPass.HELLO).isFile()) return GpuPass.NO_DRIVER;
    if (vm != null) return "先把「" + (current != null ? current.name : "虚拟机") + "」关掉再测，它也在用显卡，量出来不准";
    if (busy) return retrying() ? RETRYING : "虚拟机正在启动";
    if (GpuProbe.busy()) return gpuBusy ? "GPU 探路在跑，等它做完" : "上次 GPU 探路卡住了，请先重启 App";
    if (job != null) return job + "，等它做完";
    if (importingSys || romImport.active) return "正在导入系统，等导入完";
    if (gap.busy || perfBusy || benchBusy || m1Busy || gpuBusy) return "别的测试还在跑，等它做完";
    if (rom.busy()) return romInTheWay() + "，等它做完";
    return null;
  }

  /** 这台上次的结果；没测过返回 null。要读文件，别在界面线程的重组里反复调 */
  static GpuCheck.Report gpuCheckReport(VmConfig c) {
    return gpuCheckReport(c, GpuCheck.STD);
  }

  static GpuCheck.Report gpuCheckReport(VmConfig c, boolean glyph) {
    return gpuCheckReport(c, glyph ? GpuCheck.GLYPH : GpuCheck.STD);
  }

  private static File gpuCheckFile(VmConfig c, int kind) {
    return new File(c.logs(), kind == GpuCheck.SPEED ? GpuSpeed.FILE : kind == GpuCheck.GLYPH ? GpuCheck.GLYPH_FILE : GpuCheck.FILE);
  }

  static GpuCheck.Report gpuCheckReport(VmConfig c, int kind) {
    GpuCheck.Report r = GpuCheck.Report.load(gpuCheckFile(c, kind));
    VmEngine e;
    synchronized (VmEngine.class) {
      e = inst;
    }
    if (r == null) return null;
    r.old = e != null && e.testOld(r.app, r.time);
    r.settled(e != null && e.gpuCheckBusy && e.gpuCheckKind == kind);
    GpuCheck.recover(r, gpuCheckLog(c, r.cur, kind));
    return r;
  }

  /** 每一步的完整输出存在这（下一次测试覆盖） */
  static File gpuCheckLog(VmConfig c, int part) {
    return gpuCheckLog(c, part, GpuCheck.STD);
  }

  static File gpuCheckLog(VmConfig c, int part, boolean glyph) {
    return gpuCheckLog(c, part, glyph ? GpuCheck.GLYPH : GpuCheck.STD);
  }

  static File gpuCheckLog(VmConfig c, int part, int kind) {
    return new File(c.logs(), gpuCheckFile(c, kind).getName().replace(".txt", "") + (part == GpuCheck.PHONE ? "-phone.log" : "-vm.log"));
  }

  private File gpuCheckGfxLog() {
    return new File(ctx.getFilesDir(), "gpucheck-gfx.log");
  }

  /** 开始；没开始返回 false，已经弹过提示 */
  public boolean gpuCheckRun(VmConfig c) {
    return gpuCheckRun(c, GpuCheck.STD);
  }

  /** glyph = 「字形图三分钟」 */
  public boolean gpuCheckRun(VmConfig c, boolean glyph) {
    return gpuCheckRun(c, glyph ? GpuCheck.GLYPH : GpuCheck.STD);
  }

  /** kind = GpuCheck.STD、GLYPH、SPEED */
  public boolean gpuCheckRun(VmConfig c, int kind) {
    String why = kind == GpuCheck.SPEED ? cannotGpuSpeed() : cannotGpuCheck(c);
    if (why != null) {
      toast(why);
      return false;
    }
    synchronized (this) {
      if (gpuCheckBusy) return false;
      gpuCheckBusy = true;
      gpuCheckGlyph = kind == GpuCheck.GLYPH;
      gpuCheckKind = kind;
      gpuCheckSeq = 0;
      gpuCheckPart = GpuCheck.PHONE;
    }
    File rd = new File(ctx.getFilesDir(), "gpucheck-ramdisk.img");
    int cpus = Math.max(1, Math.min(c.cpus, VmStore.KERNEL_MAX_CPUS));
    long mem = store.memMb(c);
    boolean started = runJob(new GpuCheck.Report(0, "", "", kind).title(), true, () -> {
      GpuCheck.Report r;
      try {
        for (int i = GpuCheck.PHONE; i <= GpuCheck.VM; i++) gpuCheckLog(c, i, kind).delete();
        r = new GpuCheck(gpuCheckHost(c, rd, cpus, mem, kind)).run(new GpuCheck.Report(System.currentTimeMillis(), appVersion(), kind == GpuCheck.SPEED ? "没开虚拟机" : cpus + " 核 " + mem + " MB", kind));
      } finally {
        rd.delete();
        VmGfx.vmbufStop();
        VmGfx.logTo(new File(ctx.getFilesDir(), "vmgfx.log"));  // 渲染器线程还活着时开机不会再设一次
        gpuCheckBusy = false;
      }
      if (r.end.equals(CohostCheck.Report.CANCEL)) throw new GuestShell.Cancelled();
      String s = r.summary() + (kind != GpuCheck.STD ? "" : !r.passed() ? "。" + GpuCheck.DONT : r.troubled() ? "。" + r.advice() : "");
      toast(r.title() + "做完了：" + s);
      VmService.notifyDone(ctx, r.title() + "做完了", s);
    }, null, null);
    if (!started) gpuCheckBusy = false;
    return started;
  }

  private GpuCheck.Host gpuCheckHost(VmConfig c, File rd, int cpus, long mem, int kind) {
    final boolean glyph = kind == GpuCheck.GLYPH;
    return new GpuCheck.Host() {
      private Writer out;
      private FileOutputStream file;
      private int outPart = -1;
      private long left;

      @Override
      public Process start(int part) throws IOException {
        open(part);
        List<String> cmd;
        if (part == GpuCheck.PHONE) {
          // 在 App 自己的数据区里不能执行程序，原生库目录可以：所以它叫 lib*.so
          cmd = GpuCheck.phoneArgs(nativeLib(GpuPass.HELLO).getPath(), nativeLib(GpuPass.DRIVER).getPath(), glyph);
          if (kind == GpuCheck.SPEED) cmd.addAll(GpuSpeed.args(VmStore.hostInfo()));
        } else {
          // 要在 vmbufListen 之前：渲染器这次可能还没起过，它的日志没人开，缓冲分不出来的原因就丢了。另写一份，不动上次开机的
          File gl = gpuCheckGfxLog();
          gl.delete();
          VmGfx.logTo(gl);
          int r = VmGfx.vmbufListen(vmbufSock().getPath());
          if (r != 0) line(part, "渲染器的缓冲服务没起来（" + r + "），画面缓冲那几项会没过");
          BootLoader.prepareInitrd(ctx, c.dir, rd, nativeLib(GpuPass.DRIVER), nativeLib(GpuPass.HELLO), store.isMaker(c));
          // 厂商系统的分区和 init 对不上这个测试（只挂 system、vendor，不进安卓）：测的是手机的 GPU，和装的哪家系统无关，用自带的
          SystemImport gsi = store.isMaker(c) ? null : store.gsiOf(c);
          cmd = checkCmd(rd, cpus, mem);
          cmd.addAll(GpuCheck.vmArgs((gsi != null ? gsi.system() : store.image.part("system")).getPath(), store.image.part("vendor").getPath(),
              r == 0 ? vmbufSock().getPath() : null, gpuDebug(), glyph));
        }
        line(part, "启动：" + TextUtils.join(" ", cmd));
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        pb.environment().put("TMPDIR", ctx.getCacheDir().getPath());
        if (part == GpuCheck.PHONE && kind != GpuCheck.SPEED && !gpuDebug().isEmpty()) pb.environment().put("TU_DEBUG", gpuDebug());
        return part == GpuCheck.PHONE ? pb.start() : startNice(pb);
      }

      private synchronized void open(int part) {
        close();
        outPart = part;
        left = 2 << 20;
        try {
          file = new FileOutputStream(gpuCheckLog(c, part, kind));
          out = new OutputStreamWriter(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
          out = null;  // 存不了完整日志不耽误测
        }
      }

      private void close() {
        try {
          if (out != null) out.close();
        } catch (IOException ignored) {
        }
        out = null;
      }

      @Override
      public void kill(Process p, boolean hard) {
        killCheck(p, hard);
      }

      @Override
      public void progress(int part) throws IOException {
        gpuCheckPart = part;
        jobStep(part, kind == GpuCheck.SPEED ? 1 : GpuCheck.NAME.length);
      }

      @Override
      public void save(GpuCheck.Report r) {
        try {
          r.save(gpuCheckFile(c, kind));
        } catch (IOException ignored) {
        }
        gpuCheckSeq++;
        if (!r.end.equals(CohostCheck.Report.RUN)) synchronized (this) {
          close();
        }
        changed();
      }

      @Override
      public synchronized void line(int part, String line) {
        if (out == null || part != outPart || left <= 0) return;
        left -= line.length() + 1;
        try {
          out.write(line);
          out.write('\n');
          out.flush();
          if (glyph && line.contains("GPU tiles.")) file.getFD().sync();  // 几分钟才几十行；手机要是重启了，就靠它知道画坏过
        } catch (IOException ignored) {
        }
      }

      @Override
      public File gpuDir() {
        return new File("/sys/class/kgsl/kgsl-3d0");
      }

      @Override
      public String stats() {
        return VmGfx.vmbufStats();
      }

      @Override
      public List<String> gfxLog() {
        List<String> l = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(new java.io.FileInputStream(gpuCheckGfxLog()), StandardCharsets.UTF_8))) {
          String s;
          while (l.size() < 5000 && (s = r.readLine()) != null) l.add(s);
        } catch (IOException ignored) {
          // 渲染器没说过话就没有这个文件
        }
        return l;
      }

      @Override
      public long now() {
        return SystemClock.elapsedRealtime();
      }
    };
  }

  /** 反复崩溃、卡死、等太久，用户才关掉或者重启的，也是没开成：日志要发给开发者，不能下次开机就冲掉 */
  private boolean gaveUp() {
    BootVerdict v = verdict;
    return stage < DONE && !bootTest && v != null && (v.looping() || v.stuck() || bootSlow);
  }

  /** 状态里正写着反复崩溃的原因：后面零碎的进展别盖掉它 */
  private boolean loopShown() {
    BootVerdict v = verdict;
    return v != null && v.looping() && stage < DONE && (!loopSaid.isEmpty() || v.ours);
  }

  /** 内核认得触摸的时刻（bench/uml/patches 里 goldfish_pipe 说的一句） */
  private static final String INPUT_AGES = "goldfish_pipe: input takes ages";
  /** 看得出为什么停的，而且不是内核自己出错：系统服务反复死、数据坏了、手机杀的…… */
  private boolean explained() {
    BootVerdict v = verdict;
    BootVerdict.Kind k = v == null ? null : v.kind;
    return k != null && k != BootVerdict.Kind.PANIC && k != BootVerdict.Kind.CRASH && k != BootVerdict.Kind.UNKNOWN;
  }

  private void checkStage(VmConfig c, String line, double sec) {
    if (line.contains(HOST_KILLED)) hostKilled = true;  // 要在看护前面：这一行也是 panic，不能怪到新内核头上
    guardLine(c, line, sec);
    teeLine(c, line);
    memFlow.line(line);
    if (line.contains("vinit: id ") || line.contains("vinit: modem ")) identLine(line);
    vib.vinit(line);
    partsLine(line);
    ksuSafe.line(line);
    refreshLine(line);
    composeLine(line);
    videoTell(video.line(line, stopping || shuttingDown), false);
    sf.line(line);
    opens.line(line);
    if (line.startsWith(WifiDrops.DOWN)) wifiDropped(c);
    String vs = phoneVsync.line(line);
    if (vs != null) note(vs.isEmpty() ? "跟着手机的屏幕刷新：开始了" : "跟着手机的屏幕刷新：没用上" + vs + "，虚拟机按自己的来");
    if (line.contains(INPUT_AGES)) VmScreen.kernelTakesAges = true;
    if (gpuNow) gpuFenceLine(line);
    if (stage >= DONE) probeLine(line);
    // 开到 zygote（/data 早挂好了）以前没有墓碑可看，脚本也不该往里送
    if (stage >= ZYGOTE_STAGE && Tombstones.sign(line)) crashSoon(c, 4000);
    if (!ksuGreeted && line.contains("KernelSU: welcome to KernelSU version")) {
      ksuGreeted = true;
      ksuLoaded = true;
    }
    if (expectCohostAll && line.startsWith("cohost: policy ")) {
      expectCohostAll = false;
      bootCohostAll = line.startsWith("cohost: policy all");
      if (!bootCohostAll) post("注意：要的是同址模式，内核报的是「" + line + "」，这次实际按安全模式在跑");
    }
    if (kernelVersion == null && line.startsWith("Linux version ")) {
      String[] f = line.split(" ");
      if (f.length > 2) kernelVersion = f[2];
    }
    // 控制台一起来就开始收系统日志：厂商系统开不了机，原因多半在那里面
    if (romLogs && (line.contains("starting service 'vm-console'") || line.contains("starting service 'console'"))) send(RomLog.command("log"));
    if (line.contains("Service 'surfaceflinger'") && LogDigest.Reboots.ENDED.matcher(line).find()) {
      sfDeaths++;
      if (loopShown()) return;
      setStatus("图形服务 surfaceflinger 崩溃了 " + sfDeaths + " 次，请分享日志", ERR);
      return;
    }
    if (line.contains("Service 'zygote'") && LogDigest.Reboots.ENDED.matcher(line).find()) {
      zygoteDeaths++;
      if (zygoteDeaths <= 3) autoDiagnose();
      if (romLogs && zygoteDeaths == 2) send(RomLog.command("diag zygote"));
      if (sfDeaths > 0 || loopShown()) return;
      setStatus("zygote 退出了 " + zygoteDeaths + " 次，正在重启（停在：" + STAGES[stage][1] + "）", ERR);
      return;
    }
    if (line.startsWith("reboot: Restarting system")) {
      setStatus("重启中……", WORK);
      return;
    }
    if (line.startsWith("reboot: Power down")) {
      sawPowerDown = true;
      if (stage >= DONE) return;
    }
    if (line.contains("InitFatalReboot") || line.startsWith("reboot: ")) {
      if (!shuttingDown) setStatus("安卓 init 出错要求重启（停在：" + STAGES[stage][1] + "），请分享日志", ERR);
      return;
    }
    int i = stageAt(line, stage, guestApi);
    if (i > stage) {
      for (int j = stage + 1; j <= i; j++) if (stageAt[j] == 0) stageAt[j] = sec;
      stage = i;
      if (STAGES[i][0].contains("bootanim")) probeDue();
      if (i == DONE) {
        // 刚到桌面的半分钟最挤，我们自己的事让出来：诊断、网络诊断、两份摘要、核对手机信息、找 KernelSU 管理器一起往后
        final long late = diagLate();
        final Process bootedVm = vm;
        bootedAfter = (int) sec;
        bootDoneAt = SystemClock.elapsedRealtime();
        bill.begin();
        ui.postDelayed(() -> {
          String s = vm == bootedVm && bootedVm != null ? bill.total() : null;
          if (s != null) logOnly(s);
        }, GuestShell.Bill.SECS * 1000L);
        selDesk(c);
        TeeKeys.reached(c.dir);
        direct.reached();
        boost.reached();
        capBad.reached();
        tune.reached();
        extras.reached();
        videoTell(video.reached(), true);
        videoWatch(bootedVm);
        BootVerdict v = verdict;
        GpuGuard gg = gpuGuard;
        if (v != null && v.gpuNew && gg != null && !gg.failed()) {
          try {
            SparseFiles.writeAtomic(gpuReachedFile(c), gpuReachedKey(c, gpuAdreno != null).getBytes(StandardCharsets.UTF_8));
          } catch (IOException e) {
            note("注意：记不下直通到过桌面（" + e.getMessage() + "）");
          }
        }
        if (v != null) v.booted();
        if (gg != null) {
          gg.booted();
          store.prefs().edit().remove(GPU_BOOT).remove(ADRENO_KILLED + c.id).putString(GPU_RUN, c.id + " " + System.currentTimeMillis()).commit();
        }
        CohostGuard g = guard;
        if (g != null) {
          guardAct(c, g, g.booted());
          if (!g.accel.isEmpty()) store.prefs().edit().remove(ACCEL_BOOT).apply();
        }
        doctorBooted(c);
        quickBooted(c);
        kernBooted(c);
        crashBegin(c);
        adaptBooted(c, true, false);
        c.bootSec = (int) sec;
        c.save();
        setStatus("运行中", OK);
        send(probeCmd());
        ksuManagerLate = late > 0;
        afterDesk(late, bootedVm, () -> {
          send(managerCmd());
          ui.postDelayed(() -> {  // 问过了还没有，就是没装
            if (vm != bootedVm) return;
            ksuManagerLate = false;
            changed();
          }, MANAGER_MS);
        });
        send(SelinuxMode.PROBE);
        rotation.onBooted(c.id);
        ksuSafe.booted();
        phone.booted(batteryBy);
        refresh.booted();
        if (!trialBoot) memGive.booted();
        if (!trialBoot) sf.booted();
        ctxRelief.booted();
        if (c.clipSync) clip.start();
        if (dev.mask != 0) onceBooted("自动旋转没关掉", KEEP_PORTRAIT);
        if (romOplus) onceBooted("厂商系统的毛玻璃设置没写进去", MAKER_BLUR);
        if (romLogs && !trialBoot && !labBoot && !bootMeasured) trimBooted(bootedVm, bootCohostAll && store.prefs().getBoolean(BootTrim.PREF, true));
        if (vib.makerOn()) onceBooted("「响铃时振动」没打开", RING_BUZZ);
        vib.booted();
        final Process buzzVm = vm;
        if (romLogs && !romOplus && !trialBoot) for (long ms : MakerBuzz.LEARN_MS) ui.postDelayed(() -> whenIdle(() -> learnBuzz(buzzVm)), ms);
        identBooted(c, late);
        if (!trialBoot && !labBoot && !bootMeasured && store.prefs().getBoolean(AppOpens.PREF, true)) opens.booted(late, bootCohostAll);
        wifiBooted(c);
        apps = trialBoot || labBoot ? null : AppCompile.booted(this, c);
        // 通知在这里发，不靠界面：App 从最近任务划掉以后界面监听就没了
        VmService.update(ctx);
        failedGone();
        // 自己试的还可能再重启：试完了才说开好了
        if (!trialBoot && store.prefs().getBoolean("notifyBoot", true)) VmService.notifyBooted(ctx, c);
        if (!trialBoot) ui.post(() -> {
          for (Listener l : listeners) l.onBooted(c);
        });
        if (romLogs) {
          ui.postDelayed(() -> whenIdle(() -> {
            if (vm == bootedVm && bootedVm != null && !stopping) send(RomLog.command("desk"));
          }), RomLog.DESK_MS);
          ui.postDelayed(() -> {
            if (vm == bootedVm && bootedVm != null) send(RomLog.stopCommand());
          }, trialBoot ? RomTrial.LAST_MS + 60_000 : 180_000);
          if (!trialBoot) ui.postDelayed(() -> {
            RomTrial.Known k = adaptKnown;
            if (vm == bootedVm && bootedVm != null && !stopping && k != null) new Thread(() -> known(k), "rom-known").start();
          }, KNOWN_MS);
        }
        boolean[] missed = {false};
        if (late > 0) note("自动诊断推后 " + late / 1000 + " 秒：刚到桌面，把处理器让给系统");
        ui.postDelayed(() -> {
          if (late == 0) autoDiagnose();
          else whenIdle(() -> {
            if (diagFree(bootedVm)) autoDiagnose();
            else missed[0] = true;  // 晚了就可能赶上用户已经在测什么：第二次时补做全的
          });
        }, 5000 + late);
        // 再来一次：第一次那会儿 logd 里的东西可能还没出来，也方便对照（有别的操作在跑就算了，免得抢 CPU、扰乱它们的输出）
        ui.postDelayed(() -> whenIdle(() -> {
          if (diagFree(bootedVm)) autoDiagnose(missed[0]);
          ui.postDelayed(() -> {  // 收它的结果，它让了多久这里就晚多久
            if (vm != bootedVm || bootedVm == null || stopping || stage < DONE) return;
            new Thread(() -> saveBootDigest(c, bootedVm, true), "boot-digest").start();
          }, 45000);
        }), 55000 + late);
        ui.postDelayed(() -> whenIdle(() -> {
          // 让过以后可能正赶上别的测试：不是用户点的，不做也不弹提示
          if (vm == bootedVm && bootedVm != null && !stopping && !sceneBusy && !smoothBusy && (!checkBusy || checkSettling)) netDiagnose();
        }), 30000 + late);
        planBooted();
        // 开完机：等自动诊断的结果进了日志，在后台存一份诊断摘要进「历史」；第二次自动诊断（+55 秒）收完后再存一次换掉它，
        // 这样历史里那份带着完整的「现场」（VINTF 原因、焦点），而不是只有第一次没收完的
        ui.postDelayed(() -> {
          if (vm != bootedVm || bootedVm == null || stopping || stage < DONE) return;
          new Thread(() -> saveBootDigest(c, bootedVm, false), "boot-digest").start();
        }, 20000 + late);
      } else if (!loopShown()) {
        setStatus("启动中", WORK);
      }
    }
  }

  // ---- 厂商系统（RomImport 导入的）的日志 ----

  private final RomLog romLog;
  /** 这次开的是厂商系统：系统日志一直往共享目录里写 */
  private volatile boolean romLogs;
  /** 这次开的厂商系统是一加、OPPO、realme 的（{@link RomSlot#oplus}）：只有它们认的设置和属性，别家的不写 */
  private volatile boolean romOplus;

  /** 我们自己到点要跑的诊断：正在滑就往后让一让，免得算进卡顿里。最多让 {@link SlideWatch#WAIT_PREF} 秒，到时候照跑。界面线程 */
  void whenIdle(Runnable r) {
    whenIdle(r, SystemClock.elapsedRealtime(), Long.MAX_VALUE);
  }

  /** most = 最多让多久（毫秒），设置里写得更短的听设置的 */
  private void whenIdle(Runnable r, long since, long most) {
    long now = SystemClock.elapsedRealtime(), w = Math.min(slideWait(now, since), since + Math.min(most, Integer.MAX_VALUE) - now);
    if (slideTest.comparingNow()) w = Math.max(w, SlideWatch.QUIET_MS);  // 「比一比」不到两分钟，插在哪一段里都会算到那一边头上：等它做完
    if (w <= 0) r.run();
    else ui.postDelayed(() -> whenIdle(r, since, most), w);
  }

  private long slideWait(long now, long since) {
    return SlideWatch.wait(now, since, 1000L * store.prefs().getInt(SlideWatch.WAIT_PREF, SlideWatch.WAIT_SEC));
  }

  /** 这次平常开机，停了以后拿来看有没有建议的；到桌面以后这么久才问虚拟机里装了什么，等开机那一阵过去 */
  private volatile RomTrial.Known adaptKnown;
  private static final long KNOWN_MS = 75_000;

  /**
   * 刚到桌面，安卓正一下拉起几十个进程（厂商系统最多，v170 起同址模式的原版也推；安全模式照旧），我们自己的诊断（十来遍 logcat、dumpsys）不去凑那个热闹。默认开：诊断晚半分钟看到的一样多，
   * 推后的只有 App 自己的事，系统和应用一个也没推。自己试、测试用的开机照旧，它们按原来的时间量
   */
  static final String LATE_PREF = "diagLate", LATE_TITLE = "自动诊断晚点做";
  private static final long LATE_MS = 35_000;
  /** 问管理器的那一句发出去以后，最多等多久当没装 */
  private static final long MANAGER_MS = 15_000;

  /** 不急的事：late 毫秒以后、手也不在滑的时候做，虚拟机那时已经停了、换了就不做。late 是 0 当场做，和以前一样 */
  private void afterDesk(long late, Process p, Runnable r) {
    if (late <= 0) r.run();
    else ui.postDelayed(() -> whenIdle(() -> {
      if (vm == p && p != null && !stopping && !shuttingDown) r.run();
    }), late);
  }

  /**
   * App 自己到点跑、没人等着的小脚本（复看 Wi-Fi、点开应用的账）放进后台组，并且记一笔用了多少 CPU。默认开；关掉时发的命令和以前一字不差。
   * 用户点的、连 Wi-Fi 的那几步、要赶着取的（记网络断开）不放：前一种走 {@link GuestShell#run}，后两种 low 写 false，只记账
   */
  static final String AUTO_PREF = "autoLow", AUTO_TITLE = "自动脚本让路";
  private final GuestShell.Bill bill = new GuestShell.Bill();

  private boolean autoEasy() {
    return store.prefs().getBoolean(AUTO_PREF, true);
  }

  GuestShell.Res auto(String who, String script, long ms, boolean low) throws IOException {
    try (GuestShell.Task t = guest.open()) {
      return auto(who, t, script, ms, low);
    }
  }

  private GuestShell.Res auto(String who, GuestShell.Task t, String script, long ms, boolean low) throws IOException {
    if (!autoEasy()) return t.exec(script, ms, null);
    Process p = vm;
    long t0 = SystemClock.elapsedRealtime(), at = t0 - bootDoneAt;
    GuestShell.Res r = null;
    try {
      return r = t.exec(script, ms, null, low ? GuestShell.How.LOW : GuestShell.How.COUNT);
    } finally {
      if (vm == p) logOnly(bill.add(who, at, SystemClock.elapsedRealtime() - t0, r, low));
    }
  }

  /** 开着的这一次：在虚拟机里点重启也算新的一次（{@link #startedAt} 那时不变）。没开着是 null */
  Object thisBoot() {
    return vm;
  }

  /** 到桌面多久了（毫秒） */
  long deskFor() {
    return SystemClock.elapsedRealtime() - bootDoneAt;
  }

  /** 还开着，也没有别的操作在跑 */
  private boolean diagFree(Process p) {
    return vm == p && p != null && !stopping && !sceneBusy && !perfBusy && !ksuBusy && !importing && !smoothBusy && !checkBusy;
  }

  private long diagLate() {
    return (romLogs || bootCohostAll && !bootMeasured) && !trialBoot && !labBoot && store.prefs().getBoolean(LATE_PREF, true) ? LATE_MS : 0;
  }

  /** 几分钟到不了桌面：看几眼卡在哪，写进共享目录，不打扰控制台 */
  private void romWatch(Process p) {
    for (int s : RomLog.LOOK_SEC) ui.postDelayed(() -> {
      if (vm == p && !stopping && stage >= SHELL_STAGE && stage < DONE) send(RomLog.command("diag " + s + "s"));
    }, s * 1000L);
  }

  /** 这次开机进了 KernelSU 安全模式（模块全停用了） */
  public boolean ksuSafeActive() {
    return running() && ksuSafe.state() == KsuSafeBoot.ACTIVE;
  }

  /**
   * 开机完成后问一下：KernelSU 加载了没有、装的是哪家的管理器。
   * kernelsu.ko 加载完会把自己从 /sys/module 里删掉（藏起来，没开 CONFIG_KSU_DEBUG 时都这样），所以还要看 /proc/modules。
   */
  static String probeCmd() {
    return "if [ -d /sys/module/kernelsu ] || grep -q '^kernelsu ' /proc/modules; then echo KSU_LOADED$(echo =1); else echo KSU_LOADED$(echo =0); fi";
  }

  /** 装的是哪家的管理器。每个包名要问一次包管理，刚到桌面时它最忙，所以和上面那句分开，推后了问 */
  static String managerCmd() {
    StringBuilder pk = new StringBuilder();
    for (String[] f : KSU_FAMILIES) pk.append(f[2]).append(' ');
    return "for p in " + pk.toString().trim() + "; do pm path $p >/dev/null 2>&1 && echo KSU_MGR$(echo =)$p && break; done";
  }

  private void checkProbe(String line) {
    String l = line.trim();
    if (l.contains("$(")) return;
    if (l.equals("KSU_LOADED=1")) ksuLoaded = true;
    else if (l.equals("KSU_LOADED=0")) ksuLoaded = ksuGreeted;
    else if (l.startsWith("KSU_MGR=")) {
      ksuManager = l.substring(8);
      ksuManagerLate = false;
    } else return;
    changed();
  }

  /** 每 2 秒：内存（读一个文件）；CPU 在 {@link #startCpuSampler} 的线程里测，不占界面线程 */
  private final Runnable tick = new Runnable() {
    @Override
    public void run() {
      if (vm == null) return;
      rssMb = vmRssMb();
      changed();
      ui.postDelayed(this, 2000);
    }
  };

  private long vmRssMb() {
    int pid = vmPid;
    if (pid <= 0) return 0;
    try (BufferedReader r = new BufferedReader(new java.io.FileReader("/proc/" + pid + "/status"))) {
      String l;
      while ((l = r.readLine()) != null)
        if (l.startsWith("VmRSS:")) return Long.parseLong(l.replaceAll("[^0-9]", "")) / 1024;
    } catch (Exception ignored) {
    }
    return 0;
  }

  private long lastCpu = -1, lastCpuAt;
  /** 保护 lastCpu / lastCpuAt（采样线程写，start() 重置）；cpuGen 每次开机加一，上一次开机的采样线程看到变了就退出 */
  private final Object cpuLock = new Object();
  private final AtomicInteger cpuGen = new AtomicInteger();

  /**
   * 每 5 秒量一次虚拟机用的 CPU（cpuPct，界面状态行上的数）。要翻 /proc 里一百多个进程，原来在界面线程每 2 秒做一次，
   * 现在放在守护线程里；虚拟机一停（vm == null）或者又开了一次机，线程自己退出。
   */
  private void startCpuSampler() {
    final int gen;
    synchronized (cpuLock) {
      gen = cpuGen.incrementAndGet();
      lastCpu = -1;
    }
    Thread t = new Thread(() -> {
      while (vm != null && cpuGen.get() == gen) {
        sampleCpu(gen);
        changed();
        try {
          Thread.sleep(5000);
        } catch (InterruptedException e) {
          return;
        }
      }
    }, "cpu-sample");
    t.setDaemon(true);
    t.start();
  }

  /** 这个 App 所有子进程（内核和每个客户机进程对应的宿主进程）的 CPU 时间（utime+stime，滴答，USER_HZ = 100）之和；读不了 /proc 返回 -1 */
  private long childCpuTicks() {
    long sum = 0;
    int me = android.os.Process.myPid();
    File[] ps = new File("/proc").listFiles();
    if (ps == null) return -1;
    for (File f : ps) {
      String n = f.getName();
      if (n.isEmpty() || n.charAt(0) < '0' || n.charAt(0) > '9') continue;
      int pid;
      try {
        pid = Integer.parseInt(n);
      } catch (NumberFormatException e) {
        continue;
      }
      if (pid == me) continue;
      try (BufferedReader r = new BufferedReader(new java.io.FileReader(new File(f, "stat")))) {
        String st = r.readLine();
        String[] x = st.substring(st.lastIndexOf(')') + 2).split(" ");
        if (x[0].equals("vmnet")) continue;
        sum += Long.parseLong(x[11]) + Long.parseLong(x[12]);
      } catch (Exception ignored) {
      }
    }
    return sum;
  }

  private void sampleCpu(int gen) {
    long sum = childCpuTicks();
    if (sum < 0) return;
    long now = SystemClock.elapsedRealtime();
    VmConfig cur = current;
    synchronized (cpuLock) {
      if (cpuGen.get() != gen) return;  // 又开了一次机：这个结果是上一次的
      if (lastCpu >= 0 && now > lastCpuAt && cur != null) {
        double ticks = (sum - lastCpu) * 1000.0 / 100.0;  // USER_HZ = 100 → 毫秒
        cpuPct = (int) Math.max(0, Math.min(100, ticks * 100 / ((now - lastCpuAt) * Math.max(1, cur.cpus))));
      }
      lastCpu = sum;
      lastCpuAt = now;
    }
  }

  /** zygote 被杀时、开完机 5 秒后（和约一分钟后再一次）自动往控制台敲命令，分享的日志里直接带着 Java 层的崩溃堆栈和 VINTF 报的原因 */
  private void autoDiagnose() {
    autoDiagnose(true);
  }

  /**
   * 控制台是交互的 mksh：每一行它都在读到的时候才回显，所以分开发的多行，后一行的回显会混进前一条命令的输出里（行长超过 60 列左右还会
   * 重画，回显更乱）。「现场」那几段因此整个包在一个 { … } 里发：mksh 把整块读完、回显完才开始跑，回显都在「现场开始」之前。
   * 分段的标记用 $(echo …) 拼，回显的命令行本身不会匹配到；LogDigest.Scene.feed 对漏进来的回显也有兜底（带 $( 或 grep - 的行不收）。
   * full = false（第二次）只跑「现场」那几段，不再重复前面几项。
   *
   * <p>找固定的字一律 grep -F：几万行日志拿一串「a|b|c」的正则去套很慢，手机上量到第二次诊断光一个 grep 就用掉 2.9 秒 CPU，
   * 是那一分钟里虚拟机全部用量的六分之一（v135）。要用正则的先用 -F 筛一遍。能让 logcat 自己筛等级的就让它筛。
   */
  private void autoDiagnose(boolean full) {
    List<String> c = new ArrayList<>();
    c.add("K(){ logcat -d -b crash 2>&1; }; P(){ echo $1=$(getprop $1); }");
    c.add("S(){ echo ==现场$(echo :$1)==; }");
    if (full) {
      c.add("echo ==自动诊断==; uname -r; getprop sys.boot_completed");
      c.add("echo 崩溃次数：$(K|grep -c \"Process: \")，缓冲行数 $(K|grep -c .)");
      // 「signal 11 (SIGSEGV), code 2 (SEGV_ACCERR), fault addr …」那行要留着：没有它分不清是没映射还是权限不对（v123 备用机 zygote 反复段错误就缺这行）
      // 「Abort message」是应用自己写的，里面可能有网址、文件名：不在这里打印，由「原生崩溃」（Tombstones）抹过再给。进程名后面的参数也去掉
      c.add("logcat -d -b crash -v brief|grep -E \">>> |signal [0-9]+ |#0[0-9] \"|sed \"s/\\(>>> [^ ]*\\) .*/\\1 <<</\"|tail -30");
      c.add("I(){ grep -F -e \"Could not create image space\" -e imageless -e \"Failed to mmap at expected\"; }");
      c.add("echo 启动镜像：; logcat -d|I|cut -c1-200|head -4");
      c.add("echo 开机动画结束：$(getprop service.bootanim.exit); ls /dev/input");
      c.add("X(){ grep -vF -e E/ashmem -e GenerationRegistry -e lcd_density -e RenderEngineType -e \"--------- \"; }");
      c.add("logcat -d -b main,system -v brief \"*:E\"|X|tail -40");
      // #64 zygote poll() 返回 -1：下一次发生时一定带着名字（内核 0035 的警告 + Zygote 的异常）；没有这两类行就只有标题行
      c.add("echo 内核警告：; dmesg|grep -F -e \"to user space (\" -e stale -e \"cohost: lost\" -e \"kgslpt: lost\" -e \"kgslpt: all\"|cut -c1-300|tail -9");
      c.add("echo zygote poll：; logcat -d -b main,system,crash -v brief|grep -F -e \"poll failed\" -e Zygote -e ErrnoException|grep -E \"poll failed|Zygote.*(error|abort)|ErrnoException\"|cut -c1-200|tail -6");
      // GSI(A16) 重启的根因（bpfloader 退出码 38 / Kernel eBPF JIT failure / init 因 bpfloader 重启）：LogDigest 的「bpf 加载」一节从内核控制台里收这些行
      // （init 写 /dev/kmsg 的行本来就在控制台里；这里不再 dmesg|grep 一遍：同一行会被数两次，×N 变成假的「重启过」）。只取两个属性；
      // 命令里有 $(，回显不会被收，输出里的 key=value 会
      c.add("echo bpf.progs_loaded=$(getprop bpf.progs_loaded) init.svc.bpfloader=$(getprop init.svc.bpfloader)");
      c.add("echo ==自动诊断结束==");
    }
    // 现场 1：VINTF 报了什么（error=1 是兼容性不过，-19 是读不到运行时信息）
    List<String> sc = new ArrayList<>();
    sc.add("echo ==现场$(echo 开始)==");
    sc.add("V(){ grep -F -e 'Vendor interface is incompatible' -e 'Build fingerprint is not consistent' \\");
    sc.add("-e VintfObject -e verifyWithoutAvb -e 'UIDs on the system' -e 'No kernel entry' \\");
    sc.add("-e 'Kernel version mismatch' -e 'incompatible with kernel' -e 'HALs incompatible'; }");
    sc.add("S vintf");
    sc.add("logcat -d -b main,system -v threadtime|V|cut -c1-420|head -12");
    sc.add("dmesg|grep 'vinit: VINTF'|sed 's/^.*] //'|cut -c1-200|head -4");
    // 现场 2：内核版本、属性、config.gz、sepolicy 版本
    sc.add("S meta");
    sc.add("uname -r; P ro.build.type; P ro.treble.enabled; P ro.boot.logcat");
    sc.add("P sys.boot_completed; P ro.build.fingerprint");
    sc.add("ls -l /proc/config.gz; echo policyvers=$(cat /sys/fs/selinux/policyvers)");
    sc.add("echo getenforce=$(getenforce)");
    // 通用加速真的起作用没有：回收线、后台能用几个核、Java 堆。严格模式下普通 shell 读不了前两个，再用 root 读一次
    sc.add("R(){ cat $1 2>/dev/null || su 0 cat $1 2>&1; }");
    sc.add("echo watermark_scale=$(R /proc/sys/vm/watermark_scale_factor)");
    sc.add("echo bg_cpus=$(R /dev/cpuset/background/cpus) fg_cpus=$(R /dev/cpuset/foreground/cpus) of $(R /dev/cpuset/cpus)");
    sc.add("P dalvik.vm.heapsize; P dalvik.vm.heapgrowthlimit");
    // 现场 3：谁有焦点（TYPE_SYSTEM_ERROR 的「Android System」窗口就是那个对话框）
    sc.add("S focus");
    // 模式串拆开写：回显的命令行里不能出现「CurrentFocus」「Android System」，不然焦点那一段永远像是有系统错误对话框
    sc.add("F=\"Current\"\"Focus|Focused\"\"App|Android\"\" System\"");
    sc.add("timeout 20 dumpsys window|grep -E \"$F\"|head -5");
    // 现场 4：崩溃计数要分清「0 个」和「logcat 没读出来」
    sc.add("S crashcount");
    sc.add("echo crash缓冲行数=$(K|grep -c .) Process行数=$(K|grep -c \"Process: \")");
    sc.add("logcat -g -b main|head -3; P init.svc.logd");
    sc.add("echo ==现场$(echo 结束)==");
    send(TextUtils.join("\n", c) + "\n{\n" + TextUtils.join("\n", sc) + "\n}");
  }

  // ---- Settings 复现并抓崩溃（开发者选项里的一行）：脚本 assets/vmscene.sh 经共享目录放进虚拟机跑，输出收进「现场」----

  /** 控制台的一行是不是现场的输出（是就已经收进缓冲）；手动那次的结束标记到了就收尾 */
  private boolean checkScene(String line) {
    int seq = scene.endSeq();
    boolean mine = scene.feed(line);
    if (mine && scene.endSeq() != seq && sceneBusy && LogDigest.Scene.TAG_MANUAL.equals(scene.endTag())) {
      sceneBusy = false;
      sceneSeq.incrementAndGet();
      String msg = "Settings 复现：抓完了，结果在诊断摘要最前面的「现场」一段（日志页上方「复制摘要」）";
      writeLog(msg);
      post(msg);
      toast("抓完了，复制诊断摘要就带着");
      changed();
    }
    return mine;
  }

  /** 开始抓；没开始（没开完机、有别的活）返回 false，已经弹过提示 */
  public boolean sceneRun() {
    if (!booted()) {
      toast("等安卓启动完成再抓");
      return false;
    }
    if (stopping || shuttingDown) {
      toast("虚拟机正在关机，不抓了");
      return false;
    }
    if (sceneBusy || perfBusy || ksuBusy || importing || smoothBusy || checkBusy) {
      toast("有别的操作在进行，等它结束");
      return false;
    }
    if (rebootReqAt != 0 && SystemClock.elapsedRealtime() - rebootReqAt < 90000) {
      toast("虚拟机正在重启，等它开完机再抓");
      return false;
    }
    sceneBusy = true;
    final int seq = sceneSeq.incrementAndGet();
    changed();
    String msg = "Settings 复现并抓崩溃：开 Settings、再开时钟对照，然后抓日志，通常 1 到 3 分钟，这期间别操作虚拟机";
    writeLog(msg);
    post(msg);
    new Thread(() -> {
      try {
        File dst = new File(shareDir(), SCENE_ASSET);
        BootLoader.copyAsset(ctx, SCENE_ASSET, dst);
        dst.setReadable(true, false);
      } catch (IOException e) {
        if (sceneSeq.get() == seq) {
          sceneBusy = false;
          post("Settings 复现：准备脚本失败（" + e.getMessage() + "）");
          changed();
        }
        return;
      }
      if (!sceneBusy || sceneSeq.get() != seq) return;
      // 一行发完（挂载的判断和测速一样用 MOUNT_SHARE）；这一行的回显在脚本开始跑之前就打完了，不会混进现场
      send("su 0 sh -c '" + MOUNT_SHARE + "sh /mnt/vmshare/" + SCENE_ASSET + "'");
      ui.postDelayed(() -> {
        if (sceneBusy && sceneSeq.get() == seq) {
          scene.abort();
          sceneBusy = false;
          sceneSeq.incrementAndGet();
          String m = "Settings 复现：5 分钟没等到结束标记，已收到的放进了摘要（标了「没收完」）";
          writeLog(m);
          post(m);
          toast(m);
          changed();
        }
      }, 300000);  // 脚本自己超过 150 秒就不再开新的一段，最坏约 200 秒
    }, "scene").start();
    return true;
  }

  private static final String PROBE_PREF = "netProbe";
  /** 虚拟机里没连成的检测地址，下次挑的时候排最后 */
  private static final String PROBE_BAD_PREF = "netProbeBad";

  private final Object probeLock = new Object();
  /** 第几次开机挑的；挑完了；虚拟机已经能收设置了 */
  private int probeSeq;
  private boolean probeReady, probeDue;

  /**
   * 每次开机手机挑一遍联网检测的地址（见 NetProbe），和开机同时进行。虚拟机只在网络连上时读一次，所以挑好了、
   * 虚拟机也收得了，两样齐了就马上写进去，不先写一份旧的：两条命令都在等设置服务，谁后写说不准。
   */
  private void pickProbe() {
    final int seq;
    synchronized (probeLock) {
      seq = ++probeSeq;
      probeReady = probeDue = false;
    }
    Thread t = new Thread(() -> {
      NetProbe last = netProbe(), p = NetProbe.pick(last, store.prefs().getString(PROBE_BAD_PREF, null), NetProbe::connect, 6000, 700, 3500);
      synchronized (probeLock) {
        if (seq != probeSeq) return;
        if (p != null && (last == null || !p.text().equals(last.text()))) store.prefs().edit().putString(PROBE_PREF, p.text()).apply();
        probeReady = true;
        if (probeDue) send(NetProbe.command(netProbe(), guestApi));
      }
      note(p == null ? "网络：联网检测的地址一个都连不上（手机现在有网吗？）"
          : "网络：联网检测用 " + p.http + (p.https == null ? "（没有一个 HTTPS 的能通，只看 HTTP）" : p.https.equals(p.http) ? "" : "、" + p.https + "（HTTPS）"));
      // 挑完了再细看一遍，不耽误挑：哪一步断的，摘要里要说
      note(NetSteps.PREFIX + NetSteps.line(NetSteps.look(NetSteps::connect, 10_000)));
    }, "net-pick");
    t.setDaemon(true);
    t.start();
  }

  /** 开机动画出来了：控制台能用，设置服务快好了 */
  private void probeDue() {
    synchronized (probeLock) {
      probeDue = true;
      if (probeReady) send(NetProbe.command(netProbe(), guestApi));
    }
  }

  private NetProbe netProbe() {
    return NetProbe.parse(store.prefs().getString(PROBE_PREF, null));
  }

  /** 控制台的一行（网络诊断、自动诊断）或自检的说明：虚拟机说现在用的检测地址没连成，记下来 */
  private void probeLine(String line) {
    String h = NetProbe.failed(line);
    if (h == null || h.equals(store.prefs().getString(PROBE_BAD_PREF, null))) return;
    NetProbe p = netProbe();
    if (p == null || !h.equals(p.http) && !h.equals(p.https)) return;
    store.prefs().edit().putString(PROBE_BAD_PREF, h).apply();
    note("网络：虚拟机里连不上检测地址 " + h + "，下次开机换一个");
  }

  public void netDiagnose() {
    // 抓现场的两三分钟里别往控制台敲东西：命令的回显和输出会混进正在收的那一段
    if (sceneBusy || smoothBusy) {
      toast(smoothBusy ? "正在测流畅度，等它结束再做网络诊断" : "正在抓现场，等它结束再做网络诊断");
      return;
    }
    if (checkBusy && !checkSettling) {
      toast("正在自检，等它结束再做网络诊断");
      return;
    }
    send(netDiagnoseCommand(romLogs));
  }

  /** romLogs：系统日志已经在收（{@link RomLog}），从那份里找；不然让 logcat 自己挑，不把整份日志打印出来再筛 */
  static String netDiagnoseCommand(boolean romLogs) {
    String own = "logcat -d -e \"PROBE|isCaptivePortal\" | grep -F NetworkMonitor/", kept = RomLog.MOUNT + "/" + RomLog.DIR + "/";
    return "echo ==网络诊断==; ip -4 -o addr | grep -v ' lo '; "
        + "dumpsys connectivity | grep -E \"Active default network\"; "
        + "dumpsys connectivity 2>/dev/null | grep -m1 \"NetworkAgentInfo{\" | grep -oE \"Capabilities: [A-Z_&]*\"; "
        // 一份写满 4 MB 就换（真机上开机十几秒就换了一次），刚换过的那份是空的，所以连上一份一起看。到桌面三分钟后就不收了（stop），那份是旧的；控制台不一定是 root，看不了也回去问 logcat
        + (romLogs ? "if [ -r " + kept + "boot.txt ] && [ ! -e " + kept + "stop ]; then cat " + kept + "boot.txt.1 " + kept + "boot.txt 2>/dev/null | grep -F NetworkMonitor/ | grep -E \"PROBE|isCaptivePortal\"; else " + own + "; fi" : own)
        + " | cut -c1-200 | tail -6; "
        + "echo ==网络诊断结束==";
  }

  // ---- 虚拟机里的 Wi-Fi（步骤在 GuestWifi） ----

  /** 这次开机的 Wi-Fi；用以太网、没开机是 null */
  private volatile GuestWifi wifi;
  /** 选的是 Wi-Fi、这次却没用上的原因；没有是空串 */
  private volatile String wifiNo = "";
  /** 前面没开到桌面，这次特意不带 */
  private boolean wifiSkipped;
  /** 刚结束的这次开机带的；{@link #guardEnded} 看过就清掉 */
  private volatile GuestWifi wifiRan;
  /** 刚结束的这次没到桌面，或者正在连的时候停了，先怪 Wi-Fi：别的在试的东西（直通、加速、直接映射……）不算没开好 */
  private boolean wifiBlamed;
  private volatile NetDns netDns;
  /** 手机现在的网络按流量计费 */
  private volatile boolean phoneMetered;
  /** 这次开机里网络程序给过虚拟机地址 */
  private volatile boolean netLeased;
  private final Object wifiNap = new Object();
  private boolean wifiPoked;

  private void phoneMeter(boolean metered) {
    phoneMetered = metered;
    GuestWifi w = wifi;
    if (w == null) return;
    w.phone(metered);
    wifiPoke();
  }

  private void wifiPoke() {
    synchronized (wifiNap) {
      wifiPoked = true;
      wifiNap.notifyAll();
    }
  }

  /**
   * 这次开机用 Wi-Fi 就返回那一份设置；不用是 null，原因在 wifiNo。
   * 不看 {@link BootDoctor#noRetry}：厂商系统每次都是那样开的。也不看 {@link BootDoctor#off}：记着的办法（比如兼容图形）和它无关，照样带。
   */
  private WifiSet wifiPlan(VmConfig c, boolean selftest, BootDoctor d) {
    wifiNo = "";
    wifiSkipped = false;
    WifiSet w = store.wifi(c);
    if (!w.wanted(store.wifiByDefault(c), store.wifiApi(c))) return null;
    mask = maskOf(c);  // 名字可能是刚生成的
    // 远程实验室开的照样带：就是要看平常的样子。测试的几种不看、也不改 skip：它们本来就不到桌面
    if (selftest || comparing() || trialBoot) wifiNo = "这是测试用的开机";
    else if (w.gaveUp(appCode())) wifiNo = w.gaveWhy();
    else if (d.noWifi || w.skip) {
      wifiNo = "前面没开到桌面，这次先不带 Wi-Fi";
      wifiSkipped = d.noWifi = true;
    }
    if (wifiNo.isEmpty()) return w.copy();
    note(GuestWifi.TAG + "这次用以太网，" + wifiNo);
    return null;
  }

  private void wifiStart(VmConfig c, WifiSet w) {
    netLeased = false;
    wifiDrops.begin(new File(c.logs(), WifiDrops.FILE));
    if (w == null) {
      wifi = null;
      return;
    }
    final GuestWifi[] me = new GuestWifi[1];
    me[0] = new GuestWifi(w, store.wifiApi(c), appCode(), phoneMetered, new GuestWifi.Io() {
      @Override
      public GuestShell.Res run(String script, long ms) throws IOException {
        return checkBusy ? guest.run(script, ms) : auto("连 Wi-Fi", script, ms, false);  // 自检也从这里问，那是用户点的
      }

      @Override
      public GuestShell.Res low(String script, long ms) throws IOException {
        return auto("复看 Wi-Fi", script, ms, true);
      }

      @Override
      public boolean easy() {
        return autoEasy();
      }

      @Override
      public void send(String line) {
        VmEngine.this.send(line);
      }

      @Override
      public boolean alive() {
        return wifi == me[0] && vm != null && !stopping && !shuttingDown && (rebootReqAt == 0 || SystemClock.elapsedRealtime() - rebootReqAt >= 90000);
      }

      @Override
      public long now() {
        return SystemClock.elapsedRealtime();
      }

      @Override
      public void nap(long ms) throws InterruptedException {
        synchronized (wifiNap) {
          if (wifi == me[0] && !wifiPoked) wifiNap.wait(Math.max(1, ms));
          wifiPoked = false;
        }
      }

      @Override
      public long busy(long since) {
        long now = SystemClock.elapsedRealtime(), w = slideWait(now, since);
        return w <= 0 && measuring() && now - since < GuestWifi.EVERY ? 5000 : w;  // 正在测：等它测完，最多十分钟
      }

      @Override
      public boolean leased() {
        return netLeased;
      }

      @Override
      public void meter(boolean on) {
        NetDns d = netDns;
        if (d != null) d.say("metered " + (on ? 1 : 0));
      }

      @Override
      public void edit(java.util.function.Consumer<WifiSet> change) {
        store.editWifi(c, change);
      }

      @Override
      public String keep() throws IOException {
        try (GuestShell.Task t = guest.open()) {
          BootLoader.copyAsset(ctx, "vmclip.jar", t.file("j.jar"));
          GuestShell.Res r = auto("留住 Wi-Fi", t, GuestWifi.KEEP, 40_000, false);
          String s = r.outText() + " " + r.errText();
          return LogDigest.cut(s.trim().replaceAll("\\s+", " "), 160);
        }
      }

      @Override
      public void note(String s) {
        VmEngine.this.note(s);
      }

      @Override
      public void changed() {
        VmEngine.this.changed();
      }
    });
    wifi = me[0];
    note(GuestWifi.TAG + "这次开机用 Wi-Fi（模拟的，走手机现在的网络）");
  }

  private void wifiBooted(VmConfig c) {
    GuestWifi w = wifi;
    if (w == null) {
      if (wifiSkipped) store.editWifi(c, x -> x.skip = false);  // 不带就能开到：下次再带上试，又不行就算第二次
      return;
    }
    Thread t = new Thread(() -> {
      try {
        w.run();
      } catch (InterruptedException ignored) {
      }
    }, "vm-wifi");
    t.setDaemon(true);
    t.start();
  }

  private final WifiDrops wifiDrops = new WifiDrops();

  /** 模拟 Wi-Fi 断了（不是在关机、重启）：过几秒存一小段和它有关的系统日志，分享完整日志时带上。等到那时再取早被别的冲掉了 */
  private void wifiDropped(VmConfig c) {
    GuestWifi w = wifi;
    long at = SystemClock.elapsedRealtime();
    if (w == null || stage < DONE || stopping || shuttingDown || rebootReqAt != 0 || !wifiDrops.take(at)) return;
    ui.postDelayed(() -> whenIdle(() -> new Thread(() -> {
      if (wifi != w || stopping || shuttingDown || rebootReqAt != 0) return;
      long ago = (SystemClock.elapsedRealtime() - at) / 1000;
      String t;
      try {
        // 不放进后台组：从哪一秒取起，是脚本跑起来时拿虚拟机的钟往回减 ago 算的，只多留了 5 秒，排队等久了断开那一刻就取不到
        t = auto("记网络断开", GuestShell.raw(WifiDrops.script(ago + 5)), 30_000, false).outText();
      } catch (IOException e) {
        t = "没取到：" + e.getMessage();
      }
      if (wifi != w) return;  // 已经是下一次开机了
      try {
        WifiDrops.save(new File(c.logs(), WifiDrops.FILE), "—— 约 " + ago + " 秒前断开，从断开前 5 秒看起 ——", WifiDrops.trim(maskOf(c).hide(t)));
      } catch (IOException ignored) {
        // 手机没空间：少一份日志，不影响别的
      }
    }, "vm-wifi-drop").start(), at + WifiDrops.AFTER, WifiDrops.YIELD), WifiDrops.AFTER);
  }

  /** 内核进程结束了：连的那条线程停下，怪不怪它由 {@link #guardEnded} 看 */
  private void wifiStop() {
    wifiRan = wifi;
    wifi = null;
    wifiPoke();
  }

  /** 没到桌面的原因说不清，有可能是 Wi-Fi 的错。系统自检没过、vinit 走不下去、数据坏了、崩在图形库里的，和它没有关系 */
  private static boolean wifiSuspect(BootVerdict v) {
    return !v.stuck() && !v.selfTest() && v.kind != BootVerdict.Kind.DATA_ERROR && v.kind != BootVerdict.Kind.WIPE_REQUEST && v.blame().where != CrashBlame.Where.GRAPHICS;
  }

  /**
   * 一次开机结束了，要不要怪 Wi-Fi。它最新，所以排在 SELinux 严格后面、别的都前面：只去掉它再开一次，不换别的，也不算自动恢复的次数。
   * 用户停的，和 {@link BadBoots} 一样要等得够久、或者已经看得出开不成才算；手机杀的、虚拟机里要求重启的不算。
   * 返回接着怎么办；null = 不怪它。gpu = 已经看出是直通的错
   */
  private BootDoctor.Plan wifiEnded(VmConfig c, BootDoctor d, BootVerdict v, boolean reached, boolean asked, boolean gpu) {
    GuestWifi w = wifiRan;
    boolean skipped = wifiSkipped, user = asked || shuttingDown || rebootReqAt != 0;
    wifiRan = null;
    wifiSkipped = false;
    if (bootTest || selBlamed || hostKilled || v.kind == BootVerdict.Kind.ASKED || user && d.measured) return null;
    if (!user && (lastExit < 0 || lastExit == 137 || lastExit == 9 || v.kind == BootVerdict.Kind.HOST_KILLED)) return null;  // 用户停的，退出码说明不了什么
    if (reached) {
      if (w != null && w.state == GuestWifi.State.JOINING && !user && !sawPowerDown && lastExit != 0) {
        wifiBlamed = true;  // 一次只怪一个：直接映射、新加速这次不记
        store.editWifi(c, x -> x.failed("连的时候虚拟机自己停了", appCode(), false));
      }
      return null;
    }
    if (user && !bootSlow && !v.looping() && SystemClock.elapsedRealtime() - gpuArmedAt < BadBoots.WAITED_MS) return null;
    if (w == null) {
      if (skipped) store.editWifi(c, x -> {  // 不带也开不到桌面：前面那笔不是它的错。接着还是不带，免得和真的原因搅在一起
        x.worked();
        x.skip = true;
      });
      return null;
    }
    if (gpu || !wifiSuspect(v)) return null;
    wifiBlamed = d.noWifi = true;
    store.editWifi(c, x -> {
      x.failed("带着它没开到桌面", appCode(), false);
      x.skip = true;
    });
    String why = user && !v.looping() ? "开了很久没到桌面" : v.cause();
    if (asked || d.measured) note(GuestWifi.TAG + why + "，下次开机先不带 Wi-Fi");
    return new BootDoctor.Plan(true, null, "带着 Wi-Fi 没开到桌面（" + why + "），先不带它再开一次");
  }

  /** 设置页「联网方式」下面那行：开着时是现在怎样，没开时是上次的问题；没什么可说的是空串。要读文件，别在界面线程的重组里调 */
  String wifiSay(VmConfig c) {
    WifiSet s = store.wifi(c);
    boolean want = s.wanted(store.wifiByDefault(c), store.wifiApi(c));
    if (isRunning(c)) {
      GuestWifi w = wifi;
      if (w != null) {
        if (w.peek()) wifiPoke();
        return want ? w.state.text : "下次开机改用以太网";
      }
      if (want) return wifiNo.isEmpty() ? "下次开机改用 Wi-Fi" : "这次用的是以太网：" + wifiNo;
    }
    if (!want) return "";
    if (s.gaveUp(appCode())) return s.gaveWhy() + "，改用以太网了";
    if (s.skip) return "上次没开到桌面，下次先不带 Wi-Fi，用以太网开";
    return s.fails > 0 ? "上次开机没连上（" + s.why + "），下次再试" : "";
  }

  /** 这次开机时选的 Wi-Fi（和用没用上无关），给设置页对「改了、还没用上」。开着时系统换不了，按系统算出来的两样记着就行 */
  static final class WifiAt {
    final String vm;
    final WifiSet set;
    final boolean def;
    final int api;

    WifiAt(String vm, WifiSet set, boolean def, int api) {
      this.vm = vm;
      this.set = set;
      this.def = def;
      this.api = api;
    }

    boolean on(WifiSet w) {
      return w.wanted(def, api);
    }
  }

  volatile WifiAt wifiAt;

  /** 开着时改过、下次开机才用的 Wi-Fi 设置：写成几个字；没改是空串。按流量计费当场就改，不算。这次因为老连不上用了以太网、点过「再试一次」的也算 */
  String wifiStale(VmConfig c) {
    WifiAt at = wifiAt;
    WifiSet now = c.wifi;
    if (at == null || now == null || !isRunning(c) || !c.id.equals(at.vm) || !c.after().net) return "";
    if (at.on(now) != at.on(at.set)) return at.on(now) ? "联网方式 Wi-Fi" : "联网方式 以太网";
    if (at.on(now) && at.set.gaveUp(appCode()) && !now.gaveUp(appCode())) return "再试一次 Wi-Fi";
    return !at.on(now) || now.sameNet(at.set) ? "" : now.ssid.equals(at.set.ssid) ? "Wi-Fi 密码" : "Wi-Fi 名字";
  }

  /** 上面那几样不要了，还是这次开机用的 */
  void wifiUndo(VmConfig c) {
    WifiAt at = wifiAt;
    if (at == null || wifiStale(c).isEmpty()) return;
    store.editWifi(c, w -> w.back(at.set, appCode()));
    changed();
  }

  /** 改了「按流量计费」：开着的这台当场就改 */
  void wifiMeter(VmConfig c, String meter) {
    GuestWifi w = isRunning(c) ? wifi : null;
    if (w == null) return;
    w.meter(meter);
    wifiPoke();
  }

  /** 改用了以太网、可以点「再试一次」 */
  boolean wifiGaveUp(VmConfig c) {
    WifiSet s = store.wifi(c);
    return s.wanted(store.wifiByDefault(c), store.wifiApi(c)) && s.gaveUp(appCode());
  }

  // ---- 一键自检 ----

  private static final String CHECK_JOB = "自检";

  /** 要关机、重启了：自检马上收尾，别占着位子挡住重新开机 */
  private void stopCheck() {
    if (checkBusy) cancelJob();
  }

  /** 这台上次自检的结果；没测过返回 null。要读文件，别在界面线程的重组里反复调 */
  static SelfCheck.Report selfCheckReport(VmConfig c) {
    return SelfCheck.Report.load(new File(c.logs(), SelfCheck.FILE));
  }

  /** 开始自检；没开始（没开完机、有别的活）返回 false，已经弹过提示 */
  public boolean selfCheckRun() {
    String no = guestBusy();
    if (no == null && importing) no = "正在装应用，等它装完";
    VmConfig c = current;
    if (no != null || c == null) {
      toast(no != null ? no : "虚拟机没在运行");
      return false;
    }
    final boolean started;
    synchronized (this) {
      if (checkBusy) return false;
      checkBusy = true;
    }
    checkLabel = "准备中";
    started = runJob(CHECK_JOB, true, () -> {
      try {
        File old = new File(c.logs(), SelfCheck.FILE);
        SelfCheck.Report r = new SelfCheck(checkHost(c)).run(appVersion());
        // 一项都没做就取消了：上次的结果留着
        if (r.partial && r.count(SelfCheck.SKIP) == r.items.size()) throw new GuestShell.Cancelled();
        r.save(old);
        // 通过的不往日志里写：说明里带「没有崩溃」这样的字，会被当成出错的行数进去
        for (SelfCheck.Item i : r.items) if (i.state == SelfCheck.FAIL || i.state == SelfCheck.WARN) post("自检 " + SelfCheck.MARK[i.state] + " " + i.name + "：" + i.detail);
        writeLog("自检：" + r.summary());
        if (r.partial) throw new GuestShell.Cancelled();
        toast("自检做完了：" + r.summary());
      } finally {
        checkBusy = false;
        checkLabel = null;
      }
    }, null, null);
    if (!started) {
      checkBusy = false;
      checkLabel = null;
    }
    return started;
  }

  // ---- 同址逐项测试（CohostCheck）：每一步单独起一个内核进程，不走 start() / bootKernel() ----
  // 所以它的输出不进 last.log 和界面上的日志，也碰不到 vm、stage、lastExit：开机步骤、「开机失败」、通知、自动诊断、开机摘要、
  // 失败记录、上次开机用时、同址保护、重启逻辑一概不知道它。它占着 job，所以期间不能开机、不能动磁盘，前台服务照常有

  /** 现在不能做同址逐项测试的原因；null = 可以 */
  public String cannotCohostCheck(VmConfig c) {
    if (vm != null) return "先把「" + (current != null ? current.name : "虚拟机") + "」关掉再测";
    String why = cannotStart(c);
    if (why != null) return why;
    if (importingSys) return "正在导入系统，等导入完";
    if (perfBusy || benchBusy || m1Busy || gpuBusy) return "别的测试还在跑，等它做完";
    if (rom.busy()) return romInTheWay() + "，等它做完";
    if (Boolean.FALSE.equals(HostFacts.phantomLimitOff())) return "要先在系统「开发者选项」里停用子进程限制，不然测到一半会被系统杀掉";
    return null;
  }

  /** 这台上次的结果；没测过返回 null。要读文件，别在界面线程的重组里反复调 */
  static CohostCheck.Report cohostCheckReport(VmConfig c) {
    CohostCheck.Report r = CohostCheck.Report.load(new File(c.logs(), CohostCheck.FILE));
    VmEngine e;
    synchronized (VmEngine.class) {
      e = inst;
    }
    if (r == null) return null;
    r.old = e != null && e.cohostOld(r);
    return r.settled(e != null && e.cohostBusy);
  }

  /** 测完以后装过别的版本，或者同一个版本重装过：里面的内核可能换了 */
  private boolean cohostOld(CohostCheck.Report r) {
    return testOld(r.app, r.time);
  }

  boolean testOld(String app, long time) {
    try {
      android.content.pm.PackageInfo p = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
      return !app.equals(p.versionName) || time < p.lastUpdateTime;
    } catch (Exception e) {
      return false;
    }
  }

  /** 每一步的完整控制台输出存在这（下一次测试覆盖） */
  static File cohostCheckLog(VmConfig c, int step) {
    return new File(c.logs(), "cohostcheck-" + (step + 1) + ".log");
  }

  /** 开始；没开始返回 false，已经弹过提示 */
  public boolean cohostCheckRun(VmConfig c) {
    String why = cannotCohostCheck(c);
    if (why != null) {
      toast(why);
      return false;
    }
    synchronized (this) {
      if (cohostBusy) return false;
      cohostSeq = 0;
      cohostBusy = true;
    }
    cohostLabel = "准备中";
    File rd = new File(ctx.getFilesDir(), "cohostcheck-ramdisk.img");
    int cpus = Math.max(1, Math.min(c.cpus, VmStore.KERNEL_MAX_CPUS));
    long mem = store.memMb(c);
    boolean started = runJob(CohostCheck.TITLE, true, () -> {
      CohostCheck.Report r;
      try {
        // init_boot 读不出来（这台还没开过机）时它自己用原厂的，不会在这台的目录里新建东西
        BootLoader.prepareInitrd(ctx, c.dir, rd);
        for (int i = 0; i < CohostCheck.STEPS.size(); i++) cohostCheckLog(c, i).delete();  // 上一轮的，别当成这一轮的
        r = new CohostCheck(cohostHost(c, rd, cpus, mem)).run(new CohostCheck.Report(System.currentTimeMillis(), appVersion(), cpus + " 核 " + mem + " MB"));
      } finally {
        rd.delete();
        cohostBusy = false;
        cohostLabel = null;
      }
      if (r.end.equals(CohostCheck.Report.CANCEL)) throw new GuestShell.Cancelled();
      toast(CohostCheck.TITLE + "做完了：" + r.summary());
      VmService.notifyDone(ctx, CohostCheck.TITLE + "做完了", r.summary());
    }, null, null);
    if (!started) {
      cohostBusy = false;
      cohostLabel = null;
    }
    return started;
  }

  // ---- 内核能力（KernelCheck）：和同址逐项测试一样，单独起进程，占着 job，只开一次 ----

  /** 那次的日志，也是结果（下一次测试覆盖） */
  static File kernelCheckLog(VmConfig c) {
    return new File(c.logs(), KernelCheck.FILE);
  }

  /** 这台上次的结果；没测过返回 null。要读文件，别在界面线程的重组里反复调 */
  static KernelCheck.Report kernelCheckReport(VmConfig c) {
    KernelCheck.Report r = KernelCheck.Report.load(kernelCheckLog(c));
    VmEngine e;
    synchronized (VmEngine.class) {
      e = inst;
    }
    if (r == null) return null;
    r.old = e != null && e.testOld(r.app, r.time);
    r.running = r.end == null && e != null && e.kernelCheckBusy;
    return r;
  }

  /** 开始；没开始返回 false，已经弹过提示 */
  public boolean kernelCheckRun(VmConfig c) {
    String why = cannotCohostCheck(c);
    if (why != null) {
      toast(why);
      return false;
    }
    synchronized (this) {
      if (kernelCheckBusy) return false;
      kernelCheckBusy = true;
    }
    boolean started = runJob(KernelCheck.TITLE, true, () -> {
      int cpus = Math.max(1, Math.min(c.cpus, VmStore.KERNEL_MAX_CPUS));
      long mem = store.memMb(c);
      File rd = new File(ctx.getFilesDir(), "kcheck-ramdisk.img");
      int mode = recoverySafe(c) ? 0 : runMode();  // 这台实际用哪种开机就测哪种：自动恢复让它用安全模式的，快速模式本来就走不通
      KernelCheck.Report r = new KernelCheck.Report(System.currentTimeMillis(), appVersion(), RunMode.NAME[mode] + "，" + cpus + " 核 " + mem + " MB");
      try (Writer out = new OutputStreamWriter(new FileOutputStream(kernelCheckLog(c)), StandardCharsets.UTF_8)) {
        out.write(r.headLine() + "\n");
        out.flush();
        KernelCheck.Judge j = new KernelCheck.Judge(r);
        KernelCheck.run(KernelCheck.runner(kernelCheckHost(c, out, j, rd, cpus, mem, mode)), j);
        synchronized (out) {
          out.write(r.tailLine() + "\n");
        }
      } finally {
        rd.delete();
        kernelCheckBusy = false;
      }
      if (KernelCheck.Report.CANCEL.equals(r.end)) throw new GuestShell.Cancelled();
      toast(KernelCheck.TITLE + "测完了：" + r.summary());
      VmService.notifyDone(ctx, KernelCheck.TITLE + "测完了", r.summary());
    }, null, null);
    if (!started) kernelCheckBusy = false;
    return started;
  }

  private CohostCheck.Host kernelCheckHost(VmConfig c, Writer out, KernelCheck.Judge j, File rd, int cpus, long mem, int mode) {
    return new CohostCheck.Host() {
      private long left = KernelCheck.LOG_MAX;
      private final KernelCheck.Keep keep = new KernelCheck.Keep();

      @Override
      public Process start(CohostCheck.Step s) throws IOException {
        BootLoader.prepareInitrd(ctx, c.dir, rd);
        List<String> cmd = checkCmd(rd, cpus, mem);
        if (mode == 1) cmd.addAll(RunMode.COHOST_ARGS);
        cmd.addAll(s.args);
        line(0, s, "启动：" + TextUtils.join(" ", cmd.subList(1, cmd.size())));
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        pb.environment().put("TMPDIR", ctx.getCacheDir().getPath());
        return startNice(pb);
      }

      @Override
      public void kill(Process p, boolean hard) {
        killCheck(p, hard);
      }

      @Override
      public void progress(int i, CohostCheck.Step s) throws IOException {
        jobStep(j.tried(), j.rows());
      }

      @Override
      public void save(CohostCheck.Report r) {
      }

      @Override
      public void line(int i, CohostCheck.Step s, String line) {
        synchronized (out) {
          if ((left -= line.length() + 1) < 0 && !keep.keep(line)) return;
          try {
            out.write(line);
            out.write('\n');
            out.flush();
          } catch (IOException ignored) {
            // 存不了完整日志不耽误测；收尾以后才来的行也走这里
          }
        }
      }

      @Override
      public long now() {
        return SystemClock.elapsedRealtime();
      }
    };
  }

  // ---- 磁盘加密测速（DiskCheck）：单独起进程，占着 job，只开一次；盘是三个临时文件 ----

  /** 和虚拟手机的盘在同一个存储上，速度才有得比。不放缓存目录：手机空间紧张时系统会把它清掉 */
  private File diskCheckDir() {
    return new File(ctx.getFilesDir(), DiskCheck.DIR);
  }

  /** 测到一半 App 没了，留下的几个 256 MB 临时文件。测试内核可能比 App 多活一会儿，那就等它没了再删 */
  private void diskCheckSweep() {
    if (!diskCheckBusy && !DiskCheck.sweep(diskCheckDir())) ui.postDelayed(this::diskCheckSweep, 60_000);
  }

  /** 那次的日志，也是结果（下一次测试覆盖） */
  static File diskCheckLog(VmConfig c) {
    return new File(c.logs(), DiskCheck.FILE);
  }

  /** 这台上次的结果；没测过返回 null。要读文件，别在界面线程的重组里反复调 */
  static DiskCheck.Report diskCheckReport(VmConfig c) {
    DiskCheck.Report r = DiskCheck.Report.load(diskCheckLog(c));
    VmEngine e;
    synchronized (VmEngine.class) {
      e = inst;
    }
    if (r == null) return null;
    r.old = e != null && e.testOld(r.app, r.time);
    r.running = r.end == null && e != null && e.diskCheckBusy;
    return r;
  }

  /** 现在不能测的原因；null = 可以。要读文件，别在界面线程的重组里反复调 */
  public String cannotDiskCheck(VmConfig c) {
    String why = cannotCohostCheck(c);
    if (why != null) return why;
    if (downloading || gsi.active) return "正在下载系统，等它下完再测，不然不准";
    if (!nativeLib("libvmperf.so").isFile()) return "这个 APK 里没有测速程序";
    try {
      if (DiskCheck.noAes(readSmall(new File("/proc/cpuinfo")))) return "这台手机的处理器没有 AES 指令，用不了加密盘";
    } catch (IOException ignored) {
      // 读不到就让内核自己查
    }
    return VmStore.noSpace(ctx.getFilesDir(), 3 * DiskCheck.IMG);
  }

  private static String readSmall(File f) throws IOException {
    try (InputStream in = new java.io.FileInputStream(f)) {
      byte[] b = new byte[64 << 10];
      int n = 0, k;
      while (n < b.length && (k = in.read(b, n, b.length - n)) > 0) n += k;
      return new String(b, 0, n, StandardCharsets.UTF_8);
    }
  }

  /** 开始；没开始返回 false，已经弹过提示 */
  public boolean diskCheckRun(VmConfig c) {
    String why = cannotDiskCheck(c);
    if (why != null) {
      toast(why);
      return false;
    }
    synchronized (this) {
      if (diskCheckBusy) return false;
      diskCheckBusy = true;
    }
    boolean started = runJob(DiskCheck.TITLE, true, () -> {
      int cpus = Math.max(1, Math.min(c.cpus, VmStore.KERNEL_MAX_CPUS));
      long mem = Math.min(store.memMb(c), DiskCheck.MEM_MB);
      File dir = diskCheckDir(), rd = new File(dir, "ramdisk.img");
      int mode = recoverySafe(c) ? 0 : runMode();  // 和内核能力一样：这台实际用哪种开机就测哪种
      DiskCheck.Report r = new DiskCheck.Report(System.currentTimeMillis(), appVersion(), RunMode.NAME[mode] + "，" + cpus + " 核 " + mem + " MB");
      byte[] key = new byte[DiskXts.KEY];
      try (Writer out = new OutputStreamWriter(new FileOutputStream(diskCheckLog(c)), StandardCharsets.UTF_8)) {
        out.write(r.headLine() + "\n");
        out.flush();
        List<String> seen = new ArrayList<>();
        try {
          DiskCheck.create(dir);
          BootLoader.prepareTestInitrd(ctx, rd, "vmperf", nativeLib("libvmperf.so"));
          new java.security.SecureRandom().nextBytes(key);
          CohostCheck.Step s = DiskCheck.step(dir, mode == 1);
          DiskHost h = new DiskHost(out, s, dir, key, rd, cpus, mem);
          DiskCheck.Judge j = h.judge = new DiskCheck.Judge(s, r, h);
          DiskCheck.run(DiskCheck.runner(h), s, j);
          seen.add("DISK-FREE " + (dir.getUsableSpace() >> 20));
          if (r.markLen > 0) seen.addAll(DiskCheck.verify(dir, key, r));
        } catch (IOException | RuntimeException e) {
          r.end = KernelCheck.Report.ERROR;
          r.error = DiskCheck.reason(e);
        }
        DiskCheck.delete(dir);  // 先腾出地方：手机写满了的话，下面几行也写不进去
        synchronized (out) {
          for (String l : seen) {
            r.line(l);
            out.write(l + "\n");
          }
          out.write(r.tailLine() + "\n");
        }
      } finally {
        Arrays.fill(key, (byte) 0);
        DiskCheck.delete(dir);
        diskCheckBusy = false;
      }
      if (KernelCheck.Report.CANCEL.equals(r.end)) throw new GuestShell.Cancelled();
      toast(DiskCheck.TITLE + "测完了：" + r.summary());
      VmService.notifyDone(ctx, DiskCheck.TITLE + "测完了", r.summary());
    }, null, null);
    if (!started) diskCheckBusy = false;
    return started;
  }

  private final class DiskHost implements CohostCheck.Host, DiskCheck.Phone {
    private final Writer out;
    private final CohostCheck.Step step;
    private final File dir, rd;
    private final byte[] key;
    private final int cpus;
    private final long mem;
    private long left = DiskCheck.LOG_MAX, awayAt = -1;
    private boolean awaySaid;
    private volatile OutputStream in;
    DiskCheck.Judge judge;

    DiskHost(Writer out, CohostCheck.Step step, File dir, byte[] key, File rd, int cpus, long mem) {
      this.out = out;
      this.step = step;
      this.dir = dir;
      this.key = key;
      this.rd = rd;
      this.cpus = cpus;
      this.mem = mem;
    }

    @Override
    public Process start(CohostCheck.Step s) throws IOException {
      List<String> cmd = cohostCheckCmd(s, rd, cpus, mem);
      line(0, s, "启动：" + TextUtils.join(" ", cmd.subList(1, cmd.size())));
      ProcessBuilder pb = new ProcessBuilder(cmd);
      pb.redirectErrorStream(true);
      pb.environment().put("TMPDIR", ctx.getCacheDir().getPath());
      byte[] frame;
      try {
        frame = DiskXts.frame(key);
      } catch (java.security.GeneralSecurityException e) {
        throw new IOException("手机不支持 AES（" + e.getMessage() + "）");
      }
      try {
        Process p = startNice(pb);
        in = p.getOutputStream();
        try {
          in.write(frame);  // 内核一起来就等它，不能让别的先写
          in.flush();
        } catch (IOException e) {
          line(0, s, "密钥没送进去（" + e.getMessage() + "）");  // 内核已经没了：退出码会说为什么
        }
        return p;
      } finally {
        Arrays.fill(frame, (byte) 0);
      }
    }

    /** 先写到存储里再从页缓存里赶走，要用手机上的程序做（Java 没有这个调用）；刚写过的有时要第二次才赶得干净 */
    @Override
    public void drop(int n) {
      boolean ok = false;
      for (int i = 0; i < 2 && !ok; i++) ok = tool("--drop") != null;
      answer("disk-drop " + n + (ok ? " ok" : " no"));
    }

    /** 三个盘里在页缓存里最少的那个有百分之几；有一个看不出来就是 -1 */
    @Override
    public void cached(int n) {
      String s = tool("--cached");
      int min = 100, seen = 0;
      if (s != null) for (String l : s.split("\n")) {
        if (!l.matches("CACHED -?\\d{1,3}")) continue;
        min = Math.min(min, Integer.parseInt(l.substring(7)));
        seen++;
      }
      answer("disk-cache " + n + " " + (seen == DiskCheck.images(dir).length ? min : -1));
    }

    private void answer(String s) {
      try {
        in.write((s + "\n").getBytes(StandardCharsets.US_ASCII));
        in.flush();
      } catch (IOException ignored) {
        // 内核已经没了
      }
    }

    /** 在手机上对三个文件跑一次测速程序的小工具，返回它说的话；没做成是 null */
    private String tool(String what) {
      List<String> cmd = new ArrayList<>(Arrays.asList(nativeLib("libvmperf.so").getPath(), what));
      for (File f : DiskCheck.images(dir)) cmd.add(f.getPath());
      Process p = null;
      try {
        p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        p.getOutputStream().close();
        // 只有三行，管道装得下，先等它完
        long end = now() + 8_000;
        Integer code;
        while ((code = CohostCheck.exitOf(p)) == null && now() < end) Thread.sleep(5);
        if (code == null || code != 0) return null;
        byte[] b = new byte[4096];
        int n = 0, k;
        while (n < b.length && (k = p.getInputStream().read(b, n, b.length - n)) > 0) n += k;
        return new String(b, 0, n, StandardCharsets.UTF_8);
      } catch (IOException e) {
        return null;
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return null;
      } finally {
        if (p != null) p.destroy();
      }
    }

    @Override
    public void kill(Process p, boolean hard) {
      killCheck(p, hard);
    }

    @Override
    public void progress(int i, CohostCheck.Step s) throws IOException {
      jobStep(judge.rows(), judge.all());
      // 界面不在前面（切走了、锁屏了）手机会把活挪到慢的核上：记一笔，和结果一起说。转屏时会空一下，不算
      if (VmService.visible) awayAt = -1;
      else if (awayAt < 0) awayAt = now();
      else if (!awaySaid && now() - awayAt > 2000) {
        awaySaid = true;
        line(i, s, "DISK-AWAY");
        judge.line("DISK-AWAY");
      }
    }

    @Override
    public void save(CohostCheck.Report r) {
    }

    @Override
    public void line(int i, CohostCheck.Step s, String line) {
      synchronized (out) {
        // 刷屏时别写满手机；测速自己的行都留着，看结果时要重新读
        if ((left -= line.length() + 1) < 0 && !line.contains("DISK-") && !line.contains("Kernel panic")) return;
        try {
          out.write(line);
          out.write('\n');
          out.flush();
        } catch (IOException ignored) {
          // 存不了完整日志不耽误测；收尾以后才来的行也走这里
        }
      }
    }

    @Override
    public long now() {
      return SystemClock.elapsedRealtime();
    }
  }

  /** 公共参数和正式开机一样，只是没有磁盘、画面、网络、声音；也不带用户写的附加内核参数，免得比出来的不是这一项 */
  private List<String> cohostCheckCmd(CohostCheck.Step s, File rd, int cpus, long mem) {
    List<String> cmd = checkCmd(rd, cpus, mem);
    cmd.addAll(s.cmdline());
    return cmd;
  }

  private List<String> checkCmd(File rd, int cpus, long mem) {
    String lib = ctx.getApplicationInfo().nativeLibraryDir;
    List<String> cmd = new ArrayList<>(Arrays.asList(
        new File(lib, "libumlandroid.so").getPath(), "mem=" + mem + "M", "ncpus=" + cpus, "initrd=" + rd.getPath(), "reboot_exit",
        "printk.devkmsg=on", "con=null", "con0=fd:0,fd:1", "seccomp=on", "cohost_watchdog=30"));
    File stub = new File(lib, "libstubexe.so");
    if (stub.isFile() && !Arrays.asList(extraArgs().split("\\s+")).contains("stub_exe=memfd")) cmd.add("stub_exe=" + stub.getPath());
    return cmd;
  }

  void killCheck(Process p, boolean hard) {
    if (!hard) p.destroy();
    else if (Build.VERSION.SDK_INT >= 26) p.destroyForcibly();
    else if (pidOf(p) > 0) android.os.Process.killProcess(pidOf(p));
  }

  private CohostCheck.Host cohostHost(VmConfig c, File rd, int cpus, long mem) {
    return new CohostCheck.Host() {
      private Writer out;
      private int outStep = -1;

      @Override
      public Process start(CohostCheck.Step s) throws IOException {
        List<String> cmd = cohostCheckCmd(s, rd, cpus, mem);
        int i = CohostCheck.STEPS.indexOf(s);
        open(i);
        line(i, s, "启动：" + TextUtils.join(" ", cmd.subList(1, cmd.size())));
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        pb.environment().put("TMPDIR", ctx.getCacheDir().getPath());
        return startNice(pb);
      }

      private synchronized void open(int i) {
        try {
          if (out != null) out.close();
        } catch (IOException ignored) {
        }
        outStep = i;
        try {
          out = new OutputStreamWriter(new FileOutputStream(cohostCheckLog(c, i)), StandardCharsets.UTF_8);
        } catch (IOException e) {
          out = null;  // 存不了完整日志不耽误测
        }
      }

      @Override
      public void kill(Process p, boolean hard) {
        killCheck(p, hard);
      }

      @Override
      public void progress(int i, CohostCheck.Step s) throws IOException {
        cohostLabel = "第 " + (i + 1) + " 步，共 " + CohostCheck.STEPS.size() + " 步：" + s.name;
        jobStep(i, CohostCheck.STEPS.size());
      }

      @Override
      public void save(CohostCheck.Report r) {
        try {
          r.save(new File(c.logs(), CohostCheck.FILE));
        } catch (IOException ignored) {
        }
        cohostSeq++;
        changed();
      }

      @Override
      public synchronized void line(int i, CohostCheck.Step s, String line) {
        if (out == null || i != outStep) return;  // 上一步被杀时拖后腿的行，别写进这一步
        try {
          out.write(line);
          out.write('\n');
          out.flush();  // App 或手机这时没了，最后几行才是要看的；一步只有几百行
        } catch (IOException ignored) {
        }
      }

      @Override
      public long now() {
        return SystemClock.elapsedRealtime();
      }
    };
  }

  private String appVersion() {
    try {
      return ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionName;
    } catch (Exception e) {
      return "?";
    }
  }

  private SelfCheck.Host checkHost(VmConfig c) {
    return new SelfCheck.Host() {
      @Override
      public Object session() {
        Process p = vm;
        if (p == null || asked()) return null;
        try {
          p.exitValue();
          return null;  // 进程已经没了，只是 vm 还没换（虚拟机自己重启时有几秒是这样）
        } catch (IllegalThreadStateException e) {
          return p;
        }
      }

      @Override
      public Tombstones.Found crashes(GuestShell.Tick tick) throws IOException {
        return crashRun(c, 30_000, tick);
      }

      @Override
      public boolean asked() {
        return stopping || shuttingDown || rebootReqAt != 0 && SystemClock.elapsedRealtime() - rebootReqAt < 90000;
      }

      @Override
      public String soundError() {
        return VmSound.openError();
      }

      @Override
      public boolean soundMuted() {
        return VmSound.muted();
      }

      @Override
      public boolean phoneVolumeZero() {
        return VmSound.phoneZero(ctx);
      }

      /** 开完机 +5 秒是自动诊断，+30 秒是网络诊断：让它们先发，自检的命令排在后面 */
      @Override
      public void settle() throws IOException {
        checkSettling = true;
        try {
          while (bootDoneAt != 0 && SystemClock.elapsedRealtime() - bootDoneAt < 32_000 && session() != null) {
            checkLabel = "等开机后的诊断做完";
            step(-1, 0, null);
            Thread.sleep(200);
          }
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new GuestShell.Cancelled();
        } finally {
          checkSettling = false;
        }
      }

      @Override
      public boolean turnedBack() {
        return !rotation.landscape() || rotation.busy();
      }

      @Override
      public GuestShell guest() {
        return guest;
      }

      @Override
      public boolean clip(String text) throws IOException {
        return clip.paste(text, () -> {}, () -> step(-1, 0, null));
      }

      @Override
      public void pressBack() {
        VmScreen.pressKey(VmScreen.KEY_BACK);
      }

      @Override
      public String gfxStats() {
        return LabEngineAccess.gfxStatsAndReset();
      }

      @Override
      public void helper(File dst) throws IOException {
        BootLoader.copyAsset(ctx, "vmclip.jar", dst);
      }

      @Override
      public VmSound.Stats sound() {
        return VmSound.current();
      }

      @Override
      public Object[] refresh() throws IOException {
        return refresh.test();
      }

      @Override
      public Object[] identity(GuestShell.Tick tick) throws IOException {
        return identTest(tick);
      }

      @Override
      public Object[] wifi() throws IOException {
        GuestWifi w = wifi;
        return w != null ? w.check() : new Object[] {SelfCheck.SKIP, !c.net ? "这台没开网络" : wifiNo.isEmpty() ? "这台用的是以太网" : "这次用的是以太网：" + wifiNo};
      }

      @Override
      public Object[] noNet() throws IOException {
        GuestWifi w = wifi;
        return w == null ? null : w.noNet();
      }

      @Override
      public GuestDefaults.Battery battery() {
        return batteryBy != GuestDefaults.BatteryBy.TYPED && store.prefs().getBoolean(GuestDefaults.PREF_BATTERY, true) ? PhoneSync.read(ctx) : null;
      }

      @Override
      public String cannotRotate() {
        if (!VmGfx.canRotate()) return "这个渲染器转不了屏";
        if (rotation.landscape() || rotation.busy()) return "现在是横屏：切回竖屏再测";
        return VmRecorder.active() ? "正在录屏" : null;
      }

      @Override
      public String rotate(boolean land) throws IOException {
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        String[] why = new String[1];
        rotation.set(c.id, land, w -> {
          why[0] = w;
          done.countDown();
        });
        try {
          for (int i = 0; i < 350; i++) {
            if (done.await(200, java.util.concurrent.TimeUnit.MILLISECONDS)) return why[0];
            if (land) step(-1, 0, null);  // 转回来的时候不管取消，一定等它做完
          }
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        return "等了太久没反应";
      }

      @Override
      public boolean net() {
        return c.net;
      }

      @Override
      public List<String> netHosts() {
        return NetProbe.checkHosts(netProbe());
      }

      @Override
      public String netDetail(List<String> names) throws IOException {
        // 手机的解析器可能卡几十秒又打断不了：每个名字一条线程，有一个解析出来就够，这边最多等 6 秒，一直能取消
        java.util.concurrent.CountDownLatch hit = new java.util.concurrent.CountDownLatch(1);
        AtomicInteger left = new AtomicInteger(names.size());
        java.util.concurrent.atomic.AtomicBoolean ok = new java.util.concurrent.atomic.AtomicBoolean();
        long t0 = System.nanoTime();
        for (String name : names) {
          Thread t = new Thread(() -> {
            boolean r = false;
            try {
              r = java.net.InetAddress.getAllByName(name).length > 0;
            } catch (IOException | RuntimeException ignored) {
            }
            if (r) ok.set(true);
            if (left.decrementAndGet() == 0 || r) hit.countDown();
          }, "check-dns");
          t.setDaemon(true);
          t.start();
        }
        try {
          for (int i = 0; i < 30 && !hit.await(200, java.util.concurrent.TimeUnit.MILLISECONDS); i++) step(-1, 0, null);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new IOException("被打断", e);
        }
        String phone = "手机上的 App 自己" + (ok.get() ? "能解析" : "也解析不了") + "（" + (System.nanoTime() - t0) / 1_000_000 + " 毫秒）"
            + (ok.get() ? "" : "，检查手机的网络");
        String s = netDnsState;
        return phone + "；网络程序"
            + (netProc == null ? "没在运行" : s == null ? "还没说过解析的结果" : "最近一次说：" + s);
      }

      @Override
      public File disk() {
        return c.dir;
      }

      @Override
      public long now() {
        return System.currentTimeMillis();
      }

      @Override
      public void step(int done, int n, String what) throws IOException {
        if (done < 0) {  // 每条命令跑着的时候一秒问好几次，别每次都刷新界面和通知
          if (jobCancel) throw new GuestShell.Cancelled();
          return;
        }
        checkLabel = what;
        jobStep(done, n);
      }
    };
  }

  // ---- 关机、重启、控制台 ----

  /** 一个线程按顺序写（以前每条一个线程，连着发两条不保证先后） */
  private final java.util.concurrent.ExecutorService sender = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
    Thread t = new Thread(r, "console-send");
    t.setDaemon(true);
    return t;
  });

  public void send(String cmd) {
    Writer w = console;
    if (w == null) return;
    sender.execute(() -> {
      if (console != w) return;  // 排队期间虚拟机停了或重启了：这一条是发给上一次开机的
      try {
        w.write(cmd + "\n");
        w.flush();
      } catch (Exception e) {
        post("（发送失败：" + e.getMessage() + "）");
      }
    });
  }

  /** 控制台里敲的命令（日志页下面的输入框） */
  public boolean sendCommand(String cmd) {
    if (console == null) {
      toast("虚拟机没在运行");
      return false;
    }
    post("$ " + cmd);
    send(cmd);
    return true;
  }

  /** 强制停止：直接结束虚拟机进程（相当于拔电源） */
  public void forceStop() {
    stop(false);
  }

  /** again = 停好了再开。每次停都重新定：先点重启再点停止，就是不开了 */
  private void stop(boolean again) {
    trialEnd(again ? "你点了重启" : "你停的");
    synchronized (this) {
      stopping = true;
      restartPending = again;
      if (vm == null && busy) setStatus("正在停止……", WORK);  // 进程还没起来：开机线程走到下一步就停
    }
    runStopping();
    if (dropRetry(STOPPED, IDLE)) return;
    stopCheck();
    Process p = vm;
    if (p != null) p.destroy();
  }

  /**
   * 关机（两次开机之间、进程还没起来的，就是不开了）：安卓的控制台 shell 起来以后让它自己关（reboot -p，/data 不会坏）；
   * 还没到那一步或者 30 秒没关掉，就直接停。之后再按一次就是强制停止。
   */
  public void shutdown() {
    if (vm == null) {
      if (busy) forceStop();
      return;
    }
    if (shuttingDown) {
      forceStop();
      return;
    }
    trialEnd("你停的");
    shuttingDown = true;
    stopCheck();
    if (console == null || stage < SHELL_STAGE) {
      forceStop();
      return;
    }
    synchronized (this) {
      stopping = true;
      restartPending = false;
    }
    runStopping();
    setStatus("正在关机……", WORK);
    VmService.update(ctx);  // 通知上也写成正在关机
    boolean measuring = smoothBusy;
    String off = smoothInterrupt() + rotation.beforePowerOff() + refresh.beforePowerOff() + "su 0 reboot -p";
    if (measuring || !crashLast(current, off)) send(off);  // 最后看一眼有没有崩过
    Process p = vm;
    ui.postDelayed(() -> {
      if (vm != null && vm == p) {
        post("（30 秒没关掉，强制停止）");
        forceStop();
      }
    }, 30000);
  }

  /** 流畅度脚本在前台跑着（一两分钟）：关机/重启的命令会排在它后面，先结束这次测量并发 Ctrl-C 打断脚本；没在测就是空串 */
  private String smoothInterrupt() {
    if (!smoothBusy) return "";
    smooth.abort();
    smoothEnd("测流畅度：关机/重启，这次不测了");
    return "\u0003\n";
  }

  /** 重启：安卓起来了就让它自己重启（内核以退出码 99 结束，App 重新读 init_boot 再开机）；否则停掉再开 */
  public void restart() {
    restart(false);
  }

  /** 远程实验室要的重启：同 {@link #startByLab}，没成就是没成 */
  public void restartByLab() {
    restart(true);
  }

  private void restart(boolean lab) {
    if (vm == null) return;
    trialEnd("你点了重启");
    labBoot = lab;
    if (console != null && stage >= SHELL_STAGE) {
      setStatus("重启中……", WORK);
      remodeOnReboot = true;  // 重启也重新读「运行模式」选项（和附加内核参数一样），不只是两种模式对比那一次
      rebootReqAt = SystemClock.elapsedRealtime();
      stopCheck();
      boolean measuring = smoothBusy;
      String off = smoothInterrupt() + rotation.beforePowerOff() + refresh.beforePowerOff() + "su 0 reboot";
      if (measuring || !crashLast(current, off)) send(off);
      // 控制台卡住或安卓不响应：和关机一样有个兜底，停掉再开（正常重启时循环接手后会把 rebootReqAt 清 0、vm 也换了）
      Process p = vm;
      long at = rebootReqAt;
      ui.postDelayed(() -> {
        if (vm != null && vm == p && !stopping && rebootReqAt == at) {
          post("（60 秒没重启，停掉再开）");
          stop(true);
        }
      }, 60000);
      return;
    }
    stop(true);
  }

  public File shareDir() {
    File d = new File(ctx.getFilesDir(), "vmshare");
    d.mkdirs();
    return d;
  }

  // ---- 装 APK ----

  /** 装一个 APK 或拆分包（实现在 Transfers.kt，走 GuestShell）；装上了回界面线程调 after。{@link #importing} 从头到尾为 true */
  public void importApk(Uri uri, Runnable after) {
    Transfers.install(this, java.util.Collections.singletonList(uri), after);
  }

  // ---- KernelSU（LKM 模式）----
  //
  // 内核本身不带 KernelSU，开了模块支持。各家的 kernelsu.ko 按这个内核编好放在 APK 里。
  // init_boot 修补后：/init = ksuinit、/init.real → vinit、/kernelsu.ko。App 当 bootloader，开机时读 init_boot。
  // 修补可以 App 自己做（BootLoader.patchKsu，关机时），也可以在虚拟机里用管理器 / ksud 做（下面这些）。

  /** {家族, 名字, 管理器包名（空格分隔，按顺序找）} */
  public static final String[][] KSU_FAMILIES = {
    {"official", "官方 KernelSU", "me.weishu.kernelsu"},
    {"nova", "SukiSU-Nova", "com.sukisu.nova com.sukisu.ultra com.sukisu.nova.pr"},
  };
  private static final String KSU_MARK = "==KSU结束==";
  private static final String KSU_FLASHED = "==刷入成功==";
  private static final String MOUNT_SHARE =
      "mkdir -p /mnt/vmshare; grep -q \" /mnt/vmshare hostfs \" /proc/mounts || mount -t hostfs none /mnt/vmshare; ";
  private static final String FLASH_CHECK =
      "if [ -z \"$f\" ]; then echo 没找到要刷的镜像; elif [ \"$(head -c 8 \"$f\")\" != ANDROID! ]; then echo 不是安卓 boot 镜像：$f; "
      + "else echo 刷入 $f; dd if=\"$f\" of=/dev/block/by-name/init_boot bs=1048576 conv=fsync && sync && echo ==刷入$(echo 成功)==; fi";
  private volatile boolean ksuRebootAfter, ksuFlashed;
  private volatile int ksuSeq;

  /** 关机时：App 自己修补（或换一家） */
  public void ksuPatch(VmConfig c, String family, Runnable done) {
    if (isRunning(c)) {
      toast("关机后才能修补");
      return;
    }
    if (SnapshotStore.pending(c)) {
      toast(RESTORE_PENDING);
      return;
    }
    runJob("修补 init_boot", () -> {
      BootLoader.patchKsu(ctx, c.dir, family);
      recoveryRamdisk(c);
      c.root = family;
      c.save();
    }, () -> {
      toast("已修补：下次开机加载 " + VmStore.rootName(family));
      if (done != null) done.run();
    });
  }

  /** 关机时：还原原厂 init_boot */
  public void ksuRestoreStock(VmConfig c, Runnable done) {
    if (isRunning(c)) {
      toast("关机后才能还原");
      return;
    }
    if (SnapshotStore.pending(c)) {
      toast(RESTORE_PENDING);
      return;
    }
    runJob("还原 init_boot", () -> {
      BootLoader.writeStock(ctx, BootLoader.initBoot(c.dir));
      c.root = VmConfig.ROOT_NONE;
      c.save();
    }, () -> {
      toast("已还原原版 init_boot，下次开机不加载 KernelSU");
      if (done != null) done.run();
    });
  }

  private boolean ksuReady() {
    if (!booted()) {
      toast("等安卓启动完成");
      return false;
    }
    if (checkBusy) {
      toast("正在自检，等它做完");
      return false;
    }
    if (ksuBusy || sceneBusy || smoothBusy) {
      toast(ksuBusy ? "上一个 KernelSU 操作还没完" : smoothBusy ? "正在测流畅度，等它结束" : "正在抓 Settings 崩溃现场，等它结束");
      return false;
    }
    return true;
  }

  /** 把 APK 里的 kernelsu-*.ko、示例 KPM 和原厂 init_boot.img 拷进共享目录 ksu/（虚拟机里是 /mnt/vmshare/ksu） */
  private void stageKsuFiles() throws IOException {
    File d = new File(shareDir(), "ksu");
    d.mkdirs();
    d.setReadable(true, false);
    d.setExecutable(true, false);
    for (String[] f : KSU_FAMILIES) {
      File ko = new File(d, "kernelsu-" + f[0] + ".ko");
      if (kernPrev != null) java.nio.file.Files.write(ko.toPath(), kernPrev.ko(ctx, f[0]));  // 和正在跑的内核配套
      else BootLoader.copyAsset(ctx, "ksu/kernelsu-" + f[0] + ".ko", ko);
      ko.setReadable(true, false);
    }
    String[] assets = ctx.getAssets().list("ksu");
    if (assets != null)
      for (String a : assets) {
        if (!a.endsWith(".kpm")) continue;
        File kpm = new File(d, a);
        BootLoader.copyAsset(ctx, "ksu/" + a, kpm);
        kpm.setReadable(true, false);
      }
    File img = new File(d, "init_boot.img");
    BootLoader.copyAsset(ctx, "init_boot.img", img);
    img.setReadable(true, false);
  }

  private void ksuRun(String what, boolean rebootAfter, String cmd) {
    ksuBusy = true;
    ksuRebootAfter = rebootAfter;
    changed();
    post("KSU：" + what);
    writeLog("KSU：" + what);
    new Thread(() -> {
      try {
        stageKsuFiles();
      } catch (IOException e) {
        ksuDone("KSU：准备文件失败（" + e.getMessage() + "）");
        return;
      }
      send("su 0 sh -c '" + MOUNT_SHARE + cmd + "'; echo ==KSU$(echo 结束)==");
      int seq = ++ksuSeq;
      ui.postDelayed(() -> {
        if (ksuBusy && ksuSeq == seq) ksuDone("KSU：3 分钟没等到结果，看日志");
      }, 180000);
    }, "ksu").start();
  }

  /** 把 kernelsu.ko 和原厂 init_boot.img 放进虚拟机的 Download/KernelSU（管理器里自己修补用） */
  public void ksuPrepare() {
    if (!ksuReady()) return;
    ksuRun("把 kernelsu.ko 和原厂 init_boot.img 放进虚拟机 Download/KernelSU", false,
        "d=/sdcard/Download/KernelSU; mkdir -p $d && cp /mnt/vmshare/ksu/* $d/ && ls -l $d");
  }

  /** 刷入虚拟机 Download 里最新的 kernelsu_patched_*.img，然后重启 */
  public void ksuFlashPatched() {
    if (!ksuReady()) return;
    ksuRun("刷入修补好的 init_boot", true,
        "f=$(ls -t /sdcard/Download/kernelsu_patched_*.img 2>/dev/null | head -n 1); " + FLASH_CHECK);
  }

  /** 用虚拟机里已装的管理器自带的 ksud 修补并刷入，然后重启 */
  public void ksuOneClick(int which) {
    if (!ksuReady()) return;
    String[] f = KSU_FAMILIES[which];
    ksuRun("用 " + f[1] + " 管理器自带的 ksud 修补 init_boot 并刷入", true,
        "p=; for c in " + f[2] + "; do p=$(pm path $c 2>/dev/null | head -n 1 | sed s/^package://); "
        + "[ -n \"$p\" ] && { echo 找到管理器 $c; break; }; done; "
        + "if [ -z \"$p\" ]; then echo 虚拟机里没装 " + f[1] + " 管理器（找的包名：" + f[2] + "），先用「装 APK」装上。"
        + "虚拟机里像 KernelSU 管理器的应用：; pm list packages | grep -iE \"ksu|kernelsu|sukisu|weishu\" || echo （没有）; "
        + "else k=$(ls ${p%/*}/lib/*/libksud.so 2>/dev/null | head -n 1); "
        + "if [ -z \"$k\" ]; then for f in ${p%/*}/lib/*/lib*.so; do case ${f##*/} in libkptools.so|libadbroot.so) continue;; esac; "
        + "grep -q boot-patch \"$f\" 2>/dev/null && { k=$f; echo ksud 是 ${f##*/}; break; }; done; fi; "
        + "if [ -z \"$k\" ]; then echo 找不到管理器里的 ksud（${p%/*}/lib 下没有 libksud.so，也没有带 boot-patch 的库）; ls -lR ${p%/*}/lib; "
        + "else cd /data/local/tmp && \"$k\" boot-patch -b /dev/block/by-name/init_boot --flash -m /mnt/vmshare/ksu/kernelsu-" + f[0]
        + ".ko && echo ==刷入$(echo 成功)==; fi; fi");
  }

  /** 运行中：把原厂 init_boot 刷回去并重启 */
  public void ksuRestoreRunning() {
    if (!ksuReady()) return;
    ksuRun("恢复原厂 init_boot", true, "f=/mnt/vmshare/ksu/init_boot.img; " + FLASH_CHECK);
  }

  // ---- 跳过开机引导（SkipGuide） ----

  /** 在界面线程回来。plan 是 null = 没问到，error 是原因 */
  interface GuideAsked {
    void got(SkipGuide.Plan plan, String error);
  }

  /** 正在问或者正在做 */
  private volatile boolean guideBusy;

  /** 这台现在不能跳过的原因，null = 可以点 */
  String guideCannot(VmConfig c) {
    if (!isRunning(c)) return "开机后可用";
    if (trialBoot) return "正在自己试，等它试完";
    if (guideBusy) return "正在做，等一下";
    return guestBusy();
  }

  interface GsfAsked {
    /** 界面线程。两个都是 null = 谷歌还没给这台发 */
    void got(String id, String error);
  }

  volatile boolean gsfBusy;

  /** 谷歌服务框架的设备编号（登记未认证设备用）。拷一份数据库出来读，原来那份不动；编号不进日志 */
  static final String GSF = GuestShell.raw("D=/data/local/tmp/vmgsf\ntrap 'rm -rf $D' EXIT\nrm -rf $D; mkdir -m 700 $D || exit 1\n"
      + "S=\nfor p in gsf gms; do f=/data/user/0/com.google.android.$p/databases/gservices.db; [ -s $f ] && S=$f && break; done\n[ -n \"$S\" ] || exit 3\n"
      + "for x in '' -wal; do [ ! -e $S$x ] || cat $S$x >$D/g.db$x || exit 1; done\n" + GuestClip.BOOTCP
      + "cat j.jar >$D/j.jar && chmod 444 $D/j.jar || exit 1\ncd /\nCLASSPATH=$D/j.jar timeout 30 app_process /system/bin --nice-name=vmgsf com.xycs.vmclip.Gsf $D/g.db\nexit $?");

  void gsfAsk(VmConfig c, GsfAsked to) {
    String no = guideCannot(c);
    if (no != null || gsfBusy) {
      to.got(null, no != null ? no : "正在看");
      return;
    }
    gsfBusy = true;
    changed();
    new Thread(() -> {
      String id = null, err = null;
      try (GuestShell.Task t = guest.open()) {
        BootLoader.copyAsset(ctx, "vmclip.jar", t.file("j.jar"));
        GuestShell.Res r = t.exec(GSF, 60_000, null);
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^gsf=(\\d{6,20})$", java.util.regex.Pattern.MULTILINE).matcher(r.outText());
        if (m.find()) id = m.group(1);
        else if (r.rc != 3) err = "代码 " + r.rc + " " + r.errText();
      } catch (IOException e) {
        err = String.valueOf(e.getMessage());
      }
      if (err != null) note("设备编号没读出来：" + err);
      gsfBusy = false;
      String got = id, why = err;
      ui.post(() -> {
        changed();
        to.got(got, why);
      });
    }, "gsf-id").start();
  }

  /** 问虚拟机：引导是哪个、以后的桌面是哪个、能不能跳过。什么也不改 */
  void guideAsk(VmConfig c, GuideAsked to) {
    guideRun(c, () -> {
      SkipGuide.Plan p = SkipGuide.plan(guideLook());
      ui.post(() -> to.got(p, null));
    }, e -> to.got(null, e));
  }

  private SkipGuide.State guideLook() throws IOException {
    return SkipGuide.read(guest.run(SkipGuide.look(), 60_000).outText());
  }

  /** 用户看过说明、点了确定。做以前重新问一遍：和说明里写的不一样了就不做 */
  void guideGo(VmConfig c, SkipGuide.Plan said) {
    guideRun(c, () -> {
      SkipGuide.State s = guideLook();
      SkipGuide.Plan p = SkipGuide.plan(s);
      if (p.why != null || p.back != said.back || !p.off.equals(said.off) || !p.desk.equals(said.desk)) throw new IOException(p.why != null ? p.why : "它变了样子，再点一次看看");
      GuestShell.Res r = guest.run(p.back ? SkipGuide.back(s) : SkipGuide.skip(s, p), 120_000);
      if (r.rc != 0) throw new IOException(r.errText().isEmpty() ? "代码 " + r.rc : r.errText());
      note(SkipGuide.TITLE + "：" + (p.back ? "放回去了，引导重新启用" : "停了 " + (p.guide.isEmpty() ? "（没有要停的）" : p.guide + " 的 " + p.off.size() + " 个界面") + "，桌面用 " + p.desk));
      String end = p.back ? "引导放回去了" : "已经跳过";
      if (!p.back) {
        try {
          Thread.sleep(3000);
        } catch (InterruptedException ignored) {
        }
        SkipGuide.State now = guideLook();
        if (!SkipGuide.desks(now).contains(now.now.substring(0, Math.max(0, now.now.indexOf('/'))))) end = "引导停了，桌面还没有出来。按一下主屏幕键试试";
      }
      toast(end);
      changed();
    }, e -> toast((said.back ? "没放回去：" : "没跳过：") + e));
  }

  private interface GuideWork {
    void run() throws IOException;
  }

  private void guideRun(VmConfig c, GuideWork w, java.util.function.Consumer<String> bad) {
    String no = guideCannot(c);
    if (no != null) {
      bad.accept(no);
      return;
    }
    guideBusy = true;
    new Thread(() -> {
      try {
        w.run();
      } catch (IOException e) {
        note(SkipGuide.TITLE + "：没做成（" + e.getMessage() + "）");
        ui.post(() -> bad.accept(e.getMessage()));
      } finally {
        guideBusy = false;
      }
    }, "skip-guide").start();
  }

  /** 在虚拟机里打开管理器 */
  public void openManager() {
    String p = ksuManager, busy = guestBusy();
    if (p == null || busy != null) {
      toast(p == null ? "虚拟机里还没装管理器" : busy);
      return;
    }
    new Thread(() -> {
      try {
        GuestShell.Res r = guest.run(launchScript(p), 60_000);
        if (r.rc != 0) toast("管理器没打开：" + (r.errText().isEmpty() ? "代码 " + r.rc : r.errText()));
      } catch (IOException e) {
        toast("管理器没打开：" + e.getMessage());
      }
    }, "open-manager").start();
  }

  /**
   * 打开一个应用的脚本。以前用 monkey：它是 app_process 起的 Java 程序，控制台环境里多半起不来，输出又丢掉了看不出来。
   * cmd / am 直接找系统服务，不用起 Java。resolve-activity 有时给的是「选哪个应用打开」那个窗口，所以要核对包名，不对就在全部入口里挑。
   */
  static String launchScript(String pkg) {
    return GuestShell.raw("p=" + GuestShell.sq(pkg) + "\n"
        + "c=$(cmd package resolve-activity --brief \"$p\" 2>/dev/null | tail -n 1)\n"
        + "case \"$c\" in \"$p\"/*) ;; *) c=$(cmd package query-activities --brief \"$p\" 2>/dev/null | sed 's/^ *//' | grep -m1 \"^$p/\");; esac\n"
        + "[ -n \"$c\" ] || { echo 它没有能打开的界面，或者已经卸载了 >&2; exit 2; }\n"
        + "o=$(am start -n \"$c\" 2>&1); r=$?\n"
        + "case \"$o\" in *Error*|*Exception*) r=3;; esac\n"
        + "[ $r = 0 ] || printf '%s\\n' \"$o\" | grep -E 'Error|Exception' | head -n 1 | cut -c1-200 >&2\n"
        + "exit $r");
  }

  /** 剪贴板同步的开关：马上生效（虚拟机开好了的话），也记进这台的设置 */
  public void setClipSync(VmConfig c, boolean on) {
    c.clipSync = on;
    c.save();
    if (isRunning(c) && booted()) {
      if (on) clip.start();
      else clip.stop();
    }
    changed();
  }

  /** 防截屏和录屏：马上生效。窗口上的标志由界面按 {@link #hideFromCapture} 打上、去掉 */
  public void setNoCapture(VmConfig c, boolean on) {
    c.noCapture = on;
    c.save();
    VmConfig now = current;
    if (now != null && now != c && now.id.equals(c.id)) now.noCapture = on;
    changed();
  }

  /** 虚拟机要振时手机跟不跟着振，马上生效 */
  public void setVibrate(VmConfig c, boolean on) {
    c.vibrate = on;
    c.save();
    VmConfig now = current;
    if (now != null && now.id.equals(c.id)) {
      now.vibrate = on;
      vib.allow(on);
    }
    changed();
  }

  /**
   * 「试震动」：先从虚拟机里发一次，看它走到哪里；登记了厂商触感的再发一下点按，看走不走厂商那条路；最后不经过虚拟机从手机发一次。
   * 结果是给人看的几句话。别在界面线程调
   */
  String tryVibrate() {
    int heard = vib.heard(), sent = vib.sent();
    vib.trying(15_000);  // 这时看的是测试页，画面没开着
    String said, no = null;
    try {
      // -f：不看虚拟机里的勿扰、触感开关，断在哪一段才分得清。安卓 12 起换了名字
      GuestShell.Res r = guest.run("if cmd -l | grep -q vibrator_manager; then cmd vibrator_manager synced -f oneshot 300; else cmd vibrator vibrate -f 300; fi", 10_000);
      if (r.rc != 0) no = "虚拟机里的系统没收下（" + (r.errText().isEmpty() ? "退出码 " + r.rc : r.errText().split("\n")[0]) + "）";
    } catch (IOException e) {
      no = "没能让虚拟机去振（" + e.getMessage() + "）";
    }
    for (int i = 0; no == null && vib.heard() == heard && i < 15; i++) SystemClock.sleep(100);
    SystemClock.sleep(100);
    String broken = vib.broken();
    if (no != null) said = no;
    else if (vib.heard() == heard) said = "虚拟机里的系统收下了，但" + (broken != null ? "没有传到 App。" + broken : !vib.linked() ? "它的振动服务没连上 App" : "没有传到 App");
    else if (vib.sent() == sent) said = "传到 App 了，没叫手机振：" + vib.lastDrop();
    else said = "传到 App 了，已经叫手机振";
    SystemClock.sleep(900);
    String more = "";
    if (vib.makerOn()) {  // 点按：系统会把它换成厂商自己的 0 号触感，和开关、选择器走一条路
      int before = vib.heardOf(VibHub.MAKER), all = vib.heard();
      try {
        guest.run("cmd vibrator_manager synced -f prebaked 0", 10_000);
        for (int i = 0; vib.heard() == all && i < 10; i++) SystemClock.sleep(100);
        more = "再一下，厂商自己的触感：" + (vib.heardOf(VibHub.MAKER) > before ? "传到了" : vib.heard() > all ? "系统用了安卓标准的，没走厂商那条路" : "没有传到 App") + "。\n";
      } catch (IOException e) {
        more = "再一下，厂商自己的触感：没能让虚拟机去振（" + e.getMessage() + "）。\n";
      }
      SystemClock.sleep(500);
    }
    if (vib.filesOn()) more += tryFiles();
    vib.trying(0);
    String[] phone = {"手机没答"};
    java.util.concurrent.CountDownLatch l = new java.util.concurrent.CountDownLatch(1);
    vib.phone(300, why -> {
      phone[0] = why == null ? "已经叫手机振" : why;
      l.countDown();
    });
    try {
      l.await(3, java.util.concurrent.TimeUnit.SECONDS);
    } catch (InterruptedException ignored) {
    }
    String off = guestQuiet(), muted = vib.muted();
    return "第一下，从虚拟手机里发的：" + said + "。\n" + more + "最后一下，直接从手机发的：" + phone[0] + "。\n\n"
        + (off.isEmpty() ? "" : "虚拟手机里：" + off + "。\n") + (muted.isEmpty() ? "" : "手机这边：" + muted + "。\n")
        + "都写着「已经叫手机振」，却一下也没感觉到：看看手机的振动开关、振动强度。只感觉到最后一下：把诊断摘要发给开发者。";
  }

  /** 「试震动」里再加一下：厂商自己读波形文件的，像系统那样打开一次 */
  private String tryFiles() {
    int before = vib.tried(), sent = vib.sent();
    String no = null;
    try {
      GuestShell.Res r = guest.run(com.xycs.vmbench.rom.HapFiles.tryScript(), 10_000);
      if (r.rc != 0) no = r.errText().isEmpty() ? "退出码 " + r.rc : r.errText().split("\n")[0];
    } catch (IOException e) {
      no = e.getMessage();
    }
    for (int i = 0; no == null && vib.tried() == before && i < 10; i++) SystemClock.sleep(100);
    SystemClock.sleep(100);
    VmConfig c = current;
    SystemImport s = c == null ? null : store.gsiOf(c);
    if (s != null && romLogs && !romOplus) MakerBuzz.learn(s.dir, guest::run, this::note);
    return "再一下，厂商自己读波形文件的触感：" + (no != null ? "没试成（" + no + "）" : vib.tried() == before ? "没有传到 App" : vib.sent() > sent ? "传到了，已经叫手机振" : "传到了，没叫手机振" + (vib.lastDrop().isEmpty() ? "" : "：" + vib.lastDrop()))
        + "；这次开机系统自己打开过 " + vib.opened() + " 次。\n";
  }

  /** 虚拟手机自己的几个开关里关着的。上面那几下不看它们，平常用的时候看 */
  private String guestQuiet() {
    String[] v;
    try {
      v = guest.run("for k in vibrate_on haptic_feedback_enabled vibrate_when_ringing; do echo \"=$(settings get system $k)\"; done", 10_000).outText().trim().split("\\s+");
    } catch (IOException e) {
      return "";
    }
    List<String> l = new ArrayList<>();
    if (v.length > 0 && v[0].equals("=0")) l.add("振动的总开关关着");
    if (v.length > 1 && v[1].equals("=0")) l.add("触感反馈关着，点按、打字不振");
    if (vib.makerOn() && v.length > 2 && v[2].equals("=0")) l.add("「响铃时振动」关着，响铃模式下来电和通知不振");
    return String.join("；", l);
  }

  /** 现在开着的这台选了防截屏：画面、缩略图、日志都在同一个窗口里，所以整个 App 一起挡 */
  public boolean hideFromCapture() {
    VmConfig c = current;
    return vm != null && c != null && c.noCapture;
  }

  /** 传感器给不给。没开着、或者开机时就带着的马上生效；开机时没带的要重开虚拟机（驱动只在开机时问一次有哪些） */
  public void setSensors(VmConfig c, boolean on) {
    c.sensors = on ? DevHub.REAL : DevHub.OFF;
    if (on) extras.forget(c, MakerExtras.SENSORS);
    c.save();
    if (isRunning(c)) dev.apply();
    changed();
  }

  /** 相机给什么。开机时就有相机的马上换；开机时没有的要重开虚拟机（驱动只在开机时问一次有哪些） */
  public void setCamera(VmConfig c, String how) {
    c.camera = how;
    if (!CamHub.OFF.equals(how)) extras.forget(c, MakerExtras.CAMERA);
    c.save();
    if (isRunning(c)) cam.apply();
    changed();
  }

  /** 相机用图片代替：u = null 是测试画面。done 在主线程里收到没成的原因，null = 好了 */
  public void setPicture(VmConfig c, android.net.Uri u, GuestRotation.Done done) {
    Thread t = new Thread(() -> {
      String why = null;
      try {
        if (u != null) CamPicture.save(ctx, u, c.dir);
        else if (CamPicture.file(c.dir).exists() && !CamPicture.file(c.dir).delete()) why = "原来的图片删不掉";
      } catch (IOException e) {
        why = e.getMessage();
      }
      final String w = why;
      ui.post(() -> {
        if (w == null) setCamera(c, CamHub.PICTURE);
        done.on(w);
      });
    }, "vm-picture");
    t.setDaemon(true);
    t.start();
  }

  /** 这台现在的相机和选的对不上，要重启：打开了但开机时没带，或者关了但虚拟机里还有（画面是黑的） */
  boolean cameraStale(VmConfig c) {
    return isRunning(c) && CamHub.works(guestApi) && CamHub.OFF.equals(c.camera) != (cam.lens == 0) && (cam.lens != 0 || restartBrings(c, MakerExtras.CAMERA));
  }

  /** 开着的这台重启就会带上。厂商系统放下了的、不是同址模式的不会 */
  private boolean restartBrings(VmConfig c, int bit) {
    return !romLogs || extras.allowed(c, bit) && !needsFast(c);
  }

  /** v185 以前厂商系统不给传感器、相机，界面写着关，存着的选择却可能是早先打开的：第一次打开新版时都关掉，要用户自己再开 */
  private void makerAskAgain() {
    String done = "makerAsks";
    if (store.prefs().getBoolean(done, false)) return;
    for (VmConfig v : store.list()) {
      if (!store.isMaker(v) || CamHub.OFF.equals(v.camera) && DevHub.OFF.equals(v.sensors)) continue;
      v.camera = CamHub.OFF;
      v.sensors = DevHub.OFF;
      v.save();
    }
    store.prefs().edit().putBoolean(done, true).apply();
  }

  /** 厂商系统的传感器、相机只在同址模式里有，现在选的不是 */
  boolean needsFast(VmConfig c) {
    return store.isMaker(c) && (!wantsCohostAll() || recoverySafe(c));
  }

  /** 启动参数太长，这次开机没放进去的 */
  private volatile List<String> leftOut = java.util.Collections.emptyList();

  boolean leftOut(String key) {
    for (String a : leftOut) if (a.startsWith(key + "=")) return true;
    return false;
  }

  /** 这台打开了传感器，但这次开机时没带上 */
  boolean sensorsStale(VmConfig c) {
    return isRunning(c) && DevHub.REAL.equals(c.sensors) && dev.mask == 0 && restartBrings(c, MakerExtras.SENSORS);
  }

  /** 定位给什么，马上生效；lat、lng 只有指定位置用 */
  public void setLocation(VmConfig c, String how, double lat, double lng) {
    if (DevHub.FIXED.equals(how)) {
      c.lat = lat;
      c.lng = lng;
    }
    if (DevHub.FUZZY.equals(how) && c.fuzzSeed == 0) c.fuzzSeed = new java.security.SecureRandom().nextInt() | 1;
    c.location = how;
    c.save();
    if (isRunning(c)) dev.apply();
    VmService.update(ctx);  // 前台服务要不要带「定位」这一类
    changed();
  }

  /** 现在开着的这台要用手机的定位（前台服务要带上这一类，切到后台才接着有） */
  boolean wantsLocation() {
    VmConfig c = current;
    return vm != null && c != null && DevHub.canLocate(guestApi) && (DevHub.REAL.equals(c.location) || DevHub.FUZZY.equals(c.location))
        && PhoneDevices.allowed(ctx) != DevHub.NONE;
  }

  /**
   * 有了加速度计，安卓的「自动旋转」会一直用着它（费电），还会自己把画面转横，手机这边就歪了。
   * 每台第一次带着传感器开机时关掉它，记号留在虚拟机里：用户以后自己再打开，不会又被关掉。
   */
  static final String KEEP_PORTRAIT = "[ \"$(settings get global vmbench_rotation_set)\" = 1 ] && exit 0\n"
      + "settings put system accelerometer_rotation 0 && settings put global vmbench_rotation_set 1";

  /**
   * 一加的系统登记了厂商的触感（rom.h 的 rom_waves_on）以后，响铃模式下来电、通知振不振只看这个设置（VibrationSettingsExtImpl
   * .shouldVibrateForRingerModeLocked），出厂是关着的；没登记时它不管。每台第一次登记后打开一次，记号留在虚拟机里：用户以后自己关掉，不会又被打开。
   */
  static final String RING_BUZZ = "[ \"$(timeout 5 settings get global vmbench_ringvib_set)\" = 1 ] && exit 0\n"
      + "timeout 5 settings put system vibrate_when_ringing 1 && timeout 5 settings put global vmbench_ringvib_set 1";

  /** 开发者选项「厂商系统减负」：{@link RomSlot#plan} 的 lean，加上到桌面后的 {@link #MAKER_BLUR}。下次开机生效 */
  static final String LEAN_PREF = "romLean", LEAN_TITLE = "厂商系统减负";

  /** 开发者选项，默认关：{@link RomSlot#plan(boolean, boolean)} 的 few */
  static final String QUEUES_PREF = "romFewQueues", QUEUES_TITLE = "厂商系统：同时收广播的应用减半";

  boolean lean() {
    return store.prefs().getBoolean(LEAN_PREF, true);
  }

  /**
   * 只给一加、OPPO、realme 的系统：桌面启动时看这个设置决定连不连模糊服务，不看动画等级，所以两处都要改；桌面这时已经起来了，从下一次开机起才算数。
   * 只看属性实际是多少（用户可以用 vm.prop 盖掉）：是 4 就关，不是就写回 1，不过只写回自己关掉的。记号里是上次写的数，
   * 所以每换一次只写一次，用户以后自己改的不会又被改掉。
   */
  static final String MAKER_BLUR = "v=1; [ \"$(getprop persist.sys.oplus.anim_level)\" = 4 ] && v=0\n"
      + "w=$(timeout 5 settings get global vmbench_blur_set) || exit 1\n"
      + "[ \"$w\" = $v ] && exit 0\n[ $v = 1 ] && [ \"$w\" != 0 ] && exit 0\n"
      + "timeout 5 settings put system system_material_blur_enable $v && timeout 5 settings put global vmbench_blur_set $v";

  /** 厂商自己读波形文件的触感：看系统日志里有没有还不认识的名字 */
  private void learnBuzz(Process p) {
    VmConfig c = current;
    SystemImport s = c == null ? null : store.gsiOf(c);
    if (vm != p || p == null || stopping || s == null) return;
    Thread t = new Thread(() -> MakerBuzz.learn(s.dir, guest::run, this::note), "maker-buzz");
    t.setDaemon(true);
    t.start();
  }

  /** 到桌面以后在后台跑一段改设置的脚本。没做成就记一行，下次开机再试 */
  private void onceBooted(String sorry, String script) {
    Thread t = new Thread(() -> {
      try {
        int rc = guest.run(script, 20000).rc;
        if (rc != 0) note(sorry + "：退出码 " + rc);
      } catch (IOException e) {
        note(sorry + "：" + e.getMessage());
      }
    }, "vm-settings");
    t.setDaemon(true);
    t.start();
  }

  /** 刚开机少留空进程（{@link BootTrim}）。不带的那次只看有没有上次留下的，有就删掉 */
  private void trimBooted(Process p, boolean on) {
    if (on) {
      trimRun(p, true);
      ui.postDelayed(() -> trimRun(p, false), BootTrim.MS);  // 到点就还原，不等手停
    } else {
      trimRun(p, false);
    }
  }

  private void trimRun(Process p, boolean on) {
    if (vm != p || p == null || stopping) return;
    Thread t = new Thread(() -> {
      String say;
      try {
        GuestShell.Res r = auto(BootTrim.TITLE, on ? BootTrim.on() : BootTrim.off(), 20_000, false);
        String out = new String(r.out, StandardCharsets.UTF_8).trim().replace('\n', ' ');
        if (r.rc == 0 && !on && out.isEmpty()) return;  // 没有要删的
        say = (r.rc != 0 ? "没做成，退出码 " + r.rc + " " : on ? "写好了 " : "还原了 ") + LogDigest.cut(out, 200);
      } catch (IOException e) {
        say = "没做成：" + e.getMessage();
      }
      if (vm == p) logOnly(BootTrim.TITLE + "：" + say);
    }, "boot-trim");
    t.setDaemon(true);
    t.start();
  }

  // ---- 手机信息（Identity） ----

  /** 这次开机用的那一份，开着时改的不算；null = 老虚拟机，没动过 */
  private volatile Identity bootId;
  private volatile String bootIdVm;
  private volatile boolean bootIdMaker, bootIdModem;
  /** vinit 说的：整份没用上的原因（没有问题是 null）；android_id 换了没有；指纹核对不上，品牌和代号没改 */
  private volatile String idRefused;
  private volatile boolean idReset, idDropped;
  /** 虚拟基带开着，这次故意没带（自动恢复去掉了，或者是测试开的机）；设备名看着像用户在虚拟机里自己起的，没跟着型号换 */
  private volatile boolean idNoModem, idNameKept;
  /** 开机后核对：没改成的、没法知道的；还没核对过是 null */
  private volatile Set<Identity.Field> idBad, idUnknown;

  /** 每次起内核之前：定下这次用哪一份，返回 /id/props 的内容（没有手机信息是 null），虚拟基带也在这里开关 */
  private String identPrepare(VmConfig c, Identity id, boolean maker, boolean gfx, BootDoctor d) {
    bootId = id;
    bootIdVm = c.id;
    bootIdMaker = maker;
    idRefused = null;
    idReset = idDropped = idNameKept = false;
    idBad = idUnknown = null;
    boolean want = id != null && id.modem && gfx && Identity.canModem(maker, guestApi);
    idNoModem = want && (!everyday(d, false) || d.off.contains(BootDoctor.Remedy.MODEM));
    want &= !idNoModem;
    bootIdModem = VmGfx.setModem(want ? id.get(Identity.Field.IMEI) : null) && want;
    if (want && !bootIdModem) note("注意：渲染器没有虚拟基带，这次没有 IMEI");
    return id == null ? null : id.props(maker, identTyped(), bootIdModem);
  }

  /** 手机信息这次不写的属性：用户自己在附加内核参数里写了的，和别家的厂商系统不认的那一条 */
  private Set<String> identTyped() {
    return identTyped(bootExtra, bootIdMaker && !romOplus);
  }

  static Set<String> identTyped(String extra, boolean otherMaker) {
    Set<String> s = new java.util.HashSet<>(Identity.typedProps(Arrays.asList(extra.split("\\s+"))));
    if (otherMaker) s.add(Identity.OPLUS_MARKET);
    return s;
  }

  /** vinit 的「id …」「modem …」，格式见 android/vinit/id.h */
  private void identLine(String line) {
    if (bootId == null) return;
    if (line.contains("vinit: id skipped")) idRefused = "这次没用上：虚拟机开机时不认这份手机信息";
    else if (line.contains("vinit: id warn") && line.contains(" file=/system/build.prop")) idRefused = "这个系统的型号、品牌改不了，序列号改好了";
    else if (line.contains("vinit: id ssaid reset")) idReset = true;
    else if (line.contains("vinit: modem skipped")) bootIdModem = false;
    if (line.contains("vinit: id ") && line.contains(" fpr=dropped")) idDropped = true;
  }

  /** 到桌面以后：android_id 换好了就清掉标记；late 毫秒以后写设备名，再核对一遍都改成了没有（开着虚拟基带的要等它答 IMEI） */
  private void identBooted(VmConfig c, long late) {
    Identity id = bootId, now = c.ident;
    if (id == null || now == null) return;
    // 开着时又点了「换一套」的，要等下次开机再换一次
    if (idReset && id.resetIds && now.get(Identity.Field.SERIAL).equals(id.get(Identity.Field.SERIAL))) {
      now.resetIds = false;
      c.save();
    }
    Process p = vm;
    Thread t = new Thread(() -> {
      try {
        String s = id.nameScript();
        if (s != null) {
          GuestShell.Res r = guest.run(s, 30_000);
          String o = r.outText();
          if (r.rc != 0) note("设备名没写进去：退出码 " + r.rc);
          idNameKept = vm == p && r.rc == 0 && o.trim().equals("kept");
          Identity to = c.ident;  // 界面上改一次就换一份新的
          if (r.rc == 0 && to != null && o.startsWith("name=") && !o.substring(5).equals(to.nameDone)) {
            to.nameDone = o.substring(5);
            c.save();
          }
        }
        String say = identCheck(null);
        if (vm == p && say != null) note("手机信息：" + say);
      } catch (IOException e) {
        note("手机信息没核对成：" + e.getMessage());
      }
      changed();
    }, "vm-settings");
    t.setDaemon(true);
    afterDesk(late, p, t::start);
  }

  /** 问虚拟机每一项是不是要的那个；返回一句话（不带值），没有手机信息是 null */
  private String identCheck(GuestShell.Tick tick) throws IOException {
    Identity id = bootId;
    if (id == null) return null;
    String script = id.checkScript(bootIdMaker, identTyped(), bootIdModem, netProc != null);
    GuestShell.Res r;
    try (GuestShell.Task t = guest.open()) {
      r = t.exec(script, 120_000, tick);
    }
    if (r.rc != 0) throw new IOException("退出码 " + r.rc);
    Set<Identity.Field> bad = java.util.EnumSet.noneOf(Identity.Field.class), unk = java.util.EnumSet.noneOf(Identity.Field.class);
    for (String l : r.outText().split("\n")) {
      Identity.Field f = l.length() > 4 ? Identity.Field.of(l.substring(4).trim()) : null;
      if (f != null) (l.startsWith("bad=") ? bad : unk).add(f);
    }
    if (id.modem && !bootIdModem && !idNoModem && Identity.canModem(bootIdMaker, guestApi)) bad.add(Identity.Field.IMEI);
    if (bootId != id) return null;  // 又重启了
    idBad = bad;
    idUnknown = unk;
    return identSay();
  }

  private static final String NO_MODEM = "这次开机没带虚拟基带（自动恢复，或者是测试开的机），所以没有 IMEI", NAME_KEPT = "设备名还是虚拟机里原来的那个，没有跟着型号换。想换，在「设备名」里写一个。";

  private String identSay() {
    Set<Identity.Field> bad = idBad, unk = idUnknown;
    if (bad == null || unk == null) return idRefused;
    String tail = idNoModem ? "。" + NO_MODEM : "";
    if (bad.isEmpty()) return (unk.isEmpty() ? "都改成了" : "没核对到：" + titles(unk)) + tail;
    return "这几项没改成：" + titles(bad) + tail + (idRefused != null ? "。" + idRefused : idDropped ? "。系统原来的指纹核对不上，品牌和代号就没有改" : "");
  }

  private static String titles(Set<Identity.Field> l) {
    StringBuilder b = new StringBuilder();
    for (Identity.Field f : l) b.append(b.length() > 0 ? "、" : "").append(f.title);
    return b.toString();
  }

  /** 正开着的这台有哪几项没改成、设备名为什么没换，给「手机信息」页；都好、还没核对、没开着是 null */
  String identTrouble(VmConfig c) {
    if (!isRunning(c) || !c.id.equals(bootIdVm) || bootId == null) return null;
    Set<Identity.Field> bad = idBad;
    String say = bad == null ? idRefused : bad.isEmpty() ? null : identSay();
    if (say == null && idNoModem) say = NO_MODEM + "。";
    if (!idNameKept || c.ident == null || !c.ident.get(Identity.Field.NAME).isEmpty()) return say;
    return say == null ? NAME_KEPT : say + "\n" + NAME_KEPT;
  }

  /** 开着时改了手机信息：要重启才生效 */
  boolean identStale(VmConfig c) {
    return isRunning(c) && c.id.equals(bootIdVm) && (!Identity.sameBoot(bootId, c.ident, c.id) || c.ident != null && c.ident.resetIds && (bootId == null || !bootId.resetIds));
  }

  /** 开着时改的手机信息不要了：还是这次开机用的那份 */
  void identUndo(VmConfig c) {
    if (!identStale(c)) return;
    Identity to = bootId == null ? null : bootId.copy(), now = c.ident;
    if (to != null) {
      if (now != null) to.nameDone = now.nameDone;
      if (idReset) to.resetIds = false;  // 这次开机已经换过了
    }
    c.ident = to;
    c.save();
    changed();
  }

  /** 自检的一项：{状态, 说明} */
  private Object[] identTest(GuestShell.Tick tick) throws IOException {
    String s = identCheck(tick);
    if (s == null) return new Object[] {SelfCheck.SKIP, "这台没有改过手机信息"};
    return new Object[] {idBad.isEmpty() ? idUnknown.isEmpty() && !idNoModem ? SelfCheck.OK : SelfCheck.WARN : SelfCheck.FAIL, s};
  }

  private void checkKsu(String line) {
    String l = line.trim();
    if (l.contains("$(echo")) return;
    if (l.contains(KSU_FLASHED)) {
      ksuFlashed = true;
    } else if (l.contains(KSU_MARK)) {
      if (ksuFlashed && ksuRebootAfter) {
        ksuDone("KSU：init_boot 已刷入，正在重启虚拟机");
        VmConfig c = current;
        if (c != null) {
          recoveryRamdisk(c);
          String fam = BootLoader.patchedFamily(c.dir);
          c.root = fam != null ? fam : VmConfig.ROOT_NONE;
          c.save();
        }
        send("su 0 reboot");
      } else if (ksuRebootAfter) {
        ksuDone("KSU：没刷成，看日志里的输出");
      } else {
        ksuDone("KSU：完成，看日志里的输出");
      }
    }
  }

  private void ksuDone(String msg) {
    ksuBusy = false;
    ksuFlashed = false;
    post(msg);
    writeLog(msg);
    toast(msg);
    changed();
  }

  // ---- 测速（M0 基准）：同一个程序 libvmperf.so 先在手机上跑，再放进虚拟机跑，对比每项的倍数 ----

  private static final String PERF_MARK = "==测速结束==";
  /** 虚拟机里那一半的脚本：空着的一段、测速、加速开关对照、应用冷启动（v146） */
  private static final String PERF_ASSET = "m0perf.sh";
  private static final String[][] PERF_NAMES = {
    {"cpu_loop", "纯计算"},
    {"memcpy", "内存拷贝"},
    {"syscall", "系统调用"},
    {"syscall_p1", "  新自旋策略"},
    {"clock_gettime", "读时钟"},
    {"clock_gettime_p1", "  新自旋策略"},
    {"page_fault", "缺页（每页）"},
    {"mmap_munmap", "映射+解除映射"},
    {"mmap_munmap_p1", "  新自旋策略"},
    {"pipe_pingpong", "进程间往返"},
    {"pipe_pingpong_p1", "  新自旋策略"},
    {"fork_exit_wait", "创建进程"},
    {"thread_create_join", "创建线程"},
    {"fork_exec_wait", "启动程序"},
    // v120 新增（M0 基准补全）：getpid、稀疏首触、futex 往返、定时器迟到（帧时间抖动的代理）、迟到帧数、帧间隔 σ；P99 是「一批 N 次的平均」的第 99 百分位
    {"syscall_p99", "  系统调用 P99"},
    {"getpid", "getpid"},
    {"getpid_p99", "  getpid P99"},
    {"page_fault_sparse", "稀疏首触（每页）"},
    {"futex_pingpong", "futex 往返"},
    {"futex_pingpong_p99", "  futex 往返 P99"},
    {"fork_exec_wait_p99", "  启动程序 P99"},
    {"sleep_jitter_p50", "定时器迟到 P50"},
    {"sleep_jitter_p99", "定时器迟到 P99"},
    {"frame_miss", "迟到>4ms 帧数"},
    {"frame_sigma", "帧间隔 σ"},
    {"file_write_fsync", "写文件+落盘"},
    {"file_read_cached", "读文件（缓存）"},
  };
  private volatile int perfSeq;
  private final Map<String, String[]> perfVm = new LinkedHashMap<>();
  private final StringBuilder perfStats = new StringBuilder();
  private Map<String, String[]> perfHost = new LinkedHashMap<>();
  public volatile String perfTable;

  /** boot_completed 之后要等这么久再测：前一分钟系统自己在忙（诊断、dexopt），CPU 被抢，数字偏慢 */
  private static final int PERF_SETTLE_SEC = 60;
  private volatile PerfCompare.Rec perfRec;
  /** 「M0 基准（仅手机）」在跑：和虚拟机进程的生死无关，虚拟机退出时不能顺手放开 perfBusy */
  private volatile boolean perfHostRunning;
  /** 虚拟机里的测速输出读到了 PERF-DONE（没读到 = 被截断 / 超时，不拿它盖掉同模式里更完整的记录） */
  private volatile boolean perfVmDone;

  private int perfWaitSec() {
    long t = bootDoneAt;
    if (t == 0) return PERF_SETTLE_SEC;
    return (int) Math.max(0, PERF_SETTLE_SEC - (SystemClock.elapsedRealtime() - t) / 1000);
  }

  /** 远程实验室（labapp）用的只读包装：距离「开机后静置够了」还要等几秒。 */
  public int perfWaitRemainingSec() {
    return perfWaitSec();
  }

  /** 远程实验室（labapp）用的只读包装：最近一次开机的内核命令行标签（seccomp / cohost=…）。 */
  public String bootTag() {
    return bootTag;
  }

  /**
   * 远程实验室（labapp）用的只读包装：两种模式对比计划是否还在进行（未过期）。
   * 不能直接问 activePlan()：它遇到过期计划会当场 abortPlan（改回运行模式），查询不该有这个副作用。
   */
  public boolean perfPlanActive() {
    PerfCompare.Plan pl = loadPlan();
    return pl != null && !pl.expired(System.currentTimeMillis());
  }

  /**
   * 平常开机：不是自己试、实验室、测速对比，也不是自检。还在试的功能和跟着手机走的几样只在这时带。原版和厂商系统都用它；
   * 别拿 {@link BootDoctor#noRetry} 代替，那个对厂商系统一直是真的。
   */
  private boolean everyday(BootDoctor d, boolean selftest) {
    return !selftest && !trialBoot && !d.measured;
  }

  /** 自动恢复没去掉什么。厂商系统只把直通换成兼容图形的不算：以前一直这么开，不能因为试过直通，就一直不带跟着手机刷新、应用优先用核 */
  private static boolean asUsual(java.util.Set<BootDoctor.Remedy> off, boolean maker) {
    for (BootDoctor.Remedy r : off) if (!maker || !BootDoctor.gfx(r)) return false;
    return true;
  }

  /** 两种模式对比的第二次开机：要测的就是那种模式，自动恢复不插手 */
  private boolean comparing() {
    PerfCompare.Plan pl = loadPlan();
    return pl != null && pl.step == 2 && !pl.expired(System.currentTimeMillis());
  }

  /** 开始测速；没开始（没开完机、有别的活、刚开完机）返回 false，已经弹过提示 */
  public boolean perfRun() {
    if (!booted()) {
      toast("等安卓启动完成再测");
      return false;
    }
    if (perfBusy || ksuBusy || importing || sceneBusy || smoothBusy || checkBusy || rom.busy()) {
      toast(rom.busy() ? romInTheWay() + "，等它做完" : "有别的操作在进行，等它结束");
      return false;
    }
    if (rebootReqAt != 0 && SystemClock.elapsedRealtime() - rebootReqAt < 90000) {  // 超过 90 秒还没重启就不拦了
      toast("虚拟机正在重启，等它开完机再测");
      return false;
    }
    int wait = perfWaitSec();
    if (wait > 0) {
      toast("刚开完机，等 " + wait + " 秒再测，免得和系统启动抢 CPU");
      return false;
    }
    VmConfig cfg = current;
    PerfCompare.Rec rec = new PerfCompare.Rec();
    rec.app = version();
    rec.mode = bootTag;
    rec.cpus = cfg != null ? Math.max(1, Math.min(cfg.cpus, VmStore.KERNEL_MAX_CPUS)) : 0;
    rec.memMb = cfg != null ? (int) store.memMb(cfg) : 0;
    rec.idle = cpuPct;
    rec.settle = (int) ((SystemClock.elapsedRealtime() - bootDoneAt) / 1000);
    try {
      android.os.PowerManager pm = ctx.getSystemService(android.os.PowerManager.class);
      if (pm != null) {
        rec.powerSave = pm.isPowerSaveMode();
        if (Build.VERSION.SDK_INT >= 29) rec.thermal = pm.getCurrentThermalStatus();
      }
    } catch (Exception ignored) {
    }
    perfRec = rec;
    perfBusy = true;
    perfVmDone = false;
    perfVm.clear();
    perfStats.setLength(0);
    changed();
    post("测速（" + PerfCompare.modeName(bootTag) + "）：先在手机上跑，再在虚拟机里跑同一个程序，最后开三次系统设置，一共约一分半，这期间别操作、别锁屏");
    new Thread(() -> {
      File bin = new File(ctx.getApplicationInfo().nativeLibraryDir, "libvmperf.so");
      Map<String, String[]> host = new LinkedHashMap<>();
      try {
        Process p = new ProcessBuilder(bin.getPath(), ctx.getCacheDir().getPath()).redirectErrorStream(true).start();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
          String line;
          while ((line = r.readLine()) != null) {
            writeLog("手机：" + line);
            parsePerf(line, host);
            PerfCompare.parseLine(rec, line, true);
          }
        }
        p.waitFor();
        File dst = new File(shareDir(), "vmperf");
        try (InputStream in = new java.io.FileInputStream(bin); OutputStream os = new FileOutputStream(dst)) {
          byte[] buf = new byte[1 << 16];
          int n;
          while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
        }
        dst.setReadable(true, false);
        dst.setExecutable(true, false);
        File sh = new File(shareDir(), PERF_ASSET);
        BootLoader.copyAsset(ctx, PERF_ASSET, sh);
        sh.setReadable(true, false);
      } catch (Exception e) {
        perfBusy = false;
        post("测速：手机上跑不起来（" + e.getMessage() + "）");
        abortPlan("测速：两种模式对比取消");
        changed();
        return;
      }
      perfHost = host;
      post("测速：手机上跑完，开始在虚拟机里跑");
      send("su 0 sh -c '" + MOUNT_SHARE + "sh /mnt/vmshare/" + PERF_ASSET + "'; echo ==测速$(echo 结束)==");
      int seq = ++perfSeq;
      ui.postDelayed(() -> {
        if (perfBusy && perfSeq == seq) {
          perfBusy = false;
          post("测速：" + (activePlan() != null ? 5 : 4) + " 分钟没等到虚拟机的结果，看日志");
          abortPlan("测速：两种模式对比取消");
          changed();
        }
      }, activePlan() != null ? 300000 : 240000);
    }, "perf").start();
    return true;
  }

  /**
   * M0 基准（仅手机）：不用开虚拟机，只在手机上跑 libvmperf.so（约 25 秒），结果存成「手机基线」（记录槽 host，prefs 键 perf.host，日志 perf-host.txt）。
   * 之后「M0 基准」在虚拟机里测完，摘要里的 ==M0 对比== 就能给出 虚拟机/手机 的倍数；没测虚拟机时摘要里只有手机一列。和 perfRun 互斥（perfBusy）。
   */
  public boolean perfHostRun() {
    if (jobInTheWay()) return false;
    if (cohostBusy || perfBusy || ksuBusy || importing || sceneBusy || smoothBusy || checkBusy) {
      toast("有别的操作在进行，等它结束");
      return false;
    }
    if (running() || busy) {  // 虚拟机开着时手机核被它占着，基线会偏慢、倍数偏小
      toast("先把虚拟机关机再测手机基线，免得被虚拟机抢 CPU");
      return false;
    }
    PerfCompare.Rec rec = new PerfCompare.Rec();
    rec.app = version();
    rec.mode = "host";
    rec.cpus = Math.max(1, Runtime.getRuntime().availableProcessors());
    try {
      android.os.PowerManager pm = ctx.getSystemService(android.os.PowerManager.class);
      if (pm != null) {
        rec.powerSave = pm.isPowerSaveMode();
        if (Build.VERSION.SDK_INT >= 29) rec.thermal = pm.getCurrentThermalStatus();
      }
    } catch (Exception ignored) {
    }
    perfBusy = true;
    perfHostRunning = true;
    int seq = ++perfSeq;
    changed();
    post("M0 基准（仅手机）：约 25 秒，期间别操作");
    final Process[] pp = new Process[1];
    new Thread(() -> {
      File bin = new File(ctx.getApplicationInfo().nativeLibraryDir, "libvmperf.so");
      Map<String, String[]> host = new LinkedHashMap<>();
      boolean done = false;  // 读到 PERF-DONE 才算跑完
      try {
        Process p = new ProcessBuilder(bin.getPath(), ctx.getCacheDir().getPath()).redirectErrorStream(true).start();
        pp[0] = p;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
          String line;
          while ((line = r.readLine()) != null) {
            writeLog("手机：" + line);
            parsePerf(line, host);
            PerfCompare.parseLine(rec, line, true);
            if (line.contains("PERF-DONE")) done = true;
          }
        }
        p.waitFor();
      } catch (Exception e) {
        perfBusy = false;
        perfHostRunning = false;
        post("M0 基准（仅手机）：跑不起来（" + e.getMessage() + "）");
        changed();
        return;
      }
      perfBusy = false;
      perfHostRunning = false;
      StringBuilder sb = new StringBuilder("M0 基准（手机基线，还没测虚拟机）\n");
      for (String[] n : PERF_NAMES) {
        if (n[0].endsWith("_p1")) continue;
        String[] h = host.get(n[0]);
        if (h != null) sb.append(String.format(Locale.ROOT, "%-16s %14s\n", n[1], h[0] + " " + h[1]));
      }
      if (done && rec.host.size() >= 3) {
        rec.at = System.currentTimeMillis();
        if (rec.kernel.isEmpty()) rec.kernel = String.valueOf(System.getProperty("os.version", ""));
        saveRec("host", rec);
      } else if (rec.host.size() >= 3) {
        sb.append("没跑完（看门狗超时或程序被杀），这次的结果没保存，原来的手机基线保持不变，看日志\n");  // 不拿残缺的结果盖掉一份完整基线
      } else {
        sb.append("没测到几项（输出被截断？），看日志\n");
      }
      String table = sb.toString();
      perfTable = table;
      writeLog("M0 基准（仅手机）结果（App 版本 " + version() + "）：\n" + table);
      post("M0 基准（仅手机）结果：\n" + table);
      result("M0 基准（仅手机）", table);
      changed();
    }, "perf-host").start();
    // 看门狗：90 秒还没结束就把测速程序杀掉（正常约 25 秒）
    ui.postDelayed(() -> {
      if (perfBusy && perfSeq == seq && pp[0] != null) pp[0].destroy();
    }, 90000);
    return true;
  }

  private static void parsePerf(String line, Map<String, String[]> into) {
    String l = line.trim();
    int i = l.indexOf("PERF ");
    if (i < 0) return;
    String[] f = l.substring(i + 5).trim().split("\\s+");
    if (f.length >= 3) into.put(f[0], new String[] {f[1], f[2]});
  }

  /** 空着的那一段：虚拟机全部进程的账（开始时读过一次），和开始时的时间、App 自己和网络程序的 CPU 毫秒数 */
  private HostProcs quietProcs;
  private long quietAt, quietApp, quietNet;

  private int netPid() {
    Process n = netProc;
    int pid = n == null ? 0 : pidOf(n);
    return pid > 0 ? pid : -1;
  }

  /**
   * 虚拟机说「我开始空着了 / 空完了」（PERF-QUIET begin / end，后面可能有 off / on：同一次开机里比「少睡多等」关着和开着）：量这一段里虚拟机全部
   * 进程用掉的手机 CPU，中途退出的也算（{@link HostProcs#lap}）。没有 off 的都算平时的样子。时长用 App 自己的钟：这一行到得晚一点，两头一样晚。
   * App 自己（画面在这里面画）和网络程序另外记：它们不是虚拟机的进程，但也费电。
   */
  private void perfQuiet(PerfCompare.Rec rec, String what) {
    String[] f = what.trim().split("\\s+");
    if (f[0].equals("begin")) {
      HostProcs p = new HostProcs(vmPid, SystemClock::currentThreadTimeMillis);
      p.slackMs = 400;  // 一共才读几次，慢一点没关系，读不全就没有数了
      quietAt = System.nanoTime();
      p.lap();
      quietProcs = p;
      quietNet = HostProcs.cpuMs(netPid());
      quietApp = HostProcs.cpuMs(0);
      return;
    }
    HostProcs p = quietProcs;
    quietProcs = null;
    if (p == null) return;
    String pre = f.length > 1 && f[1].equals("off") ? "off_" : "";
    long app = HostProcs.cpuMs(0), net = HostProcs.cpuMs(netPid());
    double span = (System.nanoTime() - quietAt) / 1e6, vmSec = p.lap();
    if (vmSec < 0 || span <= 0) return;
    rec.addQuiet(pre + "host_ms", vmSec * 1000);
    rec.addQuiet(pre + "host_span", span);
    if (!pre.isEmpty()) return;
    if (quietApp >= 0 && app >= quietApp) rec.addQuiet("app_ms", app - quietApp);
    if (quietNet >= 0 && net >= quietNet) rec.addQuiet("net_ms", net - quietNet);
  }

  private void checkPerf(String line) {
    if (line.contains("$(echo")) return;
    parsePerf(line, perfVm);
    if (line.trim().endsWith("PERF-DONE")) perfVmDone = true;
    PerfCompare.Rec rec0 = perfRec;
    if (rec0 != null) PerfCompare.parseLine(rec0, line, false);
    int qi = line.indexOf("PERF-QUIET ");
    if (rec0 != null && qi >= 0) perfQuiet(rec0, line.substring(qi + 11));
    int si = line.indexOf("STAT ");
    if (si >= 0) perfStats.append(line.substring(si + 5).trim()).append('\n');
    if (!line.contains(PERF_MARK)) return;
    perfBusy = false;
    StringBuilder sb = new StringBuilder();
    sb.append(String.format(Locale.ROOT, "%-14s %12s %12s  %s\n", "项目", "手机", "虚拟机", "虚拟机相对手机"));
    for (String[] n : PERF_NAMES) {
      String[] h = perfHost.get(n[0].replace("_p1", "")), v = perfVm.get(n[0]);
      if (v == null && n[0].endsWith("_p1")) continue;
      if (h == null && v == null) continue;  // 这一项两边都没测到（比如 futex 在这台机器上失败了）：不占一行
      String hs = h == null ? "-" : h[0] + " " + h[1];
      String vs = v == null ? "-" : v[0] + " " + v[1];
      String ratio = "";
      try {
        if (h != null && v != null) {
          double hv = Double.parseDouble(h[0]), vv = Double.parseDouble(v[0]);
          if (!(hv > 0) || !(vv > 0)) throw new NumberFormatException("0");  // count / ratio 项手机是 0 或没测到：不算倍数
          double r = !"MB/s".equals(h[1]) ? vv / hv : hv / vv;  // ns / count / ratio 都是越小越好，只有 MB/s 越大越好
          ratio = r >= 1 ? String.format(Locale.ROOT, "慢 %.1f 倍", r) : String.format(Locale.ROOT, "快 %.1f 倍", 1 / r);
        }
      } catch (NumberFormatException ignored) {
      }
      sb.append(String.format(Locale.ROOT, "%-14s %12s %12s  %s\n", n[1], hs, vs, ratio));
    }
    if (perfStats.length() > 0) sb.append("\n交接计数（/proc/umlstat）：\n").append(perfStats);
    String table = sb.toString();
    VmConfig c = current;
    PerfCompare.Rec rec = perfRec;
    perfRec = null;
    boolean saved = false;
    if (rec != null && rec.vm.size() >= 3) {
      rec.at = System.currentTimeMillis();
      if (rec.kernel.isEmpty() && kernelVersion != null) rec.kernel = kernelVersion;
      String slot = PerfCompare.slotOf(rec.mode);
      PerfCompare.Rec old = loadRec(slot);
      // 这次没读到 PERF-DONE（输出被截断）且没有旧记录那么多键时，不拿它盖掉同一种模式里一份更完整的记录
      if (old == null || perfVmDone || rec.vm.size() >= old.vm.size()) saveRec(slot, rec);
      saved = true;  // 对比计划只要这次有数据就往下走
    }
    String cmp = compareText();
    String more = PerfCompare.moreBlock(rec);
    if (!more.isEmpty()) table = table + "\n" + more;
    if (cmp != null) table = table + "\n" + cmp;
    perfTable = table;
    writeLog("测速结果（App 版本 " + version() + "，" + (c != null ? c.cpus : 0) + " 核）：\n" + table);
    post("测速结果：\n" + table);
    result("测速结果（" + (c != null ? c.cpus : 0) + " 核）", table);
    changed();
    PerfCompare.Plan pl = activePlan();
    if (pl == null) return;
    if (!saved) abortPlan("测速：没收到虚拟机的测速数据，两种模式对比取消");
    else if (pl.step == 1) planSwitch(pl);
    else planDone(pl);
  }

  // ---- M0 两种模式对比：每种模式留一份记录（prefs），再加一个「两种都测」的一键流程 ----

  private PerfCompare.Rec loadRec(String slot) {
    return PerfCompare.Rec.fromText(store.prefs().getString("perf." + slot, null));
  }

  /** 界面（实验室页）读某种模式的测速记录：slot = "seccomp" / "cohost" / "partial"；只读，没有记录返回 null */
  PerfCompare.Rec perfRec(String slot) {
    return loadRec(slot);
  }

  private void saveRec(String slot, PerfCompare.Rec r) {
    store.prefs().edit().putString("perf." + slot, r.toText()).apply();
    VmConfig c = current;
    if (c == null) return;
    try (OutputStream os = new FileOutputStream(new File(c.logs(), "perf-" + slot + ".txt"))) {
      os.write(r.toText().getBytes(StandardCharsets.UTF_8));
    } catch (Exception ignored) {
    }
  }

  /** 两种模式的对比表（从存下的记录算；没有记录返回 null） */
  public String compareText() {
    PerfCompare.Rec s = loadRec("seccomp"), c = loadRec("cohost"), p = loadRec("partial");
    return s == null && c == null && p == null ? null : PerfCompare.render(s, c, p, false, System.currentTimeMillis());
  }

  /** 「两种模式对比」那一行的副标题 */
  public String compareSubtitle() {
    PerfCompare.Plan pl = activePlan();
    if (pl != null) return pl.step == 1 ? "测着第一种模式……" : "重启进另一种模式，开完机再测";
    return PerfCompare.subtitle(loadRec("seccomp"), loadRec("cohost"));
  }

  private PerfCompare.Plan loadPlan() {
    return PerfCompare.Plan.parse(store.prefs().getString("perfPlan", null));
  }

  private void clearPlan() {
    store.prefs().edit().remove("perfPlan").apply();
  }

  /** 进行中的对比计划；超过 30 分钟的当场作废（并把运行模式选项还原） */
  private synchronized PerfCompare.Plan activePlan() {
    PerfCompare.Plan pl = loadPlan();
    if (pl != null && pl.expired(System.currentTimeMillis())) {
      abortPlan("测速：两种模式对比超过 30 分钟没做完");
      return null;
    }
    return pl;
  }

  /** 取消对比：运行模式选项还原成用户原来选的，计划清掉。任何出口（停止、开机失败、超时、App 被杀后的下一次启动）都走这里 */
  private synchronized void abortPlan(String why) {
    PerfCompare.Plan pl = loadPlan();
    if (pl == null) return;
    clearPlan();
    remodeOnReboot = false;
    setRunMode(pl.restore);
    post(why + "；运行模式选项已还原成「" + RunMode.NAME[pl.restore] + "」");
    changed();
  }

  /** 一键对比：先测现在这个模式，再重启进另一个模式测，最后把运行模式选项还原（界面先弹确认） */
  public void perfBoth() {
    if (!booted()) {
      toast("等安卓启动完成再测");
      return;
    }
    if (activePlan() != null) {
      toast("两种模式对比正在进行");
      return;
    }
    if (perfBusy || ksuBusy || importing || sceneBusy || smoothBusy || checkBusy) {
      toast("有别的操作在进行，等它结束");
      return;
    }
    if (RunMode.hasKey(Arrays.asList(extraArgs().split("\\s+")), "cohost")) {
      toast("附加内核参数里写了 cohost=，运行模式选项不起作用，对比不了；先把它清掉");
      return;
    }
    if (Boolean.FALSE.equals(HostFacts.phantomLimitOff())) {
      toast("同址模式要先在系统「开发者选项」里停用子进程限制，才能对比");
      return;
    }
    if (!bootTag.equals("seccomp") && !bootTag.equals("cohost=all")) {
      toast("这次开机不是安全模式也不是同址模式（" + bootTag + "），对比不了");
      return;
    }
    int wait = perfWaitSec();
    if (wait > 0) {
      toast("刚开完机，等 " + wait + " 秒再测，免得和系统启动抢 CPU");
      return;
    }
    PerfCompare.Plan pl = new PerfCompare.Plan();
    pl.restore = runMode();
    pl.next = bootTag.equals("seccomp") ? 1 : 0;
    pl.step = 1;
    pl.at = System.currentTimeMillis();
    store.prefs().edit().putString("perfPlan", pl.toText()).apply();
    if (!perfRun()) {
      clearPlan();  // 运行模式选项还没动过，不用还原
      return;
    }
    ui.postDelayed(this::activePlan, PerfCompare.PLAN_MS + 5000);
  }

  /** 第一种模式测完：运行模式选项改成另一种，重启（这一次重启用新选项） */
  private void planSwitch(PerfCompare.Plan pl) {
    pl.step = 2;
    store.prefs().edit().putString("perfPlan", pl.toText()).apply();
    setRunMode(pl.next);
    remodeOnReboot = true;
    post("测速：第一种模式测完，重启进「" + RunMode.NAME[pl.next] + "」再测一次（约 3 分钟）");
    restart(labBoot);
  }

  /** 开完机（checkStage）：计划在第二步就等 62 秒后在新模式里测；开出来的模式不对就取消 */
  private void planBooted() {
    PerfCompare.Plan pl = activePlan();
    if (pl == null || pl.step != 2) return;
    String want = pl.next == 1 ? "cohost=all" : "seccomp";
    if (!want.equals(bootTag)) {
      abortPlan("测速：重启后没进「" + RunMode.NAME[pl.next] + "」（实际 " + bootTag + "），两种模式对比取消");
      return;
    }
    final Process p = vm;
    ui.postDelayed(() -> {
      PerfCompare.Plan now = activePlan();
      if (now == null || now.step != 2) return;
      if (vm != p || p == null || stage < DONE) abortPlan("测速：虚拟机不在了，两种模式对比取消");
      else if (!perfRun()) abortPlan("测速：第二种模式没能开始测，两种模式对比取消");
    }, (PERF_SETTLE_SEC + 2) * 1000L);
  }

  /** 第二种模式测完：运行模式选项还原（不再重启，当前这次开机留在第二种模式，下次开机回到原来的） */
  private void planDone(PerfCompare.Plan pl) {
    clearPlan();
    setRunMode(pl.restore);
    post("测速：两种模式都测完，下次开机回到「" + RunMode.NAME[pl.restore] + "」");
    changed();
  }

  // ---- 测流畅度 ----

  /** 每一段的秒数（vmsmooth.sh 里的秒数要和它一致，App 按脚本的暗号里写的秒数动手） */
  private static final int MEASURE_SEC = 10;
  private static final String SMOOTH_ASSET = "vmsmooth.sh";
  /** 开完机这么久之后再测：之前着色器还在编译、dexopt 还在跑，数字偏慢；不满只提醒，不拦 */
  private static final int SMOOTH_SETTLE_SEC = 600;
  /** 脚本自己 150 秒不再开新的一段，最坏约 200 秒；看门狗 4 分钟 */
  private static final int SMOOTH_WATCHDOG_SEC = 240;
  /** 脚本起不来的提前判断：发出命令后这么久还没读到开始标记，就不再干等 4 分钟 */
  private static final int SMOOTH_START_SEC = 30;
  private static final int MAX_SMOOTH_FILES = 10;
  /** 每次开始 / 结束 / 作废都加一：动作线程看到变了就停手 */
  private final AtomicInteger smoothSeq = new AtomicInteger();
  /** 只在开始一次新的测量（和新开机）时加一：动作线程结束时补的渲染器和手机侧数字，只要还是同一次测量就收（结束标记比它早到也行） */
  private final AtomicInteger smoothRun = new AtomicInteger();
  /** 改 smoothBusy / smoothLabel 的互斥：按钮上的倒数不会在收尾之后又被写回来 */
  private final Object smoothLock = new Object();
  /** 这一次测量的完整原文（客户机的行、渲染器和手机侧的整段文字），摘要里是压缩过的，这份留着给人看 */
  private final StringBuilder smoothFull = new StringBuilder();
  private volatile File smoothFile;
  /** 合成手指现在是不是按着（只有动作线程在改）：收尾时只在按着的时候才补一次抬起，手动滑的时候不去打断用户的手指 */
  private volatile boolean synthDown;
  private volatile SmoothProbe probe;
  private static final String[][] SMOOTH_SEG = {
    {"idle", "主页静止"}, {"hswipe", "桌面横滑"}, {"drawer", "抽屉竖滑"}, {"settings", "Settings 竖滑"},
  };

  /**
   * 跟踪（v43，可选）：滑动期间用 atrace 记下调度（sched）、图形/界面/输入的跟踪段，再加上内核高精度定时器事件。
   * 测完在虚拟机里用 awk 统计：定时器到点后多久才进中断（UML 的定时器靠主机信号），线程被唤醒到真正上 CPU 要多久
   * （分目标核空闲/在忙，看空闲的虚拟 CPU 醒得慢不慢），合成服务发出 app 刷新信号到应用开始画帧的延迟，
   * 以及各进程耗时最多的跟踪段（比如 dequeueBuffer 等在哪、合成服务每帧忙什么）。
   */
  private static final String TRACE_START =
      "su 0 rm -f /data/local/tmp/vmtrace; su 0 atrace --async_start -b 8192 gfx view input sched 2>&1 | tail -2; "
          + "su 0 sh -c 'cd /sys/kernel/tracing/events/timer && echo 1 > hrtimer_start/enable && echo 1 > hrtimer_expire_entry/enable'; ";
  /** 一停手先关掉记录，后面的统计命令不混进跟踪里 */
  private static final String TRACE_STOP = "su 0 sh -c 'echo 0 > /sys/kernel/tracing/tracing_on'; ";
  private static final String TRACE_AWK =
      "awk '"
          + "function bk(x){return x<50?0:x<100?1:x<200?2:x<500?3:x<1000?4:x<2000?5:x<5000?6:x<10000?7:8} function pn(t,  f,x){if(!(t in PN)){f=\"/proc/\" t \"/comm\";"
          + "if((getline x < f)>0)PN[t]=x;else PN[t]=(t in cm)?cm[t]:t;"
          + "close(f)}return PN[t]} function fv(k,  r){if(!match($0,k \"=[^ ]+\"))return \"\";"
          + "r=substr($0,RSTART+length(k)+1,RLENGTH-length(k)-1);return r} function hist(a,n,  i,o){o=\"\";for(i=0;i<9;"
          + "i++)o=o sprintf(\" %s %d\",BL[i],a[n,i]+0);"
          + "return o} BEGIN{split(\"<50us <0.1ms <0.2ms <0.5ms <1ms <2ms <5ms <10ms ≥10ms\",z,\" \");for(i=1;i<=9;"
          + "i++)BL[i-1]=z[i]} { for(i=2;i<=NF&&$i!~/^\\[[0-9]+\\]$/;i++);if(i>NF)next;for(j=i+1;"
          + "j<=NF&&$j!~/^[0-9]+\\.[0-9]+:$/;j++);if(j>NF)next;c=substr($i,2)+0;ts=substr($j,1,length($j)-1)*1e6;ev=$(j+1);"
          + "if(!t0)t0=ts;t1=ts;ne++;for(k=i-1;k>0&&$k!~/-[0-9]+$/;k--);if(k<1)next;tid=$k;sub(/.*-/,\"\",tid);tid+=0;"
          + "if(ev==\"sched_switch:\"){p=fv(\"prev_pid\")+0;q=fv(\"next_pid\")+0;delete run[p];"
          + "if(match($0,/next_comm=.* next_pid=/))cm[q]=substr($0,RSTART+10,RLENGTH-20);cur[c]=q;if(q){run[q]=1;"
          + "if(q in w){l=ts-w[q];W=(q in idl)?idl[q]:2;wn[q]++;ws[q]+=l;if(l>wm[q])wm[q]=l;gn[W]++;gs[W]+=l;G[W,bk(l)]++;"
          + "delete w[q];delete idl[q]}} next} if(ev==\"sched_waking:\"){q=fv(\"pid\")+0;if(!(q in run)&&!(q in w))w[q]=ts;"
          + "next} if(ev==\"sched_wakeup:\"){q=fv(\"pid\")+0;if(!(q in run)){if(!(q in w))w[q]=ts;x=fv(\"target_cpu\")+0;"
          + "idl[q]=(cur[x]==0)?1:0};next} if(ev==\"hrtimer_start:\"){h=fv(\"hrtimer\");se[h]=fv(\"softexpires\");"
          + "hf[h]=fv(\"function\");next} if(ev==\"hrtimer_expire_entry:\"){h=fv(\"hrtimer\");if(h in se){f=hf[h];"
          + "K=f==\"tick_sched_timer\"?\"时钟节拍\":f==\"hrtimer_wakeup\"?\"线程定时睡眠\":f==\"timerfd_tmrproc\"?\"timerfd（合成服务的刷新信号定时器）\":\"其它\";"
          + "l=(fv(\"now\")-se[h])/1000;tn[K]++;tsum[K]+=l;if(l>tm[K])tm[K]=l;T[K,bk(l)]++;delete se[h]};"
          + "next} if(ev==\"tracing_mark_write:\"){s=substr($0,index($0,\"tracing_mark_write: \")+20);y=substr(s,1,1);"
          + "if(y==\"B\"){n=split(s,v,\"|\");g=v[2]+0;nm=substr(s,length(v[1])+length(v[2])+3);d=++sp[tid];sn[tid,d]=nm;"
          + "sg[tid,d]=g;st[tid,d]=ts;if(nm~/^Choreographer#doFrame/&&lv>0){l=ts-lv;dn[g]++;dsum[g]+=l;if(l>dm[g])dm[g]=l;"
          + "D[g,bk(l)]++}} else if(y==\"E\"){if(sp[tid]>0){d=sp[tid]--;nm=sn[tid,d];gsub(/[0-9]+/,\"N\",nm);"
          + "nm=substr(nm,1,60);K=sg[tid,d]\"|\"nm;l=ts-st[tid,d];an[K]++;as[K]+=l;"
          + "if(l>am[K])am[K]=l}} else if(y==\"C\"&&index(s,\"|VSYNC-app|\"))lv=ts} } END{printf \"跟踪：%d 条事件，覆盖 %.1f 秒\\n\",ne,(t1-t0)/1e6;"
          + "print \"定时器迟到（到点后多久才进中断，微秒）：\";"
          + "for(K in tn)printf \" %s：%d 次，平均 %.0f，最长 %.0f；%s\\n\",K,tn[K],tsum[K]/tn[K],tm[K],hist(T,K);"
          + "print \"线程被唤醒到真正上 CPU（微秒）：\";split(\"目标核在忙,目标核空闲,不明\",gl,\",\");for(W=0;W<3;"
          + "W++)if(gn[W])printf \" %s：%d 次，平均 %.0f；%s\\n\",gl[W+1],gn[W],gs[W]/gn[W],hist(G,W);"
          + "print \"唤醒等待合计最多的线程（线程(tid) 次数 平均us 最长us 合计ms）：\";"
          + "for(q in wn)printf \"%.1f %s(%d) %d %.0f %.0f %.1f\\n\",ws[q]/1e3,cm[q],q,wn[q],ws[q]/wn[q],wm[q],ws[q]/1e3 | \"sort -rn | head -15 | cut -d\\\" \\\" -f2-\";"
          + "close(\"sort -rn | head -15 | cut -d\\\" \\\" -f2-\");"
          + "print \"合成服务发出 app 刷新信号 → 应用开始画这一帧（Choreographer#doFrame，微秒）：\";"
          + "for(g in dn)printf \" %s：%d 帧，平均 %.0f，最长 %.0f；%s\\n\",pn(g),dn[g],dsum[g]/dn[g],dm[g],hist(D,g);"
          + "print \"各进程耗时最多的跟踪段（进程｜段名：次数 平均ms 最长ms 合计ms）：\";for(K in an){split(K,v,\"|\");"
          + "printf \"%.1f %s｜%s：%d %.2f %.1f %.0f\\n\",as[K]/1e3,pn(v[1]),substr(K,length(v[1])+2),an[K],as[K]/an[K]/1e3,am[K]/1e3,as[K]/1e3 | \"sort -rn | head -40 | cut -d\\\" \\\" -f2-\"} close(\"sort -rn | head -40 | cut -d\\\" \\\" -f2-\");"
          + "}"
          + "'";
  private static final String TRACE_END =
      "echo 跟踪分析（滑动期间）：; su 0 sh -c 'atrace --async_stop -o /data/local/tmp/vmtrace >/dev/null 2>&1; "
          + "echo 0 > /sys/kernel/tracing/events/timer/enable; chmod 644 /data/local/tmp/vmtrace'; ls -l /data/local/tmp/vmtrace; "
          + TRACE_AWK + " /data/local/tmp/vmtrace; ";

  /**
   * 测流畅度（v110）：先把 assets/vmsmooth.sh 放进共享目录，在虚拟机里 root 下跑。脚本按段（主页静止、桌面横滑、抽屉竖滑、
   * Settings 竖滑，各 10 秒）取客户机里的数（帧时间、gfxinfo、合成服务、调度、同址计数器），到该动手的时候打一行暗号
   * 「==流畅动作:动作:秒:段名==」，App 在这里读到就合成手指（走 vmgfx-touch 触摸屏，和真手指一样的 evdev 事件，不用在虚拟机里起
   * input 进程）、清渲染器统计、开手机侧探针（SmoothProbe），到点再各取一次放进同一段。输出收进 LogDigest.Smooth，
   * 诊断摘要里有「画面流畅度」一节。
   */
  public void measureSmoothness() {
    if (!booted()) {
      toast("等安卓启动完成再测");
      return;
    }
    if (stopping || shuttingDown) {
      toast("虚拟机正在关机，不测了");
      return;
    }
    if (smoothBusy) {
      toast("流畅度正在测，等它结束");
      return;
    }
    if (rom.busy()) {
      toast(romInTheWay() + "，等它做完");
      return;
    }
    if (perfBusy || ksuBusy || importing || sceneBusy || checkBusy) {
      toast("有别的操作在进行，等它结束");
      return;
    }
    if (rebootReqAt != 0 && SystemClock.elapsedRealtime() - rebootReqAt < 90000) {
      toast("虚拟机正在重启，等它开完机再测");
      return;
    }
    if (rotation.landscape() || rotation.busy()) {  // 合成的手指按竖屏的坐标滑
      toast("横屏时测不了流畅度：先切回竖屏");
      return;
    }
    if (VmRecorder.active()) {
      toast("正在录屏，会拖慢画面：停了再测");
      return;
    }
    if (!VmGfx.hasSurface()) {
      toast("要在虚拟机的画面开着时测：先进虚拟机详情页，看得到画面再点");
      return;
    }
    if (console == null) {
      toast("虚拟机控制台没连上");
      return;
    }
    long age = bootDoneAt == 0 ? 0 : (SystemClock.elapsedRealtime() - bootDoneAt) / 1000;
    String warn = age < SMOOTH_SETTLE_SEC ? "开机不满 10 分钟，着色器还在编译，数字会偏差" : null;
    String note = warn;
    if (trace) {
      String tw = "同时录 atrace 开着：跟踪会拖慢整个测量，各段数字偏慢，跟踪只剩最后一段（Settings）";
      note = note == null ? tw : note + "；" + tw;
    }
    smoothRun.incrementAndGet();  // 先换代再清：上一次的动作线程补的数就进不来了
    smooth.clear();
    smooth.setNote(note);
    final VmConfig cfg = current;
    smoothVm = cfg != null ? cfg.id : null;
    smoothFile = cfg != null
        ? new File(cfg.logs(), "smooth-" + new java.text.SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new java.util.Date()) + ".txt")
        : null;
    synchronized (smoothFull) {
      smoothFull.setLength(0);
    }
    if (cfg != null) pruneSmoothFiles(cfg);
    final int seq;
    final int endSeq0;
    synchronized (smoothLock) {
      seq = smoothSeq.incrementAndGet();
      smoothBusy = true;
      smoothLabel = "准备中";
    }
    endSeq0 = smooth.endSeq();
    probe = new SmoothProbe(ctx, vmPid, this::childCpuTicks);
    changed();
    String msg = "测流畅度：主页静止、桌面横滑、抽屉竖滑、Settings 竖滑各 " + MEASURE_SEC + " 秒，约 1.5 到 2 分钟，"
        + (autoSwipe ? "App 自己滑，别碰屏幕" : "按提示自己在画面里滑") + "，别切走虚拟机画面";
    writeLog(msg);
    post(msg);
    if (note != null) {
      writeLog("测流畅度：" + note);
      post("测流畅度：" + note);
    }
    toast(warn != null ? warn + "；还是照测" : msg);
    // 命令敲进去之后一直没读到开始标记（引号没配对、挂载失败、没有 su、共享目录里没有脚本……）：很快放弃，别占着按钮 4 分钟
    ui.postDelayed(() -> {
      if (smoothBusy && smoothSeq.get() == seq && !smooth.running() && smooth.endSeq() == endSeq0) {
        smooth.abort();
        String m = "测流畅度：脚本没跑起来（" + SMOOTH_START_SEC + " 秒没看到开始标记），看日志里 su / mount / sh 的报错";
        writeLog(m);
        post(m);
        toast(m);
        smoothEnd(null);
      }
    }, SMOOTH_START_SEC * 1000L);
    ui.postDelayed(() -> {
      if (smoothBusy && smoothSeq.get() == seq) {
        smooth.abort();
        String m = "测流畅度：" + (SMOOTH_WATCHDOG_SEC / 60) + " 分钟没等到结束标记，已收到的放进了摘要（标了「没收完」）";
        writeLog(m);
        post(m);
        toast(m);
        smoothEnd(null);
      }
    }, SMOOTH_WATCHDOG_SEC * 1000L);
    new Thread(() -> {
      try {
        File dst = new File(shareDir(), SMOOTH_ASSET);
        BootLoader.copyAsset(ctx, SMOOTH_ASSET, dst);
        dst.setReadable(true, false);
      } catch (IOException e) {
        if (smoothSeq.get() == seq) {
          post("测流畅度：准备脚本失败（" + e.getMessage() + "）");
          smoothEnd(null);
        }
        return;
      }
      if (!smoothBusy || smoothSeq.get() != seq) return;
      // 敲进控制台的每一行都在 80 列以内（交互的 mksh 超过会重画，回显乱）：分几行写在一个 su 的引号里，脚本里的命令不受限
      send((trace ? TRACE_START + "\n" : "")
          + "su 0 sh -c '\nmkdir -p /mnt/vmshare\n"
          + "grep -q \" /mnt/vmshare hostfs \" /proc/mounts ||\n"
          + "mount -t hostfs none /mnt/vmshare\n"
          + "sh /mnt/vmshare/" + SMOOTH_ASSET + "'");
    }, "smooth").start();
  }

  /** 控制台的一行是不是流畅度的输出（是就已经收进缓冲）；读到「动作」暗号就让 App 动手，结束标记到了就收尾 */
  private boolean checkSmooth(String line) {
    if (!smoothBusy && !smooth.running()) return false;  // 没在测（看门狗已收尾）：迟到的脚本输出当普通控制台行
    if (smoothBusy) {
      String[] a = LogDigest.Smooth.actionOf(line);
      if (a != null) smoothAction(a[0], Integer.parseInt(a[1]), a[2]);
    }
    int seq = smooth.endSeq();
    boolean mine = smooth.feed(line);
    if (mine) smoothKeep(line);
    if (mine && smooth.endSeq() != seq && smoothBusy) {
      final boolean tr = trace;
      smoothEnd("测流畅度：测完了，结果在诊断摘要的「画面流畅度」一段（日志页上方「复制摘要」）"
          + (smoothFile != null ? "；完整原文：" + smoothFile.getPath() : ""));
      if (tr) send(TRACE_STOP + TRACE_END);
    }
    return mine;
  }

  /** 完整原文里加一行（客户机的行从控制台线程来，渲染器和手机侧的从动作线程来） */
  private void smoothKeep(String s) {
    synchronized (smoothFull) {
      if (smoothFull.length() < (1 << 20)) smoothFull.append(s).append('\n');
    }
  }

  /** 把完整原文写成 logs/smooth-时间.txt（整份重写；不在控制台线程里调，写一份几十 KB 很快） */
  private final Object smoothSaveLock = new Object();

  private void smoothSave() {
    File f = smoothFile;
    if (f == null) return;
    synchronized (smoothSaveLock) {  // 取快照和写文件在同一把锁里：最后写的一定是最新的
      String text;
      synchronized (smoothFull) {
        text = smoothFull.toString();
      }
      if (text.isEmpty()) return;  // 脚本没跑起来，没有东西可存
      try (OutputStream os = new FileOutputStream(f)) {
        os.write(text.getBytes(StandardCharsets.UTF_8));
      } catch (IOException ignored) {
      }
    }
  }

  private static void pruneSmoothFiles(VmConfig c) {
    File[] fs = c.logs().listFiles((d, n) -> n.startsWith("smooth-") && n.endsWith(".txt"));
    if (fs == null || fs.length < MAX_SMOOTH_FILES) return;
    Arrays.sort(fs, (a, b) -> a.getName().compareTo(b.getName()));
    for (int i = 0; i <= fs.length - MAX_SMOOTH_FILES; i++) fs[i].delete();
  }

  /** 一次测量收尾（正常结束、看门狗、虚拟机停了都走这里）；msg 为 null 就不提示 */
  private void smoothEnd(String msg) {
    final SmoothProbe p;
    synchronized (smoothLock) {
      smoothSeq.incrementAndGet();  // 还在跑的动作线程看到序号变了就停手
      smoothBusy = false;
      smoothLabel = null;
      p = probe;
      probe = null;
    }
    if (p != null) {
      Thread t = new Thread(p::end, "smooth-probe-end");  // end 里要读 /proc、等采样线程，不在读控制台的线程里做
      t.setDaemon(true);
      t.start();
    }
    Thread sv = new Thread(this::smoothSave, "smooth-save");
    sv.setDaemon(true);
    sv.start();
    if (msg != null) {
      writeLog(msg);
      post(msg);
      toast("测完了，复制诊断摘要，里面有「画面流畅度」一段");
    }
    changed();
  }

  private boolean smoothAlive(int seq) {
    return smoothBusy && smoothSeq.get() == seq;
  }

  /** 只在这一次测量还活着时写按钮上的倒数，和 smoothEnd 互斥：收尾之后不会又写回来 */
  private boolean setSmoothLabel(int seq, String lb) {
    synchronized (smoothLock) {
      if (!smoothAlive(seq)) return false;
      smoothLabel = lb;
      return true;
    }
  }

  /** 合成手指（VmScreen.synthTouch），并记下现在是不是按着 */
  private void synth(int phase, float x, float y) {
    synthDown = phase != 2;
    VmScreen.synthTouch(phase, x, y);
  }

  /** 脚本暗号 动作:秒:段名（段名为空 = 只动手，不统计）→ 在新线程里动手，读控制台的线程不能被占住 */
  private void smoothAction(String act, int secs, String seg) {
    final int seq = smoothSeq.get();
    final int run = smoothRun.get();
    Thread t = new Thread(() -> runSmoothAction(seq, run, act, secs, seg), "smooth-act");
    t.setDaemon(true);
    t.start();
  }

  private void runSmoothAction(int seq, int run, String act, int sec, String seg) {
    if (!smoothAlive(seq)) return;
    SmoothProbe pr = probe;
    String title = seg;
    for (String[] sg : SMOOTH_SEG) if (sg[0].equals(seg)) title = sg[1];
    final long end = SystemClock.uptimeMillis() + sec * 1000L;  // 和脚本睡的秒数对齐：先定终点，探针起步的几十毫秒不算在后面
    if (!seg.isEmpty()) {
      VmGfx.stats();  // 清零渲染器统计（取一次清零一次）
      if (pr != null) pr.begin();
    }
    try {
      switch (act) {
        case "home":
          VmScreen.pressKey(VmScreen.KEY_HOMEPAGE);
          break;
        case "opendrawer":
          if (autoSwipe) swipeUpFromDock();
          else toast("先自己把应用抽屉拉出来（从底部上滑），下一段在抽屉里竖滑");
          break;
        case "hswipe":
        case "vscroll":
          if (autoSwipe) {
            dragPingPong(seq, end, act.equals("hswipe"), title);
          } else {
            toast("现在在虚拟机画面里来回滑 " + sec + " 秒（" + title + "）");
          }
          break;
        default:  // idle：不动
          break;
      }
      // 补足剩下的时间（空闲段、手动滑、或者提前停手），每秒更新一次按钮上的倒数
      while (smoothAlive(seq)) {
        long left = end - SystemClock.uptimeMillis();
        if (left <= 0) break;
        if (!seg.isEmpty()) {
          String lb = title + " " + (left + 999) / 1000;
          if (!lb.equals(smoothLabel) && setSmoothLabel(seq, lb)) changed();
        }
        Thread.sleep(Math.min(left, 250));
      }
    } catch (InterruptedException ignored) {
    } finally {
      if (synthDown) synth(2, 0.5f, 0.5f);  // 停在按着的状态才抬起；手动滑的时候那是用户的手指，不去碰
      if (!seg.isEmpty()) {
        String ph = pr != null ? pr.end() : null;
        String host = VmGfx.stats();
        // 只要还是同一次测量就收：结束标记比这里先到（动作线程还在收尾）也不丢
        if (smoothRun.get() == run) {
          smooth.put(seg, 'h', host);
          if (ph != null) smooth.put(seg, 'p', ph);
          // 界面日志里留一份完整的（摘要里会按字数压缩），完整原文另存一份文件
          post("流畅度·" + title + "·渲染器：" + host);
          if (ph != null) post("流畅度·" + title + "·手机侧：" + ph);
          smoothKeep("==流畅:" + seg + "·渲染器==\n" + host.replace("；", "\n"));
          if (ph != null) smoothKeep("==流畅:" + seg + "·手机侧==\n" + ph);
          smoothSave();
        }
      }
    }
  }

  /**
   * 连续来回拖：一笔 450 毫秒从一头拖到另一头（每 8 毫秒一个点），抬手、等 60 毫秒再反方向拖回来，约 88% 的时间手指在动
   * （原来 300 毫秒一划再停 450 毫秒，只有 40%）。横滑沿屏幕 45% 高度，竖滑沿屏幕中线，避开状态栏和导航栏。
   */
  private void dragPingPong(int seq, long end, boolean horizontal, String title) throws InterruptedException {
    boolean fwd = true;
    long lastLabel = 0;
    while (smoothAlive(seq) && end - SystemClock.uptimeMillis() > 200) {
      float a = horizontal ? (fwd ? 0.8f : 0.2f) : (fwd ? 0.72f : 0.28f);
      float b = horizontal ? (fwd ? 0.2f : 0.8f) : (fwd ? 0.28f : 0.72f);
      long stroke = Math.min(450, end - SystemClock.uptimeMillis() - 80);
      touch(0, a, horizontal);
      long g0 = SystemClock.uptimeMillis();
      while (smoothAlive(seq)) {
        Thread.sleep(8);
        long e = SystemClock.uptimeMillis() - g0;
        if (e >= stroke) break;
        touch(1, a + (b - a) * e / stroke, horizontal);
        long now = SystemClock.uptimeMillis();
        if (now - lastLabel >= 1000) {
          lastLabel = now;
          if (setSmoothLabel(seq, title + " " + (end - now + 999) / 1000)) changed();
        }
      }
      touch(1, b, horizontal);
      touch(2, b, horizontal);
      fwd = !fwd;
      Thread.sleep(60);
    }
  }

  private void touch(int phase, float pos, boolean horizontal) {
    if (horizontal) synth(phase, pos, 0.45f);
    else synth(phase, 0.5f, pos);
  }

  /** 从底部（桌面的 dock 位置）快速上滑：打开应用抽屉 */
  private void swipeUpFromDock() throws InterruptedException {
    synth(0, 0.5f, 0.88f);
    for (int i = 1; i <= 20; i++) {
      Thread.sleep(15);
      synth(1, 0.5f, 0.88f - 0.55f * i / 20f);
    }
    synth(2, 0.5f, 0.33f);
  }

  // ---- 机制测试（手机上 vmbench；最小 Linux 里再测一遍）、同址模式 M1 / C0 ----

  private volatile Process benchProc;

  private void bench(String line) {
    synchronized (benchLog) {
      benchLog.append(line).append('\n');
    }
    changed();
  }

  public void runBench(boolean uml) {
    if (benchBusy || jobInTheWay()) return;
    if (gpuBusy || cohostBusy) {
      toast((gpuBusy ? "GPU 探路" : CohostCheck.TITLE) + "在跑，等它做完");
      return;
    }
    if (uml && (vm != null || busy)) {
      toast("先关掉正在运行的虚拟手机");
      return;
    }
    benchBusy = true;
    synchronized (benchLog) {
      benchLog.setLength(0);
    }
    changed();
    String libDir = ctx.getApplicationInfo().nativeLibraryDir;
    new Thread(() -> {
      String end;
      try {
        if (uml) {
          end = benchKernel(libDir);
        } else {
          end = exec(Arrays.asList(new File(libDir, "libvmbench.so").getPath(), "7"), 300, null);
        }
      } catch (Exception e) {
        end = "（运行失败：" + e + "）";
      }
      if (end != null) bench(end);
      bench(deviceLine());
      benchProc = null;
      benchBusy = false;
      changed();
    }, "bench").start();
  }

  public void stopBench() {
    Process p = benchProc;
    if (p != null) p.destroy();
  }

  private String benchKernel(String libDir) throws Exception {
    File kernel = new File(libDir, "libuml.so");
    if (!kernel.exists()) return "（这个 APK 里没有机制测试用的内核：编译时没运行 bench/uml/build.sh）";
    File disk = new File(ctx.getFilesDir(), "guest.ext4");
    bench("准备测试用的小磁盘……");
    InputStream src;
    try {
      src = ctx.getAssets().open("guest.ext4");
    } catch (IOException notPlain) {
      src = new java.util.zip.GZIPInputStream(ctx.getAssets().open("guest.ext4.gz"));
    }
    try (InputStream in = src; OutputStream os = new FileOutputStream(disk)) {
      byte[] buf = new byte[1 << 16];
      int n;
      while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
    }
    List<String> cmd = new ArrayList<>(Arrays.asList(
        new File(libDir, "libvmbench.so").getPath(), "--run-pinned", kernel.getPath(), "mem=256M", "ubd0=" + disk.getPath(),
        "root=/dev/ubda", "rw", "init=/sbin/ginit", "VMB_ROUNDS=3", "con=null", "con0=null,fd:1", "seccomp=on"));
    bench("启动：" + TextUtils.join(" ", cmd.subList(3, cmd.size())));
    return exec(cmd, 600, ctx.getCacheDir().getPath());
  }

  private String exec(List<String> cmd, int timeoutSec, String tmpDir) throws Exception {
    ProcessBuilder pb = new ProcessBuilder(cmd);
    pb.redirectErrorStream(true);
    if (tmpDir != null) pb.environment().put("TMPDIR", tmpDir);
    long t0 = System.nanoTime();
    Process p = pb.start();
    benchProc = p;
    Thread reader = new Thread(() -> {
      try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
        String line;
        while ((line = r.readLine()) != null) {
          double s = (System.nanoTime() - t0) / 1e9;
          bench(line.startsWith("GUEST_") ? String.format(Locale.ROOT, "[%.1f 秒] %s", s, line) : line);
        }
      } catch (Exception ignored) {
      }
    });
    reader.start();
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
    String took = String.format(Locale.ROOT, "（用时 %.1f 秒", (System.nanoTime() - t0) / 1e9);
    return code == 0 ? took + "）" : took + "，退出码 " + code + "）";
  }

  /** 同址内核 M1 原型（android/cohost/m1.c）：在手机上直接跑，比较原生系统调用、同址入口、seccomp 兜底、UML 跨进程 */
  public void m1Run() {
    File bin = new File(ctx.getApplicationInfo().nativeLibraryDir, "libcohostm1.so");
    if (!bin.exists()) {
      toast("这个 APK 里没有 M1 测试程序");
      return;
    }
    if (m1Busy || jobInTheWay()) return;
    if (gpuBusy || cohostBusy) {
      toast((gpuBusy ? "GPU 探路" : CohostCheck.TITLE) + "在跑，等它做完");
      return;
    }
    m1Busy = true;
    changed();
    post("同址内核 M1 测试：约 10 秒，这期间别操作");
    new Thread(() -> {
      Map<String, Double> ns = new java.util.HashMap<>();
      String libc = null, err = null;
      boolean ok = false;
      try {
        Process p = new ProcessBuilder(bin.getPath()).redirectErrorStream(true).start();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
          String line;
          while ((line = r.readLine()) != null) {
            post(line);
            String[] f = line.split(" ");
            if (f.length >= 4 && f[0].equals("M1") && f[3].equals("ns")) {
              try {
                ns.put(f[1], Double.parseDouble(f[2]));
              } catch (NumberFormatException ignored) {
              }
            } else if (line.startsWith("M1 libc ")) libc = line.substring(8);
            else if (line.startsWith("M1 check ok")) ok = true;
          }
        }
        int rc = p.waitFor();
        if (rc != 0) err = "测试程序退出码 " + rc;
      } catch (Exception e) {
        err = e.toString();
      }
      m1Busy = false;
      changed();
      StringBuilder sb = new StringBuilder();
      if (err != null || !ok) sb.append("⚠ 没跑完").append(err != null ? "：" + err : "（正确性检查没过）").append("\n\n");
      Double nat = ns.get("native"), co = ns.get("cohost");
      String[][] rows = {
        {"native", "原生系统调用（手机本身）"},
        {"cohost", "同址入口（不进宿主内核）"},
        {"cohost_sigmask", "同址入口 + 真的屏蔽信号"},
        {"seccomp_local", "兜底：本进程 SIGSYS"},
        {"seccomp_remote", "跨进程，不自旋"},
        {"seccomp_remote_spin", "跨进程，先自旋再睡（现在 UML 的方式）"},
      };
      for (String[] row : rows) {
        Double v = ns.get(row[0]);
        sb.append(row[1]).append("\n    ");
        if (v == null || v < 0) sb.append("没测到");
        else {
          sb.append(String.format(Locale.ROOT, "%.0f ns", v));
          if (co != null && co > 0 && !row[0].equals("cohost")) sb.append(String.format(Locale.ROOT, "（同址的 %.1f 倍）", v / co));
        }
        sb.append("\n");
      }
      if (libc != null) sb.append("\n").append(libc).append("\n");
      if (co != null && co > 0)
        sb.append("\nM1 门槛 1000 ns：").append(co < 1000 ? "通过" : "未通过")
            .append(nat != null && nat > 0 ? String.format(Locale.ROOT, "（原生的 %.2f 倍）", co / nat) : "");
      String text = sb.toString();
      post("M1 结果\n" + text);
      result("同址内核 M1", text + "\n\n" + deviceLine());
    }, "m1").start();
  }

  private static final String[][] C0_TESTS = {
    {"layout", "地址空间放得下内核区"},
    {"shared", "内核数据跨进程共享、共用句柄、改代码立即生效"},
    {"seccomp", "按地址放行的 seccomp（兜底）"},
    {"thread", "裸线程能用 libc（errno、时钟、信号栈）"},
    {"fault", "本进程内处理缺页"},
    {"spawn", "新建宿主进程"},
    {"tramp", "改写跳板（±127 MB）"},
  };
  private static final String[][] C0_TIMES = {
    {"seccomp_trap", "兜底一次往返（SIGSYS）"},
    {"seccomp_allowed", "放行区系统调用（对照）"},
    {"fault_native", "原生缺页（对照）"},
    {"fault_1page", "本进程缺页，每次 1 页（首次分配）"},
    {"fault_1page_warm", "本进程缺页，每次 1 页（页已在内存）"},
    {"fault_16page", "本进程缺页，每次 16 页（平均每页）"},
    {"spawn_clone_files", "新建宿主进程（共用句柄）"},
    {"spawn_fork", "fork（对照）"},
  };

  /** 同址模式 C0 探路（docs/cohost.md 第 11 节）：libcohostc0.so 逐项输出 PASS / FAIL / 耗时 / 记录值 */
  public void c0Run() {
    File bin = new File(ctx.getApplicationInfo().nativeLibraryDir, "libcohostc0.so");
    if (!bin.exists()) {
      toast("这个 APK 里没有 C0 探路程序");
      return;
    }
    if (m1Busy || jobInTheWay()) return;
    if (gpuBusy || cohostBusy) {
      toast((gpuBusy ? "GPU 探路" : CohostCheck.TITLE) + "在跑，等它做完");
      return;
    }
    m1Busy = true;
    changed();
    post("同址模式 C0 探路：约 10 秒，这期间别操作");
    new Thread(() -> {
      Map<String, String> res = new LinkedHashMap<>();
      Map<String, Double> ns = new java.util.HashMap<>();
      StringBuilder info = new StringBuilder();
      String err = null;
      boolean done = false;
      try {
        Process p = new ProcessBuilder(bin.getPath()).redirectErrorStream(true).start();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
          String line;
          while ((line = r.readLine()) != null) {
            post(line);
            if (!line.startsWith("C0 ")) continue;
            String[] f = line.split(" ", 4);
            if (f.length >= 3 && (f[1].equals("PASS") || f[1].equals("FAIL"))) {
              String why = f.length == 4 ? f[3] : "";
              if (!res.containsKey(f[2]) || f[1].equals("FAIL") && res.get(f[2]).startsWith("✓"))
                res.put(f[2], (f[1].equals("PASS") ? "✓ " : "✗ ") + why);
            } else if (f.length >= 4 && f[3].equals("ns")) {
              try {
                ns.put(f[1], Double.parseDouble(f[2]));
              } catch (NumberFormatException ignored) {
              }
            } else if (f[1].equals("info") && f.length >= 3) {
              info.append("  ").append(line.substring(8)).append("\n");
            } else if (f[1].equals("done")) done = true;
          }
        }
        int rc = p.waitFor();
        if (rc != 0) err = "探路程序退出码 " + rc;
      } catch (Exception e) {
        err = e.toString();
      }
      m1Busy = false;
      changed();
      StringBuilder sb = new StringBuilder();
      if (err != null || !done) sb.append("⚠ 没跑完").append(err != null ? "：" + err : "").append("\n\n");
      int pass = 0;
      for (String[] t : C0_TESTS) {
        String v = res.get(t[0]);
        if (v != null && v.startsWith("✓")) pass++;
        sb.append(v == null ? "？" : v.substring(0, 1)).append(" ").append(t[1]).append("\n");
        if (v != null && v.startsWith("✗")) sb.append("    ").append(v.substring(2)).append("\n");
      }
      sb.append("\n耗时（每次）\n");
      for (String[] t : C0_TIMES) {
        Double v = ns.get(t[0]);
        sb.append("  ").append(t[1]).append("：").append(v == null || v < 0 ? "没测到" : fmtNs(v)).append("\n");
      }
      if (info.length() > 0) sb.append("\n记录\n").append(info);
      sb.append("\nC0 门槛：").append(pass).append("/").append(C0_TESTS.length).append(pass == C0_TESTS.length ? " 全部通过" : " 项通过");
      String text = sb.toString();
      post("C0 结果\n" + text);
      result("同址模式 C0 探路", text + "\n\n" + deviceLine());
    }, "c0").start();
  }

  /**
   * GPU 直通 G0A 探路（android/docs/gpu-passthrough.md 第 14 节的安全子集）：不开虚拟机，只读 kgsl 属性、
   * 申请并立刻释放一块 4 KB 内存和一个 GL 上下文、读系统库能不能读、建一块屏幕大小的图形缓冲再释放。
   */
  /** 能不能开 GPU 探路：不能就返回原因。探路碰 EGL / Vulkan / kgsl 和进程级信号处理函数，不能和虚拟机启动、导入、各种测速同时跑 */
  public String gpuBlocked() {
    if (running() || busy) return "先停掉虚拟机再探路";
    if (GpuProbe.busy()) return gpuBusy ? "探路正在跑" : "上次探路卡住了，先重启 App 再测";
    if (gpuBusy) return "探路正在跑";
    if (job != null) return job + "，等它做完";
    if (rom.busy()) return romInTheWay() + "，等它做完";
    if (m1Busy || benchBusy || perfBusy || ksuBusy || importing || importingSys || sceneBusy || smoothBusy || checkBusy) return "别的测试或安装还在跑，等它做完";
    return null;
  }

  public void gpuProbeRun() {
    gpuProbeRun(false);
  }

  /** 界面上的「同时跑内存斜坡」开关（只管这次运行，默认关）；改了就让界面重画 */
  public void setGpuRamp(boolean on) {
    gpuRamp = on;
    changed();
  }

  /** g0b = 在 G0A 之后接着跑 G0B（真实 ioctl 追踪 + 出图环路，会弹全屏测试画面；斜坡看 {@link #gpuRamp}） */
  public void gpuProbeRun(boolean g0b) {
    String blocked = gpuBlocked();
    if (blocked != null) {
      toast(blocked);
      return;
    }
    gpuRunG0b = g0b;
    gpuRunKind = g0b ? 1 : 0;
    gpuBusy = true;
    final boolean ramp = g0b && gpuRamp;
    changed();
    final String what = g0b ? "GPU 直通 G0B 探路" : "GPU 直通 G0A 探路";
    post(what + (g0b ? "：约 1 到 2 分钟，中间会弹全屏测试画面，这期间别操作" : "：约 20 秒，这期间别操作"));
    new Thread(() -> {
      GpuProbe.Result r = null;
      try {
        r = new GpuProbe(ctx, deviceLine()).run(this::post, g0b, ramp);
      } catch (Throwable t) {
        post("GPU 探路出错：" + t);
      }
      if (!g0b) gpuSection();  // 先把最近一份存盘的结果读进来（只读一次），下面才知道里面有没有 G0B
      // 出错的结果不覆盖已有的好结果；只跑 G0A 的结果也不顶掉摘要里已有的 G0B（G0B 含 G0A 的全部检查；原始文件 logs/gpu-probe-*.txt 两份都留）
      if (r != null && !"ERROR".equals(r.gate) && (g0b || !gpu.hasG0b())) {
        gpu.set(r.raw);
        gpu.setMeta(stamp(System.currentTimeMillis()), false);
        gpuLoaded = true;
      }
      gpuBusy = false;
      changed();
      if (r != null) {
        post("GPU 探路结果：" + r.gate);  // 只发一行结论，几百行原始输出不灌进虚拟机控制台缓冲
        result(what, r.summary + (r.file != null ? "\n\n日志：" + r.file.getName() : ""));
      }
    }, "gpu-probe").start();
  }

  /**
   * GPU 直通 G0C 测量（android/docs/gpu-all-versions.md §5.1 S0；{@link GpuProbeC}）：库 ABI、Vulkan 能力、GL / Vulkan 每帧 kgsl 调用数、显存对象、QTI 句柄改写。
   * 不开虚拟机、不改内核、不装任何东西；约 1 到 3 分钟，期间别操作。和 G0A / G0B / 虚拟机 / 各种测速互斥（{@link #gpuBlocked}）。
   */
  public void gpuProbeRunC() {
    String blocked = gpuBlocked();
    if (blocked != null) {
      toast(blocked);
      return;
    }
    gpuRunG0b = false;
    gpuRunKind = 2;
    gpuBusy = true;
    changed();
    final String what = "GPU 直通 G0C 测量";
    post(what + "：约 1 到 3 分钟，这期间别操作、别切走");
    new Thread(() -> {
      GpuProbe.Result r = null;
      try {
        r = new GpuProbeC(ctx, deviceLine()).run(this::post);
      } catch (Throwable t) {
        post("GPU G0C 出错：" + t);
      }
      gpuCSection();  // 先把最近一份存盘的结果读进来（只读一次），再决定要不要覆盖
      // 出错的结果（占不到位 / 预检没过）不覆盖已有的好结果
      if (r != null && !"ERROR".equals(r.gate)) {
        gpuc.set(r.raw);
        gpucRaw = r.raw;
        gpuc.setMeta(stamp(System.currentTimeMillis()), false);
        gpucLoaded = true;
      }
      gpuBusy = false;
      changed();
      if (r != null) {
        post("GPU G0C 结果：" + r.gate);  // 只发一行结论，几百行原始输出不灌进虚拟机控制台缓冲
        result(what, r.summary + (r.file != null ? "\n\n日志：" + r.file.getName() : ""));
      }
    }, "gpu-probe-c").start();
  }

  /**
   * QTI 句柄单项测试（{@link GpuProbeC#runQtiOnly}）：G0C 里的 QTI 阶段单独跑（梯子 + A 遍 + Q 遍，同一份代码），通常 30 到 60 秒；
   * 不跑 Vulkan / 帧调用 / 库 ABI。结果存 logs/gpu-g0cq-*.txt，并把摘要里 G0C 一段的 qti.* 行换成这次的。和 G0A / G0B / G0C / 虚拟机 / 各种测速互斥（{@link #gpuBlocked}）。
   */
  public void gpuProbeRunCQti() {
    String blocked = gpuBlocked();
    if (blocked != null) {
      toast(blocked);
      return;
    }
    gpuRunG0b = false;
    gpuRunKind = 3;
    gpuBusy = true;
    changed();
    final String what = "QTI 句柄单项测试";
    post(what + "：通常 30 到 60 秒，这期间别操作、别切走");
    new Thread(() -> {
      GpuProbe.Result r = null;
      try {
        r = new GpuProbeC(ctx, deviceLine()).runQtiOnly(this::post);
      } catch (Throwable t) {
        post("QTI 单项测试出错：" + t);
      }
      gpuCSection();  // 先把最近一份存盘的结果读进来（只读一次），再并入这次的 QTI 行
      if (r != null && !"ERROR".equals(r.gate) && GpuVerdict.G0c.qtiStageRan(r.raw)) {
        // 只有 QTI 阶段真的跑出数据才并入；没跑（切后台 / 过热 / 没有库）就保留原来的结果，不拿 SKIP 覆盖
        boolean hadFull = gpucRaw != null && !gpucRaw.isEmpty();
        String oldWhen = gpuc.when();
        boolean oldStale = gpuc.staleBuild();
        String merged = GpuVerdict.G0c.mergeQtiOnly(gpucRaw, r.raw);
        gpuc.set(merged);
        gpucRaw = merged;
        gpucLoaded = true;
        gpuc.setMeta(qtiMetaWhen(hadFull ? oldWhen : "", System.currentTimeMillis()), oldStale || qtiOtherBuild(r.raw));
      }
      gpuBusy = false;
      changed();
      if (r != null) {
        post("QTI 单项测试结果：" + r.gate);
        result(what, r.summary + (r.file != null ? "\n\n日志：" + r.file.getName() : ""));
      }
    }, "gpu-probe-cq").start();
  }

  /** 摘要里「GPU 直通 G0C」一段；这次运行里没测过就读最近一份 gpu-g0c-*.txt（14 天内，≤ 160 KB，只读一次） */
  private String gpuCSection() {
    return gpuCSection(LogDigest.GPU_C_BUDGET);
  }

  private volatile long qtiOnlyTime;

  /** 全量结果的时间 + 「QTI 单项」的时间（全量时间为空就只有单项的）；已有的单项标注会先去掉 */
  private String qtiMetaWhen(String fullWhen, long qtiTime) {
    String base = fullWhen == null ? "" : fullWhen;
    int i = base.indexOf("（QTI 单项");
    if (i >= 0) base = base.substring(0, i);
    return base.isEmpty() ? stamp(qtiTime) : base + "（QTI 单项 " + stamp(qtiTime) + "）";
  }

  private boolean qtiOtherBuild(String raw) {
    GpuVerdict.Rec qb = GpuVerdict.parse(raw).get("dev.build");
    String curFp = GpuVerdict.hex8(String.valueOf(Build.FINGERPRINT).hashCode());
    return qb != null && !qb.get("fp_hash").isEmpty() && !qb.get("fp_hash").equals(curFp);
  }

  /** 最近一份 logs/gpu-g0cq-*.txt 的内容（14 天内、≤ 160 KB、比 newerThan 新）；没有返回 null。时间记在 qtiOnlyTime */
  private String latestQtiOnly(long newerThan) {
    try {
      File[] fs = new File(ctx.getFilesDir(), "logs").listFiles((d, n) -> n.startsWith("gpu-g0cq-") && n.endsWith(".txt"));
      if (fs == null || fs.length == 0) return null;
      Arrays.sort(fs, (a, b) -> b.getName().compareTo(a.getName()));
      File f = fs[0];
      if (f.length() > 160 * 1024 || f.lastModified() <= newerThan || System.currentTimeMillis() - f.lastModified() >= 14L * 24 * 3600 * 1000) return null;
      byte[] buf = new byte[(int) f.length()];
      try (InputStream in = new java.io.FileInputStream(f)) {
        int n = 0, k;
        while (n < buf.length && (k = in.read(buf, n, buf.length - n)) > 0) n += k;
      }
      qtiOnlyTime = f.lastModified();
      return new String(buf, StandardCharsets.UTF_8);
    } catch (Throwable e) {
      return null;
    }
  }

  private String gpuCSection(int budget) {
    try {
      if (gpuc.isEmpty() && !gpucLoaded) {
        gpucLoaded = true;
        File[] fs = new File(ctx.getFilesDir(), "logs").listFiles((d, n) -> n.startsWith("gpu-g0c-") && !n.startsWith("gpu-g0c-trace-") && n.endsWith(".txt"));
        if (fs != null && fs.length > 0) {
          Arrays.sort(fs, (a, b) -> b.getName().compareTo(a.getName()));
          File f = fs[0];
          if (f.length() <= 160 * 1024 && System.currentTimeMillis() - f.lastModified() < 14L * 24 * 3600 * 1000) {
            byte[] buf = new byte[(int) f.length()];
            try (InputStream in = new java.io.FileInputStream(f)) {
              int n = 0, k;
              while (n < buf.length && (k = in.read(buf, n, buf.length - n)) > 0) n += k;
            }
            String txt = new String(buf, StandardCharsets.UTF_8);
            long when = f.lastModified();
            String curFp = GpuVerdict.hex8(String.valueOf(Build.FINGERPRINT).hashCode());
            GpuVerdict.Rec bld = GpuVerdict.parse(txt).get("dev.build");
            boolean other = bld != null && !bld.get("fp_hash").isEmpty() && !bld.get("fp_hash").equals(curFp);
            // 比这份全量更新的 QTI 单项测试（logs/gpu-g0cq-*.txt）：把它的 qti.* 行并进来
            String q = latestQtiOnly(f.lastModified());
            String whenStr = stamp(when);
            if (q != null && GpuVerdict.G0c.qtiStageRan(q)) {
              txt = GpuVerdict.G0c.mergeQtiOnly(txt, q);
              if (qtiOtherBuild(q)) other = true;
              whenStr = qtiMetaWhen(whenStr, qtiOnlyTime);  // 保留全量的时间，QTI 部分另标
            }
            gpuc.set(txt);
            gpucRaw = txt;
            gpuc.setMeta(whenStr, other);
          }
        } else {
          // 没有全量：只有 QTI 单项的话也放进摘要（只有 QTI 一块有内容）
          String q = latestQtiOnly(0);
          if (q != null) {
            String txt = GpuVerdict.G0c.mergeQtiOnly("", q);
            String curFp = GpuVerdict.hex8(String.valueOf(Build.FINGERPRINT).hashCode());
            GpuVerdict.Rec qb = GpuVerdict.parse(q).get("dev.build");
            gpuc.set(txt);
            gpucRaw = txt;
            gpuc.setMeta(stamp(qtiOnlyTime), qb != null && !qb.get("fp_hash").isEmpty() && !qb.get("fp_hash").equals(curFp));
          }
        }
      }
      return gpuc.section(budget);
    } catch (Throwable e) {
      return null;
    }
  }

  /** 摘要里「GPU 直通探路」一段；这次运行里没测过就读最近一份 gpu-probe-*.txt（7 天内，只读一次） */
  private String gpuSection() {
    return gpuSection(LogDigest.GPU_BUDGET);
  }

  private String gpuSection(int budget) {
    try {
      if (gpu.isEmpty() && !gpuLoaded) {
        gpuLoaded = true;
        File[] fs = new File(ctx.getFilesDir(), "logs").listFiles((d, n) -> n.startsWith("gpu-probe-") && n.endsWith(".txt"));
        if (fs != null && fs.length > 0) {
          Arrays.sort(fs, (a, b) -> b.getName().compareTo(a.getName()));
          File f = fs[0];
          if (f.length() <= 160 * 1024 && System.currentTimeMillis() - f.lastModified() < 7L * 24 * 3600 * 1000) {
            byte[] buf = new byte[(int) f.length()];
            try (InputStream in = new java.io.FileInputStream(f)) {
              int n = 0, k;
              while (n < buf.length && (k = in.read(buf, n, buf.length - n)) > 0) n += k;
            }
            String txt = new String(buf, StandardCharsets.UTF_8);
            gpu.set(txt);
            String curFp = GpuVerdict.hex8(String.valueOf(Build.FINGERPRINT).hashCode());
            GpuVerdict.Rec bld = GpuVerdict.parse(txt).get("dev.build");
            boolean other = bld != null && !bld.get("fp_hash").isEmpty() && !bld.get("fp_hash").equals(curFp);
            gpu.setMeta(stamp(f.lastModified()), other);
          }
        }
      }
      return gpu.section(budget);
    } catch (Throwable e) {
      return null;
    }
  }

  private static String stamp(long ms) {
    return new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(new java.util.Date(ms));
  }

  private static String fmtNs(double v) {
    if (v >= 1e6) return String.format(Locale.ROOT, "%.2f ms", v / 1e6);
    if (v >= 1e4) return String.format(Locale.ROOT, "%.1f µs", v / 1e3);
    return String.format(Locale.ROOT, "%.0f ns", v);
  }
}
