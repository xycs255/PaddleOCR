package com.xycs.vmbench

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream

/** 手机上「选的文件」：名字、大小、内容从这里来 */
class FakeDocs : ContentProvider() {
  companion object {
    val files = LinkedHashMap<String, Pair<String, ByteArray?>>()
    var read: () -> Unit = {}
    var written: File? = null
    val deleted = ArrayList<String>()
    fun add(id: String, name: String, body: ByteArray?): Uri {
      files[id] = name to body
      return Uri.parse("content://docs.test/$id")
    }
  }

  override fun onCreate() = true
  override fun query(u: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?): Cursor {
    val f = files[u.lastPathSegment]
    return MatrixCursor(p ?: arrayOf(OpenableColumns.DISPLAY_NAME)).apply {
      if (f != null) addRow(p!!.map { if (it == OpenableColumns.SIZE) f.second?.size else f.first })
    }
  }

  override fun openFile(u: Uri, mode: String): ParcelFileDescriptor {
    if (mode.contains('w')) {
      val t = File.createTempFile("out", null).apply { deleteOnExit() }
      written = t
      return ParcelFileDescriptor.open(t, ParcelFileDescriptor.MODE_WRITE_ONLY)
    }
    read()
    val b = files[u.lastPathSegment]?.second ?: throw java.io.FileNotFoundException("没有")
    val t = File.createTempFile("doc", null).apply { writeBytes(b); deleteOnExit() }
    return ParcelFileDescriptor.open(t, ParcelFileDescriptor.MODE_READ_ONLY)
  }

  /** DocumentsContract.deleteDocument 走这里 */
  override fun call(method: String, arg: String?, extras: android.os.Bundle?): android.os.Bundle? {
    if (method.contains("deleteDocument")) deleted.add(method)
    return null
  }

