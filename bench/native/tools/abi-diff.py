#!/usr/bin/env python3
# abi-diff.py - G0C lib.abi 的云端比较工具（python3 -I，只用标准库）。
#
# 手机端 gpuabi.c 只把「厂商闭包需要、手机自己的 libc / libc++ / libm / libdl 提供的符号」以 40 位 FNV-1a 哈希
# 写进日志（B 层：lib.abi.sh.<c|x|m|d>.NN，条目 = <h10 10hex><users 1hex(封顶15)><first 3hex>，first = lib.abi.lib.NNN 的序号）。
# 本工具读那份日志，对客户机（例如云端 A14 镜像里的 libc / libc++ / libm / libdl）的 .dynsym 已定义符号做同一哈希，
# 求差集：手机要的、客户机没有的 = 缺口。哈希不可逆，名字靠「名字词典」反查（NDK 桩 / abi_intro.h / 客户机自己 / --names 文件）。
#
#   abi-diff.py diff   LOG --guest PATH... [--ndk DIR] [--intro abi_intro.h] [--names FILE]... [--json OUT] [--limit N] [--demangle]
#                          LOG = gpu-g0c-*.txt（或只含 lib.abi 行的摘录）；PATH = 客户机库文件或目录（目录里取
#                          libc.so libm.so libdl.so libc++.so libdl_android.so ld-android.so，加上显式给的文件）
#   abi-diff.py exports ELF...        每个库打印 已定义符号数 / 集合哈希（和 ref_hash.py --set 一致）
#   abi-diff.py inspect ELF...        打印每个库的 PT_TLS / RELR 种类 / hash 种类 / 版本节点 / android ident API
#   abi-diff.py relr-retag IN OUT     把 DT_RELR(36)/DT_RELRSZ(35)/DT_RELRENT(37) 改标成 Android 私有常量
#                                     0x6fffe000/1/3（编码完全相同；给 API 28-29 的旧客户机用，只改用户自己的拷贝）
#   abi-diff.py selftest              内置自检（造假日志 + 假 ELF；和 ref_hash.py 逐项对拍）
#
# 退出码：diff 有缺口时 0（缺口是结果不是错误）；参数 / 文件错误 2；selftest 失败 1。
import os
import re
import struct
import subprocess
import sys

OFF = 0xCBF29CE484222325
PRIME = 0x100000001B3
M64 = (1 << 64) - 1
M40 = (1 << 40) - 1
CLASS_LIB = {"c": "libc.so", "x": "libc++.so", "m": "libm.so", "d": "libdl.so"}
LIB_CLASS = {v: k for k, v in CLASS_LIB.items()}
DEFAULT_GUEST = ("libc.so", "libm.so", "libdl.so", "libc++.so", "libdl_android.so", "ld-android.so")

# DT_* 常量
DT_NULL, DT_NEEDED, DT_HASH, DT_STRTAB, DT_SYMTAB, DT_STRSZ, DT_SONAME = 0, 1, 4, 5, 6, 10, 14
DT_FLAGS, DT_RELRSZ, DT_RELR, DT_RELRENT, DT_FLAGS_1 = 30, 35, 36, 37, 0x6FFFFFFB
DT_GNU_HASH, DT_VERDEF, DT_VERDEFNUM = 0x6FFFFEF5, 0x6FFFFFFC, 0x6FFFFFFD
DT_ANDROID_REL, DT_ANDROID_RELA = 0x60000010, 0x60000011
DT_ANDROID_RELR, DT_ANDROID_RELRSZ, DT_ANDROID_RELRENT = 0x6FFFE000, 0x6FFFE001, 0x6FFFE003
PT_LOAD, PT_DYNAMIC, PT_NOTE, PT_TLS = 1, 2, 4, 7


class Fatal(Exception):
    pass


def fnv64(b):
    h = OFF
    for c in b:
        h ^= c
        h = (h * PRIME) & M64
    return h


def h40(name):
    return fnv64(name.encode("latin-1", "replace")) & M40  # gpuabi.c hashes the raw bytes; latin-1 round-trips them 1:1


def set_hash(h40s):
    """和 gpuabi.c hset48(.., bits40=1) / ref_hash.py set_hash 一致：升序去重，各按 5 字节大端拼接，FNV-1a 64，低 40 位。"""
    u = sorted(set(h40s))
    return fnv64(b"".join(struct.pack(">Q", v)[3:] for v in u)) & M40, len(u)


