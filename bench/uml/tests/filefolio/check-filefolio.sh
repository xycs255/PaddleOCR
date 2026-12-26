#!/bin/bash
# check-filefolio.sh - um_file_order= 的电脑上单元测试，不启动任何东西。mm/readahead.c、mm/filemap.c、fs/erofs/zdata.c、pagemap.h 里
# 的真代码由 cut.py 原样剪出来，配一个数组当页缓存。用法：KSRC=<内核树> [BASE=<v161 的提交>] bash check-filefolio.sh <输出目录>
#  1. 关着（0）：同样的随机操作，每次读盘、每个放进页缓存的 folio、预读状态，和 v161 的代码逐行一样；
#  2. 开着（1 到 5）：对齐、不越过文件尾、不等内存、锁和引用不漏，分不到大块时退到小的；干净的缓存里每条路给的都是整块；
#  3. 故意弄坏的版本，每一个都必须被发现。
set -euo pipefail
H="$(cd "$(dirname "$0")" && pwd)"; O=${1:?输出目录}; mkdir -p "$O"/{old,new,mut}
K=${KSRC:?}; BASE=${BASE:-727527c8b}
CF=(-std=gnu11 -g -O1 -Wall -Wno-unused -Wno-parentheses -Wno-misleading-indentation -Wno-return-type -fsanitize=address,undefined -fno-sanitize-recover=all -I"$H" -DCONFIG_UML=1)
THP=-DCONFIG_TRANSPARENT_HUGEPAGE=1
b() { gcc "${CF[@]}" "${@:2}" -I"$O/$1" -o "$O/$1/t" "$H/test.c"; }
export ASAN_OPTIONS=detect_leaks=0
python3 -I "$H/cut.py" "$K" "$O/old/cut.inc" --git "$BASE"; b old
python3 -I "$H/cut.py" "$K" "$O/new/cut.inc"; b new $THP
same() {	# <哪个> <种子> <步数>
	timeout 60 "$O/old/t" 0 $2 $3 0 t > "$O/a.txt" 2>&1 || { tail -1 "$O/a.txt"; return 1; }
	timeout 60 "$O/$1/t" 0 $2 $3 0 t > "$O/b.txt" 2>&1; cmp -s "$O/a.txt" "$O/b.txt"
}
for s in 1 2 3; do same new $s 300 || { echo "FAIL: 关着时和 v161 不一样（种子 $s）"; exit 1; }; echo "ok: 关着时和 v161 的代码一样（种子 $s，$(wc -l < "$O/a.txt") 行）"; done
for o in 0 1 2 3 4 5 9; do for f in 0 40 100; do timeout 60 "$O/new/t" $o 7 200 $f; done; done
bad=0
for m in $(python3 -I "$H/cut.py" "$K" /dev/null --list); do
	python3 -I "$H/cut.py" "$K" "$O/mut/cut.inc" "$m"; b mut $THP
	hit=
	for f in 0 40; do for o in 4 2; do
		[ -n "$hit" ] || timeout 20 "$O/mut/t" $o 7 100 $f > "$O/log" 2>&1 || hit="$(grep -m1 'FAIL\|runtime error' "$O/log" || echo "不返回了")"
	done; done
	[ -n "$hit" ] || same mut 1 100 || hit="关着时和 v161 不一样"
	[ -n "$hit" ] && echo "发现了 $m：$hit" || { echo "BAD: 弄坏了 $m，没有发现"; bad=1; }
done
[ $bad = 0 ] && echo "全部通过" || { echo "有问题"; exit 1; }
