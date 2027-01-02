package com.xycs.vmbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PageSize
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlin.math.absoluteValue
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// 首页（样稿 NHome）：手机图左右滑着选一台，名字和状态，打开 / 开机，正在使用的那一条，处理器和内存。
// 流畅：页面自己不读 AppState.tick。homeModel() 在 derivedStateOf 里只读内存里的东西，算出来一样就不重画；
// 要读文件、问系统的（系统名、上次有没有开成、为什么开不了）由 HomeFacts 在后台算好。手机图是静态的小图（PhoneStill），不是真画面。

/** 一台的「事实」：得读文件才知道的 */
data class VmFact(val system: String, val api: Int, val why: String?, val failed: Boolean, val crashed: Boolean = false, val maker: Boolean = false)

/** 首页要读文件的东西：后台算，算好了换掉。第一次还没算好时 vms 是空的 */
data class HomeFacts(val vms: Map<String, VmFact> = emptyMap(), val imageReady: Boolean = true, val needImage: Boolean = false, val createReady: Boolean = false) {
  companion object {
    var now by mutableStateOf(HomeFacts())
      private set

    /** 后台线程调；打开 App 时先算一次，首页一出来就有 */
    fun load(list: List<VmConfig>): HomeFacts = HomeFacts(
      list.associate { it.id to VmFact(store.systemName(it), store.gsiOf(it)?.api() ?: 0, engine.cannotStart(it), lastBootFailed(it), (lastFailStage(it) ?: 0) >= VmEngine.DONE, store.isMaker(it)) },
      store.image.ready(), list.any { store.needsStock(it.system) }, Setup.pending && Setup.ready(),
    )

    fun set(f: HomeFacts) {
      now = f
    }
  }
}

enum class HomeRun { Off, Booting, On, Stopping }

/** 一台要写的 */
data class HomeVm(
  val id: String, val name: String, val run: HomeRun, val system: String, val why: String?,
  val failed: Boolean = false, val crashed: Boolean = false, val step: Int = 0, val locked: Boolean = false, val still: String = "", val ratio: Float = 2.2f,
  /** 正在自己一种种试，中间会重启，先不让进画面 */
  val trying: Boolean = false,
  /** 在等它关机，关好了开这台 */
  val waitFor: String? = null,
  val never: Boolean = false,
  /** 正在下载系统：「未下载系统」要换一句话说 */
  val getting: Boolean = false,
)

/** vms 按建的先后；first = 先停在哪台：开着的那台，没有就是最近用过的 */
data class HomeModel(val vms: List<HomeVm>, val first: Int)

/** 首页、详情页写的系统名：「Android 14 原版」只写「Android 14」，别的照 [sysName] */
internal fun shortSystem(s: String): String = if (s.endsWith(STOCK)) s.removeSuffix(STOCK) else sysName(s)

private const val STOCK = " 原版"

/** 只读内存里的东西（引擎的字段、列表），可以在 derivedStateOf 里调 */
internal fun homeModel(vms: List<VmConfig>, facts: HomeFacts): HomeModel {
  val e = engine
  val run = e.active()?.let { a -> vms.firstOrNull { it.id == a.id } }
  return HomeModel(vms.map { c ->
    val f = facts.vms[c.id]
    val mine = run === c
    val on = mine && e.isRunning(c)
    val trying = mine && e.trialOn(c)
    val state = when {
      !mine -> HomeRun.Off
      trying -> HomeRun.Booting
      on && e.shuttingDown -> HomeRun.Stopping
      on && e.booted() -> HomeRun.On
      else -> HomeRun.Booting
    }
    val failed = !mine && f?.failed == true
    HomeVm(
      c.id, c.name, state, shortSystem(f?.system ?: ""), if (run == null && !failed) f?.why else null,  // 上次没开成的先去看原因，那一页会说开不了的理由
      failed, failed && f?.crashed == true, if (on) bootStep6(e.stage) else 0, c.noCapture, if (mine) stillKey(c) else "", e.screenSize(c).let { it[1].toFloat() / it[0] }, trying,
      if (waitingToStart(c)) run?.name else null, c.lastRun <= 0, e.downloading,
    )
  }, vms.indexOf(run ?: vms.maxByOrNull { it.lastRun }).coerceAtLeast(0))
}

