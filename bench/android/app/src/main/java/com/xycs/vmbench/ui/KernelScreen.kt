package com.xycs.vmbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

// 内核与启动（样稿 S19）：当前内核（只写真的）、启动参数（和开发者选项里的「附加内核参数」是同一个设置 extraArgs）、
// 开机选项（KernelSU 安全模式一次性、详细日志、SELinux 只读）。

/** 内核版本文字：开过机才有引擎报的版本；没开过机不编，显示「—」（系统库和这一页共用） */
internal fun kernelVersionText(): String = kernelShort()?.removePrefix("Linux ") ?: "—"

/** 「UML · Linux 7.2」：版本号用等宽字（系统库和这一页共用） */
@Composable
internal fun KernelTitle(version: String, size: Int) {
  val p = LocalPal.current
  val s = buildAnnotatedString {
    withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append("UML · Linux ") }
    withStyle(SpanStyle(fontFamily = Mono, fontWeight = FontWeight.Medium)) { append(version) }
  }
  TRich(s, size, p.text, lineHeight = 1.4f)
}

/** 启动参数写进 prefs 的 extraArgs（和开发者选项同一个，引擎开机时读它）；没变就不写 */
private fun saveExtraArgs(text: String) {
  val v = text.trim()
  if (v != engine.extraArgs()) store.prefs().edit().putString("extraArgs", v).apply()
}

@Composable
fun KernelScreen() {
  // 启动参数是多行输入框：键盘弹出时整页上移，别把输入框和下面的小标签盖住
  AppPage(header = { BackHeader("内核与启动", sub = "所有虚拟手机共用，下次开机生效") }, imeSafe = true) {
    item("cur") { KernelCurrent() }
    item("args") { Column(Modifier.fillMaxWidth()) { KernelArgs() } }
    item("opts") { Column(Modifier.fillMaxWidth()) { KernelBootOptions() } }
  }
}

/** 当前内核：只列真的——内置、跟着 App 更新；KernelSU 是 LKM（APK 里带着 kernelsu.ko 才写已带上）；开过机才有内核版本 */
@Composable
private fun KernelCurrent() {
  val hasKsu = rememberOff<Boolean?>(null) { BootLoader.canPatch(store.ctx, VmConfig.ROOT_OFFICIAL) }
  Column(Modifier.fillMaxWidth()) {
    SectionTitle("内核", top = 0.dp)
    LiveTick {
      val v = engine.kernelVersion
      ListGroup {
        ListRow(kernelTitle(kernelVersionText()), "内置，跟着 App 一起更新" + if (v != null) "\n$v" else "", value = "在用", valueColor = LocalPal.current.green, icon = Ic.Chip)
        ListRow("KernelSU", "以模块的形式加载（LKM）", value = when (hasKsu) { true -> "已带上"; false -> "没带上"; null -> null }, icon = Ic.Key)
        ListRow("内置参数", value = "按硬件自动生成", icon = Ic.Settings, divider = false)
      }
    }
  }
}

/** 开过机才知道版本；没开过机就只写「UML 内核」 */
private fun kernelTitle(version: String) = if (version == "—") "UML 内核" else "UML · Linux $version"

/** 启动参数：一个多行等宽输入框，停手 400 毫秒就写进设置；离开这一页也会写。小标签点一下往后面加一个参数（已经有就不重复） */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun KernelArgs() {
  val p = LocalPal.current
  var text by remember { mutableStateOf(engine.extraArgs()) }
  val latest by rememberUpdatedState(text)
  LaunchedEffect(text) {
    delay(400)
    saveExtraArgs(text)
  }
  DisposableEffect(Unit) { onDispose { saveExtraArgs(latest) } }
  fun addToken(tok: String) {
    val have = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (tok !in have) text = (have + tok).joinToString(" ")
  }
  SectionTitle("启动参数", trailing = {
    LinkButton("恢复默认", {
      text = ""
      saveExtraArgs("")
    }, pad = 0.dp)
  })
  Column(Modifier.padding(horizontal = Dim.Edge)) {
    AppTextField(text, { text = it }, "比如 loglevel=7", console = true, minLines = 3)
    FlowRow(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      for (k in listOf("panic=10", "debug", "nokaslr")) CommandChip(k, { addToken(k) }, accentPlus = true)
    }
    Txt("加在内置参数后面，空格分开。下次开机生效，所有虚拟手机共用。里面写了的参数比运行模式优先（例如写了 cohost= 就按它的）。", Ty.Small, p.grey, Modifier.padding(top = 4.dp))
  }
}

/** 开机选项：所有虚拟手机共用，下次开机生效。安全模式那个开关开机时由引擎取走写回关，所以跟着 tick 重读 */
@Composable
private fun KernelBootOptions() {
  AppState.tick
  fun set(key: String, on: Boolean) {
    store.prefs().edit().putBoolean(key, on).apply()
    AppState.refresh()
  }
  SectionTitle("开机选项")
  ListGroup {
    ToggleRow("下次开机进 KernelSU 安全模式", "停用所有 KernelSU 模块，只触发一次；但模块以后也停着，要到管理器里重新打开。KernelSU 本身和 root 照常可用。没装 KernelSU 的用不上",
      store.prefs().getBoolean(KsuSafeBoot.PREF, false), { set(KsuSafeBoot.PREF, it) })
    ToggleRow("详细开机日志", "多记内核和 init 的调试信息，日志会长很多，开机可能变慢。平时的日志已经够用，排查完记得关",
      store.prefs().getBoolean("verboseBoot", false), { set("verboseBoot", it) })
    ListRow("SELinux", "虚拟机一直是宽容模式：策略照常加载，只记录、不拦截。少数 App 会检测到并拒绝运行", value = "宽容（固定）", divider = false)
  }
}
