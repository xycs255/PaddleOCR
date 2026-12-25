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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.darkColorScheme
import top.yukonga.miuix.kmp.theme.lightColorScheme

// ---------------- 配色（v147 样稿第 2 节；浅色、深色各一套） ----------------
// 琥珀色（amber）只表示「正在用」「已经给出去」。警告、推荐、装饰都不用它。

/** 主题色：名字、设置里的色块（浅色那个），深浅两套各四个颜色（强调色 / 压在它上面的字 / 淡底 / 强调字）。对比度由 JourneyTest.everyAccentIsReadable 盯着 */
class AccentColors(val name: String, val swatch: Long, val dark: LongArray, val light: LongArray)

val ACCENTS = listOf(
  AccentColors("紫", 0xFF5B47E0, longArrayOf(0xFF9B8CFF, 0xFF15171C, 0xFF2A2548, 0xFFB3A8FF), longArrayOf(0xFF5B47E0, 0xFFFFFFFF, 0xFFE7E3FB, 0xFF4B38D1)),
  AccentColors("蓝", 0xFF1F66D1, longArrayOf(0xFF7FB0FF, 0xFF15171C, 0xFF1C2C4A, 0xFFA3C6FF), longArrayOf(0xFF1F66D1, 0xFFFFFFFF, 0xFFDCE8FB, 0xFF1A57B5)),
  AccentColors("青", 0xFF0B7A75, longArrayOf(0xFF4FC7BE, 0xFF15171C, 0xFF12332F, 0xFF83DCD5), longArrayOf(0xFF0B7A75, 0xFFFFFFFF, 0xFFD6EFED, 0xFF096560)),
  AccentColors("玫红", 0xFFB8326E, longArrayOf(0xFFFF8FBB, 0xFF15171C, 0xFF43203A, 0xFFFFB0CF), longArrayOf(0xFFB8326E, 0xFFFFFFFF, 0xFFFAE0EB, 0xFFA12A60)),
)

/** 选的主题色（ACCENTS 的下标，存在 prefs 的 accentColor；VmActivity.onCreate 里读进来） */
object AccentState {
  var index by mutableIntStateOf(0)
    private set

  fun load(i: Int) {
    index = i.coerceIn(0, ACCENTS.lastIndex)
  }

  fun set(i: Int) {
    load(i)
    store.prefs().edit().putInt("accentColor", index).apply()
  }

  /** 存着的那个。v146 及以前存在 accent 里，是紫、薄荷绿、琥珀、蓝：琥珀现在专门表示「正在用」，回到默认的紫 */
  fun saved(prefs: android.content.SharedPreferences): Int =
    if (prefs.contains("accentColor")) prefs.getInt("accentColor", 0) else when (prefs.getInt("accent", 0)) {
      1 -> 2
      3 -> 1
      else -> 0
    }
}

class Pal(val dark: Boolean, accentIdx: Int = 0) {
  private fun c(d: Long, l: Long) = Color(if (dark) d else l)
  private val ac = ACCENTS[accentIdx].let { if (dark) it.dark else it.light }

  // ---- 样稿里的颜色，新页面用这些名字 ----
  /** 页面底色 */
  val bg = c(0xFF0B0C0F, 0xFFF3F3F6)
  /** 卡片、底部导航、对话框 */
  val surface = c(0xFF15171C, 0xFFFFFFFF)
  /** 灰按钮、选项底、图标圆 */
  val tonal = c(0xFF24272F, 0xFFE6E6EC)
  /** 分隔线 */
  val line = c(0xFF2A2D35, 0xFFDCDCE3)
  /** 正文 */
  val ink = c(0xFFF2F3F5, 0xFF15171C)
  /** 次要文字 */
  val grey = c(0xFFA3A8B3, 0xFF565B66)
  /** 描边按钮、关着的开关 */
  val edge = grey
  /** 主按钮、选中的边框、开着的开关、进度（跟着主题色变，默认紫） */
  val violet = Color(ac[0])
  val onViolet = Color(ac[1])
  /** 导航当前项的底 */
  val violetWash = Color(ac[2])
  /** 文字链接、选中的字 */
  val violetText = Color(ac[3])
  /** 选中选项的底 */
  val selected = if (dark) violetWash else Color.White
  /** 运行中、够用、做完的步骤 */
  val green = c(0xFF5ED6A0, 0xFF0B6B45)
  /** 关机、删除、清空、失败 */
  val red = c(0xFFFF8A80, 0xFFB3261E)
  /** 手机图的边框 */
  val frame = c(0xFF4A4F5C, 0xFF10131A)
  /** 正在用、已经给出去。只有这个意思 */
  val amber = Color(0xFFFFC456)
  val onAmber = Color(0xFF2B1C00)
  /** 对话框和工具面板后面 */
  val scrim = Color(0x800B0C0F)

