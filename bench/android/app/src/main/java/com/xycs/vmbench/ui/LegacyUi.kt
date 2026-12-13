package com.xycs.vmbench

// 旧页面用的控件（miuix 版）：新页面不要用；全部页面换成新样稿后整个文件删掉。颜色通过 Pal 的旧名字跟着新配色走。

import android.view.MotionEvent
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import java.util.Locale
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.LinearProgressIndicator
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.ProgressIndicatorDefaults
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Slider
import top.yukonga.miuix.kmp.basic.SliderDefaults
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.extra.SuperArrow
import top.yukonga.miuix.kmp.extra.SuperDropdown
import top.yukonga.miuix.kmp.extra.SuperSwitch
import top.yukonga.miuix.kmp.utils.overScrollVertical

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
      contentPadding = PaddingValues(top = pad.calculateTopPadding(), bottom = pad.calculateBottomPadding() + 24.dp + LocalNavInset.current),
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

@Composable
fun Gap(h: Dp) = Spacer(Modifier.height(h))

// ---------------- 从旧 Pages.kt 搬来的小部件 ----------------

/** 虚拟机画面缩略图：开着并且有画面时是真画面（点它 = onClick），否则是手机图标 */
@Composable
fun VmThumb(c: VmConfig, width: Dp, onClick: () -> Unit) {
  val pal = LocalPal.current
  val r = engine.screenSize(c)
  val h = width * r[1] / r[0]
  val click by rememberUpdatedState(onClick)
  val live = engine.isRunning(c) && engine.stage >= 8
  Box(
    Modifier.size(width, h).clip(RoundedCornerShape(width / 7)).background(pal.thumbBg).clickable { click() },
    contentAlignment = Alignment.Center,
  ) {
    if (live) {
      AndroidView(
        factory = { ctx ->
          VmScreen(ctx, r[0], r[1]).apply {
            setOnTouchListener { v, e ->
              if (e.action == MotionEvent.ACTION_UP) v.performClick()
              true
            }
            setOnClickListener { click() }
          }
        },
        modifier = Modifier.fillMaxSize(),
      )
    } else {
      Icon(Ic.Phone, null, tint = Color.White.copy(alpha = 0.5f), modifier = Modifier.size(width / 3))
    }
  }
}

/** 虚线框的按钮（新建虚拟手机） */
@Composable
fun DashedButton(text: String, onClick: () -> Unit) {
  val pal = LocalPal.current
  Row(
    Modifier.padding(horizontal = 12.dp).padding(bottom = 12.dp).fillMaxWidth().clip(RoundedCornerShape(16.dp))
      .drawBehind {
        drawRoundRect(pal.text2.copy(alpha = 0.45f), cornerRadius = CornerRadius(16.dp.toPx()),
          style = Stroke(1.5.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f))))
      }
      .clickable(onClick = onClick).padding(vertical = 20.dp),
    horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically,
  ) {
    Icon(Ic.Plus, null, tint = pal.primaryText, modifier = Modifier.size(20.dp))
    Text(text, fontSize = 16.sp, color = pal.primaryText, fontWeight = FontWeight.Medium, modifier = Modifier.padding(start = 6.dp))
  }
}

@Composable
fun Progress(p: Float?, color: Color = LocalPal.current.primary, modifier: Modifier = Modifier) {
  LinearProgressIndicator(progress = p, modifier = modifier.fillMaxWidth(),
    colors = ProgressIndicatorDefaults.progressIndicatorColors(foregroundColor = color))
}