@Composable
fun HomeScreen() {
  val m by remember {
    derivedStateOf {
      AppState.tick
      homeModel(store.list(), HomeFacts.now)
    }
  }
  LaunchedEffect(Unit) {
    snapshotFlow { AppState.tick }.conflate().collect {
      val list = store.list()
      HomeFacts.set(withContext(UiIo.dispatcher) {
        try {
          HomeFacts.load(list)
        } catch (e: Exception) {  // 正好在删 / 换系统：留着上一次的，下次变了再算
          HomeFacts.now
        }
      })
    }
  }
  val pager = rememberPagerState(m.first) { m.vms.size }
  KeepPage(pager, m)
  val at = pager.targetPage.coerceIn(0, (m.vms.size - 1).coerceAtLeast(0))
  val name = stringResource(R.string.base_app_name)
  TabPage(name, {
    RoundButton(Ic.Plus, stringResource(R.string.phone_new), { newVm() })
    m.vms.getOrNull(at)?.let { v -> RoundButton(Ic.MoreV, stringResource(R.string.base_more), { openMore(v.id) }) }
  }) {
    val v = m.vms.getOrNull(at)
    if (v == null) item("empty") { HomeEmpty() }
    else item("main") { HomeMainBlock(m, pager, v) }
    item("notices") { HomeNotices() }
  }
}

/** 有一台开起来了就转到它；前面的删了、后面加了，还停在原来那台 */
@Composable
private fun KeepPage(pager: PagerState, m: HomeModel) {
  val still = rememberReduceMotion()
  var was by rememberSaveable { mutableStateOf("") }
  val run = m.vms.firstOrNull { it.run != HomeRun.Off }?.id
  val ids = m.vms.map { it.id }
  var seen by rememberSaveable { mutableStateOf(run) }  // 自己滑到别处去了，退回来时不再拉走
  LaunchedEffect(run) {
    if (run == seen) return@LaunchedEffect
    seen = run
    val i = ids.indexOf(run ?: return@LaunchedEffect)
    if (i < 0 || i == pager.currentPage) return@LaunchedEffect
    if (still) pager.scrollToPage(i) else pager.animateScrollToPage(i)
  }
  LaunchedEffect(ids) {
    val i = ids.indexOf(was)
    if (i >= 0 && i != pager.currentPage) pager.scrollToPage(i)
    snapshotFlow { pager.settledPage }.collect { p -> ids.getOrNull(p)?.let { was = it } }
  }
}

/** 手机图最矮、最高多少（样稿里 360） */
private val LOW = 150.dp
private val HIGH = 360.dp

/**
 * 手机图（连头上留给影子的那一截）多高、下面的几块有几块放得进一屏。parts = 下面每一块的高；cap = 全都放得下时最多多高。
 * 放不下的从最后一块起整块挪到底栏下面去，不露半截；头几块怎么都放不下时手机图就用最矮的。单位都一样就行
 */
internal fun homeFit(room: Int, parts: List<Int>, gap: Int, low: Int, high: Int, cap: Int = high): Pair<Int, Int> {
  for (n in parts.size downTo 1) {
    val left = room - parts.take(n).sumOf { it + gap }
    if (left >= low) return minOf(left, if (n == parts.size) cap else high) to n
  }
  return low to 0
}