  // ---- 以前的名字：还没换的页面照旧编译，颜色跟着上面走 ----
  val card get() = surface
  val card2 get() = tonal
  val border get() = line
  val divider get() = line
  val dashed get() = edge
  val text get() = ink
  val text2 get() = grey
  val text3 get() = grey
  val accent get() = violet
  val onAccent get() = onViolet
  val accentSoft get() = violetWash
  val accentText get() = violetText
  val success get() = green
  val successBg get() = tonal
  val successHalo get() = tonal
  val danger get() = red
  val dangerBg get() = tonal
  val dangerBorder get() = red
  /** 以前警告是橙色的；现在警告用正文色加图标，会删东西的才用 red */
  val warn get() = ink
  val warnBg get() = tonal
  val warnHalo get() = tonal
  val warnBorder get() = line
  /** 终端 / 内核参数输入框 */
  val console = c(0xFF08090B, 0xFFE9E9EF)
  val consoleBorder get() = line
  val consoleText get() = ink
  val navBg get() = surface
  /** 手机图里黑着的屏幕：两个主题都是深底 */
  val thumbBg = Color(0xFF10131A)
  /** 黑屏上的图标（不跟主题） */
  val onScreen = Color(0xFF8A90A0)
  val thumbBorder get() = frame
  /** 进度条底、滑块底 */
  val track get() = tonal

  // ---- 更早的名字（LegacyUi 里的老页面） ----
  val primary get() = violet
  val primaryText get() = violetText
  val primarySoft get() = violetWash
  val btn2 get() = tonal
  val dangerSoft get() = tonal
  val greenSoft get() = tonal
  val orange get() = ink
  val orangeSoft get() = tonal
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

/** 圆角、间距、尺寸（v147 样稿第 4 节）。间距只用 4、8、10、12、16、20、22、24、26、28 */
object Dim {
  /** 页面左右 */
  val Edge = 20.dp
  /** 有底部按钮的页面，底下留的（另加系统导航条） */
  val Bottom = 24.dp

  /** 主按钮高 56 / 灰按钮高 48 / 描边按钮和文字链接高 44；圆角都是一半 */
  val ButtonBig = 56.dp
  val Button = 48.dp
  val ButtonSmall = 44.dp
  val Touch = 44.dp

  /** 圆角：对话框、底部面板 / 卡片、提示条 / 选项组的底 / 选项 / 琥珀字块 */
  val RDialog = 28.dp
  val RCard = 20.dp
  val RGroup = 16.dp
  val ROption = 12.dp
  val RAmber = 10.dp

  /** 图标：列表和小标题 / 按钮和工具 / 圆底里 / 链接箭头；图标到文字 */
  val IconRow = 22.dp
  val IconButton = 24.dp
  val IconDisc = 20.dp
  val IconLink = 18.dp
  val IconGap = 16.dp

  // ---- 以前的名字：还没换的页面用。卡片圆角一律按 RCard 画（AppCard 里收住） ----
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
  val Gutter = Edge
  /** 小标题、正文离屏幕边 */
  val TextGutter = Edge
  val Pill = ButtonBig
}

/** 一种字：字号 / 行高（sp）/ 字重。用 [Txt] 画 */
class Ts(val size: Int, val line: Int, val weight: FontWeight)

/** 字（v147 样稿第 3 节）。最小 12；系统字体，数字等宽 */
object Ty {
  /** 首页那句话、开机和失败的那句话 */
  val Say = Ts(32, 44, FontWeight.Bold)
  /** 手机名：这台的页面 / 首页 */
  val PhoneName = Ts(28, 36, FontWeight.Bold)
  val HomeName = Ts(24, 34, FontWeight.Bold)
  /** 页面标题、对话框标题 */
  val Title = Ts(20, 26, FontWeight.SemiBold)
  val DialogTitle = Ts(20, 28, FontWeight.SemiBold)
  /** 正在读取条的主句 */
  val Bar = Ts(17, 24, FontWeight.Bold)
  /** 分组标题、主按钮（56 高）、卡片标题 */
  val Section = Ts(17, 24, FontWeight.SemiBold)
  /** 说明块的标题 */
  val Note = Ts(16, 24, FontWeight.SemiBold)
  /** 列表行 */
  val Row = Ts(16, 24, FontWeight.Medium)
  /** 其他按钮、权限的值、选中的选项名；没选中的选项名用 Option */
  val Button = Ts(15, 22, FontWeight.SemiBold)
  val Option = Ts(15, 22, FontWeight.Medium)
  /** 说明文字 */
  val Body = Ts(14, 22, FontWeight.Normal)
  /** 列表右边的值；状态和文字链接用 Link */
  val Value = Ts(14, 20, FontWeight.Normal)
  val Link = Ts(14, 20, FontWeight.SemiBold)
  /** 副标题、工具名、标签（18 行高）；多行小字用 Small */
  val Sub = Ts(13, 18, FontWeight.Normal)
  val Small = Ts(13, 20, FontWeight.Normal)
  /** 选项的说明 / 底部导航、小标签 */
  val Tiny = Ts(12, 18, FontWeight.Normal)
  val Tab = Ts(12, 16, FontWeight.Normal)
  val Tag = Ts(12, 20, FontWeight.SemiBold)
}

/** 日志、命令、代码用等宽字体。普通的数字用系统字体的等宽数字（Txt / T 自带），不用它 */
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
