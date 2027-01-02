package com.xycs.vmbench

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.withContext

// 虚拟机设置（样稿 GVmSet）里的几块：内存、处理器、显卡、刷新率的分段，分辨率、显示大小的选择面板。

/** 卡片里的一项：名字（后面可以跟「重启后生效」的小标签）、右边的灰字，下面放 [Seg] 和说明 */
@Composable
internal fun SetBlock(title: String, right: String?, modifier: Modifier = Modifier, tag: String? = null, content: @Composable ColumnScope.() -> Unit) {
  val p = LocalPal.current
  val big = bigText()
  Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Row(Modifier.fillMaxWidth().heightIn(min = 24.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
      // 字很大时右边的字挪到下一行
      FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
        Txt(title, Ty.Row, modifier = Modifier.semantics { heading() })
        if (tag != null) SoftTag(tag)
      }
      if (right != null && !big) Txt(right, Ty.Sub, p.grey, Modifier.widthIn(max = 190.dp), align = TextAlign.End)
    }
    if (right != null && big) Txt(right, Ty.Sub, p.grey)
    content()
  }
}

@Composable
private fun Under(text: String, ink: Boolean = false) = Txt(text, Ty.Small, if (ink) LocalPal.current.ink else LocalPal.current.grey)

// ---------------- 内存、处理器 ----------------

/** total、avail（有虚拟机开着时是 0，不拿来比）、auto = 「自动」现在给多少 */
private class MemFacts(val total: Long, val avail: Long, val auto: Long, val system: String, val maker: Boolean)

private var lastMem: MemFacts? = null  // 再进来时先用上次问到的，不闪

/** 常用的几档（自动、2 GB、手机放得下的两档大的），别的数选「自定义」拖滑块 */
@Composable
internal fun MemBlock(memMb: Int, system: String, modifier: Modifier, tag: String?, onMem: (Int) -> Unit) {
  val idle by remember { derivedStateOf { AppState.tick; !engine.running() && !engine.busy } }
  val h = rememberOff(lastMem?.takeIf { it.system == system }, idle, system) {
    MemFacts(store.totalRamMb(), if (idle) store.availRamMb() else 0L, store.autoMb(system), system, store.isMaker(system)).also { lastMem = it }
  }
  val name = stringResource(R.string.system_mem)
  SetBlock(name, h?.takeIf { it.total > 0 }?.let { stringResource(R.string.system_phone_has, VmStore.memText(it.total / 512 * 512)) }, modifier, tag) {
    if (h == null) return@SetBlock
    val l = memPicks(h.total, 0, h.auto.toInt())
    var fine by rememberSaveable { mutableStateOf(memMb !in l) }
    val own = fine || memMb !in l
    Seg(l.map { if (it == 0) stringResource(R.string.system_auto) else VmStore.memText(it.toLong()) } + stringResource(R.string.system_own), if (own) l.size else l.indexOf(memMb), {
      fine = it == l.size
      if (!fine) onMem(l[it])
    }, label = name)
    val mem = if (memMb > 0) memMb.toLong() else h.auto
    if (own) {
      val max = maxOf(3072L, (h.total - 3072) / 512 * 512).toInt()
      Txt(VmStore.memText(mem), Ty.Row)
      MemorySlider(mem.toInt().coerceIn(VmStore.MIN_MEM_MB, max), VmStore.MIN_MEM_MB, max, 512, true, onMem)
    }
    val warn = MemGive.warn(mem, h.total, h.avail, memMb == 0)
    val most = (h.total * 0.45).toLong() / 512 * 512
    if (warn != null && "多半放不下" in warn && most >= VmStore.MIN_MEM_MB) Under(stringResource(R.string.base_dot, stringResource(R.string.system_mem_high), stringResource(R.string.system_mem_most, VmStore.memText(most))), true)
    else if (warn != null) Under(stringResource(if ("多半放不下" in warn) R.string.system_mem_high else if ("45%" in warn) R.string.system_mem_tight else R.string.system_mem_avail), true)
    else if (h.maker && mem < VmStore.MAKER_MEM_MB) Under(stringResource(R.string.system_mem_maker, VmStore.memText(VmStore.MAKER_MEM_MB.toLong())), true)
  }
}

