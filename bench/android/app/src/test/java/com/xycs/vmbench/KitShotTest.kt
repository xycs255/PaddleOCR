package com.xycs.vmbench

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream
import java.time.Duration

/** 玻璃零件（ui/Kit.kt）全摆出来：浅色、深色、字 1.5 倍、320 宽。图在 app/build/ui-shots/parts-*.png。顺便量：能点的都不小于 44 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "+w390dp-h844dp-xhdpi")
class KitShotTest {
  @get:org.junit.Rule val close = CloseScreens()
  @org.junit.Before fun compose() = freshCompose()

  @Composable private fun One() = SubPage("零件", "主力机 · Android 17", who = "主力机", actions = { RoundButton(Ic.History, "使用记录", {}) }, bottom = { MainButton("创建并开机", {}, Modifier.fillMaxWidth()) }) {
    item {
      GlassCard(gap = 14.dp) {
        CardHead("位置", "误差约 3 公里", Tile(Ic.Pin, TileColor.Blue))
        Seg(listOf("关闭", "指定", "大致", "精确"), 2, {})
        Seg(listOf("自动", "2 GB", "4 GB"), 0, {}, off = setOf(2))
      }
    }
    item { GroupLabel("系统", right = "3 个") }
    item {
      GlassGroup {
        GlassRow("隐私权限", sub = "正在使用位置", tile = Tile(Ic.ShieldCheck, TileColor.Blue), onClick = {})
        GlassRow("快照", value = "3 份", tile = Tile(Ic.History, TileColor.Indigo), onClick = {})
        GlassRow("Android 17", sub = "1.9 GB · 1 台使用中", lead = { VersionTile("17") }, end = { SmallButton("下载", {}) })
        GlassRow("OxygenOS 16", sub = "厂商系统", lead = { VersionTile("16", maker = true) }, value = "不可用", enabled = false, onClick = {})
        GlassRow("测试机", sub = "Android 14 · 已关机", lead = { WallAvatar("b", "14") }, onClick = {})
        SwitchRow("屏幕常亮", true, {}, tile = Tile(Ic.Sun, TileColor.Purple))
        SwitchRow("开机完成通知", false, {}, sub = "仅在后台时通知", tile = Tile(Ic.Bell, TileColor.Pink), tag = "重启后生效")
        PickRow("跟随系统", true, {}, sub = "当前为简体中文")
        PickRow("English", false, {})
        GlassRow("删除虚拟机", red = true, onClick = {}, arrow = false)
      }
    }
    item { NoteText("不影响虚拟机内的系统语言") }
  }

  @Composable private fun Two() = TabPage("设置", { RoundButton(Ic.Plus, "新建", {}) }) {
    item { InUseBar(Ic.Pin, "正在使用位置", "3 分钟", {}) }
    item {
      val p = LocalPal.current
      val s = Series(40).apply { for (i in 0 until 40) push(floatArrayOf(18f, 22f, 15f, 30f, 41f, 26f, 19f, 24f)[i % 8]) }
      Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        StatCard("处理器", "18", "%", Modifier.weight(1f), chart = { Sparkline(s, p.accent, Brush.verticalGradient(listOf(p.accent.copy(alpha = 0.28f), p.accent.copy(alpha = 0.04f))), 30.dp, yMax = 60f) })
        StatCard("内存", "3.1", "/ 5 GB", Modifier.weight(1f), bar = 0.62f)
      }
    }
    item { NumCells(listOf("2.0 GB" to "占用", "1 台" to "使用中", "3 份" to "快照")) }
    item { StackBar(listOf(Part("系统", 50, TileColor.Blue), Part("数据", 30, TileColor.Purple), Part("其他", 10, TileColor.Grey))) }
    item {
      Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        GlassButton("重启", {}, Modifier.weight(1f))
        GlassButton("删除", {}, Modifier.weight(1f), red = true)
        MainButton("开机", {}, Modifier.weight(1f), enabled = false)
      }
    }
    item { WarnCard("请勿刷入真机", "仅用于虚拟机") }
    item {
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Ring(0.42f, size = 110.dp, stroke = 9.dp, desc = "已下载 42%") { Txt("42%", Ty.Num) }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
          StateChip("可开机")
          DotText("运行中", LocalPal.current.green)
          Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StepDot(true, false, 1)
            StepDot(false, true, 2)
            StepDot(false, false, 3)
            StepDot(false, true, null)
          }
          SoftTag("重启后生效")
        }
      }
    }
    item { Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { for (f in PhoneFace.entries) PhonePicture(f, 48.dp, step = 3) } }
    item { AppTextField("", {}, hint = "搜索设置", modifier = Modifier.fillMaxWidth()) }
    item { EmptyState(Ic.History, "没有使用记录") }
    item { Row { Txt("", Ty.Sub, modifier = Modifier.width(1.dp)) } }
  }

  private fun shot(name: String, page: @Composable () -> Unit) {
    val a = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
    val k = a.resources.configuration
    a.setContent { AppTheme(k.uiMode and 0x30 == 0x20) { page() } }
    repeat(3) {
      androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
      shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
    }
    val w = k.screenWidthDp * 2
    val h = 2400
    val root = a.window.decorView
    root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
    root.layout(0, 0, w, h)
    val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    root.draw(Canvas(b))
    File("build/ui-shots").mkdirs()
    FileOutputStream(File("build/ui-shots", "parts-$name.png")).use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    val small = ArrayList<String>()
    var taps = 0
    fun walk(n: SemanticsNode) {
      if (n.config.contains(SemanticsActions.OnClick)) {
        taps++
        if (n.size.width < 88 || n.size.height < 88) small += "${n.config} ${n.size}"
        assertTrue("伸到屏幕外面了：${n.config}", n.boundsInRoot.left >= 0 && n.boundsInRoot.right <= w)
      }
      n.children.forEach(::walk)
    }
    fun views(v: View) {
      if (v is androidx.compose.ui.node.RootForTest) walk(v.semanticsOwner.rootSemanticsNode)
      if (v is android.view.ViewGroup) for (i in 0 until v.childCount) views(v.getChildAt(i))
    }
    views(root)
    assertTrue(taps > 3)
    assertEquals("能点的至少 44", emptyList<String>(), small)
  }

  private fun both(tag: String) {
    shot("$tag-lang") { LanguageScreen() }
    shot("$tag-1") { One() }
    shot("$tag-2") { Two() }
  }

  @Test fun light() = both("light")

  @Test @Config(qualifiers = "+night") fun dark() = both("dark")

  @Test @Config(qualifiers = "+w320dp-h640dp-xhdpi", fontScale = 1.5f) fun narrowBig() = both("big")
}
