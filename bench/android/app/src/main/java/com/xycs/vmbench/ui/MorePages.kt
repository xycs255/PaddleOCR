package com.xycs.vmbench

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import java.io.File
import java.io.RandomAccessFile
import java.util.Locale

// ---------------- 日志和终端 ----------------

/** 读文件最后 maxBytes 字节，按行 */
fun tailLines(f: File, maxBytes: Long = 400_000): List<String> {
  if (!f.exists()) return emptyList()
  return try {
    RandomAccessFile(f, "r").use { r ->
      val from = maxOf(0, r.length() - maxBytes)
      val b = ByteArray((r.length() - from).toInt())
      r.seek(from)
      r.readFully(b)
      String(b, Charsets.UTF_8).split('\n')
    }
  } catch (e: Exception) {
    listOf("（读不了：${e.message}）")
  }
}

/** 日志页的后台活（做摘要、存文件）正在跑：按钮先变灰，免得连点 */
private var logBusy by mutableStateOf(false)

/** 在后台线程做 work，做完回界面线程调 done；出错就提示 */
private fun <T> logJob(work: () -> T, done: (T) -> Unit) {
  if (logBusy) return
  logBusy = true
  Thread({
    var r: Result<T>
    try {
      r = Result.success(work())
    } catch (e: Throwable) {
      r = Result.failure(e)
    }
    android.os.Handler(android.os.Looper.getMainLooper()).post {
      logBusy = false
      r.onSuccess(done).onFailure { AppState.host.toast("没做成：${it.message ?: it.javaClass.simpleName}") }
    }
  }, "log-job").start()
}

private fun stamp() = java.text.SimpleDateFormat("MMdd-HHmm", Locale.ROOT).format(java.util.Date())

/** 「摘要 + 分隔线 + 完整日志（最后约 40MB）」存到 Download（在后台线程调），返回文件的 Uri */
private fun saveLogFile(c: VmConfig): Pair<android.net.Uri?, String> {
  val name = "vm-日志-${c.id}-${stamp()}.txt"
  val digest = engine.digestNow(c)
  val uri = AppState.host.saveFile(name) { o ->
    o.write(digest.toByteArray(Charsets.UTF_8))
    o.write("\n\n==================== 以下是完整日志 ====================\n\n".toByteArray(Charsets.UTF_8))
    engine.writeFullLog(c, o)
  }
  return uri to name
}

/** 「复制摘要」「存成文件」「分享文件」三个小按钮（日志页标签行上面） */
@Composable
private fun LogExportRow(c: VmConfig) {
  val busy = logBusy
  Row(Modifier.padding(horizontal = 12.dp).padding(bottom = 10.dp).horizontalScroll(rememberScrollState()),
    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    SmallBtn("复制摘要", { logJob({ engine.digestNow(c) }) { AppState.host.copy(it) } }, enabled = !busy)
    SmallBtn("存成文件", {
      logJob({ saveLogFile(c) }) { (uri, name) -> if (uri != null) AppState.host.toast("已存到 Download：$name") }
    }, enabled = !busy)
    SmallBtn("分享文件", {
      logJob({ saveLogFile(c) }) { (uri, _) -> if (uri != null) AppState.host.shareFile(uri, "分享日志文件") }
    }, enabled = !busy)
  }
}

@Composable
fun LogLine(s: String) {
  val pal = LocalPal.current
  val err = VmEngine.ERR_LINE.matcher(s).find()
  Text(s, fontSize = 11.sp, lineHeight = 15.sp, fontFamily = FontFamily.Monospace,
    color = if (err) Color(0xFFFF8A80) else if (s.startsWith("$ ")) Color(0xFF8DB8FF) else pal.termText,
    modifier = Modifier.fillMaxWidth().background(pal.term).padding(horizontal = 12.dp, vertical = 1.dp))
}

