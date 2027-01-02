package com.xycs.vmbench

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

// 设置（底部导航的一页，样稿 GSet）和更多设置（GMore）。搜索的表在 SettingsSearch.kt：加了新的一行，去那张表里写上，这里写 Modifier.flash。
// 开关都存在 prefs 里；存储总量、子进程限制在后台读。

@Composable
fun AppSettingsScreen() {
  var q by rememberSaveable { mutableStateOf("") }
  val state = rememberLazyListState()
  KeepPlace(state)
  val finding = q.isNotBlank()
  fun type(s: String) {
    if (s.isBlank() != q.isBlank()) state.requestScrollToItem(0)
    q = s
  }
  PageBack(finding) { type("") }
  TabPage(stringResource(R.string.setting_title), listState = state) {
    item("find") { SearchField(q, ::type) }
    if (finding) {
      item("found") {
        SearchResults(q) { h ->
          if (h.route == Route.AppSettings) type("")  // 就在这一页：先把结果收起来，那一行才在
          if (h.at.isEmpty()) AppState.go(h.route) else AppState.jump(h.route, h.at)
        }
      }
      return@TabPage
    }
    item("look") { Look(Modifier.flash("look/look")) }
    item("lang") { GlassGroup { GlassRow(stringResource(R.string.base_lang), value = langNow(), tile = Tile(Ic.Globe, TileColor.Teal), onClick = { AppState.go(Route.Language) }) } }
    item("run") { Column(Modifier.flash(RUN_AT)) { LiveTick { RunModeCards(engine.active()) } } }
    item("on") { WhileOn() }
    item("rest") { LiveTick { Rest() } }
  }
}

// ---------------- 外观 ----------------

/** 0 跟随系统 / 1 浅色 / 2 深色：AppState 里改完立刻换主题，并存进 prefs */
@Composable
private fun Look(modifier: Modifier) {
  GlassCard(modifier) {
    Seg(
      listOf(stringResource(R.string.setting_theme_auto), stringResource(R.string.setting_theme_light), stringResource(R.string.setting_theme_dark)), AppState.theme, { AppState.setTheme(it) },
      label = stringResource(R.string.setting_theme_label),
    )
    val name = @Composable { m: Modifier -> Txt(stringResource(R.string.setting_accent), Ty.Row, modifier = m) }
    if (bigText()) Column(Modifier.padding(top = 10.dp)) {
      name(Modifier.padding(start = 4.dp))
      Swatches(Modifier.offset(x = (-5).dp))
    } else Row(Modifier.padding(top = 10.dp, start = 4.dp).fillMaxWidth().heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
      name(Modifier.weight(1f))
      Swatches(Modifier.offset(x = 5.dp))
    }
    val follow = remember { mutableStateOf(LauncherIcon.follows(store.prefs())) }
    SwitchRow(stringResource(R.string.setting_icon_follow), follow.value, {
      follow.value = it
      store.prefs().edit().putBoolean(LauncherIcon.PREF, it).apply()  // 离开 App 以后才换
    }, Modifier.padding(start = 4.dp))
  }
}

@Composable
private fun Swatches(modifier: Modifier = Modifier) {
  FlowRow(modifier.selectableGroup()) {
    for (i in ACCENT_ORDER) ACCENTS[i].let { a -> Swatch(Color(a.swatch), stringResource(a.name), i == AccentState.index) { AccentState.set(i) } }
  }
}

/** 主题色色块：点了立刻换；选中的外面一圈同色的环 */
@Composable
private fun Swatch(color: Color, name: String, selected: Boolean, onClick: () -> Unit) {
  val src = remember { MutableInteractionSource() }
  Box(
    Modifier.size(44.dp).feel(src, ring = 22.dp).selectable(selected, src, null, true, Role.RadioButton, onClick).semantics { contentDescription = name },
    contentAlignment = Alignment.Center,
  ) {
    Box(Modifier.size(34.dp).then(if (selected) Modifier.border(2.dp, color, CircleShape) else Modifier), contentAlignment = Alignment.Center) { Box(Modifier.size(24.dp).clip(CircleShape).background(color)) }
  }
}

// ---------------- 虚拟机开着时 ----------------

@Composable
private fun WhileOn() {
  GlassGroup {
    PrefSwitch("on", "fgService", true, R.string.setting_keep, R.string.setting_keep_sub, Tile(Ic.Cards, TileColor.Green)) {
      if (it) AppState.host.requestNotifications()
      VmService.update(store.ctx)
    }
    ChildLimitRow()
    PrefSwitch("on", "keepOn", true, R.string.setting_awake, null, Tile(Ic.Sun, TileColor.Purple))
    PrefSwitch("on", "notifyBoot", true, R.string.setting_notify, null, Tile(Ic.Bell, TileColor.Pink)) {
      if (it) AppState.host.requestNotifications()
    }
    GlassRow(stringResource(R.string.setting_more), value = stringResource(R.string.setting_more_value), tile = Tile(Ic.TabSetting, TileColor.Grey), onClick = { AppState.go(Route.MoreSettings) })
  }
}

