#!/bin/bash
# check-vmperf.sh - M0 基准程序（vmperf.c）的云端自检：
#   1) host gcc 编译（-Wall -Wextra -pthread -lm），在云端本机跑一遍，只看输出格式（云端数字没有意义，不记录、不比较）；
#   2) 有 NDK 就再用 aarch64 静态编一遍（和 build-app.sh 同一组参数，产物只放在输出目录里，不进仓库）。
# 不开 QEMU / UML、不跑 build-app.sh。默认只编译不运行（云端不测任何东西）；要在本机验输出格式，显式 VMPERF_RUN=1。
#
# 用法：bash android/perf/check-vmperf.sh [输出目录]    （默认 mktemp -d）
# 环境变量：NDK=<ndk 根目录>（默认 /opt/android-sdk/ndk/30.0.16248370）；VMPERF_RUN=1 才在本机运行一遍验格式（约一分半，磁盘那几项要 800 MB 空地方，默认不运行）
# 任一步失败 -> 非零退出。
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
NDK="${NDK:-${ANDROID_HOME:-/opt/android-sdk}/ndk/30.0.16248370}"
T="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
OUT="${1:-$(mktemp -d)}"
mkdir -p "$OUT/run"
FAILED=0
fail() { echo "FAIL: $*" >&2; FAILED=1; }
ok() { echo "ok: $*"; }
echo "输出目录：$OUT"

# ---------- 1) host gcc 编译 ----------
# host 是 glibc，read/write 的 warn_unused_result 在 bionic 里没有；只放宽这一类，其它警告照常
if gcc -O2 -Wall -Wextra -Wno-unused-result -pthread -o "$OUT/vmperf-host" "$HERE/vmperf.c" -lm 2> "$OUT/gcc.log"; then
  ok "host gcc 编 vmperf（-Wall -Wextra）"
  if [ -s "$OUT/gcc.log" ]; then fail "gcc 有警告"; cat "$OUT/gcc.log" >&2; fi
else
  fail "host gcc 编 vmperf 失败"; cat "$OUT/gcc.log" >&2
fi

# ---------- 2) NDK 静态编（和 build-app.sh 同一组参数）----------
if [ -x "$T/aarch64-linux-android30-clang" ]; then
  if "$T/aarch64-linux-android30-clang" -static -O2 -Wall -Wextra -Werror -s -o "$OUT/libvmperf.so" "$HERE/vmperf.c" -lm 2> "$OUT/ndk.log"; then
    ok "NDK 静态编 libvmperf.so（-Wall -Wextra -Werror，带 -lm）"
    "$T/llvm-readelf" -h "$OUT/libvmperf.so" | grep "AArch64" > /dev/null && ok "产物是 AArch64" || fail "产物不是 AArch64"
  else
    fail "NDK 静态编 vmperf 失败"; cat "$OUT/ndk.log" >&2
  fi
else
  echo "SKIPPED: 没有 NDK（$T），跳过 aarch64 编译"
fi

# ---------- 3) 在本机跑一遍，看输出格式 ----------
if [ "${VMPERF_RUN:-0}" != 1 ]; then
  echo "SKIPPED: 默认不运行（VMPERF_RUN=1 才在本机跑一遍验输出格式）"
