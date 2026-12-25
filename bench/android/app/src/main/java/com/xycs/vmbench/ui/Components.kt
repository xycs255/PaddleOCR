package com.xycs.vmbench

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

/** 一段文字，字号、行高、字重用 [Ty] 里的一种。新页面用它，不用 [T] */
@Composable
fun Txt(text: String, ts: Ts, color: Color = LocalPal.current.ink, modifier: Modifier = Modifier, maxLines: Int = Int.MAX_VALUE, align: TextAlign? = null) {
  BasicText(text, modifier, style = ts.style(color, align), maxLines = maxLines, overflow = if (maxLines == Int.MAX_VALUE) TextOverflow.Clip else TextOverflow.Ellipsis)
}

/** 以前的写法：自己给字号。代码、命令、日志 mono = true */
@Composable
fun T(
  text: String,
  size: Int = 15,
  color: Color = LocalPal.current.text,
  weight: FontWeight = FontWeight.Normal,
  mono: Boolean = false,
  modifier: Modifier = Modifier,
  maxLines: Int = Int.MAX_VALUE,
  align: TextAlign? = null,
  lineHeight: Int? = null,
  ls: Float = 0f,
) {
  BasicText(
    text, modifier,
    style = TextStyle(
      color = color, fontSize = size.sp, fontWeight = weight, fontFamily = if (mono) Mono else FontFamily.Default,
      textAlign = align ?: TextAlign.Unspecified, lineHeight = (lineHeight?.toFloat() ?: (size * 1.4f)).sp, letterSpacing = ls.sp,
      fontFeatureSettings = if (mono) null else "tnum",
    ),
    maxLines = maxLines,
    overflow = if (maxLines == Int.MAX_VALUE) TextOverflow.Clip else TextOverflow.Ellipsis,
  )
}

/** 带样式片段的文字（高亮一小段用） */
@Composable
internal fun TRich(
  text: androidx.compose.ui.text.AnnotatedString,
  size: Int = 13,
  color: Color = LocalPal.current.text2,
  modifier: Modifier = Modifier,
  lineHeight: Float = 1.5f,
) {
  BasicText(text, modifier, style = TextStyle(color = color, fontSize = size.sp, lineHeight = (size * lineHeight).sp))
}

/** 数字 + 小一点的单位，比如 「3.2」+「/5 GB」：单位用说明色 */
@Composable
fun MonoUnit(value: String, unit: String?, valueSize: Int = 18, unitSize: Int = 12, color: Color = LocalPal.current.text, modifier: Modifier = Modifier) {
  val p = LocalPal.current
  val s = buildAnnotatedString {
    withStyle(SpanStyle(fontFeatureSettings = "tnum", fontSize = valueSize.sp, fontWeight = FontWeight.SemiBold, color = color)) { append(value) }
    if (unit != null) withStyle(SpanStyle(fontSize = unitSize.sp, fontWeight = FontWeight.Normal, color = p.text2)) { append(unit) }
  }
  BasicText(s, modifier, style = TextStyle(lineHeight = (valueSize * 1.3f).sp), maxLines = 1, overflow = TextOverflow.Ellipsis)
}

