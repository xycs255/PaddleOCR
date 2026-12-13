package com.xycs.vmbench

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

// 一键创建 · 进度（样稿 S07）：下载系统 → 创建虚拟手机 → 第一次开机。
// 推进的逻辑（CreateDriver）和旧页面一模一样，只换了界面；数字都来自引擎（下载量、复制量、开机第几步），没有预估时间。

/** 手机缩略图里的颜色不分主题 */
private val Dk = Pal(true)

/** 现在走到哪一步：0 下载 / 1 创建 / 2 第一次开机 */
private fun createStep(imgReady: Boolean, c: VmConfig?) = when {
  !imgReady -> 0
  c == null -> 1
  else -> 2
}

/** 用户点了「暂停」：下载线程抛的就是这句（AndroidImage），不是出错 */
private fun dlPaused() = engine.dlError == "已暂停"

@Composable
fun CreatingScreen() {
  CreateDriver()
  val p = LocalPal.current
  AppPage(
    header = { BackHeader("正在创建", onBack = { AppState.reset() }) },
    bottomBar = { LiveTick { CreateActions() } },
  ) {
    item("card") { LiveTick { ProgressCard() } }
    item("steps") { LiveTick { StepsCard() } }
    item("notify") { NotifyRow() }
    item("tip") {
      Row(Modifier.padding(start = Dim.TextGutter, end = Dim.TextGutter, top = 16.dp)) {
        AppIcon(Ic.Plug, null, p.text3, 18.dp, Modifier.padding(top = 1.dp))
        Spacer(Modifier.width(10.dp))
        T("插着电、别锁屏会更快；下载断了会接着下", 13, p.text2, lineHeight = 20)
      }
    }
  }
}

/** 推进：下载 → 创建 → 开机（原样搬自旧页面）。只读 tick 的这一小块会重画，页面其他地方不跟着动 */
@Composable
private fun CreateDriver() {
  val t = AppState.tick
  val e = engine
  val imgReady = store.image.ready()
  val c = Setup.vmId?.let { store.find(it) }
  LaunchedEffect(t, imgReady, Setup.vmId) {
    if (!imgReady) {
      if (!e.downloading && e.dlError == null) e.install()
      return@LaunchedEffect
    }
    if (Setup.vmId == null) {
      if (e.job == null) {
        Setup.vmId = ""  // 正在建
        createFromDraft { made ->
          Setup.vmId = made.id
          if (store.prefs().getBoolean("notifyBoot", true)) AppState.host.requestNotifications()
        }
      }
      return@LaunchedEffect
    }
    if (c != null && !Setup.started && e.job == null && !e.running()) {
      Setup.started = true
      startVm(c, openDetail = false)
      if (!Setup.welcome) AppState.reset(Route.Detail(c.id))
    }
  }
}

/**
 * 总进度 0..1：下载占 0–50%，创建 50–55%，第一次开机 55–100%。
 * 每一段里的比例都是真实读数，但各段的权重是估的（不是真的「完成了百分之几」），所以只当个大致的量。
 */
private fun overall(step: Int, c: VmConfig?): Float {
  val e = engine
  val f = when (step) {
    0 -> if (e.dlTotal > 0) 0.5f * e.dlDone / e.dlTotal else 0f
    1 -> 0.5f + (if (Setup.copyAll > 0) 0.05f * Setup.copyDone / Setup.copyAll else 0f)
    else -> when {
      c == null -> 0.55f
      e.isRunning(c) && e.booted() -> 1f
      e.isRunning(c) -> 0.55f + 0.45f * (e.stage + 1) / VmEngine.STAGES.size
      else -> 0.55f
    }
  }
  return f.coerceIn(0f, 1f)
}

/** 草稿的「Android 14 原版 · KernelSU」（还没建出来时用；复制就用被复制那台的） */
private fun draftSystemLine(): String {
  val d = AppState.draft
  val src = d.cloneFrom?.let { store.find(it) }
  if (src != null) return systemLine(src)
  val sys = if (d.system == VmConfig.STOCK) "Android 14 原版"
  else store.gsis().firstOrNull { VmConfig.gsi(it.id()) == d.system }?.title() ?: "导入的系统"
  val root = if (d.root != VmConfig.ROOT_NONE) VmStore.rootName(d.root).replace("官方 ", "") else "未装 Root"
  return "$sys · $root"
}

