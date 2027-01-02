package com.xycs.vmbench

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.ScrollState
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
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

// 日志（样稿 GLog）+ 单份日志（LogFile）。
// 控制台是一张自己的卡：LazyColumn 按行画（最多 6000 行，和引擎留的一样，行号当 key），出错行亮一条、左边一道紫，`$ ` 开头的是蓝的；
// 往上滑就暂停跟随，点「回到最新」继续。行的读取和归类都在后台线程做，最多每秒 5 次。卡是实底，不做模糊。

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

private val LINE = TextStyle(color = Color(0xFFDCE3F5), fontSize = 12.sp, lineHeight = 19.sp, fontFamily = FontFamily.Monospace)
private val ERR = LINE.copy(color = Color.White)
private val PROMPT = LINE.copy(color = Color(0xFF8DB8FF))
private val ERR_MARK = Color(0xFFB9A8FF)
private val ERR_BACK = Color.White.copy(alpha = 0.13f)

/** 控制台那块：总是深的；字用深色那一套 */
private val CONSOLE_BACK = Color(0xE610162A)
private val CONSOLE_GREY = Color(0xFFAEB6CC)

@Composable
private fun ConsoleLineRow(l: ConsoleLine) {
  val m = if (l.kind == 1) Modifier.fillMaxWidth().clip(RoundedCornerShape(4.dp)).drawBehind {
    drawRect(ERR_BACK)
    drawRect(ERR_MARK, size = Size(3.dp.toPx(), size.height))
  } else Modifier.fillMaxWidth()
  BasicText(l.text, m.padding(horizontal = 8.dp, vertical = 1.dp), style = when (l.kind) { 1 -> ERR; 2 -> PROMPT; else -> LINE })
}

/** 一整页：光晕 + 固定的顶栏；里面是一列，自己分高度。键盘弹出时整页上移 */
@Composable
private fun LogPage(who: String?, title: String, actions: @Composable RowScope.() -> Unit, content: @Composable ColumnScope.(tall: Boolean) -> Unit) {
  val sides = WindowInsets.navigationBars.union(WindowInsets.displayCutout)
  Column(Modifier.fillMaxSize().then(if (LocalAurora.current) Modifier else Modifier.aurora()).statusBarsPadding().windowInsetsPadding(sides).imePadding()) {
    val wide = wideInset()
    Box(Modifier.padding(horizontal = wide)) { SubBar(who, { AppState.back() }, actions) }
    BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
      // 屏幕矮（横屏、小屏）、字很大时控制台没地方放：整页一起滚，控制台给一个固定的高
      val typing = WindowInsets.ime.getBottom(LocalDensity.current) > 0
      val tall = typing || maxHeight >= 560.dp && !bigText()
      Column(
        Modifier.fillMaxSize().then(if (tall) Modifier else Modifier.verticalScroll(rememberScrollState())).padding(horizontal = wide + Dim.Edge).padding(bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(if (typing) 8.dp else Dim.Gap),
      ) {
        if (!typing) PageTitle(title)
        content(tall)
      }
    }
  }
}

/** 下面还有没显示的：底下一截淡出去，不是一刀切断 */
private fun Modifier.fadeEnd(s: ScrollState) = graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen).drawWithContent {
  drawContent()
  val h = 28.dp.toPx()
  if (s.canScrollForward) drawRect(Brush.verticalGradient(listOf(Color.Black, Color.Transparent), size.height - h, size.height), Offset(0f, size.height - h), Size(size.width, h), blendMode = BlendMode.DstIn)
}

/** 一整页里控制台的高：够高就占满剩下的，不够就固定 */
@Composable
private fun ColumnScope.consoleSize(tall: Boolean) = if (tall) Modifier.weight(1f) else Modifier.height(360.dp)

