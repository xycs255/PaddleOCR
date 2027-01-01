package com.xycs.vmbench

import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.io.File
import kotlinx.coroutines.flow.first

// 新建虚拟机（样稿 GNew）：手机图和名称、系统、内存和处理器、屏幕 / Root / 机型 / 联网、复制已有虚拟机 / 从备份导入、「创建并开机」。
// 选了「复制已有虚拟机」就把系统和硬件收起来。运行方式是所有虚拟机共用的，在 App 的设置里改。
// 创建走 Setup.beginNew()，状态机在 CreatingScreen。要读文件、问系统的（有哪些系统、带了哪些 Root、空间）都在后台算好（NewFacts）。

/** 「4 核 · 3 GB」；memMb = 0 是自动档（按手机内存算，厂商系统还看现在可用多少）。要问系统，后台调 */
internal fun newVmHwLine(cpus: Int, memMb: Int, system: String): String =
  Words.get(R.string.phone_cores, cpus) + " · " + VmStore.memText(if (memMb > 0) memMb.toLong() else store.autoMb(system))

/** 能选的一个系统：编号（VmConfig.STOCK 或 gsi:…）、名字、安卓几、多大（还没下载是 0）、厂商的 */
internal class SystemPick(val key: String, val title: String, val version: String?, val size: Long, val maker: Boolean)

/** 这一页要读文件、问系统才知道的 */
internal class NewFacts(
  val systems: List<SystemPick>, val roots: List<Boolean>, val sizes: Map<String, Long>, val auto: Map<String, Long>, val totalMb: Long, val maxCpus: Int, val cores: Int,
)

private var lastFacts: NewFacts? = null

private val ROOT_KEYS = listOf(VmConfig.ROOT_OFFICIAL, VmConfig.ROOT_NOVA, VmConfig.ROOT_NONE)

private fun rootTitle(key: String): String = when (key) {
  VmConfig.ROOT_OFFICIAL -> "KernelSU"
  VmConfig.ROOT_NOVA -> "SukiSU-Nova"
  else -> Words.get(R.string.phone_new_root_no)
}

