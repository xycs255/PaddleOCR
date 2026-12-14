#!/usr/bin/env python3
# gpuabi 云端自检（python3 -I）：造夹具 ELF、用 GA_ROOT 映射跑 host 版 gpuabi，逐项断言。
# 用法：gpuabi-selftest.py <ga-host> <mkelf> <ref_hash.py> <工作目录> <abi_intro.h>
import os, re, struct, subprocess, sys, time

GA, MK, RH, W, INTRO = sys.argv[1:6]
fails = 0
ASAN = dict(os.environ, ASAN_OPTIONS="handle_segv=0:handle_sigbus=0:allow_user_segv_handler=1:detect_leaks=0")


def ok(c, msg):
    global fails
    print(("ok   " if c else "FAIL ") + msg)
    if not c:
        fails += 1


def mk(path, *args):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    subprocess.run([MK, path, *args], check=True)


def run(root, maps_lines, budget=15000, env_extra=None, args=()):
    mp = os.path.join(W, "maps.txt")
    with open(mp, "w") as f:
        f.write("\n".join(maps_lines) + "\n")
    env = dict(ASAN, GA_ROOT=root)
    if env_extra:
        env.update(env_extra)
    t = time.time()
    p = subprocess.run([GA, mp, str(budget), *args], capture_output=True, text=True, env=env, timeout=60)
    return p, time.time() - t


def parse(out):
    d = {}
    lines = out.splitlines()
    for ln in lines:
        m = re.match(r"G0 (PASS|FAIL|INFO|SKIP) (\S+)(?: (.*))?$", ln)
        if not m:
            continue
        kv = {}
        for tok in (m.group(3) or "").split(" "):
            if "=" in tok:
                k, v = tok.split("=", 1)
                kv[k] = v
        e = d.setdefault(m.group(2), {})
        e.update(kv)
        rk = {"FAIL": 3, "SKIP": 2, "PASS": 1, "INFO": 0}
        if "_st" not in e or rk[m.group(1)] > rk[e["_st"]]:
            e["_st"] = m.group(1)
    return d, lines


def generic(p, lines, tag):
    ok(p.returncode == 0, tag + ": 退出码 0")
    ok(bool(lines) and lines[-1].startswith("G0 done "), tag + ": 末行 G0 done")
    ok(all(len(l) <= 200 for l in lines), tag + ": 每行 <= 200 字节")
    ok(all(re.fullmatch(r"[\x21-\x7e]+( [\x21-\x7e]+)*", l) for l in lines), tag + ": 全是可见 ASCII 且无连续空格")
    ok(len(lines) <= 520 and len(p.stdout.encode()) <= 64000, tag + ": 行数 / 字节在上限内 (%d, %d)" % (len(lines), len(p.stdout)))
    seen_info = False
    order = True
    for l in lines:
        if l.startswith("G0 INFO"):
            seen_info = True
        elif seen_info and (l.startswith("G0 FAIL") or l.startswith("G0 SKIP") or l.startswith("G0 PASS")):
            order = False
    ok(order, tag + ": FAIL/SKIP/PASS 行都在 INFO 之前")
    ok(p.stderr == "" or "AddressSanitizer" not in p.stderr, tag + ": 无 ASan 报错")


def h10(n):
    o = subprocess.run([sys.executable, "-I", RH, "--h10", n], capture_output=True, text=True).stdout.split()
    return o[2]


def sethash(names):
    o = subprocess.run([sys.executable, "-I", RH, "--set"], input="\n".join(names) + "\n", capture_output=True, text=True).stdout
    return dict(t.split("=") for t in o.split())


# ---- 0. 哈希测试向量 / abi_intro 断言 ----
p = subprocess.run([GA, "--selftest-hash"], capture_output=True, text=True)
ok(p.returncode == 0 and p.stdout.count(" ok") == 3, "--selftest-hash 退出 0，三个向量全对")
ok(subprocess.run([sys.executable, "-I", RH, "--vectors"], capture_output=True).returncode == 0, "ref_hash.py --vectors 全对")
intro = open(INTRO).read()
for name, api in (("pthread_cond_clockwait", 30), ("android_fdsan_close_with_tag", 29), ("android_fdsan_create_owner_tag", 29), ("ANativeWindow_setFrameRate", 30), ("AHardwareBuffer_getId", 31)):
    ok(re.search(r'\{ "%s", %d, \d+ \}' % (name, api), intro) is not None, "abi_intro: %s = API %d" % (name, api))

