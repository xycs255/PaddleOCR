package com.xycs.vmbench

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** 中文、英文两份文字对得上：文件一样多、键一样、占位符一样、键带自己那块的前缀，没写漏、没写错语言 */
class TextTest {
  private val res = File("src/main/res")
  private val files = listOf("base", "phone", "system", "setting", "engine")

  private fun load(dir: String, f: String): Map<String, String> {
    val d = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File(res, "$dir/strings_$f.xml")).documentElement
    val out = LinkedHashMap<String, String>()
    for (i in 0 until d.childNodes.length) {
      val n = d.childNodes.item(i) as? org.w3c.dom.Element ?: continue
      val name = n.getAttribute("name")
      assertTrue("$dir/$f 里有两个 $name", out.put(name, n.textContent) == null)
    }
    return out
  }

  private fun marks(s: String) = Regex("%\\d\\$\\w|%%").findAll(s).map { it.value }.sorted().toList()

  @Test fun bothLanguagesMatch() {
    val seen = HashSet<String>()
    for (f in files) {
      val en = load("values", f)
      val zh = load("values-zh", f)
      assertEquals("strings_$f.xml 两个语言的键", en.keys.toList(), zh.keys.toList())
      for ((k, v) in en) {
        assertTrue("$k 要以 ${f}_ 开头", k.startsWith(f + "_"))
        assertTrue("$k 写了两遍", seen.add(k))
        assertEquals("$k 的占位符", marks(v), marks(zh[k]!!))
        for (s in listOf(v, zh[k]!!)) assertTrue("$k 有占位符，百分号要写 %%：$s", marks(s).isEmpty() || '%' !in s.replace(Regex("%\\d\\$\\w|%%"), ""))
        assertTrue("$k 有没编号的占位符：$v", !Regex("%[sd]").containsMatchIn(v + zh[k]))
        assertTrue("$k 的英文里有中文：$v", k == "base_lang_zh" || v.none { it in '\u4e00'..'\u9fff' })
        assertTrue("$k 末尾有句号：${zh[k]}", !zh[k]!!.endsWith("。"))
      }
    }
  }
}
