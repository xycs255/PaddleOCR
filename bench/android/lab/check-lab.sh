#!/usr/bin/env bash
# 远程实验室（vmlab）的离线检查：编译 lab/src + lab/test，跑 Python 自检、向量一致性、全部 Java 测试。
# 只用 javac / java / python3，不碰网络、gradle、QEMU、手机；临时文件都放在 mktemp -d 里，退出时清掉。
#
#   bash bench/android/lab/check-lab.sh            # 全部通过返回 0，任何一项失败返回非 0
#   LAB_FUZZ_N=50000 LAB_FUZZ_SEEDS=1,2,3 bash bench/android/lab/check-lab.sh   # 加大差分模糊测试
#   LAB_REDACT_N=600 LAB_REDACT_SEED=7 bash bench/android/lab/check-lab.sh        # 加大脱敏金丝雀属性测试
#
# 约定（后续步骤新增测试时不用改本脚本）：
#   - test/ 下文件名匹配 Lab*Test.java 或 Lab*Fuzz.java 的类自动运行，要有 main，失败时 System.exit(非 0)；
#   - 测试读共享数据靠 -Dlab.tools=<tools 目录>，临时目录靠 -Dlab.work=<本次的临时目录>。
set -u
LAB="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
TOOLS="$LAB/tools"
OUT="$(mktemp -d)"
trap 'rm -rf "${OUT:?}"' EXIT
fail=0
pass_steps=0
ran=""
bad() { echo "不通过：$*"; fail=$((fail + 1)); }
ok() { pass_steps=$((pass_steps + 1)); }

command -v javac >/dev/null 2>&1 && command -v java >/dev/null 2>&1 || { echo "不通过：需要 javac 和 java"; exit 1; }
command -v python3 >/dev/null 2>&1 || { echo "不通过：需要 python3"; exit 1; }
command -v git >/dev/null 2>&1 || { echo "不通过：需要 git（LabGitXlangTest 用真裸仓库）"; exit 1; }
JOPTS=(-Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8)
# 每个测试进程套一个超时（默认 900 秒，LAB_TEST_TIMEOUT 可改）：某个测试挂死不会让整个脚本挂死，超时按失败算
TMO=()
command -v timeout >/dev/null 2>&1 && TMO=(timeout -k 10 "${LAB_TEST_TIMEOUT:-900}")

echo "== 1. Python：vmlab.py 自检 =="
if ${TMO[@]+"${TMO[@]}"} python3 -I -B "$TOOLS/vmlab.py" --selftest; then ok; else bad "vmlab.py --selftest"; fi

echo "== 2. lab-vectors.json 与生成脚本一致 =="
if python3 -I -B "$TOOLS/lab_gen_vectors.py" --check; then ok; else bad "lab-vectors.json 过期"; fi

echo "== 2b. 攻击面静态检查（tools/check-lab-surface.sh） =="
if bash "$TOOLS/check-lab-surface.sh" "$LAB"; then ok; else bad "check-lab-surface.sh"; fi

