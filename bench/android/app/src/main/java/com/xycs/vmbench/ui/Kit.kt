package com.xycs.vmbench

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

// 玻璃零件，和样稿的 gkit.py 一一对应；怎么用、什么时候用哪个见 android/docs/ui.md。
// 约定：零件左右都不留边（页面 [SubPage]、[TabPage] 已经留了 16）；能点的至少 44 高；字会换行、跟着长高，不截断；
// 文字、数字由页面传进来，零件里不写死；只管样子的都不读引擎。

// ---------------- 卡片、分组 ----------------

/** 列表行左右再缩进多少：放在 [GlassGroup]、卡片里是 16，面板里面板自己留了是 0 */
internal val LocalRowInset = staticCompositionLocalOf { 16.dp }

/** 玻璃卡片（圆角 26、里面空 16）。整张能点时给 onClick，desc 是读屏念的（不给就念里面的字） */
@Composable
fun GlassCard(
  modifier: Modifier = Modifier, pad: Dp = Dim.Pad, gap: Dp = 0.dp, onClick: (() -> Unit)? = null, desc: String? = null, content: @Composable ColumnScope.() -> Unit,
) {
  val named = if (desc == null) Modifier else Modifier.semantics { contentDescription = desc }
  Column(
    modifier.fillMaxWidth().tap(onClick, ring = Dim.RCard).then(named).glass().padding(pad), verticalArrangement = Arrangement.spacedBy(gap),
  ) {
    val me = this
    CompositionLocalProvider(LocalRowInset provides 0.dp) { me.content() }
  }
}

/** 一组行（圆角 26、上下空 6，没有分隔线）：里面放 [GlassRow]、[SwitchRow] */
@Composable
fun GlassGroup(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
  Column(modifier.fillMaxWidth().glass().padding(vertical = 6.dp)) {
    val me = this
    CompositionLocalProvider(LocalRowInset provides 16.dp) { me.content() }
  }
}

