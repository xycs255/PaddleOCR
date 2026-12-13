#!/bin/bash
# check-gpuprobe.sh - GPU 直通 G0A 探针的云端自检（只编译 + 在 x86 host 上跑自己写的探针；
# 不开 QEMU / UML、不编内核；host 上没有 /dev/kgsl-3d0，所以本来就跑不到任何 kgsl 写操作）。
#
# 用法：bash bench/native/check-gpuprobe.sh [输出目录]    （默认 mktemp -d；产物不进仓库）
# 环境变量：NDK=<ndk 根目录>（默认 /opt/android-sdk/ndk/30.0.16248370）
# 任一步失败 -> 非零退出。
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
NDK="${NDK:-${ANDROID_HOME:-/opt/android-sdk}/ndk/30.0.16248370}"
T="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
SYSINC="$NDK/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/include"
OUT="${1:-$(mktemp -d)}"
mkdir -p "$OUT"
FAILED=0
fail() { echo "FAIL: $*" >&2; FAILED=1; }
ok() { echo "ok: $*"; }
must() { # must <正则> <文件> <说明>
  if grep -Eq -- "$1" "$2"; then ok "$3"; else fail "$3 (想要 /$1/ 出现在 $2)"; sed -n '1,12p' "$2" >&2; fi
}
mustnot() {
  if grep -Eq -- "$1" "$2"; then fail "$3 (不该出现 /$1/ 于 $2)"; else ok "$3"; fi
}
echo "输出目录：$OUT"

# ---------- 1) NDK 编译（-Werror） ----------
"$T/aarch64-linux-android23-clang" -O2 -Wall -Wextra -Werror -fPIE -pie -s -o "$OUT/libkgslprobe.so" "$HERE/kgslprobe.c"
ok "NDK 编 libkgslprobe.so（可执行）"
"$T/aarch64-linux-android29-clang" -O2 -Wall -Wextra -Werror -shared -fPIC -fvisibility=hidden -s -o "$OUT/libgpuprobe.so" "$HERE/gpuprobe_jni.c" -llog -ldl
ok "NDK 编 libgpuprobe.so（JNI）"

# ---------- 2) ELF 属性 ----------
"$T/llvm-readelf" -d "$OUT/libgpuprobe.so" | grep NEEDED > "$OUT/needed.txt" || true
if grep -Ev 'liblog\.so|libc\.so|libdl\.so|libm\.so' "$OUT/needed.txt" | grep -q .; then fail "libgpuprobe.so 的 NEEDED 超出 liblog/libc/libdl/libm"; cat "$OUT/needed.txt" >&2; else ok "libgpuprobe.so NEEDED 只有 liblog/libc/libdl"; fi
"$T/llvm-nm" -D --defined-only "$OUT/libgpuprobe.so" | awk '{print $3}' | sort > "$OUT/exports.txt"
if grep -Ev '^(JNI_OnLoad|Java_com_xycs_vmbench_GpuProbeNative_(abi|run|guardOff))$' "$OUT/exports.txt" | grep -q .; then fail "libgpuprobe.so 导出了多余符号"; cat "$OUT/exports.txt" >&2; else ok "libgpuprobe.so 只导出 Java_com_xycs_vmbench_GpuProbeNative_{abi,run,guardOff}"; fi
"$T/llvm-readelf" -h "$OUT/libkgslprobe.so" | grep -q 'Type:.*DYN' && ok "libkgslprobe.so 是 PIE（DYN）" || fail "libkgslprobe.so 不是 PIE"
"$T/llvm-readelf" -d "$OUT/libkgslprobe.so" | grep NEEDED | grep -Ev 'libc\.so|libdl\.so|libm\.so' | grep -q . && fail "libkgslprobe.so NEEDED 多余" || ok "libkgslprobe.so NEEDED 只有 libc/libdl"

# ---------- 3) host：kgslprobe（ASan + UBSan，-DKP_SELFTEST） ----------
gcc -std=gnu11 -Wall -Wextra -Werror -O1 -g -fsanitize=address,undefined -DKP_SELFTEST -o "$OUT/kp-host" "$HERE/kgslprobe.c"
ok "host gcc 编 kp-host（ASan/UBSan）"
export ASAN_OPTIONS=detect_leaks=0

