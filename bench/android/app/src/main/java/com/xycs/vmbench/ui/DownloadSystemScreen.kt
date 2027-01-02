package com.xycs.vmbench

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

// 下载系统（样稿 GDown）：谷歌套件的分段、正在下载的、Android 官方版一版一格、第三方的清单（GsiCatalog）→ 一份的详情（样稿 GSys）→ 下载 + 导入（GsiDownloads）。
// 入口：系统页的「下载系统」「全部」、新建页的「其他系统」、导入页、首页（有下载时）。

private val gsi: GsiDownloads get() = engine.gsi

private fun catalog() = GsiCatalog.get(store.ctx)

/** 清单（第一次要读 assets，在后台读）；还没读好是 null */
@Composable
private fun rememberCatalog(): GsiCatalog? = rememberOff(GsiCatalog.inst, Unit) { catalog() }

@Composable
internal fun bootLabel(b: GsiCatalog.Boot): String = stringResource(
  when (b) {
    GsiCatalog.Boot.OK -> R.string.system_boot_ok
    GsiCatalog.Boot.UNTESTED -> R.string.system_boot_maybe
    GsiCatalog.Boot.NO -> R.string.system_boot_no
  },
)

/** 清单里的显示方式留在页面外面：点进一份再回来还是原来那样 */
private object GsiListUi {
  var gms by mutableStateOf(false)
  var older by mutableStateOf(false)
  var third by mutableStateOf(false)
}

// ---------------- 清单 ----------------

@Composable
fun DownloadSystemScreen() {
  val c = rememberCatalog()
  // 哪几份已经在手机上了（清单里的编号 → 导入后的编号）：导入、删除之后重算
  val key by remember { derivedStateOf { AppState.tick; engine.gsi.doneId to engine.importingSys } }
  val here = rememberOff(emptyMap<String, String>(), key) {
    val l = store.gsis().map { it.id() to it.info() }
    catalog().let { it.entries + it.images }.mapNotNull { x -> l.firstOrNull { x.`is`(it.second) }?.let { x.id to it.first } }.toMap()
  }
  val now by remember { derivedStateOf { AppState.tick; engine.gsi.let { it.entry != null || it.doneEntry != null } } }
  SubPage(stringResource(R.string.system_get)) {
    if (c == null) return@SubPage
    if (c.entries.isEmpty()) {
      item("none") { WarnCard(stringResource(R.string.system_list_bad), stringResource(R.string.system_list_bad_sub)) }
      item("file") { LiveTick { ImportButton(stringResource(R.string.system_import_here)) } }
      return@SubPage
    }
    item("gms") { Seg(listOf(stringResource(R.string.system_apps_no), stringResource(R.string.system_apps_yes)), if (GsiListUi.gms) 1 else 0, { GsiListUi.gms = it == 1 }, label = stringResource(R.string.system_apps)) }
    if (now) item("now") { LiveTick { GsiNowCard() } }
    val shown = c.entries.filter { it.gms == GsiListUi.gms }
    val google = shown.filter { it.google() }
    // 每个安卓版本一格：能开机的最新一份；安卓 10 到 13 的 GSI 开不了机，用官方模拟器镜像
    val grid = google.filter { it.boot != GsiCatalog.Boot.NO }.distinctBy { it.android } + if (GsiListUi.gms) emptyList() else c.images
    val older = google - grid.toSet()
    item("google") { GroupLabel(stringResource(R.string.system_android)) }
    item("grid") { Versions(grid, here) }
    if (older.isNotEmpty()) item("older") {
      GlassGroup {
        MoreRow(stringResource(R.string.system_older), plural(R.plurals.system_n_items, older.size), GsiListUi.older) { GsiListUi.older = !GsiListUi.older }
        if (GsiListUi.older) for (x in older) EntryRow(x, here, sysName(x.name))
      }
    }
    val third = shown.filter { !it.google() }
    if (third.isNotEmpty()) {
      val top = third.filter { it.boot != GsiCatalog.Boot.NO }.distinctBy { it.source.id }
      val rest = third - top.toSet()
      val same = top.isNotEmpty() && top.all { it.boot == top[0].boot }
      item("third") { GroupLabel(stringResource(R.string.system_third_list), right = if (same) bootLabel(top[0].boot) else null) }
      item("third-list") {
        GlassGroup {
          for (x in top) EntryRow(x, here, x.source.name, state = !same)
          if (rest.isNotEmpty()) MoreRow(stringResource(R.string.base_more), plural(R.plurals.system_n_items, rest.size), GsiListUi.third) { GsiListUi.third = !GsiListUi.third }
          if (GsiListUi.third) for (x in rest) EntryRow(x, here, x.name)
        }
      }
    }
    item("file") { LiveTick { ImportButton(stringResource(R.string.system_import_here)) } }
    item("checked") { NoteText(stringResource(R.string.system_list_date, c.checked), center = true) }
  }
}

