package com.xycs.vmbench

import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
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

// ---------------- 配色（玻璃样稿，浅色、深色各一套；零件怎么用见 android/docs/ui.md） ----------------
// 橙色（orange）只表示「正在使用位置 / 相机 / 传感器」，红字只用于删除和全部关闭。

/** 主题色：name 是名字（资源 id）、swatch 是设置里的色块；深浅两套各四个颜色（按钮、开关 / 压在它上面的字 / 淡底 / 选中的字）。对比度由 JourneyTest.everyAccentIsReadable 盯着 */
class AccentColors(val name: Int, val swatch: Long, val dark: LongArray, val light: LongArray)

/** 下标存在 prefs 里，次序不能变；设置页按 [ACCENT_ORDER] 摆 */
val ACCENTS = listOf(
  AccentColors(R.string.base_accent_purple, 0xFF7B61F0, longArrayOf(0xFF7B61F0, 0xFFFFFFFF, 0xFF2C2752, 0xFFB7A9FF), longArrayOf(0xFF7B61F0, 0xFFFFFFFF, 0xFFE6E0FD, 0xFF5A41D6)),
  AccentColors(R.string.base_accent_blue, 0xFF3482FF, longArrayOf(0xFF3482FF, 0xFFFFFFFF, 0xFF1D3460, 0xFF8DB8FF), longArrayOf(0xFF3482FF, 0xFFFFFFFF, 0xFFDCE9FF, 0xFF195DCC)),
  AccentColors(R.string.base_accent_teal, 0xFF158F89, longArrayOf(0xFF158F89, 0xFFFFFFFF, 0xFF11383A, 0xFF74D9D2), longArrayOf(0xFF158F89, 0xFFFFFFFF, 0xFFD5F0EE, 0xFF0B6A65)),
  AccentColors(R.string.base_accent_rose, 0xFFD9487F, longArrayOf(0xFFD9487F, 0xFFFFFFFF, 0xFF46203A, 0xFFFF9FC3), longArrayOf(0xFFD9487F, 0xFFFFFFFF, 0xFFFBE0EA, 0xFFB02A60)),
)
const val ACCENT_BLUE = 1
val ACCENT_ORDER = listOf(1, 0, 2, 3)

/** 选的主题色（ACCENTS 的下标，存在 prefs 的 accentColor；VmActivity.onCreate 里读进来） */
object AccentState {
  var index by mutableIntStateOf(ACCENT_BLUE)
    private set

  fun load(i: Int) {
    index = i.coerceIn(0, ACCENTS.lastIndex)
  }

  fun set(i: Int) {
    load(i)
    store.prefs().edit().putInt("accentColor", index).apply()
  }

  /** 存着的那个；没选过的是蓝。v146 及以前存在 accent 里，是紫、薄荷绿、琥珀、蓝：选过薄荷绿、蓝的接着用，别的回到默认 */
  fun saved(prefs: android.content.SharedPreferences): Int =
    if (prefs.contains("accentColor")) prefs.getInt("accentColor", ACCENT_BLUE) else if (prefs.getInt("accent", 0) == 1) 2 else ACCENT_BLUE
}

class Pal(val dark: Boolean, accentIdx: Int = ACCENT_BLUE) {
  private fun c(d: Long, l: Long) = Color(if (dark) d else l)
  private val ac = ACCENTS[accentIdx].let { if (dark) it.dark else it.light }

  /** 页面底色，上面画光晕（[aurora]） */
  val bg = c(0xFF0A0D18, 0xFFF4F6FC)
  /** 正文 / 次要文字 */
  val ink = c(0xFFF4F6FF, 0xFF10162A)
  val grey = c(0xFFAEB6CC, 0xFF5A6279)

  // ---- 玻璃 ----
  /** 卡片的底（半透明，压在光晕上）、卡片里圈的亮边、浅色时外面的影子 */
  val glass = c(0x1AFFFFFF, 0x9EFFFFFF)
  val rim = c(0x21FFFFFF, 0xD9FFFFFF)
  val shade = c(0x00000000, 0x143C5096)
  /** 分段、小按钮、进度条、关着的开关的底 */
  val track = c(0x29FFFFFF, 0x171E326E)
  /** 分段里选中的那一格、上面的字 */
  val thumb = c(0x38FFFFFF, 0xFFFFFFFF)
  val thumbText get() = if (dark) ink else accentText
  /** 底部面板和对话框的底（后面不模糊，所以是实的，不透出下面的字）；panel 是盖在虚拟机画面上的工具面板，两个主题都是深的 */
  val sheet = c(0xFF1A1F2F, 0xFFF6F8FE)
  val panel = Color(0xE0182032)
  /** 面板和对话框后面 */
  val scrim = c(0x80060810, 0x570A1022)

