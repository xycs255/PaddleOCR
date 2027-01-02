package com.xycs.vmbench

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource

// 虚拟机设置（样稿 GVmSet）：性能、屏幕、网络与启动、系统；不常用的在「备份与重置」和「高级」两页，Wi-Fi 的几项在 WifiRows.kt。
// 硬件、图形、上网开着也能改：先放着，重启才用（VmPending），底下滑出「重启后生效」，能撤销。换系统和数据那几样要先关机。
// 名字这些 c 的字段是普通变量，改完用 AppState.refresh() 通知界面重画。
// 各行的地方（Modifier.flash）和 SettingsSearch.kt 的 VmAt 一样；挪了行，改那边和下面的 [vmPage]。

/** VmAt 里的一项在哪一页 */
internal fun vmPage(id: String, at: String): Route = when (at.substringBefore('/')) {
  "wifi" -> Route.VmWifi(id)
  "data" -> Route.VmBackup(id)
  "more", "gpu", "adb", "apps" -> Route.VmAdvanced(id)
  else -> Route.VmSettings(id)
}

@Composable
private fun Part(label: Int, content: @Composable () -> Unit) = Column(verticalArrangement = Arrangement.spacedBy(Dim.Gap)) {
  GroupLabel(stringResource(label))
  content()
}

@Composable
fun VmSettingsScreen(c: VmConfig) {
  SubPage(stringResource(R.string.phone_settings), who = c.name, float = { PendingBar(c) }) {
    item("perf") { LiveTick { PerfPart(c) } }
    item("screen") { LiveTick { ScreenPart(c) } }
    item("net") { LiveTick { NetPart(c) } }
    item("sys") { LiveTick { SystemPart(c) } }
  }
}

@Composable
private fun PerfPart(c: VmConfig) {
  val n = c.after()
  val tag = rememberWaitTag(c)
  Part(R.string.system_perf) {
    GlassCard(gap = Dim.Pad) {
      MemBlock(n.memMb, n.system, Modifier.flash(VmAt.MEM), tag(VmPending.MEM)) { setNext(c, VmPending.MEM, it) }
      CpuBlock(n.cpus, Modifier.flash(VmAt.CPU), tag(VmPending.CPUS)) { setNext(c, VmPending.CPUS, it) }
      // 只换了驱动的，「重启后生效」写在驱动那一行
      val gpuTag = tag(VmPending.GPU)
      val only = n.gpuPass() && c.gpuPass()
      GpuBlock(c, Modifier.flash(VmAt.GPU), if (only) null else gpuTag)
      if (n.gpuPass()) DriverBlock(c, if (only) gpuTag else null)
    }
    GpuNotes(c)
    if (engine.recoverySafe(c)) NoteCard(recoverySafeText(c))
  }
}

@Composable
private fun ScreenPart(c: VmConfig) {
  val n = c.after()
  val tag = rememberWaitTag(c)
  val v = rememberOff<RefreshRate.View?>(null, c.id, c.refresh, AppState.tick) { engine.refreshView(c) }
  Part(R.string.system_screen) {
    GlassCard {
      // 选了哪个当场就变，别等后台那份
      if (v != null) HzBlock(v.also { it.setting = c.refresh }, Modifier.flash(VmAt.HZ).padding(bottom = Dim.Gap)) { hz ->
        engine.setRefresh(c, hz)
        AppState.refresh()
      }
      GlassRow(stringResource(R.string.system_res), Modifier.flash(VmAt.SIZE), value = resName(n.res), tag = tag(VmPending.RES), onClick = { chooseRes(c) })
      GlassRow(stringResource(R.string.system_dpi), Modifier.flash(VmAt.DPI), value = dpiName(n.dpi), tag = tag(VmPending.DPI), onClick = { chooseDpi(c) })
      SwitchRow(stringResource(R.string.system_vib), c.vibrate, {
        engine.setVibrate(c, it)
        AppState.refresh()
      }, Modifier.flash(VmAt.VIB))
      SwitchRow(stringResource(R.string.system_secure), c.noCapture, {
        engine.setNoCapture(c, it)
        AppState.refresh()
      }, Modifier.flash(VmAt.SECURE), sub = stringResource(R.string.system_secure_sub))
    }
  }
}

