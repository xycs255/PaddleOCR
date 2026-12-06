package com.xycs.vmbench;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.io.Writer;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * 虚拟安卓：在用户态内核（libumlandroid.so）里启动 Android 14，暂时没有图形界面。
 *
 * <p>输出是虚拟机的控制台：内核日志 + Android init 的日志；启动后控制台上有一个 shell（userdebug 镜像的
 * console 服务），下面的输入框可以往里敲命令，比如 getprop sys.boot_completed。
 */
public class AndroidVmActivity extends Activity {
  private static final int MAX_LOG_CHARS = 300_000;
  private static final long USERDATA_BYTES = 8L << 30;
  // 客户机屏幕（渲染器报给 SurfaceFlinger 的尺寸）：「设置」里选。渲染器每个 App 进程只按第一次的尺寸起，
  // 改了分辨率要重开 App；DPI 是开机参数，下次开机就生效
  private static final int[][] RES_CHOICES = {{720, 1280}, {1080, 1920}, {1080, 2340}};
  private static final int[] DPI_CHOICES = {0, 240, 320, 400, 480};  // 0 = 按分辨率（宽 360dp）
  private int guestW = 720, guestH = 1280;
  // 开发者选项里「同址模式测试」打开时加的开机参数
  private static final String COHOST_TEST_ARGS = "kimage=shared cohost_layout=1 cohost_test=20 cohost_exec=2";

  private final Handler ui = new Handler(Looper.getMainLooper());
  private final StringBuilder log = new StringBuilder();
  private final StringBuilder pending = new StringBuilder();
  /** 这次开机最前面一段（内核启动、同址测试的输出都在这里），日志太长被裁掉时复制 / 分享仍带上。 */
  private final StringBuilder bootHead = new StringBuilder();
  private static final int BOOT_HEAD_CHARS = 40_000;
  /** 关键行：不管在日志哪里出现都留下来，复制时放在最前面。 */
  private final StringBuilder keyLines = new StringBuilder();
  private static final java.util.regex.Pattern KEY_LINE = java.util.regex.Pattern.compile(
      "cohost_test|cohost-hello|cohost: |Calibrating delay loop|sys\\.boot_completed=1\\) from \\(/system/etc/init/hw|Co-hosted layout|Address space|Kernel image shared|Kernel command line|Kernel panic|BUG:|Oops");
  private TextView out;
  private TextView status;
  private volatile int stage;
  private volatile int zygoteDeaths;
  private volatile int sfDeaths;
  private volatile double stageAt;
  private ScrollView scroll;
  private FrameLayout screenBox;
  private Button download, boot;
  // 界面（v61 重做）：配色和控件样式在 Ui 里
  private Ui u;
  private TextView subtitle, sysValue, tabScreen, tabLog;
  /** 内核编译时的 CONFIG_NR_CPUS */
  private static final int KERNEL_MAX_CPUS = 8;
  private LinearLayout setupCard, statusRow, sysRow;
  private android.view.View statusDot;
  private FrameLayout area;
  private int baseUiFlags;
  private EditText input;
  private AndroidImage image;
  // 导入的系统（GSI）：只换 system 分区，vendor 等仍用原版的。useGsi 记在 SharedPreferences 里
  private SystemImport gsi;
  private boolean useGsi;
  private static final int REQ_IMPORT_SYS = 43;
  private static final String PREFS = "vm";
  private TextView title;
  private volatile Process vm;
  private volatile Writer console;
  private volatile boolean busy;
  private volatile boolean stopping;
  private int ncpus = 4;
  private TextView statusDetail, cfgValue;
  private LinearLayout cfgRow, ctlRow;
  private Button restartBtn, settingsBtn, smoothBtn;
  /** 按了「关机」：等安卓自己关；再按一次（按钮变成「强制停止」）直接结束进程 */
  private volatile boolean shuttingDown;
  private volatile long vmStartedAt;
  private volatile int vmPid;
  /** 内核补丁 0009（system_server 能把应用线程挪进 top-app 等分组）开关，用来对比流畅度 */
  // 显卡通道非阻塞读也睡着等数据（内核补丁 0013，开机参数 gfpipe_nonblock_wait），关掉可对比旧的空转行为
  /** 测流畅度时顺便用 atrace 记录调度、定时器和各进程的跟踪段（会拖慢一些，默认关） */
  private boolean trace = false;
  /** 渲染器异步交换/异步合成（v44）。渲染器每个 App 进程只初始化一次，改了要把 App 划掉重开才生效 */
  // 图形模式（v46）：0 = 异步 + 省掉 glBufferData 回话，1 = 异步，2 = 同步
  private int gfxMode = 0;
  private static final String[] GFX_MODE_BTN = {"图形：省往返", "图形：异步", "图形：同步"};
  private static final String[] GFX_MODE_DESC = {"异步交换、异步合成、glBufferData 不等回话", "异步交换、异步合成", "同步交换、同步合成"};
  // 测流畅度：准备命令跑完（控制台出现开始标记）才开始 10 秒计时
  private volatile Runnable swipeStart;
  /**
   * 测流畅度时由 App 自己滑（v47）：每次手势一样（横向翻页 300 ms、停 450 ms、反方向再来），
   * 结果才能直接比较。v46 两次手动测里桌面有 2.2 秒和 4.6 秒没在滑，帧数差一大截却不是因为变慢。
   */
  private boolean autoSwipe = true;
  // 导入 APK：手机上选的 APK 拷进这个目录，虚拟机里用 hostfs 挂到 /mnt/vmshare 再 pm install。
  // 内核参数 hostfs=<这个目录> 把虚拟机能挂的主机路径限定在这里，看不到 App 的其他文件
  private static final int REQ_IMPORT_APK = 42;
  private static final String IMPORT_NAME = "import.apk";
  private static final String IMPORT_MARK = "==导入结束==";
  private Button importBtn;
  private Button ksuBtn;
  // KernelSU（LKM）：控制台里跑的安装命令，结果靠这两个标记认（$(echo …) 拆开写，回显的命令行本身不含标记）
  private static final String KSU_MARK = "==KSU结束==";
  private static final String KSU_FLASHED = "==刷入成功==";
  private volatile boolean ksuBusy;
  private volatile boolean ksuRebootAfter;
  // 测速（M0 基准）：同一个程序 libvmperf.so 先在手机上跑，再放进虚拟机跑，对比每项的倍数
  private static final String PERF_MARK = "==测速结束==";
  private volatile boolean perfBusy;
  private volatile int perfSeq;
  private final java.util.Map<String, String[]> perfVm = new java.util.LinkedHashMap<>();
  private final StringBuilder perfStats = new StringBuilder();
  private java.util.Map<String, String[]> perfHost = new java.util.LinkedHashMap<>();
  // 全屏：只留虚拟机画面，藏掉标题、按钮、日志和手机自己的状态栏、导航栏
  private boolean fullscreen;
  private LinearLayout rootView, keysRow;
  private android.view.View[] chrome;
  private Button exitFull;
  // 安卓 13 起返回手势走 OnBackInvokedCallback（目标 SDK 36 的 App 在安卓 16 上不再调用 onBackPressed）
  private Object backCallback;
  private volatile boolean importing;
  private volatile int importSeq;
  private volatile boolean swiping;
  private Writer logFile;

