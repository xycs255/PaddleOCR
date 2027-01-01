package com.xycs.vmbench

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 名字缩写、「正在使用」从什么时候起、开机六步 */
class HomeSayTest {
  @Test fun longNames() {
    assertEquals("主力机主力机", sayName("主力机主力机"))
    assertEquals("主力机主力…", sayName("主力机主力机主"))
    assertEquals("Pixel 9 test", sayName("Pixel 9 test"))
    assertEquals("Pixel 9 Pr…", sayName("Pixel 9 Pro XL"))
    assertEquals("😀😀😀😀😀…", sayName("😀".repeat(8)))  // 不把一个表情切成两半
  }

  @Test fun startTimeStaysWhileItKeepsReading() {
    val a = Reading().next(LocRead.Coarse, false, false, 100)
    assertEquals(100, a.locSince)
    assertTrue(a.any)
    val b = a.next(LocRead.Coarse, true, false, 200)
    assertEquals(100, b.locSince)
    assertEquals(200, b.cameraSince)
    assertEquals(300, b.next(LocRead.Fine, true, false, 300).locSince)
    val c = b.next(LocRead.None, false, false, 400)
    assertEquals(Reading(), c)
    assertFalse(c.any)
    assertEquals(500, c.next(LocRead.Coarse, false, false, 500).locSince)
  }

  /** 换了相机、多开了一样传感器：一直在读，开始时间不变，可是写的内容变了，读取条要跟着变 */
  @Test fun whatItReadsIsPartOfTheReading() {
    val a = Reading().next(LocRead.None, true, true, 100, "后置相机", "加速度计 50 次/秒")
    val b = a.next(LocRead.None, true, true, 200, "前置相机", "加速度计 50 次/秒、陀螺仪 50 次/秒")
    assertFalse(a == b)
    assertEquals(listOf("前置相机", "加速度计 50 次/秒、陀螺仪 50 次/秒", 100L, 100L), listOf(b.cameraWhat, b.sensorsWhat, b.cameraSince, b.sensorsSince))
    assertEquals("没在用手机的相机就不写", Reading(), b.next(LocRead.None, false, false, 300, "图片代替相机", ""))
  }

  @Test fun sixSteps() {
    val at = (0 until VmEngine.STAGES.size).map { bootStep6(it) }
    assertEquals(at.sorted(), at)
    assertEquals(1, at.first())
    assertEquals(BOOT_STEPS.size, at.last())
    assertEquals(setOf(1, 2, 3, 4, 5, 6), at.toSet())
  }
}
