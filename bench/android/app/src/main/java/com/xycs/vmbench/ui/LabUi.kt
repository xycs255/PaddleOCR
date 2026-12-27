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

// 远程测试页（RemoteLab*.kt）的公共部分：到 :lab 的控制接口、本机试跑的接口、纯逻辑（可在 JVM 里测）、中文文案表。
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
    ParamSpec.Kind.INT -> "整数 ${p.min} 到 ${p.max}"
    ParamSpec.Kind.ENUM -> "可选：" + (p.values ?: emptyList()).joinToString("、")
    ParamSpec.Kind.BOOL -> "开或关"
    else -> "文字"
  }

  /** 剩余时间：「47 分 12 秒」「35 秒」 */
  fun remaining(ms: Long): String {
    val s = (ms.coerceAtLeast(0) + 999) / 1000
    return if (s >= 60) "${s / 60} 分 ${s % 60} 秒" else "$s 秒"
  }

  fun duration(ms: Int): String =
    if (ms < 1000) "$ms 毫秒" else String.format(Locale.US, "%.1f 秒", ms / 1000.0)

  /** 指标摘要：最多 n 项「键=值」 */
  fun metricsLine(m: Map<String, Any?>, n: Int = 6): String {
    if (m.isEmpty()) return ""
    val xs = m.entries.take(n).map { "${it.key}=${it.value}" }
    return xs.joinToString("  ") + if (m.size > n) "  …共 ${m.size} 项" else ""
  }

  /** 末 4 位的显示 */
  fun tokenLine(info: SessionInfo): String = if (info.tokenSet) "已保存 · 末 4 位 ${info.tokenLast4}" else "未设置"

  fun keyLine(info: SessionInfo): String = if (info.keySet) "${info.kid.ifEmpty { "k?" }} · 已生成" else "未生成"

  /** 开启按钮还缺什么（空串 = 都齐了）。只看本地能知道的，其余交给开启前检查 */
  fun missing(info: SessionInfo, s: LabSettings, sdk: Int): String = when {
    sdk < 26 -> "此功能需要安卓 8.0 及以上"
    s.validate().let { it != null && it != "text_not_previewed" } -> "先填好仓库"
    !info.tokenSet -> "先保存令牌"
    !info.keySet -> "先生成密钥"
    else -> ""
  }
}

/** 中文文案表：键来自 LabSession.EndReason、LabProtocol.B_*、:lab 的失败码 */
object LabText {
  private val END = linkedMapOf(
    "user_off" to "已手动关闭",
    "expired" to "时间到了，已自动关闭",
    "remote" to "云端助手结束了会话",
    "token_invalid" to "令牌失效或被撤销，已关闭",
    "rate_limited" to "GitHub 限额，已关闭",
    "repo_gone" to "仓库不可用或变成了公开，已关闭",
    "low_battery" to "电量低于 20%，已关闭",
    "thermal" to "手机过热，已关闭",
    "engine_stuck" to "引擎卡住，已关闭",
    "process_died" to "测试进程被系统结束",
    "write_blocked" to "结果无法写回仓库，已关闭",
    "error" to "出错了，已关闭",
  )

