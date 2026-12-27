package com.xycs.vmbench

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.withContext

// 性能探针（开发与测试 → 测试）：不开虚拟机，量几件决定内核下一步怎么改的事。做事的部分在 KPerfRun，对照门槛在 KPerf。

@Composable
internal fun KPerfScreen() {
  var state by rememberSaveable { mutableIntStateOf(0) }
  AppPage(header = { BackHeader(KPerf.TITLE) }) {
    item("run") { LiveTick { KPerfRunCard(state) } }
    item("state") { LiveTick { KPerfState(state) { state = it } } }
    item("vm") { LiveTick { KPerfWatch() } }
    item("result") { LiveTick { KPerfResult() } }
  }
}

@Composable
private fun KPerfRunCard(state: Int) {
  AppState.tick
  val e = engine
  val k = e.kperf
  val why = rememberOff<String?>(null, AppState.tick) { k.cannot() }
  RunCard(
    "这台手机上，哪些提速办法行得通",
    "直接在 App 里量八件事：换人、映射内存、核频这些。不开虚拟机，不联网，不改手机的设置，也不碰别的应用。" +
      "会占满处理器，手机会热一点；要 1 GB 空地方，测完就删。测完以前别离开这一页，也别锁屏，别边充电边测。",
    "全部测一遍", why,
    if (k.busy) Running(
      if (e.jobAll > 0 && k.now.isNotEmpty()) "第 ${e.jobDone} 项，共 ${e.jobAll} 项：${k.now}" else "正在准备", jobFrac(),
      "全部测一遍约一分半，最多 3 分钟；只测核频约 25 秒。随时可以取消，已经测完的几项会留着；上次测全了的话，留上次的。", e.jobCancelable,
    ) else null,
  ) { k.start(false, state) }
}

@Composable
private fun KPerfState(state: Int, onState: (Int) -> Unit) {
  AppState.tick
  val p = LocalPal.current
  val k = engine.kperf
  if (k.busy) return
  val why = rememberOff<String?>(null, AppState.tick) { k.cannot() }
  Column(Modifier.fillMaxWidth()) {
    SectionLabel("手机现在的状态")
    OptionGroup(KPerf.STATE.map { Option(it) }, state, onState, Modifier.padding(horizontal = Dim.Edge), label = "手机现在的状态")
    Txt(
      "看哪种状态下手机不压核频。后两种要你先去手机设置里打开：高性能模式在电池设置里，游戏列表在「游戏助手」这类应用里加上本 App。打开以后回来选上，再点下面这个。平时的也测一次，才有得比。",
      Ty.Small, p.grey, Modifier.padding(horizontal = Dim.Edge).padding(top = 10.dp),
    )
    PillButton("只测核频（约 25 秒）", { k.start(true, state) }, Modifier.fillMaxWidth().padding(horizontal = Dim.Edge).padding(top = 12.dp), PillKind.Secondary, enabled = why == null)
  }
}

/** 虚拟机开着时才有：看它最忙的线程有没有被手机限频 */
@Composable
private fun KPerfWatch() {
  AppState.tick
  val e = engine
  val k = e.kperf
  if (!e.booted() && !k.watching) return
  AppCard(Modifier.padding(top = 20.dp), padding = PaddingValues(20.dp)) {
    val p = LocalPal.current
    Txt("虚拟机的线程有没有被限频", Ty.Section)
    Txt("每 5 秒看一次虚拟机最忙的 30 个线程，一共 5 分钟。只读，不影响虚拟机；点开始以后照常用它。", Ty.Body, p.grey, Modifier.padding(top = 4.dp))
    if (k.watching) PillButton("停止", { k.stopWatch() }, Modifier.fillMaxWidth().padding(top = 16.dp), PillKind.Secondary)
    else PillButton("开始看", { k.startWatch() }, Modifier.fillMaxWidth().padding(top = 16.dp), PillKind.Secondary)
  }
}

private class KPerfData(val all: KPerf.Report?, val caps: List<KPerf.Report>, val vm: KPerf.Report?)

@Composable
private fun KPerfResult() {
  AppState.tick
  val e = engine
  val k = e.kperf
  val busy = k.busy
  val d by produceState<KPerfData?>(null, busy, k.seq) {
    value = if (busy) null else withContext(UiIo.dispatcher) { KPerfData(k.all(), k.caps(), k.vm()) }
  }
  if (busy) return
  val r = d ?: return
  if (r.all == null && r.caps.isEmpty() && r.vm == null) return
  Column(Modifier.fillMaxWidth()) {
    SectionLabel("结果") {
      val copy = rememberOff("", k.seq) { k.copyText() }
      LinkButton("复制", { AppState.host.copy(copy) }, pad = 0.dp, enabled = copy.isNotEmpty())
    }
    if (r.caps.isNotEmpty()) {
      ListGroup {
        r.caps.forEachIndexed { i, c -> KPerfRow(KPerf.STATE[c.phone], c, "e5", i < r.caps.lastIndex) }
      }
      FootNote("看「上限」：高过平时那一档，才算这种状态有用。", Modifier.padding(bottom = 12.dp))
    }
    for (rep in listOfNotNull(r.all, r.vm)) {
      ResultHead(rep.summary(), false, "${relTime(rep.time)}，App ${rep.app}，${rep.env()}", rep.old)
      val l = rep.items()
      ListGroup(Modifier.padding(bottom = 12.dp)) { l.forEachIndexed { i, x -> KPerfItem(KPerf.name(x.exp), x, i < l.lastIndex) } }
    }
    FootNote("「过」是说这个办法值得在内核里照着做，不是手机好不好。每一项的原始数字在「复制」里，诊断摘要里也有。")
  }
}

@Composable
private fun KPerfRow(title: String, rep: KPerf.Report, exp: String, divider: Boolean) {
  rep.items().firstOrNull { it.exp == exp }?.let { KPerfItem(title, it, divider) }
}

@Composable
private fun KPerfItem(title: String, x: KPerf.Item, divider: Boolean) {
  val p = LocalPal.current
  ResultRow(KPerf.MARK[x.state], if (x.state == KPerf.YES) p.green else if (x.state == KPerf.NO) p.ink else p.grey, title, x.why, divider = divider)
}
