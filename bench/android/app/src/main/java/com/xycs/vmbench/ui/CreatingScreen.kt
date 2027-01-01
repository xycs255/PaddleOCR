package com.xycs.vmbench

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext

// 正在创建（样稿 GMake）：下载系统 → 创建虚拟机 → 首次开机；只下载系统时就是第一步。
// 上面是手机图（圆环是大致的总进度）、名字、系统和配置，有事时一条提醒，下面是三步。
// 数字都来自引擎（下载量、复制量、开机第几步），没有预估时间。

/** 现在走到哪一步：0 下载 / 1 创建 / 2 第一次开机 */
private fun createStep(imgReady: Boolean, c: VmConfig?) = when {
  !imgReady -> 0
  c == null -> 1
  else -> 2
}

/** 用户点了「暂停」：下载线程抛的就是这句（AndroidImage），不是出错 */
private fun dlPaused() = engine.dlError == DownloadRetry.PAUSED

/** 要读文件才知道的：系统齐了没有、镜像在不在、「Android 17 · 4 核 · 5 GB」 */
private class CreateFacts(val ready: Boolean, val image: Boolean, val line: String)

private fun loadCreate(): CreateFacts {
  val c = Setup.vmId?.let { store.find(it) }
  val d = AppState.draft
  val src = c ?: d.cloneFrom?.let { store.find(it) }
  return CreateFacts(
    Setup.ready(), store.image.ready(), when {
      Setup.downloadOnly -> VmStore.sizeText(AndroidImage.ZIP_SIZE)
      src != null -> shortSystem(store.systemName(src)) + " · " + newVmHwLine(src.cpus, src.memMb, src.system)
      else -> listOfNotNull(if (d.system == VmConfig.STOCK) "Android 14" else store.gsis().firstOrNull { VmConfig.gsi(it.id()) == d.system }?.let { sysName(it.title()) }, newVmHwLine(d.cpus, d.memMb, d.system)).joinToString(" · ")
    },
  )
}

@Composable
fun CreatingScreen() {
  CreateDriver()
  val f = rememberOff<CreateFacts?>(null, AppState.tick, Setup.vmId, Words.zh()) { loadCreate() }
  SubPage(stringResource(R.string.phone_make_vm), onBack = { AppState.reset() }, head = false) {
    if (f != null) {
      item("top") { LiveTick { CreateTop(f) } }
      item("steps") { LiveTick { CreateSteps(f) } }
      if (!Setup.downloadOnly) item("notify") { NotifyRow() }
      item("acts") { LiveTick { CreateActions(f) } }
    }
  }
}

/** 推进：下载 → 创建 → 开机；只下载时下好就回首页。读文件在后台，读回来再看引擎现在的样子 */
@Composable
private fun CreateDriver() {
  LaunchedEffect(Unit) {
    snapshotFlow { listOf(AppState.tick, Setup.vmId, Setup.downloadOnly, Setup.pending) }.conflate().collect {
      val was = engine.downloading
      val ready = withContext(UiIo.dispatcher) { Setup.ready() }
      // 读的时候正在下、读完刚好下完：手上的「没齐」是旧的，等下一次变化再看，不然会把整个镜像再下一遍
      drive(ready, was || engine.downloading)
    }
  }
}

private fun drive(ready: Boolean, busy: Boolean) {
  // 取消了下载、点了返回：这一页还在退出去的那一会儿，别又下起来
  if (AppState.top != Route.Preparing) return
  val e = engine
  if (Setup.downloadOnly) {
    if (Setup.downloadDone()) {
      AppState.host.toast(Words.get(if (store.image.pending()) R.string.phone_make_got_later else R.string.phone_make_got))
      AppState.reset()
    } else if (!busy && e.dlError == null) e.install()
    return
  }
  if (!ready) {
    if (!busy && e.dlError == null) e.install()
    return
  }
  if (Setup.vmId == null) {
    if (e.job == null && Setup.pending) {
      Setup.vmId = ""  // 正在建
      createFromDraft { made ->
        Setup.vmId = made.id
        if (store.prefs().getBoolean("notifyBoot", true)) AppState.host.requestNotifications()
      }
    }
    return
  }
  val c = store.find(Setup.vmId!!) ?: return
  // 「关掉那台并开这台」是引擎接着开的：认出来就不再管，不然它之后关机会被这里又开起来
  if (!Setup.started && e.active()?.id == c.id) Setup.started = true
  if (!Setup.started && e.job == null && !e.running() && !e.busy && !waitingToStart(c)) {
    Setup.started = true
    val ask = engine.trialAsk(c)
    startVm(c, openDetail = false)
    if (!Setup.welcome || ask) AppState.reset(Route.Detail(c.id))  // 要先问的不能停在「正在第一次开机」
  }
}

