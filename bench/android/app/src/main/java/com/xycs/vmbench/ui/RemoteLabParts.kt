package com.xycs.vmbench

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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

/** 会话卡：状态、剩余时间、当前动作、上次结束的原因、立即关闭 */
@Composable
internal fun LabSessionCard(info: SessionInfo, onStop: () -> Unit) {
  val p = LocalPal.current
  val kind = when (info.phase) {
    SessionInfo.Phase.OFF -> PillKind2.Stopped
    SessionInfo.Phase.STARTING -> PillKind2.Booting
    SessionInfo.Phase.ON -> PillKind2.Running
    SessionInfo.Phase.ENDING -> PillKind2.ShuttingDown
  }
  val live = info.phase != SessionInfo.Phase.OFF
  AppCard(Modifier.padding(top = 4.dp)) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      T("远程测试", 17, p.text, FontWeight.Bold, modifier = Modifier.weight(1f))
      StatusPill(kind, LabText.phase(info.phase))
    }
    if (live) {
      Spacer(Modifier.height(10.dp))
      Callout(
        "远程测试开着：云端助手可以向这台手机发白名单里的测试命令。需要时点下面的「立即关闭」，或用通知栏里的按钮。",
        Tone.Danger, Ic.Warn, CalloutStyle.Strip,
      )
      if (info.durationMs > 0) {
        Spacer(Modifier.height(12.dp))
        val frac = (info.remainingMs.toFloat() / info.durationMs.toFloat()).coerceIn(0f, 1f)
        Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(p.track)) {
          Box(Modifier.fillMaxWidth(frac).fillMaxHeight().background(p.accent))
        }
        Spacer(Modifier.height(6.dp))
        Row {
          T("剩余 ${LabLogic.remaining(info.remainingMs)}", 13, p.text2, modifier = Modifier.weight(1f))
          T("已执行 ${info.handled} 条", 13, p.text2)
        }
      }
      Spacer(Modifier.height(6.dp))
      T(
        if (info.currentAction.isEmpty()) "空闲" else "正在跑 ${info.currentAction}",
        13, p.text2, mono = info.currentAction.isNotEmpty(),
      )
      if (info.queued > 0) T("排队 ${info.queued} 条", 13, p.text2)
      T("档位：" + info.tiers.joinToString("、") { LabText.tier(it) } + if (info.rampOk) "（含内存斜坡）" else "", 13, p.text2)
      if (!info.engineLinked) {
        Spacer(Modifier.height(10.dp))
        Callout("还没连上手机上的测试引擎，命令会失败；等几秒或重新开启。", Tone.Warn, Ic.Warn, CalloutStyle.Strip)
      }
    } else if (info.endReason.isNotEmpty()) {
      Spacer(Modifier.height(8.dp))
      T("上次结束：" + LabText.endReason(info.endReason), 13, p.text2)
    } else {
      Spacer(Modifier.height(8.dp))
      T("默认关闭。只在你点「开启」之后才会工作；App 重开、手机重启后都是关着的。", 13, p.text2, lineHeight = 19)
    }
    if (info.lastError.isNotEmpty()) {
      Spacer(Modifier.height(10.dp))
      Callout(LabText.reason(info.lastError), Tone.Warn, Ic.Warn, CalloutStyle.Strip)
    }
    if (live) {
      Spacer(Modifier.height(14.dp))
      PillButton(
        if (info.phase == SessionInfo.Phase.ENDING) "正在关闭……" else "立即关闭", onStop, Modifier.fillMaxWidth(), PillKind.Danger,
        enabled = info.phase != SessionInfo.Phase.ENDING,
      )
    }
  }
}

