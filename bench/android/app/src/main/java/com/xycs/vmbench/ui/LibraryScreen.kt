package com.xycs.vmbench

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp

// 系统库（v147 样稿 FLibrary，导航页）：已装好、正在下载、可以下载、导入系统文件；样稿里没有的内核入口放在最下面。
// 列表在后台算（目录要走一遍），下载开始 / 结束、导入完才重算；每秒都变的只有正在下载的那张卡，单独包在 LiveTick 里。

/** 装好的一个系统。version = 圆里写的安卓版本，说不准是 null；kind = 官方 / 第三方 / 导入的；names = 在用它的几台；entry = 清单里是哪一份 */
internal class GsiEntry(
  val id: String, val title: String, val info: String, val bytes: Long, val users: Int, val snaps: Int,
  val version: String? = null, val kind: String = "导入的", val names: List<String> = emptyList(), val entry: String? = null,
)

/** 「可以下载」里的一行 */
internal class CatalogRow(val id: String, val version: String, val title: String, val sub: String, val boot: GsiCatalog.Boot)

private class LibData(val ready: Boolean, val pending: Boolean, val imageBytes: Long, val stockNames: List<String>, val gsis: List<GsiEntry>, val more: List<CatalogRow>) {
  val total get() = (if (ready) imageBytes else 0L) + gsis.sumOf { it.bytes }
}

/** 上次算好的：再进来先画它，不闪一下空的 */
private var lastLib: LibData? = null

private val ANDROID_N = Regex("Android (\\d+L?)")

/** 导入的系统是安卓几：清单里的准；自己导入的看文件名里有没有写「Android 15」这样的 */
internal fun versionOf(x: GsiCatalog.Entry?, title: String): String? = x?.android ?: ANDROID_N.find(title)?.groupValues?.get(1)

internal fun kindOf(x: GsiCatalog.Entry): String = if (x.google() || x.image()) "官方" else "第三方"

/** 「主力机在用」「2 台在用」「没在用」 */
internal fun usedBy(names: List<String>): String = when (names.size) {
  0 -> "没在用"
  1 -> sayName(names[0]) + "在用"
  else -> "${names.size} 台在用"
}

/** 系统库里先列几份：官方的每个安卓版本一份、能开机的，再加两家第三方的；装好了的、正在下的不列。14 已经有原版了 */
internal fun suggested(c: GsiCatalog, skip: Set<String>): List<CatalogRow> {
  val official = (c.entries.filter { it.google() && !it.gms } + c.images).filter { it.boot == GsiCatalog.Boot.OK && it.android != "14" }
    .distinctBy { it.android }.filter { it.id !in skip }.take(4)
  val third = c.entries.filter { !it.google() && it.boot != GsiCatalog.Boot.NO }.distinctBy { it.source.id }.filter { it.id !in skip }.take(2)
  return (official + third).map { CatalogRow(it.id, it.android, it.title(), "${kindOf(it)} · ${VmStore.sizeText(it.size)}", it.boot) }
}

/** 后台线程调：装好的系统占多大、谁在用，还能下什么 */
private fun loadLib(): LibData {
  val c = GsiCatalog.get(store.ctx)
  val vms = store.list()
  val list = store.gsis().map { g ->
    val info = g.info()
    val x = (c.entries + c.images).firstOrNull { it.`is`(info) }
    val names = vms.filter { it.system == VmConfig.gsi(g.id()) }.map { it.name }
    GsiEntry(g.id(), g.title(), info, VmStore.usedBytes(g.dir), names.size, store.snapshotsOf(g), versionOf(x, g.title()), if (x != null) kindOf(x) else if (g.maker()) "厂商的" else "导入的", names, x?.id)
  }
  val skip = list.mapNotNull { it.entry }.toMutableSet()
  engine.gsi.entry?.let { skip += it.id }
  return LibData(store.image.ready(), store.image.pending(), store.image.usedBytes(), vms.filter { !it.isGsi() }.map { it.name }, list, suggested(c, skip))
    .also { lastLib = it }
}

