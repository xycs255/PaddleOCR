package com.xycs.vmbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.background
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.util.Locale

// 下载系统：官方 GSI、老安卓的官方模拟器镜像和第三方的清单（GsiCatalog）→ 一份的说明页（能不能开机、条款、大小）→ 下载 + 导入（GsiDownloads）→ 「用它新建虚拟手机」。
// 入口：系统库、导入 GSI 页、新建页、首页（有下载时）。

private val gsi: GsiDownloads get() = engine.gsi

private fun catalog() = GsiCatalog.get(store.ctx)

internal fun bootLabel(b: GsiCatalog.Boot): String = when (b) {
  GsiCatalog.Boot.OK -> "能开机"
  GsiCatalog.Boot.UNTESTED -> "没试过"
  GsiCatalog.Boot.NO -> "还开不了机"
}

private fun bootTone(b: GsiCatalog.Boot): Tone = when (b) {
  GsiCatalog.Boot.OK -> Tone.Success
  GsiCatalog.Boot.UNTESTED -> Tone.Warn
  GsiCatalog.Boot.NO -> Tone.Danger
}

/** 清单里的显示方式留在页面外面：点进一份再回来还是原来那样 */
private object GsiListUi {
  var gms by mutableStateOf(false)
  var older by mutableStateOf(false)
}

// ---------------- 清单 ----------------

@Composable
fun DownloadSystemScreen() {
  AppPage(header = { BackHeader("下载系统", badge = "Beta") }) {
    item("now") { LiveTick { GsiNowCard(Modifier.padding(top = 4.dp, bottom = 10.dp)) } }
    item("list") { LiveTick { CatalogList() } }
  }
}

@Composable
private fun CatalogList() {
  val p = LocalPal.current
  val all = catalog().entries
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
    Callout("GSI 只换 system，底层（vendor）和内核还用 App 自带的，所以不是每个版本都开得了机，每一份都写明了。", Tone.Accent, Ic.Info, CalloutStyle.NoteCard)
    Box(Modifier.padding(start = Dim.Gutter, end = Dim.Gutter, top = 14.dp)) {
      SegTabs(listOf("不带谷歌套件", "带谷歌套件"), if (GsiListUi.gms) 1 else 0, { GsiListUi.gms = it == 1 })
    }
    SectionTitle("Google 官方 GSI")
    ListGroup {
      val rows = if (GsiListUi.older) google else newest
      rows.forEachIndexed { i, x -> EntryRow(x, i < rows.lastIndex) }
    }
    val more = google.size - newest.size
    if (more > 0) LinkButton(
      if (GsiListUi.older) "只看每个版本最新的" else "还有 $more 个更早的构建", { GsiListUi.older = !GsiListUi.older }, size = 13,
      modifier = Modifier.padding(start = Dim.Gutter),
    )
    if (!GsiListUi.gms) {
      SectionTitle("Google 官方模拟器镜像")
      T(
        "安卓 10 到 13 用这个：它们的 GSI 配不上 App 的底层，这里的自带底层，也不用先下载 Android 14 原版。", 12, p.text2, lineHeight = 18,
        modifier = Modifier.padding(start = Dim.TextGutter, end = Dim.TextGutter, bottom = 10.dp),
      )
      val images = catalog().images
      ListGroup { images.forEachIndexed { i, x -> EntryRow(x, i < images.lastIndex) } }
    }
    SectionTitle("第三方类原生")
    if (third.isEmpty()) {
      T("只收了不带谷歌套件的。", 13, p.text2, modifier = Modifier.padding(horizontal = Dim.TextGutter))
    } else {
      T(
        "都是 ROM 项目自己发布的，不是 Google 的，也不是我们做的；个人移植的没有收。", 12, p.text2, lineHeight = 18,
        modifier = Modifier.padding(start = Dim.TextGutter, end = Dim.TextGutter, bottom = 10.dp),
      )
      ListGroup { third.forEachIndexed { i, x -> EntryRow(x, i < third.lastIndex) } }
    }
    T(
      "清单核对于 ${catalog().checked}。下载的文件和清单里的校验值对不上就删掉，不会导入。", 12, p.text3, lineHeight = 18,
      modifier = Modifier.padding(start = Dim.TextGutter, end = Dim.TextGutter, top = 16.dp),
    )
  }
}

@Composable
private fun EntryRow(x: GsiCatalog.Entry, divider: Boolean) {
  val here = remember(x.id, gsi.doneId, engine.importingSys) { gsi.installed(x) != null }
  ListRow(
    x.name,
    (if (x.google() || x.image()) "" else "Android ${x.android} · ") + x.date + if (here) " · 已下载" else " · ${VmStore.sizeText(x.size)}",
    trailing = { Badge(bootLabel(x.boot), bootTone(x.boot)) },
    chevron = true, divider = divider, onClick = { AppState.go(Route.SystemInfo(x.id)) },
  )
}

