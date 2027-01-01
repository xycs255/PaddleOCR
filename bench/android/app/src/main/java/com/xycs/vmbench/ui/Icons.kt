package com.xycs.vmbench

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp

/** 图标里的一笔：路径、线宽、要不要涂满 */
private class Ink(val d: String, val width: Float? = null, val fill: Boolean = false, val hole: Boolean = false)

private fun heavy(d: String, width: Float) = Ink(d, width)
private fun solid(d: String) = Ink(d, fill = true)
/** 涂满、里面那一圈挖空 */
private fun holed(d: String) = Ink(d, fill = true, hole = true)

/** 线性图标（24×24 的画布，线宽 1.75，圆头圆角，v147 样稿）。画的时候按 tint 换颜色。参数是路径（字符串）或者 heavy / solid 的一笔 */
private fun icon(vararg paths: Any, width: Float = 1.75f, fill: Boolean = false): ImageVector =
  ImageVector.Builder(defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f).apply {
    for (p in paths) {
      val k = p as? Ink ?: Ink(p as String, fill = fill)
      addPath(
        PathParser().parsePathString(k.d).toNodes(),
        pathFillType = if (k.hole) PathFillType.EvenOdd else PathFillType.NonZero,
        fill = if (k.fill) SolidColor(Color.Black) else null,
        stroke = if (fill) null else SolidColor(Color.Black),
        strokeLineWidth = k.width ?: width,
        strokeLineCap = StrokeCap.Round,
        strokeLineJoin = StrokeJoin.Round,
      )
    }
  }.build()

private fun circle(cx: Float, cy: Float, r: Float) = "M${cx - r},$cy a$r,$r 0 1,0 ${2 * r},0 a$r,$r 0 1,0 ${-2 * r},0"

private fun rect(x: Float, y: Float, w: Float, h: Float, r: Float) =
  if (r <= 0f) "M$x,$y h$w v$h h${-w} z"
  else "M${x + r},$y h${w - 2 * r} a$r,$r 0 0,1 $r,$r v${h - 2 * r} a$r,$r 0 0,1 ${-r},$r h${2 * r - w} a$r,$r 0 0,1 ${-r},${-r} v${2 * r - h} a$r,$r 0 0,1 $r,${-r} z"

object Ic {
  // ---- 底栏：涂满的 ----
  val TabPhone = icon(solid(rect(6f, 2f, 12f, 20f, 3.2f)), fill = true)
  val TabSystem = icon("M12 2.5l9.5 5.2L12 13 2.5 7.7z", "M4.8 11.2L12 15.2l7.2-4 2.3 1.3L12 18l-9.5-5.5z", "M4.8 16L12 20l7.2-4 2.3 1.2L12 22.5l-9.5-5.3z", fill = true)
  val TabSetting = icon(holed("M12 2l8.7 5v10L12 22l-8.700-5V7zm0 6a4 4 0 1 0 0 8 4 4 0 0 0 0-8z"), fill = true)
  /** 正在使用位置、隐私权限里的位置 */
  val Pin = icon(holed("M12 2a8 8 0 0 0-8 8c0 5.600 8 12 8 12s8-6.400 8-12a8 8 0 0 0-8-8zm0 5a3 3 0 1 1 0 6 3 3 0 0 1 0-6z"), fill = true)