# ---- 1. 主夹具 ----
R = os.path.join(W, "r1")
V = R + "/vendor/lib64/"
SYSL = R + "/system/lib64/"
mk(V + "libA.so", "und=memcpy,pthread_cond_clockwait,_ZNSt3__112__next_primeEm,foo_missing", "weak=weakfoo", "def=A_api", "needed=libc.so,libc++.so,libB.so",
   "soname=libA.so", "ver=LIBC:memcpy+pthread_cond_clockwait", "api=35", "tls=1", "align=16384", "relr=s", "bindnow=1", "sect=1", "hash=dt")
mk(V + "libB.so", "und=memcpy,A_api", "def=B_x", "needed=libc.so,libA.so", "api=34", "relr=a", "sect=0", "hash=gnu")
mk(V + "libC.so", "und=_ZNSt3__112__next_primeEm", "needed=libc++.so", "relr=p", "sect=0", "hash=dt", "flags1=1")
mk(SYSL + "libc.so", "def=memcpy,pthread_cond_clockwait,android_fdsan_close_with_tag,malloc", "hash=dt")
mk(SYSL + "libc++.so", "def=_ZNSt3__112__next_primeEm,__libcpp_verbose_abort", "hash=dt")
mk(SYSL + "libm.so", "def=sin", "hash=dt")
mk(SYSL + "libdl.so", "def=dlopen", "hash=dt")
maps = ["/vendor/lib64/libA.so", "/vendor/lib64/libC.so", "/vendor/lib64/libMissing.so", "/data/app/x/libfoo.so"]
p, dt = run(R, maps)
d, lines = parse(p.stdout)
generic(p, lines, "主夹具")
s = d.get("lib.abi.sum", {})
ok(s.get("total") == "3" and s.get("parsed") == "3" and s.get("bad") == "0" and s.get("elf_err") == "0", "sum: total=3 parsed=3 bad=0 (%s)" % {k: s.get(k) for k in ("total", "parsed", "bad")})
ok(s.get("_st") == "PASS", "sum: PASS")
ok(s.get("src_maps") == "2" and s.get("src_static") == "0" and s.get("src_needed") == "1", "sum: src_maps=2 src_needed=1 (libB 经 NEEDED) (%s,%s,%s)" % (s.get("src_maps"), s.get("src_static"), s.get("src_needed")))
ok(s.get("sys_libs") == "4" and s.get("sys_unres_libs") == "0", "sum: sys_libs=4 sys_unres_libs=0 (%s,%s)" % (s.get("sys_libs"), s.get("sys_unres_libs")))
ok(s.get("intro") == str(intro.count("{ \"") ) or s.get("intro", "0").isdigit(), "sum: intro 是数")
ok(s.get("ref") == "none", "sum: ref=none")
sz = {n: os.path.getsize(V + n) for n in ("libA.so", "libB.so", "libC.so")}
ok(s.get("bytes") == str(sum(sz.values())), "sum: bytes 与夹具文件大小之和相等")
s2 = d.get("lib.abi.sum2", {})
ok(s2.get("note_hist") == "35:1,34:1,none:1", "sum2.note_hist=35:1,34:1,none:1 (%s)" % s2.get("note_hist"))
ok(s2.get("ll_basis") == "ndk_public_only" and s2.get("ll_unk", "").isdigit(), "sum2: ll_basis=ndk_public_only ll_unk=数 (%s,%s)" % (s2.get("ll_basis"), s2.get("ll_unk")))
ok(s2.get("ll_max") == "30" and s2.get("ll_by") == "pthread_cond_clockwait", "sum2: ll_max=30 ll_by=pthread_cond_clockwait")
ok(s2.get("relr_std") == "1" and s2.get("relr_android") == "1" and s2.get("apacked") == "1" and s2.get("tls") == "1", "sum2: relr_std/android/apacked/tls = 1/1/1/1")
ok(s2.get("al_hist") == "4096:2,16384:1", "sum2.al_hist=4096:2,16384:1 (%s)" % s2.get("al_hist"))
ok(s2.get("bind_now") == "2", "sum2.bind_now=2 (libA DF_BIND_NOW + libC DF_1_NOW) (%s)" % s2.get("bind_now"))
ok(s2.get("unres_phone") == "1" and s2.get("unres_libs") == "1" and s2.get("weak_und") == "1", "sum2: unres_phone=1 unres_libs=1 weak_und=1 (%s,%s,%s)" % (s2.get("unres_phone"), s2.get("unres_libs"), s2.get("weak_und")))
s3 = d.get("lib.abi.sum3", {})
ok(s3.get("sys_und_total") == "5" and s3.get("sys_und_unique") == "3", "sum3: sys_und_total=5 (A:3 B:1 C:1) sys_und_unique=3 (%s,%s)" % (s3.get("sys_und_total"), s3.get("sys_und_unique")))
ok(s3.get("by_prov") == "c:2,x:1,m:0,d:0,o:0", "sum3.by_prov=c:2,x:1,m:0,d:0,o:0 (%s)" % s3.get("by_prov"))
ok(s3.get("vers") == "LIBC:2", "sum3.vers=LIBC:2 (%s)" % s3.get("vers"))
a = d.get("lib.abi.lib.001", {})
ok(a.get("n") == "libA.so" and a.get("note") == "35" and a.get("ll") == "30" and a.get("relr") == "s" and a.get("tls") == "1" and a.get("al") == "16384", "lib.001 libA: n/note/ll/relr/tls/al")
ok(a.get("und") == "4" and a.get("sys") == "3" and a.get("unres") == "1" and a.get("weak") == "1", "lib.001: und=4 sys=3 unres=1 weak=1 (%s)" % {k: a.get(k) for k in ("und", "sys", "unres", "weak")})
ok(a.get("h") == sethash(["memcpy", "pthread_cond_clockwait", "_ZNSt3__112__next_primeEm"])["h48"], "lib.001: h 与 ref_hash.py 的集合哈希一致")
b = d.get("lib.abi.lib.002", {})
ok(b.get("n") == "libB.so" and b.get("note") == "34" and b.get("ll") == "21" and b.get("relr") == "a" and b.get("tls") == "0" and b.get("al") == "4096", "lib.002 libB (无节头 + GNU hash)")
ok(b.get("und") == "2" and b.get("sys") == "1" and b.get("unres") == "0", "lib.002: und=2 sys=1 unres=0 (A_api 由 libA 提供)")
c = d.get("lib.abi.lib.003", {})
ok(c.get("note") == "-" and c.get("relr") == "p" and c.get("sys") == "1", "lib.003 libC: note=- relr=p sys=1")
f5 = d.get("lib.abi.f5.001", {})
ok(f5.get("u5") == "foo_missing" and f5.get("s5") == "pthread_cond_clockwait", "f5.001: u5=foo_missing s5=pthread_cond_clockwait")
ok("lib.abi.f5.002" not in d and "lib.abi.f5.003" not in d, "f5 只给 unres>0 或 ll>=29 的库")
un = d.get("lib.abi.un.001", {})
ok(un.get("lib") == "libA.so" and un.get("sym") == "foo_missing", "un.001: libA foo_missing")
prov = d.get("lib.abi.prov.01", {})
ok(prov.get("lib") == "libc.so" and prov.get("uniq") == "2" and prov.get("users") == "2" and prov.get("ll") == "30" and prov.get("ll_by") == "pthread_cond_clockwait" and prov.get("dir") == "sys",
   "prov.01 libc: uniq=2 users=2 ll=30")
