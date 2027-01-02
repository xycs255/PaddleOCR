package com.xycs.vmbench

import android.os.Build
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.awaitCancellation

// 关于（样稿 GAbout）：排法和会动的彩色底照 miuix 示例的关于页（BgEffect.kt 是抄来的），往上滚时图标、名字、版本依次淡掉，底色也跟着淡。
// 开源许可、第三方组件：写的是 APK 里真带着的，换了版本、加了库这里也要改。许可证全文在 assets/licenses。

/** 源代码在哪 */
private const val SOURCE_URL = "https://github.com/xycs255/paddleocr"

/** 名字的大小（miuix 示例里就是 35） */
private val NAME = Ts(35, 46, FontWeight.Bold)

@Composable
fun AboutScreen() {
  val p = LocalPal.current
  val state = rememberLazyListState()
  val version = rememberOff("") { versionText() }
  val gone = remember(state) { { logoGone(state) } }
  val past by remember(state) { derivedStateOf { logoGone(state) >= 1f } }
  Box(Modifier.fillMaxSize()) {
    AboutBack(p) { 1f - gone() }
    CompositionLocalProvider(LocalAurora provides true) {
      SubPage(stringResource(R.string.setting_about), who = if (past) stringResource(R.string.setting_about) else null, listState = state, head = false) {
        item(LOGO) { Logo(version, gone) }
        item("use") {
          GlassGroup {
            GlassRow(stringResource(R.string.setting_help), onClick = { AppState.go(Route.Help) })
            GlassRow(stringResource(R.string.setting_source), value = "GitHub", onClick = { AppState.host.openUrl(SOURCE_URL) })
          }
        }
        item("law") {
          GlassGroup {
            GlassRow(stringResource(R.string.setting_licenses), onClick = { AppState.go(Route.Licenses) })
            GlassRow(stringResource(R.string.setting_parts), value = stringResource(R.string.setting_parts_value), onClick = { AppState.go(Route.ThirdParty) })
          }
        }
        item("phone") {
          GlassGroup {
            GlassRow(stringResource(R.string.setting_phone), value = Build.MODEL + " · Android " + Build.VERSION.RELEASE, arrow = false, onClick = {
              AppState.alert(Words.get(R.string.setting_phone), Words.get(R.string.setting_phone_more, Build.MANUFACTURER, Build.MODEL, Build.VERSION.RELEASE, Build.VERSION.SDK_INT.toString(), Build.HARDWARE, version))
            })
          }
        }
      }
    }
  }
}

/** 版本号：v180 */
internal fun versionText(): String = engine.version().let { if (it.startsWith("v")) it else "v$it" }

private const val LOGO = "logo"

/** 图标那一项滚走了多少：0 = 还在原处，1 = 全上去了。在画的时候读，不重组 */
private fun logoGone(state: LazyListState): Float {
  if (state.firstVisibleItemIndex > 0) return 1f
  val h = state.layoutInfo.visibleItemsInfo.firstOrNull { it.key == LOGO }?.size ?: return 0f
  return if (h <= 0) 0f else (state.firstVisibleItemScrollOffset / (h * 0.8f)).coerceIn(0f, 1f)
}

/** 到 from 开始淡、到 to 没了（数照 miuix 示例） */
private fun Modifier.leave(gone: () -> Float, from: Float, to: Float) = graphicsLayer {
  val g = ((gone() - from) / (to - from)).coerceIn(0f, 1f)
  alpha = 1f - g
  scaleX = 1f - g * 0.05f
  scaleY = scaleX
}

@Composable
private fun Logo(version: String, gone: () -> Float) {
  val p = LocalPal.current
  val low = LocalConfiguration.current.screenHeightDp < 480
  Column(Modifier.fillMaxWidth().padding(top = if (low) 8.dp else 62.dp, bottom = if (low) 12.dp else 80.dp), horizontalAlignment = Alignment.CenterHorizontally) {
    val say = stringResource(R.string.setting_about_logo)
    Box(Modifier.leave(gone, 0.35f, 0.5f).semantics { contentDescription = say }) { AppMark(88.dp) }
    Spacer(Modifier.height(14.dp))
    Txt(
      stringResource(R.string.setting_about_name), NAME, if (p.dark) Color.White.copy(alpha = 0.78f) else Color(0xB8262A60), Modifier.leave(gone, 0.2f, 0.35f).semantics { heading() },
      align = TextAlign.Center,
    )
    Spacer(Modifier.height(4.dp))
    Txt(version, Ty.Value, p.grey, Modifier.leave(gone, 0.05f, 0.2f))
  }
}

