package com.xycs.vmbench

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.BasicText
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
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

// 控件：开关、分段标签、选项卡、提示条、输入框、弹窗（v147 样稿第 5 节）。带说明的选项组、正在读取条在 Kit.kt。

// ---------------- 开关 ----------------

/**
 * 开关 52×32：关 = 2 的灰边 + 16 圆点，开 = violet 底 + 22 圆点。onChange = null 只画样子（整行可点的 ToggleRow 用）；
 * 不为空时开关自己可点（点击区 52×48）。旁边要写现在的状态（「开 / 关」），ToggleRow 已经写了
 */
@Composable
fun AppSwitch(checked: Boolean, onChange: ((Boolean) -> Unit)?, enabled: Boolean = true, modifier: Modifier = Modifier) {
  val p = LocalPal.current
  val t = animateFloatAsState(if (checked) 1f else 0f, tween(120), label = "sw")
  val visual = @Composable {
    Canvas(Modifier.size(52.dp, 32.dp)) {
      val f = t.value
      val r = CornerRadius(16.dp.toPx())
      if (f < 1f) {
        val w = 2.dp.toPx()
        val edge = (if (enabled) p.edge else p.line).copy(alpha = 1f - f)
        drawRoundRect(edge, Offset(w / 2, w / 2), Size(size.width - w, size.height - w), r, style = Stroke(w))
      }
      if (f > 0f) drawRoundRect(if (enabled) p.violet else p.tonal, cornerRadius = r, alpha = f)
      drawCircle(
        if (!enabled) p.grey else if (checked) p.onViolet else p.edge, (8 + 3 * f).dp.toPx(),
        Offset((16 + 20 * f).dp.toPx(), size.height / 2),
      )
    }
  }
  if (onChange == null) {
    Box(modifier, contentAlignment = Alignment.Center) { visual() }
  } else {
    val src = remember { MutableInteractionSource() }
    Box(
      modifier.size(52.dp, 48.dp).feel(src, enabled, 16.dp).toggleable(checked, src, null, enabled, Role.Switch, onChange),
      contentAlignment = Alignment.Center,
    ) { visual() }
  }
}

/**
 * 一行带开关的设置项（整行可点，读屏当开关）：图标 标题（+副标题） 状态字 开关。leading 是行首的线性图标；badge 是标题后的小标签；
 * on / off 是状态字（剪贴板写「共享 / 不共享」）。最后一行 divider = false。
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
  on: String = "开",
  off: String = "关",
) {
  val p = LocalPal.current
  val src = remember { MutableInteractionSource() }
  val fg = if (enabled) p.ink else p.grey
  RowFrame(
    leading?.let { { AppIcon(it, null, fg, Dim.IconRow) } }, if (sub != null) 64.dp else 56.dp, divider, modifier,
    Modifier.feel(src, enabled, area = true).toggleable(checked, src, null, enabled, Role.Switch, onChange),
  ) {
    RowTitle(title, sub, fg, subTone?.fg(p) ?: p.grey, badge, null)
    Spacer(Modifier.width(12.dp))
    Txt(if (checked) on else off, Ty.Value, p.grey, Modifier.clearAndSetSemantics {})
    Spacer(Modifier.width(10.dp))
    AppSwitch(checked, null, enabled)
  }
}

// ---------------- 分段标签 / 这台的标签页 ----------------

/** 没有说明的选项组（核数、分辨率、深浅）：整体当单选组读；放不下就竖着排。badges 给某一项后面挂东西；height 不再用 */
@Composable
fun SegTabs(
  items: List<String>,
  selected: Int,
  onSelect: (Int) -> Unit,
  enabled: Boolean = true,
  height: Dp = Dim.Touch,
  badges: Map<Int, @Composable () -> Unit> = emptyMap(),
  modifier: Modifier = Modifier,
) = OptionGroup(items.map { Option(it) }, selected, onSelect, modifier, enabled = enabled, badges = badges)

enum class VmTab { Overview, Settings, Root, Logs }

