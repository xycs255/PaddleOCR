package com.xycs.vmbench

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

// 详情 · 开机失败（样稿 S05）：结果卡 + 诊断（停在第几步）+ 可能的原因（只列能从真实数据判断的）+ 建议 + 失败记录。
// 样稿里没有后端的东西不做：「换成兼容图形」。「不加载模块再开一次」就是 KernelSU 安全模式（safeBootVm）。

private class FailedCause(val icon: ImageVector, val title: String, val body: String)

@Composable
fun DetailFailed(c: VmConfig) {
  // 失败记录在后台读（有缓存；失败日志是开机失败后才落盘的，所以隔几秒再看一次）
  // 先用缓存里的（只多一次 stat，进这页前判断阶段时已经读过），免得第一帧没有诊断条再跳出来
  val seed = remember(c.id) { failedHistory(c) }
  val hist by produceState<List<FailInfo>?>(seed, c.id) {
    while (true) {
      value = withContext(Dispatchers.IO) { failedHistory(c) }
      delay(3000)
    }
  }
  AppPage(header = { DetailHeader(c) }) {
    item("result") { FailedResultCard(c, hist) }
    item("tabs") { VmTabs(c, VmTab.Overview) }
    item("mem-hint") { MemHintCard(c, Modifier.padding(top = 12.dp)) }
    item("cause") { FailedCauses(c) }
    item("recovery") { RecoveryCallout(c) }
    item("advice-h") { DetailLabel("建议你这样做") }
    item("advice") { FailedAdvice(c) }
    val h = hist
    if (!h.isNullOrEmpty()) {
      val first = engine.recovery(c)?.log
      item("hist-h") { DetailLabel("失败记录", "共 ${h.size} 次") }
      item("hist") {
        ListGroup(radius = Dim.R24) {
          h.forEachIndexed { i, f ->
            val sp = sizeParts(f.bytes)
            ListRow(
              title = fmtDateTime(f.atMs), sub = (if (f.file.name == first) "第一次没开成的，发日志时带上它 · " else "") + if (f.stage >= STEP_SHORT.size - 1) "开完机之后意外停止"
                else "停在第 ${f.stage + 1} 步 · ${STEP_SHORT[f.stage.coerceIn(0, STEP_SHORT.size - 1)]}",
              value = sp.first + " " + sp.second, chevron = true, divider = i < h.size - 1, minHeight = 58.dp,
              onClick = { AppState.go(Route.LogFile(c.id, f.file.path)) },
            )
          }
        }
      }
    }
  }
}

/** 这次停在第几步（0 起）：引擎当前台是这台就取引擎的，否则取最新一份失败记录里的；都没有 = null */
private fun failedStage(c: VmConfig, hist: List<FailInfo>?): Int? {
  val e = engine
  if (e.current?.id == c.id && e.level == VmEngine.ERR) return e.stage.coerceIn(0, VmEngine.STAGES.size - 1)
  return hist?.firstOrNull()?.stage?.coerceIn(0, VmEngine.STAGES.size - 1)
}

/** 开完机以后才停的叫「意外停止」，没开完的叫「开机失败」 */
internal fun failWord(stage: Int?): String = if (stage != null && stage >= VmEngine.DONE) "意外停止" else "开机失败"

/** 结果卡：失败的缩略图 + 状态 + 系统 / 硬件 + 运行方式 + 最后一次尝试；下面是诊断框 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FailedResultCard(c: VmConfig, hist: List<FailInfo>?) {
  AppState.tick
  val p = LocalPal.current
  AppCard(radius = Dim.R32, padding = PaddingValues(20.dp), elevated = true) {
    Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
      PhoneThumb(c, 88.dp, VmPhase.Failed, allowLive = false, desc = "${c.name}${failWord(failedStage(c, hist))}，没有画面", onClick = null)
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        StatusPill(PillKind2.Failed, failWord(failedStage(c, hist)))
        Column {
          T(store.systemName(c), 15, p.text, FontWeight.SemiBold, lineHeight = 21)
          T(store.summary(c), 13, p.text2, lineHeight = 20)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
          DetailModeChip()
        }
        Column(Modifier.padding(top = 4.dp)) {
          T("最后一次尝试", 12, p.text3)
          T(relTime(c.lastRun), 18, p.text, FontWeight.Medium, mono = c.lastRun > 0, maxLines = 1)
        }
      }
    }
    Spacer(Modifier.height(16.dp))
    FailedDiag(c, hist)
  }
}

/** 诊断框：停在第几步 + 引擎自己报的原因 + 10 段条（走完的绿、停下的红、没到的灰） */
@Composable
private fun FailedDiag(c: VmConfig, hist: List<FailInfo>?) {
  AppState.tick
  val p = LocalPal.current
  val e = engine
  val stage = failedStage(c, hist)
  val n = VmEngine.STAGES.size
  val last = n - 1
  val title = when {
    stage == null -> "开机没有开完"
    stage >= last -> "开完机之后又停了"
    else -> "停在第 ${stage + 1} 步 · ${STEP_SHORT[stage]}"
  }
  // 换过 App 以后引擎不记得了，看这台自己存的那份
  val known = remember(c.id, c.lastRun) { e.recovery(c)?.takeIf { it.state != BootDoctor.Memory.WORKS && it.state != BootDoctor.Memory.TRYING && it.time >= c.lastRun } }
  // 引擎报的原因（去掉「开机失败：」前缀）；换过 App 之后没有，就只说有日志
  // 引擎的「停在「zygote（Java 层）」」和上面的标题重复、步骤名也不一样，这种就换成一句话
  val body = if (e.current?.id == c.id && e.level == VmEngine.ERR) {
    val s = failReason(e.status)
    if (s.startsWith("停在")) "没有开完，已停止。" else s
  } else if (known != null) known.text
  else if (stage != null && stage >= last) "上次开完机以后自己停了，那一次的日志已经存下来了。"
  else "上次开机没有开完就停了，那一次的日志已经存下来了。"
  Column(
    Modifier.fillMaxWidth().clip(RoundedCornerShape(Dim.R22)).background(p.card2).padding(16.dp),
    verticalArrangement = Arrangement.spacedBy(14.dp),
  ) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
      Box(Modifier.size(36.dp).clip(CircleShape).background(p.dangerBg), contentAlignment = Alignment.Center) {
        AppIcon(Ic.Stop, null, p.danger, 18.dp)
      }
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        T(title, 16, p.text, FontWeight.SemiBold, lineHeight = 22)
        T(body, 13, p.text2, lineHeight = 20)
      }
    }
    if (stage != null) {
      val done = stage.coerceAtMost(last)
      Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        SegmentBar(
          total = n, done = done, failedAt = done, doneColor = p.success, blinkCurrent = false,
          modifier = Modifier.semantics { contentDescription = "前 $done 步完成，第 ${done + 1} 步失败，后 ${last - done} 步没有进行" },
        )
        Row {
          T(STEP_SHORT[0], 11, p.text2, modifier = Modifier.weight(1f))
          T(STEP_SHORT[last], 11, p.text2)
        }
      }
    }
  }
}

