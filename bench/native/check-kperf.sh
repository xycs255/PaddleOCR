#!/bin/bash
# 性能探针 kperf.c 的检查：NDK 编译（-Werror）、机器码是不是要量的那几条、用到的系统调用安卓让不让 App 用，
# 再在电脑上真的跑一遍（短的那种），包括崩掉、卡住、被杀、时间不够。不开虚拟机，约 20 秒。
# 电脑上的数只能看程序对不对，不能当手机的数。
# 用法：bash bench/native/check-kperf.sh [输出目录]    环境变量 NDK=<ndk 根目录>；任一步失败就非零退出
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
SRC="$HERE/kperf.c"
NDK="${NDK:-${ANDROID_HOME:-/opt/android-sdk}/ndk/30.0.16248370}"
T="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
OUT="${1:-}"
if [ -z "$OUT" ]; then OUT="$(mktemp -d)"; trap 'rm -rf "$OUT"' EXIT; fi
mkdir -p "$OUT/tmp"
fail() { echo "FAIL: $*" >&2; exit 1; }
ok() { echo "ok: $*"; }

# ---------- 1) 手机上的那个：编得过、只靠 libc，要量的指令真的在 ----------
"$T/aarch64-linux-android29-clang" -O2 -Wall -Wextra -Werror -fPIE -pie -o "$OUT/arm64" "$SRC"
"$T/llvm-readelf" -d "$OUT/arm64" | grep NEEDED | grep -Ev 'lib(c|dl|m)\.so' | grep -q . && fail "NEEDED 多余"
ok "NDK arm64，只依赖 libc / libdl / libm"
dis() { "$T/llvm-objdump" -d --no-show-raw-insn --disassemble-symbols="$1" "$OUT/arm64"; }
has() { grep -Eq "$2" <<< "$(dis "$1")" || fail "$1 里没有 $2"; }
hasnt() { ! grep -Eq "$2" <<< "$(dis "$1")" || fail "$1 里不该有 $2"; }
has p_old_lock 'ldaxr'; has p_old_lock '\bbl\b.*o_get'; has p_old_unlock 'dmb[[:space:]]+ish$'; has p_old_unlock 'strb'
has p_inl_unlock 'dmb[[:space:]]+ish$'; hasnt p_inl_lock '\bbl\b.*o_(get|off)'
has p_rel_unlock 'stlrb'; hasnt p_rel_unlock 'dmb'; has p_lse_lock 'casa'; hasnt p_lse_lock 'ldaxr'
has e8_loop 'ldaddal'; has e8_loop 'ldxr'
[ "$(dis e5_thread | grep -Ec 'add[[:space:]]+x([0-9]+), x\1, x[0-9]+$')" -ge 32 ] || fail "e5_thread 里没有那一串加法"
ok "要量的指令都在机器码里"

# 名单外的调用在 App 里是 SIGSYS。直接写了号的几个，和 libc 里会用到的几个
for s in $(grep -o '__NR_[a-z0-9_]*' "$SRC" | sort -u | sed 's/__NR_//') mincore madvise mremap fallocate fadvise64 fsync statfs prctl setpgid sched_setaffinity readlinkat ppoll; do
  grep -qx "$s" "$HERE/../../android/tools/android-app-seccomp-arm64.txt" || fail "安卓不让 App 用 $s"
done
ok "用到的系统调用都在安卓给 App 的名单里（按 AOSP main；老版本少 sched_getattr，只丢 E9）"

# ---------- 2) 电脑上跑 ----------
CC="${CC:-gcc}"
"$CC" -std=gnu11 -O2 -Wall -Wextra -Werror -o "$OUT/kperf" "$SRC" -lpthread
"$CC" -std=gnu11 -O1 -g -Wall -Wextra -Werror -fsanitize=undefined -fno-sanitize-recover=all -o "$OUT/kperf-san" "$SRC" -lpthread
run() { local o="$1"; shift; timeout 60 "$OUT/kperf" "$OUT/tmp" "$@" > "$o" 2> "$o.err" || true; }
well() { # 每行都是我们的、只有可见 ASCII、不太长
  [ -s "$1" ] || fail "$1 是空的"
  ! grep -Evq '^kperf-probe: [a-z0-9]+ [ -~]*$' "$1" || fail "$1 里有怪行"
  ! grep -Eq '.{600}' "$1" || fail "$1 里有太长的行"
}
must() { grep -Eq -- "$2" "$1" || { cat "$1" >&2; fail "没有 /$2/"; }; }

