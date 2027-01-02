package com.xycs.vmbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

// 开发者选项（样稿 GDev、GDevSub）：最上面是已修改的，下面分五组，每组一页；「画面」里少用的再放下一页。页面里的行都从 DevTable.kt 那张表生成，加开关只改那里。

// ---------------- 第一页：已修改 + 五组 ----------------

/** 「已修改」里的一行 */
private data class Moved(val key: String, val title: String, val value: String)

@Composable
fun DeveloperScreen() {
  // 只在这几行真的变了才重画，不跟着每一次 tick
  val moved by remember { derivedStateOf { AppState.tick; devChanged().map { Moved(it.key, it.title, it.text()) } } }
  // 恢复以后可以马上撤销
  var undo by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
  val u = undo
  if (u != null) LaunchedEffect(u) {
    delay(UNDO_MS)
    undo = null
  }
  fun back(list: List<DevSetting<*>>) {
    if (list.isEmpty()) return
    val keep = list.map { it.keep() }
    list.forEach { it.reset() }
    undo = (if (list.size > 1) Words.get(R.string.setting_dev_reset_done_all) else Words.get(R.string.setting_dev_reset_done, list[0].title)) to { keep.forEach { it() } }
  }
  SubPage(
    stringResource(R.string.setting_dev), stringResource(R.string.setting_dev_sub),
    float = {
      SlideBar(u != null, u?.first ?: "", undo = stringResource(R.string.base_undo) to {
        u?.second?.invoke()
        undo = null
      })
    },
  ) {
    // 有没有改动过的都是同一项：换成别的 key，列表会停在原来那几行上
    item("moved") {
      if (moved.isEmpty()) NoteText(stringResource(R.string.setting_dev_none)) else Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
          Txt(pluralStringResource(R.plurals.setting_dev_changed, moved.size, moved.size), Ty.Label, LocalPal.current.grey, Modifier.weight(1f))
          TextButton(stringResource(R.string.setting_dev_reset_all), { back(devChanged()) })
        }
        GlassGroup {
          for (m in moved) key(m.key) {
            val name = stringResource(R.string.setting_dev_reset_one, m.title)
            GlassRow(m.title, sub = m.value.takeIf { it.length > SHORT }, value = m.value.takeIf { it.length <= SHORT }, arrow = false, end = { SmallButton(stringResource(R.string.setting_dev_reset), { back(DEV_SETTINGS.filter { it.key == m.key }) }, desc = name) })
          }
        }
      }
    }
    item("parts") {
      GlassGroup { for (p in DevPart.entries) GlassRow(p.title, sub = stringResource(p.about), tile = p.tile, onClick = { AppState.go(Route.DevGroup(p)) }) }
    }
    item("remote") { LiveTick { GlassGroup { RemoteLabEntry() } } }
  }
}

/** 撤销留多久 */
private const val UNDO_MS = 6000L

private val DevPart.tile: Tile get() = when (this) {
  DevPart.Boot -> Tile(Ic.Terminal, TileColor.Indigo)
  DevPart.Accel -> Tile(Ic.Bolt, TileColor.Blue)
  DevPart.Memory -> Tile(Ic.MemoryBars, TileColor.Teal)
  DevPart.Graphics -> Tile(Ic.Phone, TileColor.Purple)
  DevPart.Test -> Tile(Ic.Gauge, TileColor.Green)
}

// ---------------- 一组一页 ----------------

@Composable
fun DevGroupScreen(part: DevPart) {
  val sub = when (part) {
    DevPart.Boot -> R.string.setting_dev_boot_head
    DevPart.Accel -> R.string.setting_dev_accel_head
    DevPart.Memory -> R.string.setting_dev_memory_head
    DevPart.Graphics -> R.string.setting_dev_graphics_head
    DevPart.Test -> null
  }
  // 启动参数是多行输入框：键盘弹出时整页上移，别把输入框和下面的小标签盖住
  SubPage(part.title, sub?.let { stringResource(it) }, who = stringResource(R.string.setting_dev), imeSafe = part == DevPart.Boot) {
    when (part) {
      DevPart.Boot -> item("cur") { KernelCurrent() }
      DevPart.Accel -> item("top") { LiveTick { AccelTop() } }
      else -> {}
    }
    for (s in DEV.filter { it.part == part && it.sub == null }) {
      if (s.key != "accel") s.title()?.let { t -> item(s.key + "-t") { GroupLabel(t) } }
      item(s.key) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Dim.Gap)) {
          if (s.key == "args") KernelArgs(Modifier.flash(s.at(BOOT_ARGS))) else DevRows(s)
          if (s.key == "accel") LiveTick { AccelAll() }
          if (part == DevPart.Memory && s.key == "direct") LiveTick {
            if (engine.boost.level() < MakerBoost.FLOW) NoteText(stringResource(R.string.setting_dev_flow_note, stringResource(R.string.setting_dev_boost)))
          }
          if (s.key == "far") NoteText(stringResource(R.string.setting_dev_far_note))
        }
      }
    }
  }
}

/** 「画面」下面的一页 */
@Composable
fun DevMoreScreen(sub: DevSub) {
  SubPage(sub.title, if (sub == DevSub.Maker) stringResource(R.string.setting_dev_maker_hz_head) else null, who = DevPart.Graphics.title) {
    for (s in DEV.filter { it.sub == sub }) item(s.key) { DevRows(s) }
  }
}

