#!/bin/bash
# 云端回归用的两个测试模块（tools/c3-ksu.sh 的 K6）：
#   ksu-test-meta.zip  元模块 ksutest-meta（module.prop 里 metamodule=1）。KernelSU 3.x 把模块挂载交给元模块：
#                      post-fs-data 阶段 ksud 跑它的 metamount.sh（环境变量 MODULE_DIR = /data/adb/modules）。
#                      这里的 metamount.sh 把每个模块的 system/etc 用 overlay 盖到 /system/etc 上（内核有 CONFIG_OVERLAY_FS），
#                      并把执行情况写进 /data/local/tmp/ksutest.metamount
#   ksu-test-mod.zip   普通模块 ksutest：post-fs-data.sh、service.sh、boot-completed.sh 各写一个标记文件
#                      /data/local/tmp/ksutest.<阶段>（内容：开机后秒数、uid、SELinux 域），system/etc/ksutest.txt 内容是 ok
# 安装：ksud module install <zip>（要先开到 sys.boot_completed，装完重启生效）。先装元模块再装普通模块。
# 用法：make-test-modules.sh <输出目录>
set -euo pipefail
OUT=$(realpath -m "$1")
mkdir -p "$OUT"
T="$(mktemp -d)"; trap 'rm -rf "${T:?}"' EXIT
mkdir -p "$T/meta" "$T/mod/system/etc"

cat > "$T/meta/module.prop" <<'P'
id=ksutest-meta
name=KSU test metamodule
version=1.0
versionCode=1
author=ksu-checklist
description=overlay-mounts system/etc of every module (cloud regression)
metamodule=1
P
cat > "$T/meta/metamount.sh" <<'S'
#!/system/bin/sh
# MODULE_DIR 由 ksud 给（/data/adb/modules）。overlay 只有 lowerdir：模块的 system/etc 叠在 /system/etc 上面
M=/data/local/tmp/ksutest.metamount
echo "metamount start up $(cut -d' ' -f1 /proc/uptime) MODULE_DIR=$MODULE_DIR id $(id -u)" > $M
n=0
for d in "$MODULE_DIR"/*/; do
  m=${d%/}
  [ -d "$m/system/etc" ] || continue
  [ -e "$m/disable" ] || [ -e "$m/skip_mount" ] || [ -e "$m/remove" ] && continue
  mount -t overlay overlay -o "lowerdir=$m/system/etc:/system/etc" /system/etc
  echo "metamount overlay $m rc $?" >> $M
  n=$((n + 1))
done
echo "metamount done $n" >> $M
exit 0
S
cat > "$T/mod/module.prop" <<'P'
id=ksutest
name=KSU test module
version=1.0
versionCode=1
author=ksu-checklist
description=writes a marker per stage and ships system/etc/ksutest.txt (cloud regression)
P
for st in post-fs-data service boot-completed; do
  cat > "$T/mod/$st.sh" <<S
#!/system/bin/sh
echo "$st up \$(cut -d' ' -f1 /proc/uptime) uid \$(id -u) ctx \$(cat /proc/self/attr/current 2>/dev/null) boot_completed=\$(getprop sys.boot_completed)" > /data/local/tmp/ksutest.$st
S
done
echo ok > "$T/mod/system/etc/ksutest.txt"

# 用 python 打 zip（带可执行位；没有 zip 命令也行）
python3 -I - "$T" "$OUT" <<'PY'
import os, sys, zipfile
t, out = sys.argv[1:3]
for name, d in (("ksu-test-meta.zip", "meta"), ("ksu-test-mod.zip", "mod")):
    root = os.path.join(t, d)
    with zipfile.ZipFile(os.path.join(out, name), "w", zipfile.ZIP_DEFLATED) as z:
        for dp, _, fs in sorted(os.walk(root)):
            for f in sorted(fs):
                p = os.path.join(dp, f)
                zi = zipfile.ZipInfo(os.path.relpath(p, root), (2024, 1, 1, 0, 0, 0))
                zi.external_attr = (0o100755 if f.endswith(".sh") else 0o100644) << 16
                zi.compress_type = zipfile.ZIP_DEFLATED
                z.writestr(zi, open(p, "rb").read())
PY
ls -l "$OUT"/ksu-test-*.zip
