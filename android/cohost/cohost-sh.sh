# C1.9：同址模式的 busybox sh 正确性测试集。cohost-hello 跑完自己的测试后 fork + exec
#   /cohost/busybox sh /cohost/cohost-sh.sh
# busybox sh 和它起的每个命令都是同址进程（各自的借用进程），见 docs/cohost.md。
# 只打印没过的项和最后一行汇总（内核只收 4 KiB 输出）；退出码 = 没过的项数。
# 云端测试和手机 App 一样放进 vinit.cpio；也能在任何 Linux 上直接跑：BB=<busybox> sh cohost-sh.sh
BB="${BB:-/cohost/busybox}"
T="${COHOST_T:-/cohost-t}"
HELLO="${HELLO:-/cohost-hello}"
n=0
bad=0
chk() {	# 名字 期望 实际
	n=$((n + 1))
	[ "$2" = "$3" ] || { bad=$((bad + 1)); echo "FAIL $1: want [$2] got [$3]"; }
}

# 命令都经符号链接起（argv[0] 选 applet），每个外部命令一次 fork + exec
"$BB" rm -rf "$T"
"$BB" mkdir -p "$T/bin" || { echo "busybox sh: cannot make $T"; exit 99; }
for a in awk cat cmp cp cut echo env expr false grep gunzip gzip head kill ls md5sum mkdir \
	mknod mount mv rm sed seq sh sleep sort tail tee tr true umount uniq wc xargs yes; do
	"$BB" ln -s "$BB" "$T/bin/$a"
done
PATH="$T/bin"
cd "$T" || exit 98
# 这么早还没有 /dev（vinit 之后才挂 devtmpfs），sh 的后台任务要从 /dev/null 读：先建一个，最后删掉
made_null=
if [ ! -e /dev/null ]; then
	mkdir -p /dev && mknod -m 666 /dev/null c 1 3 && made_null=1
fi
chk dev-null "" "$(echo x > /dev/null; cat /dev/null)"

# 管道、命令替换、子 shell
chk pipe4 3 "$(seq 1 3 | sort -r | cat | wc -l)"
chk pipe-sum 2001000 "$(seq 1 2000 | awk '{ s += $1 } END { print s }')"
chk subst-nested ab "$(echo $(echo a)b)"
chk subshell-exit 7 "$( (exit 7); echo $?)"
chk sh-c-exit 3 "$(sh -c 'exit 3'; echo $?)"
sh -c 'echo $PPID' > pp
chk ppid $$ "$(cat pp)"
chk heredoc "x 5" "$(cat <<E
x $((2 + 3))
E
)"
chk while-read abc "$(printf 'a\nb\nc\n' | while read l; do printf %s "$l"; done)"
chk xargs "1 2 3 4 5" "$(seq 1 5 | xargs echo)"
chk sed "foo baz" "$(echo foo bar | sed s/bar/baz/)"
chk grep-c 19 "$(seq 1 100 | grep -c 7)"
chk uniq "1 2 3" "$(printf '1\n1\n2\n3\n3\n' | uniq | tr '\n' ' ' | sed 's/ $//')"
chk env 1 "$(env | grep -c '^COHOST=')"

# 文件：写、追加、拷贝、比较、大文件、压缩来回
echo hello > f
echo world >> f
chk file-append "hello world" "$(cat f | tr '\n' ' ' | sed 's/ $//')"
seq 1 20000 > big
chk big-md5 e071f707df7bbeee2a6a1eb48011ddd0 "$(md5sum big | cut -d' ' -f1)"
cp big big2 && mv big2 big3
chk cp-cmp same "$(cmp big big3 && echo same)"
chk pipe-bytes 108894 "$(cat big | cat | cat | wc -c)"
gzip -c big > big.gz
chk gzip-round e071f707df7bbeee2a6a1eb48011ddd0 "$(gunzip -c big.gz | md5sum | cut -d' ' -f1)"
chk tee "1 2" "$(echo x | tee t1 | wc -l) $(cat t1 t1 | wc -l)"

# 进程：后台 + wait、kill、trap、SIGPIPE、一串 fork + exec
sleep 1 &
p=$!
wait $p
chk bg-wait 0 $?
sleep 30 &
p=$!
kill $p
wait $p 2>err
chk kill-term 143 $?
got=0
trap 'got=1' USR1
kill -USR1 $$
trap - USR1
chk trap-usr1 1 $got
chk sigpipe 3 "$(yes | head -n 3 | wc -l)"
i=0
while [ $i -lt 30 ]; do true || break; i=$((i + 1)); done
chk fork-exec-30 30 $i
chk loop-pipe 20 "$(for i in $(seq 1 20); do echo $i; done | wc -l)"
chk false-status 1 "$(false; echo $?)"

# 真正的 ELF exec（不是 busybox 自己的 applet）：退出码、被信号杀死的退出码
if [ -x "$HELLO" ]; then
	"$HELLO" exec-child > o 2>&1
	chk exec-elf 7 $?
	"$HELLO" segv > o 2>&1
	chk exec-segv 139 $?
fi

# /proc：挂上看看自己的映射（每个命令的 mm 都对）再卸掉
mkdir -p "$T/proc"
if mount -t proc proc "$T/proc" 2>err; then
	chk proc-maps yes "$(grep -q "$BB" "$T/proc/self/maps" && echo yes)"
	chk proc-status yes "$(grep -q '^Threads:' "$T/proc/self/status" && echo yes)"
	# C3：/proc/cohost 列出每个同址进程（这个 sh 自己也在）；clock_gettime 走 vDSO，不进内核。
	# 一个同址进程都没有就是普通方式跑（vinit 的 vm.cohost_selftest 对照组），不查；
	# cohost_test 起的（COHOST=1）一定是同址，照查
	if [ -e "$T/proc/cohost" ] && { [ "$COHOST" = 1 ] || grep -q '^task ' "$T/proc/cohost"; }; then
		chk proc-cohost yes "$(grep -q "^task $$ " "$T/proc/cohost" && echo yes)"
		[ -x "$HELLO" ] && chk vdso ok "$("$HELLO" vdso "$T/proc/cohost" 2>&1)"
	fi
	umount "$T/proc"
else
	chk proc-mount ok fail
fi

cd /
[ -n "$made_null" ] && "$BB" rm -f /dev/null
"$BB" rm -rf "$T"
echo "busybox sh: $n checks, $bad failed"
exit $bad
