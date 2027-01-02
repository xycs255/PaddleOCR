#!/bin/bash
# vinit 的 VINTF 补丁、USB / 相机功能声明、GPU 直通离线测试：从本地镜像里取真实的 XML，跑 vinit.c 里的函数，检查结果。
# 不启动虚拟机、不需要 NDK，只要 gcc、debugfs、xmllint（没有 xmllint 就用 python3 的 minidom）。
#
# 用法：vintf-test.sh [工作目录]      （默认 mktemp 一个；镜像目录用环境变量 IMG 改，默认 ../.work/img）
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
IMG="${IMG:-$HERE/../.work/img}"
T="${1:-$(mktemp -d)}"
mkdir -p "$T/real" "$T/out"

# system 是 system-as-root，矩阵在 /system/etc/vintf；vendor 镜像的根就是 /vendor
[ -s "$IMG/system.img" ] && [ -s "$IMG/vendor.img" ] || { echo "没有镜像：$IMG/system.img、vendor.img（用 IMG=… 指定目录）"; exit 2; }
for n in 7 8 device; do
    debugfs -R "dump /system/etc/vintf/compatibility_matrix.$n.xml $T/real/cm.$n.xml" "$IMG/system.img" 2>/dev/null
done
debugfs -R "dump /etc/vintf/manifest.xml $T/real/vendor-manifest.xml" "$IMG/vendor.img" 2>/dev/null
debugfs -R "dump /etc/permissions/android.hardware.bluetooth_le.xml $T/real/bluetooth_le.xml" "$IMG/vendor.img" 2>/dev/null
# vendor 里所有的功能声明：相机功能要逐个核对，漏一个系统就还认为有相机
mkdir -p "$T/real/permissions"
for f in $(debugfs -R "ls -p /etc/permissions" "$IMG/vendor.img" 2>/dev/null | cut -d/ -f6 | grep '\.xml$'); do
    debugfs -R "dump /etc/permissions/$f $T/real/permissions/$f" "$IMG/vendor.img" 2>/dev/null
done
[ -s "$T/real/cm.7.xml" ] && [ -s "$T/real/vendor-manifest.xml" ] && [ -s "$T/real/bluetooth_le.xml" ] || { echo "从镜像里取不到 XML：$IMG"; exit 2; }
ls -l "$T/real"

# NEWROOT 换成 /mnt（路径要短，vinit.c 里的缓冲区是按 /newroot 算的）：下面再跑一遍真正读写文件、绑定挂载的那部分。
# 在 unshare -m 的独立挂载命名空间里，把临时目录绑到 /mnt 上，不影响主机
R="$T/newroot"
mkdir -p "$R/system/etc/vintf" "$R/vendor/etc/vintf" "$R/vendor/etc/permissions" "$R/debug_ramdisk"
cp "$T/real/cm.7.xml" "$R/system/etc/vintf/compatibility_matrix.7.xml"
cp "$T/real/vendor-manifest.xml" "$R/vendor/etc/vintf/manifest.xml"
cp "$T/real/bluetooth_le.xml" "$R/vendor/etc/permissions/android.hardware.bluetooth_le.xml"
cp "$T/real/permissions/"*camera*.xml "$R/vendor/etc/permissions/"
mkdir -p "$R/vendor/etc/seccomp_policy"
debugfs -R "dump /etc/seccomp_policy/android.hardware.media.c2@1.2-default-seccomp_policy $R/vendor/etc/seccomp_policy/android.hardware.media.c2@1.2-default-seccomp_policy" "$IMG/vendor.img" 2>/dev/null
# 两个相机驱动的 rc 和清单（真文件）
mkdir -p "$R/vendor/etc/init" "$R/vendor/etc/vintf/manifest"
for f in provider.ranchu provider@2.7-service-google; do
    debugfs -R "dump /etc/init/android.hardware.camera.$f.rc $R/vendor/etc/init/android.hardware.camera.$f.rc" "$IMG/vendor.img" 2>/dev/null
    debugfs -R "dump /etc/vintf/manifest/android.hardware.camera.$f.xml $R/vendor/etc/vintf/manifest/android.hardware.camera.$f.xml" "$IMG/vendor.img" 2>/dev/null
    # 再有别的地方拉起它们（class_start 以外），光标 disabled 就不够
    ! grep -q 'interface\|oneshot' "$R/vendor/etc/init/android.hardware.camera.$f.rc" || { echo "失败 $f 的 rc 和想的不一样"; exit 1; }
