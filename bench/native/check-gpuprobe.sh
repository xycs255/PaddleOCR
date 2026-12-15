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
# 因为环境缺东西而没跑的检查：不算失败，但要在最后大声列出来；GPUPROBE_STRICT=1 时有任何一项被跳过就以 3 退出
SKIPPED=()
skip() { SKIPPED+=("$*"); echo "SKIPPED: $*"; }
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
"$T/aarch64-linux-android29-clang" -O2 -Wall -Wextra -Werror -shared -fPIC -fvisibility=hidden -s -o "$OUT/libgputrace.so" "$HERE/gputrace_jni.c" -llog -ldl
ok "NDK 编 libgputrace.so（JNI，trace.real 工作负载 + seccomp 追踪核心）"
"$T/aarch64-linux-android29-clang" -O1 -g -Wall -Wextra -Werror -fsyntax-only -Wno-unused-function -D_GNU_SOURCE -x c "$HERE/gputrace_core.h"
ok "NDK 单独编 gputrace_core.h（aarch64 汇编桩 + BPF + 处理函数，-Werror）"

# ---------- 2) ELF 属性 ----------
"$T/llvm-readelf" -d "$OUT/libgpuprobe.so" | grep NEEDED > "$OUT/needed.txt" || true
if grep -Ev 'liblog\.so|libc\.so|libdl\.so|libm\.so' "$OUT/needed.txt" | grep -q .; then fail "libgpuprobe.so 的 NEEDED 超出 liblog/libc/libdl/libm"; cat "$OUT/needed.txt" >&2; else ok "libgpuprobe.so NEEDED 只有 liblog/libc/libdl"; fi
"$T/llvm-nm" -D --defined-only "$OUT/libgpuprobe.so" | awk '{print $3}' | sort > "$OUT/exports.txt"
if grep -Ev '^(JNI_OnLoad|Java_com_xycs_vmbench_GpuProbeNative_(abi|run|guardOff|surfLoop))$' "$OUT/exports.txt" | grep -q .; then fail "libgpuprobe.so 导出了多余符号"; cat "$OUT/exports.txt" >&2; else ok "libgpuprobe.so 只导出 Java_com_xycs_vmbench_GpuProbeNative_{abi,run,guardOff,surfLoop}"; fi
"$T/llvm-readelf" -d "$OUT/libgputrace.so" | grep NEEDED > "$OUT/needed-gt.txt" || true
if grep -Ev 'liblog\.so|libc\.so|libdl\.so|libm\.so' "$OUT/needed-gt.txt" | grep -q .; then fail "libgputrace.so 的 NEEDED 超出 liblog/libc/libdl/libm"; cat "$OUT/needed-gt.txt" >&2; else ok "libgputrace.so NEEDED 只有 liblog/libc/libdl（EGL / GLES / Vulkan / libandroid 全 dlopen）"; fi
"$T/llvm-nm" -D --defined-only "$OUT/libgputrace.so" | awk '{print $3}' | sort > "$OUT/exports-gt.txt"
if grep -Ev '^(JNI_OnLoad|Java_com_xycs_vmbench_GpuTraceNative_(abi|run|runG0c))$' "$OUT/exports-gt.txt" | grep -q .; then fail "libgputrace.so 导出了多余符号"; cat "$OUT/exports-gt.txt" >&2; else ok "libgputrace.so 只导出 Java_com_xycs_vmbench_GpuTraceNative_{abi,run,runG0c}"; fi
grep -q 'GpuTraceNative_run$' "$OUT/exports-gt.txt" && grep -q 'GpuTraceNative_runG0c$' "$OUT/exports-gt.txt" && grep -q 'GpuTraceNative_abi$' "$OUT/exports-gt.txt" && ok "libgputrace.so 导出了 abi / run / runG0c" || fail "libgputrace.so 缺 abi / run / runG0c 导出"
"$T/llvm-readelf" -h "$OUT/libkgslprobe.so" | grep -q 'Type:.*DYN' && ok "libkgslprobe.so 是 PIE（DYN）" || fail "libkgslprobe.so 不是 PIE"
"$T/llvm-readelf" -d "$OUT/libkgslprobe.so" | grep NEEDED | grep -Ev 'libc\.so|libdl\.so|libm\.so' | grep -q . && fail "libkgslprobe.so NEEDED 多余" || ok "libkgslprobe.so NEEDED 只有 libc/libdl"

# ---------- 3) host：kgslprobe（ASan + UBSan，-DKP_SELFTEST） ----------
gcc -std=gnu11 -Wall -Wextra -Werror -O1 -g -fsanitize=address,undefined -DKP_SELFTEST -pthread -o "$OUT/kp-host" "$HERE/kgslprobe.c"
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


# ---------- 3b) G0B：kgslprobe --g0b / --only=ramp ----------
# (a) host 没有 kgsl：门卫 kgsl.open FAIL，8 项全部 SKIP no_open，仍以 G0 done 结尾
KP_ARGS=(- 8000 --g0b)
run_kp "$OUT/kp.g0b.nokgsl.txt" X=1
if [ ! -e /dev/kgsl-3d0 ]; then
  must '^G0 FAIL kgsl.open err=ENOENT' "$OUT/kp.g0b.nokgsl.txt" "--g0b：host 无 kgsl -> kgsl.open FAIL ENOENT"
  for c in kgsl.prop.g0b kgsl.xperm.cal kgsl.ctx.vk kgsl.mem.matrix kgsl.svm kgsl.sync kgsl.wait heap.matrix; do
    must "^G0 SKIP $c reason=no_open" "$OUT/kp.g0b.nokgsl.txt" "--g0b：$c SKIP no_open"
  done
  mustnot '^G0 (PASS|INFO) env.page' "$OUT/kp.g0b.nokgsl.txt" "--g0b 只跑 G0B 的检查（不带 G0A 的 env.page）"
fi
tail -n1 "$OUT/kp.g0b.nokgsl.txt" | grep -q '^G0 done checks=' && ok "--g0b 末行是 G0 done" || fail "--g0b 末行不是 G0 done"

