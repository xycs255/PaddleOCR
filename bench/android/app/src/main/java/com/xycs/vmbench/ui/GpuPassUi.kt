package com.xycs.vmbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.withContext

// GPU 直通（实验）的界面：这台的设置里选图形，「开发与测试」的「GPU 直通测试」页。
// 能不能走、没成时怎么退回兼容图形，在 VmEngine 的 gpu… 几个方法和 GpuPass / GpuGuard 里；这里只显示和改选项。

internal const val GPU_WARN = "这台虚拟手机里的所有应用都能直接访问手机的 GPU。只装信得过的应用"

/** 图形：兼容 / GPU 直通。选的是这台自己的，下次开机生效；标题由外面写 */
@Composable
internal fun GpuModeCards(c: VmConfig) {
  AppState.tick  // 开机没成时引擎会记下原因，这里要跟着变
  val e = engine
  val n = c.after()
  val on = n.gpuPass()
  val vk = n.gpuSkiaVk
  val running = e.isRunning(c)
  val now = e.gpuPassNow(c)
  val fail = e.gpuFailure(c)
  val why = rememberOff<String?>(null, c.id, on, AppState.tick) { e.gpuBlockedWhy(c.after()) }
  val maker = remember(c.id, c.system) { store.isMaker(c) }
  // 打开前要拿来提醒的：最近一次测试
  val last by produceState<GpuCheck.Report?>(null, c.id, e.gpuCheckBusy, e.gpuCheckSeq) { value = withContext(UiIo.dispatcher) { VmEngine.gpuCheckReport(c) } }
  Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    OptionGroup(
      listOf(Option("兼容图形", "最稳，默认"), Option("GPU 直通", "试验中")), if (on) 1 else 0,
      { if (it == 1) gpuPassOn(c, last) else { e.setGpuMode(c, GpuPass.STD); AppState.refresh() } },
      Modifier.padding(horizontal = Dim.Edge).padding(top = 10.dp), label = "图形",
    )
    Txt(
      if (on) "虚拟机里直接用手机的 GPU 画，不再一条条转发。只支持高通 Adreno，在骁龙 8 至尊版的手机上开到过桌面，别的手机没试过。没开成会自动改回兼容图形" + (if (maker) "。" else "；你自己中途停掉的不算。") +
        (if (maker) "厂商系统也能用，还没在手机上开过；没开成、或者到了桌面以后反复崩，会自动换回兼容图形再开一次；头一次等了一分半以上还没到桌面、你自己停掉的，下次也用兼容图形。" else "") +
        "画面黑、花、缺块时 App 看不出来，不会自动换：关机后在这里选兼容图形，也可以先关「界面用 Vulkan 画」再试。" +
        if (now) "现在开着的就是直通。" else ""
      else "画面转给手机的 GPU 来画。直通是虚拟机直接用 GPU，只支持高通 Adreno，要配快速模式。",
      Ty.Small, LocalPal.current.grey, Modifier.padding(horizontal = Dim.Edge),
    )
    if (on) Callout(GPU_WARN, Tone.Warn, Ic.Warn, CalloutStyle.Box)
    if (fail != null && on) {
      Callout("上次没成，现在开机用兼容图形：${fail.text}（${relTime(fail.time)}）", Tone.Danger, Ic.Info, CalloutStyle.Box, action = "再试一次" to {
        e.gpuTryAgain(c)
        AppState.refresh()
        AppState.host.toast("下次开机再试 GPU 直通")
      })
    } else if (why == GpuPass.NO_COHOST) {
      Callout("现在选的不是快速模式，开机会用兼容图形", Tone.Warn, Ic.Info, CalloutStyle.Box,
        action = if (cohostPinned()) null else "换成快速模式" to { setRunModeUi(1) })
    } else if (why != null) Callout("开机会用兼容图形：$why", Tone.Warn, Ic.Info, CalloutStyle.Box)
    else if (on && running && !now && e.needsRelaunch(c)) {
      Callout("这台正用兼容图形开着。要关机、重开 App 再开机才换成 GPU 直通，在虚拟机里点重启不行", Tone.Warn, Ic.Info, CalloutStyle.Box,
        // 刚改的：底下滑出来的那条就有「重开」
        action = if (e.shuttingDown || c.next.has(VmPending.GPU)) null else "关机并重开" to { restartVm(c) })
    }
    e.gpuFence(c)?.let { Callout("这个系统的合成服务打不上补丁，直通时画面可能闪或缺块", Tone.Warn, Ic.Info, CalloutStyle.Box) }
    if (!running) GpuSoftCallout(c)
    if (on) ListGroup {
      ToggleRow("界面用 Vulkan 画", "安卓的界面跳过 OpenGL，直接用 Vulkan。能开机、但画面不对时可以换着试", vk, { setNext(c, VmPending.SKIA, it) })
      val debug = e.gpuDebug()
      val over = GpuPass.saysTiling(debug)
      ToggleRow(
        "分块画", if (over) "「驱动调试选项」里写了 $debug，以那里为准" else "自动时 Adreno 830 分块画，更快，别的显卡由驱动定。字花、缺块、错位就关掉",
        !n.gpuTileOff, { setNext(c, VmPending.TILE, !it) }, enabled = !over, divider = false, on = "自动",
      )
    }
  }
}

