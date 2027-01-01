package com.xycs.vmbench

import androidx.compose.runtime.key

// 引擎说的话 → 界面上的字。引擎里的中文有的拿来判断、有的已经存进了文件（传输记录、失败原因），不能直接换语言；
// 要给人看时在这里对到资源上。对不上的：中文照原样，英文给一句通用的。引擎已经换成资源的（没有汉字）原样放行。

private val HAN = Regex("[\\u4e00-\\u9fa5]")

private class Say(re: String, val id: Int, val arg: Int = 0) {
  val re = Regex(re)
}

private fun List<Say>.say(t: String): String? = firstNotNullOfOrNull { s -> s.re.find(t)?.let { m -> if (s.arg == 0) Words.get(s.id) else Words.get(s.id, m.groupValues[s.arg]) } }

/** 为什么现在不能做（cannotStart、guestBusy、cannotModify……）；前面的先对 */
private val CANNOT = listOf(
  Say("^等安卓启动完成|^先开机", R.string.phone_said_wait_boot), Say("正在关机", R.string.phone_said_closing), Say("虚拟机正在重启", R.string.phone_said_rebooting),
  Say("^KernelSU 操作还没完", R.string.phone_said_root_busy), Say("^正在(测|抓|和真机对比)", R.string.phone_said_testing), Say("^已经在运行", R.string.phone_said_running),
  Say("^「(.*)」还开着", R.string.phone_said_other_on, 1), Say("^正在启动：刚才停了", R.string.phone_said_again), Say("^正在启动", R.string.phone_said_starting),
  Say("^还没下载系统", R.string.phone_said_no_system), Say("导入系统已经删了", R.string.phone_said_system_gone), Say("正在导入", R.string.phone_said_importing),
  Say("恢复快照没做完", R.string.phone_said_restore), Say("停用子进程限制", R.string.phone_said_limit), Say("GPU 探路在跑", R.string.phone_said_probe), Say("GPU 探路卡住", R.string.phone_said_probe_stuck),
  Say("没有安卓版内核", R.string.phone_said_no_kernel), Say("^先关机", R.string.phone_said_off_first), Say("^正在准备开机", R.string.phone_said_preparing), Say("虚拟机停了", R.string.phone_said_stopped), Say("^手机空间不够|^手机剩余空间不到", R.string.phone_tr_full), Say("画中画", R.string.phone_pip_none),
)

internal fun said(t: String, other: Int = R.string.phone_said_other): String {
  if (!HAN.containsMatchIn(t)) return t
  CANNOT.say(t)?.let { return it }
  Regex("还要约 ([\\d.]+ GB)").find(t)?.let { return Words.get(R.string.phone_said_space, it.groupValues[1]) }
  Regex("^(.*)，等它做完$").find(t)?.let { return Words.get(R.string.phone_said_job, jobText(it.groupValues[1])) }
  return if (Words.zh()) t else Words.get(other)
}

private val JOBS = listOf(
  Say("^拍快照", R.string.phone_job_snap), Say("^恢复快照", R.string.phone_job_restore), Say("^改快照的名字", R.string.phone_job_rename), Say("^删快照", R.string.phone_job_snap_del),
  Say("^导出备份", R.string.phone_job_export), Say("^导入备份", R.string.phone_job_import), Say("^装 APK", R.string.phone_job_install), Say("^发文件", R.string.phone_job_send), Say("^取回文件", R.string.phone_job_fetch),
  Say("^恢复出厂", R.string.phone_job_reset), Say("^换系统", R.string.phone_job_system), Say("^导入系统", R.string.phone_said_importing), Say("^导入 init_boot", R.string.phone_job_boot_import),
  Say("^导出 init_boot", R.string.phone_job_boot_export), Say("^修补 init_boot", R.string.phone_job_boot_patch), Say("^还原 init_boot", R.string.phone_job_boot_undo),
  Say("^创建「(.*)」$", R.string.phone_job_create, 1), Say("^复制「(.*)」$", R.string.phone_job_clone, 1), Say("自检$", R.string.phone_job_check), Say("测试|测速|探针|能力|检查|对比|三分钟", R.string.phone_job_test),
  Say("^正在开机|^正在启动", R.string.phone_said_starting),
)

/** engine.job（「拍快照」，日志里也用它）→「正在创建快照」 */
internal fun jobText(job: String): String = if (!HAN.containsMatchIn(job)) job else JOBS.say(job) ?: if (Words.zh()) Words.get(R.string.phone_said_job, job) else Words.get(R.string.phone_job_other)

private val WHY = listOf(
  Say("次数用完了", R.string.phone_why_tries), Say("处没试", R.string.phone_why_left), Say("能自己改的都试过了", R.string.phone_why_all), Say("没收到系统日志", R.string.phone_why_no_log),
  Say("没有看到 App 能自己改的", R.string.phone_why_none), Say("被手机系统关掉", R.string.phone_why_killed), Say("反复退出", R.string.phone_why_loop), Say("反复崩溃", R.string.phone_why_crash),
  Say("init 自己停了", R.string.phone_why_init), Say("数据分区读写有问题", R.string.phone_why_data), Say("系统要求进恢复模式", R.string.phone_why_wipe), Say("内核停了", R.string.phone_why_kernel),
  Say("系统自检没通过", R.string.phone_why_check), Say("没启动成功", R.string.phone_why_service), Say("没能运行起来", R.string.phone_why_no_start), Say("要求重启或关机", R.string.phone_why_asked),
  Say("开了很久没到桌面", R.string.phone_why_slow), Say("崩溃过", R.string.phone_why_crashed),
)