done
# 要改的 hwc3 和它的 rc（真文件）
HWC=android.hardware.graphics.composer3-service.ranchu
mkdir -p "$R/vendor/bin/hw" "$R/vendor/etc/init"
debugfs -R "dump /bin/hw/$HWC $R/vendor/bin/hw/$HWC" "$IMG/vendor.img" 2>/dev/null
debugfs -R "dump /etc/init/hwc3.rc $R/vendor/etc/init/hwc3.rc" "$IMG/vendor.img" 2>/dev/null
cp "$R/vendor/bin/hw/$HWC" "$T/real/hwc3"
# -Wno-return-type：vinit.c 的 main（这里改名成 vinit_main）末尾靠 die() 永不返回收尾，改名后 gcc 不再豁免它
gcc -Wall -Wextra -Werror -Wno-return-type -g -O1 -fsanitize=address,undefined -fno-sanitize-recover=all \
    -DNEWROOT='"/mnt"' -o "$T/vintf-test" "$HERE/vintf-test.c"
if unshare -m true 2>/dev/null; then
    # 在这个命名空间里盖掉 /dev：vinit 的 say() 打不开 /dev/kmsg 就改打到标准输出，不会往主机内核日志里写
    unshare -m sh -c 'mount --bind "$1" /mnt && mount -t tmpfs tmpfs /dev && shift && exec "$@"' sh "$R" \
        "$T/vintf-test" "$T/real" "$T/out" "$R"
else
    echo "!!!! 没有 unshare -m 权限（要 root）：跳过读文件 / 绑定挂载 / 命令行开关那部分，只测了纯文本函数 !!!!" >&2
    "$T/vintf-test" "$T/real" "$T/out"
fi

# 亮度那几行写坏了，上面那组测试要看得出来。每种都拿真的 hwc3 从头跑一遍 test_hwc
if [ -s "$T/out/hwc3.bright" ]; then
    echo "== 改 hwc3：写坏的版本"
    mut() {  # 名字 sed 表达式；第几处（可以不写）
        local d="$T/mut/$1"
        rm -rf "$d"; mkdir -p "$d/root/vendor/bin/hw" "$d/root/vendor/etc/init" "$d/root/debug_ramdisk" "$d/out"
        cp "$T/real/hwc3" "$d/root/vendor/bin/hw/$HWC"; cp "$R/vendor/etc/init/hwc3.rc" "$d/root/vendor/etc/init/"
        python3 -I - "$HERE" "$d/vinit.c" "$2" "$3" "${4:-1}" <<'PY' || { echo "失败 写坏的版本 $1：没有要改的那句"; exit 1; }
import sys
here, out, a, b, nth = sys.argv[1:]
s = open(here + "/vinit.c", encoding="utf-8").read().replace('"../', '"' + here + '/../')
i = -1
for _ in range(int(nth)): i = s.index(a, i + 1)
open(out, "w", encoding="utf-8").write(s[:i] + b + s[i + len(a):])
PY
        gcc -w -O0 -I"$HERE" -DNEWROOT='"/mnt"' -DVINIT="\"$d/vinit.c\"" -o "$d/t" "$HERE/vintf-test.c" || { echo "失败 写坏的版本 $1 编不过"; exit 1; }
        local rc=0
        timeout 60 unshare -m sh -c 'mount --bind "$1" /mnt && mount -t tmpfs tmpfs /dev && shift && exec "$@"' sh "$d/root" "$d/t" --hwc "$d/out" > "$d/log" 2>&1 || rc=$?
        if [ "$1" = none ]; then [ $rc = 0 ] || { grep FAIL "$d/log" | head -3; echo "失败 没写坏的也不过"; exit 1; }
        else [ $rc = 1 ] && grep -q FAIL "$d/log" || { echo "失败 写坏的版本 $1 没抓到（退出码 $rc）"; exit 1; }; fi
        rm -rf "$d"
    }
    B='{0x2e60c, 0x52800100, 0x52800000}'
    mut none "$B" "$B"
    mut from "$B" '{0x2e60c, 0x52800120, 0x52800000}' & mut to "$B" '{0x2e60c, 0x52800100, 0x52800020}' &
    mut jump '0x54000205, 0x14000010' '0x54000205, 0x1400000f' & mut rom 'if (rom_on && !rom_std && !(cmdline_get("vm.hwc.bright"' 'if (!(cmdline_get("vm.hwc.bright"' &
    mut never 'if (rom_on && !rom_std && !(cmdline_get("vm.hwc.bright"' 'if (rom_on && !rom_std && (cmdline_get("vm.hwc.bright"' & mut switch '!strcmp(v, "0"))) want |= HWC_WANT_BRIGHT' "v[0] == '0')) want |= HWC_WANT_BRIGHT" &
    mut skip3 'k < HWC_KINDS' 'k < 3' 1 & mut patch3 'k < HWC_KINDS' 'k < 3' 2 & mut ok3 'k < HWC_KINDS' 'k < 3' 3 &
    n=0; for p in $(jobs -p); do wait "$p" || exit 1; n=$((n + 1)); done
    echo "  ok   亮度的 $n 种写坏的都抓得到"
