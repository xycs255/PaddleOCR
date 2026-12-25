package com.xycs.vmbench

import android.os.SystemClock
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import java.util.Calendar
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

// 详情页（样稿 S03 运行中 + 派生的已关机）。开机中 S04 在 DetailBooting.kt，开机失败 S05 在 DetailFailed.kt。
// 数据都来自引擎 / 存储；样稿里的帧率、磁盘读写没有对应的真实数据，整块不画。
// 约定：随虚拟机状态变的块，函数一开头读 AppState.tick（自己重组，不靠父级；子组件参数不变时会被跳过）。

@Composable
fun DetailScreen(c: VmConfig) {
  // 按这台现在的阶段分页；只有阶段变了才重组，随时间变的内容由各块自己读 tick
  val mode by remember(c.id) { derivedStateOf { AppState.tick; detailMode(c) } }
  when (mode) {
    DetailMode.Running -> DetailRunning(c)
    DetailMode.Stopped -> DetailRunning(c)
    DetailMode.Booting -> DetailBooting(c)
    DetailMode.Failed -> DetailFailed(c)
  }
}

private enum class DetailMode { Running, Stopped, Booting, Failed }

private fun detailMode(c: VmConfig): DetailMode {
  val e = engine
  // 点了开机、进程还没起来的那一小段也算开机中
  if (e.busy && !e.isRunning(c) && e.active()?.id == c.id) return DetailMode.Booting
  return when (vmPhase(c)) {
    VmPhase.Running -> DetailMode.Running
    VmPhase.Booting -> DetailMode.Booting
    VmPhase.ShuttingDown -> if (e.booted()) DetailMode.Running else DetailMode.Booting
    VmPhase.Failed -> DetailMode.Failed
    VmPhase.Stopped -> DetailMode.Stopped
  }
}

// ---------------- 几个页共用的小东西 ----------------

/** 顶栏：返回 + 这台的名字 + 「更多操作」 */
@Composable
internal fun DetailHeader(c: VmConfig) {
  AppState.tick  // 改名后标题跟着变
  BackHeader(c.name, trailing = { CircleIconButton(Ic.MoreV, "更多操作", { showDetailMenu(c) }, 44.dp) })
}

/** 更多操作：重命名 / 去设置 / 小窗 / 删除这台 */
internal fun showDetailMenu(c: VmConfig) {
  AppState.choose(c.name, listOf("重命名", "去设置", "小窗", "删除这台"), -1) { i ->
    when (i) {
      0 -> renameVm(c) { AppState.refresh() }
      1 -> AppState.go(Route.VmSettings(c.id))
      2 -> AppState.go(Route.Floating(c.id))
      3 -> deleteVmConfirm(c)
    }
  }
}

/** 小节标题：左边说明字，右边一小句（hint）或者一个按钮（trailing）。样稿 13/500 说明色 */
@Composable
internal fun DetailLabel(text: String, right: String? = null, trailing: (@Composable () -> Unit)? = null) {
  val p = LocalPal.current
  Row(
    Modifier.fillMaxWidth().padding(
      start = Dim.TextGutter, end = if (trailing != null) 8.dp else Dim.TextGutter,
      top = if (trailing != null) 8.dp else 18.dp, bottom = if (trailing != null) 0.dp else 8.dp,
    ),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    T(text, 13, p.text2, FontWeight.Medium, maxLines = 1, modifier = Modifier.weight(1f))
    if (right != null) T(right, 12, p.text3, maxLines = 1)
    if (trailing != null) trailing()
  }
}

/** 卡片里的 1dp 分隔线 */
@Composable
internal fun DetailDivider() {
  Box(Modifier.fillMaxWidth().height(1.dp).background(LocalPal.current.divider))
}

private fun detailElapsedNow(): Long =
  if (engine.startedAt > 0) (SystemClock.elapsedRealtime() - engine.startedAt) / 1000 else 0L