run_kp() { # run_kp <输出> <环境...>  -- 参数：maps 预算
  local out="$1"; shift
  ( env "$@" timeout 60 "$OUT/kp-host" "${KP_ARGS[@]}" > "$out" 2> "$out.err" ) || true
}

KP_ARGS=(- 8000)
run_kp "$OUT/kp.normal.txt" X=1
n=$(wc -l < "$OUT/kp.normal.txt"); b=$(wc -c < "$OUT/kp.normal.txt")
[ "$n" -le 260 ] && [ "$b" -le 16384 ] && ok "正常输出行数 $n / 字节 $b 在上限内" || fail "正常输出超限 $n/$b"
tail -n1 "$OUT/kp.normal.txt" | grep -q '^G0 done checks=' && ok "末行是 G0 done" || fail "末行不是 G0 done"
must '^G0 PASS env.page page=4096 ' "$OUT/kp.normal.txt" "env.page PASS"
if [ ! -e /dev/kgsl-3d0 ]; then
  must '^G0 FAIL kgsl.open err=ENOENT' "$OUT/kp.normal.txt" "kgsl.open 在 host 上 FAIL ENOENT"
  for c in prop xperm mem ctx; do must "^G0 SKIP kgsl.$c reason=no_open" "$OUT/kp.normal.txt" "kgsl.$c SKIP no_open"; done
fi
must '^G0 (PASS|FAIL|SKIP) lib.core ' "$OUT/kp.normal.txt" "lib.core 有结论"
if [ ! -e /vendor/lib64/egl/libEGL_adreno.so ]; then
  must '^G0 SKIP lib.core reason=not_found ' "$OUT/kp.normal.txt" "host 上没有核心库 -> lib.core SKIP not_found（不是 PASS）"
fi
must '^G0 INFO dev.inventory ' "$OUT/kp.normal.txt" "dev.inventory 有输出"
mustnot '[^ -~]' "$OUT/kp.normal.txt" "输出全是可见 ASCII"
mustnot 'reason=no_result' "$OUT/kp.normal.txt" "没有 no_result"

# 故障注入：每种故障只丢这一项，后面的照常
KP_ARGS=(- 8000)
run_kp "$OUT/kp.segv.txt" KP_FAULT=env.page:segv
must '^G0 FAIL env.page signal=SIGSEGV via=child' "$OUT/kp.segv.txt" "SIGSEGV 被隔离并报告"
must '^G0 (PASS|FAIL|SKIP) lib.core ' "$OUT/kp.segv.txt" "SIGSEGV 之后 lib.core 照常跑"
run_kp "$OUT/kp.abort.txt" KP_FAULT=env.page:abort
must '^G0 FAIL env.page signal=SIGABRT' "$OUT/kp.abort.txt" "SIGABRT 被隔离并报告"
run_kp "$OUT/kp.sigsys.txt" KP_FAULT=env.page:sigsys
must '^G0 FAIL env.page signal=SIGSYS nr=[0-9]+ via=child' "$OUT/kp.sigsys.txt" "SIGSYS 带 syscall 号（seccomp 证据）"
must '^G0 (PASS|FAIL|SKIP) lib.core ' "$OUT/kp.sigsys.txt" "SIGSYS 之后 lib.core 照常跑"
run_kp "$OUT/kp.garbage.txt" KP_FAULT=env.page:garbage
mustnot 'linker: warning' "$OUT/kp.garbage.txt" "非 G0 行被丢弃"
mustnot 'G0 BOGUS' "$OUT/kp.garbage.txt" "未知状态行被丢弃"
mustnot 'checks=999' "$OUT/kp.garbage.txt" "子进程伪造的 done 被丢弃"
mustnot '.{201,}' "$OUT/kp.garbage.txt" "单行 <=200 字节"
must 'ctl.char a=\?+ b=2' "$OUT/kp.garbage.txt" "控制字符被替换成 ?"

