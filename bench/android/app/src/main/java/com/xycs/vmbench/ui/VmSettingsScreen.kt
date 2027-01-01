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
import androidx.compose.ui.unit.dp

// 这台的「设置」：屏幕、性能、系统、连接、数据五段，顶上一排点着跳过去。
// 硬件、图形、上网开着也能改：先放着，下次开机才用（VmPending），底下滑出「重启后生效」，能撤销。换系统和数据那几样要先关机。
// 名字这些 c 的字段是普通变量，改完用 rev 通知界面重画；要等重启的走 setNext，它自己会通知。

private const val OFF_FIRST = "先关机"

private val PARTS = listOf("屏幕" to "screen", "性能" to "perf", "系统" to "sys", "连接" to "net", "数据" to "data")

@Composable
fun VmSettingsScreen(c: VmConfig) {
  // 开着没有：只在它变了才重画读它的地方（不在页面根上直接读 tick）
  val running by remember(c.id) { derivedStateOf { AppState.tick; engine.isRunning(c) } }
  val rev = remember { mutableIntStateOf(0) }
  val jumps = rememberJumpList()
  AppPage(
    header = {
      Column {
        BackHeader("设置", who = run { rev.intValue; c.name })
        JumpTabs(PARTS, jumps)
      }
    },
    float = { PendingBar(c) }, jumps = jumps,
  ) {
    item("screen") { ScreenSection(c, running, rev) }
    item("perf") { PerfSection(c) }
    item("sys") { SystemRows(c, running, rev) }
    item("net") { NetRows(c, rev) }
    item("data") { DataRows(c, running) }
  }
}

@Composable
private fun ScreenSection(c: VmConfig, running: Boolean, rev: MutableIntState) {
  rev.intValue
  AppState.tick
  val n = c.after()
  val tag = rememberWaitTag(c)
  val v = rememberOff<RefreshRate.View?>(null, c.id, c.refresh, AppState.tick) { engine.refreshView(c) }
  Column {
    SectionTitle("屏幕", icon = Ic.Screen, top = 12.dp)
    Column(Modifier.flash("screen/hz")) {
      HwTitle(Ic.RefreshRate, "刷新率", if (running && v?.how == RefreshRate.LIVE) "马上生效" else null, small = true)
      // 选了哪个当场就变，别等后台那份
      if (v != null) RefreshPart(v.also { it.setting = c.refresh }) { hz ->
        engine.setRefresh(c, hz)
        rev.intValue++
      }
    }
    Column(Modifier.flash("screen/res")) {
      HwTitle(Ic.Screen, "画面大小和清晰度", null, small = true, tag = tag(VmPending.RES))
      SharpPart(n.res, true) { to -> pickRes(n.res, to, { setNext(c, VmPending.RES, it) }, { setNext(c, VmPending.DPI, it) }) }
    }
    Column(Modifier.flash("screen/dpi")) {
      HwTitle(Ic.Gauge, "显示大小", null, small = true, tag = tag(VmPending.DPI))
      DpiPart(n.res, n.dpi) { setNext(c, VmPending.DPI, it) }
    }
    val buzz = c.vibrate
    val hide = c.noCapture
    ListGroup(Modifier.padding(top = 8.dp)) {
      ToggleRow("震动", "只在它的画面开着时，手机跟着震", buzz, {
        engine.setVibrate(c, it)
        rev.intValue++
      }, divider = false, modifier = Modifier.flash(VmAt.VIB))
      ToggleRow("防截屏", "限制本机截图、录屏和投屏", hide, {
        engine.setNoCapture(c, it)
        rev.intValue++
      }, modifier = Modifier.flash(VmAt.SECURE))
    }
  }
}

