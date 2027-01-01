package com.xycs.vmbench

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.os.Bundle
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import java.time.Duration
import org.junit.rules.ExternalResource
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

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
  UiIo.dispatcher = kotlinx.coroutines.Dispatchers.Unconfined  // 读文件的那些一画就有结果，不用等后台线程
  HomeFacts.set(HomeFacts())
  PhoneStill.clear()
  Readings.setForTest(Reading())
  screens.clear()
  RuntimeEnvironment.getApplication().registerActivityLifecycleCallbacks(object : Opened() {
    override fun onActivityCreated(a: Activity, b: Bundle?) { screens += a }
    override fun onActivityDestroyed(a: Activity) { screens -= a }
  })
}

private val screens = ArrayList<Activity>()

/**
 * 过这么多毫秒，再给开着的界面排一次版。最外层大小没变时，Compose 等画的时候才排，可 Robolectric 不画：不补这一下，新页面的列表一直是空的
 */
internal fun pass(ms: Long) {
  shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
  fun lay(v: View) {
    if (v is androidx.compose.ui.node.RootForTest) v.measureAndLayoutForTest()
    if (v is ViewGroup) for (i in 0 until v.childCount) lay(v.getChildAt(i))
  }
  for (a in screens.toList()) lay(a.window.decorView)
}

private open class Opened : Application.ActivityLifecycleCallbacks {
  override fun onActivityCreated(a: Activity, b: Bundle?) {}
  override fun onActivityStarted(a: Activity) {}
  override fun onActivityResumed(a: Activity) {}
  override fun onActivityPaused(a: Activity) {}
  override fun onActivityStopped(a: Activity) {}
  override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
  override fun onActivityDestroyed(a: Activity) {}
}

/**
 * 测完把这个测试开过的界面都销毁。不销毁的话，界面还跟着全局的 AppState 重组：后面的测试一进画面页，旧窗口也去藏系统栏，
 * 可它的显示器已经随上一个测试没了，Robolectric 排版时就空指针，错算在后面的测试头上。
 */
class CloseScreens : ExternalResource() {
  private val opened = ArrayList<Activity>()

  override fun before() = RuntimeEnvironment.getApplication().registerActivityLifecycleCallbacks(object : Opened() {
    override fun onActivityCreated(a: Activity, b: Bundle?) { opened += a }
    override fun onActivityDestroyed(a: Activity) { opened -= a }
  })

  override fun after() {
    for (a in opened.toList()) Instrumentation().callActivityOnDestroy(a)
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
  }
}
