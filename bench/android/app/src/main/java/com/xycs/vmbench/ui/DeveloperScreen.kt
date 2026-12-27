package com.xycs.vmbench

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

// 开发者选项（设置里进，样稿里没有这一页，用同一套组件）：开机参数、图形、测试。
// 每一项的设置名、引擎调用都和旧版一样，只换外观：开关用 ToggleRow，要选一项的行点开用「选一项」弹窗。

@Composable
fun DeveloperScreen() {
  // 改完必须走 tick：下面几块的参数没变，只加一个本页的计数，LiveTick 里的内容会被 Compose 跳过，开关停在旧样子
  val changed = { AppState.refresh() }
  AppPage(header = { BackHeader("开发者选项") }) {
    item("remotelab") { Column(Modifier.fillMaxWidth()) { RemoteLabEntry() } }
    item("boot") { Column(Modifier.fillMaxWidth()) { LiveTick { BootSection(changed) } } }
    item("maker") { Column(Modifier.fillMaxWidth()) { LiveTick { MakerSection(changed) } } }
    item("accel") { Column(Modifier.fillMaxWidth()) { LiveTick { AccelSection(changed) } } }
    item("warn") { LimitNote() }
    item("gfx") { Column(Modifier.fillMaxWidth()) { LiveTick { GfxSection(changed) } } }
    item("tests") { Column(Modifier.fillMaxWidth()) { LiveTick { TestSection() } } }
    item("perf") { LiveTick { PerfBox() } }
  }
}

