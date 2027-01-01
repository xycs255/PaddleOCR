package com.xycs.vmbench

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

// 几个「测一下」的页（自检、内核能力、同址逐项测试、GPU 直通测试、机制测试）共用的块：要做什么的卡、一项一行的结果、等宽字的输出。

/** 正在测：标题、进度（null = 不知道还有多少）、下面一句话 */
internal class Running(val title: String, val frac: Float?, val text: String, val cancelable: Boolean, val still: Boolean = false)

/** 引擎后台活的进度（jobDone / jobAll）；不知道一共多少时是 null */
internal fun jobFrac(): Float? = if (engine.jobAll > 0) (engine.jobDone.toFloat() / engine.jobAll).coerceIn(0f, 1f) else null

/** 要做什么 + 开始按钮；测着的时候换成进度和取消。why = 现在不能开始的原因，写在按钮上面：按钮是灰的，先看到为什么 */
@Composable
internal fun RunCard(title: String, text: String, button: String, why: String?, running: Running?, onCancel: () -> Unit = { engine.cancelJob() }, onRun: () -> Unit) {
  val p = LocalPal.current
  AppCard(Modifier.padding(top = 4.dp), padding = androidx.compose.foundation.layout.PaddingValues(20.dp)) {
    if (running != null) {
      Txt(running.title, Ty.Section, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
      if (!running.still) ProgressBar(running.frac, modifier = Modifier.padding(top = 12.dp), desc = "进度")
      Txt(running.text, Ty.Body, p.grey, Modifier.padding(top = 12.dp))
      PillButton("取消", onCancel, Modifier.fillMaxWidth().padding(top = 16.dp), PillKind.Secondary, enabled = running.cancelable)
      return@AppCard
    }
    Txt(title, Ty.Section)
    Txt(text, Ty.Body, p.grey, Modifier.padding(top = 4.dp))
    if (why != null) Callout(why, Tone.Warn, Ic.Warn, modifier = Modifier.padding(top = 12.dp))
    PillButton(button, onRun, Modifier.fillMaxWidth().padding(top = 16.dp), enabled = why == null)
  }
}

/**
 * 「要先停用子进程限制」：没停用、又用得到（show，默认是选了快速模式）时才出现，没有就不占地方。
 * 开很短的虚拟机也受它管。自己读 tick：从「开发与测试」回来、换了模式都重新判断
 */
@Composable
internal fun LimitNote(show: Boolean? = null, modifier: Modifier = Modifier) {
  val off = rememberOff<Boolean?>(null, AppState.tick) { phantomLimitOff() }
  if (off == false && (show ?: (engine.runMode() == 1)))
    Callout(
      "要先停用子进程限制，不然" + if (show == null) "快速模式开不了机" else "测不了", Tone.Warn, Ic.Warn, CalloutStyle.Box,
      action = "去设置" to { AppState.host.openDevSettings() }, modifier = modifier.padding(top = 12.dp),
    )
}

/** 结果最上面那几行：结论、什么时候测的、是不是旧版本测的 */
@Composable
internal fun ResultHead(summary: String, bad: Boolean, meta: String, old: Boolean) {
  val p = LocalPal.current
  Column(Modifier.padding(horizontal = Dim.Edge).padding(bottom = 8.dp)) {
    Txt(summary, Ty.Note, if (bad) p.red else p.ink)
    Txt(meta, Ty.Small, p.grey, Modifier.padding(top = 2.dp))
    if (old) Txt(CohostCheck.OLD, Ty.Small, p.ink)
  }
}

/** 一项的结果：左边两个字（通过 / 没过），右边名字、原因、留意的话、原样的几行输出。放在 ListGroup 里 */
@Composable
internal fun ResultRow(
  mark: String, color: Color, title: String, why: String = "", notes: List<String> = emptyList(), raw: String = "", divider: Boolean = true, onClick: (() -> Unit)? = null,
) {
  val p = LocalPal.current
  val big = bigText()
  RowFrame(null, 56.dp, divider, click = Modifier.tap(onClick, area = true)) {
    Column(Modifier.weight(1f)) {
      Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Txt(mark, Ty.Link, color, Modifier.widthIn(min = if (big) 56.dp else 42.dp).padding(top = 2.dp), maxLines = 1)
        Column(Modifier.weight(1f)) {
          Txt(title, Ty.Row)
          if (why.isNotEmpty()) Txt(why, Ty.Small, p.grey)
          for (n in notes) Txt("留意：$n", Ty.Small, p.ink)
        }
      }
      if (raw.isNotEmpty()) RawBox(raw, Modifier.padding(top = 8.dp, bottom = 4.dp))
    }
    if (onClick != null) {
      Spacer(Modifier.width(8.dp))
      AppIcon(Ic.Chevron, null, p.grey, 20.dp)
    }
  }
}

/** 程序的原样输出：等宽字，太宽就横着滑。左右不留边 */
@Composable
internal fun RawBox(text: String, modifier: Modifier = Modifier) {
  val p = LocalPal.current
  Box(modifier.fillMaxWidth().clip(RoundedCornerShape(Dim.ROption)).background(p.console).horizontalScroll(rememberScrollState()).padding(12.dp)) {
    CodeText(text, 12, p.onConsole)
  }
}

/** 页面最下面、列表下面的一句说明 */
@Composable
internal fun FootNote(text: String, modifier: Modifier = Modifier) {
  Txt(text, Ty.Small, LocalPal.current.grey, modifier.padding(horizontal = Dim.Edge).padding(top = 12.dp))
}