# (b) 假 kgsl 驱动（kgslprobe_host_test.c）：把 svm / sync / wait / matrix / heap / ramp 的逻辑真的跑一遍。
#     SVM 窗口 [64G,256G) 与 ASan 的影子内存撞车，所以逻辑测试用 UBSan 版；ASan 版用 FK_NO_SVM=1 跑其余部分查内存错误。
gcc -std=gnu11 -Wall -Wextra -Werror -O1 -g -fsanitize=undefined -pthread -o "$OUT/kp-fake" "$HERE/kgslprobe_host_test.c"
gcc -std=gnu11 -Wall -Wextra -Werror -O1 -g -fsanitize=address,undefined -pthread -o "$OUT/kp-fake-asan" "$HERE/kgslprobe_host_test.c"
ok "host gcc 编 kp-fake / kp-fake-asan（假 kgsl 驱动）"
FR="$OUT/fakeroot"; rm -rf "$FR"; mkdir -p "$FR/dev/dma_heap" "$FR/proc"
for n in system system-uncached qcom,system qcom,secure_display qcom,cma-secure qcom,tui qcom,qseecom qcom,camera; do : > "$FR/dev/dma_heap/$n"; done
printf 'MemTotal:       16000000 kB\nMemFree:         1000000 kB\nMemAvailable:   12000000 kB\n' > "$FR/proc/meminfo"
run_fk() { # run_fk <输出> <二进制> <参数串> <环境...>
  local out="$1" bin="$2" args="$3"; shift 3
  # shellcheck disable=SC2086
  ( env "$@" timeout 100 "$OUT/$bin" - 30000 $args > "$out" 2> "$out.err" ) || true
}
lim_ok() { # lim_ok <文件> <说明>
  local n b
  n=$(wc -l < "$1"); b=$(wc -c < "$1")
  [ "$n" -le 260 ] && [ "$b" -le 16384 ] && ok "$2 输出 $n 行 / $b 字节在上限内" || fail "$2 输出超限 $n/$b"
  if grep -Eq '[^ -~]' "$1"; then fail "$2 输出含非可见 ASCII"; else ok "$2 输出全是可见 ASCII"; fi
  if awk '{ if (length($0) > 200) bad = 1 } END { exit bad ? 0 : 1 }' "$1"; then fail "$2 有单行 > 200 字节"; else ok "$2 单行 <= 200 字节"; fi
  tail -n1 "$1" | grep -q '^G0 done checks=' && ok "$2 末行是 G0 done" || fail "$2 末行不是 G0 done"
}
KGSL_ASAN_ENV=(FK_NO_SVM=1 KP_ROOT="$FR" ASAN_OPTIONS=detect_leaks=0)
run_fk "$OUT/fk.normal.txt" kp-fake "--g0b" KP_ROOT="$FR" FK_ION=1
F="$OUT/fk.normal.txt"
lim_ok "$F" "假 kgsl --g0b"
must '^G0 PASS kgsl.open' "$F" "假 kgsl：kgsl.open PASS"
must '^G0 INFO kgsl.prop.gpu_va64_size ok=1 size=8 val=0x4000000000 expected_256g=1' "$F" "prop 0x2C：size=8，256G"
must '^G0 INFO kgsl.prop.g0b ok=7 err=0 va64=0x4000000000 va64_expected=1' "$F" "prop.g0b 汇总"
must '^G0 INFO kgsl.xperm.cal READ_CALIBRATED_TIMESTAMPS=EINVAL optional=1 denied=0' "$F" "xperm.cal：EINVAL 视为放行（optional）"
must '^G0 INFO kgsl.ctx.vk result=ok ' "$F" "ctx.vk result=ok"
must '^G0 PASS kgsl.mem.matrix ok=10/12 cpu_wb_4k=ok ' "$F" "mem.matrix：CPU_MAP+UNCACHED 不支持、其余 10/12"
must '^G0 INFO kgsl.mem.matrix.4k_cpu wc=ok wb=ok uc=alloc_EINVAL' "$F" "mem.matrix 4k_cpu 行"
must '^G0 PASS kgsl.svm in_ok=5/5 id_ok=5 lo=0x1000000000 hi=0x4000000000 ' "$F" "svm：5 个窗口内地址全 OK，二分得到 64G / 256G"
must '^G0 INFO kgsl.svm out_below=ENOMEM out_above=ENOMEM cross=ENOMEM unaligned=EINVAL len_mismatch=ERANGE partial=ERANGE' "$F" "svm：窗口外 / 跨界 ENOMEM、未对齐 EINVAL、len 不符 ERANGE"
must '^G0 INFO kgsl.svm align4k=4k align64k=64k align1m=1m align2m=2m remap_same=EBUSY remap_any=EBUSY' "$F" "svm：对齐按对象大小；再映射 EBUSY"
must '^G0 PASS kgsl.sync src_create=ok fence=ok signal=ok ' "$F" "sync：syncsource 往返 PASS"
must '^G0 INFO kgsl.sync tl_create=ok tl_fence=ok tl_signal=ok ' "$F" "sync：timeline 往返"
mustnot 'kgsl.sync .*(poll_timeouts=[1-9])' "$F" "sync：没有未被唤醒的轮次"
must '^G0 INFO kgsl.wait to1_p50_ms=[0-9.]+ .*tv0=EBUSY ' "$F" "wait：tv=0 -> EBUSY"
must '^G0 INFO kgsl.wait.restart_a sa_restart=1 ret=ETIMEDOUT .*retimed=1' "$F" "wait：SA_RESTART 下相对超时被重新计时"
must '^G0 INFO kgsl.wait.restart_b sa_restart=0 ret=EINTR ' "$F" "wait：无 SA_RESTART -> EINTR"
must '^G0 INFO heap.matrix.qcom_system open=ok alloc=ok mmap=ok sync=ok seek=[0-9]+ import=ok ' "$F" "heap：逐节点 open/alloc/mmap/sync/seek/import（逗号换成下划线）"
must '^G0 INFO heap.matrix.qcom_secure_display open=ok alloc=skipped_secure' "$F" "heap：secure 节点只 open 不 alloc"
must '^G0 INFO heap.matrix.qcom_tui open=ok alloc=skipped_policy' "$F" "heap：非 allowlist 节点（qcom,tui）只 open 不 alloc"
must '^G0 INFO heap.matrix.qcom_qseecom open=ok alloc=skipped_policy' "$F" "heap：qcom,qseecom 只 open 不 alloc"
must '^G0 INFO heap.matrix.qcom_camera open=ok alloc=skipped_policy' "$F" "heap：qcom,camera 只 open 不 alloc"
mustnot 'FK_FORBIDDEN_HEAP_ALLOC' "$F.err" "heap：对非 allowlist 节点没有发过任何 alloc ioctl"
must '^G0 INFO heap.matrix nodes=8 alloc_ok=3 import_ok=3 shim_backend=system,system-uncached' "$F" "heap：汇总与 shim_backend"
must '^G0 INFO heap.matrix.ion open=ok' "$F" "heap：/dev/ion 可开时有 open=ok"
# ASan 版（FK_NO_SVM）：其余逻辑无内存错误
run_fk "$OUT/fk.asan.txt" kp-fake-asan "--g0b" "${KGSL_ASAN_ENV[@]}"
lim_ok "$OUT/fk.asan.txt" "假 kgsl ASan --g0b"
if [ -s "$OUT/fk.asan.txt.err" ]; then fail "假 kgsl ASan 报错"; sed -n '1,20p' "$OUT/fk.asan.txt.err" >&2; else ok "假 kgsl ASan/UBSan 无报错"; fi
must '^G0 PASS kgsl.sync ' "$OUT/fk.asan.txt" "ASan 版 sync PASS"
# 驱动拒绝 / 不支持
run_fk "$OUT/fk.denysync.txt" kp-fake "--g0b" FK_DENY_SYNC=1 KP_ROOT="$FR"
must '^G0 FAIL kgsl.sync src_create=EACCES ' "$OUT/fk.denysync.txt" "SELinux 拒绝 syncsource -> FAIL，带 errno"
must '^G0 INFO kgsl.sync denied=SYNCSOURCE,TIMELINE' "$OUT/fk.denysync.txt" "sync 被拒时 denied= 点名"
mustnot 'kgsl.(wait|heap.matrix) reason=prior_hang' "$OUT/fk.denysync.txt" "sync 报告了 key=signal=... 不会被父进程当成崩溃（断路器不误触发）"
must '^G0 (INFO|PASS|FAIL) kgsl.wait ' "$OUT/fk.denysync.txt" "sync 被拒后 wait 仍照跑"
run_fk "$OUT/fk.novk.txt" kp-fake "--g0b" FK_NO_VK=1
must '^G0 INFO kgsl.ctx.vk result=fail err=EINVAL' "$OUT/fk.novk.txt" "VK 上下文被拒 -> result=fail err=EINVAL（INFO，不拉低整体）"
run_fk "$OUT/fk.alloclim.txt" kp-fake "--g0b" FK_ALLOC_LIMIT_MB=1
lim_ok "$OUT/fk.alloclim.txt" "分配上限 1 MB"
mustnot 'reason=prior_hang' "$OUT/fk.alloclim.txt" "分配上限：不触发断路器"
run_fk "$OUT/fk.nosvm.txt" kp-fake "--g0b" FK_NO_SVM=1
must '^G0 FAIL kgsl.svm in_ok=0/5 ' "$OUT/fk.nosvm.txt" "驱动不支持 USE_CPU_MAP -> svm FAIL（不是 PASS）"
run_fk "$OUT/fk.nokgsl.txt" kp-fake "--g0b" FK_NO_KGSL=1
must '^G0 SKIP kgsl.svm reason=no_open' "$OUT/fk.nokgsl.txt" "假驱动 ENOENT -> 其余 SKIP no_open"
run_fk "$OUT/fk.heapdeny.txt" kp-fake "--g0b" KP_ROOT="$FR" FK_HEAP_DENY=system
must '^G0 INFO heap.matrix.system open=EACCES' "$OUT/fk.heapdeny.txt" "dma-heap 节点 EACCES 被如实记录"
# 故障注入：新 id 上 segv / hang
run_fk "$OUT/fk.svmsegv.txt" kp-fake "--g0b" KP_FAULT=kgsl.svm:segv
must '^G0 FAIL kgsl.svm signal=SIGSEGV via=child' "$OUT/fk.svmsegv.txt" "kgsl.svm 内 SIGSEGV 被隔离"
must '^G0 SKIP kgsl.sync reason=prior_hang' "$OUT/fk.svmsegv.txt" "崩溃后其余 kgsl 检查 SKIP prior_hang（断路器）"
must '^G0 PASS kgsl.mem.matrix ' "$OUT/fk.svmsegv.txt" "崩溃之前的检查结果保留"
s=$(date +%s%N); run_fk "$OUT/fk.syncpanic.txt" kp-fake "--g0b" KP_FAULT=kgsl.sync:hang; e=$(date +%s%N)
ms=$(( (e - s) / 1000000 ))
must '^G0 FAIL kgsl.sync reason=timeout ms=4000' "$OUT/fk.syncpanic.txt" "kgsl.sync 挂住被父进程 4 s 超时杀掉"
must '^G0 SKIP kgsl.wait reason=prior_hang' "$OUT/fk.syncpanic.txt" "挂住之后 kgsl.wait SKIP prior_hang"
must '^G0 SKIP heap.matrix reason=prior_hang' "$OUT/fk.syncpanic.txt" "挂住之后 heap.matrix SKIP prior_hang"
[ "$ms" -lt 12000 ] && ok "挂住测试总耗时 ${ms} ms" || fail "挂住测试耗时 ${ms} ms"
run_fk "$OUT/fk.flood.txt" kp-fake "--g0b" KP_FAULT=kgsl.svm:flood
lim_ok "$OUT/fk.flood.txt" "svm 刷屏"
must '^G0 INFO truncated lines=[0-9]+' "$OUT/fk.flood.txt" "svm 刷屏后出现 truncated"
run_fk "$OUT/fk.garb.txt" kp-fake "--g0b" KP_FAULT=kgsl.svm:garbage
mustnot 'G0 BOGUS|checks=999' "$OUT/fk.garb.txt" "svm 垃圾输出被丢弃"
# 预算：给 1.5 s，svm 挂住 -> 之后全 SKIP（budget 或 prior_hang）
( KP_FAULT=kgsl.svm:hang timeout 30 "$OUT/kp-fake" - 1500 --g0b > "$OUT/fk.budget.txt" 2>&1 ) || true
must '^G0 (FAIL|SKIP) kgsl.svm ' "$OUT/fk.budget.txt" "小预算下 svm 有结论"
tail -n1 "$OUT/fk.budget.txt" | grep -q '^G0 done' && ok "小预算下仍以 G0 done 结尾" || fail "小预算末行不是 G0 done"

