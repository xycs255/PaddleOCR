package com.xycs.vmbench

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// 实验室 · 性能对比（样稿 S20，导航页）：一键测速、测试结果（宿主 vs 虚拟机的倍数）、Beta 功能、开发者。
// 数字全部来自引擎存的测速记录（engine.perfRec，每种模式一份最近一次的）；没测过就是空状态，没有示例数据。

/** 一行结果：宿主 / 虚拟机的耗时（ns）、倍数 = 虚拟机 / 宿主、另一种模式的倍数 */
private class LabRow(val name: String, val host: Double, val vm: Double, val ratio: Double, val other: Double?)

/** 两种模式各一份最近的记录，外加别的同址设置那一份（partial，只用来认「上次测试」） */
private class LabData(val sec: PerfCompare.Rec?, val co: PerfCompare.Rec?, val partial: PerfCompare.Rec?, val host: PerfCompare.Rec? = null) {
  /** 最近一次测速的记录（三份里最新的那份） */
  val last: PerfCompare.Rec? = listOfNotNull(sec, co, partial).maxByOrNull { it.at }

  /** 最近一次测速的模式名（页面上统一叫「安全模式」「快速模式」） */
  val lastName: String? get() = when {
    last == null -> null
    last === sec -> "安全模式"
    last === co -> "快速模式"
    else -> PerfCompare.modeName(last.mode)
  }
}

/** 运行模式的显示名：0 安全模式 / 1 快速模式（页面上不叫「同址模式」） */
private fun modeLabel(mode: Int): String = if (mode == 1) "快速模式" else "安全模式"

/** 列表里的显示名（照样稿的叫法；键见 PerfCompare.ROWS） */
private fun rowName(key: String, fallback: String): String = when (key) {
  "syscall" -> "系统调用"
  "page_fault" -> "缺页"
  "fork_exec_wait" -> "fork + exec"
  "pipe_pingpong" -> "管道往返"
  else -> fallback
}

/** 这一项在虚拟机里的耗时：安全模式取两种自旋策略里快的那个（和引擎的对比表一样），同址模式直接取 */
private fun vmNs(rec: PerfCompare.Rec, safe: Boolean, key: String): Double =
  if (safe) PerfCompare.secBest(rec, key) else (rec.vm[key] ?: -1.0)

private fun ratioOf(rec: PerfCompare.Rec?, safe: Boolean, key: String): Double? {
  if (rec == null) return null
  val h = rec.host[key] ?: return null
  val v = vmNs(rec, safe, key)
  return if (h > 0 && v > 0) v / h else null
}

private fun buildRows(rec: PerfCompare.Rec?, safe: Boolean, other: PerfCompare.Rec?): List<LabRow> {
  if (rec == null) return emptyList()
  val out = ArrayList<LabRow>()
  for (r in PerfCompare.ROWS) {
    val key = r[0] as String
    val h = rec.host[key] ?: continue
    val v = vmNs(rec, safe, key)
    if (!(h > 0) || !(v > 0)) continue
    out.add(LabRow(rowName(key, r[1] as String), h, v, v / h, ratioOf(other, !safe, key)))
  }
  return out
}

/** 倍数的写法：小于 10 留一位小数，大了取整 */
private fun fmtRatio(x: Double): String = "×" + if (x < 10) String.format(Locale.ROOT, "%.1f", x) else String.format(Locale.ROOT, "%.0f", x)

private fun unitOf(ns: Double): Int = when {
  ns < 1e3 -> 0
  ns < 1e6 -> 1
  ns < 1e9 -> 2
  else -> 3
}

private val UNITS = arrayOf("ns", "µs", "ms", "s")
private val UNIT_DIV = doubleArrayOf(1.0, 1e3, 1e6, 1e9)

private fun numIn(ns: Double, u: Int): String {
  val x = ns / UNIT_DIV[u]
  return String.format(Locale.ROOT, if (x >= 100) "%.0f" else if (x >= 10) "%.1f" else "%.2f", x)
}