/** 后台线程调 */
private fun loadFacts(): NewFacts {
  val vms = store.list()
  val stock = SystemPick(VmConfig.STOCK, "Android 14", "14", if (store.image.ready()) store.image.usedBytes() else 0L, false)
  val gsis = store.gsis().map { SystemPick(VmConfig.gsi(it.id()), it.title(), versionOf(null, it.title()), VmStore.usedBytes(it.dir), it.maker()) }
  val all = gsis + stock
  return NewFacts(
    all, ROOT_KEYS.map { it == VmConfig.ROOT_NONE || BootLoader.canPatch(store.ctx, it) }, vms.associate { it.id to SnapshotStore.need(it.dir) },
    all.associate { it.key to store.autoMb(it.key) }, store.totalRamMb(), VmStore.maxCpus(), VmStore.hostCores(),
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
fun NewVmScreen() {
  val f = rememberNewFacts()
  val d = AppState.draft
  SubPage(stringResource(R.string.phone_new_title), head = false) {
    if (f == null) return@SubPage
    val own = d.cloneFrom == null
    item("head") { NewHead(f) }
    if (own) {
      item("system") {
        Column(verticalArrangement = Arrangement.spacedBy(Dim.Gap)) {
          SystemTiles(f)
          LiveTick { OtherSystemNow() }
        }
      }
      item("power") { PowerCard(f) }
    } else item("clone") { CloneCard() }
    item("rest") { LiveTick { RestSection(f) } }
    item("create") { LiveTick { CreatePart() } }
  }
}

// ---------------- 名称 ----------------

@Composable
private fun NewHead(f: NewFacts) {
  val p = LocalPal.current
  val d = AppState.draft
  PhoneBeside(92.dp, true, { w -> PhonePicture(PhoneFace.On, w, Modifier.clearAndSetSemantics {}) }, null) {
    Txt(stringResource(R.string.phone_new_title), Ty.H1, modifier = Modifier.semantics { heading() })
    val name = d.name.ifBlank { stringResource(R.string.phone_default_name) }
    Row(
      Modifier.padding(top = 8.dp, bottom = 10.dp).fillMaxWidth().tap(::askName, ring = 26.dp).glass(26.dp).heightIn(min = 52.dp).padding(horizontal = 16.dp, vertical = 8.dp),
      verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      val big = bigText()  // 字大：「名称」放到上面一行
      if (!big) Txt(stringResource(R.string.phone_new_name), Ty.Value, p.grey)
      Column(Modifier.weight(1f)) {
        if (big) Txt(stringResource(R.string.phone_new_name), Ty.Sub, p.grey)
        Txt(name, Ty.Row, maxLines = 2)
      }
      AppIcon(Ic.Pen, null, p.grey, 18.dp)
    }
    // 复制的那台是什么系统、几核，照它的写
    val line = rememberOff("", d.cloneFrom, d.system, d.cpus, d.memMb, Words.zh()) {
      val src = d.cloneFrom?.let { store.find(it) }
      if (src != null) shortSystem(systemLine(src)).substringBefore(" · ") + " · " + newVmHwLine(src.cpus, src.memMb, src.system)
      else if (d.cloneFrom != null) "" else (f.systems.firstOrNull { it.key == d.system }?.let { shortSystem(it.title) + " · " } ?: "") + newVmHwLine(d.cpus, d.memMb, d.system)
    }
    if (line.isNotEmpty()) Txt(line, Ty.Value, p.grey)
  }
}

private fun askName() {
  val d = AppState.draft
  AppState.ask(Words.get(R.string.phone_new_name), d.name, Words.get(R.string.phone_default_name), message = Words.get(R.string.phone_new_name_limit), confirm = Words.get(R.string.base_done)) { if (it.isNotBlank()) d.name = it.trim().take(24) }
}

// ---------------- 系统 ----------------

private fun pickSystem(key: String) {
  val d = AppState.draft
  if (d.cloneFrom != null) {
    // 名字是选「复制」时替他填的，跟着换回来；自己改过的留着
    if (d.name.startsWith(copyName(d.cloneFrom!!) ?: d.name)) d.name = store.freeName(Words.get(R.string.phone_default_name))
    d.cloneFrom = null
  }
  d.use(key, store)
}

/** 一行四个：装好的系统，最后是「其他系统」。字大、窄的时候一行两个 */
@Composable
private fun SystemTiles(f: NewFacts) {
  val d = AppState.draft
  val name = stringResource(R.string.phone_new_system)
  GlassCard(pad = 8.dp) {
    BoxWithConstraints(Modifier.fillMaxWidth().selectableGroup().semantics { contentDescription = name }) {
      val n = if (maxWidth / 4 < 74.dp * LocalDensity.current.fontScale) 2 else 4
      val cells = f.systems.map<SystemPick, @Composable (Modifier) -> Unit> { s ->
        { m ->
          SystemTile(
            shortSystem(s.title), if (s.size > 0) VmStore.sizeText(s.size) else stringResource(R.string.phone_new_get, VmStore.sizeText(AndroidImage.ZIP_SIZE)), s.key == d.system, { pickSystem(s.key) }, m,
          ) { VersionTile(s.version, 48.dp, s.maker) }
        }
      } + { m ->
        SystemTile(stringResource(R.string.phone_new_other), stringResource(R.string.phone_new_other_sub), null, ::otherSystems, m) {
          Box(Modifier.size(48.dp).clip(RoundedCornerShape(15.dp)).background(LocalPal.current.track), contentAlignment = Alignment.Center) { AppIcon(Ic.Plus, null, size = 24.dp) }
        }
      }
      Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (row in cells.chunked(n)) Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
          row.forEach { it(Modifier.weight(1f).fillMaxHeight()) }
          repeat(n - row.size) { Spacer(Modifier.weight(1f)) }
        }
      }
    }
  }
}

/** on = null 是按钮（其他系统），不是单选的一项 */
@Composable
private fun SystemTile(title: String, sub: String, on: Boolean?, onClick: () -> Unit, modifier: Modifier, icon: @Composable () -> Unit) {
  val p = LocalPal.current
  val shape = RoundedCornerShape(20.dp)
  Column(
    modifier.heightIn(min = 118.dp).tap(onClick, role = if (on == null) Role.Button else Role.RadioButton, ring = 20.dp).semantics { if (on != null) selected = on }
      .then(if (on == true) Modifier.border(2.dp, p.accent, shape) else Modifier).padding(horizontal = 4.dp, vertical = 10.dp),
    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
  ) {
    icon()
    Txt(title, Ty.Tag, if (on == true) p.accentText else p.ink, Modifier.padding(top = 6.dp), align = TextAlign.Center)
    Txt(sub, Ty.Tiny, p.grey, align = TextAlign.Center)
  }
}