/** 硬件编辑（核数 / 内存 / 分辨率 / DPI）：旧页面用，新页面用 HardwareCard */
@Composable
fun HardwareEditor(cpus: Int, memMb: Int, res: Int, dpi: Int, enabled: Boolean,
  onCpus: (Int) -> Unit, onMem: (Int) -> Unit, onRes: (Int) -> Unit, onDpi: (Int) -> Unit) {
  val pal = LocalPal.current
  val maxC = VmStore.maxCpus()
  val cpuList = CPU_CHOICES.filter { it <= maxC }.ifEmpty { listOf(maxC) }
  Column(Modifier.padding(16.dp)) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      Text("处理器", fontSize = 16.sp, color = pal.text, modifier = Modifier.weight(1f))
      Text("手机有 ${VmStore.hostCores()} 核", fontSize = 13.sp, color = pal.text2)
    }
    Gap(10.dp)
    Segmented(cpuList.map { "$it 核" }, cpuList.indexOf(cpus).coerceAtLeast(0), enabled) { onCpus(cpuList[it]) }
    Gap(22.dp)
    val total = store.totalRamMb()
    val maxMem = maxOf(3072L, (total - 3072) / 512 * 512).toInt()
    val mem = (if (memMb > 0) memMb else VmStore.autoMemMb(total).toInt()).coerceIn(2048, maxMem)
    val heavy = mem > total * 0.45
    Row(verticalAlignment = Alignment.CenterVertically) {
      Text("内存", fontSize = 16.sp, color = pal.text, modifier = Modifier.weight(1f))
      Text(VmStore.memText(mem.toLong()), fontSize = 16.sp, color = if (heavy) pal.orange else pal.primaryText, fontWeight = FontWeight.Medium)
    }
    Gap(10.dp)
    Slider(value = mem.toFloat(), onValueChange = { onMem(((it / 512).toInt() * 512).coerceIn(2048, maxMem)) },
      valueRange = 2048f..maxMem.toFloat(), enabled = enabled,
      colors = SliderDefaults.sliderColors(foregroundColor = if (heavy) pal.orange else pal.primary))
    Text(
      if (heavy) "超过手机内存的 45%：手机内存紧时系统可能把整个 App 杀掉" else "手机共 ${VmStore.memText(total / 512 * 512)}，用到才真正占用",
      fontSize = 12.sp, color = if (heavy) pal.orange else pal.text2, modifier = Modifier.padding(top = 6.dp))
    Gap(22.dp)
    Text("屏幕", fontSize = 16.sp, color = pal.text)
    Gap(10.dp)
    Segmented(listOf("跟随手机") + VmStore.RES.map { "${it[0]}×${it[1]}" }, if (VmStore.isFollow(res)) 0 else res + 1, enabled) {
      onRes(if (it == 0) VmStore.followRes(VmStore.followQuality(res)) else it - 1)
    }
    if (VmStore.isFollow(res)) {
      Gap(8.dp)
      Segmented((0 until GuestGeometry.Q_COUNT).map { GuestGeometry.qualityLabel(it) }, VmStore.followQuality(res), enabled) { onRes(VmStore.followRes(it)) }
    }
    Text("${VmStore.resText(res)}。分辨率越高越清楚，也越吃手机 GPU；「跟随手机」按手机屏幕比例铺满", fontSize = 12.sp, color = pal.text2, modifier = Modifier.padding(top = 6.dp))
  }
  ChoiceRow("DPI（显示大小）", "越大字和图标越大", VmStore.DPIS.map { if (it == 0) "自动（${VmStore.autoDpiForRes(res)}）" else "$it" },
    VmStore.DPIS.indexOf(dpi).coerceAtLeast(0), enabled) { onDpi(VmStore.DPIS[it]) }
}

// ---------------- 从旧 DetailPages.kt 搬来的 ----------------

/** 开机的每一步和用时 */
@Composable
fun BootTimeline() {
  val pal = LocalPal.current
  val e = engine
  Column(Modifier.padding(vertical = 8.dp)) {
    for (i in VmEngine.STAGES.indices) {
      val done = i <= e.stage && (i < e.stage || e.stage == VmEngine.DONE)
      val on = i == e.stage && e.stage < VmEngine.DONE && e.running()
      Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Dot(if (done) pal.green else if (on) pal.orange else pal.text2.copy(alpha = 0.3f), 10.dp)
        Text(VmEngine.STAGES[i][1], fontSize = 14.sp, color = if (done || on) pal.text else pal.text2,
          fontWeight = if (on) FontWeight.Medium else FontWeight.Normal, modifier = Modifier.weight(1f).padding(start = 12.dp))
        val t = e.stageAt[i]
        Text(if (i == 0) "0 秒" else if (t > 0) String.format(Locale.ROOT, "%.0f 秒", t) else if (on) "…" else "", fontSize = 13.sp,
          color = pal.text2)
      }
    }
  }
}
