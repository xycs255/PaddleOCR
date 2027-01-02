package com.xycs.vmbench

import android.graphics.BitmapFactory
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle

// 隐私权限（样稿 NGive）：位置、相机、传感器各一张卡，给到哪一步；最下面一键全部关闭，右上角是使用记录。
// 选项从左到右，给出去的越来越多。选了要手机权限的那一项时才去问；不允许就留在原来的。防截屏在虚拟机设置里，剪贴板在虚拟机设置和工具里。

private val LOC = listOf(DevHub.OFF, DevHub.FIXED, DevHub.FUZZY, DevHub.REAL)
private val LOC_NAME = listOf(R.string.phone_loc_off, R.string.phone_loc_fixed, R.string.phone_loc_rough, R.string.phone_loc_exact)
private val CAM = listOf(CamHub.OFF, CamHub.PICTURE, CamHub.REAL)
private val CAM_NAME = listOf(R.string.phone_loc_off, R.string.phone_cam_picture, R.string.phone_cam_real)

/** 问过手机、没允许的：卡片里给一个去系统设置的按钮，手机上改过就不再写 */
private object Refused {
  var location by mutableStateOf(false)
  var exact by mutableStateOf(false)
  var camera by mutableStateOf(false)
}

/** 换过图片就加一：小图重新读 */
private var picRev by mutableIntStateOf(0)

/** 要读文件、问系统的 */
private data class PermFacts(val api: Int = 0, val location: Int = DevHub.NONE, val camera: Boolean = false, val noCamera: Boolean = false, val sensors: Boolean = true, val slow: Boolean = false)

/** 实际会给的：厂商系统没开成先放下了的（[MakerExtras]）算关着，再选一次就重新试 */
internal fun cameraOf(c: VmConfig): String = if (engine.extras.allowed(c, MakerExtras.CAMERA)) c.camera else CamHub.OFF
internal fun sensorsOf(c: VmConfig): String = if (engine.extras.allowed(c, MakerExtras.SENSORS)) c.sensors else DevHub.OFF

/** 三项要写的，都是内存里的（这台的选项、引擎的字段）。引擎说一次话就算一次，算出来一样就不重画 */
internal data class PermNow(
  val location: String, val lat: Double, val lng: Double, val locProblem: DevHub.Trouble?, val away: Boolean,
  val camera: String, val camStale: String?, val camDead: Boolean, val camProblem: String?, val camDropped: Boolean,
  val sensors: String, val senStale: String?, val senDead: Boolean, val senDropped: Boolean,
)

internal fun permNow(c: VmConfig): PermNow {
  val e = engine
  val on = e.isRunning(c)
  val up = on && e.booted()
  return PermNow(
    c.location, c.lat, c.lng, if (on) e.dev.locationProblem() else null, !store.prefs().getBoolean("fgService", true),
    cameraOf(c), if (!e.cameraStale(c)) null else if (c.camera == CamHub.OFF) Words.get(R.string.phone_restart_gone) else restart("vm.camera"),
    up && c.camera != CamHub.OFF && e.cam.lens != 0 && !e.cam.ready, if (on) e.cam.problem() else null, cameraOf(c) != c.camera,
    sensorsOf(c), if (e.sensorsStale(c)) restart("vm.sensors") else null, up && c.sensors == DevHub.REAL && e.dev.mask != 0 && !e.dev.sensorsReady, sensorsOf(c) != c.sensors,
  )
}

@Composable
fun PrivacyScreen(c: VmConfig) {
  // 从手机的设置里回来，权限可能变了
  var back by remember { mutableIntStateOf(0) }
  val life = LocalLifecycleOwner.current.lifecycle
  LaunchedEffect(life) { life.repeatOnLifecycle(Lifecycle.State.RESUMED) { back++ } }
  // 渲染器库太旧 / 没起来，问不到它在用什么：照实写，不能让人以为没在用
  val blind by remember(c.id) { derivedStateOf { AppState.tick; engine.isRunning(c) && engine.booted() && !VmGfx.canDevices() } }
  SubPage(
    stringResource(R.string.phone_privacy), who = c.name, float = { PendingBar(c) },
    actions = { RoundButton(Ic.History, stringResource(R.string.phone_usage), { AppState.go(Route.Usage(c.id)) }) },
  ) {
    if (blind) item("unknown") { NoteText(stringResource(R.string.phone_use_unknown)) }
    item("ask") { AskParts(c, back) }
  }
}

