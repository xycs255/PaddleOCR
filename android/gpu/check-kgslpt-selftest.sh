#!/bin/bash
# check-kgslpt-selftest.sh - GPU 直通 G2 客户机自检程序（kgslpt-selftest.c）的云端自检：
# 只编译 + 在 x86 host 上跑（不开 QEMU / UML、不编内核）。host 上没有 /dev/kgsl-3d0，所以：
#   - --format-test 看输出格式；
#   - 无设备（open = ENOENT）看降级路径；
#   - 「假转发层」（kgslpt-selftest-fake.c：把 open/ioctl/mmap 换成按契约写的假实现）跑完整流程，看自检自己的判据逻辑；
#   - 用做出来的 /proc/kgslpt 样本看解析（缺键、坏行、转出 k.* 行）。
# 这些都不能代替手机上真跑（设备 / 内核 / 宿主驱动的行为只有真机能验证）。
#
# 用法：bash android/gpu/check-kgslpt-selftest.sh [输出目录]    （默认 mktemp -d；产物不进仓库）
# 环境变量：NDK=<ndk 根目录>（默认 /opt/android-sdk/ndk/30.0.16248370）
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../.." && pwd)"
NDK="${NDK:-${ANDROID_HOME:-/opt/android-sdk}/ndk/30.0.16248370}"
NB="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
OUT="${1:-$(mktemp -d)}"
mkdir -p "$OUT"
SRC="$HERE/kgslpt-selftest.c"
FAILED=0
fail() { echo "FAIL: $*" >&2; FAILED=1; }
ok() { echo "ok: $*"; }
echo "输出目录：$OUT"
export ASAN_OPTIONS=detect_leaks=0

# 契约（android/docs/gpu-passthrough.md §13.2 和 gpu-turnip.md §3 的 heap / fence / 上限）里的全部步骤名；这份是写死的，程序里的表要与它一致
EXPECTED_STEPS="begin open getprop.devinfo getprop.model getprop.repeat ctx mem.alloc mem.mmap mem.identity mem.rw mem.getinfo mem.munmap mem.remap mem.free neg.unknown neg.mismatch neg.e2big neg.sizebytes neg.badptr neg.tagged perf.loop heap.alloc heap.mmap heap.import heap.free fence.export fence.merge fence.future fence.pending quota map.flush multi.share multi.kill close proc.reconcile mem.reconcile acl.fork k.gate k.rules k.unknown k.mismatch k.e2big k.getprop k.efault k.rollback k.import k.submit k.fence k.hist k.timing k.done"
LINE_RE='^G2 [a-z0-9_.]+ (PASS|FAIL|SKIP)( [A-Za-z0-9_.=:+-]+)*$'
DONE_RE='^G2 done pass=[0-9]+ fail=[0-9]+ skip=[0-9]+$'

# 检查一份输出：每行格式、<=200 字节、末行 done 且仅一行、done 的计数 = 步骤行的状态计数；打印步骤名集合到 $2
check_output() { # check_output <输出文件> <标签>
  local f="$1" tag="$2" bad
  bad=$(grep -vEc "$LINE_RE|$DONE_RE" "$f" || true)
  [ "$bad" = 0 ] && ok "$tag：每行都符合格式" || { fail "$tag：有 $bad 行不符合格式"; grep -vE "$LINE_RE|$DONE_RE" "$f" | head -5 >&2; }
  awk '{ if (length($0) > 199) { print "长行 " NR ": " length($0); bad=1 } } END { exit bad }' "$f" && ok "$tag：每行 <= 200 字节（含换行）" || fail "$tag：有超长行"
  [ "$(grep -c '^G2 done ' "$f")" = 1 ] && [ "$(tail -n 1 "$f" | grep -Ec "$DONE_RE")" = 1 ] && ok "$tag：恰好一行 done 且在最后" || fail "$tag：done 行不对"
  LC_ALL=C grep -qP '[^\x20-\x7e]' "$f" && fail "$tag：有不可见 / 非 ASCII 字符" || ok "$tag：只含可见 ASCII"
  local p fl s dn
  p=$(grep -Ec '^G2 [a-z0-9_.]+ PASS' "$f" || true); fl=$(grep -Ec '^G2 [a-z0-9_.]+ FAIL' "$f" || true); s=$(grep -Ec '^G2 [a-z0-9_.]+ SKIP' "$f" || true)
  dn=$(tail -n 1 "$f")
  [ "$dn" = "G2 done pass=$p fail=$fl skip=$s" ] && ok "$tag：done 的计数与步骤行一致（$dn）" || fail "$tag：done=[$dn] 与步骤行计数 pass=$p fail=$fl skip=$s 不符"
}

