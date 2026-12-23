package com.xycs.vmbench

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp

// 欢迎（样稿 S06）：第一次打开。插画 + 文案 + 三条卖点 + 「开始前看一下」（都是真实检查）+ 一键创建。
// 没有底部导航；底下的按钮固定在屏幕底，内容可以滚。

/** 插画里的手机屏幕不分主题，永远用深色那一套 */
private val Dk: Pal get() = palOf(true)

@Composable
fun WelcomeScreen() {
  val p = LocalPal.current
  // 进来先摆好「一键创建」要用的默认配置
  LaunchedEffect(Unit) { defaultDraft() }
  AppPage(
    header = { WelcomeHeader() },
    bottomBar = {
      Column(
        Modifier.fillMaxWidth().padding(start = Dim.Gutter, end = Dim.Gutter, top = 10.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        LiveTick {
          // 手机剩下的空间连「需要 − 1 GB」都不到就别开始了（和旧页面一样的门槛）
          val needGb = if (store.image.ready()) 2 else 4
          val ok = store.freeBytes() > (needGb.toLong() shl 30) - (1L shl 30) - store.image.downloaded()
          PillButton("一键创建", { Setup.begin(true) }, Modifier.fillMaxWidth(), icon = Ic.Bolt, enabled = ok)
        }
        LinkButton("我有自己的系统镜像（GSI）", {
          AppState.draft.reset(store)
          AppState.go(Route.NewSystem)
          // 已经导入过的直接选；没有就马上去选文件
          val have = store.gsis()
          if (have.isNotEmpty()) AppState.draft.system = VmConfig.gsi(have.last().id())
          else importGsi { AppState.draft.system = VmConfig.gsi(it) }
        }, modifier = Modifier.fillMaxWidth())
      }
    },
  ) {
    item("art") { WelcomeArt() }
    item("copy") {
      Column(Modifier.padding(start = Dim.TextGutter, end = Dim.TextGutter, top = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        T("在手机里再开一台安卓", 28, p.text, FontWeight.Bold, lineHeight = 35, ls = -0.5f)
        T("Google 官方 Android 14 镜像，自带 KernelSU。不用 root。", 15, p.text2, lineHeight = 22)
      }
    }
    item("features") {
      Column(Modifier.padding(start = Dim.TextGutter, end = Dim.TextGutter, top = 18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        FeatureRow(Ic.Phone, p.accentText, "完整安卓 14", "和真手机一样装 App、登账号")
        FeatureRow(Ic.ShieldCheck, p.success, "KernelSU 开机就有", "不用刷机，不用解锁")
        FeatureRow(Ic.Layers, p.warn, "可以导入 GSI", "LineageOS 这类第三方系统也能跑", badge = "Beta")
      }
    }
    item("preflight") { LiveTick { Preflight() } }
  }
}

@Composable
private fun WelcomeHeader() {
  val p = LocalPal.current
  Row(
    Modifier.fillMaxWidth().padding(start = Dim.TextGutter, end = Dim.TextGutter, top = 14.dp, bottom = 16.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    // 应用图标：强调色圆角块里一个手机轮廓
    Box(Modifier.size(34.dp).clip(RoundedCornerShape(11.dp)).background(p.accent), contentAlignment = Alignment.Center) {
      Canvas(Modifier.size(20.dp)) {
        val s = size.width / 24f
        val st = Stroke(2.2f * s, join = StrokeJoin.Round)
        drawRoundRect(p.onAccent, Offset(5f * s, 2.5f * s), Size(14f * s, 19f * s), CornerRadius(3f * s), style = st)
        drawRoundRect(p.onAccent, Offset(8.5f * s, 7f * s), Size(7f * s, 9f * s), CornerRadius(1.5f * s), style = st)
      }
    }
    Spacer(Modifier.width(10.dp))
    T("虚拟安卓", 19, p.text, FontWeight.Bold, ls = -0.2f, maxLines = 1)
  }
}

/** 插画：左边「你的手机」，中间一台手机轮廓，里面套着一块强调色框的「虚拟手机」。纯装饰，读屏跳过 */
@Composable
private fun WelcomeArt() {
  val p = LocalPal.current
  val phone = RoundedCornerShape(26.dp)
  val frame = RoundedCornerShape(16.dp)
  Box(
    Modifier.padding(horizontal = Dim.Gutter).fillMaxWidth().height(240.dp).clip(RoundedCornerShape(Dim.R32)).background(p.card)
      .clearAndSetSemantics { },
  ) {
    // 手机轮廓 132×216
    Box(Modifier.align(Alignment.TopCenter).padding(top = 12.dp).size(132.dp, 216.dp).clip(phone).background(p.thumbBg).border(3.dp, p.thumbBorder, phone).padding(3.dp)) {  // 内容在边框里面（边框是画在上面的）
      Row(
        Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically,
      ) {
        T("12:03", 8, Dk.text3, mono = true, lineHeight = 10)
        Box(Modifier.size(14.dp, 5.dp).clip(RoundedCornerShape(2.dp)).background(Dk.border))
      }
      // 里面的虚拟手机：强调色框 + 一圈淡光
      Box(
        Modifier.align(Alignment.TopStart).offset(21.dp, 30.dp).size(84.dp, 148.dp)
          .drawBehind {
            val g = 5.dp.toPx()
            drawRoundRect(Dk.accentSoft, Offset(-g, -g), Size(size.width + 2 * g, size.height + 2 * g), CornerRadius(21.dp.toPx()))
          }
          .clip(frame).background(Dk.bg).border(2.5.dp, Dk.accent, frame),
      ) {
        T("12:03", 17, Dk.text, FontWeight.Light, align = TextAlign.Center, lineHeight = 22, ls = -0.5f, modifier = Modifier.fillMaxWidth().padding(top = 18.dp))
        T("Android 14", 7, Dk.text2, align = TextAlign.Center, lineHeight = 10, modifier = Modifier.fillMaxWidth().padding(top = 41.dp))
        // 一排排装饰用的小图标（和 Android 里的 App 图标无关，只是色块）
        val cols = listOf(0xFF5B8DEF, 0xFF3FBF8F, 0xFFF2A93B, 0xFFE8E9ED, 0xFF9B8CFF, 0xFFE66D6D, 0xFF4CB5C9, 0xFF6B7280)
        Column(
          Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(start = 9.dp, end = 9.dp, bottom = 24.dp),
          verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
          for (r in 0 until 2) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            for (i in 0 until 4) Box(Modifier.weight(1f).aspectRatio(1f).clip(RoundedCornerShape(4.dp)).background(Color(cols[r * 4 + i])))
          }
        }
        Box(
          Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(start = 9.dp, end = 9.dp, bottom = 8.dp).height(10.dp)
            .clip(RoundedCornerShape(5.dp)).background(Dk.border),
        )
      }
      Box(
        Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(start = 44.dp, end = 44.dp, bottom = 10.dp).height(4.dp)
          .clip(RoundedCornerShape(2.dp)).background(Dk.border),
      )
    }
    // 左右两个说明，各用一条短线连到手机
    Column(Modifier.align(Alignment.TopCenter).offset((-119).dp, 34.dp).width(92.dp), horizontalAlignment = Alignment.End) {
      T("你的手机", 12, p.text2, FontWeight.SemiBold, align = TextAlign.End, maxLines = 1)
      T("不用 root", 11, p.text3, mono = true, align = TextAlign.End, maxLines = 1)
    }
    Box(Modifier.align(Alignment.TopCenter).offset((-62).dp, 43.dp).size(18.dp, 1.dp).background(p.dashed))
    Box(Modifier.align(Alignment.TopCenter).offset(60.dp, 158.dp).size(30.dp, 1.dp).background(p.accent))
    Column(Modifier.align(Alignment.TopCenter).offset(127.dp, 150.dp).width(96.dp)) {
      T("虚拟手机", 12, p.accentText, FontWeight.SemiBold, maxLines = 1)
      T("KernelSU", 11, p.text2, mono = true, maxLines = 1)
    }
  }
}

@Composable
private fun FeatureRow(icon: ImageVector, tint: Color, title: String, sub: String, badge: String? = null) {
  val p = LocalPal.current
  Row(verticalAlignment = Alignment.CenterVertically) {
    Box(Modifier.size(40.dp).clip(RoundedCornerShape(14.dp)).background(p.card), contentAlignment = Alignment.Center) {
      AppIcon(icon, null, tint, 20.dp)
    }
    Spacer(Modifier.width(14.dp))
    Column(Modifier.weight(1f)) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        T(title, 15, p.text, FontWeight.SemiBold, modifier = Modifier.weight(1f, fill = false))
        if (badge != null) {
          Spacer(Modifier.width(6.dp))
          Badge(badge)
        }
      }
      T(sub, 12, p.text2, lineHeight = 17)
    }
  }
}

private fun AnnotatedString.Builder.mono(s: String) = withStyle(SpanStyle(fontFamily = Mono)) { append(s) }

/** 「开始前看一下」：手机存储、Wi-Fi（要下载才看）、子进程限制；右上角数的是真实结果 */
@Composable
private fun Preflight() {
  val p = LocalPal.current
  val needImage = !store.image.ready()
  val needGb = if (needImage) 4 else 2
  val free = store.freeBytes()
  val freeOk = free > (needGb.toLong() shl 30)
  val wifi = onWifi()
  val ph = phantomLimitOff()
  var bad = 0
  if (!freeOk) bad++
  if (needImage && !wifi) bad++
  if (ph != true) bad++
  val total = if (needImage) 3 else 2  // 显示出来的检查条数
  val good = total - bad
  AppCard(
    modifier = Modifier.padding(top = 22.dp), radius = Dim.R28,
    padding = androidx.compose.foundation.layout.PaddingValues(start = 20.dp, end = 20.dp, top = 18.dp, bottom = 8.dp),
  ) {
    Row(verticalAlignment = Alignment.Top) {
      T("开始前看一下", 15, p.text, FontWeight.SemiBold, modifier = Modifier.weight(1f))
      Spacer(Modifier.width(8.dp))
      T(if (bad == 0) "$good 项都好了" else "$good 项好了，$bad 项要处理", 12, p.text3, modifier = Modifier.padding(top = 2.dp))
    }
    Spacer(Modifier.height(6.dp))
    CheckLine(
      freeOk, "手机存储",
      buildAnnotatedString { append("剩余 "); mono(VmStore.sizeText(free)); append("（需要约 "); mono("$needGb GB"); append("）") },
      if (freeOk) "够用" else "不够", divider = true,
    )
    if (needImage) CheckLine(
      wifi, if (wifi) "Wi‑Fi 已连接" else "没连 Wi‑Fi",
      buildAnnotatedString { append("要下载 "); mono("${AndroidImage.ZIP_SIZE / 1000000} MB"); if (!wifi) append("，用流量会很费") },
      if (wifi) "好了" else "要处理", divider = true,
    )
    CheckLine(
      ph == true, "停用子进程限制",
      AnnotatedString(
        when (ph) {
          true -> "已停用，安卓不会因为进程多就把虚拟机关掉"
          false -> "开发者选项里打开它；不打开的话，安卓会在后台把虚拟机关掉"
          null -> "读不到这项设置；没打开的话，安卓会在后台把虚拟机关掉"
        },
      ),
      if (ph == true) "好了" else null, divider = false,
      action = if (ph == true) null else "去打开" to { AppState.host.openDevSettings() },
    )
  }
}

/** 一行检查：左边 28 的圆（好 = 绿色对勾，没好 = 橙色感叹号）、标题 + 说明、右边是结果或一个小按钮 */
@Composable
private fun CheckLine(ok: Boolean, title: String, sub: AnnotatedString, result: String?, divider: Boolean, action: Pair<String, () -> Unit>? = null) {
  val p = LocalPal.current
  val line = p.divider
  Row(
    Modifier.fillMaxWidth().heightIn(min = 56.dp)
      .then(
        if (divider) Modifier.drawBehind { drawLine(line, Offset(0f, size.height - 0.5f), Offset(size.width, size.height - 0.5f), 1.dp.toPx()) } else Modifier,
      )
      .padding(vertical = 12.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Box(Modifier.size(28.dp).clip(CircleShape).background(if (ok) p.successBg else p.warnBg), contentAlignment = Alignment.Center) {
      if (ok) AppIcon(Ic.Check, null, p.success, 15.dp) else AppIcon(Ic.AlertBang, null, p.warn, 15.dp)
    }
    Spacer(Modifier.width(12.dp))
    Column(Modifier.weight(1f)) {
      T(title, 15, p.text)
      TRich(sub, 12, p.text2, Modifier.padding(top = 1.dp), 1.45f)
    }
    if (result != null) {
      Spacer(Modifier.width(10.dp))
      T(result, 12, if (ok) p.success else p.warn, FontWeight.SemiBold, maxLines = 1)
    }
    if (action != null) {
      Spacer(Modifier.width(8.dp))
      ChipButton(action.first, action.second, p.accentText, p.accentSoft)
    }
  }
}
