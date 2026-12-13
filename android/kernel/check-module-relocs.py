#!/usr/bin/env python3
"""
check-module-relocs.py -- static check "does every relocation of this module fit at the address the UML kernel
will give it", for the arm64 module loader that UML reuses verbatim (arch/arm64/kernel/module.c,
module-plts.c, lib/insn.c). Nothing is booted or loaded: the .ko files are read as ELF, laid out the way
kernel/module/main.c would, and every RELA entry is evaluated with the loader's formulas and overflow tests.

Why: with N MiB of guest RAM the module area (the bottom of the vmalloc area, above physmem) is N MiB + 8 MiB
from the image, and ADRP / the PLT veneers (ADRP + ADD + BR) reach +-4 GiB: from 4088 MiB of RAM on, KernelSU's
kernelsu.ko fails with "overflow in relocation type 275" (and a call through an out-of-reach PLT would be a
silent BRK). Patch 0073 puts the modules in a 1 GiB window right below the image instead.

WHAT A PASS MEANS: relocation arithmetic, for the modules as laid out by the loader's rules, at the module
addresses of a MODELLED layout (module_bases(): the constants are checked against the kernel source with --src,
the System.map must be of the same patch state). It does not prove that the running kernel puts modules there,
nor anything about run time (faults in borrowers, hooks calling into the module): that is the phone's.

LAYOUT MODEL: the ONLY place the address formulas live is module_bases() below. --verify-source compares the
constants it uses with the kernel source tree (page.h, um_arch.c, Makefile.um, pgtable.h), so a change in the
kernel that is not mirrored here is reported.

  unpatched   arch/um/include/asm/pgtable.h:  MODULES_VADDR = VMALLOC_START
              = (high_physmem + VMALLOC_OFFSET) & ~(VMALLOC_OFFSET - 1), high_physmem = kbase + RAM
  patched     patch 0073, co-hosted layout (cohost_layout=1): MODULES_VADDR..END = [kbase - WINDOW, kbase) at
              any RAM size; vmalloc picks the lowest free address of the range first; checked at the low
              end, the middle and the high end
  classic     patch 0073, classic layout (the app's safe mode): the same window, but only when RAM is more than
              CLASSIC_WINDOW_MIN_RAM (4000 MiB); below that the module area is VMALLOC_START as before

Usage
  check-module-relocs.py --map System.map --ko a.ko b.ko [--kpm c.kpm ...] --mem 2048 3776 10240 \
       [--layout unpatched|patched|classic|auto|both] [--src <kernel source tree>] [--image <linux image>]
  check-module-relocs.py ... --base 0x4fc0000000        (one explicit module base)
  check-module-relocs.py ... --find-limit               (largest RAM that still fits, unpatched layout)

Exit status: 0 every relocation of every module fits at every requested base; 1 some overflow (or a symbol of
a .ko that neither the System.map nor the module itself defines); 2 usage/inputs; 3 the control did not fail.
"""
import argparse, ast, collections, os, re, struct, sys

R = {
 'NONE': 0, 'ABS64': 257, 'ABS32': 258, 'ABS16': 259, 'PREL64': 260, 'PREL32': 261, 'PREL16': 262,
 'MOVW_UABS_G0': 263, 'MOVW_UABS_G0_NC': 264, 'MOVW_UABS_G1': 265, 'MOVW_UABS_G1_NC': 266,
 'MOVW_UABS_G2': 267, 'MOVW_UABS_G2_NC': 268, 'MOVW_UABS_G3': 269,
 'MOVW_SABS_G0': 270, 'MOVW_SABS_G1': 271, 'MOVW_SABS_G2': 272,
 'LD_PREL_LO19': 273, 'ADR_PREL_LO21': 274, 'ADR_PREL_PG_HI21': 275, 'ADR_PREL_PG_HI21_NC': 276,
 'ADD_ABS_LO12_NC': 277, 'LDST8_ABS_LO12_NC': 278, 'TSTBR14': 279, 'CONDBR19': 280,
 'JUMP26': 282, 'CALL26': 283, 'LDST16_ABS_LO12_NC': 284, 'LDST32_ABS_LO12_NC': 285,
 'LDST64_ABS_LO12_NC': 286, 'LDST128_ABS_LO12_NC': 299,
 'MOVW_PREL_G0': 287, 'MOVW_PREL_G0_NC': 288, 'MOVW_PREL_G1': 289, 'MOVW_PREL_G1_NC': 290,
 'MOVW_PREL_G2': 291, 'MOVW_PREL_G2_NC': 292, 'MOVW_PREL_G3': 293,
}
NAME = {v: k for k, v in R.items()}
M64 = (1 << 64) - 1
PAGE = 4096
KLEN = 12            # sizeof(struct plt_entry): adrp, add, br
SHF_WRITE, SHF_ALLOC, SHF_EXEC = 1, 2, 4
SHF_RO_AFTER_INIT = 0x00200000
SHT_SYMTAB, SHT_RELA = 2, 4
SHN_UNDEF, SHN_ABS = 0, 0xfff1


