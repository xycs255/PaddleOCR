package com.xycs.vmbench

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

// 欢迎（v147 样稿 FWelcome）：第一次打开。它是什么、要准备什么、「建第一台虚拟手机」。没有底部导航；按钮固定在屏幕底，内容可以滚。

/** 开始前要看的（问文件系统、问网络），在后台算 */
private class Prep(val image: Boolean, val free: Long, val have: Long, val wifi: Boolean, val phantomOff: Boolean?) {
  val needGb get() = if (image) 2 else 4
  val enough get() = free > (needGb.toLong() shl 30)
  /** 连「需要 − 1 GB」都不到就别开始了 */
  val canStart get() = free > (needGb.toLong() shl 30) - (1L shl 30) - have
}

private fun loadPrep() = Prep(store.image.ready(), store.freeBytes(), store.image.downloaded(), onWifi(), phantomLimitOff())

@Composable
fun WelcomeScreen() {
  // 进来先摆好「建第一台」要用的默认配置
  LaunchedEffect(Unit) { defaultDraft() }
  val f = rememberOff<Prep?>(null, AppState.tick) { loadPrep() }
  AppPage(
    header = {
      Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = Dim.Edge), verticalAlignment = Alignment.CenterVertically) {
        AppMark(28.dp)
        Spacer(Modifier.width(10.dp))
        Txt("虚拟安卓", Ty.Section)
      }
    },
    bottomBar = {
      Column(Modifier.fillMaxWidth().padding(horizontal = Dim.Edge).padding(bottom = Dim.Bottom), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val links = @Composable {
          LinkButton("我有备份", { AppState.go(Route.ImportBackup) }, arrow = true)
          LinkButton("自己选系统和设置", { newVm() }, arrow = true)
        }
        if (bigText()) Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) { links() }
        else Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) { links() }
        PillButton("建第一台虚拟手机", { Setup.begin(true) }, Modifier.fillMaxWidth(), enabled = f?.canStart == true)
      }
    },
  ) {
    item("say") { Txt(if (bigText()) "手机里\n再开一台手机，\n这台你说了算" else "手机里再开一台手机，\n这台你说了算", Ty.Say, modifier = Modifier.padding(horizontal = Dim.Edge).padding(top = 4.dp).semantics { heading() }) }
    item("what") { What() }
    item("prep") { if (f != null) Preparation(f) }
  }
}

/** 左边一张「手机里的手机」，右边三件事。字很大时不画图 */
@Composable
private fun What() {
  Row(Modifier.padding(horizontal = Dim.Edge).padding(top = 20.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(22.dp)) {
    if (!bigText()) PhoneInPhone()
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(24.dp)) {
      Point("完整的 Android", "能装应用、登账号，\n不用 Root")
      Point("它看到什么你来定", "相机、定位、传感器\n都能关")
      Point("系统由你换", "官方或第三方系统，\n也能导入文件")
    }
  }
}

@Composable
private fun Point(title: String, text: String) {
  Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
    Txt(title, Ty.Section)
    Txt(if (bigText()) text.replace("\n", "") else text, Ty.Body, LocalPal.current.grey)
  }
}

@Composable
private fun Preparation(f: Prep) {
  val p = LocalPal.current
  Column {
    SectionTitle("要准备的")
    ListGroup {
      ListRow(
        "留出约 ${f.needGb} GB", "你的手机还剩 ${VmStore.sizeText(f.free)}", if (f.enough) "够用" else "不够", icon = Ic.Disk,
        valueColor = if (f.enough) p.green else p.red, minHeight = 60.dp,
      )
      if (!f.image) ListRow(
        "下载 ${VmStore.sizeText(AndroidImage.ZIP_SIZE)}", "Android 14 原版", if (f.wifi) "Wi‑Fi 已连接" else "没有 Wi‑Fi", icon = Ic.Wifi,
        valueColor = if (f.wifi) p.green else p.red, minHeight = 60.dp,
      )
      val off = f.phantomOff == true
      ListRow(
        "停用子进程限制", "不然可能在后台被关掉，也用不了快速模式", if (off) "已停用" else null, icon = Ic.ShieldCheck,
        valueColor = p.green, minHeight = 60.dp, divider = false,
        trailing = if (off) null else ({ PillButton("去设置", { AppState.host.openDevSettings() }, kind = PillKind.Outline) }),
      )
    }
  }
}

// ---------------- 插画 ----------------

private fun path(d: String) = PathParser().parsePathString(d).toPath()

