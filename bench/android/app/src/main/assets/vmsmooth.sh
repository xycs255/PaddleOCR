# 测画面流畅度：App「测流畅度」把它放进共享目录，在虚拟机里 root 下跑（sh vmsmooth.sh）。
# 分段：meta → 主页静止 10 秒（idle）→ 桌面横滑 → 应用抽屉竖滑 → Settings 列表竖滑，每段 10 秒。
# App 看到「==流畅动作:动作:秒:段名==」就开始在 vmgfx-touch 触摸屏上合成手指（动作 hswipe / vscroll 连续来回拖，
# opendrawer 上滑打开抽屉，home 按主页键，idle 不动），同时记渲染器的统计和手机侧的调度、频率（SmoothProbe）；这里睡够秒数再取数。
# 每条命令限时（timeout）、限大小；每段的输出压成几行，和 App 里 LogDigest.Smooth 的字数上限对齐，整个脚本约 100 秒。
# 每段的输出顺序：能分清「出帧慢 / 调度 / 节奏」的行放前面（速率、焦点、gfxinfo、T、G、P、调度、SF），
# 然后才是阶段耗时 S、图层间隔 L、gfpipe；摘要字数不够时从后面略。
# 段的格式：==流畅:名字==，整个以 ==流畅开始:手动== / ==流畅结束:手动== 括起来。
# meta 里最要紧的（内核、启动参数、屏幕刷新率）放前面，getprop 放最后，摘要里 meta 字数少，从后面略。
# 控制台敲进来的那一行很短（App 那边分成几行 < 80 列发），脚本里的命令不受这个限制。

