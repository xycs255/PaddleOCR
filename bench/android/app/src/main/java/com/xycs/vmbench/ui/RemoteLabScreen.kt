package com.xycs.vmbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.xycs.vmbench.lab.ActionRegistry
import com.xycs.vmbench.lab.ActionSpec
import com.xycs.vmbench.lab.ParamSpec
import com.xycs.vmbench.labapp.LabControl
import com.xycs.vmbench.labapp.LabSettings
import com.xycs.vmbench.labapp.SessionInfo

// 远程测试页（开发与测试 → 远程测试）：让云端助手通过私有 GitHub 仓库给这台手机发白名单测试命令。
// 默认关闭，开关不存盘（App 重开、手机重启后都是关的）；开启要先勾选档位，经过开启前检查，只最长 15/30/60 分钟。

/** 「开发与测试」列表最后的入口行，会话开着时多一行「立即关闭」。没有不进二级页就能开的开关 */
@Composable
fun RemoteLabEntry() {
  val ctx = LocalContext.current.applicationContext
  val info = LabUi.rememberInfo(watchOnly = true)   // 只旁观：打开「开发与测试」不会把 :lab 拉起来
  val ctl = remember(ctx) { LabUi.control(ctx) }
  val on = info.phase != SessionInfo.Phase.OFF
  GlassRow(stringResource(R.string.setting_remote), value = LabText.phase(info.phase), tile = Tile(Ic.ExternalLink, if (on) TileColor.Blue else TileColor.Grey), onClick = { AppState.go(Route.RemoteLab) })
  if (on) GlassRow(stringResource(R.string.setting_rl_off_now), onClick = { ctl.stop() }, arrow = false)
}

@Composable
fun RemoteLabScreen() {
  SecureWindow()
  val ctx = LocalContext.current.applicationContext
  val info = LabUi.rememberInfo()
  val ctl = remember(ctx) { LabUi.control(ctx) }
  val local = remember(ctx) { LabUi.local(ctx) }
  var rev by remember { mutableIntStateOf(0) }
  val settings = remember(info, rev) { ctl.settings() }
  val live = info.phase != SessionInfo.Phase.OFF
  var panel by remember { mutableStateOf(false) }
  var testing by remember { mutableStateOf(false) }
  var report by remember { mutableStateOf<LabControl.TestReport?>(null) }
  var reportErr by remember { mutableStateOf("") }
  var history by remember { mutableStateOf<List<LabControl.HistoryRow>?>(null) }
  var previewId by remember { mutableStateOf<String?>(null) }
  var localRev by remember { mutableIntStateOf(0) }

  LabKeepScreenOn(info.phase == SessionInfo.Phase.ON || info.phase == SessionInfo.Phase.STARTING)
  LaunchedEffect(info.phase) { if (info.phase != SessionInfo.Phase.OFF) panel = false }
  DisposableEffect(local) {
    val off = local.listen { localRev++ }
    onDispose { off() }
  }
  LaunchedEffect(info.phase, info.handled, rev) {
    ctl.history(30) { r, _ -> history = r ?: emptyList() }
  }
  // 预览：等本机试跑的 digest.collect 出结果，弹出脱敏后的文字，用户点「我看过了」才记下
  LaunchedEffect(localRev, previewId) {
    val id = previewId ?: return@LaunchedEffect
    val row = local.recent().firstOrNull { it.id == id } ?: return@LaunchedEffect
    if (row.state == "running") return@LaunchedEffect
    previewId = null
    showTextPreview(row, settings, ctl) { rev++ }
  }

  fun save(s: LabSettings) {
    ctl.saveSettings(s) { _, err ->
      if (err != null) AppState.alert(Words.get(R.string.setting_rl_unsaved), LabText.reason(err)) else rev++
    }
  }

  SubPage(stringResource(R.string.setting_remote)) {
    item("session") { LabSessionCard(info) { ctl.stop() } }
    if (!live) item("start") {
      if (panel) LabStartPanel(ctl) { panel = false }
      else Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        val miss = LabLogic.missing(info, settings, LabUi.sdkInt)
        MainButton(stringResource(R.string.setting_rl_open), { panel = true }, Modifier.fillMaxWidth(), enabled = miss.isEmpty())
        if (miss.isNotEmpty()) NoteText(miss, center = true)
      }
    }
    item("channel") {
      LabChannelSection(info, settings, live, testing, report, reportErr, {
        testing = true
        report = null
        reportErr = ""
        ctl.testConnection { r, err ->
          testing = false
          if (err != null || r == null) reportErr = LabText.reason(err ?: "timeout") else report = r
        }
      }, ::save)
    }
    item("text") {
      LabTextSection(settings, live, ::save) {
        try {
          previewId = local.submit("digest.collect", mapOf("scope" to if (LabUi.hasRunningVm()) "current" else "none"))
        } catch (e: IllegalArgumentException) {
          AppState.alert(Words.get(R.string.setting_rl_preview_bad), LabText.reason(e.message))
        }
      }
    }
    item("local") {
      localRev
      LabLocalSection(local.recent(), settings, { runLocal(local, it) }, { local.cancel(it) })
    }
    item("history") {
      LabHistorySection(history) {
        AppState.confirm(Words.get(R.string.setting_rl_hist_ask), Words.get(R.string.setting_rl_hist_body), Words.get(R.string.setting_rl_clear), true) { ctl.clearHistory { _, _ -> rev++ } }
      }
    }
  }
}

