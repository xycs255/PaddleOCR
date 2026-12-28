package com.xycs.vmbench

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.withContext

// 滑动测试（开发与测试 → 测试）：App 自己滑 20 秒，看每一帧卡在哪一段。做事的在 SlideTest，算账、写话的在 SlideLog。
// 「比一比」：同一次开机里把一个设置来回换着滑，算差别是不是碰巧，在 SlideCompare。

@Composable
internal fun SlideTestScreen() {
  AppPage(header = { BackHeader(SlideTest.TITLE) }) {
    item("run") { LiveTick { SlideRunCard() } }
    item("result") { LiveTick { SlideResult() } }
    item("vs") { LiveTick { SlideCompareCard() } }
  }
}

@Composable
private fun SlideRunCard() {
  AppState.tick
  val e = engine
  val t = e.slideTest
  val no = t.cannot()
  RunCard(
    "滑起来卡在哪一段",
    "去虚拟机里翻到一个长列表（比如「设置」），点下面的「开始」。App 自己上下滑 ${SlideTest.SECS} 秒，手别碰屏幕，也别切走。" +
      "滑完自动回到这里，出一张表和一句结论。每次的动作一样，改一个设置前后各测一次，就能比。",
    "去虚拟机的画面", no, null,
  ) {
    e.current?.let {
      t.ready()
      AppState.go(Route.Screen(it.id))
    }
  }
  t.why?.let { FootNote("上次没做完：$it") }
}

/** 比一比：一行一样，点了去画面里开始 */
@Composable
private fun SlideCompareCard() {
  AppState.tick
  val e = engine
  val t = e.slideTest
  val no = t.cannotCompare()
  val d by produceState<SlideCompare.Shown?>(null, t.seq) { value = withContext(UiIo.dispatcher) { t.compared() } }
  Column(Modifier.fillMaxWidth()) {
    SectionLabel(SlideCompare.TITLE)
    FootNote("不用重开机：App 把一个设置来回换，旧、新、新、旧各滑一段，算出差别是不是碰巧。一轮约 2 分钟，手别碰屏幕。到桌面三分钟以后才能比，再早系统还在忙，比不准。比完、没比完都会换回原来的，默认的设置不改。", Modifier.padding(bottom = 12.dp))
    ListGroup(Modifier.padding(bottom = 12.dp)) {
      SlideCompare.ITEMS.forEachIndexed { i, x ->
        val why = t.cannot(x)
        ListRow(
          x.title, why ?: "${x.name[0]} 和 ${x.name[1]}。${x.say}", value = if (why == null && no == null && t.canMore(x)) "再比一轮" else null,
          chevron = true, enabled = no == null && why == null, divider = i < SlideCompare.ITEMS.lastIndex,
          onClick = {
            e.current?.let { c ->
              t.ready(x)
              AppState.go(Route.Screen(c.id))
            }
          },
        )
      }
    }
    if (no != null) FootNote("现在比不了：$no", Modifier.padding(bottom = 12.dp))
    d?.let { r ->
      SectionLabel("比出来的：${r.title}") { LinkButton("复制", { AppState.host.copy(r.copy(e.deviceLine())) }, pad = 0.dp) }
      ResultHead(r.verdict, false, "${relTime(r.time)}，${r.set}", false)
      ListGroup(Modifier.padding(bottom = 4.dp)) { r.rows.forEachIndexed { i, x -> ListRow(x[0], x[1], divider = i < r.rows.lastIndex) } }
      r.notes.forEach { FootNote(it) }
    }
  }
}

private class SlideData(val now: SlideTest.Result?, val old: SlideTest.Result?, val text: String)

@Composable
private fun SlideResult() {
  AppState.tick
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
  Column(Modifier.fillMaxWidth()) {
    SectionLabel("结果") { LinkButton("复制", { AppState.host.copy(d?.text.orEmpty()) }, pad = 0.dp) }
    ResultHead(r.verdict(), false, "${relTime(r.time)}，App ${r.app}。${r.set}", false)
    if (old != null) FootNote(SlideTest.compare(r, old), Modifier.padding(bottom = 12.dp))
    SlideTable(r)
    if (old != null) {
      SectionLabel("上一次")
      ResultHead(old.verdict(), false, "${relTime(old.time)}，App ${old.app}。${old.set}", false)
      SlideTable(old)
    }
    FootNote("「隔得太久」是两帧之间超过一帧半，后面写的是这一帧在哪一段耽误了。每一次滑动的数字在「复制」里。")
  }
}

@Composable
private fun SlideTable(r: SlideTest.Result) {
  val rows = remember(r) { r.table() }
  ListGroup(Modifier.padding(bottom = 12.dp)) {
    rows.forEachIndexed { i, x -> ListRow(x[0], x[1], divider = i < rows.lastIndex) }
  }
}

/** 从滑动测试进来的，画面底下一条「开始」；倒数完就收起来，不挡着、也不给画面添重画 */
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
    modifier.padding(Dim.Edge).fillMaxWidth().clip(RoundedCornerShape(Dim.RCard)).background(p.surface.copy(alpha = 0.95f)).padding(16.dp),
    verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    val x = t.comparing()
    if (s == SlideTest.COUNT) Txt(
      if (x == null) "$left 秒后开始滑，手别碰屏幕，${SlideTest.SECS} 秒就好" else "比一比「${x.title}」：第 ${t.part} 段，共 ${SlideCompare.ORDER.size} 段，$left 秒后开始滑。手一直别碰屏幕",
      Ty.Note, p.ink,
    )
    else Txt((if (x == null) "" else "比一比「${x.title}」，约 2 分钟。") + "先翻到一个能上下滑的长列表，比如「设置」，停在最上面，再点开始", Ty.Note, p.ink)
    if (s == SlideTest.READY) Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
      PillButton("不测了", { t.cancel("没开始") }, Modifier.weight(1f), PillKind.Secondary)
      PillButton("开始", { t.start(display) }, Modifier.weight(1f))
    }
  } }
}