echo "== 2c. 攻击面检查自身能抓到违规（在临时副本里植入） =="
surf_ok=1
surf_n=0
surf_case() {  # surf_case <名字> <植入的 Java 内容>
  local d="$OUT/surf-$1"
  mkdir -p "$d"
  cp -R "$LAB/src" "$d/src"
  printf '%s\n' "package com.xycs.vmbench.lab; class Planted { $2 }" > "$d/src/com/xycs/vmbench/lab/Planted.java"
  surf_n=$((surf_n + 1))
  if bash "$TOOLS/check-lab-surface.sh" "$d" >/dev/null 2>&1; then echo "  植入 [$1] 没被抓到"; surf_ok=0; fi
}
surf_mut() {  # surf_mut <名字> <文件相对 src> <sed 表达式>：改 GithubApi 的副本
  local d="$OUT/surfm-$1"
  mkdir -p "$d"
  cp -R "$LAB/src" "$d/src"
  sed -i "$3" "$d/src/$2"
  surf_n=$((surf_n + 1))
  if bash "$TOOLS/check-lab-surface.sh" "$d" >/dev/null 2>&1; then echo "  修改 [$1] 没被抓到"; surf_ok=0; fi
}
surf_case engine 'Object o = "VmEngine";'
surf_case vmstore 'Object o = "VmStore";'
surf_case procbuilder 'Object o = new ProcessBuilder("x");'
surf_case su 'String s = "su";'
surf_case httpconn 'java.net.HttpURLConnection c;'
surf_case socket 'java.net.Socket s;'
surf_case httpclient 'Object c = java.net.http.HttpClient.newHttpClient();'
surf_case delete 'String m = "DELETE";'
surf_case host2 'String h = "https://api.github.com/x";'
surf_case dex 'Object o = "DexClassLoader";'
surf_case sysload 'void f() { System.load("x"); }'
surf_case cleartext 'String u = "http://example.com";'
surf_case header 'void f(java.net.URLConnection c) { c.setRequestProperty("Authorization", "x"); }'
surf_case followtrue 'void f(java.net.HttpURLConnection c) { c.setInstanceFollowRedirects(true); }'
surf_case android 'android.util.Log l;'
surf_case exit 'void f() { System.exit(1); }'
surf_case reflect 'void f(java.lang.reflect.Field x) { x.setAccessible(true); }'
surf_case httpsconn 'javax.net.ssl.HttpsURLConnection c;'
surf_case datagram 'java.net.DatagramSocket s;'
surf_case sslsocket 'javax.net.ssl.SSLSocket s;'
surf_case serversocket 'java.net.ServerSocket s;'
surf_case urlcontent 'Object f(java.net.URL u) throws Exception { return u.getContent(); }'
surf_case prochandle 'Object p = ProcessHandle.current();'
surf_case invoke 'Object f(java.lang.reflect.Method m) throws Exception { return m.invoke(null); }'
surf_mut noredirect com/xycs/vmbench/lab/GithubApi.java 's/setInstanceFollowRedirects(false)/setUseCaches(false)/'
surf_mut enum3 com/xycs/vmbench/lab/GithubApi.java 's/enum Method { GET, PUT }/enum Method { GET, PUT, HEAD }/'
surf_mut hostgone com/xycs/vmbench/lab/GithubApi.java 's/api\.github\.com/example.invalid/'
if [ "$surf_ok" -eq 1 ]; then echo "  $surf_n 个植入全部被抓到"; ok; else bad "攻击面检查有漏网的植入"; fi

echo "== 2d. Android 侧攻击面静态检查（tools/check-labapp-surface.sh） =="
if bash "$TOOLS/check-labapp-surface.sh" "$LAB/.."; then ok; else bad "check-labapp-surface.sh"; fi

