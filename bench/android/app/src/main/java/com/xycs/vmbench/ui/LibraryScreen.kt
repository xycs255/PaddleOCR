package com.xycs.vmbench

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// 系统库（样稿 S17，导航页）：内置的 Android 14 原版 + 导入的各个 GSI + 内核入口。
// 大小、导入的列表都在后台线程算（目录要走一遍），算好之前先显示「—」；随引擎变的（下载进度、在用台数）放在 LiveTick 里。

internal class GsiEntry(val id: String, val title: String, val info: String, val bytes: Long, val users: Int, val snaps: Int)

private class LibData(val imageBytes: Long, val gsis: List<GsiEntry>)

/** 后台线程调：系统镜像和每个导入系统占多大、几台在用 */
private fun loadLib(): LibData {
  val img = store.image.usedBytes()
  val list = store.gsis().map { g -> GsiEntry(g.id(), g.title(), g.info(), VmStore.usedBytes(g.dir), store.usersOf(g), store.snapshotsOf(g)) }
  return LibData(img, list)
}

@Composable
fun LibraryScreen() {
  AppPage(
    header = {
      TopHeader("系统库", trailing = {
        CircleIconButton(Ic.Download, "导入", {
          // 从系统库进去的没有「导入完回调」，别沿用上次新建页留下的
          GsiImportFlow.onDone = null
          AppState.go(Route.ImportGsi)
        }, 44.dp)
      })
    },
    reserveNav = true,
  ) {
    item("lib") { LibraryBody() }
  }
}

@Composable
private fun LibraryBody() {
  val p = LocalPal.current
  var rev by remember { mutableIntStateOf(0) }
  // 和内核页同一个判断：APK 里带着 kernelsu.ko 才算带 KernelSU
  val hasKsu = remember { BootLoader.canPatch(store.ctx, VmConfig.ROOT_OFFICIAL) }
  val argCount = remember { engine.extraArgs().split(Regex("\\s+")).count { it.isNotEmpty() } }
  Column(Modifier.fillMaxWidth()) { LiveTick {
    val ready = store.image.ready()
    val data by produceState<LibData?>(null, rev, engine.downloading, engine.importingSys, engine.gsi.doneId, ready) {
      value = withContext(Dispatchers.IO) { loadLib() }
    }
    val d = data
    val gsis = d?.gsis ?: emptyList()
    SectionTitle("系统", "${1 + gsis.size} 个", "新建虚拟手机时从这里选")
    StockCard(ready, d?.imageBytes, store.list().count { !it.isGsi() }) {
      AppState.choose("Android 14 原版", listOf("重新下载"), -1) { redownloadImageConfirm(d?.imageBytes ?: 0L) }
    }
    for (g in gsis) {
      GsiCard(g) {
        AppState.choose(g.title, listOf("删除"), -1) { confirmDeleteGsi(g) { rev++ } }
      }
    }
    DownloadSystemCard(Modifier.padding(top = 10.dp))
    // 导入 GSI（Beta）：正在导入时换成进度提示，点进去看
    DashedCard(onClick = {
      GsiImportFlow.onDone = null
      AppState.go(Route.ImportGsi)
    }, modifier = Modifier.padding(top = 10.dp)) {
      Box(Modifier.size(44.dp).clip(CircleShape).background(p.accentSoft), contentAlignment = Alignment.Center) {
        AppIcon(Ic.Plus, null, p.accentText, 22.dp)
      }
      Spacer(Modifier.width(14.dp))
      Column(Modifier.weight(1f)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          T(if (engine.importingSys) "正在导入" else "导入 GSI", 15, p.accentText, FontWeight.SemiBold, maxLines = 1)
          Spacer(Modifier.width(8.dp))
          Badge("Beta")
        }
        T(if (engine.importingSys) "点这里看进度" else ".img / .img.xz / .zip / .gz · arm64", 12, p.text2, modifier = Modifier.padding(top = 2.dp))
      }
      AppIcon(Ic.Chevron, null, p.text3, 18.dp)
    }

    SectionTitle("内核")
    AppCard(radius = Dim.R24, padding = androidx.compose.foundation.layout.PaddingValues(start = 18.dp, top = 16.dp, end = 16.dp, bottom = 16.dp),
      onClick = { AppState.go(Route.Kernel) }) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        IconTile(Ic.Chip, Tone.Neutral, 44.dp, 14.dp)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
          KernelTitle(kernelVersionText(), 15)
          T((if (hasKsu) "带 KernelSU" else "不带 KernelSU") + " · 启动参数 $argCount 项", 12, p.text2, modifier = Modifier.padding(top = 2.dp))
        }
        Spacer(Modifier.width(10.dp))
        T("内置", 13, p.text2, maxLines = 1)
        Spacer(Modifier.width(6.dp))
        AppIcon(Ic.Chevron, null, p.text3, 18.dp)
      }
    }
  } }
}

