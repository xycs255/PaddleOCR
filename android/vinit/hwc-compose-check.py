#!/usr/bin/env python3
"""hwc3 的主机合成、视频、交栅栏补丁（vinit.c 的 HWC_COMPOSE、HWC_VIDEO、HWC_PASS）：把打好的副本反汇编，用一个只认得这几条指令的小解释器真的跑一遍改过的函数，
和直接写的答案比。写错一个字开机时 hwc3 就反复崩，所以不只看字节。不需要虚拟机。由 vintf-test.sh 调。

用法：hwc-compose-check.py <llvm-objdump> <原来的 hwc3> <打好的 hwc3> [这一份里另外打了哪几样：every video pass]
"""
import itertools, random, re, struct, subprocess, sys, tempfile

HOLE, PAGE = 0x4A360, 0x4B000  # 代码段的结尾，和它那一页的结尾：中间的零会一起映射成可执行，新函数放在这里


def dis(f):
    d = bytearray(open(f, "rb").read())
    off, n = struct.unpack_from("<Q", d, 40)[0], struct.unpack_from("<H", d, 60)[0]
    ph = [struct.unpack_from("<2I6Q", d, 64 + 56 * i) for i in range(struct.unpack_from("<H", d, 56)[0])]
    assert [(p[1], p[2], p[2] + p[5], p[2] + p[6]) for p in ph if p[0] == 1 and p[3] == 0x20000] == [(5, 0x20000, HOLE, HOLE)], "代码段"
    assert not any(p[0] == 1 and HOLE <= p[2] < PAGE for p in ph)
    for i in range(n):  # 让最后一节（.plt）盖住那一页的剩余，好一起反汇编
        at = off + 64 * i
        a, _, size = struct.unpack_from("<3Q", d, at + 16)
        if a + size == HOLE: struct.pack_into("<Q", d, at + 32, PAGE - a)
    with tempfile.NamedTemporaryFile() as t:
        t.write(d), t.flush()
        o = subprocess.run([sys.argv[1], "-d", "-z", "--no-show-raw-insn", t.name], capture_output=True, text=True, check=True).stdout
    return {int(m[1], 16): re.sub(r"\s+", " ", re.sub(r"\s*(//|<).*", "", m[2])).strip()
            for l in o.splitlines() if (m := re.match(r"\s*([0-9a-f]+):\s+(.*)", l))}


old, new = dis(sys.argv[2]), dis(sys.argv[3])
WITH = set(sys.argv[4:])
assert max(old) == PAGE - 4 and all(old[k] == "udf #0x0" for k in old if k >= HOLE), "那一页的剩余不是零"
M32, M64 = 0xFFFFFFFF, (1 << 64) - 1
LOCK, UNLOCK, DUP, SYNC_WAIT = 0x49B30, 0x49B40, 0x495E0, 0x49C30
CANARY = 0x1122334455667788


