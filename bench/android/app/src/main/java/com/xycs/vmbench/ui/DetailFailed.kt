package com.xycs.vmbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

// 没开起来（v147 样稿 FFailed）：为什么、停在第几步、再开一次（真会换方式时说清楚换什么）、停用模块再开、恢复快照、日志；
// 下面是能从真实数据判断的原因和以前的失败记录。开完机以后才停的（意外停止）也是这一页。

private data class FailedCause(val icon: ImageVector, val title: String, val body: String)

/** 要读文件、问系统才知道的，后台一次读好 */
/** tried = 这次没成是自己试的最后结果；不是是 null */
private data class FailFacts(
  val hist: List<FailInfo>, val stage: Int?, val reason: String?, val tried: VmEngine.TrialView?, val way: String?, val change: Boolean, val first: String?,
  val causes: List<FailedCause>, val snaps: Int,
)

/** 状态字：开完机以后才停的叫「意外停止」，没开完的叫「没开起来」 */
internal fun failWord(stage: Int?): String = if (stage != null && stage >= VmEngine.DONE) "意外停止" else "没开起来"

/** 大字的第二行：把引擎说的原因缩成几个字；认不出来的不猜 */
internal fun failSay(reason: String?): String = when {
  reason == null -> "还不知道为什么"
  "次数用完了" in reason -> "次数用完了，没试全"
  "处没试" in reason -> "还有能改的没试"
  "能自己改的都试过了" in reason -> "App 能改的都试过了"
  "没收到系统日志" in reason -> "没收到系统日志"
  "没有看到 App 能自己改的" in reason -> "App 自己改不了"
  "被手机系统关掉" in reason -> "被你的手机关掉了"
  "反复退出" in reason -> "系统服务反复退出"
  "反复崩溃" in reason -> "系统服务反复崩溃"
  "数据分区读写有问题" in reason -> "这台的数据读不了"
  "系统要求进恢复模式" in reason -> "系统想清空数据"
  "内核停了" in reason -> "虚拟机的内核停了"
  "系统自检没通过" in reason -> "系统自检没通过"
  "没启动成功" in reason -> "系统服务没启动"
  "没能运行起来" in reason -> "虚拟机没能运行"
  "要求重启或关机" in reason -> "里面的程序让它停的"
  "开了很久没到桌面" in reason -> "很久没到桌面"
  "崩溃过" in reason -> "停之前崩溃过"
  else -> "还不知道为什么"
}

private fun loadFail(c: VmConfig): FailFacts {
  val e = engine
  val hist = failedHistory(c)
  val stage = lastFailStage(c)
  val m = e.recovery(c)
  // 引擎报的原因；App 重开过以后引擎不记得了，看这台自己存的那份
  val reason = if (e.current?.id == c.id && e.level == VmEngine.ERR) failReason(e.status).takeIf { !it.startsWith("停在") }
  else m?.takeIf { it.state != BootDoctor.Memory.WORKS && it.state != BootDoctor.Memory.TRYING && it.time >= c.lastRun }?.text
  val way = e.recoveryWay(c)
  val gpu = e.gpuFailure(c)?.takeIf { c.gpuPass() && it.time >= c.lastRun }
  val causes = ArrayList<FailedCause>()
  val mem = store.memGiven(c)  // 失败那次给的：「自动」现在会给多少可能已经变了
  // 这次是 GPU 直通没成：最要紧的一条，放最前面
  if (gpu != null) causes += FailedCause(Ic.Chip, "GPU 直通没成，再开会用兼容图形", gpu.text)
  if (c.selinux == SelinuxMode.STRICT) e.selinuxRecord(c)?.let { if (it.time >= c.lastRun) causes += FailedCause(Ic.ShieldCheck, "SELinux 严格没开成，再开会用宽容", it.why) }
  e.guardNote()?.let { if (it.vm == c.id && it.time >= c.lastRun) causes += FailedCause(Ic.Bolt, "开机方式有变化", it.text) }
  if (c.isGsi() && store.needsStock(c.system) && mem < 4096)
    causes += FailedCause(Ic.MemoryBars, "内存不够", "只给了 ${VmStore.memText(mem)}，导入的系统一般比原版吃内存，建议至少 4 GB。")
  val avail = store.availRamMb()
  if (avail in 1L until mem)
    causes += FailedCause(Ic.MemoryBars, "手机现在可用的内存不够", "这台设了 ${VmStore.memText(mem)}，手机现在只剩约 ${VmStore.memText(avail / 512 * 512)}，先关掉别的 App 再试。")
  if (e.runMode() == 1 && phantomLimitOff() == false)
    causes += FailedCause(Ic.ShieldCheck, "还没停用子进程限制", "快速模式要先在手机的「开发者选项」里停用它，不然进程一多就会被关掉。")
  return FailFacts(
    // 只有下次真的和刚才那次不一样才说「换个方式」：上次停掉后定了换一样，或者直通刚刚没成
    hist, stage, reason, e.trialView(c)?.takeIf { it.state == com.xycs.vmbench.rom.RomAdapt.Run.FAILED && it.result == reason }, way, way != null && (m?.state == BootDoctor.Memory.NEXT || gpu != null), m?.log, causes, SnapshotStore.list(c).size,
  )
}

