package com.xycs.vmbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

// 新建虚拟手机（v147 样稿 FNew）：系统、处理器、内存三个选项组，下面是名字、更多设置（Root、屏幕、上网、运行方式）、复制已有的一台，底部固定「创建」。
// 创建走 Setup.beginNew()，状态机在 CreatingScreen。要读文件、问系统的（有哪些系统、手机内存、空间）都在后台算好（NewFacts）。

/** 「4 核 · 3 GB · 720p」；memMb = 0 是自动档（按手机内存算） */
internal fun newVmHwLine(cpus: Int, memMb: Int, res: Int): String {
  val mem = if (memMb > 0) memMb.toLong() else VmStore.autoMemMb(store.totalRamMb())
  return "$cpus 核 · ${VmStore.memText(mem)} · ${VmStore.resText(res)}"
}

/** 能选的一个系统：编号（VmConfig.STOCK 或 gsi:…）、名字、说明 */
internal class SystemPick(val key: String, val title: String, val sub: String)

/** 这一页要读文件、问系统才知道的 */
internal class NewFacts(
  val systems: List<SystemPick>, val cores: Int, val maxCpus: Int, val totalMb: Long, val availMb: Long, val roots: List<Boolean>, val sizes: Map<String, Long>,
)

private var lastFacts: NewFacts? = null

private val ROOT_KEYS = listOf(VmConfig.ROOT_OFFICIAL, VmConfig.ROOT_NOVA, VmConfig.ROOT_NONE)
private val ROOT_TITLES = listOf("KernelSU", "SukiSU-Nova", "不装")
private val ROOT_HELP = listOf(
  "官方的，开机就加载；管理器用「装 APK」装",
  "SukiSU 的分支，带 KPM；配 SukiSU 管理器",
  "以后也能在这台的 Root 页装",
)

/** 后台线程调。idle = 没有虚拟机开着：这时才拿手机现在的可用内存来比（开着的那台换过去以前要先关，它占的不算） */
private fun loadFacts(idle: Boolean): NewFacts {
  val vms = store.list()
  fun used(key: String) = vms.filter { it.system == key }.map { it.name }.let { if (it.isEmpty()) "" else " · " + usedBy(it) }
  val stock = SystemPick(VmConfig.STOCK, "Android 14 原版", "推荐 · " + (if (store.image.ready()) "已下载" else "要下载 ${AndroidImage.ZIP_SIZE / 1000000} MB") + used(VmConfig.STOCK))
  val gsis = store.gsis().map { SystemPick(VmConfig.gsi(it.id()), it.title(), "已下载" + used(VmConfig.gsi(it.id()))) }
  return NewFacts(
    listOf(stock) + gsis, VmStore.hostCores(), VmStore.maxCpus(), store.totalRamMb(), if (idle) store.availRamMb() else 0L,
    ROOT_KEYS.map { it == VmConfig.ROOT_NONE || BootLoader.canPatch(store.ctx, it) }, vms.associate { it.id to SnapshotStore.need(it.dir) },
  ).also { lastFacts = it }
}

@Composable
private fun rememberNewFacts(): NewFacts? {
  val key by remember {
    derivedStateOf {
      AppState.tick
      val e = engine
      listOf(e.downloading, e.importingSys, e.gsi.doneId, e.job == null, !e.running() && !e.busy, store.list().size)
    }
  }
  return rememberOff(lastFacts, key) { loadFacts(!engine.running() && !engine.busy) }
}

@Composable
fun NewVmScreen() {
  val f = rememberNewFacts()
  val d = AppState.draft
  AppPage(
    header = {
      BackHeader("新建虚拟手机", sub = "选好系统就行，别的以后能改", trailing = {
        LinkButton("从备份导入", { AppState.go(Route.ImportBackup) }, arrow = true, pad = 8.dp)
      })
    },
    bottomBar = { LiveTick { CreateBar() } },
  ) {
    if (f != null) {
      item("system") { SystemSection(f) }
      item("now") { LiveTick { OtherSystemNow() } }
      if (d.cloneFrom == null) {
        item("cpu") { CpuSection(f) }
        item("mem") { MemSection(f) }
      }
      item("rest") { RestSection(f) }
    }
  }
}

// ---------------- 系统 ----------------