@Composable
internal fun CpuBlock(cpus: Int, modifier: Modifier, tag: String?, onCpus: (Int) -> Unit) {
  // 准确的核数要读一个系统文件，放后台；读出来前先用进程看到的
  val seen = remember { Runtime.getRuntime().availableProcessors().let { minOf(it, VmStore.KERNEL_MAX_CPUS) to it } }
  val (max, cores) = rememberOff(seen) { VmStore.maxCpus() to VmStore.hostCores() }
  val l = cpuPicks(max, cpus)
  val name = stringResource(R.string.system_cpu)
  SetBlock(name, stringResource(R.string.system_phone_has, plural(R.plurals.system_n_cores, cores)), modifier, tag) {
    Seg(l.map { plural(R.plurals.system_n_cores, it) }, l.indexOf(cpus), { onCpus(l[it]) }, label = name)
  }
}

// ---------------- 显卡 ----------------

/** 兼容图形 / GPU 直通：选的是这一台自己的，下次开机生效。走不了直通的原因在 [GpuNotes] */
@Composable
internal fun GpuBlock(c: VmConfig, modifier: Modifier, tag: String?) {
  val on = c.after().gpuPass()
  // 打开前要拿来提醒的：最近一次测试
  val last by produceState<GpuCheck.Report?>(null, c.id, engine.gpuCheckBusy, engine.gpuCheckSeq) { value = withContext(UiIo.dispatcher) { VmEngine.gpuCheckReport(c) } }
  val name = stringResource(R.string.system_gpu)
  SetBlock(name, stringResource(R.string.system_gpu_only), modifier, tag) {
    Seg(listOf(stringResource(R.string.system_gpu_std), stringResource(R.string.system_gpu_pass)), if (on) 1 else 0, {
      if (it == 1) { if (!on) gpuPassOn(c, last) } else {
        engine.setGpuMode(c, GpuPass.STD)
        AppState.refresh()
      }
    }, label = name)
  }
}

/** 直通用哪个驱动：Turnip / 本机自带的（没在这种芯片上用过的写「试验」，用不了时引擎自己换回 Turnip，原因在 [GpuNotes]）。下次开机生效 */
@Composable
internal fun DriverBlock(c: VmConfig, tag: String?) {
  val name = stringResource(R.string.system_gpu_driver)
  SetBlock(name, null, Modifier, tag) {
    Seg(listOf(GpuAdreno.TURNIP_NAME, stringResource(if (GpuAdreno.proven()) R.string.system_gpu_own_good else R.string.system_gpu_own)), if (c.after().gpuAdreno()) 1 else 0, {
      engine.setGpuMode(c, if (it == 1) GpuPass.ADRENO else GpuPass.TURNIP)
      AppState.refresh()
    }, label = name)
    Under(stringResource(R.string.system_gpu_own_sub))
  }
}

/** 一张提醒：图标、一句、副标题，后面可以跟一个按钮 */
@Composable
internal fun NoteCard(title: String, sub: String? = null, action: Pair<String, () -> Unit>? = null) {
  if (action == null) return WarnCard(title, sub)
  GlassCard(gap = 10.dp) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
      AppIcon(Ic.Warn, null, LocalPal.current.ink, 22.dp)
      Column(Modifier.weight(1f)) {
        Txt(title, Ty.Row)
        if (sub != null) Txt(sub, Ty.Sub, LocalPal.current.grey)
      }
      if (!bigText()) SmallButton(action.first, action.second)
    }
    if (bigText()) SmallButton(action.first, action.second, Modifier.fillMaxWidth())
  }
}

