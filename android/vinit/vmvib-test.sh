#!/bin/bash
# 振动服务（vmvib.c、vinit 的 vibrator()）的离线测试，不启动虚拟机。换盖文件那几步要 root（在自己的挂载空间里试绑定）。
# 用法：vmvib-test.sh [放 aidl 文件的目录 [vendor.img]]
#   目录里要有 AOSP（Apache 2.0）的 vibrator/aidl/android 和 libs/binder/ndk 的 include_cpp/android、include_platform/android
#   （后两个合在 ndk/android 里）：用官方 aidl 工具生成客户端来对手写的编解码
#   给了底座的 vendor.img 就核对里面的 .rc 还是不是认识的样子
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_HOME:-/opt/android-sdk}"
NDK="$(ls -d "$SDK"/ndk/*/toolchains/llvm/prebuilt/linux-x86_64 | tail -1)"
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
mkdir -p "$T/inc/android"
for h in binder_ibinder binder_parcel binder_status; do cp "$NDK/sysroot/usr/include/android/$h.h" "$T/inc/android/"; done
F=(-O1 -g -D_GNU_SOURCE -Wall -Wextra -Wno-nullability-completeness -I"$T/inc" "-D__INTRODUCED_IN(x)=" "-D__INTRODUCED_IN_LLNDK(x)=")
clang "${F[@]}" -c -o "$T/vmvib.o" -Dopen=vib_open -Dmain=vmvib_main "$HERE/vmvib.c"
G=()
if [ -n "${1:-}" ]; then
  A="$(cd "$1" && pwd)"
  "$(ls -d "$SDK"/build-tools/* | tail -1)/aidl" --lang=ndk --structured --stability vintf -v 2 --hash ea8742d6993e1a82917da38b9938e537aa7fcb54 \
    --min_sdk_version 30 -I "$A/aidl" -o "$T/gen" -h "$T/gen/include" $(find "$A/aidl" -name '*.aidl')
  cp "$A"/ndk/android/*.h "$T/inc/android/"
  G=(-DAIDL -I"$T/gen/include" $(find "$T/gen" -name '*.cpp'))
fi
clang++ -std=c++17 "${F[@]}" -Wno-unused-parameter -rdynamic -o "$T/t" "$HERE/vmvib-test.cpp" "$T/vmvib.o" ${G[@]+"${G[@]}"} -lpthread -ldl
"$T/t"
for k in all few none; do "$T/t" $k; done
for k in all few none bare gone; do rm -rf "$T/awa"; [ $k = gone ] || mkdir "$T/awa"; "$T/t" $k "$T/awa"; done

# vinit 那一步：换上、不认识就不碰，起不来时 init 照我们写的几条揭掉以后剩下的是原来的
HAL=vendor/bin/hw/android.hardware.vibrator-service.example RC=vendor/etc/init/vibrator-default.rc INIT=system/etc/init/hw/init.rc
cat > "$T/v.c" <<'C'
#define main vinit_main
#include "vinit.c"
#undef main
int main(void) { vibrator(); return 0; }
C
gcc -O1 -Wno-deprecated-declarations -Wno-unused-function -Wno-return-type -I"$HERE" -DNEWROOT='"/mnt"' -DCMDLINE_PATH="\"$T/cmdline\"" -DVIB_PROG="\"$T/prog\"" -o "$T/v" "$T/v.c"
printf 'service vendor.vibrator-default /%s\n    class hal\n    user nobody\n    group nobody\n' "$HAL" > "$T/rc"
if [ -n "${2:-}" ]; then
  cmp <(debugfs -R "cat /etc/init/vibrator-default.rc" "$2" 2>/dev/null) "$T/rc" || cmp <(debugfs -R "cat /etc/init/vibrator-default.rc" "$2" 2>/dev/null) <(cat "$T/rc"; echo) || { echo "失败 底座的 .rc 变了"; exit 1; }
  debugfs -R "stat /bin/hw/android.hardware.vibrator-service.example" "$2" 2>/dev/null | grep -q "Type: regular" && echo "  ok   底座的 .rc 和程序是认识的样子"
fi
try() {  # 说明 启动参数 期望 [先做什么]。期望 = 程序的内容、.rc 有没有参数、init.rc 有没有退路、揭掉以后程序的内容
  rm -rf "$T/r"; mkdir -p "$T/r/${HAL%/*}" "$T/r/${RC%/*}" "$T/r/${INIT%/*}" "$T/r/debug_ramdisk"
  echo OLD > "$T/r/$HAL"; cp "$T/rc" "$T/r/$RC"; echo "on init" > "$T/r/$INIT"; echo NEW > "$T/prog"; echo "$2" > "$T/cmdline"
  [ -z "${4:-}" ] || eval "$4"
  got=$(unshare -m sh -c 'mount --bind "$1" /mnt && mount -t tmpfs tmpfs /dev && "$2" >/dev/null 2>&1
    cat /mnt/$3 | tr "\n" " "; grep -c "example 1,27,1:12.7:5\$" /mnt/$4 | tr "\n" " "; grep -c "seclabel u:r:hal_vibrator_default:s0" /mnt/$4 | tr "\n" " "
    grep -A2 "init.svc.vendor.vibrator-default=restarting" /mnt/$5 | sed -n "s, *umount ,,p" | while read -r p; do umount "/mnt$p" 2>/dev/null; echo -n "x"; done; echo -n " "; cat /mnt/$3' sh "$T/r" "$T/v" "$HAL" "$RC" "$INIT")
  [ "$got" = "$3" ] && echo "  ok   $1" || { echo "失败 $1：$got"; exit 1; }
}
try "没有这个参数：不动" "a=1 vm.vibx=1" "OLD 0 0  OLD"
try "换上；起不来时换回原来的" "a vm.vib=1,27,1:12.7:5 b" "NEW 1 1 xx OLD"
try "参数里有别的字：不动" 'vm.vib=1,27;reboot' "OLD 0 0  OLD"
try "没带程序：不动" "vm.vib=1,27,1:12.7:5" "OLD 0 0  OLD" 'rm "$T/prog"'
try "不认识的 .rc：不动" "vm.vib=1,27,1:12.7:5" "OLD 0 0  OLD" 'echo "    disabled" >> "$T/r/$RC"'
echo 全部通过
