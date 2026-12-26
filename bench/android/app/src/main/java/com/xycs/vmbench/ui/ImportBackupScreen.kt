package com.xycs.vmbench

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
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
  AppPage(header = { BackHeader("从备份导入", sub = "用导出的备份再建一台") }) {
    item("body") { ImportBackupBody() }
  }
}

@Composable
private fun ImportBackupBody() {
  AppState.tick
  val p = LocalPal.current
  val done = BackupUi.doneId?.let { store.find(it) }
  val busy = engine.job
  val free = rememberOff<Long?>(null, busy == null) { store.freeBytes() }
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
      action = "去导入" to { importGsi { } }, modifier = Modifier.padding(top = 4.dp, bottom = 12.dp),
    )
    else if (err != null) Callout("没导入成：$err。什么都没有改动。", Tone.Danger, Ic.Warn, CalloutStyle.Box, modifier = Modifier.padding(top = 4.dp, bottom = 12.dp))
    Column(Modifier.padding(horizontal = Dim.Edge).padding(top = 8.dp)) {
      Consequence("选一个 .vmbak.zip 文件", "在这个 App 里用「导出备份」存下来的那种。", icon = Ic.Document)
      Consequence("会另建一台", "装好的应用、数据、Root 都和导出时一样；现有的虚拟手机不受影响。", icon = Ic.Phone, modifier = Modifier.padding(top = 20.dp))
      Consequence(
        "只导入信得过的备份", "备份没有加密，别人也可能改过它。换了手机以后，锁屏密码和个别应用的登录可能要重新来（还没在两台手机之间试过）。",
        modifier = Modifier.padding(top = 20.dp),
      )
      if (free != null) Txt("你的手机还剩 ${VmStore.sizeText(free)}", Ty.Body, p.grey, Modifier.fillMaxWidth().padding(top = 28.dp), align = TextAlign.Center)
      PillButton(
        if (need != null || err != null) "重新选" else "选备份文件", { pickBackup() }, Modifier.fillMaxWidth().padding(top = 12.dp),
        enabled = busy == null, busy = if (busy == BackupUi.JOB) "正在导入…" else null,
      )
      if (busy != null && busy != BackupUi.JOB) Txt("正在$busy，等它做完再导入", Ty.Small, p.grey, Modifier.padding(top = 8.dp))
    }
  }
}

@Composable
private fun DoneCard(c: VmConfig) {
  val p = LocalPal.current
  val f = rememberOff<Pair<String, Boolean>?>(null, c.id, AppState.tick) { systemLine(c) to (!store.image.ready() && store.needsStock(c.system)) }
  AppCard(Modifier.padding(top = 4.dp)) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      Column(Modifier.weight(1f)) {
        Txt("导入好了", Ty.Note)
        Txt(listOfNotNull(c.name, f?.first).joinToString(" · "), Ty.Small, p.grey)
        if (c.renumbered) Txt("这部手机上已经有一台用着同样的编号，所以换了新的，有的应用可能要重新登录", Ty.Small, p.ink)
        if (f?.second == true) Txt("还没下载系统镜像，到首页下载完才能开机", Ty.Small, p.ink)
      }
      AppIcon(Ic.Check, null, p.green, Dim.IconRow)
    }
    PillButton("去看看", { AppState.reset(Route.Detail(c.id)) }, Modifier.fillMaxWidth().padding(top = 16.dp), height = Dim.Button)
  }
}