private fun open(x: GsiCatalog.Entry, here: Map<String, String>) = AppState.go(here[x.id]?.let { Route.SystemHere(it) } ?: Route.SystemInfo(x.id))

@Composable
private fun EntryRow(x: GsiCatalog.Entry, here: Map<String, String>, name: String, state: Boolean = true) = GlassRow(
  name, sub = stringResource(R.string.base_dot, "Android " + x.android, VmStore.sizeText(x.size)), lead = { VersionTile(x.android) },
  value = if (x.id in here) stringResource(R.string.system_installed) else if (state) bootLabel(x.boot) else null, onClick = { open(x, here) },
)

/** 一版一格，一行三个；字很大时两个 */
@Composable
private fun Versions(l: List<GsiCatalog.Entry>, here: Map<String, String>) {
  val n = if (bigText()) 2 else 3
  Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
    for (row in l.chunked(n)) Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
      for (x in row) LiveVersion(x, here, Modifier.weight(1f).fillMaxHeight())
      repeat(n - row.size) { Spacer(Modifier.weight(1f)) }
    }
  }
}

/** 正在下的那一格写百分比，只有它跟着走 */
@Composable
private fun LiveVersion(x: GsiCatalog.Entry, here: Map<String, String>, modifier: Modifier) {
  val pct by remember(x.id) {
    derivedStateOf {
      AppState.tick
      val g = gsi
      if (g.entry?.id != x.id) -1 else if (g.total > 0) (g.done * 100 / g.total).toInt().coerceIn(0, 100) else 0
    }
  }
  val p = LocalPal.current
  GlassCard(modifier.heightIn(min = 104.dp), pad = 0.dp, onClick = { open(x, here) }) {
    Column(Modifier.fillMaxWidth().padding(start = 6.dp, end = 6.dp, top = 13.dp, bottom = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
      Txt(x.android, Ty.H1, align = TextAlign.Center)
      if (pct >= 0) {
        Txt("$pct%", Ty.Sub, p.accentText)
        ProgressBar(pct / 100f, desc = stringResource(R.string.system_progress_x, sysName(x.title())), modifier = Modifier.padding(top = 8.dp, start = 18.dp, end = 18.dp))
      } else {
        Txt(VmStore.sizeText(x.size), Ty.Sub, p.grey, align = TextAlign.Center)
        val ready = x.id in here
        Txt(if (ready) stringResource(R.string.system_installed) else bootLabel(x.boot), Ty.Sub, if (!ready && x.boot == GsiCatalog.Boot.OK) p.green else p.grey, align = TextAlign.Center)
      }
    }
  }
}

// ---------------- 正在下的 / 刚下好的 ----------------

/** 卡片名字下面那行：「362 / 863 MB · 12.0 MB/s」「正在校验 40%」 */
@Composable
private fun gsiSub(g: GsiDownloads): String = when {
  g.cancelling() -> stringResource(R.string.system_cancelling)
  g.active && g.what == GsiDownloads.WAIT -> stringResource(R.string.system_wait_import)
  g.active && g.what != GsiDownloads.GET -> fetchStep(g.what, g.done, g.total)
  g.active -> fetchText(g.done, g.total, g.startedAt, g.startBytes)
  g.done > 0 -> stringResource(R.string.base_dot, stringResource(if (g.error == null || g.error == DownloadRetry.PAUSED) R.string.system_paused else R.string.system_stopped), haveText(g.done, g.total))
  else -> stringResource(R.string.base_dot, stringResource(R.string.system_not_got), VmStore.sizeText(g.entry!!.size))
}

/** 正在下 / 停在半路 / 刚下好的那一份；都没有就什么也不画，哪个页面都能放。onClick 是点卡片去哪 */
@Composable
internal fun GsiNowCard(modifier: Modifier = Modifier, onClick: (() -> Unit)? = null) {
  val g = gsi
  val x = g.entry
  val done = g.doneEntry
  if (x != null) {
    val paused = g.error == DownloadRetry.PAUSED
    FetchCard(
      x.android, sysName(x.title()), gsiSub(g), if (g.total > 0) (g.done.toFloat() / g.total).coerceIn(0f, 1f) else if (g.active) null else 0f, modifier,
      note = (if (g.cancelling()) null else if (g.active) g.note?.let { sayWhy(it, R.string.system_reconnect) } else if (paused) null else g.error?.let { sayWhy(it, R.string.system_err_get) }) ?: Make.note(x),
      onClick = onClick, onPause = if (!g.cancelling() && g.canPause()) ({ g.pause() }) else null, onGo = if (!g.active && !g.cancelling()) ({ startGsi(x) }) else null,
      onCancel = if (g.cancelling()) null else ({ cancelGsi(x) }),
    )
  } else if (done != null) GlassCard(modifier, gap = 14.dp) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
      VersionTile(done.android)
      Column(Modifier.weight(1f)) {
        Txt(sysName(done.title()), Ty.Row)
        Txt(stringResource(if (done.boot == GsiCatalog.Boot.NO) R.string.system_done_no else R.string.system_installed), Ty.Sub, LocalPal.current.grey)
      }
    }
    Two(bigText(), { m -> SmallButton(stringResource(R.string.base_got_it), { g.clearDone(); AppState.refresh() }, m) }, { m ->
      SmallButton(stringResource(R.string.system_new), { g.doneId?.let { Make.set(null); newVmWith(it) } }, m, main = true)
    })
  }
}