# 挂起：父进程到期 SIGKILL，总耗时 < 总预算 + 1 s
KP_ARGS=(- 3000)
s=$(date +%s%N); run_kp "$OUT/kp.hang.txt" KP_FAULT=env.page:hang; e=$(date +%s%N)
ms=$(( (e - s) / 1000000 ))
must '^G0 FAIL env.page reason=timeout ms=2000' "$OUT/kp.hang.txt" "挂起被父进程超时杀掉"
[ "$ms" -lt 4000 ] && ok "挂起测试总耗时 ${ms} ms < 预算 3000 + 1000" || fail "挂起测试耗时 ${ms} ms"
s=$(date +%s%N); run_kp "$OUT/kp.spin.txt" KP_FAULT=env.page:spin; e=$(date +%s%N)
must '^G0 FAIL env.page reason=timeout' "$OUT/kp.spin.txt" "死等被超时处理"
# 断路器：kgsl.open 挂住 -> 其余 kgsl.* 全 SKIP prior_hang，lib.core 仍照跑
KP_ARGS=(- 8000)
run_kp "$OUT/kp.circuit.txt" KP_FAULT=kgsl.open:hang
for c in prop xperm mem ctx; do must "^G0 SKIP kgsl.$c reason=prior_hang" "$OUT/kp.circuit.txt" "断路器：kgsl.$c SKIP prior_hang"; done
must '^G0 (PASS|FAIL|SKIP) lib.core ' "$OUT/kp.circuit.txt" "断路器之后非 kgsl 检查照常跑"
# 预算耗尽：预算 1000ms，env.page 挂住 -> 后面的检查 SKIP budget
KP_ARGS=(- 1000)
run_kp "$OUT/kp.budget.txt" KP_FAULT=env.page:hang
must '^G0 SKIP .* reason=budget' "$OUT/kp.budget.txt" "预算耗尽后 SKIP budget"

# 刷屏：限流（行数 / 字节 / truncated），且后面的检查不被饿死
KP_ARGS=(- 8000)
run_kp "$OUT/kp.flood.txt" KP_FAULT=env.page:flood
n=$(wc -l < "$OUT/kp.flood.txt"); b=$(wc -c < "$OUT/kp.flood.txt")
[ "$n" -le 260 ] && [ "$b" -le 16384 ] && ok "刷屏后输出 $n 行 / $b 字节在上限内" || fail "刷屏后超限 $n/$b"
must '^G0 INFO truncated lines=[0-9]+' "$OUT/kp.flood.txt" "刷屏后出现 truncated"
must '^G0 (PASS|FAIL|SKIP) lib.core ' "$OUT/kp.flood.txt" "刷屏的检查没有饿死后面的检查"
tail -n1 "$OUT/kp.flood.txt" | grep -q '^G0 done' && ok "刷屏后仍有 G0 done" || fail "刷屏后没有 G0 done"

# ELF 解析：/bin/ls、截断、全零、e_phnum 巨大、偏移溢出、字符串表越界 …… 全部不崩、不越界
python3 -I - "$OUT/elf" <<'PYEOF'
import os, struct, sys
d = sys.argv[1]; os.makedirs(d, exist_ok=True)
b = open('/bin/ls', 'rb').read()
w = lambda n, x: open(os.path.join(d, n), 'wb').write(bytes(x))
w('ls', b); w('trunc64', b[:64]); w('trunc100', b[:100]); w('trunc2000', b[:2000]); w('zeros', bytes(5000)); w('empty', b'')
x = bytearray(b[:4096]); struct.pack_into('<H', x, 56, 65535); w('phnum65535', x)
x = bytearray(b[:4096]); struct.pack_into('<Q', x, 32, 2**63); w('phoffhuge', x)
x = bytearray(b[:4096]); struct.pack_into('<H', x, 54, 10); w('phentsize', x)
ph_off = struct.unpack_from('<Q', b, 32)[0]; n = struct.unpack_from('<H', b, 56)[0]
dyn = None
for i in range(n):
    t, fl, off, va, pa, fs, ms, al = struct.unpack_from('<IIQQQQQQ', b, ph_off + 56 * i)
    if t == 2:
        dyn = (off, fs, ph_off + 56 * i)
