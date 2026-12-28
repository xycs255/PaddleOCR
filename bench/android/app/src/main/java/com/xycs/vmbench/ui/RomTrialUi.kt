package com.xycs.vmbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.xycs.vmbench.VmEngine.TrialView
import com.xycs.vmbench.rom.RomAdapt
import com.xycs.vmbench.rom.RomAdapt.Run
import com.xycs.vmbench.rom.RomFix

// 「自己试」（引擎里的 trial*、adapt*，规矩在 rom/RomTrial）：第一次开导入的厂商系统时问一次；试的时候详情页换成进度；
// 试完在这台的页面上说一句，改动和开关在「App 自己改的地方」。没成给一份能复制的短报告。

/** 用户同意了、可是要先重开 App 的那台：重开以后接着开始试 */
private const val TRIAL_NEXT = "trialNext"

/** 没成、没试完的页面上，「开机」按钮旁边的一句 */
internal const val TRY_ONCE = "还可以再试一轮，在「App 自己改的地方」。平常开一次机以后，就不能再自动试了。"

/** 问一次。先不开机 = 下次点开机再问 */
internal fun askTrial(c: VmConfig) {
  AppState.dialog = DialogSpec(
    "要不要让它自己试？",
    "选「直接开机」，这台以后就不能再自动试了，想试要另建一台。\n" +
      "自己试：App 开机试几次，哪个组件反复崩就先不启动它。大约 15 分钟，手机会热，屏幕要亮着，随时能停。不保证能到桌面。",
    "让它自己试", cancel = "先不开机", onConfirm = { startTrial(c) },
    extra = "直接开机", onExtra = {
      engine.trialNo(c)
      startVm(c)
    },
  )
}

/** 开始试（用户点了才调） */
internal fun startTrial(c: VmConfig) {
  val why = engine.trialCannot(c)
  if (why != null) return AppState.alert("现在不能试", why)
  if (engine.needsRelaunch(c) || engine.gfxModeStale()) {
    if (relaunchBlocked()) return
    AppState.confirm("要重开 App", "画面的分辨率、图形方式和渲染方式在 App 打开期间定死了，这台和刚才开过的不一样。重开 App 后自动开始试。" + relaunchNote(), "重开并开始") {
      store.prefs().edit().putString(TRIAL_NEXT, c.id).commit()  // 重开 App 会马上结束进程，要等它写完
      AppState.host.relaunch(c.id)
    }
    return
  }
  AppState.autoEnterOnce = null
  engine.trialStart(c)?.let { return AppState.alert("现在不能试", it) }
  AppState.host.requestNotifications()
  AppState.reset(Route.Detail(c.id))
}

/** App 刚打开就要开的那台（重开 App 以后、打开时自动开机）：答应过试的接着试，没问过的先问 */
internal fun startOnOpen(c: VmConfig) {
  val next = store.prefs().getString(TRIAL_NEXT, null)
  if (next != null) store.prefs().edit().remove(TRIAL_NEXT).apply()
  if (next == c.id) engine.trialStart(c)?.let { AppState.alert("现在不能试", it) }
  else if (engine.trialAsk(c)) askTrial(c)
  else if (engine.quickAsk(c)) askQuick(c)
  else engine.start(c)
}

/** 另一台开着，而这台还没问过要不要自己试：先关那台，回来再问，不能直接换过来开 */
internal fun closeForTrial(other: VmConfig, c: VmConfig) = AppState.confirm(
  "先关掉${other.name}？", "同时只能开一台。${other.name}会正常关机，没保存的内容会丢。\n「${c.name}」是导入的厂商系统，第一次开会先问你要不要让 App 自己试，所以关好以后再点一次开机。", "关掉",
) { engine.shutdown() }

/** 停下（先确认）：虚拟机一起关 */
internal fun stopTrial() {
  AppState.dialog = DialogSpec("停下，不试了？", "虚拟机会一起关掉。已经看出有用的改动留着，正在试的先放下，以后可以重新试一轮。", "停下", danger = true, cancel = "接着试", onConfirm = {
    engine.active()?.let { engine.trialStop(it) }
  })
}

// ---------------- 正在试：详情页的样子 ----------------

private data class TryNow(val name: String, val count: String, val used: String, val last: String, val doing: String, val step: Int, val live: Boolean, val say: String)