/** 开机参数：运行模式、同址模式测试、附加内核参数（和「内核与启动」里的启动参数是同一个设置） */
@Composable
private fun BootSection(changed: () -> Unit) {
  AppState.tick  // 引擎发进度就重组：一次性的开关（跳过 bpf 加载）被 VmEngine.bootKernel 取走并写回 false 之后，界面要跟着关（不然会一直显示开着）
  val e = engine
  val p = store.prefs()
  SectionLabel("开机参数")
  ListGroup {
    ListRow("内核与启动", "内核版本、启动参数、KernelSU 安全模式、详细开机日志", chevron = true, onClick = { AppState.go(Route.Kernel) })
    val held = e.current?.takeIf { e.isRunning(it) && e.recoverySafe(it) }
    val stale = if (e.runModeStale()) "（现在跑的是${RunMode.NAME[e.bootMode()]}，下次开机生效）" else if (held != null) "（" + recoverySafeText(held) + "）" else ""
    ListRow("运行模式", RunMode.DESC[e.runMode()] + stale, value = RunMode.NAME[e.runMode()], chevron = true, onClick = {
      AppState.choose("运行模式", RunMode.NAME.toList(), e.runMode()) {
        e.setRunMode(it)
        changed()
      }
    })
    ToggleRow("同址模式测试", "开机时加上 ${VmEngine.COHOST_TEST_ARGS}", p.getBoolean("cohostTest", false), {
      p.edit().putBoolean("cohostTest", it).apply()
      changed()
    })
    ToggleRow("GSI 应急：跳过 bpf 加载（只管下一次开机）", "不是修复：下次开机让 vinit 把 init 里的 exec_start bpfloader 换成直接放行（vm.bpf_skip=1），GSI 不再因 bpfloader 失败而重启，但没有 bpf 程序，联网多半不可用。对所有虚拟机生效（包括安卓 14），所以开机取走后自动关掉；默认关",
      p.getBoolean("bpfSkip", false), { on ->
        if (!on) {
          p.edit().putBoolean("bpfSkip", false).apply()
          changed()
        } else {
          AppState.confirm("打开「跳过 bpf 加载」？",
            "这是 GSI（安卓 16）一直在约 27 秒处重启时的应急手段，不是修复：下次开机起，虚拟机的启动程序会让安卓跳过 bpfloader（负责把网络用的 bpf 程序装进内核）。" +
              "这样安卓不会再因为它失败而整机重启，也许能走到桌面；但没有这些 bpf 程序，联网、流量统计多半用不了，系统服务还可能反复崩溃。" +
              "只在更新内核补丁（0074）后日志里仍然是「bpfloader exit code：38」时才用；平时请保持关闭。它对所有虚拟机生效（安卓 14 的 bpfloader 也会被跳过），所以只管下一次开机，开机后这个开关会自动关掉；" +
              "要让某一台 GSI 每次都跳过，在「附加内核参数」里写 vm.bpf_skip=1。需要先关机再开机才生效。", "开启") {
            p.edit().putBoolean("bpfSkip", true).apply()
            changed()
          }
        }
      })
    ToggleRow(RunMode.SYNC_TITLE, "修复，默认开。宿主进程的内存映射只补改过的那些页，不再每次把中间整段走一遍。关掉会加上 ${RunMode.SYNC_OFF_ARG}，和 v128 一样，只在对比开机快慢、或者怀疑它出错时用。只在同址模式有效，下次开机生效",
      p.getBoolean(RunMode.SYNC_PREF, true), { on ->
        p.edit().putBoolean(RunMode.SYNC_PREF, on).apply()
        changed()
      })
    ToggleRow(MemGive.TITLE, "默认开，还没在手机上验证过。切到后台、手机内存不多或者掉得很快时，让虚拟机丢掉一点没人用的文件缓存、把空闲的内存还给手机，少一点整个 App 被系统关掉的机会；在前台时只还空闲的，一小步一小步来；手机内存够用时什么也不做。改了马上生效" +
      if (p.getBoolean(MemGive.PREF_OFF, false)) "。上次归还后不到一分钟虚拟机就出错停了，自动关掉了" else "",
      p.getBoolean(MemGive.PREF, true), { on ->
        p.edit().putBoolean(MemGive.PREF, on).remove(MemGive.PREF_OFF).apply()
        changed()
      })
    ToggleRow("fork 实验：spawn 自旋", "只在同址模式有效（安全模式下开了也没用）。spawn 握手两边在睡 futex 之前先自旋（cohost_spawn_spin=2000 微秒）。不改 fork 的行为，只改等待方式；多烧一点电，默认关。和下一项分开量：两个一起开时请求方和 spawner 可能抢同一个大核",
      p.getBoolean("forkTune", false), { on ->
        p.edit().putBoolean("forkTune", on).apply()
        changed()
      })
    ToggleRow("fork 实验：spawner 绑大核", "只在同址模式有效。把宿主上做 clone 的 spawner 线程绑到最快的核（cohost_spawn_cpus=-1），borrower 会换回原来的掩码。不改 fork 的行为；默认关。先单独开，量过再和自旋一起试",
      p.getBoolean("forkPin", false), { on ->
        p.edit().putBoolean("forkPin", on).apply()
        changed()
      })
    ToggleRow("fork 实验：宿主 mmap 批量", "只在同址模式有效。把连续物理页合成一次宿主 mmap（um_tlb_batch=1，减少 fork / exec 时的宿主调用）。还没在手机上验证过，默认关；开了之后先看 M0 的对比和 /proc/umlstat 的 tlb_mmaps 再决定留不留" +
      if (p.getBoolean(RunMode.ACCEL[1].pref, false)) "。「同址加速」里的「${RunMode.ACCEL[1].title}」已经带上它了" else "",
      p.getBoolean("tlbBatch", false), { on ->
        if (!on) {
          p.edit().putBoolean("tlbBatch", false).apply()
          changed()
        } else {
          AppState.confirm("打开「宿主 mmap 批量」？",
            "这是一个性能实验：同址模式给新进程 / 新程序同步内存映射时，把物理上连续的页合成一次宿主 mmap，预期 fork / exec 更快。" +
              "它改的是内存映射同步这条最敏感的路径，没有在手机上跑过；万一出问题表现会是进程读到旧数据或崩溃。" +
              "下次开机才生效，随时可以在这里关掉；平时请保持关闭。", "开启") {
            p.edit().putBoolean("tlbBatch", true).apply()
            changed()
          }
        }
      })
    val follow = p.getBoolean(GuestDefaults.PREF_BATTERY, true)
    ToggleRow("虚拟电池", "实验，默认关。电量改由虚拟机内核里的一块电池给，安卓开机时就看得到，应用也能读到电压和剩余容量。关着时照旧用命令告诉安卓。" +
      (if (follow) "" else "先打开设置里的「电量跟随手机」才有用。") + "下次开机生效",
      p.getBoolean(GuestDefaults.PREF_BATTERY_DEV, GuestDefaults.BATTERY_DEV_DEF), { on ->
        p.edit().putBoolean(GuestDefaults.PREF_BATTERY_DEV, on).apply()
        changed()
      })
    ListRow(RunMode.JIT_TITLE, "实验，默认关，还没在手机上跑过。bpf 程序管联网权限和流量统计，平时由内核一条条解释，打开后编译成机器码再跑，联网可能省一点 CPU。「只自测」是开机时试一遍就关上，先选它；「开」是自测过了才用。没开到桌面时，App 会自动不带它再开。下次开机生效",
      value = RunMode.JIT_NAME[e.bpfJit()], chevron = true, onClick = {
        AppState.choose(RunMode.JIT_TITLE, RunMode.JIT_NAME.toList(), e.bpfJit()) {
          p.edit().putString(RunMode.JIT_PREF, RunMode.JIT_VALUES[it]).apply()
          changed()
        }
      })
    val direct = rememberOff("", p.getInt(RunMode.DIRECT_PREF, 0), e.direct.seq.get(), e.direct.percent, e.direct.active(), e.runMode(), e.running(), e.busy) { e.direct.status() }
    val kept = rememberOff(0L, p.getInt(RunMode.DIRECT_PREF, 0), e.direct.seq.get(), e.direct.active()) { if (e.direct.mode() == 0) e.direct.bytes() else 0L }
    ListRow(RunMode.DIRECT_TITLE, "实验，默认关，还没在手机上跑过。把常用的系统文件（库、应用、字体）解开存一份在手机里，虚拟机直接用，想省的是它自己的内存和反复解压的时间。" +
      "每个在用的系统多占最多 1.5 GB 存储（几台用同一个系统只存一份），虚拟机关着时在后台准备；手机空间不够就不做，照以前的方式开机。第一次准备会费电、发热，最好插着电；手机热、省电模式、电量低时先不做。先选「${RunMode.DIRECT_NAME[1]}」。" +
      "连着 ${BadBoots.MAX} 次没开起来会自动关掉。只在同址模式有效，下次开机生效" + listOf(direct, e.direct.last()).filter { it.isNotEmpty() }.joinToString("") { "。$it" },
      value = RunMode.DIRECT_NAME[e.direct.mode()], chevron = true, onClick = {
        AppState.choose(RunMode.DIRECT_TITLE, RunMode.DIRECT_NAME.toList(), e.direct.mode()) {
          e.direct.setMode(it)
          changed()
        }
      })
    if (kept > 0) ListRow("删掉「${RunMode.DIRECT_TITLE}」准备好的文件", "这个功能关着，它们用不上。以后再打开会重新准备", value = VmStore.sizeText(kept), chevron = true, onClick = {
      Thread({ e.direct.deleteAll() }, "direct-delete").start()
    })
    ListRow("附加内核参数", value = e.extraArgs().ifEmpty { "无" }, chevron = true, divider = false, onClick = {
      AppState.ask("附加内核参数", e.extraArgs(), "比如 loglevel=7", "下次开机加在内核命令行后面；里面写了的参数比运行模式优先（例如写了 cohost= 就按它的）。GSI 的 bpf 补丁 0074 默认开着，想关写 um_bpf_jited_len=0；fork 实验的值也能直接写 cohost_spawn_spin=… 等") {
        p.edit().putString("extraArgs", it.trim()).apply()
        changed()
      }
    })
  }
}

