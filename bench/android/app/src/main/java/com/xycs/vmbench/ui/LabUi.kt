package com.xycs.vmbench

import android.content.Context
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.xycs.vmbench.lab.ActionRegistry
import com.xycs.vmbench.lab.ActionSpec
import com.xycs.vmbench.lab.ParamSpec
import com.xycs.vmbench.labapp.LabControl
import com.xycs.vmbench.labapp.LabProtocol
import com.xycs.vmbench.labapp.LabSettings
import com.xycs.vmbench.labapp.SessionInfo
import com.xycs.vmbench.labapp.client.LabClient
import com.xycs.vmbench.labapp.engine.LocalRun
import com.xycs.vmbench.labapp.proc.RootProbe
import java.util.Locale

// 远程测试页（RemoteLab*.kt）的公共部分：到 :lab 的控制接口、本机试跑的接口、纯逻辑、文案表（界面语言是中文就中文，英文就英文）。
// 约定：这里和 RemoteLab* 页面里，令牌和密钥只经过输入框状态和显示组件，不进对话框、不写日志、不放进保存状态。

/** 本机试跑的一条结果（界面只认这个，LocalRun.Entry 由适配器转成它，测试里可以直接造） */
class LabLocalRow(
  val id: String,
  val action: String,
  val state: String,
  val code: String,
  val detail: String,
  val metrics: Map<String, Any?>,
  val rawText: String?,
  val previewText: String?,
  val redactions: Int,
  val redactKinds: Set<String>,
  val textGatedOff: Boolean,
  val ms: Int,
  val startedWall: Long,
)

/** 本机试跑：界面到 LocalRun 的窄接口 */
interface LabLocalPort {
  /** 非法时抛 IllegalArgumentException(原因码) */
  fun submit(action: String, params: Map<String, Any>): String
  fun cancel(id: String)
  fun recent(): List<LabLocalRow>
  /** 结果有变化时在主线程回调；返回取消订阅的函数 */
  fun listen(cb: () -> Unit): () -> Unit
}

private class RealLocalPort(app: Context) : LabLocalPort {
  private val run = LocalRun.get(app)

  override fun submit(action: String, params: Map<String, Any>): String = run.submit(action, params)

  override fun cancel(id: String) = run.cancel(id)

  override fun recent(): List<LabLocalRow> = run.recent().map {
    LabLocalRow(
      it.id, it.action, it.state, it.code, it.detail, it.metrics, it.rawText, it.previewText,
      it.redactions, it.redactKinds, it.textGatedOff, it.ms, it.startedWall,
    )
  }

  override fun listen(cb: () -> Unit): () -> Unit {
    val l = LocalRun.Listener { cb() }
    run.addListener(l)
    return { run.removeListener(l) }
  }
}

object LabUi {
  /** 取到 :lab 的控制接口；测试里换成假的（install 之后下次取就是新的） */
  private var factory: (Context) -> LabControl = { LabClient.get(it) }
  private var localFactory: (Context) -> LabLocalPort = { RealLocalPort(it) }
  private var cached: LabControl? = null
  private var cachedLocal: LabLocalPort? = null
  private var refs = 0
  private var watchRefs = 0

  /** 看一眼手机上有没有 su（只看文件在不在，不执行）；测试里可换 */
  @JvmField internal var suPresent: () -> Boolean = { RootProbe.suPresent() }

  /** 当前有没有开着的虚拟机（预览要不要带上摘要）；测试里可换 */
  @JvmField internal var hasRunningVm: () -> Boolean = { try { engine.running() } catch (e: Throwable) { false } }

  /** 安卓版本（核心要 8.0 以上）；测试里可换 */
  @JvmField internal var sdkInt: Int = Build.VERSION.SDK_INT

  @Synchronized
  internal fun install(control: ((Context) -> LabControl)?, local: ((Context) -> LabLocalPort)?) {
    factory = control ?: { LabClient.get(it) }
    localFactory = local ?: { RealLocalPort(it) }
    cached = null
    cachedLocal = null
    refs = 0
    watchRefs = 0
  }

