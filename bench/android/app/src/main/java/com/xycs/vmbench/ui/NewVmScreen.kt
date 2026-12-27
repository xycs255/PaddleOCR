package com.xycs.vmbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.io.File

// 新建虚拟手机：系统、屏幕、内存、处理器，下面是名字、复制已有的一台、更多设置（就地展开：Root、机型、显示大小、上网），底部固定「创建」。
// 选了「复制已有的一台」就把系统和硬件收起来。运行方式是所有虚拟手机共用的，在 App 的设置里改。
// 创建走 Setup.beginNew()，状态机在 CreatingScreen。要读文件、问系统的（有哪些系统、带了哪些 Root、空间）都在后台算好（NewFacts）。

/** 「4 核 · 3 GB · 720p」；memMb = 0 是自动档（按手机内存算，厂商系统还看现在可用多少） */
internal fun newVmHwLine(cpus: Int, memMb: Int, res: Int, system: String): String {
  val mem = if (memMb > 0) memMb.toLong() else store.autoMb(system)
  return "$cpus 核 · ${VmStore.memText(mem)} · ${VmStore.resText(res)}"
}

/** 能选的一个系统：编号（VmConfig.STOCK 或 gsi:…）、名字、说明 */
internal class SystemPick(val key: String, val title: String, val sub: String)

/** 这一页要读文件、问系统才知道的 */
internal class NewFacts(
  val systems: List<SystemPick>, val roots: List<Boolean>, val sizes: Map<String, Long>,
)

private var lastFacts: NewFacts? = null

private val ROOT_KEYS = listOf(VmConfig.ROOT_OFFICIAL, VmConfig.ROOT_NOVA, VmConfig.ROOT_NONE)
private val ROOT_TITLES = listOf("KernelSU", "SukiSU-Nova", "不装")
private val ROOT_HELP = listOf(
  "官方的，开机就加载；管理器用「装应用」装",
  "SukiSU 的分支，带 KPM；配 SukiSU 管理器",
  "以后也能在这台的 Root 页装",
)

/** 后台线程调 */
private fun loadFacts(): NewFacts {
  val vms = store.list()
  fun used(key: String) = vms.filter { it.system == key }.map { it.name }.let { if (it.isEmpty()) "" else " · " + usedBy(it) }
  val stock = SystemPick(VmConfig.STOCK, "Android 14 原版", "推荐 · " + (if (store.image.ready()) "已下载" else "要下载 ${VmStore.sizeText(AndroidImage.ZIP_SIZE)}") + used(VmConfig.STOCK))
  val gsis = store.gsis().map { SystemPick(VmConfig.gsi(it.id()), it.title(), "已下载" + used(VmConfig.gsi(it.id()))) }
  return NewFacts(
    listOf(stock) + gsis,
    ROOT_KEYS.map { it == VmConfig.ROOT_NONE || BootLoader.canPatch(store.ctx, it) }, vms.associate { it.id to SnapshotStore.need(it.dir) },
  ).also { lastFacts = it }
}

@Composable
private fun rememberNewFacts(): NewFacts? {
  val key by remember {
    derivedStateOf {
      AppState.tick
      val e = engine
      listOf(e.downloading, e.importingSys, e.gsi.doneId, e.job == null, store.list().size)
    }
  }
  return rememberOff(lastFacts, key) { loadFacts() }
}

@Composable
private fun FromBackup(pad: Dp) = LinkButton("从备份导入", { AppState.go(Route.ImportBackup) }, arrow = true, pad = pad)

@Composable
fun NewVmScreen() {
  val f = rememberNewFacts()
  val d = AppState.draft
  val big = bigText()
  AppPage(
    header = {
      // 字很大时标题要占满一行，「从备份导入」挪到下面第一行
      BackHeader("新建虚拟手机", sub = "选好系统就行，别的以后能改", trailing = {
        if (!big) FromBackup(8.dp)
      })
    },
    bottomBar = { LiveTick { CreateBar() } },
  ) {
    if (big) item("backup") { FromBackup(Dim.Edge) }
    if (f != null) {
      // 要复制的那台删了：照样收着，底栏写着换一个
      val own = d.cloneFrom == null
      item("system") { SystemSection(f) }
      item("now") { LiveTick { OtherSystemNow() } }
      item("screen") { Reveal(own) { ScreenSection() } }
      item("mem") { Reveal(own) { MemPart(d.memMb, d.system, true) { d.memMb = it } } }
      item("cpu") { Reveal(own) { CpuPart(d.cpus, true) { d.cpus = it } } }
      item("rest") { LiveTick { RestSection(f) } }
    }
  }
}

// ---------------- 系统 ----------------

@Composable
private fun SystemSection(f: NewFacts) {
  val d = AppState.draft
  val from = d.cloneFrom
  Column {
    Reveal(from == null) {
      Column {
        // 链接高 44，标题行 32：上下各多出 6
        SectionTitle("系统", icon = Ic.Layers, top = 0.dp, trailing = { LinkButton("别的系统", ::otherSystems, arrow = true, pad = 0.dp) })
        OptionGroup(
          f.systems.map { Option(it.title, it.sub) }, f.systems.indexOfFirst { it.key == d.system },
          { pickSystem(f.systems[it].key) }, Modifier.padding(horizontal = Dim.Edge).padding(top = 4.dp), label = "系统", vertical = true,
        )
      }
    }
    Reveal(from != null) {
      // 收起来的那一下 from 已经空了，字还要在
      val name = remember { from?.let { store.find(it)?.name } }
      Column(Modifier.padding(horizontal = Dim.Edge)) {
        Txt(if (name != null) "系统、处理器、内存、Root 和装好的应用都跟「$name」一样，不用再选。" else "要复制的那台已经删了。", Ty.Body, LocalPal.current.grey)
        LinkButton("不复制了，自己选", { pickSystem(d.system) }, pad = 0.dp)
      }
    }
  }
}

