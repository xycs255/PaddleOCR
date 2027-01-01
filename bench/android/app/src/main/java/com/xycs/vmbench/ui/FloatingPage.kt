package com.xycs.vmbench

import android.view.Window
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp

// 小窗：用手机系统的画中画，不要额外权限，只能看不能点。能操作的悬浮窗要「显示在其他应用上层」权限，没有做。

@Composable
fun FloatingScreen(c: VmConfig) {
  SubPage(stringResource(R.string.phone_pip), stringResource(R.string.phone_pip_sub), who = c.name, bottom = { FloatingBar(c) }) {
    item("picture") {
      LiveTick { Box(Modifier.fillMaxWidth().padding(vertical = 12.dp).clearAndSetSemantics {}, contentAlignment = Alignment.Center) { PhoneThumb(c, 138.dp, vmPhase(c), allowLive = false, desc = "", onClick = null) } }
    }
    item("notes") {
      GlassGroup {
        GlassRow(stringResource(R.string.phone_pip_keep), tile = Tile(Ic.Power, TileColor.Green))
        GlassRow(stringResource(R.string.phone_pip_split), tile = Tile(Ic.Window, TileColor.Blue))
      }
    }
  }
}

@Composable
private fun FloatingBar(c: VmConfig) {
  AppState.tick
  val ready = engine.isRunning(c) && engine.booted()
  val blocked = rememberOff<String?>(null, AppState.tick) { AppState.host.pipBlocked() }
  val why = when {
    blocked != null -> said(blocked, R.string.phone_pip_none)
    engine.trialOn(c) -> stringResource(R.string.phone_pip_trial)
    !ready -> stringResource(R.string.phone_live_first)
    else -> null
  }
  if (why != null) NoteText(why, center = true)
  MainButton(stringResource(R.string.phone_pip_enter), {
    pipPending = true
    AppState.replaceTop(Route.Screen(c.id))
  }, Modifier.fillMaxWidth(), enabled = why == null)
}
