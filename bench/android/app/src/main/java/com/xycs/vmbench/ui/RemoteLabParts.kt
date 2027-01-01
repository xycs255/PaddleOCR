package com.xycs.vmbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.xycs.vmbench.lab.ActionSpec
import com.xycs.vmbench.lab.ParamSpec
import com.xycs.vmbench.labapp.LabControl
import com.xycs.vmbench.labapp.LabSettings
import com.xycs.vmbench.labapp.SessionInfo
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// 远程测试页的各个部分：会话卡、开启面板、检查结果、本机试跑、历史。页面骨架在 RemoteLabScreen.kt。

private fun timeOf(wallSec: Long, withDate: Boolean = false): String =
  SimpleDateFormat(if (withDate) "MM-dd HH:mm:ss" else "HH:mm:ss", Locale.US).format(Date(wallSec * 1000L))

private fun comma() = if (Words.zh()) "、" else ", "

/** 提示 / 出错：图标 + 一句话，读屏会念出来 */
@Composable
internal fun LabNote(text: String, ok: Boolean = false, modifier: Modifier = Modifier) =
  Row(modifier.fillMaxWidth().semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    AppIcon(if (ok) Ic.Check else Ic.Warn, null, LocalPal.current.grey, 18.dp, Modifier.padding(top = 1.dp))
    Txt(text, Ty.Value, modifier = Modifier.weight(1f))
  }

/** 会话卡：状态、剩余时间、当前动作、上次结束的原因、立即关闭 */
@Composable
internal fun LabSessionCard(info: SessionInfo, onStop: () -> Unit) {
  val p = LocalPal.current
  val live = info.phase != SessionInfo.Phase.OFF
  GlassCard(gap = 10.dp) {
    CardHead(stringResource(R.string.setting_remote), LabText.phase(info.phase), Tile(Ic.ExternalLink, if (live) TileColor.Blue else TileColor.Grey))
    if (live) {
      Txt(stringResource(R.string.setting_rl_warn), Ty.Value)
      if (info.durationMs > 0) {
        ProgressBar((info.remainingMs.toFloat() / info.durationMs.toFloat()).coerceIn(0f, 1f), desc = stringResource(R.string.setting_rl_left_bar))
        Txt(stringResource(R.string.setting_rl_left, LabLogic.remaining(info.remainingMs)) + " · " + pluralStringResource(R.plurals.setting_rl_ran, info.handled, info.handled), Ty.Small, p.grey)
      }
      Txt(
        (if (info.currentAction.isEmpty()) stringResource(R.string.setting_rl_idle) else stringResource(R.string.setting_rl_doing, info.currentAction)) +
          if (info.queued > 0) " · " + stringResource(R.string.setting_rl_queue, info.queued) else "", Ty.Small, p.grey,
      )
      Txt(stringResource(if (info.rampOk) R.string.setting_rl_tiers_ramp else R.string.setting_rl_tiers, info.tiers.joinToString(comma()) { LabText.tier(it) }), Ty.Small, p.grey)
      if (!info.engineLinked) LabNote(stringResource(R.string.setting_rl_no_engine))
    } else if (info.endReason.isNotEmpty()) Txt(LabText.endReason(info.endReason), Ty.Small, p.grey)
    if (info.lastError.isNotEmpty()) LabNote(LabText.reason(info.lastError))
    if (live) {
      val ending = info.phase == SessionInfo.Phase.ENDING
      GlassButton(stringResource(R.string.setting_rl_off_now), onStop, Modifier.fillMaxWidth(), busy = if (ending) stringResource(R.string.setting_rl_ending) else null)
    }
  }
}