fi

# 改过的 hwc3：反汇编一遍，每条指令都要是想要的那条（光看字节可能写错编码）；镜像里的原文件和标签也对一遍。
# 栅栏那几条还要看它们靠的前提：跳到哪、调的是不是 sync_wait、编码器里那个偏移是不是 rcGetFBParam 而且真的等回话
if [ -s "$T/out/hwc3.both" ]; then
    echo "== 改 hwc3：反汇编打好的副本"
    grep -q '^    used = video_prop(extra, sizeof extra, used);' "$HERE/vinit.c" || { echo "失败 视频的属性没有写"; exit 1; }
    grep -q '^    hwc_patch(gpu != GPU_NONE);' "$HERE/vinit.c" || { echo "失败 开机时没有按 GPU 直通打 hwc3 的补丁"; exit 1; }
    # 亮度那组看 rom_on：开机时它是不是先定好的，由 rom-test.sh 查
    NDK="${NDK:-$(ls -d "${ANDROID_HOME:-/opt/android-sdk}"/ndk/* 2>/dev/null | tail -1)}"
    OBJDUMP="${OBJDUMP:-$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-objdump}"
    debugfs -R "ea_get /bin/hw/$HWC security.selinux" "$IMG/vendor.img" 2>/dev/null | grep -q 'u:object_r:hal_graphics_composer_default_exec:s0' || { echo "失败 hwc3 的标签不是想的那个"; exit 1; }
    debugfs -R "stat /bin/hw/$HWC" "$IMG/vendor.img" 2>/dev/null | grep -qE 'Mode: +0?755' || { echo "失败 hwc3 的权限不是 0755"; exit 1; }
    debugfs -R "dump /lib64/lib_renderControl_enc.so $T/real/rcenc.so" "$IMG/vendor.img" 2>/dev/null
    if [ -x "$OBJDUMP" ]; then
        python3 -I "$HERE/hwc-compose-check.py" "$OBJDUMP" "$T/real/hwc3" "$T/out/hwc3.compose"
        python3 -I "$HERE/hwc-compose-check.py" "$OBJDUMP" "$T/real/hwc3" "$T/out/hwc3.every" every video pass
        python3 -I "$HERE/hwc-compose-check.py" "$OBJDUMP" "$T/real/hwc3" "$T/out/hwc3.video" video
        python3 -I - "$OBJDUMP" "$T" <<'PY'
import re, subprocess, sys
T = sys.argv[2]
def dis(f, sym=False):
    o = subprocess.run([sys.argv[1], "-d", "--no-show-raw-insn", f], capture_output=True, text=True, check=True).stdout
    r = {}
    for l in o.splitlines():
        m = re.match(r"\s*([0-9a-f]+):\s+(.*)", l)
        if m: r[int(m[1], 16)] = re.sub(r"\s+", " ", re.sub(r"\s*//.*" if sym else r"\s*(//|<).*", "", m[2])).strip()
    return r
