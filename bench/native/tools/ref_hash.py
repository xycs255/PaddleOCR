#!/usr/bin/env python3
# lib.abi 的符号哈希参考实现（python3 -I）。与 gpuabi.c 逐字节一致；云端以后做符号集比较时也用它。
#   ref_hash.py --vectors            打印并校验 FNV-1a 64 的标准测试向量，不符退出 1
#   ref_hash.py --h10 NAME...        每个名字一行：<name> <h64 16hex> <h10 10hex>
#   ref_hash.py --set                stdin 每行一个符号名：去重排序后打印 n=、h40=、h48=（集合哈希，见 plan 6.4）
#   ref_hash.py --ref OUT            stdin 每行一个符号名：写 --ref= 参考文件（'ABIR' + n + n*u64，升序）
import struct, sys

OFF = 0xcbf29ce484222325
PRIME = 0x100000001b3
M64 = (1 << 64) - 1
VECTORS = {"": "cbf29ce484222325", "a": "af63dc4c8601ec8c", "foobar": "85944171f73967e8"}


def fnv64(b):
    h = OFF
    for c in b:
        h ^= c
        h = (h * PRIME) & M64
    return h


def h10(name):
    return fnv64(name.encode("ascii", "replace")) & 0xFFFFFFFFFF


def set_hash(h10s):
    u = sorted(set(h10s))
    return fnv64(b"".join(struct.pack(">Q", v)[3:] for v in u)), len(u)


def main(a):
    if a[:1] == ["--vectors"]:
        bad = 0
        for k, v in VECTORS.items():
            g = "%016x" % fnv64(k.encode())
            print("%r %s %s" % (k, g, "ok" if g == v else "BAD"))
            bad |= g != v
        return 1 if bad else 0
    if a[:1] == ["--h10"]:
        for n in a[1:]:
            print(n, "%016x" % fnv64(n.encode()), "%010x" % h10(n))
        return 0
    if a[:1] == ["--set"]:
        names = [l.strip() for l in sys.stdin if l.strip()]
        h, n = set_hash([h10(x) for x in names])
        print("n=%d h40=%010x h48=%012x" % (n, h & 0xFFFFFFFFFF, h & 0xFFFFFFFFFFFF))
        return 0
    if a[:1] == ["--ref"] and len(a) == 2:
        u = sorted(set(h10(l.strip()) for l in sys.stdin if l.strip()))
        with open(a[1], "wb") as f:
            f.write(struct.pack("<II", 0x52494241, len(u)))  # 'ABIR' 小端字节序 = 41 42 49 52 -> "ABIR"
            for v in u:
                f.write(struct.pack("<Q", v))
        return 0
    sys.stderr.write(__doc__ or "")
    return 2


sys.exit(main(sys.argv[1:]))
