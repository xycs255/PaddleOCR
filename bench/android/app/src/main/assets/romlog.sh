# 厂商系统开机时的日志（App 的 RomLog）。放在共享目录里（挂在 /mnt/vendor/vmlog，原因见 RomLog），在虚拟机的控制台上以 root 后台跑，输出也写进共享目录，不经过控制台。
#   sh romlog.sh log        不间断地收系统日志，直到有了 stop 文件
#   sh romlog.sh diag 名字  看一眼现在卡在哪，写进 diag-名字.txt
#   sh romlog.sh desk       到桌面以后：各组里有多少进程、减负的那几样有没有起作用、界面线程等核等了多久，写进 diag-desk.txt。只读几个文件，不问系统服务
# 每条命令都限时：系统服务没起来时 dumpsys、getprop 之外的都可能一直等。
D=/mnt/vendor/vmlog/romlog
[ -d $D ] || exit 1
# 有它的是一加、OPPO、realme 的布局；没有的是标准布局，清单里的东西放在别处，也少做几样（RomSlot.standard）
C=/mnt/vendor/my_company

if [ "$1" = log ]; then
  mkdir /dev/.romlog 2>/dev/null || exit 0  # 控制台退出过会再起来一次：每次开机只收一份
  rm -f $D/stop  # 上次开机收完了留下的；系统自己重启不换目录
  sh $0 starts &
  # logd 被厂商的脚本重启、或者还没起来时 logcat 会退出，过一秒接着收；-f 到已有的文件时它从上次的时间接着写
  while [ ! -e $D/stop ]; do
    logcat -b all -v threadtime -f $D/boot.txt -r 4096 -n 7 2>>$D/logcat-err.txt
    sleep 1
  done
  exit 0
fi

