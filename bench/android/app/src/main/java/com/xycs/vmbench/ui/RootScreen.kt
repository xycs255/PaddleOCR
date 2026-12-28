package com.xycs.vmbench

import android.content.ContentValues
import android.os.Build
import android.provider.MediaStore
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.io.File
import java.util.Locale
import kotlinx.coroutines.withContext

// 这台的 Root（KernelSU，样子按 v147 样稿的组件）：现在怎么样、装上 / 打开管理器、修补和还原、别的办法。
// 哪些应用能用 Root、装了哪些模块，引擎读不到（要进虚拟机里才有），所以只写去哪看，不编数据。

/** 后台读出来的 init_boot 事实：改过没有（哪一家）、两家的修补文件带没带 */
private data class RootFacts(val ready: Boolean, val patched: String?, val canPatch: List<Boolean>)

@Composable
fun RootScreen(c: VmConfig) {
  var fam by remember { mutableIntStateOf(if (c.root == VmConfig.ROOT_NOVA) 1 else 0) }
  // 这些变了就重新读 init_boot（修补 / 还原做完、开机、关机）：只在值变了才让读它的地方重画
  val busyKey by remember(c.id) {
    derivedStateOf { AppState.tick; ksuKey(c) }
  }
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
  AppPage(header = { BackHeader("Root", sub = "用 KernelSU，装在 init_boot 里", who = c.name) }) {
    item("status") { RootStatus(c, facts) }
    item("job") { JobCard(Modifier.padding(top = 12.dp)) }
    item("manager") { ManagerHint(c, fam) }
    item("main") { RootMain(c, fam, facts) }
    item("ops") { RootRows(c, fam, facts) { fam = it } }
    item("more") { RootMore(c) }
    item("tip") { RootTips(c) }
  }
}

/** 现在怎么样：状态字 + 一句话，下面是读得到的几样。自己读 tick */
@Composable
private fun RootStatus(c: VmConfig, f: RootFacts) {
  val p = LocalPal.current
  AppState.tick
  val e = engine
  val running = e.isRunning(c)
  val booted = running && e.booted()
  val loaded = e.ksuLoaded
  val patched = f.patched
  val (word, good, sub) = when {
    booted && e.ksuSafeActive() -> Triple("安全模式", false, "这次开机停用了所有模块，以后开机也停着，要用哪个到管理器里重新打开。Root 照常可用")
    booted && loaded == true -> Triple("工作中", true, "开机就是 root")
    booted && loaded == false && e.ksuLeftOut(c) -> Triple("这次没带", false, "自动恢复：原来的方式开不到桌面，这次没带 KernelSU。init_boot 没动")
    booted && loaded == false -> Triple("未生效", false, "开机后没找到 KernelSU：init_boot 里没有它，或者它没加载成")
    booted -> Triple("检测中", false, "等虚拟机里的检测结果…")
    !f.ready -> Triple("检测中", false, "正在看 init_boot…")
    patched != null && e.ksuLeftOut(c) -> Triple("已安装", false, if (running) "自动恢复：这次开机没带它" else "自动恢复：原来的方式开不到桌面，下次开机不带它")
    patched != null -> Triple("已安装", true, "开机就加载 ${VmStore.rootName(patched)}")
    else -> Triple("没装", false, "init_boot 是原版，不加载 KernelSU")
  }
  val manager = if (!booted) "开机后才能查" else if (e.ksuManager != null) "已装" else if (e.ksuManagerLate) "检测中" else "没装"
  val kernel = kernelShort() ?: "—"
  Column {
    Row(Modifier.padding(horizontal = Dim.Edge).padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(Dim.IconGap)) {
      AppIcon(if (good) Ic.ShieldCheck else Ic.Key, null, if (good) p.green else p.ink, 28.dp, Modifier.height(lineHeight(Ty.PhoneName, 28.dp)))
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Txt(word, Ty.PhoneName, if (good) p.green else p.ink, Modifier.semantics { heading(); liveRegion = LiveRegionMode.Polite })
        Txt(sub, Ty.Body, p.grey)
      }
    }
    ListGroup(Modifier.padding(top = 8.dp)) {
      ListRow("init_boot", value = if (patched != null) "已修补，${VmStore.rootName(patched)}" else if (f.ready) "原版" else "—", icon = Ic.Chip)
      // 管理器是不是装在虚拟机里：只有开机后能查
      ListRow("管理器", value = manager, icon = Ic.Apk)
      ListRow("内核", "kernelsu.ko 随 App 带着，和这个内核配套编译", value = kernel, icon = Ic.Terminal, divider = false)
    }
  }
}