# ---------------------------------------------------------------- ELF 读取
class Elf:
    """最小 ELF64 / aarch64（也容忍其他 e_machine，只用于读 .dynsym）读取器。"""

    def __init__(self, path):
        self.path = path
        with open(path, "rb") as f:
            self.d = f.read()
        d = self.d
        if len(d) < 64 or d[:4] != b"\x7fELF" or d[4] != 2 or d[5] != 1:
            raise Fatal("%s: not an ELF64 little-endian file" % path)
        (self.e_type, self.machine, _v, _entry, self.phoff, self.shoff, _fl, _eh, self.phentsize, self.phnum, self.shentsize, self.shnum,
         _shstr) = struct.unpack_from("<HHIQQQIHHHHHH", d, 16)
        if self.phentsize != 56 or self.phnum > 256:
            raise Fatal("%s: bad program header table" % path)
        self.ph = []
        for i in range(self.phnum):
            o = self.phoff + i * 56
            if o + 56 > len(d):
                raise Fatal("%s: truncated program headers" % path)
            self.ph.append(struct.unpack_from("<IIQQQQQQ", d, o))  # type flags off vaddr paddr filesz memsz align
        self.dyn = self._dynamic()

    def v2o(self, va):
        for p in self.ph:
            if p[0] == PT_LOAD and p[3] <= va < p[3] + p[5]:
                return p[2] + (va - p[3])
        raise Fatal("%s: vaddr 0x%x not in any PT_LOAD" % (self.path, va))

    def _dynamic(self):
        out = []
        for p in self.ph:
            if p[0] != PT_DYNAMIC:
                continue
            for o in range(p[2], min(p[2] + p[5], len(self.d) - 15), 16):
                t, v = struct.unpack_from("<qQ", self.d, o)
                out.append((t, v))
                if t == DT_NULL:
                    break
            break
        return out

    def tag(self, t):
        for k, v in self.dyn:
            if k == t:
                return v
        return None

    def tags(self, t):
        return [v for k, v in self.dyn if k == t]

    def _cstr(self, strtab_off, strsz, off):
        if off >= strsz:
            return None
        a = strtab_off + off
        z = self.d.find(b"\0", a, strtab_off + strsz)
        if z < 0:
            return None
        return self.d[a:z].decode("latin-1")  # raw bytes 1:1 (same bytes gpuabi.c hashes)

    def _sections(self):
        if not self.shoff or self.shentsize != 64 or self.shnum > 4096 or self.shoff + self.shnum * 64 > len(self.d):
            return []
        return [struct.unpack_from("<IIQQQQIIQQ", self.d, self.shoff + i * 64) for i in range(self.shnum)]  # name type flags addr off size link info align entsize

    def dynsym_count(self):
        for s in self._sections():
            if s[1] == 11:  # SHT_DYNSYM
                return s[5] // 24
        h = self.tag(DT_HASH)
        if h is not None:
            return struct.unpack_from("<I", self.d, self.v2o(h) + 4)[0]
        g = self.tag(DT_GNU_HASH)
        if g is not None:  # 遍历 DT_GNU_HASH：最大 bucket 起点之后的链走到结尾位
            o = self.v2o(g)
            nb, symoff, bloom, _sh = struct.unpack_from("<IIII", self.d, o)
            bk = o + 16 + bloom * 8
            ch = bk + nb * 4
            mx = max(struct.unpack_from("<%dI" % nb, self.d, bk)) if nb else 0
            if mx < symoff:
                return symoff
            i = mx - symoff
            while not (struct.unpack_from("<I", self.d, ch + i * 4)[0] & 1):
                i += 1
                if ch + i * 4 + 4 > len(self.d):
                    raise Fatal("%s: DT_GNU_HASH chain runs past end of file" % self.path)
            return symoff + i + 1
        raise Fatal("%s: no_dynsym" % self.path)

    def symbols(self):
        """[(name, bind, type, shndx)]（含未定义）；只用 .dynsym。"""
        symoff = self.tag(DT_SYMTAB)
        stroff = self.tag(DT_STRTAB)
        strsz = self.tag(DT_STRSZ)
        if symoff is None or stroff is None or strsz is None:
            raise Fatal("%s: no DT_SYMTAB/DT_STRTAB" % self.path)
        so, to = self.v2o(symoff), self.v2o(stroff)
        n = self.dynsym_count()
        if n > 200000 or so + n * 24 > len(self.d):
            raise Fatal("%s: dynsym out of range" % self.path)
        res = []
        for k in range(1, n):
            nm, info, _oth, shndx, _val, _sz = struct.unpack_from("<IBBHQQ", self.d, so + k * 24)
            if nm == 0:
                continue
            s = self._cstr(to, strsz, nm)
            if s is None:
                continue
            res.append((s, info >> 4, info & 15, shndx))
        return res

    def defined(self):
        """gpuabi.c 的「域」口径：GLOBAL/WEAK，shndx!=0，类型 NOTYPE/OBJECT/FUNC/TLS/IFUNC。"""
        return {s for (s, b, t, x) in self.symbols() if b in (1, 2) and x != 0 and t in (0, 1, 2, 6, 10)}

    def verdefs(self):
        va = self.tag(DT_VERDEF)
        num = self.tag(DT_VERDEFNUM)
        stroff, strsz = self.tag(DT_STRTAB), self.tag(DT_STRSZ)
        if va is None or not num or stroff is None:
            return []
        out, o = [], self.v2o(va)
        to = self.v2o(stroff)
        for _ in range(min(num, 256)):
            _ver, flags, _ndx, cnt, _hash, aux, nxt = struct.unpack_from("<HHHHIII", self.d, o)
            if cnt:
                nm = struct.unpack_from("<I", self.d, o + aux)[0]
                s = self._cstr(to, strsz, nm)
                if s and not (flags & 1):  # VER_FLG_BASE 是文件名，不是版本节点
                    out.append(s)
            if not nxt:
                break
            o += nxt
        return out

    def android_api(self):
        for p in self.ph:
            if p[0] != PT_NOTE:
                continue
            b = self.d[p[2]:p[2] + min(p[5], 4096)]
            q = 0
            while q + 12 <= len(b):
                ns, ds, ty = struct.unpack_from("<III", b, q)
                q += 12
                nm = b[q:q + ns]
                q += (ns + 3) & ~3
                if nm == b"Android\0" and ty == 1 and ds >= 4:
                    return struct.unpack_from("<I", b, q)[0]
                q += (ds + 3) & ~3
        return None

    def info(self):
        has = lambda t: self.tag(t) is not None
        relr = "-"
        if has(DT_RELR):
            relr = "std"
        if has(DT_ANDROID_RELR):
            relr = "android" if relr == "-" else "both"
        fl1 = self.tag(DT_FLAGS_1) or 0
        fl = self.tag(DT_FLAGS) or 0
        return {
            "soname": self._soname(),
            "tls": any(p[0] == PT_TLS for p in self.ph),
            "tls_align": [p[7] for p in self.ph if p[0] == PT_TLS],
            "relr": relr,
            "apacked": has(DT_ANDROID_RELA) or has(DT_ANDROID_REL),
            "hash": "+".join(n for n, t in (("gnu", DT_GNU_HASH), ("sysv", DT_HASH)) if has(t)) or "none",
            "verdefs": self.verdefs(),
            "api": self.android_api(),
            "bind_now": bool((fl & 8) or (fl1 & 1)),
            "max_align": max([p[7] for p in self.ph if p[0] == PT_LOAD] or [0]),
            "needed": [self._cstr(self.v2o(self.tag(DT_STRTAB)), self.tag(DT_STRSZ), v) for v in self.tags(DT_NEEDED)],
        }

    def _soname(self):
        v = self.tag(DT_SONAME)
        if v is None or self.tag(DT_STRTAB) is None:
            return None
        return self._cstr(self.v2o(self.tag(DT_STRTAB)), self.tag(DT_STRSZ), v)


