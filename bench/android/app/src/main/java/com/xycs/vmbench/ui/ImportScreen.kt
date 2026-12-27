package com.xycs.vmbench

import android.net.Uri
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.xycs.vmbench.rom.RomException
import com.xycs.vmbench.rom.RomLook
import com.xycs.vmbench.rom.RomReport
import com.xycs.vmbench.rom.RomReport.Fate
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream

// 导入系统：通用系统和厂商刷机包都从一个地方选，App 自己认。认文件 → 检查（只有厂商包，RomScan）→ 导入 → 用它新建。
// 能不能导入只看 RomSlot.why（RomReport.canImport），查完停下来由人点；通用系统认出来就直接导入。
// 检查报告那几块（三栏、细节、提醒）在 RomCheckScreen.kt。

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
  private var uri: Uri? = null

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
    uri = null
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

  fun start(u: Uri, switch: SwitchTo?) {
    clear()
    to = switch
    forDraft = Route.NewSystem in AppState.stack
    uri = u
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
      try {
        n = RomScan.ask({ files.name(u, c) }, halted)
        val known = n
        ui.post { if (turn == me) name = known }
        s = RomScan.ask({ files.size(u, c) }, halted)
        got = look(files, u, n, c, halted)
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
      e.importingSys -> "正在导入系统，一次只能导一个，等它做完。"
      e.gsi.active -> "正在下载「${e.gsi.name()}」，等它做完或者先暂停它。"
      e.gpuBusy || GpuProbe.busy() -> "GPU 探路在跑，等它做完再导入。"
      else -> null
    }
  }

  /** 认出来了就开始：厂商包先检查，通用系统直接导入。现在不行的停在那里，写着原因 */
  fun go() {
    val u = uri ?: return
    if (rom) {
      waiting = engine.rom.start(u) != null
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
      if (!onPage()) AppState.host.toast(if (pick) "系统导入好了，已经选上" else "系统导入好了")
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

/** 选一个文件来导入；正在导的，去看它。switch = 导好以后给哪台换系统，别处来的不用给 */
internal fun importFile(switch: SwitchTo?) {
  AppState.sheet = null
  // 正在做的是从别的手机点进来的：现在从这台来，导好了就问这台。只是来看看的不动它
  val look = {
    if (switch != null) Importing.to = switch
    toImport()
  }
  if (Importing.busy()) return look()
  AppState.host.pick(arrayOf("*/*")) { uri ->
    if (Importing.busy()) return@pick look()
    Importing.start(uri, switch)
    toImport()
  }
}

internal fun importFile() = importFile(null)

internal fun toImport() {
  if (!onPage()) AppState.go(Route.Import)
}

/** 「导入手机上的文件」；正在导入时是进度，点进去看 */
internal fun importLabel(): String {
  val e = engine
  if (!Importing.busy() && !e.importingSys) return "导入手机上的文件"
  val r = e.rom
  if (r.busy()) return if (r.phase == RomScan.Phase.CHECK) "正在检查刷机包 ${r.percent}%" else "正在检查刷机包…"
  if (!e.importingSys) return "正在认文件…"
  return "正在导入系统" + (importPct()?.let { " $it%" } ?: "…")
}

/** 导入走了百分之几；不知道是 null */
internal fun importPct(): Int? = engine.let { if (it.sysAll > 0) (it.sysDone * 100 / it.sysAll).toInt().coerceIn(0, 100) else null }

internal const val IMPORT_ABOUT = "通用系统（GSI）和厂商刷机包都从这里选，App 自己认。厂商包现在只认一加、OPPO、realme 的 OTA 完整包。只读文件，不改它。"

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
  AppPage(header = { BackHeader("导入系统", badge = "Beta") }, listState = state, bottomBar = { LiveTick { ImportBar() } }) {
    if (step == ImportStep.NONE) {
      item("none") { LiveTick { NonePart() } }
      item("last") { LastResult() }
      item("notice") { Column { SectionLabel("导入厂商的刷机包之前"); Notices(top = 4.dp) } }
      item("means") { Meanings() }
      return@AppPage
    }
    item("file") { FileLine() }
    if (step == ImportStep.BAD) {
      item("bad") { LiveTick { BadCard() } }
      item("bad-do") { BadButtons() }
    } else {
      item("know") { LiveTick { KnowCard(step) } }
      if (step == ImportStep.COPY) item("copy") { LiveTick { CopyCard() } }
      // 要人点的时候，提醒排在按钮和步骤前面，不用往下翻
      if (step == ImportStep.READY) item("notice") { Notices() }
      item("steps") { LiveTick { Steps(step) } }
      if (step == ImportStep.DONE) item("done") { LiveTick { DoneCard() } }
    }
    if (rep != null) {
      item("checked") { CheckedRow(rep, step) }
      if (Importing.open[SHOW] == true && Importing.open[MORE] == true) reportItems(rep, Importing.open)
    } else if (step == ImportStep.BAD) item("checked") { LookedRow() }
    if (rom && step != ImportStep.READY) item("notice") { Notices() }
  }
}

/** open 里的键：「查了什么」、它里面的「看细节」 */
internal const val SHOW = "show"
internal const val MORE = "more"

/** 还没选：说清楚能选什么，按钮就在下面 */
@Composable
private fun NonePart() {
  val p = LocalPal.current
  Column {
    if (Importing.wasCancelled()) Callout(
      "已取消，没做完的部分删掉了。你的文件没有动过。", Tone.Neutral, Ic.Info, CalloutStyle.Box,
      modifier = Modifier.padding(top = 4.dp, bottom = 12.dp).semantics { liveRegion = LiveRegionMode.Polite },
    )
    AppCard(Modifier.padding(top = 4.dp)) {
      Txt("选一个文件", Ty.Section, modifier = Modifier.semantics { heading() })
      Txt(IMPORT_ABOUT, Ty.Body, p.grey, Modifier.padding(top = 4.dp))
      Txt("通用系统选 system.img，压缩包（.zip / .7z / .tar / .gz / .xz / .lz4 / .bz2）也行。文件要你自己准备。", Ty.Body, p.grey, Modifier.padding(top = 8.dp))
      PillButton("选一个文件", { importFile(Importing.to) }, Modifier.fillMaxWidth().padding(top = 14.dp), icon = Ic.Document)
      val e = engine
      val stay = rememberOff(true, Unit) { store.prefs().getBoolean("fgService", true) }
      val note = (if (e.running() || e.busy) "虚拟机开着也能选、能查，两边都会慢一点。" else "") + if (stay) "" else "「留在后台」关着，做的时候别切到别的 App，不然可能会停。"
      if (note.isNotEmpty()) Txt(note, Ty.Small, p.grey, Modifier.padding(top = 10.dp))
    }
    LinkButton("手机上没有文件，去下载一个", ::goDownload, arrow = true, modifier = Modifier.padding(horizontal = Dim.Edge).padding(top = 4.dp), pad = 0.dp)
  }
}

/** 去清单页；本来就是从那里来的就回去 */
private fun goDownload() = AppState.goBackTo(Route.DownloadSystem)

@Composable
private fun FileLine() {
  val n = Importing.name.ifEmpty { engine.rom.name }
  val t = n + if (Importing.size > 0) " · " + VmStore.sizeText(Importing.size) else ""
  Txt(t.ifEmpty { "正在打开文件" }, Ty.Small, LocalPal.current.grey, Modifier.padding(horizontal = Dim.Edge).padding(bottom = 12.dp))
}

// ---------------- 认出来是什么、走到第几步 ----------------

@Composable
private fun KnowCard(step: ImportStep) {
  val r = Importing.report
  val rom = Importing.rom
  if (step == ImportStep.LOOK) {
    Know(Ic.Document, "正在认是哪种文件", "只看开头和目录，不改它。文件在网盘里的话，手机可能要先把它下载完。")
    return
  }
  val who = if (r == null) "" else listOf(r.system, r.model, r.android).filter { it.isNotEmpty() }.joinToString(" · ")
  if (step == ImportStep.READY) Know(Ic.Phone, r!!.verdict(), r.because(), who)
  else if (rom) Know(
    Ic.Phone, "认出来了：厂商刷机包",
    if (r != null) who + "，解开后占 " + VmStore.sizeText(r.slot().bytes()) else if (step == ImportStep.COPY) "它不能直接查" else "先查一遍，查完由你决定导不导",
  )
  else Know(Ic.Layers, "认出来了：通用系统（GSI）", (if (step == ImportStep.WAIT) "" else "直接导入。") + "只换系统本身，底层文件和内核用原版的，所以不是每个都开得了机。装好的系统都留着。")
}

@Composable
private fun Know(icon: ImageVector, title: String, text: String, more: String = "") {
  val p = LocalPal.current
  AppCard {
    Row {
      AppIcon(icon, null, p.ink, Dim.IconRow, Modifier.height(lineHeight(Ty.Note)))
      Spacer(Modifier.width(12.dp))
      Column(Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }) {
        Txt(title, Ty.Note)
        Txt(text, Ty.Body, p.grey)
        if (more.isNotEmpty()) Txt(more, Ty.Small, p.grey, Modifier.padding(top = 4.dp))
      }
    }
  }
}

