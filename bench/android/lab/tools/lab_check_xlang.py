#!/usr/bin/env python3
"""跨语言核对：Java（ResultEnvelope / CommandBuilder）写出的结果和命令，用 vmlab.py 这一侧的实现再验一遍。

用法： python3 -I -B lab_check_xlang.py <LabResultTest 写出的 xlang 目录>
检查：strict_loads 能读；结果用 RES 前缀验签、命令用 CMD 前缀验签；结果的 digest 旁文件 sha256 / 字符数一致；
      顶层字段在白名单内；canon(解析结果) 等于文件原字节（Java 写出的就是规范化字节）；
      结果的签名用命令前缀验不过（域分离）。
退出码 0 全部通过，1 有失败。纯标准库，不碰网络和仓库。
"""
import hashlib, importlib.util, os, sys

HERE = os.path.dirname(os.path.realpath(__file__))
TOP = {"v", "id", "action", "session", "nonce", "state", "code", "queued", "started", "finished",
       "device", "metrics", "digest", "detail", "scrubbed", "sig"}
STATES = {"done", "failed", "timeout", "cancelled", "interrupted", "rejected", "expired", "blocked", "engine_died"}


def load_vmlab():
    spec = importlib.util.spec_from_file_location("vmlab_under_test", os.path.join(HERE, "vmlab.py"))
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def main():
    if len(sys.argv) != 2 or not os.path.isdir(sys.argv[1]):
        print("用法: lab_check_xlang.py <xlang 目录>", file=sys.stderr)
        return 2
    d = sys.argv[1]
    v = load_vmlab()
    ok = bad = 0

    def check(name, cond):
        nonlocal ok, bad
        if cond:
            ok += 1
        else:
            bad += 1
            print("  失败: " + name)

    with open(os.path.join(d, "key.b64u")) as f:
        key = v.decode_key(f.read().strip())
    check("密钥能解码", key is not None)
    names = sorted(os.listdir(d))
    results = [n for n in names if n.startswith("result-") and n.endswith(".json")]
    cmds = [n for n in names if n.startswith("cmd-") and n.endswith(".json")]
    check("有结果文件", len(results) >= 4)
    check("有命令文件", len(cmds) >= 2)
    for n in results:
        raw = open(os.path.join(d, n), "rb").read()
        try:
            obj = v.strict_loads(raw)
        except v.JsonReject as e:
            check(n + " strict_loads: " + e.code, False)
            continue
        check(n + " 签名（RES 前缀）", v.verify(key, obj, v.RES_PREFIX))
        check(n + " 命令前缀验不过", not v.verify(key, obj, v.CMD_PREFIX))
        check(n + " 字段在白名单内", set(obj) <= TOP)
        check(n + " state 合法", obj.get("state") in STATES)
        check(n + " 大小 <= 4096", len(raw) <= 4096)
        check(n + " 就是规范化字节", v.canon(obj) == raw)
        check(n + " id 格式", v.ID_RE.fullmatch(obj.get("id", "")) is not None)
        dg = obj.get("digest")
        side = os.path.join(d, n[:-5] + ".digest.txt")
        if isinstance(dg, dict):
            check(n + " digest 旁文件存在", os.path.isfile(side))
            if os.path.isfile(side):
                b = open(side, "rb").read()
                check(n + " digest sha256", hashlib.sha256(b).hexdigest() == dg.get("sha256"))
                check(n + " digest <= 32768 字节", len(b) <= 32768)
                text = b.decode("utf-8")           # 必须是合法 UTF-8
                check(n + " digest chars", len(text) == dg.get("chars"))
                check(n + " digest 不含隐形/控制字符", all(c in "\n\t" or ord(c) >= 32 for c in text))
        else:
            check(n + " 没有 digest 时没有旁文件", not os.path.exists(side))
    for n in cmds:
        raw = open(os.path.join(d, n), "rb").read()
        try:
            obj = v.strict_loads(raw)
        except v.JsonReject as e:
            check(n + " strict_loads: " + e.code, False)
            continue
        check(n + " 签名（CMD 前缀）", v.verify(key, obj, v.CMD_PREFIX))
        check(n + " 结果前缀验不过", not v.verify(key, obj, v.RES_PREFIX))
        check(n + " 就是规范化字节", v.canon(obj) == raw)
    print("lab_check_xlang: %d 通过, %d 失败" % (ok, bad))
    return 0 if bad == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
