package com.xycs.vmbench

import android.content.ContentValues
import android.os.Build
import android.provider.MediaStore
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// 这台的 Root（S15，KernelSU）：状态、操作、更多修补方式。
// 超级用户列表 / 模块列表 / KPM 引擎读不到（要进虚拟机里才有），所以只放「以后」的占位，不编数据，也不放假的 App 和模块。
// 旧页面（KsuPage）的每个动作都还在：主操作区 + 「更多修补方式」折叠组 + 顶栏「更多操作」。

/** 后台读出来的 init_boot 事实：改过没有（哪一家）、两家的修补文件带没带 */
private class RootFacts(val ready: Boolean, val patched: String?, val canPatch: List<Boolean>)

@Composable
fun RootScreen(c: VmConfig) {
  var fam by remember { mutableIntStateOf(if (c.root == VmConfig.ROOT_NOVA) 1 else 0) }
  var more by remember { mutableStateOf(false) }
  // 这些变了就重新读 init_boot（修补 / 还原做完、开机、关机）：只在值变了才让读它的地方重画
  val busyKey by remember(c.id) {
    derivedStateOf { AppState.tick; "${engine.job}|${engine.ksuBusy}|${engine.isRunning(c)}|${engine.booted()}" }
  }
  val running by remember(c.id) { derivedStateOf { AppState.tick; engine.isRunning(c) } }
  // 读 init_boot（要解开 ramdisk）放后台，不卡界面
  val facts by produceState(RootFacts(false, null, emptyList()), c.id, busyKey) {
    value = RootFacts(false, null, emptyList())  // 先清掉旧结果，免得修补 / 还原刚做完时还显示上一个状态
    value = withContext(Dispatchers.IO) {
      val patched = try {
        BootLoader.patchedFamily(c.dir)
      } catch (e: Throwable) {  // 读不了就当原版
        null
      }
      RootFacts(true, patched, VmEngine.KSU_FAMILIES.map { BootLoader.canPatch(store.ctx, it[0]) })
    }
  }
  AppPage(header = {
    BackHeader(c.name, trailing = {
      CircleIconButton(Ic.MoreV, "更多操作", {
        AppState.choose("更多操作", listOf("导入管理器 APK", "导出 init_boot"), -1) { i ->
          if (i == 0) importApk() else exportInitBoot(c)
        }
      })
    })
  }) {
    item("tabs") { VmTabs(c, VmTab.Root) }
    item("status") { StatusCard(c, facts) }
    item("manager") { ManagerHint(c, fam) }

    // 超级用户 / 模块 / KPM：读不到，先放「—」
    item("counters") {
      Row(Modifier.padding(horizontal = Dim.Gutter).padding(top = 10.dp).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        MiniCounter("超级用户", Modifier.weight(1f))
        MiniCounter("模块", Modifier.weight(1f))
        MiniCounter("KPM", Modifier.weight(1f))
      }
    }
    item("su") {
      SoonHeader("超级用户", "现在可在管理器里改")
      ListGroup {
        ListRow(
          "这里还看不到哪些 App 在用 root", "授权的 App 现在请在 KernelSU 管理器里看和改",
          leading = { IconTile(Ic.ShieldCheck, Tone.Neutral, 38.dp, 12.dp) }, minHeight = 64.dp, divider = false,
        )
      }
    }
    item("mod") {
      SoonHeader("模块", "改了重启生效")
      ListGroup {
        ListRow(
          "这里还看不到装了哪些模块", "模块现在请在管理器里装、开、关",
          leading = { IconTile(Ic.HexBox, Tone.Neutral, 38.dp, 12.dp) }, minHeight = 64.dp, divider = false,
        )
      }
    }

    item("ops-label") { SectionLabel("操作") }
    item("ops") { OpsGroup(c, fam, facts, { fam = it }, more) { more = it } }

    item("safe") {
      Callout(
        "模块装坏了开不了机？用 KernelSU 安全模式开一次：所有模块停用，修好后到管理器里逐个重新打开。KernelSU 本身和 root 照常可用",
        Tone.Warn, Ic.Info, CalloutStyle.NoteCard, highlight = "KernelSU 安全模式",
        action = if (facts.patched != null) (if (running) "重启进安全模式" else "安全模式开机") to { safeBootVm(c) } else null,
        modifier = Modifier.padding(top = 12.dp),
      )
    }
    item("tip") { TipText(c) }
  }
}

