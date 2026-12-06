package com.xycs.vmbench

import android.view.MotionEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.LinearProgressIndicator
import top.yukonga.miuix.kmp.basic.ProgressIndicatorDefaults
import top.yukonga.miuix.kmp.basic.Slider
import top.yukonga.miuix.kmp.basic.SliderDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import java.util.Locale

/** 按页面栈顶显示哪一页 */
@Composable
fun Pages() {
  when (val r = AppState.top) {
    Route.Home -> HomePage()
    Route.Welcome -> WelcomePage()
    Route.Preparing -> PreparingPage()
    Route.NewSystem -> NewSystemPage()
    Route.NewHardware -> NewHardwarePage()
    is Route.Detail -> withVm(r.id) { DetailPage(it) }
    is Route.Screen -> withVm(r.id) { ScreenPage(it) }
    is Route.VmSettings -> withVm(r.id) { VmSettingsPage(it) }
    is Route.Ksu -> withVm(r.id) { KsuPage(it) }
    is Route.Log -> withVm(r.id) { LogPage(it) }
    is Route.LogFile -> withVm(r.id) { LogFilePage(it, r.path) }
    Route.AppSettings -> AppSettingsPage()
    Route.Storage -> StoragePage()
    Route.Developer -> DeveloperPage()
    Route.Bench -> BenchPage()
    Route.Help -> HelpPage()
  }
}

/** 这台已经删了（比如在别的页删的）：回首页 */
@Composable
private fun withVm(id: String, content: @Composable (VmConfig) -> Unit) {
  val c = store.find(id)
  if (c == null) {
    LaunchedEffect(id) { AppState.reset() }
    return
  }
  content(c)
}

// ---------------- 共用的动作 ----------------

/** 开机：检查能不能开、要不要重开 App（换了分辨率 / 渲染方式），然后进详情页看开机过程 */
fun startVm(c: VmConfig, openDetail: Boolean = true) {
  val why = engine.cannotStart(c)
  if (why != null) {
    AppState.host.toast(why)
    return
  }
  if (engine.needsRelaunch(c) || engine.gfxModeStale()) {
    AppState.confirm("要重开 App",
      "画面的分辨率（或渲染方式）在 App 打开期间定死了，这台和刚才开过的不一样。重开 App 后自动开这台。", "重开并开机") {
      AppState.host.relaunch(c.id)
    }
    return
  }
  engine.start(c)
  if (openDetail && AppState.top != Route.Detail(c.id)) AppState.go(Route.Detail(c.id))
}

fun stopVm(c: VmConfig) {
  if (engine.shuttingDown) {
    AppState.confirm("强制停止？", "相当于拔电源，没保存的数据会丢，/data 一般不会坏。", "强制停止", danger = true) { engine.forceStop() }
    return
  }
  AppState.confirm("关机「${c.name}」？", "让安卓自己关机（30 秒没关掉就直接停）。", "关机") { engine.shutdown() }
}

fun uptime(): String {
  val s = if (engine.startedAt > 0) (android.os.SystemClock.elapsedRealtime() - engine.startedAt) / 1000 else 0
  return if (s >= 3600) String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
  else String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60)
}

fun ago(t: Long): String {
  if (t <= 0) return "还没开过机"
  val m = (System.currentTimeMillis() - t) / 60000
  return when {
    m < 1 -> "刚刚开过"
    m < 60 -> "$m 分钟前开过"
    m < 60 * 24 -> "${m / 60} 小时前开过"
    else -> "${m / 60 / 24} 天前开过"
  }
}

/** 状态一行：运行中 · 12:03 / 启动中 第 3/9 步 / 已关机 */
fun stateText(c: VmConfig): String = when {
  engine.isRunning(c) && engine.shuttingDown -> "正在关机……"
  engine.isRunning(c) && engine.booted() -> "运行中 · ${uptime()}"
  engine.isRunning(c) -> "启动中 · 第 ${engine.stage + 1}/${VmEngine.STAGES.size} 步 ${VmEngine.STAGES[engine.stage][1]}"
  engine.current?.id == c.id && engine.level == VmEngine.ERR -> engine.status
  else -> "已关机 · " + ago(c.lastRun)
}

