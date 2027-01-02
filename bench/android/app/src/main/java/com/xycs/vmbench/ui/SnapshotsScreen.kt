package com.xycs.vmbench

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext

// 快照（样稿 GSnap）：展开一份就能恢复、导出、重命名、删除；底下固定「关机并创建快照」。
// 每份都是完整的一份应用、文件和 init_boot（不是只存改过的部分），所以每份多大、本机还剩多少都写出来。流程在 SnapshotActions.kt。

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

/** 这台有几份快照（详情页的那一行用）；还没读完是 null */
@Composable
internal fun rememberSnapCount(c: VmConfig): State<Int?> =
  produceState<Int?>(null, c.id, snapRev) { value = withContext(UiIo.dispatcher) { SnapshotStore.list(c).size } }

internal fun snapCountText(n: Int?): String? = if (n == null) null else if (n == 0) Words.get(R.string.phone_snap_none_short) else Words.get(R.string.phone_snaps_n, n)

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
  val rows = d?.rows.orEmpty()
  SubPage(
    stringResource(R.string.phone_snaps), if (rows.isEmpty()) null else pluralStringResource(R.plurals.phone_snap_total, rows.size, rows.size, VmStore.sizeText(rows.sumOf { it.used })), who = c.name,
    bottom = { SnapBar(c, d, now, pending) },
  ) {
    if (pending && now.job == null) item("pending") {
      Notice(
        stringResource(R.string.phone_snap_pending), stringResource(R.string.phone_snap_pending_sub), Ic.Warn,
        actions = listOf(stringResource(R.string.phone_snap_finish) to { continueRestore(c) }),
      )
    }
    if (now.job != null) item("job") { JobCard() }
    if (d != null && rows.isEmpty()) item("none") { EmptyState(Ic.History, stringResource(R.string.phone_snap_none)) }
    if (rows.isNotEmpty()) {
      val at = open?.let { o -> rows.indexOfFirst { it.s.dir.name == o } } ?: 0
      // 展开的是一张卡，前后收着的各是一组
      var i = 0
      while (i < rows.size) {
        val from = i
        if (i == at) {
          val r = rows[i++]
          item("s-" + r.s.dir.name) { SnapCard(c, r, now) { open = "" } }
        } else {
          while (i < rows.size && i != at) i++
          val part = rows.subList(from, i)
          item("s-" + part[0].s.dir.name) { GlassGroup { part.forEach { r -> SnapLine(r) { open = r.s.dir.name } } } }
        }
      }
    }
    item("help") { NoteText(stringResource(R.string.phone_snap_note)) }
  }
}

/** 日期（· 系统 · 有毛病的地方）。名字就是日期的不写两遍 */
@Composable
private fun snapSub(r: SnapRow, size: Boolean): String {
  val s = r.s
  val at = fmtDateTime(s.created).takeIf { it != s.name }
  return listOfNotNull(
    at, if (size) VmStore.sizeText(r.used) else shortSystem(s.systemTitle).ifEmpty { null },
    if (s.broken != null) stringResource(R.string.phone_snap_broken) else if (!r.sysOk) stringResource(R.string.phone_snap_no_sys) else null,
  ).joinToString(" · ")
}

/** 收着的一行 */
@Composable
private fun SnapLine(r: SnapRow, onOpen: () -> Unit) {
  val p = LocalPal.current
  val shut = stringResource(R.string.phone_snap_desc_shut)
  GlassRow(
    r.s.name, Modifier.heightIn(min = 72.dp).semantics { stateDescription = shut }, sub = snapSub(r, false), value = VmStore.sizeText(r.used), onClick = onOpen,
    end = { AppIcon(Ic.Down, null, p.grey, 18.dp) },
  )
}