/** 「宿主 0.21 · 虚拟机 0.24 µs」；两边单位不一样就各写各的单位 */
private fun fmtPair(host: Double, vm: Double): String {
  val hu = unitOf(host)
  val vu = unitOf(vm)
  return if (hu == vu) "宿主 ${numIn(host, hu)} · 虚拟机 ${numIn(vm, vu)} ${UNITS[hu]}"
  else "宿主 ${numIn(host, hu)} ${UNITS[hu]} · 虚拟机 ${numIn(vm, vu)} ${UNITS[vu]}"
}

@Composable
fun LabScreen() {
  var showHistory by remember { mutableStateOf(false) }
  // 两张卡共用一份记录：读 tick 的活放进 derivedStateOf，只有「在测 / 对比表」真变了才重画这一页
  val data = rememberLabData()
  AppPage(
    header = {
      TopHeader("实验室", 28, trailing = {
        CircleIconButton(Ic.History, "测试记录", { showHistory = true }, 44.dp)
      })
    },
    reserveNav = true,
  ) {
    item("speed") { SpeedCard(data) }
    item("results") { ResultsCard(data) }
    item("beta-h") { SectionLabel("Beta 功能") }
    item("beta") { BetaCard() }
    item("phantom") { LiveTick { PhantomGap() } }
    item("dev-h") { SectionLabel("开发者") }
    item("dev") { DevCard() }
  }
  if (showHistory) HistoryDialog { showHistory = false }
}

// ---------------- 一键测速 ----------------

@Composable
private fun SpeedCard(dataState: androidx.compose.runtime.State<LabData?>) {
  val p = LocalPal.current
  val data = dataState.value
  AppCard(radius = Dim.R32, padding = androidx.compose.foundation.layout.PaddingValues(20.dp), elevated = true) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      IconTile(Ic.Gauge, Tone.Accent, 48.dp, 16.dp)
      Spacer(Modifier.width(14.dp))
      Column(Modifier.weight(1f)) {
        T("M0 基准", 22, p.text, FontWeight.Bold, lineHeight = 28, ls = -0.3f)
        T("宿主和虚拟机跑同一组测试，给出倍数", 13, p.text2, lineHeight = 18, modifier = Modifier.padding(top = 3.dp))
      }
    }
    Spacer(Modifier.height(16.dp))
    LiveTick {
      val e = engine
      val busy = e.perfBusy
      val booted = e.booted()
      PillButton("开始测试", { e.perfRun() }, Modifier.fillMaxWidth(), icon = Ic.Play, enabled = booted && !busy)
      Spacer(Modifier.height(8.dp))
      // 不用开虚拟机：先量手机基线，之后「开始测试」的摘要里才有 虚拟机/手机 的倍数
      PillButton("只测手机", { e.perfHostRun() }, Modifier.fillMaxWidth(), PillKind.Secondary, enabled = !busy)
      Spacer(Modifier.height(16.dp))
      if (busy) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
          T("正在测试…", 13, p.accentText, FontWeight.Medium, lineHeight = 18)
          Spacer(Modifier.height(8.dp))
          ProgressBar(null)
        }
      } else {
        val last = data?.last
        val hostRec = data?.host
        val hostPart = if (hostRec != null && hostRec.at > 0) " · 手机基线 ${relTime(hostRec.at)}" else ""
        val line = when {
          data == null -> " "  // 记录还在后台读，先占着一行，别闪出「还没测过」
          !booted && last != null -> "开机才能测虚拟机 · 上次测试 ${relTime(last.at)} · ${data.lastName}$hostPart"
          !booted && hostPart.isNotEmpty() -> "开机才能测虚拟机${hostPart}"
          !booted -> "开机才能测虚拟机；手机基线随时可测（先关掉虚拟机）"
          last != null -> "上次测试 ${relTime(last.at)} · ${data.lastName}$hostPart"
          hostPart.isNotEmpty() -> "还没测过虚拟机${hostPart}"
          else -> "还没测过"
        }
        T(line, 12, p.text3, align = TextAlign.Center, lineHeight = 16, modifier = Modifier.fillMaxWidth())
      }
    }
  }
}

