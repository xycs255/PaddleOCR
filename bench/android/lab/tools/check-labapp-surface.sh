#!/usr/bin/env bash
# 远程实验室 Android 侧（app 模块里的 labapp 包和界面文件）的「攻击面」静态检查：几十条 grep 规则，把进程边界、
# 密钥/网络/su 的落点、清单属性、日志、前台服务等安全边界卡死在代码结构上。纯 bash + grep（清单用 python3 标准库解析），不编译。
#
# 用法：check-labapp-surface.sh [ROOT]    ROOT 默认是本脚本上两级（bench/android），要有 app/src/main 和 lab/src。
# 全部满足返回 0；有违反的列出文件:行并返回 1。扫描范围（目录名决定进程归属）：
#   app/src/main/java/com/xycs/vmbench/labapp/**   共享层(labapp/*.java)、engine/(主进程)、proc/(:lab 进程)、client/(界面进程里的 :lab 客户端)
#   app/src/main/java/com/xycs/vmbench/{HostFacts,LabEngineAccess}.java
#   app/src/main/java/com/xycs/vmbench/ui/{RemoteLab*,LabUi,Secret*,SecureWindow}.kt
#   app/src/main/AndroidManifest.xml 与 res/xml/*     lab/src（核心，只看 L5）
# 规则 L1..L16 的含义见各条注释。注释里的词也算（不要在注释里写被禁止的词）。
set -u
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="${1:-$(cd "$HERE/../.." && pwd)}"
J="$ROOT/app/src/main/java/com/xycs/vmbench"
LA="$J/labapp"
MAN="$ROOT/app/src/main/AndroidManifest.xml"
CORE="$ROOT/lab/src"
bad=0
fail() { echo "违反 $1：$2"; bad=$((bad + 1)); }

[ -d "$ROOT/app/src/main" ] || { echo "不通过：找不到 $ROOT/app/src/main"; exit 2; }
[ -d "$LA" ] || { echo "不通过：找不到 $LA"; exit 2; }

# 文件集合（相对 $J 的路径，空格分隔写进数组；找不到就是空）
javas() { find "$@" -type f -name '*.java' 2>/dev/null | sort; }
ui_lab() { find "$J/ui" -maxdepth 1 -type f \( -name 'RemoteLab*.kt' -o -name 'LabUi.kt' -o -name 'Secret*.kt' -o -name 'SecureWindow.kt' \) 2>/dev/null | sort; }

ALL_LA=(); while IFS= read -r f; do ALL_LA+=("$f"); done < <(javas "$LA")
SHARED=(); while IFS= read -r f; do SHARED+=("$f"); done < <(find "$LA" -maxdepth 1 -type f -name '*.java' | sort)
PROC=(); while IFS= read -r f; do PROC+=("$f"); done < <(javas "$LA/proc")
CLIENT=(); while IFS= read -r f; do CLIENT+=("$f"); done < <(javas "$LA/client")
ENGINE=(); while IFS= read -r f; do ENGINE+=("$f"); done < <(javas "$LA/engine")
HANDLERS=(); while IFS= read -r f; do HANDLERS+=("$f"); done < <(javas "$LA/engine/handlers")
UI=(); while IFS= read -r f; do UI+=("$f"); done < <(ui_lab)

# rule <编号> <说明> <ERE> <允许的相对路径（相对 labapp/，空格分隔，可空串）> <文件...>
rule() {
  local id="$1" what="$2" pat="$3" allow="$4"; shift 4
  local f rel line a ok
  [ "$#" -gt 0 ] || return 0
  for f in "$@"; do
    [ -f "$f" ] || continue
    rel="${f#"$LA"/}"; rel="${rel#"$J"/}"
    ok=0
    for a in $allow; do [ "$rel" = "$a" ] && ok=1; done
    [ "$ok" -eq 1 ] && continue
    while IFS= read -r line; do
      [ -n "$line" ] && fail "$id（$what）" "$rel:${line:0:150}"
    done < <(grep -nE -e "$pat" "$f" 2>/dev/null)
  done
}

count() { grep -oE -e "$2" "$1" 2>/dev/null | wc -l | tr -d ' '; }  # 出现次数（不是行数）

