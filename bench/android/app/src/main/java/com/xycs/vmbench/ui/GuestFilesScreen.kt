package com.xycs.vmbench

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

// 虚拟机文件（样稿 GFiles）：看虚拟机内部存储里的目录，点文件夹进去，勾文件（或文件夹）保存到本机。
// 目录每次进去现读（GuestFiles.listScript），不缓存：虚拟机里随时在变。

/** 读一个目录的结果：why 不为空 = 没读成；两个都空 = 正在读 */
private class Listed(val got: GuestFiles.Listing?, val why: String?)

private class Place(val name: Int, val icon: ImageVector, val path: String)

/** 顶上那一排：常用的几个目录，最后是整个内部存储 */
private fun places(): List<Place> {
  val r = GuestFiles.root
  return listOf(
    Place(R.string.phone_dir_download, Ic.Download, GuestFiles.downloadDir()), Place(R.string.phone_dir_camera, Ic.Camera, "$r/DCIM"), Place(R.string.phone_dir_picture, Ic.Image, "$r/Pictures"),
    Place(R.string.phone_dir_video, Ic.Video, "$r/Movies"), Place(R.string.phone_dir_music, Ic.Music, "$r/Music"), Place(R.string.phone_dir_doc, Ic.Document, "$r/Documents"), Place(R.string.phone_dir_all, Ic.Database, r),
  )
}

@Composable
fun GuestFilesScreen(c: VmConfig) {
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
  PageBack(enabled = trail.isNotEmpty(), onBack = back)
  SubPage(
    stringResource(R.string.phone_guest_files), who = c.name, onBack = back, actions = { RoundButton(Ic.Refresh, stringResource(R.string.phone_dir_refresh), { again++ }) },
    bottom = { FetchBar(picked) }, listState = scroll,
  ) {
    item("places") { Places(dir, enter) }
    item("path") { PathLine(dir, enter) }
    val got = now.got
    if (got == null) {
      item("wait") {
        val why = now.why
        if (why == null) NoteText(stringResource(R.string.phone_dir_reading), Modifier.padding(top = 24.dp), center = true)
        else EmptyState(Ic.Folder, why) { SmallButton(stringResource(R.string.phone_clip_retry), { again++ }) }
      }
      return@SubPage
    }
    if (got.items.isEmpty()) item("none") { EmptyState(Ic.Folder, stringResource(R.string.phone_dir_empty)) }
    // 一组里分行放进列表，几千个文件也只画看得见的；首尾各留一段圆角
    itemsIndexed(got.items, key = { _, f -> f.path }) { i, f ->
      val on = picked.any { it.path == f.path }
      val flip = { if (on) picked.removeAll { it.path == f.path } else picked.add(f) }
      Column(Modifier.joined(i == 0, i == got.items.lastIndex)) { FileRow(f, on, { if (f.dir()) enter(f.path) else flip() }, { flip() }) }
    }
    if (got.truncated) item("more") { NoteText(stringResource(R.string.phone_dir_cut)) }
  }
}

/** 连着的几行画成一张卡：和上一行贴住（去掉列表那 12 的空），只有首尾是圆角 */
@Composable
private fun Modifier.joined(first: Boolean, last: Boolean): Modifier {
  val p = LocalPal.current
  val r = Dim.RCard
  val shape = RoundedCornerShape(if (first) r else 0.dp, if (first) r else 0.dp, if (last) r else 0.dp, if (last) r else 0.dp)
  return (if (first) this else layout { m, c ->
    val b = m.measure(c)
    val up = Dim.Gap.roundToPx()
    layout(b.width, b.height - up) { b.place(0, -up) }
  }).fillMaxWidth().clip(shape).background(p.glass).padding(top = if (first) 6.dp else 0.dp, bottom = if (last) 6.dp else 0.dp)
}

/** 横着一排目录，选中的白底蓝字；一行放不下能左右滑 */
@Composable
private fun Places(dir: String, enter: (String) -> Unit) {
  val p = LocalPal.current
  BoxWithConstraints(Modifier.fillMaxWidth().glass().padding(6.dp)) {
    val l = places()
    val w = maxOf((maxWidth / l.size), (if (Words.zh()) 48.dp else 74.dp) * LocalDensity.current.fontScale)
    Row(Modifier.horizontalScroll(rememberScrollState()).selectableGroup()) {
      for (x in l) {
        val on = dir == GuestShell.raw(x.path)
        Column(
          Modifier.width(w).clip(RoundedCornerShape(18.dp)).then(if (on) Modifier.background(p.thumb) else Modifier).tap({ enter(GuestShell.raw(x.path)) }, role = Role.Tab, ring = 18.dp).semantics { selected = on }
            .heightIn(min = 62.dp).padding(horizontal = 2.dp, vertical = 6.dp),
          horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
        ) {
          AppIcon(x.icon, null, if (on) p.thumbText else p.ink, 21.dp)
          Txt(stringResource(x.name), Ty.Tiny, if (on) p.thumbText else p.ink, align = TextAlign.Center, maxLines = 1)
        }
      }
    }
  }
}

private val PATH = Ts(14, 20, FontWeight.Medium)