/**
 * 读两份测速记录（后台读；测速开始 / 结束、对比表更新时重读）。
 * 引擎测完先清「在测」再存记录最后更新对比表，所以 key 里带 perfTable。
 */
@Composable
private fun rememberLabData(): androidx.compose.runtime.State<LabData?> {
  val e = engine
  val key by remember { derivedStateOf { AppState.tick; e.perfBusy to e.perfTable } }
  return produceState<LabData?>(null, key) {
    value = withContext(Dispatchers.IO) { LabData(e.perfRec("seccomp"), e.perfRec("cohost"), e.perfRec("partial"), e.perfRec("host")) }
  }
}

// ---------------- 测试结果 ----------------

@Composable
private fun ResultsCard(dataState: androidx.compose.runtime.State<LabData?>) {
  val p = LocalPal.current
  val data = dataState.value
  var sel by remember { mutableIntStateOf(if (engine.runMode() == 1) 1 else 0) }  // 0 安全模式 / 1 快速模式
  val safe = sel == 0
  val rec = if (safe) data?.sec else data?.co
  val rows = remember(data, sel) { if (data == null) emptyList() else buildRows(rec, safe, if (safe) data.co else data.sec) }
  // 综合倍数 = 各项倍数的几何平均
  val overall = remember(rows) {
    if (rows.isEmpty()) null else Math.exp(rows.sumOf { Math.log(it.ratio) } / rows.size)
  }
  val otherName = if (safe) "快速模式" else "安全模式"
  AppCard(modifier = Modifier.padding(top = 12.dp), radius = Dim.R32, padding = androidx.compose.foundation.layout.PaddingValues(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 11.dp)) {
    Row(Modifier.fillMaxWidth().heightIn(min = 46.dp), verticalAlignment = Alignment.Bottom) {
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        T("测试结果", 17, p.text, FontWeight.SemiBold, lineHeight = 22)
        Row(verticalAlignment = Alignment.CenterVertically) {
          Box(Modifier.width(10.dp).height(6.dp).clip(RoundedCornerShape(3.dp)).background(p.text3))
          Spacer(Modifier.width(5.dp))
          T("宿主耗时", 11, p.text2, lineHeight = 14, maxLines = 1)
          Spacer(Modifier.width(12.dp))
          Box(Modifier.size(6.dp).clip(CircleShape).background(p.success))
          Spacer(Modifier.width(1.dp))
          Box(Modifier.size(6.dp).clip(CircleShape).background(p.warn))
          Spacer(Modifier.width(5.dp))
          T("虚拟机多出的", 11, p.text2, lineHeight = 14, maxLines = 1)
        }
      }
      Column(
        horizontalAlignment = Alignment.End,
        modifier = Modifier.semantics(mergeDescendants = true) {
          contentDescription = "综合倍数 " + (if (overall != null) fmtRatio(overall).removePrefix("×") + " 倍" else "暂无") + "，各项倍数的几何平均"
        },
      ) {
        T("综合倍数", 11, p.text3, lineHeight = 14)
        T(if (overall != null) fmtRatio(overall) else "—", 28, p.text, FontWeight.Medium, mono = true, lineHeight = 32, ls = -0.5f)
      }
    }
    Spacer(Modifier.height(14.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
      T("对比", 13, p.text2)
      Spacer(Modifier.width(12.dp))
      SegTabs(
        listOf("安全模式", "快速模式"), sel, { sel = it }, height = 52.dp,  // 里面每段 44dp 高，够点 modifier = Modifier.weight(1f),
        badges = mapOf(1 to @Composable { Badge("Beta", height = 18.dp) }),
      )
    }
    if (!safe && rec != null && rec.cohostSelf == "0") {
      Spacer(Modifier.height(10.dp))
      Callout("这次测速程序没跑在同址里，下面的数字多半是安全模式的", Tone.Warn, Ic.Warn, CalloutStyle.Strip)
    }
    Spacer(Modifier.height(14.dp))
    if (data == null) {
      Spacer(Modifier.height(96.dp))  // 记录还在读，先占个位
    } else if (rows.isEmpty()) {
      EmptyResults(otherHasData = (if (safe) data.co else data.sec) != null, safe = safe)
    } else {
      for (r in rows) ResultRow(r, otherName)
    }
  }
}

