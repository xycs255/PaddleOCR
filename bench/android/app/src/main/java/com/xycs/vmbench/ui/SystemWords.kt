package com.xycs.vmbench

// 系统、导入、虚拟机设置这几页：把引擎、清单里的中文名字和原因换成界面的字（中英文）。引擎里的字不动，它们还拿来判断、进日志和报告。

/** 系统的名字给人看的样子：「Android 17 QPR2 GSI 带谷歌套件」→「Android 17 QPR2（含谷歌套件）」。自己导入的（文件名）原样 */
internal fun sysName(title: String): String {
  if (title == "Android 14 原版") return Words.get(R.string.system_stock)
  if (title == "导入的系统（已删除）") return Words.get(R.string.system_gone)
  if (title.startsWith("导入的系统 ")) return Words.get(R.string.system_imported)
  if (title == "厂商系统") return Words.get(R.string.system_maker)
  val apps = title.endsWith(APPS)
  var s = title.removeSuffix(APPS)
  s = when {
    s.endsWith(" 首个正式版 GSI") -> Words.get(R.string.system_first, s.removeSuffix(" 首个正式版 GSI"))
    s.endsWith(" 模拟器镜像") -> s.removeSuffix(" 模拟器镜像")
    "QPR" in s -> s.removeSuffix(" GSI")
    else -> s
  }
  return if (apps) Words.get(R.string.system_with_apps, s) else s
}

private const val APPS = " 带谷歌套件"

/** 一条：引擎的原话长什么样 → 哪一段字。括号里的那段（系统名、大小……）照原样放进占位符 */
private class Said(pattern: String, val id: Int, val name: Boolean = false) {
  val re = Regex(pattern)
}

private val SAID = listOf(
  // 空间
  Said("手机空间不够：要 (.+)，另外留 (.+)，现在只剩 (.+)", R.string.system_no_space),
  Said("手机剩余空间 (.+)，下载和拆包还要约 (.+)", R.string.system_no_space_free),
  Said("手机剩余空间不到 4 GB.*", R.string.system_no_space_4),
  Said("手机空间不够", R.string.system_no_space_short),
  // 网络
  Said("已暂停", R.string.system_paused),
  Said("(.+)，(\\d+) 秒后自动重试（第 \\d+ 次）", R.string.system_retry_in),
  Said("正在重新连接.*", R.string.system_reconnect),
  Said("连不上下载服务器.*", R.string.system_net_host),
  Said("网络太慢或断了|网络断了|文件没有读全.*", R.string.system_net_cut),
  Said("和下载服务器的加密连接.*", R.string.system_net_tls),
  Said("下载的文件和清单里的对不上.*|.*校验不一致.*|.*校验.*不对.*", R.string.system_bad_sum),
  // 正在做别的
  Said("正在取消上一个.*", R.string.system_busy_cancel),
  Said("正在下载「(.+)」.*", R.string.system_busy_down, true),
  Said("正在下载 Android 14 原版.*|正在下载系统.*", R.string.system_busy_down_stock),
  Said("正在导入.*|导入系统", R.string.system_busy_import),
  Said("已经下好，等「.*", R.string.system_wait_import),
  Said("正在测试.*", R.string.system_busy_test),
  Said("正在查，等它做完", R.string.system_busy_check),
  Said(".*GPU 探路.*", R.string.system_busy_gpu),
  Said("导入要占满手机几分钟.*|这个包要先整个解开.*", R.string.system_off_first),
  Said("虚拟机开着，手机内存只剩 (\\d+) MB 能用.*", R.string.system_low_mem),
  Said("(.+)，等它做完.*", R.string.system_busy_job),
  // 文件
  Said("手机不让读这个文件了.*|系统不让读写这个文件|打不开这个文件.*|读不到这个文件.*|请重新选.*", R.string.system_f_open),
  Said("有文件打不开，请先都下载到手机里", R.string.system_f_cloud),
  Said("文件夹里的文件太多.*", R.string.system_f_many),
  Said("是 rar 压缩包.*", R.string.system_f_rar),
  Said("压缩包有密码.*", R.string.system_f_pass),
  Said("是加密的售后包.*", R.string.system_f_sealed),
  Said("是三星线刷包的一部分.*", R.string.system_f_ap),
  Said("是分卷压缩包的一份.*", R.string.system_f_volume),
  Said("包里的数据不对（.*缺第 (\\d+) 份）.*", R.string.system_f_chunk),
  Said(".*(网盘|不能随机读).*", R.string.system_f_cloud),
  Said("这个文件是空的.*", R.string.system_f_empty),
  Said(".*(提前结束了|坏了或者不完整|没下完整|不完整).*|包里的数据不对.*|.*读出错.*|读写出错.*", R.string.system_f_cut),
  Said(".*(加密的|有密码).*", R.string.system_f_locked),
  Said("认不出「.*|.*套在别的压缩包里的 7z.*|压缩(包)?套.*太多层.*|镜像拆成的几份不是按顺序放的.*|.*用的压缩方法不认识.*|里面有好几个刷机包.*", R.string.system_f_format),
  Said("这是 super.*", R.string.system_f_super),
  Said(".*没有 system\\.img.*|.*里没有 system 分区.*|这里面没有找到手机系统.*|解出来的镜像不是.*", R.string.system_f_none),
  Said(".*(只带|增量|差分|更新包).*", R.string.system_f_part),
  Said("稀疏镜像.*", R.string.system_f_cut),
  Said("手机给 App 的内存不够|解压要的内存太多.*", R.string.system_f_mem),
  Said("用的时间太长.*", R.string.system_f_slow),
  Said("已取消", R.string.system_cancelled),
  // 厂商包不能导入的原因
  Said("有补不了的东西.*", R.string.system_no_fix),
  Said("有不认识的分区.*|系统这边另有分区.*|分区太多.*", R.string.system_no_part),
  Said("要紧的地方没读出来.*|分区 .+ 读不出来|包里没写分区.*", R.string.system_no_read),
  Said("包里没有 (.+) 分区", R.string.system_no_lack),
  Said("包里缺分区：(.+)", R.string.system_no_lack),
  Said("没有读到挂载表.*|挂载表里有一处.*|product 里没有 etc.*", R.string.system_no_mount),
  Said("有要处理的地方.*", R.string.system_no_todo),
  Said("(?:这个文件和刚才检查的不是同一个|请重新检查|分区 .+ 和刚才检查的对不上).*", R.string.system_no_again),
  // 开机、设置
  Said("还没下载系统", R.string.system_need_stock),
  Said("它用的导入系统已经删了.*", R.string.system_gone),
)

