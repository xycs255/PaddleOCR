#!/usr/bin/env python3
"""跨语言端到端的事后核对：直接读那个裸 git 仓库，用 vmlab.py 这一侧的实现把手机写的每个结果再独立验一遍。

用法： VMLAB_KEY=<base64url> python3 -I -B lab_check_gitrepo.py <裸仓库目录> [--min-results N] [--forbid <命令id> ...]
检查（只用 git show / ls-tree / log，不 checkout、不执行仓库里的任何东西）：
  - res 分支每个 v1/results/<id>.json：strict_loads、RES 前缀验签、id 与文件名一致、结果签名用 CMD 前缀验不过（域分离）、
    nonce / action / session 与 cmd 分支里对应命令文件一致，命令文件本身 CMD 前缀验签通过，大小 <= 4096；
  - digest 旁文件：sha256 与结果里的一致、<= 32768 字节、合法 UTF-8、chars 一致；没有 digest 描述就不该有旁文件；
  - 反例：改一位签名 / 改 nonce 后必须验不过；
  - --forbid 的 id（坏签名命令）：res 分支里没有以它命名的任何文件，res 的提交说明里也不出现；
  - 单写者：cmd 分支的提交全是云端 vmlab 写的；res 分支只有 init 一个提交是 vmlab 写的，其余都是手机侧（fake-github）；
    res 上 init 之后的每个提交只动 v1/ 下的 status / claims / results 三类路径。
退出码 0 全部通过，1 有失败，2 用法错误。纯标准库，不碰网络。
"""
import hashlib, importlib.util, os, re, subprocess, sys

HERE = os.path.dirname(os.path.realpath(__file__))
STATES = {"done", "failed", "timeout", "cancelled", "interrupted", "rejected", "expired", "blocked", "engine_died"}
PHONE_PATHS = re.compile(r"v1/(status\.json|claims/[^/]+\.json|results/[^/]+\.(json|digest\.txt))")


