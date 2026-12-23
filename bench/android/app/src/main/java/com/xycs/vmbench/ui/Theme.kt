package com.xycs.vmbench

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.darkColorScheme
import top.yukonga.miuix.kmp.theme.lightColorScheme

// ---------------- 配色（样稿 §1.1：深色是基准，浅色来自 HomeLight，标「推算」的是照深色推出来的） ----------------

/** 主题色：名字、设置里的色块、深浅两套各四个颜色（强调色 / 压在它上面的字 / 淡底 / 强调字）。对比度由 AccentTest 盯着 */
class AccentColors(val name: String, val swatch: Long, val dark: LongArray, val light: LongArray)

val ACCENTS = listOf(
  AccentColors("紫", 0xFF9B8CFF, longArrayOf(0xFF9B8CFF, 0xFF0B0C0F, 0xFF221F3A, 0xFFB4A9FF), longArrayOf(0xFF5B47E0, 0xFFFFFFFF, 0xFFECE9FF, 0xFF4B38D1)),
  AccentColors("薄荷绿", 0xFF4ADE9B, longArrayOf(0xFF4ADE9B, 0xFF0B0C0F, 0xFF12291F, 0xFF7BE8B6), longArrayOf(0xFF0E7A4B, 0xFFFFFFFF, 0xFFDDF5E9, 0xFF0B6B41)),
  AccentColors("琥珀", 0xFFFFB84D, longArrayOf(0xFFFFB84D, 0xFF0B0C0F, 0xFF2E2412, 0xFFFFC971), longArrayOf(0xFF8F5600, 0xFFFFFFFF, 0xFFFFF1D6, 0xFF7C4A00)),
  AccentColors("蓝", 0xFF6C9BFF, longArrayOf(0xFF6C9BFF, 0xFF0B0C0F, 0xFF18233F, 0xFF9DBDFF), longArrayOf(0xFF2B62D9, 0xFFFFFFFF, 0xFFE3ECFF, 0xFF2253BF)),
)

/** 选的主题色（ACCENTS 的下标，存在 prefs 的 accent；VmActivity.onCreate 里读进来） */
object AccentState {
  var index by mutableIntStateOf(0)
    private set

  fun load(i: Int) {
    index = i.coerceIn(0, ACCENTS.lastIndex)
  }

  fun set(i: Int) {
    load(i)
    store.prefs().edit().putInt("accent", index).apply()
  }
}

class Pal(val dark: Boolean, accentIdx: Int = 0) {
  private fun c(d: Long, l: Long) = Color(if (dark) d else l)
  private val ac = ACCENTS[accentIdx].let { if (dark) it.dark else it.light }

  val bg = c(0xFF0B0C0F, 0xFFF3F3F6)
  val card = c(0xFF15171C, 0xFFFFFFFF)
  /** 卡里的块、分段条底、次要按钮（样稿 surfaceHi） */
  val card2 = c(0xFF1E2128, 0xFFF0F0F4)
  val border = c(0xFF2B2F38, 0xFFE2E3E8)
  val divider = c(0xFF23262D, 0xFFE2E3E8)
  val dashed = c(0xFF3A3F4A, 0xFFC9CBD3)
  val text = c(0xFFF2F3F5, 0xFF121318)
  val text2 = c(0xFFA4AAB6, 0xFF5B606C)
  val text3 = c(0xFF8A909C, 0xFF7A808C)
  val accent = Color(ac[0])
  val onAccent = Color(ac[1])
  /** 强调色的淡底（徽章、图标块、模式标签） */
  val accentSoft = Color(ac[2])
  val accentText = Color(ac[3])
  val success = c(0xFF4ADE9B, 0xFF137A4B)
  val successBg = c(0xFF10291F, 0xFFDDF5E9)
  val successHalo = c(0xFF1A4733, 0xFFB9EBD2)
  val danger = c(0xFFFF8A8A, 0xFFC43B3B)
  val dangerBg = c(0xFF331A1C, 0xFFFDE8E8)
  val dangerBorder = Color(0xFF4A2529)
  val warn = c(0xFFFFB84D, 0xFF9A5B00)  // 浅色推算
  val warnBg = c(0xFF2E2412, 0xFFFFF1D6)  // 浅色推算
  val warnHalo = c(0xFF4A3816, 0xFFF3D9A0)  // 浅色推算
  val warnBorder = c(0xFF4A3A1E, 0xFFE7C57A)  // 浅色推算
  /** 终端 / 内核参数输入框 */
  val console = c(0xFF08090B, 0xFFF0F0F4)  // 浅色推算
  val consoleBorder = c(0xFF1A1C22, 0xFFE2E3E8)
  val consoleText = c(0xFFD5DAE3, 0xFF1A1C22)  // 浅色推算
  val navBg = c(0xFF1A1C22, 0xFFFFFFFF)
  /** 虚拟手机缩略图：两个主题都是深底 */
  val thumbBg = Color(0xFF10131A)
  val thumbBorder = c(0xFF2B2F38, 0xFF1E2128)
  /** 进度条底、滑块底 */
  val track = c(0xFF2B2F38, 0xFFE2E3E8)
  val switchOff = c(0xFF2B2F38, 0xFFD5D7DE)
  val switchOffThumb = c(0xFF8A909C, 0xFFFFFFFF)
  val switchDisabledThumb = c(0xFF4A4F5A, 0xFFC9CBD3)
  val scrim = Color(0x80000000)