/** 这台虚拟手机的标签：概览 / 设置 / Root / 日志（出错条数挂在「日志」上）。切换是换掉栈顶，返回键不会一层层退 */
@Composable
fun VmTabs(c: VmConfig, current: VmTab) {
  val badge: @Composable () -> Unit = { LiveTick { val n = errorBadge(c); if (n > 0) CountBadge(n) } }
  Box(Modifier.padding(horizontal = Dim.Edge).padding(top = 8.dp, bottom = 4.dp)) {
    SegTabs(listOf("概览", "设置", "Root", "日志"), current.ordinal, { i ->
      if (i != current.ordinal) AppState.replaceTop(
        when (i) {
          0 -> Route.Detail(c.id)
          1 -> Route.VmSettings(c.id)
          2 -> Route.Ksu(c.id)
          else -> Route.Log(c.id)
        },
      )
    }, badges = mapOf(3 to badge))
  }
}

// ---------------- 筛选 / 命令小标签 ----------------

/** 筛选标签（日志页：全部 / 开机步骤 / 出错 N / 历史 N）。看上去 36 高，点击区 44 */
@Composable
fun FilterChipBtn(text: String, selected: Boolean, onClick: () -> Unit, count: Int? = null, countTone: Tone = Tone.Danger) {
  val p = LocalPal.current
  Box(Modifier.heightIn(min = Dim.Touch).selectable(selected, remember { MutableInteractionSource() }, null, true, Role.RadioButton, onClick), contentAlignment = Alignment.Center) {
    Row(
      Modifier.heightIn(min = 36.dp).clip(RoundedCornerShape(18.dp)).background(if (selected) p.selected else p.tonal)
        .border(2.dp, if (selected) p.violet else Color.Transparent, RoundedCornerShape(18.dp)).padding(horizontal = 14.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Txt(text, Ty.Link, if (selected) p.violetText else p.ink)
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
      Modifier.height(if (accentPlus) 36.dp else 32.dp).clip(RoundedCornerShape(18.dp)).background(p.tonal).padding(horizontal = 12.dp),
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

/** 单选卡片（引擎、要复制哪台）：选中 2 的 violet 边、名字变色、右边打勾；content 放卡片下半部分（比如对比块） */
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
  radius: Dp = Dim.RCard,
  subTone: Tone? = null,
  content: (@Composable ColumnScope.() -> Unit)? = null,
  modifier: Modifier = Modifier,
) {
  val p = LocalPal.current
  val shape = RoundedCornerShape(Dim.RCard)
  val src = remember { MutableInteractionSource() }
  Column(
    modifier.padding(horizontal = Dim.Edge).fillMaxWidth()
      .then(if (!enabled) Modifier.semantics { disabled() } else Modifier)
      .feel(src, enabled, Dim.RCard)
      .clip(shape).background(if (selected) p.selected else p.surface).border(2.dp, if (selected) p.violet else Color.Transparent, shape)
      .selectable(selected, src, null, enabled, Role.RadioButton, onClick)
      .padding(16.dp),
  ) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      if (icon != null) {
        AppIcon(icon, null, if (enabled) p.ink else p.grey, Dim.IconRow)
        Spacer(Modifier.width(Dim.IconGap))
      }
      Column(Modifier.weight(1f)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          Txt(title, if (selected) Ty.Note else Ty.Row, if (!enabled) p.grey else if (selected) p.violetText else p.ink, Modifier.weight(1f, fill = false))
          if (badge != null) {
            Spacer(Modifier.width(8.dp))
            Badge(badge, badgeTone ?: Tone.Neutral)
          }
        }
        Txt(sub, Ty.Small, subTone?.fg(p) ?: p.grey)
      }
      if (selected) {
        Spacer(Modifier.width(12.dp))
        AppIcon(Ic.Check, null, p.violetText, Dim.IconRow)
      }
    }
    if (content != null) content()
  }
}