/**
 * 彩色底。只有这一页在最上面、App 在前台、没缩成小窗、没关系统动画时才动；安卓 13 以下、软件画的时候是静止的渐变。
 */
@Composable
private fun AboutBack(p: Pal, alpha: () -> Float) {
  if (!canBlur()) {
    StillBack(p.dark)
    return
  }
  var front by remember { mutableStateOf(false) }
  val life = LocalLifecycleOwner.current.lifecycle
  LaunchedEffect(life) {
    life.repeatOnLifecycle(Lifecycle.State.RESUMED) {
      front = true
      try {
        awaitCancellation()
      } finally {
        front = false
      }
    }
  }
  val still = rememberReduceMotion()
  val play by remember(still) { derivedStateOf { front && !still && !AppState.inPip && AppState.top == Route.About } }
  val wide = LocalConfiguration.current.let { it.screenWidthDp > it.screenHeightDp || it.screenWidthDp >= 600 }
  BgEffect(play, p.dark, wide, p.bg, alpha = alpha)
}

/** 静止的渐变：四角各一团颜色（样稿） */
@Composable
private fun StillBack(dark: Boolean) {
  val base = if (dark) Color(0xFF080A16) else Color(0xFFF3EEFB)
  val spots = remember(dark) {
    if (dark) listOf(Color(0x9E2434D6), Color(0x947634BE), Color(0x800A6EBE), Color(0x807A3096)) else listOf(Color(0xFFA9BEFF), Color(0xFFFFD9E8), Color(0xFFF7C3D8), Color(0xFFB9C4FF))
  }
  Canvas(Modifier.fillMaxSize()) {
    drawRect(base)
    val r = minOf(size.width, size.height) * 0.98f
    for ((i, c) in spots.withIndex()) {
      val at = Offset(size.width * listOf(0.18f, 0.88f, 0.12f, 0.92f)[i], size.height * listOf(0.12f, 0.14f, 0.86f, 0.9f)[i])
      drawRect(Brush.radialGradient(listOf(c, c.copy(alpha = 0f)), at, r))
    }
  }
}

// ---------------- 开源许可、第三方组件 ----------------

/** file 是 assets/licenses 里的哪一份 */
private class Law(val name: String, val file: String)

private val GPL2 = Law("GPL-2.0", "gpl-2.0.txt")
private val GPL3 = Law("GPL-3.0", "gpl-3.0.txt")
private val LGPL = Law("LGPL-2.1", "lgpl-2.1.txt")
private val APACHE = Law("Apache-2.0", "apache-2.0.txt")
private val MIT = Law("MIT", "mit.txt")
private val BSD0 = Law("0BSD", "0bsd.txt")

/** 第三方组件的一行。law.name 写在右边；两种许可证的各写一行 */
private class Lib(val name: String, val version: String, val law: Law)