/** 画布 200×430：两道山、图标（底色、线色、24 画布的线） */
private val HILLS by lazy {
  listOf(
    0xFF2C7078 to path("M0 238C40 200 70 214 104 236s62 8 96-20V430H0z"),
    0xFF123F4A to path("M0 286C36 262 84 268 116 292s58 14 84 0V430H0z"),
    0xFF0B2A33 to path("M0 352C48 318 92 330 128 350s50 10 72 2V430H0z"),
  )
}
private val APPS by lazy {
  APP_ART.map { Triple(Color(it.first), Color(it.second), path(it.third)) }
}
private val APP_ART = listOf(
  Triple(0xFFF7F4EC, 0xFF123F4A, "M6 5.5h12a2 2 0 0 1 2 2v11a2 2 0 0 1 -2 2h-12a2 2 0 0 1 -2 -2v-11a2 2 0 0 1 2 -2zM4 10h16M8 3.5v4M16 3.5v4"),
  Triple(0xFFF6CD92, 0xFF3B2A0E, "M5.5 4.5h13a2 2 0 0 1 2 2v11a2 2 0 0 1 -2 2h-13a2 2 0 0 1 -2 -2v-11a2 2 0 0 1 2 -2zM4 17l 5-5 4 4 2.5-2.5 4.5 4M14.2 9a1.3 1.3 0 1 0 2.6 0a1.3 1.3 0 1 0 -2.6 0"),
  Triple(0xFFE7937A, 0xFF3A150B, "M9 18V5.5l10-2V16M4.0 18a2.5 2.5 0 1 0 5.0 0a2.5 2.5 0 1 0 -5.0 0M14.0 16a2.5 2.5 0 1 0 5.0 0a2.5 2.5 0 1 0 -5.0 0"),
  Triple(0xFFC9D3D6, 0xFF1B2B31, "M9.2 12a2.8 2.8 0 1 0 5.6 0a2.8 2.8 0 1 0 -5.6 0M10.44 5.49L10.63 2.80L13.37 2.80L13.56 5.49L15.50 6.29L17.53 4.52L19.48 6.47L17.71 8.50L18.51 10.44L21.20 10.63L21.20 13.37L18.51 13.56L17.71 15.50L19.48 17.53L17.53 19.48L15.50 17.71L13.56 18.51L13.37 21.20L10.63 21.20L10.44 18.51L8.50 17.71L6.47 19.48L4.52 17.53L6.29 15.50L5.49 13.56L2.80 13.37L2.80 10.63L5.49 10.44L6.29 8.50L4.52 6.47L6.47 4.52L8.50 6.29z"),
  Triple(0xFF8FD6B4, 0xFF0B3524, "M5 4h4l1.5 4.5-2 1.5a11 11 0 0 0 5.5 5.5l1.5-2L20 15v4a1.5 1.5 0 0 1-1.5 1.5C10.5 20 4 13.5 3.5 5.5A1.5 1.5 0 0 1 5 4z"),
  Triple(0xFFF7F4EC, 0xFF123F4A, "M4 5.5h16v11H10l-4 3.5v-3.5H4z"),
  Triple(0xFF9CCBEA, 0xFF0E2E45, "M3.5 12a8.5 8.5 0 1 0 17.0 0a8.5 8.5 0 1 0 -17.0 0M3.5 12h17M12 3.5c5 5.5 5 11.5 0 17M12 3.5c-5 5.5-5 11.5 0 17"),
  Triple(0xFFC9D3D6, 0xFF1B2B31, "M4.5 7.5h3l1.5-2.5h6l1.5 2.5h3a1.5 1.5 0 0 1 1.5 1.5v8.5a1.5 1.5 0 0 1-1.5 1.5h-15A1.5 1.5 0 0 1 3 17.5V9a1.5 1.5 0 0 1 1.5-1.5zM8.7 13a3.3 3.3 0 1 0 6.6 0a3.3 3.3 0 1 0 -6.6 0"),
)

/** 你的手机（160×304 的轮廓）里开着一台虚拟手机。纯装饰，读屏跳过，不跟字号变 */
@Composable
private fun PhoneInPhone() {
  val p = LocalPal.current
  val outer = RoundedCornerShape(28.dp)
  Box(Modifier.size(160.dp, 304.dp).clip(outer).background(p.tonal).border(3.dp, p.frame, outer).clearAndSetSemantics {}, contentAlignment = Alignment.Center) {
    val u = 112.dp / 216
    Box(Modifier.size(112.dp, u * 446).clip(RoundedCornerShape(u * 36)).background(p.thumbBg)) {
      Box(Modifier.fillMaxSize().padding(u * 8).clip(RoundedCornerShape(u * 28))) {
        Canvas(Modifier.fillMaxSize()) {
          val k = size.width / 200f
          drawRect(Color(0xFF1B5560))
          drawCircle(Color(0xFFF6CD92), 33 * k, Offset(142 * k, 172 * k))
          scale(k, k, Offset.Zero) { for ((c, h) in HILLS) drawPath(h, Color(c)) }
          APPS.forEachIndexed { i, (bg, fg, art) ->
            val x = 17f + 43.3f * (i % 4)
            val y = if (i < 4) 290f else 364f
            withTransform({ scale(k, k, Offset.Zero); translate(x, y) }) {
              drawRoundRect(bg, size = Size(36f, 36f), cornerRadius = CornerRadius(11f))
              translate(8f, 8f) { scale(0.8333f, 0.8333f, Offset.Zero) { drawPath(art, fg, style = Stroke(1.9f, cap = StrokeCap.Round, join = StrokeJoin.Round)) } }
            }
          }
          drawRoundRect(Color.White, Offset(74 * k, 417 * k), Size(52 * k, 3 * k), CornerRadius(1.5f * k))
        }
        val d = LocalDensity.current
        fun st(size: Int, w: FontWeight) = with(d) { TextStyle(color = Color.White, fontSize = (u * size).toSp(), fontWeight = w) }
        BasicText("10:24", Modifier.offset(u * 18, u * 16), style = st(42, FontWeight.Medium))
        BasicText("12月25日 周五", Modifier.offset(u * 20, u * 68), style = st(13, FontWeight.Normal))
      }
    }
  }
}
