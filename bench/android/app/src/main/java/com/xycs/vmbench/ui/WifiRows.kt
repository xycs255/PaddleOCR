package com.xycs.vmbench

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

// 这台的设置 →「连接」里的「Wi-Fi」：联网方式、名字、密码、按不按流量计费。
// 都是存好了下次开机才用，只有「按流量计费」当场改；开着时改了，底部那条「重启后生效」会列出来（VmEngine.wifiStale）。名字是随机的，不读手机自己连着哪个 Wi-Fi。

private const val ABOUT_WIFI = "虚拟机里看到的 Wi-Fi 是模拟的，实际用的是手机现在的网络。"

/** 要读文件才知道的 */
private data class WifiFacts(val on: Boolean, val can: Boolean, val byDefault: Boolean, val gaveUp: Boolean, val say: String, val set: WifiSet)

/** net：这台开没开「上网」（看改过以后的）。关着就没有这一节 */
@Composable
internal fun WifiSection(c: VmConfig, net: Boolean) {
  if (!net) return
  var rev by remember(c.id) { mutableIntStateOf(0) }
  var plain by remember(c.id) { mutableStateOf(false) }
  val f = rememberOff<WifiFacts?>(null, c.id, c.system, rev, AppState.tick) {
    val w = store.wifi(c)
    val def = store.wifiByDefault(c)
    val api = store.wifiApi(c)
    WifiFacts(w.wanted(def, api), WifiSet.can(api), def, engine.wifiGaveUp(c), engine.wifiSay(c), w)
  } ?: return
  val edit: ((WifiSet) -> Unit) -> Unit = { change ->
    store.editWifi(c) { change(it) }
    rev++
    AppState.refresh()  // 底部那条「重启后生效」也要跟着变
  }
  // 用以太网时名字、计费这几行不在：搜到它们跳过来，闪「联网方式」
  val link = Modifier.flash("net/link").let { if (f.on) it else it.flash("net/ssid").flash("net/meter") }
  Column {
    HwTitle(Ic.Wifi, "Wi-Fi", null, small = true)
    ListGroup {
      ListRow(
        "联网方式", if (f.can) null else "安卓 10 只能用以太网", value = if (f.on) "Wi-Fi" else "以太网", chevron = f.can, divider = f.on, modifier = link,
        onClick = if (f.can) ({ chooseLink(f, edit) }) else null,
      )
      if (f.on) {
        ListRow("Wi-Fi 名字", value = f.set.ssid, chevron = true, modifier = Modifier.flash("net/ssid"), onClick = { askWifi("Wi-Fi 名字", f.set.ssid, NAME_NOTE, WifiSet::badName) { s -> edit { rename(it) { w -> w.ssid = s } } } })
        ListRow(
          "密码", if (plain) f.set.pass else "••••••••", trailing = { SideLink(if (plain) "藏起来" else "显示", { plain = !plain }) },
          onClick = { askWifi("Wi-Fi 密码", f.set.pass, "8 到 63 位的字母、数字或符号。虚拟机会自己连，平时用不到。", WifiSet::badPass) { s -> edit { rename(it) { w -> w.pass = s } } } },
        )
        ListRow("按流量计费", METER_SUB[f.set.meter], value = METER_NAMES[f.set.meter], chevron = true, divider = false, modifier = Modifier.flash("net/meter"), onClick = { chooseMeter(c, f.set.meter, edit) })
      }
    }
    if (f.say.isNotEmpty()) Txt(
      f.say, Ty.Body, LocalPal.current.ink, Modifier.padding(horizontal = Dim.Edge).padding(top = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
    )
    if (f.gaveUp) LinkButton("再试一次 Wi-Fi", { edit { it.again() } }, modifier = Modifier.padding(horizontal = Dim.Edge), pad = 0.dp)
    if (f.on) Txt(
      "${ABOUT_WIFI}改了名字或密码，下次开机生效。虚拟机里 Wi-Fi 的网卡地址，就是「手机信息」里的那个。", Ty.Small, LocalPal.current.grey,
      Modifier.padding(horizontal = Dim.Edge).padding(top = 8.dp),
    )
  }
}

private const val NAME_NOTE = "虚拟机里会看到这个名字，应用也读得到。最多 32 个字母，或者 10 个汉字。"
private val METER_NAMES = mapOf(WifiSet.PHONE to "跟随手机", WifiSet.NO to "不计费", WifiSet.YES to "计费", WifiSet.KEEP to "不管")
private val METER_SUB = mapOf(
  WifiSet.PHONE to "手机用流量时，虚拟机里的应用会当成在用流量，少下载东西", WifiSet.NO to "手机用流量时，应用也照样自动更新、下载",
  WifiSet.YES to "应用一直当成在用流量", WifiSet.KEEP to "App 不改，你在虚拟机里自己设",
)

/** 换名字、密码：换过的记着，旧日志导出时还要打码 */
private fun rename(w: WifiSet, change: (WifiSet) -> Unit) {
  w.keepPast()
  change(w)
  w.again()
}

private fun chooseLink(f: WifiFacts, edit: ((WifiSet) -> Unit) -> Unit) {
  val names = listOf("Wi-Fi（新功能，还没在手机上验证" + if (f.byDefault) "；默认）" else "）", "以太网" + if (f.byDefault) "" else "（默认）")
  AppState.dialog = DialogSpec(
    "联网方式", "$ABOUT_WIFI\n有的应用只在 Wi-Fi 下才肯工作。连不上时 App 会试着换回以太网，可能要等两三分钟，或者要关机再开一次。下次开机生效。", "取消", cancel = null, items = names, selected = if (f.on) 0 else 1,
    onPick = { i -> edit { it.mode = if (i == 0) WifiSet.ON else WifiSet.ETH; it.again() } },
  )
}

private fun chooseMeter(c: VmConfig, now: String, edit: ((WifiSet) -> Unit) -> Unit) {
  AppState.dialog = DialogSpec(
    "按流量计费", "标成按流量计费以后，应用会以为在用移动数据，少自动更新、少下载。", "取消", cancel = null, items = WifiSet.METERS.map { METER_NAMES[it]!! },
    selected = WifiSet.METERS.indexOf(now), onPick = { i ->
      edit { it.meter = WifiSet.METERS[i] }
      engine.wifiMeter(c, WifiSet.METERS[i])
    },
  )
}

/** 问一项；写得不对就带着原因再问一次，写过的字还在 */
private fun askWifi(title: String, text: String, note: String, bad: (String) -> String?, wrong: String? = null, ok: (String) -> Unit) {
  AppState.ask(title, text, message = wrong ?: note) { s ->
    val why = bad(s)
    if (why != null) askWifi(title, s, note, bad, why, ok) else ok(s)
  }
}