/** 卡片上面的分组名（14/500 灰字）；right = 右边的灰字（「3 个」），onRight 给了它就能点、后面带箭头（「全部 ›」） */
@Composable
fun GroupLabel(text: String, modifier: Modifier = Modifier, right: String? = null, onRight: (() -> Unit)? = null) {
  val p = LocalPal.current
  Row(
    // 上面多空 8、和下面的卡片近 4：列表里每块之间是 12
    modifier.fillMaxWidth().layout { m, c ->
      val b = m.measure(c)
      val cut = if (onRight == null) 4.dp.roundToPx() else 10.dp.roundToPx()
      layout(b.width, b.height - cut) { b.place(0, 0) }
    }.padding(start = 12.dp, end = 12.dp, top = if (onRight == null) 8.dp else 0.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Txt(text, Ty.Label, p.grey, Modifier.weight(1f).semantics { heading() })
    if (right != null && onRight == null) Txt(right, Ty.Value, p.grey)
    if (right != null && onRight != null) Row(Modifier.heightIn(min = Dim.Touch).tap(onRight, area = true), verticalAlignment = Alignment.CenterVertically) {
      Txt(right, Ty.Value)
      Spacer(Modifier.width(4.dp))
      AppIcon(Ic.Chevron, null, p.grey, 16.dp)
    }
  }
}

/** 卡片下面的一句说明（13 灰字），能不写就不写 */
@Composable
fun NoteText(text: String, modifier: Modifier = Modifier, center: Boolean = false) =
  Txt(text, Ty.Small, LocalPal.current.grey, modifier.fillMaxWidth().padding(horizontal = 12.dp), align = if (center) TextAlign.Center else null)

// ---------------- 行 ----------------

/** 行首的图标块：白图标 + [TileColor] 里的颜色 */
data class Tile(val icon: ImageVector, val color: Color)

/** 点不动的行：图标、标题、右边的都淡到四成。说明写着为什么不能用，照样看得清，不淡 */
private fun Modifier.faded(enabled: Boolean) = if (enabled) this else alpha(0.4f)

/** 画图标块：行里 36，卡片标题旁边 42 */
@Composable
fun TileBox(t: Tile, size: Dp = 36.dp) {
  Box(Modifier.size(size).clip(RoundedCornerShape(size / 3)).background(t.color), contentAlignment = Alignment.Center) { AppIcon(t.icon, null, Color.White, size * 0.56f) }
}

/** 整行能点：按下时在行里铺一块圆角的底，焦点画一圈。只在画的时候读状态 */
@Composable
private fun Modifier.rowFeel(src: MutableInteractionSource, enabled: Boolean): Modifier {
  val p = LocalPal.current
  val pressed = src.collectIsPressedAsState()
  val focused = src.collectIsFocusedAsState()
  val inset = if (LocalRowInset.current == 0.dp) (-8).dp else 6.dp
  return drawBehind {
    val x = inset.toPx()
    val at = Offset(x, 0f)
    val s = Size(size.width - 2 * x, size.height)
    val r = CornerRadius(Dim.RInner.toPx())
    if (enabled && pressed.value) drawRoundRect(p.ink.copy(alpha = 0.08f), at, s, r)
    if (focused.value) drawRoundRect(p.accent, at, s, r, style = Stroke(2.dp.toPx()))
  }
}

/**
 * 一行：[图标块] 标题（+副标题） [右边的值] [end] [箭头]。高至少 58。
 * 能点的默认带箭头，arrow = false 去掉；end 放小按钮、开关、勾。lead = 图标块以外的行首（头像、版本号）。
 * red 只给删除。enabled = false 变淡、点不动，原因写在 sub 或 value 里。字很大时右边的值挪到标题下面
 */
@Composable
fun GlassRow(
  title: String, modifier: Modifier = Modifier, sub: String? = null, value: String? = null, tile: Tile? = null, lead: (@Composable () -> Unit)? = null,
  end: (@Composable () -> Unit)? = null, onClick: (() -> Unit)? = null, arrow: Boolean = onClick != null && end == null, red: Boolean = false, enabled: Boolean = true,
  valueColor: Color? = null, subColor: Color? = null, tag: String? = null, desc: String? = null,
) {
  val p = LocalPal.current
  val src = remember { MutableInteractionSource() }
  val click = if (onClick == null) Modifier else Modifier.rowFeel(src, enabled).clickable(src, null, enabled, role = Role.Button, onClick = onClick)
  val below = value != null && bigText()
  Row(
    modifier.fillMaxWidth().then(click).then(if (desc != null) Modifier.semantics { contentDescription = desc } else Modifier)
      .then(if (!enabled) Modifier.semantics { disabled() } else Modifier)
      .heightIn(min = 58.dp).padding(horizontal = LocalRowInset.current, vertical = 9.dp),
    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    if (lead != null || tile != null) Box(Modifier.faded(enabled)) { if (lead != null) lead() else TileBox(tile!!) }
    Column(Modifier.weight(1f)) {
      RowHead(title, if (red) p.red else p.ink, tag, Modifier.faded(enabled))
      if (sub != null) Txt(sub, Ty.Sub, subColor ?: p.grey)
      if (below) Txt(value, Ty.Value, valueColor ?: p.grey)
    }
    if (value != null && !below) Txt(value, Ty.Value, valueColor ?: p.grey, Modifier.widthIn(max = 170.dp), align = TextAlign.End)
    if (end != null) end()
    if (arrow) Box(Modifier.faded(enabled)) { AppIcon(Ic.Chevron, null, p.grey, 16.dp) }
  }
}

@Composable
private fun RowHead(title: String, color: Color, tag: String?, modifier: Modifier = Modifier) {
  if (tag == null) return Txt(title, Ty.Row, color, modifier)
  // 一行放不下就把标签放到下一行，不去挤标题
  FlowRow(modifier, itemVerticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    Txt(title, Ty.Row, color)
    SoftTag(tag)
  }
}

/** 带开关的一行，整行能点；读屏当开关念 */
@Composable
fun SwitchRow(
  title: String, checked: Boolean, onChange: (Boolean) -> Unit, modifier: Modifier = Modifier, sub: String? = null, tile: Tile? = null, lead: (@Composable () -> Unit)? = null,
  enabled: Boolean = true, tag: String? = null,
) {
  val p = LocalPal.current
  val src = remember { MutableInteractionSource() }
  Row(
    modifier.fillMaxWidth().rowFeel(src, enabled).toggleable(checked, src, null, enabled, Role.Switch, onChange)
      .heightIn(min = 58.dp).padding(horizontal = LocalRowInset.current, vertical = 9.dp),
    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    if (lead != null || tile != null) Box(Modifier.faded(enabled)) { if (lead != null) lead() else TileBox(tile!!) }
    Column(Modifier.weight(1f)) {
      RowHead(title, p.ink, tag, Modifier.faded(enabled))
      if (sub != null) Txt(sub, Ty.Sub, p.grey)
    }
    AppSwitch(checked, null, enabled)
  }
}

/** 单选的一行，右边一个圆勾（语言、选系统） */
@Composable
fun PickRow(title: String, on: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier, sub: String? = null, lead: (@Composable () -> Unit)? = null, enabled: Boolean = true) {
  val p = LocalPal.current
  val src = remember { MutableInteractionSource() }
  Row(
    modifier.fillMaxWidth().rowFeel(src, enabled).selectable(on, src, null, enabled, Role.RadioButton, onClick)
      .heightIn(min = 58.dp).padding(horizontal = LocalRowInset.current, vertical = 9.dp),
    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    if (lead != null) Box(Modifier.faded(enabled)) { lead() }
    Column(Modifier.weight(1f)) {
      Txt(title, Ty.Row, p.ink, Modifier.faded(enabled))
      if (sub != null) Txt(sub, Ty.Sub, p.grey)
    }
    CheckDot(on)
  }
}

/** 24 的圆勾；没选是空圈 */
@Composable
fun CheckDot(on: Boolean) {
  val p = LocalPal.current
  Box(
    Modifier.size(24.dp).drawBehind { if (on) drawCircle(p.accent) else drawCircle(p.grey, size.minDimension / 2 - 1.dp.toPx(), alpha = 0.7f, style = Stroke(1.8.dp.toPx())) },
    contentAlignment = Alignment.Center,
  ) { if (on) AppIcon(Ic.Check, null, p.onAccent, 15.dp) }
}

/** 卡片里的标题：大图标块 42 + 标题 17 + 副标题；right 放缩略图、按钮 */
@Composable
fun CardHead(title: String, sub: String?, tile: Tile? = null, modifier: Modifier = Modifier, right: (@Composable () -> Unit)? = null) {
  Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
    if (tile != null) TileBox(tile, 42.dp)
    Column(Modifier.weight(1f)) {
      Txt(title, Ty.Card, modifier = Modifier.semantics { heading() })
      if (sub != null) Txt(sub, Ty.Value, LocalPal.current.grey)
    }
    right?.invoke()
  }
}

