#!/usr/bin/env python3
"""c3-run.sh 的判定部分（T2）：从一次开机的控制台日志里摘出要比的东西，再和同一个内核的经典开机参照比。

用法：
  c3-judge.py parse <日志> <摘要.json> <模式文件> [键=值 …]   摘出里程碑、init.svc 状态、崩溃集合、失败行、探针、宿主开销
  c3-judge.py compare <摘要.json> [参照摘要.json …]             和参照比，打印报告，最后一行是 runs.log 用的结论
  c3-judge.py ksu <日志> [编号 …]                              只看 KernelSU 清单的行（tools/c3-ksu.sh 用）

摘要很小（几 KB），参照就存摘要，不存整份日志。

单次开机的类别（不看参照）：
  FAIL  有 FAIL 类的行（panic、Oops、BUG、cohost: lost、借用进程 died、InitFatalReboot）
  HANG  有 HANG 类的行（看门狗、soft lockup、hung task、RCU stall），或探针没跑完，或等的属性没等到
  WRONG 有 WARN 类的行（只在没有参照时这么算；有参照时只有参照里没有的警告才算）
  ok    都没有
和参照比，下面任何一条不满足就是 WRONG：
  - init.svc 状态：每个服务的状态得和某一份参照一样（running 和 restarting 对参照或这次崩过的服务算同一种；
    这次 running、参照里 stopped 算采样时间点不同，只提一句：一次性服务跑完就是 stopped；这次 stopped、
    参照采样时都 running 的，只有参照里它也停过（采样结束时 stopped，或 dmesg 里以状态 0 退出）或者是
    init 的 exec 命令才只提一句，否则算差别（Rfix）；崩溃循环里跟着重启的服务（参照里起过不止一次）采样那一刻
    是 restarting 或 stopping、另一边 running，只提一句（Rfix）；所有参照都有的服务这次也得有
  - 崩溃集合（init 看到的非 9/15 信号的服务、logcat -b crash 里的程序，pid 对得上的算同一个）不能有参照里都没有的
  - 警告不能有参照里没有的（数字、地址抹掉后比）
  - 参照都有的服务这次采样开头没有：采样结束时（svcend，R2b）有了只提一句（起得晚），还没有才算差别
  - 所有参照都到了的里程碑这次也得到
  - 退出和重启（R2）：参照里都没「exited with status」过的服务这次不能退出（参照也起了、又不是参照里常驻的，
    算参照的日志停得早，只提一句；参照采样时在跑、采样结束时停了的算一次性服务，Rfix）；起的次数不能比每份参照都多
    （崩过的、参照里就重启过的服务只提一句；init 的 exec 一次性命令参照也跑过的，多跑几次只提一句）
  - service list（R2）：参照带名字时（R2b 以后的探针），每份带名字的参照都有、这次没有的名字算差别，不给余量
    （Rfix），经典开机自己也会缺的名字（c3-late-names.txt）只提一句；采样正赶上崩溃循环的重启时，跟着重启的服务
    （c3-name-owners.txt 写了归属、参照里也重启过、采样结束时在跑）的名字也只提一句（0055）；没有名字的参照（R2a 那一对）还是比个数：
    不能比每份都少 20% 以上（经典开机之间就差 12%）；hwservice list（R2b，lshal 数的 HIDL 服务）同样，
    只和有这一项的参照比。
    lshal 对 hwservicemanager 的 list 调用只等 500 ms，探针隔 10 秒重试，最多 5 次：重试过才成的只提一句
    （次数照报），5 次都失败的算差别（hwservicemanager 一直答不上来），除非哪份参照也这样失败过
  - cohost= 里按路径给的程序得出现在 /proc/cohost 的任务里
  - logcat（R2c）：探针用 log 写的标记行，logcat -d 得读回来（logmark，最多等 5 分钟），跟着读的 logcat 得看到
    后写的那行（logwatch，同样最多 5 分钟），哪份都不能是 0；参照里有这两项、这次探针跑完了却没有，也算差别。
    等了多久（毫秒）、liblog 记的丢失行数（logdrop）、各缓冲区的行数（logbuf）、events 里最多的 tag（logev）、
    logd 各线程的状态（logdtask）和 main 最新一行（loglast）只报不判：同一时段的经典和同址开机，events 的行数
    就差一倍多（R2c run-5/6），行数比不出 logd 坏没坏
  - R4：events 缓冲区里的 boot_progress_*、sf_stop_bootanim、wm_boot_animation_done（探针的 bootev 行）：
    每份带这项的参照都有、这次没有的算差别；gcinfo（zygote 的 userfaultfd 个数和 GC 属性）只报
  - R3：cohost= 的每一项（目录除外）都得换过去过（控制台的「runs co-hosted」行，或 /proc/cohost 的任务）；
    NIC=1 时 ping 网关一个都没回来、参照里回来过的算差别；GFX=1 时 goldfish pipe 的收消息数（rx）在采样里
    （中间截一次屏）没往前走、参照里走了的算差别。早采样时前两条只提一句
  - KernelSU 清单（C4，kernel/ksu/、tools/c3-ksu.sh）：探针打「ksu expect <编号> …」声明这次要看哪些项，
    再每项一行「ksu <编号> ok|FAIL <说明>」（也可以用 ksu_expect=<编号,编号> 参数声明）。声明了的项没有 ok 行
    （没打、或打了 FAIL）就是 WRONG，没有参照也算；没声明的项只有出现 FAIL 才算。
探针等的属性和参照不一样（比如等 servicemanager、参照等 zygote）时是「早采样」：参照有、这次还没起来的
服务和里程碑、service list 只提一句，不算差别。
里程碑的耗时比（这次 / 参照平均）只报告，不判；前 20 秒的经典开机之间就能差 27%（0046），所以比值的中位数从 ueventd 起算。
"""
import json
import os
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
    # sys.boot_completed=1：bootstat.rc 里 on property:sys.boot_completed=1 起的第一个命令（CloudBC：GFX=1 加
    # time_dilate=10 的经典开机才到得了；没到的参照里没有这一项，不影响和它们比）
    ("boot_completed", re.compile(r"starting service 'exec [0-9]+ \(/system/bin/bootstat --record_boot_complete")),
]
RATIO_FROM = "ueventd"
SVC_CRASH = re.compile(r"init: Service '([^']+)' \(pid [0-9]+\) received signal ([0-9]+)")
SVC_EXIT = re.compile(r"init: Service '([^']+)' \(pid [0-9]+\) exited with status ([0-9]+)")
SVC_START = re.compile(r"init: starting service '([^']+)'\.\.\.")
HOSTLINE = re.compile(r"HOST: t2-host (.*)")
COHOSTED = re.compile(r"cohost: pid [0-9]+ \((.+?)\) runs co-hosted in host pid")
# 0060：同址模式开始时内核说的两行（宿主的限额；内核进程里客户机地址范围空不空），照抄进报告
HOSTCHECK = re.compile(r"cohost: (host limits: .*|host VMAs below guest_top: .*)")
WORST = {"ok": 0, "WRONG": 1, "HANG": 2, "FAIL": 3}