@Composable
private fun PerfSection(c: VmConfig) {
  AppState.tick
  val n = c.after()
  val tag = rememberWaitTag(c)
  val fast = engine.runMode() == 1
  Column {
    SectionTitle("性能", icon = Ic.Gauge, top = 28.dp)
    Column(Modifier.flash("perf/mem")) { MemPart(n.memMb, n.system, true, small = true, tag = tag(VmPending.MEM)) { setNext(c, VmPending.MEM, it) } }
    Column(Modifier.flash("perf/cpu")) { CpuPart(n.cpus, true, small = true, tag = tag(VmPending.CPUS)) { setNext(c, VmPending.CPUS, it) } }
    Column(Modifier.flash("perf/gpu")) {
      HwTitle(Ic.Chip, "图形", null, small = true, tag = tag(VmPending.GPU) ?: tag(VmPending.SKIA))
      GpuModeCards(c)
    }
    ListGroup(Modifier.padding(top = 8.dp)) {
      ListRow(
        "运行方式", "所有虚拟手机共用，在 App 的设置里改", value = if (fast) "快速" else "安全", chevron = true, divider = false, modifier = Modifier.flash("perf/run"),
        onClick = { AppState.jump(Route.AppSettings, RUN_AT) },
      )
    }
    if (engine.recoverySafe(c)) Callout(recoverySafeText(c), Tone.Warn, Ic.Info, CalloutStyle.Box)
    Column(Modifier.flash("perf/apps")) { AppCompilePart(c) }
  }
}

@Composable
private fun SystemRows(c: VmConfig, running: Boolean, rev: MutableIntState) {
  AppState.tick
  // 换系统、删系统要读目录
  val (name, gone) = rememberOff("" to false, c.id, rev.intValue, AppState.tick) { store.systemName(c) to (c.isGsi() && store.gsiOf(c) == null) }
  val called = c.name
  val who = Identity.title(c.ident)
  val key by remember(c.id) { derivedStateOf { AppState.tick; ksuKey(c) } }
  val st = rememberOff("", c.id, key) { ksuState(c) }
  Column {
    SectionTitle("系统", icon = Ic.Layers, top = 28.dp)
    ListGroup {
      ListRow("名字", value = called, chevron = true, modifier = Modifier.flash("sys/name"), onClick = { renameVm(c) { rev.intValue++; AppState.refresh() } })
      ListRow(
        "系统", if (gone) "它用的导入系统已经删了。重新导入同一个能接着用；换别的要清空应用和文件" else if (running) null else "换系统会清空应用和文件",
        value = if (running) OFF_FIRST else name, chevron = true, enabled = !running, modifier = Modifier.flash("sys/system"),
        onClick = { chooseSystem(c) { rev.intValue++; AppState.refresh() } },
      )
      ListRow("手机信息", value = who, chevron = true, modifier = Modifier.flash("sys/info"), onClick = { AppState.go(Route.DeviceInfo(c.id)) })
      ListRow("Root", "看生效没有、打开管理器、停用模块、装上和还原", value = st, chevron = true, modifier = Modifier.flash("sys/root"), onClick = { AppState.go(Route.Ksu(c.id)) })
      GuideRow(c)
      SelinuxRow(c) { rev.intValue++ }
    }
  }
}

/** 跳过开机引导：先问虚拟机，说清楚要做什么，用户点了确定才做；已经跳过的，点了是放回去 */
@Composable
private fun GuideRow(c: VmConfig) {
  AppState.tick
  val no = engine.guideCannot(c)
  ListRow(
    SkipGuide.TITLE, "开机引导走不下去、一直崩时用。什么系统都能用", value = no, chevron = no == null, enabled = no == null,
    modifier = Modifier.flash("sys/guide"), onClick = { askGuide(c) },
  )
}

internal fun askGuide(c: VmConfig) {
  engine.guideAsk(c) { p, error ->
    when {
      p == null -> AppState.alert("没问到", error ?: "")
      p.why != null -> AppState.alert("现在不能跳过", p.why)
      p.back -> AppState.confirm("已经跳过了，放回去？", SkipGuide.SAY_BACK, "放回去") { engine.guideGo(c, p) }
      else -> AppState.confirm(SkipGuide.TITLE + "？", SkipGuide.say(p), "跳过") { engine.guideGo(c, p) }
    }
  }
}

