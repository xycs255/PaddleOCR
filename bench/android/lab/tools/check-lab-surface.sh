#!/usr/bin/env bash
# 实验室（lab/）代码的「攻击面」静态检查：几条 grep 规则，把安全边界卡死在代码结构上。
# 用法：check-lab-surface.sh [LAB 目录]   默认是本脚本上一级（bench/android/lab）。
# 全部满足返回 0；有违反的列出文件:行并返回 1。纯 bash + grep，不碰网络、不编译。
#
# 规则（只扫 src/，即会进手机包的代码；test/ 里的假服务器必须能提到这些词，不扫）：
#   R1 不引用引擎实现类（VmEngine / VmStore / VmGfx）：:lab 进程只能经 EngineLink 接口碰引擎
#   R2 ProcessBuilder / ProcessHandle / Runtime.exec / 独立单词 su 只许出现在 RootProbe.java（还没写，写了也只能在那一个类）
#   R3 网络类只许在 GithubApi.java：任何含 URLConnection / Socket 的类名（HttpsURLConnection、DatagramSocket、SSLSocket、ServerSocket…）、
#      java.net.http / HttpClient / java.net.* / javax.net.*、openConnection / openStream / getContent(
#   R4 全仓库没有 DELETE（HTTP 方法、字符串、注释都不许出现），GithubApi 的方法枚举只有 GET 和 PUT
#   R5 GitHub 官方 API 主机名整个 src 里只出现一次，且在 GithubApi.java
#   R6 没有动态加载代码：DexClassLoader / PathClassLoader / URLClassLoader / System.load / loadLibrary / Class.forName / ScriptEngine
#   R7 没有明文 http:// 字面量；setInstanceFollowRedirects 只出现为 (false)
#   R8 设置 HTTP 请求头（setRequestProperty / addRequestProperty，Authorization 就是这么设的）只在 GithubApi.java
#   R9 没有 android. 包引用（lab 是纯 JDK，才能在 javac 下全量测试）
#   R10 没有 System.exit / Runtime.halt（库代码不许杀进程）、没有 setAccessible / java.lang.reflect / MethodHandle / .invoke(（不碰反射绕过）
set -u
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
LAB="${1:-$(cd "$HERE/.." && pwd)}"
SRC="$LAB/src"
[ -d "$SRC" ] || { echo "不通过：找不到 $SRC"; exit 2; }
bad=0
fail() { echo "违反 $1：$2"; bad=$((bad + 1)); }

# 在 src 下找 pattern，排除允许的文件（basename 列表，空格分隔）；有命中就报
rule() {  # rule <编号> <说明> <ERE> [允许的文件名...]
  local id="$1" what="$2" pat="$3"; shift 3
  local hits line f ok a
  hits="$(grep -rnE --include='*.java' -e "$pat" "$SRC" 2>/dev/null)"
  [ -z "$hits" ] && return 0
  while IFS= read -r line; do
    f="$(basename "${line%%:*}")"
    ok=0
    for a in "$@"; do [ "$f" = "$a" ] && ok=1; done
    [ "$ok" -eq 1 ] || fail "$id（$what）" "${line:0:160}"
  done <<< "$hits"
}

rule R1 "引擎实现类" '\b(VmEngine|VmStore|VmGfx)\b'
rule R2 "进程 / su" '\bProcessBuilder\b|\bProcessHandle\b|Runtime\.getRuntime\(\)\.exec|\.exec\(|\bsu\b' RootProbe.java
rule R3 "HTTP/套接字/网络类" 'URLConnection|java\.net\.|javax\.net\.|HttpClient|Socket|openConnection|openStream|getContent\(' GithubApi.java
rule R4 "DELETE" 'DELETE'
rule R6 "动态加载" 'DexClassLoader|PathClassLoader|URLClassLoader|InMemoryDexClassLoader|System\.load|loadLibrary|Class\.forName|ScriptEngine'
rule R7a "明文 http" 'http://'
rule R8 "设置请求头" '(set|add)RequestProperty|setRequestMethod|getOutputStream' GithubApi.java
rule R9 "android 包" '\bandroid\.[a-z]'
rule R10 "杀进程 / 反射绕过" 'System\.exit|Runtime\.getRuntime\(\)\.halt|\.halt\(|setAccessible|java\.lang\.reflect|MethodHandle|\.invoke\('

# R4 补：GithubApi 的方法枚举必须正好是 GET、PUT；setRequestMethod 只许传枚举名
API="$SRC/com/xycs/vmbench/lab/GithubApi.java"
if [ -f "$API" ]; then
  grep -qE 'enum Method \{ GET, PUT \}' "$API" || fail "R4（方法枚举）" "GithubApi.Method 必须正好是 { GET, PUT }"
  n="$(grep -c 'setRequestMethod' "$API")"
  [ "$n" -eq 1 ] || fail "R4（setRequestMethod）" "GithubApi 里 setRequestMethod 应只出现 1 次，实际 $n"
  grep -qE 'setRequestMethod\(method\.name\(\)\)' "$API" || fail "R4（setRequestMethod）" "setRequestMethod 只能传枚举 method.name()"
  grep -qE 'setInstanceFollowRedirects\(false\)' "$API" || fail "R7（重定向）" "GithubApi 必须 setInstanceFollowRedirects(false)"
fi
# R7 补：任何 setFollowRedirects / setInstanceFollowRedirects(true)
hits="$(grep -rnE --include='*.java' 'setFollowRedirects|setInstanceFollowRedirects\((true|[^f)])' "$SRC" 2>/dev/null)"
[ -z "$hits" ] || while IFS= read -r line; do fail "R7（重定向）" "${line:0:160}"; done <<< "$hits"

# R5：主机名整个 src 只出现一次，且在 GithubApi.java
hits="$(grep -rnF --include='*.java' 'api.github.com' "$SRC" 2>/dev/null)"
n=0; [ -z "$hits" ] || n="$(printf '%s\n' "$hits" | wc -l)"
if [ "$n" -ne 1 ]; then fail "R5（主机名）" "api.github.com 应恰好出现 1 次，实际 $n"; 
elif [ "$(basename "${hits%%:*}")" != "GithubApi.java" ]; then fail "R5（主机名）" "不在 GithubApi.java：${hits:0:160}"; fi

echo "check-lab-surface: $([ "$bad" -eq 0 ] && echo 通过 || echo "$bad 处违反")（扫描 $SRC）"
[ "$bad" -eq 0 ]
