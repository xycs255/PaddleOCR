#!/bin/bash
# 离线测试安卓 10 的 /sdcard（sdcard.c）：在自己的挂载命名空间里真的挂上 FUSE，换着应用的身份读写。要 root 和 /dev/fuse，不启动虚拟机。
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
export T="$(mktemp -d)"
trap 'rm -rf "$T"' EXIT
chmod 777 "$T"
gcc -Wall -Wextra -Werror -g -O1 -fsanitize=address,undefined -fno-sanitize-recover=all \
    -DRUNTIME="\"$T/rt\"" -DPACKAGES="\"$T/packages.list\"" -o "$T/sdcard" "$HERE/sdcard.c"
# 不查泄漏：卸载时内核还没来得及说「忘掉」的节点就留着了，进程反正也退出
export ASAN_OPTIONS=detect_leaks=0:log_path="$T/asan"
unshare -m bash -euo pipefail <<'IN'
mount --make-rprivate /
M=$T/media; D=$T/rt/default/emulated; R=$T/rt/read/emulated; W=$T/rt/write/emulated; F=$T/rt/full/emulated
mkdir -p $M/0/Download $M/10 $D $R $W $F
chown -R 1023:1023 $M; chmod 770 $M; chmod -R 0770 $M/0
printf 'com.a 10050 0 /x\ncom.ab 10051 0 /x\n' > $T/packages.list
before=$(stat -c %d $F)
$T/sdcard -u 1023 -g 1023 -m -w -G -i -o $M emulated
trap 'umount $D $R $W $F' EXIT
ok() { "$@" || { echo "没过：$*"; exit 1; }; }
no() { ! "$@" 2>/dev/null || { echo "不该成功：$*"; exit 1; }; }
is() { [ "$1" = "$2" ] || { echo "要 $2，是 $1（第 ${BASH_LINENO[0]} 行）"; exit 1; }; }
app() { local u=$1 g=$2; shift 2; setpriv --reuid $u --regid $u --groups $g "$@"; }
[ "$(stat -c %d $F)" != "$before" ]
# 归属和权限
is "$(stat -c %u:%g:%a $D)" 0:1015:711
is "$(stat -c %u:%g:%a $D/0)" 0:1015:771
is "$(stat -c %u:%g:%a $R/0)" 0:9997:750
is "$(stat -c %u:%g:%a $W/0)" 0:9997:770
is "$(stat -c %g $W/10)" 1009997
# 应用在能写的视图里建文件，别的视图马上看到同样的内容
ok app 10050 9997 sh -c "echo 一 > $W/0/Download/a.txt"
is "$(cat $D/0/Download/a.txt)" 一
is "$(stat -c %u:%g:%a $M/0/Download/a.txt)" 1023:1023:664
ok app 10050 9997 sh -c "echo 二二 >> $W/0/Download/a.txt"
is "$(app 10051 9997 cat $R/0/Download/a.txt | tr '\n' ' ')" "一 二二 "
no app 10051 9997 sh -c "echo x > $R/0/Download/a.txt"
no app 10051 9997 touch $R/0/new
no app 10051 10051 ls $W/0
# 不分大小写
is "$(cat $W/0/download/A.TXT | wc -l)" 2
no mkdir $W/0/DOWNLOAD
ok mv $W/0/Download/a.txt $W/0/Download/B.txt; is "$(ls $M/0/Download)" B.txt
ok mv $W/0/Download/B.txt $D/0/Download/A.txt; is "$(ls $R/0/Download)" A.txt  # 两个视图是两个文件系统，mv 会改成拷贝
# 应用自己的目录
ok mkdir -p $D/0/Android/data/com.a/files $D/0/Android/data/com.ab
is "$(stat -c %u $D/0/Android/data/com.a/files)" 10050
is "$(stat -c %u:%a $W/0/Android/data/com.ab)" 10051:770
is "$(stat -c %a $D/0/Android/data/com.ab)" 771
ok test -f $M/0/Android/data/.nomedia
printf 'com.new 10060 0 /x\n' >> $T/packages.list
ok mkdir $W/0/Android/data/com.new
is "$(stat -c %u $W/0/Android/data/com.new)" 10060
# 改长名字的目录里，已经进去的进程照样能用；移到别的目录；盖掉已有的
(cd $W/0/Android/data/com.a && mv ../com.a ../com.a.much.longer.name && echo x > here && mv here ../../../Download/)
is "$(cat $M/0/Download/here)" x
ok mv -f $W/0/Download/here $W/0/Download/A.txt
is "$(cat $D/0/Download/A.txt)" x
# 删掉还开着的文件
exec 5<>$W/0/tmp; rm $W/0/tmp; echo 还在 >&5; is "$(stat -L -c %s /proc/self/fd/5)" 7; exec 5>&-
no ls $W/0/tmp
# 大文件、很多文件、截断、时间、空间、不支持的
head -c 5000001 /dev/urandom > $T/big; ok cp $T/big $W/0/big; ok cmp $T/big $R/0/big
truncate -s 1234567 $W/0/big; ok cmp -n 1234567 $T/big $D/0/big; is "$(stat -c %s $D/0/big)" 1234567
touch -d @1000000000 $W/0/big; is "$(stat -c %Y $M/0/big)" 1000000000
mkdir $W/0/many; (cd $W/0/many; touch $(seq 1 3000)); is "$(ls $R/0/many | sort -n | md5sum)" "$(seq 1 3000 | md5sum)"
ok rm -r $W/0/many; no ls $M/0/many
no ln -s x $W/0/link
is "$(stat -f -c %b $W)" "$(stat -f -c %b $M)"
# 两个应用同时来
for i in 1 2 3 4; do (for k in $(seq 200); do echo $i$k > $W/0/p$i.$k; mv $W/0/p$i.$k $W/0/q$i.$k; [ "$(cat $D/0/q$i.$k)" = $i$k ]; rm $W/0/q$i.$k; done) & P="${P:-} $!"; done
for p in $P; do ok wait $p; done
IN
sleep 0.5
if ls "$T"/asan* >/dev/null 2>&1; then cat "$T"/asan*; exit 1; fi
if pgrep -f "$T/sdcard" >/dev/null; then echo "卸掉以后没退出"; exit 1; fi
echo "全部通过"
