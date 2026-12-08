#!/bin/bash
# C3 的一步（T2）：开一次安卓（cohost= 给的程序同址运行），到某个服务起来后敲一次探针，
# 和同一个内核（按 md5）、同样 ncpus 的经典开机（cohost=off）参照比，结论是 ok / WRONG / FAIL / HANG。
#
# 用法：tools/c3-run.sh <UML 内核（glibc 版）> <镜像目录> <结果目录> [额外内核参数…]
# 环境变量：
#   COHOST=<列表>         cohost= 的值，默认 off（经典开机：没有参照就记成参照，见 REF_MAX）
#   NCPUS=<n>             默认 3（不给 ncpus= 时内核也是 3：外层 4 个 CPU 减 1）
#   PROBE_START=<秒>      UML 启动后多久往控制台敲探针，默认 240（控制台 shell 起来以前敲的先在缓冲区里等着）
#   WAIT_PROP=<属性=值>   探针先等这个属性，默认 init.svc.zygote=running；等到后再等 SETTLE 秒（默认 60）才采样，
#                         最多等 WAIT_MAX 秒（默认 900）。R2 那种只看 servicemanager 的，用 init.svc.servicemanager=running
#   TIMEOUT=<秒>          QEMU 超时，默认 3000（R2b 起：采样加了 lshal，一次开机到 2000-2300 秒，2400 太紧）
#   STOP_AT=<正则>        另外加的提前结束条件（qemu-test.sh 的 STOP_AT）
#   FAIL_FAST=0           出了 FAIL/HANG 类的行也不提前关 QEMU（默认关：结论已经定了，省下 QEMU 时间）
#   REFDIR=<目录>         参照放哪，默认 android/.work/c3-ref/<内核 md5 前 12 位>-n<ncpus>/
#   REF_MAX=<n>           COHOST=off 的开机判为 ok（或还没有参照）时，参照不到 n 份就把它加进去，默认 2（「经典的一对」）；
#                         0 = 不加
#   KEEP=1                通过的开机也留整份日志（默认只留摘要 .json 和报告 .txt）
#   WATCHDOG=<秒>         cohost_watchdog=，默认 60，0 = 不开。参照和这次用同一个值
#   HOST_PROBE=<秒>       外层系统里每隔多久数一次借用进程的开销，默认 60（qemu-test.sh）
#   HUNG=<秒>             hung task 检查的超时（sysctl.kernel.hung_task_timeout_secs=），默认 120，0 = 用内核自己的（20 秒）。
#                         采样那 6-11 分钟里系统忙到经典开机也会有任务 D 状态等 20 秒以上，「blocked for more than」
#                         按 HANG 算就把经典开机也判成卡住（R1-gate 审查第 11 条）。没有把这类行降成 WARN：真卡住 120 秒以上的还要报
# 每次开机都加 kimage=shared cohost_layout=1 printk.time=1 log_buf_len=4M（和 HUNG 那一项），参照也是：比的只有 cohost= 不一样。
# 结果目录里：runs.log（一次一行）、run-<i>.txt（报告）、run-<i>.json（摘要），不通过的留 run-<i>.log。
# 跑完删掉工作盘 .work/qemu/work.img（1.4 GB 以上，盘只剩几 GB）。
# 失败模式在 c3-patterns.txt，和 cohost-stress.sh 共用；判定规则见 c3-judge.py 开头。
# 耗时（云端、3 个 CPU、经典开机）：zygote 在 490-710 秒起来，采样那会儿系统很忙，一次采样要 6-11 分钟，
# 一次开机一共 20-27 分钟（R2b 的探针加了 lshal 以后 29-34 分钟）。跑的时候别改这个脚本和 qemu-test.sh（bash 边跑边读脚本文件）。
set -u
KERNEL=$1 IMG=$2 OUT=$3; shift 3
HERE="$(cd "$(dirname "$0")" && pwd)"
W="${WORK:-$HERE/../.work}"
COHOST="${COHOST:-off}" NCPUS="${NCPUS:-3}"
WAIT_PROP="${WAIT_PROP:-init.svc.zygote=running}" WAIT_MAX="${WAIT_MAX:-900}" SETTLE="${SETTLE:-60}"
PAT="$HERE/c3-patterns.txt"
mkdir -p "$OUT"
md5=$(md5sum "$KERNEL" | cut -c1-12)
REFDIR="${REFDIR:-$W/c3-ref/$md5-n$NCPUS}"
EXTRA="$* cohost_watchdog=${WATCHDOG:-60}"
[ "${WATCHDOG:-60}" = 0 ] && EXTRA="$*"
[ "${HUNG:-120}" = 0 ] || EXTRA="$EXTRA sysctl.kernel.hung_task_timeout_secs=${HUNG:-120}"
EXTRA="$(echo $EXTRA)"
i=1; while [ -e "$OUT/run-$i.json" ]; do i=$((i + 1)); done
name="run-$i"

