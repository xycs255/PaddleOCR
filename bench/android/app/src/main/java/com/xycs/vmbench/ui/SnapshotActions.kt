package com.xycs.vmbench

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

// 快照（拍、恢复、改名、删除）和导出备份的流程：先查能不能做、说清楚会怎样，再交给 engine.runJob 在后台做。
// 任务名里不带虚拟手机和快照的名字：出错时任务名会写进日志。

/** 快照有变化就加一：开着的页面据此重新读列表 */
var snapRev by mutableIntStateOf(0)

private val jobStep = SparseFiles.Progress { done, all -> engine.jobStep(done, all) }

/** 失败用弹窗说（提示几秒就没了，原因常常要照着做）；取消不用说，引擎已经提示过。正开着别的弹窗就不去顶掉它 */
internal fun jobFailed(title: String): VmEngine.Failed = VmEngine.Failed { why ->
  snapRev++
  if (why != "已取消" && AppState.dialog == null) AppState.alert(title, why)
}

internal fun rootShort(root: String): String = VmStore.rootName(root).replace("官方 ", "")

/** 上次怎么关的，要不要提醒（拍快照、导出前说一声）。开着的只有 2 要说：1 是开着时本来就有的，关好就没了 */
private fun fsNote(fs: Int): String = when (fs) {
  1 -> "\n\n上次没有正常关机，存下来的等于拔电源那一刻的样子；下次开机时系统会自己整理好。"
  2 -> "\n\n注意：这台的数据盘记录着有错误，存下来的也一样带着错误。"
  else -> ""
}

/**
 * 先关机、关好了接着做：「关机并拍快照」「关机并恢复」。同一时间只等一件；what 不为空时页面上写「正在关机…」。
 * 等的时候隔半秒看一眼（不在组合里），离开这一页也照样做；3 分钟还没关好就算了。
 */
object AfterOff {
  var what by mutableStateOf<String?>(null)
    private set
  private val main = MainScope()

  /** said = 问的时候说过会关机；没说过的（问的时候关着，点确定前被开起来了）不能自己去关 */
  fun run(c: VmConfig, name: String, said: Boolean, act: () -> Unit) {
    if (!engine.isRunning(c)) return act()
    if (!said) {
      refuseModify(c)
      return
    }
    if (what != null) return AppState.host.toast("正在关机，等它关好")
    what = name
    if (!engine.shuttingDown) engine.shutdown()
    main.launch {
      val off = withTimeoutOrNull(180_000) {
        while (engine.isRunning(c) || engine.shuttingDown) delay(500)
        true
      }
      what = null
      val why = if (off == null) "还没关好机" else engine.cannotModify(c)
      if (why == null) act() else AppState.alert("没有$name", why)
    }
  }
}

/** 开着的要先关机：能不能做，先不管「开着」这一条 */
private fun refuseUnlessRunning(c: VmConfig): Boolean = !engine.isRunning(c) && refuseModify(c)

private const val OFF_NOTE = "会先正常关机，没保存的内容会丢。"