// ---------------- 正在下的 / 刚下好的 ----------------

/** 「下载 34%（380 MB / 1.1 GB）· 12.0 MB/s」；停着时是原因 */
internal fun gsiText(): String {
  val g = gsi
  val have = "已下 ${VmStore.sizeText(g.done)}"
  if (!g.active) return g.error.let { if (it == null) have else if (g.done > 0) "$it · $have" else it }
  if (g.cancelling()) return "正在取消……"
  g.note?.let { return it }
  if (g.what == GsiDownloads.WAIT) return "已经下好，准备导入"
  val pct = if (g.total > 0) g.done * 100 / g.total else 0
  if (g.what != GsiDownloads.GET) return "正在${g.what} $pct%"
  val secs = (android.os.SystemClock.elapsedRealtime() - g.startedAt) / 1000.0
  val speed = if (secs > 1) String.format(Locale.ROOT, " · %.1f MB/s", (g.done - g.startBytes).coerceAtLeast(0) / 1048576.0 / secs) else ""
  return "下载 $pct%（${VmStore.sizeText(g.done)} / ${VmStore.sizeText(g.total)}）$speed"
}

/** 正在下 / 停在半路 / 刚下好的那一份；都没有就什么也不画，哪个页面都能放。onClick 是点卡片去哪 */
@Composable
internal fun GsiNowCard(modifier: Modifier = Modifier, onClick: (() -> Unit)? = null) {
  val p = LocalPal.current
  val g = gsi
  val x = g.entry
  val done = g.doneEntry
  if (x != null) AppCard(modifier = modifier, radius = Dim.R24, padding = PaddingValues(16.dp), onClick = onClick) {
    T(x.title(), 15, p.text, FontWeight.SemiBold, lineHeight = 21)
    Spacer(Modifier.height(10.dp))
    ProgressBar(if (g.total > 0) (g.done.toFloat() / g.total).coerceIn(0f, 1f) else null, desc = "系统下载进度")
    T(gsiText(), 13, if (!g.active && g.error != null && g.error != DownloadRetry.PAUSED) p.danger else p.text2, lineHeight = 19, modifier = Modifier.padding(top = 8.dp))
    if (!g.cancelling()) Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
      if (g.canPause()) PillButton("暂停", { g.pause() }, Modifier.weight(1f), PillKind.Secondary, Ic.Pause, height = 48.dp)
      else if (!g.active) PillButton(if (g.done > 0) "继续" else "重新下载", { startGsi(x) }, Modifier.weight(1f), PillKind.Primary, if (g.done > 0) Ic.Play else Ic.Download, height = 48.dp)
      PillButton("取消", { cancelGsi(x) }, Modifier.weight(1f), PillKind.Danger, height = 48.dp)
    }
  } else if (done != null) AppCard(modifier = modifier, color = p.successBg, radius = Dim.R24, padding = PaddingValues(16.dp)) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      IconTile(Ic.Check, Tone.Success, 44.dp, 14.dp)
      Spacer(Modifier.width(14.dp))
      Column(Modifier.weight(1f)) {
        T("${done.title()} 下好了", 15, p.success, FontWeight.SemiBold, lineHeight = 21)
        T(if (done.boot == GsiCatalog.Boot.NO) "已经导入。这个版本现在还开不了机，先留着等 App 更新。" else "已经导入，在系统库里。", 12, p.text2, lineHeight = 17, modifier = Modifier.padding(top = 2.dp))
      }
    }
    Row(Modifier.fillMaxWidth().padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
      PillButton("知道了", { g.clearDone(); AppState.refresh() }, Modifier.weight(0.6f), PillKind.Secondary, height = 48.dp)
      PillButton("用它新建虚拟手机", { g.doneId?.let { newVmWith(it) } }, Modifier.weight(1f), PillKind.Primary, height = 48.dp)
    }
  }
}

private fun cancelGsi(x: GsiCatalog.Entry) =
  AppState.confirm("取消下载？", "「${x.title()}」已经下的部分会删掉，要用时得重新下。以前导入的系统不动。", "取消下载", danger = true) { gsi.cancel() }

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
  AppState.draft.system = VmConfig.gsi(id)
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
  val x = remember(id) { catalog().find(id) }
  if (x == null) {
    AppPage(header = { BackHeader("下载系统") }) { item("gone") { Callout("清单里没有这个系统了。", Tone.Warn, Ic.Warn, CalloutStyle.Box) } }
    return
  }
  // 条款的勾：同意过的版本直接是勾上的
  var agree by remember(id) { mutableStateOf(gsi.agreed(x)) }
  AppPage(header = { BackHeader("下载系统") }, bottomBar = { LiveTick { InfoBar(x, agree) } }) {
    item("head") { InfoHead(x) }
    item("facts") { InfoFacts(x) }
    item("terms") { if (x.terms != null) TermsCard(x, agree) { agree = it } else PublisherCard(x) }
  }
}

