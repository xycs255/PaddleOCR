package com.xycs.vmbench

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** 使用记录：怎么合、怎么收尾、留多久、存在哪 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UsageLogTest {
  private val L = UseKind.Exact
  private val C = UseKind.Camera

  @Test fun beginAndEnd() {
    var l = UsageLog.begun(emptyList(), L, 1000)
    l = UsageLog.begun(l, C, 2000)
    l = UsageLog.ended(l, L, 61_000)
    assertEquals(listOf(Use(L, 1000, 61_000), Use(C, 2000, 0)), l)
    assertEquals("没开始过的、已经停了的不动", l, UsageLog.ended(l, L, 70_000))
    assertEquals(l, UsageLog.ended(l, UseKind.Sensors, 70_000))
    // 停了不到 10 秒又用：同一次
    assertEquals(listOf(Use(L, 1000, 0), Use(C, 2000, 0)), UsageLog.begun(l, L, 71_000))
    assertEquals(3, UsageLog.begun(l, L, 71_001).size)
    // App 被杀过、没收尾的那条留着不知道什么时候停的，新的另记
    assertEquals(listOf(Use(L, 1000, 61_000), Use(C, 2000, 0), Use(C, 90_000, 95_000)), UsageLog.ended(UsageLog.begun(l, C, 90_000), C, 95_000))
  }

  @Test fun sevenDaysAndACap() {
    val now = 100L * 24 * 3600_000
    val old = Use(L, now - UsageLog.KEEP_MS - 60_000, now - UsageLog.KEEP_MS - 1)
    val edge = old.copy(end = now - UsageLog.KEEP_MS + 1)
    assertEquals(listOf(edge), UsageLog.trim(listOf(old, edge), now))
    val many = (0 until 600).map { Use(C, now - 1000 + it, now) }
    assertEquals(many.takeLast(UsageLog.MAX), UsageLog.trim(many, now))
  }

  @Test fun brokenLinesAreSkipped() = assertEquals(listOf(Use(L, 1, 2), Use(UseKind.Rough, 3, 0)), UsageLog.parse("L 1 2\n坏的\n\nX 1 2\nC 5\nl 3 0"))

  /** 一台一个文件，不在虚拟机的目录里；清除、删了那台都不留 */
  @Test fun onePerVmAndGoneWithIt() {
    StoreFixture.fresh()
    Robolectric.buildActivity(VmActivity::class.java).setup()
    val a = store.create("主力机")
    val b = store.create("测试机")
    val t = System.currentTimeMillis()
    UsageLog.begin(a.id, L, t - 5000)
    UsageLog.end(a.id, L, t)
    UsageLog.begin(b.id, C, t)
    assertEquals(listOf(Use(L, t - 5000, t)), UsageLog.list(a.id))
    assertEquals(listOf(Use(C, t, 0)), UsageLog.list(b.id))
    pass(0)
    assertTrue(UsageLog.rev > 0)
    val dir = File(RuntimeEnvironment.getApplication().noBackupFilesDir, "usage")
    assertEquals(setOf(a.id, b.id), dir.list()!!.toSet())
    assertFalse(dir.path.startsWith(a.dir.path))
    store.delete(a)
    UsageLog.clear(b.id)
    assertEquals(emptyList<Use>(), UsageLog.list(b.id))
    assertEquals(emptyList<String>(), dir.list()!!.toList())
    // 在界面上删虚拟机：不用等别的那台再用到位置，当场就没了
    val c = store.create("备用机")
    UsageLog.begin(c.id, L, t)
    assertEquals(1, UsageLog.list(c.id).size)
    deleteVmConfirm(c)
    AppState.dialog!!.onConfirm("")
    AppState.dialog = null
    UsageLog.list(b.id)  // 等后台写完
    assertEquals(emptyList<String>(), dir.list()!!.toList())
  }
}