@Composable
fun LogPage(c: VmConfig) {
  val pal = LocalPal.current
  val t = AppState.tick
  val e = engine
  val mine = e.current?.id == c.id
  var tab by remember { mutableIntStateOf(0) }
  var cmd by remember { mutableStateOf("") }
  val state = rememberLazyListState()
  val lines: List<String> = when {
    tab == 1 || tab == 3 -> emptyList()
    tab == 2 -> if (mine) e.errorLines() else tailLines(File(c.logs(), "last.log")).filter { VmEngine.ERR_LINE.matcher(it).find() }
    mine -> e.lines()
    else -> tailLines(File(c.logs(), "last.log")).takeLast(6000)
  }
  val fails = remember(t) { VmEngine.failedLogs(c) }
  val digests = remember(t) { VmEngine.bootDigests(c) }
  // 新日志来了跟到最下面（已经在最下面时）
  LaunchedEffect(lines.size, tab) {
    if (lines.isNotEmpty() && (tab == 0 || tab == 2)) {
      val last = state.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
      if (last >= state.layoutInfo.totalItemsCount - 4 || state.firstVisibleItemIndex == 0) state.scrollToItem(lines.size + 2)
    }
  }
  val text = { if (mine) e.exportLog() else lines.joinToString("\n") }
  Page("日志和终端", listState = state, actions = {
    // 右上角「复制」直接复制诊断摘要（短、要紧的都在）；完整日志走「分享」或底下的「存成文件」
    TopAction(Ic.Copy, "复制摘要") { logJob({ engine.digestNow(c) }) { AppState.host.copy(it) } }
    TopAction(Ic.Share, "分享") { AppState.host.share(text(), "分享日志") }
  }, bottom = {
    // 导出按钮钉在底部：日志自动滚到最下面时，放在列表顶部的按钮会被滚出屏幕看不到
    Column(Modifier.background(pal.bg)) {
    Box(Modifier.padding(top = 8.dp)) { LogExportRow(c) }
    if (mine && e.hasConsole()) {
      Row(Modifier.background(pal.bg).padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        TextField(value = cmd, onValueChange = { cmd = it }, label = "控制台命令，比如 getprop sys.boot_completed",
          useLabelAsPlaceholder = true, singleLine = true, modifier = Modifier.weight(1f))
        Box(Modifier.padding(start = 8.dp).size(48.dp).clip(RoundedCornerShape(14.dp)).background(pal.primary)
          .clickable {
            if (cmd.isNotBlank() && e.sendCommand(cmd.trim())) cmd = ""
            tab = 0
          }, contentAlignment = Alignment.Center) {
          Icon(Ic.Send, "发送", tint = Color.White, modifier = Modifier.size(20.dp))
        }
      }
    }
    }
  }) {
    item("tabs") {
      Row(Modifier.padding(horizontal = 12.dp).padding(bottom = 10.dp).horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val errs = if (mine) e.errorCount() else -1
        for ((i, name) in listOf("全部", "开机步骤", if (errs >= 0) "出错 $errs" else "出错", "历史 ${fails.size + digests.size}").withIndex()) {
          val on = tab == i
          Text(name, fontSize = 14.sp, color = if (on) Color.White else pal.text, fontWeight = if (on) FontWeight.Medium else FontWeight.Normal,
            modifier = Modifier.clip(RoundedCornerShape(16.dp)).background(if (on) pal.primary else pal.card).clickable { tab = i }
              .padding(horizontal = 14.dp, vertical = 7.dp))
        }
      }
    }
    if (mine && !e.isRunning(c) && e.level == VmEngine.ERR && fails.isNotEmpty()) item("failed") {
      Banner("上次开机失败：${e.status.removePrefix("开机失败：")}。日志已存进「历史」", 3, "分享") {
        AppState.host.share(e.exportLog(), "分享日志")
      }
    }
    when (tab) {
      1 -> {
        if (mine) card("tl") { BootTimeline() }
        else item("tl0") { Note("这台还没在这次打开 App 后开过机。上次开机：${if (c.bootSec > 0) "${c.bootSec} 秒" else "没开完"}") }
      }
      3 -> {
        if (digests.isEmpty()) item("nod") { Note("还没有开机摘要。开机结束（开完了，或者虚拟机自己退出了）会自动存一份诊断摘要（最多 10 份）。") }
        else card("digests") {
          for (f in digests) {
            val m = Regex("boot-(\\d{4})(\\d{2})(\\d{2})-(\\d{2})(\\d{2})(\\d{2})").find(f.name)
            val title = m?.let { "开机摘要 ${it.groupValues[2]}-${it.groupValues[3]} ${it.groupValues[4]}:${it.groupValues[5]}" } ?: f.name
            ArrowRow(title, "诊断摘要，可以直接复制发出去", VmStore.sizeText(f.length()), icon = Ic.Copy) {
              AppState.go(Route.LogFile(c.id, f.path))
            }
          }
        }
        if (fails.isEmpty()) item("nof") { Note("没有开机失败的记录。开机没完成就停了会自动存一份（最多 10 份）。") }
        else card("fails") {
          for (f in fails) {
            val m = Regex("fail-(\\d{4})(\\d{2})(\\d{2})-(\\d{2})(\\d{2})(\\d{2})-s(\\d+)").find(f.name)
            val title = m?.let { "${it.groupValues[2]}-${it.groupValues[3]} ${it.groupValues[4]}:${it.groupValues[5]}" } ?: f.name
            val stage = m?.groupValues?.get(7)?.toIntOrNull()?.let { VmEngine.STAGES.getOrNull(it)?.get(1) }
            ArrowRow(title, if (stage != null) "停在「$stage」" else null, VmStore.sizeText(f.length()), icon = Ic.Warn) {
              AppState.go(Route.LogFile(c.id, f.path))
            }
          }
        }
      }
      else -> {
        if (lines.isEmpty()) item("empty") { Note(if (tab == 2) "没有出错的行。" else "还没有日志：开一次机就有了。") }
        else {
          item("top") { Box(Modifier.padding(horizontal = 12.dp).fillMaxWidth().height(10.dp).clip(RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp)).background(pal.term)) }
          items(lines.size) { i -> Box(Modifier.padding(horizontal = 12.dp)) { LogLine(lines[i]) } }
          item("bot") { Box(Modifier.padding(horizontal = 12.dp).fillMaxWidth().height(10.dp).clip(RoundedCornerShape(bottomStart = 14.dp, bottomEnd = 14.dp)).background(pal.term)) }
        }
      }
    }
  }
}