# init 里按需启动的服务：重启次数不同不算差别（见上面用到它的地方）
LAZY_SERVICES = {"apexd"}

def load_late_names():
    """c3-late-names.txt (Rfix): 经典开机采样时也会缺的 service / hwservice 名字，缺了只提一句"""
    path = os.path.join(os.path.dirname(os.path.abspath(__file__)), "c3-late-names.txt")
    names = set()
    try:
        for line in open(path, encoding="utf-8"):
            if line.strip() and not line.startswith("#"):
                names.add(line.split("\t", 1)[0].strip())
    except OSError:
        pass
    return names


def load_name_owners():
    """c3-name-owners.txt (0055): service / hwservice 名字 -> 注册它的 init 服务"""
    path = os.path.join(os.path.dirname(os.path.abspath(__file__)), "c3-name-owners.txt")
    owners = {}
    try:
        for line in open(path, encoding="utf-8"):
            if line.strip() and not line.startswith("#"):
                f = line.rstrip("\n").split("\t")
                if len(f) >= 2:
                    owners[f[0].strip()] = f[1].strip()
    except OSError:
        pass
    return owners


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


KSU_ANY = re.compile(r"T[0-9]\| ksu (.*)")


def ksu_add(res, expect, v):
    """一行「ksu …」（前缀已去掉）：expect 声明要看的项，其余是「<编号> ok|FAIL <说明>」，同一项以最后一行为准"""
    a = v.strip().split(None, 2)
    if not a:
        return
    if a[0] == "expect":
        expect.extend(x for x in v.split()[1:] if x not in expect)
    elif len(a) >= 2 and a[1] in ("ok", "FAIL"):
        res[a[0]] = (a[1], a[2] if len(a) > 2 else "")


def ksu_verdict(res, expect):
    """(报告行, 不满足的项)：声明了的项没有 ok 行算不满足；没声明的项只有 FAIL 才算"""
    rep, bad = [], []
    for k in expect:
        st = res.get(k)
        if st is None:
            rep.append(f"  ksu {k}: MISSING (no result line)")
            bad.append(f"ksu {k} missing")
        elif st[0] != "ok":
            rep.append(f"  ksu {k}: FAIL {st[1]}")
            bad.append(f"ksu {k} FAIL {st[1]}"[:200])
        else:
            rep.append(f"  ksu {k}: ok {st[1]}"[:240])
    for k, st in sorted(res.items()):
        if k in expect:
            continue
        rep.append(f"  ksu {k}: {st[0]} {st[1]} (not declared)"[:240])
        if st[0] != "ok":
            bad.append(f"ksu {k} FAIL {st[1]}"[:200])
    return rep, bad