@Composable
private fun NetPart(c: VmConfig) {
  val net = c.after().net
  val tag = rememberWaitTag(c)(VmPending.NET)
  // 以太网还是 Wi-Fi、叫什么，要读文件
  val wifi = rememberOff<String?>(null, c.id, c.system, AppState.tick) { store.wifi(c).let { if (it.wanted(store.wifiByDefault(c), store.wifiApi(c))) it.ssid else "" } }
  Part(R.string.system_net_boot) {
    GlassGroup {
      SwitchRow(stringResource(R.string.system_net), net, { setNext(c, VmPending.NET, it) }, Modifier.flash(VmAt.NET), tag = tag)
      GlassRow(
        stringResource(R.string.system_wifi), value = if (!net) stringResource(R.string.base_off) else wifi?.ifEmpty { stringResource(R.string.system_eth) }, enabled = net,
        onClick = { AppState.go(Route.VmWifi(c.id)) },
      )
      SwitchRow(stringResource(R.string.system_auto_boot), c.autoBoot, {
        store.setAutoBoot(c, it)
        AppState.refresh()
      }, Modifier.flash(VmAt.AUTO_BOOT))
      SwitchRow(stringResource(R.string.system_enter), c.autoEnter, {
        c.autoEnter = it
        c.save()
        AppState.refresh()
      }, Modifier.flash(VmAt.ENTER))
    }
  }
}

@Composable
private fun SystemPart(c: VmConfig) {
  val running = engine.isRunning(c)
  // 换系统、删系统要读目录
  val (name, gone) = rememberOff("" to false, c.id, c.system, AppState.tick) { store.systemName(c) to (c.isGsi() && store.gsiOf(c) == null) }
  Part(R.string.system_system) {
    GlassGroup {
      GlassRow(
        stringResource(R.string.system_system), Modifier.flash(VmAt.SYSTEM), sub = if (running) stringResource(R.string.system_off_first) else if (gone) stringResource(R.string.system_gone_sub) else null,
        value = if (name.isEmpty()) null else sysName(name), enabled = !running, onClick = { chooseSystem(c) { AppState.refresh() } },
      )
      GlassRow(stringResource(R.string.system_backup), sub = stringResource(R.string.system_backup_sub), onClick = { AppState.go(Route.VmBackup(c.id)) })
      GlassRow(stringResource(R.string.system_more), sub = stringResource(R.string.system_more_sub), onClick = { AppState.go(Route.VmAdvanced(c.id)) })
    }
  }
}

// ---------------- 备份与重置 ----------------

@Composable
fun VmBackupScreen(c: VmConfig) {
  val running by remember(c.id) { derivedStateOf { AppState.tick; engine.isRunning(c) } }
  val busy by remember { derivedStateOf { AppState.tick; engine.job != null } }
  // 删除能释放多少：稀疏的磁盘文件要逐个 stat，在后台数
  val freed = rememberOff<Long?>(null, c.id, running, snapRev) { if (running) null else VmStore.usedBytes(c.dir) }
  SubPage(stringResource(R.string.system_backup), if (running) stringResource(R.string.system_off_first) else null, who = c.name) {
    if (busy) item("job") { LiveTick { JobCard() } }
    item("data") {
      GlassGroup(Modifier.flash(VmAt.DATA)) {
        GlassRow(stringResource(R.string.system_export), sub = stringResource(R.string.system_export_sub), tile = Tile(Ic.Upload, TileColor.Green), enabled = !running, onClick = { exportBackup(c) })
        GlassRow(stringResource(R.string.system_clone), sub = stringResource(R.string.system_clone_row), tile = Tile(Ic.Copy, TileColor.Blue), enabled = !running, onClick = { cloneVmFlow(c) })
      }
    }
    item("reset") {
      GlassGroup {
        GlassRow(stringResource(R.string.system_reset), sub = stringResource(R.string.system_reset_row), tile = Tile(Ic.Refresh, TileColor.Grey), enabled = !running, onClick = { factoryResetConfirm(c) })
        GlassRow(stringResource(R.string.system_delete_vm), value = freed?.let { VmStore.sizeText(it) }, tile = Tile(Ic.Trash, TileColor.Grey), red = true, enabled = !running, onClick = { deleteVmConfirm(c) })
      }
    }
  }
}

