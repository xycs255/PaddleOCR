package com.xycs.vmbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.util.Locale

// 全部能下载的系统：官方 GSI、老安卓的官方模拟器镜像和第三方的清单（GsiCatalog）→ 一份的说明页（能不能开机、条款、大小）→ 下载 + 导入（GsiDownloads）→ 「用它新建虚拟手机」。
// 入口：系统库的「全部」、新建页的「别的系统」、导入页、首页（有下载时）。

private val gsi: GsiDownloads get() = engine.gsi

private fun catalog() = GsiCatalog.get(store.ctx)

/** 清单（第一次要读 assets，在后台读）；还没读好是 null */
@Composable
private fun rememberCatalog(): GsiCatalog? = rememberOff(GsiCatalog.inst, Unit) { catalog() }

internal fun bootLabel(b: GsiCatalog.Boot): String = when (b) {
  GsiCatalog.Boot.OK -> "能开机"
  GsiCatalog.Boot.UNTESTED -> "没试过"
  GsiCatalog.Boot.NO -> "还开不了机"
}

@Composable
internal fun bootColor(b: GsiCatalog.Boot): Color = LocalPal.current.let {
  when (b) {
    GsiCatalog.Boot.OK -> it.green
    GsiCatalog.Boot.UNTESTED -> it.grey
    GsiCatalog.Boot.NO -> it.red
  }
}

/** 清单里的显示方式留在页面外面：点进一份再回来还是原来那样 */
private object GsiListUi {
  var gms by mutableStateOf(false)
  var older by mutableStateOf(false)
}

// ---------------- 清单 ----------------

@Composable
fun DownloadSystemScreen() {
  val c = rememberCatalog()
  // 哪几份已经在手机上了：导入、删除之后重算
  val key by remember { derivedStateOf { AppState.tick; engine.gsi.doneId to engine.importingSys } }
  val here = rememberOff(emptySet<String>(), key) {
    val infos = store.gsis().map { it.info() }
    catalog().let { it.entries + it.images }.filter { x -> infos.any { x.`is`(it) } }.map { it.id }.toSet()
  }
  AppPage(header = { BackHeader("下载系统", sub = "点一个看说明，再决定下不下", badge = "Beta") }) {
    item("now") { LiveTick { GsiNowCard(Modifier.padding(top = 4.dp, bottom = 4.dp)) } }
    if (c != null) item("list") { CatalogList(c, here) }
    item("file") { LiveTick { FromFile() } }
  }
}

/** 手机上已经有系统文件的走这里 */
@Composable
private fun FromFile() {
  Column(Modifier.padding(horizontal = Dim.Edge).padding(top = 24.dp).fillMaxWidth()) {
    PillButton(importLabel(), ::importFile, Modifier.fillMaxWidth(), PillKind.Secondary, Ic.Document)
  }
}

@Composable
private fun CatalogList(c: GsiCatalog, here: Set<String>) {
  val p = LocalPal.current
  val all = c.entries
  if (all.isEmpty()) {
    Callout("系统清单读不出来，这个安装包可能不完整。", Tone.Danger, Ic.Warn, CalloutStyle.Box)
    return
  }
  val shown = all.filter { it.gms == GsiListUi.gms }
  val google = shown.filter { it.google() }
  // 每个安卓版本先只列最新的一份
  val newest = google.distinctBy { it.android }
  val third = shown.filter { !it.google() }
  Column(Modifier.fillMaxWidth()) {
    SegTabs(listOf("不带谷歌套件", "带谷歌套件"), if (GsiListUi.gms) 1 else 0, { GsiListUi.gms = it == 1 }, modifier = Modifier.padding(horizontal = Dim.Edge).padding(top = 4.dp))
    SectionTitle("Google 官方")
    Note("只换系统本身，底层文件和内核还用 App 自带的，所以不是每个版本都开得了机。")
    Rows(if (GsiListUi.older) google else newest, here)
    val more = google.size - newest.size
    if (more > 0) LinkButton(
      if (GsiListUi.older) "只看每个版本最新的" else "还有 $more 个更早的", { GsiListUi.older = !GsiListUi.older },
      modifier = Modifier.padding(start = Dim.Edge), pad = 0.dp,
    )
    if (!GsiListUi.gms) {
      SectionTitle("Google 官方模拟器镜像")
      Note("安卓 10 到 13 用这个：它们的 GSI 配不上 App 的底层，这里的自带底层，也不用先下载 Android 14 原版。")
      Rows(c.images, here)
    }
    SectionTitle("第三方")
    if (third.isEmpty()) Note("只收了不带谷歌套件的。") else {
      Note("都是做这个系统的项目自己发布的，不是 Google 的，也不是我们做的；个人移植的没有收。")
      Rows(third, here)
    }
    Txt(
      "清单核对于 ${c.checked}。下载的文件和清单里的校验值对不上就删掉，不会导入。", Ty.Small, p.grey,
      Modifier.padding(horizontal = Dim.Edge).padding(top = 16.dp),
    )
  }
}

