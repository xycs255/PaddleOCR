#!/usr/bin/env python3
"""c3-run.sh 的判定部分（T2）：从一次开机的控制台日志里摘出要比的东西，再和同一个内核的经典开机参照比。

用法：
  c3-judge.py parse <日志> <摘要.json> <模式文件> [键=值 …]   摘出里程碑、init.svc 状态、崩溃集合、失败行、探针、宿主开销
  c3-judge.py compare <摘要.json> [参照摘要.json …]             和参照比，打印报告，最后一行是 runs.log 用的结论

摘要很小（几 KB），参照就存摘要，不存整份日志。

单次开机的类别（不看参照）：
  FAIL  有 FAIL 类的行（panic、Oops、BUG、cohost: lost、借用进程 died、InitFatalReboot）
  HANG  有 HANG 类的行（看门狗、soft lockup、hung task、RCU stall），或探针没跑完，或等的属性没等到
  WRONG 有 WARN 类的行（只在没有参照时这么算；有参照时只有参照里没有的警告才算）
  ok    都没有
和参照比，下面任何一条不满足就是 WRONG：
  - init.svc 状态：每个服务的状态得和某一份参照一样（running 和 restarting 对参照或这次崩过的服务算同一种；
    running 和 stopped 之间的差别算采样时间点不同，只提一句：一次性服务跑完就是 stopped）；
    所有参照都有的服务这次也得有
  - 崩溃集合（init 看到的非 9/15 信号的服务、logcat -b crash 里的程序，pid 对得上的算同一个）不能有参照里都没有的
  - 警告不能有参照里没有的（数字、地址抹掉后比）
  - 所有参照都到了的里程碑这次也得到
里程碑的耗时比（这次 / 参照平均）只报告，不判；前 20 秒的经典开机之间就能差 27%（0046），所以比值的中位数从 ueventd 起算。
"""
import json
import re
import statistics
import sys

TS = re.compile(r"\[\s*(\d+\.\d+)\] ")
PROBE = "T2| "
# 里程碑：第一次出现的时间（printk.time=1 的时间戳，UML 自己开机起的秒数）
MILESTONES = [
    ("run_init", re.compile(r"Run /init as init process")),
    ("second_stage", re.compile(r"init: init second stage started")),
    ("ueventd", re.compile(r"starting service 'ueventd'\.\.\.")),
    ("servicemanager", re.compile(r"starting service 'servicemanager'\.\.\.")),
    ("vold", re.compile(r"starting service 'vold'\.\.\.")),
    ("apexd", re.compile(r"starting service 'apexd'\.\.\.")),
    ("zygote", re.compile(r"starting service 'zygote'\.\.\.")),
    ("surfaceflinger", re.compile(r"starting service 'surfaceflinger'\.\.\.")),
]
RATIO_FROM = "ueventd"
SVC_CRASH = re.compile(r"init: Service '([^']+)' \(pid [0-9]+\) received signal ([0-9]+)")
HOSTLINE = re.compile(r"HOST: t2-host (.*)")
WORST = {"ok": 0, "WRONG": 1, "HANG": 2, "FAIL": 3}


def load_patterns(path):
    pats = []
    for line in open(path, encoding="utf-8"):
        if not line.strip() or line.startswith("#"):
            continue
        cls, rx = line.rstrip("\n").split("\t", 1)
        pats.append((cls, re.compile(rx)))
    return pats


def signature(line):
    """去掉时间戳、地址和数字：同一种警告在两次开机里比得上"""
    line = TS.sub("", line, count=1)
    line = re.sub(r"0x[0-9a-fA-F]+", "0x#", line)
    line = re.sub(r"[0-9]+", "#", line)
    return line.strip()