def parse(log, out, patfile, meta):
    pats = load_patterns(patfile)
    text = open(log, "rb").read().decode("utf-8", "replace").replace("\r", "")
    console, probe = [], []
    for line in text.split("\n"):
        i = line.find(PROBE)
        if i >= 0:
            p = line[i + len(PROBE):]
            # 外层系统的 HOST 行（qemu-test.sh 的 host_probe）和 UML 控制台共用一条串口，会插进一行探针输出的
            # 末尾（Ckpt 的同期对照开机：「svcname android.hardware.power.IPower/defaultHOST: t2-host …」，
            # 名字因此对不上，判成少了一个名字）：从 HOST: 切开，前面是探针行，后面归控制台
            j = p.find("HOST: ")
            if j >= 0:
                console.append(p[j:])
                p = p[:j]
            probe.append(p.rstrip())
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
         "host_max": {}, "starts": {}, "exits": {}, "svclist": None,
         "svcnames": [], "hwlist": None, "hwnames": []}
    crash_svc, svc_pid = set(), {}
    seen = set()
    for line in console + kmsg:
        m = TS.search(line)
        # 探针里 dmesg 补的那段和控制台重叠：同一行（同一个时间戳）只数一次
        key = line[m.start():].strip() if m else None
        dup = key in seen
        if key:
            seen.add(key)
        if not dup:
            # 每个服务 init 起了几次（「exec N (…)」的编号每次开机不一样，抹掉）、哪些正常退出过（状态码）
            ms = SVC_START.search(line)
            if ms:
                n = exec_name(ms.group(1))
                s["starts"][n] = s["starts"].get(n, 0) + 1
            me = SVC_EXIT.search(line)
            if me:
                s["exits"].setdefault(exec_name(me.group(1)), me.group(2))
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
        # 「cohost: pid N (comm) runs co-hosted in host pid M」：cohost= 换过去的程序（R3：按名字、目录给的也认得出）
        mc = COHOSTED.search(line)
        if mc and not dup:
            s.setdefault("cohosted", {})
            s["cohosted"][mc.group(1)] = s["cohosted"].get(mc.group(1), 0) + 1
        mh = HOSTCHECK.search(line)
        if mh and mh.group(1).strip()[:300] not in s.setdefault("hostcheck", []):
            s["hostcheck"].append(mh.group(1).strip()[:300])
        m = SVC_CRASH.search(line)
        if m and m.group(2) not in ("9", "15"):
            crash_svc.add(m.group(1))
            svc_pid[re.search(r"\(pid ([0-9]+)\)", line).group(1)] = m.group(1)
    s["crash_svc"] = sorted(crash_svc)
    crash_exe, crash_map = set(), {}
    ksu_res, ksu_exp = {}, [x for x in (meta.get("ksu_expect") or "").split(",") if x]
    for p in probe:
        k, _, v = p.partition(" ")
        if k == "wait":
            w = v.split()
            s["wait"] = {"state": w[0] if w else "", "secs": int(w[-1]) if w and w[-1].isdigit() else None}
        elif k == "uptime":
            s["uptime"] = float(v) if re.fullmatch(r"[0-9.]+", v) else None
        elif k == "svcend":
            name, _, st = v.partition(" ")
            s.setdefault("svc_end", {})[name] = st
        elif k == "uptimeend":
            s["uptime_end"] = float(v) if re.fullmatch(r"[0-9.]+", v) else None
        elif k == "svc":
            name, _, st = v.partition(" ")
            s["svc"][name] = st
        elif k == "procs":
            s["procs"] = v
        elif k in ("svclist", "hwlist"):
            s[k] = int(v) if v.isdigit() else None
        elif k in ("svcname", "hwname", "svcnameend"):
            s.setdefault(k + "s", []).append(v)
        elif k == "svclistend":
            s[k] = int(v) if v.isdigit() else None
        elif k == "focus":
            s[k] = v.strip()[:200]
        elif k == "amev":
            s.setdefault(k, []).append(v[:200])
        elif k == "gfefault":
            s[k] = v.strip()
        elif k.startswith("r5"):
            # R5：崩溃的时间和进程（crash 缓冲区）、composer 相关日志、system_server 轮询 SurfaceFlingerAIDL 的次数、
            # /proc/gfpipe_stats 全文：只报不判
            s.setdefault("r5", []).append((k + " " + v)[:240])
        elif k in ("crashlog", "errlog"):
            # R4：崩溃缓冲区不空时采样打出的 tombstone 摘要和 E 级日志，只报不判
            s.setdefault(k, []).append(v[:300])
        elif k in ("logmark", "logwatch"):
            # 「logmark <找到几行> <写后多少毫秒> ms …」；R2c 最早那版只有个数
            a = v.split()
            s[k] = int(a[0]) if a and a[0].isdigit() else None
            if len(a) > 1 and a[1].isdigit():
                s[k + "_ms"] = int(a[1])
            m = re.search(r" log ([0-9]+) ms", v)
            if m:
                s[k + "_log_ms"] = int(m.group(1))
        elif k == "logev":
            a = v.split()
            if len(a) == 2 and a[0].isdigit():
                s.setdefault("logev", {})[a[1]] = int(a[0])
        elif k in ("logdtask", "loglast"):
            # logd 各线程的状态和 wchan、main 缓冲区最新一行（采样开头和 logcat 那几步之后各一次）：只报
            s.setdefault(k, []).append(v[:240])
        elif k == "logdrop":
            s[k] = int(v) if v.isdigit() else None
        elif k == "logbuf":
            a = v.split()
            if len(a) == 2 and a[1].isdigit():
                s.setdefault("logbuf", {})[a[0]] = int(a[1])
        elif k == "hwerr":
            s["hwerr"] = v[:200]
        elif k == "hwping":
            a = v.split()
            if len(a) == 2 and a[0].isdigit() and a[1].isdigit():
                s.setdefault("hwping", []).append([int(a[0]), int(a[1])])
        elif k == "hwrc":
            # 「hwrc <lshal 退出码> tries <第几次才没碰上 list 失败>」
            m = re.fullmatch(r"([0-9]+)(?: tries ([0-9]+))?", v)
            if m:
                s["hwrc"], s["hwtries"] = int(m.group(1)), int(m.group(2) or 1)
        elif k == "ksu":
            ksu_add(ksu_res, ksu_exp, v)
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
        elif k == "gcinfo":
            s["gcinfo"] = v[:300]
        elif k == "bootev":
            # 「bootev <events 缓冲区里的名字> <值>」（R4）：boot_progress_* 等；同名的（zygote 重启过）留第一条
            a = v.split()
            if len(a) == 2 and a[1].isdigit():
                s.setdefault("bootev", {}).setdefault(a[0], int(a[1]))
        elif k == "gfpipe":
            # 「gfpipe start|end rx N wake N read N tx N」：goldfish pipe 各方向处理过的消息数（/proc/gfpipe_stats，R3）
            a = v.split()
            if a and a[0] in ("start", "end"):
                s.setdefault("gfpipe", {})[a[0]] = {a[i]: int(a[i + 1]) for i in range(1, len(a) - 1, 2)
                                                    if a[i + 1].isdigit()}
        elif k == "netping":
            # ping 网关的结果（NIC=1，R3）：「3 packets transmitted, 3 received, 0% packet loss, time … rtt …」
            mp = re.search(r"([0-9]+) packets transmitted, ([0-9]+) (?:packets )?received", v)
            s["netping"] = [int(mp.group(1)), int(mp.group(2))] if mp else [0, 0]
            s["netping_line"] = v[:200]
        elif k in ("netaddr", "screencap"):
            s[k] = v[:200]
        elif k == "netdev":
            # /proc/net/dev 的 eth1 行：收包数是第 2 列、发包数第 10 列
            a = v.replace(":", " ").split()
            if len(a) >= 12 and a[0] in ("start", "end") and a[1] == "eth1":
                s.setdefault("netdev", {})[a[0]] = [int(a[3]), int(a[11])]
    s["crash_exe"] = sorted(crash_exe)
    if ksu_res or ksu_exp:
        s["ksu"], s["ksu_expect"] = ksu_res, ksu_exp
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


