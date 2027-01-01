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
import android.view.WindowManager
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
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
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.style.TextOverflow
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
 * 开关 49×28：圆点 20，离边 4。onChange = null 只画样子（整行可点的 [SwitchRow] 用）；不为空时开关自己可点（点击区 52×48）
 */
@Composable
fun AppSwitch(checked: Boolean, onChange: ((Boolean) -> Unit)?, enabled: Boolean = true, modifier: Modifier = Modifier) {
  val p = LocalPal.current
  val t = animateFloatAsState(if (checked) 1f else 0f, tween(Motion.SWITCH), label = "sw")
  val visual = @Composable {
    Canvas(Modifier.size(49.dp, 28.dp)) {
      val f = t.value
      val r = CornerRadius(14.dp.toPx())
      val a = if (enabled) 1f else 0.45f
      if (f < 1f) drawRoundRect(p.track, cornerRadius = r, alpha = (1f - f) * a)
      if (f > 0f) drawRoundRect(p.accent, cornerRadius = r, alpha = f * a)
      val at = Offset((14 + 21 * f).dp.toPx(), size.height / 2)
      drawCircle(Color.Black, 11.dp.toPx(), at.copy(y = at.y + 0.5.dp.toPx()), alpha = 0.06f * a)
      drawCircle(Color.White, 10.dp.toPx(), at, alpha = a)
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

// ---------------- 输入框 ----------------

/**
 * 输入框：高 52、圆角 22、灰底（正在输入时多一圈 2 的主题色边）；counter = 右边的字数（「3/24」）；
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
    color = if (console) p.onConsole else p.ink, fontSize = if (console) 13.sp else 16.sp, fontWeight = FontWeight.Normal,
    fontFamily = if (useMono) Mono else androidx.compose.ui.text.font.FontFamily.Default,
    lineHeight = if (console) 21.sp else 22.sp,
  )
  val single = minLines <= 1 && !console
  val kb = (keyboard ?: KeyboardOptions.Default).let { if (onDone != null) it.copy(imeAction = ImeAction.Done) else it }
  BasicTextField(
    value = value, onValueChange = onChange, enabled = enabled, textStyle = style,
    keyboardOptions = kb, keyboardActions = KeyboardActions(onDone = { onDone?.invoke() }),
    singleLine = single, minLines = minLines, cursorBrush = SolidColor(if (console) p.onConsole else p.accent), interactionSource = src,
    modifier = modifier.fillMaxWidth().then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier),
    decorationBox = { inner ->
      Row(
        Modifier.fillMaxWidth().heightIn(min = Dim.ButtonBig).clip(shape)
          .background(if (console) p.console else p.track)
          .border(2.dp, if (focused) p.accent else Color.Transparent, shape)
          .padding(horizontal = 16.dp, vertical = if (console) 14.dp else 10.dp),
        verticalAlignment = if (single) Alignment.CenterVertically else Alignment.Top,
      ) {
        Box(Modifier.weight(1f)) {
          if (value.isEmpty() && hint.isNotEmpty()) {
            if (useMono) CodeText(hint, if (console) 13 else 16, if (console) p.onScreen else p.grey, maxLines = 1) else BasicText(hint, style = style.copy(color = p.grey), maxLines = 1, overflow = TextOverflow.Ellipsis)
          }
          inner()
        }
        if (counter != null) {
          Spacer(Modifier.width(10.dp))
          Txt(counter, Ty.Tiny, p.grey, maxLines = 1)
        }
      }
    },
  )
}

// ---------------- 弹窗（确认 / 提示 / 输入 / 选一项） ----------------

/**
 * 全局弹窗：AppState.confirm / alert / ask / choose 都从这里画。离屏边 24、圆角 28、内边 24；长文字可以滚。
 * 「取消」在左边、焦点先落在它上面；会删东西的确认是红字。有 extra 时竖着排：主按钮一行，取消和 extra 一行。点外面和返回键 = 取消
 */
@Composable
fun DialogHost() {
  val still = rememberReduceMotion()
  val now = AppState.dialog
  // 关了以后先淡掉再真的没有，淡的时候还画刚才那个；接着弹下一个时遮罩不闪
  var last by remember { mutableStateOf<DialogSpec?>(null) }
  if (now != null) last = now else if (still) last = null
  val d = now ?: last ?: return
  var input by remember(d) { mutableStateOf(d.input ?: "") }
  val focus = remember(d) { FocusRequester() }
  LaunchedEffect(d) {
    try {
      focus.requestFocus()
    } catch (e: Exception) {  // 窗口还没准备好，或者没有能拿焦点的，就不聚焦
    }
  }
  val dismiss = { if (AppState.dialog === d) AppState.dialog = null }
  val onScreenPage = AppState.top is Route.Screen
  Dialog(onDismissRequest = { dismiss(); d.onCancel() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
    val dw = (LocalView.current.parent as? DialogWindowProvider)?.window
    val a = remember { Animatable(if (still) 1f else 0f) }
    LaunchedEffect(now == null, still) {
      if (now != null) a.animateTo(1f, Motion.spec(Motion.DIALOG_IN, still))
      else {
        a.animateTo(0f, Motion.spec(Motion.DIALOG_OUT, still, LinearEasing))
        if (AppState.dialog == null) last = null
      }
    }
    if (dw != null) SideEffect {
      dw.setWindowAnimations(0)  // 进出自己画，不要系统主题里的那一套
      // 压暗只设一次，窗口没了它跟着没：每一帧都改窗口属性要和系统来回一趟，虚拟机忙的时候会掉帧
      if (dw.attributes.dimAmount != SCRIM) dw.setDimAmount(SCRIM)
      // 正在淡掉：手指和按键都给下面的页面
      val off = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
      if (now == null) dw.addFlags(off) else dw.clearFlags(off)
      // 画面页是沉浸全屏：弹窗是另一个窗口，拿到焦点时系统栏会跟着露出来，所以弹窗窗口也把系统栏藏起来（从边上滑仍可临时露出）
      if (onScreenPage) {
        val ic = WindowCompat.getInsetsController(dw, dw.decorView)
        ic.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        ic.hide(WindowInsetsCompat.Type.systemBars())
      }
    }
    Box(Modifier.graphicsLayer {
      alpha = a.value
      // 关的时候只淡，不缩
      val s = if (now == null) 1f else 0.96f + 0.04f * a.value
      scaleX = s
      scaleY = s
    }) { DialogCard(d, input, { input = it }, focus, dismiss) }
  }
}

/** 弹窗后面压暗多少 */
private const val SCRIM = 0.5f

/** 弹窗里那张卡（截图测试也直接画它） */
@Composable
internal fun DialogCard(d: DialogSpec, input: String, onInput: (String) -> Unit, focus: FocusRequester, dismiss: () -> Unit) {
  val p = LocalPal.current
  val shape = RoundedCornerShape(Dim.RDialog)
  Column(
    Modifier.padding(horizontal = 24.dp).widthIn(max = 480.dp).fillMaxWidth().imePadding().navigationBarsPadding()
      .clip(shape).background(p.sheet.copy(alpha = 1f)).then(if (p.dark) Modifier.border(1.dp, p.rim, shape) else Modifier).padding(24.dp),
  ) {
    Txt(d.title, Ty.Name, modifier = Modifier.semantics { heading() })
    Column(Modifier.weight(1f, fill = false).heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
      if (d.message != null) Txt(d.message, Ty.Body, p.grey, Modifier.padding(top = 10.dp))
      if (d.input != null) {
        Spacer(Modifier.height(16.dp))
        AppTextField(input, onInput, d.inputHint, focusRequester = focus, onDone = { dismiss(); d.onConfirm(input) })
      }
      if (d.check != null) CompositionLocalProvider(LocalRowInset provides 0.dp) {
        Column(Modifier.padding(top = 8.dp)) { d.check.let { k -> SwitchRow(k.title, k.on, { k.on = it }, sub = k.sub) } }
      }
      if (d.items != null) {
        Spacer(Modifier.height(8.dp))
        d.items.forEachIndexed { i, s ->
          val on = i == d.selected
          Row(
            Modifier.fillMaxWidth().heightIn(min = 52.dp).tap({ dismiss(); d.onPick(i) }, role = Role.RadioButton, area = true).padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Txt(s, if (on) Ty.Note else Ty.Row, if (on) p.accentText else p.ink, Modifier.weight(1f))
            if (on) AppIcon(Ic.Check, stringResource(R.string.base_selected), p.accentText, Dim.IconRow)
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
    val no = {
      dismiss()
      d.onCancel()
    }
    val stack = bigText()
    if (d.items != null) {
      SmallButton(d.confirm, dismiss, Modifier.fillMaxWidth().then(first))
    } else if (d.extra != null) {
      SmallButton(d.confirm, yes, Modifier.fillMaxWidth(), main = !d.danger, red = d.danger)
      Spacer(Modifier.height(10.dp))
      Two(stack, { m ->
        SmallButton(d.cancel ?: stringResource(R.string.base_cancel), no, m.then(first))
      }, { m ->
        SmallButton(d.extra, {
          dismiss()
          d.onExtra()
        }, m, red = d.extraDanger)
      })
    } else if (d.cancel == null) SmallButton(d.confirm, yes, Modifier.fillMaxWidth().then(first), main = !d.danger, red = d.danger)
    else Two(stack, { m -> SmallButton(d.cancel, no, m.then(first)) }, { m -> SmallButton(d.confirm, yes, m, main = !d.danger, red = d.danger) })
  }
}

/** 两个按钮并排；字很大时上下放，第二个（主要的那个）在上面 */
@Composable
fun Two(stack: Boolean, a: @Composable (Modifier) -> Unit, b: @Composable (Modifier) -> Unit, gap: Dp = 10.dp) {
  if (stack) Column(verticalArrangement = Arrangement.spacedBy(gap)) {
    b(Modifier.fillMaxWidth())
    a(Modifier.fillMaxWidth())
  } else Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
    a(Modifier.weight(1f))
    b(Modifier.weight(1f))
  }
}