def parse(log, out, patfile, meta):
    pats = load_patterns(patfile)
    text = open(log, "rb").read().decode("utf-8", "replace").replace("\r", "")
    console, probe = [], []
    for line in text.split("\n"):
        i = line.find(PROBE)
        if i >= 0:
            probe.append(line[i + len(PROBE):].rstrip())
        else:
            console.append(line)
    # 探针跑完的标志：最后一行「end N」，N 是采样打出的行数（不算前面的 wait 行；行被别的输出插坏了就对不上）
    complete, garbled = False, False
    if probe and probe[-1].startswith("end "):
        complete = True
        try:
            garbled = int(probe[-1].split()[1]) != len([p for p in probe[:-1] if not p.startswith("wait ")])
        except ValueError:
            garbled = True
        probe = probe[:-1]
    kmsg = [p[5:] for p in probe if p.startswith("kmsg ")]
    s = {"meta": meta, "milestones": {}, "svc": {}, "crash_svc": [], "crash_exe": [],
         "lines": {"FAIL": {}, "HANG": {}, "WARN": {}}, "probe_complete": complete,
         "probe_garbled": garbled, "wait": None, "uptime": None, "procs": None,
         "cohost": [], "umlstat": [], "vmstat": {}, "gc": None, "host_last": None,
         "host_max": {}}
    crash_svc, svc_pid = set(), {}
    for line in console + kmsg:
        m = TS.search(line)
        if m:
            t = float(m.group(1))
            for name, rx in MILESTONES:
                if rx.search(line) and (name not in s["milestones"] or t < s["milestones"][name]):
                    s["milestones"][name] = t
        for cls, rx in pats:
            if rx.search(line):
                if cls == "IGNORE":
                    break
                sig = signature(line)
                s["lines"][cls].setdefault(sig, line.strip()[:300])
                break
        m = SVC_CRASH.search(line)
        if m and m.group(2) not in ("9", "15"):
            crash_svc.add(m.group(1))
            svc_pid[re.search(r"\(pid ([0-9]+)\)", line).group(1)] = m.group(1)
    s["crash_svc"] = sorted(crash_svc)
    crash_exe, crash_map = set(), {}
    for p in probe:
        k, _, v = p.partition(" ")
        if k == "wait":
            w = v.split()
            s["wait"] = {"state": w[0] if w else "", "secs": int(w[-1]) if w and w[-1].isdigit() else None}
        elif k == "uptime":
            s["uptime"] = float(v) if re.fullmatch(r"[0-9.]+", v) else None
        elif k == "svc":
            name, _, st = v.partition(" ")
            s["svc"][name] = st
        elif k == "procs":
            s["procs"] = v
        elif k in ("cohost", "umlstat"):
            s[k].append(v)
        elif k == "vmstat":
            a = v.split()
            if len(a) == 2:
                s["vmstat"][a[0]] = int(a[1])
        elif k == "crash":
            a = v.split()
            if a:
                crash_exe.add(a[0])
                if len(a) > 1 and a[1] in svc_pid:
                    crash_map[a[0]] = svc_pid[a[1]]
        elif k == "collect":
            s["collect"] = v
        elif k == "step":
            s.setdefault("steps", []).append(v)
        elif k == "gc":
            s["gc"] = v[:200]
    s["crash_exe"] = sorted(crash_exe)
    # 同一次崩溃 init 记服务名、logcat -b crash 记程序路径：pid 对得上的，程序换成服务名，比的时候算一个
    s["crashes"] = sorted(crash_svc | {crash_map.get(e, e) for e in crash_exe})
    for line in console:
        m = HOSTLINE.search(line)
        if not m:
            continue
        a = m.group(1).replace("|", " ").split()
        vals = {}
        for i in range(len(a) - 1):
            if re.fullmatch(r"[0-9]+", a[i + 1]) and not re.fullmatch(r"[0-9]+", a[i]):
                key = ("kernel_" if "kernel" in a[:i] else "") + a[i]
                vals[key] = int(a[i + 1])
        s["host_last"] = vals
        for k, v in vals.items():
            s["host_max"][k] = max(v, s["host_max"].get(k, v))
    want = meta.get("wait_val")
    if s["lines"]["FAIL"]:
        cls = "FAIL"
    elif s["lines"]["HANG"] or not complete or (want and (not s["wait"] or s["wait"]["state"] != want)):
        cls = "HANG"
    elif s["lines"]["WARN"]:
        cls = "WRONG"
    else:
        cls = "ok"
    s["class"] = cls
    json.dump(s, open(out, "w"), ensure_ascii=False, indent=1)