# 探针：在控制台 shell（shell 用户）里定义两个函数再调用。先等 WAIT_PROP，再等 SETTLE 秒，然后一次 su 0 sh 采样
# （su 在这个模拟环境里一次要 20 秒上下，只用一次；采样函数用 typeset -f 传过去，不用 here-doc：
# mksh 的 here-doc 要在 /data/local 建临时文件，shell 用户建不了）。输出行都带「T2| 」前缀，采样的最后一行「T2| end N」
# （N = 采样打出的行数）。前缀由 printf 在安卓里拼出来，敲进去的命令回显里没有，日志里认得出哪些是输出。
# 采样时把控制台的 printk 级别临时调到 1，免得内核消息插进输出行；这期间的内核消息从 dmesg 的最后几千行里补（kmsg 行）。
# dmesg 里找的东西（失败模式、里程碑）每个开头一个字母写成 [x]，回显的命令本身就不会被当成失败行或触发 STOP_AT。
# R2 加的：service list 的个数和名字（svclist / svcname 行）；dmesg 里还捞 init 的每条 starting service 和
# exited with status（数重启和退出，见 c3-judge.py 开头）。
# R2b 加的：hwservicemanager 里注册的 HIDL 服务（lshal 的 binderized 表：hwrc 是 lshal 的退出码，hwlist / hwname
# 是个数和名字，hwmsg 是它别的输出的前 5 行）。lshal 的退出码是位掩码：超时（124）、用法错或连不上 hwservicemanager
# （低 2 位；被信号杀掉的 134/137/139 也落在这里）不打 hwlist；8（DUMP_BINDERIZED_ERROR）、128（NO_INTERFACE，
# 某个服务列出来了却拿不到，崩溃循环里的 HAL 会这样）照样数。lshal 每个 hwbinder 调用只等 500 ms，采样时系统
# 忙到 hwservicemanager 的 list 也会超时（「Failed to list services for hwbinder: ... TIMED_OUT」，R2b 同址开机里
# 见过一次），所以这种失败隔 10 秒重试，最多 5 次（hwrc 行带 tries）；都失败就打一行 hwerr，不打 hwlist。
# 采样最后再记一遍 init.svc.*（svcend 行，uptimeend 是那时的 uptime）：采样开头还没起的服务（late_start 那批
# 最后几个一次性服务，像 usbd，比参照晚几秒就赶不上采样开头），到采样结束（十几分钟后）起来了就只是时间点不同。
# 之后再跑 3 次同样的 lshal，各打一行「hwping <毫秒> <list 失败了没有：0/1>」（毫秒按 /proc/uptime 算，精度 10 ms；
# mksh 的算术是 32 位，不能用 date +%s%N）：同址的 hwservicemanager 答得慢不慢，和经典开机比，只报不判。
# 采样时一次 lshal 要 1 分钟上下（经典开机：55-78 秒，5 次里 list 失败 2 次），这 3 次让探针长 3 分钟左右。
bracket() { sed -E 's/^([A-Za-z])/[\1]/'; }
KPAT=$( { grep -v '^#' "$PAT" | grep . | cut -f2
  echo 'Run /init as init process'; echo 'init: init second stage started'
  echo 'init: starting service .'
  echo "init: Service .* (received signal|exited with status)"; } | bracket | paste -sd'|')