@Composable
private fun ConsoleFrame(modifier: Modifier, header: @Composable RowScope.() -> Unit, body: @Composable BoxScope.() -> Unit) {
  Column(
    modifier.fillMaxWidth().softShadow(Color(0x331E2D64), 10.dp, 28.dp, Dim.RCard).clip(RoundedCornerShape(Dim.RCard)).background(CONSOLE_BACK).padding(start = 10.dp, end = 10.dp, top = 14.dp, bottom = 12.dp),
  ) {
    CompositionLocalProvider(LocalPal provides palOf(true)) {
      Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp), content = header)
      Box(Modifier.weight(1f).fillMaxWidth(), content = body)
    }
  }
}

@Composable
private fun ConsoleList(lines: List<ConsoleLine>, state: LazyListState, empty: String) {
  if (lines.isEmpty()) return Txt(empty, Ty.Small, CONSOLE_GREY, Modifier.padding(horizontal = 8.dp))
  LazyColumn(Modifier.fillMaxSize(), state = state) { items(lines.size, key = { it }) { i -> ConsoleLineRow(lines[i]) } }
}

// ---------------- 历史（开机摘要 / 失败记录） ----------------

/** late = 开完机以后才停的；stage = 停在第几步，摘要是 null */
private class HistItem(val file: File, val at: String, val stage: Int?, val size: String)
private class HistData(val digests: List<HistItem>, val fails: List<HistItem>) {
  val count: Int get() = digests.size + fails.size
}

private val NO_HIST = HistData(emptyList(), emptyList())
private val DIGEST_NAME = Regex("boot-(\\d{4})(\\d{2})(\\d{2})-(\\d{2})(\\d{2})(\\d{2})")
private val FAILED_NAME = Regex("fail-(\\d{4})(\\d{2})(\\d{2})-(\\d{2})(\\d{2})(\\d{2})(?:-s(\\d+))?")

private fun clock(m: MatchResult) = m.groupValues.let { "${it[2]}-${it[3]} ${it[4]}:${it[5]}" }

private fun failName(stage: Int?) = Words.get(if (stage != null && stage >= VmEngine.DONE) R.string.setting_log_crashed else R.string.setting_log_failed)

/** 「开机摘要 12-09 11:48」「开机失败 12-09 11:48」「意外停止 …」；认不出就用文件名 */
private fun prettyLogName(name: String): String {
  DIGEST_NAME.find(name)?.let { return Words.get(R.string.setting_log_digest_at, clock(it)) }
  FAILED_NAME.find(name)?.let { return failName(it.groupValues[7].toIntOrNull()) + " " + clock(it) }
  return name.removeSuffix(".log").removeSuffix(".txt")
}

/** 在后台线程调：列这台存下的开机摘要和失败记录（新的在前） */
private fun loadHistory(c: VmConfig): HistData {
  val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.ROOT)
  return HistData(
    VmEngine.bootDigests(c).map { f -> HistItem(f, DIGEST_NAME.find(f.name)?.let(::clock) ?: f.name, null, VmStore.sizeText(f.length())) },
    failedHistory(c).map { HistItem(it.file, fmt.format(Date(it.atMs)), it.stage, VmStore.sizeText(it.bytes)) },
  )
}

private val STAGE = intArrayOf(
  R.string.setting_stage0, R.string.setting_stage1, R.string.setting_stage2, R.string.setting_stage3, R.string.setting_stage4,
  R.string.setting_stage5, R.string.setting_stage6, R.string.setting_stage7, R.string.setting_stage8, R.string.setting_stage9,
)

/** 停在六步里的哪一步（下标 = VmEngine 的 stage），和开机页写的一样 */
private fun stepName(stage: Int) = BOOT_STEPS[bootStep6(stage.coerceAtLeast(0)).coerceAtMost(5)]

/** 六步里每一步要等到的东西，看日志时对得上；第一步在内核起来以前，没有 */
private fun stepParts(i: Int): String? = if (i == 0) null else STAGE.slice((if (i == 1) 0 else STEP_FROM[i] + 1)..STEP_FROM[i + 1]).joinToString(" · ") { Words.get(it) }