# (c) mem.ramp：--only=ramp --ramp-mib=N（假 meminfo 经 KP_ROOT）
run_fk "$OUT/fk.ramp.txt" kp-fake "--only=ramp --ramp-mib=128" KP_ROOT="$FR"
lim_ok "$OUT/fk.ramp.txt" "mem.ramp"
must '^G0 INFO mem.ramp limit_mb=128 step_mb=32 ' "$OUT/fk.ramp.txt" "ramp：上限 128 MB / 步长 32 MB"
must '^G0 PASS mem.ramp peak_mb=128 freed=ok avail_recovered=1 killed=0 stop=limit ' "$OUT/fk.ramp.txt" "ramp：到上限、全部释放、MemAvailable 恢复、killed=0"
mustnot 'kgsl.(prop|svm|sync)' "$OUT/fk.ramp.txt" "--only=ramp 不跑别的检查"
run_fk "$OUT/fk.ramp2.txt" kp-fake "--only=ramp --ramp-mib=512" KP_ROOT="$FR" FK_ALLOC_LIMIT_MB=64
must '^G0 (PASS|INFO|FAIL) mem.ramp .*peak_mb=64 .*stop=' "$OUT/fk.ramp2.txt" "ramp：驱动 ENOMEM 即停，peak 记录分配成功的部分"
mustnot 'stop=limit' "$OUT/fk.ramp2.txt" "ramp：因 ENOMEM 停，不是 limit"
printf 'MemTotal:       16000000 kB\nMemFree:          100000 kB\nMemAvailable:    3000000 kB\n' > "$FR/proc/meminfo"
run_fk "$OUT/fk.ramp3.txt" kp-fake "--only=ramp --ramp-mib=512" KP_ROOT="$FR"
must '^G0 (PASS|INFO|FAIL) mem.ramp .*stop=(low_avail|memavail|avail)' "$OUT/fk.ramp3.txt" "ramp：MemAvailable < 25% MemTotal 时不开始 / 即停"
run_fk "$OUT/fk.ramp4.txt" kp-fake "--only=ramp --ramp-mib=1" KP_ROOT="$FR"
must '^G0 INFO mem.ramp limit_mb=' "$OUT/fk.ramp4.txt" "ramp：过小的 --ramp-mib 取下限"
run_fk "$OUT/fk.rampsegv.txt" kp-fake "--only=ramp --ramp-mib=128" KP_FAULT=mem.ramp:segv
must '^G0 FAIL mem.ramp signal=SIGSEGV' "$OUT/fk.rampsegv.txt" "ramp 子进程崩溃被隔离"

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
# G0B 勘误 + gpu 变体 + surf.loop（host 没有 AHB / libandroid：失败路径不崩，格式正确）
must '^G0 (FAIL|SKIP) ahb.alloc ' "$OUT/gp.normal.txt" "host 无 AHB：ahb.alloc FAIL/SKIP（不崩）"
must '^G0 SKIP ahb.alloc.gpu reason=no_symbols' "$OUT/gp.normal.txt" "ahb.alloc.gpu 无符号时 SKIP"
must '^G0 SKIP ahb.dmabuf.gpu reason=no_ahb' "$OUT/gp.normal.txt" "ahb.dmabuf.gpu 无 AHB 时 SKIP"
must '^G0 SKIP ahb.kgsl_import.gpu reason=no_dmabuf' "$OUT/gp.normal.txt" "ahb.kgsl_import.gpu 无 dma-buf 时 SKIP"
must '^G0 SKIP ahb.kgsl_import reason=no_dmabuf' "$OUT/gp.normal.txt" "ahb.kgsl_import 无 dma-buf 时 SKIP"
run_gp gp-host "$OUT/gp.gpufault.txt" 1 GP_FAULT=ahb.dmabuf.gpu:segv
must '^G0 FAIL ahb.dmabuf.gpu signal=SIGSEGV' "$OUT/gp.gpufault.txt" "gpu 变体的步骤也在守卫里"
( "$OUT/gp-host" --surf-loop > "$OUT/gp.surf.txt" 2>"$OUT/gp.surf.err" ) || fail "surfLoop host 调用失败"
must '^G0 SKIP surf.loop reason=no_symbols missing=libandroid.so' "$OUT/gp.surf.txt" "surfLoop mode 0：无 libandroid.so -> SKIP no_symbols"
must '^G0 INFO surf.loop fps60=na reason_fps60=no_symbols' "$OUT/gp.surf.txt" "surfLoop mode 1：fps60=na"
mustnot '^G0 done' "$OUT/gp.surf.txt" "surfLoop 不输出 G0 done"
( "$OUT/gp-host" --surf-stats > "$OUT/gp.surfstats.txt" 2>"$OUT/gp.surfstats.err" ) || fail "surf 统计自测失败"
must '^G0 INFO surf.loop.default hz=120 frames=300 submitted=300 completes=300 releases=298 latch_p50_ms=8.3 latch_p95_ms=8.3 latch_p99_ms=8.3 over2x=1 p2r_p50_ms=24.0 p2r_p99_ms=24.0 fr_ret=na eff_hz=120.0' "$OUT/gp.surfstats.txt" "surf 统计：120 Hz、一次 25 ms 卡顿 -> over2x=1（单个离群值不到 p99）"
must '^G0 INFO surf.loop.default skipped=0 fill_err=0 pass60=1 relcb=1 fr_txn=0 dur_ms=2600 intervals=299' "$OUT/gp.surfstats.txt" "surf 统计：pass60=1"
must '^G0 INFO surf.loop.fps60 hz=0 frames=0 submitted=0 completes=0 releases=0 latch_p50_ms=na latch_p95_ms=na latch_p99_ms=na over2x=0 p2r_p50_ms=na p2r_p99_ms=na fr_ret=0 eff_hz=na' "$OUT/gp.surfstats.txt" "surf 统计：空数据不除零"
mustnot '.{201,}' "$OUT/gp.surfstats.txt" "surf 明细行 <= 200 字节"
if [ -s "$OUT/gp.surfstats.err" ] || [ -s "$OUT/gp.surf.err" ]; then fail "surf 自测 ASan/UBSan 报错"; cat "$OUT/gp.surfstats.err" "$OUT/gp.surf.err" >&2; else ok "surf 自测无 sanitizer 报错"; fi
( "$OUT/gp-host" --fence-own > "$OUT/gp.fence.txt" 2>"$OUT/gp.fence.err" ) || true
must '^fence_own ok$' "$OUT/gp.fence.txt" "sl_fill：fence 只关一次（lock 收到 -1，不会重复 close 到别人的 fd）"
[ -s "$OUT/gp.fence.err" ] && { fail "fence_own 有 sanitizer 报错"; head -20 "$OUT/gp.fence.err" >&2; } || ok "fence_own 无 sanitizer 报错"
( "$OUT/gp-host" /nonexistent-dir 1 > "$OUT/gp.baddir.txt" 2>&1 ) || true
must '^G0 FAIL jni.outdir' "$OUT/gp.baddir.txt" "outDir 不存在 -> jni.outdir"

