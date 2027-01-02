package com.xycs.vmbench.rom;

/**
 * 厂商系统会来找、我们这里没有的硬件接口：归哪一档，一句人话，凭什么这么说。只给诊断摘要用（RomWhy），不改虚拟机里的任何东西。
 *
 * <p>原则是如实说没有。表里没有的接口只记录名字和等了多久，不猜，也不建议停谁：日志是虚拟机写的，
 * 从里面取出的名字只拿来查这张表。不许在这里建议停桌面、SystemUI、电话这些。
 */
public final class RomNeeds {
  public enum Tier {
    /** 没有这个硬件，而且已经想办法让它不等了 */
    HANDLED,
    /** 没有这个硬件，查不到就继续走，每次约 1 毫秒：不用管 */
    IGNORE,
    /** 不是硬件：只是还没起来，或者系统服务死了 */
    ORDER,
    /** 没有这个硬件，会等，还没处理 */
    OPEN
  }

  public static final class Need {
    /** 接口的名字：全名里最后一个点到斜杠之间的那段 */
    final String key;
    public final Tier tier;
    /** 给人看的一句 */
    public final String say;
    /** 依据：哪里看到的 */
    final String basis;

    Need(String key, Tier tier, String say, String basis) {
      this.key = key;
      this.tier = tier;
      this.say = say;
      this.basis = basis;
    }
  }

