package com.xycs.vmbench.rom;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 「系统文件直接映射」的仓库（{@link DirectStore}）里放哪些文件、先放哪些。厂商系统里合适的文件有好几 GB，仓库有上限，所以分等，
 * 一等一等往里放，同一等里小的先放。
 *
 * <p>依据是一加 16 在真机上的日志（v157–v160）：采样最多的是 libart、libz、libhwui、services.odex、boot*.oat、libc、linker64，占了绝大多数；
 * 每个应用都映射的是框架、叠加包和默认字体；{@link #CORE}、{@link #WARM} 是那几次开机两三分钟里真的起来过进程的应用。
 */
final class DirectPick {
  /** 比一页还小的不放：省不了什么，还多占一条 */
  static final int MIN = 4096;
  static final int NONE = 99;
  /** 0 每个进程都用；1 开机后一定在跑、用户天天开的应用，叠加包，默认字体；2 应用编译好的代码、别的库和 APEX；3 开机时起来过的应用；4 剩下的应用和字体；5 多半用不到的 */
  static final int LAST = 5;

  private DirectPick() {}

  private static final Pattern KIND = Pattern.compile("\\.(so|odex|oat|vdex|art|jar|apk|dex|ttf|ttc|otf|dat)$");
  /** 虚拟机只能跑 64 位程序 */
  private static final Pattern ABI32 = Pattern.compile("(^|/)(system/|system_ext/|vendor/|product/|odm/)?lib/([^/]+/)*[^/]+\\.so$|/(oat|framework|lib)/(arm|armeabi[^/]*|x86[^/]*)/");
  private static final Pattern FRAMEWORK = Pattern.compile("(^|/)framework/");
  private static final Pattern BIN = Pattern.compile("(^|/)bin/([^/]+/)*[^/]+$");
  private static final Pattern APP = Pattern.compile("(^|/)(priv-app|app|del-app[^/]*)/([^/]+)/");
  /** 很大、虚拟机里又没有东西用它的：没有蓝牙、NFC、RenderScript，也没有检查内存用的那套 */
  private static final Pattern IDLE_SO = Pattern.compile("/lib(teesim|bluetooth|LLVM|onnxruntime|clang_rt|RS|rutabaga|nfc|clcore|quickboot|devices\\.dylib)[^/]*\\.so$");
  private static final Pattern FONT = Pattern.compile("/(SysSans-(Hans|En)-Regular|OSans-RC-Regular|OPSans-En-Regular|Roboto(Static|Flex)?-Regular|RobotoFlex-Regular|NotoSansCJK-Regular|NotoColorEmoji|GoogleSans[^/]*-Regular)\\.(ttf|ttc|otf)$");
  private static final Pattern BIG_BIN = Pattern.compile("/(surfaceflinger|init|linker64|app_process64|audioserver|keystore2|servicemanager|hwservicemanager|logd|netd|vold|mediaserver|cameraserver|gpuservice|statsd|lmkd|ueventd|adbd|drmserver|toybox|sh|dex2oat64|installd|storaged|incidentd|update_engine|bootanimation|wificond|gatekeeperd)$");

  /** 应用的目录名（小写）。原版和别家系统里同样的东西也在这里 */
  private static final Set<String> CORE = set("systemui systemuigoogle systemuiplugin opluslauncher launcher3 launcher3quickstep nexuslauncherrelease nexuslauncher"
      + " settings settingsgoogle settingsprovider latinime latinimegoogle latinimegoogleprebuilt teleservice telecom telephonyprovider networkstackgoogle networkstack"
      + " contactsprovider mediaproviderlegacy externalstorageprovider shell");

  /** 谷歌服务和应用商店不在里面：用不了几天就更新到 /data 里去了，日志里跑的就是 /data 里的那份 */
  private static final Set<String> WARM = set("trichromelibrary64 trichromelibrary webviewgoogle64 webviewgoogle webview settingsintelligence googleservicesframework configupdater"
      + " oplusexsystemservice subsystemapp battery athena oplusappplatform appbooster melody dcs clock ums sceneservice metis notificationcenter oplusgestureui opluseyeprotect"
      + " safecenter powermonitor postmanservice contentportal mcs cloudservice deepthinker lockassistant accessoryframework oplusidentitymanager wirelesssettings ota mms contacts");

  private static Set<String> set(String names) {
    return new HashSet<>(Arrays.asList(names.split(" ")));
  }

  /** path 从分区的根算起，不带开头的 /；放不进来的是 {@link #NONE} */
  static int tier(String path, long size, boolean apex) {
    if (size < MIN || ABI32.matcher(path).find() || path.contains("/apex/") && !apex) return NONE;
    Matcher k = KIND.matcher(path);
    if (!k.find()) return !BIN.matcher(path).find() ? NONE : BIG_BIN.matcher("/" + path).find() ? 0 : size < 1 << 20 ? 2 : LAST;
    String ext = k.group(1);
    if (apex) return ext.equals("apk") || ext.equals("dat") && size > 40 << 20 ? 2 : 0;
    String at = "/" + path;
    if (ext.matches("ttf|ttc|otf")) return FONT.matcher(at).find() ? 1 : 4;
    if (ext.equals("dat")) return at.contains("/usr/icu/") ? 0 : NONE;
    if (at.contains("/overlay/")) return 1;
    Matcher m = APP.matcher(path);
    if (m.find()) {
      String app = m.group(3).toLowerCase(java.util.Locale.ROOT);
      if (CORE.contains(app)) return 1;
      if (!ext.equals("apk")) return 2;
      return WARM.contains(app) ? 3 : m.group(2).startsWith("del-app") ? LAST : 4;
    }
    if (FRAMEWORK.matcher(path).find()) return 0;
    if (ext.equals("so")) return IDLE_SO.matcher(at).find() ? LAST : at.startsWith("/system/lib64/") ? 0 : 2;
    return 2;
  }

  /** APEX 的文件名 → 先看哪个；不要的是 {@link #NONE}。ART 和 runtime 里是 libart、libc、linker64，采样里一半以上都是它们 */
  static int apex(String file) {
    String n = apexName(file);
    if (n.matches("com\\.android\\.(art|runtime|i18n)")) return 0;
    // 旧版 VNDK 很大，只有 vendor 里几个服务用；虚拟机套虚拟机的、测试用的用不上
    return n.contains(".vndk") || n.matches(".*\\.(virt|compos|cts\\.shim|devicelock|uprobestats|nfcservices|bt|btservices|ondevicepersonalization|tzdata\\d*)") ? NONE : 2;
  }

  /** com.google.android.art_compressed.apex → com.android.art */
  static String apexName(String file) {
    return file.replaceAll("\\.(apex|capex)$", "").replaceAll("_(compressed|tplus_compressed|trimmed.*)$", "").replaceFirst("^com\\.google\\.android\\.", "com.android.");
  }
}
