#!/usr/bin/env python3
"""把镜像里的 bpf 对象要用的 map、程序类型（带挂载点）、helper 列出来，和内核能力自测（../vinit/kcheck.c）的表比。
少了，或者表里那一行没包含要它的版本，退出 1；哪个 API=… 一个 bpf 对象都没找到，退出 2，免得路径写错了还以为都有。

用法：need-scan.py ../vinit/kcheck_table.h <内核源码>/include/uapi/linux/bpf.h API=文件或通配 ... [--gen]
例：need-scan.py … '35=/tmp/a15/**/*.o' '37=/tmp/a17/**/*.o' '37=/tmp/a17/**/*.bpf'
对象要先从镜像里取出来（/system/etc/bpf，网络那几个在 tethering APEX 里）。加了新系统就跑一遍。
--gen 打出 kcheck_fn.h 的内容；只含给了的那几版，已有的版本范围要自己并进去。
"""
import collections, glob, os, re, struct, sys
# 段名第一截 → (helper 那几行用的类型简称, 程序类型, 挂载点)；名字照 kcheck.c 里的写，不带前缀
# 跟踪点只查类型，不查挂在哪个事件上：我们的内核有没有那个事件要自己看，表里只单独试了 sched_switch 和 gpu_mem_total
SEC = {'ingress': ('SK', 'SK', 'INET_INGRESS'), 'egress': ('SK', 'SK', 'INET_EGRESS'), 'cgroupsock': ('SO', 'SO', 'INET_SOCK_CREATE'), 'cgroupsockrelease': ('SO', 'SO', 'INET_SOCK_RELEASE'),
       'bind4': ('SA', 'SA', 'INET4_BIND'), 'bind6': ('SA', 'SA', 'INET6_BIND'), 'connect4': ('SA', 'SA', 'INET4_CONNECT'), 'connect6': ('SA', 'SA', 'INET6_CONNECT'),
       'sendmsg4': ('SA', 'SA', 'UDP4_SENDMSG'), 'sendmsg6': ('SA', 'SA', 'UDP6_SENDMSG'), 'recvmsg4': ('SA', 'SA', 'UDP4_RECVMSG'), 'recvmsg6': ('SA', 'SA', 'UDP6_RECVMSG'),
       'getsockopt': ('OPT', 'OPT', 'GETSOCKOPT'), 'setsockopt': ('OPT', 'OPT', 'SETSOCKOPT'), 'sockops': ('OPS', 'SOCK_OPS', 'SOCK_OPS'),
       'schedcls': ('CLS', 'CLS', '0'), 'schedact': ('ACT', 'SCHED_ACT', '0'), 'skfilter': ('SF', 'SOCKET_FILTER', '0'), 'xdp': ('XDP', 'XDP', 'XDP'),
       'tracepoint': ('TP', 'TRACEPOINT', '0'), 'tp': ('TP', 'TRACEPOINT', '0'), 'uprobe': ('KP', 'KPROBE', '0'), 'kprobe': ('KP', 'KPROBE', '0'), 'raw_tp': ('RTP', 'RAW_TRACEPOINT', '0'),
       'tp_btf': ('TRC', 'TRACING', 'TRACE_RAW_TP'), 'iter': ('TRC', 'TRACING', 'TRACE_ITER'), 'syscall': ('SYS', 'SYSCALL', '0'), 'fuse': ('FUSE', 'FUSE', '0')}
BLIND = ('FUSE', 'TRC')  # 这两类的 helper 没法单独试：fuse 的类型主线没有，tp_btf / iter 要先指明内核函数。类型本身有检查，helper 只列出来
def sec(name):
    a = re.split(r'[/$]', name)
    if a[0] == 'cgroupskb': a = [a[1].split('_')[0]] if len(a) > 1 else a  # cgroupskb/egress/stats、cgroupskb/egress_stats
    return SEC.get(a[0])
MAPS = "UNSPEC HASH ARRAY PROG_ARRAY PERF_EVENT_ARRAY PERCPU_HASH PERCPU_ARRAY STACK_TRACE CGROUP_ARRAY LRU_HASH LRU_PERCPU_HASH LPM_TRIE ARRAY_OF_MAPS HASH_OF_MAPS DEVMAP SOCKMAP CPUMAP XSKMAP SOCKHASH CGROUP_STORAGE REUSEPORT PERCPU_CGROUP_STORAGE QUEUE STACK SK_STORAGE DEVMAP_HASH STRUCT_OPS RINGBUF".split()
HELP = {int(m[2]): m[1] for m in re.finditer(r'FN\((\w+), (\d+), ##ctx\)', open(sys.argv[2]).read())}
checks = open(sys.argv[1]).read()
fn = os.path.join(os.path.dirname(sys.argv[1]), 'kcheck_fn.h')
if os.path.exists(fn): checks += open(fn).read()
have = {}  # 和 need 一样的键 → 那一行的版本范围
short = lambda x: re.sub(r'^BPF_(PROG_TYPE_|CGROUP_)?', '', x)
for m in re.finditer(r'^ *\{"([^"]+)", (?:ANY|(\d+), (\d+)), [012], (.*)', checks, re.M):
    row, ids = m[4], m[1].split('.')
    if p := re.search(r'PT\((\w+), (\w+)\)', row): k = ('prog', short(p[1]), short(p[2]))
    elif p := re.search(r't_map, BPF_MAP_TYPE_(\w+)', row): k = ('map', p[1])
    elif row.startswith('t_sk_map'): k = ('map', 'SK_STORAGE')
    elif m[1] == 'bpf.prog.fuse': k = ('prog', 'FUSE', '0')
    elif m[1].startswith('bpf.fn.'): k = ('fn', ids[2].upper(), ids[3])
    else: continue
    have[k] = (int(m[2] or 29), int(m[3] or 99))
