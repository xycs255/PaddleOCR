package com.xycs.vmbench

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

// 硬件卡（这台的设置 / 新建时的硬件页共用）：处理器、内存、屏幕、DPI。

/** 屏幕第一层：跟随手机 + 三个固定预设（和 VmStore.RES 的下标错一位） */
private val RES_LABEL = arrayOf("720p", "1080p", "1080 长屏")

/**
 * 硬件卡：核数分段、内存滑块（超过手机内存 45% 标橙并提醒）、屏幕分段（跟随手机 + 质量档，或 VmStore.RES 的固定预设）、DPI 一行（点开选）。
 * enabled = false 时全部不可改（开着的虚拟手机）；lockedHint 是顶上那行「开着时不能改」（页面自己有提示就传 false）。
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
  lockedHint: Boolean = !enabled,
) {
  val p = LocalPal.current
  val maxC = VmStore.maxCpus()
  val cpuList = CPU_CHOICES.filter { it <= maxC }.ifEmpty { listOf(maxC) }
  val total = store.totalRamMb()
  val maxMem = maxOf(3072L, (total - 3072) / 512 * 512).toInt()
  val mem = (if (memMb > 0) memMb else VmStore.autoMemMb(total).toInt()).coerceIn(VmStore.MIN_MEM_MB, maxMem)
  val heavy = mem > total * 0.45
  // 有虚拟机开着（不一定是这一台）：手机可用的内存被它占了一大块，换开这一台前它要先关，不拿来比
  val idle by remember { derivedStateOf { AppState.tick; !engine.running() && !engine.busy } }
  val avail = remember(idle) { if (idle) store.availRamMb() else 0L }
  val memWarn = MemGive.warn(mem.toLong(), total, avail, memMb == 0)
  val amber = if (maxMem > VmStore.MIN_MEM_MB) ((total * 0.45 - VmStore.MIN_MEM_MB) / (maxMem - VmStore.MIN_MEM_MB)).toFloat().coerceIn(0f, 1f) else -1f
  val follow = VmStore.isFollow(res)
  val r = VmStore.sizeOf(res)
  val host = VmStore.hostInfo()
  val dpiItems = VmStore.DPIS.map { if (it == 0) "自动（${VmStore.autoDpiForRes(res)}）" else "$it" }
  val dpiIdx = VmStore.DPIS.indexOf(dpi).coerceAtLeast(0)
  AppCard(padding = androidx.compose.foundation.layout.PaddingValues(horizontal = 18.dp, vertical = 16.dp)) {
    if (lockedHint) {
      Row(Modifier.padding(bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        AppIcon(Ic.Lock, null, p.text3, 14.dp)
        Spacer(Modifier.width(6.dp))
        T("开着时硬件不能改，关机后再改", 12, p.text3)
      }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
      T("处理器", 15, p.text, FontWeight.SemiBold, modifier = Modifier.weight(1f))
      T("手机有 ${VmStore.hostCores()} 核", 12, p.text3)
    }
    Spacer(Modifier.height(10.dp))
    SegTabs(cpuList.map { "$it 核" }, cpuList.indexOf(cpus).coerceAtLeast(0), { onCpus(cpuList[it]) }, enabled, 44.dp)
    Spacer(Modifier.height(22.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
      T("内存", 15, p.text, FontWeight.SemiBold, modifier = Modifier.weight(1f))
      // 拖过滑块就成了固定值，要有回到自动的路
      if (memMb != 0 && enabled) LinkButton("恢复自动", { onMem(0) }, size = 13)
      if (memMb == 0) T("自动 · ", 13, p.text2)
      T(VmStore.memText(mem.toLong()), 15, if (heavy) p.warn else p.accentText, FontWeight.Medium, mono = true)
    }
    Spacer(Modifier.height(4.dp))
    MemorySlider(mem, VmStore.MIN_MEM_MB, maxMem, 512, amber, enabled, onMem)
    if (memWarn != null) Callout(memWarn, Tone.Warn, Ic.AlertTriangle, CalloutStyle.Strip)
    else T("手机共 ${VmStore.memText(total / 512 * 512)}，用到才真正占用", 12, p.text3)
    Spacer(Modifier.height(22.dp))
    T("屏幕", 15, p.text, FontWeight.SemiBold)
    Spacer(Modifier.height(10.dp))
    // 第一层：跟随手机（画面铺满、不拉伸）/ 固定预设（在这台手机上会留黑边）
    SegTabs(
      listOf("跟随手机") + VmStore.RES.indices.map { RES_LABEL.getOrNull(it) ?: "${VmStore.RES[it][0]}×${VmStore.RES[it][1]}" },
      if (follow) 0 else res + 1,
      { onRes(if (it == 0) VmStore.followRes(VmStore.followQuality(res)) else it - 1) },
      enabled, 44.dp,
    )
    if (follow) {
      // 第二层：清晰度档位（宽 720 / 900 / 1080 / 手机原生）
      Spacer(Modifier.height(8.dp))
      SegTabs(
        (0 until GuestGeometry.Q_COUNT).map { GuestGeometry.qualityLabel(it) },
        VmStore.followQuality(res), { onRes(VmStore.followRes(it)) }, enabled, 40.dp,
      )
    }
    Spacer(Modifier.height(6.dp))
    if (follow) {
      T("${r[0]}×${r[1]} · 手机 ${host[0]}×${host[1]}。画面按手机屏幕的比例铺满、不拉伸；越高越清楚，也越吃手机 GPU，流畅最顺", 12, p.text3, lineHeight = 17)
    } else {
      T("${r[0]}×${r[1]}。在这台手机上画面会留黑边（不拉伸）；选「跟随手机」可以铺满。越高越清楚，也越吃手机 GPU；720p 最流畅", 12, p.text3, lineHeight = 17)
    }
    T("改了要重新开机；和这次打开 App 时用过的分辨率不同的话要重开 App", 12, p.text3, lineHeight = 17)
    Spacer(Modifier.height(8.dp))
    Row(
      Modifier.fillMaxWidth().heightIn(min = 56.dp)
        .tap(if (enabled) ({ AppState.choose("DPI（显示大小）", dpiItems, dpiIdx) { onDpi(VmStore.DPIS[it]) } }) else null, enabled, Role.Button)
        .alpha(if (enabled) 1f else 0.55f),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Column(Modifier.weight(1f)) {
        T("DPI（显示大小）", 15, p.text, FontWeight.SemiBold)
        T("越大字和图标越大", 12, p.text2)
      }
      T(dpiItems[dpiIdx], 14, p.text2, maxLines = 1)
      if (enabled) {
        Spacer(Modifier.width(6.dp))
        AppIcon(Ic.Chevron, null, p.text3, 18.dp)
      }
    }
  }
}

/**
 * 内存滑块：自己画（轨道 6dp、圆钮 20dp、橙色刻度标出「手机内存 45%」的位置，超过的那一段淡橙）。
 * 拖或点都行，按 stepMb 对齐；读屏当可调节的进度条。amberFrac < 0 = 不画刻度。
 */
