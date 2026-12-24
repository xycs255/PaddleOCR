package com.xycs.vmbench

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// 新建虚拟手机（样稿 S08）：名字、系统、引擎、Root、硬件摘要合在一页，底部固定「创建并开机」；
// 「调整」硬件进子页（NewVmHardwareScreen：硬件卡 + 上网）。创建走 Setup.begin(false)，状态机在 CreatingScreen。

/** 「4 核 · 3 GB · 720p」；memMb = 0 是自动档（按手机内存算） */
internal fun newVmHwLine(cpus: Int, memMb: Int, res: Int): String {
  val mem = if (memMb > 0) memMb.toLong() else VmStore.autoMemMb(store.totalRamMb())
  return "$cpus 核 · ${VmStore.memText(mem)} · ${VmStore.resText(res)}"
}

@Composable
fun NewVmScreen() {
  AppPage(
    header = { BackHeader("新建虚拟手机") },
    bottomBar = { CreateBar() },
    imeSafe = true,
  ) {
    item("name") { NameSection() }
    item("system") { SystemSection() }
    item("engine") { EngineSection() }
    item("rest") {
      // 复制会把系统、硬件、Root 一起带过来，不用再选
      if (AppState.draft.cloneFrom != null) {
        Column(Modifier.padding(top = 24.dp)) {
          Callout("复制会把系统、硬件、Root 设置一起带上，不用再选", Tone.Accent, Ic.Info, CalloutStyle.Pill)
        }
      } else {
        RootSection()
        HardwareSection()
      }
    }
  }
}

@Composable
fun NewVmHardwareScreen() {
  AppPage(
    header = { BackHeader("硬件") },
    bottomBar = { CreateBar() },
  ) {
    item("hw") {
      val d = AppState.draft
      Column(Modifier.padding(top = 8.dp)) {
        HardwareCard(d.cpus, d.memMb, d.res, d.dpi, true, { d.cpus = it }, { d.memMb = it }, { if (VmStore.isFollow(d.res) != VmStore.isFollow(it)) d.dpi = 0; d.res = it }, { d.dpi = it })
      }
    }
    item("net-label") { SectionLabel("网络", null) }
    item("net") {
      val d = AppState.draft
      ListGroup {
        ToggleRow("上网", "虚拟机通过手机上网（用户态 NAT）", d.net, { d.net = it }, leading = Ic.Globe, divider = false)
      }
    }
  }
}

// ---------------- 名字 ----------------

@Composable
private fun NameSection() {
  val d = AppState.draft
  Column {
    SectionLabel("名字")
    AppTextField(
      value = d.name, onChange = { d.name = it.take(24) }, hint = "虚拟手机", counter = "${d.name.length}/24",
      modifier = Modifier.padding(horizontal = Dim.Gutter).semantics { contentDescription = "名字" },  // 读屏要听到这是「名字」框；上限沿用旧页面的 24
    )
  }
}

// ---------------- 系统 ----------------

@Composable
private fun SystemSection() {
  Column(Modifier.padding(top = 6.dp)) {
    SectionLabel("系统", trailing = { LinkButton("系统库", { AppState.go(Route.Library) }, size = 12) })
    LiveTick {
      val d = AppState.draft
      val gsis = store.gsis()
      Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // 原版
        ChoiceCard(
          "Android 14 原版",
          "Google 官方镜像 · " + if (store.image.ready()) "已下载" else "要下载 ${AndroidImage.ZIP_SIZE / 1000000} MB",
          d.system == VmConfig.STOCK && d.cloneFrom == null,
          { d.system = VmConfig.STOCK; d.cloneFrom = null },
          icon = Ic.Layers, iconTone = if (d.system == VmConfig.STOCK && d.cloneFrom == null) Tone.Accent else Tone.Neutral,
          badge = "推荐", badgeTone = Tone.Accent,  // 样稿里「推荐」是强调色（系统库里才是绿色）
        )
        // 导入过的系统
        for (g in gsis) {
          val n = store.usersOf(g)
          val on = d.system == VmConfig.gsi(g.id()) && d.cloneFrom == null
          ChoiceCard(
            g.title(),
            "导入的" + (if (n > 0) " · $n 台在用" else " · ${g.info().ifBlank { "还没有人用" }}"),
            on, { d.cloneFrom = null; d.system = VmConfig.gsi(g.id()) },
            icon = Ic.Layers, iconTone = if (on) Tone.Accent else Tone.Neutral,
          )
        }
        // 复制已有的一台（开着的不能复制：灰着，写明原因）
        for (v in store.list()) CloneChoice(v)
        DownloadSystemCard()
        ImportGsiCard(gsis.isEmpty())
        ImportBackupCard()
      }
    }
  }
}

