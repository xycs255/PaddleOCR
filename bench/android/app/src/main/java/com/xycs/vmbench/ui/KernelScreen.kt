package com.xycs.vmbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

// 「内核与启动」那一组里不是开关的两块：当前内核（只写真的）、启动参数（设置名 extraArgs，引擎的提示里叫「附加内核参数」）。
// 开机选项在 DevTable.kt 那张表里。

/** 内核版本文字：开过机才有引擎报的版本；没开过机不编，显示「—」（系统页和这一页共用） */
internal fun kernelVersionText(): String = kernelShort()?.removePrefix("Linux ") ?: "—"

/** 当前内核：只列真的——内置、跟着 App 更新；KernelSU 是 LKM（APK 里带着 kernelsu.ko 才写已带上）；开过机才有内核版本 */
@Composable
internal fun KernelCurrent() {
  val hasKsu = rememberOff<Boolean?>(null) { BootLoader.canPatch(store.ctx, VmConfig.ROOT_OFFICIAL) }
  Column(Modifier.fillMaxWidth()) {
    SectionTitle("内核", top = 0.dp)
    LiveTick {
      val v = engine.kernelVersion
      ListGroup {
        ListRow(kernelTitle(kernelVersionText()), "内置，跟着 App 一起更新" + if (v != null) "\n$v" else "", value = "在用", valueColor = LocalPal.current.green, icon = Ic.Chip)
        ListRow("KernelSU", "以模块的形式加载（LKM）", value = when (hasKsu) { true -> "已带上"; false -> "没带上"; null -> null }, icon = Ic.Key)
        ListRow("内置参数", value = "按硬件自动生成", icon = Ic.Settings, divider = false)
      }
    }
  }
}

/** 开过机才知道版本；没开过机就只写「UML 内核」 */
private fun kernelTitle(version: String) = if (version == "—") "UML 内核" else "UML · Linux $version"

/** 启动参数：一个多行等宽输入框，停手 400 毫秒就写进设置；离开这一页也会写。小标签点一下往后面加一个参数（已经有就不重复） */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun KernelArgs(modifier: Modifier = Modifier) {
  val p = LocalPal.current
  var text by remember { mutableStateOf(BOOT_ARGS.get()) }
  val latest by rememberUpdatedState(text)
  // 只存在这里改过的：刚退回去就点了「改回」时，这一页还没走完，不能把旧的又写回去
  val saved = remember { arrayOf(text.trim()) }
  fun save(s: String) {
    val v = s.trim()
    if (v == saved[0]) return
    saved[0] = v
    BOOT_ARGS.set(v)
  }
  LaunchedEffect(text) {
    delay(400)
    save(text)
  }
  DisposableEffect(Unit) { onDispose { save(latest) } }
  fun addToken(tok: String) {
    val have = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (tok !in have) text = (have + tok).joinToString(" ")
  }
  Column(modifier) {
    SectionTitle(BOOT_ARGS.title, trailing = {
      LinkButton("恢复默认", {
        text = ""
        save("")
      }, pad = 0.dp)
    })
    Column(Modifier.padding(horizontal = Dim.Edge)) {
      AppTextField(text, { text = it }, "比如 loglevel=7", console = true, minLines = 3)
      FlowRow(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (k in listOf("panic=10", "debug", "nokaslr")) CommandChip(k, { addToken(k) }, accentPlus = true)
      }
      Txt("加在内置参数后面，空格分开；写了的比别处的开关优先（例如写了 cohost= 就不看运行方式）。日志和提示里叫「附加内核参数」。", Ty.Small, p.grey, Modifier.padding(top = 4.dp))
    }
  }
}