echo "== 2e. Android 侧攻击面检查自身能抓到违规（在临时副本里植入） =="
lapp_ok=1
lapp_n=0
LAPP_J=app/src/main/java/com/xycs/vmbench
lapp_copy() {  # lapp_copy <目录>：只拷扫描范围内的文件
  local d="$1" R="$LAB/.." f
  mkdir -p "$d/$LAPP_J/ui" "$d/app/src/main/res" "$d/lab"
  cp -R "$R/$LAPP_J/labapp" "$d/$LAPP_J/labapp"
  for f in HostFacts.java LabEngineAccess.java; do [ -f "$R/$LAPP_J/$f" ] && cp "$R/$LAPP_J/$f" "$d/$LAPP_J/$f"; done
  for f in "$R/$LAPP_J"/ui/RemoteLab*.kt "$R/$LAPP_J"/ui/LabUi.kt "$R/$LAPP_J"/ui/Secret*.kt "$R/$LAPP_J"/ui/SecureWindow.kt; do [ -f "$f" ] && cp "$f" "$d/$LAPP_J/ui/"; done
  cp "$R/app/src/main/AndroidManifest.xml" "$d/app/src/main/"
  cp -R "$R/app/src/main/res/xml" "$d/app/src/main/res/xml"
  cp -R "$LAB/src" "$d/lab/src"
}
lapp_new() {  # lapp_new <名字> <相对 vmbench 目录的新文件路径> <内容>
  local d="$OUT/lapp-$1"
  lapp_copy "$d"
  mkdir -p "$(dirname "$d/$LAPP_J/$2")"
  printf '%s\n' "$3" > "$d/$LAPP_J/$2"
  lapp_n=$((lapp_n + 1))
  if bash "$TOOLS/check-labapp-surface.sh" "$d" >/dev/null 2>&1; then echo "  植入 [$1] 没被抓到"; lapp_ok=0; fi
}
lapp_sed() {  # lapp_sed <名字> <相对 bench/android 的文件> <sed 表达式>
  local d="$OUT/lapps-$1"
  lapp_copy "$d"
  cp "$d/$2" "$d/$2.orig"
  sed -i "$3" "$d/$2"
  if cmp -s "$d/$2" "$d/$2.orig"; then echo "  修改 [$1] 没有改动任何内容（植入无效）"; lapp_ok=0; fi
  rm -f "$d/$2.orig"
  lapp_n=$((lapp_n + 1))
  if bash "$TOOLS/check-labapp-surface.sh" "$d" >/dev/null 2>&1; then echo "  修改 [$1] 没被抓到"; lapp_ok=0; fi
}
# 副本本身必须是干净的，否则下面的植入没有意义
lapp_copy "$OUT/lapp-clean"
bash "$TOOLS/check-labapp-surface.sh" "$OUT/lapp-clean" >/dev/null 2>&1 || { echo "  干净副本都没通过"; lapp_ok=0; }
lapp_new l1-engine-in-proc labapp/proc/Planted.java 'package x; class Planted { Object o = VmEngine.class; }'
lapp_new l1-import-engine labapp/proc/Planted.java 'package x; import com.xycs.vmbench.labapp.engine.LabBridge; class Planted {}'
lapp_new l1-fqn-android-image labapp/proc/Planted.java 'package x; class Planted { Object o = com.xycs.vmbench.AndroidImage.class; }'
lapp_new l1-import-bootloader labapp/proc/Planted.java 'package x; import com.xycs.vmbench.BootLoader; class Planted {}'
lapp_new l1-fqn-client-activity labapp/client/Planted.java 'package x; class Planted { Object o = com.xycs.vmbench.VmActivity.class; }'
lapp_new l1-fqn-shared-uml labapp/Planted.java 'package x; class Planted { Object o = com.xycs.vmbench.UmlProc.class; }'
lapp_new l1-fqn-r-prefix labapp/proc/Planted.java 'package x; class Planted { Object o = com.xycs.vmbench.RunMode.class; }'
lapp_new l1-hostfacts-shared labapp/Planted.java 'package x; class Planted { Object o = HostFacts.phantomLimitOff(); }'
lapp_new l1-client-store labapp/client/Planted.java 'package x; class Planted { VmStore s; }'
lapp_new l2-api-in-engine labapp/engine/Planted.java 'package x; class Planted { GithubApi a; }'
lapp_new l2-keystore labapp/engine/Planted.java 'package x; class Planted { Object k = java.security.KeyStore.class; }'
lapp_new l2-urlconn labapp/engine/Planted.java 'package x; class Planted { java.net.HttpURLConnection c; }'
lapp_new l2-import-proc labapp/engine/Planted.java 'package x; import com.xycs.vmbench.labapp.proc.LabService; class Planted {}'
lapp_new l2-bind labapp/engine/Planted.java 'package x; class Planted { void f(android.content.Context c, android.content.Intent i) { c.bindService(i, null, 0); } }'
lapp_new l2-facts-socket HostFacts.java 'package com.xycs.vmbench; public final class HostFacts { java.net.Socket s; }'
lapp_new l3-procbuilder-engine labapp/engine/Planted.java 'package x; class Planted { Object p = new ProcessBuilder("x"); }'
lapp_new l3-su-word labapp/proc/Planted.java 'package x; class Planted { String s = "su"; }'
lapp_new l3-exec labapp/client/Planted.java 'package x; class Planted { void f() throws Exception { Runtime.getRuntime().exec("x"); } }'
lapp_new l3-rootprobe-sh labapp/proc/RootProbe.java 'package x; class RootProbe { Object p = new ProcessBuilder("sh"); }'
lapp_new l3-rootprobe-two labapp/proc/RootProbe.java 'package x; class RootProbe { Object a = new ProcessBuilder("su"); Object b = new ProcessBuilder("su"); }'
lapp_new l4-okhttp labapp/proc/Planted.java 'package x; class Planted { String s = "okhttp"; }'
lapp_new l5-local-engine labapp/engine/Planted.java 'package x; class Planted { Object c = CommandVerifier.Command.local(null, null, null); }'
lapp_new l5-local-core ../../../../../../../lab/src/com/xycs/vmbench/lab/Planted.java 'package com.xycs.vmbench.lab; class Planted { Object c = CommandVerifier.Command.local(null, null, null); }'
lapp_new l6-forname labapp/engine/Planted.java 'package x; class Planted { void f() throws Exception { Class.forName("x"); } }'
lapp_new l6-dex labapp/proc/Planted.java 'package x; class Planted { Object o = "DexClassLoader"; }'
lapp_new l6-facts-load HostFacts.java 'package com.xycs.vmbench; public final class HostFacts { void f() { System.loadLibrary("x"); } }'
lapp_new l6-facts-two HostFacts.java 'package com.xycs.vmbench; public final class HostFacts { void f() throws Exception { Class.forName("a"); Class.forName("b"); } }'
lapp_sed l7-exported "app/src/main/AndroidManifest.xml" 's#\(labapp.proc.LabService" android:process=":lab" android:exported=\)"false"#\1"true"#'
lapp_sed l7-intent-filter "app/src/main/AndroidManifest.xml" 's#<service android:name=".labapp.engine.EngineCommandService" android:exported="false" />#<service android:name=".labapp.engine.EngineCommandService" android:exported="false"><intent-filter><action android:name="x.Y"/></intent-filter></service>#'
lapp_sed l7-no-process "app/src/main/AndroidManifest.xml" 's# android:process=":lab"##'
lapp_sed l7-engine-process "app/src/main/AndroidManifest.xml" 's#EngineCommandService" android:exported#EngineCommandService" android:process=":x" android:exported#'
lapp_sed l7-permission "app/src/main/AndroidManifest.xml" 's#<uses-permission android:name="android.permission.WAKE_LOCK" />#<uses-permission android:name="android.permission.WAKE_LOCK" /><uses-permission android:name="android.permission.RECORD_AUDIO" />#'
lapp_sed l7-backup "app/src/main/AndroidManifest.xml" 's#android:allowBackup="false"#android:allowBackup="true"#'
lapp_sed l7-fgtype "app/src/main/AndroidManifest.xml" '/labapp.proc.LabService/,/>/ s/specialUse/dataSync/'
lapp_sed l7-cleartext "app/src/main/res/xml/network_security_config.xml" 's#cleartextTrafficPermitted="false"#cleartextTrafficPermitted="true"#'
lapp_new l8-mutable labapp/engine/Planted.java 'package x; class Planted { int f = android.app.PendingIntent.FLAG_MUTABLE; Object o = android.app.PendingIntent.class; }'
lapp_new l8-no-immutable labapp/proc/Planted.java 'package x; class Planted { Object o = android.app.PendingIntent.getService(null, 0, null, 0); }'
lapp_new l8-implicit labapp/proc/Planted.java 'package x; class Planted { Object o = new android.content.Intent("x.y"); }'
lapp_new l9-log-engine labapp/engine/Planted.java 'package x; class Planted { void f() { android.util.Log.i("a", "b"); } }'
lapp_new l9-println labapp/proc/Planted.java 'package x; class Planted { void f() { System.out.println("x"); } }'
lapp_new l9-ui-log ui/LabUi.kt 'package com.xycs.vmbench
fun f() { android.util.Log.i("a", "b") }'
lapp_new l10-exit labapp/engine/Planted.java 'package x; class Planted { void f() { System.exit(1); } }'
lapp_new l10-kill labapp/proc/Planted.java 'package x; class Planted { void f() { android.os.Process.killProcess(1); } }'
lapp_new l11-fg-client labapp/client/Planted.java 'package x; class Planted { void f(android.app.Service s) { s.startForeground(1, null); } }'
lapp_new l11-fgs-proc labapp/proc/Planted.java 'package x; class Planted { void f(android.content.Context c) { c.startForegroundService(null); } }'
lapp_new l12-prefs labapp/proc/Planted.java 'package x; class Planted { void f(android.content.Context c) { c.getSharedPreferences("a", 0); } }'
lapp_new l13-androidid labapp/engine/Planted.java 'package x; class Planted { String s = "ANDROID_ID"; }'
lapp_new l13-procnet labapp/proc/Planted.java 'package x; class Planted { String s = "/proc/net/tcp"; }'
lapp_new l14-sendcommand labapp/engine/Planted.java 'package x; class Planted { void f(Object e) { sendCommand("x"); } }'
lapp_new l14-importapk labapp/proc/Planted.java 'package x; class Planted { String s = "importApk"; }'
lapp_new l14-engine-send labapp/engine/Planted.java 'package x; class Planted { void f(EngineFacade engine) { engine.send("x"); } }'
lapp_new l15-saveable ui/RemoteLabParts.kt 'package com.xycs.vmbench
fun f() { rememberSaveable { 1 } }'
lapp_new l15-toast ui/RemoteLabParts.kt 'package com.xycs.vmbench
fun f() { Toast.makeText(null, "x", 0) }'
lapp_new l15-dialog-token ui/RemoteLabParts.kt 'package com.xycs.vmbench
fun f(token: String) { AppState.alert("t", token) }'
lapp_new l15-no-secure ui/RemoteLabScreen.kt 'package com.xycs.vmbench
fun RemoteLabScreen() {}'
lapp_new l15-no-mask ui/SecretField.kt 'package com.xycs.vmbench
fun SecretField() {}'
lapp_new l16-handlers-engine labapp/engine/handlers/Planted.java 'package x; class Planted { Object o = VmEngine.class; }'
lapp_new l16-engine-store labapp/engine/Planted.java 'package x; class Planted { Object o = VmStore.class; }'
if [ "$lapp_ok" -eq 1 ]; then echo "  $lapp_n 个植入全部被抓到"; ok; else bad "Android 侧攻击面检查有漏网的植入"; fi

