package com.xycs.vmbench

import android.net.Uri
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.xycs.vmbench.rom.RomException
import com.xycs.vmbench.rom.RomLook
import com.xycs.vmbench.rom.RomReport
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream

// 导入文件（样稿 GImport、GCheck）：通用系统和厂商刷机包都从一个地方选，App 自己认。认文件 → 检查（只有厂商包，RomScan）→ 导入 → 用它新建。
// 能不能导入只看 RomSlot.why（RomReport.canImport），查完停下来由人点；通用系统认出来就直接导入。
// 检查结果那几块（三栏、全部检查项）在 RomCheckScreen.kt。

// ---------------- 走到哪了 ----------------

internal enum class ImportStep {
  /** 还没选（或者取消了） */
  NONE,
  LOOK,
  /** 认出来了，现在还不能开始 */
  WAIT,
  /** 在网盘里：先复制到手机里才能查 */
  COPY,
  CHECK,
  /** 查完了，能导入，等人点 */
  READY,
  IMPORT,
  DONE,
  BAD
}

/** 从哪台的设置点进来的：导好了问它换不换。vm 是那台的编号，换谁只看它 */
internal class SwitchTo(val vm: String, val done: (String) -> Unit)

/** 放在页面外面：做的事在后台，离开再回来接着看。同一时间只有一个 */
internal object Importing {
  private var uris = listOf<Uri>()

  /** 选的是文件夹；不是就是 null */
  private var tree: Uri? = null

  /** 选的文件叫什么、多大（-1 不知道）。只在这里显示，不进日志和复制的文字 */
  var name by mutableStateOf("")
  var size by mutableStateOf(-1L)
  var looking by mutableStateOf(false)
    private set

  /** 认出来是哪一种；还没认是 null */
  var kind by mutableStateOf<RomLook.Kind?>(null)

  /** 认不出来的原因 */
  var bad by mutableStateOf<String?>(null)
  private var waiting by mutableStateOf(false)
  private var cancelled by mutableStateOf(false)

  /** 通用系统：交给引擎了；导入好的编号 */
  var began by mutableStateOf(false)
  var gsiId by mutableStateOf<String?>(null)

  /** 导好了要给哪台换系统；从别处来的是 null。正在做的时候又从另一台点进来，换成那一台 */
  var to by mutableStateOf<SwitchTo?>(null)

  /** 结果已经用掉了、不要了：下次进来从头选。现在不清，不然正退出去的那一页会变样 */
  private var used = false

  /** 从新建页选的：通用系统导好时人在新建页上，就替草稿选上 */
  private var forDraft = false

  /** 走到头的那一步在这一页上看到过没有；没看过的，系统页上提一句 */
  private var seen by mutableStateOf<ImportStep?>(null)

  /** 展开了哪几行 */
  val open = mutableStateMapOf<String, Boolean>()

  @Volatile private var turn = 0
  @Volatile private var stopping = false
  private var signal: CancellationSignal? = null
  private val ui = Handler(Looper.getMainLooper())

  fun clear() {
    turn++
    uris = listOf()
    tree = null
    name = ""
    size = -1
    looking = false
    kind = null
    bad = null
    waiting = false
    cancelled = false
    began = false
    gsiId = null
    to = null
    used = false
    forDraft = false
    seen = null
    open.clear()
    // 以前那个包的检查结果也不要了，不然会当成这次的
    val r = engine.rom
    if (!r.busy() && !engine.romImport.active) {
      r.report = null
      r.error = null
      r.errorText = null
      r.canCopy = false
      r.drop()
    }
  }

  /** 用掉了或者不要了 */
  fun drop() {
    used = true
  }

  /** 进这一页时调：上次用掉的从头来 */
  fun enter() {
    if (used) clear()
  }

  /** 正在做的这件事归这一页管（下载的系统自己导入的不算） */
  fun busy(): Boolean = looking || engine.rom.busy() || engine.romImport.active || engine.importingSys && !engine.gsi.active

