#!/bin/bash
# 给安装包带一份退路：从旧 APK 里取出手机上确认过能开的内核、和它配套的 stub 和 KernelSU 模块，放进 app/src/uml/（不进 git）。
# 新内核没转正以前开不了机，App 就自动用它开（KernelTrust.java）。带上以后 APK 大约 8.7 MB，装好以后另占约 24 MB。
#   prev-kernel.sh <旧 APK>   取出来、核对 sha256（kernel/prev.conf）、放好。要在 build-app.sh 放好新内核以后跑
#   prev-kernel.sh --check    现在放着的对不对：0 = 有退路，3 = 没有退路（照样能打包），1 = 放着的不对
# 另一个工作树的目录用环境变量 UML_DIR 指
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
UML="${UML_DIR:-$HERE/../../bench/android/app/src/uml}"
LIB="$UML/jniLibs/arm64-v8a"
DST="$UML/assets/prev"
. "$HERE/../kernel/prev.conf"

sum() { sha256sum "$1" | cut -d' ' -f1; }
drop() { rm -rf "$DST" "$LIB/libumlandroid_prev.so" "$LIB/libstubexe_prev.so"; }
none() { echo "注意：这个包没有退路（$1）。新内核开不了机的话，用户只能等新包"; exit 3; }
same() {   # 文件 应有的 sha256
  [ -f "$1" ] || { echo "缺 $1" >&2; return 1; }
  [ "$(sum "$1")" = "$2" ] || { echo "$1 的 sha256 不对：是 $(sum "$1")，应该是 $2" >&2; return 1; }
}
# 目录 内核 stub：一套都对才算
whole() {
  same "$2" "$PREV_KERNEL" && same "$3" "$PREV_STUB" && same "$1/kernelsu-official.ko" "$PREV_KO_official" && same "$1/kernelsu-nova.ko" "$PREV_KO_nova"
}
# 内核没换过就不用带：同一份开不了机，换它也没用
fresh() { [ -f "$LIB/libumlandroid.so" ] && [ "$(sum "$LIB/libumlandroid.so")" != "$PREV_KERNEL" ]; }

[ $# = 1 ] || { sed -n '2,7p' "$0"; exit 2; }
if [ "$1" = --check ]; then
  [ -e "$DST" ] || [ -e "$LIB/libumlandroid_prev.so" ] || none "没放上一版内核，要带就跑 android/tools/prev-kernel.sh <$PREV_FROM 的 APK>"
  whole "$DST/ksu" "$LIB/libumlandroid_prev.so" "$LIB/libstubexe_prev.so" || exit 1
  grep -qx "sha256=$PREV_KERNEL" "$DST/info" || { echo "$DST/info 和内核对不上" >&2; exit 1; }
  fresh || { echo "放着的上一版和这一版是同一份内核，白占 8.7 MB：删掉再打包" >&2; exit 1; }
  echo "有退路：$PREV_FROM 的内核 ${PREV_KERNEL:0:12}"
  exit 0
fi

[ -f "$1" ] || { echo "没有这个文件：$1" >&2; exit 1; }
[ -f "$LIB/libumlandroid.so" ] || { echo "先跑 build-app.sh 放好这一版的内核" >&2; exit 1; }
if ! fresh; then
  drop
  none "这一版的内核就是 $PREV_FROM 那份，没有新的可退"
fi
T="$(mktemp -d)"; trap 'rm -rf "$T"' EXIT
mkdir -p "$T/ksu"
take() { unzip -p "$1" "$2" > "$3" || { echo "APK 里没有 $2" >&2; exit 1; }; }
take "$1" lib/arm64-v8a/libumlandroid.so "$T/kernel"
take "$1" lib/arm64-v8a/libstubexe.so "$T/stub"
for f in official nova; do take "$1" "assets/ksu/kernelsu-$f.ko" "$T/ksu/kernelsu-$f.ko"; done
whole "$T/ksu" "$T/kernel" "$T/stub" || exit 1
# 它认识的内核参数：App 用它开机时，不在里面的不传
P="$(tr '\0' '\n' < "$T/kernel" | LC_ALL=C grep -aE '^(um|cohost)_[a-z0-9_]+=?$' | tr -d = | sort -u | tr '\n' ' ')"
for k in um_fifo_ui cohost_svc cohost_watchdog; do case " $P" in *" $k "*) ;; *) echo "没认出内核参数 $k，名单不可信" >&2; exit 1;; esac; done
drop
mkdir -p "$DST/ksu"
install -m 0755 "$T/kernel" "$LIB/libumlandroid_prev.so"
install -m 0755 "$T/stub" "$LIB/libstubexe_prev.so"
install -m 0644 "$T/ksu/"*.ko "$DST/ksu/"
printf 'from=%s\nsha256=%s\nparams=%s\n' "$PREV_FROM" "$PREV_KERNEL" "${P% }" > "$DST/info"
"$0" --check