/** 停用子进程限制：在手机的开发者选项里做，这里只看得到做了没有。从那边回来会跟着变；读不到就不写 */
@Composable
private fun ChildLimitRow() {
  val off = rememberOff<Boolean?>(null, AppState.tick) { phantomLimitOff() }
  val say = when (off) {
    true -> stringResource(R.string.setting_limit_done)
    false -> stringResource(R.string.setting_limit_not)
    null -> null
  }
  GlassRow(
    stringResource(R.string.setting_limit), Modifier.flash("on/limit"), sub = stringResource(R.string.setting_limit_sub), value = say, tile = Tile(Ic.ShieldCheck, TileColor.Teal),
    onClick = { AppState.host.openDevSettings() },
  )
}

/** 一行存在 prefs 里的开关；onSet 在存好以后调。item 是它所在那一项的 key，搜索跳过来时闪它 */
@Composable
private fun PrefSwitch(item: String, key: String, def: Boolean, title: Int, sub: Int?, tile: Tile, onSet: (Boolean) -> Unit = {}) {
  val on = remember { mutableStateOf(store.prefs().getBoolean(key, def)) }
  SwitchRow(stringResource(title), on.value, {
    on.value = it
    store.prefs().edit().putBoolean(key, it).apply()
    onSet(it)
  }, Modifier.flash("$item/$key"), sub = sub?.let { stringResource(it) }, tile = tile)
}

// ---------------- 存储、开发者选项、关于 ----------------

@Composable
private fun Rest() {
  AppState.tick
  // 总量要走一遍文件；下载、开关机前后才变
  val used = rememberOff<String?>(null, engine.downloading, engine.importingSys, engine.running()) { VmStore.sizeText(storageTotal()) }
  val version = rememberOff<String?>(null) { versionText() }
  val changed = devChanged().size
  GlassGroup {
    GlassRow(stringResource(R.string.setting_storage), value = used, tile = Tile(Ic.Database, TileColor.Blue), onClick = { AppState.go(Route.Storage) })
    GlassRow(
      stringResource(R.string.setting_dev), value = if (changed > 0) changedText(changed) else null, tile = Tile(Ic.Code, TileColor.Indigo), onClick = { AppState.go(Route.Developer) },
    )
    GlassRow(stringResource(R.string.setting_about), value = version, tile = Tile(Ic.Info, TileColor.Grey), onClick = { AppState.go(Route.About) })
  }
}

/** 已修改 3 项 */
internal fun changedText(n: Int) = Words.count(R.plurals.setting_dev_changed, n, n)

/** 灵卓占的总空间：每台的目录 + 系统镜像 + 导入的系统 + 缓存（算法同存储页，渲染器自己的 gfx 缓存不算） */
private fun storageTotal(): Long {
  var s = 0L
  for (c in store.list()) s += VmStore.usedBytes(c.dir)
  s += store.image.usedBytes()
  for (g in store.gsis()) s += VmStore.usedBytes(g.dir)
  s += GsiDownloads.usedBytes(store)
  s += VmStore.usedBytes(engine.shareDir())
  store.ctx.cacheDir.listFiles()?.filter { !it.name.contains("gfx") }?.forEach { s += VmStore.usedBytes(it) }
  return s
}

// ---------------- 更多设置 ----------------

@Composable
fun MoreSettingsScreen() {
  SubPage(stringResource(R.string.setting_more), stringResource(R.string.setting_more_sub)) {
    item("list") {
      Column(verticalArrangement = Arrangement.spacedBy(Dim.Gap)) {
        GlassGroup {
          PrefSwitch("list", "sound", true, R.string.setting_sound, R.string.base_after_restart, Tile(Ic.Speaker, TileColor.Blue))
          PrefSwitch("list", "volKeys", true, R.string.setting_vol, R.string.setting_vol_sub, Tile(Ic.Phone, TileColor.Purple))
        }
        GroupLabel(stringResource(R.string.setting_sync))
        GlassGroup {
          PrefSwitch("list", GuestDefaults.PREF_LOCALE, true, R.string.setting_locale, R.string.base_after_restart, Tile(Ic.Globe, TileColor.Teal))
          PrefSwitch("list", GuestDefaults.PREF_BATTERY, true, R.string.setting_battery, R.string.setting_battery_sub, Tile(Ic.Battery, TileColor.Green)) { engine.phone.batterySwitched() }
        }
      }
    }
    // 内存与性能：从 DevTable.kt 那张表来
    for (s in DEV.filter { it.part == null }) {
      item(s.key + "-t") { GroupLabel(s.title()!!) }
      item(s.key) { DevRows(s) }
    }
  }
}