// ---------------- 小部件 ----------------

/** 虚拟机画面缩略图：开着并且有画面时是真画面（点它 = onClick），否则是手机图标 */
@Composable
fun VmThumb(c: VmConfig, width: Dp, onClick: () -> Unit) {
  val pal = LocalPal.current
  val r = engine.screenSize(c)
  val h = width * r[1] / r[0]
  val click by rememberUpdatedState(onClick)
  val live = engine.isRunning(c) && engine.stage >= 8
  Box(
    Modifier.size(width, h).clip(RoundedCornerShape(width / 7)).background(pal.term).clickable { click() },
    contentAlignment = Alignment.Center,
  ) {
    if (live) {
      AndroidView(
        factory = { ctx ->
          VmScreen(ctx, r[0], r[1]).apply {
            setOnTouchListener { v, e ->
              if (e.action == MotionEvent.ACTION_UP) v.performClick()
              true
            }
            setOnClickListener { click() }
          }
        },
        modifier = Modifier.fillMaxSize(),
      )
    } else {
      Icon(Ic.Phone, null, tint = pal.termText.copy(alpha = 0.5f), modifier = Modifier.size(width / 3))
    }
  }
}

/** 虚线框的按钮（新建虚拟手机） */
@Composable
fun DashedButton(text: String, onClick: () -> Unit) {
  val pal = LocalPal.current
  Row(
    Modifier.padding(horizontal = 12.dp).padding(bottom = 12.dp).fillMaxWidth().clip(RoundedCornerShape(16.dp))
      .drawBehind {
        drawRoundRect(pal.text2.copy(alpha = 0.45f), cornerRadius = CornerRadius(16.dp.toPx()),
          style = Stroke(1.5.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f))))
      }
      .clickable(onClick = onClick).padding(vertical = 20.dp),
    horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically,
  ) {
    Icon(Ic.Plus, null, tint = pal.primaryText, modifier = Modifier.size(20.dp))
    Text(text, fontSize = 16.sp, color = pal.primaryText, fontWeight = FontWeight.Medium, modifier = Modifier.padding(start = 6.dp))
  }
}

@Composable
fun Progress(p: Float?, color: Color = LocalPal.current.primary, modifier: Modifier = Modifier) {
  LinearProgressIndicator(progress = p, modifier = modifier.fillMaxWidth(),
    colors = ProgressIndicatorDefaults.progressIndicatorColors(foregroundColor = color))
}

/** 下载 / 导入的进度文字 */
fun dlText(): String {
  val e = engine
  val pct = if (e.dlTotal > 0) e.dlDone * 100 / e.dlTotal else 0
  val secs = (android.os.SystemClock.elapsedRealtime() - e.dlStartedAt) / 1000.0
  val speed = if (e.dlWhat == "下载" && secs > 1) String.format(Locale.ROOT, " · %.1f MB/s", e.dlDone / 1048576.0 / secs) else ""
  return "${e.dlWhat} $pct%（${VmStore.sizeText(e.dlDone)} / ${VmStore.sizeText(e.dlTotal)}）$speed"
}