@Composable
private fun Note(text: String) = Txt(text, Ty.Small, LocalPal.current.grey, Modifier.padding(horizontal = Dim.Edge).padding(bottom = 4.dp))

@Composable
private fun Rows(l: List<GsiCatalog.Entry>, here: Set<String>) {
  l.forEachIndexed { i, x ->
    SystemRow(x.android, x.name, "${x.date} · " + if (x.id in here) "已装好" else VmStore.sizeText(x.size), bootLabel(x.boot), bootColor(x.boot), i < l.lastIndex) {
      AppState.go(Route.SystemInfo(x.id))
    }
  }
}

// ---------------- 正在下的 / 刚下好的 ----------------

/** 「下载 34%（380 MB / 1.1 GB）· 12.0 MB/s」；停着时是原因 */
internal fun gsiText(): String {
  val g = gsi
  val have = "已下 ${VmStore.sizeText(g.done)}"
  if (!g.active) return g.error.let { if (it == null) have else if (g.done > 0) "$it · $have" else it }
  if (g.cancelling()) return "正在取消…"
  g.note?.let { return it }
  if (g.what == GsiDownloads.WAIT) return "已经下好，准备导入"
  val pct = if (g.total > 0) g.done * 100 / g.total else 0
  if (g.what != GsiDownloads.GET) return "正在${g.what} $pct%"
  val secs = (android.os.SystemClock.elapsedRealtime() - g.startedAt) / 1000.0
  val speed = if (secs > 1) String.format(Locale.ROOT, " · %.1f MB/s", (g.done - g.startBytes).coerceAtLeast(0) / 1048576.0 / secs) else ""
  return "下载 $pct%（${VmStore.sizeText(g.done)} / ${VmStore.sizeText(g.total)}）$speed"
}

/** 卡片名字下面那行：「已下 362 / 863 MB」「正在校验 40%」 */
private fun gsiSub(g: GsiDownloads): String = when {
  g.cancelling() -> "正在取消…"
  g.active && g.what == GsiDownloads.WAIT -> "已经下好，准备导入"
  g.active && g.what != GsiDownloads.GET -> "正在${g.what} ${if (g.total > 0) g.done * 100 / g.total else 0}%"
  g.done > 0 -> downloadLine(if (g.active) "正在下载" else if (g.error == null || g.error == DownloadRetry.PAUSED) "暂停了" else "停住了", g.done, g.total)
  else -> "${kindOf(g.entry!!)} · ${VmStore.sizeText(g.entry!!.size)}"
}