/** 开机后经过的秒数，每秒更新一次。只在读它的那一小块里重组，别在页面根上读 */
@Composable
internal fun rememberElapsedSec(): State<Long> {
  val s = remember { mutableLongStateOf(detailElapsedNow()) }
  LaunchedEffect(Unit) {
    while (true) {
      s.longValue = detailElapsedNow()
      delay(1000)
    }
  }
  return s
}

/** 01:12:03 */
internal fun fmtClock(sec: Long): String {
  val s = maxOf(0L, sec)
  return String.format(Locale.ROOT, "%02d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
}

/** 12月9日 11:48 */
internal fun fmtDateTime(ms: Long): String {
  val t = Calendar.getInstance().apply { timeInMillis = ms }
  return String.format(Locale.ROOT, "%d月%d日 %02d:%02d", t.get(Calendar.MONTH) + 1, t.get(Calendar.DAY_OF_MONTH), t.get(Calendar.HOUR_OF_DAY), t.get(Calendar.MINUTE))
}

/** 已运行 + 等宽的时钟（每秒走一次） */
@Composable
internal fun DetailUptime(size: Int = 26) {
  val s by rememberElapsedSec()
  T(fmtClock(s), size, LocalPal.current.text, FontWeight.Medium, mono = true, ls = -0.5f, maxLines = 1)
}

/** 「开机用了 92 秒」：数字用等宽、白字 */
@Composable
internal fun DetailNumLine(before: String, num: String, after: String) {
  val p = LocalPal.current
  val s = buildAnnotatedString {
    append(before)
    withStyle(SpanStyle(fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Medium, color = p.text)) { append(num) }
    append(after)
  }
  TRich(s, 12, p.text2)
}

/** 现在选的运行方式的标签：快速模式 ⚡ / 安全模式 🛡 */
@Composable
internal fun DetailModeChip() {
  ModeChip(runModeLabel(), if (runModeIsBeta()) Ic.Bolt else Ic.ShieldCheck)
}

/** 手机现在可用的内存（MB）：后台每 3 秒问一次系统（binder），没问到前是 null。别在重组里直接调 store.availRamMb() */
@Composable
internal fun rememberAvailRamMb(): State<Long?> = produceState<Long?>(null) {
  while (true) {
    value = withContext(Dispatchers.IO) { store.availRamMb() }
    delay(3000)
  }
}

private fun fmtGb(mb: Long): String = String.format(Locale.ROOT, "%.1f GB", mb / 1024.0)

// ---------------- 运行中 / 已关机 ----------------

@Composable
private fun DetailRunning(c: VmConfig) {
  // 运行中和已关机共用这一页；哪些块出现由 DetailBlocks 里按引擎状态定
  AppPage(header = { DetailHeader(c) }) {
    item("status") { DetailStatusCard(c) }
    item("tabs") { VmTabs(c, VmTab.Overview) }
    item("err") { DetailErrNote(c) }
    item("recovery") { RecoveryCallout(c) }
    item("mem-hint") { MemHintCard(c, Modifier.padding(top = 12.dp)) }
    item("body") { DetailBlocks(c) }
  }
}

/** 没有开机完成的状态下引擎报错（比如 zygote 反复退出）：提示 + 看日志 */
@Composable
internal fun DetailErrNote(c: VmConfig) {
  AppState.tick
  val e = engine
  if (e.isRunning(c) && e.level == VmEngine.ERR) {
    Column(Modifier.padding(top = 12.dp)) {
      Callout(e.status, Tone.Danger, Ic.Warn, CalloutStyle.Box, action = "看日志" to { AppState.go(Route.Log(c.id)) })
    }
  }
}

/** 上次开着这台时手机内存不够、App 被关了：说一句，点一下改小内存。不点就什么也不改 */
@Composable
internal fun MemHintCard(c: VmConfig, modifier: Modifier = Modifier) {
  AppState.tick
  val p = LocalPal.current
  val m = engine.memHint(c) ?: return
  val total = remember { store.totalRamMb() }
  val to = MemHint.advice(m.mem, total)
  AppCard(modifier, radius = Dim.R24, padding = PaddingValues(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 10.dp)) {
    T("${m.text(c.name, total)}（${relTime(m.at)}）", 13, p.text, lineHeight = 20)
    Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
      if (to >= 0) PillButton(MemHint.button(to, total), {
        if (!refuseModify(c)) {
          c.memMb = to
          c.save()
          engine.memHintClear(c)
          AppState.host.toast("「${c.name}」下次开机用 ${VmStore.memText(store.memMb(c))} 内存")
        }
      }, Modifier.weight(1f), height = 44.dp) else Spacer(Modifier.weight(1f))
      LinkButton("知道了", { engine.memHintClear(c) }, tint = p.text2)
    }
  }
}