/** 展开的那份：系统、Root、恢复时会怎样 + 恢复 / 导出 / 删除，右上角重命名 */
@Composable
private fun SnapCard(c: VmConfig, r: SnapRow, now: SnapNow, onClose: () -> Unit) {
  val p = LocalPal.current
  val s = r.s
  val busy = now.job != null || AfterOff.what != null
  val shown = stringResource(R.string.phone_snap_desc_open)
  GlassCard(gap = 14.dp) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
      Row(
        Modifier.weight(1f).heightIn(min = Dim.Touch).tap(onClose, area = true).semantics { stateDescription = shown }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        TileBox(Tile(Ic.History, TileColor.Indigo), 42.dp)
        Column(Modifier.weight(1f)) {
          Txt(s.name, Ty.Card, modifier = Modifier.semantics { heading() })
          Txt(snapSub(r, true), Ty.Sub, p.grey)
        }
      }
      if (s.broken == null) RoundButton(Ic.Pen, stringResource(R.string.phone_snap_rename), { renameSnapshot(s) }, flat = true, enabled = !busy)
    }
    if (s.broken != null) {
      SmallButton(stringResource(R.string.base_delete), { deleteSnapshotConfirm(s) }, Modifier.fillMaxWidth(), red = true, enabled = !busy)
      return@GlassCard
    }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(p.track).padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
      Fact(stringResource(R.string.phone_new_system), if (r.sysOk) shortSystem(s.systemTitle) else stringResource(R.string.phone_snap_no_sys))
      Fact(stringResource(R.string.phone_root), rootShort(s.root))
      if (s.fs == 1 || s.fs == 2) Fact(stringResource(R.string.phone_snap_state), stringResource(if (s.fs == 1) R.string.phone_snap_unclean else R.string.phone_snap_errors))
      Fact(stringResource(R.string.phone_snap_at_restore), stringResource(if (r.sysOk) R.string.phone_snap_replace else R.string.phone_snap_sys_back))
    }
    val restore = @Composable { m: Modifier ->
      SmallButton(stringResource(if (now.running) R.string.phone_snap_off_restore else R.string.phone_snap_restore), { restoreSnapshot(c, s) }, m, enabled = !busy && (now.running || now.why == null))
    }
    val export = @Composable { m: Modifier -> SmallButton(stringResource(R.string.phone_snap_export), { exportBackup(c, s) }, m, enabled = !busy) }
    val delete = @Composable { m: Modifier -> SmallButton(stringResource(R.string.base_delete), { deleteSnapshotConfirm(s) }, m, enabled = !busy, red = true) }
    // 英文「Turn off and restore」一行放不下三个
    if (bigText() || !Words.zh() && now.running) {
      restore(Modifier.fillMaxWidth())
      Two(false, export, delete, 8.dp)
    } else Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      restore(Modifier.weight(1.35f))
      export(Modifier.weight(1f))
      delete(Modifier.weight(1f))
    }
  }
}

/** 灰底里的一行：左边灰字、右边的值 */
@Composable
private fun Fact(name: String, value: String) = Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
  Txt(name, Ty.Value, LocalPal.current.grey)
  Txt(value, Ty.Value, modifier = Modifier.weight(1f), align = TextAlign.End)
}

/** 底下固定的：预计占用、本机可用（放不下写还差多少）+ 主按钮 */
@Composable
private fun SnapBar(c: VmConfig, d: SnapData?, now: SnapNow, pending: Boolean) {
  val p = LocalPal.current
  val ok = d != null && d.fs >= 0 && d.lack == 0L && !pending && (now.running || now.why == null)
  Txt(
    when {
      pending -> stringResource(R.string.phone_snap_pending_sub)
      d == null -> stringResource(R.string.phone_snap_count)
      d.fs < 0 -> stringResource(R.string.phone_snap_empty_vm)
      d.lack > 0 -> stringResource(R.string.phone_snap_lack, VmStore.sizeText(d.lack), VmStore.sizeText(d.need), VmStore.sizeText(d.free))
      else -> stringResource(R.string.phone_snap_need, VmStore.sizeText(d.need), VmStore.sizeText(d.free))
    },
    Ty.Sub, if (d != null && d.lack > 0) p.ink else p.grey, Modifier.fillMaxWidth(), align = TextAlign.Center,
  )
  MainButton(
    stringResource(if (now.running) R.string.phone_snap_off_take else R.string.phone_snap_take), { takeSnapshot(c) }, Modifier.fillMaxWidth(), enabled = ok,
    busy = if (AfterOff.what != null) stringResource(R.string.phone_stopping) else now.job?.let { jobText(it) },
  )
}
