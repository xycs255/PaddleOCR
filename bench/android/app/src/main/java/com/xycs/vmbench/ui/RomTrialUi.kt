package com.xycs.vmbench

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.xycs.vmbench.VmEngine.TrialView
import com.xycs.vmbench.rom.RomAdapt
import com.xycs.vmbench.rom.RomAdapt.Run
import com.xycs.vmbench.rom.RomFix

// 「自动尝试」（引擎里的 trial*、adapt*，规矩在 rom/RomTrial）：第一次开导入的厂商系统时问一次；试的时候详情页换成进度；
// 试完在这台的页面上说一句，改动和开关在「厂商系统适配」。没成给一份能复制的短报告（中文，给我们看的）。

/** 用户同意了、可是要先重开 App 的那台：重开以后接着开始试 */
private const val TRIAL_NEXT = "trialNext"

/** 没成、没试完的页面上，「开机」按钮旁边的一句 */
internal val TRY_ONCE: String get() = Words.get(R.string.system_try_once)

/** 问一次。先不开机 = 下次点开机再问 */
internal fun askTrial(c: VmConfig) {
  AppState.dialog = DialogSpec(
    Words.get(R.string.system_try_ask), Words.get(R.string.system_try_sub), Words.get(R.string.system_try_yes), cancel = Words.get(R.string.base_cancel), onConfirm = { startTrial(c) },
    extra = Words.get(R.string.system_try_no), onExtra = {
      engine.trialNo(c)
      startVm(c)
    },
  )
}

private fun cannotTry(why: String) = AppState.alert(Words.get(R.string.system_try_cannot), whyNoTry(why))

/** 现在不能试的原因 */
private fun whyNoTry(why: String): String = when {
  "只有导入的厂商系统" in why -> Words.get(R.string.system_try_only_maker)
  "已经在用了" in why -> Words.get(R.string.system_try_used)
  why.startsWith("电量低于") -> Words.get(R.string.system_try_battery)
  why.startsWith("手机有点热") -> Words.get(R.string.system_try_hot)
  why.startsWith("手机空间不够：试的时候") -> Words.get(R.string.system_try_space)
  why.startsWith("手机存不进去") -> Words.get(R.string.system_no_space_short)
  else -> sayWhy(why)
}

/** 开始试（用户点了才调） */
internal fun startTrial(c: VmConfig) {
  val why = engine.trialCannot(c)
  if (why != null) return cannotTry(why)
  if (engine.needsRelaunch(c) || engine.gfxModeStale()) {
    if (relaunchBlocked()) return
    AppState.confirm(Words.get(R.string.system_reopen_ask), listOf(Words.get(R.string.system_reopen_sub), relaunchNote()).filter { it.isNotEmpty() }.joinToString("\n"), Words.get(R.string.system_reopen_try)) {
      store.prefs().edit().putString(TRIAL_NEXT, c.id).commit()  // 重开 App 会马上结束进程，要等它写完
      AppState.host.relaunch(c.id)
    }
    return
  }
  AppState.autoEnterOnce = null
  engine.trialStart(c)?.let { return cannotTry(it) }
  AppState.host.requestNotifications()
  AppState.reset(Route.Detail(c.id))
}

/** App 刚打开就要开的那台（重开 App 以后、打开时自动开机）：答应过试的接着试，没问过的先问 */
internal fun startOnOpen(c: VmConfig) {
  val next = store.prefs().getString(TRIAL_NEXT, null)
  if (next != null) store.prefs().edit().remove(TRIAL_NEXT).apply()
  if (next == c.id) engine.trialStart(c)?.let { cannotTry(it) }
  else if (engine.trialAsk(c)) askTrial(c)
  else if (engine.quickAsk(c)) askQuick(c)
  else engine.start(c)
}

/** 另一台开着，而这台还没问过要不要自己试：先关那台，回来再问，不能直接换过来开 */
internal fun closeForTrial(other: VmConfig, c: VmConfig) =
  AppState.confirm(Words.get(R.string.system_close_ask, other.name), Words.get(R.string.system_close_sub, c.name), Words.get(R.string.system_close_yes)) { engine.shutdown() }