def retag_relr(src, dst):
    """DT_RELR/RELRSZ/RELRENT -> DT_ANDROID_RELR/RELRSZ/RELRENT（只改 .dynamic 里的 d_tag；其余字节不动）。返回改的项数。"""
    e = Elf(src)
    if e.tag(DT_ANDROID_RELR) is not None and e.tag(DT_RELR) is None:
        raise Fatal("%s: already uses Android RELR tags" % src)
    if e.tag(DT_RELR) is None:
        raise Fatal("%s: no DT_RELR" % src)
    d = bytearray(e.d)
    n = 0
    for p in e.ph:
        if p[0] != PT_DYNAMIC:
            continue
        for o in range(p[2], p[2] + p[5] - 15, 16):
            t = struct.unpack_from("<q", d, o)[0]
            m = {DT_RELR: DT_ANDROID_RELR, DT_RELRSZ: DT_ANDROID_RELRSZ, DT_RELRENT: DT_ANDROID_RELRENT}.get(t)
            if m is not None:
                struct.pack_into("<q", d, o, m)
                n += 1
            if t == DT_NULL:
                break
    with open(dst, "wb") as f:
        f.write(d)
    return n


# ---------------------------------------------------------------- 日志解析
RE_SH = re.compile(r"lib\.abi\.sh\.([cxmd])\.(\d+)\s+e=([0-9a-f,]*)")
RE_SHS = re.compile(r"lib\.abi\.shs\.([cxmd])\s+(.*)")
RE_LIB = re.compile(r"lib\.abi\.lib\.(\d+)\s+(.*)")
RE_ID = re.compile(r"\bG0 (?:PASS|FAIL|INFO|SKIP) (lib\.abi\.[A-Za-z0-9.]+)(?: (.*))?$")


def kv(s):
    d = {}
    for t in (s or "").split():
        if "=" in t:
            k, v = t.split("=", 1)
            d[k] = v
    return d


class Digest:
    def __init__(self):
        self.ent = {c: {} for c in "cxmd"}  # class -> {h40: (users, first)}
        self.hdr = {}  # class -> {n, h}
        self.libs = {}  # rank -> kv
        self.sum = {}  # sum / sum2 / sum3 合并
        self.un = []  # (lib, sym) 手机自己解不出的样本
        self.warn = []
        self.trunc = 0
        self.incomplete = False  # 日志被截断 / 条数或哈希对不上：缺口数是下界，退出码 3
        self.cap = False  # 日志里有 "truncated reason=file_cap"


def parse_log(path):
    D = Digest()
    seen_lines = {}
    with open(path, "r", encoding="utf-8", errors="replace") as f:
        for ln in f:
            ln = ln.rstrip("\r\n")
            m = RE_SH.search(ln)
            if m:
                c, no, body = m.group(1), int(m.group(2)), m.group(3)
                if (c, no) in seen_lines and seen_lines[(c, no)] != body:
                    D.warn.append("duplicate lib.abi.sh.%s.%02d with different content: later run wins, earlier entries of that class kept" % (c, no))
                seen_lines[(c, no)] = body
                for tok in body.split(","):
                    if not tok:
                        continue
                    if len(tok) != 14 or re.fullmatch(r"[0-9a-f]{14}", tok) is None:
                        D.warn.append("bad entry token %r in sh.%s.%02d (ignored)" % (tok[:20], c, no))
                        continue
                    D.ent[c][int(tok[:10], 16)] = (int(tok[10], 16), int(tok[11:], 16))
                continue
            if "truncated reason=file_cap" in ln:
                D.cap = True
            m = RE_SHS.search(ln)
            if m and "lib.abi.shs." in ln:
                D.hdr[m.group(1)] = kv(m.group(2))
                continue
            m = RE_LIB.search(ln)
            if m and "G0 " in ln:
                D.libs[int(m.group(1))] = kv(m.group(2))
                continue
            m = RE_ID.search(ln)
            if m:
                i, rest = m.group(1), m.group(2)
                if i in ("lib.abi.sum", "lib.abi.sum2", "lib.abi.sum3"):
                    D.sum.update(kv(rest))
                elif i.startswith("lib.abi.un."):
                    k = kv(rest)
                    if "lib" in k and "sym" in k:
                        D.un.append((k["lib"], k["sym"]))
                elif i == "lib.abi.sh.trunc":
                    D.trunc += int(kv(rest).get("dropped", "0") or 0)
    # 完整性
    for c in "cxmd":
        h = D.hdr.get(c)
        if h is None:
            if D.ent[c]:
                D.warn.append("class %s: entries present but no shs header" % c)
            continue
        n = int(h.get("n", "-1"))
        got = len(D.ent[c])
        if got != n:
            D.warn.append("class %s: shs says n=%d but %d entries parsed%s" % (c, n, got, " (log truncated: sh.trunc dropped=%d lines)" % D.trunc if D.trunc else ""))
            D.incomplete = True
        elif h.get("h"):
            hh, _ = set_hash(D.ent[c].keys())
            if "%010x" % hh != h["h"]:
                D.warn.append("class %s: set hash mismatch (shs h=%s, computed %010x): entries corrupted or from a different run" % (c, h["h"], hh))
                D.incomplete = True
    if D.cap:
        D.warn.insert(0, "LOG WAS CUT at the 150 KB file cap (G0 INFO truncated reason=file_cap): lines after the cut (lib.abi.sh.*, lib.abi.lib.NNN, sum3 ...) may be missing; every count below is a LOWER BOUND, not a final result")
        D.incomplete = True
    if not any(D.ent.values()) and not D.hdr:
        raise Fatal("%s: no lib.abi.sh / lib.abi.shs lines (was the abi stage run? G0C digest only has the summary?)" % path)
    return D


