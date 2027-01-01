package com.xycs.vmbench

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.vector.ImageVector

// 「开发与测试」的总表：每个开关叫什么、默认是什么、放在哪一组、搜什么能找到它。
// 页面（DeveloperScreen.kt）、「改动过的」、设置里的搜索（SettingsSearch.kt）都从这张表生成：加一个新开关，在下面加一行就行。
// 默认值要和引擎读它时写的一样，DevTableTest 会对着源码查。

/** 表里的一行。key 在它那一段里不重样；words 是搜索时的别的叫法，空格分开，空的就不给搜；shown = 现在要不要显示 */
internal sealed class DevEntry(val key: String, val title: String, val words: String, val shown: () -> Boolean = { true })

/** 能改的：有默认值，改过的会列在最上面，能改回去 */
internal sealed class DevSetting<T>(
  key: String, title: String, words: String, val def: T, val get: () -> T, private val put: (T) -> Unit, shown: () -> Boolean = { true },
) : DevEntry(key, title, words, shown) {
  val changed: Boolean get() = get() != def

  /** 现在的值写成字 */
  abstract fun text(v: T = get()): String

  /** 改完一定要叫醒界面：引擎和 prefs 都不是 Compose 的状态 */
  fun set(v: T) {
    put(v)
    AppState.refresh()
  }

  fun reset() = set(def)

  /** 记下现在的值，返回「放回去」 */
  fun keep(): () -> Unit {
    val v = get()
    return { set(v) }
  }
}

/** 开关。sub 是下面的说明；trial = 还没在手机上验证过，标「试验」；ask = 打开前先问的标题和说明 */
internal class DevToggle(
  key: String, title: String, words: String, def: Boolean, get: () -> Boolean, put: (Boolean) -> Unit, val sub: () -> String, val trial: Boolean = false,
  val ask: Pair<String, String>? = null, val enabled: () -> Boolean = { true }, val icon: ImageVector? = null, shown: () -> Boolean = { true },
) : DevSetting<Boolean>(key, title, words, def, get, put, shown) {
  override fun text(v: Boolean) = if (v) "开" else "关"

  fun turn(on: Boolean) {
    if (on && ask != null) AppState.confirm(ask.first, ask.second, "开启") { set(true) } else set(on)
  }
}

/** 选一项。names 写在行右边；choices 是弹窗里的几项（默认就是 names） */
internal class DevPick(
  key: String, title: String, words: String, private val names: Array<String>, get: () -> Int, put: (Int) -> Unit, val sub: @Composable () -> String,
  val trial: Boolean = false, private val choices: () -> List<String> = { names.toList() },
) : DevSetting<Int>(key, title, words, 0, get, put) {
  override fun text(v: Int) = names[v]
  fun ask() = AppState.choose(title, choices(), get()) { set(it) }
}

/** 填一行字。ask = 点了怎么问；启动参数自己有输入框，不用 */
internal class DevText(key: String, title: String, words: String, get: () -> String, put: (String) -> Unit, val sub: String, val ask: () -> Unit) :
  DevSetting<String>(key, title, words, "", get, put) {
  override fun text(v: String) = v.ifEmpty { "无" }
}

/** 点了去一页，或者马上开始做的。c 是拿来测的那台（开着的，或者上次开的），needVm = 没有就点不了；gone = 要读文件才知道该不该收起来。什么都没改，所以不进「改动过的」 */
internal class DevGo(
  key: String, title: String, words: String, val icon: ImageVector?, val sub: (VmConfig?) -> String, val needVm: Boolean = false, val enabled: () -> Boolean = { true },
  val value: @Composable () -> String? = { null }, val gone: @Composable () -> Boolean = { false }, val run: (VmConfig?) -> Unit,
) : DevEntry(key, title, words)

/** 页面上的一段。part = null 是「设置 → 更多」里的；fold 不为空就先收着，写的是收着时的说明 */
internal class DevSection(val part: DevPart?, val key: String, val title: String?, val rows: List<DevEntry>, val fold: String? = null) {
  /** 这一行在哪：给 `Modifier.flash` 和 `AppState.jump` */
  fun at(e: DevEntry) = "$key/${e.key}"

  /** 页面上写的名字：小标题就是「厂商系统」的，行里不再写一遍 */
  fun name(e: DevEntry) = if (title == null) e.title else e.title.removePrefix("$title：")

  val route: Route get() = if (part == null) Route.MoreSettings else Route.DevGroup(part)
}

/** 存在 prefs 里的开关 */
private fun toggle(
  pref: String, title: String, def: Boolean, words: String, trial: Boolean = false, ask: Pair<String, String>? = null, shown: () -> Boolean = { true },
  put: (Boolean) -> Unit = { store.prefs().edit().putBoolean(pref, it).apply() }, sub: () -> String,
) = DevToggle(pref, title, words, def, { store.prefs().getBoolean(pref, def) }, put, sub, trial, ask, shown = shown)