/** 停下（先确认）：虚拟机一起关 */
internal fun stopTrial() {
  AppState.dialog = DialogSpec(Words.get(R.string.system_try_stop_ask), Words.get(R.string.system_try_stop_sub), Words.get(R.string.system_try_stop), danger = true, cancel = Words.get(R.string.system_try_keep), onConfirm = {
    engine.active()?.let { engine.trialStop(it) }
  })
}

// ---------------- 正在试：详情页的样子 ----------------

private data class TryNow(val name: String, val count: String, val used: String, val last: String, val doing: String, val step: Int, val say: Int)

private val DIGITS = Regex("\\d+")

/** 只读内存里的东西。刚好结束的那一下是 null，外面马上换页 */
private fun tryNow(c: VmConfig): TryNow? {
  val e = engine
  val l = e.trialLine(c) ?: return null
  val up = e.isRunning(c)
  val n = DIGITS.findAll(l[0]).map { it.value }.toList()
  return TryNow(
    c.name, if (n.size >= 2) n[0] + " / " + n[1] else "", n.getOrElse(2) { "0" }, l[1], l[2], if (up) bootStep6(e.stage) else 0,
    if (!up) R.string.system_try_between else if (e.booted()) R.string.system_try_watch else R.string.phone_booting,
  )
}

/** 「先不启动「X」（包名）」「属性 a 改成 b」→「停用 X」「a = b」；引擎说的别的几句各有各的 */
private fun tryDoing(s: String): String = when {
  s.startsWith("到桌面了") -> Words.get(R.string.system_try_watch)
  s.startsWith("先原样") -> Words.get(R.string.system_try_plain)
  s.startsWith("和上次一样") -> Words.get(R.string.system_try_same)
  else -> s.removePrefix("先").split('、').joinToString("\n", transform = ::actTitle)
}

private val STOP_ACT = Regex("(?:不启动|停用)「(.+)」(?:整个程序)?（(.+)）")
private val PROP_ACT = Regex("属性 (\\S+) 改成 (.*)")
private val CLEAR_ACT = Regex("清空属性 (\\S+)")

/** 一条改动的名字 */
private fun actTitle(t: String): String =
  STOP_ACT.matchEntire(t)?.let { Words.get(R.string.system_act_stop, it.groupValues[1]) } ?: PROP_ACT.matchEntire(t)?.let { it.groupValues[1] + " = " + it.groupValues[2] }
    ?: CLEAR_ACT.matchEntire(t)?.let { Words.get(R.string.system_act_clear, it.groupValues[1]) } ?: if (Words.zh()) t else Words.get(R.string.system_act_other)

private fun tryLast(s: String): String = when {
  s.startsWith("到了桌面") -> Words.get(if ("变差了" in s) R.string.system_try_worse else R.string.system_try_desk)
  s.startsWith("停在「") -> Words.get(R.string.system_try_at, stepName(s.substringAfter('「').substringBefore('」')))
  s.startsWith("被手机关掉") -> Words.get(R.string.system_try_killed)
  else -> if (Words.zh()) s.trimEnd('。') else Words.get(R.string.system_try_not)
}

/** 开机停在哪一步（引擎给的是中文名） */
private fun stepName(s: String): String = if (Words.zh()) s else VmEngine.STAGES.indexOfFirst { it[1] == s }.let { if (it < 0) Words.get(R.string.system_try_boot) else Words.get(R.string.system_try_step, bootStep6(it).coerceAtMost(5) + 1) }

@Composable
internal fun DetailTrying(c: VmConfig, fact: State<VmFact>) {
  val now by remember(c.id) {
    derivedStateOf {
      AppState.tick
      tryNow(c)
    }
  }
  SubPage(c.name, head = false) {
    val t = now ?: return@SubPage
    item("head") { TryTop(c, t, fact) }
    item("about") { TryAbout(t) }
    item("do") {
      Column(Modifier.padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Two(bigText(), { m -> GlassButton(stringResource(R.string.system_see_log), { AppState.go(Route.Log(c.id)) }, m) }, { m -> GlassButton(stringResource(R.string.system_try_stop), ::stopTrial, m) })
        NoteText(stringResource(R.string.system_try_note), center = true)
      }
    }
  }
}

