package com.xycs.vmbench

// 引擎说的话 → 界面上的字。引擎里的中文有的拿来判断、有的已经存进了文件（传输记录、失败原因），不能直接换语言；
// 要给人看时在这里对到资源上：先看这里的短说法，没有的交给 Say（引擎那张对照表），英文里连它也不认得的给一句通用的。

private val HAN = Regex("[\u4e00-\u9fa5]")
private val QUOTE = Regex("“[^”]*”")

/** 英文界面里还剩中文（对照表没有这一句）；引号里的名字不算 */
internal fun halfDone(s: String): Boolean = !Words.zh() && HAN.containsMatchIn(s.replace(QUOTE, ""))

/** 引擎的一句话换成现在的语言；换不全就用 other */
internal fun engineText(t: String, other: Int = R.string.phone_said_other): String = Say.of(t).let { if (halfDone(it)) Words.get(other) else it }

private class Rule(re: String, val id: Int, val arg: Int = 0) {
  val re = Regex(re)
}

private fun List<Rule>.say(t: String): String? = firstNotNullOfOrNull { s -> s.re.find(t)?.let { m -> if (s.arg == 0) Words.get(s.id) else Words.get(s.id, m.groupValues[s.arg]) } }

/** 为什么现在不能做（cannotStart、guestBusy、cannotModify……）；前面的先对 */
private val CANNOT = listOf(
  Rule("^等安卓启动完成|^先开机", R.string.phone_said_wait_boot), Rule("正在关机", R.string.phone_said_closing), Rule("虚拟机正在重启", R.string.phone_said_rebooting),
  Rule("^KernelSU 操作还没完", R.string.phone_said_root_busy), Rule("^正在(测|抓|和真机对比)", R.string.phone_said_testing), Rule("^已经在运行", R.string.phone_said_running),
  Rule("^「(.*)」还开着", R.string.phone_said_other_on, 1), Rule("^正在启动：刚才停了", R.string.phone_said_again), Rule("^正在启动", R.string.phone_said_starting),
  Rule("^还没下载系统", R.string.phone_said_no_system), Rule("导入系统已经删了", R.string.phone_said_system_gone), Rule("正在导入", R.string.phone_said_importing),
  Rule("恢复快照没做完", R.string.phone_said_restore), Rule("停用子进程限制", R.string.phone_said_limit), Rule("GPU 探路在跑", R.string.phone_said_probe), Rule("GPU 探路卡住", R.string.phone_said_probe_stuck),
  Rule("没有安卓版内核", R.string.phone_said_no_kernel), Rule("^先关机", R.string.phone_said_off_first), Rule("^正在准备开机", R.string.phone_said_preparing), Rule("虚拟机停了", R.string.phone_said_stopped), Rule("^手机空间不够|^手机剩余空间不到", R.string.phone_tr_full), Rule("画中画", R.string.phone_pip_none),
)

/** 开不了是因为系统还没下载 */
internal fun lacksSystem(why: String?): Boolean = why != null && why.startsWith("还没下载系统")

internal fun said(t: String, other: Int = R.string.phone_said_other): String {
  if (!HAN.containsMatchIn(t)) return t
  if (lacksSystem(t) && engine.downloading) return Words.get(R.string.phone_said_get_first)
  CANNOT.say(t)?.let { return it }
  Regex("还要约 ([\\d.]+ GB)").find(t)?.let { return Words.get(R.string.phone_said_space, it.groupValues[1]) }
  Regex("^(.*)，等它做完$").find(t)?.let { return Words.get(R.string.phone_said_job, jobText(it.groupValues[1])) }
  return engineText(t, other)
}

