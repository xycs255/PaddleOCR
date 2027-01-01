package com.xycs.vmbench

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/** 能选几核：手机有的才列。现在选着的不在里面也列出来 */
internal fun cpuPicks(maxCpus: Int, now: Int): List<Int> = (CPU_CHOICES.filter { it <= maxCpus } + now).distinct().sorted()

/** 能选多少内存：自动（0）、2 GB，和手机放得下的两档大的。现在选着的不在里面也列出来。auto = 「自动」现在给多少 */
internal fun memPicks(totalMb: Long, now: Int, auto: Int = VmStore.autoMemMb(totalMb).toInt()): List<Int> {
  val more = listOf(3072, 4096, 6144, 8192, 12288, 16384).filter { it > auto + 512 && it <= maxMem(totalMb) }.take(2)
  return listOf(0) + ((if (auto > VmStore.MIN_MEM_MB) listOf(VmStore.MIN_MEM_MB) else emptyList()) + more + now).filter { it > 0 }.distinct().sorted()
}

private fun maxMem(totalMb: Long) = maxOf(3072L, (totalMb - 3072) / 512 * 512).toInt()

private class HostMem(val total: Long, val avail: Long, val auto: Long, val byFree: Boolean, val system: String, val maker: Boolean)

private var lastMem: HostMem? = null  // 再进来时先用上次问到的，不闪

/** 选了画面大小：在「跟随手机」和固定的之间换过去时，手动定的显示大小改回自动（它是按 720 宽设计的，宽度变了还停在旧值就不对） */
internal fun pickRes(was: Int, now: Int, onRes: (Int) -> Unit, onDpi: (Int) -> Unit) {
  if (VmStore.isFollow(was) != VmStore.isFollow(now)) onDpi(0)
  onRes(now)
}

/** 内存滑块：自己画（轨道 6，圆点 22）。拖或点都行，按 stepMb 对齐；读屏当可调节的进度条 */
@Composable
fun MemorySlider(valueMb: Int, minMb: Int, maxMb: Int, stepMb: Int, enabled: Boolean, onChange: (Int) -> Unit, modifier: Modifier = Modifier) {
  val p = LocalPal.current
  val cur = rememberUpdatedState(onChange)
  val span = (maxMb - minMb).coerceAtLeast(1)
  val name = androidx.compose.ui.res.stringResource(R.string.system_mem)
  val frac = ((valueMb - minMb).toFloat() / span).coerceIn(0f, 1f)
  fun snap(v: Float): Int = (minMb + ((v * span / stepMb).roundToInt() * stepMb)).coerceIn(minMb, maxMb)
  Column(modifier.fillMaxWidth()) {
    Canvas(
      Modifier.fillMaxWidth().height(Dim.Touch)
        .semantics {
          contentDescription = name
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
      val c = if (enabled) p.accent else p.grey
      drawRoundRect(p.track, Offset(pad, cy - th / 2), Size(w, th), r)
      drawRoundRect(c, Offset(pad, cy - th / 2), Size(maxOf(th, w * frac), th), r)
      drawCircle(c, pad, Offset(pad + w * frac, cy))
    }
    Row {
      Txt(VmStore.memText(minMb.toLong()), Ty.Tab, p.grey, Modifier.weight(1f))
      Txt(VmStore.memText(maxMb.toLong()), Ty.Tab, p.grey)
    }
  }
}
