package com.xycs.vmbench

import android.content.ContentValues
import android.os.Build
import android.provider.MediaStore
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.io.File
import java.util.Locale
import kotlinx.coroutines.withContext

// Root（KernelSU，样稿 GRoot）：现在怎么样、打开管理器、修补和移除；导入导出 init_boot、装管理器、在管理器里自己修补在「手动安装」。
// 哪些应用能用 Root、装了哪些模块，引擎读不到（要进虚拟机里才有），所以只写去哪看，不编数据。

/** 后台读出来的 init_boot 事实：改过没有（哪一家）、两家的修补文件带没带 */
private data class RootFacts(val ready: Boolean, val patched: String?, val canPatch: List<Boolean>)

@Composable
private fun familyName(i: Int): String = if (i == 0) stringResource(R.string.system_ksu_official) else VmEngine.KSU_FAMILIES[i][1]

@Composable
private fun rememberRoot(c: VmConfig): RootFacts {
  // 这些变了就重新读 init_boot（修补 / 还原做完、开机、关机）：只在值变了才让读它的地方重画
  val busyKey by remember(c.id) { derivedStateOf { AppState.tick; ksuKey(c) } }
  // 读 init_boot（要解开 ramdisk）放后台，不卡界面
  val facts by produceState(RootFacts(false, null, emptyList()), c.id, busyKey) {
    value = RootFacts(false, null, emptyList())  // 先清掉旧结果，免得修补 / 还原刚做完时还显示上一个状态
    value = withContext(UiIo.dispatcher) {
      val patched = try {
        BootLoader.patchedFamily(c.dir)
      } catch (e: Throwable) {  // 读不了就当原版
        null
      }
      RootFacts(true, patched, VmEngine.KSU_FAMILIES.map { BootLoader.canPatch(store.ctx, it[0]) })
    }
  }
  return facts
}

@Composable
fun RootScreen(c: VmConfig) {
  var fam by remember { mutableIntStateOf(if (c.root == VmConfig.ROOT_NOVA) 1 else 0) }
  val f = rememberRoot(c)
  val busy by remember { derivedStateOf { AppState.tick; engine.job != null } }
  val hint by remember(c.id) { derivedStateOf { AppState.tick; hintFor(c) } }
  SubPage(stringResource(R.string.system_root), who = c.name) {
    item("status") { LiveTick { RootStatus(c, f) } }
    if (busy) item("job") { LiveTick { JobCard() } }
    if (hint != Hint.NONE) item("hint") { LiveTick { ManagerHint(c, fam, hint) } }
    item("main") { LiveTick { RootMain(c, fam, f) } }
    item("rows") { LiveTick { RootRows(c, fam, f) { fam = it } } }
    item("manual") {
      GlassGroup { GlassRow(stringResource(R.string.system_manual), sub = stringResource(R.string.system_manual_sub), tile = Tile(Ic.Chip, TileColor.Teal), onClick = { AppState.go(Route.KsuManual(c.id)) }) }
    }
  }
}