/** 开启面板：时长和档位。每次打开都是默认选择（重型、root 只读、内存斜坡全部不勾），不继承上次，也不存盘 */
@Composable
internal fun LabStartPanel(ctl: LabControl, onClose: () -> Unit) {
  val p = LocalPal.current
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
        problems = bad.map { LabText.check(it.name) + "：" + LabText.reason(it.code) }
        if (bad.any { it.code == "notif_off" }) AppState.host.requestNotifications()
      } else {
        ctl.start(c.minutes, c.tiers(), c.ramp) { _, e2 ->
          busy = false
          if (e2 != null) problems = listOf(LabText.reason(e2)) else onClose()
        }
      }
    }
  }

  SectionLabel("开启远程测试")
  Box(Modifier.padding(horizontal = Dim.Gutter)) {
    SegTabs(LabLogic.MINUTES.map { "$it 分钟" }, LabLogic.MINUTES.indexOf(choice.minutes).coerceAtLeast(0), {
      choice = choice.copy(minutes = LabLogic.MINUTES[it])
    }, enabled = !busy)
  }
  Spacer(Modifier.height(12.dp))
  ListGroup {
    ToggleRow("读取", "固定开启：读设备信息、引擎状态、日志摘要", true, {}, enabled = false)
    ToggleRow("运行测试", "开机、M0 基准、机制测试、GPU 只读探路等", choice.t1, { choice = choice.copy(t1 = it) }, enabled = !busy)
    ToggleRow(
      "重型测试", "会让 GPU 满载发热；每次开启都要重新勾", choice.t2, { choice = choice.withT2(it) }, enabled = !busy,
      subTone = Tone.Warn,
    )
    if (choice.t2) {
      ToggleRow(
        "允许内存斜坡（最多 512 MB）", "只给 GPU G0B 用；可能让后台应用被系统清理", choice.ramp, { choice = choice.withRamp(it) },
        enabled = !busy,
      )
    }
    ToggleRow(
      "root 只读",
      if (su) "只读测量，不改系统；最长 15 分钟；含 dmesg 里虚拟化相关的几行" else "常见位置没找到 su（有的 root 管理器要授权后才看得见），可以照样勾选，用不了会提示原因",
      choice.tr, { choice = choice.copy(tr = it) }, enabled = !busy, subTone = Tone.Danger, divider = false,
    )
  }
  if (choice.tr) {
    Spacer(Modifier.height(10.dp))
    Callout("本次会让云端助手用 root 读系统信息（只读，不写，最长 15 分钟）；root 管理器可能弹出授权窗口。", Tone.Danger, Ic.Warn, CalloutStyle.Box)
  }
  if (problems.isNotEmpty()) {
    Spacer(Modifier.height(10.dp))
    for (t in problems) {
      Callout(t, Tone.Danger, Ic.Warn, CalloutStyle.Box, modifier = Modifier.padding(bottom = 6.dp))
    }
  }
  Spacer(Modifier.height(14.dp))
  Row(Modifier.padding(horizontal = Dim.Gutter), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
    PillButton("取消", onClose, Modifier.weight(1f), PillKind.Secondary, enabled = !busy)
    PillButton(if (busy) "检查中……" else "开启", { go() }, Modifier.weight(1f), enabled = !busy)
  }
  Spacer(Modifier.height(6.dp))
  T(
    "开启前会先检查通知、令牌、密钥、仓库、电量和温度。最长 ${choice.minutes} 分钟，到点自动关闭。",
    12, p.text3, lineHeight = 17, modifier = Modifier.padding(horizontal = Dim.TextGutter),
  )
}

/** 检查结果列表（测试连接和开启前检查共用） */
@Composable
internal fun LabReportList(r: LabControl.TestReport) {
  for (c in r.checks) {
    val tone = if (c.ok) Tone.Success else if (c.name == "token_scope") Tone.Warn else Tone.Danger
    val text = LabText.check(c.name) + "：" + if (c.ok) "通过" else LabText.reason(c.code)
    Callout(text, tone, if (c.ok) Ic.Check else Ic.Warn, CalloutStyle.Strip, modifier = Modifier.padding(horizontal = Dim.Gutter, vertical = 3.dp))
  }
}

/** 本机试跑：点一条白名单动作，经和远程命令同一条执行路径跑一遍，结果留在下面 */
@Composable
internal fun LabLocalSection(
  rows: List<LabLocalRow>,
  settings: LabSettings,
  onRun: (ActionSpec) -> Unit,
  onCancel: (String) -> Unit,
) {
  val p = LocalPal.current
  var more by remember { mutableStateOf(false) }
  SectionLabel("本机试跑", "和远程命令走同一条路径")
  ListGroup {
    for (n in listOf("lab.ping", "device.facts", "engine.status")) {
      val spec = com.xycs.vmbench.lab.ActionRegistry.get(n) ?: continue
      ListRow(
        when (n) { "lab.ping" -> "ping"; "device.facts" -> "设备信息"; else -> "引擎状态" }, LabText.actionDesc(n),
        chevron = true, onClick = { onRun(spec) },
      )
    }
    ListRow("更多动作", if (more) "收起" else "按档位列出全部白名单动作", chevron = true, divider = false, onClick = { more = !more })
  }
  if (more) {
    for ((tier, specs) in LabLogic.localActions()) {
      SectionLabel(LabText.tier(tier), if (tier == "T2") "会让 GPU 满载" else null)
      ListGroup {
        specs.forEachIndexed { i, s ->
          ListRow(s.name, LabText.actionDesc(s.name), chevron = true, divider = i < specs.size - 1, onClick = { onRun(s) })
        }
      }
    }
    Spacer(Modifier.height(8.dp))
    T(
      "root 只读的动作只能在远程会话里跑（su 只在测试进程里用），这里不列。",
      12, p.text3, lineHeight = 17, modifier = Modifier.padding(horizontal = Dim.TextGutter),
    )
  }
  if (rows.isNotEmpty()) {
    SectionLabel("结果", "最近 ${rows.size} 条，只在内存里")
    for (r in rows.take(8)) LabLocalCard(r, settings, onCancel)
  }
}