/**
 * 总进度 0..1：下载系统占 0–50%（下 35、校验 3、拆包 12），创建 50–55%，第一次开机 55–100%。只下载时就是下载那一段放大到整条。
 * 每一段里的比例都是真实读数，但各段的权重是估的（不是真的「完成了百分之几」），所以只当个大致的量。
 */
private fun overall(step: Int, c: VmConfig?): Float {
  val e = engine
  val f = when (step) {
    0 -> {
      val r = if (e.dlTotal > 0) (e.dlDone.toFloat() / e.dlTotal).coerceIn(0f, 1f) else 0f
      val x = when (e.dlWhat) {
        "校验" -> 0.35f + 0.03f * r
        "拆包" -> 0.38f + 0.12f * r
        else -> 0.35f * r
      }
      if (Setup.downloadOnly) x * 2 else x
    }
    1 -> 0.5f + (if (Setup.copyAll > 0) 0.05f * Setup.copyDone / Setup.copyAll else 0f)
    else -> when {
      c == null -> 0.55f
      e.isRunning(c) && e.booted() -> 1f
      e.isRunning(c) -> 0.55f + 0.45f * (e.stage + 1) / VmEngine.STAGES.size
      else -> 0.55f
    }
  }
  return f.coerceIn(0f, 1f)
}

/** 一条提醒；没事就是 null。bad = 停在出错上 */
private class CreateNote(val title: String, val sub: String?, val bad: Boolean)

@Composable
private fun noteNow(step: Int, c: VmConfig?): CreateNote? {
  val e = engine
  if (step == 0) return when {
    dlPaused() -> CreateNote(stringResource(R.string.phone_make_paused), null, false)
    e.dlError != null -> CreateNote(stringResource(R.string.phone_make_dl_bad), said(e.dlError!!, R.string.phone_make_dl_why), true)
    e.dlNote != null -> CreateNote(stringResource(R.string.phone_make_wait), null, false)
    !remember { store.prefs().getBoolean("fgService", true) } -> CreateNote(stringResource(R.string.phone_make_keep), stringResource(R.string.phone_make_keep_sub), false)
    else -> null
  }
  if (step == 1) return Setup.createError?.let { CreateNote(stringResource(if (AppState.draft.cloneFrom != null) R.string.phone_make_copy_bad else R.string.phone_make_bad), said(it, R.string.phone_make_bad_why), true) }
  c!!
  val other = otherRunning(c)
  return when {
    e.isRunning(c) -> null
    e.current?.id == c.id && e.level == VmEngine.ERR -> CreateNote(failWord(e.stage), failSay(failReason(e.status)), true)
    other != null -> CreateNote(stringResource(R.string.phone_one_only, other.name), if (waitingToStart(c)) stringResource(R.string.phone_switching) else null, false)
    else -> null
  }
}

@Composable
private fun CreateTop(f: CreateFacts) {
  val p = LocalPal.current
  val e = engine
  val c = Setup.vmId?.let { store.find(it) }
  val only = Setup.downloadOnly
  val step = if (only) 0 else createStep(f.ready, c)
  val note = noteNow(step, c)
  val bad = note?.bad == true
  val pct = (overall(step, c) * 100).toInt()
  val done = c != null && e.isRunning(c) && e.booted()
  val say = stringResource(R.string.phone_make_percent, pct)
  val low = LocalConfiguration.current.screenHeightDp < 600
  Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
    PhonePicture(PhoneFace.On, if (low || bigText()) 120.dp else 168.dp, Modifier.clearAndSetSemantics { contentDescription = say }, wall = if (c != null) wallOf(c.id) else Wall.Lake) {
      WallPicture(if (c != null) wallOf(c.id) else Wall.Lake, Modifier.fillMaxSize())
      Box(Modifier.fillMaxSize().background(Color(0x8C0A1022)), contentAlignment = Alignment.Center) {
        if (bad) AppIcon(Ic.Warn, null, Color.White, 44.dp)
        else Ring(pct / 100f, size = if (low || bigText()) 84.dp else 112.dp, stroke = 9.dp, color = palOf(true).accent, track = Color.White.copy(alpha = 0.28f)) {
          SmallScale {
            Row {
              Txt("$pct", Ts(28, 34, FontWeight.SemiBold), Color.White, Modifier.alignByBaseline())
              Txt("%", Ts(16, 20, FontWeight.Normal), Color.White, Modifier.alignByBaseline())
            }
          }
        }
      }
    }
    Txt(if (only) stringResource(R.string.phone_make_image) else c?.name ?: AppState.draft.name, Ty.Hero, modifier = Modifier.padding(top = 20.dp).semantics { heading() }, align = TextAlign.Center)
    Txt(f.line, Ty.Value, p.grey, align = TextAlign.Center)
    Total(done || bad)
    if (note != null) Box(Modifier.padding(top = 14.dp).semantics { liveRegion = LiveRegionMode.Polite }) { Notice(note.title, note.sub, if (note.bad) Ic.Warn else Ic.Info) }
  }
}