a = dis(f"{T}/real/hwc3")
FPS = {0x326c0: ("udiv w20, w8, w20", "mov w20, w8"), 0x32758: ("mov w2, #0x3", "mov w2, #0x5"),
       0x32760: ("mov w27, w0", "udiv w27, w20, w0"), 0x32780: ("stp w26, w27, [sp, #0x30]", "stp w26, w0, [sp, #0x30]"),
       0x32784: ("stp w0, w20, [sp, #0x38]", "stp w0, w27, [sp, #0x38]"), 0x31d98: ("b.lt 0x31c84", "b.eq 0x31c84")}
FENCE = {0x40674: ("bl 0x495e0", "mov w1, #0xbb8"), 0x40678: ("mov w8, #-0x1", "bl 0x49c30"), 0x4067c: ("mov w1, w0", "b 0x408f4"),
         0x412b0: ("ldr x0, [x22, #0x10]", "ldr x8, [x21, #0x40]"), 0x412b4: ("cbz x0, 0x412c4", "mov x0, x21"),
         0x412b8: ("ldr x8, [x0]", "mov w1, #0x1"), 0x412bc: ("ldr x8, [x8, #0x58]", "nop")}
VSYNC = {0x4356c: ("bl 0x49700", "mov w0, #0x7647"), 0x43570: ("ldr x8, [x19, #0x68]", "ldr x1, [x19, #0x68]"), 0x43574: ("sub x9, x0, x8", "mov x2, x21"),
         0x43578: ("sdiv x9, x9, x21", "mov w8, #0xa7"), 0x4357c: ("madd x9, x21, x9, x21", "svc #0"), 0x43580: ("add x22, x9, x8", "mov x22, x0")}
BRIGHT = {0x2e60c: ("mov w0, #0x8", "mov w0, #0x0"), 0x2e5cc: ("b.pl 0x2e60c", "b 0x2e60c")}
for name, want in (("bright", BRIGHT), ("rom", {**FPS, **FENCE, **VSYNC, **BRIGHT}), ("fps", FPS), ("fence", FENCE), ("both", {**FPS, **FENCE}), ("vsync", VSYNC), ("all", {**FPS, **FENCE, **VSYNC})):
    b = dis(f"{T}/out/hwc3.{name}")
    diff = {k: (a[k], b.get(k)) for k in a if a[k] != b.get(k)}
    assert diff == want and a.keys() == b.keys(), "%s 和想的不一样：%s" % (name, {hex(k): v for k, v in diff.items()})
    print("  ok   %s：改了 %d 条指令，别的 %d 条没变" % (name, len(want), len(a) - len(want)))
def ctx(what, d):
    for k, v in d.items(): assert b[k] == v, (what, hex(k), b[k])
# w20 先装 10^9；渲染器的第 2、3、4 次回答依次进 w26、w27、w0；最后一次调用之后才写结构
ctx("刷新率", {0x326a8: "mov w8, #0xca00", 0x326b0: "movk w8, #0x3b9a, lsl #16", 0x32748: "mov w26, w0", 0x32770: "mov w2, #0x4", 0x32774: "blr x8", 0x3277c: "stp w24, w25, [sp, #0x28]"})
# 栅栏在 w0，没有的已经跳走；跳到的地方存 -1，接着是原来的送显；送显返回以后把那个 -1 交出去
ctx("等栅栏", {0x40668: "ldr w0, [x28, #0xe8]", 0x40670: "tbnz w0, #0x1f, 0x408f4", 0x408f4: "mov w8, #-0x1", 0x408f8: "stur w8, [x29, #-0x68]",
             0x408fc: "ldr x22, [sp, #0x48]", 0x4097c: "blr x20", 0x4098c: "bl 0x41260", 0x40994: "ldur w1, [x29, #-0x68]"})
