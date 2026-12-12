# Settings 复现并抓崩溃：App「开发者选项 → Settings 复现并抓崩溃」把它放进共享目录，在虚拟机里 root 下跑（sh vmscene.sh）。
# 每条命令都限时（timeout）、限大小（head -c）；每段的大小和 App 里 LogDigest.Scene 的字数上限对齐（多出来的放不进摘要），合起来约 8 KB。
# 整个脚本有总时限：开始超过 150 秒就不再开新的一段（App 的看门狗是 300 秒）。
# 段的格式：==现场:名字==，整个以 ==现场开始:手动== / ==现场结束:手动== 括起来。
# 判定：Settings 崩、时钟不崩 = 只和 Settings 有关；两个都崩 = 新起的应用都会崩（再对比安全模式 / 同址模式）；
#       am start 成功、没崩溃 = 只是慢或 ANR。

T="timeout 25"
T0=$(date +%s)
# 开一段；已经过了 150 秒就写一句「时间不够」并返回非 0（调用的地方 if S 名字; then … fi 跳过这一段）
S() {
  echo "==现场:$1=="
  if [ $(( $(date +%s) - T0 )) -gt 150 ]; then echo "（时间不够，略）"; return 1; fi
  return 0
}
# 原样输出一个变量：echo 对反斜杠的处理各 shell 不一样，所以统一用 printf
P() { printf '%s\n' "$1"; }

echo "==现场开始:手动=="

if S vintf; then
  $T logcat -d -b main,system -v threadtime 2>&1 | grep -E 'Vendor interface is incompatible|Build fingerprint is not consistent|VintfObject|verifyWithoutAvb|UIDs on the system|No kernel entry|Kernel version mismatch|incompatible with kernel|HALs incompatible' | cut -c1-300 | head -n 10 | head -c 1400
fi

if S repro; then
  out=$($T am start -W -a android.settings.SETTINGS 2>&1)
  echo "am rc=$?"
  P "$out" | head -c 300
  sleep 8
  echo "settings pid=$(pidof com.android.settings) （空 = 没在跑）"
  $T dumpsys window 2>&1 | grep -E 'mCurrentFocus' | head -n 1 | cut -c1-200
fi

if S control; then
  out=$($T am start -W -n com.android.deskclock/.DeskClock 2>&1)
  echo "am rc=$?"
  P "$out" | head -c 120
  sleep 5
  echo "deskclock pid=$(pidof com.android.deskclock) （空 = 没在跑）"
fi

# 崩溃缓冲：最值钱的放最前面（App 那边这一段只留 3000 字，中间会被略掉）：计数、Process / Caused by 行、第一次崩溃、最后的几行
if S crash; then
  C=$($T logcat -d -b crash -v threadtime 2>&1 | grep -v 'avc:')
  K='FATAL EXCEPTION|Fatal signal|\*\*\* \*\*\*'
  N=$(P "$C" | grep -c -E "$K")
  echo "crash 缓冲 $(P "$C" | grep -c .) 行，Process: $(P "$C" | grep -c 'Process: ') 个，崩溃 $N 次"
  P "$C" | grep -E 'Process: |Caused by:|Fatal signal|Abort message|>>> ' | head -n 8 | cut -c1-200 | head -c 800
  k=$(P "$C" | grep -n -m1 -E "$K" | cut -d: -f1)
  if [ -n "$k" ]; then
    echo "--- 最早的一次 ---"
    if [ "$N" -gt 1 ]; then
      P "$C" | tail -n +"$k" | head -n 14 | cut -c1-200 | head -c 800
      echo "--- 最后 25 行 ---"
      P "$C" | tail -n 25 | cut -c1-200 | tail -c 1000
    else
      P "$C" | tail -n +"$k" | head -n 25 | cut -c1-200 | head -c 1500
    fi
  else
    P "$C" | tail -n 25 | cut -c1-200 | tail -c 1500
  fi
fi

if S events; then
  $T logcat -d -b events 2>&1 | grep -E 'am_crash|am_anr|am_proc_died|am_kill|am_proc_start.*settings' | tail -n 5 | cut -c1-150 | head -c 800
fi

if S main; then
  $T logcat -d -b main,system -v threadtime 2>&1 | grep -v 'avc:' | grep -E 'AndroidRuntime|FATAL|Fatal signal|com.android.settings|ANR in|lowmemorykiller|lmkd' | tail -n 5 | cut -c1-170 | head -c 900
fi

if S dropbox; then
  for t in system_app_crash system_app_native_crash; do
    echo "--- $t ---"
    timeout 20 dumpsys dropbox --print $t 2>&1 | tail -n 30 | cut -c1-200 | head -c 550
  done
  echo "--- /data/tombstones ---"
  ls -l /data/tombstones 2>&1 | tail -n 4 | head -c 300
fi

if S dmesg; then
  timeout 10 dmesg 2>&1 | grep -v 'avc:' | grep -iE 'Oops|BUG:|segfault|oom|cohost.*(died|lost|panic|fail)' | tail -n 6 | cut -c1-110 | head -c 700
fi

echo "==现场结束:手动=="