/** 线性图标（Ic.*）按颜色染色；纯装饰 desc = null，单独当按钮用的要给 desc */
@Composable
fun AppIcon(icon: ImageVector, desc: String?, tint: Color = LocalPal.current.text, size: Dp = 20.dp, modifier: Modifier = Modifier) {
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

// ---------------- 圆形图标按钮 / 药丸按钮 / 链接按钮 / 小按钮 ----------------

/**
 * 只有图标的圆按钮：标题栏里的 48、没有底色；和主按钮并排的「圆按钮」写 size = 56.dp, bg = p.tonal（关机的图标用 p.red）。
 * desc 是读屏念的名字，必须写
 */
@Composable
fun CircleIconButton(
  icon: ImageVector,
  desc: String,
  onClick: () -> Unit,
  size: Dp = 48.dp,
  bg: Color = Color.Transparent,
  tint: Color = LocalPal.current.ink,
  border: Boolean = false,
  enabled: Boolean = true,
  iconSize: Dp = Dim.IconButton,
  modifier: Modifier = Modifier,
) {
  val p = LocalPal.current
  val hit = maxOf(size, Dim.Touch)
  Box(
    modifier.size(hit).tap(onClick, enabled, Role.Button, ring = hit / 2).semantics { contentDescription = desc },
    contentAlignment = Alignment.Center,
  ) {
    Box(
      Modifier.size(size).clip(CircleShape).background(if (enabled || bg == Color.Transparent) bg else p.tonal)
        .then(if (border) Modifier.border(1.dp, p.edge, CircleShape) else Modifier),
      contentAlignment = Alignment.Center,
    ) {
      AppIcon(icon, null, if (enabled) tint else p.grey, iconSize)
    }
  }
}

/**
 * 按钮的种类：Primary 主按钮（每页最多一个）；Secondary 灰按钮；Quit 灰底红字（关机、删除）；Danger 危险按钮（红边，会删东西的）；
 * Outline 描边按钮（高 44）；Tint 是以前的名字，和 Secondary 一样
 */
enum class PillKind { Primary, Secondary, Danger, Tint, Quit, Outline }

/**
 * 按钮。height 默认按种类：主按钮、危险按钮 56，灰按钮 48，描边 44；对话框里的写 48.dp。字多了会换行，按钮跟着长高。
 * busy 不为空 = 正在做：字换成它（「正在关机…」），不能再点。不能点的原因写在旁边，不写在按钮里。
 */
@Composable
fun PillButton(
  text: String,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  kind: PillKind = PillKind.Primary,
  icon: ImageVector? = null,
  enabled: Boolean = true,
  height: Dp = when (kind) {
    PillKind.Primary, PillKind.Danger -> Dim.ButtonBig
    PillKind.Outline -> Dim.ButtonSmall
    else -> Dim.Button
  },
  busy: String? = null,
  desc: String? = null,
) {
  val p = LocalPal.current
  val on = enabled && busy == null
  val clear = kind == PillKind.Danger || kind == PillKind.Outline
  val bg = if (!on) (if (clear) Color.Transparent else p.tonal) else when {
    kind == PillKind.Primary -> p.violet
    clear -> Color.Transparent
    else -> p.tonal
  }
  val fg = if (!on) p.grey else when (kind) {
    PillKind.Primary -> p.onViolet
    PillKind.Danger, PillKind.Quit -> p.red
    else -> p.ink
  }
  val shape = RoundedCornerShape(minOf(height, Dim.ButtonBig) / 2)
  Row(
    modifier.heightIn(min = maxOf(height, Dim.Touch)).tap(onClick, on, Role.Button, ring = height / 2)
      .then(if (desc != null) Modifier.semantics { contentDescription = desc } else Modifier)
      .clip(shape).background(bg)
      .then(when (kind) {
        PillKind.Danger -> Modifier.border(2.dp, if (on) p.red else p.line, shape)
        PillKind.Outline -> Modifier.border(1.dp, if (on) p.edge else p.line, shape)
        else -> Modifier
      })
      .padding(horizontal = 14.dp, vertical = 8.dp),
    horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically,
  ) {
    if (icon != null && busy == null) {
      AppIcon(icon, null, fg, 20.dp)
      Spacer(Modifier.width(8.dp))
    }
    Txt(busy ?: text, if (kind == PillKind.Primary && height > Dim.Button) Ty.Section else Ty.Button, fg, align = TextAlign.Center)
  }
}

/** 文字链接：高 44，14/600。去别的页时 arrow = true（后面带小箭头）；pad 是左右留的空，要和页边对齐就写 0.dp */
@Composable
fun LinkButton(
  text: String, onClick: () -> Unit, icon: ImageVector? = null, tint: Color = LocalPal.current.violetText, size: Int = 14, enabled: Boolean = true,
  modifier: Modifier = Modifier, arrow: Boolean = false, pad: Dp = 12.dp,
) {
  val fg = if (enabled) tint else LocalPal.current.grey
  Row(
    modifier.heightIn(min = Dim.Touch).widthIn(min = Dim.Touch).tap(onClick, enabled, Role.Button).padding(horizontal = pad),
    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center,
  ) {
    if (icon != null) {
      AppIcon(icon, null, fg, Dim.IconLink)
      Spacer(Modifier.width(8.dp))
    }
    Txt(text, Ty.Link, fg)
    if (arrow) AppIcon(Ic.Chevron, null, fg, Dim.IconLink)
  }
}

/** 小按钮（恢复、换一个、清理缓存、去打开）：就是描边按钮。tint = p.red 时是红字红边 */
@Composable
fun ChipButton(
  text: String,
  onClick: () -> Unit,
  tint: Color = LocalPal.current.ink,
  bg: Color = Color.Transparent,
  enabled: Boolean = true,
  icon: ImageVector? = null,
  modifier: Modifier = Modifier,
) {
  val p = LocalPal.current
  val red = tint == p.red
  val fg = if (!enabled) p.grey else if (red) p.red else p.ink
  val shape = RoundedCornerShape(Dim.ButtonSmall / 2)
  Row(
    modifier.heightIn(min = Dim.ButtonSmall).tap(onClick, enabled, Role.Button, ring = Dim.ButtonSmall / 2).clip(shape)
      .border(1.dp, if (!enabled) p.line else if (red) p.red else p.edge, shape).padding(horizontal = 14.dp, vertical = 8.dp),
    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center,
  ) {
    if (icon != null) {
      AppIcon(icon, null, fg, Dim.IconLink)
      Spacer(Modifier.width(8.dp))
    }
    Txt(text, Ty.Button, fg, align = TextAlign.Center)
  }
}

// ---------------- 卡片 ----------------

/** 卡片：左右离屏幕边 20（已含），圆角 20（radius 再大也按 20），内边距 16，没有阴影。onClick 不为空时整张卡可点 */
@Composable
fun AppCard(
  modifier: Modifier = Modifier,
  radius: Dp = Dim.RCard,
  color: Color = LocalPal.current.surface,
  padding: PaddingValues = PaddingValues(16.dp),
  borderColor: Color? = null,
  onClick: (() -> Unit)? = null,
  elevated: Boolean = false,
  content: @Composable ColumnScope.() -> Unit,
) {
  val r = minOf(radius, Dim.RCard)
  val shape = RoundedCornerShape(r)
  Column(
    modifier.padding(horizontal = Dim.Edge).fillMaxWidth()
      .tap(onClick, true, Role.Button, ring = r)
      .clip(shape).background(color)
      .then(if (borderColor != null) Modifier.border(1.dp, borderColor, shape) else Modifier)
      .padding(padding),
    content = content,
  )
}

/** 分组标题（17/600，离屏幕边 20，上面空 20）：「外观」「已装好」。hint 是右边的灰字，trailing 放链接 */
@Composable
fun SectionLabel(text: String, hint: String? = null, trailing: (@Composable () -> Unit)? = null) = SectionTitle(text, null, hint, trailing)

/** 同 [SectionLabel]；count 是标题后面的小数字（「3 台」）；icon = 标题前的图标（定位、相机、系统……） */
@Composable
fun SectionTitle(text: String, count: String? = null, hint: String? = null, trailing: (@Composable () -> Unit)? = null, icon: ImageVector? = null, top: Dp = 20.dp) {
  val p = LocalPal.current
  Row(
    Modifier.fillMaxWidth().padding(start = Dim.Edge, end = Dim.Edge, top = top).heightIn(min = 32.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    if (icon != null) {
      AppIcon(icon, null, p.ink, Dim.IconRow)
      Spacer(Modifier.width(Dim.IconGap))
    }
    Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
      Txt(text, Ty.Section, modifier = Modifier.weight(1f, fill = false).semantics { heading() })
      if (count != null) {
        Spacer(Modifier.width(8.dp))
        Txt(count, Ty.Value, p.grey)
      }
    }
    if (hint != null) {
      Spacer(Modifier.width(8.dp))
      Txt(hint, Ty.Value, p.grey)
    }
    if (trailing != null) trailing()
  }
}

// ---------------- 列表组 / 列表行 ----------------

/** 列表行左右再缩进多少：直接放在页面上（ListGroup 里）是 0，放在卡片里是 16 */
internal val LocalRowInset = staticCompositionLocalOf { 16.dp }

/** 一组列表行：直接放在页面底色上，左右离边 20，没有卡片底（分隔线由行自己画） */
@Composable
fun ListGroup(modifier: Modifier = Modifier, radius: Dp = Dim.RCard, content: @Composable ColumnScope.() -> Unit) {
  Column(modifier.padding(horizontal = Dim.Edge).fillMaxWidth()) {
    val me = this
    CompositionLocalProvider(LocalRowInset provides 0.dp) { me.content() }
  }
}

/** 灰圆里一个图标（圆 36、图标 20）；tone 只管图标的颜色。「正在用」的写 [Disc] 的 inUse */
@Composable
fun IconTile(icon: ImageVector, tone: Tone = Tone.Neutral, size: Dp = 36.dp, radius: Dp = 18.dp, desc: String? = null) {
  val p = LocalPal.current
  val d = minOf(size, 44.dp)
  Box(Modifier.size(d).clip(CircleShape).background(p.tonal), contentAlignment = Alignment.Center) {
    AppIcon(icon, desc, if (tone == Tone.Danger || tone == Tone.Success) tone.fg(p) else p.ink, minOf(d * 0.56f, 22.dp))
  }
}

/** 列表行的骨架：图标 + 从文字开始画的分隔线 + 里面的东西。点击、开关的语义由 click 加 */
@Composable
internal fun RowFrame(
  leading: (@Composable () -> Unit)?, minHeight: Dp, divider: Boolean, modifier: Modifier = Modifier, click: Modifier = Modifier, content: @Composable RowScope.() -> Unit,
) {
  val line = LocalPal.current.line
  Row(
    modifier.fillMaxWidth().then(click).padding(horizontal = LocalRowInset.current),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    if (leading != null) {
      leading()
      Spacer(Modifier.width(Dim.IconGap))
    }
    Row(
      Modifier.weight(1f).heightIn(min = minHeight)
        .then(if (divider) Modifier.drawBehind {
          val w = 1.dp.toPx()
          drawLine(line, Offset(0f, size.height - w / 2), Offset(size.width, size.height - w / 2), w)
        } else Modifier)
        .padding(vertical = 8.dp),
      verticalAlignment = Alignment.CenterVertically, content = content,
    )
  }
}

/** 列表行里的标题 + 小标签 + 副标题 */
@Composable
internal fun RowScope.RowTitle(title: String, sub: String?, color: Color, subColor: Color, badge: String?, inUse: String?) {
  Column(Modifier.weight(1f)) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      Txt(title, Ty.Row, color, Modifier.weight(1f, fill = false))
      if (inUse != null) {
        Spacer(Modifier.width(8.dp))
        AmberTag(inUse)
      }
      if (badge != null) {
        Spacer(Modifier.width(8.dp))
        Badge(badge)
      }
    }
    if (sub != null) Txt(sub, Ty.Small, subColor)
  }
}

