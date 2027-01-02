package com.xycs.vmbench

import android.graphics.BlurMaskFilter
import android.os.Build
import android.util.LruCache
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop

// 光晕背景和玻璃。样稿里卡片是「模糊背后的光晕 + 半透明的底 + 里圈一道亮边」；光晕本来就是一片渐变，模糊以后还是它自己，
// 所以列表里的卡片只画半透明的底和亮边：样子一样，滚动时一次模糊都不用算，安卓 13 以下也一样。
// 真的要模糊的只有浮着不动的底栏（miuix 的 GlassNavigationBar），它取的是 [AuroraBack] 录下来的那层静止的光晕，不取上面滚动的内容。

/** 能用 miuix 的实时模糊吗：安卓 13 起，而且窗口是显卡画的（软件画图时着色器会报错）。不能用的时候传 backdrop = null，画实底 */
@Composable
fun canBlur(): Boolean = Build.VERSION.SDK_INT >= 33 && !SOFT && LocalView.current.isHardwareAccelerated

/** 电脑上的截图测试：软件画图，着色器一用就报错 */
internal val SOFT = Build.FINGERPRINT == "robolectric"

/** 这一页的光晕录下来的层；null = 现在不能模糊。只给浮着不动的东西用，不要给列表里的卡片用 */
val LocalBackdrop = compositionLocalOf<LayerBackdrop?> { null }

// ---------------- 光晕 ----------------

private class Glow(val x: Float, val y: Float, val rx: Float, val ry: Float, val color: Long, val end: Float)

private val LIGHT = listOf(
  Glow(.08f, .12f, 330f, 300f, 0xFFBFD5FF, .74f), Glow(1f, .30f, 330f, 330f, 0xFFE3CFFF, .74f),
  Glow(.16f, .66f, 340f, 300f, 0xFFCDEBFA, .74f), Glow(.96f, .88f, 300f, 260f, 0xFFFFDCE6, .76f),
)
private val DARK = listOf(
  Glow(.12f, .16f, 340f, 300f, 0x9E2F5CD2, .72f), Glow(.96f, .34f, 330f, 320f, 0x857042BE, .72f), Glow(.40f, .82f, 360f, 300f, 0x6B186E96, .74f),
)

/** 光晕画成一张八分之一大的小图，用的时候放大：每帧只贴一张图，不用叠四层渐变 */
private object Aurora {
  private const val DIV = 8
  private val cache = LruCache<Long, ImageBitmap>(4)

  fun of(w: Int, h: Int, density: Float, dark: Boolean): ImageBitmap {
    val sw = (w / DIV).coerceIn(1, 400)
    val sh = (h / DIV).coerceIn(1, 800)
    val key = (sw.toLong() shl 24) or (sh.toLong() shl 4) or if (dark) 1L else 0L
    cache.get(key)?.let { return it }
    val b = android.graphics.Bitmap.createBitmap(sw, sh, android.graphics.Bitmap.Config.ARGB_8888)
    val k = android.graphics.Canvas(b)
    k.drawColor(if (dark) 0xFF0A0D18.toInt() else 0xFFF4F6FC.toInt())
    val unit = density * sw / w * (w / density / 390f).coerceIn(1f, 1.6f)  // 样稿宽 390，平板、横屏放大一点
    val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.DITHER_FLAG)
    for (g in (if (dark) DARK else LIGHT).asReversed()) {
      val c = g.color.toInt()
      paint.shader = android.graphics.RadialGradient(0f, 0f, 1f, intArrayOf(c, c and 0xFFFFFF), floatArrayOf(0f, g.end), android.graphics.Shader.TileMode.CLAMP).apply {
        setLocalMatrix(android.graphics.Matrix().apply {
          setScale(g.rx * unit, g.ry * unit)
          postTranslate(g.x * sw, g.y * sh)
        })
      }
      k.drawRect(0f, 0f, sw.toFloat(), sh.toFloat(), paint)
    }
    return b.asImageBitmap().also { cache.put(key, it) }
  }
}

private fun DrawScope.aurora(dark: Boolean, page: Size) {
  if (page.width < 1f || page.height < 1f) return
  drawImage(Aurora.of(page.width.toInt(), page.height.toInt(), density, dark), dstSize = IntSize(page.width.toInt(), page.height.toInt()), filterQuality = FilterQuality.Low)
}

