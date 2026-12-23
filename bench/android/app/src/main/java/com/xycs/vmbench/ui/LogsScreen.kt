package com.xycs.vmbench

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext

// 日志与终端（样稿 S21）+ 单份日志查看（LogFile）。
// 控制台是一张自己的卡：LazyColumn 按行画（最多 6000 行，和引擎留的一样，行号当 key），出错行红底，`$ ` 提示符强调色；
// 往上滑就暂停跟随，点「回到最新」继续。行的读取和归类都在后台线程做，最多每秒 5 次。

/** 控制台最多留的行数 */
private const val CONSOLE_CAP = 6000

/** 一行控制台文字：kind 0 普通 / 1 出错 / 2 `$ ` 提示符 */
@Immutable
private class ConsoleLine(val text: String, val kind: Int)

private fun isErrLine(s: String): Boolean = VmEngine.ERR_LINE.matcher(s).find() && !s.contains("\$(echo")

/** 在后台线程调：给每一行定个样式 */
private fun classify(src: List<String>): List<ConsoleLine> {
  val out = ArrayList<ConsoleLine>(src.size)
  for (s in src) out.add(ConsoleLine(s, if (isErrLine(s)) 1 else if (s.startsWith("$ ")) 2 else 0))
  return out
}

/** 控制台文字的三种样子（等宽 11.5/17） */
@Immutable
private class ConsoleStyles(val normal: TextStyle, val err: TextStyle, val prompt: TextStyle, val errBg: Color)

@Composable
private fun rememberConsoleStyles(): ConsoleStyles {
  val p = LocalPal.current
  return remember(p) {
    val base = TextStyle(color = p.consoleText, fontSize = 11.5.sp, lineHeight = 17.sp, fontFamily = FontFamily.Monospace)
    ConsoleStyles(base, base.copy(color = p.danger), base.copy(color = p.accentText), p.dangerBg)
  }
}

@Composable
private fun ConsoleLineRow(l: ConsoleLine, st: ConsoleStyles) {
  val m = if (l.kind == 1) Modifier.fillMaxWidth().clip(RoundedCornerShape(4.dp)).background(st.errBg) else Modifier.fillMaxWidth()
  BasicText(
    l.text, m.padding(horizontal = 4.dp),
    style = when (l.kind) { 1 -> st.err; 2 -> st.prompt; else -> st.normal },
  )
}

/** 一整页：背景 + 状态栏留白 + 键盘弹出时整页上移；中间那块占满剩下的高度（里面放自己的列表） */
@Composable
private fun LogPageFrame(header: @Composable () -> Unit, bottom: @Composable () -> Unit, content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
  val p = LocalPal.current
  Column(Modifier.fillMaxSize().background(p.bg).statusBarsPadding().imePadding()) {
    header()
    Column(Modifier.weight(1f).fillMaxWidth(), content = content)
    bottom()
  }
}

/** 控制台那张卡：深底、圆角 24、1dp 边；header 一行，body 占满剩下的高度 */
@Composable
private fun ConsoleFrame(modifier: Modifier, header: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit, body: @Composable BoxScope.() -> Unit) {
  val p = LocalPal.current
  val shape = RoundedCornerShape(Dim.R24)
  Column(
    modifier.padding(start = Dim.Gutter, end = Dim.Gutter, top = 12.dp, bottom = 12.dp).fillMaxWidth()
      .clip(shape).background(p.console).border(1.dp, p.consoleBorder, shape).padding(16.dp),
  ) {
    Row(Modifier.fillMaxWidth().heightIn(min = 20.dp), verticalAlignment = Alignment.CenterVertically, content = header)
    Spacer(Modifier.height(12.dp))
    Box(Modifier.weight(1f).fillMaxWidth(), content = body)
  }
}

@Composable
private fun ConsoleList(lines: List<ConsoleLine>, state: LazyListState, empty: String) {
  val p = LocalPal.current
  val st = rememberConsoleStyles()
  if (lines.isEmpty()) {
    T(empty, 12, p.text3, lineHeight = 18)
    return
  }
  LazyColumn(Modifier.fillMaxSize(), state = state) {
    items(lines.size, key = { it }) { i -> ConsoleLineRow(lines[i], st) }
  }
}

// ---------------- 历史（开机摘要 / 失败记录） ----------------

private class HistItem(val file: File, val title: String, val sub: String?, val size: String)
private class HistData(val digests: List<HistItem>, val fails: List<HistItem>) {
  val count: Int get() = digests.size + fails.size
}

