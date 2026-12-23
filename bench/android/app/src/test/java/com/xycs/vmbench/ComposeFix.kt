package com.xycs.vmbench

import android.provider.Settings
import org.robolectric.RuntimeEnvironment

/**
 * 同一个进程里先后跑几个 Compose 测试类时，界面从第二个起不再重画（图全是同一张）：Compose 的主线程调度器是单例，
 * 还拿着上一个测试已经作废的 Choreographer。每个测试开头换成新的。
 * 顺便关掉系统动画：下载页的无限动画会让主循环永远闲不下来。
 */
internal fun freshCompose() {
  Settings.Global.putFloat(RuntimeEnvironment.getApplication().contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
  val d = androidx.compose.ui.platform.AndroidUiDispatcher.Main[kotlin.coroutines.ContinuationInterceptor]!!
  fun put(n: String, v: Any) = d.javaClass.getDeclaredField(n).let { it.isAccessible = true; it.set(d, v) }
  put("choreographer", android.view.Choreographer.getInstance())
  put("scheduledTrampolineDispatch", false)
  put("scheduledFrameDispatch", false)
}