# L1 进程边界：:lab 进程、界面客户端和共享层不得引用引擎类，也不得 import labapp.engine（用类名字符串绑服务不算 import）。
# 引擎类都在 com.xycs.vmbench 根包（首字母大写的类名），所以按包整体挡，不靠类名黑名单（新增的引擎类也挡得住）。
# 只放过资源类 R（通知图标）
rule L1 "进程边界(:lab/客户端/共享层 不得碰引擎)" '\b(VmEngine|VmStore|VmConfig|VmGfx|VmService|VmScreen|HostWatch|HostFacts|LabEngineAccess|PerfCompare|GpuProbe[A-Za-z]*|LogDigest|PagesKt|RunMode|CrashLog)\b|import[^;]*labapp\.engine|com\.xycs\.vmbench\.([A-QS-Z]|R[A-Za-z0-9_])' "" ${PROC[@]+"${PROC[@]}"} ${CLIENT[@]+"${CLIENT[@]}"} ${SHARED[@]+"${SHARED[@]}"}

# L2 主进程无密钥无网络：engine/、HostFacts、LabEngineAccess 里没有令牌/密钥库/网络类，不 import :lab 一侧，不绑 :lab
rule L2 "主进程无密钥无网络" 'GithubApi|GithubChannel|SecretStore|KeyStore|javax\.crypto|HttpURLConnection|URLConnection|java\.net\.|javax\.net\.|okhttp|Socket|labapp\.proc|labapp\.client|bindService\(' "" ${ENGINE[@]+"${ENGINE[@]}"} "$J/HostFacts.java" "$J/LabEngineAccess.java"

# L3 su 与进程：su / ProcessBuilder / exec 只许出现在 proc/RootProbe.java
rule L3 "su/进程只许在 RootProbe" '\bsu\b|ProcessBuilder|ProcessHandle|Runtime\.getRuntime\(\)\.exec|\.exec\(' "proc/RootProbe.java" ${ALL_LA[@]+"${ALL_LA[@]}"}
RP="$LA/proc/RootProbe.java"
if [ -f "$RP" ]; then
  n="$(count "$RP" 'new ProcessBuilder\(')"
  if [ "${n:-0}" -gt 1 ]; then fail "L3（RootProbe）" "new ProcessBuilder( 应至多 1 次，实际 $n"; fi
  if [ "${n:-0}" -ge 1 ] && [ "$(count "$RP" 'new ProcessBuilder\("su"\)')" -ne "$n" ]; then fail "L3（RootProbe）" "ProcessBuilder 的参数必须是字面量 \"su\""; fi
fi

# L4 HTTP：labapp 和界面的 lab 文件里零次（HTTP 只在核心 GithubApi.java）
rule L4 "HTTP 只在核心" 'HttpURLConnection|URLConnection|java\.net\.|okhttp|HttpClient' "" ${ALL_LA[@]+"${ALL_LA[@]}"} ${UI[@]+"${UI[@]}"}

# L5 本机试跑命令工厂：只许 engine/LocalRun.java 调用；核心里除定义外没有调用
rule L5 "Command.local 只许 LocalRun" 'Command\.local\(|CommandVerifier\.Command' "engine/LocalRun.java" ${ALL_LA[@]+"${ALL_LA[@]}"}
if [ -f "$LA/engine/LocalRun.java" ]; then
  n="$(count "$LA/engine/LocalRun.java" 'Command\.local\(')"
  [ "${n:-0}" -eq 1 ] || fail "L5（LocalRun）" "Command.local( 应恰好 1 处，实际 ${n:-0}"
fi
if [ -d "$CORE" ]; then
  hits="$(grep -rnE --include='*.java' 'Command\.local\(' "$CORE" 2>/dev/null)"
  [ -z "$hits" ] || while IFS= read -r line; do fail "L5（核心）" "核心源码里不许调用 Command.local：${line:0:140}"; done <<< "$hits"
fi

# L6 动态加载/反射：labapp 零次；HostFacts 只许 1 处 Class.forName（读系统属性），且不得有别的加载手段
rule L6 "动态加载/反射" 'DexClassLoader|PathClassLoader|loadLibrary|System\.load|Class\.forName|java\.lang\.reflect|setAccessible|MethodHandle' "" ${ALL_LA[@]+"${ALL_LA[@]}"}
if [ -f "$J/HostFacts.java" ]; then
  rule L6 "HostFacts 的加载手段" 'DexClassLoader|PathClassLoader|loadLibrary|System\.load|setAccessible|MethodHandle' "" "$J/HostFacts.java"
  n="$(count "$J/HostFacts.java" 'Class\.forName')"
  [ "${n:-0}" -le 1 ] || fail "L6（HostFacts）" "Class.forName 至多 1 处，实际 $n"
fi

