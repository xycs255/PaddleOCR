package com.xycs.vmbench

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// 存储（样稿 S24）：占用总览（堆叠条 + 图例）、每台虚拟手机占多少、系统和其他（系统镜像、导入的 GSI、快照（以后）、缓存）、删除全部数据。
// 大小都在后台线程算（稀疏文件按实际占用，目录要走一遍），算好之前显示「—」。
// 堆叠条的颜色是样稿定死的（两个主题都用同一组）；快照还没有，只留一行「以后」，不给大小也不进条。

private val C_VM = Color(0xFF9B8CFF)
private val C_IMAGE = Color(0xFFDCD6FF)
private val C_GSI = Color(0xFF3CC98A)
private val C_SNAP = Color(0xFFA86E18)
private val C_CACHE = Color(0xFF5C6270)

/** 「删除全部数据」正在后台删：删完前整页盖住不让点（删的时候 store 的锁被占着，这时进别的页或开机会卡住界面线程） */
private var deletingAll by mutableStateOf(false)

private class VmRow(val id: String, val name: String, val dataBytes: Long, val metaBytes: Long, val fails: Int, val failed: Boolean)

private class StoreData(
  val vms: List<VmRow>,
  val imageBytes: Long,
  val gsiBytes: Long,
  val gsiNames: List<String>,
  val cacheBytes: Long,
  val free: Long,
) {
  val vmBytes get() = vms.sumOf { it.dataBytes + it.metaBytes }
  val total get() = vmBytes + imageBytes + gsiBytes + cacheBytes
}

/** 后台线程调：各项占多大。缓存 = 共享目录 + App 缓存目录（渲染器自己的 gfx 文件不算，清理时也不动） */
private fun loadStorage(): StoreData {
  val rows = store.list().map { c ->
    val data = VmStore.usedBytes(c.userdata())
    val all = VmStore.usedBytes(c.dir)
    VmRow(c.id, c.name, data, maxOf(0L, all - data), failedHistory(c).size, lastBootFailed(c))
  }
  val gsis = store.gsis()
  val cache = VmStore.usedBytes(engine.shareDir()) +
    (store.ctx.cacheDir.listFiles()?.filter { !it.name.contains("gfx") }?.sumOf { VmStore.usedBytes(it) } ?: 0L)
  return StoreData(rows, VmStore.usedBytes(store.image.dir), gsis.sumOf { VmStore.usedBytes(it.dir) }, gsis.map { it.title() }, cache, store.freeBytes())
}

@Composable
fun StorageScreen() {
  val p = LocalPal.current
  val deleting = deletingAll
  // 删除中把返回键也吃掉（顶栏的返回按钮被下面的遮罩挡住）
  BackHandler(enabled = deleting) {}
  Box(Modifier.fillMaxSize()) {
    AppPage(header = { BackHeader("存储") }) {
      item("body") { LiveTick { StorageBody() } }
    }
    if (deleting) {
      Box(
        Modifier.fillMaxSize().background(p.bg.copy(alpha = 0.92f)).pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } },
        contentAlignment = Alignment.Center,
      ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(horizontal = 32.dp)) {
          T("正在删除……", 18, p.text, FontWeight.SemiBold, align = TextAlign.Center)
          T("数据多的话要几秒，删完会回到第一次打开的样子", 13, p.text2, align = TextAlign.Center, modifier = Modifier.padding(top = 8.dp))
        }
      }
    }
  }
}

