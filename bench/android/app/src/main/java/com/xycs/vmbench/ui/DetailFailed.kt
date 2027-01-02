package com.xycs.vmbench

import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.xycs.vmbench.rom.RomAdapt
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first

// 开机失败（样稿 GFail）：为什么、停在第几步、再开一次（真会换方式时写清楚换什么）、可能原因、停用模块再开、恢复快照、日志、失败记录。
// 开完机以后才停的（意外停止）也是这一页。

private data class FailedCause(val tile: Tile, val title: String, val body: String?)

/** 要读文件、问系统才知道的，后台一次读好。tried = 这次没成是自动尝试的最后结果；不是是 null */
private data class FailFacts(
  val hist: List<FailInfo>, val stage: Int?, val reason: String?, val tried: VmEngine.TrialView?, val way: String?, val change: Boolean, val first: String?,
  val causes: List<FailedCause>, val snaps: Int, val lost: Boolean,
)

private fun loadFail(c: VmConfig): FailFacts {
  val e = engine
  val hist = failedHistory(c)
  val stage = lastFailStage(c)
  val m = e.recovery(c)
  // 引擎报的原因；App 重开过以后引擎不记得了，看这台自己存的那份
  val reason = if (e.current?.id == c.id && e.level == VmEngine.ERR) failReason(e.status).takeIf { !it.startsWith("停在") }
  else m?.takeIf { it.state != BootDoctor.Memory.WORKS && it.state != BootDoctor.Memory.TRYING && it.time >= c.lastRun }?.text
  val way = e.recoveryWay(c)
  val gpu = e.gpuFailure(c)?.takeIf { c.gpuPass() && it.time >= c.lastRun }
  // 直通还在，只是驱动换成 Turnip；手机换过驱动的下次还会试，不说
  val own = e.gpuAdrenoFailure(c)?.takeIf { gpu == null && c.gpuAdreno() && it.time >= c.lastRun && e.gpuAdrenoWhy(c) != null }
  val causes = ArrayList<FailedCause>()
  fun add(icon: ImageVector, color: Color, title: Int, body: String) = causes.add(FailedCause(Tile(icon, color), Words.get(title), body))
  val mem = store.memGiven(c)  // 失败那次给的：「自动」现在会给多少可能已经变了
  // 这次是 GPU 直通没成：最要紧的一条，放最前面
  if (gpu != null) add(Ic.Chip, TileColor.Purple, R.string.phone_fail_gpu, Words.get(R.string.phone_fail_gpu_sub))
  if (own != null) add(Ic.Chip, TileColor.Purple, R.string.system_gpu_own_failed, Words.get(R.string.phone_fail_own_sub))
  if (c.selinux == SelinuxMode.STRICT) e.selinuxRecord(c)?.let { if (it.time >= c.lastRun) add(Ic.ShieldCheck, TileColor.Blue, R.string.phone_fail_sel, Words.get(R.string.phone_fail_sel_sub)) }
  e.guardNote()?.let { if (it.vm == c.id && it.time >= c.lastRun) add(Ic.Bolt, TileColor.Indigo, R.string.phone_fail_guard, Words.get(R.string.phone_fail_guard_sub)) }
  if (c.isGsi() && store.needsStock(c.system) && mem < 4096) add(Ic.MemoryBars, TileColor.Grey, R.string.phone_fail_mem, Words.get(R.string.phone_fail_mem_sub, VmStore.memText(mem)))
  val avail = store.availRamMb()
  if (avail in 1L until mem) add(Ic.MemoryBars, TileColor.Grey, R.string.phone_fail_ram, Words.get(R.string.phone_fail_ram_sub, VmStore.memText(mem), VmStore.memText(avail / 512 * 512)))
  if (e.runMode() == 1 && phantomLimitOff() == false) add(Ic.ShieldCheck, TileColor.Teal, R.string.phone_fail_limit, Words.get(R.string.phone_fail_limit_sub))
  return FailFacts(
    // 只有下次真的和刚才那次不一样才写「更换方式」：上次停掉后定了换一样，或者直通、本机驱动刚刚没成
    hist, stage, reason, e.trialView(c)?.takeIf { it.state == RomAdapt.Run.FAILED && it.result == reason }, way, way != null && (m?.state == BootDoctor.Memory.NEXT || gpu != null || own != null), m?.log, causes, SnapshotStore.list(c).size, TeeKeys.lost(c.dir),
  )
}