ok(d.get("lib.abi.prov.02", {}).get("lib") == "libc++.so" and d["lib.abi.prov.02"].get("ll") == "-", "prov.02 libc++: ll=-")
# B 层
cn = sethash(["memcpy", "pthread_cond_clockwait"])
shs = d.get("lib.abi.shs.c", {})
ok(shs.get("n") == "2" and shs.get("h") == cn["h40"] and shs.get("chunks") == "1", "shs.c: n=2 h 与 ref_hash.py 一致")
ent = d.get("lib.abi.sh.c.01", {}).get("e", "").split(",")
exp = sorted([(h10("memcpy"), "memcpy"), (h10("pthread_cond_clockwait"), "pthread_cond_clockwait")])
usersof = {"memcpy": 3, "pthread_cond_clockwait": 1}  # memcpy：A、B 都用 -> 2；这里下面按实际算
usersof = {"memcpy": 2, "pthread_cond_clockwait": 1}
firstof = {"memcpy": 1, "pthread_cond_clockwait": 1}
want = ["%s%x%03x" % (h, usersof[n], firstof[n]) for h, n in exp]
ok(ent == want, "sh.c.01 的条目 <h10><u1><l3> 与 ref_hash.py 逐字节相等 (%s vs %s)" % (ent, want))
xs = d.get("lib.abi.sh.x.01", {}).get("e", "")
ok(xs == "%s%x%03x" % (h10("_ZNSt3__112__next_primeEm"), 2, 1), "sh.x.01: libc++ 的 next_prime users=2 first=1 (%s)" % xs)
ok("lib.abi.shs.m" in d and d["lib.abi.shs.m"].get("n") == "0" and "lib.abi.shs.d" in d, "shs.m / shs.d 空集也有汇总行")