/** 只管导入的厂商系统（一加、OPPO、realme）的几样：试验的新加速、减负、刷新率、内存 */
@Composable
private fun MakerSection(changed: () -> Unit) {
  AppState.tick  // 新加速连着没开起来时引擎会把它关掉，界面要跟着变
  val e = engine
  val p = store.prefs()
  SectionLabel("厂商系统")
  ListGroup {
    ListRow(MakerBoost.TITLE, e.boost.desc(), value = MakerBoost.NAME[e.boost.level()], chevron = true, onClick = {
      AppState.choose(MakerBoost.TITLE, MakerBoost.choices(), e.boost.level()) {
        e.boost.set(it)
        changed()
      }
    })
    if (p.getBoolean(MemFlow.PREF, false)) {
      ToggleRow(MemFlow.CACHE_TITLE, "默认关，还没在手机上验证过。手机内存紧张时，再让虚拟手机一小块一小块地丢掉没在用的文件缓存，边丢边看有没有马上又读回来，读回来多就停。丢多了会更卡。开着时「${MemGive.TITLE}」不起作用。改了马上生效",
        p.getBoolean(MemFlow.CACHE_PREF, false), { on ->
          p.edit().putBoolean(MemFlow.CACHE_PREF, on).apply()
          changed()
        })
      ToggleRow(MemFlow.TRIM_TITLE, "默认关，还没在手机上验证过。虚拟手机在后台、手机内存很紧张、又没什么可还的时候，关掉虚拟手机里在后台的应用，好过整台被系统关掉。回来时那些应用要重新打开。改了马上生效",
        p.getBoolean(MemFlow.TRIM_PREF, false), { on ->
          p.edit().putBoolean(MemFlow.TRIM_PREF, on).apply()
          changed()
        })
    }
    ToggleRow(VmEngine.LEAN_TITLE, "默认开，还没在手机上验证过。只管导入的一加、OPPO、realme 系统，让桌面顺一点：关掉毛玻璃和部分动画，再停掉十几个在虚拟机里用不上的后台应用（高通的基带、定位这些，还有厂商自己的日志上报、网络加速、游戏助手），还如实告诉系统没有基带，免得它一直找。" +
      "关掉就是这些都不做，停掉的应用会回来，但和新装的一样，它们自己的数据是空的。下次开机生效",
      p.getBoolean(VmEngine.LEAN_PREF, true), { on ->
        p.edit().putBoolean(VmEngine.LEAN_PREF, on).apply()
        changed()
      })
    ToggleRow(GuestRefresh.PIN_TITLE, "默认开，还没在手机上验证过。只管导入的一加、OPPO、realme 系统。它们会按触摸、切换应用自己换刷新率，虚拟机和手机就对不上，滑动一顿一顿的。开着时让系统一直用虚拟机设置里选的那一档，自动就是手机现在的刷新率（会改系统设置里的「屏幕刷新率」），被换掉了会改回来。关掉就放回系统原来的设置，只在日志里记下它换成了多少。下次开机生效",
      p.getBoolean(GuestRefresh.PIN_PREF, true), { on ->
        p.edit().putBoolean(GuestRefresh.PIN_PREF, on).apply()
        changed()
      })
    ToggleRow(GuestRefresh.ADOPT_TITLE, "默认开，还没在手机上验证过。只管导入的一加、OPPO、realme 系统。多用几种办法看系统现在实际的刷新率；开机时画面不在前台就不改它，只跟着它；没换成会记下来、过一会儿再试；没锁定时系统自己换了，画面跟着它。关掉就和以前一样。下次开机生效",
      p.getBoolean(GuestRefresh.ADOPT_PREF, true), { on ->
        p.edit().putBoolean(GuestRefresh.ADOPT_PREF, on).apply()
        changed()
      })
    ToggleRow(VmEngine.QUEUES_TITLE, "实验，默认关，还没在手机上跑过。只管导入的一加、OPPO、realme 系统：同时最多两个应用在收广播（平常四个），解锁后那一阵少抢一点处理器（「${VmEngine.LEAN_TITLE}」开着时，几个用不上的服务本来就不再被叫起来，和这个开关无关）。代价是有应用收得慢时，后面的闹钟、短信、推送可能迟到。下次开机生效",
      p.getBoolean(VmEngine.QUEUES_PREF, false), { on ->
        p.edit().putBoolean(VmEngine.QUEUES_PREF, on).apply()
        changed()
      })
    ToggleRow(MemAuto.TITLE, "实验，默认关，还没在手机上验证过。只管导入的厂商系统，而且内存选的是「自动」：开机时手机空得多，就多给一点，最多 6 GB；空得不多还是和以前一样。给得多，手机剩得就少，切到后台更容易被系统关掉。自己定了内存的不受影响。下次开机生效",
      p.getBoolean(MemAuto.PREF, false), { on ->
        p.edit().putBoolean(MemAuto.PREF, on).apply()
        changed()
      })
    ToggleRow(VmEngine.NO_STOPS_TITLE, "默认关，只给测试「自己试」用。App 里写死了三个不启动的组件；打开后，自己试的那几次开机让这三个照常启动，看 App 能不能自己把它们找出来。平常开机不受影响",
      p.getBoolean(VmEngine.NO_STOPS_PREF, false), divider = false, onChange = { on ->
        p.edit().putBoolean(VmEngine.NO_STOPS_PREF, on).apply()
        changed()
      })
  }
}

