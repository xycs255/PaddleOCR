#!/bin/bash
# 手机上 UML 内核能发的宿主系统调用 vs 安卓 App 的 seccomp 白名单（Kfix）。
#
# 手机上 UML 是 App 的子进程，带着 zygote 给 App 装的 seccomp 过滤器（untrusted_app，arm64）：白名单外的
# 系统调用是 SECCOMP_RET_TRAP，宿主发 SIGSYS；在信号处理函数里（SIGSYS 被屏蔽）或借用进程里就是直接被杀。
# 云端 QEMU 里没有这个过滤器，所以只有在这里查。v90 的 C3.fd 用了 kcmp（0052），手机上借用进程被 SIGSYS 杀掉，
# 就是这么漏过去的。
#
# 怎么查：反汇编静态链接的 bionic 内核（手机用的那个，带符号的 linux），
#   - 每条 svc #0 往回找 x8 的常数（内联汇编、bionic 的包装函数）；x8 来自参数的函数算包装函数
#     （bionic 的 syscall()、内核自己的 raw syscall 包装），到每个调用点找那个参数的常数，可以套几层；
#   - 内核自己的函数（vmlinux.a 里定义的）都算起点；从它们直接 bl/b 能走到的 libc 函数里的系统调用都算上
#     （libc 内部经函数指针的调用不跟：bionic 自己只用 SYSCALLS.TXT 里的调用，白名单本来就是照它生成的）；
#   - stub_exe（经典模式的 stub 进程 exec 的程序，同样带着过滤器）单独扫。
# 每个系统调用号对上白名单（android-app-seccomp-arm64.txt，从 bionic 的列表生成，见那个文件的开头），
# 不在白名单里、又没在 host-syscalls-waive.txt 里按「调用 函数」说明理由的，算失败（退出码 1）；
# 找不到号的 svc 或包装调用也算失败（得在 waive 文件里写清楚是哪个号、为什么手机上不会走到）。
#
# 用法：
#   tools/check-host-syscalls.sh [bionic 内核编译目录]   默认 ../bench/uml/.work/android-bionic-lkm（build-app.sh 编的）
#   tools/check-host-syscalls.sh --gen <bionic libc 目录>  从 SYSCALLS.TXT 和 SECCOMP_*.TXT 重新生成白名单，打到标准输出
# 环境变量：VERBOSE=1 每个系统调用都列出来（默认只列不在白名单里的和 waive 掉的）。
# 编完 build-app.sh 之后跑一次（几秒钟）；内核补丁改了宿主侧代码（arch/um/os-Linux、cohost、stub）就要跑。
set -eu
HERE="$(cd "$(dirname "$0")" && pwd)"
LIST="$HERE/android-app-seccomp-arm64.txt"
WAIVE="$HERE/host-syscalls-waive.txt"
if [ "${1:-}" = --gen ]; then
  exec python3 -I - gen "$2" <<'PY'
import sys, os, re
d = sys.argv[2]
def names(f, arch='arm64'):
    out = set()
    for line in open(os.path.join(d, f)):
        line = line.split('#')[0].strip()
        if not line:
            continue
        m = re.match(r'^([^(]+)\(.*\)\s+(\S+)$', line)
        if not m:
            sys.exit('cannot parse %s: %s' % (f, line))
        head, arches = m.group(1).strip(), m.group(2).split(',')
        if not ({'all', 'lp64', arch} & set(arches)):
            continue
        head = head.split()[-1]			# "int foo" in older files
        parts = head.split(':')
        out.add(parts[1] if len(parts) > 1 else parts[0].split('|')[0])
    return out
base = names('SYSCALLS.TXT')
allow = names('SECCOMP_ALLOWLIST_COMMON.TXT') | names('SECCOMP_ALLOWLIST_APP.TXT')
block = names('SECCOMP_BLOCKLIST_COMMON.TXT') | names('SECCOMP_BLOCKLIST_APP.TXT')
for n in sorted((base - block) | allow):
    print(n)
PY
fi