private val NO_HIST = HistData(emptyList(), emptyList())
private val DIGEST_NAME = Regex("boot-(\\d{4})(\\d{2})(\\d{2})-(\\d{2})(\\d{2})(\\d{2})")

/** 「开机摘要 12-09 11:48」「开机失败 12-09 11:48」「意外停止 …」；认不出就用文件名 */
private fun prettyLogName(name: String): String {
  DIGEST_NAME.find(name)?.let { return "开机摘要 ${it.groupValues[2]}-${it.groupValues[3]} ${it.groupValues[4]}:${it.groupValues[5]}" }
  Regex("fail-(\\d{4})(\\d{2})(\\d{2})-(\\d{2})(\\d{2})(\\d{2})(?:-s(\\d+))?").find(name)
    ?.let { return "${failWord(it.groupValues[7].toIntOrNull())} ${it.groupValues[2]}-${it.groupValues[3]} ${it.groupValues[4]}:${it.groupValues[5]}" }
  return name.removeSuffix(".log").removeSuffix(".txt")
}

/** 在后台线程调：列这台存下的开机摘要和失败记录（新的在前） */
private fun loadHistory(c: VmConfig): HistData {
  val digests = VmEngine.bootDigests(c).map { f ->
    HistItem(f, prettyLogName(f.name), "诊断摘要，可以直接复制发出去", VmStore.sizeText(f.length()))
  }
  val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.ROOT)
  val fails = failedHistory(c).map { fi ->
    val step = STEP_SHORT.getOrNull(fi.stage)
    HistItem(fi.file, fmt.format(Date(fi.atMs)), if (fi.stage >= VmEngine.DONE) "开完机之后意外停止" else if (step != null) "停在「$step」" else null, VmStore.sizeText(fi.bytes))
  }
  return HistData(digests, fails)
}

// ---------------- 日志页 ----------------

/** 每台选中的标签：点开一份历史日志再返回，还停在「历史」（只在这次打开 App 内记着） */
private val logTabs = HashMap<String, Int>()

@Composable
fun LogsScreen(c: VmConfig) {
  // 0 全部 / 1 开机步骤 / 2 出错 / 3 历史
  var tabState by remember(c.id) { mutableIntStateOf(logTabs[c.id] ?: 0) }
  val tab = tabState
  val setTab = { t: Int -> tabState = t; logTabs[c.id] = t }
  // 引擎当前台是不是这台（只在变的时候才重画整页）
  val mine by remember { derivedStateOf { AppState.tick; engine.current?.id == c.id } }
  val phase by remember { derivedStateOf { AppState.tick; vmPhase(c) } }
  val errs by remember { derivedStateOf { AppState.tick; if (engine.current?.id == c.id) engine.errorCount() else 0 } }
  val hist by produceState(NO_HIST, c.id, phase, tab == 3) { value = withContext(Dispatchers.IO) { loadHistory(c) } }
  LogPageFrame(
    header = { LogsHeader(c) },
    bottom = {
      LiveTick {
        if (mine && engine.hasConsole()) CommandDock { setTab(0) } else Spacer(Modifier.navigationBarsPadding())
      }
    },
  ) {
    Filters(tab, setTab, if (mine) errs else 0, hist.count)
    LiveTick { FailedNote(c, mine, hist.fails.isNotEmpty()) }
    when (tab) {
      1 -> LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(bottom = 16.dp)) {
        item("sum") { LiveTick { SummaryCard(c, mine) } }
        item("steps") { if (mine) BootStepsCard() else NoteCard("这台还没在这次打开 App 后开过机。上次开机：${if (c.bootSec > 0) "${c.bootSec} 秒" else "没开完"}") }
      }
      3 -> HistoryList(hist, c.id)
      else -> {
        LiveTick { SummaryCard(c, mine) }
        // 换来源（全部 / 出错、换台、引擎当前台变了）就整张卡重来：跟随、暂停的那份、滚动位置都不留
        key(tab == 2, mine, c.id) { ConsoleCard(c, mine, errorsOnly = tab == 2, Modifier.weight(1f)) }
      }
    }
  }
}