  val Search = icon(circle(11f, 11f, 6.5f), "m16 16 4.5 4.5")
  val Back = icon("m14.5 5-7 7 7 7")
  val Chevron = icon("m9.5 6 6 6-6 6")
  val Down = icon("m6 9.5 6 6 6-6")
  val Plus = icon("M12 5v14M5 12h14")
  val Settings = icon("M4 8h8M17 8h3M4 16h3M12 16h8", circle(14.5f, 8f, 2.3f), circle(9.5f, 16f, 2.3f))
  val Power = icon("M12 3.5v8M7 6.7a7.5 7.5 0 1 0 10 0")
  val More = icon(heavy("M5.5 12h.01M12 12h.01M18.5 12h.01", 3f))
  val MoreV = icon(heavy("M12 5.5h.01M12 12h.01M12 18.5h.01", 3f))
  val Home = icon("M4.5 11L12 4.5l7.5 6.5v8.5h-15z")
  val Recents = icon(rect(5f, 5f, 14f, 14f, 3.5f))
  val Keyboard = icon(rect(2.5f, 6f, 19f, 12.5f, 2f), heavy("M6.5 10h.01M10.2 10h.01M13.8 10h.01M17.5 10h.01", 2.2f), "M8 14.5h8")
  val Camera = icon("M4.5 7.5h3l1.5-2.5h6l1.5 2.5h3a1.5 1.5 0 0 1 1.5 1.5v8.5a1.5 1.5 0 0 1-1.5 1.5h-15A1.5 1.5 0 0 1 3 17.5V9a1.5 1.5 0 0 1 1.5-1.5z", circle(12f, 13f, 3.3f))
  val Rotate = icon(rect(3f, 11f, 18f, 9.5f, 2f), "M12.5 7.5V6a2 2 0 0 1 2-2H18M15.8 1.8 18 4l-2.2 2.2")
  val Terminal = icon(rect(3f, 4.5f, 18f, 15f, 2f), "m7 9.5 3 2.7L7 15M12.5 15H17")
  val Phone = icon(rect(6.5f, 2.5f, 11f, 19f, 2.5f), "M11 18.5h2")
  val Chip = icon(rect(6.5f, 6.5f, 11f, 11f, 1.5f), "M9.5 3.5v3M14.5 3.5v3M9.5 17.5v3M14.5 17.5v3M3.5 9.5h3M3.5 14.5h3M17.5 9.5h3M17.5 14.5h3")
  val Disk = icon("M4 12.5 6.5 5.5h11l2.5 7v5a1.5 1.5 0 0 1-1.5 1.5h-13A1.5 1.5 0 0 1 4 17.5zM4 12.5h16M16.5 16h.01")
  val Download = icon("M12 4v10.5M7.5 10.5 12 15l4.5-4.5M4.5 16.5V18a2 2 0 0 0 2 2h11a2 2 0 0 0 2-2v-1.5")
  val Upload = icon("M12 16V5M7 10l5-5 5 5M5 20h14")
  val Apk = icon("M6 3h8l4 4v14H6z", "M14 3v4h4", "M9 14l3 3 3-3M12 11v6")
  val Folder = icon("M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z")
  val Trash = icon("M4 7h16M10 11v6M14 11v6M6 7l1 13h10l1-13M9 7V4h6v3")
  val Refresh = icon("M20 11a8 8 0 1 0-2.3 5.7", "M20 4v7h-7")
  val Check = icon("m5 12.5 4.5 4.5L19 7.5")
  val Warn = icon("M12 4 2.8 19.5h18.4zM12 10v4.5M12 17h.01")
  val Share = icon(circle(6f, 12f, 2.5f), circle(17f, 5.5f, 2.5f), circle(17f, 18.5f, 2.5f), "m8.2 10.7 6.6-3.9M8.2 13.3l6.6 3.9")
  val Copy = icon("M9 9h10v12H9z", "M5 15V3h10")
  val Send = icon("M4 12l16-8-6 16-2.5-6.5z")
  val Bell = icon("M6.5 16.5V11a5.5 5.5 0 0 1 11 0v5.5l1.5 1.5H5zM10 20.5h4")
  val Info = icon(circle(12f, 12f, 8.5f), "M12 11v5M12 8h.01")
  val Stop = icon("M7 7h10v10H7z")
  val Screen = icon("M4 5h16v11H4z", "M9 20h6M12 16v4")
  val Clock = icon(circle(12f, 12f, 8.5f), "M12 7.5V12l3 2")
  val Code = icon("m8.5 7-5 5 5 5M15.5 7l5 5-5 5")
  val Gauge = icon("M4 15a8 8 0 1 1 16 0", "M12 15l4-5")
  val Layers = icon("M12 3.5 3.5 8 12 12.5 20.5 8z", "m3.5 12.5 8.5 4.5 8.5-4.5")