@Composable
fun LogFilePage(c: VmConfig, path: String) {
  val pal = LocalPal.current
  val f = File(path)
  val lines = remember(path) { tailLines(f) }
  Page(f.name.removeSuffix(".log").removeSuffix(".txt"), actions = {
    TopAction(Ic.Copy, "复制") { AppState.host.copy(lines.joinToString("\n")) }
    TopAction(Ic.Share, "分享") { AppState.host.share(lines.joinToString("\n"), "分享日志") }
  }) {
    item("del") {
      Row(Modifier.padding(horizontal = 16.dp).padding(bottom = 10.dp)) {
        SmallBtn("存成文件", {
          // 整份文件原样存到 Download（失败日志可能很大，后台写）
          val name = "vm-日志-${c.id}-" + f.name.removeSuffix(".log").removeSuffix(".txt") + ".txt"
          logJob({ AppState.host.saveFile(name) { o -> f.inputStream().use { it.copyTo(o, 1 shl 16) } } }) { uri ->
            if (uri != null) AppState.host.toast("已存到 Download：$name")
          }
        }, enabled = !logBusy)
        Box(Modifier.size(8.dp))
        SmallBtn("删除这份", {
          f.delete()
          AppState.back()
        }, color = pal.danger)
      }
    }
    items(lines.size) { i -> Box(Modifier.padding(horizontal = 12.dp)) { LogLine(lines[i]) } }
  }
}

// ---------------- App 设置 ----------------