@Composable
fun DetailFailed(c: VmConfig, fact: State<VmFact>) {
  // 失败日志是没开成以后才落盘的，存好了引擎会再说一声（tick）；原因里的字跟着语言换
  val f = rememberOff<FailFacts?>(null, c.id, AppState.tick, snapRev, Words.zh()) { loadFail(c) }
  SubPage(c.name, who = c.name, actions = { DetailMore(c) }, head = false) {
    item("head") { FailedTop(c, f, fact) }
    if (f != null) {
      item("start") { FailedStart(c, f, fact) }
      if (f.tried != null) item("tried") { TrialReport(f.tried) }
      if (f.causes.isNotEmpty()) {
        item("cause-name") { GroupLabel(stringResource(R.string.phone_fail_cause)) }
        item("cause") { GlassGroup { f.causes.forEach { GlassRow(it.title, sub = it.body, tile = it.tile) } } }
      }
      item("rows-name") { GroupLabel(stringResource(R.string.phone_fail_more)) }
      item("rows") { FailedRows(c, f, fact) }
      item("logs") { FailedLogs(c, f) }
    }
  }
}

@Composable
private fun FailedTop(c: VmConfig, f: FailFacts?, fact: State<VmFact>) {
  AppState.tick
  val p = LocalPal.current
  val done = f?.stage != null && f.stage >= VmEngine.DONE
  val word = failWord(f?.stage)
  val at = if (c.lastRun > 0) relTime(c.lastRun) else null
  PhoneBeside(104.dp, true, { w -> PhoneThumb(c, w, VmPhase.Failed, allowLive = false, desc = stringResource(R.string.phone_fail_pic, word), onClick = null) }, null) {
    val sys = shortSystem(fact.value.system)
    Txt(if (sys.isEmpty()) at ?: "" else if (at == null) sys else stringResource(R.string.base_dot, sys, at), Ty.Value, p.grey)
    Txt(word, Ty.PhoneName, modifier = Modifier.padding(top = 2.dp, bottom = 4.dp).sharedName(c.id, c.name, Ty.PhoneName).semantics { heading() }, maxLines = 3)
    Txt(failSay(f?.reason), Step15)
    if (f?.stage != null) {
      val step = bootStep6(f.stage).coerceAtMost(5)
      val say = if (done) stringResource(R.string.phone_fail_late) else stringResource(R.string.phone_fail_at, step + 1, BOOT_STEPS[step])
      if (!done) FailedBar(step, say)
      Txt(say, Ty.Sub, p.grey, Modifier.padding(top = if (done) 6.dp else 0.dp))
    }
  }
}

/** 六段：走完的蓝，停下的那段是字的颜色，没到的灰 */
@Composable
private fun FailedBar(step: Int, desc: String) {
  val p = LocalPal.current
  Row(Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 10.dp).clearAndSetSemantics { contentDescription = desc }, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
    repeat(6) { i -> Box(Modifier.weight(1f).height(6.dp).clip(RoundedCornerShape(3.dp)).background(if (i < step) p.accent else if (i == step) p.ink else p.track)) }
  }
}

/** 主按钮；会换方式时给一条「按原方式重试」的路 */
@Composable
private fun FailedStart(c: VmConfig, f: FailFacts, fact: State<VmFact>) {
  AppState.tick
  val other = otherRunning(c)
  val why = if (other == null) fact.value.why else null
  val wide = Modifier.fillMaxWidth()
  val safe = f.way == BootDoctor.Remedy.SAFE.title
  Column(verticalArrangement = Arrangement.spacedBy(Dim.Gap)) {
    JobCard()
    if (other != null || waitingToStart(c)) SwitchHereButton(c.name, other?.name.orEmpty(), waitingToStart(c), wide) { startVm(c) }
    else MainButton(stringResource(if (!f.change) R.string.phone_fail_retry else if (safe) R.string.phone_fail_safe else R.string.phone_fail_way), { startVm(c) }, wide, enabled = why == null)
    // 有记着的换法时，原方式是另一条路
    if (f.way != null) GlassButton(stringResource(R.string.phone_fail_same), {
      engine.recoveryForget(c)
      startVm(c)
    }, wide, enabled = why == null && other == null)
    val note = when {
      why != null -> said(why)
      other != null -> stringResource(R.string.phone_one_only, other.name)
      f.way != null && !(f.change && safe) -> stringResource(R.string.phone_fail_way_sub, wayText(f.way))
      f.tried?.mine == true -> stringResource(R.string.phone_fail_trial)
      else -> null
    }
    if (note != null) NoteText(note, center = true)
    MemHintCard(c)
  }
}

