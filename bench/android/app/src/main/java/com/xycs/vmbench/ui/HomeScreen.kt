package com.xycs.vmbench

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext

// 首页（v147 样稿 FHome、FHomeQuiet、FHomeIdle、FHomeSwitch）：一句话说清它在读什么，手机图和三项权限，进入 / 开机，下面是别的几台。
// 流畅：页面自己不读 AppState.tick。homeModel() 在 derivedStateOf 里只读内存里的东西，算出来一样就不重画；
// 要读文件、问系统的（系统名、上次有没有开成、为什么开不了）由 HomeFacts 在后台算好。手机图是静态的小图（PhoneStill），不是真画面。

/** 一台的「事实」：得读文件才知道的 */
data class VmFact(val system: String, val api: Int, val why: String?, val failed: Boolean, val failWord: String, val maker: Boolean = false)

/** 首页要读文件的东西：后台算，算好了换掉。第一次还没算好时 vms 是空的 */
data class HomeFacts(val vms: Map<String, VmFact> = emptyMap(), val imageReady: Boolean = true, val needImage: Boolean = false, val createReady: Boolean = false) {
  companion object {
    var now by mutableStateOf(HomeFacts())
      private set

    /** 后台线程调；打开 App 时先算一次，首页一出来就有 */
    fun load(list: List<VmConfig>): HomeFacts = HomeFacts(
      list.associate { it.id to VmFact(store.systemName(it), store.gsiOf(it)?.api() ?: 0, engine.cannotStart(it), lastBootFailed(it), lastFailWord(it), store.isMaker(it)) },
      store.image.ready(), list.any { store.needsStock(it.system) }, Setup.pending && Setup.ready(),
    )

    fun set(f: HomeFacts) {
      now = f
    }
  }
}

data class HomePerm(val label: String, val value: String, val inUse: Boolean)

data class HomeMain(
  val id: String, val name: String, val run: SayRun, val failed: Boolean, val failWord: String, val step: Int, val system: String, val why: String?,
  val loc: HomePerm, val cam: HomePerm, val sen: HomePerm, val locked: Boolean, val still: String, val ratio: Float,
  val trying: Boolean = false,
)

data class HomeOther(
  val id: String, val name: String, val sub: String, val failed: Boolean, val action: String?, val desc: String?, val enabled: Boolean,
)

data class HomeModel(val say: Say?, val main: HomeMain?, val others: List<HomeOther>)

/** 「Android 17 原版」在首页写成「Android 17」 */
private fun shortSystem(s: String) = s.removeSuffix(" 原版")

/** 只读内存里的东西（引擎的字段、列表），可以在 derivedStateOf 里调 */
internal fun homeModel(vms: List<VmConfig>, facts: HomeFacts, r: Reading): HomeModel {
  val e = engine
  val run = e.active()?.let { a -> vms.firstOrNull { it.id == a.id } }
  val c = run ?: vms.maxByOrNull { it.lastRun } ?: return HomeModel(null, null, emptyList())
  val on = e.isRunning(c)
  val trying = e.trialOn(c)  // 中间会自己重启，先不让进画面
  val state = when {
    run == null -> SayRun.Off
    trying -> SayRun.Booting
    on && e.shuttingDown -> SayRun.Stopping
    on && e.booted() -> SayRun.On
    else -> SayRun.Booting
  }
  val f = facts.vms[c.id]
  val api = f?.api ?: 0
  val locOk = DevHub.canLocate(api)
  val maker = f?.maker == true  // 厂商系统先不给相机和传感器（隐私权限页里写着为什么）
  val camOk = CamHub.works(api) && !maker
  val openLoc = locOk && (c.location == DevHub.REAL || c.location == DevHub.FUZZY)
  val sen = c.sensors == DevHub.REAL && !maker
  val now = if (on) r else Reading()
  val main = HomeMain(
    c.id, c.name, state, run == null && f?.failed == true, f?.failWord ?: "", if (on) bootStep6(e.stage) else 0, shortSystem(f?.system ?: ""),
    if (run == null && f?.failed != true) f?.why else null,  // 上次没开成的先去看原因，那一页会说开不了的理由
    HomePerm(
      if (now.loc == LocRead.None && on && e.dev.locationNow() == "指定位置") "定位 · 在用选的地方" else "定位",
      if (!locOk) "关闭" else when (c.location) {
        DevHub.REAL -> "真实"
        DevHub.FUZZY -> "大概"
        DevHub.FIXED -> "指定位置"
        else -> "关闭"
      },
      now.loc != LocRead.None,
    ),
    HomePerm(
      if (!now.camera && on && e.cam.now() == "图片代替相机") "相机 · 在用图片" else "相机",
      if (!camOk) "关闭" else if (c.camera == CamHub.REAL) "真实" else if (c.camera == CamHub.PICTURE) "图片代替" else "关闭", now.camera,
    ),
    HomePerm("传感器", if (sen) "真实" else "关闭", now.sensors),
    c.noCapture, stillKey(c), e.screenSize(c).let { it[1].toFloat() / it[0] }, trying,
  )
  val others = vms.filter { it.id != c.id }.sortedByDescending { it.lastRun }.map { o ->
    val of = facts.vms[o.id]
    val waiting = waitingToStart(o)
    val failed = run == null && of?.failed == true
    val why = if (run == null) of?.why else null
    val s = when {
      waiting -> "等${sayName(c.name)}关好就开"
      failed -> of!!.failWord
      why != null && why != main.why -> why  // 一样的原因上面已经写了
      o.lastRun <= 0 -> "还没开过机"
      else -> "已关机"
    }
    HomeOther(
      o.id, o.name, listOf(shortSystem(of?.system ?: ""), s).filter { it.isNotEmpty() }.joinToString(" · "), failed,
      if (waiting) null else if (run != null) "换到这台" else if (failed) "看原因" else "开机",
      if (run != null) "关掉${c.name}，换到${o.name}" else if (failed) null else "开${o.name}", failed || why == null,
    )
  }
  return HomeModel(homeSay(vms.size, c.name, state, now, openLoc, !on || VmGfx.canDevices()), main, others)
}