T="timeout 20"
D=/data/local/tmp/vsm
T0=$(date +%s)
# 桌面的包名各家不一样，问系统要；问不到才用 AOSP 的
LAUNCHER=$($T cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME 2>/dev/null | tail -n 1 | cut -d/ -f1)
case "$LAUNCHER" in *.*) ;; *) LAUNCHER=com.android.launcher3 ;; esac
SETTINGS=com.android.settings
rm -rf $D; mkdir -p $D
# 开一段；开始超过 175 秒就写一句「时间不够」并返回 1（调用的地方 if S 名字; then … fi 跳过这一段）
S() {
  echo "==流畅:$1=="
  [ $(( $(date +%s) - T0 )) -le 175 ] && return 0
  echo "（时间不够，略）"; return 1
}
# 让 App 动手：动作、秒数、段名（段名为空 = 只动作，不统计）
A() { echo "==流畅动作:$1:$2:$3=="; }
# 计数器快照：运行时间、/proc/stat、同址计数（只有同址模式有）、CPU 压力
snap() {
  { echo "t $(cut -d' ' -f1 /proc/uptime)"
    grep -E '^(cpu |ctxt|intr|processes)' /proc/stat
    grep -E '^(execs|syscalls|spawns) ' /proc/cohost 2>/dev/null
    sed "s/^/psi_cpu /" /proc/pressure/cpu 2>/dev/null
  } > $D/$1
}
# 两次快照之间的速率；$3 = 这一段的帧数（0 = 不算每帧）
rates() {
  awk -v n="$3" 'NR==FNR{k=$1; if(k=="psi_cpu")k=$1$2
      for(i=2;i<=NF;i++)a[k,i]=$i; next}
    {k=$1; if(k=="psi_cpu")k=$1$2}
    k=="t"{dt=$2-a["t",2]; if(dt<=0)dt=1; w=sprintf("窗口 %.1fs 帧 %d",dt,n); next}
    k=="cpu"{for(i=2;i<=9;i++){d[i]=$i-a[k,i];t+=d[i]}
      if(t>0)c=sprintf("CPU 用户 %d%% 内核 %d%% 空闲 %d%%",
        (d[2]+d[3])*100/t,d[4]*100/t,d[5]*100/t); next}
    k=="ctxt"{x=sprintf("切换 %d/s",($2-a[k,2])/dt); next}
    k=="syscalls"{sy=$2-a[k,2]; fl=$4-a[k,4]; next}
    k=="execs"{sw=$4-a[k,4]; hc=1; next}
    k=="spawns"{sp=$2-a[k,2]; next}
    k=="psi_cpusome"{split($6,u,"="); split(a[k,6],v,"="); p=sprintf("CPU 压力 %.0f%%",(u[2]-v[2])/(dt*1e4)); next}
    END{printf "%s；%s；%s；%s",w,c,x,p
      if(hc){printf "；同址 每秒 系统调用 %d 缺页 %d 切换 %d 新进程 %d",sy/dt,fl/dt,sw/dt,sp/dt
        if(n>0)printf "；每帧 系统调用 %.0f 缺页 %.1f 切换 %.1f",sy/n,fl/n,sw/n}
      printf "\n"}' $D/$1 $D/$2
}
# stdin 里一列数的分位数
pct() {
  sort -n | awk 'function q(p,i){i=int(NR*p+0.5);if(i<1)i=1
      if(i>NR)i=NR;return v[i]}
    {v[NR]=$1}
    END{if(!NR){print "n=0"; exit}
      printf "n=%d p50=%.1f p90=%.1f p95=%.1f p99=%.1f max=%.1f\n",
      NR,q(.5),q(.9),q(.95),q(.99),v[NR]}'
}
# 一个应用这段时间的帧：gfxinfo 摘要压成一行（整段）；framestats 只留最近 120 帧（约最后 2 秒，不是整段 10 秒），
# 所以 T/G/P 的 n 是这最近的帧数，p99 约等于最大值，行名里写「最近」：
# T = 一帧从该出现(IntendedVsync)到画完(FrameCompleted)，G = 相邻两帧该出现的间隔（理想 = 一个 vsync 周期，
# 两倍 = 丢了一帧），P = 相邻两次真正呈现的间隔；各阶段平均毫秒（S）看时间花在哪，写进 $D/s，由 seg 排到后面再打
G() {
  $T dumpsys gfxinfo $1 > $D/gi 2>&1
  awk '
    /Total frames rendered/{n=$NF}
    /^Janky frames:/{j=$3; r=$4}
    /^[0-9]+th percentile/{q[$1]=$3}
    /Number Missed Vsync/{m=$NF}
    /Number Slow UI thread/{u=$NF}
    /Number Slow issue draw/{d=$NF}
    /Number Frame deadline missed/{f=$NF}
    END{printf "帧 %d 卡顿 %d%s p50 %s p90 %s p95 %s p99 %s；漏 vsync %d 慢 UI %d 慢发令 %d 超期 %d\n",
      n,j,r,q["50th"],q["90th"],q["95th"],q["99th"],m,u,d,f}' $D/gi | head -c 300
  FR=$(sed -n 's/.*Total frames rendered: *//p' $D/gi | head -n 1)
  FR=${FR:-0}
  $T dumpsys gfxinfo $1 framestats 2>&1 | awk -F, '
    /^Flags,/{for(i=1;i<=NF;i++)c[$i]=i; h=1; next}
    h&&$1==0&&$c["FrameCompleted"]>0{
      v=$c["IntendedVsync"]; f=$c["FrameCompleted"]; p=$c["DisplayPresentTime"]
      if(!P0)P0=$c["FrameInterval"]+0
      printf "T %.1f\n",(f-v)/1e6
      if(pv){g=v-pv; printf "G %.1f\n",g/1e6
        if(P0>0){if(g<P0*1.5)g1++; else if(g<P0*2.5)g2++; else g3++}}
      if(pp&&p>pp&&p<9e18)printf "P %.1f\n",(p-pp)/1e6
      s1+=$c["AnimationStart"]-v; s2+=$c["SyncQueued"]-$c["AnimationStart"]
      s3+=$c["SyncStart"]-$c["SyncQueued"]; s4+=$c["IssueDrawCommandsStart"]-$c["SyncStart"]
      s5+=$c["SwapBuffers"]-$c["IssueDrawCommandsStart"]; s6+=f-$c["SwapBuffers"]; k++
      pv=v; if(p>0&&p<9e18)pp=p}
    h&&NF<5{h=0}
    END{if(k>0)printf "S 阶段 ms：起步 %.1f 录制 %.1f 等RT %.1f 同步 %.1f 发令 %.1f 交换 %.1f；周期 %.1f 间隔 1倍 %d 2倍 %d 3倍+ %d\n",
      s1/k/1e6,s2/k/1e6,s3/k/1e6,s4/k/1e6,s5/k/1e6,s6/k/1e6,P0/1e6,g1,g2,g3}' > $D/fs
  for k in T G P; do
    printf '%s（最近）' $k; sed -n "s/^$k //p" $D/fs | grep -v '^S' | pct
  done
  sed -n 's/^S //p' $D/fs | head -n 1 > $D/s
}
# 合成服务里这个应用的图层：实际呈现间隔（毫秒）
L() {
  y=$($T dumpsys SurfaceFlinger --list 2>&1 | grep "^$1")
  # 缓冲在 (BLAST) 子图层上，优先取它；没有就取第一个同名的
  yb=$(echo "$y" | grep -m1 BLAST); [ -n "$yb" ] && y=$yb || y=$(echo "$y" | head -n 1)
  [ -z "$y" ] && { echo "L（最近）没找到 $1 的图层"; return; }
  printf 'L（最近）'
  $T dumpsys SurfaceFlinger --latency "$y" 2>&1 | awk '
    NF==3&&$2>0&&$2<9e18{if(p)print ($2-p)/1e6; p=$2}' | pct
}
# 调度：应用主线程、它的 RenderThread、surfaceflinger、gfpiped 的 schedstat（运行 ns、排队等 CPU ns、上 CPU 次数）
sched() {
  m=$(pidof $1 | cut -d' ' -f1)
  for t in $m $(grep -lx RenderThread /proc/$m/task/*/comm 2>/dev/null | cut -d/ -f5) \
      $(pidof surfaceflinger) $(grep -lx gfpiped /proc/[0-9]*/comm 2>/dev/null | cut -d/ -f3)
  do echo $t $(cat /proc/$t/comm 2>/dev/null) $(cat /proc/$t/schedstat 2>/dev/null); done > $D/$2
}
sdiff() {
  awk 'NR==FNR{r[$1]=$3;w[$1]=$4;n[$1]=$5;next}
    ($1 in r)&&NF>=5{d=$5-n[$1];e=($4-w[$1])/1e6
      o=o sprintf(" %s %d/%d ms %d 次;",$2,($3-r[$1])/1e6,e,d)}
    END{if(o)print "调度（运行/排队等 ms，上 CPU 次数）：" o}' $D/$1 $D/$2
}
# 一段：段名 包名 动作 秒；idle 只打速率、T、SF（静止时没有帧，别的行没有信息）
seg() {
  S $1 || return
  $T dumpsys gfxinfo $2 reset > /dev/null 2>&1
  $T dumpsys SurfaceFlinger --latency-clear > /dev/null 2>&1
  $T dumpsys SurfaceFlinger --timestats -clear -enable > /dev/null 2>&1
  { echo 0 > /proc/gfpipe_stats; } 2>/dev/null
  sched $2 s0; snap a0
  A $3 $4 $1
  sleep $4
  snap a1; sched $2 s1
  G $2 > $D/g
  rates a0 a1 $FR
  if [ "$3" = idle ]; then
    grep '^T' $D/g
  else
    # 这一段屏幕上到底是什么：抽屉没打开时「抽屉」段其实是桌面，靠这一行看出来
    f=$($T dumpsys window 2>&1 | sed -n 's/.*mCurrentFocus=Window{[^ ]* [^ ]* \(.*\)}.*/\1/p' | head -n 1)
    [ -n "$f" ] && echo "焦点 $f"
    cat $D/g
  fi
  sdiff s0 s1 > $D/sd
  [ "$3" = idle ] || cat $D/sd
  $T dumpsys SurfaceFlinger --timestats -dump 2>&1 \
    | grep -m 3 -E '^(totalFrames|missedFrames|clientCompositionFrames) ' \
    | tr -d ' ' | tr '\n' ' ' | sed 's/^/SF /'; echo
  [ "$3" = idle ] && return
  cat $D/s
  L $2
  [ -r /proc/gfpipe_stats ] && echo "gfpipe $(grep -E '^(rx|tx|wake|read)' /proc/gfpipe_stats | cut -d, -f1-3 | tr '\n' ';')"
}

