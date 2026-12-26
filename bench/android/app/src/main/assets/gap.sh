# 「和真机对比」在虚拟机里的一半，root 下跑。App 经 GuestShell 一项一项地调（GapBench.java），开发时也能在虚拟机的 root 控制台里自己敲：
#   sh gap.sh prep            把当前目录里的 vmgap、near.apk、gap.sh 拷进来，装上测试 App（没有 near.apk 就不装）
#   sh gap.sh parts 前缀,前缀 [--quick]    零件：cpu、mem、frame_idle、frame_load、launch、file
#   sh gap.sh net 端口 [--quick]          网络：连手机上的 vmgap --serve
#   sh gap.sh cold [次数]     冷启动；heavy 重的冷启动，hot 进程在时开界面，gl 画图，scroll [秒] 滑动
#   sh gap.sh tap [次数]      触摸，测试 App 自己点自己：只量「应用收到到交出画面」这一段，不含送进虚拟机的路
#   sh gap.sh tap-on          打开触摸靶子等着，由 App 从外面点（真正拿来比的是这个）；sh gap.sh tap-off 关掉
#   sh gap.sh ledger 秒       帧账：每秒一行，桌面、SystemUI、合成器的主线程和画图线程在干什么
#   sh gap.sh clean           停掉、删掉测试 App 和文件
# 输出是 GAP、LED 开头的行。只动自己的东西：/data/local/tmp/gap 和 com.xycs.vmbench.near。
P=com.xycs.vmbench.near
A=$P/com.xycs.vmbench.NearBenchActivity
D=${GAP_DIR:-/data/local/tmp/gap}
R=${GAP_OUT:-/data/data/$P/files/gap.txt}
W=${GAP_WAIT:-1}

fail() {
  echo "GAP-ERR $*"
  exit 1
}

# 结果文件；root 读不到就从系统日志里拿
got() {
  if [ -s "$R" ]; then cat "$R"; else logcat -d -v raw --pid="$1" -s VmGap:I 2> /dev/null; fi
}

wake() {
  input keyevent KEYCODE_WAKEUP > /dev/null 2>&1
  wm dismiss-keyguard > /dev/null 2>&1
}

# app 哪一项 最多几秒 开它的参数…
app() {
  what=$1 max=$2
  shift 2
  pm path $P > /dev/null 2>&1 || fail "$what 测试 App 没装上"
  wake
  am force-stop $P > /dev/null 2>&1
  rm -f "$R"
  am start -W "$@" --ez file true > /dev/null 2>&1
  pid=$(pidof $P)
  [ -n "$pid" ] || fail "$what 测试 App 没起来"
  n=0 end=
  while [ $n -lt "$max" ]; do
    sleep "$W"
    n=$((n + 1))
    end=$(got "$pid" | grep -E '^GAP-(DONE|STOP|AWAY)$' | head -n 1)
    [ -n "$end" ] && break
    kill -0 "$pid" 2> /dev/null || { end=dead; break; }
  done
  got "$pid" | grep '^GAP'
  am force-stop $P > /dev/null 2>&1
  case "$end" in
    GAP-DONE) ;;
    '') fail "$what $max 秒没做完" ;;
    dead) fail "$what 测试 App 中途没了" ;;
    *) fail "$what 中途被停了" ;;
  esac
}

case "$1" in
  prep)
    mkdir -p "$D" && cp vmgap gap.sh "$D/" && chmod 755 "$D/vmgap" || fail "prep 拷不进来 vmgap"
    [ -f near.apk ] || exit 0
    # 共享目录里的 system_server 可能读不到，先拷一份
    chmod 755 "$D" && cp near.apk "$D/near.apk" && chmod 644 "$D/near.apk" || fail "prep 拷不进来 near.apk"
    pm uninstall $P > /dev/null 2>&1  # 上次没删成的；签名换过也装得上
    r=$(pm install -r "$D/near.apk" 2>&1)
    rm -f "$D/near.apk"
    pm path $P > /dev/null 2>&1 || fail "prep 装不上测试 App：$r"
    ;;
  parts)
    [ -x "$D/vmgap" ] || fail "parts 没有 vmgap"
    "$D/vmgap" --dir "$D" --only "$2" $3
    ;;
  net)
    [ -x "$D/vmgap" ] || fail "net 没有 vmgap"
    "$D/vmgap" $3 --net 192.168.127.254 "$2"
    ;;
  cold | heavy | hot) app "$1" 100 -n $A --es run "$1" --ei n "${2:-8}" ;;
  gl) app gl 60 -n $A --es run gl ;;
  scroll) app scroll $((${2:-30} + 40)) -n $A --es run scroll --ei sec "${2:-30}" ;;
  tap) app tap 120 -n "$A\$Tap" --ez auto true --ei n "${2:-60}" ;;
  tap-on)
    pm path $P > /dev/null 2>&1 || fail "touch 测试 App 没装上"
    wake
    am force-stop $P > /dev/null 2>&1
    am start -W -n "$A\$Tap" > /dev/null 2>&1
    [ -n "$(pidof $P)" ] || fail "touch 靶子没打开"
    ;;
  tap-off) am force-stop $P > /dev/null 2>&1 ;;
  ledger)
    [ -x "$D/vmgap" ] || fail "ledger 没有 vmgap"
    # 桌面的包名各家不一样，问系统要
    l=$(cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME 2> /dev/null | tail -n 1 | cut -d/ -f1)
    case "$l" in *.*) ;; *) l=com.android.launcher3 ;; esac
    echo "LED-HOME $l"
    "$D/vmgap" --ledger "$2" surfaceflinger com.android.systemui "$l"
    ;;
  clean)
    am force-stop $P > /dev/null 2>&1
    pm uninstall $P > /dev/null 2>&1
    rm -rf "$D"
    ;;
  *) fail "gap.sh 不认识 $1" ;;
esac
