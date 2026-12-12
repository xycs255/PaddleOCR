#!/bin/bash
# C3 R5：安卓里的 reboot 和 reboot -p（同址的 init 是 pid 1，关机最后那个系统调用也在借用进程里）。
# 一次运行两次开机：第一次开到 sys.boot_completed=1 就在控制台敲 reboot，UML 该以 99 退出，外层脚本接着开第二次；
# 第二次再开到 sys.boot_completed=1，敲 reboot -p，UML 该以 0 退出。每次 UML 退出后外层系统里不该剩借用进程
# （qemu-test.sh 的 leftovers：「还映射着 uml-physmem 的进程：0」）。
#
# 用法：tools/c3-reboot.sh <UML 内核（glibc 版）> <镜像目录> <结果目录> [额外内核参数…]
# 环境变量：COHOST=<列表>（默认 all）、NCPUS（默认 3）、TIMEOUT（秒，默认 14000）、WAIT_MAX（等 boot_completed 的客户机秒数，默认 900）、
#           CMD1 / CMD2（两次敲的命令，默认 reboot 和 reboot -p）。GFX=1 NIC=1 time_dilate=10 和 c3-run.sh 一样。
# 结果：<结果目录>/reboot-<i>.log 和一行判定写进 <结果目录>/reboot.log：ok 或 WRONG（哪几条没满足）。
# 不比参照：判的是退出码、重启后又开到 boot_completed、没有 c3-patterns.txt 里的 FAIL/HANG 行、没有剩下的进程。
set -u
HERE="$(cd "$(dirname "$0")" && pwd)"
W="${WORK:-$HERE/../.work}"
KERNEL=$1 IMG=$2 OUT=$(realpath -m "$3"); shift 3
COHOST="${COHOST:-all}" NCPUS="${NCPUS:-3}" WAIT_MAX="${WAIT_MAX:-900}"
CMD1="${CMD1:-reboot}" CMD2="${CMD2:-reboot -p}"
mkdir -p "$OUT"
i=1; while [ -e "$OUT/reboot-$i.log" ]; do i=$((i + 1)); done
LOG="$OUT/reboot-$i.log"
# 探针：等 boot_completed、等 10 秒，再敲命令。输出行带「T5| 」前缀（由 printf 拼，回显里认得出）
mk() {
cat > "$1" <<EOF
t5() {
s=\$(cut -d. -f1 /proc/uptime)
while [ "\$(getprop sys.boot_completed)" != 1 ] && [ \$((\$(cut -d. -f1 /proc/uptime) - s)) -lt $WAIT_MAX ]; do sleep 5; done
echo "\$(printf 'T%s|' 5) bc \$(getprop sys.boot_completed) up \$(cut -d' ' -f1 /proc/uptime) boot $2"
sleep 10
echo "\$(printf 'T%s|' 5) cmd $3"
$3
}
t5
EOF
}
P1="$OUT/reboot-$i.p1"; P2="$OUT/reboot-$i.p2"
mk "$P1" 1 "$CMD1"; mk "$P2" 2 "$CMD2"
echo "$(date '+%m-%d %H:%M') reboot-$i: cohost=$COHOST ncpus=$NCPUS kernel $(md5sum "$KERNEL" | cut -c1-12) '$CMD1' then '$CMD2'"
t0=$(date +%s)
BOOTS=2 PROBE_EXTRA_1="$P1" PROBE_EXTRA_2="$P2" PROBE_ONLY_EXTRA=1 PROBE_START="${PROBE_START:-240}" PROBE_EVERY=99999 \
  "$HERE/qemu-test.sh" "$KERNEL" "$IMG" "$LOG" "${TIMEOUT:-14000}" \
  kimage=shared cohost_layout=1 cohost=$COHOST ncpus=$NCPUS printk.time=1 log_buf_len=4M cohost_watchdog=60 \
  sysctl.kernel.hung_task_timeout_secs=120 "$@" > "$OUT/reboot-$i.qemu.out" 2>&1
rm -f "$W/qemu/work.img"
t=$(( $(date +%s) - t0 ))
# 判定
txt=$(tr -d '\r' < "$LOG")
bad=()
n99=$(printf '%s\n' "$txt" | grep -c '^HOST: UML 退出 99')
n0=$(printf '%s\n' "$txt" | grep -c '^HOST: UML 退出 0$')
nbc=$(printf '%s\n' "$txt" | grep -c 'T5| bc 1 ')
nleft=$(printf '%s\n' "$txt" | grep -c '^HOST: 还映射着 uml-physmem 的进程：0（')
[ "$n99" = 1 ] || bad+=("exit 99 seen $n99 times, want 1 (after '$CMD1')")
[ "$n0" = 1 ] || bad+=("exit 0 seen $n0 times, want 1 (after '$CMD2')")
[ "$nbc" = 2 ] || bad+=("boot_completed seen in $nbc of 2 boots")
[ "$nleft" = 2 ] || bad+=("0 processes left mapping uml-physmem in $nleft of 2 exits")
fl=$(printf '%s\n' "$txt" | grep -E "$(grep -E '^(FAIL|HANG)	' "$HERE/c3-patterns.txt" | cut -f2 | paste -sd'|')" | grep -v 'T5|' | head -n 5)
[ -z "$fl" ] || bad+=("failure lines: $(printf '%s' "$fl" | tr '\n' ';' | cut -c1-400)")
if [ ${#bad[@]} = 0 ]; then res=ok; else res="WRONG: $(IFS='|'; echo "${bad[*]}")"; fi
# 重启和关机各花了多久（客户机 uptime 到 UML 退出之间不好量，这里记 T5 行和退出行的客户机时间戳）
printf '%s\n' "$txt" | grep -E 'T5\||^HOST: UML 退出|还映射着|Restarting system|Power down|reboot: ' | head -n 40
line="$(date '+%m-%d %H:%M') reboot-$i cohost=$COHOST ncpus=$NCPUS ${t}s | $res"
echo "$line" | tee -a "$OUT/reboot.log"
[ "$res" = ok ] && rm -f "$OUT/reboot-$i.qemu.out"