@Composable
private fun StorageBody() {
  val p = LocalPal.current
  var rev by remember { mutableIntStateOf(0) }
  var busy by remember { mutableStateOf(false) }
  val data by produceState<StoreData?>(null, rev, engine.downloading) { value = withContext(Dispatchers.IO) { loadStorage() } }
  val d = data
  fun s(b: Long?) = if (b == null) "—" else VmStore.sizeText(b)

  Column(Modifier.fillMaxWidth()) {
    // 占用总览
    AppCard(modifier = Modifier.padding(top = 4.dp), radius = Dim.R32, padding = androidx.compose.foundation.layout.PaddingValues(start = 20.dp, top = 22.dp, end = 20.dp, bottom = 14.dp)) {
      Row(verticalAlignment = Alignment.Bottom) {
        Column(Modifier.weight(1f)) {
          T("虚拟安卓一共占用", 13, p.text2)
          if (d != null) {
            val (n, u) = sizeParts(d.total)
            MonoUnit(n, " $u", 40, 18, modifier = Modifier.padding(top = 2.dp))
          } else {
            T("—", 40, p.text3, FontWeight.Medium, mono = true, lineHeight = 46)
          }
        }
        Row(Modifier.padding(bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
          T("手机还剩 ", 13, p.text2, maxLines = 1)
          T(s(d?.free), 13, p.text, mono = true, maxLines = 1)
        }
      }
      Spacer(Modifier.height(18.dp))
      // 浅色主题下堆叠条的浅色段（系统镜像）和卡片底色差不多，加一圈细边
      val segs = if (d == null) emptyList() else listOf(d.vmBytes to C_VM, d.imageBytes to C_IMAGE, d.gsiBytes to C_GSI, d.cacheBytes to C_CACHE)
      StackedBar(
        segs,
        if (d == null) "占用比例：计算中"
        else "占用比例：虚拟手机 ${s(d.vmBytes)}，系统镜像 ${s(d.imageBytes)}，导入的 GSI ${s(d.gsiBytes)}，缓存 ${s(d.cacheBytes)}",
      )
      Spacer(Modifier.height(8.dp))
      LegendRow(C_VM, "虚拟手机", d?.let { s(it.vmBytes) } ?: "—")
      LegendRow(C_IMAGE, "系统镜像", d?.let { s(it.imageBytes) } ?: "—")
      LegendRow(C_GSI, "导入的 GSI", d?.let { s(it.gsiBytes) } ?: "—")
      LegendRow(C_SNAP, "快照", null, badge = "以后")
      LegendRow(C_CACHE, "缓存", d?.let { s(it.cacheBytes) } ?: "—")
    }

    // 虚拟手机
    SectionLabel("虚拟手机")
    ListGroup {
      if (d == null) {
        ListRow("计算中…", divider = false, minHeight = 60.dp)
      } else if (d.vms.isEmpty()) {
        ListRow("还没有虚拟手机", divider = false, minHeight = 60.dp)
      } else {
        d.vms.forEachIndexed { i, r ->
          val sub = when {
            r.failed -> "/data ${s(r.dataBytes)} · 开机失败日志 ${r.fails} 份"
            r.fails > 0 -> "/data ${s(r.dataBytes)} · 设置和日志 ${s(r.metaBytes)} · 失败日志 ${r.fails} 份"
            else -> "/data ${s(r.dataBytes)} · 设置和日志 ${s(r.metaBytes)}"
          }
          ListRow(
            r.name, sub,
            leading = { PhoneGlyph(r.failed) },
            trailing = { T(s(r.dataBytes + r.metaBytes), 14, p.text, mono = true, maxLines = 1) },
            chevron = true, onClick = { AppState.go(Route.Detail(r.id)) }, minHeight = 60.dp,
            divider = i < d.vms.lastIndex,
          )
        }
      }
      Box(Modifier.padding(start = 14.dp, end = 14.dp, top = 4.dp, bottom = 14.dp)) {
        val max = "${VmStore.USERDATA_BYTES shr 30} GB"
        Callout("/data 是稀疏文件：显示实际占用，最多长到 $max", Tone.Accent, Ic.Info, CalloutStyle.InfoBox, highlight = max)
      }
    }

    // 系统和其他
    SectionLabel("系统和其他")
    ListGroup {
      val ready = store.image.ready()
      ListRow(
        "系统镜像", if (ready) "Android 14 原版 · 下载包 ${AndroidImage.ZIP_SIZE / 1000000} MB" else "没下载完",
        leading = { Marker(C_IMAGE) },
        trailing = { T(s(d?.imageBytes), 14, p.text, mono = true, maxLines = 1) },
        chevron = true, onClick = { AppState.go(Route.Library) }, minHeight = 60.dp,
      )
      ListRow(
        "导入的 GSI",
        if (d == null) null else if (d.gsiNames.isEmpty()) "还没有导入" else d.gsiNames.take(2).joinToString("、") + if (d.gsiNames.size > 2) " 等 ${d.gsiNames.size} 个" else "",
        leading = { Marker(C_GSI) },
        trailing = { T(s(d?.gsiBytes), 14, p.text, mono = true, maxLines = 1) },
        chevron = true, onClick = { AppState.go(Route.Library) }, minHeight = 60.dp,
      )
      // 快照还没做：只留行和「以后」，不给大小，也不能点
      ListRow(
        "快照", "给每台虚拟手机存下某一刻的状态",
        leading = { Marker(C_SNAP) }, titleBadge = "以后", enabled = false, minHeight = 60.dp,
      )
      ListRow(
        "重新下载系统镜像", "删掉现在的，重新下载 ${AndroidImage.ZIP_SIZE / 1000000} MB；各台的 /data 不动",
        leading = { Box(Modifier.size(22.dp)) },
        chevron = true, onClick = { redownloadImageConfirm(d?.imageBytes ?: 0L) }, minHeight = 60.dp,
      )
      ListRow(
        "缓存", (if (d != null) s(d.cacheBytes) + " · " else "") + if (engine.running()) "开着虚拟机时不能清理" else "共享目录和临时文件",
        leading = { Marker(C_CACHE) },
        trailing = {
          ChipButton("清理缓存", {
            busy = true
            cleanCache { busy = false; rev++ }
          }, enabled = !engine.running() && !busy)
        },
        minHeight = 64.dp, divider = false,
      )
    }

    // 危险区
    Column(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 28.dp), horizontalAlignment = Alignment.CenterHorizontally) {
      LinkButton("删除全部数据", { confirmDeleteAll(busy) }, Ic.Trash, p.danger, 15, modifier = Modifier.heightIn(min = 48.dp))
      T("删掉所有虚拟手机和系统镜像，回到刚装好的样子", 12, p.text3, align = TextAlign.Center, modifier = Modifier.padding(top = 4.dp))
    }
  }
}

