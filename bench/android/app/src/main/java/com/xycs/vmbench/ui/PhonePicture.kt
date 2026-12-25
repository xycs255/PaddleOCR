package com.xycs.vmbench

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

// 手机图（v147 样稿第 5 节）：画布 216×446，等比缩放。宽度：首页 188，这台的页面 160，开机和失败 112，卡片 28。

/** 手机图的样子：开着（真实画面的静态图）/ 关着 / 开机中（六段圆环）/ 没开起来 / 不能截图的画面（黑底加锁） */
enum class PhoneFace { On, Off, Booting, Failed, Locked }

private val DONE = Color(0xFF9B8CFF)
private val TODO = Color(0xFF4A4F5C)
private val FAIL = Color(0xFFFF8A80)

/**
 * 手机图。still = 开着时的静态画面（rememberStill 给的），还没有就是黑屏；step = 开机做到第几步（0 起，共 6 步）。
 * screen 不为空就用它代替静态图（这台的页面要放真画面 VmScreen 时用）。只是图，点击和读屏的话由外面加
 */
@Composable
fun PhonePicture(face: PhoneFace, width: Dp, modifier: Modifier = Modifier, still: ImageBitmap? = null, step: Int = 0, screen: (@Composable () -> Unit)? = null) {
  val p = LocalPal.current
  val u = width / 216  // 画布上的 1
  val small = width <= 60.dp
  Box(modifier.size(width, u * 446), contentAlignment = Alignment.Center) {
    Canvas(Modifier.fillMaxSize()) {
      val k = size.width / 216f
      val sw = (if (small) 10f else 3f) * k
      val r = CornerRadius(36f * k)
      val at = Offset(sw / 2, sw / 2)
      val s = Size(size.width - sw, size.height - sw)
      drawRoundRect(p.thumbBg, at, s, r)
      drawRoundRect(p.frame, at, s, r, style = Stroke(sw))
      if (face == PhoneFace.Booting) {
        val rr = (if (small) 52f else 44f) * k
        val st = Stroke((if (small) 16f else 8f) * k, cap = StrokeCap.Round)
        for (i in 0 until 6) {
          val c = if (i < step) DONE else if (i == step) Color.White else TODO
          drawArc(c, -90f + 60f * i + (if (small) 13f else 7f), if (small) 34f else 46f, false, Offset(center.x - rr, center.y - rr), Size(2 * rr, 2 * rr), style = st)
        }
      }
    }
    val inner = Modifier.fillMaxSize().padding(u * 8).clip(RoundedCornerShape(u * 28))
    when (face) {
      PhoneFace.On -> if (screen != null) Box(inner) { screen() } else if (still != null) Image(still, null, inner, contentScale = ContentScale.Crop)
      PhoneFace.Off -> AppIcon(Ic.Power, null, p.onScreen, u * (if (small) 100 else 72))
      PhoneFace.Failed -> AppIcon(Ic.Warn, null, FAIL, u * (if (small) 100 else 80))
      PhoneFace.Locked -> AppIcon(Ic.Lock, null, p.onScreen, u * (if (small) 100 else 72))
      PhoneFace.Booting -> {}
    }
  }
}
