package com.xycs.vmbench

import android.location.Location
import android.provider.Settings
import android.view.View
import android.view.Window
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

// 画面工具面板（样稿 GPanel）：从下面升起，盖在画面上，点遮罩、往下拖、返回键收起。画面页私有，两个主题都是深色，底是半透明的实色（不模糊，不拖慢画面）。
// 面板关着的时候什么都不组合；开着的时候，会变的只有几处（正在使用、录屏的计时、流畅度测试的进度、刷新率、剪贴板、关机 / 强制停止）
// 各自读自己的状态，面板本身不读 tick，所以不会拖着面板整个重组。

/** 面板入口：关着的时候什么都不画。landscape = 手机现在是不是横着的（决定「横屏 / 竖屏」那格写什么、一行放几个） */
@Composable
internal fun ToolsSheetHost(c: VmConfig, state: MutableState<Boolean>, landscape: Boolean) {
  val close = { state.value = false }
  // 面板开着时，返回键先关面板（比页面根那个转发给虚拟机的先）
  DragSheet(
    state.value, close, c.name, scrimDesc = stringResource(R.string.phone_tools_shut), immersive = true, maxWidth = if (landscape) 680.dp else 560.dp,
    actions = {
      RoundButton(Ic.Gear, stringResource(R.string.phone_settings), { close(); AppState.go(Route.VmSettings(c.id)) }, flat = true)
      PowerKey(c, close)
    },
  ) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
      InUse(c, close)
      GlassCard(pad = 8.dp) { Daily(c, landscape, close) }
      GlassCard(pad = 2.dp) { Keys() }
      GlassCard(pad = 0.dp) {
        RefreshPart(c)
        ClipPart(c)
      }
      SmoothPart(close)
    }
  }
}

@Composable
private fun PowerKey(c: VmConfig, close: () -> Unit) {
  AppState.tick
  RoundButton(Ic.Power, stringResource(if (engine.shuttingDown) R.string.phone_force else R.string.phone_power_menu), { close(); openPower(c) }, flat = true)
}

/** 正在使用位置 / 相机 / 传感器：各一条，直接关 */
@Composable
private fun InUse(c: VmConfig, close: () -> Unit) {
  val r = Readings.now
  if (!r.any) return
  val now = rememberNow()
  val big = bigText()  // 字大：「关闭」放到下面，不挤前面那句
  val one = @Composable { icon: ImageVector, what: Reading, off: () -> Unit ->
    val since = what.since()
    val word = stringResource(R.string.phone_use_off)
    val desc = word + ", " + usingText(what)  // 一次有好几条时，念出来要分得清关的是哪一样
    InUseBar(icon, usingText(what), if (since > 0) spanText(now - since) else null, { close(); AppState.go(Route.Privacy(c.id)) }, end = if (big) null else ({ SmallButton(word, off, desc = desc) }))
    if (big) SmallButton(word, off, Modifier.fillMaxWidth(), desc = desc)
  }
  if (r.loc != LocRead.None) one(Ic.Location, Reading(loc = r.loc, locSince = r.locSince)) { engine.setLocation(c, DevHub.OFF, c.lat, c.lng) }
  if (r.camera) one(Ic.Camera, Reading(camera = true, cameraSince = r.cameraSince)) { engine.setCamera(c, CamHub.OFF) }
  if (r.sensors) one(Ic.Sensors, Reading(sensors = true, sensorsSince = r.sensorsSince)) { engine.setSensors(c, false) }
}

// ---------------- 画面里直接用的三个：按键条上记着上次用的是哪个 ----------------

internal enum class ScreenTool(val icon: ImageVector, val label: Int, private val act: () -> Unit) {
  Shot(Ic.ScanCamera, R.string.phone_shot, { screenshot() }),
  Record(Ic.Record, R.string.phone_record, { toggleRecord() }),
  Type(Ic.Keyboard, R.string.phone_type, { typeText() });

  fun use() {
    store.prefs().edit().putString(PREF, name).apply()
    act()
  }