/** 正在下 / 停在半路 / 刚下好的那一份；都没有就什么也不画，哪个页面都能放。onClick 是点卡片去哪 */
@Composable
internal fun GsiNowCard(modifier: Modifier = Modifier, onClick: (() -> Unit)? = null) {
  val p = LocalPal.current
  val g = gsi
  val x = g.entry
  val done = g.doneEntry
  if (x != null) {
    val paused = g.error == DownloadRetry.PAUSED
    DownloadCard(
      x.android, x.title(), gsiSub(g), if (g.total > 0) (g.done.toFloat() / g.total).coerceIn(0f, 1f) else if (g.active) null else 0f,
      if (g.cancelling()) null else if (g.active) g.note else if (paused) null else g.error, bad = !g.active && g.error != null && !paused,
      acts = if (g.cancelling()) emptyList() else listOfNotNull(
        Act("取消", "取消下载 ${x.title()}") { cancelGsi(x) },
        if (g.canPause()) Act("暂停", "暂停下载 ${x.title()}") { g.pause() }
        else if (!g.active) Act(if (paused || g.error == null) "继续" else "重试", "接着下载 ${x.title()}") { startGsi(x) } else null,
      ),
      modifier = modifier, onClick = onClick,
    )
  } else if (done != null) AppCard(modifier) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
      VersionDisc(done.android)
      Column(Modifier.weight(1f)) {
        Txt("${done.title()} 下好了", Ty.Note)
        Txt(if (done.boot == GsiCatalog.Boot.NO) "已经导入。这个版本现在还开不了机，先留着等 App 更新。" else "已经导入，在系统库里。", Ty.Small, p.grey)
      }
      AppIcon(Ic.Check, null, p.green, Dim.IconRow)
    }
    Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
      PillButton("用它新建虚拟手机", { g.doneId?.let { newVmWith(it) } }, Modifier.weight(1f), PillKind.Secondary)
      LinkButton("知道了", { g.clearDone(); AppState.refresh() })
    }
  }
}

private fun cancelGsi(x: GsiCatalog.Entry) {
  AppState.dialog = DialogSpec(
    "取消下载？", "「${x.title()}」已经下的部分会删掉，要用时得重新下。别的系统不动。", "取消下载", danger = true, cancel = "接着下", onConfirm = { gsi.cancel() },
  )
}

/** 用这个系统新建：从新建页来的就回到那一页、替它选上，别的都留着；不然开一份新的 */
internal fun newVmWith(id: String) {
  gsi.clearDone()
  val i = AppState.stack.lastIndexOf(Route.NewSystem)
  if (i >= 0) while (AppState.stack.lastIndex > i) AppState.back()
  else {
    AppState.draft.reset(store)
    AppState.go(Route.NewSystem)
  }
  AppState.draft.cloneFrom = null
  AppState.draft.use(VmConfig.gsi(id), store)
}

// ---------------- 开始下载之前要说清楚的 ----------------

/** 开始 / 接着下：开不了机的、没连 Wi-Fi 的、会顶掉另一份的，先说清楚再下 */
internal fun startGsi(x: GsiCatalog.Entry) {
  gsi.cannotStart(x)?.let {
    AppState.host.toast(it)
    return
  }
  val go = {
    val why = gsi.start(x)
    if (why != null) AppState.host.toast(why)
    else if (store.prefs().getBoolean("notifyBoot", true)) AppState.host.requestNotifications()
  }
  val old = gsi.entry
  val again = old?.id == x.id
  val left = x.size - if (again) gsi.done else 0
  val warn = listOfNotNull(
    if (x.boot == GsiCatalog.Boot.NO && !again) x.why + (catalog().instead(x)?.let { "想用安卓 ${x.android} 就下载「${it.name}」。" } ?: "可以先下下来留着。") else null,
    if (left > 0 && !onWifi()) "没连 Wi‑Fi，会用掉约 ${VmStore.sizeText(left)} 流量。" else null,
    if (old != null && !again) "「${old.title()}」下到一半（${VmStore.sizeText(gsi.done)}），一次只能留一份，会删掉它。" else null,
  )
  if (warn.isEmpty()) return go()
  AppState.confirm(
    if (x.boot == GsiCatalog.Boot.NO && !again) "这个版本还开不了机，还要下吗？" else if (again) "接着下？" else "现在下载？",
    warn.joinToString("\n\n"), if (again) "继续" else "下载",
  ) { go() }
}

// ---------------- 一份系统的说明页 ----------------