/** 自动换过开机方式：说清楚换了什么，点一下按原来的再试。开机途中只说一句，按钮等到桌面或者关机以后才给 */
@Composable
internal fun RecoveryCallout(c: VmConfig) {
  AppState.tick
  val e = engine
  val running = e.isRunning(c)
  val way = e.recoveryWay(c)
  Column(Modifier.padding(top = if (way != null || e.bootSlow(c)) 12.dp else 0.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
    if (e.bootSlow(c)) Callout(BootDoctor.slowText(), Tone.Warn, Ic.Info, CalloutStyle.Box)
    if (way != null) Callout(
      (if (running) "这次自动换了方式：" else "下次开机自动换方式：") + way + "。你的设置没改", Tone.Warn, Ic.Info, CalloutStyle.Box,
      action = if (e.busy && e.active()?.id == c.id || running && !e.booted()) null else recoveryRetry(c),
    )
  }
}

/** 「按原来的方式再试」按钮 */
internal fun recoveryRetry(c: VmConfig): Pair<String, () -> Unit> = "按原来的方式再试" to {
  engine.recoveryForget(c)
  AppState.host.toast(if (engine.isRunning(c)) "下次开机按原来的方式" else "再开机就按原来的方式")
}

/** 选的快速模式没生效，是因为自动恢复：给有运行模式选项的几页 */
internal fun recoverySafeText(c: VmConfig) = "自动恢复：「${c.name}」先用安全模式。想用快速模式，到它的概览里点「按原来的方式再试」"

/** 状态卡之后的内容：开着 = 实时状态 + 快捷操作 + 配置；关着 = 存储 + 配置 */
@Composable
private fun DetailBlocks(c: VmConfig) {
  AppState.tick
  val live = engine.isRunning(c) && engine.booted()
  Column {
    if (live) {
      val using = privacyNow(c)
      if (using.isNotEmpty()) Callout("虚拟机正在用：$using", Tone.Accent, Ic.ShieldCheck, CalloutStyle.Box, action = "查看" to { AppState.go(Route.Privacy(c.id)) }, modifier = Modifier.padding(top = 12.dp))
      DetailLabel("实时状态", "每几秒刷新")
      DetailTiles(c)
      DetailLabel("快捷操作")
      DetailQuick(c)
    } else {
      Spacer(Modifier.height(12.dp))
      GpuSoftCallout(c)
      PhantomLimitCallout()
      DetailLabel("存储")
      Box(Modifier.padding(horizontal = Dim.Gutter)) { DetailDiskTile(c) }
      DetailSnapshots(c)
    }
    DetailLabel("配置", trailing = { LinkButton("改硬件", { AppState.go(Route.VmSettings(c.id)) }) })
    DetailConfigCard(c)
  }
}

/** S03 状态卡：画面缩略图 + 状态 + 系统 / 内核 + 运行方式 + 已运行；下面是按钮 */
@Composable
private fun DetailStatusCard(c: VmConfig) {
  AppState.tick
  val p = LocalPal.current
  val e = engine
  val phase = vmPhase(c)
  val running = e.isRunning(c)
  val booted = running && e.booted()
  val shutting = running && e.shuttingDown
  val r = e.screenSize(c)
  val tw = 140.dp
  val th = tw * r[1] / r[0]
  // 开着的这台正在关机时画面还在，缩略图继续显示；只有没开完的才画开机占位
  val thumbPhase = if (booted) VmPhase.Running else phase
  AppCard(radius = Dim.R32, padding = PaddingValues(20.dp), elevated = true) {
    Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
      PhoneThumb(
        c, tw, thumbPhase, bootStep = e.stage + 1, allowLive = true,
        desc = if (booted) "进入${c.name}的画面" else "${c.name}的画面",
        onClick = if (booted) ({ AppState.go(Route.Screen(c.id)) }) else null,
      )
      Column(Modifier.weight(1f).heightIn(min = th), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        StatusPill(
          when { shutting -> PillKind2.ShuttingDown; running -> PillKind2.Running; else -> PillKind2.Stopped },
          when { shutting -> "正在关机"; running -> "运行中"; else -> "已关机" },
        )
        T(store.systemName(c), 13, p.text2, lineHeight = 20)
        val line2 = if (running) {
          listOfNotNull(kernelShort(), if (c.hasRoot()) VmStore.rootName(c.root).replace("官方 ", "") else null).joinToString(" · ")
        } else store.summary(c)
        if (line2.isNotEmpty()) T(line2, 13, p.text2, lineHeight = 20)
        DetailModeChip()
        Spacer(Modifier.weight(1f))
        if (running) {
          T("已运行", 12, p.text3)
          DetailUptime(26)
          if (e.bootedAfter > 0) {
            DetailDivider()
            DetailNumLine("开机用了 ", "${e.bootedAfter}", " 秒")
          } else if (c.bootSec > 0) {
            DetailDivider()
            DetailNumLine("上次开机用了 ", "${c.bootSec}", " 秒")
          }
        } else {
          T("最后一次开机", 12, p.text3)
          T(if (c.lastRun > 0) relTime(c.lastRun) else "还没开过机", 18, p.text, FontWeight.Medium, mono = c.lastRun > 0, maxLines = 1)
          if (c.bootSec > 0) {
            DetailDivider()
            DetailNumLine("上次开机用了 ", "${c.bootSec}", " 秒")
          }
        }
      }
    }
    Spacer(Modifier.height(20.dp))
    val danger = if (p.dark) p.card2 else p.dangerBg
    if (running) {
      Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        PillButton("进入画面", { AppState.go(Route.Screen(c.id)) }, Modifier.weight(1f), icon = Ic.Play, enabled = booted)
        CircleIconButton(
          Ic.Restart, "重启", { restartVm(c) }, 54.dp, p.card2, iconSize = 22.dp,
          enabled = booted && !shutting,
        )
        CircleIconButton(Ic.Power, if (shutting) "强制停止" else "关机", { stopVm(c) }, 54.dp, danger, p.danger, iconSize = 22.dp)
      }
    } else {
      val why = e.cannotStart(c)
      val other = otherRunning(c)
      PillButton(startLabel(c, "开机"), { startVm(c) }, Modifier.fillMaxWidth(), icon = Ic.Play, enabled = canPressStart(c))
      if (why != null) {
        T(
          if (other == null) why else if (waitingToStart(c)) "「${other.name}」关好后自动开这台" else "同时只能开一台，「${other.name}」现在开着",
          12, p.warn, modifier = Modifier.padding(top = 10.dp), lineHeight = 18,
        )
      }
    }
  }
}

