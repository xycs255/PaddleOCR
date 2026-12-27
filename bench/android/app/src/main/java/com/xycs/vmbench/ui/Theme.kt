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

  // ---- 不跟着主题走的几种底 ----
  /** 日志、命令输入框的底 */
  val console = c(0xFF08090B, 0xFFE9E9EF)
  /** 手机图里黑着的屏幕：两个主题都是深底 */
  val thumbBg = Color(0xFF10131A)
  /** 黑屏上的图标 */
  val onScreen = Color(0xFF8A90A0)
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
      primary = pal.violet, onPrimary = pal.onViolet, primaryVariant = pal.violet, onPrimaryVariant = pal.violetText,
      background = pal.surface, onBackground = pal.ink, onBackgroundVariant = pal.grey,
      surface = pal.bg, onSurface = pal.ink, surfaceVariant = pal.surface, surfaceContainer = pal.surface,
      surfaceContainerHigh = pal.tonal, surfaceContainerHighest = pal.tonal, outline = pal.line, dividerLine = pal.line,
      secondary = pal.tonal, secondaryVariant = pal.tonal, secondaryContainer = pal.tonal, sliderKeyPointForeground = pal.violet,
    ) else lightColorScheme(
      primary = pal.violet, onPrimary = pal.onViolet, primaryVariant = pal.violet, onPrimaryVariant = pal.violetText,
      background = pal.surface, onBackground = pal.ink, onBackgroundVariant = pal.grey,
      surface = pal.bg, onSurface = pal.ink, surfaceVariant = pal.surface, surfaceContainer = pal.surface,
      surfaceContainerHigh = pal.tonal, surfaceContainerHighest = pal.tonal, outline = pal.line, dividerLine = pal.line,
      secondary = pal.tonal, secondaryVariant = pal.tonal, secondaryContainer = pal.tonal, sliderKeyPointForeground = pal.violet,
    )
  }
  MiuixTheme(colors = colors) {
    CompositionLocalProvider(LocalPal provides pal, LocalStill provides systemStill()) { content() }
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