# ---------------------------------------------------------------- 名字词典
def norm_ndk_cxx(n):
    """NDK 的 libc++_shared 用 std::__ndk1，系统 libc++ 用 std::__1：改写 Itanium 修饰名里的 6__ndk1 -> 3__1。"""
    return n.replace("6__ndk1", "3__1") if "6__ndk1" in n else n


def load_intro(path):
    out = {}
    with open(path, "r", encoding="utf-8", errors="replace") as f:
        for ln in f:
            m = re.match(r'\s*\{\s*"([^"]+)",\s*(\d+),\s*(\d+)\s*\}', ln)
            if m:
                out[m.group(1)] = int(m.group(2))
    return out


def build_dict(guest_names, ndk, intro, name_files):
    """h40 -> (name, api_or_None, source)。优先级：NDK 最早 API > intro > --names > 客户机自己。"""
    dic = {}

    def add(n, api, src):
        k = h40(n)
        old = dic.get(k)
        if old is None or (old[1] is None and api is not None) or (api is not None and old[1] is not None and api < old[1]):
            dic[k] = (n, api, src)

    for n in guest_names:
        add(n, None, "guest")
    if ndk:
        for api in range(21, 40):
            for lib in ("libc.so", "libm.so", "libdl.so"):
                p = os.path.join(ndk, str(api), lib)
                if os.path.isfile(p):
                    try:
                        for n in Elf(p).defined():
                            add(n, api, "ndk%d/%s" % (api, lib))
                    except Fatal:
                        pass
        p = os.path.join(ndk, "libc++_shared.so")
        if os.path.isfile(p):
            try:
                for n in Elf(p).defined():
                    add(norm_ndk_cxx(n), None, "ndk/libc++_shared(__ndk1->__1)")
            except Fatal:
                pass
    if intro:
        for n, api in load_intro(intro).items():
            add(n, api, "abi_intro.h")
    for nf in name_files or []:
        with open(nf, "r", encoding="utf-8", errors="replace") as f:
            for ln in f:
                ln = ln.strip()
                if ln and not ln.startswith("#"):
                    add(ln.split()[0], None, "names:" + os.path.basename(nf))
    return dic


# ---------------------------------------------------------------- diff
def collect_guest(paths):
    files = []
    for p in paths:
        if os.path.isdir(p):
            for n in DEFAULT_GUEST:
                q = os.path.join(p, n)
                if os.path.isfile(q):
                    files.append(q)
            # 目录里的子目录不递归取，防止把整个 /system 拉进来
        elif os.path.isfile(p):
            files.append(p)
        else:
            raise Fatal("guest path not found: %s" % p)
    if not files:
        raise Fatal("no guest libraries found (need libc.so libc++.so libm.so libdl.so)")
    guest = {}  # path -> (class, set(names), set(h40))
    for q in files:
        e = Elf(q)
        names = e.defined()
        base = os.path.basename(q)
        guest[q] = (LIB_CLASS.get(base, "o"), names, {h40(n) for n in names}, e.verdefs())
    return guest