@Composable
private fun Steps(step: ImportStep) {
  val p = LocalPal.current
  val e = engine
  val s = e.rom
  val rom = Importing.rom
  val copying = s.phase == RomScan.Phase.COPY
  val pct = when (step) {
    ImportStep.CHECK -> if (s.phase == RomScan.Phase.CHECK) s.percent else if (copying && s.all > 0) (s.done * 100 / s.all).toInt().coerceIn(0, 100) else null
    ImportStep.IMPORT -> importPct()
    else -> null
  }
  val halt = s.stopping || e.romImport.stopping
  val at = when (step) {
    ImportStep.LOOK -> 0
    ImportStep.CHECK, ImportStep.COPY -> 1
    ImportStep.WAIT -> 1
    ImportStep.DONE -> 9
    else -> if (rom) 2 else 1
  }
  val names = if (rom) listOf("认文件", "检查缺不缺东西", "导入") else if (step == ImportStep.LOOK) listOf("认文件") else listOf("认文件", "导入")
  Column {
    Column(Modifier.padding(horizontal = Dim.Edge).padding(top = 16.dp)) {
      names.forEachIndexed { i, n ->
        StepItem(
          if (i < at) StepState.Done else if (i == at) StepState.Current else StepState.Pending, i + 1, n,
          trailing = if (i != at) null else when (step) {
            ImportStep.READY -> "等你点"
            ImportStep.WAIT, ImportStep.COPY -> "等一下"
            else -> if (halt) "正在停下…" else if (pct != null) "$pct%" else null
          },
          detail = if (i != at || halt) null else when (step) {
            ImportStep.CHECK -> if (copying) "先复制到手机里" else if (s.phase == RomScan.Phase.OPEN) "正在打开文件" else "正在" + s.what.ifEmpty { "认格式" }
            ImportStep.IMPORT -> if (e.importingSys) e.sysWhat else "正在收尾"
            else -> null
          },
          last = i == names.lastIndex,
        )
      }
    }
    if (step != ImportStep.LOOK && step != ImportStep.CHECK && step != ImportStep.IMPORT) return@Column
    ProgressBar(if (pct == null || halt) null else pct / 100f, desc = if (step == ImportStep.CHECK) "检查进度" else "导入进度", modifier = Modifier.padding(horizontal = Dim.Edge).padding(top = 16.dp))
    if (step == ImportStep.LOOK) return@Column
    val on = e.running() || e.busy
    val stay = store.prefs().getBoolean("fgService", true)
    Txt(
      when {
        s.phase == RomScan.Phase.OPEN && step == ImportStep.CHECK -> "文件在网盘里的话，手机可能要先把它下载完。"
        copying -> haveText(s.done, s.all).replace("已下", "已复制") + "。查完就删。"
        step == ImportStep.CHECK -> "要几分钟，可以去别的页面。" + if (on) "虚拟机照常能用，会慢一点；手机内存快不够时会自己停下。" else ""
        else -> "可以去别的页面，会接着做。原文件不会被改动。" + (if (rom) "解开以后还会和包里写的校验核对一遍。" else "") + "导入时开不了机。"
      } + if (stay) "" else "「留在后台」关着，别切到别的 App，不然可能会停。",
      Ty.Body, p.grey, Modifier.padding(horizontal = Dim.Edge).padding(top = 12.dp),
    )
  }
}