/** 手机图（能左右滑）+ 名字、状态 + 按钮 + 正在使用 + 处理器和内存。横屏时手机图在左、别的在右。手机图用剩下的高度，底栏不压在字上 */
@Composable
private fun HomeMainBlock(m: HomeModel, pager: PagerState, v: HomeVm) {
  val k = LocalConfiguration.current
  val side = k.screenWidthDp >= 560 && k.screenHeightDp < 520
  val big = bigText()
  val nav = LocalNavInset.current
  val page = LocalPageHeight.current.takeIf { it > 0.dp } ?: k.screenHeightDp.dp
  val room = page - WindowInsets.statusBars.asPaddingValues().calculateTopPadding() - TAB_BAR - nav
  // 开着、正在使用、两张数据卡都在时下面大概多高：手机图按它定，开关机、有人用位置时不忽大忽小
  val full = with(LocalDensity.current) { (54.sp.toDp() + 2.dp) + 52.dp + (if (big) 90.dp else 56.dp) + (if (big) 230.dp else 48.sp.toDp() + 62.dp) + Dim.Gap * 4 }
  SubcomposeLayout(Modifier.fillMaxWidth()) { c ->
    val gap = Dim.Gap.roundToPx()
    val under = nav.roundToPx()
    val space = room.roundToPx()
    val w = c.maxWidth
    val from = if (side) ((w - 20.dp.roundToPx()) * 0.42f).toInt() else 0
    val wide = if (side) w - from - 20.dp.roundToPx() else w
    val parts = subcompose("below") {
      HomeTitle(v)
      HomeActions(v)
      HomeInUse(v, side || k.screenWidthDp < 360)
      HomeStats(v)
    }.map { it.measure(Constraints(minWidth = wide, maxWidth = wide)) }
    val sizes = parts.map { it.height }
    val (high, fit) = if (side) space.coerceAtLeast(LOW.roundToPx()) to homeFit(space + gap, sizes, gap, 0, 0).second
    else {
      val left = (room - full).roundToPx()
      homeFit(space, sizes, gap, LOW.roundToPx(), HIGH.roundToPx(), if (left >= LOW.roundToPx()) minOf(left, HIGH.roundToPx()) else HIGH.roundToPx())
    }
    // 两边的手机图伸到屏幕边上，不受页面边距管；横屏时一页占满左边那一栏，不露出旁边那台
    val out = if (side) 0 else Dim.Edge.roundToPx()
    val phones = subcompose("phones") { Phones(m, pager, high.toDp(), side, Modifier) }.map { it.measure(Constraints.fixedWidth(if (side) from else w + 2 * out)) }
    val ys = ArrayList<Int>()
    var y = if (side) ((space - sizes.take(fit).sumOf { it + gap } + gap) / 2).coerceAtLeast(0) else high + gap
    for ((i, h) in sizes.withIndex()) {
      if (i == fit && fit > 0) y = maxOf(y, space + if (side) under else gap)  // 横屏时底栏不够宽，盖不住：挪到屏幕外面去
      ys += y
      y += h + gap
    }
    layout(w, maxOf(y - gap, high)) {
      phones.forEach { it.place(-out, 0) }
      parts.forEachIndexed { i, p -> p.place(w - wide, ys[i]) }
    }
  }
}

private val SHADOW = 76.dp

/** 手机图，中间的最大，两边的小一圈、淡一半。high 里头上空一截给影子，不然影子被框切出一条直边；alone = 一页占满，看不到旁边的 */
@Composable
private fun Phones(m: HomeModel, pager: PagerState, high: Dp, alone: Boolean, modifier: Modifier) {
  val scope = rememberCoroutineScope()
  val still = rememberReduceMotion()
  val top = high * 0.07f
  val w = (high - top) / PHONE_RATIO
  BoxWithConstraints(modifier) {
    val gap = w * 0.25f
    HorizontalPager(
      pager, Modifier.fillMaxWidth().layout { mm, c ->
        // 手机图的影子伸到下面一块里：滑动的框多留一截，占的地方不算它
        val b = mm.measure(c)
        layout(b.width, b.height - SHADOW.roundToPx()) { b.place(0, 0) }
      }, (if (alone) 0.dp else ((maxWidth - w) / 2).coerceAtLeast(0.dp)).let { PaddingValues(it, top, it, SHADOW) }, if (alone) PageSize.Fill else PageSize.Fixed(w), beyondViewportPageCount = 1,
      pageSpacing = gap, key = { m.vms.getOrNull(it)?.id ?: it }, userScrollEnabled = m.vms.size > 1, verticalAlignment = Alignment.CenterVertically,
    ) { i ->
      val v = m.vms.getOrNull(i) ?: return@HorizontalPager
      val mine = i == pager.targetPage
      Box(if (alone) Modifier.fillMaxWidth() else Modifier, contentAlignment = Alignment.Center) { HomePicture(v, w, mine, Modifier.graphicsLayer {
        val d = (pager.currentPage - i + pager.currentPageOffsetFraction).absoluteValue.coerceIn(0f, 1f)
        scaleX = 1f - 0.24f * d
        scaleY = scaleX
        alpha = 1f - 0.5f * d
      }) { scope.launch { if (still) pager.scrollToPage(i) else pager.animateScrollToPage(i) } } }
    }
  }
}