# ---------- 5) host：gputrace_core.h / gputrace_jni.c（x86_64 syscall 桩 + 真 seccomp TRAP） ----------
GTFLAGS=("${GPFLAGS[@]}")
gcc "${GTFLAGS[@]}" -Werror -fsanitize=address,undefined -o "$OUT/gt-pure" "$HERE/gputrace_host_test.c" -ldl -lpthread
gcc "${GTFLAGS[@]}" -Werror -o "$OUT/gt-plain" "$HERE/gputrace_host_test.c" -ldl -lpthread   # seccomp 的 SIGSYS / 汇编桩与 ASan 不兼容：无 sanitizer 版
ok "host gcc 编 gt-pure（ASan/UBSan）/ gt-plain（真 seccomp）"
"$OUT/gt-pure" --pure > "$OUT/gt.pure.txt" 2> "$OUT/gt.pure.err" && must '^pure ok$' "$OUT/gt.pure.txt" "gputrace 纯逻辑自测通过（直方图 / 已知表对账 / 聚合 / 估计 / 格式上限）" || { fail "gputrace --pure 失败"; cat "$OUT/gt.pure.err" >&2; }
[ -s "$OUT/gt.pure.err" ] && { fail "gputrace --pure 有 stderr 输出（sanitizer 或检查失败）"; head -20 "$OUT/gt.pure.err" >&2; } || ok "gputrace --pure 无 sanitizer 报错"
( timeout 120 "$OUT/gt-plain" --trap > "$OUT/gt.trap.txt" 2> "$OUT/gt.trap.err" ) || true
must '^trap ok$' "$OUT/gt.trap.txt" "gputrace 真 seccomp 自测通过（计数 / errno 透传 / type 白名单 / 线程继承 / 外来 SIGSYS / 事件环溢出）"
[ -s "$OUT/gt.trap.err" ] && { fail "gputrace --trap 失败"; head -20 "$OUT/gt.trap.err" >&2; } || ok "gputrace --trap 无失败项"
mkdir -p "$OUT/gtrun"
for f in none segv abort hang; do
  rm -rf "$OUT/gtrun/$f"; mkdir -p "$OUT/gtrun/$f"
  ( GT_FAULT=$f timeout 60 "$OUT/gt-plain" --run "$OUT/gtrun/$f" > "$OUT/gt.run.$f.txt" 2> "$OUT/gt.run.$f.err" ) || true
