package com.xycs.vmbench

import com.xycs.vmbench.lab.ActionRegistry
import com.xycs.vmbench.lab.LabSession
import com.xycs.vmbench.lab.ParamSpec
import com.xycs.vmbench.lab.Params
import com.xycs.vmbench.labapp.LabProtocol
import com.xycs.vmbench.labapp.LabSettings
import com.xycs.vmbench.labapp.SessionInfo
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

/** 远程测试页的纯逻辑和文案表（文案在资源里，所以要 Robolectric）。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LabUiLogicTest {
  @Before fun words() = Words.init(RuntimeEnvironment.getApplication())

  private fun src(rel: String): String {
    val f = File("src/main/java/com/xycs/vmbench/$rel")
    assertTrue("找不到 ${f.absolutePath}", f.isFile)
    return f.readText()
  }

  @Test fun startPanelDefaultsNeverInherit() {
    val c = LabLogic.initialChoice()
    assertEquals(linkedSetOf("T0", "T1"), c.tiers())
    assertFalse(c.t2)
    assertFalse(c.tr)
    assertFalse(c.ramp)
    assertEquals(30, c.minutes)
    // 上一次勾过也不继承：每次都是一个新的 initialChoice
    val used = c.withT2(true).withRamp(true).copy(tr = true)
    assertTrue(used.ramp && used.tr && used.t2)
    assertEquals(LabLogic.initialChoice(), LabLogic.initialChoice())
    assertFalse(LabLogic.initialChoice().ramp)
  }

  @Test fun rampNeedsHeavyTier() {
    val c = LabLogic.initialChoice()
    assertFalse("T2 没勾时 ramp 勾不上", c.withRamp(true).ramp)
    val on = c.withT2(true).withRamp(true)
    assertTrue(on.ramp)
    assertFalse("关掉 T2，ramp 一起关", on.withT2(false).ramp)
    assertTrue(LabLogic.MINUTES.containsAll(listOf(15, 30, 60)) && LabLogic.MINUTES.size == 3)
  }

  @Test fun rootTierNeedsSu() {
    assertTrue(LabLogic.trAvailable(false))
    assertTrue(LabLogic.trAvailable(true))
  }

  @Test fun tokenPrefixRule() {
    assertNull(LabLogic.tokenPrefixError("github_pat_11ABCDEF_canaryCANARY"))
    assertEquals("classic", LabLogic.tokenPrefixError("ghp_canary0123456789"))
    assertEquals("empty", LabLogic.tokenPrefixError(""))
    assertEquals("bad_prefix", LabLogic.tokenPrefixError(" github_pat_x"))
    assertEquals("bad_prefix", LabLogic.tokenPrefixError("\ngithub_pat_x"))
    assertEquals("bad_prefix", LabLogic.tokenPrefixError("abc"))
    for (c in listOf("empty", "classic", "bad_prefix")) assertTrue(LabText.reason(c).isNotEmpty())
  }

  @Test fun textReturnNeedsPreview() {
    val d = LabSettings.defaults()
    assertFalse("没预览过不能打开", LabLogic.textToggleEnabled(d))
    assertTrue(LabLogic.textToggleEnabled(d.withTextPreviewed(true)))
    // 已经开着的（比如旧数据）可以关
    assertTrue(LabLogic.textToggleEnabled(d.withTextReturn(true)))
    assertEquals("text_not_previewed", d.withRepo("o", "r").withTextReturn(true).validate())
    assertTrue(LabText.reason("text_not_previewed").isNotEmpty())
  }

  @Test fun repoParsing() {
    assertEquals("a" to "b", LabLogic.parseRepo(" a/b "))
    assertNull(LabLogic.parseRepo("ab"))
    assertNull(LabLogic.parseRepo("a/b/c"))
    assertNull(LabLogic.parseRepo("/b"))
    assertNull(LabLogic.parseRepo("a/"))
    assertEquals("bad_owner", LabSettings.defaults().withRepo("a b", "c").validate())
  }

  @Test fun missingTellsWhatIsLeft() {
    val s = LabSettings.defaults().withRepo("o", "r")
    val on = SessionInfo.Builder().apply { tokenSet = true; keySet = true }.build()
    assertEquals("", LabLogic.missing(on, s, 35))
    assertTrue(LabLogic.missing(on, s, 24).contains("8.0"))
    assertTrue(LabLogic.missing(on, LabSettings.defaults(), 35).contains("仓库"))
    assertTrue(LabLogic.missing(SessionInfo.Builder().apply { keySet = true }.build(), s, 35).contains("令牌"))
    assertTrue(LabLogic.missing(SessionInfo.Builder().apply { tokenSet = true }.build(), s, 35).contains("密钥"))
  }

  @Test fun everyEndReasonHasChineseText() {
    for (r in LabSession.EndReason.values()) {
      val t = LabText.endReason(r.code)
      assertTrue("${r.code} 没有专门文案", t.isNotEmpty() && !t.startsWith("已结束（"))
    }
    assertEquals("", LabText.endReason(""))
  }

  @Test fun everyBlockedCodeHasChineseText() {
    val fields = LabProtocol::class.java.fields.filter { it.type == String::class.java && it.name.startsWith("B_") }
    assertTrue(fields.size >= 17)
    for (f in fields) {
      val code = f.get(null) as String
      assertTrue("$code 没有文案", LabText.blockedKeys().contains(code))
      assertFalse(LabText.blocked(code).startsWith("被拒绝（"))
    }
    assertEquals(fields.size, LabText.blockedKeys().size)
  }

  @Test fun noEmptyOrDuplicateTexts() {
    val all = ArrayList<String>()
    for (k in LabText.endKeys()) all.add(LabText.endReason(k))
    for (k in LabText.blockedKeys()) all.add(LabText.blocked(k))
    for (k in LabText.checkKeys()) all.add(LabText.check(k))
    for (t in all) assertTrue(t.isNotBlank())
    // 同一张表里不能有两个键是同一句话（会让用户分不清）
    for (keys in listOf(LabText.endKeys().map { LabText.endReason(it) }, LabText.blockedKeys().map { LabText.blocked(it) }, LabText.checkKeys().map { LabText.check(it) })) {
      assertEquals(keys.size, keys.toSet().size)
    }
    for (k in LabText.reasonKeys()) assertTrue("$k", LabText.reason(k).isNotBlank())
  }

  @Test fun serviceSideFailureCodesAreCovered() {
    // :lab 一侧（S）通知里用的原因码：每个都要在界面这张表里
    val endText = src("labapp/proc/EndText.java")
    val codes = Regex("case \"([a-z_]+)\"").findAll(endText).map { it.groupValues[1] }.toList()
    assertTrue(codes.size >= 20)
    for (c in codes) assertTrue("$c 界面没有文案", !LabText.endReason(c).startsWith("已结束（"))
    // 检查清单里写死的字符串（名字和码）
    val lits = ArrayList<String>()
    for (f in listOf("labapp/proc/LabAdmin.java", "labapp/proc/GithubProbe.java"))
      for (line in src(f).lines().filter { it.contains("new LabControl.Check(") })
        lits.addAll(Regex("\"([a-z_]+)\"").findAll(line).map { it.groupValues[1] })
    assertTrue(lits.isNotEmpty())
    for (c in lits) assertTrue("检查项/码 $c 界面没有文案", LabText.checkKeys().contains(c) || LabText.reasonKeys().contains(c) || LabText.endKeys().contains(c))
    // 客户端和服务返回给界面的失败码
    for (f in listOf("labapp/LabSettings.java"))
      for (c in Regex("return \"([a-z_]+)\"").findAll(src(f)).map { it.groupValues[1] })
        assertTrue("$c 没有文案", LabText.reason(c).isNotEmpty() && LabText.reasonKeys().contains(c))
  }

  @Test fun everyActionHasDescription() {
    for (s in ActionRegistry.all()) assertTrue("${s.name} 没有说明", LabText.actionDesc(s.name).isNotBlank())
    assertEquals(ActionRegistry.all().size, LabText.actionKeys().size)
  }

  @Test fun localActionsExcludeProcessOnlyOnes() {
    val names = LabLogic.localActions().values.flatten().map { it.name }
    assertTrue(names.contains("lab.ping"))
    assertTrue(names.contains("vm.boot"))
    for (n in listOf("lab.off", "lab.selftest", "history.list", "cancel", "root.virt", "root.sample")) assertFalse("$n 不该能本机试跑", names.contains(n))
    assertFalse("TR 档整个不出现", LabLogic.localActions().containsKey("TR"))
    assertEquals(listOf("T0", "T1", "T2"), LabLogic.localActions().keys.toList())
  }

  @Test fun defaultParamsAlwaysValidate() {
    for (s in ActionRegistry.all()) {
      val d = LabLogic.defaultParams(s) ?: continue
      Params.validate(s, d)
    }
    assertNull("必填参数没有默认值", LabLogic.defaultParams(ActionRegistry.get("cancel")!!))
  }

  @Test fun parseParam() {
    val i = ParamSpec.intP("n", 2, 5, 3)
    assertEquals(4, LabLogic.parseParam(i, " 4 "))
    assertNull(LabLogic.parseParam(i, "9"))
    assertNull(LabLogic.parseParam(i, "x"))
    val e = ParamSpec.enumP("m", "a", "a", "b")
    assertEquals("b", LabLogic.parseParam(e, "b"))
    assertNull(LabLogic.parseParam(e, "c"))
    val b = ParamSpec.boolP("f", false)
    assertEquals(true, LabLogic.parseParam(b, "开"))
    assertNull(LabLogic.parseParam(b, "也许"))
    val s = ParamSpec.strP("v", "^(first|[a-z0-9]{4,32})$", "first", false)
    assertEquals("first", LabLogic.parseParam(s, "first"))
    assertNull(LabLogic.parseParam(s, "A B"))
    for (p in listOf(i, e, b, s)) assertTrue(LabLogic.paramHint(p).isNotEmpty())
  }

  /** 英文也一样：每个都有，同一张表里不重样，没有中文 */
  @Test @Config(qualifiers = "+en") fun englishTexts() {
    val t = listOf(LabText.endKeys().map { LabText.endReason(it) }, LabText.blockedKeys().map { LabText.blocked(it) }, LabText.checkKeys().map { LabText.check(it) },
      LabText.reasonKeys().map { LabText.reason(it) }, LabText.actionKeys().map { LabText.actionDesc(it) })
    for (k in t.take(3)) assertEquals(k.size, k.toSet().size)
    for (x in t.flatten()) assertTrue(x, x.isNotBlank() && x.none { it in '\u4e00'..'\u9fff' })
    assertEquals("47 min 12 sec", LabLogic.remaining(47 * 60_000L + 11_500))
  }

  @Test fun formatting() {
    assertEquals("47 分 12 秒", LabLogic.remaining(47 * 60_000L + 11_500))
    assertEquals("35 秒", LabLogic.remaining(34_200))
    assertEquals("0 秒", LabLogic.remaining(-5))
    assertEquals("420 毫秒", LabLogic.duration(420))
    assertEquals("1.5 秒", LabLogic.duration(1500))
    assertEquals("a=1  b=2", LabLogic.metricsLine(linkedMapOf("a" to 1, "b" to 2)))
    assertTrue(LabLogic.metricsLine((1..9).associate { "k$it" to it }).contains("共 9 项"))
  }

  @Test fun tokenAndKeyLinesNeverCarrySecrets() {
    val none = SessionInfo.off()
    assertEquals("未设置", LabLogic.tokenLine(none))
    assertEquals("未生成", LabLogic.keyLine(none))
    val set = SessionInfo.Builder().apply { tokenSet = true; tokenLast4 = "ab12"; keySet = true; kid = "k3" }.build()
    assertEquals("末 4 位 ab12", LabLogic.tokenLine(set))
    assertEquals("k3 已生成", LabLogic.keyLine(set))
  }

  @Test fun uiFilesKeepSecretsOutOfSavedStateAndDialogs() {
    val files = listOf("ui/LabUi.kt", "ui/RemoteLabScreen.kt", "ui/RemoteLabParts.kt", "ui/RemoteLabSecretsScreen.kt", "ui/SecretField.kt", "ui/SecureWindow.kt")
    for (f in files) {
      val t = src(f)
      assertFalse("$f 不该用 rememberSaveable", t.contains("rememberSaveable"))
      assertFalse("$f 不该用 savedInstanceState", t.contains("savedInstanceState"))
      for (line in t.lines().filter { Regex("AppState\\.(alert|confirm|ask|choose)").containsMatchIn(it) })
        assertFalse("$f 的对话框那行带令牌/密钥变量：$line", Regex("token|key", RegexOption.IGNORE_CASE).containsMatchIn(line.replace(Regex("R\\.string\\.\\w+"), "")))
    }
    assertTrue(src("ui/SecretField.kt").contains("PasswordVisualTransformation"))
    assertTrue(src("ui/RemoteLabScreen.kt").contains("SecureWindow("))
    assertTrue(src("ui/RemoteLabSecretsScreen.kt").contains("SecureWindow("))
  }

  @Test fun developerEntryOnlyWatches() {
    // 「开发者选项」里的入口行只旁观：打开它不能把 :lab 拉起来
    val t = src("ui/RemoteLabScreen.kt").substringAfter("fun RemoteLabEntry()").substringBefore("fun RemoteLabScreen()")
    assertTrue(t.contains("rememberInfo(watchOnly = true)"))
  }

  @Test fun noPersistedSwitch() {
    // 开关不存盘：界面文件里没有任何写 SharedPreferences 的地方
    for (f in listOf("ui/LabUi.kt", "ui/RemoteLabScreen.kt", "ui/RemoteLabParts.kt", "ui/RemoteLabSecretsScreen.kt")) {
      val t = src(f)
      assertFalse(f, t.contains("prefs()"))
      assertFalse(f, t.contains("SharedPreferences"))
      assertFalse(f, t.contains("getSharedPreferences"))
    }
    assertNotNull(LabLogic.initialChoice())
  }
}