  // ---- 主题色 ----
  /** 主按钮、开着的开关、进度 */
  val accent = Color(ac[0])
  val onAccent = Color(ac[1])
  /** 淡底（选中的行、刚跳过来的那一行） */
  val accentWash = Color(ac[2])
  /** 文字链接、选中的字 */
  val accentText = Color(ac[3])

  // ---- 有固定意思的颜色 ----
  /** 正在使用位置 / 相机 / 传感器，只有这个意思：图标底 / 字 */
  val orange = Color(0xFFFF9A3D)
  val orangeText = c(0xFFFFB56B, 0xFFA04F00)
  /** 删除、全部关闭 */
  val red = c(0xFFFF8A80, 0xFFC5301F)
  /** 运行中、可用 */
  val green = c(0xFF5ED69A, 0xFF0F7A43)
  /** 日志的底、字（两个主题都是深的） */
  val console = c(0xFF12151F, 0xFF242A3E)
  val onConsole = Color(0xFFE6EAF5)
  /** 手机框 */
  val frame = Color(0xFF0B0D14)
  val frameRim = Color(0xFF5A6172)

  // ---- 待删：旧页面还在用的名字，新页面不要用 ----
  val surface = c(0xFF1C202E, 0xFFFFFFFF)
  val tonal = track
  val line = c(0x1FFFFFFF, 0x1F1E326E)
  val edge = grey
  val violet = accent
  val onViolet = onAccent
  val violetWash = accentWash
  val violetText = accentText
  val selected = thumb
  val amber = orange
  val onAmber = Color(0xFF2B1400)
  val thumbBg = frame
  val onScreen = Color(0xFF9AA2B8)
}

/** 图标块的颜色（两个主题一样，图标是白的）。一类东西固定用一种：见 ui.md */
object TileColor {
  val Blue = Color(0xFF3482FF)
  val Green = Color(0xFF18A058)
  val Purple = Color(0xFF7B61F0)
  val Teal = Color(0xFF19A7A0)
  val Pink = Color(0xFFE8618C)
  val Indigo = Color(0xFF5B6BE8)
  val Grey = Color(0xFF7D879E)
}

val LocalPal = staticCompositionLocalOf { Pal(true) }

private val PALS = HashMap<Int, Pal>()

/** 现在选的主题色的配色（每种只建一份）；不分主题、永远用深色的地方写 palOf(true) */
fun palOf(dark: Boolean): Pal {
  val i = AccentState.index
  return PALS.getOrPut(i * 2 + if (dark) 1 else 0) { Pal(dark, i) }
}

/** 没有模糊时底栏的实底（安卓 12 及以下、软件画图） */
private fun navSolid(dark: Boolean) = Color(if (dark) 0xFF1D2233 else 0xFFFBFCFF)

@Composable
fun AppTheme(dark: Boolean, content: @Composable () -> Unit) {
  val pal = palOf(dark)
  // miuix 的控件（底栏、关于页、下拉）跟着换成我们的色
  val colors = remember(pal) {
    if (dark) darkColorScheme(
      primary = pal.accent, onPrimary = pal.onAccent, primaryVariant = pal.accent, onPrimaryVariant = pal.accentText,
      background = pal.bg, onBackground = pal.ink, onBackgroundVariant = pal.grey,
      surface = pal.bg, onSurface = pal.ink, surfaceVariant = pal.surface, surfaceContainer = navSolid(dark),
      surfaceContainerHigh = pal.tonal, surfaceContainerHighest = pal.tonal, outline = pal.line, dividerLine = pal.line,
      secondary = pal.tonal, secondaryVariant = pal.tonal, secondaryContainer = pal.tonal, sliderKeyPointForeground = pal.accent,
    ) else lightColorScheme(
      primary = pal.accent, onPrimary = pal.onAccent, primaryVariant = pal.accent, onPrimaryVariant = pal.accentText,
      background = pal.bg, onBackground = pal.ink, onBackgroundVariant = pal.grey,
      surface = pal.bg, onSurface = pal.ink, surfaceVariant = pal.surface, surfaceContainer = navSolid(dark),
      surfaceContainerHigh = pal.tonal, surfaceContainerHighest = pal.tonal, outline = pal.line, dividerLine = pal.line,
      secondary = pal.tonal, secondaryVariant = pal.tonal, secondaryContainer = pal.tonal, sliderKeyPointForeground = pal.accent,
    )
  }
  MiuixTheme(colors = colors) {
    CompositionLocalProvider(LocalPal provides pal, LocalStill provides systemStill()) { content() }
  }
}

