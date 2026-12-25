#!/bin/bash
# 传感器垫片（vmsens.c、vinit 的 sensors_shim）的离线测试，不启动虚拟机。要 root（在自己的挂载空间里试绑定）。
# 用法：vmsens-test.sh [真的 android.hardware.sensors@2.1-impl.ranchu.so…]
#   给了真的驱动（debugfs -R "dump /vendor 里 lib64/hw 下的那个文件" vendor.img）就核对它的虚表和函数名还是不是认识的样子
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
F=(-O1 -g -Wall -Wextra -fPIC)
g++ "${F[@]}" -fvisibility=hidden -DHAL -shared -o "$T/hal.so" "$HERE/vmsens-test.cpp"
# 跳板是 arm64 汇编，电脑上换成同样意思的 x86-64 版（this、参数在 rdi/rsi/rdx/rcx，返回值的指针占了第一个）
cat > "$T/shim.c" <<'C'
#define _GNU_SOURCE
#define X86HOOK(name) __asm__(".globl hook_" #name "\nhook_" #name ":\n push %rdi\n push %rsi\n push %rdx\n push %rcx\n push %r8\n" \
    " mov %rsi,%rdi\n mov %rdx,%rsi\n mov %rcx,%rdx\n call note_" #name "\n pop %r8\n pop %rcx\n pop %rdx\n pop %rsi\n pop %rdi\n" \
    " mov orig_" #name "(%rip),%rax\n jmp *%rax\n"); __attribute__((visibility("hidden"))) void hook_##name(void);
#define VMSENS_HOOK X86HOOK
#include "vmsens.c"
C
gcc "${F[@]}" -fvisibility=hidden -shared -I"$HERE" -DSENS_ORIG="\"$T/hal.so\"" -o "$T/vmsens.so" "$T/shim.c" -ldl
g++ "${F[@]}" -o "$T/t" "$HERE/vmsens-test.cpp" -ldl
"$T/t" "$T/vmsens.so" "$T/hal.so"
"$T/t" "$T/vmsens.so" "$T/hal.so" refuse

# vinit 那一步
H=vendor/lib64/hw/android.hardware.sensors@2.1-impl.ranchu.so S=vendor/lib64/hw/local_time.default.so
cat > "$T/v.c" <<'C'
#define main vinit_main
#include "vinit.c"
#undef main
int main(void) { sensors_shim(); return 0; }
C
gcc -O1 -Wno-deprecated-declarations -Wno-unused-function -Wno-return-type -I"$HERE" -DNEWROOT='"/mnt"' -DCMDLINE_PATH="\"$T/cmdline\"" -DSENS_SHIM="\"$T/shim\"" -o "$T/v" "$T/v.c"
try() {  # 说明 命令行 期望的（驱动 备用位置）
  mkdir -p "$T/r/${H%/*}"; echo HAL > "$T/r/$H"; echo SPARE > "$T/r/$S"; echo SHIM > "$T/shim"; echo "$2" > "$T/cmdline"
  [ -z "${4:-}" ] || eval "$4"
  got=$(unshare -m sh -c 'mount --bind "$1" /mnt && mount -t tmpfs tmpfs /dev && "$2" >/dev/null 2>&1; cat /mnt/$3 /mnt/$4 2>/dev/null | tr "\n" " "' sh "$T/r" "$T/v" "$H" "$S")
  [ "$got" = "$3" ] && echo "  ok   $1" || { echo "失败 $1：$got"; exit 1; }
}
try "没让用：不动" "a=1 vm.sensorsx=1" "HAL SPARE "
try "关着：不动" "vm.sensors=0" "HAL SPARE "
try "打开：换上，原来的挪走" "a vm.sensors=1 b" "SHIM HAL "
try "没有备用位置：不动" "vm.sensors=1" "HAL " 'rm "$T/r/$S"'
try "没带垫片：不动" "vm.sensors=1" "HAL SPARE " 'rm "$T/shim"'

RE="$(ls -d "${ANDROID_HOME:-/opt/android-sdk}"/ndk/*/toolchains/llvm/prebuilt/linux-x86_64/bin | tail -1)/llvm-readelf"
for f; do
  "$RE" -W --dyn-syms -r "$f" > "$T/e"
  python3 -I - "$T/e" "$f" <<'P'
import re, sys
syms, rel = {}, []
for l in open(sys.argv[1]):
    w = l.split()
    if len(w) >= 8 and w[0].rstrip(':').isdigit() and w[6] != 'UND': syms[w[7].split('@')[0]] = (int(w[1], 16), int(w[2], 0))
    elif len(w) >= 4 and w[2].startswith('R_AARCH64_'): rel.append((int(w[0], 16), w[2], l.split(None, 4)[4].split()[0] if len(w) > 4 else w[3]))
vt, sz = syms['_ZTVN8goldfish15MultihalSensorsE']
P = '_ZN8goldfish15MultihalSensors'
for need in ('qemud_channel_open', 'qemud_channel_send', 'sensorsHalGetSubHal_2_1'): assert need in syms, need
for f in ('8activateEib', '5batchEill'):
    n = [(a - vt) // 8 for a, t, s in rel if vt <= a < vt + sz and (s == P + f or s == '%x' % syms[P + f][0])]
    assert len(n) == 1, (f, n)
    print('  ok   虚表第 %d 格是 %s（%s）' % (n[0], f, sys.argv[2]))
P
done
echo 全部通过