@Composable
private fun HomePicture(m: HomeVm, width: Dp, front: Boolean, modifier: Modifier, toFront: () -> Unit) {
  val on = m.run == HomeRun.On || m.run == HomeRun.Stopping
  val still = rememberStill(m.still, m.run == HomeRun.On, m.ratio, width)
  val face = when {
    m.failed -> PhoneFace.Failed
    m.run == HomeRun.Booting -> PhoneFace.Booting
    on && m.locked -> PhoneFace.Locked
    m.run == HomeRun.On || on && still != null -> PhoneFace.On  // 正在关机：留着最后那一张，没有就当关着
    else -> PhoneFace.Off
  }
  val desc = stringResource(
    if (!front) R.string.phone_show_x else if (m.run == HomeRun.On) R.string.phone_open_x else if (m.run == HomeRun.Booting) R.string.phone_progress_x else R.string.phone_manage_x, m.name,
  )
  PhonePicture(
    face, width,
    modifier.sharedPhone(m.id, width, face, still, m.step)
      .tap({ if (!front) toFront() else AppState.go(if (m.run == HomeRun.On) Route.Screen(m.id) else Route.Detail(m.id)) }, ring = width * PHONE_ROUND).semantics { contentDescription = desc },
    still, m.step, wallOf(m.id),
  )
}

/** 名字、「Android 17 · 运行中」；点了看这台的详情 */
@Composable
private fun HomeTitle(v: HomeVm) {
  val p = LocalPal.current
  val state = when {
    v.failed -> stringResource(if (v.crashed) R.string.phone_crashed else R.string.phone_failed)
    v.waitFor != null -> stringResource(R.string.phone_waiting, v.waitFor)
    v.run == HomeRun.On -> stringResource(R.string.phone_running)
    v.run == HomeRun.Booting -> stringResource(if (v.trying) R.string.phone_trying else R.string.phone_booting)
    v.run == HomeRun.Stopping -> stringResource(R.string.phone_stopping)
    v.never -> stringResource(R.string.phone_never)
    else -> stringResource(R.string.phone_off)
  }
  Column(
    Modifier.fillMaxWidth().padding(top = 2.dp).tap({ AppState.go(Route.Detail(v.id)) }, label = stringResource(R.string.phone_details), area = true), horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    Txt(v.name, Ty.Name, modifier = Modifier.sharedName(v.id, v.name, Ty.Name).semantics { heading() }, maxLines = 2, align = TextAlign.Center)
    Txt(if (v.system.isEmpty()) state else stringResource(R.string.base_dot, v.system, state), Ty.Value, p.grey, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, align = TextAlign.Center)
  }
}

/** 打开 / 查看进度 / 查看原因 / 开机；开着、正在开机时右边是电源 */
@Composable
private fun HomeActions(v: HomeVm) {
  val detail = { AppState.go(Route.Detail(v.id)) }
  Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
      val w = Modifier.weight(1f)
      when {
        v.run == HomeRun.On -> MainButton(stringResource(R.string.phone_open), { AppState.go(Route.Screen(v.id)) }, w, big = true)
        v.run == HomeRun.Booting -> MainButton(stringResource(R.string.phone_progress), detail, w, big = true)
        v.run == HomeRun.Stopping -> MainButton("", {}, w, busy = stringResource(R.string.phone_stopping), big = true)
        v.waitFor != null -> MainButton("", {}, w, busy = stringResource(R.string.phone_waiting, v.waitFor), big = true)
        v.failed -> MainButton(stringResource(R.string.phone_why), detail, w, big = true)
        else -> MainButton(stringResource(R.string.phone_start), { store.find(v.id)?.let { startVm(it) } }, w, enabled = v.why == null, big = true)
      }
      if (v.run != HomeRun.Off) RoundButton(
        Ic.Power,
        stringResource(when {
          v.run == HomeRun.Stopping -> R.string.phone_force
          v.run == HomeRun.On -> R.string.phone_power
          v.trying -> R.string.phone_stop_try
          else -> R.string.phone_stop_boot
        }),
        { store.find(v.id)?.let { openPower(it) } }, size = 52.dp,
      )
    }
    if (v.why != null) NoteText(said(v.why), center = true)
  }
}

