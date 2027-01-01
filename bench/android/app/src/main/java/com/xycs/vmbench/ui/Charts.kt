package com.xycs.vmbench

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

// 进度、步骤、折线、指标块。画图的地方不在绘制时新建对象（Path / Stroke 复用），动画值只在绘制里读。

// ---------------- 进度条 ----------------

/** 进度条（高 6、圆角 3）。fraction = null 是「不知道多久」：一小段来回扫（移除动画时是静态的一小段） */
@Composable
fun ProgressBar(fraction: Float?, color: Color = LocalPal.current.accent, height: Dp = 6.dp, track: Color = LocalPal.current.track, modifier: Modifier = Modifier, desc: String? = null) {
  val sweep: State<Float>? = if (fraction == null) rememberPulse(1400) else null
  val still = rememberReduceMotion()
  // 走到新位置要 300 毫秒，只在画的时候读
  val slow = if (fraction == null || still) null else animateFloatAsState(fraction.coerceIn(0f, 1f), tween(Motion.PROGRESS, easing = LinearEasing), label = "progress")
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
          val f = slow?.value ?: fraction!!.coerceIn(0f, 1f)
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
  currentColor: Color = LocalPal.current.accent,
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
        failedAt != null && i == failedAt -> p.red
        i == current && failedAt == null -> currentColor.copy(alpha = blink?.value ?: 1f)
        i < done -> doneColor
        failedAt != null -> p.grey
        else -> p.track
      }
      drawRoundRect(col, Offset(i * (w + g), 0f), Size(w, size.height), r)
    }
  }
}

// ---------------- 步骤 ----------------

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
  fill: androidx.compose.ui.graphics.Brush? = null,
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