def first(d):
    return next(iter(d.values())) if d else ""


def compare(run, refs):
    rep, diffs = [], []
    cls = run["class"]
    m = run["meta"]
    rep.append(f"run: cohost={m.get('cohost')} ncpus={m.get('ncpus')} class {cls}"
               + (f", probe garbled" if run["probe_garbled"] else ""))
    for c in ("FAIL", "HANG"):
        for line in list(run["lines"][c].values())[:5]:
            rep.append(f"  {c}: {line}")
    if not run["probe_complete"]:
        rep.append("  no probe result (timeout, or stopped early by a FAIL/HANG line)")
    elif run["wait"]:
        rep.append(f"  waited {run['wait']['secs']} s for {m.get('wait_prop')}={m.get('wait_val')}: {run['wait']['state']}")
    # 里程碑和耗时比
    names = [n for n, _ in MILESTONES]
    ratios = []
    ms = []
    for n in names:
        t = run["milestones"].get(n)
        rt = [r["milestones"][n] for r in refs if n in r["milestones"]]
        if t is None and rt and len(rt) == len(refs) and run["probe_complete"]:
            diffs.append(f"milestone {n} missing (refs at {', '.join('%.0f' % x for x in rt)} s)")
        if t is None:
            continue
        if rt:
            mean = statistics.mean(rt)
            ratio = t / mean if mean > 0 else 0
            if names.index(n) >= names.index(RATIO_FROM):
                ratios.append(ratio)
            ms.append(f"{n} {t:.0f}s x{ratio:.2f}")
        else:
            ms.append(f"{n} {t:.0f}s")
    rep.append("  milestones: " + ", ".join(ms))
    med = statistics.median(ratios) if ratios else None
    if refs:
        last = next((n for n in reversed(names) if n in run["milestones"] and
                     all(n in r["milestones"] for r in refs)), None)
        lr = (run["milestones"][last] / statistics.mean(r["milestones"][last] for r in refs)) if last else None
        rep.append(f"  ratio from {RATIO_FROM}: median x{med:.2f}" if med else "  ratio: none")
        if last:
            rep.append(f"  ratio at {last}: x{lr:.2f}")
    if refs and run["probe_complete"]:
        # init.svc 状态
        flaky = set(run["crash_svc"])
        for r in refs:
            flaky |= set(r["crash_svc"])

        def norm(svc, st):
            return "up" if svc in flaky and st in ("running", "restarting") else st

        notes = []
        for svc, st in sorted(run["svc"].items()):
            have = [r["svc"][svc] for r in refs if svc in r["svc"]]
            if not have:
                notes.append(f"{svc}={st} (not in refs)")
                continue
            if norm(svc, st) in {norm(svc, h) for h in have}:
                continue
            if st in ("running", "stopped") and set(have) <= {"running", "stopped"}:
                # 一次性服务（oneshot）采样早一点还在跑、晚一点已经停了：只是时间点不同。
                # 常驻服务退出了 init 会重启它（restarting），不会停在 stopped
                notes.append(f"{svc}={st}, refs {'/'.join(sorted(set(have)))} (timing)")
            else:
                diffs.append(f"svc {svc} {st}, refs {'/'.join(sorted(set(have)))}")
        for svc in sorted(set.intersection(*[set(r["svc"]) for r in refs]) - set(run["svc"])):
            diffs.append(f"svc {svc} missing, refs {'/'.join(sorted({r['svc'][svc] for r in refs}))}")
        some = set.union(*[set(r["svc"]) for r in refs]) - set.intersection(*[set(r["svc"]) for r in refs])
        for svc in sorted(some - set(run["svc"])):
            notes.append(f"{svc} absent (only in some refs)")
        if notes:
            rep.append("  svc notes: " + "; ".join(notes))
        # 崩溃集合：init 看到的服务名和 logcat -b crash 里的程序（pid 对得上的已换成服务名）
        known = set()
        for r in refs:
            known |= set(r.get("crashes") or r["crash_svc"] + r["crash_exe"])
        mine = set(run.get("crashes") or run["crash_svc"] + run["crash_exe"])
        new = sorted(mine - known)
        if new:
            diffs.append(f"new crash: {', '.join(new)}")
        gone = sorted(known - mine)
        if gone:
            rep.append(f"  crashes only in refs: {', '.join(gone)}")
        if mine:
            rep.append(f"  crashes: {', '.join(sorted(mine))}")
    if refs:
        known = set()
        for r in refs:
            known |= set(r["lines"]["WARN"])
        new = [v for k, v in run["lines"]["WARN"].items() if k not in known]
        for line in new[:5]:
            diffs.append(f"new warning: {line}")
        if len(new) > 5:
            diffs.append(f"... {len(new) - 5} more new warnings")
        # 参照之间就不一样的参数（除了 cohost=）提一句
        ra = {r["meta"].get("args") for r in refs}
        if ra != {m.get("args")}:
            rep.append(f"  note: refs ran with args {sorted(ra)}, this run {m.get('args')}")
    else:
        for line in list(run["lines"]["WARN"].values())[:5]:
            rep.append(f"  WARN: {line}")
    # 记录的数（不判）
    if run.get("collect"):
        rep.append(f"  probe took {run['collect']} (one su 0 sh), sampled at {run['uptime']} s"
                   + (f"; steps {', '.join(run['steps'])}" if run.get("steps") else ""))
    if run["procs"]:
        rep.append(f"  procs {run['procs']}")
    if run["gc"]:
        rep.append(f"  gc: {run['gc']}")
    if run["vmstat"]:
        rep.append("  vmstat: " + " ".join(f"{k} {v}" for k, v in sorted(run["vmstat"].items())))
    for line in run["cohost"]:
        if not line.startswith("task "):
            rep.append(f"  /proc/cohost: {line}")
    tasks = [line for line in run["cohost"] if line.startswith("task ")]
    if tasks:
        rep.append(f"  /proc/cohost: {len(tasks)} co-hosted tasks: " + ", ".join(t.split()[-1] for t in tasks[:20]))
    if run["host_last"]:
        h = run["host_last"]
        rep.append("  host (last): " + " ".join(f"{k} {v}" for k, v in h.items()))
        rep.append("  host (max):  " + " ".join(f"{k} {v}" for k, v in run["host_max"].items()))
        # 借用进程的开销 = 这次的子进程数减去经典参照的（经典开机也有 UML 自己的辅助进程）
        rh = [r["host_last"] for r in refs if r.get("host_last")]
        if rh and run["probe_complete"]:
            rep.append("  host - refs: " + " ".join(
                f"{k} {v - statistics.mean(x.get(k, 0) for x in rh):+.0f}" for k, v in h.items() if k != "up"))
    for d in diffs:
        rep.append(f"  DIFF: {d}")
    if cls in ("FAIL", "HANG"):
        verdict = cls
    elif not refs:
        verdict = cls + " (no reference)"
    elif diffs:
        verdict = "WRONG"
    else:
        verdict = "ok"
    print("\n".join(rep))
    summ = (f"{cls} | ratio {'x%.2f' % med if med else '-'} | svc {len(run['svc'])} | "
            f"crash {len(run.get('crashes') or run['crash_svc'] + run['crash_exe'])} | "
            f"diff {len(diffs)}{': ' + '; '.join(diffs)[:300] if diffs else ''}")
    first_bad = first(run["lines"]["FAIL"]) or first(run["lines"]["HANG"])
    if first_bad:
        summ += f" | {first_bad[:160]}"
    print(f"RESULT {summ} | {verdict}")
    return verdict


def main():
    if len(sys.argv) >= 5 and sys.argv[1] == "parse":
        meta = dict(a.split("=", 1) for a in sys.argv[5:])
        parse(sys.argv[2], sys.argv[3], sys.argv[4], meta)
    elif len(sys.argv) >= 3 and sys.argv[1] == "compare":
        run = json.load(open(sys.argv[2]))
        refs = [json.load(open(p)) for p in sys.argv[3:]]
        compare(run, refs)
    else:
        sys.exit(__doc__)


if __name__ == "__main__":
    main()
