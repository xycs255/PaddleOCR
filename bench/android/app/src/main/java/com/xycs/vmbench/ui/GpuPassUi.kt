package com.xycs.vmbench

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// GPU 直通（实验）的界面：这台的「引擎与性能」里选图形的两张卡，开发者选项的「GPU 直通测试」页。
// 能不能走、没成时怎么退回兼容图形，在 VmEngine 的 gpu… 几个方法和 GpuPass / GpuGuard 里；这里只显示和改选项。

internal const val GPU_WARN = "这台虚拟手机里的所有应用都能直接访问手机的 GPU。只装信得过的应用"

/** 图形：兼容 / GPU 直通。选的是这台自己的，下次开机生效 */
@Composable
internal fun GpuModeCards(c: VmConfig) {
  AppState.tick  // 开机没成时引擎会记下原因，这里要跟着变
  val p = LocalPal.current
  val e = engine
  val on = c.gpuPass()
  val running = e.isRunning(c)
  val now = e.gpuPassNow(c)
  val fail = e.gpuFailure(c)
  val why = e.gpuBlockedWhy(c)
  // 打开前要拿来提醒的：最近一次测试。读文件，放后台
  val last by produceState<GpuCheck.Report?>(null, c.id, e.gpuCheckBusy, e.gpuCheckSeq) { value = withContext(Dispatchers.IO) { VmEngine.gpuCheckReport(c) } }
  Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
    ChoiceCard(
      "兼容", "gfxstream", !on, { if (on) e.setGpuMode(c, GpuPass.STD) }, icon = Ic.Screen, iconTone = Tone.Accent,
      badge = if (running && !now) "正在用" else null, radius = Dim.R28,
      content = { T("画面转给手机的 GPU 来画。最稳，默认用它", 13, p.text2, lineHeight = 20, modifier = Modifier.padding(top = 12.dp)) },
    )
    ChoiceCard(
      GpuPass.TITLE, "只能和快速模式（同址模式）一起用", on, { if (!on) gpuPassOn(c, last) }, icon = Ic.Chip, iconTone = Tone.Warn,
      badge = if (now) "正在用" else null, radius = Dim.R28,
      content = {
        T("虚拟机里直接用手机的 GPU 画，不再一条条转发。只支持高通 Adreno，在骁龙 8 至尊版的手机上开到过桌面，别的手机没试过。没开成会自动改回兼容图形；你自己中途停掉的不算", 13, p.text2, lineHeight = 20, modifier = Modifier.padding(top = 12.dp))
        Callout(GPU_WARN, Tone.Warn, Ic.AlertTriangle, CalloutStyle.Strip, modifier = Modifier.padding(top = 12.dp))
      },
    )
    if (fail != null && on) {
      Callout("上次没成，现在开机用兼容图形：${fail.text}（${relTime(fail.time)}）", Tone.Danger, Ic.Info, CalloutStyle.Box, action = "再试一次" to {
        e.gpuTryAgain(c)
        AppState.host.toast("下次开机再试 GPU 直通")
      })
    } else if (why == GpuPass.NO_COHOST) {
      Callout("现在选的不是快速模式，开机会用兼容图形", Tone.Warn, Ic.Info, CalloutStyle.Box,
        action = if (cohostPinned()) null else "换成快速模式" to { setRunModeUi(1) })
    } else if (why != null) Callout("开机会用兼容图形：$why", Tone.Warn, Ic.Info, CalloutStyle.Box)
    else if (on && running && !now && e.needsRelaunch(c)) {
      Callout("这台正用兼容图形开着。要关机、重开 App 再开机才换成 GPU 直通，在虚拟机里点重启不行", Tone.Warn, Ic.Info, CalloutStyle.Box,
        action = if (e.shuttingDown) null else "关机并重开" to { restartVm(c) })
    }
    e.gpuFence(c)?.let { Callout("这个系统的合成服务打不上补丁，直通时画面可能闪或缺块", Tone.Warn, Ic.Info, CalloutStyle.Box) }
    if (!running) GpuSoftCallout(c)
    if (on) ListGroup {
      ToggleRow("界面用 Vulkan 画", "安卓的界面跳过 OpenGL，直接用 Vulkan。能开机、但画面不对时可以换着试", c.gpuSkiaVk, {
        c.gpuSkiaVk = it
        c.save()
        AppState.refresh()
      }, divider = false)
    }
  }
}

