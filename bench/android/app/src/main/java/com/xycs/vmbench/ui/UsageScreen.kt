package com.xycs.vmbench

import android.text.format.DateFormat
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.delay
import java.util.Calendar

// 使用记录（隐私权限右上角）：位置、相机、传感器什么时候用过、用了多久，按天分。来源见 UsageLog.kt。

// ---------------- 「正在使用」的说法，首页、隐私权限页也用 ----------------

/** 几样同时在用时，最早开始的那一样 */
internal fun Reading.since(): Long = listOf(locSince, cameraSince, sensorsSince).filter { it > 0 }.minOrNull() ?: 0

/** 正在使用位置 / 正在使用位置和相机 */
@Composable
internal fun usingText(r: Reading): String {
  val l = listOfNotNull(
    if (r.loc != LocRead.None) stringResource(R.string.phone_use_loc) else null, if (r.camera) stringResource(R.string.phone_use_cam) else null, if (r.sensors) stringResource(R.string.phone_use_sen) else null,
  )
  return stringResource(R.string.phone_using, when (l.size) {
    3 -> stringResource(R.string.base_triple, l[0], l[1], l[2])
    2 -> stringResource(R.string.base_pair, l[0], l[1])
    else -> l.firstOrNull() ?: ""
  })
}

/** 多久：刚刚 / 3 分钟 / 1 小时 5 分钟。exact = 不到一分钟时写秒 */
@Composable
internal fun spanText(ms: Long, exact: Boolean = false): String {
  val m = (ms / 60_000).toInt()
  return when {
    m < 1 -> if (exact) stringResource(R.string.base_sec, (ms / 1000).toInt().coerceAtLeast(1)) else stringResource(R.string.base_now)
    m < 60 -> stringResource(R.string.base_min, m)
    m % 60 == 0 -> stringResource(R.string.base_hour, m / 60)
    else -> stringResource(R.string.base_hour_min, m / 60, m % 60)
  }
}

/** 现在几点，10 秒一跳；写「多久了」用，只放在要变的那一小块里 */
@Composable
internal fun rememberNow(): Long {
  var t by remember { mutableLongStateOf(System.currentTimeMillis()) }
  LaunchedEffect(Unit) {
    while (true) {
      delay(10_000)
      t = System.currentTimeMillis()
    }
  }
  return t
}

// ---------------- 页面 ----------------

private class Look(val title: Int, val sub: Int?, val tile: Tile)

private fun look(k: UseKind) = when (k) {
  UseKind.Exact -> Look(R.string.phone_loc, R.string.phone_loc_exact, Tile(Ic.Pin, TileColor.Blue))
  UseKind.Rough -> Look(R.string.phone_loc, R.string.phone_loc_rough, Tile(Ic.Pin, TileColor.Blue))
  UseKind.Camera -> Look(R.string.phone_cam, null, Tile(Ic.Camera, TileColor.Purple))
  UseKind.Sensors -> Look(R.string.phone_sen, null, Tile(Ic.Sensors, TileColor.Teal))
}

@Composable
fun UsageScreen(c: VmConfig) {
  val rev = UsageLog.rev
  val list = rememberOff<List<Use>?>(null, c.id, rev) { UsageLog.list(c.id) }
  val r = if (engine.current?.id == c.id) Readings.now else Reading()
  val ctx = LocalContext.current
  val time = remember(ctx) { DateFormat.getTimeFormat(ctx) }
  val days = remember(list) { list.orEmpty().groupBy { dayOf(it.start) }.toList() }
  val zh = Words.zh()
  SubPage(stringResource(R.string.phone_usage), stringResource(R.string.phone_usage_note), who = c.name) {
    if (list != null && list.isEmpty()) item("empty") { EmptyState(Ic.History, stringResource(R.string.phone_usage_empty)) }
    for ((day, uses) in days) {
      item("day-$day") { GroupLabel(dayText(day, zh)) }
      item("uses-$day") {
        GlassGroup {
          for (u in uses) {
            val k = look(u.kind)
            val live = u.end == 0L && uses === days[0].second && list?.first { it.kind == u.kind } === u && live(r, u.kind)
            val from = time.format(u.start)
            val at = if (live || u.end == 0L) stringResource(R.string.phone_usage_from, from) else if (u.end - u.start < 60_000) from else stringResource(R.string.phone_usage_range, from, time.format(u.end))
            // 正在用的写上是哪个镜头、哪几样传感器
            val what = if (k.sub != null) stringResource(k.sub) else if (!live) "" else whatText(if (u.kind == UseKind.Camera) r.cameraWhat else r.sensorsWhat)
            GlassRow(
              stringResource(k.title), sub = if (what.isEmpty()) at else stringResource(R.string.base_dot, what, at), tile = k.tile,
              value = if (live) stringResource(R.string.phone_usage_now) else if (u.end == 0L) null else spanText(u.end - u.start, exact = true),
              valueColor = if (live) LocalPal.current.orangeText else null,
            )
          }
        }
      }
    }
    if (!list.isNullOrEmpty()) item("clear") {
      GlassButton(stringResource(R.string.phone_usage_clear), {
        AppState.confirm(Words.get(R.string.phone_usage_clear_ask), null, Words.get(R.string.phone_usage_clear_yes), danger = true) { UsageLog.clear(c.id) }
      }, Modifier.fillMaxWidth(), red = true)
    }
  }
}

private val PARTS = mapOf(
  "后置相机" to R.string.phone_lens_back, "前置相机" to R.string.phone_lens_front, "加速度计" to R.string.phone_s_accel, "陀螺仪" to R.string.phone_s_gyro, "指南针" to R.string.phone_s_mag,
  "距离" to R.string.phone_s_near, "光线" to R.string.phone_s_light, "气压计" to R.string.phone_s_press,
)

/** 引擎说的「后置相机」「加速度计 50 次/秒、光线 5 次/秒」换成界面的语言；不认识的那一样不写 */
internal fun whatText(s: String): String = s.split('、').mapNotNull { one ->
  val p = one.split(' ')
  val name = Words.get(PARTS[p[0]] ?: return@mapNotNull null)
  if (p.size > 1) Words.get(R.string.phone_s_rate, name, p[1]) else name
}.joinToString(if (Words.zh()) "、" else ", ")

private fun live(r: Reading, k: UseKind) = when (k) {
  UseKind.Exact -> r.loc == LocRead.Fine
  UseKind.Rough -> r.loc == LocRead.Coarse
  UseKind.Camera -> r.camera
  UseKind.Sensors -> r.sensors
}

/** 那一天的零点 */
private fun dayOf(ms: Long): Long = Calendar.getInstance().run {
  timeInMillis = ms
  set(Calendar.HOUR_OF_DAY, 0)
  set(Calendar.MINUTE, 0)
  set(Calendar.SECOND, 0)
  set(Calendar.MILLISECOND, 0)
  timeInMillis
}

/** 今天 / 昨天 / 1月1日 星期五 */
@Composable
private fun dayText(day: Long, zh: Boolean): String {
  val today = dayOf(System.currentTimeMillis())
  return if (day == today) stringResource(R.string.base_today) else if (dayOf(today - 1) == day) stringResource(R.string.base_yesterday)
  else java.text.SimpleDateFormat(if (zh) "M月d日 EEEE" else "EEE, MMM d", if (zh) java.util.Locale.CHINA else java.util.Locale.US).format(day)
}
