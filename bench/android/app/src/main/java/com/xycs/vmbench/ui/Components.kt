package com.xycs.vmbench

import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.StartOffset
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// 基础组件（不用 miuix）：文字、图标、按钮、卡片、列表行、状态字、小标签。样子按 v147 样稿第 5 节；选项组、读取条、手机图这些在 Kit.kt、PhonePicture.kt。
// 约定：颜色都从 LocalPal 取；可点的东西最小 44dp；纯图标按钮必须带 desc（读屏用）；字会换行、行和按钮跟着长高，不截断。

// ---------------- 文字 / 图标 ----------------

/** 行高按样稿算：字在一行的正中，第一行上面、最后一行下面的空也留着（和网页的 line-height 一样），量出来的间距才对得上 */
private val MidLine = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None)

internal fun Ts.style(color: Color, align: TextAlign? = null) = TextStyle(
  color = color, fontSize = size.sp, lineHeight = line.sp, fontWeight = weight, fontFamily = FontFamily.Default,
  textAlign = align ?: TextAlign.Unspecified, lineHeightStyle = MidLine, fontFeatureSettings = "tnum",
)

/** 一段文字，字号、行高、字重用 [Ty] 里的一种 */
@Composable
fun Txt(text: String, ts: Ts, color: Color = LocalPal.current.ink, modifier: Modifier = Modifier, maxLines: Int = Int.MAX_VALUE, align: TextAlign? = null) {
  BasicText(text, modifier, style = ts.style(color, align), maxLines = maxLines, overflow = if (maxLines == Int.MAX_VALUE) TextOverflow.Clip else TextOverflow.Ellipsis)
}

/** 等宽字：代码、命令、日志、参数。别的文字一律用 [Txt] */
@Composable
fun CodeText(text: String, size: Int = 13, color: Color = LocalPal.current.ink, modifier: Modifier = Modifier, maxLines: Int = Int.MAX_VALUE, weight: FontWeight = FontWeight.Normal) {
  BasicText(
    text, modifier, style = TextStyle(color = color, fontSize = size.sp, fontWeight = weight, fontFamily = Mono, lineHeight = (size * 1.45f).sp),
    maxLines = maxLines, overflow = if (maxLines == Int.MAX_VALUE) TextOverflow.Clip else TextOverflow.Ellipsis,
  )
}

/** 数字 + 小一点的单位，比如 「3.2」+「/5 GB」：单位用说明色 */
@Composable
fun MonoUnit(value: String, unit: String?, valueSize: Int = 18, unitSize: Int = 12, color: Color = LocalPal.current.ink, modifier: Modifier = Modifier) {
  val p = LocalPal.current
  val s = buildAnnotatedString {
    withStyle(SpanStyle(fontFeatureSettings = "tnum", fontSize = valueSize.sp, fontWeight = FontWeight.SemiBold, color = color)) { append(value) }
    if (unit != null) withStyle(SpanStyle(fontSize = unitSize.sp, fontWeight = FontWeight.Normal, color = p.grey)) { append(unit) }
  }
  BasicText(s, modifier, style = TextStyle(lineHeight = (valueSize * 1.3f).sp), maxLines = 1, overflow = TextOverflow.Ellipsis)
}

/** 线性图标（Ic.*）按颜色染色；纯装饰 desc = null，单独当按钮用的要给 desc */
@Composable
fun AppIcon(icon: ImageVector, desc: String?, tint: Color = LocalPal.current.ink, size: Dp = 20.dp, modifier: Modifier = Modifier) {
  Image(
    rememberVectorPainter(icon), contentDescription = desc, colorFilter = ColorFilter.tint(tint),
    modifier = modifier.size(size),
  )
}

// ---------------- 点击反馈 ----------------

/**
 * 按下和键盘焦点的样子：按下在自己画出来的东西上加一层 10% 的正文色，焦点在外面 2dp 处画一圈 2dp 的 violet（ring 是自己的圆角）。
 * area = 没有底色的整行：按下时整块铺一层，不是只染字。只在画的时候读状态，不重组。放在 clip / background 之前。
 */
@Composable
internal fun Modifier.feel(src: MutableInteractionSource, enabled: Boolean = true, ring: Dp = Dim.ROption, area: Boolean = false): Modifier {
  val pressed = src.collectIsPressedAsState()
  val focused = src.collectIsFocusedAsState()
  val p = LocalPal.current
  return this
    .graphicsLayer { compositingStrategy = if (!area && enabled && pressed.value) CompositingStrategy.Offscreen else CompositingStrategy.Auto }
    .drawWithContent {
      drawContent()
      if (enabled && pressed.value) {
        val c = p.ink.copy(alpha = 0.1f)
        val out = 8.dp.toPx()
        if (area) drawRoundRect(c, Offset(-out, 0f), Size(size.width + 2 * out, size.height), CornerRadius(Dim.ROption.toPx()))
        else drawRect(c, blendMode = BlendMode.SrcAtop)
      }
      if (focused.value) {
        val w = 2.dp.toPx()
        val o = 3.dp.toPx()  // 间隔 2 + 线宽的一半
        drawRoundRect(p.violet, Offset(-o, -o), Size(size.width + 2 * o, size.height + 2 * o), CornerRadius(ring.toPx() + o), style = Stroke(w))
      }
    }
}