/** 说不准是不是直通的错（自己停掉的、开着时 App 没了）：说一句，点一下就换回兼容图形。没有就不出现 */
@Composable
internal fun GpuSoftCallout(c: VmConfig) {
  AppState.tick
  val e = engine
  val n = e.gpuSoft(c) ?: return
  if (!c.after().gpuPass() || e.gpuFailure(c) != null) return
  Callout("${n.text}（${relTime(n.time)}）", Tone.Warn, Ic.Info, CalloutStyle.Box, action = "改用兼容图形" to {
    e.setGpuMode(c, GpuPass.STD)
    AppState.host.toast("「${c.name}」下次开机用兼容图形")
  })
}

/** 附加内核参数里写了 cohost=：运行模式选项管不了，只能去改那里 */
private fun cohostPinned() = RunMode.policy(engine.extraArgs().split(" ")) != null

/** 打开直通：先说清楚风险；不是快速模式就一起换，说明白那是对所有虚拟手机的。last = 最近一次测试，这个版本测过没过就放在最前面 */
internal fun gpuPassOn(c: VmConfig, last: GpuCheck.Report? = null) {
  val e = engine
  if (store.apiOf(c) > 0) {
    AppState.alert("这台用不了 GPU 直通", GpuPass.OLD_SYSTEM + "。继续用兼容图形就好。")
    return
  }
  val cohost = RunMode.wantsCohostAll(e.runMode(), e.extraArgs().split(" "))
  if (!cohost && cohostPinned()) {
    AppState.alert("要先改启动参数", "GPU 直通只能在同址模式下用，但「启动参数」里写了别的 cohost=。到「设置 → 开发与测试 → 内核与启动」里把它去掉再来。")
    return
  }
  AppState.confirm(
    "打开 GPU 直通？",
    (if (last != null && last.bad() && !last.old) "${relTime(last.time)}的「${GpuCheck.TITLE}」没过：${last.summary()}。现在打开多半也不行。\n\n" else "") +
      GPU_WARN + "，出错时可能让整个手机卡住或重启。\n\n" +
      (if (cohost) "" else "它只能在快速模式（同址模式）下用，会一起换过去；运行方式对所有虚拟手机生效。\n\n") +
      "下次开机生效。没开成会自动改回兼容图形（你自己没等多久就停掉的不算），数据不受影响。建议先做一遍「开发与测试 → 测试 → ${GpuCheck.TITLE}」。",
    if (cohost) "打开" else "打开并换模式", danger = true,
  ) {
    if (!cohost) setRunModeUi(1)
    e.setGpuMode(c, GpuPass.TURNIP)
    AppState.refresh()
  }
}

/** 开发者选项 › 画面 › GPU 调试参数：空 = 不加 */
internal fun askGpuDebug() {
  AppState.ask(Words.get(R.string.setting_dev_gpu_debug), engine.gpuDebug(), Words.get(R.string.setting_dev_gpu_debug_hint), Words.get(R.string.setting_dev_gpu_debug_body)) {
    val v = GpuPass.debug(it)
    if (v == null) AppState.host.toast(Words.get(R.string.setting_dev_gpu_debug_bad)) else engine.setGpuDebug(v)
  }
}

// ---------------- GPU 测试 ----------------

@Composable
internal fun GpuCheckScreen(c: VmConfig) {
  SubPage(stringResource(R.string.setting_dev_gpu), who = c.name) {
    item("run") { LiveTick { GpuRunCard(c) } }
    item("glyph") { LiveTick { GlyphRunCard(c) } }
    item("speed") { LiveTick { SpeedRunCard(c) } }
    item("limit") { LiveTick { LimitNote(!engine.gpuCheckBusy) } }
    for (k in listOf(GpuCheck.STD, GpuCheck.GLYPH, GpuCheck.SPEED)) item("result$k") { LiveTick { GpuResult(c, k) } }
  }
}

private fun gpuKindName(kind: Int) = Words.get(
  when (kind) {
    GpuCheck.STD -> R.string.setting_gpu_pass
    GpuCheck.GLYPH -> R.string.setting_gpu_glyph
    else -> R.string.setting_gpu_speed
  },
)

