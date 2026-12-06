package com.xycs.vmbench

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** 好几个导入的系统：v85 的单个 GSI 搬过来、编号、哪台用哪个、删了之后。数据都是编的。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GsiStoreTest {
  private val files: File get() = RuntimeEnvironment.getApplication().filesDir

  @Before fun clean() {
    for (f in VmStore::class.java.declaredFields)
      if (java.lang.reflect.Modifier.isStatic(f.modifiers) && f.type == VmStore::class.java) {
        f.isAccessible = true
        f.set(null, null)
      }
    files.listFiles()?.forEach { VmStore.deleteTree(it) }
    RuntimeEnvironment.getApplication().getSharedPreferences(VmStore.PREFS, 0).edit().clear().commit()
  }

  private fun fakeGsi(d: File, name: String) {
    d.mkdirs()
    File(d, "system.img").writeText("x")
    File(d, "INFO").writeText("$name（ext4，1200 MB）")
  }

  private fun store() = VmStore.get(RuntimeEnvironment.getApplication())

  @Test fun v85GsiIsMovedAndItsPhoneFollows() {
    fakeGsi(File(files, "gsi"), "lineage-21-arm64_bvN.img.xz")
    val vm = File(files, "vms/vm1").apply { mkdirs() }
    File(vm, "config.json").writeText("""{"name":"GSI 测试机","system":"gsi","created":1}""")
    RuntimeEnvironment.getApplication().getSharedPreferences(VmStore.PREFS, 0).edit().putBoolean("migrated83", true).commit()
    val s = store()
    assertFalse(File(files, "gsi").exists())
    assertEquals(listOf("g1"), s.gsis().map { it.id() })
    val c = s.list().single()
    assertEquals("gsi:g1", c.system)
    assertEquals("lineage-21-arm64_bvN", s.systemName(c))
    assertTrue(s.systemReady(c) || !s.image.ready())
    // 再导入一个：编号接着往下
    assertEquals("g2", s.newGsiSlot().id())
  }

  @Test fun severalAndDelete() {
    val s = store()
    val a = s.newGsiSlot()
    fakeGsi(a.dir, "a.img")
    val b = s.newGsiSlot()
    fakeGsi(b.dir, "system-td-arm64-ab-vanilla.img.xz")
    assertEquals(2, s.gsis().size)
    val c = s.create("机").apply { system = VmConfig.gsi(b.id()); save() }
    assertEquals(1, s.usersOf(b))
    assertEquals(0, s.usersOf(a))
    assertNotNull(s.gsiOf(c))
    b.delete()
    assertNull(s.gsiOf(c))
    assertEquals("导入的系统（已删除）", s.systemName(c))
    // 删过的编号不再用
    assertEquals("g3", s.newGsiSlot().id())
  }
}