class Cpu:
    def __init__(self, code, regs):
        self.code, self.mem, self.log = code, {}, []
        self.x = {i: 0xDEAD0000 + i for i in range(31)}
        self.x.update(regs)
        self.v = {i: bytes([0xA0 + i]) * 16 for i in range(32)}
        self.sp = 0x7FFF0000

    def rd(self, a, n): return bytes(self.mem[a + i] for i in range(n))  # 没写过的地方 KeyError：读歪了

    def wr(self, a, b):
        for i, c in enumerate(b): self.mem[a + i] = c

    def r(self, n):
        if n in ("xzr", "wzr"): return 0
        if n == "sp": return self.sp
        v = self.x[29 if n == "x29" else int(n[1:])]
        return v & M32 if n[0] == "w" else v

    def w(self, n, v):
        if n == "sp": self.sp = v
        else: self.x[int(n[1:])] = v & (M32 if n[0] == "w" else M64)

    def imm(self, s): return int(s.lstrip("#"), 0)

    def val(self, s): return self.imm(s) if s[0] == "#" else self.r(s)

    def load(self, n, a):
        k = {"q": 16, "x": 8, "w": 4}[n[0]]
        if n[0] == "q": self.v[int(n[1:])] = self.rd(a, 16)
        else: self.w(n, int.from_bytes(self.rd(a, k), "little"))
        return k

    def store(self, n, a):
        k = {"q": 16, "x": 8, "w": 4}[n[0]]
        self.wr(a, self.v[int(n[1:])] if n[0] == "q" else self.r(n).to_bytes(k, "little"))
        return k

    def run(self, pc, end=0xE0D):
        self.x[30] = end
        cond = lambda: {"eq": self.z, "ne": not self.z, "ls": not self.c or self.z, "hi": self.c and not self.z, "hs": self.c, "lo": not self.c}
        for _ in range(500):
            if pc == end: return
            i, nxt = self.code[pc], pc + 4
            op, _, rest = i.partition(" ")
            a = [p.strip() for p in re.split(r",\s*(?![^\[]*\])", rest)] if rest else []
            if m := re.search(r"\[(\w+)(?:, #(-?0x[0-9a-f]+|-?\d+))?\](!)?", rest):
                at = self.r(m[1]) + (0 if m[3] else int(m[2] or "0", 0))
                if m[3]: self.sp = at = self.r(m[1]) + int(m[2], 0); assert m[1] == "sp"
            lanes = lambda n: struct.unpack("<4f", self.v[int(n[1:].split(".")[0])])
            vec = lambda n: self.v[int(re.match(r"v(\d+)", n)[1])]
            if op in ("nop",): pass
            elif op in ("ldr", "ldur"): self.load(a[0], at)
            elif op in ("str", "stur"): self.store(a[0], at)
            elif op == "ldp":
                k = self.load(a[0], at); self.load(a[1], at + k)
                if len(a) == 4: self.sp += self.imm(a[3])
            elif op == "stp": k = self.store(a[0], at); self.store(a[1], at + k)
            elif op == "ldrb": self.w(a[0], self.rd(at, 1)[0])
            elif op == "strb": self.wr(at, bytes([self.r(a[0]) & 255]))
            elif op in ("mov", "add", "sub", "bic", "eor", "orr", "lsr"):
                p = [self.val(s) for s in a[1:]]
                if op == "sub" and len(p) == 2: p[1] = p[1]
                self.w(a[0], {"mov": lambda: p[0], "add": lambda: p[0] + p[1], "sub": lambda: p[0] - p[1], "bic": lambda: p[0] & ~p[1],
                              "eor": lambda: p[0] ^ p[1], "orr": lambda: p[0] | p[1], "lsr": lambda: p[0] >> p[1]}[op]())
            elif op == "cmp": x, y = self.val(a[0]), self.val(a[1]); self.z, self.c = x == y, x >= y
            elif op == "ccmp":
                if cond()[a[3]]: x, y = self.val(a[0]), self.val(a[1]); self.z, self.c = x == y, x >= y
                else: f = self.imm(a[2]); self.z, self.c = bool(f & 4), bool(f & 2)
            elif op == "ubfx": self.w(a[0], self.r(a[1]) >> self.imm(a[2]) & (1 << self.imm(a[3])) - 1)
            elif op == "tst": self.z, self.c = self.val(a[0]) & self.val(a[1]) == 0, False
            elif op in ("cbz", "cbnz"): nxt = self.imm(a[1]) if (self.r(a[0]) == 0) == (op == "cbz") else nxt
            elif op == "svc": self.log.append(("svc", self.x[8] & M32, self.x[0] & M32, self.x[1] & M32)); self.x[0] = self.answer & M64
            elif op == "csinc": self.w(a[0], self.r(a[1]) if cond()[a[3]] else self.r(a[2]) + 1)
            elif op == "fmov" and a[0][0] == "s": self.v[int(a[0][1:])] = struct.pack("<f", float(a[1][1:])) + bytes(12)
            elif op == "fmov": self.w(a[0], int.from_bytes(self.v[int(a[1][1:])][:4], "little"))
            elif op == "movi": self.v[int(re.match(r"v(\d+)", a[0])[1])] = bytes(16); assert set(a[1]) <= set("#0x")
            elif op == "ext": self.v[int(re.match(r"v(\d+)", a[0])[1])] = (vec(a[1]) + vec(a[2]))[self.imm(a[3]):][:16]
            elif op == "fcmeq":
                self.v[int(re.match(r"v(\d+)", a[0])[1])] = b"".join(b"\xff" * 4 if p == q else bytes(4) for p, q in zip(lanes(a[1]), lanes(a[2])))
            elif op == "and": self.v[int(re.match(r"v(\d+)", a[0])[1])] = bytes(p & q for p, q in zip(vec(a[1]), vec(a[2])))
            elif op == "uminv": self.v[int(a[0][1:])] = min(struct.unpack("<4I", vec(a[1]))).to_bytes(4, "little") + bytes(12)
            elif op == "b" and self.imm(a[0]) == SYNC_WAIT: self.log.append(("sync_wait", self.x[0] & M32, self.x[1] & M32)); self.x[0], nxt = 77, self.x[30]
            elif op == "b": nxt = self.imm(a[0])
            elif op.startswith("b."): nxt = self.imm(a[0]) if cond()[op[2:]] else nxt
            elif op == "bl":
                t = self.imm(a[0])
                self.x[30] = nxt
                if t in (LOCK, UNLOCK):  # 外面的函数：记一笔，把调用者保存的寄存器全弄脏
                    self.log.append((t, self.x[0], dict(self.mem)))
                    for k in range(18): self.x[k] = 0xBAD0 + k
                    for k in list(range(8)) + list(range(16, 32)): self.v[k] = b"\xbb" * 16
                else: nxt = t
            elif op == "ret": nxt = self.r(a[0]) if a else self.x[30]
            else: raise SystemExit("不认识的指令 %#x：%s" % (pc, i))
            pc = nxt
        raise SystemExit("跑不完")


