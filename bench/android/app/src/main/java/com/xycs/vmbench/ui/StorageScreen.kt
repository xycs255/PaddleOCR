package com.xycs.vmbench

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

// 存储（设置里进来，样稿 GStore）：一共用了多少（堆叠条 + 图例）、每台占多少、系统、缓存、删除全部数据。
// 大小都在后台线程算（稀疏文件按实际占用，目录要走一遍），算好之前显示「—」。快照在每台自己的目录里，单独算。

/** 堆叠条里缓存那一段的颜色 */
private val CACHE_COLOR = Color(0xFF9AA3B8)

/** 「删除全部数据」正在后台删：删完前整页盖住不让点（删的时候 store 的锁被占着，这时进别的页或开机会卡住界面线程） */
private var deletingAll by mutableStateOf(false)

/** api 0 = 自带的原版；system = null 也是它（名字跟着语言走） */
private class VmRow(val id: String, val name: String, val system: String?, val api: Int, val bytes: Long, val snapBytes: Long, val snaps: Int)

private class StoreData(
  val vms: List<VmRow>,
  val image: Boolean,
  val imageBytes: Long,
  val gsiBytes: Long,
  val gsiNames: List<String>,
  val cacheBytes: Long,
  val free: Long,
) {
  val vmBytes get() = vms.sumOf { it.bytes }
  val sysBytes get() = imageBytes + gsiBytes
  val snapBytes get() = vms.sumOf { it.snapBytes }
  val total get() = vmBytes + snapBytes + sysBytes + cacheBytes
}

/** 整个目录减去 /data 和快照，剩下的是设置和日志。几个数不是同一瞬间量的，差成负数就当 0 */
internal fun metaBytes(all: Long, data: Long, snap: Long): Long = maxOf(0L, all - data - snap)

/** 后台线程调：各项占多大。缓存 = 共享目录 + App 缓存目录（渲染器自己的 gfx 文件不算，清理时也不动） */
private fun loadStorage(): StoreData {
  val rows = store.list().map { c ->
    val data = VmStore.usedBytes(c.userdata())
    val snap = VmStore.usedBytes(SnapshotStore.dir(c))
    VmRow(c.id, c.name, if (c.isGsi()) store.systemName(c) else null, store.apiOf(c), data + metaBytes(VmStore.usedBytes(c.dir), data, snap), snap, SnapshotStore.list(c).size)
  }
  val gsis = store.gsis()
  val cache = VmStore.usedBytes(engine.shareDir()) + (store.ctx.cacheDir.listFiles()?.filter { !it.name.contains("gfx") }?.sumOf { VmStore.usedBytes(it) } ?: 0L)
  return StoreData(rows, store.image.ready(), store.image.usedBytes(), gsis.sumOf { VmStore.usedBytes(it.dir) } + GsiDownloads.usedBytes(store), gsis.map { it.title() }, cache, store.freeBytes())
}

@Composable
fun StorageScreen() {
  val p = LocalPal.current
  val deleting = deletingAll
  // 删除中把返回键也吃掉（顶栏的返回按钮被下面的遮罩挡住）
  PageBack(enabled = deleting) {}
  var rev by remember { mutableIntStateOf(0) }
  val key by remember { derivedStateOf { AppState.tick; Triple(engine.downloading, engine.job == null, engine.importingSys) } }
  val d = rememberOff<StoreData?>(null, rev, key) { loadStorage() }
  Box(Modifier.fillMaxSize()) {
    SubPage(stringResource(R.string.setting_storage)) {
      item("total") { Total(d) }
      item("vms-t") { GroupLabel(stringResource(R.string.setting_st_vms)) }
      item("vms") { Phones(d) }
      item("sys-t") { GroupLabel(stringResource(R.string.setting_st_systems)) }
      item("sys") { Systems(d) }
      item("cache") { LiveTick { Cache(d) { rev++ } } }
      item("wipe") {
        Column(Modifier.padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
          GlassButton(stringResource(R.string.setting_st_wipe), { confirmDeleteAll(cleaning) }, Modifier.fillMaxWidth(), red = true)
          NoteText(stringResource(R.string.setting_st_wipe_what), center = true)
        }
      }
    }
    if (deleting) Box(
      Modifier.fillMaxSize().background(p.bg).pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } }, contentAlignment = Alignment.Center,
    ) { Txt(stringResource(R.string.setting_st_wiping), Ty.H1, modifier = Modifier.padding(horizontal = 32.dp).semantics { liveRegion = LiveRegionMode.Polite }, align = TextAlign.Center) }
  }
}

