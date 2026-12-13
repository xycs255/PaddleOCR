package com.xycs.vmbench

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.runtime.SideEffect
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.ui.window.DialogProperties

// 新样稿的控件：开关、分段标签、选项卡、提示条、输入框、弹窗。

// ---------------- 开关 ----------------

/**
 * 开关 46×28。开 = 强调色底、深色圆钮在右；关 = 灰底；enabled = false 是「不可用」的样子（「以后」的开关也用它）。
 * onChange = null 只画样子（整行可点的 ToggleRow 用）；不为空时开关自己可点（点击区 52×44）。
 */
@Composable
fun AppSwitch(checked: Boolean, onChange: ((Boolean) -> Unit)?, enabled: Boolean = true, modifier: Modifier = Modifier) {
  val p = LocalPal.current
  val x by animateDpAsState(if (checked) 21.dp else 3.dp, tween(120), label = "sw")
  val track = if (!enabled) p.card2 else if (checked) p.accent else p.switchOff
  val thumb = if (!enabled) p.switchDisabledThumb else if (checked) p.onAccent else p.switchOffThumb
  val tsz = if (enabled) 22.dp else 18.dp
  val visual = @Composable {
    Box(
      Modifier.size(46.dp, 28.dp).clip(RoundedCornerShape(14.dp)).background(track)
        .then(if (!enabled) Modifier.border(1.dp, p.border, RoundedCornerShape(14.dp)) else Modifier),
    ) {
      Box(Modifier.offset(x = x + (22.dp - tsz) / 2, y = (28.dp - tsz) / 2).size(tsz).clip(CircleShape).background(thumb))
    }
  }
  if (onChange == null) {
    Box(modifier, contentAlignment = Alignment.Center) { visual() }
  } else {
    val src = remember { MutableInteractionSource() }
    Box(
      modifier.size(52.dp, Dim.Touch).toggleable(checked, src, null, enabled, Role.Switch, onChange),
      contentAlignment = Alignment.Center,
    ) { visual() }
  }
}

/**
 * 一行带开关的设置项（整行可点，读屏当开关）。leading 是行首的小图标；badge 是标题后的徽章（「Beta」「以后」）；
 * subTone 让说明变色（比如警告）。最后一行 divider = false。
 */
@Composable
fun ToggleRow(
  title: String,
  sub: String? = null,
  checked: Boolean,
  onChange: (Boolean) -> Unit,
  enabled: Boolean = true,
  badge: String? = null,
  leading: ImageVector? = null,
  divider: Boolean = true,
  subTone: Tone? = null,
  modifier: Modifier = Modifier,
) {
  val p = LocalPal.current
  val src = remember { MutableInteractionSource() }
  val line = p.divider
  Row(
    modifier.fillMaxWidth().heightIn(min = 56.dp)
      .toggleable(checked, src, null, enabled, Role.Switch, onChange)
      .then(
        if (divider) Modifier.drawBehind {
          drawLine(line, Offset(18.dp.toPx(), size.height - 0.5f), Offset(size.width, size.height - 0.5f), 1.dp.toPx())
        } else Modifier,
      )
      .padding(horizontal = 18.dp, vertical = 8.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    if (leading != null) {
      AppIcon(leading, null, if (enabled) p.text2 else p.text3, 20.dp)
      Spacer(Modifier.width(14.dp))
    }
    Column(Modifier.weight(1f)) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        T(title, 15, if (enabled) p.text else p.text2, FontWeight.SemiBold, modifier = Modifier.weight(1f, fill = false))
        if (badge != null) {
          Spacer(Modifier.width(8.dp))
          Badge(badge)
        }
      }
      if (sub != null) T(sub, 12, subTone?.fg(p) ?: p.text2, lineHeight = 17, modifier = Modifier.padding(top = 2.dp))
    }
    Spacer(Modifier.width(12.dp))
    AppSwitch(checked, null, enabled)
  }
}

// ---------------- 分段标签 / 这台的标签页 ----------------