/** 可能的原因：只列能从真实数据判断出来的几条；一条都没有就整块不出现 */
@Composable
private fun FailedCauses(c: VmConfig) {
  AppState.tick
  val e = engine
  val list = ArrayList<FailedCause>(3)
  val mem = remember(c.id, c.memMb) { store.memMb(c) }
  if (c.isGsi() && store.needsStock(c.system) && mem < 4096) {
    list.add(FailedCause(Ic.MemoryBars, "内存不够", "只给了 ${VmStore.memText(mem)}，导入的系统一般比原版吃内存，建议至少 4 GB。"))
  }
  val avail = rememberAvailRamMb().value ?: 0L
  if (avail in 1L until mem) {
    list.add(FailedCause(Ic.Warn, "手机现在可用内存不足", "这台设了 ${VmStore.memText(mem)}，手机现在只剩约 ${VmStore.memText(avail / 512 * 512)} 可用，先关掉别的 App 再试。"))
  }
  if (e.runMode() == 1 && phantomLimitOff() == false) {
    list.add(FailedCause(Ic.Chip, "快速模式要先停用子进程限制", "系统的「开发者选项」里还没停用，进程一多就会被系统杀掉。"))
  }
  // 同址保护刚为这台关了加速：说清楚，再开一次时才不奇怪
  e.guardNote()?.let { if (it.vm == c.id && it.time >= c.lastRun) list.add(0, FailedCause(Ic.Bolt, "开机方式有变化", it.text)) }
  // 这次是 GPU 直通没成：最要紧的一条，放最前面
  e.gpuFailure(c)?.let { if (c.gpuPass() && it.time >= c.lastRun) list.add(0, FailedCause(Ic.Chip, "GPU 直通没成，再开会用兼容图形", it.text)) }
  if (list.isEmpty()) return
  Column {
    DetailLabel("可能的原因")
    ListGroup(radius = Dim.R24) {
      list.forEachIndexed { i, cs ->
        ListRow(
          title = cs.title, sub = cs.body, divider = i < list.size - 1, dividerInset = 62.dp,
          leading = { IconTile(cs.icon, if (i == 0) Tone.Warn else Tone.Neutral, 32.dp, 11.dp) },
        )
      }
    }
  }
}

/** 建议：再开一次（主按钮）+ 用 KernelSU 安全模式开一次 + 看日志 / 分享日志 */
@Composable
private fun FailedAdvice(c: VmConfig) {
  AppState.tick
  val p = LocalPal.current
  val why = engine.cannotStart(c)
  val busy = logBusy
  Column {
  Column(Modifier.padding(horizontal = Dim.Gutter), verticalArrangement = Arrangement.spacedBy(10.dp)) {
    PillButton(startLabel(c, "再开一次"), { startVm(c) }, Modifier.fillMaxWidth(), icon = Ic.Refresh, enabled = canPressStart(c))
    if (why != null && otherRunning(c) == null) T(why, 12, p.warn, align = TextAlign.Center, lineHeight = 18, modifier = Modifier.fillMaxWidth())
    if (c.hasRoot()) {
      PillButton("用 KernelSU 安全模式开一次", { safeBootVm(c) }, Modifier.fillMaxWidth(), PillKind.Secondary, Ic.Shield, enabled = why == null)
      T(
        "停用所有模块，看是不是模块装坏了。模块以后也停着，要到管理器里重新打开；root 照常可用",
        12, p.text3, align = TextAlign.Center, lineHeight = 18, modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
      )
    }
  }
  Spacer(Modifier.height(10.dp))
  ListGroup(radius = Dim.R24) {
    ListRow(
      title = "看日志", sub = "看这一次开机走到哪一步、哪里出了错", chevron = true, minHeight = 60.dp, dividerInset = 54.dp,
      leading = { AppIcon(Ic.Terminal, null, p.accentText, 22.dp) },
      onClick = { AppState.go(Route.Log(c.id)) },
    )
    ListRow(
      title = "分享日志", sub = "把日志发给 ROM 作者或开发者", chevron = true, minHeight = 60.dp, divider = false, enabled = !busy,
      leading = { AppIcon(Ic.Share, null, p.accentText, 22.dp) },
      onClick = { shareDigest(c) },
    )
  }
  }
}
