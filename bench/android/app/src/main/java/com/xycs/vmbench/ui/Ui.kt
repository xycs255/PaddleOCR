package com.xycs.vmbench

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.extra.SuperArrow
import top.yukonga.miuix.kmp.extra.SuperDialog
import top.yukonga.miuix.kmp.extra.SuperDropdown
import top.yukonga.miuix.kmp.extra.SuperSwitch
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.darkColorScheme
import top.yukonga.miuix.kmp.theme.lightColorScheme
import top.yukonga.miuix.kmp.utils.overScrollVertical

// ---------------- 配色（样稿：miuix 浅色 / 深色） ----------------

class Pal(val dark: Boolean) {
  val bg = if (dark) Color(0xFF000000) else Color(0xFFF7F7F7)
  val card = if (dark) Color(0xFF242424) else Color(0xFFFFFFFF)
  val text = if (dark) Color(0xFFF2F2F2) else Color(0xFF000000)
  val text2 = if (dark) Color(0xFF9AA0AA) else Color(0xFF6B7080)
  val primary = if (dark) Color(0xFF277AF7) else Color(0xFF3482FF)
  val primaryText = if (dark) Color(0xFF8DB8FF) else Color(0xFF2B6FE0)
  val primarySoft = if (dark) Color(0xFF1A2B47) else Color(0xFFE8F1FF)
  val btn2 = if (dark) Color(0xFF333333) else Color(0xFFF0F0F0)
  val danger = if (dark) Color(0xFFFF6B6B) else Color(0xFFC62828)
  val dangerSoft = if (dark) Color(0xFF3A1E1E) else Color(0xFFFDECEC)
  val green = if (dark) Color(0xFF4CD07D) else Color(0xFF1A8A4C)
  val greenSoft = if (dark) Color(0xFF173322) else Color(0xFFE3F6EA)
  val orange = if (dark) Color(0xFFFFB454) else Color(0xFFB35E00)
  val orangeSoft = if (dark) Color(0xFF3A2A12) else Color(0xFFFFF1DD)
  val line = if (dark) Color(0xFF333333) else Color(0xFFECEDF0)
  val term = Color(0xFF14171C)
  val termText = Color(0xFFD5DAE3)
}

val LocalPal = staticCompositionLocalOf { Pal(false) }

@Composable
fun AppTheme(dark: Boolean, content: @Composable () -> Unit) {
  val pal = remember(dark) { Pal(dark) }
  val colors = if (dark) darkColorScheme() else lightColorScheme()
  MiuixTheme(colors = colors) {
    CompositionLocalProvider(LocalPal provides pal) { content() }
  }
}

// ---------------- 页面和导航 ----------------

sealed interface Route {
  data object Home : Route
  data object Welcome : Route
  data object Preparing : Route
  data object NewSystem : Route
  data object NewHardware : Route
  data class Detail(val id: String) : Route
  data class Screen(val id: String) : Route
  data class VmSettings(val id: String) : Route
  data class Ksu(val id: String) : Route
  data class Log(val id: String) : Route
  data class LogFile(val id: String, val path: String) : Route
  data object AppSettings : Route
  data object Storage : Route
  data object Developer : Route
  data object Bench : Route
  data object Help : Route
}

/** 手机这边的事（选文件、分享、重开 App……），VmActivity 实现 */
interface Host {
  fun pick(mimes: Array<String>, cb: (android.net.Uri) -> Unit)
  fun share(text: String, title: String)
  fun copy(text: String)
  /** 把文字存成手机 Download 里的一个文件，返回它的 Uri；存不了（安卓 10 以下、不让写）返回 null 并提示。哪个线程调都行。 */
  fun saveText(name: String, text: String): android.net.Uri?
  /** 同上，内容由 write 往流里写（大文件用，放后台线程调） */
  fun saveFile(name: String, write: (java.io.OutputStream) -> Unit): android.net.Uri?
  /** 用系统分享把 saveText / saveFile 存的文件发出去 */
  fun shareFile(uri: android.net.Uri, title: String)
  fun toast(msg: String)
  fun relaunch(bootId: String?)
  fun openUrl(url: String)
  fun requestNotifications()
  fun openDevSettings()
  fun screenshot(view: android.view.View?)
  fun setLandscape(on: Boolean?)
}

class DialogSpec(
  val title: String,
  val message: String? = null,
  val confirm: String = "确定",
  val danger: Boolean = false,
  val cancel: String? = "取消",
  val input: String? = null,
  val inputHint: String = "",
  val onConfirm: (String) -> Unit = {},
)

/** 全局的界面状态：页面栈、弹窗；tick 每次虚拟机状态变化 +1（读它的界面会跟着重画） */
object AppState {
  var tick by mutableIntStateOf(0)
  val stack = mutableStateListOf<Route>(Route.Home)
  var dialog by mutableStateOf<DialogSpec?>(null)
  lateinit var host: Host
  val draft = Draft()

