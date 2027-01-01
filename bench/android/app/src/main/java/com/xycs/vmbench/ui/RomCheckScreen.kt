package com.xycs.vmbench

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.xycs.vmbench.rom.RomReport
import com.xycs.vmbench.rom.RomReport.Fate
import com.xycs.vmbench.rom.RomReport.State

// 刷机包的检查结果（样稿 GCheck）：导入页（ImportScreen.kt）里用的几块。上面是三个数，开机后确认和无法处理的列出来，别的收在「全部检查项」里。
// 说明和依据的原话都在「复制检查报告」里。

/** App 重开过：上次的结果只剩文字；查到一半没了也算。没有是 null */
@Composable
internal fun rememberLastResult(): String? {
  val s = engine.rom
  return rememberOff<String?>(null, s.seq) { if (s.error == null) s.last() else null }
}

@Composable
internal fun LastResult(t: String) {
  if (t == RomScan.HALF) return WarnCard(stringResource(R.string.system_half), stringResource(R.string.system_half_sub))
  val on = Importing.open["last"] == true
  GlassGroup {
    MoreRow(stringResource(R.string.system_last), null, on) { Importing.open["last"] = !on }
    if (on) {
      Box(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) { CodeText(t.trimEnd(), 12, LocalPal.current.grey) }
      GlassRow(stringResource(R.string.system_copy_report), onClick = { AppState.host.copy(t) }, end = { CopyMark() })
    }
  }
}

@Composable
private fun CopyMark() = AppIcon(Ic.Copy, null, LocalPal.current.grey, 20.dp)

/** 自动处理、开机后确认、无法处理各几项 */
@Composable
internal fun Counts(r: RomReport) = NumCells(listOf(
  r.of(Fate.SELF).size.toString() to stringResource(R.string.system_fate_self), r.of(Fate.BOOT).size.toString() to stringResource(R.string.system_fate_boot), r.of(Fate.NO).size.toString() to stringResource(R.string.system_fate_no),
))

/** 无法处理的、开机后确认的 */
internal fun LazyListScope.fates(r: RomReport, open: SnapshotStateMap<String, Boolean>) {
  for (f in listOf(Fate.NO, Fate.BOOT)) {
    val l = r.of(f)
    if (l.isEmpty()) continue
    item("label-$f") { GroupLabel(stringResource(if (f == Fate.NO) R.string.system_fate_no else R.string.system_fate_boot)) }
    item("fate-$f") { GlassGroup { for (i in l) ItemRow(i, open, state = false) } }
  }
}

/** 「全部检查项」「复制检查报告」 */
@Composable
internal fun AllRow(r: RomReport) {
  val on = Importing.open[SHOW] == true
  GlassGroup {
    MoreRow(stringResource(R.string.system_all_checks), plural(R.plurals.system_n_checks, r.items.size), on) { Importing.open[SHOW] = !on }
    GlassRow(stringResource(R.string.system_copy_report), onClick = { AppState.host.copy(engine.rom.copyText(r)) }, end = { CopyMark() })
  }
}

/** 「全部检查项」展开的那几块 */
internal fun LazyListScope.reportItems(r: RomReport, open: SnapshotStateMap<String, Boolean>) {
  for (g in RomReport.Group.entries) {
    val l = r.of(g)
    if (l.isEmpty()) continue
    item("group-$g") {
      GroupLabel(stringResource(
        when (g) {
          RomReport.Group.PACKAGE -> R.string.system_g_package
          RomReport.Group.BOOT -> R.string.system_g_boot
          RomReport.Group.SCREEN -> R.string.system_g_screen
          RomReport.Group.MAKER -> R.string.system_g_maker
          else -> R.string.system_g_device
        },
      ))
    }
    item(g.name) { GlassGroup { for (i in ORDER.flatMap { s -> l.filter { it.state == s } }) ItemRow(i, open, state = true) } }
  }
  if (r.canImport()) item("fixes") { LiveTick { FixRows(r, open) } }
  item("parts") { Parts(r, open) }
}

/** 要紧的排前面 */
private val ORDER = listOf(State.CANNOT, State.FIX, State.UNSURE, State.ADAPT, State.INFO, State.HAVE)

@Composable
private fun stateText(s: State): String = stringResource(
  when (s) {
    State.HAVE -> R.string.system_is_ok
    State.ADAPT -> R.string.system_is_adapt
    State.FIX -> R.string.system_is_fix
    State.CANNOT -> R.string.system_unsupported
    State.UNSURE -> R.string.system_is_unsure
    State.INFO -> R.string.system_is_info
  },
)

/** 点开最多列这么多条依据 */
private const val EVIDENCE = 60

/** 一项：名字、个数；点开是依据（路径、名字、属性值）。state = 右边写状态 */
@Composable
private fun ItemRow(i: RomReport.Item, open: SnapshotStateMap<String, Boolean>, state: Boolean) {
  val key = if (state) i.id else "fate-" + i.id  // 上面和展开里各点各的
  val on = open[key] == true
  val n = i.evidence.size
  val click: (() -> Unit)? = if (n > 0) ({ open[key] = !on }) else null
  GlassRow(
    checkTitle(i.id, i.title), sub = checkNote(i), value = if (state) stateText(i.state) else if (n > 1) plural(R.plurals.system_n_items, n) else null, onClick = click,
    end = if (click == null) null else ({ AppIcon(if (on) Ic.Up else Ic.Down, stringResource(if (on) R.string.system_fold else R.string.system_unfold), LocalPal.current.grey, 16.dp) }),
  )
  if (on) Box(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp)) {
    CodeText((i.evidence.take(EVIDENCE) + if (n > EVIDENCE) listOf("… $n") else emptyList()).joinToString("\n"), 12, LocalPal.current.grey)
  }
}

/** 开机时会改的每一处：和写给虚拟机的那份清单对得上 */
@Composable
private fun FixRows(r: RomReport, open: SnapshotStateMap<String, Boolean>) {
  val l = rememberOff(emptyList(), r, AppState.tick) { r.slot().fixes(engine.lean(), store.prefs().getBoolean(VmEngine.QUEUES_PREF, false)) }
  val on = open["fixes"] == true
  GlassGroup { FixList(l, on) { open["fixes"] = !on } }
}

@Composable
private fun Parts(r: RomReport, open: SnapshotStateMap<String, Boolean>) {
  val on = open["parts"] == true
  GlassGroup {
    MoreRow(stringResource(R.string.system_parts), r.parts.size.toString(), on) { open["parts"] = !on }
    if (on) for (x in r.parts.sortedBy { if (it.used) 0 else if (it.known) 2 else 1 }) GlassRow(
      x.name, value = VmStore.sizeText(x.size), sub = stringResource(if (x.used) R.string.system_part_used else if (x.known) R.string.system_part_not else R.string.system_part_odd) + if (x.fs.isEmpty()) "" else " · " + x.fs,
    )
  }
}
