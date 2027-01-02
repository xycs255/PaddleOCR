package com.xycs.vmbench

import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.io.IOException

// 从备份文件（.vmbak.zip，见 VmBackup）建一台新的虚拟机。现有的都不动；中途取消、出错、被杀都不留半成品（VmStore.importBackup）。

/** 放在页面外面：导入在后台做，离开再回来还能看到结果 */
internal object BackupUi {
  const val JOB = "导入备份"
  var doneId by mutableStateOf<String?>(null)
  var error by mutableStateOf<String?>(null)
  /** 备份用的系统这台手机上没有：它的名字 */
  var need by mutableStateOf<String?>(null)

  fun clear() {
    doneId = null
    error = null
    need = null
  }
}

private fun pickBackup() {
  AppState.host.pick(arrayOf("application/zip", "application/octet-stream", "*/*")) { uri -> readBackup(uri, null) }
}

/** pass：备份的密码，先不给；要密码的在写数据之前就说，问到了从头再读 */
private fun readBackup(uri: Uri, pass: String?) {
  BackupUi.clear()
  var made: VmConfig? = null
  var ask: VmBackup.NeedPass? = null
  engine.runJob(BackupUi.JOB, true, {
    val ins = try {
      store.ctx.contentResolver.openInputStream(uri)
    } catch (e: Exception) {  // 原话里有文件名，会进日志，不带出去
      null
    } ?: throw IOException("打不开选的文件")
    try {
      ins.use { i -> made = store.importBackup(i, pass) { done, all -> engine.jobStep(done, all) } }
    } catch (e: VmBackup.NeedSystem) {
      BackupUi.need = e.title
      throw e
    } catch (e: VmBackup.NeedPass) {
      ask = e
    }
  }, {
    BackupUi.doneId = made?.id
    ask?.let { askBackupPass(uri, it.wrong) }
  }, { why -> if (why != "已取消") BackupUi.error = why })
}

private fun askBackupPass(uri: Uri, wrong: Boolean) {
  AppState.dialog = DialogSpec(
    Words.get(R.string.system_backup_pass), Words.get(if (wrong) R.string.system_backup_pass_bad else R.string.system_backup_pass_sub), Words.get(R.string.system_backup_pass_go), input = "", secret = true,
    onConfirm = { s -> if (s.isEmpty()) askBackupPass(uri, wrong) else readBackup(uri, s) }, extra = Words.get(R.string.system_backup_forgot),
    onExtra = { AppState.confirm(Words.get(R.string.system_backup_forgot_ask), Words.get(R.string.system_backup_forgot_sub), Words.get(R.string.system_backup_pass_go), danger = true) { readBackup(uri, VmBackup.FORGOT) } },
  )
}

@Composable
fun ImportBackupScreen() {
  // 上一次的结果是旧的，清掉；正在导入的不动
  LaunchedEffect(Unit) { if (engine.job != BackupUi.JOB) BackupUi.clear() }
  val done = BackupUi.doneId?.let { store.find(it) }
  val busy by remember { derivedStateOf { AppState.tick; engine.job } }
  val need = BackupUi.need
  val err = BackupUi.error
  val free = rememberOff<Long?>(null, busy == null) { store.freeBytes() }
  SubPage(stringResource(R.string.system_backup_in)) {
    if (busy != null) item("job") { LiveTick { JobCard() } }
    if (done != null) {
      item("done") { DoneCard(done) }
      return@SubPage
    }
    if (need != null) item("need") { WarnCard(stringResource(R.string.system_backup_need), stringResource(R.string.system_backup_need_sub, sysName(need))) }
    else if (err != null) item("error") { WarnCard(stringResource(R.string.system_backup_bad), backupWhy(err)) }
    item("pick") {
      GlassCard(gap = 14.dp) {
        CardHead(stringResource(R.string.system_backup_file), stringResource(R.string.system_backup_kind), Tile(Ic.Document, TileColor.Green))
        if (need != null) MainButton(stringResource(R.string.system_import), { importFile() }, Modifier.fillMaxWidth())
        val text = stringResource(if (need != null || err != null) R.string.system_backup_again else R.string.system_pick)
        if (need != null) GlassButton(text, ::pickBackup, Modifier.fillMaxWidth(), enabled = busy == null)
        else MainButton(text, ::pickBackup, Modifier.fillMaxWidth(), enabled = busy == null)
      }
    }
    if (free != null) item("free") { GlassGroup { GlassRow(stringResource(R.string.system_free), value = VmStore.sizeText(free)) } }
    item("trust") { WarnCard(stringResource(R.string.system_backup_trust), stringResource(R.string.system_backup_trust_sub)) }
  }
}

/** 导入备份没做成的原因 */
private fun backupWhy(s: String): String = when {
  "不是灵卓的备份文件" in s -> Words.get(R.string.system_backup_other)
  "更新的 App" in s -> Words.get(R.string.system_backup_newer)
  "备份" in s && "空间" !in s -> Words.get(R.string.system_f_cut)
  else -> sayWhy(s)
}

@Composable
private fun DoneCard(c: VmConfig) {
  val f = rememberOff<Pair<String, Boolean>?>(null, c.id, AppState.tick) { store.systemName(c) to (!store.image.ready() && store.needsStock(c.system)) }
  Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(10.dp)) {
    Hero(stringResource(R.string.system_done), if (f == null) c.name else stringResource(R.string.base_dot, c.name, sysName(f.first)), { BigDot(Ic.Check, true) })
    MainButton(stringResource(R.string.phone_details), { AppState.reset(Route.Detail(c.id)) }, Modifier.fillMaxWidth())
    if (c.renumbered) NoteText(stringResource(R.string.system_backup_renum), center = true)
    if (f?.second == true) NoteText(stringResource(R.string.system_need_stock), center = true)
  }
}