def do_diff(log, guest_paths, ndk=None, intro=None, names=None, limit=40, demangle=False):
    D = parse_log(log)
    G = collect_guest(guest_paths)
    all_h = {}
    all_lib = {}
    for q, (cl, _n, hs, _v) in G.items():
        for h in hs:
            all_h.setdefault(h, set()).add(cl)
            all_lib.setdefault(h, set()).add(os.path.basename(q))
    gnames = set()
    for (_c, ns, _h, _v) in G.values():
        gnames |= ns
    dic = build_dict(gnames, ndk, intro, names)
    rankname = {r: v.get("n", "?") for r, v in D.libs.items()}
    res = {"classes": {}, "incomplete": D.incomplete, "warn": list(D.warn), "guest": {os.path.basename(q): {"class": c, "defined": len(n)} for q, (c, n, _h, _v) in G.items()}}
    miss_total = 0
    for c in "cxmd":
        ent = D.ent[c]
        have = {h for h in ent if c in all_h.get(h, set())}
        moved = {h for h in ent if h not in have and h in all_h}
        miss = sorted((h for h in ent if h not in all_h), key=lambda h: (-ent[h][0], ent[h][1], h))
        rows = []
        for h in miss:
            nm, api, src = dic.get(h, (None, None, None))
            rows.append({"h": "%010x" % h, "users": ent[h][0], "users_capped": ent[h][0] >= 15, "first": ent[h][1], "first_lib": rankname.get(ent[h][1], "?"), "name": nm, "api": api, "src": src})
        res["classes"][c] = {"lib": CLASS_LIB[c], "digest_n": len(ent), "present": len(have), "present_elsewhere": len(moved), "missing": len(miss), "rows": rows,
                             "moved": [{"h": "%010x" % h, "in": sorted(all_lib[h]), "name": dic.get(h, (None,))[0], "users": ent[h][0]} for h in sorted(moved)]}
        miss_total += len(miss)
    res["missing_total"] = miss_total
    # 版本节点（sum3 vers=NAME:cnt,...）
    vers = D.sum.get("vers")
    vr = []
    if vers and vers != "-":
        # 版本节点要看所有客户机库（libc / libm / libdl / libdl_android ...）：LIBC_OMR1 之类在 libdl 里，不在 libc 里
        gv = {}
        for q, (c, _n, _h, vd) in G.items():
            for v in vd:
                gv.setdefault(v, []).append(os.path.basename(q))
        for t in vers.split(","):
            nm = t.split(":")[0]
            vr.append({"version": nm, "in_guest_libs": sorted(gv[nm]) if nm in gv else ([] if gv else None)})
    res["vers"] = vr
    for k in ("ll_max", "ll_by", "relr_std", "relr_android", "apacked", "tls", "unres_phone", "sys_und_unique", "by_prov"):
        if k in D.sum:
            res.setdefault("phone_summary", {})[k] = D.sum[k]
    res["libs_flags"] = {"relr_std": sum(1 for v in D.libs.values() if v.get("relr") == "s"), "relr_android": sum(1 for v in D.libs.values() if v.get("relr") == "a"),
                         "tls": sum(1 for v in D.libs.values() if v.get("tls") == "1"), "bad": sum(1 for v in D.libs.values() if "bad" in v), "n": len(D.libs)}
    res["unres_samples"] = D.un[:40]
    res["bad_libs"] = [{"rank": r, "lib": v.get("n", "?"), "reason": v.get("bad")} for r, v in sorted(D.libs.items()) if "bad" in v]
    return res, D


def cxxfilt(names):
    try:
        p = subprocess.run(["c++filt"], input="\n".join(names) + "\n", capture_output=True, text=True, timeout=20)
        o = p.stdout.splitlines()
        return dict(zip(names, o)) if len(o) == len(names) else {}
    except Exception:
        return {}


def render(res, limit, demangle):
    L = []
    L.append("guest libs: " + ", ".join("%s(%s,%d syms)" % (k, v["class"], v["defined"]) for k, v in sorted(res["guest"].items())))
    for c in "cxmd":
        r = res["classes"][c]
        L.append("")
        L.append("[%s] phone %-10s digest %4d | guest has %4d | defined in another guest lib %3d | MISSING %3d" % (c, r["lib"], r["digest_n"], r["present"], r["present_elsewhere"], r["missing"]))
        rows = r["rows"][:limit]
        dm = cxxfilt([x["name"] for x in rows if x["name"]]) if demangle else {}
        for x in rows:
            nm = x["name"] or "?(hash only)"
            L.append("    %s users=%s%d first=#%d(%s) api=%s %s%s" % (x["h"], ">=" if x["users_capped"] else "", x["users"], x["first"], x["first_lib"], x["api"] if x["api"] else "-", nm,
                                                                   ("  # " + dm[x["name"]]) if x["name"] in dm and dm[x["name"]] != x["name"] else ""))
        if len(r["rows"]) > limit:
            L.append("    ... %d more (use --limit or --json)" % (len(r["rows"]) - limit))
        for x in r["moved"][:limit]:
            L.append("    (elsewhere) %s users=%d defined only in: %s%s" % (x["h"], x["users"], ",".join(x["in"][:4]), " " + x["name"] if x["name"] else ""))
    L.append("")
    L.append("TOTAL missing in guest: %d%s" % (res["missing_total"], "  (INCOMPLETE LOG: lower bound, exit code 3)" if res.get("incomplete") else ""))
    L.append("note: TOTAL is a lower bound: the digest omits weak undefined imports, the 'other' provider class and libs the phone could not parse; "
             "presence/absence is a 40-bit name-hash match (false 'present' ~1e-6) and a dictionary name for a hash is a hit, not proof")
    if res["vers"]:
        L.append("version nodes the phone libs import: " + ", ".join("%s%s" % (v["version"], "" if v["in_guest_libs"] is None else (" (guest: %s)" % ",".join(v["in_guest_libs"]) if v["in_guest_libs"] else " (guest libs: NO)")) for v in res["vers"]))
    if res.get("phone_summary"):
        L.append("phone summary: " + " ".join("%s=%s" % kv_ for kv_ in sorted(res["phone_summary"].items())))
    lf = res["libs_flags"]
    L.append("phone closure: %d libs listed, std RELR %d, Android RELR %d, PT_TLS %d, unparsed %d" % (lf["n"], lf["relr_std"], lf["relr_android"], lf["tls"], lf["bad"]))
    if res.get("bad_libs"):
        L.append("libs the phone could not parse (their imports are NOT in the digest): " + ", ".join("#%d %s(%s)" % (b["rank"], b["lib"], b["reason"]) for b in res["bad_libs"]))
    for w in res["warn"]:
        L.append("WARNING: " + w)
    return "\n".join(L)


