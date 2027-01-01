package com.xycs.vmbench

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration

/**
 * 路由表：栈顶的 Route → 那一页的入口。各页的入口签名是固定的，页面自己的文件里只改入口里面的内容。
 * 平时只组合栈顶这一页，换页时两页（见 PageMove.kt 的 Pages）。
 */
@Composable
fun RouteHost(r: Route) = key(LocalConfiguration.current.locales.toLanguageTags()) {  // 换了语言整页重来：Words.get、Say.of 取的字才会跟着换
  when (r) {
    Route.Home -> HomeScreen()
    Route.Library -> LibraryScreen()
    Route.Lab -> LabScreen()
    Route.AppSettings -> AppSettingsScreen()
    Route.Welcome -> WelcomeScreen()
    Route.Preparing -> CreatingScreen()
    Route.NewSystem -> NewVmScreen()
    is Route.Detail -> withVm(r.id) { DetailScreen(it) }
    is Route.Screen -> withVm(r.id) { c ->
      // 正在自己试的随时会自己重启，进去做的事会丢：从哪儿来的都送回它的页面看进度
      if (remember(c.id) { engine.trialOn(c) }) LaunchedEffect(c.id) {
        pipPending = false
        AppState.reset(Route.Detail(c.id))
      } else VmScreenRoute(c)
    }
    is Route.VmSettings -> withVm(r.id) { VmSettingsScreen(it) }
    is Route.VmBackup -> withVm(r.id) { VmBackupScreen(it) }
    is Route.VmAdvanced -> withVm(r.id) { VmAdvancedScreen(it) }
    is Route.VmWifi -> withVm(r.id) { VmWifiScreen(it) }
    is Route.DeviceInfo -> withVm(r.id) { DeviceInfoScreen(it) }
    is Route.DeviceMore -> withVm(r.id) { DeviceMoreScreen(it) }
    is Route.Privacy -> withVm(r.id) { PrivacyScreen(it) }
    is Route.Usage -> withVm(r.id) { UsageScreen(it) }
    is Route.Ksu -> withVm(r.id) { RootScreen(it) }
    is Route.KsuManual -> withVm(r.id) { RootManualScreen(it) }
    is Route.Snapshots -> withVm(r.id) { SnapshotsScreen(it) }
    is Route.Adapt -> withVm(r.id) { AdaptScreen(it) }
    is Route.Transfer -> withVm(r.id) { TransferScreen(it) }
    is Route.GuestFiles -> withVm(r.id) { GuestFilesScreen(it) }
    is Route.SelfCheck -> withVm(r.id) { SelfCheckScreen(it) }
    is Route.CohostCheck -> withVm(r.id) { CohostCheckScreen(it) }
    is Route.GpuCheck -> withVm(r.id) { GpuCheckScreen(it) }
    is Route.KernelCheck -> withVm(r.id) { KernelCheckScreen(it) }
    is Route.DiskCheck -> withVm(r.id) { DiskCheckScreen(it) }
    is Route.Floating -> withVm(r.id) { FloatingScreen(it) }
    is Route.Log -> withVm(r.id) { LogsScreen(it) }
    is Route.Trouble -> withVm(r.id) { TroubleScreen(it) }
    is Route.LogFile -> withVm(r.id) { LogFileScreen(it, r.path) }
    Route.Import -> ImportScreen()
    Route.DownloadSystem -> DownloadSystemScreen()
    is Route.SystemInfo -> SystemInfoScreen(r.id)
    is Route.SystemHere -> SystemHereScreen(r.id)
    Route.ImportBackup -> ImportBackupScreen()
    Route.Storage -> StorageScreen()
    Route.Developer -> DeveloperScreen()
    is Route.DevGroup -> DevGroupScreen(r.part)
    is Route.DevMore -> DevMoreScreen(r.sub)
    Route.Bench -> BenchScreen()
    Route.KPerf -> KPerfScreen()
    Route.Gap -> GapScreen()
    Route.SlideTest -> SlideTestScreen()
    Route.Help -> HelpScreen()
    Route.MoreSettings -> MoreSettingsScreen()
    Route.About -> AboutScreen()
    Route.Licenses -> LicensesScreen()
    Route.ThirdParty -> ThirdPartyScreen()
    is Route.LicenseText -> LicenseTextScreen(r.file)
    Route.Language -> LanguageScreen()
    Route.RemoteLab -> RemoteLabScreen()
    Route.RemoteLabSecrets -> RemoteLabSecretsScreen()
  }
}
