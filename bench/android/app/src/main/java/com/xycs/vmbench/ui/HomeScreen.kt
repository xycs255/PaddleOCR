package com.xycs.vmbench

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.util.Locale

// 首页（样稿 S01 深色 / S02 浅色，同一套组件，浅色只是换色）：
// 正在开着的那台是大卡（真画面缩略图 + 状态 + 运行时间 + 处理器 / 内存 + 进入画面 / 详情 / 关机）；
// 没开着的就放最近用的那台和「开机」；下面是全部虚拟手机和实验室入口。
// 样稿里的「画面 58 帧」没有真实的帧率数据，整块不画；处理器没数据显示「—」。
// 随引擎变的块，函数一开头读 AppState.tick（自己重组；子组件参数不变时会被跳过，所以不能只靠父级）。

@Composable
fun HomeScreen() {
  AppPage(header = { HomeHeader() }, reserveNav = true) {
    item("top") { HomeTop() }
    item("all") { HomeAll() }
    item("lab") { HomeLab() }
  }
}

/** 顶栏：应用图标 + 「虚拟安卓」 + 新建 */
@Composable
private fun HomeHeader() {
  val p = LocalPal.current
  TopHeader(
    "虚拟安卓", 19,
    trailing = { CircleIconButton(Ic.Plus, "新建虚拟手机", { newVm() }, 44.dp, border = !p.dark) },
    leading = {
      Box(Modifier.size(34.dp).clip(RoundedCornerShape(11.dp)).background(p.accent), contentAlignment = Alignment.Center) {
        AppIcon(Ic.Phone, null, p.onAccent, 20.dp)
      }
    },
  )
}

/** 开着（或正在开机）的那台；没有就 null */
private fun homeRunning(): VmConfig? {
  val e = engine
  val cur = e.current ?: return null
  return if (e.isRunning(cur) || e.busy) cur else null
}

/** 首页上放大卡的那台：开着的，没开着就最近开过的 */
private fun homeFeatured(vms: List<VmConfig>): VmConfig? = homeRunning() ?: vms.maxByOrNull { it.lastRun }

// ---------------- 上半部分：下载状态 + 大卡 ----------------

@Composable
private fun HomeTop() {
  AppState.tick
  val e = engine
  val vms = store.list()
  val run = homeRunning()
  Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
    JobCard()  // 复制、备份这类活在做：从通知点回来能看到进度、能取消
    GsiNowCard { AppState.go(Route.DownloadSystem) }  // 正在下的 / 刚下好的 GSI
    // 系统镜像在下载 / 暂停：进度、暂停 / 继续；点卡片去下载页。没做完的创建：下好了就给「继续创建」
    val creating = Setup.pending && (Setup.vmId != "" || e.job == null)  // 正在建 / 复制时不用提醒
    if (creating && Setup.ready() && e.job == null) HomeResume()
    if (e.downloading || e.dlDone > 0 || (creating && !Setup.ready())) HomeDownload(creating)
    else if (!store.image.ready() && vms.any { store.needsStock(it.system) }) {
      Callout(
        "还没下载系统镜像（Android 14，${AndroidImage.ZIP_SIZE / 1000000} MB），下载完才能开机", Tone.Warn, Ic.Download, CalloutStyle.Box,
        action = "下载" to { e.install() },
      )
    }
    when {
      run != null -> HomeHero(run)
      vms.isEmpty() -> HomeEmpty()
      else -> HomeLast(homeFeatured(vms)!!)
    }
  }
}

