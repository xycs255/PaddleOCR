package com.xycs.vmbench

import androidx.compose.ui.layout.layout
import androidx.compose.runtime.compositionLocalOf
import android.view.WindowManager
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.StartOffset
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

// 待删：旧页面还在用的零件，样子已经换成新的颜色和圆角，够用就行。新页面用 Kit.kt 里的；一个零件没人用了就从这里删掉，全空了删文件。

/** 页面左右留多少：旧零件（卡片、分组、标题）自己带着边距；放进 [SubPage]、[TabPage] 时页面已经留了，这里是 0 */
internal val LocalEdge = compositionLocalOf { Dim.Edge }

/** 选项组里的一项：名字 + 一句说明。enabled = false 点不动（说明里写原因，比如「系统没给」） */
class Option(val name: String, val sub: String? = null, val enabled: Boolean = true)

/** 横排选项的选中框：只有一个，换一项时 160 毫秒滑过去；-1（都没选）不画，从 -1 选上时直接出现 */
@Composable
private fun Modifier.slidingBox(selected: Int, count: Int, enabled: Boolean): Modifier {
  val p = LocalPal.current
  val still = rememberReduceMotion()
  val at = remember { Animatable(selected.toFloat()) }
  LaunchedEffect(selected, still) {
    if (selected < 0) return@LaunchedEffect
    if (still || at.value < 0f) at.snapTo(selected.toFloat()) else at.animateTo(selected.toFloat(), tween(Motion.OPTION, easing = Motion.Ease))
  }
  if (selected < 0) {
    LaunchedEffect(Unit) { at.snapTo(-1f) }
    return this
  }
  return drawBehind {
    val w = size.width / count
    val x = (if (still || at.value < 0f) selected.toFloat() else at.value) * w
    val r = CornerRadius(Dim.ROption.toPx())
    drawRoundRect(p.thumb, Offset(x, 0f), Size(w, size.height), r)
  }
}

/**
 * 选项组（定位、相机、处理器、内存、深浅）：灰底上几个等宽的选项，单选。有说明的每项高 64，没有的高 44。
 * 一行放不下（选项多、字调大了）自动变成竖着的列表；vertical = true 直接竖着（系统这种名字长的）。label 是读屏念的组名。
 * 左右不留边：自己放在 padding(horizontal = Dim.Edge) 里。
 */
@Composable
fun OptionGroup(
  options: List<Option>, selected: Int, onSelect: (Int) -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, label: String? = null,
  vertical: Boolean = false, badges: Map<Int, @Composable () -> Unit> = emptyMap(),
) {
  val p = LocalPal.current
  val base = modifier.fillMaxWidth().selectableGroup().then(if (label != null) Modifier.semantics { contentDescription = label } else Modifier)
    .clip(RoundedCornerShape(Dim.RGroup)).background(p.tonal).padding(4.dp)
  if (vertical) {
    Column(base) { options.forEachIndexed { i, o -> OptionRow(o, i == selected, enabled && o.enabled, badges[i]) { onSelect(i) } } }
    return
  }
  val tm = rememberTextMeasurer()
  val d = LocalDensity.current
  BoxWithConstraints(base) {
    val w = constraints.maxWidth
    val names = options.map { it.name + "\n" + it.sub }
    val fits = remember(names, w, d.density, d.fontScale, badges.keys) {
      val room = w / options.size - with(d) { 8.dp.roundToPx() }
      options.indices.all { i -> options[i].fits(tm, room - if (i in badges) with(d) { 28.dp.roundToPx() } else 0) }
    }
    if (fits) Row(Modifier.slidingBox(selected, options.size, options.getOrNull(selected)?.let { enabled && it.enabled } ?: true)) {
      options.forEachIndexed { i, o -> OptionCell(o, i == selected, enabled && o.enabled, badges[i], Modifier.weight(1f)) { onSelect(i) } }
    } else Column { options.forEachIndexed { i, o -> OptionRow(o, i == selected, enabled && o.enabled, badges[i]) { onSelect(i) } } }
  }
}

private fun Option.fits(tm: TextMeasurer, room: Int): Boolean =
  tm.measure(name, Ty.Button.style(Color.Black), maxLines = 1, softWrap = false).size.width <= room &&
    (sub == null || tm.measure(sub, Ty.Tiny.style(Color.Black), maxLines = 1, softWrap = false).size.width <= room)

