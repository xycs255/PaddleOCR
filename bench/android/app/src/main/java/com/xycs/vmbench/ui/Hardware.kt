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

private class HostMem(val total: Long, val auto: Int, val avail: Long)

/**
 * 四组选项，直接放在页面上（没有卡片底）：核数；内存自动或者自己定（拖滑块，太大了会提醒）；屏幕跟随手机（四档清晰度）或者固定的；显示大小一行。
 * enabled = false 时全部不可改（开着的虚拟手机）；lockedHint = 在最上面说一句为什么（页面自己说了就传 false）。
 */
@Composable
fun HardwareCard(
  cpus: Int,
  memMb: Int,
  res: Int,
  dpi: Int,
  enabled: Boolean,
  onCpus: (Int) -> Unit,
  onMem: (Int) -> Unit,
  onRes: (Int) -> Unit,
  onDpi: (Int) -> Unit,
  lockedHint: Boolean = false,
) {
  val p = LocalPal.current
  val edge = Modifier.padding(horizontal = Dim.Edge).padding(top = 10.dp)
  Column {
    if (lockedHint) Txt("开着时硬件不能改，先关机。", Ty.Body, p.grey, Modifier.padding(horizontal = Dim.Edge))

    // 处理器
    // 准确的核数要读一个系统文件，放后台；读出来前先用进程看到的
    val seen = remember { Runtime.getRuntime().availableProcessors().let { minOf(it, VmStore.KERNEL_MAX_CPUS) to it } }
    val (maxC, cores) = rememberOff(seen) { VmStore.maxCpus() to VmStore.hostCores() }
    val list = CPU_CHOICES.filter { it <= maxC }.ifEmpty { listOf(maxC) }
    HwTitle(Ic.Chip, "处理器", "你的手机有 $cores 核")
    OptionGroup(
      list.map { Option("$it 核", when { it == list.first() && list.size > 1 -> "省电"; it >= cores -> "全部核心"; it >= 6 -> "多开应用"; else -> "平时够用" }) },
      list.indexOf(cpus), { onCpus(list[it]) }, edge, enabled, "处理器",
    )

    MemoryPart(memMb, enabled, onMem, edge)
    ScreenPart(res, enabled, onRes, edge)

    val items = VmStore.DPIS.map { if (it == 0) "自动（${VmStore.autoDpiForRes(res)}）" else "$it" }
    val at = VmStore.DPIS.indexOf(dpi).coerceAtLeast(0)
    ListGroup(Modifier.padding(top = 8.dp)) {
      ListRow(
        "显示大小（DPI）", "越大，字和图标越大", value = if (enabled) items[at] else "先关机", icon = Ic.Gauge, chevron = true, enabled = enabled, divider = false,
        onClick = { AppState.choose("显示大小（DPI）", items, at) { onDpi(VmStore.DPIS[it]) } },
      )
    }
  }
}

@Composable
private fun HwTitle(icon: ImageVector, text: String, hint: String?) = SectionTitle(text, icon = icon, hint = hint, top = 18.dp)

@Composable
private fun MemoryPart(memMb: Int, enabled: Boolean, onMem: (Int) -> Unit, edge: Modifier) {
  val p = LocalPal.current
  // 有虚拟机开着（不一定是这一台）：手机可用的内存被它占了一大块，换开这一台前它要先关，不拿来比
  val idle by remember { derivedStateOf { AppState.tick; !engine.running() && !engine.busy } }
  // 手机一共多少、现在可用多少都要问系统（binder）
  val h = rememberOff<HostMem?>(null, idle) { store.totalRamMb().let { HostMem(it, VmStore.autoMemMb(it).toInt(), if (idle) store.availRamMb() else 0L) } } ?: run {
    HwTitle(Ic.MemoryBars, "内存", null)
    return
  }
  val min = VmStore.MIN_MEM_MB
  val max = maxOf(3072L, (h.total - 3072) / 512 * 512).toInt()
  val mem = (if (memMb > 0) memMb else h.auto).coerceIn(min, max)
  var last by remember { mutableStateOf(mem) }  // 在「自动」和「自己定」之间切换，回来还是刚才那个数
  if (memMb > 0) last = mem
  HwTitle(Ic.MemoryBars, "内存", "你的手机有 " + VmStore.memText(h.total / 512 * 512))
  OptionGroup(
    listOf(Option("自动", VmStore.memText(h.auto.toLong()) + "，推荐"), Option("自己定", if (memMb > 0) VmStore.memText(mem.toLong()) else "拖着选")),
    if (memMb > 0) 1 else 0, { onMem(if (it == 0) 0 else last) }, edge, enabled, "内存",
  )
  if (memMb > 0) MemorySlider(mem, min, max, 512, enabled, onMem, Modifier.padding(horizontal = Dim.Edge).padding(top = 8.dp))
  val warn = MemGive.warn(mem.toLong(), h.total, h.avail, memMb == 0)
  if (warn != null) Row(Modifier.padding(horizontal = Dim.Edge).padding(top = 10.dp)) {
    AppIcon(Ic.Warn, null, p.ink, Dim.IconRow)
    Spacer(Modifier.width(Dim.IconGap))
    Txt(warn, Ty.Body, p.ink, Modifier.weight(1f))
  } else Txt("用到才真正占用", Ty.Small, p.grey, Modifier.padding(horizontal = Dim.Edge).padding(top = 8.dp))
}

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