  @Override
  protected void onCreate(Bundle state) {
    u = new Ui(this);
    setTheme(u.dark ? android.R.style.Theme_Material_NoActionBar : android.R.style.Theme_Material_Light_NoActionBar);
    super.onCreate(state);
    image = new AndroidImage(new File(getFilesDir(), "android14"));
    gsi = new SystemImport(new File(getFilesDir(), "gsi"));
    useGsi = getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean("useGsi", false) && gsi.ready();
    ncpus = prefs().getInt("ncpus", 4);
    int[] res = RES_CHOICES[Math.min(prefs().getInt("res", 0), RES_CHOICES.length - 1)];
    // 渲染器已经按别的尺寸起了（这个进程里开过机）：画面得跟渲染器一致，新尺寸等重开 App
    guestW = VmGfx.startedWidth != 0 ? VmGfx.startedWidth : res[0];
    guestH = VmGfx.startedWidth != 0 ? VmGfx.startedHeight : res[1];
    android.view.Window win = getWindow();
    win.setStatusBarColor(u.bg);
    win.setNavigationBarColor(u.bg);
    if (!u.dark) {
      baseUiFlags = android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
          | (Build.VERSION.SDK_INT >= 26 ? android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR : 0);
      win.getDecorView().setSystemUiVisibility(baseUiFlags);
    }

    LinearLayout root = new LinearLayout(this);
    rootView = root;
    root.setOrientation(LinearLayout.VERTICAL);
    root.setBackgroundColor(u.bg);
    // 边距 = 自己的留白 + 系统栏（不用 fitsSystemWindows：它会把 setPadding 整个换成系统栏的大小）；全屏时都不要
    root.setOnApplyWindowInsetsListener((v, ins) -> {
      if (fullscreen) v.setPadding(0, 0, 0, 0);
      else v.setPadding(dp(16) + ins.getSystemWindowInsetLeft(), dp(8) + ins.getSystemWindowInsetTop(),
          dp(16) + ins.getSystemWindowInsetRight(), dp(12) + ins.getSystemWindowInsetBottom());
      return ins.consumeSystemWindowInsets();
    });

    // ---- 标题栏：名字、当前系统和核数、右上角「更多」 ----
    LinearLayout header = new LinearLayout(this);
    header.setGravity(Gravity.CENTER_VERTICAL);
    LinearLayout titles = new LinearLayout(this);
    titles.setOrientation(LinearLayout.VERTICAL);
    title = u.text("虚拟安卓", 24, u.text, true);
    subtitle = u.text("", 13, u.text2, false);
    titles.addView(title);
    titles.addView(subtitle);
    header.addView(titles, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    Ui.Icon more = new Ui.Icon(this, Ui.Icon.MORE, u.text);
    more.setBackground(u.ripple(u.round(0, 100), 100));
    more.setContentDescription("更多");
    more.setOnClickListener(this::moreMenu);
    header.addView(more, new LinearLayout.LayoutParams(dp(44), dp(44)));
    root.addView(header, margins(0, 0, 0, 10));

    // ---- 第一次使用：还没下载系统时显示 ----
    setupCard = u.card();
    setupCard.addView(u.text("第一次使用", 17, u.text, true));
    TextView steps = u.text("① 下载 Google 官方的 Android 14 模拟器镜像（705 MB，拆包后约占 1.5 GB）\n"
        + "② 开发者选项里打开「停用子进程限制」——虚拟机里每个进程都是这个 App 的子进程，系统默认超过 32 个就杀\n"
        + "③ 启动时插电、别锁屏、别切走", 14, u.text2, false);
    steps.setLineSpacing(dp(3), 1f);
    setupCard.addView(steps, margins(0, 8, 0, 0));
    download = u.button("下载系统", Ui.FILLED);
    setupCard.addView(download, margins(0, 14, 0, 0));
    root.addView(setupCard, margins(0, 0, 0, 12));

    // ---- 状态卡片：状态灯、系统、处理器、启动/停止 ----
    LinearLayout card = u.card();
    statusRow = new LinearLayout(this);
    statusRow.setGravity(Gravity.CENTER_VERTICAL);
    statusRow.setPadding(dp(12), dp(10), dp(12), dp(10));
    statusDot = new android.view.View(this);
    statusRow.addView(statusDot, new LinearLayout.LayoutParams(dp(10), dp(10)));
    status = u.text("未启动", 15, u.text, true);
    LinearLayout.LayoutParams stl = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
    stl.setMarginStart(dp(10));
    statusRow.addView(status, stl);
    card.addView(statusRow);
    statusDetail = u.text("", 13, u.text2, false);
    statusDetail.setPadding(dp(12), dp(6), dp(12), 0);
    statusDetail.setVisibility(android.view.View.GONE);
    card.addView(statusDetail);

    sysRow = new LinearLayout(this);
    sysRow.setGravity(Gravity.CENTER_VERTICAL);
    sysRow.setPadding(dp(4), dp(12), 0, dp(12));
    sysRow.setBackground(u.ripple(u.round(0, 12), 12));
    sysRow.addView(u.text("系统", 14, u.text2, false), new LinearLayout.LayoutParams(dp(64), ViewGroup.LayoutParams.WRAP_CONTENT));
    sysValue = u.text("", 15, u.text, true);
    sysValue.setSingleLine(true);
    sysValue.setEllipsize(TextUtils.TruncateAt.MIDDLE);
    sysRow.addView(sysValue, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    sysRow.addView(u.text("更换", 14, u.primary, true));
    sysRow.addView(new Ui.Icon(this, Ui.Icon.CHEVRON, u.primary), new LinearLayout.LayoutParams(dp(20), dp(20)));
    card.addView(sysRow, margins(0, 6, 0, 0));

    // 配置（核数、内存、屏幕）：一行摘要，点了进「设置」
    cfgRow = new LinearLayout(this);
    cfgRow.setGravity(Gravity.CENTER_VERTICAL);
    cfgRow.setPadding(dp(4), dp(12), 0, dp(12));
    cfgRow.setBackground(u.ripple(u.round(0, 12), 12));
    cfgRow.addView(u.text("配置", 14, u.text2, false), new LinearLayout.LayoutParams(dp(64), ViewGroup.LayoutParams.WRAP_CONTENT));
    cfgValue = u.text("", 15, u.text, true);
    cfgValue.setSingleLine(true);
    cfgValue.setEllipsize(TextUtils.TruncateAt.END);
    cfgRow.addView(cfgValue, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    cfgRow.addView(u.text("设置", 14, u.primary, true));
    cfgRow.addView(new Ui.Icon(this, Ui.Icon.CHEVRON, u.primary), new LinearLayout.LayoutParams(dp(20), dp(20)));
    card.addView(cfgRow);

    // 没运行：「启动安卓」；运行中：「重启」「关机」，按过关机后变成「强制停止」
    ctlRow = new LinearLayout(this);
    restartBtn = u.button("重启", Ui.TONAL);
    restartBtn.setTextSize(16);
    restartBtn.setPadding(dp(14), dp(13), dp(14), dp(13));
    boot = u.button("启动安卓", Ui.FILLED);
    LinearLayout.LayoutParams rl = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
    rl.setMarginEnd(dp(8));
    ctlRow.addView(restartBtn, rl);
    ctlRow.addView(boot, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    card.addView(ctlRow, margins(0, 14, 0, 0));
    root.addView(card, margins(0, 0, 0, 12));

    // ---- 工具：导入 APK、KernelSU、测速 ----
    LinearLayout tools = new LinearLayout(this);
    importBtn = u.button("导入 APK", Ui.TONAL);
    ksuBtn = u.button("KernelSU", Ui.TONAL);
    settingsBtn = u.button("设置", Ui.TONAL);
    Button[] tb = {importBtn, ksuBtn, settingsBtn};
    for (int i = 0; i < tb.length; i++) {
      LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
      if (i > 0) lp.setMarginStart(dp(8));
      tools.addView(tb[i], lp);
    }
    root.addView(tools, margins(0, 0, 0, 12));

    // ---- 画面 / 日志 ----
    LinearLayout tabs = segTrack();
    tabScreen = seg("画面");
    tabLog = seg("日志");
    tabs.addView(tabScreen, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    tabs.addView(tabLog, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    tabScreen.setOnClickListener(v -> showScreen(true));
    tabLog.setOnClickListener(v -> showScreen(false));
    root.addView(tabs, margins(0, 0, 0, 8));

    out = new TextView(this);
    out.setTypeface(Typeface.MONOSPACE);
    out.setTextSize(10);
    out.setTextColor(u.termText);
    out.setTextIsSelectable(true);
    out.setGravity(Gravity.START);
    out.setPadding(dp(12), dp(10), dp(12), dp(10));
    HorizontalScrollView hs = new HorizontalScrollView(this);
    hs.setHorizontalScrollBarEnabled(false);
    hs.addView(out);
    scroll = new ScrollView(this);
    scroll.addView(hs);
    // 日志和屏幕叠在同一块区域，上面的「画面 / 日志」切换
    area = new FrameLayout(this);
    area.setBackground(termBox());
    area.setClipToOutline(true);
    area.addView(scroll, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    screenBox = new FrameLayout(this);
    screenBox.setBackgroundColor(0xFF000000);
    // 屏幕 + 下面一排虚拟机的按键（镜像里的桌面没有导航栏时也能返回、回主页）
    LinearLayout screenCol = new LinearLayout(this);
    screenCol.setOrientation(LinearLayout.VERTICAL);
    FrameLayout screenHolder = new FrameLayout(this);
    screenHolder.addView(new VmScreen(this, guestW, guestH),
        new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
    screenCol.addView(screenHolder, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
    LinearLayout keys = new LinearLayout(this);
    keysRow = keys;
    keys.setGravity(Gravity.CENTER_VERTICAL);
    keys.setBackgroundColor(u.keyBar);
    keys.setPadding(dp(4), dp(2), dp(4), dp(2));
    int[] icons = {Ui.Icon.BACK, Ui.Icon.HOME, Ui.Icon.RECENT, Ui.Icon.POWER};
    int[] keyCodes = {VmScreen.KEY_BACK, VmScreen.KEY_HOMEPAGE, VmScreen.KEY_APPSELECT, VmScreen.KEY_POWER};
    String[] keyNames = {"返回", "主页", "最近任务", "电源"};
    for (int i = 0; i < icons.length; i++) {
      Ui.Icon k = new Ui.Icon(this, icons[i], u.keyFg);
      k.setContentDescription(keyNames[i]);
      k.setBackground(u.ripple(u.round(0, 100), 100));
      int code = keyCodes[i];
      k.setOnClickListener(v -> VmScreen.pressKey(code));
      keys.addView(k, new LinearLayout.LayoutParams(0, dp(44), 1f));
    }
    // 测流畅度：开发者选项里打开才显示
    Button smooth = u.button("测流畅度", Ui.PLAIN);
    smoothBtn = smooth;
    smooth.setTextColor(u.keyFg);
    smooth.setTextSize(13);
    smooth.setOnClickListener(v -> measureSmoothness((Button) v));
    smooth.setVisibility(prefs().getBoolean("smoothBtn", false) ? android.view.View.VISIBLE : android.view.View.GONE);
    keys.addView(smooth, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)));
    Ui.Icon full = new Ui.Icon(this, Ui.Icon.FULL, u.keyFg);
    full.setContentDescription("全屏");
    full.setBackground(u.ripple(u.round(0, 100), 100));
    full.setOnClickListener(v -> setFullscreen(true));
    keys.addView(full, new LinearLayout.LayoutParams(dp(48), dp(44)));
    screenCol.addView(keys);
    screenBox.addView(screenCol, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    // 全屏时右上角一个半透明的小按钮退出（手机的返回手势也能退出）
    exitFull = new Button(this);
    exitFull.setText("退出全屏");
    exitFull.setAllCaps(false);
    exitFull.setTextSize(12);
    exitFull.setTextColor(0xFFFFFFFF);
    exitFull.setStateListAnimator(null);
    exitFull.setBackground(u.round(0x66000000, 100));
    exitFull.setMinHeight(0);
    exitFull.setMinimumHeight(0);
    exitFull.setPadding(dp(12), dp(6), dp(12), dp(6));
    exitFull.setVisibility(android.view.View.GONE);
    exitFull.setOnClickListener(v -> setFullscreen(false));
    FrameLayout.LayoutParams efl = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        Gravity.TOP | Gravity.END);
    efl.setMargins(0, dp(8), dp(8), 0);
    screenBox.addView(exitFull, efl);
    screenBox.setVisibility(android.view.View.GONE);
    area.addView(screenBox, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    root.addView(area, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

    // ---- 控制台命令 ----
    LinearLayout row3 = new LinearLayout(this);
    row3.setGravity(Gravity.CENTER_VERTICAL);
    row3.setBackground(u.dark ? u.round(u.surface, 100) : u.outlined(u.surface, u.outline, 100));
    row3.setPadding(dp(16), dp(4), dp(4), dp(4));
    TextView prompt = u.text("$", 15, u.primary, true);
    prompt.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
    row3.addView(prompt);
    input = new EditText(this);
    input.setHint("控制台命令");
    input.setHintTextColor(u.text2);
    input.setTextColor(u.text);
    input.setTextSize(14);
    input.setBackground(null);
    input.setPadding(dp(10), dp(8), dp(8), dp(8));
    input.setSingleLine(true);
    input.setTypeface(Typeface.MONOSPACE);
    input.setImeOptions(EditorInfo.IME_ACTION_SEND);
    row3.addView(input, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    Ui.Icon send = new Ui.Icon(this, Ui.Icon.SEND, u.onPrimary);
    send.setContentDescription("发送");
    send.setBackground(u.ripple(u.round(u.primary, 100), 100));
    row3.addView(send, new LinearLayout.LayoutParams(dp(40), dp(40)));
    root.addView(row3, margins(0, 10, 0, 0));
    setContentView(root);
    chrome = new android.view.View[] {header, setupCard, card, tools, tabs, row3};

    download.setOnClickListener(v -> install());
    sysRow.setOnClickListener(v -> systemMenu());
    cfgRow.setOnClickListener(v -> settingsPage());
    boot.setOnClickListener(v -> {
      if (vm == null) startVm();
      else if (shuttingDown) stopVm();
      else shutdownVm();
    });
    restartBtn.setOnClickListener(v -> restartVm());
    send.setOnClickListener(v -> sendCommand());
    importBtn.setOnClickListener(v -> pickApk());
    ksuBtn.setOnClickListener(v -> ksuMenu());
    settingsBtn.setOnClickListener(v -> settingsPage());
    input.setOnEditorActionListener((v, id, ev) -> {
      sendCommand();
      return true;
    });
    showStatus("未启动", Ui.IDLE);
    showScreen(false);
    refresh();
    append(image.ready() ? "系统已下载，可以启动。" : "还没下载系统。");
  }

  /** 日志框：深色终端；深色模式下加一圈描边，不然和背景分不开 */
  private android.graphics.drawable.Drawable termBox() {
    return u.dark ? u.outlined(u.termBg, u.outline, 16) : u.round(u.termBg, 16);
  }

  private LinearLayout.LayoutParams margins(int l, int t, int r, int b) {
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    lp.setMargins(dp(l), dp(t), dp(r), dp(b));
    return lp;
  }

  /** 分段选择器的底槽 */
  private LinearLayout segTrack() {
    LinearLayout l = new LinearLayout(this);
    l.setBackground(u.round(u.dark ? u.surfaceHi : 0xFFE6EAF0, 100));
    l.setPadding(dp(3), dp(3), dp(3), dp(3));
    return l;
  }

  private TextView seg(String s) {
    TextView t = u.text(s, 14, u.text2, true);
    t.setGravity(Gravity.CENTER);
    t.setPadding(0, dp(7), 0, dp(7));
    return t;
  }

  private void segSelect(TextView t, boolean on, boolean enabled) {
    t.setBackground(on ? u.round(u.dark ? u.primaryContainer : u.surface, 100) : null);
    t.setTextColor(on ? (u.dark ? u.onPrimaryContainer : u.text) : u.text2);
    t.setEnabled(enabled);
    t.setAlpha(enabled || on ? 1f : 0.5f);
  }

  private void moreMenu(android.view.View anchor) {
    android.widget.PopupMenu m = new android.widget.PopupMenu(this, anchor);
    m.getMenu().add(0, 1, 0, "复制日志");
    m.getMenu().add(0, 2, 0, "分享日志");
    m.getMenu().add(0, 3, 0, "设置");
    m.getMenu().add(0, 4, 0, "开发者选项");
    m.getMenu().add(0, 5, 0, "使用说明");
    m.setOnMenuItemClickListener(it -> {
      switch (it.getItemId()) {
        case 1: copyLog(); break;
        case 2: shareLog(); break;
        case 3: settingsPage(); break;
        case 4: devPage(); break;
        default: help(); break;
      }
      return true;
    });
    m.show();
  }

  private void copyLog() {
    if (vm != null) appendGfxLog();  // 运行中也带上渲染器日志（窗口接没接上等）
    ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
    cm.setPrimaryClip(ClipData.newPlainText("android-vm", exportLog()));
    Toast.makeText(this, "已复制（关键行 + 开机前段 + 最后部分）", Toast.LENGTH_SHORT).show();
  }

  private void shareLog() {
    if (vm != null) appendGfxLog();
    Intent i = new Intent(Intent.ACTION_SEND);
    i.setType("text/plain");
    i.putExtra(Intent.EXTRA_TEXT, exportLog());
    startActivity(Intent.createChooser(i, "分享日志"));
  }

  private void help() {
    new AlertDialog.Builder(this).setTitle("使用说明").setMessage(
        "· 第一次先「下载系统」：从 Google 官方下载 Android 14 模拟器镜像（705 MB），手机上拆包后约占 1.5 GB。\n\n"
        + "· 启动前在 开发者选项 里打开「停用子进程限制」（Disable child process restrictions）："
        + "虚拟机里每个进程在手机上都是这个 App 的一个子进程，安卓默认超过 32 个就会被系统杀掉。\n\n"
        + "· 启动时请插电、别锁屏、别切走。出问题时点右上角「⋮ → 分享日志」发过来。\n\n"
        + "· 「日志」页下面的输入框可以敲控制台命令，例如 getprop sys.boot_completed。\n\n"
        + "· 开机完成后「导入 APK」可以把手机上的 APK 装进虚拟机（单个 APK；.xapk/.apks 这类拆分包装不了）。\n\n"
        + "· KernelSU 用 LKM 方式装（支持官方 KernelSU 和 SukiSU Nova 的管理器），点「KernelSU」→「怎么装？」。"
        + "开机过程中连按三下音量下进入安全模式（不加载模块）。\n\n"
        + "· 「系统 → 更换」可以导入别的系统镜像（GSI 的 system.img，支持 .zip / .xz / .gz / 稀疏镜像）换着用，"
        + "vendor 和内核仍用原版的，两个系统的 /data 分开。")
        .setPositiveButton("知道了", null).show();
  }

  /**
   * 同址内核 M1 原型（android/cohost/m1.c）：在手机上直接跑，不用开虚拟机。
   * 比较原生系统调用、同址入口（改写 svc 直接进同进程里的内核）、seccomp 兜底、现在 UML 的跨进程方式各要多久。
   */
  private volatile boolean m1Busy;

  private void m1Run() {
    File bin = new File(getApplicationInfo().nativeLibraryDir, "libcohostm1.so");
    if (!bin.exists()) {
      Toast.makeText(this, "这个 APK 里没有 M1 测试程序", Toast.LENGTH_SHORT).show();
      return;
    }
    if (m1Busy) return;
    m1Busy = true;
    showScreen(false);
    post("同址内核 M1 测试：约 10 秒，这期间别操作");
    new Thread(() -> {
      java.util.Map<String, Double> ns = new java.util.HashMap<>();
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
      String libcF = libc, errF = err;
      boolean okF = ok;
      ui.post(() -> {
        m1Busy = false;
        m1Result(ns, libcF, okF, errF);
      });
    }).start();
  }

  private void m1Result(java.util.Map<String, Double> ns, String libc, boolean ok, String err) {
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
    new AlertDialog.Builder(this).setTitle("同址内核 M1").setMessage(text)
        .setPositiveButton("复制", (d, w) -> {
          ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
          cm.setPrimaryClip(ClipData.newPlainText("m1", "App 版本 " + BuildConfigVersion() + "，" + Build.MANUFACTURER + " "
              + Build.MODEL + "\n" + text));
          Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show();
        })
        .setNegativeButton("关闭", null).show();
  }

  // 同址模式 C0 探路（docs/cohost.md 第 11 节）：libcohostc0.so 逐项输出 PASS / FAIL / 耗时 / 记录值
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

  private void c0Run() {
    File bin = new File(getApplicationInfo().nativeLibraryDir, "libcohostc0.so");
    if (!bin.exists()) {
      Toast.makeText(this, "这个 APK 里没有 C0 探路程序", Toast.LENGTH_SHORT).show();
      return;
    }
    if (m1Busy) return;
    m1Busy = true;
    showScreen(false);
    post("同址模式 C0 探路：约 10 秒，这期间别操作");
    new Thread(() -> {
      java.util.Map<String, String> res = new java.util.LinkedHashMap<>();
      java.util.Map<String, Double> ns = new java.util.HashMap<>();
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
              // 同一项可能先 FAIL 后面又有说明，第一次 FAIL 为准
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
      String errF = err;
      boolean doneF = done;
      ui.post(() -> {
        m1Busy = false;
        c0Result(res, ns, info.toString(), doneF, errF);
      });
    }).start();
  }

  private void c0Result(java.util.Map<String, String> res, java.util.Map<String, Double> ns, String info, boolean done, String err) {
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
    new AlertDialog.Builder(this).setTitle("同址模式 C0 探路").setMessage(text)
        .setPositiveButton("复制", (d, w) -> {
          ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
          cm.setPrimaryClip(ClipData.newPlainText("c0", "App 版本 " + BuildConfigVersion() + "，" + Build.MANUFACTURER + " "
              + Build.MODEL + "\n" + text));
          Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show();
        })
        .setNegativeButton("关闭", null).show();
  }

  private static String fmtNs(double v) {
    if (v >= 1e6) return String.format(Locale.ROOT, "%.2f ms", v / 1e6);
    if (v >= 1e4) return String.format(Locale.ROOT, "%.1f µs", v / 1e3);
    return String.format(Locale.ROOT, "%.0f ns", v);
  }

  /** 调试用的开关：跟踪、测流畅度时自动滑、图形渲染模式 */
  /** 附加内核参数：下次开机时加在内核参数最后（空格分开），比如同址模式测试 kimage=shared cohost_test=20 */
  private String extraArgs() {
    return getSharedPreferences(PREFS, MODE_PRIVATE).getString("extraArgs", "").trim();
  }

  private android.content.SharedPreferences prefs() {
    return getSharedPreferences(PREFS, MODE_PRIVATE);
  }

  /** 这次开机的内存（MB）：设置里选的，或者自动 = 手机内存的 1/4，限在 2–4 GB */
  private long memMb() {
    int m = prefs().getInt("memMb", 0);
    return m > 0 ? m : autoMemMb(totalRamMb());
  }

  /** 自动档：手机内存的 1/3，2–8 GB，按 512 MB 取整 */
  private static long autoMemMb(long total) {
    return Math.min(8192, Math.max(2048, total / 3)) / 512 * 512;
  }

  /** 手机的核心数（含暂时下线的小核），读 /sys/devices/system/cpu/possible，比如「0-7」 */
  private static int hostCores() {
    int n = Runtime.getRuntime().availableProcessors();
    try (BufferedReader r = new BufferedReader(new java.io.FileReader("/sys/devices/system/cpu/possible"))) {
      String l = r.readLine().trim();
      int dash = l.lastIndexOf('-');
      n = Math.max(n, Integer.parseInt(dash >= 0 ? l.substring(dash + 1) : l) + 1);
    } catch (Exception ignored) {
    }
    return n;
  }

  /** 开机用的 DPI：设置里选的，或者按分辨率（宽 360dp，和手机一样的布局） */
  private int guestDpi(int width) {
    int d = prefs().getInt("dpi", 0);
    return d > 0 ? d : width * 320 / 720;
  }

  private static String memText(long mb) {
    return mb % 1024 == 0 ? (mb / 1024) + " GB" : String.format(Locale.ROOT, "%.1f GB", mb / 1024.0);
  }

  // ---- 设置 ----

  private void settingsPage() {
    boolean running = vm != null;
    Page pg = new Page(this, u, "设置");
    pg.dialog.setOnDismissListener(d -> refresh());

    pg.section("虚拟机");
    // 1 核到手机全部核心（内核最多 KERNEL_MAX_CPUS 个）。全给出去时虚拟机和手机自己的渲染、界面抢核，只提醒不拦
    int host = hostCores(), maxCpu = Math.min(host, KERNEL_MAX_CPUS);
    List<Integer> cpuVals = new ArrayList<>();
    for (int c : new int[] {1, 2, 4, 6, 8, 10, 12, 16}) if (c < maxCpu) cpuVals.add(c);
    cpuVals.add(maxCpu);
    String[] cpus = new String[cpuVals.size()];
    int ci = 0;
    for (int i = 0; i < cpus.length; i++) {
      int c = cpuVals.get(i);
      cpus[i] = c + " 核" + (c >= host ? "（全部，手机自己会变卡）" : "");
      if (c <= ncpus) ci = i;
    }
    pg.choice("处理器", "手机有 " + host + " 核；虚拟机能同时用几个", cpus, ci, !running, w -> {
      ncpus = cpuVals.get(w);
      prefs().edit().putInt("ncpus", ncpus).apply();
    });
    // 2 GB 到「手机内存减 3 GB」。虚拟机内存用到才真正占，但安卓会慢慢拿来当缓存，
    // 超过手机内存一半后手机紧张时系统可能直接杀掉 App——标出来，不拦
    long total = totalRamMb(), maxMem = Math.max(2048, (total - 3072) / 1024 * 1024);
    List<String> memItems = new ArrayList<>();
    List<Integer> memVals = new ArrayList<>();
    int mi = 0, curMem = prefs().getInt("memMb", 0);
    memVals.add(0);
    memItems.add("自动（" + memText(autoMemMb(total)) + "）");
    for (int m = 2048; m <= maxMem; m += 1024) {
      if (m == curMem) mi = memVals.size();
      memVals.add(m);
      memItems.add(memText(m) + (m > total / 2 ? "（手机内存紧时可能被杀）" : ""));
    }
    if (curMem > 0 && mi == 0) {  // 以前存的值不在新档位里，照样显示出来
      mi = memVals.size();
      memVals.add(curMem);
      memItems.add(memText(curMem));
    }
    pg.choice("内存", String.format(Locale.ROOT, "手机共 %.1f GB；用到才真正占用", total / 1024.0),
        memItems.toArray(new String[0]), mi, !running, w -> prefs().edit().putInt("memMb", memVals.get(w)).apply());

    pg.section("屏幕");
    String[] res = new String[RES_CHOICES.length];
    for (int i = 0; i < res.length; i++) res[i] = RES_CHOICES[i][0] + " × " + RES_CHOICES[i][1] + (i == 0 ? "（默认，最流畅）" : "");
    int ri = Math.min(prefs().getInt("res", 0), RES_CHOICES.length - 1);
    pg.choice("分辨率", "越高越清楚，也越吃手机 GPU", res, ri, !running, w -> {
      prefs().edit().putInt("res", w).apply();
      int[] want = RES_CHOICES[w];
      if (want[0] != guestW || want[1] != guestH) {
        new AlertDialog.Builder(this).setMessage("分辨率要重开 App 才生效（图形渲染器每次打开 App 只按一种尺寸启动）。现在重开？")
            .setPositiveButton("重开", (d, x) -> relaunch()).setNegativeButton("以后", null).show();
      }
    });
    String[] dpis = new String[DPI_CHOICES.length];
    int di = 0, curDpi = prefs().getInt("dpi", 0);
    for (int i = 0; i < dpis.length; i++) {
      dpis[i] = DPI_CHOICES[i] == 0 ? "自动（" + guestDpi(RES_CHOICES[ri][0]) + "）" : String.valueOf(DPI_CHOICES[i]);
      if (DPI_CHOICES[i] == curDpi) di = i;
    }
    pg.choice("DPI", "越大字和图标越大、一屏放的越少；下次开机生效", dpis, di, !running,
        w -> prefs().edit().putInt("dpi", DPI_CHOICES[w]).apply());

    pg.section("其他");
    pg.toggle("运行时屏幕常亮", "关掉的话锁屏后虚拟机可能被系统限速或杀掉", prefs().getBoolean("keepOn", true), true, c -> {
      prefs().edit().putBoolean("keepOn", c).apply();
      if (vm != null) {
        if (c) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
      }
    });
    pg.toggle("网络", "虚拟机通过手机上网（用户态 NAT）；下次开机生效", prefs().getBoolean("net", true), !running,
        c -> prefs().edit().putBoolean("net", c).apply());
    if (running) pg.note("虚拟机运行中，处理器、内存、屏幕和网络要停下来才能改。");
    pg.show();
  }

  /** 重开 App（换分辨率用）：先停虚拟机，再拉起新的进程 */
  private void relaunch() {
    stopVm();
    Intent i = getPackageManager().getLaunchIntentForPackage(getPackageName());
    if (i == null) i = new Intent(this, AndroidVmActivity.class);
    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
    android.app.PendingIntent pi = android.app.PendingIntent.getActivity(this, 0, i,
        android.app.PendingIntent.FLAG_IMMUTABLE | android.app.PendingIntent.FLAG_CANCEL_CURRENT);
    android.app.AlarmManager am = (android.app.AlarmManager) getSystemService(ALARM_SERVICE);
    am.set(android.app.AlarmManager.RTC, System.currentTimeMillis() + 500, pi);
    finishAffinity();
    System.exit(0);
  }

  // ---- 开发者选项 ----

  private void devPage() {
    boolean running = vm != null;
    Page pg = new Page(this, u, "开发者选项");
    pg.dialog.setOnDismissListener(d -> refresh());

    pg.section("开机参数");
    pg.toggle("同址模式测试", "开机时内核先跑一遍同址模式的自测（" + COHOST_TEST_ARGS + "），结果在日志开头；下次开机生效",
        prefs().getBoolean("cohostTest", false), true, c -> prefs().edit().putBoolean("cohostTest", c).apply());
    TextView[] extraV = new TextView[1];
    extraV[0] = pg.row("附加内核参数", "加在开机参数最后，空格分开；下次开机生效", extraArgs().isEmpty() ? "无" : extraArgs(), v -> {
      EditText e = new EditText(this);
      e.setText(extraArgs());
      e.setHint("例如 loglevel=7");
      e.setSingleLine(false);
      new AlertDialog.Builder(this).setTitle("附加内核参数").setView(e)
          .setPositiveButton("保存", (d, w) -> {
            prefs().edit().putString("extraArgs", e.getText().toString().trim().replaceAll("\\s+", " ")).apply();
            extraV[0].setText(extraArgs().isEmpty() ? "无" : extraArgs());
          })
          .setNeutralButton("清空", (d, w) -> {
            prefs().edit().remove("extraArgs").apply();
            extraV[0].setText("无");
          })
          .setNegativeButton("取消", null).show();
    });

    pg.section("图形");
    String[] modes = new String[GFX_MODE_DESC.length];
    for (int i = 0; i < modes.length; i++) modes[i] = GFX_MODE_BTN[i].replace("图形：", "") + "（" + GFX_MODE_DESC[i] + "）";
    pg.choice("渲染方式", "改了要把 App 从最近任务里划掉重开", modes, gfxMode, !running, w -> {
      gfxMode = w;
      String applied = VmGfx.appliedFeatures();
      if (applied != null && !applied.equals(gfxFeatures()))
        Toast.makeText(this, "渲染器已按另一种方式启动过，要从最近任务里把 App 划掉重开才生效", Toast.LENGTH_LONG).show();
    });

    pg.section("测试");
    pg.row("测速", "同一个程序在手机上和虚拟机里各跑一遍，比倍数（要开机完成）", null, v -> {
      pg.dialog.dismiss();
      perfRun();
    });
    pg.toggle("显示「测流畅度」按钮", "在画面下方的按键栏里", prefs().getBoolean("smoothBtn", false), true, c -> {
      prefs().edit().putBoolean("smoothBtn", c).apply();
      smoothBtn.setVisibility(c ? android.view.View.VISIBLE : android.view.View.GONE);
    });
    pg.choice("测流畅度时", null, new String[] {"App 自己滑（每次一样，好比较）", "我自己滑"}, autoSwipe ? 0 : 1, true,
        w -> autoSwipe = w == 0);
    pg.toggle("测流畅度时记录 atrace", "记调度、定时器和各进程的跟踪段，会拖慢一些", trace, true, c -> trace = c);
    pg.row("同址内核测试（M1）", "约 10 秒，这期间别操作", null, v -> {
      pg.dialog.dismiss();
      m1Run();
    });
    pg.row("同址模式探路（C0）", null, null, v -> {
      pg.dialog.dismiss();
      c0Run();
    });
    pg.show();
  }

  /**
   * 全屏：藏掉 App 自己的界面和手机的状态栏、导航栏，画面按客户机的宽高比放到最大（VmScreen.onMeasure），
   * 用上刘海区域。画面尺寸一变，surfaceChanged 会把新尺寸交给渲染器；触摸坐标按画面大小换算，不用改。
   */
  private void setFullscreen(boolean on) {
    if (fullscreen == on) return;
    fullscreen = on;
    if (on) showScreen(true);
    for (android.view.View v : chrome) v.setVisibility(on ? android.view.View.GONE : android.view.View.VISIBLE);
    area.setBackground(on ? null : termBox());
    area.setClipToOutline(!on);
    keysRow.setVisibility(on ? android.view.View.GONE : android.view.View.VISIBLE);
    exitFull.setVisibility(on ? android.view.View.VISIBLE : android.view.View.GONE);
    // 主题自带的标题栏（「虚拟安卓」）也要藏，不然盖住虚拟机的状态栏
    android.app.ActionBar ab = getActionBar();
    if (ab != null) {
      if (on) ab.hide();
      else ab.show();
    }
    android.view.Window w = getWindow();
    if (Build.VERSION.SDK_INT >= 28) {
      WindowManager.LayoutParams lp = w.getAttributes();
      lp.layoutInDisplayCutoutMode = on ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
          : WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT;
      w.setAttributes(lp);
    }
    if (Build.VERSION.SDK_INT >= 30) {
      w.setDecorFitsSystemWindows(!on);
      android.view.WindowInsetsController c = w.getInsetsController();
      if (c != null) {
        if (on) {
          c.hide(android.view.WindowInsets.Type.systemBars());
          c.setSystemBarsBehavior(android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        } else {
          c.show(android.view.WindowInsets.Type.systemBars());
        }
      }
    } else {
      w.getDecorView().setSystemUiVisibility(on ? (android.view.View.SYSTEM_UI_FLAG_FULLSCREEN
          | android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
          | android.view.View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | android.view.View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
          | android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE) : baseUiFlags);
    }
    rootView.requestApplyInsets();
    if (!on) refresh();  // 「第一次使用」卡片等按状态显示
    if (Build.VERSION.SDK_INT >= 33) {
      android.window.OnBackInvokedDispatcher d = getOnBackInvokedDispatcher();
      if (on) {
        android.window.OnBackInvokedCallback cb = () -> setFullscreen(false);
        backCallback = cb;
        d.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb);
      } else if (backCallback != null) {
        d.unregisterOnBackInvokedCallback((android.window.OnBackInvokedCallback) backCallback);
        backCallback = null;
      }
    }
  }

  /**
   * 虚拟机开着时，手机的音量键转给虚拟机（不调手机音量）：调虚拟机里的音量，
   * 也用于 KernelSU 的安全模式——开机过程中连按三下音量下，这次开机不加载模块。
   */
  @Override
  public boolean dispatchKeyEvent(android.view.KeyEvent e) {
    int code = e.getKeyCode();
    if (vm != null && (code == android.view.KeyEvent.KEYCODE_VOLUME_DOWN || code == android.view.KeyEvent.KEYCODE_VOLUME_UP)) {
      int k = code == android.view.KeyEvent.KEYCODE_VOLUME_DOWN ? VmScreen.KEY_VOLUMEDOWN : VmScreen.KEY_VOLUMEUP;
      if (e.getAction() == android.view.KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) VmScreen.key(k, true);
      else if (e.getAction() == android.view.KeyEvent.ACTION_UP) VmScreen.key(k, false);
      return true;
    }
    return super.dispatchKeyEvent(e);
  }

  @Override
  public void onBackPressed() {
    if (fullscreen) {
      setFullscreen(false);
      return;
    }
    super.onBackPressed();
  }

  private void showScreen(boolean on) {
    if (!on && fullscreen) setFullscreen(false);
    screenBox.setVisibility(on ? android.view.View.VISIBLE : android.view.View.GONE);
    scroll.setVisibility(on ? android.view.View.GONE : android.view.View.VISIBLE);
    segSelect(tabScreen, on, true);
    segSelect(tabLog, !on, true);
  }

  private static String tail(CharSequence s, int n) {
    return s.length() <= n ? s.toString() : s.subSequence(s.length() - n, s.length()).toString();
  }

  private void refresh() {
    boolean running = vm != null;
    int vis = android.view.View.VISIBLE, gone = android.view.View.GONE;
    if (!fullscreen) setupCard.setVisibility(image.ready() ? gone : vis);
    Ui.enable(download, !busy && !running && !image.ready());
    download.setText(busy && !running && !image.ready() ? "下载中…" : "下载系统");
    // 没运行：一个「启动安卓」；运行中：「重启」「关机」，按过关机变成「强制停止」
    boot.setText(!running ? "启动安卓" : shuttingDown ? "强制停止" : "关机");
    u.style(boot, running ? Ui.DANGER : Ui.FILLED);
    Ui.enable(boot, running || (!busy && image.ready() && (!useGsi || gsi.ready())));
    restartBtn.setVisibility(running ? vis : gone);
    Ui.enable(restartBtn, running && !shuttingDown);
    // 运行中系统和配置改不了，收起来省地方，只在标题下面显示
    sysRow.setVisibility(running ? gone : vis);
    cfgRow.setVisibility(running ? gone : vis);
    cfgValue.setText(cfgSummary());
    sysRow.setEnabled(!busy && !running);
    sysRow.setAlpha(busy ? 0.5f : 1f);
    sysValue.setText(useGsi ? gsi.info() : "原版 Android 14");
    subtitle.setText((useGsi ? "导入的系统" : "原版 Android 14") + " · " + cfgSummary() + " · 版本 " + BuildConfigVersion());
    statusDetail.setVisibility(running ? vis : gone);
    if (running) updateDetail();
  }

  /** 「4 核 · 3.7 GB · 720×1280」 */
  private String cfgSummary() {
    int[] r = RES_CHOICES[Math.min(prefs().getInt("res", 0), RES_CHOICES.length - 1)];
    return ncpus + " 核 · " + memText(memMb()) + " · " + r[0] + "×" + r[1];
  }

  /** 状态卡第二行：第几步、运行了多久、占手机多少内存。运行中每秒刷新 */
  private final Runnable detailTick = new Runnable() {
    @Override
    public void run() {
      if (vm == null) return;
      updateDetail();
      ui.postDelayed(this, 1000);
    }
  };

  private void updateDetail() {
    long sec = vmStartedAt == 0 ? 0 : (android.os.SystemClock.elapsedRealtime() - vmStartedAt) / 1000;
    StringBuilder b = new StringBuilder();
    b.append(stage >= STAGES.length - 1 ? "已开机" : "第 " + stage + "/" + (STAGES.length - 1) + " 步");
    b.append(String.format(Locale.ROOT, " · 运行 %d:%02d", sec / 60, sec % 60));
    if (sec >= 3600) b.setLength(0);
    if (sec >= 3600) b.append(stage >= STAGES.length - 1 ? "已开机" : "第 " + stage + "/" + (STAGES.length - 1) + " 步")
        .append(String.format(Locale.ROOT, " · 运行 %d:%02d:%02d", sec / 3600, sec / 60 % 60, sec % 60));
    long rss = vmRssMb();
    if (rss > 0) b.append(" · 占手机内存 ").append(String.format(Locale.ROOT, "%.1f / %s", rss / 1024.0, memText(memMb())));
    statusDetail.setText(b);
  }

  /** 虚拟机内核进程的常驻内存（含共享的客户机内存，就是手机实际给出去的） */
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

  private static int pidOf(Process p) {
    java.util.regex.Matcher m = java.util.regex.Pattern.compile("pid=(\\d+)").matcher(p.toString());
    return m.find() ? Integer.parseInt(m.group(1)) : 0;
  }

  private String gfxFeatures() {
    return gfxFeatures(gfxMode);
  }

  private static String gfxFeatures(int mode) {
    return mode == 0 ? "GlAsyncSwap:enabled,AsyncComposeSupport:enabled,SyncBufferData:disabled"
        : mode == 1 ? "GlAsyncSwap:enabled,AsyncComposeSupport:enabled" : "";
  }

  private int dp(int v) {
    return Math.round(v * getResources().getDisplayMetrics().density);
  }

  /**
   * 滚到最底下。不用 fullScroll：它会把焦点挪到日志上，正在输入框里打的字就没了（键盘的输入跟着焦点走）。
   */
  private void scrollToBottom() {
    scroll.post(() -> scroll.scrollTo(0, Math.max(0, scroll.getChildAt(0).getHeight() - scroll.getHeight())));
  }

  private void append(String line) {
    log.append(line).append('\n');
    keep(line + "\n");
    if (log.length() > MAX_LOG_CHARS * 2) log.delete(0, log.length() - MAX_LOG_CHARS);
    out.setText(tail(log, MAX_LOG_CHARS / 3));
    scrollToBottom();
  }

  /** 后台线程来的输出攒一下，最多每 0.3 秒刷新一次界面（启动时一秒上百行）。 */
  private void post(String line) {
    synchronized (pending) {
      boolean first = pending.length() == 0;
      pending.append(line).append('\n');
      if (!first) return;
    }
    ui.postDelayed(() -> {
      String s;
      synchronized (pending) {
        s = pending.toString();
        pending.setLength(0);
      }
      log.append(s);
      keep(s);
      if (log.length() > MAX_LOG_CHARS * 2) log.delete(0, log.length() - MAX_LOG_CHARS);
      out.setText(tail(log, MAX_LOG_CHARS / 3));
      scrollToBottom();
    }, 300);
  }

  /** 记下开机前段和关键行。 */
  private synchronized void keep(String s) {
    if (bootHead.length() < BOOT_HEAD_CHARS)
      bootHead.append(s, 0, Math.min(s.length(), BOOT_HEAD_CHARS - bootHead.length()));
    if (keyLines.length() > 20_000) return;
    for (String l : s.split("\n")) if (KEY_LINE.matcher(l).find()) keyLines.append(l).append('\n');
  }

  /** 复制 / 分享用的日志：日志太长时，前面先放关键行和开机前段，再放最后的部分。 */
  private synchronized String exportLog() {
    // 日志没被裁过（开头还是开机前段）而且不长：原样给
    String head = bootHead.substring(0, Math.min(200, bootHead.length()));
    if (bootHead.length() == 0 || (log.length() <= 100_000 && log.indexOf(head) == 0)) return tail(log, 100_000);
    return "==关键行==\n" + keyLines + "==开机前段==\n" + bootHead + "\n==最后部分==\n" + tail(log, 80_000);
  }

  // ---- 下载 ----

  private void install() {
    long free = new StatFs(getFilesDir().getPath()).getAvailableBytes();
    if (free < (3L << 30)) {
      append(String.format(Locale.ROOT, "手机剩余空间 %.1f GB，下载和拆包需要约 3 GB。", free / 1e9));
      return;
    }
    busy = true;
    refresh();
    getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    append("开始下载：" + AndroidImage.URL);
    new Thread(() -> {
      String end;
      long t0 = System.nanoTime();
      try {
        final String[] lastStep = {""};
        final long[] lastPct = {-1};
        image.install((what, done, total) -> {
          long pct = total > 0 ? done * 100 / total : 0;
          if (!what.equals(lastStep[0]) || pct / 5 != lastPct[0] / 5) {
            lastStep[0] = what;
            lastPct[0] = pct;
            post(String.format(Locale.ROOT, "%s %d%%（%.0f / %.0f MB）", what, pct, done / 1048576.0, total / 1048576.0));
          }
        });
        StringBuilder sb = new StringBuilder("完成，用时 ");
        sb.append(String.format(Locale.ROOT, "%.0f 秒：", (System.nanoTime() - t0) / 1e9));
        for (String p : AndroidImage.PARTS)
          sb.append(String.format(Locale.ROOT, " %s %.0f MB", p, image.part(p).length() / 1048576.0));
        end = sb.toString();
      } catch (Exception e) {
        end = "失败：" + e.getMessage();
      }
      String e = end;
      ui.post(() -> {
        busy = false;
        append(e);
        refresh();
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
      });
    }).start();
  }

  // ---- 启动 ----

  private void startVm() {
    String libDir = getApplicationInfo().nativeLibraryDir;
    File kernel = new File(libDir, "libumlandroid.so");
    if (!kernel.exists()) {
      append("这个 APK 里没有安卓版内核（编译时没运行 android/build-app.sh）");
      return;
    }
    busy = true;
    refresh();
    log.setLength(0);
    synchronized (this) {
      bootHead.setLength(0);
      keyLines.setLength(0);
    }
    stage = 0;
    zygoteDeaths = 0;
    stopping = false;
    sfDeaths = 0;
    shuttingDown = false;
    vmStartedAt = 0;
    showStatus("启动中：内核", Ui.WORK);
    if (prefs().getBoolean("keepOn", true)) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    new Thread(() -> {
      String end;
      try {
        end = runVm(kernel);
      } catch (Exception e) {
        end = stopping ? "（已手动停止虚拟机）" : "（运行失败：" + e + "）";
      }
      String e = end;
      ui.post(() -> {
        vm = null;
        vmPid = 0;
        console = null;
        boolean again = restartPending;
        restartPending = false;
        shuttingDown = false;
        if (importing) importDone("导入 APK：虚拟机已停止，没装完");
        if (ksuBusy) ksuDone("KSU：虚拟机已停止");
        perfBusy = false;
        if (stopping) showStatus("已停止", Ui.IDLE);
        else if (stage < STAGES.length - 1)
          showStatus("虚拟机已结束，停在：" + STAGES[stage][1] + "（把日志分享过来）", Ui.ERR);
        else showStatus("虚拟机已结束", Ui.IDLE);
        busy = false;
        append(e);
        appendGfxLog();
        append("App 版本 " + BuildConfigVersion() + "，Android " + Build.VERSION.RELEASE + "（API " + Build.VERSION.SDK_INT + "），"
            + Build.MANUFACTURER + " " + Build.MODEL + "，" + Build.HARDWARE);
        refresh();
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        closeLogFile();
        if (again) startVm();
      });
    }).start();
  }

  private String runVm(File kernel) throws Exception {
    File dir = image.dir;
    // init_boot 分区：第一次用 APK 里的原厂镜像建（KernelSU 修补的就是它，见 BootLoader）
    if (BootLoader.ensureInitBoot(this, dir)) post("新建 init_boot 分区（原厂）");
    // /data：一个稀疏的空文件，第一次启动时由安卓自己格式化（fstab 里的 formattable）
    boolean gsiBoot = useGsi && gsi.ready();
    File userdata = gsiBoot ? gsi.userdata() : new File(dir, "userdata.img");
    if (gsiBoot) post("系统：导入的 " + gsi.info() + "（vendor、内核用原版的）");
    if (!userdata.exists()) {
      try (RandomAccessFile f = new RandomAccessFile(userdata, "rw")) {
        f.setLength(USERDATA_BYTES);
      }
      post("新建 /data（" + (USERDATA_BYTES >> 30) + " GB 稀疏文件），第一次启动会格式化");
    }
    // 图形：虚拟机里的显示服务（surfaceflinger）通过 goldfish pipe 用 App 里的渲染器（手机 GPU）
    File gfxLog = new File(getFilesDir(), "vmgfx.log");
    gfxLog.delete();
    String gfxSock = VmGfx.ensureStarted(getCacheDir(), gfxLog, guestW, guestH, gfxFeatures());
    int[] wantRes = RES_CHOICES[Math.min(prefs().getInt("res", 0), RES_CHOICES.length - 1)];
    if (wantRes[0] != guestW || wantRes[1] != guestH)
      post("注意：设置里选的分辨率 " + wantRes[0] + "×" + wantRes[1] + " 要重开 App 才生效，这次还是 " + guestW + "×" + guestH);
    String applied = VmGfx.appliedFeatures();
    int am = 2;
    for (int m = 0; m < 3; m++) if (gfxFeatures(m).equals(applied)) am = m;
    post("渲染器：" + GFX_MODE_DESC[am]
        + (applied != null && !applied.equals(gfxFeatures()) ? "（和按钮不一致：要把 App 划掉重开）" : ""));
    post(gfxSock != null ? "图形渲染器已就绪" : "注意：" + VmGfx.error() + "，图形服务会起不来");
    // 网络：vmnet（用户态 NAT）作为子进程跑，虚拟机的 eth1 经 unix socket 连它
    File netSock = new File(getCacheDir(), "vmnet.sock");
    Process net = null;
    if (prefs().getBoolean("net", true)) net = startNet(new File(kernel.getParentFile(), "libvmnet.so"), netSock);
    else post("网络：设置里关了，虚拟机这次没有网");
    try {
      // 「bootloader」：每次开机从 init_boot 取 ramdisk，拼上 APK 里的 vinit 交给内核。
      // 安卓里重启（比如 KernelSU 刷完要重启）时内核退出码 99（内核参数 reboot_exit），重新取一遍再开机
      File initrd = new File(getFilesDir(), "boot-ramdisk.img");
      int quickReboots = 0;
      while (true) {
        post(BootLoader.prepareInitrd(this, dir, initrd));
        long t0 = System.nanoTime();
        String end = bootKernel(kernel, dir, initrd, userdata, gfxSock, net != null ? netSock : null, gsiBoot);
        if (lastExit != REBOOT_EXIT || stopping) return end;
        post(end);
        // 开机没多久又重启（比如刷坏了、init 出错），连续 3 次就不再自动开，免得一直循环
        if ((System.nanoTime() - t0) / 1e9 < 120 && ++quickReboots >= 3)
          return "（连续 3 次开机不到 2 分钟就重启，停下了。可以在「KSU」里恢复原厂 init_boot 再启动）";
        post("—— 虚拟机里要求重启：重新读 init_boot，再开机 ——");
        stage = 0;
        zygoteDeaths = 0;
        sfDeaths = 0;
        showStatus("重启中：内核", Ui.WORK);
      }
    } finally {
      if (net != null) net.destroy();
    }
  }

  /** 虚拟机进程和渲染器线程在手机上的 nice 值（安卓的 THREAD_PRIORITY_URGENT_DISPLAY，和系统合成线程一样） */
  private static final int VM_HOST_NICE = -8;

  /** 读子进程的 nice（/proc/PID/stat 第 19 项）；java.lang.Process 在安卓上的 toString 带 pid */
  private static String hostNice(Process p) {
    java.util.regex.Matcher m = java.util.regex.Pattern.compile("pid=(\\d+)").matcher(p.toString());
    if (!m.find()) return "?";
    try (BufferedReader r = new BufferedReader(new java.io.FileReader("/proc/" + m.group(1) + "/stat"))) {
      String st = r.readLine();
      String[] f = st.substring(st.lastIndexOf(')') + 2).split(" ");
      return f[16];
    } catch (Exception e) {
      return "?";
    }
  }

  // 虚拟机网卡的 MAC：vmnet 的 DHCP 按它固定分配 192.168.127.2
  private static final String GUEST_MAC = "5a:94:ef:e4:0c:ee";

  /** 启动网络程序，等它建好 socket；没有或失败时返回 null（虚拟机照样启动，只是没网）。 */
  private Process startNet(File exe, File sock) {
    if (!exe.exists()) {
      post("注意：这个 APK 里没有网络程序（libvmnet.so），虚拟机没有网");
      return null;
    }
    sock.delete();
    try {
      ProcessBuilder pb = new ProcessBuilder(exe.getPath(), sock.getPath());
      pb.redirectErrorStream(true);
      Process p = pb.start();
      Thread t = new Thread(() -> {
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
          String line;
          while ((line = r.readLine()) != null) {
            // 一加/OPPO 的系统 libc 解析域名时往 stderr 打调试行（DNS_CACHE: ...），不是 vmnet 的日志
            if (line.isEmpty() || line.startsWith("DNS_CACHE:")) continue;
            String l = "vmnet: " + line;
            writeLog(l);
            post(l);
          }
        } catch (IOException ignored) {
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

  /** 内核参数 reboot_exit：虚拟机里重启时内核以这个退出码结束，App 重新读 init_boot 再开机（内核补丁 0015） */
  private static final int REBOOT_EXIT = 99;
  private volatile int lastExit;

  private String bootKernel(File kernel, File dir, File initrd, File userdata, String gfxSock, File netSock,
      boolean gsiBoot) throws Exception {
    long memMb = memMb();
    List<String> cmd = new ArrayList<>(Arrays.asList(
        kernel.getPath(),
        "mem=" + memMb + "M",
        "ncpus=" + ncpus,
        "initrd=" + initrd.getPath(),
        "reboot_exit"));
    if (gsiBoot) {
      // GSI 的 system 里自带 product 和 system_ext（/product → /system/product），不挂这两个盘。
      // 谷歌官方 GSI 这类 user 版系统，init 不理 androidboot.selinux=permissive、会强制打开 SELinux，
      // 内核参数 selinux_permissive=1 让它保持宽容模式（内核补丁 0018），和原版一样
      cmd.addAll(Arrays.asList(
          "ubd0r=" + gsi.system().getPath(),
          "ubd1r=" + image.part("vendor").getPath(),
          "ubd2r=" + image.part("system_dlkm").getPath(),
          "ubd3=" + userdata.getPath(),
          "ubd4=" + BootLoader.initBoot(dir).getPath(),
          "vm.disks=system,vendor,system_dlkm,userdata,init_boot",
          "selinux_permissive=1"));
    } else {
      cmd.addAll(Arrays.asList(
          "ubd0r=" + image.part("system").getPath(),
          "ubd1r=" + image.part("vendor").getPath(),
          "ubd2r=" + image.part("product").getPath(),
          "ubd3r=" + image.part("system_ext").getPath(),
          "ubd4r=" + image.part("system_dlkm").getPath(),
          "ubd5=" + userdata.getPath(),
          "ubd6=" + BootLoader.initBoot(dir).getPath(),
          "vm.disks=system,vendor,product,system_ext,system_dlkm,userdata,init_boot"));
    }
    cmd.addAll(Arrays.asList(
        "androidboot.hardware=ranchu",
        "androidboot.selinux=permissive",
        "androidboot.logcat=*:S",
        "androidboot.serialno=VM0001",
        "printk.devkmsg=on",
        "con=null",
        "con0=fd:0,fd:1",
        "hostfs=" + shareDir().getPath(),
        "seccomp=on",
        // 屏幕密度：模拟器镜像里没设，安卓按 160 算，720 像素宽就成了 720dp 的「平板」，
        // 桌面显示任务栏、没有导航栏，界面也小。720×1280 用 320（xhdpi，360dp 宽，和模拟器同尺寸的配置一样）
        "vm.prop.ro.sf.lcd_density=" + guestDpi(guestW),
        // 导航栏：模拟器靠这个属性打开（WindowManager 专门给模拟器留的开关，0 = 没有实体键、显示导航栏）
        "vm.prop.qemu.hw.mainkeys=0"));
    if (gfxSock != null) {
      cmd.add("goldfish_pipe=" + gfxSock);
      cmd.add("androidboot.opengles.version=196608");
    }
    if (netSock != null) cmd.add("vec0:transport=bess,dst=" + netSock.getPath() + ",mac=" + GUEST_MAC);
    if (prefs().getBoolean("cohostTest", false)) cmd.addAll(Arrays.asList(COHOST_TEST_ARGS.split(" ")));
    String extra = extraArgs();
    if (!extra.isEmpty()) cmd.addAll(Arrays.asList(extra.split(" ")));
    post("启动：" + TextUtils.join(" ", cmd.subList(1, cmd.size())).replace(dir.getPath() + "/", ""));
    openLogFile();

    ProcessBuilder pb = new ProcessBuilder(cmd);
    pb.redirectErrorStream(true);
    pb.environment().put("TMPDIR", getCacheDir().getPath());
    long t0 = System.nanoTime();
    // 宿主调度优先级：子进程（虚拟机内核的各 CPU 线程、每个客户机进程对应的宿主进程）都继承
    // fork 它的线程的 nice 值，所以只在 start() 前后临时把当前线程调高。手机上虚拟机和渲染器
    // 跟手机自己的后台任务抢 CPU 时，nice 越小分到的时间越多、被唤醒后越早轮到
    int tid = android.os.Process.myTid();
    int oldPrio = android.os.Process.getThreadPriority(tid);
    try {
      android.os.Process.setThreadPriority(VM_HOST_NICE);
    } catch (Exception e) {
      post("注意：调不了虚拟机进程优先级（" + e.getMessage() + "）");
    }
    Process p;
    try {
      p = pb.start();
    } finally {
      try {
        android.os.Process.setThreadPriority(oldPrio);
      } catch (Exception ignored) {
      }
    }
    post("宿主调度优先级：虚拟机进程 nice " + hostNice(p) + "（目标 " + VM_HOST_NICE + "）");
    vm = p;
    vmPid = pidOf(p);
    console = new OutputStreamWriter(p.getOutputStream(), StandardCharsets.UTF_8);
    ui.post(() -> {
      busy = false;
      if (vmStartedAt == 0) vmStartedAt = android.os.SystemClock.elapsedRealtime();
      refresh();
      ui.removeCallbacks(detailTick);
      ui.post(detailTick);
    });
    try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
      String line;
      while ((line = r.readLine()) != null) {
        double s = (System.nanoTime() - t0) / 1e9;
        String l = String.format(Locale.ROOT, "[%6.1f] %s", s, line);
        writeLog(l);
        // SELinux 的 avc 拒绝（permissive 下只是记录）刷屏太多，界面上不显示，日志文件里有
        checkStage(line, s);
        Runnable go = swipeStart;
        if (go != null && line.contains(SWIPE_MARK)) {
          swipeStart = null;
          ui.post(go);
        }
        if (importing) checkImport(line);
        if (ksuBusy) checkKsu(line);
        if (perfBusy) checkPerf(line);
        if (line.contains("avc:  denied")) continue;
        post(l);
      }
    }
    int code = p.waitFor();
    lastExit = code;
    if (code == REBOOT_EXIT) return String.format(Locale.ROOT, "（虚拟机重启，这次运行了 %.1f 秒）", (System.nanoTime() - t0) / 1e9);
    String took = String.format(Locale.ROOT, "（虚拟机结束，运行 %.1f 秒，退出码 %d", (System.nanoTime() - t0) / 1e9, code);
    if (code == 137 || code == 9) took += "：被系统杀掉了，可能是子进程限制没关";
    return took + "）";
  }

  // 启动进度：控制台里出现这些字样，说明走到了对应阶段（init 会把每个动作写进内核日志）
  private static final String[][] STAGES = {
    {"", "内核"},
    {"vinit: 第一阶段开始", "第一阶段：挂载分区"},
    {"init second stage started", "安卓 init 启动"},
    {"started service 'servicemanager'", "servicemanager（进程间通信）"},
    {"Userdata mounted", "/data 已挂载"},
    {"apexd: Activated", "系统模块（APEX）已激活"},
    {"started service 'zygote'", "zygote（Java 层）启动中"},
    {"starting service 'surfaceflinger'", "图形服务启动（用手机 GPU 渲染）"},
    {"starting service 'bootanim'", "图形正常，开机动画（system_server 启动中）"},
    {"sys.boot_completed=1", "安卓启动完成"},
  };

  private void checkStage(String line, double sec) {
    if (line.contains("Service 'surfaceflinger'") && (line.contains("exited") || line.contains("received signal"))) {
      sfDeaths++;
      showStatus("图形服务 surfaceflinger 崩溃了 " + sfDeaths + " 次（每次都会连带重启 zygote），请分享日志", Ui.ERR);
      return;
    }
    if (line.contains("Service 'zygote'") && (line.contains("exited") || line.contains("received signal"))) {
      zygoteDeaths++;
      if (zygoteDeaths <= 3) autoDiagnose();
      if (sfDeaths > 0) return;  // surfaceflinger 崩溃连带的，状态栏已经说了
      showStatus("zygote 退出了 " + zygoteDeaths + " 次，正在重启（停在：" + STAGES[stage][1] + "）", Ui.ERR);
      return;
    }
    if (line.startsWith("reboot: Restarting system")) {
      showStatus("虚拟机重启中……", Ui.WORK);
      return;
    }
    if (line.contains("InitFatalReboot") || line.startsWith("reboot: ")) {
      showStatus("安卓 init 出错要求重启（停在：" + STAGES[stage][1] + "），请分享日志", Ui.ERR);
      return;
    }
    for (int i = STAGES.length - 1; i > stage; i--) {
      if (line.contains(STAGES[i][0])) {
        stage = i;
        stageAt = sec;
        if (STAGES[i][0].contains("bootanim")) send(PROBE_URLS_CMD);
        if (i == STAGES.length - 1) {
          send(PROBE_URLS_CMD);
          showStatus(String.format(Locale.ROOT, "安卓启动完成，用时 %.0f 秒", sec), Ui.OK);
          ui.post(() -> {
            Toast.makeText(this, "虚拟安卓启动完成", Toast.LENGTH_LONG).show();
            showScreen(true);
          });
          ui.postDelayed(this::autoDiagnose, 5000);  // 开机完成也跑一遍，结果在日志里
          // 联网检测（NetworkMonitor）每次要十几秒，开机完成后 30 秒看一次结果
          ui.postDelayed(this::netDiagnose, 30000);
        } else {
          showStatus(String.format(Locale.ROOT, "启动中（%d/%d）：%s，已用 %.0f 秒", i, STAGES.length - 1, STAGES[i][1], sec),
              Ui.WORK);
        }
        return;
      }
    }
  }

  /** 渲染器自己的日志（文件）附在控制台日志后面，分享日志时一起带上。 */
  private void appendGfxLog() {
    File f = new File(getFilesDir(), "vmgfx.log");
    if (!f.exists() || f.length() == 0) return;
    try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
      long len = r.length(), from = Math.max(0, len - 20_000);
      byte[] b = new byte[(int) (len - from)];
      r.seek(from);
      r.readFully(b);
      append("—— 图形渲染器日志 ——");
      append(new String(b, StandardCharsets.UTF_8));
    } catch (Exception e) {
      append("（读图形渲染器日志失败：" + e.getMessage() + "）");
    }
  }

  /** 状态行：文字 + 状态灯（level 是 Ui.IDLE / WORK / OK / ERR，灯和底色跟着变） */
  private void showStatus(String text, int level) {
    ui.post(() -> {
      status.setText(text);
      GradientDrawable dot = new GradientDrawable();
      dot.setShape(GradientDrawable.OVAL);
      dot.setColor(u.stateColor(level));
      statusDot.setBackground(dot);
      statusRow.setBackground(u.round(u.stateTint(level), 12));
    });
  }

  private long totalRamMb() {
    android.app.ActivityManager am = (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
    android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
    am.getMemoryInfo(mi);
    return mi.totalMem >> 20;
  }

  /**
   * zygote 被杀（多半是 system_server 崩溃或看门狗超时）时，自动往控制台敲命令把原因打出来，
   * 这样分享的日志里直接带着 Java 层的崩溃堆栈，不用再让人手动输命令。
   */
  private void autoDiagnose() {
    // 崩溃缓冲区看崩在哪；main/system 里的 E/F 级日志看崩之前报了什么错（各模块的报错大多只打到这里）。
    // 启动镜像：zygote 没加载上 boot image 就会退回 imageless（整个框架解释执行，很慢）；
    send("echo ==自动诊断==; uname -r; getprop sys.boot_completed; "
        + "echo 崩溃次数：$(logcat -d -b crash | grep -c \"Process: \"); "
        + "logcat -d -b crash -v brief | grep -E \"Abort message|>>> |#0[0-9] \" | tail -24; "
        + "echo 启动镜像：; logcat -d | grep -E \"Could not create image space|imageless|Failed to mmap at expected\" | cut -c1-200 | head -4; "
        + "echo 开机动画结束：$(getprop service.bootanim.exit); ls /dev/input; "
        + "logcat -d -b main,system -v brief | grep -E \"^[EF]/\" "
        + "| grep -vE \"E/ashmem|GenerationRegistry|lcd_density|RenderEngineType\" | tail -40; "
        + "echo ==自动诊断结束==");
  }

  /**
   * 安卓默认的联网检测要连 www.google.com（HTTPS），国内连不上，网络会被标成「部分连接」（状态栏带叹号）。
   * 换成国内能访问的地址。安卓每个网络建立时读一次这些设置，设置存在 /data 里：
   * 开机动画阶段就在后台等设置服务起来后写入（网卡要再过二十秒左右才连上），开机完成再写一遍兜底。
   * 后台任务碰终端会被 SIGTTOU 停住（光把输入输出接 /dev/null 还不够，v28 实测仍然 Stopped (tty output)），
   * 所以用 setsid 放进新会话：没有控制终端，就不会被终端停住。
   */
  private static final String PROBE_URLS_CMD =
      "setsid sh -c 'until settings put global captive_portal_http_url http://connectivitycheck.gstatic.cn/generate_204; do sleep 1; done; "
          + "settings put global captive_portal_https_url https://www.google.cn/generate_204; "
          + "settings put global captive_portal_fallback_url http://www.google.cn/generate_204; "
          + "settings put global captive_portal_other_fallback_urls http://connectivitycheck.gstatic.cn/generate_204' </dev/null >/dev/null 2>&1 &";

  private void netDiagnose() {
    // 网卡地址 → 默认网络和它的能力（VALIDATED 表示联网检测通过，PARTIAL_CONNECTIVITY 表示只通了一部分）→ 检测记录。
    // 控制台的 shell 不在 inet 组，不能自己建 socket，所以这里不用 ping/nc 试（会报 unknown host）
    send("echo ==网络诊断==; ip -4 addr show eth1 | grep inet; "
        + "dumpsys connectivity | grep -E \"Active default network\"; "
        + "dumpsys connectivity 2>/dev/null | grep -m1 \"NetworkAgentInfo{\" | grep -oE \"Capabilities: [A-Z_&]*\"; "
        + "logcat -d | grep -E \"NetworkMonitor/\" | grep -E \"PROBE|isCaptivePortal\" | cut -c1-200 | tail -6; "
        + "echo ==网络诊断结束==");
  }

  // 当前在前台的应用包名（取有焦点的窗口）
  private static final String FOCUS_PKG =
      "P=$(dumpsys window 2>/dev/null | grep -m1 mCurrentFocus | sed -E 's/.* u[0-9]+ ([^/} ]+).*/\\1/'); ";
  private static final int MEASURE_SEC = 10;
  /**
   * 把 gfxinfo framestats（每帧各阶段的时间戳，纳秒）按阶段求平均，看一帧的时间花在哪：
   * 起步（输入、等主线程开始）→ 动画 → 布局和录制绘制（主线程）→ 等 RenderThread → 同步和上传纹理
   * → 发绘制指令（GL 指令经 goldfish pipe 送到主机渲染器）→ 交换缓冲（取/送图形缓冲）。
   */
  private static final String FRAMESTATS_AWK =
      "awk -F, '/^Flags,/{for(i=1;i<=NF;i++)c[$i]=i;h=1;next} "
          + "h&&$1==0{v=$c[\"IntendedVsync\"];A=$c[\"AnimationStart\"];P=$c[\"PerformTraversalsStart\"];Q=$c[\"SyncQueued\"];"
          + "S=$c[\"SyncStart\"];I=$c[\"IssueDrawCommandsStart\"];W=$c[\"SwapBuffers\"];F=$c[\"FrameCompleted\"];"
          + "V=$c[\"Vsync\"];H=$c[\"HandleInputStart\"];D=$c[\"DequeueBufferDuration\"];"
          // 有的帧某些时间戳是 0 或对不上（没走完整流程），各段都要在 0～1 秒之间才算
          + "if(v<=0||A<v||P<A||Q<P||S<Q||I<S||W<I||F<W||F-v>1e9){bad++;next}"
          + "n++;a+=A-v;b+=P-A;d+=Q-P;w+=S-Q;y+=I-S;x+=W-I;z+=F-W;"
          + "q+=D;r+=$c[\"QueueBufferDuration\"];t+=F-v;"
          // 起步再拆三段：vsync 信号晚到（主线程收到的帧时间比计划晚）、主线程醒来、处理触摸事件
          + "if(V>=v&&H>=V&&A>=H){k++;g1+=V-v;g2+=H-V;g3+=A-H}"
          // 记下最慢的 3 帧各段耗时，看慢帧卡在哪一段
          + "T=F-v;o=sprintf(\"%.0f ms（起步 %.1f 动画 %.1f 布局绘制 %.1f 等渲染线程 %.1f 同步上传 %.1f 发绘制指令 %.1f 交换缓冲 %.1f 其中取缓冲 %.1f）\","
          + "T/1e6,(A-v)/1e6,(P-A)/1e6,(Q-P)/1e6,(S-Q)/1e6,(I-S)/1e6,(W-I)/1e6,(F-W)/1e6,D/1e6);"
          + "if(T>t1){t3=t2;s3=s2;t2=t1;s2=s1;t1=T;s1=o}else if(T>t2){t3=t2;s3=s2;t2=T;s2=o}else if(T>t3){t3=T;s3=o}} "
          + "END{if(n){m=n*1e6;printf \"逐帧拆分（%d 帧，另有 %d 帧数据不全没算，平均毫秒）：总 %.1f = 起步 %.1f + 动画 %.1f + 布局绘制 %.1f "
          + "+ 等渲染线程 %.1f + 同步上传 %.1f + 发绘制指令 %.1f + 交换缓冲 %.1f（其中取缓冲 %.1f 送缓冲 %.1f）\\n\","
          + "n,bad,t/m,a/m,b/m,d/m,w/m,y/m,x/m,z/m,q/m,r/m;"
          + "if(k)printf \"起步拆分（%d 帧）：vsync 晚到 %.1f + 主线程醒来 %.1f + 处理触摸 %.1f\\n\",k,g1/k/1e6,g2/k/1e6,g3/k/1e6;"
          + "print \"最慢的 3 帧：\";print \" \"s1;print \" \"s2;print \" \"s3}}'";

  /**
   * 调度等待：前台应用主线程、它的 RenderThread、surfaceflinger 主线程在滑动期间的
   * /proc/TID/schedstat（运行时间、在运行队列里等 CPU 的时间、上 CPU 次数，纳秒）。
   * 「平均每次等」大，说明线程被唤醒后要排很久才轮到（虚拟 CPU 被别的线程占着，或者空闲的虚拟 CPU 醒得慢）。
   */
  private static final String SCHED_SNAP =
      "L=$(pidof $P); for t in $L $(grep -lx RenderThread /proc/$L/task/*/comm 2>/dev/null | cut -d/ -f5) $(pidof surfaceflinger) $(grep -lx gfpiped /proc/[0-9]*/comm 2>/dev/null | cut -d/ -f3); "
          + "do echo $t $(cat /proc/$t/comm) $(cat /proc/$t/schedstat); done";
  private static final String SCHED_DIFF =
      "echo 调度等待（滑动期间）：; while read t c a w n; do echo $t $c $(cat /proc/$t/schedstat 2>/dev/null); done "
          + "< /data/local/tmp/vmsched0 > /data/local/tmp/vmsched1; "
          + "awk 'NR==FNR{a[$1]=$3;w[$1]=$4;n[$1]=$5;next} ($1 in a)&&NF>=5{da=($3-a[$1])/1e6;dw=($4-w[$1])/1e6;dn=$5-n[$1];"
          + "printf \" %s：运行 %.0f ms，排队等 CPU %.0f ms，上 CPU %d 次，平均每次等 %.2f ms\\n\",$2,da,dw,dn,dn?dw/dn:0}' "
          + "/data/local/tmp/vmsched0 /data/local/tmp/vmsched1; ";

  /**
   * 详细调度统计（v39）：用 su 打开 schedstats，把被测的三个线程的 /proc/TID/sched 清零，
   * 并记下所有线程的 schedstat。测完打印三个线程单次最长的排队、阻塞、连续运行，
   * 以及滑动期间全系统跑得最多、排队最久的线程，找 100 ms 以上的卡顿是谁造成的。
   */
  private static final String SCHED_DETAIL_START =
      "su 0 rm -f /data/local/tmp/vmall0 /data/local/tmp/vmall1 /data/local/tmp/vmcomm; "
          + "su 0 sh -c 'echo 1 > /proc/sys/kernel/sched_schedstats; for t in $(cut -d\" \" -f1 /data/local/tmp/vmsched0); do echo 0 > /proc/$t/sched; done; grep -H \"\" /proc/[0-9]*/task/*/schedstat' > /data/local/tmp/vmall0; ";
  /** 控制台出现这一行，说明准备命令跑完了。命令里写成 $(echo …) 拼出来，回显的命令行本身不会匹配到 */
  private static final String SWIPE_MARK = "==开始滑动==";
  private static final String SCHED_DETAIL_END =
      "su 0 sh -c 'for t in $(cut -d\" \" -f1 /data/local/tmp/vmsched0); do echo \"== $(cat /proc/$t/comm)\"; cat /proc/$t/sched; done' > /data/local/tmp/vmsd 2>/dev/null; echo 单次最长（滑动期间，ms）：; awk '/^== /{if(n)print o;n=$2;o=\" \"n\"：\";next} /sum_block_runtime/{o=o\"阻塞共 \"int($NF)\"，\"} /sleep_max/{o=o\"睡最长 \"int($NF)\"，\"} /block_max/{o=o\"阻塞(D)最长 \"int($NF)\"，\"} /exec_max/{o=o\"一口气运行最长 \"int($NF)\"，\"} /wait_max/{o=o\"排队最长 \"int($NF)\"，\"} /iowait_sum/{o=o\"等IO共 \"int($NF)} END{if(n)print o}' /data/local/tmp/vmsd; "
          + "su 0 sh -c 'grep -H \"\" /proc/[0-9]*/task/*/schedstat' > /data/local/tmp/vmall1; su 0 sh -c 'grep -H \"\" /proc/[0-9]*/task/*/comm' > /data/local/tmp/vmcomm; su 0 sh -c 'echo 0 > /proc/sys/kernel/sched_schedstats'; "
          + "echo 显卡通道（gfpiped，微秒）：; cat /proc/gfpipe_stats; awk 'function k(){split($0,x,\"/\");t=x[5];p=x[3];r=substr($0,index($0,\":\")+1)} FILENAME~/vmcomm/{k();c[t]=r;next} FILENAME~/vmall0/{k();split(r,v,\" \");a[t]=v[1];w[t]=v[2];next} {k();split(r,v,\" \");if((t in a)&&v[2]>=w[t]&&v[2]-w[t]<6e10)printf \"%.0f %.0f %s（%s）\\n\",(v[1]-a[t])/1e6,(v[2]-w[t])/1e6,c[t],c[p]}' /data/local/tmp/vmcomm /data/local/tmp/vmall0 /data/local/tmp/vmall1 > /data/local/tmp/vmtop; echo 滑动期间跑得最多的线程（运行 ms、排队 ms、线程（进程））：; sort -rn /data/local/tmp/vmtop | head -12; echo 排队最久的线程：; sort -k2,2 -rn /data/local/tmp/vmtop | head -6; ";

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
   * 测流畅度：清零前台应用的帧统计，等你在虚拟机里滑 10 秒，再把帧统计、各进程 CPU 占用打到日志里。
   * gfxinfo 是应用自己画每一帧的耗时（主线程 + RenderThread），慢帧多说明虚拟机里 CPU 不够快；
   * 帧耗时正常但看着卡，问题就在显示通道（渲染器、合成、送到手机屏幕）。
   */
  private void measureSmoothness(Button b) {
    if (console == null || stage < STAGES.length - 1) {
      Toast.makeText(this, "等安卓启动完成再测", Toast.LENGTH_SHORT).show();
      return;
    }
    // 滑动期间只记下 /proc/stat 起点。v32 实测滑动时后台跑 top 自己就占了 0.8 个核
    // （虚拟机里每读一个 /proc 文件都是好几次很贵的系统调用），会拖慢被测的桌面，所以 top 改到测完以后。
    // v40 实测开头扫全部线程的 schedstat 要 3 秒多、占一个核（日志里 sh 跑了 908 ms），
    // 所以 v41 先做完这些准备，再清零帧统计、打出开始标记，App 看到标记才开始 10 秒计时。
    send(FOCUS_PKG + SCHED_SNAP + " > /data/local/tmp/vmsched0; " + SCHED_DETAIL_START
        + SCHED_SNAP + " > /data/local/tmp/vmsched0; head -1 /proc/stat > /data/local/tmp/vmcpu0; echo 0 > /proc/gfpipe_stats; "
        + "dumpsys gfxinfo $P reset >/dev/null 2>&1; dumpsys SurfaceFlinger --timestats -clear -enable >/dev/null 2>&1; "
        + (trace ? TRACE_START : "")
        + "echo ==开始$(echo 滑动)==");
    b.setEnabled(false);
    b.setText("准备中");
    Toast.makeText(this, autoSwipe ? "准备中（约 5 秒），之后 App 自己滑 10 秒，别碰虚拟机屏幕"
        : "准备中（约 5 秒），按钮变成「滑动 10」再开始来回滑", Toast.LENGTH_LONG).show();
    Runnable go = () -> startSwipe(b);
    swipeStart = go;
    // 万一没等到标记（比如控制台被别的输出卡住），20 秒后照样开始
    ui.postDelayed(() -> {
      if (swipeStart == go) {
        swipeStart = null;
        go.run();
      }
    }, 20000);
  }

  /** 自动滑动：横向拖 300 ms（每 8 ms 一个点），停 450 ms，换方向再来，直到时间用完。 */
  private void runAutoSwipe(long durationMs) {
    swiping = true;
    Thread t = new Thread(() -> {
      long t0 = android.os.SystemClock.uptimeMillis();
      boolean left = true;
      int gestures = 0;
      try {
        while (swiping && android.os.SystemClock.uptimeMillis() - t0 < durationMs - 400) {
          float from = left ? 0.8f : 0.2f, to = left ? 0.2f : 0.8f, y = 0.45f;
          VmScreen.synthTouch(0, from, y);
          long g0 = android.os.SystemClock.uptimeMillis();
          while (true) {
            Thread.sleep(8);
            long e = android.os.SystemClock.uptimeMillis() - g0;
            if (e >= 300) break;
            VmScreen.synthTouch(1, from + (to - from) * e / 300f, y);
          }
          VmScreen.synthTouch(1, to, y);
          VmScreen.synthTouch(2, to, y);
          gestures++;
          left = !left;
          Thread.sleep(450);
        }
      } catch (InterruptedException ignored) {
        VmScreen.synthTouch(2, 0.5f, 0.45f);
      }
      swiping = false;
      post("自动滑动：" + gestures + " 次翻页手势");
      writeLog("自动滑动：" + gestures + " 次翻页手势");
    }, "auto-swipe");
    t.start();
  }

  private void startSwipe(Button b) {
    VmGfx.stats();  // 清零渲染器统计
    if (autoSwipe) {
      runAutoSwipe(MEASURE_SEC * 1000L);
      Toast.makeText(this, "开始测：App 自动来回翻页 " + MEASURE_SEC + " 秒，别碰屏幕", Toast.LENGTH_SHORT).show();
    } else {
      Toast.makeText(this, "开始测：接下来 " + MEASURE_SEC + " 秒请在虚拟机里来回滑动", Toast.LENGTH_SHORT).show();
    }
    for (int i = MEASURE_SEC; i > 0; i--) {
      int left = i;
      ui.postDelayed(() -> b.setText("滑动 " + left), (MEASURE_SEC - i) * 1000L);
    }
    ui.postDelayed(() -> {
      b.setText("测流畅度");
      b.setEnabled(true);
      boolean tr = trace;
      send((tr ? TRACE_STOP : "") + "echo ==流畅度==; " + FOCUS_PKG + "echo 前台应用：$P，核数 $(nproc)，负载 $(cat /proc/loadavg); "
          // 整机 CPU：滑动这 10 秒里 4 个核忙/闲/等 IO 的比例（/proc/stat 两次之差）
          + "head -1 /proc/stat | cat /data/local/tmp/vmcpu0 - | awk '{u[NR]=$2+$3;s[NR]=$4+$7+$8;i[NR]=$5;o[NR]=$6} "
          + "END{U=u[2]-u[1];S=s[2]-s[1];I=i[2]-i[1];O=o[2]-o[1];T=U+S+I+O;if(T>0)printf \"滑动期间 CPU：用户态 %d%% 内核态 %d%% 空闲 %d%% 等IO %d%%\\n\",U*100/T,S*100/T,I*100/T,O*100/T}'; "
          + "dumpsys gfxinfo $P framestats | " + FRAMESTATS_AWK + "; "
          + SCHED_DIFF
          + SCHED_DETAIL_END
          + "echo 分组修复（内核补丁 0009）：$(cat /sys/module/kernel/parameters/cgroup1_cap_nice_migrate); "
          + "echo 桌面所在的 cgroup：$(grep -E \"cpu,|cpuset|:cpu:\" /proc/$(pidof $P)/cgroup | tr \"\\n\" \" \"); "
          + "echo 调度域（应为 MC，即唤醒时会找空闲的核）：$(grep -m1 ^domain /proc/schedstat | cut -d\" \" -f1-3); "
          + "dumpsys gfxinfo $P | grep -E \"Total frames|Janky frames|percentile|Number (Missed|Slow|Frozen)|HISTOGRAM\" | grep -v GPU | head -12; "
          + "dumpsys SurfaceFlinger --timestats -dump 2>/dev/null | grep -E \"^(totalFrames|missedFrames|clientCompositionFrames|averageFrameDuration|averageRenderEngineTiming|displayOnTime)\" | head -8; "
          // 测完不再滑动时看 4 秒：这时还占着 CPU 的线程就是在空转的服务（top 自己那一行不用管）
          + "echo 停手后 4 秒里占 CPU 最多的线程（找空转的服务）：; top -H -b -d 4 -n 2 -m 10 2>/dev/null | tail -11; "
          + (tr ? TRACE_END : "")
          + "echo ==流畅度结束==");
      String gfx = VmGfx.stats();
      post("渲染器统计（滑动期间）：" + gfx);
      writeLog("渲染器统计（滑动期间）：" + gfx);
      showScreen(false);
      Toast.makeText(this, "可以停手了，正在整理结果（约 10 秒，开了跟踪要再多等半分钟到一分钟），看到「==流畅度结束==」再分享日志", Toast.LENGTH_LONG).show();
    }, MEASURE_SEC * 1000L);
  }

  // ---- KernelSU（LKM 模式）----
  //
  // 内核本身不带 KernelSU，开了模块支持。各家的 kernelsu.ko（官方 KernelSU、SukiSU Nova）按这个内核编好放在 APK 里，
  // 安装方法和真手机一样：管理器修补 init_boot（把 kernelsu.ko 和 ksuinit 放进 ramdisk），刷回 init_boot 分区，重启。
  // App 当 bootloader，开机时读 init_boot（见 BootLoader）。每家模块只认自己家的管理器（包名 + 签名写在模块里）。
  private static final String[][] KSU_FAMILIES = {
    // {模块, 名字, 管理器包名（空格分隔，按顺序找）}。Nova 的模块除了包名，还认所有 SukiSU 官方签名的管理器，
    // 所以老的 SukiSU Ultra（com.sukisu.ultra）和 CI 版（.pr）也用 nova 模块。
    {"official", "官方 KernelSU", "me.weishu.kernelsu"},
    {"nova", "SukiSU（Nova / Ultra）", "com.sukisu.nova com.sukisu.ultra com.sukisu.nova.pr"},
  };
  private static final String MOUNT_SHARE =
      "mkdir -p /mnt/vmshare; grep -q \" /mnt/vmshare hostfs \" /proc/mounts || mount -t hostfs none /mnt/vmshare; ";

  private void ksuMenu() {
    String[] items = {
      "① 准备安装文件：各家 kernelsu.ko 和原厂 init_boot.img 放进虚拟机的 Download/KernelSU",
      "② 刷入 Download 里最新的 kernelsu_patched_*.img，然后重启",
      "一键安装：用虚拟机里已装的管理器自带的 ksud 修补并刷入，然后重启",
      "恢复原厂 init_boot（卸载 KernelSU）",
      "怎么装？",
    };
    new AlertDialog.Builder(this)
        .setTitle("KernelSU（LKM 模式）")
        .setItems(items, (d, which) -> {
          if (which == 0) ksuPrepare();
          else if (which == 1) ksuFlashPatched();
          else if (which == 2) ksuOneClick();
          else if (which == 3) ksuRestore();
          else ksuHelp();
        })
        .show();
  }

  private void ksuHelp() {
    new AlertDialog.Builder(this)
        .setTitle("在虚拟机里装 KernelSU")
        .setMessage("虚拟机的内核是 7.2（不是 GKI 的 KMI），管理器自带的 kernelsu.ko 用不了，要用 App 里按这个内核编好的：\n\n"
            + "1. 用「导入 APK」把管理器装进虚拟机：官方 KernelSU（v3.3.1 前后的版本）或 SukiSU（Nova v3.0.0，老的 Ultra 也行）。\n"
            + "2. 「KSU」→①：把 kernelsu-official.ko、kernelsu-nova.ko 和原厂 init_boot.img 放进虚拟机的 Download/KernelSU。\n"
            + "3. 打开管理器 → 安装 → 「选择 LKM」选对应的 .ko（官方管理器选 official，SukiSU 选 nova）→ 「选择一个文件」选 "
            + "Download/KernelSU/init_boot.img → 修补，生成 Download/kernelsu_patched_….img。\n"
            + "4. 「KSU」→②：刷入并重启。开机后管理器里显示「工作中 · LKM」。\n\n"
            + "省事的做法：装好管理器后直接「KSU」→「一键安装」，用管理器自己的 ksud 修补并刷入（和上面效果一样）。\n\n"
            + "也可以用管理器自己的「直接安装」：安装 → 「选择 LKM」选对应的 .ko → 「直接安装」，装完在管理器里重启。"
            + "不选 .ko 的话管理器会用它自带的 GKI 版 .ko，在这个内核上加载不了（开机正常，只是 KernelSU 不工作）。"
            + "换另一家的管理器时，按同样的步骤刷对应的 .ko。\n"
            + "装坏了开不了机：「KSU」→「恢复原厂 init_boot」。\n\n"
            + "SukiSU 的 KPM（内核模块补丁）：虚拟机内核里自带 KernelPatch，刷 nova 的 .ko 后在 SukiSU 管理器的 KPM 页面直接加载 .kpm。"
            + "「KSU」→①也会把几个示例放进 Download/KernelSU：demo-hello.kpm、demo-syscallhook.kpm（参数 function_pointer_hook 或 inline_hook）、"
            + "demo-inlinehook.kpm、demo-kconfig.kpm，加载后的输出在虚拟机的 dmesg 里。\n"
            + "安全模式：开机过程中按三下手机的音量下键（虚拟机开着时音量键是给虚拟机的），这次开机不加载模块。")
        .setPositiveButton("知道了", null)
        .show();
  }

  private boolean ksuReady(boolean needBoot) {
    if (console == null) {
      Toast.makeText(this, "先启动虚拟机", Toast.LENGTH_SHORT).show();
      return false;
    }
    if (needBoot && stage < STAGES.length - 1) {
      Toast.makeText(this, "等安卓启动完成", Toast.LENGTH_SHORT).show();
      return false;
    }
    if (ksuBusy) {
      Toast.makeText(this, "上一个 KSU 操作还没完", Toast.LENGTH_SHORT).show();
      return false;
    }
    return true;
  }

  /** 把 APK 里的 kernelsu-*.ko 和原厂 init_boot.img 拷进共享目录 ksu/（虚拟机里是 /mnt/vmshare/ksu） */
  private void stageKsuFiles() throws IOException {
    File d = new File(shareDir(), "ksu");
    d.mkdirs();
    d.setReadable(true, false);
    d.setExecutable(true, false);
    for (String[] f : KSU_FAMILIES) {
      File ko = new File(d, "kernelsu-" + f[0] + ".ko");
      BootLoader.copyAsset(this, "ksu/kernelsu-" + f[0] + ".ko", ko);
      ko.setReadable(true, false);
    }
    // KernelPatch 自带的示例 KPM（hello、系统调用挂钩、inline 挂钩、kconfig），给 SukiSU 管理器的 KPM 页面试加载
    String[] assets = getAssets().list("ksu");
    if (assets != null)
      for (String a : assets) {
        if (!a.endsWith(".kpm")) continue;
        File kpm = new File(d, a);
        BootLoader.copyAsset(this, "ksu/" + a, kpm);
        kpm.setReadable(true, false);
      }
    File img = new File(d, "init_boot.img");
    BootLoader.copyAsset(this, "init_boot.img", img);
    img.setReadable(true, false);
  }

  private void ksuRun(String what, boolean rebootAfter, String cmd) {
    ksuBusy = true;
    ksuRebootAfter = rebootAfter;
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

  private void ksuPrepare() {
    if (!ksuReady(true)) return;
    ksuRun("把 kernelsu.ko 和原厂 init_boot.img 放进虚拟机 Download/KernelSU", false,
        "d=/sdcard/Download/KernelSU; mkdir -p $d && cp /mnt/vmshare/ksu/* $d/ && ls -l $d");
  }

  private static final String FLASH_CHECK =
      "if [ -z \"$f\" ]; then echo 没找到要刷的镜像; elif [ \"$(head -c 8 \"$f\")\" != ANDROID! ]; then echo 不是安卓 boot 镜像：$f; "
      + "else echo 刷入 $f; dd if=\"$f\" of=/dev/block/by-name/init_boot bs=1048576 conv=fsync && sync && echo ==刷入$(echo 成功)==; fi";

  private void ksuFlashPatched() {
    if (!ksuReady(true)) return;
    new AlertDialog.Builder(this)
        .setTitle("刷入 init_boot")
        .setMessage("把虚拟机 Download 里最新的 kernelsu_patched_*.img（管理器「选择一个文件」修补出来的）刷进 init_boot，然后重启虚拟机。")
        .setPositiveButton("刷入并重启", (d, w) -> ksuRun("刷入修补好的 init_boot", true,
            "f=$(ls -t /sdcard/Download/kernelsu_patched_*.img 2>/dev/null | head -n 1); " + FLASH_CHECK))
        .setNegativeButton("取消", null)
        .show();
  }

  private void ksuOneClick() {
    if (!ksuReady(true)) return;
    String[] names = new String[KSU_FAMILIES.length];
    for (int i = 0; i < names.length; i++) names[i] = KSU_FAMILIES[i][1];
    new AlertDialog.Builder(this)
        .setTitle("用哪家的管理器装？（要先装好对应的管理器）")
        .setItems(names, (d, which) -> {
          String[] f = KSU_FAMILIES[which];
          ksuRun("一键安装 " + f[1] + "：用管理器自带的 ksud 修补 init_boot 并刷入", true,
              // 按包名找管理器；ksud 在 APK 的 lib 目录里（没解压出来就到 APK 里找不到，报出来）
              "p=; for c in " + f[2] + "; do p=$(pm path $c 2>/dev/null | head -n 1 | sed s/^package://); "
              + "[ -n \"$p\" ] && { echo 找到管理器 $c; break; }; done; "
              + "if [ -z \"$p\" ]; then echo 虚拟机里没装 " + f[1] + " 管理器（找的包名：" + f[2] + "），先用「导入 APK」装上。"
              + "虚拟机里像 KernelSU 管理器的应用：; pm list packages | grep -iE \"ksu|kernelsu|sukisu|weishu\" || echo （没有）; "
              // 有的版本（比如 SukiSU Nova 的发布包）把库名随机化了，libksud.so 变成 libxxxx.so：按内容认（带 boot-patch 子命令的那个）
              + "else k=$(ls ${p%/*}/lib/*/libksud.so 2>/dev/null | head -n 1); "
              + "if [ -z \"$k\" ]; then for f in ${p%/*}/lib/*/lib*.so; do case ${f##*/} in libkptools.so|libadbroot.so) continue;; esac; "
              + "grep -q boot-patch \"$f\" 2>/dev/null && { k=$f; echo ksud 是 ${f##*/}; break; }; done; fi; "
              + "if [ -z \"$k\" ]; then echo 找不到管理器里的 ksud（${p%/*}/lib 下没有 libksud.so，也没有带 boot-patch 的库）; ls -lR ${p%/*}/lib; "
              + "else cd /data/local/tmp && \"$k\" boot-patch -b /dev/block/by-name/init_boot --flash -m /mnt/vmshare/ksu/kernelsu-" + f[0]
              + ".ko && echo ==刷入$(echo 成功)==; fi; fi");
        })
        .show();
  }

  private void ksuRestore() {
    if (console == null) {
      new AlertDialog.Builder(this)
          .setTitle("恢复原厂 init_boot")
          .setMessage("init_boot 换回 APK 里的原厂镜像，下次开机不加载 KernelSU（管理器、模块和授权记录都还在 /data 里）。")
          .setPositiveButton("恢复", (d, w) -> {
            try {
              BootLoader.writeStock(this, BootLoader.initBoot(image.dir));
              append("init_boot 已恢复原厂");
            } catch (IOException e) {
              append("恢复失败：" + e.getMessage());
            }
          })
          .setNegativeButton("取消", null)
          .show();
      return;
    }
    if (!ksuReady(false)) return;
    new AlertDialog.Builder(this)
        .setTitle("恢复原厂 init_boot")
        .setMessage("把原厂 init_boot 刷回去，然后重启虚拟机。下次开机不加载 KernelSU。")
        .setPositiveButton("恢复并重启", (d, w) -> ksuRun("恢复原厂 init_boot", true,
            "f=/mnt/vmshare/ksu/init_boot.img; " + FLASH_CHECK))
        .setNegativeButton("取消", null)
        .show();
  }

  private volatile boolean ksuFlashed;
  private volatile int ksuSeq;

  /** 控制台输出里找 KSU 操作的结果 */
  private void checkKsu(String line) {
    String l = line.trim();
    if (l.contains("$(echo")) return;  // 回显的命令行
    if (l.contains(KSU_FLASHED)) {
      ksuFlashed = true;
    } else if (l.contains(KSU_MARK)) {
      if (ksuFlashed && ksuRebootAfter) {
        ksuDone("KSU：init_boot 已刷入，正在重启虚拟机");
        send("su 0 reboot");
      } else if (ksuRebootAfter) {
        ksuDone("KSU：没刷成，看上面日志里的输出");
      } else {
        ksuDone("KSU：完成，看上面日志里的输出");
      }
    }
  }

  private void ksuDone(String msg) {
    ksuBusy = false;
    ksuFlashed = false;
    post(msg);
    writeLog(msg);
    ui.post(() -> Toast.makeText(this, msg, Toast.LENGTH_LONG).show());
  }

  // ---- 测速 ----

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
    {"fork_exec_wait", "启动程序"},
    {"file_write_fsync", "写文件+落盘"},
    {"file_read_cached", "读文件（缓存）"},
  };

  private void perfRun() {
    if (console == null || stage < STAGES.length - 1) {
      Toast.makeText(this, "等安卓启动完成再测", Toast.LENGTH_SHORT).show();
      return;
    }
    if (perfBusy || ksuBusy || importing) {
      Toast.makeText(this, "有别的操作在进行，等它结束", Toast.LENGTH_SHORT).show();
      return;
    }
    perfBusy = true;
    perfVm.clear();
    perfStats.setLength(0);
    String msg = "测速：先在手机上跑，再在虚拟机里跑同一个程序（各约 15 秒），这期间别操作";
    post(msg);
    writeLog(msg);
    new Thread(() -> {
      File bin = new File(getApplicationInfo().nativeLibraryDir, "libvmperf.so");
      java.util.Map<String, String[]> host = new java.util.LinkedHashMap<>();
      try {
        Process p = new ProcessBuilder(bin.getPath(), getCacheDir().getPath()).redirectErrorStream(true).start();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
          String line;
          while ((line = r.readLine()) != null) {
            writeLog("手机：" + line);
            parsePerf(line, host);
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
      } catch (Exception e) {
        perfBusy = false;
        post("测速：手机上跑不起来（" + e.getMessage() + "）");
        return;
      }
      perfHost = host;
      post("测速：手机上跑完，开始在虚拟机里跑");
      send("su 0 sh -c '" + MOUNT_SHARE + "cp /mnt/vmshare/vmperf /data/local/tmp/vmperf && chmod 755 /data/local/tmp/vmperf"
          + " && /data/local/tmp/vmperf /data/local/tmp; rm -f /data/local/tmp/vmperf'; echo ==测速$(echo 结束)==");
      int seq = ++perfSeq;
      ui.postDelayed(() -> {
        if (perfBusy && perfSeq == seq) {
          perfBusy = false;
          post("测速：3 分钟没等到虚拟机的结果，看日志");
        }
      }, 180000);
    }, "perf").start();
  }

  private static void parsePerf(String line, java.util.Map<String, String[]> into) {
    String l = line.trim();
    int i = l.indexOf("PERF ");
    if (i < 0) return;
    String[] f = l.substring(i + 5).trim().split("\\s+");
    if (f.length >= 3) into.put(f[0], new String[] {f[1], f[2]});
  }

  private void checkPerf(String line) {
    if (line.contains("$(echo")) return;  // 回显的命令行
    parsePerf(line, perfVm);
    int si = line.indexOf("STAT ");
    if (si >= 0) perfStats.append(line.substring(si + 5).trim()).append('\n');
    if (!line.contains(PERF_MARK)) return;
    perfBusy = false;
    StringBuilder sb = new StringBuilder();
    sb.append(String.format(Locale.ROOT, "%-14s %12s %12s  %s\n", "项目", "手机", "虚拟机", "虚拟机相对手机"));
    for (String[] n : PERF_NAMES) {
      // 「_p1」是虚拟机里换了自旋策略再测的同一项，和手机上的同一项比
      String[] h = perfHost.get(n[0].replace("_p1", "")), v = perfVm.get(n[0]);
      if (v == null && n[0].endsWith("_p1")) continue;
      String hs = h == null ? "-" : h[0] + " " + h[1];
      String vs = v == null ? "-" : v[0] + " " + v[1];
      String ratio = "";
      try {
        if (h != null && v != null) {
          double hv = Double.parseDouble(h[0]), vv = Double.parseDouble(v[0]);
          // ns 越小越好，MB/s 越大越好；统一成「慢几倍」
          double r = "ns".equals(h[1]) ? vv / hv : hv / vv;
          ratio = r >= 1 ? String.format(Locale.ROOT, "慢 %.1f 倍", r) : String.format(Locale.ROOT, "快 %.1f 倍", 1 / r);
        }
      } catch (NumberFormatException ignored) {
      }
      sb.append(String.format(Locale.ROOT, "%-14s %12s %12s  %s\n", n[1], hs, vs, ratio));
    }
    if (perfStats.length() > 0) sb.append("\n交接计数（/proc/umlstat）：\n").append(perfStats);
    String table = sb.toString();
    writeLog("测速结果（App 版本 " + BuildConfigVersion() + "，" + ncpus + " 核）：\n" + table);
    post("测速结果：\n" + table);
    ui.post(() -> {
      TextView tv = new TextView(this);
      tv.setText(table);
      tv.setTypeface(Typeface.MONOSPACE);
      tv.setTextSize(11);
      tv.setPadding(dp(12), dp(8), dp(12), dp(8));
      HorizontalScrollView hs = new HorizontalScrollView(this);
      hs.addView(tv);
      new AlertDialog.Builder(this)
          .setTitle("测速结果（" + ncpus + " 核）")
          .setView(hs)
          .setPositiveButton("复制", (d, w) -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("测速结果", table));
            Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show();
          })
          .setNegativeButton("关闭", null)
          .show();
    });
  }

  private String BuildConfigVersion() {
    try {
      return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
    } catch (Exception e) {
      return "?";
    }
  }

  private File shareDir() {
    File d = new File(getFilesDir(), "vmshare");
    d.mkdirs();
    return d;
  }

  /** 「系统」：选用原版还是导入的系统，导入新的，清数据，删除 */
  private void systemMenu() {
    List<String> items = new ArrayList<>();
    List<Runnable> acts = new ArrayList<>();
    items.add((useGsi ? "　" : "✓ ") + "用原版 Android 14（Google 模拟器镜像）");
    acts.add(() -> setUseGsi(false));
    if (gsi.ready()) {
      items.add((useGsi ? "✓ " : "　") + "用导入的系统：" + gsi.info());
      acts.add(() -> setUseGsi(true));
    }
    items.add("导入系统镜像…（GSI 的 system.img，或它的 .zip / .xz / .gz）");
    acts.add(this::pickSystem);
    if (gsi.ready()) {
      items.add("清空导入系统的数据（/data，下次启动重新初始化）");
      acts.add(() -> confirm("清空导入系统的 /data？装的应用和设置都会没有。", () -> {
        append(gsi.wipeData() ? "已清空导入系统的 /data" : "删不掉导入系统的 /data");
      }));
      items.add("删除导入的系统");
      acts.add(() -> confirm("删除导入的系统和它的 /data？", () -> {
        gsi.delete();
        setUseGsi(false);
        append("已删除导入的系统");
      }));
    }
    new AlertDialog.Builder(this)
        .setTitle("系统")
        .setItems(items.toArray(new String[0]), (d, which) -> acts.get(which).run())
        .show();
  }

  private void confirm(String msg, Runnable yes) {
    new AlertDialog.Builder(this).setMessage(msg).setPositiveButton("确定", (d, w) -> yes.run())
        .setNegativeButton("取消", null).show();
  }

  private void setUseGsi(boolean on) {
    useGsi = on && gsi.ready();
    getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("useGsi", useGsi).apply();
    append(useGsi ? "下次启动用导入的系统：" + gsi.info() : "下次启动用原版 Android 14");
    refresh();
  }

  private void pickSystem() {
    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
    i.addCategory(Intent.CATEGORY_OPENABLE);
    i.setType("*/*");
    try {
      startActivityForResult(i, REQ_IMPORT_SYS);
    } catch (Exception e) {
      Toast.makeText(this, "打不开文件选择器：" + e.getMessage(), Toast.LENGTH_LONG).show();
    }
  }

  /** 拷贝并拆包选中的系统镜像（可能好几 GB，后台线程做，状态栏显示进度） */
  private void importSystem(android.net.Uri uri) {
    String name = displayName(uri);
    long size = -1;
    try (android.database.Cursor c = getContentResolver().query(uri,
        new String[] {android.provider.OpenableColumns.SIZE}, null, null, null)) {
      if (c != null && c.moveToFirst() && !c.isNull(0)) size = c.getLong(0);
    } catch (Exception ignored) {
    }
    // 要的空间：解开后的镜像（GSI 一般 2–4 GB，零块不占）+ 新的 /data 会慢慢长。剩不到 4 GB 先拦一下
    File base = getFilesDir();
    long free = base.getUsableSpace();
    if (free < (4L << 30)) {
      append(String.format(Locale.ROOT, "导入系统：手机剩余空间只有 %.1f GB，至少要 4 GB", free / 1073741824.0));
      return;
    }
    busy = true;
    refresh();
    showStatus("导入系统镜像：" + name, Ui.WORK);
    append("导入系统镜像：" + name + (size > 0 ? String.format(Locale.ROOT, "（%.0f MB）", size / 1048576.0) : ""));
    long total = size;
    new Thread(() -> {
      String msg;
      boolean ok = false;
      try (InputStream in = getContentResolver().openInputStream(uri)) {
        if (in == null) throw new IOException("读不到文件");
        String line = gsi.importFrom(in, name, total, (what, done, all) -> ui.post(() -> showStatus(
            all > 0 ? String.format(Locale.ROOT, "%s：%d%%（%.0f / %.0f MB）", what, done * 100 / all, done / 1048576.0, all / 1048576.0)
                : String.format(Locale.ROOT, "%s：%.0f MB", what, done / 1048576.0), Ui.WORK)));
        msg = "导入完成：" + line + "。下次启动用它（第一次开机要初始化 /data，比较慢）";
        ok = true;
      } catch (Exception e) {
        msg = "导入失败：" + e.getMessage();
      }
      String m = msg;
      boolean done = ok;
      ui.post(() -> {
        busy = false;
        append(m);
        showStatus(done ? "导入完成" : "导入失败", done ? Ui.OK : Ui.ERR);
        if (done) setUseGsi(true);
        else refresh();
      });
    }, "import-system").start();
  }

  /** 「导入 APK」：先在手机上选文件（系统的文件选择器），选好后在 onActivityResult 里拷进共享目录再安装 */
  private void pickApk() {
    if (console == null || stage < STAGES.length - 1) {
      Toast.makeText(this, "等安卓启动完成再导入", Toast.LENGTH_SHORT).show();
      return;
    }
    if (importing) {
      Toast.makeText(this, "上一个还在安装", Toast.LENGTH_SHORT).show();
      return;
    }
    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
    i.addCategory(Intent.CATEGORY_OPENABLE);
    // 有的文件管理器把 APK 标成 octet-stream，所以不按类型过滤，选完再看文件头
    i.setType("*/*");
    i.putExtra(Intent.EXTRA_MIME_TYPES, new String[] {"application/vnd.android.package-archive", "application/octet-stream", "*/*"});
    try {
      startActivityForResult(i, REQ_IMPORT_APK);
    } catch (Exception e) {
      Toast.makeText(this, "打不开文件选择器：" + e.getMessage(), Toast.LENGTH_LONG).show();
    }
  }

  @Override
  protected void onActivityResult(int req, int res, Intent data) {
    super.onActivityResult(req, res, data);
    if (req == REQ_IMPORT_SYS && res == RESULT_OK && data != null && data.getData() != null) {
      importSystem(data.getData());
      return;
    }
    if (req != REQ_IMPORT_APK || res != RESULT_OK || data == null || data.getData() == null) return;
    android.net.Uri uri = data.getData();
    String name = displayName(uri);
    importing = true;
    importBtn.setEnabled(false);
    importBtn.setText("安装中");
    new Thread(() -> {
      File dst = new File(shareDir(), IMPORT_NAME);
      long n = 0;
      byte[] head = new byte[4];
      try (java.io.InputStream in = getContentResolver().openInputStream(uri);
           java.io.OutputStream o = new java.io.FileOutputStream(dst)) {
        if (in == null) throw new IOException("读不到文件");
        byte[] buf = new byte[1 << 16];
        int r;
        while ((r = in.read(buf)) > 0) {
          if (n < 4) System.arraycopy(buf, 0, head, (int) n, (int) Math.min(4 - n, r));
          o.write(buf, 0, r);
          n += r;
        }
      } catch (Exception e) {
        dst.delete();
        importDone("导入失败：拷贝文件出错（" + e.getMessage() + "）");
        return;
      }
      // APK 就是 zip，文件头是 PK\3\4；.xapk/.apks 这类拆分包也是 zip，但 pm install 装不了
      if (head[0] != 'P' || head[1] != 'K') {
        dst.delete();
        importDone("导入失败：「" + name + "」不是 APK");
        return;
      }
      dst.setReadable(true, false);
      post(String.format(Locale.ROOT, "导入 APK：%s（%.1f MB），在虚拟机里安装……", name, n / 1048576.0));
      writeLog("导入 APK：" + name + "（" + n + " 字节）");
      // 虚拟机里：挂共享目录（只挂一次），装，装完删掉主机上的副本。$(echo 结束) 让控制台回显的命令行本身不含结束标记
      send("su 0 sh -c 'mkdir -p /mnt/vmshare; grep -q \" /mnt/vmshare hostfs \" /proc/mounts || mount -t hostfs none /mnt/vmshare; "
          + "pm install -r /mnt/vmshare/" + IMPORT_NAME + "; rm -f /mnt/vmshare/" + IMPORT_NAME + "'; echo ==导入$(echo 结束)==");
      // 万一没看到结束标记（比如控制台卡住），3 分钟后按钮恢复
      int seq = importSeq;
      ui.postDelayed(() -> {
        if (importing && importSeq == seq) importDone("导入：3 分钟没等到结果，看日志里 pm install 的输出");
      }, 180000);
    }, "import-apk").start();
  }

  /** 控制台输出里找 pm install 的结果 */
  private void checkImport(String line) {
    String l = line.trim();
    if (l.startsWith("Success")) {
      importDone("导入 APK：安装成功");
    } else if (l.contains("Can't find service: package")) {
      importDone("导入 APK：虚拟机里的系统服务还没起来，等开机完成再试");
    } else if (l.startsWith("Failure") || l.startsWith("Error:") || l.contains("Exception occurred")) {
      importDone("导入 APK：安装失败（" + l + "）");
    } else if (l.contains(IMPORT_MARK) && !l.contains("$(echo")) {
      importDone("导入 APK：结束，没看到 pm install 的结果，看日志");
    }
  }

  private void importDone(String msg) {
    if (!importing) return;
    importing = false;
    importSeq++;
    post(msg);
    writeLog(msg);
    ui.post(() -> {
      importBtn.setEnabled(true);
      importBtn.setText("导入 APK");
      Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
    });
  }

  private String displayName(android.net.Uri uri) {
    try (android.database.Cursor c = getContentResolver().query(uri,
        new String[] {android.provider.OpenableColumns.DISPLAY_NAME}, null, null, null)) {
      if (c != null && c.moveToFirst() && !c.isNull(0)) return c.getString(0);
    } catch (Exception ignored) {
    }
    String s = uri.getLastPathSegment();
    return s != null ? s : "APK";
  }

  private void send(String cmd) {
    Writer w = console;
    if (w == null) return;
    new Thread(() -> {
      try {
        w.write(cmd + "\n");
        w.flush();
      } catch (Exception e) {
        post("（发送失败：" + e.getMessage() + "）");
      }
    }).start();
  }

  private void sendCommand() {
    Writer w = console;
    String cmd = input.getText().toString();
    if (w == null) {
      Toast.makeText(this, "虚拟机没在运行", Toast.LENGTH_SHORT).show();
      return;
    }
    input.setText("");
    new Thread(() -> {
      try {
        w.write(cmd + "\n");
        w.flush();
      } catch (Exception e) {
        post("（发送失败：" + e.getMessage() + "）");
      }
    }).start();
  }

  /** 强制停止：直接结束虚拟机进程（相当于拔电源） */
  private void stopVm() {
    stopping = true;
    Process p = vm;
    if (p != null) p.destroy();
  }

  /** 到这一步安卓 init 第二阶段已经在跑，控制台 shell（vinit 让它 on init 就起）能收 reboot 命令；/data 在这之后才挂 */
  private static final int SHELL_STAGE = 3;

  /** 冷启动（重启按钮在安卓还没起来时）：停掉，结束后再开 */
  private volatile boolean restartPending;

  /**
   * 关机：安卓的控制台 shell 起来以后让它自己关（reboot -p，和手机长按电源关机一样，/data 不会坏）；
   * 还没到那一步或者 30 秒没关掉，就直接停。按钮变成「强制停止」，随时可以再按。
   */
  private void shutdownVm() {
    shuttingDown = true;
    refresh();
    if (console == null || stage < SHELL_STAGE) {
      stopVm();
      return;
    }
    stopping = true;
    showStatus("正在关机……", Ui.WORK);
    send("su 0 reboot -p");
    Process p = vm;
    ui.postDelayed(() -> {
      if (vm != null && vm == p) {
        post("（30 秒没关掉，强制停止）");
        stopVm();
      }
    }, 30000);
  }

  /** 重启：安卓起来了就让它自己重启（内核以退出码 99 结束，App 重新读 init_boot 再开机）；否则停掉再开 */
  private void restartVm() {
    if (vm == null) return;
    if (console != null && stage >= SHELL_STAGE) {
      showStatus("重启中……", Ui.WORK);
      send("su 0 reboot");
      return;
    }
    restartPending = true;
    stopVm();
  }

  // 完整控制台日志（含 avc）存一份文件，界面只显示最近的
  private synchronized void openLogFile() {
    try {
      logFile = new OutputStreamWriter(new FileOutputStream(new File(getFilesDir(), "android-vm.log")), StandardCharsets.UTF_8);
    } catch (Exception ignored) {
      logFile = null;
    }
  }

  private synchronized void writeLog(String l) {
    if (logFile == null) return;
    try {
      logFile.write(l);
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

  @Override
  protected void onDestroy() {
    stopVm();
    super.onDestroy();
  }
}