/** 正在使用位置 / 相机 / 传感器：几样写成一条，时间是最久的那样。没在用不占地方。tight = 地方窄，时间写在第二行 */
@Composable
private fun HomeInUse(v: HomeVm, tight: Boolean) {
  if (v.run != HomeRun.On) return
  val r = Readings.now
  if (!VmGfx.canDevices()) return NoteText(stringResource(R.string.phone_use_unknown), center = true)
  if (!r.any) return
  val now = rememberNow()
  val (icon, at) = when {
    r.loc != LocRead.None -> Ic.Pin to "ask/location"
    r.camera -> Ic.Camera to "ask/camera"
    else -> Ic.Sensors to "ask/sensors"
  }
  InUseBar(icon, usingText(r), spanText(now - r.since()), { AppState.jump(Route.Privacy(v.id), at) }, tight = tight)
}

/** 处理器（最近几分钟的图）和内存；每 5 秒一次，引擎本来就在量 */
@Composable
private fun HomeStats(v: HomeVm) {
  if (v.run != HomeRun.On) return
  val c = store.find(v.id) ?: return
  val p = LocalPal.current
  val all = remember(c.id, c.memMb) { store.memGiven(c) }
  val series = rememberSeries(5000L, 40) { engine.cpuPct.let { if (it >= 0) it.toFloat() else null } }
  LiveTick {
    val cpu = engine.cpuPct
    val rss = engine.rssMb
    if (cpu < 0 && rss <= 0) return@LiveTick
    val one = @Composable { m: Modifier ->
      if (cpu >= 0) StatCard(stringResource(R.string.phone_cpu), cpu.toString(), "%", m, stringResource(R.string.phone_cpu_desc, cpu), chart = {
        Sparkline(series, p.accent, Brush.verticalGradient(listOf(p.accent.copy(alpha = 0.28f), p.accent.copy(alpha = 0.04f))), 30.dp, yMax = maxOf(20f, series.max() * 1.2f))
      })
    }
    val two = @Composable { m: Modifier ->
      if (rss > 0) {
        val used = gb(rss)
        val of = gb(all)
        StatCard(stringResource(R.string.phone_mem), used, "/ $of GB", m, stringResource(R.string.phone_mem_desc, used, of), bar = (rss.toFloat() / all).coerceIn(0f, 1f))
      }
    }
    if (bigText()) {  // 两块分开算高：只放得下一块时另一块整块在下面
      one(Modifier.fillMaxWidth())
      two(Modifier.fillMaxWidth())
    } else Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
      one(Modifier.weight(1f))
      two(Modifier.weight(1f))
    }
  }
}

/** 3.1、5：一位小数，整的不写小数 */
private fun gb(mb: Long): String = String.format(Locale.ROOT, "%.1f", mb / 1024f).removeSuffix(".0")

