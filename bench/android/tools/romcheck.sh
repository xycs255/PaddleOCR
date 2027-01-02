#!/bin/bash
# 在电脑上跑「ROM 检查」（和 App 里是同一份代码）。要 JDK，和 Gradle 下载过的 xz、commons-compress、brotli（编过一次 App 就有）。
# 用法见 RomCheckCli.java。内存给 64 MB：手机上也只给它这么多，不够就是改坏了。
set -e
here=$(cd "$(dirname "$0")" && pwd)
src="$here/../app/src/main/java/com/xycs/vmbench/rom"
out="${ROMCHECK_OUT:-${TMPDIR:-/tmp}/romcheck-$(id -u)}"
cp=$(find "${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2" \( -name 'xz-1.10.jar' -o -name 'commons-compress-1.27.1.jar' -o -name 'commons-io-2.16.1.jar' -o -name 'commons-lang3-*.jar' -o -name 'dec-0.1.2.jar' \) | tr '\n' ':')
[ -n "$cp" ] || { echo "没找到 xz 和 commons-compress，先编一次 App" >&2; exit 2; }
if [ ! -f "$out/ok" ] || [ -n "$(find "$src" "$here/RomCheckCli.java" -newer "$out/ok")" ]; then
  rm -rf "$out"
  mkdir -p "$out"
  javac -encoding UTF-8 -Xlint:-options -source 11 -target 11 -cp "$cp" -d "$out" $(ls "$src"/*.java | grep -vE "/Rom(Adapt|Trial|Guard)\.java$") "$here/RomCheckCli.java"
  touch "$out/ok"
fi
exec java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -Dfile.encoding=UTF-8 -Dsun.jnu.encoding=UTF-8 -Xmx"${ROMCHECK_MEM:-64m}" -cp "$out:$cp" com.xycs.vmbench.rom.RomCheckCli "$@"
