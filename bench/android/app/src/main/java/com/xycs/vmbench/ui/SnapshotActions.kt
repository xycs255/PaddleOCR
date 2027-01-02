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
  if (why != "已取消" && AppState.dialog == null) AppState.alert(title, said(why, R.string.phone_op_failed))
}

internal fun rootShort(root: String): String = rootText(root)

/** 上次怎么关的，要不要提醒（创建快照、导出前写一句）。开着的只有 2 要写：1 是开着时本来就有的，关好就没了 */
private fun fsNote(fs: Int): String = when (fs) {
  1 -> "\n" + Words.get(R.string.phone_snap_fs1)
  2 -> "\n" + Words.get(R.string.phone_snap_fs2)
  else -> ""
}

/**
 * 先关机、关好了接着做：「关机并创建快照」「关机并恢复」。同一时间只等一件；what 不为空时页面上写「正在关机…」。
 * 等的时候隔半秒看一眼（不在组合里），离开这一页也照样做；3 分钟还没关好就算了。
 */
object AfterOff {
  var what by mutableStateOf<String?>(null)
    private set
  private val main = MainScope()

  /** bad = 没做成时弹窗的标题；told = 问的时候写过会关机，没写过的（问的时候关着，点确定前被开起来了）不能自己去关 */
  fun run(c: VmConfig, name: String, bad: Int, told: Boolean, act: () -> Unit) {
    if (!engine.isRunning(c)) return act()
    if (!told) {
      refuseModify(c)
      return
    }
    if (what != null) return AppState.host.toast(Words.get(R.string.phone_snap_wait_off))
    what = name
    if (!engine.shuttingDown) engine.shutdown()
    main.launch {
      val off = withTimeoutOrNull(180_000) {
        while (engine.isRunning(c) || engine.shuttingDown) delay(500)
        true
      }
      what = null
      val why = if (off == null) Words.get(R.string.phone_snap_not_off) else engine.cannotModify(c)?.let { said(it) }
      if (why == null) act() else AppState.alert(Words.get(bad), why)
    }
  }
}

/** 开着的要先关机：能不能做，先不管「开着」这一条 */
private fun refuseUnlessRunning(c: VmConfig): Boolean = !engine.isRunning(c) && refuseModify(c)

fun takeSnapshot(c: VmConfig) {
  if (refuseUnlessRunning(c)) return
  val on = engine.isRunning(c)
  val fs = SparseFiles.ext4State(c.userdata())
  if (fs < 0) {
    AppState.host.toast(Words.get(R.string.phone_snap_empty_vm))
    return
  }
  val need = SnapshotStore.need(c.dir)
  VmStore.noSpace(c.dir, need)?.let { return AppState.alert(Words.get(R.string.phone_snap_take_bad), said(it)) }
  val def = fmtDateTime(System.currentTimeMillis())
  val again = if (on) DialogCheck(Words.get(R.string.phone_snap_boot_after), null, true) else null  // 本来就关着的，拍完也照样关着
  AppState.dialog = DialogSpec(
    Words.get(if (on) R.string.phone_snap_off_take else R.string.phone_snap_take),
    Words.get(R.string.phone_snap_take_sub, VmStore.sizeText(need)) + (if (on) "\n" + Words.get(R.string.phone_unsaved) else "") + if (on && fs != 2) "" else fsNote(fs),
    Words.get(if (on) R.string.phone_snap_off_yes else R.string.phone_snap_take_yes), input = def, inputHint = Words.get(R.string.phone_snap_name), check = again, onConfirm = { s ->
    val name = s.trim().take(24).ifBlank { def }
    val start = again?.on == true
    AfterOff.run(c, "拍快照", R.string.phone_snap_take_bad, on) {
      if (!refuseModify(c)) engine.runJob("拍快照", true, { SnapshotStore.take(store, c, name, jobStep) }, {
        snapRev++
        // 拍的时候开了别的、或者现在开不了：只说拍好了
        val go = start && !engine.busy && engine.cannotStart(c) == null && otherRunning(c) == null
        val again = go && (engine.needsRelaunch(c) || engine.gfxModeStale())
        // 开着时改过画面大小、图形方式：要重开 App 才开得了。拍的时候已经答应自动开机了，不再弹窗等人点；会打断下载的才问
        val straight = again && relaunchBusy() == null && relaunchNote().isEmpty()
        if (go && !straight) startVm(c, openDetail = false)
        AppState.host.toast(Words.get(if (straight) R.string.phone_snap_taken_reopen else if (!again && start && engine.active()?.id == c.id) R.string.phone_snap_taken_start else R.string.phone_snap_taken))
        if (straight) AppState.host.relaunch(c.id)
      }, jobFailed(Words.get(R.string.phone_snap_take_bad)))
    }
  })
}

