package com.xycs.vmbench

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

// 这台的「隐私权限」：手机上的哪些东西给虚拟机用，默认都不给。选了要手机权限的那一项时才去问。

private val LOC = listOf(DevHub.OFF, DevHub.REAL, DevHub.FUZZY, DevHub.FIXED)
private val LOC_NAME = listOf("关闭", "真实位置", "模糊位置", "指定位置")
private val CAM = listOf(CamHub.OFF, CamHub.REAL, CamHub.PICTURE)
private val CAM_NAME = listOf("关闭", "真实", "图片代替")

@Composable
fun PrivacyScreen(c: VmConfig) {
  AppPage(header = { BackHeader("隐私权限") }) {
    item("now") { NowCard(c) }
    item("ask-label") { SectionLabel("可以给的") }
    item("ask") { AskGroup(c) }
    item("capture-label") { SectionLabel("手机能不能拍到它") }
    item("capture") {
      AppState.tick
      ListGroup {
        ToggleRow("防截屏和录屏", "这台开着时，手机截图、录屏、投屏和最近任务里都看不到这个 App。「工具」里的截图和录屏照常能用",
          c.noCapture, { engine.setNoCapture(c, it) }, divider = false)
      }
    }
    item("never-label") { SectionLabel("现在给不了的") }
    item("never") {
      ListGroup {
        ListRow("麦克风", "录音还没做，虚拟机里的 App 录不到声音")
        ListRow("照片和文件", "不会自动给。要用哪一个，自己用「传文件」放进去")
        ListRow("通讯录、短信、通话记录", "不给。这个 App 也没有向手机要过这些权限", divider = false)
      }
    }
  }
}

/** 现在正在用什么 */
@Composable
private fun NowCard(c: VmConfig) {
  AppState.tick
  val now = privacyNow(c)
  Callout(
    if (!engine.isRunning(c)) "默认都不给。打开后，也只有虚拟机里的 App 真的在用时才向手机要，不用了马上停。"
    else if (now.isEmpty()) "现在没有在用手机的传感器、定位和相机" else "正在用：$now",
    if (now.isEmpty()) Tone.Neutral else Tone.Accent, Ic.ShieldCheck, CalloutStyle.Box,
    modifier = Modifier.padding(top = 4.dp).semantics { liveRegion = LiveRegionMode.Polite },
  )
}

@Composable
private fun AskGroup(c: VmConfig) {
  AppState.tick
  val e = engine
  val here = e.isRunning(c)
  val locOk = locationWorks(c)
  val problem = if (here && locOk) e.dev.locationProblem() else null
  val dead = here && e.booted() && e.dev.mask != 0 && !e.dev.sensorsReady
  val camOk = cameraWorks(c)
  val camOff = c.camera == CamHub.OFF
  val camDead = here && e.booted() && !camOff && e.cam.lens != 0 && !e.cam.ready
  val camNone = camOk && e.cam.none(c)
  val camProblem = if (here && camOk) e.cam.problem() else null
  // 没有前台服务，手机不让后台的 App 用定位
  val away = if (store.prefs().getBoolean("fgService", true)) "" else "。切到别的 App 时会停（后台常驻通知关着）"
  ListGroup {
    ToggleRow(
      "传感器",
      when {
        e.sensorsStale(c) -> restart("vm.sensors")
        dead && c.sensors == DevHub.REAL -> "这个系统里没接上，虚拟机收不到数据"
        else -> e.dev.available().joinToString("、").ifEmpty { "这部手机没有能用的传感器" } + "。切到别的 App 时先停"
      },
      c.sensors == DevHub.REAL, { turnSensors(c, it) },
      subTone = if (e.sensorsStale(c) || dead && c.sensors == DevHub.REAL) Tone.Warn else null,
    )
    ListRow(
      "定位",
      when {
        !locOk -> "安卓 13 及以前的系统还不支持"
        c.location == DevHub.FIXED -> coord(c)
        c.location == DevHub.FUZZY -> "只说在哪一片（约 3 公里见方），不给准确位置；有时会离得很近" + away
        c.location == DevHub.REAL -> "手机在哪，虚拟机就在哪" + away
        else -> "虚拟机里有定位功能，但一直没有信号"
      },
      value = if (locOk) LOC_NAME[LOC.indexOf(c.location)] else "关闭", chevron = locOk, enabled = locOk,
      onClick = { chooseLocation(c) },
    )
    ListRow(
      "相机",
      when {
        !camOk -> "安卓 13 及以前的系统还不支持"
        camNone -> "这部手机没有相机，可以改用图片代替"
        e.cameraStale(c) -> if (camOff) "现在虚拟机里拍到的是黑的，重启后就没有相机了" else restart("vm.camera")
        camDead -> "这个系统里没接上，虚拟机用不了相机"
        c.camera == CamHub.REAL -> "手机的前后相机。切到别的 App 时先停"
        c.camera == CamHub.PICTURE -> if (CamPicture.file(c.dir).isFile) "虚拟机里拍到的是你选的图片" else "虚拟机里拍到的是一张测试画面"
        else -> "虚拟机里的 App 会当成没有相机"
      },
      value = if (camOk) CAM_NAME[CAM.indexOf(c.camera)] else "关闭", chevron = camOk, enabled = camOk,
      subTone = if (camOk && (camNone || e.cameraStale(c) || camDead)) Tone.Warn else null,
      onClick = { chooseCamera(c) },
    )
    ToggleRow("剪贴板", "两边复制的文字互通，密码也会进虚拟机", c.clipSync, { e.setClipSync(c, it) }, divider = false)
  }
  if (camProblem != null) {
    val ask = !PhoneCamera.allowed(androidx.compose.ui.platform.LocalContext.current)
    Callout("$camProblem，虚拟机里是黑的画面", Tone.Warn, Ic.Warn, CalloutStyle.Box, action = if (ask) "去打开" to { AppState.host.openAppInfo() } else null, modifier = Modifier.padding(top = 10.dp))
  }
  if (problem != null) Callout("${problem.say}，虚拟机收不到位置", Tone.Warn, Ic.Warn, CalloutStyle.Box, action = wayOut(problem)?.let { "去打开" to it }, modifier = Modifier.padding(top = 10.dp))
}