// ---------------- 分段 ----------------

/**
 * 分段（自动 / 2 GB / 6 GB）：一行几个等宽的选项，选中的白块滑过去。一行放不下（窄屏、字大）自动改成竖着的。
 * selected = -1 都没选；off = 不能选的几个（原因写在旁边）；label 是读屏念的组名
 */
@Composable
fun Seg(names: List<String>, selected: Int, onSelect: (Int) -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, label: String? = null, off: Set<Int> = emptySet()) {
  val p = LocalPal.current
  val tm = rememberTextMeasurer()
  val d = LocalDensity.current
  val base = modifier.fillMaxWidth().selectableGroup().then(if (label != null) Modifier.semantics { contentDescription = label } else Modifier)
    .clip(RoundedCornerShape(Dim.RSeg)).background(p.track).padding(4.dp)
  BoxWithConstraints(base) {
    val w = constraints.maxWidth
    val fits = remember(names, w, d.density, d.fontScale) { segFits(tm, names, w, d) }
    if (fits) Row(Modifier.slidingThumb(selected, names.size)) {
      names.forEachIndexed { i, n -> SegCell(n, i == selected, enabled && i !in off, Modifier.weight(1f)) { onSelect(i) } }
    } else Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
      names.forEachIndexed { i, n ->
        val on = i == selected
        SegCell(n, on, enabled && i !in off, Modifier.fillMaxWidth().then(if (on) Modifier.softShadow(THUMB_SHADE, 2.dp, 8.dp, 18.dp).clip(RoundedCornerShape(18.dp)).background(p.thumb) else Modifier)) { onSelect(i) }
      }
    }
  }
}

