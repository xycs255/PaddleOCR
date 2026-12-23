package com.xycs.vmbench

import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale

/**
 * 文件往来的三件活：发文件、取文件、装 APK。都经 [GuestShell] 看真实退出码，进度和取消走引擎的 runJob，
 * 每个文件一条传输记录（[TransferLog]）。文件名只进传输记录和界面，不进日志。
 */
object Transfers {
  /** 正在做的那一个（界面看它）；进度在 engine.jobDone / jobAll */
  class Now(val id: Long, val kind: String, val name: String, val index: Int, val total: Int, val phase: String)

  @Volatile
  var now: Now? = null
    private set

  /** 取回的文件放在手机 Download 下的这个目录 */
  const val PHONE_DIR = "虚拟安卓"

  /** 手机可用空间；测试里换成假的 */
  @JvmField
  internal var usable: (File) -> Long = { it.usableSpace }

  // ---- 发文件 ----

  fun send(e: VmEngine, uris: List<Uri>) {
    batch(e, "发文件", TransferLog.SEND, uris.size, { e.displayName(uris[it]) to sizeOf(e, uris[it]) }) { i, id, log ->
      val name = e.displayName(uris[i])
      val size = sizeOf(e, uris[i])
      room(e, maxOf(size, 0) * 2)  // 共享目录里中转一份，写进虚拟机的磁盘（也在手机上）又是一份
      e.guest.open().use { t ->
        val n = copyIn(e, uris[i], t.file("f0")) { e.jobStep(it, if (size > 0) maxOf(size, it) * 2 else 0) }
        log.edit(id) { it.size = n }
        room(e, n)
        phase("正在写进虚拟机")
        val r = try {
          t.exec(GuestFiles.sendScript(name, n), timeout(n)) { e.jobStep(n + num(t.file("n")), n * 2) }
        } catch (x: IOException) {
          // 脚本被杀在半路：把写到一半的清掉。没开始跑（控制台被占着）就没有可清的
          if (t.file("pid").exists()) quiet { e.guest.run(GuestFiles.cleanSendScript(), 10_000) }
          throw x
        }
        if (r.rc != 0) throw IOException(GuestFiles.why(r.rc, r.errText(), true))
        val got = String(r.out, Charsets.UTF_8)
        log.edit(id) {
          it.state = TransferLog.OK
          it.note = if (got == name) "在虚拟机的 Download 里" else "在虚拟机的 Download 里，名字是「$got」"
        }
      }
    }
  }

  // ---- 取文件 ----

  /**
   * 取回到手机的 Download/虚拟安卓；文件夹打成 .tar。to = 用户自己选的位置（安卓 10 以下没有存储权限，只能这样，一次一个），
   * 这时 list 只能有一个。没能开始（有别的活在做）返回 false，已经提示过。
   */
  fun fetch(e: VmEngine, list: List<GuestFiles.Entry>, to: Uri? = null): Boolean {
    require(to == null || list.size == 1)
    var kept = false
    // 选位置时系统已经建好了一个空文件：不管在哪一步没做成，都把它删掉
    val end = { if (to != null && !kept) dropDoc(e, to) }
    val started = batch(e, "取回文件", TransferLog.FETCH, list.size, { GuestFiles.phoneName(list[it]) to (if (list[it].dir()) -1L else list[it].size) }, end) { i, id, log ->
      val f = list[i]
      e.guest.open().use { t ->
        val f0 = t.file("f0")
        val sizeFile = t.file("size")
        val free = (usable(e.shareDir()) - GuestFiles.SPARE) / 2  // 中转一份，Download 里一份
        val r = t.exec(GuestFiles.fetchScript(f, free), if (f.dir()) 3600_000 else timeout(f.size)) {
          val got = f0.length()
          val all = num(sizeFile)
          e.jobStep(got, if (all > 0) maxOf(all, got) * 2 else 0)
        }
        if (r.rc != 0) throw IOException(GuestFiles.why(r.rc, r.errText(), false))
        val n = f0.length()
        if (if (f.dir()) n < 1024 || n % 512 != 0L else n != num(sizeFile))
          throw IOException("大小对不上，没有取回（虚拟机里可能正在写它，等一会儿再试）")
        phase("正在存到手机")
        val name = GuestFiles.phoneName(f)
        val mime = mimeOf(name)
        val uri = toPhone(e, f0, n, name, mime, to)
        kept = true
        val shown = e.displayName(uri)
        log.edit(id) {
          it.state = TransferLog.OK
          it.size = n
          it.uri = uri.toString()
          it.mime = mime
          if (to == null) {
            it.name = shown
            it.note = "在手机的 Download/$PHONE_DIR 里"
          } else it.note = "存在你选的位置"
        }
      }
    }
    if (!started && to != null) dropDoc(e, to)
    return started
  }

