package com.xycs.vmbench

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

// ---------------- 页面和导航 ----------------

/** 某一台的页面，id 是哪台 */
sealed interface VmRoute : Route {
  val id: String
}

sealed interface Route {
  /** 三个底部导航页（设备 / 系统 / 设置）：栈里只有 Home + 这一页 */
  data object Home : Route
  data object Library : Route
  data object AppSettings : Route

  data object Welcome : Route
  /** 建第一台、新建时的进度 */
  data object Preparing : Route
  /** 新建虚拟手机（系统、屏幕、内存、处理器、名字，更多设置就地展开） */
  data object NewSystem : Route
  /** 详情：运行中 / 已关机 / 开机中 / 开机失败，页面里按状态分 */
  data class Detail(override val id: String) : VmRoute
  data class Screen(override val id: String) : VmRoute
  data class VmSettings(override val id: String) : VmRoute
  /** 虚拟机设置 › 备份与重置 */
  data class VmBackup(override val id: String) : VmRoute
  /** 虚拟机设置 › 高级 */
  data class VmAdvanced(override val id: String) : VmRoute
  /** 虚拟机设置 → Wi-Fi */
  data class VmWifi(override val id: String) : VmRoute
  /** 手机信息：型号、序列号、网卡地址…… */
  data class DeviceInfo(override val id: String) : VmRoute
  /** 设备信息 › 其他参数 */
  data class DeviceMore(override val id: String) : VmRoute
  /** 隐私权限：传感器、定位…… */
  data class Privacy(override val id: String) : VmRoute
  /** 使用记录：位置、相机、传感器用过几次 */
  data class Usage(override val id: String) : VmRoute
  data class Ksu(override val id: String) : VmRoute
  /** Root › 手动安装 */
  data class KsuManual(override val id: String) : VmRoute
  data class Snapshots(override val id: String) : VmRoute
  /** 厂商系统：App 自己改的地方，每处一个开关 */
  data class Adapt(override val id: String) : VmRoute
  data class Transfer(override val id: String) : VmRoute
  /** 从虚拟机取回文件：看虚拟机里的目录、多选 */
  data class GuestFiles(override val id: String) : VmRoute
  /** 自检 */
  data class SelfCheck(override val id: String) : VmRoute
  /** 开发与测试 → 同址逐项测试 */
  data class CohostCheck(override val id: String) : VmRoute
  /** 开发与测试 → GPU 直通测试 */
  data class GpuCheck(override val id: String) : VmRoute
  /** 开发与测试 → 内核能力 */
  data class KernelCheck(override val id: String) : VmRoute
  /** 开发与测试 → 磁盘加密测速 */
  data class DiskCheck(override val id: String) : VmRoute
  data class Floating(override val id: String) : VmRoute
  /** 出问题了：分享、看日志、自检放一起 */
  data class Trouble(override val id: String) : VmRoute
  data class Log(override val id: String) : VmRoute
  data class LogFile(override val id: String, val path: String) : VmRoute
  /** 导入系统：通用系统和厂商刷机包一个入口（ImportScreen.kt） */
  data object Import : Route
  /** 下载系统：官方 GSI 的清单 */
  data object DownloadSystem : Route
  /** 清单里一份系统的说明，id 是 GsiCatalog 的 */
  data class SystemInfo(val id: String) : Route
  /** 已安装的系统，id 是 VmConfig.STOCK 或者导入系统的编号；原版还没下载时是它的下载页 */
  data class SystemHere(val id: String) : Route
  data object ImportBackup : Route
  data object Storage : Route
  data object Developer : Route
  /** 开发与测试里的一组 */
  data class DevGroup(val part: DevPart) : Route
  /** 开发者选项 → 画面 → 容错与缓存、缓冲与时序、厂商系统刷新率、诊断记录 */
  data class DevMore(val sub: DevSub) : Route
  /** 开发与测试 → 测试 → M0 基准：测速、两种模式的结果（以前底栏的「实验室」） */
  data object Lab : Route
  data object Bench : Route
  /** 开发与测试 → 性能探针 */
  data object KPerf : Route
  /** 开发与测试 → 和真机对比 */
  data object Gap : Route
  /** 开发与测试 → 滑动测试 */
  data object SlideTest : Route
  data object Help : Route
  /** 设置 → 更多：声音、音量键、语言、电量、省内存 */
  data object MoreSettings : Route
  /** 设置 → 帮助和关于：使用说明、版本 */
  data object About : Route
  /** 关于 → 开源许可、第三方组件 */
  data object Licenses : Route
  data object ThirdParty : Route
  /** 一份许可证的全文（assets/licenses 里的文件名） */
  data class LicenseText(val file: String) : Route
  /** 设置 › 语言 */
  data object Language : Route
  /** 开发与测试 → 远程测试（默认关闭，开关不存盘） */
  data object RemoteLab : Route
  /** 远程测试 → 令牌与密钥 */
  data object RemoteLabSecrets : Route
}