/** 仓库、分支、令牌和密钥的状态、测试连接、两个风险开关 */
@Composable
private fun LabChannelSection(
  info: SessionInfo,
  s: LabSettings,
  live: Boolean,
  testing: Boolean,
  report: LabControl.TestReport?,
  reportErr: String,
  onTest: () -> Unit,
  save: (LabSettings) -> Unit,
) {
  Column(verticalArrangement = Arrangement.spacedBy(Dim.Gap)) {
    GroupLabel(stringResource(R.string.setting_rl_channel), right = if (live) stringResource(R.string.setting_rl_channel_live) else null)
    GlassGroup {
      val repo = if (s.owner.isEmpty()) "" else s.owner + "/" + s.repo
      GlassRow(stringResource(R.string.setting_rl_repo), sub = repo.ifEmpty { stringResource(R.string.setting_rl_repo_sub) }, value = if (repo.isEmpty()) stringResource(R.string.setting_rl_unset) else null, enabled = !live, onClick = {
        AppState.ask(Words.get(R.string.setting_rl_repo), repo, Words.get(R.string.setting_rl_repo_hint), Words.get(R.string.setting_rl_repo_sub)) { text ->
          val pr = LabLogic.parseRepo(text)
          val n = pr?.let { s.withRepo(it.first, it.second) }
          val bad = if (n == null) "bad_repo" else n.validate().takeIf { it != "text_not_previewed" }
          if (bad != null) AppState.alert(Words.get(R.string.setting_rl_repo_bad), LabText.reason(bad)) else save(n!!)
        }
      })
      GlassRow(stringResource(R.string.setting_rl_token), value = LabLogic.tokenLine(info), onClick = { AppState.go(Route.RemoteLabSecrets) })
      GlassRow(stringResource(R.string.setting_rl_key), value = LabLogic.keyLine(info), onClick = { AppState.go(Route.RemoteLabSecrets) })
      GlassRow(stringResource(R.string.setting_rl_cmd), value = s.cmdBranch, enabled = !live, onClick = {
        AppState.ask(Words.get(R.string.setting_rl_cmd), s.cmdBranch, "cmd") { v -> save(s.withBranches(v.trim(), s.resBranch).also { checkBranches(it) }) }
      })
      GlassRow(stringResource(R.string.setting_rl_res), value = s.resBranch, enabled = !live, onClick = {
        AppState.ask(Words.get(R.string.setting_rl_res), s.resBranch, "res") { v -> save(s.withBranches(s.cmdBranch, v.trim()).also { checkBranches(it) }) }
      })
    }
    if (s.validate().let { it != null && it != "text_not_previewed" } && s.owner.isNotEmpty()) LabNote(LabText.reason(s.validate()), modifier = Modifier.padding(horizontal = 16.dp))
    GlassButton(stringResource(R.string.setting_rl_test), onTest, Modifier.fillMaxWidth(), busy = if (testing) stringResource(R.string.setting_t_running) else null)
    if (report != null) LabReportList(report) else if (reportErr.isNotEmpty()) LabNote(reportErr, modifier = Modifier.padding(horizontal = 16.dp))
    GroupLabel(stringResource(R.string.setting_rl_risk))
    GlassGroup {
      SwitchRow(stringResource(R.string.setting_rl_headless), s.headlessBoot, { save(s.withHeadlessBoot(it)) }, sub = stringResource(R.string.setting_rl_headless_sub), enabled = !live)
      SwitchRow(stringResource(R.string.setting_rl_net), s.allowGuestNet, { save(s.withAllowGuestNet(it)) }, enabled = !live)
    }
  }
}

