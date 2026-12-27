package com.xycs.vmbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

// 开发与测试（设置里进）：最上面是改动过的，下面分五组，每组一页。页面里的行都从 DevTable.kt 那张表生成，加开关只改那里。

// ---------------- 第一页：改动过的 + 五组 ----------------

/** 「改动过的」里的一行 */
private data class Moved(val key: String, val title: String, val value: String)

@Composable
fun DeveloperScreen() {
  // 只在这几行真的变了才重画，不跟着每一次 tick
  val moved by remember { derivedStateOf { AppState.tick; devChanged().map { Moved(it.key, it.title, it.text()) } } }
  // 改回以后可以马上撤销
  var undo by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
  val u = undo
  if (u != null) LaunchedEffect(u) {
    delay(UNDO_MS)
    undo = null
  }
  fun back(list: List<DevSetting<*>>) {
    if (list.isEmpty()) return
    val keep = list.map { it.keep() }
    list.forEach { it.reset() }
    undo = (if (list.size > 1) "都改回默认了" else "「${list[0].title}」改回默认了") to { keep.forEach { it() } }
  }
  val still = rememberReduceMotion()
  AppPage(
    header = { BackHeader("开发与测试", sub = "平时不用动，按开发者说的改") },
    float = {
      SlideBar(u != null, u?.first ?: "", undo = "撤销" to {
        u?.second?.invoke()
        undo = null
      })
    },
  ) {
    // 有没有改动过的都是同一项：换成别的 key，列表会停在原来那几行上，这一句就跑到屏幕上面去了
    item("moved") {
      if (moved.isEmpty()) Callout("都是默认值，没有改动过的。", Tone.Neutral, Ic.Check, CalloutStyle.NoteCard, modifier = Modifier.padding(top = 4.dp))
      else SectionTitle("改动过的", top = 4.dp, trailing = { LinkButton("全部改回", { back(devChanged()) }, pad = 0.dp) })
    }
    for ((i, m) in moved.withIndex()) item("m-" + m.key) {
      MovedRow(m, i < moved.lastIndex, Modifier.animateItem(fadeInSpec = Motion.spec(Motion.LIST, still), placementSpec = Motion.spec(Motion.LIST, still), fadeOutSpec = Motion.spec(Motion.LIST, still))) {
        back(DEV_SETTINGS.filter { it.key == m.key })
      }
    }
    item("parts") { LiveTick { Parts() } }
  }
}

/** 撤销留多久 */
private const val UNDO_MS = 6000L

@Composable
private fun MovedRow(m: Moved, divider: Boolean, modifier: Modifier, onBack: () -> Unit) {
  // 值太长（启动参数）、字很大时，值放到名字下面
  val below = m.value.length > 12 || bigText()
  ListGroup(modifier) {
    ListRow(
      m.title, if (below) m.value else null, value = if (below) null else m.value, divider = divider,
      trailing = { PillButton("改回", onBack, kind = PillKind.Outline, desc = "把「${m.title}」改回默认") },
    )
  }
}

@Composable
private fun Parts() {
  val on = DEV_SETTINGS.count { s -> s.changed && RunMode.ACCEL.any { it.pref == s.key } }
  ListGroup(Modifier.padding(top = 16.dp)) {
    for (p in DevPart.entries) ListRow(p.title, p.about, value = if (p == DevPart.Accel && on > 0) "开了 $on 项" else null, icon = p.icon, chevron = true, onClick = { AppState.go(Route.DevGroup(p)) })
    RemoteLabEntry()
  }
}

internal val DevPart.about: String get() = when (this) {
  DevPart.Boot -> "内核版本、启动参数、安全模式、虚拟电池"
  DevPart.Accel -> "配合快速模式用，还有通用加速、新加速"
  DevPart.Memory -> "系统文件直接映射、多给内存"
  DevPart.Graphics -> "渲染方式、触摸、测流畅度"
  DevPart.Test -> "对比、网络诊断、滑动测试、内核能力"
}

private val DevPart.icon: ImageVector get() = when (this) {
  DevPart.Boot -> Ic.Terminal
  DevPart.Accel -> Ic.Bolt
  DevPart.Memory -> Ic.MemoryBars
  DevPart.Graphics -> Ic.Screen
  DevPart.Test -> Ic.Gauge
}