/** 去哪里能解决；手机本来就给不了的，没有按钮 */
internal fun wayOut(t: DevHub.Trouble): (() -> Unit)? = when (t) {
  DevHub.Trouble.SWITCH_OFF -> ({ AppState.host.openLocationSettings() })
  DevHub.Trouble.NOT_ALLOWED, DevHub.Trouble.NOT_EXACT -> ({ AppState.host.openAppInfo() })
  else -> null
}

/** 选了但这次开机没带上：参数太长放不下的，光重启没有用 */
private fun restart(key: String) = if (engine.leftOut(key)) "启动参数太长，这次没放进去。删掉一些附加内核参数，再重启这台虚拟机" else "重启这台虚拟机后生效"

private fun turnSensors(c: VmConfig, on: Boolean) {
  engine.setSensors(c, on)
  // 开机时已经带着的，早就关过了，不用再说
  if (on && !(engine.isRunning(c) && engine.dev.mask != 0)) AppState.alert(
    "传感器打开了", "第一次带着传感器开机时，会关掉虚拟机里的「自动旋转」，不然它会一直用着传感器。只关这一次，想要可以在虚拟机里再打开。" +
      if (engine.isRunning(c)) "现在要重启这台虚拟机才生效。" else "",
  )
}

private fun coord(c: VmConfig) = String.format(java.util.Locale.ROOT, "%.5f, %.5f", c.lat, c.lng)

/** 安卓 13 及以前的定位驱动说不出有没有 App 在用（DevHub.canLocate） */
private fun locationWorks(c: VmConfig) = DevHub.canLocate(store.gsiOf(c)?.api() ?: 0)

private fun cameraWorks(c: VmConfig) = CamHub.works(store.gsiOf(c)?.api() ?: 0)

private fun chooseCamera(c: VmConfig) {
  AppState.dialog = DialogSpec(
    "相机", "「真实」是手机的前后相机，手机会问要不要允许这个 App 拍照。只有虚拟机里的 App 开着相机时才用，用完马上关。以后不想给了，在这里改成关闭；在手机设置里收回权限，手机会把虚拟机一起关掉。「图片代替」不用手机的相机，拍到的一直是同一张图片。",
    "取消", cancel = null, items = CAM_NAME, selected = CAM.indexOf(c.camera),
    onPick = { i ->
      when (CAM[i]) {
        CamHub.REAL -> askCamera(c)
        CamHub.PICTURE -> choosePicture(c)
        else -> engine.setCamera(c, CamHub.OFF)
      }
    },
  )
}