# ---------- 1) NDK 静态编译（和 build-app.sh 同一条，外加 -Wextra -Werror） ----------
"$NB/aarch64-linux-android30-clang" -static -O2 -Wall -Wextra -Werror -s -I"$REPO/bench/native" -o "$OUT/kgslpt-selftest" "$SRC"
ok "NDK 静态编 kgslpt-selftest（-Werror）"
"$NB/llvm-readelf" -h "$OUT/kgslpt-selftest" | grep -q 'Machine:.*AArch64' && ok "ELF 是 aarch64" || fail "ELF 不是 aarch64"
"$NB/llvm-readelf" -h "$OUT/kgslpt-selftest" | grep -q 'Class:.*ELF64' && ok "ELF64" || fail "不是 ELF64"
if "$NB/llvm-readelf" -l "$OUT/kgslpt-selftest" | grep -q INTERP; then fail "有 PT_INTERP（不是静态）"; else ok "静态（没有 PT_INTERP）"; fi
if "$NB/llvm-readelf" -d "$OUT/kgslpt-selftest" 2>/dev/null | grep -q NEEDED; then fail "有 NEEDED（不是静态）"; else ok "没有 DT_NEEDED"; fi
SZ=$(stat -c %s "$OUT/kgslpt-selftest"); echo "info: 大小 $SZ 字节"

# ---------- 2) host 编译（ASan + UBSan）----------
gcc -std=gnu11 -Wall -Wextra -Werror -O1 -g -fsanitize=address,undefined -DKS_HOST -I"$REPO/bench/native" -o "$OUT/ks-host" "$SRC"
ok "host gcc 编 ks-host（ASan/UBSan，-Werror）"

# ---------- 3) --format-test ----------
"$OUT/ks-host" --format-test > "$OUT/format.txt" 2> "$OUT/format.err"
[ -s "$OUT/format.err" ] && { fail "--format-test 的 stderr 不空"; head -5 "$OUT/format.err" >&2; } || ok "--format-test 无 stderr（ASan/UBSan 无报告）"
check_output "$OUT/format.txt" "--format-test"
grep -E '^G2 [a-z0-9_.]+ ' "$OUT/format.txt" | awk '{print $2}' | grep -v '^done$' | sort -u > "$OUT/format.names"
echo "$EXPECTED_STEPS" | tr ' ' '\n' | sort -u > "$OUT/expected.names"
if diff "$OUT/expected.names" "$OUT/format.names" > "$OUT/names.diff"; then ok "--format-test 的步骤名集合 = 契约写死的 $(wc -l < "$OUT/expected.names") 个"; else fail "步骤名集合与契约不一致"; cat "$OUT/names.diff" >&2; fi
for n in $EXPECTED_STEPS; do
  grep -Eq "^G2 $n PASS" "$OUT/format.txt" && grep -Eq "^G2 $n FAIL" "$OUT/format.txt" || fail "--format-test 里 $n 缺 PASS 或 FAIL 样例"
done
grep -Eq '^G2 begin PASS v=a____ b_c' "$OUT/format.txt" && ok "脏字符被清洗成 _" || fail "脏字符没被清洗"

# ---------- 4) 无设备（open = ENOENT）----------
set +e
KS_DEV=/nonexistent/kgsl "$OUT/ks-host" > "$OUT/nodev.txt" 2> "$OUT/nodev.err"
RC=$?
set -e
[ "$RC" = 1 ] && ok "无设备：退出码 1" || fail "无设备：退出码 $RC（想要 1）"
[ -s "$OUT/nodev.err" ] && fail "无设备：stderr 不空（ASan/UBSan 报告？）" || ok "无设备：ASan/UBSan 无报告"
check_output "$OUT/nodev.txt" "无设备"
grep -q '^G2 begin PASS ' "$OUT/nodev.txt" && grep -q '^G2 open FAIL errno=ENOENT$' "$OUT/nodev.txt" && ok "无设备：begin PASS、open FAIL errno=ENOENT" || fail "无设备：begin / open 行不对"
[ "$(grep -c 'SKIP reason=no_open$' "$OUT/nodev.txt")" = 36 ] && ok "无设备：其余 36 个步骤（35 步 + k.done）都是 SKIP reason=no_open" || fail "无设备：SKIP no_open 行数不是 36"
[ "$(tail -n 1 "$OUT/nodev.txt")" = "G2 done pass=1 fail=1 skip=36" ] && ok "无设备：done pass=1 fail=1 skip=36" || fail "无设备：done 行不对"