/** 点击 + [feel]，不画水波纹。放在 Modifier 链的最前面（size 之后、clip / background 之前）。onClick = null 就什么都不加 */
@Composable
internal fun Modifier.tap(
  onClick: (() -> Unit)?,
  enabled: Boolean = true,
  role: Role? = Role.Button,
  label: String? = null,
  ring: Dp = Dim.ROption,
  area: Boolean = false,
): Modifier {
  if (onClick == null) return this
  val src = remember { MutableInteractionSource() }
  return feel(src, enabled, ring, area)
    .clickable(interactionSource = src, indication = null, enabled = enabled, role = role, onClickLabel = label, onClick = onClick)
}

// ---------------- 动效（遵守系统「移除动画」） ----------------

/** 0→1 循环的脉冲（样稿 vmpulse，1.6 秒）：只在绘制里读它，别在组合里读。移除动画时恒为 0 */
@Composable
fun rememberPulse(periodMs: Int = 1600): State<Float> {
  if (rememberReduceMotion()) return remember { mutableFloatStateOf(0f) }
  val t = rememberInfiniteTransition(label = "pulse")
  return t.animateFloat(0f, 1f, infiniteRepeatable(tween(periodMs, easing = LinearEasing)), label = "pulse")
}

/** 1→0.4→1 的闪烁（样稿 vmblink，1.2 秒；三个点错开 delayMs）。移除动画时恒为 1 */
@Composable
fun rememberBlink(periodMs: Int = 1200, delayMs: Int = 0): State<Float> {
  if (rememberReduceMotion()) return remember { mutableFloatStateOf(1f) }
  val t = rememberInfiniteTransition(label = "blink")
  return t.animateFloat(
    1f, 0.4f,
    infiniteRepeatable(tween(periodMs / 2), RepeatMode.Reverse, initialStartOffset = StartOffset(delayMs)), label = "blink",
  )
}

// ---------------- 状态字 / 标签 / 徽章 ----------------

/** 状态字的几种（按钮的样子叫 PillKind） */
enum class PillKind2 { Running, Booting, Failed, Stopped, ShuttingDown, InUse }

/** 状态字：8 的圆点 + 14/600。运行中绿实心，已关机灰空心，开机中、正在关机紫实心，没开起来红实心 */
@Composable
fun StatusPill(kind: PillKind2, text: String) {
  val p = LocalPal.current
  val c = when (kind) {
    PillKind2.Running, PillKind2.InUse -> p.green
    PillKind2.Booting, PillKind2.ShuttingDown -> p.violetText
    PillKind2.Failed -> p.red
    PillKind2.Stopped -> p.grey
  }
  Row(Modifier.heightIn(min = 20.dp), verticalAlignment = Alignment.CenterVertically) {
    Box(Modifier.size(8.dp).drawBehind {
      if (kind == PillKind2.Stopped) drawCircle(c, size.minDimension / 2 - 1.dp.toPx(), style = Stroke(2.dp.toPx())) else drawCircle(c)
    })
    Spacer(Modifier.width(6.dp))
    Txt(text, Ty.Link, c)
  }
}

/** 小徽章（「以后」「Beta」「推荐」「正在用」） */
@Composable
fun Badge(text: String, tone: Tone = Tone.Accent, height: Dp = 20.dp) {
  val p = LocalPal.current
  Box(
    Modifier.heightIn(min = height).clip(RoundedCornerShape(10.dp)).background(tone.bg(p)).padding(horizontal = 8.dp),
    contentAlignment = Alignment.Center,
  ) {
    Txt(text, Ty.Tag, tone.fg(p), maxLines = 1)
  }
}

/** 数字徽章（日志标签上的出错条数）：红 = 要注意，中性 = 灰 */
@Composable
fun CountBadge(n: Int, tone: Tone = Tone.Danger) {
  val p = LocalPal.current
  Box(
    Modifier.heightIn(min = 18.dp).widthIn(min = 18.dp).clip(RoundedCornerShape(9.dp)).background(tone.bg(p)).padding(horizontal = 5.dp),
    contentAlignment = Alignment.Center,
  ) {
    Txt(if (n > 99) "99+" else n.toString(), Ty.Tab, tone.fg(p), maxLines = 1)
  }
}

/** 字很大（系统里把字调大了）：并排放不下的改成上下放 */
@Composable
internal fun bigText(): Boolean = LocalDensity.current.fontScale > 1.25f

/** 一行字现在有多高（跟着系统字号变）。图标要和第一行字对齐时，放在这么高的一格里居中；至少 min，免得字小时图标被压扁。
 * 按字号算：安卓 14 起大字号不是等比放大的，Compose 保的是行高和字号的比例，直接换算行高会偏小 */
@Composable
internal fun lineHeight(ts: Ts, min: Dp = Dim.IconRow): Dp = (with(LocalDensity.current) { ts.size.sp.toDp() } * ts.line / ts.size).coerceAtLeast(min)
