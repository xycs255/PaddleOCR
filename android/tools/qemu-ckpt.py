#!/usr/bin/env python3
"""qemu-test.sh 的存档（CKPT）：长时间的云端开机在容器重启后接着跑。

云端容器隔 35 分钟到 3 小时就会被无预警重启，QEMU 跟着死；经典安卓开机要 50-110 分钟，R4/R5 更长，
可能永远跑不完。qemu-test.sh CKPT=<分钟> 时工作盘是 qcow2 叠加层（底下是原来的 raw work.img），
这个程序在旁边经 QMP 每隔 N 分钟存一次档：

  stop → blockdev-snapshot-sync（当前叠加层冻结，新开一层接着写）→ migrate 到 exec:lz4 文件（内存和设备状态）
  → sync → 写 meta.tmp、改名成 meta（原子：meta 指向的才是完整的存档）→ 删掉旧存档的文件 → cont
  → block-commit 把冻结的那层并进底盘（并的过程中底盘上被改的块都被冻结层盖着，存档一直是一致的）

只留最新的一份完整存档：meta 里的内存文件、叠加层链（从底往上，不含底盘）。RESUME 时在链顶上新开一层
（存档本身不被写，同一份存档可以反复接着跑），QEMU 带 -incoming 从内存文件恢复，日志截回存档那一刻的长度
接着写，超时扣掉已经用掉的时间。

客户机时间：存档时 VM 是停着的，QEMU 的虚拟时钟（arm 的通用定时器就是它）也停着，迁移带过去的是绝对值，
恢复后接着走：外层 Linux 的 CLOCK_MONOTONIC/REALTIME、UML、安卓里的时间都是连续的，看不到停顿和丢掉的那段，
只是客户机的墙上时间比真实时间落后（外层 Linux 只在开机时读一次 RTC）。

用法（qemu-test.sh 调用）：
  qemu-ckpt.py watch --qmp <socket> --dir <存档目录> --every <秒> --budget <秒> --log <日志> [--used <秒>] [--incoming]
      连上 QMP（--incoming：等迁移进来后 cont），每隔 --every 秒存一次档；跑了 --budget 秒（不算存档时停的那些秒，
      加上 --used 之前用掉的）就 quit QEMU（替代 timeout）。QEMU 退出后打印「end …」一行并退出
  qemu-ckpt.py prep-resume --dir <存档目录> --log <日志>
      检查存档、把日志截回存档时的长度、在链顶上新建一层，打印给 shell eval 的 CK_MEM= CK_ACTIVE= CK_USED= CK_N=
  qemu-ckpt.py finish --dir <存档目录> --to <work.img> [--discard]
      开机正常结束后：叠加层合回底盘、挪回 --to（--discard 就直接删），存档目录删掉
  qemu-ckpt.py info <存档目录>
      打印存档的情况（给人和工作流看：有没有、第几次、用掉多少秒、多久以前）
每次存档、恢复都往 <日志>.ckpt 追加一行（不往日志里插，c3-judge 解析的是日志本身）。
"""
import json, os, shutil, socket, subprocess, sys, time

DRIVE = "wd"          # qemu-test.sh 里工作盘的 -drive id


def now():
    return time.time()


def note(log, msg):
    line = "%s %s" % (time.strftime("%m-%d %H:%M:%S"), msg)
    print("CKPT: " + msg, file=sys.stderr, flush=True)
    if log:
        with open(log + ".ckpt", "a") as f:
            f.write(line + "\n")


class QMP:
    def __init__(self, path, wait=60):
        t = now()
        while True:
            try:
                self.s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
                self.s.connect(path)
                break
            except OSError:
                self.s.close()
                if now() - t > wait:
                    raise
                time.sleep(0.5)
        self.f = self.s.makefile("rw", encoding="utf-8", newline="\n")
        self._read()                                    # 问候
        self.cmd("qmp_capabilities")

    def close(self):
        for x in (self.f, self.s):
            try:
                x.close()
            except OSError:
                pass

    def _read(self):
        while True:
            line = self.f.readline()
            if not line:
                raise EOFError("QMP closed")
            m = json.loads(line)
            if "event" not in m:
                return m

    def cmd(self, name, **args):
        self.f.write(json.dumps({"execute": name, "arguments": args} if args else {"execute": name}) + "\n")
        self.f.flush()
        m = self._read()
        if "error" in m:
            raise RuntimeError("%s: %s" % (name, m["error"].get("desc", m["error"])))
        return m.get("return")


