package com.xycs.vmbench

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

// 内核与启动（样稿 S19）：当前内核（只写真的）、启动参数（和开发者选项里的「附加内核参数」是同一个设置 extraArgs）、
// 开机选项（KernelSU 安全模式一次性、详细日志、SELinux 只读）、自定义内核（做不到，写明原因）。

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
  AppPage(header = { BackHeader("内核与启动") }, imeSafe = true) {
    item("cur") { KernelCurrent() }
    item("args") { Column(Modifier.fillMaxWidth()) { KernelArgs() } }
    item("opts") { Column(Modifier.fillMaxWidth()) { KernelBootOptions() } }
    item("custom") { Column(Modifier.fillMaxWidth()) { KernelCustom() } }
  }
}

/** 当前内核：只列真的——内置、跟着 App 更新；KernelSU 是 LKM（APK 里带着 kernelsu.ko 才写已带上）；开过机才有内核版本 */
@Composable
private fun KernelCurrent() {
  val p = LocalPal.current
  val hasKsu = remember { BootLoader.canPatch(store.ctx, VmConfig.ROOT_OFFICIAL) }
  AppCard(modifier = Modifier.padding(top = 4.dp)) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      IconTile(Ic.Chip, Tone.Accent, 48.dp, 15.dp)
      Spacer(Modifier.width(14.dp))
      Column(Modifier.weight(1f)) {
        LiveTick { KernelTitle(kernelVersionText(), 17) }
        T("内置 · 跟着 App 一起更新", 12, p.text2, modifier = Modifier.padding(top = 2.dp))
      }
      Spacer(Modifier.width(10.dp))
      StatusPill(PillKind2.InUse, "在用")
    }
    Spacer(Modifier.size(12.dp))
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(Dim.R20)).background(p.card2).padding(horizontal = 16.dp, vertical = 2.dp)) {
      DefRow("KernelSU", first = true) {
        T("LKM", 13, p.text, mono = true)
        Spacer(Modifier.width(8.dp))
        if (hasKsu) T("已带上", 13, p.success) else T("没带上", 13, p.text3)
      }
      DefRow("内置参数") { T("由 App 按硬件自动生成", 13, p.text2, align = TextAlign.End) }
      LiveTick {
        val v = engine.kernelVersion
        if (v != null) DefRow("当前内核") { T(v, 13, p.text, mono = true, align = TextAlign.End, modifier = Modifier.weight(1f, fill = false)) }
      }
    }
  }
}

/** 键值行（样稿的 dl：左边说明色，右边内容，行间 1px 线） */
@Composable
private fun DefRow(label: String, first: Boolean = false, value: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit) {
  val p = LocalPal.current
  Column {
    if (!first) Box(Modifier.fillMaxWidth().height(1.dp).background(p.border))
    Row(Modifier.fillMaxWidth().heightIn(min = 46.dp).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
      T(label, 13, p.text2, maxLines = 1)
      Spacer(Modifier.width(16.dp))
      Row(Modifier.weight(1f), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically, content = value)
    }
  }
}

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
    }, Ic.Refresh)
  })
  AppCard(padding = androidx.compose.foundation.layout.PaddingValues(16.dp)) {
    AppTextField(text, { text = it }, "比如 loglevel=7", mono = true, console = true, minLines = 3)
    FlowRow(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      CommandChip("panic=10", { addToken("panic=10") }, accentPlus = true)
      CommandChip("debug", { addToken("debug") }, accentPlus = true)
      CommandChip("nokaslr", { addToken("nokaslr") }, accentPlus = true)
    }
    T("加在内置参数后面，空格分开。下次开机生效，所有虚拟手机共用。里面写了的参数比运行模式优先（例如写了 cohost= 就按它的）。",
      12, p.text2, lineHeight = 18, modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp))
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

/** 自定义内核：安卓 10 起不让 App 运行放在自己数据目录里的程序，内核只能装在 APK 里，所以没有「导入」。只写怎么换 */
@Composable
private fun KernelCustom() {
  val p = LocalPal.current
  SectionTitle("自定义内核")
  DashedCard(onClick = null, enabled = false) {
    Box(Modifier.size(44.dp).clip(CircleShape).background(p.card2), contentAlignment = Alignment.Center) {
      AppIcon(Ic.Info, null, p.text2, 22.dp)
    }
    Spacer(Modifier.width(14.dp))
    Column(Modifier.weight(1f)) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        T("不能在 App 里导入", 15, p.text, FontWeight.SemiBold)
      }
      T("安卓不让 App 运行后来放进去的程序，内核必须装在安装包里。想换成自己编的，要用源码重新编一个安装包（android/build-app.sh）", 12, p.text2, lineHeight = 18, modifier = Modifier.padding(top = 2.dp))
    }
  }
}
