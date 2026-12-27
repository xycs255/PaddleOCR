package com.xycs.vmbench

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle

// 隐私权限（v147 样稿 FPrivacy、FPrivacyDark、FPrivacyPlace）：现在在读什么，定位 / 相机 / 传感器给到哪一步，剪贴板、防截屏。
// 选项从左到右，给出去的越来越多。选了要手机权限的那一项时才去问；不允许就留在原来的。

private val LOC = listOf(DevHub.OFF, DevHub.FIXED, DevHub.FUZZY, DevHub.REAL)
private val LOC_NAME = listOf("关闭", "指定位置", "大概", "真实")
private val CAM = listOf(CamHub.OFF, CamHub.PICTURE, CamHub.REAL)
private val CAM_NAME = listOf("关闭", "图片代替", "真实")

/** 问过手机、没允许的：标题右边给一条去系统设置的路，手机上改过就不再写 */
private object Refused {
  var location by mutableStateOf(false)
  var exact by mutableStateOf(false)
  var camera by mutableStateOf(false)
}

/** 换过图片就加一：小图重新读 */
private var picRev by mutableIntStateOf(0)

/** 要读文件、问系统的 */
private data class PermFacts(val api: Int = 0, val location: Int = DevHub.NONE, val camera: Boolean = false, val noCamera: Boolean = false, val sensors: String = "", val maker: Boolean = false)

/** 三项要写的，都是内存里的（这台的选项、引擎的字段）。引擎说一次话就算一次，算出来一样就不重画 */
internal data class PermNow(
  val location: String, val lat: Double, val lng: Double, val locProblem: DevHub.Trouble?, val away: Boolean,
  val camera: String, val camStale: String?, val camDead: Boolean, val camProblem: String?,
  val sensors: String, val senStale: String?, val senDead: Boolean,
)

internal fun permNow(c: VmConfig): PermNow {
  val e = engine
  val on = e.isRunning(c)
  val up = on && e.booted()
  return PermNow(
    c.location, c.lat, c.lng, if (on) e.dev.locationProblem() else null, !store.prefs().getBoolean("fgService", true),
    c.camera, if (!e.cameraStale(c)) null else if (c.camera == CamHub.OFF) "现在虚拟机里拍到的是黑的，重启后就没有相机了" else restart("vm.camera"),
    up && c.camera != CamHub.OFF && e.cam.lens != 0 && !e.cam.ready, if (on) e.cam.problem() else null,
    c.sensors, if (e.sensorsStale(c)) restart("vm.sensors") else null, up && c.sensors == DevHub.REAL && e.dev.mask != 0 && !e.dev.sensorsReady,
  )
}

@Composable
fun PrivacyScreen(c: VmConfig) {
  // 从手机的设置里回来，权限可能变了
  var back by remember { mutableIntStateOf(0) }
  val life = LocalLifecycleOwner.current.lifecycle
  LaunchedEffect(life) { life.repeatOnLifecycle(Lifecycle.State.RESUMED) { back++ } }
  AppPage(header = { BackHeader("隐私权限", sub = "它能看到什么，你说了算", who = c.name) }, float = { PendingBar(c) }) {
    item("now") { NowBars(c) }
    item("ask") { AskParts(c, back) }
    item("rows") { MoreRows(c) }
    item("foot") {
      Txt(
        "这里只管${c.name}，管不到你手机自带的系统。它里面的应用真的在用时才去读，不用了马上停。\n" +
          "剪贴板共享后，复制的文字两边互通，密码也会过去。\n" +
          "防截屏打开后，它开着时手机的截图、录屏、投屏和最近任务里都没有这个 App；「工具」里自己的截图和录屏照常能用。\n" +
          "以后不想给了，在这里改成关闭；在手机设置里收回权限，手机会把虚拟机一起关掉。",
        Ty.Small, LocalPal.current.grey, Modifier.padding(horizontal = Dim.Edge).padding(top = 14.dp),
      )
    }
  }
}