@Composable
fun AppSettingsPage() {
  val pal = LocalPal.current
  AppState.tick
  val p = store.prefs()
  var rev by remember { mutableIntStateOf(0) }
  rev
  fun put(k: String, v: Boolean) {
    p.edit().putBoolean(k, v).apply()
    rev++
  }
  Page("设置") {
    live("ready") {
      val ph = phantomLimitOff()
      if (store.image.ready() && ph == true) Banner("手机已准备好：系统镜像已下载，子进程限制已停用", 2)
      else if (ph != true) Banner("开发者选项里打开「停用子进程限制」，不然虚拟机里进程一多就被系统杀掉", 1, "去打开") {
        AppState.host.openDevSettings()
      }
    }
    section("通用")
    card("general") {
      ChoiceRow("深色模式", null, listOf("跟随系统", "浅色", "深色"), p.getInt("theme", 0)) {
        p.edit().putInt("theme", it).apply()
        AppState.refresh()
      }
      SwitchRow("运行时屏幕常亮", "虚拟手机开着时手机不自动锁屏", p.getBoolean("keepOn", true)) { put("keepOn", it) }
      SwitchRow("后台常驻通知", "切到别的 App 时系统不容易把虚拟机杀掉", p.getBoolean("fgService", true)) {
        put("fgService", it)
        if (it) AppState.host.requestNotifications()
        VmService.update(store.ctx)
      }
      SwitchRow("开机完成时通知我", null, p.getBoolean("notifyBoot", true)) {
        put("notifyBoot", it)
        if (it) AppState.host.requestNotifications()
      }
      SwitchRow("音量键给虚拟机", "虚拟机开着时手机的音量键调虚拟机的音量", p.getBoolean("volKeys", true)) { put("volKeys", it) }
    }
    section("系统和空间")
    card("sys") {
      ArrowRow("系统镜像", value = if (store.image.ready()) "Android 14 · 已下载" else if (engine.downloading) "下载中" else "没下载",
        icon = Ic.Download) { AppState.go(Route.Storage) }
      ArrowRow("存储管理", value = "可用 " + VmStore.sizeText(store.freeBytes()), icon = Ic.Disk) { AppState.go(Route.Storage) }
    }
    section("更多")
    card("more") {
      ArrowRow("开发者选项", "测速、机制测试、开机参数、渲染方式", icon = Ic.Code) { AppState.go(Route.Developer) }
      ArrowRow("使用说明", icon = Ic.Book) { AppState.go(Route.Help) }
      ArrowRow("关于", value = "版本 ${engine.version()} · 开源", icon = Ic.Info) {
        AppState.alert("虚拟安卓", "版本 ${engine.version()}\n\n在手机里用用户态 Linux 内核跑一台 Android 14（Google 官方镜像），" +
          "画面走 gfxstream，用手机 GPU。内核、KernelSU 补丁和这个 App 都是开源的。\n\n${engine.deviceLine()}")
      }
    }
  }
}

// ---------------- 存储 ----------------

