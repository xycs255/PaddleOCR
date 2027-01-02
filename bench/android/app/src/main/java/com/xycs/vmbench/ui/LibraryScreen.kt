package com.xycs.vmbench

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

// 系统（导航页，样稿 GLib）：下载、导入两张大卡，正在下载的，已安装的（占多大、谁在用），可下载的。
// 列表在后台算（目录要走一遍），下载开始 / 结束、导入完才重算；每秒都变的只有正在下载的那张卡，单独包在 LiveTick 里。

/** 装好的一个系统。version = 安卓版本，说不准是 null；users = 在用它的几台（编号 to 名字）；entry = 清单里是哪一份 */
internal class GsiEntry(
  val id: String, val title: String, val bytes: Long, val snaps: Int, val version: String? = null, val maker: Boolean = false, val users: List<Pair<String, String>> = emptyList(), val entry: String? = null,
  /** 厂商的：一共留下几个分区、哪些没留成、是不是全留了（v188 以前导入的没有） */
  val parts: Int = 0, val lost: List<String> = emptyList(), val whole: Boolean = true,
)

/** 「可下载」里的一行 */
internal class CatalogRow(val id: String, val version: String, val title: String, val official: Boolean, val size: Long, val boot: GsiCatalog.Boot)

internal class LibData(
  val ready: Boolean, val pending: Boolean, val imageBytes: Long, val stockUsers: List<Pair<String, String>>, val stockSnaps: Int, val gsis: List<GsiEntry>, val more: List<CatalogRow>,
) {
  val total get() = (if (ready) imageBytes else 0L) + gsis.sumOf { it.bytes }
}

/** 上次算好的：再进来先画它，不闪一下空的 */
internal var lastLib: LibData? = null

private val ANDROID_N = Regex("Android (\\d+L?)")

/** 导入的系统是安卓几：清单里的准；自己导入的看文件名里有没有写「Android 15」，再看它自己写的 API */
internal fun versionOf(x: GsiCatalog.Entry?, title: String, api: Int = 0): String? =
  x?.android ?: ANDROID_N.find(title)?.groupValues?.get(1) ?: when {
    api >= 33 -> (api - 20).toString()
    api == 32 -> "12L"
    api in 29..31 -> (api - 19).toString()
    else -> null
  }

private fun official(x: GsiCatalog.Entry) = x.google() || x.image()

/** 系统页里先列几份：官方的每个安卓版本一份、能开机的，再加两家第三方的；装好了的、正在下的不列。14 已经有原版了 */
internal fun suggested(c: GsiCatalog, skip: Set<String>): List<CatalogRow> {
  val own = (c.entries.filter { it.google() && !it.gms } + c.images).filter { it.boot == GsiCatalog.Boot.OK && it.android != "14" }
    .distinctBy { it.android }.filter { it.id !in skip }.take(4)
  val third = c.entries.filter { !it.google() && it.boot != GsiCatalog.Boot.NO }.distinctBy { it.source.id }.filter { it.id !in skip }.take(2)
  return (own + third).map { CatalogRow(it.id, it.android, it.title(), official(it), it.size, it.boot) }
}

/** 后台线程调：装好的系统占多大、谁在用，还能下什么 */
internal fun loadLib(): LibData {
  val c = GsiCatalog.get(store.ctx)
  val vms = store.list()
  val list = store.gsis().map { g ->
    val info = g.info()
    val rom = g.rom()
    val x = (c.entries + c.images).firstOrNull { it.`is`(info) }
    GsiEntry(g.id(), g.title(), VmStore.usedBytes(g.dir), store.snapshotsOf(g), versionOf(x, g.title(), g.api()), g.maker(), vms.filter { it.system == VmConfig.gsi(g.id()) }.map { it.id to it.name }, x?.id,
      rom?.let { it.names().size + it.keptNames().size } ?: 0, rom?.lostParts()?.keys?.toList().orEmpty(), rom == null || rom.keeps() == "all")
  }
  val skip = list.mapNotNull { it.entry }.toMutableSet()
  engine.gsi.entry?.let { skip += it.id }
  val stock = vms.filter { !it.isGsi() }
  val snaps = vms.sumOf { v -> SnapshotStore.list(v).count { it.system == VmConfig.STOCK } }
  return LibData(store.image.ready(), store.image.pending(), store.image.usedBytes(), stock.map { it.id to it.name }, snaps, list, suggested(c, skip)).also { lastLib = it }
}

