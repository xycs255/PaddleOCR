package com.xycs.vmbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

// 详情 · 开机中（样稿 S04）：第 N / 10 步、10 段进度、已用时、10 步清单、开好后自动进入画面。
// 步骤名用 STEP_SHORT，每步用时 = 引擎记的 stageAt[] 的差；没走到的步骤显示「—」。

@Composable
fun DetailBooting(c: VmConfig) {
  AppPage(header = { DetailHeader(c) }) {
    item("card") { BootCard(c) }
    item("tabs") { VmTabs(c, VmTab.Overview) }
    item("err") { DetailErrNote(c) }
    item("recovery") { RecoveryCallout(c) }
    item("steps-h") { DetailLabel("开机步骤", "耗时 · 秒") }
    item("steps") { BootSteps() }
    item("auto") { BootAutoEnter(c) }
  }
}

/** 开机进度卡：缩略图（圆环 n/10，图形起来后换成真画面）+ 第几步 + 10 段条 + 已用时 + 两个按钮 */
@Composable
private fun BootCard(c: VmConfig) {
  AppState.tick
  val p = LocalPal.current
  val e = engine
  val stage = e.stage.coerceIn(0, VmEngine.STAGES.size - 1)
  val n = VmEngine.STAGES.size
  val shutting = e.shuttingDown
  val r = e.screenSize(c)
  val tw = 140.dp
  val th = tw * r[1] / r[0]
  val phase = if (shutting) VmPhase.ShuttingDown else VmPhase.Booting
  val live = e.isRunning(c) && e.stage >= 8
  AppCard(radius = Dim.R32, padding = PaddingValues(20.dp), elevated = true) {
    Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
      PhoneThumb(
        c, tw, phase, bootStep = stage + 1, allowLive = true,
        desc = if (live) "进入${c.name}的画面" else "画面还没出来，开机进度第 ${stage + 1} 步，共 $n 步",
        onClick = if (live) ({ AppState.go(Route.Screen(c.id)) }) else null,
      )
      Column(Modifier.weight(1f).heightIn(min = th), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        StatusPill(if (shutting) PillKind2.ShuttingDown else PillKind2.Booting, if (shutting) "正在关机" else "开机中")
        Column {
          val head = buildAnnotatedString {
            withStyle(SpanStyle(fontSize = 18.sp, fontWeight = FontWeight.Bold, color = p.text)) { append("第 ") }
            withStyle(SpanStyle(fontSize = 18.sp, fontWeight = FontWeight.Bold, color = p.text, fontFamily = FontFamily.Monospace)) { append("${stage + 1}") }
            withStyle(SpanStyle(fontSize = 18.sp, fontWeight = FontWeight.Bold, color = p.text)) { append(" / $n 步") }
          }
          TRich(head, 18, p.text, lineHeight = 1.35f)
          T("· ${STEP_SHORT[stage]}", 13, p.text2, lineHeight = 19)
        }
        SegmentBar(
          total = n, done = stage, current = stage,
          modifier = Modifier.semantics { contentDescription = "开机进度第 ${stage + 1} 步，共 $n 步" },
        )
        Spacer(Modifier.weight(1f))
        T("已用时", 12, p.text3)
        BootElapsed(c)
        DetailDivider()
        Row(verticalAlignment = Alignment.Top) {
          AppIcon(Ic.Bell, null, p.text2, 14.dp, Modifier.padding(top = 2.dp))
          Spacer(Modifier.width(8.dp))
          // 通知开着才说「好了会通知你」
          // （系统层面把本 App 的通知关了的，也不能许诺「会通知」；通知开关每次进页面查一次）
          val sysNotify = remember { runCatching { store.ctx.getSystemService(android.app.NotificationManager::class.java).areNotificationsEnabled() }.getOrDefault(true) }
          val notify = store.prefs().getBoolean("notifyBoot", true) && sysNotify
          T(if (notify) "可以切到别的 App，好了会通知你" else "可以切到别的 App，开机在后台继续", 12, p.text2, lineHeight = 18, modifier = Modifier.weight(1f))
        }
      }
    }
    Spacer(Modifier.height(20.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
      PillButton("看完整日志", { AppState.go(Route.Log(c.id)) }, Modifier.weight(1f), kind = PillKind.Secondary, icon = Ic.Terminal)
      PillButton(
        "强制停止",
        { AppState.confirm("强制停止？", "开机还没完成，直接结束虚拟机。", "强制停止", danger = true) { engine.forceStop() } },
        Modifier.weight(1f), kind = PillKind.Danger, icon = Ic.Stop,
      )
    }
    // 进程还没起来：两次开机之间说清楚刚才怎么了，按了停止说正在停（开机线程走到下一步才停）
    if (e.busy && !e.isRunning(c)) T(e.status, 12, if (e.retrying()) p.warn else p.text3, lineHeight = 18, modifier = Modifier.padding(top = 10.dp))
  }
}