// ---------------- 日志页 ----------------

/** 每台选中的标签：点开一份历史日志再返回，还停在「历史」（只在这次打开 App 内记着） */
private val logTabs = HashMap<String, Int>()

@Composable
fun LogsScreen(c: VmConfig) {
  // 0 全部 / 1 开机步骤 / 2 错误 / 3 历史
  var tabState by remember(c.id) { mutableIntStateOf(logTabs[c.id] ?: 0) }
  val tab = tabState
  val setTab = { t: Int -> tabState = t; logTabs[c.id] = t }
  // 引擎当前台是不是这台（只在变的时候才重画整页）
  val mine by remember { derivedStateOf { AppState.tick; engine.current?.id == c.id } }
  // 要看失败记录的文件，放后台
  val phase by produceState(VmPhase.Stopped, c.id) {
    snapshotFlow { AppState.tick }.conflate().collect { value = withContext(UiIo.dispatcher) { vmPhase(c) } }
  }
  val errs by remember { derivedStateOf { AppState.tick; errorBadge(c) } }
  val hist by produceState(NO_HIST, c.id, phase, tab == 3) { value = withContext(Dispatchers.IO) { loadHistory(c) } }
  val failed by remember(hist) { derivedStateOf { AppState.tick; failedHere(c, hist.fails.isNotEmpty()) } }
  val typing = WindowInsets.ime.getBottom(LocalDensity.current) > 0
  LogPage(c.name, stringResource(R.string.setting_log), { LogMenu(c) }) { tall ->
    if (!typing) {
      Seg(
        listOf(
          stringResource(R.string.setting_log_all), stringResource(R.string.setting_log_steps),
          if (errs > 0) stringResource(R.string.setting_log_errors_n, errs) else stringResource(R.string.setting_log_errors),
          if (hist.count > 0) stringResource(R.string.setting_log_hist_n, hist.count) else stringResource(R.string.setting_log_hist),
        ), tab, setTab, label = stringResource(R.string.setting_log_filter),
      )
      if (failed) LiveTick { FailedNote(c) }
      if (tab != 3) LiveTick { SummaryCard(c, mine, phase) }
    }
    val more = rememberScrollState()
    val rest = if (tall) Modifier.weight(1f).fadeEnd(more).verticalScroll(more) else Modifier
    when (tab) {
      1 -> Column(rest) { if (mine) LiveTick { BootStepsCard() } else NoteText(stringResource(R.string.setting_log_steps_none), center = true) }
      3 -> Column(rest, verticalArrangement = Arrangement.spacedBy(Dim.Gap)) { HistoryList(hist, c.id) }
      // 换来源（全部 / 错误、换台、引擎当前台变了）就整张卡重来：跟随、暂停的那份、滚动位置都不留
      else -> key(tab == 2, mine, c.id) { ConsoleCard(c, mine, errorsOnly = tab == 2, consoleSize(tall)) }
    }
    if (tab != 1) LiveTick { if (mine && engine.hasConsole()) CommandDock { setTab(0) } }  // 步骤那页没有输出可看，地方留给清单
    if (!typing) LogButtons(c)
  }
}

/** 底部：两个常用的 + 分享会在哪留一份 */
@Composable
private fun LogButtons(c: VmConfig) {
  val busy = logBusy
  Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
    Two(
      bigText(), { GlassButton(stringResource(R.string.setting_log_copy), { copyDigest(c) }, it, enabled = !busy) },
      { MainButton(stringResource(R.string.setting_log_share), { shareDigestFile(c) }, it, busy = if (busy) stringResource(R.string.setting_log_busy) else null) },
    )
    NoteText(stringResource(R.string.setting_log_note), center = true)
  }
}