elif [ -x "$OUT/vmperf-host" ]; then
  if ! (cd "$OUT/run" && timeout 120 "$OUT/vmperf-host" "$OUT/run" > "$OUT/vmperf.out" 2> "$OUT/vmperf.err"); then
    fail "vmperf 在本机没跑完（退出码非零或超时）"; tail -5 "$OUT/vmperf.out" >&2
  else
    ok "vmperf 在本机跑完（只验格式）"
    # 每一行都得是 PERF / PERF-ENV / PERF-CH / PERF-ERR / STAT / PERF-DONE
    if grep -Evq '^(PERF |PERF-ENV |PERF-CH |PERF-ERR |STAT |PERF-DONE$)' "$OUT/vmperf.out"; then
      fail "有认不出的输出行："; grep -Ev '^(PERF |PERF-ENV |PERF-CH |PERF-ERR |STAT |PERF-DONE$)' "$OUT/vmperf.out" | head -5 >&2
    else
      ok "每一行都是已知前缀"
    fi
    [ "$(tail -n 1 "$OUT/vmperf.out")" = "PERF-DONE" ] && ok "末行是 PERF-DONE" || fail "末行不是 PERF-DONE"
    # PERF 行：PERF <名字> <数值> <单位>，单位 ns / MB/s / count / ratio
    if grep -E '^PERF ' "$OUT/vmperf.out" | grep -Evq '^PERF [a-z][a-z0-9_]* [0-9]+(\.[0-9]+)? (ns|MB/s|count|ratio)$'; then
      fail "PERF 行格式不对："; grep -E '^PERF ' "$OUT/vmperf.out" | grep -Ev '^PERF [a-z][a-z0-9_]* [0-9]+(\.[0-9]+)? (ns|MB/s|count|ratio)$' | head -5 >&2
    else
      ok "PERF 行：名字 数值 单位"
    fi
    # 必须有的键（futex 在极端环境里允许缺：那时要有 PERF-ERR futex）
    for k in cpu_loop memcpy syscall clock_gettime page_fault mmap_munmap pipe_pingpong fork_exit_wait fork_exec_wait thread_create_join \
             getpid page_fault_sparse sleep_jitter_p50 sleep_jitter_p99 sleep_jitter_max frame_miss frame_sigma file_write_fsync file_read_cached; do
      grep -Eq "^PERF $k " "$OUT/vmperf.out" && ok "有 $k" || fail "缺 $k"
    done
    if grep -Eq '^PERF futex_pingpong ' "$OUT/vmperf.out"; then ok "有 futex_pingpong"
    elif grep -Eq '^PERF-ERR futex' "$OUT/vmperf.out"; then echo "SKIPPED: futex 往返在本机失败（有 PERF-ERR futex，fail-soft）"
    else fail "futex_pingpong 既没有数也没有 PERF-ERR"; fi
    # 百分位单调：p50 <= p95 <= p99 <= max（有就查；样本少于 100 个时 p95 / p99 不输出，只查有的）
    for base in syscall getpid mmap_munmap pipe_pingpong fork_exit_wait fork_exec_wait thread_create_join futex_pingpong sleep_jitter; do
      if grep -Eq "^PERF ${base}_p50 " "$OUT/vmperf.out"; then
        awk -v b="$base" '$1=="PERF"{v[$2]=$3} END{
          a=v[b "_p50"]+0; m=v[b "_max"]+0; c=(b "_p95") in v ? v[b "_p95"]+0 : a; d=(b "_p99") in v ? v[b "_p99"]+0 : c;
          if (!(a<=c && c<=d && d<=m)) { printf("%s 百分位不单调：p50=%s p95=%s p99=%s max=%s\n", b, a, c, d, m) > "/dev/stderr"; exit 1 } }' "$OUT/vmperf.out" \
          && ok "$base 百分位单调" || fail "$base 百分位不单调"
      fi
    done
    # frame_sigma 是无量纲小数，不能被 %.1f 吃成 0.0
    awk '$1=="PERF" && $2=="frame_sigma" {s=$3+0; if (s>0) f=1} END{exit f?0:1}' "$OUT/vmperf.out" && ok "frame_sigma > 0（小数位够）" || fail "frame_sigma 是 0（小数位不够或没测到）"
    # v146 的三种单独用法：格式、开关关着时不动、开着时测完改回原来的值（没有内核开关，用一个普通文件代替）
    q="$("$OUT/vmperf-host" --quiet 1)"
    printf '%s\n' "$q" | tr '\n' '|' | grep -Eq '^PERF-QUIET begin\|PERF-QUIET end\|PERF-IDLE ms 1[0-9]{3} guest_ms [0-9]+( timer [0-9]+ kept [0-9]+ ipi [0-9]+ io [0-9]+ none [0-9]+)?\|$' \
      && ok "--quiet 的格式" || fail "--quiet：$q"
    echo 0 > "$OUT/poll"
    q="$("$OUT/vmperf-host" --quiet 1 "$OUT/poll" | grep -c 'PERF-QUIET [a-z]*$')"
    [ "$q" = 2 ] && ok "--quiet：开关关着就只等一段" || fail "--quiet 在开关关着时：$q"
    echo 150 > "$OUT/poll"
    q="$("$OUT/vmperf-host" --quiet 1 "$OUT/poll")"
    printf '%s\n' "$q" | tr '\n' '|' | grep -Eq '^(PERF-QUIET (begin|end) off\|){2}(PERF-QUIET (begin|end) on\|){4}(PERF-QUIET (begin|end) off\|){2}PERF-IDLE ms 10[0-9]{2} guest_ms ' \
      && [ "$(cat "$OUT/poll")" = 150 ] && ok "--quiet：关、开、开、关，PERF-IDLE 只算开着的，测完改回 150" || fail "--quiet 对照：$q"
    "$OUT/vmperf-host" --quiet 4 "$OUT/poll" > /dev/null & p=$!
    sleep 0.6; [ "$(cat "$OUT/poll")" = 0 ] && kill $p; wait $p || true
    [ "$(cat "$OUT/poll")" = 150 ] && ok "--quiet：中途叫停也改回 150" || fail "--quiet 中途叫停没改回去"
    echo 0 > "$OUT/um_soft_ipi"
    [ -z "$("$OUT/vmperf-host" --ab "$OUT/um_soft_ipi")" ] && ok "--ab：开关关着就不测" || fail "--ab 在开关关着时动了"
    echo 2 > "$OUT/um_soft_ipi"
    q="$("$OUT/vmperf-host" --ab "$OUT/um_soft_ipi")"
    [ "$(printf '%s\n' "$q" | grep -Ec '^PERF-AB um_soft_ipi [a-z_]+ [0-9.]+ [0-9.]+$')" = 7 ] && [ "$(cat "$OUT/um_soft_ipi")" = 2 ] \
      && ok "--ab：七项，测完改回 2" || fail "--ab：$q"
    [ "$("$OUT/vmperf-host" --ab "$OUT/um_soft_ipi" syscall mmap_munmap | cut -d' ' -f3 | tr '\n' ' ')" = "syscall mmap_munmap " ] \
      && ok "--ab：只测点名的" || fail "--ab 只测点名的"
    "$OUT/vmperf-host" --ab "$OUT/um_soft_ipi" > /dev/null & p=$!
    sleep 0.3; [ "$(cat "$OUT/um_soft_ipi")" = 0 ] && kill $p; wait $p || true
    [ "$(cat "$OUT/um_soft_ipi")" = 2 ] && ok "--ab：中途叫停也改回 2" || fail "--ab 中途叫停没改回去"
    [ -z "$("$OUT/vmperf-host" --counters)" ] && ok "--counters：没有 /proc/cohost 就不打" || fail "--counters"
    # v152 的磁盘加密测速：三个普通文件当盘，格式、核对、清页缓存的问答、不是空盘就不动手
    mkdir -p "$OUT/disk"
    disks=("$OUT/disk/0.img" "$OUT/disk/1.img" "$OUT/disk/2.img")
    fresh() { rm -f "${disks[@]}"; truncate -s 256M "${disks[@]}"; }
    # 代替 App：听到 DISK-DROP 就清页缓存再回话，听到 DISK-CACHE 就看看还在不在
    disk_run() { # disk_run <程序> [VMPERF_QUICK 的值]
      fresh; rm -f "$OUT/disk/in"; mkfifo "$OUT/disk/in"
      VMPERF_QUICK="${2:-1}" timeout 300 "$1" --disk "${disks[@]}" < "$OUT/disk/in" > "$OUT/disk/pipe.out" &
      local pid=$! n=0 c=0 want
      exec 7> "$OUT/disk/in"
      while kill -0 "$pid" 2>/dev/null; do
        want="$(grep -c '^DISK-DROP ' "$OUT/disk/pipe.out" || true)"
        if [ "$want" -gt "$n" ]; then
          "$OUT/vmperf-host" --drop "${disks[@]}" > "$OUT/disk/drop.out" || true
          echo "disk-drop $n ok" >&7; n=$((n + 1))
        fi
        want="$(grep -c '^DISK-CACHE ' "$OUT/disk/pipe.out" || true)"
        if [ "$want" -gt "$c" ]; then
          "$OUT/vmperf-host" --cached "${disks[@]}" > "$OUT/disk/cached.out" || true
          echo "disk-cache $c $(sort -k2n "$OUT/disk/cached.out" | head -1 | cut -d' ' -f2)" >&7; c=$((c + 1))
        fi
        sleep 0.05
      done
      exec 7>&-
      wait "$pid"
    }
    if disk_run "$OUT/vmperf-host"; then ok "--disk 跑完"; else fail "--disk 没跑完"; tail -5 "$OUT/disk/pipe.out" >&2; fi
    D="$OUT/disk/pipe.out"
    [ "$(grep -Ec '^DISK-R warm [a-z0-9_]+ [0-2] [0-9]+ [0-9]+ [0-9]+$' "$D")" = 24 ] && [ "$(grep -Ec '^DISK-R cold [a-z0-9_]+ [0-2] [0-9]+ [0-9]+ [0-9]+$' "$D")" = 12 ] \
      && ok "--disk：热的 8 项、冷的 4 项各 3 轮" || fail "--disk 的 DISK-R 行数不对"
    [ "$(grep -Ec '^DISK-DATA (plain|merged|enc) (ok ops [0-9]+ mb [0-9]+ holes [0-9]+ kept 0 unsupported 0 ms [0-9]+|kept)$' "$D")" = 6 ] && ok "--disk：三个盘的数据核对都对" || fail "--disk 的 DISK-DATA"
    grep -q '^DISK-MARK 264241152 4194304 3$' "$D" && [ "$(tail -n 1 "$D" | cut -d' ' -f1,2)" = "DISK-DONE ok" ] && ! grep -q DISK-ERR "$D" && ok "--disk：图样和结尾" || fail "--disk 的结尾"
    # 每轮前面问一次，最后再问一次。这里的盘是普通文件，O_DIRECT 不经过页缓存，所以答的都是 0；手机上内核那边是经过的
    [ "$(grep -Ec '^DISK-CACHED [0-3] 0$' "$D")" = 4 ] && ok "--disk：问了 4 次数据在不在页缓存里" || { fail "--disk 的 DISK-CACHED"; grep DISK-CACHE "$D" >&2 || true; }
    # 图样的算法 App 那边也有一份（DiskCheck.pattern），DiskCheckTest 里是同一个数
    for f in "${disks[@]}"; do tail -c 4194304 "$f" | sha256sum; done | sort -u | cut -d' ' -f1 | grep -qx b1be9961715907bff6fb989d0e17158ba41125a643f580fa1910fabcb6bdf986 \
      && ok "--disk：最后那段图样" || fail "--disk：图样变了，DiskCheck.pattern 要一起改"
    grep -Eq '^DROP left [0-9]+$' "$OUT/disk/drop.out" && ok "--drop 说出还剩多少" || fail "--drop"
    "$OUT/vmperf-host" --drop "${disks[@]}" > /dev/null || true
    # 都在、清掉以后、读不了的文件，--cached 都要说得出来
    cat "${disks[1]}" > /dev/null
    [ "$("$OUT/vmperf-host" --cached "${disks[1]}")" = "CACHED 100" ] && [ "$("$OUT/vmperf-host" --cached "${disks[0]}" "$OUT/disk/none" | tr '\n' ' ')" = "CACHED 0 CACHED -1 " ] && ok "--cached" || fail "--cached"
    before="$(cksum "${disks[@]}")"
    out="$(VMPERF_QUICK=1 "$OUT/vmperf-host" --disk "${disks[@]}" < /dev/null || true)"
    [ "$before" = "$(cksum "${disks[@]}")" ] && [[ "$out" == "DISK-ERR notempty"* ]] && ok "--disk：不是空盘就一个字节也不写" || fail "--disk 动了不是空的盘"
    truncate -s 300M "$OUT/disk/2.img"; out="$(VMPERF_QUICK=1 "$OUT/vmperf-host" --disk "$OUT/disk/2.img" "$OUT/disk/1.img" "$OUT/disk/0.img" < /dev/null || true)"
    [[ "$out" == "DISK-ERR size"* ]] && ok "--disk：大小不对就不写" || fail "--disk 没看大小"
    # 时间不够测第二种情况：要说出来，不能悄悄少一半
    if disk_run "$OUT/vmperf-host" nocold && grep -q '^DISK-ERR cold：手机太慢，时间不够$' "$D" && ! grep -q '^DISK-R cold' "$D" && grep -q '^DISK-DONE ok ' "$D"; then ok "--disk：没时间测从存储里读时说得出来"
    else fail "--disk 少测一半没说"; fi
    # 故意弄坏三十几分之一的写：写歪一个扇区、少写一个扇区、坏一位，都得查出来
    for f in 1 2 3; do
      gcc -O2 -DDISK_FAULT=$f -Wno-unused-result -pthread -o "$OUT/vmperf-bad" "$HERE/vmperf.c" -lm
      if disk_run "$OUT/vmperf-bad"; then fail "写坏了（$f）没查出来"
      else grep -q '^DISK-DATA plain bad ' "$D" && ok "写坏了（$f）查得出来" || fail "写坏了（$f），但不是核对查出来的"; fi
    done
    rm -rf "$OUT/disk"
    # frame_miss 是个数（整数值）
    awk '$1=="PERF" && $2=="frame_miss" {if ($3+0 != int($3+0)) bad=1} END{exit bad?1:0}' "$OUT/vmperf.out" && ok "frame_miss 是整数个数" || fail "frame_miss 不是整数"
  fi