@Composable
private fun Modifier.option(on: Boolean, enabled: Boolean, box: Boolean, onClick: () -> Unit): Modifier {
  val p = LocalPal.current
  val src = remember { MutableInteractionSource() }
  val shape = RoundedCornerShape(Dim.ROption)
  // 没选中的颜色只把透明度去掉，淡过去时不发黑
  val m = if (!box) Modifier else Modifier.background(shade(if (on) p.thumb else p.thumb.copy(alpha = 0f)))
  return feel(src, enabled, Dim.ROption, area = !on).clip(shape).then(m)
    .selectable(on, src, null, enabled, Role.RadioButton) { if (!on) onClick() }
}

@Composable
private fun OptionCell(o: Option, on: Boolean, enabled: Boolean, badge: (@Composable () -> Unit)?, modifier: Modifier, onClick: () -> Unit) {
  val p = LocalPal.current
  Column(
    modifier.option(on, enabled, false, onClick).heightIn(min = if (o.sub != null) 64.dp else Dim.Touch).padding(4.dp),
    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(1.dp, Alignment.CenterVertically),
  ) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      Txt(o.name, if (on) Ty.Button else Ty.Option, shade(if (!enabled) p.grey else if (on) p.thumbText else p.ink), maxLines = 1)
      if (badge != null) {
        Spacer(Modifier.width(6.dp))
        badge()
      }
    }
    if (o.sub != null) Txt(o.sub, Ty.Tiny, shade(if (on) p.ink else p.grey), maxLines = 1, align = TextAlign.Center)
  }
}

@Composable
private fun OptionRow(o: Option, on: Boolean, enabled: Boolean, badge: (@Composable () -> Unit)?, onClick: () -> Unit) {
  val p = LocalPal.current
  Row(
    Modifier.fillMaxWidth().option(on, enabled, true, onClick).heightIn(min = if (o.sub != null) 64.dp else 48.dp).padding(horizontal = 14.dp, vertical = 8.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Column(Modifier.weight(1f)) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Txt(o.name, if (on) Ty.Note else Ty.Row, shade(if (!enabled) p.grey else if (on) p.thumbText else p.ink), Modifier.weight(1f, fill = false))
        if (badge != null) {
          Spacer(Modifier.width(8.dp))
          badge()
        }
      }
      if (o.sub != null) Txt(o.sub, Ty.Sub, shade(if (on) p.ink else p.grey))
    }
    if (on) {
      Spacer(Modifier.width(12.dp))
      AppIcon(Ic.Check, null, if (enabled) p.violetText else p.grey, Dim.IconRow)
    }
  }
}

/**
 * 正在读取条：高 72、琥珀底，「正在读取你的大概位置 / 10:21 开始 / 关掉定位」。同时读两样就叠两条，间距 8。
 * action = null 时是安静的样子：surface 底、眼睛图标、没有按钮（「现在没在读你的位置」）。左右不留边。
 */
@Composable
fun ReadingBar(title: String, sub: String?, icon: ImageVector = Ic.Eye, action: Pair<String, () -> Unit>? = null, modifier: Modifier = Modifier) {
  val p = LocalPal.current
  val on = action != null
  val fg = if (on) p.onAmber else p.ink
  val stack = bigText()
  Column(
    modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }.clip(RoundedCornerShape(Dim.RCard)).background(if (on) p.amber else p.surface)
      .heightIn(min = 72.dp).padding(start = 16.dp, end = if (on) 14.dp else 16.dp, top = 10.dp, bottom = 10.dp),
    verticalArrangement = Arrangement.Center,
  ) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      AppIcon(icon, null, fg, Dim.IconButton)
      Spacer(Modifier.width(12.dp))
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
        Txt(title, Ty.Bar, fg)
        if (sub != null) Txt(sub, Ty.Sub, if (on) fg else p.grey)
      }
      if (action != null && !stack) {
        Spacer(Modifier.width(12.dp))
        AmberButton(action)
      }
    }
    if (action != null && stack) {
      Spacer(Modifier.height(8.dp))
      AmberButton(action, Modifier.padding(start = 36.dp))
    }
  }
}