@Composable
private fun FailedRows(c: VmConfig, f: FailFacts, fact: State<VmFact>) {
  AppState.tick
  val rooted = c.hasRoot()
  val why = fact.value.why
  GlassGroup {
    if (f.tried != null) GlassRow(
      stringResource(R.string.system_adapt), value = if (f.tried.rows.any { it.on || it.state == RomAdapt.State.HINT }) adaptValue(f.tried) else null, tile = Tile(Ic.Flask, TileColor.Teal),
      onClick = { AppState.go(Route.Adapt(c.id)) },
    )
    if (f.lost) GlassRow(stringResource(R.string.phone_fail_keys), tile = Tile(Ic.Key, TileColor.Blue), enabled = why == null, onClick = { askKeys(c) })
    if (rooted) GlassRow(stringResource(R.string.phone_fail_mods), tile = Tile(Ic.Puzzle, TileColor.Green), enabled = why == null, onClick = { safeBootVm(c) })
    if (f.snaps > 0) GlassRow(stringResource(R.string.phone_fail_restore), value = snapCountText(f.snaps), tile = Tile(Ic.History, TileColor.Indigo), onClick = { AppState.go(Route.Snapshots(c.id)) })
    GlassRow(stringResource(R.string.phone_settings), tile = Tile(Ic.Gear, TileColor.Grey), onClick = { AppState.go(Route.VmSettings(c.id)) })
  }
}

/** 手机的密钥库换过，这台的密钥打不开了 */
private fun askKeys(c: VmConfig) = AppState.confirm(Words.get(R.string.phone_fail_keys_ask), Words.get(R.string.phone_fail_keys_sub), Words.get(R.string.phone_fail_keys_go), danger = true) {
  if (!refuseModify(c)) engine.runJob("清除锁屏密码", true, { engine.teeRescue(c, { done, all -> engine.jobStep(done, all) }, Words.get(R.string.phone_fail_keys_snap)) }, { startVm(c) }, jobFailed(Words.get(R.string.phone_fail_keys)))
}

@Composable
private fun FailedLogs(c: VmConfig, f: FailFacts) {
  val busy = logBusy
  val n = f.hist.size
  GlassGroup {
    GlassRow(stringResource(R.string.phone_see_log), tile = Tile(Ic.Document, TileColor.Teal), onClick = { AppState.go(Route.Log(c.id)) })
    GlassRow(
      stringResource(R.string.phone_fail_share), value = if (busy) stringResource(R.string.phone_fail_sharing) else null, tile = Tile(Ic.SendOut, TileColor.Blue), enabled = !busy, onClick = { askShareLogs(c) },
    )
    if (f.reason != null) GlassRow(stringResource(R.string.phone_fail_detail), tile = Tile(Ic.Info, TileColor.Grey), onClick = {
      // 引擎写的原话，诊断用，不翻译
      AppState.dialog = DialogSpec(Words.get(R.string.phone_fail_detail), f.reason, Words.get(R.string.phone_fail_copy), cancel = Words.get(R.string.base_close), onConfirm = { AppState.host.copy(f.reason) })
    })
    if (n > 0) GlassRow(stringResource(R.string.phone_fail_hist), value = stringResource(R.string.phone_fail_times, n), tile = Tile(Ic.Warn, TileColor.Purple), onClick = { AppState.sheet = failSheet(c, f) })
  }
}

/** 以前没开成的：什么时候、停在哪一步，点开看那次的日志 */
private fun failSheet(c: VmConfig, f: FailFacts) = SheetSpec(Words.get(R.string.phone_fail_hist)) { close ->
  f.hist.forEach { x ->
    val at = if (x.stage >= VmEngine.DONE) stringResource(R.string.phone_fail_late) else bootStep6(x.stage).coerceAtMost(5).let { stringResource(R.string.phone_fail_at, it + 1, BOOT_STEPS[it]) }
    GlassRow(fmtDateTime(x.atMs), sub = if (x.file.name == f.first) stringResource(R.string.phone_fail_first, at) else at, value = VmStore.sizeText(x.bytes), onClick = {
      close()
      AppState.go(Route.LogFile(c.id, x.file.path))
    })
  }
}