/** 同址加速：每项一个开关，全部打开 / 关掉，逐项测试的入口；上次被自动关掉的话，先说为什么 */
@Composable
private fun AccelSection(changed: () -> Unit) {
  AppState.tick  // 开机出了问题时引擎会把开关写回关，界面要跟着关
  val e = engine
  val p = store.prefs()
  val on = RunMode.ACCEL.count { p.getBoolean(it.pref, false) }
  SectionLabel("同址加速", if (on > 0) "开了 $on 项" else null)
  e.guardNote()?.let { n ->
    Callout("${relTime(n.time)}：${n.text}", Tone.Warn, Ic.Warn, CalloutStyle.Box, action = "知道了" to {
      e.clearGuardNote()
      changed()
    }, modifier = Modifier.padding(top = 4.dp, bottom = 8.dp))
  }
  ListGroup {
    for (a in RunMode.ACCEL) {
      ToggleRow(a.title, a.desc + "（" + a.args.joinToString(" ") + "）", p.getBoolean(a.pref, false), {
        e.setAccel(it, listOf(a.pref))
        changed()
      })
    }
    val all = RunMode.ACCEL.map { it.pref }
    ListRow(if (on < all.size) "全部打开" else "全部关掉", onClick = {
      e.setAccel(on < all.size, all)
      changed()
    })
    if (on in 1 until all.size) ListRow("全部关掉", onClick = {
      e.setAccel(false, all)
      changed()
    })
    val c = e.current ?: remember { store.list().maxByOrNull { it.lastRun } }
    ListRow(CohostCheck.TITLE, if (e.cohostBusy) "测着…" + (e.cohostLabel ?: "") else if (c == null) "先建一台虚拟手机" else "点一次，每项单独开一次很短的虚拟机，看对不对、快多少；不动这台的数据",
      enabled = c != null, chevron = true, divider = false, onClick = { if (c != null) AppState.go(Route.CohostCheck(c.id)) })
  }
  FootNote(
    (if (RunMode.finalPolicy(if (e.runMode() == 1) RunMode.COHOST_ARGS else emptyList(), e.extraArgs().split(" ")) != "all") "现在不是同址模式，开了也不起作用。" else "") +
      "要配合同址模式用，下次开机生效。都还没在手机上验证过，先跑一遍逐项测试再开。带着加速开机出了问题，会自动全部关掉。",
  )
}

