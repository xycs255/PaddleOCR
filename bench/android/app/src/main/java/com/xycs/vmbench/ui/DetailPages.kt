package com.xycs.vmbench

import android.app.Activity
import android.content.ContentValues
import android.os.Build
import android.provider.MediaStore
import android.view.SurfaceView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import java.io.File
import java.lang.ref.WeakReference
import java.util.Locale

/** 正在显示画面的 SurfaceView（截图用） */
var liveScreen: WeakReference<SurfaceView>? = null

fun screenshot() = AppState.host.screenshot(liveScreen?.get())

/** 手机上选一个文件放进虚拟机的 Download（经共享目录 /mnt/vmshare） */
fun sendFileToVm() {
  if (!engine.booted()) {
    AppState.host.toast("等安卓启动完成")
    return
  }
  AppState.host.pick(arrayOf("*/*")) { uri ->
    val name = engine.displayName(uri).replace(Regex("[^\\w.\\-\\u4e00-\\u9fa5]"), "_")
    engine.runJob("拷文件", {
      val f = File(engine.shareDir(), name)
      store.ctx.contentResolver.openInputStream(uri).use { i -> f.outputStream().use { o -> i!!.copyTo(o) } }
      f.setReadable(true, false)
    }) {
      engine.send("su 0 sh -c 'mkdir -p /mnt/vmshare; grep -q \" /mnt/vmshare hostfs \" /proc/mounts || mount -t hostfs none /mnt/vmshare; " +
        "cp \"/mnt/vmshare/$name\" /sdcard/Download/ && rm -f \"/mnt/vmshare/$name\" && echo 已放进 Download：$name'")
      AppState.host.toast("已放进虚拟机的 Download：$name")
    }
  }
}

fun importApk() {
  if (!engine.booted()) {
    AppState.host.toast("等安卓启动完成再导入")
    return
  }
  AppState.host.pick(arrayOf("application/vnd.android.package-archive", "application/octet-stream")) { uri ->
    engine.importApk(uri, null)
  }
}

// ---------------- 详情 ----------------