# 由 log 顺手带起来：开机后每 10 秒拉起几个进程、各由什么拉起、没了几个，写进 diag-starts.txt。在虚拟机里边收边数，
# 系统日志太长、分享时中间略去的那一段也算得到。开机广播要等解锁才发，所以一直数到不用再收。没有动静的 10 秒不写
if [ "$1" = starts ]; then
  O=$D/diag-starts.txt
  {
    echo "== 每 10 秒拉起几个进程（开机后的秒数）"
    q=$(getprop persist.sys.activity_manager_native_boot.bcast_max_running_process_queues)
    x=/mnt/vendor/my_company/etc/sysconfig/com.vm.boot.xml
    [ -d $C ] || for x in /product /system_ext /system; do x=$x/etc/sysconfig/com.vm.boot.xml; [ -f $x ] && break; done  # RomSlot.SYSCONFIG
    echo "同时收广播的进程上限 ${q:-没有设（平常是 4）}，开机时不叫醒的接收者 $(cat $x 2>/dev/null | grep -o '<component ' | wc -l) 个"
  } >>$O
  now=$(date +%s) up=$(cut -d. -f1 /proc/uptime) from=0
  while [ ! -e $D/stop ]; do
    logcat -b events,system -v threadtime -v epoch am_proc_start:I am_proc_died:I am_kill:I BroadcastQueue:I '*:S' 2>/dev/null |
    awk -v base=$((now - up)) -v from=$from -v stop=$D/stop '
      function one(n, what) { if (n) list = list (list == "" ? "" : "、") what " " n }
      # 一下拉起很多时，是谁要的：最多的三个（厂商系统的这一行里才有 callingPackage）
      function callers(  i, k, m, s) {
        for (i = 0; i < 3; i++) {
          m = ""
          for (k in who) if (m == "" || who[k] > who[m] || who[k] == who[m] && k < m) m = k
          if (m == "" || who[m] < 2) break
          s = s (s == "" ? "" : "、") m " " who[m]
          delete who[m]
        }
        return s == "" ? "" : "；谁要的：" s
      }
      function flush() {
        if (up + gone && cur * 10 >= from) {  # logcat 断过再接时从头给，写过的不再写，数还要接着数
          list = ""; one(boot, "开机广播"); one(cast, "别的广播"); one(serv, "服务"); one(prov, "内容提供者"); one(act, "界面"); one(etc, "别的")
          s = (cur * 10) "-" (cur * 10 + 10) " 秒：拉起 " (up + 0) (up ? "（" list "）" : "")
          list = ""; one(okill, "厂商清理"); one(crash, "崩溃"); one(sys, "系统收的"); one(self, "自己退的")
          s = s "，没了 " (gone + 0) (gone ? "（" list "）" : "") (brief ? "，其中 " brief " 个起来不到一分钟" : "")
          print s (up ? "：" names (up > 10 ? " 等" callers() : "") : "")
          fflush()
        }
        up = gone = boot = cast = serv = prov = act = etc = okill = crash = sys = self = brief = 0
        names = ""
        for (k in who) delete who[k]
      }
      function dead(pid) { gone++; allgone++; if ((pid in born) && t - born[pid] < 60) brief++; delete born[pid] }
      (getline x < stop) >= 0 { exit }
      { t = $1 - base; if (int(t / 10) != cur) { flush(); cur = int(t / 10) } }
      / am_proc_start *: \[/ {
        sub(/^[^[]*\[/, ""); split($0, f, ",")
        up++; all++; born[f[2]] = t; delete dying[f[2]]
        if (match($0, /callingPackage = [A-Za-z0-9_.]+/)) who[substr($0, RSTART + 17, RLENGTH - 17)]++
        if (up <= 10) names = names (up > 1 ? " " : "") f[4]
        if (f[5] == "broadcast") { if ($0 ~ /callingAction = [A-Za-z0-9_.]*BOOT_COMPLETED/) boot++; else cast++ }
        else if (f[5] == "service") serv++
        else if (f[5] == "content provider") prov++
        else if (f[5] ~ /activity/) act++
        else etc++
        next
      }
      / am_kill *: \[/ {
        sub(/^[^[]*\[/, ""); split($0, f, ",")
        if (f[2] in dying) next
        dying[f[2]] = 1; dead(f[2])
        if ($0 ~ /o-kill/) okill++; else if (f[5] ~ /^crash/) crash++; else sys++
        next
      }
      / am_proc_died *: \[/ {
        sub(/^[^[]*\[/, ""); split($0, f, ",")
        if (f[2] in dying) delete dying[f[2]]; else { dead(f[2]); self++ }
        next
      }
      /BOOT_COMPLETED_BROADCAST_COMPLETION_LATENCY_REPORTED/ && t >= from {
        a = $0; sub(/.* action:/, "", a); sub(/ .*/, "", a)
        l = $0; sub(/.* completeLatency:/, "", l)
        r = $0; sub(/.* receiversSize:/, "", r)
        printf "%d 秒：%s 发完，%d 个接收者用了 %.1f 秒；开机到这时一共拉起 %d，没了 %d\n", t, a, r, l / 1000, all, allgone
        fflush()
      }
      END { flush() }' >>$O
    from=$(sed -n 's/^[0-9]*-\([0-9]*\) 秒：.*/\1/p' $O | tail -1)
    from=${from:-0}
    sleep 1
  done
  exit 0
fi

T="timeout 15"
S() { echo "== $1"; }
# 后台到底占多少：各组的进程数、能用哪几个核、权重、一共用了多少 CPU（没有的写 -）
G() {
  S 进程分组
  for g in top-app foreground foreground_window background system-background l-background h-background restricted; do
    c=/dev/cpuset/$g
    [ -d $c ] || continue
    u=/dev/cpuctl/$g
    echo "$g 进程 $(wc -l <$c/cgroup.procs) 核 $(cat $c/cpus) shares $(cat $u/cpu.shares 2>/dev/null || echo -) 用了 $(cat $u/cpuacct.usage 2>/dev/null || echo -) 纳秒"
  done
  S 减负
  if [ ! -d $C ]; then
    echo "ro.radio.noril=$(getprop ro.radio.noril)"
    echo "watermark_scale_factor=$(cat /proc/sys/vm/watermark_scale_factor)"
    echo "不是一加的布局：没有停包名单，也不处理厂商写死的联网检测地址。开机时不叫醒的接收者有几个，看 diag-starts.txt"
    Z
    return
  fi
  for p in persist.sys.oplus.anim_level persist.sys.assert.panic ro.kernel.watermark_scale_factor ro.radio.noril persist.sys.ocenter.enable; do echo "$p=$(getprop $p)"; done
  echo "watermark_scale_factor=$(cat /proc/sys/vm/watermark_scale_factor)"
  # 我们的名单（RomSlot.APPS_OFF）停成了几个。厂商自己每次开机也停十几个，分开数；系统服务重启过会再打一遍，去掉重复的。
  # 厂商的也是 0：多半是日志被冲掉了，不能说没停成
  a=/mnt/vendor/my_company/etc/config/com.vm.apps.xml n=0 m=0 no=
  off=$(echo $($T logcat -d -b system -v threadtime | grep -F OplusAppConfigManager | sed -n 's/.*: package \([^ ]*\) locate .* ignored\..*/\1/p' | sort -u))
  # 写死检测地址的那份资源包（RomSlot.PORTAL_OVERLAY），不算进下面的数
  p=com.google.android.networkstack.overlay
  case " $off " in *" $p "*) echo "厂商写死的联网检测地址：停掉了" ;; *) echo "厂商写死的联网检测地址：没看到停掉" ;; esac
  off=$(echo $(echo $off | tr ' ' '\n' | grep -vxF $p))
  [ -f $a ] || echo "没有 $a：减负关着，或者没放进去"
  for p in $(grep -o 'pkg="[^"]*"' $a 2>/dev/null | cut -d'"' -f2); do
    m=$((m + 1))
    case " $off " in *" $p "*) n=$((n + 1)) ;; *) no="$no $p" ;; esac
  done
  echo "停掉的包：我们的 $n/$m，厂商自己的 $(($(echo $off | wc -w) - n))${no:+；没看到$no}"
  Z
}
# 有交换区（vm.zram）时才写：用了多少、回收的线程在哪几个核、厂商按「交换区用了百分之几」关后台应用的线是多少（平常没有交换区，它一直是 0）
Z() {
  [ "$(wc -l </proc/swaps)" -gt 1 ] || return
  S 压缩内存
  cat /proc/swaps
  for d in /proc/[0-9] /proc/[0-9][0-9] /proc/[0-9][0-9][0-9]; do
    [ "$(cat $d/comm 2>/dev/null)" = kswapd0 ] && echo "kswapd0 $(grep Cpus_allowed_list $d/status)"
  done
  for d in /my_product /my_stock /my_region /my_company /data/oplus/os; do
    grep -rhoiE '[a-z]*(used_?swap_?percent|zram_?load)[a-z_]*[^a-z]{1,8}[0-9]+' $d/etc/extension/*osense* $d/*osense* 2>/dev/null
  done | sort | uniq -c | head -20
  echo "厂商关掉的 $($T logcat -d -b events | grep -c -E ' am_kill *: .*o-kill') 个"
}
# 内存都是什么、回收了多少（页）、从哪块盘读了多少：文件缓存就是从这些盘读来的。ubda、ubdb……的顺序见启动参数里的 vm.disks
M() {
  S 内存
  grep -E '^(MemTotal|MemFree|MemAvailable|Buffers|Cached|Active.file.|Inactive.file.|Unevictable|Mlocked|Dirty|AnonPages|Mapped|Shmem|Slab|SReclaimable|KernelStack|PageTables):' /proc/meminfo
  grep -E '^(pgscan_kswapd|pgscan_direct|pgsteal_kswapd|pgsteal_direct|workingset_refault_file|workingset_activate_file|pgmajfault) ' /proc/vmstat
  cat /proc/um_give_back 2>/dev/null
  for d in /sys/block/ubd*; do
    [ -r $d/stat ] || continue
    read -r a b c rest <$d/stat
    echo "${d##*/} 读了 $((c / 2048)) MB，一次预读 $(cat $d/queue/read_ahead_kb) KB"
  done
  # 匿名内存（文件缓存以外的，收不回来）是谁的：只写进程名和 MB
  S "匿名内存最多的 15 个进程（MB）"
  set -- $(grep -H '^RssAnon:' /proc/[0-9]*/status 2>/dev/null | sed -n 's/.*\/\([0-9]*\)\/status:RssAnon:[^0-9]*\([0-9]*\) kB.*/\2 \1/p' | sort -rn | head -n 15)
  f= m=
  while [ $# -gt 1 ]; do f="$f /proc/$2/cmdline" m="$m $1:$2"; shift 2; done
  [ -n "$f" ] || return 0
  grep -a -z -H -m 1 . $f 2>/dev/null | tr '\0' '\n' | while IFS= read -r l; do
    p=${l%%/cmdline:*} p=${p##*/} n=${l#*/cmdline:}
    n=${n%% *}  # 有的把参数也写在名字里
    for x in $m; do [ "${x#*:}" != "$p" ] || echo "${n##*/} $((${x%:*} / 1024))"; done
  done
}
# 网页内核和隔离进程：推断是这个属性让它们一起来就崩，开完机后要改掉（android/vinit/romsoc.c）
V() {
  S 网页内核
  echo "ro.soc.model=$(getprop ro.soc.model)（开完机后应该是 vsoc_arm6x），webview_zygote 进程 $(pidof webview_zygote || echo 没有)"
}
# 要看的几个线程，一行一个：进程 线程 名字 在跑（毫秒） 能跑却在等核（毫秒）。桌面、SystemUI、画面合成的主线程和画图的。
# schedstat 是纳秒，这里的 sh 只会 32 位的加减，先去掉后六位
Q() {
  for n in com.android.launcher com.android.systemui surfaceflinger; do
    p=$(pidof $n | cut -d' ' -f1)
    [ -n "$p" ] || continue
    for t in /proc/$p/task/*; do
      i=${t##*/}
      read -r c <$t/comm || continue  # 不起 cat：线程有几百个，起进程的工夫会拖慢正在画的
      [ $i = $p ] && c=主线程
      case $c in 主线程|RenderThread|RenderEngine) ;; *) continue ;; esac
      read -r a w x <$t/schedstat || continue
      case $a in ???????*) a=${a%??????} ;; *) a=0 ;; esac
      case $w in ???????*) w=${w%??????} ;; *) w=0 ;; esac
      echo "$n $i $c $a $w"
    done
  done 2>/dev/null
}
# 界面卡是排不上核，还是在等锁、等对方：隔 10 秒读两次。没人碰屏幕时这些线程本来就闲，要看「等核」和「在跑」的比
K() {
  S "界面线程排队（隔 ${1:-10} 秒读两次）"
  Q >$D/.sched
  u=$(cut -d' ' -f1 /proc/uptime | tr -d .)
  sleep ${1:-10}
  Q >$D/.sched2
  u=$((($(cut -d' ' -f1 /proc/uptime | tr -d .) - u) * 10))
  while read -r n i c a w; do
    while read -r n0 i0 c0 a0 w0; do
      [ "$n0 $i0" = "$n $i" ] && echo "排队 $n $c：$u 毫秒里在跑 $((a - a0))，能跑却在等核 $((w - w0))"
    done <$D/.sched
  done <$D/.sched2
  rm -f $D/.sched $D/.sched2
}
if [ "$1" = desk ]; then
  { S "桌面 $(cut -d' ' -f1 /proc/uptime) 秒"; G; M; V; K $2; S 完; } >$D/diag-desk.txt 2>&1
  exit 0