/** 现在正在读什么（[ReadingBars]）。没在读是安静的一条；这台关着、还没开好就不放 */
@Composable
private fun NowBars(c: VmConfig) {
  AppState.tick
  if (!engine.isRunning(c) || !engine.booted()) return
  val m = Modifier.padding(horizontal = Dim.Edge).padding(top = 4.dp)
  if (Readings.now.any) ReadingBars(c, m)
  else if (!VmGfx.canDevices()) ReadingBar("暂时看不到它在读什么", null, modifier = m)
  else ReadingBar("现在没在读你的位置", privacyNow(c).let { if (it.isEmpty()) null else "给它的是：$it" } ?: when (c.location) {
    DevHub.OFF -> "问起定位，什么都拿不到"
    DevHub.FIXED -> "问起定位，只会拿到你选的地方"
    else -> "一开始读，这里就会写出来"
  }, modifier = m)
}

@Composable
private fun AskParts(c: VmConfig, back: Int) {
  val e = engine
  val n by remember(c.id) { derivedStateOf { AppState.tick; permNow(c) } }
  // 问系统的：进来、从手机设置和权限框回来、改了选项时才问，不跟着引擎
  val f = rememberOff(PermFacts(), c.id, back, n.location, n.camera, n.sensors) {
    PermFacts(store.gsiOf(c)?.api() ?: 0, PhoneDevices.allowed(store.ctx), PhoneCamera.allowed(store.ctx), e.cam.none(c), e.dev.available().joinToString("、"), store.isMaker(c))
  }
  // c 还是同一个对象，光传它会被跳过、停在旧样子：要写的都从 n 里拿
  Column(Modifier.padding(top = 6.dp)) {
    // 首页点哪一项就跳到哪一段（AppState.jump）
    Column(Modifier.flash("ask/location")) { LocationPart(c, n, f) }
    Column(Modifier.flash("ask/camera")) { CameraPart(c, n, f) }
    Column(Modifier.flash("ask/sensors")) { SensorPart(c, n, f) }
  }
}

/** 一项：图标 + 名字（右边是选的地方、图片，或者去系统设置的路）+ 选项 + 说明 */
@Composable
private fun PermPart(icon: ImageVector, title: String, options: List<Option>, selected: Int, onSelect: (Int) -> Unit, side: (@Composable () -> Unit)?, notes: @Composable () -> Unit) {
  val below = bigText()
  SectionTitle(title, icon = icon, top = 18.dp, trailing = if (below) null else side)
  if (below && side != null) Row(Modifier.padding(start = Dim.Edge + 38.dp, end = Dim.Edge), verticalAlignment = Alignment.CenterVertically) { side() }
  OptionGroup(options, selected, onSelect, Modifier.padding(horizontal = Dim.Edge).padding(top = 10.dp), label = title)
  notes()
}

/** 标题、说明右边的链接：字贴着右边、不把这一行撑高，能点的地方还是 48（往上下左边多出去） */
@Composable
internal fun SideLink(text: String, onClick: () -> Unit, enabled: Boolean = true) {
  val p = LocalPal.current
  Box(
    Modifier.layout { m, k ->
      val b = m.measure(k.copy(minWidth = 0, minHeight = 0))
      val h = minOf(b.height, 24.sp.roundToPx())  // 跟着字号长，不然字大时和旁边的对不齐
      val w = b.width - 12.dp.roundToPx()
      layout(w, h) { b.place(w - b.width, (h - b.height) / 2) }
    }.heightIn(min = Dim.Touch).widthIn(min = Dim.Touch).tap(onClick, enabled, Role.Button).padding(start = 12.dp),
    contentAlignment = Alignment.CenterEnd,
  ) { Txt(text, Ty.Link, if (enabled) p.violetText else p.grey) }
}

/** 选项下面的说明；warn = 有事要处理（带图标），后面可以跟一条链接 */
@Composable
private fun PermNote(text: String, warn: Boolean = false, action: Pair<String, () -> Unit>? = null) {
  val p = LocalPal.current
  Row(Modifier.padding(horizontal = Dim.Edge).padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
    if (warn) {
      AppIcon(Ic.Warn, null, p.ink, Dim.IconRow)
      Spacer(Modifier.width(Dim.IconGap))
    }
    Txt(text, Ty.Small, if (warn) p.ink else p.grey, Modifier.weight(1f))
    if (action != null) {
      Spacer(Modifier.width(12.dp))
      SideLink(action.first, action.second)
    }
  }
}

/** 厂商系统有意先不带的：选了也不起作用，说清楚 */
private fun makerNot(what: String) = "导入的一加、OPPO、realme 系统先不给${what}：还没在这些系统上试过，免得多一个开不了机的原因"

private const val TOO_OLD = "安卓 13 及以前的系统还不支持"
private val toSettings = "去系统设置打开" to { AppState.host.openAppInfo() }