/** 内置的 Android 14 原版：状态、大小、几台在用；没下载就能下载，下载中显示进度 */
@Composable
private fun StockCard(ready: Boolean, bytes: Long?, users: Int, onMore: () -> Unit) {
  val p = LocalPal.current
  val e = engine
  AppCard {
    Row(verticalAlignment = Alignment.CenterVertically) {
      IconTile(Ic.Database, Tone.Accent, 48.dp, 15.dp)
      Spacer(Modifier.width(14.dp))
      Column(Modifier.weight(1f)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          T("Android 14 原版", 16, p.text, FontWeight.SemiBold, maxLines = 1, modifier = Modifier.weight(1f, fill = false))
          Spacer(Modifier.width(8.dp))
          Badge("推荐", Tone.Success)
        }
        T("官方模拟器镜像 · API 34", 12, p.text2, modifier = Modifier.padding(top = 3.dp))
      }
      CircleIconButton(Ic.MoreV, "Android 14 原版的更多操作", onMore, 44.dp, Color.Transparent, p.text2)
    }
    Spacer(Modifier.height(14.dp))
    val downloading = e.downloading
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      if (ready) {
        val (n, u) = if (bytes != null) sizeParts(bytes) else ("—" to "")
        MetricTile("大小", n, if (u.isEmpty()) null else " $u", variant = TileVariant.Inset, modifier = Modifier.weight(1f).fillMaxHeight())
      } else {
        MetricTile("下载大小", (AndroidImage.ZIP_SIZE / 1000000).toString(), " MB", variant = TileVariant.Inset, modifier = Modifier.weight(1f).fillMaxHeight())
      }
      when {
        ready && downloading -> StatusStat("状态", "更新中", Tone.Accent, Modifier.weight(1f).fillMaxHeight())
        ready -> StatusStat("状态", "已下载", Tone.Success, Modifier.weight(1f).fillMaxHeight())
        downloading -> StatusStat("状态", "下载中", Tone.Accent, Modifier.weight(1f).fillMaxHeight())
        else -> StatusStat("状态", "未下载", Tone.Warn, Modifier.weight(1f).fillMaxHeight())
      }
      MetricTile("在用", users.toString(), " 台", variant = TileVariant.Inset, modifier = Modifier.weight(1f).fillMaxHeight())
    }
    if (downloading) {
      Spacer(Modifier.height(14.dp))
      Row(verticalAlignment = Alignment.CenterVertically) {
        T(dlText(), 12, p.text2, mono = true, lineHeight = 17, modifier = Modifier.weight(1f))
        Spacer(Modifier.width(8.dp))
        if (e.canPause()) ChipButton("暂停", { e.pauseDownload() })
      }
      Spacer(Modifier.height(4.dp))
      ProgressBar(if (e.dlTotal > 0) e.dlDone.toFloat() / e.dlTotal else null, desc = "系统镜像下载进度")
    } else if (store.image.pending()) {
      Spacer(Modifier.height(14.dp))
      Callout("新的镜像已经下好，虚拟机关机后自动换上", Tone.Accent, Ic.Info, CalloutStyle.Strip)
    } else if (!ready || e.dlDone > 0) {
      val err = e.dlError
      val paused = err == DownloadRetry.PAUSED
      if (err != null) {
        Spacer(Modifier.height(14.dp))
        Callout(
          if (!paused) err else if (ready) "重新下载暂停了，现在用的还是旧镜像" else "下载暂停了，点「继续下载」接着下",
          if (paused) Tone.Warn else Tone.Danger, Ic.Warn, CalloutStyle.Strip,
        )
      }
      Spacer(Modifier.height(14.dp))
      val have = e.dlDone
      PillButton(if (have > 0) "继续下载 · 已下 ${VmStore.sizeText(have)}" else "下载", { e.install() }, Modifier.fillMaxWidth(), PillKind.Primary, Ic.Download, height = 48.dp)
    }
  }
}

/** 导入的系统：名字和说明用导入时记下的，大小、在用台数来自文件和各台的设置 */
@Composable
private fun GsiCard(g: GsiEntry, onMore: () -> Unit) {
  val p = LocalPal.current
  AppCard(modifier = Modifier.padding(top = 10.dp)) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      Box(Modifier.size(48.dp).clip(RoundedCornerShape(15.dp)).background(p.card2), contentAlignment = Alignment.Center) {
        AppIcon(Ic.Database, null, Color(0xFF4CB5C9), 24.dp)
      }
      Spacer(Modifier.width(14.dp))
      Column(Modifier.weight(1f)) {
        T(g.title, 16, p.text, FontWeight.SemiBold, maxLines = 2)
        if (g.info.isNotEmpty()) T(g.info, 12, p.text2, lineHeight = 17, modifier = Modifier.padding(top = 3.dp))
      }
      CircleIconButton(Ic.MoreV, "${g.title}的更多操作", onMore, 44.dp, Color.Transparent, p.text2)
    }
    Spacer(Modifier.height(14.dp))
    val (n, u) = sizeParts(g.bytes)
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      MetricTile("大小", n, " $u", variant = TileVariant.Inset, modifier = Modifier.weight(1f).fillMaxHeight())
      StatusStat("状态", "已导入", Tone.Success, Modifier.weight(1f).fillMaxHeight())
      MetricTile("在用", g.users.toString(), " 台", variant = TileVariant.Inset, modifier = Modifier.weight(1f).fillMaxHeight())
    }
  }
}

