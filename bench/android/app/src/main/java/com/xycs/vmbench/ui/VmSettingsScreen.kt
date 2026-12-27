package com.xycs.vmbench

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

// 这台的「设置」：名字和系统、硬件、Root 和日志这些去处、开机和连接、数据（导出、复制、恢复出厂、删除）。
// 开着时只能改名字、刷新率和开关，硬件和系统先关机再改。c 的字段是普通变量，改完用 rev 通知界面重画。

private const val OFF_FIRST = "先关机"

@Composable
fun VmSettingsScreen(c: VmConfig) {
  // 开着没有：只在它变了才重画读它的地方（不在页面根上直接读 tick）
  val running by remember(c.id) { derivedStateOf { AppState.tick; engine.isRunning(c) } }
  val rev = remember { mutableIntStateOf(0) }
  AppPage(header = { BackHeader("设置", who = run { rev.intValue; c.name }) }) {
    item("lock") {
      if (running) Txt(
        "开着时硬件和系统不能改，先关机。", Ty.Body, LocalPal.current.grey,
        Modifier.padding(horizontal = Dim.Edge).padding(top = 4.dp).semantics { liveRegion = LiveRegionMode.Polite },
      )
    }
    item("basic") { BasicRows(c, running, rev) }
    item("hw") {
      rev.intValue
      val on = !running
      Column {
        CpuPart(c.cpus, on) { v -> if (c.cpus != v) saveCfg(c, rev) { c.cpus = v } }
        MemPart(c.memMb, c.system, on) { v -> if (c.memMb != v) saveCfg(c, rev) { c.memMb = v; engine.memHintClear(c) } }
        ScreenParts(
          c.res, c.dpi, on,
          // 手动 DPI 是按 720 宽设计的：在「固定预设」和「跟随手机」之间切换时改回自动，免得宽度变了密度还停在旧值
          onRes = { v -> if (c.res != v) saveCfg(c, rev) { if (VmStore.isFollow(c.res) != VmStore.isFollow(v)) c.dpi = 0; c.res = v } },
          onDpi = { v -> if (c.dpi != v) saveCfg(c, rev) { c.dpi = v } },
        )
      }
    }
    item("in") { InsideRows(c, running) }
    item("boot") { BootRows(c, running, rev) }
    item("wifi") { WifiSection(c, rev.intValue.let { c.net }) }
    item("data") { DataRows(c, running) }
  }
}

@Composable
private fun BasicRows(c: VmConfig, running: Boolean, rev: MutableIntState) {
  // 换系统、删系统要读目录
  val (name, gone) = rememberOff("" to false, c.id, rev.intValue, AppState.tick) { store.systemName(c) to (c.isGsi() && store.gsiOf(c) == null) }
  val called = c.name
  ListGroup {
    ListRow("名字", value = called, icon = Ic.Pen, chevron = true, onClick = { renameVm(c) { rev.intValue++; AppState.refresh() } })
    ListRow(
      "系统", if (gone) "它用的导入系统已经删了。重新导入同一个能接着用；换别的要清空应用和文件" else null,
      value = if (running) OFF_FIRST else name, icon = Ic.Layers, chevron = true, enabled = !running,
      onClick = { chooseSystem(c) { rev.intValue++; AppState.refresh() } },
    )
    ListRow("手机信息", value = Identity.title(c.ident), icon = Ic.Phone, chevron = true, divider = false, onClick = { AppState.go(Route.DeviceInfo(c.id)) })
  }
}

/** Root、运行方式、日志、自检 */
@Composable
private fun InsideRows(c: VmConfig, running: Boolean) {
  AppState.tick
  val live = running && engine.booted()
  val key by remember(c.id) { derivedStateOf { AppState.tick; ksuKey(c) } }
  val st = rememberOff("", c.id, key) { ksuState(c) }
  val run = rememberOff("", c.id, AppState.tick) { engineSub(c) }
  val errs = errorBadge(c)
  Column {
    SectionTitle("Root 和日志")
    ListGroup {
      ListRow("Root", value = st, icon = Ic.Key, chevron = true, onClick = { AppState.go(Route.Ksu(c.id)) })
      ListRow("引擎与性能", run, icon = Ic.Bolt, chevron = true, onClick = { AppState.go(Route.Engine(c.id)) })
      ListRow("日志", value = if (errs > 0) "$errs 处出错" else null, icon = Ic.Terminal, chevron = true, onClick = { AppState.go(Route.Log(c.id)) })
      ListRow("自检", value = if (live) null else "开机后可用", icon = Ic.Pulse, chevron = true, divider = false, onClick = { AppState.go(Route.SelfCheck(c.id)) })
    }
  }
}