@Composable
fun DetailFailed(c: VmConfig, fact: State<VmFact>) {
  // 失败日志是没开成以后才落盘的，存好了引擎会再说一声（tick）
  val f = rememberOff<FailFacts?>(null, c.id, AppState.tick, snapRev) { loadFail(c) }
  AppPage(header = { DetailHeader(c) }) {
    item("head") { FailedTop(c, f, fact) }
    if (f != null) {
      item("why") { FailedWhy(f) }
      item("start") { FailedStart(c, f, fact) }
      if (f.tried != null) item("tried") { TrialReport(f.tried) }
      item("rows") { FailedRows(c, f, fact) }
      if (f.causes.isNotEmpty()) item("cause") {
        SectionTitle("可能的原因")
        ListGroup {
          f.causes.forEachIndexed { i, x -> ListRow(x.title, x.body, icon = x.icon, divider = i < f.causes.lastIndex) }
        }
      }
      if (f.hist.isNotEmpty()) item("hist") { FailedHistory(c, f) }
    }
  }
}

@Composable
private fun FailedTop(c: VmConfig, f: FailFacts?, fact: State<VmFact>) {
  AppState.tick
  val p = LocalPal.current
  val done = f?.stage != null && f.stage >= VmEngine.DONE
  val name = c.name
  val mode = runModeLabel()
  PhoneHead(112.dp, 24.dp, 150.dp, { w ->
    PhoneThumb(c, w, VmPhase.Failed, allowLive = false, desc = "$name${if (done) "意外停止了" else "没开起来"}，没有画面", onClick = null)
  }) { m ->
    Column(m, verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically)) {
      StatusPill(PillKind2.Failed, failWord(f?.stage))
      Txt(name, Ty.PhoneName, modifier = Modifier.sharedName(c.id, name, Ty.PhoneName).semantics { heading() }, maxLines = 3)
      if (fact.value.system.isNotEmpty()) Txt(fact.value.system, Ty.Value, p.grey)
      Txt((if (c.lastRun > 0) relTime(c.lastRun) + " 开的，" else "") + mode, Ty.Value, p.grey)
    }
  }
}

@Composable
private fun FailedWhy(f: FailFacts) {
  val p = LocalPal.current
  val done = f.stage != null && f.stage >= VmEngine.DONE
  Column(Modifier.padding(horizontal = Dim.Edge).padding(top = 20.dp)) {
    Txt((if (done) "开着开着停了，\n" else "开到一半停了，\n") + failSay(f.reason), Ty.Say, modifier = Modifier.semantics { heading() })
    if (f.stage != null) {
      val step = bootStep6(f.stage)
      if (!done) SegmentBar(6, step, step, failedAt = step, modifier = Modifier.padding(top = 12.dp), desc = "停在第 ${step + 1} 步，共 6 步")
      Txt(if (done) "开好以后才停的，那一次的日志存下来了" else "停在第 ${step + 1} 步，共 6 步：${BOOT_STEPS[step]}", Ty.Body, modifier = Modifier.padding(top = 10.dp))
    }
    if (f.reason != null && f.tried == null) Txt(f.reason, Ty.Body, p.grey)
    if (f.change) Txt(if (f.way == "安全模式") "这次用安全模式再开，会慢一些，你的设置不会变。" else "这次换个方式再开：${f.way}。你的设置不会变。", Ty.Body, p.grey)
    else if (f.way != null) Txt("再开还是先${if (f.way.startsWith("不")) "" else "用"}${f.way}，你的设置没改。", Ty.Body, p.grey)
  }
}