@Composable
fun DetailPage(c: VmConfig) {
  val pal = LocalPal.current
  AppState.tick
  val e = engine
  val running = e.isRunning(c)
  val booted = running && e.booted()
  val failed = !running && e.current?.id == c.id && e.level == VmEngine.ERR
  Page(c.name, actions = { TopAction(Ic.Settings, "设置") { AppState.go(Route.VmSettings(c.id)) } }) {
    live("top") {
      CardBox(padding = 16.dp) {
        Row {
          if (running && e.stage < 8) {
            Box(Modifier.size(96.dp, 96.dp * engine.screenSize(c)[1] / engine.screenSize(c)[0]).clip(RoundedCornerShape(14.dp))
              .background(pal.term), contentAlignment = Alignment.Center) {
              Text("还没有画面", fontSize = 12.sp, color = pal.termText.copy(alpha = 0.6f))
            }
          } else {
            VmThumb(c, 96.dp) { if (booted) AppState.go(Route.Screen(c.id)) else if (!running) startVm(c) }
          }
          Column(Modifier.weight(1f).padding(start = 16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
              Dot(if (booted) pal.green else if (running) pal.orange else if (failed) pal.danger else pal.text2.copy(alpha = 0.5f))
              Text(when {
                booted && e.shuttingDown -> "正在关机"
                booted -> "运行中"
                running -> "启动中"
                failed -> "开机失败"
                else -> "已关机"
              }, fontSize = 15.sp, color = pal.text, fontWeight = FontWeight.Medium, modifier = Modifier.padding(start = 6.dp))
            }
            when {
              booted -> {
                Text(uptime(), fontSize = 30.sp, color = pal.text, fontWeight = FontWeight.Light, modifier = Modifier.padding(top = 6.dp))
                Text("开机用了 ${e.bootedAfter} 秒", fontSize = 13.sp, color = pal.text2)
              }
              running -> {
                Text("第 ${e.stage + 1}/${VmEngine.STAGES.size} 步", fontSize = 24.sp, color = pal.text, modifier = Modifier.padding(top = 6.dp))
                Text(VmEngine.STAGES[e.stage][1], fontSize = 13.sp, color = pal.text2)
                Gap(8.dp)
                Progress((e.stage + 1f) / VmEngine.STAGES.size, pal.orange)
              }
              else -> {
                Text(store.systemName(c), fontSize = 14.sp, color = pal.text2, modifier = Modifier.padding(top = 6.dp))
                Text(store.summary(c), fontSize = 13.sp, color = pal.text2, modifier = Modifier.padding(top = 2.dp))
                Text(ago(c.lastRun) + if (c.bootSec > 0) " · 上次开机 ${c.bootSec} 秒" else "", fontSize = 13.sp, color = pal.text2,
                  modifier = Modifier.padding(top = 2.dp))
              }
            }
          }
        }
        Gap(14.dp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          when {
            booted -> {
              Btn("进入画面", { AppState.go(Route.Screen(c.id)) }, Modifier.weight(1.4f), height = 44.dp)
              Btn("重启", { AppState.confirm("重启「${c.name}」？", null, "重启") { e.restart() } }, Modifier.weight(1f), kind = 1, height = 44.dp)
              Btn(if (e.shuttingDown) "强制停止" else "关机", { stopVm(c) }, Modifier.weight(1f), kind = 1, height = 44.dp)
            }
            running -> {
              Btn("强制停止", { AppState.confirm("强制停止？", "开机还没完成，直接结束虚拟机。", "强制停止", danger = true) { e.forceStop() } },
                Modifier.weight(1f), kind = 2, height = 44.dp)
              Btn("看完整日志", { AppState.go(Route.Log(c.id)) }, Modifier.weight(1f), kind = 1, height = 44.dp)
            }
            else -> Btn("启动", { startVm(c) }, Modifier.weight(1f), height = 44.dp, enabled = !e.running() && e.job == null)
          }
        }
        if (!running && e.running()) Text("「${e.current?.name}」开着，先关掉它才能开这台", fontSize = 12.sp, color = pal.orange,
          modifier = Modifier.padding(top = 8.dp))
      }
    }
    if (failed || (running && e.level == VmEngine.ERR)) live("err") {
      Banner(e.status, 3, "看日志") { AppState.go(Route.Log(c.id)) }
    }
    if (running && !booted) {
      section("开机过程")
      card("timeline") { BootTimeline() }
    }
    if (booted) {
      section("资源")
      live("res") {
        Row(Modifier.padding(horizontal = 12.dp).padding(bottom = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
          Tile("处理器", if (e.cpuPct >= 0) "${e.cpuPct}%" else "—", "${c.cpus} 核", Modifier.weight(1f))
          Tile("内存", if (e.rssMb > 0) String.format(Locale.ROOT, "%.1f GB", e.rssMb / 1024.0) else "—",
            "共 " + VmStore.memText(store.memMb(c)), Modifier.weight(1f))
          Tile("手机可用", VmStore.memText(store.availRamMb() / 512 * 512), "内存", Modifier.weight(1f))
        }
      }
    }
    card("rows") {
      ArrowRow("系统", value = store.systemName(c), icon = Ic.Layers) { AppState.go(Route.VmSettings(c.id)) }
      ArrowRow("KernelSU", value = ksuState(c), icon = Ic.Shield) { AppState.go(Route.Ksu(c.id)) }
      ArrowRow("硬件", value = store.summary(c), icon = Ic.Chip) { AppState.go(Route.VmSettings(c.id)) }
      val errs = if (e.current?.id == c.id) e.errorCount() else 0
      ArrowRow("日志和终端", value = if (errs > 0) "$errs 条出错" else null, icon = Ic.Terminal) { AppState.go(Route.Log(c.id)) }
    }
    if (booted) {
      section("快捷操作")
      live("quick") {
        Row(Modifier.padding(horizontal = 12.dp).padding(bottom = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
          QuickBtn(Ic.Apk, if (e.importing) "安装中…" else "导入 APK", Modifier.weight(1f)) { importApk() }
          QuickBtn(Ic.Camera, "截图", Modifier.weight(1f)) { screenshot() }
          QuickBtn(Ic.Folder, "发文件", Modifier.weight(1f)) { sendFileToVm() }
        }
      }
    }
  }
}

fun ksuState(c: VmConfig): String {
  val e = engine
  if (e.isRunning(c) && e.booted()) return when (e.ksuLoaded) {
    true -> "工作中"
    false -> "没加载"
    null -> "检测中"
  }
  val fam = BootLoader.patchedFamily(c.dir)
  return if (fam != null) "已装 " + VmStore.rootName(fam).replace("官方 ", "") else "没装"
}

@Composable
private fun Tile(title: String, value: String, sub: String, modifier: Modifier) {
  val pal = LocalPal.current
  Column(modifier.clip(RoundedCornerShape(16.dp)).background(pal.card).padding(14.dp)) {
    Text(title, fontSize = 12.sp, color = pal.text2)
    Text(value, fontSize = 20.sp, color = pal.text, fontWeight = FontWeight.Medium, modifier = Modifier.padding(top = 4.dp))
    Text(sub, fontSize = 12.sp, color = pal.text2, modifier = Modifier.padding(top = 2.dp))
  }
}

@Composable
private fun QuickBtn(icon: ImageVector, text: String, modifier: Modifier, onClick: () -> Unit) {
  val pal = LocalPal.current
  Column(modifier.clip(RoundedCornerShape(16.dp)).background(pal.card).clickable(onClick = onClick).padding(vertical = 14.dp),
    horizontalAlignment = Alignment.CenterHorizontally) {
    Icon(icon, null, tint = pal.primary, modifier = Modifier.size(24.dp))
    Text(text, fontSize = 13.sp, color = pal.text, modifier = Modifier.padding(top = 6.dp))
  }
}

/** 开机的每一步和用时 */
@Composable
fun BootTimeline() {
  val pal = LocalPal.current
  val e = engine
  Column(Modifier.padding(vertical = 8.dp)) {
    for (i in VmEngine.STAGES.indices) {
      val done = i <= e.stage && (i < e.stage || e.stage == VmEngine.DONE)
      val on = i == e.stage && e.stage < VmEngine.DONE && e.running()
      Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Dot(if (done) pal.green else if (on) pal.orange else pal.text2.copy(alpha = 0.3f), 10.dp)
        Text(VmEngine.STAGES[i][1], fontSize = 14.sp, color = if (done || on) pal.text else pal.text2,
          fontWeight = if (on) FontWeight.Medium else FontWeight.Normal, modifier = Modifier.weight(1f).padding(start = 12.dp))
        val t = e.stageAt[i]
        Text(if (i == 0) "0 秒" else if (t > 0) String.format(Locale.ROOT, "%.0f 秒", t) else if (on) "…" else "", fontSize = 13.sp,
          color = pal.text2)
      }
    }
  }
}

// ---------------- 画面 ----------------

/** 工具条按钮 */
private class Tool(val icon: ImageVector, val name: String, val onClick: () -> Unit)

private fun navTools() = listOf(
  Tool(Ic.NavBack, "返回") { VmScreen.pressKey(VmScreen.KEY_BACK) },
  Tool(Ic.Home, "主页") { VmScreen.pressKey(VmScreen.KEY_HOMEPAGE) },
  Tool(Ic.Recents, "多任务") { VmScreen.pressKey(VmScreen.KEY_APPSELECT) },
)

fun typeText() {
  AppState.ask("输入文字", "", "要输入的文字", "发到虚拟机里当前的输入框（只支持英文、数字和符号；中文请在虚拟机里用输入法）") { s ->
    if (s.isNotEmpty()) {
      val esc = s.replace("'", "'\\''").replace(" ", "%s")
      engine.send("input text '$esc'")
    }
  }
}

@Composable
fun ScreenPage(c: VmConfig) {
  val pal = LocalPal.current
  AppState.tick
  val e = engine
  val ctx = LocalContext.current
  var menu by remember { mutableStateOf(false) }
  var tools by remember { mutableStateOf(false) }
  var land by remember { mutableStateOf(false) }
  var poke by remember { mutableIntStateOf(0) }
  // 沉浸：藏掉手机的状态栏和导航栏（从边上滑出来）
  DisposableEffect(Unit) {
    val w = (ctx as Activity).window
    val ic = WindowCompat.getInsetsController(w, w.decorView)
    ic.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    ic.hide(WindowInsetsCompat.Type.systemBars())
    onDispose {
      ic.show(WindowInsetsCompat.Type.systemBars())
      AppState.host.setLandscape(null)
    }
  }
  // 手机的返回 = 虚拟机的返回；退出画面用「收起」
  BackHandler { VmScreen.pressKey(VmScreen.KEY_BACK) }
  // 虚拟机关了就回详情
  if (!e.isRunning(c)) {
    LaunchedEffect(Unit) { AppState.back() }
    return
  }
  // 边上的工具条过 4 秒自己收起
  LaunchedEffect(tools, poke) {
    if (tools) {
      delay(4000)
      tools = false
    }
  }
  val r = e.screenSize(c)
  val exit = { AppState.back() }
  val rotate = {
    land = !land
    AppState.host.setLandscape(land)
  }
  val status = buildString {
    append(if (e.booted()) "运行中 ${uptime()}" else "启动中 ${e.stage + 1}/${VmEngine.STAGES.size}")
    if (e.cpuPct >= 0) append(" · CPU ${e.cpuPct}%")
    if (e.smoothLabel != null) append(" · 测流畅度：${e.smoothLabel}")
  }
  BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black)) {
    val aspect = r[0].toFloat() / r[1]
    val landscape = maxWidth > maxHeight
    val fitW = min(maxWidth, maxHeight * aspect)
    val fitH = fitW / aspect
    val side = (maxWidth - fitW) / 2
    val spare = maxHeight - fitH
    val screen = @Composable { m: Modifier ->
      AndroidView(factory = { VmScreen(it, r[0], r[1]).also { v -> liveScreen = WeakReference(v) } }, modifier = m)
    }
    when {
      // 竖屏、下面有空：工具条放在画面下面的黑边里
      !landscape && spare >= 72.dp -> Column(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxWidth().height(fitH), contentAlignment = Alignment.Center) { screen(Modifier.size(fitW, fitH)) }
        Column(Modifier.fillMaxWidth().weight(1f), verticalArrangement = Arrangement.Center) {
          Text(status, fontSize = 12.sp, color = Color.White.copy(alpha = 0.55f), maxLines = 1,
            modifier = Modifier.align(Alignment.CenterHorizontally).padding(bottom = 6.dp))
          Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            BandBtn(Ic.Down, "收起", exit)
            Row(Modifier.weight(1f), horizontalArrangement = Arrangement.SpaceEvenly) {
              for (t in navTools().reversed()) BandBtn(t.icon, t.name, t.onClick)
            }
            BandBtn(Ic.More, "更多") { menu = true }
          }
        }
      }
      // 横屏：两边黑边，左边收起 / 状态 / 更多，右边导航键
      landscape && side >= 64.dp -> Row(Modifier.fillMaxSize()) {
        Column(Modifier.width(side).fillMaxHeight().padding(vertical = 12.dp), horizontalAlignment = Alignment.CenterHorizontally,
          verticalArrangement = Arrangement.SpaceBetween) {
          BandBtn(Ic.Down, "收起", exit)
          Text(status, fontSize = 11.sp, color = Color.White.copy(alpha = 0.55f), lineHeight = 15.sp,
            modifier = Modifier.padding(horizontal = 8.dp))
          BandBtn(Ic.More, "更多") { menu = true }
        }
        screen(Modifier.size(fitW, fitH))
        Column(Modifier.width(side).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally,
          verticalArrangement = Arrangement.SpaceEvenly) {
          for (t in navTools().reversed()) BandBtn(t.icon, t.name, t.onClick)
        }
      }
      // 没有黑边：画面占满，右边缘一个小把手，点开竖着的工具条
      else -> Box(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { screen(Modifier.size(fitW, fitH)) }
        if (!tools) {
          Box(Modifier.align(Alignment.CenterEnd).padding(end = 2.dp).size(18.dp, 72.dp).clickable { tools = true },
            contentAlignment = Alignment.Center) {
            Box(Modifier.size(5.dp, 48.dp).clip(RoundedCornerShape(3.dp)).background(Color.White.copy(alpha = 0.45f)))
          }
        } else {
          Column(
            Modifier.align(Alignment.CenterEnd).padding(end = 8.dp).clip(RoundedCornerShape(22.dp))
              .background(Color(0xE0202227)).padding(vertical = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
          ) {
            val all = navTools() + listOf(
              Tool(Ic.Keyboard, "键盘") { typeText() },
              Tool(Ic.Camera, "截图") { screenshot() },
              Tool(Ic.Rotate, if (land) "竖屏" else "横屏", rotate),
              Tool(Ic.Power, "电源") { VmScreen.pressKey(VmScreen.KEY_POWER) },
              Tool(Ic.More, "更多") { menu = true },
              Tool(Ic.Down, "收起") { tools = false },
            )
            for (t in all) BandBtn(t.icon, t.name, small = true) {
              poke++
              t.onClick()
            }
          }
        }
      }
    }
    if (menu) ScreenMenu(c, land, rotate, exit) { menu = false }
  }
}