internal fun cancelGsi(x: GsiCatalog.Entry) {
  AppState.dialog = DialogSpec(
    Words.get(R.string.system_cancel_ask), Words.get(R.string.system_cancel_sub), Words.get(R.string.system_cancel_get), danger = true, cancel = Words.get(R.string.system_keep_get), onConfirm = {
      if (Make.id == x.id) Make.set(null)
      gsi.cancel()
    },
  )
}

/** 用这个系统新建：从新建页来的就回到那一页、替它选上，别的都留着；不然开一份新的 */
internal fun newVmWith(id: String) {
  gsi.clearDone()
  val i = AppState.stack.lastIndexOf(Route.NewSystem)
  if (i >= 0) while (AppState.stack.lastIndex > i) AppState.back()
  else {
    AppState.draft.reset(store)
    AppState.go(Route.NewSystem)
  }
  AppState.draft.cloneFrom = null
  AppState.draft.use(VmConfig.gsi(id), store)
}

// ---------------- 开始下载之前要说清楚的 ----------------

/** 开始 / 接着下：开不了机的、没连 Wi-Fi 的、会顶掉另一份的，先说清楚再下。make = 下好了要不要建一台（要的话去首页看进度）；null = 原来怎么定的还怎么定 */
internal fun startGsi(x: GsiCatalog.Entry, make: Boolean? = null) {
  gsi.cannotStart(x)?.let {
    AppState.host.toast(sayWhy(it))
    return
  }
  val go = {
    val why = gsi.start(x)
    if (why != null) AppState.host.toast(sayWhy(why))
    else {
      if (make != null || Make.id != x.id) Make.set(if (make == true) x.id else null)
      if (make == true) AppState.reset()
      if (store.prefs().getBoolean("notifyBoot", true)) AppState.host.requestNotifications()
    }
  }
  val old = gsi.entry
  val again = old?.id == x.id
  val left = x.size - if (again) gsi.done else 0
  val no = x.boot == GsiCatalog.Boot.NO && !again
  val warn = listOfNotNull(
    if (no) Words.get(R.string.system_no_base) + (catalog().instead(x)?.let { "\n" + Words.get(R.string.system_no_instead, sysName(it.title())) } ?: "") else null,
    if (left > 0 && !onWifi()) Words.get(R.string.system_mobile, VmStore.sizeText(left)) else null,
    if (old != null && !again) Words.get(R.string.system_drops, sysName(old.title()), VmStore.sizeText(gsi.done)) else null,
  )
  if (warn.isEmpty()) return go()
  AppState.confirm(Words.get(if (no) R.string.system_get_no_ask else if (again) R.string.system_go_ask else R.string.system_get_ask), warn.joinToString("\n"), Words.get(if (again) R.string.system_go else R.string.system_get_it)) { go() }
}