  /** 是不是厂商的包。没有经过这里、直接开始查的也认 */
  val rom: Boolean
    get() = when (kind) {
      RomLook.Kind.ROM -> true
      null -> engine.rom.let { it.busy() || it.report != null || it.error != null }
      else -> false
    }

  val report: RomReport? get() = if (rom) engine.rom.report else null

  /** 取消以后停在这里，不算出错 */
  fun wasCancelled(): Boolean = cancelled || rom && engine.rom.error == CANCELLED || began && engine.sysError == CANCELLED

  fun step(): ImportStep {
    val e = engine
    return when {
      looking -> ImportStep.LOOK
      bad != null -> ImportStep.BAD
      waiting -> ImportStep.WAIT
      rom -> romStep()
      began && gsiId != null -> ImportStep.DONE
      e.importingSys && !e.gsi.active -> ImportStep.IMPORT
      !began || e.sysError == CANCELLED -> ImportStep.NONE
      e.sysError != null -> ImportStep.BAD
      else -> ImportStep.IMPORT  // 引擎已经导完，结果还没送到
    }
  }

  private fun romStep(): ImportStep {
    val s = engine.rom
    val m = engine.romImport
    val r = s.report
    return when {
      s.busy() -> ImportStep.CHECK
      r == null -> if (s.error == null || s.error == CANCELLED) ImportStep.NONE else if (s.canCopy) ImportStep.COPY else ImportStep.BAD
      m.active -> ImportStep.IMPORT
      m.doneId != null && m.doneFor === r -> ImportStep.DONE
      r.canImport() -> ImportStep.READY
      else -> ImportStep.BAD
    }
  }

  /** 导入好了的编号 */
  fun madeId(): String? = if (rom) engine.romImport.doneId else gsiId

  /** 这个系统在系统页里删了 */
  fun forget(id: String) {
    if (gsiId == id) clear()
  }

  fun saw(s: ImportStep) {
    seen = s
  }

  /** 有结果了，还没去看过（查完等着点的，看过也一直提着） */
  fun unseen(): ImportStep? = if (used) null else step().let { if (it == ImportStep.READY || (it == ImportStep.BAD || it == ImportStep.DONE || it == ImportStep.COPY) && seen != it) it else null }

  // ---- 认文件 ----

  fun start(u: Uri, switch: SwitchTo?) = start(listOf(u), null, switch)

  /** 几个文件是同一个包拆开的；from 是选的文件夹，它里面有什么在后台看 */
  fun start(l: List<Uri>, from: Uri?, switch: SwitchTo?) {
    clear()
    to = switch
    forDraft = Route.NewSystem in AppState.stack
    uris = l
    tree = from
    looking = true
    stopping = false
    val me = turn
    val c = CancellationSignal()
    signal = c
    val files = engine.rom.files
    val halted = { stopping || turn != me }
    Thread({
      var n = ""
      var s = -1L
      var got: RomLook? = null
      var err: String? = null
      var all = l
      try {
        if (from != null) {
          all = RomScan.ask({ files.list(from, c) }, halted)
        }
        val u = all[0]
        n = RomScan.ask({ files.name(u, c) }, halted)
        if (all.size > 1) n = Words.get(R.string.system_files, n, all.size)
        val known = n
        ui.post { if (turn == me) name = known }
        if (all.size == 1) {
          s = RomScan.ask({ files.size(u, c) }, halted)
          got = look(files, u, n, c, halted)
        } else {
          got = RomLook.rom()
        }
      } catch (e: GuestShell.Cancelled) {
      } catch (e: SecurityException) {
        err = "手机不让读这个文件了，请重新选一次"
      } catch (e: Throwable) {  // 也接 OutOfMemoryError：不然一直停在「正在认」
        err = FriendlyError.of(e)
      }
      ui.post {
        if (turn != me) return@post
        name = n
        size = s
        uris = all
        looking = false
        kind = got?.kind
        when {
          stopping || got == null && err == null -> {
            cancelled = true
            kind = null
          }
          err != null -> bad = err
          got!!.kind == RomLook.Kind.NOTHING -> bad = SystemImport.noSystem("zip", got.names).message
          else -> go()
        }
      }
    }, "import-look").start()
  }

