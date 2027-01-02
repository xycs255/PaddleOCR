package com.xycs.vmbench

import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.xycs.vmbench.Identity.Field

// 设备信息（样稿 GInfo）：应用看到的型号、品牌，序列号、网卡地址、IMEI。规则（能写什么、怎么生成）都在 Identity.java，这里只管问和显示。
// 开着时也能改，重启才生效。没有「用本机的」：从来不读真手机的编号。

internal val SAME_AS_SYSTEM: String get() = Words.get(R.string.base_lang_system)

/** 要读目录才知道的：厂商的系统（只能改几项）、有没有虚拟基带 */
private data class IdentFacts(val maker: Boolean, val modem: Boolean)

private typealias Edit = ((Identity) -> Unit) -> Unit

@Composable
private fun rememberFacts(c: VmConfig): IdentFacts? = rememberOff<IdentFacts?>(null, c.id, c.system) { store.isMaker(c).let { IdentFacts(it, Identity.canModem(it, store.apiOf(c))) } }

/** 现在的一份，和改它的办法 */
@Composable
private fun rememberIdent(c: VmConfig): Pair<Identity, Edit> {
  var rev by remember(c.id) { mutableIntStateOf(0) }
  val seen by remember(c.id) { derivedStateOf { AppState.tick; c.ident } }  // 底下的「撤销」会换成原来的那份
  // 换成新的一份再存：引擎在别的线程里可能正读着旧的
  val edit: Edit = { change ->
    val x = c.ident?.copy() ?: Identity.legacy(c.id)
    change(x)
    val was = c.ident ?: Identity.legacy(c.id)
    c.ident = x
    // 整套换的（不是只改一项）：Wi-Fi 的名字和热点地址也换
    if (x.resetIds && listOf(Field.SERIAL, Field.MAC).all { was.get(it) != x.get(it) }) c.wifi = store.newWifi(c, c.wifi)
    c.save()
    rev++
    AppState.refresh()  // 底部那条「重启后生效」也要当场跟着变
  }
  return rev.let { seen ?: c.ident ?: Identity.legacy(c.id) } to edit
}

@Composable
fun DeviceInfoScreen(c: VmConfig) {
  val f = rememberFacts(c)
  val (x, edit) = rememberIdent(c)
  val trouble by remember(c.id) { derivedStateOf { AppState.tick; engine.identTrouble(c) } }
  SubPage(stringResource(R.string.system_info), stringResource(R.string.base_after_restart), who = c.name, float = { PendingBar(c) }) {
    trouble?.let { t -> item("now") { WarnCard(stringResource(R.string.system_id_trouble), troubleSay(t), Modifier.semantics { liveRegion = LiveRegionMode.Polite }) } }
    if (f == null) return@SubPage
    item("kind") { KindCard(c, x, f, edit) }
    item("numbers-label") { GroupLabel(stringResource(R.string.system_numbers)) }
    item("numbers") {
      GlassGroup {
        NumberRow(x, Field.SERIAL, edit)
        NumberRow(x, Field.MAC, edit)
        if (f.modem) {
          SwitchRow(stringResource(R.string.system_modem), x.modem, { on -> edit { it.setModem(on) } }, sub = stringResource(R.string.system_modem_sub))
          if (x.modem) NumberRow(x, Field.IMEI, edit)
        }
      }
    }
    item("gsf") { GsfRow(c) }
    item("renew") {
      Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        GlassButton(stringResource(R.string.system_renew_all), { askRenew(edit) { it.renewAll() } }, Modifier.fillMaxWidth())
        NoteText(stringResource(R.string.system_renew_note))
      }
    }
  }
}

private fun askRenew(edit: Edit, title: Int = R.string.system_renew_ask, change: (Identity) -> Unit) =
  AppState.confirm(Words.get(title), Words.get(R.string.system_renew_sub), Words.get(R.string.system_renew)) {
    edit {
      change(it)
      it.resetIds = true
    }
  }

/** 引擎说的「这几项没改成：型号、品牌。……」 */
private fun troubleSay(s: String): String = s.split('\n', '。').mapNotNull { t ->
  when {
    t.isBlank() || t.startsWith("想换") -> null
    t.startsWith("这几项没改成：") -> t.substringAfter('：').split('、').map { n -> Field.entries.firstOrNull { it.title == n }?.let { fieldName(it) } ?: n }.joinToString(Words.get(R.string.system_comma))
    "没带虚拟基带" in t -> Words.get(R.string.system_id_no_modem)
    "设备名还是" in t -> Words.get(R.string.system_id_name_kept)
    "型号、品牌改不了" in t || "指纹核对不上" in t -> Words.get(R.string.system_id_fixed)
    else -> Words.get(R.string.system_id_refused)
  }
}.distinct().joinToString("\n")

// ---------------- 机型 ----------------

/** 直接摆出来的几款；选了别的，换掉最后一款 */
private val SHOWN = listOf("pixel8", "pixel9", "s24", "op12")