# ---- 2. 少一个提供者：去掉 libc++.so ----
R2 = os.path.join(W, "r2")
subprocess.run(["rm", "-rf", R2])
subprocess.run(["cp", "-r", R, R2], check=True)
os.remove(R2 + "/system/lib64/libc++.so")
p, dt = run(R2, maps)
d, lines = parse(p.stdout)
generic(p, lines, "缺 libc++")
ok(d["lib.abi.sum2"].get("unres_phone") == "3" and d["lib.abi.sum2"].get("unres_libs") == "2", "缺 libc++: unres_phone=3 (A:foo_missing+next_prime，C:next_prime) unres_libs=2 (%s)" % d["lib.abi.sum2"].get("unres_phone"))
ok(d["lib.abi.sum"].get("sys_unres_libs") == "1" and d["lib.abi.sum"].get("sys_libs") == "3", "缺 libc++: sys_unres_libs=1 sys_libs=3")

# ---- 3. 坏 ELF：不崩、不越界、计 bad ----
R3 = os.path.join(W, "r3")
subprocess.run(["rm", "-rf", R3])
V3 = R3 + "/vendor/lib64/"
mk(R3 + "/system/lib64/libc.so", "def=memcpy")
mk(V3 + "libGood.so", "und=memcpy", "needed=libc.so")
BAD = [("zero", ["bad=zero:300"]), ("trunc", ["und=memcpy", "bad=trunc:100"]), ("trunc2", ["und=memcpy,a,b", "bad=trunc:250"]), ("phnum", ["und=memcpy", "bad=phnum:70"]),
       ("phnum0", ["und=memcpy", "bad=phnum:0"]), ("strsz", ["und=memcpy", "bad=strsz:99999999"]), ("symoff", ["und=memcpy", "bad=symoff"]), ("huge", ["und=memcpy", "bad=huge"]),
       ("dynoff", ["und=memcpy", "bad=dynoff"]), ("x86", ["und=memcpy", "mach=x86"]), ("empty", ["bad=zero:0"])]
for nm, a in BAD:
    mk(V3 + "libBad_%s.so" % nm, *a)
mk(V3 + "libNameBad.so", "und=memcpy,xx", "bad=name:2", "needed=libc.so")
os.makedirs(V3 + "libDir.so", exist_ok=True)
with open(V3 + "libText.so", "w") as f:
    f.write("hello world" * 1000)