@Composable
private fun AskParts(c: VmConfig, back: Int) {
  val e = engine
  val n by remember(c.id) { derivedStateOf { AppState.tick; permNow(c) } }
  // 问系统的：进来、从手机设置和权限框回来、改了选项时才问，不跟着引擎
  val f = rememberOff(PermFacts(), c.id, back, n.location, n.camera, n.sensors) {
    PermFacts(store.gsiOf(c)?.api() ?: 0, PhoneDevices.allowed(store.ctx), PhoneCamera.allowed(store.ctx), e.cam.none(c), e.dev.available().isNotEmpty(), e.needsFast(c))
  }
  // 正在用的是不是这台
  val r = if (e.current?.id == c.id) Readings.now else Reading()
  // c 还是同一个对象，光传它会被跳过、停在旧样子：要写的都从 n 里拿
  Column(verticalArrangement = Arrangement.spacedBy(Dim.Gap)) {
    // 首页点哪一项就跳到哪一段（AppState.jump）
    Column(Modifier.flash("ask/location")) { LocationPart(c, n, f, r) }
    Column(Modifier.flash("ask/camera")) { CameraPart(c, n, f, r) }
    Column(Modifier.flash("ask/sensors")) { SensorPart(c, n, f, r) }
    GlassButton(
      stringResource(R.string.phone_all_off), {
        if (c.location != DevHub.OFF) chooseLocation(c, DevHub.OFF)
        if (c.camera != CamHub.OFF) chooseCamera(c, CamHub.OFF)
        if (c.sensors == DevHub.REAL) turnSensors(c, false)
      }, Modifier.fillMaxWidth(), enabled = n.location != DevHub.OFF || n.camera != CamHub.OFF || n.sensors == DevHub.REAL, red = true,
    )
  }
}

/** 一张卡：图标块 + 名字 + 现在给的是什么（正在用时橙字写着）+ 右边的小图，中间的图，选项，最下面的说明 */
@Composable
private fun PermCard(
  tile: Tile, title: String, sub: String, since: Long, names: List<String>, selected: Int, onSelect: (Int) -> Unit, off: Set<Int> = emptySet(),
  right: (@Composable () -> Unit)? = null, picture: (@Composable () -> Unit)? = null, notes: @Composable () -> Unit = {},
) {
  val p = LocalPal.current
  GlassCard(gap = 14.dp) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
      TileBox(tile, 42.dp)
      Column(Modifier.weight(1f)) {
        Txt(title, Ty.Card, modifier = Modifier.semantics { heading() })
        if (since > 0) DotText(stringResource(R.string.base_dot, stringResource(R.string.phone_usage_now), spanText(rememberNow() - since)), p.orange, textColor = p.orangeText)
        else Txt(sub, Ty.Value, p.grey)
      }
      right?.invoke()
    }
    picture?.invoke()
    Seg(names, selected, onSelect, label = title, off = off)
    notes()
  }
}

/** 卡片里的一句说明；warn = 有事要处理（带图标），后面可以跟一个按钮 */
@Composable
private fun PermNote(text: String, warn: Boolean = false, action: Pair<String, () -> Unit>? = null) {
  val p = LocalPal.current
  Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
    if (warn) AppIcon(Ic.Warn, null, p.ink, 20.dp)
    Txt(text, Ty.Small, if (warn) p.ink else p.grey, Modifier.weight(1f))
    if (action != null) SmallButton(action.first, action.second)
  }
}

@Composable
private fun LocationPart(c: VmConfig, n: PermNow, f: PermFacts, r: Reading) {
  val ok = DevHub.canLocate(f.api)
  val at = if (ok) LOC.indexOf(n.location).coerceAtLeast(0) else 0
  val problem = if (ok) n.locProblem else null
  val refused = Refused.location && f.location == DevHub.NONE
  val coarse = Refused.exact && f.location != DevHub.FINE
  val settings = stringResource(R.string.base_to_settings) to { AppState.host.openAppInfo() }
  PermCard(
    Tile(Ic.Pin, TileColor.Blue), stringResource(R.string.phone_loc),
    stringResource(listOf(R.string.base_off, R.string.phone_loc_fixed_sub, R.string.phone_loc_rough_sub, R.string.phone_loc_exact_sub)[at]), r.locSince, LOC_NAME.map { stringResource(it) }, at,
    { chooseLocation(c, LOC[it]) }, if (!ok) setOf(1, 2, 3) else if (coarse && n.location != DevHub.REAL) setOf(3) else emptySet(),
    picture = { RangeMap(at, if (at == 1) ({ askPoint(c) }) else null) },
  ) {
    if (at == 1) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
      Column(Modifier.weight(1f)) {
        Txt(stringResource(R.string.phone_place), Ty.Row)
        Txt(coord(n.lat, n.lng), Ty.Sub, LocalPal.current.grey)
      }
      SmallButton(stringResource(R.string.phone_place_change), { askPoint(c) })
    }
    when {
      !ok -> PermNote(stringResource(R.string.phone_old))
      refused -> PermNote(stringResource(R.string.phone_loc_denied), true, settings)
      coarse -> PermNote(stringResource(R.string.phone_loc_coarse), true, settings)
      problem != null -> PermNote(stringResource(locWhy(problem)), true, wayOut(problem)?.let { stringResource(R.string.base_to_settings) to it })
    }
    // 没有前台服务，手机不让后台的 App 用定位
    if (ok && n.away && at >= 2) PermNote(stringResource(R.string.phone_away))
  }
}