/** 状态卡：盾牌 + KernelSU + 状态字；下面三块信息（家族 / 内核 / 管理器）。自己读 tick */
@Composable
private fun StatusCard(c: VmConfig, f: RootFacts) {
  val p = LocalPal.current
  AppState.tick
  val e = engine
  val running = e.isRunning(c)
  val booted = running && e.booted()
  val loaded = e.ksuLoaded
  val mgr = e.ksuManager
  val patched = f.patched
  val (word, tone, sub) = when {
    booted && e.ksuSafeActive() -> Triple("安全模式", Tone.Warn, "这次开机停用了所有模块，以后开机也停着，要用哪个到管理器里重新打开。root 照常可用")
    booted && loaded == true -> Triple("工作中", Tone.Success, "开机就是 root")
    booted && loaded == false -> Triple("未生效", Tone.Warn, "开机后没找到 KernelSU：init_boot 里没有它，或者它没加载成。装好管理器后可点下方提示里的按钮刷入")
    booted -> Triple("检测中", Tone.Neutral, "等虚拟机里的检测结果……")
    !f.ready -> Triple("检测中", Tone.Neutral, "正在看 init_boot……")
    patched != null -> Triple("已安装", Tone.Success, "开机就加载 ${VmStore.rootName(patched)}")
    else -> Triple("未安装", Tone.Neutral, "init_boot 是原版，不加载 KernelSU")
  }
  AppCard(modifier = Modifier.padding(top = 10.dp), radius = Dim.R32, padding = PaddingValues(20.dp)) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      IconTile(if (tone == Tone.Success) Ic.ShieldCheck else Ic.Shield, tone, 56.dp, 18.dp)
      Spacer(Modifier.width(16.dp))
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          T("KernelSU", 20, p.text, FontWeight.Bold, ls = -0.2f, lineHeight = 26)
          Spacer(Modifier.width(8.dp))
          T(word, 20, tone.fg(p), FontWeight.Bold, ls = -0.2f, lineHeight = 26, maxLines = 1)
        }
        T(sub, 12, p.text2, lineHeight = 17)
      }
    }
    Spacer(Modifier.height(16.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      InfoChip("家族", if (patched != null) VmStore.rootName(patched) else "—", Modifier.weight(1.4f))
      InfoChip("内核", kernelShort() ?: "—", Modifier.weight(1.3f), mono = true, weight = FontWeight.Medium)
      // 管理器是不是装在虚拟机里：只有开机后能查
      when {
        !booted -> InfoChip("管理器", "—", Modifier.weight(0.8f), color = p.text3)
        mgr != null -> InfoChip("管理器", "已装", Modifier.weight(0.8f), color = p.success)
        else -> InfoChip("管理器", "没装", Modifier.weight(0.8f), color = p.text2)
      }
    }
    T(
      if (patched != null) "init_boot：已修补（${VmStore.rootName(patched)}）· kernelsu.ko 随 App 带着，和这个内核配套编译"
      else if (f.ready) "init_boot：原版 · kernelsu.ko 随 App 带着，和这个内核配套编译"
      else "kernelsu.ko 随 App 带着，和这个内核配套编译",
      12, p.text3, lineHeight = 17, modifier = Modifier.padding(top = 12.dp),
    )
  }
}

/**
 * 开机后的两种管理器提示：
 * 1 KernelSU 已生效但虚拟机里没装管理器：提示怎么装（已经生效，不提刷 init_boot）；
 * 2 管理器已装但 KernelSU 没生效（init_boot 里没有，或没加载成；安全模式不影响它本身）：主推 App 的按钮（用 App 自带、按家族选好的 kernelsu.ko，云端验证过的路径）；
 *   管理器自己的「安装 → 直接安装」只写成「可以试，没验证过」（它按 KMI 匹配 LKM，这个内核版本串没有小版本号，匹配得上没人看过；界面叫法也没在手机上核对过）。
 * 按钮和文字用检测到的管理器所属的家族（装的是 Nova 管理器就用 Nova 的 .ko），认不出才用这里选的家族。
 */