private fun s(b: Long?) = if (b == null) "—" else VmStore.sizeText(b)

@Composable
private fun Total(d: StoreData?) {
  val p = LocalPal.current
  val stack = bigText()
  val parts = listOf(
    Part(stringResource(R.string.setting_st_vms), d?.vmBytes ?: 0, TileColor.Blue), Part(stringResource(R.string.setting_st_systems), d?.sysBytes ?: 0, TileColor.Purple),
    Part(stringResource(R.string.setting_st_snaps), d?.snapBytes ?: 0, TileColor.Teal), Part(stringResource(R.string.setting_st_cache), d?.cacheBytes ?: 0, CACHE_COLOR),
  )
  GlassCard {
    val (n, unit) = s(d?.total).split(' ', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
    val free = @Composable { Txt(stringResource(R.string.setting_st_free, s(d?.free)), Ty.Value, p.grey, Modifier.padding(bottom = 5.dp)) }
    Txt(stringResource(R.string.setting_st_used), Ty.Value, p.grey)
    Row(verticalAlignment = Alignment.Bottom) {
      Row(Modifier.weight(1f).semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.Bottom) {
        Txt(n, Ty.Num)
        Txt(" $unit", Ty.Body, p.grey, Modifier.padding(bottom = 5.dp))
      }
      if (!stack) free()
    }
    if (stack) free()
    StackBar(parts, Modifier.padding(top = 16.dp, bottom = 14.dp), desc = stringResource(R.string.setting_st_bar, parts.joinToString(if (Words.zh()) "，" else ", ") { "${it.name} ${if (d == null) "—" else s(it.value)}" }))
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
      for (two in parts.chunked(if (stack) 1 else 2)) Row(horizontalArrangement = Arrangement.spacedBy(28.dp)) { for (x in two) Legend(x, d != null, Modifier.weight(1f)) }
    }
  }
}

@Composable
private fun Legend(x: Part, known: Boolean, modifier: Modifier) =
  Row(modifier.semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    Box(Modifier.size(10.dp).clip(RoundedCornerShape(3.dp)).background(x.color))
    Txt(x.name, Ty.Value, modifier = Modifier.weight(1f))
    Txt(if (known) s(x.value) else "—", Ty.Value, LocalPal.current.grey)
  }

/** 安卓版本号：api 37 = 17。自带的原版是 14；导入的认不出就没有 */
private fun release(api: Int, stock: Boolean): String? = when {
  stock -> "14"
  api <= 0 -> null
  api >= 33 -> "${api - 20}"
  api >= 31 -> "12"
  else -> "${api - 19}"
}

@Composable
private fun Phones(d: StoreData?) {
  GlassGroup {
    if (d == null) return@GlassGroup GlassRow(stringResource(R.string.setting_log_loading))
    if (d.vms.isEmpty()) return@GlassGroup GlassRow(stringResource(R.string.setting_st_no_vm))
    for (r in d.vms) GlassRow(r.name, sub = r.system?.let(::sysName) ?: "Android 14", value = s(r.bytes), lead = { WallAvatar(r.id, release(r.api, r.system == null), 40.dp) }, onClick = { AppState.go(Route.Detail(r.id)) })
    val snaps = d.vms.filter { it.snaps > 0 }
    val each = snaps.take(3).map { stringResource(R.string.setting_st_snap_of, it.name, it.snaps) }
    if (snaps.isNotEmpty()) GlassRow(
      stringResource(R.string.setting_st_snaps), sub = each.joinToString(if (Words.zh()) "、" else ", ") + if (snaps.size > 3) "…" else "", value = s(d.snapBytes),
      lead = { TileBox(Tile(Ic.History, TileColor.Teal), 40.dp) }, onClick = { openSnapshots(snaps) },
    )
  }
}

