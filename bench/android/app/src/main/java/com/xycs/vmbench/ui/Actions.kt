@file:JvmName("PagesKt") // 引擎（Java）按这个类名调 phantomLimitOff，保持不变

package com.xycs.vmbench

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File
import java.io.RandomAccessFile
import java.lang.ref.WeakReference
import java.util.Locale

// 各页共用的动作（开机 / 关机 / 导入 / 截图 / 日志导出 / 这台的改名删除…）。从旧页面原样搬来，只把 private 改成公开。

// ---------------- 开机 / 关机 / 状态文字 ----------------


/** 开机：检查能不能开、要不要重开 App（换了分辨率 / 渲染方式），然后进详情页看开机过程 */
fun startVm(c: VmConfig, openDetail: Boolean = true) {
  otherRunning(c)?.let {
    if (engine.trialAsk(c)) return closeForTrial(it, c)
    switchVmConfirm(it, c) { if (openDetail && AppState.top != Route.Detail(c.id)) AppState.go(Route.Detail(c.id)) }
    return
  }
  val why = engine.cannotStart(c)
  if (why != null) {
    AppState.host.toast(why)
    return
  }
  if (engine.needsRelaunch(c) || engine.gfxModeStale()) {
    if (relaunchBlocked()) return
    AppState.confirm("要重开 App",
      "画面的分辨率、图形方式和渲染方式在 App 打开期间定死了，这台和刚才开过的不一样。重开 App 后自动开这台。" + relaunchNote(), "重开并开机") {
      AppState.host.relaunch(c.id)
    }
    return
  }
  AppState.autoEnterOnce = null  // 「开好后自动进入画面」只管这一次开机，上次没用掉的不带过来
  if (openDetail && AppState.top != Route.Detail(c.id)) AppState.go(Route.Detail(c.id))
  if (engine.trialAsk(c)) askTrial(c) else engine.start(c)  // 刚导入的厂商系统：第一次开先问要不要自己试
}

/** 关机（先确认）。正在关 = 强制停止；还没开完 = 停止开机 */
fun stopVm(c: VmConfig) {
  if (engine.trialOn(c)) return stopTrial()
  if (engine.shuttingDown) {
    AppState.confirm("强制停止？", "相当于拔电源，没保存的内容会丢，已经存好的一般不会坏。", "强制停止", danger = true) { engine.forceStop() }
    return
  }
  if (!engine.booted()) {
    AppState.dialog = DialogSpec("停止开机？", "下次要从头开。", "停止", danger = true, cancel = "继续开机", onConfirm = { engine.shutdown() })
    return
  }
  AppState.confirm("关掉${c.name}？", "没保存的内容会丢。", "关机") { engine.shutdown() }
}

fun uptime(): String {
  val s = if (engine.startedAt > 0) (android.os.SystemClock.elapsedRealtime() - engine.startedAt) / 1000 else 0
  return if (s >= 3600) String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
  else String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60)
}

/** 下载 / 导入的进度文字 */
fun dlText(): String {
  val e = engine
  e.dlNote?.let { return "$it · 已下 ${VmStore.sizeText(e.dlDone)}" }
  val pct = if (e.dlTotal > 0) e.dlDone * 100 / e.dlTotal else 0
  if (!e.canPause()) return "正在${e.dlWhat} $pct%"
  // 速度只算这次连上以后下的，以前下好的不算进去
  val secs = (android.os.SystemClock.elapsedRealtime() - e.dlStartedAt) / 1000.0
  val speed = if (secs > 1) String.format(Locale.ROOT, " · %.1f MB/s", (e.dlDone - e.dlStartBytes).coerceAtLeast(0) / 1048576.0 / secs) else ""
  return "下载 $pct%（${VmStore.sizeText(e.dlDone)} / ${VmStore.sizeText(e.dlTotal)}）$speed"
}

