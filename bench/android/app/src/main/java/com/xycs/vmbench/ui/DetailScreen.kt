package com.xycs.vmbench

import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.util.Calendar
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext

// 一台手机的页面（v147 样稿 FPhone，和派生的已关机）。开机中在 DetailBooting.kt，没开起来在 DetailFailed.kt。
// 流畅：放真画面的那一层（PhoneHead）只跟着 PhoneTop 变，不读 AppState.tick；会变的数字各在自己的小块里。
// 要读文件、问系统的都在后台（rememberFact、rememberOff）。

@Composable
fun DetailScreen(c: VmConfig) {
  val fact = rememberFact(c)
  // 按这台现在的阶段分页；只有阶段变了才重组
  val mode by remember(c.id) { derivedStateOf { AppState.tick; detailMode(c, fact.value.failed) } }
  when (mode) {
    DetailMode.On, DetailMode.Off -> DetailPhone(c, fact)
    DetailMode.Booting -> DetailBooting(c, fact)
    DetailMode.Failed -> DetailFailed(c, fact)
    DetailMode.Trying -> DetailTrying(c, fact)
  }
}

private enum class DetailMode { On, Off, Booting, Failed, Trying }

/** failed = 后台读出来的「上一次没开成」；引擎刚报的错不用等它 */
private fun detailMode(c: VmConfig, failed: Boolean): DetailMode {
  val e = engine
  return when {
    e.trialOn(c) -> DetailMode.Trying  // 两次开机之间也是
    e.isRunning(c) -> if (e.booted()) DetailMode.On else DetailMode.Booting
    // 点了开机、进程还没起来的那一小段也算开机中
    e.busy && e.active()?.id == c.id -> DetailMode.Booting
    failed || e.current?.id == c.id && e.level == VmEngine.ERR -> DetailMode.Failed
    else -> DetailMode.Off
  }
}

/** 这台要读文件才知道的（系统名、为什么开不了、上次开成没有）：后台读，内容没变就不重画。刚进来先用首页算好的 */
@Composable
internal fun rememberFact(c: VmConfig): State<VmFact> {
  val s = remember(c.id) { mutableStateOf(HomeFacts.now.vms[c.id] ?: VmFact("", 0, null, false)) }
  LaunchedEffect(c.id) {
    snapshotFlow { AppState.tick }.conflate().collect {
      s.value = withContext(UiIo.dispatcher) {
        try {
          VmFact(store.systemName(c), store.gsiOf(c)?.api() ?: 0, engine.cannotStart(c), lastBootFailed(c), (lastFailStage(c) ?: 0) >= VmEngine.DONE, store.isMaker(c))
        } catch (e: Exception) {  // 正好在删、换系统：留着上一次的
          s.value
        }
      }
    }
  }
  return s
}

// ---------------- 几个页共用的小东西 ----------------

/** 顶栏：返回 + 「更多操作」，名字写在手机图旁边 */
@Composable
internal fun DetailHeader(c: VmConfig) = PhoneBar { CircleIconButton(Ic.MoreV, "更多操作", { showDetailMenu(c) }) }

private fun showDetailMenu(c: VmConfig) {
  AppState.choose(c.name, listOf("改名", "设置", "小窗", "删除这台"), -1) { i ->
    when (i) {
      0 -> renameVm(c) { AppState.refresh() }
      1 -> AppState.go(Route.VmSettings(c.id))
      2 -> AppState.go(Route.Floating(c.id))
      3 -> deleteVmConfirm(c)
    }
  }
}

private fun elapsedNow(): Long = if (engine.startedAt > 0) (SystemClock.elapsedRealtime() - engine.startedAt) / 1000 else 0L

/** 开机后经过的秒数，每秒更新一次。只在读它的那一小块里重组，别在页面根上读 */
@Composable
internal fun rememberElapsedSec(everyMs: Long = 1000): State<Long> {
  val s = remember { mutableLongStateOf(elapsedNow()) }
  LaunchedEffect(everyMs) {
    while (true) {
      s.longValue = elapsedNow()
      delay(everyMs)
    }
  }
  return s
}

