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
  for need in LabCanonTest LabActionsTableTest LabDiffFuzz LabRegistryTest LabVerifierTest LabSessionLedgerTest LabRedactorTest LabResultTest LabChannelTest LabExecutorTest LabE2ETest LabGitXlangTest; do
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
