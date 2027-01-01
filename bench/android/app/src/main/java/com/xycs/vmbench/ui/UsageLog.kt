package com.xycs.vmbench

import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import java.io.File
import java.util.concurrent.Executors

/** 用的是哪一样。id 存在文件里，不要改 */
enum class UseKind(val id: String) { Exact("L"), Rough("l"), Camera("C"), Sensors("S") }

/** 一次使用：什么时候开始、结束（System.currentTimeMillis）。end = 0：还在用，或者 App 被杀了、不知道什么时候停的 */
data class Use(val kind: UseKind, val start: Long, val end: Long)

/**
 * 使用记录：虚拟机真的拿到本机的位置、相机、传感器的每一次，从什么时候到什么时候（来源是 [Readings]；自选地点、图片代替不算）。
 * 一台一个文件，在 App 自己的不备份目录里，不在虚拟机的目录里（备份、复制虚拟机时不会带走），不上传。
 * 只留 [KEEP_MS] 以内、最近 [MAX] 条；虚拟机删了，它的也删。不知道是虚拟机里哪个应用在用，所以不记。
 * 写和读都在自己的一条后台线程上，先后不会乱。
 */
object UsageLog {
  const val KEEP_MS = 7L * 24 * 3600_000
  const val MAX = 500
  /** 停了不到这么久又开始的，当作同一次：不然一个应用来回切会记一大片 */
  const val JOIN_MS = 10_000L

  private val io = Executors.newSingleThreadExecutor { Thread(it, "usage-log").apply { isDaemon = true } }

  /** 变过几次；页面跟着它重读 */
  var rev by mutableIntStateOf(0)
    private set

  private val ui = Handler(Looper.getMainLooper())

  private fun dir() = File(store.ctx.noBackupFilesDir, "usage")

  /** 界面线程调。vm 是那台的 id；ids 是现在还有的那几台 */
  fun begin(vm: String, kind: UseKind, at: Long) = change(vm) { begun(it, kind, at) }

  fun end(vm: String, kind: UseKind, at: Long) = change(vm) { ended(it, kind, at) }

  fun clear(vm: String) = change(vm) { emptyList() }

  /** 新的在前；后台线程调（会等前面的写完） */
  fun list(vm: String): List<Use> = io.submit<List<Use>> { trim(read(vm), System.currentTimeMillis()).asReversed() }.get()

  private fun change(vm: String, f: (List<Use>) -> List<Use>) {
    val ids = store.list().mapTo(HashSet()) { it.id }
    io.execute {
      try {
        dir().listFiles()?.forEach { if (it.name !in ids) it.delete() }
        if (vm in ids) write(vm, trim(f(read(vm)), System.currentTimeMillis()))
      } catch (e: Exception) {  // 空间满了之类：这一条不记，别的照常
      }
      ui.post { rev++ }
    }
  }

  private fun read(vm: String): List<Use> = File(dir(), vm).let { if (it.isFile) parse(it.readText()) else emptyList() }

  private fun write(vm: String, l: List<Use>) {
    val f = File(dir(), vm)
    if (l.isEmpty()) {
      f.delete()
      return
    }
    dir().mkdirs()
    val t = File(dir(), "$vm.tmp")
    t.writeText(l.joinToString("\n") { "${it.kind.id} ${it.start} ${it.end}" })
    t.renameTo(f)
  }

  // ---- 纯函数，UsageLogTest 盯着。旧的在前 ----

  internal fun parse(s: String): List<Use> = s.lines().mapNotNull { l ->
    val p = l.split(' ')
    val k = UseKind.entries.firstOrNull { it.id == p[0] }
    val a = p.getOrNull(1)?.toLongOrNull()
    val b = p.getOrNull(2)?.toLongOrNull()
    if (k == null || a == null || b == null) null else Use(k, a, b)
  }

  internal fun begun(l: List<Use>, kind: UseKind, at: Long): List<Use> {
    val i = l.indexOfLast { it.kind == kind }
    val last = l.getOrNull(i)
    if (last != null && last.end > 0 && at - last.end in 0..JOIN_MS) return l.toMutableList().also { it[i] = last.copy(end = 0) }
    return l + Use(kind, at, 0)
  }

  internal fun ended(l: List<Use>, kind: UseKind, at: Long): List<Use> {
    val i = l.indexOfLast { it.kind == kind }
    if (i < 0 || l[i].end > 0) return l
    return l.toMutableList().also { it[i] = it[i].copy(end = maxOf(at, it[i].start + 1)) }
  }

  internal fun trim(l: List<Use>, now: Long): List<Use> = l.filter { maxOf(it.start, it.end) > now - KEEP_MS }.takeLast(MAX)
}
