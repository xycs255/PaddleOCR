package com.xycs.vmbench

import androidx.compose.runtime.Composable

// 开发者选项的总表：每个开关叫什么、默认是什么、放在哪一组、搜什么能找到它。
// 页面（DeveloperScreen.kt）、「已修改」、设置里的搜索（SettingsSearch.kt）都从这张表生成：加一个新开关，在下面加一行就行。
// 名字和说明是资源的编号（strings_setting.xml 的 setting_dev_*），用的时候才取字，换了语言不会停在旧的。
// 默认值要和引擎读它时写的一样，DevTableTest 会对着源码查。

/** 表里的一行。key 在它那一段里不重样；name = 名字；words 是搜索时的别的叫法，空格分开，空的就不给搜；shown = 现在要不要显示 */
internal sealed class DevEntry(val key: String, val name: Int, val words: String, val shown: () -> Boolean = { true }) {
  val title: String get() = Words.get(name)
}

/** 能改的：有默认值，改过的会列在最上面，能改回去 */
internal sealed class DevSetting<T>(
  key: String, name: Int, words: String, val def: T, val get: () -> T, private val put: (T) -> Unit, shown: () -> Boolean = { true },
) : DevEntry(key, name, words, shown) {
  val changed: Boolean get() = get() != def

  /** 现在的值写成字 */
  abstract fun text(v: T = get()): String

  /** 改完一定要叫醒界面：引擎和 prefs 都不是 Compose 的状态 */
  fun set(v: T) {
    put(v)
    AppState.refresh()
  }

  fun reset() = set(def)

  /** 记下现在的值，返回「放回去」 */
  fun keep(): () -> Unit {
    val v = get()
    return { set(v) }
  }
}

/** 开关。sub 是下面的小字，null 就不写；ask = 打开前先问的标题和后果 */
internal class DevToggle(
  key: String, name: Int, words: String, def: Boolean, get: () -> Boolean, put: (Boolean) -> Unit, val sub: () -> String? = { null },
  val ask: Pair<Int, Int>? = null, val enabled: () -> Boolean = { true }, shown: () -> Boolean = { true },
) : DevSetting<Boolean>(key, name, words, def, get, put, shown) {
  override fun text(v: Boolean) = Words.get(if (v) R.string.setting_dev_on else R.string.setting_dev_off)

  fun turn(on: Boolean) {
    if (on && ask != null) AppState.confirm(Words.get(ask.first), Words.get(ask.second), Words.get(R.string.setting_dev_turn_on)) { set(true) } else set(on)
  }
}

/** 选一项。names 写在行右边；choices 是弹窗里的几项（默认就是 names） */
internal class DevPick(
  key: String, name: Int, words: String, private val names: () -> List<String>, get: () -> Int, put: (Int) -> Unit, val sub: @Composable () -> String? = { null },
  private val choices: () -> List<String> = names,
) : DevSetting<Int>(key, name, words, 0, get, put) {
  override fun text(v: Int) = names()[v]
  fun ask() = AppState.choose(title, choices(), get()) { set(it) }
}

/** 填一行字。ask = 点了怎么问；启动参数自己有输入框，不用 */
internal class DevText(key: String, name: Int, words: String, get: () -> String, put: (String) -> Unit, val ask: () -> Unit) : DevSetting<String>(key, name, words, "", get, put) {
  override fun text(v: String) = v.ifEmpty { Words.get(R.string.setting_dev_empty) }
}

/** 点了去一页，或者马上开始做的。c 是拿来测的那台（开着的，或者上次开的），needVm = 没有就点不了；gone = 要读文件才知道该不该收起来。什么都没改，所以不进「已修改」 */
internal class DevGo(
  key: String, name: Int, words: String, val sub: (VmConfig?) -> String? = { null }, val needVm: Boolean = false, val enabled: () -> Boolean = { true },
  val value: @Composable () -> String? = { null }, val gone: @Composable () -> Boolean = { false }, val run: (VmConfig?) -> Unit,
) : DevEntry(key, name, words)

/** 页面上的一段。part = null 是「更多设置」里的；sub 不为空 = 在「画面」下面的那一页里 */
internal class DevSection(val part: DevPart?, val key: String, private val name: Int?, val rows: List<DevEntry>, val sub: DevSub? = null) {
  fun title(): String? = name?.let { Words.get(it) }

  /** 这一行在哪：给 `Modifier.flash` 和 `AppState.jump` */
  fun at(e: DevEntry) = "$key/${e.key}"