/** 厂商系统没开成时会先放下的几个（[MakerExtras]）：用户动过一个就重新试 */
private fun makerSwitch(pref: String, on: Boolean) {
  store.prefs().edit().putBoolean(pref, on).apply()
  engine.extras.forget()
}

private fun pref(k: String, def: Boolean = false) = store.prefs().getBoolean(k, def)

private var trying by mutableStateOf(false)

private fun tryVibrate() {
  trying = true
  Thread({
    val s = engine.tryVibrate()
    engine.ui.post {
      trying = false
      AppState.refresh()
      AppState.alert("试震动", s)
    }
  }, "try-vibrate").start()
}

/** 哪家的都管 / 只有一加、OPPO、realme 认的：别家的开着也不写 */
private const val ONLY_MAKER = "只管导入的厂商系统。"
private const val ONLY_OPLUS = "只管导入的一加、OPPO、realme 系统。"

/** 同址加速的一句话说明（比 RunMode.ACCEL 里的短）；没写的用那边的 */
private val ACCEL_SAY = mapOf(
  "accelSvc" to "少绕一次手机的信号", "accelLazy" to "用到哪页再补哪页", "accelTmpl" to "新进程从一个很小的进程复制", "accelWait" to "交接前先等一小会儿再睡，多费一点电",
  "accelIpi" to "内核开关中断时只记一笔", "accelContig" to "连着用新内存时一次给一整块，用的内存不变多", "accelHuge" to "请手机用 2 MB 的大页装虚拟机的内核",
)

/** 内核命令行后面加的参数。引擎的提示和日志里叫「附加内核参数」，是同一个 */
internal val BOOT_ARGS = DevText("args", "启动参数", "内核参数 附加内核参数 cmdline loglevel cohost 命令行", { engine.extraArgs() }, { v ->
  store.prefs().edit().apply { if (v.isBlank()) remove("extraArgs") else putString("extraArgs", v.trim()) }.apply()
}, "加在内置参数后面", {})