private val JOBS = listOf(
  Rule("^拍快照", R.string.phone_job_snap), Rule("^恢复快照", R.string.phone_job_restore), Rule("^改快照的名字", R.string.phone_job_rename), Rule("^删快照", R.string.phone_job_snap_del),
  Rule("^导出备份", R.string.phone_job_export), Rule("^导入备份", R.string.phone_job_import), Rule("^装 APK", R.string.phone_job_install), Rule("^发文件", R.string.phone_job_send), Rule("^取回文件", R.string.phone_job_fetch),
  Rule("^清除锁屏密码", R.string.phone_job_keys), Rule("^恢复出厂", R.string.phone_job_reset), Rule("^换系统", R.string.phone_job_system), Rule("^导入系统", R.string.phone_said_importing), Rule("^导入 init_boot", R.string.phone_job_boot_import),
  Rule("^导出 init_boot", R.string.phone_job_boot_export), Rule("^修补 init_boot", R.string.phone_job_boot_patch), Rule("^还原 init_boot", R.string.phone_job_boot_undo),
  Rule("^创建「(.*)」$", R.string.phone_job_create, 1), Rule("^复制「(.*)」$", R.string.phone_job_clone, 1), Rule("自检$", R.string.phone_job_check), Rule("测试|测速|探针|能力|检查|对比|三分钟", R.string.phone_job_test),
  Rule("^正在开机|^正在启动", R.string.phone_said_starting),
)

/** engine.job（「拍快照」，日志里也用它）→「正在创建快照」 */
internal fun jobText(job: String): String = if (!HAN.containsMatchIn(job)) job else JOBS.say(job) ?: if (Words.zh()) Words.get(R.string.phone_said_job, job) else Words.get(R.string.phone_job_other)

private val WHY = listOf(
  Rule("^这台的密钥打不开", R.string.phone_why_keys), Rule("^手机的密钥库没有回应", R.string.phone_why_keys_wait), Rule("^这个系统读不了这台的密钥", R.string.phone_why_keys_system), Rule("^虚拟机没收到密钥|^安全密钥没有装好", R.string.phone_why_keys_off),
  Rule("次数用完了", R.string.phone_why_tries), Rule("处没试", R.string.phone_why_left), Rule("能自己改的都试过了", R.string.phone_why_all), Rule("没收到系统日志", R.string.phone_why_no_log),
  Rule("没有看到 App 能自己改的", R.string.phone_why_none), Rule("被手机系统关掉", R.string.phone_why_killed), Rule("反复退出", R.string.phone_why_loop), Rule("反复崩溃", R.string.phone_why_crash),
  Rule("init 自己停了", R.string.phone_why_init), Rule("数据分区读写有问题", R.string.phone_why_data), Rule("系统要求进恢复模式", R.string.phone_why_wipe), Rule("内核停了", R.string.phone_why_kernel),
  Rule("系统自检没通过", R.string.phone_why_check), Rule("没启动成功", R.string.phone_why_service), Rule("没能运行起来", R.string.phone_why_no_start), Rule("要求重启或关机", R.string.phone_why_asked),
  Rule("开了很久没到桌面", R.string.phone_why_slow), Rule("崩溃过", R.string.phone_why_crashed),
)

/** 开机失败的原因缩成几个字；认不出来的不猜 */
internal fun failSay(reason: String?): String = reason?.let { WHY.say(it) } ?: Words.get(R.string.phone_why_unknown)

private val WAYS = mapOf(
  BootDoctor.Remedy.ADRENO to R.string.phone_way_turnip, BootDoctor.Remedy.GPU to R.string.phone_way_gpu, BootDoctor.Remedy.DIRECT to R.string.phone_way_direct, BootDoctor.Remedy.ACCEL to R.string.phone_way_accel, BootDoctor.Remedy.BATTERY to R.string.phone_way_battery,
  BootDoctor.Remedy.JIT to R.string.phone_way_jit, BootDoctor.Remedy.MODEM to R.string.phone_way_modem, BootDoctor.Remedy.PARTS to R.string.phone_way_parts, BootDoctor.Remedy.AGAIN to R.string.phone_way_again, BootDoctor.Remedy.SAFE to R.string.phone_way_safe,
  BootDoctor.Remedy.RAMDISK to R.string.phone_way_root, BootDoctor.Remedy.ARGS to R.string.phone_way_args, BootDoctor.Remedy.BACK to R.string.phone_way_back,
)

/** engine.recoveryWay（「不带 KernelSU、安全模式」）→ 界面的字 */
internal fun wayText(way: String): String = way.split('、').map { w -> if (w == KernelTrust.TITLE) Words.get(R.string.phone_way_kernel) else WAYS.entries.firstOrNull { it.key.title == w }?.let { Words.get(it.value) } ?: w }.joinToString(if (Words.zh()) "、" else ", ")