/** 圆角、间距、尺寸（gkit.py）。页面里的间距只用 4、8、10、12、14、16、24 */
object Dim {
  /** 页面左右、卡片之间、卡片里面 */
  val Edge = 16.dp
  val Gap = 12.dp
  val Pad = 16.dp
  val Bottom = 24.dp
  /** 横屏、平板上内容最宽多少 */
  val MaxWidth = 600.dp

  val Touch = 44.dp
  /** 主按钮、玻璃按钮高 52，小按钮高 44；圆角都是一半 */
  val ButtonBig = 52.dp
  val ButtonSmall = 44.dp

  /** 圆角：卡片 / 里面的小块（地图、图片）/ 分段外面、里面 / 底部面板 / 对话框 */
  val RCard = 26.dp
  val RInner = 18.dp
  val RSeg = 22.dp
  val RSheet = 34.dp
  val RDialog = 28.dp

  // ---- 待删 ----
  val Button = 48.dp
  val RGroup = 22.dp
  val ROption = 18.dp
  val RAmber = 10.dp
  val IconRow = 22.dp
  val IconButton = 22.dp
  val IconDisc = 20.dp
  val IconLink = 18.dp
  val IconGap = 12.dp
}

/** 一种字：字号 / 行高（sp）/ 字重。用 [Txt] 画 */
class Ts(val size: Int, val line: Int, val weight: FontWeight)

/** 字（gkit.py）。强调用 500，不用粗体；最小 12（底栏 11） */
object Ty {
  /** 二级页的大标题 / 主页左上角的标题 / 顶栏中间的小字（哪台虚拟机） */
  val H1 = Ts(30, 42, FontWeight.Medium)
  val Tab1 = Ts(24, 34, FontWeight.Medium)
  val Bar1 = Ts(17, 24, FontWeight.Medium)
  /** 手机名 / 页面中间的状态（正在开机、可以导入） */
  val Name = Ts(22, 31, FontWeight.Medium)
  val Hero = Ts(24, 34, FontWeight.Medium)
  /** 卡片标题 / 行标题 / 小标题（分组名、统计名） */
  val Card = Ts(17, 24, FontWeight.Medium)
  val Row = Ts(16, 22, FontWeight.Medium)
  val Label = Ts(14, 20, FontWeight.Medium)
  /** 副标题（行里）/ 卡片里的副标题、右边的值 / 卡片下面的说明 */
  val Sub = Ts(13, 18, FontWeight.Normal)
  val Value = Ts(14, 20, FontWeight.Normal)
  val Small = Ts(13, 18, FontWeight.Normal)
  /** 主按钮 / 玻璃按钮 / 小按钮、分段 */
  val Main = Ts(17, 24, FontWeight.Medium)
  val Btn = Ts(16, 22, FontWeight.Medium)
  val Button = Ts(15, 21, FontWeight.Medium)
  /** 统计里的大数字 */
  val Num = Ts(24, 32, FontWeight.Medium)
  val Body = Ts(14, 20, FontWeight.Normal)
  val Tiny = Ts(12, 17, FontWeight.Normal)

  // ---- 待删：旧页面的名字 ----
  val Say = H1
  val PhoneName = Ts(28, 38, FontWeight.Medium)
  val HomeName = Name
  val Title = Ts(20, 28, FontWeight.Medium)
  val DialogTitle = Ts(20, 28, FontWeight.Medium)
  val Bar = Bar1
  val Section = Card
  val Note = Ts(16, 22, FontWeight.Medium)
  val Option = Button
  val Link = Ts(14, 20, FontWeight.Medium)
  val Tab = Ts(12, 16, FontWeight.Normal)
  val Tag = Ts(12, 18, FontWeight.Medium)
}