@Composable
private fun LocationPart(c: VmConfig, n: PermNow, f: PermFacts) {
  val ok = DevHub.canLocate(f.api)
  val problem = if (ok) n.locProblem else null
  val refused = Refused.location && f.location == DevHub.NONE
  val coarse = Refused.exact && f.location != DevHub.FINE
  // 没有前台服务，手机不让后台的 App 用定位
  val away = if (n.away) "。切到别的 App 时会停（设置里的「留在后台」关着）" else ""
  PermPart(
    Ic.Location, "定位",
    listOf(
      Option("关闭", "拿不到"), Option("指定位置", "你选的地方", ok), Option("大概", "知道哪一片", ok),
      if (coarse && n.location != DevHub.REAL) Option("真实", "系统没给", false) else Option("真实", "准确位置", ok),
    ),
    if (ok) LOC.indexOf(n.location) else 0, { chooseLocation(c, LOC[it]) },
    when {
      !ok -> null
      refused || coarse -> ({ SideLink(toSettings.first, toSettings.second) })
      n.location == DevHub.FIXED -> ({
        Txt(coord(n.lat, n.lng), Ty.Value, LocalPal.current.grey, Modifier.padding(end = 14.dp), maxLines = 1)
        SideLink("换地方", { askPoint(c) })
      })
      else -> null
    },
  ) {
    when {
      !ok -> PermNote(TOO_OLD)
      n.location == DevHub.FUZZY -> PermNote("只说在哪一片（约 3 公里见方），不给准确位置；有时会离得很近$away")
      n.location == DevHub.REAL -> PermNote("手机在哪，虚拟机就在哪$away")
    }
    if (problem != null) PermNote("${problem.say}，虚拟机收不到位置", true, wayOut(problem)?.let { "去设置" to it })
  }
}

@Composable
private fun CameraPart(c: VmConfig, n: PermNow, f: PermFacts) {
  val ok = CamHub.works(f.api) && !f.maker
  val problem = if (ok) n.camProblem else null
  val pic = rememberOff<ImageBitmap?>(null, c.id, n.camera, picRev) { if (c.camera == CamHub.PICTURE) thumb(c) else null }
  PermPart(
    Ic.Camera, "相机",
    listOf(Option("关闭", "拿不到"), Option("图片代替", "你选的图片", ok), if (f.noCamera) Option("真实", "手机没有相机", false) else Option("真实", "镜头画面", ok)),
    if (ok) CAM.indexOf(n.camera) else 0, { chooseCamera(c, CAM[it]) },
    when {
      !ok -> null
      Refused.camera && !f.camera -> ({ SideLink(toSettings.first, toSettings.second) })
      n.camera == CamHub.PICTURE -> ({
        if (pic != null) Image(pic, "现在用的图片", Modifier.size(32.dp).clip(RoundedCornerShape(8.dp)), contentScale = ContentScale.Crop)
        else Txt("测试画面", Ty.Value, LocalPal.current.grey)
        Spacer(Modifier.width(10.dp))
        SideLink("换图", { choosePicture(c) })
      })
      else -> null
    },
  ) {
    when {
      f.maker -> PermNote(makerNot("相机"))
      !ok -> PermNote(TOO_OLD)
      f.noCamera -> PermNote("你的手机没有相机，可以改用图片代替", true)
      n.camStale != null -> PermNote(n.camStale, true)
      n.camDead -> PermNote("这个系统里没接上，虚拟机用不了相机", true)
      n.camera == CamHub.REAL -> PermNote("手机的前后相机，切到别的 App 时先停。有的系统不带相机软件，要自己装一个")
    }
    if (problem != null) PermNote(camWhy(problem), true, if (f.camera) null else "去设置" to { AppState.host.openAppInfo() })
  }
}

@Composable
private fun SensorPart(c: VmConfig, n: PermNow, f: PermFacts) {
  val on = n.sensors == DevHub.REAL && !f.maker
  PermPart(
    Ic.Sensors, "传感器", listOf(Option("关闭", "拿不到，不能自动转屏"), Option("真实", "知道转动和晃动", !f.maker)), if (on) 1 else 0, { turnSensors(c, it == 1) }, null,
  ) {
    when {
      f.maker -> PermNote(makerNot("传感器"))
      n.senStale != null -> PermNote(n.senStale, true)
      n.senDead -> PermNote("这个系统里没接上，虚拟机收不到数据", true)
      on -> PermNote(f.sensors.ifEmpty { "这部手机没有能用的传感器" } + "。切到别的 App 时先停")
    }
  }
}

