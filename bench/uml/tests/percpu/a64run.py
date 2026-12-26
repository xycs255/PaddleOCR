"""a64run.py <kernel tree> <out dir> <the compiler's bin> <pcp.c>: see check-percpu.sh"""
import os, random, re, subprocess, sys
K, O, NB, SRC = sys.argv[1:5]
MUT = {
 'no_retry':  ('pcp', '	"	cbnz	%w[again], 1b"					\\\n', '	""								\\\n'),
 'no_excl':   ('pcp', '	"	stxr" #sfx "	%w[again], %" #w "[new], %[ptr]\\n"	\\\n', '	"	str" #sfx "	%" #w "[new], %[ptr]\\n mov %w[again], #0\\n"	\\\n'),
 'wide':      ('pcp', '__UM_PCP_OP(w, h, name, 16, insn)', '__UM_PCP_OP(w,  , name, 16, insn)'),
 'or_is_add': ('pcp', '__UM_PCP_OPS(or, orr)', '__UM_PCP_OPS(or, add)'),
 'and_not':   ('pcp', '__UM_PCP_OPS(and, and)', '__UM_PCP_OPS(and, bic)'),
 'tp_kept':   ('cpu', '	asm volatile("mrs', '	asm("mrs'),
}
def cut(m):
    p = open(K + '/arch/arm64/um/asm/percpu.h').read(); c = open(K + '/arch/um/include/asm/curr_cpu.h').read()
    p = p[p.index('#define __UM_PCP_OP(w'):p.index('#undef __UM_PCP_OP\n')]
    c = c[c.index('extern __thread int'):c.index('#else\n#define um_curr_cpu()')]
    d = {'pcp': p, 'cpu': c}
    if m:
        k, a, b = MUT[m]; assert d[k].count(a) == 1, (m, d[k].count(a)); d[k] = d[k].replace(a, b)
    return d['pcp'] + d['cpu']
class Bad(Exception): pass
def funcs(m):
    d = O + '/' + (m or 'real'); os.makedirs(d, exist_ok=True); open(d + '/cut.inc', 'w').write(cut(m))
    subprocess.run([NB + '/clang', '--target=aarch64-linux-android30', '-O2', '-w', '-fno-emulated-tls', '-I', d, '-c', SRC, '-o', d + '/o'], check=True)
    f, code = None, {}
    for l in subprocess.run([NB + '/llvm-objdump', '-dr', '--no-show-raw-insn', d + '/o'], check=True, capture_output=True, text=True).stdout.splitlines():
        x = re.match(r'[0-9a-f]+ <(\w+)>:', l)
        if x: f = code[x[1]] = []; continue
        x = re.match(r'\s+([0-9a-f]+):\s+(\S+)\s*(.*)', l)
        if x and x[2].startswith('R_AARCH64'): f.append((None, x[2], x[3]))
        elif x: f.append((int(x[1], 16), x[2], re.sub(r'\s*(//|<).*', '', x[3])))
    return code
def run(code, mem, r0, r1, irq):
    """one function; irq(mem): what an interrupt does, before any instruction. mem: a bytearray, address 0x1000"""
    R = {i: random.getrandbits(64) for i in range(31)}; R[0], R[1] = r0, r1; mon = False
    ins = [c for c in code if c[0] is not None]; at = {c[0]: i for i, c in enumerate(ins)}; i = n = 0
    def g(o):
        o = o.strip(); return int(o[1:], 0) if o[0] == '#' else R[int(o[1:])] & ((1 << (32 if o[0] == 'w' else 64)) - 1)
    def s(o, v): R[int(o[1:])] = v & ((1 << (32 if o[0] == 'w' else 64)) - 1)
    while True:
        n += 1
        if n > 5000: raise Bad('it does not end')
        if irq(mem): mon = False
        a, op, args = ins[i]; A = [x.strip() for x in args.replace('[', '').replace(']', '').split(',')]; i += 1
        m = re.match(r'(ldxr|stxr|str)([bh]?)$', op)
        if m:
            reg, ptr = (A[1], A[2]) if m[1] == 'stxr' else (A[0], A[1])
            z = {'b': 1, 'h': 2}.get(m[2], 4 if reg[0] == 'w' else 8); w = g(ptr) - 0x1000
            if m[1] == 'ldxr': s(reg, int.from_bytes(mem[w:w + z], 'little')); mon = True
            elif m[1] == 'str' or mon: mem[w:w + z] = (g(reg) & ((1 << 8 * z) - 1)).to_bytes(z, 'little')
            if m[1] == 'stxr': s(A[0], 0 if mon else 1); mon = False
        elif op in ('add', 'and', 'orr', 'bic'):
            x, y = g(A[1]), g(A[2]); s(A[0], {'add': x + y, 'and': x & y, 'orr': x | y, 'bic': x & ~y}[op])
        elif op == 'mov': s(A[0], g(A[1]))
        elif op == 'cbnz':
            if g(A[0]): i = at[int(A[1], 16)]
        elif op == 'ret': return R[0]
        else: raise Bad('unknown: %s %s' % (op, args))
def check(m):
    c = funcs(m); random.seed(5); hit = 0
    f = {'add': lambda x, v: x + v, 'and': lambda x, v: x & v, 'or': lambda x, v: x | v}
    for name in f:
        for sz in (8, 16, 32, 64):
            M = (1 << sz) - 1; z = sz // 8
            for k in range(400):
                mem = bytearray(random.getrandbits(8) for _ in range(32)); was = bytes(mem); v = random.getrandbits(64) if k & 1 else random.choice((1, -1 % 2**64, 255, 1 << sz - 1)); o = 8 * random.randrange(1, 3) + random.randrange(8 // z) * z
                want = [int.from_bytes(mem[o:o + z], 'little')]; p = random.choice((0, .1, .4)); u = random.getrandbits(sz)
                def irq(b):
                    nonlocal hit
                    if random.random() >= p: return False
                    b[o:o + z] = (f[name](int.from_bytes(b[o:o + z], 'little'), u) & M).to_bytes(z, 'little'); want[0] = f[name](want[0], u) & M; hit += 1; return True
                r = run(c['%s_%d' % (name, sz)], mem, 0x1000 + o, v, irq); want = f[name](want[0], v) & M
                # interrupts after the store count as well, and/or/add do not mind the order
                if int.from_bytes(mem[o:o + z], 'little') != want: raise Bad('%s, %d bits: a change is lost, or wrong' % (name, sz))
                if p == 0 and r & M != want: raise Bad('%s, %d bits: returns something else' % (name, sz))
                mem[o:o + z] = was[o:o + z]
                if bytes(mem) != was: raise Bad('%s, %d bits: writes beside it' % (name, sz))
    t = c['twice']; b = [i for i, x in enumerate(t) if x[1] == 'bl'][0]; tp = [i for i, x in enumerate(t) if x[1] == 'mrs' and 'TPIDR_EL0' in x[2].upper()]
    if not (any(i < b for i in tp) and any(i > b for i in tp)): raise Bad('the thread pointer from before a switch is used after it')
    if sum('TLSLE' in x[1] for x in t) != 4: raise Bad('check-entry-tls.sh would not see it')
    return hit
hit = check('')
print('ok: add, and, or of 8 to 64 bits, %d interrupts between; the CPU is read again after a call' % hit)
for m in MUT:
    try: check(m)
    except Bad as e: print('noticed: %s: %s' % (m, e))
    else: sys.exit('BAD: %s not noticed' % m)
