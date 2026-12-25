package com.xycs.vmbench

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext

// 快照（v147 样稿 FSnapshots）：展开一份就能恢复、导出、改名、删除；底下固定「关机并拍快照」。
// 每份都是完整的一份应用、文件和 init_boot（不是只存改过的部分），所以每份多大、手机还剩多少都写出来。流程在 SnapshotActions.kt。

private class SnapRow(val s: SnapshotStore.Snap, val used: Long, val sysOk: Boolean)

/** lack = 还差多少才放得下，够用是 0 */
private class SnapData(val rows: List<SnapRow>, val need: Long, val free: Long, val fs: Int, val lack: Long)

/** 后台线程调 */
private fun loadSnaps(c: VmConfig): SnapData {
  val need = SnapshotStore.need(c.dir)
  val free = store.freeBytes()
  return SnapData(
    SnapshotStore.list(c).map { SnapRow(it, it.used(), store.findSystem(it.system, it.info) != null) },
    need, free, SparseFiles.ext4State(c.userdata()), if (VmStore.noSpace(c.dir, need) == null) 0L else (need + VmStore.RESERVE - free).coerceAtLeast(1L shl 20),
  )
}

/** 这台有几份快照（这台页面的那一行用）；还没读完是 null */
@Composable
internal fun rememberSnapCount(c: VmConfig): State<Int?> =
  produceState<Int?>(null, c.id, snapRev) { value = withContext(UiIo.dispatcher) { SnapshotStore.list(c).size } }

internal fun snapCountText(n: Int?): String? = if (n == null) null else if (n == 0) "还没有" else "$n 份"

/** 上次恢复做到一半没有：是一个文件在不在，引擎每说一声就在后台看一眼，变了才重画 */
@Composable
private fun rememberPending(c: VmConfig): State<Boolean> = produceState(false, c.id) {
  snapshotFlow { AppState.tick }.conflate().collect { value = withContext(UiIo.dispatcher) { SnapshotStore.pending(c) } }
}

private data class SnapNow(val running: Boolean, val job: String?, val why: String?)

