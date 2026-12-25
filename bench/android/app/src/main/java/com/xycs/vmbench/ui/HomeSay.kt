package com.xycs.vmbench

// 首页最上面那句话（v147 样稿第 5 节「首页那句话」）：纯函数，不碰引擎和界面。HomeSayTest 逐条盯着。

enum class SayRun { Off, Booting, On, Stopping }

/** 第二行里的一段；amber = 放进琥珀字块（真的在读的东西） */
data class SayPart(val text: String, val amber: Boolean = false)

data class Say(val first: String, val second: List<SayPart>) {
  /** 读屏念的整句 */
  val spoken: String get() = first + second.joinToString("") { it.text }
}

/** 名字放进大字里：汉字算 1，半角算半个，超过 6 个就留 5 个加省略号 */
fun sayName(name: String): String {
  fun w(cp: Int) = if (cp < 0x2E80) 1 else 2
  val cps = name.codePoints().toArray()
  if (cps.sumOf(::w) <= 12) return name
  val b = StringBuilder()
  var n = 0
  for (cp in cps) {
    n += w(cp)
    if (n > 10) break
    b.appendCodePoint(cp)
  }
  return b.toString().trimEnd() + "…"
}

/**
 * 从上到下第一条符合的。vms = 一共几台；name = 说的是哪台；known = 问得到它在读什么（渲染器太旧时问不到，不能写「没在读」）；
 * openLoc = 定位开给它了（大概或真实）。一台都没有时返回 null
 */
fun homeSay(vms: Int, name: String, run: SayRun, reading: Reading = Reading(), openLoc: Boolean = false, known: Boolean = true): Say? {
  if (vms <= 0) return null
  val n = sayName(name)
  fun plain(a: String, b: String) = Say(a, listOf(SayPart(b)))
  if (run == SayRun.Off) return when (vms) {
    1 -> plain("${n}关着，", "什么都没在读")
    2 -> plain("两台都关着，", "什么都没在读")
    else -> plain("$vms 台都关着，", "什么都没在读")
  }
  val loc = reading.loc != LocRead.None
  val things = listOfNotNull(if (loc) "位置" else null, if (reading.camera) "镜头" else null, if (reading.sensors) "晃动" else null)
  if (things.isNotEmpty()) {
    val first = "${n}正在读取"
    return when (things.size) {
      1 -> Say(first, listOf(SayPart("你的"), SayPart(when (reading.loc) {
        LocRead.Fine -> "准确位置"
        LocRead.Coarse -> "大概位置"
        LocRead.None -> things[0]
      }, true)))
      2 -> Say(first, listOf(SayPart("你的"), SayPart(things[0], true), SayPart("和"), SayPart(things[1], true)))
      else -> Say(first, listOf(SayPart(things.joinToString("、"), true)))
    }
  }
  return when {
    run == SayRun.Booting -> plain("${n}正在开机，", if (known) "现在什么都没在读" else "暂时看不到它在读什么")
    run == SayRun.Stopping -> plain("${n}正在关机，", if (known) "现在什么都没在读" else "暂时看不到它在读什么")
    !known -> plain("暂时看不到", "它在读什么")
    openLoc -> plain("${n}开着，", "现在没在读你的位置")
    else -> plain("${n}开着，", "它拿不到你的位置")
  }
}