/** 「复制『主力机』」：系统、设置、装好的 App 和数据都一样（流程同旧页面：Draft.cloneFrom + 名字加「副本」） */
@Composable
private fun CloneChoice(v: VmConfig) {
  val d = AppState.draft
  val busy = engine.isRunning(v)
  // 约占多大：只算 /data 和 init_boot（快照、日志不复制）
  val size by produceState<Long?>(null, v.id) { value = withContext(Dispatchers.IO) { SnapshotStore.need(v.dir) } }
  val on = d.cloneFrom == v.id
  ChoiceCard(
    "复制「${v.name}」",
    if (busy) "开着，复制前先关机" else "装好的 App 一起带上" + (size?.let { " · 约 ${VmStore.sizeText(it)}" } ?: ""),
    on,
    {
      d.cloneFrom = v.id
      d.name = store.freeName(v.name + " 副本")
    },
    enabled = !busy, icon = Ic.Copy, iconTone = if (on) Tone.Accent else Tone.Neutral, subTone = if (busy) Tone.Warn else null,
  )
}

/** 虚线的「导入 GSI」：选文件导入，导入好了就选上它（交接见 importGsi / GsiImportFlow） */
@Composable
private fun ImportGsiCard(first: Boolean) {
  val p = LocalPal.current
  val d = AppState.draft
  val importing = engine.importingSys
  DashedCard(
    onClick = {
      importGsi {
        d.cloneFrom = null
        d.system = VmConfig.gsi(it)
      }
    },
    enabled = !importing, modifier = Modifier.heightIn(min = 64.dp),
  ) {
    Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) { AppIcon(Ic.Plus, null, p.accentText, 22.dp) }
    Spacer(Modifier.width(14.dp))
    Column(Modifier.weight(1f)) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        T(if (first) "导入 GSI" else "再导入一个 GSI", 15, p.accentText, FontWeight.SemiBold, modifier = Modifier.weight(1f, fill = false))
        Spacer(Modifier.width(6.dp))
        Badge("Beta")
      }
      T(
        if (importing) engine.sysWhat + (if (engine.sysAll > 0) " ${engine.sysDone * 100 / engine.sysAll}%" else "")
        else "从文件选 system.img（.zip / .xz / .gz 也行），vendor 和内核用原版的",
        12, p.text2, lineHeight = 17,
      )
    }
    Spacer(Modifier.width(8.dp))
    AppIcon(Ic.Chevron, null, p.text3, 18.dp)
  }
}

/** 「从备份文件导入」：不用填这一页，直接建出一台新的 */
@Composable
private fun ImportBackupCard() {
  val p = LocalPal.current
  DashedCard(onClick = { AppState.go(Route.ImportBackup) }, modifier = Modifier.heightIn(min = 64.dp)) {
    Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) { AppIcon(Ic.Document, null, p.accentText, 22.dp) }
    Spacer(Modifier.width(14.dp))
    Column(Modifier.weight(1f)) {
      T("从备份文件导入", 15, p.accentText, FontWeight.SemiBold)
      T("用「导出备份」存下来的 .vmbak.zip 再建一台", 12, p.text2, lineHeight = 17)
    }
    Spacer(Modifier.width(8.dp))
    AppIcon(Ic.Chevron, null, p.text3, 18.dp)
  }
}

// ---------------- 引擎（全局运行方式） ----------------

@Composable
private fun EngineSection() {
  val p = LocalPal.current
  Column {
    SectionLabel("引擎", hint = "每次开机前都能换")
    LiveTick {
      val fast = engine.runMode() == 1
      Row(Modifier.padding(horizontal = Dim.Gutter).fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        EngineChoice(
          Modifier.weight(1f).fillMaxHeight(), fast, { setRunModeUi(1) }, Ic.Bolt, p.accentText, "快速模式", "Beta",
          "系统调用快很多；但虚拟机里的 App 理论上能改内核内存",
        )
        EngineChoice(
          Modifier.weight(1f).fillMaxHeight(), !fast, { setRunModeUi(0) }, Ic.Shield, p.success, "安全模式", null,
          "功能完全一样，慢一些；内核单独跑在另一个进程",
        )
      }
      T("改的是全局运行方式，所有虚拟手机共用", 12, p.text3, modifier = Modifier.padding(start = Dim.TextGutter, end = Dim.TextGutter, top = 8.dp))
      Spacer(Modifier.height(10.dp))
      PhantomLimitCallout()
    }
  }
}

@Composable
private fun EngineChoice(
  modifier: Modifier, selected: Boolean, onClick: () -> Unit, icon: ImageVector, tint: Color, title: String, badge: String?, sub: String,
) {
  val p = LocalPal.current
  val shape = RoundedCornerShape(Dim.R22)
  Column(
    modifier.clip(shape).background(p.card).border(2.dp, if (selected) p.accent else p.card, shape)
      .selectable(selected, remember { MutableInteractionSource() }, null, true, Role.RadioButton, onClick)
      .padding(16.dp),
    verticalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      AppIcon(icon, null, tint, 16.dp)
      Spacer(Modifier.width(6.dp))
      T(title, 15, p.text, FontWeight.SemiBold, maxLines = 1, modifier = Modifier.weight(1f, fill = false))
      if (badge != null) {
        Spacer(Modifier.width(6.dp))
        Badge(badge)
      }
    }
    T(sub, 12, p.text2, lineHeight = 18)
  }
}

// ---------------- Root ----------------

