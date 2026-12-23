package com.xycs.vmbench

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp

/** 线性图标（24×24 视口，描边 2，跟样稿一样）。Icon 的 tint 会把黑色换成要的颜色 */
private fun icon(vararg paths: String, width: Float = 2f, fill: Boolean = false): ImageVector =
  ImageVector.Builder(defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f).apply {
    for (p in paths) {
      addPath(
        PathParser().parsePathString(p).toNodes(),
        fill = if (fill) SolidColor(Color.Black) else null,
        stroke = if (fill) null else SolidColor(Color.Black),
        strokeLineWidth = width,
        strokeLineCap = StrokeCap.Round,
        strokeLineJoin = StrokeJoin.Round,
      )
    }
  }.build()

private fun circle(cx: Float, cy: Float, r: Float) = "M${cx - r},$cy a$r,$r 0 1,0 ${2 * r},0 a$r,$r 0 1,0 ${-2 * r},0"

object Ic {
  val Back = icon("M15 18l-6-6 6-6")
  val Chevron = icon("M9 6l6 6-6 6")
  val Down = icon("M6 9l6 6 6-6")
  val Plus = icon("M12 5v14M5 12h14")
  val Settings = icon("M4 7h9M17 7h3M4 17h3M11 17h9", circle(15f, 7f, 2f), circle(9f, 17f, 2f))
  val Power = icon("M12 3v8", "M6.3 6.8a8 8 0 1 0 11.4 0")
  val More = icon(circle(5f, 12f, 1.6f), circle(12f, 12f, 1.6f), circle(19f, 12f, 1.6f), fill = true)
  val MoreV = icon(circle(12f, 5f, 1.6f), circle(12f, 12f, 1.6f), circle(12f, 19f, 1.6f), fill = true)
  val NavBack = icon("M17 5v14L6 12z")
  val Home = icon(circle(12f, 12f, 7f))
  val Recents = icon("M8 6h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2z")
  val Keyboard = icon("M5 6h14a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2z", "M7 10h.01M11 10h.01M15 10h.01M7 14h10", width = 1.8f)
  val Camera = icon("M4 7h4l2-3h4l2 3h4v12H4z", circle(12f, 13f, 3.5f), width = 1.8f)
  val Rotate = icon("M20 12a8 8 0 1 1-2.3-5.6", "M20 4v5h-5", width = 1.8f)
  val Shield = icon("M12 3l7 3v5c0 4.5-3 8-7 10-4-2-7-5.5-7-10V6z", "M9 12l2 2 4-4")
  val Terminal = icon("M5 4h14a2 2 0 0 1 2 2v12a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2z", "M7 9l3 3-3 3M12 15h5")
  val Phone = icon("M8 3h8a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2z", "M11 18h2")
  val Chip = icon("M7 7h10v10H7z", "M10 3v4M14 3v4M10 17v4M14 17v4M3 10h4M3 14h4M17 10h4M17 14h4")
  val Disk = icon("M4 6c0-1.7 3.6-3 8-3s8 1.3 8 3-3.6 3-8 3-8-1.3-8-3z", "M4 6v12c0 1.7 3.6 3 8 3s8-1.3 8-3V6", "M4 12c0 1.7 3.6 3 8 3s8-1.3 8-3")
  val Download = icon("M12 4v11M7 10l5 5 5-5M5 20h14")
  val Upload = icon("M12 16V5M7 10l5-5 5 5M5 20h14")
  val Apk = icon("M6 3h8l4 4v14H6z", "M14 3v4h4", "M9 14l3 3 3-3M12 11v6")
  val Folder = icon("M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z")
  val Trash = icon("M4 7h16M10 11v6M14 11v6M6 7l1 13h10l1-13M9 7V4h6v3")
  val Refresh = icon("M20 11a8 8 0 1 0-2.3 5.7", "M20 4v7h-7")
  val Check = icon("M5 12.5l4.5 4.5L19 7.5")
  val Warn = icon(circle(12f, 12f, 8.5f), "M12 8v5M12 16v.5")
  val Share = icon(circle(18f, 5f, 2.5f), circle(6f, 12f, 2.5f), circle(18f, 19f, 2.5f), "M8.2 10.8l7.6-4.4M8.2 13.2l7.6 4.4")
  val Copy = icon("M9 9h10v12H9z", "M5 15V3h10")
  val Send = icon("M4 12l16-8-6 16-2.5-6.5z")
  val Bell = icon("M6 8a6 6 0 1 1 12 0c0 7 3 8 3 8H3s3-1 3-8", "M10 20a2 2 0 0 0 4 0")
  val Info = icon(circle(12f, 12f, 8.5f), "M12 11v5M12 8v.5")
  val Play = icon("M8 5v14l11-7z")
  val Stop = icon("M7 7h10v10H7z")
  val Screen = icon("M4 5h16v11H4z", "M9 20h6M12 16v4")
  val Clock = icon(circle(12f, 12f, 8.5f), "M12 7.5V12l3 2")
  val Book = icon("M5 4h10a3 3 0 0 1 3 3v13H8a3 3 0 0 1-3-3z", "M5 17a3 3 0 0 1 3-3h10")
  val Code = icon("M8 8l-4 4 4 4M16 8l4 4-4 4M14 5l-4 14")
  val Gauge = icon("M4 15a8 8 0 1 1 16 0", "M12 15l4-5")
  val Layers = icon("M12 3l9 5-9 5-9-5z", "M3 13l9 5 9-5")
  val Moon = icon("M20 14.5A8 8 0 1 1 9.5 4a6.5 6.5 0 0 0 10.5 10.5z")

