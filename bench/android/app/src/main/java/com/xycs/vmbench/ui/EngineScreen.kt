package com.xycs.vmbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

// 这台的「引擎与性能」：运行方式（全局的）、图形。
// 运行方式是全局设置（engine.runMode），所有虚拟手机共用，下次开机生效。图形是每台自己的：兼容（gfxstream）或 GPU 直通（GpuPassUi.kt）。

@Composable
fun EngineScreen(c: VmConfig) {
  AppPage(header = { BackHeader("引擎与性能", sub = "改了下次开机生效", who = c.name) }) {
    item("run-label") { SectionTitle("运行方式", hint = "对所有虚拟手机生效", top = 0.dp) }
    item("run") { RunModeCards(c) }
    item("gfx-label") { SectionLabel("图形", hint = "只管这台") }
    item("gfx") { GpuModeCards(c) }
    item("lab") {
      ListGroup(Modifier.padding(top = 12.dp)) {
        ListRow("去实验室对比", "同一组测试，看快速和安全差多少", icon = Ic.Flask, chevron = true, divider = false, onClick = { AppState.selectTab(Route.Lab) })
      }
    }
  }
}

/** 两张运行方式卡（全局设置）+ 「这次开机用的和选的不一样」提示 + 子进程限制提示 */
@Composable
private fun RunModeCards(c: VmConfig) {
  val p = LocalPal.current
  AppState.tick  // 叶子自己读 tick：选了别的模式 / 开机状态变了都重画这一块
  val mode = engine.runMode()
  Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
    ChoiceCard(
      "快速模式", "系统调用不再绕道，App 打开更快", mode == 1, { setRunModeUi(1) }, icon = Ic.Bolt, badge = "Beta",
      content = {
        Txt(RunMode.DESC[1], Ty.Small, p.grey, Modifier.padding(top = 10.dp))
        Callout("虚拟机里的恶意 App 理论上能改内核内存", Tone.Warn, Ic.Warn, CalloutStyle.Strip, modifier = Modifier.padding(top = 12.dp))
      },
    )
    ChoiceCard(
      "安全模式", "功能一样，慢一些，隔离更好", mode == 0, { setRunModeUi(0) }, icon = Ic.ShieldCheck,
      content = { Txt(RunMode.DESC[0], Ty.Small, p.grey, Modifier.padding(top = 10.dp)) },
    )
    // 开着的这次和现在选的不一样：选的下次开机才生效
    if (engine.runModeStale()) {
      val boot = if (engine.bootMode() == 1) "快速模式" else "安全模式"
      val sel = if (mode == 1) "快速模式" else "安全模式"
      Callout("这次开机用的是「$boot」，选的「$sel」要等下次开机才生效", Tone.Warn, Ic.Info, CalloutStyle.Box)
    }
    if (engine.recoverySafe(c)) Callout(recoverySafeText(c), Tone.Warn, Ic.Info, CalloutStyle.Box)
    // 换模式后重新建这条提示（它里面按当时的模式判断要不要显示）
    key(mode) { PhantomLimitCallout() }
  }
}