@Composable
private fun SystemSection(f: NewFacts) {
  val d = AppState.draft
  Column {
    // 链接高 44，标题行 32：上下各多出 6
    SectionTitle("系统", icon = Ic.Layers, top = 0.dp, trailing = { LinkButton("别的系统", { AppState.go(Route.DownloadSystem) }, arrow = true, pad = 0.dp) })
    OptionGroup(
      f.systems.map { Option(it.title, it.sub) }, if (d.cloneFrom != null) -1 else f.systems.indexOfFirst { it.key == d.system },
      { pickSystem(f.systems[it].key) }, Modifier.padding(horizontal = Dim.Edge).padding(top = 4.dp), label = "系统", vertical = true,
    )
  }
}

private fun pickSystem(key: String) {
  val d = AppState.draft
  if (d.cloneFrom != null) {
    // 名字是选「复制」时替他填的，跟着换回来；自己改过的留着
    if (d.name.startsWith(copyName(d.cloneFrom!!) ?: d.name)) d.name = store.freeName("虚拟手机")
    d.cloneFrom = null
  }
  d.system = key
}

/** 正在下的、刚下好的、正在导入的系统：选系统的时候看得到进度 */
@Composable
private fun OtherSystemNow() {
  Column {
    GsiNowCard(Modifier.padding(top = 12.dp)) { AppState.go(Route.DownloadSystem) }
    if (engine.importingSys && !engine.gsi.active) ListGroup {
      ListRow(importLabel(), icon = Ic.Document, chevron = true, divider = false, onClick = ::importFile)
    }
  }
}

// ---------------- 处理器、内存 ----------------

/** 能选几核：手机有的才列。现在选着的不在里面也列出来 */
internal fun cpuPicks(maxCpus: Int, cores: Int, now: Int): List<Pair<Int, String>> {
  val l = CPU_CHOICES.filter { it <= maxCpus } + now
  return l.distinct().sorted().map {
    it to when {
      it == 4 -> "推荐"
      it == 2 -> "省电"
      it == cores -> "全部核心"
      it == 6 -> "多开应用"
      else -> "$it 个核心"
    }
  }
}

/** 能选多少内存：自动、2 GB，和手机放得下的两档大的；说明按占手机内存的多少写。现在选着的不在里面也列出来 */
internal fun memPicks(totalMb: Long, now: Int): List<Pair<Int, String>> {
  val auto = VmStore.autoMemMb(totalMb).toInt()
  val max = maxOf(3072L, (totalMb - 3072) / 512 * 512).toInt()
  val more = listOf(3072, 4096, 6144, 8192, 12288, 16384).filter { it > auto + 512 && it <= max }.take(2)
  val l = ((if (auto > VmStore.MIN_MEM_MB) listOf(VmStore.MIN_MEM_MB) else emptyList()) + more + now).filter { it > 0 }.distinct().sorted()
  return listOf(0 to "${VmStore.memText(auto.toLong())}，推荐") + l.map {
    it to when {
      it > totalMb * 0.55 -> "容易被关掉"
      it > totalMb * 0.45 -> "手机会偏紧"
      it == VmStore.MIN_MEM_MB -> "最省"
      it > auto -> "多一些"
      else -> "省一些"
    }
  }
}

@Composable
private fun CpuSection(f: NewFacts) {
  val d = AppState.draft
  val l = cpuPicks(f.maxCpus, f.cores, d.cpus)
  Column {
    SectionTitle("处理器", icon = Ic.Chip, top = 22.dp, hint = "你的手机有 ${f.cores} 核")
    OptionGroup(l.map { Option("${it.first} 核", it.second) }, l.indexOfFirst { it.first == d.cpus }, { d.cpus = l[it].first },
      Modifier.padding(horizontal = Dim.Edge).padding(top = 10.dp), label = "处理器")
  }
}