// ---------------- 首页 ----------------

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HomePage() {
  val pal = LocalPal.current
  AppState.tick
  val vms = store.list()
  Page("虚拟安卓", onBack = null, actions = {
    TopAction(Ic.Plus, "新建") { newVm() }
    TopAction(Ic.Settings, "设置") { AppState.go(Route.AppSettings) }
  }) {
    live("host") {
      FlowRow(Modifier.padding(horizontal = 16.dp).padding(bottom = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (engine.running()) Chip("1 台运行中", pal.green, pal.greenSoft) else Chip("没有在运行的")
        Chip("手机内存可用 " + VmStore.memText(store.availRamMb() / 512 * 512))
        if (engine.running() && engine.rssMb > 0) Chip("虚拟机占用 " + String.format(Locale.ROOT, "%.1f GB", engine.rssMb / 1024.0))
      }
    }
    if (engine.downloading || (!store.image.ready() && engine.dlDone > 0)) live("dl") {
      CardBox(padding = 16.dp, onClick = { AppState.go(Route.Preparing) }) {
        Text("系统镜像", fontSize = 15.sp, color = pal.text, fontWeight = FontWeight.Medium)
        Gap(8.dp)
        Progress(if (engine.dlTotal > 0) engine.dlDone.toFloat() / engine.dlTotal else null)
        Gap(6.dp)
        Row(verticalAlignment = Alignment.CenterVertically) {
          Text(if (engine.downloading) dlText() else (engine.dlError ?: "已暂停"), fontSize = 13.sp, color = pal.text2,
            modifier = Modifier.weight(1f))
          if (engine.downloading) SmallBtn("暂停", { engine.pauseDownload() }) else SmallBtn("继续", { engine.install() })
        }
      }
    }
    if (!store.image.ready() && !engine.downloading && engine.dlDone == 0L && vms.isNotEmpty()) live("noimg") {
      Banner("还没下载系统镜像（Android 14，${AndroidImage.ZIP_SIZE / 1000000} MB），下载完才能开机", 1, "下载") { engine.install() }
    }
    for (c in vms) live("vm-${c.id}") { VmCard(c) }
    item("new") { DashedButton("新建虚拟手机") { newVm() } }
    if (vms.size > 1) item("tip") {
      Note("同一时间只开一台：开另一台前先关掉正在运行的（两台一起跑手机内存不够，画面也只有一份）。")
    }
  }
}

fun newVm() {
  AppState.draft.reset(store)
  AppState.go(Route.NewSystem)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VmCard(c: VmConfig) {
  val pal = LocalPal.current
  val running = engine.isRunning(c)
  CardBox(padding = 14.dp, onClick = { AppState.go(Route.Detail(c.id)) }) {
    Row(verticalAlignment = Alignment.Top) {
      VmThumb(c, 54.dp) { AppState.go(if (running && engine.booted()) Route.Screen(c.id) else Route.Detail(c.id)) }
      Column(Modifier.weight(1f).padding(start = 14.dp)) {
        Text(c.name, fontSize = 17.sp, fontWeight = FontWeight.Medium, color = pal.text)
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 3.dp)) {
          val col = when {
            running && engine.booted() -> pal.green
            running -> pal.orange
            engine.current?.id == c.id && engine.level == VmEngine.ERR -> pal.danger
            else -> pal.text2.copy(alpha = 0.5f)
          }
          Dot(col)
          Text(stateText(c), fontSize = 13.sp, color = pal.text2, maxLines = 1, modifier = Modifier.padding(start = 6.dp))
        }
        Text(store.systemName(c), fontSize = 13.sp, color = pal.text2, modifier = Modifier.padding(top = 2.dp))
        FlowRow(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp),
          verticalArrangement = Arrangement.spacedBy(6.dp)) {
          if (c.hasRoot()) Chip(VmStore.rootName(c.root).replace("官方 ", ""), pal.primaryText, pal.primarySoft)
          Chip("${c.cpus} 核")
          Chip(VmStore.memText(store.memMb(c)))
          val r = c.resolution()
          Chip("${r[0]}×${r[1]}")
        }
      }
    }
    Gap(12.dp)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      if (running) {
        Btn("进入", { AppState.go(Route.Screen(c.id)) }, Modifier.weight(1f), kind = 0, height = 42.dp)
        Btn(if (engine.shuttingDown) "强制停止" else "关机", { stopVm(c) }, Modifier.weight(1f), kind = 1, height = 42.dp)
      } else {
        Btn("启动", { startVm(c) }, Modifier.weight(2f), kind = 0, height = 42.dp, enabled = !engine.running())
      }
      Btn("⋯", { AppState.go(Route.Detail(c.id)) }, Modifier.weight(if (running) 0.6f else 1f), kind = 1, height = 42.dp)
    }
  }
}

// ---------------- 第一次打开：一键创建 ----------------

/** 新建的进行中状态（下载系统 → 建虚拟手机 → 第一次开机） */
object Setup {
  var vmId by mutableStateOf<String?>(null)
  var welcome by mutableStateOf(false)
  var started by mutableStateOf(false)
  var copyDone by mutableStateOf(0L)
  var copyAll by mutableStateOf(0L)

  fun begin(fromWelcome: Boolean) {
    vmId = null
    welcome = fromWelcome
    started = false
    copyDone = 0
    copyAll = 0
    AppState.go(Route.Preparing)
  }
}

