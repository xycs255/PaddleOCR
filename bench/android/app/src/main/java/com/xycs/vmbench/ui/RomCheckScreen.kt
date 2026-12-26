package com.xycs.vmbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.xycs.vmbench.rom.RomReport
import com.xycs.vmbench.rom.RomReport.Fate
import com.xycs.vmbench.rom.RomReport.Result
import com.xycs.vmbench.rom.RomReport.State

// ROM 检查（系统库、开发者选项进）：选一个官方完整包，只读不开机，说出是什么系统、缺什么。查的部分在 RomScan 和 rom 包。
// 查完先说能不能导入，按钮就在下面；然后分三栏：App 会自己处理、开机才知道、处理不了。整份报告收在「看细节」里。
// 最要紧的是不能让人以为「能导入 = 能用」，也不能让人去刷真手机：RomReport.NOTICES 那几句在每种状态下都画出来。

@Composable
internal fun RomCheckScreen() {
  AppState.tick
  val s = engine.rom
  val rep = s.report
  val busy = s.busy()
  val open = remember(rep) { mutableStateMapOf<String, Boolean>() }  // 点开了哪几行
  AppPage(header = { BackHeader(RomScan.TITLE, badge = "Beta") }) {
    if (busy) item("run") { LiveTick { RunningCard() } }
    else if (rep != null) {
      item("head") { LiveTick { VerdictCard(rep) } }
      for (f in listOf(Fate.NO, Fate.SELF, Fate.BOOT)) if (rep.of(f).isNotEmpty()) item("fate-" + f.name) { FateRows(f, rep.of(f), open) }
    }
    else item("pick") { LiveTick { PickCard() } }
    item("notice") { Notices() }
    if (busy) return@AppPage
    if (rep == null) {
      item("last") { LastResult() }
      item("means") { Meanings() }
      return@AppPage
    }
    val all = open[MORE] == true
    item("more") {
      Column(Modifier.padding(horizontal = Dim.Edge)) {
        PillButton(if (all) "收起细节" else "看细节", { open[MORE] = !all }, Modifier.fillMaxWidth().padding(top = 24.dp), PillKind.Secondary)
      }
    }
    if (all) {
      item("result") { ResultCard(rep) }
      for (g in RomReport.Group.entries) if (rep.of(g).isNotEmpty()) item(g.name) { GroupRows(g, rep.of(g), open) }
      if (rep.canImport()) item("fixes") { LiveTick { FixRows(rep, open) } }
      item("parts") { Parts(rep) }
    }
    item("again") {
      Column(Modifier.padding(horizontal = Dim.Edge)) {
        LiveTick { PillButton("换一个包再查", ::pickRom, Modifier.fillMaxWidth().padding(top = 12.dp), PillKind.Secondary, enabled = !engine.romImport.active) }
      }
    }
  }
}

/** 「看细节」在 open 里的键 */
private const val MORE = "more"

private fun pickRom() = AppState.host.pick(arrayOf("*/*")) { uri -> refused(engine.rom.start(uri)) }

private fun refused(why: String?) {
  if (why != null) AppState.alert("现在不能查", why)
}

// ---------------- 选文件、正在查 ----------------

@Composable
private fun PickCard() {
  val p = LocalPal.current
  val s = engine.rom
  val err = s.error
  val why = rememberOff<String?>(null, AppState.tick) { s.cannotStart() }
  val stay = rememberOff(true) { store.prefs().getBoolean("fgService", true) }
  Column {
    if (err != null) Callout(
      if (err == GuestShell.Cancelled().message) "已取消。你的文件没有动过。" else (if (s.name.isEmpty()) "" else "「${s.name}」：") + err.trimEnd('。') + "。",
      Tone.Neutral, Ic.Info, CalloutStyle.Box, modifier = Modifier.padding(top = 4.dp, bottom = 12.dp).semantics { liveRegion = LiveRegionMode.Polite },
    )
    s.errorText?.let { t ->
      LinkButton("复制原因，发给开发者", { AppState.host.copy(t) }, icon = Ic.Copy, modifier = Modifier.padding(horizontal = Dim.Edge).padding(bottom = 12.dp), pad = 0.dp)
    }
    if (s.canCopy) AppCard(Modifier.padding(bottom = 12.dp)) {
      Txt("先复制到手机里再查", Ty.Section)
      Txt("App 会先存一份临时的，要的空间和这个文件一样大，查完就删。文件在网盘里的话会用流量。", Ty.Body, p.grey, Modifier.padding(top = 4.dp))
      PillButton("复制并检查", { refused(s.copyFirst()) }, Modifier.fillMaxWidth().padding(top = 16.dp), enabled = why == null)
    }
    AppCard(Modifier.padding(top = if (err == null) 4.dp else 0.dp)) {
      Txt("这个包缺什么，先看一看", Ty.Section)
      Txt(
        "选一个手机厂商的官方完整包（几个 GB 的 .zip，里面有 payload.bin 或 super.img），也可以直接选 payload.bin、super.img、system.img。" +
          "只读这个文件，不改它，不开机，也不联网。包要你自己准备，App 不提供下载。",
        Ty.Body, p.grey, Modifier.padding(top = 4.dp),
      )
      PillButton("选刷机包", ::pickRom, Modifier.fillMaxWidth().padding(top = 16.dp), if (s.canCopy) PillKind.Secondary else PillKind.Primary, enabled = why == null)
      val note = why ?: listOfNotNull(
        if (engine.running() || engine.busy) "虚拟机开着也能查，两边都会慢一点。" else null,
        if (stay) null else "「留在后台」关着，查的时候别切到别的 App，不然可能会停。",
      ).joinToString("")
      if (note.isNotEmpty()) Txt(note, Ty.Small, p.grey, Modifier.padding(top = 10.dp))
    }
  }
}