/** 选了直通：上次没成、现在走不了、要重开 App，和要知道的风险 */
@Composable
internal fun GpuNotes(c: VmConfig) {
  val e = engine
  val on = c.after().gpuPass()
  val running = e.isRunning(c)
  val fail = e.gpuFailure(c)
  val why = rememberOff<String?>(null, c.id, on, AppState.tick) { e.gpuBlockedWhy(c.after()) }
  val own = c.after().gpuAdreno()
  // 手机上的驱动用不了（不支持、上次没成）：直通还在，只是换成 Turnip
  val ownWhy = rememberOff<String?>(null, c.id, own, AppState.tick) { if (own) e.gpuAdrenoWhy(c.after()) else null }
  if (!on) return
  val std = stringResource(R.string.system_gpu_now_std)
  Column(verticalArrangement = Arrangement.spacedBy(Dim.Gap)) {
    if (fail != null) NoteCard(stringResource(R.string.system_gpu_failed), stringResource(R.string.base_dot, std, relTime(fail.time)), stringResource(R.string.system_retry) to {
      e.gpuTryAgain(c)
      AppState.refresh()
      AppState.host.toast(Words.get(R.string.base_after_restart))
    })
    else if (why == GpuPass.NO_COHOST) NoteCard(stringResource(R.string.system_gpu_fast), std, if (cohostPinned()) null else stringResource(R.string.system_turn_on) to { setRunModeUi(1) })
    else if (why != null) NoteCard(stringResource(if (why == GpuPass.OLD_SYSTEM) R.string.system_gpu_old else R.string.system_gpu_no_driver), std)
    else if (running && !e.gpuPassNow(c) && e.needsRelaunch(c))
      // 刚改的：底下滑出来的那条就有「重启」
      NoteCard(stringResource(R.string.system_gpu_reopen), std, if (e.shuttingDown || c.next.has(VmPending.GPU)) null else stringResource(R.string.base_restart) to { restartVm(c) })
    if (own && fail == null && why == null && ownWhy != null) {
      val bad = e.gpuAdrenoFailure(c)
      val now = stringResource(R.string.system_gpu_now_turnip)
      if (bad == null) NoteCard(stringResource(R.string.system_gpu_own_cannot), now)
      else NoteCard(stringResource(R.string.system_gpu_own_failed), stringResource(R.string.base_dot, now, relTime(bad.time)), stringResource(R.string.system_retry) to {
        e.gpuTryAgain(c)
        AppState.refresh()
        AppState.host.toast(Words.get(R.string.base_after_restart))
      })
    }
    if (e.gpuFence(c) != null) NoteCard(stringResource(R.string.system_gpu_fence))
    if (!running) GpuSoftCallout(c)
    NoteCard(stringResource(R.string.system_gpu_risk), stringResource(R.string.system_gpu_risk_sub))
  }
}

/** 直通的两个细项（「高级」里，开了直通才有） */
@Composable
internal fun GpuMore(c: VmConfig) {
  val n = c.after()
  val (vk, tile) = n.gpuSkiaVk to !n.gpuTileOff
  val debug = engine.gpuDebug()
  val over = GpuPass.saysTiling(debug)
  val tag = rememberWaitTag(c)
  GlassGroup {
    SwitchRow(stringResource(R.string.system_gpu_vk), vk, { setNext(c, VmPending.SKIA, it) }, tag = tag(VmPending.SKIA))
    SwitchRow(stringResource(R.string.system_gpu_tile), tile, { setNext(c, VmPending.TILE, !it) }, sub = stringResource(if (over) R.string.system_gpu_tile_over else R.string.system_gpu_tile_sub), enabled = !over, tag = tag(VmPending.TILE))
  }
}

// ---------------- 刷新率、分辨率、显示大小 ----------------