internal val DEV: List<DevSection> = listOf(
  // ---------------- 内核与启动 ----------------
  DevSection(DevPart.Boot, "args", "启动参数", listOf(BOOT_ARGS)),
  DevSection(DevPart.Boot, "opts", "开机选项", listOf(
    toggle(KsuSafeBoot.PREF, "KernelSU 安全模式", false, "模块 救砖 开不了机 ksu root 停用模块") {
      "下次开机停用所有模块，只触发一次。以后开机模块也停着，要到管理器里逐个打开；Root 照常能用。没装 KernelSU 的用不上"
    },
    toggle("verboseBoot", "详细开机日志", false, "verbose 调试 日志") { "日志会长很多，开机可能变慢，查完记得关" },
    toggle("bpfSkip", "跳过 bpf 加载", false, "gsi 应急 bpfloader 重启 安卓 16",
      ask = "打开「跳过 bpf 加载」？" to "这是 GSI（安卓 16）一直在约 27 秒处重启时的应急手段，不是修复：下次开机时，虚拟机的启动程序会让安卓跳过 bpfloader（负责把网络用的 bpf 程序装进内核）。" +
        "这样安卓不会再因为它失败而整机重启，也许能走到桌面；但没有这些 bpf 程序，联网、流量统计多半用不了，系统服务还可能反复崩溃。" +
        "日志里写着「bpfloader exit code：38」时才用，平时请保持关闭。它对所有虚拟机生效（安卓 14 也会跳过），所以只管下一次开机，开机后这个开关会自动关掉；" +
        "要让某一台 GSI 每次都跳过，在「启动参数」里写 vm.bpf_skip=1。") {
      "应急用，不是修复：只管下一次开机，对所有虚拟手机生效，联网多半不可用"
    },
    DevPick(RunMode.JIT_PREF, RunMode.JIT_TITLE, "bpf jit 联网 流量", RunMode.JIT_NAME, { engine.bpfJit() }, { store.prefs().edit().putString(RunMode.JIT_PREF, RunMode.JIT_VALUES[it]).apply(); engine.extras.forget() },
      { "管联网权限的小程序编译成机器码再跑，联网可能省一点 CPU。先选「只自测」：开机时试一遍就关上。没开到桌面时，App 会自动不带它再开" + engine.extras.note() }, trial = true),
    toggle(GuestDefaults.PREF_BATTERY_DEV, GuestDefaults.BATTERY_TITLE, GuestDefaults.BATTERY_DEV_DEF, "电量 电压 电池", trial = true, put = { makerSwitch(GuestDefaults.PREF_BATTERY_DEV, it) }) {
      "电量改由虚拟机内核里的一块电池给，应用也能读到电压和剩余容量" + (if (pref(GuestDefaults.PREF_BATTERY, true)) "" else "。要先打开「设置 → 更多」里的「电量跟随手机」") + engine.extras.note()
    },
    DevGo("selinux", "SELinux", "", null, { "每台虚拟机自己选严格还是宽容，在它的「设置」里" }, needVm = true) { AppState.jump(Route.VmSettings(it!!.id), VmAt.SELINUX) },
  )),
  DevSection(DevPart.Boot, "maker", "厂商系统", listOf(
    toggle(VmEngine.NO_STOPS_PREF, VmEngine.NO_STOPS_TITLE, false, "自己试 停用名单 组件 oplus") {
      "只给测试「自己试」用，只对厂商系统有用。App 里给它们写死了几个不启动的组件；打开后，自己试的那几次开机让它们照常启动，看 App 能不能自己找出来。平常开机不受影响"
    },
  )),
  // ---------------- 加速 ----------------
  DevSection(DevPart.Accel, "accel", null, RunMode.ACCEL.map { a ->
    toggle(a.pref, a.title, false, "同址加速 " + a.shortName + " " + a.args.joinToString(" "), put = { engine.setAccel(it, listOf(a.pref)) }) { ACCEL_SAY[a.pref] ?: a.desc }
  }),
  DevSection(DevPart.Accel, "common", null, listOf(
    toggle(CommonTune.PREF, CommonTune.TITLE, true, "原版 gsi 卡顿 java 堆 内存 后台 commontune", trial = true, put = { engine.tune.set(it) }) { engine.tune.desc() },
    DevPick(MakerBoost.PREF, MakerBoost.TITLE, "一加 oppo realme 卡顿 新加速 压缩内存 zram", MakerBoost.NAME, { engine.boost.level() }, { engine.boost.set(it) }, { engine.boost.desc() }, choices = { MakerBoost.choices() }),
    toggle(MakerBoost.STOCK_PREF, MakerBoost.STOCK_TITLE, false, "原版 gsi 压缩内存 zram stockboost", trial = true, put = { engine.boost.setStock(it) }) { engine.boost.stockDesc() },
    toggle(VmEngine.TOP_SHARE_PREF, VmEngine.TOP_SHARE_TITLE, true, "卡顿 滑动 topshare cpu.shares 抢核 后台 调度 时钟 um_sched_clock um_wake_heavy um_fifo_ui 实时 主线程", trial = true, put = { makerSwitch(VmEngine.TOP_SHARE_PREF, it) }) {
      "处理器不够用时（刚到桌面那半分钟最明显），正在用的应用先用，后台的排后面，但不会停；四分之一的核不给后台应用、大部分系统服务和 KernelSU 模块的脚本用。觉得更卡、点了没反应就关掉。只在同址模式里带。下次开机生效" + engine.extras.note()
    },
  )),
  DevSection(DevPart.Accel, "each", null, listOf(
    DevGo("each", CohostCheck.TITLE, "加速 测试 自测", null, { if (engine.cohostBusy) "测着…" + (engine.cohostLabel ?: "") else "每项单独开一次很短的虚拟机，看对不对、快多少；不动这台的数据" }, needVm = true) {
      AppState.go(Route.CohostCheck(it!!.id))
    },
  )),
  DevSection(DevPart.Accel, "maker", "厂商系统", listOf(
    toggle(VmEngine.QUEUES_PREF, VmEngine.QUEUES_TITLE, false, "一加 oppo realme 广播 卡顿 收广播减半", trial = true) {
      ONLY_MAKER + "同时最多两个应用在收广播（平常四个），解锁后少抢一点处理器。代价是有应用收得慢时，后面的闹钟、短信、推送可能迟到"
    },
  )),
  DevSection(DevPart.Accel, "ex", "实验和对比", listOf(
    toggle(RunMode.SYNC_PREF, RunMode.SYNC_TITLE, true, "同步 cohost_sync") { "这是修复，默认开。只在对比开机快慢，或者怀疑它出错时关" },
    toggle("forkTune", "spawn 自旋", false, "fork 实验 cohost_spawn_spin", trial = true) { "新进程交接时先等一下再睡，多烧一点电。和下一项分开量" },
    toggle("forkPin", "spawner 绑大核", false, "fork 实验 cohost_spawn_cpus", trial = true) { "把创建进程的线程放在最快的核上。先单独开，量过再和上一项一起试" },
    toggle(RunMode.TLB_BATCH_PREF, RunMode.TLB_BATCH_TITLE, false, "fork 实验 um_tlb_batch", trial = true,
      ask = "打开「${RunMode.TLB_BATCH_TITLE}」？" to "这是一个性能实验：给新进程、新程序同步内存映射时，把物理上连续的页合成一次，预期启动更快。" +
        "它改的是最敏感的一条路，没有在手机上跑过；万一出问题，表现会是进程读到旧数据或崩溃。下次开机才生效，随时可以在这里关掉；平时请保持关闭。") {
      "新进程少调几次手机的内核" + if (pref(RunMode.ACCEL[1].pref)) "。「${RunMode.ACCEL[1].title}」已经带上它了" else ""
    },
    toggle("cohostTest", "同址模式测试", false, "cohost 自检") { "开机时加上 ${VmEngine.COHOST_TEST_ARGS}" },
  ), fold = "默认就好"),
  // ---------------- 内存 ----------------
  DevSection(DevPart.Memory, "direct", null, listOf(
    DevPick(RunMode.DIRECT_PREF, RunMode.DIRECT_TITLE, "省内存 um_direct 映射 存储", RunMode.DIRECT_NAME, { engine.direct.mode() }, { engine.direct.setMode(it) }, { directSub() }, trial = true),
    DevGo("direct-del", "删掉「${RunMode.DIRECT_TITLE}」准备好的文件", "", null, { "这个功能关着，它们用不上。以后再打开会重新准备" }, value = { VmStore.sizeText(directKept()) }, gone = { directKept() == 0L }) {
      Thread({ engine.direct.deleteAll() }, "direct-delete").start()
    },
    toggle(MemFlow.CACHE_PREF, MemFlow.CACHE_TITLE, false, "归还内存 文件缓存", trial = true, shown = { pref(MemFlow.PREF) }) {
      "手机内存紧张时，再一小块一小块地丢掉没在用的文件缓存，读回来多就停。丢多了会更卡。开着时「${MemGive.TITLE}」不起作用。马上生效"
    },
    toggle(MemFlow.TRIM_PREF, MemFlow.TRIM_TITLE, false, "归还内存 后台应用", trial = true, shown = { pref(MemFlow.PREF) }) {
      "虚拟手机在后台、手机内存很紧张、又没什么可还的时候，关掉它里面在后台的应用，好过整台被系统关掉。马上生效"
    },
  )),
  DevSection(DevPart.Memory, "maker", "厂商系统", listOf(
    toggle(MemAuto.PREF, MemAuto.TITLE, false, "一加 oppo realme 运存 自动内存 6 gb", trial = true) {
      ONLY_MAKER + "内存选「自动」时，手机空得多就多给一点，最多 6 GB。给得多，手机剩得就少，切到后台更容易被系统关掉。下次开机生效"
    },
  )),
  // ---------------- 图形 ----------------
  DevSection(DevPart.Graphics, "gfx", null, listOf(
    DevPick("gfxMode", "渲染方式", "gfx 画面 花屏 异步 同步", VmEngine.GFX_MODE_NAME, { engine.gfxMode }, { engine.setGfxMode(it) },
      { VmEngine.GFX_MODE_DESC[engine.gfxMode] + if (engine.gfxModeStale()) "（重开 App 后生效）" else "" }),
    DevText("gpuDebug", "GPU 直通驱动的调试选项", "tu_debug turnip 花屏 错位 分块 gmem sysmem 驱动", { engine.gpuDebug() }, { engine.setGpuDebug(it) }, "只在画面不对时按要求填", ::askGpuDebug),
  )),
  DevSection(DevPart.Graphics, "draw", "画面和触摸", listOf(
    toggle(VmScreen.TOUCH_NOW_PREF, "触摸不攒批", true, "跟手 拖动 延迟", trial = true) { "手指的位置一到就送进虚拟机，可能更跟手，按着时多耗一点电。拖动变卡就关掉，马上生效" },
    toggle(VmScreen.TOUCH_AGE_PREF, "触摸带上真实的时间", true, "滑动 速度", trial = true) { "每个触摸点连同它发生的时间一起送，滑动的速度算得更准。内核太旧就和以前一样，马上生效" },
    toggle(PhoneVsync.PREF, PhoneVsync.TITLE, true, "vsync 刷新率 卡顿 重复帧", trial = true, put = { makerSwitch(PhoneVsync.PREF, it) }) {
      "虚拟机的每次刷新和手机屏幕对齐，少一些隔一阵卡一下。只认安卓 14 自带的图形服务，画面不对就关掉。只在同址模式里带。下次开机生效" + engine.extras.note()
    },
    toggle(SfTiming.PREF, SfTiming.TITLE, false, "合成服务 surfaceflinger 掉帧 漏帧 卡顿 高刷 sfdepth vm.sf.depth", trial = true, put = { makerSwitch(SfTiming.PREF, it) }) {
      "给安卓的合成服务多半个周期，上一帧没画完也不丢这一帧，滑动可能更顺；触摸可能慢几毫秒，图形占的内存可能多一点。只在同址模式、高于 75 Hz、安卓 14 以上时起作用。没在手机上试过，开不了机时用安全模式开，会不带它。下次开机生效" + engine.extras.note()
    },
    toggle(VmGfx.ONE_GO_PREF, VmGfx.ONE_GO_TITLE, true, "合成和送显一次做完 合成服务 hwc 延迟 帧 掉帧 整屏 compose", trial = true, put = { makerSwitch(VmGfx.ONE_GO_PREF, it) }) {
      "虚拟机不再自己先拼一整屏，几层画面交给手机一次拼好直接显示，每一帧早一点。有模糊、阴影的画面还是虚拟机自己拼。只认安卓 14 自带的图形服务，只在同址模式里带。画面不对就关掉。重开 App、再开虚拟机后生效" + engine.extras.note()
    },
    toggle(VmGfx.CTX_GUARD_PREF, "图形上下文建不出来时重试", true, "崩溃 opengl", trial = true) { "手机的图形驱动没答应时，等一会儿再试。关掉的话，应用可能一画图就崩。重开 App 后生效" },
    toggle(CtxRelief.PREF, "图形上下文快用完时请后台应用放掉", true, "崩溃 opengl 32 闪退", trial = true) { "手机给每个 App 的个数有限，虚拟机里所有应用一起用。快满时请后台应用放掉，实在不够就结束几个缓存着的。关掉的话，应用开多了，新开的可能闪退。重开 App 后生效" },
    toggle(VmGfx.DIRECT_PREF, "直接送手机的合成器", true, "延迟 拷贝 帧", trial = true) { "每帧少拷贝一次。要安卓 10 以上，出了错会自动退回原来的办法。重开 App 后生效" },
    toggle(VmGfx.POST_ASYNC_PREF, "直接送时不等显卡画完", true, "延迟 卡顿 帧 gpu 直通 撕裂 花屏", trial = true) { "要开着上面那个，只管 GPU 直通的画面：交给手机时不再等显卡画完，等不到会自动退回。画面撕裂、花屏就关掉。重开 App 后生效" },
    toggle(VmGfx.PRESENT_AT_PREF, "画面早一点交，到点再换", true, "滑动 卡顿 掉帧 漏帧 延迟 跟手 余量 惯性 presentat", trial = true) {
      "每一帧早画好约 4 毫秒，并写明哪一次刷新才换上去，偶尔画晚一点也不会卡一下。代价：手指动了以后，画面会晚大约 4 毫秒才跟上；松手后的惯性滑动里最多晚一次刷新多一点。玩很讲究跟手的游戏觉得慢，就关掉。要开着「" + PhoneVsync.TITLE + "」和「直接送手机的合成器」，手机要安卓 13 以上，最多多占两屏大小的内存。没在手机上试过，重开 App 后生效"
    },
    toggle(VmGfx.PICK_FOUR_PREF, "送显多备一块缓冲", true, "直接送 等缓冲 掉帧 卡顿 第四块", trial = true) { "要开着「直接送手机的合成器」：先挑手机真的用完了的缓冲，不够就再多备一块，多占一屏大小的内存。关掉就和以前一样只有三块。重开 App 后生效" },
    toggle(VmGfx.BIN_FMT_PREF, "应用别白存着色器", true, "gpu 程序 二进制 缓存 冷启动 打开应用 卡顿 opengl 转发", trial = true) { "只管不用 GPU 直通的画面。应用会把编好的 GPU 程序存起来，可手机收不回去，每次还是重编。开着时告诉应用不用存，第二次以后打开可能快一点；第一次不会变快。画面不对就关掉，重开 App 后生效" },
    toggle(GuestRefresh.PIN_PREF, GuestRefresh.PIN_TITLE, true, "一加 oppo realme 120hz 高刷 帧率 卡顿", trial = true) {
      ONLY_OPLUS + "它们会自己换刷新率，滑动就一顿一顿的；开着时一直用这台设置里选的那一档。关掉就放回系统原来的设置。下次开机生效"
    },
    toggle(GuestRefresh.ADOPT_PREF, GuestRefresh.ADOPT_TITLE, true, "一加 oppo realme 120hz 高刷 帧率 fpsadopt", trial = true) {
      ONLY_OPLUS + "多用几种办法看系统实际的刷新率。开机时画面不在前台就不改它，画面跟着它；没换成会记下来，过一会儿再试。关掉就和以前一样。下次开机生效"
    },
    toggle(GuestRefresh.HOLD_PREF, GuestRefresh.HOLD_TITLE, true, "一加 oppo realme 120hz 90hz 高刷 帧率 卡顿 应用 romfpshold", trial = true) {
      ONLY_OPLUS + "它会按打开的是哪个应用换到 90，手机的屏还是 120，滑动就一步长一步短。开着时和手机用同一档，更流畅，也多费一点电；虚拟机里自己选过刷新率、开着省电时不动。关掉就放回去。下次开机生效"
    },
  )),
  DevSection(DevPart.Graphics, "smooth", "测流畅度", listOf(
    toggle("smoothBtn", "画面里显示测流畅度", false, "帧率 fps 卡顿") { "画面的「工具」里多一个「测流畅度」" },
    DevToggle("swipe", "测流畅度时自动滑动", "帧率", true, { engine.autoSwipe }, { engine.autoSwipe = it }, { "关掉就自己在画面里滑" }),
    DevToggle("atrace", "同时录 atrace", "trace 调度", false, { engine.trace }, { engine.trace = it }, { "整个测量期间都录，会拖慢画面，只留最后一段。只在看调度时开" }),
    toggle(SlideWatch.PREF, "记下每次滑动", true, "诊断摘要 卡顿") { "只记不改画面：每一帧在哪一段耽误了，写进诊断摘要。马上生效" },
    DevToggle(SlideWatch.WAIT_PREF, "滑动时推后诊断", "卡顿 开机后 自动诊断 diagwait", true, { store.prefs().getInt(SlideWatch.WAIT_PREF, SlideWatch.WAIT_SEC) > 0 },
      { store.prefs().edit().putInt(SlideWatch.WAIT_PREF, if (it) SlideWatch.WAIT_SEC else 0).apply() },
      { "开机后 App 会自己跑几次诊断，正在滑的时候往后推，最多一分钟，免得拖慢画面。自己点的诊断不推。关掉就到点就跑。马上生效" }),
    toggle(VmEngine.LATE_PREF, VmEngine.LATE_TITLE, true, "卡顿 开机后 推后 错开 diaglate", trial = true) {
      "刚到桌面那半分钟系统最忙，用同址模式开时（导入的厂商系统哪种模式都是），App 自己的几次诊断往后推 35 秒。只推 App 自己的，系统和应用照常。下次开机生效"
    },
    toggle(VmEngine.AUTO_PREF, VmEngine.AUTO_TITLE, true, "卡顿 开机后 后台 wifi autolow", trial = true) {
      "App 自己到点跑的小脚本（复看 Wi-Fi、记点开应用）放进虚拟机的后台组，Wi-Fi 连上以后也少看几遍；用了多少 CPU 写进日志。系统给后台组分得少的（比如 Flyme）核不够时才真的让，分得一样多的用处很小。你点的、连 Wi-Fi 那几步不让。关掉就和以前一样。马上生效"
    },
    toggle(AppOpens.PREF, AppOpens.TITLE, true, "诊断摘要 冷启动 热启动 慢 openlog", trial = true) { "只记不改：每个应用打开花了多久，写进诊断摘要。从后台切回来的系统自己不记，这里也没有。手停下来以后才去读，一次开机最多十次。下次开机生效" },
  )),
  // ---------------- 测试 ----------------
  DevSection(DevPart.Test, "near", "常用", listOf(
    DevGo("cmp", "两种模式对比", "测速 跑分 快速模式 安全模式", Ic.Gauge, { if (engine.perfBusy) "测着…" else if (!engine.booted()) "开机后才能测：快速、安全各测一遍，约 5 分钟" else engine.compareSubtitle() },
      enabled = { engine.booted() && !engine.perfBusy }) { confirmCompare() },
    DevGo("net", "网络诊断", "联网 断网 wifi 上不了网", Ic.Globe, { if (engine.booted()) "看虚拟机的网卡和联网检测" else "开机后才能测：看虚拟机的网卡和联网检测" }, enabled = { engine.booted() && !engine.sceneBusy }) {
      engine.netDiagnose()
      engine.current?.let { AppState.go(Route.Log(it.id)) }
    },
    DevGo("vib", "试震动", "振动 触感 马达 没震", Ic.Pulse, { if (trying) "试着…" else if (engine.booted()) "从虚拟手机里震一下，再直接从手机震一下，看断在哪一段" else "开机后才能试" }, enabled = { engine.booted() && !trying }) { tryVibrate() },
    DevGo("slide", SlideTest.TITLE, "卡顿 帧率 流畅 掉帧 比一比", Ic.Gauge, { "App 自己上下滑 20 秒，看卡在哪一段；也能把一个设置来回换着比" }) { AppState.go(Route.SlideTest) },
    DevGo("gap", Gap.TITLE, "跑分 差距 慢几倍", Ic.Gauge, { if (engine.gap.busy) "测着…" else "同一套测试在手机和虚拟机里各做几遍，看每一项慢几倍（快速约四分钟）" }) { AppState.go(Route.Gap) },
    DevGo("gpu", GpuCheck.TITLE, "显卡 直通 图形 字形图 花字 花屏 色块 三分钟 分块 快慢", Ic.Chip, { if (engine.gpuCheckBusy) "测着…" + GpuCheck.NAME[engine.gpuCheckPart] else "手机上和虚拟机里各画一遍，看这台手机能不能用 GPU 直通。字偶尔花掉也在这里测" }, needVm = true) {
      AppState.go(Route.GpuCheck(it!!.id))
    },
    DevGo("kcheck", KernelCheck.TITLE, "kernel 内核", Ic.Chip, { if (engine.kernelCheckBusy) "测着…" else "开一次很短的虚拟机，看内核缺哪些安卓 10–17 要用的东西" }, needVm = true) { AppState.go(Route.KernelCheck(it!!.id)) },
    DevGo("disk", DiskCheck.TITLE, "加密 存储 磁盘", Ic.Gauge, { if (engine.diskCheckBusy) "测着…" else "开一次很短的虚拟机，看加密的磁盘会慢多少（约一分半）；不动这台的数据" }, needVm = true) { AppState.go(Route.DiskCheck(it!!.id)) },
    DevGo("rom", RomScan.TITLE, "刷机包 厂商 payload ota 一加 oppo realme 缺什么", Ic.Help, { romSub() }) { AppState.go(Route.Import) },
    DevGo("m0", "M0 基准", "测速 跑分 实验室 性能 只测手机 仅手机 基线 测试记录", Ic.Gauge, { if (engine.perfBusy) "测着…" else "同一组测试在虚拟机里和手机上跑，看慢几倍；也能只测手机" }) { AppState.go(Route.Lab) },
  )),
  DevSection(DevPart.Test, "far", "探路", listOf(
    DevGo("bench", "机制测试", "系统调用 缺页 进程切换", Ic.Chip, { "宿主和虚拟机内核的系统调用、缺页、进程切换" }) { AppState.go(Route.Bench) },
    DevGo("kperf", KPerf.TITLE, "kperf 性能", Ic.Chip, { if (engine.kperf.busy) "测着…" else if (engine.kperf.watching) "正在看虚拟机的线程…" else "不开虚拟机，量几件决定内核下一步怎么改的事（约一分半）" }) { AppState.go(Route.KPerf) },
    DevGo("scene", "Settings 复现并抓崩溃", "崩溃 堆栈", Ic.Chip, {
      if (engine.sceneBusy) "抓着…通常 1 到 3 分钟，别操作虚拟机" else (if (engine.booted()) "" else "开机后才能做：") + "开 Settings 和时钟、抓崩溃堆栈，结果在诊断摘要最前面"
    }, enabled = { engine.booted() && !engine.sceneBusy && !engine.perfBusy }) { if (engine.sceneRun()) engine.current?.let { AppState.go(Route.Log(it.id)) } },
    DevGo("m1", "同址模式 M1", "cohost 入口", Ic.Chip, { if (engine.m1Busy) "测着…" else "入口往返耗时（不用开虚拟机）" }, enabled = { !engine.m1Busy && !engine.gpuBusy }) { engine.m1Run() },
    DevGo("c0", "同址模式 C0", "cohost", Ic.Chip, { "四个未知数的探路测试" }, enabled = { !engine.m1Busy && !engine.gpuBusy }) { engine.c0Run() },
    DevGo("g0", "GPU 直通 G0 探路", "显卡 kgsl", Ic.Chip, { gpuDoing() ?: "不开虚拟机，只读查询手机 GPU 驱动，约 20 秒，结果进诊断摘要" }, enabled = { engine.gpuBlocked() == null }) { confirmGpuG0() },
    DevGo("g0c", "GPU 直通 G0C 测量", "显卡 vulkan", Ic.Chip, { gpuDoing() ?: "五项测量：库 ABI、Vulkan 能力、每帧调用数、显存对象、句柄改写（约 1 到 3 分钟）" }, enabled = { engine.gpuBlocked() == null }) { confirmGpuG0c() },
    DevGo("qti", "QTI 句柄单项测试", "显卡 gralloc", Ic.Chip, { gpuDoing() ?: "只测句柄这一项，和 G0C 里的第 5 项是同一份代码，通常 30 到 60 秒" }, enabled = { engine.gpuBlocked() == null }) { confirmGpuQti() },
    DevGo("g0b", "GPU 直通 G0B 追踪 + 出图环路", "显卡 ioctl", Ic.Chip, { gpuDoing() ?: "真实 GL / Vulkan 的 ioctl 追踪、出图环路（会弹全屏测试画面），含 G0" }, enabled = { engine.gpuBlocked() == null }) { confirmGpuG0b() },
    DevToggle("ramp", "G0B 同时跑内存斜坡", "显存", false, { engine.gpuRamp }, { engine.setGpuRamp(it) }, { "最多申请 512 MB（手机内存的 3% 封顶），可能让后台应用被清理。重开 App 回到关" },
      ask = "同时跑内存斜坡？" to "G0B 最后会向 GPU 驱动逐步申请内存，每步 32 MB，最多 512 MB（不超过手机内存的 3%，可用内存低于 25% 或系统报低内存就立刻停并释放）。" +
        "这是探路里唯一可能让后台应用被系统清理的一项，跑完内存全部释放。只在你不介意后台应用被清掉时开。",
      enabled = { !engine.gpuBusy }, icon = Ic.Chip),
  ), fold = "只在开发者让你跑的时候用"),
  // ---------------- 设置 → 更多：整个 App 共用 ----------------
  DevSection(null, "save", "省内存、少卡顿", listOf(
    toggle(MemGive.PREF, MemGive.TITLE, true, "归还内存 被杀 后台 被关掉 省内存", put = { store.prefs().edit().putBoolean(MemGive.PREF, it).remove(MemGive.PREF_OFF).apply() }) {
      "切到后台、手机内存不多时，把虚拟手机空着的内存还给手机。马上生效" + if (pref(MemGive.PREF_OFF)) "。上次归还后不到一分钟虚拟机就出错停了，自动关掉了" else ""
    },
    toggle(VmEngine.LEAN_PREF, VmEngine.LEAN_TITLE, true, "一加 oppo realme 卡顿 动画 毛玻璃 后台应用", trial = true) {
      ONLY_MAKER + "一加、OPPO、realme 的：关掉毛玻璃和部分动画，停掉十几个用不上的后台应用，并告诉系统没有基带。别家的只是开机时不叫醒几个用不上的接收者（安卓、高通、联发科的），并告诉系统没有基带。关掉这个开关，停掉的应用会回来，但它们自己的数据是空的。下次开机生效"
    },
    toggle(CrashWatch.PREF, CrashWatch.TITLE, true, "一加 oppo realme 崩溃 重启 服务 停用 卡顿 发热 crashstop", trial = true) {
      "到桌面以后，五分钟里崩了四回、每次又被拉起来的后台服务，导入的厂商系统里自动停掉，停了更糟就放回；别的系统只提示。不是一加那种布局的厂商系统，常驻的系统程序一起来就崩、一分钟三十回以上停不下来的，给当前用户停用那一整个程序，它的数据留着（只在安卓 16 上做）。系统离不开的和你自己装的都不停。停了谁在「App 自己改的地方」，能一个个放回。下次开机生效"
    },
  )),
)

