package com.xycs.vmbench

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.math.hypot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * App 图标「叠影」、App 里的标志、状态栏小图标：画得出来，每个主题色一套，图形在系统裁剪后的安全圆里，几处是同一个图形。
 * 图在 app/build/ui-shots/icon-*.png；icon-all.png 是四种颜色、两种裁法、单色版和状态栏的总览。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class IconTest {
  private val app get() = RuntimeEnvironment.getApplication()
  private val all = listOf("blue", "purple", "teal", "rose")

  private fun id(type: String, name: String) = app.resources.getIdentifier(name, type, app.packageName).also { assertTrue("没有 $type/$name", it != 0) }

  private fun paint(d: Drawable, px: Int) = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888).also {
    d.setBounds(0, 0, px, px)
    d.draw(Canvas(it))
  }

  private fun icon(name: String) = app.getDrawable(id("mipmap", "ic_launcher_$name")) as AdaptiveIconDrawable

  private fun save(b: Bitmap, name: String) = File("build/ui-shots/icon-$name.png").let { f ->
    f.parentFile!!.mkdirs()
    FileOutputStream(f).use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
  }

  /** 108 画布上的一点；图是每单位 4 像素 */
  private fun Bitmap.at(x: Int, y: Int) = getPixel(x * 4, y * 4)
  private fun near(what: String, want: Long, got: Int) {
    val w = want.toInt()
    assertTrue("$what 要 ${Integer.toHexString(w)}，是 ${Integer.toHexString(got)}", listOf(Color::alpha, Color::red, Color::green, Color::blue).all { abs(it(w) - it(got)) <= 4 })
  }

  /** 左边那台里、右边那台里、重叠处各取一点 */
  private val left = 40 to 45
  private val right = 68 to 45
  private val both = 54 to 60

  @Test fun everyColorHasItsThreeLayersInsideTheSafeCircle() {
    val seen = HashSet<List<Int>>()
    for (n in all) {
      val i = icon(n)
      val fg = paint(i.foreground, 432)
      for (y in 0 until 432) for (x in 0 until 432)
        if (Color.alpha(fg.getPixel(x, y)) != 0) assertTrue("$n 出了安全圆：$x,$y", hypot(x / 4.0 - 54, y / 4.0 - 54) <= 33)
      assertEquals("中间往上是空的", 0, Color.alpha(fg.at(54, 29)))
      val c = listOf(left, right, both).map { (x, y) -> fg.at(x, y) }
      assertTrue("$n 三块都是实的", c.all { Color.alpha(it) == 255 })
      fun light(v: Int) = Color.red(v) * 0.3 + Color.green(v) * 0.59 + Color.blue(v) * 0.11
      assertTrue("$n 重叠处最深", light(c[2]) < light(c[0]) - 30 && light(c[2]) < light(c[1]) - 30)
      assertTrue("$n 和别的颜色不一样", seen.add(c))
      val bg = paint(i.background, 432)
      for (p in listOf(0 to 0, 107 to 0, 0 to 107, 107 to 107)) assertEquals("$n 的底要铺满", 255, Color.alpha(bg.at(p.first, p.second)))
      assertTrue("$n 有单色版", i.monochrome != null)
    }
  }

  /** 定稿的颜色：渐变竖着从 31 到 77，外面是两头的颜色 */
  @Test fun blueIsTheOneThatWasChosen() {
    val i = icon("blue")
    val bg = paint(i.background, 432)
    near("底上", 0xFFFDFDFF, bg.at(54, 10))
    near("底下", 0xFFE7ECFF, bg.at(54, 100))
    val fg = paint(i.foreground, 432)
    near("左", 0xFF39AFF5, fg.at(40, 45))
    near("右", 0xFF9F69FB, fg.at(68, 45))
    near("重叠", 0xFF403ACD, fg.at(54, 60))
  }

  /** 系统只认透明度：两台各一半，重叠处是实的，没有叠出别的值 */
  @Test fun monochromeIsDarkestWhereTheyOverlap() {
    val b = paint(icon("rose").monochrome!!, 432)
    val a = { p: Pair<Int, Int> -> Color.alpha(b.at(p.first, p.second)) }
    assertEquals(128, a(left))
    assertEquals(128, a(right))
    for (y in 40..72) assertEquals("重叠处 $y", 255, a(54 to y))
    val count = HashMap<Int, Int>()
    for (y in 0 until 432) for (x in 0 until 432) count.merge(Color.alpha(b.getPixel(x, y)), 1, Int::plus)
    assertTrue("别的值只有边上那一圈：${count.toSortedMap()}", 432 * 432 - count[0]!! - count[128]!! - count[255]!! < 3000)
  }

  /** 画面里只有一个图形：桌面、App 里、单色版、安卓 7 的整张都引用 values/ic_launcher.xml 里的三条；状态栏的是它挖掉两道缝 */
  @Test fun everyIconUsesTheSameShape() {
    val res = File("src/main/res")
    for (f in all.flatMap { listOf("ic_launcher_fg_$it", "ic_mark_$it") } + "ic_launcher_mono") {
      val x = File(res, "drawable/$f.xml").readText()
      assertEquals(f, listOf("left", "right", "both"), Regex("pathData=\"@string/icon_(\\w+)\"").findAll(x).map { it.groupValues[1] }.toList())
    }
    for (n in all) assertTrue(n, "@drawable/ic_mark_$n\"" in File(res, "mipmap-anydpi/ic_launcher_$n.xml").readText())
    val fg = paint(icon("blue").foreground, 432)
    val mark = paint(app.getDrawable(id("drawable", "ic_mark_blue"))!!, 288)
    for (p in listOf(left, right, both)) near("整张", fg.at(p.first, p.second).toLong() and 0xFFFFFFFF, mark.at(p.first - 18, p.second - 18))
    val whole = paint(app.getDrawable(id("drawable", "ic_stat_vm"))!!, 216)  // 54 个单位，从 (27, 26.6) 起
    var out = 0
    var same = 0
    for (y in 0 until 216) for (x in 0 until 216) if (Color.alpha(whole.getPixel(x, y)) == 255) {
      same++
      if (Color.alpha(fg.getPixel(x + 108, (y + 106.4).toInt())) == 0) out++
    }
    assertTrue("状态栏的伸到图形外面 $out / $same", same > 15000 && out < same / 100)
  }

  /** 24dp、2 倍屏：三块各是各的，缝是透明的 */
  @Test fun statusBarIconKeepsThreeParts() {
    for (px in listOf(36, 48, 72)) {
      val b = paint(app.getDrawable(R.drawable.ic_stat_vm)!!, px)
      for (c in 0 until px) for (r in 0 until px) b.getPixel(c, r).let { if (Color.alpha(it) != 0) assertEquals("只有白色", 255, Color.red(it)) }
      val row = (0 until px).map { Color.alpha(b.getPixel(it, px * 3 / 5)) > 127 }  // 横着切一刀
      assertEquals("$px：$row", 3, row.zipWithNext().count { (a, n) -> !a && n })
    }
  }

  /** 每个主题色都有自己的标志；清单里的入口用的是同一种颜色 */
  @Test fun everyAccentHasItsOwnMark() {
    for (a in ACCENTS) {
      val n = app.resources.getResourceEntryName(a.mark).removePrefix("ic_mark_")
      assertTrue(n, n in all)
      assertEquals("Icon" + n.replaceFirstChar { it.uppercase() }, a.entry)
    }
    assertEquals(4, ACCENTS.map { it.mark }.toSet().size)
  }

  @Test fun look() {
    val w = 1000
    val b = Bitmap.createBitmap(w, 620, Bitmap.Config.ARGB_8888)
    val c = Canvas(b)
    c.drawColor(0xFFE4E7F3.toInt())
    fun put(d: Drawable, x: Int, y: Int, px: Int, round: Float) {
      c.save()
      c.clipPath(android.graphics.Path().apply { addRoundRect(x.toFloat(), y.toFloat(), x + px.toFloat(), y + px.toFloat(), px * round, px * round, android.graphics.Path.Direction.CW) })
      val m = px / 4  // 108 里只露中间 72
      d.setBounds(x - m, y - m, x + px + m, y + px + m)
      d.draw(c)
      c.restore()
    }
    for ((k, n) in all.withIndex()) {
      val x = 30 + k * 240
      for (d in listOf(icon(n).background, icon(n).foreground)) {
        put(d, x, 30, 190, 0.27f)
        put(d, x, 240, 76, 0.5f)
        put(d, x + 90, 250, 52, 0.27f)
      }
      app.getDrawable(id("drawable", "ic_mark_$n"))!!.run {
        setBounds(x + 150, 250, x + 206, 306)
        draw(c)
      }
    }
    val tones = listOf(0xFFDCE6FF to 0xFF2B4C9B, 0xFFE4EBD3 to 0xFF47602A, 0xFFF6DDE6 to 0xFF8A3A58, 0xFF22304F to 0xFFB9CCFF, 0xFF2C3322 to 0xFFC9DDAA, 0xFF3B2530 to 0xFFFFB8CF)
    for ((k, t) in tones.withIndex()) {
      val x = 30 + k * 160
      put(android.graphics.drawable.ColorDrawable(t.first.toInt()), x, 350, 112, 0.27f)
      put(icon("blue").monochrome!!.mutate().apply { setTint(t.second.toInt()) }, x, 350, 112, 0.27f)
    }
    for ((k, t) in listOf(0xFF10131C to 0xFFFFFFFF, 0xFFFFFFFF to 0xFF202430).withIndex()) {
      c.drawRect(30f + k * 480, 490f, 490f + k * 480, 600f, android.graphics.Paint().apply { color = t.first.toInt() })
      var x = 50 + k * 480
      for (px in listOf(24, 36, 48, 72, 96)) {
        app.getDrawable(R.drawable.ic_stat_vm)!!.mutate().run {
          setTint(t.second.toInt())
          setBounds(x, 497, x + px, 497 + px)
          draw(c)
        }
        x += px + 20
      }
    }
    save(b, "all")
  }
}
