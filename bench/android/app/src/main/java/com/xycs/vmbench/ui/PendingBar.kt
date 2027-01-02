package com.xycs.vmbench

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource

// 开着时改了、要重启才生效的：底部滑出一条，写着改了什么，能重启、能撤销。详情、设置、隐私权限、设备信息共用。
// 值放在哪、什么时候合进去：VmPending、VmEngine.setNext。机型和编号、Wi-Fi、相机、传感器是直接存的，引擎自己认得和这次开机的不一样。

/** 改了的、还没用上的：给人看的一项一项；reopen = 普通重启没用，要重开 App */
internal class Waiting(val words: List<String>, val reopen: Boolean)

/** 没开着、正在自己试（它随时自己重启，会用上）时没有 */
internal fun waiting(c: VmConfig): Waiting? {
  val e = engine
  if (!e.isRunning(c) || e.shuttingDown || e.trialOn(c)) return null
  val n = c.after()
  fun w(id: Int, vararg x: Any) = Words.get(id, *x)
  fun on(name: Int, on: Boolean) = w(R.string.system_w_set, w(name), w(if (on) R.string.base_on else R.string.base_off))
  val l = c.next.keys().map { k ->
    when (k) {
      VmPending.MEM -> w(R.string.system_w_set, w(R.string.system_mem), if (n.memMb == 0) w(R.string.system_auto) else VmStore.memText(n.memMb.toLong()))
      VmPending.CPUS -> w(R.string.system_w_set, w(R.string.system_cpu), Words.count(R.plurals.system_n_cores, n.cpus, n.cpus))
      VmPending.RES -> w(R.string.system_w_set, w(R.string.system_res), if (VmStore.isFollow(n.res)) w(QUALITY[VmStore.followQuality(n.res)]) else resName(n.res))
      VmPending.DPI -> w(R.string.system_w_set, w(R.string.system_dpi), dpiName(n.dpi))
      VmPending.GPU -> if (n.gpuAdreno()) w(R.string.base_dot, w(R.string.system_gpu_pass), w(if (GpuAdreno.proven()) R.string.system_gpu_own_good else R.string.system_gpu_own)) else if (n.gpuPass()) w(R.string.base_dot, w(R.string.system_gpu_pass), GpuAdreno.TURNIP_NAME) else w(R.string.system_gpu_std)
      VmPending.SKIA -> on(R.string.system_gpu_vk, n.gpuSkiaVk)
      VmPending.TILE -> on(R.string.system_gpu_tile, !n.gpuTileOff)
      VmPending.NET -> on(R.string.system_net, n.net)
      VmPending.ADB -> on(R.string.system_w_adb, n.adbForward)
      else -> w(R.string.system_w_set, "SELinux", w(if (n.selinux == SelinuxMode.STRICT) R.string.system_sel_strict else R.string.system_sel_loose))
    }
  }.toMutableList()
  if (e.identStale(c)) l += w(R.string.system_info)
  e.wifiStale(c).let {
    if (it.isNotEmpty()) l += if (it == "联网方式 以太网") w(R.string.system_eth) else if ("密码" in it) w(R.string.system_wifi_pass_full) else if ("名字" in it) w(R.string.system_wifi_name_full) else w(R.string.system_wifi)
  }
  if (newCamera(c)) l += w(R.string.phone_cam)
  if (newSensors(c)) l += w(R.string.phone_sen)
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
  AppState.host.toast(Words.get(R.string.system_undone))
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
    w != null, stringResource(if (re) R.string.system_after_reopen else R.string.base_after_restart), if (busy != null) stringResource(R.string.system_w_busy) else w?.words?.joinToString(stringResource(R.string.system_comma)),
    stringResource(R.string.base_restart) to { restartVm(c) }, stringResource(R.string.base_undo) to { undoWaiting(c) },
  )
}

/** 某一项旁边的小标签：等着重启、等着重开 App；没在等就没有 */
@Composable
internal fun rememberWaitTag(c: VmConfig): (String) -> String? {
  AppState.tick
  val on = engine.live(c)
  val app = rememberOff<Set<String>>(emptySet(), c.id, AppState.tick) { engine.needApp(c) }
  return { k -> if (!on || !c.next.has(k)) null else Words.get(if (k in app) R.string.system_after_reopen else R.string.base_after_restart) }
}
