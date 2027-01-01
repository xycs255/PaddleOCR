package com.xycs.vmbench

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.withContext

// 滑动测试（开发者选项 › 测试）：App 自己滑 20 秒，看每一帧卡在哪一段。做事的在 SlideTest，算账、写话的在 SlideLog。
// 「设置对比」：同一次开机里把一个设置来回换着滑，算差别是不是碰巧，在 SlideCompare。

@Composable
internal fun SlideTestScreen() {
  SubPage(stringResource(R.string.setting_dev_slide)) {
    item("run") { LiveTick { SlideRunCard() } }
    item("result") { LiveTick { SlideResult() } }
    item("vs") { LiveTick { SlideCompareCard() } }
  }
}

@Composable
private fun SlideRunCard() {
  val e = engine
  val t = e.slideTest
  Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    RunCard(null, stringResource(R.string.setting_slide_sub, SlideTest.SECS), t.cannot(), null, stringResource(R.string.setting_slide_open)) {
      e.current?.let {
        t.ready()
        AppState.go(Route.Screen(it.id))
      }
    }
    t.why?.let { w -> NoteText(stringResource(R.string.setting_slide_fail) + (engineNote(w)?.let { " · $it" } ?: "")) }
  }
}

/** 引擎里那几样（[SlideCompare.ITEMS]）的名字、旧和新两边的写法 */
private fun itemName(x: SlideCompare.Item) = Words.get(
  when (x) {
    SlideCompare.PICK -> R.string.setting_slide_pick
    SlideCompare.SHARE -> R.string.setting_slide_share
    SlideCompare.PIN -> R.string.setting_slide_pin
    else -> R.string.setting_slide_margin
  },
)

private fun itemSides(x: SlideCompare.Item) = when (x) {
  SlideCompare.PICK -> Words.get(R.string.setting_slide_old) + " / " + Words.get(R.string.setting_slide_new)
  SlideCompare.MARGIN -> Words.get(R.string.setting_slide_3ms) + " / " + Words.get(R.string.setting_slide_auto)
  else -> Say.of(x.name[0]) + " / " + Say.of(x.name[1])
}

/** 设置对比：一行一样，点了去画面里开始 */
@Composable
private fun SlideCompareCard() {
  val e = engine
  val t = e.slideTest
  val no = t.cannotCompare()
  val d by produceState<SlideCompare.Shown?>(null, t.seq) { value = withContext(UiIo.dispatcher) { t.compared() } }
  Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    GroupLabel(stringResource(R.string.setting_slide_vs))
    GlassGroup {
      for (x in SlideCompare.ITEMS) {
        val why = t.cannot(x)
        GlassRow(
          itemName(x), sub = if (why != null) whyText(why) else itemSides(x), value = if (why == null && no == null && t.canMore(x)) stringResource(R.string.setting_slide_again) else null,
          enabled = no == null && why == null,
          onClick = {
            e.current?.let { c ->
              t.ready(x)
              AppState.go(Route.Screen(c.id))
            }
          },
        )
      }
    }
    NoteText(if (no != null) whyText(no) else stringResource(R.string.setting_slide_vs_sub))
    d?.let { r ->
      ResultTitle(Say.of(r.title), { r.copy(e.deviceLine()) })
      ResultCard(r.verdict, whenText(r.time) + (engineNote(r.set)?.let { " · $it" } ?: "")) { for (n in r.notes) Txt(Say.of(n), Ty.Small, LocalPal.current.grey) }
      GlassGroup { for (x in r.rows) GlassRow(Say.of(x[0]), sub = Say.of(x[1]), arrow = false) }
    }
  }
}

private class SlideData(val now: SlideTest.Result?, val old: SlideTest.Result?, val text: String)

@Composable
private fun SlideResult() {
  val e = engine
  val t = e.slideTest
  val d by produceState<SlideData?>(null, t.seq) {
    value = withContext(UiIo.dispatcher) {
      val now = t.last()
      val old = t.before()
      SlideData(now, old, SlideTest.copyText(now, old, e.deviceLine()))
    }
  }
  val r = d?.now ?: return
  val old = d?.old
  Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    ResultTitle(stringResource(R.string.setting_t_result), { d?.text.orEmpty() })
    ResultCard(r.verdict(), testedText(r.time, r.app, r.set)) { if (old != null) Txt(Say.of(SlideTest.compare(r, old)), Ty.Small) }
    SlideTable(r)
    if (old != null) {
      GroupLabel(stringResource(R.string.setting_slide_prev))
      ResultCard(old.verdict(), testedText(old.time, old.app, old.set))
      SlideTable(old)
    }
  }
}

@Composable
private fun SlideTable(r: SlideTest.Result) {
  val rows = remember(r) { r.table() }
  GlassGroup { for (x in rows) GlassRow(Say.of(x[0]), sub = Say.of(x[1]), arrow = false) }
}

/** 从滑动测试进来的，画面底下一条「开始」；倒数完就收起来，不挡着、也不给画面添重画。盖在活的画面上，所以是实底，不做模糊 */
@Composable
internal fun SlideTestBar(modifier: Modifier) {
  val t = engine.slideTest
  val s by remember { derivedStateOf { AppState.tick; t.state() } }
  val left by remember { derivedStateOf { AppState.tick; t.left } }
  val from = remember { t.seq }
  // 滑完了、没滑成：回到结果那一页（从别处打开画面的不管）
  val done by remember { derivedStateOf { AppState.tick; t.state() == SlideTest.IDLE && AppState.stack.getOrNull(AppState.stack.lastIndex - 1) == Route.SlideTest && (t.seq != from || t.why != null) } }
  if (done) LaunchedEffect(Unit) { if (AppState.top is Route.Screen) AppState.back() }
  if (s != SlideTest.READY && s != SlideTest.COUNT) return
  val p = palOf(true)  // 画面页总是深色
  val display = LocalContext.current.let { PhoneScreen.main(it) }
  CompositionLocalProvider(LocalPal provides p) { Column(
    modifier.padding(Dim.Edge).fillMaxWidth().clip(RoundedCornerShape(Dim.RCard)).background(p.sheet.copy(alpha = 1f)).padding(16.dp),
    verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    val x = t.comparing()
    Column {
      if (x != null) Txt(itemName(x) + if (s == SlideTest.COUNT) " · " + stringResource(R.string.setting_t_step, t.part, SlideCompare.ORDER.size) else "", Ty.Sub, p.grey)
      Txt(if (s == SlideTest.COUNT) stringResource(R.string.setting_slide_count, left) else stringResource(R.string.setting_slide_ready), Ty.Row, p.ink)
    }
    if (s == SlideTest.READY) Two(bigText(), { SmallButton(stringResource(R.string.base_cancel), { t.cancel("没开始") }, it) }, { SmallButton(stringResource(R.string.setting_dev_start), { t.start(display) }, it, main = true) })
  } }
}