// ---------------- 实时状态 ----------------

/** 处理器 / 内存两块并排，/data 已用一整行。没有的数（采样还没出来、没开）显示「—」，不画假的 */
@Composable
private fun DetailTiles(c: VmConfig) {
  AppState.tick
  val p = LocalPal.current
  val e = engine
  val memCfg = remember(c.id, c.memMb) { store.memMb(c) }  // 自动内存要问系统，设置不变就不重复问
  val avail by rememberAvailRamMb()
  val rss = e.rssMb
  // 处理器每 5 秒测一次（引擎的采样线程），折线也每 5 秒记一点
  val series = rememberSeries(5000L, 40) { engine.cpuPct.let { if (it >= 0) it.toFloat() else null } }
  val cpu = e.cpuPct
  Column(Modifier.padding(horizontal = Dim.Gutter), verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      MetricTile(
        "处理器", if (cpu >= 0) "$cpu%" else "—", hint = "${c.cpus} 核", variant = TileVariant.Card,
        viz = { if (cpu >= 0) Sparkline(series, p.accent, p.accentSoft, 28.dp, yMax = 100f) else Spacer(Modifier.height(28.dp)) },
        modifier = Modifier.weight(1f),
      )
      val frac = if (rss > 0 && memCfg > 0) (rss.toFloat() / memCfg).coerceIn(0f, 1f) else 0f
      MetricTile(
        "内存", if (rss > 0) String.format(Locale.ROOT, "%.1f", rss / 1024.0) else "—", unit = "/" + VmStore.memText(memCfg),
        hint = if (rss > 0 && memCfg > 0) "${(rss * 100 / memCfg).coerceAtMost(100)}%" else null, variant = TileVariant.Card,
        viz = {
          // 固定 28dp 高，和左边处理器块的折线一样高，两块底边对齐
          Box(Modifier.height(28.dp), contentAlignment = Alignment.CenterStart) {
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
              ProgressBar(frac, height = 6.dp)
              T("手机可用 " + (avail?.let { fmtGb(it) } ?: "—"), 11, p.text3, maxLines = 1)
            }
          }
        },
        modifier = Modifier.weight(1f),
      )
    }
    DetailDiskTile(c)
  }
}

