#!/bin/sh
# gap.sh 的电脑上检查：假的 am / pm / input / logcat，把每一项真跑一遍，看命令对不对、出错时有没有写明白、有没有只动自己的东西。
#   sh bench/android/tools/check-gap.sh
set -u
HERE="$(cd "$(dirname "$0")" && pwd)"
SCRIPT="${1:-$HERE/../app/src/main/assets/gap.sh}"
W="$(mktemp -d)"
trap 'rm -rf "$W"' EXIT
fail=0
bad() { echo "不通过：$*"; fail=1; }

sh -n "$SCRIPT" || { echo "不通过：sh -n 语法错误"; exit 1; }
mkdir -p "$W/bin" "$W/share"
fake() { { printf '#!/bin/sh\necho "%s $*" >> "%s/calls"\n' "$1" "$W"; cat; } > "$W/bin/$1"; chmod +x "$W/bin/$1"; }
# 测试 App：am start 以后过一会儿才写完；mode 决定它怎么收场
fake am <<EOF
case "\$1 \$2" in
  "start "*)
    [ "\$(cat $W/mode)" = nostart ] && exit 0
    sleep 30 & echo \$! > $W/pid
    [ "\$(cat $W/mode)" = log ] && o=$W/log || o=$W/out
    ( echo 'GAP cold_p50 300 ms'; sleep 0.3
      case "\$(cat $W/mode)" in
        away) echo GAP-AWAY;; hang) ;; die) kill \$(cat $W/pid);;
        *) echo 'GAP-INFO 完'; echo GAP-DONE;;
      esac ) > \$o & ;;
  "force-stop "*) [ -f $W/pid ] && kill \$(cat $W/pid) 2>/dev/null; rm -f $W/pid ;;
esac
exit 0
EOF
fake pm <<EOF
case "\$1" in
  path) [ -f $W/has ] && echo package:/x || exit 1 ;;
  install) [ -f $W/noinstall ] && { echo 'Failure [INSTALL_FAILED_INSUFFICIENT_STORAGE]'; exit 1; }; [ -f "\$3" ] && : > $W/has && echo Success ;;
  uninstall) rm -f $W/has ;;
esac
EOF
fake pidof <<EOF
[ -f $W/pid ] && cat $W/pid
EOF
fake logcat <<EOF
cat $W/log
EOF
fake input < /dev/null
fake wm < /dev/null
fake cmd <<'EOF'
echo priority=0; echo com.miui.home/.launcher.Launcher
EOF
cat > "$W/share/vmgap" <<EOF
#!/bin/sh
echo "vmgap \$*" >> "$W/calls"
echo GAP-DONE
EOF
echo apk > "$W/share/near.apk"
cp "$SCRIPT" "$W/share/gap.sh"

# run 名字 参数…：输出在 $W/o，用到的命令在 $W/calls
run() {
  : > "$W/calls"
  rm -f "$W/log"
  (cd "$W/share" && PATH="$W/bin:$PATH" GAP_DIR="$W/dir" GAP_OUT="$W/out" GAP_WAIT=0.1 sh ./gap.sh "$@") > "$W/o" 2>&1
}
has() { grep -qF -- "$2" "$W/$1" || bad "$3：$1 里没有「$2」：$(cat "$W/$1")"; }
no() { ! grep -qF -- "$2" "$W/$1" || bad "$3：$1 里不该有「$2」"; }

run cold && bad "没装测试 App 也说好了"
has o "GAP-ERR cold 测试 App 没装上" 没装
run prep || bad "prep：$(cat "$W/o")"
[ -x "$W/dir/vmgap" ] && [ ! -f "$W/dir/near.apk" ] || bad "prep 没拷对"
has calls "pm uninstall com.xycs.vmbench.near" "签名换过也要装得上"
touch "$W/noinstall"; run prep && bad "装不上也说好了"; has o "INSUFFICIENT_STORAGE" 装不上要写原因; rm "$W/noinstall"
mv "$W/share/near.apk" "$W/a"; run prep || bad "快速不带测试 App"; no calls "pm install" 快速不装; mv "$W/a" "$W/share/near.apk"
run prep
run parts cpu,mem --quick; has calls "vmgap --dir $W/dir --only cpu,mem --quick" 零件
run net 4321; has calls "--net 192.168.127.254 4321" 网络
for m in ok log; do
  echo $m > "$W/mode"; rm -f "$W/out"
  run cold 5 || bad "冷启动 $m：$(cat "$W/o")"
  has o "GAP cold_p50 300 ms" "冷启动 $m"; has o GAP-DONE "冷启动 $m"
  has calls "am start -W -n com.xycs.vmbench.near/com.xycs.vmbench.NearBenchActivity --es run cold --ei n 5 --ez file true" 冷启动
  has calls "input keyevent KEYCODE_WAKEUP" 先点亮
done
echo ok > "$W/mode"
run scroll 7; has calls "--es run scroll --ei sec 7" 滑动
run tap 9; has calls 'com.xycs.vmbench.NearBenchActivity$Tap --ez auto true --ei n 9' 自己点
run tap-on || bad 靶子; has calls 'NearBenchActivity$Tap' 靶子; no calls "--ez auto" 靶子不自己点
echo away > "$W/mode"; run cold && bad 被停了也说好了; has o "GAP-ERR cold 中途被停了" 切走
echo die > "$W/mode"; run cold && bad 没了也说好了; has o "GAP-ERR cold 测试 App 中途没了" 闪退; has o "GAP cold_p50" 闪退前的留着
echo nostart > "$W/mode"; run cold && bad 没起来也说好了; has o "没起来" 没起来
echo hang > "$W/mode"; sed 's/app "$1" 100/app "$1" 6/' "$SCRIPT" > "$W/share/gap.sh"; run cold && bad 卡住也说好了; has o "6 秒没做完" 卡住; cp "$SCRIPT" "$W/share/gap.sh"
run ledger 60; has calls "vmgap --ledger 60 surfaceflinger com.android.systemui com.miui.home" 帧账; has o "LED-HOME com.miui.home" 帧账
run clean; has calls "pm uninstall com.xycs.vmbench.near" 收拾; [ ! -e "$W/dir" ] || bad 没删干净
run nope && bad 不认识的项
grep -E 'pm (uninstall|clear)|force-stop|rm -rf|settings put|setprop|svc |reboot' "$SCRIPT" | grep -vE '\$P|"\$D"' && bad "动了别的东西"

# 故意写坏的几份要抓得到（只在直接跑时做）
if [ $# = 0 ] && [ $fail = 0 ]; then
  for m in 's/dead) fail/dead) echo/' 's/^      got "\$pid"/true/;s/^  got "\$pid" | grep .^GAP.$/  true/' 's/pm uninstall \$P > .dev.null 2>&1  #.*/:/' 's/am force-stop \$P.*//;s/--ei n "\${2:-8}"//'; do
    sed "$m" "$SCRIPT" > "$W/mut.sh"
    cmp -s "$W/mut.sh" "$SCRIPT" && bad "没改到：$m"
    sh "$0" "$W/mut.sh" > /dev/null 2>&1 && bad "写坏了没抓到：$m"
  done
  echo "故意写坏的 4 份都抓到了"
fi
[ $fail = 0 ] && echo "gap.sh 检查通过"
exit $fail