/** 「内部存储 › Download」+ 上一级 */
@Composable
private fun PathLine(dir: String, enter: (String) -> Unit) {
  val root = GuestShell.raw(GuestFiles.root)
  val inside = dir.startsWith("$root/")
  val name = stringResource(R.string.phone_dir_root)
  Row(Modifier.fillMaxWidth().heightIn(min = Dim.Touch).padding(start = 8.dp), verticalAlignment = Alignment.CenterVertically) {
    val path = if (dir == root || inside) listOf(name) + GuestShell.show(dir.removePrefix(root)).split('/').filter { it.isNotEmpty() } else listOf(GuestShell.show(dir))
    BasicText(buildAnnotatedString {
      if (path.size > 1) withStyle(SpanStyle(color = LocalPal.current.grey, fontWeight = FontWeight.Normal)) { append(path.dropLast(1).joinToString("") { "$it › " }) }
      append(path.last())
    }, Modifier.weight(1f), style = PATH.style(LocalPal.current.ink))
    if (inside) Row(
      Modifier.heightIn(min = Dim.Touch).tap({ enter(dir.substring(0, dir.lastIndexOf('/'))) }, area = true).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
      AppIcon(Ic.UpTo, null, LocalPal.current.accentText, 16.dp)
      Txt(stringResource(R.string.phone_dir_up), PATH, LocalPal.current.accentText)
    }
  }
}

/** 在后台线程调 */
private fun readDir(c: VmConfig, dir: String): Listed {
  if (!engine.isRunning(c)) return Listed(null, Words.get(R.string.phone_off))
  engine.guestBusy()?.let { return Listed(null, said(it)) }
  return try {
    val r = engine.guest.run(GuestFiles.listScript(dir), 60_000)
    when (r.rc) {
      0 -> Listed(GuestFiles.parse(dir, r.out), null)
      3 -> Listed(null, Words.get(R.string.phone_dir_gone))
      else -> Listed(null, transferText(GuestFiles.why(r.rc, r.errText(), false)))
    }
  } catch (e: IOException) {
    Listed(null, e.message?.let { said(it, R.string.phone_dir_bad) } ?: Words.get(R.string.phone_dir_bad))
  }
}

/** 点一行：文件夹是进去，文件是勾上；右边的圈两种都能勾 */
@Composable
private fun FileRow(f: GuestFiles.Entry, on: Boolean, onOpen: () -> Unit, onPick: () -> Unit) {
  val ok = f.dir() || f.file()
  val size = if (f.dir()) stringResource(R.string.phone_file_dir) else if (ok) sizeWords(f.size) else stringResource(R.string.phone_file_odd)
  val name = shortName(f.name.replace(Regex("\\p{Cntrl}"), "␣"))
  CompositionLocalProvider(LocalRowInset provides 16.dp) {
    GlassRow(
      name, if (on) Modifier.background(LocalPal.current.accentWash) else Modifier, sub = if (f.time > 0) stringResource(R.string.base_dot, size, clock(f.time)) else size,
      lead = { TileBox(tileOf(f), 40.dp) }, enabled = ok, onClick = onOpen, end = if (ok) ({ PickMark(name, on, onPick) }) else ({}),
    )
  }
}

/** 圆的勾选框，点击区 44 */
@Composable
private fun PickMark(name: String, on: Boolean, onPick: () -> Unit) {
  val say = stringResource(R.string.phone_file_pick, name)
  Box(
    Modifier.offset(x = 10.dp).size(Dim.Touch).tap(onPick, true, Role.Checkbox).semantics {
      contentDescription = say
      selected = on
    },
    contentAlignment = Alignment.Center,
  ) { CheckDot(on) }
}

private fun tileOf(f: GuestFiles.Entry): Tile = if (f.dir()) Tile(Ic.Folder, TileColor.Blue) else when (Transfers.mimeOf(f.name).substringBefore('/')) {
  "image" -> Tile(Ic.Image, TileColor.Teal)
  "video" -> Tile(Ic.Video, TileColor.Pink)
  "audio" -> Tile(Ic.Music, TileColor.Purple)
  else -> if (f.name.endsWith(".apk", true)) Tile(Ic.Install, TileColor.Green) else Tile(Ic.Document, TileColor.Grey)
}

/** 底下固定的：几项、多大、放到哪；有文件夹时写明会变成 .tar */
@Composable
private fun FetchBar(picked: MutableList<GuestFiles.Entry>) {
  val dirs = picked.count { it.dir() }
  val size = picked.sumOf { if (it.dir()) 0L else it.size }
  MainButton(
    if (picked.isEmpty()) stringResource(R.string.phone_fetch_none) else if (dirs > 0) stringResource(R.string.phone_fetch_n, picked.size) else stringResource(R.string.phone_fetch_size, picked.size, sizeWords(size)),
    { fetchPicked(picked.toList()) }, Modifier.fillMaxWidth(), enabled = picked.isNotEmpty(),
  )
  NoteText(
    if (dirs > 0) stringResource(R.string.phone_fetch_tar) else if (Transfers.canSaveDirect()) stringResource(R.string.phone_fetch_to, Transfers.PHONE_DIR) else stringResource(R.string.phone_fetch_one), center = true,
  )
}

private fun fetchPicked(l: List<GuestFiles.Entry>) {
  if (refuseGuest()) return
  if (Transfers.canSaveDirect()) {
    if (Transfers.fetch(engine, l)) AppState.back()  // 回传输页看进度
  } else if (l.size > 1) {
    AppState.host.toast(Words.get(R.string.phone_fetch_one))
  } else {
    AppState.host.createDoc(GuestFiles.phoneName(l[0])) { uri -> if (Transfers.fetch(engine, l, uri)) AppState.back() }
  }
}
