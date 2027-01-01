package com.xycs.vmbench

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp

// 设置里的搜索：一张表，写着每一项叫什么、别人会怎么叫它、在哪。点了跳过去，那一行闪一下。
// 「开发与测试」和「更多」里的开关由 DevTable.kt 那张表生成，这里只写别的页面的。

/** 虚拟机设置和它下面几页（VmSettingsScreen.kt、WifiRows.kt）里各行的地方，和那边写的 `Modifier.flash` 一样；改了排法，改这里和那边的 vmPage */
internal object VmAt {
  const val HZ = "screen/hz"
  const val SIZE = "screen/res"
  const val DPI = "screen/dpi"
  const val VIB = "screen/vib"
  const val SECURE = "screen/secure"
  const val MEM = "perf/mem"
  const val CPU = "perf/cpu"
  const val GPU = "perf/gpu"
  const val APPS = "apps"
  const val NAME = "more/name"
  const val SYSTEM = "sys/system"
  const val SELINUX = "more/selinux"
  const val GUIDE = "more/guide"
  const val NET = "net/net"
  const val LINK = "wifi/link"
  const val SSID = "wifi/ssid"
  const val METER = "wifi/meter"
  const val AUTO_BOOT = "net/boot"
  const val ENTER = "net/enter"
  const val ADB = "adb"
  const val DATA = "data"
}

/** 设置页里「运行方式」那一段 */
internal const val RUN_AT = "run/mode"

/** 搜得到的一项。at 是跳过去闪哪里，空的就只打开那一页；where 写在下面，告诉人它在哪 */
internal class Hit(val title: String, val words: String, val where: String, val route: Route, val at: String = "")

/** 现在搜得到的全部。c = 说「这台」时指哪台（开着的，没有就是上次开的那台）；一台都没有就没有那些项。maker = 它是导入的厂商系统 */
internal fun settingsIndex(c: VmConfig?, maker: Boolean = c != null && store.isMaker(c)): List<Hit> {
  val l = ArrayList<Hit>()
  if (c != null) {
    val set = c.name + " › 设置"
    fun vm(title: String, words: String, at: String) = l.add(Hit(title, words, set, vmPage(c.id, at), at))
    fun page(title: String, words: String, r: Route) = l.add(Hit(title, words, c.name, r))
    fun privacy(title: String, words: String, at: String) = l.add(Hit(title, "隐私 权限 $words", c.name + " › 隐私权限", Route.Privacy(c.id), at))
    vm("屏幕刷新率", "120hz 90hz 60hz 高刷 帧率 流畅 屏幕", VmAt.HZ)
    vm("画面大小和清晰度", "分辨率 屏幕 模糊 1080p 720p 2k 原生 黑边", VmAt.SIZE)
    vm("显示大小", "dpi 字体 图标 密度 太小 太大", VmAt.DPI)
    vm("震动", "振动 触感 马达 haptic vibrate", VmAt.VIB)
    vm("防截屏", "截图 录屏 投屏 隐私 防截屏和录屏", VmAt.SECURE)
    vm("内存", "运存 ram gb", VmAt.MEM)
    vm("处理器", "cpu 核心 核数", VmAt.CPU)
    vm("图形", "gpu 直通 显卡 兼容图形 turnip 引擎与性能", VmAt.GPU)
    vm(OPT_TITLE, "优化应用 应用编译 启动慢 打开慢 卡 dex2oat dexopt 充电时自动优化 没编成", VmAt.APPS)
    page("Root", "kernelsu 面具 magisk 模块 su 超级用户", Route.Ksu(c.id))
    vm("上网", "网络 wifi 联网 断网", VmAt.NET)
    if (c.after().net) {
      vm("联网方式", "wifi wi-fi 以太网 网卡 模拟", VmAt.LINK)
      vm("Wi-Fi 名字和密码", "wifi ssid 热点 改名", VmAt.SSID)
      vm("按流量计费", "wifi wi-fi 移动数据 省流量 计费", VmAt.METER)
    }
    vm("打开 App 时自动开机", "自启动 开机", VmAt.AUTO_BOOT)
    vm("开好后进入画面", "自动进入", VmAt.ENTER)
    vm(SkipGuide.TITLE, "开机向导 引导 卡住 进不了桌面 setup wizard 一直崩", VmAt.GUIDE)
    vm("SELinux", "宽容 严格 permissive enforcing", VmAt.SELINUX)
    vm("用电脑 adb 连", "adb 调试 无线调试 usb", VmAt.ADB)
    vm("名字", "改名 重命名", VmAt.NAME)
    vm("换系统", "系统 重装 gsi rom", VmAt.SYSTEM)
    page("手机信息", "机型 型号 序列号 imei 指纹 网卡 mac android id", Route.DeviceInfo(c.id))
    vm("导出备份", "备份 迁移 换手机", VmAt.DATA)
    vm("复制一台", "克隆 双开", VmAt.DATA)
    vm("恢复出厂", "清空 重置", VmAt.DATA)
    vm("删除这台", "删掉", VmAt.DATA)
    if (maker) page("App 自己改的地方", "自己试 停用名单 停用组件 建议 厂商系统 一加 oppo realme", Route.Adapt(c.id))
    page("快照", "还原 恢复 存档", Route.Snapshots(c.id))
    page("传文件", "发文件 取回 装应用 apk", Route.Transfer(c.id))
    page("日志", "出错 诊断摘要 终端 log 发给开发者", Route.Log(c.id))
    page("自检", "功能 坏了 检查 wifi wi-fi 网络 声音", Route.SelfCheck(c.id))
    privacy("位置", "定位 gps 地图", "ask/location")
    privacy("相机", "摄像头 镜头 拍照", "ask/camera")
    privacy("传感器", "陀螺仪 加速度 自动旋转 计步", "ask/sensors")
    l += Hit("剪贴板", "复制 粘贴 同步 共享", c.name + " › 传文件", Route.Transfer(c.id), "clip")
  }
  l += Hit("导入系统", "刷机包 gsi rom 厂商 system.img payload ota 卡刷 线刷", "系统", Route.Import)
  l += Hit("下载系统", "gsi 安卓 15 16 17 官方 镜像", "系统", Route.DownloadSystem)
  l += Hit("从备份导入", "备份 恢复 迁移 换手机 vmbak", "系统", Route.ImportBackup)
  val top = Route.AppSettings
  l += Hit("运行方式", "快速模式 安全模式 同址 引擎 性能", "设置", top, RUN_AT)
  l += Hit("语言", "英文 english language 中文 简体", "设置", Route.Language)
  l += Hit("深色和主题色", "深色 浅色 夜间 颜色 外观", "设置", top, "look/look")
  l += Hit("屏幕常亮", "息屏 熄屏", "设置", top, "on/keepOn")
  l += Hit("留在后台", "后台 被杀 被关掉 常驻 保活", "设置", top, "on/fgService")
  l += Hit("停用子进程限制", "后台 被杀 被关掉 手机的开发者选项 phantom", "设置", top, "on/limit")
  l += Hit("开机好了通知我", "通知 提醒", "设置", top, "on/notifyBoot")
  val more = Route.MoreSettings
  l += Hit("声音", "静音 没声音 音量", "设置 › 更多", more, "list/sound")
  l += Hit("音量键给虚拟手机", "音量", "设置 › 更多", more, "list/volKeys")
  l += Hit("语言和时区跟随手机", "时间 中文 英文", "设置 › 更多", more, "list/" + GuestDefaults.PREF_LOCALE)
  l += Hit("电量跟随手机", "电池", "设置 › 更多", more, "list/" + GuestDefaults.PREF_BATTERY)
  l += Hit("存储", "空间 清理 缓存 占用 满了", "设置", Route.Storage)
  l += Hit("使用说明", "帮助 教程 怎么用", "设置 › 帮助和关于", Route.Help)
  l += Hit("版本", "关于 更新", "设置 › 帮助和关于", Route.About)
  val dev = "设置 › 开发与测试"
  l += Hit("开发与测试", "开发者选项 实验室 改动过的 默认值", "设置", Route.Developer)
  for (p in DevPart.entries) l += Hit(p.title, p.about, dev, Route.DevGroup(p))
  l += Hit("远程测试", "远程实验室 助手 github", dev, Route.RemoteLab)
  for (s in DEV) for (e in s.rows) if (e.words.isNotEmpty() && e.shown())
    l += Hit(e.title, e.words, if (s.part == null) "设置 › 更多" else dev + " › " + s.part.title, s.route, s.at(e))
  return l
}