/** 顶栏：返回 + 标题 + 复制诊断摘要 / 分享日志 / 更多（老的几个导出动作都在「更多」里） */
@Composable
private fun LogsHeader(c: VmConfig) {
  val busy = logBusy
  BackHeader("日志与终端", trailing = {
    CircleIconButton(Ic.Copy, "复制诊断摘要", { copyDigest(c) }, enabled = !busy, iconSize = 20.dp)
    Spacer(Modifier.width(8.dp))
    CircleIconButton(Ic.Share, "分享日志", { shareDigest(c) }, enabled = !busy, iconSize = 20.dp)
    Spacer(Modifier.width(8.dp))
    CircleIconButton(Ic.MoreV, "更多操作", {
      AppState.choose("日志", listOf("复制摘要", "存成文件", "分享文件", "分享"), -1) { i ->
        when (i) {
          0 -> copyDigest(c)
          1 -> saveDigestFile(c)
          2 -> shareDigestFile(c)
          else -> shareDigest(c)
        }
      }
    }, enabled = !busy)
  })
}

/** 筛选标签：全部 / 开机步骤 / 出错 N / 历史 N */
@Composable
private fun Filters(tab: Int, onTab: (Int) -> Unit, errs: Int, history: Int) {
  Row(
    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = Dim.Gutter).padding(bottom = 4.dp)
      .semantics { contentDescription = "筛选" },
    horizontalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    FilterChipBtn("全部", tab == 0, { onTab(0) })
    FilterChipBtn("开机步骤", tab == 1, { onTab(1) })
    FilterChipBtn("出错", tab == 2, { onTab(2) }, count = if (errs > 0) errs else null)
    FilterChipBtn("历史", tab == 3, { onTab(3) }, count = if (history > 0) history else null, countTone = Tone.Neutral)
  }
}

/** 这次开机的小结（真数据：用时、第几步、出错条数）+ 右边 10 段的小条 */
@Composable
private fun SummaryCard(c: VmConfig, mine: Boolean) {
  val p = LocalPal.current
  val e = engine
  val phase = vmPhase(c)
  val n = VmEngine.STAGES.size
  val errs = if (mine) e.errorCount() else 0
  val errText = if (errs > 0) " · $errs 条出错" else ""
  val failStage = if (mine) e.stage else (failedHistory(c).firstOrNull()?.stage ?: 0)
  val head = buildAnnotatedString {
    fun mono(s: String) = withStyle(SpanStyle(fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Medium)) { append(s) }
    when {
      phase == VmPhase.Running -> {
        append("开机完成")
        if (e.bootedAfter > 0) {
          append(" · 用时 ")
          mono("${e.bootedAfter}")
          append(" 秒")
        }
      }
      phase == VmPhase.Booting -> {
        append("开机中 · 第 ")
        mono("${e.stage.coerceIn(0, n - 1) + 1}")
        append(" / $n 步")
      }
      phase == VmPhase.ShuttingDown -> append("正在关机")
      phase == VmPhase.Failed -> append(failWord(failStage))
      c.bootSec > 0 -> {
        append("上次开机用了 ")
        mono("${c.bootSec}")
        append(" 秒")
      }
      else -> append("还没有开机记录")
    }
  }
  val sub = when {
    phase == VmPhase.Running -> "$n/$n 步$errText"
    phase == VmPhase.Booting -> STEP_SHORT[e.stage.coerceIn(0, n - 1)] + errText
    phase == VmPhase.ShuttingDown -> "正在关机"
    phase == VmPhase.Failed && failStage >= VmEngine.DONE -> "开完机之后自己停的$errText"
    phase == VmPhase.Failed -> "停在第 ${failStage.coerceIn(0, n - 1) + 1}/$n 步「${STEP_SHORT[failStage.coerceIn(0, n - 1)]}」$errText"
    else -> "已关机"
  }
  AppCard(
    modifier = Modifier.heightIn(min = 64.dp), radius = Dim.R20, padding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
  ) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      Column(Modifier.weight(1f)) {
        TRich(head, 14, p.text, lineHeight = 1.35f)
        T(sub, 12, p.text2, lineHeight = 16, maxLines = 2, modifier = Modifier.padding(top = 2.dp))
      }
      Spacer(Modifier.width(14.dp))
      val strip = Modifier.width(92.dp)
      when {
        phase == VmPhase.Booting -> SegmentBar(n, done = e.stage, current = e.stage, height = 6.dp, gap = 2.dp, modifier = strip)
        phase == VmPhase.Failed -> SegmentBar(n, done = failStage, failedAt = failStage.coerceIn(0, n - 1), doneColor = p.success, height = 6.dp, gap = 2.dp, modifier = strip)
        phase == VmPhase.Running || (phase == VmPhase.Stopped && c.bootSec > 0) ->
          SegmentBar(n, done = n, doneColor = p.success, height = 6.dp, gap = 2.dp, modifier = strip)
        else -> SegmentBar(n, done = 0, height = 6.dp, gap = 2.dp, modifier = strip)
      }
    }
  }
}