@Composable
private fun NetRows(c: VmConfig, rev: MutableIntState) {
  rev.intValue
  AppState.tick
  // 都在 ListGroup 外面读好：写在它里面的话，它的参数没变就整块跳过，开关停在旧样子
  val (boot, enter) = c.autoBoot to c.autoEnter
  val n = c.after()
  val (net, adb) = n.net to n.adbForward
  val tag = rememberWaitTag(c)(VmPending.NET)
  Column {
    SectionTitle("连接", icon = Ic.Globe, top = 28.dp)
    ListGroup {
      ToggleRow("上网", if (tag != null) "通过你的手机上网。$tag" else "通过你的手机上网", net, { setNext(c, VmPending.NET, it) }, modifier = Modifier.flash("net/net"))
      ToggleRow("打开 App 时自动开机", "只能有一台这样设", boot, {
        store.setAutoBoot(c, it)
        rev.intValue++
      }, modifier = Modifier.flash("net/boot"))
      ToggleRow("开好后进入画面", null, enter, {
        c.autoEnter = it
        c.save()
        rev.intValue++
      }, modifier = Modifier.flash("net/enter"))
      AdbForwardRows(net, adb) { setNext(c, VmPending.ADB, it) }
    }
    WifiSection(c, net)
  }
}

/** SELinux：严格 / 宽容，下次开机生效。小字写上次没开成的原因、实际和选的不一样 */
@Composable
private fun SelinuxRow(c: VmConfig, onDone: () -> Unit) {
  AppState.tick
  val now = c.after().selinux
  val text = rememberOff("", c.id, now, AppState.tick) { engine.selinuxStatus(c) ?: "" }
  ListRow(
    "SELinux", text.ifEmpty { "下次开机生效" }, value = SelinuxMode.title(now == SelinuxMode.STRICT), chevron = true, divider = false, modifier = Modifier.flash("sys/selinux"),
    onClick = { chooseSelinux(c, onDone) },
  )
}

internal fun chooseSelinux(c: VmConfig, onDone: () -> Unit) {
  val modes = listOf(SelinuxMode.PERMISSIVE, SelinuxMode.STRICT)
  AppState.dialog = DialogSpec("SELinux", SelinuxMode.ABOUT, "取消", cancel = null, items = listOf("宽容（默认）", "严格（还没在手机上试过）"),
    selected = modes.indexOf(c.after().selinux), onPick = { i ->
      engine.setSelinux(c, modes[i])  // 已经是严格又点一次：再试一次
      AppState.refresh()
      onDone()
    })
}

@Composable
private fun DataRows(c: VmConfig, running: Boolean) {
  // 删除能释放多少：稀疏的磁盘文件要逐个 stat，在后台数
  val freed = rememberOff<Long?>(null, c.id, running, snapRev) { if (running) null else VmStore.usedBytes(c.dir) }
  Column {
    SectionTitle("数据", icon = Ic.Disk, top = 28.dp)
    JobCard(Modifier.padding(bottom = 8.dp))
    ListGroup {
      ListRow(
        "导出备份", "存成你手机上的一个文件，换手机、重装 App 以后能再导入。里面有这台的序列号，没有加密，请放好", value = if (running) OFF_FIRST else null,
        chevron = true, enabled = !running, onClick = { exportBackup(c) },
      )
      ListRow("复制一台", value = if (running) OFF_FIRST else null, chevron = true, enabled = !running, onClick = { cloneVmFlow(c) })
      ListRow(
        "恢复出厂", value = if (running) OFF_FIRST else "清空应用和文件", chevron = true, danger = true, enabled = !running,
        onClick = { factoryResetConfirm(c) },
      )
      ListRow(
        "删除这台", value = if (running) OFF_FIRST else freed?.let { "能腾出 " + VmStore.sizeText(it) } ?: "正在算…", chevron = true, danger = true,
        enabled = !running, divider = false, onClick = { deleteVmConfirm(c) },
      )
    }
  }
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
      else if (engine.importingSys && !Importing.busy()) AppState.host.toast("正在导入下载好的系统，等它做完")
      else importFile(SwitchTo(c.id) { switchSystemConfirm(c, VmConfig.gsi(it), onDone) })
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