m3 = ["/vendor/lib64/%s" % n for n in sorted(os.listdir(V3))]
p, dt = run(R3, m3)
d, lines = parse(p.stdout)
generic(p, lines, "坏 ELF")
s = d["lib.abi.sum"]
ok(s.get("_st") == "FAIL" and s.get("reason") == "bad_libs", "坏 ELF: sum FAIL reason=bad_libs")
ok(int(s["bad"]) == len(BAD) + 2 and int(s["parsed"]) == 2, "坏 ELF: bad=%d parsed=2 (%s,%s)" % (len(BAD) + 2, s["bad"], s["parsed"]))
ok(int(s["elf_err"]) >= 4, "坏 ELF: elf_err >= 4（x86 / 全零 / 截断 / phnum）(%s)" % s["elf_err"])
ok(d["lib.abi.sum"].get("total") == str(len(BAD) + 4), "坏 ELF: total 含全部存在的文件 (%s)" % d["lib.abi.sum"].get("total"))
nb = [k for k in d if k.startswith("lib.abi.lib.") and "bad" in d[k]]
ok(len(nb) == len(BAD) + 2, "坏 ELF: 每个坏库一行 bad=<reason> (%d)" % len(nb))
nm = [d[k] for k in d if k.startswith("lib.abi.lib.") and d[k].get("n") == "libNameBad.so"][0]
ok(nm.get("und") == "1", "dynstr 越界的符号被丢弃，库不算 bad (und=%s)" % nm.get("und"))
ok(d["lib.abi.sum"].get("_st") == "FAIL", "坏 ELF: 判决为 FAIL")
ok(d["lib.abi.sum2"].get("unres_phone") == "0", "坏 ELF: 好库 unres=0")
# DT_NEEDED 环：A <-> B
R4 = os.path.join(W, "r4")
subprocess.run(["rm", "-rf", R4])
mk(R4 + "/system/lib64/libc.so", "def=memcpy")
mk(R4 + "/vendor/lib64/libP.so", "und=memcpy,q", "def=p", "needed=libc.so,libQ.so")
mk(R4 + "/vendor/lib64/libQ.so", "und=p", "def=q", "needed=libP.so,libQ.so,libR.so")
mk(R4 + "/vendor/lib64/libR.so", "und=q", "def=r", "needed=libP.so")
p, dt = run(R4, ["/vendor/lib64/libP.so"])
d, lines = parse(p.stdout)
generic(p, lines, "NEEDED 环")
ok(d["lib.abi.sum"].get("total") == "3" and d["lib.abi.sum"].get("parsed") == "3" and d["lib.abi.sum2"].get("unres_phone") == "0", "NEEDED 环: 三库各一次，互相解析")

# ---- 4. 故障注入 ----
for kind, lib in (("segv", "libA.so"),):
    p, dt = run(R, maps, env_extra={"GA_FAULT": "%s:%s" % (kind, lib)})
    d, lines = parse(p.stdout)
    generic(p, lines, "GA_FAULT=%s" % kind)
    ok(d["lib.abi.sum"].get("parsed") == "1" and d["lib.abi.sum"].get("bad") == "1", "GA_FAULT=segv:libA.so: 其它库照常（libA 没解析，libB 经它的 NEEDED 才到，所以只剩 libC）parsed=1 bad=1 (%s,%s)" % (d["lib.abi.sum"].get("parsed"), d["lib.abi.sum"].get("bad")))
    la = [d[k] for k in d if k.startswith("lib.abi.lib.") and d[k].get("n") == "libA.so"][0]
    ok(la.get("bad") == "fault", "libA 的 bad=fault")
p, dt = run(R, maps, budget=1000, env_extra={"GA_FAULT": "hang:libB.so"})
d, lines = parse(p.stdout)
generic(p, lines, "GA_FAULT=hang")
ok(d["lib.abi.sum"].get("_st") == "FAIL" and d["lib.abi.sum"].get("reason") == "deadline", "GA_FAULT=hang:libB.so: sum FAIL reason=deadline (%s)" % d["lib.abi.sum"])
ok(dt < 8, "hang: %.1f s 内收尾" % dt)
ok(d["lib.abi.sum"].get("parsed") == "2" and d["lib.abi.sum"].get("bad") == "1", "hang: libA、libC 已解析，libB（hang）记 bad (%s)" % d["lib.abi.sum"].get("parsed"))
# 完全不看标志的死循环：第二次闹钟硬退出，只剩最小输出（FAIL deadline + done），退出码 0
p, dt = run(R, maps, budget=1000, env_extra={"GA_FAULT": "hardhang:libB.so"})
lines2 = [l for l in p.stdout.splitlines() if l.startswith("G0 ")]
ok(p.returncode == 0, "hardhang: 退出码 0 (%s)" % p.returncode)
ok(any(l.startswith("G0 FAIL lib.abi.sum reason=deadline") for l in lines2) and lines2[-1].startswith("G0 done"), "hardhang: 最小输出 FAIL deadline + G0 done (%s)" % lines2)
ok(dt < 8, "hardhang: %.1f s 内硬退出" % dt)