@Composable
fun MemorySlider(
  valueMb: Int,
  minMb: Int,
  maxMb: Int,
  stepMb: Int,
  amberFrac: Float,
  enabled: Boolean,
  onChange: (Int) -> Unit,
  modifier: Modifier = Modifier,
) {
  val p = LocalPal.current
  val cur = rememberUpdatedState(onChange)
  val span = (maxMb - minMb).coerceAtLeast(1)
  val frac = ((valueMb - minMb).toFloat() / span).coerceIn(0f, 1f)
  fun snap(v: Float): Int = (minMb + ((v * span / stepMb).roundToInt() * stepMb)).coerceIn(minMb, maxMb)
  BoxWithConstraints(modifier.fillMaxWidth().height(76.dp)) {
    val pad: Dp = 12.dp
    val trackW = maxWidth - pad * 2
    if (amberFrac >= 0f) {
      T("45%", 11, p.warn, mono = true, modifier = Modifier.offset(x = pad + trackW * amberFrac - 12.dp, y = 0.dp))
    }
    Canvas(
      Modifier.fillMaxWidth().height(44.dp).offset(y = 18.dp)
        .semantics {
          contentDescription = "内存"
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
            val padPx = 12.dp.toPx()
            fun at(x: Float) = snap(((x - padPx) / (size.width - padPx * 2)).coerceIn(0f, 1f))
            val down = awaitFirstDown()
            cur.value(at(down.position.x))
            drag(down.id) {
              cur.value(at(it.position.x))
              it.consume()
            }
          }
        },
    ) {
      val padPx = pad.toPx()
      val w = size.width - padPx * 2
      val cy = size.height / 2
      val th = 6.dp.toPx()
      val rr = CornerRadius(th / 2)
      drawRoundRect(p.track, Offset(padPx, cy - th / 2), Size(w, th), rr)
      val ax = padPx + w * amberFrac
      if (amberFrac in 0f..0.999f) drawRoundRect(p.warn.copy(alpha = 0.3f), Offset(ax, cy - th / 2), Size(padPx + w - ax, th), rr)
      val heavy = amberFrac in 0f..1f && frac > amberFrac
      val fillCol = (if (heavy) p.warn else p.accent).copy(alpha = if (enabled) 1f else 0.45f)
      drawRoundRect(fillCol, Offset(padPx, cy - th / 2), Size(maxOf(th, w * frac), th), rr)
      if (amberFrac >= 0f) drawRoundRect(p.warn, Offset(ax - 1.dp.toPx(), cy - 10.dp.toPx()), Size(2.dp.toPx(), 20.dp.toPx()), CornerRadius(1.dp.toPx()))
      val tx = padPx + w * frac
      drawCircle(p.card, 12.dp.toPx(), Offset(tx, cy))
      drawCircle(if (enabled) p.text else p.text3, 8.dp.toPx(), Offset(tx, cy))
    }
    Row(Modifier.fillMaxWidth().offset(y = 60.dp).padding(horizontal = pad)) {
      T(VmStore.memText(minMb.toLong()), 11, p.text3, mono = true, modifier = Modifier.weight(1f))
      T(VmStore.memText(maxMb.toLong()), 11, p.text3, mono = true)
    }
  }
}