/** 只读内存里的东西。刚好结束的那一下是 null，外面马上换页 */
private fun tryNow(c: VmConfig): TryNow? {
  val e = engine
  val l = e.trialLine(c) ?: return null
  val up = e.isRunning(c)
  val step = if (up) bootStep6(e.stage) else 0
  val say = when {
    !up -> e.status.removePrefix("自己试：")
    e.booted() -> "到桌面了，正在看有没有东西反复崩"
    else -> "正在开机：第 ${step + 1} 步，共 6 步，${BOOT_STEPS[step.coerceAtMost(5)]}"
  }
  return TryNow(c.name, l[0].substringBefore(" · "), l[0].substringAfter(" · "), l[1], l[2], step, up && e.stage >= 8, say)
}

@Composable
internal fun DetailTrying(c: VmConfig, fact: State<VmFact>) {
  val now by remember(c.id) {
    derivedStateOf {
      AppState.tick
      tryNow(c)
    }
  }
  AppPage(header = { DetailHeader(c) }, bottomBar = { TryBar(c) }) {
    val t = now ?: return@AppPage
    item("head") { TryTop(c, t, fact) }
    item("say") { TrySay(t) }
    item("about") { TryAbout(t) }
    item("keep") {
      Callout("手机会热。屏幕要亮着，切到别的 App 就停在两次开机中间等你回来。它会自己重启几次，试完再进手机。", Tone.Neutral, Ic.Info, CalloutStyle.Box, modifier = Modifier.padding(top = 12.dp))
    }
  }
}

@Composable
private fun TryTop(c: VmConfig, t: TryNow, fact: State<VmFact>) {
  PhoneHead(112.dp, 24.dp, 150.dp, { w ->
    PhoneThumb(c, w, if (t.step >= 6) VmPhase.Running else VmPhase.Booting, bootStep = engine.stage + 1, allowLive = true, desc = "${t.name}正在自己试，试完才能进去", onClick = null)
  }) { m ->
    Column(m, verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically)) {
      StatusPill(PillKind2.Booting, "正在自己试")
      Txt(t.name, Ty.PhoneName, modifier = Modifier.sharedName(c.id, t.name, Ty.PhoneName).semantics { heading() }, maxLines = 3)
      if (fact.value.system.isNotEmpty()) Txt(fact.value.system, Ty.Value, LocalPal.current.grey)
    }
  }
}

@Composable
private fun TrySay(t: TryNow) {
  Column(Modifier.padding(horizontal = Dim.Edge).padding(top = 20.dp)) {
    Txt(t.count, Ty.Say, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite; heading() })
    Txt(t.used + "，一共大约 15 分钟，到点就停。", Ty.Body, LocalPal.current.grey, Modifier.padding(top = 8.dp))
    SegmentBar(6, t.step, if (t.step < 6) t.step else null, modifier = Modifier.padding(top = 16.dp), desc = "开机进度")
    Txt(t.say, Ty.Body, modifier = Modifier.padding(top = 10.dp))
  }
}

@Composable
private fun TryAbout(t: TryNow) {
  val p = LocalPal.current
  AppCard(Modifier.padding(top = 20.dp)) {
    if (t.last.isNotEmpty()) {
      Txt("上次", Ty.Small, p.grey)
      Txt(t.last, Ty.Body, modifier = Modifier.padding(bottom = 12.dp))
    }
    Txt("这次", Ty.Small, p.grey)
    Txt(t.doing, Ty.Body)
  }
}

@Composable
private fun TryBar(c: VmConfig) {
  Row(Modifier.padding(horizontal = Dim.Edge).padding(top = 8.dp, bottom = Dim.Bottom), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
    PillButton("看日志", { AppState.go(Route.Log(c.id)) }, Modifier.weight(1f), PillKind.Secondary, height = Dim.ButtonBig)
    PillButton("停下", ::stopTrial, Modifier.weight(1f), PillKind.Quit, height = Dim.ButtonBig)
  }
}

// ---------------- 试完了 ----------------

private fun runWord(r: Run) = when (r) {
  Run.NONE -> "还没有让 App 自己试过"
  Run.RUNNING -> "正在自己试"
  Run.GOOD -> "能用了"
  Run.USABLE -> "能开到桌面"
  Run.FAILED -> "没开到桌面"
  Run.PAUSED -> "没有试完"
}

private fun TrialView.used() = rows.count { it.on }

/** 结果那句，去掉和标题一样的开头 */
private fun TrialView.say() = result.removePrefix(runWord(state)).trimStart('，').trimEnd('。') + "。"