/** 欢迎页默认的配置：原版 Android 14、6 核、自动内存、720×1280、官方 KernelSU */
fun defaultDraft() {
  val d = AppState.draft
  d.reset(store)
  d.name = "我的虚拟手机"
  d.cpus = minOf(6, VmStore.maxCpus())
  d.memMb = VmStore.autoMemMb(store.totalRamMb()).toInt()
}

fun phantomLimitOff(): Boolean? {
  // 安卓 14「停用子进程限制」= 特性开关 settings_enable_monitor_phantom_procs 设成 false
  val v = try {
    val sp = Class.forName("android.os.SystemProperties")
    sp.getMethod("get", String::class.java).invoke(null, "persist.sys.fflag.override.settings_enable_monitor_phantom_procs") as String
  } catch (e: Exception) {
    ""
  }
  return when (v) {
    "false" -> true
    "true" -> false
    else -> null
  }
}

fun onWifi(): Boolean = try {
  val cm = store.ctx.getSystemService(android.net.ConnectivityManager::class.java)
  cm?.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true
} catch (e: Exception) {  // 只是个提示，查不到就当没连
  false
}

@Composable
fun WelcomePage() {
  val pal = LocalPal.current
  LaunchedEffect(Unit) { defaultDraft() }
  AppState.tick
  val d = AppState.draft
  val free = store.freeBytes()
  val needGb = if (store.image.ready()) 2 else 4
  Page("欢迎", onBack = null, bottom = {
    Column(Modifier.background(pal.bg).padding(16.dp)) {
      Btn("一键创建", { Setup.begin(true) }, Modifier.fillMaxWidth(), enabled = free > (needGb.toLong() shl 30) - (1L shl 30))
      Text("我有自己的系统镜像（GSI）", fontSize = 14.sp, color = pal.primaryText,
        modifier = Modifier.align(Alignment.CenterHorizontally).padding(top = 12.dp).clickable {
          AppState.draft.reset(store)
          AppState.go(Route.NewSystem)
          // 已经导入过的直接选；没有就马上去选文件
          val have = store.gsis()
          if (have.isNotEmpty()) AppState.draft.system = VmConfig.gsi(have.last().id())
          else importGsi { AppState.draft.system = VmConfig.gsi(it) }
        })
    }
  }) {
    item("hero") {
      Column(Modifier.padding(horizontal = 24.dp).padding(bottom = 16.dp)) {
        Text("在手机里再开一台安卓", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = pal.text)
        Text("用 Google 官方的 Android 14 镜像，带 KernelSU。点一下就开始，之后都在这台虚拟手机里玩。",
          fontSize = 14.sp, color = pal.text2, lineHeight = 21.sp, modifier = Modifier.padding(top = 8.dp))
      }
    }
    section("会创建这样一台")
    card("cfg") {
      val r = VmStore.RES[d.res]
      InfoRow("系统", "原版 Android 14", sub = "Google 官方模拟器镜像，下载约 ${AndroidImage.ZIP_SIZE / 1000000} MB")
      InfoRow("硬件", "${d.cpus} 核 · ${VmStore.memText(d.memMb.toLong())} · ${r[0]}×${r[1]}", sub = "之后随时能改")
      InfoRow("Root", VmStore.rootName(d.root), sub = "开机就加载；管理器 App 之后用「导入 APK」装")
    }
    section("开始前看一下")
    card("checks") {
      val freeOk = free > (needGb.toLong() shl 30)
      CheckRow(if (freeOk) 2 else 1, "手机存储", "剩余 ${VmStore.sizeText(free)}，需要约 $needGb GB")
      if (!store.image.ready()) {
        val wifi = onWifi()
        CheckRow(if (wifi) 2 else 1, if (wifi) "Wi-Fi 已连接" else "没连 Wi-Fi", "要下载 ${AndroidImage.ZIP_SIZE / 1000000} MB")
      }
      val ph = phantomLimitOff()
      CheckRow(if (ph == true) 2 else 1, "停用子进程限制",
        if (ph == true) "已经打开" else "开发者选项里打开它：虚拟机里每个进程都是这个 App 的子进程，系统默认超过 32 个就杀",
        if (ph == true) null else "去打开") { AppState.host.openDevSettings() }
    }
  }
}