/** 开启面板：时长和范围。每次打开都是默认选择（重型、root 只读、内存斜坡全部不勾），不继承上次，也不存盘 */
@Composable
internal fun LabStartPanel(ctl: LabControl, onClose: () -> Unit) {
  var choice by remember { mutableStateOf(LabLogic.initialChoice()) }
  var busy by remember { mutableStateOf(false) }
  var problems by remember { mutableStateOf<List<String>>(emptyList()) }
  val su = remember { LabUi.suPresent() }

  fun go() {
    val c = choice
    busy = true
    problems = emptyList()
    ctl.preflight { rep, err ->
      if (err != null || rep == null) {
        busy = false
        problems = listOf(LabText.reason(err ?: "timeout"))
      } else if (!rep.allOk()) {
        busy = false
        val bad = rep.checks.filter { !it.ok }
        problems = bad.map { Words.get(R.string.setting_rl_pair, LabText.check(it.name), LabText.reason(it.code)) }
        if (bad.any { it.code == "notif_off" }) AppState.host.requestNotifications()
      } else {
        ctl.start(c.minutes, c.tiers(), c.ramp) { _, e2 ->
          busy = false
          if (e2 != null) problems = listOf(LabText.reason(e2)) else onClose()
        }
      }
    }
  }

  Column(verticalArrangement = Arrangement.spacedBy(Dim.Gap)) {
    Seg(
      LabLogic.MINUTES.map { stringResource(R.string.setting_rl_min, it) }, LabLogic.MINUTES.indexOf(choice.minutes).coerceAtLeast(0), { choice = choice.copy(minutes = LabLogic.MINUTES[it]) },
      enabled = !busy, label = stringResource(R.string.setting_rl_time),
    )
    GlassGroup {
      SwitchRow(stringResource(R.string.setting_rl_t0), true, {}, sub = stringResource(R.string.setting_rl_t0_sub), enabled = false)
      SwitchRow(stringResource(R.string.setting_rl_t1), choice.t1, { choice = choice.copy(t1 = it) }, sub = stringResource(R.string.setting_rl_t1_sub), enabled = !busy)
      SwitchRow(stringResource(R.string.setting_rl_t2), choice.t2, { choice = choice.withT2(it) }, sub = stringResource(R.string.setting_rl_t2_sub), enabled = !busy)
      if (choice.t2) SwitchRow(stringResource(R.string.setting_rl_ramp), choice.ramp, { choice = choice.withRamp(it) }, sub = stringResource(R.string.setting_rl_ramp_sub), enabled = !busy)
      // 没找到 su 也能勾：有的 root 管理器授权以后才看得见，用不了会说原因
      SwitchRow(stringResource(R.string.setting_rl_tr), choice.tr, { choice = choice.copy(tr = it) }, sub = stringResource(if (su) R.string.setting_rl_tr_sub else R.string.setting_rl_tr_none), enabled = !busy)
    }
    if (choice.tr) LabNote(stringResource(R.string.setting_rl_tr_warn), modifier = Modifier.padding(horizontal = 16.dp))
    for (t in problems) LabNote(t, modifier = Modifier.padding(horizontal = 16.dp))
    Two(
      bigText(), { GlassButton(stringResource(R.string.base_cancel), onClose, it, enabled = !busy) },
      { MainButton(stringResource(R.string.setting_rl_open_btn), { go() }, it, busy = if (busy) stringResource(R.string.setting_rl_checking) else null) },
    )
    NoteText(pluralStringResource(R.plurals.setting_rl_open_note, choice.minutes, choice.minutes), center = true)
  }
}

/** 检查结果列表（测试连接和开启前检查共用） */
@Composable
internal fun LabReportList(r: LabControl.TestReport) = Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
  for (c in r.checks) LabNote(stringResource(R.string.setting_rl_pair, LabText.check(c.name), if (c.ok) stringResource(R.string.setting_rl_pass) else LabText.reason(c.code)), c.ok)
}