/** 「开发与测试」里的开关和选项（不含「设置 → 更多」那两个） */
internal val DEV_SETTINGS: List<DevSetting<*>> = DEV.filter { it.part != null }.flatMap { it.rows }.filterIsInstance<DevSetting<*>>()

/** 改动过的：和默认值不一样的。读的是引擎和 prefs，调用的地方要跟着 tick 重读 */
internal fun devChanged(): List<DevSetting<*>> = DEV_SETTINGS.filter { it.changed }

/** 「系统文件直接映射」的说明，后面跟着现在做到哪了、上次用得怎么样（要读文件，在后台算） */
@Composable
private fun directSub(): String {
  val d = engine.direct
  val now = rememberOff("", d.mode(), d.seq.get(), d.percent, d.active(), engine.runMode(), engine.running(), engine.busy) { d.status() }
  return "常用的系统文件解开存一份，虚拟机直接用，想省的是内存和反复解压的时间。每个在用的系统多占最多 1.5 GB 存储，虚拟机关着时在后台准备；手机热、省电、电量低、空间不够时先不做。" +
    "先选「${RunMode.DIRECT_NAME[1]}」。连着 ${BadBoots.MAX} 次没开起来会自动关掉。只在快速模式有效，下次开机生效" + listOf(now, d.last()).filter { it.isNotEmpty() }.joinToString("") { "。$it" }
}

/** 功能关着、以前准备好的文件还占多少 */
@Composable
private fun directKept(): Long {
  val d = engine.direct
  return rememberOff(0L, d.mode(), d.seq.get(), d.active()) { if (d.mode() == 0) d.bytes() else 0L }
}

/** 哪个 GPU 探路在跑；没在跑是 null */
private fun gpuDoing(): String? = if (!engine.gpuBusy) null else when (engine.gpuRunKind) {
  3 -> "QTI 单项在跑（通常 30 到 60 秒）…"
  2 -> "G0C 在跑（约 1 到 3 分钟）…"
  1 -> "G0B 在跑（约 1 到 2 分钟）…"
  else -> "G0 探路在跑（约 20 秒）…"
}
