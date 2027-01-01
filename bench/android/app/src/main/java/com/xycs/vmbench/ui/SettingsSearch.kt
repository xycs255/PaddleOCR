package com.xycs.vmbench

import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp

// 设置里的搜索：一张表，写着每一项叫什么、别人会怎么叫它、在哪。点了跳过去，那一行闪一下。
// 开发者选项和更多设置里的开关由 DevTable.kt 那张表生成，这里只写别的页面的。
// 名字是资源的编号，中文、英文两种写法都拿来比（Words.both）；words 是别的叫法，也是两种语言的，不显示。

/** 这台的设置（VmSettingsScreen.kt，Wi-Fi 那几行在 WifiRows.kt）里各行的地方，和那边写的 `Modifier.flash` 一样；那一页改了排法，改这里 */
internal object VmAt {
  const val HZ = "screen/hz"
  const val SIZE = "screen/res"
  const val DPI = "screen/dpi"
  const val VIB = "screen/vib"
  const val SECURE = "screen/secure"
  const val MEM = "perf/mem"
  const val CPU = "perf/cpu"
  const val GPU = "perf/gpu"
  const val APPS = "perf/apps"
  const val NAME = "sys/name"
  const val SYSTEM = "sys/system"
  const val SELINUX = "sys/selinux"
  const val GUIDE = "sys/guide"
  const val NET = "net/net"
  const val LINK = "net/link"
  const val SSID = "net/ssid"
  const val METER = "net/meter"
  const val AUTO_BOOT = "net/boot"
  const val ENTER = "net/enter"
  const val ADB = "net"
  const val DATA = "data"
}

/** 设置页里运行模式那一块 */
internal const val RUN_AT = "run/mode"

/** 搜得到的一项。name 是名字的资源；at 是跳过去闪哪里，空的就只打开那一页；where 写在下面，告诉人在哪 */
internal class Hit(val name: Int, val words: String, val where: String, val route: Route, val at: String = "") {
  val title: String get() = Words.get(name)
}

private fun path(vararg s: String) = s.joinToString(" › ")