private fun TrialView.hints() = rows.count { it.state == RomAdapt.State.HINT }

/** 「App 自己改的地方」那一行后面的字 */
internal fun adaptValue(v: TrialView): String {
  val n = v.used()
  val h = v.hints()
  return when {
    n > 0 -> "$n 处" + if (h > 0) "，$h 条建议" else ""
    h > 0 -> "$h 条建议"
    v.state == Run.PAUSED -> "没有试完"
    v.fixes > 0 -> "开机前 ${v.fixes} 处"
    else -> "没有"
  }
}

/** 这台自己试的情况；不是厂商系统、还没读出来是 null */
@Composable
internal fun rememberTrial(c: VmConfig): TrialView? = rememberOff<TrialView?>(null, c.id, AppState.tick) { engine.trialView(c) }

/** 刚试完：在这台的页面上说一句，点「知道了」就收起来，以后从「App 自己改的地方」进 */
@Composable
internal fun TrialDoneCard(c: VmConfig, modifier: Modifier = Modifier) {
  val v = rememberTrial(c) ?: return
  if (v.told || v.state == Run.NONE || v.state == Run.RUNNING) return
  val p = LocalPal.current
  val n = v.used()
  AppCard(modifier) {
    Txt(runWord(v.state), Ty.Section, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    Txt(v.say(), Ty.Body, modifier = Modifier.padding(top = 4.dp))
    Txt(if (n > 0) "改了 $n 处，都可以单独关掉。" else "没有试出要另外改的。", Ty.Body, p.grey, Modifier.padding(top = 4.dp))
    if (v.mine) Txt(TRY_ONCE, Ty.Body, p.grey, Modifier.padding(top = 4.dp))
    Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
      PillButton(if (n > 0) "看改了什么" else "看试的经过", { AppState.go(Route.Adapt(c.id)) }, Modifier.weight(1f), PillKind.Secondary)
      LinkButton("知道了", { engine.trialRead(c) })
    }
  }
}

/** 能复制的短报告 */
@Composable
internal fun TrialReport(v: TrialView) = Column {
  SectionLabel("自己试的报告") { LinkButton("复制", { AppState.host.copy(v.report) }, icon = Ic.Copy, pad = 0.dp) }
  AppCard(Modifier.padding(top = 4.dp)) { Txt(v.report, Ty.Small) }
  Txt("里面有机型、系统版本、停在哪和组件的名字，不会自动发出去。", Ty.Small, LocalPal.current.grey, Modifier.padding(horizontal = Dim.Edge).padding(top = 8.dp))
}

// ---------------- App 自己改的地方 ----------------

/** 一次读出来的：试的情况、现在不能试的原因、开机前就定好的改动和用户关掉的 */
private class AdaptFacts(val v: TrialView?, val cannot: String?, val fixes: List<RomFix>, val off: Set<String>, val btOff: Boolean)

@Composable
internal fun AdaptScreen(c: VmConfig) {
  AppState.tick  // 开关拨了、试的进度变了
  val f = rememberOff<AdaptFacts?>(null, c.id, AppState.tick) { AdaptFacts(engine.trialView(c), engine.trialCannot(c), engine.romFixes(c), engine.romFixesOff(c), engine.btOff(c)) }
  var all by remember(c.id) { mutableStateOf(false) }
  AppPage(header = { BackHeader("App 自己改的地方", badge = "Beta", who = c.name) }) {
    val v = f?.v
    if (f == null) return@AppPage
    if (v == null) {
      item("none") { Callout("只有导入的厂商系统才用得上", Tone.Neutral, Ic.Info, CalloutStyle.Box, modifier = Modifier.padding(top = 4.dp)) }
      return@AppPage
    }
    item("run") { AdaptRun(c, v, f.cannot) }
    val hint = v.rows.filter { it.state == RomAdapt.State.HINT }
    val (auto, did) = (v.rows - hint.toSet()).partition { it.auto }
    if (auto.isNotEmpty()) item("auto") { AdaptRows(c, "反复崩，自动停的", auto) }
    if (did.isNotEmpty()) item("did") { AdaptRows(c, "试出来的", did) }
    if (hint.isNotEmpty()) item("hint") { AdaptRows(c, "建议", hint) }
    if (v.rows.isNotEmpty()) item("note") {
      Txt("开关下次开机生效。改动只写在开机用的清单里，系统和你的数据都不动，关掉就回到原样。你关掉的，App 不会再自己打开。" +
        (if (v.rows.any { it.id.startsWith("app ") }) "停用整个程序的不一样：记在虚拟机里，只对当前用户，它的数据留着；放回以后，常驻的程序下次开机才起来。" else ""), Ty.Small, LocalPal.current.grey, Modifier.padding(horizontal = Dim.Edge).padding(top = 10.dp))
    }
    if (f.btOff) item("bt") {
      Txt("虚拟机没有蓝牙芯片：系统里看得到蓝牙，状态一直是关，开关打不开是有意的。", Ty.Small, LocalPal.current.grey, Modifier.padding(horizontal = Dim.Edge).padding(top = 10.dp))
    }
    if (f.fixes.isNotEmpty()) item("fixes") { AdaptFixes(c, f.fixes, f.off, all) { all = !all } }
    if (v.report.isNotEmpty()) item("report") { TrialReport(v) }
  }
}