/** 没在下载时那一行：停在哪、为什么 */
fun pausedText(): String {
  val e = engine
  val have = if (e.dlDone > 0) "已下 ${VmStore.sizeText(e.dlDone)}" else ""
  val why = e.dlError ?: return have.ifEmpty { "还没开始下载" }
  return if (have.isEmpty()) why else "$why · $have"
}

fun newVm() {
  AppState.draft.reset(store)
  AppState.go(Route.NewSystem)
}

// ---------------- 手机状态 ----------------

/** 欢迎页默认的配置：原版 Android 14、6 核、自动内存、720×1280、官方 KernelSU */
fun defaultDraft() {
  val d = AppState.draft
  d.reset(store)
  d.name = "我的虚拟手机"
  d.cpus = minOf(6, VmStore.maxCpus())
  d.memMb = VmStore.autoMemMb(store.totalRamMb()).toInt()
}

fun phantomLimitOff(): Boolean? = HostFacts.phantomLimitOff()

fun onWifi(): Boolean = try {
  val cm = store.ctx.getSystemService(android.net.ConnectivityManager::class.java)
  cm?.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true
} catch (e: Exception) {  // 只是个提示，查不到就当没连
  false
}

val CPU_CHOICES = listOf(2, 4, 6, 8)

// ---------------- 往虚拟机里送东西 / 截图 ----------------

/** 正在显示画面的 VmScreen：画面页的，或者详情页 / 首页的实时缩略图。可能是已经离开屏幕的旧的，用 [liveView] 取 */
var liveScreen: WeakReference<VmScreen>? = null

fun screenshot() = AppState.host.screenshot(liveScreen?.get())

/** 手机上选文件（可以多选）放进虚拟机的 Download；同名的不覆盖 */
fun sendFileToVm() {
  if (refuseGuest()) return
  AppState.host.pickMany(arrayOf("*/*")) { uris -> Transfers.send(engine, uris) }
}

/** 装应用：可以多选，也认 .apks / .xapk / .apkm。类型不限：文件管理器给拆分包报的类型五花八门，按内容认 */
fun importApk() {
  if (engine.importing) return AppState.host.toast("上一个还在安装")
  if (refuseGuest()) return
  AppState.host.pickMany(arrayOf("*/*")) { uris -> Transfers.install(engine, uris, null) }
}

/** 现在不能往虚拟机里送东西就提示原因并返回 true */
fun refuseGuest(): Boolean {
  val why = engine.guestBusy() ?: return false
  AppState.host.toast(why)
  return true
}

/** 上次没发成的文字：再打开时还在，不用重打（只在内存里） */
@Volatile private var unsentText = ""

fun typeText() {
  val e = engine
  e.guestBusy()?.let {
    AppState.host.toast(it)
    return
  }
  val msg = "发到虚拟机当前的输入框，先在虚拟机里点一下要输入的地方。中文、表情会借用虚拟机的剪贴板粘贴，用完放回原来的内容；" +
    "剪贴板同步没开着时，第一次要多等几秒。"
  AppState.ask("输入文字", unsentText, "要输入的文字", msg, confirm = "发送") { s ->
    unsentText = ""
    if (s.isEmpty()) return@ask
    Thread({
      val r = try {
        e.guestBusy()?.let { throw java.io.IOException(it) }
        VmInput.type(e.guest, e.clip, s)
      } catch (x: Exception) {
        unsentText = s
        "没输进去：" + (x.message ?: x.javaClass.simpleName)
      }
      android.os.Handler(android.os.Looper.getMainLooper()).post { AppState.host.toast(r) }
    }, "type-text").start()
  }
}

/** [ksuState] 会因为什么变：拿它当重新读的理由，不要用 tick（没开着时每读一次都要解开 init_boot） */
internal fun ksuKey(c: VmConfig): String = engine.let { "${it.job}|${it.ksuBusy}|${it.isRunning(c)}|${it.booted()}|${it.ksuLoaded}|${c.root}" }

