#!/usr/bin/env python3
"""The match/target extensions built into an Android iptables binary, compared with the ones of our kernel.

iptables-ext.py <iptables> [<iptables>...] [--kernel <kernel build dir>]
Reads struct xtables_match/xtables_target out of the program's data after applying its relocations; nothing is run.
Fails if quota2 or IDLETIMER are not laid out as the kernel's structs, or (--kernel) if an extension that netd uses
has no revision that both sides know with the same size.
"""
import glob
import os
import re
import struct
import sys

# -m and -j in the rules of netd of Android 10 to 14 (strings of the program: every "-m x", "-j X", "-p x")
NETD = ("bpf connmark icmp6 limit mark owner policy quota2 rpfilter state tcp u32 udp "
        "CONNMARK CT IDLETIMER MARK MASQUERADE NFLOG REJECT TCPMSS").split()
FAM = {0: "any", 1: "inet", 2: "v4", 3: "arp", 7: "br", 10: "v6"}


class Image:
    """The program as it is in memory, with its relative relocations applied at base 0."""

    def __init__(self, path):
        d = open(path, "rb").read()
        assert d[:5] == b"\x7fELF\x02", path
        phoff, phnum = struct.unpack_from("<Q", d, 32)[0], struct.unpack_from("<H", d, 56)[0]
        ph = [struct.unpack_from("<IIQQQQQQ", d, phoff + 56 * i) for i in range(phnum)]
        self.mem = m = bytearray(max(p[3] + p[6] for p in ph if p[0] == 1))
        for p in ph:
            if p[0] == 1:
                m[p[3]:p[3] + p[5]] = d[p[2]:p[2] + p[5]]
        tag = {}
        dyn = next(p for p in ph if p[0] == 2)
        for i in range(0, dyn[5], 16):
            t, v = struct.unpack_from("<QQ", d, dyn[2] + i)
            if t == 0:
                break
            tag[t] = v
        self.rel = set()
        if 7 in tag:  # DT_RELA
            for i in range(0, tag[8], 24):
                self.relative(*struct.unpack_from("<QQq", m, tag[7] + i))
        if 0x60000011 in tag:  # DT_ANDROID_RELA
            self.packed(tag[0x60000011])
        for tab, size in (36, 35), (0x6fffe000, 0x6fffe001):  # DT_RELR and Android 10's: the addend is in place
            base = 0
            for i in range(0, tag.get(size, 0), 8):
                e = self.q(tag[tab] + i)
                if e & 1:
                    self.rel.update(base + 8 * j for j in range(63) if e >> (j + 1) & 1)
                    base += 63 * 8
                else:
                    self.rel.add(e)
                    base = e + 8

    def relative(self, off, info, add):
        if info & 0xffffffff == 1027:  # R_AARCH64_RELATIVE
            struct.pack_into("<q", self.mem, off, add)
            self.rel.add(off)

    def packed(self, p):
        assert self.mem[p:p + 4] == b"APS2"
        p += 4

        def sleb():
            nonlocal p
            r = sh = 0
            while True:
                b = self.mem[p]
                p += 1
                r |= (b & 0x7f) << sh
                sh += 7
                if not b & 0x80:
                    return r - (1 << sh) if b & 0x40 else r

        left, off, add = sleb(), sleb(), 0
        while left > 0:
            n, fl = sleb(), sleb()
            delta = sleb() if fl & 2 else None
            info = sleb() if fl & 1 else None
            if not fl & 8:
                add = 0
            elif fl & 4:
                add += sleb()
            for _ in range(n):
                off += sleb() if delta is None else delta
                i = sleb() if info is None else info
                if fl & 8 and not fl & 4:
                    add += sleb()
                self.relative(off, i, add)
            left -= n

    def q(self, a):
        return struct.unpack_from("<Q", self.mem, a)[0]

    def s(self, a):
        e = self.mem.find(b"\0", a, a + 64) if 0 < a < len(self.mem) else -1
        b = bytes(self.mem[a:e]) if e > a else b""
        return b.decode() if b and all(32 <= c < 127 for c in b) else None

    def extensions(self):
        out = []
        for a in sorted(self.rel):
            if not (self.s(self.q(a)) or "").startswith("libxtables.so.") or a + 16 not in self.rel:
                continue
            rev, fam = self.mem[a + 32], struct.unpack_from("<H", self.mem, a + 34)[0]
            opts = {}
            o = self.q(a + 136) if a + 136 in self.rel else 0  # x6_options
            while o and o in self.rel:
                opts[self.s(self.q(o))] = (struct.unpack_from("<I", self.mem, o + 28)[0], self.q(o + 32))
                o += 48
            real = self.s(self.q(a + 24)) if a + 24 in self.rel else None
            out.append((self.s(self.q(a + 16)), rev, fam, self.q(a + 40), self.q(a + 48), real, opts))
        assert out, "no extensions found"
        return out