@Composable
private fun AdaptRun(c: VmConfig, v: TrialView, cannot: String?) {
  val p = LocalPal.current
  AppCard(Modifier.padding(top = 4.dp)) {
    Txt(runWord(v.state), Ty.Section)
    Txt(
      when (v.state) {
        Run.NONE -> "App 可以自己开机试几次：哪个组件反复崩，就先不启动它，再开一次比一比。大约 15 分钟，手机会热，屏幕要亮着。只在还没用过的虚拟手机上自动试。"
        Run.RUNNING -> v.progress
        else -> v.say()
      }, Ty.Body, p.grey, Modifier.padding(top = 4.dp),
    )
    if (v.state == Run.RUNNING) PillButton("看进度", { AppState.reset(Route.Detail(c.id)) }, Modifier.fillMaxWidth().padding(top = 16.dp), PillKind.Secondary)
    else if (cannot == null) PillButton(if (v.state == Run.NONE) "让它自己试" else "再试一轮", { startTrial(c) }, Modifier.fillMaxWidth().padding(top = 16.dp), PillKind.Secondary)
    else Txt("现在不能自动试：" + cannot.trimEnd('。') + "。", Ty.Small, p.grey, Modifier.padding(top = 10.dp))
  }
}

@Composable
private fun AdaptRows(c: VmConfig, title: String, rows: List<VmEngine.AdaptRow>) = Column {
  SectionTitle(title, "${rows.size} 处")
  ListGroup {
    rows.forEachIndexed { i, r ->
      ToggleRow(
        r.title, (if (r.why.isEmpty()) "" else r.why.trimEnd('。') + "。\n") + r.effect, r.on, { flip(c, r.id, it) },
        enabled = r.state != RomAdapt.State.TRYING, divider = i < rows.lastIndex,
      )
    }
  }
}

private fun flip(c: VmConfig, id: String, on: Boolean) {
  engine.adaptSwitch(c, id, on)?.let { AppState.host.toast(it) }
  AppState.refresh()
}

/** 开机前就定好的：从这个包里看出来的能单独关；写死的各有各的开关，点开才列 */
@Composable
private fun AdaptFixes(c: VmConfig, l: List<RomFix>, off: Set<String>, all: Boolean, flipAll: () -> Unit) {
  val (mine, rest) = l.partition { it.canTurnOff() }
  Column {
    SectionTitle("开机前就定好的", "${l.size} 处")
    ListGroup {
      mine.forEach { x -> ToggleRow(x.what, x.why.trimEnd('。') + "。\n" + (if (x.id() in off) "你关掉了" else "照文件看出来的，没有单独验过"), x.id() !in off, { flip(c, x.id(), it) }) }
      FixList(rest, all, if (mine.isEmpty()) "一共" else "别的", flipAll)
    }
  }
}

/** 一行「一共几处」，点开列出每处做了什么、来由。放在 ListGroup 里。ROM 检查的「看细节」也用它 */
@Composable
internal fun FixList(l: List<RomFix>, on: Boolean, head: String = "一共", flip: () -> Unit) {
  ListRow(
    "$head ${l.size} 处", "做了什么、为什么", divider = on, onClick = flip,
    trailing = { AppIcon(if (on) Ic.Up else Ic.Down, if (on) "收起" else "展开", LocalPal.current.grey, 20.dp) },
  )
  if (on) l.forEachIndexed { i, x -> ListRow(x.what, x.from.label + "。" + x.why, divider = i < l.lastIndex) }
}