/** 走完了写一共用了多久：从 Setup.startedAt 数，停在走完的那一刻；重试、重新开始时又接着数 */
@Composable
private fun Total(done: Boolean) {
  if (!done) {
    Setup.endedAt = 0L
    return
  }
  if (Setup.endedAt == 0L) Setup.endedAt = SystemClock.elapsedRealtime()
  if (Setup.startedAt <= 0) return
  Txt(stringResource(R.string.phone_make_total, clockText(maxOf(0L, (Setup.endedAt - Setup.startedAt) / 1000))), Ty.Value, LocalPal.current.grey)
}

/** 2:41、1:02:41 */
private fun clockText(s: Long) = if (s >= 3600) String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60) else String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60)

@Composable
private fun CreateSteps(f: CreateFacts) {
  val p = LocalPal.current
  val e = engine
  val c = Setup.vmId?.let { store.find(it) }
  val only = Setup.downloadOnly
  val step = if (only) 0 else createStep(f.ready, c)
  val clone = AppState.draft.cloneFrom != null
  val on = c != null && e.isRunning(c)
  val booted = on && e.booted()
  val bad = noteNow(step, c)?.bad == true
  GlassCard {
    // 自带底层的系统不用下 Android 14 原版
    Step(1, stringResource(R.string.phone_make_get), step > 0, step == 0, when {
      step > 0 -> stringResource(if (f.image) R.string.phone_make_have else R.string.phone_make_no_need)
      bad || e.dlTotal <= 0 -> null
      else -> "${(e.dlDone * 100 / e.dlTotal).coerceIn(0, 100)}%"
    }, last = only, bad = bad && step == 0) {
      ProgressBar(if (e.dlTotal > 0) (e.dlDone.toFloat() / e.dlTotal).coerceIn(0f, 1f) else if (e.downloading) null else 0f, desc = stringResource(R.string.phone_make_get))
      // 校验、拆包时写在做什么；下载时写多少、多快（只算这次连上以后下的）
      val secs = (SystemClock.elapsedRealtime() - e.dlStartedAt) / 1000.0
      Under(
        if (e.downloading && !e.canPause()) stringResource(if (e.dlWhat == "校验") R.string.phone_make_check else R.string.phone_make_unpack)
        else if (e.dlTotal > 0) stringResource(R.string.phone_make_of, VmStore.sizeText(e.dlDone), VmStore.sizeText(e.dlTotal)) else null,
        if (e.downloading && e.canPause() && e.dlNote == null && secs > 1) String.format(Locale.ROOT, "%.1f MB/s", (e.dlDone - e.dlStartBytes).coerceAtLeast(0) / 1048576.0 / secs) else null,
      )
    }
    if (only) return@GlassCard
    val copying = step == 1 && Setup.copyAll > 0 && !bad
    Step(2, stringResource(if (clone) R.string.phone_make_copy else R.string.phone_make_vm), step > 1, step == 1, when {
      step > 1 -> stringResource(R.string.phone_make_ok)
      step < 1 || bad -> null
      copying -> "${Setup.copyDone * 100 / Setup.copyAll}%"
      else -> stringResource(R.string.phone_make_now)
    }, last = false, bad = bad && step == 1, body = if (!copying) null else ({
      ProgressBar(Setup.copyDone.toFloat() / Setup.copyAll, desc = stringResource(R.string.phone_make_copy))
      Under(stringResource(R.string.phone_make_of, VmStore.sizeText(Setup.copyDone), VmStore.sizeText(Setup.copyAll)), null)
    }))
    val six = bootStep6(e.stage).coerceAtMost(5)
    val used by rememberElapsedSec()
    Step(3, stringResource(R.string.phone_make_boot), booted, step == 2 && !booted, if (booted) stringResource(R.string.phone_make_ok) else if (on) stringResource(R.string.phone_make_used, clockText(used)) else null, last = true, bad = bad && step == 2, body = if (!on || booted) null else ({
      SegmentBar(6, six, six, desc = stringResource(R.string.phone_step_of, six + 1, BOOT_STEPS[six]), doneColor = p.accent)
      Under(BOOT_STEPS[six], "${six + 1} / 6")
    }))
  }
}

