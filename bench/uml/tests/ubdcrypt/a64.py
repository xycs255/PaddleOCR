#!/usr/bin/env python3
"""Runs the arm64 machine code of vmxts.o on this machine, one instruction at a time, on cases that OpenSSL answered.

It knows only the instructions that compilers made of vmxts.c so far and stops at any other. A register or a flag that a
call does not keep, d8-d15 above all, and a write outside of the buffers and the stack are errors too.

usage: a64.py <objdump of the linked code> <the same as a flat binary> <its address> <cases> [shared vectors]"""
import hashlib, re, sys

M32, M64, M128 = (1 << 32) - 1, (1 << 64) - 1, (1 << 128) - 1


def xt(a):
    return (a << 1) ^ (0x11b if a & 128 else 0)


def gf(a, b):
    r = 0
    while b:
        if b & 1:
            r ^= a
        b >>= 1
        a = xt(a)
    return r


SB, IS = [0] * 256, [0] * 256
for i in range(256):
    v = next((j for j in range(1, 256) if gf(i, j) == 1), 0)
    s = v
    for j in range(1, 5):
        s ^= ((v << j) | (v >> (8 - j))) & 255
    SB[i] = s ^ 0x63
    IS[s ^ 0x63] = i
MUL = {c: [gf(i, c) for i in range(256)] for c in (1, 2, 3, 9, 11, 13, 14)}


def b16(x):
    return x.to_bytes(16, 'little')


def num(b):
    return int.from_bytes(b, 'little')


def mixer(c):
    t = [[MUL[c[(j - i) % 4]] for j in range(4)] for i in range(4)]

    def f(x):
        a = b16(x)
        o = bytearray(16)
        for q in (0, 4, 8, 12):
            a0, a1, a2, a3 = a[q:q + 4]
            for i in range(4):
                u = t[i]
                o[q + i] = u[0][a0] ^ u[1][a1] ^ u[2][a2] ^ u[3][a3]
        return num(o)
    return f


mc, imc = mixer((2, 3, 1, 1)), mixer((14, 11, 13, 9))
SR = [(i + 4 * (i % 4)) % 16 for i in range(16)]


def aese(x):
    b = b16(x)
    return num(bytes([SB[b[p]] for p in SR]))


def aesd(x):
    b = b16(x)
    o = bytearray(16)
    for i, p in enumerate(SR):
        o[p] = IS[b[i]]
    return num(o)