@Composable
private fun InfoHead(x: GsiCatalog.Entry) {
  val p = LocalPal.current
  Column(Modifier.fillMaxWidth()) {
    AppCard(modifier = Modifier.padding(top = 4.dp)) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        IconTile(Ic.Database, if (x.google() || x.image()) Tone.Accent else Tone.Neutral, 48.dp, 15.dp)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
          T(x.title(), 17, p.text, FontWeight.SemiBold, lineHeight = 23)
          T("${x.source.name} 官方发布", 12, p.text2, modifier = Modifier.padding(top = 2.dp))
        }
      }
      T(x.source.about, 13, p.text2, lineHeight = 19, modifier = Modifier.padding(top = 12.dp))
    }
    Callout(
      bootLabel(x.boot) + "。" + x.why, bootTone(x.boot), if (x.boot == GsiCatalog.Boot.OK) Ic.Check else Ic.Warn, CalloutStyle.Box,
      modifier = Modifier.padding(top = 10.dp),
    )
    catalog().instead(x)?.let {
      Callout(
        "想用安卓 ${x.android}，下载「${it.name}」：底层是它自己的，不受这个限制" + (if (it.boot == GsiCatalog.Boot.OK) "，在手机上开到过桌面。" else "（也还没在手机上试过）。"), Tone.Accent, Ic.Info, CalloutStyle.NoteCard,
        action = "去看看" to { AppState.go(Route.SystemInfo(it.id)) }, modifier = Modifier.padding(top = 10.dp),
      )
    }
    if (!store.image.ready() && !x.image()) Callout(
      "开机还要用 Android 14 原版里的底层文件，新建虚拟手机时会一起下载（${AndroidImage.ZIP_SIZE / 1000000} MB）。", Tone.Accent, Ic.Info, CalloutStyle.NoteCard,
      modifier = Modifier.padding(top = 10.dp),
    )
  }
}

@Composable
private fun InfoFacts(x: GsiCatalog.Entry) {
  ListGroup(Modifier.padding(top = 12.dp)) {
    ListRow("安卓版本", value = "${x.android}（API ${x.api}）", minHeight = 46.dp)
    ListRow("构建号", x.build, minHeight = 46.dp)
    ListRow("发布日期", value = x.date, minHeight = 46.dp)
    ListRow("安全补丁", value = x.patch, minHeight = 46.dp)
    ListRow("谷歌套件", value = if (x.gms) "带（Play 商店等）" else "不带", minHeight = 46.dp)
    ListRow("要下载", value = VmStore.sizeText(x.size), minHeight = 46.dp)
    ListRow("装好后占", value = "最多 ${VmStore.sizeText(x.unpacked)}", minHeight = 46.dp, divider = false)
  }
}

/** Google 的许可条款：给原文的链接，自己勾了才能下 */
@Composable
private fun TermsCard(x: GsiCatalog.Entry, agree: Boolean, onChange: (Boolean) -> Unit) {
  val p = LocalPal.current
  Column {
    SectionLabel("Google 的许可条款")
    AppCard(padding = PaddingValues(top = 16.dp, bottom = 4.dp), radius = Dim.R24) {
      T(
        "下载前要同意「Early Access Google Mobile Services and Android ${x.android.removeSuffix("L")} GSI License Agreement」。里面有这几条：" +
          "只能用来测试应用和这个安卓版本兼不兼容；不能修改、反编译，也不能转给别人；按现状提供，不作保证。以网页上的英文原文为准。",
        13, p.text2, lineHeight = 20, modifier = Modifier.padding(horizontal = 18.dp),
      )
      LinkButton("看条款原文（点这个版本的下载链接就会显示）", { AppState.host.openUrl(x.terms) }, Ic.ExternalLink, size = 13, modifier = Modifier.padding(horizontal = 6.dp))
      ToggleRow("我看过并同意这份条款", checked = agree, onChange = onChange, divider = false)
    }
  }
}

