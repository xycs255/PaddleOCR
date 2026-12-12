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
}