# ---------- 5) 假转发层：完整流程 ----------
gcc -std=gnu11 -Wall -Wextra -Werror -O1 -g -fsanitize=address,undefined -I"$REPO/bench/native" -I"$HERE" -o "$OUT/ks-fake-asan" "$HERE/kgslpt-selftest-fake.c"
gcc -std=gnu11 -Wall -Wextra -Werror -O1 -g -I"$REPO/bench/native" -I"$HERE" -o "$OUT/ks-fake" "$HERE/kgslpt-selftest-fake.c"
ok "host gcc 编 ks-fake（普通 + ASan/UBSan，-Werror）"
cat > "$OUT/ktest-good.txt" <<'KT'
G2 k.gate PASS borrower=1 cohost=1
G2 k.rules PASS rules=19
G2 k.unknown PASS
G2 k.mismatch PASS
G2 k.e2big PASS
G2 k.getprop PASS
G2 k.efault PASS
G2 k.rollback PASS
G2 k.import PASS
G2 k.submit PASS
G2 k.fence PASS
G2 k.hist PASS
G2 k.timing PASS ns_per_call=180 distinct=900
G2 k.done PASS pass=13 fail=0
KT
rm -f "$OUT/fstat.txt"
set +e
KS_DEV=/dev/fake-kgsl KS_HEAP=/dev/fake-heap KS_PROC_STAT="$OUT/fstat.txt" KS_PROC_TEST="$OUT/ktest-good.txt" "$OUT/ks-fake" > "$OUT/fake.txt" 2> "$OUT/fake.err"
RC=$?
set -e
[ "$RC" = 0 ] && ok "假转发层：退出码 0" || { fail "假转发层：退出码 $RC"; cat "$OUT/fake.txt" >&2; }
check_output "$OUT/fake.txt" "假转发层"
[ "$(tail -n 1 "$OUT/fake.txt")" = "G2 done pass=51 fail=0 skip=0" ] && ok "假转发层：done pass=51 fail=0 skip=0" || fail "假转发层：done 不是 pass=51 fail=0 skip=0（$(tail -n 1 "$OUT/fake.txt")）"
grep -E '^G2 (mem.identity|mem.mmap|neg.badptr|neg.mismatch|perf.loop|heap.import|fence.pending|quota|map.flush|multi.share|multi.kill|acl.fork|proc.reconcile|mem.reconcile) ' "$OUT/fake.txt" | sed 's/^/    /'
# 步骤顺序 = 契约顺序
grep -E '^G2 [a-z0-9_.]+ ' "$OUT/fake.txt" | awk '{print $2}' | grep -v '^done$' | tr '\n' ' ' | sed 's/ $//' > "$OUT/fake.order"
[ "$(cat "$OUT/fake.order")" = "$EXPECTED_STEPS" ] && ok "假转发层：步骤顺序 = 契约顺序" || { fail "假转发层：步骤顺序不对"; cat "$OUT/fake.order" >&2; }
# ASan 版：不该有任何报告（mem.identity 在 ASan 下会因为 0x2000000000 是影子内存而 FAIL，那是 host 的限制，不看它）
rm -f "$OUT/fstat.txt"
set +e
KS_DEV=/dev/fake-kgsl KS_HEAP=/dev/fake-heap KS_PROC_STAT="$OUT/fstat.txt" KS_PROC_TEST="$OUT/ktest-good.txt" "$OUT/ks-fake-asan" > "$OUT/fake-asan.txt" 2> "$OUT/fake-asan.err"
set -e
[ -s "$OUT/fake-asan.err" ] && { fail "假转发层（ASan）：stderr 不空"; head -20 "$OUT/fake-asan.err" >&2; } || ok "假转发层（ASan/UBSan）：无报告"
check_output "$OUT/fake-asan.txt" "假转发层（ASan）"
# 故意弄坏假转发层的一处：自检要报得出来，而且是这一步报、只有这几步报（假转发层里 bug("…") 的各处）
expect_bug() { # expect_bug <名字> <状态> <该是这个状态的步骤，按输出顺序，空格隔开>
  local got rc=0
  rm -f "$OUT/fstat.txt"
  KS_FAKE_BUG="$1" KS_DEV=/dev/fake-kgsl KS_HEAP=/dev/fake-heap KS_PROC_STAT="$OUT/fstat.txt" KS_PROC_TEST="$OUT/ktest-good.txt" \
    "$OUT/ks-fake" > "$OUT/bug-$1.txt" 2> "$OUT/bug-$1.err" || rc=$?
  got=$(awk -v s="$2" '$3 == s && $2 != "done" { printf "%s%s", n++ ? " " : "", $2 }' "$OUT/bug-$1.txt")
  if [ "$got" = "$3" ] && [ "$rc" = "$([ "$2" = FAIL ] && echo 1 || echo 0)" ] && tail -n 1 "$OUT/bug-$1.txt" | grep -Eq "$DONE_RE"; then
    ok "弄坏 $1：$2 = $3"
  else
    fail "弄坏 $1：退出码 $rc，$2 = [$got]，想要 [$3]"; grep -E ' (FAIL|SKIP) ' "$OUT/bug-$1.txt" >&2 || true
  fi
}
expect_bug noheap FAIL "heap.alloc map.flush"          # 堆不让开
expect_bug noimport FAIL "heap.import"                 # 导入被拒
expect_bug nowindow FAIL "heap.mmap"                   # 映射不在窗口里
expect_bug memleak FAIL "heap.free mem.reconcile"      # 内存的账不还
expect_bug badmerge FAIL "fence.merge multi.share"                 # 合并出来的 fence 不响
expect_bug earlyfence FAIL "fence.pending"             # 没到就说到了
expect_bug earlywait FAIL "fence.future fence.pending" # 等待不等就回 0
expect_bug futurefence FAIL "fence.future"             # 没提交过的也睡着等
expect_bug deadfence FAIL "fence.pending multi.share"              # 上下文没了还不响
expect_bug nouserts SKIP "fence.pending"               # 宿主不给「用户自己的时间戳」：跳过，不算失败
expect_bug fenceleak FAIL "mem.reconcile"              # fence 不还
expect_bug noquota FAIL "quota"                        # 上限不管用
expect_bug lostmap FAIL "map.flush"                    # 冲刷把设备映射收走了
expect_bug staledata FAIL "map.flush"                  # 冲刷把设备映射换成了别的页
expect_bug highclose FAIL "multi.share"                # v134：别的进程关 128 号以上的宿主 fd 就死
expect_bug killleak FAIL "multi.kill mem.reconcile"    # 被杀的进程的 dma-buf 没人关
expect_bug oldkernel FAIL "heap.import heap.free multi.share multi.kill mem.reconcile" # /proc/kgslpt 没有 mem / fence 行
# 没开同址：open 回 ENODEV
set +e
KS_FAKE_ENODEV=1 KS_DEV=/dev/fake-kgsl KS_HEAP=/dev/fake-heap KS_PROC_STAT="$OUT/fstat.txt" "$OUT/ks-fake" > "$OUT/enodev.txt" 2> "$OUT/enodev.err"
RC=$?
set -e
[ "$RC" = 3 ] && ok "ENODEV：退出码 3" || fail "ENODEV：退出码 $RC（想要 3）"
check_output "$OUT/enodev.txt" "ENODEV"
grep -q '^G2 open SKIP reason=not_cohost$' "$OUT/enodev.txt" && ok "ENODEV：open SKIP reason=not_cohost" || fail "ENODEV：open 行不对"
[ "$(tail -n 1 "$OUT/enodev.txt")" = "G2 done pass=1 fail=0 skip=37" ] && ok "ENODEV：done pass=1 fail=0 skip=37" || fail "ENODEV：done 行不对"