  /** 把 f0 存成手机上的文件；中途出错、取消不留半截的（saveFile 自己会删，to 由 fetch 删） */
  private fun toPhone(e: VmEngine, f0: File, n: Long, name: String, mime: String, to: Uri?): Uri {
    val write = { o: OutputStream ->
      val got = f0.inputStream().use { copy(e, it, o) { d -> e.jobStep(n + d, n * 2) } }
      if (got != n) throw IOException("存到手机时大小对不上")
    }
    if (to != null) {
      (e.store.ctx.contentResolver.openOutputStream(to, "w") ?: throw IOException("选的位置写不了")).use(write)
      return to
    }
    var err: Throwable? = null
    val uri = AppState.host.saveFile(name, mime, PHONE_DIR) { o ->
      try {
        write(o)
      } catch (x: Throwable) {
        err = x  // saveFile 只提示不往外抛，这里记下真正的原因
        throw x
      }
    }
    return uri ?: throw (err ?: IOException("手机的 Download 存不了"))
  }

  private fun dropDoc(e: VmEngine, to: Uri) = quiet { DocumentsContract.deleteDocument(e.store.ctx.contentResolver, to) }

  // ---- 装 APK ----

  /** 装选中的 APK / 拆分包：先全部拷进来认清楚（同一个 App 的拆分包归到一起），再一个个装 */
  @JvmStatic
  fun install(e: VmEngine, uris: List<Uri>, after: Runnable?) {
    if (e.importing) return e.toast("上一个还在安装")
    e.guestBusy()?.let { return e.toast(it) }
    val c = e.current ?: return
    if (uris.isEmpty()) return
    var ok = 0
    var bad = 0
    var last = ""
    e.importing = true  // 远程实验室和各种测速看它；下面的 finally 是唯一的出口
    val started = e.runJob("装 APK", true, {
      val log = TransferLog.of(c.dir)
      var ids = LongArray(0)
      val codes = ArrayList<String>()
      try {
        val names = Array(uris.size) { e.displayName(uris[it]) }
        val sizes = LongArray(uris.size) { sizeOf(e, uris[it]) }
        ids = log.addAll(TransferLog.APK, names, sizes)
        val fail = { id: Long, why: String ->
          bad++
          last = why
          log.end(id, TransferLog.FAIL, why)
        }
        val info = e.guest.run("getprop ro.build.version.sdk; getprop ro.product.cpu.abilist", 30_000).outText().split("\n")
        val sdk = info[0].trim().toIntOrNull() ?: 0
        val abis = info.getOrElse(1) { "" }.split(",").map { it.trim() }.filter { it.isNotEmpty() }.ifEmpty { listOf("arm64-v8a") }
        room(e, sizes.sumOf { maxOf(it, 0) } * 2)
        e.guest.open().use { t ->
          val srcs = ArrayList<ApkBundle.Src>()
          val srcIds = ArrayList<Long>()
          for (i in uris.indices) {
            now = Now(ids[i], TransferLog.APK, names[i], i, uris.size, "正在拷贝")
            val f = t.file("in$i")
            try {
              val n = copyIn(e, uris[i], f) { e.jobStep(it, if (sizes[i] > 0) maxOf(sizes[i], it) else 0) }
              log.edit(ids[i]) { it.size = n }
              srcs.add(ApkBundle.Src(f, names[i]))
              srcIds.add(ids[i])
            } catch (x: Unreadable) {  // 这一个读不到，别的照装
              f.delete()
              fail(ids[i], x.message ?: "")
            }
          }
          phase("正在看包里有什么")
          e.jobStep(0, 0)
          val plans = ApkBundle.plan(srcs, t.file("in0").parentFile, sdk, abis, usable(e.shareDir()) - GuestFiles.SPARE) { e.jobStep(0, 0) }
          val mine = plans.map { p -> p.srcs.map { srcIds[it] } }
          plans.forEachIndexed { k, p ->  // 几个文件归成一个 App：记录也并成一条
            mine[k].drop(1).forEach(log::remove)
            log.edit(mine[k][0]) {
              it.name = p.name
              if (p.apks.isNotEmpty() && mine[k].size > 1) it.size = p.bytes()
            }
          }
          plans.forEachIndexed { k, p ->
            val id = mine[k][0]
            now = Now(id, TransferLog.APK, p.name, k, plans.size, "正在写进虚拟机")
            val why = p.problem ?: try {
              alive(e)
              installOne(e, t, p, codes)
            } catch (x: GuestShell.Cancelled) {
              throw x
            } catch (x: IOException) {
              reason(x)
            }
            if (why == null) {
              ok++
              log.end(id, TransferLog.OK, if (p.obbs.isEmpty()) "装好了" else "装好了，数据包也放好了")
            } else fail(id, why)
            (p.apks + p.obbs).forEach { it.delete() }  // 装完一个就腾出一份空间
          }
        }
      } catch (x: Throwable) {
        settle(log, ids, x)
        throw x
      } finally {
        now = null
        e.importing = false
        if (ok + bad > 0) e.post("装 APK：成功 $ok 个，失败 $bad 个" + if (codes.isEmpty()) "" else codes.joinToString("、", "（", "）"))
      }
    }, {
      e.toast(
        when {
          bad == 0 -> if (ok == 1) "装好了" else "$ok 个都装好了"
          ok == 0 && bad == 1 -> "没装上：$last"
          else -> "装好 $ok 个，$bad 个没装上，原因在传输记录里"
        },
      )
      if (ok > 0) after?.run()
    }, null)
    if (!started) e.importing = false
  }