/** 装好的系统；下载、导入、换系统以后重算 */
@Composable
internal fun rememberLib(rev: Int = 0): LibData? {
  // 什么时候要重算：这几样变了才算，下载走了多少不算
  val key by remember {
    derivedStateOf {
      AppState.tick
      val e = engine
      listOf(e.downloading, e.importingSys, e.gsi.doneId, e.gsi.entry?.id, e.job == null, e.running(), store.list().map { it.name + it.system })
    }
  }
  return rememberOff(lastLib, rev, key) { loadLib() }
}

@Composable
fun LibraryScreen() {
  val d = rememberLib()
  val image by remember { derivedStateOf { AppState.tick; imageNow() } }
  val gsi by remember { derivedStateOf { AppState.tick; engine.gsi.let { it.entry != null || it.doneEntry != null } } }
  TabPage(stringResource(R.string.base_tab_system)) {
    item("import") { LiveTick { TopCards() } }
    if (image) item("image") { LiveTick { ImageNowCard(d?.ready == true, Modifier) } }
    if (d?.pending == true) item("pending") { NoteText(stringResource(R.string.system_image_pending)) }
    if (gsi) item("now") { LiveTick { GsiNowCard() } }
    if (d != null && (d.ready || d.gsis.isNotEmpty())) {
      item("here") { GroupLabel(stringResource(R.string.system_installed), right = plural(R.plurals.system_n_items, d.gsis.size + if (d.ready) 1 else 0)) }
      item("installed") { Installed(d) }
    }
    if (d != null) {
      item("can") { GroupLabel(stringResource(R.string.system_can_get), right = stringResource(R.string.base_all), onRight = { AppState.go(Route.DownloadSystem) }) }
      if (d.more.isNotEmpty() || !d.ready && !d.pending && !image) item("more") {
        GlassGroup {
          if (!d.ready && !d.pending && !image) StockGetRow()
          for (x in d.more) CatalogRowItem(x)
        }
      }
    }
  }
}

@Composable
internal fun plural(id: Int, n: Int): String = androidx.compose.ui.res.pluralStringResource(id, n, n)

// ---------------- 下载、导入 ----------------

/** 两张大卡。正在导入、有结果还没看过时，写在「导入文件」下面，点了去看 */
@Composable
private fun TopCards() {
  val e = engine
  val busy = Importing.busy()
  val theirs = !busy && e.importingSys  // 下载好的系统在自己装
  val seen = if (busy) null else Importing.unseen()
  val sub = when {
    busy -> importLabel()
    theirs -> stringResource(R.string.system_installing)
    seen == ImportStep.READY -> stringResource(R.string.system_import_ready)
    seen == ImportStep.COPY -> stringResource(R.string.system_import_copy)
    seen == ImportStep.DONE -> stringResource(R.string.system_import_done)
    seen == ImportStep.BAD -> stringResource(R.string.system_import_bad)
    else -> stringResource(R.string.system_import_kinds)
  }
  // 两张一样高
  Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
    val m = Modifier.weight(1f).fillMaxHeight()
    BigCard(Tile(Ic.Download, TileColor.Blue), stringResource(R.string.system_get), "Android 10–17", m) { AppState.go(Route.DownloadSystem) }
    BigCard(Tile(Ic.Document, TileColor.Purple), stringResource(R.string.system_import), sub, m, enabled = !theirs) { if (busy || seen != null) toImport() else importFile() }
  }
}

@Composable
private fun BigCard(t: Tile, title: String, sub: String, modifier: Modifier, enabled: Boolean = true, onClick: () -> Unit) {
  GlassCard(modifier.heightIn(min = 112.dp), onClick = if (enabled) onClick else null) {
    TileBox(t, 38.dp)
    Spacer(Modifier.height(14.dp))
    Txt(title, Ty.Row, maxLines = 2)
    Txt(sub, Ty.Sub, LocalPal.current.grey)
  }
}

// ---------------- 已安装 ----------------

/** 「主力机」「2 台虚拟机」「未使用」 */
internal fun usedBy(names: List<String>): String = when (names.size) {
  0 -> Words.get(R.string.system_unused)
  1 -> names[0]
  else -> Words.count(R.plurals.system_n_vms, names.size, names.size)
}

@Composable
private fun usersText(l: List<Pair<String, String>>): String = usedBy(l.map { it.second })

private val BAR = mapOf("17" to 0xFF2F6BF0, "16" to 0xFF6A4DE6, "15" to 0xFF148A92, "14" to 0xFF128A4C, "13" to 0xFF4457CF)

private fun barColor(version: String?, maker: Boolean) = androidx.compose.ui.graphics.Color(if (maker) 0xFFC9507F else BAR[version] ?: 0xFF65708A)