internal fun restoreSnapshot(c: VmConfig, s: SnapshotStore.Snap) {
  if (refuseUnlessRunning(c)) return
  val on = engine.isRunning(c)
  val sys = store.findSystem(s.system, s.info)
  if (sys == null) {
    AppState.alert(Words.get(R.string.phone_snap_no_sys), Words.get(R.string.phone_snap_sys_gone, sysName(s.systemTitle)))
    return
  }
  // 放不下再拷一份：直接把这份快照换上去，不占新空间（代价是恢复完它就不在列表里了）
  val consume = VmStore.noSpace(c.dir, SnapshotStore.need(s.dir)) != null
  val what = listOfNotNull(
    Words.get(R.string.phone_snap_restore_sub), if (on) Words.get(R.string.phone_unsaved) else null,
    if (store.isMaker(sys) && !store.isMaker(c)) Words.get(R.string.phone_snap_restore_net) else null, if (consume) Words.get(R.string.phone_snap_restore_use) else null,
  ).joinToString("\n")
  fun go(keep: Boolean) = AfterOff.run(c, "恢复快照", R.string.phone_snap_restore_bad, on) {
    if (!refuseModify(c)) engine.runJob("恢复快照", true, {
      SnapshotStore.restore(store, c, s, if (keep) Words.get(R.string.phone_snap_before, fmtDateTime(System.currentTimeMillis())) else null, consume, jobStep)
    }, {
      snapRev++
      AppState.host.toast(Words.get(R.string.phone_snap_restored))
    }, jobFailed(Words.get(R.string.phone_snap_restore_bad)))
  }
  val title = Words.get(R.string.phone_snap_restore_ask, s.name)
  if (!c.userdata().exists()) {  // 恢复出厂以后还没开过机：没有现在的数据要留
    AppState.confirm(title, what, Words.get(R.string.phone_snap_restore)) { go(false) }
    return
  }
  AppState.dialog = DialogSpec(
    title, what, Words.get(R.string.phone_snap_restore_keep), onConfirm = { go(true) },
    extra = Words.get(R.string.phone_snap_restore_now), extraDanger = true, onExtra = { go(false) },
  )
}

/** 上次恢复做到一半（App 被杀、断电、写不进去）：接着换完 */
fun continueRestore(c: VmConfig) {
  if (engine.cannotDelete(c)?.also { AppState.host.toast(said(it)) } != null) return
  engine.runJob("恢复快照", false, { SnapshotStore.finish(c) }, {
    snapRev++
    AppState.host.toast(Words.get(R.string.phone_snap_restored))
  }, jobFailed(Words.get(R.string.phone_snap_restore_bad)))
}

internal fun renameSnapshot(s: SnapshotStore.Snap) {
  AppState.ask(Words.get(R.string.phone_snap_name), s.name, Words.get(R.string.phone_snap_name), confirm = Words.get(R.string.base_done)) { n ->
    val name = n.trim().take(24)
    if (name.isEmpty() || name == s.name) return@ask
    engine.runJob("改快照的名字", { SnapshotStore.rename(s, name) }) { snapRev++ }
  }
}

internal fun deleteSnapshotConfirm(s: SnapshotStore.Snap) {
  AppState.confirm(Words.get(R.string.phone_snap_del_ask, s.name), Words.get(R.string.phone_snap_del_sub), Words.get(R.string.base_delete), danger = true) {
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
    AppState.host.toast(Words.get(R.string.phone_bak_empty))
    return
  }
  askExport((if (s == null) "" else s.name + "\n") + Words.get(R.string.phone_bak_sub) + if (s == null) fsNote(fs) else "", VmBackup.wantsPass(c, s)) { pass ->
    AppState.host.createDoc(VmBackup.fileName(c.name)) { uri ->
      if (s == null && refuseModify(c)) {
        dropDoc(store.ctx.contentResolver, uri)  // 选位置时文件已经建好了，空的别留着
        return@createDoc
      }
      var checked = false
      val ok = engine.runJob("导出备份", true, { checked = exportTo(store.ctx.contentResolver, uri, c, s, pass, jobStep) }, {
        if (checked) AppState.host.toast(Words.get(R.string.phone_bak_done))
        else AppState.alert(Words.get(R.string.phone_bak_unchecked), Words.get(R.string.phone_bak_unchecked_sub))
      }, jobFailed(Words.get(R.string.phone_bak_bad)))
      if (!ok) dropDoc(store.ctx.contentResolver, uri)
    }
  }
}

/** 有自己密钥的那台要设一个密码，别的直接确认；太短就带着原因再问，写过的字还在 */
private fun askExport(say: String, wants: Boolean, text: String = "", short: Boolean = false, go: (String?) -> Unit) {
  val title = Words.get(R.string.phone_bak_title)
  val pick = Words.get(R.string.phone_bak_pick)
  if (!wants) return AppState.confirm(title, say, pick) { go(null) }
  AppState.dialog = DialogSpec(
    title, say + "\n" + Words.get(if (short) R.string.phone_bak_pass_short else R.string.phone_bak_pass), pick, input = text, inputHint = Words.get(R.string.phone_bak_pass_hint), secret = true,
    onConfirm = { s -> if (s.length < TeeKeys.PASS_MIN) askExport(say, true, s, true, go) else go(s) },
  )
}

/**
 * 写到 uri，再从头读一遍核对（网盘一类的位置可能悄悄写坏；卸载 App 之后才发现就晚了）。返回 false = 写好了但读不回来，没核对。
 * 失败或取消就把那个文件删掉，免得留下半份被当成好的
 */
internal fun exportTo(cr: ContentResolver, uri: Uri, c: VmConfig, s: SnapshotStore.Snap?, pass: String?, step: SparseFiles.Progress): Boolean {
  try {
    jobNote = R.string.phone_bak_write
    openOut(cr, uri).use { o ->
      VmBackup.write(store, c, s, pass, o, step)
      try {
        (o as? FileOutputStream)?.fd?.sync()
      } catch (e: IOException) {  // 管道之类的不支持；关的时候还会再报错
      }
    }
    jobNote = R.string.phone_job_verify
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
  throw IOException(Words.get(R.string.phone_tr_no_save))  // 不带系统给的原话：里面有文件名，会进日志
}

private fun dropDoc(cr: ContentResolver, uri: Uri) {
  try {
    DocumentsContract.deleteDocument(cr, uri)
  } catch (e: Exception) {
  }
}