  @Synchronized
  fun control(ctx: Context): LabControl = cached ?: factory(ctx.applicationContext).also { cached = it }

  @Synchronized
  fun local(ctx: Context): LabLocalPort = cachedLocal ?: localFactory(ctx.applicationContext).also { cachedLocal = it }

  /** 页面进入时连上 :lab（只绑定，不会开启会话）；两个页面共用一条连接，最后一个离开才断开（还有旁观的就退回旁观） */
  @Synchronized
  fun acquire(ctx: Context) {
    if (refs++ == 0) control(ctx).connect(ctx.applicationContext)
  }

  @Synchronized
  fun release(ctx: Context) {
    if (refs > 0 && --refs == 0) {
      val c = control(ctx)
      c.disconnect()
      if (watchRefs > 0) c.watch(ctx.applicationContext)
    }
  }

  /** 旁观（「开发与测试」里的入口）：只在 :lab 已经在跑时才连上，不会把它拉起来；有正式连接时不动 */
  @Synchronized
  fun acquireWatch(ctx: Context) {
    if (watchRefs++ == 0 && refs == 0) control(ctx).watch(ctx.applicationContext)
  }

  @Synchronized
  fun releaseWatch(ctx: Context) {
    if (watchRefs > 0 && --watchRefs == 0 && refs == 0) control(ctx).disconnect()
  }

  /**
   * 页面里读 :lab 推来的会话状态：进入页面连上、离开断开。
   * watchOnly = true 只旁观（不拉起 :lab），给「开发与测试」里的入口行用。
   */
  @Composable
  fun rememberInfo(watchOnly: Boolean = false): SessionInfo {
    val ctx = LocalContext.current.applicationContext
    val c = remember(ctx) { control(ctx) }
    var info by remember(c) { mutableStateOf(c.state()) }
    DisposableEffect(c, watchOnly) {
      val l = LabControl.Listener { info = it }
      c.addListener(l)
      if (watchOnly) acquireWatch(ctx) else acquire(ctx)
      info = c.state()
      onDispose {
        c.removeListener(l)
        if (watchOnly) releaseWatch(ctx) else release(ctx)
      }
    }
    return info
  }
}

/** 纯逻辑：不碰 Android，不碰全局状态 */
object LabLogic {
  /** 开启面板里的选择。每次打开面板都是 initial()：不继承上一次，也不存盘 */
  data class StartChoice(
    val minutes: Int = 30,
    val t1: Boolean = true,
    val t2: Boolean = false,
    val tr: Boolean = false,
    val ramp: Boolean = false,
  ) {
    fun tiers(): Set<String> = LinkedHashSet<String>().apply {
      add("T0")
      if (t1) add("T1")
      if (t2) add("T2")
      if (tr) add("TR")
    }

    /** 关掉重型档位时，内存斜坡一起关 */
    fun withT2(on: Boolean) = copy(t2 = on, ramp = on && ramp)

    fun withRamp(on: Boolean) = copy(ramp = t2 && on)
  }

  val MINUTES = listOf(15, 30, 60)

  fun initialChoice() = StartChoice()

  /** root 只读档位始终可选：KernelSU / APatch 的 su 授权后才看得见，看不到文件不代表用不了；真没有 root 时执行会得到 blocked:no_root */
  @Suppress("UNUSED_PARAMETER")
  fun trAvailable(suPresent: Boolean) = true

  /** 文字回传开关：没在手机上预览过就不能打开（已经开着的可以关） */
  fun textToggleEnabled(s: LabSettings) = s.textPreviewed || s.textReturn

  /** 令牌在界面上先拦一道：只收 github_pat_ 开头的细粒度令牌。返回 null 表示通过，否则是原因码 */
  fun tokenPrefixError(raw: String): String? = when {
    raw.isEmpty() -> "empty"
    raw.startsWith("ghp_") || raw.startsWith("gho_") || raw.startsWith("ghu_") || raw.startsWith("ghs_") -> "classic"
    !raw.startsWith("github_pat_") -> "bad_prefix"
    else -> null
  }