def load_vmlab():
    spec = importlib.util.spec_from_file_location("vmlab_under_test", os.path.join(HERE, "vmlab.py"))
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def main():
    args = sys.argv[1:]
    if not args or not os.path.isdir(args[0]):
        print("用法: lab_check_gitrepo.py <裸仓库目录> [--min-results N] [--forbid id ...]", file=sys.stderr)
        return 2
    repo, min_results, forbid, i = args[0], 1, [], 1
    while i < len(args):
        if args[i] == "--min-results" and i + 1 < len(args):
            min_results = int(args[i + 1]); i += 2
        elif args[i] == "--forbid" and i + 1 < len(args):
            forbid.append(args[i + 1]); i += 2
        else:
            print("参数不认识: " + args[i], file=sys.stderr); return 2
    v = load_vmlab()
    key = v.decode_key(os.environ.get("VMLAB_KEY", "").strip())
    if key is None:
        print("需要环境变量 VMLAB_KEY", file=sys.stderr); return 2

    def git(*a, check=True):
        p = subprocess.run(["git", "--git-dir=" + repo, "-c", "core.hooksPath=/dev/null"] + list(a), capture_output=True,
                           env=dict(os.environ, GIT_CONFIG_NOSYSTEM="1", GIT_TERMINAL_PROMPT="0", LC_ALL="C"))
        if check and p.returncode: raise RuntimeError("git %s: %s" % (a[0], p.stderr.decode("utf-8", "replace")[:200]))
        return p

    def show(br, path):
        p = git("show", "%s:%s" % (br, path), check=False)
        return p.stdout if p.returncode == 0 else None

    def names(br):
        p = git("ls-tree", "-r", "--name-only", br, check=False)
        return [x for x in p.stdout.decode().split("\n") if x] if p.returncode == 0 else []

    ok = bad = 0

    def check(name, cond):
        nonlocal ok, bad
        if cond: ok += 1
        else: bad += 1; print("  失败: " + name)

    res_files = names("res")
    results = sorted(n[len("v1/results/"):-5] for n in res_files if n.startswith("v1/results/") and n.endswith(".json"))
    check("结果数 >= %d（实际 %d）" % (min_results, len(results)), len(results) >= min_results)
    first = None
    for cid in results:
        raw = show("res", "v1/results/%s.json" % cid)
        try: obj = v.strict_loads(raw)
        except v.JsonReject as e: check("%s strict_loads %s" % (cid, e.code), False); continue
        first = first or (cid, obj)
        check(cid + " RES 前缀验签", v.verify(key, obj, v.RES_PREFIX))
        check(cid + " CMD 前缀验不过（域分离）", not v.verify(key, obj, v.CMD_PREFIX))
        check(cid + " id 与文件名一致", obj.get("id") == cid)
        check(cid + " state 合法", obj.get("state") in STATES)
        check(cid + " 大小 <= 4096", len(raw) <= 4096)
        craw = show("cmd", "v1/queue/%s.json" % cid)
        check(cid + " cmd 分支里有对应命令", craw is not None)
        if craw is not None:
            try: cmd = v.strict_loads(craw)
            except v.JsonReject as e: check("%s 命令 strict_loads %s" % (cid, e.code), False); continue
            check(cid + " 命令 CMD 前缀验签", v.verify(key, cmd, v.CMD_PREFIX))
            check(cid + " nonce 与命令一致", obj.get("nonce") == cmd.get("nonce") and len(str(cmd.get("nonce"))) == 32)
            check(cid + " action 与命令一致", obj.get("action") == cmd.get("action"))
            check(cid + " session 与命令一致", obj.get("session") == cmd.get("session"))
        dg = obj.get("digest")
        side = show("res", "v1/results/%s.digest.txt" % cid)
        if isinstance(dg, dict):
            check(cid + " digest 旁文件存在", side is not None)
            if side is not None:
                check(cid + " digest sha256", hashlib.sha256(side).hexdigest() == dg.get("sha256"))
                check(cid + " digest <= 32768 字节", len(side) <= 32768)
                try: text = side.decode("utf-8")
                except UnicodeDecodeError: text = None
                check(cid + " digest 是合法 UTF-8", text is not None)
                check(cid + " digest chars", text is not None and len(text) == dg.get("chars"))
        else:
            check(cid + " 没有 digest 描述就没有旁文件", side is None)
    if first:                                               # 反例：篡改必须验不过
        cid, obj = first
        t = dict(obj); t["sig"] = obj["sig"][:-1] + ("0" if obj["sig"][-1] != "0" else "1")
        check("反例：改一位签名验不过", not v.verify(key, t, v.RES_PREFIX))
        t = dict(obj); t["nonce"] = "0" * 32
        check("反例：改 nonce 验不过", not v.verify(key, t, v.RES_PREFIX))
        t = dict(obj); t["state"] = "failed" if obj.get("state") != "failed" else "done"
        check("反例：改 state 验不过", not v.verify(key, t, v.RES_PREFIX))
        other = v.decode_key("A" * 43)
        check("反例：别的密钥验不过", other is not None and not v.verify(other, obj, v.RES_PREFIX))
    for bid in forbid:
        check("坏命令 %s 没有任何结果/claim 文件" % bid, not any(bid in n for n in res_files))
        logtxt = git("log", "--format=%an%n%s%n%b", "res").stdout.decode("utf-8", "replace")
        check("坏命令 %s 没出现在 res 提交说明里" % bid, bid not in logtxt)
    # 单写者
    cmd_authors = set(git("log", "--format=%an", "cmd").stdout.decode().split())
    check("cmd 分支只有云端 vmlab 写过（%s）" % sorted(cmd_authors), cmd_authors == {"vmlab"})
    revs = git("rev-list", "--reverse", "res").stdout.decode().split()
    check("res 分支至少有 init + 手机的提交", len(revs) >= 2)
    for n, rev in enumerate(revs):
        who = git("log", "-1", "--format=%an", rev).stdout.decode().strip()
        if n == 0:
            check("res 第一个提交是 init（vmlab）", who == "vmlab")
            continue
        check("res 提交 %d 由手机侧写（%s）" % (n, who), who == "fake-github")
        files = [x for x in git("diff-tree", "--no-commit-id", "--name-only", "-r", rev).stdout.decode().split("\n") if x]
        check("res 提交 %d 只动 status/claims/results（%s）" % (n, files), bool(files) and all(PHONE_PATHS.fullmatch(f) for f in files))
    print("lab_check_gitrepo: %d 个结果, %d 通过, %d 失败" % (len(results), ok, bad))
    return 0 if bad == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
