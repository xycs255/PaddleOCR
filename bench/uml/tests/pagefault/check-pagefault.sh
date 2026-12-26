#!/bin/bash
# check-pagefault.sh - 缺页的真代码在电脑上的测试（补丁 0135～0137），不起虚拟机：
#   0135 缺页按种类记账；0136 um_host_huge（内核自己的内存换成 2 MB 页，映像照真的权限摆）；
#   0137 um_anon_contig / um_anon_around（一次缺页给一整块连续的匿名页）；
#   um_stream_task（连续写按线程认，空闲内存低于水位时少猜）。
# 真代码由 cut.py 从内核树里剪出来；block_test.c、huge_test.c 写着周围什么是假的。
# 然后一处一处弄坏（cut.py 的 MUT），每一处都必须被发现。
# 查不到的：真的 mm/memory.c、memcg、多个线程同时缺页、arm64 的内存顺序。
#
# 用法：bash bench/uml/tests/pagefault/check-pagefault.sh [输出目录]
# 环境：KSRC=<内核树>，默认 bench/uml/.work/src（build.sh 打好补丁的）；RUN_MS=每次跑多久，默认 1500；
#       BENCH=1 再量一遍这台电脑上的时间
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
REPO=/home/user/paddleocr
K="${KSRC:-$REPO/bench/uml/.work/src}/arch/um"
OUT="${1:-$(mktemp -d)}"; MS="${RUN_MS:-1500}"
[ -s "$K/kernel/fault_block.c" ] || { echo "FAIL: $K 里没有补丁 0137（KSRC= 指定内核树）" >&2; exit 1; }
build() { # build <名字> <目标>...
	local n=$1 t; shift
	mkdir -p "$OUT/$n"
	python3 -I "$HERE/cut.py" "$K" "$OUT/$n" $([ "$n" = real ] || echo "$n")
	for t in "$@"; do
		gcc -std=gnu11 -O2 -g -Wall -Wextra -Werror -Wno-unused -Wno-sign-compare -I"$OUT/$n" -I"$HERE" -o "$OUT/$n/$t" "$HERE/$t.c"
	done
}
bad=0
build real block_test huge_test
for m in "0 0" "1 0" "0 4" "1 4" "1 16" "-1 99"; do
	for s in 1 2 "3 calm"; do
		timeout 60 "$OUT/real/block_test" fuzz "$MS" $m $s > "$OUT/log" 2>&1 || bad=1
		sed -n 1p "$OUT/log"
	done
done
timeout 60 "$OUT/real/block_test" stream || bad=1
for t in pick image populate collapse; do timeout 60 "$OUT/real/huge_test" $t || bad=1; done
[ -z "${BENCH:-}" ] || { "$OUT/real/block_test" bench; "$OUT/real/huge_test" bench; }
for x in $(cat "$OUT/real/muts"); do
	hit=
	case $x in
	huge_* | maps_*) build "$x" huge_test
		for s in pick image; do
			timeout 60 "$OUT/$x/huge_test" $s > "$OUT/log" 2>&1 || { hit=1; break; }
		done ;;
	stream_*) build "$x" block_test; timeout 60 "$OUT/$x/block_test" stream > "$OUT/log" 2>&1 || hit=1 ;;
	pop_write_prot) build "$x" huge_test; timeout 60 "$OUT/$x/huge_test" populate > "$OUT/log" 2>&1 || hit=1 ;;
	*)	build "$x" block_test
		for s in 1 2 3 "4 calm"; do
			timeout 60 "$OUT/$x/block_test" fuzz $((2 * MS)) 1 16 $s > "$OUT/log" 2>&1 || { hit=1; break; }
		done ;;
	esac
	if [ -n "$hit" ] && grep -q '^FAIL' "$OUT/log"; then
		echo "发现了 $x：$(grep -m1 '^FAIL' "$OUT/log")"
	else
		echo "BAD: 弄坏了 $x，没有发现"; bad=1
	fi
done
[ $bad = 0 ] && echo "全部通过" || { echo "有问题"; exit 1; }