# x21 = 编码器，上面用它调 rcFBPost（偏移 0x98），锁在后面才放；跳过去的只有这个函数自己
ctx("送显", {0x41280: "mov x21, x2", 0x41294: "ldr x23, [x21, #0x98]", 0x412a8: "mov x0, x21", 0x412ac: "blr x23", 0x412c0: "blr x8", 0x412c4: "mov x0, x19", 0x412d8: "b 0x49870"})
into = {int(m[1], 16): k for k, v in b.items() if (m := re.match(r"(?:b|bl|b\.\w+|cbn?z \w+,|tbn?z \w+, #\w+,) (0x[0-9a-f]+)$", v))}
assert not [hex(t) for t in into if 0x40674 <= t <= 0x40690 or 0x412b0 <= t <= 0x412c0], "有别处跳进改过的那几条"
# 亮度：函数开头拿亮度和 0 比，跳到的地方回 0 就返回；上面还有个函数的结尾和它挨着，没有别处跳进来
b = dis(f"{T}/out/hwc3.bright")
ctx("亮度", {0x2e5c4: "ret", 0x2e5c8: "fcmp s0, #0.0", 0x2e608: "ret", 0x2e610: "ret"})
assert [hex(k) for k, v in b.items() if re.search(r"\b0x2e60c$", v)] == ["0x2e5cc"], "有别处跳到回 0 的那条"
s = dis(f"{T}/out/hwc3.both", True)
assert "<sync_wait@plt>" in s[0x40678], s[0x40678]
e = dis(f"{T}/real/rcenc.so")
def func(off):  # 构造函数里存到这个偏移的是哪个函数
    ks = sorted(e)
    st = next(k for k in ks if re.fullmatch(r"stp x\d+, x\d+, \[x0, #%#x\]" % (off & ~15), e[k]))
    reg = re.findall(r"x\d+", e[st])[1 if off & 8 else 0]
    adr = next(k for k in reversed(ks[:ks.index(st)]) if e[k].startswith(f"adr {reg}, "))
    return int(e[adr].split()[-1], 16)
def body(f):
    out = []
    for k in sorted(k for k in e if k >= f):
        out.append(e[k])
        if e[k] == "ret": return out
f = body(func(0x40))
assert "mov w8, #0x2717" in f, "偏移 0x40 不是 rcGetFBParam（10007）"
assert any(re.fullmatch(r"ldr x8, \[x8, #0x18\]", i) for i in f), "rcGetFBParam 不等回话？"  # IOStream::readFully
post = body(func(0x98))
assert "mov w8, #0x2722" in post and not any(re.fullmatch(r"ldr x8, \[x8, #0x18\]", i) for i in post), "偏移 0x98 不是没有回话的 rcFBPost（10018）"
print("  ok   前提都在：sync_wait、「没有栅栏」那条路、rcFBPost 没有回话、rcGetFBParam 等回话")
PY
    else
        echo "  跳过 没有 llvm-objdump（$OBJDUMP），没反汇编"
    fi
fi

# GPU 直通靠镜像里的这些东西（vinit.c 的 gpu_hello / gpu_install、App 传的 androidboot.*）；驱动编出来了就顺便查它要的库齐不齐
echo "== GPU 直通：镜像里要有的东西"
python3 -I - "$IMG" "${TURNIP:-$HERE/../.work/turnip}" "$T/gpu-libs" <<'PY'
import os, re, subprocess, sys
img, drv, tmp = sys.argv[1:]
os.makedirs(tmp, exist_ok=True)
def dbg(part, cmd):
    return subprocess.run(["debugfs", "-R", cmd, f"{img}/{part}.img"], capture_output=True, text=True, errors="replace").stdout
def kind(part, path):
    m = re.search(r"Type: (\w+)", dbg(part, f"stat {path}"))
    return m and m[1]
for part, path in (("system", "/system/bin/bootstrap/linker64"), ("system", "/system/lib64/bootstrap/libc.so"),
                   ("vendor", "/lib64/hw/vulkan.ranchu.so"), ("vendor", "/etc/ueventd.rc"), ("vendor", "/lib64/egl/libEGL_angle.so")):
    assert kind(part, path) == "regular", f"{part} 里没有 {path}"