/** 一键创建走到一半离开了（或者 App 被关过）：系统已经下好，点了接着建那一台 */
@Composable
private fun HomeResume() {
  val p = LocalPal.current
  AppCard(radius = Dim.R24, padding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 12.dp)) {
    T("系统下好了，继续创建「${Setup.pendingName}」", 15, p.text, FontWeight.SemiBold, lineHeight = 21)
    T("上次离开时还没建。点继续就建好并开机", 13, p.text2, lineHeight = 19, modifier = Modifier.padding(top = 4.dp))
    Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
      PillButton("继续创建", { Setup.resume() }, Modifier.weight(1f), icon = Ic.Play, height = 48.dp)
      LinkButton("不建了", {
        AppState.confirm("不建「${Setup.pendingName}」了？", "下好的系统镜像留着，以后随时能新建。", "不建了") { Setup.clearPending() }
      }, tint = p.text2)
    }
  }
}

@Composable
private fun HomeDownload(creating: Boolean) {
  AppState.tick
  val p = LocalPal.current
  val e = engine
  AppCard(radius = Dim.R24, padding = PaddingValues(16.dp), onClick = {
    if (creating) Setup.resume() else {
      Setup.beginDownloadOnly()
      AppState.go(Route.Preparing)
    }
  }) {
    T(if (creating) "系统镜像 · 下好后创建「${Setup.pendingName}」" else if (store.image.ready()) "重新下载系统镜像" else "系统镜像", 15, p.text, FontWeight.SemiBold, lineHeight = 21)
    Spacer(Modifier.height(10.dp))
    ProgressBar(if (e.dlTotal > 0) e.dlDone.toFloat() / e.dlTotal else null)
    Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
      T(if (e.downloading) dlText() else (pausedText()), 13, p.text2, lineHeight = 19, modifier = Modifier.weight(1f))
      if (e.canPause()) ChipButton("暂停", { e.pauseDownload() }) else if (!e.downloading) ChipButton("继续", { e.install() })
    }
  }
}

