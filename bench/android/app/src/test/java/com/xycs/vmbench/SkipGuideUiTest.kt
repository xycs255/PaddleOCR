package com.xycs.vmbench

import android.os.Looper
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** 「跳过开机引导」从点那一行到放回去：内核是 sh 脚本，进虚拟机的脚本真跑，pm、settings 这些是假的 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SkipGuideUiTest {
  @get:Rule val vmDone = VmDone()
  private lateinit var c: VmConfig
  private lateinit var g: File
  private var said: String? = null
  private val e get() = engine

  @Before fun setUp() {
    val s = StoreFixture.fresh()
    val app = RuntimeEnvironment.getApplication()
    val d = File(StoreFixture.files(), "android14")
    d.mkdirs()
    for (p in listOf("READY", "system.img", "vendor.img", "product.img", "system_ext.img", "system_dlkm.img")) File(d, p).createNewFile()
    val lib = File(app.cacheDir, "lib")
    lib.mkdirs()
    app.applicationInfo.nativeLibraryDir = lib.path
    g = File(app.cacheDir, "guide")
    VmStore.deleteTree(g)
    g.mkdirs()
    SkipGuide.record = "$g/record"
    val id = s.create("主力机").id
    StoreFixture.reopen()
    engine = VmEngine.get(app)
    e.addListener(object : VmEngine.Listener {
      override fun onChange() {}
      override fun onResult(title: String, text: String) {}
      override fun onBooted(c: VmConfig) {}
      override fun onToast(msg: String) {
        said = msg
      }
    })
    c = e.store.find(id)
    c.ident = null
    e.guest.pollMs = 10
    script(File(lib, "libumlandroid.so"), "cat <<'E'\ninit: starting service 'bootanim'...\nsys.boot_completed=1\nE\nwhile :; do\nIFS= read -r -t 0.05 l || { [ $? -gt 128 ] && continue; exit 1; }\nprintf '%s\\n' \"\$l\"\n" +
      "case \"\$l\" in *'/.run/'*'/go.sh'*) i=\${l#*/.run/}; setsid env PATH=$g:\$PATH sh ${e.shareDir()}/.run/\${i%%/*}/go.sh >/dev/null 2>&1 </dev/null & ;;\n" +
      "*'reboot -p'*) sleep 0.2; echo 'reboot: Power down'; exit 0;; esac\ndone")
    script(File(g, "cmd"), "case \"$*\" in *SETUP_WIZARD*) exit;; esac\nguide() { [ ! -f $g/off ] || ! grep -q setup $g/off; }\n" +
      "case \"$2\" in resolve-activity) guide && echo com.meizu.setup/.Hello || echo com.meizu.flyme.launcher/.Launcher;;\n" +
      "query-activities) guide && printf 'priority=2 x\\ncom.meizu.setup/.Hello\\n'; [ -f $g/nodesk ] || printf 'priority=0 x\\ncom.meizu.flyme.launcher/.Launcher\\n';; esac")
    script(File(g, "settings"), "v=$1; shift; [ \"$1\" = --user ] && shift 2\ncase \$v in get) cat $g/s.$2 2>/dev/null || echo 0;; put) echo $3 >$g/s.$2;; esac")
    script(File(g, "pm"), "case $1 in disable) echo \"$4\" >>$g/off; echo 'new state: disabled';; default-state) rm -f $g/off; echo 'new state: default';; esac")
    script(File(g, "dumpsys"), "[ -f $g/dark ] || echo '  ResumedActivity: ActivityRecord{1a u0 com.meizu.setup/.Hello t3}'")
    for (n in listOf("am", "getprop")) script(File(g, n), "exit 0")
  }

  @After fun tearDown() {
    SkipGuide.record = "/data/.vm-guide"
    AppState.dialog = null
    if (e.running()) e.forceStop()
    until("停下") { !e.running() && !e.busy }
    Thread.sleep(200)
    shadowOf(Looper.getMainLooper()).idle()
  }

  private fun script(f: File, body: String) {
    f.writeText("#!/bin/bash\n$body\n")
    assertTrue(f.setExecutable(true))
  }

  private fun until(what: String, ok: () -> Boolean) {
    for (i in 0 until 2000) {
      if (ok()) return
      Thread.sleep(10)
      shadowOf(Looper.getMainLooper()).idle()
    }
    throw AssertionError("$what：$said")
  }

  private fun ask(): DialogSpec {
    until("空下来") { e.guideCannot(c) == null }
    AppState.dialog = null
    askGuide(c)
    until("问到") { AppState.dialog != null }
    return AppState.dialog!!
  }

  @Test fun fromTheRowToTheDesktopAndBack() {
    assertEquals("开机后可用", e.guideCannot(c))
    askGuide(c)
    assertTrue(AppState.dialog!!.let { it.title == "没问到" && it.message == "开机后可用" })
    AppState.dialog = null
    e.start(c)
    until("开机") { e.running() && e.stage >= 8 }

    // 没有别的桌面：说明原因，不给做的按钮
    File(g, "nodesk").writeText("")
    ask().let { assertTrue(it.title, it.title == "现在不能跳过" && it.message!!.contains("没有找到别的能当桌面的") && it.confirm == "知道了") }
    File(g, "nodesk").delete()
    File(g, "dark").writeText("")
    ask().let { assertTrue(it.message, it.title == "现在不能跳过" && it.message!!.contains("把屏幕点亮")) }
    File(g, "dark").delete()

    val d = ask()
    assertTrue(d.title, d.title == "跳过开机引导？" && d.message!!.contains("com.meizu.setup") && d.message!!.contains("com.meizu.flyme.launcher") && d.confirm == "跳过")
    assertFalse("没点确定以前什么也不改", File(g, "off").exists() || File(g, "record").exists())
    d.onConfirm("")
    until("跳过") { said == "已经跳过" }
    assertEquals("com.meizu.setup/com.meizu.setup.Hello\n", File(g, "off").readText())
    assertEquals("1\n1\n", File(g, "s.device_provisioned").readText() + File(g, "s.user_setup_complete").readText())

    val back = ask()
    assertTrue(back.title, back.title.contains("放回去") && back.confirm == "放回去")
    back.onConfirm("")
    until("放回去") { said == "引导放回去了" }
    assertFalse(File(g, "off").exists() || File(g, "record").exists())
    assertEquals("0\n0\n", File(g, "s.device_provisioned").readText() + File(g, "s.user_setup_complete").readText())

    // 说明给出以后它变了：不照旧的说明做
    val old = ask()
    File(g, "nodesk").writeText("")
    old.onConfirm("")
    until("没做") { said?.startsWith("没跳过：") == true }
    assertFalse(File(g, "off").exists())
  }
}