@Composable
private fun CameraPart(c: VmConfig, n: PermNow, f: PermFacts, r: Reading) {
  val ok = CamHub.works(f.api)
  val at = if (ok) CAM.indexOf(n.camera).coerceAtLeast(0) else 0
  val problem = if (ok) n.camProblem else null
  val pic = rememberOff<ImageBitmap?>(null, c.id, n.camera, picRev) { if (c.camera == CamHub.PICTURE) thumb(c) else null }
  val settings = stringResource(R.string.base_to_settings) to { AppState.host.openAppInfo() }
  PermCard(
    Tile(Ic.Camera, TileColor.Purple), stringResource(R.string.phone_cam),
    stringResource(if (at == 0) R.string.base_off else if (at == 2) R.string.phone_cam_real_sub else if (pic == null) R.string.phone_cam_test_sub else R.string.phone_cam_picture_sub), r.cameraSince,
    CAM_NAME.map { stringResource(it) }, at, { chooseCamera(c, CAM[it]) }, if (!ok) setOf(1, 2) else if (f.noCamera) setOf(2) else emptySet(),
    right = if (at != 1) null else ({
      val say = stringResource(R.string.phone_cam_change)
      Box(Modifier.size(52.dp).tap({ choosePicture(c) }, ring = 16.dp).semantics { contentDescription = say }.clip(RoundedCornerShape(16.dp)).background(LocalPal.current.track), contentAlignment = Alignment.Center) {
        if (pic != null) Image(pic, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) else AppIcon(Ic.Image, null)
      }
    }),
  ) {
    when {
      !ok -> PermNote(stringResource(R.string.phone_old))
      n.camDropped -> PermNote(stringResource(R.string.setting_dev_failed_off), true)
      f.slow && at > 0 -> PermNote(stringResource(R.string.engine_needs_fast_mode), true)
      f.noCamera -> PermNote(stringResource(R.string.phone_no_cam))
      Refused.camera && !f.camera -> PermNote(stringResource(R.string.phone_cam_denied), true, settings)
      n.camStale != null -> PermNote(n.camStale, true)
      problem != null -> PermNote(stringResource(camWhy(problem)), true, if (f.camera) null else settings)
      n.camDead -> PermNote(stringResource(R.string.phone_dead), true)
      at == 2 -> PermNote(stringResource(R.string.phone_pause))
    }
  }
}

@Composable
private fun SensorPart(c: VmConfig, n: PermNow, f: PermFacts, r: Reading) {
  val on = n.sensors == DevHub.REAL
  PermCard(
    Tile(Ic.Sensors, TileColor.Teal), stringResource(R.string.phone_sen), stringResource(if (on) R.string.phone_sen_on_sub else R.string.base_off), r.sensorsSince,
    listOf(stringResource(R.string.phone_loc_off), stringResource(R.string.phone_sen_on)), if (on) 1 else 0, { turnSensors(c, it == 1) },
  ) {
    when {
      n.senDropped -> PermNote(stringResource(R.string.setting_dev_failed_off), true)
      f.slow && on -> PermNote(stringResource(R.string.engine_needs_fast_mode), true)
      n.senStale != null -> PermNote(n.senStale, true)
      n.senDead -> PermNote(stringResource(R.string.phone_dead), true)
      on && !f.sensors -> PermNote(stringResource(R.string.phone_sen_none))
      on -> PermNote(stringResource(R.string.phone_pause))
    }
  }
}

// ---------------- 范围示意图 ----------------