@Composable
private fun LabLocalCard(r: LabLocalRow, settings: LabSettings, onCancel: (String) -> Unit) {
  val p = LocalPal.current
  val done = r.state == "done"
  val running = r.state == "running"
  AppCard(Modifier.padding(bottom = 8.dp), radius = Dim.R24, padding = PaddingValues(16.dp)) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      T(r.action, 15, p.text, FontWeight.SemiBold, mono = true, modifier = Modifier.weight(1f))
      T(
        LabText.state(r.state), 13, if (done) p.success else if (running) p.text2 else p.danger, FontWeight.SemiBold,
      )
    }
    T(timeOf(r.startedWall) + if (!running) " · " + LabLogic.duration(r.ms) else "", 12, p.text3, mono = true)
    if (!done && !running && r.code.isNotEmpty()) {
      Spacer(Modifier.height(6.dp))
      T(LabText.blocked(r.code).ifEmpty { r.code }, 13, p.danger, lineHeight = 19)
    }
    val ml = LabLogic.metricsLine(r.metrics)
    if (ml.isNotEmpty()) {
      Spacer(Modifier.height(6.dp))
      T(ml, 12, p.text2, mono = true, lineHeight = 17)
    }
    val txt = r.previewText ?: r.rawText
    if (!txt.isNullOrEmpty()) {
      Spacer(Modifier.height(8.dp))
      T(
        txt.take(700) + if (txt.length > 700) "\n……（共 ${txt.length} 字，复制可看全部）" else "",
        11, p.consoleText, mono = true, lineHeight = 15,
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(p.console).padding(10.dp),
      )
      if (r.redactions > 0) {
        T("已抹掉 ${r.redactions} 处敏感内容（${r.redactKinds.joinToString("、")}）", 12, p.text3, modifier = Modifier.padding(top = 4.dp))
      }
      if (r.textGatedOff && !settings.textReturn) {
        Spacer(Modifier.height(6.dp))
        Callout("远程时这段文字默认不回传（「允许回传日志文字」关着）。", Tone.Accent, Ic.Info, CalloutStyle.Strip)
      }
    }
    if (running || !txt.isNullOrEmpty()) {
      Row(Modifier.padding(top = 4.dp)) {
        if (!txt.isNullOrEmpty()) ChipButton("复制", { AppState.host.copy(txt) }, icon = Ic.Copy)
        if (running) {
          Spacer(Modifier.width(8.dp))
          ChipButton("取消", { onCancel(r.id) })
        }
      }
    }
  }
}

/** 历史：最近执行过的命令（只存动作名、状态、码、耗时和一行摘要，不存参数和令牌） */
@Composable
internal fun LabHistorySection(rows: List<LabControl.HistoryRow>?, onClear: () -> Unit) {
  val p = LocalPal.current
  SectionLabel("历史", rows?.let { "最近 ${it.size} 条" })
  if (rows == null) {
    T("读取中……", 13, p.text3, modifier = Modifier.padding(horizontal = Dim.TextGutter))
    return
  }
  if (rows.isEmpty()) {
    T("还没有执行过命令。", 13, p.text3, modifier = Modifier.padding(horizontal = Dim.TextGutter))
    return
  }
  ListGroup {
    rows.forEachIndexed { i, r ->
      val sub = LabText.state(r.state) + (if (r.code.isNotEmpty() && r.code != "ok") " · " + LabText.blocked(r.code) else "") +
        if (r.ms > 0) " · " + LabLogic.duration(r.ms) else ""
      ListRow(r.action, sub, value = timeOf(r.wallSec, true), divider = i < rows.size - 1, onClick = {
        AppState.alert(r.action, r.first.ifEmpty { "（没有摘要）" })
      })
    }
  }
  LinkButton("清除历史", onClear, Ic.Trash, p.danger, modifier = Modifier.padding(horizontal = Dim.Gutter))
}

/** 参数的中文说明（本机试跑逐项问参数时用） */
internal fun labParamTitle(spec: ActionSpec, p: ParamSpec) = "${spec.name} · ${p.name}"