assert kind("vendor", "/lib/hw") is None, "还有 32 位的 HAL：只盖 64 位的不够"
rc = dbg("vendor", "cat /etc/init/hw/init.ranchu.rc")
for want in ("setprop ro.hardware.egl ${ro.boot.hardwareegl:-emulation}", "setprop debug.hwui.renderer ${ro.boot.debug.hwui.renderer:-opengl}"):
    assert want in rc, "init.ranchu.rc 里没有：" + want
print("  ok   链接器、bootstrap 库、驱动位置、ueventd.rc、ANGLE、两个 androidboot 参数")
def needed(f):
    o = subprocess.run(["readelf", "-d", f], capture_output=True, text=True).stdout
    return re.findall(r"\(NEEDED\).*\[(.+)\]", o)
todo = [f"{drv}/{n}" for n in ("libvulkan_vm.so", "gpu-hello") if os.path.exists(f"{drv}/{n}")]
if not todo:
    print(f"  跳过 {drv} 里没有编好的驱动，没查它要的库")
seen, boot = set(), {"libc.so", "libm.so", "libdl.so", "libdl_android.so"}
while todo:
    f = todo.pop()
    for n in needed(f):
        if n in seen: continue
        seen.add(n)
        if n in boot: continue  # 上面查过一个，几个都在同一个目录
        assert kind("system", "/system/lib64/" + n) == "regular", f"{os.path.basename(f)} 要的 {n} 不在 /system/lib64（或者是指向 APEX 的链接）"
        dbg("system", f"dump /system/lib64/{n} {tmp}/{n}")
        todo.append(f"{tmp}/{n}")
if seen: print(f"  ok   驱动和 gpu-hello 连带要的 {len(seen)} 个库，不靠 APEX 就都找得到")
PY

echo "== 格式检查（补丁后的文件必须是合法 XML）"
for f in "$T/out/"*.xml; do
    if command -v xmllint >/dev/null; then
        xmllint --noout "$f"
    else
        python3 -I -c 'import sys, xml.dom.minidom as m; m.parse(sys.argv[1])' "$f"
    fi
    echo "  ok   $(basename "$f")"
done
if [ -s "$T/out/no-camera.xml" ]; then
    # 按 SystemConfig 的规则算：所有文件里的 <feature> 减去 <unavailable-feature>。原样的镜像有 10 个相机功能，盖住以后一个都不能剩
    python3 -I - "$T/real/permissions" "$T/out/no-camera.xml" <<'PY'
import glob, os, sys, xml.etree.ElementTree as E
def cams(paths):
    have, no = set(), set()
    for p in paths:
        for e in E.parse(p).getroot():
            n = e.get("name", "")
            if n.startswith("android.hardware.camera"):
                (have if e.tag == "feature" else no if e.tag == "unavailable-feature" else set()).add(n)
    return have, no
fs = glob.glob(sys.argv[1] + "/*.xml")
have, _ = cams(fs)
have2, no = cams([p for p in fs if os.path.basename(p) != "android.hardware.camera.flash-autofocus.xml"] + [sys.argv[2]])
assert len(have) == 10, sorted(have)
assert not have2 - no, "还剩：%s" % sorted(have2 - no)
assert no == have, "多写或少写了：%s" % sorted(no ^ have)
print("  ok   相机：镜像里声明的 %d 个功能都声明成不可用了" % len(have))
# 打开相机时：有哪个镜头就留哪个的功能
C, D = "android.hardware.camera", os.path.dirname(sys.argv[2])
for f, want in (("both", {C, C + ".any", C + ".front", C + ".autofocus"}), ("back", {C, C + ".any", C + ".autofocus"}), ("front", {C + ".any", C + ".front"})):
    h, no = cams([p for p in fs if os.path.basename(p) != "android.hardware.camera.flash-autofocus.xml"] + [D + "/camera-%s.xml" % f])
    assert h - no == want, (f, sorted(h - no))
    print("  ok   相机：%s 时系统看到 %s" % (f, " ".join(sorted(n[len("android.hardware."):] for n in want))))
PY
fi
echo "== 和原文件的差异"
diff -u "$T/real/cm.7.xml" "$T/out/cm.7.patched.xml" | head -12 || true
diff -u "$T/real/vendor-manifest.xml" "$T/out/manifest.patched.xml" | grep '^[-+]' | grep -v '^[-+][-+]' | head -40 || true