rnd = random.Random(1)
IDENT = [1.0 if i % 5 == 0 else 0.0 for i in range(16)]
mats = [(IDENT, 0), ([-0.0 if v == 0 else v for v in IDENT], 0)]
for i in range(16):
    for d in (1.0, -1.0, 2 ** -24, 0.5, float("nan")):
        m = list(IDENT); m[i] += d; mats.append((m, int(struct.pack("<f", m[i]) != struct.pack("<f", IDENT[i]))))
mats += [([rnd.uniform(-2, 2) for _ in range(16)], 1) for _ in range(50)] + [([0.0] * 16, 1), ([1.0] * 16, 1)]
OBJ, VEC, DATA = 0x100000, 0x200000, 0x300000


def put_matrix(c, m, n=64):
    c.wr(VEC, struct.pack("<3Q", DATA, DATA + n, DATA + 64)); c.wr(DATA, struct.pack("<16f", *m))


# 整块屏幕的颜色变换：和原来的版本同样地存矩阵、加锁放锁、回 0，只有 +0x24c 不一样
for (m, flag), start in itertools.product(mats, (0, 1)):
    got = []
    for code in (old, new):
        c = Cpu(code, {0: OBJ, 1: VEC, 19: 0x1919, 20: 0x2020, 29: 0x2929})
        put_matrix(c, m); c.wr(OBJ + 0x24C, bytes([start]))
        c.run(0x2E528)
        assert [l[:2] for l in c.log] == [(LOCK, OBJ), (UNLOCK, OBJ)] and OBJ + 0x20C not in c.log[0][2] and c.log[1][2] == c.mem, "锁"
        assert (c.x[19], c.x[20], c.x[29], c.sp, c.x[0] & M32) == (0x1919, 0x2020, 0x2929, 0x7FFF0000, 0)
        got.append({k: v for k, v in c.mem.items() if OBJ <= k < OBJ + 0x1000})
    assert got[0].pop(OBJ + 0x24C) == 1 and got[1].pop(OBJ + 0x24C) == flag and got[0] == got[1], (m, flag)
# 图层自己的
for m, flag in mats:
    got = []
    for code in (old, new):
        c = Cpu(code, {0: OBJ, 1: VEC, **{k: CANARY + k for k in range(19, 30)}})
        put_matrix(c, m)
        c.run(0x42CBC)
        assert c.x[0] & M32 == 0 and all(c.x[k] == CANARY + k for k in range(19, 30))
        got.append({k: v for k, v in c.mem.items() if OBJ <= k < OBJ + 0x1000})
    assert got[0].pop(OBJ + 0xC4) == 1 and got[1].pop(OBJ + 0xC4) == flag and got[0] == got[1] and len(got[0]) == 64, m
c = Cpu(new, {0: OBJ, 1: VEC}); put_matrix(c, IDENT, 60); c.run(0x42CBC)
assert c.x[0] == 4 and OBJ + 0xC4 not in c.mem, "太短的矩阵"

# 画得了画不了。数据空间：标准 <<16、传输 <<22、范围 <<27（AIDL Dataspace）。只有没写的、BT.709、sRGB、全范围画得了
SPACES = {0: 1, 0x08810000: 1, 0x00010000: 1, 0x08000000: 1, 0x00810000: 1,
          0x10C10000: 0, 0x11010000 | 2 << 22: 0, 0x08C10000: 0, 0x08410000: 0, 0x18810000: 0, 0x088A0000: 0, 0x09C60000: 0, 0x0A060000: 0, 0x201: 0, 0x10010000: 0}
