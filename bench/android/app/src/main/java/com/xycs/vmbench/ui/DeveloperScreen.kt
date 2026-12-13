package com.xycs.vmbench

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp

// 开发者选项（设置 → 更多，样稿里没有这一页，用同一套组件）：开机参数、图形、测试。
// 每一项的设置名、引擎调用都和旧版一样，只换外观：开关用 ToggleRow，要选一项的行点开用「选一项」弹窗。

@Composable
fun DeveloperScreen() {
  var rev by remember { mutableIntStateOf(0) }
  AppPage(header = { BackHeader("开发者选项") }) {
    item("boot") { Column(Modifier.fillMaxWidth()) { LiveTick { rev; BootSection { rev++ } } } }
    item("warn") { Box(Modifier.padding(top = 10.dp)) { PhantomLimitCallout() } }
    item("gfx") { Column(Modifier.fillMaxWidth()) { LiveTick { rev; GfxSection { rev++ } } } }
    item("tests") { Column(Modifier.fillMaxWidth()) { LiveTick { rev; TestSection() } } }
    item("perf") { LiveTick { PerfBox() } }
  }
}

/** 开机参数：运行模式、同址模式测试、附加内核参数（和「内核与启动」里的启动参数是同一个设置） */
@Composable
private fun BootSection(changed: () -> Unit) {
  val e = engine
  val p = store.prefs()
  SectionLabel("开机参数")
  ListGroup {
    val stale = if (e.runModeStale()) "（现在跑的是${RunMode.NAME[e.bootMode()]}，下次开机生效）" else ""
    ListRow("运行模式", RunMode.DESC[e.runMode()] + stale, value = RunMode.NAME[e.runMode()], chevron = true, onClick = {
      AppState.choose("运行模式", RunMode.NAME.toList(), e.runMode()) {
        e.setRunMode(it)
        changed()
      }
    })
    ToggleRow("同址模式测试", "开机时加上 ${VmEngine.COHOST_TEST_ARGS}", p.getBoolean("cohostTest", false), {
      p.edit().putBoolean("cohostTest", it).apply()
      changed()
    })
    ListRow("附加内核参数", value = e.extraArgs().ifEmpty { "无" }, chevron = true, divider = false, onClick = {
      AppState.ask("附加内核参数", e.extraArgs(), "比如 loglevel=7", "下次开机加在内核命令行后面；里面写了的参数比运行模式优先（例如写了 cohost= 就按它的）") {
        p.edit().putString("extraArgs", it.trim()).apply()
        changed()
      }
    })
  }
}

/** 图形：渲染方式、画面里的测流畅度按钮、自动滑动、atrace */
@Composable
private fun GfxSection(changed: () -> Unit) {
  val e = engine
  val p = store.prefs()
  SectionLabel("图形")
  ListGroup {
    ListRow("渲染方式", VmEngine.GFX_MODE_DESC[e.gfxMode] + if (e.gfxModeStale()) "（重开 App 后生效）" else "",
      value = VmEngine.GFX_MODE_NAME[e.gfxMode], chevron = true, onClick = {
        AppState.choose("渲染方式", VmEngine.GFX_MODE_NAME.toList(), e.gfxMode) {
          e.setGfxMode(it)
          changed()
        }
      })
    ToggleRow("画面里显示测流畅度", "画面的「工具」里多一个「测流畅度」", p.getBoolean("smoothBtn", false), {
      p.edit().putBoolean("smoothBtn", it).apply()
      changed()
    })
    ToggleRow("测流畅度时自动滑动", "关掉就自己在画面里滑", e.autoSwipe, {
      e.autoSwipe = it
      changed()
    })
    ToggleRow("同时录 atrace", "测流畅度时顺便抓调度和图形的 trace（整个测量期间都录，会拖慢画面让各段数字偏慢，8 MB 缓冲只留最后一段；只在看调度时开）", e.trace, {
      e.trace = it
      changed()
    }, divider = false)
  }
}

