package com.xycs.vmbench

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** E 给 VmEngine 加的三个只读包装 + exists()：不改原来行为，查询没有 abortPlan 的副作用。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VmEngineLabGettersTest {
  private val app get() = RuntimeEnvironment.getApplication()

  @Before fun clean() {
    for (f in VmStore::class.java.declaredFields)
      if (java.lang.reflect.Modifier.isStatic(f.modifiers) && f.type == VmStore::class.java) {
        f.isAccessible = true
        f.set(null, null)
      }
    val inst = VmEngine::class.java.getDeclaredField("inst")
    inst.isAccessible = true
    inst.set(null, null)
    File(app.filesDir.path).listFiles()?.forEach { VmStore.deleteTree(it) }
    app.getSharedPreferences(VmStore.PREFS, 0).edit().clear().commit()
  }

  private fun prefs() = app.getSharedPreferences(VmStore.PREFS, 0)

  @Test fun existsOnlyAfterGet() {
    assertFalse(VmEngine.exists())
    VmEngine.get(app)
    assertTrue(VmEngine.exists())
  }

  @Test fun bootTagDefaultsToSeccomp() {
    assertEquals("seccomp", VmEngine.get(app).bootTag())
  }

  @Test fun perfPlanActiveFollowsTheStoredPlan() {
    val e = VmEngine.get(app)
    assertFalse(e.perfPlanActive())
    prefs().edit().putString("perfPlan", "restore=0;next=1;step=1;at=" + System.currentTimeMillis()).commit()
    assertTrue(e.perfPlanActive())
  }

  @Test fun anExpiredPlanIsNotActiveAndIsNotAbortedByTheQuery() {
    val e = VmEngine.get(app)
    val old = System.currentTimeMillis() - 31 * 60_000L
    val text = "restore=0;next=1;step=1;at=$old"
    prefs().edit().putString("perfPlan", text).putInt("runMode", 1).commit()
    assertFalse(e.perfPlanActive())
    // 只读：计划还在、运行模式没被改回去（activePlan() 会在这里 abortPlan）
    assertEquals(text, prefs().getString("perfPlan", null))
    assertEquals(1, prefs().getInt("runMode", -1))
  }

  @Test fun perfWaitRemainingIsNonNegative() {
    assertTrue(VmEngine.get(app).perfWaitRemainingSec() >= 0)
  }
}