@Composable
private fun EmptyResults(otherHasData: Boolean, safe: Boolean) {
  val p = LocalPal.current
  Column(Modifier.fillMaxWidth().padding(vertical = 18.dp), horizontalAlignment = Alignment.CenterHorizontally) {
    T(if (otherHasData) "${if (safe) "安全模式" else "快速模式"}还没测过" else "还没有测试数据", 15, p.text, FontWeight.SemiBold, lineHeight = 22)
    T(
      if (otherHasData) "切到这种运行模式、开机后点上面的「开始测试」，或用下面「两种模式对比」一次测完两种"
      else "开机后点上面的「开始测试」：手机和虚拟机各跑一遍，这里就会出现每一项的倍数",
      12, p.text3, align = TextAlign.Center, lineHeight = 18, modifier = Modifier.padding(top = 4.dp),
    )
  }
}

/** 一项：名字 + 倍数、宿主段 + 虚拟机多出的段、宿主 / 虚拟机耗时 + 另一种模式的倍数 */
@Composable
private fun ResultRow(r: LabRow, otherName: String) {
  val p = LocalPal.current
  val good = r.ratio <= 2.0
  val col = if (good) p.success else p.warn
  // 每一项上面一条细线（样稿的第一项上面也有）
  Box(Modifier.fillMaxWidth().height(1.dp).background(p.divider))
  Column(Modifier.fillMaxWidth().padding(vertical = 9.dp).semantics(mergeDescendants = true) {}) {
    Row(Modifier.fillMaxWidth().heightIn(min = 20.dp), verticalAlignment = Alignment.Bottom) {
      T(r.name, 14, p.text, FontWeight.Medium, maxLines = 1, modifier = Modifier.weight(1f))
      T(fmtRatio(r.ratio), 16, col, FontWeight.Medium, mono = true, maxLines = 1)
    }
    Spacer(Modifier.height(7.dp))
    RatioBar(r.ratio, col)
    Spacer(Modifier.height(7.dp))
    Row(Modifier.fillMaxWidth()) {
      T(fmtPair(r.host, r.vm), 11, p.text2, mono = true, lineHeight = 15, modifier = Modifier.weight(1f))
      if (r.other != null) {
        Spacer(Modifier.width(8.dp))
        T("$otherName ${fmtRatio(r.other)}", 11, p.text2, lineHeight = 15, maxLines = 1)
      }
    }
  }
}

/** 条：宿主段占 25%，虚拟机多出来的 = (倍数 - 1) × 25%（最多占满），绿 = 2 倍以内，橙 = 更慢 */
@Composable
private fun RatioBar(ratio: Double, extraColor: Color) {
  val p = LocalPal.current
  val frac = ((ratio - 1.0) * 0.25).coerceIn(0.0, 0.73).toFloat()
  Canvas(Modifier.fillMaxWidth().height(8.dp).semantics { contentDescription = "虚拟机是宿主的 ${fmtRatio(ratio).removePrefix("×")} 倍" }) {
    val r = CornerRadius(size.height / 2)
    drawRoundRect(p.card2, size = size, cornerRadius = r)
    val gap = 2.dp.toPx()
    val hw = size.width * 0.25f
    drawRoundRect(p.text3, Offset.Zero, Size(hw, size.height), r)
    val ew = size.width * frac
    if (ew > 0f) drawRoundRect(extraColor, Offset(hw + gap, 0f), Size(maxOf(ew, size.height / 2), size.height), r)
  }
}

// ---------------- Beta 功能 ----------------

