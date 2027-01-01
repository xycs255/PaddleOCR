package com.xycs.vmbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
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
    e.setGpuMode(c, GpuPass.TURNIP)
    AppState.refresh()
  }
}

/** 「开发与测试 → 图形」里的「驱动调试选项」：空 = 不加 */
internal fun askGpuDebug() {
  AppState.ask(
    "GPU 直通驱动的调试选项", engine.gpuDebug(), "比如 sysmem",
    "画面花、卡死时按别人的要求填，平时留空。几个词用逗号隔开，写进 TU_DEBUG。对所有开了 GPU 直通的虚拟手机和「${GpuCheck.TITLE}」生效，下次开机起。\n\n" +
      "Adreno 830（骁龙 8 至尊版）留空时分块画。字花、缺块、错位，填 sysmem 就是不分块；只想改一台，到那台的「图形」里把「分块画」选成「关」。这里写了 gmem 或 sysmem，就以这里为准。",
  ) {
    val v = GpuPass.debug(it)
    if (v == null) AppState.host.toast("只能写小写字母、数字、下划线，用逗号隔开") else engine.setGpuDebug(v)
  }
}

// ---------------- GPU 直通测试 ----------------

@Composable
internal fun GpuCheckScreen(c: VmConfig) {
  AppPage(header = { BackHeader(GpuCheck.TITLE, who = c.name) }) {
    item("run") { GpuRunCard(c) }
    item("glyph") { Column(Modifier.padding(top = 8.dp)) { GlyphRunCard(c) } }
    item("speed") { Column(Modifier.padding(top = 8.dp)) { SpeedRunCard(c) } }
    item("limit") { LimitNote(!engine.gpuCheckBusy) }
    item("result") { GpuResult(c, GpuCheck.STD) }
    item("glyphResult") { GpuResult(c, GpuCheck.GLYPH) }
    item("speedResult") { GpuResult(c, GpuCheck.SPEED) }
  }
}

@Composable
private fun GpuRunCard(c: VmConfig) {
  AppState.tick
  val e = engine
  val why = rememberOff<String?>(null, c.id, AppState.tick) { e.cannotGpuCheck(c) }
  RunCard(
    "看这台手机能不能用 GPU 直通",
    "先在手机上用直通的驱动画几个小图，再开一次很短的虚拟机，在里面画同样的图，画完就关。两边一对，就知道问题在驱动还是在虚拟机。" +
      "不进安卓，不碰「${c.name}」的数据，也不会替你打开直通。",
    "开始测试", why,
    if (e.gpuCheckBusy && e.gpuCheckKind == GpuCheck.STD) Running("第 ${e.gpuCheckPart + 1} 步，共 2 步：${GpuCheck.NAME[e.gpuCheckPart]}", null, "屏幕可能会卡一下。第一步最多 4 分钟，第二步最多 6 分钟。", e.jobCancelable) else null,
  ) {
    AppState.confirm("开始 GPU 直通测试？", "会让手机的 GPU 真的干活。驱动和这台手机合不来时，屏幕可能卡住，手机也可能自己重启。先把别的 App 里没保存的东西存好。", "开始") { e.gpuCheckRun(c) }
  }
}

/** 分块画会花字的那个毛病改好了没有：故意弄出来，看改过的顶不顶得住，再单独画久一点 */
@Composable
private fun GlyphRunCard(c: VmConfig) {
  AppState.tick
  val e = engine
  val why = rememberOff<String?>(null, c.id, AppState.tick) { e.cannotGpuCheck(c) }
  RunCard(
    GpuCheck.GLYPH_TITLE,
    "看分块画会花字的毛病改好了没有。先故意弄出会花的情形，没改过的和改过的驱动轮着画，几秒就能分出来；再照平时的样子画字和透明的层，看还有没有别的原因。" +
      "手机上一分半钟，虚拟机里一分钟。Adreno 830 默认就是分块画的；测完不会替你改设置。「驱动调试选项」里填的词照用。",
    "测三分钟", why,
    if (e.gpuCheckBusy && e.gpuCheckGlyph) Running("第 ${e.gpuCheckPart + 1} 步，共 2 步：${GpuCheck.NAME[e.gpuCheckPart]}", null, "第一步一分半钟，第二步一分多钟。手机可能会热、会卡。", e.jobCancelable) else null,
  ) {
    AppState.confirm("开始「${GpuCheck.GLYPH_TITLE}」？", "会让手机的 GPU 满负荷跑三分钟。驱动和这台手机合不来时，屏幕可能卡住，手机也可能自己重启。先把别的 App 里没保存的东西存好。\n\n中间停掉的话，显卡里可能留着测试时写的值；停掉以后别的画面不对劲，重启手机就好。", "开始") { e.gpuCheckRun(c, true) }
  }
}

