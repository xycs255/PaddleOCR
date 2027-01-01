package com.xycs.vmbench

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

// 设置（底部导航的一页）：搜索、外观、虚拟手机开着时、运行方式、存储、开发与测试、帮助和关于。声音、音量键、语言、电量、省内存在「更多」里。
// 搜索的表在 SettingsSearch.kt。加了新的一行，去那张表里写上它，这里写 Modifier.flash。
// 开关都存在 prefs 里；存储总量、子进程限制在后台读。

@Composable
fun AppSettingsScreen() {
  var q by rememberSaveable { mutableStateOf("") }
  val jumps = rememberJumpList()  // 只借它的滚动位置：开始搜、清空时回到最上面
  val finding = q.isNotBlank()
  fun type(s: String) {
    if (s.isBlank() != q.isBlank()) jumps.state.requestScrollToItem(0)
    q = s
  }
  PageBack(finding) { type("") }
  AppPage(
    header = {
      Column {
        TopHeader("设置")
        SearchField(q, ::type)
      }
    },
    reserveNav = true, jumps = jumps,
  ) {
    if (finding) {
      item("found") {
        SearchResults(q) { h ->
          if (h.route == Route.AppSettings) type("")  // 就在这一页：先把结果收起来，那一行才在
          if (h.at.isEmpty()) AppState.go(h.route) else AppState.jump(h.route, h.at)
        }
      }
      return@AppPage
    }
    item("look") {
      Column(Modifier.flash("look/look")) {
        SectionTitle("外观", top = 0.dp)
        Appearance()
      }
    }
    item("on") {
      Column {
        SectionLabel("虚拟手机开着时")
        WhileOn()
      }
    }
    item("run") {
      Column(Modifier.flash(RUN_AT)) {
        SectionLabel("运行方式", hint = "所有虚拟手机共用")
        LiveTick { RunModeCards(engine.active()) }
        FootNote("下次开机生效。")
      }
    }
    item("rest") { LiveTick { Rest() } }
  }
}

// ---------------- 外观 ----------------