private val TRANSFER = listOf(
  Rule("^正在拷贝", R.string.phone_tr_copy), Rule("^正在从虚拟机读", R.string.phone_tr_read), Rule("^正在写进虚拟机", R.string.phone_tr_write), Rule("^正在存到手机", R.string.phone_tr_save),
  Rule("^正在看包里有什么", R.string.phone_tr_look), Rule("^虚拟机正在安装", R.string.phone_job_install), Rule("^正在放数据包", R.string.phone_tr_obb),
  Rule("^在虚拟机的 Download 里，名字是「(.*)」$", R.string.phone_tr_in_dl_as, 1), Rule("^在虚拟机的 Download 里", R.string.phone_tr_in_dl), Rule("^在手机的 Download/(.*) 里$", R.string.phone_tr_on_phone, 1),
  Rule("^存在你选的位置", R.string.phone_tr_picked), Rule("^装好了，数据包", R.string.phone_tr_installed_obb), Rule("^装好了", R.string.phone_tr_installed), Rule("^App 装好了，但数据包", R.string.phone_tr_obb_bad),
  Rule("^打不开虚拟机的 Download", R.string.phone_tr_open), Rule("^虚拟机里已经没有它了", R.string.phone_tr_gone), Rule("^虚拟机空间不够", R.string.phone_tr_vm_full), Rule("^手机空间不够", R.string.phone_tr_full),
  Rule("^手机内存不够", R.string.phone_tr_ram), Rule("大小对不上", R.string.phone_tr_size), Rule("^虚拟机里没有权限", R.string.phone_tr_denied), Rule("^虚拟机读写出错", R.string.phone_tr_io),
  Rule("^虚拟机里没[写读]成（代码 (.*)）$", R.string.phone_tr_rc, 1), Rule("^读不到手机上的这个文件|^读到一半出错", R.string.phone_tr_unread), Rule("^选的位置写不了|Download 存不了", R.string.phone_tr_no_save),
  Rule("^不是 APK|没有 APK|\\.aab", R.string.phone_ap_kind), Rule("^文件坏了|没下载完整|签名坏", R.string.phone_ap_broken), Rule("拆分包|主 APK", R.string.phone_ap_split), Rule("要更新的安卓", R.string.phone_ap_sdk),
  Rule("没有虚拟机能用的架构|虚拟机只能装", R.string.phone_ap_abi), Rule("签名不一样的同一个|签名对不上", R.string.phone_ap_sign), Rule("装的版本更新", R.string.phone_ap_down), Rule("冲突|被另一个 App 占了", R.string.phone_ap_clash),
  Rule("^缺它要用的系统组件", R.string.phone_ap_lib), Rule("太老了", R.string.phone_ap_old), Rule("拦下|不让安装|不让这样装", R.string.phone_ap_block), Rule("^没有签名", R.string.phone_ap_cert),
)

/** 传输的步骤、记录里的结果和原因。下半句里的细节（英文看不懂的）不带 */
internal fun transferText(t: String): String =
  if (t.isEmpty() || !HAN.containsMatchIn(t)) t else TRANSFER.say(t) ?: CANNOT.say(t) ?: engineText(t, R.string.phone_ap_fail)

private val CLIP = listOf(
  Rule("^手机 → 虚拟机，(\\d+) 字", R.string.phone_clip_to_vm, 1), Rule("^虚拟机 → 手机，(\\d+) 字", R.string.phone_clip_to_phone, 1), Rule("太长", R.string.phone_clip_long),
  Rule("^没传到|读不了", R.string.phone_clip_fail),
)

/** 剪贴板最近一次同步（GuestClip.note） */
internal fun clipText(t: String): String = if (!HAN.containsMatchIn(t)) t else CLIP.say(t) ?: engineText(t, R.string.phone_clip_fail)

private val RECORD = listOf(
  Rule("录像已存到相册", R.string.phone_record_done), Rule("没录到画面", R.string.phone_record_empty), Rule("录像没存成", R.string.phone_record_bad), Rule("^录不了", R.string.phone_record_no), Rule("^开始录屏", R.string.phone_record_on),
)

/** 录屏开始、存好、没录成（VmRecorder 的提示） */
internal fun recordSay(t: String): String = if (!HAN.containsMatchIn(t)) t else RECORD.say(t) ?: engineText(t, R.string.phone_record_bad)