/** 现在搜得到的全部。c = 说虚拟机的设置时指哪台（开着的，没有就是上次开的那台）；一台都没有就没有那些项。maker = 导入的厂商系统 */
internal fun settingsIndex(c: VmConfig?, maker: Boolean = c != null && store.isMaker(c)): List<Hit> {
  val l = ArrayList<Hit>()
  if (c != null) {
    val set = path(c.name, Words.get(R.string.setting_at_vm))
    val files = path(c.name, Words.get(R.string.setting_at_files))
    val ask = path(c.name, Words.get(R.string.setting_at_privacy))
    fun vm(title: Int, words: String, at: String) = l.add(Hit(title, words, set, Route.VmSettings(c.id), at))
    fun page(title: Int, words: String, r: Route) = l.add(Hit(title, words, c.name, r))
    fun privacy(title: Int, words: String, at: String) = l.add(Hit(title, "隐私 权限 privacy permission $words", ask, Route.Privacy(c.id), at))
    vm(R.string.setting_at_hz, "屏幕 120hz 90hz 60hz 高刷 帧率 流畅 fps smooth screen", VmAt.HZ)
    vm(R.string.setting_at_res, "画面大小 清晰度 屏幕 模糊 1080p 720p 2k 原生 黑边 screen size blurry", VmAt.SIZE)
    vm(R.string.setting_at_dpi, "dpi 字体 图标 密度 太小 太大 density font scale", VmAt.DPI)
    vm(R.string.setting_at_vib, "振动 触感 马达 haptic vibrate", VmAt.VIB)
    vm(R.string.setting_at_secure, "截图 录屏 投屏 隐私 防截屏和录屏 screenshot record cast secure", VmAt.SECURE)
    vm(R.string.setting_at_mem, "运存 ram gb", VmAt.MEM)
    vm(R.string.setting_at_cpu, "cpu 核心 核数 cores", VmAt.CPU)
    vm(R.string.setting_at_gpu, "gpu 直通 图形 兼容图形 turnip 引擎与性能 passthrough", VmAt.GPU)
    vm(R.string.setting_at_apps, "优化应用 应用编译 启动慢 打开慢 卡 dex2oat dexopt 充电时自动优化 没编成 compile slow", VmAt.APPS)
    page(R.string.setting_at_root, "kernelsu 面具 magisk 模块 su 超级用户 module superuser", Route.Ksu(c.id))
    vm(R.string.setting_at_net, "上网 网络 wifi 断网 internet offline", VmAt.NET)
    if (c.after().net) {
      vm(R.string.setting_at_link, "wifi wi-fi 以太网 网卡 模拟 ethernet", VmAt.LINK)
      vm(R.string.setting_at_ssid, "wifi ssid 热点 密码 改名 password hotspot", VmAt.SSID)
      vm(R.string.setting_at_meter, "wifi wi-fi 移动数据 省流量 计费 data saver", VmAt.METER)
    }
    vm(R.string.setting_at_boot, "自启动 开机 auto start", VmAt.AUTO_BOOT)
    vm(R.string.setting_at_enter, "自动进入 开好后进入画面 auto open", VmAt.ENTER)
    vm(R.string.setting_at_guide, "开机向导 引导 卡住 进不了桌面 setup wizard 一直崩", VmAt.GUIDE)
    vm(R.string.setting_at_selinux, "宽容 严格 permissive enforcing", VmAt.SELINUX)
    vm(R.string.setting_at_adb, "调试 无线调试 usb debug computer", VmAt.ADB)
    vm(R.string.setting_at_name, "名字 改名 重命名 rename", VmAt.NAME)
    vm(R.string.setting_at_system, "换系统 重装 gsi rom change", VmAt.SYSTEM)
    page(R.string.setting_at_info, "手机信息 机型 型号 序列号 imei 指纹 网卡 mac android id model serial fingerprint", Route.DeviceInfo(c.id))
    vm(R.string.setting_at_backup, "迁移 换手机 migrate", VmAt.DATA)
    vm(R.string.setting_at_clone, "克隆 双开 clone copy", VmAt.DATA)
    vm(R.string.setting_at_reset, "清空 重置 wipe erase", VmAt.DATA)
    vm(R.string.setting_at_delete, "删掉 remove", VmAt.DATA)
    if (maker) page(R.string.setting_at_adapt, "自己试 停用名单 停用组件 建议 厂商系统 一加 oppo realme vendor", Route.Adapt(c.id))
    page(R.string.setting_at_snap, "还原 恢复 存档 restore", Route.Snapshots(c.id))
    page(R.string.setting_at_files, "传文件 发文件 取回 安装应用 apk send install transfer", Route.Transfer(c.id))
    page(R.string.setting_log, "出错 诊断摘要 终端 发给开发者 error logcat terminal console", Route.Log(c.id))
    page(R.string.setting_trouble, "出问题 反馈 分享日志 feedback share problem", Route.Trouble(c.id))
    page(R.string.setting_check, "功能 坏了 检查 wifi wi-fi 网络 声音 test", Route.SelfCheck(c.id))
    privacy(R.string.setting_at_location, "定位 gps 地图 map", "ask/location")
    privacy(R.string.setting_at_camera, "摄像头 镜头 拍照 photo", "ask/camera")
    privacy(R.string.setting_at_sensors, "陀螺仪 加速度 自动旋转 计步 gyroscope motion rotate", "ask/sensors")
    l += Hit(R.string.setting_at_clip, "复制 粘贴 共享 copy paste", files, Route.Transfer(c.id), "clip")
  }
  val systems = Words.get(R.string.setting_at_systems)
  l += Hit(R.string.setting_at_import, "刷机包 gsi rom 厂商 system.img payload ota 卡刷 线刷 vendor", systems, Route.Import)
  l += Hit(R.string.setting_at_download, "gsi 安卓 android 15 16 17 官方 镜像 image", systems, Route.DownloadSystem)
  l += Hit(R.string.setting_at_from_backup, "恢复 迁移 换手机 vmbak restore", systems, Route.ImportBackup)
  val set = Words.get(R.string.setting_title)
  fun top(title: Int, words: String, at: String) = l.add(Hit(title, words, set, Route.AppSettings, at))
  top(R.string.setting_mode, "运行方式 快速模式 安全模式 同址 引擎 性能 fast safe engine performance", RUN_AT)
  l += Hit(R.string.base_lang, "英文 english language 中文 简体 chinese", set, Route.Language)
  top(R.string.setting_at_look, "浅色 夜间 颜色 外观 dark light night mode theme color appearance", "look/look")
  top(R.string.setting_awake, "息屏 熄屏 sleep", "on/keepOn")
  top(R.string.setting_keep, "留在后台 被杀 被关掉 常驻 保活 background killed", "on/fgService")
  top(R.string.setting_limit, "后台 被杀 被关掉 phantom background killed", "on/limit")
  top(R.string.setting_notify, "提醒 notification", "on/notifyBoot")
  val more = path(set, Words.get(R.string.setting_more))
  fun more(title: Int, words: String, key: String) = l.add(Hit(title, words, more, Route.MoreSettings, "list/$key"))
  more(R.string.setting_sound, "静音 没声音 音量 mute volume audio", "sound")
  more(R.string.setting_vol, "音量 volume", "volKeys")
  more(R.string.setting_locale, "时间 中文 英文 跟随手机 clock", GuestDefaults.PREF_LOCALE)
  more(R.string.setting_battery, "电池 跟随手机 level", GuestDefaults.PREF_BATTERY)
  l += Hit(R.string.setting_storage, "空间 清理 缓存 占用 满了 space clean cache full", set, Route.Storage)
  l += Hit(R.string.setting_about, "版本 更新 version", set, Route.About)
  val about = path(set, Words.get(R.string.setting_about))
  l += Hit(R.string.setting_help, "帮助 教程 怎么用 help how", about, Route.Help)
  l += Hit(R.string.setting_licenses, "许可证 开源 license gpl apache", about, Route.Licenses)
  l += Hit(R.string.setting_parts, "开源 库 miuix kernelsu library", about, Route.ThirdParty)
  val dev = path(set, Words.get(R.string.setting_dev))
  l += Hit(R.string.setting_dev, "开发与测试 实验室 改动过的 已修改 默认值 lab reset default", set, Route.Developer)
  for (p in DevPart.entries) l += Hit(p.label, Words.both(p.about).joinToString(" "), dev, Route.DevGroup(p))
  for (s in DevSub.entries) l += Hit(s.label, "", path(dev, DevPart.Graphics.title), Route.DevMore(s))
  l += Hit(R.string.setting_remote, "远程实验室 助手 github assistant", dev, Route.RemoteLab)
  for (s in DEV) for (e in s.rows) if (e.words.isNotEmpty() && e.shown())
    l += Hit(e.name, e.words, if (s.part == null) more else if (s.sub != null) path(dev, s.part.title, s.sub.title) else path(dev, s.part.title), s.route, s.at(e))
  return l
}

