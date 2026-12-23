package com.xycs.vmbench

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// 从虚拟机取回：看虚拟机内部存储里的目录，点文件夹进去，勾文件（或文件夹）取回手机。
// 目录每次进去现读（GuestFiles.listScript），不缓存：虚拟机里随时在变。

/** 读一个目录的结果：why 不为空 = 没读成；两个都空 = 正在读 */
private class Listed(val got: GuestFiles.Listing?, val why: String?)

@Composable
fun GuestFilesScreen(c: VmConfig) {
  val p = LocalPal.current
  var dir by remember { mutableStateOf(GuestShell.raw(GuestFiles.downloadDir())) }
  val trail = remember { mutableStateListOf<String>() }  // 从哪些目录进来的：返回键先退目录
  var again by remember { mutableIntStateOf(0) }
  var now by remember { mutableStateOf(Listed(null, null)) }
  val picked = remember { mutableStateListOf<GuestFiles.Entry>() }
  val scroll = rememberLazyListState()
  LaunchedEffect(dir, again) {
    picked.clear()
    now = Listed(null, null)
    val r = withContext(Dispatchers.IO) { readDir(c, dir) }
    now = r
    scroll.scrollToItem(0)
  }
  val enter = { to: String ->
    if (to != dir) {
      trail.add(dir)
      dir = to
    }
  }
  val back: () -> Unit = {
    if (trail.isEmpty()) AppState.back() else dir = trail.removeAt(trail.lastIndex)
  }
  BackHandler(enabled = trail.isNotEmpty(), onBack = back)
  AppPage(
    header = {
      Column {
        BackHeader("从虚拟机取回", onBack = back) { CircleIconButton(Ic.Refresh, "重新读", { again++ }, iconSize = 20.dp) }
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = Dim.Gutter), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          for ((name, path) in GuestFiles.shortcuts()) FilterChipBtn(name, dir == GuestShell.raw(path), { enter(GuestShell.raw(path)) })
        }
        Row(Modifier.fillMaxWidth().padding(start = Dim.TextGutter, end = Dim.Gutter).heightIn(min = Dim.Touch), verticalAlignment = Alignment.CenterVertically) {
          T(GuestShell.show(dir), 12, p.text2, mono = true, maxLines = 2, modifier = Modifier.weight(1f))
          if (dir != GuestShell.raw(GuestFiles.root) && dir.startsWith(GuestShell.raw(GuestFiles.root) + "/"))
            LinkButton("上一级", { enter(dir.substring(0, dir.lastIndexOf('/'))) }, Ic.Up, size = 13)
        }
      }
    },
    bottomBar = { FetchBar(picked) },
    listState = scroll,
  ) {
    val got = now.got
    if (got == null) {
      item("wait") { Hint(now.why ?: "正在读……", if (now.why != null) "再试一次" to { again++ } else null) }
      return@AppPage
    }
    if (got.items.isEmpty()) item("none") { Hint("这个文件夹是空的", null) }
    itemsIndexed(got.items, key = { _, f -> f.path }) { i, f ->
      val on = picked.any { it.path == f.path }
      val flip = { if (on) picked.removeAll { it.path == f.path } else picked.add(f) }
      FileRow(f, on, i == 0, i == got.items.lastIndex, { if (f.dir()) enter(f.path) else flip() }, { flip() })
    }
    if (got.truncated) item("more") {
      T("东西太多，只列出了一部分", 12, p.text3, modifier = Modifier.fillMaxWidth().padding(top = 10.dp), align = TextAlign.Center)
    }
  }
}

/** 在后台线程调 */
private fun readDir(c: VmConfig, dir: String): Listed {
  if (!engine.isRunning(c)) return Listed(null, "这台没开着")
  engine.guestBusy()?.let { return Listed(null, it) }
  return try {
    val r = engine.guest.run(GuestFiles.listScript(dir), 60_000)
    when (r.rc) {
      0 -> Listed(GuestFiles.parse(dir, r.out), null)
      3 -> Listed(null, "虚拟机里没有这个文件夹")
      else -> Listed(null, GuestFiles.why(r.rc, r.errText(), false))
    }
  } catch (e: IOException) {
    Listed(null, e.message ?: "没读成")
  }
}

@Composable
private fun Hint(text: String, action: Pair<String, () -> Unit>?) {
  AppCard(radius = Dim.R24) {
    T(text, 14, LocalPal.current.text2, modifier = Modifier.fillMaxWidth(), align = TextAlign.Center, lineHeight = 22)
    if (action != null) ChipButton(action.first, action.second, modifier = Modifier.align(Alignment.CenterHorizontally).padding(top = 8.dp))
  }
}