@Composable
fun HomeScreen() {
  val m by remember {
    derivedStateOf {
      AppState.tick
      homeModel(store.list(), HomeFacts.now, Readings.now)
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
  val still = rememberReduceMotion()
  AppPage(header = { HomeBar { newVm() } }, reserveNav = true) {
    val say = m.say
    val main = m.main
    if (say != null) item("say") { HomeSentence(say) }
    if (main != null) item("main") { HomeMainBlock(main) }
    if (main == null) item("empty") { HomeEmpty() }
    item("notices") { HomeNotices() }
    for (o in m.others) item("vm-" + o.id) {
      VmCard(
        o.name, o.sub, if (o.failed) PhoneFace.Failed else PhoneFace.Off, { AppState.go(Route.Detail(o.id)) }, o.action,
        { store.find(o.id)?.let { if (o.action == "看原因") AppState.go(Route.Detail(it.id)) else startVm(it) } },
        o.desc, o.enabled, if (o.failed) LocalPal.current.red else null, modifier = Modifier.animateItem(fadeInSpec = Motion.spec(Motion.LIST, still), placementSpec = Motion.spec(Motion.LIST, still), fadeOutSpec = Motion.spec(Motion.LIST, still))
          .padding(horizontal = Dim.Edge).padding(top = 12.dp), id = o.id,
      )
    }
  }
}

/** 那句话：两行 32/44，在读的东西放进琥珀字块。变了读屏会播报 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun HomeSentence(s: Say, modifier: Modifier = Modifier) {
  val p = LocalPal.current
  Column(
    modifier.padding(horizontal = Dim.Edge).padding(top = 4.dp).fillMaxWidth().clearAndSetSemantics {
      contentDescription = s.spoken
      liveRegion = LiveRegionMode.Polite
    },
  ) {
    Txt(s.first, Ty.Say)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
      for (x in s.second) {
        if (!x.amber) Txt(x.text, Ty.Say)
        else Box(Modifier.heightIn(min = 44.dp), contentAlignment = Alignment.Center) {
          Box(Modifier.clip(RoundedCornerShape(Dim.RAmber)).background(p.amber).padding(horizontal = 8.dp)) {
            Txt(x.text, Ts(32, 42, Ty.Say.weight), p.onAmber)
          }
        }
      }
    }
  }
}

/** 手机图 + 状态、名字、三项权限 + 主按钮 */
@Composable
private fun HomeMainBlock(m: HomeMain) {
  val detail = { AppState.go(Route.Detail(m.id)) }
  val fs = LocalDensity.current.fontScale
  Column(Modifier.padding(horizontal = Dim.Edge).padding(top = 20.dp, bottom = 8.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(20.dp)) {
    if (bigText()) {
      // 字很大：主按钮挪到权限上面，不用往下翻就按得到
      Row(horizontalArrangement = Arrangement.spacedBy(22.dp), verticalAlignment = Alignment.CenterVertically) {
        HomePicture(m, 96.dp)
        Column(Modifier.weight(1f)) { HomeTitle(m, detail) }
      }
      HomeActions(m, detail)
      HomePerms(m)
      return@Column
    }
    BoxWithConstraints {
      // 右边留够「传感器 · 使用中」；窄屏、大字时手机图跟着缩
      val pw = (maxWidth - 22.dp - 48.dp - 92.dp * fs).coerceIn(96.dp, 188.dp)
      Row(horizontalArrangement = Arrangement.spacedBy(22.dp)) {
        HomePicture(m, pw)
        Column(Modifier.weight(1f).heightIn(min = pw * 446 / 216).padding(top = 6.dp, bottom = 4.dp), verticalArrangement = Arrangement.SpaceBetween) {
          HomeTitle(m, detail)
          HomePerms(m, Modifier.padding(top = 14.dp))
        }
      }
    }
    HomeActions(m, detail)
  }
}

/** 三项权限，点了去改那一项 */
@Composable
private fun HomePerms(m: HomeMain, modifier: Modifier = Modifier) = Column(modifier, verticalArrangement = Arrangement.spacedBy(14.dp)) {
  val to = { at: String -> AppState.jump(Route.Privacy(m.id), "ask/$at") }
  PermItem(Ic.Location, m.loc.label, m.loc.value, m.loc.inUse) { to("location") }
  PermItem(Ic.Camera, m.cam.label, m.cam.value, m.cam.inUse) { to("camera") }
  PermItem(Ic.Sensors, m.sen.label, m.sen.value, m.sen.inUse) { to("sensors") }
  LinkButton("改权限", { AppState.go(Route.Privacy(m.id)) }, arrow = true, pad = 0.dp)
}

@Composable
private fun HomeTitle(m: HomeMain, onOpen: () -> Unit) {
  val p = LocalPal.current
  Column(Modifier.fillMaxWidth().tap(onOpen, label = "管理${m.name}", area = true), verticalArrangement = Arrangement.spacedBy(2.dp)) {
    when {
      m.failed -> StatusPill(PillKind2.Failed, m.failWord)
      m.run == SayRun.On -> StatusPill(PillKind2.Running, "运行中")
      m.run == SayRun.Booting -> StatusPill(PillKind2.Booting, if (m.trying) "正在自己试" else "开机中")
      m.run == SayRun.Stopping -> StatusPill(PillKind2.ShuttingDown, "正在关机")
      else -> StatusPill(PillKind2.Stopped, "已关机")
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
      Txt(m.name, Ty.HomeName, modifier = Modifier.weight(1f, fill = false).sharedName(m.id, m.name, Ty.HomeName).semantics { heading() }, maxLines = 2)
      Spacer(Modifier.width(4.dp))
      AppIcon(Ic.Chevron, null, p.grey, 20.dp)
    }
    if (m.system.isNotEmpty()) Txt(m.system, Ty.Value, p.grey)
  }
}

@Composable
private fun HomePicture(m: HomeMain, width: androidx.compose.ui.unit.Dp) {
  val on = m.run == SayRun.On || m.run == SayRun.Stopping
  val still = rememberStill(m.still, m.run == SayRun.On, m.ratio, width)
  val face = when {
    m.failed -> PhoneFace.Failed
    m.run == SayRun.Booting -> PhoneFace.Booting
    on && m.locked -> PhoneFace.Locked
    m.run == SayRun.On || on && still != null -> PhoneFace.On  // 正在关机：留着最后那一张，没有就当关着
    else -> PhoneFace.Off
  }
  PhonePicture(
    face, width,
    Modifier.sharedPhone(m.id, width, face, still, m.step).tap({ AppState.go(if (m.run == SayRun.On) Route.Screen(m.id) else Route.Detail(m.id)) }, ring = width / 6)
      .semantics { contentDescription = if (m.run == SayRun.On) "进入${m.name}" else if (m.run == SayRun.Booting) "看${m.name}的开机进度" else "管理${m.name}" },
    still, m.step,
  )
}

/** 主按钮：进入手机 / 看进度 / 看原因 / 开机；开着、正在开机时右边是关机 */
@Composable
private fun HomeActions(m: HomeMain, onDetail: () -> Unit) {
  val p = LocalPal.current
  val stop = { store.find(m.id)?.let { openPower(it) } ?: Unit }
  Column {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
      val w = Modifier.weight(1f)
      when {
        m.run == SayRun.On -> PillButton("进入手机", { AppState.go(Route.Screen(m.id)) }, w)
        m.run == SayRun.Booting -> PillButton("看进度", onDetail, w)
        m.run == SayRun.Stopping -> PillButton("正在关机", {}, w, busy = "正在关机…")
        m.failed -> PillButton("看原因", onDetail, w)
        else -> PillButton("开机", { store.find(m.id)?.let { startVm(it) } }, w, enabled = m.why == null)
      }
      if (m.run != SayRun.Off) CircleIconButton(Ic.Power, when (m.run) {
        SayRun.Stopping -> "强制停止"
        SayRun.Booting -> if (m.trying) "停下" else "停止开机"
        else -> "重启或关机"
      }, stop, 56.dp, p.tonal, p.red)
    }
    if (m.why != null) Txt(m.why, Ty.Small, p.grey, Modifier.padding(top = 8.dp))
  }
}

/** 一台都没有（全删了、第一台还没建好） */
@Composable
private fun HomeEmpty() {
  Column(Modifier.padding(horizontal = Dim.Edge).padding(top = 4.dp)) {
    Txt("还没有虚拟手机，\n建一台就能开始", Ty.Say, modifier = Modifier.semantics { heading() })
    PillButton("新建虚拟手机", { newVm() }, Modifier.fillMaxWidth().padding(top = 24.dp))
    LinkButton("它能做什么、要准备什么", { AppState.go(Route.Welcome) }, modifier = Modifier.padding(top = 8.dp), arrow = true, pad = 0.dp)
  }
}

// ---------------- 提示：正在做的活、下载、没建完的、内存 ----------------

@Composable
private fun HomeNotices() {
  AppState.tick
  val e = engine
  val vms = store.list()
  val f = HomeFacts.now
  val gap = Modifier.padding(top = 12.dp)
  Column {
    JobCard(gap)  // 复制、备份这类活在做：从通知点回来能看到进度、能取消
    GsiNowCard(gap) { AppState.go(Route.DownloadSystem) }  // 正在下的 / 刚下好的 GSI
    vms.forEach { MemHintCard(it, gap) }
    // 系统镜像在下载 / 暂停：进度、暂停 / 继续；点卡片去下载页。没做完的创建：下好了就给「继续创建」
    val creating = Setup.pending && (Setup.vmId != "" || e.job == null)  // 正在建 / 复制时不用提醒
    if (creating && f.createReady && e.job == null) HomeResume()
    if (e.downloading || e.dlDone > 0 || (creating && !f.createReady)) HomeDownload(creating, f.imageReady)
    else if (!f.imageReady && f.needImage) {
      Callout(
        "还没下载系统镜像（Android 14，${VmStore.sizeText(AndroidImage.ZIP_SIZE)}），下载完才能开机", Tone.Neutral, Ic.Download, CalloutStyle.Box,
        action = "下载" to { e.install() }, modifier = gap,
      )
    }
  }
}

/** 新建走到一半离开了（或者 App 被关过）：系统已经下好，点了接着建那一台 */
@Composable
private fun HomeResume() {
  val p = LocalPal.current
  AppCard(Modifier.padding(top = 12.dp)) {
    Txt("系统下好了，继续创建「${Setup.pendingName}」", Ty.Note)
    Txt("上次离开时还没建。点继续就建好并开机", Ty.Small, p.grey, Modifier.padding(top = 2.dp))
    Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
      PillButton("继续创建", { Setup.resume() }, Modifier.weight(1f), kind = PillKind.Secondary)
      LinkButton("不建了", {
        AppState.confirm("不建「${Setup.pendingName}」了？", "下好的系统镜像留着，以后随时能新建。", "不建了") { Setup.clearPending() }
      })
    }
  }
}

/** 系统镜像在下 / 暂停着（和系统页里是同一张卡）；点卡片去看步骤 */
@Composable
private fun HomeDownload(creating: Boolean, ready: Boolean) {
  AppState.tick
  ImageNowCard(
    ready, Modifier.padding(top = 12.dp), always = true, note = if (creating) "下好后点「继续创建」就建「${Setup.pendingName}」" else null,
    onClick = {
      if (creating) Setup.resume() else {
        Setup.beginDownloadOnly()
        AppState.go(Route.Preparing)
      }
    },
  )
}