/** 堆叠条（高 16、圆角 8，段间隔 2，最窄 4dp）。只在组合变了才重画，画的时候不新建对象 */
@Composable
private fun StackedBar(segs: List<Pair<Long, Color>>, desc: String) {
  val p = LocalPal.current
  Canvas(
    Modifier.fillMaxWidth().height(16.dp).clip(RoundedCornerShape(8.dp)).background(p.card2)
      .then(if (p.dark) Modifier else Modifier.border(1.dp, p.border, RoundedCornerShape(8.dp)))
      .semantics {
        contentDescription = desc
        role = Role.Image
      },
  ) {
    var n = 0
    var total = 0L
    for (s in segs) if (s.first > 0) {
      n++
      total += s.first
    }
    if (n == 0) return@Canvas
    val gap = 2.dp.toPx()
    val minW = 4.dp.toPx()
    val avail = size.width - gap * (n - 1)
    var sum = 0f
    for (s in segs) if (s.first > 0) sum += maxOf(minW, avail * s.first / total)
    val k = if (sum > avail) avail / sum else 1f
    var x = 0f
    for (s in segs) if (s.first > 0) {
      val w = maxOf(minW, avail * s.first / total) * k
      drawRect(s.second, Offset(x, 0f), Size(w, size.height))
      x += w + gap
    }
  }
}

/** 图例一行：色块 + 名字（+「以后」）+ 右边的大小（没有就不画） */
@Composable
private fun LegendRow(color: Color, label: String, value: String?, badge: String? = null) {
  val p = LocalPal.current
  Row(Modifier.fillMaxWidth().heightIn(min = 36.dp), verticalAlignment = Alignment.CenterVertically) {
    Marker(color, padded = false)
    Spacer(Modifier.width(12.dp))
    Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
      T(label, 14, p.text, maxLines = 1)
      if (badge != null) {
        Spacer(Modifier.width(8.dp))
        Badge(badge)
      }
    }
    if (value != null) T(value, 14, p.text, mono = true, maxLines = 1)
  }
}

/** 10×10 的色块（图例、列表行的标记）。padded = 列表行里左右各留 6dp；图例贴着左边。浅色主题加一圈细边 */
@Composable
private fun Marker(color: Color, padded: Boolean = true) {
  val p = LocalPal.current
  val shape = RoundedCornerShape(3.dp)
  Box(
    Modifier.then(if (padded) Modifier.padding(horizontal = 6.dp) else Modifier).size(10.dp).clip(shape).background(color)
      .then(if (p.dark) Modifier else Modifier.border(1.dp, p.border, shape)),
  )
}

/** 虚拟手机的小图标（22×36）：正常是强调色边，上次开机失败是红边 */
@Composable
private fun PhoneGlyph(failed: Boolean) {
  val p = LocalPal.current
  val shape = RoundedCornerShape(6.dp)
  Box(Modifier.size(22.dp, 36.dp).clip(shape).background(p.thumbBg).border(2.dp, if (failed) p.dangerBorder else p.accent, shape))
}

/** 清理缓存：共享目录清空，App 缓存目录里除渲染器 gfx 文件以外的删掉。在后台做，做完回界面线程 */
private fun cleanCache(done: () -> Unit) {
  Thread({
    // 点开头的是正在用的（.run = 往虚拟机里送的命令，.clip = 剪贴板）：虚拟机开着时不能动，没开时开机会自己清
    engine.shareDir().listFiles()?.forEach { if (!(engine.running() && it.name.startsWith("."))) VmStore.deleteTree(it) }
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
    engine.downloading -> "正在下载，等下载停了再删"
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
  AppState.confirm("删除全部数据？", "所有虚拟手机、系统镜像、导入的 GSI 都删掉，回到第一次打开的样子。", "继续", danger = true) {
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
          if (ok) AppState.reset(Route.Welcome) else AppState.host.toast("没删干净，可以再试一次")
          deletingAll = false
        }
      }, "delete-all").start()
    }
  }
}
