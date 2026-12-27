package com.xycs.vmbench

import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext

// 正在创建（照 v147 样稿 FBooting 的样子）：下载系统 → 创建虚拟手机 → 第一次开机；只下载系统时就是第一步。
// 上面是手机图（圆环是大致的总进度）、名字、已用时，中间一句大字说正在做什么，下面是三步。
// 数字都来自引擎（下载量、复制量、开机第几步），没有预估时间。

/** 现在走到哪一步：0 下载 / 1 创建 / 2 第一次开机 */
private fun createStep(imgReady: Boolean, c: VmConfig?) = when {
  !imgReady -> 0
  c == null -> 1
  else -> 2
}

/** 用户点了「暂停」：下载线程抛的就是这句（AndroidImage），不是出错 */
private fun dlPaused() = engine.dlError == DownloadRetry.PAUSED

/** 要读文件才知道的：系统齐了没有、镜像在不在、用什么系统、建好的那台占多大 */
private class CreateFacts(val ready: Boolean, val image: Boolean, val system: String, val used: Long)

private fun loadCreate(): CreateFacts {
  val c = Setup.vmId?.let { store.find(it) }
  val only = Setup.downloadOnly
  return CreateFacts(
    Setup.ready(), store.image.ready(), if (only) "Android 14 原版" else if (c != null) systemLine(c) else draftSystemLine(),
    if (c != null) VmStore.usedBytes(c.userdata()) else 0L,
  )
}