# ---------------------------------------------------------------- 自检
def _mk_fake_elf(path, defs, soname=None, relr=None, tls=False, verdefs=None):
    """极小 ELF64/aarch64 共享库：只有 PT_LOAD + PT_DYNAMIC(+PT_TLS) 与 .dynsym/.dynstr/DT_HASH，没有节头。"""
    names = [""] + sorted(defs)
    strt = b"\0"
    offs = {}
    for n in names[1:]:
        offs[n] = len(strt)
        strt += n.encode() + b"\0"
    so = len(strt)
    strt += (soname or os.path.basename(path)).encode() + b"\0"
    nsym = len(names)
    sym = b"\0" * 24
    for n in names[1:]:
        sym += struct.pack("<IBBHQQ", offs[n], (1 << 4) | 2, 0, 1, 0x1000, 8)
    hashb = struct.pack("<II", 1, nsym) + struct.pack("<I", 0) + struct.pack("<%dI" % nsym, *([0] * nsym))
    base = 64 + 56 * (3 if tls else 2)
    strt_o = (base + 7) & ~7
    sym_o = (strt_o + len(strt) + 7) & ~7
    hash_o = (sym_o + len(sym) + 7) & ~7
    dyn_o = (hash_o + len(hashb) + 15) & ~15
    dyn = [(DT_SONAME, so), (DT_STRTAB, strt_o), (DT_SYMTAB, sym_o), (DT_STRSZ, len(strt)), (11, 24), (DT_HASH, hash_o)]
    if relr == "std":
        dyn += [(DT_RELR, 0x100), (DT_RELRSZ, 16), (DT_RELRENT, 8)]
    elif relr == "android":
        dyn += [(DT_ANDROID_RELR, 0x100), (DT_ANDROID_RELRSZ, 16), (DT_ANDROID_RELRENT, 8)]
    dyn.append((DT_NULL, 0))
    dynb = b"".join(struct.pack("<qQ", t, v) for t, v in dyn)
    total = dyn_o + len(dynb)
    buf = bytearray(total)
    buf[0:16] = b"\x7fELF\x02\x01\x01" + b"\0" * 9
    struct.pack_into("<HHIQQQIHHHHHH", buf, 16, 3, 183, 1, 0, 64, 0, 0, 64, 56, 3 if tls else 2, 64, 0, 0)
    struct.pack_into("<IIQQQQQQ", buf, 64, PT_LOAD, 5, 0, 0, 0, total, total, 0x1000)
    struct.pack_into("<IIQQQQQQ", buf, 64 + 56, PT_DYNAMIC, 6, dyn_o, dyn_o, dyn_o, len(dynb), len(dynb), 8)
    if tls:
        struct.pack_into("<IIQQQQQQ", buf, 64 + 112, PT_TLS, 4, 0, 0x2000, 0x2000, 0, 8, 8)
    buf[strt_o:strt_o + len(strt)] = strt
    buf[sym_o:sym_o + len(sym)] = sym
    buf[hash_o:hash_o + len(hashb)] = hashb
    buf[dyn_o:dyn_o + len(dynb)] = dynb
    with open(path, "wb") as f:
        f.write(buf)