/**
 * 列表行：[图标] 标题（+副标题） [值] [trailing] [›]。最小高 56，有副标题 64；最后一行 divider = false。
 * icon 是行首的线性图标（22）；要圆底图标、缩略图用 leading。inUse = 标题后面的琥珀小标签（「定位使用中」）。
 * enabled = false：字变灰、点不动，箭头换成锁，value 写原因（「先关机」）。danger = 标题用红色。dividerInset 不再用（线总是从文字开始）。
 */
@Composable
fun ListRow(
  title: String,
  sub: String? = null,
  value: String? = null,
  leading: (@Composable () -> Unit)? = null,
  trailing: (@Composable () -> Unit)? = null,
  chevron: Boolean = false,
  onClick: (() -> Unit)? = null,
  danger: Boolean = false,
  divider: Boolean = true,
  dividerInset: Dp = 0.dp,
  minHeight: Dp = if (sub != null) 64.dp else 56.dp,
  enabled: Boolean = true,
  titleBadge: String? = null,
  modifier: Modifier = Modifier,
  subTone: Tone? = null,
  icon: ImageVector? = null,
  inUse: String? = null,
  valueColor: Color? = null,
) {
  val p = LocalPal.current
  val fg = if (!enabled) p.grey else if (danger) p.red else p.ink
  RowFrame(
    leading ?: icon?.let { { AppIcon(it, null, fg, Dim.IconRow) } }, minHeight, divider, modifier,
    Modifier.tap(onClick, enabled, Role.Button, area = true).then(if (!enabled) Modifier.semantics { disabled() } else Modifier),
  ) {
    RowTitle(title, sub, fg, subTone?.takeIf { enabled }?.fg(p) ?: p.grey, titleBadge, inUse)
    if (value != null) {
      Spacer(Modifier.width(8.dp))
      Txt(value, if (valueColor != null) Ty.Link else Ty.Value, valueColor ?: p.grey, Modifier.widthIn(max = 180.dp), align = TextAlign.End)
    }
    if (trailing != null) {
      Spacer(Modifier.width(10.dp))
      trailing()
    }
    if (chevron) {
      Spacer(Modifier.width(8.dp))
      AppIcon(if (enabled) Ic.Chevron else Ic.Lock, null, p.grey, 20.dp)
    }
  }
}

