#!/usr/bin/env python3
"""Python <-> Java 差分模糊测试的 Python 一侧（Java 一侧是 LabDiffFuzz.java，由它调用本脚本）。

签名体系是「各端各自解析、规范化、再算 HMAC」，两端对 JSON 的任何理解分歧都会变成验签分歧。本测试让两端互相出题互相判：
  gen   --seed S --n N --out FILE   Python 随机造 N 份文本（合法的、带各种缺陷的、字节级变异的，带有效/无效签名），
                                    记下 Python 自己的判决；Java 逐条重判，判决 / 规范化字节 / 验签结果必须一致。
  check FILE                         重判 Java 写出的文件（同一种行格式），不一致就报告并退出 1。

文件格式：第一行 "#key <base64url>"；之后每行 5 个字段，用 TAB 分隔：
  hex(文本字节) | A(接受)/R(拒绝) | hex(规范化字节) 或 - | 验签 1/0 或 - | c(命令前缀)/r(结果前缀)
判决只比「接受/拒绝」，不比错误码（多缺陷输入哪个先报不保证）。
"""
import argparse, base64, hashlib, importlib.util, os, random, sys

sys.dont_write_bytecode = True                      # 不在 tools/ 里留 __pycache__
HERE = os.path.dirname(os.path.realpath(__file__))
_spec = importlib.util.spec_from_file_location("vmlab", os.path.join(HERE, "vmlab.py"))
V = importlib.util.module_from_spec(_spec); _spec.loader.exec_module(V)
PREFIX = {"c": V.CMD_PREFIX, "r": V.RES_PREFIX}
MAXB = 65536

# ---------- 随机对象 ----------
SPECIAL = list('"\\/ {}[]:,-.~!') + list("u0n1te")
INTS = [0, 1, -1, 7, 127, 128, 255, 256, 65535, 65536, 2147483647, -2147483648, 2147483646, -2147483647, 1797304500]

def rstr(r, maxlen=24):
    n = r.randint(0, r.choice([0, 1, 2, 4, 8, maxlen]))
    if r.random() < 0.5: return "".join(r.choice(SPECIAL) for _ in range(n))
    return "".join(chr(r.randint(0x20, 0x7e)) for _ in range(n))

def rint(r):
    k = r.random()
    if k < 0.4: return r.choice(INTS)
    if k < 0.7: return r.randint(-1000, 1000)
    return r.randint(-2147483648, 2147483647)

def rval(r, d, md):
    """d = 父容器的深度；md = 允许的最大容器深度（常规 4，偶尔放到 6 专门造「过深」的对象）。"""
    k = r.random()
    if k < 0.25: return rint(r)
    if k < 0.4: return r.random() < 0.5
    if k < 0.7 or d >= md: return rstr(r)
    return robj(r, d + 1, md) if k < 0.85 else rlist(r, d + 1, md)

def robj(r, depth, md=4):
    return {rstr(r, 10): rval(r, depth, md) for _ in range(r.choice([0, 1, 2, 3, 4, 6, 8]))}

def rlist(r, depth, md=4):
    return [rval(r, depth, md) for _ in range(r.choice([0, 1, 2, 3, 5]))]

def rchain(r, want):
    """恰好 want 层的嵌套链（顶层对象算第 1 层），每层随机用对象或数组，叶子是标量；用来压深度边界。"""
    leaf = r.choice([1, "x", True])
    o = leaf
    for i in range(want, 0, -1):
        if i == 1 or r.random() < 0.5: o = {rstr(r, 4): o}
        else: o = [o]
    return o