/**
 * 开机后的两种管理器提示：
 * 1 KernelSU 已生效但虚拟机里没装管理器：提示怎么装（已经生效，不提刷 init_boot）；
 * 2 管理器已装但 KernelSU 没生效（init_boot 里没有，或没加载成；安全模式不影响它本身）：主推 App 的按钮（用 App 自带、按家族选好的 kernelsu.ko，云端验证过的路径）；
 *   管理器自己的「安装 → 直接安装」只写成「可以试，没验证过」（它按 KMI 匹配 LKM，这个内核版本串没有小版本号，匹配得上没人看过；界面叫法也没在手机上核对过）。
 * 自动恢复这次没带 KernelSU 的先说这个，上面两种都不提。
 * 按钮和文字用检测到的管理器所属的家族（装的是 Nova 管理器就用 Nova 的 .ko），认不出才用这里选的家族。
 */
@Composable
private fun ManagerHint(c: VmConfig, fam: Int) {
  AppState.tick
  val e = engine
  if (e.ksuLeftOut(c)) {  // 不是没装好：去重刷 init_boot 只会又开不了机
    val running = e.isRunning(c)
    if (running && !e.booted()) return
    val again = rememberOff(true, c.id, AppState.tick) { e.recoveryWay(c) != null }  // 开着时点过「按原来的方式再试」的，就等重启了
    Callout(
      if (!again) "自动恢复：这次没带 KernelSU，下次开机按原来的方式带上"
      else (if (running) "自动恢复：原来的方式开不到桌面，这次没带 KernelSU。" else "自动恢复：原来的方式开不到桌面，下次开机不带 KernelSU。") + "不用重刷 init_boot。模块装坏了的，用下面的「停用模块再开」",
      Tone.Neutral, Ic.Info, CalloutStyle.Box, action = if (again) recoveryRetry(c) else null, modifier = Modifier.padding(top = 12.dp),
    )
    return
  }
  if (!(e.isRunning(c) && e.booted())) return
  if (e.ksuLoaded == true && e.ksuManager == null && !e.ksuManagerLate)
    Callout(
      "虚拟机里还没装管理器：先在你的手机上下载管理器的 APK，再用「装应用」装进去",
      Tone.Neutral, Ic.Info, CalloutStyle.Box, action = "装应用" to { importApk() }, modifier = Modifier.padding(top = 12.dp),
    )
  else if (e.ksuLoaded == false && e.ksuManager != null) {
    val mgr = e.ksuManager ?: ""
    val det = VmEngine.KSU_FAMILIES.indexOfFirst { f -> f[2].split(" ").contains(mgr) }
    val use = if (det >= 0) det else fam
    val who = if (det >= 0) "检测到装的是 ${VmEngine.KSU_FAMILIES[det][1]} 的管理器" else "没认出装的是哪家的管理器，按这里选的家族（${VmEngine.KSU_FAMILIES[fam][1]}）"
    val free = !e.ksuBusy
    AppCard(Modifier.padding(top = 12.dp)) {
      Txt("管理器装了，KernelSU 还没生效", Ty.Note)
      Txt(
        "$who。用 App 自带的 ${VmEngine.KSU_FAMILIES[use][1]} kernelsu.ko 修补并刷入 init_boot，然后重启虚拟机。管理器里自己的「安装 → 直接安装」也可以试，但没验证过。",
        Ty.Body, LocalPal.current.grey, Modifier.padding(top = 4.dp, bottom = 12.dp),
      )
      PillButton("用管理器修补并刷入", { e.ksuOneClick(use) }, Modifier.fillMaxWidth(), PillKind.Secondary, enabled = free)
    }
  }
}

