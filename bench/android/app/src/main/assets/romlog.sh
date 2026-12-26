# 厂商系统开机时的日志（App 的 RomLog）。放在共享目录里（挂在 /mnt/vendor/vmlog，原因见 RomLog），在虚拟机的控制台上以 root 后台跑，输出也写进共享目录，不经过控制台。
#   sh romlog.sh log        不间断地收系统日志，直到有了 stop 文件
#   sh romlog.sh diag 名字  看一眼现在卡在哪，写进 diag-名字.txt
# 每条命令都限时：系统服务没起来时 dumpsys、getprop 之外的都可能一直等。
D=/mnt/vendor/vmlog/romlog
[ -d $D ] || exit 1

if [ "$1" = log ]; then
  mkdir /dev/.romlog 2>/dev/null || exit 0  # 控制台退出过会再起来一次：每次开机只收一份
  rm -f $D/stop  # 上次开机收完了留下的；系统自己重启不换目录
  # logd 被厂商的脚本重启、或者还没起来时 logcat 会退出，过一秒接着收；-f 到已有的文件时它从上次的时间接着写
  while [ ! -e $D/stop ]; do
    logcat -b all -v threadtime -f $D/boot.txt -r 4096 -n 7 2>>$D/logcat-err.txt
    sleep 1
  done
  exit 0
fi

O=$D/diag-$2.txt
T="timeout 15"
S() { echo "== $1"; }
{
  S "$2 $(cut -d' ' -f1 /proc/uptime) 秒"
  S 属性
  for p in sys.boot_completed ro.soc.model ro.product.model ro.product.first_api_level ro.vndk.version ro.sf.lcd_density ro.boot.lcd_density \
    ro.zygote ro.mediaserver.64b.enable apexd.status apex.all.ready odsign.key.done odsign.verification.done odsign.verification.success \
    keystore.module_hash.sent keystore.boot_level bpf.progs_loaded vold.decrypt ro.crypto.state sys.init.updatable_crashing \
    sys.init.updatable_crashing_process_name init.svc.surfaceflinger init.svc.zygote init.svc.bootanim service.bootanim.exit \
    sys.system_server.start_count sys.rescue_level; do
    echo "$p=$(getprop $p)"
  done
  S 停着或在反复重启的服务
  getprop | grep -F '[init.svc.' | grep -vE '\[(running|stopped)\]$' | head -40
  getprop | grep -F '[init.svc_debug_pid.' | wc -l
  S 挂载
  grep -E ' /(my_|mnt/vendor|system_ext|product|vendor|apex/com.android.vndk)' /proc/mounts | cut -c1-160 | head -60
  S 空间和内存
  df /data /mnt 2>/dev/null
  head -5 /proc/meminfo
  S 在等什么
  $T logcat -d -b main,system -v threadtime | grep -F -e 'Waiting for service' -e 'Waited one second for' -e "since it wasn't declared" -e 'waitForService' | tail -20 | cut -c1-240
  S 库和类找不到
  $T logcat -d -b main,system,crash -v threadtime | grep -F -e 'CANNOT LINK' -e 'dlopen failed' -e UnsatisfiedLinkError -e NoClassDefFoundError | tail -20 | cut -c1-300
  S 崩溃
  $T logcat -d -b crash -v threadtime | tail -150 | cut -c1-300
  S 系统服务启动到哪
  $T logcat -d -b system -v threadtime | grep -F -e SystemServerTiming -e 'SystemServer' | tail -15 | cut -c1-200
  S 用 CPU 多的
  $T top -b -n 1 -m 15 2>/dev/null | head -25 | cut -c1-160
  S 完
} >$O 2>&1