  /** 「owner/repo」拆成两段；不是恰好两段就返回 null（段的格式由 LabSettings.validate 管） */
  fun parseRepo(s: String): Pair<String, String>? {
    val t = s.trim()
    val i = t.indexOf('/')
    if (i <= 0 || i != t.lastIndexOf('/') || i == t.length - 1) return null
    return t.substring(0, i) to t.substring(i + 1)
  }

  /** 本机试跑里可以点的动作：白名单里排除只能在 :lab 里跑的（lab.ping 例外），按档位分组 */
  fun localActions(): Map<String, List<ActionSpec>> {
    val m = LinkedHashMap<String, MutableList<ActionSpec>>()
    for (t in ActionRegistry.TIERS) m[t] = ArrayList()
    for (s in ActionRegistry.all()) {
      if (LabProtocol.PROC_LOCAL.contains(s.name) && s.name != "lab.ping") continue
      m[s.tier]?.add(s)
    }
    return m.filterValues { it.isNotEmpty() }
  }

  /** 只含默认值的参数表；有没有默认值的必填参数就返回 null */
  fun defaultParams(spec: ActionSpec): Map<String, Any>? {
    val m = LinkedHashMap<String, Any>()
    for (p in spec.params.values) {
      val d = p.def
      if (d != null) m[p.name] = d else if (!p.optional) return null
    }
    return m
  }

  /** 要用户逐项确认的参数：除了「可选且没默认值」的和 ID 类 */
  fun askableParams(spec: ActionSpec): List<ParamSpec> =
    spec.params.values.filter { it.kind != ParamSpec.Kind.ID }

  /** 把输入的文字转成参数值；不合法返回 null（真正的校验还在 Params.validate） */
  fun parseParam(p: ParamSpec, text: String): Any? = when (p.kind) {
    ParamSpec.Kind.INT -> text.trim().toIntOrNull()?.takeIf { it in p.min..p.max }
    ParamSpec.Kind.BOOL -> when (text.trim()) { "true", "开" -> true; "false", "关" -> false; else -> null }
    ParamSpec.Kind.ENUM -> text.trim().takeIf { p.values?.contains(it) == true }
    else -> text.trim().takeIf { it.isNotEmpty() && (p.pattern == null || p.pattern.matcher(it).matches()) }
  }

  fun paramHint(p: ParamSpec): String = when (p.kind) {
    ParamSpec.Kind.INT -> Words.get(R.string.setting_rl_int, p.min, p.max)
    ParamSpec.Kind.ENUM -> Words.get(R.string.setting_rl_enum, (p.values ?: emptyList()).joinToString(if (Words.zh()) "、" else ", "))
    ParamSpec.Kind.BOOL -> Words.get(R.string.setting_rl_bool)
    else -> Words.get(R.string.setting_rl_any)
  }

  /** 剩余时间：47 分 12 秒、35 秒 */
  fun remaining(ms: Long): String {
    val s = (ms.coerceAtLeast(0) + 999) / 1000
    return if (s >= 60) Words.get(R.string.setting_rl_ms_time, (s / 60).toInt(), (s % 60).toInt()) else Words.get(R.string.setting_rl_s_time, s.toInt())
  }

  fun duration(ms: Int): String =
    if (ms < 1000) Words.get(R.string.setting_rl_millis, ms) else Words.get(R.string.setting_rl_seconds, String.format(Locale.US, "%.1f", ms / 1000.0))

  /** 指标摘要：最多 n 项「键=值」 */
  fun metricsLine(m: Map<String, Any?>, n: Int = 6): String {
    if (m.isEmpty()) return ""
    val xs = m.entries.take(n).map { "${it.key}=${it.value}" }
    return xs.joinToString("  ") + if (m.size > n) "  " + Words.get(R.string.setting_rl_items, m.size) else ""
  }