  val top: Route get() = stack.last()

  fun go(r: Route) {
    stack.add(r)
  }

  fun back() {
    if (stack.size > 1) stack.removeAt(stack.lastIndex)
  }

  /** 回到首页，再打开 r（比如新建完进详情） */
  fun reset(vararg r: Route) {
    stack.clear()
    stack.add(Route.Home)
    stack.addAll(r)
  }

  fun refresh() {
    tick++
  }

  fun confirm(title: String, message: String?, confirm: String = "确定", danger: Boolean = false, onYes: () -> Unit) {
    dialog = DialogSpec(title, message, confirm, danger, onConfirm = { onYes() })
  }

  fun alert(title: String, message: String) {
    dialog = DialogSpec(title, message, "知道了", cancel = null)
  }

  fun ask(title: String, initial: String, hint: String = "", message: String? = null, onOk: (String) -> Unit) {
    dialog = DialogSpec(title, message, "保存", input = initial, inputHint = hint, onConfirm = onOk)
  }
}

/** 新建时的草稿 */
class Draft {
  var name by mutableStateOf("")
  var system by mutableStateOf(VmConfig.STOCK)
  var cloneFrom by mutableStateOf<String?>(null)
  var cpus by mutableIntStateOf(4)
  var memMb by mutableIntStateOf(0)
  var res by mutableIntStateOf(0)
  var dpi by mutableIntStateOf(0)
  var root by mutableStateOf(VmConfig.ROOT_OFFICIAL)
  var net by mutableStateOf(true)

  fun reset(store: VmStore) {
    name = store.freeName("虚拟手机")
    system = VmConfig.STOCK
    cloneFrom = null
    cpus = minOf(4, VmStore.maxCpus())
    memMb = 0
    res = 0
    dpi = 0
    root = VmConfig.ROOT_OFFICIAL
    net = true
  }
}

// ---------------- 通用控件 ----------------

/** 一页：大标题（往上滑收成小标题）+ 返回 + 右上角按钮 + 一列内容 */
@Composable
fun Page(
  title: String,
  onBack: (() -> Unit)? = { AppState.back() },
  actions: @Composable RowScope.() -> Unit = {},
  bottom: @Composable () -> Unit = {},
  listState: androidx.compose.foundation.lazy.LazyListState = androidx.compose.foundation.lazy.rememberLazyListState(),
  content: LazyListScope.() -> Unit,
) {
  val pal = LocalPal.current
  val sb = MiuixScrollBehavior()
  Scaffold(
    containerColor = pal.bg,
    topBar = {
      TopAppBar(
        title = title,
        color = pal.bg,
        scrollBehavior = sb,
        navigationIcon = {
          if (onBack != null)
            IconButton(onClick = onBack, modifier = Modifier.padding(start = 12.dp)) {
              Icon(Ic.Back, contentDescription = "返回", tint = pal.text)
            }
        },
        actions = actions,
      )
    },
    bottomBar = bottom,
  ) { pad ->
    LazyColumn(
      state = listState,
      modifier = Modifier.fillMaxSize().overScrollVertical().nestedScroll(sb.nestedScrollConnection),
      contentPadding = PaddingValues(top = pad.calculateTopPadding(), bottom = pad.calculateBottomPadding() + 24.dp),
    ) {
      content()
    }
  }
}

@Composable
fun TopAction(icon: ImageVector, desc: String, onClick: () -> Unit) {
  IconButton(onClick = onClick, modifier = Modifier.padding(end = 8.dp)) {
    Icon(icon, contentDescription = desc, tint = LocalPal.current.text)
  }
}

fun LazyListScope.section(title: String) {
  item(key = "sec-$title") { SmallTitle(title, modifier = Modifier.padding(top = 6.dp)) }
}

fun LazyListScope.card(key: String? = null, content: @Composable ColumnScope.() -> Unit) {
  item(key = key) {
    AppState.tick  // 虚拟机状态一变就重画
    CardBox(content = content)
  }
}

/** 跟着虚拟机状态重画的一项 */
fun LazyListScope.live(key: String? = null, content: @Composable () -> Unit) {
  item(key = key) {
    AppState.tick
    content()
  }
}

/** 整个 App 一个引擎（VmActivity.onCreate 里设） */
lateinit var engine: VmEngine
val store: VmStore get() = engine.store

@Composable
fun CardBox(modifier: Modifier = Modifier, padding: Dp = 0.dp, onClick: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
  val pal = LocalPal.current
  Card(
    modifier = modifier.padding(horizontal = 12.dp).padding(bottom = 12.dp).fillMaxWidth()
      .then(if (onClick != null) Modifier.clip(RoundedCornerShape(16.dp)).clickable(onClick = onClick) else Modifier),
    colors = top.yukonga.miuix.kmp.basic.CardDefaults.defaultColors(color = pal.card),
    insideMargin = PaddingValues(padding),
    content = content,
  )
}