fi

O=$D/diag-$2.txt
# 卡在哪一句：系统服务和画面合成的每个线程各在做什么。一份几百 KB，另放一个文件。
# 要最先做：下面的 dumpsys、settings 在系统服务卡死时个个要等到超时，等完看门狗已经把它重启了
P=$(pidof system_server | cut -d' ' -f1)
{
  S "系统服务的线程（$(cut -d' ' -f1 /proc/uptime) 秒）"
  if [ -n "$P" ]; then
    ls -t /data/anr 2>/dev/null >/dev/.romlog-anr-$2
    kill -3 $P
    i=0
    N=
    while [ $i -lt 40 ] && kill -0 $P 2>/dev/null; do  # 全部线程都停下来以后才写成 /data/anr 里的一个新文件，卡住时要好几秒
      sleep 1; i=$((i + 1))
      N=$(ls -t /data/anr 2>/dev/null | head -1)
      [ -n "$N" ] && ! grep -qxF "$N" /dev/.romlog-anr-$2 && break
      N=
    done
    if [ -n "$N" ]; then
      sleep 2
      grep -vE '^  \| |^$' "/data/anr/$N" | head -c 180000
    else
      kill -0 $P 2>/dev/null && echo "等了 $i 秒，没有写出来" || echo "等到第 $i 秒，它自己没了"
      ls -lt /data/anr 2>&1 | head -8
    fi
  else
    echo 没有 system_server
  fi
  S 画面合成的线程
  P=$(pidof surfaceflinger | cut -d' ' -f1)
  [ -n "$P" ] && timeout 20 debuggerd -b $P 2>&1 | head -c 60000
  S 完
} >$D/diag-$2-threads.txt 2>&1

