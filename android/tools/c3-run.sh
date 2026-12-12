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
#   TIMEOUT=<秒>          QEMU 超时，默认 9000（R2b：采样加了 lshal，一次开机到 2000-2300 秒；R2c：主机慢的时段、
#                         加了 logcat 那几步以后，经典开机也要 4800 秒，同址 5300-6200 秒；Rfix：主机慢一倍的时段
#                         经典开机 6431 秒，采样就 4929 秒，6600 差点不够）
#   STOP_AT=<正则>        另外加的提前结束条件（qemu-test.sh 的 STOP_AT）
#   FAIL_FAST=0           出了 FAIL/HANG 类的行也不提前关 QEMU（默认关：结论已经定了，省下 QEMU 时间）
#   REFDIR=<目录>         参照放哪，默认 android/.work/c3-ref/<内核 md5 前 12 位>-n<ncpus>/
#   REF_MAX=<n>           COHOST=off 的开机判为 ok（或还没有参照）时，参照不到 n 份就把它加进去，默认 2（「经典的一对」）；
#                         0 = 不加
#   KEEP=1                通过的开机也留整份日志（默认只留摘要 .json 和报告 .txt）
#   WATCHDOG=<秒>         cohost_watchdog=，默认 60，0 = 不开。参照和这次用同一个值
#   HOST_PROBE=<秒>       外层系统里每隔多久数一次借用进程的开销，默认 60（qemu-test.sh）
#   GFX=1                 在云端主机上起渲染器（qemu-test.sh 的 GFX）；不能和 CKPT 一起用
#   NIC=1                 虚拟机网卡（qemu-test.sh 的 NIC：外层系统里的 vmnet，网关 NETGW，默认 192.168.127.1）。
#                         探针 ping 网关（netping）、记 eth1 的地址和收发计数（netaddr、netdev）；参照目录多一段 -nic（R3）
#   要等 sys.boot_completed=1 的经典开机（CloudBC）：GFX=1 WAIT_PROP=sys.boot_completed=1，额外内核参数 time_dilate=10。
#                         探针里的等待和超时（WAIT_MAX、SETTLE、logcat/lshal 的 timeout）都按客户机的时间算，
#                         time_dilate=10 时在主机上是 10 倍长
#   CKPT=<分钟>           每隔这么多分钟存一次档（qemu-test.sh 的 CKPT，存档在 CKPT_DIR，默认 .work/qemu/ckpt）：
#                         容器重启后用 RESUME=<存档目录> tools/c3-run.sh（不带参数）接着跑，跑完照常判定。QEMU 被 kill -9
#                         时退出码 75、存档留着。runs.log 的那一行多一段「ckpt <存了几次> resumed <接着跑了几次>」，秒数是
#                         客户机真跑的时间（不算存档停的、容器重启丢掉的）
#   PROBE_PRE=<文件>      采样最前面插进去的命令（查卡住的开机：配合短的 WAIT_MAX，见下面 PRE=）
#   HUNG=<秒>             hung task 检查的超时（sysctl.kernel.hung_task_timeout_secs=），默认 120，0 = 用内核自己的（20 秒）。
#                         采样那 6-11 分钟里系统忙到经典开机也会有任务 D 状态等 20 秒以上，「blocked for more than」
#                         按 HANG 算就把经典开机也判成卡住（R1-gate 审查第 11 条）。没有把这类行降成 WARN：真卡住 120 秒以上的还要报
# 每次开机都加 kimage=shared cohost_layout=1 printk.time=1 log_buf_len=4M（和 HUNG 那一项），参照也是：比的只有 cohost= 不一样。
# 结果目录里：runs.log（一次一行）、run-<i>.txt（报告）、run-<i>.json（摘要），不通过的留 run-<i>.log。
# 跑完删掉工作盘 .work/qemu/work.img（1.4 GB 以上，盘只剩几 GB）。
# 失败模式在 c3-patterns.txt，和 cohost-stress.sh 共用；判定规则见 c3-judge.py 开头。
# 耗时（云端、3 个 CPU、经典开机）：zygote 在 490-710 秒起来，采样那会儿系统很忙，一次采样要 6-11 分钟，
# 一次开机一共 20-27 分钟（R2b 的探针加了 lshal 以后 29-34 分钟；R2c 加了 logcat 那几步、主机又慢的时段，80-100 分钟：
# 采样里一次 logcat -d 就要 50-80 秒，dmesg 那一步 15-30 分钟，经典和同址一样）。跑的时候别改这个脚本和 qemu-test.sh（bash 边跑边读脚本文件）。
set -u
HERE="$(cd "$(dirname "$0")" && pwd)"
W="${WORK:-$HERE/../.work}"
# RESUME=<存档目录>：这次运行的变量（结果目录、名字、参照……）在存档目录的 caller.c3-run 里，接着跑 QEMU 后照常判定
if [ -n "${RESUME:-}" ]; then
CK=$(cd "$RESUME" && pwd) || exit 1
. "$CK/caller.c3-run" || exit 1
echo "$(date '+%m-%d %H:%M') $name: resumed from $CK ($(python3 -I "$HERE/qemu-ckpt.py" info "$CK"))"
RESUME="$CK" "$HERE/qemu-test.sh" >> "$OUT/$name.qemu.out" 2>&1
qrc=$?
else
KERNEL=$1 IMG=$2 OUT=$(realpath -m "$3"); shift 3
COHOST="${COHOST:-off}" NCPUS="${NCPUS:-3}"
WAIT_PROP="${WAIT_PROP:-init.svc.zygote=running}" WAIT_MAX="${WAIT_MAX:-900}" SETTLE="${SETTLE:-60}"
PAT="$HERE/c3-patterns.txt"
mkdir -p "$OUT"
md5=$(md5sum "$KERNEL" | cut -c1-12)
# 带渲染器（GFX / GFX_SOCK）或 time_dilate= 的开机和不带的不是一回事，参照分开放：<md5>-n<ncpus>[-gfx][-d<n>]（CloudBC）
rs=; { [ -n "${GFX:-}" ] || [ -n "${GFX_SOCK:-}" ]; } && rs=-gfx
# NIC=1（网卡，R3）的开机也和不带的分开放：安卓多了 eth1 和以太网那套服务
[ -n "${NIC:-}" ] && rs="$rs-nic"
td=$(printf '%s\n' "$@" | sed -n 's/^time_dilate=\([0-9]*\)$/\1/p' | tail -n 1)
[ -n "$td" ] && [ "$td" != 1 ] && rs="$rs-d$td"
REFDIR="${REFDIR:-$W/c3-ref/$md5-n$NCPUS$rs}"
EXTRA="$* cohost_watchdog=${WATCHDOG:-60}"
[ "${WATCHDOG:-60}" = 0 ] && EXTRA="$*"
[ "${HUNG:-120}" = 0 ] || EXTRA="$EXTRA sysctl.kernel.hung_task_timeout_secs=${HUNG:-120}"
EXTRA="$(echo $EXTRA)"
i=1; while [ -e "$OUT/run-$i.json" ]; do i=$((i + 1)); done
name="run-$i"