/**
 * 现在真的在读手机的什么：定位、相机、传感器一样一条，点右边马上关掉那一样。没在读就什么都不画。
 * 权限页和画面工具共用；要写的都在 Readings.now 里（引擎推来的状态），不要在这里另外问引擎：那些不是 Compose 的状态，变了不会重画。副标题写在用的那几样和开始的时间
 */
@Composable
fun ReadingBars(c: VmConfig, modifier: Modifier = Modifier) {
  val r = Readings.now
  if (!r.any) return
  fun sub(what: String, since: Long) = listOfNotNull(what.ifEmpty { null }, if (since > 0) clock(since) + " 开始" else null).joinToString("，").ifEmpty { null }
  Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
    if (r.loc != LocRead.None) ReadingBar(
      if (r.loc == LocRead.Fine) "正在读取你的准确位置" else "正在读取你的大概位置", sub("", r.locSince), Ic.Location,
      "关掉定位" to { engine.setLocation(c, DevHub.OFF, c.lat, c.lng) },
    )
    if (r.camera) ReadingBar("正在读取你的镜头", sub(r.cameraWhat, r.cameraSince), Ic.Camera, "关掉相机" to { engine.setCamera(c, CamHub.OFF) })
    if (r.sensors) ReadingBar("正在读取你的晃动", sub(r.sensorsWhat, r.sensorsSince), Ic.Sensors, "关掉传感器" to { engine.setSensors(c, false) })
  }
}

@Composable
private fun AmberButton(action: Pair<String, () -> Unit>, modifier: Modifier = Modifier) {
  val p = LocalPal.current
  val shape = RoundedCornerShape(Dim.ButtonSmall / 2)
  Box(
    modifier.heightIn(min = Dim.ButtonSmall).tap(action.second, ring = Dim.ButtonSmall / 2).clip(shape).border(1.dp, p.onAmber, shape).padding(horizontal = 14.dp),
    contentAlignment = Alignment.Center,
  ) { Txt(action.first, Ty.Button, p.onAmber) }
}

/** 后果说明：警告图标 + 标题 + 说明。danger = 会删数据（图标和标题红色）。放在最后一行列表下面 16 到 24。左右不留边 */
@Composable
fun Consequence(title: String, text: String?, danger: Boolean = false, icon: ImageVector = Ic.Warn, modifier: Modifier = Modifier) {
  val p = LocalPal.current
  val c = if (danger) p.red else p.ink
  Row(modifier.fillMaxWidth()) {
    AppIcon(icon, null, c, Dim.IconRow, Modifier.height(lineHeight(Ty.Note)))
    Spacer(Modifier.width(Dim.IconGap))
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
      Txt(title, Ty.Note, c)
      if (text != null) Txt(text, Ty.Body, p.grey)
    }
  }
}

/**
 * 工具按钮：图标 24 + 字 13，高 72，一行放四个（Modifier.weight(1f)）。active = 正在用（在录屏）：图标放进 36 的琥珀圆，label 写「停止 01:24」。
 * on = 开着但不是「正在用」（比如小键盘打开着）：图标和字用 violetText。red = 重启、关机、强制停止。
 */
@Composable
fun ToolButton(icon: ImageVector, label: String, onClick: () -> Unit, modifier: Modifier = Modifier, active: Boolean = false, on: Boolean = false, enabled: Boolean = true, red: Boolean = false) {
  val p = LocalPal.current
  val fg = if (!enabled) p.grey else if (red) p.red else if (on) p.violetText else p.ink
  Column(
    modifier.heightIn(min = 72.dp).tap(onClick, enabled, area = true).padding(vertical = 4.dp),
    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
  ) {
    if (active) Disc(icon, inUse = true) else AppIcon(icon, null, fg, Dim.IconButton)
    Spacer(Modifier.height(if (active) 2.dp else 8.dp))
    Txt(label, Ty.Sub, fg, align = TextAlign.Center)
  }
}