# L7 清单：labapp 组件不导出且没有 intent-filter；LabService 在 :lab 且 specialUse；EngineCommandService 不另开进程；
#    权限集合不变；allowBackup=false / dataExtractionRules / networkSecurityConfig 必须在；两个 res/xml 必须在
if [ -f "$MAN" ]; then
  out="$(python3 -I - "$MAN" <<'PY'
import sys, xml.etree.ElementTree as ET
A = "{http://schemas.android.com/apk/res/android}"
t = ET.parse(sys.argv[1]).getroot()
errs = []
want = {"INTERNET", "ACCESS_NETWORK_STATE", "FOREGROUND_SERVICE", "FOREGROUND_SERVICE_SPECIAL_USE", "POST_NOTIFICATIONS", "WAKE_LOCK",
        "ACCESS_COARSE_LOCATION", "ACCESS_FINE_LOCATION", "FOREGROUND_SERVICE_LOCATION", "CAMERA"}  # 后四个是隐私权限用的（v146），实验室不碰
got = set()
for p in t.findall("uses-permission"):
    got.add(p.get(A + "name", "").replace("android.permission.", ""))
if got != want:
    errs.append("权限集合变了：多 %s 少 %s" % (sorted(got - want), sorted(want - got)))
app = t.find("application")
if app is None:
    errs.append("没有 application")
else:
    if app.get(A + "allowBackup") != "false": errs.append("application 必须 allowBackup=false")
    if not app.get(A + "dataExtractionRules"): errs.append("application 缺 dataExtractionRules")
    if not app.get(A + "networkSecurityConfig"): errs.append("application 缺 networkSecurityConfig")
    seen = set()
    for c in list(app):
        n = c.get(A + "name", "")
        if ".labapp." not in n: continue
        seen.add(n)
        if c.get(A + "exported") != "false": errs.append("%s 必须 exported=false" % n)
        if c.find("intent-filter") is not None: errs.append("%s 不许有 intent-filter" % n)
        if n.endswith(".LabService"):
            if c.get(A + "process") != ":lab": errs.append("LabService 必须 process=:lab")
            if c.get(A + "foregroundServiceType") != "specialUse": errs.append("LabService 必须 foregroundServiceType=specialUse")
        if n.endswith(".EngineCommandService") and c.get(A + "process") is not None:
            errs.append("EngineCommandService 不得另开进程")
    for need in (".labapp.proc.LabService", ".labapp.engine.EngineCommandService"):
        if need not in seen: errs.append("清单里缺 " + need)
for e in errs: print(e)
PY
)"
  if [ -n "$out" ]; then while IFS= read -r line; do fail "L7（清单）" "$line"; done <<< "$out"; fi
else
  fail "L7（清单）" "找不到 AndroidManifest.xml"
fi
for r in data_extraction_rules network_security_config; do
  [ -f "$ROOT/app/src/main/res/xml/$r.xml" ] || fail "L7（资源）" "缺 res/xml/$r.xml"
done
if [ -f "$ROOT/app/src/main/res/xml/network_security_config.xml" ]; then
  grep -q 'cleartextTrafficPermitted="false"' "$ROOT/app/src/main/res/xml/network_security_config.xml" || fail "L7（资源）" "network_security_config 必须 cleartextTrafficPermitted=false"
fi

# L8 PendingIntent / Intent：用 PendingIntent 的文件必须有 FLAG_IMMUTABLE 且没有 FLAG_MUTABLE；不许隐式 Intent 写法
for f in ${ALL_LA[@]+"${ALL_LA[@]}"}; do
  if grep -qE 'PendingIntent\.' "$f"; then
    grep -q 'FLAG_IMMUTABLE' "$f" || fail "L8（PendingIntent）" "${f#"$J"/}：用了 PendingIntent 但没有 FLAG_IMMUTABLE"
    grep -q 'FLAG_MUTABLE' "$f" && fail "L8（PendingIntent）" "${f#"$J"/}：出现 FLAG_MUTABLE"
  fi
done
rule L8 "隐式 Intent" 'new (android\.content\.)?Intent\("|Intent\(String' "" ${ALL_LA[@]+"${ALL_LA[@]}"}

# L9 日志：只许 proc/LabLogSink.java；界面的 lab 文件零次
rule L9 "日志只许 LabLogSink" 'android\.util\.Log|\bLog\.[diwev]\(|println|printStackTrace' "proc/LabLogSink.java" ${ALL_LA[@]+"${ALL_LA[@]}"}
rule L9 "界面不打日志" 'android\.util\.Log|\bLog\.[diwev]\(|println|printStackTrace' "" ${UI[@]+"${UI[@]}"}

