package com.xycs.vmbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

// 导入系统文件（GSI，手机上选的）：选文件 → engine.importSystem → 进度一行 → 导入好了显示它的说明 → 完成。
// 进度就是引擎自己报的那一行（sysWhat + sysDone / sysAll）。
// 从新建页 / 这台的设置进来时 GsiImportFlow.onDone 有回调（导入好立刻调，交给它去选这个系统）；从系统库进来是 null。

/** 这一页的状态放在页面外面：导入跑在后台，离开再回来还能看到做到哪了 */
private object GsiUi {
  /** 选中的文件名 */
  var name by mutableStateOf<String?>(null)
  /** 这一页发起过导入（做完判断成败用） */
  var started by mutableStateOf(false)
  /** 导入好了的新系统编号 */
  var doneId by mutableStateOf<String?>(null)

  fun clear() {
    name = null
    started = false
    doneId = null
  }
}

@Composable
fun ImportGsiScreen() {
  // 进来时上一次导入好了的是旧的，清掉；正在导入的不动；没成的留着原因（可能是在别的页时失败的）
  // 既没成、也没有原因的，是下载系统时顺带冲掉的：不清就一直停在「正在收尾」
  LaunchedEffect(Unit) { if (!engine.importingSys && (GsiUi.doneId != null || GsiUi.started && engine.sysError == null)) GsiUi.clear() }
  AppPage(header = { BackHeader("导入系统文件", badge = "Beta") }) {
    item("body") { LiveTick { ImportBody() } }
  }
}

/** 选文件并开始导入。回调在引擎的界面线程上，导入好了先交给调用方，再显示完成卡 */
private fun pickAndImport() {
  val cb = GsiImportFlow.onDone
  AppState.host.pick(arrayOf("*/*")) { uri ->
    GsiUi.clear()
    GsiUi.name = engine.displayName(uri)
    engine.importSystem(uri) { id ->
      GsiUi.doneId = id
      cb?.invoke(id)
      if (GsiImportFlow.onDone === cb) GsiImportFlow.onDone = null
    }
    // 没开始（GPU 探路在跑，引擎已经提示了）就回到最初的样子；空间不够有 sysError，页面上写着
    if (engine.importingSys || engine.sysError != null) GsiUi.started = true else GsiUi.clear()
  }
}

@Composable
private fun ImportBody() {
  val p = LocalPal.current
  val e = engine
  val importing = e.importingSys
  val doneId = GsiUi.doneId
  // 没成的原因：引擎在清掉 importingSys 之前就写好了，一直留到下次导入
  val err = if (importing || doneId != null) null else e.sysError
  val failed = err != null
  val name = GsiUi.name
  val canPick = !importing && doneId == null && (!GsiUi.started || failed)
  Column(Modifier.fillMaxWidth()) {
    // 选了哪个文件；没选时说明要选什么
    ListGroup(Modifier.padding(top = 4.dp)) {
      ListRow(
        name ?: "还没选文件", if (name != null) "手机上选的文件，不会被改动" else "手机上的 system.img，压缩包（.zip / .xz / .gz）也行", icon = Ic.Document, divider = false,
        trailing = if (canPick && name != null) ({ ChipButton("换一个", { pickAndImport() }) }) else null,
      )
    }

    when {
      importing -> AppCard(Modifier.padding(top = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          Txt("正在处理", Ty.Note, modifier = Modifier.weight(1f))
          if (e.sysAll > 0) Txt("${(e.sysDone * 100 / e.sysAll).coerceIn(0, 100)}%", Ty.Link, p.violetText)
        }
        Spacer(Modifier.height(12.dp))
        ProgressBar(if (e.sysAll > 0) (e.sysDone.toFloat() / e.sysAll).coerceIn(0f, 1f) else null, desc = "导入进度")
        Txt(e.sysWhat, Ty.Small, p.grey, Modifier.padding(top = 10.dp, bottom = 12.dp))
        PillButton("取消导入", {
          AppState.dialog = DialogSpec("取消导入？", "已经解出来的部分会删掉，手机上的原文件和别的系统都不动。", "取消导入", danger = true, cancel = "接着导入", onConfirm = { e.cancelImport() })
        }, Modifier.fillMaxWidth(), PillKind.Quit)
      }
      doneId != null -> DoneCard(doneId)
      err == GuestShell.Cancelled().message ->
        Callout("已取消，没做完的部分删掉了。原文件没被改动。", Tone.Neutral, Ic.Info, CalloutStyle.Box, modifier = Modifier.padding(top = 12.dp))
      err != null ->
        Callout("没导入成功：$err。原文件没被改动，可以换一个再试。", Tone.Danger, Ic.Warn, CalloutStyle.Box, modifier = Modifier.padding(top = 12.dp))
      // 引擎已经导完、结果还没送到：先不画选文件那一块，免得闪一下又能点
      GsiUi.started -> Txt("正在收尾…", Ty.Body, p.grey, Modifier.padding(horizontal = Dim.Edge).padding(top = 16.dp))
    }

    if (canPick) Column(Modifier.fillMaxWidth().padding(horizontal = Dim.Edge).padding(top = 20.dp)) {
      Consequence("只换系统本身", "底层文件和内核用原版的，所以不是每个系统都开得了机。已经装好的系统都留着。", icon = Ic.Info)
      PillButton(if (failed) "重新选择" else "选择系统文件", { pickAndImport() }, Modifier.fillMaxWidth().padding(top = 24.dp))
      LinkButton("手机上没有文件，去下载一个", { goDownload() }, modifier = Modifier.padding(top = 8.dp).align(Alignment.CenterHorizontally), arrow = true)
    }
  }
}

/** 去清单页；本来就是从那里来的就回去 */
private fun goDownload() {
  val i = AppState.stack.lastIndexOf(Route.DownloadSystem)
  if (i >= 0) while (AppState.stack.lastIndex > i) AppState.back() else AppState.go(Route.DownloadSystem)
}

/** 导入好了：新系统记下的说明（文件名、文件系统、大小）+ 占多大；完成 = 返回，再导入一个 = 回到选文件 */
@Composable
private fun DoneCard(id: String) {
  val p = LocalPal.current
  val info = rememberOff<Pair<String, Long>?>(null, id) { store.gsis().firstOrNull { it.id() == id }?.let { it.info() to VmStore.usedBytes(it.dir) } }
  AppCard(Modifier.padding(top = 12.dp)) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      Column(Modifier.weight(1f)) {
        Txt("导入好了", Ty.Note)
        if (info != null) {
          if (info.first.isNotEmpty()) Txt(info.first, Ty.Small, p.grey)
          Txt("占 " + VmStore.sizeText(info.second), Ty.Small, p.grey)
        }
      }
      AppIcon(Ic.Check, null, p.green, Dim.IconRow)
    }
    Spacer(Modifier.height(16.dp))
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
      PillButton("再导入一个", { GsiUi.clear() }, Modifier.weight(1f), PillKind.Secondary, height = Dim.Button)
      // 从新建页来的直接回那一页，已经替它选上了
      PillButton("完成", { if (Route.NewSystem in AppState.stack && Route.ImportBackup !in AppState.stack) newVmWith(id) else AppState.back() }, Modifier.weight(1f), height = Dim.Button)
    }
  }
}