// ---------------- 一组一页 ----------------

@Composable
fun DevGroupScreen(part: DevPart) {
  // 启动参数是多行输入框：键盘弹出时整页上移，别把输入框和下面的小标签盖住
  AppPage(header = {
    BackHeader(part.title, sub = when (part) {
      DevPart.Boot -> "所有虚拟手机共用，下次开机生效"
      DevPart.Accel -> "要配合快速模式，下次开机生效"
      else -> null
    })
  }, imeSafe = part == DevPart.Boot) {
    when (part) {
      DevPart.Boot -> item("cur") { KernelCurrent() }
      DevPart.Accel -> item("top") { LiveTick { AccelTop() } }
      DevPart.Memory, DevPart.Graphics -> item("top") {
        Txt("标着「试验」的还没在手机上验证过，不对劲就改回来。", Ty.Body, LocalPal.current.grey, Modifier.padding(horizontal = Dim.Edge).padding(bottom = 4.dp))
      }
      DevPart.Test -> {}
    }
    for ((i, s) in DEV.filter { it.part == part }.withIndex()) item(s.key) {
      Column(Modifier.fillMaxWidth()) {
        when {
          s.key == "args" -> KernelArgs(Modifier.flash(s.at(BOOT_ARGS)))
          s.fold != null -> Folded(s)
          else -> {
            if (s.title != null) SectionTitle(s.title, top = if (i == 0) 0.dp else 20.dp) else if (i > 0) Spacer(Modifier.height(12.dp))
            DevRows(s)
          }
        }
        if (s.key == "accel") LiveTick { AccelAll() }
        if (part == DevPart.Memory && s.key == "direct") LiveTick {
          if (engine.boost.level() < MakerBoost.FLOW) FootNote("「${MakerBoost.TITLE}」选到第 ${MakerBoost.FLOW} 档以后，这里会多出两项。")
        }
      }
    }
  }
}

/** 一段里的行。都放在 LiveTick 里：开关点了、引擎状态变了，整块重画 */
@Composable
internal fun DevRows(s: DevSection) = LiveTick {
  val last = remember { store.list().maxByOrNull { it.lastRun } }
  val c = engine.current ?: last
  val rows = s.rows.filter { it.shown() && !(it is DevGo && it.gone()) }
  ListGroup {
    for ((i, e) in rows.withIndex()) key(e.key) { DevRow(e, s.name(e), c, Modifier.flash(s.at(e)), i < rows.lastIndex) }
  }
}

@Composable
private fun DevRow(e: DevEntry, title: String, c: VmConfig?, m: Modifier, divider: Boolean) {
  when (e) {
    is DevToggle -> ToggleRow(title, e.sub(), e.get(), { e.turn(it) }, e.enabled(), if (e.trial) "试验" else null, e.icon, divider, modifier = m)
    is DevPick -> ListRow(title, e.sub(), value = e.text(), chevron = true, titleBadge = if (e.trial) "试验" else null, divider = divider, modifier = m, onClick = { e.ask() })
    is DevText -> ListRow(title, e.sub, value = e.text(), chevron = true, divider = divider, modifier = m, onClick = e.ask)
    is DevGo -> {
      val no = e.needVm && c == null
      ListRow(title, if (no) "先建一台虚拟手机" else e.sub(c), value = e.value(), icon = e.icon, chevron = true, enabled = !no && e.enabled(), divider = divider, modifier = m, onClick = { e.run(c) })
    }
  }
}

/** 收着的一段：点标题展开；从搜索跳过来的自己展开 */
@Composable
private fun Folded(s: DevSection) {
  var open by rememberSaveable { mutableStateOf(false) }
  val j = AppState.jumpTo
  if (j != null) LaunchedEffect(j) { if (j.route == s.route && j.item == s.key) open = true }
  ListGroup(Modifier.padding(top = 12.dp)) {
    ListRow(
      s.title!!, "${s.rows.size} 项，${s.fold}", icon = if (s.part == DevPart.Test) Ic.Flask else null, divider = false,
      modifier = Modifier.semantics { stateDescription = if (open) "已展开" else "已收起" },
      trailing = { AppIcon(if (open) Ic.Up else Ic.Down, null, LocalPal.current.grey, 20.dp) }, onClick = { open = !open },
    )
  }
  Reveal(open) { DevRows(s) }
}

