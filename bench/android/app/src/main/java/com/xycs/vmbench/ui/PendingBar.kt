package com.xycs.vmbench

import androidx.compose.runtime.Composable

// 开着时改了、要重启才生效的：底部滑出一条，写着改了什么，能重启、能撤销。这台的页面、设置、隐私权限、手机信息共用。
// 值放在哪、什么时候合进去：VmPending、VmEngine.setNext。机型和编号、Wi-Fi、相机、传感器是直接存的，引擎自己认得和这次开机的不一样。

/** 改了的、还没用上的：给人看的一项一项；reopen = 普通重启没用，要重开 App */
internal class Waiting(val words: List<String>, val reopen: Boolean)

/** 没开着、正在自己试（它随时自己重启，会用上）时没有 */
internal fun waiting(c: VmConfig): Waiting? {
  val e = engine
  if (!e.isRunning(c) || e.shuttingDown || e.trialOn(c)) return null
  val n = c.after()
  val l = c.next.keys().map { k ->
    when (k) {
      VmPending.MEM -> "内存 " + if (n.memMb == 0) "自动" else VmStore.memText(n.memMb.toLong())
      VmPending.CPUS -> "处理器 ${n.cpus} 核"
      VmPending.RES -> "画面 " + VmStore.resText(n.res)
      VmPending.DPI -> "显示大小 " + if (n.dpi == 0) "自动" else "${n.dpi}"
      VmPending.GPU -> if (n.gpuPass()) "GPU 直通" else "兼容图形"
      VmPending.SKIA -> if (n.gpuSkiaVk) "界面用 Vulkan 画" else "界面不用 Vulkan 画"
      VmPending.TILE -> if (n.gpuTileOff) "分块画 关" else "分块画 自动"
      VmPending.NET -> if (n.net) "上网 开" else "上网 关"
      VmPending.ADB -> if (n.adbForward) "电脑调试 开" else "电脑调试 关"
      else -> "SELinux " + SelinuxMode.title(n.selinux == SelinuxMode.STRICT)
    }
  }.toMutableList()
  if (e.identStale(c)) l += "手机信息"
  e.wifiStale(c).let { if (it.isNotEmpty()) l += it }
  if (newCamera(c)) l += if (c.camera == CamHub.PICTURE) "相机 图片代替" else "相机 真实"
  if (newSensors(c)) l += "传感器 真实"
  return if (l.isEmpty()) null else Waiting(l, restartNeedsReopen(c))
}

/** 开机时是关的、开着以后才打开，重启能带上（启动参数太长放不下的，重启也没用） */
private fun newCamera(c: VmConfig) = engine.cameraStale(c) && c.camera != CamHub.OFF && !engine.leftOut("vm.camera")
private fun newSensors(c: VmConfig) = engine.sensorsStale(c) && !engine.leftOut("vm.sensors")

/** 都不改了 */
private fun undoWaiting(c: VmConfig) {
  val (cam, sen) = newCamera(c) to newSensors(c)
  engine.undoNext(c)
  engine.identUndo(c)
  engine.wifiUndo(c)
  if (cam) engine.setCamera(c, CamHub.OFF)
  if (sen) engine.setSensors(c, false)
  AppState.refresh()
  AppState.host.toast("没改，还是原来的")
}

/** 改一项要重启才生效的设置，界面当场跟着变 */
internal fun setNext(c: VmConfig, key: String, value: Any) {
  engine.setNext(c, key, value)
  AppState.refresh()
}

/** 「重启后生效」那一条，交给 AppPage 的 float */
@Composable
internal fun PendingBar(c: VmConfig) {
  val w = rememberOff<Waiting?>(null, c.id, AppState.tick) { waiting(c) }
  val re = w?.reopen == true
  val busy = if (re) relaunchBusy() else null
  SlideBar(
    w != null, if (re) "要重开 App 才生效" else "重启后生效", if (busy != null) "正在$busy，等它做完再重开" else w?.words?.joinToString("、"),
    (if (re && busy == null) "重开" else "重启") to { restartVm(c) }, "撤销" to { undoWaiting(c) },
  )
}

/** 某一项旁边的小标签：等着重启、等着重开 App；没在等就没有 */
@Composable
internal fun rememberWaitTag(c: VmConfig): (String) -> String? {
  AppState.tick
  val on = engine.live(c)
  val app = rememberOff<Set<String>>(emptySet(), c.id, AppState.tick) { engine.needApp(c) }
  return { k -> if (!on || !c.next.has(k)) null else if (k in app) "重开 App 后生效" else "重启后生效" }
}