@Composable
private fun BootRows(c: VmConfig, running: Boolean, rev: MutableIntState) {
  rev.intValue
  AppState.tick
  // 都在 ListGroup 外面读好：写在它里面的话，它的参数没变就整块跳过，开关停在旧样子
  val (boot, enter, net) = Triple(c.autoBoot, c.autoEnter, c.net)
  val adb = c.adbForward
  Column {
    SectionTitle("开机和连接")
    ListGroup {
      ToggleRow("打开 App 时自动开机", "只能有一台这样设", boot, {
        store.setAutoBoot(c, it)
        rev.intValue++
      }, leading = Ic.Power)
      ToggleRow("开好后进入画面", null, enter, { saveCfg(c, rev) { c.autoEnter = it } }, leading = Ic.Screen)
      RefreshRow(c) { rev.intValue++ }
      ToggleRow("上网", if (running) "通过你的手机上网。改了下次开机生效" else "通过你的手机上网", net, { saveCfg(c, rev) { c.net = it } }, leading = Ic.Globe)
      SelinuxRow(c) { rev.intValue++ }
      AdbForwardRows(net, adb) { saveCfg(c, rev) { c.adbForward = it } }
    }
  }
}

/** SELinux：严格 / 宽容，下次开机生效。小字写上次没开成的原因、实际和选的不一样 */
@Composable
private fun SelinuxRow(c: VmConfig, onDone: () -> Unit) {
  AppState.tick
  val text = rememberOff("", c.id, c.selinux, AppState.tick) { engine.selinuxStatus(c) ?: "" }
  ListRow(
    "SELinux", text.ifEmpty { "下次开机生效" }, value = SelinuxMode.title(c.selinux == SelinuxMode.STRICT), icon = Ic.ShieldCheck, chevron = true,
    onClick = { chooseSelinux(c, onDone) },
  )
}

internal fun chooseSelinux(c: VmConfig, onDone: () -> Unit) {
  val modes = listOf(SelinuxMode.PERMISSIVE, SelinuxMode.STRICT)
  AppState.dialog = DialogSpec("SELinux", SelinuxMode.ABOUT, "取消", cancel = null, items = listOf("宽容（默认）", "严格（还没在手机上试过）"),
    selected = modes.indexOf(c.selinux), onPick = { i ->
      engine.setSelinux(c, modes[i])  // 已经是严格又点一次：再试一次
      onDone()
    })
}

@Composable
private fun DataRows(c: VmConfig, running: Boolean) {
  // 删除能释放多少：稀疏的磁盘文件要逐个 stat，在后台数
  val freed = rememberOff<Long?>(null, c.id, running, snapRev) { if (running) null else VmStore.usedBytes(c.dir) }
  Column {
    SectionTitle("数据")
    JobCard(Modifier.padding(bottom = 8.dp))
    ListGroup {
      ListRow(
        "导出备份", "存成你手机上的一个文件，换手机、重装 App 以后能再导入。里面有这台的序列号，没有加密，请放好", value = if (running) OFF_FIRST else null, icon = Ic.Upload,
        chevron = true, enabled = !running, onClick = { exportBackup(c) },
      )
      ListRow("复制一台", value = if (running) OFF_FIRST else null, icon = Ic.Copy, chevron = true, enabled = !running, onClick = { cloneVmFlow(c) })
      ListRow(
        "恢复出厂", value = if (running) OFF_FIRST else "清空应用和文件", icon = Ic.Refresh, chevron = true, danger = true, enabled = !running,
        onClick = { factoryResetConfirm(c) },
      )
      ListRow(
        "删除这台", value = if (running) OFF_FIRST else freed?.let { "能腾出 " + VmStore.sizeText(it) } ?: "正在算…", icon = Ic.Trash, chevron = true, danger = true,
        enabled = !running, divider = false, onClick = { deleteVmConfirm(c) },
      )
    }
  }
}

/** 改一项配置并存盘；rev 加一让界面重画 */
private fun saveCfg(c: VmConfig, rev: MutableIntState, f: () -> Unit) {
  f()
  c.save()
  rev.intValue++
}

