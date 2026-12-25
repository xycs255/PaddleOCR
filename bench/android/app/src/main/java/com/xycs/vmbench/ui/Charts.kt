package com.xycs.vmbench

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

// 进度、步骤、折线、指标块。画图的地方不在绘制时新建对象（Path / Stroke 复用），动画值只在绘制里读。

// ---------------- 进度条 ----------------

/** 进度条（高 6、圆角 3）。fraction = null 是「不知道多久」：一小段来回扫（移除动画时是静态的一小段） */
@Composable
fun ProgressBar(fraction: Float?, color: Color = LocalPal.current.accent, height: Dp = 6.dp, track: Color = LocalPal.current.track, modifier: Modifier = Modifier, desc: String? = null) {
  val sweep: State<Float>? = if (fraction == null) rememberPulse(1400) else null
  Box(
    modifier.fillMaxWidth().height(height).clip(RoundedCornerShape(height / 2)).background(track)
      .semantics {
        // 读屏：当成进度条（拿不到总量时是「不确定」）
        progressBarRangeInfo = if (fraction == null) ProgressBarRangeInfo.Indeterminate else ProgressBarRangeInfo(fraction.coerceIn(0f, 1f), 0f..1f)
        if (desc != null) contentDescription = desc
      }
      .drawBehind {
        val r = CornerRadius(size.height / 2)
        if (sweep == null) {
          val f = fraction!!.coerceIn(0f, 1f)
          if (f > 0f) drawRoundRect(color, size = Size(maxOf(size.height, size.width * f), size.height), cornerRadius = r)
        } else {
          val w = size.width * 0.35f
          val x = (size.width + w) * sweep.value - w
          val x0 = maxOf(0f, x)
          val x1 = minOf(size.width, x + w)
          if (x1 > x0) drawRoundRect(color, Offset(x0, 0f), Size(x1 - x0, size.height), r)
        }
      },
  )
}

/**
 * 10 段进度（开机的 10 步）：done 段 = 已完成的，current = 正在做的那段（会闪），failedAt = 停在这一段（红）。
 * doneColor 默认橙（开机中），失败记录 / 日志摘要里传成功色。
 */
@Composable
fun SegmentBar(
  total: Int = 10,
  done: Int,
  current: Int? = null,
  doneColor: Color = LocalPal.current.green,
  currentColor: Color = LocalPal.current.violet,
  failedAt: Int? = null,
  height: Dp = 6.dp,
  gap: Dp = 4.dp,
  blinkCurrent: Boolean = true,
  modifier: Modifier = Modifier,
  desc: String? = null,
) {
  val p = LocalPal.current
  val blink: State<Float>? = if (current != null && blinkCurrent) rememberBlink() else null
  Canvas(modifier.fillMaxWidth().height(height).then(if (desc != null) Modifier.semantics { contentDescription = desc } else Modifier)) {
    val g = gap.toPx()
    val w = (size.width - g * (total - 1)) / total
    val r = CornerRadius(minOf(3.dp.toPx(), size.height / 2))
    for (i in 0 until total) {
      val col = when {
        failedAt != null && i == failedAt -> p.danger
        i == current && failedAt == null -> currentColor.copy(alpha = blink?.value ?: 1f)
        i < done -> doneColor
        failedAt != null -> p.edge
        else -> p.track
      }
      drawRoundRect(col, Offset(i * (w + g), 0f), Size(w, size.height), r)
    }
  }
}

/** 圆环进度（开机缩略图里的 n/10）：起点在正上方，圆头 */
@Composable
fun ProgressRing(fraction: Float, size: Dp = 76.dp, stroke: Dp = 5.dp, color: Color = LocalPal.current.violet, modifier: Modifier = Modifier) {
  val p = LocalPal.current
  val d = LocalDensity.current
  val st = remember(stroke, d) { Stroke(width = with(d) { stroke.toPx() }, cap = StrokeCap.Round) }
  Canvas(modifier.size(size)) {
    val half = st.width / 2
    val s = Size(this.size.width - st.width, this.size.height - st.width)
    drawArc(p.track, 0f, 360f, false, Offset(half, half), s, style = st)
    val f = fraction.coerceIn(0f, 1f)
    if (f > 0f) drawArc(color, -90f, 360f * f, false, Offset(half, half), s, style = st)
  }
}

// ---------------- 步骤 ----------------

enum class StepState { Done, Current, Pending }