@Composable
private fun MemSection(f: NewFacts) {
  val d = AppState.draft
  val l = memPicks(f.totalMb, d.memMb)
  val warn = MemGive.warn(if (d.memMb > 0) d.memMb.toLong() else VmStore.autoMemMb(f.totalMb), f.totalMb, f.availMb, d.memMb == 0)
  Column {
    SectionTitle("内存", icon = Ic.MemoryBars, top = 22.dp, hint = "你的手机有 ${VmStore.memText(f.totalMb / 512 * 512)}")
    OptionGroup(l.map { Option(if (it.first == 0) "自动" else VmStore.memText(it.first.toLong()), it.second) }, l.indexOfFirst { it.first == d.memMb }, { d.memMb = l[it].first },
      Modifier.padding(horizontal = Dim.Edge).padding(top = 10.dp), label = "内存")
    if (warn != null) Txt(warn, Ty.Small, LocalPal.current.grey, Modifier.padding(horizontal = Dim.Edge).padding(top = 8.dp))
  }
}

// ---------------- 名字、更多、复制 ----------------

@Composable
private fun RestSection(f: NewFacts) {
  val d = AppState.draft
  val src = d.cloneFrom?.let { store.find(it) }
  val vms = store.list()
  Column(Modifier.padding(top = 12.dp)) {
    if (src != null) Txt(
      "系统、处理器、内存、Root 和装好的应用都跟「${src.name}」一样，不用再选。", Ty.Body, LocalPal.current.grey, Modifier.padding(horizontal = Dim.Edge).padding(top = 4.dp, bottom = 4.dp),
    )
    ListGroup {
      ListRow("名字", value = d.name.ifBlank { "虚拟手机" }, icon = Ic.Pen, chevron = true, divider = src == null || vms.isNotEmpty(), onClick = ::askName)
      if (src == null) ListRow(
        "更多设置", value = (if (d.root == VmConfig.ROOT_NONE) "不装 Root" else ROOT_TITLES[ROOT_KEYS.indexOf(d.root).coerceAtLeast(0)]) + "、屏幕、上网",
        icon = Ic.Settings, chevron = true, divider = vms.isNotEmpty(), onClick = { AppState.go(Route.NewHardware) },
      )
      if (vms.isNotEmpty()) ListRow("复制已有的一台", value = src?.let { sayName(it.name) }, icon = Ic.Copy, chevron = true, divider = false, onClick = { pickClone(f) })
    }
    Txt("定位、相机、传感器一开始都关着，建好后再改。", Ty.Body, LocalPal.current.grey, Modifier.padding(horizontal = Dim.Edge).padding(top = 20.dp))
  }
}

private fun askName() {
  val d = AppState.draft
  AppState.ask("名字", d.name, "虚拟手机", message = "最多 24 个字，以后能改。") { if (it.isNotBlank()) d.name = it.trim().take(24) }
}

private fun copyName(id: String): String? = store.find(id)?.let { it.name + " 副本" }

/** 选要复制的那台：系统、设置、装好的应用和数据都一样（Draft.cloneFrom + 名字加「副本」）。开着的不能复制 */
private fun pickClone(f: NewFacts) {
  val d = AppState.draft
  val vms = store.list()
  val items = vms.map { v -> v.name + if (engine.isRunning(v)) "（开着，先关机）" else f.sizes[v.id]?.let { "（约 ${VmStore.sizeText(it)}）" } ?: "" } +
    if (d.cloneFrom != null) listOf("不复制了，另选系统") else emptyList()
  AppState.choose("复制哪一台", items, vms.indexOfFirst { it.id == d.cloneFrom }) { i ->
    val v = vms.getOrNull(i) ?: return@choose pickSystem(d.system)
    if (engine.isRunning(v)) {
      AppState.host.toast("「${v.name}」开着，复制前先关机")
      return@choose
    }
    d.cloneFrom = v.id
    d.name = store.freeName(v.name + " 副本")
  }
}

// ---------------- 更多设置 ----------------

@Composable
fun NewVmHardwareScreen() {
  val f = rememberNewFacts()
  AppPage(header = { BackHeader("更多设置", sub = "建好以后都能再改") }) {
    if (f != null) item("root") { RootSection(f) }
    item("hw") {
      val d = AppState.draft
      Column {
        SectionTitle("硬件和屏幕")
        HardwareCard(d.cpus, d.memMb, d.res, d.dpi, true, { d.cpus = it }, { d.memMb = it }, { if (VmStore.isFollow(d.res) != VmStore.isFollow(it)) d.dpi = 0; d.res = it }, { d.dpi = it })
      }
    }
    item("net") {
      val d = AppState.draft
      Column {
        SectionTitle("网络")
        ListGroup { ToggleRow("上网", "通过你的手机上网", d.net, { d.net = it }, leading = Ic.Globe, divider = false) }
      }
    }
    item("engine") { LiveTick { EngineSection() } }
  }
}

