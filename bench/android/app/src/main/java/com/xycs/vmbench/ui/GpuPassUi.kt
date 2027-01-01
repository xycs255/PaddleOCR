package com.xycs.vmbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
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
