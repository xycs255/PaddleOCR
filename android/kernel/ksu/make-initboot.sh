#!/bin/bash
# 做云端回归用的「已修补」init_boot 镜像：和 App 的一键修补（BootLoader.patchKsu）同一个代码，
# /init → ksuinit、/init.real → vinit、/kernelsu.ko。每家一个：init_boot-official.img、init_boot-nova.img。
# 给 tools/qemu-test.sh 的 INIT_BOOT=<镜像> 用（tools/c3-ksu.sh 的 INIT_BOOT 也是）。
#
# 用法：make-initboot.sh <kernelsu-*.ko 所在目录> <输出目录>
#   .ko 要和开机用的 LKM 内核同一次编的（android/.work/ksu-glibc/，KSU=lkm kernel/build.sh glibc 的产物）：
#   模块按内核的符号和结构编，内核换了模块就加载不了。ksuinit 用 android/.work/ksuinit/（没有就现编，build-ksuinit.sh）。
# 环境变量：
#   VIA=javac（默认）  直接 javac 编 BootLoader.java（它只在 patchKsu 里用了 android.content.Context，拿 SDK 的 android.jar 编）
#                      再调 patchedImage，不进 gradle：App 那边的 gradle 构建正在跑时不会互相卡锁
#   VIA=gradle         走 BootLoaderPatchTest 本身（env KSUINIT / KSU_KO / KSU_PATCH_OUT，gradlew testDebugUnitTest），
#                      和 BootLoader.java 的单元测试同一条路
#   FAMILIES="official nova"
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
A="$HERE/../.."                       # android/
APPDIR="$A/../bench/android"
KODIR=$(realpath "$1"); OUT=$(realpath -m "$2")
KI="${KSUINIT_DIR:-$A/.work/ksuinit}"
SDK="${ANDROID_HOME:-/opt/android-sdk}"
mkdir -p "$OUT"
T="$(mktemp -d)"; trap 'rm -rf "${T:?}"' EXIT
for fam in ${FAMILIES:-official nova}; do
  [ -x "$KI/ksuinit-$fam" ] || "$HERE/build-ksuinit.sh" "$KI"
done
"$A/vinit/mkstock.sh" "$T/stock.img"
case "${VIA:-javac}" in
javac)
  AJ=$(ls -d "$SDK"/platforms/android-*/android.jar | sort -V | tail -n 1)
  mkdir -p "$T/src/com/xycs/vmbench" "$T/cls"
  cat > "$T/src/com/xycs/vmbench/PatchInitBoot.java" <<'JAVA'
package com.xycs.vmbench;

import java.nio.file.Files;
import java.nio.file.Paths;

public class PatchInitBoot {
  public static void main(String[] a) throws Exception {
    // a: 原厂 init_boot、ksuinit、kernelsu.ko、输出
    byte[] img = BootLoader.patchedImage(Files.readAllBytes(Paths.get(a[0])), Files.readAllBytes(Paths.get(a[1])),
        Files.readAllBytes(Paths.get(a[2])));
    Files.write(Paths.get(a[3]), img);
  }
}
JAVA
  javac -nowarn -d "$T/cls" -cp "$AJ" -sourcepath "$APPDIR/app/src/main/java" "$T/src/com/xycs/vmbench/PatchInitBoot.java" 2>&1 | grep -v '^Note:' || true
  for fam in ${FAMILIES:-official nova}; do
    java -cp "$T/cls" com.xycs.vmbench.PatchInitBoot "$T/stock.img" "$KI/ksuinit-$fam" "$KODIR/kernelsu-$fam.ko" "$OUT/init_boot-$fam.img"
  done ;;
gradle)
  # 测试读 src/uml/assets/init_boot.img（App 打包用的原厂镜像）；这里不改 bench/android，只用它现有的那份
  for fam in ${FAMILIES:-official nova}; do
    (cd "$APPDIR" && KSUINIT="$KI/ksuinit-$fam" KSU_KO="$KODIR/kernelsu-$fam.ko" KSU_PATCH_OUT="$OUT/init_boot-$fam.img" \
      ./gradlew --offline -q :app:testDebugUnitTest --tests com.xycs.vmbench.BootLoaderPatchTest)
  done ;;
*) echo "VIA=javac|gradle"; exit 1 ;;
esac
ls -l "$OUT"/init_boot-*.img