private val THUMB_SHADE = Color(0x24283C78)

internal fun segFits(tm: TextMeasurer, names: List<String>, width: Int, d: Density): Boolean {
  val room = width / names.size - with(d) { 8.dp.roundToPx() }
  return names.all { tm.measure(it, Ty.Button.style(Color.Black), maxLines = 1, softWrap = false).size.width <= room }
}

/** 选中的那一格：换一项时 160 毫秒滑过去；-1（都没选）不画 */
@Composable
private fun Modifier.slidingThumb(selected: Int, count: Int): Modifier {
  val p = LocalPal.current
  val still = rememberReduceMotion()
  val at = remember { Animatable(selected.toFloat()) }
  LaunchedEffect(selected, still) {
    if (selected < 0 || still || at.value < 0f) at.snapTo(selected.toFloat()) else at.animateTo(selected.toFloat(), tween(Motion.OPTION, easing = Motion.Ease))
  }
  if (selected < 0) return this
  return drawBehind {
    val w = size.width / count
    val x = (if (still || at.value < 0f) selected.toFloat() else at.value) * w
    val r = CornerRadius(18.dp.toPx())
    if (!p.dark) drawRoundRect(THUMB_SHADE, Offset(x + 1.dp.toPx(), 1.5.dp.toPx()), Size(w - 2.dp.toPx(), size.height), r, alpha = 0.7f)
    drawRoundRect(p.thumb, Offset(x, 0f), Size(w, size.height), r)
  }
}

@Composable
private fun SegCell(text: String, on: Boolean, enabled: Boolean, modifier: Modifier, onClick: () -> Unit) {
  val p = LocalPal.current
  val src = remember { MutableInteractionSource() }
  Box(
    modifier.feel(src, enabled, 18.dp, area = false).selectable(on, src, null, enabled, Role.RadioButton) { if (!on) onClick() }.heightIn(min = Dim.Touch).padding(4.dp),
    contentAlignment = Alignment.Center,
  ) { Txt(text, Ty.Button, shade(if (!enabled) p.grey.copy(alpha = 0.6f) else if (on) p.thumbText else p.ink), align = TextAlign.Center) }
}

// ---------------- 按钮 ----------------

/** 主按钮（高 52，一页最多一个）。busy 不为空 = 正在做：字换成它、不能点。big = 首页的「打开」，字 17 */
@Composable
fun MainButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, busy: String? = null, big: Boolean = false, desc: String? = null) {
  val p = LocalPal.current
  val on = enabled && busy == null
  val look = if (on) Modifier.softShadow(p.accent.copy(alpha = 0.30f), 8.dp, 20.dp, 26.dp).clip(RoundedCornerShape(26.dp)).background(p.accent)
  else Modifier.clip(RoundedCornerShape(26.dp)).background(p.track)
  Press(onClick, modifier, on, 26.dp, look, Dim.ButtonBig, desc) { Txt(busy ?: text, if (big) Ty.Main else Ty.Btn, if (on) p.onAccent else p.grey, align = TextAlign.Center) }
}