@Composable
private fun TryTop(c: VmConfig, t: TryNow, fact: State<VmFact>) {
  val p = LocalPal.current
  val desc = stringResource(R.string.system_try_picture, t.name)
  Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp).padding(top = 6.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(22.dp)) {
    PhonePicture(PhoneFace.Booting, 104.dp, Modifier.sharedPhone(c.id, 104.dp, PhoneFace.Booting, null, t.step).semantics { contentDescription = desc }, step = t.step, wall = wallOf(c.id))
    Column(Modifier.weight(1f)) {
      if (fact.value.system.isNotEmpty()) Txt(sysName(fact.value.system), Ty.Value, p.grey)
      Txt(stringResource(R.string.phone_trying), Ty.PhoneName, modifier = Modifier.semantics { heading(); liveRegion = LiveRegionMode.Polite })
      Txt(t.name, Ty.Value, modifier = Modifier.sharedName(c.id, t.name, Ty.Value))
    }
  }
}

@Composable
private fun TryAbout(t: TryNow) = GlassGroup {
  GlassRow(stringResource(R.string.system_try_count), value = t.count)
  GlassRow(stringResource(R.string.system_try_time), value = stringResource(R.string.system_try_min, t.used))
  GlassRow(stringResource(R.string.system_try_state), value = stringResource(t.say))
  if (t.last.isNotEmpty()) GlassRow(stringResource(R.string.system_try_last), sub = tryLast(t.last))
  GlassRow(stringResource(R.string.system_try_this), sub = tryDoing(t.doing))
}

// ---------------- 试完了 ----------------

private fun runWord(r: Run): Int = when (r) {
  Run.NONE -> R.string.system_run_none
  Run.RUNNING -> R.string.phone_trying
  Run.GOOD -> R.string.system_run_good
  Run.USABLE -> R.string.system_run_usable
  Run.FAILED -> R.string.system_run_failed
  Run.PAUSED -> R.string.system_run_paused
}

private fun TrialView.used() = rows.count { it.on }

private val PROBLEMS = Regex("能用，还有 (\\d+) 处问题.*", RegexOption.DOT_MATCHES_ALL)

/** 结果下面的一句；没有要说的是 null */
private fun TrialView.say(): String? = when {
  "停在「" in result -> Words.get(R.string.system_try_at, stepName(result.substringAfter("停在「").substringBefore('」')))
  "次机，停下了" in result -> Words.get(R.string.system_try_max)
  "不再开" in result || "时间到了" in result -> Words.get(R.string.system_try_late)
  "没有好处" in result -> Words.get(R.string.system_try_undone)
  "虚拟机自己停了" in result -> Words.get(R.string.phone_crashed)
  "被手机关掉" in result -> Words.get(R.string.system_try_killed_many)
  else -> PROBLEMS.matchEntire(result)?.let { Words.get(R.string.system_try_problems, it.groupValues[1]) }
}

private fun TrialView.hints() = rows.count { it.state == RomAdapt.State.HINT }

/** 「厂商系统适配」那一行后面的字 */
internal fun adaptValue(v: TrialView): String {
  val n = v.used()
  val h = v.hints()
  val a = if (n > 0) Words.count(R.plurals.system_n_changes, n, n) else null
  val b = if (h > 0) Words.count(R.plurals.system_n_hints, h, h) else null
  return when {
    a != null && b != null -> Words.get(R.string.base_dot, a, b)
    a != null || b != null -> a ?: b!!
    v.state == Run.PAUSED -> Words.get(R.string.system_run_paused)
    v.fixes > 0 -> Words.count(R.plurals.system_n_changes, v.fixes, v.fixes)
    else -> Words.get(R.string.system_nothing)
  }
}