class Cpu:
    STACK, BUF, SIZE = 0x90000, 0x40000, 0x100000

    def __init__(s, dis, flat, base):
        s.code, s.sym = {}, {}
        for l in open(dis):
            m = re.match(r'^([0-9a-f]+) <(.*)>:', l)
            if m:
                s.sym[m[2]] = int(m[1], 16)
            m = re.match(r'^\s*([0-9a-f]+):\s+(.*)$', l)
            if m:
                s.code[int(m[1], 16)] = s.parse(m[2].split('//')[0].strip())
        s.m = bytearray(s.SIZE)
        s.m[base:base + len(flat)] = flat
        s.rom = base + len(flat)
        s.used = set()

    @staticmethod
    def parse(t):
        op, _, r = t.partition('\t')
        r = r.strip()
        lab = re.search(r'0x([0-9a-f]+) <', r)
        return (op.strip(), r, int(lab[1], 16) if lab else None,
                [int(x) for x in re.findall(r'\bv(\d+)\.', r)], [x.strip() for x in r.split(',')], t)

    def rx(s, r):
        if r in ('xzr', 'wzr'):
            return 0
        i = 31 if r in ('sp', 'wsp') else 30 if r == 'lr' else int(r[1:])
        return s.x[i] & (M32 if r[0] == 'w' else M64)

    def wx(s, r, v):
        if r in ('xzr', 'wzr'):
            return
        i = 31 if r in ('sp', 'wsp') else 30 if r == 'lr' else int(r[1:])
        s.x[i] = v & (M32 if r[0] == 'w' else M64)

    def val(s, o):
        return int(o[1:], 0) if o[0] == '#' else s.rx(o)

    def op2(s, a):              # an operand with its shift or extension
        v = s.val(a[0])
        if len(a) > 1:
            k, n = (a[1].split() + ['#0'])[:2]
            n = int(n[1:], 0)
            w = 32 if a[0][0] == 'w' else 64
            if k == 'uxtw':
                v &= M32
            elif k == 'sxtw':
                v &= M32
                v -= (v >> 31) << 32
            elif k == 'lsr':
                return v >> n
            elif k == 'ror':
                return ((v >> n) | (v << (w - n))) & ((1 << w) - 1)
            elif k != 'lsl':
                raise Exception(a)
            v <<= n
        return v

    def flags(s, r, a, b):      # of a - b
        w = 32 if r[0] == 'w' else 64
        m = (1 << w) - 1
        a &= m
        b &= m
        d = (a - b) & m
        s.f = (d >> (w - 1), d == 0, a >= b, ((a ^ b) & (a ^ d)) >> (w - 1) & 1)
        return d

    def cond(s, c):
        n, z, c_, v = s.f
        return {'eq': z, 'ne': not z, 'mi': n, 'pl': not n, 'lt': n != v, 'ge': n == v, 'hi': c_ and not z,
                'ls': not (c_ and not z), 'lo': not c_, 'hs': c_, 'cc': not c_, 'cs': c_,
                'gt': not z and n == v, 'le': z or n != v}[c]

    def store(s, p, b):
        if not (s.STACK - 0x4000 <= p <= s.STACK - len(b) or s.BUF <= p <= s.STACK - 0x8000):
            raise Exception('writes %d bytes to %#x' % (len(b), p))
        s.m[p:p + len(b)] = b

    def call(s, fn, *args):
        """AAPCS64: x19-x29, sp and the low halves of v8-v15 come back as they were"""
        mark = [0x1111000000000000 * (i % 15 + 1) + i for i in range(32)]
        s.x = list(mark)
        s.x[31] = s.STACK
        s.x[30] = 0xfffff0
        s.v = [(0xabcd << 100) | 0x1111 * (i + 1) for i in range(32)]
        vm = list(s.v)
        s.f = (0, 0, 0, 0)
        for i, a in enumerate(args):
            s.x[i] = a & M64
        pc = s.sym[fn]
        n = 0
        while pc != 0xfffff0:
            n += 1
            nx = s.step(pc)
            pc = pc + 4 if nx is None else nx
        if any(s.x[i] != mark[i] for i in range(19, 30)) or s.x[31] != s.STACK:
            raise Exception(fn + ' does not keep x19-x29 or sp')
        if any((s.v[i] ^ vm[i]) & M64 for i in range(8, 16)):
            raise Exception(fn + ' does not keep d8-d15')
        return n

    def libc(s, name):          # what vmxts.c wants of it
        d, a, n = s.x[0], s.x[1], s.x[2]
        if name == 'memcpy':
            s.store(d, bytes(s.m[a:a + n]))
        elif name == 'memset':
            s.store(d, bytes([a & 255]) * n)
        else:
            s.x[0] = s.hwcap
        for i in list(range(1, 19)):    # a call may leave anything there
            s.x[i] = 0xbad0bad0bad0 + i
        for i in list(range(0, 8)) + list(range(16, 32)):
            s.v[i] = (0xbad << 90) + i
        for i in range(8, 16):
            s.v[i] = (s.v[i] & M64) | (0xbad << 80)
        s.f = (1, 0, 1, 1)
        return s.x[30]

    def step(s, pc):
        op, r, lab, vv, a, text = s.code[pc]
        s.used.add(op)
        if op == 'udf':
            name = next(k for k in ('memcpy', 'memset', 'getauxval') if s.sym.get(k) == pc)
            return s.libc(name)
        if op in ('ld1', 'st1'):
            regs, rest = r.split('}')
            if '.16b' not in regs:
                raise Exception(text)
            p = s.rx(re.search(r'\[(\w+)\]', rest)[1])
            n = [int(x) for x in re.findall(r'v(\d+)', regs)]
            for i, q in enumerate(n):
                if op == 'ld1':
                    s.v[q] = num(s.m[p + 16 * i:p + 16 * i + 16])
                else:
                    s.store(p + 16 * i, b16(s.v[q]))
            m = re.search(r'\], #(0x[0-9a-f]+|\d+)', rest)
            if m:
                s.wx(re.search(r'\[(\w+)\]', rest)[1], p + int(m[1], 0))
            elif rest.split(']')[1].strip():
                raise Exception(text)
            return None
        if op == 'ld1r' and '.4s' in r and r.endswith(']'):
            s.v[vv[0]] = num(s.m[(p := s.rx(r.split('[')[1][:-1])):p + 4]) * 0x00000001000000010000000100000001
            return None
        if op in ('ldp', 'stp', 'ldr', 'str', 'ldur', 'stur', 'ldrb', 'strb'):
            regs, mem = r.split('[', 1)
            regs = [x.strip() for x in regs.split(',') if x.strip()]
            inner, _, post = mem.partition(']')
            ad = [x.strip() for x in inner.split(',')]
            p = s.rx(ad[0])
            off = s.op2(ad[1:]) if len(ad) > 1 else 0
            at = (p + off) & M64
            if post.startswith('!'):
                s.wx(ad[0], at)
            elif post.strip(', '):
                s.wx(ad[0], p + int(post.strip(', ')[1:], 0))
            for q in regs:
                z = 1 if op.endswith('b') else {'q': 16, 'd': 8, 'x': 8, 'w': 4, 's': 4}[q[0]] if q != 'lr' else 8
                if op.startswith('ld'):
                    v = num(s.m[at:at + z])
                    if q[0] in 'qds':
                        s.v[int(q[1:])] = v
                    else:
                        s.wx(q, v)
                else:
                    v = s.v[int(q[1:])] if q[0] in 'qd' or (q[0] == 's' and q != 'sp') else s.rx(q)
                    s.store(at, (v & ((1 << 8 * z) - 1)).to_bytes(z, 'little'))
                at += z
            return None
        if op == 'bl':
            s.x[30] = pc + 4
            return lab
        if op == 'b':
            return lab
        if op == 'ret':
            return s.x[30]
        if op in ('cbz', 'cbnz'):
            return lab if (s.rx(a[0]) == 0) == (op == 'cbz') else None
        if op in ('tbz', 'tbnz'):
            return lab if ((s.rx(a[0]) >> int(a[1][1:], 0)) & 1 == 0) == (op == 'tbz') else None
        if op.startswith('b.'):
            return lab if s.cond(op[2:]) else None
        if vv or op in ('fmov', 'movi'):
            return s.vector(op, r, vv, a, text)
        if op in ('adrp', 'adr'):
            s.wx(a[0], lab)
        elif op == 'nop' or op.startswith('bti') or op == 'hint':
            pass
        elif op in ('csel', 'csinc', 'csinv', 'csneg'):
            v = s.rx(a[1])
            if not s.cond(a[3]):
                v = s.rx(a[2])
                v = {'csel': v, 'csinc': v + 1, 'csinv': ~v, 'csneg': -v}[op]
            s.wx(a[0], v)
        elif op in ('cset', 'csetm'):
            s.wx(a[0], (1 if op == 'cset' else -1) if s.cond(a[1]) else 0)
        elif op == 'cinc':
            s.wx(a[0], s.rx(a[1]) + (1 if s.cond(a[2]) else 0))
        elif op == 'ccmp':
            if s.cond(a[3]):
                s.flags(a[0], s.rx(a[0]), s.val(a[1]))
            else:
                n = int(a[2][1:], 0)
                s.f = (n >> 3 & 1, n >> 2 & 1, n >> 1 & 1, n & 1)
        elif op in ('tst', 'ands'):
            o = a if op == 'tst' else a[1:]
            d = s.rx(o[0]) & s.op2(o[1:])
            s.f = (d >> (31 if o[0][0] == 'w' else 63), d == 0, 0, 0)
            if op == 'ands':
                s.wx(a[0], d)
        elif op == 'cmp':
            s.flags(a[0], s.rx(a[0]), s.op2(a[1:]))
        elif op == 'cmn':
            w = 32 if a[0][0] == 'w' else 64
            p, q = s.rx(a[0]), s.op2(a[1:]) & ((1 << w) - 1)
            d = (p + q) & ((1 << w) - 1)
            s.f = (d >> (w - 1), d == 0, p + q >> w, (~(p ^ q) & (p ^ d)) >> (w - 1) & 1)
        elif op in ('mov', 'movz'):
            s.wx(a[0], s.op2(a[1:]))
        elif op == 'movk':
            n = int(a[2].split('#')[1], 0) if len(a) > 2 else 0
            s.wx(a[0], s.rx(a[0]) & ~(0xffff << n) | s.val(a[1]) << n)
        elif op == 'mvn':
            s.wx(a[0], ~s.op2(a[1:]))
        elif op == 'neg':
            s.wx(a[0], -s.op2(a[1:]))
        elif op in ('add', 'sub', 'subs', 'and', 'orr', 'eor', 'bic'):
            p, q = s.rx(a[1]), s.op2(a[2:])
            if op == 'subs':
                s.wx(a[0], s.flags(a[0], p, q))
            else:
                s.wx(a[0], {'add': p + q, 'sub': p - q, 'and': p & q, 'orr': p | q, 'eor': p ^ q, 'bic': p & ~q}[op])
        elif op in ('lsl', 'lsr', 'asr', 'ror'):
            w = 32 if a[0][0] == 'w' else 64
            v, n = s.rx(a[1]), s.val(a[2]) % w
            if op == 'asr':
                v -= (v >> (w - 1)) << w
            s.wx(a[0], {'lsl': v << n, 'lsr': v >> n, 'asr': v >> n, 'ror': (v >> n) | (v << (w - n))}[op])
        elif op == 'extr':
            w = 32 if a[0][0] == 'w' else 64
            s.wx(a[0], (s.rx(a[1]) << w | s.rx(a[2])) >> int(a[3][1:], 0))
        elif op in ('ubfx', 'ubfiz', 'bfi', 'bfxil', 'sbfx', 'sbfiz'):
            v, l, n = s.rx(a[1]), int(a[2][1:], 0), int(a[3][1:], 0)
            m = (1 << n) - 1
            if op in ('sbfx', 'sbfiz'):
                v = v >> l & m if op == 'sbfx' else v & m
                v -= (v >> (n - 1)) << n
                s.wx(a[0], v if op == 'sbfx' else v << l)
            else:
                s.wx(a[0], {'ubfx': v >> l & m, 'ubfiz': (v & m) << l, 'bfi': s.rx(a[0]) & ~(m << l) | (v & m) << l,
                            'bfxil': s.rx(a[0]) & ~m | v >> l & m}[op])
        elif op == 'sxtw':
            v = s.rx(a[1]) & M32
            s.wx(a[0], v - ((v >> 31) << 32))
        elif op in ('madd', 'msub'):
            v = s.rx(a[1]) * s.rx(a[2])
            s.wx(a[0], s.rx(a[3]) + (v if op == 'madd' else -v))
        elif op in ('mul', 'umull'):
            s.wx(a[0], s.rx(a[1]) * s.rx(a[2]))
        else:
            raise Exception('not known: %#x %s' % (pc, text))
        return None

    def vector(s, op, r, vv, a, text):
        x = s.v
        d = vv[0] if vv else int(a[0][1:])
        if op in ('aese', 'aesd'):
            x[d] = (aese if op == 'aese' else aesd)(x[d] ^ x[vv[1]])
        elif op == 'aesmc':
            x[d] = mc(x[vv[1]])
        elif op == 'aesimc':
            x[d] = imc(x[vv[1]])
        elif op == 'eor' and '.16b' in a[0]:
            x[d] = x[vv[1]] ^ x[vv[2]]
        elif op == 'orr' and '.16b' in a[0]:
            x[d] = x[vv[1]] | x[vv[2]]
        elif op == 'orr' and '.8b' in a[0]:
            x[d] = (x[vv[1]] | x[vv[2]]) & M64
        elif op == 'and' and '.16b' in a[0]:
            x[d] = x[vv[1]] & x[vv[2]]
        elif op == 'mov' and '.16b' in a[0]:
            x[d] = x[vv[1]]
        elif op in ('mov', 'ins') and re.match(r'v\d+\.d\[', a[0]) and a[1][0] == 'x':
            n = 64 * int(re.search(r'\[(\d)\]', a[0])[1])
            x[d] = x[d] & ~(M64 << n) | s.rx(a[1]) << n
        elif op in ('mov', 'fmov', 'umov') and a[0][0] in 'wx' and '.' in a[1]:
            w, n = re.search(r'\.([sd])\[(\d)\]', a[1]).groups()
            w = 32 if w == 's' else 64
            s.wx(a[0], x[vv[0]] >> (w * int(n)) & ((1 << w) - 1))
        elif op == 'fmov' and a[0][0] in 'wx' and a[1][0] in 'sd':
            s.wx(a[0], x[int(a[1][1:])] & (M64 if a[1][0] == 'd' else M32))
        elif op == 'fmov' and a[0][0] in 'sd' and a[1][0] in 'wx':
            x[int(a[0][1:])] = s.rx(a[1])
        elif op == 'dup' and '.4s' in a[0] and '.s[' in a[1]:
            x[d] = (x[vv[1]] >> 32 * int(a[1][-2]) & M32) * 0x00000001000000010000000100000001
        elif op == 'dup' and '.4s' in a[0]:
            x[d] = (s.rx(a[1]) & M32) * 0x00000001000000010000000100000001
        elif op == 'dup' and '.2d' in a[0] and a[1][0] == 'x':
            x[d] = s.rx(a[1]) * ((1 << 64) | 1)
        elif op == 'movi' and s_int(a[1]) == 0:
            x[d] = 0
        elif op == 'movi' and '.2s' in a[0]:
            i = s_int(a[1])
            x[d] = i | i << 32
        elif op == 'add' and '.2d' in a[0]:
            p, q = x[vv[1]], x[vv[2]]
            x[d] = (p + q & M64) | ((p >> 64) + (q >> 64) & M64) << 64
        elif op == 'shl' and '.2d' in a[0]:
            p, n = x[vv[1]], s_int(a[2])
            x[d] = (p << n & M64) | ((p >> 64) << n & M64) << 64
        elif (op == 'cmlt' and '.2d' in a[0] and s_int(a[2]) == 0) or (op == 'sshr' and '.2d' in a[0] and s_int(a[2]) == 63):
            p = x[vv[1]]
            x[d] = (M64 if p >> 63 & 1 else 0) | (M64 << 64 if p >> 127 else 0)
        elif op == 'ext' and '.16b' in a[0]:
            x[d] = (x[vv[2]] << 128 | x[vv[1]]) >> (8 * s_int(a[3])) & M128
        else:
            raise Exception('not known: ' + text)
        return None