/** 玻璃按钮（高 52）；red 只给删除、全部关闭 */
@Composable
fun GlassButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, busy: String? = null, red: Boolean = false, desc: String? = null) {
  val p = LocalPal.current
  val on = enabled && busy == null
  Press(onClick, modifier, on, 26.dp, Modifier.glass(26.dp), Dim.ButtonBig, desc, side = 10.dp) { Txt(busy ?: text, Ty.Btn, if (!on) p.grey else if (red) p.red else p.ink, align = TextAlign.Center) }
}

/** 小按钮（高 44，灰底）：行尾、卡片里、对话框里。main = 蓝底，red = 红字（删除） */
@Composable
fun SmallButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, main: Boolean = false, red: Boolean = false, desc: String? = null) {
  val p = LocalPal.current
  val look = Modifier.clip(RoundedCornerShape(22.dp)).background(if (main && enabled) p.accent else p.track)
  Press(onClick, modifier, enabled, 22.dp, look, Dim.ButtonSmall, desc) {
    Txt(text, Ty.Button, if (!enabled) p.grey else if (main) p.onAccent else if (red) p.red else p.ink, align = TextAlign.Center)
  }
}

@Composable
private fun Press(onClick: () -> Unit, modifier: Modifier, enabled: Boolean, ring: Dp, look: Modifier, high: Dp, desc: String?, side: Dp = 16.dp, content: @Composable () -> Unit) {
  Box(
    modifier.heightIn(min = high).tap(onClick, enabled, ring = ring).then(if (desc != null) Modifier.semantics { contentDescription = desc } else Modifier)
      .then(look).padding(horizontal = side, vertical = 6.dp),
    contentAlignment = Alignment.Center,
  ) { content() }
}

/** 圆的图标按钮：标题栏里 44（玻璃），首页的电源 52；flat = 卡片、行里的，灰底。desc 必须写 */
@Composable
fun RoundButton(
  icon: ImageVector, desc: String, onClick: () -> Unit, modifier: Modifier = Modifier, size: Dp = 44.dp, flat: Boolean = false, enabled: Boolean = true, tint: Color = LocalPal.current.ink,
) {
  val p = LocalPal.current
  Box(
    modifier.size(size).tap(onClick, enabled, ring = size / 2).semantics { contentDescription = desc }
      .then(if (flat) Modifier.clip(CircleShape).background(p.track) else Modifier.glass(size / 2)),
    contentAlignment = Alignment.Center,
  ) { AppIcon(icon, null, if (enabled) tint else p.grey.copy(alpha = 0.6f), if (flat) 20.dp else 22.dp) }
}

/** 文字按钮（主题色，高 44） */
@Composable
fun TextButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
  Box(modifier.heightIn(min = Dim.Touch).widthIn(min = Dim.Touch).tap(onClick, enabled, area = true).padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
    Txt(text, Ty.Button, if (enabled) LocalPal.current.accentText else LocalPal.current.grey, align = TextAlign.Center)
  }
}

// ---------------- 状态 ----------------

/** 正在使用位置 / 相机 / 传感器的那一条：橙圆 + 一句 + 右边（多久）。橙色全 App 只有它和「正在使用」的小字用 */
@Composable
fun InUseBar(icon: ImageVector, text: String, right: String?, onClick: () -> Unit, modifier: Modifier = Modifier, tight: Boolean = false, end: (@Composable () -> Unit)? = null) {
  val p = LocalPal.current
  Row(
    modifier.fillMaxWidth().tap(onClick, ring = 28.dp).semantics { liveRegion = LiveRegionMode.Polite }.glass(28.dp).heightIn(min = 56.dp)
      .padding(start = 12.dp, end = if (end == null) 16.dp else 6.dp, top = 6.dp, bottom = 6.dp),
    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    Box(Modifier.size(36.dp).clip(CircleShape).background(p.orange), contentAlignment = Alignment.Center) { AppIcon(icon, null, Color.White, 20.dp) }
    val below = right != null && (tight || bigText())
    Column(Modifier.weight(1f)) {
      Txt(text, Ty.Button)
      if (below) Txt(right!!, Ty.Sub, p.grey)
    }
    if (right != null && !below) Txt(right, Ty.Sub, p.grey)
    if (end == null) AppIcon(Ic.Chevron, null, p.grey, 16.dp) else end()
  }
}