@Composable
private fun BandBtn(icon: ImageVector, desc: String, onClick: () -> Unit) = BandBtn(icon, desc, false, onClick)

@Composable
private fun BandBtn(icon: ImageVector, desc: String, small: Boolean, onClick: () -> Unit) {
  Box(Modifier.size(if (small) 44.dp else 52.dp).clip(RoundedCornerShape(50)).clickable(onClick = onClick),
    contentAlignment = Alignment.Center) {
    Icon(icon, desc, tint = Color.White.copy(alpha = 0.85f), modifier = Modifier.size(if (small) 20.dp else 24.dp))
  }
}

/** 画面里的「更多」：从下面弹出的一列 */
@Composable
private fun ScreenMenu(c: VmConfig, land: Boolean, rotate: () -> Unit, exit: () -> Unit, close: () -> Unit) {
  val pal = LocalPal.current
  val e = engine
  Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f)).clickable(onClick = close), contentAlignment = Alignment.BottomCenter) {
    Column(
      Modifier.padding(12.dp).fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(pal.card).clickable(enabled = false) {}
        .verticalScroll(rememberScrollState()).padding(vertical = 8.dp),
    ) {
      Text(c.name, fontSize = 13.sp, color = pal.text2, modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp))
      Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
        MenuIcon(Ic.Keyboard, "输入文字") { close(); typeText() }
        MenuIcon(Ic.Camera, "截图") { close(); screenshot() }
        MenuIcon(Ic.Rotate, if (land) "竖屏" else "横屏") { close(); rotate() }
        MenuIcon(Ic.Power, "电源键") { VmScreen.pressKey(VmScreen.KEY_POWER) }
      }
      Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
        MenuIcon(Ic.Plus, "音量 +") { VmScreen.pressKey(VmScreen.KEY_VOLUMEUP) }
        MenuIcon(Ic.Down, "音量 −") { VmScreen.pressKey(VmScreen.KEY_VOLUMEDOWN) }
        MenuIcon(Ic.Apk, "导入 APK") { close(); importApk() }
        MenuIcon(Ic.Folder, "发文件") { close(); sendFileToVm() }
      }
      if (store.prefs().getBoolean("smoothBtn", false))
        ArrowRow("测流畅度", e.smoothLabel ?: "约 2 分钟：静止、桌面、抽屉、Settings 各 10 秒，结果在诊断摘要", icon = Ic.Gauge) { close(); e.measureSmoothness() }
      ArrowRow("重启", icon = Ic.Refresh) { close(); AppState.confirm("重启「${c.name}」？", null, "重启") { e.restart() } }
      ArrowRow(if (e.shuttingDown) "强制停止" else "关机", icon = Ic.Power, danger = true) { close(); stopVm(c) }
      ArrowRow("收起画面", icon = Ic.Down) { close(); exit() }
    }
  }
}