for b in kperf kperf-san; do
  timeout 100 "$OUT/$b" "$OUT/tmp" --quick --up=3 > "$OUT/all.txt" 2> "$OUT/all.err" || { cat "$OUT/all.txt" "$OUT/all.err" >&2; fail "$b 没跑完"; }
  well "$OUT/all.txt"
  [ ! -s "$OUT/all.err" ] || { cat "$OUT/all.err" >&2; fail "$b 有错误输出"; }
  for e in e2 e3 e4 e5 e6 e7 e8 e9; do must "$OUT/all.txt" "^kperf-probe: $e end=ok "; done
  [ "$(grep -c '^kperf-probe: e7 app_up_s=' "$OUT/all.txt")" = 3 ] || fail "E7 该做三遍"
  must "$OUT/all.txt" '^kperf-probe: e2 exec=private run=ok'
  must "$OUT/all.txt" '^kperf-probe: e2 touch thr=4 .* bad=0$'
  must "$OUT/all.txt" '^kperf-probe: e6 procs=8 .* err=0$'
  for p in now short nospin here table; do must "$OUT/all.txt" "^kperf-probe: e4 place=$p load=2 n=[1-9].* aff_err=0 "; done
  # 就地换人要真的一直在改绑核：太少就成了「整组钉在一个核上」，量的不是补丁那种
  awk '/ e4 place=(here|table) /{ for (i = 1; i <= NF; i++) { split($i, a, "="); v[a[1]] = a[2] } if (v["place"] == "here" ? v["sets"] * 50 < v["n"] : v["sets"] == 0) exit 1 }' "$OUT/all.txt" || fail "绑核改得太少"
  [ "$(grep -Ec '^kperf-probe: e4 place=(now|short|nospin) .* sets=0 ' "$OUT/all.txt")" = 6 ] || fail "不绑核的几种也绑了"
  for m in block32 warm32 hole16 hole16p hole32 hole32p r35hole16; do must "$OUT/all.txt" "^kperf-probe: e3 mode=$m ns1=[1-9]"; done
  must "$OUT/all.txt" '^kperf-probe: e3 punch procs=1 page_ns=[1-9].* err=0$'
  must "$OUT/all.txt" '^kperf-probe: done all '
  if grep -q 'e3 uffd .*use_err=0' "$OUT/all.txt"; then
    must "$OUT/all.txt" '^kperf-probe: e3 check cont=1 dontneed_refault=1 hole_caught=1 '
    must "$OUT/all.txt" '^kperf-probe: e3 mremap2m .* uf_err=0 data_ok=1'
    for m in uf16 uz16 r35uz mix30; do must "$OUT/all.txt" "^kperf-probe: e3 mode=$m ns1=[1-9]"; done
  else
    echo "SKIPPED: 这台电脑不让用 userfaultfd，E3 只查了另外两种"
  fi
  ! grep -Eq ' (nan|inf|-nan)|=(nan|inf|-nan)' "$OUT/all.txt" || fail "有算不出来的数"
  ok "$b：全套跑完，$(wc -l < "$OUT/all.txt") 行 $(wc -c < "$OUT/all.txt") 字节"
done
[ -z "$(ls -A "$OUT/tmp")" ] || fail "临时文件没删"

run "$OUT/bad.txt" --quick --only=xcrash,wait,xsys,nope,e7
well "$OUT/bad.txt"
must "$OUT/bad.txt" 'xcrash end=signal sig=11'; must "$OUT/bad.txt" 'wait end=timeout'; must "$OUT/bad.txt" 'xsys end=seccomp'
must "$OUT/bad.txt" 'nope skip reason=unknown'; must "$OUT/bad.txt" 'e7 end=ok'
ok "崩掉、卡住、不让用的，都只丢那一个"

run "$OUT/budget.txt" --quick --budget=3 --only=wait,e7,e4
must "$OUT/budget.txt" 'wait end=timeout'; must "$OUT/budget.txt" 'e4 skip reason=budget'
ok "时间不够就跳过后面的"

# 停：信号、标准输入关了、直接杀掉主程序，都不能留下还在转的进程
left() { pgrep -f "^$OUT/kperf " || true; }
gone() { for _ in $(seq 40); do [ -n "$(left)" ] || return 0; sleep 0.05; done; left; return 1; }
"$OUT/kperf" "$OUT/tmp" --only=e4,e7 > "$OUT/term.txt" & P=$!
for _ in $(seq 200); do [ "$(left | wc -l)" -gt 40 ] && break; sleep 0.05; done  # 机器忙时起得慢
[ "$(left | wc -l)" -gt 40 ] || fail "E4 没有起来"
kill -TERM $P; wait $P || true
gone || fail "停了以后还有进程"
must "$OUT/term.txt" 'e4 end=stopped'; must "$OUT/term.txt" 'done asked'
! grep -q ' e7 ' "$OUT/term.txt" || fail "停了还接着做"
sleep 1 | "$OUT/kperf" "$OUT/tmp" --tied --only=e4,e7 > "$OUT/tied.txt" || true
gone || fail "输入关了以后还有进程"
must "$OUT/tied.txt" 'done closed'
"$OUT/kperf" "$OUT/tmp" --only=e4 > "$OUT/kill.txt" & P=$!
sleep 1.5; kill -KILL $P; wait $P 2> /dev/null || true
gone || fail "主程序被杀以后还有进程"
ok "停下、关掉、被杀，都收得干净"

# 看着别的程序的线程：一个一直在转的，用它自己的可执行文件认
cp "$(command -v yes)" "$OUT/busy"
"$OUT/busy" > /dev/null & P=$!
run "$OUT/vm.txt" --quick --only=e9vm --secs=2 --exe="$(readlink -f "$OUT/busy")"
kill $P; wait $P 2> /dev/null || true
must "$OUT/vm.txt" 'e9vm secs=[0-9]+ rounds=[0-9]+ procs=1 threads=1 looked=[1-9]'
ok "e9vm 只看指定程序的线程"
echo "全部通过"
