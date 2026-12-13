package com.xycs.vmbench

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlin.math.cos
import kotlin.math.sin

// 这台的「引擎与性能」（S14）：运行方式（全局的）、图形、磁盘。
// 运行方式是全局设置（engine.runMode），所有虚拟手机共用，下次开机生效；GPU 直通 / I/O 直通是以后的功能，只显示、点不动。

@Composable
fun EngineScreen(c: VmConfig) {
  val p = LocalPal.current
  AppPage(header = {
    BackHeader("引擎与性能", trailing = { T(c.name, 13, p.text3, maxLines = 1, modifier = Modifier.widthIn(max = 120.dp).padding(end = 8.dp)) })
  }) {
    item("note") {
      Callout(
        "改了下次开机生效 · 这次开机不受影响", Tone.Accent, Ic.Restart, CalloutStyle.Pill,
        highlight = "改了下次开机生效", modifier = Modifier.padding(top = 4.dp),
      )
    }

    item("run-label") { SectionLabel("运行方式", hint = "对所有虚拟手机生效") }
    item("run") { RunModeCards() }

    item("gfx-label") { SectionLabel("图形") }
    item("gfx") {
      Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // GPU 直通：以后的功能，不能选，也没有对比数据
        ChoiceCard(
          "GPU 直通", "手机自己的 GPU 驱动", false, {}, enabled = false, icon = Ic.Chip, badge = "以后", radius = Dim.R28,
          content = {
            T("用手机自己的 GPU 驱动，接近原生帧率；要求虚拟机系统不低于手机的 Android 版本", 13, p.text2, lineHeight = 20, modifier = Modifier.padding(top = 12.dp))
          },
        )
        // 兼容：现在用的就是它（gfxstream）
        ChoiceCard(
          "兼容", "gfxstream", true, {}, icon = Ic.Screen, iconTone = Tone.Accent, badge = "正在用", radius = Dim.R28,
          content = {
            T("画面转给手机的 GPU 来画，哪台手机都能用，帧率比直通低一些", 13, p.text2, lineHeight = 20, modifier = Modifier.padding(top = 12.dp))
          },
        )
      }
    }

    item("disk-label") { SectionLabel("磁盘") }
    item("disk") {
      ListGroup(radius = Dim.R24) {
        ToggleRow("I/O 直通", "读写绕过一层缓存，装大 App、拷文件更快", false, {}, enabled = false, badge = "以后", divider = false)
      }
    }

    item("lab") {
      AppCard(
        modifier = Modifier.padding(top = 16.dp), radius = Dim.R24,
        padding = PaddingValues(horizontal = 18.dp, vertical = 16.dp),
        onClick = { AppState.selectTab(Route.Lab) },
      ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          IconTile(Ic.Flask, Tone.Accent, 44.dp, 14.dp)
          Spacer(Modifier.width(14.dp))
          Column(Modifier.weight(1f)) {
            T("去实验室对比", 15, p.text, FontWeight.SemiBold)
            T("同一组测试，看快速和安全差多少", 12, p.text2, lineHeight = 17, modifier = Modifier.padding(top = 2.dp))
          }
          Spacer(Modifier.width(8.dp))
          AppIcon(Ic.Chevron, null, p.text3, 18.dp)
        }
      }
    }
  }
}

/** 两张运行方式卡（全局设置）+ 「这次开机用的和选的不一样」提示 + 子进程限制提示 */
@Composable
private fun RunModeCards() {
  val p = LocalPal.current
  AppState.tick  // 叶子自己读 tick：选了别的模式 / 开机状态变了都重画这一块
  val mode = engine.runMode()
  Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
    ChoiceCard(
      "快速模式", "同址内核", mode == 1, { setRunModeUi(1) }, icon = Ic.Bolt, iconTone = Tone.Accent, badge = "Beta", radius = Dim.R28,
      content = {
        Row(Modifier.padding(top = 14.dp), verticalAlignment = Alignment.CenterVertically) {
          T("系统调用不再绕道，App 打开更快", 14, p.text, lineHeight = 21, modifier = Modifier.weight(1f))
          Spacer(Modifier.width(14.dp))
          SpeedGauge(0.8f, p.accent, "系统调用 · 快")
        }
        T(RunMode.DESC[1], 12, p.text3, lineHeight = 17, modifier = Modifier.padding(top = 10.dp))
        Callout("虚拟机里的恶意 App 理论上能改内核内存", Tone.Warn, Ic.AlertTriangle, CalloutStyle.Strip, modifier = Modifier.padding(top = 12.dp))
      },
    )
    ChoiceCard(
      "安全模式", "分离进程", mode == 0, { setRunModeUi(0) }, icon = Ic.ShieldCheck, iconTone = Tone.Success, radius = Dim.R28,
      content = {
        Row(Modifier.padding(top = 14.dp), verticalAlignment = Alignment.CenterVertically) {
          T("功能一样，慢一些，隔离更好", 14, p.text, lineHeight = 21, modifier = Modifier.weight(1f))
          Spacer(Modifier.width(14.dp))
          SpeedGauge(0.4f, p.success, "系统调用 · 较慢")
        }
        T(RunMode.DESC[0], 12, p.text3, lineHeight = 17, modifier = Modifier.padding(top = 10.dp))
      },
    )
    // 开着的这次和现在选的不一样：选的下次开机才生效
    if (engine.runModeStale()) {
      val boot = if (engine.bootMode() == 1) "快速模式" else "安全模式"
      val sel = if (mode == 1) "快速模式" else "安全模式"
      Callout("这次开机用的是「$boot」，选的「$sel」要等下次开机才生效", Tone.Warn, Ic.Info, CalloutStyle.Box)
    }
    // 换模式后重新建这条提示（它里面按当时的模式判断要不要显示）
    key(mode) { PhantomLimitCallout() }
  }
}

/** 半圆速度表（只是装饰：frac 是指针位置，不是测出来的数）；label 在下面 */
@Composable
private fun SpeedGauge(frac: Float, color: Color, label: String) {
  val p = LocalPal.current
  val track = p.track
  val needle = p.text
  Column(Modifier.width(88.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
    Canvas(Modifier.size(88.dp, 50.dp)) {
      val sw = 6.dp.toPx()
      val r = 36.dp.toPx()
      val cx = size.width / 2
      val cy = 46.dp.toPx()
      val tl = Offset(cx - r, cy - r)
      val box = Size(r * 2, r * 2)
      drawArc(track, 180f, 180f, false, tl, box, style = Stroke(sw, cap = StrokeCap.Round))
      drawArc(color, 180f, 180f * frac, false, tl, box, style = Stroke(sw, cap = StrokeCap.Round))
      val ang = Math.toRadians(180.0 + 180.0 * frac)
      val len = 28.dp.toPx()
      drawLine(needle, Offset(cx, cy), Offset(cx + (cos(ang) * len).toFloat(), cy + (sin(ang) * len).toFloat()), 2.4.dp.toPx(), StrokeCap.Round)
      drawCircle(needle, 4.dp.toPx(), Offset(cx, cy))
    }
    T(label, 11, p.text3, maxLines = 1)
  }
}