/** 带箭头的一行：标题、说明、右边的值 */
@Composable
fun ArrowRow(
  title: String,
  summary: String? = null,
  value: String? = null,
  icon: ImageVector? = null,
  enabled: Boolean = true,
  danger: Boolean = false,
  onClick: () -> Unit,
) {
  val pal = LocalPal.current
  SuperArrow(
    title = title,
    summary = summary,
    enabled = enabled,
    titleColor = top.yukonga.miuix.kmp.basic.BasicComponentDefaults.titleColor(color = if (danger) pal.danger else pal.text),
    startAction = icon?.let { { RowIcon(it) } },
    endActions = {
      if (value != null) Text(value, fontSize = 14.sp, color = pal.text2, maxLines = 1, overflow = TextOverflow.Ellipsis,
        modifier = Modifier.padding(end = 6.dp).widthIn(max = 170.dp))
    },
    onClick = onClick,
  )
}

@Composable
fun RowIcon(icon: ImageVector, tint: Color = LocalPal.current.primary, bg: Color = LocalPal.current.primarySoft) {
  Box(Modifier.padding(end = 12.dp).size(36.dp).clip(RoundedCornerShape(10.dp)).background(bg), contentAlignment = Alignment.Center) {
    Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(20.dp))
  }
}

@Composable
fun SwitchRow(title: String, summary: String? = null, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
  SuperSwitch(checked = checked, onCheckedChange = onChange, title = title, summary = summary, enabled = enabled)
}

@Composable
fun ChoiceRow(title: String, summary: String? = null, items: List<String>, selected: Int, enabled: Boolean = true, onSelect: (Int) -> Unit) {
  SuperDropdown(items = items, selectedIndex = selected.coerceIn(0, maxOf(0, items.size - 1)), title = title, summary = summary,
    enabled = enabled, onSelectedIndexChange = onSelect)
}

/** 一行纯文字：左标题右值 */
@Composable
fun InfoRow(title: String, value: String, valueColor: Color = LocalPal.current.text, sub: String? = null) {
  val pal = LocalPal.current
  Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.Top) {
    Text(title, fontSize = 15.sp, color = pal.text2, modifier = Modifier.width(96.dp))
    Column(Modifier.weight(1f)) {
      Text(value, fontSize = 15.sp, color = valueColor)
      if (sub != null) Text(sub, fontSize = 12.sp, color = pal.text2, modifier = Modifier.padding(top = 2.dp))
    }
  }
}

@Composable
fun Note(text: String, modifier: Modifier = Modifier) {
  Text(text, fontSize = 13.sp, color = LocalPal.current.text2, lineHeight = 19.sp,
    modifier = modifier.padding(horizontal = 28.dp, vertical = 6.dp))
}