private fun checkBranches(s: LabSettings) {
  val bad = s.validate()
  if (bad != null && bad != "text_not_previewed") AppState.alert(Words.get(R.string.setting_rl_branch_bad), LabText.reason(bad))
}

/** 文字回传：默认不回传；先在手机上预览一次脱敏后的文字，才能打开 */
@Composable
private fun LabTextSection(s: LabSettings, live: Boolean, save: (LabSettings) -> Unit, onPreview: () -> Unit) {
  val can = LabLogic.textToggleEnabled(s)
  GlassGroup {
    SwitchRow(stringResource(R.string.setting_rl_text), s.textReturn, { on ->
      if (!on) save(s.withTextReturn(false))
      else AppState.confirm(Words.get(R.string.setting_rl_text_ask), Words.get(R.string.setting_rl_text_body), Words.get(R.string.setting_rl_allow)) { save(s.withTextReturn(true)) }
    }, sub = if (can) null else stringResource(R.string.setting_rl_text_first), enabled = can && !live)
    GlassRow(stringResource(R.string.setting_rl_preview), sub = stringResource(R.string.setting_rl_preview_sub), onClick = onPreview)
  }
}

private fun showTextPreview(row: LabLocalRow, s: LabSettings, ctl: LabControl, changed: () -> Unit) {
  if (row.state != "done") {
    AppState.alert(Words.get(R.string.setting_rl_preview_bad), LabText.blocked(row.code).ifEmpty { LabText.state(row.state) })
    return
  }
  val t = row.previewText ?: ""
  val n = Words.count(R.plurals.setting_rl_redact, row.redactions, row.redactions)
  val kinds = row.redactKinds.joinToString(if (Words.zh()) "、" else ", ")
  val msg = (if (kinds.isEmpty()) n else Words.get(R.string.setting_rl_pair, n, kinds)) + "\n\n" + t.take(6000).ifEmpty { Words.get(R.string.setting_rl_no_text) } +
    if (t.length > 6000) "\n" + Words.get(R.string.setting_rl_cut, t.length) else ""
  AppState.confirm(Words.get(R.string.setting_rl_preview_title), msg, Words.get(R.string.setting_rl_preview_ok)) {
    ctl.saveSettings(s.withTextPreviewed(true)) { _, _ -> changed() }
  }
}

private fun wipeSecret(tokenPart: Boolean) {
  val c = LabUi.control(appCtx())
  if (tokenPart) c.clearToken { _, _ -> } else c.clearKey { _, _ -> }
}

internal fun confirmClearToken() {
  AppState.confirm(Words.get(R.string.setting_rl_token_ask), Words.get(R.string.setting_rl_token_body), Words.get(R.string.setting_rl_clear), true) { wipeSecret(true) }
}