/** 屏幕刷新率：开着也能改，马上生效。自己读 tick：手机实际给多少、虚拟机现在多少会变 */
@Composable
private fun RefreshRow(c: VmConfig, onDone: () -> Unit) {
  AppState.tick
  val text = rememberOff("", c.id, c.refresh, AppState.tick) { RefreshRate.text(engine.refreshView(c)) }
  ListRow(
    "屏幕刷新率", text.ifEmpty { null }, value = if (c.refresh == 0) "自动" else "${c.refresh} Hz", icon = Ic.RefreshRate, chevron = true,
    onClick = { chooseRefresh(c, onDone) },
  )
}

/** 选刷新率（设置页、画面工具里都用它）：自动 + 手机这个分辨率下支持的 */
internal fun chooseRefresh(c: VmConfig, onDone: () -> Unit) {
  val v = engine.refreshView(c)
  val hz = listOf(0) + v.choices.toList() + (if (c.refresh != 0 && c.refresh !in v.choices) listOf(c.refresh) else emptyList())
  val names = hz.map { RefreshRate.name(it) + if (it != 0 && it !in v.choices) "（手机现在不支持，用 ${v.want} Hz）" else "" }
  AppState.dialog = DialogSpec("屏幕刷新率", RefreshRate.text(v), "取消", cancel = null, items = names, selected = hz.indexOf(c.refresh), onPick = { i ->
    if (hz[i] != c.refresh) engine.setRefresh(c, hz[i])
    onDone()
  })
}

/** 「引擎与性能」的说明：现在选的运行方式 · 图形（· 下次开机生效） */
private fun engineSub(c: VmConfig): String {
  val mode = if (engine.runMode() == 1) "快速模式" else "安全模式"
  val gpu = c.gpuPass() && engine.gpuBlockedWhy(c) == null
  val stale = engine.runModeStale() || engine.isRunning(c) && gpu != engine.gpuPassNow(c)
  return mode + (if (gpu) " · GPU 直通" else if (c.gpuPass()) " · 兼容图形（GPU 直通没用上）" else " · 兼容图形") + if (engine.recoverySafe(c)) " · 自动恢复先用安全模式" else if (stale) " · 下次开机生效" else ""
}

/** 换系统：原版 + 导入的系统 + 「导入别的系统…」；开着不让换，换了要清空应用和文件（switchSystemConfirm 里确认） */
internal fun chooseSystem(c: VmConfig, onDone: () -> Unit) {
  if (engine.isRunning(c)) {
    AppState.alert("系统", "现在用的是「${store.systemName(c)}」。换系统要先关机，换的时候会清空应用和文件，快照不删。")
    return
  }
  val gsis = store.gsis()
  val keys = listOf(VmConfig.STOCK) + gsis.map { VmConfig.gsi(it.id()) }
  val names = listOf("Android 14 原版") + gsis.map { it.title() } + (if (engine.importingSys) "正在导入…" else "导入别的系统…")
  val gone = c.isGsi() && store.gsiOf(c) == null
  AppState.dialog = DialogSpec(
    "系统", "换系统会清空应用和文件，快照不删。", "取消", cancel = null, items = names, selected = if (gone) -1 else keys.indexOf(c.system),
    onPick = { i ->
      if (i < keys.size) switchSystemConfirm(c, keys[i], onDone)
      else if (!engine.importingSys) importGsi { switchSystemConfirm(c, VmConfig.gsi(it), onDone) }
    },
  )
}

/** 复制一台：问个名字，然后走新建的「创建」流程（草稿里记着从哪台复制），和新建页里选「复制一台」一样 */
private fun cloneVmFlow(c: VmConfig) {
  if (refuseModify(c)) return
  val full = VmStore.noSpace(c.dir, SnapshotStore.need(c.dir))
  if (full != null) {
    AppState.alert("复制不了", full)
    return
  }
  val def = store.freeName(c.name + " 副本")
  AppState.dialog = DialogSpec(
    "复制一台", "新的一台和「${c.name}」一样：系统、设置、装好的应用和文件都带着，快照不带。编号会换成新的，有的应用可能要重新登录。要一点时间。",
    "复制", input = def, inputHint = "虚拟手机",
    onConfirm = { s ->
      val d = AppState.draft
      d.reset(store)
      d.cloneFrom = c.id
      d.name = s.trim().take(24).ifBlank { def }
      Setup.beginNew()
    },
  )
}