/** 说不准是不是直通的错（自己停掉的、开着时 App 没了）：说一句，点一下就换回兼容图形。没有就不出现 */
@Composable
internal fun GpuSoftCallout(c: VmConfig) {
  AppState.tick
  val e = engine
  val n = e.gpuSoft(c) ?: return
  if (!c.gpuPass() || e.gpuFailure(c) != null) return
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
    AppState.alert("要先改附加内核参数", "GPU 直通只能在同址模式下用，但「附加内核参数」里写了别的 cohost=。到「设置 → 开发者选项」里把它去掉再来。")
    return
  }
  AppState.confirm(
    "打开 GPU 直通？",
    (if (last != null && last.bad() && !last.old) "${relTime(last.time)}的「${GpuCheck.TITLE}」没过：${last.summary()}。现在打开多半也不行。\n\n" else "") +
      GPU_WARN + "，出错时可能让整个手机卡住或重启。\n\n" +
      (if (cohost) "" else "它只能在快速模式（同址模式）下用，会一起换过去；运行方式对所有虚拟手机生效。\n\n") +
      "下次开机生效。没开成会自动改回兼容图形（你自己中途停掉的不算），数据不受影响。建议先做一遍「开发者选项 → ${GpuCheck.TITLE}」。",
    if (cohost) "打开" else "打开并换模式", danger = true,
  ) {
    if (!cohost) setRunModeUi(1)
    e.setGpuMode(c, GpuPass.TURNIP)
  }
}

/** 开发者选项里的「驱动调试选项」：空 = 不加 */
internal fun askGpuDebug() {
  AppState.ask(
    "GPU 直通驱动的调试选项", engine.gpuDebug(), "比如 nobin,noubwc",
    "画面花、卡死时按别人的要求填，平时留空。几个词用逗号隔开，写进 TU_DEBUG。对所有开了 GPU 直通的虚拟手机和「${GpuCheck.TITLE}」生效，下次开机起。",
  ) {
    val v = GpuPass.debug(it)
    if (v == null) AppState.host.toast("只能写小写字母、数字、下划线，用逗号隔开") else engine.setGpuDebug(v)
  }
}

// ---------------- GPU 直通测试 ----------------

@Composable
internal fun GpuCheckScreen(c: VmConfig) {
  AppPage(header = { BackHeader(GpuCheck.TITLE) }) {
    item("run") { GpuRunCard(c) }
    item("result") { GpuResult(c) }
  }
}

@Composable
private fun GpuRunCard(c: VmConfig) {
  AppState.tick
  val p = LocalPal.current
  val e = engine
  AppCard(Modifier.padding(top = 4.dp), radius = Dim.R28, padding = PaddingValues(20.dp)) {
    if (e.gpuCheckBusy) {
      T("第 ${e.gpuCheckPart + 1} 步，共 2 步：${GpuCheck.NAME[e.gpuCheckPart]}", 16, p.text, FontWeight.SemiBold)
      ProgressBar(null, modifier = Modifier.padding(top = 12.dp), desc = "测试进度")
      T("屏幕可能会卡一下。第一步最多 2 分钟，第二步最多 5 分钟。", 13, p.text2, lineHeight = 20, modifier = Modifier.padding(top = 12.dp))
      PillButton("取消", { e.cancelJob() }, Modifier.fillMaxWidth().padding(top = 16.dp), PillKind.Secondary, enabled = e.jobCancelable)
      return@AppCard
    }
    T("看这台手机能不能用 GPU 直通", 16, p.text, FontWeight.SemiBold)
    T(
      "先在手机上用直通的驱动画几个小图，再开一次很短的虚拟机，在里面画同样的图，画完就关。两边一对，就知道问题在驱动还是在虚拟机。" +
        "不进安卓，不碰「${c.name}」的数据，也不会替你打开直通。",
      13, p.text2, lineHeight = 20, modifier = Modifier.padding(top = 6.dp),
    )
    val why = e.cannotGpuCheck(c)
    PillButton("开始测试", {
      AppState.confirm("开始 GPU 直通测试？", "会让手机的 GPU 真的干活。驱动和这台手机合不来时，屏幕可能卡住，手机也可能自己重启。先把别的 App 里没保存的东西存好。", "开始") { e.gpuCheckRun(c) }
    }, Modifier.fillMaxWidth().padding(top = 16.dp), icon = Ic.Play, enabled = why == null)
    if (why != null) T(why, 12, p.warn, lineHeight = 18, modifier = Modifier.padding(top = 10.dp))
  }
  if (!e.gpuCheckBusy && phantomLimitOff() == false)
    Callout("要先停用子进程限制", Tone.Warn, Ic.Warn, CalloutStyle.Box, action = "去打开" to { AppState.host.openDevSettings() }, modifier = Modifier.padding(top = 10.dp))
}