@Composable
fun StoragePage() {
  val pal = LocalPal.current
  val t = AppState.tick
  val sizes = remember(t) {
    val items = mutableListOf<Triple<String, Long, String?>>()
    items += Triple("系统镜像（Android 14）", VmStore.usedBytes(store.image.dir), null)
    for (g in store.gsis()) items += Triple("导入的 GSI：" + g.title(), VmStore.usedBytes(g.dir), "gsi:" + g.id())
    for (c in store.list()) items += Triple(c.name, VmStore.usedBytes(c.dir), c.id)
    items += Triple("共享文件和缓存", VmStore.usedBytes(engine.shareDir()) + VmStore.usedBytes(store.ctx.cacheDir), null)
    items
  }
  val total = sizes.sumOf { it.second }
  val free = store.freeBytes()
  Page("存储管理") {
    card("sum") {
      Column(Modifier.padding(16.dp)) {
        Row(verticalAlignment = Alignment.Bottom) {
          Text(VmStore.sizeText(total), fontSize = 28.sp, color = pal.text, fontWeight = FontWeight.Medium)
          Text("  已用 · 手机还剩 ${VmStore.sizeText(free)}", fontSize = 13.sp, color = pal.text2, modifier = Modifier.padding(bottom = 4.dp))
        }
        Gap(12.dp)
        Row(Modifier.fillMaxWidth().height(10.dp).clip(RoundedCornerShape(5.dp)).background(pal.btn2)) {
          val cols = listOf(pal.primary, pal.orange, pal.green, pal.danger, pal.primaryText, pal.text2)
          for ((i, s) in sizes.withIndex()) if (s.second > 0 && total > 0)
            Box(Modifier.weight(maxOf(0.01f, s.second.toFloat() / (total + free))).height(10.dp).background(cols[i % cols.size]))
          if (free > 0) Box(Modifier.weight(maxOf(0.01f, free.toFloat() / (total + free))).height(10.dp))
        }
        Text("虚拟手机的 /data 是稀疏文件：显示的是实际占用，最多长到 8 GB", fontSize = 12.sp, color = pal.text2,
          modifier = Modifier.padding(top = 8.dp))
      }
    }
    section("分项")
    card("items") {
      for ((name, size, id) in sizes) {
        when {
          id != null && id.startsWith("gsi:") -> {
            val g = store.gsis().firstOrNull { "gsi:" + it.id() == id }
            ArrowRow(name, g?.info() ?: "", VmStore.sizeText(size), icon = Ic.Layers, enabled = !engine.running()) {
              val n = if (g != null) store.usersOf(g) else 0
              AppState.confirm("删除「${g?.title()}」？", if (n > 0) "有 $n 台虚拟手机在用它，删了它们就开不了机（可以在设置里换一个系统）。" else "没有虚拟手机在用它。",
                "删除", danger = true) {
                g?.delete()
                AppState.refresh()
              }
            }
          }
          id != null -> ArrowRow(name, value = VmStore.sizeText(size), icon = Ic.Phone) { AppState.go(Route.VmSettings(id)) }
          name.startsWith("系统镜像") -> ArrowRow(name, if (store.image.ready()) "已下载" else "没下载完", VmStore.sizeText(size),
            icon = Ic.Download, enabled = !engine.running() && !engine.downloading) {
            AppState.confirm("重新下载系统镜像？", "删掉现在的（约 ${VmStore.sizeText(size)}），重新下载 ${AndroidImage.ZIP_SIZE / 1000000} MB。各台的 /data 不动。",
              "重新下载") {
              VmStore.deleteTree(store.image.dir)
              store.image.dir.mkdirs()
              Setup.welcome = true
              AppState.go(Route.Preparing)
            }
          }
          else -> ArrowRow(name, "清理", VmStore.sizeText(size), icon = Ic.Folder, enabled = !engine.running()) {
            engine.shareDir().listFiles()?.forEach { VmStore.deleteTree(it) }
            store.ctx.cacheDir.listFiles()?.forEach { if (!it.name.contains("gfx")) VmStore.deleteTree(it) }
            AppState.refresh()
          }
        }
      }
    }
    item("all") {
      Btn("删除全部", {
        AppState.confirm("删除全部？", "所有虚拟手机、系统镜像、GSI 都删掉，回到第一次打开的样子。", "全部删除", danger = true) {
          store.deleteAll()
          AppState.reset(Route.Welcome)
        }
      }, Modifier.padding(horizontal = 12.dp).fillMaxWidth(), kind = 2, enabled = !engine.running() && !engine.downloading)
    }
  }
}

// ---------------- 开发者选项 ----------------