/** 开发与测试分成的几组 */
enum class DevPart(val label: Int, val about: Int) {
  Boot(R.string.setting_dev_boot, R.string.setting_dev_boot_sub), Accel(R.string.setting_dev_accel, R.string.setting_dev_accel_sub), Memory(R.string.setting_dev_memory, R.string.setting_dev_memory_sub),
  Graphics(R.string.setting_dev_graphics, R.string.setting_dev_graphics_sub), Test(R.string.setting_dev_test, R.string.setting_dev_test_sub);

  val title: String get() = Words.get(label)
}

/** 画面那一组的下级页 */
enum class DevSub(val label: Int) {
  Cache(R.string.setting_dev_cache), Buffers(R.string.setting_dev_buffers), Maker(R.string.setting_dev_maker_hz), Record(R.string.setting_dev_record);

  val title: String get() = Words.get(label)
}

/** 手机这边的事（选文件、分享、重开 App……），VmActivity 实现 */
interface Host {
  fun pick(mimes: Array<String>, cb: (android.net.Uri) -> Unit)
  /** 一次选多个文件；什么都没选不回调 */
  fun pickMany(mimes: Array<String>, cb: (List<android.net.Uri>) -> Unit)

  /** 选一个文件夹 */
  fun pickTree(cb: (android.net.Uri) -> Unit) {}
  /** 让人选一个位置新建文件（备份导出、安卓 10 以下存文件），回调它的 Uri */
  fun createDoc(name: String, cb: (android.net.Uri) -> Unit)
  fun share(text: String, title: String)
  fun copy(text: String)
  /** 把文字存成手机 Download 里的一个文件，返回它的 Uri；存不了（安卓 10 以下、不让写）返回 null 并提示。哪个线程调都行。 */
  fun saveText(name: String, text: String): android.net.Uri?
  /** 同上，内容由 write 往流里写（大文件用，放后台线程调）。subDir 不为空就放进 Download/subDir */
  fun saveFile(name: String, mime: String = "text/plain", subDir: String? = null, write: (java.io.OutputStream) -> Unit): android.net.Uri?
  /** 用系统分享把 saveText / saveFile 存的文件发出去 */
  fun shareFile(uri: android.net.Uri, title: String, mime: String = "text/plain")
  fun toast(msg: String)
  fun relaunch(bootId: String?)
  fun openUrl(url: String)
  fun requestNotifications()
  fun openDevSettings()
  /** 问手机要定位权限（fine = 要准的）。cb 收到最后允许到哪一步：DevHub.NONE / COARSE / FINE；已经允许了就直接回 */
  fun askLocation(fine: Boolean, cb: (Int) -> Unit)
  /** 问手机要相机权限，cb 收到最后许没许；已经允许了就直接回 */
  fun askCamera(cb: (Boolean) -> Unit)
  /** 手机设置里这个 App 的那一页（权限在里面） */
  fun openAppInfo()
  /** 手机设置里的定位开关 */
  fun openLocationSettings()
  fun screenshot(view: android.view.View?)
  fun setLandscape(on: Boolean?)
  /** 这台手机开不了画中画小窗的原因；null = 可以 */
  fun pipBlocked(): String?
  /** 缩成画中画小窗，画面 w×h；没开成返回 false */
  fun enterPip(w: Int, h: Int): Boolean
}

/**
 * 弹窗：确认 / 提示 / 输入；items 不为空时是「选一项」列表（选中即关，回调 onPick）。
 * extra = 第三个按钮（「直接恢复」），这时竖着排：confirm 一行，cancel 和 extra 一行；check = 按钮上面的一个开关，按确定时看它的 on
 */