  /** 装一个；装上了返回 null，没装上返回原因 */
  private fun installOne(e: VmEngine, t: GuestShell.Task, p: ApkBundle.Plan, codes: MutableList<String>): String? {
    room(e, p.bytes() + p.obbs.sumOf { it.length() })
    for (n in listOf("n", "sid")) t.file(n).delete()
    val total = p.bytes()
    val r = try {
      t.exec(ApkBundle.installScript(p.apks, t.guestDir()), 900_000 + total / 500) {
        val n = num(t.file("n")).toInt()
        if (n < p.apks.size) e.jobStep(p.apks.take(n).sumOf { it.length() }, if (p.apks.size > 1) total else 0)
        else {  // 写完了，剩下的是系统自己在装，没有进度可看
          phase("虚拟机正在安装")
          e.jobStep(0, 0)
        }
      }
    } catch (x: IOException) {
      val sid = num(t.file("sid"))
      if (sid > 0) quiet { e.guest.run("pm install-abandon $sid", 20_000) }  // 不收尾的话，写了一半的包会一直占着虚拟机的空间
      throw x
    }
    ApkBundle.verdict(r.rc, r.outText())?.let {
      codes.add(ApkBundle.code(r.outText()))
      return it
    }
    p.obbs.forEachIndexed { i, f ->
      phase("正在放数据包")
      e.jobStep(0, 0)
      val o = t.exec(GuestFiles.obbScript(p.pkg, f.name, p.obbNames[i], f.length()), timeout(f.length())) { e.jobStep(0, 0) }
      if (o.rc != 0) return "App 装好了，但数据包（OBB）没放进去：" + GuestFiles.why(o.rc, o.errText(), true)
    }
    return null
  }

  // ---- 共用 ----

  /** 一个个做：某一个失败了记下原因接着做下一个；取消、虚拟机停了就停下，没做的也记上 */
  private fun batch(e: VmEngine, what: String, kind: String, count: Int, about: (Int) -> Pair<String, Long>, end: () -> Unit = {}, one: (Int, Long, TransferLog) -> Unit): Boolean {
    e.guestBusy()?.let {
      e.toast(it)
      return false
    }
    val c = e.current ?: return false
    if (count == 0) return false
    var ok = 0
    var bad = 0
    var last = ""
    val send = kind == TransferLog.SEND
    return e.runJob(what, true, {
      val log = TransferLog.of(c.dir)
      var ids = LongArray(0)
      try {
        val all = List(count, about)
        ids = log.addAll(kind, Array(count) { all[it].first }, LongArray(count) { all[it].second })
        for (i in 0 until count) {
          now = Now(ids[i], kind, all[i].first, i, count, if (send) "正在拷贝" else "正在从虚拟机读")
          e.jobStep(0, 0)
          alive(e)
          try {
            e.guestBusy()?.let { throw IOException(it) }
            one(i, ids[i], log)
            ok++
          } catch (x: GuestShell.Cancelled) {
            throw x
          } catch (x: IOException) {
            bad++
            last = reason(x)
            log.end(ids[i], TransferLog.FAIL, last)
          }
        }
      } catch (x: Throwable) {
        settle(log, ids, x)
        throw x
      } finally {
        now = null
        end()
      }
    }, {
      e.toast(
        when {
          bad > 0 && count == 1 -> (if (send) "没发成：" else "没取成：") + last
          bad > 0 -> "成功 $ok 个，失败 $bad 个，原因在传输记录里"
          send -> if (ok == 1) "已放进虚拟机的 Download" else "$ok 个都放进了虚拟机的 Download"
          else -> if (ok == 1) "已取回到手机" else "$ok 个都取回到手机了"
        },
      )
    }, null)
  }