// ---------------- 状态字 / 标签 / 徽章 ----------------

/** 状态字的几种（按钮的样子叫 PillKind） */
enum class PillKind2 { Running, Booting, Failed, Stopped, ShuttingDown, InUse }

/** 状态字：8 的圆点 + 14/600。运行中绿实心，已关机灰空心，开机中、正在关机紫实心，没开起来红实心。mini、halo 不再用 */
@Composable
fun StatusPill(kind: PillKind2, text: String, mini: Boolean = false, halo: Boolean = true) {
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

/** 琥珀小标签：「定位使用中」。只有「正在用」「已经给出去」才用 */
@Composable
fun AmberTag(text: String) {
  val p = LocalPal.current
  Box(Modifier.heightIn(min = 20.dp).clip(RoundedCornerShape(Dim.RAmber)).background(p.amber).padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
    Txt(text, Ty.Tag, p.onAmber, maxLines = 1)
  }
}

/** 模式标签（「快速模式」，前面可带 12dp 图标）；neutral = 灰底（GPU 直通那种） */
@Composable
fun ModeChip(text: String, icon: ImageVector?, neutral: Boolean = false, trailingBadge: String? = null) {
  val p = LocalPal.current
  val fg = if (neutral) p.text else p.accentText
  Row(
    Modifier.heightIn(min = 24.dp).clip(RoundedCornerShape(12.dp)).background(if (neutral) p.tonal else p.violetWash).padding(horizontal = 10.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    if (icon != null) {
      AppIcon(icon, null, fg, 12.dp)
      Spacer(Modifier.width(5.dp))
    }
    T(text, 12, fg, FontWeight.Medium, maxLines = 1)
    if (trailingBadge != null) {
      Spacer(Modifier.width(6.dp))
      Badge(trailingBadge, if (neutral) Tone.Accent else Tone.Neutral, height = 16.dp)
    }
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