private fun askCamera(c: VmConfig) {
  AppState.host.askCamera { ok ->
    if (ok) engine.setCamera(c, CamHub.REAL)
    else AppState.dialog = DialogSpec(
      "手机没有允许", "相机还是原来的「${CAM_NAME[CAM.indexOf(c.camera)]}」。想用的话，到手机设置里这个 App 的「权限」中允许相机，再回来选一次。",
      "去设置", onConfirm = { AppState.host.openAppInfo() },
    )
  }
}

private fun choosePicture(c: VmConfig) {
  AppState.dialog = DialogSpec(
    "用哪张图片", "选好的图片会存一份在这台虚拟机里，不影响原来那张。",
    "取消", cancel = null, items = listOf("自己选一张", "测试画面"),
    onPick = { i ->
      if (i == 1) engine.setPicture(c, null) {}
      else AppState.host.pick(arrayOf("image/*")) { uri -> engine.setPicture(c, uri) { why -> if (why != null) AppState.alert("没有换", why) } }
    },
  )
}

private fun chooseLocation(c: VmConfig) {
  AppState.dialog = DialogSpec(
    "定位", "选「真实」或「模糊」时，手机会问要不要允许这个 App 用位置。以后不想给了，在这里改成关闭；在手机设置里收回权限，手机会把虚拟机一起关掉。",
    "取消", cancel = null, items = LOC_NAME, selected = LOC.indexOf(c.location),
    onPick = { i ->
      when (val how = LOC[i]) {
        DevHub.OFF -> engine.setLocation(c, how, 0.0, 0.0)
        DevHub.FIXED -> askPoint(c)
        else -> askPhone(c, how)
      }
    },
  )
}

private fun askPhone(c: VmConfig, how: String) {
  AppState.host.askLocation(how == DevHub.REAL) { got ->
    if (got == DevHub.NONE) {
      AppState.dialog = DialogSpec(
        "手机没有允许", "定位还是原来的「${LOC_NAME[LOC.indexOf(c.location)]}」。想用的话，到手机设置里这个 App 的「权限」中允许位置，再回来选一次。",
        "去设置", onConfirm = { AppState.host.openAppInfo() },
      )
      return@askLocation
    }
    val part = how == DevHub.REAL && got != DevHub.FINE
    engine.setLocation(c, if (part) DevHub.FUZZY else how, 0.0, 0.0)
    if (part) AppState.alert("先用模糊位置", "手机只允许了大致位置，给不了准的。要用真实位置，到手机设置里打开「使用确切位置」，再回来选一次。")
  }
}

private fun askPoint(c: VmConfig, was: String = if (c.lat == 0.0 && c.lng == 0.0) "" else coord(c), wrong: Boolean = false) {
  AppState.ask(
    "指定位置", was, "39.90872, 116.39748",
    (if (wrong) "没看懂。" else "") + "先写纬度，再写经度，中间用逗号隔开，和卫星定位的坐标一样。国内地图 App 里查到的坐标会差几百米。",
  ) { s ->
    val v = DevHub.parse(s)
    if (v != null) engine.setLocation(c, DevHub.FIXED, v[0], v[1]) else askPoint(c, s, true)
  }
}

/** 现在正在用的（设置页、详情页也用）；空的 = 没在用 */
internal fun privacyNow(c: VmConfig): String {
  if (!engine.isRunning(c)) return ""
  val d = engine.dev
  return listOf(d.sensorsNow(), d.locationNow(), engine.cam.now()).filter { it.isNotEmpty() }.joinToString("、")
}

/** 入口上的一句话：在用什么；没在用就说给了什么 */
internal fun privacySub(c: VmConfig): String {
  val now = privacyNow(c)
  if (now.isNotEmpty()) return "正在用：$now"
  val on = listOfNotNull(
    if (c.sensors != DevHub.OFF) "传感器" else null,
    if (c.location != DevHub.OFF && locationWorks(c)) LOC_NAME[LOC.indexOf(c.location)] else null,
    if (c.camera != CamHub.OFF && cameraWorks(c)) (if (c.camera == CamHub.REAL) "相机" else "图片代替相机") else null,
    if (c.clipSync) "剪贴板" else null,
  )
  return if (on.isEmpty()) "都没给" else "给了：" + on.joinToString("、")
}
