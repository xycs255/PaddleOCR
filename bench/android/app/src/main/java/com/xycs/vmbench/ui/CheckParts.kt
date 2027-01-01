package com.xycs.vmbench

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

// 几个测试页（自检、内核能力、逐项测试、GPU 测试…）共用的块：开始的卡、一项一行的结果、等宽字的输出。
// 报告里的字（结论、每一项的名字和原因）是引擎写的，给我们看的，一直是中文；外壳上的字都在 strings_setting.xml。

/** 时刻：今天 14:02 / 昨天 14:02 / 5月3日 */
internal fun whenText(ms: Long): String {
  if (ms <= 0) return "—"
  val loc = if (Words.zh()) Locale.CHINA else Locale.ENGLISH
  val t = Calendar.getInstance().apply { timeInMillis = ms }
  val day = Calendar.getInstance()
  fun same() = t.get(Calendar.YEAR) == day.get(Calendar.YEAR) && t.get(Calendar.DAY_OF_YEAR) == day.get(Calendar.DAY_OF_YEAR)
  val hm = SimpleDateFormat("HH:mm", Locale.ROOT).format(Date(ms))
  if (same()) return Words.get(R.string.base_today) + " " + hm
  day.add(Calendar.DAY_OF_YEAR, -1)
  if (same()) return Words.get(R.string.base_yesterday) + " " + hm
  return SimpleDateFormat(android.text.format.DateFormat.getBestDateTimePattern(loc, "MMMd"), loc).format(Date(ms))
}

/** 引擎写的一段中文：界面是中文时照样显示，别的语言时不显示 */
internal fun engineText(s: String?): String? = if (Words.zh()) s?.ifEmpty { null } else null

/** 引擎说的「现在为什么不能测」对到资源上；认不出来的给一句通用的。次序有讲究：先认具体的 */
internal fun whyText(why: String): String {
  Regex("再等 (\\d+) 秒").find(why)?.let { return Words.get(R.string.setting_no_wait, it.groupValues[1].toInt()) }
  val id = when {
    "子进程限制" in why -> R.string.setting_no_limit
    "重启 App" in why || "重开 App" in why || "划掉再打开" in why -> R.string.setting_no_reopen
    "AES" in why -> R.string.setting_no_aes
    "APK 里没有" in why || why == GpuPass.NO_DRIVER -> R.string.setting_no_part
    why == GpuPass.OLD_SYSTEM -> R.string.setting_no_old_vm
    "安卓 10 以上" in why -> R.string.setting_no_old
    "很烫" in why -> R.string.setting_no_hot
    "先建一台" in why -> R.string.setting_dev_no_vm
    "要先下载" in why || "还没下载" in why -> R.string.setting_no_system
    "下载系统" in why || "正在下载" in why -> R.string.setting_no_download
    "导入系统" in why -> R.string.setting_no_import
    "先开机" in why || "开机后" in why -> R.string.setting_dev_not_running
    "正在关机" in why -> R.string.setting_no_stopping
    "正在启动" in why || "正在开机" in why -> R.string.setting_no_starting
    "关掉" in why || "还开着" in why || "已经在运行" in why -> R.string.setting_dev_running_vm
    "空间" in why || "存储" in why || "地方" in why -> R.string.setting_no_space
    "等它" in why || "在跑" in why || "正在" in why -> R.string.setting_dev_busy
    else -> R.string.setting_no_now
  }
  return Words.get(id)
}

/** 引擎写的结果标记（「通过」「没过」…）对到资源上 */
internal fun markText(mark: String): String = Words.get(
  when (mark) {
    "通过", "过", "能过", "过线" -> R.string.setting_t_pass
    "没过" -> R.string.setting_t_fail
    "超时" -> R.string.setting_t_timeout
    "留意" -> R.string.setting_t_warn
    "不准" -> R.string.setting_t_unclear
    "不稳" -> R.string.setting_t_noisy
    "没判" -> R.string.setting_t_unjudged
    else -> R.string.setting_t_skip
  },
)

/** 正在测：进度（null = 不知道还有多少）、标题、下面一句话。still = 特意不动的 */
internal class Running(val title: String, val frac: Float?, val text: String?, val cancelable: Boolean, val still: Boolean = false)

/** 引擎后台活的进度（jobDone / jobAll）；不知道一共多少时是 null */
internal fun jobFrac(): Float? = if (engine.jobAll > 0) (engine.jobDone.toFloat() / engine.jobAll).coerceIn(0f, 1f) else null

/** 「第 3 步，共 9 步」；还没开始数就是「正在准备」 */
internal fun jobStep(): String = if (engine.jobAll > 0 && engine.jobDone > 0) Words.get(R.string.setting_t_step, engine.jobDone, engine.jobAll) else Words.get(R.string.setting_t_prep)

/** 开始的卡：要多久 + 按钮；测着的时候换成进度和取消。why = 引擎说的现在不能开始的原因 */
@Composable
internal fun RunCard(
  title: String?, sub: String, why: String?, running: Running?, button: String = stringResource(R.string.setting_t_start), onCancel: () -> Unit = { engine.cancelJob() }, modifier: Modifier = Modifier,
  onRun: () -> Unit,
) {
  val p = LocalPal.current
  GlassCard(modifier, gap = 14.dp) {
    if (running != null) {
      Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Txt(running.title, Ty.Card, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        if (running.text != null) Txt(running.text, Ty.Value, p.grey)
      }
      if (!running.still) ProgressBar(running.frac, desc = stringResource(R.string.setting_t_progress))
      SmallButton(stringResource(R.string.base_cancel), onCancel, Modifier.fillMaxWidth(), enabled = running.cancelable)
      return@GlassCard
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
      if (title != null) Txt(title, Ty.Card, modifier = Modifier.semantics { heading() })
      Txt(sub, Ty.Value, p.grey)
    }
    if (why != null) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      AppIcon(Ic.Info, null, size = 18.dp)
      Txt(whyText(why), Ty.Value)
    }
    MainButton(button, onRun, Modifier.fillMaxWidth(), enabled = why == null)
  }
}