/** 去「导入系统文件」。从新建页过来的，导入好了替它选上；别的地方进去没有回调，不沿用上次留下的 */
internal fun importFile() {
  if (Route.NewSystem in AppState.stack) importGsi { AppState.draft.cloneFrom = null; AppState.draft.use(VmConfig.gsi(it), store) }
  else {
    GsiImportFlow.onDone = null
    AppState.go(Route.ImportGsi)
  }
}

@Composable
fun LibraryScreen() {
  var rev by remember { mutableIntStateOf(0) }
  // 什么时候要重算：这几样变了才算，下载走了多少不算
  val key by remember {
    derivedStateOf {
      AppState.tick
      val e = engine
      listOf(e.downloading, e.importingSys, e.gsi.doneId, e.gsi.entry?.id, e.job == null, e.running(), store.list().map { it.name + it.system })
    }
  }
  val d = rememberOff(lastLib, rev, key) { loadLib() }
  AppPage(header = { TopHeader("系统库") }, reserveNav = true) {
    item("installed") { if (d != null) Installed(d) { rev++ } }
    item("now") { LiveTick { DownloadsNow(d) } }
    item("more") { if (d != null) CanDownload(d) }
    item("import") { LiveTick { ImportAndKernel() } }
  }
}

@Composable
private fun Installed(d: LibData, changed: () -> Unit) {
  val n = d.gsis.size + if (d.ready) 1 else 0
  Column {
    SectionTitle("已装好", hint = if (n > 0) "共 ${VmStore.sizeText(d.total)}" else null, top = 0.dp)
    if (n == 0) Txt("还没有装好的系统，先下载一个。", Ty.Body, LocalPal.current.grey, Modifier.padding(horizontal = Dim.Edge, vertical = 8.dp))
    if (d.ready) SystemRow("14", "Android 14 原版", "官方 · ${VmStore.sizeText(d.imageBytes)}", usedBy(d.stockNames), divider = d.gsis.isNotEmpty()) { stockMenu(d.imageBytes) }
    d.gsis.forEachIndexed { i, g ->
      SystemRow(g.version, g.title, "${g.kind} · ${VmStore.sizeText(g.bytes)}", usedBy(g.names), divider = i < d.gsis.lastIndex) { gsiMenu(g, changed) }
    }
  }
}

private fun stockMenu(bytes: Long) {
  AppState.dialog = DialogSpec("Android 14 原版", "Google 官方的模拟器镜像。导入的系统大多也要用它的底层文件。", "取消", cancel = null, items = listOf("用它新建虚拟手机", "重新下载"),
    onPick = { if (it == 0) newVm() else redownloadImageConfirm(bytes) })
}

private fun gsiMenu(g: GsiEntry, changed: () -> Unit) {
  val items = listOfNotNull("用它新建虚拟手机", if (g.entry != null) "看说明" else null, "删除")
  AppState.dialog = DialogSpec(g.title, g.info.ifEmpty { null }, "取消", cancel = null, items = items, onPick = {
    when (items[it]) {
      "看说明" -> AppState.go(Route.SystemInfo(g.entry!!))
      "删除" -> confirmDeleteGsi(g, changed)
      else -> newVmWith(g.id)
    }
  })
}

// ---------------- 正在下载 ----------------

@Composable
private fun DownloadsNow(d: LibData?) {
  Column {
    val gap = Modifier.padding(top = 16.dp)
    ImageNowCard(d?.ready == true, gap)
    if (d?.pending == true) Callout("新的镜像已经下好，虚拟机关机后自动换上", Tone.Neutral, Ic.Info, CalloutStyle.Box, modifier = gap)
    GsiNowCard(gap)
  }
}

