package com.xycs.vmbench

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext

// 拿到一个系统的几处共用的东西：「下载并新建」、系统详情底下的按钮、新建页的「其他系统」。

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
  fun say(): String = engine.active()?.let { Words.get(R.string.system_make_off, it.name) } ?: Words.get(R.string.system_make_on)

  /** 这一份的下载卡上写的 */
  fun note(x: GsiCatalog.Entry): String? = if (id == x.id) say() else null

  /** 正在补下原版：写在它的下载卡上 */
  fun stockNote(): String? = if (id != null && engine.gsi.entry == null) say() else null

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
        on != null -> AppState.host.toast(Words.get(R.string.system_made_off, c.name, on.name))
        engine.needsRelaunch(c) || engine.gfxModeStale() -> AppState.host.toast(Words.get(R.string.system_made, c.name))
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
    if (g.active && !mine) Words.get(R.string.system_busy_down, sysName(g.name())) else if (engine.downloading) Words.get(R.string.system_busy_down_stock) else g.noSpace(x)?.let { sayWhy(it) },
    onWifi(),
  )
}

/** 能下的时候：「下载并新建虚拟机」「仅下载」（停在半路的是「继续下载」）和要说的一句。done 在点了以后叫 */
@Composable
internal fun GetButtons(x: GsiCatalog.Entry, agree: Boolean, f: GetFacts?, done: () -> Unit) {
  val g = engine.gsi
  val w = Modifier.fillMaxWidth()
  val mine = g.entry?.id == x.id
  val on = agree && f != null && f.full == null
  // 还开不了机的不给「新建」：建出来也用不了
  val make = !forNew() && !mine && x.boot != GsiCatalog.Boot.NO
  val hint = when {
    f?.full != null -> f.full
    mine && g.error != null && g.error != DownloadRetry.PAUSED -> sayWhy(g.error!!, R.string.system_err_get)
    mine -> stringResource(R.string.base_dot, stringResource(R.string.system_paused), haveText(g.done, g.total))
    !agree -> stringResource(R.string.system_agree_first)
    make && engine.active() != null -> Make.say()
    f?.wifi == false -> stringResource(R.string.system_mobile, VmStore.sizeText(x.size))
    else -> null
  }
  fun go(m: Boolean?) {
    g.agree(x)  // 没勾的话按钮点不了
    done()
    startGsi(x, m)
  }
  Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
    if (mine) Two(bigText(), { m -> GlassButton(stringResource(R.string.system_cancel_get), { cancelGsi(x) }, m) }, { m -> MainButton(stringResource(R.string.system_go_get), { go(null) }, m, enabled = on) })
    else {
      if (make) MainButton(stringResource(R.string.system_get_make), { go(true) }, w, enabled = on)
      if (make) GlassButton(stringResource(R.string.system_get_only), { go(false) }, w, enabled = on) else MainButton(stringResource(R.string.system_get_it), { go(false) }, w, enabled = on)
    }
    if (hint != null) NoteText(hint, center = true)
  }
}

/** Android 14 原版的下载按钮 */
@Composable
internal fun StockButtons() {
  val w = Modifier.fillMaxWidth()
  val wifi = rememberOff(true, Unit) { onWifi() }
  val g = engine.gsi
  val why = if (g.active) stringResource(R.string.system_busy_down, sysName(g.name())) else null
  val plain = forNew()
  val note = why ?: if (!plain && engine.active() != null) Make.say() else if (!wifi) stringResource(R.string.system_mobile, VmStore.sizeText(AndroidImage.ZIP_SIZE)) else null
  Column(Modifier.padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
    if (!plain) MainButton(stringResource(R.string.system_get_make), {
      AppState.draft.reset(store)
      Setup.beginNew()
    }, w, enabled = why == null)
    if (plain) MainButton(stringResource(R.string.system_get_it), { engine.install() }, w, enabled = why == null)
    else GlassButton(stringResource(R.string.system_get_only), { engine.install() }, w, enabled = why == null)
    if (note != null) NoteText(note, center = true)
  }
}

// ---------------- 选文件的按钮、新建页的「其他系统」 ----------------

/** 选一个手机上的文件来导入；正在导的写着进度，点了去看。同时只能导一个：不能点的原因写在下面，没有别的要说时写 note */
@Composable
internal fun ImportButton(text: String, note: String? = null) {
  val e = engine
  val busy = Importing.busy()
  val theirs = !busy && e.importingSys  // 下载好的系统在自己装
  Column(Modifier.padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
    GlassButton(if (busy) importLabel() else text, ::importFile, Modifier.fillMaxWidth(), enabled = !theirs)
    val why = if (theirs) stringResource(R.string.system_installing_x, sysName(e.gsi.name())) else note
    if (why != null) NoteText(why, center = true)
  }
}

/** 新建页的「其他系统」：导入手机上的，或者下载一个。填过的都留着 */
internal fun otherSystems() {
  AppState.sheet = SheetSpec(Words.get(R.string.system_other_sys)) { OtherSystems() }
}

@Composable
private fun OtherSystems() {
  val d = rememberOff(lastLib, Unit) { loadLib() }
  Column {
    for (x in d?.more.orEmpty()) CatalogRowItem(x)
    GlassRow(stringResource(R.string.system_all_get), onClick = { AppState.go(Route.DownloadSystem) })
    LiveTick { ImportButton(stringResource(R.string.system_import_here)) }
  }
}