class DialogSpec(
  val title: String,
  val message: String? = null,
  val confirm: String = Words.get(R.string.base_ok),
  val danger: Boolean = false,
  val cancel: String? = Words.get(R.string.base_cancel),
  val input: String? = null,
  val inputHint: String = "",
  val onConfirm: (String) -> Unit = {},
  val items: List<String>? = null,
  val selected: Int = -1,
  val onPick: (Int) -> Unit = {},
  val extra: String? = null,
  val extraDanger: Boolean = false,
  val onExtra: () -> Unit = {},
  /** 点了取消、点了外面、按了返回 */
  val onCancel: () -> Unit = {},
  val check: DialogCheck? = null,
  /** 输入的是密码：键盘不记、不联想。字照样看得见，省得再输一遍核对 */
  val secret: Boolean = false,
)

/** 弹窗里的一个开关（「拍完自动开机」） */
class DialogCheck(val title: String, val sub: String?, on: Boolean) {
  var on by mutableStateOf(on)
}

/** 全局的界面状态：页面栈、弹窗；tick 每次虚拟机状态变化 +1（读它的界面会跟着重画） */
object AppState {
  var tick by mutableIntStateOf(0)
  val stack = mutableStateListOf<Route>(Route.Home)
  var dialog by mutableStateOf<DialogSpec?>(null)

  /** 从下面升起的面板（[SheetHost] 画）；设成 null 就收下去，换页时自己收 */
  var sheet by mutableStateOf<SheetSpec?>(null)

  /** 正要跳过去闪一下的地方，[jump] 设、那一行闪了以后自己清 */
  internal var jumpTo by mutableStateOf<JumpTo?>(null)
  lateinit var host: Host
  val draft = Draft()

  /** 深色模式：0 跟随系统，1 浅色，2 深色（存在 prefs 的 theme；VmActivity.onCreate 里读进来） */
  private var themeState by mutableIntStateOf(0)
  val theme: Int get() = themeState

  /** 开机中页的「开好后自动进入画面」开关：null = 用这台自己的设置（c.autoEnter），只管这一次开机 */
  var autoEnterOnce by mutableStateOf<Boolean?>(null)

  /** 现在缩成画中画小窗了（VmActivity 里改）：画面页只留画面 */
  var inPip by mutableStateOf(false)

  /** 底部导航的三页：显示导航条，返回键回首页 */
  val tabs: Set<Route> = setOf(Route.Home, Route.Library, Route.AppSettings)

  val top: Route get() = stack.last()

  fun go(r: Route) {
    stack.add(r)
  }

  /** 打开 r（已经在那就不再开一层），滚到 at 那一行闪一下。at = 那一项的 key 或「项 key/行名」，和那边写的 `Modifier.flash(at)` 一样 */
  fun jump(r: Route, at: String) {
    jumpTo = JumpTo(r, at)
    if (top == r) return
    if (r in tabs) selectTab(r) else go(r)
  }

  /** 去 r：下面已经有它就退到那一层，没有才推一层。能绕回来的入口（画面 → 工具 → 设置 → Root → 画面）用它，不然越叠越多 */
  fun goBackTo(r: Route) {
    val i = stack.lastIndexOf(r)
    if (i >= 0) while (stack.lastIndex > i) back() else go(r)
  }

  fun back() {
    if (stack.size > 1) stack.removeAt(stack.lastIndex)
  }

  /** 页面里自己等到了什么、要退回去时用它：r 已经不在最上面了（正在退、又开了别的）就什么也不做，不会多退一层 */
  fun backFrom(r: Route) {
    if (top == r) back()
  }

  /** 系统的返回（返回键、边上滑）会露出栈里第几页；-1 = 没有了，交给系统。正在创建页回首页，和它左上角的返回一样 */
  internal fun sysBackIndex(): Int = if (stack.size > 1 && top == Route.Preparing) 0 else stack.size - 2

  internal fun sysBack() {
    if (top == Route.Preparing) reset() else back()
  }

  /** 回到首页，再打开 r（比如新建完进详情） */
  fun reset(vararg r: Route) {
    stack.clear()
    stack.add(Route.Home)
    stack.addAll(r)
  }

  /** 切底部导航：栈变成 [首页] 或 [首页, r]，所以在系统、设置按返回都回首页 */
  fun selectTab(r: Route) {
    stack.clear()
    stack.add(Route.Home)
    if (r != Route.Home) stack.add(r)
  }