/** 顶栏右边的更多：几种导出都在里面 */
@Composable
private fun LogMenu(c: VmConfig) = RoundButton(Ic.MoreV, stringResource(R.string.setting_log_more), {
  AppState.choose(
    Words.get(R.string.setting_log),
    listOf(R.string.setting_log_copy, R.string.setting_log_save_zip, R.string.setting_log_save_text, R.string.setting_log_share_zip, R.string.setting_log_share_text).map { Words.get(it) }, -1,
  ) { i ->
    when (i) {
      0 -> copyDigest(c)
      1 -> saveDigestFile(c, zip = true)
      2 -> saveDigestFile(c, zip = false)
      3 -> shareDigestFile(c)
      else -> shareDigest(c)
    }
  }
}, enabled = !logBusy)

/** 这次开机的小结（真数据：用时、第几步）+ 一条分段 */
@Composable
private fun SummaryCard(c: VmConfig, mine: Boolean, phase: VmPhase) {
  val p = LocalPal.current
  val e = engine
  val n = BOOT_STEPS.size
  val old = rememberOff(0, c.id, phase) { failedHistory(c).firstOrNull()?.stage ?: 0 }
  val failStage = if (mine) e.stage else old
  val sec = if (phase == VmPhase.Running) e.bootedAfter else c.bootSec
  val head = when {
    phase == VmPhase.Running -> stringResource(R.string.setting_log_booted)
    phase == VmPhase.Booting -> stringResource(R.string.setting_log_booting)
    phase == VmPhase.ShuttingDown -> stringResource(R.string.setting_log_stopping)
    phase == VmPhase.Failed -> failName(failStage)
    c.bootSec > 0 -> stringResource(R.string.setting_log_last)
    else -> stringResource(R.string.setting_log_never)
  }
  val sub = when {
    phase == VmPhase.Running || phase == VmPhase.Stopped -> if (sec > 0) stringResource(R.string.setting_log_took, sec) else null
    phase == VmPhase.Booting -> bootStep6(e.stage.coerceAtLeast(0)).coerceAtMost(5).let { stringResource(R.string.setting_log_step_of, it + 1, n, BOOT_STEPS[it]) }
    phase == VmPhase.Failed && failStage >= VmEngine.DONE -> stringResource(R.string.setting_log_late)
    phase == VmPhase.Failed -> stringResource(R.string.setting_log_stuck, stepName(failStage))
    else -> null
  }
  GlassCard(gap = 10.dp) {
    val stack = bigText()
    Column(Modifier.semantics(mergeDescendants = true) {}) {
      Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Txt(head, Ty.Row, modifier = Modifier.weight(1f))
        if (sub != null && !stack && phase != VmPhase.Booting) Txt(sub, Ty.Small, p.grey)
      }
      if (sub != null && (stack || phase == VmPhase.Booting)) Txt(sub, Ty.Small, p.grey)
    }
    when {
      phase == VmPhase.Booting -> SegmentBar(n, done = bootStep6(e.stage), current = bootStep6(e.stage), doneColor = p.accent)
      phase == VmPhase.Failed -> SegmentBar(n, done = bootStep6(failStage), doneColor = p.accent)
      phase == VmPhase.Running || (phase == VmPhase.Stopped && c.bootSec > 0) -> SegmentBar(n, done = n, doneColor = p.accent)
    }
  }
}

private fun failedHere(c: VmConfig, hasFails: Boolean) = hasFails && engine.current?.id == c.id && !engine.isRunning(c) && engine.level == VmEngine.ERR

/** 上次没开起来 / 意外停止的提示（只在这台是当前台、没在跑、而且存下了失败记录时） */
@Composable
private fun FailedNote(c: VmConfig) =
  NoteCard(failName(engine.stage), engineNote(failReason(engine.status)) ?: stringResource(R.string.setting_log_saved), stringResource(R.string.setting_t_share)) { askShareLogs(c) }

// ---------------- 控制台 ----------------

