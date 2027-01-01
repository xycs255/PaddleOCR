package com.xycs.vmbench

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics

// 虚拟机设置 → Wi-Fi：联网方式、名称、密码、按不按流量计费。
// 都是存好了下次开机才用，只有「按流量计费」当场改；开着时改了，底部那条「重启后生效」会列出来（VmEngine.wifiStale）。名字是随机的，不读手机自己连着哪个 Wi-Fi。

/** 要读文件才知道的 */
private data class WifiFacts(val on: Boolean, val can: Boolean, val byDefault: Boolean, val gaveUp: Boolean, val say: String, val set: WifiSet)

@Composable
fun VmWifiScreen(c: VmConfig) {
  var rev by remember(c.id) { mutableIntStateOf(0) }
  var plain by remember(c.id) { mutableStateOf(false) }
  val f = rememberOff<WifiFacts?>(null, c.id, c.system, rev, AppState.tick) {
    val w = store.wifi(c)
    val def = store.wifiByDefault(c)
    val api = store.wifiApi(c)
    WifiFacts(w.wanted(def, api), WifiSet.can(api), def, engine.wifiGaveUp(c), engine.wifiSay(c), w)
  }
  val edit: ((WifiSet) -> Unit) -> Unit = { change ->
    store.editWifi(c) { change(it) }
    rev++
    AppState.refresh()  // 底部那条「重启后生效」也要跟着变
  }
  SubPage(stringResource(R.string.system_wifi), stringResource(R.string.base_after_restart), who = c.name, float = { PendingBar(c) }) {
    if (f == null) return@SubPage
    item("wifi") {
      // 用以太网时名字、计费这几行不在：搜到它们跳过来，闪「联网方式」
      val link = Modifier.flash(VmAt.LINK).let { if (f.on) it else it.flash(VmAt.SSID).flash(VmAt.METER) }
      val name = stringResource(R.string.system_wifi_name)
      val pass = stringResource(R.string.system_wifi_pass)
      GlassGroup {
        GlassRow(
          stringResource(R.string.system_link), link, sub = if (f.can) null else stringResource(R.string.system_link_old), value = stringResource(if (f.on) R.string.system_wifi else R.string.system_eth),
          onClick = if (f.can) ({ chooseLink(f, edit) }) else null,
        )
        val say = wifiSay(f.say)
        if (say != null) GlassRow(stringResource(R.string.system_state), Modifier.semantics { liveRegion = LiveRegionMode.Polite }, value = say)
        if (f.on) {
          GlassRow(name, Modifier.flash(VmAt.SSID), value = f.set.ssid, onClick = { askWifi(name, f.set.ssid, Words.get(R.string.system_wifi_name_sub), WifiSet::badName) { s -> edit { rename(it) { w -> w.ssid = s } } } })
          GlassRow(
            pass, sub = if (plain) f.set.pass else "••••••••", end = { SmallButton(stringResource(if (plain) R.string.system_hide else R.string.system_show), { plain = !plain }) },
            onClick = { askWifi(pass, f.set.pass, Words.get(R.string.system_wifi_pass_sub), WifiSet::badPass) { s -> edit { rename(it) { w -> w.pass = s } } } },
          )
          GlassRow(stringResource(R.string.system_meter), Modifier.flash(VmAt.METER), value = stringResource(METER[f.set.meter]!!), onClick = { chooseMeter(c, f.set.meter, edit) })
        }
      }
    }
    if (f.gaveUp) item("again") { GlassButton(stringResource(R.string.system_wifi_again), { edit { it.again() } }, Modifier.fillMaxWidth()) }
    if (f.on) item("note") { NoteText(stringResource(R.string.system_wifi_note)) }
  }
}

/** 引擎说的 Wi-Fi 现在怎样；没有要说的是 null */
private fun wifiSay(s: String): String? = if (s.isEmpty()) null else Words.get(
  when {
    s == "已连上" || s.startsWith("看不了虚拟机") -> R.string.system_wf_ok
    s.startsWith("开到桌面") -> R.string.system_wf_wait
    s.startsWith("正在连") -> R.string.system_wf_join
    "是你关的" in s -> R.string.system_wf_off
    "飞行模式" in s -> R.string.system_wf_air
    s.startsWith("这次用的是以太网") -> R.string.system_wf_wired
    s == "下次开机改用 Wi-Fi" -> R.string.system_wf_next
    s.startsWith("下次开机改用") || s.startsWith("上次没开到桌面") -> R.string.system_wf_next_eth
    else -> R.string.system_wf_failed
  },
)

private val METER = mapOf(WifiSet.PHONE to R.string.system_mt_phone, WifiSet.NO to R.string.system_mt_no, WifiSet.YES to R.string.system_mt_yes, WifiSet.KEEP to R.string.system_mt_keep)

/** 换名字、密码：换过的记着，旧日志导出时还要打码 */
private fun rename(w: WifiSet, change: (WifiSet) -> Unit) {
  w.keepPast()
  change(w)
  w.again()
}

private fun chooseLink(f: WifiFacts, edit: ((WifiSet) -> Unit) -> Unit) {
  fun name(id: Int, def: Boolean) = Words.get(id).let { if (def) Words.get(R.string.system_default, it) else it }
  pickOne(R.string.system_link, listOf(name(R.string.system_wifi, f.byDefault), name(R.string.system_eth, !f.byDefault)), if (f.on) 0 else 1, Words.get(R.string.system_link_sub)) { i ->
    edit { it.mode = if (i == 0) WifiSet.ON else WifiSet.ETH; it.again() }
  }
}

private fun chooseMeter(c: VmConfig, now: String, edit: ((WifiSet) -> Unit) -> Unit) =
  pickOne(R.string.system_meter, WifiSet.METERS.map { Words.get(METER[it]!!) }, WifiSet.METERS.indexOf(now)) { i ->
    edit { it.meter = WifiSet.METERS[i] }
    engine.wifiMeter(c, WifiSet.METERS[i])
  }

/** 问一项；写得不对就带着原因再问一次，写过的字还在 */
private fun askWifi(title: String, text: String, note: String, bad: (String) -> String?, wrong: String? = null, ok: (String) -> Unit) {
  AppState.ask(title, text, message = wrong ?: note, confirm = Words.get(R.string.base_done)) { s ->
    val why = bad(s)
    if (why != null) askWifi(title, s, note, bad, wifiWrong(why), ok) else ok(s)
  }
}

private fun wifiWrong(s: String): String = Words.get(
  when {
    "不能空着" in s -> R.string.system_wn_empty
    "太长" in s -> R.string.system_wn_long
    "空格" in s -> R.string.system_wn_space
    "日志里" in s -> R.string.system_wn_word
    "8 到 63" in s -> R.string.system_wn_pass
    "英文字母" in s -> R.string.system_wn_pass_chars
    else -> R.string.system_wn_chars
  },
)