/** 网盘里的：先存一份临时的才能查 */
@Composable
private fun CopyCard() {
  val p = LocalPal.current
  val s = engine.rom
  val why = rememberOff<String?>(null, AppState.tick) { s.cannotStart() }
  AppCard(Modifier.padding(top = 12.dp)) {
    Txt("先复制到手机里再查", Ty.Section)
    s.error?.let { Txt(it.trimEnd('。') + "。", Ty.Body, p.grey, Modifier.padding(top = 4.dp)) }
    Txt(
      "App 会先存一份临时的，要的空间和这个文件一样大，查完就删。文件在网盘里的话会用流量。这样只能查，要导入还得先把它下载到手机里。",
      Ty.Body, p.grey, Modifier.padding(top = 4.dp),
    )
    PillButton("复制并检查", { s.copyFirst()?.let { AppState.alert("现在不能查", it) } }, Modifier.fillMaxWidth().padding(top = 16.dp), PillKind.Secondary, enabled = why == null)
    if (why != null) Txt("$why。", Ty.Small, p.grey, Modifier.padding(top = 10.dp))
    s.errorText?.let { t -> LinkButton("复制原因", { AppState.host.copy(t) }, icon = Ic.Copy, modifier = Modifier.padding(top = 4.dp), pad = 0.dp) }
  }
}

