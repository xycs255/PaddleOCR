package com.xycs.vmbench

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream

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

/** 上次怎么关的，要不要提醒（拍快照、导出前说一声） */
private fun fsNote(fs: Int): String = when (fs) {
  1 -> "\n\n上次没有正常关机，存下来的等于拔电源那一刻的样子；下次开机时系统会自己整理好。"
  2 -> "\n\n注意：这台的 /data 记录着有错误，存下来的也一样带着错误。"
  else -> ""
}

fun takeSnapshot(c: VmConfig) {
  if (refuseModify(c)) return
  val fs = SparseFiles.ext4State(c.userdata())
  if (fs < 0) {
    AppState.host.toast("这台还没开过机，没有东西可以存")
    return
  }
  val need = SnapshotStore.need(c.dir)
  val why = VmStore.noSpace(c.dir, need)
  if (why != null) {
    AppState.alert("拍不了", why)
    return
  }
  val def = fmtDateTime(System.currentTimeMillis())
  AppState.ask(
    "拍个快照", def, "快照的名字",
    "存下这台现在的样子：装好的 App、数据、Root。约占 ${VmStore.sizeText(need)}，要一点时间，中途可以取消。" + fsNote(fs), "拍",
  ) { s ->
    if (refuseModify(c)) return@ask
    val name = s.trim().take(24).ifBlank { def }
    engine.runJob("拍快照", true, { SnapshotStore.take(store, c, name, jobStep) }, {
      snapRev++
      AppState.host.toast("快照拍好了")
    }, jobFailed("快照没拍成"))
  }
}

internal fun restoreSnapshot(c: VmConfig, s: SnapshotStore.Snap) {
  if (refuseModify(c)) return
  if (store.findSystem(s.system, s.info) == null) {
    AppState.alert("它的系统已经删了", "这份快照用的是「${s.systemTitle}」。重新导入同一个系统以后就能恢复，快照留着不用删。")
    return
  }
  // 放不下再拷一份：直接把这份快照换上去，不占新空间（代价是恢复完它就不在列表里了）
  val consume = VmStore.noSpace(c.dir, SnapshotStore.need(s.dir)) != null
  val what = "这台会回到「${s.name}」（${fmtDateTime(s.created)}）的样子。系统会是 ${s.systemTitle}，Root 会是 ${rootShort(s.root)}；" +
    "名字、CPU、内存、分辨率、上网不变。" +
    if (consume) "\n\n手机空间不够再拷一份，所以会直接用掉这份快照：恢复以后列表里就没有它了。" else ""
  fun go(keep: String?) {
    if (refuseModify(c)) return
    engine.runJob("恢复快照", true, { SnapshotStore.restore(store, c, s, keep, consume, jobStep) }, {
      snapRev++
      AppState.host.toast("已恢复，可以开机了")
    }, jobFailed("没有恢复完"))
  }
  if (!c.userdata().exists()) {  // 恢复出厂以后还没开过机：没有现在的数据要留
    AppState.confirm("恢复这份快照？", what, "恢复") { go(null) }
    return
  }
  AppState.dialog = DialogSpec(
    "恢复这份快照？", what, "取消", cancel = null, items = listOf("先把现在的也存成快照，再恢复（推荐）", "直接恢复，现在的数据丢掉"),
    onPick = { i ->
      if (i == 0) go("恢复前 " + fmtDateTime(System.currentTimeMillis()))
      else AppState.confirm("现在的数据不要了？", "从拍这份快照到现在，这台里新装的 App 和新的数据都会没有，找不回来。", "丢掉并恢复", danger = true) { go(null) }
    },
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
  AppState.confirm("删除快照「${s.name}」？", "删掉以后就不能再回到那个时候了。这台现在的数据不受影响。", "删除", danger = true) {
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
    "导出备份", "把" + (if (s == null) "这台现在的样子" else "快照「${s.name}」") + "存成一个文件，换手机、重装 App 以后能用「从备份文件导入」再建出来。\n\n" +
      "文件没有加密，里面有这台的全部数据和登录的账号，请放好。压缩和检查要几分钟以上，中途可以取消。" + if (s == null) fsNote(fs) else "",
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
