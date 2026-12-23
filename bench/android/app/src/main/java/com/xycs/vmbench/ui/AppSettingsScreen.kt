package com.xycs.vmbench

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// 设置（样稿 S23）：四个底部导航页之一。外观（深色模式、主题色以后）、通用开关、准备情况、存储入口、更多（使用说明 / 开发者选项 / 关于）。
// 开关都存在 prefs 里（和旧页面同名同默认值）；存储总量在后台线程算。

@Composable
fun AppSettingsScreen() {
  AppPage(header = { TopHeader("设置") }, reserveNav = true) {
    item("look") {
      Column {
        SectionLabel("外观")
        AppearanceCard()
      }
    }
    item("general") {
      Column {
        SectionLabel("通用")
        GeneralGroup()
      }
    }
    item("ready") {
      Column {
        SectionLabel("准备情况")
        LiveTick { ReadyGroup() }
        LiveTick { StorageLink() }
      }
    }
    item("more") {
      Column {
        SectionLabel("更多")
        MoreGroup()
      }
    }
  }
}

private fun lead(icon: ImageVector): @Composable () -> Unit = { AppIcon(icon, null, LocalPal.current.text2, 20.dp) }

// ---------------- 外观 ----------------

@Composable
private fun AppearanceCard() {
  val p = LocalPal.current
  val line = p.divider
  AppCard(radius = Dim.R28, padding = PaddingValues(start = 18.dp, end = 18.dp, top = 16.dp, bottom = 8.dp)) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      AppIcon(Ic.Moon, null, p.text2, 20.dp)
      Spacer(Modifier.width(14.dp))
      T("深色模式", 15, p.text, FontWeight.SemiBold)
    }
    Spacer(Modifier.size(12.dp))
    // 0 跟随系统 / 1 浅色 / 2 深色：AppState 里改完立刻换主题，并存进 prefs
    SegTabs(listOf("跟随系统", "浅色", "深色"), AppState.theme, { AppState.setTheme(it) })
    Spacer(Modifier.size(16.dp))
    // 主题色：还没做，四个色块只是摆着（紫是现在的固定色）
    Row(
      Modifier.fillMaxWidth().heightIn(min = 60.dp)
        .drawBehind { drawLine(line, Offset(0f, 0.5f), Offset(size.width, 0.5f), 1.dp.toPx()) },
      verticalAlignment = Alignment.CenterVertically,
    ) {
      AppIcon(Ic.Palette, null, p.text2, 20.dp)
      Spacer(Modifier.width(14.dp))
      T("主题色", 15, p.text, FontWeight.SemiBold)
      Spacer(Modifier.width(8.dp))
      Badge("以后")
      Spacer(Modifier.weight(1f))
      Swatch(Color(0xFF9B8CFF), "紫", true)
      Swatch(Color(0xFF4ADE9B), "薄荷绿", false)
      Swatch(Color(0xFFFFB84D), "琥珀", false)
      Swatch(Color(0xFF5B8DEF), "蓝", false)
    }
  }
}

/** 主题色色块（以后）：点不动，读屏读成「不可用」；选中的紫色外面一圈环 */
@Composable
private fun Swatch(color: Color, name: String, selected: Boolean) {
  val p = LocalPal.current
  Box(
    Modifier.size(40.dp, 44.dp).alpha(if (selected) 1f else 0.6f).semantics {
      contentDescription = "$name（以后）"
      role = Role.RadioButton
      this.selected = selected
      disabled()
    },
    contentAlignment = Alignment.Center,
  ) {
    Box(
      Modifier.size(34.dp).then(if (selected) Modifier.border(2.dp, p.text, CircleShape) else Modifier),
      contentAlignment = Alignment.Center,
    ) { Box(Modifier.size(24.dp).clip(CircleShape).background(color)) }
  }
}

// ---------------- 通用 ----------------

@Composable
private fun GeneralGroup() {
  ListGroup {
    PrefToggle("keepOn", true, "运行时屏幕常亮", "虚拟手机开着时手机不自动锁屏", Ic.Sun)
    PrefToggle("fgService", true, "后台常驻通知", "切到别的 App 时系统不容易把虚拟机杀掉", Ic.Pulse) {
      if (it) AppState.host.requestNotifications()
      VmService.update(store.ctx)
    }
    PrefToggle("notifyBoot", true, "开机完成时通知我", null, Ic.Bell) {
      if (it) AppState.host.requestNotifications()
    }
    PrefToggle("sound", true, "声音", "从手机放出来，还不能录音；下次开机生效", Ic.Music)
    PrefToggle("volKeys", true, "音量键给虚拟机", "虚拟机开着时手机的音量键调虚拟机的音量", Ic.Speaker)
    PrefToggle(GuestDefaults.PREF_LOCALE, true, "语言和时区跟随手机", "下次开机生效。在虚拟机里自己改过的不动", Ic.Globe)
    PrefToggle(GuestDefaults.PREF_BATTERY, true, "电量跟随手机", "关掉后虚拟机当作没有电池", Ic.Bolt, divider = false) { engine.phone.batterySwitched() }
  }
}