// ---------------- 导入好了 ----------------

@Composable
private fun DoneCard() {
  val p = LocalPal.current
  val id = Importing.madeId() ?: return
  val f = rememberOff<Triple<String, String, Boolean>?>(null, id) {
    store.gsis().firstOrNull { it.id() == id }?.let { Triple(it.title(), VmStore.sizeText(VmStore.usedBytes(it.dir)), !store.image.ready() && store.needsStock(VmConfig.gsi(id))) }
  }
  AppCard(Modifier.padding(top = 20.dp)) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      Txt("导入好了", Ty.Section, modifier = Modifier.weight(1f))
      AppIcon(Ic.Check, null, p.green, Dim.IconRow)
    }
    Column(Modifier.padding(top = 4.dp).semantics { liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(8.dp)) {
      if (f != null) Txt("「${f.first}」已经装好，占 ${f.second}。" + if (f.third) "开机还要 Android 14 原版的底层文件，新建时会一起下载。" else "", Ty.Body, p.grey)
      if (Importing.rom) Txt(
        "用它单独建一台来试，默认不上网、不装 Root，内存最好给 4.5 GB 以上，内存 8 GB 的手机给不了这么多，会比较卡。第一次开机前会问你一次，要不要让 App 自己开机试几次，大约 15 分钟。" +
          "不让它试的话，等 10 分钟还到不了桌面就关机，把日志发给开发者。",
        Ty.Body, p.grey,
      )
    }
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

@Composable
private fun BadCard() {
  val p = LocalPal.current
  val e = engine
  val r = Importing.report
  val s = e.rom
  val rom = Importing.rom
  // 自己这边出的错不能说成「包不行」
  val ours = if (Importing.bad != null) false else if (!rom) true else r == null && (s.errorText == null || s.errorText!!.contains("打开或者复制文件时出错"))
  val why = Importing.bad ?: if (!rom) e.sysError.orEmpty() else r?.because() ?: s.error.orEmpty()
  AppCard(borderColor = p.red) {
    Column(Modifier.semantics { liveRegion = LiveRegionMode.Assertive }) {
      AppIcon(Ic.Warn, null, p.red, 32.dp)
      Txt(if (!ours) (if (rom) "这个包不能导入" else "这个文件不能导入") else if (rom) "没查成" else "没导入成功", Ty.HomeName, p.red, Modifier.padding(top = 8.dp).semantics { heading() })
      Txt(why.trimEnd('。') + "。", Ty.Section, modifier = Modifier.padding(top = 8.dp))
      if (r != null && !r.format.startsWith("OTA")) Txt("同一个版本通常另有一份 OTA 完整包，文件名里常写着 ota 或 full，换那一份再试。", Ty.Body, p.grey, Modifier.padding(top = 8.dp))
      Txt("你的文件没有动过。", Ty.Body, p.grey, Modifier.padding(top = 8.dp))
    }
    val copy = if (r != null) s.copyRefusal(r) else if (rom) s.errorText else "==没导入成==\n${if (Importing.kind == RomLook.Kind.NOTHING) "zip 里没有要的文件" else why}\nApp 版本 ${e.version()}\n"
    if (copy != null) PillButton("复制原因", { AppState.host.copy(copy) }, Modifier.padding(top = 16.dp), PillKind.Outline, Ic.Copy)
    if (r != null) Txt("复制下来的有这个原因和包里的整张挂载表，只有路径和选项，没有你的信息。", Ty.Small, p.grey, Modifier.padding(top = 10.dp))
  }
}

@Composable
private fun BadButtons() = Column(Modifier.padding(horizontal = Dim.Edge).padding(top = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
  PillButton("换一个文件", { importFile(Importing.to) }, Modifier.fillMaxWidth())
  PillButton("去下载系统", ::goDownload, Modifier.fillMaxWidth(), PillKind.Secondary)
}

// ---------------- 查了什么 ----------------

/** 没有报告的：只说认出来是什么、做过什么 */
@Composable
private fun LookedRow() {
  val on = Importing.open[SHOW] == true
  Column(Modifier.padding(top = 8.dp)) {
    ListGroup {
      ListRow(
        "查了什么", "认出来是：" + if (Importing.rom) "厂商刷机包" else if (Importing.kind == RomLook.Kind.SYSTEM) "通用系统或者压缩包" else "认不出来的文件", divider = false,
        onClick = { Importing.open[SHOW] = !on }, trailing = { Fold(on) },
      )
    }
    Reveal(on) { Txt("只读了这个文件，没有改它，也没有联网。", Ty.Body, LocalPal.current.grey, Modifier.padding(horizontal = Dim.Edge).padding(bottom = 8.dp)) }
  }
}

@Composable
private fun Fold(on: Boolean) = AppIcon(if (on) Ic.Up else Ic.Down, if (on) "收起" else "展开", LocalPal.current.grey, 20.dp)

@Composable
private fun CheckedRow(r: RomReport, step: ImportStep) {
  val open = Importing.open
  val on = open[SHOW] == true
  val no = r.of(Fate.NO).size
  val sub = listOf(r.of(Fate.SELF).size to "App 会自己处理", r.of(Fate.BOOT).size to "开机才知道", no to "处理不了").filter { it.first > 0 }.joinToString("，") { "${it.first} 处" + (if (it.second[0] < '\u0080') " " else "") + it.second }
  Column(Modifier.padding(top = 12.dp)) {
    ListGroup {
      ListRow(
        if (step == ImportStep.BAD) "查了什么" else if (no == 0) "查完了，没有补不了的" else "查完了，有 $no 处补不了", sub.ifEmpty { "没有要说的" }, divider = false,
        onClick = { open[SHOW] = !on }, trailing = { Fold(on) },
      )
    }
    Reveal(on) {
      Column {
        for (f in listOf(Fate.NO, Fate.SELF, Fate.BOOT)) if (r.of(f).isNotEmpty()) FateRows(f, r.of(f), open)
        val all = open[MORE] == true
        PillButton(if (all) "收起细节" else "看细节", { open[MORE] = !all }, Modifier.fillMaxWidth().padding(horizontal = Dim.Edge).padding(top = 16.dp, bottom = 12.dp), PillKind.Secondary)
      }
    }
    PillButton("复制检查报告", { AppState.host.copy(engine.rom.copyText(r)) }, Modifier.padding(horizontal = Dim.Edge).padding(top = 4.dp), PillKind.Outline, Ic.Copy)
  }
}

// ---------------- 底下的按钮 ----------------

@Composable
private fun ImportBar() {
  val step = Importing.step()
  if (step == ImportStep.NONE || step == ImportStep.BAD) return
  val p = LocalPal.current
  val e = engine
  val w = Modifier.fillMaxWidth()
  Column(w.padding(horizontal = Dim.Edge).padding(top = 10.dp, bottom = Dim.Bottom), verticalArrangement = Arrangement.spacedBy(12.dp)) {
    when (step) {
      ImportStep.LOOK -> PillButton("取消", { Importing.cancelLook() }, w, PillKind.Quit, height = Dim.ButtonBig)
      ImportStep.WAIT -> {
        val rom = Importing.rom
        val why = if (rom) rememberOff<String?>(null, AppState.tick) { e.rom.cannotStart()?.let { it.trimEnd('。') + "。" } } else Importing.gsiWhy()
        if (why != null) Txt(why, Ty.Body)
        PillButton(if (rom) "开始检查" else "开始导入", { Importing.go() }, w, enabled = why == null)
        PillButton("先不导入", { AppState.back() }, w, PillKind.Secondary)
      }
      ImportStep.COPY -> PillButton("换一个文件", { importFile(Importing.to) }, w)
      ImportStep.CHECK -> PillButton("取消", { e.rom.cancel() }, w, PillKind.Quit, height = Dim.ButtonBig, busy = if (e.rom.stopping) "正在停下…" else null)
      ImportStep.READY -> ReadyBar(w)
      ImportStep.IMPORT -> PillButton("取消", ::cancelImport, w, PillKind.Quit, height = Dim.ButtonBig, enabled = e.importingSys, busy = if (e.romImport.stopping) "正在停下…" else null)
      ImportStep.DONE -> {
        val id = Importing.madeId() ?: return@Column
        val to = back()
        PillButton(when (to) { Back.NEW -> "用它，回去接着建"; Back.SWITCH -> "换成这个系统"; Back.BACKUP -> "回去选备份"; Back.NONE -> "用它新建虚拟手机" }, { useIt(id) }, w)
        if (to != Back.BACKUP) PillButton(if (to == Back.SWITCH) "先不换" else "先不建", {
          Importing.drop()
          AppState.back()
        }, w, PillKind.Secondary)
      }
      else -> {}
    }
    if (step == ImportStep.COPY) Txt("换成手机里存着的，查完就能直接导入。", Ty.Small, p.grey, w, align = TextAlign.Center)
  }
}

private fun cancelImport() {
  AppState.dialog = DialogSpec("不导了？", "已经解出来的部分会删掉，你的文件和别的系统都不动。", "取消导入", danger = true, cancel = "继续导入", onConfirm = {
    if (engine.romImport.active) engine.romImport.cancel() else if (engine.importingSys && !engine.gsi.active) engine.cancelImport()
  })
}

/** 查完等人点：开着虚拟机时先关机；别的原因写在按钮上面 */
@Composable
private fun ReadyBar(w: Modifier) {
  val p = LocalPal.current
  val e = engine
  val r = e.rom.report ?: return
  val m = e.romImport
  val on = e.active()
  val err = if (m.doneFor === r) m.error else null
  val why = rememberOff<String?>(null, AppState.tick) { m.cannotStart(r) }
  if (err != null) {
    val halted = err == GuestShell.Cancelled().message
    Txt(
      if (halted) "已取消，解到一半的删掉了，你的文件没有动过。" else "没导入成：" + err.trimEnd('。') + "。你的文件没有动过。",
      Ty.Body, if (halted) p.grey else p.red, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
  }
  if (on != null && !e.rom.copied) {
    Txt("导入要占满手机几分钟，先把${sayName(on.name)}关掉。", Ty.Body)
    PillButton("关掉${sayName(on.name)}", { stopVm(on) }, w, busy = if (e.shuttingDown) "正在关机…" else null)
  } else {
    if (why != null) Txt(why.trimEnd('。') + "。", Ty.Body)
    PillButton(if (err != null) "再试一次" else "导入，占 " + VmStore.sizeText(r.slot().bytes()), { m.start(r)?.let { AppState.alert("现在不能导入", it) } }, w, enabled = why == null)
  }
  // 选错了包：当场就能换。复制过来查的本来就不能导入，不用「先不导入」
  val other = @Composable { m: Modifier -> PillButton("换一个文件", { importFile(Importing.to) }, m, PillKind.Secondary) }
  val later = @Composable { m: Modifier -> PillButton("先不导入", { AppState.back() }, m, PillKind.Secondary) }
  if (e.rom.copied) other(w)
  else if (bigText()) {
    other(w)
    later(w)
  } else Row(w, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
    other(Modifier.weight(1f))
    later(Modifier.weight(1f))
  }
}