/** 光晕背景，静止的。页面由 [AuroraBack] 统一画，只有不在页面栈里的东西才自己用它 */
@Composable
fun Modifier.aurora(): Modifier {
  val dark = LocalPal.current.dark
  return drawBehind { aurora(dark, size) }
}

/** 一页的最下面：光晕，能模糊时顺便录下来给底栏用。content 画在上面 */
@Composable
internal fun AuroraBack(content: @Composable () -> Unit) {
  val back = if (canBlur()) rememberLayerBackdrop() else null
  Box(Modifier.fillMaxSize().then(if (back == null) Modifier else Modifier.layerBackdrop(back)).aurora())
  androidx.compose.runtime.CompositionLocalProvider(LocalBackdrop provides back, content = content)
}

/** 列表滚到标题栏下面时上沿淡出去，不是一刀切断：把这一段光晕盖回来，越往下越透明。page = 整页多大，y = 这块在页面里多高的地方。
 * nav = 底下浮着的底栏占多高：滚到它后面的内容也这样淡掉，字不和底栏叠在一起；more = 下面还有没有 */
@Composable
internal fun Modifier.fadeUnderBar(page: () -> IntSize, y: () -> Float, show: () -> Boolean, nav: Dp = 0.dp, more: () -> Boolean = { false }): Modifier {
  val dark = LocalPal.current.dark
  return drawWithContent {
    drawContent()
    fun cover(top: Float, high: Float, brush: Brush) {
      val box = androidx.compose.ui.geometry.Rect(0f, top, size.width, top + high)
      drawIntoCanvas { k ->
        k.saveLayer(box, Paint())
        k.save()
        k.clipRect(box)
        k.translate(0f, -y())
        aurora(dark, Size(page().width.toFloat(), page().height.toFloat()))
        k.restore()
        drawRect(brush, Offset(0f, top), Size(size.width, high), blendMode = BlendMode.DstIn)
        k.restore()
      }
    }
    val h = 18.dp.toPx()
    if (show()) cover(0f, h, Brush.verticalGradient(listOf(Color.Black, Color.Transparent), 0f, h))
    if (nav > 0.dp && more()) {
      val n = nav.toPx()
      val top = size.height - n
      cover(top, n, Brush.verticalGradient(0f to Color.Transparent, 0.45f to Color.Black, startY = top, endY = top + n))
    }
  }
}

// ---------------- 玻璃 ----------------

/** 东西后面的一团软影子（CSS 的 box-shadow：往下 y、糊开 blur）。安卓 9 以下显卡画不了，就没有 */
internal fun Modifier.softShadow(color: Color, y: Dp, blur: Dp, radius: Dp): Modifier =
  if (color.alpha == 0f || Build.VERSION.SDK_INT < 28) this else drawWithCache {
    val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
      this.color = color.toArgb()
      maskFilter = BlurMaskFilter((blur.toPx() * 0.85f).coerceAtLeast(1f), BlurMaskFilter.Blur.NORMAL)
    }
    val r = minOf(radius.toPx(), size.minDimension / 2)
    val dy = y.toPx()
    onDrawBehind { drawIntoCanvas { it.nativeCanvas.drawRoundRect(0f, dy, size.width, size.height + dy, r, r, paint) } }
  }

/** 玻璃：半透明的底、里圈一道亮边、浅色时有一点影子。卡片、圆按钮、玻璃按钮、提示条都是它。不模糊，放在滚动的列表里也不花钱 */
@Composable
fun Modifier.glass(radius: Dp = Dim.RCard, fill: Color = LocalPal.current.glass): Modifier {
  val p = LocalPal.current
  return softShadow(p.shade, 6.dp, 24.dp, radius).drawBehind {
    val r = minOf(radius.toPx(), size.minDimension / 2)
    val w = 1.dp.toPx()
    drawRoundRect(fill, cornerRadius = CornerRadius(r))
    drawRoundRect(p.rim, Offset(w / 2, w / 2), Size(size.width - w, size.height - w), CornerRadius(r - w / 2), style = Stroke(w))
  }
}