/** 引擎说的一句原因换成界面的字；对不上的交给 [engineText] */
internal fun sayWhy(s: String, other: Int = R.string.system_err): String {
  val t = s.trim().trimEnd('。', '…')
  for (x in SAID) {
    val m = x.re.matchEntire(t) ?: continue
    val a = m.groupValues.drop(1).filter { it.isNotEmpty() }
    return when (x.id) {
      R.string.system_retry_in -> Words.get(x.id, sayWhy(a[0]), a[1])
      R.string.system_busy_job -> Words.get(x.id, jobName(a[0]))
      R.string.system_f_cloud, R.string.system_f_cut, R.string.system_f_locked, R.string.system_f_part -> Words.get(x.id)
      else -> if (a.isEmpty()) Words.get(x.id) else Words.get(x.id, *a.map { if (x.name) sysName(it) else it }.toTypedArray())
    }
  }
  return engineText(t, other)
}

/** 后台活的名字（引擎里叫「导入备份」「复制「主力机」」）；不认识的，中文照原话，英文写「Working」 */
internal fun jobName(job: String): String {
  JOBS[job]?.let { return Words.get(it) }
  QUOTED.matchEntire(job)?.let { m -> QUOTED_JOBS[m.groupValues[1]]?.let { return Words.get(it, m.groupValues[2]) } }
  return if (Words.zh()) job else Words.get(R.string.system_job_other)
}

private val QUOTED = Regex("(\\S+?)「(.+)」")
private val QUOTED_JOBS = mapOf("复制" to R.string.system_job_clone, "创建" to R.string.system_job_create)
private val JOBS = mapOf(
  "导入备份" to R.string.system_job_import, "导出备份" to R.string.system_job_export, "恢复出厂" to R.string.system_job_reset, "换系统" to R.string.system_job_switch,
  "拍快照" to R.string.system_job_snap, "恢复快照" to R.string.system_job_restore, "删快照" to R.string.system_job_snap_del, "改快照的名字" to R.string.system_job_snap_name,
  "修补 init_boot" to R.string.system_job_patch, "还原 init_boot" to R.string.system_job_unpatch, "导入 init_boot" to R.string.system_job_boot_in, "导出 init_boot" to R.string.system_job_boot_out,
  "一键自检" to R.string.system_job_check,
)

