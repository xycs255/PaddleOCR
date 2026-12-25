package com.xycs.vmbench

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 首页那句话：样稿第 5 节一条一条对。【】里是琥珀字块 */
class HomeSayTest {
  private val rough = Reading(loc = LocRead.Coarse)
  private val fine = Reading(loc = LocRead.Fine)

  private fun say(vms: Int, run: SayRun, r: Reading = Reading(), open: Boolean = false, known: Boolean = true, name: String = "主力机"): String {
    val s = homeSay(vms, name, run, r, open, known)!!
    return s.first + "/" + s.second.joinToString("") { if (it.amber) "【${it.text}】" else it.text }
  }

  @Test fun allOff() {
    assertEquals("主力机关着，/什么都没在读", say(1, SayRun.Off))
    assertEquals("两台都关着，/什么都没在读", say(2, SayRun.Off))
    assertEquals("5 台都关着，/什么都没在读", say(5, SayRun.Off))
    assertNull(homeSay(0, "", SayRun.Off))
  }

  @Test fun oneThing() {
    assertEquals("主力机正在读取/你的【大概位置】", say(2, SayRun.On, rough, true))
    assertEquals("主力机正在读取/你的【准确位置】", say(1, SayRun.On, fine, true))
    assertEquals("主力机正在读取/你的【镜头】", say(1, SayRun.On, Reading(camera = true)))
    assertEquals("主力机正在读取/你的【晃动】", say(1, SayRun.On, Reading(sensors = true)))
  }

  @Test fun moreThings() {
    assertEquals("主力机正在读取/你的【位置】和【镜头】", say(1, SayRun.On, rough.copy(camera = true), true))
    assertEquals("主力机正在读取/你的【镜头】和【晃动】", say(1, SayRun.On, Reading(camera = true, sensors = true)))
    assertEquals("主力机正在读取/【位置、镜头、晃动】", say(1, SayRun.On, fine.copy(camera = true, sensors = true), true))
  }

  @Test fun quiet() {
    assertEquals("主力机开着，/现在没在读你的位置", say(1, SayRun.On, open = true))
    assertEquals("主力机开着，/它拿不到你的位置", say(1, SayRun.On))
  }

  @Test fun neverSaysNotReadingWhenItCannotTell() {
    for (open in listOf(true, false)) assertEquals("暂时看不到/它在读什么", say(1, SayRun.On, open = open, known = false))
    // 关着的一定没在读，不用问
    assertEquals("主力机关着，/什么都没在读", say(1, SayRun.Off, known = false))
  }

  @Test fun betweenOnAndOff() {
    assertEquals("主力机正在开机，/现在什么都没在读", say(2, SayRun.Booting))
    assertEquals("主力机正在关机，/现在什么都没在读", say(2, SayRun.Stopping))
    assertEquals("主力机正在读取/你的【准确位置】", say(2, SayRun.Stopping, fine, true))
  }

  @Test fun longNames() {
    assertEquals("主力机主力机", sayName("主力机主力机"))
    assertEquals("主力机主力…", sayName("主力机主力机主"))
    assertEquals("Pixel 9 test", sayName("Pixel 9 test"))
    assertEquals("Pixel 9 Pr…", sayName("Pixel 9 Pro XL"))
    assertEquals("😀😀😀😀😀…", sayName("😀".repeat(8)))  // 不把一个表情切成两半
    assertEquals("我的虚拟手…正在读取/你的【大概位置】", say(1, SayRun.On, rough, true, name = "我的虚拟手机二号"))
  }

  @Test fun spokenAsOneSentence() {
    assertEquals("主力机正在读取你的大概位置", homeSay(1, "主力机", SayRun.On, rough, true)!!.spoken)
    assertEquals("两台都关着，什么都没在读", homeSay(2, "主力机", SayRun.Off)!!.spoken)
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

  @Test fun sixSteps() {
    val at = (0 until VmEngine.STAGES.size).map { bootStep6(it) }
    assertEquals(at.sorted(), at)
    assertEquals(1, at.first())
    assertEquals(BOOT_STEPS.size, at.last())
    assertEquals(setOf(1, 2, 3, 4, 5, 6), at.toSet())
  }
}