# ---- 5. 200 库闭包 + B 层行数上限 ----
R5 = os.path.join(W, "r5")
subprocess.run(["rm", "-rf", R5])
names = ["sym_%04d" % i for i in range(1500)]
mk(R5 + "/system/lib64/libc.so", "def=" + ",".join(names), "hash=dt")
for i in range(230):
    sub = names[(i * 7) % 1500:(i * 7) % 1500 + 40] + names[:8]
    mk(R5 + "/vendor/lib64/libL%03d.so" % i, "und=" + ",".join(sub), "needed=libc.so", "api=33")
m5 = ["/vendor/lib64/libL%03d.so" % i for i in range(230)][:230]
p, dt = run(R5, m5[:230])
d, lines = parse(p.stdout)
generic(p, lines, "200 库截断")
s = d["lib.abi.sum"]
ok(s.get("total") == "200" and s.get("_st") == "FAIL" and s.get("reason") == "truncated", "200 库: total=200 FAIL reason=truncated (%s)" % {k: s.get(k) for k in ("total", "reason")})
ok(d["lib.abi.sum"].get("truncated_libs") == "40" or d.get("lib.abi.sum", {}).get("truncated_libs") == "40", "200 库: truncated_libs=40")
ok(sum(1 for l in lines if l.startswith("G0 INFO lib.abi.lib.")) == 160, "200 库: 只写 160 个 lib 行")
shl = [l for l in lines if re.match(r"G0 INFO lib\.abi\.sh\.c\.\d+ ", l)]
ok(len(shl) + sum(1 for l in lines if re.match(r"G0 INFO lib\.abi\.sh\.[xmd]\.\d+ ", l)) <= 120, "B 层行数 <= 120 (%d)" % len(shl))
# 超过 120 行时应有 sh.trunc
ok("lib.abi.sh.trunc" in d and int(d["lib.abi.sh.trunc"]["dropped"]) > 0, "B 层超出时有 sh.trunc dropped=N (%s)" % d.get("lib.abi.sh.trunc"))
# 前 200 个库（闭包上限）实际用到的符号并集
used = set(names[:8])
for i in range(200):
    used.update(names[(i * 7) % 1500:(i * 7) % 1500 + 40])
ok(d["lib.abi.shs.c"].get("n") == str(len(used)) and d["lib.abi.shs.c"].get("chunks") == str((len(used) + 10) // 11), "shs.c: n=%d chunks=%d (%s)" % (len(used), (len(used) + 10) // 11, d["lib.abi.shs.c"]))

# ---- 6. 参数 ----
p = subprocess.run([GA], capture_output=True, text=True)
ok(p.returncode == 0 and "G0 done" in p.stdout, "无参数：退出 0，输出 G0 done")
p, dt = run(R, ["-"], args=[])
d, lines = parse(p.stdout)
ok(p.returncode == 0 and lines[-1].startswith("G0 done"), "maps 参数用 - 也能跑")

# ---- 7. P2：--ref（需要 -DGA_P2 的 host 版）----
refp = os.path.join(W, "ref.bin")
subprocess.run([sys.executable, "-I", RH, "--ref", refp], input="memcpy\n_ZNSt3__112__next_primeEm\n", text=True, check=True)
ok(open(refp, "rb").read(4) == b"ABIR" and struct.unpack("<II", open(refp, "rb").read(8))[1] == 2, "ref_hash.py --ref: 魔数 ABIR、n=2")
p, dt = run(R, maps, args=["--ref=" + refp])
d, lines = parse(p.stdout)
generic(p, lines, "--ref")
ok(d["lib.abi.sum"].get("ref") == "2", "--ref: sum.ref=2")
ok(d["lib.abi.lib.001"].get("miss") == "1" and d["lib.abi.lib.002"].get("miss") == "0", "--ref: libA miss=1 (pthread_cond_clockwait)，libB miss=0")
ok(d.get("lib.abi.miss.001", {}).get("sym") == "pthread_cond_clockwait", "--ref: miss.001 sym=pthread_cond_clockwait")

sys.exit(1 if fails else 0)
