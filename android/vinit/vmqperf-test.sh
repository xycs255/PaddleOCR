#!/bin/bash
# 高通性能库替身（vmqperf.c）的离线测试，不启动虚拟机：本机上冒充 JNI 环境跑一遍；用 NDK 照 build-app.sh 编一遍，查它依赖谁、露出什么。
# vinit 那一步（怎么挪、怎么盖、怎么撤）在 rom-test.sh 里。
# 用法：vmqperf-test.sh [厂商的 libqti_performance.so…]   给了就核对它登记的每个函数我们都有，名字和参数一字不差
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
NB="$(ls -d "${ANDROID_HOME:-/opt/android-sdk}"/ndk/*/toolchains/llvm/prebuilt/linux-x86_64 | tail -1)"
mkdir "$T/inc"; cp "$NB/sysroot/usr/include/jni.h" "$T/inc/"
gcc -g -O1 -Wall -Wextra -Wno-cast-function-type -fsanitize=address,undefined -fno-sanitize-recover=all -I"$T/inc" -I"$HERE" -o "$T/t" "$HERE/vmqperf-test.c"
"$T/t"
# 照 build-app.sh 的那几行编，只换目录
eval "$(awk '/^QP=/{on=1} on{print} /vmqperf\.so/{exit}' "$HERE/../build-app.sh" | sed "s#^QP=\"[^\"]*\"#QP=$T/qp#; s#\"\$NB/#\"\$NB/bin/#; s#\$HERE/vinit#$HERE#; s#\$R/#$T/#")"
"$NB/bin/llvm-readelf" -dW "$T/vmqperf.so" > "$T/d"
"$NB/bin/llvm-readelf" --dyn-syms -W "$T/vmqperf.so" > "$T/s"
want="libqti_performance.so libdl.so libc.so"
got="$(sed -n 's/.*(NEEDED).*\[\(.*\)\]/\1/p' "$T/d" | grep -v '^libm\.so$' | tr '\n' ' ')"
[ "$got" = "libqti_performance.so libdl.so libc.so " ] || { echo "失败 依赖：$got（应该是 $want）"; exit 1; }
grep -q 'SONAME.*\[libcompiler_rt\.so\]' "$T/d" || { echo "失败 SONAME"; exit 1; }
[ "$(awk '$7 != "UND" && $5 == "GLOBAL" {print $8}' "$T/s")" = JNI_OnLoad ] || { echo "失败 露出来的函数"; cat "$T/s"; exit 1; }
echo "  ok   依赖 $got，只露出 JNI_OnLoad"
for f; do
    python3 -I - "$HERE/vmqperf.c" "$f" <<'P'
import re, sys
b = set(x.decode('latin1') for x in re.findall(rb'[ -~]{3,}', open(sys.argv[2], 'rb').read()))
src = open(sys.argv[1]).read()
M = [(n, ''.join('Ljava/lang/String;' if t == 'JSTR' else t.strip('"') for t in re.findall(r'"[^"]*"|JSTR', s))) for n, s in re.findall(r'\{ "(native_\w+)", ((?:"[^"]*"|JSTR| )+),', src)]
theirs = {x for x in b if x.startswith('native_perf')}
assert len(M) == 17
assert not theirs - {n for n, _ in M}, ('我们没有的', theirs - {n for n, _ in M})
gone = [(n, s) for n, s in M if n not in theirs or s not in b]
assert not gone, ('它没有的名字或参数', gone)
print('  ok   %d 个函数，名字和参数都在它里面（%s）' % (len(M), sys.argv[2]))
P
done
echo 全部通过
