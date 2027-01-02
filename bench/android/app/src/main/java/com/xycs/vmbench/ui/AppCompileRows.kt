package com.xycs.vmbench

import androidx.compose.runtime.*
import androidx.compose.ui.res.stringResource
import com.xycs.vmbench.AppCompile.State
import com.xycs.vmbench.AppCompile.Why

// 虚拟机设置 → 高级 →「应用优化」：空闲时给应用提前编译。一个开关（管所有虚拟机），副标题是进度。做事的部分在 AppCompile，那边的状态变了会叫引擎的 changed()，这里跟着重取。

internal val OPT_TITLE: String get() = Words.get(R.string.system_opt)

@Composable
internal fun AppCompilePart(c: VmConfig) {
  // 问它要等引擎那边的锁（它可能正在存记录），不在界面线程上等
  val v = rememberOff<AppCompile.View?>(null, c.id, AppState.tick) { AppCompile.view(engine, c) }
  GlassGroup {
    SwitchRow(stringResource(R.string.system_opt_auto), AppCompile.isAuto(engine), {
      AppCompile.setAuto(engine, it)
      AppState.refresh()
    }, sub = v?.let(::optSay))
  }
}

/** 做到哪了、为什么停着 */
private fun optSay(v: AppCompile.View): String? {
  val made = if (v.made > 0) Words.count(R.plurals.system_op_made, v.made, v.made) else null
  return when {
    !v.auto -> made
    v.state == State.OFF -> made ?: Words.get(R.string.system_after_boot)
    v.state == State.LOOK -> Words.get(R.string.system_op_look)
    v.state == State.RUN -> Words.get(R.string.system_op_run, v.done + 1, v.total)
    v.state == State.DONE -> Words.get(if (v.failed.isEmpty()) R.string.system_op_done else R.string.system_op_done_but)
    v.state == State.STOPPED -> Words.get(R.string.system_op_gave_up)
    v.why == Why.OLD -> Words.get(R.string.system_op_old)
    else -> waitSay(v.why).let { if (v.total > v.done) Words.get(R.string.system_op_left, it, v.total - v.done) else it }
  }
}

private fun waitSay(w: Why): String = when (w) {
  Why.CHARGE -> Words.get(R.string.system_op_plug)
  Why.BATTERY -> Words.get(R.string.system_op_level, AppCompile.LEVEL)
  Why.SAVER -> Words.get(R.string.system_op_saver)
  Why.HOT -> Words.get(R.string.system_op_hot)
  Why.RAM -> Words.get(R.string.system_op_ram)
  Why.AWAY -> Words.get(R.string.system_op_away)
  Why.SPACE -> Words.get(R.string.system_no_space_short)
  Why.VM_RAM -> Words.get(R.string.system_op_vm_mem)
  Why.VM_SPACE -> Words.get(R.string.system_op_vm_disk)
  Why.USED, Why.SOUND, Why.VM_BUSY -> Words.get(R.string.system_op_used)
  else -> Words.get(R.string.system_op_wait)
}