done
must '^G0 (PASS|FAIL) trace.real proc=ok filt=ok ' "$OUT/gt.run.none.txt" "trace run：host 上流程走完，trace.real 行格式对"
must '^G0 SKIP trace.real reason=reentry' "$OUT/gt.run.none.txt" "trace run：同进程再入被拒（SKIP reentry）"
must '^G0 FAIL trace.gl .*reason=no_symbols' "$OUT/gt.run.none.txt" "trace run：host 无 EGL -> trace.gl FAIL no_symbols（不崩）"
mustnot '^G0 done' "$OUT/gt.run.none.txt" "trace run：不输出 G0 done（由 App 侧合并）"
mustnot '[^ -~]' "$OUT/gt.run.none.txt" "trace run：输出全是可见 ASCII"
mustnot '.{201,}' "$OUT/gt.run.none.txt" "trace run：每行 <= 200 字节"
must '^G0 (PASS|FAIL) trace.real ' "$OUT/gtrun/none/trace-lines.txt" "trace run：trace-lines.txt 落盘"
[ -s "$OUT/gtrun/none/trace.txt" ] && [ "$(wc -c < "$OUT/gtrun/none/trace.txt")" -le 262144 ] && ok "trace run：trace.txt 落盘且 <= 256 KB" || fail "trace.txt 缺失或超限"
must 'reason=crash signal=SIGSEGV' "$OUT/gtrun/segv/trace-lines.txt" "崩溃路径：工作线程 SIGSEGV -> 看门狗写出 trace-lines.txt 并 _exit（reason=crash signal=SIGSEGV）"
must 'reason=crash signal=SIGABRT' "$OUT/gtrun/abort/trace-lines.txt" "崩溃路径：SIGABRT 同上"
must '^G0 FAIL trace.real .*reason=timeout' "$OUT/gt.run.hang.txt" "超时路径：工作线程挂死 -> 协调线程到预算返回 reason=timeout"
must 'reason=timeout' "$OUT/gtrun/hang/trace-lines.txt" "超时路径：trace-lines.txt 同样落盘"
for f in none segv abort hang; do
  if grep -Eq 'AddressSanitizer|runtime error' "$OUT/gt.run.$f.err" 2>/dev/null; then fail "trace run $f 有 sanitizer 报错"; fi
done

# ---------- 5b) G0C：trace 的 runG0c（GL / VK 场景）host 回归 ----------
GT_DUMP=1 "$OUT/gt-pure" --pure > /dev/null 2> "$OUT/gt.g0b.dump" || true
if diff -q "$OUT/gt.g0b.dump" "$HERE/testdata/gt-g0b-golden.txt" > /dev/null; then ok "G0B 回归：聚合输出与 testdata/gt-g0b-golden.txt 逐字节一致（G0C 改动没动 G0B 行）"; else fail "G0B 回归：聚合输出与 golden 不一致"; diff "$OUT/gt.g0b.dump" "$HERE/testdata/gt-g0b-golden.txt" | head -10 >&2; fi
for f in none segv abort hang; do
  rm -rf "$OUT/gtrun/g0c-$f"; mkdir -p "$OUT/gtrun/g0c-$f"
  ( GT_FAULT=$f timeout 60 "$OUT/gt-plain" --run-g0c "$OUT/gtrun/g0c-$f" 3 6000 > "$OUT/gt.g0c.$f.txt" 2> "$OUT/gt.g0c.$f.err" ) || true
  [ -s "$OUT/gt.g0c.$f.err" ] && grep -Eq 'AddressSanitizer|runtime error' "$OUT/gt.g0c.$f.err" && fail "runG0c $f 有 sanitizer 报错"
