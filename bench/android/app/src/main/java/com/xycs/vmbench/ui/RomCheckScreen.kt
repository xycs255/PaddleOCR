package com.xycs.vmbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.xycs.vmbench.rom.RomReport
import com.xycs.vmbench.rom.RomReport.Fate
import com.xycs.vmbench.rom.RomReport.Result
import com.xycs.vmbench.rom.RomReport.State

// 刷机包的检查报告：导入页（ImportScreen.kt）里用的几块。先分三栏：App 会自己处理、开机才知道、处理不了；整份报告收在「看细节」里。
// 最要紧的是不能让人以为「能导入 = 能用」，也不能让人去刷真手机：RomReport.NOTICES 那几句在查厂商包的每一步都画出来。

// ---------------- 一直要看得到的几句 ----------------

@Composable
internal fun Notices(top: Dp = 20.dp) {
  Column(Modifier.padding(horizontal = Dim.Edge).padding(top = top), verticalArrangement = Arrangement.spacedBy(10.dp)) {
    for (t in RomReport.NOTICES) {
      val hot = t == RomReport.DONT_FLASH
      Row {
        AppIcon(if (hot) Ic.Warn else Ic.Info, null, if (hot) LocalPal.current.red else LocalPal.current.ink, Dim.IconDisc, Modifier.height(lineHeight(Ty.Body, Dim.IconDisc)))
        Spacer(Modifier.width(12.dp))
        Txt(t, Ty.Body, if (hot) LocalPal.current.red else LocalPal.current.ink, Modifier.weight(1f))
      }
    }
  }
}

/** App 重开过：上次的结果只剩文字；查到一半没了也在这里说 */
@Composable
internal fun LastResult() {
  val s = engine.rom
  val t = rememberOff<String?>(null, s.seq) { if (s.error == null) s.last() else null } ?: return
  if (t == RomScan.HALF) {
    Callout(t, Tone.Neutral, Ic.Info, CalloutStyle.Box, modifier = Modifier.padding(top = 20.dp))
    return
  }
  val on = Importing.open["last"] == true
  Column(Modifier.padding(top = 12.dp)) {
    ListGroup {
      ListRow(
        "上次查的结果", t.lineSequence().firstOrNull { it.startsWith("结论：") }?.removePrefix("结论："), divider = false,
        onClick = { Importing.open["last"] = !on }, trailing = { AppIcon(if (on) Ic.Up else Ic.Down, if (on) "收起" else "展开", LocalPal.current.grey, 20.dp) },
      )
    }
    Reveal(on) {
      Column(Modifier.padding(horizontal = Dim.Edge)) {
        RawBox(t.trimEnd())
        PillButton("复制检查报告", { AppState.host.copy(t) }, Modifier.padding(top = 12.dp), PillKind.Outline, Ic.Copy)
      }
    }
  }
}

private fun meaning(f: Fate): String = when (f) {
  Fate.SELF -> "和原版不一样的地方，导入和开机时会照着改，每一处都写为什么"
  Fate.BOOT -> "只看文件看不出来，不拦着导入，可能会让它开不了机"
  Fate.NO -> "我们现在没有办法的，多半就开不了机。能不能导入，看最上面那一句"
}

@Composable
internal fun Meanings() = Column {
  SectionLabel("厂商的包查完会分三栏")
  ListGroup {
    for (f in Fate.entries) ListRow(f.label, meaning(f), leading = { AppIcon(iconOf(f), null, LocalPal.current.ink, Dim.IconRow) }, divider = f != Fate.entries.last())
  }
}

private fun iconOf(f: Fate) = when (f) {
  Fate.SELF -> Ic.Info
  Fate.BOOT -> Ic.Help
  Fate.NO -> Ic.Close
}

// ---------------- 三栏 ----------------

@Composable
internal fun FateRows(f: Fate, items: List<RomReport.Item>, open: SnapshotStateMap<String, Boolean>) = Column {
  SectionTitle(f.label, "${items.size} 处")
  ListGroup { items.forEachIndexed { i, it -> ItemRow(it, open, i < items.lastIndex, tag = false) } }
}

/** 开机时会改的每一处和来由：和写给虚拟机的那份清单对得上 */
@Composable
private fun FixRows(r: RomReport, open: SnapshotStateMap<String, Boolean>) {
  val l = r.slot().fixes(engine.lean(), store.prefs().getBoolean(VmEngine.QUEUES_PREF, false))
  val on = open["fixes"] == true
  Column {
    SectionLabel("开机时会改的地方")
    ListGroup { FixList(l, on) { open["fixes"] = !on } }
  }
}

// ---------------- 结果 ----------------

/** 「看细节」展开的那几块 */
internal fun LazyListScope.reportItems(r: RomReport, open: SnapshotStateMap<String, Boolean>) {
  item("result") { ResultCard(r) }
  for (g in RomReport.Group.entries) if (r.of(g).isNotEmpty()) item(g.name) { GroupRows(g, r.of(g), open) }
  if (r.canImport()) item("fixes") { LiveTick { FixRows(r, open) } }
  item("parts") { Parts(r) }
}

/** 黄不用琥珀色：琥珀只表示「正在用」 */
@Composable
private fun colorOf(r: Result): Color = when (r) {
  Result.GREEN -> LocalPal.current.green
  Result.RED -> LocalPal.current.red
  else -> LocalPal.current.ink
}

/** 绿不画勾：勾会被看成「能用」 */
private fun iconOf(r: Result) = when (r) {
  Result.GREEN -> Ic.Info
  Result.YELLOW -> Ic.Warn
  Result.RED -> Ic.Close
  Result.UNKNOWN -> Ic.Help
}