/** 图形：渲染方式、画面里的测流畅度按钮、自动滑动、atrace */
@Composable
private fun GfxSection(changed: () -> Unit) {
  val e = engine
  val p = store.prefs()
  SectionLabel("图形")
  ListGroup {
    ListRow("渲染方式", VmEngine.GFX_MODE_DESC[e.gfxMode] + if (e.gfxModeStale()) "（重开 App 后生效）" else "",
      value = VmEngine.GFX_MODE_NAME[e.gfxMode], chevron = true, onClick = {
        AppState.choose("渲染方式", VmEngine.GFX_MODE_NAME.toList(), e.gfxMode) {
          e.setGfxMode(it)
          changed()
        }
      })
    ListRow("GPU 直通驱动的调试选项", "只在画面不对时按要求填", value = e.gpuDebug().ifEmpty { "无" }, chevron = true, onClick = { askGpuDebug() })
    ToggleRow("触摸不攒批", "默认开，还没在手机上验证过。手指的位置一到就送进虚拟机，不等手机攒到下一次刷新，拖动可能更跟手；按着的时候多耗一点电。拖动变卡就关掉，改了马上生效", p.getBoolean(VmScreen.TOUCH_NOW_PREF, true), {
      p.edit().putBoolean(VmScreen.TOUCH_NOW_PREF, it).apply()
      changed()
    })
    ToggleRow("触摸带上真实的时间", "默认开，还没在手机上验证过。把手机攒下的每个触摸点连同它发生的时间一起送进虚拟机，滑动的速度算得更准。内核太旧就和以前一样，只送最新的一个点。改了马上生效",
      p.getBoolean(VmScreen.TOUCH_AGE_PREF, true), {
        p.edit().putBoolean(VmScreen.TOUCH_AGE_PREF, it).apply()
        changed()
      })
    ToggleRow("跟着手机的屏幕刷新", "实验，默认关，还没在手机上跑过。让虚拟机的每次刷新和手机屏幕对齐，少一些隔一阵卡一下的重复帧。要新内核和安卓 14 自带的图形服务，认不出来就不改；画面不对就关掉。下次开机生效",
      p.getBoolean(PhoneVsync.PREF, false), {
        p.edit().putBoolean(PhoneVsync.PREF, it).apply()
        changed()
      })
    ToggleRow("合成和送显一次做完", "实验，默认关，还没在手机上跑过。每一帧少在两个线程之间来回等。画面不对就关掉。重开 App 后生效",
      p.getBoolean(VmGfx.ONE_GO_PREF, false), {
        p.edit().putBoolean(VmGfx.ONE_GO_PREF, it).apply()
        changed()
      })
    ToggleRow("图形上下文建不出来时重试", "默认开，还没在手机上验证过。手机的图形驱动没答应时等一会儿再试，还不行就照实告诉虚拟机里的应用，并在诊断摘要里留一行；关掉就和以前一样，应用可能一画图就崩。重开 App 后生效",
      p.getBoolean(VmGfx.CTX_GUARD_PREF, true), {
        p.edit().putBoolean(VmGfx.CTX_GUARD_PREF, it).apply()
        changed()
      })
    ToggleRow("直接送手机的合成器", "实验，默认关，还没在手机上跑过。画面不再先画进窗口，每帧少拷贝一次。要安卓 10 以上；手机不给缓冲或者出了错，会自动退回原来的办法。重开 App 后生效",
      p.getBoolean(VmGfx.DIRECT_PREF, false), {
        p.edit().putBoolean(VmGfx.DIRECT_PREF, it).apply()
        changed()
      })
    ToggleRow("记下每次滑动", "默认开，只记不改画面。滑的时候记下每一帧在哪一段耽误了，诊断摘要里的「滑动」就是它。改了马上生效",
      p.getBoolean(SlideWatch.PREF, true), {
        p.edit().putBoolean(SlideWatch.PREF, it).apply()
        changed()
      })
    ToggleRow("滑动时推后诊断", "默认开。开机后 App 会自己跑几次诊断，正在滑的时候往后推，最多一分钟，免得拖慢画面。自己点的诊断不推。关掉就到点就跑",
      p.getInt(SlideWatch.WAIT_PREF, SlideWatch.WAIT_SEC) > 0, {
        p.edit().putInt(SlideWatch.WAIT_PREF, if (it) SlideWatch.WAIT_SEC else 0).apply()
        changed()
      })
    ToggleRow("画面里显示测流畅度", "画面的「工具」里多一个「测流畅度」", p.getBoolean("smoothBtn", false), {
      p.edit().putBoolean("smoothBtn", it).apply()
      changed()
    })
    ToggleRow("测流畅度时自动滑动", "关掉就自己在画面里滑", e.autoSwipe, {
      e.autoSwipe = it
      changed()
    })
    ToggleRow("同时录 atrace", "测流畅度时顺便抓调度和图形的 trace（整个测量期间都录，会拖慢画面让各段数字偏慢，8 MB 缓冲只留最后一段；只在看调度时开）", e.trace, {
      e.trace = it
      changed()
    }, divider = false)
  }
}

