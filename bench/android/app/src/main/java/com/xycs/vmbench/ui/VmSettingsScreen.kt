package com.xycs.vmbench

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// 这台的「设置」（S13）：名字 / 系统 / 开关、硬件、引擎入口、数据（快照 / 导出 / 复制 / 恢复出厂 / 删除）。
// 开着时只能改名字、刷新率和开关，硬件和系统关机后再改。c 的字段是普通变量，改完用 rev 通知界面重画。

@Composable
fun VmSettingsScreen(c: VmConfig) {
  val p = LocalPal.current
  // 开着没有：只在它变了才重画读它的地方（不在页面根上直接读 tick）
  val running by remember(c.id) { derivedStateOf { AppState.tick; engine.isRunning(c) } }
  val rev = remember { mutableIntStateOf(0) }
  // 删除能释放多少：后台数（稀疏的 /data 要逐个 stat），数完才显示
  val freed by produceState<Long?>(null, c.id, running, snapRev) {
    value = null
    if (!running) value = withContext(Dispatchers.IO) { VmStore.usedBytes(c.dir) }
  }
  AppPage(header = {
    BackHeader(run { rev.intValue; c.name }, trailing = {
      CircleIconButton(Ic.MoreV, "更多操作", { moreMenu(c) { rev.intValue++ } })
    })
  }) {
    item("tabs") { VmTabs(c, VmTab.Settings) }
    // 开着时的锁定提示
    item("lock") {
      if (running) Callout("开着时只能改名字、刷新率和开关；\n硬件和系统关机后再改", Tone.Warn, Ic.Lock, CalloutStyle.Box, modifier = Modifier.padding(top = 10.dp).semantics { liveRegion = LiveRegionMode.Polite })
    }

    item("basic-label") { SectionLabel("基本") }
    item("basic") {
      rev.intValue
      ListGroup {
        ListRow("名字", value = c.name, chevron = true, onClick = { renameVm(c) { rev.intValue++ } })
        ListRow(
          "系统",
          sub = if (c.isGsi() && store.gsiOf(c) == null) "它用的导入系统已经删了。重新导入同一个能接着用；换别的要清空数据" else null,
          value = store.systemName(c),
          trailing = if (running) ({ AppIcon(Ic.Lock, "关机后可换", p.text3, 16.dp) }) else null,
          chevron = !running,
          onClick = { chooseSystem(c) { rev.intValue++ } },
        )
        ToggleRow("打开 App 时自动开机", "同时只能有一台设这个", c.autoBoot, {
          store.setAutoBoot(c, it)
          rev.intValue++
        })
        ToggleRow("开机完成后进入画面", null, c.autoEnter, { saveCfg(c, rev) { c.autoEnter = it } })
        RefreshRow(c) { rev.intValue++ }
        ToggleRow("上网", if (running) "通过手机上网；下次开机生效" else null, c.net, { saveCfg(c, rev) { c.net = it } })
        AdbForwardRows(c) { saveCfg(c, rev) { c.adbForward = it } }
      }
    }

    item("hw-label") { SectionLabel(
        "硬件", hint = if (running) "关机后可改" else null,
        trailing = if (running) ({ Spacer(Modifier.width(4.dp)); AppIcon(Ic.Lock, null, p.text3, 12.dp) }) else null,
      ) }
    item("hw") {
      rev.intValue
      HardwareCard(
        c.cpus, c.memMb, c.res, c.dpi, !running,
        onCpus = { v -> if (c.cpus != v) saveCfg(c, rev) { c.cpus = v } },
        onMem = { v -> if (c.memMb != v) saveCfg(c, rev) { c.memMb = v; engine.memHintClear(c) } },
        // 手动 DPI 是按 720 宽设计的：在「固定预设」和「跟随手机」之间切换时改回自动，免得宽度变了密度还停在旧值
        onRes = { v -> if (c.res != v) saveCfg(c, rev) { if (VmStore.isFollow(c.res) != VmStore.isFollow(v)) c.dpi = 0; c.res = v } },
        onDpi = { v -> if (c.dpi != v) saveCfg(c, rev) { c.dpi = v } },
        lockedHint = false,
      )
    }

    // 引擎与性能入口
    item("engine") { EntryCard(Ic.Bolt, "引擎与性能", Route.Engine(c.id)) { engineSub(c) } }
    item("privacy") { EntryCard(Ic.ShieldCheck, "隐私权限", Route.Privacy(c.id)) { privacySub(c) } }

    item("data-label") { SectionLabel("数据") }
    item("job") { JobCard(Modifier.padding(bottom = 10.dp)) }
    item("data") {
      val snaps by rememberSnapCount(c)
      ListGroup {
        ListRow("快照", value = snapCountText(snaps), chevron = true, onClick = { AppState.go(Route.Snapshots(c.id)) })
        ListRow(
          "导出备份", sub = "存成手机上的一个文件，换手机、重装 App 后能再导入", value = if (running) "关机后可用" else null,
          chevron = !running, enabled = !running, onClick = { exportBackup(c) },
        )
        ListRow(
          "复制一台", value = if (running) "关机后可用" else null, chevron = !running, enabled = !running,
          onClick = { cloneVmFlow(c) },
        )
        ListRow(
          "恢复出厂", value = if (running) "关机后可用" else "清空 /data", danger = true, enabled = !running,
          onClick = { factoryResetConfirm(c) },
        )
        ListRow(
          "删除这台", danger = true, enabled = !running, divider = false,
          trailing = {
            val f = freed
            if (running) T("关机后可用", 13, p.text2, maxLines = 1)
            else if (f == null) T("计算中…", 13, p.text2, maxLines = 1)
            else T("释放 " + VmStore.sizeText(f), 13, p.text2, mono = true, maxLines = 1)
          },
          onClick = { deleteVmConfirm(c) },
        )
      }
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
  val v = engine.refreshView(c)
  ListRow("屏幕刷新率", sub = RefreshRate.text(v), value = if (c.refresh == 0) "自动" else "${c.refresh} Hz", chevron = true, onClick = { chooseRefresh(c, onDone) })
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

/** 去另一页的入口卡 */
@Composable
private fun EntryCard(icon: ImageVector, title: String, to: Route, sub: () -> String) {
  val p = LocalPal.current
  AppCard(
    modifier = Modifier.padding(top = 12.dp), radius = Dim.R24,
    padding = PaddingValues(horizontal = 18.dp, vertical = 16.dp),
    onClick = { AppState.go(to) },
  ) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      IconTile(icon, Tone.Accent, 44.dp, 14.dp)
      Spacer(Modifier.width(14.dp))
      Column(Modifier.weight(1f)) {
        T(title, 15, p.text, FontWeight.SemiBold)
        EntrySub(sub)
      }
      Spacer(Modifier.width(8.dp))
      AppIcon(Ic.Chevron, null, p.text3, 18.dp)
    }
  }
}

/** 入口卡上的那行小字：自己读 tick（运行方式、开机状态、在用什么变了就跟着变） */
@Composable
private fun EntrySub(text: () -> String) {
  val p = LocalPal.current
  AppState.tick
  T(text(), 12, p.text2, lineHeight = 17, modifier = Modifier.padding(top = 2.dp))
}

/** 「引擎与性能」入口的说明：现在选的运行方式 · 图形（· 下次开机生效） */
private fun engineSub(c: VmConfig): String {
  val mode = if (engine.runMode() == 1) "快速模式" else "安全模式"
  val gpu = c.gpuPass() && engine.gpuBlockedWhy(c) == null
  val stale = engine.runModeStale() || engine.isRunning(c) && gpu != engine.gpuPassNow(c)
  return mode + (if (gpu) " · GPU 直通" else if (c.gpuPass()) " · 兼容图形（GPU 直通没用上）" else " · 兼容图形") + if (engine.recoverySafe(c)) " · 自动恢复先用安全模式" else if (stale) " · 下次开机生效" else ""
}

/** 顶栏的「更多操作」 */
private fun moreMenu(c: VmConfig, onDone: () -> Unit) {
  AppState.choose("更多操作", listOf("重命名", "引擎与性能", "删除这台"), -1) { i ->
    when (i) {
      0 -> renameVm(c, onDone)
      1 -> AppState.go(Route.Engine(c.id))
      else -> deleteVmConfirm(c)
    }
  }
}

/** 换系统：原版 + 导入的系统 + 「导入新的 GSI…」；开着不让换，换了要清 /data（switchSystemConfirm 里确认） */
private fun chooseSystem(c: VmConfig, onDone: () -> Unit) {
  if (engine.isRunning(c)) {
    AppState.host.toast("开着时不能换系统，先关机")
    return
  }
  val gsis = store.gsis()
  val keys = listOf(VmConfig.STOCK) + gsis.map { VmConfig.gsi(it.id()) }
  val names = listOf("Android 14 原版") + gsis.map { it.title() } + (if (engine.importingSys) "正在导入……" else "导入新的 GSI…")
  val gone = c.isGsi() && store.gsiOf(c) == null
  AppState.choose("系统", names, if (gone) -1 else keys.indexOf(c.system)) { i ->
    if (i < keys.size) switchSystemConfirm(c, keys[i], onDone)
    else if (!engine.importingSys) importGsi { switchSystemConfirm(c, VmConfig.gsi(it), onDone) }
  }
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
    "复制一台", "新的一台和「${c.name}」一样：系统、设置、装好的 App 和数据都带着（快照不带）；要一点时间。",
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