def selftest(work, ref_hash_py):
    fails = [0]

    def ok(c, msg):
        print(("ok   " if c else "FAIL ") + msg)
        if not c:
            fails[0] += 1

    os.makedirs(work, exist_ok=True)
    # 1. 哈希：标准 FNV-1a 向量 + 与 ref_hash.py 对拍
    ok(fnv64(b"") == 0xCBF29CE484222325 and fnv64(b"a") == 0xAF63DC4C8601EC8C and fnv64(b"foobar") == 0x85944171F73967E8, "FNV-1a 64 标准向量")
    if ref_hash_py and os.path.isfile(ref_hash_py):
        for n in ("pthread_cond_clockwait", "_ZNSt3__122__libcpp_verbose_abortEPKcz", "memcpy"):
            o = subprocess.run([sys.executable, "-I", ref_hash_py, "--h10", n], capture_output=True, text=True).stdout.split()
            ok(len(o) == 3 and o[2] == "%010x" % h40(n), "h40(%s) == ref_hash.py --h10" % n)
        names = ["memcpy", "pthread_cond_clockwait", "malloc"]
        o = subprocess.run([sys.executable, "-I", ref_hash_py, "--set"], input="\n".join(names) + "\n", capture_output=True, text=True).stdout
        d = dict(t.split("=") for t in o.split())
        hh, n = set_hash([h40(x) for x in names])
        ok(d.get("h40") == "%010x" % hh and d.get("n") == str(n), "set_hash == ref_hash.py --set (h40=%s)" % d.get("h40"))
    else:
        print("skip ref_hash.py 对拍（没给路径）")
    # 2. 假客户机 + 假日志（made-up，不含任何真实厂商数据）
    G = os.path.join(work, "guest")
    os.makedirs(G, exist_ok=True)
    _mk_fake_elf(G + "/libc.so", ["memcpy", "malloc", "pthread_cond_timedwait"], relr="std")
    _mk_fake_elf(G + "/libc++.so", ["_ZNSt3__112__next_primeEm", "__cxa_demangle"], relr="android")
    _mk_fake_elf(G + "/libm.so", ["sinf"])
    _mk_fake_elf(G + "/libdl.so", ["dlopen"], tls=True)
    phone = {"c": ["memcpy", "malloc", "pthread_cond_clockwait", "android_fdsan_close_with_tag", "pthread_cond_timedwait"],
             "x": ["_ZNSt3__112__next_primeEm", "_ZNSt3__122__libcpp_verbose_abortEPKcz"], "m": ["sinf", "sincosf"], "d": ["dlopen", "dl_unwind_find_exidx"]}
    users = {"memcpy": 20, "malloc": 3, "pthread_cond_clockwait": 2, "android_fdsan_close_with_tag": 1, "pthread_cond_timedwait": 1, "_ZNSt3__112__next_primeEm": 4,
             "_ZNSt3__122__libcpp_verbose_abortEPKcz": 8, "sinf": 1, "sincosf": 2, "dlopen": 5, "dl_unwind_find_exidx": 1}
    lines = ["# made-up log fixture", "G0 PASS lib.abi.sum total=3 parsed=3"]
    lines.append("G0 INFO lib.abi.sum3 sys_und_total=40 sys_und_unique=11 by_prov=c:5,x:2,m:2,d:2,o:0 vers=LIBC:30,LIBC_V:2,LIBC_N:1")
    for i, nm in enumerate(("libfoo.so", "libbar.so", "libbaz.so"), 1):
        lines.append("G0 INFO lib.abi.lib.%03d n=%s sz=1000 note=36 ll=21 relr=%s tls=0 al=16384 und=3 sys=3 unres=0 weak=0 h=000000000000" % (i, nm, "s" if i < 3 else "a"))
    for c in "cxmd":
        hs = sorted(h40(n) for n in phone[c])
        hh, n = set_hash(hs)
        lines.append("G0 INFO lib.abi.shs.%s n=%d h=%010x chunks=1" % (c, n, hh))
        by = {h40(n): n for n in phone[c]}
        lines.append("G0 INFO lib.abi.sh.%s.01 e=%s" % (c, ",".join("%010x%x%03x" % (h, min(users[by[h]], 15), 1 + (h % 3)) for h in hs)))
    lines.append("G0 INFO lib.abi.lib.004 n=libbad.so sz=99 bad=elf_err")
    lines.append("G0 done checks=1 pass=1 fail=0 skip=0")
    lf = os.path.join(work, "fixture.log")
    with open(lf, "w") as f:
        f.write("\n".join("[01:02:03] " + l if i % 2 else l for i, l in enumerate(lines)) + "\n")  # 一半行带前缀：解析必须容忍
    res, _D = do_diff(lf, [G], names=None)
    ok(res["warn"] == [], "无告警（集合哈希 / 条数与 shs 头一致）: %s" % res["warn"])
    ok(not res["incomplete"], "完整日志 incomplete=False")
    # 被 150 KB 截断的日志：必须给出醒目告警并标 incomplete（退出码 3）
    cf = os.path.join(work, "fixture-cut.log")
    with open(cf, "w") as f:
        f.write(open(lf).read() + "G0 INFO truncated reason=file_cap\n")
    resc, _ = do_diff(cf, [G], names=None)
    ok(resc["incomplete"] and any("CUT" in w for w in resc["warn"]), "file_cap 截断 -> incomplete + 告警")
    ok(main(["diff", cf, "--guest", G]) == 3, "截断日志退出码 3")
    ok(h40("memcpy") == fnv64(b"memcpy") & M40 and h40("caf\xe9") == fnv64(b"caf\xe9") & M40, "哈希按原始字节（latin-1 往返）")
    cm = {c: res["classes"][c] for c in "cxmd"}
    ok(cm["c"]["missing"] == 2 and cm["x"]["missing"] == 1 and cm["m"]["missing"] == 1 and cm["d"]["missing"] == 1, "缺口个数 c=2 x=1 m=1 d=1 (%s)" % {c: cm[c]["missing"] for c in "cxmd"})
    ok(cm["c"]["present"] == 3 and cm["x"]["present"] == 1, "存在个数 c=3 x=1")
    ok(cm["c"]["rows"][0]["users"] == 2 and cm["c"]["rows"][0]["h"] == "%010x" % h40("pthread_cond_clockwait"), "缺口按 users 降序：pthread_cond_clockwait(2) 在前")
    ok(cm["c"]["rows"][0]["first_lib"] in ("libfoo.so", "libbar.so", "libbaz.so"), "first 序号映射到库名")
    ok(res["bad_libs"] == [{"rank": 4, "lib": "libbad.so", "reason": "elf_err"}] and "libbad.so(elf_err)" in render(res, 5, False), "lib.abi.lib 的 bad= 行被列出")
    ok(res["vers"][0]["version"] == "LIBC" and res["libs_flags"]["relr_std"] == 2 and res["libs_flags"]["relr_android"] == 1, "版本节点 / relr 统计来自 lib.abi.lib 行")
    # 3. 名字词典（--names）能把哈希还原成名字；别的库里有 -> present_elsewhere
    nf = os.path.join(work, "names.txt")
    with open(nf, "w") as f:
        f.write("# names\npthread_cond_clockwait\n_ZNSt3__122__libcpp_verbose_abortEPKcz\nsincosf\n")
    res2, _ = do_diff(lf, [G], names=[nf])
    nm = {r["h"]: r["name"] for r in res2["classes"]["c"]["rows"] + res2["classes"]["x"]["rows"] + res2["classes"]["m"]["rows"]}
    ok(nm.get("%010x" % h40("pthread_cond_clockwait")) == "pthread_cond_clockwait" and nm.get("%010x" % h40("sincosf")) == "sincosf", "--names 反查哈希 -> 名字")
    ok(any(r["name"] is None for r in res2["classes"]["c"]["rows"]), "名字词典里没有的缺口只给哈希")
    _mk_fake_elf(G + "/libextra.so", ["android_fdsan_close_with_tag"])
    res3, _ = do_diff(lf, [G, G + "/libextra.so"], names=[nf])
    ok(res3["classes"]["c"]["missing"] == 1 and res3["classes"]["c"]["present_elsewhere"] == 1, "别的客户机库里有 -> present_elsewhere，不算缺口")
    # 4. 损坏检测：改一个条目 -> 集合哈希不符；截断 -> 条数不符
    txt = open(lf).read()
    bad = txt.replace("%010x" % h40("memcpy"), "%010x" % (h40("memcpy") ^ 1), 1)
    bf = os.path.join(work, "bad.log")
    open(bf, "w").write(bad)
    _r, D = do_diff(bf, [G])
    ok(any("set hash mismatch" in w for w in D.warn), "条目被改 -> set hash mismatch 告警")
    tf = os.path.join(work, "trunc.log")
    open(tf, "w").write("\n".join(l for l in txt.splitlines() if "lib.abi.sh.x.01" not in l) + "\n")
    _r, D = do_diff(tf, [G])
    ok(any("class x" in w and "n=2" in w for w in D.warn), "丢一行 -> 条数与 shs 不符告警")
    nf2 = os.path.join(work, "empty.log")
    open(nf2, "w").write("G0 PASS lib.abi.sum total=1\n")
    try:
        do_diff(nf2, [G])
        ok(False, "没有 sh 行应报错")
    except Fatal as e:
        ok("no lib.abi.sh" in str(e), "没有 sh 行 -> 明确报错")
    # 5. ELF 读取 / inspect / retag
    e = Elf(G + "/libc.so")
    ok(e.defined() == {"memcpy", "malloc", "pthread_cond_timedwait"} and e.info()["relr"] == "std", "假 libc: 导出集合 + relr=std")
    ok(Elf(G + "/libdl.so").info()["tls"] is True, "PT_TLS 检测")
    out = os.path.join(work, "libc.retag.so")
    n = retag_relr(G + "/libc.so", out)
    e2 = Elf(out)
    ok(n == 3 and e2.info()["relr"] == "android" and e2.tag(DT_RELR) is None and e2.defined() == e.defined(), "relr-retag：3 项改标，符号不变")
    ok(open(G + "/libc.so", "rb").read() != open(out, "rb").read() and len(open(out, "rb").read()) == len(open(G + "/libc.so", "rb").read()), "retag 只改字节不改长度，原文件不动")
    try:
        retag_relr(out, os.path.join(work, "x.so"))
        ok(False, "已是 Android 标签应拒绝")
    except Fatal:
        ok(True, "已是 Android 标签 -> 拒绝重复 retag")
    # 6. norm_ndk_cxx
    ok(norm_ndk_cxx("_ZNSt6__ndk112__next_primeEm") == "_ZNSt3__112__next_primeEm", "NDK __ndk1 -> 系统 __1 的名字改写")
    # 7. render 不崩
    txt = render(res2, 10, False)
    ok("TOTAL missing in guest: 5" in txt, "render：TOTAL missing = 5")
    print("abi-diff selftest: %s" % ("FAILED (%d)" % fails[0] if fails[0] else "all ok"))
    return 1 if fails[0] else 0