/** 大卡：开着 / 正在开机的那台 */
@Composable
private fun HomeHero(c: VmConfig) {
  AppState.tick
  val p = LocalPal.current
  val e = engine
  val running = e.isRunning(c)
  val booted = running && e.booted()
  val shutting = running && e.shuttingDown
  // 点了开机、进程还没起来：关机 / 强制停止这时没有进程可停，按钮先灰着
  val preparing = e.busy && !running
  val phase = if (!running) VmPhase.Booting else vmPhase(c)
  // 开着的这台正在关机时画面还在，缩略图保持真画面
  val thumbPhase = if (booted) VmPhase.Running else phase
  val r = e.screenSize(c)
  val tw = 128.dp
  val th = tw * r[1] / r[0]
  AppCard(radius = Dim.R32, padding = PaddingValues(20.dp), elevated = true) {
    Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
      PhoneThumb(
        c, tw, thumbPhase, bootStep = e.stage + 1, allowLive = true, desc = if (booted) "进入${c.name}的画面" else "查看${c.name}的开机过程",
        onClick = { AppState.go(if (booted) Route.Screen(c.id) else Route.Detail(c.id)) },
      )
      Column(Modifier.weight(1f).heightIn(min = th), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        StatusPill(
          when { shutting -> PillKind2.ShuttingDown; booted -> PillKind2.Running; else -> PillKind2.Booting },
          when { shutting -> "正在关机"; booted -> "运行中"; else -> "开机中" },
        )
        T(c.name, 26, p.text, FontWeight.Bold, maxLines = 2, ls = -0.4f, lineHeight = 32, modifier = Modifier.padding(top = 2.dp))
        T(systemLine(c), 13, p.text2, maxLines = 2, lineHeight = 19)
        DetailModeChip()
        Spacer(Modifier.weight(1f))
        if (booted) {
          T("已运行", 12, p.text3)
          DetailUptime(26)
        } else {
          T("开机进度", 12, p.text3)
          MonoUnit("${e.stage.coerceIn(0, VmEngine.STAGES.size - 1) + 1}", " / ${VmEngine.STAGES.size} 步", 26, 13)
        }
      }
    }
    Spacer(Modifier.height(20.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      HomeCpuTile(Modifier.weight(1f))
      HomeMemTile(c, Modifier.weight(1f))
    }
    Spacer(Modifier.height(20.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
      if (booted) PillButton("进入画面", { AppState.go(Route.Screen(c.id)) }, Modifier.weight(1f), icon = Ic.Play)
      else PillButton("看开机过程", { AppState.go(Route.Detail(c.id)) }, Modifier.weight(1f), icon = Ic.Play)
      CircleIconButton(Ic.Settings, "详情", { AppState.go(Route.Detail(c.id)) }, 54.dp, p.card2, iconSize = 22.dp)
      CircleIconButton(
        Ic.Power, if (shutting) "强制停止" else "关机", { stopVm(c) }, 54.dp, if (p.dark) p.card2 else p.dangerBg, p.danger, iconSize = 22.dp,
        enabled = !preparing,
      )
    }
    if (preparing) T("正在准备，稍后才能停止", 12, p.text3, modifier = Modifier.padding(top = 10.dp))
  }
}

/** 处理器：每 5 秒测一次（引擎的采样线程）；没测到显示「—」不画线 */
@Composable
private fun HomeCpuTile(modifier: Modifier) {
  AppState.tick
  val p = LocalPal.current
  val cpu = engine.cpuPct
  val series = rememberSeries(5000L, 40) { engine.cpuPct.let { if (it >= 0) it.toFloat() else null } }
  MetricTile(
    "处理器", if (cpu >= 0) "$cpu%" else "—", variant = TileVariant.Compact,
    viz = { if (cpu >= 0) Sparkline(series, p.accent, null, 20.dp, yMax = 100f) else Spacer(Modifier.height(20.dp)) },
    modifier = modifier,
  )
}

/** 内存：虚拟机进程现在占的 / 这台设的大小；没读到占用就只写设的大小 */
@Composable
private fun HomeMemTile(c: VmConfig, modifier: Modifier) {
  AppState.tick
  val rss = engine.rssMb
  val cfg = remember(c.id, c.memMb) { store.memMb(c) }  // 自动内存要问系统，设置不变就不重复问
  MetricTile(
    "内存", if (rss > 0) String.format(Locale.ROOT, "%.1f", rss / 1024.0) else "—", unit = "/" + VmStore.memText(cfg),
    variant = TileVariant.Compact,
    // 固定 20dp 高，和左边处理器块的折线一样高，两块底边对齐
    viz = { Box(Modifier.height(20.dp), contentAlignment = Alignment.CenterStart) { ProgressBar(if (rss > 0 && cfg > 0) (rss.toFloat() / cfg).coerceIn(0f, 1f) else 0f, height = 5.dp) } },
    modifier = modifier,
  )
}

/** 没有开着的：放最近用的那台，主按钮「开机」 */
@Composable
private fun HomeLast(c: VmConfig) {
  AppState.tick
  val p = LocalPal.current
  val e = engine
  val phase = vmPhase(c)
  val failed = phase == VmPhase.Failed
  val why = e.cannotStart(c)
  AppCard(radius = Dim.R32, padding = PaddingValues(20.dp), elevated = true) {
    Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
      PhoneThumb(c, 88.dp, phase, allowLive = false, desc = "${c.name}的详情", onClick = { AppState.go(Route.Detail(c.id)) })
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        StatusPill(if (failed) PillKind2.Failed else PillKind2.Stopped, if (failed) "上次" + lastFailWord(c) else "已关机")
        T(c.name, 22, p.text, FontWeight.Bold, maxLines = 2, ls = -0.3f, lineHeight = 28)
        T(systemLine(c), 13, p.text2, maxLines = 2, lineHeight = 19)
        T(ago(c.lastRun), 12, p.text3)
      }
    }
    Spacer(Modifier.height(18.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
      PillButton(if (failed) "再开一次" else "开机", { startVm(c) }, Modifier.weight(1f), icon = Ic.Play, enabled = why == null)
      CircleIconButton(Ic.Settings, "详情", { AppState.go(Route.Detail(c.id)) }, 54.dp, p.card2, iconSize = 22.dp)
    }
    if (why != null) {
      T(why, 12, p.warn, lineHeight = 18, modifier = Modifier.padding(top = 10.dp))
    }
  }
}

