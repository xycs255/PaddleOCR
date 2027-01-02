package com.xycs.vmbench

import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper

/**
 * 桌面图标跟随主题色。清单里每个主题色一个桌面入口（activity-alias，名字在 [ACCENTS] 里），只开一个，都打开 [VmActivity]。
 *
 * 换一次 = 开新的、关旧的，中间不停：系统把一秒里的变化并成一条广播，桌面一次看到「少一个、多一个」，才会在原地换。
 * 哪个开着每次都问系统，不自己记：换到一半被杀、升级、换手机以后，下一次离开 App 时就对上了。
 *
 * 只在离开 App、没有虚拟机、没有别的活时换。系统源码里停用入口不会关掉界面和最近任务里的卡片（两处都按 VmActivity 记），
 * 可是有的手机会顺手结束进程。各种桌面会怎样见 android/README.md 的 v184。
 */
internal object LauncherIcon {
  const val PREF = "iconFollow"
  /** 离开 App 多久才换：旋转、换语言重建窗口，或者只是去选个文件马上回来，都不算 */
  const val WAIT = 1000L

  private val ui = Handler(Looper.getMainLooper())
  /** 离开以后还没对过；waiting = 去看过一次，那时有虚拟机或者别的活在跑，等引擎说有变化再看 */
  private var due = false
  private var waiting = false
  private val go = Runnable {
    if (!due || VmService.visible) return@Runnable
    waiting = !engine.quiet() || engine.working()
    if (waiting) return@Runnable
    due = false
    match(store.ctx, want(store.prefs()))
  }

  /** 默认跟；安卓 9 及以前默认不跟：那时的原版桌面见入口没了就把图标删掉，不在原地换，新的只出现在应用列表里 */
  fun follows(p: SharedPreferences, sdk: Int = Build.VERSION.SDK_INT) = p.getBoolean(PREF, sdk >= Build.VERSION_CODES.Q)

  /** 该是哪个颜色（[ACCENTS] 的下标） */
  fun want(p: SharedPreferences) = if (follows(p)) AccentState.saved(p).coerceIn(0, ACCENTS.lastIndex) else ACCENT_BLUE

  /** VmActivity.onStop */
  fun left() {
    due = true
    later()
  }

  /** VmActivity.onStart */
  fun back() {
    due = false
  }

  /** 引擎有变化：在后台关了机、下完了，就接着换 */
  fun look() {
    if (due && waiting) later()
  }

  private fun later() {
    waiting = false
    ui.removeCallbacks(go)
    ui.postDelayed(go, WAIT)
  }

  fun name(c: Context, i: Int) = ComponentName(c, c.packageName + "." + ACCENTS[i].entry)

  fun isOn(c: Context, i: Int) = when (c.packageManager.getComponentEnabledSetting(name(c, i))) {
    PackageManager.COMPONENT_ENABLED_STATE_DEFAULT -> i == ACCENT_BLUE  // 清单里只有蓝的开着
    PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
    else -> false
  }

  private fun match(c: Context, want: Int) = try {
    match(want, { isOn(c, it) }) { i, on ->
      c.packageManager.setComponentEnabledSetting(
        name(c, i), if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP,
      )
    }
  } catch (e: RuntimeException) {  // 系统不让改、正忙：旧的还在，下次离开时再来
  }

  /** 只留 [want] 那个开着。先开后关，新的没开成就不关旧的：停在哪一步都至少有一个开着 */
  fun match(want: Int, isOn: (Int) -> Boolean, set: (Int, Boolean) -> Unit) {
    if (!isOn(want)) set(want, true)
    if (!isOn(want)) return
    for (i in ACCENTS.indices) if (i != want && isOn(i)) set(i, false)
  }
}