/** 12月9日 11:48 */
internal fun fmtDateTime(ms: Long): String {
  val t = Calendar.getInstance().apply { timeInMillis = ms }
  return String.format(Locale.ROOT, "%d月%d日 %02d:%02d", t.get(Calendar.MONTH) + 1, t.get(Calendar.DAY_OF_MONTH), t.get(Calendar.HOUR_OF_DAY), t.get(Calendar.MINUTE))
}

/** 已开机 2 小时 14 分 */
internal fun uptimeText(sec: Long): String = when {
  sec < 60 -> "刚开好"
  sec < 3600 -> "已开机 ${sec / 60} 分钟"
  sec < 86400 -> "已开机 ${sec / 3600} 小时 ${sec / 60 % 60} 分"
  else -> "已开机 ${sec / 86400} 天 ${sec / 3600 % 24} 小时"
}

/** 手机现在可用的内存（MB）：后台每 3 秒问一次系统（binder），没问到前是 null。别在重组里直接调 store.availRamMb() */
@Composable
internal fun rememberAvailRamMb(): State<Long?> = produceState<Long?>(null) {
  while (true) {
    value = withContext(UiIo.dispatcher) { store.availRamMb() }
    delay(3000)
  }
}

/** 手机图 + 右边的字（+ 按钮）。大字时图缩小，按钮挪到下面排成整行 */
@Composable
internal fun PhoneHead(width: Dp, gap: Dp, right: Dp, picture: @Composable (Dp) -> Unit, info: @Composable (Modifier) -> Unit) {
  val fs = LocalDensity.current.fontScale
  BoxWithConstraints(Modifier.padding(horizontal = Dim.Edge).padding(top = 4.dp).fillMaxWidth()) {
    val pw = (maxWidth - gap - right * fs).coerceIn(minOf(96.dp, width), width)
    Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
      picture(pw)
      info(Modifier.weight(1f).heightIn(min = pw * PHONE_RATIO))
    }
  }
}

// ---------------- 开着 / 关着 ----------------

/** 头上那一块要的：都是内存里的东西。算出来一样就不重画，放真画面的那层靠它不跟着 tick 动 */
private data class PhoneTop(val name: String, val on: Boolean, val stopping: Boolean, val other: String?, val waiting: Boolean, val lastRun: Long)

@Composable
private fun DetailPhone(c: VmConfig, fact: State<VmFact>) {
  val top by remember(c.id) {
    derivedStateOf {
      AppState.tick
      val on = engine.isRunning(c)
      PhoneTop(c.name, on, on && engine.shuttingDown, otherRunning(c)?.name, waitingToStart(c), c.lastRun)
    }
  }
  AppPage(header = { DetailHeader(c) }, float = { PendingBar(c) }) {
    item("top") { PhoneTopBlock(c, top, fact) }
    item("notes") { PhoneNotes(c, top.on) }
    item("rows") { PhoneRows(c, fact) }
    if (top.on) item("tools") { PhoneTools(c) }
    item("stats") { PhoneStats(c, top.on) }
  }
}