@Composable
private fun GpuResult(c: VmConfig) {
  AppState.tick
  val p = LocalPal.current
  val e = engine
  val seq = e.gpuCheckSeq
  val prep = e.gpuCheckBusy && seq == 0  // 盘上还是上一轮的
  val r by produceState<GpuCheck.Report?>(null, c.id, e.gpuCheckBusy, seq) {
    value = if (prep) null else withContext(Dispatchers.IO) { VmEngine.gpuCheckReport(c) }
  }
  if (prep) return
  val rep = r ?: return
  val text = rep.full() + "\n" + e.deviceLine()
  SectionLabel("结果") {
    Row {
      LinkButton("复制", { AppState.host.copy(text) }, size = 13)
      LinkButton("分享", { AppState.host.share(text, GpuCheck.TITLE) }, size = 13)
    }
  }
  AppCard(radius = Dim.R24, padding = PaddingValues(horizontal = 18.dp, vertical = 14.dp)) {
    val bad = rep.parts.any { it.state == GpuCheck.FAIL || it.state == GpuCheck.TIMEOUT }
    T(rep.summary(), 15, if (bad) p.danger else p.text, FontWeight.SemiBold, lineHeight = 22)
    rep.advice()?.let { T(it, 13, p.text, lineHeight = 20, modifier = Modifier.padding(top = 4.dp)) }
    T("${relTime(rep.time)}，App ${rep.app}，${rep.vm}", 12, p.text2, modifier = Modifier.padding(top = 2.dp, bottom = 6.dp))
    if (rep.old) T(CohostCheck.OLD, 12, p.warn, modifier = Modifier.padding(bottom = 6.dp))
    rep.parts.forEachIndexed { i, it -> GpuPartRow(c, i, it, i <= rep.cur) }
  }
  for (i in rep.parts.indices) {
    val l = rep.parts[i].lines
    if (l.isEmpty()) continue
    SectionLabel(GpuCheck.NAME[i] + "的输出")
    Box(Modifier.padding(horizontal = Dim.Gutter).fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(p.console).horizontalScroll(rememberScrollState()).padding(12.dp)) {
      T(l.joinToString("\n"), 11, p.consoleText, mono = true, lineHeight = 16)
    }
  }
  T(
    "点一步能看它的完整日志。「诊断摘要」里也带着这一段。",
    12, p.text3, lineHeight = 18, modifier = Modifier.padding(start = Dim.TextGutter, end = Dim.TextGutter, top = 10.dp),
  )
}

@Composable
private fun GpuPartRow(c: VmConfig, n: Int, i: GpuCheck.Part, started: Boolean) {
  val p = LocalPal.current
  val tone = when (i.state) {
    GpuCheck.OK -> p.success
    GpuCheck.FAIL, GpuCheck.TIMEOUT -> p.danger
    else -> p.text3
  }
  val open = if (started) ({ AppState.go(Route.LogFile(c.id, VmEngine.gpuCheckLog(c, n).path)) }) else null
  Row(Modifier.fillMaxWidth().tap(open).padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
    T(GpuCheck.MARK[i.state], 13, tone, FontWeight.SemiBold, maxLines = 1, lineHeight = 20, modifier = Modifier.width(32.dp))
    Column(Modifier.weight(1f)) {
      T(GpuCheck.NAME[n], 14, p.text, FontWeight.Medium, lineHeight = 20)
      if (i.why.isNotEmpty()) T(i.why, 12, p.text2, lineHeight = 18)
    }
  }
}