/** 一句提醒 + 右边（字很大时下面）一个按钮 */
@Composable
internal fun NoteCard(title: String, sub: String?, action: String, modifier: Modifier = Modifier, onAction: () -> Unit) {
  val p = LocalPal.current
  val stack = bigText()
  Column(modifier.fillMaxWidth().glass().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
      AppIcon(Ic.Warn, null, size = 22.dp)
      Column(Modifier.weight(1f)) {
        Txt(title, Ty.Row)
        if (sub != null) Txt(sub, Ty.Sub, p.grey)
      }
      if (!stack) SmallButton(action, onAction)
    }
    if (stack) SmallButton(action, onAction, Modifier.fillMaxWidth())
  }
}

/**
 * 「需要停用子进程限制」：没停用、又用得到（show，默认是选了快速模式）时才出现，没有就不占地方。
 * 开很短的虚拟机也受它管。自己读 tick：从系统设置回来、换了模式都重新判断
 */
@Composable
internal fun LimitNote(show: Boolean? = null, modifier: Modifier = Modifier) {
  val off = rememberOff<Boolean?>(null, AppState.tick) { phantomLimitOff() }
  if (off == false && (show ?: (engine.runMode() == 1))) NoteCard(
    stringResource(R.string.setting_limit_need), stringResource(if (show == null) R.string.setting_limit_need_sub else R.string.setting_limit_need_test), stringResource(R.string.base_to_settings), modifier,
  ) { AppState.host.openDevSettings() }
}

/** 结果的小标题：右边是复制、分享 */
@Composable
internal fun ResultTitle(title: String, copy: (() -> String)?, share: Pair<String, () -> String>? = null) {
  Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
    Txt(title, Ty.Label, LocalPal.current.grey, Modifier.weight(1f).semantics { heading() })
    if (copy != null) TextButton(stringResource(R.string.setting_t_copy), { AppState.host.copy(copy()) })
    if (share != null) TextButton(stringResource(R.string.setting_t_share), { AppState.host.share(share.second(), share.first) })
  }
}

/** 什么时候、哪个版本测的；env = 引擎写的别的几样 */
internal fun testedText(time: Long, app: String, env: String = ""): String {
  val s = Words.get(R.string.setting_t_when, whenText(time), app)
  return if (env.isEmpty()) s else Words.get(R.string.base_dot, s, env)
}

/** 结果的卡：结论、什么时候测的、是不是旧版本测的 */
@Composable
internal fun ResultCard(summary: String, meta: String, old: Boolean = false, more: (@Composable ColumnScope.() -> Unit)? = null) {
  val p = LocalPal.current
  GlassCard(gap = 4.dp) {
    Txt(summary, Ty.Card)
    Txt(meta, Ty.Small, p.grey)
    if (old) Txt(stringResource(R.string.setting_t_old), Ty.Small)
    more?.invoke(this)
  }
}

/** 一项的结果：左边圆点，右边名字、通过 / 未通过、原因、原样的几行输出。放在 [GlassGroup] 里；mark 是引擎写的那个词 */
@Composable
internal fun ResultRow(mark: String, title: String, why: String = "", notes: List<String> = emptyList(), raw: String = "", onClick: (() -> Unit)? = null) {
  val p = LocalPal.current
  val say = markText(mark)
  val good = mark == "通过" || mark == "过" || mark == "能过" || mark == "过线"
  Column(Modifier.fillMaxWidth().tap(onClick, area = true).heightIn(min = 58.dp).padding(horizontal = LocalRowInset.current, vertical = 9.dp), verticalArrangement = Arrangement.Center) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
      Column(Modifier.weight(1f)) {
        Txt(title, Ty.Row)
        if (bigText()) Mark(say, good)
        if (why.isNotEmpty()) Txt(why, Ty.Sub, p.grey)
        for (n in notes) Txt(stringResource(R.string.setting_t_note, n), Ty.Sub, p.ink)
      }
      if (!bigText()) Mark(say, good)
      if (onClick != null) AppIcon(Ic.Chevron, null, p.grey, 16.dp)
    }
    if (raw.isNotEmpty()) RawBox(raw, Modifier.padding(top = 8.dp, bottom = 4.dp))
  }
}

@Composable
private fun Mark(say: String, good: Boolean) {
  val p = LocalPal.current
  DotText(say, if (good) p.green else p.grey, Modifier.widthIn(min = 44.dp), textColor = if (good) p.grey else p.ink)
}

/** 程序的原样输出：等宽字，太宽就横着滑 */
@Composable
internal fun RawBox(text: String, modifier: Modifier = Modifier) {
  val p = LocalPal.current
  Box(modifier.fillMaxWidth().clip(RoundedCornerShape(Dim.RInner)).background(p.console).horizontalScroll(rememberScrollState()).padding(12.dp)) {
    CodeText(text, 12, p.onConsole)
  }
}

/** 页面最下面、列表下面的一句说明 */
@Composable
internal fun FootNote(text: String, modifier: Modifier = Modifier) {
  Txt(text, Ty.Small, LocalPal.current.grey, modifier.padding(horizontal = Dim.Edge).padding(top = 12.dp))
}
