package com.xycs.vmbench

import android.app.Activity
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.view.PixelCopy
import android.view.View
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 还挂在屏幕上、surface 有效的那个画面；没有返回 null（拿离开了屏幕的去截图会直接抛异常） */
fun liveView(): VmScreen? = liveScreen?.get()?.takeIf { it.isAttachedToWindow && it.holder.surface?.isValid == true }

/** 截虚拟机画面：读手机这边的 surface，存成虚拟机全分辨率的 PNG，放进相册 Pictures/虚拟安卓 */
internal object Shots {
  /** 上一张还没截完（毫秒，0 = 没有）：连点只算一次；万一回调丢了，3 秒后又能点 */
  private var busySince = 0L

  fun take(act: Activity, view: View?, say: (String) -> Unit) {
    if (Build.VERSION.SDK_INT < 29) {
      say("安卓 10 以下截不了：没有往相册存的权限")
      return
    }
    val sv = view as? VmScreen
    if (sv == null || !sv.isAttachedToWindow || sv.holder.surface?.isValid != true) {
      say("现在没有画面，截不了：先进入画面")
      return
    }
    val now = SystemClock.elapsedRealtime()
    if (busySince != 0L && now - busySince < 3000) return
    busySince = now
    val ui = Handler(Looper.getMainLooper())
    val fail = { why: String ->
      busySince = 0
      sv.endFullSize()
      say("截图失败：$why")
    }
    fun shot(tries: Int) {
      try {
        val bmp = Bitmap.createBitmap(sv.shownWidth(), sv.shownHeight(), Bitmap.Config.ARGB_8888)
        VmGfx.paintWindow()
        PixelCopy.request(sv, bmp, { r ->
          when {
            r == PixelCopy.SUCCESS -> {
              busySince = 0
              sv.endFullSize()
              Thread({ save(act, bmp, ui, say) }, "vm-shot").start()
            }
            // 刚换了 surface 尺寸，新的一帧还没送到
            r == PixelCopy.ERROR_SOURCE_NO_DATA && tries < 5 -> ui.postDelayed({ shot(tries + 1) }, 100)
            else -> fail("系统没给出画面（$r）")
          }
        }, ui)
      } catch (e: IllegalArgumentException) {  // surface 在这中间没了
        fail("画面刚刚关了")
      } catch (e: OutOfMemoryError) {
        fail("手机内存不够")
      }
    }
    sv.fullSize { shot(0) }
  }

  private fun save(act: Activity, bmp: Bitmap, ui: Handler, say: (String) -> Unit) {
    val name = "vm-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date()) + ".png"
    val msg = try {
      MediaOut.save(act.contentResolver, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, name, "image/png", "Pictures/虚拟安卓") { o ->
        if (!bmp.compress(Bitmap.CompressFormat.PNG, 100, o)) throw IOException("图片写不进去")
      }
      "已存到相册：Pictures/虚拟安卓/$name"
    } catch (e: Exception) {
      "截图没存成：${e.message}"
    }
    bmp.recycle()
    ui.post { say(msg) }
  }
}