  // ---- 旧控件还在用的名字（LegacyUi 里的老页面照旧编译，颜色跟着新配色走） ----
  val primary get() = accent
  val primaryText get() = accentText
  val primarySoft get() = accentSoft
  val btn2 get() = card2
  val dangerSoft get() = dangerBg
  val green get() = success
  val greenSoft get() = successBg
  val orange get() = warn
  val orangeSoft get() = warnBg
  val line get() = divider
  val term get() = console
  val termText get() = consoleText
}

val LocalPal = staticCompositionLocalOf { Pal(true) }

private val PALS = HashMap<Int, Pal>()

/** 现在选的主题色的配色（每种只建一份）；不分主题、永远用深色的地方写 palOf(true) */
fun palOf(dark: Boolean): Pal {
  val i = AccentState.index
  return PALS.getOrPut(i * 2 + if (dark) 1 else 0) { Pal(dark, i) }
}

@Composable
fun AppTheme(dark: Boolean, content: @Composable () -> Unit) {
  val pal = palOf(dark)
  // 旧页面里的 miuix 控件（下拉、滑块、输入框）跟着换成我们的色；新组件不用 miuix，不受影响
  val colors = remember(pal) {
    if (dark) darkColorScheme(
      primary = pal.accent, onPrimary = pal.onAccent, primaryVariant = pal.accent, onPrimaryVariant = pal.accentText,
      background = pal.card, onBackground = pal.text, onBackgroundVariant = pal.text2,
      surface = pal.bg, onSurface = pal.text, surfaceVariant = pal.card, surfaceContainer = pal.card,
      surfaceContainerHigh = pal.card2, surfaceContainerHighest = pal.card2, outline = pal.border, dividerLine = pal.divider,
      secondary = pal.card2, secondaryVariant = pal.card2, secondaryContainer = pal.card2, sliderKeyPointForeground = pal.accent,
    ) else lightColorScheme(
      primary = pal.accent, onPrimary = pal.onAccent, primaryVariant = pal.accent, onPrimaryVariant = pal.accentText,
      background = pal.card, onBackground = pal.text, onBackgroundVariant = pal.text2,
      surface = pal.bg, onSurface = pal.text, surfaceVariant = pal.card, surfaceContainer = pal.card,
      surfaceContainerHigh = pal.card2, surfaceContainerHighest = pal.card2, outline = pal.border, dividerLine = pal.divider,
      secondary = pal.card2, secondaryVariant = pal.card2, secondaryContainer = pal.card2, sliderKeyPointForeground = pal.accent,
    )
  }
  MiuixTheme(colors = colors) {
    CompositionLocalProvider(LocalPal provides pal) { content() }
  }
}

/** 圆角和间距（样稿 §1.3） */
object Dim {
  val R32 = 32.dp
  val R28 = 28.dp
  val R24 = 24.dp
  val R22 = 22.dp
  val R20 = 20.dp
  val R18 = 18.dp
  val R16 = 16.dp
  val R14 = 14.dp
  val R10 = 10.dp
  /** 卡片离屏幕边 */
  val Gutter = 12.dp
  /** 小标题、正文离屏幕边 */
  val TextGutter = 20.dp
  val Pill = 54.dp
  val Touch = 44.dp
}

/** 数字、时间、代码用等宽（样稿 JetBrains Mono → 系统等宽） */
val Mono = FontFamily.Monospace

enum class Tone { Neutral, Accent, Success, Warn, Danger }

fun Tone.fg(p: Pal): Color = when (this) {
  Tone.Neutral -> p.text2
  Tone.Accent -> p.accentText
  Tone.Success -> p.success
  Tone.Warn -> p.warn
  Tone.Danger -> p.danger
}

fun Tone.bg(p: Pal): Color = when (this) {
  Tone.Neutral -> p.card2
  Tone.Accent -> p.accentSoft
  Tone.Success -> p.successBg
  Tone.Warn -> p.warnBg
  Tone.Danger -> p.dangerBg
}

/** 系统「移除动画」打开（动画时长倍率 0）时，脉冲 / 闪烁都改成静态 */
@Composable
fun rememberReduceMotion(): Boolean {
  val ctx = LocalContext.current
  return remember(ctx) {
    try {
      android.provider.Settings.Global.getFloat(ctx.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    } catch (e: Exception) {  // 读不到就当没关动画
      false
    }
  }
}
