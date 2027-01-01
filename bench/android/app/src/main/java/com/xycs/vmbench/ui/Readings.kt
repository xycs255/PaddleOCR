package com.xycs.vmbench

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** 真的在把什么给它。coarse / fine 是手机自己的位置；指定位置、图片代替不算 */
enum class LocRead { None, Coarse, Fine }

/** 现在在读的，和从什么时候起（System.currentTimeMillis，没在读是 0） */
data class Reading(
  val loc: LocRead = LocRead.None, val camera: Boolean = false, val sensors: Boolean = false,
  val locSince: Long = 0, val cameraSince: Long = 0, val sensorsSince: Long = 0,
  /** 用的是哪个相机、哪几样传感器：「后置相机」「加速度计 50 次/秒」 */
  val cameraWhat: String = "", val sensorsWhat: String = "",
) {
  val any: Boolean get() = loc != LocRead.None || camera || sensors
}

/** 接着上一次的往下记：一直在读的，开始时间不变；大概换成准确算重新开始 */
internal fun Reading.next(loc: LocRead, camera: Boolean, sensors: Boolean, now: Long, cameraWhat: String = "", sensorsWhat: String = "") = Reading(
  loc, camera, sensors,
  if (loc == LocRead.None) 0 else if (loc == this.loc) locSince else now,
  if (!camera) 0 else if (this.camera) cameraSince else now,
  if (!sensors) 0 else if (this.sensors) sensorsSince else now,
  if (camera) cameraWhat else "", if (sensors) sensorsWhat else "",
)

/**
 * 「正在读取」：引擎说变了（AppState.refresh）时记一次，是 Compose 的状态，读的内容没变就不会引起重画。
 * 首页、隐私权限页「正在使用」都从 [now] 取，不要自己去问引擎。每次开始、结束顺便记进 [UsageLog]。
 */
object Readings {
  var now by mutableStateOf(Reading())
    private set
  private var of = ""
  /** [now] 说的是哪台 */
  private var vm = ""
  private var watching = false

  /** 窗口关了、虚拟机还开着时也要接着记：在引擎上挂一个跟着进程的监听，只挂一次。界面线程调 */
  fun watch(e: VmEngine) {
    if (watching) return
    watching = true
    e.addListener(object : VmEngine.Listener {
      override fun onChange() = sample()
      override fun onToast(msg: String) {}
      override fun onResult(title: String, text: String) {}
      override fun onBooted(c: VmConfig) {}
    })
  }

  /** 记下哪些开始了、哪些停了 */
  private fun log(was: Reading, next: Reading, at: Long) {
    fun one(kind: UseKind, a: Long, b: Long) {
      if (a == b) return
      if (a > 0) UsageLog.end(vm, kind, at)
      if (b > 0) UsageLog.begin(vm, kind, b)
    }
    fun loc(r: Reading, l: LocRead) = if (r.loc == l) r.locSince else 0
    one(UseKind.Exact, loc(was, LocRead.Fine), loc(next, LocRead.Fine))
    one(UseKind.Rough, loc(was, LocRead.Coarse), loc(next, LocRead.Coarse))
    one(UseKind.Camera, was.cameraSince, next.cameraSince)
    one(UseKind.Sensors, was.sensorsSince, next.sensorsSince)
  }

  /** 界面线程调 */
  fun sample() {
    val e = engine
    val c = e.current
    val on = c != null && e.isRunning(c)
    val id = if (on) c.id + e.startedAt else ""
    if (id != of) {
      log(now, Reading(), System.currentTimeMillis())
      of = id
      vm = c?.id ?: ""
      now = Reading()
    }
    if (!on) return
    val loc = when (e.dev.locationGiven()) {
      DevHub.FINE -> LocRead.Fine
      DevHub.COARSE -> LocRead.Coarse
      else -> LocRead.None
    }
    val sen = e.dev.sensorsNow()
    val t = System.currentTimeMillis()
    val next = now.next(loc, e.cam.real(), sen.isNotEmpty(), t, e.cam.now(), sen)
    log(now, next, t)
    now = next
  }

  /** 单测、截图用 */
  internal fun setForTest(r: Reading) {
    now = r
  }
}
