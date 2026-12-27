package com.xycs.vmbench;

/**
 * 「用快速模式开吗」：没进过开发者选项的人一直在安全模式，慢很多。新建完第一台、手机条件够时问一次；用户点了才换成快速模式
 * （同址）、一起打开 {@link RunMode#ACCEL} 那七项加速。没开成就换回安全模式，两样一起关。
 *
 * <p>这里只有规矩，状态是 prefs 里的一个字符串；开机、改设置在 {@link VmEngine} 的 quick*，弹窗在 ui/QuickStartUi。
 * 只问一次：不同意、问的时候条件不够、以前就有虚拟机、自己选过运行方式的，都不再问，也不改任何设置。
 * 厂商系统不问：它有自己的「自己试」，开不成也不会自动换方式再开。
 */
final class QuickStart {
  static final String PREF = "quickStart";
  /** 不归这里管（老用户、自己选过的）；说了不用；用快速模式开好了；没开成换回来了（界面上要说一句）；那一句看过了 */
  static final String OLD = "old", NO = "no", DONE = "done", BACK = "back", SEEN = "seen";
  /** 后面是哪台：建好了等着问；同意了、还没开成过 */
  private static final String ASK = "ask:", TRY = "try:";

  /** 快速模式加七项加速，只在这几款芯片上一起开着用过（主力机的日志 v156–v169）。别的芯片不写「推荐」 */
  private static final java.util.List<String> TESTED = java.util.Arrays.asList("SM8750");

  static final String TITLE = "用快速模式开吗？", YES = "用快速模式", LATER = "用安全模式";

  private QuickStart() {}

  /** 打开 App 时的状态：以前就有虚拟机、已经选过的，一次也不问 */
  static String atOpen(String state, boolean anyVm, boolean chosen) {
    return state == null && (anyVm || chosen) ? OLD : state;
  }

  /** 新建好了一台。count = 现在一共几台（算上它），chosen = 自己选过运行方式、加速，或者手写过 cohost= */
  static String made(String state, String vm, int count, boolean chosen) {
    return state != null ? state : count == 1 && !chosen ? ASK + vm : OLD;
  }

  /** 问的时候手机和这台是什么样 */
  static final class Facts {
    boolean arm64, chosen, maker, gpuPass, booted, failed;
    /** 子进程限制停用了没有；null = 查不到。查不到也不问：没停用的话快速模式开着开着就会被手机关掉 */
    Boolean limitOff;
  }

  /** 是等着问的那台（别的条件还没看） */
  static boolean asks(String state, String vm) {
    return (ASK + vm).equals(state);
  }

  /** 现在要不要问 */
  static boolean ask(String state, String vm, Facts f) {
    return asks(state, vm) && f.arm64 && Boolean.TRUE.equals(f.limitOff) && !f.chosen && !f.maker && !f.gpuPass && !f.booted && !f.failed;
  }

  static String tryOn(String vm) {
    return TRY + vm;
  }

  static boolean trying(String state, String vm) {
    return (TRY + vm).equals(state);
  }

  /** 还没定下来的（等着问、正在试、换回来了）：用户自己选了运行方式，就都不管了 */
  static boolean open(String state) {
    return state == null || state.startsWith(ASK) || state.startsWith(TRY) || state.equals(BACK);
  }

  /** 单元测试会换掉；null = 看手机的 */
  static Boolean armForTest;
  static String socForTest;

  static boolean arm64() {
    return armForTest != null ? armForTest : java.util.Arrays.asList(android.os.Build.SUPPORTED_ABIS).contains("arm64-v8a");
  }

  /** 芯片型号；安卓 12 以前查不到，是 null */
  static String soc() {
    return socForTest != null ? socForTest : android.os.Build.VERSION.SDK_INT >= 31 ? android.os.Build.SOC_MODEL : null;
  }

  static boolean tested(String soc) {
    return soc != null && TESTED.contains(soc.trim().toUpperCase(java.util.Locale.ROOT));
  }

  static String text(String soc) {
    return "打开 App 更快。" + (tested(soc) ? "你这款芯片试过，推荐打开。" : "你这款芯片还没试过，可以试试。")
        + "\n开不成会自动换回安全模式。\n隔离比安全模式弱：虚拟机里的恶意 App 理论上能改内核内存。以后在设置里能换。";
  }

  /** 试着用快速模式的一次开机结束以后 */
  enum After {
    /** 说明不了什么：照平常的办，下次还算在试 */
    KEEP,
    /** 开好了 */
    DONE,
    /** 换回安全模式，下次开机生效 */
    BACK,
    /** 换回安全模式，马上再开 */
    AGAIN
  }

  /**
   * @param restart 虚拟机要求重启（不是停了）
   * @param asked 用户让它停 / 重启的
   * @param hopeless 用户停它之前，已经看得出开不成（反复崩、停住了、等了很久）
   * @param gaveUp App 自己重启它，就为了换回来
   * @param clean 安卓自己关的机
   * @param early 到桌面以后没多久
   */
  static After after(BootVerdict.Kind kind, boolean reached, boolean restart, boolean asked, boolean hopeless, boolean gaveUp, boolean clean, boolean early) {
    boolean killed = kind == BootVerdict.Kind.HOST_KILLED;
    if (reached) {
      if (asked || clean || kind == BootVerdict.Kind.ASKED || !early) return After.DONE;
      return killed ? After.KEEP : restart ? After.AGAIN : After.BACK;
    }
    if (asked) return hopeless || gaveUp ? After.BACK : After.KEEP;
    if (gaveUp) return After.AGAIN;
    // 手机杀的，马上再开多半又被杀；数据出事的，再开怕更糟：都只换回来，不自己再开
    if (killed || kind == BootVerdict.Kind.DATA_ERROR || kind == BootVerdict.Kind.WIPE_REQUEST) return After.BACK;
    return kind == BootVerdict.Kind.ASKED ? After.KEEP : After.AGAIN;  // 虚拟机里自己要求重启的，由 BootDoctor 数次数，数完还不行再换
  }

  static String backText(String why) {
    return "快速模式没开成（" + why + "），已经换回安全模式";
  }

  static String brokeText(String why) {
    return "快速模式到了桌面又停了（" + why + "），已经换回安全模式";
  }

  static String movingText() {
    return "开了 " + CohostGuard.SLOW_MS / 60_000 + " 分钟还没到桌面，还在往前走。要是卡住 " + SelinuxMode.STILL_MS / 60_000 + " 分钟不动，App 会重启它，换回安全模式";
  }
}
