package com.xycs.vmbench

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

// 存储（设置里进来；样稿没画，照 v147 的组件做）：一共用了多少（堆叠条 + 图例）、每台占多少、系统和其他、删除全部数据。
// 大小都在后台线程算（稀疏文件按实际占用，目录要走一遍），算好之前显示「—」。快照在每台自己的目录里，单独算、单独一段。

/** 堆叠条的五种颜色：四种主题色加一个灰，都取当前深浅的那一套；琥珀只留给「正在用」 */
private class Marks(p: Pal) {
  private val c = ACCENTS.map { Color((if (p.dark) it.dark else it.light)[0]) }
  val vm = c[0]
  val image = c[1]
  val gsi = c[2]
  val snap = c[3]
  val cache = p.grey
}

/** 「删除全部数据」正在后台删：删完前整页盖住不让点（删的时候 store 的锁被占着，这时进别的页或开机会卡住界面线程） */
private var deletingAll by mutableStateOf(false)

private class VmRow(val id: String, val name: String, val dataBytes: Long, val metaBytes: Long, val snapBytes: Long, val snaps: Int, val fails: Int, val failed: Boolean)

private class StoreData(
  val vms: List<VmRow>,
  val image: Boolean,
  val imageBytes: Long,
  val gsiBytes: Long,
  val gsiNames: List<String>,
  val cacheBytes: Long,
  val free: Long,
) {
  val vmBytes get() = vms.sumOf { it.dataBytes + it.metaBytes }
  val snapBytes get() = vms.sumOf { it.snapBytes }
  val total get() = vmBytes + snapBytes + imageBytes + gsiBytes + cacheBytes
}

/** 整个目录减去 /data 和快照，剩下的是设置和日志。几个数不是同一瞬间量的，差成负数就当 0 */
internal fun metaBytes(all: Long, data: Long, snap: Long): Long = maxOf(0L, all - data - snap)

/** 后台线程调：各项占多大。缓存 = 共享目录 + App 缓存目录（渲染器自己的 gfx 文件不算，清理时也不动） */
private fun loadStorage(): StoreData {
  val rows = store.list().map { c ->
    val data = VmStore.usedBytes(c.userdata())
    val all = VmStore.usedBytes(c.dir)
    val snap = VmStore.usedBytes(SnapshotStore.dir(c))
    VmRow(c.id, c.name, data, metaBytes(all, data, snap), snap, SnapshotStore.list(c).size, failedHistory(c).size, lastBootFailed(c))
  }
  val gsis = store.gsis()
  val cache = VmStore.usedBytes(engine.shareDir()) +
    (store.ctx.cacheDir.listFiles()?.filter { !it.name.contains("gfx") }?.sumOf { VmStore.usedBytes(it) } ?: 0L)
  return StoreData(rows, store.image.ready(), store.image.usedBytes(), gsis.sumOf { VmStore.usedBytes(it.dir) } + GsiDownloads.usedBytes(store), gsis.map { it.title() }, cache, store.freeBytes())
}

@Composable
fun StorageScreen() {
  val p = LocalPal.current
  val deleting = deletingAll
  // 删除中把返回键也吃掉（顶栏的返回按钮被下面的遮罩挡住）
  BackHandler(enabled = deleting) {}
  var rev by remember { mutableIntStateOf(0) }
  val key by remember { derivedStateOf { AppState.tick; Triple(engine.downloading, engine.job == null, engine.importingSys) } }
  val d = rememberOff<StoreData?>(null, rev, key) { loadStorage() }
  Box(Modifier.fillMaxSize()) {
    AppPage(header = { BackHeader("存储") }) {
      item("total") { Total(d) }
      item("vms") { Phones(d) }
      item("rest") { LiveTick { Rest(d) { rev++ } } }
    }
    if (deleting) Box(
      Modifier.fillMaxSize().background(p.bg).pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } }, contentAlignment = Alignment.Center,
    ) {
      Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(horizontal = 32.dp).semantics { liveRegion = LiveRegionMode.Polite }) {
        Txt("正在删除…", Ty.Title, align = TextAlign.Center)
        Txt("数据多的话要几秒，删完会回到第一次打开的样子", Ty.Body, p.grey, Modifier.padding(top = 8.dp), align = TextAlign.Center)
      }
    }
  }
}

private fun s(b: Long?) = if (b == null) "—" else VmStore.sizeText(b)