/** 36 的圆里一个 20 的图标：平时灰底，inUse（正在用）时琥珀底 */
@Composable
fun Disc(icon: ImageVector, inUse: Boolean = false) {
  val p = LocalPal.current
  Box(Modifier.size(36.dp).clip(CircleShape).background(if (inUse) p.amber else p.tonal), contentAlignment = Alignment.Center) {
    AppIcon(icon, null, if (inUse) p.onAmber else p.ink, Dim.IconDisc)
  }
}

/** 权限项（首页手机图旁边）：圆图标 + 「定位 · 使用中」 + 「大概」 */
@Composable
fun PermItem(icon: ImageVector, label: String, value: String, inUse: Boolean = false, onClick: (() -> Unit)? = null) {
  val p = LocalPal.current
  Row(Modifier.tap(onClick, area = true).semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically) {
    Disc(icon, inUse)
    Spacer(Modifier.width(12.dp))
    Column(Modifier.weight(1f)) {
      Txt(if (inUse) "$label · 使用中" else label, Ty.Sub, p.grey)
      Txt(value, Ty.Button)
    }
  }
}

/** 另一台的卡片（id 给了，点进去时手机图和名字会长过去）：小手机图 + 名字（点了进这台的页面）+ 一行状态 + 描边按钮（「换到这台」「开机」）。action = null 不放按钮。左右不留边 */
@Composable
fun VmCard(
  name: String, sub: String, face: PhoneFace, onOpen: () -> Unit, action: String?, onAction: () -> Unit,
  actionDesc: String? = null, enabled: Boolean = true, subColor: Color? = null, step: Int = 0, modifier: Modifier = Modifier, id: String? = null,
) {
  val p = LocalPal.current
  val stack = bigText()
  Column(
    modifier.fillMaxWidth().glass().heightIn(min = 84.dp).padding(horizontal = 16.dp, vertical = 13.dp),
    verticalArrangement = Arrangement.Center,
  ) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      PhonePicture(face, 28.dp, if (id == null) Modifier else Modifier.sharedPhone(id, 28.dp, face, step = step), step = step)
      Spacer(Modifier.width(14.dp))
      Column(
        Modifier.weight(1f).heightIn(min = 48.dp).tap(onOpen, label = "管理$name", area = true), verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
      ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          Txt(name, Ty.Section, modifier = Modifier.weight(1f, fill = false).then(if (id == null) Modifier else Modifier.sharedName(id, name, Ty.Section)), maxLines = 2)
          Spacer(Modifier.width(2.dp))
          AppIcon(Ic.Chevron, null, p.grey, Dim.IconLink)
        }
        Txt(sub, Ty.Sub, subColor ?: p.grey)
      }
      if (action != null && !stack) {
        Spacer(Modifier.width(12.dp))
        PillButton(action, onAction, kind = PillKind.Outline, enabled = enabled, desc = actionDesc)
      }
    }
    if (action != null && stack) {
      Spacer(Modifier.height(10.dp))
      PillButton(action, onAction, Modifier.fillMaxWidth(), PillKind.Outline, enabled = enabled, desc = actionDesc)
    }
  }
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
  size: Dp = 44.dp,
  bg: Color = Color.Transparent,
  tint: Color = LocalPal.current.ink,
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
      if (bg == Color.Transparent) Modifier.size(size).glass(size / 2) else Modifier.size(size).clip(CircleShape).background(if (enabled) bg else p.tonal),
      contentAlignment = Alignment.Center,
    ) {
      AppIcon(icon, null, if (enabled) tint else p.grey, iconSize)
    }
  }
}

/**
 * 按钮的种类：Primary 主按钮（每页最多一个）；Secondary 灰按钮；Quit 灰底红字（关机、删除）；Danger 危险按钮（红边，会删东西的）；
 * Outline 描边按钮（高 44）
 */
enum class PillKind { Primary, Secondary, Danger, Quit, Outline }

