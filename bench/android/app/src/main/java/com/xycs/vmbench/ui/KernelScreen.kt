package com.xycs.vmbench

import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

// 「内核与启动」那一组里不是开关的两块：当前内核（只写真的）、启动参数（设置名 extraArgs，引擎的提示里叫「附加内核参数」）。
// 开机选项在 DevTable.kt 那张表里。

/** 内核版本文字：开过机才有引擎报的版本；没开过机不编，显示「—」（系统页和这一页共用） */
internal fun kernelVersionText(): String = kernelShort()?.removePrefix("Linux ") ?: "—"

/** 当前内核：只列真的。KernelSU 是 LKM（APK 里带着 kernelsu.ko 才写已包含）；开过机才有内核版本 */
@Composable
internal fun KernelCurrent() {
  val hasKsu = rememberOff<Boolean?>(null) { BootLoader.canPatch(store.ctx, VmConfig.ROOT_OFFICIAL) }
  LiveTick {
    GlassGroup {
      GlassRow(stringResource(R.string.setting_dev_kernel), sub = engine.kernelVersion ?: stringResource(R.string.setting_dev_kernel_sub), value = kernelVersionText().takeIf { it != "—" }, arrow = false)
      GlassRow(
        "KernelSU", sub = stringResource(R.string.setting_dev_ksu_sub), value = hasKsu?.let { stringResource(if (it) R.string.setting_dev_ksu_yes else R.string.setting_dev_ksu_no) }, arrow = false,
      )
    }
  }
}

/** 启动参数：一个多行等宽输入框，停手 400 毫秒就写进设置；离开这一页也会写。小标签点一下往后面加一个参数（已经有就不重复） */
@Composable
internal fun KernelArgs(modifier: Modifier = Modifier) {
  var text by remember { mutableStateOf(BOOT_ARGS.get()) }
  val latest by rememberUpdatedState(text)
  // 只存在这里改过的：刚退回去就点了「恢复」时，这一页还没走完，不能把旧的又写回去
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
  GlassCard(modifier, gap = 10.dp) {
    val say = stringResource(R.string.setting_dev_args)
    AppTextField(text, { text = it }, stringResource(R.string.setting_dev_args_hint), console = true, minLines = 3, radius = Dim.RInner, modifier = Modifier.semantics { contentDescription = say })
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      for (k in listOf("panic=10", "debug", "nokaslr")) SmallButton(k, { addToken(k) }, desc = stringResource(R.string.setting_dev_args_add, k))
      if (text.isNotBlank()) SmallButton(stringResource(R.string.setting_dev_reset), {
        text = ""
        save("")
      })
    }
    Txt(stringResource(R.string.setting_dev_args_note), Ty.Small, LocalPal.current.grey, Modifier.padding(horizontal = 4.dp))
  }
}
