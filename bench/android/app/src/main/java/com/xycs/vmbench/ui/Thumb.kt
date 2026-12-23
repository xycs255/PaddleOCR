package com.xycs.vmbench

import android.view.MotionEvent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import java.util.Calendar
import java.util.Locale

// 虚拟手机的画面缩略图（样稿 C-17）：开着并且图形起来了就是真画面，否则按状态画一个占位。

/** 占位屏幕壁纸上的装饰图标颜色（样稿里的假桌面，不跟主题） */
private val WALL_COLORS = intArrayOf(0xFF5B8DEF.toInt(), 0xFF3FBF8F.toInt(), 0xFFF2A93B.toInt(), 0xFFE8E9ED.toInt(), 0xFF9B8CFF.toInt(),
  0xFFE66D6D.toInt(), 0xFF4CB5C9.toInt(), 0xFF6B7280.toInt(), 0xFFF2C94C.toInt())

/**
 * 缩略图。width 决定大小（128 首页 / 140 详情 / 112 创建 / 88 失败 / 40 列表小图），高按这台真实的屏幕比例算。
 * 真画面：allowLive 并且 isRunning 且开机到图形阶段（stage ≥ 8），和旧的 VmThumb 一样用同一个 VmScreen（触摸只当点击用，不转给虚拟机）。
 * 同一时刻只有栈顶那一页在组合里，所以不会同时有两个 SurfaceView。其余状态：开机中 = 圆环 n/10，失败 = 「!」，关机 = 电源图标，
 * 开着但没取到画面 = 装饰壁纸（真实的时钟）。
 */
@Composable
fun PhoneThumb(
  c: VmConfig,
  width: Dp,
  phase: VmPhase,
  bootStep: Int = 0,
  allowLive: Boolean,
  desc: String,
  onClick: (() -> Unit)?,
) {
  val p = LocalPal.current
  val r = engine.screenSize(c)
  val height = width * r[1] / r[0]
  val click by rememberUpdatedState(onClick)
  val live = allowLive && (phase == VmPhase.Running || phase == VmPhase.Booting) && engine.isRunning(c) && engine.stage >= 8
  val big = width >= 80.dp
  val border = if (big) 3.dp else 2.dp
  val borderColor = when (phase) {
    VmPhase.Booting, VmPhase.ShuttingDown -> p.warnBorder
    VmPhase.Failed -> p.dangerBorder
    else -> p.thumbBorder
  }
  val radius = (width.value * 0.14f + 6f).coerceIn(9f, 28f).dp
  val shape = RoundedCornerShape(radius)
  val s = width.value / 128f
  Box(
    Modifier.size(width, height).clip(shape).background(p.thumbBg).border(border, borderColor, shape)
      .semantics(mergeDescendants = true) {
        contentDescription = desc
        if (onClick != null) role = Role.Button
      }
      .then(if (onClick != null) Modifier.clickable(role = Role.Button) { click?.invoke() } else Modifier),
    contentAlignment = Alignment.Center,
  ) {
    when {
      live -> AndroidView(
        factory = { ctx ->
          VmScreen(ctx, r[0], r[1]).apply {
            liveScreen = java.lang.ref.WeakReference(this)
            setOnTouchListener { v, e ->
              if (e.action == MotionEvent.ACTION_UP) v.performClick()
              true
            }
            setOnClickListener { click?.invoke() }
          }
        },
        modifier = Modifier.fillMaxSize(),
      )
      phase == VmPhase.Booting || phase == VmPhase.ShuttingDown -> BootingFace(bootStep, s, big)
      phase == VmPhase.Failed -> FailedFace(s, big)
      phase == VmPhase.Stopped -> AppIcon(Ic.Power, null, p.text3, (width.value * 0.28f).dp)
      else -> WallpaperFace(width, big)
    }
  }
}

@Composable
private fun BootingFace(step: Int, s: Float, big: Boolean) {
  val p = LocalPal.current
  if (!big) {
    ProgressRing((step / 10f), 22.dp, 2.5.dp)
    return
  }
  Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
    Box(contentAlignment = Alignment.Center) {
      ProgressRing(step.coerceIn(0, 10) / 10f, (76f * s).coerceAtLeast(40f).dp, (5f * s).coerceAtLeast(3f).dp)
      T("${step.coerceIn(0, 10)}/10", (16f * s).toInt().coerceAtLeast(10), p.text, FontWeight.Medium, mono = true, lineHeight = 20)
    }
    if (s >= 0.8f) {
      Box(Modifier.padding(top = (8f * s).dp)) { T("画面还没出来", 11, p.text2, maxLines = 1) }
      Row(Modifier.padding(top = (10f * s).dp), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        for (i in 0..2) {
          val a = rememberBlink(1200, i * 200)
          Box(Modifier.size(5.dp).graphicsLayer { alpha = a.value }.clip(CircleShape).background(p.warn))
        }
      }
    }
  }
}

@Composable
private fun FailedFace(s: Float, big: Boolean) {
  val p = LocalPal.current
  Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
    Box(
      Modifier.size(if (big) (34f * s.coerceAtLeast(0.7f)).dp else 18.dp).clip(CircleShape).background(p.dangerBg),
      contentAlignment = Alignment.Center,
    ) { T("!", if (big) 18 else 11, p.danger, FontWeight.Bold, lineHeight = 20) }
    if (big) Box(Modifier.padding(top = 8.dp)) { T("没有画面", 10, p.text2, maxLines = 1) }
  }
}

@Composable
private fun WallpaperFace(width: Dp, big: Boolean) {
  val brush = remember { Brush.verticalGradient(listOf(Color(0xFF1B2440), Color(0xFF10131A))) }
  val now = remember(width) { Calendar.getInstance() }
  val clock = String.format(Locale.ROOT, "%02d:%02d", now.get(Calendar.HOUR_OF_DAY), now.get(Calendar.MINUTE))
  val week = arrayOf("日", "一", "二", "三", "四", "五", "六")[now.get(Calendar.DAY_OF_WEEK) - 1]
  val date = "${now.get(Calendar.MONTH) + 1}月${now.get(Calendar.DAY_OF_MONTH)}日 周$week"
  Box(Modifier.fillMaxSize()) {
    Canvas(Modifier.fillMaxSize()) {
      drawRect(brush)
      if (!big) return@Canvas
      val cell = size.width / 4f
      val ic = cell * 0.62f
      val rr = CornerRadius(ic * 0.28f)
      // 装饰用的图标格子（不是真实桌面）
      for (i in 0 until 8) {
        val col = i % 4
        val row = i / 4
        drawRoundRect(Color(WALL_COLORS[i % WALL_COLORS.size]), Offset(col * cell + (cell - ic) / 2, size.height * 0.42f + row * cell * 1.1f), Size(ic, ic), rr)
      }
      for (i in 0 until 4) {
        drawRoundRect(Color(WALL_COLORS[(i + 3) % WALL_COLORS.size]).copy(alpha = 0.9f), Offset(i * cell + (cell - ic) / 2, size.height - ic - cell * 0.35f), Size(ic, ic), rr)
      }
    }
    Column(Modifier.align(Alignment.TopCenter).padding(top = (width.value * 0.12f).dp), horizontalAlignment = Alignment.CenterHorizontally) {
      T(clock, (width.value * 0.2f).toInt().coerceAtLeast(9), Color.White, FontWeight.Light, ls = -1f, lineHeight = (width.value * 0.24f).toInt().coerceAtLeast(11))
      if (big) T(date, (width.value * 0.085f).toInt().coerceAtLeast(9), Color.White.copy(alpha = 0.7f), maxLines = 1)
    }
  }
}