  val route: Route get() = if (part == null) Route.MoreSettings else if (sub != null) Route.DevMore(sub) else Route.DevGroup(part)
}

/** 几个词用「 · 」连起来；null 的不算 */
private fun line(vararg s: String?): String? = s.filterNotNull().reduceOrNull { a, b -> Words.get(R.string.base_dot, a, b) }

private fun w(id: Int) = Words.get(id)

private val RESTART = R.string.base_after_restart
private val NOW = R.string.setting_now
private val APP = R.string.setting_after_app

/** 存在 prefs 里的开关。hint = 一句短的，now = 什么时候生效；都没有就不写 */
private fun toggle(
  pref: String, name: Int, def: Boolean, words: String, hint: Int? = null, now: Int? = null, ask: Pair<Int, Int>? = null, shown: () -> Boolean = { true },
  put: (Boolean) -> Unit = { store.prefs().edit().putBoolean(pref, it).apply() }, sub: () -> String? = { line(hint?.let(::w), now?.let(::w)) },
) = DevToggle(pref, name, words, def, { store.prefs().getBoolean(pref, def) }, put, sub, ask, shown = shown)

/** 厂商系统没开成时会先放下的几个（[MakerExtras]）：用户动过一个就重新试；放下了的写明白 */
private fun maker(pref: String, name: Int, def: Boolean, words: String, bit: Int, hint: Int? = null, now: Int? = null) =
  toggle(pref, name, def, words, put = { makerSwitch(pref, it) }, sub = { line(hint?.let(::w), now?.let(::w), dropped(bit)) })

private fun makerSwitch(pref: String, on: Boolean) {
  store.prefs().edit().putBoolean(pref, on).apply()
  engine.extras.forget()
}

private fun dropped(bit: Int) = if (engine.extras.allowed(bit)) null else w(R.string.setting_dev_failed_off)

private fun pref(k: String, def: Boolean = false) = store.prefs().getBoolean(k, def)

private fun names(vararg id: Int): () -> List<String> = { id.map(::w) }

/** 试震动在跑（结果是引擎写的一段诊断，照原样显示） */
private var trying = false

private fun tryVibrate() {
  trying = true
  AppState.refresh()
  Thread({
    val s = engine.tryVibrate()
    engine.ui.post {
      trying = false
      AppState.refresh()
      AppState.alert(w(R.string.setting_dev_vib), s)
    }
  }, "try-vibrate").start()
}

/** 同址加速各项的名字、别的说明 */
private val ACCEL_NAME = mapOf(
  "accelSvc" to R.string.setting_dev_accel_svc, "accelLazy" to R.string.setting_dev_accel_lazy, "accelTmpl" to R.string.setting_dev_accel_tmpl, "accelWait" to R.string.setting_dev_accel_wait,
  "accelIpi" to R.string.setting_dev_accel_ipi, "accelContig" to R.string.setting_dev_accel_contig, "accelHuge" to R.string.setting_dev_accel_huge,
)

/** 内核命令行后面加的参数。引擎的提示和日志里叫「附加内核参数」，是同一个 */
internal val BOOT_ARGS = DevText("args", R.string.setting_dev_args, "内核参数 附加内核参数 cmdline loglevel cohost 命令行 kernel command line", { engine.extraArgs() }, { v ->
  store.prefs().edit().apply { if (v.isBlank()) remove("extraArgs") else putString("extraArgs", v.trim()) }.apply()
}, {})

/** 去「画面」下面的一页。在搜索里由 DevSub 自己列，这里不给搜 */
private fun more(s: DevSub) = DevGo("more-" + s.name, s.label, "", value = { DEV.filter { it.sub == s }.sumOf { it.rows.size }.let { Words.count(R.plurals.setting_dev_items, it, it) } }) { AppState.go(Route.DevMore(s)) }