def exec_name(name):
    return re.sub(r"^exec [0-9]+ ", "exec # ", name)


def first(d):
    return next(iter(d.values())) if d else ""


def compare(run, refs):
    rep, diffs = [], []
    # 采样那一刻正赶上崩溃循环里的重启的服务（0055：service list 的名字规则要用）
    loop_window = []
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
    # 探针等的属性和参照不一样（R2 等 servicemanager，参照等 zygote）：采样早，参照有、这次还没起来的服务和里程碑
    # 只是还没到，提一句，不算差别；service list 的个数也不比
    early = bool(refs) and any((r["meta"].get("wait_prop"), r["meta"].get("wait_val")) !=
                               (m.get("wait_prop"), m.get("wait_val")) for r in refs)
    if early:
        rep.append(f"  early probe: waited for {m.get('wait_prop')}={m.get('wait_val')}, refs for "
                   + ", ".join(sorted({f"{r['meta'].get('wait_prop')}={r['meta'].get('wait_val')}" for r in refs}))
                   + "; services and milestones the refs have and this run not yet are not differences")
    # 里程碑和耗时比
    names = [n for n, _ in MILESTONES]
    ratios = []
    ms = []
    for n in names:
        t = run["milestones"].get(n)
        rt = [r["milestones"][n] for r in refs if n in r["milestones"]]
        if t is None and rt and len(rt) == len(refs) and run["probe_complete"] and not early:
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
            end = run.get("svc_end", {}).get(svc)
            most = max((r.get("starts", {}).get(svc, 0) for r in refs), default=0)
            loop = {"restarting", "stopping"}
            if st in loop and end in ("running", "restarting") and most > 1 and \
                    run.get("starts", {}).get(svc, 0) <= most:
                # 采样那一刻正好在 init 重启它（surfaceflinger 崩了，onrestart 连带重启 zygote、audioserver 这些），
                # 采样结束时又在跑，参照里也重启过、次数不比参照多：只是时间点不同（R2c run-3，主机慢一倍，
                # 重启的窗口跟着变长）
                # stopping（Rfix）：init 按 onrestart 先停掉跟着重启的服务，停下来以前是 stopping，同一回事
                notes.append(f"{svc}={st} at sample, {end} at probe end, started "
                             f"{run['starts'].get(svc, 0)} times, refs at most {most} (crash-loop restart)")
                loop_window.append(svc)
                continue
            if st == "running" and set(have) <= {"running"} | loop and most > 1:
                # 反过来：这次在跑，参照采样那一刻正赶上崩溃循环里的重启（Rfix：经典参照 run-1 里 zygote 和
                # vendor.audio-hal 是 stopping，经典 run-2 里 running），参照里它也重启过
                notes.append(f"{svc}=running, refs {'/'.join(sorted(set(have)))}, refs started it up to {most} "
                             f"times (a ref sampled it in a crash-loop restart)")
                continue
            # 参照里停过它：采样时或采样结束时（svcend）是 stopped，或者 init 记了它以状态 0 退出（探针先读
            # getprop、后读 dmesg，R2a 的 run-1 里 usbd 采样时 running、dmesg 里已经 exited with status 0）。
            # 那就是一次性服务（oneshot）跑完了，只是时间点不同
            ref_stopped = any(r["svc"].get(svc) == "stopped" or r.get("svc_end", {}).get(svc) == "stopped"
                              or r.get("exits", {}).get(svc) == "0" for r in refs)
            if st == "running" and set(have) <= {"running", "stopped"}:
                # 参照里已经停了、这次还在跑：一次性服务这次晚一点跑完，只是时间点不同
                notes.append(f"{svc}={st}, refs {'/'.join(sorted(set(have)))} (timing)")
            elif st == "stopped" and set(have) <= {"running", "stopped"} and \
                    (ref_stopped or svc.startswith("exec ")):
                # 这次已经停了、参照采样时都还在跑：参照里它也停过（采样结束时，比如 R2b 的 usbd），
                # 或者是 init 的 exec 一次性命令，才只是时间点不同。参照里一直在跑、从没停过的服务这次停了
                # （常驻服务退出了 init 会重启它，停在 stopped 是被 stop 了或一次性服务提前结束），算差别（Rfix）
                notes.append(f"{svc}={st}, refs {'/'.join(sorted(set(have)))}"
                             f"{', stopped by the end of a ref probe' if ref_stopped else ''} (timing)")
            else:
                diffs.append(f"svc {svc} {st}, refs {'/'.join(sorted(set(have)))}")
        for svc in sorted(set.intersection(*[set(r["svc"]) for r in refs]) - set(run["svc"])):
            if early:
                notes.append(f"{svc} not yet")
            elif svc in run.get("svc_end", {}):
                # 采样开头还没起、采样结束时起来了：init 起它比参照晚，只是时间点不同（R2b：usbd，late_start 那批的最后一个）
                later = (run.get("uptime_end") or 0) - (run.get("uptime") or 0)
                notes.append(f"{svc} not yet at sample, {run['svc_end'][svc]} {later:.0f} s later at probe end")
            else:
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
        # 退出和重启：参照里都没退出过的服务这次退出了（看 init 的「exited with status」行），
        # 或者起的次数比每份参照都多（重启了）。崩过的服务、在参照里就重启过的服务（surfaceflinger 崩了 init 连带
        # 重启 zygote、audioserver 这些）重启几次看采样时间点，只提一句
        rex = set()
        for r in refs:
            rex |= set(r.get("exits", {}))
        for svc, st in sorted(run.get("exits", {}).items()):
            if svc in rex:
                continue
            # 参照也起了它、没有一份参照里它是常驻的（running）：一次性的命令，参照的日志在它跑完以前就停了
            # （采样完就关 QEMU；比如 surfaceflinger 崩溃引出的 flags_health_check UPDATABLE_CRASHING）
            # 起过：数到了 starting service 行，或者 init.svc 里有它（dmesg 那一步只捞最后几千行，早起的服务可能没数到）
            started = any(r.get("starts", {}).get(svc) or svc in r["svc"] or svc in r.get("svc_end", {})
                          for r in refs)
            # 参照采样时在跑、采样结束时（svcend）停了的也是一次性服务（R2b 的 usbd；Rfix：等 boot_completed 的
            # 那次经典开机采样晚，usbd 的 exited with status 0 就在日志里）
            daemon = any(r["svc"].get(svc) == "running" for r in refs) and \
                not any(r.get("svc_end", {}).get(svc) == "stopped" for r in refs)
            if started and not daemon:
                rep.append(f"  exits: {svc} (status {st}); refs started it and stopped before it ended")
            else:
                diffs.append(f"exited: {svc} (status {st})")
        for svc, n in sorted(run.get("starts", {}).items()):
            most = max((r.get("starts", {}).get(svc, 0) for r in refs), default=0)
            if n > max(most, 1):
                # init 的 exec 命令（「exec # (…)」）每触发一次跑一次，参照也跑过的话多跑几次是触发条件多来了几次
                # （flags_health_check UPDATABLE_CRASHING 跟着 surfaceflinger 的崩溃循环，经典开机之间就 1 次和 2 次），
                # 只提一句；参照里一次都没跑过的照样算差别
                if svc.startswith("exec # ") and most >= 1:
                    rep.append(f"  restarts: {svc} ran {n} times, refs at most {most} (one-shot, once per trigger)")
                elif svc in LAZY_SERVICES:
                    # 懒启动的 AIDL 服务（apexd 在没有客户端时自己退出，servicemanager 下次有人查 apexservice 时再叫 init 起它）：
                    # 退出和重新被查的先后差几百毫秒，经典开机里也是时间点的事（R4 g2：boot_completed 后 9 秒退出，0.4 秒后被查而重起）
                    rep.append(f"  restarts: {svc} started {n} times, refs at most {most} (lazy AIDL service, restarts when asked again)")
                elif svc in flaky or most > 1:
                    rep.append(f"  restarts: {svc} started {n} times, refs at most {most} (restarts in classic too)")
                else:
                    diffs.append(f"restarted: {svc} started {n} times, refs at most {most}")
        # service list（servicemanager 里注册了的服务）：采样那会儿 system_server 正在一个个注册，经典开机之间
        # 个数就差 6 个左右（47 和 53，约 12%），所以不比相等：比每份参照都少 20% 以上才算差别（servicemanager
        # 坏了的话注册会成片失败）；所有参照都有、这次没有的名字（参照有名字时）列出来，只提一句
        # hwservice list（R2b，hwservicemanager 里注册了的 HIDL 服务，lshal 数的）同一条规则。参照里没这项
        # （R2b 以前采的）的不比；HIDL 的 HAL 开机早就注册完了，个数在参照之间该是一样的
        # boot_progress_* 等（R4，探针的 bootev 行）：每份有这项的参照都有、这次没有的名字算差别
        # （system_server 没走到那一步）；参照里没这项（旧探针）或早采样的只报
        rb = [r["bootev"] for r in refs if r.get("bootev")]
        if run.get("bootev") is not None or rb:
            mine = run.get("bootev") or {}
            lack = sorted(n for n in set.intersection(*map(set, rb)) if n not in mine) if rb else []
            line = ", ".join(f"{n[14:] if n.startswith('boot_progress_') else n} {v / 1000:.0f}s"
                             for n, v in sorted(mine.items(), key=lambda x: x[1]))
            rep.append(f"  boot events: {len(mine)}" + (f" ({line})" if line else "")
                       + ("" if rb else " (no reference has them)"))
            if lack and not early:
                diffs.append(f"boot events missing: {', '.join(lack)}")
            elif lack:
                rep.append(f"  boot events not yet: {', '.join(lack)}")
        for key, names, what in (("svclist", "svcnames", "service list"), ("hwlist", "hwnames", "hwservice list")):
            # 带名字的参照比名字（下面），个数的 20% 规则只对没有名字的参照（R2a 那一对）；
            # 这次没有名字（旧探针）时还是比所有参照的个数
            named = bool(run.get(names)) and any(r.get(names) for r in refs)
            rl = sorted({r.get(key) for r in refs if r.get(key) is not None})
            rlc = sorted({r.get(key) for r in refs if r.get(key) is not None and not (named and r.get(names))})
            if run.get(key) is not None and rl:
                if early or not rlc or run[key] >= 0.8 * rlc[0]:
                    rep.append(f"  {what}: {run[key]}, refs {'/'.join(map(str, rl))}")
                else:
                    diffs.append(f"{what} {run[key]}, refs {'/'.join(map(str, rl))}")
            elif rl and not early and key == "hwlist" and run.get("hwerr") and any(r.get("hwerr") for r in refs):
                # 每次重试都失败，但经典参照里也这样过：系统忙，只提一句
                rep.append(f"  {what}: no count, lshal failed every try ({run['hwerr']}), a ref did too")
            elif rl and not early and key == "hwlist" and run.get("hwerr"):
                diffs.append(f"{what}: no count, lshal failed every try ({run['hwerr']}), refs {'/'.join(map(str, rl))}")
            elif rl and not early:
                diffs.append(f"{what}: no count, refs {'/'.join(map(str, rl))}")
            elif run.get(key) is not None:
                rep.append(f"  {what}: {run[key]} (no reference has a count)")
            if key == "hwlist" and run.get("hwtries", 1) > 1 and not run.get("hwerr"):
                rt = sorted({r.get("hwtries", 1) for r in refs if r.get("hwrc") is not None})
                rep.append(f"  {what}: lshal listed on try {run['hwtries']} of 5"
                           + (f", refs {'/'.join(map(str, rt))}" if rt else ", no ref recorded tries"))
            if key == "hwlist" and run.get("hwping"):
                # 探针末尾那几次 lshal 各用多久、list 失败几次：只报不判（同址的 hwservicemanager 慢不慢）
                def ping(x):
                    t = sorted(p[0] for p in x["hwping"])
                    return f"median {t[len(t) // 2]} ms max {t[-1]} ms, list failed {sum(p[1] > 0 for p in x['hwping'])}/{len(t)}"
                rp = [ping(r) for r in refs if r.get("hwping")]
                rep.append(f"  hwping: {ping(run)}" + (f"; refs {' | '.join(rp)}" if rp else ""))
            rn = [set(r[names]) for r in refs if r.get(names)]
            if rn and run.get(key) is not None:
                lack = sorted(set.intersection(*rn) - set(run.get(names, [])))
                if lack and (early or not run.get(names)):
                    rep.append(f"  {what}: {'not yet ' if early else 'lacks '}{len(lack)} of the refs' names: "
                               + ", ".join(lack[:12]))
                elif lack:
                    # Rfix：每份带名字的参照都注册了、这次没有的名字算差别，不给 20% 的余量：
                    # 少的正是坏了的那个服务（个数规则下少几个看不出来）。经典开机自己也会少的名字
                    # （c3-late-names.txt：注册得晚的、跟着 surfaceflinger 崩溃循环重启的）只提一句
                    late = load_late_names()
                    slow = [n for n in lack if n in late]
                    lack = [n for n in lack if n not in late]
                    if slow:
                        rep.append(f"  {what}: lacks {len(slow)} name(s) classic boots also miss at times "
                                   f"(c3-late-names.txt): " + ", ".join(slow))
                    # 0055：采样正赶上崩溃循环的重启（上面记成 crash-loop restart 的服务）时，跟着重启的服务
                    # （参照里也起过不止一次、这次起的次数不比参照多、采样结束时在跑）注册的名字那一刻还没有，
                    # 只是时间点不同（R3 0055 的同址开机：zygote 采样时 stopping，onrestart 连带停了 netd 和
                    # vendor.audio-hal，正好少了它们的 5 个名字）。名字归谁在 c3-name-owners.txt；
                    # 没写归属的名字、或者没赶上重启窗口，照样算差别
                    owners = load_name_owners() if loop_window else {}
                    def follower(o):
                        most = max((r.get("starts", {}).get(o, 0) for r in refs), default=0)
                        return most > 1 and run.get("starts", {}).get(o, 0) <= most and \
                            run.get("svc_end", {}).get(o) in ("running", "restarting")
                    inwin = [n for n in lack if n in owners and follower(owners[n])]
                    lack = [n for n in lack if n not in inwin]
                    if inwin:
                        rep.append(f"  {what}: lacks {len(inwin)} name(s) of services in the crash-loop restart "
                                   f"at the sample ({', '.join(loop_window)}; c3-name-owners.txt): "
                                   + ", ".join(f"{n} ({owners[n]})" for n in inwin))
                    # R3：采样开头没有、采样结束时（service list 再列一次，svcnameend）有了的名字，和 svcend 的规则一样
                    # 只是注册得晚，提一句；结束时还没有的照样算差别
                    end = set(run.get("svcnameends") or []) if key == "svclist" else set()
                    later = [n for n in lack if n in end]
                    lack = [n for n in lack if n not in end]
                    if later:
                        rep.append(f"  {what}: {len(later)} name(s) every ref has were registered only during the "
                                   f"sample (there at its end): " + ", ".join(later))
                    if lack:
                        diffs.append(f"{what} lacks {len(lack)} name(s) every ref has: " + ", ".join(lack[:12])
                                     + (" ..." if len(lack) > 12 else ""))
    if run["probe_complete"]:
        # logcat 走得通吗（R2c：logd 同址时，log 经 logdw 写进去、logcat 经 logdr 读出来）
        for key, what in (("logmark", "logcat -d"), ("logwatch", "logcat (following)")):
            if run.get(key) is not None:
                ms = run.get(key + "_ms")
                rms = sorted(r[key + "_ms"] for r in refs if r.get(key + "_ms") is not None)
                when = (f" after {ms} ms" if ms is not None else "") + \
                    (f" (log itself {run[key + '_log_ms']} ms)" if run.get(key + "_log_ms") is not None else "") + \
                    (f" (refs {'/'.join(map(str, rms))} ms)" if rms else "")
                (rep.append if run[key] >= 1 else diffs.append)(
                    f"{'  ' if run[key] >= 1 else ''}{what} read the probe's marker {run[key]} time(s){when}"
                    + ("" if run[key] >= 1 else ": logd lost it or logcat cannot read"))
            elif any(r.get(key) is not None for r in refs):
                diffs.append(f"no {key} line ({what} did not finish)")
        for k in ("loglast", "logdtask"):
            for v in run.get(k, []):
                rep.append(f"  {k} {v}")
        if run.get("logdrop") is not None:
            rd = [r["logdrop"] for r in refs if r.get("logdrop") is not None]
            rep.append(f"  liblog drop lines in events: {run['logdrop']}"
                       + (f", refs {'/'.join(map(str, rd))}" if rd else ""))
        if run.get("logbuf"):
            rb = [r["logbuf"] for r in refs if r.get("logbuf")]
            line = "  logcat lines: " + " ".join(f"{b} {n}" for b, n in run["logbuf"].items())
            if rb:
                line += "; refs " + " | ".join(" ".join(f"{b} {n}" for b, n in x.items()) for x in rb)
            rep.append(line)
        if run.get("logev"):
            rep.append("  events tags: " + ", ".join(f"{t} {n}" for t, n in run["logev"].items())
                       + "".join("; ref: " + ", ".join(f"{t} {n}" for t, n in r["logev"].items())
                                 for r in refs if r.get("logev")))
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
    if run.get("gcinfo"):
        rep.append(f"  gc: {run['gcinfo']}")
    if run["vmstat"]:
        rep.append("  vmstat: " + " ".join(f"{k} {v}" for k, v in sorted(run["vmstat"].items())))
    for line in run.get("hostcheck") or []:
        rep.append(f"  boot log: cohost: {line}")
    for line in run["cohost"]:
        if not line.startswith("task "):
            rep.append(f"  /proc/cohost: {line}")
    tasks = [line for line in run["cohost"] if line.startswith("task ")]
    if tasks:
        rep.append(f"  /proc/cohost: {len(tasks)} co-hosted tasks: " + ", ".join(t.split()[-1] for t in tasks[:20]))
    # cohost= 里按路径给的程序，/proc/cohost 的任务里得有它（comm 是文件名的前 15 个字符）。
    # R4：会给自己改名的程序（app_process64 起来后叫 main / zygote64 / system_server）任务表里找不到原名，
    # 有它的「runs co-hosted」行也算
    if run["probe_complete"]:
        comms = {t.split()[-1] for t in tasks} | set(run.get("cohosted") or {})
        for want in (m.get("cohost") or "").split(","):
            if want.startswith("/") and not want.endswith("/") and want.rsplit("/", 1)[-1][:15] not in comms:
                diffs.append(f"/proc/cohost does not list {want}")
    # R3：cohost= 的每一项（目录除外）都得换过去过：有它的「runs co-hosted」行，或在 /proc/cohost 的任务里
    # （一次性的程序采样时已经退了，像 bpfloader，只有那一行）。早采样时还没起的只提一句
    ch = run.get("cohosted") or {}
    if ch:
        rep.append(f"  switched to co-hosted: {sum(ch.values())} execs, " +
                   ", ".join(f"{c} {n}" if n > 1 else c for c, n in sorted(ch.items())))
    if run["probe_complete"]:
        comms = {t.split()[-1] for t in tasks}
        for want in (m.get("cohost") or "").split(","):
            if not want or want in ("off", "all", "init") or want.endswith("/"):
                continue
            c = want.rsplit("/", 1)[-1][:15]
            if c not in ch and c not in comms:
                (rep.append if early else diffs.append)(
                    f"{'  ' if early else ''}cohost= names {want}, but it never ran co-hosted"
                    + (" (early probe)" if early else ""))
    # R3：网卡和 goldfish pipe（NIC=1 / GFX=1 的开机才有这几行）。ping 网关：参照里通过、这次一个都没回来是差别
    # （早采样时 system_server 还没给 eth1 地址，只提一句）。pipe 的收消息数在采样里得往前走（中间截了一次屏）
    if run.get("netping") is not None:
        rp = [r["netping"][1] for r in refs if r.get("netping") is not None]
        rep.append(f"  ping gateway: {run['netping'][1]}/{run['netping'][0]} back"
                   + (f" (refs {'/'.join(map(str, rp))})" if rp else "") + f"; eth1 {run.get('netaddr') or '-'}")
        if run["netping"][1] == 0 and any(x > 0 for x in rp):
            (rep.append if early else diffs.append)(
                f"{'  ' if early else ''}ping to the gateway got no reply, refs did ({run.get('netping_line') or ''})")
    if run.get("netdev"):
        rep.append("  eth1 packets rx/tx: " + ", ".join(f"{k} {v[0]}/{v[1]}" for k, v in run["netdev"].items()))
    if run.get("screencap"):
        rep.append(f"  screencap {run['screencap']}"
                   + "".join(f"; ref {r['screencap']}" for r in refs if r.get("screencap")))
    if run.get("focus") is not None:
        rep.append(f"  focus at the end: {run['focus'] or '-'}"
                   + "".join(f"; ref {r['focus'] or '-'}" for r in refs if r.get("focus") is not None))
    for v in run.get("amev", []):
        rep.append(f"  am event: {v}")
    if run.get("gfefault"):
        rep.append(f"  goldfish pipe host I/O retried after EFAULT: {run['gfefault']}"
                   + "".join(f"; ref {r['gfefault']}" for r in refs if r.get("gfefault")))
    for v in run.get("r5", []):
        rep.append(f"  {v}")
    for k in ("crashlog", "errlog"):
        for v in run.get(k, []):
            rep.append(f"  {k}: {v}")
    gp = run.get("gfpipe") or {}
    if gp.get("start") is not None and gp.get("end") is not None:
        adv = {k: gp["end"].get(k, 0) - gp["start"].get(k, 0) for k in gp["end"]}
        rep.append("  goldfish pipe msgs at end (+during probe): " +
                   " ".join(f"{k} {gp['end'][k]} (+{adv[k]})" for k in gp["end"]))
        radv = [r["gfpipe"]["end"].get("rx", 0) - r["gfpipe"]["start"].get("rx", 0)
                for r in refs if (r.get("gfpipe") or {}).get("start") is not None
                and (r.get("gfpipe") or {}).get("end") is not None]
        if adv.get("rx", 0) <= 0 and any(x > 0 for x in radv):
            diffs.append(f"goldfish pipe rx did not advance during the probe, refs +{'/+'.join(map(str, radv))}")
    if run["host_last"]:
        h = run["host_last"]
        rep.append("  host (last): " + " ".join(f"{k} {v}" for k, v in h.items()))
        rep.append("  host (max):  " + " ".join(f"{k} {v}" for k, v in run["host_max"].items()))
        # 借用进程的开销 = 这次的子进程数减去经典参照的（经典开机也有 UML 自己的辅助进程）
        rh = [r["host_last"] for r in refs if r.get("host_last")]
        if rh and run["probe_complete"]:
            rep.append("  host - refs: " + " ".join(
                f"{k} {v - statistics.mean(x.get(k, 0) for x in rh):+.0f}" for k, v in h.items() if k != "up"))
    ksu_bad = []
    if run.get("ksu") is not None:
        krep, ksu_bad = ksu_verdict(run["ksu"], run.get("ksu_expect") or [])
        rep.extend(krep)
        diffs.extend(ksu_bad)
    for d in diffs:
        rep.append(f"  DIFF: {d}")
    if cls in ("FAIL", "HANG"):
        verdict = cls
    elif ksu_bad:
        verdict = "WRONG"      # KSU 清单不靠参照：声明了的项没过就是 WRONG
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
    elif len(sys.argv) >= 3 and sys.argv[1] == "ksu":
        # c3-ksu.sh 用：从日志里捞所有「T<n>| ksu …」行，再加命令行上声明的项（ksu <日志> [编号 …]）；
        # 退出码 0 = 声明的都 ok 且没有 FAIL
        text = open(sys.argv[2], "rb").read().decode("utf-8", "replace").replace("\r", "")
        res, exp = {}, list(sys.argv[3:])
        for line in text.split("\n"):
            m = KSU_ANY.search(line)
            if m:
                ksu_add(res, exp, m.group(1))
        rep, bad = ksu_verdict(res, exp)
        print("\n".join(rep))
        print(f"KSU {len(exp)} declared, {len(bad)} not ok" if exp else "KSU nothing declared")
        sys.exit(1 if bad or not exp else 0)
    else:
        sys.exit(__doc__)


if __name__ == "__main__":
    main()