# 内核没带 kgslpt=1：节点不存在（ENOENT），state 行 gate=disabled -> open SKIP reason=disabled，退出码 3，不是 FAIL
set +e
KS_FAKE_DISABLED=1 KS_DEV=/dev/fake-kgsl KS_HEAP=/dev/fake-heap KS_PROC_STAT="$OUT/fstat-dis.txt" "$OUT/ks-fake" > "$OUT/disabled.txt" 2> "$OUT/disabled.err"
RC=$?
set -e
[ "$RC" = 3 ] && ok "disabled：退出码 3" || fail "disabled：退出码 $RC（想要 3）"
check_output "$OUT/disabled.txt" "disabled"
grep -q '^G2 open SKIP reason=disabled$' "$OUT/disabled.txt" && ok "disabled：open SKIP reason=disabled" || fail "disabled：open 行不对"
[ "$(tail -n 1 "$OUT/disabled.txt")" = "G2 done pass=1 fail=0 skip=37" ] && ok "disabled：done pass=1 fail=0 skip=37" || fail "disabled：done 行不对"

# ---------- 6) /proc/kgslpt 解析：用做出来的样本（/dev/null 当设备：open 成功，ioctl 全 ENOTTY）----------
cat > "$OUT/stat-canned.txt" <<'ST'
kgslpt v1
state enabled=1 gate=ok opens=1 releases=1 live=0 hostfds=0 hostmaps=0 hostmaps_total=1 hostmap_closes=1 mmap_err=0 fault_sigbus=0 open_refused=0 fault_uaccess=0 closes_dead=0 protect_refused=0
calls total=10 ok=5 host_err=0 unknown=1 mismatch=1 e2big=1 einval=1 enomem=0 efault_pre=1 efault_post=0 rollback=0 rollback_fail=0 refused=0 quota_refused=0 acl_denied=2 bounce_max=40
cmd GETPROPERTY cmd=0xc0180902 n=1000 err=0 ovh_p50_ns=3000 ovh_p99_ns=7500 host_p50_ns=2500 host_p99_ns=4000
unknown 0 cmd=0xc020093a kind=unknown seq=1 pid=37 comm=kgslpt-selftest
end
ST
set +e
KS_DEV=/dev/null KS_PROC_STAT="$OUT/stat-canned.txt" KS_PROC_TEST="$OUT/ktest-good.txt" "$OUT/ks-host" > "$OUT/canned.txt" 2> "$OUT/canned.err"
RC=$?
set -e
[ "$RC" = 1 ] && ok "样本（设备 = /dev/null）：退出码 1（ioctl 全失败）" || fail "样本：退出码 $RC"
[ -s "$OUT/canned.err" ] && fail "样本：stderr 不空" || ok "样本：ASan/UBSan 无报告"
check_output "$OUT/canned.txt" "样本"
grep -q '^G2 begin PASS .* cohost=1$' "$OUT/canned.txt" && ok "样本：state gate=ok -> begin cohost=1" || fail "样本：begin 没读到 cohost=1"
grep -q '^G2 proc.reconcile PASS opens=1 releases=1 hostfds=0 hostmaps=0 efault_pre=1 efault_post=0$' "$OUT/canned.txt" && ok "样本：proc.reconcile 读到 state / calls 的键" || fail "样本：proc.reconcile 行不对"
grep -q '^G2 neg.unknown FAIL ret=-1 errno=ENOTTY before=1 counter=1$' "$OUT/canned.txt" && ok "样本：计数没变 -> neg.unknown FAIL（判「恰好 +1」）" || fail "样本：neg.unknown 行不对"
grep -q '^G2 k.done PASS pass=13 fail=0$' "$OUT/canned.txt" && [ "$(grep -c '^G2 k\.' "$OUT/canned.txt")" = 14 ] && ok "样本：14 行 k.* 原样转出" || fail "样本：k.* 转出不对"
# 缺 /proc/kgslpt
set +e
KS_DEV=/dev/null KS_PROC_STAT=/nonexistent/stat KS_PROC_TEST=/nonexistent/test "$OUT/ks-host" > "$OUT/noproc.txt" 2> "$OUT/noproc.err"
set -e
[ -s "$OUT/noproc.err" ] && fail "无 /proc：stderr 不空" || ok "无 /proc：ASan/UBSan 无报告"
check_output "$OUT/noproc.txt" "无 /proc"
grep -q '^G2 neg.unknown FAIL reason=no_proc$' "$OUT/noproc.txt" && grep -q '^G2 k.done SKIP reason=no_proc$' "$OUT/noproc.txt" && ok "无 /proc：neg.* FAIL reason=no_proc，k.done SKIP reason=no_proc" || fail "无 /proc：行不对"
grep -q '^G2 begin PASS .* cohost=0$' "$OUT/noproc.txt" && ok "无 /proc：begin cohost=0" || fail "无 /proc：begin 不是 cohost=0"
# 坏的内核行：非 ASCII / 超长 / 状态词不对 / 不以 G2 k. 开头 -> 不原样转出，记 k.format FAIL；缺 k.done -> k.done FAIL
{
  printf 'G2 k.gate PASS ok=1\n'
  printf 'G2 k.rules PASS x=\xc3\xa9\n'
  printf 'G2 k.unknown BOGUS\n'
  printf 'G2 k.mismatch PASS %0300d\n' 0
  printf 'junk line\n'
} > "$OUT/ktest-bad.txt"
set +e
KS_DEV=/dev/null KS_PROC_STAT="$OUT/stat-canned.txt" KS_PROC_TEST="$OUT/ktest-bad.txt" "$OUT/ks-host" > "$OUT/badk.txt" 2> "$OUT/badk.err"
set -e
[ -s "$OUT/badk.err" ] && fail "坏内核行：stderr 不空" || ok "坏内核行：ASan/UBSan 无报告"
check_output "$OUT/badk.txt" "坏内核行"
grep -q '^G2 k.gate PASS ok=1$' "$OUT/badk.txt" && ok "坏内核行：好行照转" || fail "坏内核行：好行没转"
grep -q '^G2 k.format FAIL bad_lines=3$' "$OUT/badk.txt" && grep -q '^G2 k.done FAIL reason=missing$' "$OUT/badk.txt" && ok "坏内核行：3 行被拒（k.format FAIL），缺 k.done 记 FAIL" || { fail "坏内核行：k.format / k.done 不对"; grep -E 'k\.' "$OUT/badk.txt" >&2; }

