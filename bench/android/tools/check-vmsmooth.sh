#!/bin/sh
# vmsmooth.sh 的主机侧检查：语法（sh -n），再用假的 dumpsys / timeout / pidof / am / sleep 在电脑上把脚本整个跑一遍，
# 看标记成对、每段的行顺序对（能分清「出帧慢 / 调度 / 节奏」的行靠前）、没有把 $( 之类会被 App 当成命令回显的字样打出来。
# 不测手机上真实的 dumpsys 输出格式（那只能上手机看）。
#
#   sh bench/android/tools/check-vmsmooth.sh           # 通过返回 0
#   sh bench/android/tools/check-vmsmooth.sh --print   # 同时把假数据跑出来的输出打出来（拿来对 LogDigestTest 里的行形状）
set -u
HERE="$(cd "$(dirname "$0")" && pwd)"
SCRIPT="$HERE/../app/src/main/assets/vmsmooth.sh"
W="$(mktemp -d)"
trap 'rm -rf "$W"' EXIT
fail=0
bad() { echo "不通过：$*"; fail=1; }

sh -n "$SCRIPT" || { echo "不通过：sh -n 语法错误"; exit 1; }
command -v dash >/dev/null 2>&1 && { dash -n "$SCRIPT" || bad "dash -n 语法错误"; }

mkdir -p "$W/bin"
# 假命令：timeout 直接执行，sleep 不睡，pidof 给本进程，am 假装起好了
printf '#!/bin/sh\nshift\nexec "$@"\n' > "$W/bin/timeout"
printf '#!/bin/sh\nexit 0\n' > "$W/bin/sleep"
printf '#!/bin/sh\necho $PPID\n' > "$W/bin/pidof"
printf '#!/bin/sh\necho "Status: ok"\necho "TotalTime: 500"\n' > "$W/bin/am"
printf '#!/bin/sh\necho "[qemu.vsync]: [40]"\n' > "$W/bin/getprop"
cat > "$W/bin/dumpsys" <<'EOF'
#!/bin/sh
case "$1 $2 $3" in
  "gfxinfo "*" framestats")
    echo "---PROFILEDATA---"
    echo "Flags,IntendedVsync,FrameCompleted,DisplayPresentTime,FrameInterval,AnimationStart,SyncQueued,SyncStart,IssueDrawCommandsStart,SwapBuffers,"
    awk 'BEGIN{for(i=0;i<120;i++){v=1000000000+i*(i%9==0?33333333:16666667)
      printf "0,%d,%d,%d,16666666,%d,%d,%d,%d,%d,\n",v,v+20000000,v+30000000,v+100000,v+500000,v+900000,v+1500000,v+19000000}}'
    echo "---PROFILEDATA---" ;;
  "gfxinfo "*" reset") ;;
  "gfxinfo "*)
    echo "Total frames rendered: 543"
    echo "Janky frames: 120 (22.10%)"
    echo "50th percentile: 14ms"
    echo "90th percentile: 28ms"
    echo "95th percentile: 34ms"
    echo "99th percentile: 73ms"
    echo "Number Missed Vsync: 40"
    echo "Number Slow UI thread: 12"
    echo "Number Slow issue draw commands: 33"
    echo "Number Frame deadline missed: 77" ;;
  "SurfaceFlinger --list"*) echo "com.android.launcher3/x#0"; echo "com.android.settings/y#0" ;;
  "SurfaceFlinger --latency "*)
    echo 16666666
    awk 'BEGIN{for(i=0;i<127;i++){t=5000000000+i*16700000;printf "%d %d %d\n",t,t+20000000,t+21000000}}' ;;
  "SurfaceFlinger --timestats"*)
    printf 'totalFrames = 543\nmissedFrames = 40\nclientCompositionFrames = 12\n' ;;
  "window  "|"window ")
    echo "  mCurrentFocus=Window{1a2b3c u0 com.android.launcher3/com.android.launcher3.uioverrides.QuickstepLauncher}" ;;
  "display  "|"display ") echo "  renderFrameRate=60.0 activeMode=1" ;;
  *) echo "mock" ;;
esac
EOF
chmod +x "$W/bin/"*

# 脚本里的工作目录是写死的 /data/local/tmp/vsm，换成临时目录
sed "s#^D=.*#D=$W/vsm#" "$SCRIPT" > "$W/vmsmooth.sh"
PATH="$W/bin:$PATH" sh "$W/vmsmooth.sh" > "$W/out" 2>"$W/err" || bad "脚本退出码不是 0"
[ "${1:-}" = "--print" ] && cat "$W/out"
[ -s "$W/err" ] && { bad "标准错误里有输出："; head -n 5 "$W/err"; }

first=$(head -n 1 "$W/out"); last=$(tail -n 1 "$W/out")
[ "$first" = "==流畅开始:手动==" ] || bad "第一行不是开始标记：$first"
[ "$last" = "==流畅结束:手动==" ] || bad "最后一行不是结束标记：$last"
for n in meta idle hswipe drawer launch settings; do
  grep -qx "==流畅:$n==" "$W/out" || bad "缺段 $n"
done
grep -q '\$(' "$W/out" && bad "输出里有 \$(，App 会当成命令回显"
for a in "hswipe:10:hswipe" "vscroll:10:drawer" "vscroll:10:settings" "idle:10:idle" "opendrawer:1:" "home:1:"; do
  grep -qx "==流畅动作:$a==" "$W/out" || bad "缺动作暗号 $a"
done

# 每段（不含 meta / launch / idle）的行顺序：速率 焦点 gfxinfo T G P 调度 SF 阶段 L
awk '
  /^==流畅:/{seg=$0; sub(/^==流畅:/,"",seg); sub(/==$/,"",seg); pos=0; next}
  seg=="hswipe"||seg=="drawer"||seg=="settings"{
    k=""
    if($0~/^窗口 /)k=1; else if($0~/^焦点 /)k=2; else if($0~/^帧 /)k=3; else if($0~/^T（最近）/)k=4
    else if($0~/^G（最近）/)k=5; else if($0~/^P（最近）/)k=6; else if($0~/^调度/)k=7; else if($0~/^SF /)k=8
    else if($0~/^阶段 ms/)k=9; else if($0~/^L（最近）/)k=10
    if(k==""||$0~/^==/)next
    if(k<pos)printf "段 %s 的行顺序不对：%s\n",seg,$0 > "/dev/stderr"
    if(k<pos)bad=1
    pos=k; seen[seg,k]=1}
  END{for(s in names){}
    n=split("hswipe drawer settings",ss," ")
    for(i=1;i<=n;i++)for(k=1;k<=10;k++)if(!seen[ss[i],k]){printf "段 %s 缺第 %d 类行\n",ss[i],k > "/dev/stderr";bad=1}
    exit bad?1:0}' "$W/out" || bad "段内行顺序或缺行"

# idle 只有 速率、T、SF
awk '/^==流畅:idle==/{f=1;next} /^==流畅:/{f=0} /^==流畅结束/{f=0} f' "$W/out" > "$W/idle"
grep -q '^窗口 ' "$W/idle" && grep -q '^T（最近）' "$W/idle" && grep -q '^SF ' "$W/idle" || bad "idle 缺速率 / T / SF"
grep -qE '^(调度|G（最近）|P（最近）|阶段|L（最近）|焦点)' "$W/idle" && bad "idle 不该有调度 / G / P / 阶段 / L / 焦点"

[ $fail -eq 0 ] && echo "vmsmooth.sh 检查通过"
exit $fail