@Composable
fun CheckRow(kind: Int, title: String, summary: String, action: String? = null, onAction: () -> Unit = {}) {
  val pal = LocalPal.current
  Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
    val (fg, bg) = if (kind == 2) pal.green to pal.greenSoft else pal.orange to pal.orangeSoft
    RowIcon(if (kind == 2) Ic.Check else Ic.Warn, fg, bg)
    Column(Modifier.weight(1f)) {
      Text(title, fontSize = 15.sp, color = pal.text)
      Text(summary, fontSize = 12.sp, color = pal.text2, lineHeight = 17.sp, modifier = Modifier.padding(top = 2.dp))
    }
    if (action != null) {
      Spacer(Modifier.width(8.dp))
      SmallBtn(action, onAction)
    }
  }
}

/** 照着草稿建一台（复制 / 新建），在后台做；做完回调 */
private fun createFromDraft(done: (VmConfig) -> Unit) {
  val d = AppState.draft
  val src = d.cloneFrom?.let { store.find(it) }
  var made: VmConfig? = null
  engine.runJob(if (src != null) "复制「${src.name}」" else "创建「${d.name}」", {
    made = if (src != null) {
      store.cloneVm(src, d.name) { done, all ->
        Setup.copyDone = done
        Setup.copyAll = all
      }
    } else {
      val c = store.create(d.name.ifBlank { store.freeName("虚拟手机") })
      c.system = d.system
      c.cpus = d.cpus
      c.memMb = d.memMb
      c.res = d.res
      c.dpi = d.dpi
      c.root = if (d.root == VmConfig.ROOT_NONE || BootLoader.canPatch(store.ctx, d.root)) d.root else VmConfig.ROOT_NONE
      c.net = d.net
      c.save()
      try {
        store.prepareInitBoot(c)
      } catch (e: Exception) {
        store.delete(c)
        throw e
      }
      c
    }
  }) { made?.let(done) }
}

@Composable
fun PreparingPage() {
  val pal = LocalPal.current
  val t = AppState.tick
  val e = engine
  val imgReady = store.image.ready()
  val c = Setup.vmId?.let { store.find(it) }
  // 推进：下载 → 创建 → 开机
  LaunchedEffect(t, imgReady, Setup.vmId) {
    if (!imgReady) {
      if (!e.downloading && e.dlError == null) e.install()
      return@LaunchedEffect
    }
    if (Setup.vmId == null) {
      if (e.job == null) {
        Setup.vmId = ""  // 正在建
        createFromDraft { made ->
          Setup.vmId = made.id
          if (store.prefs().getBoolean("notifyBoot", true)) AppState.host.requestNotifications()
        }
      }
      return@LaunchedEffect
    }
    if (c != null && !Setup.started && e.job == null && !e.running()) {
      Setup.started = true
      startVm(c, openDetail = false)
      if (!Setup.welcome) AppState.reset(Route.Detail(c.id))
    }
  }
  val step = when {
    !imgReady -> 0
    c == null -> 1
    else -> 2
  }
  Page(if (Setup.welcome) "正在准备" else "正在创建", onBack = { AppState.reset() }, bottom = {
    Row(Modifier.background(pal.bg).padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
      if (step == 0) {
        if (e.downloading) Btn("暂停", { e.pauseDownload() }, Modifier.weight(1f), kind = 1)
        else Btn("继续下载", { e.install() }, Modifier.weight(1f), kind = 1)
        Btn("取消", {
          AppState.confirm("取消下载？", "已经下载的部分会删掉。", "取消下载", danger = true) {
            e.cancelDownload()
            AppState.reset(Route.Welcome)
          }
        }, Modifier.weight(1f), kind = 2)
      } else if (step == 2 && c != null) {
        Btn("看开机过程", { AppState.reset(Route.Detail(c.id)) }, Modifier.weight(1f), kind = 1)
      }
    }
  }) {
    item("head") {
      Column(Modifier.padding(horizontal = 24.dp).padding(bottom = 16.dp)) {
        Text(AppState.draft.name, fontSize = 20.sp, fontWeight = FontWeight.Bold, color = pal.text)
        Text("可以切到别的 App，好了会通知你。", fontSize = 14.sp, color = pal.text2, modifier = Modifier.padding(top = 6.dp))
      }
    }
    card("steps") {
      StepRow(0, step, "下载系统", when {
        imgReady -> "已经有了"
        e.downloading -> dlText()
        e.dlError != null -> e.dlError
        else -> "准备中"
      }, if (step == 0 && e.dlTotal > 0) e.dlDone.toFloat() / e.dlTotal else null)
      StepRow(1, step, if (AppState.draft.cloneFrom != null) "复制虚拟手机" else "创建虚拟手机", when {
        step < 1 -> "等下载完"
        step == 1 && Setup.copyAll > 0 -> "复制 /data ${VmStore.sizeText(Setup.copyDone)} / ${VmStore.sizeText(Setup.copyAll)}"
        step == 1 -> e.job ?: "准备中"
        else -> "好了"
      }, if (step == 1 && Setup.copyAll > 0) Setup.copyDone.toFloat() / Setup.copyAll else null)
      StepRow(2, step, "第一次开机", when {
        step < 2 -> "第一次要 2–4 分钟"
        c != null && e.isRunning(c) && e.booted() -> "完成"
        c != null && e.isRunning(c) -> "第 ${e.stage + 1}/${VmEngine.STAGES.size} 步：${VmEngine.STAGES[e.stage][1]}"
        e.level == VmEngine.ERR -> e.status
        else -> "准备中"
      }, if (c != null && e.isRunning(c)) (e.stage + 1f) / VmEngine.STAGES.size else null)
    }
    card("notify") {
      SwitchRow("开机完成时通知我", checked = store.prefs().getBoolean("notifyBoot", true)) {
        store.prefs().edit().putBoolean("notifyBoot", it).apply()
        if (it) AppState.host.requestNotifications()
        AppState.refresh()
      }
    }
    item("tip") { Note("下载和开机时插着电、别锁屏更快。下载断了会从断开的地方接着下。") }
  }
}