@Composable
private fun Installed(d: LibData) {
  val p = LocalPal.current
  val parts = (d.gsis.map { Part(it.title, it.bytes, barColor(it.version, it.maker)) } + if (d.ready) listOf(Part("14", d.imageBytes, barColor("14", false))) else emptyList()).sortedByDescending { it.value }
  GlassGroup {
    Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Txt(stringResource(R.string.system_space), Ty.Value, p.grey, Modifier.weight(1f))
        Txt(VmStore.sizeText(d.total), Ty.Card)
      }
      StackBar(parts, height = 10.dp)
    }
    for (g in d.gsis) GlassRow(
      sysName(g.title), sub = stringResource(R.string.base_dot, usersText(g.users), VmStore.sizeText(g.bytes)), lead = { VersionTile(g.version, maker = g.maker) },
      onClick = { AppState.go(Route.SystemHere(g.id)) },
    )
    if (d.ready) GlassRow(
      stringResource(R.string.system_stock), sub = stringResource(R.string.base_dot, usersText(d.stockUsers), VmStore.sizeText(d.imageBytes)), lead = { VersionTile("14") },
      onClick = { AppState.go(Route.SystemHere(VmConfig.STOCK)) },
    )
  }
}

// ---------------- 正在下载 Android 14 原版 ----------------

/** 系统镜像正在下 / 停在半路 */
internal fun imageNow(): Boolean = engine.let { it.downloading || it.dlError != null || it.dlDone > 0 }

/**
 * 系统镜像（Android 14 原版）正在下 / 停在半路的那张卡；没在下就不画（always = 还没开始也画，新建走到一半时）。ready = 旧的还在用。
 * note 是没出错、没在等网络时写的那句
 */
@Composable
internal fun ImageNowCard(ready: Boolean, modifier: Modifier, always: Boolean = false, note: String? = null, onClick: (() -> Unit)? = null) {
  val e = engine
  if (!always && !imageNow()) return
  val err = e.dlError
  val total = if (e.dlTotal > 0) e.dlTotal else AndroidImage.ZIP_SIZE
  val calm = err == null || err == DownloadRetry.PAUSED
  FetchCard(
    "14", stringResource(R.string.system_stock),
    when {
      e.downloading && !e.canPause() -> fetchStep(e.dlWhat, e.dlDone, e.dlTotal)
      e.downloading -> fetchText(e.dlDone, total, e.dlStartedAt, e.dlStartBytes)
      calm && e.dlDone <= 0 -> stringResource(R.string.base_dot, stringResource(R.string.system_not_got), VmStore.sizeText(total))
      else -> stringResource(R.string.base_dot, stringResource(if (calm) R.string.system_paused else R.string.system_stopped), haveText(e.dlDone, total))
    },
    if (e.downloading && e.dlTotal <= 0) null else (e.dlDone.toFloat() / total).coerceIn(0f, 1f), modifier,
    note = if (e.downloading && e.dlNote != null) sayWhy(e.dlNote, R.string.system_reconnect) else if (!e.downloading && !calm) sayWhy(err!!, R.string.system_err_get)
    else note ?: Make.stockNote() ?: if (ready) stringResource(R.string.system_image_old) else null,
    onClick = onClick, onPause = if (e.canPause()) ({ e.pauseDownload() }) else null, onGo = if (!e.downloading) ({ e.install() }) else null, onCancel = { cancelImageConfirm() },
  )
}

/** 取消下载系统镜像（首页、系统页、正在创建页都是它）：下了一半的删掉；有一台排着等它的，也不建了，先说清楚。after 在开始取消以后调 */
internal fun cancelImageConfirm(after: () -> Unit = {}) {
  val also = Setup.waitsForImage()
  AppState.dialog = DialogSpec(
    Words.get(R.string.system_cancel_ask), if (also && !store.image.ready()) Words.get(R.string.system_cancel_also, Setup.pendingName) else Words.get(R.string.system_cancel_sub),
    Words.get(R.string.system_cancel_get), danger = true, cancel = Words.get(R.string.system_keep_get),
    onConfirm = {
      engine.cancelDownload()
      if (also) Setup.clearPending()
      after()
    },
  )
}

// ---------------- 可下载 ----------------

/** 还没下载的 Android 14 原版 */
@Composable
internal fun StockGetRow() = GlassRow(
  stringResource(R.string.system_stock), sub = stringResource(R.string.base_dot, stringResource(R.string.system_official), VmStore.sizeText(AndroidImage.ZIP_SIZE)), value = bootLabel(GsiCatalog.Boot.OK), lead = { VersionTile("14") },
  onClick = { AppState.go(Route.SystemHere(VmConfig.STOCK)) },
)