@Composable
private fun KindCard(c: VmConfig, x: Identity, f: IdentFacts, edit: Edit) {
  val long = VmStore.RES.indexOfFirst { it[1] == 2340 }
  val now = x.preset()
  val shown = SHOWN.mapNotNull { id -> DeviceModels.ALL.firstOrNull { it.id == id } }.let { if (now == null || now in it) it else it.dropLast(1) + now }
  val title = kindName(x)
  GlassCard {
    SetBlock(stringResource(R.string.system_kind), if (x.follows()) null else stringResource(R.string.system_kind_now, title), Modifier.padding(bottom = 10.dp)) {
      val cells: List<@Composable (Modifier) -> Unit> = listOf<@Composable (Modifier) -> Unit>({ m -> Choice(SAME_AS_SYSTEM, x.follows(), { edit { it.use(null) } }, m) }) +
        shown.map { k -> { m -> Choice(k.title, k == now, { edit { it.use(k) } }, m) } } + { m -> Choice(stringResource(R.string.system_kind_all), !x.follows() && now == null, { allKinds(x, edit) }, m, button = true) }
      for (row in cells.chunked(if (bigText()) 2 else 3)) Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) { for (k in row) k(Modifier.weight(1f).fillMaxHeight()) }
    }
    FieldRow(x, Field.MODEL, edit)
    FieldRow(x, Field.NAME, edit, stringResource(R.string.system_follow_model))
    if (!f.maker) GlassRow(stringResource(R.string.system_others), value = plural(R.plurals.system_n_fields, others(x).size), onClick = { AppState.go(Route.DeviceMore(c.id)) })
    // 选机型不替人改屏幕，只给一条路。「跟随本机」本来就是长的
    val res = c.after().res
    if (now != null && !VmStore.isFollow(res) && res != long && long >= 0) GlassRow(stringResource(R.string.system_use_long), value = stringResource(R.string.system_res_long), arrow = false, onClick = {
      setNext(c, VmPending.DPI, 0)
      setNext(c, VmPending.RES, long)
      edit { }
    })
  }
}

/** 一格：选中的是蓝底白字 */
@Composable
private fun Choice(text: String, on: Boolean, onClick: () -> Unit, modifier: Modifier, button: Boolean = false) {
  val p = LocalPal.current
  Box(
    modifier.heightIn(min = Dim.Touch).clip(RoundedCornerShape(Dim.RInner)).background(if (on) p.accent else p.track)
      .selectable(on, remember { MutableInteractionSource() }, androidx.compose.foundation.LocalIndication.current, role = if (button) Role.Button else Role.RadioButton, onClick = onClick).padding(horizontal = 6.dp, vertical = 8.dp),
    contentAlignment = Alignment.Center,
  ) { Txt(text, Ty.Link, if (on) Color.White else p.ink, align = TextAlign.Center) }
}

/** 「跟随系统」「Pixel 8」「自定义」 */
internal fun kindName(x: Identity?): String = if (x == null || x.follows()) SAME_AS_SYSTEM else x.preset()?.title ?: Words.get(R.string.system_own)

/** 内置的 + 随机一套 + 自定义 */
private fun allKinds(x: Identity, edit: Edit) {
  val all = DeviceModels.ALL
  val now = x.preset()
  pickOne(R.string.system_kind, listOf(SAME_AS_SYSTEM) + all.map { it.title } + listOf(Words.get(R.string.system_kind_random), Words.get(R.string.system_own)), if (x.follows()) 0 else if (now != null) all.indexOf(now) + 1 else all.size + 2) { i ->
    when (i) {
      all.size + 1 -> askRenew(edit, R.string.system_random_ask) {
        it.use(all.random())
        it.renewAll()
      }
      all.size + 2 -> askField(x, Field.MODEL, edit)
      else -> edit { it.use(all.getOrNull(i - 1)) }
    }
  }
}

/** 新建时选机型（草稿里记编号，空 = 跟随系统） */
internal fun chooseDraftModel(d: Draft) {
  val all = DeviceModels.ALL
  pickOne(R.string.system_kind, listOf(SAME_AS_SYSTEM) + all.map { it.title }, all.indexOfFirst { it.id == d.model } + 1) { d.model = all.getOrNull(it - 1)?.id ?: "" }
}

// ---------------- 其他参数 ----------------

private fun others(x: Identity): List<Field> =
  listOf(Field.BRAND, Field.MAKER, Field.DEVICE, Field.PRODUCT, Field.BOARD, Field.MARKET, Field.SOC_MODEL, Field.SOC_MAKER, Field.DISPLAY) + (if (x.modem) emptyList() else listOf(Field.BASEBAND)) + Field.BOOTLOADER

@Composable
fun DeviceMoreScreen(c: VmConfig) {
  val (x, edit) = rememberIdent(c)
  SubPage(stringResource(R.string.system_others), stringResource(R.string.base_after_restart), who = c.name, float = { PendingBar(c) }) {
    item("rows") { GlassGroup { for (k in others(x)) FieldRow(x, k, edit) } }
  }
}