/** 主按钮：开着装了管理器的 = 打开管理器；关着没装的 = 装上 Root。别的时候没有 */
@Composable
private fun RootMain(c: VmConfig, fam: Int, f: RootFacts) {
  AppState.tick
  val e = engine
  val running = e.isRunning(c)
  val m = Modifier.fillMaxWidth().padding(horizontal = Dim.Edge).padding(top = 16.dp)
  when {
    running && e.booted() && e.ksuManager != null && !e.trialOn(c) -> PillButton("打开管理器", { e.openManager(); AppState.goBackTo(Route.Screen(c.id)) }, m)
    !running && f.ready && f.patched == null && f.canPatch.getOrElse(fam) { false } -> Column {
      PillButton("装上 Root", { e.ksuPatch(c, VmEngine.KSU_FAMILIES[fam][0]) { AppState.refresh() } }, m, enabled = e.job == null)
      Txt("把${VmEngine.KSU_FAMILIES[fam][1]} 修补进 init_boot，下次开机加载。随时能还原。", Ty.Small, LocalPal.current.grey, Modifier.padding(horizontal = Dim.Edge).padding(top = 8.dp))
    }
  }
}

/**
 * 常用的几样：家族、修补、停用模块再开、导出、还原。
 * 关机时 App 自己改 init_boot（ksuPatch / ksuRestoreStock / 导入）；开机后用虚拟机里的管理器（ksuOneClick 等）。
 */
@Composable
private fun RootRows(c: VmConfig, fam: Int, f: RootFacts, onFam: (Int) -> Unit) {
  AppState.tick
  val e = engine
  val running = e.isRunning(c)
  val booted = running && e.booted()
  val patched = f.patched
  val fams = VmEngine.KSU_FAMILIES
  val idle = e.job == null
  val free = !e.ksuBusy
  ListGroup(Modifier.padding(top = 12.dp)) {
    ListRow(
      "家族", "管理器要配同一家的", value = fams[fam][1], icon = Ic.Layers, chevron = true,
      onClick = { AppState.choose("家族", fams.map { it[1] }, fam) { onFam(it) } },
    )
    if (booted) ListRow(
      "修补并刷入，然后重启", "用虚拟机里${fams[fam][1]} 管理器自带的 ksud", icon = Ic.Bolt, chevron = true, enabled = free, onClick = { e.ksuOneClick(fam) },
    ) else if (running || patched != null || !f.ready || !f.canPatch.getOrElse(fam) { false }) ListRow(  // 不然就是上面的「装上 Root」
      if (patched != null) "重新修补 init_boot" else "修补 init_boot", if (running) null else "把${fams[fam][1]} 装进 init_boot，下次开机加载",
      value = if (running) "开机完成后" else null, icon = Ic.Bolt, chevron = true, enabled = !running && f.canPatch.getOrElse(fam) { false } && idle,
      onClick = { e.ksuPatch(c, fams[fam][0]) { AppState.refresh() } },
    )
    if (patched != null) ListRow(
      if (running) "停用模块，然后重启" else "停用模块再开", "模块装坏了开不了机时用。模块以后也停着，到管理器里逐个打开；KernelSU 和 root 照常可用",
      icon = Ic.Puzzle, chevron = true, onClick = { safeBootVm(c) },
    )
    ListRow("导出 init_boot", "存到你手机的 Download", icon = Ic.Upload, chevron = true, onClick = { exportInitBoot(c) })
    if (booted) ListRow(
      "还原原版，然后重启", "把原厂 init_boot 刷回去", icon = Ic.Refresh, chevron = true, danger = true, enabled = free, divider = false,
      onClick = { AppState.confirm("还原原版 init_boot 并重启？", "以后开机不加载 KernelSU；模块和设置还在这台里。", "还原") { e.ksuRestoreRunning() } },
    ) else ListRow(
      "还原原版", value = if (running) "开机完成后" else if (patched == null) "已经是原版" else "去掉 KernelSU", icon = Ic.Refresh, chevron = true, danger = true, divider = false,
      enabled = !running && patched != null && idle,
      onClick = {
        AppState.confirm("还原原版 init_boot？", "下次开机不加载 KernelSU；模块和设置还在这台里。", "还原") { e.ksuRestoreStock(c) { AppState.refresh() } }
      },
    )
  }
}