/** 这台的 /data 实际占了多少（后台算，每 10 秒一次；文件是稀疏的，只算有数据的块） */
@Composable
private fun DetailDiskTile(c: VmConfig) {
  val used by produceState<Long?>(null, c.id) {
    while (true) {
      value = withContext(Dispatchers.IO) { VmStore.usedBytes(c.userdata()) }
      delay(10_000)
    }
  }
  val u = used
  val parts = if (u != null) sizeParts(u) else null
  MetricTile(
    "/data 已用", parts?.first ?: "—", unit = parts?.let { " " + it.second }, hint = "共 ${VmStore.USERDATA_BYTES shr 30} GB",
    variant = TileVariant.Card,
    viz = { ProgressBar(if (u != null) (u.toFloat() / VmStore.USERDATA_BYTES).coerceIn(0f, 1f) else 0f, height = 6.dp) },
    modifier = Modifier.fillMaxWidth(),
  )
}

/** 关着时的快照入口（快照只有关机才能拍、能恢复）+ 正在做的后台活 */
@Composable
private fun DetailSnapshots(c: VmConfig) {
  val n by rememberSnapCount(c)
  JobCard(Modifier.padding(top = 8.dp))
  ListGroup(Modifier.padding(top = 8.dp), radius = Dim.R24) {
    ListRow(
      "快照", "存下现在的样子，装坏了能回来", value = snapCountText(n), chevron = true, divider = false,
      onClick = { AppState.go(Route.Snapshots(c.id)) },
    )
  }
}

// ---------------- 快捷操作 ----------------

@Composable
private fun DetailQuick(c: VmConfig) {
  AppState.tick
  Column(Modifier.padding(horizontal = Dim.Gutter), verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      DetailQuickTile(Ic.Apk, if (engine.importing) "安装中…" else "装 APK", { importApk() }, Modifier.weight(1f))
      DetailQuickTile(Ic.Camera, "截图", { screenshot() }, Modifier.weight(1f))
      DetailQuickTile(Ic.Document, "传文件", { AppState.go(Route.Transfer(c.id)) }, Modifier.weight(1f))
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      DetailQuickTile(Ic.Terminal, "终端", { AppState.go(Route.Log(c.id)) }, Modifier.weight(1f))
      DetailQuickTile(Ic.SnapshotArrow, "快照", { AppState.go(Route.Snapshots(c.id)) }, Modifier.weight(1f))
      DetailQuickTile(Ic.Clipboard, "剪贴板", { AppState.go(Route.Transfer(c.id)) }, Modifier.weight(1f))
    }
    PillButton("一键自检", { AppState.go(Route.SelfCheck(c.id)) }, Modifier.fillMaxWidth(), PillKind.Tint, Ic.Pulse, height = 48.dp)
  }
}