/** 「状态」小块：小圆点 + 文字，颜色表示状态（样稿 S17） */
@Composable
private fun StatusStat(label: String, text: String, tone: Tone, modifier: Modifier = Modifier) {
  val p = LocalPal.current
  Column(
    modifier.clip(RoundedCornerShape(Dim.R16)).background(p.card2).padding(horizontal = 12.dp, vertical = 10.dp),
    verticalArrangement = Arrangement.spacedBy(2.dp),
  ) {
    T(label, 11, p.text2, maxLines = 1)
    Row(verticalAlignment = Alignment.CenterVertically) {
      Box(Modifier.size(7.dp).clip(CircleShape).background(tone.fg(p)))
      Spacer(Modifier.width(6.dp))
      T(text, 15, tone.fg(p), FontWeight.Medium, maxLines = 1)
    }
  }
}

/** 删除导入的系统：开着虚拟机时不让删；有几台在用要说清楚（删了它们就开不了机）。在用台数用列表里已经算好的，查找和删文件都在后台做 */
internal fun confirmDeleteGsi(entry: GsiEntry, done: () -> Unit) {
  val id = entry.id
  val title = entry.title
  fun refuse(): Boolean {
    // 复制、恢复快照、导入备份做到一半时可能正要用它
    val why = when {
      engine.running() || engine.busy -> "先关机再删除"
      engine.job != null -> "正在${engine.job}，等它做完再删"
      else -> return false
    }
    AppState.host.toast(why)
    return true
  }
  if (refuse()) return
  val n = entry.users
  AppState.confirm("删除「$title」？",
    (if (n > 0) "有 $n 台虚拟手机在用它，删了它们就开不了机。重新导入同一个系统能接着用，数据还在。" else "没有虚拟手机在用它。") +
      if (entry.snaps > 0) "还有 ${entry.snaps} 份快照用它：删了以后要重新导入同一个系统才能恢复。" else "",
    "删除", danger = true) {
    if (refuse()) return@confirm
    Thread({
      store.deleteGsi(id)
      store.relinkGsis()  // 同一个系统导入过两份的，直接改用另一份
      android.os.Handler(android.os.Looper.getMainLooper()).post {
        if (engine.gsi.doneId == id) engine.gsi.clearDone()
        AppState.refresh()
        done()
      }
    }, "gsi-delete").start()
  }
}

/** 重新下载系统镜像（系统库的更多操作、存储页都从这里进）：进「准备」页重新下，新的全好了才换掉现在的。bytes = 现在占的大小 */
internal fun redownloadImageConfirm(bytes: Long) {
  if (engine.downloading || engine.gsi.active) {
    AppState.host.toast("正在下载，等一下")
    return
  }
  if (store.image.pending()) {
    AppState.host.toast("新的已经下好了，虚拟机关机后自动换上")
    return
  }
  val mb = AndroidImage.ZIP_SIZE / 1000000
  val go = {
    // 上次断网 / 暂停留下的不清掉，准备页不会自己开始下
    engine.dlError = null
    Setup.beginDownloadOnly()
    AppState.go(Route.Preparing)
  }
  val free = engine.imageFree()
  val have = store.image.downloaded()
  val short = VmEngine.imageSpace(free, have)
  when {
    short == null -> AppState.confirm(
      "重新下载系统镜像？",
      "要下 $mb MB，下载期间手机上会多占约 ${VmStore.sizeText(VmEngine.imageNeed(have))}。现在的镜像照常能用，新的全下好才换上" +
        (if (engine.running()) "（虚拟机开着，等它关机再换）" else "") + "。各台的 /data 不动。",
      "重新下载", onYes = go,
    )
    // 空间放不下两份：只能先删旧的，说清楚后果
    bytes > 0 && VmEngine.imageSpace(free + bytes, 0) == null -> {
      if (engine.running() || engine.busy) {
        AppState.host.toast("$short。要先删掉旧的才够，请先关机")
        return
      }
      AppState.confirm(
        "空间不够，先删旧的再下？",
        "$short。先删掉现在的镜像（约 ${VmStore.sizeText(bytes)}）就够了，但下好之前所有虚拟手机都开不了机，断网了也开不了。各台的 /data 不动。",
        "删掉再下", danger = true,
      ) {
        if (engine.running() || engine.busy) {
          AppState.host.toast("先关机")
          return@confirm
        }
        Thread({
          store.image.deleteAll()
          android.os.Handler(android.os.Looper.getMainLooper()).post { go() }
        }, "image-reset").start()
      }
    }
    else -> AppState.host.toast(short)
  }
}