// ---------------- 一项 ----------------

private fun fieldName(k: Field): String = Words.get(
  when (k) {
    Field.MODEL -> R.string.system_f_model
    Field.BRAND -> R.string.system_f_brand
    Field.MAKER -> R.string.system_f_maker
    Field.DEVICE -> R.string.system_f_device
    Field.PRODUCT -> R.string.system_f_product
    Field.BOARD -> R.string.system_f_board
    Field.MARKET -> R.string.system_f_market
    Field.SOC_MODEL -> R.string.system_f_soc
    Field.SOC_MAKER -> R.string.system_f_soc_maker
    Field.DISPLAY -> R.string.system_f_display
    Field.BASEBAND -> R.string.system_f_baseband
    Field.BOOTLOADER -> R.string.system_f_bootloader
    Field.SERIAL -> R.string.system_f_serial
    Field.MAC -> R.string.system_f_mac
    Field.IMEI -> R.string.system_f_imei
    Field.NAME -> R.string.system_f_name
  },
)

@Composable
private fun FieldRow(x: Identity, k: Field, edit: Edit, empty: String = SAME_AS_SYSTEM) = GlassRow(fieldName(k), value = x.get(k).ifEmpty { empty }, onClick = { askField(x, k, edit) })

/** 谷歌给这台发的编号：问虚拟机，只显示，不存、不进日志 */
@Composable
private fun GsfRow(c: VmConfig) {
  val no by remember(c.id) { derivedStateOf { AppState.tick; engine.guideCannot(c) } }
  val asking by remember { derivedStateOf { AppState.tick; engine.gsfBusy } }
  val title = stringResource(R.string.system_gsf)
  GlassGroup {
    GlassRow(title, sub = stringResource(R.string.system_gsf_sub), value = if (no == "开机后可用") stringResource(R.string.system_after_boot) else null, enabled = no == null && !asking, onClick = {
      engine.gsfAsk(c) { id, error ->
        if (id == null) AppState.alert(title, Words.get(if (error == null) R.string.system_gsf_none else R.string.system_gsf_bad))
        else AppState.dialog = DialogSpec(title, id, Words.get(R.string.system_copy), onConfirm = { AppState.host.copy(id) }, extra = Words.get(R.string.system_gsf_site), onExtra = {
          AppState.host.copy(id)
          AppState.host.openUrl("https://www.google.com/android/uncertified/")
        })
      }
    })
  }
}

/** 编号写在下面一行：右边留给「更换」 */
@Composable
private fun NumberRow(x: Identity, k: Field, edit: Edit) {
  val name = fieldName(k)
  val renew = stringResource(R.string.system_renew)
  GlassRow(name, sub = x.get(k), end = { SmallButton(renew, { edit { it.renew(k) } }, desc = "$renew $name") }, onClick = { askField(x, k, edit) })
}

/** 问一项；写得不对就带着原因再问一次，写过的字还在 */
private fun askField(x: Identity, k: Field, edit: Edit, text: String = x.get(k), wrong: String? = null) {
  val number = k == Field.SERIAL || k == Field.MAC
  val say = if (wrong != null) listOf(wrong, rule(k)).distinct() else listOfNotNull(rule(k), if (number) null else Words.get(if (k == Field.NAME) R.string.system_empty_model else if (k == Field.IMEI) R.string.system_empty_imei else R.string.system_empty))
  AppState.ask(fieldName(k), text, message = say.joinToString("\n"), confirm = Words.get(R.string.base_done)) { s ->
    val why = x.copy().set(k, s)
    if (why != null) askField(x, k, edit, s, LAST.matchEntire(why)?.let { Words.get(R.string.system_id_last, it.groupValues[1]) } ?: Words.get(R.string.system_id_wrong))
    else edit {
      it.set(k, s)
      if (k == Field.IMEI && it.get(k).isEmpty()) it.modem = false
    }
  }
}

private val LAST = Regex("最后一位应该是 (.)")

/** 能写什么（和 Identity 里的规则一样） */
private fun rule(k: Field): String = Words.get(
  when (k) {
    Field.MODEL -> R.string.system_ru_model
    Field.BRAND, Field.MAKER, Field.SOC_MODEL, Field.SOC_MAKER -> R.string.system_ru_words
    Field.DEVICE, Field.PRODUCT, Field.BOARD -> R.string.system_ru_name
    Field.MARKET, Field.DISPLAY, Field.BASEBAND -> R.string.system_ru_text
    Field.BOOTLOADER -> R.string.system_ru_boot
    Field.SERIAL -> R.string.system_ru_serial
    Field.MAC -> R.string.system_ru_mac
    Field.IMEI -> R.string.system_ru_imei
    Field.NAME -> R.string.system_ru_device
  },
)