/** 控制台输出：这台是当前台就跟引擎实时走，否则读上次开机日志的末尾；往上滑暂停跟随 */
@Composable
private fun ConsoleCard(c: VmConfig, mine: Boolean, errorsOnly: Boolean, modifier: Modifier) {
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
        Box(Modifier.size(8.dp).clip(CircleShape).background(if (running) Color(0xFF3DD68C) else CONSOLE_GREY))
        Txt(stringResource(if (errorsOnly) R.string.setting_log_console_errors else if (mine) R.string.setting_log_console else R.string.setting_log_console_last), Ty.Small, CONSOLE_GREY, Modifier.weight(1f), maxLines = if (bigText()) 2 else 1)
        Txt(
          stringResource(if (!mine) R.string.setting_log_readonly else if (!running) R.string.setting_log_stopped else if (follow) R.string.setting_log_follow else R.string.setting_log_paused),
          Ty.Small, CONSOLE_GREY, maxLines = 1,
        )
      }
    },
    body = {
      ConsoleList(shown, state, stringResource(if (errorsOnly) R.string.setting_log_empty_errors else R.string.setting_log_empty))
      if (!follow) Box(Modifier.align(Alignment.BottomEnd).clip(RoundedCornerShape(22.dp)).background(Color(0xFF242A3E))) {
        SmallButton(stringResource(R.string.setting_log_latest), { follow = true; frozen = null })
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

/** 六步清单，和开机页一样；下面小字是每一步要等的东西。走完的写用时，正在做的写「进行中」 */
@Composable
private fun BootStepsCard() {
  val e = engine
  val step = bootStep6(e.stage.coerceAtLeast(0))
  val running = e.running()
  GlassGroup {
    BOOT_STEPS.forEachIndexed { i, title ->
      val done = i < step
      val now = i == step
      GlassRow(
        title, sub = stepParts(i), lead = { StepDot(done, now && running, i + 1) },
        value = when {
          done && i > 0 && e.stageAt[STEP_FROM[i + 1]] > 0 -> stringResource(R.string.setting_log_sec, String.format(Locale.ROOT, "%.1f", maxOf(0.0, e.stageAt[STEP_FROM[i + 1]] - e.stageAt[STEP_FROM[i]])))
          now -> stringResource(if (running) R.string.setting_log_doing else R.string.setting_log_here)
          else -> null
        },
      )
    }
  }
}

// ---------------- 历史 ----------------

@Composable
private fun HistoryList(hist: HistData, vmId: String) {
  GroupLabel(stringResource(R.string.setting_log_digests))
  HistRows(hist.digests, Ic.Document, vmId)
  GroupLabel(stringResource(R.string.setting_log_fails))
  HistRows(hist.fails, Ic.Warn, vmId)
}

@Composable
private fun HistRows(l: List<HistItem>, icon: ImageVector, vmId: String) = GlassGroup {
  if (l.isEmpty()) GlassRow(stringResource(R.string.setting_log_hist_none))
  for (h in l) GlassRow(
    if (h.stage == null) h.at else failName(h.stage), value = h.size, tile = Tile(icon, if (h.stage == null) TileColor.Blue else TileColor.Grey),
    sub = if (h.stage == null) null else if (h.stage >= VmEngine.DONE) h.at else h.at + " · " + stringResource(R.string.setting_log_stuck, stepName(h.stage)),
    onClick = { AppState.go(Route.LogFile(vmId, h.file.path)) },
  )
}

// ---------------- 底部的命令输入 ----------------

private val QUICK_CMDS = listOf("logcat -d", "dmesg", "ps -A", "getprop", "ls /sdcard")

/** 常用命令 + 输入框 + 执行；发出去后切回「全部」好看到输出。只在这台开着、有控制台时才画 */
@Composable
private fun CommandDock(onSent: () -> Unit) {
  val p = LocalPal.current
  var cmd by remember { mutableStateOf("") }
  val send = {
    val s = cmd.trim()
    if (s.isNotEmpty() && engine.sendCommand(s)) cmd = ""
    onSent()
  }
  Column(verticalArrangement = Arrangement.spacedBy(Dim.Gap)) {
    val say = stringResource(R.string.setting_log_cmds)
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).semantics { contentDescription = say }, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      for (s in QUICK_CMDS) Box(
        Modifier.heightIn(min = 44.dp).tap({ engine.sendCommand(s); onSent() }, ring = 22.dp).glass(22.dp).padding(horizontal = 14.dp), contentAlignment = Alignment.Center,
      ) { CodeText(s, 13) }
    }
    val hint = stringResource(R.string.setting_log_cmd)
    BasicTextField(
      cmd, { cmd = it }, Modifier.fillMaxWidth().semantics { contentDescription = hint }, singleLine = true, cursorBrush = SolidColor(p.accent), textStyle = Ty.Body.style(p.ink).copy(fontFamily = FontFamily.Monospace),
      keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Done),
      keyboardActions = KeyboardActions(onDone = { send() }),
      decorationBox = { inner ->
        Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).glass(26.dp).padding(start = 18.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          Box(Modifier.weight(1f)) {
            if (cmd.isEmpty()) Txt(hint, Ty.Body, p.grey, maxLines = 1)
            inner()
          }
          Box(
            Modifier.size(44.dp).tap(send, ring = 22.dp).clip(CircleShape).background(p.accent), contentAlignment = Alignment.Center,
          ) { AppIcon(Ic.ArrowUpSend, stringResource(R.string.setting_log_cmd_run), p.onAccent, 21.dp) }
        }
      },
    )
  }
}