internal val DEV: List<DevSection> = listOf(
  // ---------------- 内核与启动 ----------------
  DevSection(DevPart.Boot, "args", R.string.setting_dev_args, listOf(BOOT_ARGS)),
  DevSection(DevPart.Boot, "opts", R.string.setting_dev_opts, listOf(
    toggle(KsuSafeBoot.PREF, R.string.setting_dev_ksu_safe, false, "模块 救砖 开不了机 ksu root 停用模块 module", R.string.setting_dev_ksu_safe_sub),
    toggle("verboseBoot", R.string.setting_dev_verbose, false, "verbose 调试 日志 详细开机日志 debug", R.string.setting_dev_verbose_sub),
    toggle("bpfSkip", R.string.setting_dev_bpf, false, "gsi 应急 bpfloader 重启 安卓 16", R.string.setting_dev_bpf_sub, ask = R.string.setting_dev_bpf_ask to R.string.setting_dev_bpf_body),
    DevPick(
      RunMode.JIT_PREF, R.string.setting_dev_jit, "bpf jit 联网 流量 network", names(R.string.setting_dev_off, R.string.setting_dev_jit_test, R.string.setting_dev_on), { engine.bpfJit() },
      { store.prefs().edit().putString(RunMode.JIT_PREF, RunMode.JIT_VALUES[it]).apply(); engine.extras.forget() }, { dropped(MakerExtras.JIT) },
    ),
    toggle(GuestDefaults.PREF_BATTERY_DEV, R.string.setting_dev_battery, GuestDefaults.BATTERY_DEV_DEF, "电量 电压 电池 voltage", put = { makerSwitch(GuestDefaults.PREF_BATTERY_DEV, it) }) {
      line(w(if (pref(GuestDefaults.PREF_BATTERY, true)) R.string.setting_dev_battery_sub else R.string.setting_dev_battery_need), dropped(MakerExtras.BATTERY))
    },
    toggle(Parts.PREF, R.string.setting_dev_parts, true, "底层分区 分区 metadata misc frp oem 解锁 parts.img partition", put = { makerSwitch(Parts.PREF, it); if (it) engine.recoveryAllow(BootDoctor.Remedy.PARTS) }) {
      line(w(R.string.setting_dev_parts_sub), dropped(MakerExtras.PARTS))
    },
    DevGo("selinux", R.string.system_s_selinux, "", { w(R.string.setting_dev_selinux_sub) }, needVm = true) { AppState.jump(vmPage(it!!.id, VmAt.SELINUX), VmAt.SELINUX) },
  )),
  DevSection(DevPart.Boot, "maker", R.string.setting_dev_maker, listOf(
    toggle(VmEngine.NO_STOPS_PREF, R.string.setting_dev_nostops, false, "不带写死的停用名单 厂商系统 自己试 停用名单 组件 oplus vendor", R.string.setting_dev_nostops_sub),
  )),
  DevSection(DevPart.Boot, "keys", R.string.engine_keys, listOf(
    toggle(VmEngine.TEE_PREF, R.string.setting_dev_keys, true, "安全密钥 密钥 tee keymint keystore gatekeeper 锁屏密码 keys", R.string.setting_dev_keys_sub),
    maker(VmEngine.RKP_PREF, R.string.setting_dev_rkp, true, "远程证书 远程认证 rkp rkpd keymint 证书 vm.rkp attestation", MakerExtras.RKP, now = RESTART),
  )),
  // ---------------- 加速 ----------------
  DevSection(DevPart.Accel, "accel", R.string.setting_dev_accel, RunMode.ACCEL.map { a ->
    toggle(
      a.pref, ACCEL_NAME.getValue(a.pref), false, "同址加速 " + a.title + " " + a.shortName + " " + a.args.joinToString(" "), if (a.pref == "accelWait") R.string.setting_dev_more_power else null,
      put = { engine.setAccel(it, listOf(a.pref)) },
    )
  }),
  DevSection(DevPart.Accel, "common", R.string.setting_dev_common, listOf(
    toggle(CommonTune.PREF, R.string.setting_dev_tune, true, "原版 gsi 卡顿 java 堆 内存 后台 commontune lag", put = { engine.tune.set(it) }) {
      line(w(R.string.setting_dev_tune_sub), if (engine.tune.autoOff()) w(R.string.setting_dev_failed_off) else null)
    },
    DevPick(
      MakerBoost.PREF, R.string.setting_dev_boost, "一加 oppo realme 卡顿 新加速 压缩内存 zram lag oneplus", { List(MakerBoost.MAX + 1) { if (it == 0) w(R.string.setting_dev_off) else Words.get(R.string.setting_dev_level, it) } },
      { engine.boost.level() }, { engine.boost.set(it) }, { boostSub() },
      names(
        R.string.setting_dev_off, R.string.setting_dev_level_1, R.string.setting_dev_level_2, R.string.setting_dev_level_3, R.string.setting_dev_level_4, R.string.setting_dev_level_5,
      ),
    ),
    toggle(MakerBoost.STOCK_PREF, R.string.setting_dev_boost_stock, false, "新加速也用在原版系统上 新加速 原版 gsi 压缩内存 zram stockboost", put = { engine.boost.setStock(it) }) {
      line(w(R.string.setting_dev_boost_stock_sub), if (engine.boost.stockOff()) w(R.string.setting_dev_failed_off) else null)
    },
    maker(
      VmEngine.TOP_SHARE_PREF, R.string.setting_dev_top, true, "应用优先用核 卡顿 滑动 topshare cpu.shares 抢核 后台 调度 时钟 um_sched_clock um_wake_heavy um_fifo_ui 实时 主线程 foreground lag", MakerExtras.TOP,
      R.string.setting_dev_top_sub,
    ),
  )),
  DevSection(DevPart.Accel, "each", null, listOf(
    DevGo("each", R.string.setting_dev_each, "同址逐项测试 加速 测试 自测 同址 acceleration", { w(if (engine.cohostBusy) R.string.setting_dev_testing else R.string.setting_dev_each_sub) }, needVm = true) {
      AppState.go(Route.CohostCheck(it!!.id))
    },
  )),
  DevSection(DevPart.Accel, "maker", R.string.setting_dev_maker, listOf(
    toggle(VmEngine.QUEUES_PREF, R.string.setting_dev_queues, false, "同时收广播的应用减半 厂商系统 一加 oppo realme 广播 卡顿 收广播减半 vendor", R.string.setting_dev_queues_sub),
  )),
  DevSection(DevPart.Accel, "ex", R.string.setting_dev_ex, listOf(
    toggle(RunMode.SYNC_PREF, R.string.setting_dev_sync, true, "同址 只同步改过的页 同步 cohost_sync", R.string.setting_dev_sync_sub),
    toggle("forkTune", R.string.setting_dev_fork_spin, false, "fork 实验 spawn 自旋 cohost_spawn_spin", R.string.setting_dev_more_power),
    toggle("forkPin", R.string.setting_dev_fork_pin, false, "fork 实验 spawner 绑大核 cohost_spawn_cpus"),
    toggle(RunMode.TLB_BATCH_PREF, R.string.setting_dev_tlb, false, "fork 实验 宿主 mmap 批量 um_tlb_batch", ask = R.string.setting_dev_tlb_ask to R.string.setting_dev_tlb_body) {
      if (pref(RunMode.ACCEL[1].pref)) Words.get(R.string.setting_dev_tlb_in, w(R.string.setting_dev_accel_lazy)) else null
    },
    toggle("cohostTest", R.string.setting_dev_self, false, "同址模式测试 cohost 自检") { Words.get(R.string.setting_dev_self_sub, VmEngine.COHOST_TEST_ARGS) },
  )),
  // ---------------- 内存 ----------------
  DevSection(DevPart.Memory, "direct", null, listOf(
    DevPick(
      RunMode.DIRECT_PREF, R.string.setting_dev_direct, "省内存 um_direct 映射 存储 storage", names(R.string.setting_dev_off, R.string.setting_dev_direct_data, R.string.setting_dev_direct_all),
      { engine.direct.mode() }, { engine.direct.setMode(it) }, { directSub() },
    ),
    toggle(MemCap.PREF, R.string.setting_dev_mem_cap, true, "按手机的余量给虚拟机内存 手机紧张时少用 放开 压缩 被清理 关掉 杀 o-kill um_mem_hold", now = RESTART, put = { engine.setMemCap(it) }),
    toggle(MemCap.GAME_PREF, R.string.setting_dev_mem_game, false, "游戏管理 限额 内存上限 o-kill 一加 oppo realme 卡顿 games", R.string.setting_dev_mem_game_sub, RESTART,
      shown = { pref(MemCap.PREF, true) && MemCap.gameFits(VmEngine.memLimits(), store.totalRamMb()) }),
    DevGo("direct-del", R.string.setting_dev_direct_del, "", value = { VmStore.sizeText(directKept()) }, gone = { directKept() == 0L }) { Thread({ engine.direct.deleteAll() }, "direct-delete").start() },
    toggle(MemFlow.CACHE_PREF, R.string.setting_dev_flow_cache, false, "手机内存不够时 也按余量丢文件缓存 归还内存 文件缓存", now = NOW, shown = { pref(MemFlow.PREF) }),
    toggle(MemFlow.TRIM_PREF, R.string.setting_dev_flow_trim, false, "手机很紧张时先关虚拟机里的后台应用 归还内存 后台应用", now = NOW, shown = { pref(MemFlow.PREF) }),
  )),
  DevSection(DevPart.Memory, "maker", R.string.setting_dev_maker, listOf(
    toggle(MemAuto.PREF, R.string.setting_dev_mem_auto, false, "手机空得多时多给内存 厂商系统 一加 oppo realme 运存 自动内存 6 gb ram", now = RESTART),
    toggle(BootTrim.PREF, R.string.setting_dev_trim, true, "厂商系统 一加 oppo realme 空进程 后台应用 刚开机 卡顿 boottrim lag", R.string.setting_dev_trim_sub, RESTART),
  )),
  // ---------------- 画面 ----------------
  DevSection(DevPart.Graphics, "gfx", R.string.setting_dev_g_render, listOf(
    DevPick("gfxMode", R.string.setting_dev_gfx, "gfx 画面 花屏 异步 同步 glitch", names(R.string.setting_dev_gfx_0, R.string.setting_dev_gfx_1, R.string.setting_dev_gfx_2), { engine.gfxMode }, { engine.setGfxMode(it) },
      { if (engine.gfxModeStale()) w(APP) else null }),
    DevText("gpuDebug", R.string.setting_dev_gpu_debug, "直通驱动的调试选项 tu_debug turnip 花屏 错位 分块 gmem sysmem 驱动 直通 driver", { engine.gpuDebug() }, { engine.setGpuDebug(it) }, ::askGpuDebug),
    maker(VmGfx.ONE_GO_PREF, R.string.setting_dev_one_go, true, "图层直接在手机上合成 合成和送显一次做完 合成服务 hwc 延迟 帧 掉帧 整屏 compose", MakerExtras.COMPOSE, now = APP),
    more(DevSub.Cache),
  )),
  DevSection(DevPart.Graphics, "cache", null, listOf(
    toggle(VmGfx.CTX_GUARD_PREF, R.string.setting_dev_ctx_retry, true, "图形上下文建不出来时重试 崩溃 opengl crash", now = APP),
    toggle(CtxRelief.PREF, R.string.setting_dev_ctx_free, true, "图形上下文快用完时请后台应用放掉 崩溃 opengl 32 闪退 上下文 crash", R.string.setting_dev_ctx_free_sub, APP),
    toggle(VmGfx.BIN_FMT_PREF, R.string.setting_dev_bin, true, "应用别白存着色器 gpu 程序 二进制 缓存 冷启动 打开应用 卡顿 opengl 转发 cache", R.string.setting_dev_bin_sub, APP),
  ), DevSub.Cache),
  DevSection(DevPart.Graphics, "show", R.string.setting_dev_g_show, listOf(
    maker(PhoneVsync.PREF, R.string.setting_dev_vsync, true, "vsync 刷新率 卡顿 重复帧 跟着手机的屏幕刷新", MakerExtras.VSYNC, now = RESTART),
    toggle(VmGfx.DIRECT_PREF, R.string.setting_dev_direct_show, true, "直接送手机的合成器 延迟 拷贝 帧 latency", now = APP),
    maker(SfTiming.PREF, R.string.setting_dev_sf, false, "合成多留一个周期 合成服务 surfaceflinger 掉帧 漏帧 卡顿 高刷 sfdepth vm.sf.depth", MakerExtras.SF, R.string.setting_dev_sf_sub, RESTART),
    more(DevSub.Buffers),
  )),
  DevSection(DevPart.Graphics, "buffers", null, listOf(
    toggle(VmGfx.POST_ASYNC_PREF, R.string.setting_dev_post, true, "直接送时不等显卡画完 延迟 卡顿 帧 gpu 直通 撕裂 花屏 直接送 tearing", R.string.setting_dev_post_sub, APP),
    toggle(VmGfx.PRESENT_AT_PREF, R.string.setting_dev_early, true, "画面早一点交 到点再换 滑动 卡顿 掉帧 漏帧 延迟 跟手 余量 惯性 presentat latency", R.string.setting_dev_early_sub, APP),
    toggle(VmGfx.PICK_FOUR_PREF, R.string.setting_dev_four, true, "直接送 等缓冲 掉帧 卡顿 第四块 送显多备一块缓冲", now = APP),
  ), DevSub.Buffers),
  DevSection(DevPart.Graphics, "touch", R.string.setting_dev_g_touch, listOf(
    toggle(VmScreen.TOUCH_NOW_PREF, R.string.setting_dev_touch_now, true, "触摸不攒批 跟手 拖动 延迟 latency", now = NOW),
    toggle(VmScreen.TOUCH_AGE_PREF, R.string.setting_dev_touch_age, true, "触摸带上真实的时间 滑动 速度", now = NOW),
    more(DevSub.Maker),
  )),
  DevSection(DevPart.Graphics, "rates", null, listOf(
    toggle(GuestRefresh.PIN_PREF, R.string.setting_dev_pin, true, "厂商系统锁定刷新率 一加 oppo realme 120hz 高刷 帧率 卡顿 vendor"),
    toggle(GuestRefresh.ADOPT_PREF, R.string.setting_dev_adopt, true, "跟上实际的刷新率 厂商系统 一加 oppo realme 120hz 高刷 帧率 fpsadopt vendor"),
    toggle(GuestRefresh.HOLD_PREF, R.string.setting_dev_hold, true, "不按应用降刷新率 厂商系统 一加 oppo realme 120hz 90hz 高刷 帧率 卡顿 应用 romfpshold vendor", R.string.setting_dev_hold_sub),
  ), DevSub.Maker),
  DevSection(DevPart.Graphics, "smooth", R.string.setting_dev_g_smooth, listOf(
    toggle("smoothBtn", R.string.setting_dev_smooth, false, "画面里显示测流畅度 测流畅度 帧率 fps 卡顿", R.string.setting_dev_smooth_sub),
    DevToggle("swipe", R.string.setting_dev_swipe, "测流畅度时自动滑动 测流畅度 帧率", true, { engine.autoSwipe }, { engine.autoSwipe = it }),
    DevToggle("atrace", R.string.setting_dev_atrace, "同时录 trace 调度", false, { engine.trace }, { engine.trace = it }, { w(R.string.setting_dev_atrace_sub) }),
    more(DevSub.Record),
  )),
  DevSection(DevPart.Graphics, "record", null, listOf(
    toggle(SlideWatch.PREF, R.string.setting_dev_rec_slide, true, "诊断摘要 卡顿 记下每次滑动", now = NOW),
    DevToggle(SlideWatch.WAIT_PREF, R.string.setting_dev_rec_wait, "滑动时推后诊断 推后诊断 卡顿 开机后 自动诊断 diagwait", true, { store.prefs().getInt(SlideWatch.WAIT_PREF, SlideWatch.WAIT_SEC) > 0 },
      { store.prefs().edit().putInt(SlideWatch.WAIT_PREF, if (it) SlideWatch.WAIT_SEC else 0).apply() }, { w(NOW) }),
    toggle(VmEngine.LATE_PREF, R.string.setting_dev_rec_late, true, "自动诊断晚点做 卡顿 推后 错开 diaglate", now = RESTART),
    toggle(VmEngine.AUTO_PREF, R.string.setting_dev_rec_low, true, "自动脚本让路 卡顿 开机后 后台 wifi autolow", now = NOW),
    toggle(AppOpens.PREF, R.string.setting_dev_rec_open, true, "记下点开应用多久 诊断摘要 冷启动 热启动 慢 openlog slow", now = RESTART),
  ), DevSub.Record),
  // ---------------- 测试 ----------------
  DevSection(DevPart.Test, "near", R.string.setting_dev_near, listOf(
    DevGo("cmp", R.string.setting_dev_cmp, "两种模式对比 测速 跑分 快速模式 安全模式 speed", { if (engine.perfBusy) w(R.string.setting_dev_testing) else booted(R.string.setting_dev_cmp_sub) },
      enabled = { engine.booted() && !engine.perfBusy }) { confirmCompare() },
    DevGo("net", R.string.setting_dev_net, "联网 断网 wifi 上不了网 offline internet", { booted(null) }, enabled = { engine.booted() && !engine.sceneBusy }) {
      engine.netDiagnose()
      engine.current?.let { AppState.go(Route.Log(it.id)) }
    },
    DevGo("vib", R.string.setting_dev_vib, "试震动 振动 触感 马达 没震 haptic", { if (trying) w(R.string.setting_dev_testing) else booted(null) }, enabled = { engine.booted() && !trying }) { tryVibrate() },
    DevGo("slide", R.string.setting_dev_slide, "卡顿 帧率 流畅 掉帧 比一比 smooth fps", { w(R.string.setting_dev_slide_sub) }) { AppState.go(Route.SlideTest) },
    DevGo("gap", R.string.setting_dev_gap, "和真机对比 跑分 差距 慢几倍 slow", { doing(engine.gap.busy, R.string.setting_dev_gap_sub) }) { AppState.go(Route.Gap) },
    DevGo("gpu", R.string.setting_dev_gpu, "直通测试 显卡 直通 图形 字形图 花字 花屏 色块 三分钟 分块 快慢 passthrough", { doing(engine.gpuCheckBusy, R.string.setting_dev_gpu_sub) }, needVm = true) { AppState.go(Route.GpuCheck(it!!.id)) },
    DevGo("kcheck", R.string.setting_dev_kcheck, "kernel 内核", { doing(engine.kernelCheckBusy, R.string.setting_dev_kcheck_sub) }, needVm = true) { AppState.go(Route.KernelCheck(it!!.id)) },
    DevGo("disk", R.string.setting_dev_disk, "加密 存储 磁盘 storage", { doing(engine.diskCheckBusy, R.string.setting_dev_disk_sub) }, needVm = true) { AppState.go(Route.DiskCheck(it!!.id)) },
    DevGo("rom", R.string.setting_dev_rom, "rom 检查 刷机包 厂商 payload ota 一加 oppo realme 缺什么", { doing(engine.rom.busy(), R.string.setting_dev_rom_sub) }) { AppState.go(Route.Import) },
    DevGo("m0", R.string.setting_dev_m0, "M0 基准 测速 跑分 实验室 性能 只测手机 仅手机 基线 测试记录 speed score", { doing(engine.perfBusy, R.string.setting_dev_m0_sub) }) { AppState.go(Route.Lab) },
  )),
  DevSection(DevPart.Test, "far", R.string.setting_dev_far, listOf(
    DevGo("bench", R.string.setting_dev_bench, "系统调用 缺页 进程切换", { w(R.string.setting_dev_bench_sub) }) { AppState.go(Route.Bench) },
    DevGo("kperf", R.string.setting_dev_kperf, "kperf 性能", {
      if (engine.kperf.busy) w(R.string.setting_dev_testing) else w(if (engine.kperf.watching) R.string.setting_dev_kperf_watch else R.string.setting_dev_disk_sub)
    }) { AppState.go(Route.KPerf) },
    DevGo("scene", R.string.setting_dev_scene, "复现并抓崩溃 复现 崩溃 堆栈 settings crash stack", { if (engine.sceneBusy) w(R.string.setting_dev_testing) else booted(R.string.setting_dev_scene_sub) },
      enabled = { engine.booted() && !engine.sceneBusy && !engine.perfBusy }) { if (engine.sceneRun()) engine.current?.let { AppState.go(Route.Log(it.id)) } },
    DevGo("m1", R.string.setting_dev_m1, "cohost 入口", { doing(engine.m1Busy, R.string.setting_dev_m1_sub) }, enabled = { !engine.m1Busy && !engine.gpuBusy }) { engine.m1Run() },
    DevGo("c0", R.string.setting_dev_c0, "cohost", enabled = { !engine.m1Busy && !engine.gpuBusy }) { engine.c0Run() },
    DevGo("g0", R.string.setting_dev_g0, "gpu 直通 探路 显卡 kgsl", { gpuSub(0, R.string.setting_dev_g0_sub) }, enabled = { engine.gpuBlocked() == null }) { confirmGpuG0() },
    DevGo("g0c", R.string.setting_dev_g0c, "gpu 直通 显卡 vulkan", { gpuSub(2, R.string.setting_dev_g0c_sub) }, enabled = { engine.gpuBlocked() == null }) { confirmGpuG0c() },
    DevGo("qti", R.string.setting_dev_qti, "句柄单项测试 显卡 gralloc 句柄单项", { gpuSub(3, R.string.setting_dev_qti_sub) }, enabled = { engine.gpuBlocked() == null }) { confirmGpuQti() },
    DevGo("g0b", R.string.setting_dev_g0b, "gpu 直通 出图环路 显卡 ioctl", { gpuSub(1, R.string.setting_dev_g0b_sub) }, enabled = { engine.gpuBlocked() == null }) { confirmGpuG0b() },
    DevToggle("ramp", R.string.setting_dev_ramp, "同时跑内存斜坡 显存 graphics memory", false, { engine.gpuRamp }, { engine.setGpuRamp(it) }, { w(R.string.setting_dev_ramp_sub) },
      ask = R.string.setting_dev_ramp_ask to R.string.setting_dev_ramp_body, enabled = { !engine.gpuBusy }),
  )),
  // ---------------- 更多设置：整个 App 共用 ----------------
  DevSection(null, "save", R.string.setting_save, listOf(
    toggle(MemGive.PREF, R.string.setting_memgive, true, "手机内存紧张时归还内存 被杀 后台 被关掉 省内存 ram", put = { store.prefs().edit().putBoolean(MemGive.PREF, it).remove(MemGive.PREF_OFF).apply() }) {
      w(if (pref(MemGive.PREF_OFF)) R.string.setting_memgive_off else R.string.setting_memgive_sub)
    },
    toggle(HwVideo.PREF, R.string.setting_video, true, "视频 硬解 软解 解码 掉帧 卡顿 省电 1080p 4k 60 youtube h264 hevc h265 vp9 codec decoder video", put = { engine.setHwVideo(it) }) {
      if (engine.hwVideo()) engine.hwVideoCant()?.let { Say.of(it) } ?: w(R.string.setting_video_sub) else w(R.string.setting_video_sub)
    },
    toggle(VmEngine.LEAN_PREF, R.string.setting_lean, true, "厂商系统减负 一加 oppo realme 卡顿 动画 毛玻璃 后台应用 lag animation", R.string.setting_lean_sub),
    toggle(CrashWatch.PREF, R.string.setting_crash, true, "反复崩的自动停 一加 oppo realme 崩溃 重启 服务 停用 卡顿 发热 crashstop", R.string.setting_crash_sub),
  )),
)