@Composable
private fun RootSection(f: NewFacts) {
  val d = AppState.draft
  val sel = ROOT_KEYS.indexOf(d.root).coerceAtLeast(0)
  Column {
    SectionTitle("Root", icon = Ic.Key, top = 4.dp)
    OptionGroup(
      ROOT_TITLES.mapIndexed { i, t -> Option(t, if (f.roots[i]) ROOT_HELP[i] else "这个安装包里没带", f.roots[i]) }, sel, { d.root = ROOT_KEYS[it] },
      Modifier.padding(horizontal = Dim.Edge).padding(top = 10.dp), label = "Root", vertical = true,
    )
    if (!f.roots[sel]) Txt("这个安装包里没带 ${ROOT_TITLES[sel]}，创建时会改成不装 Root。", Ty.Small, LocalPal.current.grey, Modifier.padding(horizontal = Dim.Edge).padding(top = 8.dp))
  }
}

/** 运行方式是整个 App 一份，不是这台自己的 */
@Composable
private fun EngineSection() {
  Column {
    SectionTitle("运行方式", hint = "所有虚拟手机共用")
    OptionGroup(
      listOf(
        Option("快速模式（Beta）", "快一些，但虚拟手机里的应用理论上能改内核的内存"),
        Option("安全模式", "功能一样，慢一些；内核单独跑在另一个进程"),
      ),
      if (engine.runMode() == 1) 0 else 1, { setRunModeUi(if (it == 0) 1 else 0) }, Modifier.padding(horizontal = Dim.Edge).padding(bottom = 10.dp), label = "运行方式", vertical = true,
    )
    PhantomLimitCallout()
  }
}

// ---------------- 底栏：创建 ----------------

/** 后台线程调：现在建放不放得下；放不下是给人看的原因 */
private fun spaceProblem(cloneFrom: String?, system: String): String? {
  val src = cloneFrom?.let { store.find(it) }
  if (src != null) return VmStore.noSpace(store.root, SnapshotStore.need(src.dir))
  if (!store.image.ready() && store.needsStock(system)) return VmEngine.imageSpace(engine.imageFree(), store.image.downloaded())
  return VmStore.noSpace(store.root, 0)
}

/** 固定在底部：为什么还不能建 / 建好后会怎样 +「创建」 */
@Composable
private fun CreateBar() {
  val p = LocalPal.current
  val d = AppState.draft
  val e = engine
  val src = d.cloneFrom?.let { store.find(it) }
  // 选好的系统、要复制的那台可能在别处被删了：别悄悄建成一台原版
  val gone = rememberOff(false, d.system, e.gsi.doneId, e.importingSys) { d.system.startsWith("gsi") && store.gsis().none { VmConfig.gsi(it.id()) == d.system } }
  val space = rememberOff<String?>(null, d.cloneFrom, d.system, e.downloading, e.importingSys, e.job == null) { spaceProblem(d.cloneFrom, d.system) }
  val on = if (e.running()) e.current else null
  val why = when {
    d.cloneFrom != null && src == null -> "要复制的那台已经删了，换一个"
    src != null && e.isRunning(src) -> "「${src.name}」开着，复制前先关机"
    d.cloneFrom == null && gone -> "选的那个系统已经删了，换一个"
    e.importingSys -> "正在导入系统，等它做完再建"
    e.job != null -> "正在${e.job}，等它做完再建"
    else -> space
  }
  Column(Modifier.fillMaxWidth().padding(horizontal = Dim.Edge).padding(top = 8.dp, bottom = Dim.Bottom), verticalArrangement = Arrangement.spacedBy(12.dp)) {
    if (why != null) Txt(why, Ty.Body, if (why == space) p.red else p.ink)
    else if (on != null) Txt("${on.name}开着，建好后先关掉它才能开这台。", Ty.Body, p.grey)
    PillButton(
      (if (src != null) "复制" else "创建") + if (on == null) "并开机" else "",
      {
        if (d.name.isBlank()) d.name = store.freeName("虚拟手机")
        Setup.beginNew()
      },
      Modifier.fillMaxWidth(), enabled = why == null,
    )
  }
}