/** 正在下、正在导入的系统：选系统的时候看得到进度 */
@Composable
private fun OtherSystemNow() {
  val g = engine.gsi
  val x = g.entry
  if (x != null) GlassGroup {
    GlassRow(
      stringResource(R.string.phone_new_downloading, x.title()), value = if (g.total > 0) "${(g.done * 100 / g.total).coerceIn(0, 100)}%" else null, lead = { VersionTile(x.android, 36.dp) },
      onClick = { AppState.go(Route.DownloadSystem) },
    )
  } else if (engine.importingSys) GlassGroup { GlassRow(stringResource(R.string.phone_said_importing), tile = Tile(Ic.Upload, TileColor.Blue), onClick = ::importFile) }
}

// ---------------- 内存、处理器 ----------------

@Composable
private fun PowerCard(f: NewFacts) {
  val d = AppState.draft
  val auto = f.auto[d.system] ?: f.auto.values.first()
  GlassCard(gap = 8.dp) {
    val mem = memPicks(f.totalMb, d.memMb, auto.toInt()).map { it.first }
    SegHead(stringResource(R.string.phone_mem), stringResource(R.string.phone_new_mem_auto, VmStore.memText(auto)), onClick = { AppState.sheet = memSheet(f.totalMb, auto) })
    Seg(mem.map { if (it == 0) stringResource(R.string.phone_hz_auto) else VmStore.memText(it.toLong()) }, mem.indexOf(d.memMb), { d.memMb = mem[it] }, label = stringResource(R.string.phone_mem))
    memNote(d.memMb, auto, f.totalMb, f.systems.firstOrNull { it.key == d.system }?.maker == true)?.let { Txt(stringResource(it), Ty.Sub, LocalPal.current.grey) }
    val cpus = cpuPicks(f.maxCpus, f.cores, d.cpus).map { it.first }
    SegHead(stringResource(R.string.phone_cpu), stringResource(R.string.phone_new_cores, f.cores), Modifier.padding(top = 10.dp))
    Seg(cpus.map { stringResource(R.string.phone_cores, it) }, cpus.indexOf(d.cpus), { d.cpus = cpus[it] }, label = stringResource(R.string.phone_cpu))
  }
}

/** 给得太多、太少时写一句；正常是 null。mb = 0 是自动：给多少是按手机算好的，只说不够用 */
private fun memNote(mb: Int, auto: Long, total: Long, maker: Boolean): Int? = when {
  mb == 0 -> if (maker && auto < VmStore.MAKER_MEM_MB) R.string.phone_new_mem_slow else null
  mb > total * 0.55 -> R.string.phone_new_mem_kill
  mb > total * 0.45 -> R.string.phone_new_mem_tight
  maker && mb < VmStore.MAKER_MEM_MB -> R.string.phone_new_mem_slow
  else -> null
}

/** 几档之外的内存：每 512 MB 一档，选了就收起 */
private fun memSheet(total: Long, auto: Long) = SheetSpec(Words.get(R.string.phone_mem)) { close ->
  val d = AppState.draft
  val top = maxOf(3072L, (total - 3072) / 512 * 512).toInt()
  for (mb in listOf(0) + (VmStore.MIN_MEM_MB..top step 512)) PickRow(
    if (mb == 0) stringResource(R.string.phone_new_mem_auto, VmStore.memText(auto)) else VmStore.memText(mb.toLong()), d.memMb == mb, {
      d.memMb = mb
      close()
    }, sub = memNote(mb, auto, total, false)?.let { stringResource(it) },
  )
}

/** onClick 不为空：整行能点，右边多个箭头 */
@Composable
private fun SegHead(title: String, right: String?, modifier: Modifier = Modifier, onClick: (() -> Unit)? = null) = Row(
  (if (onClick != null) Modifier.heightIn(min = Dim.Touch).tap(onClick) else modifier).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
) {
  val big = bigText()  // 字大：右边的挪到下面一行
  Column(Modifier.weight(1f)) {
    Txt(title, Ty.Row)
    if (big && right != null) Txt(right, Ty.Sub, LocalPal.current.grey)
  }
  if (!big && right != null) Txt(right, Ty.Sub, LocalPal.current.grey)
  if (onClick != null) AppIcon(Ic.Chevron, null, LocalPal.current.grey, 14.dp)
}

// ---------------- 屏幕、Root、机型、联网、复制 ----------------