@Composable
private fun ManagerHint(c: VmConfig, fam: Int) {
  AppState.tick
  val e = engine
  if (!(e.isRunning(c) && e.booted())) return
  if (e.ksuLoaded == true && e.ksuManager == null)
    Callout(
      "虚拟机里还没装管理器 App：先在手机上下载管理器 APK，再用「导入 APK」装进去",
      Tone.Warn, Ic.Info, CalloutStyle.Box, action = "导入 APK" to { importApk() }, modifier = Modifier.padding(top = 10.dp),
    )
  else if (e.ksuLoaded == false && e.ksuManager != null) {
    val mgr = e.ksuManager ?: ""
    val det = VmEngine.KSU_FAMILIES.indexOfFirst { f -> f[2].split(" ").contains(mgr) }
    val use = if (det >= 0) det else fam
    val who = if (det >= 0) "检测到装的是 ${VmEngine.KSU_FAMILIES[det][1]} 的管理器" else "没认出装的是哪家的管理器，按这里选的家族（${VmEngine.KSU_FAMILIES[fam][1]}）"
    Callout(
      "管理器已装（$who），但 KernelSU 还没生效。点右边的按钮：用 App 自带的 ${VmEngine.KSU_FAMILIES[use][1]} kernelsu.ko 修补并刷入 init_boot，然后重启虚拟机。"
        + "管理器里自己的「安装 → 直接安装」也可以试，但没验证过",
      Tone.Accent, Ic.Info, CalloutStyle.Box, action = "用管理器修补并刷入" to { e.ksuOneClick(use) }, modifier = Modifier.padding(top = 10.dp),
    )
  }
}

@Composable
private fun InfoChip(label: String, value: String, modifier: Modifier, color: Color = LocalPal.current.text, mono: Boolean = false, weight: FontWeight = FontWeight.SemiBold) {
  val p = LocalPal.current
  Column(
    modifier.clip(RoundedCornerShape(Dim.R16)).background(p.card2).padding(horizontal = 12.dp, vertical = 10.dp),
    verticalArrangement = Arrangement.spacedBy(2.dp),
  ) {
    T(label, 11, p.text2, maxLines = 1)
    T(value, 13, color, weight, mono = mono, maxLines = 1)
  }
}

/** 计数块：读不到，数字是「—」，旁边挂「以后」 */
@Composable
private fun MiniCounter(label: String, modifier: Modifier) {
  val p = LocalPal.current
  Column(
    modifier.clip(RoundedCornerShape(Dim.R22)).background(p.card).padding(horizontal = 12.dp, vertical = 14.dp),
    verticalArrangement = Arrangement.spacedBy(6.dp),
  ) {
    Row(Modifier.height(20.dp), verticalAlignment = Alignment.CenterVertically) {
      T(label, 12, p.text2, maxLines = 1, modifier = Modifier.weight(1f, fill = false))
      Spacer(Modifier.width(4.dp))
      Badge("以后", height = 16.dp)
    }
    T("—", 26, p.text3, FontWeight.Medium, mono = true, maxLines = 1, lineHeight = 32)
  }
}