@Composable
private fun DetailQuickTile(icon: ImageVector, label: String, onClick: () -> Unit, modifier: Modifier, future: Boolean = false) {
  val p = LocalPal.current
  Box(
    modifier.height(100.dp).tap(onClick, true, Role.Button).clip(RoundedCornerShape(Dim.R22)).background(p.card)
      .semantics(mergeDescendants = true) { contentDescription = if (future) "$label，以后" else label },
    contentAlignment = Alignment.Center,
  ) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
      IconTile(icon, if (future) Tone.Neutral else Tone.Accent, 44.dp, 15.dp)
      T(label, 13, if (future) p.text2 else p.text, maxLines = 1, align = TextAlign.Center)
    }
    if (future) Box(Modifier.align(Alignment.TopEnd).padding(8.dp)) { Badge("以后", Tone.Accent, 18.dp) }
  }
}

// ---------------- 配置 ----------------

@Composable
private fun DetailConfigCard(c: VmConfig) {
  AppState.tick
  val p = LocalPal.current
  val e = engine
  // 开着且开完：直接读引擎（便宜）；没开 / 没开完：要读 init_boot 解包，放后台，换了这台或开关机才重算
  val live = e.isRunning(c) && e.booted()
  val stoppedKsu by produceState("", c.id, live, c.root) { if (!live) value = withContext(Dispatchers.IO) { ksuState(c) } }
  ListGroup(radius = Dim.R24) {
    DetailCfgRow("系统", null, true) { T(store.systemName(c), 14, p.text, maxLines = 2, align = TextAlign.End) }
    DetailCfgRow("硬件", null, true) { T(store.summary(c), 13, p.text, mono = true, maxLines = 2, align = TextAlign.End) }
    DetailCfgRow("引擎", { AppState.go(Route.Engine(c.id)) }, true) {
      val g = VmEngine.GFX_MODE_NAME[e.gfxMode.coerceIn(0, VmEngine.GFX_MODE_NAME.size - 1)]
      T(runModeLabel() + " · " + g, 14, p.text, maxLines = 2, align = TextAlign.End)
    }
    DetailCfgRow("隐私", { AppState.go(Route.Privacy(c.id)) }, true) {
      T(privacySub(c), 14, if (privacyNow(c).isEmpty()) p.text else p.accentText, maxLines = 2, align = TextAlign.End)
    }
    DetailCfgRow("Root", { AppState.go(Route.Ksu(c.id)) }, false) {
      val st = if (live) ksuState(c) else stoppedKsu
      when {
        // 没开着：init_boot 里装了就只写「已装 …」（它自己就带名字），不再重复写一遍
        !live && st.startsWith("已装") -> T(st, 14, p.text, maxLines = 1)
        !c.hasRoot() -> T("无 Root", 14, p.text2)
        else -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
          T(VmStore.rootName(c.root).replace("官方 ", ""), 14, p.text, maxLines = 1)
          if (st == "工作中") StatusPill(PillKind2.Running, "工作中", mini = true) else if (st.isNotEmpty()) T(st, 12, p.text3, maxLines = 1)
        }
      }
    }
  }
}

/** 配置里的一行：左 40dp 宽的说明字，右边值靠右；可点的带 › */
@Composable
private fun DetailCfgRow(label: String, onClick: (() -> Unit)?, divider: Boolean, value: @Composable () -> Unit) {
  val p = LocalPal.current
  val line = p.divider
  Row(
    Modifier.fillMaxWidth().heightIn(min = 56.dp).tap(onClick, true, Role.Button)
      .drawBehind {
        if (divider) drawLine(line, Offset(70.dp.toPx(), size.height - 0.5f), Offset(size.width, size.height - 0.5f), 1.dp.toPx())
      }
      .padding(horizontal = 18.dp, vertical = 8.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    T(label, 14, p.text2, modifier = Modifier.width(40.dp), maxLines = 1)
    Spacer(Modifier.width(12.dp))
    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) { value() }
    if (onClick != null) {
      Spacer(Modifier.width(6.dp))
      AppIcon(Ic.Chevron, null, p.text3, 18.dp)
    } else Spacer(Modifier.width(24.dp))
  }
}
