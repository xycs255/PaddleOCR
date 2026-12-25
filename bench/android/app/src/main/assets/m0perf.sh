# M0 基准在虚拟机里跑的那一半：App 把它和测速程序 vmperf 放进共享目录，用 root 跑（VmEngine.perfRun）。
# 顺序有讲究：先量空着的（后面的测试会留下一堆要收尾的事），再测速，再是加速开关的对照，最后才开设置（它会让系统忙一阵）。
# 每一行输出都是 PERF 开头的，App 里 PerfCompare.parseLine 认。只动开着的加速开关，测完改回原来的值。
V=/data/local/tmp/vmperf K=/sys/module/kernel/parameters
cp /mnt/vmshare/vmperf $V && chmod 755 $V || { echo "PERF-ERR 拷不进来"; exit 1; }
sleep 1
# 「少睡多等」开着时，关、开各等 10 秒：它让往返变快，也让空闲核多转，两样要一起看
$V --quiet 10 $K/um_idle_poll_us
$V /data/local/tmp
$V --ab $K/um_soft_ipi
$V --ab $K/cohost_tmpl fork_exit_wait
$V --ab $K/um_anon_contig page_fault fork_exit_wait
$V --ab $K/um_idle_poll_us pipe_pingpong futex_pingpong
$V --counters
rm -f $V
# 应用冷启动：先停掉再开，三次。屏幕关着、锁着的时候窗口画不出来，am 会一直等，所以限时
for i in 1 2 3; do
  am force-stop com.android.settings
  sleep 1
  set -- $(timeout 15 am start -W -a android.settings.SETTINGS 2>&1 | grep -F -e LaunchState: -e TotalTime:)
  echo "PERF-APP $*"
done
am force-stop com.android.settings
