package com.xycs.vmbench

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

// 欢迎（样稿 GHello）：第一次打开。三台手机图、要准备什么、「创建虚拟机」。没有底部导航。

/** 开始前要看的（问文件系统、问网络），在后台算 */
private class Prep(val image: Boolean, val free: Long, val have: Long, val wifi: Boolean, val phantomOff: Boolean?) {
  val needGb get() = if (image) 2 else 4
  val enough get() = free > (needGb.toLong() shl 30)
  /** 连「需要 − 1 GB」都不到就别开始了 */
  val canStart get() = free > (needGb.toLong() shl 30) - (1L shl 30) - have
}

private fun loadPrep() = Prep(store.image.ready(), store.freeBytes(), store.image.downloaded(), onWifi(), phantomLimitOff())

@Composable
fun WelcomeScreen() {
  // 进来先摆好「创建虚拟机」要用的默认配置
  LaunchedEffect(Unit) { defaultDraft() }
  val f = rememberOff<Prep?>(null, AppState.tick) { loadPrep() }
  AppPage(
    header = {
      Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = 24.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        AppMark(36.dp)
        Txt(stringResource(R.string.base_app_name), Ty.Bar1)
      }
    },
    side = Dim.Edge, gap = Dim.Gap,
  ) {
    item("art") { Trio() }
    item("say") {
      Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Txt(stringResource(R.string.phone_hello), Ty.PhoneName, modifier = Modifier.semantics { heading() }, align = TextAlign.Center)
        Txt(stringResource(R.string.phone_hello_sub), Step15, LocalPal.current.grey, align = TextAlign.Center)
      }
    }
    item("prep") { if (f != null) Preparation(f) }
    item("go") {
      Column(Modifier.padding(top = 12.dp)) {
        MainButton(stringResource(R.string.phone_hello_create), { Setup.begin(true) }, Modifier.fillMaxWidth(), enabled = f?.canStart == true)
        Two(bigText(), { m -> TextButton(stringResource(R.string.phone_hello_backup), { AppState.go(Route.ImportBackup) }, m.padding(top = 8.dp)) }, { m -> TextButton(stringResource(R.string.phone_hello_custom), { newVm() }, m.padding(top = 8.dp)) })
      }
    }
  }
}

/** 三台手机，中间一台在玻璃框里。纯装饰，读屏跳过，不跟字号变 */
@Composable
private fun Trio() = Box(Modifier.fillMaxWidth().height(304.dp).clearAndSetSemantics {}, contentAlignment = Alignment.TopCenter) {
  // 变淡的那一层会把画到外面的裁掉：先挪，再留出影子要的地方
  val side = { x: Dp -> Modifier.padding(top = 24.dp).offset(x = x).alpha(0.55f).padding(40.dp) }
  PhonePicture(PhoneFace.On, 94.dp, side((-124).dp), wall = Wall.Dawn)
  PhonePicture(PhoneFace.On, 94.dp, side(124.dp), wall = Wall.Moss)
  val p = LocalPal.current
  Box(Modifier.size(178.dp, 298.dp).clip(RoundedCornerShape(34.dp)).background(p.sheet.copy(alpha = if (p.dark) 0.80f else 0.72f)).glass(34.dp, if (p.dark) p.glass else Color.Transparent), contentAlignment = Alignment.Center) {
    PhonePicture(PhoneFace.On, 126.dp)
  }
}

@Composable
private fun Preparation(f: Prep) {
  GlassGroup {
    GlassRow(
      stringResource(R.string.phone_hello_space), sub = stringResource(R.string.phone_hello_need, f.needGb),
      value = stringResource(if (f.enough) R.string.phone_hello_free else R.string.phone_hello_short, VmStore.sizeText(f.free)), valueColor = if (f.enough) null else LocalPal.current.ink, tile = Tile(Ic.Database, TileColor.Blue),
    )
    if (!f.image) GlassRow(
      stringResource(R.string.phone_stock), sub = stringResource(R.string.phone_hello_dl, VmStore.sizeText(AndroidImage.ZIP_SIZE)), value = stringResource(if (f.wifi) R.string.phone_hello_wifi else R.string.phone_hello_no_wifi),
      tile = Tile(Ic.Download, TileColor.Purple),
    )
    val off = f.phantomOff == true
    val big = bigText()  // 字大：按钮会把字挤成一条，改成整行能点
    GlassRow(
      stringResource(R.string.phone_hello_limit), sub = stringResource(R.string.phone_hello_limit_sub), value = if (off) stringResource(R.string.phone_hello_limit_off) else null, tile = Tile(Ic.ShieldCheck, TileColor.Teal),
      onClick = if (big && !off) ({ AppState.host.openDevSettings() }) else null,
      end = if (off || big) null else ({ SmallButton(stringResource(R.string.phone_hello_go), { AppState.host.openDevSettings() }) }),
    )
  }
}
