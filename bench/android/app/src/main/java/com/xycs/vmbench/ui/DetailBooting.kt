package com.xycs.vmbench

import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.util.Locale

// 开机中（样稿 GBoot）：手机图（六段圆环，图形起来后换成真画面）、用了多久、六步清单、开机后打开画面、查看日志 / 停止开机。
// 引擎记的是十步，界面并成六步（bootStep6）；每步用了几秒 = stageAt[] 的差。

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
  SubPage(head.name, who = head.name, head = false) {
    item("head") { BootTop(c, head, fact) }
    item("steps") {
      Column(verticalArrangement = Arrangement.spacedBy(Dim.Gap)) {
        DetailErrNote(c)
        QuickBackCallout(c)
        RecoveryCallout(c)
        BootSteps(head)
      }
    }
    item("auto") { BootAutoEnter(c) }
    item("bar") { BootBar(c, head.stopping) }
  }
}

@Composable
private fun BootTop(c: VmConfig, h: BootHead, fact: State<VmFact>) {
  val p = LocalPal.current
  Column(Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
    PhoneThumb(
      c, if (bigText()) 108.dp else 138.dp, if (h.stopping) VmPhase.ShuttingDown else VmPhase.Booting, bootStep = h.stage + 1, allowLive = true,
      desc = if (h.live) stringResource(R.string.phone_boot_live, h.name) else stringResource(R.string.phone_boot_ring, h.step + 1),
      onClick = if (h.live) ({ AppState.go(Route.Screen(c.id)) }) else null,
    )
    Txt(
      stringResource(if (h.stopping) R.string.phone_stopping else R.string.phone_booting), Ty.Hero, modifier = Modifier.padding(top = 18.dp).semantics { liveRegion = LiveRegionMode.Polite; heading() },
      align = TextAlign.Center,
    )
    if (h.stage >= 0) BootTimes(c) else if (fact.value.system.isNotEmpty()) Txt(shortSystem(fact.value.system), Ty.Value, p.grey)
    BootStatus(c)
  }
}

/** 「已用 9 秒 · 上次 23 秒」 */
@Composable
private fun BootTimes(c: VmConfig) {
  val s by rememberElapsedSec()
  Txt(if (c.bootSec > 0) stringResource(R.string.phone_used_last, secText(s), secText(c.bootSec.toLong())) else stringResource(R.string.phone_used, secText(s)), Ty.Value, LocalPal.current.grey, align = TextAlign.Center)
}

/** 进程还没起来：两次开机之间写清楚刚才怎么了（开机线程走到下一步才停） */
@Composable
private fun BootStatus(c: VmConfig) {
  AppState.tick
  val e = engine
  if (!e.busy || e.isRunning(c) || !e.retrying()) return
  Txt(stringResource(R.string.phone_said_again), Ty.Value, LocalPal.current.ink, align = TextAlign.Center)
  val why = failSay(e.status)
  if (why != stringResource(R.string.phone_why_unknown)) Txt(why, Ty.Value, LocalPal.current.grey, align = TextAlign.Center)
}

/** 六步：走完的写用了几秒 */
@Composable
private fun BootSteps(h: BootHead) {
  val p = LocalPal.current
  val e = engine
  GlassCard(pad = 0.dp) {
    Spacer(Modifier.height(8.dp))
    BOOT_STEPS.forEachIndexed { i, title ->
      val done = i < h.step
      val now = i == h.step && !h.stopping
      val used = if (!done || i == 0) null else (e.stageAt[FROM[i + 1]] - e.stageAt[FROM[i]]).takeIf { it > 0 }?.let { stringResource(R.string.phone_secs, String.format(Locale.ROOT, "%.1f", it)) }
      // 读屏：整行合成一句，分得清做完、正在做、没到
      val say = stringResource(R.string.phone_step_desc, i + 1, title, stringResource(if (done) R.string.phone_step_done else if (now) R.string.phone_step_now else R.string.phone_step_wait))
      Row(
        Modifier.fillMaxWidth().heightIn(min = 40.dp).padding(horizontal = 16.dp, vertical = 4.dp).clearAndSetSemantics { contentDescription = say },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        StepDot(done, now, null, 24.dp)
        Txt(title, if (now) Ty.Button else Step15, if (done || now) p.ink else p.grey, Modifier.weight(1f))
        val right = if (now) stringResource(R.string.phone_step_now) else used
        if (right != null) Txt(right, Ty.Value, p.grey)
      }
    }
    Spacer(Modifier.height(8.dp))
  }
}

/** 「开机后打开画面」：只管这一次开机，没动过就用这台自己的设置（c.autoEnter） */
@Composable
private fun BootAutoEnter(c: VmConfig) {
  val on = AppState.autoEnterOnce ?: c.autoEnter
  GlassGroup { SwitchRow(stringResource(R.string.phone_boot_open), on, { AppState.autoEnterOnce = it }, sub = stringResource(R.string.phone_boot_once)) }
}

@Composable
private fun BootBar(c: VmConfig, stopping: Boolean) = Two(bigText(), { m ->
  GlassButton(stringResource(R.string.phone_see_log), { AppState.go(Route.Log(c.id)) }, m)
}, { m ->
  GlassButton(stringResource(if (stopping) R.string.phone_force else R.string.phone_stop_boot), { stopVm(c) }, m, red = stopping)
}, 12.dp)