/** 这台自己试的情况；不是厂商系统、还没读出来是 null */
@Composable
internal fun rememberTrial(c: VmConfig): TrialView? = rememberOff<TrialView?>(null, c.id, AppState.tick) { engine.trialView(c) }

/** 刚试完：在这台的页面上说一句，点「知道了」就收起来，以后从「厂商系统适配」进 */
@Composable
internal fun TrialDoneCard(c: VmConfig, modifier: Modifier = Modifier) {
  val v = rememberTrial(c) ?: return
  if (v.told || v.state == Run.NONE || v.state == Run.RUNNING) return
  val n = v.used()
  GlassCard(modifier, gap = 12.dp) {
    Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
      Txt(stringResource(runWord(v.state)), Ty.Card)
      v.say()?.let { Txt(it, Ty.Value, LocalPal.current.grey) }
      Txt(if (n > 0) plural(R.plurals.system_n_changes, n) else stringResource(R.string.system_nothing), Ty.Value, LocalPal.current.grey)
      if (v.mine) Txt(TRY_ONCE, Ty.Sub, LocalPal.current.grey, Modifier.padding(top = 4.dp))
    }
    Two(bigText(), { m -> SmallButton(stringResource(R.string.base_got_it), { engine.trialRead(c) }, m) }, { m -> SmallButton(stringResource(R.string.system_see), { AppState.go(Route.Adapt(c.id)) }, m, main = true) })
  }
}

/** 能复制的短报告 */
@Composable
internal fun TrialReport(v: TrialView) = Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
  GlassGroup { GlassRow(stringResource(R.string.system_try_report), onClick = { AppState.host.copy(v.report) }, end = { AppIcon(Ic.Copy, null, LocalPal.current.grey, 20.dp) }) }
  NoteText(stringResource(R.string.system_try_report_note))
}

// ---------------- 厂商系统适配 ----------------

/** 一次读出来的：试的情况、现在不能试的原因、开机前就定好的改动和用户关掉的 */
private class AdaptFacts(val v: TrialView?, val cannot: String?, val fixes: List<RomFix>, val off: Set<String>, val btOff: Boolean)

@Composable
internal fun AdaptScreen(c: VmConfig) {
  AppState.tick  // 开关拨了、试的进度变了
  val f = rememberOff<AdaptFacts?>(null, c.id, AppState.tick) { AdaptFacts(engine.trialView(c), engine.trialCannot(c), engine.romFixes(c), engine.romFixesOff(c), engine.btOff(c)) }
  var all by remember(c.id) { mutableStateOf(false) }
  SubPage(stringResource(R.string.system_adapt), stringResource(R.string.base_after_restart), who = c.name) {
    val v = f?.v
    if (f == null) return@SubPage
    if (v == null) {
      item("none") { EmptyState(Ic.Layers, stringResource(R.string.system_try_only_maker)) }
      return@SubPage
    }
    item("run") { AdaptRun(c, v, f.cannot) }
    val hint = v.rows.filter { it.state == RomAdapt.State.HINT }
    val (auto, did) = (v.rows - hint.toSet()).partition { it.auto }
    for ((k, id, l) in listOf(Triple("auto", R.string.system_ad_auto, auto), Triple("did", R.string.system_ad_did, did), Triple("hint", R.string.system_ad_hint, hint))) if (l.isNotEmpty()) {
      item("$k-label") { GroupLabel(stringResource(id), right = plural(R.plurals.system_n_items, l.size)) }
      item(k) { GlassGroup { for (r in l) SwitchRow(actTitle(r.title), r.on, { flip(c, r.id, it) }, sub = listOfNotNull(pkgOf(r), effect(r)).joinToString("\n"), enabled = r.state != RomAdapt.State.TRYING) } }
    }
    if (f.fixes.isNotEmpty()) {
      item("fixes-label") { GroupLabel(stringResource(R.string.system_fixes), right = plural(R.plurals.system_n_items, f.fixes.size)) }
      item("fixes") { AdaptFixes(c, f.fixes, f.off, all) { all = !all } }
    }
    if (f.btOff) item("bt") { NoteText(stringResource(R.string.system_no_bt)) }
    if (v.report.isNotEmpty()) item("report") { TrialReport(v) }
  }
}