# 探针：在控制台 shell（shell 用户）里定义两个函数再调用。先等 WAIT_PROP，再等 SETTLE 秒，然后一次 su 0 sh 采样
# （su 在这个模拟环境里一次要 20 秒上下，只用一次；采样函数用 typeset -f 传过去，不用 here-doc：
# mksh 的 here-doc 要在 /data/local 建临时文件，shell 用户建不了）。输出行都带「T2| 」前缀，采样的最后一行「T2| end N」
# （N = 采样打出的行数；R2c 起每行一出来就打，不攒到最后：采样超时的那次也看得到做到哪一步）。前缀由 printf 在安卓里拼出来，敲进去的命令回显里没有，日志里认得出哪些是输出。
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
# R2c 加的：logcat 走不走得通（logd 同址时它是读写日志的那一端），放在采样最前面（后面的步骤在慢主机上要几十分钟）。
# 先记 logd 每个线程的状态和 wchan（logdtask start …），和 main 缓冲区最新一行（loglast start <logcat 用了多少毫秒>
# ms now <当前时间> | <那一行>：时间差得远就是 logd 不收新日志了）。然后 log 写一行带唯一标记的日志（经 logdw socket），
# 每 5 秒用 logcat -d 读一次（经 logdr，dump 模式；一次最多 4 分钟），最多 15 分钟，打「logmark <找到几行> <写后多少毫秒>
# ms tries <n> rc <log 的退出码> log <log 本身用了多少毫秒> ms」；再起一个不带 -d 的 logcat 跟着读，3 秒后另写一行，
# 每秒看一次，最多 10 分钟，打「logwatch <找到几行> <毫秒> ms rc <n>」（logd 得在有新日志时叫醒等着的读者）。logdrop 是 events 缓冲区里 liblog 记的
# 「丢了几条」的行数（logdw 的 socket 满了 liblog 就丢）。最后数各个缓冲区的行数（logbuf <缓冲区> <行数>），
# events 缓冲区里最多的 8 个 tag（logev <行数> <tag>：同址和经典的 events 行数差了一倍多，R2c run-5/6，看是哪类日志）。
# 再记一遍 logdtask / loglast（end）。
# 最早一版只等 1 秒、跟读 10 秒：主机慢一倍的那次同址开机（R2c run-3）两样都是 0，分不清是丢了还是晚了，所以改成等；
# 第二版每次 logcat -d 只给 30 秒、一共等 2 分钟，可 R2c run-5 里一次 logcat -d -t 1 就要 53-65 秒，跟读的那个
# 写后 113 秒才看到，所以放到一次 2 分钟、一共 5 分钟。Rfix：主机慢一倍的时段（zygote 1053 秒）经典开机 log 本身
# 40 秒、logcat -d 一次超过 2 分钟，5 分钟里只试了 2 次、没读到（跟读的 177 秒看到），所以再放到一次 4 分钟、
# 一共 15 分钟，跟读的最多 10 分钟：只在读不到时才多花时间。
# lshal 的超时也从 60 秒放到 120 秒，超时（124）也重试：同一次开机里一次 lshal 要 67-83 秒，60 秒超时把它当成没答。
# 等属性和各步的秒数按 /proc/uptime 算，不用 mksh 的 SECONDS：SECONDS 跟着墙上时间走，system_server 起来后把时钟
# 拨到编译时间（2023 年），SECONDS 一下子跳了 17 亿，等 sys.boot_completed 的循环当场以为超时了（CloudBC）。
# R4 加的：events 缓冲区里的 boot_progress_*（zygote、system_server 一路到 boot_progress_enable_screen）和
# sf_stop_bootanim、wm_boot_animation_done，各一行「bootev <名字> <值>」（值是那时的开机毫秒数）：参照都有、这次没有的
# 名字算差别。ART 用的是哪种 GC：gc 行（zygote 日志里的 collector）在这个镜像上一直是空的，所以再打一行 gcinfo：
# zygote 开着几个 userfaultfd、堆里有哪些 space（region space 是 CC，带 moving space 的是用 userfaultfd 的 CMC）、
# 相关的属性。只报不判。
# R4：崩溃缓冲区不空时，crash 行之后把 tombstone 摘要（信号、出错地址、abort 原因、回溯，最多 260 行）和最后 120 行
# E 级日志原样打出来（crashlog / errlog 行，只报不判）：偶发的崩溃下一次开机不一定再有，只有名字和 pid 查不下去。
# 0065：gfefault 行是 goldfish pipe 驱动收发时宿主返回 EFAULT、摸一遍缓冲区后重试的次数（/proc/gfpipe_stats），只报不判。
# hwping 的循环变量原来也叫 k，把采样前存下的 printk 级别冲掉了（采样完写回去的是 3），R2c 改成 j。
bracket() { sed -E 's/^([A-Za-z])/[\1]/'; }
KPAT=$( { grep -v '^#' "$PAT" | grep . | cut -f2
  echo 'Run /init as init process'; echo 'init: init second stage started'
  echo 'init: starting service .'
  echo "init: Service .* (received signal|exited with status)"; } | bracket | paste -sd'|')