/** 步骤圆点：完成 = 绿底对勾，进行中 = 橙环（会呼吸）+ 数字，还没到 = 灰环 + 数字 */
@Composable
fun StepNode(state: StepState, number: Int, size: Dp = 22.dp, pulse: Boolean = true) {
  val p = LocalPal.current
  Box(
    Modifier.size(size).clip(CircleShape).then(
      when (state) {
        StepState.Done -> Modifier
        StepState.Current -> Modifier.background(p.violet)
        StepState.Pending -> Modifier.border(1.5.dp, p.edge, CircleShape)
      },
    ),
    contentAlignment = Alignment.Center,
  ) {
    if (state == StepState.Done) AppIcon(Ic.Check, null, p.green, size)
    else Txt(number.toString(), Ts(12, 16, FontWeight.SemiBold), if (state == StepState.Current) p.onViolet else p.grey, maxLines = 1)
  }
}

/**
 * 竖向步骤列表的一行：左边圆点 + 竖线（first / last 决定上下半截线要不要画），右边标题、右侧小字 trailing（用时）、说明、可选内容。
 * 竖线：走过的是深绿，没走的灰。
 */
@Composable
fun StepItem(
  state: StepState,
  number: Int,
  title: String,
  trailing: String? = null,
  detail: String? = null,
  first: Boolean = false,
  last: Boolean = false,
  gutter: Dp = 22.dp,
  content: (@Composable ColumnScope.() -> Unit)? = null,
) {
  val p = LocalPal.current
  Row(Modifier.padding(bottom = if (last) 0.dp else 24.dp)) {
    Box(Modifier.width(Dim.IconRow).heightIn(min = 24.dp), contentAlignment = Alignment.Center) { StepNode(state, number) }
    Column(Modifier.weight(1f).padding(start = Dim.IconGap)) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Txt(title, if (state == StepState.Current) Ts(16, 24, FontWeight.Bold) else Ty.Row, if (state == StepState.Pending) p.grey else p.ink, Modifier.weight(1f))
        if (trailing != null) {
          Spacer(Modifier.width(8.dp))
          Txt(trailing, if (state == StepState.Current) Ty.Link else Ty.Value, if (state == StepState.Current) p.violetText else p.grey, align = TextAlign.End)
        }
      }
      if (detail != null) Txt(detail, Ty.Small, p.grey)
      if (content != null) content()
    }
  }
}

// ---------------- 折线 ----------------

/**
 * 环形缓冲：固定容量的 FloatArray，push 不新建对象；version 每 push 一次 +1，画图的地方读它来重画。
 * 只在主线程用（rememberSeries 的采样协程跑在主线程）。
 */
class Series(val cap: Int = 40) {
  private val buf = FloatArray(cap)
  private var w = 0
  var size = 0
    private set
  private val ver = mutableIntStateOf(0)
  val version: State<Int> get() = ver

  fun push(v: Float) {
    buf[w] = v
    w = (w + 1) % cap
    if (size < cap) size++
    ver.intValue = ver.intValue + 1
  }

  /** 第 i 个（0 = 最旧） */
  operator fun get(i: Int): Float = buf[(w - size + i + cap * 2) % cap]

  fun max(): Float {
    var m = 0f
    for (i in 0 until size) if (this[i] > m) m = this[i]
    return m
  }
}

/** 每 periodMs 采一次 sample()（返回 null = 这次没数据，不记），页面离开组合就停。放在要画图的那一小块里调 */
@Composable
fun rememberSeries(periodMs: Long = 1000L, cap: Int = 40, sample: () -> Float?): Series {
  val s = remember(cap) { Series(cap) }
  val cur = rememberUpdatedState(sample)
  LaunchedEffect(periodMs, cap) {
    while (true) {
      cur.value()?.let { s.push(it) }
      delay(periodMs)
    }
  }
  return s
}

/** 折线（高 20 或 28）；fill 不为空就把线下面填一层淡色。yMax = null 时按 0..历史最大值（至少 1）画 */
@Composable
fun Sparkline(
  series: Series,
  color: Color = LocalPal.current.accent,
  fill: Color? = null,
  height: Dp = 20.dp,
  modifier: Modifier = Modifier,
  yMax: Float? = null,
) {
  val d = LocalDensity.current
  val line = remember { Path() }
  val area = remember { Path() }
  val st = remember(d) { Stroke(width = with(d) { 1.8.dp.toPx() }, cap = StrokeCap.Round, join = StrokeJoin.Round) }
  Canvas(modifier.fillMaxWidth().height(height)) {
    series.version.value  // 有新数据就重画
    val n = series.size
    if (n < 2) return@Canvas
    val top = yMax ?: maxOf(1f, series.max())
    val pad = st.width / 2
    val h = size.height - pad * 2
    val dx = size.width / (series.cap - 1).coerceAtLeast(1)
    // 数据不满时靠右（和新数据从右边进来一致）
    val x0 = size.width - dx * (n - 1)
    line.rewind()
    area.rewind()
    for (i in 0 until n) {
      val x = x0 + dx * i
      val y = pad + h * (1f - (series[i] / top).coerceIn(0f, 1f))
      if (i == 0) {
        line.moveTo(x, y)
        area.moveTo(x, size.height)
        area.lineTo(x, y)
      } else {
        line.lineTo(x, y)
        area.lineTo(x, y)
      }
    }
    if (fill != null) {
      area.lineTo(x0 + dx * (n - 1), size.height)
      area.close()
      drawPath(area, fill)
    }
    drawPath(line, color, style = st)
  }
}