done
must '^G0 (PASS|FAIL) trace.g0c.run proc=ok filt=ok ' "$OUT/gt.g0c.none.txt" "runG0c：host 上流程走完，trace.g0c.run 行格式对"
must '^G0 FAIL trace.g0c.gl .*reason=no_symbols' "$OUT/gt.g0c.none.txt" "runG0c：host 无 EGL -> trace.g0c.gl FAIL no_symbols（不崩）"
must '^G0 FAIL trace.g0c.vk .*reason=vk_dlopen' "$OUT/gt.g0c.none.txt" "runG0c：host 无 libvulkan -> trace.g0c.vk FAIL vk_dlopen"
must '^G0 SKIP trace.g0c.run reason=reentry' "$OUT/gt.g0c.none.txt" "runG0c：同进程再入被拒"
mustnot '^G0 done' "$OUT/gt.g0c.none.txt" "runG0c：不输出 G0 done（由 App 侧合并）"
mustnot '[^ -~]' "$OUT/gt.g0c.none.txt" "runG0c：输出全是可见 ASCII"
mustnot '.{201,}' "$OUT/gt.g0c.none.txt" "runG0c：每行 <= 200 字节"
for f in trace-lines.txt trace.txt maps-vendor.txt; do [ -f "$OUT/gtrun/g0c-none/$f" ] && ok "runG0c：$f 落盘" || fail "runG0c：缺 $f"; done
must 'reason=crash signal=SIGSEGV' "$OUT/gtrun/g0c-segv/trace-lines.txt" "runG0c 崩溃路径：SIGSEGV -> trace-lines.txt 含 reason=crash signal=SIGSEGV"
must 'reason=crash signal=SIGABRT' "$OUT/gtrun/g0c-abort/trace-lines.txt" "runG0c 崩溃路径：SIGABRT 同上"
must '^G0 FAIL trace.g0c.run .*reason=timeout' "$OUT/gt.g0c.hang.txt" "runG0c 超时路径：挂死 -> reason=timeout"
must 'reason=timeout' "$OUT/gtrun/g0c-hang/trace-lines.txt" "runG0c 超时路径：trace-lines.txt 同样落盘"
if ldconfig -p 2>/dev/null | grep -q 'libvulkan_lvp' && ldconfig -p 2>/dev/null | grep -q 'libEGL.so.1' && ldconfig -p 2>/dev/null | grep -q 'libGLESv2.so.2'; then
  rm -rf "$OUT/gtrun/g0c-real"; mkdir -p "$OUT/gtrun/g0c-real"
  ( GT_REAL_LIBS=1 EGL_PLATFORM=surfaceless GT_G0C_DL_MS=120000 timeout 240 "$OUT/gt-plain" --run-g0c "$OUT/gtrun/g0c-real" 3 60000 > "$OUT/gt.g0c.real.txt" 2> "$OUT/gt.g0c.real.err" ) || true
  must '^G0 PASS trace.g0c.gl result=ok .*ok=120 readback=ok ' "$OUT/gt.g0c.real.txt" "runG0c 真库（Mesa llvmpipe）：GL 场景 120 帧、回读 ok"
  must '^G0 PASS trace.g0c.vk result=ok .*ok=120 readback=ok ' "$OUT/gt.g0c.real.txt" "runG0c 真库（lavapipe）：VK 场景 120 帧、回读 ok"
  mustnot '.{201,}' "$OUT/gt.g0c.real.txt" "runG0c 真库：每行 <= 200 字节"
  mustnot '^G0 FAIL (trace|bo|ctx|vk\.(dev|enum|ext))' "$OUT/gt.g0c.real.txt" "runG0c 真库：trace / 枚举没有 FAIL 行（vk.chk.e0 在 lavapipe 上缺扩展是预期的 FAIL）"
else
  skip "runG0c 真库场景（GL / Vulkan 各 120 帧对着 Mesa llvmpipe / lavapipe 跑）：host 没装 Mesa / lavapipe。帧边界和 BO 记账只由 gputrace_host_test.c 的假 kgsl 单元测试覆盖，没有对着真驱动验证"
fi
# shader：重新生成 gputrace_spv.h 并 diff；SPIR-V 校验
SPVT="$NDK/shader-tools/linux-x86_64"
if [ -x "$SPVT/glslc" ]; then
  NDK="$NDK" bash "$HERE/tools/gen-spv.sh" "$OUT/gputrace_spv.regen.h"
  if diff -q "$OUT/gputrace_spv.regen.h" "$HERE/gputrace_spv.h" > /dev/null; then ok "gputrace_spv.h 与 shaders/ 重新生成的一致"; else fail "gputrace_spv.h 与 shaders/ 不同步（跑 tools/gen-spv.sh）"; fi
  for n in quad.vert text.vert tex.frag glyph.frag sdf.frag; do
    "$SPVT/glslc" --target-env=vulkan1.0 -O -o "$OUT/$n.spv" "$HERE/shaders/$n"
    "$SPVT/spirv-val" --target-env vulkan1.0 "$OUT/$n.spv" && ok "spirv-val vulkan1.0：$n" || fail "spirv-val 失败：$n"
  done
else
  skip "SPIR-V 重新生成与校验：NDK 没有 shader-tools"
fi
"$T/aarch64-linux-android29-clang" -O1 -Wall -Wextra -Werror -fsyntax-only -Wno-unused-function -x c "$HERE/gputrace_jni.c"
ok "NDK -fsyntax-only gputrace_jni.c（含 g0c / gl / vk / spv 头）"