/** 可以下载的一份：点开看说明，再决定下不下 */
@Composable
internal fun CatalogRowItem(x: CatalogRow) = GlassRow(
  sysName(x.title), sub = stringResource(R.string.base_dot, stringResource(if (x.official) R.string.system_official else R.string.system_third), VmStore.sizeText(x.size)), value = bootLabel(x.boot),
  lead = { VersionTile(x.version) }, onClick = { AppState.go(Route.SystemInfo(x.id)) },
)

// ---------------- 删除、重新下载 ----------------

/** 删除导入的系统：开着虚拟机时不让删；有几台在用要说清楚（删了它们就开不了机）。在用台数用列表里已经算好的，查找和删文件都在后台做 */
internal fun confirmDeleteGsi(entry: GsiEntry, done: () -> Unit) {
  val id = entry.id
  fun refuse(): Boolean {
    // 复制、恢复快照、导入备份做到一半时可能正要用它
    val why = when {
      engine.running() || engine.busy -> Words.get(R.string.system_off_to_delete)
      engine.job != null -> Words.get(R.string.system_busy_job, jobName(engine.job!!))
      else -> return false
    }
    AppState.host.toast(why)
    return true
  }
  if (refuse()) return
  AppState.confirm(Words.get(R.string.system_delete_ask, sysName(entry.title)), deleteNote(entry.users.map { it.second }, entry.snaps), Words.get(R.string.base_delete), danger = true) {
    if (refuse()) return@confirm
    Thread({
      store.deleteGsi(id)
      store.relinkGsis()  // 同一个系统导入过两份的，直接改用另一份
      android.os.Handler(android.os.Looper.getMainLooper()).post {
        if (engine.gsi.doneId == id) engine.gsi.clearDone()
        if (engine.romImport.doneId == id) engine.romImport.doneId = null
        Importing.forget(id)
        lastLib = null
        AppState.refresh()
        done()
      }
    }, "gsi-delete").start()
  }
}

/** 「删除后主力机无法开机，数据保留」；没人用、没有快照是 null */
internal fun deleteNote(users: List<String>, snaps: Int): String? {
  val a = when (users.size) {
    0 -> null
    1 -> Words.get(R.string.system_delete_one, users[0])
    else -> Words.count(R.plurals.system_delete_many, users.size, users.size)
  }
  val b = if (snaps > 0) Words.count(R.plurals.system_delete_snaps, snaps, snaps) else null
  return if (a != null && b != null) a + "\n" + b else a ?: b
}

/** 重新下载系统镜像（系统详情、存储页都从这里进）：进「准备」页重新下，新的全好了才换掉现在的。bytes = 现在占的大小 */
internal fun redownloadImageConfirm(bytes: Long) {
  if (engine.downloading || engine.gsi.active) {
    AppState.host.toast(Words.get(R.string.system_downloading))
    return
  }
  if (store.image.pending()) {
    AppState.host.toast(Words.get(R.string.system_image_pending))
    return
  }
  val size = VmStore.sizeText(AndroidImage.ZIP_SIZE)
  val go = {
    // 上次断网 / 暂停留下的不清掉，准备页不会自己开始下
    engine.dlError = null
    Setup.beginDownloadOnly()
    AppState.go(Route.Preparing)
  }
  val free = engine.imageFree()
  val have = store.image.downloaded()
  val short = VmEngine.imageSpace(free, have)
  when {
    short == null -> AppState.confirm(
      Words.get(R.string.system_again_ask), Words.get(if (engine.running()) R.string.system_again_sub_on else R.string.system_again_sub, size, VmStore.sizeText(VmEngine.imageNeed(have))),
      Words.get(R.string.system_again), onYes = go,
    )
    // 空间放不下两份：只能先删旧的，说清楚后果
    bytes > 0 && VmEngine.imageSpace(free + bytes, 0) == null -> {
      if (engine.running() || engine.busy) {
        AppState.host.toast(Words.get(R.string.system_again_off))
        return
      }
      AppState.confirm(Words.get(R.string.system_again_del_ask), Words.get(R.string.system_again_del_sub, VmStore.sizeText(bytes)), Words.get(R.string.system_again_del), danger = true) {
        if (engine.running() || engine.busy) {
          AppState.host.toast(Words.get(R.string.system_again_off))
          return@confirm
        }
        Thread({
          engine.direct.release(store.image.dir)
          store.image.deleteAll()
          android.os.Handler(android.os.Looper.getMainLooper()).post { go() }
        }, "image-reset").start()
      }
    }
    else -> AppState.host.toast(sayWhy(short))
  }
}