/** 测试：机制测试、测速、两种模式对比、网络诊断、Settings 复现、同址 M1 / C0、GPU 直通 G0 探路 */
@Composable
private fun TestSection() {
  val e = engine
  SectionLabel("测试")
  ListGroup {
    val c = e.current ?: remember { store.list().maxByOrNull { it.lastRun } }
    ListRow(GpuCheck.TITLE, if (e.gpuCheckBusy) "测着…" + GpuCheck.NAME[e.gpuCheckPart] else if (c == null) "先建一台虚拟手机" else "手机上和虚拟机里各画一遍，看这台手机能不能用 GPU 直通",
      icon = Ic.Chip, enabled = c != null, chevron = true, onClick = { if (c != null) AppState.go(Route.GpuCheck(c.id)) })
    ListRow(KernelCheck.TITLE, if (e.kernelCheckBusy) "测着…" else if (c == null) "先建一台虚拟手机" else "开一次很短的虚拟机，看内核缺哪些安卓 10–17 要用的东西",
      icon = Ic.Chip, enabled = c != null, chevron = true, onClick = { if (c != null) AppState.go(Route.KernelCheck(c.id)) })
    ListRow(DiskCheck.TITLE, if (e.diskCheckBusy) "测着…" else if (c == null) "先建一台虚拟手机" else "开一次很短的虚拟机，看加密的磁盘会慢多少（约一分半）；不动这台的数据",
      icon = Ic.Gauge, enabled = c != null, chevron = true, onClick = { if (c != null) AppState.go(Route.DiskCheck(c.id)) })
    ListRow(RomScan.TITLE, romSub(), icon = Ic.Help, chevron = true, onClick = { AppState.go(Route.RomCheck) })
    ListRow("机制测试", "宿主和虚拟机内核的系统调用、缺页、进程切换", icon = Ic.Gauge, chevron = true, onClick = { AppState.go(Route.Bench) })
    ListRow(Gap.TITLE, if (e.gap.busy) "测着…" else "同一套测试在手机和虚拟机里各做几遍，看每一项慢几倍（快速约四分钟）", icon = Ic.Gauge,
      chevron = true, onClick = { AppState.go(Route.Gap) })
    ListRow(KPerf.TITLE, if (e.kperf.busy) "测着…" else if (e.kperf.watching) "正在看虚拟机的线程…" else "不开虚拟机，量几件决定内核下一步怎么改的事（约一分半）", icon = Ic.Gauge,
      chevron = true, onClick = { AppState.go(Route.KPerf) })
    ListRow(SlideTest.TITLE, "App 自己上下滑 20 秒，看卡在哪一段；改设置前后各测一次就能比", icon = Ic.Gauge, chevron = true,
      onClick = { AppState.go(Route.SlideTest) })
    ListRow("M0 基准", if (e.perfBusy) "测着…" else "在虚拟机里测并和手机对比：速度、空着时的 CPU、应用冷启动（约一分半）", icon = Ic.Gauge,
      enabled = e.booted() && !e.perfBusy, chevron = true, onClick = { e.perfRun() })
    ListRow("M0 基准（仅手机）", if (e.perfBusy) "测着…" else "不用开虚拟机，先量手机基线（虚拟机要先关机）", icon = Ic.Gauge,
      enabled = !e.perfBusy, chevron = true, onClick = { e.perfHostRun() })
    CompareRow()
    ListRow("网络诊断", "开机后看虚拟机的网卡和联网检测", icon = Ic.Globe,
      enabled = e.booted() && !e.sceneBusy, chevron = true, onClick = {
        e.netDiagnose()
        e.current?.let { AppState.go(Route.Log(it.id)) }
      })
    ListRow("Settings 复现并抓崩溃", if (e.sceneBusy) "抓着…通常 1 到 3 分钟，别操作虚拟机" else "开 Settings 和时钟、抓崩溃堆栈，结果在诊断摘要最前面",
      icon = Ic.Info, enabled = e.booted() && !e.sceneBusy && !e.perfBusy, chevron = true, onClick = {
        if (e.sceneRun()) e.current?.let { AppState.go(Route.Log(it.id)) }
      })
    ListRow("同址模式 M1", if (e.m1Busy) "测着…" else "入口往返耗时（不用开虚拟机）", icon = Ic.Chip,
      enabled = !e.m1Busy && !e.gpuBusy, chevron = true, onClick = { e.m1Run() })
    ListRow("同址模式 C0", "四个未知数的探路测试", icon = Ic.Chip,
      enabled = !e.m1Busy && !e.gpuBusy, chevron = true, onClick = { e.c0Run() })
    ListRow("GPU 直通 G0 探路", if (e.gpuBusy) (when (e.gpuRunKind) { 3 -> "QTI 单项在跑（通常 30 到 60 秒）…"; 2 -> "G0C 在跑（约 1 到 3 分钟）…"; 1 -> "G0B 在跑（约 1 到 2 分钟）…"; else -> "测着…约 20 秒" }) else "不开虚拟机，只读查询手机 GPU 驱动，结果进诊断摘要",
      icon = Ic.Chip, enabled = e.gpuBlocked() == null, chevron = true, onClick = {
        AppState.confirm("运行 GPU 直通探路？",
          "会做：读 GPU 驱动信息；向 GPU 驱动申请一块 4 KB 内存和一个 GL 上下文再立刻释放；在本 App 里建一个 GL 环境和一块屏幕大小的图形缓冲再释放；检查系统库能不能读。" +
            "不会做：提交 GPU 命令、改任何设置、联网、复制或上传系统库。约 20 秒，期间别操作；结果存在 App 私有目录 logs/gpu-probe-*.txt，并出现在诊断摘要里。", "开始") { e.gpuProbeRun() }
      })
    ListRow("GPU 直通 G0C 测量", if (e.gpuBusy && e.gpuRunKind == 2) "G0C 在跑（约 1 到 3 分钟）…" else if (e.gpuBusy) "别的 GPU 探路在跑…" else "五项测量：库 ABI、Vulkan 能力、每帧调用数、显存对象、句柄改写（约 1 到 3 分钟）",
      icon = Ic.Chip, enabled = e.gpuBlocked() == null, chevron = true, onClick = { confirmGpuG0c() })
    ListRow("QTI 句柄单项测试", if (e.gpuBusy && e.gpuRunKind == 3) "QTI 单项在跑（通常 30 到 60 秒）…" else if (e.gpuBusy) "别的 GPU 探路在跑…" else "只测句柄这一项，和 G0C 里的第 5 项是同一份代码，通常 30 到 60 秒",
      icon = Ic.Chip, enabled = e.gpuBlocked() == null, chevron = true, onClick = { confirmGpuQti() })
    ListRow("GPU 直通 G0B 追踪 + 出图环路", if (e.gpuBusy) (when (e.gpuRunKind) { 3 -> "QTI 单项在跑（通常 30 到 60 秒）…"; 2 -> "G0C 在跑（约 1 到 3 分钟）…"; 1 -> "测着…约 1 到 2 分钟"; else -> "G0 探路在跑（约 20 秒）…" }) else "真实 GL / Vulkan 的 ioctl 追踪、出图环路（会弹全屏测试画面），含 G0A",
      icon = Ic.Chip, enabled = e.gpuBlocked() == null, chevron = true, onClick = { confirmGpuG0b() })
    ToggleRow("G0B 同时跑内存斜坡", "默认关。最多申请 512 MB（手机内存的 3% 封顶），可能让后台应用被系统清理；只管下一次 G0B，重开 App 回到关",
      e.gpuRamp, { on ->
        if (!on) e.setGpuRamp(false)
        else AppState.confirm("同时跑内存斜坡？",
          "G0B 最后会向 GPU 驱动逐步申请内存，每步 32 MB，最多 512 MB（不超过手机内存的 3%，可用内存低于 25% 或系统报低内存就立刻停并释放）。" +
            "这是探路里唯一可能让后台应用被系统清理的一项，跑完内存全部释放。只在你不介意后台应用被清掉时开。", "开启") { e.setGpuRamp(true) }
      }, enabled = !e.gpuBusy, leading = Ic.Chip, divider = false)
  }
}