  /** 这台的 概览 / 设置 / Root / 日志 之间切换：换掉栈顶而不是叠一层，返回键回到进这一组页面之前的那页 */
  fun replaceTop(r: Route) {
    if (stack.isEmpty()) stack.add(r) else stack[stack.lastIndex] = r
  }

  fun setTheme(i: Int) {
    val v = i.coerceIn(0, 2)
    themeState = v
    try {
      store.prefs().edit().putInt("theme", v).apply()
    } catch (e: Exception) {  // 存不了就只管这一次
    }
  }

  /** VmActivity.onCreate 里调：把存下来的深色模式读进来 */
  fun loadTheme(v: Int) {
    themeState = v.coerceIn(0, 2)
  }

  /** 引擎说有东西变了（界面线程，引擎那边已经攒过 200 毫秒） */
  fun refresh() {
    tick++
    Readings.sample()
    PhoneStill.keep(stillKey(engine.current))
    LastFrame.keep()
  }

  fun confirm(title: String, message: String?, confirm: String = Words.get(R.string.base_ok), danger: Boolean = false, onYes: () -> Unit) {
    dialog = DialogSpec(title, message, confirm, danger, onConfirm = { onYes() })
  }

  fun alert(title: String, message: String) {
    dialog = DialogSpec(title, message, Words.get(R.string.base_got_it), cancel = null)
  }

  fun ask(title: String, initial: String, hint: String = "", message: String? = null, confirm: String = Words.get(R.string.setting_btn_save), onOk: (String) -> Unit) {
    dialog = DialogSpec(title, message, confirm, input = initial, inputHint = hint, onConfirm = onOk)
  }

  /** 从一列选项里选一个（选中就关；没有确认按钮） */
  fun choose(title: String, items: List<String>, selected: Int, onPick: (Int) -> Unit) {
    dialog = DialogSpec(title, null, Words.get(R.string.base_cancel), cancel = null, items = items, selected = selected, onPick = onPick)
  }
}

/** 新建时的草稿 */
class Draft {
  var name by mutableStateOf("")
  var system by mutableStateOf(VmConfig.STOCK)
  var cloneFrom by mutableStateOf<String?>(null)
  var cpus by mutableIntStateOf(4)
  var memMb by mutableIntStateOf(0)
  var res by mutableIntStateOf(VmStore.RES_FOLLOW)
  var dpi by mutableIntStateOf(0)
  /** 屏幕刷新率，0 = 自动 */
  var refresh by mutableIntStateOf(0)
  var root by mutableStateOf(VmConfig.ROOT_OFFICIAL)
  var net by mutableStateOf(true)
  /** 机型：DeviceModels 里的编号，空 = 跟随系统 */
  var model by mutableStateOf("")

  /**
   * 选这个系统。厂商的系统默认不上网、不装 Root（它的账号、云服务都不该在不知情时连出去；Root 在一加系统上能用，要就自己开），都能在「更多设置」里改；
   * 换回别的系统时恢复平常的默认
   */
  fun use(key: String, store: VmStore) {
    val was = store.isMaker(system)
    val now = store.isMaker(key)
    system = key
    if (was == now) return
    net = !now
    root = if (now) VmConfig.ROOT_NONE else VmConfig.ROOT_OFFICIAL
  }

  fun reset(store: VmStore) {
    name = store.freeName(Words.get(R.string.phone_default_name))
    system = VmConfig.STOCK
    cloneFrom = null
    cpus = minOf(4, VmStore.maxCpus())
    memMb = 0
    res = VmStore.RES_FOLLOW
    dpi = 0
    refresh = 0
    root = VmConfig.ROOT_OFFICIAL
    net = true
    model = ""
  }
}

/** 整个 App 一个引擎（VmActivity.onCreate 里设） */
lateinit var engine: VmEngine
val store: VmStore get() = engine.store

/**
 * 虚拟机状态一变就重画 content（读 AppState.tick）。把它包在最小的一块里，别放在带画面（SurfaceView）的页面根上。
 */
@Composable
fun LiveTick(content: @Composable () -> Unit) {
  // 光读 tick 不够：content 里参数没变的组件（比如 ImportBody()）会被 Compose 跳过，页面停在旧样子——引擎的字段不是 Compose 的状态。
  // 静态的 CompositionLocal 一变，里面整块都重画，不跳过
  androidx.compose.runtime.CompositionLocalProvider(LocalTick provides AppState.tick, content = content)
}

private val LocalTick = androidx.compose.runtime.staticCompositionLocalOf { 0 }
