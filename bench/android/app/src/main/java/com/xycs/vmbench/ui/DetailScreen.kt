package com.xycs.vmbench

import android.os.SystemClock
import android.util.Log
import android.view.Window
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext

// 一台虚拟机的页面（样稿 GMachine）：开着、关着。开机中在 DetailBooting.kt，开机失败在 DetailFailed.kt。
// 流畅：放真画面的那一层只跟着 PhoneTop 变，不读 AppState.tick；会变的数字各在自己的小块里。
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

/** 右上角「更多」：重命名、删除；正在开机时那一页没有设置的入口，放在这里，也不能删 */
@Composable
internal fun DetailMore(c: VmConfig, booting: Boolean = false) = RoundButton(Ic.MoreV, stringResource(R.string.base_more), { showDetailMenu(c, booting) })

private fun showDetailMenu(c: VmConfig, booting: Boolean) {
  AppState.sheet = SheetSpec(c.name) { close ->
    if (booting) GlassRow(stringResource(R.string.phone_settings), tile = Tile(Ic.Gear, TileColor.Grey), onClick = {
      close()
      AppState.go(Route.VmSettings(c.id))
    })
    GlassRow(stringResource(R.string.phone_rename), tile = Tile(Ic.Pen, TileColor.Indigo), onClick = {
      close()
      renameVm(c) { AppState.refresh() }
    })
    if (!booting) GlassRow(stringResource(R.string.base_delete), tile = Tile(Ic.Trash, TileColor.Grey), red = true, onClick = {
      close()
      deleteVmConfirm(c)
    })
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

/** 手机现在可用的内存（MB）：后台每 3 秒问一次系统（binder），没问到前是 null。别在重组里直接调 store.availRamMb() */
@Composable
internal fun rememberAvailRamMb(): State<Long?> = produceState<Long?>(null) {
  while (true) {
    value = withContext(UiIo.dispatcher) { store.availRamMb() }
    delay(3000)
  }
}

// ---------------- 开着 / 关着 ----------------

/** 头上那一块要的：都是内存里的东西。算出来一样就不重画，放真画面的那层靠它不跟着 tick 动 */
private data class PhoneTop(val name: String, val on: Boolean, val stopping: Boolean, val other: String?, val waiting: Boolean, val lastRun: Long, val getting: Boolean)

@Composable
private fun DetailPhone(c: VmConfig, fact: State<VmFact>) {
  val top by remember(c.id) {
    derivedStateOf {
      AppState.tick
      val on = engine.isRunning(c)
      PhoneTop(c.name, on, on && engine.shuttingDown, otherRunning(c)?.name, waitingToStart(c), c.lastRun, engine.downloading)
    }
  }
  SubPage(c.name, actions = { DetailMore(c) }, float = { PendingBar(c) }, head = false) {
    item("top") {
      // 没有要说的就不占地方
      Column(verticalArrangement = Arrangement.spacedBy(Dim.Gap)) {
        PhoneTopBlock(c, top, fact)
        if (!top.on && lacksSystem(fact.value.why)) LiveTick { if (imageNow()) HomeDownload(false, false) }
        PhoneNotes(c, top.on)
      }
    }
    item("stats") { PhoneStats(c, top.on) }
    if (top.on) item("tools") { PhoneTools(c) }
    item("rows") { PhoneRows(c, fact) }
    item("more") { PhoneMoreRows(c) }
  }
}

@Composable
private fun PhoneTopBlock(c: VmConfig, t: PhoneTop, fact: State<VmFact>) {
  val p = LocalPal.current
  val why = if (t.on || t.other != null) null else fact.value.why
  val desc = stringResource(if (t.on) R.string.phone_enter_x else R.string.phone_off_x, t.name)
  Column {
    PhoneBeside(124.dp, false, { w ->
      // 正在关机时画面还在，接着放
      PhoneThumb(c, w, if (t.on) VmPhase.Running else VmPhase.Stopped, allowLive = true, desc = desc, onClick = if (t.on) ({ AppState.go(Route.Screen(c.id)) }) else null)
    }, { PhoneButtons(c, t, why) }) {
      DotText(stringResource(if (t.stopping) R.string.phone_stopping else if (t.on) R.string.phone_running else R.string.phone_off), if (t.on && !t.stopping) p.green else p.grey, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
      Txt(t.name, Ty.PhoneName, modifier = Modifier.padding(top = 4.dp, bottom = 2.dp).sharedName(c.id, t.name, Ty.PhoneName).semantics { heading() }, maxLines = 3)
      if (fact.value.system.isNotEmpty()) Txt(shortSystem(fact.value.system), Ty.Value, p.grey)
      if (t.on) Uptime() else Txt(if (t.lastRun > 0) stringResource(R.string.phone_last_run, relTime(t.lastRun)) else stringResource(R.string.phone_never), Ty.Value, p.grey)
    }
    val note = when {
      why != null -> said(why)
      t.waiting -> stringResource(R.string.phone_after_x, t.other.orEmpty())
      t.other != null -> stringResource(R.string.phone_one_only, t.other)
      else -> null
    }
    if (note != null) NoteText(note)
  }
}

@Composable
private fun Uptime() {
  val s by rememberElapsedSec(10_000)
  Txt(uptimeText(s), Ty.Value, LocalPal.current.grey)
}

@Composable
private fun PhoneButtons(c: VmConfig, t: PhoneTop, why: String?) {
  val wide = Modifier.fillMaxWidth()
  Column(Modifier.padding(top = if (bigText()) 0.dp else 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
    when {
      t.stopping -> {
        MainButton("", {}, wide, busy = stringResource(R.string.phone_stopping))
        GlassButton(stringResource(R.string.phone_force), { stopVm(c) }, wide, red = true)
      }
      t.on -> {
        MainButton(stringResource(R.string.phone_open), { AppState.go(Route.Screen(c.id)) }, wide)
        Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
          GlassButton(stringResource(R.string.base_restart), { restartVm(c) }, Modifier.weight(1f).fillMaxHeight())
          GlassButton(stringResource(R.string.phone_turn_off), { stopVm(c) }, Modifier.weight(1f).fillMaxHeight())
        }
      }
      t.other != null -> SwitchHereButton(t.name, t.other, t.waiting, wide) { startVm(c) }
      lacksSystem(why) && !t.getting -> MainButton(stringResource(R.string.phone_make_get), { engine.install() }, wide)
      else -> MainButton(stringResource(R.string.phone_start), { startVm(c) }, wide, enabled = why == null)
    }
  }
}

/** 要人知道的事：报错、自动换过方式、内存不够、直通停过、在做的后台活。没有就不占地方 */
@Composable
private fun PhoneNotes(c: VmConfig, on: Boolean) {
  JobCard()
  TrialDoneCard(c)
  DetailErrNote(c)
  QuickBackCallout(c)
  RecoveryCallout(c)
  MemHintCard(c)
  if (!on) {
    GpuSoftCallout(c)
    LimitNote()
  }
}

/** 开着却报错（比如系统服务反复退出）：说一句 + 查看日志 */
@Composable
internal fun DetailErrNote(c: VmConfig) {
  AppState.tick
  val e = engine
  if (!e.isRunning(c) || e.level != VmEngine.ERR) return
  val why = failSay(failReason(e.status))
  Notice(
    stringResource(R.string.phone_err_running), why.takeIf { it != Words.get(R.string.phone_why_unknown) }, Ic.Warn,
    actions = listOf(stringResource(R.string.phone_see_log) to { AppState.go(Route.Log(c.id)) }),
  )
}

/** 上次开着这台时手机内存不够、App 被关了：说一句，点一下改小内存，不点就什么也不改；下次开机自己会少用的（[MemCap]）只说一句。手机按占多少来关的，再给一个去游戏助手的按钮（[MemHint.GAMES]） */
@Composable
internal fun MemHintCard(c: VmConfig, modifier: Modifier = Modifier) {
  // 自动内存要问系统（binder），放后台
  val (m, total, auto) = rememberOff<Triple<MemHint?, Long, Long>>(Triple(null, 0L, 0L), c.id, AppState.tick) { Triple(engine.memHint(c), store.totalRamMb(), store.autoMb(c.system)) }
  if (m == null) return
  val to = MemHint.advice(m.mem, auto, c.after().memMb == 0)
  val less = engine.memCapNext(c)
  val ok = stringResource(R.string.base_got_it) to { engine.memHintClear(c) }
  val ctx = LocalContext.current
  val fix = !less && to >= 0  // 一键改小更管用，有它就不说游戏助手：按钮只放得下两颗
  val games = if (!fix && m.big && VmEngine.memLimits()) ctx.packageManager.getLaunchIntentForPackage(MemHint.GAMES) else null
  Notice(
    stringResource(if (m.kind == AppExit.Kind.MEMORY) R.string.phone_mem_hint else R.string.phone_mem_hint_clean),
    (if (less) stringResource(R.string.phone_mem_hint_less, c.name) else stringResource(R.string.phone_mem_hint_sub, c.name, VmStore.memText(m.mem), VmStore.memText(total / 512 * 512)))
      + if (games == null) "" else "\n" + stringResource(R.string.phone_mem_hint_games), Ic.MemoryBars, modifier,
    actions = listOfNotNull(
      if (games != null) stringResource(R.string.phone_mem_games) to {
        try {
          ctx.startActivity(games)
        } catch (e: RuntimeException) {
          AppState.host.toast(Words.get(R.string.phone_mem_games_no))
        }
      } else if (!fix) null else stringResource(if (to == 0) R.string.phone_mem_to_auto else R.string.phone_mem_to, VmStore.memText(if (to == 0) auto else to.toLong())) to {
        setNext(c, VmPending.MEM, to)
        engine.memHintClear(c)
        AppState.host.toast(Words.get(R.string.phone_mem_done, VmStore.memText(if (to == 0) auto else to.toLong())))
      }, ok,
    ),
  )
}

/** 自动换过开机方式：写清楚换了什么，点一下恢复原方式。开机途中只写一句，按钮等到桌面或者关机以后才给 */
@Composable
internal fun RecoveryCallout(c: VmConfig) {
  AppState.tick
  val e = engine
  val running = e.isRunning(c)
  // 记着的办法存在文件里
  val (way, slow) = rememberOff<Pair<String?, Boolean>>(null to false, c.id, AppState.tick) { e.recoveryWay(c) to e.bootSlow(c) }
  val sel = rememberOff<SelinuxMode.Record?>(null, c.id, c.after().selinux, AppState.tick) { if (c.after().selinux == SelinuxMode.STRICT) e.selinuxRecord(c) else null }
  if (sel != null) Notice(
    stringResource(R.string.phone_sel_back), if (sel.cannot) stringResource(R.string.phone_sel_cannot) else null, Ic.ShieldCheck,
    actions = listOf(stringResource(R.string.phone_sel_again) to {
      e.setSelinux(c, SelinuxMode.STRICT)
      AppState.refresh()
      AppState.host.toast(Words.get(R.string.phone_sel_done))
    }),
  )
  if (slow) Notice(stringResource(R.string.phone_slow), stringResource(if (e.slowText().startsWith("SELinux")) R.string.phone_slow_sel else R.string.phone_slow_sub), Ic.Clock)
  if (way != null) Notice(
    stringResource(if (running) R.string.phone_way_now else R.string.phone_way_next, wayText(way)), stringResource(R.string.phone_way_keep), Ic.Info,
    actions = if (e.busy && e.active()?.id == c.id || running && !e.booted()) emptyList() else listOf(recoveryRetry(c)),
  )
}

/** 「恢复原方式」按钮 */
internal fun recoveryRetry(c: VmConfig): Pair<String, () -> Unit> = Words.get(R.string.phone_way_undo) to {
  engine.recoveryForget(c)
  AppState.host.toast(Words.get(R.string.phone_way_undo_next))
}

/** 选的快速模式没生效，是因为自动恢复：给有运行模式选项的几页 */
internal fun recoverySafeText(c: VmConfig) = Words.get(R.string.phone_way_safe_note, c.name)

// ---------------- 统计、工具、列表 ----------------

/** 这台的应用和数据实际占了多少（后台算，每 10 秒一次；文件是稀疏的，只算有数据的块） */
@Composable
private fun rememberUsed(c: VmConfig): State<Long?> = produceState<Long?>(null, c.id) {
  while (true) {
    value = withContext(UiIo.dispatcher) { VmStore.usedBytes(c.userdata()) }
    delay(10_000)
  }
}

private fun dataStat(name: String, used: Long): Stat {
  val all = VmStore.USERDATA_BYTES
  val (v, u) = sizeParts(used)
  val of = "${all shr 30} GB"
  // 一样的单位只写一遍：4.6 / 8 GB；不一样的都写：672 MB / 8 GB
  return Stat(name, v, if (u == "GB") "/ $of" else "$u / $of", (used.toFloat() / all).coerceIn(0f, 1f))
}

/** 处理器、内存、存储；没开着只有存储。还没量到的不显示，一样都没有时整张卡不放。点开看细的 */
@Composable
private fun PhoneStats(c: VmConfig, on: Boolean) {
  val used by rememberUsed(c)
  val all = rememberOff(c.memMb.toLong(), c.id, c.memMb, c.lastRun) { store.memMb(c) }  // 自动内存要问系统
  val store1 = stringResource(R.string.phone_store)
  val cpu1 = stringResource(R.string.phone_cpu)
  val mem1 = stringResource(R.string.phone_mem)
  val name = c.name
  LiveTick {
    val e = engine
    val cells = ArrayList<Stat>()
    if (on) {
      if (e.cpuPct >= 0) cells += Stat(cpu1, "${e.cpuPct}%", "· " + stringResource(R.string.phone_cores, c.cpus), e.cpuPct / 100f)
      val rss = e.rssMb
      if (rss > 0) cells += Stat(mem1, gb(rss), "/ ${gb(all)} GB", if (all > 0) (rss.toFloat() / all).coerceIn(0f, 1f) else 0f)
    }
    used?.let { cells += dataStat(store1, it) }
    if (cells.isNotEmpty()) GlassCard(onClick = { AppState.sheet = SheetSpec(name) { UsageSheet(c) } }) { StatCells(cells) }
  }
}

/** 3.1、5：一位小数，整的不写小数 */
private fun gb(mb: Long): String = String.format(Locale.ROOT, "%.1f", mb / 1024f).removeSuffix(".0")

/** 运行情况：处理器的图、本机还有多少内存、内核、开机用时。没有的数不写 */
@Composable
private fun UsageSheet(c: VmConfig) {
  val p = LocalPal.current
  val avail by rememberAvailRamMb()
  val used by rememberUsed(c)
  val series = rememberSeries(5000L, 40) { engine.cpuPct.let { if (it >= 0) it.toFloat() else null } }
  LiveTick {
    val e = engine
    val on = e.isRunning(c)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
      if (on && e.cpuPct >= 0) Column(Modifier.padding(bottom = 8.dp)) {
        Txt(stringResource(R.string.phone_cpu), Ty.Sub, p.grey)
        MonoUnit("${e.cpuPct}%", " · " + stringResource(R.string.phone_cores, c.cpus), 24, 13)
        Sparkline(series, p.accent, Brush.verticalGradient(listOf(p.accent.copy(alpha = 0.28f), p.accent.copy(alpha = 0.04f))), 56.dp, yMax = maxOf(20f, series.max() * 1.2f))
      }
      if (on && e.rssMb > 0) GlassRow(stringResource(R.string.phone_mem), value = VmStore.sizeText(e.rssMb shl 20))
      avail?.let { GlassRow(stringResource(R.string.phone_mem_free), value = VmStore.sizeText(it shl 20)) }
      used?.let { GlassRow(stringResource(R.string.phone_data), value = stringResource(R.string.phone_data_of, VmStore.sizeText(it), "${VmStore.USERDATA_BYTES shr 30} GB")) }
      if (on) kernelShort()?.let { GlassRow(stringResource(R.string.phone_kernel), value = it) }
      val now = on && e.bootedAfter > 0
      val took = if (now) e.bootedAfter else c.bootSec
      if (took > 0) GlassRow(stringResource(if (now) R.string.phone_boot_took else R.string.phone_boot_last), value = stringResource(R.string.phone_secs, took.toString()))
    }
  }
}

/** 四个常用的 */
@Composable
private fun PhoneTools(c: VmConfig) {
  val install = stringResource(R.string.phone_install)
  val busy = stringResource(R.string.phone_installing)
  val shot = stringResource(R.string.phone_shot)
  val type = stringResource(R.string.phone_type)
  val pip = stringResource(R.string.phone_pip_short)
  GlassCard(pad = 8.dp) {
    ToolGrid(4, listOf(
      { m -> LiveTick { ToolCell(Ic.Install, if (engine.importing) busy else install, { importApk() }, m) } },
      { m -> ToolCell(Ic.ScanCamera, shot, { screenshot() }, m) },
      { m -> ToolCell(Ic.Keyboard, type, { typeText() }, m) },
      { m -> ToolCell(Ic.Window, pip, { AppState.go(Route.Floating(c.id)) }, m) },
    ))
  }
}

@Composable
private fun PhoneRows(c: VmConfig, fact: State<VmFact>) {
  AppState.tick  // 权限、快照在别的页改了要跟着变
  val p = LocalPal.current
  val f = fact.value
  val snaps by rememberSnapCount(c)
  // 引擎和配置的值先取出来再给行用：GlassGroup 的内容只有用到的值变了才重画
  val line = privacyLine(c, f.api, f.maker)
  val r = if (engine.isRunning(c)) Readings.now else Reading()
  val using = if (r.any) usingText(r) else null
  GlassGroup {
    GlassRow(
      stringResource(R.string.phone_privacy), sub = using ?: line, subColor = if (using != null) p.orangeText else null, tile = Tile(Ic.ShieldCheck, TileColor.Blue),
      onClick = { AppState.go(Route.Privacy(c.id)) },
    )
    GlassRow(stringResource(R.string.phone_snaps), value = snapCountText(snaps), tile = Tile(Ic.History, TileColor.Indigo), onClick = { AppState.go(Route.Snapshots(c.id)) })
    GlassRow(stringResource(R.string.phone_files_clip), tile = Tile(Ic.Folder, TileColor.Teal), onClick = { AppState.go(Route.Transfer(c.id)) })
  }
}

@Composable
private fun PhoneMoreRows(c: VmConfig) {
  AppState.tick
  val adapt = rememberTrial(c)?.let { adaptValue(it) }
  val who = modelText(c.ident)
  val key by remember(c.id) { derivedStateOf { AppState.tick; ksuKey(c) } }
  val root = rememberOff<Int?>(null, c.id, key) { rootText(c) }
  GlassGroup {
    GlassRow(stringResource(R.string.phone_settings), tile = Tile(Ic.Gear, TileColor.Grey), onClick = { AppState.go(Route.VmSettings(c.id)) })
    GlassRow(stringResource(R.string.phone_info), value = who, tile = Tile(Ic.Phone, TileColor.Purple), onClick = { AppState.go(Route.DeviceInfo(c.id)) })
    GlassRow(stringResource(R.string.phone_root), value = root?.let { stringResource(it) }, tile = Tile(Ic.Key, TileColor.Green), onClick = { AppState.go(Route.Ksu(c.id)) })
    if (adapt != null) GlassRow(stringResource(R.string.system_adapt), value = adapt, tile = Tile(Ic.Flask, TileColor.Teal), onClick = { AppState.go(Route.Adapt(c.id)) })
    GlassRow(stringResource(R.string.phone_trouble), tile = Tile(Ic.Pulse, TileColor.Pink), onClick = { AppState.go(Route.Trouble(c.id)) })
  }
}

/** 机型那一行右边的字；预设机型写它的名字 */
internal fun modelText(x: Identity?): String =
  if (x == null || x.follows()) Words.get(R.string.phone_model_same) else x.preset()?.title ?: Words.get(R.string.phone_model_own)

/** Root 现在怎么样；要读 init_boot，后台调 */
private fun rootText(c: VmConfig): Int {
  val e = engine
  if (e.isRunning(c) && e.booted()) return when (e.ksuLoaded) {
    true -> R.string.phone_root_on
    false -> if (e.ksuLeftOut(c)) R.string.phone_root_out else R.string.phone_root_bad
    null -> R.string.phone_root_wait
  }
  return if (BootLoader.patchedFamily(c.dir) != null) R.string.phone_root_set else R.string.phone_root_none
}
