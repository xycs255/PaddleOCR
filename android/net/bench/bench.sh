#!/bin/bash
# bench.sh：在电脑上量「手机 ↔ 虚拟机」的网速，不开虚拟机：真的 vmnet + umvec.c 顶替虚拟机的网卡 + App「和真机对比」用的
# android/perf/vmgap.c 那几项（下载、上传、1 字节往返）。要 root、/dev/net/tun；先跑 ../build.sh host。
# 数字只能在同一台电脑上互相比：手机的信号、唤醒、协议栈贵得多。
#
# 用法：bash android/net/bench/bench.sh [哪几种…]     不写就全跑；几种轮流着来，不是一种连着跑完，取中位数
# 环境变量：ROUNDS=5  FULL=1（下载、上传各 3 秒，平时各 1 秒）  VMNET=程序  OLD=没改过的 vmnet（多一种「原版」）
#          SIG_NS、FRAME_NS、WAKE_US 等照样传给 umvec，见 umvec.c 开头
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
VMNET="${VMNET:-$HERE/../../.work/vmnet-host}"
[ -x "$VMNET" ] || { echo "没有 $VMNET：先跑 android/net/build.sh host" >&2; exit 1; }
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
gcc -O2 -Wall -o "$T/umvec" "$HERE/umvec.c" -lpthread
gcc -O2 -Wall -o "$T/vmgap" "$HERE/../../perf/vmgap.c" -lpthread
RT=; chrt -r 1 true 2>/dev/null && RT="chrt -r 1"   # 电脑上还有别的程序在跑时，数才稳

declare -A NET ENV   # vmnet 的参数、umvec 的环境变量
NET[旧]="-gso 0 -vnet 0 -bulk 0"; NET[大块]="-gso 0 -vnet 0"; NET[切段]="-vnet 0 -bulk 0"; NET[切段+大块]="-vnet 0"
NET[切段+大块+关信号]="-vnet 0"; ENV[切段+大块+关信号]="QUIET=1"
NET[vnet不切段]="-gso 0"; ENV[vnet不切段]="VNET=1"
NET[vnet小块]="-bulk 0"; ENV[vnet小块]="VNET=1"
NET[vnet]=""; ENV[vnet]="VNET=1"
NET[vnet+关信号]=""; ENV[vnet+关信号]="VNET=1 QUIET=1"
ALL=(旧 大块 切段 切段+大块 切段+大块+关信号 vnet不切段 vnet小块 vnet vnet+关信号)
[ -n "${OLD:-}" ] && ALL=(原版 "${ALL[@]}")
[ $# -gt 0 ] && ALL=("$@")

one() {  # 哪种：一行 往返P50 P99 下载 上传 常驻KB 空闲时5秒用的毫秒
  local n=$1 d prog=$VMNET v s port hz
  [ "$n" = 原版 ] && prog=$OLD
  d=$(mktemp -d -p "$T"); mkfifo "$d/a" "$d/b"
  sleep 1000 > "$d/a" & local a=$!
  sleep 1000 > "$d/b" & local b=$!
  # shellcheck disable=SC2086
  $RT "$prog" "$d/s" ${NET[$n]:-} < "$d/a" > "$d/log" 2>&1 & v=$!
  $RT "$T/vmgap" --serve < "$d/b" > "$d/port" & s=$!
  for _ in $(seq 100); do [ -S "$d/s" ] && [ -s "$d/port" ] && break; sleep .05; done
  port=$(sed -n 's/GAP-PORT //p' "$d/port")
  # shellcheck disable=SC2086
  env ${ENV[$n]:-} $RT timeout 60 "$T/umvec" "$d/s" "$T/vmgap" ${FULL---quick} --net 192.168.127.254 "$port" > "$d/out" 2>&1 || true
  # 网卡接着，什么都不传：看它转不转
  # shellcheck disable=SC2086
  env ${ENV[$n]:-} timeout 60 "$T/umvec" "$d/s" sleep 7 > /dev/null 2>&1 & local u=$!
  sleep 1.5; hz=$(getconf CLK_TCK)
  local c0 c1; c0=$(awk '{print $14+$15}' /proc/$v/stat); sleep 5; c1=$(awk '{print $14+$15}' /proc/$v/stat)
  wait $u || true
  awk -v r="$(awk '/VmRSS/{print $2}' /proc/$v/status)" -v c=$(((c1 - c0) * 1000 / hz)) \
    '/^GAP net/{x[$2]=$3} END{print x["net_rtt_p50"], x["net_rtt_p99"], x["net_down"], x["net_up"], r, c}' "$d/out"
  kill $a $b $v $s 2>/dev/null || true; wait $a $b $v $s 2>/dev/null || true
}
for r in $(seq "${ROUNDS:-5}"); do
  for n in "${ALL[@]}"; do one "$n" >> "$T/$n.r"; done
done
echo "种类 | 往返 P50 微秒 | P99 | 下载 MB/s | 上传 MB/s | vmnet 常驻 MB | 空闲 5 秒用的 CPU 毫秒     （${ROUNDS:-5} 轮的中位数，括号里是最小–最大）"
for n in "${ALL[@]}"; do
  python3 -I - "$n" "$T/$n.r" <<'PY'
import statistics, sys
rows = [[float(x) for x in l.split()] for l in open(sys.argv[2]) if len(l.split()) == 6]
if not rows:
    print(sys.argv[1], "| 没有数")
    sys.exit()
out = []
for i, c in enumerate(zip(*rows)):
    k = 1024 if i == 4 else 1
    m = [statistics.median(c) / k, min(c) / k, max(c) / k]
    out.append("%.0f (%.0f–%.0f)" % tuple(m))
print(sys.argv[1], "|", " | ".join(out))
PY
done