  // ---- 其他 ----
  val Bolt = icon("M13 2L4 14h7l-1 8 9-12h-7z")
  val ShieldCheck = icon("M12 3.5 5 6v5.5c0 4.3 2.8 7.3 7 9 4.2-1.7 7-4.7 7-9V6zM9 12l2.2 2.2L15 10.2")
  val Flask = icon("M9.5 3.5v6L4.7 18a1.7 1.7 0 0 0 1.5 2.5h11.6a1.7 1.7 0 0 0 1.5-2.5l-4.8-8.5v-6M8 3.5h8M7.5 15h9")
  /** 设置（齿轮）；Settings 是两道滑杆，「更多选项」用 */
  val Gear = icon(circle(12f, 12f, 2.8f), "M10.44 5.49L10.63 2.8L13.37 2.8L13.56 5.49L15.5 6.29L17.53 4.52L19.48 6.47L17.71 8.5L18.51 10.44L21.2 10.63L21.2 13.37L18.51 13.56L17.71 15.5L19.48 17.53L17.53 19.48L15.5 17.71L13.56 18.51L13.37 21.2L10.63 21.2L10.44 18.51L8.5 17.71L6.47 19.48L4.52 17.53L6.29 15.5L5.49 13.56L2.8 13.37L2.8 10.63L5.49 10.44L6.29 8.5L4.52 6.47L6.47 4.52L8.5 6.29z")
  val Database = icon("M4 6c0-1.7 3.6-3 8-3s8 1.3 8 3-3.6 3-8 3-8-1.3-8-3z", "M4 6v12c0 1.7 3.6 3 8 3s8-1.3 8-3V6", "M4 12c0 1.7 3.6 3 8 3s8-1.3 8-3")
  val History = icon("M4.5 12a7.5 7.5 0 1 0 2.4-5.5L4.5 8.7M4.5 4.2v4.5H9M12 8v4.3l2.8 1.7")
  val Lock = icon(rect(5f, 10.5f, 14f, 10f, 2f), "M8 10.5V7.5a4 4 0 0 1 8 0v3M12 14.5v2.5")
  val Key = icon(circle(8f, 15f, 4f), "M10.8 12.2L20 3M16 7l3 3M14 9l2 2")
  val MemoryBars = icon("M3.5 7h17v9.5h-17zM7 16.5v2.5M12 16.5v2.5M17 16.5v2.5M8 10v3M12 10v3M16 10v3")
  val Sun = icon(circle(12f, 12f, 4f), "M12 3v2M12 19v2M3 12h2M19 12h2M5.6 5.6 7 7M17 17l1.4 1.4M18.4 5.6 17 7M7 17l-1.4 1.4")
  val Pulse = icon("M2.5 12.5H7l2.8-7.5 4.4 14 2.8-6.5h4.5")
  val Speaker = icon("M4 9h4l5-4v14l-5-4H4z", "M16.5 9a4 4 0 0 1 0 6M19 6.5a8 8 0 0 1 0 11")
  val Globe = icon(circle(12f, 12f, 9f), "M3 12h18", "M12 3a14 14 0 0 1 0 18a14 14 0 0 1 0-18")
  val ExternalLink = icon("M14 4h6v6M20 4l-9 9", "M18 14v5a1 1 0 0 1-1 1H5a1 1 0 0 1-1-1V7a1 1 0 0 1 1-1h5")
  val ArrowUpSend = icon("M12 19V5M6 11l6-6 6 6")
  val Document = icon("M13.5 3.5H7A1.5 1.5 0 0 0 5.5 5v14A1.5 1.5 0 0 0 7 20.5h10a1.5 1.5 0 0 0 1.5-1.5V8.5zM13.5 3.5v5h5M9 13h6M9 16.5h4")
  val Clipboard = icon("M8.5 5H7a1.5 1.5 0 0 0-1.5 1.5v13A1.5 1.5 0 0 0 7 21h10a1.5 1.5 0 0 0 1.5-1.5v-13A1.5 1.5 0 0 0 17 5h-1.5", rect(8.5f, 3f, 7f, 4f, 1f))
  val ScanCamera = icon("M4 8.5V6a2 2 0 0 1 2-2h2.5M15.5 4H18a2 2 0 0 1 2 2v2.5M20 15.5V18a2 2 0 0 1-2 2h-2.5M8.5 20H6a2 2 0 0 1-2-2v-2.5", circle(12f, 12f, 3f))
  val Grid = icon("M4 4h6v6H4zM14 4h6v6h-6zM4 14h6v6H4zM14 14h6v6h-6z")
  val Record = icon(circle(12f, 12f, 8.5f), solid(circle(12f, 12f, 3.5f)))
  val Close = icon("m6 6 12 12M18 6 6 18")
  val Mic = icon(rect(9f, 3f, 6f, 11f, 3f), "M5.5 11.5a6.5 6.5 0 0 0 13 0M12 18v3")
  val Image = icon("M4 5h16v14H4z", circle(9f, 10f, 1.8f), "M20 16l-5-5-8 8")
  /** 画中画：大框里一个小框 */
  val Window = icon(rect(3f, 5f, 18f, 14f, 2f), solid(rect(12f, 11.5f, 6f, 4.5f, 0.8f)))
  val Up = icon("m6 14.5 6-6 6 6")

