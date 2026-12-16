package com.xycs.vmbench

import androidx.compose.foundation.layout.Box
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
import androidx.compose.ui.unit.dp
import com.xycs.vmbench.lab.ActionRegistry
import com.xycs.vmbench.lab.ActionSpec
import com.xycs.vmbench.lab.ParamSpec
import com.xycs.vmbench.labapp.LabControl
import com.xycs.vmbench.labapp.LabSettings
import com.xycs.vmbench.labapp.SessionInfo

// 远程测试页（开发者选项 → 远程测试）：让云端助手通过私有 GitHub 仓库给这台手机发白名单测试命令。
// 默认关闭，开关不存盘（App 重开、手机重启后都是关的）；开启要先勾选档位，经过开启前检查，只最长 15/30/60 分钟。

/** 开发者选项里的入口：一行说明，会话开着时多一行「立即关闭」。没有不进二级页就能开的开关 */
@Composable
fun RemoteLabEntry() {
  val ctx = LocalContext.current.applicationContext
  val info = LabUi.rememberInfo(watchOnly = true)   // 只旁观：打开开发者选项不会把 :lab 拉起来
  val ctl = remember(ctx) { LabUi.control(ctx) }
  SectionLabel("远程测试")
  ListGroup {
    ListRow(
      "远程测试", "让云端助手通过你的私有仓库给这台手机发测试命令；默认关闭，每次开启都要手动确认",
      value = LabText.phase(info.phase), chevron = true, divider = info.phase != SessionInfo.Phase.OFF, onClick = { AppState.go(Route.RemoteLab) },
    )
    if (info.phase != SessionInfo.Phase.OFF) {
      ListRow("立即关闭远程测试", danger = true, divider = false, onClick = { ctl.stop() })
    }
  }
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
  var advanced by remember { mutableStateOf(false) }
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
      if (err != null) AppState.alert("没有保存", LabText.reason(err)) else rev++
    }
  }

  AppPage(header = { BackHeader("远程测试") }) {
    item("session") { LabSessionCard(info) { ctl.stop() } }
    if (LabUi.sdkInt < 26) {
      item("sdk") {
        Box(Modifier.padding(top = 10.dp)) { Callout("此功能需要安卓 8.0 及以上。", Tone.Warn, Ic.Warn, CalloutStyle.Box) }
      }
    }
    if (!live) {
      item("start") {
        Column(Modifier.fillMaxWidth()) {
          val miss = LabLogic.missing(info, settings, LabUi.sdkInt)
          if (panel) {
            LabStartPanel(ctl) { panel = false }
          } else {
            Box(Modifier.padding(horizontal = Dim.Gutter).padding(top = 12.dp)) {
              PillButton("开启远程测试", { panel = true }, Modifier.fillMaxWidth(), enabled = miss.isEmpty())
            }
            if (miss.isNotEmpty()) {
              T(miss, 12, LocalPal.current.text3, modifier = Modifier.padding(horizontal = Dim.TextGutter, vertical = 6.dp))
            }
          }
        }
      }
    }
    item("channel") {
      Column(Modifier.fillMaxWidth()) {
        LabChannelSection(info, settings, live, advanced, { advanced = it }, testing, report, reportErr, {
          testing = true
          report = null
          reportErr = ""
          ctl.testConnection { r, err ->
            testing = false
            if (err != null || r == null) reportErr = LabText.reason(err ?: "timeout") else report = r
          }
        }, ::save)
      }
    }
    item("text") {
      Column(Modifier.fillMaxWidth()) {
        LabTextSection(settings, live, ::save) {
          try {
            previewId = local.submit("digest.collect", mapOf("scope" to if (LabUi.hasRunningVm()) "current" else "none"))
          } catch (e: IllegalArgumentException) {
            AppState.alert("没能预览", LabText.reason(e.message))
          }
        }
      }
    }
    item("local") {
      Column(Modifier.fillMaxWidth()) {
        localRev
        LabLocalSection(local.recent(), settings, { runLocal(local, it) }, { local.cancel(it) })
      }
    }
    item("history") {
      Column(Modifier.fillMaxWidth()) {
        LabHistorySection(history) {
          AppState.confirm("清除历史？", "只清掉这台手机上的执行记录，不影响云端仓库里的内容。", "清除", true) {
            ctl.clearHistory { _, _ -> rev++ }
          }
        }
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
  advanced: Boolean,
  setAdvanced: (Boolean) -> Unit,
  testing: Boolean,
  report: LabControl.TestReport?,
  reportErr: String,
  onTest: () -> Unit,
  save: (LabSettings) -> Unit,
) {
  SectionLabel("通道设置", if (live) "开着时不能改" else null)
  ListGroup {
    ListRow(
      "仓库", "你自己的私有 GitHub 仓库，格式 所有者/仓库名", value = if (s.owner.isEmpty()) "未设置" else s.owner + "/" + s.repo,
      chevron = true, enabled = !live, onClick = {
        AppState.ask("仓库（所有者/仓库名）", if (s.owner.isEmpty()) "" else s.owner + "/" + s.repo, "例如 name/vmlab-private", "必须是私有仓库；名字要和这里一致，否则不会开启。") { text ->
          val pr = LabLogic.parseRepo(text)
          val n = pr?.let { s.withRepo(it.first, it.second) }
          val bad = if (n == null) "bad_repo" else n.validate().takeIf { it != "text_not_previewed" }
          if (bad != null) AppState.alert("格式不对", LabText.reason(bad)) else save(n!!)
        }
      },
    )
    ListRow("令牌", "只管这一个仓库的细粒度令牌；保存后不再显示", value = LabLogic.tokenLine(info), chevron = true, onClick = { AppState.go(Route.RemoteLabSecrets) })
    ListRow("密钥", "云端用它给命令签名；只在生成时显示一次", value = LabLogic.keyLine(info), chevron = true, onClick = { AppState.go(Route.RemoteLabSecrets) })
    ListRow(
      "分支", if (advanced) "命令分支 ${s.cmdBranch}，结果分支 ${s.resBranch}" else "命令 ${s.cmdBranch} · 结果 ${s.resBranch}",
      value = if (advanced) "收起" else "高级", chevron = true, onClick = { setAdvanced(!advanced) },
    )
    if (advanced) {
      ListRow("命令分支", "云端助手往这里写命令", value = s.cmdBranch, chevron = true, enabled = !live, onClick = {
        AppState.ask("命令分支", s.cmdBranch, "lab-cmd") { v -> save(s.withBranches(v.trim(), s.resBranch).also { checkBranches(it) }) }
      })
      ListRow("结果分支", "手机把结果写到这里", value = s.resBranch, chevron = true, enabled = !live, onClick = {
        AppState.ask("结果分支", s.resBranch, "lab-res") { v -> save(s.withBranches(s.cmdBranch, v.trim()).also { checkBranches(it) }) }
      })
    }
    ListRow("清除令牌", danger = true, enabled = info.tokenSet && !live, onClick = { confirmClearToken() })
    ListRow("清除密钥", danger = true, enabled = info.keySet && !live, divider = false, onClick = { confirmClearKey() })
  }
  Box(Modifier.padding(horizontal = Dim.Gutter).padding(top = 12.dp)) {
    PillButton(if (testing) "测试中……" else "测试连接", onTest, Modifier.fillMaxWidth(), PillKind.Tint, enabled = !testing)
  }
  Box(Modifier.padding(top = 8.dp)) {
    if (report != null) Column { LabReportList(report) }
    else if (reportErr.isNotEmpty()) Callout(reportErr, Tone.Danger, Ic.Warn, CalloutStyle.Box)
  }
  SectionLabel("风险开关", "开着时改动下次开启才生效")
  ListGroup {
    ToggleRow(
      "息屏时也允许远程开机", "没在真机验证过无头开机；关着时息屏或在后台，开机命令会被拒绝", s.headlessBoot,
      { save(s.withHeadlessBoot(it)) }, enabled = !live, divider = true,
    )
    ToggleRow(
      "允许开着联网的虚拟机被远程开机", "默认只允许断网的虚拟机；打开后，云端助手可以开出能上网的虚拟机", s.allowGuestNet,
      { save(s.withAllowGuestNet(it)) }, enabled = !live, subTone = Tone.Danger, divider = false,
    )
  }
  if (s.validate().let { it != null && it != "text_not_previewed" } && s.owner.isNotEmpty()) {
    Box(Modifier.padding(top = 8.dp)) { Callout(LabText.reason(s.validate()), Tone.Warn, Ic.Warn, CalloutStyle.Strip, modifier = Modifier.padding(horizontal = Dim.Gutter)) }
  }
}

private fun checkBranches(s: LabSettings) {
  val bad = s.validate()
  if (bad != null && bad != "text_not_previewed") AppState.alert("分支名不对", LabText.reason(bad))
}

/** 文字回传：默认不回传；先在手机上预览一次脱敏后的文字，才能打开 */
@Composable
private fun LabTextSection(s: LabSettings, live: Boolean, save: (LabSettings) -> Unit, onPreview: () -> Unit) {
  SectionLabel("文字回传")
  ListGroup {
    ToggleRow(
      "允许回传日志文字",
      if (LabLogic.textToggleEnabled(s)) "关着时，诊断摘要和日志文字不会写回仓库，只回传数字" else "先点下面的「预览将回传的文字」看一遍，才能打开",
      s.textReturn, { on ->
        if (!on) save(s.withTextReturn(false))
        else AppState.confirm(
          "允许回传日志文字？",
          "回传的文字经过脱敏（抹掉令牌、网址里的密码、地址类信息等），但仍可能含虚拟机里可控的文字。云端助手会把它当数据，不会当成指令执行。",
          "允许",
        ) { save(s.withTextReturn(true)) }
      }, enabled = LabLogic.textToggleEnabled(s) && !live,
    )
    ListRow("预览将回传的文字", "在手机上跑一次诊断摘要，显示脱敏后会被发出去的文字", chevron = true, divider = false, onClick = onPreview)
  }
}

private fun showTextPreview(row: LabLocalRow, s: LabSettings, ctl: LabControl, changed: () -> Unit) {
  if (row.state != "done") {
    AppState.alert("没能预览", LabText.blocked(row.code).ifEmpty { LabText.state(row.state) })
    return
  }
  val t = row.previewText ?: ""
  val kinds = if (row.redactKinds.isEmpty()) "" else "（" + row.redactKinds.joinToString("、") + "）"
  val msg = "已抹掉 ${row.redactions} 处$kinds。下面是远程回传时会发出去的文字（最多显示 6000 字）：\n\n" +
    (t.take(6000).ifEmpty { "（没有文字）" }) + if (t.length > 6000) "\n……（后面还有 ${t.length - 6000} 字）" else ""
  AppState.confirm("将回传的文字（已脱敏）", msg, "我看过了") {
    ctl.saveSettings(s.withTextPreviewed(true)) { _, _ -> changed() }
  }
}

private fun wipeSecret(tokenPart: Boolean) {
  val c = LabUi.control(appCtx())
  if (tokenPart) c.clearToken { _, _ -> } else c.clearKey { _, _ -> }
}

internal fun confirmClearToken() {
  val msg = "清除后云端助手不能再用它；要再开启需要重新填写。"
  AppState.confirm("清除令牌？", msg, "清除", true) { wipeSecret(true) }
}

internal fun confirmClearKey() {
  val msg = "清除后旧密钥作废，云端环境里对应的变量也要同步更新；要再开启需要重新生成。"
  AppState.confirm("清除密钥？", msg, "清除", true) { wipeSecret(false) }
}

/** 本机试跑一条动作：有参数的先问用默认参数还是逐项改；重型、会开机的先确认；T2 的内存斜坡再确认一次 */
private fun runLocal(local: LabLocalPort, spec: ActionSpec) {
  val ps = LabLogic.askableParams(spec)
  val base = LinkedHashMap<String, Any>(LabLogic.defaultParams(spec) ?: emptyMap())
  if (ps.isEmpty()) {
    confirmAndSubmit(local, spec, base)
    return
  }
  AppState.choose(spec.name, listOf("用默认参数运行", "逐项改参数"), 0) { i ->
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
    ParamSpec.Kind.BOOL -> AppState.choose(title, listOf("关", "开"), if (acc[p.name] == true) 1 else 0) {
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
      if (v == null) AppState.alert("参数不对", LabLogic.paramHint(p)) else {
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
      AppState.alert("没能运行", if (m.startsWith("bad_param:")) "参数不对：" + m.removePrefix("bad_param:") else LabText.reason(m))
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
  val why = LabText.actionDesc(spec.name) + if (heavy) "\n\n这是重型测试：GPU 会满载、手机会发热；请保持屏幕亮着、App 留在前台，期间别操作。" else "\n\n会动到虚拟机或引擎，期间别操作。"
  AppState.confirm("运行 ${spec.name}？", why, "开始") {
    if (ramp) {
      AppState.confirm(
        "同时跑内存斜坡？",
        "最后会向 GPU 驱动逐步申请内存，每步 32 MB，最多 512 MB，可能让后台应用被系统清理；跑完全部释放。",
        "开启斜坡",
      ) { go() }
    } else go()
  }
}

private fun appCtx(): android.content.Context = AppState.host as android.content.Context
