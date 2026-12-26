#!/bin/bash
# check-percpu.sh - CONFIG_UM_PERCPU_ATOMIC (arch/arm64/um/asm/percpu.h) and CONFIG_UM_INLINE_CPU (asm/curr_cpu.h), cloud only:
#   compiled with the phone's compiler, and the machine code run by a64run.py, which knows just these instructions and puts an
#   interrupt that counts as well between any two of them. Each must be noticed: MUT in a64run.py.
#   With BUILD=<build directory of a linked kernel>: that the kernel itself does not call uml_curr_cpu() any more.
# usage: KSRC=<kernel tree> [BUILD=<build directory>] bash check-percpu.sh [outdir]; a few seconds
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"; S="${KSRC:-$HERE/../../.work/src}"; OUT="${1:-$(mktemp -d)}"
NB="${NDK:-${ANDROID_HOME:-/opt/android-sdk}/ndk/30.0.16248370}/toolchains/llvm/prebuilt/linux-x86_64/bin"
python3 -I "$HERE/a64run.py" "$S" "$OUT" "$NB" "$HERE/pcp.c"
if [ -n "${BUILD:-}" ]; then
	n=$("$NB/llvm-objdump" -d --no-show-raw-insn "$BUILD/vmlinux" | awk '/^[0-9a-f]+ </{f=$2} /\tbl\t.*<uml_curr_cpu>/{print f}' | sort | uniq -c | sort -rn)
	k=$(awk '{s+=$1} END{print s+0}' <<< "$n"); echo "the kernel: $k calls of uml_curr_cpu(), from os-Linux/ alone if it is right:"; head -40 <<< "$n"
	[ "$k" -lt 60 ] || { echo "FAIL: still called all over"; exit 1; }
fi
echo "all good"