/** 主按钮；会换方式时给一条「按原来的方式再试」的路 */
@Composable
private fun FailedStart(c: VmConfig, f: FailFacts, fact: State<VmFact>) {
  AppState.tick
  val p = LocalPal.current
  val other = otherRunning(c)
  val why = if (other == null) fact.value.why else null
  val wide = Modifier.fillMaxWidth()
  Column {
    JobCard(Modifier.padding(top = 12.dp))
    Column(Modifier.padding(horizontal = Dim.Edge).padding(top = 16.dp)) {
      when {
        other != null || waitingToStart(c) -> SwitchHereButton(c.name, other?.name.orEmpty(), waitingToStart(c), wide) { startVm(c) }
        else -> PillButton(if (f.change) "换个方式再开" else "再开一次", { startVm(c) }, wide, enabled = why == null)
      }
      if (why != null) Txt(why, Ty.Small, p.grey, Modifier.padding(top = 8.dp))
      if (f.tried?.mine == true) Txt(TRY_ONCE, Ty.Small, p.grey, Modifier.padding(top = 8.dp))
      if (other != null) Txt("同时只能开一台，「${other.name}」现在开着", Ty.Small, p.grey, Modifier.padding(top = 8.dp))
      if (f.way != null) recoveryRetry(c).let { (t, go) -> LinkButton(t, go, pad = 0.dp) }
    }
    MemHintCard(c, Modifier.padding(top = 12.dp))
  }
}

@Composable
private fun FailedRows(c: VmConfig, f: FailFacts, fact: State<VmFact>) {
  AppState.tick
  val rooted = c.hasRoot()
  ListGroup(Modifier.padding(top = 12.dp)) {
    if (f.tried != null) ListRow("App 自己改的地方", value = if (f.tried.rows.any { it.on || it.state == com.xycs.vmbench.rom.RomAdapt.State.HINT }) adaptValue(f.tried) else "看试的经过", icon = Ic.Flask, chevron = true, onClick = { AppState.go(Route.Adapt(c.id)) })
    if (rooted) ListRow(
      "停用模块再开", "模块以后也停着，要用再逐个打开", icon = Ic.Puzzle, chevron = true, minHeight = 76.dp, enabled = fact.value.why == null,
      onClick = { safeBootVm(c) },
    )
    if (f.snaps > 0) ListRow("恢复快照", value = "${f.snaps} 份", icon = Ic.History, chevron = true, onClick = { AppState.go(Route.Snapshots(c.id)) })
    ListRow("看日志", value = "哪一步出了错", icon = Ic.Terminal, chevron = true, onClick = { AppState.go(Route.Log(c.id)) })
    ListRow("分享日志", value = if (logBusy) "正在整理…" else "发给系统作者或开发者", icon = Ic.Share, chevron = !logBusy, enabled = !logBusy, onClick = { shareDigest(c) })
    ListRow("设置", value = "硬件、Root、系统", icon = Ic.Gear, chevron = true, divider = false, onClick = { AppState.go(Route.VmSettings(c.id)) })
  }
}

@Composable
private fun FailedHistory(c: VmConfig, f: FailFacts) {
  SectionTitle("以前没开成的", hint = "${f.hist.size} 次")
  ListGroup {
    f.hist.forEachIndexed { i, x ->
      ListRow(
        fmtDateTime(x.atMs),
        (if (x.file.name == f.first) "第一次没开成的，发日志时带上它。" else "") +
          if (x.stage >= VmEngine.DONE) "开好以后意外停止" else bootStep6(x.stage).let { "停在第 ${it + 1} 步：${BOOT_STEPS[it]}" },
        value = VmStore.sizeText(x.bytes), chevron = true, divider = i < f.hist.lastIndex, onClick = { AppState.go(Route.LogFile(c.id, x.file.path)) },
      )
    }
  }
}