# ---------------------------------------------------------------- CLI
def main(a):
    if not a or a[0] in ("-h", "--help"):
        sys.stdout.write(__doc__ or "")
        return 2
    cmd = a[0]
    try:
        if cmd == "selftest":
            work = a[1] if len(a) > 1 else os.path.join(os.environ.get("TMPDIR", "/tmp"), "abi-diff-selftest")
            rh = os.path.join(os.path.dirname(os.path.abspath(__file__)), "ref_hash.py")
            return selftest(work, rh)
        if cmd == "exports":
            for p in a[1:]:
                e = Elf(p)
                ns = e.defined()
                hh, n = set_hash([h40(x) for x in ns])
                print("%s defined=%d h40=%010x" % (p, n, hh))
            return 0
        if cmd == "inspect":
            for p in a[1:]:
                i = Elf(p).info()
                print("%s soname=%s relr=%s apacked=%d tls=%s%s hash=%s api=%s bind_now=%d max_align=%d needed=%s verdefs=%s" % (
                    p, i["soname"], i["relr"], i["apacked"], "yes" if i["tls"] else "no", ("(align %s)" % ",".join(map(str, i["tls_align"]))) if i["tls"] else "",
                    i["hash"], i["api"], i["bind_now"], i["max_align"], ",".join(i["needed"]) or "-", ",".join(i["verdefs"]) or "-"))
            return 0
        if cmd == "relr-retag":
            if len(a) != 3:
                raise Fatal("usage: relr-retag IN OUT")
            n = retag_relr(a[1], a[2])
            print("%s -> %s: %d dynamic entries re-tagged (DT_RELR*->DT_ANDROID_RELR*)" % (a[1], a[2], n))
            return 0
        if cmd == "diff":
            log, guest, ndk, intro, names, jout, limit, dem = None, [], None, None, [], None, 40, False
            i = 1
            while i < len(a):
                x = a[i]
                if x == "--guest":
                    i += 1
                    while i < len(a) and not a[i].startswith("--"):
                        guest.append(a[i])
                        i += 1
                    continue
                if x in ("--ndk", "--intro", "--names", "--json", "--limit") and i + 1 < len(a):
                    v = a[i + 1]
                    if x == "--ndk":
                        ndk = v
                    elif x == "--intro":
                        intro = v
                    elif x == "--names":
                        names.append(v)
                    elif x == "--json":
                        jout = v
                    else:
                        limit = int(v)
                    i += 2
                    continue
                if x == "--demangle":
                    dem = True
                elif x.startswith("--"):
                    raise Fatal("unknown option " + x)
                elif log is None:
                    log = x
                else:
                    raise Fatal("unexpected argument " + x)
                i += 1
            if not log or not guest:
                raise Fatal("usage: diff LOG --guest PATH... [--ndk DIR] [--intro abi_intro.h] [--names FILE] [--json OUT] [--limit N] [--demangle]")
            res, _ = do_diff(log, guest, ndk, intro, names, limit, dem)
            print(render(res, limit, dem))
            if jout:
                import json
                with open(jout, "w") as f:
                    json.dump(res, f, indent=1)
            return 3 if res.get("incomplete") else 0
        raise Fatal("unknown command " + cmd)
    except Fatal as e:
        sys.stderr.write("abi-diff: %s\n" % e)
        return 2
    except (struct.error, IndexError, ValueError) as e:  # 畸形 ELF / 日志：不要甩 traceback
        sys.stderr.write("abi-diff: malformed input (%s: %s)\n" % (type(e).__name__, e))
        return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