/** 「加一个」的块（新建、导入系统文件、自定义内核）：灰底，和灰按钮一个意思。inset = 左右留 20（放进横向列表时传 false 并自己定宽） */
@Composable
fun DashedCard(
  onClick: (() -> Unit)?,
  radius: Dp = Dim.RCard,
  enabled: Boolean = true,
  modifier: Modifier = Modifier,
  inset: Boolean = true,
  content: @Composable RowScope.() -> Unit,
) {
  val p = LocalPal.current
  Row(
    modifier.then(if (inset) Modifier.padding(horizontal = Dim.Edge).fillMaxWidth() else Modifier)
      .then(if (!enabled) Modifier.semantics { disabled() } else Modifier)
      .tap(onClick, enabled, Role.Button, ring = Dim.RCard)
      .clip(RoundedCornerShape(Dim.RCard)).background(p.tonal)
      .heightIn(min = Dim.Button).padding(horizontal = 16.dp, vertical = 12.dp),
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
 * 提示：一个图标 + 一段话（+ 一个描边按钮）。Box / Pill / NoteCard 是页面上单独一块（surface 底、圆角 20、离边 20）；
 * Strip / InfoBox 放在卡片里（tonal 底、圆角 12）。tone 只管图标，会丢东西、出错的（Danger）字也用红色。
 * highlight 是 text 里要加粗的一段；action = 右边一个小按钮（名字 to 点击）。「删掉以前先说清楚」的那种用 Kit.kt 的 Consequence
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
  val outer = style == CalloutStyle.Box || style == CalloutStyle.Pill || style == CalloutStyle.NoteCard
  val fg = if (tone == Tone.Danger) p.red else if (outer && style != CalloutStyle.Box) p.grey else p.ink
  val body = buildAnnotatedString {
    val i = if (highlight != null) text.indexOf(highlight) else -1
    if (i < 0) append(text) else {
      append(text.substring(0, i))
      withStyle(SpanStyle(color = p.ink, fontWeight = FontWeight.SemiBold)) { append(highlight) }
      append(text.substring(i + highlight!!.length))
    }
  }
  Row(
    modifier.then(if (outer) Modifier.padding(horizontal = Dim.Edge) else Modifier).fillMaxWidth()
      .clip(RoundedCornerShape(if (outer) Dim.RCard else Dim.ROption)).background(if (outer) p.surface else p.tonal)
      .padding(horizontal = if (outer) 16.dp else 12.dp, vertical = if (outer) 14.dp else 10.dp),
    verticalAlignment = if (action != null) Alignment.CenterVertically else Alignment.Top,
  ) {
    if (icon != null) {
      AppIcon(icon, null, tone.fg(p).takeIf { tone != Tone.Neutral } ?: p.ink, if (outer) Dim.IconRow else 18.dp, Modifier.padding(top = if (outer) 0.dp else 1.dp))
      Spacer(Modifier.width(if (outer) 12.dp else 10.dp))
    }
    BasicText(body, Modifier.weight(1f), style = (if (outer) Ty.Body else Ty.Small).style(fg))
    if (action != null) {
      Spacer(Modifier.width(12.dp))
      ChipButton(action.first, action.second)
    }
  }
}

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
 * 输入框：高 56、圆角 16、1 的灰边（正在输入 = 2 的 violet 边）；counter = 右边的字数（「3/24」）；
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
  radius: Dp = Dim.RGroup,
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
        Modifier.fillMaxWidth().heightIn(min = Dim.ButtonBig).clip(shape)
          .background(if (console) p.console else p.card)
          .border(if (focused) 2.dp else 1.dp, if (focused) p.violet else if (console) p.line else p.edge, shape)
          .padding(horizontal = 16.dp, vertical = if (console) 14.dp else 10.dp),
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

/**
 * 全局弹窗：AppState.confirm / alert / ask / choose 都从这里画。离屏边 24、圆角 28、内边 24；长文字可以滚。
 * 「取消」在左边、焦点先落在它上面；会删东西的确认是红边按钮。有 extra 时竖着排：主按钮一行，取消和 extra 一行。点外面和返回键 = 取消
 */
@Composable
fun DialogHost() {
  val d = AppState.dialog ?: return
  var input by remember(d) { mutableStateOf(d.input ?: "") }
  val focus = remember(d) { FocusRequester() }
  LaunchedEffect(d) {
    try {
      focus.requestFocus()
    } catch (e: Exception) {  // 窗口还没准备好，或者没有能拿焦点的，就不聚焦
    }
  }
  val dismiss = { AppState.dialog = null }
  val onScreenPage = AppState.top is Route.Screen
  Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
    val dw = (LocalView.current.parent as? DialogWindowProvider)?.window
    if (dw != null) SideEffect {
      dw.setDimAmount(0.5f)
      // 画面页是沉浸全屏：弹窗是另一个窗口，拿到焦点时系统栏会跟着露出来，所以弹窗窗口也把系统栏藏起来（从边上滑仍可临时露出）
      if (onScreenPage) {
        val ic = WindowCompat.getInsetsController(dw, dw.decorView)
        ic.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        ic.hide(WindowInsetsCompat.Type.systemBars())
      }
    }
    DialogCard(d, input, { input = it }, focus, dismiss)
  }
}