private val ROOT_KEYS = listOf(VmConfig.ROOT_OFFICIAL, VmConfig.ROOT_NOVA, VmConfig.ROOT_NONE)
private val ROOT_TITLES = listOf("KernelSU", "SukiSU-Nova", "不装")
private val ROOT_HELP = listOf(
  "官方 KernelSU，开机就加载；管理器 App（me.weishu.kernelsu）用「装 APK」装",
  "SukiSU 的分支，带 KPM；配 SukiSU 管理器",
  "不装 Root：用原版 init_boot，之后也能在 Root 页装",
)

@Composable
private fun RootSection() {
  val p = LocalPal.current
  val d = AppState.draft
  // 这个 APK 里带没带这家的补丁（读一次 assets 目录）
  val can = remember { ROOT_KEYS.map { it == VmConfig.ROOT_NONE || BootLoader.canPatch(store.ctx, it) } }
  val sel = ROOT_KEYS.indexOf(d.root).coerceAtLeast(0)
  val noBadge: @Composable () -> Unit = { Badge("没带", Tone.Neutral, height = 18.dp) }
  Column(Modifier.padding(top = 6.dp)) {
    SectionLabel("Root")
    Box(Modifier.padding(horizontal = Dim.Gutter)) {
      SegTabs(
        ROOT_TITLES, sel,
        { i ->
          if (can[i]) d.root = ROOT_KEYS[i]
          else AppState.host.toast("这个 APK 里没带 ${ROOT_TITLES[i]}")
        },
        badges = can.indices.filter { !can[it] }.associateWith { noBadge },
      )
    }
    T(
      if (can[sel]) ROOT_HELP[sel] else "这个 APK 里没带 ${ROOT_TITLES[sel]}，创建时会改成不装 Root",
      12, if (can[sel]) p.text3 else p.warn, lineHeight = 18,
      modifier = Modifier.padding(start = Dim.TextGutter, end = Dim.TextGutter, top = 10.dp),
    )
  }
}

// ---------------- 硬件摘要 ----------------

@Composable
private fun HardwareSection() {
  val p = LocalPal.current
  val d = AppState.draft
  Column(Modifier.padding(top = 6.dp)) {
    SectionLabel("硬件")
    AppCard(radius = Dim.R22, padding = PaddingValues(start = 16.dp, top = 14.dp, end = 8.dp, bottom = 14.dp)) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        IconTile(Ic.Chip, Tone.Neutral, 40.dp, 13.dp)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
          T(newVmHwLine(d.cpus, d.memMb, d.res), 16, p.text, FontWeight.SemiBold, lineHeight = 22)
          T(if (d.memMb == 0) "内存按这台手机自动选，之后随时能改" else "之后随时能改", 12, p.text2, lineHeight = 17)
        }
        Row(
          Modifier.heightIn(min = Dim.Touch).tap({ AppState.go(Route.NewHardware) }, true, Role.Button).padding(start = 12.dp, end = 8.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          T("调整", 14, p.accentText, FontWeight.SemiBold)
          AppIcon(Ic.Chevron, null, p.accentText, 16.dp)
        }
      }
    }
  }
}

// ---------------- 底栏：创建并开机 ----------------

/** 固定在底部：一句真实的提示（手机还剩多少 / 为什么还不能建）+「创建并开机」。两个新建页共用 */
@Composable
private fun CreateBar() {
  val p = LocalPal.current
  val line = p.divider
  Column(
    Modifier.fillMaxWidth()
      .drawBehind { drawLine(line, Offset(0f, 0.5f), Offset(size.width, 0.5f), 1.dp.toPx()) }
      .padding(start = Dim.Gutter, end = Dim.Gutter, top = 12.dp, bottom = 12.dp),
    verticalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    LiveTick {
      val d = AppState.draft
      val src = d.cloneFrom?.let { store.find(it) }
      val busySrc = src != null && engine.isRunning(src)
      val gsiOk = d.cloneFrom != null || !d.system.startsWith("gsi") || store.gsis().any { VmConfig.gsi(it.id()) == d.system }
      // 选好的复制来源在别处被删了：别悄悄建成一台原版
      val srcGone = d.cloneFrom != null && src == null
      val enabled = !busySrc && !srcGone && gsiOk && engine.job == null && !engine.importingSys
      val warn: String? = when {
        srcGone -> "要复制的那台已经删了，换一个"
        busySrc -> "「${src!!.name}」开着，复制前先关机"
        !gsiOk -> "选的那个导入的系统已经删了，换一个"
        engine.running() -> "「${engine.current?.name}」开着：建好后要先关掉它才能开新的"
        else -> null
      }
      if (warn != null) T(warn, 12, p.warn, align = TextAlign.Center, lineHeight = 17, modifier = Modifier.fillMaxWidth())
      else Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
        T("手机还剩 ", 12, p.text3)
        T(VmStore.sizeText(store.freeBytes()), 12, p.text3, mono = true)
      }
      PillButton(
        if (src != null) "复制并开机" else "创建并开机",
        {
          if (d.name.isBlank()) d.name = store.freeName("虚拟手机")
          Setup.beginNew()
        },
        Modifier.fillMaxWidth(), icon = Ic.Play, enabled = enabled,
      )
    }
  }
}