  /** 末 4 位的显示 */
  fun tokenLine(info: SessionInfo): String = if (info.tokenSet) Words.get(R.string.setting_rl_token_end, info.tokenLast4) else Words.get(R.string.setting_rl_unset)

  fun keyLine(info: SessionInfo): String = if (info.keySet) Words.get(R.string.setting_rl_key_made, info.kid.ifEmpty { "k?" }) else Words.get(R.string.setting_rl_unmade)

  /** 开启按钮还缺什么（空串 = 都齐了）。只看本地能知道的，其余交给开启前检查 */
  fun missing(info: SessionInfo, s: LabSettings, sdk: Int): String = when {
    sdk < 26 -> Words.get(R.string.setting_rr_sdk_too_old)
    s.validate().let { it != null && it != "text_not_previewed" } -> Words.get(R.string.setting_rl_need_repo)
    !info.tokenSet -> Words.get(R.string.setting_rl_need_token)
    !info.keySet -> Words.get(R.string.setting_rl_need_key)
    else -> ""
  }
}

/** 文案表：键来自 LabSession.EndReason、LabProtocol.B_*、:lab 的失败码 */
object LabText {
  private val END = linkedMapOf(
    "user_off" to R.string.setting_re_user_off,
    "expired" to R.string.setting_re_expired,
    "remote" to R.string.setting_re_remote,
    "token_invalid" to R.string.setting_re_token_invalid,
    "rate_limited" to R.string.setting_re_rate_limited,
    "repo_gone" to R.string.setting_re_repo_gone,
    "low_battery" to R.string.setting_re_low_battery,
    "thermal" to R.string.setting_re_thermal,
    "engine_stuck" to R.string.setting_re_engine_stuck,
    "process_died" to R.string.setting_re_process_died,
    "write_blocked" to R.string.setting_re_write_blocked,
    "error" to R.string.setting_re_error,
  )

  /** 开启失败 / 操作失败的原因 */
  private val REASON = linkedMapOf(
    "sdk_too_old" to R.string.setting_rr_sdk_too_old,
    "notif_off" to R.string.setting_rr_notif_off,
    "no_token" to R.string.setting_rr_no_token,
    "no_key" to R.string.setting_rr_no_key,
    "bad_settings" to R.string.setting_rr_bad_settings,
    "bad_token" to R.string.setting_rr_bad_token,
    "bad_args" to R.string.setting_rr_bad_args,
    "not_private" to R.string.setting_rr_not_private,
    "name_mismatch" to R.string.setting_rr_name_mismatch,
    "not_found" to R.string.setting_rr_not_found,
    "unauthorized" to R.string.setting_rr_unauthorized,
    "fgs_failed" to R.string.setting_rr_fgs_failed,
    "already_on" to R.string.setting_rr_already_on,
    "bad_prefix" to R.string.setting_rr_bad_prefix,
    "bad_format" to R.string.setting_rr_bad_format,
    "store_failed" to R.string.setting_rr_store_failed,
    "keystore_unavailable" to R.string.setting_rr_keystore_unavailable,
    "keystore_failed" to R.string.setting_rr_keystore_failed,
    "secrets_lost" to R.string.setting_rr_secrets_lost,
    "poll_gap" to R.string.setting_rr_poll_gap,
    "bad_owner" to R.string.setting_rr_bad_owner,
    "bad_repo" to R.string.setting_rr_bad_repo,
    "bad_branch" to R.string.setting_rr_bad_branch,
    "same_branch" to R.string.setting_rr_same_branch,
    "bad_kid" to R.string.setting_rr_bad_kid,
    "text_not_previewed" to R.string.setting_rr_text_not_previewed,
    "timeout" to R.string.setting_rr_timeout,
    "unknown" to R.string.setting_rr_unknown,
    "busy" to R.string.setting_rr_busy,
    "engine_died" to R.string.setting_rr_engine_died,
    "bad_result" to R.string.setting_rr_bad_result,
    "handler_error" to R.string.setting_rr_handler_error,
    "no_handler" to R.string.setting_rr_no_handler,
    "bad_action" to R.string.setting_rr_bad_action,
    "local_unavailable" to R.string.setting_rr_local_unavailable,
    "queue_full" to R.string.setting_rr_queue_full,
    "empty" to R.string.setting_rr_empty,
    "classic" to R.string.setting_rr_classic,
    "too_wide" to R.string.setting_rr_too_wide,
    "disconnected" to R.string.setting_rr_disconnected,
    "cancelled" to R.string.setting_rr_cancelled,
    "timeout_inner" to R.string.setting_rr_timeout_inner,
    "cancelled_queued" to R.string.setting_rr_cancelled_queued,
    "user" to R.string.setting_rr_user,
  )