fun takeSnapshot(c: VmConfig) {
  if (refuseUnlessRunning(c)) return
  val on = engine.isRunning(c)
  val fs = SparseFiles.ext4State(c.userdata())
  if (fs < 0) {
    AppState.host.toast("这台还没开过机，没有东西可以存")
    return
  }
  val need = SnapshotStore.need(c.dir)
  VmStore.noSpace(c.dir, need)?.let { return AppState.alert("拍不了", it) }
  val def = fmtDateTime(System.currentTimeMillis())
  val again = if (on) DialogCheck("拍完自动开机", null, true) else null  // 本来就关着的，拍完也照样关着
  AppState.dialog = DialogSpec(
    if (on) "关机并拍快照" else "拍快照",
    (if (on) OFF_NOTE + "\n" else "") + "存下这台现在的样子：装好的应用、文件和 Root。约占 ${VmStore.sizeText(need)}，要一点时间，中途可以取消。" + if (on && fs != 2) "" else fsNote(fs),
    if (on) "关机并拍" else "拍", input = def, inputHint = "快照的名字", check = again, onConfirm = { s ->
    val name = s.trim().take(24).ifBlank { def }
    val start = again?.on == true
    AfterOff.run(c, "拍快照", on) {
      if (!refuseModify(c)) engine.runJob("拍快照", true, { SnapshotStore.take(store, c, name, jobStep) }, {
        snapRev++
        // 拍的时候开了别的、或者现在开不了：只说拍好了
        val go = start && !engine.busy && engine.cannotStart(c) == null && otherRunning(c) == null
        val again = go && (engine.needsRelaunch(c) || engine.gfxModeStale())
        // 开着时改过画面大小、图形方式：要重开 App 才开得了。拍的时候已经答应自动开机了，不再弹窗等人点；会打断下载的才问
        val straight = again && relaunchBusy() == null && relaunchNote().isEmpty()
        if (go && !straight) startVm(c, openDetail = false)
        AppState.host.toast("快照拍好了" + if (straight) "，重开 App 后自动开机" else if (again) "，开机要先重开 App" else if (start && engine.active()?.id == c.id) "，正在开机" else "")
        if (straight) AppState.host.relaunch(c.id)
      }, jobFailed("快照没拍成"))
    }
  })
}

internal fun restoreSnapshot(c: VmConfig, s: SnapshotStore.Snap) {
  if (refuseUnlessRunning(c)) return
  val on = engine.isRunning(c)
  val sys = store.findSystem(s.system, s.info)
  if (sys == null) {
    AppState.alert("它的系统已经删了", "这份快照用的是「${s.systemTitle}」。重新导入同一个系统以后就能恢复，快照留着不用删。")
    return
  }
  // 放不下再拷一份：直接把这份快照换上去，不占新空间（代价是恢复完它就不在列表里了）
  val consume = VmStore.noSpace(c.dir, SnapshotStore.need(s.dir)) != null
  val what = "现在的应用和文件会被换掉。系统会是 ${s.systemTitle}，Root 会是 ${rootShort(s.root)}；名字、处理器、内存、分辨率" +
    (if (store.isMaker(sys) && !store.isMaker(c)) "不变。这是厂商的系统，先不让它上网，要用再到「设置」里打开。" else "、上网不变。") +
    (if (on) "\n${OFF_NOTE}恢复完不会自己开机。" else "") +
    if (consume) "\n手机空间不够再拷一份，所以会直接用掉这份快照：恢复以后列表里就没有它了。" else ""
  fun go(keep: Boolean) = AfterOff.run(c, "恢复快照", on) {
    if (!refuseModify(c)) engine.runJob("恢复快照", true, {
      SnapshotStore.restore(store, c, s, if (keep) "恢复前 " + fmtDateTime(System.currentTimeMillis()) else null, consume, jobStep)
    }, {
      snapRev++
      AppState.host.toast("已恢复，可以开机了")
    }, jobFailed("没有恢复完"))
  }
  val title = "恢复到「${s.name}」？"
  if (!c.userdata().exists()) {  // 恢复出厂以后还没开过机：没有现在的数据要留
    AppState.confirm(title, what, "恢复") { go(false) }
    return
  }
  AppState.dialog = DialogSpec(
    title, "$what\n直接恢复的话，拍这份以后新装的应用和新的文件都找不回来。", "先存一份再恢复", onConfirm = { go(true) },
    extra = "直接恢复", extraDanger = true, onExtra = { go(false) },
  )
}

/** 上次恢复做到一半（App 被杀、断电、写不进去）：接着换完 */
fun continueRestore(c: VmConfig) {
  if (engine.cannotDelete(c)?.also { AppState.host.toast(it) } != null) return
  engine.runJob("恢复快照", false, { SnapshotStore.finish(c) }, {
    snapRev++
    AppState.host.toast("已恢复，可以开机了")
  }, jobFailed("没有恢复完"))
}

internal fun renameSnapshot(s: SnapshotStore.Snap) {
  AppState.ask("快照的名字", s.name, "快照的名字") { n ->
    val name = n.trim().take(24)
    if (name.isEmpty() || name == s.name) return@ask
    engine.runJob("改快照的名字", { SnapshotStore.rename(s, name) }) { snapRev++ }
  }
}

