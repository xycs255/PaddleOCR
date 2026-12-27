package com.xycs.vmbench

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

// 手机信息：应用看到的型号、品牌，这台的序列号、网卡地址、IMEI。规则（能写什么、怎么生成）都在 Identity.java，这里只管问和显示。
// 开着时也能改，重启才生效。没有「用这台手机的」：从来不读真手机的编号。

internal const val SAME_AS_SYSTEM = "跟随系统"
private const val MODEL_NOTE = "应用会按型号决定用哪些功能、推送走哪家。选了华为、小米这些，有的应用可能收不到推送。"

/** 要读目录才知道的：厂商的系统（只能改几项）、有没有虚拟基带 */
private data class IdentFacts(val maker: Boolean, val modem: Boolean)

@Composable
fun DeviceInfoScreen(c: VmConfig) {
  var rev by remember(c.id) { mutableIntStateOf(0) }
  var more by rememberSaveable(c.id) { mutableStateOf(false) }
  val f = rememberOff<IdentFacts?>(null, c.id, c.system) { store.isMaker(c).let { IdentFacts(it, Identity.canModem(it, store.apiOf(c))) } }
  // 换成新的一份再存：引擎在别的线程里可能正读着旧的
  val edit: ((Identity) -> Unit) -> Unit = { change ->
    val x = c.ident?.copy() ?: Identity.legacy(c.id)
    change(x)
    val was = c.ident ?: Identity.legacy(c.id)
    c.ident = x
    // 整套换的（不是只改一项）：Wi-Fi 的名字和热点地址也换
    if (x.resetIds && listOf(Identity.Field.SERIAL, Identity.Field.MAC).all { was.get(it) != x.get(it) }) c.wifi = store.newWifi(c, c.wifi)
    c.save()
    rev++
    AppState.refresh()  // 底部那条「重启后生效」也要当场跟着变
  }
  val x = rev.let { c.ident ?: Identity.legacy(c.id) }
  AppPage(header = { BackHeader("手机信息", sub = "应用看到的是什么手机，你说了算", who = c.name) }, float = { PendingBar(c) }) {
    item("now") { NowLines(c, rev) }
    if (f != null) {
      item("kind") { KindRows(c, x, f, edit) }
      item("numbers") { NumberRows(x, f, edit) }
      if (!f.maker) item("more") { MoreFields(x, more, { more = !more }, edit) }
      item("foot") { Foot(c, f) }
    }
  }
}

/** 开着时：哪几项没改成，改过的什么时候生效 */
@Composable
private fun NowLines(c: VmConfig, rev: Int) {
  val say by remember(c.id, rev) { derivedStateOf { AppState.tick; engine.identTrouble(c) to engine.identStale(c) } }
  val text = listOfNotNull(say.first, if (say.second) "重启这台虚拟机后生效。" else null).joinToString("\n")
  if (text.isNotEmpty()) Txt(
    text, Ty.Body, LocalPal.current.ink, Modifier.padding(horizontal = Dim.Edge).padding(top = 4.dp).semantics { liveRegion = LiveRegionMode.Polite },
  )
}

@Composable
private fun KindRows(c: VmConfig, x: Identity, f: IdentFacts, edit: ((Identity) -> Unit) -> Unit) {
  val long = VmStore.RES.indexOfFirst { it[1] == 2340 }
  Column {
    SectionTitle("机型", icon = Ic.Phone, top = 12.dp)
    ListGroup {
      ListRow("机型", value = Identity.title(x), chevron = true, onClick = { chooseKind(x, f, edit) })
      FieldRow(x, Identity.Field.MODEL, edit)
      if (!f.maker) {
        FieldRow(x, Identity.Field.BRAND, edit)
        FieldRow(x, Identity.Field.MAKER, edit)
      }
      FieldRow(x, Identity.Field.NAME, edit, empty = "跟着型号", divider = false)
    }
    // 选机型不替人改屏幕，只给一条路。「跟随手机」本来就是长的
    val res = c.after().res
    if (x.preset() != null && !VmStore.isFollow(res) && res != long && long >= 0) LinkButton("屏幕也调成长屏", {
      setNext(c, VmPending.DPI, 0)
      setNext(c, VmPending.RES, long)
      edit { }
    }, modifier = Modifier.padding(horizontal = Dim.Edge), pad = 0.dp)
  }
}

@Composable
private fun NumberRows(x: Identity, f: IdentFacts, edit: ((Identity) -> Unit) -> Unit) {
  Column {
    SectionTitle("编号", icon = Ic.Key)
    ListGroup {
      NumberRow(x, Identity.Field.SERIAL, edit)
      NumberRow(x, Identity.Field.MAC, edit)
      if (f.modem) {
        ToggleRow("虚拟基带", "打开后「关于手机」里会有 IMEI。这台虚拟机不能打电话、收短信，也打不了紧急电话，有急事请用你的手机。", x.modem, { on -> edit { it.setModem(on) } })
        if (x.modem) NumberRow(x, Identity.Field.IMEI, edit)
      }
      ListRow("换一套编号", icon = Ic.Refresh, chevron = true, divider = false, onClick = {
        AppState.confirm("换一套编号？", RENEW_NOTE, "换") {
          edit {
            it.renewAll()
            it.resetIds = true
          }
        }
      })
    }
  }
}

private const val RENEW_NOTE = "序列号、网卡地址、Wi-Fi 名字都会换新的，应用会当成换了一台手机，可能要重新登录。应用自己存的东西、登录过的账号不会变；想从头开始，用「恢复出厂」。"