need = collections.defaultdict(set)
NET = re.compile(r'(netd|clatd|offload|dscp\w*|block|test)\b')
netd = set()  # 网络那几个对象要的：装不上 bpfloader 就失败。平台的只是统计
for a in sys.argv[3:]:
    if a == '--gen': continue
    api, g = a.split('=')
    objs = 0
    for p in glob.glob(g, recursive=True):
        b = open(p, 'rb').read()
        if b[:4] != b'\x7fELF' or struct.unpack_from('<H', b, 18)[0] != 247 or '@funcs' in p: continue  # 247 = bpf
        objs += 1
        off = struct.unpack_from('<Q', b, 40)[0]; es, n, si = struct.unpack_from('<HHH', b, 58)
        sh = [struct.unpack_from('<IIQQQQIIQQ', b, off + i * es) for i in range(n)]
        st = b[sh[si][4]:sh[si][4] + sh[si][5]]
        nm = lambda o: st[o:st.find(b'\0', o)].decode()
        sym = next(s for s in sh if s[1] == 2)
        code = lambda s: s[1] == 1 and s[2] & 4 and s[5]
        kinds = sorted({t[0] for s in sh if code(s) and (t := sec(nm(s[0])))})
        for i, s in enumerate(sh):
            name = nm(s[0]); t = sec(name)
            if code(s):
                if t: need[('prog',) + t[1:]].add(int(api))
                elif name != '.text': need[('段', name, os.path.basename(p))].add(int(api))  # 不认识的段：不知道是什么程序，算没有检查
                for o in range(s[4], s[4] + s[5], 8):
                    op, r, _, imm = struct.unpack_from('<BBhi', b, o)
                    # .text 是同一个文件里各程序共用的子函数，每种都算
                    for t0 in ([t[0]] if t else kinds if name == '.text' else []) if op == 0x85 and r >> 4 == 0 else []:
                        k = ('fn', t0, HELP.get(imm, str(imm)))
                        need[k].add(int(api))
                        if t0 not in ('TP', 'KP', 'XDP', 'RTP', 'SYS') and NET.match(os.path.basename(p)): netd.add(k)
            if name in ('.android_maps', 'maps'):
                for j in range(sym[5] // 24):
                    _, info, _, shn, val, _ = struct.unpack_from('<IBBHQQ', b, sym[4] + j * 24)
                    if shn == i and info & 15 == 1: need[('map', MAPS[struct.unpack_from('<I', b, s[4] + val)[0]])].add(int(api))
    if not objs: print('没找到 bpf 对象：' + a, file=sys.stderr); sys.exit(2)
TYPE = {'SK': 'SK, 0', 'SO': 'SO, BPF_CGROUP_INET_SOCK_CREATE', 'SA': 'SA, BPF_CGROUP_INET4_CONNECT', 'OPT': 'OPT, BPF_CGROUP_GETSOCKOPT', 'CLS': 'CLS, 0', 'ACT': 'BPF_PROG_TYPE_SCHED_ACT, 0',
        'SF': 'BPF_PROG_TYPE_SOCKET_FILTER, 0', 'XDP': 'BPF_PROG_TYPE_XDP, BPF_XDP', 'OPS': 'BPF_PROG_TYPE_SOCK_OPS, BPF_CGROUP_SOCK_OPS', 'TP': 'BPF_PROG_TYPE_TRACEPOINT, 0', 'KP': 'BPF_PROG_TYPE_KPROBE, 0',
        'RTP': 'BPF_PROG_TYPE_RAW_TRACEPOINT, 0', 'SYS': 'BPF_PROG_TYPE_SYSCALL, 0'}
if '--gen' in sys.argv:
    out = {False: [], True: []}  # True：跟踪类的，还没在手机上跑过，表里要放到最后
    for k, v in sorted(need.items()):
        if k[0] == 'fn' and k[1] in TYPE:
            # 1 = 开机必需，0 = 只少功能，2 = 有意不做：kprobe 这一类程序不做，它的 helper 也就不算缺
            kind, zh = (2, 'kprobe 类的程序才用，见 bpf.prog.kprobe') if k[1] == 'KP' else (1, 'netd 的 bpf 程序要它') if k in netd else (0, '统计用的 bpf 程序要它')
            if k[2] == 'get_current_task_btf': zh += '，以后做（要内核的 BTF）'
            out[k[1] in ('TP', 'RTP')].append('    {"bpf.fn.%s.%s", %d, %d, %d, t_helper, H(%s, BPF_FUNC_%s), "%s"},' % (k[1].lower(), k[2], min(v), 99 if max(v) >= 36 else max(v), kind, TYPE[k[1]], k[2], zh))
    print('// need-scan.py --gen 打出来的。kcheck_table.h 包含两次：先是平时就有的，最后（KC_TRACE）是跟踪类的')
    print('#ifndef KC_TRACE', *out[False], '#else', *out[True], '#endif', sep='\n')
    sys.exit()
gap = blind = 0
for k, v in sorted(need.items()):
    if k[0] == 'fn' and k[1] in BLIND: blind += 1; print('没法单独查', *k, sorted(v)); continue
    lo, hi = have.get(k, (1, 0))
    miss = [a for a in sorted(v) if not lo <= a <= hi]
    if miss: gap += 1; print('没有检查', *k, miss)
print(f'需要 {len(need)} 项，没有检查的 {gap}' + (f'，没法单独查的 {blind}' if blind else '')); sys.exit(gap > 0)