/** 弹窗里那张卡（截图测试也直接画它） */
@Composable
internal fun DialogCard(d: DialogSpec, input: String, onInput: (String) -> Unit, focus: FocusRequester, dismiss: () -> Unit) {
  val p = LocalPal.current
  val shape = RoundedCornerShape(Dim.RDialog)
  Column(
    Modifier.padding(horizontal = 24.dp).widthIn(max = 480.dp).fillMaxWidth().imePadding().navigationBarsPadding()
      .clip(shape).background(p.surface).then(if (p.dark) Modifier.border(1.dp, p.line, shape) else Modifier).padding(24.dp),
  ) {
    Txt(d.title, Ty.DialogTitle, modifier = Modifier.semantics { heading() })
    Column(Modifier.weight(1f, fill = false).heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
      if (d.message != null) Txt(d.message, Ty.Body, p.grey, Modifier.padding(top = 10.dp))
      if (d.input != null) {
        Spacer(Modifier.height(16.dp))
        AppTextField(input, onInput, d.inputHint, focusRequester = focus, onDone = { dismiss(); d.onConfirm(input) })
      }
      if (d.items != null) {
        Spacer(Modifier.height(8.dp))
        d.items.forEachIndexed { i, s ->
          val on = i == d.selected
          Row(
            Modifier.fillMaxWidth().heightIn(min = 52.dp).tap({ dismiss(); d.onPick(i) }, role = Role.RadioButton, area = true).padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Txt(s, if (on) Ty.Note else Ty.Row, if (on) p.violetText else p.ink, Modifier.weight(1f))
            if (on) AppIcon(Ic.Check, "已选", p.violetText, Dim.IconRow)
          }
        }
      }
    }
    Spacer(Modifier.height(24.dp))
    val first = if (d.input == null) Modifier.focusRequester(focus) else Modifier
    val yes = {
      dismiss()
      d.onConfirm(input)
    }
    val yesKind = if (d.danger) PillKind.Danger else PillKind.Primary
    if (d.items != null) {
      PillButton(d.confirm, dismiss, Modifier.fillMaxWidth().then(first), PillKind.Secondary, height = Dim.Button)
    } else if (d.extra != null) {
      PillButton(d.confirm, yes, Modifier.fillMaxWidth(), yesKind, height = Dim.Button)
      Spacer(Modifier.height(12.dp))
      Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        PillButton(d.cancel ?: "取消", dismiss, Modifier.weight(1f).then(first), PillKind.Secondary, height = Dim.Button)
        PillButton(d.extra, {
          dismiss()
          d.onExtra()
        }, Modifier.weight(1f), if (d.extraDanger) PillKind.Danger else PillKind.Secondary, height = Dim.Button)
      }
    } else {
      Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (d.cancel != null) PillButton(d.cancel, dismiss, Modifier.weight(1f).then(first), PillKind.Secondary, height = Dim.Button)
        PillButton(d.confirm, yes, Modifier.weight(1f).then(if (d.cancel == null) first else Modifier), yesKind, height = Dim.Button)
      }
    }
  }
}