// ---------------- 加速 ----------------

/** 说明、为什么没用、上次被自动关掉的原因 */
@Composable
private fun AccelTop() {
  val e = engine
  Column {
    Txt("七项一起开只在一加 13（骁龙 8 Elite）上用过，别的手机先跑一遍「${CohostCheck.TITLE}」再开。带着加速开机出了问题，会自动全部关掉。", Ty.Body, LocalPal.current.grey, Modifier.padding(horizontal = Dim.Edge).padding(bottom = 4.dp))
    e.guardNote()?.let { n ->
      Callout("${relTime(n.time)}：${n.text}", Tone.Warn, Ic.Warn, CalloutStyle.Box, action = "知道了" to {
        e.clearGuardNote()
        AppState.refresh()
      }, modifier = Modifier.padding(top = 4.dp, bottom = 8.dp))
    }
    val typed = RunMode.policy(e.extraArgs().split(" "))
    if (RunMode.finalPolicy(if (e.runMode() == 1) RunMode.COHOST_ARGS else emptyList(), e.extraArgs().split(" ")) != "all")
      if (typed != null) Callout("启动参数里写了 cohost=$typed，这些开了也不起作用", Tone.Warn, Ic.Info, CalloutStyle.Box, modifier = Modifier.padding(top = 4.dp, bottom = 8.dp))
      else Callout("现在是安全模式，这些开了也不起作用", Tone.Warn, Ic.Info, CalloutStyle.Box, action = "去换" to { AppState.jump(Route.AppSettings, RUN_AT) }, modifier = Modifier.padding(top = 4.dp, bottom = 8.dp))
  }
}

@Composable
private fun AccelAll() {
  val all = RunMode.ACCEL.map { it.pref }
  val on = RunMode.ACCEL.count { store.prefs().getBoolean(it.pref, false) }
  fun set(v: Boolean) {
    engine.setAccel(v, all)
    AppState.refresh()
  }
  Row(Modifier.padding(horizontal = Dim.Edge).padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
    PillButton("全部打开", { set(true) }, Modifier.weight(1f), PillKind.Secondary, enabled = on < all.size)
    PillButton("全部关掉", { set(false) }, Modifier.weight(1f), PillKind.Secondary, enabled = on > 0)
  }
}

// ---------------- 测试前先问一句 ----------------

/** 快速、安全各测一遍 */
internal fun confirmCompare() = AppState.confirm("对比两种模式？", "先测一次现在的模式，再重启进另一个模式测一次，约 5 分钟，期间别操作（虚拟机里的应用会被关掉，文件不动）。" +
  "测完运行模式选项还原成你原来选的，下次开机生效。", "开始") { engine.perfBoth() }

internal fun confirmGpuG0() {
  val e = engine
  AppState.confirm("运行 GPU 直通探路？",
    "会做：读 GPU 驱动信息；向 GPU 驱动申请一块 4 KB 内存和一个 GL 上下文再立刻释放；在本 App 里建一个 GL 环境和一块屏幕大小的图形缓冲再释放；检查系统库能不能读。" +
      "不会做：提交 GPU 命令、改任何设置、联网、复制或上传系统库。约 20 秒，期间别操作；结果存在 App 私有目录 logs/gpu-probe-*.txt，并出现在诊断摘要里。", "开始") { e.gpuProbeRun() }
}

/** G0B 的确认框：写明做什么、不做什么、要多久、会弹全屏画面 */
internal fun confirmGpuG0b() {
  val e = engine
  val ramp = e.gpuRamp
  AppState.confirm("运行 GPU 直通 G0B？",
    "前台约 1 到 2 分钟，中间会弹出全屏测试画面十几秒（别切走）；不开虚拟机。先做一遍 G0A，再做：" +
      "在独立进程里让手机自己的 GL / Vulkan 画几个很小的图（清屏 + 几个三角形），同时记录它向 GPU 驱动发了哪些 ioctl（只记号码、结果和计时，不记画面内容）；" +
      "向驱动申请几块小内存、软件同步对象；在全屏画面上轮换 3 块图形缓冲提交 300 帧，量提交到释放的延迟。" +
      "不会做：手工构造 GPU 命令、改任何设置、联网、复制或上传系统库。" +
      (if (ramp) "\n\n已开启「同时跑内存斜坡」：最后会申请最多 512 MB，可能让后台应用被清理。" else "\n\n不跑内存斜坡。") +
      "\n结果存在 logs/gpu-probe-*.txt 和 logs/gpu-trace-*.txt，并出现在诊断摘要里。", "开始") { e.gpuProbeRun(true) }
}