/** 系统镜像（Android 14 原版）正在下 / 停在半路的那张卡；没在下就不画。ready = 旧的还在用 */
@Composable
private fun ImageNowCard(ready: Boolean, modifier: Modifier) {
  val e = engine
  val err = e.dlError
  if (!e.downloading && err == null && e.dlDone <= 0) return
  val total = if (e.dlTotal > 0) e.dlTotal else AndroidImage.ZIP_SIZE
  val paused = err == DownloadRetry.PAUSED
  val cancel = Act("取消", "取消下载 Android 14 原版", ::cancelImageConfirm)
  DownloadCard(
    "14", "Android 14 原版",
    if (e.downloading && !e.canPause()) "正在${e.dlWhat} ${if (e.dlTotal > 0) e.dlDone * 100 / e.dlTotal else 0}%" else haveText(e.dlDone, total),
    if (e.downloading && e.dlTotal <= 0) null else (e.dlDone.toFloat() / total).coerceIn(0f, 1f),
    if (e.downloading) e.dlNote else if (paused || err == null) (if (ready) "暂停了，现在用的还是旧的" else "暂停了") else err,
    bad = !e.downloading && err != null && !paused,
    acts = listOfNotNull(
      if (e.canPause()) Act("暂停", "暂停下载 Android 14 原版") { e.pauseDownload() }
      else if (!e.downloading) Act(if (paused || err == null) "继续" else "重试", "接着下载 Android 14 原版") { e.install() } else null,
      cancel,
    ),
    modifier = modifier,
  )
}

/** 取消下载系统镜像（系统库、正在创建页）：下了一半的删掉。after 在开始取消以后调 */
internal fun cancelImageConfirm(after: () -> Unit) {
  AppState.dialog = DialogSpec(
    "取消下载？", if (store.image.ready()) "已经下载的部分会删掉，现在的系统不受影响。" else "已经下载的部分会删掉，要用时得重新下。",
    "取消下载", danger = true, cancel = "接着下",
    onConfirm = {
      engine.cancelDownload()
      after()
    },
  )
}

private fun cancelImageConfirm() = cancelImageConfirm {}

/** 「已下 362 / 863 MB」 */
internal fun haveText(done: Long, total: Long): String {
  if (total <= 0) return "已下 ${VmStore.sizeText(done)}"
  val (a, u) = sizeParts(done)
  val (b, v) = sizeParts(total)
  return if (u == v) "已下 $a / $b $u" else "已下 $a $u / $b $v"
}

/** 下载卡上的一个按钮：字、读屏念的名字、点了做什么 */
internal class Act(val text: String, val desc: String, val onClick: () -> Unit)

/**
 * 正在下载的卡：版本号 + 名字 + 下了多少 + 按钮，下面是进度条，再下面是等网络 / 出错的那句（bad = 红字）。
 * fraction = null 是不知道总量（来回扫）。系统字号大时按钮挪到下面
 */
@Composable
internal fun DownloadCard(
  version: String?, title: String, sub: String, fraction: Float?, note: String?, bad: Boolean, acts: List<Act>, modifier: Modifier = Modifier, onClick: (() -> Unit)? = null,
) {
  val p = LocalPal.current
  val stack = bigText()
  AppCard(modifier, onClick = onClick) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      VersionDisc(version)
      Spacer(Modifier.width(14.dp))
      Column(Modifier.weight(1f)) {
        Txt(title, Ty.Note)
        Txt(sub, Ty.Sub, p.grey)
      }
      if (!stack) for (a in acts) {
        Spacer(Modifier.width(8.dp))
        PillButton(a.text, a.onClick, kind = PillKind.Outline, desc = a.desc, pad = 14.dp)  // 名字也在这一行
      }
    }
    Spacer(Modifier.height(12.dp))
    ProgressBar(fraction, desc = "${title}下载进度")
    if (note != null) Txt(note, Ty.Small, if (bad) p.red else p.grey, Modifier.padding(top = 10.dp))
    if (stack && acts.isNotEmpty()) Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
      for (a in acts) PillButton(a.text, a.onClick, Modifier.weight(1f), PillKind.Outline, desc = a.desc)
    }
  }
}

// ---------------- 可以下载 ----------------

