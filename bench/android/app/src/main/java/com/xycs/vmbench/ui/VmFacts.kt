package com.xycs.vmbench

import java.io.File
import java.util.Calendar
import java.util.Locale

// 界面共用的「事实」：这台现在处在什么阶段、失败记录、短文案、时间 / 大小的格式。全部来自引擎和存储的真实数据。

enum class VmPhase { Running, Booting, ShuttingDown, Failed, Stopped }

/**
 * 这台现在的阶段。关机中优先（开着的这台正在关）；开机中 = 进程在但还没开完；
 * 失败 = 没在跑，而且上一次开机没开完就停了（见 lastBootFailed）。
 */
fun vmPhase(c: VmConfig): VmPhase {
  val e = engine
  return when {
    e.isRunning(c) && e.shuttingDown -> VmPhase.ShuttingDown
    e.isRunning(c) && e.booted() -> VmPhase.Running
    e.isRunning(c) -> VmPhase.Booting
    lastBootFailed(c) -> VmPhase.Failed
    else -> VmPhase.Stopped
  }
}

/** 一份失败记录：文件、失败时刻、停在第几步（0 起）、大小 */
class FailInfo(val file: File, val atMs: Long, val stage: Int, val bytes: Long)

private val FAIL_NAME = Regex("fail-(\\d{4})(\\d{2})(\\d{2})-(\\d{2})(\\d{2})(\\d{2})-s(\\d+)")
private val failCache = HashMap<String, Pair<Long, List<FailInfo>>>()

/**
 * 这台的失败记录（logs/fail-时间-s步骤.log），新的在前。按日志目录的修改时间缓存：目录没变就不重新列文件，
 * 所以组合里反复调用只多一次 stat。第一次（或目录变了）会列一次目录，文件很少。
 */
fun failedHistory(c: VmConfig): List<FailInfo> {
  val dir = File(c.dir, "logs")
  val stamp = dir.lastModified()
  synchronized(failCache) {
    val hit = failCache[c.id]
    if (hit != null && hit.first == stamp) return hit.second
  }
  val list = VmEngine.failedLogs(c).map { f ->
    val m = FAIL_NAME.find(f.name)
    val g = m?.groupValues
    val at = if (g != null) Calendar.getInstance().apply {
      clear()
      set(g[1].toInt(), g[2].toInt() - 1, g[3].toInt(), g[4].toInt(), g[5].toInt(), g[6].toInt())
    }.timeInMillis else f.lastModified()
    FailInfo(f, at, g?.get(7)?.toIntOrNull() ?: 0, f.length())
  }
  synchronized(failCache) { failCache[c.id] = stamp to list }
  return list
}

/**
 * 上一次开机没开完就停了：这次 App 运行里刚失败（引擎当前台是它、状态是出错、没在跑），
 * 或最新一份失败记录比最近一次开机（lastRun）新。更早的失败记录不算：自动再开的那次开好了，前面没成的就不提了。
 * 看文件的修改时间，文件名里只到秒，再开一次常常就在同一秒里。
 */
fun lastBootFailed(c: VmConfig): Boolean {
  val e = engine
  if (e.isRunning(c)) return false
  if (e.current?.id == c.id && e.level == VmEngine.ERR) return true
  val newest = failedHistory(c).firstOrNull() ?: return false
  return c.lastRun > 0 && newest.file.lastModified() >= c.lastRun
}

/** 上次没成时停在第几步（0 起）：引擎当前台是这台就取引擎的，否则取最新一份失败记录里的；不知道是 null */
fun lastFailStage(c: VmConfig): Int? {
  val e = engine
  if (e.current?.id == c.id && e.level == VmEngine.ERR) return e.stage.coerceIn(0, VmEngine.STAGES.size - 1)
  return failedHistory(c).firstOrNull()?.stage?.coerceIn(0, VmEngine.STAGES.size - 1)
}

/** 「开机失败」还是「意外停止」（开完机以后才停的） */
fun lastFailWord(c: VmConfig): String = failWord(lastFailStage(c))