@Composable
private fun PhoneTopBlock(c: VmConfig, t: PhoneTop, fact: State<VmFact>) {
  val p = LocalPal.current
  val stack = bigText()
  val why = if (t.on || t.other != null) null else fact.value.why
  Column {
    PhoneHead(160.dp, 20.dp, 150.dp, { w ->
      // 正在关机时画面还在，接着放
      PhoneThumb(
        c, w, if (t.on) VmPhase.Running else VmPhase.Stopped, allowLive = true,
        desc = if (t.on) "进入${t.name}的画面" else "${t.name}已关机",
        onClick = if (t.on) ({ AppState.go(Route.Screen(c.id)) }) else null,
      )
    }) { m ->
      Column(m.padding(top = 8.dp), verticalArrangement = Arrangement.SpaceBetween) {
        Column(Modifier.padding(bottom = if (stack) 0.dp else 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
          when {
            t.stopping -> StatusPill(PillKind2.ShuttingDown, "正在关机")
            t.on -> StatusPill(PillKind2.Running, "运行中")
            else -> StatusPill(PillKind2.Stopped, "已关机")
          }
          Txt(t.name, Ty.PhoneName, modifier = Modifier.sharedName(c.id, t.name, Ty.PhoneName).semantics { heading() }, maxLines = 3)
          if (t.on) Uptime() else Txt(if (t.lastRun > 0) "上次开机 " + relTime(t.lastRun) else "还没开过机", Ty.Value, p.grey)
        }
        if (!stack) PhoneButtons(c, t, why == null)
      }
    }
    if (stack) Box(Modifier.padding(horizontal = Dim.Edge).padding(top = 20.dp)) { PhoneButtons(c, t, why == null) }
    val note = when {
      why != null -> why
      t.waiting -> "「${t.other}」关好后自动开这台"
      t.other != null -> "同时只能开一台，「${t.other}」现在开着"
      else -> null
    }
    if (note != null) Txt(note, Ty.Small, p.grey, Modifier.padding(start = Dim.Edge, end = Dim.Edge, top = 12.dp))
  }
}

@Composable
private fun Uptime() {
  val s by rememberElapsedSec(10_000)
  Txt(uptimeText(s), Ty.Value, LocalPal.current.grey)
}

@Composable
private fun PhoneButtons(c: VmConfig, t: PhoneTop, canStart: Boolean) {
  val wide = Modifier.fillMaxWidth()
  Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
    when {
      t.stopping -> {
        PillButton("正在关机", {}, wide, busy = "正在关机…")
        PillButton("强制停止", { stopVm(c) }, wide, PillKind.Quit)
      }
      t.on -> {
        PillButton("进入手机", { AppState.go(Route.Screen(c.id)) }, wide)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
          PillButton("重启", { restartVm(c) }, Modifier.weight(1f), PillKind.Secondary)
          PillButton("关机", { stopVm(c) }, Modifier.weight(1f), PillKind.Quit)
        }
      }
      t.other != null -> SwitchHereButton(t.name, t.other, t.waiting, wide) { startVm(c) }
      else -> PillButton("开机", { startVm(c) }, wide, enabled = canStart)
    }
  }
}

/** 要人知道的事：报错、自动换过方式、内存不够、直通停过、在做的后台活。没有就不占地方 */
@Composable
private fun PhoneNotes(c: VmConfig, on: Boolean) {
  Column {
    JobCard(Modifier.padding(top = 12.dp))
    TrialDoneCard(c, Modifier.padding(top = 12.dp))
    DetailErrNote(c)
    QuickBackCallout(c)
    RecoveryCallout(c)
    MemHintCard(c, Modifier.padding(top = 12.dp))
    if (!on) PhoneOffNotes(c)
  }
}

@Composable
private fun PhoneOffNotes(c: VmConfig) {
  Column(Modifier.padding(top = 12.dp)) {
    GpuSoftCallout(c)
    LimitNote()
  }
}

/** 开着却报错（比如系统服务反复退出）：说一句 + 看日志 */
@Composable
internal fun DetailErrNote(c: VmConfig) {
  AppState.tick
  val e = engine
  if (e.isRunning(c) && e.level == VmEngine.ERR)
    Callout(e.status, Tone.Danger, Ic.Warn, CalloutStyle.Box, action = "看日志" to { AppState.go(Route.Log(c.id)) }, modifier = Modifier.padding(top = 12.dp))
}