# ---------- 文本发射（带随机空白、乱序键、可选缺陷） ----------
WS = ["", " ", "  ", "\t", "\n", "\r\n", " \n "]
BAD_WS = ["\x0c", "\x0b", "\x00", "\x1c", "\x1d", "\x1e", "\x1f", "\x7f", "\xa0", "\x85", "\xe2\x80\xa8", "\xe3\x80\x80"]
BAD_NUM = ["1.5", "1e3", "-0", "01", "+1", "2147483648", "-2147483649", "NaN", "Infinity", "-Infinity", "null", "1.", "0x10",
           ".5", "1E400", "99999999999999999999", "-", "1e", "00", "-0.0", "1.0", "123456789012", "-00", "0e0"]
BAD_LIT = ["True", "tru", "nul", "truex", "fals", "false0", "nulll", "NULL", "undefined"]
BAD_STR = ["\\u0041", "\\n", "\\/", "\\x41", "\\t", "\\u00e9", "\\u0000", "\\ud800", "\\b", "\\f", "\\r", "\\1", "\\ ",
           "\xc3\xa9", "\x01", "\x7f", "\x80", "\xff", "\t", "\n", "\r", "\x00", "\x1f", "\xef\xbb\xbf", "\\"]

def esc(s): return s.replace("\\", "\\\\").replace('"', '\\"')

def emit(r, o, evil, p=0.04):
    """返回 latin-1 字符串（每个字符对应一个字节）。"""
    def ws():
        if evil and r.random() < 0.01: return r.choice(BAD_WS)
        return r.choice(WS) if r.random() < 0.3 else ""
    def hit(): return evil and r.random() < p
    def es(s):
        t = esc(s)
        if hit():
            i = r.randint(0, len(t)); t = t[:i] + r.choice(BAD_STR) + t[i:]
        return '"' + t + '"'
    def ev(v, depth):
        if hit() and r.random() < 0.15:                      # 深度缺陷：多包几层数组
            k = r.randint(1, 3); return "[" * k + ev(v, depth) + "]" * k
        if isinstance(v, bool):
            return r.choice(BAD_LIT) if hit() else ("true" if v else "false")
        if isinstance(v, int):
            return r.choice(BAD_NUM) if hit() else str(v)
        if isinstance(v, str): return es(v)
        if isinstance(v, dict):
            items = list(v.items()); r.shuffle(items)
            if hit() and items: items.append(r.choice(items))      # 重复键
            parts = []
            for k, x in items:
                parts.append(es(k) + ws() + ":" + ws() + ev(x, depth + 1))
            sep = ("," if not hit() else r.choice(["", ",,", ";"])) 
            body = ws() + (("," + ws()).join(parts) if not hit() else (sep).join(parts))
            if hit(): body += ","                                   # 尾逗号
            return "{" + body + ws() + ("}" if not hit() else r.choice(["", "]", "}}"]))
        parts = [ev(x, depth + 1) for x in v]
        body = ws() + (("," + ws()).join(parts))
        if hit(): body += ","
        return "[" + body + ws() + ("]" if not hit() else r.choice(["", "}", "]]"]))
    t = ws() + ev(o, 1) + ws()
    if hit(): t += r.choice(["x", "{}", ",", " 1", "\xa0", "\x00"])
    if hit(): t = r.choice(["\xef\xbb\xbf", "\x00", "[", "1", '"', "null"]) + t
    return t

def mutate(r, b):
    b = bytearray(b)
    for _ in range(r.randint(1, 3)):
        op = r.randint(0, 4)
        if op == 0 and b: b[r.randrange(len(b))] = r.randint(0, 255)
        elif op == 1: b.insert(r.randint(0, len(b)), r.choice([r.randint(0, 255), r.choice(b'"\\{}[],: 0-e.')]))
        elif op == 2 and b: del b[r.randrange(len(b))]
        elif op == 3 and b:
            i = r.randrange(len(b)); j = min(len(b), i + r.randint(1, 6)); b[i:i] = b[i:j]
        elif op == 4 and b: del b[r.randrange(len(b)):]
    return bytes(b)

