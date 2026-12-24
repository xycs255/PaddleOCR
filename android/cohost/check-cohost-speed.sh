#!/usr/bin/env bash
# cohost-speed.c（同址快速路径的客户机测试程序）的编译 + 本机逻辑检查，一分钟以内。
#   1. NDK 静态 bionic arm64（进 vinit.cpio 的就是这个编法），-Wall -Wextra -Werror；有 aarch64 glibc 时也编一份
#   2. 本机（x86-64 或 arm64 Linux）静态编一份直接跑：它是普通 Linux 程序，不是虚拟机。
#      跑 12 遍（4 个并行 x 3 轮），每遍都必须退出 42。x86-64 上 arm64 专有的检查（regs、tls-swap 等）编译时去掉
#   3. 故意弄坏的几份（BREAK_TABLES）：remap-tables / populate-tables 必须报 WRONG、退出 43
# arm64 的那些检查只能在手机上跑，这里只核对汇编桩的机器码和 C 里的常量一致，hook-reloc 手写的指令反汇编后逐条对。
# 用法：check-cohost-speed.sh [--build-only]
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
SRC="$HERE/cohost-speed.c"
NDK="${ANDROID_NDK_HOME:-/opt/android-sdk/ndk/30.0.16248370}"
NB="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
OUT="$(mktemp -d)"
trap 'rm -rf "$OUT"' EXIT
W=(-static -O2 -Wall -Wextra -Werror)

"$NB/aarch64-linux-android30-clang" "${W[@]}" -o "$OUT/arm64" "$SRC"
echo "NDK arm64: ok"
# PEEKTEXT / POKETEXT 检查用的常量必须就是 pk_ppid 的头两条指令；libc 的 getppid 必须还是带 svc 的桩
dis() { "$NB/llvm-objdump" -d --disassemble-symbols="$1" "$OUT/arm64" | awk '/^ *[0-9a-f]+:/ { print $2 }'; }
[ "$(dis pk_ppid | head -2 | tr '\n' ' ')" = "d28015a8 d4000001 " ] || { echo "FAIL: pk_ppid 的机器码和 PK_ORIG 不一致"; exit 1; }
dis getppid | head -6 | grep -q d4000001 || { echo "FAIL: libc 的 getppid 里没有 svc"; exit 1; }
if [ -e /usr/aarch64-linux-gnu/lib/libc.a ]; then
  clang --target=aarch64-linux-gnu -fuse-ld=lld "${W[@]}" -o "$OUT/arm64-glibc" "$SRC"
  echo "glibc arm64: ok"