/** 分段选择（核数、分辨率、深色模式…）：整体当单选组读；badges 给某一段后面挂徽章 */
@Composable
fun SegTabs(
  items: List<String>,
  selected: Int,
  onSelect: (Int) -> Unit,
  enabled: Boolean = true,
  height: Dp = 48.dp,
  badges: Map<Int, @Composable () -> Unit> = emptyMap(),
  modifier: Modifier = Modifier,
) {
  val p = LocalPal.current
  Row(
    modifier.fillMaxWidth().height(height).clip(RoundedCornerShape(Dim.R14)).background(p.card2).padding(4.dp).selectableGroup(),
    horizontalArrangement = Arrangement.spacedBy(4.dp),
  ) {
    items.forEachIndexed { i, s ->
      val on = i == selected
      val src = remember { MutableInteractionSource() }
      Row(
        Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(Dim.R10))
          .background(if (on) (if (p.dark) p.border else p.card) else Color.Transparent)
          .selectable(on, src, null, enabled, Role.RadioButton) { onSelect(i) }
          .padding(horizontal = 4.dp),
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically,
      ) {
        T(s, 14, if (!enabled) p.text3 else if (on) p.text else p.text2, if (on) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1, align = TextAlign.Center)
        val b = badges[i]
        if (b != null) {
          Spacer(Modifier.width(6.dp))
          b()
        }
      }
    }
  }
}

enum class VmTab { Overview, Settings, Root, Logs }

/** 这台虚拟手机的标签：概览 / 设置 / Root / 日志（出错条数挂在「日志」上）。切换是换掉栈顶，返回键不会一层层退 */
@Composable
fun VmTabs(c: VmConfig, current: VmTab) {
  val badge: @Composable () -> Unit = { LiveTick { val n = errorBadge(c); if (n > 0) CountBadge(n) } }
  Box(Modifier.padding(horizontal = Dim.Gutter).padding(top = 8.dp, bottom = 4.dp)) {
    SegTabs(listOf("概览", "设置", "Root", "日志"), current.ordinal, { i ->
      if (i != current.ordinal) AppState.replaceTop(
        when (i) {
          0 -> Route.Detail(c.id)
          1 -> Route.VmSettings(c.id)
          2 -> Route.Ksu(c.id)
          else -> Route.Log(c.id)
        },
      )
    }, height = 44.dp, badges = mapOf(3 to badge))
  }
}

// ---------------- 筛选 / 命令小标签 ----------------

/** 筛选标签（日志页：全部 / 开机步骤 / 出错 N / 历史 N）。看上去 36 高，点击区 44 */
@Composable
fun FilterChipBtn(text: String, selected: Boolean, onClick: () -> Unit, count: Int? = null, countTone: Tone = Tone.Danger) {
  val p = LocalPal.current
  Box(Modifier.heightIn(min = Dim.Touch).selectable(selected, remember { MutableInteractionSource() }, null, true, Role.RadioButton, onClick), contentAlignment = Alignment.Center) {
    Row(
      Modifier.height(36.dp).clip(RoundedCornerShape(18.dp)).background(if (selected) p.accent else p.card).padding(horizontal = 14.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      T(text, 13, if (selected) p.onAccent else p.text2, if (selected) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1)
      if (count != null) {
        Spacer(Modifier.width(6.dp))
        CountBadge(count, countTone)
      }
    }
  }
}

/** 命令小标签（等宽字，点一下执行 / 追加）；accentPlus = 前面带一个强调色的「+」 */
@Composable
fun CommandChip(text: String, onClick: () -> Unit, accentPlus: Boolean = false) {
  val p = LocalPal.current
  Box(Modifier.heightIn(min = Dim.Touch).tap(onClick, true, Role.Button), contentAlignment = Alignment.Center) {
    Row(
      Modifier.height(if (accentPlus) 36.dp else 32.dp).clip(RoundedCornerShape(18.dp)).background(if (accentPlus) p.card2 else p.card).padding(horizontal = 12.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      if (accentPlus) {
        T("+", 12, p.accentText, FontWeight.SemiBold, mono = true)
        Spacer(Modifier.width(4.dp))
      }
      T(text, 12, p.text2, mono = true, maxLines = 1)
    }
  }
}

// ---------------- 选项卡 / 虚线卡 ----------------

/** 单选卡片（新建时选系统、引擎）：选中 2dp 强调色边，右边是单选圈；content 放卡片下半部分（比如对比块） */
@Composable
fun ChoiceCard(
  title: String,
  sub: String,
  selected: Boolean,
  onClick: () -> Unit,
  enabled: Boolean = true,
  icon: ImageVector? = null,
  iconTone: Tone = Tone.Neutral,
  badge: String? = null,
  badgeTone: Tone? = null,
  radius: Dp = Dim.R22,
  subTone: Tone? = null,
  content: (@Composable ColumnScope.() -> Unit)? = null,
  modifier: Modifier = Modifier,
) {
  val p = LocalPal.current
  val shape = RoundedCornerShape(radius)
  val src = remember { MutableInteractionSource() }
  Column(
    modifier.padding(horizontal = Dim.Gutter).fillMaxWidth()
      .then(if (!enabled) Modifier.alpha(0.6f).semantics { disabled() } else Modifier)
      .clip(shape).background(p.card).border(2.dp, if (selected) p.accent else p.card, shape)
      .selectable(selected, src, null, enabled, Role.RadioButton, onClick)
      .padding(14.dp),
  ) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      if (icon != null) {
        IconTile(icon, iconTone, 40.dp, 13.dp)
        Spacer(Modifier.width(12.dp))
      }
      Column(Modifier.weight(1f)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          T(title, 15, p.text, FontWeight.SemiBold, modifier = Modifier.weight(1f, fill = false))
          if (badge != null) {
            Spacer(Modifier.width(8.dp))
            Badge(badge, badgeTone ?: if (badge == "推荐" || badge == "正在用" || badge == "已下载") Tone.Success else Tone.Accent)
          }
        }
        T(sub, 12, subTone?.fg(p) ?: p.text2, lineHeight = 17, modifier = Modifier.padding(top = 2.dp))
      }
      Spacer(Modifier.width(12.dp))
      // 单选圈：选中 = 2dp 强调色环 + 10dp 圆点；没选 = 2dp 灰环
      Box(
        Modifier.size(22.dp).clip(CircleShape).border(2.dp, if (selected) p.accent else p.dashed, CircleShape),
        contentAlignment = Alignment.Center,
      ) {
        if (selected) Box(Modifier.size(10.dp).clip(CircleShape).background(p.accent))
      }
    }
    if (content != null) content()
  }
}