  private fun look(files: RomScan.Files, u: Uri, name: String, c: CancellationSignal, halted: () -> Boolean): RomLook {
    val sys = RomLook.IsSystem { n, s -> SystemImport.looksLikeSystem(n, s) }
    var f: FileInputStream? = null
    try {
      f = RomScan.ask({ files.seek(u, c) }, halted)
    } catch (e: IOException) {  // 不能随机读的，从头读也许行
      if (halted()) throw e
    }
    f?.use {
      try {
        return RomLook.at(it.channel, name, sys)
      } catch (e: RomException) {  // 目录坏了、不能随机读：看前面几项
        if (halted()) throw GuestShell.Cancelled()
      }
    }
    var s: InputStream? = null
    try {
      s = RomScan.ask({ files.stream(u, c) }, halted)
    } catch (e: IOException) {
      if (halted()) throw e
    }
    // 打不开的也交给导入那一边，它会说原因
    return s?.use { i -> RomScan.ask({ RomLook.head(i, name, sys) }, halted) } ?: RomLook.system()
  }

  /** 通用系统现在不能开始的原因；null = 可以 */
  fun gsiWhy(): String? {
    val e = engine
    return when {
      e.importingSys -> Words.get(R.string.system_busy_import)
      e.gsi.active -> Words.get(R.string.system_busy_down, sysName(e.gsi.name()))
      e.gpuBusy || GpuProbe.busy() -> Words.get(R.string.system_busy_gpu)
      else -> null
    }
  }

  /** 认出来了就开始：厂商包先检查，通用系统直接导入。现在不行的停在那里，写着原因 */
  fun go() {
    val u = uris.firstOrNull() ?: return
    if (rom) {
      waiting = engine.rom.start(uris, tree) != null
      return
    }
    waiting = gsiWhy() != null
    if (waiting) return
    began = true
    val me = turn
    engine.importSystem(u) { id ->
      if (turn != me) return@importSystem
      gsiId = id
      // 在这一页上看着的：有按钮，点了才换。回去填表了的：直接选上，这次就算用掉了
      val pick = forDraft && AppState.top == Route.NewSystem
      if (pick) {
        pickFor(id)
        drop()
      }
      if (!onPage()) AppState.host.toast(Words.get(if (pick) R.string.system_done_picked else R.string.system_done_toast))
    }
    if (!engine.importingSys && engine.sysError == null) {  // 引擎没肯开始
      began = false
      waiting = true
    }
  }

  fun cancelLook() {
    stopping = true
    val c = signal
    Thread({  // 会问到提供文件的那个 App
      try {
        c?.cancel()
      } catch (e: RuntimeException) {  // 那个 App 出的错
      }
    }, "import-look-cancel").start()
  }

  private val CANCELLED: String = GuestShell.Cancelled().message!!
}

/** 导入页就在最上面 */
private fun onPage() = AppState.top == Route.Import

/** 新建那一页的草稿换成用它 */
private fun pickFor(id: String) {
  AppState.draft.cloneFrom = null
  AppState.draft.use(VmConfig.gsi(id), store)
}

/** 选文件来导入（一个包拆成几个文件的一起选）；folder = 选一个文件夹。正在导的，去看它。switch = 导好以后给哪台换系统，别处来的不用给 */
internal fun importFile(switch: SwitchTo?, folder: Boolean = false) {
  AppState.sheet = null
  // 正在做的是从别的手机点进来的：现在从这台来，导好了就问这台。只是来看看的不动它
  val look = {
    if (switch != null) Importing.to = switch
    toImport()
  }
  if (Importing.busy()) return look()
  val got = { l: List<Uri>, from: Uri? ->
    if (Importing.busy()) look() else {
      Importing.start(l, from, switch)
      toImport()
    }
  }
  if (folder) AppState.host.pickTree { got(listOf(it), it) } else AppState.host.pickMany(arrayOf("*/*")) { got(it, null) }
}