fi

# ---------- 4) 虚拟机里那一半的脚本 m0perf.sh：假的 vmperf 和 am，看顺序和输出 ----------
SCRIPT="$HERE/../../bench/android/app/src/main/assets/m0perf.sh"
rm -rf "$OUT/m0"; mkdir -p "$OUT/m0/bin" "$OUT/m0/share" "$OUT/m0/tmp"
printf '#!/bin/sh\necho "vmperf $*"\n' > "$OUT/m0/share/vmperf"
cat > "$OUT/m0/bin/am" <<'EOF'
#!/bin/sh
[ "$1" = start ] || exit 0
printf 'Starting: Intent { act=android.settings.SETTINGS }\nStatus: ok\nLaunchState: COLD\nActivity: com.android.settings/.Settings\nTotalTime: 812\nWaitTime: 815\nComplete\n'
EOF
printf '#!/bin/sh\nexit 0\n' > "$OUT/m0/bin/sleep"
chmod 755 "$OUT/m0/bin/am" "$OUT/m0/bin/sleep"
sed -e "s#/data/local/tmp#$OUT/m0/tmp#g" -e "s#/mnt/vmshare#$OUT/m0/share#g" "$SCRIPT" > "$OUT/m0/run.sh"
got="$(PATH="$OUT/m0/bin:$PATH" sh "$OUT/m0/run.sh" 2>&1 | sed "s#$OUT/m0/##g")"
want="vmperf --quiet 10 /sys/module/kernel/parameters/um_idle_poll_us
vmperf tmp
vmperf --ab /sys/module/kernel/parameters/um_soft_ipi
vmperf --ab /sys/module/kernel/parameters/cohost_tmpl fork_exit_wait
vmperf --ab /sys/module/kernel/parameters/um_anon_contig page_fault fork_exit_wait
vmperf --ab /sys/module/kernel/parameters/um_idle_poll_us pipe_pingpong futex_pingpong
vmperf --counters
PERF-APP LaunchState: COLD TotalTime: 812
PERF-APP LaunchState: COLD TotalTime: 812
PERF-APP LaunchState: COLD TotalTime: 812"
[ "$got" = "$want" ] && [ ! -e "$OUT/m0/tmp/vmperf" ] && ok "m0perf.sh 的顺序和输出，测完删掉程序" || fail "m0perf.sh：$got"

echo
if [ "$FAILED" -ne 0 ]; then echo "check-vmperf: 有失败" >&2; exit 1; fi
echo "check-vmperf: 全部通过"