  companion object {
    private const val PREF = "lastTool"
    /** 还没用过是 null */
    fun last(): ScreenTool? = store.prefs().getString(PREF, null).let { n -> entries.firstOrNull { it.name == n } }
  }
}

// ---------------- 常用的十个 ----------------

@Composable
private fun Daily(c: VmConfig, landscape: Boolean, close: () -> Unit) {
  // 虚拟机横着就是「竖屏」；老的渲染器转不了虚拟机，只转手机，看手机的方向
  val turned = if (VmGfx.canRotate()) engine.rotation.landscape() else landscape
  fun tool(icon: ImageVector, text: Int, act: () -> Unit): @Composable (Modifier) -> Unit = { m -> ToolCell(icon, stringResource(text), { close(); act() }, m) }
  ToolGrid(
    if (landscape) 10 else 5,
    listOf(
      tool(ScreenTool.Shot.icon, ScreenTool.Shot.label) { ScreenTool.Shot.use() },
      { m -> RecordTool(m, close) },
      tool(ScreenTool.Type.icon, ScreenTool.Type.label) { ScreenTool.Type.use() },
      tool(Ic.Install, R.string.phone_install) { importApk() },
      tool(Ic.Rotate, if (turned) R.string.phone_port else R.string.phone_land) { rotateVm(c, !turned) },
      tool(Ic.SendOut, R.string.phone_send) { sendFileToVm() },
      tool(Ic.Download, R.string.phone_fetch) { AppState.go(Route.GuestFiles(c.id)) },
      tool(Ic.Window, R.string.phone_pip) { enterPipNow() },
      tool(Ic.History, R.string.phone_snap) { takeSnapshot(c) },
      tool(Ic.Pulse, R.string.phone_check) { AppState.go(Route.SelfCheck(c.id)) },
    ),
  )
}

/** 录屏那一格：录着的时候图标在蓝圆里，字是「停止 01:24」。只有画面、没有声音，开始时的提示里会写 */
@Composable
private fun RecordTool(modifier: Modifier, close: () -> Unit) {
  val on = ScreenRec.state == VmRecorder.RECORDING
  ToolCell(if (on) Ic.StopRecord else Ic.Record, recordLabel(), { close(); ScreenTool.Record.use() }, modifier, on = on)
}

/** 虚拟机的按键：按了面板不收 */
@Composable
private fun Keys() {
  // 静音只管手机放不放出来，立刻生效；这次开机没有声卡就不放这一格
  var muted by remember { mutableStateOf(VmSound.muted()) }
  val keys = ArrayList<@Composable (Modifier) -> Unit>()
  keys += { m -> KeyCell(Ic.Power, stringResource(R.string.phone_key_power), { VmScreen.pressKey(VmScreen.KEY_POWER) }, m) }
  keys += { m -> KeyCell(Ic.VolumeDown, stringResource(R.string.phone_key_vol_down), { VmScreen.pressKey(VmScreen.KEY_VOLUMEDOWN) }, m) }
  keys += { m -> KeyCell(Ic.VolumeUp, stringResource(R.string.phone_key_vol_up), { VmScreen.pressKey(VmScreen.KEY_VOLUMEUP) }, m) }
  if (VmSound.live()) keys += { m ->
    KeyCell(Ic.Mute, stringResource(if (muted) R.string.phone_key_unmute else R.string.phone_key_mute), {
      muted = !muted
      VmSound.setMuted(muted)
    }, m, muted)
  }
  ToolGrid(if (bigText() && keys.size == 4) 4 else keys.size, keys)
}

@Composable
private fun KeyCell(icon: ImageVector, text: String, onClick: () -> Unit, modifier: Modifier, on: Boolean = false) {
  val p = LocalPal.current
  Column(
    modifier.heightIn(min = 56.dp).tap(onClick, ring = 18.dp).clip(RoundedCornerShape(24.dp)).background(if (on) p.thumb else Color.Transparent).semantics { if (on) selected = true }.padding(horizontal = 2.dp, vertical = 6.dp),
    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
  ) {
    AppIcon(icon, null, p.ink, 21.dp)
    Txt(text, Ty.Tiny, p.ink, align = TextAlign.Center)
  }
}