/** 开发者选项里的开关和选项（不含更多设置那几个） */
internal val DEV_SETTINGS: List<DevSetting<*>> = DEV.filter { it.part != null }.flatMap { it.rows }.filterIsInstance<DevSetting<*>>()

/** 改动过的：和默认值不一样的。读的是引擎和 prefs，调用的地方要跟着 tick 重读 */
internal fun devChanged(): List<DevSetting<*>> = DEV_SETTINGS.filter { it.changed }

// ---- 行下面的小字 ----

/** 要开着虚拟机才能做的：没开就写要先开 */
private fun booted(sub: Int?): String? = if (!engine.booted()) w(R.string.setting_dev_not_running) else sub?.let(::w)

private fun doing(busy: Boolean, sub: Int): String = w(if (busy) R.string.setting_dev_testing else sub)

/** kind = [VmEngine.gpuRunKind]：在跑的那一项写「正在测试」，别的写为什么点不了 */
private fun gpuSub(kind: Int, sub: Int): String = w(
  if (engine.gpuBusy && engine.gpuRunKind == kind) R.string.setting_dev_testing
  else if (engine.gpuBlocked() == null) sub
  else if (engine.running()) R.string.setting_dev_running_vm
  else R.string.setting_dev_busy,
)

private fun boostSub(): String? {
  val n = engine.boost.level()
  return line(
    w(R.string.setting_dev_boost_sub),
    if (engine.boost.autoOff()) w(R.string.setting_dev_failed_off) else if (n >= MakerBoost.FLOW && !pref(MemFlow.PREF)) w(R.string.setting_dev_boost_flow) else null,
  )
}

/** 系统文件直接映射：占多少、正在准备、上次用得怎么样（要读文件，在后台算） */
@Composable
private fun directSub(): String? {
  val d = engine.direct
  val used = rememberOff(0L, d.mode(), d.seq.get(), d.active()) { d.bytes() }
  return line(
    w(R.string.setting_dev_direct_sub),
    if (d.autoOff()) w(R.string.setting_dev_failed_off) else if (d.making()) Words.get(R.string.setting_dev_direct_doing, d.percent) else if (d.gaveUp()) w(R.string.setting_dev_direct_bad) else if (used > 0) Words.get(R.string.setting_dev_direct_has, VmStore.sizeText(used)) else null,
    if (d.mode() == 0) null else if (d.skipped()) w(R.string.setting_dev_direct_refused) else d.hitLast().takeIf { it >= 0 }?.let { Words.get(R.string.setting_dev_direct_hit, it) },
  )
}

/** 功能关着、以前准备好的文件还占多少 */
@Composable
private fun directKept(): Long {
  val d = engine.direct
  return rememberOff(0L, d.mode(), d.seq.get(), d.active()) { if (d.mode() == 0) d.bytes() else 0L }
}
