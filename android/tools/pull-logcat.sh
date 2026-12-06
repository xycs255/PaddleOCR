#!/bin/bash
# 从云端测试的工作盘里取出探针存的完整 logcat：work.img → userdata.img → /data/local/tmp/vm-logcat.txt
set -euo pipefail
W="${WORK:-$(cd "$(dirname "$0")/.." && pwd)/.work}/qemu"
OUT="${1:-$W/../vm-logcat.txt}"
T="$(mktemp -d)"; trap 'rm -rf "$T"' EXIT
debugfs -R "dump /userdata.img $T/userdata.img" "$W/work.img" >/dev/null 2>&1
debugfs -R "dump /local/tmp/vm-logcat.txt $OUT" "$T/userdata.img" >/dev/null 2>&1
ls -l "$OUT"