  static final Need[] ALL = {
      new Need("ICryptoeng", Tier.HANDLED, "没有加密引擎。锁屏验证后有别的线程等它，不拖验证；系统服务重来时主线程等它，已经断掉",
          "libandroid_servers.so 在 start_count 不小于 2 时加载 lib_oplus_security.so；三份日志 5 次，每次 5.0 秒，都在主线程；v160 日志：gatekeeperd 验完才另起线程上报，验证几十毫秒就回"),
      new Need("IOplusProject", Tier.HANDLED, "没有机型信息服务。会干等的是 minidumpreader（已断掉）和按电源键（已关掉）；别处查不到就走",
          "l159：pid 647 等 5 秒后空指针；v166：按电源键输入线程等满 6 回、每回 5.0 秒；lib_inputflingerEx.so 先看 persist.sys.saupwk_test；ProjectManager 接住异常继续"),
      new Need("IRadioConfig", Tier.HANDLED, "没有基带。电话进程每秒来找一次，设了 ro.radio.noril 就不找了", "RadioConfig 没有次数上限；l159 24 次"),
      new Need("ocenter", Tier.HANDLED, "诊断数据中心在 com.oplus.obrain 里。减负停了它，也不让别的去连；没停时起得晚，等得到",
          "oplus_gaia 只看 persist.sys.ocenter.enable；它自己的线程等，不碰界面；v160 26 次，v159 没停包时没有；v182 减负关着：等了 4 回、每回 5 秒，然后 ocenter service found"),
      new Need("IDmtpService", Tier.HANDLED, "没有虚拟基带。有个后台每 3 秒找一次，关了那个功能就不找了", "com.oplus.subsys 的 DmtpClient 只看 virtualmodem_support；v159–v161 找了 16、18、34 次"),
      new Need("IDisplayColorFeature", Tier.HANDLED, "没有屏幕颜色服务，画面合成会一直等它。已知会去等它的几个功能关掉了，还看到在等，就是有漏的",
          "关了三个色彩功能（照代码看的）和清晰度（v168 日志：18:22:24.860 离开 YouTube 的播放画面，后台线程 784 开始等，到日志完一共 50 回；主线程和滑动没有变差）；"
              + "云端下发的功能表版本更高时清晰度可能又打开；colormode_support 还开着（设置、SystemUI 都看它），没看到它引起等待"),
      new Need("IPerf", Tier.IGNORE, "没有高通性能服务", "l159 151 次，查不到就走"),
      new Need("IPerformance", Tier.OPEN, "没有厂商性能服务。大多查不到就走，声音服务的一个后台线程会等 5 秒，不挡放音",
          "v161：551/754 在 09:03:09.778 开始等，14.782 没等到又等一回，19.789 才走；PerformanceManager 接住异常继续"),
      new Need("IUrcc", Tier.IGNORE, "没有厂商资源调度服务（清单里写了有）", "只是查，68 次没有等待"),
      new Need("ICharger", Tier.IGNORE, "没有厂商充电服务，标准电量不靠它", "每次电池广播约 38 次，每次约 1 毫秒"),
      new Need("IIris", Tier.IGNORE, "没有画质芯片", "查不到就走"),
      new Need("IDisplayPanelFeature", Tier.IGNORE, "没有厂商屏幕面板服务", "查不到就走"),
      new Need("ITransmessge", Tier.IGNORE, "没有厂商消息服务", "查不到就走"),
      new Need("IMemtrack", Tier.IGNORE, "没有显存统计", "查不到就走"),
      new Need("IKeystoreExt", Tier.IGNORE, "没有高通 Wi-Fi 的钥匙扩展，查不到就走", "六份日志每份 2 到 10 行，都是「不在清单里」，没有一次等待"),
      new Need("IOplusTouch", Tier.IGNORE, "没有厂商触摸服务，查不到就走，触摸不靠它", "v157–v161 每份 22 到 42 行，ColorTouchNodeManagerService 接住空指针继续，没有一次等待"),
      new Need("IWifi", Tier.IGNORE, "没有 Wi-Fi 芯片，查不到就走。上网走模拟的 Wi-Fi 或者以太网", "4 秒内试三次就停，不占主线程"),
      // 下面 11 个是 v165、v166 两份日志里数的，内核日志和系统日志里的都算。oplusnetworkstack 不要加进这张表：它不是查不到就走，是一直在找，见 RomWhy.FIXED
      new Need("IGameOptHalService", Tier.IGNORE, "没有厂商游戏优化服务，查不到就走", "v165、v166 分别 4、7 行，没有看到等待（两份日志中间都有一段没收到）"),
      new Need("IOplusMisc", Tier.IGNORE, "没有厂商杂项服务，查不到就走", "v165、v166 各 4 行，没有看到等待（两份日志中间都有一段没收到）"),
      new Need("IQspmhal", Tier.IGNORE, "没有高通性能配置服务，查不到就走", "v165、v166 各 6 行，没有看到等待（两份日志中间都有一段没收到）"),
      new Need("Idiag", Tier.IGNORE, "没有高通诊断服务，查不到就走", "v165、v166 各 8 行，没有看到等待（两份日志中间都有一段没收到）"),
      new Need("IOplusLogCore", Tier.IGNORE, "没有厂商日志服务，查不到就走", "v165、v166 各 2 行，没有看到等待（两份日志中间都有一段没收到）"),
      new Need("IRadioStable", Tier.IGNORE, "没有基带，查不到就走", "v165、v166 各 2 行，没有看到等待（两份日志中间都有一段没收到）"),
      new Need("IOplusWifiService", Tier.IGNORE, "没有厂商 Wi-Fi 扩展，查不到就走", "v165、v166 各 2 行，没有看到等待（两份日志中间都有一段没收到）"),
      new Need("IOplusSupplicant", Tier.IGNORE, "没有厂商 Wi-Fi 扩展，查不到就走", "v165、v166 各 3 行，没有看到等待（两份日志中间都有一段没收到）"),
      new Need("ISubsys", Tier.IGNORE, "没有虚拟基带，查不到就走", "v165、v166 各 4 行，没有看到等待（两份日志中间都有一段没收到）"),
      new Need("IImsRtp", Tier.IGNORE, "没有基带的通话服务，查不到就走", "v165、v166 各 6 行，没有看到等待（两份日志中间都有一段没收到）"),
      new Need("IOplusEsim", Tier.IGNORE, "没有 eSIM 芯片，不做替身，查不到就走", "v165、v166 各 5 行，没有看到等待（两份日志中间都有一段没收到）"),
      new Need("ISubsysRadio", Tier.ORDER, "在 com.oplus.subsys 里，起得比较晚。那个包不能停，停了反而一直等", "三份日志都等到了"),
      new Need("activity", Tier.ORDER, "系统服务还没起来，或者死了", "它是系统服务自己"),
      new Need("package", Tier.ORDER, "系统服务还没起来，或者死了", "它是系统服务自己"),
      new Need("package_native", Tier.ORDER, "系统服务还没起来，或者死了", "它是系统服务自己"),
      new Need("sensorservice", Tier.ORDER, "系统服务还没起来，或者死了", "它在系统服务里"),
      new Need("statscompanion", Tier.ORDER, "系统服务还没起来，或者死了", "它在系统服务里"),
      new Need("MMListService", Tier.ORDER, "厂商的多媒体名单，和声音服务同时起，晚一点", "l159 等 0.4 秒就来了"),
      new Need("lpdump_service", Tier.ORDER, "用到才起的调试服务", "l159 等到了")};

  private RomNeeds() {}

  /** 「vendor.x.ICryptoeng/default」「activity」→ 表里的一行；没见过是 null */
  public static Need of(String service) {
    if (service == null) return null;
    int slash = service.indexOf('/');
    String s = slash < 0 ? service : service.substring(0, slash);
    s = s.substring(Math.max(s.lastIndexOf('.'), s.lastIndexOf(':')) + 1);
    for (Need n : ALL) if (n.key.equals(s)) return n;
    return null;
  }

  /** 摘要里用的短名字：去掉包名和 /default */
  public static String brief(String service) {
    String s = service.endsWith("/default") ? service.substring(0, service.length() - 8) : service;
    int slash = s.indexOf('/');
    String head = slash < 0 ? s : s.substring(0, slash);
    return s.substring(Math.max(head.lastIndexOf('.'), head.lastIndexOf(':')) + 1);
  }
}