/**
 * 按钮。height 默认按种类：主按钮、危险按钮 56，灰按钮 48，描边 44；对话框里的写 48.dp。字多了会换行，按钮跟着长高。
 * pad = 左右留的空：描边按钮 18，一行里挤着好几样东西时才写 14.dp。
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
  pad: Dp = if (kind == PillKind.Outline) 18.dp else 14.dp,
) {
  val p = LocalPal.current
  val on = enabled && busy == null
  val bg = if (on && kind == PillKind.Primary) p.violet else p.tonal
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
      .padding(horizontal = pad, vertical = 8.dp),
    horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically,
  ) {
    if (icon != null && busy == null) {
      AppIcon(icon, null, fg, 20.dp)
      Spacer(Modifier.width(8.dp))
    }
    Txt(busy ?: text, if (kind == PillKind.Primary && height > Dim.Button) Ty.Section else Ty.Button, fg, align = TextAlign.Center)
  }
}

/** 文字链接：高 44，14/600。去别的页时 arrow = true（后面带小箭头）；pad 是左右留的空，要和Dim.Edge对齐就写 0.dp */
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
      .background(p.tonal).padding(horizontal = 16.dp, vertical = 8.dp),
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

/** 卡片：左右离屏幕边 20（已含），圆角 20，内边距 16，没有阴影。onClick 不为空时整张卡可点 */
@Composable
fun AppCard(
  modifier: Modifier = Modifier,
  color: Color = LocalPal.current.glass,
  padding: PaddingValues = PaddingValues(16.dp),
  borderColor: Color? = null,
  onClick: (() -> Unit)? = null,
  content: @Composable ColumnScope.() -> Unit,
) {
  val shape = RoundedCornerShape(Dim.RCard)
  Column(
    modifier.padding(horizontal = LocalEdge.current).fillMaxWidth()
      .tap(onClick, true, Role.Button, ring = Dim.RCard)
      .glass(fill = color)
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
    Modifier.fillMaxWidth().padding(start = LocalEdge.current, end = LocalEdge.current, top = top).heightIn(min = 32.dp),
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

/** 列表行左右再缩进多少：放在 [ListGroup]、卡片里是 16，面板里面板自己留了是 0 */
internal val LocalRowInset = staticCompositionLocalOf { 16.dp }

/** 一组列表行，外面是一张玻璃卡；面板、对话框里（[LocalRowInset] 是 0）不画卡 */
@Composable
fun ListGroup(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
  if (LocalRowInset.current == 0.dp) Column(modifier.fillMaxWidth(), content = content)
  else Column(modifier.padding(horizontal = LocalEdge.current).fillMaxWidth().glass().padding(vertical = 6.dp), content = content)
}

/** 列表行的骨架：图标 + 从文字开始画的分隔线 + 里面的东西。点击、开关的语义由 click 加 */
@Composable
internal fun RowFrame(
  leading: (@Composable () -> Unit)?, minHeight: Dp, @Suppress("UNUSED_PARAMETER") divider: Boolean, modifier: Modifier = Modifier, click: Modifier = Modifier, content: @Composable RowScope.() -> Unit,
) {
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
 * enabled = false：字变灰、点不动，箭头换成锁，value 写原因（「先关机」）。danger = 标题用红色。（线总是从文字开始）。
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

/** 琥珀小标签：「定位使用中」。只有「正在用」「已经给出去」才用 */
@Composable
fun AmberTag(text: String) {
  val p = LocalPal.current
  Box(Modifier.heightIn(min = 20.dp).clip(RoundedCornerShape(Dim.RAmber)).background(p.amber).padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
    Txt(text, Ty.Tag, p.onAmber, maxLines = 1)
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

// ---------------- 分段标签 ----------------

/** 没有说明的选项组（核数、分辨率、深浅）：整体当单选组读；放不下就竖着排。badges 给某一项后面挂东西 */
@Composable
fun SegTabs(
  items: List<String>,
  selected: Int,
  onSelect: (Int) -> Unit,
  enabled: Boolean = true,
  badges: Map<Int, @Composable () -> Unit> = emptyMap(),
  modifier: Modifier = Modifier,
) = OptionGroup(items.map { Option(it) }, selected, onSelect, modifier, enabled = enabled, badges = badges)

// ---------------- 筛选 / 命令小标签 ----------------

/** 筛选标签（日志页：全部 / 开机步骤 / 出错 N / 历史 N）。看上去 36 高，点击区 44 */
@Composable
fun FilterChipBtn(text: String, selected: Boolean, onClick: () -> Unit, count: Int? = null, countTone: Tone = Tone.Danger) {
  val p = LocalPal.current
  Box(Modifier.heightIn(min = Dim.Touch).selectable(selected, remember { MutableInteractionSource() }, null, true, Role.RadioButton, onClick), contentAlignment = Alignment.Center) {
    Row(
      Modifier.heightIn(min = 36.dp).clip(RoundedCornerShape(18.dp)).background(if (selected) p.violet else p.tonal).padding(horizontal = 14.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Txt(text, Ty.Link, if (selected) p.onViolet else p.ink)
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
        CodeText("+", 12, p.violetText, weight = FontWeight.SemiBold)
        Spacer(Modifier.width(4.dp))
      }
      CodeText(text, 12, p.grey, maxLines = 1)
    }
  }
}

// ---------------- 选项卡 ----------------

/** 单选卡片（引擎、要复制哪台）：选中 2 的 violet 边、名字变色、右边打勾；content 放卡片下半部分（比如对比块） */
@Composable
fun ChoiceCard(
  title: String,
  sub: String,
  selected: Boolean,
  onClick: () -> Unit,
  enabled: Boolean = true,
  icon: ImageVector? = null,
  badge: String? = null,
  badgeTone: Tone? = null,
  subTone: Tone? = null,
  content: (@Composable ColumnScope.() -> Unit)? = null,
  modifier: Modifier = Modifier,
) {
  val p = LocalPal.current
  val shape = RoundedCornerShape(Dim.RCard)
  val src = remember { MutableInteractionSource() }
  Column(
    modifier.padding(horizontal = LocalEdge.current).fillMaxWidth()
      .then(if (!enabled) Modifier.semantics { disabled() } else Modifier)
      .feel(src, enabled, Dim.RCard)
      .clip(shape).background(p.glass).border(2.dp, if (selected) p.violet else Color.Transparent, shape)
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
 * highlight 是 text 里要加粗的一段；action = 右边一个小按钮（名字 to 点击），字很大时放到下面。「删掉以前先说清楚」的那种用 Kit.kt 的 Consequence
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
  val below = action != null && bigText()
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
    modifier.then(if (outer) Modifier.padding(horizontal = LocalEdge.current) else Modifier).fillMaxWidth()
      .then(if (outer) Modifier.glass() else Modifier.clip(RoundedCornerShape(Dim.ROption)).background(p.tonal))
      .padding(horizontal = if (outer) 16.dp else 12.dp, vertical = if (outer) 14.dp else 10.dp),
    verticalAlignment = if (action != null && !below) Alignment.CenterVertically else Alignment.Top,
  ) {
    if (icon != null) {
      AppIcon(icon, null, tone.fg(p).takeIf { tone != Tone.Neutral } ?: p.ink, if (outer) Dim.IconRow else 18.dp, Modifier.height(if (outer) lineHeight(Ty.Body) else lineHeight(Ty.Small, 18.dp)))
      Spacer(Modifier.width(if (outer) 12.dp else 10.dp))
    }
    Column(Modifier.weight(1f)) {
      BasicText(body, style = (if (outer) Ty.Body else Ty.Small).style(fg))
      if (action != null && below) ChipButton(action.first, action.second, modifier = Modifier.padding(top = 10.dp))
    }
    if (action != null && !below) {
      Spacer(Modifier.width(12.dp))
      ChipButton(action.first, action.second)
    }
  }
}

/** 标题、说明右边的链接：字贴着右边、不把这一行撑高，能点的地方还是 48（往上下左边多出去） */
@Composable
internal fun SideLink(text: String, onClick: () -> Unit, enabled: Boolean = true) {
  val p = LocalPal.current
  Box(
    Modifier.layout { m, k ->
      val b = m.measure(k.copy(minWidth = 0, minHeight = 0))
      val h = minOf(b.height, 24.sp.roundToPx())  // 跟着字号长，不然字大时和旁边的对不齐
      val w = b.width - 12.dp.roundToPx()
      layout(w, h) { b.place(w - b.width, (h - b.height) / 2) }
    }.heightIn(min = Dim.Touch).widthIn(min = Dim.Touch).tap(onClick, enabled, Role.Button).padding(start = 12.dp),
    contentAlignment = Alignment.CenterEnd,
  ) { Txt(text, Ty.Link, if (enabled) p.violetText else p.grey) }
}