/** 快速、安全各测一遍（实验室页也有） */
@Composable
internal fun CompareRow() {
  AppState.tick
  val e = engine
  ListRow("两种模式对比", if (e.perfBusy) "测着…" else e.compareSubtitle(), icon = Ic.Gauge, enabled = e.booted() && !e.perfBusy, chevron = true, onClick = {
    AppState.confirm("对比两种模式？", "先测一次现在的模式，再重启进另一个模式测一次，约 5 分钟，期间别操作（虚拟机里的应用会被关掉，文件不动）。" +
      "测完运行模式选项还原成你原来选的，下次开机生效。", "开始") { e.perfBoth() }
  })
}

/** G0B 的确认框：写明做什么、不做什么、要多久、会弹全屏画面 */
private fun confirmGpuG0b() {
  val e = engine
  val ramp = e.gpuRamp
  AppState.confirm("运行 GPU 直通 G0B？",
    "前台约 1 到 2 分钟，中间会弹出全屏测试画面十几秒（别切走）；不开虚拟机。先做一遍 G0A，再做：" +
      "在独立进程里让手机自己的 GL / Vulkan 画几个很小的图（清屏 + 几个三角形），同时记录它向 GPU 驱动发了哪些 ioctl（只记号码、结果和计时，不记画面内容）；" +
      "向驱动申请几块小内存、软件同步对象；在全屏画面上轮换 3 块图形缓冲提交 300 帧，量提交到释放的延迟。" +
      "不会做：手工构造 GPU 命令、改任何设置、联网、复制或上传系统库。" +
      (if (ramp) "\n\n已开启「同时跑内存斜坡」：最后会申请最多 512 MB，可能让后台应用被清理。" else "\n\n不跑内存斜坡。") +
      "\n结果存在 logs/gpu-probe-*.txt 和 logs/gpu-trace-*.txt，并出现在诊断摘要里。", "开始") { e.gpuProbeRun(true) }
}