@Composable
private fun ProgressCard() {
  val p = LocalPal.current
  val e = engine
  val c = Setup.vmId?.let { store.find(it) }
  val step = createStep(store.image.ready(), c)
  val pct = (overall(step, c) * 100).toInt()
  val d = AppState.draft
  val src = d.cloneFrom?.let { store.find(it) }
  val name = c?.name ?: d.name
  val sys = if (c != null) systemLine(c) else draftSystemLine()
  val hw = when {
    c != null -> newVmHwLine(c.cpus, c.memMb, c.res)
    src != null -> newVmHwLine(src.cpus, src.memMb, src.res)
    else -> newVmHwLine(d.cpus, d.memMb, d.res)
  }
  val failed = c != null && !e.isRunning(c) && e.level == VmEngine.ERR
  val createFailed = step == 1 && Setup.createError != null
  val booted = c != null && e.isRunning(c) && e.booted()
  AppCard(radius = Dim.R32, padding = PaddingValues(20.dp)) {
    Row {
      Gauge(pct)
      Spacer(Modifier.width(18.dp))
      // 字体放大后名字 / 说明会变高：右列至少和手机一样高，多出来的空间把「已用时」推到底
      Column(Modifier.weight(1f).heightIn(min = 224.dp), verticalArrangement = Arrangement.SpaceBetween) {
        Column {
        when {
          step == 0 && dlPaused() -> StatusPill(PillKind2.Stopped, "已暂停")
          step == 0 && e.dlError != null -> StatusPill(PillKind2.Failed, "下载中断")
          createFailed -> StatusPill(PillKind2.Failed, "创建失败")
          step == 0 -> StatusPill(PillKind2.Booting, if (e.downloading) "下载中" else "准备中")
          step == 1 -> StatusPill(PillKind2.Booting, if (src != null) "复制中" else "创建中")
          c != null && e.isRunning(c) && e.booted() -> StatusPill(PillKind2.Running, "开机完成")
          failed -> StatusPill(PillKind2.Failed, "开机失败")
          else -> StatusPill(PillKind2.Booting, "开机中")
        }
        Spacer(Modifier.height(10.dp))
        T(name, 26, p.text, FontWeight.Bold, maxLines = 2, lineHeight = 32, ls = -0.4f)
        Spacer(Modifier.height(8.dp))
        T(sys, 13, p.text2, maxLines = 2)
        Spacer(Modifier.height(8.dp))
        T(hw, 12, p.text3, maxLines = 2)
        }
        Column {
          T("已用时", 12, p.text3)
          Elapsed(booted || failed || createFailed)
        }
      }
    }
  }
}

/** 已用时：从 Setup.startedAt 数，每秒一跳（没有预估剩余时间，估不准就不写）；done = 走完了（开机完成 / 失败），停在那一刻 */
@Composable
private fun Elapsed(done: Boolean) {
  val p = LocalPal.current
  val now by produceState(SystemClock.elapsedRealtime(), done) {
    while (!done) {
      value = SystemClock.elapsedRealtime()
      delay(1000)
    }
  }
  if (done && Setup.endedAt == 0L) Setup.endedAt = SystemClock.elapsedRealtime()
  else if (!done && Setup.endedAt != 0L) Setup.endedAt = 0L  // 重试 / 重新开始
  val end = if (done) Setup.endedAt else now
  val text = if (Setup.startedAt > 0) {
    val s = maxOf(0L, (end - Setup.startedAt) / 1000)
    if (s >= 3600) fmtHms(s) else String.format(java.util.Locale.ROOT, "%02d:%02d", s / 60, s % 60)
  } else "—"
  T(text, 26, p.text, FontWeight.Medium, mono = true, lineHeight = 32, ls = -0.5f, maxLines = 1)
}