  /** 开启失败 / 操作失败的原因 */
  private val REASON = linkedMapOf(
    "sdk_too_old" to "此功能需要安卓 8.0 及以上",
    "notif_off" to "通知被关了：没有通知栏里的「立即关闭」按钮就不能开启，请先允许通知",
    "no_token" to "还没有保存令牌",
    "no_key" to "还没有生成密钥",
    "bad_settings" to "仓库设置不完整或格式不对",
    "bad_token" to "令牌格式不对",
    "bad_args" to "开启参数不对",
    "not_private" to "仓库不是私有的，不能开启",
    "name_mismatch" to "仓库名与设置不一致",
    "not_found" to "找不到仓库或分支",
    "unauthorized" to "令牌没有权限",
    "fgs_failed" to "系统不让开启前台服务",
    "already_on" to "已经开着了",
    "bad_prefix" to "只收以 github_pat_ 开头的细粒度令牌",
    "bad_format" to "令牌格式不对（多了空格或换行，或长度不对）",
    "store_failed" to "保存失败：手机的密钥库出错了",
    "keystore_unavailable" to "手机的密钥库暂时用不了，稍后再试；一直不行就点「重置全部」",
    "keystore_failed" to "手机的密钥库加密再解密没通过",
    "secrets_lost" to "保存的令牌和密钥丢了（换机或系统清掉了密钥库），请重新填写",
    "poll_gap" to "轮询中断过一段时间（手机可能在省电休眠）",
    "bad_owner" to "仓库所有者的格式不对",
    "bad_repo" to "仓库名的格式不对",
    "bad_branch" to "分支名的格式不对",
    "same_branch" to "命令分支和结果分支不能相同",
    "bad_kid" to "密钥编号的格式不对",
    "text_not_previewed" to "先在手机上预览一次将回传的文字",
    "timeout" to "没有及时回复，请重试",
    "unknown" to "不认识的操作",
    "busy" to "上一个操作还没完成",
    "engine_died" to "手机上的主进程被系统结束了",
    "bad_result" to "结果格式不对，已丢弃",
    "handler_error" to "动作执行出错",
    "no_handler" to "这个动作还没有实现",
    "bad_action" to "动作不在白名单里",
    "local_unavailable" to "这个动作只能在远程会话里跑",
    "queue_full" to "队列满了，稍后再试",
    "empty" to "还没有填写",
    "classic" to "经典令牌能访问账号下所有仓库，不接受；请建只选一个仓库的细粒度令牌",
    "too_wide" to "这个令牌能看到多个仓库，请重建只选一个仓库的细粒度令牌（尽力判断，未经证实）",
    "disconnected" to "还没连上远程测试服务",
    "cancelled" to "已取消",
    "timeout_inner" to "动作内部超时",
    "cancelled_queued" to "排队时被取消",
    "user" to "你取消了",
  )

  private val BLOCKED = linkedMapOf(
    LabProtocol.B_FG to "需要 App 在前台并亮屏",
    LabProtocol.B_SCREEN to "需要停在虚拟机画面页",
    LabProtocol.B_ROOT to "没找到 su，无法 root 只读",
    LabProtocol.B_ROOT_DENIED to "root 授权没通过（弹窗没点或被拒）",
    LabProtocol.B_HEADLESS to "息屏时不允许远程开机（设置里没打开）",
    LabProtocol.B_TIER to "这一档没有勾选",
    LabProtocol.B_THERMAL to "手机太热，重型动作被拒",
    LabProtocol.B_NO_VM to "没有这台虚拟机",
    LabProtocol.B_NOT_BOOTED to "虚拟机还没开好",
    LabProtocol.B_VM_RUNNING to "虚拟机开着，要先关机",
    LabProtocol.B_RELAUNCH to "需要先重开 App 才生效",
    LabProtocol.B_NO_RENDERER to "图形渲染器没有加载",
    LabProtocol.B_GUEST_NET to "这台虚拟机开着联网，没有允许远程开机",
    LabProtocol.B_RAMP_OFF to "本次没有允许内存斜坡",
    LabProtocol.B_PHANTOM to "快速模式要先停用子进程限制",
    LabProtocol.B_BUSY to "别的测试正在占用",
    LabProtocol.B_SMOOTH to "流畅度测量正在进行",
  )

  private val CHECK = linkedMapOf(
    "sdk" to "安卓版本",
    "notifications" to "通知",
    "token" to "令牌",
    "key" to "密钥",
    "settings" to "仓库设置",
    "battery" to "电量",
    "thermal" to "温度",
    "token_format" to "令牌格式",
    "repo_reachable" to "能访问仓库",
    "name_match" to "仓库名一致",
    "repo_private" to "仓库是私有的",
    "token_scope" to "令牌只管一个仓库",
  )

  /** 会话结束原因（SessionInfo.endReason）；空串 = 没有 */
  fun endReason(code: String): String = if (code.isEmpty()) "" else END[code] ?: REASON[code] ?: "已结束（$code）"