/** 已修改的值不超过这么多字就写在右边，长的（启动参数）写在名字下面 */
private const val SHORT = 8

/** 「更多设置」里的几行带图标块，和那一页别的行一样；开发者选项里的都没有 */
private val TILES = mapOf(MemGive.PREF to Tile(Ic.MemoryBars, TileColor.Indigo), HwVideo.PREF to Tile(Ic.Video, TileColor.Blue), VmEngine.LEAN_PREF to Tile(Ic.Leaf, TileColor.Green), CrashWatch.PREF to Tile(Ic.CircleX, TileColor.Pink))

/** 一段里的行。都放在 LiveTick 里：开关点了、引擎状态变了，整块重画 */
@Composable
internal fun DevRows(s: DevSection) = LiveTick {
  val last = rememberOff<VmConfig?>(null, AppState.tick) { store.list().maxByOrNull { it.lastRun } }
  val c = engine.current ?: last
  val rows = s.rows.filter { it.shown() && !(it is DevGo && it.gone()) }
  GlassGroup { for (e in rows) key(e.key) { DevRow(e, c, Modifier.flash(s.at(e))) } }
}

@Composable
private fun DevRow(e: DevEntry, c: VmConfig?, m: Modifier) {
  val title = stringResource(e.name)
  when (e) {
    is DevToggle -> SwitchRow(title, e.get(), { e.turn(it) }, m, sub = e.sub(), tile = TILES[e.key], enabled = e.enabled())
    is DevPick -> GlassRow(title, m, sub = e.sub(), value = e.text(), onClick = { e.ask() })
    is DevText -> GlassRow(title, m, value = e.text(), onClick = e.ask)
    is DevGo -> {
      val no = e.needVm && c == null
      GlassRow(title, m, sub = if (no) stringResource(R.string.setting_dev_no_vm) else e.sub(c), value = e.value(), enabled = !no && e.enabled(), onClick = { e.run(c) })
    }
  }
}

// ---------------- 加速 ----------------

/** 上次被自动关掉的、现在为什么不生效 */
@Composable
private fun AccelTop() {
  val e = engine
  val note = e.guardNote()
  val typed = RunMode.policy(e.extraArgs().split(" "))
  val idle = RunMode.finalPolicy(if (e.runMode() == 1) RunMode.COHOST_ARGS else emptyList(), e.extraArgs().split(" ")) != "all"
  Column(verticalArrangement = Arrangement.spacedBy(Dim.Gap)) {
    if (note != null) NoteCard(stringResource(R.string.setting_dev_guard), stringResource(R.string.setting_dev_guard_sub, whenText(note.time)), stringResource(R.string.base_got_it)) {
      e.clearGuardNote()
      AppState.refresh()
    }
    if (idle && typed != null) WarnCard(stringResource(R.string.setting_dev_typed, typed), stringResource(R.string.setting_dev_no_effect))
    else if (idle) NoteCard(stringResource(R.string.setting_dev_in_safe), stringResource(R.string.setting_dev_no_effect), stringResource(R.string.setting_dev_change)) { AppState.jump(Route.AppSettings, RUN_AT) }
    NoteText(stringResource(R.string.setting_dev_accel_note))
  }
}

@Composable
private fun AccelAll() {
  val all = RunMode.ACCEL.map { it.pref }
  val on = RunMode.ACCEL.count { store.prefs().getBoolean(it.pref, false) }
  fun set(v: Boolean) {
    engine.setAccel(v, all)
    AppState.refresh()
  }
  Two(bigText(), { GlassButton(stringResource(R.string.setting_dev_accel_all), { set(true) }, it, enabled = on < all.size) }, { GlassButton(stringResource(R.string.setting_dev_accel_none), { set(false) }, it, enabled = on > 0) })
}

// ---------------- 测试前先问一句 ----------------

private fun askStart(title: Int, body: Int, more: Int? = null, run: () -> Unit) =
  AppState.confirm(Words.get(title), Words.get(body) + if (more == null) "" else "\n" + Words.get(more), Words.get(R.string.setting_dev_start)) { run() }

/** 快速、安全各测一遍 */
internal fun confirmCompare() = askStart(R.string.setting_dev_cmp_ask, R.string.setting_dev_cmp_body) { engine.perfBoth() }

internal fun confirmGpuG0() = askStart(R.string.setting_dev_g0_ask, R.string.setting_dev_g0_body) { engine.gpuProbeRun() }

/** 会弹全屏画面；开了内存斜坡要再说一句 */
internal fun confirmGpuG0b() = askStart(R.string.setting_dev_g0b_ask, R.string.setting_dev_g0b_body, if (engine.gpuRamp) R.string.setting_dev_g0b_ramp else null) { engine.gpuProbeRun(true) }

/** 会让独立的测试进程崩几次、占显存、发热 */
internal fun confirmGpuG0c() = askStart(R.string.setting_dev_g0c_ask, R.string.setting_dev_g0c_body) { engine.gpuProbeRunC() }

/** 和 G0C 第 5 项同一份代码 */
internal fun confirmGpuQti() = askStart(R.string.setting_dev_qti_ask, R.string.setting_dev_qti_body) { engine.gpuProbeRunCQti() }