// ---------------- 一份系统的详情（还没安装） ----------------

@Composable
fun SystemInfoScreen(id: String) {
  val c = rememberCatalog()
  val x = remember(id, c) { c?.find(id) }
  if (x == null) return SubPage(stringResource(R.string.system_detail)) { if (c != null) item("gone") { EmptyState(Ic.Layers, stringResource(R.string.system_not_listed)) } }
  // 条款的勾：同意过的版本直接是勾上的
  var agree by remember(id) { mutableStateOf(gsi.agreed(x)) }
  val stock = rememberOff(true, AppState.tick) { store.image.ready() }
  val here = rememberGet(x)
  SubPage(stringResource(R.string.system_detail), head = false) {
    item("head") {
      Hero(
        sysName(x.name), stringResource(R.string.base_dot, if (x.google() || x.image()) stringResource(R.string.system_google) else x.source.name, "API " + x.api), { VersionTile(x.android, 88.dp) },
        { if (here?.here != null) StateChip(stringResource(R.string.system_installed)) else StateChip(bootLabel(x.boot), x.boot == GsiCatalog.Boot.OK) },
      )
    }
    item("size") {
      NumCells(listOf(
        VmStore.sizeText(x.size) to stringResource(R.string.system_cell_get), VmStore.sizeText(x.unpacked) to stringResource(R.string.system_cell_after),
        stringResource(if (x.gms) R.string.system_has else R.string.system_has_not) to stringResource(R.string.system_apps),
      ))
    }
    if (x.boot == GsiCatalog.Boot.NO) {
      item("why") { WarnCard(stringResource(R.string.system_boot_no), stringResource(R.string.system_no_base)) }
      val other = c!!.instead(x)
      if (other != null) item("instead") {
        GlassGroup { GlassRow(sysName(other.title()), sub = stringResource(R.string.base_dot, stringResource(R.string.system_official), VmStore.sizeText(other.size)), value = bootLabel(other.boot), lead = { VersionTile(other.android) }, onClick = { AppState.go(Route.SystemInfo(other.id)) }) }
      }
    }
    item("facts") { Facts(x) }
    if (x.terms != null) item("terms") { TermsCard(x, agree) { agree = it } } else if (!x.image()) item("site") {
      GlassGroup {
        GlassRow(stringResource(R.string.system_site), value = x.source.site.removePrefix("https://").substringBefore('/'), onClick = { AppState.host.openUrl(x.source.site) })
      }
    }
    item("do") { LiveTick { InfoButtons(x, agree, stock) } }
  }
}