/** 虚线框的卡片（新建、导入 GSI、自定义内核）；inset = 左右留 12dp（放进横向列表时传 false 并自己定宽） */
@Composable
fun DashedCard(
  onClick: (() -> Unit)?,
  radius: Dp = Dim.R24,
  enabled: Boolean = true,
  modifier: Modifier = Modifier,
  inset: Boolean = true,
  content: @Composable RowScope.() -> Unit,
) {
  val p = LocalPal.current
  val shape = RoundedCornerShape(radius)
  val line = p.dashed
  Row(
    modifier.then(if (inset) Modifier.padding(horizontal = Dim.Gutter).fillMaxWidth() else Modifier)
      .then(if (!enabled) Modifier.alpha(0.6f).semantics { disabled() } else Modifier)
      .tap(onClick, enabled, Role.Button)
      .clip(shape)
      .drawBehind {
        drawRoundRect(
          line, cornerRadius = CornerRadius(radius.toPx()),
          style = Stroke(1.5.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f))),
        )
      }
      .heightIn(min = Dim.Touch).padding(horizontal = 16.dp, vertical = 16.dp),
    verticalAlignment = Alignment.CenterVertically,
    content = content,
  )
}

// ---------------- 提示条 ----------------

enum class CalloutStyle {
  /** 卡片里面的窄条（12 号字，小图标） */
  Strip,
  /** 页面上单独一块的提示框（离边 12dp） */
  Box,
  /** 一行药丸状的说明（离边 12dp） */
  Pill,
  /** 小卡片：图标 + 小字，highlight 的词加粗（离边 12dp） */
  NoteCard,
  /** 卡片里面的淡底说明块 */
  InfoBox,
}

/**
 * 提示：tone 决定颜色（Warn 橙 / Accent 说明 / Success / Danger），style 决定形状。
 * highlight 是 text 里要加粗的一段；action = 右边一个小按钮（名字 to 点击）
 */