/** 复制一台：问个名字，然后走新建的「创建」流程（草稿里记着从哪台复制），和新建页里选「复制一台」一样 */
private fun cloneVmFlow(c: VmConfig) {
  if (refuseModify(c)) return
  val full = VmStore.noSpace(c.dir, SnapshotStore.need(c.dir))
  if (full != null) {
    AppState.alert(Words.get(R.string.system_clone_cannot), sayWhy(full))
    return
  }
  val def = store.freeName(Words.get(R.string.system_clone_name, c.name))
  AppState.dialog = DialogSpec(
    Words.get(R.string.system_clone), Words.get(R.string.system_clone_sub), Words.get(R.string.system_clone_go), input = def, inputHint = Words.get(R.string.system_name),
    onConfirm = { s ->
      val d = AppState.draft
      d.reset(store)
      d.cloneFrom = c.id
      d.name = s.trim().take(24).ifBlank { def }
      Setup.beginNew()
    },
  )
}

// ---------------- 高级 ----------------

@Composable
fun VmAdvancedScreen(c: VmConfig) {
  val pass by remember(c.id) { derivedStateOf { AppState.tick; c.after().gpuPass() } }
  SubPage(stringResource(R.string.system_more), who = c.name, float = { PendingBar(c) }) {
    item("more") { LiveTick { AdvancedRows(c) } }
    if (pass) item("gpu") { LiveTick { Part(R.string.system_gpu) { GpuMore(c) } } }
    item("adb") { LiveTick { AdbPart(c) } }
    item("apps") { LiveTick { Part(R.string.system_opt) { Column(Modifier.flash(VmAt.APPS)) { AppCompilePart(c) } } } }
  }
}

@Composable
private fun AdvancedRows(c: VmConfig) {
  val fast = engine.runMode() == 1
  val no = engine.guideCannot(c)
  val now = c.after().selinux
  val sel = rememberOff<String?>(null, c.id, now, AppState.tick) { engine.selinuxStatus(c)?.let { selinuxSay(it) } }
  val wait = rememberWaitTag(c)(VmPending.SELINUX)
  GlassGroup {
    GlassRow(stringResource(R.string.system_name), Modifier.flash(VmAt.NAME), value = c.name, onClick = { renameVm(c) { AppState.refresh() } })
    GlassRow(
      stringResource(R.string.system_mode), sub = stringResource(R.string.system_mode_sub), value = stringResource(if (fast) R.string.system_mode_fast else R.string.system_mode_safe), onClick = { AppState.jump(Route.AppSettings, RUN_AT) },
    )
    GlassRow("SELinux", Modifier.flash(VmAt.SELINUX), sub = sel, value = stringResource(selinuxName(now == SelinuxMode.STRICT)), tag = wait, onClick = { chooseSelinux(c) {} })
    GlassRow(stringResource(R.string.system_guide), Modifier.flash(VmAt.GUIDE), value = no?.let { guideWhy(it) }, enabled = no == null, onClick = { askGuide(c) })
  }
}

private fun selinuxName(strict: Boolean) = if (strict) R.string.system_sel_strict else R.string.system_sel_loose

/** 严格没开成、被内核参数改了、实际和选的不一样；别的不用说 */
private fun selinuxSay(s: String): String? = when {
  "内核参数里有" in s && !s.startsWith("注意") -> Words.get(R.string.system_sel_args)
  s.startsWith("注意") -> Words.get(R.string.system_sel_differs)
  s.startsWith("现在开着的是") || s.startsWith("下次开机生效") -> null
  else -> Words.get(R.string.system_sel_failed)
}