/** 检查报告里的一项叫什么；清单里新加的、这里还没有的，用报告里的原话 */
internal fun checkTitle(id: String, title: String): String = CHECKS[id]?.let { Words.get(it) } ?: title

private val CHECKS = mapOf(
  "pkg.android" to R.string.system_c_android, "pkg.parts" to R.string.system_c_parts, "pkg.blank" to R.string.system_c_blank, "pkg.away" to R.string.system_c_away, "pkg.block" to R.string.system_c_block,
  "pkg.abi" to R.string.system_c_abi, "pkg.space" to R.string.system_c_space, "pkg.mem" to R.string.system_c_mem, "pkg.disks" to R.string.system_c_disks, "pkg.mounts" to R.string.system_c_mounts,
  "pkg.unmounted" to R.string.system_c_unmounted, "pkg.sources" to R.string.system_c_sources, "pkg.vendor" to R.string.system_c_vendor,
  "sel.map" to R.string.system_c_sel_map, "sel.refs" to R.string.system_c_sel_refs, "sel.props" to R.string.system_c_sel_props,
  "init.critical" to R.string.system_c_critical, "init.reboot" to R.string.system_c_reboot, "init.wait" to R.string.system_c_wait, "init.services" to R.string.system_c_services, "init.abi32" to R.string.system_c_abi32,
  "bpf" to R.string.system_c_bpf, "data.crypt" to R.string.system_c_crypt,
  "vndk" to R.string.system_c_vndk, "vndk.list" to R.string.system_c_vndk_list, "hwsm" to R.string.system_c_hwsm, "libui" to R.string.system_c_libui, "sf.libs" to R.string.system_c_sf_libs,
  "core.libs" to R.string.system_c_core_libs, "sf.hals" to R.string.system_c_sf_hals,
  "vintf.level" to R.string.system_c_level, "vintf.maker" to R.string.system_c_matrix, "hal.known" to R.string.system_c_hal_known, "hal.refs" to R.string.system_c_hal_refs,
  "gap.self" to R.string.system_c_gap_self, "gap.boot" to R.string.system_c_gap_boot, "gap.none" to R.string.system_c_gap_none,
  "dev.props" to R.string.system_c_props, "prop.path" to R.string.system_c_prop_path, "prop.left" to R.string.system_c_prop_left, "dev.chip" to R.string.system_c_chip, "dev.nodes" to R.string.system_c_nodes,
  "dev.modules" to R.string.system_c_modules, "dev.known" to R.string.system_c_known,
)

/** 下面多写一句的几项；别的只写名字和个数 */
internal fun checkNote(i: com.xycs.vmbench.rom.RomReport.Item): String? = when (i.state) {
  com.xycs.vmbench.rom.RomReport.State.CANNOT -> when (i.id) {
    "pkg.block" -> R.string.system_n_block
    "pkg.abi" -> R.string.system_n_abi
    "sel.map", "sel.refs" -> R.string.system_n_sel
    "libui" -> R.string.system_n_libui
    else -> null
  }
  com.xycs.vmbench.rom.RomReport.State.HAVE -> null
  else -> when (i.id) {
    "init.services" -> R.string.system_n_services
    "init.abi32" -> R.string.system_n_abi32
    "init.wait" -> R.string.system_n_wait
    "pkg.blank" -> R.string.system_n_blank
    "gap.none" -> R.string.system_n_gap_none
    else -> if (i.unread) R.string.system_n_unread else null
  }
}?.let { Words.get(it) }

/** 检查、导入走到哪（引擎说的「看开机脚本」「解 system」） */
internal fun checkStep(s: String): String = when {
  s.isEmpty() || "格式" in s -> R.string.system_s_format
  "分区" in s -> R.string.system_s_parts
  "系统信息" in s -> R.string.system_s_info
  "SELinux" in s -> R.string.system_s_selinux
  "开机脚本" in s -> R.string.system_s_scripts
  "APEX" in s -> R.string.system_s_apex
  "库" in s -> R.string.system_s_libs
  "厂商接口" in s -> R.string.system_s_hals
  else -> R.string.system_s_rules
}.let { Words.get(it) }

/** 「安卓 16（API 36）」→「Android 16」 */
internal fun androidName(s: String): String = if (s.startsWith("安卓")) "Android" + s.removePrefix("安卓").substringBefore('（') else if (Words.zh()) s else ""
