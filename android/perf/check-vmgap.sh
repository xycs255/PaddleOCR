#!/bin/bash
# vmgap.c 的电脑上检查（约半分钟）：编得过、每一项都有数、网络两头对得上、帧账拿一份假的 /proc 对数字。
# 故意写坏的几份必须抓得到。电脑上的快慢说明不了手机，这里只看对不对。
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
T="$(mktemp -d)"
UP=
trap '[ -z "$UP" ] || kill "$UP" 2>/dev/null || true; rm -rf "$T"' EXIT
gcc -O2 -Wall -Wextra -Werror -o "$T/vmgap" "$HERE/vmgap.c" -lpthread

mkdir -p "$T/d"
"$T/vmgap" --quick --dir "$T/d" > "$T/parts"
"$T/vmgap" --serve < <(sleep 20) > "$T/srv" &
for _ in $(seq 50); do grep -q GAP-PORT "$T/srv" && break; sleep 0.1; done
"$T/vmgap" --quick --net 127.0.0.1 "$(awk '/GAP-PORT/{print $2}' "$T/srv")" > "$T/net"
python3 -I - "$T/parts" "$T/net" "$HERE/../../bench/android/app/src/main/java/com/xycs/vmbench/GapScore.java" <<'P'
import re, sys
out = {}
for f in sys.argv[1:3]:
    t = open(f).read()
    assert t.rstrip().endswith('GAP-DONE') and 'GAP-ERR' not in t, t
    for l in t.splitlines():
        if l.startswith('GAP '):
            k = l.split(); out[k[1]] = (float(k[2]), k[3])
want = {k: u for k, u in re.findall(r'"((?:cpu|mem|frame|launch|file|net)_[a-z0-9_]+)"[^;]*?"(Mops|MB/s|ms|us|ns|pct|x)"', open(sys.argv[3]).read())}
assert len(want) > 12, want
miss = [k for k in want if k not in out]
assert not miss, ('App 要判、程序没给', miss)
bad = [(k, out[k], want[k]) for k in want if out[k][1] != want[k]]
assert not bad, bad
print('零件：%d 项都有数，App 要判的 %d 项单位都对得上' % (len(out), len(want)))
P

# 假的 /proc：合成器主线程 20% 在跑、10% 等核，睡着时一半在等 binder、一半在等 futex；桌面的画图线程一直在睡；系统界面停在内核里
python3 -I - "$T/proc" <<'P' &
import os, sys, time
r = sys.argv[1]
def put(p, s):
    os.makedirs(os.path.dirname(p), exist_ok=True)
    f = os.open(p, os.O_WRONLY | os.O_CREAT); os.pwrite(f, s.encode().ljust(200, b'\0' if p.endswith('cmdline') else b'\n'), 0); os.close(f)
def th(pid, tid, name, st, run, wait, flt, sc):
    b = f'{r}/{pid}/task/{tid}/'
    put(b + 'comm', name)
    put(b + 'stat', f'{tid} ({name}) {st} 1 1 0 0 -1 0 {flt} 0 0 0 1 1')
    put(b + 'schedstat', f'{run} {wait} 9')
    put(b + 'syscall', sc)
BIND, FUT, POLL = '29 0x8 0xc0306201 0x7fff 0x0 0x0 0x0 0x1 0x2', '98 0xffff 0x80 0x2 0x0 0x0 0x0 0x1 0x2', '22 0x9 0x1 0x2 0x0 0x0 0x0 0x1 0x2'
t0 = time.monotonic(); i = 0
while True:
    d = int((time.monotonic() - t0) * 1e9)
    th(300, 300, 'surfaceflinger', 'S', d // 5, d // 10, d // 10**7, BIND if i % 2 else FUT)
    th(1500, 1500, 'com.miui.home', 'S', 0, 0, 0, POLL)
    th(1500, 1522, 'RenderThread', 'S', 0, 0, 0, POLL)
    th(1500, 1523, 'Binder:1500_1', 'S', 0, 0, 0, POLL)
    th(900, 900, 'ndroid.systemui', 'S', 0, 0, 0, '-1 0x1 0x2')
    if not i:
        put(f'{r}/300/cmdline', '/system/bin/surfaceflinger'); put(f'{r}/1500/cmdline', 'com.miui.home'); put(f'{r}/900/cmdline', 'com.android.systemui')
    i += 1; time.sleep(0.02)
P
UP=$!
sleep 1
cat > "$T/look.py" <<'P'
import sys
th, s = {}, {}
for l in open(sys.argv[1]):
    f = l.split()
    if f[:1] == ['LED-TH']: th[f[1]] = f[2] + '/' + f[3]
    elif f[:1] == ['LED']: s.setdefault(th[f[2]], []).append({a: int(b) for a, b in (x.split('=') for x in f[3:])})
assert sorted(th.values()) == ['com.android.systemui/main', 'com.miui.home/RenderThread', 'com.miui.home/main', 'surfaceflinger/main'], th
for k, v in s.items(): assert len(v) == 3, (k, len(v))
sf = {k: sum(x[k] for x in s['surfaceflinger/main']) / 30 for k in ('run', 'wait', 'binder', 'futex', 'idle', 'minflt')}
assert 17 < sf['run'] < 23 and 8 < sf['wait'] < 12, sf
assert sf['binder'] > 15 and sf['futex'] > 15 and 64 < sf['binder'] + sf['futex'] < 76 and sf['idle'] == 0, sf
assert all(x['idle'] > 980 for x in s['com.miui.home/RenderThread']) and all(x['kern'] > 980 for x in s['com.android.systemui/main']), s
assert 8 < sf['minflt'] < 12, sf
P
led() { "$1" --proc "$T/proc" --ledger 3 surfaceflinger com.android.systemui com.miui.home > "$T/led.$2"; }
led "$T/vmgap" ok
python3 -I "$T/look.py" "$T/led.ok"
grep -q LED-DONE "$T/led.ok"
echo "帧账：四个线程三秒，在跑、等核、停在哪都对"

n=0
mut() {
  n=$((n + 1))
  sed "$2" "$HERE/vmgap.c" > "$T/m$n.c"
  ! cmp -s "$T/m$n.c" "$HERE/vmgap.c" || { echo "没改到：$1"; exit 1; }
  gcc -O1 -w -o "$T/m$n" "$T/m$n.c" -lpthread
  led "$T/m$n" "$n" &
  names[n]="$1"
  pids[n]=$!
}
declare -a names pids
mut "等核当成在跑" 's/"%llu %llu", &r, &w)/"%llu %llu", \&w, \&r)/'
mut "binder 认不出" "s/== 'b' ? K_BINDER/== 'c' ? K_BINDER/"
mut "不扣掉在跑的时间" 's/rest = ms - run - wait/rest = ms/'
mut "别的线程也算进来" 's/ && strcmp(c, "RenderThread")//'
mut "停在内核里当成闲着" 's/if (nr < 0) return K_KERN/if (nr < 0) return K_IDLE/'
for i in $(seq $n); do
  wait "${pids[i]}"
  ! python3 -I "$T/look.py" "$T/led.$i" 2> /dev/null || { echo "写坏了没抓到：${names[i]}"; exit 1; }
done
echo "故意写坏的 $n 份都抓到了"
echo "vmgap 检查通过"