  fun reason(code: String?): String = if (code.isNullOrEmpty()) "" else REASON[code] ?: END[code] ?: blocked(code)

  /** 引擎返回的 blocked:xxx；不是 blocked: 开头的原样走 reason */
  fun blocked(code: String?): String {
    if (code.isNullOrEmpty()) return ""
    BLOCKED[code]?.let { return it }
    if (code.startsWith("blocked:")) return "被拒绝（${code.removePrefix("blocked:")}）"
    return REASON[code] ?: code
  }

  fun check(name: String): String = CHECK[name] ?: name

  fun endKeys(): Set<String> = END.keys

  fun reasonKeys(): Set<String> = REASON.keys

  fun blockedKeys(): Set<String> = BLOCKED.keys

  fun checkKeys(): Set<String> = CHECK.keys

  /** 本机试跑列表里每个动作的一句话说明（键要和 ActionRegistry 的动作一一对应，测试对拍） */
  private val ACTION = linkedMapOf(
    "lab.ping" to "连通检查，立刻回复",
    "lab.selftest" to "测试通道自检",
    "lab.off" to "远程结束会话",
    "device.facts" to "读手机型号、电量、温度、内存等（不含序列号和账号信息）",
    "engine.status" to "读虚拟机引擎现在的状态",
    "digest.collect" to "收集诊断摘要（带控制台文字）",
    "log.tail" to "取日志末尾几行",
    "frame.stats" to "统计一小段时间的出画帧率",
    "history.list" to "列出最近执行过的命令",
    "cancel" to "取消一条命令",
    "vm.boot" to "开机一台虚拟机并等它开好",
    "vm.stop" to "关机或强制停止",
    "vm.restart" to "重启虚拟机",
    "bench.m0" to "M0 基准：宿主和虚拟机对比",
    "bench.m0.both" to "两种运行模式各测一遍（约 5 到 10 分钟）",
    "bench.mech" to "机制测试：系统调用、缺页、进程切换",
    "cohost.m1" to "同址模式 M1：入口往返耗时",
    "cohost.c0" to "同址模式 C0：四个未知数探路",
    "gpu.g0a" to "GPU 直通 G0A 只读探路（约 20 秒）",
    "gpu.g2" to "GPU 转发自检 G2：开一次机跑自检",
    "vm.netdiag" to "虚拟机网络诊断",
    "vm.scene" to "复现 Settings 并抓崩溃",
    "vm.check" to "自检：传文件、剪贴板、声音、横屏挨个试",
    "vm.smooth" to "测流畅度（要停在虚拟机画面页）",
    "gpu.g0b" to "GPU G0B 追踪和出图环路（弹全屏画面，GPU 会满载）",
    "gpu.g0c" to "GPU G0C 五项测量（GPU 会满载，约 1 到 3 分钟）",
    "gpu.qti" to "QTI 句柄单项测试（故意喂改坏的句柄）",
    "root.virt" to "root 只读：虚拟化相关节点",
    "root.cpufreq" to "root 只读：CPU 和 GPU 频率",
    "root.thermal" to "root 只读：温度传感器",
    "root.selinux" to "root 只读：SELinux 状态",
    "root.sample" to "root 只读：连续采样",
  )

  fun actionDesc(name: String): String = ACTION[name] ?: ""

  fun actionKeys(): Set<String> = ACTION.keys

  fun phase(p: SessionInfo.Phase): String = when (p) {
    SessionInfo.Phase.OFF -> "已关闭"
    SessionInfo.Phase.STARTING -> "开启中"
    SessionInfo.Phase.ON -> "开着"
    SessionInfo.Phase.ENDING -> "正在关闭"
  }

  fun state(s: String): String = when (s) {
    "done" -> "完成"
    "failed" -> "失败"
    "cancelled" -> "已取消"
    "timeout" -> "超时"
    "running" -> "运行中"
    else -> s
  }

  fun tier(t: String): String = when (t) {
    "T0" -> "读取"
    "T1" -> "运行测试"
    "T2" -> "重型测试"
    "TR" -> "root 只读"
    else -> t
  }
}