// ---------------- 刷新率、剪贴板 ----------------

/** 刷新率：当场选，马上换。换不了的系统只剩 60 Hz，写明为什么 */
@Composable
private fun RefreshPart(c: VmConfig) {
  val tick = AppState.tick
  val set = c.refresh
  val v = remember(c.id, set, tick) { engine.refreshView(c) }
  val fixed = v.how == RefreshRate.OLD || v.how == RefreshRate.GUEST || v.how == RefreshRate.FIXED
  val hz = if (fixed) listOf(0, RefreshRate.BASE) else listOf(0) + v.choices.toList() + (if (set != 0 && set !in v.choices) listOf(set) else emptyList())
  val name = stringResource(R.string.phone_hz)
  val auto = stringResource(R.string.phone_hz_auto)
  Column(Modifier.padding(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
      Txt(name, Ty.Row, modifier = Modifier.weight(1f))
      if (!fixed) Txt(stringResource(if (v.how == RefreshRate.REBOOT) R.string.base_after_restart else R.string.phone_hz_now), Ty.Sub, LocalPal.current.grey)
    }
    Seg(hz.map { if (it == 0) auto else "$it" }, if (fixed) 1 else hz.indexOf(set), { i ->
      engine.setRefresh(c, hz[i])
      AppState.refresh()
    }, enabled = !fixed, label = name)
    refreshNote(v)?.let { Txt(it, Ty.Sub, LocalPal.current.grey, Modifier.padding(horizontal = 4.dp)) }
  }
}

/** 选的和实际的对不上、换不了：下面写一句。平常不写 */
@Composable
private fun refreshNote(v: RefreshRate.View): String? = when {
  v.how == RefreshRate.OLD -> stringResource(R.string.phone_hz_old)
  v.how == RefreshRate.GUEST -> stringResource(if (v.needFast) R.string.phone_hz_safe else R.string.phone_hz_guest)
  v.how == RefreshRate.FIXED -> stringResource(R.string.phone_hz_fixed)
  v.problem != null -> stringResource(R.string.phone_hz_bad)
  v.off() -> stringResource(R.string.phone_hz_seen, if (Math.abs(v.seen - v.guest) > 1) v.seen else v.paint)
  v.visible && v.granted > 0 && v.want > RefreshRate.round(v.granted) -> stringResource(R.string.phone_hz_given, RefreshRate.round(v.granted))
  else -> null
}

/** 共享剪贴板：当场的开关。助手没起来时写出来、能重试 */
@Composable
private fun ClipPart(c: VmConfig) {
  AppState.tick
  CompositionLocalProvider(LocalRowInset provides 16.dp) {
    SwitchRow(stringResource(R.string.phone_clip), c.clipSync, {
      engine.setClipSync(c, it)
      AppState.refresh()
    })
    if (c.clipSync && engine.booted() && engine.clip.state == GuestClip.FAILED) GlassRow(
      stringResource(R.string.phone_clip_bad), end = { SmallButton(stringResource(R.string.phone_clip_retry), { engine.clip.start() }) },
    )
  }
}

/** 流畅度测试：「开发与测试 → 图形」里打开了才显示。在测的时候写着进度（引擎的 smoothLabel）；点了先写明要多久 */
@Composable
private fun SmoothPart(close: () -> Unit) {
  if (!remember { store.prefs().getBoolean("smoothBtn", false) }) return
  AppState.tick
  val busy = engine.smoothLabel
  GlassGroup {
    GlassRow(stringResource(R.string.phone_smooth), value = if (busy == null) stringResource(R.string.phone_smooth_time) else jobText(busy), onClick = {
      close()
      if (busy != null) engine.measureSmoothness()  // 已经在测：引擎会提示「正在测」
      else AppState.confirm(Words.get(R.string.phone_smooth), Words.get(R.string.phone_smooth_sub), Words.get(R.string.phone_smooth_go)) { engine.measureSmoothness() }
    })
  }
}