def kernel(build):
    """struct xt_match/xt_target in the data of the object files: name, revision -> [(family, size)]"""
    out = {}
    for o in sorted(p for d in ("netfilter", "ipv4/netfilter", "ipv6/netfilter") for p in glob.glob(f"{build}/net/{d}/*.o")):
        d = open(o, "rb").read()
        shoff, (n, si) = struct.unpack_from("<Q", d, 40)[0], struct.unpack_from("<HH", d, 60)
        sec = [struct.unpack_from("<IIQQQQIIQQ", d, shoff + 64 * i) for i in range(n)]
        for i, s in enumerate(sec):
            rel = {struct.unpack_from("<Q", d, r[4] + k)[0] for r in sec if r[1] == 4 and r[7] == i for k in range(0, r[5], 24)}
            b = d[s[4]:s[4] + s[5]] if s[1] == 1 else b""
            for a in range(0, len(b) - 111, 8):
                m = re.match(rb"([A-Za-z]\w{1,27})\0+$", b[a + 16:a + 45])
                if m and not any(b[a:a + 16]) and a + 48 in rel:
                    fam = struct.unpack_from("<H", b, a + 110)[0]
                    if fam in FAM:
                        out.setdefault((m[1].decode(), b[a + 45]), []).append((fam, struct.unpack_from("<I", b, a + 96)[0]))
    return out


def main():
    args, kern = sys.argv[1:], None
    if "--kernel" in args:
        i = args.index("--kernel")
        kern = kernel(args[i + 1])
        del args[i:i + 2]
    bad = 0

    def check(ok, what):
        nonlocal bad
        bad += not ok
        print(("ok   " if ok else "FAIL ") + what)

    for path in args:
        ext = Image(path).extensions()
        q = [e for e in ext if e[0] == "quota2"]
        check(len(q) == 1 and q[0][1:5] == (3, 0, 32, 16) and q[0][6].get("name") == (0, 15) and q[0][6].get("quota") == (16, 8),
              f"{path}: quota2 {[e[1:5] for e in q]} name@0+15 quota@16+8")
        i = [e for e in ext if e[0] == "IDLETIMER" and e[1] == 1]
        check(len(i) == 1 and i[0][3:5] == (48, 40) and i[0][6].get("timeout") == (0, 4) and i[0][6].get("label") == (4, 28)
              and "send_nl_msg" in i[0][6], f"{path}: IDLETIMER {[e[1:5] for e in i]} timeout@0+4 label@4+28, has --send_nl_msg")
        for n in NETD if kern else ():
            for fam in (2, 10):
                sizes = {(e[1], e[3]) for e in ext if e[0] == n and e[2] in (0, fam)}
                if not sizes:
                    continue  # Android 10 has a program for IPv4 and one for IPv6
                ours = {(r, (s + 7) & ~7) for (k, r), v in kern.items() if k == n for f, s in v if f in (0, 1, fam)}
                revs = {r for r, _ in sizes} & {r for r, _ in ours}
                if n in ("rpfilter", "icmp6") and fam == 2:
                    continue  # netd uses them for IPv6 only
                # iptables takes the highest revision that the kernel knows
                r = max(revs, default=None)
                ok = r is not None and {s for k, s in sizes if k == r} == {s for k, s in ours if k == r}
                if not ok:
                    check(False, f"{path}: {n} {FAM[fam]}: iptables {sorted(sizes)}, kernel {sorted(ours)}")
        if kern:
            check(not bad, f"{path}: the {len(NETD)} extensions that netd uses fit our kernel (highest revision both know, same size)")
    return bad != 0


if __name__ == "__main__":
    sys.exit(main())