internal fun chooseSelinux(c: VmConfig, onDone: () -> Unit) {
  val modes = listOf(SelinuxMode.PERMISSIVE, SelinuxMode.STRICT)
  AppState.dialog = DialogSpec("SELinux", Words.get(R.string.system_sel_sub), Words.get(R.string.base_cancel), cancel = null, items = listOf(Words.get(R.string.system_sel_default), Words.get(R.string.system_sel_strict)),
    selected = modes.indexOf(c.after().selinux), onPick = { i ->
      engine.setSelinux(c, modes[i])  // 已经是严格又点一次：再试一次
      AppState.refresh()
      onDone()
    })
}

private fun guideWhy(s: String): String = when {
  s == "开机后可用" -> Words.get(R.string.system_after_boot)
  "没问全" in s -> Words.get(R.string.system_guide_wait)
  "恢复出厂保护" in s || "原来的账号" in s -> Words.get(R.string.system_guide_lock)
  "不在开机引导里" in s -> Words.get(R.string.system_guide_done)
  "没有找到别的" in s -> Words.get(R.string.system_guide_no_desk)
  "没看到虚拟机屏幕" in s -> Words.get(R.string.system_guide_dark)
  "自己试" in s || "等一下" in s -> Words.get(R.string.system_guide_busy)
  else -> sayWhy(s, R.string.system_guide_busy)
}

/** 跳过开机引导：先问虚拟机，说清楚要做什么，用户点了确定才做；已经跳过的，点了是放回去 */
internal fun askGuide(c: VmConfig) {
  engine.guideAsk(c) { p, error ->
    when {
      p == null -> AppState.alert(Words.get(R.string.system_guide_cannot), guideWhy(error ?: ""))
      p.why != null -> AppState.alert(Words.get(R.string.system_guide_cannot), guideWhy(p.why))
      p.back -> AppState.confirm(Words.get(R.string.system_guide_back_ask), Words.get(R.string.system_guide_back_sub), Words.get(R.string.system_guide_back)) { engine.guideGo(c, p) }
      else -> AppState.confirm(Words.get(R.string.system_guide_ask), Words.get(R.string.system_guide_sub), Words.get(R.string.system_guide_go)) { engine.guideGo(c, p) }
    }
  }
}

@Composable
private fun AdbPart(c: VmConfig) {
  val n = c.after()
  Column(Modifier.flash(VmAt.ADB)) { AdbForwardRows(n.net, n.adbForward, rememberWaitTag(c)(VmPending.ADB)) { setNext(c, VmPending.ADB, it) } }
}

// ---------------- 换系统 ----------------

/** 换系统：原版 + 导入的系统 + 「导入文件」；开着不让换，换了要清空应用和文件（switchSystemConfirm 里确认） */
internal fun chooseSystem(c: VmConfig, onDone: () -> Unit) {
  if (engine.isRunning(c)) {
    AppState.alert(Words.get(R.string.system_change_off), Words.get(R.string.system_change_now, sysName(store.systemName(c))))
    return
  }
  val gsis = store.gsis()
  val keys = listOf(VmConfig.STOCK) + gsis.map { VmConfig.gsi(it.id()) }
  val names = listOf(Words.get(R.string.system_stock)) + gsis.map { sysName(it.title()) } + Words.get(if (engine.importingSys) R.string.system_busy_import else R.string.system_import)
  val gone = c.isGsi() && store.gsiOf(c) == null
  pickOne(R.string.system_change, names, if (gone) -1 else keys.indexOf(c.system), Words.get(R.string.system_change_sub)) { i ->
    if (i < keys.size) switchSystemConfirm(c, keys[i], onDone)
    else if (engine.importingSys && !Importing.busy()) AppState.host.toast(Words.get(R.string.system_busy_import))
    else importFile(SwitchTo(c.id) { switchSystemConfirm(c, VmConfig.gsi(it), onDone) })
  }
}
