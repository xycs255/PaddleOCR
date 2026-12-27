#!/bin/bash
# 只读系统文件由宿主直接映射（um_direct）：仓库文件的检查、缺页取一段、同步和补映射、内核代读、SIGBUS，
# 还有挂在通用 mm（fork、mprotect、写时复制、get_user_pages、madvise、mincore、回收）、erofs、ext4 和同址代码里的钩子。
# 用法：KSRC=<内核树> [SAMPLE=<App 生成的样例目录>] [SEEDS=2] [LIST=1] [OUT=<目录>] check-direct.sh
# 真代码从内核树里拿（cut.py）；再把它一处一处弄坏（cut.py 的 MUT），每一处都要被发现。
set -u
here=$(cd "$(dirname "$0")" && pwd)
KSRC=${KSRC:-$here/../../.work/src}; SEEDS=${SEEDS:-2}; J=${J:-3}
OUT=${OUT:-$(mktemp -d)}; mkdir -p "$OUT"; export KSRC OUT here SEEDS
build() {	# <目录> <store|map> [优化]
	gcc -std=gnu11 "${3:--O1}" -g -Wall -Wextra -Wno-unused -Wno-sign-compare -Wno-unused-parameter \
	    -Wno-missing-field-initializers -Wno-misleading-indentation -Wno-maybe-uninitialized -Wno-unused-result \
	    -I"$1" -I"$here" -I"$KSRC/arch/um/include/shared" -o "$1/$2" "$here/$2_test.c" >"$1/cc.log" 2>&1
}
runs() {	# <目录> <store|map>
	if [ "$2" = store ]; then "$1/store" fuzz; return; fi
	local s="edge budget count1 count2 nofa noexec table bus0 bus1 fork wrong:1 wrong:2 wrong:3 wrong:4 wrong:5" i
	for i in $(seq "$SEEDS"); do s="$s good:$i mode1:$i bad:$i weak:$i stale:$i trunc:$i"; done
	"$1/map" "$1" $s
}
mutant() {
	local d=$OUT/m_$1 t=map
	case $1 in s_*) t=store;; esac
	mkdir -p "$d"; python3 -I "$here/cut.py" "$KSRC" "$d" "$1" >"$d/cut.log" 2>&1 && build "$d" $t || { echo "弄坏的版本 $1 编不过：$d"; return; }
	if timeout 60 bash -c "$(declare -f runs); runs '$d' $t" >"$d/log" 2>&1; then echo "没抓到：$1"
	else echo "抓到 $1：$(grep -m1 FAIL "$d/log" | cut -c 7-)"; rm -rf "$d"; fi
}
export -f build runs mutant
mkdir -p "$OUT/real"
python3 -I "$here/cut.py" "$KSRC" "$OUT/real" && build "$OUT/real" store -O2 && build "$OUT/real" map -O2 || { cat "$OUT/real/cc.log"; exit 1; }
runs "$OUT/real" store || exit 1
if [ -n "${SAMPLE:-}" ]; then "$OUT/real/store" sample "$SAMPLE" || exit 1; else echo "     没有给 SAMPLE，App 的样例没测"; fi
"$OUT/real/map" "$OUT/real" count0 && SEEDS=$((SEEDS * 4)) runs "$OUT/real" map || exit 1
xargs -P "$J" -I{} bash -c 'mutant {}' <"$OUT/real/muts" >"$OUT/muts.log"
grep -v "^抓到" "$OUT/muts.log" && { echo "FAIL: 有弄坏的版本没抓到"; exit 1; }
[ -n "${LIST:-}" ] && cat "$OUT/muts.log"
echo "ok   弄坏的 $(wc -l <"$OUT/muts.log") 个版本都抓到了"