/** G0C 的确认框：写明做什么、不做什么、要多久、会不会弹窗、改坏句柄的试验会让独立进程崩溃 */
internal fun confirmGpuG0c() {
  val e = engine
  AppState.confirm("运行 GPU 直通 G0C 测量？",
    "约 1 到 3 分钟。请保持屏幕亮着、App 留在前台：切走会中止，后面几项就不测了。不开虚拟机、不装任何东西、不联网，数据不会离开手机。" +
      "不会弹出任何测试窗口，画图都在后台的独立进程里离屏完成。会做五项测量：" +
      "\n1. 读手机 GPU 库的文件头和接口清单（只记函数名、数量和哈希，不复制库）；" +
      "\n2. 读 Vulkan 的扩展、特性和上限；" +
      "\n3. 在独立进程里让手机自己的 GL 和 Vulkan 各画两组、每组 60 帧类似界面的场景（含 1080×2376 的离屏画布），数 GPU 驱动每帧被调用了几次；这期间 GPU 会短暂满载，手机可能发热；" +
      "\n4. 统计显存对象和同步对象的数量与大小；" +
      "\n5. 句柄测试（QTI）：先在后台的独立进程里一级一级地试「手机自己的图形库能不能把这块缓冲导入、用 GPU 读写、读回像素」，每一级单独记结果（哪一级不通就能看出来）；再把一块图形缓冲和一块 CPU 可读写的小缓冲的句柄里的整数（进程号、编号、大小等）逐个改掉，交给另一个独立进程重新导入，看它认不认。这一项是故意喂改坏的句柄：那个独立进程预计会崩溃好几次、自动重启，系统可能留下崩溃记录，不影响本 App 和系统；极少数情况下屏幕可能卡顿一下。结束后会再申请一块小缓冲，确认系统的图形分配器没被弄坏。" +
      "\n\n不会做：手工构造 GPU 命令、改任何设置、联网、跑内存斜坡。显存占用不超过约 200 MB，跑完全部释放。" +
      "\n\n结果存在 App 私有目录 logs/gpu-g0c-*.txt，并出现在诊断摘要里。", "开始") { e.gpuProbeRunC() }
}

/** QTI 句柄单项测试的确认框：同一份代码，只是不跑 G0C 的另外四项 */
internal fun confirmGpuQti() {
  val e = engine
  AppState.confirm("运行 QTI 句柄单项测试？",
    "只测 G0C 里的第 5 项「句柄测试」，和完整 G0C 用的是同一份代码，所以结果可以直接对比；省掉另外四项（库 ABI、Vulkan 能力、每帧调用数、显存对象），通常 30 到 60 秒。" +
      "请保持屏幕亮着、App 留在前台：切走会中止。不开虚拟机、不装任何东西、不联网，数据不会离开手机，不会弹出测试窗口。" +
      "\n\n会做：" +
      "\n1. 在本 App 里申请一块屏幕大小的图形缓冲和一块 256×256 的 CPU 可读写小缓冲，自己读写一遍确认能用；" +
      "\n2. 在后台独立进程里一级一级地试：重新导入这块缓冲、用 GPU 读写、读回像素，每一级单独记结果，看哪一级不通；" +
      "\n3. 把句柄里的整数逐个改掉再交给独立进程导入。这一步是故意喂改坏的句柄：独立进程预计会崩溃几次、自动重启，系统可能留下崩溃记录，不影响本 App 和系统。结束后再申请一块小缓冲确认系统的图形分配器没被弄坏。" +
      "\n\n不会做：手工构造 GPU 命令、改任何设置、联网。跑完全部释放。" +
      "\n\n结果存在 App 私有目录 logs/gpu-g0cq-*.txt，并替换诊断摘要里 G0C 一段的句柄结果。", "开始") { e.gpuProbeRunCQti() }
}
