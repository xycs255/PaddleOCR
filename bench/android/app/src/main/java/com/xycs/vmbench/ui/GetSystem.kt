package com.xycs.vmbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext

// 拿到一个系统的几处共用的东西：「下载并新建」、点开一份可以下载的、新建页的「别的系统」。

// ---------------- 下载并新建 ----------------

/**
 * 「下载并新建」：下好以后用默认设置建一台。记着的是清单里的编号，也存在 prefs 里，App 重开、暂停了再接着下都还算数。
 * 没有别的开着就直接开机，有就只建不开。Android 14 原版不走这里，用平常新建的那条路（[Setup]）。
 */
internal object Make {
  private const val PREF = "makeAfter"
  var id by mutableStateOf<String?>(null)
    private set

  /** 还缺的原版已经开始下过：再停下来就是人取消的 */
  private var asked = false

  fun load() {
    id = store.prefs().getString(PREF, null)
  }

  fun set(x: String?) {
    asked = false
    if (id == x) return
    id = x
    store.prefs().edit().putString(PREF, x).apply()
  }

  /** 下好以后会怎样；有别的开着要先说清楚 */
  fun say(): String = "下好后用默认设置建一台，" + (engine.active()?.let { "先不开机（${sayName(it.name)}开着）。" } ?: "直接开机。")

  /** 这一份的下载卡上写的 */
  fun note(x: GsiCatalog.Entry): String? = if (id == x.id) say() else null

  /** 正在补下原版：写在它的下载卡上 */
  fun stockNote(): String? = if (id != null && engine.gsi.entry == null) "开机还要用它的底层文件。" + say() else null

  private class Look(val sys: String?, val stock: Boolean, val pending: Boolean)

  suspend fun check() {
    val want = id ?: return
    val was = engine.downloading
    val l = withContext(UiIo.dispatcher) {
      val x = GsiCatalog.get(store.ctx).find(want)
      val s = x?.let { engine.gsi.installed(it) }
      Look(s?.id(), s == null || store.image.ready() || !store.needsStock(VmConfig.gsi(s.id())), store.image.pending())
    }
    if (id == want) step(want, l, was || engine.downloading)
  }

  private fun step(want: String, l: Look, busy: Boolean) {
    val e = engine
    val g = e.gsi
    if (g.active || g.entry?.id == want) return
    if (l.sys == null) {
      // 刚下好、上面还没读到的等下一次（引擎说完好了还会再来）；别的情形是取消了、清单里没有了
      if (g.doneEntry?.id != want) set(null)
      return
    }
    if (!l.stock) {
      if (busy) asked = true
      if (busy || l.pending || e.dlError != null) return
      if (asked) return set(null)  // 取消了
      e.install()
      asked = e.downloading
      return
    }
    if (e.job != null || e.importingSys || e.retrying() || e.gap.busy) return
    set(null)
    if (g.doneId == l.sys) g.clearDone()
    val d = Draft().apply {
      reset(store)
      use(VmConfig.gsi(l.sys), store)
    }
    createFromDraft(d) { c ->
      val on = engine.active()
      when {
        on != null -> AppState.host.toast("「${c.name}」建好了，先没开机：${sayName(on.name)}开着")
        engine.needsRelaunch(c) || engine.gfxModeStale() -> AppState.host.toast("「${c.name}」建好了，点开机就能用")
        else -> startVm(c, openDetail = false)
      }
    }
  }
}

/** 等下好了就建：根上放一次。App 在后台时先不建，回来再接着 */
@Composable
internal fun MakeWatch() {
  LaunchedEffect(Unit) {
    Make.load()
    snapshotFlow { AppState.tick to Make.id }.conflate().collect { Make.check() }
  }
}

/** 从新建页来的：只给「下载」，不替他另建一台，填好的草稿还在那里等着 */
private fun forNew() = Route.NewSystem in AppState.stack

// ---------------- 下载的按钮 ----------------

/** 按钮要读文件、问系统的：装过没有（系统编号）、现在下不了的原因、连没连 Wi-Fi */
internal class GetFacts(val here: String?, val full: String?, val wifi: Boolean)