# ---------- 判决 ----------
def evaluate(text, pfx, key):
    try: o = V.strict_loads(text, MAXB)
    except V.JsonReject: return ("R", "-", "-")
    c = V.canon(o)
    return ("A", c.hex(), "1" if V.verify(key, o, PREFIX[pfx]) else "0")

def make_case(r, key):
    pfx = r.choice("cr")
    kind = r.random()
    if kind < 0.08: body = rchain(r, r.choice([3, 4, 4, 5, 5, 6]))         # 深度边界：4 层通过，5 层以上拒绝
    elif kind < 0.16: body = robj(r, 1, 6)
    else: body = robj(r, 1)
    if not isinstance(body, dict): body = {"k": body}
    body.pop("sig", None)
    try: V.canon(body); signable = True
    except ValueError: signable = False                                   # 过深的对象签不了名，sig 放个占位
    k = r.random() if signable else 0.95
    if k < 0.6: body["sig"] = V.sign(key, body, PREFIX[pfx if r.random() < 0.9 else ("c" if pfx == "r" else "r")])
    elif k < 0.7:
        s = V.sign(key, body, PREFIX[pfx]); i = r.randrange(12, len(s))
        body["sig"] = s[:i] + ("0" if s[i] != "0" else "1") + s[i + 1:]
    elif k < 0.8: body["sig"] = V.sign(key, dict(body, extra=r.randint(0, 9)), PREFIX[pfx])   # 对别的内容签的
    elif k < 0.9: body["sig"] = r.choice([7, True, ["x"], {}, "", "hmac-sha256:" + "A" * 64, "hmac-sha256:" + "0" * 64])
    # else: 不带 sig
    evil = r.random() < 0.4
    text = emit(r, body, evil).encode("latin-1")
    if r.random() < 0.25: text = mutate(r, text)
    return text, pfx

def line(text, pfx, key):
    v, c, ok = evaluate(text, pfx, key)
    return "\t".join([text.hex(), v, c, ok, pfx])

def do_gen(a):
    r = random.Random(a.seed)
    key = bytes(r.getrandbits(8) for _ in range(32))
    with open(a.out, "w") as f:
        f.write("#key " + base64.urlsafe_b64encode(key).decode().rstrip("=") + "\n")
        for _ in range(a.n):
            t, p = make_case(r, key); f.write(line(t, p, key) + "\n")
    return 0

def do_check(a):
    n = acc = rej = v1 = bad = 0
    with open(a.file) as f:
        head = f.readline().rstrip("\n")
        assert head.startswith("#key "), "缺 #key 行"
        key = V.decode_key(head[5:]); assert key is not None
        for ln, s in enumerate(f, 2):
            s = s.rstrip("\n")
            if not s: continue
            hx, verdict, canon_hex, ok, pfx = s.split("\t")
            text = bytes.fromhex(hx)
            mine = evaluate(text, pfx, key)
            n += 1
            if mine[0] == "A": acc += 1; v1 += mine[2] == "1"
            else: rej += 1
            if mine != (verdict, canon_hex, ok):
                bad += 1
                if bad <= 10: print("不一致 行 %d: 对方=%s 我=%s 文本=%r" % (ln, (verdict, canon_hex[:60], ok), (mine[0], mine[1][:60], mine[2]), text[:200]))
    print("py-check: n=%d 接受=%d 拒绝=%d 验签通过=%d 不一致=%d" % (n, acc, rej, v1, bad))
    return 1 if bad else 0

def main():
    p = argparse.ArgumentParser(); sp = p.add_subparsers(dest="c", required=True)
    g = sp.add_parser("gen"); g.add_argument("--seed", type=int, required=True); g.add_argument("--n", type=int, default=4000)
    g.add_argument("--out", required=True); g.set_defaults(f=do_gen)
    c = sp.add_parser("check"); c.add_argument("file"); c.set_defaults(f=do_check)
    a = p.parse_args(); sys.exit(a.f(a))

if __name__ == "__main__":
    main()