internal fun importFile() = importFile(null)

internal fun toImport() {
  if (!onPage()) AppState.go(Route.Import)
}

/** 「导入本机文件」；正在导入时是进度，点进去看 */
internal fun importLabel(): String {
  val e = engine
  if (!Importing.busy() && !e.importingSys) return Words.get(R.string.system_import_here)
  val r = e.rom
  if (r.busy()) return Words.get(if (r.phase == RomScan.Phase.UNPACK) R.string.system_st_unpack else R.string.system_st_scan) + if (r.phase == RomScan.Phase.CHECK || r.phase == RomScan.Phase.UNPACK) " ${r.percent}%" else ""
  if (!e.importingSys) return Words.get(R.string.system_st_look)
  return Words.get(R.string.system_st_import) + (importPct()?.let { " $it%" } ?: "")
}

/** 导入走了百分之几；不知道是 null */
internal fun importPct(): Int? = engine.let { if (it.sysAll > 0) (it.sysDone * 100 / it.sysAll).toInt().coerceIn(0, 100) else null }

// ---------------- 页面 ----------------

@Composable
fun ImportScreen() {
  AppState.tick
  remember { Importing.enter() }
  val step = Importing.step()
  val rep = Importing.report
  val state = rememberLazyListState()
  // 有结果了滚回最上面，不然刚才往下翻过的人看不到
  var last by rememberSaveable { mutableStateOf(step.name) }
  LaunchedEffect(step) {
    Importing.saw(step)
    if (last == step.name) return@LaunchedEffect
    last = step.name
    if (step == ImportStep.READY || step == ImportStep.DONE || step == ImportStep.BAD || step == ImportStep.COPY) state.scrollToItem(0)
  }
  val rom = Importing.rom
  val result = step == ImportStep.READY || step == ImportStep.DONE || step == ImportStep.BAD
  val lastText = if (step == ImportStep.NONE) rememberLastResult() else null
  SubPage(stringResource(if (result) R.string.system_result else R.string.system_import), listState = state, head = !result) {
    when (step) {
      ImportStep.NONE -> {
        item("none") { LiveTick { NonePart() } }
        if (lastText != null) item("last") { LastResult(lastText) }
        item("flash") { FlashWarn() }
      }
      ImportStep.READY -> {
        item("head") { ReadyHead(rep!!) }
        item("counts") { Counts(rep!!) }
        fates(rep!!, Importing.open)
        item("all") { AllRow(rep) }
        if (Importing.open[SHOW] == true) reportItems(rep, Importing.open)
        item("flash") { FlashWarn() }
        item("do") { LiveTick { ReadyBar() } }
      }
      ImportStep.DONE -> item("done") { LiveTick { DoneCard() } }
      ImportStep.BAD -> {
        item("head") { LiveTick { BadHead() } }
        if (rep != null) {
          item("counts") { Counts(rep) }
          fates(rep, Importing.open)
          item("all") { AllRow(rep) }
          if (Importing.open[SHOW] == true) reportItems(rep, Importing.open)
        }
        if (rom) item("flash") { FlashWarn() }
        item("do") { LiveTick { BadButtons() } }
      }
      else -> {
        item("file") { FileCard() }
        item("steps") { LiveTick { StepsCard(step) } }
        if (rom) item("flash") { FlashWarn() }
        item("do") { LiveTick { RunBar(step) } }
      }
    }
  }
}

/** open 里的键：「全部检查项」 */
internal const val SHOW = "show"

@Composable
private fun FlashWarn() = WarnCard(stringResource(R.string.system_no_flash), stringResource(R.string.system_no_flash_sub))

/** 切到后台会停：开着就不写 */
@Composable
private fun rememberStays(): Boolean = rememberOff(true, Unit) { store.prefs().getBoolean("fgService", true) }