@Composable
private fun MoreFields(x: Identity, open: Boolean, flip: () -> Unit, edit: ((Identity) -> Unit) -> Unit) = Column {
  SectionTitle("更多", icon = Ic.Chip, trailing = { SideLink(if (open) "收起" else "展开", flip) })
  if (open) ListGroup {
    FieldRow(x, Identity.Field.DEVICE, edit)
    FieldRow(x, Identity.Field.PRODUCT, edit)
    FieldRow(x, Identity.Field.BOARD, edit)
    FieldRow(x, Identity.Field.MARKET, edit)
    FieldRow(x, Identity.Field.SOC_MODEL, edit)
    FieldRow(x, Identity.Field.SOC_MAKER, edit)
    FieldRow(x, Identity.Field.DISPLAY, edit)
    if (!x.modem) FieldRow(x, Identity.Field.BASEBAND, edit)
    FieldRow(x, Identity.Field.BOOTLOADER, edit, divider = false)
  }
}

@Composable
private fun Foot(c: VmConfig, f: IdentFacts) = Txt(
  (if (f.maker) "这个系统按型号开关功能，改了型号，有的功能可能变样。品牌、代号和芯片不能改，改了开不了机或者会出错。\n" else "") +
    "改的是${c.name}里的，你自己的手机不会变。改完要重启这台虚拟机。\n" +
    "型号、品牌，每个应用都能看到。序列号、IMEI，按安卓的规矩普通应用看不到；但虚拟机里拦得没有真手机严，有的应用可能读得到序列号，读到的也只是这台虚拟机自己的。\n" +
    "有的应用还是认得出这是虚拟机。银行、支付这类安全检查，不会因为改了型号就通过。",
  Ty.Small, LocalPal.current.grey, Modifier.padding(horizontal = Dim.Edge).padding(top = 14.dp),
)

@Composable
private fun FieldRow(x: Identity, k: Identity.Field, edit: ((Identity) -> Unit) -> Unit, empty: String = SAME_AS_SYSTEM, divider: Boolean = true) =
  ListRow(k.title, value = x.get(k).ifEmpty { empty }, chevron = true, divider = divider, onClick = { askField(x, k, edit) })

/** 编号写在下面一行：右边留给「换一个」 */
@Composable
private fun NumberRow(x: Identity, k: Identity.Field, edit: ((Identity) -> Unit) -> Unit) =
  ListRow(k.title, x.get(k), trailing = { SideLink("换一个", { edit { it.renew(k) } }) }, onClick = { askField(x, k, edit) })

/** 问一项；写得不对就带着原因再问一次，写过的字还在 */
private fun askField(x: Identity, k: Identity.Field, edit: ((Identity) -> Unit) -> Unit, text: String = x.get(k), wrong: String? = null) {
  val number = k == Identity.Field.SERIAL || k == Identity.Field.MAC
  AppState.ask(k.title, text, message = wrong ?: note(k) ?: if (number) null else "空着就用系统自带的。") { s ->
    val why = x.copy().set(k, s)
    if (why != null) askField(x, k, edit, s, why)
    else edit {
      it.set(k, s)
      if (k == Identity.Field.IMEI && it.get(k).isEmpty()) it.modem = false
    }
  }
}

private fun note(k: Identity.Field): String? = when (k) {
  Identity.Field.MODEL -> "$MODEL_NOTE 空着就用系统自带的。"
  Identity.Field.NAME -> "「关于手机」里显示的设备名，有的应用也会读，可以写中文。蓝牙和热点的名字不跟着变。空着就跟着型号。"
  Identity.Field.SOC_MODEL -> "写 MT 开头的，有的应用会当成联发科的手机。空着就用系统自带的。"
  Identity.Field.IMEI -> "安卓 10 起，普通应用读不到 IMEI。这里的号是测试用的，请不要填别人手机的。"
  Identity.Field.SERIAL -> "6 到 20 位字母或数字。"
  Identity.Field.MAC -> "换了以后，虚拟机里会当成换了一块网卡。"
  else -> null
}

/** 跟随系统 + 内置的 + 随机一套 + 自定义 */
private fun chooseKind(x: Identity, f: IdentFacts, edit: ((Identity) -> Unit) -> Unit) {
  val all = DeviceModels.ALL
  val now = if (x.follows()) 0 else x.preset()?.let { all.indexOf(it) + 1 } ?: (all.size + 2)
  AppState.dialog = DialogSpec(
    "机型", MODEL_NOTE, "取消", cancel = null, items = listOf(SAME_AS_SYSTEM) + all.map { it.title } + listOf("随机一套", "自定义"), selected = now,
    onPick = { i ->
      when (i) {
        all.size + 1 -> AppState.confirm("随机一套？", "从上面这些里随机挑一款。$RENEW_NOTE", "换") {
          edit {
            it.use(all.random())
            it.renewAll()
            it.resetIds = true
          }
        }
        all.size + 2 -> askField(x, Identity.Field.MODEL, edit)
        else -> edit { it.use(all.getOrNull(i - 1)) }
      }
    },
  )
}

/** 新建时选机型（草稿里记编号，空 = 跟随系统） */
internal fun chooseDraftModel(d: Draft) {
  val all = DeviceModels.ALL
  AppState.dialog = DialogSpec(
    "机型", MODEL_NOTE, "取消", cancel = null, items = listOf(SAME_AS_SYSTEM) + all.map { it.title }, selected = all.indexOfFirst { it.id == d.model } + 1,
    onPick = { d.model = all.getOrNull(it - 1)?.id ?: "" },
  )
}