/** 清单里写着的：构建号、日期、补丁 */
@Composable
internal fun Facts(x: GsiCatalog.Entry, apps: Boolean = false) = GlassGroup {
  GlassRow(stringResource(R.string.system_build), value = x.build)
  GlassRow(stringResource(R.string.system_date), value = x.date)
  GlassRow(stringResource(R.string.system_patch), value = x.patch)
  if (apps) GlassRow(stringResource(R.string.system_apps), value = stringResource(if (x.gms) R.string.system_has else R.string.system_has_not))
  if (x.image()) GlassRow(stringResource(R.string.system_no_gpu), value = stringResource(R.string.system_unsupported))
  if ("停更" in x.source.about) GlassRow(stringResource(R.string.system_project), value = stringResource(R.string.system_project_end))
}

/** Google 的许可条款：给原文的链接，自己打开了「同意」才能下 */
@Composable
private fun TermsCard(x: GsiCatalog.Entry, agree: Boolean, onChange: (Boolean) -> Unit) {
  val p = LocalPal.current
  val line = p.track
  GlassCard {
    val link = @Composable {
      Row(Modifier.heightIn(min = Dim.Touch).tap({ AppState.host.openUrl(x.terms!!) }, area = true), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Txt(stringResource(R.string.system_terms_open), Ty.Value, p.accentText)
        AppIcon(Ic.ExternalLink, null, p.accentText, 16.dp)
      }
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
      Txt(stringResource(R.string.system_terms), Ty.Row, modifier = Modifier.weight(1f))
      if (!bigText()) link()
    }
    if (bigText()) link()
    Column(Modifier.padding(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
      for (t in listOf(R.string.system_terms_1, R.string.system_terms_2, R.string.system_terms_3)) Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Dot(p.grey)
        Txt(stringResource(t), Ty.Value, p.grey, Modifier.weight(1f))
      }
    }
    Box(Modifier.fillMaxWidth().height(1.dp).drawBehind { drawRect(line) })
    SwitchRow(stringResource(R.string.system_terms_ok), agree, onChange)
  }
}

@Composable
private fun Dot(c: Color) = Box(Modifier.height(lineHeight(Ty.Value, 5.dp)).width(5.dp), contentAlignment = Alignment.Center) { Box(Modifier.size(5.dp).drawBehind { drawCircle(c) }) }

/** 最下面：装过的给「新建」，正在下的是下载卡，别的是下载的按钮 */
@Composable
private fun InfoButtons(x: GsiCatalog.Entry, agree: Boolean, stock: Boolean) {
  val g = gsi
  val f = rememberGet(x)
  Column(Modifier.padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
    if (f?.here != null) {
      MainButton(stringResource(R.string.system_new), { newVmWith(f.here) }, Modifier.fillMaxWidth())
      return@Column
    }
    if (g.entry?.id == x.id && (g.active || g.cancelling())) {
      GsiNowCard()
      return@Column
    }
    GetButtons(x, agree, f) {}
    if (!stock && !x.image()) NoteText(stringResource(R.string.system_needs_stock, VmStore.sizeText(AndroidImage.ZIP_SIZE)), center = true)
  }
}

// ---------------- 已安装的（样稿 GSysIn） ----------------