prop=${WAIT_PROP%%=*} val=${WAIT_PROP#*=}
P="$OUT/$name.probe"
cat > "$P" <<EOF
t2c() {
P=\$(printf 'T%s|' 2)
t0=\$SECONDS
k=\$(cut -f1 /proc/sys/kernel/printk)
echo 1 > /proc/sys/kernel/printk
r=\$( {
echo "uptime \$(cut -d' ' -f1 /proc/uptime)"
getprop | sed -n 's/^\[init\.svc\.\(.*\)\]: \[\(.*\)\]\$/svc \1 \2/p'
echo "procs \$(ls -d /proc/[0-9]* | wc -l) threads \$(ls -d /proc/[0-9]*/task/[0-9]* | wc -l)"
l=\$(timeout 60 service list 2>/dev/null)
echo "svclist \$(printf '%s\n' "\$l" | sed -n 's/^Found \([0-9]*\) services.*/\1/p')"
printf '%s\n' "\$l" | sed -n 's/^[0-9][0-9]*[[:space:]][[:space:]]*\([^:]*\):.*/svcname \1/p'
ht=0
while :; do
ht=\$((ht + 1))
h=\$(timeout 60 lshal list --types=b -i --neat 2>&1); e=\$?
case "\$h" in *"Failed to list services"*) [ \$ht -lt 5 ] && { sleep 10; continue; } ;; esac
break
done
n=\$(printf '%s\n' "\$h" | sed -n 's/^[[:space:]]*\([a-z][^[:space:]]*::[^[:space:]]*\).*/\1/p')
echo "hwrc \$e tries \$ht"
case "\$h" in *"Failed to list services"*) echo "hwerr \$(printf '%s\n' "\$h" | grep -m1 'Failed to list services')" ;;
*) [ \$e != 124 ] && [ \$((e & 3)) = 0 ] && echo "hwlist \$(printf '%s\n' "\$n" | grep -c .)" ;; esac
printf '%s\n' "\$n" | sed -n 's/^./hwname &/p'
printf '%s\n' "\$h" | grep -v '^[[:space:]]*[a-z][^[:space:]]*::' | grep . | head -n 5 | sed 's/^/hwmsg /'
for k in 1 2 3; do
a=\$(cut -d' ' -f1 /proc/uptime | tr -d .)
f=\$(timeout 60 lshal list --types=b -i --neat 2>&1 | grep -c 'Failed to list services')
echo "hwping \$(( (\$(cut -d' ' -f1 /proc/uptime | tr -d .) - a) * 10 )) \$f"
done
cat /proc/cohost | sed 's/^/cohost /'
cat /proc/umlstat | sed 's/^/umlstat /'
grep -E '^pg(scan|steal)' /proc/vmstat | sed 's/^/vmstat /'
echo "step proc \$((SECONDS - t0))"
dmesg | tail -n 3000 | grep -E '$KPAT' | sed 's/^/kmsg /'
echo "step dmesg \$((SECONDS - t0))"
timeout 120 logcat -d -b crash | sed -n 's/.*pid: \([0-9]*\),.*>>> \([^ ]*\) <<<.*/crash \2 \1/p; s/.*Process: \([^ ,]*\), PID: \([0-9]*\).*/crash \1 \2/p' | sort -u
echo "step crash \$((SECONDS - t0))"
z=\$(pidof zygote64)
[ -n "\$z" ] && timeout 60 logcat -d -b main --pid=\$z | grep -m1 -i collector | sed 's/^/gc /'
getprop | sed -n 's/^\[init\.svc\.\(.*\)\]: \[\(.*\)\]\$/svcend \1 \2/p'
echo "uptimeend \$(cut -d' ' -f1 /proc/uptime)"
echo "collect \$((SECONDS - t0)) s"
} 2>&1 )
printf '%s\n' "\$r" | sed "s/^/\$P /"
echo "\$P end \$(printf '%s\n' "\$r" | wc -l)"
echo \$k > /proc/sys/kernel/printk
}
t2() {
s=\$SECONDS
while [ "\$(getprop $prop)" != "$val" ] && [ \$((SECONDS - s)) -lt $WAIT_MAX ]; do sleep 5; done
echo "\$(printf 'T%s|' 2) wait \$(getprop $prop) \$((SECONDS - s))"
sleep $SETTLE
su 0 sh -c "\$(typeset -f t2c); t2c"
}
t2
EOF