@Composable
private fun Total(d: StoreData?) {
  val p = LocalPal.current
  val m = remember(p) { Marks(p) }
  Column(Modifier.padding(horizontal = Dim.Edge).padding(top = 4.dp)) {
    Txt("用了 ${s(d?.total)}", Ty.Say)
    Txt("你的手机还剩 ${s(d?.free)}", Ty.Body, p.grey, Modifier.padding(top = 2.dp))
    val parts = listOf(
      Triple("虚拟手机", m.vm, d?.vmBytes), Triple("Android 14 原版", m.image, d?.imageBytes), Triple("别的系统", m.gsi, d?.gsiBytes),
      Triple("快照", m.snap, d?.snapBytes), Triple("缓存", m.cache, d?.cacheBytes),
    )
    StackedBar(
      parts.map { (it.third ?: 0L) to it.second },
      if (d == null) "占用比例：计算中" else "占用比例：" + parts.joinToString("，") { "${it.first} ${s(it.third)}" },
      Modifier.padding(top = 20.dp, bottom = 8.dp),
    )
    for (x in parts) Row(Modifier.fillMaxWidth().heightIn(min = 32.dp).semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically) {
      Marker(x.second)
      Spacer(Modifier.width(12.dp))
      Txt(x.first, Ty.Body, modifier = Modifier.weight(1f))
      Txt(s(x.third), Ty.Value, p.grey)
    }
  }
}

@Composable
private fun Phones(d: StoreData?) {
  val p = LocalPal.current
  Column {
    SectionTitle("虚拟手机")
    ListGroup {
      if (d == null) ListRow("正在算…", divider = false)
      else if (d.vms.isEmpty()) ListRow("还没有虚拟手机", divider = false)
      else d.vms.forEachIndexed { i, r ->
        val sub = listOfNotNull(
          "应用和文件 ${s(r.dataBytes)}",
          if (r.snaps > 0) "快照 ${r.snaps} 份 ${s(r.snapBytes)}" else null,
          "设置和日志 ${s(r.metaBytes)}",
          if (r.fails > 0) "没开起来的记录 ${r.fails} 份" else null,
        ).joinToString(" · ")
        ListRow(
          r.name, sub, s(r.dataBytes + r.metaBytes + r.snapBytes), leading = { PhonePicture(if (r.failed) PhoneFace.Failed else PhoneFace.Off, 22.dp) },
          chevron = true, onClick = { AppState.go(Route.Detail(r.id)) }, divider = i < d.vms.lastIndex,
        )
      }
    }
    if (d != null && d.vms.isNotEmpty()) Txt("每台的应用和文件用多少占多少，最多到 ${VmStore.USERDATA_BYTES shr 30} GB。", Ty.Small, p.grey, Modifier.padding(horizontal = Dim.Edge).padding(top = 8.dp))
  }
}

@Composable
private fun Rest(d: StoreData?, changed: () -> Unit) {
  var busy by remember { mutableStateOf(false) }
  Column {
    SectionTitle("系统和其他")
    ListGroup {
      ListRow(
        "Android 14 原版", if (d == null || d.image) null else "还没下载完", s(d?.imageBytes), icon = Ic.Layers, chevron = true, onClick = { AppState.go(Route.Library) },
      )
      ListRow(
        "别的系统",
        if (d == null) null else if (d.gsiNames.isEmpty()) "还没有" else d.gsiNames.take(2).joinToString("、") + if (d.gsiNames.size > 2) " 等 ${d.gsiNames.size} 个" else "",
        s(d?.gsiBytes), icon = Ic.Database, chevron = true, onClick = { AppState.go(Route.Library) },
      )
      val withSnaps = d?.vms?.filter { it.snaps > 0 } ?: emptyList()
      ListRow(
        "快照",
        if (d == null) null else if (withSnaps.isEmpty()) "还没有；在每台的页面里拍"
        else "${withSnaps.sumOf { it.snaps }} 份" + if (withSnaps.size > 1) "，分在 ${withSnaps.size} 台里" else "，都是${withSnaps[0].name}的",
        s(d?.snapBytes), icon = Ic.History, chevron = withSnaps.isNotEmpty(), onClick = if (withSnaps.isEmpty()) null else ({ openSnapshots(withSnaps) }),
      )
      val open = engine.running() || engine.busy
      ListRow(
        "缓存", if (open) "开着虚拟手机时不能清理" else "共享目录和临时文件", s(d?.cacheBytes), icon = Ic.Folder,
        trailing = {
          PillButton("清理", {
            busy = true
            cleanCache { busy = false; changed() }
          }, kind = PillKind.Outline, enabled = !open && !busy, desc = "清理缓存")
        },
      )
      ListRow(
        "重新下载 Android 14 原版", "下好才换掉现在的，要下 ${VmStore.sizeText(AndroidImage.ZIP_SIZE)}；应用和文件不动",
        icon = Ic.Download, chevron = true, onClick = { redownloadImageConfirm(d?.imageBytes ?: 0L) }, divider = false,
      )
    }
    Consequence("删除全部数据", "所有虚拟手机、快照和系统都删掉，回到刚装好的样子。导出的备份还在。", danger = true, modifier = Modifier.padding(horizontal = Dim.Edge).padding(top = 24.dp))
    PillButton("删除全部数据", { confirmDeleteAll(busy) }, Modifier.fillMaxWidth().padding(horizontal = Dim.Edge).padding(top = 16.dp), PillKind.Danger)
  }
}