@Composable
private fun MenuIcon(icon: ImageVector, text: String, onClick: () -> Unit) {
  val pal = LocalPal.current
  Column(Modifier.width(78.dp).clip(RoundedCornerShape(14.dp)).clickable(onClick = onClick).padding(vertical = 10.dp),
    horizontalAlignment = Alignment.CenterHorizontally) {
    Box(Modifier.size(46.dp).clip(RoundedCornerShape(50)).background(pal.btn2), contentAlignment = Alignment.Center) {
      Icon(icon, null, tint = pal.text, modifier = Modifier.size(22.dp))
    }
    Text(text, fontSize = 12.sp, color = pal.text, modifier = Modifier.padding(top = 6.dp))
  }
}

// ---------------- 这台的设置 ----------------

@Composable
fun VmSettingsPage(c: VmConfig) {
  val pal = LocalPal.current
  AppState.tick
  val running = engine.isRunning(c)
  var rev by remember { mutableIntStateOf(0) }
  rev
  fun save(f: () -> Unit) {
    f()
    c.save()
    rev++
  }
  Page("设置：${c.name}") {
    if (running) item("run") { Banner("开着时只能改名字和开关；硬件、系统要关机后改", 1) }
    section("基本")
    card("basic") {
      ArrowRow("名字", value = c.name) {
        AppState.ask("名字", c.name, "虚拟手机") { s -> if (s.isNotBlank()) save { c.name = s.trim().take(24) } }
      }
      SwitchRow("打开 App 时自动开机", "同时只能有一台设这个", c.autoBoot) {
        store.setAutoBoot(c, it)
        rev++
      }
    }
    section("硬件")
    card("hw-$rev") {
      HardwareEditor(c.cpus, c.memMb, c.res, c.dpi, !running,
        { v -> save { c.cpus = v } }, { v -> save { c.memMb = v } }, { v -> save { c.res = v } }, { v -> save { c.dpi = v } })
    }
    section("系统")
    card("sys") {
      val gsis = store.gsis()
      val keys = listOf(VmConfig.STOCK) + gsis.map { VmConfig.gsi(it.id()) }
      val names = listOf("Android 14 原版") + gsis.map { it.title() } + (if (engine.importingSys) "正在导入……" else "导入新的 GSI…")
      val gone = c.isGsi() && store.gsiOf(c) == null
      fun switchTo(want: String) {
        if (want == c.system) return
        AppState.confirm("换系统？", "要清空这台的 /data（装的 App 和数据都没了）。", "清空并换", danger = true) {
          engine.runJob("换系统", {
            c.system = want
            c.save()
            store.factoryReset(c)
          }) { rev++ }
        }
      }
      ChoiceRow("系统", if (gone) "它用的导入系统已经删了，换一个" else "换系统会清空这台的 /data",
        names, if (gone) -1 else keys.indexOf(c.system), !running) { i ->
        if (i < keys.size) switchTo(keys[i])
        else if (!engine.importingSys) importGsi { switchTo(VmConfig.gsi(it)) }
      }
    }
    section("运行")
    card("run2") {
      SwitchRow("上网", "通过手机上网；下次开机生效", c.net) { save { c.net = it } }
      SwitchRow("开机完成后自动进入画面", null, c.autoEnter) { save { c.autoEnter = it } }
    }
    section("危险操作")
    card("danger") {
      ArrowRow("恢复出厂", "清空 /data：装的 App 和数据都没了", danger = true, enabled = !running) {
        AppState.confirm("恢复出厂「${c.name}」？", "清空 /data，装的 App 和数据都没了，系统和设置保留。", "恢复出厂", danger = true) {
          engine.runJob("恢复出厂", { store.factoryReset(c) }) { AppState.host.toast("已恢复出厂") }
        }
      }
      ArrowRow("删除这台", "释放 ${VmStore.sizeText(VmStore.usedBytes(c.dir))}", danger = true, enabled = !running) {
        AppState.confirm("删除「${c.name}」？", "这台的 /data、设置和日志全删掉，不能恢复。系统镜像留着。", "删除", danger = true) {
          store.delete(c)
          AppState.reset()
        }
      }
    }
    if (running) item("tip") { Note("关机后才能恢复出厂和删除。") }
  }
}