/** 搜：空格分开的每个词都要有，不分大小写，中文、英文的名字都算。名字里就有的排在前面 */
internal fun List<Hit>.find(q: String): List<Hit> {
  val w = q.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
  if (w.isEmpty()) return emptyList()
  return map { it to Words.both(it.name).joinToString(" ").lowercase() }.filter { (h, t) -> w.all { it in t || it in h.words.lowercase() } }.sortedBy { (_, t) -> if (w.all { it in t }) 0 else 1 }.map { it.first }
}

/** 搜索框：放大镜 + 字 + 清空（样稿：高 50 的玻璃条） */
@Composable
internal fun SearchField(q: String, onChange: (String) -> Unit) {
  val p = LocalPal.current
  val src = remember { MutableInteractionSource() }
  val focused by src.collectIsFocusedAsState()
  val focus = LocalFocusManager.current
  val say = stringResource(R.string.setting_search)
  BasicTextField(
    q, onChange, Modifier.fillMaxWidth().semantics { contentDescription = say },
    textStyle = Ty.Row.style(p.ink), singleLine = true, cursorBrush = SolidColor(p.accent), interactionSource = src,
    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
    decorationBox = { inner ->
      Row(
        Modifier.fillMaxWidth().heightIn(min = 50.dp).glass(25.dp).border(2.dp, if (focused) p.accent else Color.Transparent, RoundedCornerShape(25.dp)).padding(start = 16.dp, end = 3.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        AppIcon(Ic.Search, null, p.grey, 20.dp)
        Box(Modifier.weight(1f)) {
          if (q.isEmpty()) Txt(say, Ty.Row, p.grey, maxLines = 1)
          inner()
        }
        if (q.isNotEmpty()) RoundButton(Ic.Close, stringResource(R.string.setting_search_clear), { onChange("") }, flat = true)
      }
    },
  )
}

/** 找到的几项 */
@Composable
internal fun SearchResults(q: String, onOpen: (Hit) -> Unit) {
  val vms = rememberOff<List<VmConfig>>(emptyList(), AppState.tick) { store.list() }
  val c = engine.active() ?: vms.maxByOrNull { it.lastRun }
  val maker = rememberOff(false, c?.id, c?.system) { c != null && store.isMaker(c) }
  val hits = remember(q, c, c?.name, maker, AppState.tick, LocalConfiguration.current) { settingsIndex(c, maker).find(q) }
  if (hits.isEmpty()) return EmptyState(Ic.Search, stringResource(R.string.setting_search_none), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
  Column(verticalArrangement = Arrangement.spacedBy(Dim.Gap)) {
    GroupLabel(pluralStringResource(R.plurals.setting_search_found, hits.size, hits.size), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    GlassGroup { for (h in hits) GlassRow(h.title, sub = h.where, onClick = { onOpen(h) }) }
  }
}
