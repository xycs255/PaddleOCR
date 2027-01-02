#!/bin/bash
# 内核里跑在宿主侧的代码（arch/um/os-Linux、*_user.c）按名字调 C 库的函数，可静态链接时内核自己有同名的就先接内核那个：
# v184 的 sync_file_range() 就这样接到了 fs/sync.c，写满 16 MB 就崩，离线测试连的是真 C 库，看不出来。
# 这里查编好的目标文件：宿主侧用到、内核和 C 库里都有的名字，除了下面这些用法一样的，一个都不许有。
# 用法：check-host-names.sh <内核编译目录>。撞上了就改用 syscall()，或者在 arch/um/Makefile 里给内核那个改名。
set -euo pipefail
B="$1"; NDK="${NDK:-${ANDROID_HOME:-/opt/android-sdk}/ndk/30.0.16248370}/toolchains/llvm/prebuilt/linux-x86_64"
NM="$NDK/bin/llvm-nm"; C="$NDK/sysroot/usr/lib/aarch64-linux-android/libc.a"
SAME=' abort snprintf sprintf sscanf strcasecmp strcat strlcat strncasecmp strncat strstr vsnprintf vsprintf vsscanf '
T="$(mktemp -d)"; trap 'rm -rf "$T"' EXIT
cd "$B"
find arch drivers fs -name '*.o' \( -path 'arch/um/os-Linux/*' -o -path 'arch/um/*_user.o' -o -path 'fs/hostfs/*_user.o' \) ! -name 'built-in*' > "$T/host"
[ "$(wc -l < "$T/host")" -ge 20 ] || { echo "FAIL: 宿主侧的目标文件只找到 $(wc -l < "$T/host") 个"; exit 1; }
tr '\n' '\0' < "$T/host" | xargs -0 "$NM" -u | awk 'NF==2 && $1=="U"{print $2}' | sort -u > "$T/use"
"$NM" --defined-only -g "$C" 2>/dev/null | awk '$2 ~ /^[TWi]$/{print $3}' | sort -u > "$T/libc"
find . -name '*.o' ! -name 'built-in*' ! -name 'vmlinux*' ! -name '.tmp_*' ! -name '*.mod.o' | sed 's|^\./||' | grep -vxFf "$T/host" | tr '\n' '\0' | xargs -0 "$NM" --defined-only -g 2>/dev/null |
	awk '$2 ~ /^[TW]$/{print $3}' | sort -u > "$T/kern"
bad=0
for n in $(comm -12 "$T/use" "$T/libc" | comm -12 - "$T/kern"); do
	[[ "$SAME" == *" $n "* ]] || { echo "FAIL: 宿主侧调的 $n() 会接到内核自己的同名函数"; bad=1; }
done
[ $bad = 0 ] || exit 1
echo "宿主侧的名字没有撞上内核的（查了 $(wc -l < "$T/use") 个）"