  private val BLOCKED = linkedMapOf(
    LabProtocol.B_FG to R.string.setting_rb_fg,
    LabProtocol.B_SCREEN to R.string.setting_rb_screen,
    LabProtocol.B_ROOT to R.string.setting_rb_root,
    LabProtocol.B_ROOT_DENIED to R.string.setting_rb_root_denied,
    LabProtocol.B_HEADLESS to R.string.setting_rb_headless,
    LabProtocol.B_TIER to R.string.setting_rb_tier,
    LabProtocol.B_THERMAL to R.string.setting_rb_thermal,
    LabProtocol.B_NO_VM to R.string.setting_rb_no_vm,
    LabProtocol.B_NOT_BOOTED to R.string.setting_rb_not_booted,
    LabProtocol.B_VM_RUNNING to R.string.setting_rb_vm_running,
    LabProtocol.B_RELAUNCH to R.string.setting_rb_relaunch,
    LabProtocol.B_NO_RENDERER to R.string.setting_rb_no_renderer,
    LabProtocol.B_GUEST_NET to R.string.setting_rb_guest_net,
    LabProtocol.B_RAMP_OFF to R.string.setting_rb_ramp_off,
    LabProtocol.B_PHANTOM to R.string.setting_rb_phantom,
    LabProtocol.B_BUSY to R.string.setting_rb_busy,
    LabProtocol.B_SMOOTH to R.string.setting_rb_smooth,
  )

  private val CHECK = linkedMapOf(
    "sdk" to R.string.setting_rc_sdk,
    "notifications" to R.string.setting_rc_notifications,
    "token" to R.string.setting_rc_token,
    "key" to R.string.setting_rc_key,
    "settings" to R.string.setting_rc_settings,
    "battery" to R.string.setting_rc_battery,
    "thermal" to R.string.setting_rc_thermal,
    "token_format" to R.string.setting_rc_token_format,
    "repo_reachable" to R.string.setting_rc_repo_reachable,
    "name_match" to R.string.setting_rc_name_match,
    "repo_private" to R.string.setting_rc_repo_private,
    "token_scope" to R.string.setting_rc_token_scope,
  )

  /** 会话结束原因（SessionInfo.endReason）；空串 = 没有 */
  fun endReason(code: String): String = if (code.isEmpty()) "" else (END[code] ?: REASON[code])?.let { Words.get(it) } ?: Words.get(R.string.setting_rl_ended, code)

  fun reason(code: String?): String = if (code.isNullOrEmpty()) "" else (REASON[code] ?: END[code])?.let { Words.get(it) } ?: blocked(code)

  /** 引擎返回的 blocked:xxx；不是 blocked: 开头的原样走 reason */
  fun blocked(code: String?): String {
    if (code.isNullOrEmpty()) return ""
    BLOCKED[code]?.let { return Words.get(it) }
    if (code.startsWith("blocked:")) return Words.get(R.string.setting_rl_denied, code.removePrefix("blocked:"))
    return REASON[code]?.let { Words.get(it) } ?: code
  }

  fun check(name: String): String = CHECK[name]?.let { Words.get(it) } ?: name