@Composable
private fun RunningCard() {
  val p = LocalPal.current
  val s = engine.rom
  val copying = s.phase == RomScan.Phase.COPY
  val pct = when {
    s.phase == RomScan.Phase.CHECK -> s.percent
    copying && s.all > 0 -> (s.done * 100 / s.all).toInt().coerceIn(0, 100)
    else -> -1
  }
  val title = when {
    s.stopping -> "正在停下…"
    copying -> "先复制到手机里"
    s.phase == RomScan.Phase.OPEN -> "正在打开文件"
    else -> "正在" + s.what.ifEmpty { "认格式" }
  }
  AppCard(Modifier.padding(top = 4.dp)) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      Txt(title, Ty.Section, modifier = Modifier.weight(1f))
      if (pct >= 0 && !s.stopping) Txt("$pct%", Ty.Link, p.violetText, Modifier.padding(start = 10.dp), maxLines = 1)
    }
    if (s.name.isNotEmpty()) Txt(s.name, Ty.Small, p.grey, maxLines = 2)
    Spacer(Modifier.height(12.dp))
    ProgressBar(if (pct < 0 || s.stopping) null else pct / 100f, desc = "检查进度")
    Txt(
      when {
        s.phase == RomScan.Phase.OPEN -> "文件在网盘里的话，手机可能要先把它下载完。"
        copying -> haveText(s.done, s.all).replace("已下", "已复制") + "。查完就删。"
        else -> "要几分钟，可以切到别的 App。" + if (engine.running() || engine.busy) "虚拟机照常能用，会慢一点；手机内存快不够时会自己停下。" else ""
      },
      Ty.Body, p.grey, Modifier.padding(top = 12.dp),
    )
    PillButton("取消", { s.cancel() }, Modifier.fillMaxWidth().padding(top = 16.dp), PillKind.Secondary, enabled = !s.stopping)
  }
}

// ---------------- 一直要看得到的几句 ----------------