internal fun deleteSnapshotConfirm(s: SnapshotStore.Snap) {
  AppState.confirm("删除「${s.name}」？", "删掉就回不到那时候了，这台现在的内容不受影响。", "删除", danger = true) {
    engine.runJob("删快照", { SnapshotStore.delete(s) }) { snapRev++ }
  }
}

// ---------------- 导出备份 ----------------

/** 把这台（s = null）或者它的一份快照导出成手机上的一个文件 */
internal fun exportBackup(c: VmConfig, s: SnapshotStore.Snap? = null) {
  // 导出快照不碰现在的磁盘，开着也行；导出现在的状态要先关机
  if (s == null && refuseModify(c)) return
  val fs = if (s == null) SparseFiles.ext4State(c.userdata()) else s.fs
  if (s == null && fs < 0) {
    AppState.host.toast("这台还没开过机，没有东西可以导出")
    return
  }
  AppState.confirm(
    "导出备份", "把" + (if (s == null) "这台现在的样子" else "快照「${s.name}」") + "存成一个文件，换手机、重装 App 以后能用「从备份导入」再建出来。\n\n" +
      "备份没有加密，里面有这台的全部内容、登录的账号和序列号，请放好。压缩和检查要几分钟以上，中途可以取消。" + if (s == null) fsNote(fs) else "",
    "选位置",
  ) {
    AppState.host.createDoc(VmBackup.fileName(c.name)) { uri ->
      if (s == null && refuseModify(c)) {
        dropDoc(store.ctx.contentResolver, uri)  // 选位置时文件已经建好了，空的别留着
        return@createDoc
      }
      var checked = false
      val ok = engine.runJob("导出备份", true, { checked = exportTo(store.ctx.contentResolver, uri, c, s, jobStep) }, {
        if (checked) AppState.host.toast("备份导出好了，也检查过了")
        else AppState.alert("备份导出好了", "不过那个位置不让读回来，没能检查。要紧的话换个位置（比如「下载」）再导一份。")
      }, jobFailed("备份没导成"))
      if (!ok) dropDoc(store.ctx.contentResolver, uri)
    }
  }
}

/**
 * 写到 uri，再从头读一遍核对（网盘一类的位置可能悄悄写坏；卸载 App 之后才发现就晚了）。返回 false = 写好了但读不回来，没核对。
 * 失败或取消就把那个文件删掉，免得留下半份被当成好的
 */
internal fun exportTo(cr: ContentResolver, uri: Uri, c: VmConfig, s: SnapshotStore.Snap?, step: SparseFiles.Progress): Boolean {
  try {
    jobNote = "正在写文件"
    openOut(cr, uri).use { o ->
      VmBackup.write(store, c, s, o, step)
      try {
        (o as? FileOutputStream)?.fd?.sync()
      } catch (e: IOException) {  // 管道之类的不支持；关的时候还会再报错
      }
    }
    jobNote = "写完了，正在读回来检查"
    val back = try {
      cr.openInputStream(uri)
    } catch (e: Exception) {
      null
    } ?: return false
    back.use { VmBackup.read(it, null, null, step) }
    return true
  } catch (e: Throwable) {
    dropDoc(cr, uri)
    throw e
  } finally {
    jobNote = null
  }
}

private fun openOut(cr: ContentResolver, uri: Uri): OutputStream {
  // wt = 先清空（选了一个已有的文件时，旧内容比新的长就会剩一截尾巴）；有的提供者不认就用 w
  for (m in listOf("wt", "w")) try {
    return cr.openOutputStream(uri, m) ?: continue
  } catch (e: Exception) {
  }
  throw IOException("那个位置不让写，换一个试试")  // 不带系统给的原话：里面有文件名，会进日志
}

private fun dropDoc(cr: ContentResolver, uri: Uri) {
  try {
    DocumentsContract.deleteDocument(cr, uri)
  } catch (e: Exception) {
  }
}