@Composable
fun CreatingScreen() {
  CreateDriver()
  val f = rememberOff<CreateFacts?>(null, AppState.tick, Setup.vmId) { loadCreate() }
  AppPage(
    header = { PhoneBar(onBack = { AppState.reset() }) },
    bottomBar = { if (f != null) LiveTick { CreateActions(f) } },
  ) {
    if (f != null) {
      item("top") { LiveTick { CreateTop(f) } }
      if (!Setup.downloadOnly) item("steps") { LiveTick { CreateSteps(f) } }
      if (!Setup.downloadOnly) item("notify") { NotifyRow() }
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
      AppState.host.toast(if (store.image.pending()) "系统下好了，虚拟机关机后换上" else "系统下好了")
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

/** 草稿的「Android 14 原版 · KernelSU」（还没建出来时用；复制就用被复制那台的） */
private fun draftSystemLine(): String {
  val d = AppState.draft
  val src = d.cloneFrom?.let { store.find(it) }
  if (src != null) return systemLine(src)
  val sys = if (d.system == VmConfig.STOCK) "Android 14 原版"
  else store.gsis().firstOrNull { VmConfig.gsi(it.id()) == d.system }?.title() ?: "导入的系统"
  val root = if (d.root != VmConfig.ROOT_NONE) VmStore.rootName(d.root).replace("官方 ", "") else "未装 Root"
  return "$sys · $root"
}

/** 那句大字和下面的小字。bad = 停在出错上 */
internal class CreateSay(val text: String, val sub: String, val pill: PillKind2, val word: String) {
  val bad get() = pill == PillKind2.Failed
}

private fun sayNow(f: CreateFacts, step: Int, c: VmConfig?): CreateSay {
  val e = engine
  val only = Setup.downloadOnly
  val nth = if (only) "" else "第 ${step + 1} 步，共 3 步。"
  if (step == 0) {
    val later = when {
      !store.prefs().getBoolean("fgService", true) -> "「留在后台」关着：下载时别切走，系统可能把它停掉。"
      only -> if (f.image) "可以先去做别的。旧的一直能用，新的全下好才换上。" else "可以先去做别的，下载在后台接着做。"
      else -> "可以先去做别的，下好后回首页点「继续创建」。"
    }
    return when {
      dlPaused() -> CreateSay("下载暂停了", nth + "点「继续下载」接着下。", PillKind2.Stopped, "已暂停")
      e.dlError != null -> CreateSay("下载停了", e.dlError!!, PillKind2.Failed, "下载停了")
      e.dlNote != null -> CreateSay("正在等网络", nth + later, PillKind2.Booting, "等网络")
      e.downloading && !e.canPause() -> CreateSay(if (e.dlWhat == "校验") "正在检查下载" else "正在解开系统", nth + later, PillKind2.Booting, e.dlWhat + "中")
      else -> CreateSay("正在下载系统", nth + later, PillKind2.Booting, if (e.downloading) "下载中" else "准备中")
    }
  }
  if (step == 1) {
    val clone = AppState.draft.cloneFrom != null
    Setup.createError?.let { return CreateSay(if (clone) "没复制成" else "没建成", it, PillKind2.Failed, if (clone) "没复制成" else "没建成") }
    return CreateSay(if (clone) "正在复制" else "正在创建", nth + "可以先去做别的，做完在首页能看到。", PillKind2.Booting, if (clone) "复制中" else "创建中")
  }
  c!!
  val other = otherRunning(c)
  return when {
    e.isRunning(c) && e.booted() -> CreateSay("开好了", "可以进去用了。", PillKind2.Running, "运行中")
    e.isRunning(c) -> CreateSay("正在第一次开机", nth + "第一次要几分钟，以后快一些。可以先去做别的。", PillKind2.Booting, "开机中")
    e.current?.id == c.id && e.level == VmEngine.ERR -> CreateSay("没开起来", failReason(e.status), PillKind2.Failed, failWord(e.stage))
    // 问用不用快速模式的弹窗正开着
    !e.busy && !e.running() && e.quickAsk(c) -> CreateSay("建好了", "选好用哪种方式就开机。", PillKind2.Stopped, "已关机")
    other != null && !waitingToStart(c) -> CreateSay("建好了", "${other.name}开着，关掉它才能开这台。", PillKind2.Stopped, "已关机")
    other != null -> CreateSay("建好了", "正在关${other.name}，关好自动开这台。", PillKind2.Booting, "等着开机")
    else -> CreateSay("正在第一次开机", nth + "第一次要几分钟，以后快一些。可以先去做别的。", PillKind2.Booting, "开机中")
  }
}

@Composable
private fun CreateTop(f: CreateFacts) {
  val p = LocalPal.current
  val e = engine
  val c = Setup.vmId?.let { store.find(it) }
  val only = Setup.downloadOnly
  val step = if (only) 0 else createStep(f.ready, c)
  val s = sayNow(f, step, c)
  val d = AppState.draft
  val src = d.cloneFrom?.let { store.find(it) }
  val part = overall(step, c)
  val done = c != null && e.isRunning(c) && e.booted()
  Column(Modifier.padding(horizontal = Dim.Edge).padding(top = 4.dp)) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(24.dp)) {
      PhonePicture(if (s.bad) PhoneFace.Failed else PhoneFace.Booting, 112.dp, Modifier.clearAndSetSemantics { contentDescription = "大约做了 ${(part * 100).toInt()}%" }, step = if (done) 6 else (part * 6).toInt().coerceAtMost(5))
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        StatusPill(s.pill, s.word)
        Txt(if (only) "系统镜像" else c?.name ?: d.name, Ty.PhoneName, maxLines = 3, modifier = Modifier.semantics { heading() })
        Txt(f.system, Ty.Value, p.grey)
        if (!only) Txt(
          if (c != null) newVmHwLine(c.cpus, c.memMb, c.res, c.system) else if (src != null) newVmHwLine(src.cpus, src.memMb, src.res, src.system) else newVmHwLine(d.cpus, d.memMb, d.res, d.system),
          Ty.Value, p.grey,
        )
        Elapsed(done || s.bad)
      }
    }
    Txt(s.text, Ty.Say, modifier = Modifier.padding(top = 20.dp).semantics { liveRegion = LiveRegionMode.Polite })
    Txt(s.sub, Ty.Body, if (s.bad) p.red else p.grey, Modifier.padding(top = 2.dp))
    val copying = step == 1 && Setup.copyAll > 0 && Setup.createError == null
    if (step == 0 || copying) {
      ProgressBar(
        if (copying) Setup.copyDone.toFloat() / Setup.copyAll else if (e.dlTotal > 0) (e.dlDone.toFloat() / e.dlTotal).coerceIn(0f, 1f) else if (e.downloading) null else 0f,
        desc = if (copying) "复制进度" else "下载进度", modifier = Modifier.padding(top = 16.dp),
      )
      Txt(
        if (copying) "已复制 ${VmStore.sizeText(Setup.copyDone)} / ${VmStore.sizeText(Setup.copyAll)}" else if (e.downloading) dlText() else haveText(e.dlDone, e.dlTotal),
        Ty.Small, p.grey, Modifier.padding(top = 8.dp),
      )
    }
  }
}

/** 已用时：从 Setup.startedAt 数，每秒一跳（没有预估剩余时间，估不准就不写）；done = 走完了（开机完成 / 失败），停在那一刻 */
@Composable
private fun Elapsed(done: Boolean) {
  val now by produceState(SystemClock.elapsedRealtime(), done) {
    // 重试 / 重新开始时又接着数
    if (!done) Setup.endedAt = 0L else if (Setup.endedAt == 0L) Setup.endedAt = SystemClock.elapsedRealtime()
    value = if (done) Setup.endedAt else SystemClock.elapsedRealtime()
    while (!done) {
      delay(1000)
      value = SystemClock.elapsedRealtime()
    }
  }
  if (Setup.startedAt <= 0) return
  val s = maxOf(0L, (now - Setup.startedAt) / 1000)
  Txt("用了 " + if (s >= 3600) fmtHms(s) else fmtMs(s), Ty.Value, LocalPal.current.grey)
}