/** 别的修补方式：导入改好的 init_boot、在管理器里自己修补 */
@Composable
private fun RootMore(c: VmConfig) {
  AppState.tick
  val e = engine
  val running = e.isRunning(c)
  val booted = running && e.booted()
  val idle = e.job == null
  val free = !e.ksuBusy
  val late = if (!booted) "开机后可用" else null
  Column {
    SectionTitle("别的办法")
    ListGroup {
      ListRow(
        "导入 init_boot", "用别处修补好的 init_boot.img", value = if (running) "先关机" else null, icon = Ic.Download, chevron = true, enabled = !running && idle,
        onClick = { importInitBoot(c) },
      )
      ListRow("装管理器", "把你手机上的管理器 APK 装进去", value = late, icon = Ic.Apk, chevron = true, enabled = booted, onClick = { importApk() })
      ListRow(
        "把文件放进虚拟机", "kernelsu.ko 和原厂 init_boot.img 放到 Download/KernelSU，在管理器里自己修补", value = late, icon = Ic.Folder, chevron = true,
        enabled = booted && free, onClick = { e.ksuPrepare() },
      )
      ListRow(
        "刷入修补好的镜像", "刷 Download 里最新的 kernelsu_patched_*.img，然后重启", value = late, icon = Ic.Send, chevron = true, divider = false,
        enabled = booted && free, onClick = { e.ksuFlashPatched() },
      )
    }
  }
}

@Composable
private fun RootTips(c: VmConfig) {
  val running by remember(c.id) { derivedStateOf { AppState.tick; engine.isRunning(c) } }
  Consequence(
    "哪些应用能用 Root、装了哪些模块", "在虚拟机里的管理器里看和改，这里读不到。模块改了要重启虚拟机才生效。\n" +
      if (running) "开着时修补要在虚拟机里用管理器做；还原到原版、导入改好的可以先关机，App 自己改 init_boot，不用进虚拟机。" else "模块和授权存在这台的数据里，恢复出厂会清掉。",
    icon = Ic.Info, modifier = Modifier.padding(horizontal = Dim.Edge).padding(top = 20.dp),
  )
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
          if (o.size() > max) throw Exception("这个文件超过 ${max shr 20} MB，不像 init_boot（一般是 8 MB），是不是选成了 boot.img")
        }
        o.toByteArray()
      }
      if (b.size < 4096 || String(b, 0, 8, Charsets.ISO_8859_1) != "ANDROID!") throw Exception("不是安卓 boot 镜像")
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
        throw Exception("这个 init_boot 是坏的，没有换")
      }
      if (!tmp.renameTo(ib)) throw Exception("换不了文件")
      c.root = BootLoader.patchedFamily(c.dir) ?: VmConfig.ROOT_NONE
      c.save()
    }) { AppState.host.toast("已导入：${ksuState(c)}") }
  }
}

private fun exportInitBoot(c: VmConfig) {
  val ib = BootLoader.initBoot(c.dir)
  if (!ib.exists()) {
    AppState.host.toast("这台还没有 init_boot（第一次开机时建）")
    return
  }
  if (Build.VERSION.SDK_INT < 29) {
    AppState.host.toast("安卓 10 以下不支持")
    return
  }
  engine.runJob("导出 init_boot", {
    val name = "init_boot-${c.id}-" + java.text.SimpleDateFormat("MMdd-HHmm", Locale.ROOT).format(java.util.Date()) + ".img"
    val v = ContentValues().apply {
      put(MediaStore.Downloads.DISPLAY_NAME, name)
      put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
    }
    val cr = store.ctx.contentResolver
    val uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) ?: throw Exception("Download 不让写")
    // 只导出有内容的部分（分区文件后面是补齐的 0）
    val len = BootLoader.usedLength(ib)
    cr.openOutputStream(uri).use { o -> ib.inputStream().use { i -> copyN(i, o!!, len) } }
  }) { AppState.host.toast("已存到 Download") }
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