private val PARK = listOf("M200 0h86l10 50-88 8z", "M16 62l50-4 6 40-50 4z")
private const val WATER = "M0 126C70 138 120 112 190 122S296 100 326 108V176H0z"
private val ROADS = listOf("M0 46L326 20" to 8f, "M0 112L326 82" to 9f, "M86 0L112 176" to 9f, "M190 0L214 176" to 9f, "M0 80L326 54" to 4f, "M36 0L52 176" to 4f, "M140 0L160 176" to 4f, "M262 0L282 176" to 4f)

/** 位置给到哪一步的示意图，不是真的地图：关闭没有点，指定只有点，大致一大圈，精确一小圈。换一档圆圈跟着变大变小 */
@Composable
private fun RangeMap(at: Int, onClick: (() -> Unit)?) {
  val p = LocalPal.current
  val say = stringResource(listOf(R.string.phone_map_off, R.string.phone_map_fixed, R.string.phone_map_rough, R.string.phone_map_exact)[at])
  val want = floatArrayOf(0f, 0f, 62f, 18f)[at]
  val still = rememberReduceMotion()
  val r = if (still) rememberUpdatedState(want) else animateFloatAsState(want, tween(260, easing = Motion.Ease), label = "range")
  val parts = remember {
    fun path(d: String) = PathParser().parsePathString(d).toPath()
    Triple(PARK.map(::path), path(WATER), ROADS.map { path(it.first) to it.second })
  }
  val land = if (p.dark) Color(0xFF1B2133) else Color(0xFFEDF1F9)
  val park = if (p.dark) Color(0xFF1F3B33) else Color(0xFFCBE9CF)
  val water = if (p.dark) Color(0xFF1B3A5C) else Color(0xFFB9DCF6)
  val road = if (p.dark) Color(0xFF323B54) else Color(0xFFFFFFFF)
  val blue = TileColor.Blue
  Canvas(
    Modifier.fillMaxWidth().height(176.dp).tap(onClick, ring = Dim.RInner).semantics { contentDescription = say }.clip(RoundedCornerShape(Dim.RInner)),
  ) {
    drawRect(land)
    withTransform({
      val k = maxOf(size.width / 326f, size.height / 176f)
      translate((size.width - 326f * k) / 2, (size.height - 176f * k) / 2)
      scale(k, k, Offset.Zero)
    }) {
      parts.first.forEach { drawPath(it, park) }
      drawPath(parts.second, water)
      parts.third.forEach { (d, w) -> drawPath(d, road, style = Stroke(w)) }
    }
    val rr = r.value.dp.toPx()
    if (rr > 1f) {
      drawCircle(blue.copy(alpha = 0.22f), rr)
      drawCircle(blue.copy(alpha = 0.6f), rr, style = Stroke(1.5.dp.toPx()))
    }
    if (at > 0) {
      drawCircle(Color.White, 9.dp.toPx())
      drawCircle(blue, 6.5.dp.toPx())
    } else drawRect(land, alpha = 0.45f)
  }
}

/** 去哪里能解决；手机本来就给不了的，没有按钮 */
internal fun wayOut(t: DevHub.Trouble): (() -> Unit)? = when (t) {
  DevHub.Trouble.SWITCH_OFF -> ({ AppState.host.openLocationSettings() })
  DevHub.Trouble.NOT_ALLOWED, DevHub.Trouble.NOT_EXACT -> ({ AppState.host.openAppInfo() })
  else -> null
}

/** 选了但这次开机没带上：参数太长放不下的，光重启没有用 */
private fun restart(key: String) = Words.get(if (engine.leftOut(key)) R.string.phone_left_out else R.string.phone_restart_to)

/** 位置给不了的原因 */
private fun locWhy(t: DevHub.Trouble): Int = when (t) {
  DevHub.Trouble.NO_HARDWARE -> R.string.phone_no_gps
  DevHub.Trouble.NOT_ALLOWED -> R.string.phone_loc_denied
  DevHub.Trouble.NOT_EXACT -> R.string.phone_loc_coarse
  DevHub.Trouble.SWITCH_OFF -> R.string.phone_loc_switch
  DevHub.Trouble.NOT_NOW -> R.string.phone_loc_wait
}

internal fun turnSensors(c: VmConfig, on: Boolean) {
  engine.setSensors(c, on)
  // 开机时已经带着的，早就关过了，不用再说
  if (on && !(engine.isRunning(c) && engine.dev.mask != 0)) AppState.alert(
    Words.get(R.string.phone_sen_first), Words.get(R.string.phone_sen_first_sub),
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
  Refused.camera = false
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
    else AppState.dialog = DialogSpec(Words.get(R.string.phone_denied), Words.get(R.string.phone_denied_cam), Words.get(R.string.base_to_settings), onConfirm = { AppState.host.openAppInfo() })
  }
}