@Composable
private fun CreateSteps(f: CreateFacts) {
  val e = engine
  val c = Setup.vmId?.let { store.find(it) }
  val step = createStep(f.ready, c)
  val clone = AppState.draft.cloneFrom != null
  val on = c != null && e.isRunning(c)
  val booted = on && e.booted()
  val six = bootStep6(e.stage)
  val now = if (sayNow(f, step, c).bad) StepState.Failed else StepState.Current  // 停在出错上的那一步不能还像在做
  Column(Modifier.padding(horizontal = Dim.Edge).padding(top = 24.dp)) {
    // 自带底层的系统不用下 Android 14 原版
    StepItem(
      if (step > 0) StepState.Done else now, 1, "下载系统",
      when {
        step > 0 -> if (f.image) "已经有了" else "不用下"
        e.dlTotal > 0 -> "${e.dlDone * 100 / e.dlTotal}%"
        else -> null
      },
    )
    StepItem(
      if (step < 1) StepState.Pending else if (step == 1) now else StepState.Done, 2, if (clone) "复制虚拟手机" else "创建虚拟手机",
      when {
        step < 1 -> null
        step > 1 -> if (f.used > 0) "占 ${VmStore.sizeText(f.used)}" else null
        Setup.createError != null -> null
        Setup.copyAll > 0 -> "${Setup.copyDone * 100 / Setup.copyAll}%"
        else -> "正在做"
      },
    )
    StepItem(
      if (step < 2) StepState.Pending else if (booted) StepState.Done else now, 3, "第一次开机",
      if (on && !booted) "第 ${six + 1} 步，共 6 步" else null, if (on && !booted) BOOT_STEPS[six.coerceAtMost(5)] else null, last = true,
    )
  }
}

@Composable
private fun NotifyRow() {
  val on = remember { mutableStateOf(store.prefs().getBoolean("notifyBoot", true)) }
  ListGroup(Modifier.padding(top = 16.dp)) {
    ToggleRow("开机好了通知我", checked = on.value, leading = Ic.Bell, divider = false, onChange = {
      on.value = it
      store.prefs().edit().putBoolean("notifyBoot", it).apply()
      if (it) AppState.host.requestNotifications()
    })
  }
}

/** 底下的按钮：下载时是 暂停 / 继续 + 取消，开机时是 看进度，开好了是 进入手机 */
@Composable
private fun CreateActions(f: CreateFacts) {
  val e = engine
  val c = Setup.vmId?.let { store.find(it) }
  val only = Setup.downloadOnly
  val step = if (only) 0 else createStep(f.ready, c)
  Row(Modifier.fillMaxWidth().padding(horizontal = Dim.Edge).padding(top = 10.dp, bottom = Dim.Bottom), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
    val w = Modifier.weight(1f).heightIn(min = Dim.ButtonBig)
    when {
      step == 0 -> {
        PillButton("取消下载", {
          cancelImageConfirm {
            if (!only) Setup.clearPending()
            // 已经有虚拟手机的人不该被带回第一次打开的欢迎页
            if (store.list().isEmpty()) AppState.reset(Route.Welcome) else AppState.reset()
          }
        }, w, PillKind.Quit, height = Dim.ButtonBig)
        // 校验、拆包不能暂停（停了也是从头来），只留取消
        if (e.canPause()) PillButton("暂停", { e.pauseDownload() }, w, PillKind.Secondary, height = Dim.ButtonBig)
        else if (!e.downloading) PillButton(if (dlPaused() || e.dlError == null) "继续下载" else "重试", { e.install() }, w)
      }
      // 复制应用和文件要几分钟：能取消，拷了一半的会删掉
      step == 1 && e.job != null && e.jobCancelable -> PillButton("取消复制", { e.cancelJob() }, w, PillKind.Quit, height = Dim.ButtonBig)
      // 创建 / 复制抛了错：回到「还没建」，CreateDriver 会再来一次
      step == 1 && Setup.createError != null -> PillButton("重试", {
        Setup.copyDone = 0
        Setup.copyAll = 0
        Setup.createError = null
        Setup.vmId = null
      }, w)
      // 同时只能开一台：建好了，等那台关掉才能开
      step == 2 && c != null && otherRunning(c) != null -> SwitchHereButton(c.name, otherRunning(c)!!.name, waitingToStart(c), w) { startVm(c, openDetail = false) }
      step == 2 && c != null && e.isRunning(c) && e.booted() -> PillButton("进入手机", { AppState.reset(Route.Screen(c.id)) }, w)
      step == 2 && c != null -> PillButton(
        if (e.current?.id == c.id && e.level == VmEngine.ERR && !e.isRunning(c)) "看原因" else "看进度", { AppState.reset(Route.Detail(c.id)) }, w, PillKind.Secondary, height = Dim.ButtonBig,
      )
    }
  }
}