@Composable
private fun MoreRows(c: VmConfig) {
  val (clip, hide) = remember(c.id) { derivedStateOf { AppState.tick; c.clipSync to c.noCapture } }.value
  ListGroup(Modifier.padding(top = 20.dp)) {
    ToggleRow("剪贴板", null, clip, { engine.setClipSync(c, it) }, leading = Ic.Clipboard, on = "共享", off = "不共享", modifier = Modifier.flash("rows/clip"))
    ToggleRow("防截屏和录屏", null, hide, { engine.setNoCapture(c, it) }, leading = Ic.NoCapture, modifier = Modifier.flash("rows/secure"))
    ListRow("手机信息", value = Identity.title(c.ident), icon = Ic.Phone, chevron = true, onClick = { AppState.go(Route.DeviceInfo(c.id)) })
    ListRow("照片和通讯录", value = "从不共享", icon = Ic.People)
    ListRow("麦克风", value = "还不支持", icon = Ic.Mic, divider = false)
  }
}

/** 去哪里能解决；手机本来就给不了的，没有按钮 */
internal fun wayOut(t: DevHub.Trouble): (() -> Unit)? = when (t) {
  DevHub.Trouble.SWITCH_OFF -> ({ AppState.host.openLocationSettings() })
  DevHub.Trouble.NOT_ALLOWED, DevHub.Trouble.NOT_EXACT -> ({ AppState.host.openAppInfo() })
  else -> null
}

/** 选了但这次开机没带上：参数太长放不下的，光重启没有用 */
private fun restart(key: String) = if (engine.leftOut(key)) "启动参数太长，这次没放进去。在「开发与测试 → 内核与启动」里删掉一些，再重启这台虚拟机" else "重启这台虚拟机后生效"

internal fun turnSensors(c: VmConfig, on: Boolean) {
  engine.setSensors(c, on)
  // 开机时已经带着的，早就关过了，不用再说
  if (on && !(engine.isRunning(c) && engine.dev.mask != 0)) AppState.alert(
    "传感器打开了", "第一次带着传感器开机时，会关掉虚拟机里的「自动旋转」，不然它会一直用着传感器。只关这一次，想要可以在虚拟机里再打开。" +
      if (engine.isRunning(c)) "现在要重启这台虚拟机才生效。" else "",
  )
}

private fun coord(lat: Double, lng: Double) = String.format(java.util.Locale.ROOT, "%.5f, %.5f", lat, lng)

/** 小图：选的那张缩到 100 像素左右；没选过是 null（用的是测试画面） */
private fun thumb(c: VmConfig): ImageBitmap? {
  val f = CamPicture.file(c.dir)
  if (!f.isFile) return null
  val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
  BitmapFactory.decodeFile(f.path, o)
  o.inSampleSize = (minOf(o.outWidth, o.outHeight) / 100).coerceAtLeast(1)
  o.inJustDecodeBounds = false
  return BitmapFactory.decodeFile(f.path, o)?.asImageBitmap()
}

/** 相机给什么：真实的先问手机，不允许就不变；图片代替的还没有图就先选 */
internal fun chooseCamera(c: VmConfig, how: String) {
  when (how) {
    CamHub.REAL -> askCamera(c)
    CamHub.PICTURE -> if (CamPicture.file(c.dir).isFile) engine.setCamera(c, how) else choosePicture(c)
    else -> engine.setCamera(c, CamHub.OFF)
  }
}

private fun askCamera(c: VmConfig) {
  AppState.host.askCamera { ok ->
    Refused.camera = !ok
    if (ok) engine.setCamera(c, CamHub.REAL)
    else AppState.dialog = DialogSpec(
      "手机没有允许", "相机还是原来的「${CAM_NAME[CAM.indexOf(c.camera)]}」。想用的话，到手机设置里这个 App 的「权限」中允许相机，再回来选一次。",
      "去设置", onConfirm = { AppState.host.openAppInfo() },
    )
  }
}

/** 选了真实、可是没有手机的画面时说的话 */
internal fun camWhy(problem: String) = "$problem，虚拟机里是一片灰"

