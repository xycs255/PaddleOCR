package com.xycs.vmbench

import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.draw.drawBehind
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// v147 样稿第 5 节里新的组件：选项组、正在读取条、后果说明、工具按钮、权限项、另一台的卡片。
// 手机图在 PhonePicture.kt；按钮、列表行、状态字在 Components.kt；开关、对话框在 Controls.kt；标题栏、底部导航在 Shell.kt。

/** 字很大（系统里把字调大了）：并排放不下的改成上下放 */
@Composable
internal fun bigText(): Boolean = LocalDensity.current.fontScale > 1.25f

/** 一行字现在有多高（跟着系统字号变）。图标要和第一行字对齐时，放在这么高的一格里居中；至少 min，免得字小时图标被压扁。
 * 按字号算：安卓 14 起大字号不是等比放大的，Compose 保的是行高和字号的比例，直接换算行高会偏小 */
@Composable
internal fun lineHeight(ts: Ts, min: Dp = Dim.IconRow): Dp = (with(LocalDensity.current) { ts.size.sp.toDp() } * ts.line / ts.size).coerceAtLeast(min)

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
    val b = 2.dp.toPx()
    drawRoundRect(p.selected, Offset(x, 0f), Size(w, size.height), r)
    drawRoundRect(if (enabled) p.violet else p.edge, Offset(x + b / 2, b / 2), Size(w - b, size.height - b), CornerRadius(r.x - b / 2), style = Stroke(b))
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
  val m = if (!box) Modifier else Modifier.background(shade(if (on) p.selected else p.selected.copy(alpha = 0f)))
    .border(2.dp, shade(if (!on) p.violet.copy(alpha = 0f) else if (enabled) p.violet else p.edge), shape)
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
      Txt(o.name, if (on) Ty.Button else Ty.Option, shade(if (!enabled) p.grey else if (on) p.violetText else p.ink), maxLines = 1)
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
        Txt(o.name, if (on) Ty.Note else Ty.Row, shade(if (!enabled) p.grey else if (on) p.violetText else p.ink), Modifier.weight(1f, fill = false))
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
    modifier.fillMaxWidth().clip(RoundedCornerShape(Dim.RCard)).background(p.surface).heightIn(min = 84.dp).padding(horizontal = 16.dp, vertical = 13.dp),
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