/** 只在手机上量，不开虚拟机：所以没下载系统也能做 */
@Composable
private fun SpeedRunCard(c: VmConfig) {
  AppState.tick
  val e = engine
  val why = rememberOff<String?>(null, c.id, AppState.tick) { e.cannotGpuSpeed() }
  RunCard(
    GpuSpeed.TITLE,
    "分块和不分块是显卡的两种画法。在手机上轮流用这两种画列表、叠很多层的半透明、模糊，看哪种快，约一分钟。不开虚拟机，不改任何设置，「驱动调试选项」里填的词也不带。" + GpuSpeed.LIMIT,
    "测一分钟", why,
    if (e.gpuCheckBusy && e.gpuCheckKind == GpuCheck.SPEED) Running("正在手机上量", null, "约一分钟。先别用手机，别的画面也会占显卡，量出来不准。这一页也特意不动，不是卡住了。", e.jobCancelable, still = true) else null,
  ) {
    AppState.confirm("开始「${GpuSpeed.TITLE}」？", "会让手机的 GPU 忙一分钟。驱动和这台手机合不来时，屏幕可能卡住，手机也可能自己重启。先把别的 App 里没保存的东西存好。", "开始") { e.gpuCheckRun(c, GpuCheck.SPEED) }
  }
}

@Composable
private fun GpuResult(c: VmConfig, kind: Int) {
  AppState.tick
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
  Column(Modifier.fillMaxWidth()) {
    SectionLabel(if (kind != GpuCheck.STD) "「${rep.title()}」的结果" else "结果") {
      Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        LinkButton("复制", { AppState.host.copy(text()) }, pad = 0.dp)
        LinkButton("分享", { AppState.host.share(text(), rep.title()) }, pad = 0.dp)
      }
    }
    ResultHead(rep.summary(), rep.troubled() || rep.parts.any { it.state == GpuCheck.FAIL || it.state == GpuCheck.TIMEOUT }, "${relTime(rep.time)}，App ${rep.app}，${rep.vm}", rep.old)
    rep.advice()?.let { Txt(it, Ty.Body, modifier = Modifier.padding(horizontal = Dim.Edge)) }
    if (kind == GpuCheck.SPEED) Txt((GpuSpeed.rows(rep.parts[0]) + GpuSpeed.NOTE).joinToString("\n"), Ty.Small, p.grey, Modifier.padding(horizontal = Dim.Edge).padding(top = 6.dp))
    ListGroup {
      rep.parts.take(rep.steps()).forEachIndexed { n, i ->
        val color = when (i.state) {
          GpuCheck.OK -> p.green
          GpuCheck.FAIL, GpuCheck.TIMEOUT -> p.red
          else -> p.grey
        }
        ResultRow(GpuCheck.MARK[i.state], color, GpuCheck.NAME[n], i.why, divider = n < rep.steps() - 1,
          onClick = if (n <= rep.cur) ({ AppState.go(Route.LogFile(c.id, VmEngine.gpuCheckLog(c, n, kind).path)) }) else null)
      }
    }
    for (i in rep.parts.indices) {
      val l = rep.parts[i].lines
      if (l.isEmpty()) continue
      SectionLabel(GpuCheck.NAME[i] + "的输出")
      RawBox(l.joinToString("\n"), Modifier.padding(horizontal = Dim.Edge).padding(top = 4.dp))
    }
    FootNote("点一步能看它的完整日志。「诊断摘要」里也带着这一段。")
  }
}
