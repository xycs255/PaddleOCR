package com.xycs.vmbench

import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.getOrNull
import org.json.JSONObject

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
  /** 这次只下载（重新下载）系统镜像，不建虚拟手机：准备页下好就回首页 */
  var downloadOnly by mutableStateOf(false)
    private set
  /** 只下载时：进来那一刻引擎下好过几次，变多了就是这次下好了 */
  private var okSeq = 0

  /**
   * 没做完的「创建」：草稿的内容（JSON），也存在 prefs 里。离开准备页、App 被杀以后，首页靠它显示「继续创建」；
   * 建出来了或者不要了就清掉。单独存一份，是因为中途点「新建」会把 AppState.draft 换成别的。
   */
  private var plan by mutableStateOf<String?>(null)

  /** 有没做完的创建（系统还没下好，或者下好了还没建） */
  val pending: Boolean get() = plan != null

  /** 排着的那台正等着 Android 14 原版下好（不等它的不算） */
  fun waitsForImage(): Boolean = pending && !store.image.ready() && store.needsStock(system())

  /** 没做完的那台的名字 */
  val pendingName: String get() = plan?.let { runCatching { JSONObject(it).getString("name") }.getOrNull() } ?: ""

  /** 这次要建的（或者刚建好的）那台用哪个系统；说不准时当成原版 */
  private fun system(): String {
    vmId?.let { store.find(it) }?.let { return it.system }
    val o = plan?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return VmConfig.STOCK
    val from = o.optString("cloneFrom")
    return if (from.isNotEmpty()) store.find(from)?.system ?: VmConfig.STOCK else o.optString("system", VmConfig.STOCK)
  }

  /** 系统齐了，可以建了：自带 vendor 的（官方模拟器镜像）不用等 Android 14 原版 */
  fun ready(): Boolean = store.image.ready() || !downloadOnly && !store.needsStock(system())

  /** 只下载的那一次下好了没有 */
  fun downloadDone(): Boolean = engine.dlOkSeq != okSeq

  /** 打开 App 时：把上次没做完的读回来 */
  fun load() {
    plan = store.prefs().getString("setupPlan", null)?.takeIf { runCatching { JSONObject(it) }.isSuccess }
  }

  private fun savePlan(s: String?) {
    plan = s
    store.prefs().edit().putString("setupPlan", s).apply()
  }

  /** 建好了，或者不要了 */
  fun clearPending() = savePlan(null)

  /** 接着做没做完的那台：草稿换回当时的，进准备页 */
  fun resume() {
    val s = plan ?: return
    val creating = vmId == "" && createError == null && engine.job != null
    if (!creating) {
      val o = JSONObject(s)
      // 隔了一阵再来，要复制的那台、要用的导入系统可能已经删了：别悄悄建成另一种
      val from = o.optString("cloneFrom")
      val sys = o.optString("system", VmConfig.STOCK)
      val gone = when {
        from.isNotEmpty() -> if (store.find(from) == null) R.string.phone_make_src_gone else null
        sys != VmConfig.STOCK && store.gsis().none { VmConfig.gsi(it.id()) == sys } -> R.string.phone_make_sys_gone
        else -> null
      }
      if (gone != null) {
        clearPending()
        AppState.host.toast(Words.get(gone))
        return
      }
      AppState.draft.apply {
        name = o.optString("name")
        system = o.optString("system", VmConfig.STOCK)
        cloneFrom = o.optString("cloneFrom").ifEmpty { null }
        cpus = o.optInt("cpus", 4)
        memMb = o.optInt("memMb")
        res = o.optInt("res", VmStore.RES_FOLLOW)
        dpi = o.optInt("dpi")
        refresh = o.optInt("refresh")
        root = o.optString("root", VmConfig.ROOT_OFFICIAL)
        net = o.optBoolean("net", true)
        model = o.optString("model")
      }
      vmId = null
      createError = null
      welcome = o.optBoolean("welcome")
      started = false
      copyDone = 0
      copyAll = 0
      if (startedAt == 0L || endedAt != 0L || !engine.downloading) startedAt = android.os.SystemClock.elapsedRealtime()
      endedAt = 0L
    }
    downloadOnly = false
    AppState.go(Route.Preparing)
  }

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
    downloadOnly = false
    if (!engine.downloading) engine.dlError = null  // 上次断网 / 暂停留下的，不清掉就不会自己开始下
    val d = AppState.draft
    savePlan(JSONObject().put("name", d.name).put("system", d.system).put("cloneFrom", d.cloneFrom ?: "")
      .put("cpus", d.cpus).put("memMb", d.memMb).put("res", d.res).put("dpi", d.dpi).put("refresh", d.refresh).put("root", d.root).put("net", d.net).put("model", d.model)
      .put("welcome", fromWelcome).toString())
    AppState.go(Route.Preparing)
  }

  /** 新建 / 复制一台。前一台还在排队（等系统下好）时先问：一次只排一台，不能悄悄换掉 */
  fun beginNew() {
    if (!pending) return begin(false)
    AppState.confirm(
      Words.get(R.string.phone_make_replace, AppState.draft.name), Words.get(R.string.phone_make_replace_sub, pendingName), Words.get(R.string.phone_make_replace_yes),
    ) { begin(false) }
  }

  /** 只是进「准备」页下载 / 重新下载系统镜像（首页的下载卡、系统页、存储页）：清掉上一次留下的状态，不跳转（调用方自己 go） */
  fun beginDownloadOnly() {
    vmId = null
    downloadOnly = true
    okSeq = engine.dlOkSeq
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
internal fun createFromDraft(d: Draft = AppState.draft, done: (VmConfig) -> Unit) {
  val mine = d === AppState.draft  // 「下载并新建」自己带一份草稿来，正在走的新建不受它影响
  val src = d.cloneFrom?.let { store.find(it) }
  var made: VmConfig? = null
  if (mine) Setup.createError = null
  val began = engine.runJob(if (src != null) "复制「${src.name}」" else "创建「${d.name}」", src != null, {
    try {
      made = if (src != null) {
        store.cloneVm(src, d.name) { done, all ->
          Setup.copyDone = done
          Setup.copyAll = all
          engine.jobStep(done, all)
        }
      } else {
        VmStore.requireSpace(store.root, 0)
        val c = store.create(d.name.ifBlank { store.freeName(Words.get(R.string.phone_default_name)) })
        c.system = d.system
        c.cpus = d.cpus
        c.memMb = d.memMb
        c.res = d.res
        c.dpi = d.dpi
        c.refresh = d.refresh
        c.root = if (d.root == VmConfig.ROOT_NONE || BootLoader.canPatch(store.ctx, d.root)) d.root else VmConfig.ROOT_NONE
        c.net = d.net
        c.ident.use(DeviceModels.find(d.model))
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
      if (mine) Setup.createError = e.message ?: e.javaClass.simpleName
      throw e
    }
  }, {
    if (mine) Setup.clearPending()
    made?.let {
      engine.quickMade(it)
      done(it)
    }
  }, null)
  if (!began && mine) Setup.createError = Words.get(R.string.phone_busy_later)  // 不写的话准备页会一直空等
}