@Composable
internal fun rememberGet(x: GsiCatalog.Entry): GetFacts? = rememberOff<GetFacts?>(null, x.id, AppState.tick) {
  val g = engine.gsi
  val mine = g.entry?.id == x.id
  GetFacts(
    g.installed(x)?.id(),
    if (g.active && !mine) "正在下载「${g.name()}」，一次只下一个，等它下完或者先取消它。"
    else if (engine.downloading) "正在下载 Android 14 原版，等它下完再来。" else g.noSpace(x),
    onWifi(),
  )
}

/** 能下的时候：一句提示 +「下载并新建」「只下载」（停在半路的是「继续下载」）。done 在点了以后叫 */
@Composable
internal fun GetButtons(x: GsiCatalog.Entry, agree: Boolean, f: GetFacts?, done: () -> Unit) {
  val p = LocalPal.current
  val g = engine.gsi
  val w = Modifier.fillMaxWidth()
  val mine = g.entry?.id == x.id
  val on = agree && f != null && f.full == null
  // 还开不了机的不给「新建」：建出来也用不了
  val make = !forNew() && !mine && x.boot != GsiCatalog.Boot.NO
  val bad = f?.full != null || mine && g.error != null && g.error != DownloadRetry.PAUSED
  val hint = when {
    f?.full != null -> f.full
    mine && g.error != null -> gsiText()
    !agree -> "先看条款并打开「同意」。"
    make -> Make.say()
    f?.wifi == false -> "没连 Wi‑Fi，会用流量。"
    else -> "下载在后台做，可以离开这页；断了会自动接着下。"
  }
  fun go(m: Boolean?) {
    g.agree(x)  // 没勾的话按钮点不了
    done()
    startGsi(x, m)
  }
  Txt(hint, Ty.Body, if (bad) p.red else p.grey, w, align = TextAlign.Center)
  if (mine) PillButton("继续下载", { go(null) }, w, enabled = on)
  else {
    if (make) PillButton("下载并新建", { go(true) }, w, enabled = on)
    PillButton(if (make) "只下载" else "下载 ${VmStore.sizeText(x.size)}", { go(false) }, w, if (make) PillKind.Secondary else PillKind.Primary, enabled = on)
  }
}

// ---------------- 点开一份可以下载的 ----------------

/** 能不能开机、多大、条款都在这一张里，按钮在最下面；构建号这些细的点「看说明」 */
internal fun downloadSheet(x: GsiCatalog.Entry) {
  AppState.sheet = SheetSpec(x.title()) { close -> GetPanel(x, close) }
}

