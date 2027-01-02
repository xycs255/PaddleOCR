package com.xycs.vmbench

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.xycs.vmbench.AppCompile.State
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// 虚拟机设置 → 高级 →「应用优化」：给没编过的应用补编译。做事的部分在 AppCompile，那边的状态变了会叫引擎的 changed()，这里跟着重取。

internal val OPT_TITLE: String get() = Words.get(R.string.system_opt)

@Composable
internal fun AppCompilePart(c: VmConfig) {
  val v = rememberOff<AppCompile.View?>(null, c.id, AppState.tick) { AppCompile.view(engine, c) }
  val auto = AppCompile.isAuto(engine)
  val up = v == null || v.state != State.OFF || "关着" in v.line  // 没开机时上面写着「开机后可用」，按钮点不了
  val failed = v?.failed ?: emptyList()
  val p = LocalPal.current
  var open by remember(c.id) { mutableStateOf(false) }
  GlassGroup {
    if (v != null) Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 6.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
      // 编着的时候几秒换一个应用，读屏不跟着念
      val say = if (v.state == State.RUN) Modifier else Modifier.semantics { liveRegion = LiveRegionMode.Polite }
      val going = v.total > 0 && v.state != State.DONE && v.state != State.STOPPED && v.state != State.OFF
      Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Txt(optSay(v), Ty.Row, modifier = Modifier.weight(1f).then(say))
        if (going) Txt("${v.done} / ${v.total}", Ty.Value, p.grey)
      }
      if (going) ProgressBar((v.done.toFloat() / v.total).coerceIn(0f, 1f), desc = OPT_TITLE)
      if (v.canCancel && (v.canPause || v.canResume)) Two(bigText(), { m -> SmallButton(stringResource(R.string.base_cancel), { act { AppCompile.cancel(engine, c) } }, m) }, { m -> MoveButton(c, v, m) })
      else if (v.canPause || v.canResume) MoveButton(c, v, Modifier.fillMaxWidth())
      else GlassButton(stringResource(R.string.system_opt_go), { act(R.string.system_opt_later) { AppCompile.start(engine, c) } }, Modifier.fillMaxWidth(), enabled = up)
    }
    SwitchRow(stringResource(R.string.system_opt_auto), auto, {
      AppCompile.setAuto(engine, it)
      AppState.refresh()
    }, sub = stringResource(R.string.system_opt_auto_sub))
    if (failed.isNotEmpty()) {
      MoreRow(stringResource(R.string.system_opt_failed), plural(R.plurals.system_n_items, failed.size), open) { open = !open }
      if (open) CodeText(failed.joinToString("\n", transform = ::failedLine), 12, p.grey, modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp))
    }
  }
}

@Composable
private fun MoveButton(c: VmConfig, v: AppCompile.View, m: Modifier) =
  if (v.canPause) SmallButton(stringResource(R.string.system_pause), { act { AppCompile.pause(engine, c) } }, m)
  else SmallButton(stringResource(R.string.system_continue), { act { AppCompile.resume(engine, c) } }, m, main = true)

private val LAST = Regex("正在编的 (\\S+) 停不下来")
private val LEVEL = Regex("电量低于 (\\d+)%.*")

/** 「com.a.b：虚拟机内存不足」。系统自己报的错照原样 */
private fun failedLine(s: String): String {
  val name = s.substringBefore('：')
  val why = s.substringAfter('：', "")
  val say = when {
    "内存不够" in why -> R.string.system_op_vm_mem
    "没编过" in why -> R.string.system_op_f_unused
    "分钟还没完" in why -> R.string.system_f_slow
    "系统取消" in why -> R.string.system_op_f_stop
    "没编成" in why || "没说结果" in why || "没跑完" in why -> R.string.system_op_f_no
    else -> 0
  }
  return if (why.isEmpty()) name else Words.get(R.string.system_op_f, name, if (say == 0) why else Words.get(say))
}

/** 在做什么、为什么停着 */
private fun optSay(v: AppCompile.View): String {
  val s = v.line
  LEVEL.matchEntire(s)?.let { return Words.get(R.string.system_op_level, it.groupValues[1]) }
  return when {
    v.state == State.OFF -> Words.get(if ("关着" in s) R.string.system_op_auto_off else R.string.system_after_boot)
    LAST.containsMatchIn(s) -> Words.get(R.string.system_op_last, LAST.find(s)!!.groupValues[1])
    v.state == State.DONE && v.failed.isNotEmpty() -> Words.get(R.string.system_op_done_but)
    v.state == State.DONE -> Words.get(R.string.system_op_done)
    v.state == State.PAUSED || s.startsWith("已暂停") -> Words.get(R.string.system_paused)
    v.state == State.RUN && v.now != null -> Words.get(R.string.system_op_run, v.now)
    v.state == State.RUN || v.state == State.LOOK -> Words.get(R.string.system_op_look)
    "充电" in s -> Words.get(R.string.system_op_plug)
    "省电" in s -> Words.get(R.string.system_op_saver)
    "有点热" in s || "热过" in s -> Words.get(R.string.system_op_hot)
    "内存紧张" in s -> Words.get(R.string.system_op_ram)
    "存储不到" in s -> Words.get(R.string.system_no_space_short)
    "虚拟机内存" in s -> Words.get(R.string.system_op_vm_mem)
    "虚拟机存储" in s -> Words.get(R.string.system_op_vm_disk)
    "到桌面满" in s -> Words.get(R.string.system_op_soon, AppCompile.SETTLE / 60_000)
    "不再编" in s && !s.startsWith("你取消了") || "看不了虚拟机" in s -> Words.get(R.string.system_op_gave_up)
    "用虚拟机" in s || "正忙" in s || "放声音" in s -> Words.get(R.string.system_op_used)
    "虚拟机停了" in s || "虚拟机关了" in s -> Words.get(R.string.system_op_off)
    "不自动编" in s -> Words.get(R.string.system_op_manual)
    v.state == State.STOPPED -> Words.get(R.string.system_cancelled)
    else -> Words.get(R.string.system_op_wait)
  }
}

/** 这几下要等引擎那边的锁（它可能正在存记录），不在界面线程上等；做完马上重取一遍。work 回答 false 就提示 no */
private fun act(no: Int = 0, work: () -> Any) {
  CoroutineScope(UiIo.dispatcher).launch {
    val r = work()
    withContext(Dispatchers.Main) {
      if (r == false && no != 0) AppState.host.toast(Words.get(no))
      AppState.refresh()
    }
  }
}