/** 上次开机失败 / 意外停止的提示（只在这台是当前台、没在跑、而且存下了失败记录时） */
@Composable
private fun FailedNote(c: VmConfig, mine: Boolean, hasFails: Boolean) {
  val e = engine
  if (mine && hasFails && !e.isRunning(c) && e.level == VmEngine.ERR) {
    Box(Modifier.padding(top = 10.dp)) {
      Callout(
        "上次${lastFailWord(c)}：${failReason(e.status)}。日志已存进「历史」",
        Tone.Danger, Ic.Warn, CalloutStyle.Box, action = "分享" to { shareDigest(c) },
      )
    }
  }
}

@Composable
private fun NoteCard(text: String) {
  AppCard(modifier = Modifier.padding(top = 10.dp), radius = Dim.R22) {
    T(text, 13, LocalPal.current.text2, lineHeight = 20)
  }
}

// ---------------- 控制台 ----------------

/** 控制台输出：这台是当前台就跟引擎实时走，否则读上次开机日志的末尾；往上滑暂停跟随 */
@Composable
private fun ConsoleCard(c: VmConfig, mine: Boolean, errorsOnly: Boolean, modifier: Modifier) {
  val p = LocalPal.current
  val lines by rememberConsoleLines(c, mine, errorsOnly)
  val state = rememberLazyListState()
  var follow by remember { mutableStateOf(true) }
  // 暂停时画的是暂停那一刻的一份，免得新行进来把正在看的行顶走
  var frozen by remember { mutableStateOf<List<ConsoleLine>?>(null) }
  val shown = frozen ?: lines
  // 手指一开始往回拖（列表不在顶上时）就马上暂停：不然实时进来的新行会把正在拖的列表又拉回底下
  LaunchedEffect(state) {
    state.interactionSource.interactions.collect { i ->
      if (i is DragInteraction.Start && follow && state.canScrollBackward) {
        follow = false
        frozen = lines
      }
    }
  }
  // 手停下来的时候：在最底下 = 继续跟随，不在 = 暂停
  LaunchedEffect(state) {
    snapshotFlow { state.isScrollInProgress }.collect { moving ->
      if (!moving) {
        val atEnd = !state.canScrollForward
        if (atEnd != follow) {
          follow = atEnd
          frozen = if (atEnd) null else lines
        }
      }
    }
  }
  LaunchedEffect(shown, follow) {
    if (follow && shown.isNotEmpty()) state.scrollToItem(shown.lastIndex)
  }
  ConsoleFrame(
    modifier,
    header = {
      LiveTick {
        val running = mine && engine.isRunning(c)
        Box(
          Modifier.size(7.dp).drawBehind {
            val col = if (running) p.success else p.text3
            if (running) drawCircle(p.successHalo, radius = size.minDimension / 2 + 3.dp.toPx())
            drawCircle(col)
          },
        )
        Spacer(Modifier.width(10.dp))
        T(
          c.name + if (errorsOnly) " · 出错的行" else if (mine) " · 控制台" else " · 上次开机日志", 12, p.text2,
          maxLines = 1, modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(8.dp))
        T(
          when {
            !mine -> "只读 · 最后 $CONSOLE_CAP 行"
            !running -> "已停止"
            follow -> "实时 · 自动滚动"
            else -> "已暂停滚动"
          },
          12, p.text3, maxLines = 1,
        )
      }
    },
    body = {
      ConsoleList(
        shown, state,
        if (errorsOnly) "没有出错的行。" else if (mine) "还没有日志：开一次机就有了。" else "还没有日志：这台开一次机就有了。",
      )
      if (!follow) {
        Box(Modifier.align(Alignment.BottomEnd)) {
          ChipButton("回到最新", { follow = true; frozen = null }, p.onAccent, p.accent, icon = Ic.Down)
        }
      }
    },
  )
}

/**
 * 控制台的行：这台是当前台就跟着引擎走（最多每秒 5 次，在后台线程取和归类），否则读上次开机日志的末尾（一次）。
 * 引擎的日志本来就最多 6000 行，这里最多也留 6000 行（和引擎一致）。
 */