/** 第几步在哪做：手机上 / 虚拟机里 */
private fun gpuWhere(part: Int) = Words.get(if (part == 0) R.string.setting_t_phone else R.string.setting_t_vm)

/** 都会让手机的 GPU 真的干活：驱动合不来时屏幕可能卡住，先问一句 */
private fun askGpu(more: Int? = null, run: () -> Unit) =
  AppState.confirm(Words.get(R.string.setting_gpu_ask), Words.get(R.string.setting_gpu_body) + if (more == null) "" else "\n" + Words.get(more), Words.get(R.string.setting_dev_start)) { run() }

@Composable
private fun gpuStep(): String = stringResource(R.string.base_dot, stringResource(R.string.setting_t_step, engine.gpuCheckPart + 1, 2), gpuWhere(engine.gpuCheckPart))

@Composable
private fun GpuRunCard(c: VmConfig) {
  val e = engine
  val why = rememberOff<String?>(null, c.id, AppState.tick) { e.cannotGpuCheck(c) }
  RunCard(
    gpuKindName(GpuCheck.STD), stringResource(R.string.setting_gpu_sub), why,
    if (e.gpuCheckBusy && e.gpuCheckKind == GpuCheck.STD) Running(gpuStep(), null, null, e.jobCancelable) else null,
  ) { askGpu { e.gpuCheckRun(c) } }
}

/** 分块画会花字的那个毛病改好了没有：故意弄出来，看改过的顶不顶得住，再单独画久一点 */
@Composable
private fun GlyphRunCard(c: VmConfig) {
  val e = engine
  val why = rememberOff<String?>(null, c.id, AppState.tick) { e.cannotGpuCheck(c) }
  RunCard(
    gpuKindName(GpuCheck.GLYPH), stringResource(R.string.setting_gpu_glyph_sub), why,
    if (e.gpuCheckBusy && e.gpuCheckGlyph) Running(gpuStep(), null, null, e.jobCancelable) else null,
  ) { askGpu(R.string.setting_gpu_body_stop) { e.gpuCheckRun(c, true) } }
}

/** 只在手机上量，不开虚拟机：所以没下载系统也能做。测的时候这一页特意不动，免得占显卡 */
@Composable
private fun SpeedRunCard(c: VmConfig) {
  val e = engine
  val why = rememberOff<String?>(null, c.id, AppState.tick) { e.cannotGpuSpeed() }
  RunCard(
    gpuKindName(GpuCheck.SPEED), stringResource(R.string.setting_gpu_speed_sub), why,
    if (e.gpuCheckBusy && e.gpuCheckKind == GpuCheck.SPEED) Running(stringResource(R.string.setting_dev_testing), null, stringResource(R.string.setting_gpu_speed_hold), e.jobCancelable, still = true) else null,
  ) { askGpu { e.gpuCheckRun(c, GpuCheck.SPEED) } }
}

@Composable
private fun GpuResult(c: VmConfig, kind: Int) {
  val p = LocalPal.current
  val e = engine
  val seq = e.gpuCheckSeq
  val prep = e.gpuCheckBusy && e.gpuCheckKind == kind && seq == 0  // 盘上还是上一轮的
  val r by produceState<GpuCheck.Report?>(null, c.id, e.gpuCheckBusy, seq) {
    value = if (prep) null else withContext(UiIo.dispatcher) { VmEngine.gpuCheckReport(c, kind) }
  }
  if (prep) return
  val rep = r ?: return
  fun text() = rep.full() + "\n" + e.deviceLine()
  Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    ResultTitle(gpuKindName(kind), { text() }, rep.title() to { text() })
    ResultCard(rep.summary(), testedText(rep.time, rep.app, rep.vm), rep.old) {
      rep.advice()?.let { Txt(it, Ty.Value) }
      if (kind == GpuCheck.SPEED) Txt((GpuSpeed.rows(rep.parts[0]) + GpuSpeed.NOTE).joinToString("\n"), Ty.Small, p.grey)
    }
    GlassGroup {
      rep.parts.take(rep.steps()).forEachIndexed { n, i ->
        ResultRow(GpuCheck.MARK[i.state], gpuWhere(n), i.why, onClick = if (n <= rep.cur) ({ AppState.go(Route.LogFile(c.id, VmEngine.gpuCheckLog(c, n, kind).path)) }) else null)
      }
    }
    for (i in rep.parts.indices) {
      val l = rep.parts[i].lines
      if (l.isEmpty()) continue
      GroupLabel(stringResource(R.string.setting_gpu_out, gpuWhere(i)))
      RawBox(l.joinToString("\n"))
    }
  }
}