@Composable
private fun StepRow(i: Int, cur: Int, title: String, sub: String, p: Float?) {
  val pal = LocalPal.current
  val done = i < cur
  val on = i == cur
  Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.Top) {
    Box(
      Modifier.size(28.dp).clip(RoundedCornerShape(50)).background(if (done) pal.green else if (on) pal.primary else pal.btn2),
      contentAlignment = Alignment.Center,
    ) {
      if (done) Icon(Ic.Check, null, tint = Color.White, modifier = Modifier.size(16.dp))
      else Text("${i + 1}", fontSize = 13.sp, color = if (on) Color.White else pal.text2, fontWeight = FontWeight.Medium)
    }
    Column(Modifier.weight(1f).padding(start = 12.dp)) {
      Text(title, fontSize = 16.sp, color = if (on || done) pal.text else pal.text2, fontWeight = if (on) FontWeight.Medium else FontWeight.Normal)
      Text(sub, fontSize = 13.sp, color = pal.text2, lineHeight = 18.sp, modifier = Modifier.padding(top = 2.dp))
      if (on && p != null) {
        Gap(8.dp)
        Progress(p)
      }
    }
  }
}

// ---------------- 新建：① 选系统 ----------------

@Composable
fun NewSystemPage() {
  val pal = LocalPal.current
  AppState.tick
  val d = AppState.draft
  val gsis = store.gsis()
  val others = store.list()
  Page("新建虚拟手机", bottom = {
    Column(Modifier.background(pal.bg).padding(16.dp)) {
      val src = d.cloneFrom?.let { store.find(it) }
      val busySrc = src != null && engine.isRunning(src)
      if (busySrc) Text("「${src!!.name}」开着，复制前先关机", fontSize = 13.sp, color = pal.orange,
        modifier = Modifier.padding(bottom = 8.dp))
      Btn(if (src != null) "复制" else "下一步", {
        if (d.name.isBlank()) d.name = store.freeName("虚拟手机")
        if (src != null) Setup.begin(false) else AppState.go(Route.NewHardware)
      }, Modifier.fillMaxWidth(), enabled = !busySrc && engine.job == null && !engine.importingSys
          && (d.cloneFrom != null || !d.system.startsWith("gsi") || gsis.any { VmConfig.gsi(it.id()) == d.system }))
    }
  }) {
    item("step") { Note("1/2 · 选一个系统", Modifier.padding(bottom = 4.dp)) }
    item("stock") {
      OptionCard("原版 Android 14", "Google 官方模拟器镜像。" + if (store.image.ready()) "已经下载好" else "要下载 ${AndroidImage.ZIP_SIZE / 1000000} MB",
        d.system == VmConfig.STOCK && d.cloneFrom == null, badge = "推荐", icon = Ic.Phone) {
        d.system = VmConfig.STOCK
        d.cloneFrom = null
      }
    }
    for (g in gsis) item("gsi-" + g.id()) {
      val n = store.usersOf(g)
      OptionCard(g.title(), "导入的系统：" + g.info() + if (n > 0) "。$n 台在用" else "",
        d.system == VmConfig.gsi(g.id()) && d.cloneFrom == null, icon = Ic.Layers) {
        d.cloneFrom = null
        d.system = VmConfig.gsi(g.id())
      }
    }
    live("gsi-new") {
      val summary = if (engine.importingSys) engine.sysWhat + if (engine.sysAll > 0) " ${engine.sysDone * 100 / engine.sysAll}%" else ""
        else "选手机上的 system.img（.zip / .xz / .gz 也行）。vendor 和内核用原版的；以前导入的都留着"
      OptionCard(if (gsis.isEmpty()) "导入 GSI" else "再导入一个 GSI", summary, false, icon = Ic.Upload, enabled = !engine.importingSys) {
        importGsi {
          d.cloneFrom = null
          d.system = VmConfig.gsi(it)
        }
      }
    }
    if (others.isNotEmpty()) live("clone") {
      val src = d.cloneFrom?.let { store.find(it) }
      OptionCard("复制一台", if (src != null) "复制「${src.name}」：系统、设置、装好的 App 和数据都一样"
        else "和已有的一台一模一样（装好的 App、数据都在）", src != null, icon = Ic.Copy) {
        d.cloneFrom = (src ?: others.first()).id
        d.name = store.freeName((store.find(d.cloneFrom!!)?.name ?: "虚拟手机") + " 副本")
      }
      if (src != null && others.size > 1) {
        CardBox {
          ChoiceRow("复制哪台", items = others.map { it.name }, selected = others.indexOfFirst { it.id == src.id }) {
            d.cloneFrom = others[it].id
            d.name = store.freeName(others[it].name + " 副本")
          }
        }
      }
    }
    section("名字")
    item("name") {
      TextField(value = d.name, onValueChange = { d.name = it.take(24) }, label = "虚拟手机", useLabelAsPlaceholder = true,
        singleLine = true, modifier = Modifier.padding(horizontal = 12.dp).fillMaxWidth())
    }
  }
}