x = bytearray(b); struct.pack_into('<Q', x, dyn[2] + 32, 2**40); w('dynsize', x)
x = bytearray(b); struct.pack_into('<Q', x, dyn[2] + 8, 2**63 + 5); w('dynoff', x)
for name, tag, val in (('strtabbad', 5, 2**62), ('neededbad', 1, 2**40), ('strszbad', 10, 2**33)):
    x = bytearray(b)
    for k in range(0, dyn[1], 16):
        t, v = struct.unpack_from('<qQ', x, dyn[0] + k)
        if t == tag:
            struct.pack_into('<Q', x, dyn[0] + k + 8, val)
    w(name, x)
PYEOF
for f in "$OUT"/elf/*; do
  if timeout 20 "$OUT/kp-host" --selftest-elf "$f" > "$OUT/elf.out" 2> "$OUT/elf.err"; then
    grep -q 'elf.selftest' "$OUT/elf.out" && ok "ELF 解析 $(basename "$f") 不崩" || fail "ELF 解析 $(basename "$f") 没有结果"
    if [ -s "$OUT/elf.err" ]; then fail "ELF 解析 $(basename "$f") ASan/UBSan 报错"; cat "$OUT/elf.err" >&2; fi
  else fail "ELF 解析 $(basename "$f") 退出非零"; cat "$OUT/elf.err" >&2; fi
done
"$OUT/kp-host" --selftest-elf "$OUT/elf/ls" | grep -q 'elf.needed name=libc.so' && ok "ELF 解析 /bin/ls 读出 DT_NEEDED" || fail "ELF 解析 /bin/ls 没读出 DT_NEEDED"

# 厂商库闭包（KP_ROOT 把 /vendor 映射到临时目录；用 host 的 ELF 当「库」，只测路径 / 闭包 / 汇总逻辑）
R="$OUT/root"; rm -rf "$R"; mkdir -p "$R/vendor/lib64/hw" "$R/vendor/lib64/egl"
cp /bin/ls "$R/vendor/lib64/hw/vulkan.adreno.so"
cp /bin/true "$R/vendor/lib64/hw/mapper.qti.so"
cp "$(ldd /bin/ls | awk '/libselinux/{print $3; exit}')" "$R/vendor/lib64/libselinux.so.1"
cp "$(ldd /bin/ls | awk '/libc.so.6/{print $3; exit}')" "$R/vendor/lib64/libc.so.6"
printf '/vendor/lib64/hw/vulkan.adreno.so\n/vendor/lib64/hw/mapper.qti.so\n/etc/passwd\n/vendor/../etc/x\n/vendor/lib64/bad name.so\n' > "$OUT/maps.txt"
( KP_ROOT="$R" timeout 60 "$OUT/kp-host" "$OUT/maps.txt" 8000 > "$OUT/kp.lib.txt" 2> "$OUT/kp.lib.err" ) || true
must 'lib.inventory total=[0-9]+ readable=[0-9]+ .*maps_given=2 ' "$OUT/kp.lib.txt" "maps 里只收 /vendor 等合法路径（非法的被拒）"
must 'lib.file name=libselinux.so.1 .* src=needed' "$OUT/kp.lib.txt" "DT_NEEDED 闭包找到 vendor 里的依赖"
must '^G0 SKIP lib.core reason=not_found .*mapper=mapper.qti.so' "$OUT/kp.lib.txt" "lib.core 缺 EGL/GLES 时 SKIP not_found，且认出 mapper"
cp /bin/true "$R/vendor/lib64/egl/libEGL_adreno.so"; cp /bin/true "$R/vendor/lib64/egl/libGLESv2_adreno.so"
( KP_ROOT="$R" timeout 60 "$OUT/kp-host" "$OUT/maps.txt" 8000 > "$OUT/kp.lib2.txt" 2> "$OUT/kp.lib2.err" ) || true
must '^G0 PASS lib.core unreadable=none .*found=egl,gles,' "$OUT/kp.lib2.txt" "lib.core 有正面证据才 PASS"
mustnot '/etc/passwd' "$OUT/kp.lib.txt" "maps 之外的路径不进清单"

# ---------- 4) host：gpuprobe_jni.c（假 JNIEnv，-DGP_SELFTEST） ----------
HI="$OUT/hostinc"; mkdir -p "$HI/sys" "$HI/android"
printf '#define PROP_VALUE_MAX 92\nint __system_property_get(const char *name, char *value);\n' > "$HI/sys/system_properties.h"
printf '#define ANDROID_LOG_WARN 5\nint __android_log_print(int prio, const char *tag, const char *fmt, ...);\n' > "$HI/android/log.h"
GPFLAGS=(-std=gnu11 -Wall -Wextra -O1 -g -DGP_SELFTEST "-I$HI" "-I$HERE" -idirafter "$SYSINC" "-D__INTRODUCED_IN(x)=" "-D__RENAME(x)=" "-D_Nullable=" "-D_Nonnull=" "-D_Null_unspecified=")
gcc "${GPFLAGS[@]}" -fsanitize=address,undefined -o "$OUT/gp-host" "$HERE/gpuprobe_host_test.c" -ldl -lpthread
gcc "${GPFLAGS[@]}" -o "$OUT/gp-host-plain" "$HERE/gpuprobe_host_test.c" -ldl -lpthread   # seccomp 的 SIGSYS 与 ASan 不兼容，单独用无 sanitizer 版
ok "host gcc 编 gp-host（假 JNIEnv）"
mkdir -p "$OUT/g0out"
run_gp() { local bin="$1" out="$2" rounds="$3"; shift 3; ( env "$@" timeout 60 "$OUT/$bin" "$OUT/g0out" "$rounds" > "$out" 2> "$out.err" ) || true; }
run_gp gp-host "$OUT/gp.normal.txt" 1 X=1
must '^G0 INFO jni.env sdk=34 ' "$OUT/gp.normal.txt" "jni.env"
must '^G0 done checks=' "$OUT/gp.normal.txt" "gpuprobe 末行 G0 done"
mustnot '[^ -~]' "$OUT/gp.normal.txt" "gpuprobe 输出全是可见 ASCII"
b=$(wc -c < "$OUT/gp.normal.txt"); [ "$b" -le 12288 ] && ok "gpuprobe 输出 $b 字节 <= 12 KiB" || fail "gpuprobe 输出 $b 字节超限"
run_gp gp-host "$OUT/gp.segv.txt" 2 GP_FAULT=egl.info:segv
must '^G0 FAIL egl.info signal=SIGSEGV' "$OUT/gp.segv.txt" "进程内守卫拦下 SIGSEGV"
must '^G0 SKIP vk.info reason=guard_tripped' "$OUT/gp.segv.txt" "守卫触发后后面的步骤 SKIP"
must '^G0 SKIP jni.stage reason=guard_tripped_earlier' "$OUT/gp.segv.txt" "守卫触发后同进程再跑直接 SKIP"
run_gp gp-host "$OUT/gp.abort.txt" 1 GP_FAULT=vk.info:abort
must '^G0 FAIL vk.info signal=SIGABRT' "$OUT/gp.abort.txt" "进程内守卫拦下 SIGABRT"
run_gp gp-host-plain "$OUT/gp.sigsys.txt" 1 GP_FAULT=asurf.api:sigsys
must '^G0 FAIL asurf.api signal=SIGSYS nr=[0-9]+' "$OUT/gp.sigsys.txt" "进程内守卫拦下 SIGSYS 并给 nr"
( "$OUT/gp-host" /nonexistent-dir 1 > "$OUT/gp.baddir.txt" 2>&1 ) || true
must '^G0 FAIL jni.outdir' "$OUT/gp.baddir.txt" "outDir 不存在 -> jni.outdir"

if [ "$FAILED" -ne 0 ]; then echo "check-gpuprobe: 有失败项" >&2; exit 1; fi
echo "check-gpuprobe: 全部通过（产物在 $OUT）"
md5sum "$OUT/libkgslprobe.so" "$OUT/libgpuprobe.so"