// ---------------- KernelSU ----------------

@Composable
fun KsuPage(c: VmConfig) {
  val pal = LocalPal.current
  AppState.tick
  val e = engine
  val running = e.isRunning(c)
  val booted = running && e.booted()
  val patched = BootLoader.patchedFamily(c.dir)
  var fam by remember { mutableIntStateOf(if (c.root == VmConfig.ROOT_NOVA) 1 else 0) }
  val famKey = VmEngine.KSU_FAMILIES[fam][0]
  Page("KernelSU") {
    live("status") {
      val (title, kind) = when {
        booted && e.ksuLoaded == true -> "工作中 · ${VmStore.rootName(patched ?: c.root)}" to 2
        booted && e.ksuLoaded == false -> "没加载：init_boot 里没有 KernelSU，或开机时进了安全模式" to 1
        booted -> "检测中……" to 0
        patched != null -> "已装 ${VmStore.rootName(patched)}，开机就加载" to 2
        else -> "没装：init_boot 是原版" to 0
      }
      Banner(title, kind)
      if (booted && e.ksuLoaded == true && e.ksuManager == null)
        Banner("虚拟机里还没装管理器 App：先在手机上下载管理器 APK，再用「导入 APK」装进去", 1, "导入 APK") { importApk() }
    }
    card("info") {
      InfoRow("init_boot", if (patched != null) "已修补（${VmStore.rootName(patched)}）" else "原版")
      InfoRow("kernelsu.ko", VmStore.rootName(patched ?: famKey), sub = "随 App 带着，和这个内核配套编译")
      InfoRow("内核", e.kernelVersion ?: "开机后显示")
      if (booted) InfoRow("管理器", e.ksuManager ?: "没装")
    }
    section("选项")
    card("fam") {
      ChoiceRow("家族", "修补时用哪一家的 kernelsu.ko；管理器要配同一家的", VmEngine.KSU_FAMILIES.map { it[1] }, fam) { fam = it }
    }
    section("操作")
    card("ops") {
      if (booted) {
        ArrowRow("打开管理器", e.ksuManager ?: "虚拟机里还没装", icon = Ic.Shield, enabled = e.ksuManager != null) {
          e.openManager()
          AppState.go(Route.Screen(c.id))
        }
        ArrowRow("导入管理器 APK", "手机上的 APK 装进虚拟机", icon = Ic.Apk) { importApk() }
      }
      if (!running) {
        ArrowRow("一键修补", "把 ${VmEngine.KSU_FAMILIES[fam][1]} 装进 init_boot，下次开机加载", icon = Ic.Check,
          enabled = BootLoader.canPatch(store.ctx, famKey) && e.job == null) {
          e.ksuPatch(c, famKey) { AppState.refresh() }
        }
        ArrowRow("还原原版", "init_boot 换回原厂的，不加载 KernelSU", icon = Ic.Refresh, enabled = patched != null && e.job == null) {
          AppState.confirm("还原原版 init_boot？", "下次开机不加载 KernelSU；/data 里的模块和设置还在。", "还原") {
            e.ksuRestoreStock(c) { AppState.refresh() }
          }
        }
        ArrowRow("导入 init_boot", "用别处修补好的 init_boot.img", icon = Ic.Upload) { importInitBoot(c) }
      } else if (booted) {
        ArrowRow("用管理器修补并刷入", "虚拟机里的 ${VmEngine.KSU_FAMILIES[fam][1]} 管理器自带的 ksud 修补，然后重启", icon = Ic.Check,
          enabled = !e.ksuBusy) { e.ksuOneClick(fam) }
        ArrowRow("还原原版（重启）", "把原厂 init_boot 刷回去", icon = Ic.Refresh, enabled = !e.ksuBusy) {
          AppState.confirm("还原原版 init_boot 并重启？", null, "还原") { e.ksuRestoreRunning() }
        }
        ArrowRow("把文件放进虚拟机", "kernelsu.ko 和原厂 init_boot.img → Download/KernelSU（在管理器里自己修补）", icon = Ic.Folder,
          enabled = !e.ksuBusy) { e.ksuPrepare() }
        ArrowRow("刷入修补好的镜像", "刷 Download 里最新的 kernelsu_patched_*.img，然后重启", icon = Ic.Download, enabled = !e.ksuBusy) {
          e.ksuFlashPatched()
        }
      }
      ArrowRow("导出 init_boot", "存到手机的 Download", icon = Ic.Share) { exportInitBoot(c) }
    }
    item("note") {
      Note(if (running) "一键修补、还原、导入要先关机（关机时 App 自己改 init_boot，不用进虚拟机）。开机过程中连按三下音量下 = 安全模式（不加载模块）。"
      else "开机过程中连按三下音量下 = 安全模式（不加载模块）。KernelSU 的模块、超级用户设置存在这台的 /data 里。")
    }
  }
}