private fun pickSystem(key: String) {
  val d = AppState.draft
  if (d.cloneFrom != null) {
    // 名字是选「复制」时替他填的，跟着换回来；自己改过的留着
    if (d.name.startsWith(copyName(d.cloneFrom!!) ?: d.name)) d.name = store.freeName("虚拟手机")
    d.cloneFrom = null
  }
  d.use(key, store)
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

// ---------------- 名字、更多、复制 ----------------

@Composable
private fun RestSection(f: NewFacts) {
  AppState.tick
  val d = AppState.draft
  val src = d.cloneFrom?.let { store.find(it) }
  val vms = store.list()
  val none = vms.isNotEmpty() && vms.all { engine.isRunning(it) }  // 只有一台、又开着：没有能复制的
  var more by rememberSaveable { mutableStateOf(false) }
  Column(Modifier.padding(top = 12.dp)) {
    ListGroup {
      ListRow("名字", value = d.name.ifBlank { "虚拟手机" }, icon = Ic.Pen, chevron = true, divider = d.cloneFrom == null || vms.isNotEmpty(), onClick = ::askName)
      if (vms.isNotEmpty()) ListRow(
        "复制已有的一台", value = src?.let { sayName(it.name) } ?: if (none) "先关机" else null, icon = Ic.Copy, chevron = true, divider = d.cloneFrom == null,
        enabled = !none || src != null, onClick = { pickClone(f) },
      )
      if (d.cloneFrom == null) OpenRow("更多设置", moreLine(d), more, Ic.Settings) { more = !more }
    }
    Reveal(more && d.cloneFrom == null) { MoreSection(f) }
    Txt("定位、相机、传感器一开始都关着，建好后再改。", Ty.Body, LocalPal.current.grey, Modifier.padding(horizontal = Dim.Edge).padding(top = 16.dp))
  }
}

/** 平常只写里面有什么；和平常不一样的（厂商的系统先不装 Root、不上网）要直接看得到 */
private fun moreLine(d: Draft): String =
  listOfNotNull(if (d.root == VmConfig.ROOT_NONE) "不装 Root" else null, if (d.net) null else "不上网").ifEmpty { listOf("Root、机型、上网") }.joinToString("、")

/** 点一下就地展开的一行；箭头朝下 = 还有，朝上 = 收得起来 */
@Composable
private fun OpenRow(title: String, value: String, open: Boolean, icon: ImageVector? = null, onClick: () -> Unit) = ListRow(
  title, if (bigText()) value else null, if (bigText()) null else value, icon = icon, divider = false, onClick = onClick, modifier = Modifier.semantics { stateDescription = if (open) "已展开" else "已收起" },
  trailing = { AppIcon(if (open) Ic.Up else Ic.Down, null, LocalPal.current.grey, 20.dp) },
)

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
    if (d.cloneFrom != null) listOf("不复制了，自己选") else emptyList()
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

// ---------------- 屏幕、更多设置 ----------------

@Composable
private fun ScreenSection() {
  val d = AppState.draft
  var open by rememberSaveable { mutableStateOf(false) }
  // 这台还没建：借一份不存盘的设置去问引擎能选哪些
  val v = rememberOff<RefreshRate.View?>(null, d.system, d.refresh) {
    engine.refreshView(VmConfig("new", File(store.root, "new")).also { it.system = d.system; it.refresh = d.refresh })
  }
  Column {
    SectionTitle("屏幕", icon = Ic.Screen, hint = if (VmStore.isFollow(d.res)) "跟随手机" else "固定的，会留黑边")
    if (v != null) RefreshPart(v.also { it.setting = d.refresh }) { d.refresh = it }
    ListGroup { OpenRow("清晰度", if (VmStore.isFollow(d.res)) GuestGeometry.qualityLabel(VmStore.followQuality(d.res)) else "固定 " + VmStore.resText(d.res), open) { open = !open } }
    Reveal(open) {
      Column(Modifier.padding(bottom = 4.dp)) {
        SharpPart(d.res, true) { to -> pickRes(d.res, to, { d.res = it }, { d.dpi = it }) }
        Txt("以后改要重开 App。", Ty.Small, LocalPal.current.grey, Modifier.padding(horizontal = Dim.Edge))
      }
    }
  }
}

@Composable
private fun MoreSection(f: NewFacts) {
  val d = AppState.draft
  Column {
    RootSection(f)
    SectionTitle("显示大小", icon = Ic.Gauge)
    DpiPart(d.res, d.dpi) { d.dpi = it }
    ListGroup(Modifier.padding(top = 8.dp)) {
      ListRow("机型", "应用看到的是什么手机", value = DeviceModels.find(d.model)?.title ?: SAME_AS_SYSTEM, icon = Ic.Phone, chevron = true, onClick = { chooseDraftModel(d) })
      ToggleRow("上网", "通过你的手机上网", d.net, { d.net = it }, leading = Ic.Globe, divider = false)
    }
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