@Composable
private fun GetPanel(x: GsiCatalog.Entry, close: () -> Unit) {
  val p = LocalPal.current
  var agree by remember(x.id) { mutableStateOf(engine.gsi.agreed(x)) }
  val stock = rememberOff(true, AppState.tick) { store.image.ready() }
  Column {
    Txt("${kindOf(x)} · 下载 ${VmStore.sizeText(x.size)}，装好最多占 ${VmStore.sizeText(x.unpacked)}。${if (x.gms) "带谷歌套件（Play 商店等）" else "不带 Play 商店"}。", Ty.Body, p.grey)
    Consequence(bootLabel(x.boot), x.why, icon = if (x.boot == GsiCatalog.Boot.OK) Ic.Check else Ic.Warn, modifier = Modifier.padding(top = 16.dp))
    if (!stock && !x.image()) Txt("开机还要 Android 14 原版的底层文件（${VmStore.sizeText(AndroidImage.ZIP_SIZE)}），新建时会一起下载。", Ty.Body, p.grey, Modifier.padding(top = 12.dp))
    if (x.terms != null) {
      Txt("Google 的许可条款里有这几条", Ty.Note, modifier = Modifier.padding(top = 16.dp, bottom = 4.dp))
      for (t in TERMS) Row(Modifier.padding(top = 4.dp)) {
        Txt("·", Ty.Body, p.grey)
        Spacer(Modifier.width(8.dp))
        Txt(t, Ty.Body, p.grey, Modifier.weight(1f))
      }
      Txt("以网页上的英文原文为准。", Ty.Small, p.grey, Modifier.padding(top = 8.dp))
    } else Txt(publisher(x), Ty.Body, p.grey, Modifier.padding(top = 16.dp))
    Spacer(Modifier.height(8.dp))
    ListRow("看说明", "构建号 ${x.build}，安全补丁 ${x.patch}", icon = Ic.Info, chevron = true, onClick = { AppState.go(Route.SystemInfo(x.id)) })
    if (x.terms != null) {
      ListRow("看条款原文", "点这个版本的下载链接就会显示", icon = Ic.ExternalLink, onClick = { AppState.host.openUrl(x.terms) })
      ToggleRow("我看过并同意这份条款", checked = agree, onChange = { agree = it }, divider = false, on = "同意", off = "没同意")
    } else ListRow("它的网站", x.source.site.removePrefix("https://").trimEnd('/'), icon = Ic.ExternalLink, divider = false, onClick = { AppState.host.openUrl(x.source.site) })
    LiveTick {
      Column(Modifier.padding(top = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        val f = rememberGet(x)
        if (f?.here != null) PillButton("用它新建虚拟手机", { newVmWith(f.here) }, Modifier.fillMaxWidth()) else GetButtons(x, agree, f, close)
      }
    }
  }
}

/** 还没有的 Android 14 原版 */
internal fun stockSheet() {
  AppState.sheet = SheetSpec("Android 14 原版") { close -> StockPanel(close) }
}

@Composable
private fun StockPanel(close: () -> Unit) {
  val p = LocalPal.current
  val w = Modifier.fillMaxWidth()
  val wifi = rememberOff(true, Unit) { onWifi() }
  Txt("官方 · 下载 ${VmStore.sizeText(AndroidImage.ZIP_SIZE)}，断了会接着下。" + if (wifi) "" else "没连 Wi‑Fi，会用流量。", Ty.Body, p.grey)
  Consequence("能开机", "Google 官方的模拟器镜像，第一次用推荐它。导入的系统大多也要用它的底层文件。", icon = Ic.Check, modifier = Modifier.padding(top = 16.dp))
  LiveTick {
    val g = engine.gsi
    val why = if (g.active) "正在下载「${g.name()}」，等它下完或者先暂停它。" else null
    Column(Modifier.padding(top = 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
      val plain = forNew()
      Txt(why ?: if (plain) "下载在后台做，可以离开这页；断了会自动接着下。" else Make.say(), Ty.Body, p.grey, w, align = TextAlign.Center)
      if (!plain) PillButton("下载并新建", {
        close()
        AppState.draft.reset(store)
        Setup.beginNew()
      }, w, enabled = why == null)
      PillButton(if (plain) "下载" else "只下载", {
        close()
        engine.install()
      }, w, if (plain) PillKind.Primary else PillKind.Secondary, enabled = why == null)
    }
  }
}

// ---------------- 选文件的按钮、新建页的「别的系统」 ----------------

/** 选一个手机上的文件来导入；正在导的是「…去看看」。同时只能导一个：不能点的原因写在下面，没有别的要说时写 note */
@Composable
internal fun ImportButton(text: String, kind: PillKind, note: String? = null) {
  val e = engine
  val busy = Importing.busy()
  val theirs = !busy && e.importingSys  // 下载好的系统在自己装
  val w = Modifier.fillMaxWidth()
  PillButton(if (busy) importLabel() + "，去看看" else text, ::importFile, w, if (busy) PillKind.Secondary else kind, if (busy) null else Ic.Document, enabled = !theirs)
  val why = if (busy) "一次只能导一个，等它做完再选别的。" else if (theirs) "正在装下载的「${e.gsi.name()}」，等它做完再导入。" else note
  if (why != null) Txt(why, Ty.Small, LocalPal.current.grey, Modifier.padding(top = 8.dp))
}

/** 新建页的「别的系统」：导入手机上的，或者下载一个。填过的都留着 */
internal fun otherSystems() {
  AppState.sheet = SheetSpec("别的系统") { OtherSystems() }
}

@Composable
private fun OtherSystems() {
  Column {
    LiveTick { Column { ImportButton("导入手机上的文件", PillKind.Primary, "导好了回到这里，填过的都在。") } }
    val l = rememberOff(lastLib, Unit) { loadLib() }?.more
    Txt("可以下载", Ty.Section, modifier = Modifier.padding(top = 20.dp, bottom = 4.dp))
    l?.forEachIndexed { i, r -> CatalogRowItem(r, i < l.lastIndex, 0.dp) }
    LinkButton("全部可以下载的", { AppState.go(Route.DownloadSystem) }, arrow = true, pad = 0.dp, modifier = Modifier.padding(top = 4.dp))
  }
}