/** 8 的圆点 + 灰字：「运行中」绿点，「正在使用位置」橙点、橙字（inUse） */
@Composable
fun DotText(text: String, color: Color, modifier: Modifier = Modifier, ts: Ts = Ty.Value, textColor: Color = LocalPal.current.grey) {
  Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
    Box(Modifier.size(8.dp).drawBehind { drawCircle(color) })
    Txt(text, ts, textColor)
  }
}

/** 标题后面的淡色小标签：「重启后生效」 */
@Composable
fun SoftTag(text: String, modifier: Modifier = Modifier) {
  val p = LocalPal.current
  Box(modifier.clip(RoundedCornerShape(10.dp)).background(p.accentWash).padding(horizontal = 8.dp, vertical = 1.dp)) { Txt(text, Ty.Tag, p.accentText) }
}

/** 页面中间的小胶囊：「✓ 可开机」「✓ 已安装」。ok = false 是灰字、没有勾 */
@Composable
fun StateChip(text: String, ok: Boolean = true) {
  val p = LocalPal.current
  Row(
    Modifier.glass(16.dp).heightIn(min = 30.dp).padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
  ) {
    if (ok) AppIcon(Ic.Check, null, p.green, 14.dp)
    Txt(text, Ty.Label, if (ok) p.green else p.grey)
  }
}

/** 要当心的一条（「请勿刷入真机」）：警告图标 + 标题 + 一句 */
@Composable
fun WarnCard(title: String, sub: String?, modifier: Modifier = Modifier, icon: ImageVector = Ic.Warn) {
  Row(modifier.fillMaxWidth().glass().padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
    AppIcon(icon, null, size = 22.dp)
    Column(Modifier.weight(1f)) {
      Txt(title, Ty.Row)
      if (sub != null) Txt(sub, Ty.Sub, LocalPal.current.grey)
    }
  }
}

/** 空状态：大图标 + 一句 + 可选的一个按钮 */
@Composable
fun EmptyState(icon: ImageVector, title: String, modifier: Modifier = Modifier, sub: String? = null, action: (@Composable () -> Unit)? = null) {
  val p = LocalPal.current
  Column(modifier.fillMaxWidth().padding(vertical = 48.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
    Box(Modifier.padding(bottom = 8.dp).size(72.dp).glass(36.dp), contentAlignment = Alignment.Center) { AppIcon(icon, null, p.grey, 32.dp) }
    Txt(title, Ty.Card, align = TextAlign.Center)
    if (sub != null) Txt(sub, Ty.Value, p.grey, align = TextAlign.Center)
    if (action != null) {
      Spacer(Modifier.height(10.dp))
      action()
    }
  }
}

// ---------------- 数字、进度 ----------------

/** 统计小卡（高 96）：灰色的名字、大数字 + 单位，下面是条或者贴着卡片底边的图（chart） */
@Composable
fun StatCard(label: String, value: String, unit: String?, modifier: Modifier = Modifier, desc: String? = null, chart: (@Composable () -> Unit)? = null, bar: Float? = null) {
  val p = LocalPal.current
  Box(modifier.glass(22.dp).clip(RoundedCornerShape(22.dp)).heightIn(min = 96.dp).then(if (desc != null) Modifier.clearAndSetSemantics { contentDescription = desc } else Modifier)) {
    if (chart != null) Box(Modifier.matchParentSize(), contentAlignment = Alignment.BottomCenter) { chart() }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 13.dp)) {
      Txt(label, Ty.Sub, p.grey)
      MonoUnit(value, unit?.let { " $it" }, 24, 13)
      if (bar != null) ProgressBar(bar, modifier = Modifier.padding(top = 8.dp))
      if (chart != null) Spacer(Modifier.height(if (bigText()) 26.dp else 8.dp))
    }
  }
}