echo "== 3. 编译 Java（src + test） =="
mkdir -p "$OUT/classes" "$OUT/work"
SRCS=()
while IFS= read -r f; do SRCS+=("$f"); done < <(find "$LAB/src" "$LAB/test" -name '*.java' | sort)
if javac -encoding UTF-8 -Xlint:all -d "$OUT/classes" "${SRCS[@]}" 2>&1 | grep -v '^Picked up'; [ "${PIPESTATUS[0]}" -eq 0 ]; then ok; else bad "javac 编译失败"; fi

if [ "$fail" -eq 0 ]; then
  echo "== 4. Java 测试 =="
  while IFS= read -r t; do
    cls="${t#"$LAB/test/"}"; cls="${cls%.java}"; cls="${cls//\//.}"
    echo "-- $cls"
    EXTRA=()
    ran="$ran $cls "
    case "$cls" in
      *LabRedactorTest)
        [ -n "${LAB_REDACT_N:-}" ] && EXTRA+=("-Dlab.redact.n=$LAB_REDACT_N")
        [ -n "${LAB_REDACT_SEED:-}" ] && EXTRA+=("-Dlab.redact.seed=$LAB_REDACT_SEED") ;;
      *LabDiffFuzz)
        [ -n "${LAB_FUZZ_N:-}" ] && EXTRA+=("-Dlab.fuzz.n=$LAB_FUZZ_N")
        [ -n "${LAB_FUZZ_SEEDS:-}" ] && EXTRA+=("-Dlab.fuzz.seeds=$LAB_FUZZ_SEEDS") ;;
    esac
    if ${TMO[@]+"${TMO[@]}"} java "${JOPTS[@]}" -Dlab.tools="$TOOLS" -Dlab.work="$OUT/work" "${EXTRA[@]}" -cp "$OUT/classes" "$cls" 2>&1 | grep -v '^Picked up'; [ "${PIPESTATUS[0]}" -eq 0 ]; then ok; else bad "$cls"; fi
  done < <(find "$LAB/test" \( -name 'Lab*Test.java' -o -name 'Lab*Fuzz.java' \) | sort)