/** 一行存在 prefs 里的开关（键名和默认值跟旧页面一样）；onSet 在存好以后调 */
@Composable
private fun PrefToggle(
  key: String, def: Boolean, title: String, sub: String?, icon: ImageVector, divider: Boolean = true, onSet: (Boolean) -> Unit = {},
) {
  val on = remember { mutableStateOf(store.prefs().getBoolean(key, def)) }
  ToggleRow(title, sub, on.value, {
    on.value = it
    store.prefs().edit().putBoolean(key, it).apply()
    onSet(it)
  }, leading = icon, divider = divider)
}

// ---------------- 准备情况 ----------------

@Composable
private fun ReadyGroup() {
  val p = LocalPal.current
  val ph = phantomLimitOff()
  ListGroup {
    ListRow(
      "系统镜像", leading = lead(Ic.Database),
      trailing = {
        when {
          store.image.ready() -> StatusDot("已下载", p.success)
          engine.downloading -> StatusDot("下载中", p.warn)
          else -> StatusDot("没下载", p.warn)
        }
      },
    )
    ListRow(
      "子进程限制",
      when (ph) {
        true -> "系统的「幻影进程」限制会杀掉虚拟机"
        false -> "要处理：系统的「幻影进程」限制会杀掉虚拟机"
        null -> "读不到这项设置：系统的「幻影进程」限制会杀掉虚拟机"
      },
      leading = lead(Ic.Terminal), divider = false,
      trailing = {
        if (ph == true) StatusDot("已停用", p.success)
        else ChipButton("去打开", { AppState.host.openDevSettings() }, p.accentText, p.accentSoft)
      },
    )
  }
}

@Composable
private fun StatusDot(text: String, color: Color) {
  Row(verticalAlignment = Alignment.CenterVertically) {
    Box(Modifier.size(7.dp).clip(CircleShape).background(color))
    Spacer(Modifier.width(6.dp))
    T(text, 13, color, maxLines = 1)
  }
}

/** 一行「存储 · 已用 8.6 GB」，点进存储页。总量要走一遍文件，放后台算 */
@Composable
private fun StorageLink() {
  val used by produceState<Long?>(null, engine.downloading) { value = withContext(Dispatchers.IO) { storageTotal() } }
  ListGroup(Modifier.padding(top = 12.dp), Dim.R24) {
    ListRow(
      "存储", leading = lead(Ic.Disk), value = used?.let { "已用 " + VmStore.sizeText(it) } ?: "—",
      chevron = true, onClick = { AppState.go(Route.Storage) }, divider = false, minHeight = 60.dp,
    )
  }
}

/** 虚拟安卓占的总空间：每台的目录 + 系统镜像 + 导入的系统 + 缓存（算法同存储页，渲染器自己的 gfx 缓存不算） */
private fun storageTotal(): Long {
  var s = 0L
  for (c in store.list()) s += VmStore.usedBytes(c.dir)
  s += VmStore.usedBytes(store.image.dir)
  for (g in store.gsis()) s += VmStore.usedBytes(g.dir)
  s += VmStore.usedBytes(engine.shareDir())
  store.ctx.cacheDir.listFiles()?.filter { !it.name.contains("gfx") }?.forEach { s += VmStore.usedBytes(it) }
  return s
}

// ---------------- 更多 ----------------

@Composable
private fun MoreGroup() {
  ListGroup {
    ListRow("使用说明", leading = lead(Ic.Book), chevron = true, onClick = { AppState.go(Route.Help) })
    ListRow(
      "开发者选项", "同址测试、渲染方式、附加内核参数", leading = lead(Ic.Code), chevron = true, minHeight = 64.dp,
      onClick = { AppState.go(Route.Developer) },
    )
    ListRow(
      "关于", "版本 ${engine.version()} · 开源", leading = lead(Ic.Info), chevron = true, minHeight = 64.dp, divider = false,
      onClick = {
        AppState.alert(
          "虚拟安卓",
          "版本 ${engine.version()}\n\n在手机里用用户态 Linux 内核跑一台 Android 14（Google 官方镜像），" +
            "画面走 gfxstream，用手机 GPU。内核、KernelSU 补丁和这个 App 都是开源的。\n\n${engine.deviceLine()}",
        )
      },
    )
  }
}