@Composable
private fun ResultCard(r: RomReport) {
  val p = LocalPal.current
  val c = colorOf(r.result)
  AppCard(Modifier.padding(top = 20.dp)) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      AppIcon(iconOf(r.result), null, c, 28.dp)
      Spacer(Modifier.width(12.dp))
      Txt("检查结果：" + r.result.label, Ty.Section, c, Modifier.weight(1f))
    }
    Txt(r.headline, Ty.Note, modifier = Modifier.padding(top = 4.dp))
    if (r.unread()) Txt(RomReport.NOT_MISSING, Ty.Small, p.grey)
    // 是哪几样：不用往下翻就看得到
    for (st in listOf(State.CANNOT, State.FIX, State.UNSURE)) {
      val l = r.items.filter { it.state == st }
      if (l.isNotEmpty()) Txt(st.label + "：" + l.joinToString("、") { it.title }, Ty.Body, if (st == State.CANNOT) p.red else if (st == State.FIX) p.ink else p.grey, Modifier.padding(top = 4.dp))
    }
    Spacer(Modifier.height(12.dp))
    for ((k, v) in listOf(
      "系统" to r.system.ifEmpty { "认不出是哪家的" }, "安卓" to r.android, "机型" to r.model.ifEmpty { "包里没写" }, "格式" to r.format,
      "空间" to "要用的分区解开后 ${VmStore.sizeText(r.bytes)}", "文件" to engine.rom.name,
    )) if (v.isNotEmpty()) Row(Modifier.fillMaxWidth().padding(vertical = 3.dp).semantics(mergeDescendants = true) {}) {
      Txt(k, Ty.Value, p.grey, Modifier.padding(end = 16.dp))
      Txt(v, Ty.Value, modifier = Modifier.weight(1f))
    }
  }
}

/** 要紧的排前面 */
private val ORDER = listOf(State.CANNOT, State.FIX, State.UNSURE, State.ADAPT, State.INFO)

@Composable
private fun GroupRows(g: RomReport.Group, items: List<RomReport.Item>, open: SnapshotStateMap<String, Boolean>) {
  val p = LocalPal.current
  val rows = ORDER.flatMap { s -> items.filter { it.state == s } }
  val fine = items.filter { it.state == State.HAVE }
  val key = "fine-$g"
  Column {
    SectionLabel(g.label)
    ListGroup {
      rows.forEachIndexed { i, it -> ItemRow(it, open, i < rows.lastIndex || fine.isNotEmpty()) }
      if (fine.isNotEmpty()) {
        val on = open[key] == true
        ListRow(
          "${fine.size} 项没问题", fine.joinToString("、") { it.title }, divider = on, onClick = { open[key] = !on },
          trailing = { AppIcon(if (on) Ic.Up else Ic.Down, if (on) "收起" else "展开", p.grey, 20.dp) },
        )
        if (on) fine.forEachIndexed { i, it -> ItemRow(it, open, i < fine.lastIndex) }
      }
    }
  }
}

/** 点开最多列这么多条依据 */
private const val EVIDENCE = 60

@Composable
private fun ItemRow(i: RomReport.Item, open: SnapshotStateMap<String, Boolean>, divider: Boolean, tag: Boolean = true) {
  val p = LocalPal.current
  val key = if (tag) i.id else "fate-" + i.id  // 上面三栏和细节里各点各的
  val on = open[key] == true
  val n = i.evidence.size
  val color = when (i.state) {
    State.HAVE -> p.green
    State.CANNOT -> p.red
    State.FIX -> p.ink
    else -> p.grey
  }
  RowFrame(null, 56.dp, divider, click = Modifier.tap(if (n > 0) ({ open[key] = !on }) else null, label = if (on) "收起依据" else "看依据", area = true)) {
    Column(Modifier.weight(1f)) {
      Row {
        Txt(i.title, Ty.Row, modifier = Modifier.weight(1f))
        if (tag) Txt(i.state.label, Ty.Link, color, Modifier.padding(start = 12.dp, top = 2.dp), maxLines = 1)
      }
      Txt(i.text, Ty.Small, p.grey)
      if (n > 0 && !on) Txt(if (n == 1) i.evidence[0] else "${i.evidence[0]} 等 $n 个", Ty.Tiny, p.violetText, Modifier.padding(top = 2.dp), maxLines = 1)
      if (on) RawBox((i.evidence.take(EVIDENCE) + if (n > EVIDENCE) listOf("…一共 $n 个") else emptyList()).joinToString("\n"), Modifier.padding(top = 8.dp, bottom = 4.dp))
    }
  }
}

@Composable
private fun Parts(r: RomReport) {
  val p = LocalPal.current
  val (use, other) = r.parts.partition { it.used }
  val (rest, odd) = other.partition { it.known }
  Column {
    SectionLabel("分区")
    Column(Modifier.padding(horizontal = Dim.Edge), verticalArrangement = Arrangement.spacedBy(6.dp)) {
      Txt("要用的：" + use.joinToString("、") { it.name + "（" + (if (it.fs.isEmpty()) "" else it.fs + "，") + VmStore.sizeText(it.size) + "）" }.ifEmpty { "没有" }, Ty.Small)
      if (odd.isNotEmpty()) Txt("不认识的：" + odd.joinToString("、") { it.name } + "。里面没有查，不知道要不要用。", Ty.Small)
      if (rest.isNotEmpty()) Txt("用不到的：" + rest.joinToString("、") { it.name } + "。芯片、内核和固件用 App 自己的。", Ty.Small, p.grey)
    }
  }
}
