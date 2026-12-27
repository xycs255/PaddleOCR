package com.xycs.vmbench

import android.app.NotificationManager
import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.util.Locale

// 开机中（v147 样稿 FBooting）：手机图（六段圆环，图形起来后换成真画面）、正在做什么、六步清单、看日志 / 停止开机。
// 引擎记的是十步，界面并成六步（bootStep6）；每步用了几秒 = stageAt[] 的差。

/** 大字写的「正在……」，下标和 BOOT_STEPS 一样 */
private val DOING = arrayOf("正在准备系统", "正在启动内核", "正在启动安卓", "正在打开你的数据", "正在准备运行应用", "正在打开画面")

/** 六步各从引擎的哪一步开始（第 0 步在进程起来以前，没有时刻） */
private val FROM = intArrayOf(-1, 0, 2, 3, 4, 7, VmEngine.DONE)

private data class BootHead(val name: String, val stopping: Boolean, val stage: Int, val live: Boolean) {
  val step: Int get() = if (stage < 0) 0 else bootStep6(stage).coerceAtMost(5)
}

@Composable
fun DetailBooting(c: VmConfig, fact: State<VmFact>) {
  val head by remember(c.id) {
    derivedStateOf {
      AppState.tick
      val e = engine
      val up = e.isRunning(c)
      BootHead(c.name, e.shuttingDown, if (up) e.stage else -1, up && e.stage >= 8)
    }
  }
  AppPage(header = { DetailHeader(c) }, bottomBar = { BootBar(c, head.stopping) }) {
    item("head") { BootTop(c, head, fact) }
    item("say") { BootSay(c, head) }
    item("steps") { BootSteps(head) }
    item("notes") {
      Column {
        DetailErrNote(c)
        QuickBackCallout(c)
        RecoveryCallout(c)
      }
    }
    item("auto") { BootAutoEnter(c) }
  }
}

@Composable
private fun BootTop(c: VmConfig, h: BootHead, fact: State<VmFact>) {
  val p = LocalPal.current
  PhoneHead(112.dp, 24.dp, 150.dp, { w ->
    PhoneThumb(
      c, w, if (h.stopping) VmPhase.ShuttingDown else VmPhase.Booting, bootStep = h.stage + 1, allowLive = true,
      desc = if (h.live) "进入${h.name}的画面" else "画面还没出来，开机第 ${h.step + 1} 步，共 6 步",
      onClick = if (h.live) ({ AppState.go(Route.Screen(c.id)) }) else null,
    )
  }) { m ->
    Column(m, verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically)) {
      StatusPill(if (h.stopping) PillKind2.ShuttingDown else PillKind2.Booting, if (h.stopping) "正在停" else "开机中")
      Txt(h.name, Ty.PhoneName, modifier = Modifier.sharedName(c.id, h.name, Ty.PhoneName).semantics { heading() }, maxLines = 3)
      if (fact.value.system.isNotEmpty()) Txt(fact.value.system, Ty.Value, p.grey)
      if (h.stage >= 0) BootTimes(c)
    }
  }
}

/** 「10:23 开始，已用 48 秒」和上次用了多久 */
@Composable
private fun BootTimes(c: VmConfig) {
  val p = LocalPal.current
  val s by rememberElapsedSec()
  val at = remember(engine.startedAt) { System.currentTimeMillis() - (SystemClock.elapsedRealtime() - engine.startedAt) }
  Txt("${clock(at)} 开始，已用 $s 秒", Ty.Value, p.grey)
  if (c.bootSec > 0) Txt("上次用了 ${c.bootSec} 秒", Ty.Value, p.grey)
}

@Composable
private fun BootSay(c: VmConfig, h: BootHead) {
  val p = LocalPal.current
  // 通知开着、手机也没关本 App 的通知，才许诺「会通知你」
  val notify = rememberOff(false) {
    store.prefs().getBoolean("notifyBoot", true) && store.ctx.getSystemService(NotificationManager::class.java).areNotificationsEnabled()
  }
  Column(Modifier.padding(horizontal = Dim.Edge).padding(top = 20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Txt(if (h.stopping) "正在停下来" else DOING[h.step], Ty.Say, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite; heading() })
    if (!h.stopping) Txt(
      "第 ${h.step + 1} 步，共 6 步。" + if (notify) "可以先去做别的，开好会通知你。" else "可以先去做别的，开机会在后台继续。", Ty.Body, p.grey,
    )
    BootStatus(c)
  }
}

/** 进程还没起来：两次开机之间说清楚刚才怎么了，按了停止说正在停（开机线程走到下一步才停） */
@Composable
private fun BootStatus(c: VmConfig) {
  AppState.tick
  val e = engine
  if (e.busy && !e.isRunning(c) && e.status.isNotEmpty()) Txt(e.status, Ty.Body, if (e.retrying()) LocalPal.current.ink else LocalPal.current.grey)
}

/** 六步：走完的写用了几秒，正在做的写等了几秒 */
@Composable
private fun BootSteps(h: BootHead) {
  val e = engine
  Column(Modifier.padding(horizontal = Dim.Edge).padding(top = 24.dp)) {
    BOOT_STEPS.forEachIndexed { i, title ->
      val st = if (h.stopping && i == h.step) StepState.Pending else if (i < h.step) StepState.Done else if (i == h.step) StepState.Current else StepState.Pending
      val used = if (st != StepState.Done || i == 0) null else (e.stageAt[FROM[i + 1]] - e.stageAt[FROM[i]]).takeIf { it > 0 }?.let { String.format(Locale.ROOT, "%.1f 秒", it) }
      // 读屏：整行合成一句，分得清做完、正在做、没到
      val word = when (st) { StepState.Done -> "做完了"; StepState.Current -> "正在做"; StepState.Pending -> "还没到"; StepState.Failed -> "停在这一步" }
      Box(Modifier.semantics(mergeDescendants = true) { contentDescription = "第 ${i + 1} 步，$title，$word" }) {
        StepItem(st, i + 1, title, if (st == StepState.Current) "正在做" else used, first = i == 0, last = i == BOOT_STEPS.lastIndex)
      }
    }
  }
}

/** 「开好后进入画面」：只管这一次开机，没动过就用这台自己的设置（c.autoEnter） */
@Composable
private fun BootAutoEnter(c: VmConfig) = ListGroup(Modifier.padding(top = 16.dp)) {
  ToggleRow("开好后进入画面", "只管这一次开机", AppState.autoEnterOnce ?: c.autoEnter, { AppState.autoEnterOnce = it }, leading = Ic.Screen, divider = false)
}

@Composable
private fun BootBar(c: VmConfig, stopping: Boolean) {
  Row(Modifier.padding(horizontal = Dim.Edge).padding(top = 8.dp, bottom = Dim.Bottom), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
    PillButton("看日志", { AppState.go(Route.Log(c.id)) }, Modifier.weight(1f), PillKind.Secondary, height = Dim.ButtonBig)
    PillButton(if (stopping) "强制停止" else "停止开机", { stopVm(c) }, Modifier.weight(1f), PillKind.Quit, height = Dim.ButtonBig)
  }
}