@Composable
fun Callout(
  text: String,
  tone: Tone = Tone.Warn,
  icon: ImageVector? = null,
  style: CalloutStyle = CalloutStyle.Strip,
  highlight: String? = null,
  action: Pair<String, () -> Unit>? = null,
  modifier: Modifier = Modifier,
) {
  val p = LocalPal.current
  val fg = tone.fg(p)
  val (bg, textColor, size, radius, iconSize) = when (style) {
    CalloutStyle.Strip -> Spec(tone.bg(p), fg, 12, 14.dp, 14.dp)
    CalloutStyle.Box -> Spec(tone.bg(p), fg, 13, 18.dp, 18.dp)
    CalloutStyle.Pill -> Spec(p.card, p.text2, 13, 21.dp, 16.dp)
    CalloutStyle.NoteCard -> Spec(p.card, p.text2, 12, 22.dp, 16.dp)
    CalloutStyle.InfoBox -> Spec(p.card2, p.text2, 12, 16.dp, 16.dp)
  }
  val iconTint = if (style == CalloutStyle.Pill) p.accentText else fg
  val pad = when (style) {
    CalloutStyle.Strip -> androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 10.dp)
    CalloutStyle.Box -> androidx.compose.foundation.layout.PaddingValues(horizontal = 14.dp, vertical = 12.dp)
    CalloutStyle.Pill -> androidx.compose.foundation.layout.PaddingValues(horizontal = 14.dp, vertical = 10.dp)
    CalloutStyle.NoteCard -> androidx.compose.foundation.layout.PaddingValues(horizontal = 18.dp, vertical = 14.dp)
    CalloutStyle.InfoBox -> androidx.compose.foundation.layout.PaddingValues(horizontal = 14.dp, vertical = 12.dp)
  }
  val outer = style == CalloutStyle.Box || style == CalloutStyle.Pill || style == CalloutStyle.NoteCard
  val body = buildAnnotatedString {
    val i = if (highlight != null) text.indexOf(highlight) else -1
    if (i < 0) append(text) else {
      append(text.substring(0, i))
      withStyle(SpanStyle(color = p.text, fontWeight = FontWeight.Medium)) { append(highlight) }
      append(text.substring(i + highlight!!.length))
    }
  }
  Row(
    modifier.then(if (outer) Modifier.padding(horizontal = Dim.Gutter) else Modifier).fillMaxWidth()
      .heightIn(min = if (style == CalloutStyle.Pill) 42.dp else 0.dp)
      .clip(RoundedCornerShape(radius)).background(bg).padding(pad),
    verticalAlignment = if (style == CalloutStyle.Pill) Alignment.CenterVertically else Alignment.Top,
  ) {
    if (icon != null) {
      AppIcon(icon, null, iconTint, iconSize, Modifier.padding(top = if (style == CalloutStyle.Pill) 0.dp else 2.dp))
      Spacer(Modifier.width(10.dp))
    }
    TRich(body, size, textColor, Modifier.weight(1f).padding(vertical = if (action != null) 6.dp else 0.dp), if (style == CalloutStyle.InfoBox) 1.55f else 1.5f)
    if (action != null) {
      Spacer(Modifier.width(8.dp))
      ChipButton(action.first, action.second, fg, if (tone == Tone.Warn || tone == Tone.Danger) p.card else p.accentSoft)
    }
  }
}

private data class Spec(val bg: Color, val fg: Color, val size: Int, val radius: Dp, val iconSize: Dp)

/** 同址模式要先停用「子进程限制」：选了同址模式又没停用时才出现 */
@Composable
fun PhantomLimitCallout() {
  AppState.tick  // 自己读 tick：从开发者选项回来、换了模式都重新判断
  if (engine.runMode() == 1 && phantomLimitOff() == false)
    Callout("同址模式要先停用子进程限制，不然开不了机", Tone.Warn, Ic.Warn, CalloutStyle.Box,
      action = "去打开" to { AppState.host.openDevSettings() })
}

// ---------------- 输入框 ----------------

/**
 * 输入框：高 54、圆角 18、1.5dp 边（选中变强调色）；counter = 右边的字数（「3/24」）；
 * console = 终端 / 内核参数那种深底等宽多行框（minLines 定高度）
 */
@Composable
fun AppTextField(
  value: String,
  onChange: (String) -> Unit,
  hint: String = "",
  counter: String? = null,
  mono: Boolean = false,
  minLines: Int = 1,
  console: Boolean = false,
  radius: Dp = Dim.R18,
  keyboard: KeyboardOptions? = null,
  onDone: (() -> Unit)? = null,
  enabled: Boolean = true,
  modifier: Modifier = Modifier,
  focusRequester: FocusRequester? = null,
) {
  val p = LocalPal.current
  val src = remember { MutableInteractionSource() }
  val focused by src.collectIsFocusedAsState()
  val shape = RoundedCornerShape(radius)
  val useMono = mono || console
  val style = TextStyle(
    color = if (console) p.consoleText else p.text, fontSize = if (console) 13.sp else 16.sp, fontWeight = FontWeight.Normal,
    fontFamily = if (useMono) Mono else androidx.compose.ui.text.font.FontFamily.Default,
    lineHeight = if (console) 21.sp else 22.sp,
  )
  val single = minLines <= 1 && !console
  val kb = (keyboard ?: KeyboardOptions.Default).let { if (onDone != null) it.copy(imeAction = ImeAction.Done) else it }
  BasicTextField(
    value = value, onValueChange = onChange, enabled = enabled, textStyle = style,
    keyboardOptions = kb, keyboardActions = KeyboardActions(onDone = { onDone?.invoke() }),
    singleLine = single, minLines = minLines, cursorBrush = SolidColor(p.accent), interactionSource = src,
    modifier = modifier.fillMaxWidth().then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier),
    decorationBox = { inner ->
      Row(
        Modifier.fillMaxWidth().heightIn(min = if (console) 54.dp else 54.dp).clip(shape)
          .background(if (console) p.console else p.card)
          .border(if (console) 1.dp else 1.5.dp, if (focused) p.accent else if (console) p.consoleBorder else p.border, shape)
          .padding(horizontal = 18.dp, vertical = if (console) 14.dp else 10.dp),
        verticalAlignment = if (single) Alignment.CenterVertically else Alignment.Top,
      ) {
        Box(Modifier.weight(1f)) {
          if (value.isEmpty() && hint.isNotEmpty()) T(hint, if (console) 13 else 16, p.text3, mono = useMono, maxLines = 1)
          inner()
        }
        if (counter != null) {
          Spacer(Modifier.width(10.dp))
          T(counter, 12, p.text3, mono = true, maxLines = 1)
        }
      }
    },
  )
}