@Composable
private fun RestSection(f: NewFacts) {
  val d = AppState.draft
  val src = d.cloneFrom?.let { store.find(it) }
  val vms = store.list()
  val none = vms.isNotEmpty() && vms.all { engine.isRunning(it) }  // 只有一台、又开着：没有能复制的
  Column(verticalArrangement = Arrangement.spacedBy(Dim.Gap)) {
    if (d.cloneFrom == null) GlassGroup {
      val plain = VmStore.isFollow(d.res) && d.res == VmStore.RES_FOLLOW && d.dpi == 0 && d.refresh == 0
      GlassRow(stringResource(R.string.phone_new_screen), sub = stringResource(R.string.phone_new_screen_sub), value = stringResource(if (plain) R.string.phone_hz_auto else R.string.phone_new_custom), onClick = { AppState.sheet = screenSheet() })
      val root = ROOT_KEYS.indexOf(d.root).coerceAtLeast(0)
      GlassRow(stringResource(R.string.phone_root), sub = if (f.roots[root]) null else stringResource(R.string.phone_new_root_gone), value = rootTitle(ROOT_KEYS[root]), onClick = { AppState.sheet = rootSheet(f) })
      GlassRow(stringResource(R.string.phone_new_model), value = DeviceModels.find(d.model)?.title ?: stringResource(R.string.phone_model_same), onClick = { chooseDraftModel(d) })
      SwitchRow(stringResource(R.string.phone_new_net), d.net, { d.net = it })
    }
    GlassGroup {
      if (vms.isNotEmpty()) GlassRow(
        stringResource(R.string.phone_new_clone), value = src?.let { sayName(it.name) } ?: if (none) stringResource(R.string.phone_running) else null, enabled = !none || src != null, onClick = { pickClone(f) },
      )
      GlassRow(stringResource(R.string.phone_hello_backup), onClick = { AppState.go(Route.ImportBackup) })
    }
  }
}

private fun copyName(id: String): String? = store.find(id)?.let { Words.get(R.string.phone_new_copy_name, it.name) }

/** 选要复制的那台：系统、设置、装好的应用和数据都一样（Draft.cloneFrom + 名字加「副本」）。开着的不能复制 */
private fun pickClone(f: NewFacts) {
  AppState.sheet = SheetSpec(Words.get(R.string.phone_new_clone)) { close ->
    val d = AppState.draft
    for (v in store.list()) {
      val on = engine.isRunning(v)
      PickRow(v.name, d.cloneFrom == v.id, {
        d.cloneFrom = v.id
        d.name = store.freeName(Words.get(R.string.phone_new_copy_name, v.name))
        close()
      }, sub = if (on) stringResource(R.string.phone_new_clone_on, v.name) else f.sizes[v.id]?.let { VmStore.sizeText(it) }, enabled = !on)
    }
    if (d.cloneFrom != null) PickRow(stringResource(R.string.phone_new_clone_off), false, {
      pickSystem(d.system)
      close()
    })
  }
}

@Composable
private fun CloneCard() {
  val name = AppState.draft.cloneFrom?.let { store.find(it)?.name }
  Notice(
    if (name != null) stringResource(R.string.phone_job_clone, name) else stringResource(R.string.phone_new_clone_gone), if (name != null) stringResource(R.string.phone_new_clone_sub) else null, Ic.Copy,
    actions = listOf(stringResource(R.string.phone_new_clone_off) to { pickSystem(AppState.draft.system) }),
  )
}

