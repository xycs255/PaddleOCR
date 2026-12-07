#!/bin/bash
# 同址模式压力测试：反复开机跑 cohost-hello 全套（fork、线程、ptrace、busybox 测试集同时跑几份），
# 虚拟 CPU 个数轮换，每次开机记一行结果；失败、卡住（超时）或有检查项 WRONG 的那次日志留下，通过的删掉。
# 用法：tools/cohost-stress.sh <UML 内核> <镜像目录> <结果目录> [次数，默认 1000] [CPU 个数轮换，默认 "1 2 3 4"]
# 环境变量：STRESS=<n>（同时跑几份测试集，默认 2）、TIMEOUT=<秒>（每次开机，默认 1200）、
#   ARGS="<内核参数>"（加在每次开机的命令行后面，比如 cohost_watchdog=30：某个 CPU 停住 30 秒就把各线程停在哪打出来，
#   这行算失败；0045）、STOP_ON_FAIL=1（第一次不过就停）、KEEP_LOGS=1（通过的日志也留着，比如事后要从里面查 kvm、C3.fd、T3 行）
# 结果目录里放一个 stop 文件就在当前这次跑完后停。汇总：grep -c ' ok$' <结果目录>/runs.log
set -u
KERNEL=$1 IMG=$2 OUT=$3 N=${4:-1000} CPUS=${5:-"1 2 3 4"}
HERE="$(cd "$(dirname "$0")" && pwd)"
mkdir -p "$OUT"
cp "$KERNEL" "$OUT/linux"		# 跑的过程中重新编内核不影响这一轮
L="$OUT/runs.log"
# 失败模式和 c3-run.sh 共用（c3-patterns.txt，T2）：IGNORE 类的行先去掉；FAIL 类的行（不算 HANG 类的，
# 比如 "BUG: soft lockup"）是失败；其余各类的行跑完了也算 WRONG
pat() { grep -E "^($1)	" "$HERE/c3-patterns.txt" | cut -f2 | paste -sd'|'; }
IGNP=$(pat IGNORE) FAILP=$(pat FAIL) HANGP=$(pat HANG) ALLP=$(pat 'HANG|FAIL|WARN')
# log_buf_len：cohost_test 在控制台注册之前跑完，这期间的输出全在 printk 缓冲区里（默认 16 KiB，
# 早的会被挤掉，0044 的「cohost: lost pid」行也在其中）：放大到 1 MiB，日志才完整
i=0
while [ $i -lt "$N" ] && [ ! -e "$OUT/stop" ]; do
  for c in $CPUS; do
    [ $i -lt "$N" ] && [ ! -e "$OUT/stop" ] || break
    i=$((i + 1))
    f="$OUT/boot-$i-n$c.log"
    t0=$(date +%s)
    STRESS="${STRESS:-2}" STOP_AT="Run /init as init process|Kernel panic" \
      "$HERE/qemu-test.sh" "$OUT/linux" "$IMG" "$f" "${TIMEOUT:-1200}" \
      kimage=shared cohost_layout=1 cohost_test=20 cohost_exec=2 ncpus=$c log_buf_len=1M ${ARGS:-} > "$OUT/qemu-test.out" 2>&1
    t=$(( $(date +%s) - t0 ))
    ex=$(grep -ao "co-hosted in host pid [0-9]*: exit [0-9]* ([a-zA-Z]*)" "$f" | sed 's/.*: //')
    bb=$(grep -ao "busybox sh: [0-9a-z ]* exited [-0-9,]* after [0-9]* ms" "$f" | sed 's/.*exited //')
    pt=$(grep -ao "cohost-hello: ptrace: .*(\(ok\|WRONG\))" "$f" | grep -o "(ok)\|(WRONG)")
    c2=$(grep -a "cohost_test:   C2:" "$f" | grep -o "(ok)\|(CHECK)")
    cb=$(grep -a "cohost_test:   C1.8b:" "$f" | grep -o "[0-9]* lost (ok)\|lost (CHECK)\|[0-9]* lost")
    fl=$(grep -aE "\| FAIL|ptrace: FAIL|\(WRONG\)|$ALLP" "$f" | grep -avE "$IGNP" | sed 's/.*| //' | head -5 | tr '\n' ';')
    if grep -aq "cohost: lost pid" "$f"; then
      r=FAIL			# 内核自己的失败杀掉了一个同址进程（0044 的 pr_err），跑没跑完都算失败
    elif grep -aE "$FAILP" "$f" | grep -avqE "$HANGP"; then
      r=FAIL			# 内核 panic、Oops、BUG，或借用进程带着活的任务死了（0053 的 reaper 先说一行再 panic）：不是卡住
    elif [ "$ex" = "exit 42 (ok)" ] && grep -aq "Run /init as init process" "$f" && [ -n "$fl" ]; then
      r=WRONG			# 跑完了，但有一项检查不对（比如 C1.10b 读到旧内容）：日志留着
    elif [ "$ex" = "exit 42 (ok)" ] && grep -aq "Run /init as init process" "$f"; then
      r=ok; [ -n "${KEEP_LOGS:-}" ] || rm -f "$f"
    elif [ -z "$ex" ]; then
      r="HANG/no-result"
    else
      r=FAIL
    fi
    [ "$r" != ok ] && [ -n "${STOP_ON_FAIL:-}" ] && touch "$OUT/stop"
    echo "$(date '+%m-%d %H:%M') run $i ncpus=$c ${t}s | ${ex:-none} | bb ${bb:-none} | ptrace ${pt:-none} | C2 ${c2:-none} | C1.8b ${cb:-none} | ${fl:+$fl | }$r" >> "$L"
  done
done
echo "done $(date '+%m-%d %H:%M'): $(grep -c ' ok$' "$L") ok of $(grep -c ' run ' "$L")" >> "$L"