@Composable
fun SystemHereScreen(id: String) {
  val d = rememberLib()
  val c = rememberCatalog()
  val title = stringResource(R.string.system_detail)
  if (id == VmConfig.STOCK) {
    if (d != null && !d.ready) return StockScreen(d)
    SubPage(title, head = false) {
      if (d == null) return@SubPage
      item("head") { Hero(stringResource(R.string.system_stock), stringResource(R.string.base_dot, stringResource(R.string.system_google), "API 34"), { VersionTile("14", 88.dp) }, { StateChip(stringResource(R.string.system_installed)) }) }
      item("size") { HereCells(d.imageBytes, d.stockUsers.size, d.stockSnaps) }
      if (d.stockUsers.isNotEmpty()) item("users") { LiveTick { Users(d.stockUsers, "14") } }
      item("do") {
        Column(Modifier.padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
          MainButton(stringResource(R.string.system_new), { newVm() }, Modifier.fillMaxWidth())
          GlassButton(stringResource(R.string.system_again), { redownloadImageConfirm(d.imageBytes) }, Modifier.fillMaxWidth())
          NoteText(stringResource(if (d.pending) R.string.system_image_pending else R.string.system_stock_keep), center = true)
        }
      }
    }
    return
  }
  val g = d?.gsis?.firstOrNull { it.id == id }
  val x = remember(g?.entry, c) { g?.entry?.let { c?.find(it) } }
  SubPage(title, head = false) {
    if (d == null) return@SubPage
    if (g == null) {
      item("gone") { EmptyState(Ic.Layers, stringResource(R.string.system_gone)) }
      return@SubPage
    }
    item("head") {
      val from = if (x == null) stringResource(if (g.maker) R.string.system_maker else R.string.system_imported) else if (x.google() || x.image()) stringResource(R.string.system_google) else x.source.name
      val at = if (x != null) "API " + x.api else if (g.version != null) "Android " + g.version else null
      Hero(sysName(g.title), if (at == null) from else stringResource(R.string.base_dot, from, at), { VersionTile(g.version, 88.dp, g.maker) }, { StateChip(stringResource(R.string.system_installed)) })
    }
    item("size") { HereCells(g.bytes, g.users.size, g.snaps) }
    if (g.users.isNotEmpty()) item("users") { LiveTick { Users(g.users, g.version) } }
    if (x != null) item("facts") { Facts(x, apps = true) }
    if (g.parts > 0) item("parts") {
      GlassGroup {
        GlassRow(stringResource(R.string.system_c_parts), value = g.parts.toString())
        if (g.lost.isNotEmpty()) GlassRow(stringResource(R.string.system_parts_lost), sub = g.lost.joinToString(", "), value = g.lost.size.toString())
      }
    }
    item("do") {
      Column(Modifier.padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        MainButton(stringResource(R.string.system_new), { newVmWith(g.id) }, Modifier.fillMaxWidth())
        GlassButton(stringResource(R.string.system_delete), { confirmDeleteGsi(g) { AppState.backFrom(Route.SystemHere(id)) } }, Modifier.fillMaxWidth(), red = true)
        val note = deleteNote(g.users.map { it.second }, g.snaps)
        if (note != null) NoteText(note, center = true)
        if (!g.whole) NoteText(stringResource(R.string.system_parts_again), center = true)
      }
    }
  }
}

@Composable
private fun HereCells(bytes: Long, vms: Int, snaps: Int) = NumCells(listOf(
  VmStore.sizeText(bytes) to stringResource(R.string.system_cell_used), plural(R.plurals.system_cell_vms, vms) to stringResource(R.string.system_cell_users),
  plural(R.plurals.system_cell_snaps, snaps) to stringResource(R.string.system_cell_snap),
))

/** 在用这个系统的虚拟机，点了去那一台 */
@Composable
private fun Users(l: List<Pair<String, String>>, version: String?) = GlassGroup {
  for ((id, name) in l) GlassRow(
    name, value = if (engine.current?.id == id && engine.running()) stringResource(R.string.phone_running) else null, lead = { WallAvatar(id, version) },
    onClick = { if (store.find(id) != null) AppState.go(Route.Detail(id)) },
  )
}

/** Android 14 原版还没下载 */
@Composable
private fun StockScreen(d: LibData) {
  val busy by remember { derivedStateOf { AppState.tick; imageNow() } }
  SubPage(stringResource(R.string.system_detail), head = false) {
    item("head") { Hero(stringResource(R.string.system_stock), stringResource(R.string.base_dot, stringResource(R.string.system_google), "API 34"), { VersionTile("14", 88.dp) }, { StateChip(bootLabel(GsiCatalog.Boot.OK)) }) }
    item("size") { NumCells(listOf(VmStore.sizeText(AndroidImage.ZIP_SIZE) to stringResource(R.string.system_cell_get), stringResource(R.string.system_has_not) to stringResource(R.string.system_apps))) }
    item("do") { LiveTick { if (busy) ImageNowCard(d.ready, Modifier.padding(top = 4.dp)) else if (d.pending) NoteText(stringResource(R.string.system_image_pending), center = true) else StockButtons() } }
  }
}