/** 一步：28 的圆（做完是勾）+ 名字 + 右边；正在做的下面有进度。bad = 停在这一步出错了。步和步之间一小段竖线 */
@Composable
private fun Step(n: Int, title: String, done: Boolean, now: Boolean, right: String?, last: Boolean, bad: Boolean = false, body: (@Composable ColumnScope.() -> Unit)? = null) {
  val p = LocalPal.current
  val say = stringResource(R.string.phone_step_desc, n, title, stringResource(if (done) R.string.phone_step_done else if (bad) R.string.phone_step_bad else if (now) R.string.phone_step_now else R.string.phone_step_wait))
  Column {
    Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) { contentDescription = say }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
      StepDot(done, now, n)
      Txt(title, Ty.Row, if (done || now) p.ink else p.grey, Modifier.weight(1f))
      if (bad) Txt(stringResource(R.string.phone_step_bad), Ty.Value)
      else if (right != null) Txt(right, Ty.Value, if (now) p.accentText else p.grey)
    }
    if (now && body != null) Column(Modifier.padding(start = 40.dp, top = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp), content = body)
    if (!last) Box(Modifier.padding(start = 13.dp, top = 4.dp, bottom = 4.dp).size(2.dp, 8.dp).background(if (done) p.accent else p.track))
  }
}

@Composable
private fun Under(left: String?, right: String?) = Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
  Txt(left ?: "", Ty.Sub, LocalPal.current.grey, Modifier.weight(1f))
  if (right != null) Txt(right, Ty.Sub, LocalPal.current.grey)
}

@Composable
private fun NotifyRow() {
  val on = remember { mutableStateOf(store.prefs().getBoolean("notifyBoot", true)) }
  GlassGroup {
    SwitchRow(stringResource(R.string.phone_make_notify), on.value, {
      on.value = it
      store.prefs().edit().putBoolean("notifyBoot", it).apply()
      if (it) AppState.host.requestNotifications()
    }, tile = Tile(Ic.Bell, TileColor.Blue))
  }
}

/** 底下的按钮：下载时是 暂停 / 继续 + 取消，开机时是 查看开机详情，开好了是 进入虚拟机 */
@Composable
private fun CreateActions(f: CreateFacts) {
  val e = engine
  val c = Setup.vmId?.let { store.find(it) }
  val only = Setup.downloadOnly
  val step = if (only) 0 else createStep(f.ready, c)
  val w = Modifier.fillMaxWidth()
  Box(Modifier.padding(top = 4.dp)) {
    when {
      step == 0 -> {
        val cancel: @Composable (Modifier) -> Unit = { m ->
          GlassButton(stringResource(R.string.phone_make_cancel_dl), {
            cancelImageConfirm {
              if (!only) Setup.clearPending()
              // 已经有虚拟机的人不该被带回第一次打开的欢迎页
              if (store.list().isEmpty()) AppState.reset(Route.Welcome) else AppState.reset()
            }
          }, m)
        }
        // 校验、拆包不能暂停（停了也是从头来），只留取消
        if (e.canPause()) Two(bigText(), cancel, { m -> GlassButton(stringResource(R.string.phone_make_pause), { e.pauseDownload() }, m) }, 12.dp)
        else if (!e.downloading) Two(bigText(), cancel, { m -> MainButton(stringResource(if (dlPaused() || e.dlError == null) R.string.phone_make_resume else R.string.phone_make_retry), { e.install() }, m) }, 12.dp)
        else cancel(w)
      }
      // 复制应用和文件要几分钟：能取消，拷了一半的会删掉
      step == 1 && e.job != null && e.jobCancelable -> GlassButton(stringResource(R.string.phone_make_cancel_copy), { e.cancelJob() }, w)
      // 创建 / 复制抛了错：回到「还没建」，CreateDriver 会再来一次
      step == 1 && Setup.createError != null -> MainButton(stringResource(R.string.phone_make_retry), {
        Setup.copyDone = 0
        Setup.copyAll = 0
        Setup.createError = null
        Setup.vmId = null
      }, w)
      // 同时只能开一台：建好了，等那台关掉才能开
      step == 2 && c != null && otherRunning(c) != null -> SwitchHereButton(c.name, otherRunning(c)!!.name, waitingToStart(c), w) { startVm(c, openDetail = false) }
      step == 2 && c != null && e.isRunning(c) && e.booted() -> MainButton(stringResource(R.string.phone_make_enter), { AppState.reset(Route.Screen(c.id)) }, w)
      step == 2 && c != null -> GlassButton(
        stringResource(if (e.current?.id == c.id && e.level == VmEngine.ERR && !e.isRunning(c)) R.string.phone_make_why else R.string.phone_make_detail), { AppState.reset(Route.Detail(c.id)) }, w,
      )
    }
  }
}
