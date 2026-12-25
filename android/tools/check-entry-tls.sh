#!/bin/bash
# 编好的内核里，换线程指针（msr TPIDR_EL0）的函数自己不能碰 __thread 变量（补丁 0138）。
#
# 编译器把 TPIDR_EL0 当成常数：它可以在换之前就读好，换了以后接着用旧的。同址模式的入口就是这种函数，旧的那个是客户机的，
# 于是写 __thread 变量写进了客户机的内存。v146 就是这样：init 的启动参数表里「页大小」被改掉，虚拟机开不了机。
# C 源码看不出来，主机上的单元测试（tests/softipi）把线程指针换成了普通变量，也测不出来；只能看编出来的机器码。
#
# 规则：一个函数里有 msr TPIDR_EL0，就不能有 __thread 变量的重定位。要用的话放进单独的 noinline 函数。
# 没有 msr 的函数每次进来都重新读，不会错。
#
# 用法：tools/check-entry-tls.sh [内核编译目录]    默认 ../bench/uml/.work/android-bionic-lkm（build-app.sh 编的，编完自动查）
#       tools/check-entry-tls.sh --self-test       检查这个脚本自己：错的写法要报，对的写法不报
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
NDK="${NDK:-${ANDROID_HOME:-/opt/android-sdk}/ndk/30.0.16248370}"
NB="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"

scan() { # scan <.o>...   每个文件一行「switch <文件> <函数>」，有问题的再加一行「BAD …」
	local o
	for o in "$@"; do
		"$NB/llvm-objdump" -dr --no-show-raw-insn "$o" | awk -v o="$o" '
			function done_() { if (f != "" && sw) { print "switch", o, f; if (v != "") print "BAD", o, f ":" v } }
			/^[0-9a-f]+ <.*>:$/ { done_(); f = $2; sw = 0; v = ""; next }
			toupper($0) ~ /MSR[ \t]+TPIDR_EL0/ { sw = 1 }
			/R_AARCH64_TLS/ { if (index(v " ", " " $NF " ") == 0) v = v " " $NF }
			END { done_() }'
	done
}

if [ "${1:-}" = --self-test ]; then
	T="$(mktemp -d)"; trap 'rm -rf "$T"' EXIT
	cat > "$T/t.c" <<'C'
extern __thread int flag;
#ifdef GOOD
static __attribute__((noinline)) void set(int v) { flag = v; }
#else
static inline __attribute__((always_inline)) void set(int v) { flag = v; }
#endif
void entry(unsigned long host, void (*work)(void))
{
	unsigned long guest;

	asm volatile("mrs %0, tpidr_el0" : "=r" (guest));
	asm volatile("msr tpidr_el0, %0" : : "r" (host) : "memory");
	set(0);
	work();
	set(1);
	asm volatile("msr tpidr_el0, %0" : : "r" (guest) : "memory");
}
C
	for k in BAD GOOD; do "$NB/aarch64-linux-android30-clang" -O2 -fno-emulated-tls -D$k -c -o "$T/$k.o" "$T/t.c"; done
	scan "$T/BAD.o" | grep -q '^BAD .*flag' || { echo "FAIL: 错的写法没有报"; exit 1; }
	scan "$T/GOOD.o" | grep -q '^switch' || { echo "FAIL: 没认出换线程指针的函数"; exit 1; }
	! scan "$T/GOOD.o" | grep '^BAD' || { echo "FAIL: 对的写法报了"; exit 1; }
	echo "check-entry-tls: 自检通过"
	exit 0
fi

B=${1:-$HERE/../../bench/uml/.work/android-bionic-lkm}
[ -s "$B/arch/um/os-Linux/cohost.o" ] || { echo "no $B/arch/um/os-Linux/cohost.o (build-app.sh builds it)" >&2; exit 2; }
mapfile -t objs < <(find "$B/arch/um" "$B/arch/arm64/um" "$B/drivers/kpuml" -name '*.o' ! -name '*.mod.o' ! -name 'built-in*' 2>/dev/null | sort)
out="$(scan "${objs[@]}")"
# 五个入口一个都不能少：少了就是函数改名或者反汇编的写法变了，这个检查等于没查
for f in cohost_entry_handler cohost_async_handler cohost_fault_entry cohost_relay_entry cohost_enter_handler; do
	grep -q "^switch .*<$f>:$" <<< "$out" || { echo "FAIL: 没找到入口 $f，检查脚本要跟着改" >&2; exit 1; }
done
if grep '^BAD ' <<< "$out" >&2; then
	echo "FAIL: 上面的函数换了线程指针又自己用 __thread 变量，会写进客户机的内存（见这个脚本开头）" >&2
	exit 1
fi
echo "check-entry-tls: $(grep -c '^switch ' <<< "$out") 个换线程指针的函数，都不碰 __thread 变量"