/** 小标题 + 「以后」徽章 + 右边的小字 */
@Composable
private fun SoonHeader(title: String, hint: String) {
  val p = LocalPal.current
  Row(Modifier.fillMaxWidth().padding(start = Dim.TextGutter, end = Dim.TextGutter, top = 22.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
    T(title, 13, p.text2, FontWeight.Medium, maxLines = 1)
    Spacer(Modifier.width(8.dp))
    Badge("以后")
    Spacer(Modifier.weight(1f))
    T(hint, 12, p.text3, maxLines = 1)
  }
}

/** 页脚小字：什么时候能改、模块设置存在哪（旧页面的说明） */
@Composable
private fun TipText(c: VmConfig) {
  val p = LocalPal.current
  AppState.tick
  val running = engine.isRunning(c)
  T(
    if (running) "开着时修补要在虚拟机里用管理器做；一键修补、还原、导入要先关机（关机时 App 自己改 init_boot，不用进虚拟机）。"
    else "KernelSU 的模块、超级用户设置存在这台的 /data 里。",
    12, p.text3, lineHeight = 18, modifier = Modifier.padding(horizontal = Dim.TextGutter, vertical = 12.dp),
  )
}

/**
 * 操作区：打开管理器 / 家族 / 修补 / 导出 / 还原；下面折叠一组「更多修补方式」。
 * 开关逻辑照旧页面：关机时 App 自己改 init_boot（ksuPatch / ksuRestoreStock / 导入）；开机后用虚拟机里的管理器（ksuOneClick 等）。
 */
@Composable
private fun OpsGroup(c: VmConfig, fam: Int, f: RootFacts, onFam: (Int) -> Unit, more: Boolean, onMore: (Boolean) -> Unit) {
  val p = LocalPal.current
  AppState.tick
  val e = engine
  val running = e.isRunning(c)
  val booted = running && e.booted()
  val patched = f.patched
  val fams = VmEngine.KSU_FAMILIES
  val famKey = fams[fam][0]
  val famName = fams[fam][1]
  val canOpen = booted && e.ksuManager != null
  val idle = e.job == null
  ListGroup {
    PillButton(
      "打开管理器", { e.openManager(); AppState.go(Route.Screen(c.id)) },
      Modifier.padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 6.dp).fillMaxWidth(),
      icon = Ic.ExternalLink, enabled = canOpen,
    )
    if (!canOpen) T(
      if (!booted) "开机完成后才能打开管理器" else "虚拟机里还没装管理器：用下面「更多修补方式」里的「导入管理器 APK」装",
      12, p.text3, lineHeight = 17, modifier = Modifier.padding(start = 18.dp, end = 18.dp, bottom = 8.dp),
    )

    ListRow(
      "家族", "修补时用哪一家的 kernelsu.ko；管理器要配同一家的", value = famName, chevron = true,
      onClick = { AppState.choose("家族", fams.map { it[1] }, fam) { onFam(it) } },
    )

    // 修补：关机 = App 自己修补；开机后 = 用虚拟机里管理器自带的 ksud 修补并刷入（然后重启）
    if (booted) ListRow(
      "用管理器修补并刷入", "虚拟机里的 $famName 管理器自带的 ksud 修补，然后重启",
      enabled = !e.ksuBusy, onClick = { e.ksuOneClick(fam) },
    ) else ListRow(
      "修补 init_boot",
      if (running) null else "把 $famName 装进 init_boot，下次开机加载",
      value = if (running) "开机完成后" else null,
      enabled = !running && f.canPatch.getOrElse(fam) { false } && idle,
      onClick = { e.ksuPatch(c, famKey) { AppState.refresh() } },
    )

    ListRow(
      "导出 init_boot", "存到手机的 Download",
      trailing = { AppIcon(Ic.Download, null, p.text2, 18.dp) }, onClick = { exportInitBoot(c) },
    )

    // 还原原版：关机 = App 自己换回原厂；开机后 = 刷回原厂并重启
    if (booted) ListRow(
      "还原原版（重启）", "把原厂 init_boot 刷回去", danger = true, enabled = !e.ksuBusy,
      onClick = { AppState.confirm("还原原版 init_boot 并重启？", null, "还原") { e.ksuRestoreRunning() } },
    ) else ListRow(
      "还原原版", value = if (running) "开机完成后" else "去掉 KernelSU", danger = true,
      enabled = !running && patched != null && idle,
      onClick = {
        AppState.confirm("还原原版 init_boot？", "下次开机不加载 KernelSU；/data 里的模块和设置还在。", "还原") {
          e.ksuRestoreStock(c) { AppState.refresh() }
        }
      },
    )

    // 更多修补方式（折叠）：旧页面里其余的动作都在这里
    ListRow(
      "更多修补方式", "导入 init_boot、把文件放进虚拟机、刷入修补好的镜像、导入管理器 APK",
      trailing = { AppIcon(if (more) Ic.Up else Ic.Down, if (more) "收起" else "展开", p.text3, 18.dp) },
      divider = more, onClick = { onMore(!more) },
    )
    if (more) {
      ListRow(
        "导入 init_boot", "用别处修补好的 init_boot.img（关机时）",
        value = if (running) "关机后可用" else null, enabled = !running && idle, onClick = { importInitBoot(c) },
      )
      ListRow(
        "把文件放进虚拟机", "kernelsu.ko 和原厂 init_boot.img → Download/KernelSU（在管理器里自己修补）",
        value = if (!booted) "开机后可用" else null, enabled = booted && !e.ksuBusy, onClick = { e.ksuPrepare() },
      )
      ListRow(
        "刷入修补好的镜像", "刷 Download 里最新的 kernelsu_patched_*.img，然后重启",
        value = if (!booted) "开机后可用" else null, enabled = booted && !e.ksuBusy, onClick = { e.ksuFlashPatched() },
      )
      ListRow(
        "导入管理器 APK", "手机上的 APK 装进虚拟机",
        value = if (!booted) "开机后可用" else null, enabled = booted, divider = false, onClick = { importApk() },
      )
    }
  }
}

private fun importInitBoot(c: VmConfig) {
  AppState.host.pick(arrayOf("*/*")) { uri ->
    engine.runJob("导入 init_boot", {
      val b = store.ctx.contentResolver.openInputStream(uri).use { it!!.readBytes() }
      if (b.size < 4096 || String(b, 0, 8, Charsets.ISO_8859_1) != "ANDROID!") throw Exception("不是安卓 boot 镜像")
      val ib = BootLoader.initBoot(c.dir)
      val tmp = File(c.dir, "init_boot.img.tmp")
      java.io.RandomAccessFile(tmp, "rw").use { f ->
        f.setLength(0)
        f.write(b)
        f.setLength(maxOf(b.size.toLong(), 32L shl 20))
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