/** 点一行：文件夹是进去，文件是勾上；右边的圈两种都能勾 */
@Composable
private fun FileRow(f: GuestFiles.Entry, on: Boolean, first: Boolean, last: Boolean, onOpen: () -> Unit, onPick: () -> Unit) {
  val p = LocalPal.current
  val ok = f.dir() || f.file()
  val shape = RoundedCornerShape(if (first) Dim.R24 else 0.dp, if (first) Dim.R24 else 0.dp, if (last) Dim.R24 else 0.dp, if (last) Dim.R24 else 0.dp)
  Row(
    Modifier.padding(horizontal = Dim.Gutter).fillMaxWidth().heightIn(min = 60.dp).clip(shape).background(p.card)
      .tap(if (ok) onOpen else null, true, Role.Button).then(if (ok) Modifier else Modifier.alpha(0.5f))
      .padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    IconTile(if (f.dir()) Ic.Folder else iconOf(f.name), if (f.dir()) Tone.Warn else Tone.Neutral, 36.dp, 12.dp)
    Spacer(Modifier.width(12.dp))
    Column(Modifier.weight(1f)) {
      T(shortName(f.name.replace(Regex("\\p{Cntrl}"), "␣")), 14, p.text, FontWeight.Medium, maxLines = 2, lineHeight = 19)
      val size = if (f.dir()) "文件夹" else if (ok) sizeWords(f.size) else "不是普通文件，取不了"
      T(size + (if (f.time > 0) " · " + clock(f.time) else ""), 12, p.text2, maxLines = 1, lineHeight = 16, modifier = Modifier.padding(top = 1.dp))
    }
    if (ok) Box(
      Modifier.size(Dim.Touch).tap(onPick, true, Role.Checkbox).semantics {
        contentDescription = "选中 ${f.name}"
        selected = on
      },
      contentAlignment = Alignment.Center,
    ) {
      Box(
        Modifier.size(24.dp).clip(CircleShape).background(if (on) p.accent else p.card).border(2.dp, if (on) p.accent else p.dashed, CircleShape),
        contentAlignment = Alignment.Center,
      ) { if (on) AppIcon(Ic.Check, null, p.onAccent, 16.dp) }
    }
  }
}

private fun iconOf(name: String) = when (Transfers.mimeOf(name).substringBefore('/')) {
  "image" -> Ic.Image
  "video" -> Ic.Record
  "audio" -> Ic.Speaker
  else -> if (name.endsWith(".apk", true)) Ic.Apk else Ic.Document
}

/** 底栏：取回几个、放到哪；有文件夹时说清楚会变成 .tar */
@Composable
private fun FetchBar(picked: MutableList<GuestFiles.Entry>) {
  val p = LocalPal.current
  Column(Modifier.padding(start = Dim.Gutter, end = Dim.Gutter, top = 8.dp, bottom = 10.dp)) {
    val dirs = picked.count { it.dir() }
    val note = when {
      dirs > 0 -> "文件夹会打成一个 .tar 文件，手机自带的文件管理不一定打得开"
      Transfers.canSaveDirect() -> "存到手机的 Download/${Transfers.PHONE_DIR}"
      else -> "安卓 10 以下要自己选存哪，一次只能取一个"
    }
    T(note, 12, p.text2, modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp), align = TextAlign.Center, lineHeight = 17)
    val size = picked.sumOf { if (it.dir()) 0L else it.size }
    PillButton(
      if (picked.isEmpty()) "勾上要取回的" else "取回 ${picked.size} 个" + (if (dirs == 0) "（${sizeWords(size)}）" else ""),
      { fetchPicked(picked.toList()) }, Modifier.fillMaxWidth(), icon = Ic.Download, enabled = picked.isNotEmpty(),
    )
  }
}

private fun fetchPicked(l: List<GuestFiles.Entry>) {
  if (refuseGuest()) return
  if (Transfers.canSaveDirect()) {
    if (Transfers.fetch(engine, l)) AppState.back()  // 回传输页看进度
  } else if (l.size > 1) {
    AppState.host.toast("安卓 10 以下一次只能取一个")
  } else {
    AppState.host.createDoc(GuestFiles.phoneName(l[0])) { uri -> if (Transfers.fetch(engine, l, uri)) AppState.back() }
  }
}