  // ---- 新样稿用的图标（24×24，描边 2） ----
  val Bolt = icon("M13 2L4 14h7l-1 8 9-12h-7z")
  val ShieldCheck = icon("M12 3l7 3v5c0 4.5-3 8-7 10-4-2-7-5.5-7-10V6z", "M9 12l2 2 4-4")
  val Flask = icon("M9 3h6M10 3v6L4.5 19a2 2 0 0 0 1.8 3h11.4a2 2 0 0 0 1.8-3L14 9V3", "M7.5 15h9")
  /** 设置（8 道光线 + 圆心）；Settings 仍是三道滑杆 */
  val Gear = icon(circle(12f, 12f, 3.2f), "M12 2.5v3M12 18.5v3M2.5 12h3M18.5 12h3M5.3 5.3l2.1 2.1M16.6 16.6l2.1 2.1M18.7 5.3l-2.1 2.1M7.4 16.6l-2.1 2.1")
  /** 底部导航「设备」：手机轮廓 + 底边一道 */
  val PhoneHome = icon("M8 3h8a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2z", "M10 17.5h4")
  val Database = icon("M4 6c0-1.7 3.6-3 8-3s8 1.3 8 3-3.6 3-8 3-8-1.3-8-3z", "M4 6v12c0 1.7 3.6 3 8 3s8-1.3 8-3V6", "M4 12c0 1.7 3.6 3 8 3s8-1.3 8-3")
  val History = icon("M3 12a9 9 0 1 0 3-6.7", "M3 4v5h5", "M12 7.5V12l3 2")
  val Lock = icon("M6 11h12v10H6z", "M8 11V7a4 4 0 0 1 8 0v4")
  val AlertTriangle = icon("M12 3.5L21.5 20h-19z", "M12 10v4.5M12 17.5v.5")
  val AlertBang = icon("M12 5v9", "M12 18.5v.5", width = 2.8f)
  val Key = icon(circle(8f, 15f, 4f), "M10.8 12.2L20 3M16 7l3 3M14 9l2 2")
  val MemoryBars = icon("M3 8h18v8H3z", "M7 8v8M11 8v8M15 8v8", "M6 16v2M10 16v2M14 16v2M18 16v2")
  val Sun = icon(circle(12f, 12f, 4f), "M12 2v2M12 20v2M2 12h2M20 12h2M4.9 4.9l1.4 1.4M17.7 17.7l1.4 1.4M19.1 4.9l-1.4 1.4M6.3 17.7l-1.4 1.4")
  val Palette = icon("M12 3a9 9 0 1 0 0 18c1.1 0 1.8-.8 1.8-1.7 0-.5-.2-.9-.5-1.2-.3-.4-.5-.7-.5-1.2 0-.9.8-1.7 1.8-1.7H17a4 4 0 0 0 4-4c0-4.4-4-8.2-9-8.2z",
    "M7.5 11h.01M11 7.5h.01M16 8h.01", width = 2.4f)
  val Pulse = icon("M3 12h4l3-8 4 16 3-8h4")
  val Speaker = icon("M4 9h4l5-4v14l-5-4H4z", "M16.5 9a4 4 0 0 1 0 6M19 6.5a8 8 0 0 1 0 11")
  val Music = icon("M9 18V6l11-2v12", circle(6.5f, 18f, 2.5f), circle(17.5f, 16f, 2.5f))
  val Globe = icon(circle(12f, 12f, 9f), "M3 12h18", "M12 3a14 14 0 0 1 0 18a14 14 0 0 1 0-18")
  val ExternalLink = icon("M14 4h6v6M20 4l-9 9", "M18 14v5a1 1 0 0 1-1 1H5a1 1 0 0 1-1-1V7a1 1 0 0 1 1-1h5")
  val Search = icon(circle(11f, 11f, 7f), "M20 20l-4-4")
  val ArrowUpSend = icon("M12 19V5M6 11l6-6 6 6")
  val ListLines = icon("M8 6h13M8 12h13M8 18h13M3.5 6h.01M3.5 12h.01M3.5 18h.01", width = 2f)
  val Document = icon("M6 3h8l4 4v14H6z", "M14 3v4h4", "M9 13h6M9 17h6")
  val Clipboard = icon("M9 4h6v3H9z", "M7 5H5v16h14V5h-2")
  val ScanCamera = icon("M4 8V5a1 1 0 0 1 1-1h3M16 4h3a1 1 0 0 1 1 1v3M20 16v3a1 1 0 0 1-1 1h-3M8 20H5a1 1 0 0 1-1-1v-3", circle(12f, 12f, 2.5f))
  val Grid = icon("M4 4h6v6H4zM14 4h6v6h-6zM4 14h6v6H4zM14 14h6v6h-6z")
  val Record = icon(circle(12f, 12f, 9f), circle(12f, 12f, 3.5f))
  val SnapshotArrow = icon("M3 12a9 9 0 1 0 3-6.7", "M3 4v5h5", circle(12f, 12f, 2.5f))
  val HexBox = icon("M12 2.5l8.5 5v9L12 21.5l-8.5-5v-9z", "M12 12l8.5-4.5M12 12v9.5M12 12L3.5 7.5")
  val Plug = icon("M9 3v5M15 3v5", "M6 8h12v4a6 6 0 0 1-12 0z", "M12 18v3")
  val Close = icon("M6 6l12 12M18 6L6 18")
  val ChevronLeft = Back
  val ChevronRight = Chevron
  val Restart = icon("M4 12a8 8 0 1 0 2.5-5.8", "M4 4v5h5")
  val Mic = icon("M12 3a3 3 0 0 1 3 3v5a3 3 0 0 1-6 0V6a3 3 0 0 1 3-3z", "M5 11a7 7 0 0 0 14 0M12 18v3")
  val Image = icon("M4 5h16v14H4z", circle(9f, 10f, 1.8f), "M20 16l-5-5-8 8")
  val Minimize = icon("M4 14h6v6M20 10h-6V4M14 10l7-7M3 21l7-7")
  /** 画中画：大框里一个小框 */
  val Window = icon("M5 5h14a2 2 0 0 1 2 2v10a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V7a2 2 0 0 1 2-2z", "M12 12h6v4h-6z")
  val Pause = icon("M8 5v14M16 5v14")
  val Up = icon("M6 15l6-6 6 6")
}
