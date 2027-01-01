package com.xycs.vmbench

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

// 手机图：首页 166×360，别的地方等比缩放（高 = 宽 × [PHONE_RATIO]）。屏幕里是真实画面的静态图；还没有画面、关着时是这台的壁纸（自己画的，没有时间和图标）。

const val PHONE_RATIO = 360f / 166f

/** 框有多厚、外面里面的圆角，都是宽的几分之几（进出画面的动画也照着算，见 PageMove 的 ScreenCover） */
internal const val PHONE_PAD = 4f / 166f
internal const val PHONE_ROUND = 0.17f
internal const val PHONE_INNER = PHONE_ROUND - PHONE_PAD

/** 手机图的样子：开着（真实画面的静态图）/ 关着 / 开机中（六段圆环）/ 没开起来 / 不能截图的画面（加锁） */
enum class PhoneFace { On, Off, Booting, Failed, Locked }

// ---------------- 壁纸 ----------------

/** 三种壁纸，从浅到深四个颜色 */
enum class Wall(internal val a: Color, internal val b: Color, internal val c: Color, internal val d: Color) {
  Lake(Color(0xFFBFE3EA), Color(0xFF4C9DB3), Color(0xFF1E5578), Color(0xFF0C2545)),
  Dawn(Color(0xFFF7C9A9), Color(0xFFC86B7E), Color(0xFF4A3A78), Color(0xFF1B1B45)),
  Moss(Color(0xFFE9E2B8), Color(0xFF8FAE74), Color(0xFF3E6E5A), Color(0xFF15352F)),
}

/** 这台虚拟机用哪张：只看 id，一直不变 */
fun wallOf(id: String): Wall = Wall.entries[Math.floorMod(id.fold(7) { h, c -> h * 31 + c.code }, Wall.entries.size)]

/** 壁纸，铺满给它的大小（画布 200×430 拉伸） */
@Composable
fun WallPicture(w: Wall, modifier: Modifier = Modifier) {
  Box(modifier.drawWithCache {
    val sx = size.width / 200f
    val sy = size.height / 430f
    fun hill(y: Float, x1: Float, y1: Float, x2: Float, y2: Float, end: Float) = Path().apply {
      moveTo(0f, y * sy)
      cubicTo(x1 * sx, y1 * sy, x2 * sx, y2 * sy, size.width, end * sy)
      lineTo(size.width, size.height)
      lineTo(0f, size.height)
      close()
    }
    val far = hill(190f, 60f, 120f, 130f, 120f, 210f)
    val mid = hill(300f, 40f, 190f, 150f, 200f, 150f)
    val near = hill(330f, 80f, 330f, 120f, 250f, 270f)
    val sky = Brush.verticalGradient(listOf(w.b, w.a))
    val b1 = Brush.linearGradient(listOf(w.a, w.b, w.c), Offset(0f, 133f * sy), Offset(size.width, size.height))
    val b2 = Brush.linearGradient(0f to w.b, 0.55f to w.c, 1f to w.d, start = Offset(size.width, 150f * sy), end = Offset(0f, size.height))
    val b3 = Brush.linearGradient(listOf(w.c, w.d), Offset(0f, 262f * sy), Offset(size.width, size.height))
    onDrawBehind {
      drawRect(sky)
      drawPath(far, b1)
      drawPath(mid, b2)
      drawPath(near, b3)
    }
  })
}

// ---------------- 手机图 ----------------

private val DIM = Color(0x94081228)
/** 关着：压暗一点，比开机、没开起来的浅 */
private val DIM_OFF = Color(0x59081228)

/**
 * 手机图。still = 开着时的静态画面（rememberStill 给的），还没有就是壁纸；step = 开机做到第几步（0 起，共 6 步），往前走一步那一格画出来。
 * screen 不为空就用它代替静态图（这台的页面要放真画面 VmScreen 时用）。只是图，点击和读屏的话由外面加。
 * 图、圆环、图标之间换的时候旧的盖在上面淡掉
 */