/** 现在怎么样：状态字，下面是读得到的几样 */
@Composable
private fun RootStatus(c: VmConfig, f: RootFacts) {
  val p = LocalPal.current
  val e = engine
  val running = e.isRunning(c)
  val booted = running && e.booted()
  val loaded = e.ksuLoaded
  val patched = f.patched
  val left = e.ksuLeftOut(c)
  val (word, good, sub) = when {
    booted && e.ksuSafeActive() -> Triple(R.string.system_root_safe, true, R.string.system_root_safe_sub)
    booted && loaded == true -> Triple(R.string.system_root_on, true, null)
    booted && loaded == false && left -> Triple(R.string.system_root_skipped, false, R.string.system_root_skipped_sub)
    booted && loaded == false -> Triple(R.string.system_root_bad, false, null)
    booted || !f.ready -> Triple(R.string.system_root_wait, false, null)
    patched != null && left -> Triple(R.string.system_root_in, false, R.string.system_root_skipped_sub)
    patched != null -> Triple(R.string.system_root_in, true, if (running) null else R.string.system_after_boot_on)
    else -> Triple(R.string.system_root_none, false, null)
  }
  val fam = VmEngine.KSU_FAMILIES.indexOfFirst { it[0] == patched || VmStore.rootName(patched ?: "") == it[1] }
  GlassCard(pad = 18.dp) {
    Row(Modifier.padding(bottom = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
      TileBox(Tile(if (good) Ic.ShieldCheck else Ic.Key, if (good) TileColor.Green else TileColor.Grey), 52.dp)
      Column(Modifier.weight(1f)) {
        Txt(stringResource(word), Ty.Title, modifier = Modifier.semantics { heading(); liveRegion = LiveRegionMode.Polite })
        val name = if (patched == null) null else if (fam >= 0) familyName(fam) else "KernelSU"
        val say = listOfNotNull(name, sub?.let { stringResource(it) }).joinToString(" · ")
        if (say.isNotEmpty()) Txt(say, Ty.Value, p.grey)
      }
    }
    Fact("init_boot", if (!f.ready) "—" else stringResource(if (patched != null) R.string.system_ib_patched else R.string.system_ib_stock))
    // 管理器是不是装在虚拟机里：只有开机后能查
    Fact(stringResource(R.string.system_manager), stringResource(if (!booted) R.string.system_after_boot else if (e.ksuManager != null) R.string.system_root_in else if (e.ksuManagerLate) R.string.system_root_wait else R.string.system_root_none))
    Fact(stringResource(R.string.system_kernel), kernelShort() ?: stringResource(R.string.system_after_boot))
  }
}

@Composable
private fun Fact(name: String, value: String) = Row(Modifier.fillMaxWidth().heightIn(min = 34.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
  Txt(name, Ty.Button, LocalPal.current.grey, Modifier.weight(1f, fill = false))
  Txt(value, Ty.Button, modifier = Modifier.weight(1f, fill = false).padding(start = 12.dp), align = TextAlign.End)
}

/** 要提醒的：自动恢复这次没带；生效了没装管理器；装了管理器没生效 */
private enum class Hint { NONE, LEFT, NO_MANAGER, NOT_ON }

private fun hintFor(c: VmConfig): Hint {
  val e = engine
  val booted = e.isRunning(c) && e.booted()
  return when {
    e.ksuLeftOut(c) -> if (e.isRunning(c) && !booted) Hint.NONE else Hint.LEFT  // 不是没装好：去重刷 init_boot 只会又开不了机
    !booted -> Hint.NONE
    e.ksuLoaded == true && e.ksuManager == null && !e.ksuManagerLate -> Hint.NO_MANAGER
    e.ksuLoaded == false && e.ksuManager != null -> Hint.NOT_ON
    else -> Hint.NONE
  }
}

/**
 * 装了管理器、KernelSU 没生效（init_boot 里没有，或没加载成；安全模式不影响它本身）：用 App 自带、按家族选好的 kernelsu.ko。
 * 家族用检测到的管理器的（装的是 Nova 管理器就用 Nova 的 .ko），认不出才用这里选的。
 */
@Composable
private fun ManagerHint(c: VmConfig, fam: Int, hint: Hint) {
  val e = engine
  when (hint) {
    Hint.LEFT -> {
      val again = rememberOff(true, c.id, AppState.tick) { e.recoveryWay(c) != null }  // 开着时点过「按原来的方式再试」的，就等重启了
      if (again) NoteCard(stringResource(R.string.system_root_left), stringResource(R.string.system_root_left_sub), recoveryRetry(c)) else NoteCard(stringResource(R.string.system_root_next))
    }
    Hint.NO_MANAGER -> NoteCard(stringResource(R.string.system_manager_none), null, stringResource(R.string.system_manager_apk) to { importApk() })
    Hint.NOT_ON -> {
      val mgr = e.ksuManager ?: ""
      val det = VmEngine.KSU_FAMILIES.indexOfFirst { f -> f[2].split(" ").contains(mgr) }
      val use = if (det >= 0) det else fam
      NoteCard(stringResource(R.string.system_root_off), familyName(use), stringResource(R.string.system_patch_restart) to { if (!e.ksuBusy) e.ksuOneClick(use) })
    }
    else -> {}
  }
}

/** 主按钮：开着装了管理器的 = 打开管理器；关着没装的 = 安装 Root */
@Composable
private fun RootMain(c: VmConfig, fam: Int, f: RootFacts) {
  val e = engine
  val running = e.isRunning(c)
  val w = Modifier.fillMaxWidth()
  Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
    if (running && e.booted() && e.ksuManager != null && !e.trialOn(c)) MainButton(stringResource(R.string.system_manager_open), { e.openManager(); AppState.goBackTo(Route.Screen(c.id)) }, w)
    else if (!running && f.ready && f.patched == null && f.canPatch.getOrElse(fam) { false })
      MainButton(stringResource(R.string.system_root_add), { e.ksuPatch(c, VmEngine.KSU_FAMILIES[fam][0]) { AppState.refresh() } }, w, enabled = e.job == null)
    NoteText(stringResource(R.string.system_root_note))
  }
}

/**
 * 常用的几样：版本、停用模块、修补、移除。
 * 关机时 App 自己改 init_boot（ksuPatch / ksuRestoreStock）；开机后用虚拟机里的管理器（ksuOneClick 等）。
 */
@Composable
private fun RootRows(c: VmConfig, fam: Int, f: RootFacts, onFam: (Int) -> Unit) {
  val e = engine
  val running = e.isRunning(c)
  val booted = running && e.booted()
  val patched = f.patched
  val fams = VmEngine.KSU_FAMILIES
  val names = fams.indices.map { familyName(it) }
  val idle = e.job == null
  val free = !e.ksuBusy
  val can = f.canPatch.getOrElse(fam) { false }
  val wait = if (running && !booted) stringResource(R.string.system_after_boot) else null
  GlassGroup {
    GlassRow(stringResource(R.string.system_version), value = names[fam], tile = Tile(Ic.Layers, TileColor.Blue), onClick = { pickOne(R.string.system_version, names, fam) { onFam(it) } })
    if (patched != null) GlassRow(stringResource(if (running) R.string.system_mods_off else R.string.system_mods_off_boot), tile = Tile(Ic.Puzzle, TileColor.Purple), onClick = { safeBootVm(c) })
    val bolt = Tile(Ic.Bolt, TileColor.Indigo)
    if (booted) GlassRow(stringResource(if (patched != null) R.string.system_repatch_restart else R.string.system_patch_restart), tile = bolt, enabled = free, onClick = { e.ksuOneClick(fam) })
    else if (running || patched != null || !f.ready || !can) GlassRow(  // 不然就是上面的「安装 Root」
      stringResource(if (patched != null) R.string.system_repatch else R.string.system_patch_boot), value = wait, tile = bolt, enabled = !running && can && idle, onClick = { e.ksuPatch(c, fams[fam][0]) { AppState.refresh() } },
    )
    if (booted || patched != null) GlassRow(
      stringResource(if (booted) R.string.system_unroot_restart else R.string.system_unroot), sub = stringResource(R.string.system_unroot_sub), value = wait, tile = Tile(Ic.Refresh, TileColor.Grey), enabled = if (booted) free else !running && idle,
      onClick = {
        AppState.confirm(Words.get(R.string.system_unroot_ask), Words.get(R.string.system_unroot_sub), Words.get(if (booted) R.string.system_unroot_go_restart else R.string.system_unroot_go)) {
          if (booted) e.ksuRestoreRunning() else e.ksuRestoreStock(c) { AppState.refresh() }
        }
      },
    )
  }
}

// ---------------- 手动安装 ----------------

@Composable
fun RootManualScreen(c: VmConfig) {
  val busy by remember { derivedStateOf { AppState.tick; engine.job != null } }
  SubPage(stringResource(R.string.system_manual), who = c.name) {
    if (busy) item("job") { LiveTick { JobCard() } }
    item("file") { LiveTick { ManualRows(c) } }
    item("vm-label") { LiveTick { GroupLabel(stringResource(R.string.system_in_vm), right = if (engine.isRunning(c) && engine.booted()) null else stringResource(R.string.system_after_boot)) } }
    item("vm") { LiveTick { InVmRows(c) } }
  }
}

@Composable
private fun ManualRows(c: VmConfig) {
  val e = engine
  val running = e.isRunning(c)
  GlassGroup {
    GlassRow(
      stringResource(R.string.system_ib_import), sub = if (running) stringResource(R.string.system_off_first) else stringResource(R.string.system_ib_import_sub), tile = Tile(Ic.Download, TileColor.Blue), enabled = !running && e.job == null, onClick = { importInitBoot(c) },
    )
    GlassRow(stringResource(R.string.system_ib_export), sub = stringResource(R.string.system_ib_export_sub), tile = Tile(Ic.Upload, TileColor.Green), onClick = { exportInitBoot(c) })
  }
}

/** 开机以后才能做的：装管理器、在管理器里自己修补 */
@Composable
private fun InVmRows(c: VmConfig) {
  val e = engine
  val booted = e.isRunning(c) && e.booted()
  val free = booted && !e.ksuBusy
  GlassGroup {
    GlassRow(stringResource(R.string.system_manager_add), sub = stringResource(R.string.system_manager_add_sub), tile = Tile(Ic.Apk, TileColor.Green), enabled = booted, onClick = { importApk() })
    GlassRow(stringResource(R.string.system_ib_copy), sub = "Download/KernelSU", tile = Tile(Ic.Folder, TileColor.Green), enabled = free, onClick = { e.ksuPrepare() })
    GlassRow(stringResource(R.string.system_ib_flash), sub = "Download/kernelsu_patched_*.img", tile = Tile(Ic.Chip, TileColor.Teal), enabled = free, onClick = { e.ksuFlashPatched() })
  }
}

private fun importInitBoot(c: VmConfig) {
  if (refuseModify(c)) return
  AppState.host.pick(arrayOf("*/*")) { uri ->
    if (refuseModify(c)) return@pick
    engine.runJob("导入 init_boot", {
      val max = BootLoader.INIT_BOOT_BYTES
      val b = store.ctx.contentResolver.openInputStream(uri).use { x ->
        // 边读边数：选成几个 GB 的文件时不能整个读进内存
        val o = java.io.ByteArrayOutputStream()
        val t = ByteArray(1 shl 16)
        while (true) {
          val n = x!!.read(t)
          if (n < 0) break
          o.write(t, 0, n)
          if (o.size() > max) throw Exception(Words.get(R.string.system_ib_big))
        }
        o.toByteArray()
      }
      if (b.size < 4096 || String(b, 0, 8, Charsets.ISO_8859_1) != "ANDROID!") throw Exception(Words.get(R.string.system_ib_kind))
      val ib = BootLoader.initBoot(c.dir)
      val tmp = File(c.dir, "init_boot.img.tmp")
      java.io.RandomAccessFile(tmp, "rw").use { f ->
        f.setLength(0)
        f.write(b)
        f.setLength(max)
      }
      try {
        BootLoader.cpioEntries(BootLoader.unpackRamdisk(BootLoader.ramdisk(tmp)))
      } catch (e: Throwable) {
        tmp.delete()
        throw Exception(Words.get(R.string.system_ib_broken))
      }
      if (!tmp.renameTo(ib)) throw Exception(Words.get(R.string.system_no_space_short))
      c.root = BootLoader.patchedFamily(c.dir) ?: VmConfig.ROOT_NONE
      c.save()
    }) { AppState.host.toast(Words.get(R.string.base_dot, Words.get(R.string.system_import_done), ksuState(c))) }
  }
}

private fun exportInitBoot(c: VmConfig) {
  val ib = BootLoader.initBoot(c.dir)
  if (!ib.exists()) {
    AppState.host.toast(Words.get(R.string.system_ib_none))
    return
  }
  if (Build.VERSION.SDK_INT < 29) {
    AppState.host.toast(Words.get(R.string.system_ib_old))
    return
  }
  engine.runJob("导出 init_boot", {
    val name = "init_boot-${c.id}-" + java.text.SimpleDateFormat("MMdd-HHmm", Locale.ROOT).format(java.util.Date()) + ".img"
    val v = ContentValues().apply {
      put(MediaStore.Downloads.DISPLAY_NAME, name)
      put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
    }
    val cr = store.ctx.contentResolver
    val uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) ?: throw Exception(Words.get(R.string.system_ib_save))
    // 只导出有内容的部分（分区文件后面是补齐的 0）
    val len = BootLoader.usedLength(ib)
    cr.openOutputStream(uri).use { o -> ib.inputStream().use { i -> copyN(i, o!!, len) } }
  }) { AppState.host.toast(Words.get(R.string.system_ib_saved)) }
}

private fun copyN(i: java.io.InputStream, o: java.io.OutputStream, n: Long) {
  val buf = ByteArray(1 shl 16)
  var left = n
  while (left > 0) {
    val r = i.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
    if (r < 0) break
    o.write(buf, 0, r)
    left -= r
  }
}