def s_int(o):
    return int(o[1:], 0)


def main():
    dis, flat, base, cases = sys.argv[1:5]
    c = Cpu(dis, open(flat, 'rb').read(), int(base, 0))
    B = c.BUF
    KEY, EXP, SRC, DST = B + 0x100, B + 0x200, B + 0x1001, B + 0x8003      # nothing of the data is aligned
    n = bad = 0

    def buf(p, l):
        return bytes(c.m[p:p + l])

    def check(what, got, want):
        nonlocal n, bad
        n += 1
        if got != want:
            bad += 1
            print('FAIL', what)

    for c.hwcap, want in ((0, 0), (0x8, 1), (M64 & ~8, 0), (0xff, 1)):
        c.call('vmx_usable')
        check('vmx_usable(%#x)' % c.hwcap, c.x[0] & M32, want)
    steps = 0
    for i, l in enumerate(open(cases)):
        enc, off, key, chk, p, w = l.split()
        off = int(off)
        key, chk, p, w = map(bytes.fromhex, (key, chk, p, w))
        c.m[KEY:KEY + 64] = key
        c.call('vmx_setkey', EXP, KEY)
        c.call('vmx_check', EXP, DST)
        check('check value %d' % i, buf(DST, 16), chk)
        for dec in (0, 1):
            src, want = (w, p) if dec else (p, w)
            if not dec and enc == '0':
                continue
            for dst in (DST, SRC):
                for e in (SRC, DST):
                    c.m[e - 16:e + len(p) + 16] = b'\xee' * (len(p) + 32)
                c.m[SRC:SRC + len(p)] = src
                steps += c.call('vmx_crypt', EXP, dst, SRC, len(p), off, dec)
                check('case %d dec %d%s' % (i, dec, ' in place' if dst == SRC else ''), buf(dst, len(p)), want)
                check('case %d: beside it' % i, buf(dst - 16, 16) + buf(dst + len(p), 16), b'\xee' * 32)
    if len(sys.argv) > 5:
        for l in open(sys.argv[5]):
            t = l.split()
            if t[0] == 'data':
                key, off, ln, s, h = bytes.fromhex(t[1]), int(t[2]), int(t[3]), int(t[4]), t[5]
                c.m[KEY:KEY + 64] = key
                c.call('vmx_setkey', EXP, KEY)
                c.m[SRC:SRC + ln] = bytes((s + i * 131 + (i >> 8) * 7 + (i >> 12) * 29) & 255 for i in range(ln))
                c.call('vmx_crypt', EXP, SRC, SRC, ln, off, 0)
                check('shared vector ' + t[2], hashlib.sha256(buf(SRC, ln)).hexdigest(), h)
            elif t[0] == 'check':
                c.m[KEY:KEY + 64] = bytes.fromhex(t[1])
                c.call('vmx_setkey', EXP, KEY)
                c.call('vmx_check', EXP, DST)
                check('shared check value', buf(DST, 16).hex(), t[2])
    c.m[DST:DST + 64] = b'\xaa' * 64
    c.call('vmx_wipe', DST, 48)
    check('vmx_wipe', buf(DST, 64), bytes(48) + b'\xaa' * 16)
    print('arm64 code: %d checks, %d wrong; %d instructions in vmx_crypt; kinds used: %d' % (n, bad, steps, len(c.used)))
    return 1 if bad else 0


if __name__ == '__main__':
    sys.exit(main())