prop=${WAIT_PROP%%=*} val=${WAIT_PROP#*=}
NETGW="${NETGW:-192.168.127.1}"
# PROBE_PRE=<文件>：采样最前面（uptime、svc 之后）原样插进去的命令，在 su 0 的 shell 里跑，输出照样带前缀。
# 查卡住的开机用（R4：把 WAIT_MAX 设短，属性等不到也照样采样，这里打线程状态、内核栈、logcat 尾巴）
PRE=; [ -n "${PROBE_PRE:-}" ] && PRE=$(cat "$PROBE_PRE")
P="$OUT/$name.probe"
cat > "$P" <<EOF
t2c() {
P=\$(printf 'T%s|' 2)
t0=\$(cut -d. -f1 /proc/uptime)
k=\$(cut -f1 /proc/sys/kernel/printk)
echo 1 > /proc/sys/kernel/printk
{
echo "uptime \$(cut -d' ' -f1 /proc/uptime)"
getprop | sed -n 's/^\[init\.svc\.\(.*\)\]: \[\(.*\)\]\$/svc \1 \2/p'
$PRE
echo "procs \$(ls -d /proc/[0-9]* | wc -l) threads \$(ls -d /proc/[0-9]*/task/[0-9]* | wc -l)"
up() { cut -d' ' -f1 /proc/uptime | tr -d .; }
gfp() { sed -n -E 's/^(rx|wake|read|tx): ([0-9]+),.*/\1 \2/p' /proc/gfpipe_stats 2>/dev/null | tr '\n' ' '; }
echo "gfpipe start \$(gfp)"
echo "netaddr \$(ip -4 -o addr show eth1 2>&1 | head -n 1)"
echo "netdev start \$(grep 'eth1:' /proc/net/dev)"
echo "netping \$(timeout 120 ping -c 3 -w 60 $NETGW 2>&1 | grep -E 'transmitted|rtt' | tr '\n' ' ')"
echo "r5buddy before screencap: \$(tr -s ' ' < /proc/buddyinfo | tr '\n' '|') \$(grep -E '^(MemFree|MemAvailable)' /proc/meminfo | tr -s ' ' | tr '\n' ' ')"
a=\$(up)
timeout 300 screencap -p /data/local/tmp/t2-cap.png > /dev/null 2>&1; e=\$?
echo "r5buddy after screencap: \$(tr -s ' ' < /proc/buddyinfo | tr '\n' '|')"
echo "screencap rc \$e bytes \$(wc -c < /data/local/tmp/t2-cap.png 2>/dev/null) \$(( (\$(up) - a) * 10 )) ms md5 \$(md5sum < /data/local/tmp/t2-cap.png 2>/dev/null | cut -c1-12)"
rm -f /data/local/tmp/t2-cap.png
logd_state() {
for t in /proc/\$(pidof logd)/task/*; do echo "logdtask \$1 \$(cat \$t/comm) \$(cut -d' ' -f3 \$t/stat) \$(cat \$t/wchan 2>/dev/null)"; done
a=\$(up)
l=\$(timeout 30 logcat -d -b main -t 1 2>&1 | tail -n 1)
echo "loglast \$1 \$(( (\$(up) - a) * 10 )) ms now \$(date +'%m-%d %H:%M:%S') | \$l"
}
logd_state start
m="t2logd-\$\$-\$(cut -d' ' -f1 /proc/uptime)"
a=\$(up)
log -p i -t T2LOGD "\$m"; le=\$?
lw=\$(( (\$(up) - a) * 10 ))
i=0; f=0
while :; do
sleep 5; i=\$((i + 1))
f=\$(timeout 240 logcat -d -s T2LOGD:I 2>&1 | grep -c -F "\$m") && [ "\$f" -gt 0 ] && break
[ \$(( \$(up) - a )) -ge 90000 ] && break
done
echo "logmark \$f \$(( (\$(up) - a) * 10 )) ms tries \$i rc \$le log \$lw ms"
w=/data/local/tmp/t2-logwatch
rm -f \$w
logcat -s T2LOGW:I > \$w 2>&1 &
lp=\$!
sleep 3
a=\$(up)
log -p i -t T2LOGW "\$m"; le=\$?
i=0
while [ \$i -lt 600 ] && ! grep -q -F "\$m" \$w; do sleep 1; i=\$((i + 1)); done
echo "logwatch \$(grep -c -F "\$m" \$w) \$(( (\$(up) - a) * 10 )) ms rc \$le"
kill \$lp 2>/dev/null; wait; rm -f \$w
echo "logdrop \$(timeout 30 logcat -d -b events 2>/dev/null | grep -c ' liblog')"
l=\$(timeout 60 service list 2>/dev/null)
echo "svclist \$(printf '%s\n' "\$l" | sed -n 's/^Found \([0-9]*\) services.*/\1/p')"
printf '%s\n' "\$l" | sed -n 's/^[0-9][0-9]*[[:space:]][[:space:]]*\([^:]*\):.*/svcname \1/p'
for b in main system events crash kernel; do echo "logbuf \$b \$(timeout 30 logcat -d -b \$b 2>/dev/null | wc -l)"; done
timeout 120 logcat -d -b events -v tag 2>/dev/null | sed -n 's/^.\/\([^ (]*\).*/\1/p' | sort | uniq -c | sort -rn | head -n 8 | sed 's/^ */logev /'
logd_state end
ht=0
while :; do
ht=\$((ht + 1))
h=\$(timeout 120 lshal list --types=b -i --neat 2>&1); e=\$?
case "\$e \$h" in "124 "*|*"Failed to list services"*) [ \$ht -lt 5 ] && { sleep 10; continue; } ;; esac
break
done
n=\$(printf '%s\n' "\$h" | sed -n 's/^[[:space:]]*\([a-z][^[:space:]]*::[^[:space:]]*\).*/\1/p')
echo "hwrc \$e tries \$ht"
case "\$h" in *"Failed to list services"*) echo "hwerr \$(printf '%s\n' "\$h" | grep -m1 'Failed to list services')" ;;
*) [ \$e != 124 ] && [ \$((e & 3)) = 0 ] && echo "hwlist \$(printf '%s\n' "\$n" | grep -c .)" ;; esac
printf '%s\n' "\$n" | sed -n 's/^./hwname &/p'
printf '%s\n' "\$h" | grep -v '^[[:space:]]*[a-z][^[:space:]]*::' | grep . | head -n 5 | sed 's/^/hwmsg /'
for j in 1 2 3; do
a=\$(cut -d' ' -f1 /proc/uptime | tr -d .)
f=\$(timeout 120 lshal list --types=b -i --neat 2>&1 | grep -c 'Failed to list services')
echo "hwping \$(( (\$(cut -d' ' -f1 /proc/uptime | tr -d .) - a) * 10 )) \$f"
done
cat /proc/cohost | sed 's/^/cohost /'
cat /proc/umlstat | sed 's/^/umlstat /'
grep -E '^pg(scan|steal)' /proc/vmstat | sed 's/^/vmstat /'
echo "step proc \$((\$(cut -d. -f1 /proc/uptime) - t0))"
dmesg | tail -n 3000 | grep -E '$KPAT' | sed 's/^/kmsg /'
echo "step dmesg \$((\$(cut -d. -f1 /proc/uptime) - t0))"
timeout 120 logcat -d -b crash | sed -n 's/.*pid: \([0-9]*\),.*>>> \([^ ]*\) <<<.*/crash \2 \1/p; s/.*Process: \([^ ,]*\), PID: \([0-9]*\).*/crash \1 \2/p' | sort -u
c=\$(timeout 120 logcat -d -b crash -v brief 2>/dev/null | grep -E 'F/DEBUG|F/libc|E/AndroidRuntime' | head -n 260)
if [ -n "\$c" ]; then printf '%s\n' "\$c" | sed 's/^/crashlog /'; timeout 120 logcat -d -v brief '*:E' 2>/dev/null | tail -n 120 | sed 's/^/errlog /'; fi
echo "step crash \$((\$(cut -d. -f1 /proc/uptime) - t0))"
z=\$(pidof zygote64)
[ -n "\$z" ] && timeout 60 logcat -d -b main --pid=\$z | grep -m1 -i collector | sed 's/^/gc /'
[ -n "\$z" ] && echo "gcinfo zygote64 uffd_fds \$(ls -l /proc/\$z/fd 2>/dev/null | grep -c userfaultfd) spaces \$(sed -n 's/.*\[anon:dalvik-\(.*space[^]]*\)\].*/\1/p' /proc/\$z/maps 2>/dev/null | sort -u | tr '\n' ',') props \$(getprop | grep -i -E 'uffd|gctype|gc_' | tr -d '\n')"
timeout 120 logcat -d -b events 2>/dev/null | sed -n -E 's/.* I (boot_progress_[a-z_]*|sf_stop_bootanim|wm_boot_animation_done): ([0-9]*).*/bootev \1 \2/p'
lf=threadtime; logcat -d -b crash -v monotonic -t 1 > /dev/null 2>&1 && lf=monotonic
echo "r5fmt \$lf"
timeout 120 logcat -d -b crash -v \$lf 2>/dev/null | grep -E 'DEBUG.*(pid: [0-9]+, tid|Cmdline:|signal [0-9]+|Abort message)' | head -n 40 | sed 's/^/r5crash /'
cc=\$(timeout 120 logcat -d -b all -v \$lf 2>/dev/null | grep -E '^ *[0-9]' | grep -i -E 'composer|hwc|SurfaceFlinger' | cut -c1-200)
{ printf '%s\n' "\$cc" | head -n 14; echo '...'; printf '%s\n' "\$cc" | tail -n 4; } | sed 's/^/r5composer /'
echo "r5sfpoll \$(timeout 120 logcat -d -b all -v \$lf 2>/dev/null | grep -c 'SurfaceFlingerAIDL')"
sed 's/^/r5gfp /' /proc/gfpipe_stats 2>/dev/null
echo "gfpipe end \$(gfp)"
echo "gfefault \$(sed -n 's/^host I.O retried after EFAULT: //p' /proc/gfpipe_stats 2>/dev/null)"
l=\$(timeout 60 service list 2>/dev/null)
echo "svclistend \$(printf '%s\n' "\$l" | sed -n 's/^Found \([0-9]*\) services.*/\1/p')"
printf '%s\n' "\$l" | sed -n 's/^[0-9][0-9]*[[:space:]][[:space:]]*\([^:]*\):.*/svcnameend \1/p'
echo "focus \$(timeout 120 dumpsys window displays 2>/dev/null | grep -m 1 mCurrentFocus)"
timeout 60 logcat -d -b events 2>/dev/null | grep -E 'am_anr|am_crash|am_proc_died|am_process_start_timeout' | tail -n 8 | sed 's/^/amev /'
echo "netdev end \$(grep 'eth1:' /proc/net/dev)"
getprop | sed -n 's/^\[init\.svc\.\(.*\)\]: \[\(.*\)\]\$/svcend \1 \2/p'
echo "uptimeend \$(cut -d' ' -f1 /proc/uptime)"
echo "collect \$((\$(cut -d. -f1 /proc/uptime) - t0)) s"
} 2>&1 | { n=0; while IFS= read -r x; do echo "\$P \$x"; n=\$((n + 1)); done; echo "\$P end \$n"; }
echo \$k > /proc/sys/kernel/printk
}
t2() {
s=\$(cut -d. -f1 /proc/uptime)
while [ "\$(getprop $prop)" != "$val" ] && [ \$((\$(cut -d. -f1 /proc/uptime) - s)) -lt $WAIT_MAX ]; do sleep 5; done
echo "\$(printf 'T%s|' 2) wait \$(getprop $prop) \$((\$(cut -d. -f1 /proc/uptime) - s))"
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
REF_MAX="${REF_MAX:-2}" KEEP="${KEEP:-}"
echo "$(date '+%m-%d %H:%M') $name: cohost=$COHOST ncpus=$NCPUS kernel $md5 args '$EXTRA', probe after ${PROBE_START:-240} s waits for $WAIT_PROP"
rm -f "$LOG.ckpt"
if [ -n "${CKPT:-}" ]; then
  # 判定要用的变量存进存档目录（qemu-test.sh 清存档目录时留着 caller.*），RESUME 时读回来
  CK=$(realpath -m "${CKPT_DIR:-$W/qemu/ckpt}")
  mkdir -p "$CK" && rm -f "$CK"/caller.*
  declare -p KERNEL md5 OUT name LOG P PAT COHOST NCPUS EXTRA prop val REFDIR REF_MAX KEEP t0 > "$CK/caller.c3-run"
  echo "checkpoint every $CKPT min in $CK; after a container restart: RESUME=$CK $0"
fi
CKPT_DISCARD=1 PROBE_EXTRA="$P" PROBE_START="${PROBE_START:-240}" PROBE_EVERY=99999 PROBE_ONLY_EXTRA=1 HOST_PROBE="${HOST_PROBE:-60}" \
  STOP_AT="$SA" "$HERE/qemu-test.sh" "$KERNEL" "$IMG" "$LOG" "${TIMEOUT:-9000}" \
  kimage=shared cohost_layout=1 cohost=$COHOST ncpus=$NCPUS printk.time=1 log_buf_len=4M $EXTRA > "$OUT/$name.qemu.out" 2>&1
qrc=$?
fi
# QEMU 被 kill -9、存档留着（qemu-test.sh 退出码 75）：不判定，等 RESUME
if [ $qrc = 75 ]; then
  echo "$(date '+%m-%d %H:%M') $name: QEMU killed, checkpoint kept; continue with: RESUME=$CK $0"
  exit 75
fi
# 接着跑没成（存档读不进来等，原因在 $name.qemu.out 和 $name.log.ckpt）：日志是半截的，不判定
if [ -n "${RESUME:-}" ] && [ $qrc != 0 ]; then
  echo "$(date '+%m-%d %H:%M') $name: resume failed (qemu-test.sh exit $qrc), see $OUT/$name.qemu.out and $LOG.ckpt"
  exit $qrc
fi
t=$(( $(date +%s) - t0 ))
ck=
# 存过档的：秒数换成客户机真跑的时间（qemu-ckpt.py 最后一行 end run N s），再记存了几次、接着跑了几次
if [ -f "$LOG.ckpt" ]; then
  tr=$(sed -n 's/.* end run \([0-9]*\) s.*/\1/p' "$LOG.ckpt" | tail -n 1)
  [ -n "$tr" ] && t=$tr
  ck="ckpt $(grep -c ' ckpt [0-9]* ok ' "$LOG.ckpt") resumed $(grep -c ' resumed ckpt ' "$LOG.ckpt") "
fi
rm -f "$W/qemu/work.img"		# 1.4 GB 以上，下一次开机 qemu-test.sh 会重新做

python3 -I "$HERE/c3-judge.py" parse "$LOG" "$OUT/$name.json" "$PAT" \
  kernel="$md5" ncpus="$NCPUS" cohost="$COHOST" args="$EXTRA" wait_prop="$prop" wait_val="$val" wall="$t"
refs=()
[ -d "$REFDIR" ] && for r in "$REFDIR"/*.json; do [ -e "$r" ] && refs+=("$r"); done
python3 -I "$HERE/c3-judge.py" compare "$OUT/$name.json" "${refs[@]}" > "$OUT/$name.txt"
res=$(sed -n 's/^RESULT //p' "$OUT/$name.txt")
verdict=${res##*| }
# 经典开机：判为 ok（或还没有参照，自己的类别是 ok）就收进参照，凑够 REF_MAX 份
if [ "$COHOST" = off ] && [ ${#refs[@]} -lt "$REF_MAX" ] && { [ "$verdict" = ok ] || [ "$verdict" = "ok (no reference)" ]; }; then
  mkdir -p "$REFDIR" && cp "$OUT/$name.json" "$REFDIR/$(date +%m%d-%H%M)-$name.json"
  res="$res | added to reference ($(( ${#refs[@]} + 1 )) of $REF_MAX)"
fi
grep -v '^RESULT ' "$OUT/$name.txt"
[ "$verdict" = ok ] || [ "$verdict" = "ok (no reference)" ] && [ -z "$KEEP" ] && rm -f "$LOG"
rm -f "$OUT/$name.qemu.out"
line="$(date '+%m-%d %H:%M') $name cohost=$COHOST ncpus=$NCPUS ${t}s ${ck}refs ${#refs[@]} | $res"
echo "$line" >> "$OUT/runs.log"
echo "$line"