/** 112×224 的手机，从底往上涨到总进度，中间是百分数 */
@Composable
private fun Gauge(pct: Int) {
  val shape = RoundedCornerShape(22.dp)
  val cols = listOf(0xFF5B8DEF, 0xFF3FBF8F, 0xFFF2A93B, 0xFFE8E9ED, 0xFF9B8CFF, 0xFFE66D6D, 0xFF4CB5C9, 0xFF6B7280)
  Box(
    Modifier.size(112.dp, 224.dp).clip(shape).background(LocalPal.current.thumbBg).border(3.dp, LocalPal.current.thumbBorder, shape)
      .padding(3.dp)  // 内容在边框里面（边框是画在上面的）
      .clearAndSetSemantics {
        contentDescription = "创建进度 $pct%"
        progressBarRangeInfo = ProgressBarRangeInfo(pct / 100f, 0f..1f)
      },
  ) {
    if (pct > 0) Box(
      Modifier.align(Alignment.BottomCenter).fillMaxWidth().fillMaxHeight(pct / 100f).background(Dk.accentSoft)
        .drawBehind { drawRect(Dk.accent, size = Size(size.width, 2.dp.toPx())) },
    )
    Column(
      Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 40.dp).alpha(0.55f),
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      for (r in 0 until 2) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        for (i in 0 until 4) Box(Modifier.weight(1f).aspectRatio(1f).clip(RoundedCornerShape(6.dp)).background(Color(cols[r * 4 + i])))
      }
    }
    Box(
      Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 12.dp).height(18.dp).alpha(0.7f)
        .clip(RoundedCornerShape(9.dp)).background(Dk.border),
    )
    Box(Modifier.align(Alignment.TopCenter).fillMaxWidth().padding(top = 76.dp), contentAlignment = Alignment.TopCenter) {
      TRich(
        buildAnnotatedString {
          withStyle(SpanStyle(fontFamily = Mono, fontSize = 24.sp, fontWeight = FontWeight.Medium, color = Dk.text)) { append(pct.toString()) }
          withStyle(SpanStyle(fontSize = 13.sp, color = Dk.accentText)) { append("%") }
        },
        24, Dk.text, Modifier, 1.25f,
      )
    }
  }
}

@Composable
private fun StepsCard() {
  val p = LocalPal.current
  val e = engine
  val imgReady = store.image.ready()
  val c = Setup.vmId?.let { store.find(it) }
  val step = createStep(imgReady, c)
  val cloning = AppState.draft.cloneFrom != null
  // 建好后 /data 实占多大：后台算，算好前不写
  val used by produceState<Long?>(null, c?.id, step) {
    value = if (c != null && step >= 2) withContext(Dispatchers.IO) { VmStore.usedBytes(c.userdata()) } else null
  }
  val booted = c != null && e.isRunning(c) && e.booted()
  val running = c != null && e.isRunning(c)

  AppCard(modifier = Modifier.padding(top = 12.dp), radius = Dim.R28, padding = PaddingValues(20.dp)) {
    // ① 下载系统
    StepItem(
      state = if (step > 0) StepState.Done else StepState.Current, number = 1, title = "下载系统",
      trailing = when {
        step > 0 -> "${AndroidImage.ZIP_SIZE / 1000000} MB"
        e.dlTotal > 0 -> "${e.dlDone * 100 / e.dlTotal}%"
        else -> null
      },
      detail = when {
        step > 0 -> "已经有了"
        e.downloading -> dlText()
        dlPaused() -> "已暂停，点「继续下载」接着下"
        e.dlError != null -> e.dlError
        else -> "准备中"
      },
      first = true, gutter = 32.dp,
      content = if (step == 0 && (e.dlError == null || dlPaused())) ({
        Spacer(Modifier.height(8.dp))
        ProgressBar(if (e.dlTotal > 0) e.dlDone.toFloat() / e.dlTotal else null)
      }) else null,
    )
    // ② 创建（或复制）虚拟手机
    StepItem(
      state = when {
        step < 1 -> StepState.Pending
        step == 1 -> StepState.Current
        else -> StepState.Done
      },
      number = 2, title = if (cloning) "复制虚拟手机" else "创建虚拟手机",
      trailing = if (step == 1 && Setup.copyAll > 0) "${Setup.copyDone * 100 / Setup.copyAll}%" else null,
      detail = when {
        step < 1 -> "等下载完"
        step == 1 && Setup.copyAll > 0 -> "复制 /data ${VmStore.sizeText(Setup.copyDone)} / ${VmStore.sizeText(Setup.copyAll)}"
        step == 1 && Setup.createError != null -> "没建成：${Setup.createError}"
        step == 1 -> e.job ?: "准备中"
        cloning -> "已复制" + (used?.let { " · /data 实占 ${VmStore.sizeText(it)}" } ?: "")
        else -> "/data ${VmStore.USERDATA_BYTES shr 30} GB 稀疏文件" + (used?.let { " · 实占 ${VmStore.sizeText(it)}" } ?: "")
      },
      gutter = 32.dp,
      content = if (step == 1 && Setup.copyAll > 0) ({
        Spacer(Modifier.height(8.dp))
        ProgressBar(Setup.copyDone.toFloat() / Setup.copyAll)
      }) else null,
    )
    // ③ 第一次开机
    val stage = e.stage.coerceIn(0, VmEngine.STAGES.size - 1)
    val bootFail = c != null && !running && e.level == VmEngine.ERR
    StepItem(
      state = when {
        step < 2 -> StepState.Pending
        booted -> StepState.Done
        else -> StepState.Current
      },
      number = 3, title = "第一次开机",
      detail = when {
        step < 2 -> "第一次要 2–4 分钟"
        booted -> "完成"
        running -> "第 ${stage + 1}/${VmEngine.STAGES.size} 步 · ${STEP_SHORT[stage]}"
        bootFail -> null
        else -> "准备中"
      },
      last = true, gutter = 32.dp,
      content = if (bootFail || (running && !booted)) ({
        if (bootFail) {
          T(e.status, 12, p.danger, lineHeight = 17)
        } else {
          Spacer(Modifier.height(8.dp))
          SegmentBar(
            done = stage, current = stage, height = 6.dp, gap = 4.dp,
            modifier = Modifier.semantics {
              contentDescription = "开机进度第 ${stage + 1} 步，共 ${VmEngine.STAGES.size} 步"
              progressBarRangeInfo = ProgressBarRangeInfo((stage + 1).toFloat(), 0f..VmEngine.STAGES.size.toFloat(), VmEngine.STAGES.size - 1)
            },
          )
          Spacer(Modifier.height(8.dp))
          T("第一次要 2–4 分钟，以后开机快得多", 12, p.text2, lineHeight = 17)
        }
      }) else null,
    )
  }
}