/** 开机失败的原因缩成几个字；认不出来的不猜 */
internal fun failSay(reason: String?): String = reason?.let { WHY.say(it) } ?: Words.get(R.string.phone_why_unknown)

private val WAYS = mapOf(
  BootDoctor.Remedy.GPU to R.string.phone_way_gpu, BootDoctor.Remedy.DIRECT to R.string.phone_way_direct, BootDoctor.Remedy.ACCEL to R.string.phone_way_accel, BootDoctor.Remedy.BATTERY to R.string.phone_way_battery,
  BootDoctor.Remedy.JIT to R.string.phone_way_jit, BootDoctor.Remedy.MODEM to R.string.phone_way_modem, BootDoctor.Remedy.AGAIN to R.string.phone_way_again, BootDoctor.Remedy.SAFE to R.string.phone_way_safe,
  BootDoctor.Remedy.RAMDISK to R.string.phone_way_root, BootDoctor.Remedy.ARGS to R.string.phone_way_args, BootDoctor.Remedy.BACK to R.string.phone_way_back,
)

/** engine.recoveryWay（「不带 KernelSU、安全模式」）→ 界面的字 */
internal fun wayText(way: String): String = way.split('、').map { w -> WAYS.entries.firstOrNull { it.key.title == w }?.let { Words.get(it.value) } ?: w }.joinToString(if (Words.zh()) "、" else ", ")

private val TRANSFER = listOf(
  Say("^正在拷贝", R.string.phone_tr_copy), Say("^正在从虚拟机读", R.string.phone_tr_read), Say("^正在写进虚拟机", R.string.phone_tr_write), Say("^正在存到手机", R.string.phone_tr_save),
  Say("^正在看包里有什么", R.string.phone_tr_look), Say("^虚拟机正在安装", R.string.phone_job_install), Say("^正在放数据包", R.string.phone_tr_obb),
  Say("^在虚拟机的 Download 里，名字是「(.*)」$", R.string.phone_tr_in_dl_as, 1), Say("^在虚拟机的 Download 里", R.string.phone_tr_in_dl), Say("^在手机的 Download/(.*) 里$", R.string.phone_tr_on_phone, 1),
  Say("^存在你选的位置", R.string.phone_tr_picked), Say("^装好了，数据包", R.string.phone_tr_installed_obb), Say("^装好了", R.string.phone_tr_installed), Say("^App 装好了，但数据包", R.string.phone_tr_obb_bad),
  Say("^打不开虚拟机的 Download", R.string.phone_tr_open), Say("^虚拟机里已经没有它了", R.string.phone_tr_gone), Say("^虚拟机空间不够", R.string.phone_tr_vm_full), Say("^手机空间不够", R.string.phone_tr_full),
  Say("^手机内存不够", R.string.phone_tr_ram), Say("大小对不上", R.string.phone_tr_size), Say("^虚拟机里没有权限", R.string.phone_tr_denied), Say("^虚拟机读写出错", R.string.phone_tr_io),
  Say("^虚拟机里没[写读]成（代码 (.*)）$", R.string.phone_tr_rc, 1), Say("^读不到手机上的这个文件|^读到一半出错", R.string.phone_tr_unread), Say("^选的位置写不了|Download 存不了", R.string.phone_tr_no_save),
  Say("^不是 APK|没有 APK|\\.aab", R.string.phone_ap_kind), Say("^文件坏了|没下载完整|签名坏", R.string.phone_ap_broken), Say("拆分包|主 APK", R.string.phone_ap_split), Say("要更新的安卓", R.string.phone_ap_sdk),
  Say("没有虚拟机能用的架构|虚拟机只能装", R.string.phone_ap_abi), Say("签名不一样的同一个|签名对不上", R.string.phone_ap_sign), Say("装的版本更新", R.string.phone_ap_down), Say("冲突|被另一个 App 占了", R.string.phone_ap_clash),
  Say("^缺它要用的系统组件", R.string.phone_ap_lib), Say("太老了", R.string.phone_ap_old), Say("拦下|不让安装|不让这样装", R.string.phone_ap_block), Say("^没有签名", R.string.phone_ap_cert),
)

/** 传输的步骤、记录里的结果和原因。下半句里的细节（英文看不懂的）不带 */
internal fun transferText(t: String): String =
  if (t.isEmpty() || !HAN.containsMatchIn(t)) t else TRANSFER.say(t) ?: CANNOT.say(t) ?: if (Words.zh()) t else Words.get(R.string.phone_ap_fail)

private val CLIP = listOf(
  Say("^手机 → 虚拟机，(\\d+) 字", R.string.phone_clip_to_vm, 1), Say("^虚拟机 → 手机，(\\d+) 字", R.string.phone_clip_to_phone, 1), Say("太长", R.string.phone_clip_long),
  Say("^没传到|读不了", R.string.phone_clip_fail),
)

/** 剪贴板最近一次同步（GuestClip.note） */
internal fun clipText(t: String): String = if (!HAN.containsMatchIn(t)) t else CLIP.say(t) ?: if (Words.zh()) t else Words.get(R.string.phone_clip_fail)

private val RECORD = listOf(
  Say("录像已存到相册", R.string.phone_record_done), Say("没录到画面", R.string.phone_record_empty), Say("录像没存成", R.string.phone_record_bad), Say("^录不了", R.string.phone_record_no), Say("^开始录屏", R.string.phone_record_on),
)

/** 录屏开始、存好、没录成（VmRecorder 的提示） */
internal fun recordSay(t: String): String = if (!HAN.containsMatchIn(t)) t else RECORD.say(t) ?: if (Words.zh()) t else Words.get(R.string.phone_record_bad)