@Composable
fun SystemInfoScreen(id: String) {
  val c = rememberCatalog()
  val x = remember(id, c) { c?.find(id) }
  if (x == null) {
    AppPage(header = { BackHeader("系统说明") }) { if (c != null) item("gone") { Callout("清单里没有这个系统了。", Tone.Warn, Ic.Warn, CalloutStyle.Box) } }
    return
  }
  // 条款的勾：同意过的版本直接是勾上的
  var agree by remember(id) { mutableStateOf(gsi.agreed(x)) }
  AppPage(header = { BackHeader("系统说明") }, bottomBar = { LiveTick { InfoBar(x, agree) } }) {
    item("head") { InfoHead(c!!, x) }
    item("facts") { InfoFacts(x) }
    item("terms") { if (x.terms != null) TermsBlock(x, agree) { agree = it } else PublisherBlock(x) }
  }
}

@Composable
private fun InfoHead(c: GsiCatalog, x: GsiCatalog.Entry) {
  val p = LocalPal.current
  val stock = rememberOff(true, AppState.tick) { store.image.ready() }
  Column(Modifier.padding(horizontal = Dim.Edge).padding(top = 4.dp).fillMaxWidth()) {
    Txt(x.title(), Ty.HomeName)
    Txt("${x.source.name} 官方发布", Ty.Value, p.grey, Modifier.padding(top = 2.dp))
    Txt(x.source.about, Ty.Body, p.grey, Modifier.padding(top = 12.dp))
    Consequence(bootLabel(x.boot), x.why, icon = if (x.boot == GsiCatalog.Boot.OK) Ic.Check else Ic.Warn, modifier = Modifier.padding(top = 20.dp))
    c.instead(x)?.let {
      Consequence(
        "想用安卓 ${x.android}，下载「${it.name}」",
        "底层是它自己的，不受这个限制" + if (it.boot == GsiCatalog.Boot.OK) "，在手机上开到过桌面。" else "（也还没在手机上试过）。", icon = Ic.Info,
        modifier = Modifier.padding(top = 16.dp),
      )
      LinkButton("去看看", { AppState.go(Route.SystemInfo(it.id)) }, arrow = true, pad = 0.dp, modifier = Modifier.padding(start = Dim.IconRow + Dim.IconGap))
    }
    if (!stock && !x.image()) Consequence(
      "还要下载 Android 14 原版", "开机要用它里面的底层文件，新建虚拟手机时会一起下载（${VmStore.sizeText(AndroidImage.ZIP_SIZE)}）。", icon = Ic.Info,
      modifier = Modifier.padding(top = 16.dp),
    )
  }
}

@Composable
private fun InfoFacts(x: GsiCatalog.Entry) {
  Column {
    SectionTitle("这一份")
    ListGroup {
      ListRow("安卓版本", value = "${x.android}（API ${x.api}）")
      ListRow("构建号", value = x.build)
      ListRow("发布日期", value = x.date)
      ListRow("安全补丁", value = x.patch)
      ListRow("谷歌套件", value = if (x.gms) "带（Play 商店等）" else "不带")
      ListRow("要下载", value = VmStore.sizeText(x.size))
      ListRow("装好后占", value = "最多 ${VmStore.sizeText(x.unpacked)}", divider = false)
    }
  }
}

/** Google 的许可条款：给原文的链接，自己勾了才能下 */
@Composable
private fun TermsBlock(x: GsiCatalog.Entry, agree: Boolean, onChange: (Boolean) -> Unit) {
  Column {
    SectionTitle("Google 的许可条款")
    Txt(
      "下载前要同意「Early Access Google Mobile Services and Android ${x.android.removeSuffix("L")} GSI License Agreement」。里面有这几条：" +
        "只能用来测试应用和这个安卓版本兼不兼容；不能修改、反编译，也不能转给别人；按现状提供，不作保证。以网页上的英文原文为准。",
      Ty.Body, LocalPal.current.grey, Modifier.padding(horizontal = Dim.Edge),
    )
    LinkButton("看条款原文（点这个版本的下载链接就会显示）", { AppState.host.openUrl(x.terms) }, Ic.ExternalLink, modifier = Modifier.padding(horizontal = Dim.Edge), pad = 0.dp)
    ListGroup { ToggleRow("我看过并同意这份条款", checked = agree, onChange = onChange, divider = false, on = "同意", off = "没同意") }
  }
}