/** 停掉的是哪个包 */
private fun pkgOf(r: VmEngine.AdaptRow): String? = r.id.split(' ').let { if (it[0] == "prop") null else it.getOrNull(1) }

private fun effect(r: VmEngine.AdaptRow): String = Words.get(
  when (r.state) {
    RomAdapt.State.TRYING -> R.string.system_ef_trying
    RomAdapt.State.NO -> R.string.system_ef_undone
    RomAdapt.State.OFF -> R.string.base_off
    RomAdapt.State.HINT -> R.string.system_ef_hint
    else -> if (r.effect.startsWith("有效")) R.string.system_ef_works else if (r.effect.startsWith("暂时有效")) R.string.system_ef_once else R.string.system_ef_wait
  },
)

@Composable
private fun AdaptRun(c: VmConfig, v: TrialView, cannot: String?) {
  val running = v.state == Run.RUNNING
  GlassCard(gap = 14.dp) {
    val sub = if (running) DIGITS.findAll(v.progress).map { it.value }.toList().let { if (it.size >= 3) stringResource(R.string.system_try_progress, it[0], it[1], it[2]) else null } else if (v.state == Run.NONE) stringResource(R.string.system_try_about) else v.say()
    CardHead(stringResource(runWord(v.state)), sub, Tile(Ic.Flask, TileColor.Purple))
    if (running) GlassButton(stringResource(R.string.phone_progress), { AppState.reset(Route.Detail(c.id)) }, Modifier.fillMaxWidth())
    else if (cannot == null) GlassButton(stringResource(if (v.state == Run.NONE) R.string.system_try_yes else R.string.system_try_again), { startTrial(c) }, Modifier.fillMaxWidth())
    else Txt(whyNoTry(cannot), Ty.Sub, LocalPal.current.grey)
  }
}

private fun flip(c: VmConfig, id: String, on: Boolean) {
  engine.adaptSwitch(c, id, on)?.let {
    AppState.host.toast(Words.get(if ("不能停" in it) R.string.system_ad_keep else if ("存不进去" in it) R.string.system_no_space_short else R.string.system_err))
  }
  AppState.refresh()
}

/** 开机前就定好的：从这个包里看出来的能单独关；写死的各有各的开关，点开才列 */
@Composable
private fun AdaptFixes(c: VmConfig, l: List<RomFix>, off: Set<String>, all: Boolean, flipAll: () -> Unit) {
  val (mine, rest) = l.partition { it.canTurnOff() }
  GlassGroup {
    for (x in mine) SwitchRow(x.key, x.id() !in off, { flip(c, x.id(), it) }, sub = fixSub(x))
    if (rest.isNotEmpty()) FixList(rest, all, stringResource(R.string.system_act_other), flipAll)
  }
}

private fun fixSub(x: RomFix): String = Words.get(
  when (x.kind) {
    RomFix.Kind.PROP -> if (x.value.isEmpty()) R.string.system_fix_clear else R.string.system_fix_prop
    RomFix.Kind.COMPONENT, RomFix.Kind.APP, RomFix.Kind.SERVICE -> R.string.system_fix_stop
    RomFix.Kind.FEATURE -> if (x.value == "1") R.string.system_fix_add else R.string.system_fix_off
    RomFix.Kind.FILE -> R.string.system_fix_file
    RomFix.Kind.MOUNT -> R.string.system_fix_mount
    else -> R.string.system_fix_add
  },
).let { if (x.kind == RomFix.Kind.PROP && x.value.isNotEmpty()) it + " " + x.value else it }

/** 一行「开机时的修改」和几处，点开列出每处。放在 [GlassGroup] 里。检查结果的「全部检查项」也用它 */
@Composable
internal fun FixList(l: List<RomFix>, on: Boolean, title: String = stringResource(R.string.system_fixes), flip: () -> Unit) {
  MoreRow(title, plural(R.plurals.system_n_items, l.size), on, onClick = flip)
  if (on) for (x in l) GlassRow(x.key, sub = fixSub(x))
}