/** 一张卡里并排几格：「2.0 GB 占用 | 1 台 使用中 | 3 份 快照」 */
@Composable
fun NumCells(cells: List<Pair<String, String>>, modifier: Modifier = Modifier) {
  val p = LocalPal.current
  Row(modifier.fillMaxWidth().glass().height(IntrinsicSize.Min).padding(vertical = 14.dp)) {
    cells.forEachIndexed { i, (num, name) ->
      if (i > 0) Box(Modifier.width(1.dp).fillMaxHeight().background(p.track))
      Column(Modifier.weight(1f).padding(horizontal = 6.dp).semantics(mergeDescendants = true) {}, horizontalAlignment = Alignment.CenterHorizontally) {
        Txt(num, Ts(18, 25, Ty.Num.weight), align = TextAlign.Center)
        Txt(name, Ty.Sub, p.grey, align = TextAlign.Center)
      }
    }
  }
}

/** 一段颜色（[StackBar]、图例用） */
class Part(val name: String, val value: Long, val color: Color)

/** 一条里几种颜色（已用空间），段和段之间空 3 */
@Composable
fun StackBar(parts: List<Part>, modifier: Modifier = Modifier, height: Dp = 14.dp, desc: String? = null) {
  val track = LocalPal.current.track
  Canvas(modifier.fillMaxWidth().height(height).clip(RoundedCornerShape(height / 2)).then(if (desc != null) Modifier.semantics { contentDescription = desc } else Modifier)) {
    val all = parts.sumOf { it.value }
    if (all <= 0) return@Canvas drawRect(track)
    val gap = 3.dp.toPx()
    val live = parts.filter { it.value > 0 }
    val room = size.width - gap * (live.size - 1)
    var x = 0f
    for (q in live) {
      val w = room * q.value / all
      drawRect(q.color, Offset(x, 0f), Size(w, size.height))
      x += w + gap
    }
  }
}

/** 进度环；fraction = null 是不知道多久（静止的四分之一段）。中间放数字 */
@Composable
fun Ring(fraction: Float?, modifier: Modifier = Modifier, size: Dp = 184.dp, stroke: Dp = 13.dp, color: Color = LocalPal.current.accent, track: Color = LocalPal.current.track, desc: String? = null, content: @Composable () -> Unit = {}) {
  val still = rememberReduceMotion()
  val at = remember { Animatable(fraction ?: 0f) }
  LaunchedEffect(fraction, still) { if (fraction != null) if (still) at.snapTo(fraction) else at.animateTo(fraction, tween(Motion.PROGRESS, easing = LinearEasing)) }
  val say = Modifier.semantics(mergeDescendants = true) {
    if (desc != null) contentDescription = desc
    progressBarRangeInfo = if (fraction == null) ProgressBarRangeInfo.Indeterminate else ProgressBarRangeInfo(fraction.coerceIn(0f, 1f), 0f..1f)
  }
  Box(modifier.size(size).then(say), contentAlignment = Alignment.Center) {
    Canvas(Modifier.size(size)) {
      val w = stroke.toPx()
      val o = Offset(w / 2, w / 2)
      val s = Size(this.size.width - w, this.size.height - w)
      drawArc(track, 0f, 360f, false, o, s, style = Stroke(w))
      val f = if (fraction == null) 0.25f else at.value.coerceIn(0f, 1f)
      if (f > 0f) drawArc(color, -90f, 360f * f, false, o, s, style = Stroke(w, cap = StrokeCap.Round))
    }
    content()
  }
}

