#!/bin/bash
# vinit 的 VINTF 补丁、USB / 相机功能声明离线测试：从本地镜像里取真实的 XML，跑 vinit.c 里的纯文本函数，检查结果。
# 不启动虚拟机、不需要 NDK，只要 gcc、debugfs、xmllint（没有 xmllint 就用 python3 的 minidom）。
#
# 用法：vintf-test.sh [工作目录]      （默认 mktemp 一个；镜像目录用环境变量 IMG 改，默认 ../.work/img）
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
IMG="${IMG:-$HERE/../.work/img}"
T="${1:-$(mktemp -d)}"
mkdir -p "$T/real" "$T/out"

# system 是 system-as-root，矩阵在 /system/etc/vintf；vendor 镜像的根就是 /vendor
[ -s "$IMG/system.img" ] && [ -s "$IMG/vendor.img" ] || { echo "没有镜像：$IMG/system.img、vendor.img（用 IMG=… 指定目录）"; exit 2; }
for n in 7 8 device; do
    debugfs -R "dump /system/etc/vintf/compatibility_matrix.$n.xml $T/real/cm.$n.xml" "$IMG/system.img" 2>/dev/null
done
debugfs -R "dump /etc/vintf/manifest.xml $T/real/vendor-manifest.xml" "$IMG/vendor.img" 2>/dev/null
debugfs -R "dump /etc/permissions/android.hardware.bluetooth_le.xml $T/real/bluetooth_le.xml" "$IMG/vendor.img" 2>/dev/null
# vendor 里所有的功能声明：相机功能要逐个核对，漏一个系统就还认为有相机
mkdir -p "$T/real/permissions"
for f in $(debugfs -R "ls -p /etc/permissions" "$IMG/vendor.img" 2>/dev/null | cut -d/ -f6 | grep '\.xml$'); do
    debugfs -R "dump /etc/permissions/$f $T/real/permissions/$f" "$IMG/vendor.img" 2>/dev/null
done
[ -s "$T/real/cm.7.xml" ] && [ -s "$T/real/vendor-manifest.xml" ] && [ -s "$T/real/bluetooth_le.xml" ] || { echo "从镜像里取不到 XML：$IMG"; exit 2; }
ls -l "$T/real"

# NEWROOT 换成 /mnt（路径要短，vinit.c 里的缓冲区是按 /newroot 算的）：下面再跑一遍真正读写文件、绑定挂载的那部分。
# 在 unshare -m 的独立挂载命名空间里，把临时目录绑到 /mnt 上，不影响主机
R="$T/newroot"
mkdir -p "$R/system/etc/vintf" "$R/vendor/etc/vintf" "$R/vendor/etc/permissions" "$R/debug_ramdisk"
cp "$T/real/cm.7.xml" "$R/system/etc/vintf/compatibility_matrix.7.xml"
cp "$T/real/vendor-manifest.xml" "$R/vendor/etc/vintf/manifest.xml"
cp "$T/real/bluetooth_le.xml" "$R/vendor/etc/permissions/android.hardware.bluetooth_le.xml"
cp "$T/real/permissions/"*camera*.xml "$R/vendor/etc/permissions/"
mkdir -p "$R/vendor/etc/seccomp_policy"
debugfs -R "dump /etc/seccomp_policy/android.hardware.media.c2@1.2-default-seccomp_policy $R/vendor/etc/seccomp_policy/android.hardware.media.c2@1.2-default-seccomp_policy" "$IMG/vendor.img" 2>/dev/null
# -Wno-return-type：vinit.c 的 main（这里改名成 vinit_main）末尾靠 die() 永不返回收尾，改名后 gcc 不再豁免它
gcc -Wall -Wextra -Werror -Wno-return-type -g -O1 -fsanitize=address,undefined -fno-sanitize-recover=all \
    -DNEWROOT='"/mnt"' -o "$T/vintf-test" "$HERE/vintf-test.c"
if unshare -m true 2>/dev/null; then
    # 在这个命名空间里盖掉 /dev：vinit 的 say() 打不开 /dev/kmsg 就改打到标准输出，不会往主机内核日志里写
    unshare -m sh -c 'mount --bind "$1" /mnt && mount -t tmpfs tmpfs /dev && shift && exec "$@"' sh "$R" \
        "$T/vintf-test" "$T/real" "$T/out" "$R"
else
    echo "!!!! 没有 unshare -m 权限（要 root）：跳过读文件 / 绑定挂载 / 命令行开关那部分，只测了纯文本函数 !!!!" >&2
    "$T/vintf-test" "$T/real" "$T/out"
fi

echo "== 格式检查（补丁后的文件必须是合法 XML）"
for f in "$T/out/"*.xml; do
    if command -v xmllint >/dev/null; then
        xmllint --noout "$f"
    else
        python3 -I -c 'import sys, xml.dom.minidom as m; m.parse(sys.argv[1])' "$f"
    fi
    echo "  ok   $(basename "$f")"
done
if [ -s "$T/out/no-camera.xml" ]; then
    # 按 SystemConfig 的规则算：所有文件里的 <feature> 减去 <unavailable-feature>。原样的镜像有 10 个相机功能，盖住以后一个都不能剩
    python3 -I - "$T/real/permissions" "$T/out/no-camera.xml" <<'PY'
import glob, os, sys, xml.etree.ElementTree as E
def cams(paths):
    have, no = set(), set()
    for p in paths:
        for e in E.parse(p).getroot():
            n = e.get("name", "")
            if n.startswith("android.hardware.camera"):
                (have if e.tag == "feature" else no if e.tag == "unavailable-feature" else set()).add(n)
    return have, no
fs = glob.glob(sys.argv[1] + "/*.xml")
have, _ = cams(fs)
have2, no = cams([p for p in fs if os.path.basename(p) != "android.hardware.camera.flash-autofocus.xml"] + [sys.argv[2]])
assert len(have) == 10, sorted(have)
assert not have2 - no, "还剩：%s" % sorted(have2 - no)
assert no == have, "多写或少写了：%s" % sorted(no ^ have)
print("  ok   相机：镜像里声明的 %d 个功能都声明成不可用了" % len(have))
PY
fi
echo "== 和原文件的差异"
diff -u "$T/real/cm.7.xml" "$T/out/cm.7.patched.xml" | head -12 || true
diff -u "$T/real/vendor-manifest.xml" "$T/out/manifest.patched.xml" | grep '^[-+]' | grep -v '^[-+][-+]' | head -40 || true