/** 早就选了真实，手机的权限却没了（「仅此一次」会过期），虚拟机里正开着相机：再问一次 */
internal fun askCameraAgain(c: VmConfig) {
  AppState.host.askCamera { ok ->
    Refused.camera = !ok
    if (ok) engine.cam.apply()
    else if (AppState.dialog == null) AppState.dialog = DialogSpec(
      "手机没有允许", "${c.name}里的应用正在开相机，现在只能看到一片灰。想用的话，到手机设置里这个 App 的「权限」中允许相机。",
      "去设置", onConfirm = { AppState.host.openAppInfo() },
    )
  }
}

private fun choosePicture(c: VmConfig) {
  AppState.dialog = DialogSpec(
    "用哪张图片", "它打开相机时，拍到的一直是这一张。选好的会存一份在这台虚拟机里，不影响原来那张。",
    "取消", cancel = null, items = listOf("自己选一张", "测试画面"),
    onPick = { i ->
      if (i == 1) engine.setPicture(c, null) { picRev++ }
      else AppState.host.pick(arrayOf("image/*")) { uri ->
        engine.setPicture(c, uri) { why ->
          picRev++
          if (why != null) AppState.alert("没有换", why)
        }
      }
    },
  )
}

/** 定位给什么：指定位置还没有地方就先选（取消就留在原来的）；大概、真实的先问手机 */
internal fun chooseLocation(c: VmConfig, how: String) {
  when (how) {
    DevHub.OFF -> engine.setLocation(c, how, 0.0, 0.0)
    DevHub.FIXED -> if (c.lat == 0.0 && c.lng == 0.0) askPoint(c) else engine.setLocation(c, how, c.lat, c.lng)
    else -> askPhone(c, how)
  }
}

private fun askPhone(c: VmConfig, how: String) {
  AppState.host.askLocation(how == DevHub.REAL) { got ->
    Refused.location = got == DevHub.NONE
    Refused.exact = how == DevHub.REAL && got == DevHub.COARSE
    if (got == DevHub.NONE) {
      AppState.dialog = DialogSpec(
        "手机没有允许", "定位还是原来的「${LOC_NAME[LOC.indexOf(c.location)]}」。想用的话，到手机设置里这个 App 的「权限」中允许位置，再回来选一次。",
        "去设置", onConfirm = { AppState.host.openAppInfo() },
      )
      return@askLocation
    }
    val part = how == DevHub.REAL && got != DevHub.FINE
    engine.setLocation(c, if (part) DevHub.FUZZY else how, 0.0, 0.0)
    if (part) AppState.alert("先用大概位置", "手机只允许了大致位置，给不了准的。要用真实位置，到手机设置里打开「使用确切位置」，再回来选一次。")
  }
}

private fun askPoint(c: VmConfig, was: String = if (c.lat == 0.0 && c.lng == 0.0) "" else coord(c.lat, c.lng), wrong: Boolean = false) {
  AppState.ask(
    "指定位置", was, "39.90872, 116.39748",
    (if (wrong) "没看懂。" else "") + "先写纬度，再写经度，中间用逗号隔开，和卫星定位的坐标一样。国内地图 App 里查到的坐标会差几百米。",
  ) { s ->
    val v = DevHub.parse(s)
    if (v != null) engine.setLocation(c, DevHub.FIXED, v[0], v[1]) else askPoint(c, s, true)
  }
}

/** 这台页面上的一句话：「定位 大概 · 相机 图片代替 · 传感器 关闭」。api = 这台系统的（VmFact） */
internal fun privacyLine(c: VmConfig, api: Int, maker: Boolean = false): String {
  val loc = if (DevHub.canLocate(api)) LOC_NAME[LOC.indexOf(c.location)] else LOC_NAME[0]
  val cam = if (CamHub.works(api) && !maker) CAM_NAME[CAM.indexOf(c.camera)] else CAM_NAME[0]
  return "定位 $loc · 相机 $cam · 传感器 " + if (c.sensors == DevHub.REAL && !maker) "真实" else "关闭"
}

/** 虚拟机现在正在用的，选的地方、图片代替也算：「加速度计 50 次/秒、真实位置」；没在用是空的 */
internal fun privacyNow(c: VmConfig): String {
  if (!engine.isRunning(c)) return ""
  val d = engine.dev
  return listOf(d.sensorsNow(), d.locationNow(), engine.cam.now()).filter { it.isNotEmpty() }.joinToString("、")
}