/** 本机试跑：点一条白名单动作，经和远程命令同一条执行路径跑一遍，结果留在下面。root 只读的只能在远程会话里跑，不列 */
@Composable
internal fun LabLocalSection(rows: List<LabLocalRow>, settings: LabSettings, onRun: (ActionSpec) -> Unit, onCancel: (String) -> Unit) {
  var more by remember { mutableStateOf(false) }
  Column(verticalArrangement = Arrangement.spacedBy(Dim.Gap)) {
    GroupLabel(stringResource(R.string.setting_rl_local))
    GlassGroup {
      for ((n, name) in listOf("lab.ping" to R.string.setting_rl_ping, "device.facts" to R.string.setting_rl_facts, "engine.status" to R.string.setting_rl_engine)) {
        val spec = com.xycs.vmbench.lab.ActionRegistry.get(n) ?: continue
        GlassRow(stringResource(name), onClick = { onRun(spec) })
      }
      GlassRow(stringResource(if (more) R.string.setting_rl_less else R.string.setting_rl_more), onClick = { more = !more }, arrow = false)
    }
    if (more) for ((tier, specs) in LabLogic.localActions()) {
      GroupLabel(LabText.tier(tier))
      GlassGroup { for (s in specs) GlassRow(s.name, sub = LabText.actionDesc(s.name), onClick = { onRun(s) }) }
    }
    if (rows.isNotEmpty()) {
      GroupLabel(stringResource(R.string.setting_rl_results))
      for (r in rows.take(8)) LabLocalCard(r, settings, onCancel)
    }
  }
}

@Composable
private fun LabLocalCard(r: LabLocalRow, settings: LabSettings, onCancel: (String) -> Unit) {
  val p = LocalPal.current
  val done = r.state == "done"
  val running = r.state == "running"
  GlassCard(gap = 8.dp) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
      CodeText(r.action, 15, p.ink, Modifier.weight(1f), weight = FontWeight.SemiBold)
      Txt(LabText.state(r.state), Ty.Small, p.grey)
    }
    Txt(timeOf(r.startedWall) + if (!running) " · " + LabLogic.duration(r.ms) else "", Ty.Small, p.grey)
    if (!done && !running && r.code.isNotEmpty()) LabNote(LabText.blocked(r.code).ifEmpty { r.code })
    val ml = LabLogic.metricsLine(r.metrics)
    if (ml.isNotEmpty()) CodeText(ml, 12, p.grey)
    val txt = r.previewText ?: r.rawText
    if (!txt.isNullOrEmpty()) {
      RawBox(txt.take(700) + if (txt.length > 700) "\n" + stringResource(R.string.setting_rl_cut, txt.length) else "")
      if (r.redactions > 0) Txt(stringResource(R.string.setting_rl_pair, pluralStringResource(R.plurals.setting_rl_redact, r.redactions, r.redactions), r.redactKinds.joinToString(comma())), Ty.Small, p.grey)
      if (r.textGatedOff && !settings.textReturn) LabNote(stringResource(R.string.setting_rl_gated))
    }
    if (running || !txt.isNullOrEmpty()) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      if (!txt.isNullOrEmpty()) SmallButton(stringResource(R.string.setting_t_copy), { AppState.host.copy(txt) })
      if (running) SmallButton(stringResource(R.string.base_cancel), { onCancel(r.id) })
    }
  }
}

/** 历史：最近执行过的命令（只存动作名、状态、码、耗时和一行摘要，不存参数和令牌） */
@Composable
internal fun LabHistorySection(rows: List<LabControl.HistoryRow>?, onClear: () -> Unit) = Column(verticalArrangement = Arrangement.spacedBy(Dim.Gap)) {
  GroupLabel(stringResource(R.string.setting_rl_hist))
  GlassGroup {
    if (rows.isNullOrEmpty()) GlassRow(stringResource(if (rows == null) R.string.setting_log_loading else R.string.setting_rl_hist_none))
    else for (r in rows) {
      val sub = LabText.state(r.state) + (if (r.code.isNotEmpty() && r.code != "ok") " · " + LabText.blocked(r.code) else "") + if (r.ms > 0) " · " + LabLogic.duration(r.ms) else ""
      GlassRow(r.action, sub = timeOf(r.wallSec, true) + " · " + sub, onClick = { AppState.alert(r.action, r.first.ifEmpty { Words.get(R.string.setting_rl_no_digest) }) })
    }
  }
  if (!rows.isNullOrEmpty()) GlassButton(stringResource(R.string.setting_rl_hist_clear), onClear, Modifier.fillMaxWidth(), red = true)
}

/** 参数的说明（本机试跑逐项问参数时用） */
internal fun labParamTitle(spec: ActionSpec, p: ParamSpec) = "${spec.name} · ${p.name}"