@Composable
fun DeveloperPage() {
  val pal = LocalPal.current
  AppState.tick
  val p = store.prefs()
  val e = engine
  var rev by remember { mutableIntStateOf(0) }
  rev
  Page("开发者选项") {
    section("开机参数")
    card("boot") {
      ChoiceRow("运行模式", RunMode.DESC[e.runMode()] +
        if (e.runModeStale()) "（现在跑的是${RunMode.NAME[e.bootMode()]}，下次开机生效）" else "",
        RunMode.NAME.toList(), e.runMode()) {
        e.setRunMode(it)
        rev++
      }
      SwitchRow("同址模式测试", "开机时加上 ${VmEngine.COHOST_TEST_ARGS}", p.getBoolean("cohostTest", false)) {
        p.edit().putBoolean("cohostTest", it).apply()
        rev++
      }
      ArrowRow("附加内核参数", value = e.extraArgs().ifEmpty { "无" }) {
        AppState.ask("附加内核参数", e.extraArgs(), "比如 loglevel=7", "下次开机加在内核命令行后面；里面写了的参数比运行模式优先（例如写了 cohost= 就按它的）") {
          p.edit().putString("extraArgs", it.trim()).apply()
          rev++
        }
      }
    }
    live("modeWarn") {
      if (e.runMode() == 1 && phantomLimitOff() == false)
        Banner("同址模式要先停用子进程限制，不然开不了机", 1, "去打开") { AppState.host.openDevSettings() }
    }
    section("图形")
    card("gfx") {
      ChoiceRow("渲染方式", VmEngine.GFX_MODE_DESC[e.gfxMode] + if (e.gfxModeStale()) "（重开 App 后生效）" else "",
        VmEngine.GFX_MODE_NAME.toList(), e.gfxMode) {
        e.setGfxMode(it)
        rev++
      }
      SwitchRow("画面里显示测流畅度", "画面的「更多」里多一个「测流畅度」", p.getBoolean("smoothBtn", false)) {
        p.edit().putBoolean("smoothBtn", it).apply()
        rev++
      }
      SwitchRow("测流畅度时自动滑动", "关掉就自己在画面里滑", e.autoSwipe) {
        e.autoSwipe = it
        rev++
      }
      SwitchRow("同时录 atrace", "测流畅度时顺便抓调度和图形的 trace（整个测量期间都录，会拖慢画面让各段数字偏慢，8 MB 缓冲只留最后一段；只在看调度时开）", e.trace) {
        e.trace = it
        rev++
      }
    }
    section("测试")
    card("tests") {
      ArrowRow("机制测试", "宿主和虚拟机内核的系统调用、缺页、进程切换", icon = Ic.Gauge) { AppState.go(Route.Bench) }
      ArrowRow("测速", if (e.perfBusy) "测着……" else "开机后在虚拟机里测 CPU、内存、磁盘、图形", icon = Ic.Gauge,
        enabled = e.booted() && !e.perfBusy) { e.perfRun() }
      ArrowRow("两种模式对比", if (e.perfBusy) "测着……" else e.compareSubtitle(), icon = Ic.Gauge, enabled = e.booted() && !e.perfBusy) {
        AppState.confirm("对比两种模式？", "先测一次现在的模式，再重启进另一个模式测一次，约 5 分钟，期间别操作（虚拟机里的应用会被关掉，/data 不动）。" +
          "测完运行模式选项还原成你原来选的，下次开机生效。", "开始") { e.perfBoth() }
      }
      ArrowRow("网络诊断", "开机后看虚拟机的网卡和联网检测", icon = Ic.Info, enabled = e.booted() && !e.sceneBusy) {
        e.netDiagnose()
        e.current?.let { AppState.go(Route.Log(it.id)) }
      }
      ArrowRow("Settings 复现并抓崩溃", if (e.sceneBusy) "抓着……通常 1 到 3 分钟，别操作虚拟机" else "开 Settings 和时钟、抓崩溃堆栈，结果在诊断摘要最前面",
        icon = Ic.Info, enabled = e.booted() && !e.sceneBusy && !e.perfBusy) {
        if (e.sceneRun()) e.current?.let { AppState.go(Route.Log(it.id)) }
      }
      ArrowRow("同址模式 M1", if (e.m1Busy) "测着……" else "入口往返耗时（不用开虚拟机）", icon = Ic.Chip, enabled = !e.m1Busy) { e.m1Run() }
      ArrowRow("同址模式 C0", "四个未知数的探路测试", icon = Ic.Chip, enabled = !e.m1Busy) { e.c0Run() }
    }
    if (e.perfTable != null) item("perf") {
      Box(Modifier.padding(horizontal = 12.dp).padding(bottom = 12.dp)) {
        Text(e.perfTable!!, fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = pal.termText, lineHeight = 15.sp,
          modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(pal.term).padding(12.dp))
      }
    }
  }
}

