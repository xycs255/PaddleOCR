package com.xycs.vmbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.withContext

// GPU 直通的界面：打开前问一次、没成时的提醒（虚拟机设置里选显卡的那几块在 VmSettingParts.kt），「开发与测试」的「GPU 直通测试」页。
// 能不能走、没成时怎么退回兼容图形，在 VmEngine 的 gpu… 几个方法和 GpuPass / GpuGuard 里；这里只显示和改选项。

/** 说不准是不是直通的错（自己停掉的、开着时 App 没了）：说一句，点一下就换回兼容图形。没有就不出现 */
@Composable
internal fun GpuSoftCallout(c: VmConfig) {
  AppState.tick
  val e = engine
  val n = e.gpuSoft(c) ?: return
  if (!c.after().gpuPass() || e.gpuFailure(c) != null) return
  NoteCard(Words.get(R.string.system_gpu_soft), relTime(n.time), Words.get(R.string.system_gpu_use_std) to {
    e.setGpuMode(c, GpuPass.STD)
    AppState.refresh()
    AppState.host.toast(Words.get(R.string.base_after_restart))
  })
}

/** 附加内核参数里写了 cohost=：运行模式选项管不了，只能去改那里 */
internal fun cohostPinned() = RunMode.policy(engine.extraArgs().split(" ")) != null

/** 打开直通：先说清楚风险；不是快速模式就一起换，说明白那是对所有虚拟手机的。last = 最近一次测试，这个版本测过没过就放在最前面 */
internal fun gpuPassOn(c: VmConfig, last: GpuCheck.Report? = null) {
  val e = engine
  if (store.apiOf(c) > 0) {
    AppState.alert(Words.get(R.string.system_gpu_cannot), Words.get(R.string.system_gpu_old))
    return
  }
  val cohost = RunMode.wantsCohostAll(e.runMode(), e.extraArgs().split(" "))
  if (!cohost && cohostPinned()) {
    AppState.alert(Words.get(R.string.system_gpu_cannot), Words.get(R.string.system_gpu_pinned))
    return
  }
  AppState.confirm(
    Words.get(R.string.system_gpu_ask),
    listOfNotNull(
      if (last != null && last.bad() && !last.old) Words.get(R.string.system_gpu_ask_bad, relTime(last.time)) else null, Words.get(R.string.system_gpu_risk), Words.get(R.string.system_gpu_ask_risk),
      if (cohost) null else Words.get(R.string.system_gpu_ask_fast), Words.get(R.string.system_gpu_ask_back),
    ).joinToString("\n"),
    Words.get(if (cohost) R.string.system_turn_on else R.string.system_gpu_ask_both),
  ) {
    if (!cohost) setRunModeUi(1)
    e.setGpuMode(c, GpuAdreno.first())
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
    ResultTitle(gpuKindName(kind), { text() }, Say.of(rep.title()) to { text() })
    ResultCard(rep.summary(), testedText(rep.time, rep.app, rep.vm), rep.old) {
      engineNote(rep.advice())?.let { Txt(it, Ty.Value) }
      if (kind == GpuCheck.SPEED) {
        val notes = intArrayOf(R.string.engine_gs_note1, R.string.engine_gs_note4, R.string.engine_gs_note7).map { Words.get(it) }
        Txt((GpuSpeed.rows(rep.parts[0]).mapNotNull(::engineNote) + notes.joinToString(" · ")).joinToString("\n"), Ty.Small, p.grey)
      }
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