  /** 半路停下：这一批里还没有结果的都记上原因 */
  private fun settle(log: TransferLog, ids: LongArray, x: Throwable) {
    val left = ids.toSet()
    val cancel = x is GuestShell.Cancelled
    for (i in log.list()) if (i.id in left && i.state == TransferLog.RUN)
      log.end(i.id, if (cancel) TransferLog.CANCEL else TransferLog.FAIL, if (cancel) "" else reason(x))
  }

  private fun phase(s: String) {
    val n = now ?: return
    if (n.phase != s) now = Now(n.id, n.kind, n.name, n.index, n.total, s)
  }

  private fun alive(e: VmEngine) {
    if (!e.booted()) throw IOException("虚拟机停了，没做完")
  }

  /** 手机空间不够放 need 字节就抛（多留一点，不把手机写满：虚拟机的磁盘写不进去会出错） */
  private fun room(e: VmEngine, need: Long) {
    val free = usable(e.shareDir())
    if (need > 0 && free < need + GuestFiles.SPARE)
      throw IOException("手机空间不够：约要 " + VmStore.sizeText(need + GuestFiles.SPARE) + "，只剩 " + VmStore.sizeText(maxOf(free, 0)))
  }

  /** 手机上选的那个文件读不到（被删了、网盘没下载、没权限） */
  private class Unreadable(m: String) : IOException(m)

  private fun copyIn(e: VmEngine, uri: Uri, to: File, step: (Long) -> Unit): Long {
    val src: InputStream = try {
      e.store.ctx.contentResolver.openInputStream(uri)
    } catch (x: Exception) {
      null
    } ?: throw Unreadable("读不到手机上的这个文件")
    val n = src.use { i -> to.outputStream().use { o -> copy(e, i, o, step) } }
    to.setReadable(true, false)
    return n
  }

  /** 拷，约每 100 毫秒报一次进度（step 里会查取消） */
  private fun copy(e: VmEngine, i: InputStream, o: OutputStream, step: (Long) -> Unit): Long {
    val b = ByteArray(1 shl 16)
    var n = 0L
    var t = 0L
    while (true) {
      val k = try {
        i.read(b)
      } catch (x: IOException) {
        throw Unreadable("读到一半出错了：" + (x.message ?: "没有原因"))
      }
      if (k < 0) break
      o.write(b, 0, k)
      n += k
      val x = System.nanoTime()
      if (x - t > 100_000_000) {
        t = x
        step(n)
        alive(e)
      }
    }
    step(n)
    return n
  }

  /** 选的文件多大；对方没说就是 -1 */
  private fun sizeOf(e: VmEngine, uri: Uri): Long = try {
    e.store.ctx.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
      if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else -1L
    } ?: -1L
  } catch (x: Exception) {
    -1L
  }

  /** 按最慢约 0.5 MB/s 算，再给两分钟（虚拟机里起进程就慢） */
  private fun timeout(bytes: Long): Long = 120_000 + bytes / 500

  /** 脚本写的一个数字文件；没有、写坏了当 0 */
  private fun num(f: File): Long = try {
    if (f.exists()) f.readText().trim().toLongOrNull() ?: 0 else 0
  } catch (x: IOException) {
    0
  }

  private fun quiet(f: () -> Unit) {
    try {
      f()
    } catch (x: Exception) {  // 收尾做不了就算了，原来的错误更要紧
    }
  }

  internal fun reason(x: Throwable): String {
    val m = x.message ?: ""
    return when {
      m.contains("ENOSPC") || m.contains("No space left") -> "手机空间不够"
      x is OutOfMemoryError -> "手机内存不够"
      m.isEmpty() -> x.javaClass.simpleName
      else -> m
    }
  }

  /** 按扩展名给类型，查不到就是普通二进制 */
  internal fun mimeOf(name: String): String =
    MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase(Locale.ROOT)) ?: "application/octet-stream"

  /** 能不能直接存进手机的 Download（安卓 10 起；更早的要存储权限，这个 App 没有） */
  fun canSaveDirect() = Build.VERSION.SDK_INT >= 29
}