internal fun confirmClearKey() {
  AppState.confirm(Words.get(R.string.setting_rl_key_ask), Words.get(R.string.setting_rl_key_body), Words.get(R.string.setting_rl_clear), true) { wipeSecret(false) }
}

/** 本机试跑一条动作：有参数的先问用默认参数还是逐项改；重型、会开机的先确认；T2 的内存斜坡再确认一次 */
private fun runLocal(local: LabLocalPort, spec: ActionSpec) {
  val ps = LabLogic.askableParams(spec)
  val base = LinkedHashMap<String, Any>(LabLogic.defaultParams(spec) ?: emptyMap())
  if (ps.isEmpty()) {
    confirmAndSubmit(local, spec, base)
    return
  }
  AppState.choose(spec.name, listOf(Words.get(R.string.setting_rl_run_def), Words.get(R.string.setting_rl_run_edit)), 0) { i ->
    if (i == 0) confirmAndSubmit(local, spec, base) else askParam(local, spec, ps, 0, base)
  }
}

private fun askParam(local: LabLocalPort, spec: ActionSpec, ps: List<ParamSpec>, i: Int, acc: LinkedHashMap<String, Any>) {
  if (i >= ps.size) {
    confirmAndSubmit(local, spec, acc)
    return
  }
  val p = ps[i]
  val title = labParamTitle(spec, p)
  when (p.kind) {
    ParamSpec.Kind.BOOL -> AppState.choose(title, listOf(Words.get(R.string.base_off), Words.get(R.string.base_on)), if (acc[p.name] == true) 1 else 0) {
      acc[p.name] = it == 1
      askParam(local, spec, ps, i + 1, acc)
    }
    ParamSpec.Kind.ENUM -> {
      val vs = p.values ?: emptyList()
      AppState.choose(title, vs, vs.indexOf(acc[p.name]).coerceAtLeast(0)) {
        acc[p.name] = vs[it]
        askParam(local, spec, ps, i + 1, acc)
      }
    }
    else -> AppState.ask(title, acc[p.name]?.toString() ?: "", LabLogic.paramHint(p)) { text ->
      val v = LabLogic.parseParam(p, text)
      if (v == null) AppState.alert(Words.get(R.string.setting_rl_bad_param), LabLogic.paramHint(p)) else {
        acc[p.name] = v
        askParam(local, spec, ps, i + 1, acc)
      }
    }
  }
}

private fun confirmAndSubmit(local: LabLocalPort, spec: ActionSpec, params: Map<String, Any>) {
  val go = {
    try {
      local.submit(spec.name, params)
    } catch (e: IllegalArgumentException) {
      val m = e.message ?: ""
      AppState.alert(Words.get(R.string.setting_rl_run_bad), if (m.startsWith("bad_param:")) Words.get(R.string.setting_rl_bad_param_of, m.removePrefix("bad_param:")) else LabText.reason(m))
    }
    Unit
  }
  val ramp = spec.name == "gpu.g0b" && params["ramp"] == true
  val heavy = spec.tier == ActionRegistry.T2
  val vmish = spec.tier == ActionRegistry.T1
  if (!heavy && !vmish) {
    go()
    return
  }
  val why = LabText.actionDesc(spec.name) + "\n\n" + Words.get(if (heavy) R.string.setting_rl_run_heavy else R.string.setting_rl_run_vm)
  AppState.confirm(Words.get(R.string.setting_rl_run_ask, spec.name), why, Words.get(R.string.setting_rl_start)) {
    if (ramp) {
      AppState.confirm(Words.get(R.string.setting_rl_ramp_ask), Words.get(R.string.setting_rl_ramp_body), Words.get(R.string.setting_rl_start)) { go() }
    } else go()
  }
}

private fun appCtx(): android.content.Context = AppState.host as android.content.Context