# ---------- 6b) 摘要解析器（Java，LogDigest.G2）吃真实输出 ----------
if command -v javac >/dev/null 2>&1; then
  JD="$OUT/g2out-classes"; rm -rf "$JD"; mkdir -p "$JD"
  JP="$REPO/bench/android"
  # 用 Gradle 编好的 App 类。以前在这里一个个列源文件，LogDigest 后来多用了几个类，这一步就编不过了
  JC="$(ls -d "$JP"/app/build/intermediates/javac/debug/*/classes 2>/dev/null | head -1)"
  [ -n "$JC" ] || echo "没有编好的 App 类：先在 bench/android 里 ./gradlew --offline :app:compileDebugJavaWithJavac" >&2
  javac -encoding UTF-8 -proc:none -cp "$JC" -d "$JD" "$JP/tools/G2OutputCheck.java" 2>&1 | grep -v '^Picked up' || true
  # 期望：假转发层完整跑 = PASS；ENODEV = SKIP；无设备（ENOENT）= FAIL；/dev/null 样本 = FAIL
  if java -cp "$JD:$JC" com.xycs.vmbench.G2OutputCheck PASS "$OUT/fake.txt" SKIP "$OUT/enodev.txt" FAIL "$OUT/nodev.txt" FAIL "$OUT/canned.txt" FAIL "$OUT/badk.txt" 2>&1 | grep -v '^Picked up' | tee "$OUT/g2out.txt" | tail -3 | grep -q 'G2OutputCheck PASSED'; then ok "Java 摘要解析（LogDigest.G2）吃真实输出：结论与程序自己的 done 行一致"; else fail "Java 摘要解析对真实输出不一致"; cat "$OUT/g2out.txt" >&2; fi
else
  echo "info: 没有 javac，跳过摘要解析（Java）检查"
fi

# ---------- 7) 源码里不该有的东西 ----------
grep -nE '\b(system\(|popen\(|execv|execl)' "$SRC" > "$OUT/banned.txt" && { fail "源码里有不该用的调用"; cat "$OUT/banned.txt" >&2; } || ok "源码里没有 system / exec"
grep -nE 'IOCTL_KGSL_(GPU_COMMAND|SUBMIT|PERFCOUNTER_(GET|PUT|READ)|SYNCSOURCE|TIMELINE)|0x4[aA]\b' "$SRC" > "$OUT/banned2.txt" && { fail "源码里有提交 / 计数器 / 同步对象类 ioctl"; cat "$OUT/banned2.txt" >&2; } || ok "源码里没有提交命令 / 计数器 / 同步对象类 ioctl"

[ "$FAILED" = 0 ] && echo "全部通过" || { echo "有失败" >&2; exit 1; }