// ---------------- 单份日志 ----------------

@Composable
fun LogFileScreen(c: VmConfig, path: String) {
  val f = remember(path) { File(path) }
  val lines by produceState<List<ConsoleLine>?>(null, path) { value = withContext(Dispatchers.IO) { classify(tailLines(f)) } }
  val state = rememberLazyListState()
  val busy = logBusy
  LogPage(c.name, prettyLogName(f.name), {
    RoundButton(Ic.Copy, stringResource(R.string.setting_t_copy), { logJob({ tailLines(f).joinToString("\n") }) { AppState.host.copy(it) } }, enabled = !busy)
    val say = stringResource(R.string.setting_log_share)
    RoundButton(Ic.Share, say, { logJob({ tailLines(f).joinToString("\n") }) { AppState.host.share(it, say) } }, enabled = !busy)
  }) { tall ->
    ConsoleFrame(
      consoleSize(tall),
      header = {
        Txt(f.name, Ty.Small, CONSOLE_GREY, Modifier.weight(1f), maxLines = if (bigText()) 3 else 1)
        Txt(lines?.let { pluralStringResource(R.plurals.setting_log_file_lines, it.size, it.size) } ?: stringResource(R.string.setting_log_loading), Ty.Small, CONSOLE_GREY, maxLines = 1)
      },
      body = { ConsoleList(lines ?: emptyList(), state, stringResource(if (lines == null) R.string.setting_log_loading else R.string.setting_log_empty)) },
    )
    Two(bigText(), {
      GlassButton(stringResource(R.string.base_delete), {
        AppState.confirm(Words.get(R.string.setting_log_file_del_ask), Words.get(R.string.setting_log_file_del_body), Words.get(R.string.base_delete), danger = true) {
          f.delete()
          AppState.back()
        }
      }, it, red = true)
    }, {
      GlassButton(stringResource(R.string.setting_log_file_save), {
        // 整份文件原样存到 Download（失败日志可能很大，后台写）
        val name = "vm-日志-${c.id}-" + f.name.removeSuffix(".log").removeSuffix(".txt") + ".txt"
        logJob({ AppState.host.saveFile(name) { o -> f.inputStream().use { it.copyTo(o, 1 shl 16) } } }) { uri ->
          if (uri != null) AppState.host.toast(Words.get(R.string.setting_log_file_saved, name))
        }
      }, it, enabled = !busy)
    })
  }
}
