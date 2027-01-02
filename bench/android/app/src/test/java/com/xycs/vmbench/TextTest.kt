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

  /** 用到哪几个占位符。复数的几句连在一起看，同一个编号只算一次 */
  private fun marks(s: String) = Regex("%\\d\\$\\w|%%").findAll(s).map { it.value }.distinct().sorted().toList()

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
        for (s in listOf(v, zh[k]!!)) assertTrue("$k 没有占位符，取出来不换，百分号只写一个：$s", "%%" !in s || Regex("%\\d\\$").containsMatchIn(s))
        assertTrue("$k 有没编号的占位符：$v", !Regex("%[sd]").containsMatchIn(v + zh[k]))
        assertTrue("$k 的英文里有中文：$v", k == "base_lang_zh" || v.none { it in '\u4e00'..'\u9fff' })
        assertTrue("$k 末尾有句号：${zh[k]}", !zh[k]!!.endsWith("。"))
      }
    }
  }

  private val src = File("src/main/java/com/xycs/vmbench")

  /** 没人用的文字不留着（engine 那份由 SayTable 用，也算） */
  @Test fun everyTextIsUsed() {
    val all = (File("src/main/java").walk() + res.walk().filter { !it.name.startsWith("strings_") } + File("src/main/AndroidManifest.xml")).filter { it.extension in listOf("kt", "java", "xml") }.joinToString("\n") { it.readText() }
    val used = Regex("(?:R\\.(?:string|plurals)\\.|@(?:string|plurals)/)(\\w+)").findAll(all).map { it.groupValues[1] }.toSet()
    assertEquals(emptyList<String>(), files.flatMap { load("values", it).keys }.filter { it !in used })
  }

  // ---- ui/ 里没有写死的中文 ----

  private class Lit(val file: String, val text: String, val line: Int, val before: String, val after: String)

  /** 一个文件里的字符串（注释跳过）。before、after 是它左右紧挨着的代码，用来认「拿它做什么」 */
  private fun literals(f: File): List<Lit> {
    val s = f.readText()
    return Regex("\"\"\"[\\s\\S]*?\"\"\"|\"(?:[^\"\\\\\\n]|\\\\.)*\"|'(?:[^'\\\\\\n]|\\\\.)+'|/\\*[\\s\\S]*?\\*/|//[^\\n]*").findAll(s).filter { it.value[0] == '"' }.map { m ->
      val from = m.range.first
      Lit(f.name, m.value.trim('"'), s.substring(0, from).count { it == '\n' } + 1, s.substring(maxOf(0, from - 60), from).trimEnd(), s.substring(m.range.last + 1, minOf(s.length, m.range.last + 30)).trimStart())
    }.toList()
  }

  /** 拿来认引擎的话、切掉它的头尾：不显示 */
  private val look = Regex("(?:==|!=|startsWith\\(|endsWith\\(|contains\\(|removePrefix\\(|removeSuffix\\(|substringAfter\\(|substringBefore\\(|Regex\\(|Rule\\(|Said\\()$")
  private val looked = Regex("^(?:!?in\\b|->|to R\\.)")
  /** 引擎的活叫什么、为什么停：进日志、拿来判断，界面上经过 jobText、jobName、engineNote */
  private val job = Regex("(?:runJob\\(|stopActive\\(|cancel\\(|const val JOB =)$")

  /** 整个文件都是对照表或搜索用的别名；或者只有这几个字。加新的要写为什么不显示 */
  private val okFiles = mapOf(
    "Said.kt" to "引擎的话对到资源上", "SystemWords.kt" to "同上", "SettingsSearch.kt" to "搜索认的别的叫法，不显示", "DevTable.kt" to "同上",
  )
  private val okTexts = mapOf(
    "Actions.kt" to setOf("vm-日志-\${c.id}-\${stamp()}.txt", "\\n\\n==================== 以下是完整日志 ====================\\n\\n", "（\${Words.get(R.string.phone_tr_unread)}：\${e.message}）"),  // 日志的文件名和正文
    "LogsScreen.kt" to setOf("vm-日志-\${c.id}-"),
    "ImportScreen.kt" to setOf("==没导入成==\\n\${if (Importing.kind == RomLook.Kind.NOTHING) ", "zip 里没有要的文件", " else badWhy()}\\nApp 版本 \${engine.version()}\\n", "手机不让读这个文件了，请重新选一次"),  // 复制给我们看的原因；页面上写 sayWhy
    "ImportBackupScreen.kt" to setOf("打不开选的文件"),  // 进日志；页面上写 backupWhy
    "Shots.kt" to setOf("Pictures/灵卓", "Pictures/灵卓/\$name", "图片写不进去"),  // 相册里的文件夹名，换语言不换地方
    "RemoteLabSecretsScreen.kt" to setOf("远程测试密钥"),  // 剪贴板条目的名字，不显示
    "UsageScreen.kt" to setOf("M月d日 EEEE"), "VmFacts.kt" to setOf("\${t.get(Calendar.MONTH) + 1}月\${t.get(Calendar.DAY_OF_MONTH)}日"),  // 中文的日期写法，英文另有一种
    "HelpScreen.kt" to setOf("灵卓"),  // 手机上文件夹的名字
    "HomeScreen.kt" to setOf(" 原版"),  // 引擎给的系统名，切掉
    "SelfCheckScreen.kt" to setOf("先开机"),  // 和引擎说的原因一样，页面上写 whyText
    "Setup.kt" to setOf("复制「\${src.name}」", "创建「\${d.name}」"), "SnapshotActions.kt" to setOf("拍快照", "恢复快照"), "ScreenTools.kt" to setOf("要转屏"),  // 引擎的活叫什么、为什么停：进日志
    "VmActivity.kt" to setOf("（太长，前面的省略了）\\n"),  // 复制、分享出去的日志正文
  )

  /** 界面文字都进资源：ui/ 里剩下的中文只能是认引擎的话用的、搜索的别名、日志和文件名 */
  @Test fun noTextWrittenInCode() {
    val bad = ArrayList<String>()
    for (f in File(src, "ui").walk().filter { it.extension == "kt" }) {
      if (f.name in okFiles) continue
      val l = literals(f)
      for ((i, x) in l.withIndex()) {
        if (x.text.none { it in '\u4e00'..'\u9fff' } || look.containsMatchIn(x.before) || looked.containsMatchIn(x.after) || job.containsMatchIn(x.before)) continue
        // 「"通过", "过" ->」：和后面那个挨着，一起认
        if (x.after.startsWith(",") && generateSequence(i) { it + 1 }.takeWhile { it < l.size }.firstOrNull { !l[it].after.startsWith(",") }?.let { looked.containsMatchIn(l[it].after) } == true) continue
        if (okTexts[f.name]?.contains(x.text) == true) continue
        bad += "${f.name}:${x.line} ${x.text}"
      }
    }
    assertEquals("写死的中文，挪进 strings_*.xml：\n" + bad.joinToString("\n"), 0, bad.size)
  }
}