@Composable
private fun Appearance() {
  Column(Modifier.padding(horizontal = Dim.Edge)) {
    // 0 跟随手机 / 1 浅色 / 2 深色：AppState 里改完立刻换主题，并存进 prefs
    SegTabs(listOf("跟随手机", "浅色", "深色"), AppState.theme, { AppState.setTheme(it) }, modifier = Modifier.padding(top = 4.dp, bottom = 4.dp))
  }
  ListGroup {
    if (bigText()) {
      ListRow("主题色", icon = Ic.Theme, divider = false)
      Swatches(Modifier.padding(start = Dim.IconRow + 8.dp))
    } else ListRow("主题色", icon = Ic.Theme, divider = false, trailing = { Swatches(Modifier.offset(x = 6.dp)) })
    ListRow(stringResource(R.string.base_lang), value = langNow(), icon = Ic.Globe, chevron = true, divider = false, onClick = { AppState.go(Route.Language) })
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Swatches(modifier: Modifier = Modifier) {
  FlowRow(modifier.selectableGroup()) {
    for (i in ACCENT_ORDER) ACCENTS[i].let { a -> Swatch(Color(a.swatch), stringResource(a.name), i == AccentState.index) { AccentState.set(i) } }
  }
}

/** 主题色色块：点了立刻换；选中的外面一圈环 */
@Composable
private fun Swatch(color: Color, name: String, selected: Boolean, onClick: () -> Unit) {
  val src = remember { MutableInteractionSource() }
  Box(
    Modifier.size(48.dp, 44.dp).feel(src, ring = 22.dp).selectable(selected, src, null, true, Role.RadioButton, onClick).semantics { contentDescription = name },
    contentAlignment = Alignment.Center,
  ) {
    Box(
      Modifier.size(36.dp).then(if (selected) Modifier.border(2.dp, LocalPal.current.ink, CircleShape) else Modifier),
      contentAlignment = Alignment.Center,
    ) { Box(Modifier.size(26.dp).clip(CircleShape).background(color)) }
  }
}

// ---------------- 虚拟手机开着时 ----------------

@Composable
private fun WhileOn() {
  ListGroup {
    PrefToggle("on", "keepOn", true, "屏幕常亮", null, Ic.Sun)
    PrefToggle("on", "fgService", true, "留在后台", "切走以后不容易被关掉", Ic.KeepAlive) {
      if (it) AppState.host.requestNotifications()
      VmService.update(store.ctx)
    }
    ChildLimitRow()
    PrefToggle("on", "notifyBoot", true, "开机好了通知我", null, Ic.Bell) {
      if (it) AppState.host.requestNotifications()
    }
    ListRow("更多", value = "声音、电量、省内存", icon = Ic.Settings, chevron = true, divider = false, onClick = { AppState.go(Route.MoreSettings) })
  }
}

/** 停用子进程限制：在手机的开发者选项里做，这里只看得到做了没有。从那边回来会跟着变 */
@Composable
private fun ChildLimitRow() {
  val off = rememberOff<String?>(null, AppState.tick) { when (phantomLimitOff()) { true -> "已停用"; false -> NOT_OFF; null -> "读不到" } }
  val open = { AppState.host.openDevSettings() }
  val m = Modifier.flash("on/limit")
  if (off == NOT_OFF) ListRow("停用子进程限制", "不然可能在后台被关掉", icon = Ic.ShieldCheck, modifier = m, trailing = { PillButton("去设置", open, kind = PillKind.Outline) })
  else ListRow("停用子进程限制", "不然可能在后台被关掉", value = off, icon = Ic.ShieldCheck, chevron = true, modifier = m, onClick = open)
}

private const val NOT_OFF = "没停用"

/** 一行存在 prefs 里的开关；onSet 在存好以后调。item 是它所在那一项的 key，搜索跳过来时闪它 */
@Composable
private fun PrefToggle(
  item: String, key: String, def: Boolean, title: String, sub: String?, icon: ImageVector, divider: Boolean = true, onSet: (Boolean) -> Unit = {},
) {
  val on = remember { mutableStateOf(store.prefs().getBoolean(key, def)) }
  ToggleRow(title, sub, on.value, {
    on.value = it
    store.prefs().edit().putBoolean(key, it).apply()
    onSet(it)
  }, leading = icon, divider = divider, modifier = Modifier.flash("$item/$key"))
}

// ---------------- 存储、开发与测试、关于 ----------------

@Composable
private fun Rest() {
  AppState.tick
  // 总量要走一遍文件；下载、开关机前后才变
  val used = rememberOff<String?>(null, engine.downloading, engine.importingSys, engine.running()) { "已用 " + VmStore.sizeText(storageTotal()) }
  val changed = devChanged().size
  Column {
    Box(Modifier.padding(horizontal = Dim.Edge).padding(top = 8.dp, bottom = 4.dp).fillMaxWidth().height(1.dp).background(LocalPal.current.line))
    ListGroup {
      ListRow("存储", value = used, icon = Ic.Disk, chevron = true, onClick = { AppState.go(Route.Storage) })
      ListRow("开发与测试", value = if (changed > 0) "改动过 $changed 项" else null, icon = Ic.Code, chevron = true, onClick = { AppState.go(Route.Developer) })
      ListRow("帮助和关于", icon = Ic.Info, chevron = true, divider = false, onClick = { AppState.go(Route.About) })
    }
  }
}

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

// ---------------- 更多 ----------------

@Composable
fun MoreSettingsScreen() {
  AppPage(header = { BackHeader("更多", sub = "虚拟手机开着时，所有虚拟手机共用") }) {
    item("list") {
      ListGroup {
        PrefToggle("list", "sound", true, "声音", "从手机放出来，还不能录音。下次开机生效", Ic.Speaker)
        PrefToggle("list", "volKeys", true, "音量键给虚拟手机", "只在它的画面里和开机过程中有效，别的页面照常调手机音量。开机时连按三下音量下是 KernelSU 安全模式", Ic.VolumeUp)
        PrefToggle("list", GuestDefaults.PREF_LOCALE, true, "语言和时区跟随手机", "下次开机生效。在虚拟手机里自己改过的不动", Ic.Globe)
        PrefToggle("list", GuestDefaults.PREF_BATTERY, true, "电量跟随手机", "关掉后虚拟手机当作没有电池", Ic.Bolt, divider = false) { engine.phone.batterySwitched() }
      }
    }
    // 省内存、少卡顿：从 DevTable.kt 那张表来
    for (s in DEV.filter { it.part == null }) item(s.key) {
      Column {
        SectionLabel(s.title!!)
        DevRows(s)
      }
    }
  }
}

// ---------------- 关于 ----------------

@Composable
fun AboutScreen() {
  AppPage(header = { BackHeader("帮助和关于") }) {
    item("list") {
      val version = rememberOff("") { engine.version() }
      val phone = rememberOff("") { engine.deviceLine() }
      Column {
        ListGroup {
          ListRow("使用说明", icon = Ic.Help, chevron = true, onClick = { AppState.go(Route.Help) })
          ListRow("版本", value = version, icon = Ic.Info)
          ListRow("这部手机", phone, icon = Ic.Phone, divider = false)
        }
        SectionLabel("它是什么")
        Txt(
          "灵卓（Numen）：在手机里用用户态 Linux 内核跑一台完整的安卓，画面走 gfxstream，用手机的 GPU 画。内核、KernelSU 补丁和这个 App 都是开源的。",
          Ty.Body, LocalPal.current.grey, Modifier.padding(horizontal = Dim.Edge),
        )
      }
    }
  }
}