/** 还没选 */
@Composable
private fun NonePart() {
  val e = engine
  val stay = rememberStays()
  GlassCard(gap = 14.dp) {
    CardHead(stringResource(R.string.system_import_kinds), stringResource(R.string.system_pick_sub), Tile(Ic.Document, TileColor.Purple))
    if (Importing.wasCancelled()) Txt(stringResource(R.string.system_cancelled_sub), Ty.Value, LocalPal.current.grey, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    MainButton(stringResource(R.string.system_pick), { importFile(Importing.to) }, Modifier.fillMaxWidth())
    GlassRow(stringResource(R.string.system_pick_dir), sub = stringResource(R.string.system_pick_dir_sub), onClick = { importFile(Importing.to, folder = true) })
    GlassRow(stringResource(R.string.system_get), sub = stringResource(R.string.system_get_sub), onClick = ::goDownload)
    val note = if (!stay) stringResource(R.string.system_no_stay) else if (e.running() || e.busy) stringResource(R.string.system_slow) else null
    if (note != null) Txt(note, Ty.Sub, LocalPal.current.grey)
  }
}

/** 去清单页；本来就是从那里来的就回去 */
private fun goDownload() = AppState.goBackTo(Route.DownloadSystem)

@Composable
private fun FileCard() {
  val n = Importing.name.ifEmpty { engine.rom.name }.ifEmpty { stringResource(R.string.system_opening) }
  GlassCard { CardHead(n, if (Importing.size > 0) VmStore.sizeText(Importing.size) else null, Tile(Ic.Document, TileColor.Purple)) }
}

// ---------------- 走到第几步 ----------------

/** 「ColorOS 16 · PLR110 · Android 16」 */
internal fun whoText(r: RomReport): String = listOf(r.system, r.model, androidName(r.android)).filter { it.isNotEmpty() }.joinToString(" · ")

@Composable
private fun StepsCard(step: ImportStep) {
  val p = LocalPal.current
  val e = engine
  val s = e.rom
  val rom = Importing.rom
  val copying = step == ImportStep.CHECK && s.phase == RomScan.Phase.COPY
  val unpacking = step == ImportStep.CHECK && s.phase == RomScan.Phase.UNPACK
  val pct = when (step) {
    ImportStep.CHECK -> if (s.phase == RomScan.Phase.CHECK || unpacking) s.percent else if (copying && s.all > 0) (s.done * 100 / s.all).toInt().coerceIn(0, 100) else null
    ImportStep.IMPORT -> importPct()
    else -> null
  }
  val halt = s.stopping || e.romImport.stopping
  val run = step == ImportStep.LOOK || step == ImportStep.CHECK || step == ImportStep.IMPORT
  val say = stringResource(
    when {
      halt -> R.string.system_stopping
      step == ImportStep.LOOK -> R.string.system_st_look
      copying -> R.string.system_st_copy
      unpacking -> R.string.system_st_unpack
      step == ImportStep.CHECK -> R.string.system_st_scan
      else -> R.string.system_st_import
    },
  )
  GlassCard {
    if (run) Box(Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 26.dp), contentAlignment = Alignment.Center) {
      Ring(if (halt) null else pct?.let { it / 100f }, desc = say) {
        Column(Modifier.padding(horizontal = 22.dp), horizontalAlignment = Alignment.CenterHorizontally) {
          if (pct != null && !halt) SmallScale { MonoUnit(pct.toString(), "%", 40, 20) }
          SmallScale { Txt(say, Ty.Value, p.grey, align = TextAlign.Center) }
        }
      }
    }
    val r = Importing.report
    val kind = if (step == ImportStep.LOOK) null else stringResource(if (rom) R.string.system_kind_rom else R.string.system_kind_gsi)
    StepLine(1, stringResource(R.string.system_step_look), kind, step != ImportStep.LOOK, step == ImportStep.LOOK, if (r != null) whoText(r).ifEmpty { null } else null)
    if (rom) StepLine(
      2, stringResource(R.string.system_step_check),
      if (step == ImportStep.IMPORT) null else if (step == ImportStep.CHECK && s.phase == RomScan.Phase.CHECK) checkStep(s.what) else if (copying) haveText(s.done, s.all) else null,
      step == ImportStep.IMPORT, step == ImportStep.CHECK,
    )
    if (step != ImportStep.LOOK) StepLine(
      if (rom) 3 else 2, stringResource(R.string.system_step_import), if (rom && step != ImportStep.IMPORT) stringResource(R.string.system_step_ask) else null, false, step == ImportStep.IMPORT, last = true,
    )
  }
}