// ---------------- 弹窗（确认 / 提示 / 输入 / 选一项） ----------------

/** 全局弹窗：AppState.confirm / alert / ask / choose 都从这里画。居中卡片、圆角 28；长文字可以滚 */
@Composable
fun DialogHost() {
  val d = AppState.dialog ?: return
  val p = LocalPal.current
  var input by remember(d) { mutableStateOf(d.input ?: "") }
  val focus = remember(d) { FocusRequester() }
  if (d.input != null) LaunchedEffect(d) {
    try {
      focus.requestFocus()
    } catch (e: Exception) {  // 窗口还没准备好就不聚焦
    }
  }
  val dismiss = { AppState.dialog = null }
  val onScreenPage = AppState.top is Route.Screen
  Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
    // 画面页是沉浸全屏：弹窗是另一个窗口，拿到焦点时系统栏会跟着露出来，所以弹窗窗口也把系统栏藏起来（从边上滑仍可临时露出）
    if (onScreenPage) {
      val dw = (LocalView.current.parent as? DialogWindowProvider)?.window
      if (dw != null) SideEffect {
        val ic = WindowCompat.getInsetsController(dw, dw.decorView)
        ic.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        ic.hide(WindowInsetsCompat.Type.systemBars())
      }
    }
    Column(
      Modifier.padding(horizontal = 28.dp).fillMaxWidth().imePadding().navigationBarsPadding()
        .clip(RoundedCornerShape(Dim.R28)).background(p.card).border(1.dp, p.border, RoundedCornerShape(Dim.R28)).padding(20.dp),
    ) {
      T(d.title, 17, p.text, FontWeight.Bold, lineHeight = 24)
      Column(Modifier.weight(1f, fill = false).heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
        if (d.message != null) T(d.message, 13, p.text2, lineHeight = 20, modifier = Modifier.padding(top = 8.dp))
        if (d.input != null) {
          Spacer(Modifier.height(14.dp))
          AppTextField(input, { input = it }, d.inputHint, focusRequester = focus, onDone = { dismiss(); d.onConfirm(input) })
        }
        if (d.items != null) {
          Spacer(Modifier.height(8.dp))
          d.items.forEachIndexed { i, s ->
            val on = i == d.selected
            Row(
              Modifier.fillMaxWidth().heightIn(min = 52.dp)
                .clickable(role = Role.RadioButton, onClick = { dismiss(); d.onPick(i) })
                .padding(horizontal = 4.dp, vertical = 8.dp),
              verticalAlignment = Alignment.CenterVertically,
            ) {
              T(s, 15, if (on) p.accentText else p.text, if (on) FontWeight.SemiBold else FontWeight.Normal, modifier = Modifier.weight(1f))
              if (on) AppIcon(Ic.Check, "已选", p.accentText, 20.dp)
            }
          }
        }
      }
      Spacer(Modifier.height(18.dp))
      if (d.items != null) {
        PillButton(d.confirm, dismiss, Modifier.fillMaxWidth(), PillKind.Secondary, height = 48.dp)
      } else {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
          if (d.cancel != null) PillButton(d.cancel, dismiss, Modifier.weight(1f), PillKind.Secondary, height = 48.dp)
          PillButton(d.confirm, {
            dismiss()
            d.onConfirm(input)
          }, Modifier.weight(1f), if (d.danger) PillKind.Danger else PillKind.Primary, height = 48.dp)
        }
      }
    }
  }
}