/** 一台都没有：虚线的新建卡 */
@Composable
private fun HomeEmpty() {
  val p = LocalPal.current
  DashedCard(onClick = { newVm() }, modifier = Modifier.heightIn(min = 120.dp)) {
    Spacer(Modifier.weight(1f))
    AppIcon(Ic.Plus, null, p.accentText, 26.dp)
    Spacer(Modifier.width(10.dp))
    T("新建虚拟手机", 15, p.accentText, FontWeight.SemiBold)
    Spacer(Modifier.weight(1f))
  }
}

// ---------------- 全部虚拟手机 ----------------

@Composable
private fun HomeAll() {
  AppState.tick
  val vms = store.list()
  // 一台都没有时上面已经有一张「新建虚拟手机」，这里不再放第二个新建入口
  if (vms.isEmpty()) return
  val featured = homeFeatured(vms)
  // 大卡那台不重复列
  val others = vms.filter { it.id != featured?.id }
  Column {
    SectionTitle("全部虚拟手机", "${vms.size} 台", "同时只开一台")
    Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = Dim.Gutter), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
      for (c in others) HomeMini(c)
      HomeNewCard()
    }
  }
}

/** 小卡：缩略图（关机 / 失败的状态占位）+ 名字 + 状态一行，点进详情 */
@Composable
private fun HomeMini(c: VmConfig) {
  val p = LocalPal.current
  val phase = vmPhase(c)
  val failed = phase == VmPhase.Failed
  val line = when (phase) {
    VmPhase.Failed -> "上次" + lastFailWord(c)
    VmPhase.Stopped -> {
      val day = relTime(c.lastRun).substringBefore(' ')
      if (c.lastRun > 0) "已关机 · $day" else "还没开过机"
    }
    else -> stateText(c)
  }
  Column(
    Modifier.width(150.dp).tap({ AppState.go(Route.Detail(c.id)) }, true, Role.Button)
      .clip(RoundedCornerShape(Dim.R24)).background(p.card).padding(14.dp)
      .semantics(mergeDescendants = true) { contentDescription = "${c.name}，$line" },
    verticalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    PhoneThumb(c, 40.dp, phase, allowLive = false, desc = "", onClick = null)
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
      T(c.name, 15, p.text, FontWeight.SemiBold, maxLines = 1, lineHeight = 21)
      T(line, 12, if (failed) p.danger else p.text2, maxLines = 2, lineHeight = 17)
    }
  }
}

@Composable
private fun HomeNewCard() {
  val p = LocalPal.current
  DashedCard(onClick = { newVm() }, inset = false, modifier = Modifier.width(150.dp).height(158.dp)) {
    Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
      AppIcon(Ic.Plus, null, p.accentText, 26.dp)
      T("新建", 14, p.accentText, FontWeight.Medium)
    }
  }
}

// ---------------- 实验室入口 ----------------

@Composable
private fun HomeLab() {
  val p = LocalPal.current
  AppCard(
    modifier = Modifier.padding(top = 14.dp), radius = Dim.R24, padding = PaddingValues(horizontal = 18.dp, vertical = 16.dp),
    onClick = { AppState.selectTab(Route.Lab) },
  ) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      IconTile(Ic.Flask, Tone.Accent, 44.dp, 14.dp)
      Spacer(Modifier.width(14.dp))
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        T("测一测这台手机能跑多快", 15, p.text, FontWeight.SemiBold)
        T("实验室 · 宿主和虚拟机跑同一组测试，给出倍数", 12, p.text2, lineHeight = 17)
      }
      Spacer(Modifier.width(8.dp))
      AppIcon(Ic.Chevron, null, p.text3, 18.dp)
    }
  }
}