/** 选了摄像头、可是没有手机的画面时说的话。problem 是引擎记日志用的中文（PhoneCamera） */
internal fun camWhy(problem: String): Int = when {
  problem == CamHub.NOT_ALLOWED -> R.string.phone_cam_denied
  "别的 App" in problem -> R.string.phone_cam_busy
  "不许用" in problem -> R.string.phone_cam_block
  else -> R.string.phone_cam_fail
}

/** 早就选了真实，手机的权限却没了（「仅此一次」会过期），虚拟机里正开着相机：再问一次 */
internal fun askCameraAgain(c: VmConfig) {
  AppState.host.askCamera { ok ->
    Refused.camera = !ok
    if (ok) engine.cam.apply()
    else if (AppState.dialog == null) AppState.dialog =
      DialogSpec(Words.get(R.string.phone_denied), Words.get(R.string.phone_denied_cam_now, c.name), Words.get(R.string.base_to_settings), onConfirm = { AppState.host.openAppInfo() })
  }
}

private fun choosePicture(c: VmConfig) {
  AppState.dialog = DialogSpec(
    Words.get(R.string.phone_cam_change), Words.get(R.string.phone_cam_pick_note),
    Words.get(R.string.base_cancel), cancel = null, items = listOf(Words.get(R.string.phone_cam_pick_own), Words.get(R.string.phone_cam_pick_test)),
    onPick = { i ->
      if (i == 1) engine.setPicture(c, null) { picRev++ }
      else AppState.host.pick(arrayOf("image/*")) { uri ->
        engine.setPicture(c, uri) { why ->
          picRev++
          if (why != null) AppState.alert(Words.get(R.string.phone_cam_not_set), why)
        }
      }
    },
  )
}

/** 定位给什么：指定位置还没有地方就先选（取消就留在原来的）；大概、真实的先问手机 */
internal fun chooseLocation(c: VmConfig, how: String) {
  Refused.location = false
  Refused.exact = false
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
      AppState.dialog = DialogSpec(Words.get(R.string.phone_denied), Words.get(R.string.phone_denied_loc), Words.get(R.string.base_to_settings), onConfirm = { AppState.host.openAppInfo() })
      return@askLocation
    }
    val part = how == DevHub.REAL && got != DevHub.FINE
    engine.setLocation(c, if (part) DevHub.FUZZY else how, 0.0, 0.0)
    if (part) AppState.alert(Words.get(R.string.phone_rough_first), Words.get(R.string.phone_rough_first_sub))
  }
}

private fun askPoint(c: VmConfig, was: String = if (c.lat == 0.0 && c.lng == 0.0) "" else coord(c.lat, c.lng), wrong: Boolean = false) {
  AppState.ask(
    Words.get(R.string.phone_place), was, "39.90872, 116.39748", (if (wrong) Words.get(R.string.phone_place_bad) + "\n" else "") + Words.get(R.string.phone_place_ask),
  ) { s ->
    val v = DevHub.parse(s)
    if (v != null) engine.setLocation(c, DevHub.FIXED, v[0], v[1]) else askPoint(c, s, true)
  }
}

/** 详情页那一行：只写开着的，「位置 大致 · 相机 图片」；都关着写「均已关闭」。api = 这台系统的（VmFact） */
internal fun privacyLine(c: VmConfig, api: Int): String {
  val loc = if (DevHub.canLocate(api)) LOC_NAME[LOC.indexOf(c.location).coerceAtLeast(0)] else LOC_NAME[0]
  val cam = if (CamHub.works(api)) CAM_NAME[CAM.indexOf(cameraOf(c)).coerceAtLeast(0)] else CAM_NAME[0]
  val sen = if (sensorsOf(c) == DevHub.REAL) R.string.phone_sen_on else R.string.phone_loc_off
  val on = listOf(R.string.phone_privacy_loc to loc, R.string.phone_privacy_cam to cam, R.string.phone_privacy_sen to sen).filter { it.second != R.string.phone_loc_off }
  return if (on.isEmpty()) Words.get(R.string.phone_privacy_none) else on.joinToString(" · ") { Words.get(it.first, Words.get(it.second)) }
}

/** 虚拟机现在正在用的，选的地方、图片代替也算：「加速度计 50 次/秒、真实位置」；没在用是空的 */
internal fun privacyNow(c: VmConfig): String {
  if (!engine.isRunning(c)) return ""
  val d = engine.dev
  return listOf(d.sensorsNow(), d.locationNow(), engine.cam.now()).filter { it.isNotEmpty() }.joinToString("、")
}