@Composable
private fun rememberConsoleLines(c: VmConfig, mine: Boolean, errorsOnly: Boolean): State<List<ConsoleLine>> {
  val st = remember(c.id, mine, errorsOnly) { mutableStateOf<List<ConsoleLine>>(emptyList()) }
  LaunchedEffect(c.id, mine, errorsOnly) {
    if (!mine) {
      st.value = withContext(Dispatchers.IO) {
        var l = tailLines(File(c.logs(), "last.log"))
        if (errorsOnly) l = l.filter { isErrLine(it) }
        classify(l.takeLast(CONSOLE_CAP))
      }
    } else {
      var prev: List<String>? = null
      snapshotFlow { AppState.tick }.conflate().collect {
        val raw = withContext(Dispatchers.IO) {
          val all = if (errorsOnly) engine.errorLines() else engine.lines()
          if (all.size > CONSOLE_CAP) all.subList(all.size - CONSOLE_CAP, all.size) else all
        }
        // 没变（条数、第一行、最后一行都是同一个对象）就不重新归类
        val p = prev
        val same = p != null && p.size == raw.size && (raw.isEmpty() || (p.last() === raw.last() && p.first() === raw.first()))
        if (!same) {
          prev = raw
          st.value = withContext(Dispatchers.IO) { classify(raw) }
        }
        delay(200)
      }
    }
  }
  return st
}

// ---------------- 开机步骤 ----------------

/** 10 步清单：走完的写用时（秒），正在做的写「进行中」，没到的写「—」 */
@Composable
private fun BootStepsCard() {
  AppState.tick
  val e = engine
  val stage = e.stage
  val n = VmEngine.STAGES.size
  val running = e.running()
  Column {
    SectionLabel("开机步骤", hint = "耗时 · 秒")
    AppCard(radius = Dim.R24, padding = PaddingValues(horizontal = 18.dp, vertical = 8.dp)) {
      for (i in 0 until n) {
        val done = i < stage || stage >= VmEngine.DONE
        val on = !done && i == stage && running
        val st = if (done) StepState.Done else if (on) StepState.Current else StepState.Pending
        val trailing = when {
          done && i < n - 1 && e.stageAt[i + 1] > 0 -> String.format(Locale.ROOT, "%.1f", maxOf(0.0, e.stageAt[i + 1] - e.stageAt[i]))
          done -> "—"
          on -> "进行中"
          i == stage && !running -> "停在这"
          else -> "—"
        }
        StepItem(st, i + 1, STEP_SHORT[i], trailing, first = i == 0, last = i == n - 1)
      }
    }
  }
}

// ---------------- 历史 ----------------

@Composable
private fun androidx.compose.foundation.layout.ColumnScope.HistoryList(hist: HistData, vmId: String) {
  LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(bottom = 16.dp)) {
    item("dh") { SectionLabel("开机摘要", hint = if (hist.digests.isEmpty()) null else "最多 10 份") }
    if (hist.digests.isEmpty()) item("nod") {
      NoteCardPlain("还没有开机摘要。开机结束（开完了，或者虚拟机自己退出了）会自动存一份诊断摘要（最多 10 份）。")
    } else item("digests") {
      ListGroup {
        hist.digests.forEachIndexed { i, h ->
          ListRow(
            h.title, h.sub, h.size, leading = { IconTile(Ic.Document, Tone.Neutral, 40.dp, 13.dp) }, chevron = true,
            divider = i < hist.digests.size - 1, dividerInset = 70.dp, minHeight = 64.dp,
            onClick = { AppState.go(Route.LogFile(vmId, h.file.path)) },
          )
        }
      }
    }
    item("fh") { SectionLabel("开机失败、意外停止的记录", hint = if (hist.fails.isEmpty()) null else "最多 10 份") }
    if (hist.fails.isEmpty()) item("nof") {
      NoteCardPlain("没有失败记录。开机没完成就停了、或者开完机后意外停止，会自动存一份（最多 10 份）。")
    } else item("fails") {
      ListGroup {
        hist.fails.forEachIndexed { i, h ->
          ListRow(
            h.title, h.sub, h.size, leading = { IconTile(Ic.AlertTriangle, Tone.Danger, 40.dp, 13.dp) }, chevron = true,
            divider = i < hist.fails.size - 1, dividerInset = 70.dp, minHeight = 64.dp,
            onClick = { AppState.go(Route.LogFile(vmId, h.file.path)) },
          )
        }
      }
    }
  }
}