@Composable
private fun Notices() {
  Column(Modifier.padding(horizontal = Dim.Edge).padding(top = 20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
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
private fun LastResult() {
  val s = engine.rom
  val t = rememberOff<String?>(null, s.seq) { if (s.error == null) s.last() else null } ?: return
  if (t == RomScan.HALF) {
    Callout(t, Tone.Neutral, Ic.Info, CalloutStyle.Box, modifier = Modifier.padding(top = 20.dp))
    return
  }
  Column {
    SectionLabel("上次的结果") { LinkButton("复制", { AppState.host.copy(t) }, pad = 0.dp) }
    RawBox(t.trimEnd(), Modifier.padding(horizontal = Dim.Edge))
  }
}

private fun meaning(f: Fate): String = when (f) {
  Fate.SELF -> "和原版不一样的地方，导入和开机时会照着改，每一处都写为什么"
  Fate.BOOT -> "只看文件看不出来，不拦着导入，可能会让它开不了机"
  Fate.NO -> "有一样就不能导入，会写明是什么"
}

@Composable
private fun Meanings() = Column {
  SectionLabel("查完会分三栏")
  ListGroup {
    for (f in Fate.entries) ListRow(f.label, meaning(f), leading = { AppIcon(iconOf(f), null, LocalPal.current.ink, Dim.IconRow) }, divider = f != Fate.entries.last())
  }
}

private fun iconOf(f: Fate) = when (f) {
  Fate.SELF -> Ic.Info
  Fate.BOOT -> Ic.Help
  Fate.NO -> Ic.Close
}

// ---------------- 导入 ----------------

/** 最上面一张：能不能导入、为什么，按钮紧跟着。用的是 RomSlot 那一个判断，和真的导入时一样 */
@Composable
private fun VerdictCard(r: RomReport) {
  val name = listOf(r.system, r.model).filter { it.isNotEmpty() }.joinToString(" · ")
  AppCard(Modifier.padding(top = 4.dp)) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      Txt(r.verdict(), Ty.PhoneName, modifier = Modifier.weight(1f))
      LinkButton("复制", { AppState.host.copy(engine.rom.copyText(r)) }, icon = Ic.Copy, pad = 0.dp)
    }
    Txt(r.because(), Ty.Note, modifier = Modifier.padding(top = 4.dp).semantics { liveRegion = LiveRegionMode.Polite })
    if (name.isNotEmpty()) Txt(name, Ty.Small, LocalPal.current.grey, Modifier.padding(top = 4.dp))
    if (r.canImport()) ImportPart(r) else if (r.slot() != null) {
      Txt("复制下来的有这个原因和包里的整张挂载表，只有路径和选项，没有你的信息。", Ty.Small, LocalPal.current.grey, Modifier.padding(top = 12.dp))
      PillButton("复制原因，发给开发者", { AppState.host.copy(engine.rom.copyRefusal(r)) }, Modifier.fillMaxWidth().padding(top = 12.dp), PillKind.Secondary)
    }
  }
}

/** 能导入的：按钮、进度、导入好了以后去新建 */
@Composable
private fun ImportPart(r: RomReport) {
  val p = LocalPal.current
  val m = engine.romImport
  val gap = Modifier.fillMaxWidth().padding(top = 16.dp)
  if (m.active) {
    val e = engine
    Row(gap, verticalAlignment = Alignment.CenterVertically) {
      Txt(if (m.stopping) "正在停下…" else "正在导入", Ty.Section, modifier = Modifier.weight(1f))
      if (e.sysAll > 0 && !m.stopping) Txt("${(e.sysDone * 100 / e.sysAll).coerceIn(0, 100)}%", Ty.Link, p.violetText)
    }
    Spacer(Modifier.height(12.dp))
    ProgressBar(if (e.sysAll > 0 && !m.stopping) (e.sysDone.toFloat() / e.sysAll).coerceIn(0f, 1f) else null, desc = "导入进度")
    Txt((if (e.sysAll > 0) e.sysWhat + "。" else "") + "解开以后还会和包里写的校验核对一遍。要几分钟，可以切到别的 App。", Ty.Body, p.grey, Modifier.padding(top = 12.dp))
    PillButton("取消导入", { m.cancel() }, gap, PillKind.Secondary, enabled = !m.stopping)
    return
  }
  val done = m.doneId
  if (done != null && m.doneFor === r) {
    Row(gap, verticalAlignment = Alignment.CenterVertically) {
      Txt("导入好了", Ty.Section, modifier = Modifier.weight(1f))
      AppIcon(Ic.Check, null, p.green, Dim.IconRow)
    }
    Txt(
      "已经放进系统库。用它单独建一台来试，默认不上网、不装 Root，内存最好给 4 GB 以上。等 10 分钟还到不了桌面就关机，在它的日志页把日志存成文件发给开发者。",
      Ty.Body, p.grey, Modifier.padding(top = 4.dp).semantics { liveRegion = LiveRegionMode.Polite },
    )
    PillButton("用它新建虚拟手机", { newVmWith(done) }, gap)
    return
  }
  val why = rememberOff<String?>(null, AppState.tick) { m.cannotStart(r) }
  val err = if (m.doneFor === r) m.error else null
  if (err != null) Txt(
    if (err == GuestShell.Cancelled().message) "已取消，解到一半的删掉了，你的文件没有动过。" else "没导入成：" + err.trimEnd('。') + "。你的文件没有动过。",
    Ty.Body, if (err == GuestShell.Cancelled().message) p.grey else p.red, Modifier.padding(top = 12.dp).semantics { liveRegion = LiveRegionMode.Polite },
  )
  PillButton(if (err != null) "再试一次" else "导入到系统库", { m.start(r)?.let { AppState.alert("现在不能导入", it) } }, gap, enabled = why == null)
  Txt(why ?: "解到系统库里，再单独建一台来开机。已有的虚拟手机都不动。", Ty.Small, p.grey, Modifier.padding(top = 10.dp))
}

// ---------------- 三栏 ----------------

@Composable
private fun FateRows(f: Fate, items: List<RomReport.Item>, open: SnapshotStateMap<String, Boolean>) = Column {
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
    ListGroup {
      ListRow(
        "一共 ${l.size} 处", "做了什么、为什么", divider = on, onClick = { open["fixes"] = !on },
        trailing = { AppIcon(if (on) Ic.Up else Ic.Down, if (on) "收起" else "展开", LocalPal.current.grey, 20.dp) },
      )
      if (on) l.forEachIndexed { i, x -> ListRow(x.what, x.from.label + "。" + x.why, divider = i < l.lastIndex) }
    }
  }
}

// ---------------- 结果 ----------------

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