/** 一步：圆点、下面连着的线、名字、右边的字、说明 */
@Composable
private fun StepLine(n: Int, title: String, right: String?, done: Boolean, now: Boolean, sub: String? = null, last: Boolean = false) {
  val p = LocalPal.current
  Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
    Column(Modifier.fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally) {
      StepDot(done, now, n)
      if (!last) Box(Modifier.padding(vertical = 4.dp).width(2.dp).weight(1f).background(if (done) p.accent else p.track))
    }
    Column(Modifier.weight(1f).padding(bottom = if (last) 0.dp else 16.dp)) {
      Row(Modifier.fillMaxWidth().heightIn(min = 28.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Txt(title, Ty.Row, if (done || now) p.ink else p.grey, Modifier.weight(1f, fill = false))
        if (right != null) Txt(right, Ty.Value, if (now) p.accentText else p.grey, Modifier.weight(1f, fill = false).padding(start = 8.dp), align = TextAlign.End)
      }
      if (sub != null) Txt(sub, Ty.Sub, p.grey)
    }
  }
}

/** 正在做的时候下面的按钮和要说的一句 */
@Composable
private fun RunBar(step: ImportStep) {
  val e = engine
  val w = Modifier.fillMaxWidth()
  val stay = rememberStays()
  val stopping = stringResource(R.string.system_stopping)
  val cancel = stringResource(R.string.base_cancel)
  Column(Modifier.padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
    when (step) {
      ImportStep.LOOK -> GlassButton(cancel, { Importing.cancelLook() }, w)
      ImportStep.WAIT -> {
        val rom = Importing.rom
        val why = if (rom) rememberOff<String?>(null, AppState.tick) { e.rom.cannotStart()?.let { sayWhy(it) } } else Importing.gsiWhy()
        if (why != null) WarnCard(stringResource(if (rom) R.string.system_cannot_check else R.string.system_cannot_import), why)
        MainButton(stringResource(if (rom) R.string.system_start_check else R.string.system_start_import), { Importing.go() }, w, enabled = why == null)
        GlassButton(stringResource(R.string.system_not_now), { AppState.back() }, w)
        return@Column
      }
      ImportStep.COPY -> {
        val s = e.rom
        val why = rememberOff<String?>(null, AppState.tick) { s.cannotStart()?.let { sayWhy(it) } }
        WarnCard(stringResource(R.string.system_copy_first), stringResource(R.string.system_copy_first_sub))
        MainButton(stringResource(R.string.system_change_file), { importFile(Importing.to) }, w)
        GlassButton(stringResource(R.string.system_copy_check), { s.copyFirst()?.let { AppState.host.toast(sayWhy(it)) } }, w, enabled = why == null)
        NoteText(why ?: stringResource(R.string.system_copy_note), center = true)
        s.errorText?.let { t -> TextButton(stringResource(R.string.system_copy_why), { AppState.host.copy(t) }, Modifier.align(Alignment.CenterHorizontally)) }
        return@Column
      }
      ImportStep.CHECK -> GlassButton(cancel, { e.rom.cancel() }, w, busy = if (e.rom.stopping) stopping else null)
      else -> GlassButton(cancel, ::cancelImport, w, enabled = e.importingSys, busy = if (e.romImport.stopping) stopping else null)
    }
    NoteText(
      stringResource(
        if (!stay) R.string.system_no_stay else if (step == ImportStep.IMPORT) R.string.system_bg_no_boot
        else if (e.running() || e.busy) R.string.system_slow else R.string.system_bg,
      ), center = true,
    )
  }
}