@Composable
private fun PublisherBlock(x: GsiCatalog.Entry) {
  Column {
    SectionTitle("谁发布的")
    Txt(
      if (x.image()) "Google 随 Android SDK 发布的，许可是 Android SDK 的那份，和 App 用的 Android 14 原版一样。App 直接从 Google 的地址下载。"
      else "这个系统由 ${x.source.name} 项目自己发布，不是 Google 的，也不是我们做的。App 直接从项目给的地址下载。",
      Ty.Body, LocalPal.current.grey, Modifier.padding(horizontal = Dim.Edge),
    )
    LinkButton(x.source.site.removePrefix("https://").trimEnd('/'), { AppState.host.openUrl(x.source.site) }, Ic.ExternalLink, modifier = Modifier.padding(horizontal = Dim.Edge), pad = 0.dp)
  }
}

/** 底栏要读文件、问系统的：装过没有（系统编号）、空间不够的那句、连没连 Wi-Fi */
private class BarFacts(val here: String?, val full: String?, val wifi: Boolean)

/** 底栏：一句提示（空间不够 / 没连 Wi-Fi / 正在做别的）+ 下载；正在下的是进度，下过的是「用它新建」 */
@Composable
private fun InfoBar(x: GsiCatalog.Entry, agree: Boolean) {
  val p = LocalPal.current
  val g = gsi
  val f = rememberOff<BarFacts?>(null, x.id, AppState.tick) { BarFacts(g.installed(x)?.id(), g.noSpace(x), onWifi()) }
  Column(Modifier.fillMaxWidth().padding(horizontal = Dim.Edge).padding(top = 10.dp, bottom = Dim.Bottom), verticalArrangement = Arrangement.spacedBy(10.dp)) {
    if (f?.here != null) {
      Txt("已经装好了，在系统库里", Ty.Body, p.grey, Modifier.fillMaxWidth(), align = TextAlign.Center)
      PillButton("用它新建虚拟手机", { newVmWith(f.here) }, Modifier.fillMaxWidth())
      return@Column
    }
    val mine = g.entry?.id == x.id
    if (mine && g.active) {
      Txt(gsiText(), Ty.Body, p.grey, Modifier.fillMaxWidth(), align = TextAlign.Center)
      ProgressBar(if (g.total > 0) (g.done.toFloat() / g.total).coerceIn(0f, 1f) else null, desc = "系统下载进度")
      Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        PillButton("取消下载", { cancelGsi(x) }, Modifier.weight(1f), PillKind.Quit, height = Dim.ButtonBig, busy = if (g.cancelling()) "正在取消…" else null)
        if (g.canPause()) PillButton("暂停", { g.pause() }, Modifier.weight(1f), PillKind.Secondary, height = Dim.ButtonBig)
      }
      return@Column
    }
    val full = f?.full
    val bad = full != null || mine && g.error != null && g.error != DownloadRetry.PAUSED
    val hint = when {
      full != null -> full
      mine && g.error != null -> gsiText()
      !agree -> "先看条款并打开「同意」"
      f?.wifi == false -> "没连 Wi‑Fi，会用流量"
      else -> "下载在后台做，可以离开这页；断了会自动接着下"
    }
    Txt(hint, Ty.Body, if (bad) p.red else p.grey, Modifier.fillMaxWidth(), align = TextAlign.Center)
    PillButton(
      if (mine && g.done > 0) "继续下载" else "下载 ${VmStore.sizeText(x.size)}",
      {
        g.agree(x)  // 没勾的话按钮点不了
        startGsi(x)
      },
      Modifier.fillMaxWidth(), enabled = agree && full == null,
    )
  }
}