private fun importInitBoot(c: VmConfig) {
  AppState.host.pick(arrayOf("*/*")) { uri ->
    engine.runJob("导入 init_boot", {
      val b = store.ctx.contentResolver.openInputStream(uri).use { it!!.readBytes() }
      if (b.size < 4096 || String(b, 0, 8, Charsets.ISO_8859_1) != "ANDROID!") throw Exception("不是安卓 boot 镜像")
      val ib = BootLoader.initBoot(c.dir)
      val tmp = File(c.dir, "init_boot.img.tmp")
      java.io.RandomAccessFile(tmp, "rw").use { f ->
        f.setLength(0)
        f.write(b)
        f.setLength(maxOf(b.size.toLong(), 32L shl 20))
      }
      if (!tmp.renameTo(ib)) throw Exception("换不了文件")
      c.root = BootLoader.patchedFamily(c.dir) ?: VmConfig.ROOT_NONE
      c.save()
    }) { AppState.host.toast("已导入：${ksuState(c)}") }
  }
}

private fun exportInitBoot(c: VmConfig) {
  val ib = BootLoader.initBoot(c.dir)
  if (!ib.exists()) {
    AppState.host.toast("这台还没有 init_boot（第一次开机时建）")
    return
  }
  if (Build.VERSION.SDK_INT < 29) {
    AppState.host.toast("安卓 10 以下不支持")
    return
  }
  engine.runJob("导出 init_boot", {
    val name = "init_boot-${c.id}-" + java.text.SimpleDateFormat("MMdd-HHmm", Locale.ROOT).format(java.util.Date()) + ".img"
    val v = ContentValues().apply {
      put(MediaStore.Downloads.DISPLAY_NAME, name)
      put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
    }
    val cr = store.ctx.contentResolver
    val uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) ?: throw Exception("Download 不让写")
    // 只导出有内容的部分（分区文件后面是补齐的 0）
    val len = BootLoader.usedLength(ib)
    cr.openOutputStream(uri).use { o -> ib.inputStream().use { i -> copyN(i, o!!, len) } }
  }) { AppState.host.toast("已存到 Download") }
}

private fun copyN(i: java.io.InputStream, o: java.io.OutputStream, n: Long) {
  val buf = ByteArray(1 shl 16)
  var left = n
  while (left > 0) {
    val r = i.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
    if (r < 0) break
    o.write(buf, 0, r)
    left -= r
  }
}