# ---------- 6) G0C lib.abi：libgpuabi.so（可执行，ELF/ABI 静态分析） ----------
"$T/aarch64-linux-android23-clang" -O2 -Wall -Wextra -Werror -fPIE -pie -s -o "$OUT/libgpuabi.so" "$HERE/gpuabi.c"
ok "NDK 编 libgpuabi.so（可执行，-Werror）"
"$T/aarch64-linux-android23-clang" -O2 -Wall -Wextra -Werror -fPIE -pie -s -DGA_P2 -o "$OUT/libgpuabi-p2.so" "$HERE/gpuabi.c"
ok "NDK 编 libgpuabi.so 带 -DGA_P2（--ref 路径也过 -Werror）"
"$T/llvm-readelf" -h "$OUT/libgpuabi.so" | grep -q 'Type:.*DYN' && ok "libgpuabi.so 是 PIE（DYN）" || fail "libgpuabi.so 不是 PIE"
"$T/llvm-readelf" -d "$OUT/libgpuabi.so" | grep NEEDED > "$OUT/needed-ga.txt" || true
if grep -Ev 'libc\.so|libdl\.so|libm\.so' "$OUT/needed-ga.txt" | grep -q .; then fail "libgpuabi.so 的 NEEDED 超出 libc/libdl/libm"; cat "$OUT/needed-ga.txt" >&2; else ok "libgpuabi.so NEEDED 只有 libc/libdl"; fi
python3 -I "$HERE/tools/ref_hash.py" --vectors > "$OUT/ga.vectors.txt" 2>&1 && ok "ref_hash.py FNV-1a 向量通过" || { fail "ref_hash.py --vectors 失败"; cat "$OUT/ga.vectors.txt" >&2; }
python3 -I "$HERE/tools/gen-abi-intro.py" "$NDK" > "$OUT/abi_intro.regen.h"
if diff -q "$OUT/abi_intro.regen.h" "$HERE/abi_intro.h" > /dev/null; then ok "abi_intro.h 与 NDK 重新生成的一致"; else fail "abi_intro.h 与 NDK 不同步（跑 tools/gen-abi-intro.py）"; fi
GAFLAGS=(-std=gnu11 -Wall -Wextra -Werror -O1 -g -DGA_SELFTEST -DGA_P2)
gcc "${GAFLAGS[@]}" -fsanitize=address,undefined -o "$OUT/ga-host" "$HERE/gpuabi.c"
gcc "${GAFLAGS[@]}" -o "$OUT/ga-host-plain" "$HERE/gpuabi.c"
gcc -std=gnu11 -Wall -Wextra -Werror -O1 -g -fsanitize=address,undefined -o "$OUT/ga-mkelf" "$HERE/gpuabi_mkelf.c"
ok "host gcc 编 ga-host（ASan/UBSan）/ ga-host-plain / ga-mkelf"
mkdir -p "$OUT/gawork"
( ASAN_OPTIONS=detect_leaks=0:handle_segv=0:handle_sigbus=0:allow_user_segv_handler=1 timeout 300 python3 -I "$HERE/tools/gpuabi-selftest.py" "$OUT/ga-host" "$OUT/ga-mkelf" "$HERE/tools/ref_hash.py" "$OUT/gawork" "$HERE/abi_intro.h" > "$OUT/ga.selftest.txt" 2>&1 ) && ok "gpuabi 自测通过（ASan 版：夹具 / 畸形 ELF / 环 / segv / hang / 截断 / --ref）" || { fail "gpuabi 自测失败（ASan 版）"; tail -20 "$OUT/ga.selftest.txt" >&2; }
rm -rf "$OUT/gawork-plain"; mkdir -p "$OUT/gawork-plain"
( timeout 300 python3 -I "$HERE/tools/gpuabi-selftest.py" "$OUT/ga-host-plain" "$OUT/ga-mkelf" "$HERE/tools/ref_hash.py" "$OUT/gawork-plain" "$HERE/abi_intro.h" > "$OUT/ga.selftest-plain.txt" 2>&1 ) && ok "gpuabi 自测通过（无 sanitizer 版：真 SIGSEGV 守卫）" || { fail "gpuabi 自测失败（无 sanitizer 版）"; tail -20 "$OUT/ga.selftest-plain.txt" >&2; }
# abi-diff.py（云端比较工具）：内置自检 + 用真 gpuabi 输出（假 ELF 夹具）端到端对一遍（输出格式 / 哈希 / 集合哈希 / users / first 都经过真发射器）
rm -rf "${OUT:?}/abidiff"; mkdir -p "$OUT/abidiff"
python3 -I "$HERE/tools/abi-diff.py" selftest "$OUT/abidiff/self" > "$OUT/abidiff.selftest.txt" 2>&1 && ok "abi-diff.py 自检通过（哈希对拍 ref_hash.py / 日志解析 / 差集 / 篡改检测 / relr-retag）" || { fail "abi-diff.py 自检失败"; tail -15 "$OUT/abidiff.selftest.txt" >&2; }
AD="$OUT/abidiff"; mkdir -p "$AD/root/vendor/lib64" "$AD/root/system/lib64" "$AD/guest"
"$OUT/ga-mkelf" "$AD/root/vendor/lib64/libV1.so" "und=memcpy,pthread_cond_clockwait,_ZNSt3__112__next_primeEm,__libcpp_verbose_abort,sinf" "needed=libc.so,libc++.so,libm.so" "def=V1_api" hash=dt
"$OUT/ga-mkelf" "$AD/root/vendor/lib64/libV2.so" "und=memcpy,__libcpp_verbose_abort,dlopen" "needed=libc.so,libc++.so,libdl.so" hash=gnu
"$OUT/ga-mkelf" "$AD/root/system/lib64/libc.so" "def=memcpy,pthread_cond_clockwait" hash=dt
"$OUT/ga-mkelf" "$AD/root/system/lib64/libc++.so" "def=_ZNSt3__112__next_primeEm,__libcpp_verbose_abort" hash=dt
"$OUT/ga-mkelf" "$AD/root/system/lib64/libm.so" "def=sinf" hash=dt
"$OUT/ga-mkelf" "$AD/root/system/lib64/libdl.so" "def=dlopen" hash=dt
"$OUT/ga-mkelf" "$AD/guest/libc.so" "def=memcpy" hash=dt
"$OUT/ga-mkelf" "$AD/guest/libc++.so" "def=_ZNSt3__112__next_primeEm" hash=dt
"$OUT/ga-mkelf" "$AD/guest/libm.so" "def=sinf" hash=dt
"$OUT/ga-mkelf" "$AD/guest/libdl.so" "def=dlopen" hash=dt
printf '/vendor/lib64/libV1.so\n/vendor/lib64/libV2.so\n' > "$AD/maps.txt"
( GA_ROOT="$AD/root" timeout 60 "$OUT/ga-host-plain" "$AD/maps.txt" 15000 > "$AD/digest.txt" 2> "$AD/digest.err" ) || true
printf '__libcpp_verbose_abort\npthread_cond_clockwait\n' > "$AD/names.txt"
python3 -I "$HERE/tools/abi-diff.py" diff "$AD/digest.txt" --guest "$AD/guest" --names "$AD/names.txt" --json "$AD/diff.json" > "$AD/diff.txt" 2> "$AD/diff.err" && ok "abi-diff.py diff 能读 gpuabi 真输出" || { fail "abi-diff.py diff 失败"; cat "$AD/diff.err" >&2; }
must 'TOTAL missing in guest: 2$' "$AD/diff.txt" "abi-diff 端到端：缺口 = 2（pthread_cond_clockwait、__libcpp_verbose_abort）"
must 'users=2 first=#[12]\(libV[12].so\) api=- __libcpp_verbose_abort' "$AD/diff.txt" "abi-diff 端到端：__libcpp_verbose_abort users=2、名字由 --names 还原"
must 'pthread_cond_clockwait' "$AD/diff.txt" "abi-diff 端到端：libc 缺口点名"
mustnot 'WARNING' "$AD/diff.txt" "abi-diff 端到端：集合哈希 / 条数与 gpuabi 的 shs 头一致（无告警）"
# 不带任何参数直接跑（host 上没有 /vendor）：必须 exit 0 且末行 G0 done
( timeout 30 "$OUT/ga-host-plain" > "$OUT/ga.noargs.txt" 2> "$OUT/ga.noargs.err" ) && ok "libgpuabi 无参数 exit 0" || fail "libgpuabi 无参数没有 exit 0"
[ "$(tail -n1 "$OUT/ga.noargs.txt" | cut -c1-8)" = "G0 done " ] && ok "libgpuabi 末行 G0 done" || fail "libgpuabi 末行不是 G0 done"
mustnot '[^ -~]' "$OUT/ga.noargs.txt" "libgpuabi 输出全是可见 ASCII"
mustnot '.{201,}' "$OUT/ga.noargs.txt" "libgpuabi 每行 <= 200 字节"