private fun cancelImport() {
  AppState.dialog = DialogSpec(Words.get(R.string.system_stop_ask), Words.get(R.string.system_stop_sub), Words.get(R.string.system_stop_yes), danger = true, cancel = Words.get(R.string.system_stop_no), onConfirm = {
    if (engine.romImport.active) engine.romImport.cancel() else if (engine.importingSys && !engine.gsi.active) engine.cancelImport()
  })
}

// ---------------- 查完了，能导入 ----------------

@Composable
private fun ReadyHead(r: RomReport) {
  val t = r.because()
  // 有处理不了的先说；开到过桌面的才说开到过
  val known = stringResource(
    when {
      r.of(RomReport.Fate.NO).isNotEmpty() -> R.string.system_known_bad
      "这个机型的 " in t -> R.string.system_known_yes
      "这个机型只有" in t -> R.string.system_known_other
      else -> R.string.system_known_no
    },
  )
  Hero(stringResource(R.string.system_can_import), listOf(whoText(r), known).filter { it.isNotEmpty() }.joinToString("\n"), { BigDot(Ic.Check, true) })
}

/** 查完等人点：开着虚拟机时先关机；别的原因写在按钮下面 */
@Composable
private fun ReadyBar() {
  val w = Modifier.fillMaxWidth()
  val e = engine
  val r = e.rom.report ?: return
  val m = e.romImport
  val on = e.active()
  val err = if (m.doneFor === r) m.error else null
  val s = r.slot()
  val lean = m.lean(r)
  val why = rememberOff<String?>(null, AppState.tick) { m.cannotStart(r)?.let { sayWhy(it) } }
  val toFree = rememberOff(0L, AppState.tick) { if (s.missed() > 0) m.toFree(r) else 0L }
  Column(Modifier.padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
    if (s.spareBytes() > 0) GlassGroup {
      SwitchRow(stringResource(R.string.system_parts_all), !lean, { m.lean(r, !it) }, sub = stringResource(if (lean) R.string.system_parts_boot else R.string.system_parts_all_sub, VmStore.sizeText(s.spareBytes())))
    }
    if (s.missed() > 0) NoteText(if (toFree > 0) stringResource(R.string.system_parts_short, VmStore.sizeText(toFree)) else stringResource(R.string.system_parts_again), center = true)
    if (err != null) NoteText(sayWhy(err), Modifier.semantics { liveRegion = LiveRegionMode.Polite }, center = true)
    if (on != null) {
      MainButton(stringResource(R.string.system_shut, on.name), { stopVm(on) }, w, busy = if (e.shuttingDown) stringResource(R.string.phone_stopping) else null)
      NoteText(stringResource(R.string.system_off_first), center = true)
    } else {
      MainButton(
        if (err != null) stringResource(R.string.system_retry) else stringResource(R.string.system_import_size, VmStore.sizeText(s.bytes() + if (lean) 0L else s.spareBytes())), { m.start(r)?.let { AppState.host.toast(sayWhy(it)) } }, w, enabled = why == null,
      )
      if (why != null) NoteText(why, center = true)
    }
    GlassButton(stringResource(R.string.system_change_file), { importFile(Importing.to) }, w)
  }
}

// ---------------- 导入好了 ----------------