@Composable
private fun CanDownload(d: LibData) {
  val busy by remember { derivedStateOf { AppState.tick; engine.downloading || engine.dlDone > 0 || engine.dlError != null } }
  val stock = !d.ready && !d.pending && !busy
  Column {
    // 链接高 44，标题行 32：上下各多出 6
    SectionTitle("可以下载", top = 14.dp, trailing = { LinkButton("全部", { AppState.go(Route.DownloadSystem) }, arrow = true, pad = 0.dp) })
    if (stock) SystemRow("14", "Android 14 原版", "官方 · ${VmStore.sizeText(AndroidImage.ZIP_SIZE)} · 推荐", "能开机", LocalPal.current.green, d.more.isNotEmpty()) { downloadImageConfirm() }
    d.more.forEachIndexed { i, x ->
      SystemRow(x.version, x.title, x.sub, bootLabel(x.boot), bootColor(x.boot), i < d.more.lastIndex) { AppState.go(Route.SystemInfo(x.id)) }
    }
  }
}

/** 第一次下载 Android 14 原版 */
private fun downloadImageConfirm() {
  val size = VmStore.sizeText(AndroidImage.ZIP_SIZE)
  AppState.confirm(
    "下载 Android 14 原版？", "要下 $size，断了会接着下。" + if (onWifi()) "" else "没连 Wi‑Fi，会用流量。", "下载",
  ) { engine.install() }
}

// ---------------- 导入、内核 ----------------

@Composable
private fun ImportAndKernel() {
  val e = engine
  Column {
    PillButton(importLabel(), ::importFile, Modifier.padding(horizontal = Dim.Edge).padding(top = 16.dp, bottom = 12.dp).fillMaxWidth(), PillKind.Secondary, Ic.Document)
    ListGroup {
      ListRow(RomScan.TITLE, romSub(), icon = Ic.Help, chevron = true, onClick = { AppState.go(Route.RomCheck) })
      ListRow("内核", value = kernelShort() ?: "内置", icon = Ic.Chip, chevron = true, onClick = { AppState.go(Route.Kernel) }, divider = false)
    }
  }
}

/** 「ROM 检查」那一行下面的字；正在查时是进度 */
internal fun romSub(): String {
  val r = engine.rom
  return if (!r.busy()) "看手机厂商的包缺什么，只读不开机" else if (r.phase == RomScan.Phase.CHECK) "正在查 ${r.percent}%" else "正在查…"
}

/** 「导入系统文件」；正在导入时是进度，点进去看 */
internal fun importLabel(): String {
  val e = engine
  if (!e.importingSys) return "导入系统文件"
  return "正在导入系统" + if (e.sysAll > 0) " ${(e.sysDone * 100 / e.sysAll).coerceIn(0, 100)}%" else "…"
}

// ---------------- 一行系统 ----------------

/** 36 的灰圆里写安卓版本；说不准版本的放系统图标 */
@Composable
internal fun VersionDisc(version: String?) {
  val p = LocalPal.current
  // 圆都一样大，后面的名字才对得齐；字最多放大两成，「12L」再大就出圆了（名字里也写着版本）
  val d = LocalDensity.current
  Box(Modifier.size(36.dp).clip(CircleShape).background(p.tonal).clearAndSetSemantics {}, contentAlignment = Alignment.Center) {
    if (version == null) AppIcon(Ic.Layers, null, p.ink, Dim.IconDisc) else CompositionLocalProvider(LocalDensity provides Density(d.density, minOf(d.fontScale, 1.2f))) {
      Txt(version, Ts(15, 22, FontWeight.SemiBold), maxLines = 1)
    }
  }
}

/** 一个系统：圆里的版本号 + 名字、说明 + 右边的字 + 箭头，高 64；分隔线从文字开始 */
@Composable
internal fun SystemRow(version: String?, title: String, sub: String, value: String, valueColor: Color = LocalPal.current.grey, divider: Boolean = true, onClick: () -> Unit) {
  val p = LocalPal.current
  val line = p.line
  Row(Modifier.padding(horizontal = Dim.Edge).fillMaxWidth().tap(onClick, area = true), verticalAlignment = Alignment.CenterVertically) {
    VersionDisc(version)
    Spacer(Modifier.width(14.dp))
    Row(
      Modifier.weight(1f).heightIn(min = 64.dp).then(if (!divider) Modifier else Modifier.drawBehind {
        val w = 1.dp.toPx()
        drawLine(line, Offset(0f, size.height - w / 2), Offset(size.width, size.height - w / 2), w)
      }).padding(vertical = 8.dp),
      verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Column(Modifier.weight(1f)) {
        Txt(title, Ty.Row)
        Txt(sub, Ty.Sub, p.grey)
      }
      Txt(value, Ty.Value, valueColor, Modifier.widthIn(max = 130.dp), align = TextAlign.End)
      AppIcon(Ic.Chevron, null, p.grey, 20.dp)
    }
  }
}