/** 只有一台有快照就直接进它的快照页，好几台就先选 */
private fun openSnapshots(l: List<VmRow>) {
  if (l.size == 1) AppState.go(Route.Snapshots(l[0].id))
  else AppState.choose("哪一台的快照", l.map { "${it.name}（${it.snaps} 份 · ${VmStore.sizeText(it.snapBytes)}）" }, -1) { AppState.go(Route.Snapshots(l[it].id)) }
}

/** 堆叠条（高 12、圆角 6，段间隔 2，最窄 4dp）。只在占用变了才重画 */
@Composable
private fun StackedBar(segs: List<Pair<Long, Color>>, desc: String, modifier: Modifier) {
  Canvas(
    modifier.fillMaxWidth().height(12.dp).clip(RoundedCornerShape(6.dp)).then(if (segs.all { it.first <= 0 }) Modifier.background(LocalPal.current.tonal) else Modifier).semantics {
      contentDescription = desc
      role = Role.Image
    },
  ) {
    var n = 0
    var total = 0L
    for (x in segs) if (x.first > 0) {
      n++
      total += x.first
    }
    if (n == 0) return@Canvas
    val gap = 2.dp.toPx()
    val minW = 4.dp.toPx()
    val avail = size.width - gap * (n - 1)
    var sum = 0f
    for (x in segs) if (x.first > 0) sum += maxOf(minW, avail * x.first / total)
    val k = if (sum > avail) avail / sum else 1f
    var at = 0f
    for (x in segs) if (x.first > 0) {
      val w = maxOf(minW, avail * x.first / total) * k
      drawRect(x.second, Offset(at, 0f), Size(w, size.height))
      at += w + gap
    }
  }
}

/** 10×10 的色块（图例） */
@Composable
private fun Marker(color: Color) = Box(Modifier.size(10.dp).clip(RoundedCornerShape(3.dp)).background(color))

/** 清理缓存：共享目录清空，App 缓存目录里除渲染器 gfx 文件以外的删掉。在后台做，做完回界面线程 */
private fun cleanCache(done: () -> Unit) {
  Thread({
    // 点开头的是正在用的（.run = 往虚拟机里送的命令，.clip = 剪贴板）：虚拟机开着时不能动，没开时开机会自己清
    engine.shareDir().listFiles()?.forEach { if (!((engine.running() || engine.busy) && it.name.startsWith("."))) VmStore.deleteTree(it) }
    store.ctx.cacheDir.listFiles()?.forEach { if (!it.name.contains("gfx")) VmStore.deleteTree(it) }
    android.os.Handler(android.os.Looper.getMainLooper()).post {
      AppState.host.toast("已清理缓存")
      done()
    }
  }, "cache-clean").start()
}

/** 删除全部数据：两步确认。开着虚拟机、下载 / 导入进行中、正在清理时不让做；删文件在后台做，做完回到第一次打开的样子 */
private fun confirmDeleteAll(busy: Boolean) {
  val why = when {
    engine.running() -> "先关机再删除全部数据"
    engine.downloading || engine.gsi.active -> "正在下载，等下载停了再删"
    engine.importingSys -> "正在导入系统，等导入完再删"
    engine.busy -> "正在准备开机，稍后再删"
    engine.job != null -> engine.job + "，等它做完再删"
    busy -> "正在清理，稍等"
    else -> null
  }
  if (why != null) {
    AppState.host.toast(why)
    return
  }
  AppState.confirm("删除全部数据？", "所有虚拟手机（连同快照）、系统镜像、导入的系统 都删掉，回到第一次打开的样子。", "继续", danger = true) {
    AppState.confirm("真的全部删掉？", "删掉之后不能恢复：虚拟手机里装的 App 和数据、系统镜像、导入的系统都没了。", "全部删除", danger = true) {
      deletingAll = true
      Thread({
        var ok = false
        try {
          store.deleteAll()
          ok = true
        } catch (e: Throwable) {
          android.util.Log.w("VmStorage", "delete all failed", e)
        }
        android.os.Handler(android.os.Looper.getMainLooper()).post {
          if (ok) {
            Setup.clearPending()
            engine.cancelDownload()  // 把「已下 N MB」清掉
            engine.gsi.forget()
            AppState.reset(Route.Welcome)
          } else AppState.host.toast("没删干净，可以再试一次")
          deletingAll = false
        }
      }, "delete-all").start()
    }
  }
}