@Composable
private fun DoneCard() {
  val id = Importing.madeId() ?: return
  val lost = rememberOff(emptyList<String>(), id) { store.gsis().firstOrNull { it.id() == id }?.rom()?.lostParts()?.keys?.toList().orEmpty() }
  val f = rememberOff<Triple<String, String, Boolean>?>(null, id) {
    store.gsis().firstOrNull { it.id() == id }?.let { Triple(it.title(), VmStore.sizeText(VmStore.usedBytes(it.dir)), !store.image.ready() && store.needsStock(VmConfig.gsi(id))) }
  }
  val w = Modifier.fillMaxWidth()
  val to = back()
  Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
    Box(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) { Hero(stringResource(R.string.system_done), if (f == null) null else stringResource(R.string.base_dot, sysName(f.first), f.second), { BigDot(Ic.Check, true) }) }
    if (f?.third == true) NoteText(stringResource(R.string.system_needs_stock, VmStore.sizeText(AndroidImage.ZIP_SIZE)), center = true)
    MainButton(
      stringResource(when (to) { Back.NEW -> R.string.system_use_new; Back.SWITCH -> R.string.system_use_switch; Back.BACKUP -> R.string.system_use_backup; Back.NONE -> R.string.system_new }), { useIt(id) }, w,
    )
    if (to != Back.BACKUP) GlassButton(stringResource(R.string.system_later), {
      Importing.drop()
      AppState.back()
    }, w)
    if (lost.isNotEmpty()) NoteText(stringResource(R.string.system_parts_lost_x, lost.joinToString(", ")), center = true)
    if (Importing.rom) NoteText(stringResource(R.string.system_rom_note), center = true)
  }
}

/** 从哪来的，导好以后回哪去 */
private enum class Back { NEW, SWITCH, BACKUP, NONE }

/** 退回去就是要换系统的那一台，才给「换成这个系统」 */
private fun back(): Back = AppState.stack.let {
  val vm = Importing.to?.vm
  if (Route.ImportBackup in it) Back.BACKUP else if (Route.NewSystem in it) Back.NEW else if (vm != null && it.any { r -> r is VmRoute && r.id == vm }) Back.SWITCH else Back.NONE
}

private fun useIt(id: String) {
  val to = back()
  val switch = Importing.to
  Importing.drop()
  when (to) {
    Back.NEW -> newVmWith(id)
    Back.BACKUP -> AppState.back()
    Back.SWITCH -> {
      AppState.back()
      switch?.done?.invoke(id)
    }
    Back.NONE -> {  // 导入这一页不留在下面：从新建退回来不该再看到它
      AppState.back()
      newVmWith(id)
    }
  }
}

// ---------------- 不能导入 ----------------

/** 原因的原话（中文）：复制给我们看的用它，页面上写 [sayWhy] */
private fun badWhy(): String = Importing.bad ?: if (!Importing.rom) engine.sysError.orEmpty() else Importing.report.let { if (it != null) it.slot()?.why ?: it.because() else engine.rom.error.orEmpty() }

@Composable
private fun BadHead() {
  val r = Importing.report
  val s = engine.rom
  val rom = Importing.rom
  // 自己这边出的错不能说成「包不行」
  val ours = if (Importing.bad != null) false else if (!rom) true else r == null && (s.errorText == null || s.errorText!!.contains("打开或者复制文件时出错"))
  val name = Importing.name.ifEmpty { s.name }
  val lines = listOfNotNull(sayWhy(badWhy()), name.ifEmpty { null })
  Box(Modifier.semantics { liveRegion = LiveRegionMode.Assertive }) {
    Hero(stringResource(if (!ours) R.string.system_bad else if (rom) R.string.system_bad_check else R.string.system_bad_import), lines.joinToString("\n"), { BigDot(Ic.Close, false) })
  }
}

@Composable
private fun BadButtons() {
  val w = Modifier.fillMaxWidth()
  val s = engine.rom
  val r = Importing.report
  Column(Modifier.padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
    MainButton(stringResource(R.string.system_change_file), { importFile(Importing.to) }, w)
    GlassButton(stringResource(R.string.system_get), ::goDownload, w)
    val copy = if (r != null) s.copyRefusal(r) else if (Importing.rom) s.errorText
    else "==没导入成==\n${if (Importing.kind == RomLook.Kind.NOTHING) "zip 里没有要的文件" else badWhy()}\nApp 版本 ${engine.version()}\n"
    if (copy != null) GlassButton(stringResource(R.string.system_copy_why), { AppState.host.copy(copy) }, w)
    if (r != null) NoteText(stringResource(R.string.system_copy_why_note), center = true)
  }
}
