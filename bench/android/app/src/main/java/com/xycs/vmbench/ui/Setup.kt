package com.xycs.vmbench

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** 新建的进行中状态（下载系统 → 建虚拟手机 → 第一次开机） */
object Setup {
  var vmId by mutableStateOf<String?>(null)
  var welcome by mutableStateOf(false)
  var started by mutableStateOf(false)
  var copyDone by mutableStateOf(0L)
  var copyAll by mutableStateOf(0L)
  /** 这次创建开始的时刻（elapsedRealtime），「已用时」从它算；begin() 里设 */
  var startedAt = 0L
  /** 这次走完（开机完成 / 失败）的时刻，「已用时」停在这；还没走完是 0 */
  var endedAt = 0L
  /** 创建 / 复制这一步抛了错（磁盘满等）：写错误原因，页面据此显示「创建失败」和「重试」；没出错是 null */
  var createError by mutableStateOf<String?>(null)

  fun begin(fromWelcome: Boolean) {
    vmId = null
    welcome = fromWelcome
    started = false
    copyDone = 0
    copyAll = 0
    createError = null
    startedAt = android.os.SystemClock.elapsedRealtime()
    endedAt = 0L
    AppState.go(Route.Preparing)
  }

  /** 只是进「准备」页下载 / 重新下载系统镜像（首页的下载卡、系统库、存储页）：清掉上一次留下的状态，不跳转（调用方自己 go） */
  fun beginDownloadOnly() {
    vmId = null
    welcome = true
    started = true
    copyDone = 0
    copyAll = 0
    createError = null
    // 已经有下载在跑，说明是接着看：已用时不重置
    if (startedAt == 0L || endedAt != 0L || !engine.downloading) startedAt = android.os.SystemClock.elapsedRealtime()
    endedAt = 0L
  }
}

/** 照着草稿建一台（复制 / 新建），在后台做；做完回调。出错时把原因记到 Setup.createError（引擎只会弹一句 toast） */
internal fun createFromDraft(done: (VmConfig) -> Unit) {
  val d = AppState.draft
  val src = d.cloneFrom?.let { store.find(it) }
  var made: VmConfig? = null
  Setup.createError = null
  val began = engine.runJob(if (src != null) "复制「${src.name}」" else "创建「${d.name}」", src != null, {
    try {
      made = if (src != null) {
        store.cloneVm(src, d.name) { done, all ->
          Setup.copyDone = done
          Setup.copyAll = all
          engine.jobStep(done, all)
        }
      } else {
        val c = store.create(d.name.ifBlank { store.freeName("虚拟手机") })
        c.system = d.system
        c.cpus = d.cpus
        c.memMb = d.memMb
        c.res = d.res
        c.dpi = d.dpi
        c.root = if (d.root == VmConfig.ROOT_NONE || BootLoader.canPatch(store.ctx, d.root)) d.root else VmConfig.ROOT_NONE
        c.net = d.net
        c.save()
        try {
          store.prepareInitBoot(c)
        } catch (e: Exception) {
          store.delete(c)
          throw e
        }
        c
      }
    } catch (e: Exception) {
      Setup.createError = e.message ?: e.javaClass.simpleName
      throw e
    }
  }, { made?.let(done) }, null)
  if (!began) Setup.createError = "有别的操作在进行：${engine.job ?: "稍后再试"}"  // 不写的话准备页会一直空等
}