// ---------------- 指标块 ----------------

enum class TileVariant {
  /** 首页三个并排的小块（灰底，18 圆角） */
  Compact,
  /** 详情页 2×2 的块（卡片色，22 圆角，标题行带提示字） */
  Card,
  /** 卡片里的信息小块（灰底，16 圆角，小字标题 + 一个值） */
  Inset,
}

/** 指标块：label + 数值（+ 单位）+ 可选的图（折线 / 进度条放 viz）。mono = false 时数值用普通字（文字值，比如系统名） */
@Composable
fun MetricTile(
  label: String,
  value: String,
  unit: String? = null,
  hint: String? = null,
  variant: TileVariant = TileVariant.Compact,
  viz: (@Composable () -> Unit)? = null,
  mono: Boolean = true,
  modifier: Modifier = Modifier,
) {
  val p = LocalPal.current
  val (bg, radius, pad) = when (variant) {
    TileVariant.Compact -> Triple(p.tonal, Dim.RGroup, 12.dp)
    TileVariant.Card -> Triple(p.surface, Dim.RCard, 16.dp)
    TileVariant.Inset -> Triple(p.tonal, Dim.RGroup, 12.dp)
  }
  Column(
    modifier.clip(RoundedCornerShape(radius)).background(bg).padding(horizontal = pad, vertical = if (variant == TileVariant.Card) 14.dp else if (variant == TileVariant.Inset) 10.dp else 12.dp),
    verticalArrangement = Arrangement.spacedBy(if (variant == TileVariant.Card) 6.dp else if (variant == TileVariant.Inset) 2.dp else 4.dp),
  ) {
    if (variant == TileVariant.Card) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Txt(label, Ty.Sub, p.grey, maxLines = 1, modifier = Modifier.weight(1f, fill = hint == null))
        if (hint != null) {
          Spacer(Modifier.width(6.dp))
          Txt(hint, Ty.Tab, p.grey, maxLines = 1)
        }
      }
    } else {
      Txt(label, Ty.Sub, p.grey, maxLines = 1)
    }
    when {
      variant == TileVariant.Inset && !mono -> T(value, 14, p.text, FontWeight.Medium, maxLines = 1)
      variant == TileVariant.Inset -> MonoUnit(value, unit, 15, 12)
      !mono -> T(value, if (variant == TileVariant.Card) 22 else 18, p.text, FontWeight.Medium, maxLines = 1)
      else -> MonoUnit(value, unit, if (variant == TileVariant.Card) 22 else 18, 12)
    }
    if (hint != null && variant == TileVariant.Compact) Txt(hint, Ty.Tab, p.grey, maxLines = 1)
    if (viz != null) viz()
  }
}

/** 计数块（Root 页：超级用户 / 模块 / KPM）：小标题 + 大数字；badge 是标题右边的徽章；dim = 数字变灰（没有数据时的「—」） */
@Composable
fun CounterTile(label: String, value: String, badge: String? = null, dim: Boolean = false, modifier: Modifier = Modifier) {
  val p = LocalPal.current
  Column(
    modifier.clip(RoundedCornerShape(Dim.RCard)).background(p.card).padding(horizontal = 16.dp, vertical = 14.dp),
    verticalArrangement = Arrangement.spacedBy(6.dp),
  ) {
    Row(Modifier.height(20.dp), verticalAlignment = Alignment.CenterVertically) {
      Txt(label, Ty.Sub, p.grey, maxLines = 1, modifier = Modifier.weight(1f, fill = badge == null))
      if (badge != null) {
        Spacer(Modifier.width(6.dp))
        Badge(badge, height = 18.dp)
      }
    }
    T(value, 26, if (dim) p.text3 else p.text, FontWeight.SemiBold, maxLines = 1, lineHeight = 32)
  }
}