fi
CC="${CC:-clang}"; command -v "$CC" > /dev/null || CC=cc
"$CC" "${W[@]}" -o "$OUT/native" "$SRC" -lpthread
echo "native ($CC): ok"
# hook-reloc 的三种桩要长得像 libc 的（内核按这几条认），不然它测的就不是改写过的桩
for n in hk_a14:d4000001_b140041f_da809400 hk_a14_bti:d4000001_b140041f_da809400 hk_ndk:d4000001_b13ffc1f; do
  words="$(dis "${n%%:*}" | tr '\n' '_')"
  [[ "$words" =~ ^(d503245f_)?d2801368_${n#*:}_ ]] || { echo "FAIL: ${n%%:*} 的机器码不是 libc 桩的样子"; exit 1; }
done
# 它的跳转和搬指令：反汇编出来必须是这些（目标地址见 reloc_dump()）
"$CC" "${W[@]}" -DRELOC_DUMP -o "$OUT/dump" "$SRC" -lpthread
"$OUT/dump" > "$OUT/dump.s"
"$NB/clang" --target=aarch64-linux-gnu -c -o "$OUT/dump.o" "$OUT/dump.s"
"$NB/llvm-objdump" -d --no-show-raw-insn "$OUT/dump.o" | sed -n 's/^ *\([0-9a-f]*\):[[:space:]]*/\1 /p' | sed 's/ *\/\/.*//; s/ <.*//' | tr '\t' ' ' > "$OUT/dump.txt"
"$OUT/dump" | tr -d '\t' | sed 's/.inst //' | tr '\n' ' ' > "$OUT/dump.words"
diff - "$OUT/dump.txt" <<'EOT' || { echo "FAIL: hook-reloc 的指令编错了"; exit 1; }
0 ldr x17, 0x8
4 br x17
8
c udf #0x5566
10 adrp x17, 0xffffffffffff2000
14 add x17, x17, #0xabc
18 br x17
1c mov x8, #0x9b
20 svc #0
24 cmn x0, #0x1, lsl #12
28 cneg x0, x0, hi
2c ldr x17, 0x34
30 br x17
34
38 udf #0x55
3c mov x8, #0x9b
40 ldr x17, 0x48
44 br x17
48 b.mi 0xfffffffffffffa48
4c udf #0x55
50 cmn x0, #0xfff
54 b.hs 0x5c
58 b 0x6c
5c ldr x17, 0x64
60 br x17
64
68 udf #0x55
6c ldr x17, 0x74
70 br x17
74
78 udf #0x55
EOT
# 四个目标：直接给的；桩的第 16 字节处；改写过的 svc 跳去的槽；b.hs 的目标
for w in "0x778899aa 0x5566" "0x55001010 0x55" "0x54ffd004 0x55" "0x55001014 0x55"; do
  grep -q "0x58000051 0xd61f0220 $w" "$OUT/dump.words" || { echo "FAIL: 没有跳到 $w 的"; exit 1; }
done
echo "hook-reloc 的指令: ok"
for b in 1 2 3; do "$CC" "${W[@]}" -DBREAK_TABLES=$b -o "$OUT/break$b" "$SRC" -lpthread; done
[ "${1:-}" = --build-only ] && exit 0

bad=0
for b in "1 remap-tables" "2 remap-tables" "1 populate-tables" "2 populate-tables" "3 populate-tables"; do
  rc=0
  "$OUT/break${b% *}" 0 nospeed "${b#* }" > "$OUT/broken" 2>&1 || rc=$?
  [ "$rc" = 43 ] && grep -q "^cohost-speed: ${b#* }: WRONG .*4 MB in use: page" "$OUT/broken" && continue
  bad=$((bad + 1))
  echo "FAIL: 弄坏的第 $b 种没被发现（退出 $rc）"; cat "$OUT/broken"
done
run() {	# 编号 参数…：一遍，输出放文件
  local n=$1 rc=0; shift
  timeout 120 "$OUT/native" "$@" > "$OUT/log.$n" 2>&1 || rc=$?
  echo "$rc" > "$OUT/rc.$n"
}
for r in 0 1 2; do
  for j in 0 1 2 3; do
    if [ "$r$j" = 00 ]; then run 00 2 & else run "$r$j" 1 nospeed & fi
  done
  wait
done
for f in "$OUT"/rc.*; do
  n="${f##*.}"
  [ "$(cat "$f")" = 42 ] && continue
  bad=$((bad + 1))
  echo "FAIL: 第 $n 遍退出 $(cat "$f")"; grep -v ': ok$' "$OUT/log.$n" || true
done
# 那遍完整的：测速项都要在，最后一行是汇总
sp=$(grep -c '^SPEED [a-z0-9_]* -\{0,1\}[0-9.]*$' "$OUT/log.00" || true)
[ "$sp" -ge 17 ] || { bad=$((bad + 1)); echo "FAIL: 只有 $sp 行 SPEED"; cat "$OUT/log.00"; }
tail -1 "$OUT/log.00" | grep -q '^cohost-speed: [0-9]* checks, 0 failed$' || { bad=$((bad + 1)); echo "FAIL: 最后一行不是汇总"; }
tail -1 "$OUT/log.00"
[ "$bad" = 0 ] || exit 1
echo "cohost-speed: 12 遍都退出 42"