@Composable
private fun BetaCard() {
  val p = LocalPal.current
  var rev by remember { mutableIntStateOf(0) }  // 开关改了 prefs 之后让这块重读
  rev
  AppState.tick
  val e = engine
  val prefs = store.prefs()
  val fast = e.runMode() == 1
  val stale = e.runModeStale()
  val held = e.current?.takeIf { e.isRunning(it) && e.recoverySafe(it) }
  ListGroup {
    ToggleRow(
      "快速模式（同址内核）",
      "系统调用快很多；理论上虚拟机里的恶意 App 能改内核内存" + if (stale) "。现在跑的是${modeLabel(e.bootMode())}，下次开机生效" else if (held != null) "。" + recoverySafeText(held) else "",
      fast, { setRunModeUi(if (it) 1 else 0); rev++ }, badge = "Beta",
    )
    ToggleRow(
      "在画面工具里显示测流畅度", "画面的「工具」里多一个「测流畅度」",
      prefs.getBoolean("smoothBtn", false),
      { prefs.edit().putBoolean("smoothBtn", it).apply(); rev++ },
      divider = false,
    )
  }
}

private var phantomAt = 0L
private var phantomVal: Boolean? = null

/** phantomLimitOff 的缓存版（反射读系统属性，界面每秒刷 5 次，3 秒内不重复读） */
private fun phantomLimitOffCached(): Boolean? {
  val now = android.os.SystemClock.elapsedRealtime()
  if (now - phantomAt > 3000L) {
    phantomVal = phantomLimitOff()
    phantomAt = now
  }
  return phantomVal
}

/** 选了快速模式又没停用子进程限制时，在 Beta 卡下面给一条提示（和卡之间隔 8dp；没提示就不占位） */
@Composable
private fun PhantomGap() {
  if (engine.runMode() == 1 && phantomLimitOffCached() == false) {
    Box(Modifier.padding(top = 8.dp)) { PhantomLimitCallout() }
  }
}

// ---------------- 开发者 ----------------

@Composable
private fun DevCard() {
  AppState.tick
  val e = engine
  val booted = e.booted()
  val dev: @Composable (androidx.compose.ui.graphics.vector.ImageVector) -> Unit = { icon -> IconTile(icon, Tone.Neutral, 36.dp, 12.dp) }
  ListGroup {
    ListRow(
      "机制测试", "手机和虚拟机内核的系统调用、缺页、进程切换", leading = { dev(Ic.Check) }, chevron = true,
      dividerInset = 68.dp, minHeight = 60.dp, onClick = { AppState.go(Route.Bench) },
    )
    ListRow(
      "网络诊断", "开机后看虚拟机的网卡和联网检测，结果在日志里", leading = { dev(Ic.Globe) }, chevron = true,
      dividerInset = 68.dp, minHeight = 60.dp, enabled = booted && !e.sceneBusy,
      onClick = {
        e.netDiagnose()
        e.current?.let { AppState.go(Route.Log(it.id)) }
      },
    )
    ListRow(
      "两种模式对比", if (e.perfBusy) "测着……" else e.compareSubtitle(), leading = { dev(Ic.Gauge) }, chevron = true,
      dividerInset = 68.dp, minHeight = 60.dp, enabled = booted && !e.perfBusy,
      onClick = {
        AppState.confirm(
          "对比两种模式？",
          "先测一次现在的模式，再重启进另一个模式测一次，约 5 分钟，期间别操作（虚拟机里的应用会被关掉，/data 不动）。" +
            "测完运行模式选项还原成你原来选的，下次开机生效。",
          "开始",
        ) { e.perfBoth() }
      },
    )
    ListRow(
      "Settings 复现并抓崩溃",
      if (e.sceneBusy) "抓着……通常 1 到 3 分钟，别操作虚拟机" else "开 Settings 和时钟、抓崩溃堆栈，结果在诊断摘要最前面",
      leading = { dev(Ic.Info) }, chevron = true, dividerInset = 68.dp, minHeight = 60.dp,
      enabled = booted && !e.sceneBusy && !e.perfBusy,
      onClick = { if (e.sceneRun()) e.current?.let { AppState.go(Route.Log(it.id)) } },
    )
    ListRow(
      "同址模式 M1", if (e.m1Busy) "测着……" else "入口往返耗时（不用开虚拟机）", leading = { dev(Ic.Chip) }, chevron = true,
      dividerInset = 68.dp, minHeight = 60.dp, enabled = !e.m1Busy && !e.gpuBusy, onClick = { e.m1Run() },
    )
    ListRow(
      "同址模式 C0", "四个未知数的探路测试", leading = { dev(Ic.Chip) }, chevron = true,
      dividerInset = 68.dp, minHeight = 60.dp, enabled = !e.m1Busy && !e.gpuBusy, onClick = { e.c0Run() },
    )
    ListRow(
      "GPU 直通 G0B", if (e.gpuBusy) (when (e.gpuRunKind) { 3 -> "QTI 单项在跑（通常 30 到 60 秒）……"; 2 -> "G0C 在跑（约 1 到 3 分钟）……"; 1 -> "测着……约 1 到 2 分钟"; else -> "G0 探路在跑（约 20 秒）……" }) else "真实 GL / Vulkan 的 ioctl 追踪和出图环路，会弹全屏测试画面，结果进诊断摘要",
      leading = { dev(Ic.Chip) }, chevron = true, dividerInset = 68.dp, minHeight = 60.dp, enabled = e.gpuBlocked() == null, onClick = { confirmGpuG0b() },
    )
    ListRow(
      "GPU 直通 G0C", if (e.gpuBusy && e.gpuRunKind == 2) "G0C 在跑（约 1 到 3 分钟）……" else if (e.gpuBusy) "别的 GPU 探路在跑……" else "五项测量：库 ABI、Vulkan 能力、每帧调用数、显存对象、句柄改写，约 1 到 3 分钟，结果进诊断摘要",
      leading = { dev(Ic.Chip) }, chevron = true, dividerInset = 68.dp, minHeight = 60.dp, enabled = e.gpuBlocked() == null, onClick = { confirmGpuG0c() },
    )
    ListRow(
      "QTI 句柄单项测试", if (e.gpuBusy && e.gpuRunKind == 3) "QTI 单项在跑（通常 30 到 60 秒）……" else if (e.gpuBusy) "别的 GPU 探路在跑……" else "只测句柄这一项，和 G0C 里的第 5 项是同一份代码，通常 30 到 60 秒",
      leading = { dev(Ic.Chip) }, chevron = true, dividerInset = 68.dp, minHeight = 60.dp, enabled = e.gpuBlocked() == null, onClick = { confirmGpuQti() },
    )
    ListRow(
      "更多开发者选项", "同址测试、渲染方式、附加内核参数", leading = { dev(Ic.Code) }, chevron = true,
      dividerInset = 68.dp, minHeight = 60.dp, divider = false, onClick = { AppState.go(Route.Developer) },
    )
  }
}