{
  S "$2 $(cut -d' ' -f1 /proc/uptime) 秒"
  S 属性
  for p in sys.boot_completed ro.soc.model ro.product.model ro.product.first_api_level ro.vndk.version ro.sf.lcd_density ro.boot.lcd_density \
    ro.zygote ro.mediaserver.64b.enable apexd.status apex.all.ready odsign.key.done odsign.verification.done odsign.verification.success \
    keystore.module_hash.sent keystore.boot_level bpf.progs_loaded vold.decrypt ro.crypto.state sys.init.updatable_crashing \
    sys.init.updatable_crashing_process_name init.svc.surfaceflinger init.svc.zygote init.svc.bootanim service.bootanim.exit \
    sys.system_server.start_count sys.rescue_level sys.bootprotector.bootabnormal dalvik.vm.heapsize media.settings.xml \
    persist.sys.disable_rescue ro.setupwizard.mode ro.oplus.display.enable_skiavk oplus.opex.merge oplus.opex.finish; do
    echo "$p=$(getprop $p)"
  done
  S 停着或在反复重启的服务
  getprop | grep -F '[init.svc.' | grep -vE '\[(running|stopped)\]$' | head -40
  getprop | grep -F '[init.svc_debug_pid.' | wc -l
  S 挂载
  grep -E ' /(my_|mnt/vendor|system_ext|product|vendor|apex/com.android.vndk)' /proc/mounts | cut -c1-160 | head -60
  S 空间和内存
  df /data /mnt 2>/dev/null
  M
  G
  V
  S 在等什么
  $T logcat -d -b main,system -v threadtime | grep -F -e 'Waiting for service' -e 'Waited one second for' -e "since it wasn't declared" -e 'waitForService' | tail -20 | cut -c1-240
  S 应用和系统服务死过谁
  $T logcat -d -b events -v threadtime | grep -E ' (am_crash|am_anr|am_proc_died|am_wtf|watchdog|boot_progress_[a-z_]+|wm_boot_animation_done) *:' | tail -60 | cut -c1-260
  S 现在的窗口
  $T dumpsys window 2>&1 | grep -E 'mCurrentFocus|mFocusedApp|mSystemBooted|mDisplayEnabled|find service' | head -8 | cut -c1-200
  for k in 'global device_provisioned' 'secure user_setup_complete'; do echo "$k=$($T settings get $k 2>&1 | head -1)"; done
  # 标准布局关掉了相机和网页内核的（RomSlot.standardProps），这里不该再有
  S 系统服务锁在内存里的文件
  $T dumpsys pinner 2>&1 | head -n 40 | cut -c1-200
  S 库和类找不到
  $T logcat -d -b main,system,crash -v threadtime | grep -F -e 'CANNOT LINK' -e 'dlopen failed' -e UnsatisfiedLinkError -e NoClassDefFoundError | tail -20 | cut -c1-300
  S 崩溃
  $T logcat -d -b crash -v threadtime | tail -150 | cut -c1-300
  S 系统服务启动到哪
  $T logcat -d -b system -v threadtime | grep -F -e SystemServerTiming -e 'SystemServer' | tail -15 | cut -c1-200
  S 内核
  grep -E '^(kvm_head|user_drops|sigio)' /proc/cohost 2>/dev/null | cut -c1-300
  ls /sys/devices/system/cpu/cpufreq /cache/recovery 2>&1 | head -12
  S 用 CPU 多的
  $T top -b -n 1 -m 15 2>/dev/null | head -25 | cut -c1-160
  S 完
} >$O 2>&1