B=${1:-$HERE/../../bench/uml/.work/android-bionic-lkm}
[ -f "$B/linux" ] && [ -f "$B/vmlinux.a" ] || { echo "no $B/linux or $B/vmlinux.a (build-app.sh builds it)"; exit 2; }
file -L "$B/linux" | grep -q 'statically linked' || { echo "$B/linux is not statically linked (needs the bionic build)"; exit 2; }
file -L "$B/linux" | grep -q 'not stripped' || { echo "$B/linux is stripped"; exit 2; }
UNI=
for u in "$B-uapi/usr/include/asm/unistd_64.h" "$HERE"/../../bench/uml/.work/*-uapi/usr/include/asm/unistd_64.h; do
  [ -f "$u" ] && { UNI=$u; break; }
done
[ -n "$UNI" ] || { echo "no arm64 unistd_64.h (a *-uapi dir from build.sh)"; exit 2; }
OD=$(command -v llvm-objdump-18 || command -v llvm-objdump)
NM=$(command -v llvm-nm-18 || command -v llvm-nm)
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
"$OD" -d --no-show-raw-insn "$B/linux" > "$T/linux.dis"
"$OD" -d --no-show-raw-insn "$B/arch/um/kernel/skas/stub_exe.dbg" > "$T/stub.dis"
"$NM" --defined-only -j "$B/vmlinux.a" 2>/dev/null | sort -u > "$T/kernel.syms"
python3 -I - "$T" "$UNI" "$LIST" "$WAIVE" "${VERBOSE:-0}" <<'PY'
import sys, re, collections
T, UNI, LIST, WAIVE, VERBOSE = sys.argv[1:6]
nr2name = {}
for line in open(UNI):
    m = re.match(r'#define __NR_(\w+)\s+(\d+)\s*$', line)
    if m:
        nr2name[int(m.group(2))] = m.group(1)
allowed = {l.strip() for l in open(LIST) if l.strip() and not l.startswith('#')}
waive = {}					# (syscall, function or '*') -> reason
for line in open(WAIVE):
    if line.startswith('#') or not line.strip():
        continue
    f = line.rstrip('\n').split('\t')
    waive[(f[0], f[1])] = f[2] if len(f) > 2 else ''
kernel = {l.strip() for l in open(T + '/kernel.syms')}

fn_re = re.compile(r'^[0-9a-f]+ <(.+)>:$')
ins_re = re.compile(r'^\s*([0-9a-f]+):\s+(\S+)\s*(.*)$')
def load(path):
    funcs, cur = collections.OrderedDict(), None
    for line in open(path):
        m = fn_re.match(line.rstrip('\n'))
        if m:
            cur = m.group(1)
            funcs.setdefault(cur, [])
            continue
        m = ins_re.match(line)
        if m and cur is not None:
            funcs[cur].append((int(m.group(1), 16), m.group(2), m.group(3).split('//')[0].strip()))
    return funcs

NOWRITE = {'str', 'stp', 'stur', 'strb', 'strh', 'sturb', 'sturh', 'cmp', 'cmn', 'tst', 'cbz', 'cbnz',
           'tbz', 'tbnz', 'svc', 'b', 'bl', 'br', 'blr', 'ret', 'nop', 'hint', 'prfm', 'msr', 'dmb', 'dsb',
           'isb', 'stlr', 'stxr', 'stlxr', 'casal', 'b.eq', 'b.ne'}
def writes(op, ops, r):
    if op in NOWRITE or op.startswith('b.') or op.startswith('st'):
        return False
    first = ops.split(',')[0].strip()
    return first in ('w' + r, 'x' + r)
flow = {}
def preds(ins):
    """index -> the instructions that go there: the one before it, if that goes on, and the branches"""
    if id(ins) not in flow:
        at, p = {a: k for k, (a, _, _) in enumerate(ins)}, collections.defaultdict(list)
        for k, (a, op, ops) in enumerate(ins):
            if k + 1 < len(ins) and op not in ('b', 'br', 'ret', 'udf', 'brk'):
                p[k + 1].append(k)
            if op in ('b', 'cbz', 'cbnz', 'tbz', 'tbnz') or op.startswith('b.'):
                m = re.search(r'0x([0-9a-f]+)(?: <|$)', ops)
                if m and int(m.group(1), 16) in at:
                    p[at[int(m.group(1), 16)]].append(k)
        flow[id(ins)] = p
    return flow[id(ins)]
def resolve(ins, i, r):
    """what register r can be right before ins[i], on every way there: a set of int, ('arg', n) and ('ind', why).
    Blocks are not in the order they run in (-O2 puts the end of a loop before its beginning)."""
    out, seen, work, p = set(), set(), [(i, r)], preds(ins)
    while work:
        k, r = work.pop()
        if (k, r) in seen:
            continue
        seen.add((k, r))
        if k == 0:
            out.add(('arg', int(r)) if int(r) <= 7 else ('ind', 'x%s at entry' % r))
        elif not p[k]:
            out.add(('ind', 'no branch goes to %#x' % ins[k][0]))
        for j in p[k]:
            a, op, ops = ins[j]
            if op in ('bl', 'blr') and int(r) <= 18:	# a call clobbers x0-x18
                out.add(('ind', 'clobbered by a call at %#x' % a))
                continue
            if op in ('bl', 'blr') or not writes(op, ops, r):
                work.append((j, r))
                continue
            parts = [x.strip() for x in ops.split(',')]
            src = parts[-1]
            if op in ('mov', 'movz', 'orr') and len(parts) >= 2 and src.startswith('#'):
                out.add(int(src[1:], 0))
            elif op in ('mov', 'movz', 'orr') and src in ('wzr', 'xzr'):
                out.add(0)
            elif op == 'mov' and re.match(r'^[wx]\d+$', src):
                work.append((j, src[1:]))
            else:
                out.add(('ind', '%s %s at %#x' % (op, ops, a)))
    return out

def callee(op, ops):
    if op not in ('bl', 'b'):
        return None
    m = re.search(r'<([^>+]+)>$', ops)
    return m.group(1) if m else None

def analyse(funcs, is_lib):
    sites = collections.defaultdict(set)	# function -> {nr}
    wrappers = {}				# function -> arg register holding the number
    unresolved = []
    for f, ins in funcs.items():
        for i, (a, op, ops) in enumerate(ins):
            if op != 'svc':
                continue
            for v in resolve(ins, i, '8'):
                if isinstance(v, int):
                    sites[f].add(v)
                elif v[0] == 'arg':
                    wrappers[f] = v[1]
                else:
                    unresolved.append((f, 'svc at %#x: x8 from %s' % (a, v[1])))
    # number passed in through one or more wrappers
    work = list(wrappers.items())
    seen = set(wrappers)
    while work:
        w, reg = work.pop()
        for f, ins in funcs.items():
            for i, (a, op, ops) in enumerate(ins):
                if callee(op, ops) != w or f == w:
                    continue
                for v in resolve(ins, i, str(reg)):
                    if isinstance(v, int):
                        sites[f].add(v)
                    elif v[0] == 'arg' and f not in seen:
                        wrappers[f] = v[1]
                        seen.add(f)
                        work.append((f, v[1]))
                    elif v[0] != 'arg':
                        unresolved.append((f, 'call of %s at %#x: number from %s' % (w, a, v[1])))
    return sites, wrappers, unresolved

funcs = load(T + '/linux.dis')
is_lib = lambda f: f not in kernel
sites, wrappers, unresolved = analyse(funcs, is_lib)
# libc functions reachable from kernel functions by direct calls (through libc only)
calls = {f: {c for (a, op, ops) in ins for c in [callee(op, ops)] if c and c != f and c in funcs}
         for f, ins in funcs.items()}
users = collections.defaultdict(set)		# nr -> {"kernelfn" or "kernelfn->libcfn"}
reached_lib = {}
for f in funcs:
    if is_lib(f):
        continue
    for n in sites.get(f, ()):
        users[n].add(f)
    stack = [c for c in calls[f] if is_lib(c)]
    seen = set(stack)
    while stack:
        g = stack.pop()
        reached_lib.setdefault(g, f)
        for n in sites.get(g, ()):
            users[n].add('%s->%s' % (f, g))
        for c in calls[g]:
            if is_lib(c) and c not in seen:
                seen.add(c)
                stack.append(c)
unresolved = [(f, why) for (f, why) in unresolved if not is_lib(f) or f in reached_lib]
sfuncs = load(T + '/stub.dis')
ssites, _, sunres = analyse(sfuncs, lambda f: False)
for f, ns in ssites.items():
    for n in ns:
        users[n].add('stub_exe:' + f)
unresolved += [('stub_exe:' + f, why) for (f, why) in sunres]

def fn_of(u):					# the kernel-side function a user entry names
    return u.split('->')[0]
bad = waived = 0
print('host syscalls the UML binary can make: %d numbers over %d (function, call path) pairs; '
      'number-in-argument wrappers: %s' % (len(users), sum(len(v) for v in users.values()),
                                           ', '.join(sorted(wrappers)) or 'none'))
for n in sorted(users):
    name = nr2name.get(n, '#%d' % n)
    us = sorted(users[n])
    if name in allowed:
        if VERBOSE == '1':
            print('  ok      %-24s %s' % (name, ', '.join(us[:6]) + (' ...' if len(us) > 6 else '')))
        continue
    left = [u for u in us if (name, fn_of(u)) not in waive and (name, '*') not in waive]
    for u in us:
        if u not in left:
            why = waive.get((name, fn_of(u))) or waive.get((name, '*'))
            print('  waived  %-24s %s: %s' % (name, u, why))
            waived += 1
    for u in left:
        print('  BLOCKED %-24s %s' % (name, u))
        bad += 1
for f, why in unresolved:
    key = [k for k in waive if k[0] == '?' and k[1] == f.split('->')[0]]
    if key:
        print('  waived  %-24s %s: %s (%s)' % ('?', f, why, waive[key[0]]))
        waived += 1
    else:
        print('  UNKNOWN %-24s %s: %s' % ('?', f, why))
        bad += 1
print('%s: %d not allowed or unknown, %d waived' % ('FAIL' if bad else 'ok', bad, waived))
sys.exit(1 if bad else 0)
PY