if "video" in WITH:  # 多认普通视频（2 = 只有 DEVICE 图层）：BT.709 / BT.601、传输已经被 SurfaceFlinger 换成 sRGB、全或限。170M、HDR、P3、BT.2020、扩展范围、没写全的都不认
    for std, tr, rng in itertools.product((*range(8), 33, 63), (*range(8), 10, 18, 31), range(8)):
        ds = std << 16 | tr << 22 | rng << 27
        SPACES[ds] = int(ds & ~0x08810000 == 0) or 2 * (1 <= std <= 5 and tr == 2 and rng in (1, 2))
    SPACES.update({0x10810001: 0, 0x10818000: 0, 0x50810000: 0, 0x90810000: 0})
    assert SPACES[0x10810000] == 2 and SPACES[0x10C10000] == SPACES[0x09C60000] == SPACES[0x0A060000] == SPACES[0x18810000] == 0
for t, (ds, ok), bright, own in itertools.product(range(9), SPACES.items(), (1.0, 0.5, 0.0, 1.0000001), (0, 1)):
    c = Cpu(new, {0: OBJ, **{k: CANARY + k for k in range(19, 30)}})
    c.wr(OBJ + 0x34, struct.pack("<2I", t, ds)); c.wr(OBJ + 0xC8, struct.pack("<f", bright)); c.wr(OBJ + 0xC4, bytes([own]))
    before = dict(c.mem)
    call = new[0x401D8].split()
    assert call[0] == "bl"
    c.run(int(call[1], 16))
    want = t if ok and bright == 1.0 and not own and (t <= 4 if ok == 1 else t == 2) else 1
    assert c.x[0] & M32 == want and c.mem == before and all(c.x[k] == CANARY + k for k in range(19, 30)), (t, hex(ds), bright, own, c.x[0])
    c = Cpu(new, {0: OBJ}); c.wr(OBJ + 0x34, struct.pack("<I", t)); c.run(0x42270)
    assert c.x[0] == t, "getCompositionType"
assert old[0x401D8] == "bl 0x42270" and new[0x401DC] == "mov w5, w0"
# 等栅栏的两处：先问内核，0 就当等到了；别的照旧 sync_wait，原来的 fd 和 3 秒
assert old[0x40C1C] == new[0x40C1C] == "mov w1, #0xbb8" and old[0x40C20] == "bl %#x" % SYNC_WAIT and new[0x40C24] == old[0x40C24] == "tbz w0, #0x1f, 0x40c68"
if "pass" in WITH:
    assert new[0x40674] == "mov w1, #0xbb8"
    for at, fd, answer in itertools.product((0x40678, 0x40C20), (0, 5, 1023, 0xFFFFFFFF), (0, -95 + (1 << 64), -22 + (1 << 64), -1 + (1 << 64))):
        c = Cpu(new, {0: fd, 1: 3000, **{k: CANARY + k for k in range(19, 30)}})
        c.answer = answer
        c.run(at, at + 4)
        assert c.log == [("svc", 167, 0x7648, fd)] + ([("sync_wait", fd, 3000)] if answer else []) and c.x[0] & M32 == (77 if answer else 0)
        assert c.sp == 0x7FFF0000 and not c.mem and all(c.x[k] == CANARY + k for k in range(19, 30))
else:
    assert new[0x40C20] == old[0x40C20]
# 送显栅栏：原来是 dup；后面照旧把 w0 交出去
assert old[0x4102C] == "bl %#x" % DUP and new[0x4102C] == "mov w0, #-0x1" and new[0x41034] == "mov w1, w0"

# 改到的只有这几段，也没有别处跳进腾出来的地方
AREAS = ((0x2E584, 0x2E5B4), (0x401D8, 0x401DC), (0x4102C, 0x41030), (0x42270, 0x422E8), (0x42CD4, 0x42D04)) + (((0x4A3AC, 0x4A428),) if "video" in WITH else ())
diff = [k for k in old if old[k] != new.get(k)]
if "every" not in WITH: assert all(any(a <= k < b for a, b in AREAS) for k in diff), [hex(k) for k in diff]
free = range(0x42274, 0x422F4)
jump = {k: int(m[1], 16) for k, v in old.items() if (m := re.match(r"(?:b|bl|b\.\w+|cbn?z \w+,|tbn?z \w+, #\w+,) (0x[0-9a-f]+)$", v))}
assert not [hex(k) for k, t in jump.items() if t in free and k not in free], "有别处跳进腾出来的地方"
for a, b in ((0x2E588, 0x2E5B4), (0x42CD8, 0x42D18)): assert not [hex(k) for k, t in jump.items() if a <= t < b], "有别处跳进改过的那几条"
print("  ok   compose：改了 %d 条指令；%d 个矩阵、%d 种图层都和直接写的答案一样" % (len(diff), len(mats), 9 * len(SPACES) * 8))