  fun endKeys(): Set<String> = END.keys

  fun reasonKeys(): Set<String> = REASON.keys

  fun blockedKeys(): Set<String> = BLOCKED.keys

  fun checkKeys(): Set<String> = CHECK.keys

  /** 本机试跑列表里每个动作的一句话说明（键要和 ActionRegistry 的动作一一对应，测试对拍） */
  private val ACTION = linkedMapOf(
    "lab.ping" to R.string.setting_ra_lab_ping,
    "lab.selftest" to R.string.setting_ra_lab_selftest,
    "lab.off" to R.string.setting_ra_lab_off,
    "device.facts" to R.string.setting_ra_device_facts,
    "engine.status" to R.string.setting_ra_engine_status,
    "digest.collect" to R.string.setting_ra_digest_collect,
    "log.tail" to R.string.setting_ra_log_tail,
    "frame.stats" to R.string.setting_ra_frame_stats,
    "history.list" to R.string.setting_ra_history_list,
    "cancel" to R.string.setting_ra_cancel,
    "vm.boot" to R.string.setting_ra_vm_boot,
    "vm.stop" to R.string.setting_ra_vm_stop,
    "vm.restart" to R.string.setting_ra_vm_restart,
    "bench.m0" to R.string.setting_ra_bench_m0,
    "bench.m0.both" to R.string.setting_ra_bench_m0_both,
    "bench.mech" to R.string.setting_ra_bench_mech,
    "cohost.m1" to R.string.setting_ra_cohost_m1,
    "cohost.c0" to R.string.setting_ra_cohost_c0,
    "gpu.g0a" to R.string.setting_ra_gpu_g0a,
    "gpu.g2" to R.string.setting_ra_gpu_g2,
    "vm.netdiag" to R.string.setting_ra_vm_netdiag,
    "vm.scene" to R.string.setting_ra_vm_scene,
    "vm.check" to R.string.setting_ra_vm_check,
    "vm.smooth" to R.string.setting_ra_vm_smooth,
    "gpu.g0b" to R.string.setting_ra_gpu_g0b,
    "gpu.g0c" to R.string.setting_ra_gpu_g0c,
    "gpu.qti" to R.string.setting_ra_gpu_qti,
    "root.virt" to R.string.setting_ra_root_virt,
    "root.cpufreq" to R.string.setting_ra_root_cpufreq,
    "root.thermal" to R.string.setting_ra_root_thermal,
    "root.selinux" to R.string.setting_ra_root_selinux,
    "root.sample" to R.string.setting_ra_root_sample,
  )

  fun actionDesc(name: String): String = ACTION[name]?.let { Words.get(it) } ?: ""

  fun actionKeys(): Set<String> = ACTION.keys

  fun phase(p: SessionInfo.Phase): String = when (p) {
    SessionInfo.Phase.OFF -> Words.get(R.string.setting_rl_phase_off)
    SessionInfo.Phase.STARTING -> Words.get(R.string.setting_rl_phase_starting)
    SessionInfo.Phase.ON -> Words.get(R.string.setting_rl_phase_on)
    SessionInfo.Phase.ENDING -> Words.get(R.string.setting_rl_phase_ending)
  }

  fun state(s: String): String = when (s) {
    "done" -> Words.get(R.string.setting_rl_st_done)
    "failed" -> Words.get(R.string.setting_rl_st_failed)
    "cancelled" -> Words.get(R.string.setting_rl_st_cancelled)
    "timeout" -> Words.get(R.string.setting_rl_st_timeout)
    "running" -> Words.get(R.string.setting_rl_st_running)
    else -> s
  }

  fun tier(t: String): String = when (t) {
    "T0" -> Words.get(R.string.setting_rl_t0)
    "T1" -> Words.get(R.string.setting_rl_t1)
    "T2" -> Words.get(R.string.setting_rl_t2)
    "TR" -> Words.get(R.string.setting_rl_tr)
    else -> t
  }
}
