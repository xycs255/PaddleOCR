#!/bin/bash
# 内核能力自测（kcheck.c）的离线测试：在这台机器自己的内核上直接跑，不启动虚拟机。要 root。
# 查的是程序本身：每个 API 都跑得完、每项都有结果、内存检查器没话说、反例报得出来、不留挂载点、不改 sysctl。
# 这台机器缺什么不要紧（没有 binder、dm-verity 都正常），只列出来看一眼；手机内核缺什么要在手机上看。
#
# 用法：kcheck-test.sh [工作目录]
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
T="${1:-$(mktemp -d)}"; mkdir -p "$T"
fail() { echo "FAIL $*"; exit 1; }
CF=(-std=gnu11 -Wall -Wextra -Werror)
SAN=(-g -O1 -fsanitize=address,undefined -fno-sanitize-recover=all)
gcc "${CF[@]}" -O2 -static -o "$T/bpfmaps" "$HERE/bpfmaps.c"
CF+=(-DKC_BPFMAPS="\"$T/bpfmaps\"")
gcc "${CF[@]}" -O2 -static -o "$T/kcheck" "$HERE/kcheck.c"
gcc "${CF[@]}" "${SAN[@]}" -o "$T/kcheck-asan" "$HERE/kcheck.c"
gcc "${CF[@]}" "${SAN[@]}" -DKC_BATT="\"$T/batt\"" -o "$T/neg" "$HERE/kcheck-test.c"
[ -z "$(sed -n 's/^ *{"\([^"]*\)".*/\1/p' "$HERE"/kcheck_table.h "$HERE"/kcheck_fn.h | sort | uniq -d)" ] || fail "表里有重复的名字"

state() { cat /proc/self/mountinfo; for f in vm/mmap_rnd_bits vm/mmap_rnd_compat_bits kernel/kptr_restrict kernel/unprivileged_bpf_disabled net/core/bpf_jit_enable net/core/bpf_jit_kallsyms; do echo "$f $(cat /proc/sys/$f 2>/dev/null)"; done; }
state > "$T/before"
for b in kcheck kcheck-asan; do
    for api in 0 $(seq 29 37); do
        "$T/$b" "$api" > "$T/out" 2> "$T/err" || fail "$b $api 退出码不是 0"
        [ -s "$T/err" ] && { cat "$T/err"; fail "$b $api 有报错"; }
        python3 -I - "$T/out" "$api" <<'PY' || fail "$b $api 的输出不对"
import re, sys
L = open(sys.argv[1], encoding="utf-8").read().split("\n")
assert L.pop() == ""
m = re.fullmatch(r"KC begin api=(\d+) rows=(\d+)", L[0]); assert m and m[1] == sys.argv[2], L[0]
d = re.fullmatch(r"KC done api=(\d+) ok=(\d+) fatal=(\d+) part=(\d+) skip=(\d+) stuck=0 crash=0 off=(\d+) ms=(\d+)", L[-1]); assert d, L[-1]
n = {"run": 0, "fatal": 0, "part": 0, "skip": 0, "off": 0}; cur = None; api = int(sys.argv[2])
for l in L[1:-1]:
    if r := re.fullmatch(r"KC run (\S+) ", l): n["run"] += 1; cur = r[1]; continue
    r = re.fullmatch(r"KC (miss|skip) (fatal|part|off) (\S+) api=(\d+)-(\d+) (.+) \| (.+)", l)
    assert r and r[3] == cur, l
    assert not api or int(r[4]) <= api <= int(r[5]), l
    assert "signal" not in l and "hung" not in l and "| DATA" not in l and " DATA " not in l, l
    n["skip" if r[1] == "skip" else r[2]] += 1
assert n["run"] == int(m[2]) == sum(int(d[i]) for i in range(2, 7)), (n, L[-1])
assert [n["fatal"], n["part"], n["skip"], n["off"]] == [int(d[i]) for i in (3, 4, 5, 6)], (n, L[-1])
PY
    done
    echo "ok   $b：0 和 29–37 都跑得完，每项都有结果"
done
rm -rf "$T/batt"
"$T/neg" 2> "$T/err" || { cat "$T/err"; fail "反例"; }
[ -s "$T/err" ] && { cat "$T/err"; fail "反例有报错"; }
# 整个程序配一张各种结果都有的小表：每种结果的那行、最后那行的项数都要对（KernelCheckTest 里读的就是这几行）
mkdir -p "$T/mini"; cp "$HERE/kcheck.c" "$T/mini/"
cat > "$T/mini/kcheck_table.h" <<'C'
static int t_die(long sig) { raise(sig); return OK; }
static int t_say(long r) { return r == MISS ? miss("errno=1") : r == SKIP ? skip("no x") : OK; }
static const struct check CHECKS[] = {
    {"a.ok", ANY, 1, t_say, OK, "甲"},
    {"b.die", ANY, 1, t_die, SIGKILL, "乙"},
    {"c.miss", 36, 99, 1, t_say, MISS, "丙"},
    {"d.die", 31, 99, 0, t_die, SIGSEGV, "丁"},
    {"e.miss", ANY, 0, t_say, MISS, "戊"},
    {"f.skip", ANY, 1, t_say, SKIP, "己"},
    {"g.off", 31, 99, 2, t_say, MISS, "庚"},
    {"h.off", ANY, 2, t_say, SKIP, "辛"},
    {"i.off", ANY, 2, t_say, OK, "壬"},
};
C
echo Y > "$T/switch"
gcc -std=gnu11 -w -O2 -static -DKC_SWITCH="\"$T/switch\"" -o "$T/kcheck-mini" "$T/mini/kcheck.c"
"$T/kcheck-mini" 0 | sed 's/ ms=[0-9]*$/ ms=9/' > "$T/out"
diff - "$T/out" <<'KC' || fail "各种结果的那几行"
KC begin api=0 rows=9
KC trace 1
KC run a.ok 
KC run b.die 
KC crash fatal b.die api=29-99 signal 9 | 乙
KC run c.miss 
KC miss fatal c.miss api=36-99 errno=1 | 丙
KC run d.die 
KC crash part d.die api=31-99 signal 11 | 丁
KC run e.miss 
KC miss part e.miss api=29-99 errno=1 | 戊
KC run f.skip 
KC skip fatal f.skip api=29-99 no x | 己
KC run g.off 
KC miss off g.off api=31-99 errno=1 | 庚
KC run h.off 
KC miss off h.off api=29-99 no x | 辛
KC run i.off 
KC done api=0 ok=2 fatal=1 part=1 skip=1 stuck=0 crash=2 off=2 ms=9
KC
echo N > "$T/switch"; "$T/kcheck-mini" 0 > "$T/out"; grep -qx 'KC trace 0' "$T/out" || fail "跟踪开关关着"
echo "ok   崩溃的、有意不做的单独说，不算缺，项数对得上"
state | diff "$T/before" - || fail "留下了挂载点，或者改了 sysctl"
echo "ok   没留下挂载点，sysctl 还是原来的"

# 数镜像要什么的那个脚本：自己编几个小的 bpf 对象，表里少一行、版本没包含、段名不认识、路径写错都要说出来，不能当成都有
if command -v clang > /dev/null; then
    mkdir -p "$T/scan"; rm -f "$T"/scan/*
    echo 'FN(ktime_get_ns, 5, ##ctx)' > "$T/scan/bpf.h"
    obj() { # 文件名 段名...
        local o="$1" i=0; shift
        for s in "$@"; do echo "__attribute__((section(\"$s\"), used)) long f$((i++))(void *c) { return ((long (*)(void))5)(); }"; done | clang --target=bpf -O2 -x c -c -o "$T/scan/$o" -
    }
    scan() { # 期望的退出码 期望的一行 表 API=文件
        local rc=0; python3 -I "$HERE/../tools/need-scan.py" "$3" "$T/scan/bpf.h" "$4" > "$T/out" 2>&1 || rc=$?
        [ "$rc" = "$1" ] && grep -qxF -- "$2" "$T/out" || { cat "$T/out"; fail "need-scan：要 $1「$2」，得 $rc"; }
    }
    cp "$HERE/kcheck_fn.h" "$T/scan/"
    obj good.o skfilter/a tracepoint/b/c tp_btf/e iter/f syscall
    scan 0 '需要 9 项，没有检查的 0，没法单独查的 1' "$HERE/kcheck_table.h" "37=$T/scan/good.o"
    scan 1 '没有检查 prog TRACING TRACE_ITER [34]' "$HERE/kcheck_table.h" "34=$T/scan/good.o"
    grep -v '"bpf.attach.skb_egress"' "$HERE/kcheck_table.h" > "$T/scan/kcheck_table.h"
    # --gen：跟踪类的在 #else 后面，别的在前面
    python3 -I "$HERE/../tools/need-scan.py" "$HERE/kcheck_table.h" "$T/scan/bpf.h" "37=$T/scan/good.o" --gen > "$T/out"
    [ "$(grep -o '^#[a-z]*\|bpf\.fn\.[a-z]*' "$T/out" | tr '\n' ' ')" = "#ifndef bpf.fn.sf bpf.fn.sys #else bpf.fn.tp #endif " ] || { cat "$T/out"; fail "need-scan --gen"; }
    obj skb.o cgroupskb/egress/stats 'cgroupskb/ingress_stats$4_19'
    scan 1 '没有检查 prog SK INET_EGRESS [37]' "$T/scan/kcheck_table.h" "37=$T/scan/skb.o"
    grep -q INET_INGRESS "$T/out" && fail "need-scan：有的也说没有"
    obj new.o newkind/x
    scan 1 '没有检查 段 newkind/x new.o [37]' "$HERE/kcheck_table.h" "37=$T/scan/new.o"
    scan 2 "没找到 bpf 对象：37=$T/scan/none/*.o" "$HERE/kcheck_table.h" "37=$T/scan/none/*.o"
    echo "ok   need-scan.py 少什么都说得出来"
else
    echo "没有 clang：need-scan.py 没测"
fi

NDK="${NDK:-$(ls -d "${ANDROID_HOME:-/opt/android-sdk}"/ndk/* 2>/dev/null | tail -1)}"
CC="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android30-clang"
if [ -x "$CC" ]; then
    "$CC" -static -O2 -std=gnu11 -Wall -Wextra -Werror -s -o "$T/kcheck-arm64" "$HERE/kcheck.c"
    file "$T/kcheck-arm64" | grep -q 'ARM aarch64.*statically linked' || fail "arm64 的不是静态程序"
    echo "ok   手机用的能编（只编不跑）"
else
    echo "没有 NDK：手机用的没编"
fi
echo "== 这台机器缺的："
"$T/kcheck" 0 | grep -E '^KC (miss|skip|stuck|crash|done)'