/** 自动 + 手机支持的。系统换不了的（安卓 12L 及以下、渲染器太旧）只剩 60 Hz，不能点 */
@Composable
internal fun HzBlock(v: RefreshRate.View, modifier: Modifier, onHz: (Int) -> Unit) {
  val only = v.how == RefreshRate.GUEST || v.how == RefreshRate.OLD
  val l = if (only) listOf(60) else (listOf(0) + v.choices.toList() + v.setting).distinct()
  val name = stringResource(R.string.system_hz)
  val right = when {
    v.how == RefreshRate.OLD -> stringResource(R.string.system_hz_old)
    v.how == RefreshRate.GUEST -> stringResource(if (v.needFast) R.string.system_hz_safe else R.string.system_hz_guest)
    v.how == RefreshRate.FIXED -> stringResource(R.string.system_hz_fixed)
    v.choices.size < 2 -> stringResource(R.string.system_hz_phone)
    v.guest == 0 -> null
    v.how == RefreshRate.REBOOT -> stringResource(R.string.base_after_restart)
    else -> stringResource(R.string.system_at_once)
  }
  SetBlock(name, right, modifier) {
    Seg(l.map { if (it == 0) stringResource(R.string.system_auto) else "$it" }, if (only) 0 else l.indexOf(v.setting), { onHz(l[it]) }, enabled = !only && v.how != RefreshRate.FIXED, label = name)
    val now = if (v.guest > 0) stringResource(R.string.system_hz_now, v.guest) else null
    val more = when {
      only -> null
      v.setting != 0 && v.setting !in v.choices -> stringResource(R.string.system_hz_cannot, v.setting)
      v.problem != null -> stringResource(R.string.system_hz_failed)
      v.capped() -> stringResource(R.string.system_hz_cap, v.want)
      else -> null
    }
    if (now != null || more != null) Under(listOfNotNull(now, more).joinToString(" · "), v.problem != null)
  }
}

internal val QUALITY = listOf(R.string.system_q_smooth, R.string.system_q_balanced, R.string.system_q_sharp, R.string.system_q_native)
private val FIXED = listOf(R.string.system_res_720, R.string.system_res_1080, R.string.system_res_long)

/** 「跟随本机 · 清晰」「1080p」 */
internal fun resName(res: Int): String =
  if (VmStore.isFollow(res)) Words.get(R.string.base_dot, Words.get(R.string.system_res_follow), Words.get(QUALITY[VmStore.followQuality(res)])) else Words.get(FIXED[res.coerceIn(0, FIXED.lastIndex)])

private fun sizeText(res: Int): String = VmStore.sizeOf(res).let { "${it[0]} × ${it[1]}" }

internal fun chooseRes(c: VmConfig) {
  val now = c.after().res
  AppState.sheet = SheetSpec(Words.get(R.string.system_res)) { close ->
    val pick: (Int) -> Unit = { to ->
      pickRes(now, to, { setNext(c, VmPending.RES, it) }, { setNext(c, VmPending.DPI, it) })
      close()
    }
    GroupLabel(stringResource(R.string.system_res_follow))
    for (q in 0 until GuestGeometry.Q_COUNT) VmStore.followRes(q).let { r -> PickRow(stringResource(QUALITY[q]), r == now, { pick(r) }, sub = sizeText(r)) }
    GroupLabel(stringResource(R.string.system_res_fixed))
    for (r in VmStore.RES.indices) PickRow(stringResource(FIXED[r]), r == now, { pick(r) }, sub = sizeText(r))
  }
}

internal fun dpiName(dpi: Int): String = if (dpi == 0) Words.get(R.string.system_auto) else dpi.toString()

internal fun chooseDpi(c: VmConfig) {
  val n = c.after()
  val l = (VmStore.DPIS.toList() + n.dpi).distinct()  // 从别的手机带来的备份里可能是别的数
  pickOne(R.string.system_dpi, l.map { if (it == 0) Words.get(R.string.system_auto) + " (${VmStore.autoDpiForRes(n.res)})" else "$it" }, l.indexOf(n.dpi)) { setNext(c, VmPending.DPI, l[it]) }
}

/** 从一列里选一个，选中就关 */
internal fun pickOne(title: Int, names: List<String>, now: Int, message: String? = null, onPick: (Int) -> Unit) {
  AppState.dialog = DialogSpec(Words.get(title), message, Words.get(R.string.base_cancel), cancel = null, items = names, selected = now, onPick = onPick)
}