/** 刷新率、画面大小和清晰度、显示大小 */
private fun screenSheet() = SheetSpec(Words.get(R.string.phone_new_screen)) { _ ->
  val d = AppState.draft
  val auto = stringResource(R.string.phone_hz_auto)
  // 这台还没建：借一份不存盘的设置去问引擎能选哪些
  val v = rememberOff<RefreshRate.View?>(null, d.system) { engine.refreshView(VmConfig("new", File(store.root, "new")).also { it.system = d.system; it.refresh = d.refresh }) }
  Column(Modifier.padding(horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
    if (v != null) {
      val only = v.how == RefreshRate.GUEST || v.how == RefreshRate.OLD
      val hz = if (only) listOf(RefreshRate.BASE) else (listOf(0) + v.choices.toList() + d.refresh).distinct()
      SegHead(stringResource(R.string.phone_hz), null)
      Seg(hz.map { if (it == 0) auto else "$it" }, if (only) 0 else hz.indexOf(d.refresh), { d.refresh = hz[it] }, enabled = !only, label = stringResource(R.string.phone_hz))
      if (only) Txt(stringResource(if (v.how == RefreshRate.OLD) R.string.phone_hz_old else if (v.needFast) R.string.phone_hz_safe else R.string.phone_hz_guest), Ty.Sub, LocalPal.current.grey)
    }
    val follow = VmStore.isFollow(d.res)
    val res = { to: Int -> pickRes(d.res, to, { d.res = it }, { d.dpi = it }) }
    SegHead(stringResource(R.string.phone_new_size), VmStore.sizeOf(d.res).let { "${it[0]}×${it[1]}" }, Modifier.padding(top = 12.dp))
    val sizes = listOf(stringResource(R.string.phone_new_follow), "720p", "1080p", stringResource(R.string.phone_new_long))
    Seg(sizes, if (follow) 0 else d.res + 1, { res(if (it == 0) VmStore.followRes(VmStore.followQuality(d.res)) else it - 1) }, label = stringResource(R.string.phone_new_size))
    if (follow) {
      SegHead(stringResource(R.string.phone_new_sharp), null, Modifier.padding(top = 12.dp))
      Seg(listOf(R.string.phone_new_q_save, R.string.phone_new_q_std, R.string.phone_new_q_high, R.string.phone_new_q_native).map { stringResource(it) }, VmStore.followQuality(d.res), { res(VmStore.followRes(it)) }, label = stringResource(R.string.phone_new_sharp))
    }
    val dpi = (VmStore.DPIS.toList() + d.dpi).distinct()
    SegHead(stringResource(R.string.phone_new_dpi), stringResource(R.string.phone_new_dpi_auto, VmStore.autoDpiForRes(d.res)), Modifier.padding(top = 12.dp))
    Seg(dpi.map { if (it == 0) auto else "$it" }, dpi.indexOf(d.dpi), { d.dpi = dpi[it] }, label = stringResource(R.string.phone_new_dpi))
    Txt(stringResource(R.string.phone_new_reopen), Ty.Sub, LocalPal.current.grey, Modifier.padding(top = 4.dp))
  }
}

private fun rootSheet(f: NewFacts) = SheetSpec("Root") { close ->
  ROOT_KEYS.forEachIndexed { i, k ->
    PickRow(rootTitle(k), AppState.draft.root == k, {
      AppState.draft.root = k
      close()
    }, sub = if (f.roots[i]) null else stringResource(R.string.phone_new_root_gone), enabled = f.roots[i])
  }
}

// ---------------- 创建 ----------------

/** 后台线程调：现在建放不放得下；放不下是原因 */
private fun spaceProblem(cloneFrom: String?, system: String): String? {
  val src = cloneFrom?.let { store.find(it) }
  if (src != null) return VmStore.noSpace(store.root, SnapshotStore.need(src.dir))
  if (!store.image.ready() && store.needsStock(system)) return VmEngine.imageSpace(engine.imageFree(), store.image.downloaded())
  return VmStore.noSpace(store.root, 0)
}

/** 「创建并开机」+ 下面一句：为什么还不能建 / 建好后会怎样 */
@Composable
private fun CreatePart() {
  val d = AppState.draft
  val e = engine
  val src = d.cloneFrom?.let { store.find(it) }
  // 选好的系统、要复制的那台可能在别处被删了：别悄悄建成一台原版
  val gone = rememberOff(false, d.system, e.gsi.doneId, e.importingSys) { d.system.startsWith("gsi") && store.gsis().none { VmConfig.gsi(it.id()) == d.system } }
  val space = rememberOff<String?>(null, d.cloneFrom, d.system, e.downloading, e.importingSys, e.job == null) { spaceProblem(d.cloneFrom, d.system) }
  val on = if (e.running()) e.current else null
  val why = when {
    d.cloneFrom != null && src == null -> stringResource(R.string.phone_new_clone_gone)
    src != null && e.isRunning(src) -> stringResource(R.string.phone_new_clone_on, src.name)
    d.cloneFrom == null && gone -> stringResource(R.string.phone_new_sys_gone)
    e.importingSys -> stringResource(R.string.phone_said_importing)
    e.job != null -> jobText(e.job)
    space != null -> said(space, R.string.phone_tr_full)
    else -> null
  }
  Column(Modifier.padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
    MainButton(
      stringResource(if (src != null) if (on == null) R.string.phone_new_copy else R.string.phone_new_copy_only else if (on == null) R.string.phone_new_create else R.string.phone_new_create_only),
      {
        if (d.name.isBlank()) d.name = store.freeName(Words.get(R.string.phone_default_name))
        Setup.beginNew()
      },
      Modifier.fillMaxWidth(), enabled = why == null,
    )
    NoteText(why ?: if (on != null) stringResource(R.string.phone_new_after, on.name) else stringResource(R.string.phone_new_note), center = true)
  }
}
