package com.xycs.vmbench

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

// 使用说明（设置 → 更多）：一段一张卡，内容和旧版一样，只换外观。

private val HELP_ITEMS = listOf(
  "开始" to "第一次打开点「一键创建」：从 Google 官方下载 Android 14 模拟器镜像（705 MB），拆包后约 1.5 GB，然后建一台虚拟手机并开机。第一次开机 2–4 分钟。",
  "停用子进程限制" to "开发者选项里打开「停用子进程限制」（Disable child process restrictions）。虚拟机里每个进程在手机上都是这个 App 的子进程，安卓默认超过 32 个就杀。",
  "多台虚拟手机" to "可以建很多台（各自的 /data、设置、KernelSU 都分开），同一时间只开一台。「复制一台」连装好的 App 和数据一起复制。",
  "画面" to "「进入画面」后：下面（或两边）的黑边里是返回、主页、多任务；没有黑边时点右边缘的小把手。手机的返回手势 = 虚拟机的返回，退出画面点「收起」。音量键给虚拟机。",
  "横屏" to "画面里「工具 → 横屏」让虚拟机里的系统一起转成横的，只支持竖屏的 App 会居中、两边留黑。点「竖屏」或者离开画面就转回来。只是把手机横过来，虚拟机不会自己转（它没有传感器）。",
  "录屏和小窗" to "「工具 → 录屏」只录虚拟机的画面，没有声音，存在相册的 Movies/虚拟安卓；切到后台、息屏、转屏、离开画面时会自动停下并保存。「小窗」是手机的画中画，只能看、不能点，点展开回到全屏再操作。",
  "装 App" to "开机后「导入 APK」把手机上的 APK 装进虚拟机（单个 APK；.xapk/.apks 这类拆分包装不了）。「发文件」把手机上的文件放进虚拟机的 Download。",
  "KernelSU" to "新建时选了 KernelSU，开机就加载。管理器 App 要自己下载 APK 再用「导入 APK」装。换家族、还原原版在「KernelSU」页（关机时做）。开机过程中连按三下音量下 = 安全模式。KernelSU 没生效时，用「KernelSU」页里的按钮修补并刷入（App 自带的 kernelsu.ko）；管理器自己的「安装 → 直接安装」可以试，但没验证过，选了重启的话虚拟机会重新开机。",
  "GSI" to "新建时选「导入 GSI」可以用别的系统（system.img，支持 .zip / .xz / .gz / 稀疏镜像）。vendor 和内核仍用原版的。",
  "出问题时" to "「日志和终端」里点「复制摘要」（App 自己挑出要紧的内容，一次就能粘贴完）发过来；要完整日志就点「存成文件」（存到手机的 Download）或「分享文件」。开机结束（开完了，或者虚拟机自己退出了）会自动存一份摘要到「历史」，开机没完成就停了还会另存一份完整日志。日志下面的输入框能敲控制台命令。",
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
