package com.xycs.vmbench

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.io.IOException

// 从备份文件（.vmbak.zip，见 VmBackup）建一台新的虚拟手机。现有的都不动；中途取消、出错、被杀都不留半成品（VmStore.importBackup）。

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
  AppState.host.pick(arrayOf("application/zip", "application/octet-stream", "*/*")) { uri ->
    BackupUi.clear()
    var made: VmConfig? = null
    engine.runJob(BackupUi.JOB, true, {
      val ins = try {
        store.ctx.contentResolver.openInputStream(uri)
      } catch (e: Exception) {  // 原话里有文件名，会进日志，不带出去
        null
      } ?: throw IOException("打不开选的文件")
      try {
        ins.use { i -> made = store.importBackup(i) { done, all -> engine.jobStep(done, all) } }
      } catch (e: VmBackup.NeedSystem) {
        BackupUi.need = e.title
        throw e
      }
    }, { BackupUi.doneId = made?.id }, { why -> if (why != "已取消") BackupUi.error = why })
  }
}

@Composable
fun ImportBackupScreen() {
  // 上一次的结果是旧的，清掉；正在导入的不动
  LaunchedEffect(Unit) { if (engine.job != BackupUi.JOB) BackupUi.clear() }
  AppPage(header = { BackHeader("从备份文件导入") }) {
    item("body") { ImportBackupBody() }
  }
}

@Composable
private fun ImportBackupBody() {
  AppState.tick
  val p = LocalPal.current
  val done = BackupUi.doneId?.let { store.find(it) }
  val busy = engine.job
  Column(Modifier.fillMaxWidth()) {
    JobCard(Modifier.padding(top = 4.dp, bottom = 12.dp))
    if (done != null) {
      DoneCard(done)
      return@Column
    }
    val need = BackupUi.need
    val err = BackupUi.error
    if (need != null) Callout(
      "这个备份用的是导入的系统「$need」，这台手机上还没有。先导入同一个系统，再回来选这个备份。什么都没有改动。", Tone.Warn, Ic.Warn, CalloutStyle.Box,
      action = "去导入" to { importGsi { } }, modifier = Modifier.padding(bottom = 12.dp),
    )
    else if (err != null) Callout("没导入成：$err。什么都没有改动。", Tone.Danger, Ic.Warn, CalloutStyle.Box, modifier = Modifier.padding(bottom = 12.dp))
    AppCard {
      Row(verticalAlignment = Alignment.CenterVertically) {
        IconTile(Ic.Document, Tone.Accent, 44.dp, 14.dp)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
          T("选一个 .vmbak.zip 文件", 15, p.text, FontWeight.SemiBold)
          T("用这个 App 的「导出备份」存下来的", 12, p.text2, lineHeight = 17, modifier = Modifier.padding(top = 2.dp))
        }
      }
      T(
        "会新建一台虚拟手机，装好的 App、数据、Root 都和导出时一样；现有的虚拟手机不受影响。\n" +
          "只导入自己导出的或者信得过的文件。换了手机以后，锁屏密码和个别 App 的登录可能要重新来（还没在两台手机之间试过）。",
        13, p.text2, lineHeight = 20, modifier = Modifier.padding(top = 14.dp),
      )
      Spacer(Modifier.height(16.dp))
      PillButton(if (need != null || err != null) "重新选" else "选备份文件", { pickBackup() }, Modifier.fillMaxWidth(), icon = Ic.Folder, enabled = busy == null)
    }
    T("手机还剩 ${VmStore.sizeText(store.freeBytes())}", 12, p.text3, modifier = Modifier.padding(start = Dim.TextGutter, top = 10.dp))
  }
}

@Composable
private fun DoneCard(c: VmConfig) {
  val p = LocalPal.current
  AppCard(color = p.successBg, radius = Dim.R28) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      IconTile(Ic.Check, Tone.Success, 48.dp, 15.dp)
      Spacer(Modifier.width(14.dp))
      Column(Modifier.weight(1f)) {
        T("导入好了", 16, p.success, FontWeight.SemiBold)
        T(c.name + " · " + systemLine(c), 12, p.text2, lineHeight = 17, modifier = Modifier.padding(top = 3.dp))
        if (!store.image.ready() && store.needsStock(c.system)) T("还没下载系统镜像，到首页下载完才能开机", 12, p.warn, lineHeight = 17, modifier = Modifier.padding(top = 3.dp))
      }
    }
    Spacer(Modifier.height(16.dp))
    PillButton("去看看", { AppState.reset(Route.Detail(c.id)) }, Modifier.fillMaxWidth(), height = 48.dp)
  }
}