@Composable
private fun Systems(d: StoreData?) {
  GlassGroup {
    val stock = stringResource(R.string.setting_st_stock)
    GlassRow(
      stock, sub = if (d == null || d.image) null else stringResource(R.string.setting_st_stock_no), value = s(d?.imageBytes), lead = { TileBox(Tile(Ic.Layers, TileColor.Purple), 40.dp) },
      onClick = { AppState.go(Route.Library) },
    )
    if (d != null && (d.gsiNames.isNotEmpty() || d.gsiBytes > 0)) GlassRow(
      stringResource(R.string.setting_st_other), sub = d.gsiNames.take(2).joinToString(if (Words.zh()) "、" else ", ", transform = ::sysName).plus(if (d.gsiNames.size > 2) "…" else "").ifEmpty { null }, value = s(d.gsiBytes),
      lead = { TileBox(Tile(Ic.Layers, TileColor.Indigo), 40.dp) }, onClick = { AppState.go(Route.Library) },
    )
    GlassRow(
      stringResource(R.string.setting_st_again), sub = stock, value = VmStore.sizeText(AndroidImage.ZIP_SIZE), lead = { TileBox(Tile(Ic.Download, TileColor.Blue), 40.dp) },
      onClick = { redownloadImageConfirm(d?.imageBytes ?: 0L) },
    )
  }
}

/** 正在清理缓存 */
private var cleaning by mutableStateOf(false)

@Composable
private fun Cache(d: StoreData?, changed: () -> Unit) {
  val open = engine.running() || engine.busy
  val say = stringResource(R.string.setting_st_clean_say)
  GlassGroup {
    GlassRow(
      stringResource(R.string.setting_st_cache), sub = stringResource(if (open) R.string.setting_st_cache_open else R.string.setting_st_cache_what), value = s(d?.cacheBytes),
      lead = { TileBox(Tile(Ic.Folder, TileColor.Grey), 40.dp) },
      end = {
        SmallButton(stringResource(R.string.setting_st_clean), {
          cleaning = true
          cleanCache {
            cleaning = false
            changed()
          }
        }, enabled = !open && !cleaning, desc = say)
      },
    )
  }
}

/** 只有一台有快照就直接进它的快照页，好几台就先选 */
private fun openSnapshots(l: List<VmRow>) {
  if (l.size == 1) AppState.go(Route.Snapshots(l[0].id))
  else AppState.choose(Words.get(R.string.setting_st_snap_which), l.map { Words.get(R.string.setting_st_snap_of, it.name, it.snaps) + " · " + VmStore.sizeText(it.snapBytes) }, -1) { AppState.go(Route.Snapshots(l[it].id)) }
}

/** 清理缓存：共享目录清空，App 缓存目录里除渲染器 gfx 文件以外的删掉。在后台做，做完回界面线程 */
private fun cleanCache(done: () -> Unit) {
  Thread({
    // 点开头的是正在用的（.run = 往虚拟机里送的命令，.clip = 剪贴板）：虚拟机开着时不能动，没开时开机会自己清
    engine.shareDir().listFiles()?.forEach { if (!((engine.running() || engine.busy) && it.name.startsWith("."))) VmStore.deleteTree(it) }
    store.ctx.cacheDir.listFiles()?.forEach { if (!it.name.contains("gfx")) VmStore.deleteTree(it) }
    android.os.Handler(android.os.Looper.getMainLooper()).post {
      AppState.host.toast(Words.get(R.string.setting_st_cleaned))
      done()
    }
  }, "cache-clean").start()
}

/** 删除全部数据：两步确认。开着虚拟机、下载 / 导入进行中、正在清理时不让做；删文件在后台做，做完回到第一次打开的样子 */
private fun confirmDeleteAll(busy: Boolean) {
  val why = when {
    engine.running() -> R.string.setting_dev_running_vm
    engine.downloading || engine.gsi.active -> R.string.setting_no_download
    engine.importingSys -> R.string.setting_no_import
    engine.busy -> R.string.setting_no_starting
    engine.job != null || busy -> R.string.setting_dev_busy
    else -> null
  }
  if (why != null) {
    AppState.host.toast(Words.get(why))
    return
  }
  AppState.confirm(Words.get(R.string.setting_st_wipe_ask), Words.get(R.string.setting_st_wipe_body), Words.get(R.string.setting_st_wipe_next), danger = true) {
    AppState.confirm(Words.get(R.string.setting_st_wipe_ask2), Words.get(R.string.setting_st_wipe_body2), Words.get(R.string.setting_st_wipe_yes), danger = true) {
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
            UsageLog.clear("")  // 虚拟机都没了，使用记录也删
            Setup.clearPending()
            engine.cancelDownload()  // 把「已下 N MB」清掉
            engine.gsi.forget()
            AppState.reset(Route.Welcome)
          } else AppState.host.toast(Words.get(R.string.setting_st_wipe_bad))
          deletingAll = false
        }
      }, "delete-all").start()
    }
  }
}
