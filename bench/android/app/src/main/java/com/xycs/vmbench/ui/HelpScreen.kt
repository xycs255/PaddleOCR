package com.xycs.vmbench

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

// 使用说明（设置 → 更多）：一段一张卡，写的都是现在界面上真有的东西，改了按钮名字这里也要改。

private val HELP_ITEMS = listOf(
  "开始" to "第一次打开点「一键创建」：从 Google 官方下载 Android 14 模拟器镜像（705 MB），拆包后约 1.5 GB，然后建一台虚拟手机并开机。第一次开机 2–4 分钟。下载时可以离开：断了会自己重试，下好后回首页点「继续创建」。",
  "停用子进程限制" to "开发者选项里打开「停用子进程限制」（Disable child process restrictions）。虚拟机里每个进程在手机上都是这个 App 的子进程，安卓默认超过 32 个就杀。",
  "多台虚拟手机" to "可以建很多台（各自的 /data、设置、KernelSU 都分开），同一时间只开一台；想开另一台，点它的「关掉…并开这台」，前一台会先正常关机。「复制一台」连装好的 App 和数据一起复制。",
  "画面" to "「进入画面」后：点右边缘的小把手，展开的竖条里是收起、返回、主页、多任务和工具（截图、录屏、传文件、电源键、音量、关机都在工具里）。手机的返回手势 = 虚拟机的返回，退出画面点「收起」。在画面里按手机的音量键会传给虚拟机；离开画面，音量键照常管手机。",
  "声音" to "虚拟机的声音从手机放出来，还不能录音。来电或别的 App 放音时会先停，回到这里就恢复。只想安静一会儿点「工具 → 静音」；一直不要就关掉「设置 → 声音」，下次开机生效。",
  "横屏" to "画面里「工具 → 横屏」让虚拟机里的系统一起转成横的，只支持竖屏的 App 会居中、两边留黑。点「竖屏」或者离开画面就转回来。只是把手机横过来，虚拟机不会自己转（它没有传感器）。",
  "录屏和小窗" to "「工具 → 录屏」只录虚拟机的画面，没有声音，存在相册的 Movies/虚拟安卓；切到后台、息屏、转屏、离开画面时会自动停下并保存。「小窗」是手机的画中画，只能看、不能点，点展开回到全屏再操作。",
  "装 App" to "开机后点「装 APK」把手机上的 APK 装进虚拟机，可以多选，也认 .apks/.xapk/.apkm 拆分包；只能装 64 位的 App。",
  "传文件" to "「传文件」里可以把手机上的文件放进虚拟机的 Download，也可以把虚拟机里的文件取回手机（存到 Download/虚拟安卓）。同名的不会覆盖，会自动加 (1)。",
  "剪贴板" to "「剪贴板同步」默认关着。打开后，手机上复制的文字（包括密码）也会进虚拟机，虚拟机里复制的也会到手机；只传文字。「输入文字」能打中文，不用先开同步。",
  "一键自检" to "开着机时，在详情页点「一键自检」：App 会把传文件、剪贴板、声音、网络、横屏这些功能挨个真做一遍，1 到 2 分钟，列出哪些通过、哪些没过和原因。觉得哪里不对劲时先跑一次，把结果复制出来就能说清楚。",
  "快照和备份" to "关机后才能拍快照。每份都是完整的一份数据，和这台现在占的差不多大，存在 App 里，卸载 App 或删掉这台就一起没了。要长期留着用「导出备份」存成 .vmbak.zip；它没有加密，里面有这台的全部数据和登录状态，不要发给别人。",
  "KernelSU" to "新建时选了 KernelSU，开机就加载。管理器 App 要自己下载 APK 再用「装 APK」装。换家族、还原原版在详情的「Root」页（关机时做）。模块装坏了开不了机，用「Root」页或开机失败页里的安全模式开一次：所有模块停用（以后也停着，要到管理器里重新打开），KernelSU 本身和 root 照常可用。KernelSU 没生效时，用「Root」页里的按钮修补并刷入（App 自带的 kernelsu.ko）；管理器自己的「安装 → 直接安装」可以试，但没验证过，选了重启的话虚拟机会重新开机。",
  "GSI" to "新建时选「导入 GSI」可以用别的系统（system.img，支持 .zip / .7z / .tar / .xz / .gz / .lz4 / .bz2 / 稀疏镜像）。vendor 和内核仍用原版的，所以安卓 10 到 13 的 GSI 开不了机；想用这几个版本，在「下载系统」里下 Google 官方模拟器镜像，它自带 vendor。",
  "出问题时" to "「日志与终端」右上角的「更多操作」里点「复制摘要」（App 自己挑出要紧的内容，一次就能粘贴完）发过来；要完整日志就点「存成文件」（存到手机的 Download）或「分享文件」。开机结束（开完了，或者虚拟机自己退出了）会自动存一份摘要到「历史」，开机没完成就停了、或者开完机后意外停止还会另存一份完整日志。日志下面的输入框能敲控制台命令。",
)

@Composable
fun HelpScreen() {
  val p = LocalPal.current
  AppPage(header = { BackHeader("使用说明") }) {
    for ((i, it) in HELP_ITEMS.withIndex()) {
      val (title, body) = it
      item("h-$title") {
        AppCard(modifier = Modifier.padding(top = if (i == 0) 4.dp else 10.dp)) {
          T(title, 16, p.text, FontWeight.SemiBold)
          T(body, 14, p.text2, lineHeight = 22, modifier = Modifier.padding(top = 6.dp))
        }
      }
    }
  }
}