@Composable
fun PhonePicture(face: PhoneFace, width: Dp, modifier: Modifier = Modifier, still: ImageBitmap? = null, step: Int = 0, wall: Wall = Wall.Lake, screen: (@Composable () -> Unit)? = null) {
  val p = LocalPal.current
  val quiet = rememberReduceMotion()
  val high = width * PHONE_RATIO
  val small = width <= 60.dp
  // 走到第几格，小数是正在画的那一格画了多少
  val ring = remember { Animatable(step.toFloat()) }
  LaunchedEffect(step, quiet) {
    if (quiet || step < ring.value) ring.snapTo(step.toFloat()) else ring.animateTo(step.toFloat(), tween(((step - ring.value) * Motion.RING).toInt().coerceAtMost(3 * Motion.RING), easing = LinearEasing))
  }
  val was = remember { Was(face, still) }
  var old by remember { mutableStateOf<Was?>(null) }
  if (was.face != face) {
    if (!quiet) old = Was(was.face, was.still)
    was.face = face
  }
  was.still = still ?: was.still.takeIf { face == PhoneFace.On }
  val gone = old
  val fade = remember(gone) { Animatable(1f) }
  if (gone != null) LaunchedEffect(gone) {
    fade.animateTo(0f, tween(Motion.RING_SWAP, easing = LinearEasing))
    old = null
  }
  val inner = Modifier.padding(width * PHONE_PAD).clip(RoundedCornerShape(width * PHONE_INNER))
  Box(
    modifier.size(width, high).then(if (small) Modifier else Modifier.softShadow(Color(0x471E3278), width * 0.157f, width * 0.3f, width * PHONE_ROUND)), contentAlignment = Alignment.Center,
  ) {
    Canvas(Modifier.fillMaxSize()) {
      val r = CornerRadius(size.width * PHONE_ROUND)
      val w = 1.dp.toPx()
      drawRoundRect(p.frame, cornerRadius = r)
      drawRoundRect(p.frameRim, Offset(w / 2, w / 2), Size(size.width - w, size.height - w), CornerRadius(r.x - w / 2), style = Stroke(w))
    }
    Box(inner) { Face(face, width, small, still, { if (quiet) step.toFloat() else ring.value }, step, wall, screen) }
    if (gone != null) Box(inner.fillMaxSize().graphicsLayer { alpha = fade.value }.background(p.frame)) {
      Box(Modifier.requiredSize(width, high).padding(width * PHONE_PAD)) { Face(gone.face, width, small, gone.still, { step.toFloat() }, step, wall, null) }
    }
  }
}

private class Was(var face: PhoneFace, var still: ImageBitmap?)

/** 屏幕里的东西 */
@Composable
private fun Face(face: PhoneFace, width: Dp, small: Boolean, still: ImageBitmap?, ring: () -> Float, step: Int, wall: Wall, screen: (@Composable () -> Unit)?) {
  Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
    if (face == PhoneFace.On && screen != null) return@Box screen()
    if (face == PhoneFace.On && still != null) return@Box Image(still, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
    WallPicture(wall, Modifier.fillMaxSize())
    if (face == PhoneFace.On) return@Box
    Box(Modifier.fillMaxSize().background(if (face == PhoneFace.Off) DIM_OFF else DIM))
    val icon = width * (if (small) 0.46f else 0.3f)
    when (face) {
      PhoneFace.Failed -> AppIcon(Ic.Warn, null, Color.White, icon)
      PhoneFace.Locked -> AppIcon(Ic.Lock, null, Color.White, icon)
      PhoneFace.Booting -> {
        Canvas(Modifier.fillMaxSize()) {
          val rr = size.width * (if (small) 0.27f else 0.29f)
          val st = Stroke(size.width * (if (small) 0.08f else 0.045f), cap = StrokeCap.Round)
          val full = if (small) 34f else 44f
          val done = ring()
          for (i in 0 until 6) {
            val from = -90f + 60f * i + (60f - full) / 2
            val at = Offset(center.x - rr, center.y - rr)
            val s = Size(2 * rr, 2 * rr)
            drawArc(Color.White.copy(alpha = if (i == step) 0.5f else 0.24f), from, full, false, at, s, style = st)
            val f = (done - i).coerceIn(0f, 1f)
            if (f > 0f) drawArc(Color.White, from, full * f, false, at, s, style = st)
          }
        }
        if (width >= 100.dp) SmallScale { Txt("${(step + 1).coerceAtMost(6)}/6", Ts(20, 28, Ty.Num.weight), Color.White, maxLines = 1) }
      }
      else -> {}
    }
  }
}
