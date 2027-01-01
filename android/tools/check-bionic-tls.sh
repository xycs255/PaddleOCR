#!/bin/bash
# 编好的内核里，客户机线程的宿主 TLS 装得下 bionic 的结构（arch/um/os-Linux/cohost.c 的 BIONIC_TLS_SPACE / BIONIC_THREAD_SPACE）。
#
# 内核给每个客户机线程手工拼一份宿主 TLS：一页放槽位、若干页放静态 TLS，再加 struct bionic_tls 和 pthread_internal_t 各一块。
# 这两个结构有多大只有 libc 自己知道，换了 NDK 就可能变大，那时线程会写到自己这块内存的外面，而编译和主机测试都看不出来。
# 所以链接以后从机器码里读出真实大小来比：
#   bionic_tls       __allocate_temp_bionic_tls 和 __free_temp_bionic_tls 里取整到页用的常数（大小减一），两处要一样
#   pthread_internal_t   主线程那份 main_thread 的符号大小；要和 pthread_create 从栈顶减掉的数一样
#   静态 TLS         PT_TLS 段，前面有 64 字节槽位
# 再算四样加起来是不是还在 32 KB 以内（order 3）：超了，线程栈池和省下的内存就都不对了。
#
# 用法：check-bionic-tls.sh [内核编译目录]    默认 ../bench/uml/.work/android-bionic-lkm（build-app.sh 编完自动跑，两三秒）
#       check-bionic-tls.sh --self-test [内核编译目录]   检查这个脚本自己：宏写小了要报
# 环境变量：KSRC=<内核源码>，默认编译目录旁边的 src；LINUX=<带符号的 linux>，默认编译目录里的；LIMIT_KB 默认 32
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
NDK="${NDK:-${ANDROID_HOME:-/opt/android-sdk}/ndk/30.0.16248370}"
NB="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
SELF=; [ "${1:-}" = --self-test ] && { SELF=1; shift; }
B="${1:-$HERE/../../bench/uml/.work/android-bionic-lkm}"
LINUX="${LINUX:-$B/linux}"
C="${KSRC:-$(dirname "$B")/src}/arch/um/os-Linux/cohost.c"
LIMIT_KB="${LIMIT_KB:-32}"
die() { echo "FAIL: check-bionic-tls: $*" >&2; exit 1; }
for f in "$LINUX" "$C"; do [ -s "$f" ] || die "没有 $f"; done
T="$(mktemp -d)"; trap 'rm -rf "$T"' EXIT

sym() { # sym <正则>   符号表里唯一一个名字对得上的：「地址 大小 名字」
	local r; r="$(grep -E " $1\$" "$T/nm" || true)"
	[ "$(grep -c . <<< "$r")" = 1 ] || die "符号 $1 不是正好一个，bionic 变了，这个脚本要跟着改"
	awk '{ print $1, $2, $NF }' <<< "$r"
}
dis() { "$NB/llvm-objdump" -d --no-show-raw-insn --disassemble-symbols="$1" "$LINUX"; }
macro() { # macro <源码> <宏名>   (16UL << 10) 这种写法
	local v; v="$(sed -n "s/^#define $2[[:space:]]*(\([0-9]*\)UL << 10).*/\1/p" "$1")"
	[ -n "$v" ] || die "$1 里没有 $2，或者写法变了"
	echo $((v << 10))
}

"$NB/llvm-nm" -S "$LINUX" | grep -E 'temp_bionic_tls|main_thread$| pthread_create$' > "$T/nm" || true
tls=
for f in _Z26__allocate_temp_bionic_tlsv _Z22__free_temp_bionic_tlsP10bionic_tls; do
	sym "$f" > /dev/null
	n="$(dis "$f" | sed -n 's/.*\tmov\tw[0-9]*, #0x[0-9a-f]* *\/\/ =\([0-9]*\)$/\1/p' | awk '$1 > 1023' | sort -u)"
	[ "$(grep -c . <<< "$n")" = 1 ] || die "$f 里认不出 bionic_tls 的大小（$(echo $n)）"
	[ -z "$tls" ] || [ "$tls" = $((n + 1)) ] || die "两处的 bionic_tls 大小不一样：$tls 和 $((n + 1))"
	tls=$((n + 1))
done
thread=$((16#$(sym '_ZL11main_thread' | cut -d' ' -f2)))
dis pthread_create > "$T/create"		# 不接管道：grep -q 早退会让 pipefail 当成失败
grep -qE "sub	x[0-9]+, x[0-9]+, #0x$(printf %x "$thread")( |\$)" "$T/create" ||
	die "pthread_create 没有从栈顶减 $thread：main_thread 的大小不能当 pthread_internal_t 的大小"
read -r seg align <<< "$("$NB/llvm-readelf" -lW "$LINUX" | awk '$1 == "TLS" { print $6, $NF }')"
[ -n "${align:-}" ] || die "没有 PT_TLS 段"
seg=$((seg)); align=$((align))
page() { echo $((($1 + 4095) & ~4095)); }

check() { # check <cohost.c>
	local a b near all
	a="$(macro "$1" BIONIC_TLS_SPACE)" b="$(macro "$1" BIONIC_THREAD_SPACE)"
	[ "$tls" -le "$a" ] || { echo "bionic_tls 要 $tls 字节，BIONIC_TLS_SPACE 只有 $a"; return 1; }
	[ "$thread" -le "$b" ] || { echo "pthread_internal_t 要 $thread 字节，BIONIC_THREAD_SPACE 只有 $b"; return 1; }
	near="$(macro "$1" BIONIC_THREAD_NEAR)"	# um_stackwin：它和静态 TLS 挤在第一页里，后面就是 bionic_tls
	[ "$thread" -le "$near" ] || { echo "pthread_internal_t 要 $thread 字节，BIONIC_THREAD_NEAR 只有 $near"; return 1; }
	all=$((4096 + $(page $(((64 + align - 1) / align * align + seg))) + a + b))
	[ "$all" -le $((LIMIT_KB << 10)) ] || { echo "一个线程的宿主 TLS 要 $all 字节，超过 $LIMIT_KB KB"; return 1; }
	echo "bionic_tls $tls / $a，pthread_internal_t $thread / $b，静态 TLS $seg，一个线程一共 $all 字节"
}

if [ -n "$SELF" ]; then
	try() { # try <说明> <sed>
		sed "$2" "$C" > "$T/c.c"
		cmp -s "$C" "$T/c.c" && die "自检「$1」什么都没改到"
		if m="$(check "$T/c.c")"; then die "自检「$1」没有报"; fi
		echo "自检：$1，报了：$m"
	}
	try "bionic_tls 的地方太小" 's/^\(#define BIONIC_TLS_SPACE[[:space:]]*(\)[0-9]*UL/\18UL/'
	try "pthread_internal_t 的地方太小" 's/^\(#define BIONIC_THREAD_SPACE[[:space:]]*(\)[0-9]*UL/\10UL/'
	try "pthread_internal_t 挤在第一页里放不下" 's/^\(#define BIONIC_THREAD_NEAR[[:space:]]*(\)[0-9]*UL/\10UL/'
	try "加起来超过一块" 's/^\(#define BIONIC_TLS_SPACE[[:space:]]*(\)[0-9]*UL/\132UL/'
	echo "check-bionic-tls: 自检通过"
	exit 0
fi
m="$(check "$C")" || die "$m"
echo "check-bionic-tls: $m"