@Composable
fun SnapshotsScreen(c: VmConfig) {
  // 任务、开关机变了要跟着变；进度在 JobCard 里自己走，不拖着整页重画
  val now by remember(c.id) { derivedStateOf { AppState.tick; SnapNow(engine.isRunning(c), engine.job, engine.cannotDelete(c)) } }
  val d = rememberOff<SnapData?>(null, c.id, snapRev, now.job == null, now.running) { loadSnaps(c) }
  val pending by rememberPending(c)
  var open by remember { mutableStateOf<String?>(null) }  // 展开的那份；null = 第一份，空的 = 都收起来
  AppPage(
    header = { BackHeader("快照", sub = "存下现在的样子，坏了能回来", who = c.name) },
    bottomBar = { SnapBar(c, d, now, pending) },
  ) {
    if (pending && now.job == null) item("pending") {
      Callout(
        "上次恢复快照做到一半停了。数据都在，要接着做完才能开机。", Tone.Danger, Ic.Warn, CalloutStyle.Box,
        action = "接着做完" to { continueRestore(c) }, modifier = Modifier.padding(top = 8.dp),
      )
    }
    item("job") { JobCard(Modifier.padding(top = 8.dp)) }
    if (d != null && d.rows.isEmpty()) item("none") { Txt("还没有快照", Ty.Section, modifier = Modifier.padding(horizontal = Dim.Edge).padding(top = 12.dp)) }
    if (d != null && d.rows.isNotEmpty()) {
      val at = open?.let { o -> d.rows.indexOfFirst { it.s.dir.name == o } } ?: 0
      item("head") { SectionTitle("${d.rows.size} 份快照", hint = "共 " + VmStore.sizeText(d.rows.sumOf { it.used }), top = 8.dp) }
      d.rows.forEachIndexed { i, r ->
        item("s-" + r.s.dir.name) {
          if (i == at) SnapCard(c, r, now) { open = "" }
          else SnapLine(r, i < d.rows.lastIndex && i + 1 != at) { open = r.s.dir.name }
        }
      }
    }
    item("help") {
      Column(Modifier.padding(horizontal = Dim.Edge).padding(top = 24.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
        Consequence("什么时候拍", "换系统、装模块、改系统之前拍一份。\n每份都是完整的，用不着的就删。", icon = Ic.History)
        Consequence("要长期留着，就导出备份", "删掉这台或卸载 App，快照都会删掉，导出的备份还在。备份没有加密，请放好。")
      }
    }
  }
}

/** 日期 · 系统（· 有毛病的地方）。名字就是日期的不写两遍 */
private fun snapSub(r: SnapRow): String {
  val s = r.s
  val at = fmtDateTime(s.created).takeIf { it != s.name }
  if (s.broken != null) return listOfNotNull(at, "用不了：${s.broken}").joinToString(" · ")
  return listOfNotNull(at, s.systemTitle.ifEmpty { null }, if (!r.sysOk) "系统已删" else null).joinToString(" · ")
}

/** 收着的一行 */
@Composable
private fun SnapLine(r: SnapRow, divider: Boolean, onOpen: () -> Unit) {
  val p = LocalPal.current
  Row(
    Modifier.padding(horizontal = Dim.Edge + 16.dp).fillMaxWidth().tap(onOpen, label = "展开", area = true).heightIn(min = 72.dp)
      .drawBehind { if (divider) drawLine(p.line, Offset(0f, size.height), Offset(size.width, size.height), 1.dp.toPx()) }
      .padding(vertical = 10.dp).semantics { stateDescription = "收起了" },
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Column(Modifier.weight(1f)) {
      Txt(r.s.name, Ty.Row)
      Txt(snapSub(r), Ty.Small, if (r.s.broken != null) p.red else p.grey)
    }
    Spacer(Modifier.width(8.dp))
    Txt(VmStore.sizeText(r.used), Ty.Value, p.grey)
    Spacer(Modifier.width(8.dp))
    AppIcon(Ic.Down, null, p.grey, 20.dp)
  }
}

/** 展开的那份：说明 + 恢复 / 导出 / 删除，右边改名 */
@Composable
private fun SnapCard(c: VmConfig, r: SnapRow, now: SnapNow, onClose: () -> Unit) {
  val p = LocalPal.current
  val s = r.s
  val busy = now.job != null || AfterOff.what != null
  Column(
    Modifier.padding(horizontal = Dim.Edge).padding(vertical = 4.dp).fillMaxWidth().clip(RoundedCornerShape(Dim.RCard)).background(p.surface).padding(16.dp),
    verticalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    Row(Modifier.fillMaxWidth().tap(onClose, label = "收起", area = true).semantics { stateDescription = "展开了" }, verticalAlignment = Alignment.CenterVertically) {
      Column(Modifier.weight(1f)) {
        Txt(s.name, Ty.Section)
        Txt(snapSub(r), Ty.Small, if (s.broken != null) p.red else p.grey)
      }
      Spacer(Modifier.width(8.dp))
      Txt(VmStore.sizeText(r.used), Ty.Value, p.grey)
      Spacer(Modifier.width(8.dp))
      AppIcon(Ic.Up, null, p.ink, 20.dp)
    }
    if (s.broken != null) {
      PillButton("删除", { deleteSnapshotConfirm(s) }, Modifier.fillMaxWidth(), PillKind.Quit, enabled = !busy)
      return@Column
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
      Txt(
        (if (r.sysOk) "恢复会换掉现在的应用和文件。" else "它的系统已经删了，重新导入同一个才能恢复。") + "\nRoot：${rootShort(s.root)}。" +
          when (s.fs) { 1 -> "当时没正常关机。"; 2 -> "当时的数据带着错误。"; else -> "" },
        Ty.Body, p.grey, Modifier.weight(1f),
      )
      Spacer(Modifier.width(12.dp))
      SideLink("改名", { renameSnapshot(s) }, !busy)
    }
    val restore = @Composable { m: Modifier -> PillButton(if (now.running) "关机并恢复" else "恢复", { restoreSnapshot(c, s) }, m, PillKind.Secondary, enabled = !busy && (now.running || now.why == null)) }
    val export = @Composable { m: Modifier -> PillButton("导出备份", { exportBackup(c, s) }, m, PillKind.Secondary, enabled = !busy) }
    val delete = @Composable { m: Modifier -> PillButton("删除", { deleteSnapshotConfirm(s) }, m, PillKind.Quit, enabled = !busy) }
    if (bigText()) {
      restore(Modifier.fillMaxWidth())
      export(Modifier.fillMaxWidth())
      delete(Modifier.fillMaxWidth())
    } else Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      restore(Modifier.weight(1.25f))
      export(Modifier.weight(1.1f))
      delete(Modifier.weight(0.8f))
    }
  }
}

/** 底下固定的：这次约占多少、手机还剩多少（放不下写还差多少）+ 主按钮 */
@Composable
private fun SnapBar(c: VmConfig, d: SnapData?, now: SnapNow, pending: Boolean) {
  val p = LocalPal.current
  val ok = d != null && d.fs >= 0 && d.lack == 0L && !pending && (now.running || now.why == null)
  Column(Modifier.padding(horizontal = Dim.Edge).padding(top = 8.dp, bottom = Dim.Bottom), verticalArrangement = Arrangement.spacedBy(10.dp)) {
    Txt(
      when {
        pending -> "先把上次的恢复做完"
        d == null -> "正在算要占多少…"
        d.fs < 0 -> "这台还没开过机，没有东西可以存"
        d.lack > 0 -> "空间不够，还差 ${VmStore.sizeText(d.lack)}。这次约占 ${VmStore.sizeText(d.need)}，你的手机还剩 ${VmStore.sizeText(d.free)}"
        else -> "这次约占 ${VmStore.sizeText(d.need)}，你的手机还剩 ${VmStore.sizeText(d.free)}"
      },
      Ty.Sub, if (d != null && d.lack > 0) p.red else p.grey, Modifier.fillMaxWidth(), align = TextAlign.Center,
    )
    PillButton(
      if (now.running) "关机并拍快照" else "拍快照", { takeSnapshot(c) }, Modifier.fillMaxWidth(), enabled = ok,
      busy = if (AfterOff.what != null) "正在关机…" else now.job?.let { "正在$it…" },
    )
  }
}
