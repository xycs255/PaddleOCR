package com.xycs.vmbench

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// 导入 GSI（样稿 S18，只做真的那一段）：选文件 → engine.importSystem → 进度一行 → 导入好了显示它的说明 → 完成。
// 样稿里的四步进度、识别信息（VNDK / 架构）、兼容性检查、名字栏，引擎都没有，不画；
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
  AppPage(header = { BackHeader("导入 GSI", badge = "Beta") }) {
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
  Column(Modifier.fillMaxWidth()) {
    // 文件卡：没选时说明要选什么，选了就是文件名
    AppCard(modifier = Modifier.padding(top = 4.dp)) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(48.dp).clip(RoundedCornerShape(15.dp)).background(p.card2), contentAlignment = Alignment.Center) {
          AppIcon(Ic.Document, null, Color(0xFF4CB5C9), 24.dp)
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
          T(name ?: "还没选文件", 15, if (name != null) p.text else p.text2, FontWeight.Medium, mono = name != null, lineHeight = 21)
          T(
            if (name != null) "手机上选的文件" else "选手机上的 system.img（.zip / .xz / .gz 也行）", 12, p.text2,
            lineHeight = 17, modifier = Modifier.padding(top = 2.dp),
          )
        }
        if (!importing && doneId == null && name != null && (!GsiUi.started || failed)) {
          Spacer(Modifier.width(10.dp))
          ChipButton("换一个", { pickAndImport() })
        }
      }
    }

    when {
      importing -> {
        // 进度卡：引擎报的那一行 + 进度条（拿不到总量时是来回扫的条）
        AppCard(modifier = Modifier.padding(top = 12.dp)) {
          Row(verticalAlignment = Alignment.CenterVertically) {
            T("正在处理", 16, p.text, FontWeight.SemiBold, modifier = Modifier.weight(1f))
            if (e.sysAll > 0) T("${(e.sysDone * 100 / e.sysAll).coerceIn(0, 100)}%", 13, p.accentText, mono = true)
          }
          Spacer(Modifier.height(12.dp))
          ProgressBar(if (e.sysAll > 0) (e.sysDone.toFloat() / e.sysAll).coerceIn(0f, 1f) else null, desc = "导入进度")
          T(e.sysWhat, 12, p.text2, lineHeight = 17, modifier = Modifier.padding(top = 10.dp))
          Spacer(Modifier.height(14.dp))
          PillButton("取消导入", {
            AppState.confirm("取消导入？", "已经解出来的部分会删掉，手机上的原文件和以前导入的系统都不动。", "取消导入", danger = true) { e.cancelImport() }
          }, Modifier.fillMaxWidth(), PillKind.Danger, height = 48.dp)
        }
      }
      doneId != null -> DoneCard(doneId)
      err == GuestShell.Cancelled().message ->
        Callout("已取消，没做完的部分删掉了。原文件没被改动。", Tone.Accent, Ic.Info, CalloutStyle.Box, modifier = Modifier.padding(top = 12.dp))
      err != null ->
        Callout("没导入成功：$err。原文件没被改动，可以换一个再试。", Tone.Danger, Ic.Warn, CalloutStyle.Box, modifier = Modifier.padding(top = 12.dp))
      // 引擎已经导完、结果还没送到：先不画选文件那一块，免得闪一下又能点
      GsiUi.started -> T("正在收尾……", 13, p.text2, modifier = Modifier.padding(start = 4.dp, top = 16.dp))
    }

    if (!importing && doneId == null && (!GsiUi.started || failed)) {
      Column(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Callout("只换 system：vendor 和内核用原版的；以前导入的都留着。", Tone.Accent, Ic.Info, CalloutStyle.InfoBox, modifier = Modifier.padding(bottom = 16.dp))
        PillButton(if (failed) "重新选择" else "选择系统文件", { pickAndImport() }, Modifier.fillMaxWidth(), PillKind.Primary, Ic.Download)
        T("检查完就能用 · 原文件不会被改动", 12, p.text3, modifier = Modifier.padding(top = 10.dp))
      }
      T("手机上没有文件？", 13, p.text2, modifier = Modifier.padding(start = Dim.TextGutter, top = 28.dp, bottom = 8.dp))
      DownloadSystemCard()
    }
  }
}

/** 导入好了：新系统记下的说明（文件名、文件系统、大小）+ 占多大；完成 = 返回，再导入一个 = 回到选文件 */
@Composable
private fun DoneCard(id: String) {
  val p = LocalPal.current
  val info by produceState<Pair<String, Long>?>(null, id) {
    value = withContext(Dispatchers.IO) {
      val g = store.gsis().firstOrNull { it.id() == id }
      if (g == null) null else g.info() to VmStore.usedBytes(g.dir)
    }
  }
  AppCard(modifier = Modifier.padding(top = 12.dp), color = p.successBg, radius = Dim.R28) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      IconTile(Ic.Check, Tone.Success, 48.dp, 15.dp)
      Spacer(Modifier.width(14.dp))
      Column(Modifier.weight(1f)) {
        T("导入好了", 16, p.success, FontWeight.SemiBold)
        val i = info
        if (i != null) {
          if (i.first.isNotEmpty()) T(i.first, 12, p.text2, lineHeight = 17, modifier = Modifier.padding(top = 3.dp))
          T("占 " + VmStore.sizeText(i.second), 12, p.text2, mono = true, modifier = Modifier.padding(top = 2.dp))
        }
      }
    }
    Spacer(Modifier.height(16.dp))
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
      PillButton("再导入一个", { GsiUi.clear() }, Modifier.weight(1f), PillKind.Secondary, height = 48.dp)
      PillButton("完成", { AppState.back() }, Modifier.weight(1f), PillKind.Primary, height = 48.dp)
    }
  }
}
