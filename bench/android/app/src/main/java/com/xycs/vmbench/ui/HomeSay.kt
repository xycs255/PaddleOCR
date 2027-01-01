package com.xycs.vmbench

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