fi

if [ "$fail" -eq 0 ]; then
  # 这些测试一个都不能少（被删/改名后 check-lab 不应悄悄变绿）
  echo "== 5. 必跑的测试都跑了 =="
  missing=""
  for need in LabCanonTest LabActionsTableTest LabDiffFuzz LabRegistryTest LabVerifierTest LabSessionLedgerTest LabRedactorTest LabResultTest LabChannelTest LabExecutorTest LabE2ETest LabGitXlangTest LabLocalCommandTest; do
    case "$ran" in *".$need "*) ;; *) missing="$missing $need" ;; esac
  done
  if [ -z "$missing" ]; then ok; else bad "缺少测试:$missing"; fi

  # LabResultTest 写出的结果/命令（Java 签名）交给 Python 一侧再验一遍
  echo "== 6. 跨语言：Java 产物由 vmlab.py 验签 / 验 digest =="
  if [ -d "$OUT/work/xlang" ]; then
    if ${TMO[@]+"${TMO[@]}"} python3 -I -B "$TOOLS/lab_check_xlang.py" "$OUT/work/xlang"; then ok; else bad "lab_check_xlang.py"; fi
  else
    bad "LabResultTest 没有产出 xlang 目录"
  fi
fi

echo
if [ "$fail" -eq 0 ]; then echo "check-lab: 全部通过（$pass_steps 项）"; else echo "check-lab: $fail 项不通过"; fi
[ "$fail" -eq 0 ]