  // ---- v147 样稿里新有的（一个意思只用一个图标） ----
  /** 隐私权限；没在读 */
  val Eye = icon("M2.5 12S6 5.5 12 5.5 21.5 12 21.5 12 18 18.5 12 18.5 2.5 12 2.5 12z", circle(12f, 12f, 3f))
  /** 定位 */
  val Location = icon("M12 21c4.5-4.6 6.8-8 6.8-11A6.8 6.8 0 0 0 5.2 10c0 3 2.3 6.4 6.8 11z", circle(12f, 10f, 2.4f))
  /** 传感器 */
  val Sensors = icon("M8 4.5h8a1.5 1.5 0 0 1 1.5 1.5v12a1.5 1.5 0 0 1-1.5 1.5H8A1.5 1.5 0 0 1 6.5 18V6A1.5 1.5 0 0 1 8 4.5zM3 9v6M21 9v6")
  /** 照片和通讯录 */
  val People = icon(circle(9f, 8.5f, 3.5f), "M2.5 20c.3-3.7 2.9-5.8 6.5-5.8s6.2 2.1 6.5 5.8M15.5 5.3a3.5 3.5 0 0 1 0 6.4M18 14.8c2 .9 3.3 2.7 3.5 5.2")
  /** 防截屏和录屏 */
  val NoCapture = icon(rect(6f, 2.5f, 12f, 19f, 2.5f), "M3 3l18 18")
  /** 停止录屏 */
  val StopRecord = icon(circle(12f, 12f, 8.5f), solid(rect(9f, 9f, 6f, 6f, 1f)))
  /** 屏幕刷新率（屏幕加转圈箭头） */
  val RefreshRate = icon(rect(3f, 4f, 18f, 16f, 2.5f), "M15.6 12a3.6 3.6 0 1 1-1.2-2.7l1.2 1.1M15.6 8v2.4h-2.4")
  /** 音量 + */
  val VolumeUp = icon("M3 9.5h3L10.5 6v12L6 14.5H3zM14.5 12h6.5M17.75 8.75v6.5")
  /** 音量 − */
  val VolumeDown = icon("M3 9.5h3L10.5 6v12L6 14.5H3zM14.5 12h6.5")
  /** 静音 */
  val Mute = icon("M3 9.5h3L10.5 6v12L6 14.5H3zM15 9.5l5 5M20 9.5l-5 5")
  /** 名字 */
  val Pen = icon("M4.5 19.5 5.5 15 15.8 4.7a1.7 1.7 0 0 1 2.4 0l1.1 1.1a1.7 1.7 0 0 1 0 2.4L9 18.5zM14 6.5l3.5 3.5")
  /** 模块 */
  val Puzzle = icon("M4.5 7.5H9a2.3 2.3 0 1 1 4.5 0H18V12a2.3 2.3 0 1 0 0 4.5V20.5H4.5z")
  /** 主题色 */
  val Theme = icon("M12 3.5c4 4.3 6 7.5 6 10.3a6 6 0 0 1-12 0c0-2.8 2-6 6-10.3z", "M9 14a3 3 0 0 0 3 3")
  /** 留在后台 */
  val KeepAlive = icon("M12 2.5H7.5a2 2 0 0 0-2 2v15a2 2 0 0 0 2 2h7a2 2 0 0 0 2-2V15.5M9.5 18.5h3", "M15 2.5h6M16.2 2.5v4L14.5 9h7l-1.7-2.5v-4M18 9v4")
  /** 使用说明 */
  val Help = icon(circle(12f, 12f, 8.5f), "M9.7 9.7a2.4 2.4 0 1 1 3.5 2.1c-.8.5-1.2 1-1.2 1.9M12 16.5h.01")
  val Play = icon("M8 5l11 7-11 7z")
  /** 退出全屏（画面里的按键条） */
  val Exit = icon("M14 4.5H6.5a2 2 0 0 0-2 2v11a2 2 0 0 0 2 2H14M10 12h10.5M17 8.5l3.5 3.5-3.5 3.5")
  /** 发出去：从盒子里往上 */
  val SendOut = icon("M12 15V4M8 8l4-4 4 4", "M5 13v6.5h14V13")
  /** 到上一级目录 */
  val UpTo = icon("M12 20V9M7.5 13L12 8.5 16.5 13M5 4h14")
  val Video = icon(rect(3.5f, 5.5f, 17f, 13f, 3f), "M10 9l5 3-5 3z")
  val Music = icon("M9 17.5V6l9-2v11.5", circle(6.8f, 17.5f, 2.3f), circle(15.8f, 15.5f, 2.3f))
  /** 安装应用 */
  val Install = icon(rect(4f, 4f, 16f, 16f, 5f), "M12 8v7M9 12.5l3 3 3-3")
  /** 暂停下载 */
  val Pause = icon(heavy("M9 6v12M15 6v12", 2.6f))
  /** 外观（浅色 / 深色） */
  val Appearance = icon(circle(12f, 12f, 8.5f), solid("M12 3.5a8.5 8.5 0 0 1 0 17z"))
  /** 后台运行：两张叠着的卡 */
  val Cards = icon(rect(7.5f, 7.5f, 13f, 13f, 3.5f), "M16.500 3.500h-10a3 3 0 0 0-3 3v10")
  val Battery = icon(rect(3f, 8f, 16f, 9f, 2.5f), "M21.500 11.500v2M6.500 11v3M10 11v3")
  val Leaf = icon("M5 19c0-9 5-14 14.500-14C19.500 14 15 19 8 18M5 19l7-7")
  /** 停用（服务、组件）；停止运行是 Stop */
  val CircleX = icon(circle(12f, 12f, 8.5f), "M9 9l6 6M15 9l-6 6")
  /** 网络 */
  val Wifi = icon("M3 9.5a13 13 0 0 1 18 0M6.3 13a8.2 8.2 0 0 1 11.4 0M9.5 16.3a3.6 3.6 0 0 1 5 0M12 19.5h.01")
}