// ---------------- 测试记录 ----------------

/** 测试记录：最近一次测速的完整表（含两种模式对比），等宽字；表很宽，可以横向滑 */
@Composable
private fun HistoryDialog(onDismiss: () -> Unit) {
  val p = LocalPal.current
  val text by produceState<String?>(null) {
    value = withContext(Dispatchers.IO) {
      val e = engine
      e.perfTable ?: e.compareText() ?: "还没有测试记录。\n点「开始测试」，或用「开发者」里的「两种模式对比」。"
    }
  }
  val shape = RoundedCornerShape(Dim.R28)
  Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
    Column(
      Modifier.padding(horizontal = 20.dp).fillMaxWidth().navigationBarsPadding()
        .clip(shape).background(p.card).border(1.dp, p.border, shape).padding(20.dp),
    ) {
      T("测试记录", 17, p.text, FontWeight.Bold, lineHeight = 24)
      val box = RoundedCornerShape(Dim.R16)
      Box(
        Modifier.weight(1f, fill = false).heightIn(max = 460.dp).padding(top = 12.dp).fillMaxWidth()
          .clip(box).background(p.console).border(1.dp, p.consoleBorder, box)
          .verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState()).padding(12.dp),
      ) {
        T(text ?: "读取中…", 11, p.consoleText, mono = true, lineHeight = 16)
      }
      Spacer(Modifier.height(16.dp))
      Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        PillButton("复制", { text?.let { AppState.host.copy(it) } }, Modifier.weight(1f), PillKind.Secondary, enabled = text != null, height = 48.dp)
        PillButton("关闭", onDismiss, Modifier.weight(1f), height = 48.dp)
      }
    }
  }
}