  override fun getType(u: Uri): String? = null
  override fun insert(u: Uri, v: ContentValues?): Uri? = null
  override fun delete(u: Uri, s: String?, a: Array<String>?) = 0
  override fun update(u: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0
}

/** 发文件、取文件、装 APK 的整条路：引擎是真的，虚拟机是 GuestKit（脚本在本机 sh 里真跑） */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TransfersTest {
  private lateinit var k: GuestKit
  private lateinit var e: VmEngine
  private lateinit var c: VmConfig
  private val toasts = ArrayList<String>()
  private val saved = LinkedHashMap<String, Triple<String, String?, ByteArray>>()  // 名字 → 类型、目录、内容
  private var saveBreaksAt = -1

  private val host = object : Host {
    override fun pick(mimes: Array<String>, cb: (Uri) -> Unit) {}
    override fun pickMany(mimes: Array<String>, cb: (List<Uri>) -> Unit) {}
    override fun createDoc(name: String, cb: (Uri) -> Unit) {}
    override fun share(text: String, title: String) {}
    override fun copy(text: String) {}
    override fun saveText(name: String, text: String): Uri? = null
    override fun saveFile(name: String, mime: String, subDir: String?, write: (OutputStream) -> Unit): Uri? {
      val b = ByteArrayOutputStream()
      return try {
        write(object : OutputStream() {
          override fun write(x: Int) = b.write(x)
          override fun write(x: ByteArray, off: Int, len: Int) {
            if (saveBreaksAt >= 0 && b.size() + len > saveBreaksAt) throw java.io.IOException("write failed: ENOSPC (No space left on device)")
            b.write(x, off, len)
          }
        })
        saved[name] = Triple(mime, subDir, b.toByteArray())
        FakeDocs.add("s${saved.size}", name, b.toByteArray())
      } catch (x: Exception) {
        if (x is GuestShell.Cancelled) throw x
        null
      }
    }

    override fun shareFile(uri: Uri, title: String, mime: String) {}
    override fun toast(msg: String) {}
    override fun pipBlocked(): String? = null
    override fun enterPip(w: Int, h: Int) = false
    override fun relaunch(bootId: String?) {}
    override fun openUrl(url: String) {}
    override fun requestNotifications() {}
    override fun openDevSettings() {}
    override fun askLocation(fine: Boolean, cb: (Int) -> Unit) {}
    override fun askCamera(cb: (Boolean) -> Unit) {}
    override fun openAppInfo() {}
    override fun openLocationSettings() {}
    override fun screenshot(view: android.view.View?) {}
    override fun setLandscape(on: Boolean?) {}
  }

  private fun set(f: String, v: Any?) = VmEngine::class.java.getDeclaredField(f).run { isAccessible = true; set(e, v) }

  @Before fun setUp() {
    for (cl in listOf(VmEngine::class.java, VmStore::class.java)) cl.getDeclaredField("inst").run { isAccessible = true; set(null, null) }
    val app = RuntimeEnvironment.getApplication()
    Robolectric.setupContentProvider(FakeDocs::class.java, "docs.test")
    FakeDocs.files.clear()
    FakeDocs.read = {}
    e = VmEngine.get(app)
    engine = e
    AppState.host = host
    e.guest.pollMs = 10
    c = e.store.create("机")
    e.current = c
    k = GuestKit(e.shareDir())
    set("vm", k.process())
    set("console", java.io.OutputStreamWriter(k.vm.outputStream, "UTF-8"))
    e.stage = VmEngine.DONE
    e.addListener(object : VmEngine.Listener {
      override fun onChange() {}
      override fun onToast(msg: String) { toasts.add(msg) }
      override fun onResult(title: String, text: String) {}
      override fun onBooted(c: VmConfig) {}
    })
  }

  @After fun tearDown() {
    set("vm", null)
    Transfers.usable = { it.usableSpace }
    k.close()
  }

  private fun waitIdle() {
    var n = 0
    while (e.job != null && n++ < 3000) Thread.sleep(10)
    assertNull(e.job)
    Thread.sleep(50)
    shadowOf(Looper.getMainLooper()).idle()
    assertNull(Transfers.now)
    assertFalse(e.importing)
    assertEquals("共享目录要收拾干净", 0, File(e.shareDir(), ".run").list()?.size ?: 0)
  }

  private fun waitFor(what: () -> Boolean) {
    var n = 0
    while (!what() && n++ < 1000) Thread.sleep(10)
    assertTrue(what())
  }

  private fun log() = TransferLog.of(c.dir).list()
  private fun states() = log().map { it.state }

  /** 名字只许在传输记录里：引擎日志、控制台都不许有 */
  private fun assertNotLogged(vararg names: String) {
    val all = e.lines().joinToString("\n") + synchronized(k.console) { k.console.joinToString("\n") }
    for (n in names) assertFalse(all, all.contains(n))
  }

  // ---- 发 ----

  @Test fun sendsSeveralAndKeepsExisting() {
    val a = FakeDocs.add("1", "照片.jpg", "one".toByteArray())
    val b = FakeDocs.add("2", "照片.jpg", "two".toByteArray())
    Transfers.send(e, listOf(a, b))
    waitIdle()
    assertEquals("onetwo", k.guest("cd '${k.sd}/Download'; cat 照片.jpg '照片 (1).jpg'"))
    assertEquals(listOf(TransferLog.OK, TransferLog.OK), states())
    assertTrue(log()[1].note, log()[1].note.contains("照片 (1).jpg"))
    assertEquals(3, log()[0].size)
    assertEquals(listOf("2 个都放进了虚拟机的 Download"), toasts)
    assertNotLogged("照片")
  }

  @Test fun oneUnreadableFileDoesNotStopTheRest() {
    Transfers.send(e, listOf(FakeDocs.add("1", "坏.txt", null), FakeDocs.add("2", "好.txt", "ok".toByteArray())))
    waitIdle()
    assertEquals(listOf(TransferLog.FAIL, TransferLog.OK), states())
    assertEquals("读不到手机上的这个文件", log()[0].note)
    assertEquals("ok", k.guest("cat '${k.sd}/Download/好.txt'"))
    assertEquals(listOf("成功 1 个，失败 1 个，原因在传输记录里"), toasts)
  }

  @Test fun cancelStopsAndLeavesNothingHalfDone() {
    k.fake("mv", "case \$1 in *vmsend*) sleep 30;; esac; exec /bin/mv \"\$@\"")
    Transfers.send(e, listOf(FakeDocs.add("1", "a.txt", "x".toByteArray()), FakeDocs.add("2", "b.txt", "x".toByteArray())))
    waitFor { k.guest("ls -A '${k.sd}/Download'").contains("vmsend") }
    e.cancelJob()
    waitIdle()
    assertEquals(listOf(TransferLog.CANCEL, TransferLog.CANCEL), states())
    assertEquals("", k.guest("ls -A '${k.sd}/Download'"))
    assertEquals(listOf("发文件：已取消"), toasts)
  }

  @Test fun vmStoppingEndsTheBatch() {
    var n = 0
    FakeDocs.read = { if (++n == 2) set("vm", null) }
    Transfers.send(e, List(4) { FakeDocs.add("$it", "f$it", "x".toByteArray()) })
    waitIdle()
    assertEquals(listOf(TransferLog.OK, TransferLog.FAIL, TransferLog.FAIL, TransferLog.FAIL), states())
    assertTrue(log()[3].note, log()[3].note.contains("虚拟机停了"))
  }

  @Test fun fullPhoneIsRefusedUpFront() {
    Transfers.usable = { GuestFiles.SPARE + 5 }
    Transfers.send(e, listOf(FakeDocs.add("1", "a.txt", ByteArray(3))))
    waitIdle()
    assertTrue(log()[0].note, log()[0].note.contains("手机空间不够"))
    assertEquals("", k.guest("ls -A '${k.sd}/Download'"))
  }

  @Test fun busyGuestIsRefusedWithoutARecord() {
    e.ksuBusy = true
    Transfers.send(e, listOf(FakeDocs.add("1", "a", ByteArray(1))))
    Transfers.install(e, listOf(FakeDocs.add("1", "a", ByteArray(1))), null)
    assertNull(e.job)
    assertFalse(e.importing)
    assertEquals(0, log().size)
    e.ksuBusy = false
  }

  // ---- 取 ----

  private fun entries(): List<GuestFiles.Entry> {
    val d = GuestShell.raw(GuestFiles.downloadDir())
    return GuestFiles.parse(d, e.guest.run(GuestFiles.listScript(d), 20_000).out).items
  }

  @Test fun fetchesFilesAndFolders() {
    k.guest("cd '${k.sd}/Download'; mkdir 相册; printf x >相册/1; printf 'hello 你好' >'图 1.PNG'; : >空.txt")
    assertTrue(Transfers.fetch(e, entries()))
    waitIdle()
    assertEquals(setOf("相册.tar", "图 1.PNG", "空.txt"), saved.keys)
    assertArrayEquals("hello 你好".toByteArray(), saved["图 1.PNG"]!!.third)
    assertEquals("虚拟安卓", saved["图 1.PNG"]!!.second)
    assertEquals(0, saved["空.txt"]!!.third.size)
    assertTrue(saved["相册.tar"]!!.third.size >= 1024)
    assertTrue(log().all { it.state == TransferLog.OK && it.uri.startsWith("content://") && it.mime.isNotEmpty() })
    assertNotLogged("相册", "图 1")
  }

  @Test fun fetchFailuresSayWhy() {
    k.guest("cd '${k.sd}/Download'; head -c 200000 /dev/zero >a.bin; : >gone")
    val l = entries()
    k.guest("rm '${k.sd}/Download/gone'")
    saveBreaksAt = 100_000
    Transfers.fetch(e, l)
    waitIdle()
    assertEquals(0, saved.size)
    assertEquals(mapOf("a.bin" to "手机空间不够", "gone" to "虚拟机里已经没有它了"), log().associate { it.name to it.note })
  }

  /** 读的过程中文件变短了（虚拟机里还在写它）：不能当成取好了 */
  @Test fun sizeMismatchIsNotSaved() {
    k.guest("printf 12345 >'${k.sd}/Download/a.txt'")
    val l = entries()
    k.fake("cat", "case \$1 in *a.txt) printf 123; exit 0;; esac; exec /bin/cat \"\$@\"")
    Transfers.fetch(e, l)
    waitIdle()
    assertEquals(0, saved.size)
    assertTrue(log()[0].note, log()[0].note.contains("大小对不上"))
  }

  /** 安卓 10 以下：存到用户自己选的位置；没取成要把选位置时建的空文件删掉 */
  @Test fun fetchesIntoAChosenDocument() {
    k.guest("printf hello >'${k.sd}/Download/a.txt'")
    val l = entries()
    val to = FakeDocs.add("doc", "a.txt", ByteArray(0))
    FakeDocs.deleted.clear()
    Transfers.fetch(e, l, to)
    waitIdle()
    assertEquals("hello", FakeDocs.written!!.readText())
    assertEquals(0, saved.size)
    assertEquals(TransferLog.OK, log()[0].state)
    assertEquals(0, FakeDocs.deleted.size)
    k.guest("rm '${k.sd}/Download/a.txt'")
    Transfers.fetch(e, l, to)
    waitIdle()
    assertEquals(TransferLog.FAIL, log()[0].state)
    assertEquals(1, FakeDocs.deleted.size)
  }

  // ---- 装 ----

  @Test fun installsAndRunsAfter() {
    var after = 0
    FakeDocs.read = { assertTrue(e.importing) }
    e.importApk(FakeDocs.add("1", "机密名字.apk", GuestKit.apk("com.a", null, 1, 21))) { after++ }
    assertTrue(e.importing)
    waitIdle()
    assertEquals(1, after)
    assertEquals(listOf(TransferLog.OK), states())
    assertEquals(listOf("装好了"), toasts)
    assertNotLogged("机密名字")
    assertTrue(e.lines().any { it.contains("装 APK：成功 1 个，失败 0 个") })
  }

  @Test fun mixedPickGroupsSplitsAndReportsEach() {
    val docs = listOf(
      FakeDocs.add("1", "base.apk", GuestKit.apk("com.a", null, 1, 21)),
      FakeDocs.add("2", "新的.apk", GuestKit.apk("com.b", null, 1, 99)),
      FakeDocs.add("3", "split.apk", GuestKit.apk("com.a", "config.zh", 1, 21)),
      FakeDocs.add("4", "没了.apk", null),
      FakeDocs.add("5", "游戏.xapk", GuestKit.zip("g.apk", GuestKit.apk("com.g", null, 1, 21), "Android/obb/com.g/main.1.com.g.obb", "OBB".toByteArray())),
    )
    Transfers.install(e, docs, null)
    waitIdle()
    val l = log().associate { it.name to it }
    assertEquals(setOf("base.apk 等 2 个文件", "新的.apk", "没了.apk", "游戏.xapk"), l.keys)
    assertEquals(TransferLog.OK, l["base.apk 等 2 个文件"]!!.state)
    assertTrue(l["新的.apk"]!!.note.contains("API 99"))
    assertEquals(TransferLog.FAIL, l["没了.apk"]!!.state)
    assertEquals("装好了，数据包也放好了", l["游戏.xapk"]!!.note)
    assertEquals("OBB", k.guest("cat '${k.sd}/Android/obb/com.g/main.1.com.g.obb'"))
    assertEquals(2, Regex("install-commit").findAll(k.calls()).count())
    assertEquals(listOf("装好 2 个，2 个没装上，原因在传输记录里"), toasts)
  }

  @Test fun installFailureShowsTheReasonAndClearsImporting() {
    k.put("commit", "Failure [INSTALL_FAILED_VERSION_DOWNGRADE: com.a]\n")
    var after = 0
    e.importApk(FakeDocs.add("1", "a.apk", GuestKit.apk("com.a", null, 1, 21))) { after++ }
    waitIdle()
    assertEquals(0, after)
    assertTrue(toasts.toString(), toasts.single().startsWith("没装上：虚拟机里装的版本更新"))
    assertTrue(e.lines().any { it.contains("INSTALL_FAILED_VERSION_DOWNGRADE") })
  }

  @Test fun cancelingAnInstallAbandonsTheSession() {
    k.put("slow", "")
    Transfers.install(e, listOf(FakeDocs.add("1", "a.apk", GuestKit.apk("com.a", null, 1, 21))), null)
    waitFor { k.calls().contains("install-write") }
    Thread.sleep(100)
    e.cancelJob()
    waitIdle()
    assertEquals(listOf(TransferLog.CANCEL), states())
    assertTrue(k.calls(), k.calls().contains("pm install-abandon 1234567890"))
    assertFalse(k.calls().contains("commit"))
  }

  @Test fun vmStoppingWhileInstallingClearsImporting() {
    k.put("slow", "")
    Transfers.install(e, listOf(FakeDocs.add("1", "a.apk", GuestKit.apk("com.a", null, 1, 21))), null)
    waitFor { k.calls().contains("install-write") }
    set("vm", null)
    waitIdle()
    assertEquals(listOf(TransferLog.FAIL), states())
    assertTrue(log()[0].note, log()[0].note.contains("虚拟机停了"))
  }

  @Test fun deadConsoleFailsTheInstall() {
    k.dead = true
    e.guest.startTimeoutMs = 100
    Transfers.install(e, listOf(FakeDocs.add("1", "a.apk", GuestKit.apk("com.a", null, 1, 21))), null)
    waitIdle()
    assertEquals(listOf(TransferLog.FAIL), states())
    assertTrue(log()[0].note, log()[0].note.contains("控制台没有响应"))
  }

  @Test fun anotherJobKeepsImportingFalse() {
    val go = java.util.concurrent.CountDownLatch(1)
    e.runJob("复制", { go.await() }, null)
    Transfers.install(e, listOf(FakeDocs.add("1", "a.apk", ByteArray(1))), null)
    assertFalse(e.importing)
    go.countDown()
    waitIdle()
    assertEquals(0, log().size)
  }
}
