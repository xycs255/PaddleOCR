package com.xycs.vmbench

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

// 小窗：用手机系统的画中画，不要额外权限，只能看不能点。能操作的悬浮窗要「显示在其他应用上层」权限，没有做。

@Composable
fun FloatingScreen(c: VmConfig) {
  AppPage(header = { BackHeader("小窗", who = c.name) }) {
    item("floating") { FloatingCard(c) }
    item("operate") {
      Consequence(
        "想边用手机边操作它",
        "画中画收不到触摸，这是系统的限制。可以试试手机自带的「自由窗口」或分屏：把整个 App 放进去，画面里照样能点（没在真机上验证过，各家手机不一样）。",
        icon = Ic.Info, modifier = Modifier.padding(horizontal = Dim.Edge).padding(top = 24.dp),
      )
    }
  }
}

@Composable
private fun FloatingCard(c: VmConfig) {
  AppState.tick
  val p = LocalPal.current
  val ready = engine.isRunning(c) && engine.booted()
  val blocked = rememberOff<String?>(null, AppState.tick) { AppState.host.pipBlocked() }
  val why = blocked ?: if (engine.trialOn(c)) "「${c.name}」正在自己试，试完才能进画面" else if (ready) null else "「${c.name}」没开着，开机后才有画面"
  AppCard(modifier = Modifier.padding(top = 4.dp)) {
    Txt("边用手机边看着虚拟机", Ty.Section)
    Txt(
      "画面缩成一个小窗浮在别的 App 上面，可以拖着走、双指改大小。小窗只能看，不能点：要操作就点一下小窗，再点展开回到全屏。\n" +
        "关掉小窗不会关机，虚拟机在后台接着跑。画面里的「工具 → 小窗」也能进。",
      Ty.Body, p.grey, Modifier.padding(top = 4.dp),
    )
    PillButton("进入小窗", {
      pipPending = true
      AppState.replaceTop(Route.Screen(c.id))
    }, Modifier.fillMaxWidth().padding(top = 16.dp), enabled = why == null)
    if (why != null) Txt(why, Ty.Small, p.grey, Modifier.padding(top = 10.dp))
  }
}
