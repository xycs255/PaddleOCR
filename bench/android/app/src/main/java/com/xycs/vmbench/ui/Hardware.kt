package com.xycs.vmbench

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

// 硬件（这台的设置、新建时共用，样子按 v147 样稿 FNew）：处理器、内存、屏幕、显示大小。

/** 固定的分辨率（和 VmStore.RES 的下标一样） */
private val RES_LABEL = arrayOf("720p", "1080p", "1080 长屏")

private val EDGE = Modifier.padding(horizontal = Dim.Edge)
private val UNDER = EDGE.padding(top = 10.dp)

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

/** 能选多少内存：自动、2 GB，和手机放得下的两档大的；说明按占手机内存的多少写。现在选着的不在里面也列出来。auto = 「自动」现在给多少 */
internal fun memPicks(totalMb: Long, now: Int, auto: Int = VmStore.autoMemMb(totalMb).toInt()): List<Pair<Int, String>> {
  val more = listOf(3072, 4096, 6144, 8192, 12288, 16384).filter { it > auto + 512 && it <= maxMem(totalMb) }.take(2)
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

private fun maxMem(totalMb: Long) = maxOf(3072L, (totalMb - 3072) / 512 * 512).toInt()

/** 处理器：新建页和这台的设置是同一个 */
@Composable
internal fun CpuPart(cpus: Int, enabled: Boolean, onCpus: (Int) -> Unit) {
  // 准确的核数要读一个系统文件，放后台；读出来前先用进程看到的
  val seen = remember { Runtime.getRuntime().availableProcessors().let { minOf(it, VmStore.KERNEL_MAX_CPUS) to it } }
  val (max, cores) = rememberOff(seen) { VmStore.maxCpus() to VmStore.hostCores() }
  val l = cpuPicks(max, cores, cpus)
  Column {
    HwTitle(Ic.Chip, "处理器", "你的手机有 $cores 核")
    OptionGroup(l.map { Option("${it.first} 核", it.second) }, l.indexOfFirst { it.first == cpus }, { onCpus(l[it].first) }, UNDER, enabled, "处理器")
  }
}

private class HostMem(val total: Long, val avail: Long, val auto: Long, val byFree: Boolean, val system: String)

private var lastMem: HostMem? = null  // 再进来时先用上次问到的，不闪

/** 内存：几档常用的，要别的数点「自己定」拖滑块；太大了会提醒。新建页和这台的设置是同一个 */
@Composable
internal fun MemPart(memMb: Int, system: String, enabled: Boolean, onMem: (Int) -> Unit) {
  val p = LocalPal.current
  // 有虚拟机开着（不一定是这一台）：手机可用的内存被它占了一大块，换开这一台前它要先关，不拿来比
  val idle by remember { derivedStateOf { AppState.tick; !engine.running() && !engine.busy } }
  // 手机一共多少、现在可用多少都要问系统（binder）
  val h = rememberOff(lastMem?.takeIf { it.system == system }, idle, system) { HostMem(store.totalRamMb(), if (idle) store.availRamMb() else 0L, store.autoMb(system), store.autoByFree(system), system).also { lastMem = it } }
  Column {
    HwTitle(Ic.MemoryBars, "内存", h?.let { "你的手机有 " + VmStore.memText(it.total / 512 * 512) })
    if (h == null) return@Column
    var fine by remember { mutableStateOf(false) }
    val l = memPicks(h.total, if (fine) 0 else memMb, h.auto.toInt())  // 正在拖的数写在滑块上面，不跟着加一格
    OptionGroup(
      l.map { Option(if (it.first == 0) "自动" else VmStore.memText(it.first.toLong()), it.second) }, l.indexOfFirst { it.first == memMb }, { onMem(l[it].first) }, UNDER, enabled, "内存",
    )
    val mem = if (memMb > 0) memMb.toLong() else h.auto
    if (fine) {
      Txt("自己定：" + VmStore.memText(mem), Ty.Link, modifier = UNDER)
      MemorySlider(mem.toInt().coerceIn(VmStore.MIN_MEM_MB, maxMem(h.total)), VmStore.MIN_MEM_MB, maxMem(h.total), 512, enabled, onMem, EDGE)
    }
    val warn = MemGive.warn(mem, h.total, h.avail, memMb == 0)
    Row(EDGE.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
      Txt(warn ?: if (memMb == 0 && h.byFree) "开机时按手机剩多少内存再定，用到才真正占用" else "用到才真正占用", Ty.Small, if (warn != null) p.ink else p.grey, Modifier.weight(1f).padding(top = 8.dp, bottom = 4.dp))
      if (enabled && !fine) {
        Spacer(Modifier.width(12.dp))
        LinkButton("自己定", { fine = true }, pad = 0.dp)
      }
    }
  }
}

/** 屏幕：跟随手机（四档清晰度）或者固定的；下面一行显示大小。新建的「更多设置」和这台的设置是同一个 */
@Composable
internal fun ScreenParts(res: Int, dpi: Int, enabled: Boolean, onRes: (Int) -> Unit, onDpi: (Int) -> Unit) = Column {
  ScreenPart(res, enabled, onRes, UNDER)
  val items = VmStore.DPIS.map { if (it == 0) "自动（${VmStore.autoDpiForRes(res)}）" else "$it" }
  val at = VmStore.DPIS.indexOf(dpi).coerceAtLeast(0)
  ListGroup(Modifier.padding(top = 8.dp)) {
    ListRow(
      "显示大小（DPI）", "越大，字和图标越大", value = if (enabled) items[at] else "先关机", icon = Ic.Gauge, chevron = true, enabled = enabled, divider = false,
      onClick = { AppState.choose("显示大小（DPI）", items, at) { onDpi(VmStore.DPIS[it]) } },
    )
  }
}

@Composable
private fun HwTitle(icon: ImageVector, text: String, hint: String?) = SectionTitle(text, icon = icon, hint = hint, top = 22.dp)

@Composable
private fun ScreenPart(res: Int, enabled: Boolean, onRes: (Int) -> Unit, edge: Modifier) {
  val p = LocalPal.current
  val follow = VmStore.isFollow(res)
  val r = VmStore.sizeOf(res)
  val host = VmStore.hostInfo()
  HwTitle(Ic.Screen, "屏幕", "${r[0]}×${r[1]}")
  // 第一层：跟随手机（画面铺满、不拉伸）/ 固定的（在这台手机上会留黑边）
  SegTabs(
    listOf("跟随手机") + VmStore.RES.indices.map { RES_LABEL.getOrNull(it) ?: "${VmStore.RES[it][0]}×${VmStore.RES[it][1]}" },
    if (follow) 0 else res + 1, { onRes(if (it == 0) VmStore.followRes(VmStore.followQuality(res)) else it - 1) }, enabled, modifier = edge,
  )
  // 第二层：清晰度（宽 720 / 900 / 1080 / 手机原生）
  if (follow) SegTabs(
    (0 until GuestGeometry.Q_COUNT).map { GuestGeometry.qualityLabel(it) }, VmStore.followQuality(res), { onRes(VmStore.followRes(it)) }, enabled,
    modifier = Modifier.padding(horizontal = Dim.Edge).padding(top = 8.dp),
  )
  Txt(
    (if (follow) "按你手机的屏幕（${host[0]}×${host[1]}）铺满，不拉伸。" else "在你的手机上会留黑边，不拉伸；选「跟随手机」可以铺满。") +
      "越高越清楚，也越吃手机的 GPU。改了要重新开机，和这次打开 App 以后用过的不一样时还要重开 App。",
    Ty.Small, p.grey, Modifier.padding(horizontal = Dim.Edge).padding(top = 8.dp),
  )
}

/** 内存滑块：自己画（轨道 6，圆点 22）。拖或点都行，按 stepMb 对齐；读屏当可调节的进度条 */
@Composable
fun MemorySlider(valueMb: Int, minMb: Int, maxMb: Int, stepMb: Int, enabled: Boolean, onChange: (Int) -> Unit, modifier: Modifier = Modifier) {
  val p = LocalPal.current
  val cur = rememberUpdatedState(onChange)
  val span = (maxMb - minMb).coerceAtLeast(1)
  val frac = ((valueMb - minMb).toFloat() / span).coerceIn(0f, 1f)
  fun snap(v: Float): Int = (minMb + ((v * span / stepMb).roundToInt() * stepMb)).coerceIn(minMb, maxMb)
  Column(modifier.fillMaxWidth()) {
    Canvas(
      Modifier.fillMaxWidth().height(Dim.Touch)
        .semantics {
          contentDescription = "内存"
          stateDescription = VmStore.memText(valueMb.toLong())
          progressBarRangeInfo = ProgressBarRangeInfo(valueMb.toFloat(), minMb.toFloat()..maxMb.toFloat(), (span / stepMb - 1).coerceAtLeast(0))
          setProgress { target ->
            if (!enabled) false else {
              cur.value(snap((target - minMb) / span))
              true
            }
          }
        }
        .pointerInput(enabled, minMb, maxMb, stepMb) {
          if (!enabled) return@pointerInput
          awaitEachGesture {
            val pad = 11.dp.toPx()
            fun at(x: Float) = snap(((x - pad) / (size.width - pad * 2)).coerceIn(0f, 1f))
            val down = awaitFirstDown()
            cur.value(at(down.position.x))
            drag(down.id) {
              cur.value(at(it.position.x))
              it.consume()
            }
          }
        },
    ) {
      val pad = 11.dp.toPx()
      val w = size.width - pad * 2
      val cy = size.height / 2
      val th = 6.dp.toPx()
      val r = CornerRadius(th / 2)
      val c = if (enabled) p.violet else p.edge
      drawRoundRect(p.tonal, Offset(pad, cy - th / 2), Size(w, th), r)
      drawRoundRect(c, Offset(pad, cy - th / 2), Size(maxOf(th, w * frac), th), r)
      drawCircle(c, pad, Offset(pad + w * frac, cy))
    }
    Row {
      Txt(VmStore.memText(minMb.toLong()), Ty.Tab, p.grey, Modifier.weight(1f))
      Txt(VmStore.memText(maxMb.toLong()), Ty.Tab, p.grey)
    }
  }
}