fun ksuState(c: VmConfig): String {
  val e = engine
  if (e.isRunning(c) && e.booted()) return when (e.ksuLoaded) {
    true -> "工作中"
    false -> if (e.ksuLeftOut(c)) "这次没带" else "没加载"
    null -> "检测中"
  }
  val fam = BootLoader.patchedFamily(c.dir)
  return if (fam != null) "已装 " + VmStore.rootName(fam).replace("官方 ", "") else "没装"
}

// ---------------- 日志：读、做摘要、存文件 ----------------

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

/** 日志的后台活（做摘要、存文件）正在跑：按钮先变灰，免得连点 */
var logBusy by mutableStateOf(false)
  private set

/** 在后台线程做 work，做完回界面线程调 done；出错就提示 */
fun <T> logJob(work: () -> T, done: (T) -> Unit) {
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

/** 只有一个文件的压缩包。日志里重复的话多，厂商系统的一份十几 MB，压完只剩七分之一，发出去快得多 */
internal fun zipOne(out: java.io.OutputStream, name: String, write: (java.io.OutputStream) -> Unit) {
  val z = java.util.zip.ZipOutputStream(out)
  z.setLevel(java.util.zip.Deflater.BEST_COMPRESSION)
  z.putNextEntry(java.util.zip.ZipEntry(name))
  write(z)
  z.closeEntry()
  z.finish()  // 不 close：外面那层归调用的人关
}

/** 「摘要 + 分隔线 + 完整日志（最后约 40MB）」存到 Download（在后台线程调），返回文件的 Uri 和名字。zip = 压缩 */
fun saveLogFile(c: VmConfig, zip: Boolean): Pair<android.net.Uri?, String> {
  val text = "vm-日志-${c.id}-${stamp()}.txt"
  val name = if (zip) text.removeSuffix(".txt") + ".zip" else text
  val digest = engine.digestNow(c)
  val all = { o: java.io.OutputStream ->
    o.write(digest.toByteArray(Charsets.UTF_8))
    o.write("\n\n==================== 以下是完整日志 ====================\n\n".toByteArray(Charsets.UTF_8))
    engine.writeFullLog(c, o)
  }
  val uri = AppState.host.saveFile(name, if (zip) ZIP else "text/plain") { o -> if (zip) zipOne(o, text, all) else all(o) }
  return uri to name
}

private const val ZIP = "application/zip"

/** 复制诊断摘要（短、要紧的都在）到剪贴板；后台做 */
fun copyDigest(c: VmConfig) = logJob({ engine.digestNow(c) }) { AppState.host.copy(it) }

/** 分享日志文字（这台是当前台就分享控制台日志，否则分享上次开机日志的末尾）；后台做 */
fun shareDigest(c: VmConfig) {
  val mine = engine.current?.id == c.id
  logJob({ engine.crashText(c) + if (mine) engine.exportLog() else tailLines(File(c.logs(), "last.log")).takeLast(6000).joinToString("\n") }) {
    AppState.host.share(it, "分享日志")
  }
}

/** 摘要 + 完整日志存成手机 Download 里的文件 */
fun saveDigestFile(c: VmConfig, zip: Boolean) =
  logJob({ saveLogFile(c, zip) }) { (uri, name) -> if (uri != null) AppState.host.toast("已存到 Download：$name") }

/** 摘要 + 完整日志存成压缩包后用系统分享发出去 */
fun shareDigestFile(c: VmConfig) =
  logJob({ saveLogFile(c, true) }) { (uri, _) -> if (uri != null) AppState.host.shareFile(uri, "分享日志压缩包", ZIP) }

// ---------------- 这台虚拟手机：改名、删除、恢复出厂、换系统 ----------------

/** 改名（弹输入框，≤ 24 字）；改完回调 onDone */
fun renameVm(c: VmConfig, onDone: () -> Unit = {}) {
  AppState.ask("名字", c.name, "虚拟手机") { s ->
    if (s.isNotBlank()) {
      c.name = s.trim().take(24)
      c.save()
      onDone()
    }
  }
}

/** 确认框里关于快照的那句；没有快照是空串 */
private fun snapWords(c: VmConfig, f: (Int, String) -> String): String {
  val n = SnapshotStore.list(c).size
  return if (n == 0) "" else f(n, VmStore.sizeText(VmStore.usedBytes(SnapshotStore.dir(c))))
}

/** 现在不能动这台的磁盘就提示原因并返回 true（弹确认框之前和点了确认之后各查一次：中间可能开了机） */
fun refuseModify(c: VmConfig): Boolean {
  val why = engine.cannotModify(c) ?: return false
  AppState.host.toast(why)
  return true
}

/** 删除这台（先确认）；开着的不让删。删完回首页 */
fun deleteVmConfirm(c: VmConfig) {
  fun refuse(): Boolean = engine.cannotDelete(c)?.also { AppState.host.toast(it) } != null
  if (refuse()) return
  val snaps = snapWords(c) { n, size -> "和 $n 份快照（$size）" }
  AppState.confirm("删除「${c.name}」？", "应用、文件${snaps}都会删掉，找不回来。导出的备份还在。", "删除", danger = true) {
    if (refuse()) return@confirm
    store.delete(c)
    engine.direct.poke()  // 它的系统没人用了，准备好的那份也删掉
    AppState.reset()
  }
}

/** 恢复出厂（先确认）：清空 /data，系统和设置保留；开着的不让做 */
fun factoryResetConfirm(c: VmConfig) {
  if (refuseModify(c)) return
  AppState.confirm("恢复出厂「${c.name}」？", "应用和文件都会清空，系统和设置不变。" + (snapWords(c) { n, _ -> "$n 份快照不删，以后还能恢复回来。" }.ifEmpty { "还没有快照，清空了就找不回来。" }), "恢复出厂", danger = true) {
    if (refuseModify(c)) return@confirm
    engine.runJob("恢复出厂", { store.factoryReset(c) }) { AppState.host.toast("已恢复出厂") }
  }
}

/** 换系统（先确认，会清空 /data）：want = VmConfig.STOCK 或 VmConfig.gsi(id)；换完回调 onDone */
fun switchSystemConfirm(c: VmConfig, want: String, onDone: () -> Unit = {}) {
  if (want == c.system) {  // 重新导入了原来那个系统，已经自动接上
    onDone()
    return
  }
  if (refuseModify(c)) return
  AppState.confirm("换系统会清空应用和文件", snapWords(c) { n, _ -> "$n 份快照不删，恢复时系统会一起换回来。" }.ifEmpty { "还没有快照，换了就回不来。" } +
    (if (store.isMaker(want) && !store.isMaker(c)) "这是厂商的系统，换好后先不让它上网、也不装 Root，要用再到「设置」里打开。" else ""), "清空并换", danger = true) {
    if (refuseModify(c)) return@confirm
    engine.runJob("换系统", {
      if (store.isMaker(want) && !store.isMaker(c)) {  // 和新建时一样
        c.net = false
        c.root = VmConfig.ROOT_NONE
      }
      c.system = want
      c.save()
      store.factoryReset(c)
    }) { onDone() }
  }
}

// ---------------- 运行方式 ----------------

/** 选运行方式（0 安全模式 / 1 快速模式）：全局的，所有虚拟手机共用，下次开机生效 */
fun setRunModeUi(mode: Int) {
  engine.setRunMode(mode)
  AppState.refresh()
}

// ---------------- 导入系统文件 ----------------

/**
 * 导入系统文件的交接：调用方（新建页、这台的设置）先 importGsi{ id -> … }，再由「导入系统文件」页选文件导入，
 * 导入成功后那一页调 GsiImportFlow.onDone?.invoke(新系统的编号)；从系统库进去的没有回调（null）。
 */
object GsiImportFlow {
  var onDone: ((String) -> Unit)? = null
}

/** 去「导入系统文件」页；导入成功后回调新系统的编号 */
fun importGsi(done: (String) -> Unit) {
  GsiImportFlow.onDone = done
  AppState.go(Route.ImportGsi)
}