/** 提示条：图标 + 文字（橙色 = 注意，蓝 = 说明，绿 = 好） */
@Composable
fun Banner(text: String, kind: Int = 0, action: String? = null, onAction: (() -> Unit)? = null) {
  val pal = LocalPal.current
  val (fg, bg) = when (kind) {
    1 -> pal.orange to pal.orangeSoft
    2 -> pal.green to pal.greenSoft
    3 -> pal.danger to pal.dangerSoft
    else -> pal.primaryText to pal.primarySoft
  }
  Row(
    Modifier.padding(horizontal = 12.dp).padding(bottom = 12.dp).fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(bg)
      .padding(horizontal = 14.dp, vertical = 12.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Icon(if (kind == 2) Ic.Check else if (kind == 0) Ic.Info else Ic.Warn, null, tint = fg, modifier = Modifier.size(20.dp))
    Text(text, fontSize = 14.sp, color = fg, lineHeight = 20.sp, modifier = Modifier.weight(1f).padding(horizontal = 10.dp))
    if (action != null && onAction != null) SmallBtn(action, onAction, color = fg, bg = pal.card)
  }
}

@Composable
fun Chip(text: String, fg: Color = LocalPal.current.text2, bg: Color = LocalPal.current.btn2) {
  Text(text, fontSize = 12.sp, color = fg, maxLines = 1,
    modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(bg).padding(horizontal = 8.dp, vertical = 3.dp))
}

@Composable
fun Dot(color: Color, size: Dp = 8.dp) {
  Box(Modifier.size(size).clip(RoundedCornerShape(50)).background(color))
}

/** 大按钮：kind 0 = 主色，1 = 次要（灰底），2 = 危险（红字） */
@Composable
fun Btn(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, kind: Int = 0, enabled: Boolean = true, height: Dp = 50.dp) {
  val pal = LocalPal.current
  val colors = when (kind) {
    0 -> ButtonDefaults.textButtonColors(color = pal.primary, textColor = Color.White,
      disabledColor = pal.primary.copy(alpha = 0.4f), disabledTextColor = Color.White.copy(alpha = 0.8f))
    2 -> ButtonDefaults.textButtonColors(color = pal.btn2, textColor = pal.danger, disabledColor = pal.btn2,
      disabledTextColor = pal.danger.copy(alpha = 0.4f))
    3 -> ButtonDefaults.textButtonColors(color = pal.card, textColor = pal.text, disabledColor = pal.card,
      disabledTextColor = pal.text2)
    else -> ButtonDefaults.textButtonColors(color = pal.btn2, textColor = pal.text, disabledColor = pal.btn2,
      disabledTextColor = pal.text2.copy(alpha = 0.6f))
  }
  TextButton(text = text, onClick = onClick, modifier = modifier.heightIn(min = height), enabled = enabled, colors = colors,
    cornerRadius = 16.dp)
}

@Composable
fun SmallBtn(text: String, onClick: () -> Unit, color: Color = LocalPal.current.primaryText, bg: Color = LocalPal.current.btn2,
  enabled: Boolean = true) {
  Text(text, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = if (enabled) color else color.copy(alpha = 0.4f),
    modifier = Modifier.clip(RoundedCornerShape(12.dp)).background(bg).clickable(enabled = enabled, onClick = onClick)
      .padding(horizontal = 14.dp, vertical = 8.dp))
}

/** 分段选择（核数、分辨率） */
@Composable
fun Segmented(items: List<String>, selected: Int, enabled: Boolean = true, onSelect: (Int) -> Unit) {
  val pal = LocalPal.current
  Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(pal.btn2).padding(3.dp),
    horizontalArrangement = Arrangement.spacedBy(3.dp)) {
    items.forEachIndexed { i, s ->
      val on = i == selected
      Box(
        Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).background(if (on) pal.card else Color.Transparent)
          .clickable(enabled = enabled) { onSelect(i) }.padding(vertical = 8.dp),
        contentAlignment = Alignment.Center,
      ) {
        Text(s, fontSize = 13.sp, fontWeight = if (on) FontWeight.Medium else FontWeight.Normal, maxLines = 1,
          color = if (!enabled) pal.text2.copy(alpha = 0.5f) else if (on) pal.primaryText else pal.text2)
      }
    }
  }
}

/** 单选卡片（系统、Root） */
@Composable
fun OptionCard(title: String, summary: String, selected: Boolean, enabled: Boolean = true, badge: String? = null,
  icon: ImageVector? = null, onClick: () -> Unit) {
  val pal = LocalPal.current
  Row(
    Modifier.padding(horizontal = 12.dp).padding(bottom = 10.dp).fillMaxWidth().clip(RoundedCornerShape(16.dp))
      .background(pal.card)
      .border(if (selected) 2.dp else 0.dp, if (selected) pal.primary else Color.Transparent, RoundedCornerShape(16.dp))
      .clickable(enabled = enabled, onClick = onClick).padding(16.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    if (icon != null) RowIcon(icon)
    Column(Modifier.weight(1f)) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Text(title, fontSize = 16.sp, fontWeight = FontWeight.Medium, color = if (enabled) pal.text else pal.text2)
        if (badge != null) {
          Spacer(Modifier.width(8.dp))
          Chip(badge, pal.green, pal.greenSoft)
        }
      }
      Text(summary, fontSize = 13.sp, color = pal.text2, lineHeight = 18.sp, modifier = Modifier.padding(top = 3.dp))
    }
    if (selected) Icon(Ic.Check, null, tint = pal.primary, modifier = Modifier.padding(start = 8.dp).size(22.dp))
  }
}

/** 全局弹窗（确认 / 提示 / 输入） */
@Composable
fun DialogHost() {
  val d = AppState.dialog ?: return
  val pal = LocalPal.current
  var input by remember(d) { mutableStateOf(d.input ?: "") }
  SuperDialog(show = true, title = d.title, summary = d.message, onDismissRequest = { AppState.dialog = null }) {
    if (d.input != null) {
      TextField(value = input, onValueChange = { input = it }, label = d.inputHint, useLabelAsPlaceholder = true,
        modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp))
    }
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
      if (d.cancel != null) Btn(d.cancel, { AppState.dialog = null }, Modifier.weight(1f), kind = 1, height = 46.dp)
      Btn(d.confirm, {
        AppState.dialog = null
        d.onConfirm(input)
      }, Modifier.weight(1f), kind = if (d.danger) 2 else 0, height = 46.dp)
    }
  }
}

@Composable
fun Gap(h: Dp) = Spacer(Modifier.height(h))