/** 测试：机制测试、测速、两种模式对比、网络诊断、Settings 复现、同址 M1 / C0、GPU 直通 G0 探路 */
@Composable
private fun TestSection() {
  val e = engine
  val p = LocalPal.current
  fun icon(i: androidx.compose.ui.graphics.vector.ImageVector): @Composable () -> Unit = { AppIcon(i, null, p.text2, 20.dp) }
  SectionLabel("测试")
  ListGroup {
    ListRow("机制测试", "宿主和虚拟机内核的系统调用、缺页、进程切换", leading = icon(Ic.Gauge), chevron = true, onClick = { AppState.go(Route.Bench) })
    ListRow("测速", if (e.perfBusy) "测着……" else "开机后在虚拟机里测 CPU、内存、磁盘、图形", leading = icon(Ic.Gauge),
      enabled = e.booted() && !e.perfBusy, chevron = true, onClick = { e.perfRun() })
    ListRow("两种模式对比", if (e.perfBusy) "测着……" else e.compareSubtitle(), leading = icon(Ic.Gauge),
      enabled = e.booted() && !e.perfBusy, chevron = true, onClick = {
        AppState.confirm("对比两种模式？", "先测一次现在的模式，再重启进另一个模式测一次，约 5 分钟，期间别操作（虚拟机里的应用会被关掉，/data 不动）。" +
          "测完运行模式选项还原成你原来选的，下次开机生效。", "开始") { e.perfBoth() }
      })
    ListRow("网络诊断", "开机后看虚拟机的网卡和联网检测", leading = icon(Ic.Info),
      enabled = e.booted() && !e.sceneBusy, chevron = true, onClick = {
        e.netDiagnose()
        e.current?.let { AppState.go(Route.Log(it.id)) }
      })
    ListRow("Settings 复现并抓崩溃", if (e.sceneBusy) "抓着……通常 1 到 3 分钟，别操作虚拟机" else "开 Settings 和时钟、抓崩溃堆栈，结果在诊断摘要最前面",
      leading = icon(Ic.Info), enabled = e.booted() && !e.sceneBusy && !e.perfBusy, chevron = true, onClick = {
        if (e.sceneRun()) e.current?.let { AppState.go(Route.Log(it.id)) }
      })
    ListRow("同址模式 M1", if (e.m1Busy) "测着……" else "入口往返耗时（不用开虚拟机）", leading = icon(Ic.Chip),
      enabled = !e.m1Busy && !e.gpuBusy, chevron = true, onClick = { e.m1Run() })
    ListRow("同址模式 C0", "四个未知数的探路测试", leading = icon(Ic.Chip),
      enabled = !e.m1Busy && !e.gpuBusy, chevron = true, onClick = { e.c0Run() })
    ListRow("GPU 直通 G0 探路", if (e.gpuBusy) (if (e.gpuRunG0b) "G0B 在跑（约 1 到 2 分钟）……" else "测着……约 20 秒") else "不开虚拟机，只读查询手机 GPU 驱动，结果进诊断摘要",
      leading = icon(Ic.Chip), enabled = e.gpuBlocked() == null, chevron = true, onClick = {
        AppState.confirm("运行 GPU 直通探路？",
          "会做：读 GPU 驱动信息；向 GPU 驱动申请一块 4 KB 内存和一个 GL 上下文再立刻释放；在本 App 里建一个 GL 环境和一块屏幕大小的图形缓冲再释放；检查系统库能不能读。" +
            "不会做：提交 GPU 命令、改任何设置、联网、复制或上传系统库。约 20 秒，期间别操作；结果存在 App 私有目录 logs/gpu-probe-*.txt，并出现在诊断摘要里。", "开始") { e.gpuProbeRun() }
      })
    ListRow("GPU 直通 G0B 追踪 + 出图环路", if (e.gpuBusy) (if (e.gpuRunG0b) "测着……约 1 到 2 分钟" else "G0 探路在跑（约 20 秒）……") else "真实 GL / Vulkan 的 ioctl 追踪、出图环路（会弹全屏测试画面），含 G0A",
      leading = icon(Ic.Chip), enabled = e.gpuBlocked() == null, chevron = true, divider = false, onClick = { confirmGpuG0b() })
    ToggleRow("G0B 同时跑内存斜坡", "默认关。最多申请 512 MB（手机内存的 3% 封顶），可能让后台应用被系统清理；只管下一次 G0B，重开 App 回到关",
      e.gpuRamp, { on ->
        if (!on) e.setGpuRamp(false)
        else AppState.confirm("同时跑内存斜坡？",
          "G0B 最后会向 GPU 驱动逐步申请内存，每步 32 MB，最多 512 MB（不超过手机内存的 3%，可用内存低于 25% 或系统报低内存就立刻停并释放）。" +
            "这是探路里唯一可能让后台应用被系统清理的一项，跑完内存全部释放。只在你不介意后台应用被清掉时开。", "开启") { e.setGpuRamp(true) }
      }, enabled = !e.gpuBusy, divider = false)
  }
}

/** G0B 的确认框（开发者选项和实验室页共用）：写明做什么、不做什么、要多久、会弹全屏画面 */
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

/** 测速 / 对比的结果表（等宽字，终端那种深底） */
@Composable
private fun PerfBox() {
  val p = LocalPal.current
  val t = engine.perfTable ?: return
  Box(Modifier.padding(horizontal = Dim.Gutter).padding(top = 12.dp, bottom = 4.dp)) {
    T(t, 11, p.consoleText, mono = true, lineHeight = 15,
      modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(p.console).padding(12.dp))
  }
}