/** 引擎报的原因，去掉前面的「开机失败：」「意外停止：」 */
fun failReason(status: String): String = status.removePrefix("开机失败：").removePrefix("意外停止：")

/** 开机 10 步的短名（下标 = VmEngine 的 stage） */
val STEP_SHORT = arrayOf("内核", "挂载分区", "安卓 init 启动", "servicemanager", "/data 已挂载", "APEX", "zygote 启动", "图形服务", "开机动画", "启动完成")

/** 给人看的六步（首页、开机页、没开起来页的圆环和分段条都用它） */
val BOOT_STEPS = arrayOf("准备系统", "启动内核", "启动安卓", "打开你的数据", "准备运行应用", "打开画面")

/** 引擎的 stage（0 到 9，已经走到哪）→ 六步里正在做的那一步（0 到 5；开完是 6）。进程还没起来时用 0 */
fun bootStep6(stage: Int): Int = when {
  stage >= VmEngine.DONE -> 6
  stage >= 7 -> 5
  stage >= 4 -> 4
  stage == 3 -> 3
  stage == 2 -> 2
  else -> 1
}

/** 运行方式的名字：开着时是这次开机用的，没开时是现在选的 */
fun runModeLabel(): String = if (runModeIsBeta()) "快速模式" else "安全模式"

/** 快速模式（同址内核）还是 Beta */
fun runModeIsBeta(): Boolean = (if (engine.running()) engine.bootMode() else engine.runMode()) == 1

/** 「Android 14 原版 · KernelSU」 */
fun systemLine(c: VmConfig): String {
  val root = if (c.hasRoot()) VmStore.rootName(c.root).replace("官方 ", "") else "未装 Root"
  return store.systemName(c) + " · " + root
}

/** 「Linux 7.2」；开机后才有内核版本，没有返回 null */
fun kernelShort(): String? {
  val v = engine.kernelVersion ?: return null
  val m = Regex("(\\d+)\\.(\\d+)").find(v) ?: return null
  return "Linux ${m.groupValues[1]}.${m.groupValues[2]}"
}

/** 日志标签上的出错条数：只有引擎当前台是这台时才有 */
fun errorBadge(c: VmConfig): Int = if (engine.current?.id == c.id) engine.errorCount() else 0

/** 1:12:03 */
fun fmtHms(sec: Long): String {
  val s = maxOf(0L, sec)
  return String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
}

/** 12:03 */
fun fmtMs(sec: Long): String {
  val s = maxOf(0L, sec)
  return String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60)
}

/** 「今天 11:48」「昨天 09:30」「12月9日」；没有时间返回「—」 */
fun relTime(ms: Long): String {
  if (ms <= 0) return "—"
  val now = Calendar.getInstance()
  val t = Calendar.getInstance().apply { timeInMillis = ms }
  fun dayDiff(): Int {
    val a = Calendar.getInstance().apply { timeInMillis = now.timeInMillis; set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0) }
    val b = Calendar.getInstance().apply { timeInMillis = ms; set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0) }
    return ((a.timeInMillis - b.timeInMillis) / 86_400_000L).toInt()
  }
  val hm = String.format(Locale.ROOT, "%02d:%02d", t.get(Calendar.HOUR_OF_DAY), t.get(Calendar.MINUTE))
  return when (dayDiff()) {
    0 -> "今天 $hm"
    1 -> "昨天 $hm"
    else -> "${t.get(Calendar.MONTH) + 1}月${t.get(Calendar.DAY_OF_MONTH)}日"
  }
}

/** 大小拆成数字和单位，数字用等宽字、单位用小字：("2.4","GB") / ("672","MB") */
fun sizeParts(bytes: Long): Pair<String, String> = when {
  bytes >= 1L shl 30 -> String.format(Locale.ROOT, "%.1f", bytes / 1073741824.0) to "GB"
  bytes >= 1L shl 20 -> String.format(Locale.ROOT, "%d", bytes shr 20) to "MB"
  bytes >= 1L shl 10 -> String.format(Locale.ROOT, "%d", bytes shr 10) to "KB"
  else -> "$bytes" to "B"
}