/** 日志、命令、代码用等宽字体。普通的数字用系统字体的等宽数字（Txt / T 自带），不用它 */
val Mono = FontFamily.Monospace

enum class Tone { Neutral, Accent, Success, Warn, Danger }

fun Tone.fg(p: Pal): Color = when (this) {
  Tone.Neutral -> p.grey
  Tone.Accent -> p.violetText
  Tone.Success -> p.green
  Tone.Warn -> p.ink
  Tone.Danger -> p.red
}

fun Tone.bg(p: Pal): Color = when (this) {
  Tone.Neutral -> p.tonal
  Tone.Accent -> p.violetWash
  Tone.Success -> p.tonal
  Tone.Warn -> p.tonal
  Tone.Danger -> p.tonal
}

// ---------------- 动效 ----------------

/** 动效的时长（毫秒）和曲线都在这里，页面里不要再写数字。系统关了动画时全部直接到终点（[spec] 给 snap） */
object Motion {
  /** 往里推一页 / 退回来 / 底栏切换和淡入淡出 */
  const val PUSH = 280
  const val POP = 240
  const val FADE = 120
  /** 首页的手机图长成这台的页面里那张；同一段时间里旧页淡掉、新页淡进来的两个分界（占全程的几分之几） */
  const val SHARED = 300
  const val SHARED_OUT = 80f / 300
  const val SHARED_IN = 0.8f
  /** 手机图放大成整屏画面 / 收回来；真画面接上后静态图淡掉 */
  const val ZOOM = 320
  const val UNZOOM = 280
  const val HANDOVER = 150
  /** 画面里的按键条滑出来、收回去 */
  const val RAIL = 160
  /** 返回手势松手以后：推出去 / 弹回来 */
  const val GESTURE = 200
  /** 弹窗、面板、底部滑出条的进和出 */
  const val DIALOG_IN = 200
  const val DIALOG_OUT = 140
  const val SHEET_IN = 240
  const val SHEET_OUT = 180
  const val BAR = 180
  /** 展开收起 / 列表里多一行少一行 / 选中框滑过去 / 开关拨过去 / 颜色换过去 */
  const val EXPAND = 180
  const val LIST = 220
  const val OPTION = 160
  const val SWITCH = 120
  const val COLOR = 140
  /** 六步圆环画一格 / 图、圆环、图标之间换样子 / 进度条走到新位置 */
  const val RING = 200
  const val RING_SWAP = 240
  const val PROGRESS = 300
  /** 点了跳过去以后那一行闪多久；关了动画时底色停多久再去掉 */
  const val FLASH = 1600
  const val FLASH_STILL = 1700

  /** 几乎所有东西用的：一下冲过去、慢慢停。[Leave] 给面板往下收 */
  val Ease: Easing = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f)
  val Leave: Easing = CubicBezierEasing(0.3f, 0f, 0.8f, 0.4f)

  /** still = 系统关了动画（[rememberReduceMotion]） */
  fun <T> spec(ms: Int, still: Boolean, easing: Easing = Ease): FiniteAnimationSpec<T> = if (still) snap() else tween(ms, easing = easing)
}

/** AppTheme 里给的；没有（单独画一个组件）就自己去读 */
private val LocalStill = compositionLocalOf<Boolean?> { null }

/** 系统「移除动画」打开（动画时长倍率 0）时，过渡直接到终点，脉冲 / 闪烁都改成静态。在系统里改了马上跟着变 */
@Composable
fun rememberReduceMotion(): Boolean = LocalStill.current ?: systemStill()

private fun stillNow(ctx: android.content.Context): Boolean = try {
  Settings.Global.getFloat(ctx.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
} catch (e: Exception) {  // 读不到就当没关动画
  false
}

@Composable
private fun systemStill(): Boolean {
  val ctx = LocalContext.current
  var still by remember(ctx) { mutableStateOf(stillNow(ctx)) }
  DisposableEffect(ctx) {
    val o = object : ContentObserver(Handler(Looper.getMainLooper())) {
      override fun onChange(self: Boolean) {
        still = stillNow(ctx)
      }
    }
    val on = try {
      ctx.contentResolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, o)
      true
    } catch (e: Exception) {  // 不让看就只认打开时那一次
      false
    }
    onDispose { if (on) ctx.contentResolver.unregisterContentObserver(o) }
  }
  return still
}