def s64(x):
    x &= M64
    return x - (1 << 64) if x >> 63 else x


class Elf:
    def __init__(self, path):
        d = self.d = open(path, 'rb').read()
        assert d[:4] == b'\x7fELF' and d[4] == 2 and d[5] == 1, 'need ELF64 LE'
        (self.shoff,) = struct.unpack_from('<Q', d, 0x28)
        self.shentsize, self.shnum, self.shstrndx = struct.unpack_from('<HHH', d, 0x3a)
        self.sec = []
        for i in range(self.shnum):
            o = self.shoff + i * self.shentsize
            (name, typ, flags, addr, off, size, link, info, align, entsize) = struct.unpack_from('<IIQQQQIIQQ', d, o)
            self.sec.append(dict(i=i, nameoff=name, type=typ, flags=flags, addr=addr, off=off, size=size,
                                 link=link, info=info, align=max(align, 1), entsize=entsize))
        so = self.sec[self.shstrndx]['off']
        for s in self.sec:
            e = d.index(b'\0', so + s['nameoff'])
            s['name'] = d[so + s['nameoff']:e].decode()
        st = next(s for s in self.sec if s['type'] == SHT_SYMTAB)
        stro = self.sec[st['link']]['off']
        self.syms = []
        for k in range(st['size'] // 24):
            o = st['off'] + k * 24
            nm, info, other, shndx, val, size = struct.unpack_from('<IBBHQQ', d, o)
            e = d.index(b'\0', stro + nm)
            self.syms.append(dict(name=d[stro + nm:e].decode(), info=info, shndx=shndx, value=val))

    def relas(self, s):
        for k in range(s['size'] // 24):
            off, info, add = struct.unpack_from('<QQq', self.d, s['off'] + k * 24)
            yield off, info & 0xffffffff, info >> 32, add


def load_map(path):
    g, l = {}, {}
    for line in open(path):
        p = line.split()
        if len(p) != 3:
            continue
        a, t, n = p
        try:
            a = int(a, 16)
        except ValueError:
            continue
        (g if t.isupper() else l).setdefault(n, a)
    return g, l


def init_section(name):          # module_init_layout_section()
    return name.startswith('.init')


def classify(s):                 # layout_sections() masks
    f = s['flags']
    if not f & SHF_ALLOC:
        return None
    ini = init_section(s['name'])
    if f & SHF_EXEC:
        k = 'text'
    elif f & SHF_RO_AFTER_INIT:
        k = 'ro_after_init'
    elif f & SHF_WRITE:
        k = 'data'
    else:
        k = 'rodata'
    return ('init_' if ini else '') + k


ORDER = ['text', 'data', 'rodata', 'ro_after_init', 'init_text', 'init_data', 'init_rodata']
ALIAS = {'init_ro_after_init': 'init_data'}


def layout(elf, base, plt_entries):
    groups = collections.OrderedDict((k, []) for k in ORDER)
    for s in elf.sec:
        k = classify(s)
        if k is None:
            continue
        groups[ALIAS.get(k, k)].append(s)
    cur = base
    chunks = []
    for k in ORDER:
        secs = groups[k]
        if not secs:
            continue
        off = 0
        for s in secs:
            sz = s['size']
            if s['name'] == '.plt':
                sz = (plt_entries[0] + 1) * KLEN
                s['align'] = max(s['align'], 64)
            elif s['name'] == '.init.plt':
                sz = (plt_entries[1] + 1) * KLEN
                s['align'] = max(s['align'], 64)
            off = (off + s['align'] - 1) // s['align'] * s['align']
            s['addr'] = cur + off
            off += sz
        size = (off + PAGE - 1) // PAGE * PAGE
        chunks.append((k, cur, size))
        cur += size + PAGE      # guard page
    return chunks


def count_plts(elf):
    """module_frob_arch_sections()/count_plts(): branch relocs to symbols in another section"""
    core = init = 0
    for s in elf.sec:
        if s['type'] != SHT_RELA:
            continue
        dst = elf.sec[s['info']]
        if not dst['flags'] & SHF_EXEC:
            continue
        seen = set()
        n = 0
        for off, typ, sym, add in sorted(elf.relas(s), key=lambda r: (r[1], r[2], r[3])):
            if typ in (R['CALL26'], R['JUMP26']):
                if elf.syms[sym]['shndx'] == dst['i']:
                    continue
                key = (typ, sym, add)
                if add != 0 or key not in seen:
                    n += 1
                seen.add(key)
        if init_section(dst['name']):
            init += n
        else:
            core += n
    return core, init


def fits_signed(v, bits):
    return -(1 << (bits - 1)) <= v < (1 << (bits - 1))


def check(elf, kg, kl, base, kp=False, default_sym=0):
    """kp=True: KernelPatch's own KPM loader (no PLT: BL/B must reach, +-128 MiB). A non-weak undefined symbol that
    System.map does not define cannot be placed: it is assumed at default_sym (_text) so the arithmetic goes on, and
    returned in `unresolved`, which the caller turns into a failure (the loader would refuse the module)"""
    plts = count_plts(elf)
    chunks = layout(elf, base, plts)
    symval, unresolved = [], set()
    for k, sy in enumerate(elf.syms):
        sh = sy['shndx']
        if sh == SHN_UNDEF:
            if k == 0:
                symval.append(0)
                continue
            n = sy['name']
            a = None
            for cand in (n, 'kernel_' + n, 'kpumlkp_' + n):      # bionic-syms.redef renames libc-colliding names; KP exports
                a = kg.get(cand, kl.get(cand))
                if a is not None:
                    break
            if a is None:
                if sy['info'] >> 4 != 2:        # STB_WEAK: the loader leaves it 0, no error; anything else is a failure
                    unresolved.add(sy['name'])
                a = default_sym
            symval.append(a)
        elif sh == SHN_ABS:
            symval.append(sy['value'])
        elif sh >= 0xff00:
            symval.append(0)
        else:
            symval.append(elf.sec[sh]['addr'] + sy['value'])
    res = collections.OrderedDict()   # type -> [count, fails, tightest slack, kernel targets]
    fails, plt_used = [], {}
    for s in elf.sec:
        if s['type'] != SHT_RELA:
            continue
        dst = elf.sec[s['info']]
        if not dst['flags'] & SHF_ALLOC:
            continue
        pltname = '.init.plt' if init_section(dst['name']) else '.plt'
        pltsec = next((x for x in elf.sec if x['name'] == pltname), None)
        for off, typ, sym, add in elf.relas(s):
            place = dst['addr'] + off
            val = (symval[sym] + add) & M64
            tname = NAME.get(typ, str(typ))
            ent = res.setdefault(tname, [0, 0, None, 0])
            ent[0] += 1
            if elf.syms[sym]['shndx'] == SHN_UNDEF and sym != 0:
                ent[3] += 1
            ok, slack, why = True, None, ''
            if typ in (R['NONE'], 0, R['ABS64'], R['PREL64']):
                pass
            elif typ == R['ABS32']:
                ok = 0 <= val <= 0xffffffff
                why = 'ABS32 of a >4GiB address'
            elif typ == R['ABS16']:
                ok = 0 <= val <= 0xffff
                why = 'ABS16'
            elif typ == R['PREL32']:
                d = s64(val - place)
                ok = -(1 << 31) <= d < (1 << 31)
                slack = (1 << 31) - abs(d)
                why = 'PREL32 beyond +-2GiB'
            elif typ == R['PREL16']:
                d = s64(val - place)
                ok = -(1 << 15) <= d < (1 << 15)
                why = 'PREL16'
            elif typ in (R['ADR_PREL_PG_HI21'], R['ADR_PREL_PG_HI21_NC']):
                d = s64((val & ~0xfff) - (place & ~0xfff))
                ok = -(1 << 32) <= d < (1 << 32)
                slack = (1 << 32) - abs(d)
                why = 'ADRP beyond +-4GiB'
                if typ == R['ADR_PREL_PG_HI21_NC']:
                    ok = True
            elif typ == R['ADR_PREL_LO21']:
                d = s64(val - place); ok = fits_signed(d, 21); slack = (1 << 20) - abs(d); why = 'ADR beyond +-1MiB'
            elif typ == R['LD_PREL_LO19']:
                d = s64(val - place); ok = fits_signed(d >> 2, 19); slack = (1 << 20) - abs(d); why = 'LDR lit beyond +-1MiB'
            elif typ == R['CONDBR19']:
                d = s64(val - place); ok = fits_signed(d >> 2, 19); slack = (1 << 20) - abs(d); why = 'B.cond beyond +-1MiB'
            elif typ == R['TSTBR14']:
                d = s64(val - place); ok = fits_signed(d >> 2, 14); slack = (1 << 15) - abs(d); why = 'TBZ beyond +-32KiB'
            elif typ in (R['CALL26'], R['JUMP26']):
                d = s64(val - place)
                slack = (1 << 27) - abs(d) if kp else None   # a direct branch is no limit for the module loader: the PLT is
                if not (-(1 << 27) <= d < (1 << 27)) and kp:
                    ok = False
                    why = 'KP loader has no PLT: BL/B beyond +-128MiB'
                elif not (-(1 << 27) <= d < (1 << 27)):
                    pl = pltsec['addr'] if pltsec else place
                    dp = s64((val & ~0xfff) - (pl & ~0xfff))
                    if not (-(1 << 32) <= dp < (1 << 32)):
                        ok = False
                        why = 'needs a PLT and the PLT ADRP is beyond +-4GiB (kernel emits a BRK, no error!)'
                    else:
                        plt_used[tname] = plt_used.get(tname, 0) + 1
                        slack = (1 << 32) - abs(dp)
            elif typ in (R['ADD_ABS_LO12_NC'], R['LDST8_ABS_LO12_NC'], R['LDST16_ABS_LO12_NC'],
                         R['LDST32_ABS_LO12_NC'], R['LDST64_ABS_LO12_NC'], R['LDST128_ABS_LO12_NC']):
                pass
            elif typ in (R['MOVW_UABS_G0'], R['MOVW_UABS_G1'], R['MOVW_UABS_G2']):
                lsb = {R['MOVW_UABS_G0']: 0, R['MOVW_UABS_G1']: 16, R['MOVW_UABS_G2']: 32}[typ]
                ok = (val >> lsb) <= 0xffff
                why = 'MOVW_UABS out of 16 bits'
            elif typ in (R['MOVW_UABS_G0_NC'], R['MOVW_UABS_G1_NC'], R['MOVW_UABS_G2_NC'], R['MOVW_UABS_G3']):
                pass
            elif typ in (R['MOVW_SABS_G0'], R['MOVW_SABS_G1'], R['MOVW_SABS_G2']):
                lsb = {R['MOVW_SABS_G0']: 0, R['MOVW_SABS_G1']: 16, R['MOVW_SABS_G2']: 32}[typ]
                sv = s64(val); imm = sv >> lsb
                if sv < 0:
                    imm = ~imm
                ok = (imm & M64) <= 0xffff
                why = 'MOVW_SABS out of 16 bits'
            elif typ in (R['MOVW_PREL_G0'], R['MOVW_PREL_G1'], R['MOVW_PREL_G2']):
                lsb = {R['MOVW_PREL_G0']: 0, R['MOVW_PREL_G1']: 16, R['MOVW_PREL_G2']: 32}[typ]
                sv = s64(val - place); imm = sv >> lsb
                if sv < 0:
                    imm = ~imm
                ok = (imm & M64) <= 0xffff
                why = 'MOVW_PREL out of 16 bits'
            elif typ in (R['MOVW_PREL_G0_NC'], R['MOVW_PREL_G1_NC'], R['MOVW_PREL_G2_NC'], R['MOVW_PREL_G3']):
                pass
            else:
                ok = False
                why = 'unsupported relocation type %d (loader returns -ENOEXEC)' % typ
            if slack is not None and (ent[2] is None or slack < ent[2]):
                ent[2] = slack
            if not ok:
                ent[1] += 1
                fails.append((tname, dst['name'], off, elf.syms[sym]['name'], place, val, s64(val - place), why))
    return chunks, res, fails, plt_used, unresolved, plts


def human(n):
    return '%.2f GiB' % (n / 2**30) if abs(n) >= 2**29 else '%.2f MiB' % (n / 2**20)


# ---------------------------------------------------------------------------------------------------------
# The layout model. THE one place with the address formulas; --verify-source checks the constants against
# the kernel source tree.
# ---------------------------------------------------------------------------------------------------------
PAGE_SIZE = 4096
MIB = 1 << 20
GIB = 1 << 30
LAYOUT = dict(
    VMALLOC_OFFSET=8 * MIB,        # arch/um/include/asm/page.h   __va_space
    PUD_SIZE=GIB,                  # arch/um/include/asm/pgtable-4level.h   PUD_SHIFT 30
    COHOST_KERNEL_REGION=64 * GIB,  # arch/um/kernel/um_arch.c
    MIN_VMALLOC=32 * MIB,          # arch/um/kernel/um_arch.c
    COHOST_MODULE_WINDOW=GIB,      # arch/um/kernel/um_arch.c   (patch 0073)
    CLASSIC_WINDOW_MIN_RAM=4000 * MIB,   # arch/um/kernel/um_arch.c   (patch 0073): "physmem_size > (4000UL << 20)"
    KPUML_POOL_SIZE=8 * MIB,       # drivers/kpuml/kpuml.c
    KPUML_POOL_REACH=96 * MIB,     # drivers/kpuml/kpuml.c
)
DEFAULT_KBASE = 0x5000000000        # arch/arm64/Makefile.um   START


def max_physmem(kbase):
    """um_arch.c linux_main(): RAM is cut to um_vmalloc_end - uml_physmem - MIN_VMALLOC (cohost layout)"""
    vend = kbase + LAYOUT['COHOST_KERNEL_REGION'] - 2 * PAGE_SIZE
    return (vend - (kbase & ~(PAGE_SIZE - 1)) - LAYOUT['MIN_VMALLOC'])


def module_bases(layout, kbase, mem_mib, slack=0):
    """Candidate addresses of the first module chunk: [(label, address), ...]. Every module chunk lies within a
    few MiB of these (kernelsu: ~1 MiB), and a module is loaded wherever vmalloc finds room, so the patched
    layout is tried at both ends and in the middle of its window."""
    ram = int(mem_mib * MIB) & ~(PAGE_SIZE - 1)
    if layout == 'patched':
        ram = min(ram, max_physmem(kbase))             # the co-hosted layout caps RAM (classic: far beyond any size here)
    if layout == 'classic' and ram <= LAYOUT['CLASSIC_WINDOW_MIN_RAM']:
        layout = 'unpatched'                           # no window when it is not needed
    if layout == 'unpatched':
        off = LAYOUT['VMALLOC_OFFSET']
        high_physmem = (kbase & ~(PAGE_SIZE - 1)) + ram
        start = (high_physmem + off) & ~(off - 1)          # VMALLOC_START == MODULES_VADDR
        return [('VMALLOC_START', start + slack)]
    if layout in ('patched', 'classic'):
        w = LAYOUT['COHOST_MODULE_WINDOW']
        end = kbase & ~(LAYOUT['PUD_SIZE'] - 1)             # window = [kbase - w, kbase)
        start = end - w
        return [('window low', start + slack), ('window mid', start + w // 2),
                ('window high', end - 4 * MIB)]
    raise ValueError(layout)


def kpm_bases(kbase, text):
    """KernelPatch's KPM pool: kpuml_reserve_pool() takes memblock memory below _text + 96 MiB, top-down"""
    top = text + LAYOUT['KPUML_POOL_REACH']
    return [('kpm pool top', top - LAYOUT['KPUML_POOL_SIZE']), ('kpm pool after image', kbase + 24 * MIB)]


def const_eval(expr):
    """value of a C constant expression made of numbers, + - * << >> | and parentheses"""
    e = re.sub(r'\b(0x[0-9a-fA-F]+|\d+)[uUlL]+\b', r'\1', expr.strip())
    node = ast.parse(e, mode='eval').body

    def ev(n):
        if isinstance(n, ast.Constant) and isinstance(n.value, int):
            return n.value
        if isinstance(n, ast.BinOp):
            a, b = ev(n.left), ev(n.right)
            ops = {ast.Add: lambda: a + b, ast.Sub: lambda: a - b, ast.Mult: lambda: a * b,
                   ast.LShift: lambda: a << b, ast.RShift: lambda: a >> b, ast.BitOr: lambda: a | b}
            return ops[type(n.op)]()
        raise ValueError(expr)
    return ev(node)


def verify_source(src, kbase):
    """returns (detected layout or None, [problems]); problems = constants of LAYOUT the source does not have"""
    probs = []

    def define(path, name):
        try:
            txt = open(os.path.join(src, path)).read()
        except OSError as ex:
            probs.append('%s: %s' % (path, ex))
            return None
        m = re.search(r'^[ \t]*#[ \t]*define[ \t]+%s[ \t]+(.+?)[ \t]*(?:/\*.*)?$' % re.escape(name), txt, re.M)
        if not m:
            return None
        try:
            return const_eval(m.group(1))
        except Exception:
            probs.append('%s: cannot evaluate %s = %s' % (path, name, m.group(1)))
            return None

    def want(path, name, key):
        v = define(path, name)
        if v is None:
            return False
        if v != LAYOUT[key]:
            probs.append('%s: %s = %#x, this checker has %s = %#x' % (path, name, v, key, LAYOUT[key]))
        return True

    want('arch/um/include/asm/page.h', '__va_space', 'VMALLOC_OFFSET')
    sh = define('arch/um/include/asm/pgtable-4level.h', 'PUD_SHIFT')
    if sh is None or (1 << sh) != LAYOUT['PUD_SIZE']:
        probs.append('arch/um/include/asm/pgtable-4level.h: PUD_SHIFT %r, this checker has PUD_SIZE %#x' % (sh, LAYOUT['PUD_SIZE']))
    want('arch/um/kernel/um_arch.c', 'COHOST_KERNEL_REGION', 'COHOST_KERNEL_REGION')
    want('arch/um/kernel/um_arch.c', 'MIN_VMALLOC', 'MIN_VMALLOC')
    want('drivers/kpuml/kpuml.c', 'KPUML_POOL_SIZE', 'KPUML_POOL_SIZE')
    want('drivers/kpuml/kpuml.c', 'KPUML_POOL_REACH', 'KPUML_POOL_REACH')
    try:
        mk = open(os.path.join(src, 'arch/arm64/Makefile.um')).read()
        m = re.search(r'^START\s*:=\s*(0x[0-9a-fA-F]+)', mk, re.M)
        if not m or int(m.group(1), 16) != kbase:
            probs.append('arch/arm64/Makefile.um: START %s, the kernel image is linked at %#x' % (m and m.group(1), kbase))
    except OSError as ex:
        probs.append(str(ex))
    has_win = define('arch/um/kernel/um_arch.c', 'COHOST_MODULE_WINDOW')
    if has_win is not None and has_win != LAYOUT['COHOST_MODULE_WINDOW']:
        probs.append('arch/um/kernel/um_arch.c: COHOST_MODULE_WINDOW = %#x, this checker has %#x' % (
            has_win, LAYOUT['COHOST_MODULE_WINDOW']))
    try:
        pg = open(os.path.join(src, 'arch/um/include/asm/pgtable.h')).read()
    except OSError:
        pg = ''
    try:
        um = open(os.path.join(src, 'arch/um/kernel/um_arch.c')).read()
    except OSError:
        um = ''
    thr = [int(x) << 20 for x in re.findall(r'physmem_size\s*>\s*\((\d+)UL\s*<<\s*20\)', um)]
    m = re.search(r'^#define\s+MODULES_VADDR\s+(.+)$', pg, re.M)
    mv = m.group(1) if m else ''
    detected = None
    if 'um_modwin' in mv and has_win is not None:
        detected = 'patched'
        if not thr or any(t != LAYOUT['CLASSIC_WINDOW_MIN_RAM'] for t in thr):
            probs.append('arch/um/kernel/um_arch.c: the classic-layout window threshold is %s, this checker has '
                         'CLASSIC_WINDOW_MIN_RAM = %d MiB' % (
                             ', '.join('%d MiB' % (t >> 20) for t in thr) or 'missing',
                             LAYOUT['CLASSIC_WINDOW_MIN_RAM'] >> 20))
    elif mv.strip() == 'VMALLOC_START':
        detected = 'unpatched'
    else:
        probs.append('arch/um/include/asm/pgtable.h: MODULES_VADDR is %r, neither of the two layouts known here' % mv)
    if detected == 'patched':
        # the pc classifier of the borrowers: module code is BELOW the image now, so nothing may take the image
        # start for the guest/kernel boundary any more (cohost_guest_top() says it)
        for path in ('arch/um/kernel/cohost.c', 'arch/um/kernel/cohost_test.c'):
            try:
                txt = open(os.path.join(src, path)).read()
            except OSError as ex:
                probs.append('%s: %s' % (path, ex))
                continue
            bad = re.findall(r'os_cohost_(?:exec_setup|entry_setup|trap_setup|sigsys_test)\(\s*\(unsigned long\)\s*__binary_start', txt)
            if bad:
                probs.append('%s: %d call(s) still pass __binary_start as guest_top; with the module window below the '
                             'image that is the guest/kernel boundary of the borrowers: use cohost_guest_top()' % (path, len(bad)))
        try:
            txt = open(os.path.join(src, 'arch/um/kernel/cohost.c')).read()
            if not re.search(r'unsigned long cohost_guest_top\(void\)\s*\{\s*return um_modwin_end \? um_modwin_start', txt):
                probs.append('arch/um/kernel/cohost.c: cohost_guest_top() does not return the window start')
        except OSError:
            pass
    return detected, probs


def check_image(path, mp, kg):
    """the System.map must be the one of this image: the PT_LOAD span of the (stripped or not) kernel ELF"""
    d = open(path, 'rb').read()
    if d[:4] != b'\x7fELF':
        return 'not an ELF'
    phoff, = struct.unpack_from('<Q', d, 0x20)
    phentsize, phnum = struct.unpack_from('<HH', d, 0x36)
    lo, hi = None, 0
    for i in range(phnum):
        t, fl, off, va, pa, fsz, msz, al = struct.unpack_from('<IIQQQQQQ', d, phoff + i * phentsize)
        if t == 1 and msz:
            lo = va if lo is None else min(lo, va)
            hi = max(hi, va + msz)
    bs, end = kg.get('__binary_start', DEFAULT_KBASE), kg.get('_end')
    if end is None:
        return 'System.map has no _end'
    if lo != bs or not 0 <= hi - end < 4 * MIB:     # the segment goes on a little past _end (.eh_frame_hdr)
        return 'image spans %#x-%#x, System.map says %#x-%#x' % (lo, hi, bs, end)
    return None


def kind_of(path):
    return 'kpm' if path.endswith('.kpm') else 'ko'


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument('--map', required=True, help='System.map of the kernel build')
    ap.add_argument('--ko', nargs='*', default=[], help='.ko files (the arm64 module loader)')
    ap.add_argument('--kpm', nargs='*', default=[], help='.kpm files (KernelPatch loader, BL reach only)')
    ap.add_argument('--mem', nargs='*', type=float, default=[], help='guest RAM sizes in MiB')
    ap.add_argument('--layout', choices=['unpatched', 'patched', 'classic', 'auto', 'both'], default='auto',
                    help='auto: what the kernel of the System.map has (patched: the co-hosted AND the classic rows); '
                         'both: patched + classic are the gates, unpatched the control that must fail for large RAM')
    ap.add_argument('--src', help='kernel source tree: verifies the constants and detects the layout')
    ap.add_argument('--image', help='kernel image: must match --map')
    ap.add_argument('--base', type=lambda x: int(x, 0), help='one explicit module base instead of the layouts')
    ap.add_argument('--slack', type=lambda x: int(x, 0), default=0, help='extra bytes above the base (earlier vmalloc users)')
    ap.add_argument('--min-slack', type=lambda x: int(x, 0), default=0,
                    help='fail when the tightest ADRP / PLT slack is below this many bytes')
    ap.add_argument('--find-limit', action='store_true', help='largest RAM (MiB) at which the unpatched layout fits')
    ap.add_argument('-v', '--verbose', action='store_true')
    ap.add_argument('--maxfail', type=int, default=4)
    a = ap.parse_args()
    if not (a.ko or a.kpm):
        ap.error('give --ko and/or --kpm')
    if not a.find_limit and a.base is None and not a.mem and not a.kpm:
        ap.error('one of --mem / --base / --find-limit is required')
    kg, kl = load_map(a.map)
    kbase = kg.get('__binary_start', DEFAULT_KBASE)
    text = kg.get('_text') or kl.get('_text') or kbase + 0x1000
    kend = kg.get('_end') or kl.get('_end') or kbase
    print('kernel: __binary_start=%#x _text=%#x _end=%#x (%s)' % (kbase, text, kend, a.map))
    if a.image:
        bad = check_image(a.image, a.map, dict(kl, **kg))
        if bad:
            print('ERROR: %s does not match %s: %s' % (a.image, a.map, bad))
            return 2
        print('image : %s matches the System.map' % a.image)
    # what the kernel that produced this System.map really has: patch 0073 adds um_modwin_start
    built = 'patched' if ('um_modwin_start' in kg or 'um_modwin_start' in kl) else 'unpatched'
    print('built : System.map is of a kernel %s (%s um_modwin_start)' % (
        built, 'with' if built == 'patched' else 'without'))
    detected = None
    if a.src:
        detected, probs = verify_source(a.src, kbase)
        print('source: %s -> layout %s' % (a.src, detected or '?'))
        for p in probs:
            print('ERROR (source drifted from the model in this checker): ' + p)
        if probs:
            return 2
        if detected != built:
            print('ERROR: the source tree is %s but the kernel of this System.map is %s: rebuild the kernel '
                  '(or point --map at the right build)' % (detected, built))
            return 2
    if a.layout == 'auto':
        layouts = ['patched', 'classic'] if built == 'patched' else ['unpatched']
    elif a.layout == 'both':
        layouts = ['patched', 'classic', 'unpatched']     # the gates, then the control
    else:
        layouts = [a.layout]
    both = a.layout == 'both'
    if both and built == 'unpatched' and a.src:
        print('note  : the kernel is unpatched; the "patched"/"classic" rows below are a prediction, not a check of this build')
    kos = [(p, Elf(p)) for p in a.ko]
    kpms = [(p, Elf(p)) for p in a.kpm]

    if a.find_limit:
        def fine(mem):
            b = module_bases('unpatched', kbase, mem, a.slack)[0][1]
            return all(not check(e, kg, kl, b)[2] for _, e in kos)
        lo, hi = 64, 1 << 20
        assert fine(lo)
        while hi - lo > 1:
            mid = (lo + hi) // 2
            lo, hi = (mid, hi) if fine(mid) else (lo, mid)
        print('unpatched layout: largest RAM at which every relocation fits: %d MiB (first failing %d MiB)' % (lo, hi))
        return 0

    def run(label, base, elfs, kp=False):
        """prints one line per module; returns the number of failing modules"""
        bad = 0
        for path, elf in elfs:
            chunks, res, fails, plt_used, unres, plts = check(elf, kg, kl, base, kp=kp, default_sym=text)
            # the limit that matters: ADRP and the PLT's ADRP (+-4 GiB; KP loader: BL +-128 MiB); PREL32 etc. stay in the module
            slack = [res[t][2] for t in ('ADR_PREL_PG_HI21', 'CALL26', 'JUMP26') if t in res and res[t][2] is not None]
            tight = min(slack) if slack else None
            if unres:
                fails = list(fails) + [('unresolved', '-', 0, n, 0, 0, 0,
                                        'undefined symbol that System.map does not define (the loader refuses the module)')
                                       for n in sorted(unres)]
            if tight is not None and a.min_slack and tight < a.min_slack and not fails:
                fails = [('slack', '-', 0, '-', base, 0, tight, 'tightest slack %s < required %s' % (human(tight), human(a.min_slack)))]
            nker = sum(v[3] for v in res.values())
            line = '  %-10s %-22s base %#x  %s' % (label, os.path.basename(path), base,
                                                  'FAIL %d reloc(s)' % len(fails) if fails else
                                                  'ok   (tightest reach slack %s)' % (human(tight) if tight is not None else '-'))
            print(line)
            if a.verbose:
                print('             %d relocs, %d to kernel symbols, %d PLT entries; types: %s' % (
                    sum(v[0] for v in res.values()), nker, plts[0] + plts[1],
                    ', '.join('%s=%d' % (t, v[0]) for t, v in sorted(res.items(), key=lambda kv: R.get(kv[0], 999)))))
                if unres:
                    print('             unresolved (no definition in System.map): %s' % ', '.join(sorted(unres)[:8]))
            if fails:
                bad += 1
                for tn, sec, off, sym, place, val, d, why in fails[:a.maxfail]:
                    print('             %s %s+%#x -> %s  place=%#x val=%#x delta=%s  [%s]' % (
                        tn, sec, off, sym, place, val, human(d), why))
        return bad

    gate_bad = control_bad = 0
    if a.base is not None:
        print('\nexplicit base %#x' % a.base)
        gate_bad += run('base', a.base, kos)
    else:
        for ly in layouts:
            is_control = both and ly == 'unpatched'
            for mem in a.mem:
                cap = max_physmem(kbase) / MIB
                note = '  (RAM capped to %d MiB by max_physmem)' % cap if ly == 'patched' and mem > cap else ''
                what = {'patched': 'patched, co-hosted', 'classic': 'patched, classic', 'unpatched': 'unpatched'}[ly]
                print('\n[%s layout%s] mem=%gM%s' % (what, ' = control, must fail for large RAM' if is_control else '', mem, note))
                bad = 0
                for lbl, base in module_bases(ly, kbase, mem, a.slack):
                    bad += run(lbl, base, kos)
                if is_control:
                    if mem >= 8192 and not bad:
                        control_bad += 1
                        print('  CONTROL ERROR: the unpatched layout passes at %gM; this checker does not reproduce the bug' % mem)
                    elif bad:
                        print('  (expected: the unpatched layout cannot relocate kernelsu at this RAM size)')
                else:
                    gate_bad += bad
    if kpms:
        print('\n[kpm pool, KernelPatch loader: BL/ADRP reach, no PLT]')
        for lbl, base in kpm_bases(kbase, text):
            gate_bad += run(lbl, base, kpms, kp=True)
    print()
    if control_bad:
        print('RESULT: control FAILED (the check cannot see the bug)')
        return 3
    if gate_bad:
        print('RESULT: FAIL (%d module/base combination(s) overflow)' % gate_bad)
        return 1
    print('RESULT: PASS -- relocation arithmetic only: every relocation of every module fits at the module addresses '
          'of the MODELLED layout(s) %s%s; run-time behaviour (faults in borrowers, hooks into the module) is not '
          'checked' % ('/'.join(layouts if a.base is None else ['explicit base']),
                       ', and the unpatched control fails for large RAM as it must' if both else ''))
    return 0


if __name__ == '__main__':
    sys.exit(main())