/** G0C 的确认框：写明做什么、不做什么、要多久、会不会弹窗、改坏句柄的试验会让独立进程崩溃 */
private fun confirmGpuG0c() {
  val e = engine
  AppState.confirm("运行 GPU 直通 G0C 测量？",
    "约 1 到 3 分钟。请保持屏幕亮着、App 留在前台：切走会中止，后面几项就不测了。不开虚拟机、不装任何东西、不联网，数据不会离开手机。" +
      "不会弹出任何测试窗口，画图都在后台的独立进程里离屏完成。会做五项测量：" +
      "\n1. 读手机 GPU 库的文件头和接口清单（只记函数名、数量和哈希，不复制库）；" +
      "\n2. 读 Vulkan 的扩展、特性和上限；" +
      "\n3. 在独立进程里让手机自己的 GL 和 Vulkan 各画两组、每组 60 帧类似界面的场景（含 1080×2376 的离屏画布），数 GPU 驱动每帧被调用了几次；这期间 GPU 会短暂满载，手机可能发热；" +
      "\n4. 统计显存对象和同步对象的数量与大小；" +
      "\n5. 句柄测试（QTI）：先在后台的独立进程里一级一级地试「手机自己的图形库能不能把这块缓冲导入、用 GPU 读写、读回像素」，每一级单独记结果（哪一级不通就能看出来）；再把一块图形缓冲和一块 CPU 可读写的小缓冲的句柄里的整数（进程号、编号、大小等）逐个改掉，交给另一个独立进程重新导入，看它认不认。这一项是故意喂改坏的句柄：那个独立进程预计会崩溃好几次、自动重启，系统可能留下崩溃记录，不影响本 App 和系统；极少数情况下屏幕可能卡顿一下。结束后会再申请一块小缓冲，确认系统的图形分配器没被弄坏。" +
      "\n\n不会做：手工构造 GPU 命令、改任何设置、联网、跑内存斜坡。显存占用不超过约 200 MB，跑完全部释放。" +
      "\n\n结果存在 App 私有目录 logs/gpu-g0c-*.txt，并出现在诊断摘要里。", "开始") { e.gpuProbeRunC() }
}

/** QTI 句柄单项测试的确认框：同一份代码，只是不跑 G0C 的另外四项 */
private fun confirmGpuQti() {
  val e = engine
  AppState.confirm("运行 QTI 句柄单项测试？",
    "只测 G0C 里的第 5 项「句柄测试」，和完整 G0C 用的是同一份代码，所以结果可以直接对比；省掉另外四项（库 ABI、Vulkan 能力、每帧调用数、显存对象），通常 30 到 60 秒。" +
      "请保持屏幕亮着、App 留在前台：切走会中止。不开虚拟机、不装任何东西、不联网，数据不会离开手机，不会弹出测试窗口。" +
      "\n\n会做：" +
      "\n1. 在本 App 里申请一块屏幕大小的图形缓冲和一块 256×256 的 CPU 可读写小缓冲，自己读写一遍确认能用；" +
      "\n2. 在后台独立进程里一级一级地试：重新导入这块缓冲、用 GPU 读写、读回像素，每一级单独记结果，看哪一级不通；" +
      "\n3. 把句柄里的整数逐个改掉再交给独立进程导入。这一步是故意喂改坏的句柄：独立进程预计会崩溃几次、自动重启，系统可能留下崩溃记录，不影响本 App 和系统。结束后再申请一块小缓冲确认系统的图形分配器没被弄坏。" +
      "\n\n不会做：手工构造 GPU 命令、改任何设置、联网。跑完全部释放。" +
      "\n\n结果存在 App 私有目录 logs/gpu-g0cq-*.txt，并替换诊断摘要里 G0C 一段的句柄结果。", "开始") { e.gpuProbeRunCQti() }
}

/** 测速 / 对比的结果表（等宽字，终端那种深底） */
@Composable
private fun PerfBox() {
  val t = engine.perfTable ?: return
  RawBox(t, Modifier.padding(horizontal = Dim.Edge).padding(top = 12.dp))
}