/** 选一个文件导入成新的系统，成功后回调它的编号 */
fun importGsi(done: (String) -> Unit) {
  AppState.host.pick(arrayOf("*/*")) { uri -> engine.importSystem(uri) { id -> done(id) } }
}

// ---------------- 新建：② 硬件 ----------------

val CPU_CHOICES = listOf(2, 4, 6, 8)

@Composable
fun HardwareEditor(cpus: Int, memMb: Int, res: Int, dpi: Int, enabled: Boolean,
  onCpus: (Int) -> Unit, onMem: (Int) -> Unit, onRes: (Int) -> Unit, onDpi: (Int) -> Unit) {
  val pal = LocalPal.current
  val maxC = VmStore.maxCpus()
  val cpuList = CPU_CHOICES.filter { it <= maxC }.ifEmpty { listOf(maxC) }
  Column(Modifier.padding(16.dp)) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      Text("处理器", fontSize = 16.sp, color = pal.text, modifier = Modifier.weight(1f))
      Text("手机有 ${VmStore.hostCores()} 核", fontSize = 13.sp, color = pal.text2)
    }
    Gap(10.dp)
    Segmented(cpuList.map { "$it 核" }, cpuList.indexOf(cpus).coerceAtLeast(0), enabled) { onCpus(cpuList[it]) }
    Gap(22.dp)
    val total = store.totalRamMb()
    val maxMem = maxOf(3072L, (total - 3072) / 512 * 512).toInt()
    val mem = (if (memMb > 0) memMb else VmStore.autoMemMb(total).toInt()).coerceIn(2048, maxMem)
    val heavy = mem > total * 0.45
    Row(verticalAlignment = Alignment.CenterVertically) {
      Text("内存", fontSize = 16.sp, color = pal.text, modifier = Modifier.weight(1f))
      Text(VmStore.memText(mem.toLong()), fontSize = 16.sp, color = if (heavy) pal.orange else pal.primaryText, fontWeight = FontWeight.Medium)
    }
    Gap(10.dp)
    Slider(value = mem.toFloat(), onValueChange = { onMem(((it / 512).toInt() * 512).coerceIn(2048, maxMem)) },
      valueRange = 2048f..maxMem.toFloat(), enabled = enabled,
      colors = SliderDefaults.sliderColors(foregroundColor = if (heavy) pal.orange else pal.primary))
    Text(
      if (heavy) "超过手机内存的 45%：手机内存紧时系统可能把整个 App 杀掉" else "手机共 ${VmStore.memText(total / 512 * 512)}，用到才真正占用",
      fontSize = 12.sp, color = if (heavy) pal.orange else pal.text2, modifier = Modifier.padding(top = 6.dp))
    Gap(22.dp)
    Text("屏幕", fontSize = 16.sp, color = pal.text)
    Gap(10.dp)
    Segmented(VmStore.RES.map { "${it[0]}×${it[1]}" }, res, enabled) { onRes(it) }
    Text("分辨率越高越清楚，也越吃手机 GPU；720×1280 最流畅", fontSize = 12.sp, color = pal.text2, modifier = Modifier.padding(top = 6.dp))
  }
  val r = VmStore.RES[res.coerceIn(0, VmStore.RES.size - 1)]
  ChoiceRow("DPI（显示大小）", "越大字和图标越大", VmStore.DPIS.map { if (it == 0) "自动（${r[0] * 320 / 720}）" else "$it" },
    VmStore.DPIS.indexOf(dpi).coerceAtLeast(0), enabled) { onDpi(VmStore.DPIS[it]) }
}