/** 搜：空格分开的每个词都要有，不分大小写。名字里就有的排在前面 */
internal fun List<Hit>.find(q: String): List<Hit> {
  val w = q.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
  if (w.isEmpty()) return emptyList()
  return filter { h -> (h.title + " " + h.words).lowercase().let { t -> w.all { it in t } } }.sortedBy { h -> if (w.all { it in h.title.lowercase() }) 0 else 1 }
}

/** 搜索框：放大镜 + 字 + 清空 */
@Composable
internal fun SearchField(q: String, onChange: (String) -> Unit) {
  val p = LocalPal.current
  val src = remember { MutableInteractionSource() }
  val focused by src.collectIsFocusedAsState()
  val focus = LocalFocusManager.current
  val shape = RoundedCornerShape(Dim.RGroup)
  BasicTextField(
    q, onChange, Modifier.padding(horizontal = Dim.Edge).padding(bottom = 10.dp).fillMaxWidth().semantics { contentDescription = "搜索设置" },
    textStyle = Ty.Row.style(p.ink), singleLine = true, cursorBrush = SolidColor(p.violet), interactionSource = src,
    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
    decorationBox = { inner ->
      Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).clip(shape).background(p.surface).border(if (focused) 2.dp else 1.dp, if (focused) p.violet else p.edge, shape).padding(start = 16.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        AppIcon(Ic.Search, null, p.ink, Dim.IconRow)
        Spacer(Modifier.width(12.dp))
        Box(Modifier.weight(1f)) {
          if (q.isEmpty()) Txt("搜设置，比如「120Hz」", Ty.Row, p.grey, maxLines = 1)
          inner()
        }
        if (q.isNotEmpty()) CircleIconButton(Ic.Close, "清空", { onChange("") }, 44.dp, iconSize = 20.dp)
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
  val hits = remember(q, c, c?.name, maker, AppState.tick) { settingsIndex(c, maker).find(q) }
  Column {
    Txt(
      if (hits.isEmpty()) "没找到。换个说法试试，比如「内存」「后台」。" else "找到 ${hits.size} 项", Ty.Small, LocalPal.current.grey,
      Modifier.padding(horizontal = Dim.Edge).padding(top = 2.dp, bottom = 4.dp).semantics { liveRegion = LiveRegionMode.Polite },
    )
    ListGroup { hits.forEachIndexed { i, h -> ListRow(h.title, h.where, chevron = true, divider = i < hits.lastIndex, onClick = { onOpen(h) }) } }
  }
}