def fsync_path(p):
    fd = os.open(p, os.O_RDONLY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def load_meta(d):
    try:
        with open(os.path.join(d, "meta")) as f:
            return json.load(f)
    except (OSError, ValueError):
        return None


def chain(q):
    """当前工作盘的镜像链，从顶往下：[(文件名, node-name, 格式)]；最后一个是 raw 底盘。"""
    for b in q.cmd("query-block"):
        if b.get("device") == DRIVE:
            break
    else:
        raise RuntimeError("drive %s not found" % DRIVE)
    nodes = {n["file"]: n["node-name"] for n in q.cmd("query-named-block-nodes", flat=True)
             if n.get("drv") in ("qcow2", "raw")}
    out, img = [], b["inserted"]["image"]
    while img:
        out.append((img["filename"], nodes.get(img["filename"]), img.get("format")))
        img = img.get("backing-image")
    return out


class Watch:
    def __init__(self, a):
        self.a = a
        self.d = os.path.abspath(a.dir)
        self.meta = load_meta(self.d) or {}
        self.n = self.meta.get("n", 0)
        self.used0 = a.used                              # 这一段开始前用掉的秒数
        self.paused = 0.0                                # 这一段里存档停着的秒数
        self.ckpts = 0
        self.last_mem_mb = 0

    def run_time(self):
        return self.used0 + now() - self.t0 - self.paused

    def wait_migrate(self, q, what):
        while True:
            m = q.cmd("query-migrate")
            st = m.get("status")
            if st in ("completed", "failed", "cancelled"):
                return st, m
            time.sleep(0.5)

    def checkpoint(self, q):
        a, d = self.a, self.d
        free = shutil.disk_usage(d).free >> 20
        need = a.min_free_mb + self.last_mem_mb
        if free < need:
            note(a.log, "skip ckpt: %d MB free, want %d" % (free, need))
            return
        t_stop = now()
        q.cmd("stop")
        logbytes = os.path.getsize(a.log)               # 停着的时候控制台不再输出
        used = self.run_time()                           # 这一刻之前客户机跑了多久（不算存档停的）
        n = self.n + 1
        stamp = "%d-%d" % (int(t_stop), n)
        new = os.path.join(d, "ov-%s.qcow2" % stamp)
        mem = os.path.join(d, "mem-%s.lz4" % stamp)
        try:
            q.cmd("blockdev-snapshot-sync", device=DRIVE, **{"snapshot-file": new, "format": "qcow2",
                                                              "snapshot-node-name": "ck%s" % stamp.replace("-", "x")})
        except Exception as e:
            note(a.log, "ckpt %d: snapshot failed (%s), skipped" % (n, e))
            q.cmd("cont")
            self.paused += now() - t_stop
            return
        ch = chain(q)                                    # [新叠加层, 冻结的…, 底盘]
        frozen = [c[0] for c in ch[1:-1]][::-1]          # 从底往上，不含底盘
        t_mig = now()
        q.cmd("migrate", uri="exec:lz4 -1 -q -f -z - '%s'" % mem)
        st, m = self.wait_migrate(q, "save")
        t_sync = now()
        ok = st == "completed"
        if ok:
            os.sync()
            meta = {"n": n, "mem": os.path.basename(mem), "chain": [os.path.basename(p) for p in frozen],
                    "base": os.path.basename(ch[-1][0]), "log_bytes": logbytes, "used": round(used, 1),
                    "time": t_stop}
            tmp = os.path.join(d, "meta.tmp")
            with open(tmp, "w") as f:
                json.dump(meta, f)
                f.flush()
                os.fsync(f.fileno())
            os.rename(tmp, os.path.join(d, "meta"))
            fsync_path(d)
            self.meta, self.n = meta, n
            keep = set(meta["chain"]) | {meta["mem"], os.path.basename(new)}
            for x in os.listdir(d):
                if (x.startswith("ov-") or x.startswith("mem-")) and x not in keep:
                    os.unlink(os.path.join(d, x))
        else:
            try:
                os.unlink(mem)
            except OSError:
                pass
        q.cmd("cont")
        t_cont = now()
        self.paused += t_cont - t_stop
        ram = m.get("ram", {})
        size = os.path.getsize(mem) >> 20 if ok else 0
        self.last_mem_mb = size
        note(a.log, "ckpt %d %s at run %d s: migrate %.1f s (ram %d MB non-zero, %d MB zero pages), file %d MB, "
             "sync %.1f s, paused %.1f s, chain %d, log %d bytes"
             % (n, "ok" if ok else st + " (" + str(m.get("error-desc", "")) + ")", used, t_sync - t_mig,
                ram.get("normal", 0) * ram.get("page-size", 4096) >> 20,
                ram.get("duplicate", 0) * ram.get("page-size", 4096) >> 20, size,
                t_cont - t_sync, t_cont - t_stop, len(frozen), logbytes))
        if ok:
            self.ckpts += 1
            # 冻结的层并进底盘：顶是冻结链的最上面一层，底是 raw 底盘。下次存档前等它做完
            top = ch[1][1]
            if top:
                q.cmd("block-commit", **{"job-id": "ckc%d" % n, "device": DRIVE, "top-node": top,
                                         "base-node": ch[-1][1]})

    def run(self):
        a = self.a
        # 退出码 2：QEMU 没起来，或者存档的迁移没进来（QEMU 读存档失败会自己退出）
        try:
            q = QMP(a.qmp)
            if a.incoming:
                while True:
                    st = q.cmd("query-status")["status"]
                    if st != "inmigrate":
                        break
                    time.sleep(0.5)
                m = q.cmd("query-migrate")
                if m.get("status") not in (None, "completed"):
                    note(a.log, "resume failed: incoming migration %s %s" % (m.get("status"), m.get("error-desc", "")))
                    q.cmd("quit")
                    sys.exit(2)
                q.cmd("cont")
                note(a.log, "resumed ckpt %d (state %s), run %d s used, budget %d s" % (self.n, st, a.used, a.budget))
        except (OSError, EOFError, RuntimeError) as e:
            note(a.log, "QEMU did not start%s: %s" % (" from the ckpt" if a.incoming else "", e))
            sys.exit(2)
        q.cmd("migrate-set-parameters", **{"max-bandwidth": 1 << 40})
        self.t0 = now()
        nxt = self.t0 + a.every
        beat = 0
        try:
            while True:
                t = now()
                if self.run_time() >= a.budget:
                    note(a.log, "timeout: run %d s >= %d s, quit" % (self.run_time(), a.budget))
                    q.cmd("quit")
                    break
                if t - beat >= 30:                       # 心跳：恢复时估计丢了多少
                    beat = t
                    with open(os.path.join(self.d, "alive"), "w") as f:
                        f.write("%d %d\n" % (t, self.run_time()))
                if t >= nxt:
                    if q.cmd("query-block-jobs"):
                        nxt = t + 10                     # 上次的 commit 还没做完
                    else:
                        self.checkpoint(q)
                        nxt = now() + a.every
                q.cmd("query-status")                    # QEMU 退出时这里 EOF
                time.sleep(1)
        except (EOFError, BrokenPipeError, ConnectionResetError):
            pass                                         # QEMU 退出了
        except (OSError, RuntimeError) as e:
            note(a.log, "watch: %s" % e)
        q.close()
        note(a.log, "end run %d s, paused %d s, ckpts %d (last n %d)" % (self.run_time(), self.paused, self.ckpts, self.n))


def prep_resume(d, log):
    d = os.path.abspath(d)
    m = load_meta(d)
    if not m:
        print("qemu-ckpt: no complete checkpoint in %s" % d, file=sys.stderr)
        sys.exit(1)
    files = [m["mem"], m["base"]] + m["chain"]
    miss = [x for x in files if not os.path.exists(os.path.join(d, x))]
    if miss:
        print("qemu-ckpt: checkpoint %d is missing %s" % (m["n"], " ".join(miss)), file=sys.stderr)
        sys.exit(1)
    # 存档之后的输出丢掉：恢复后的客户机从存档那一刻重新输出
    size = os.path.getsize(log) if os.path.exists(log) else -1
    if size < m["log_bytes"]:
        print("qemu-ckpt: log %s has %d bytes, checkpoint wants %d" % (log, size, m["log_bytes"]), file=sys.stderr)
        sys.exit(1)
    os.truncate(log, m["log_bytes"])
    # 链顶上新开一层，存档本身不被写；上一次恢复留下的层（没存过档的）删掉
    keep = set(m["chain"]) | {m["mem"]}
    for x in os.listdir(d):
        if (x.startswith("ov-") or x.startswith("mem-")) and x not in keep:
            os.unlink(os.path.join(d, x))
    top = os.path.join(d, m["chain"][-1])
    act = os.path.join(d, "ov-%d-r%d.qcow2" % (int(now()), m["n"]))
    subprocess.run(["qemu-img", "create", "-q", "-f", "qcow2", "-F", "qcow2", "-b", top, act], check=True)
    alive = None
    try:
        alive = float(open(os.path.join(d, "alive")).read().split()[0])
    except (OSError, ValueError, IndexError):
        pass
    lost = (alive - m["time"]) if alive and alive > m["time"] else 0
    note(log, "resume from ckpt %d: run %d s used, log cut back to %d bytes (was %d), about %d s of run lost, "
         "%d s since the ckpt" % (m["n"], m["used"], m["log_bytes"], size, lost, now() - m["time"]))
    print("CK_MEM=%s CK_ACTIVE=%s CK_USED=%d CK_N=%d" % (os.path.join(d, m["mem"]), act, int(m["used"]), m["n"]))


def finish(d, to, discard):
    """开机正常结束后：叠加层合回底盘，底盘挪回 --to（和不存档时的 work.img 一样），存档目录清空。"""
    d = os.path.abspath(d)
    m = load_meta(d) or {"chain": []}
    base = os.path.join(d, "base.img")
    if not discard:
        ovs = [x for x in os.listdir(d) if x.startswith("ov-") and x not in m["chain"]]
        if ovs:
            act = max((os.path.join(d, x) for x in ovs), key=os.path.getmtime)
            subprocess.run(["qemu-img", "commit", "-q", "-b", base, act], check=True)
        os.replace(base, to)
    shutil.rmtree(d)


def info(d):
    m = load_meta(d)
    if not m:
        print("no checkpoint in %s" % d)
        return 1
    print("ckpt %d: run %d s used, taken %d min ago, mem %s (%d MB), chain %s"
          % (m["n"], m["used"], (now() - m["time"]) / 60, m["mem"],
             os.path.getsize(os.path.join(d, m["mem"])) >> 20, " ".join(m["chain"])))
    return 0


def main():
    import argparse
    p = argparse.ArgumentParser()
    sp = p.add_subparsers(dest="op", required=True)
    w = sp.add_parser("watch")
    w.add_argument("--qmp", required=True)
    w.add_argument("--dir", required=True)
    w.add_argument("--every", type=float, required=True)
    w.add_argument("--budget", type=float, required=True)
    w.add_argument("--log", required=True)
    w.add_argument("--used", type=float, default=0)
    w.add_argument("--incoming", action="store_true")
    w.add_argument("--min-free-mb", type=int, default=3072)
    r = sp.add_parser("prep-resume")
    r.add_argument("--dir", required=True)
    r.add_argument("--log", required=True)
    f = sp.add_parser("finish")
    f.add_argument("--dir", required=True)
    f.add_argument("--to", required=True)
    f.add_argument("--discard", action="store_true")
    i = sp.add_parser("info")
    i.add_argument("dir")
    a = p.parse_args()
    if a.op == "watch":
        Watch(a).run()
    elif a.op == "finish":
        finish(a.dir, a.to, a.discard)
    elif a.op == "prep-resume":
        prep_resume(a.dir, a.log)
    else:
        sys.exit(info(a.dir))


if __name__ == "__main__":
    main()
