package com.xycs.vmbench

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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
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

// 新样稿的基础组件（不用 miuix）：文字、图标、按钮、卡片、列表行、状态胶囊、徽章。
// 约定：颜色都从 LocalPal 取；可点的东西最小 44dp；纯图标按钮必须带 desc（读屏用）。

// ---------------- 文字 / 图标 ----------------

/** 一段文字（BasicText）。size 单位 sp；数字、时间、代码 mono = true */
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

/** 数字 + 小一点的单位，比如 「3.2」+「/5 GB」：数字等宽，单位用说明色 */
@Composable
fun MonoUnit(value: String, unit: String?, valueSize: Int = 18, unitSize: Int = 12, color: Color = LocalPal.current.text, modifier: Modifier = Modifier) {
  val p = LocalPal.current
  val s = buildAnnotatedString {
    withStyle(SpanStyle(fontFamily = Mono, fontSize = valueSize.sp, fontWeight = FontWeight.Medium, color = color)) { append(value) }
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
 * 点击 + 按下时变淡（样稿 pressed alpha .88），不画水波纹。放在 Modifier 链的最前面（size 之后、clip / background 之前），
 * 这样按下的淡化连背景一起。onClick = null 就什么都不加。
 */
@Composable
internal fun Modifier.tap(
  onClick: (() -> Unit)?,
  enabled: Boolean = true,
  role: Role? = Role.Button,
  label: String? = null,
): Modifier {
  if (onClick == null) return this
  val src = remember { MutableInteractionSource() }
  val pressed = src.collectIsPressedAsState()
  return this
    .graphicsLayer { alpha = if (pressed.value && enabled) 0.88f else 1f }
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

/** 圆形图标按钮（44 / 52 / 54 / 56）；返回键用 bg = Transparent */
@Composable
fun CircleIconButton(
  icon: ImageVector,
  desc: String,
  onClick: () -> Unit,
  size: Dp = 44.dp,
  bg: Color = LocalPal.current.card,
  tint: Color = LocalPal.current.text,
  border: Boolean = false,
  enabled: Boolean = true,
  iconSize: Dp = if (size < 50.dp) 22.dp else 24.dp,
  modifier: Modifier = Modifier,
) {
  val p = LocalPal.current
  val hit = maxOf(size, Dim.Touch)
  Box(
    modifier.size(hit).tap(onClick, enabled, Role.Button).semantics { contentDescription = desc },
    contentAlignment = Alignment.Center,
  ) {
    Box(
      Modifier.size(size).clip(CircleShape).background(if (enabled) bg else if (bg == Color.Transparent) bg else p.card2)
        .then(if (border) Modifier.border(1.dp, p.border, CircleShape) else Modifier),
      contentAlignment = Alignment.Center,
    ) {
      AppIcon(icon, null, if (enabled) tint else p.text3, iconSize)
    }
  }
}

enum class PillKind { Primary, Secondary, Danger, Tint }

/** 药丸大按钮：高 54，圆角一半；Primary 强调色，Secondary 灰底，Danger 红，Tint 淡强调色。不可点时是灰底灰字 */
@Composable
fun PillButton(
  text: String,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  kind: PillKind = PillKind.Primary,
  icon: ImageVector? = null,
  enabled: Boolean = true,
  height: Dp = 54.dp,
) {
  val p = LocalPal.current
  val (bg, fg) = if (!enabled) p.card2 to p.text3 else when (kind) {
    PillKind.Primary -> p.accent to p.onAccent
    PillKind.Secondary -> p.card2 to p.text
    PillKind.Danger -> p.dangerBg to p.danger
    PillKind.Tint -> p.accentSoft to p.accentText
  }
  val shape = RoundedCornerShape(height / 2)
  Row(
    modifier.heightIn(min = maxOf(height, Dim.Touch)).tap(onClick, enabled, Role.Button).clip(shape).background(bg).padding(horizontal = 22.dp),
    horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically,
  ) {
    if (icon != null) {
      AppIcon(icon, null, fg, 18.dp)
      Spacer(Modifier.width(8.dp))
    }
    T(text, if (kind == PillKind.Primary) 16 else 15, fg, if (kind == PillKind.Primary) FontWeight.Bold else FontWeight.SemiBold, maxLines = 1)
  }
}

/** 文字按钮（改硬件、恢复默认、调整）：高 44 */
@Composable
fun LinkButton(text: String, onClick: () -> Unit, icon: ImageVector? = null, tint: Color = LocalPal.current.accentText, size: Int = 14, enabled: Boolean = true, modifier: Modifier = Modifier) {
  Row(
    modifier.heightIn(min = Dim.Touch).tap(onClick, enabled, Role.Button).padding(horizontal = 12.dp),
    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center,
  ) {
    if (icon != null) {
      AppIcon(icon, null, if (enabled) tint else tint.copy(alpha = 0.4f), (size + 2).dp)
      Spacer(Modifier.width(6.dp))
    }
    T(text, size, if (enabled) tint else tint.copy(alpha = 0.4f), FontWeight.SemiBold, maxLines = 1)
  }
}

/** 小按钮（恢复、换一个、清理缓存、去打开）：看上去 36 高，点击区 44 */
@Composable
fun ChipButton(
  text: String,
  onClick: () -> Unit,
  tint: Color = LocalPal.current.accentText,
  bg: Color = LocalPal.current.card2,
  enabled: Boolean = true,
  icon: ImageVector? = null,
  modifier: Modifier = Modifier,
) {
  Box(modifier.heightIn(min = Dim.Touch).tap(onClick, enabled, Role.Button), contentAlignment = Alignment.Center) {
    Row(
      Modifier.height(36.dp).clip(RoundedCornerShape(18.dp)).background(bg).padding(horizontal = 14.dp),
      verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center,
    ) {
      if (icon != null) {
        AppIcon(icon, null, if (enabled) tint else tint.copy(alpha = 0.4f), 16.dp)
        Spacer(Modifier.width(6.dp))
      }
      T(text, 14, if (enabled) tint else tint.copy(alpha = 0.4f), FontWeight.SemiBold, maxLines = 1)
    }
  }
}

// ---------------- 卡片 ----------------

/**
 * 卡片：左右离屏幕边 12dp（已含），圆角 32/28/24 按重要程度，内边距默认 18。
 * elevated 只在浅色主题有软阴影（深色靠颜色分层）。onClick 不为空时整张卡可点。
 */
@Composable
fun AppCard(
  modifier: Modifier = Modifier,
  radius: Dp = Dim.R28,
  color: Color = LocalPal.current.card,
  padding: PaddingValues = PaddingValues(18.dp),
  borderColor: Color? = null,
  onClick: (() -> Unit)? = null,
  elevated: Boolean = false,
  content: @Composable ColumnScope.() -> Unit,
) {
  val p = LocalPal.current
  val shape = RoundedCornerShape(radius)
  Column(
    modifier.padding(horizontal = Dim.Gutter).fillMaxWidth()
      .then(if (elevated && !p.dark) Modifier.shadow(10.dp, shape, false, Color(0x14121318), Color(0x1A121318)) else Modifier)
      .tap(onClick, true, Role.Button)
      .clip(shape).background(color)
      .then(if (borderColor != null) Modifier.border(1.dp, borderColor, shape) else Modifier)
      .padding(padding),
    content = content,
  )
}

/** 小标题（13/500 说明色，离屏幕边 20dp）：「基本」「硬件」「实时状态」。hint 在右边，trailing 放按钮 */
@Composable
fun SectionLabel(text: String, hint: String? = null, trailing: (@Composable () -> Unit)? = null) {
  val p = LocalPal.current
  Row(
    Modifier.fillMaxWidth().padding(start = Dim.TextGutter, end = Dim.TextGutter, top = 18.dp, bottom = 8.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    T(text, 13, p.text2, FontWeight.Medium, modifier = Modifier.weight(1f), maxLines = 1)
    if (hint != null) {
      Spacer(Modifier.width(8.dp))
      T(hint, 12, p.text3, maxLines = 1)
    }
    if (trailing != null) trailing()
  }
}

/** 大标题（17/700）：「全部虚拟手机」「系统」「内核」。count 是标题后面的小数字（「3 台」） */
@Composable
fun SectionTitle(text: String, count: String? = null, hint: String? = null, trailing: (@Composable () -> Unit)? = null) {
  val p = LocalPal.current
  Row(
    Modifier.fillMaxWidth().padding(start = Dim.TextGutter, end = Dim.TextGutter, top = 22.dp, bottom = 10.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    T(text, 17, p.text, FontWeight.Bold, maxLines = 1)
    if (count != null) {
      Spacer(Modifier.width(8.dp))
      T(count, 13, p.text3, mono = true, maxLines = 1)
    }
    Spacer(Modifier.weight(1f))
    if (hint != null) T(hint, 12, p.text3, maxLines = 1)
    if (trailing != null) trailing()
  }
}

// ---------------- 列表组 / 列表行 ----------------

/** 一组列表行装进一张圆角卡（行之间的分隔线由 ListRow 自己画） */
@Composable
fun ListGroup(modifier: Modifier = Modifier, radius: Dp = Dim.R28, content: @Composable ColumnScope.() -> Unit) {
  val p = LocalPal.current
  Column(
    modifier.padding(horizontal = Dim.Gutter).fillMaxWidth().clip(RoundedCornerShape(radius)).background(p.card).padding(vertical = 2.dp),
    content = content,
  )
}

/** 图标块：方形圆角，底色跟着 tone（中性 / 强调 / 成功 / 警告 / 危险） */
@Composable
fun IconTile(icon: ImageVector, tone: Tone = Tone.Neutral, size: Dp = 40.dp, radius: Dp = 13.dp, desc: String? = null) {
  val p = LocalPal.current
  Box(Modifier.size(size).clip(RoundedCornerShape(radius)).background(tone.bg(p)), contentAlignment = Alignment.Center) {
    AppIcon(icon, desc, tone.fg(p), size * 0.5f)
  }
}

/**
 * 列表行：[leading] 标题（+说明） [值] [trailing] [›]。高 ≥ 56；分隔线从 dividerInset 起画到右边（最后一行 divider = false）。
 * danger = 标题红色；enabled = false 整行变淡且点不动（「以后」的行）。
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
  dividerInset: Dp = 18.dp,
  minHeight: Dp = 56.dp,
  enabled: Boolean = true,
  titleBadge: String? = null,
  modifier: Modifier = Modifier,
  subTone: Tone? = null,
) {
  val p = LocalPal.current
  val lineColor = p.divider
  Row(
    modifier.fillMaxWidth().heightIn(min = minHeight)
      .tap(onClick, enabled, Role.Button)
      .then(if (!enabled) Modifier.alpha(0.55f).semantics { disabled() } else Modifier)
      .then(
        if (divider) Modifier.drawBehind {
          val x0 = dividerInset.toPx()
          drawLine(lineColor, Offset(x0, size.height - 0.5f), Offset(size.width, size.height - 0.5f), 1.dp.toPx())
        } else Modifier,
      )
      .padding(horizontal = 18.dp, vertical = 8.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    if (leading != null) {
      leading()
      Spacer(Modifier.width(14.dp))
    }
    Column(Modifier.weight(1f)) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        T(title, 15, if (danger) p.danger else p.text, FontWeight.SemiBold, modifier = Modifier.weight(1f, fill = false))
        if (titleBadge != null) {
          Spacer(Modifier.width(8.dp))
          Badge(titleBadge)
        }
      }
      if (sub != null) T(sub, 12, subTone?.fg(p) ?: p.text2, lineHeight = 17, modifier = Modifier.padding(top = 2.dp))
    }
    if (value != null) {
      Spacer(Modifier.width(10.dp))
      T(value, 14, p.text2, maxLines = 1, align = TextAlign.End, modifier = Modifier.widthIn(max = 170.dp))
    }
    if (trailing != null) {
      Spacer(Modifier.width(10.dp))
      trailing()
    }
    if (chevron) {
      Spacer(Modifier.width(6.dp))
      AppIcon(Ic.Chevron, null, p.text3, 18.dp)
    }
  }
}

// ---------------- 状态胶囊 / 标签 / 徽章 ----------------

/** 状态胶囊的几种样子（按钮的样子叫 PillKind） */
enum class PillKind2 { Running, Booting, Failed, Stopped, ShuttingDown, InUse }

/** 状态胶囊：圆点 + 文字。开机中的圆点会呼吸（移除动画时不动）；mini = 高 22 的小号 */
@Composable
fun StatusPill(kind: PillKind2, text: String, mini: Boolean = false, halo: Boolean = true) {
  val p = LocalPal.current
  val (fg, bg, ring) = when (kind) {
    PillKind2.Running, PillKind2.InUse -> Triple(p.success, p.successBg, p.successHalo)
    PillKind2.Booting, PillKind2.ShuttingDown -> Triple(p.warn, p.warnBg, p.warnHalo)
    PillKind2.Failed -> Triple(p.danger, p.dangerBg, p.dangerBg)
    PillKind2.Stopped -> Triple(p.text2, p.card2, p.card2)
  }
  val pulse: State<Float>? = if (kind == PillKind2.Booting) rememberPulse() else null
  val h = if (mini) 22.dp else 26.dp
  val dot = if (mini) 6.dp else 7.dp
  val showHalo = halo && kind != PillKind2.Failed && kind != PillKind2.Stopped
  Row(
    Modifier.height(h).clip(RoundedCornerShape(h / 2)).background(bg).padding(horizontal = if (mini) 8.dp else 10.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Box(
      Modifier.size(dot).drawBehind {
        if (pulse != null) {
          val t = pulse.value
          drawCircle(fg.copy(alpha = 0.5f * (1f - t)), radius = size.minDimension / 2 + 7.dp.toPx() * t)
        } else if (showHalo) {
          drawCircle(ring, radius = size.minDimension / 2 + 3.dp.toPx())
        }
        drawCircle(fg)
      },
    )
    Spacer(Modifier.width(if (mini) 6.dp else 7.dp))
    T(text, 12, fg, FontWeight.SemiBold, maxLines = 1)
  }
}

/** 模式标签（「快速模式」，前面可带 12dp 图标）；neutral = 灰底（GPU 直通那种） */
@Composable
fun ModeChip(text: String, icon: ImageVector?, neutral: Boolean = false, trailingBadge: String? = null) {
  val p = LocalPal.current
  val fg = if (neutral) p.text else p.accentText
  Row(
    Modifier.height(24.dp).clip(RoundedCornerShape(8.dp)).background(if (neutral) p.card2 else p.accentSoft).padding(horizontal = 9.dp),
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
    Modifier.height(height).clip(RoundedCornerShape(6.dp)).background(tone.bg(p)).padding(horizontal = 6.dp),
    contentAlignment = Alignment.Center,
  ) {
    T(text, 11, tone.fg(p), FontWeight.Medium, maxLines = 1, lineHeight = 14)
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
    T(if (n > 99) "99+" else n.toString(), 11, tone.fg(p), FontWeight.Medium, mono = true, maxLines = 1, lineHeight = 15)
  }
}
