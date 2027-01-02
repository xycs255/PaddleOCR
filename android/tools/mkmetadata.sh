#!/bin/bash
# 做 /metadata 的空白 ext4（docs/partitions.md），存成 App 的 assets/metadata.bin（gzip）。只有改大小、改特性时才要重做。
# 时间、编号都写死，重做出来逐字节一样；不带参数 = 做好写进 assets，--check = 只比对。要 e2fsprogs。
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
OUT="$HERE/../../bench/android/app/src/main/assets/metadata.bin"
T="$(mktemp -d)"
trap 'rm -rf "$T"' EXIT
export E2FSPROGS_FAKE_TIME=1700000000 MKE2FS_CONFIG="$T/conf"
printf '[defaults]\n[fs_types]\n ext3 = {\n }\n small = {\n }\n' > "$T/conf"   # 不看这台电脑上的默认值
SEED=6e756d65-6e00-4000-8000-000000000001
truncate -s 64M "$T/m"
# 不带 metadata_csum、orphan_file：旧系统的工具不认。块 4 KB（和页一样大，data=journal 要它），日志 4 MB
mke2fs -q -F -b 4096 -I 256 -N 4096 -m 0 -J size=4 -U $SEED -L metadata -E "lazy_itable_init=0,lazy_journal_init=0,root_owner=0:0,hash_seed=$SEED" \
  -O none,has_journal,ext_attr,dir_index,filetype,extent,sparse_super,large_file,extra_isize "$T/m"
# 根目录的标签先写好：vinit 挂上它时 SELinux 的策略还没装
printf 'u:object_r:metadata_file:s0\0' > "$T/label"
debugfs -w -R "ea_set -f $T/label / security.selinux" "$T/m" 2>/dev/null
debugfs -w -R "ssv lastcheck 1700000000" "$T/m" 2>/dev/null
e2fsck -fn "$T/m" > "$T/log" 2>&1 || { cat "$T/log"; exit 1; }
debugfs -R "ea_get / security.selinux" "$T/m" 2>/dev/null | grep -q 'u:object_r:metadata_file:s0' || { echo "标签没写进去"; exit 1; }
gzip -9nc "$T/m" > "$T/z"
[ "${1:-}" = --check ] || cp "$T/z" "$OUT"
cmp <(gzip -dc "$T/z") <(gzip -dc "$OUT") && echo "metadata.bin：$(stat -c %s "$OUT") 字节，e2fsck 过了"