/** 步骤前面的圆（28）：做完 = 实心勾，正在做 = 一圈主题色 + 数字（number = null 时是圆点），没到 = 灰底数字（或空圈） */
@Composable
fun StepDot(done: Boolean, now: Boolean, number: Int?, size: Dp = 28.dp) {
  val p = LocalPal.current
  val w = 2.dp
  Box(
    Modifier.size(size).drawBehind {
      if (done) drawCircle(p.accent)
      else if (now) drawCircle(p.accent, this.size.minDimension / 2 - w.toPx() / 2, style = Stroke(w.toPx()))
      else if (number != null) drawCircle(p.track) else drawCircle(p.track, this.size.minDimension / 2 - w.toPx() / 2, style = Stroke(w.toPx()))
      if (now && number == null) drawCircle(p.accent, this.size.minDimension * 0.18f)
    }.clearAndSetSemantics {},
    contentAlignment = Alignment.Center,
  ) {
    if (done) AppIcon(Ic.Check, null, p.onAccent, size * 0.56f)
    else if (number != null) SmallScale { Txt(number.toString(), Ty.Label, if (now) p.accentText else p.grey) }
  }
}

/** 固定大小的圆、方块里的字：最多跟着系统字号放大两成，再大就出格了（旁边都另外写着） */
@Composable
internal fun SmallScale(content: @Composable () -> Unit) {
  val d = LocalDensity.current
  CompositionLocalProvider(LocalDensity provides Density(d.density, minOf(d.fontScale, 1.2f)), content = content)
}

// ---------------- 系统、虚拟机的小图 ----------------

/** 系统的版本号方块（44，详情页 88）：每个版本一种颜色；version = null（说不准）放系统图标。maker = 厂商系统（粉） */
@Composable
fun VersionTile(version: String?, size: Dp = 44.dp, maker: Boolean = false) {
  val (a, b) = if (maker) VC_MAKER else VC[version?.takeWhile { it.isDigit() }?.toIntOrNull()] ?: VC_OTHER
  Box(
    Modifier.size(size).clip(RoundedCornerShape(size * 0.3f)).background(Brush.linearGradient(listOf(a, b))).clearAndSetSemantics {}, contentAlignment = Alignment.Center,
  ) {
    if (version == null) AppIcon(Ic.Layers, null, Color.White, size * 0.5f)
    else Txt(version, tileNum(size, 0.4f), Color.White, maxLines = 1)
  }
}

/** 方块里的字按方块的大小定，不跟着系统字号变 */
@Composable
private fun tileNum(size: Dp, k: Float): Ts {
  val sp = (size.value * k / LocalDensity.current.fontScale)
  return Ts(sp.toInt().coerceAtLeast(8), (sp * 1.3f).toInt().coerceAtLeast(10), androidx.compose.ui.text.font.FontWeight.Bold)
}

private val VC = mapOf<Int?, Pair<Color, Color>>(
  17 to (Color(0xFF5B9BFF) to Color(0xFF2F6BF0)), 16 to (Color(0xFF9A86FF) to Color(0xFF6A4DE6)), 15 to (Color(0xFF3CC3C0) to Color(0xFF148A92)),
  14 to (Color(0xFF4CC586) to Color(0xFF128A4C)), 13 to (Color(0xFF7C93F5) to Color(0xFF4457CF)),
)
private val VC_MAKER = Color(0xFFF390AE) to Color(0xFFC9507F)
private val VC_OTHER = Color(0xFF9AA5BC) to Color(0xFF65708A)

/** 虚拟机的小头像（44）：它的壁纸 + 安卓版本号 */
@Composable
fun WallAvatar(id: String, version: String?, size: Dp = 44.dp) {
  Box(Modifier.size(size).clip(RoundedCornerShape(size * 0.3f)).clearAndSetSemantics {}, contentAlignment = Alignment.Center) {
    WallPicture(wallOf(id), Modifier.size(size))
    if (version != null) Txt(version, tileNum(size, 0.38f), Color.White, maxLines = 1)
  }
}