echo "==流畅开始:手动=="
if S meta; then
  echo "kernel $(uname -r) nproc $(nproc) load $(cat /proc/loadavg | cut -d' ' -f1-3)"
  echo "cmdline $(tr ' ' '\n' < /proc/cmdline | grep -E '^(cohost|ncpus|seccomp|time_dilate|kimage|androidboot\.qemu)' | tr '\n' ' ')"
  $T dumpsys display | grep -iE 'renderFrameRate|activeMode' | head -n 2 | cut -c1-140
  $T dumpsys SurfaceFlinger > $D/sf 2>&1
  grep -iE 'refresh rate|active mode|vsyncPeriod|idle timer' $D/sf | head -n 3 | cut -c1-140
  getprop | grep -E 'qemu\.vsync|boot\.qemu|debug\.sf|hwui\.renderer|ro\.sf' | cut -c1-70 | head -n 5
  rm -f $D/sf
fi
A home 1 ""
sleep 3
seg idle $LAUNCHER idle 10
seg hswipe $LAUNCHER hswipe 10
A home 1 ""
sleep 2
A opendrawer 1 ""
sleep 2
seg drawer $LAUNCHER vscroll 10
A home 1 ""
sleep 1
if S launch; then
  $T am start -W -a android.settings.SETTINGS > $D/am 2>&1
  echo "am rc=$? $(grep -E 'Status|TotalTime' $D/am | tr '\n' ' ')"
  sleep 3
fi
seg settings $SETTINGS vscroll 10
$T dumpsys SurfaceFlinger --timestats -disable > /dev/null 2>&1
A home 1 ""
sleep 2
rm -rf $D
echo "==流畅结束:手动=="