@Composable
private fun PublisherCard(x: GsiCatalog.Entry) {
  val p = LocalPal.current
  Column {
    SectionLabel("谁发布的")
    AppCard(padding = PaddingValues(top = 16.dp, bottom = 4.dp), radius = Dim.R24) {
      T(
        if (x.image()) "Google 随 Android SDK 发布的，许可是 Android SDK 的那份，和 App 用的 Android 14 原版一样。App 直接从 Google 的地址下载。"
        else "这个系统由 ${x.source.name} 项目自己发布，不是 Google 的，也不是我们做的。App 直接从项目给的地址下载。",
        13, p.text2, lineHeight = 20, modifier = Modifier.padding(horizontal = 18.dp),
      )
      LinkButton(x.source.site.removePrefix("https://").trimEnd('/'), { AppState.host.openUrl(x.source.site) }, Ic.ExternalLink, size = 13, modifier = Modifier.padding(horizontal = 6.dp))
    }
  }
}

/** 底栏：一句提示（空间不够 / 没连 Wi-Fi / 正在做别的）+ 下载；正在下的是进度，下过的是「用它新建」 */
@Composable
private fun InfoBar(x: GsiCatalog.Entry, agree: Boolean) {
  val p = LocalPal.current
  val g = gsi
  Column(
    Modifier.fillMaxWidth().padding(start = Dim.Gutter, end = Dim.Gutter, top = 10.dp, bottom = 12.dp),
    verticalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    val here = remember(x.id, g.doneId, engine.importingSys) { g.installed(x)?.id() }
    if (here != null) {
      T("已经下载过了，在系统库里", 12, p.text3, align = TextAlign.Center, modifier = Modifier.fillMaxWidth())
      PillButton("用它新建虚拟手机", { newVmWith(here) }, Modifier.fillMaxWidth(), icon = Ic.Plus)
      return@Column
    }
    val mine = g.entry?.id == x.id
    if (mine && g.active) {
      T(gsiText(), 12, p.text2, lineHeight = 17, align = TextAlign.Center, modifier = Modifier.fillMaxWidth())
      ProgressBar(if (g.total > 0) (g.done.toFloat() / g.total).coerceIn(0f, 1f) else null, desc = "系统下载进度")
      if (g.canPause()) PillButton("暂停", { g.pause() }, Modifier.fillMaxWidth(), PillKind.Secondary, Ic.Pause)
      else PillButton("取消", { cancelGsi(x) }, Modifier.fillMaxWidth(), PillKind.Danger, enabled = !g.cancelling())
      return@Column
    }
    val full = g.noSpace(x)
    val hint = when {
      full != null -> full
      mine && g.error != null -> gsiText()
      !agree -> "先看条款并勾选同意"
      !onWifi() -> "没连 Wi‑Fi，用流量会很费"
      else -> "下载在后台做，可以离开这页；断了会自动接着下"
    }
    val bad = full != null || mine && g.error != null && g.error != DownloadRetry.PAUSED
    T(hint, 12, if (bad) p.warn else p.text3, lineHeight = 17, align = TextAlign.Center, modifier = Modifier.fillMaxWidth())
    PillButton(
      if (mine && g.done > 0) "继续下载 · 已下 ${VmStore.sizeText(g.done)}" else "下载 ${VmStore.sizeText(x.size)}",
      {
        g.agree(x)  // 没勾的话按钮点不了
        startGsi(x)
      },
      Modifier.fillMaxWidth(), icon = Ic.Download, enabled = agree && full == null,
    )
  }
}

// ---------------- 别的页面上的入口 ----------------

/** 虚线卡「下载系统」：系统库、新建页、导入页共用 */
@Composable
internal fun DownloadSystemCard(modifier: Modifier = Modifier) {
  val p = LocalPal.current
  val g = gsi
  DashedCard(onClick = { AppState.go(Route.DownloadSystem) }, modifier = modifier.heightIn(min = 64.dp)) {
    Box(Modifier.size(44.dp).clip(CircleShape).background(p.accentSoft), contentAlignment = Alignment.Center) { AppIcon(Ic.Download, null, p.accentText, 22.dp) }
    Spacer(Modifier.width(14.dp))
    Column(Modifier.weight(1f)) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        T(if (g.active) "正在下载系统" else "下载系统", 15, p.accentText, FontWeight.SemiBold, maxLines = 1)
        Spacer(Modifier.width(8.dp))
        Badge("Beta")
      }
      T(
        if (g.entry != null) "${g.name()}：${gsiText()}" else "Google 官方的（Android 10 到 17）和第三方类原生", 12, p.text2, lineHeight = 17,
        modifier = Modifier.padding(top = 2.dp),
      )
    }
    Spacer(Modifier.width(8.dp))
    AppIcon(Ic.Chevron, null, p.text3, 18.dp)
  }
}