// ---------------- 机制测试 ----------------

@Composable
fun BenchPage() {
  val pal = LocalPal.current
  AppState.tick
  val e = engine
  val log = synchronized(e.benchLog) { e.benchLog.toString() }
  Page("机制测试", actions = {
    TopAction(Ic.Copy, "复制") { AppState.host.copy(log) }
    TopAction(Ic.Share, "分享") { AppState.host.share(log, "分享测试结果") }
  }) {
    item("intro") { Note("比较手机上原生的系统调用、缺页、进程切换，和虚拟机内核里同样的操作要多久。各约 1 分钟，期间别操作。") }
    card("run") {
      ArrowRow("手机上", if (e.benchBusy) "测着……" else "直接在手机上跑", value = "开始", enabled = !e.benchBusy) { e.runBench(false) }
      ArrowRow("虚拟机内核里", if (e.running()) "先关掉正在运行的虚拟手机" else "起一个只有测试程序的小内核", value = "开始",
        enabled = !e.benchBusy && !e.running()) { e.runBench(true) }
      if (e.benchBusy) ArrowRow("停止", danger = true) { e.stopBench() }
    }
    if (log.isNotEmpty()) {
      section("结果")
      item("log") {
        Box(Modifier.padding(horizontal = 12.dp).padding(bottom = 12.dp)) {
          Text(log, fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = pal.termText, lineHeight = 15.sp,
            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(pal.term).padding(12.dp))
        }
      }
    }
  }
}

// ---------------- 使用说明 ----------------

@Composable
fun HelpPage() {
  val pal = LocalPal.current
  val items = listOf(
    "开始" to "第一次打开点「一键创建」：从 Google 官方下载 Android 14 模拟器镜像（705 MB），拆包后约 1.5 GB，然后建一台虚拟手机并开机。第一次开机 2–4 分钟。",
    "停用子进程限制" to "开发者选项里打开「停用子进程限制」（Disable child process restrictions）。虚拟机里每个进程在手机上都是这个 App 的子进程，安卓默认超过 32 个就杀。",
    "多台虚拟手机" to "可以建很多台（各自的 /data、设置、KernelSU 都分开），同一时间只开一台。「复制一台」连装好的 App 和数据一起复制。",
    "画面" to "「进入画面」后：下面（或两边）的黑边里是返回、主页、多任务；没有黑边时点右边缘的小把手。手机的返回手势 = 虚拟机的返回，退出画面点「收起」。音量键给虚拟机。",
    "横屏" to "「横屏」把手机转成横的看画面；虚拟机里的系统现在还不会跟着转（画面大小开机时定了）。",
    "装 App" to "开机后「导入 APK」把手机上的 APK 装进虚拟机（单个 APK；.xapk/.apks 这类拆分包装不了）。「发文件」把手机上的文件放进虚拟机的 Download。",
    "KernelSU" to "新建时选了 KernelSU，开机就加载。管理器 App 要自己下载 APK 再用「导入 APK」装。换家族、还原原版在「KernelSU」页（关机时做）。开机过程中连按三下音量下 = 安全模式。",
    "GSI" to "新建时选「导入 GSI」可以用别的系统（system.img，支持 .zip / .xz / .gz / 稀疏镜像）。vendor 和内核仍用原版的。",
    "出问题时" to "「日志和终端」里点「复制摘要」（App 自己挑出要紧的内容，一次就能粘贴完）发过来；要完整日志就点「存成文件」（存到手机的 Download）或「分享文件」。开机结束（开完了，或者虚拟机自己退出了）会自动存一份摘要到「历史」，开机没完成就停了还会另存一份完整日志。日志下面的输入框能敲控制台命令。",
  )
  Page("使用说明") {
    for ((title, body) in items) card("h-$title") {
      Column(Modifier.padding(16.dp)) {
        Text(title, fontSize = 16.sp, color = pal.text, fontWeight = FontWeight.Medium)
        Text(body, fontSize = 14.sp, color = pal.text2, lineHeight = 21.sp, modifier = Modifier.padding(top = 6.dp))
      }
    }
  }
}