@Composable
fun NewHardwarePage() {
  val pal = LocalPal.current
  AppState.tick
  val d = AppState.draft
  Page("新建虚拟手机", bottom = {
    Column(Modifier.background(pal.bg).padding(16.dp)) {
      Btn("创建并开机", { Setup.begin(false) }, Modifier.fillMaxWidth(), enabled = engine.job == null)
      if (engine.running()) Text("「${engine.current?.name}」开着：建好后要先关掉它才能开新的", fontSize = 12.sp, color = pal.orange,
        modifier = Modifier.padding(top = 8.dp))
    }
  }) {
    item("step") { Note("2/2 · ${d.name} 的硬件", Modifier.padding(bottom = 4.dp)) }
    card("hw") {
      HardwareEditor(d.cpus, d.memMb, d.res, d.dpi, true, { d.cpus = it }, { d.memMb = it }, { d.res = it }, { d.dpi = it })
    }
    section("Root")
    item("root") {
      Column {
        for ((k, title, sum) in listOf(
          Triple(VmConfig.ROOT_OFFICIAL, "官方 KernelSU", "开机就加载 KernelSU；管理器 App（me.weishu.kernelsu）用「导入 APK」装"),
          Triple(VmConfig.ROOT_NOVA, "SukiSU-Nova", "SukiSU 的分支，带 KPM；配 SukiSU 管理器"),
          Triple(VmConfig.ROOT_NONE, "不装 Root", "原版 init_boot，之后也能在 KernelSU 页装"),
        )) {
          val can = k == VmConfig.ROOT_NONE || BootLoader.canPatch(store.ctx, k)
          OptionCard(title, if (can) sum else "这个 APK 里没带 $title", d.root == k, enabled = can, icon = Ic.Shield) { d.root = k }
        }
      }
    }
    section("网络")
    card("net") {
      SwitchRow("上网", "虚拟机通过手机上网（用户态 NAT）", d.net) { d.net = it }
    }
  }
}
