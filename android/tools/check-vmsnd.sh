#!/bin/bash
# 声卡 vmsnd（补丁 0080）宿主半边的收发测试：从补丁里取出 vmsnd_user.c，和 vmsnd-test.c 一起用本机的 gcc 编了跑。
# 不需要内核源码，不启动虚拟机，不到一秒。改了补丁 0080 的收发部分或 VmSound 的消息格式就跑一次。
#   android/tools/check-vmsnd.sh
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
T="$(mktemp -d)"; trap 'rm -rf "$T"' EXIT
git -C "$T" init -q
git -C "$T" apply --include='arch/um/drivers/vmsnd*' "$HERE"/../../bench/uml/patches/0080-*.patch
D="$T/arch/um/drivers"
"${CC:-gcc}" -O2 -Wall -Wextra -Werror -Wno-unused-result -I"$D" -o "$T/t" "$HERE/vmsnd-test.c" "$D/vmsnd_user.c"
"$T/t" "$T/vmsnd.sock"
