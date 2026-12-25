package com.xycs.vmbench

import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * 首页手机图里的静态画面：借渲染器的显示窗口画一帧到小图里，马上还掉。没有 SurfaceView，不跟着虚拟机一帧帧画。
 * 只在内存里，换一台、重新开机就不用旧的；防截屏的那台不取。
 */
object PhoneStill {
  private class Shot(val key: String, val bmp: ImageBitmap)

  private var shot by mutableStateOf<Shot?>(null)
  private const val WAIT_MS = 1500L
  const val EVERY_MS = 20_000L

  fun of(key: String): ImageBitmap? = shot?.takeIf { it.key == key }?.bmp

  internal fun put(key: String, b: ImageBitmap) {
    shot = Shot(key, b)
  }

  fun clear() {
    shot = null
  }

  /** 后台线程调，最多等一秒半。已经有别的窗口在显示、渲染器没起来、一直是黑的，返回 null */
  fun grab(w: Int, h: Int): Bitmap? {
    if (w <= 0 || h <= 0 || !VmGfx.canBorrow()) return null
    val t = HandlerThread("still").apply { start() }
    var reader: ImageReader? = null
    val done = CountDownLatch(1)
    var got: Bitmap? = null  // 只在 t 里写，countDown 以后才在这边读
    try {
      val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
      reader = r
      r.setOnImageAvailableListener({
        try {
          val img = it.acquireLatestImage()  // 一直取走：不取的话渲染器会等空的缓冲
          if (img != null) img.use { i ->
            if (done.count > 0) {
              val b = copy(i)
              if (!black(b)) {
                got = b
                done.countDown()
              }
            }
          }
        } catch (e: Exception) {  // 正在关
        }
      }, Handler(t.looper))
      if (!VmGfx.borrowSurface(r.surface, w, h)) return null
      try {
        done.await(WAIT_MS, TimeUnit.MILLISECONDS)
      } finally {
        VmGfx.releaseSurface(r.surface)  // 返回时渲染器已经不用它了；这时画面页可能已经接上自己的，那就不动
      }
      return if (done.count == 0L) got else null
    } catch (e: Exception) {
      return null
    } catch (e: LinkageError) {
      return null
    } finally {
      reader?.setOnImageAvailableListener(null, null)
      t.quitSafely()
      try {
        t.join(500)
      } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
      }
      reader?.close()
    }
  }

  private fun copy(i: Image): Bitmap {
    val p = i.planes[0]
    val wide = p.rowStride / p.pixelStride
    val b = Bitmap.createBitmap(wide, i.height, Bitmap.Config.ARGB_8888)
    // 最后一行后面可能没有补齐的那几个字节
    val need = wide * 4 * i.height
    if (p.buffer.remaining() >= need) b.copyPixelsFromBuffer(p.buffer) else {
      val full = java.nio.ByteBuffer.allocate(need)
      full.put(p.buffer)
      full.rewind()
      b.copyPixelsFromBuffer(full)
    }
    return if (wide == i.width) b else Bitmap.createBitmap(b, 0, 0, i.width, i.height)
  }

  /** 刚接上时先清的那一屏黑的不要 */
  internal fun black(b: Bitmap): Boolean {
    for (y in 1..12) for (x in 1..6) {
      val c = b.getPixel(b.width * x / 7, b.height * y / 13)
      if ((c shr 16 and 255) + (c shr 8 and 255) + (c and 255) > 24) return false
    }
    return true
  }
}

/**
 * 这台现在的静态画面；没有就是 null。key = 这次开机（id + startedAt），空的 = 不取（关着、防截屏）。
 * 进这一页时取一次，之后每 20 秒一次；App 不在前面、离开这一页就停。
 */
@Composable
fun rememberStill(key: String, ratio: Float, width: Dp): ImageBitmap? {
  val px = with(LocalDensity.current) { width.roundToPx() }
  val life = LocalLifecycleOwner.current.lifecycle
  LaunchedEffect(key, px) {
    if (key.isEmpty()) return@LaunchedEffect
    life.repeatOnLifecycle(Lifecycle.State.RESUMED) {
      while (true) {
        val b = withContext(Dispatchers.IO) { PhoneStill.grab(px, (px * ratio).toInt()) }
        if (b != null) PhoneStill.put(key, b.asImageBitmap())
        delay(if (b == null && PhoneStill.of(key) == null) 3000L else PhoneStill.EVERY_MS)
      }
    }
  }
  return if (key.isEmpty()) null else PhoneStill.of(key)
}