# L10 结束进程：只许 proc/LabService.java，且至多 1 处
rule L10 "结束进程只许 LabService" 'killProcess|System\.exit|Runtime[A-Za-z.()]*halt' "proc/LabService.java" ${ALL_LA[@]+"${ALL_LA[@]}"}
if [ -f "$LA/proc/LabService.java" ]; then
  n="$(count "$LA/proc/LabService.java" 'killProcess|System\.exit|Runtime[A-Za-z.()]*halt')"
  [ "${n:-0}" -le 1 ] || fail "L10（LabService）" "结束进程的调用应至多 1 处，实际 $n"
fi

# L11 前台服务：startForeground( 只在 LabService；startForegroundService( 只在 LabClient
rule L11 "startForeground 只在 LabService" 'startForeground\(' "proc/LabService.java" ${ALL_LA[@]+"${ALL_LA[@]}"}
rule L11 "startForegroundService 只在 LabClient" 'startForegroundService\(' "client/LabClient.java" ${ALL_LA[@]+"${ALL_LA[@]}"}

# L12 跨进程存储：:lab 一侧和客户端不用 SharedPreferences（跨进程不可靠，用文件）
rule L12 "不用 SharedPreferences" 'getSharedPreferences|PreferenceManager|\.prefs\(\)' "" ${PROC[@]+"${PROC[@]}"} ${CLIENT[@]+"${CLIENT[@]}"}

# L13 C 类数据：engine/ 和 proc/ 里不读设备/账号/位置/应用列表/剪贴板/网络明细
rule L13 "不读隐私数据" 'ANDROID_ID|Settings\.Secure|getSerial|Build\.SERIAL|getImei|getDeviceId|getSSID|getBSSID|WifiInfo|getInstalledPackages|getInstalledApplications|ContactsContract|LocationManager|getPrimaryClip|/proc/cmdline|/proc/net' "" ${ENGINE[@]+"${ENGINE[@]}"} ${PROC[@]+"${PROC[@]}"}

# L14 永不进白名单的引擎入口：labapp 里没有。设计里写的 .send( 会误伤 Messenger.send，这里收窄成「对引擎的 send」
rule L14 "禁止的引擎入口" '\b(engine|facade|eng)(\(\))?\.send\(|\bvoid send\(String|sendCommand|importApk|importSystem|\.install\(|\bksu[A-Z][A-Za-z]*\(|cloneVm|factoryReset|deleteAll|setGfxMode|shareDir|extraArgs|exportLog|writeFullLog|runJob' "" ${ALL_LA[@]+"${ALL_LA[@]}"}

# L15 界面密钥页：SecureWindow、PasswordVisualTransformation；不进保存状态；不弹带令牌/密钥变量的对话框
for f in "$J/ui/RemoteLabScreen.kt" "$J/ui/RemoteLabSecretsScreen.kt"; do
  [ -f "$f" ] && { grep -q 'SecureWindow(' "$f" || fail "L15（FLAG_SECURE）" "${f#"$J"/} 必须调用 SecureWindow("; }
done
[ -f "$J/ui/SecretField.kt" ] && { grep -q 'PasswordVisualTransformation' "$J/ui/SecretField.kt" || fail "L15（遮盖）" "SecretField.kt 必须用 PasswordVisualTransformation"; }
rule L15 "界面 lab 文件不进保存状态/Toast" 'rememberSaveable|savedInstanceState|Toast' "" ${UI[@]+"${UI[@]}"}
for f in ${UI[@]+"${UI[@]}"}; do
  while IFS= read -r line; do
    [ -n "$line" ] && fail "L15（对话框带令牌/密钥）" "${f#"$J"/}:${line:0:140}"
  done < <(grep -niE 'AppState\.(alert|confirm|ask|choose)' "$f" | grep -iE 'token|key' | grep -v '^\s*//' || true)
done

# L16 引擎调用面：处理器只经 EngineFacade；VmEngine/VmStore/VmConfig 只许在 RealEngineFacade、LabBridge、StatePusher
rule L16 "处理器不碰引擎类" 'VmEngine|VmStore|VmConfig' "" ${HANDLERS[@]+"${HANDLERS[@]}"}
rule L16 "引擎类只在三个文件" '\b(VmEngine|VmStore|VmConfig)\b' "engine/RealEngineFacade.java engine/LabBridge.java engine/StatePusher.java" ${ENGINE[@]+"${ENGINE[@]}"}

if [ "$bad" -eq 0 ]; then echo "check-labapp-surface: 全部通过"; exit 0; fi
echo "check-labapp-surface: $bad 处违反"
exit 1