# 什么时候关 QEMU：探针打完 end 行；FAIL_FAST 时出现 FAIL/HANG 类的行也关
SA='T2[|] end [0-9]'
[ "${FAIL_FAST:-1}" = 1 ] && SA="$SA|$(grep -E '^(FAIL|HANG)	' "$PAT" | cut -f2 | paste -sd'|')"
[ -n "${STOP_AT:-}" ] && SA="$SA|$STOP_AT"

LOG="$OUT/$name.log"
t0=$(date +%s)
echo "$(date '+%m-%d %H:%M') $name: cohost=$COHOST ncpus=$NCPUS kernel $md5 args '$EXTRA', probe after ${PROBE_START:-240} s waits for $WAIT_PROP"
PROBE_EXTRA="$P" PROBE_START="${PROBE_START:-240}" PROBE_EVERY=99999 PROBE_ONLY_EXTRA=1 HOST_PROBE="${HOST_PROBE:-60}" \
  STOP_AT="$SA" "$HERE/qemu-test.sh" "$KERNEL" "$IMG" "$LOG" "${TIMEOUT:-3000}" \
  kimage=shared cohost_layout=1 cohost=$COHOST ncpus=$NCPUS printk.time=1 log_buf_len=4M $EXTRA > "$OUT/$name.qemu.out" 2>&1
t=$(( $(date +%s) - t0 ))
rm -f "$W/qemu/work.img"		# 1.4 GB 以上，下一次开机 qemu-test.sh 会重新做

python3 -I "$HERE/c3-judge.py" parse "$LOG" "$OUT/$name.json" "$PAT" \
  kernel="$md5" ncpus="$NCPUS" cohost="$COHOST" args="$EXTRA" wait_prop="$prop" wait_val="$val" wall="$t"
refs=()
[ -d "$REFDIR" ] && for r in "$REFDIR"/*.json; do [ -e "$r" ] && refs+=("$r"); done
python3 -I "$HERE/c3-judge.py" compare "$OUT/$name.json" "${refs[@]}" > "$OUT/$name.txt"
res=$(sed -n 's/^RESULT //p' "$OUT/$name.txt")
verdict=${res##*| }
# 经典开机：判为 ok（或还没有参照，自己的类别是 ok）就收进参照，凑够 REF_MAX 份
if [ "$COHOST" = off ] && [ ${#refs[@]} -lt "${REF_MAX:-2}" ] && { [ "$verdict" = ok ] || [ "$verdict" = "ok (no reference)" ]; }; then
  mkdir -p "$REFDIR" && cp "$OUT/$name.json" "$REFDIR/$(date +%m%d-%H%M)-$name.json"
  res="$res | added to reference ($(( ${#refs[@]} + 1 )) of ${REF_MAX:-2})"
fi
grep -v '^RESULT ' "$OUT/$name.txt"
[ "$verdict" = ok ] || [ "$verdict" = "ok (no reference)" ] && [ -z "${KEEP:-}" ] && rm -f "$LOG"
rm -f "$OUT/$name.qemu.out"
line="$(date '+%m-%d %H:%M') $name cohost=$COHOST ncpus=$NCPUS ${t}s refs ${#refs[@]} | $res"
echo "$line" >> "$OUT/runs.log"
echo "$line"