@Composable
private fun NotifyRow() {
  val on = remember { mutableStateOf(store.prefs().getBoolean("notifyBoot", true)) }
  AppCard(modifier = Modifier.padding(top = 12.dp), radius = Dim.R24, padding = PaddingValues(0.dp)) {
    ToggleRow("开机完成时通知我", checked = on.value, leading = Ic.Bell, divider = false, onChange = {
      on.value = it
      store.prefs().edit().putBoolean("notifyBoot", it).apply()
      if (it) AppState.host.requestNotifications()
    })
  }
}

/** 底下的按钮：下载时是 暂停/继续 + 取消，开机时是 看开机过程；底部一句话说清「离开这页」会怎样 */
@Composable
private fun CreateActions() {
  val p = LocalPal.current
  val e = engine
  val c = Setup.vmId?.let { store.find(it) }
  val step = createStep(store.image.ready(), c)
  Column(Modifier.fillMaxWidth().padding(start = Dim.Gutter, end = Dim.Gutter, top = 12.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
    if (step == 0) {
      Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        if (e.downloading) PillButton("暂停", { e.pauseDownload() }, Modifier.weight(1f), PillKind.Secondary, Ic.Pause)
        else PillButton("继续下载", { e.install() }, Modifier.weight(1f), PillKind.Secondary, Ic.Play)
        PillButton("取消", {
          AppState.confirm("取消下载？", "已经下载的部分会删掉。", "取消下载", danger = true) {
            e.cancelDownload()
            AppState.reset(Route.Welcome)
          }
        }, Modifier.weight(1f), PillKind.Danger)
      }
    } else if (step == 1 && Setup.createError != null) {
      // 创建 / 复制抛了错：回到「还没建」，CreateDriver 会再来一次
      PillButton("重试", {
        Setup.copyDone = 0
        Setup.copyAll = 0
        Setup.createError = null
        Setup.vmId = null
      }, Modifier.fillMaxWidth(), PillKind.Secondary, Ic.Play)
    } else if (step == 2 && c != null) {
      PillButton("看开机过程", { AppState.reset(Route.Detail(c.id)) }, Modifier.fillMaxWidth(), PillKind.Secondary, Ic.ListLines)
    }
    T(
      if (step == 2) "可以离开这页，开机会在后台接着做" else "可以先离开这页：下载在后台接着做，回到这页才会继续创建",
      12, p.text3, align = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.fillMaxWidth(),
    )
  }
}