# ---------- 7) G0C QTI：libgpuqti.so（JNI，handle 序列化 / 变异 / 导入） ----------
"$T/aarch64-linux-android29-clang" -O2 -Wall -Wextra -Werror -shared -fPIC -fvisibility=hidden -s -o "$OUT/libgpuqti.so" "$HERE/gpuqti_jni.c" -llog -ldl
ok "NDK 编 libgpuqti.so（JNI，-Werror）"
"$T/llvm-readelf" -d "$OUT/libgpuqti.so" | grep NEEDED > "$OUT/needed-gq.txt" || true
if grep -Ev 'liblog\.so|libc\.so|libdl\.so|libm\.so' "$OUT/needed-gq.txt" | grep -q .; then fail "libgpuqti.so 的 NEEDED 超出 liblog/libc/libdl/libm"; cat "$OUT/needed-gq.txt" >&2; else ok "libgpuqti.so NEEDED 只有 liblog/libc/libdl（EGL / GLES / nativewindow 全 dlopen）"; fi
"$T/llvm-nm" -D --defined-only "$OUT/libgpuqti.so" | awk '{print $3}' | sort > "$OUT/exports-gq.txt"
if grep -Ev '^(JNI_OnLoad|Java_com_xycs_vmbench_GpuQtiNative_(abi|produce|payload|fds|payloadQ|fdsQ|prodInfo|info|release|selfCheck|ladder|consume))$' "$OUT/exports-gq.txt" | grep -q .; then fail "libgpuqti.so 导出了多余符号"; cat "$OUT/exports-gq.txt" >&2; else ok "libgpuqti.so 只导出 GpuQtiNative_{abi,produce,payload,fds,payloadQ,fdsQ,prodInfo,info,release,selfCheck,ladder,consume}"; fi
for fn in abi produce payload fds payloadQ fdsQ prodInfo info release selfCheck ladder consume; do grep -q "GpuQtiNative_$fn\$" "$OUT/exports-gq.txt" || fail "libgpuqti.so 缺 GpuQtiNative_$fn 导出"; done
GQFLAGS=(-std=gnu11 -Wall -Wextra -Werror -O1 -g -DGQ_SELFTEST "-I$HERE")
gcc "${GQFLAGS[@]}" -fsanitize=address,undefined -o "$OUT/gq-host" "$HERE/gpuqti_host_test.c" -ldl -lpthread
gcc "${GQFLAGS[@]}" -o "$OUT/gq-host-plain" "$HERE/gpuqti_host_test.c" -ldl -lpthread
ok "host gcc 编 gq-host（ASan/UBSan，假 AHB）/ gq-host-plain"
mkdir -p "$OUT/gqwork" "$OUT/gqwork-plain"
( ASAN_OPTIONS=detect_leaks=0 timeout 300 "$OUT/gq-host" "$OUT/gqwork" "$HERE/tools/qti-vectors.txt" "$HERE/tools/qti-combine-vectors.txt" > "$OUT/gq.txt" 2> "$OUT/gq.err" ) || true
must '^qti ok$' "$OUT/gq.txt" "gpuqti 自测通过（ASan 版：头解析 / 分类 / 计划 / 协议 / selfCheck + 梯子 + 使用级别选择 + A/Q 两遍 + 合并 / 诊断，18 种假 AHB / GL 策略（含 v117 对照 NOUSE 复现） / 崩溃续跑 / 判定与合并向量）"
[ -s "$OUT/gq.err" ] && { fail "gpuqti 自测有 stderr 输出"; head -20 "$OUT/gq.err" >&2; } || ok "gpuqti 自测无 sanitizer 报错"
( timeout 300 "$OUT/gq-host-plain" "$OUT/gqwork-plain" "$HERE/tools/qti-vectors.txt" "$HERE/tools/qti-combine-vectors.txt" > "$OUT/gq-plain.txt" 2> "$OUT/gq-plain.err" ) || true
must '^qti ok$' "$OUT/gq-plain.txt" "gpuqti 自测通过（无 sanitizer 版）"

# v118 真机教训：E_(CreatePbuffer) 拼出不存在的 eglCreatePbuffer，dlsym 为 NULL，整个 QTI 探针 nogl。
# 静态核对：E_() 宏拼出来的每个名字都必须是真实的 EGL 1.4 / 1.5 导出。
EGL_REAL=" eglGetDisplay eglInitialize eglChooseConfig eglCreatePbufferSurface eglCreateContext eglMakeCurrent eglDestroyContext eglDestroySurface eglGetError eglQueryString eglGetProcAddress eglTerminate "
bad=0
for n in $(grep -oE '^[[:space:]]*E_\([A-Za-z]+\);' "$HERE/gpuqti_jni.c" | sed -E 's/.*E_\(([A-Za-z]+)\).*/\1/'); do
  case "$EGL_REAL" in *" egl$n "*) ;; *) fail "gpuqti_jni.c: E_($n) 拼出的 egl$n 不是真实 EGL 导出"; bad=1;; esac
done
[ "$bad" -eq 0 ] && ok "gpuqti_jni.c 的 E_() 名字都是真实 EGL 导出（v118 nogl 根因的回归检查）"

if [ "$FAILED" -ne 0 ]; then echo "check-gpuprobe: 有失败项" >&2; exit 1; fi
if [ "${#SKIPPED[@]}" -gt 0 ]; then
  echo "================ check-gpuprobe: 有 ${#SKIPPED[@]} 项被跳过（不算通过，只是这台机器上没法测） ================"
  for sk in "${SKIPPED[@]}"; do echo "  SKIPPED: $sk"; done
  if [ "${GPUPROBE_STRICT:-0}" = "1" ]; then echo "check-gpuprobe: GPUPROBE_STRICT=1，有跳过项，退出码 3" >&2; exit 3; fi
fi
echo "check-gpuprobe: 全部通过（产物在 $OUT）"
md5sum "$OUT/libkgslprobe.so" "$OUT/libgpuprobe.so" "$OUT/libgputrace.so" "$OUT/libgpuabi.so" "$OUT/libgpuqti.so"