/** 上次开着这台时手机内存不够、App 被关了：说一句，点一下改小内存。不点就什么也不改 */
@Composable
internal fun MemHintCard(c: VmConfig, modifier: Modifier = Modifier) {
  // 自动内存要问系统（binder），放后台
  val (m, total, auto) = rememberOff<Triple<MemHint?, Long, Long>>(Triple(null, 0L, 0L), c.id, AppState.tick) { Triple(engine.memHint(c), store.totalRamMb(), store.autoMb(c.system)) }
  if (m == null) return
  val to = MemHint.advice(m.mem, auto, c.after().memMb == 0)
  AppCard(modifier) {
    Txt("${m.text(c.name, total)}（${relTime(m.at)}）", Ty.Body)
    Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
      if (to >= 0) PillButton(MemHint.button(to, auto), {
        setNext(c, VmPending.MEM, to)
        engine.memHintClear(c)
        AppState.host.toast("「${c.name}」下次开机用 ${VmStore.memText(if (to == 0) auto else to.toLong())} 内存")
      }, Modifier.weight(1f), PillKind.Secondary) else Spacer(Modifier.weight(1f))
      LinkButton("知道了", { engine.memHintClear(c) })
    }
  }
}

/** 自动换过开机方式：说清楚换了什么，点一下按原来的再试。开机途中只说一句，按钮等到桌面或者关机以后才给 */
@Composable
internal fun RecoveryCallout(c: VmConfig) {
  AppState.tick
  val e = engine
  val running = e.isRunning(c)
  // 记着的办法存在文件里
  val (way, slow) = rememberOff<Pair<String?, Boolean>>(null to false, c.id, AppState.tick) { e.recoveryWay(c) to e.bootSlow(c) }
  val sel = rememberOff<SelinuxMode.Record?>(null, c.id, c.after().selinux, AppState.tick) { if (c.after().selinux == SelinuxMode.STRICT) e.selinuxRecord(c) else null }
  Column(Modifier.padding(top = if (way != null || slow || sel != null) 12.dp else 0.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
    if (sel != null) Callout(
      sel.text() + "。${if (sel.cannot) "" else "先"}用宽容开，你选的没改", Tone.Neutral, Ic.ShieldCheck, CalloutStyle.Box,
      action = "再试严格" to {
        e.setSelinux(c, SelinuxMode.STRICT)
        AppState.refresh()
        AppState.host.toast("下次开机再试严格")
      },
    )
    if (slow) Callout(e.slowText(), Tone.Neutral, Ic.Clock, CalloutStyle.Box)
    if (way != null) Callout(
      (if (running) "这次自动换了方式：" else "下次开机自动换方式：") + way + "。你的设置没改", Tone.Neutral, Ic.Info, CalloutStyle.Box,
      action = if (e.busy && e.active()?.id == c.id || running && !e.booted()) null else recoveryRetry(c),
    )
  }
}

/** 「按原来的方式再试」按钮 */
internal fun recoveryRetry(c: VmConfig): Pair<String, () -> Unit> = "按原来的方式再试" to {
  engine.recoveryForget(c)
  AppState.host.toast(if (engine.isRunning(c)) "下次开机按原来的方式" else "再开机就按原来的方式")
}

/** 选的快速模式没生效，是因为自动恢复：给有运行模式选项的几页 */
internal fun recoverySafeText(c: VmConfig) = "自动恢复：「${c.name}」先用安全模式。想用快速模式，到它的页面里点「按原来的方式再试」"

// ---------------- 列表、工具 ----------------

@Composable
private fun PhoneRows(c: VmConfig, fact: State<VmFact>) {
  AppState.tick  // 权限、系统、快照在别的页改了要跟着变
  val f = fact.value
  val snaps by rememberSnapCount(c)
  // 引擎和配置的值先取出来再给行用：ListGroup 的内容只有用到的值变了才重画
  val line = privacyLine(c, f.api, f.maker)
  val tag = if (engine.isRunning(c)) inUseTag(Readings.now) else null
  val adapt = rememberTrial(c)?.let { adaptValue(it) }
  val who = Identity.title(c.ident)
  ListGroup(Modifier.padding(top = 16.dp)) {
    ListRow(
      "隐私权限", line, icon = Ic.Eye, chevron = true, minHeight = 76.dp, inUse = tag,
      onClick = { AppState.go(Route.Privacy(c.id)) },
    )
    ListRow("系统", value = f.system, icon = Ic.Layers, chevron = true, onClick = { chooseSystem(c) { AppState.refresh() } })
    ListRow("手机信息", value = who, icon = Ic.Phone, chevron = true, onClick = { AppState.go(Route.DeviceInfo(c.id)) })
    if (adapt != null) ListRow("App 自己改的地方", value = adapt, icon = Ic.Flask, chevron = true, onClick = { AppState.go(Route.Adapt(c.id)) })
    ListRow("快照", value = snapCountText(snaps), icon = Ic.History, chevron = true, onClick = { AppState.go(Route.Snapshots(c.id)) })
    ListRow("设置", "屏幕、性能、系统、连接、数据", icon = Ic.Gear, chevron = true, onClick = { AppState.go(Route.VmSettings(c.id)) })
    ListRow("出问题了", "发日志、自检", icon = Ic.Help, chevron = true, divider = false, onClick = { AppState.go(Route.Trouble(c.id)) })
  }
}

/** 「定位使用中」；用着几样就写几样 */
internal fun inUseTag(r: Reading): String? {
  val l = listOfNotNull(if (r.loc != LocRead.None) "定位" else null, if (r.camera) "相机" else null, if (r.sensors) "传感器" else null)
  return if (l.isEmpty()) null else l.joinToString("、") + "使用中"
}

/** 四个常用的；图标的中心和文字边对齐，所以整行往外放一点 */
@Composable
private fun PhoneTools(c: VmConfig) {
  Column(Modifier.padding(top = 14.dp)) {
    Txt("工具", Ty.Note, modifier = Modifier.padding(horizontal = Dim.Edge).semantics { heading() })
    Row(Modifier.padding(horizontal = 8.dp)) {
      val m = Modifier.weight(1f)
      InstallTool(m)
      ToolButton(Ic.Document, "传文件", { AppState.go(Route.Transfer(c.id)) }, m)
      ToolButton(Ic.ScanCamera, "截图", { screenshot() }, m)
      ToolButton(Ic.More, "全部", { allTools(c) }, m)
    }
  }
}

@Composable
private fun InstallTool(m: Modifier) {
  AppState.tick
  ToolButton(Ic.Download, if (engine.importing) "正在装…" else "装应用", { importApk() }, m)
}

private fun allTools(c: VmConfig) {
  val l = listOf<Pair<String, () -> Unit>>(
    "装应用" to { importApk() },
    "传文件、剪贴板" to { AppState.go(Route.Transfer(c.id)) },
    "截图" to { screenshot() },
    "输入文字" to { typeText() },
    "日志和命令行" to { AppState.go(Route.Log(c.id)) },
    "自检" to { AppState.go(Route.SelfCheck(c.id)) },
    "小窗" to { AppState.go(Route.Floating(c.id)) },
  )
  AppState.dialog = DialogSpec(
    "工具", "录屏、音量和转屏在手机画面里的「工具」中。", "取消", cancel = null, items = l.map { it.first }, onPick = { l[it].second() },
  )
}

// ---------------- 运行情况 ----------------

@Composable
private fun PhoneStats(c: VmConfig, on: Boolean) {
  Column {
    SectionTitle(if (on) "运行情况" else "这台")
    if (on) LiveTiles(c)
    DiskTile(c, Modifier.padding(horizontal = Dim.Edge).padding(top = if (on) 8.dp else 4.dp))
    StatRows(c)
  }
}

/** 处理器、内存两块并排。没有的数（采样还没出来）显示「—」，不画假的 */
@Composable
private fun LiveTiles(c: VmConfig) {
  AppState.tick
  val p = LocalPal.current
  val e = engine
  val memCfg = rememberOff(c.memMb.toLong(), c.id, c.memMb, c.lastRun) { store.memMb(c) }  // 自动内存要问系统
  val avail by rememberAvailRamMb()
  val rss = e.rssMb
  // 处理器每 5 秒测一次（引擎的采样线程），折线也每 5 秒记一点
  val series = rememberSeries(5000L, 40) { engine.cpuPct.let { if (it >= 0) it.toFloat() else null } }
  val cpu = e.cpuPct
  val cpuTile = @Composable { m: Modifier ->
    MetricTile(
      "处理器", if (cpu >= 0) "$cpu%" else "—", hint = "${c.cpus} 核",
      viz = { if (cpu >= 0) Sparkline(series, p.violet, null, 28.dp, yMax = 100f) else Spacer(Modifier.height(28.dp)) }, modifier = m,
    )
  }
  val memTile = @Composable { m: Modifier ->
    MetricTile(
      "内存", if (rss > 0) String.format(Locale.ROOT, "%.1f", rss / 1024.0) else "—", unit = if (memCfg > 0) " / " + VmStore.memText(memCfg) else null,
      hint = if (rss > 0 && memCfg > 0) "${(rss * 100 / memCfg).coerceAtMost(100)}%" else null,
      viz = {
        // 和左边折线一样高，两块底边对齐
        Column(Modifier.heightIn(min = 28.dp), verticalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterVertically)) {
          ProgressBar(if (rss > 0 && memCfg > 0) (rss.toFloat() / memCfg).coerceIn(0f, 1f) else 0f, height = 6.dp)
          Txt("手机还有 " + (avail?.let { VmStore.sizeText(it shl 20) } ?: "—"), Ty.Tab, p.grey, maxLines = 1)
        }
      }, modifier = m,
    )
  }
  if (bigText()) Column(Modifier.padding(horizontal = Dim.Edge).padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
    cpuTile(Modifier.fillMaxWidth())
    memTile(Modifier.fillMaxWidth())
  } else Row(Modifier.padding(horizontal = Dim.Edge).padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    cpuTile(Modifier.weight(1f))
    memTile(Modifier.weight(1f))
  }
}