// ---------------- 删除、重新下载 ----------------

/** 删除导入的系统：开着虚拟机时不让删；有几台在用要说清楚（删了它们就开不了机）。在用台数用列表里已经算好的，查找和删文件都在后台做 */
internal fun confirmDeleteGsi(entry: GsiEntry, done: () -> Unit) {
  val id = entry.id
  val title = entry.title
  fun refuse(): Boolean {
    // 复制、恢复快照、导入备份做到一半时可能正要用它
    val why = when {
      engine.running() || engine.busy -> "先关机再删除"
      engine.job != null -> "正在${engine.job}，等它做完再删"
      else -> return false
    }
    AppState.host.toast(why)
    return true
  }
  if (refuse()) return
  val n = entry.users
  AppState.confirm("删除「$title」？",
    (if (n > 0) "有 $n 台虚拟手机在用它，删了它们就开不了机。重新导入同一个系统能接着用，数据还在。" else "没有虚拟手机在用它。") +
      if (entry.snaps > 0) "还有 ${entry.snaps} 份快照用它：删了以后要重新导入同一个系统才能恢复。" else "",
    "删除", danger = true) {
    if (refuse()) return@confirm
    Thread({
      store.deleteGsi(id)
      store.relinkGsis()  // 同一个系统导入过两份的，直接改用另一份
      android.os.Handler(android.os.Looper.getMainLooper()).post {
        if (engine.gsi.doneId == id) engine.gsi.clearDone()
        if (engine.romImport.doneId == id) engine.romImport.doneId = null
        AppState.refresh()
        done()
      }
    }, "gsi-delete").start()
  }
}

/** 重新下载系统镜像（系统库的更多操作、存储页都从这里进）：进「准备」页重新下，新的全好了才换掉现在的。bytes = 现在占的大小 */
internal fun redownloadImageConfirm(bytes: Long) {
  if (engine.downloading || engine.gsi.active) {
    AppState.host.toast("正在下载，等一下")
    return
  }
  if (store.image.pending()) {
    AppState.host.toast("新的已经下好了，虚拟机关机后自动换上")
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
      "重新下载系统镜像？",
      "要下 $size，下载期间手机上会多占约 ${VmStore.sizeText(VmEngine.imageNeed(have))}。现在的镜像照常能用，新的全下好才换上" +
        (if (engine.running()) "（虚拟机开着，等它关机再换）" else "") + "。虚拟手机里的应用和文件不动。",
      "重新下载", onYes = go,
    )
    // 空间放不下两份：只能先删旧的，说清楚后果
    bytes > 0 && VmEngine.imageSpace(free + bytes, 0) == null -> {
      if (engine.running() || engine.busy) {
        AppState.host.toast("$short。要先删掉旧的才够，请先关机")
        return
      }
      AppState.confirm(
        "空间不够，先删旧的再下？",
        "$short。先删掉现在的镜像（约 ${VmStore.sizeText(bytes)}）就够了，但下好之前所有虚拟手机都开不了机，断网了也开不了。虚拟手机里的应用和文件不动。",
        "删掉再下", danger = true,
      ) {
        if (engine.running() || engine.busy) {
          AppState.host.toast("先关机")
          return@confirm
        }
        Thread({
          engine.direct.release(store.image.dir)
          store.image.deleteAll()
          android.os.Handler(android.os.Looper.getMainLooper()).post { go() }
        }, "image-reset").start()
      }
    }
    else -> AppState.host.toast(short)
  }
}