/** 右上角「更多」：这台的几个去处 */
internal fun openMore(id: String) {
  val c = store.find(id) ?: return
  AppState.sheet = SheetSpec(c.name) { close ->
    val rows = listOf(
      Triple(R.string.phone_details, Tile(Ic.Phone, TileColor.Purple), Route.Detail(id)), Triple(R.string.phone_privacy, Tile(Ic.ShieldCheck, TileColor.Blue), Route.Privacy(id)),
      Triple(R.string.phone_settings, Tile(Ic.Gear, TileColor.Grey), Route.VmSettings(id)), Triple(R.string.phone_snaps, Tile(Ic.History, TileColor.Indigo), Route.Snapshots(id)),
      Triple(R.string.phone_files_clip, Tile(Ic.Folder, TileColor.Teal), Route.Transfer(id)), Triple(R.string.phone_trouble, Tile(Ic.Pulse, TileColor.Pink), Route.Trouble(id)),
    )
    for ((t, k, to) in rows) GlassRow(stringResource(t), tile = k, onClick = {
      close()
      AppState.go(to)
    })
    GlassRow(stringResource(R.string.phone_rename), tile = Tile(Ic.Pen, TileColor.Green), onClick = {
      close()
      store.find(id)?.let { renameVm(it) }
    })
  }
}

/** 一台都没有（全删了、第一台还没建好） */
@Composable
private fun HomeEmpty() {
  EmptyState(Ic.Phone, stringResource(R.string.phone_empty)) {
    Column(Modifier.widthIn(max = 320.dp).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
      MainButton(stringResource(R.string.phone_new), { newVm() }, Modifier.fillMaxWidth())
      TextButton(stringResource(R.string.phone_guide), { AppState.go(Route.Welcome) })
    }
  }
}

// ---------------- 提示：正在做的活、下载、没建完的、内存 ----------------

@Composable
private fun HomeNotices() {
  AppState.tick
  val e = engine
  val vms = store.list()
  val f = HomeFacts.now
  val gap = Modifier
  Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
    JobCard(gap)  // 复制、备份这类活在做：从通知点回来能看到进度、能取消
    GsiNowCard(gap) { AppState.go(Route.DownloadSystem) }  // 正在下的 / 刚下好的 GSI
    vms.forEach { MemHintCard(it, gap) }
    // 系统镜像在下载 / 暂停：进度、暂停 / 继续；点卡片去下载页。没做完的创建：下好了就给「继续创建」
    val creating = Setup.pending && (Setup.vmId != "" || e.job == null)  // 正在建 / 复制时不用提醒
    if (creating && f.createReady && e.job == null) HomeResume()
    if (e.downloading || e.dlDone > 0 || (creating && !f.createReady)) HomeDownload(creating, f.imageReady)
    else if (!f.imageReady && f.needImage) {
      GlassCard {
        CardHead(stringResource(R.string.phone_need_image), stringResource(R.string.phone_need_image_sub, VmStore.sizeText(AndroidImage.ZIP_SIZE)), Tile(Ic.Download, TileColor.Blue)) {
          SmallButton(stringResource(R.string.phone_download), { e.install() }, main = true)
        }
      }
    }
  }
}

/** 新建走到一半离开了（或者 App 被关过）：系统已经下好，点了接着建那一台 */
@Composable
private fun HomeResume() {
  val name = Setup.pendingName
  GlassCard(gap = 12.dp) {
    Column {
      Txt(stringResource(R.string.phone_ready, name), Ty.Row)
      Txt(stringResource(R.string.phone_ready_sub), Ty.Sub, LocalPal.current.grey)
    }
    Two(bigText(), { m ->
      SmallButton(stringResource(R.string.phone_drop), {
        AppState.confirm(Words.get(R.string.phone_drop_ask, name), Words.get(R.string.phone_drop_sub), Words.get(R.string.phone_drop)) { Setup.clearPending() }
      }, m)
    }, { m -> SmallButton(stringResource(R.string.phone_continue), { Setup.resume() }, m, main = true) })
  }
}

/** 系统镜像在下 / 暂停着（和系统页里是同一张卡）；点卡片去看步骤 */
@Composable
internal fun HomeDownload(creating: Boolean, ready: Boolean) {
  AppState.tick
  ImageNowCard(
    ready, Modifier, always = true, note = if (creating) stringResource(R.string.phone_then_create, Setup.pendingName) else null,
    onClick = {
      if (creating) Setup.resume() else {
        Setup.beginDownloadOnly()
        AppState.go(Route.Preparing)
      }
    },
  )
}