@Composable
private fun NoteCardPlain(text: String) {
  AppCard(radius = Dim.R22) { T(text, 13, LocalPal.current.text2, lineHeight = 20) }
}

// ---------------- 底部的命令输入 ----------------

private val QUICK_CMDS = listOf("logcat -d", "dmesg", "ps -A", "getprop", "ls /sdcard")

/** 常用命令 + 输入框 + 发送；发出去后切回「全部」好看到输出。只在这台开着、有控制台时才画 */
@Composable
private fun CommandDock(onSent: () -> Unit) {
  val p = LocalPal.current
  var cmd by remember { mutableStateOf("") }
  val send = {
    val s = cmd.trim()
    if (s.isNotEmpty() && engine.sendCommand(s)) cmd = ""
    onSent()
  }
  val line = p.divider
  Column(
    Modifier.fillMaxWidth().background(p.bg)
      .drawBehind { drawLine(line, Offset(0f, 0.5f), Offset(size.width, 0.5f), 1.dp.toPx()) }
      .navigationBarsPadding().padding(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 10.dp),
  ) {
    Row(
      Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).semantics { contentDescription = "常用命令" },
      horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      for (s in QUICK_CMDS) CommandChip(s, { engine.sendCommand(s); onSent() })
    }
    Row(Modifier.padding(top = 2.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
      AppTextField(
        cmd, { cmd = it }, "输入命令，比如 uname -r", mono = true, radius = 27.dp,
        keyboard = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii),
        onDone = send, modifier = Modifier.weight(1f),
      )
      CircleIconButton(Ic.ArrowUpSend, "执行命令", send, size = 52.dp, bg = p.accent, tint = p.onAccent, iconSize = 22.dp)
    }
  }
}

// ---------------- 单份日志 ----------------

@Composable
fun LogFileScreen(c: VmConfig, path: String) {
  val p = LocalPal.current
  val f = remember(path) { File(path) }
  val lines by produceState<List<ConsoleLine>?>(null, path) { value = withContext(Dispatchers.IO) { classify(tailLines(f)) } }
  val state = rememberLazyListState()
  LogPageFrame(
    header = {
      BackHeader(prettyLogName(f.name), trailing = {
        CircleIconButton(Ic.Copy, "复制", { logJob({ tailLines(f).joinToString("\n") }) { AppState.host.copy(it) } }, enabled = !logBusy, iconSize = 20.dp)
        Spacer(Modifier.width(8.dp))
        CircleIconButton(Ic.Share, "分享", { logJob({ tailLines(f).joinToString("\n") }) { AppState.host.share(it, "分享日志") } }, enabled = !logBusy, iconSize = 20.dp)
      })
    },
    bottom = { Spacer(Modifier.navigationBarsPadding()) },
  ) {
    Row(Modifier.fillMaxWidth().padding(horizontal = Dim.Gutter).padding(bottom = 4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
      PillButton("存成文件", {
        // 整份文件原样存到 Download（失败日志可能很大，后台写）
        val name = "vm-日志-${c.id}-" + f.name.removeSuffix(".log").removeSuffix(".txt") + ".txt"
        logJob({ AppState.host.saveFile(name) { o -> f.inputStream().use { it.copyTo(o, 1 shl 16) } } }) { uri ->
          if (uri != null) AppState.host.toast("已存到 Download：$name")
        }
      }, Modifier.weight(1f), PillKind.Secondary, enabled = !logBusy, height = 48.dp)
      PillButton("删除这份", {
        AppState.confirm("删除这份日志？", "删除后找不回来。", "删除", danger = true) {
          f.delete()
          AppState.back()
        }
      }, Modifier.weight(1f), PillKind.Danger, height = 48.dp)
    }
    ConsoleFrame(
      Modifier.weight(1f),
      header = {
        AppIcon(Ic.Document, null, p.text2, 14.dp)
        Spacer(Modifier.width(8.dp))
        T(f.name, 12, p.text2, maxLines = 1, modifier = Modifier.weight(1f))
        Spacer(Modifier.width(8.dp))
        T(lines?.let { "${it.size} 行" } ?: "读取中…", 12, p.text3, maxLines = 1)
      },
      body = { ConsoleList(lines ?: emptyList(), state, if (lines == null) "读取中…" else "这份日志是空的。") },
    )
  }
}