/** 这台的应用和数据实际占了多少（后台算，每 10 秒一次；文件是稀疏的，只算有数据的块） */
@Composable
private fun DiskTile(c: VmConfig, modifier: Modifier) {
  val used by produceState<Long?>(null, c.id) {
    while (true) {
      value = withContext(UiIo.dispatcher) { VmStore.usedBytes(c.userdata()) }
      delay(10_000)
    }
  }
  val u = used
  val parts = if (u != null) sizeParts(u) else null
  MetricTile(
    "应用和数据", parts?.first ?: "—", unit = parts?.let { " " + it.second }, hint = "最多 ${VmStore.USERDATA_BYTES shr 30} GB",
    viz = { ProgressBar(if (u != null) (u.toFloat() / VmStore.USERDATA_BYTES).coerceIn(0f, 1f) else 0f, height = 6.dp) },
    modifier = modifier.fillMaxWidth(),
  )
}

@Composable
private fun StatRows(c: VmConfig) {
  AppState.tick
  val e = engine
  val on = e.isRunning(c)
  val boot = if (on && e.bootedAfter > 0) "这次开机用了" to e.bootedAfter else "上次开机用了" to c.bootSec
  val kernel = if (on) kernelShort() else null
  if (kernel != null || boot.second > 0) ListGroup(Modifier.padding(top = 4.dp)) {
    kernel?.let { ListRow("内核", value = it, icon = Ic.Terminal, divider = boot.second > 0) }
    if (boot.second > 0) ListRow(boot.first, value = "${boot.second} 秒", icon = Ic.Clock, divider = false)
  }
}