/** 已用时：每秒走一次；「/ 上次 N 秒」只在这台记过上一次的开机用时时才有 */
@Composable
private fun BootElapsed(c: VmConfig) {
  val p = LocalPal.current
  val s by rememberElapsedSec()
  Column {
    MonoUnit("$s", " 秒", 26, 13)
    // 上次的用时单独一行：三位数的秒数也不会被挤掉
    if (c.bootSec > 0) T("上次 ${c.bootSec} 秒", 12, p.text3, maxLines = 1)
  }
}

/** 10 步清单：走完的写用时（秒），正在做的标「进行中」并写已经等了几秒，没到的写「—」 */
@Composable
private fun BootSteps() {
  AppState.tick
  val e = engine
  val stage = e.stage
  val n = VmEngine.STAGES.size
  val el by rememberElapsedSec()
  AppCard(radius = Dim.R24, padding = PaddingValues(horizontal = 18.dp, vertical = 8.dp)) {
    for (i in 0 until n) {
      val st = when {
        i < stage -> StepState.Done
        i == stage -> StepState.Current
        else -> StepState.Pending
      }
      val trailing = when (st) {
        // 这一步用的时间 = 下一步出现的时刻 - 这一步出现的时刻
        StepState.Done -> String.format(Locale.ROOT, "%.1f", maxOf(0.0, e.stageAt[i + 1] - e.stageAt[i]))
        // 这一步已经走了几秒（stageAt 从进程起算，已用时同源；整秒）
        StepState.Current -> "${maxOf(0L, el - e.stageAt[i].toLong())}"
        StepState.Pending -> "—"
      }
      val title = if (st == StepState.Current) STEP_SHORT[i] + " · 进行中" else STEP_SHORT[i]
      val state = when (st) { StepState.Done -> "已完成"; StepState.Current -> "进行中"; StepState.Pending -> "还没到" }
      // 读屏：整行合成一句，分得清完成 / 进行中 / 没到
      Box(Modifier.semantics(mergeDescendants = true) { contentDescription = "第 ${i + 1} 步 ${STEP_SHORT[i]}，$state" }) {
        StepItem(st, i + 1, title, trailing, first = i == 0, last = i == n - 1)
      }
    }
  }
}

/** 「开好后自动进入画面」：只管这一次开机，没动过就用这台自己的设置（c.autoEnter） */
@Composable
private fun BootAutoEnter(c: VmConfig) {
  AppCard(modifier = Modifier.padding(top = 12.dp), radius = Dim.R24, padding = PaddingValues(0.dp)) {
    ToggleRow(
      "开好后自动进入画面", "只对这次开机生效", AppState.autoEnterOnce ?: c.autoEnter,
      { AppState.autoEnterOnce = it }, divider = false,
      modifier = Modifier.heightIn(min = 64.dp),
    )
  }
}