private val LIBS = listOf(
  R.string.setting_pt_ui to listOf(
    Lib("miuix", "0.9.5-rc08", APACHE),
    Lib("Jetpack Compose", "1.13.0", APACHE),
    Lib("AndroidX", "Activity 1.13.1", APACHE),
    Lib("Kotlin", "2.5.0", APACHE),
    Lib("MaterialKolor", "6.1.0", MIT),
    Lib("Material Color Utilities", "6.1.0", APACHE),
  ),
  R.string.setting_pt_kernel to listOf(
    Lib("Linux", "7.2-rc4 · um-arm64", GPL2),
    Lib("KernelSU", "3.3.2", GPL2),
    Lib("KernelSU ksuinit", "3.3.2", GPL3),
    Lib("SukiSU Nova", "5a84fe4", GPL2),
    Lib("SukiSU Nova ksuinit", "5a84fe4", GPL3),
    Lib("KernelPatch", "SukiSU · 1c5b608", GPL2),
    Lib("BusyBox", "1.36.1", GPL2),
  ),
  R.string.setting_pt_gfx to listOf(
    Lib("Mesa Turnip", "26.2.8", MIT),
    Lib("gfxstream", "95b2b38", APACHE),
    Lib("GLM, stb, libdrm, RenderDoc API", "gfxstream", Law("MIT", "gfxstream.txt")),
  ),
  R.string.setting_pt_net to listOf(
    Lib("gvisor-tap-vsock", "3711fba", APACHE),
    Lib("gVisor", "3b87f09", APACHE),
    Lib("tcpproxy, btree", "c159a60, 1.1.2", APACHE),
    Lib("Go", "1.26.3", Law("BSD", "network.txt")),
    Lib("gopacket, dhcp, dns, lz4, uio", "1.1.19, ddd8a41, 1.1.73, 4.1.14, d2acac8", Law("BSD", "network.txt")),
    Lib("logrus, socket, vsock", "1.10.2, 0.8.0, 1.4.0", Law("MIT", "network.txt")),
  ),
  R.string.setting_pt_zip to listOf(
    Lib("XZ for Java", "1.10", BSD0),
    Lib("Apache Commons", "Compress 1.27.1", APACHE),
    Lib("Brotli", "0.1.2", Law("MIT", "brotli.txt")),
  ),
  R.string.setting_pt_other to listOf(
    Lib("LLVM libc++", "NDK 30", Law("Apache-2.0", "apache-2.0.txt")),
    Lib("GNU C Library", "2.39", LGPL),
  ),
)

@Composable
private fun LawRow(title: String, sub: String?, law: Law) = GlassRow(title, sub = sub, value = law.name, onClick = { AppState.go(Route.LicenseText(law.file)) })

/** 这个项目里各部分现在是什么许可证 */
@Composable
fun LicensesScreen() {
  SubPage(stringResource(R.string.setting_licenses)) {
    item("parts") {
      GlassGroup {
        val linux = stringResource(R.string.setting_lic_kernel_sub)
        LawRow(stringResource(R.string.setting_lic_kernel), linux, GPL2)
        LawRow(stringResource(R.string.setting_lic_ksu), "KernelSU, SukiSU Nova", GPL2)
        LawRow(stringResource(R.string.setting_lic_ksuinit), "KernelSU, SukiSU Nova", GPL3)
        LawRow(stringResource(R.string.setting_lic_kp), stringResource(R.string.setting_lic_from, "SukiSU KernelPatch"), GPL2)
        LawRow(stringResource(R.string.setting_lic_gpu), stringResource(R.string.setting_lic_from, "Mesa"), MIT)
        LawRow(stringResource(R.string.setting_lic_gfx), stringResource(R.string.setting_lic_from, "gfxstream"), APACHE)
        LawRow(stringResource(R.string.setting_lic_about), stringResource(R.string.setting_lic_from, "miuix"), APACHE)
      }
    }
    item("note") { NoteText(stringResource(R.string.setting_lic_note)) }
  }
}

@Composable
fun ThirdPartyScreen() {
  SubPage(stringResource(R.string.setting_parts)) {
    for ((name, libs) in LIBS) {
      item("t-$name") { GroupLabel(stringResource(name)) }
      item("g-$name") { GlassGroup { for (l in libs) LawRow(l.name, l.version, l.law) } }
    }
  }
}

/** 一份许可证的全文：一段一项，长的也不卡 */
@Composable
fun LicenseTextScreen(file: String) {
  val p = LocalPal.current
  val text = rememberOff<List<String>?>(null, file) {
    try {
      store.ctx.assets.open("licenses/$file").bufferedReader().use { it.readText() }.split(Regex("\n[ \t]*\n")).map { it.trim('\n') }.filter { it.isNotBlank() }
    } catch (e: java.io.IOException) {
      emptyList()
    }
  }
  SubPage(stringResource(R.string.setting_lic_texts)) {
    if (text != null && text.isEmpty()) item("none") { NoteText(stringResource(R.string.setting_lic_fail)) }
    items(text ?: emptyList()) { Txt(it.lines().joinToString(" ") { l -> l.trim() }, Ty.Value, p.ink, Modifier.padding(horizontal = 8.dp)) }
  }
}
