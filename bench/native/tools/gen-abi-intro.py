#!/usr/bin/env python3
# 用法：python3 -I gen-abi-intro.py <NDK 目录> > abi_intro.h
# 对 NDK sysroot/usr/lib/aarch64-linux-android/<api>/ 下的 LL-NDK 桩库，取「符号 -> 首次可用 API」。
# 只输出 api >= 22 的条目（<= 21 的视为「一直有」）。只含公共 API 名字，不含任何厂商内容。
import os, re, subprocess, sys

LIBS = ["libc.so", "libm.so", "libdl.so", "liblog.so", "libandroid.so", "libnativewindow.so", "libEGL.so",
        "libGLESv1_CM.so", "libGLESv2.so", "libGLESv3.so", "libvulkan.so", "libz.so", "libsync.so", "libvndksupport.so"]


def main():
    if len(sys.argv) != 2:
        sys.stderr.write("usage: gen-abi-intro.py <ndk>\n")
        return 2
    ndk = sys.argv[1]
    host = os.path.join(ndk, "toolchains", "llvm", "prebuilt")
    host = os.path.join(host, sorted(os.listdir(host))[0])
    nm = os.path.join(host, "bin", "llvm-nm")
    root = os.path.join(host, "sysroot", "usr", "lib", "aarch64-linux-android")
    ver = "unknown"
    with open(os.path.join(ndk, "source.properties")) as f:
        for ln in f:
            m = re.match(r"Pkg\.Revision\s*=\s*(\S+)", ln)
            if m:
                ver = m.group(1)
    apis = sorted(int(d) for d in os.listdir(root) if d.isdigit())
    first = {}
    for api in apis:
        for li, lib in enumerate(LIBS):
            p = os.path.join(root, str(api), lib)
            if not os.path.exists(p):
                continue
            out = subprocess.run([nm, "-D", "--defined-only", p], check=True, capture_output=True, text=True).stdout
            for ln in out.splitlines():
                parts = ln.split()
                if len(parts) < 3:
                    continue
                name = parts[2].split("@")[0]
                first.setdefault((name, li), api)
    rows = sorted((n, a, li) for (n, li), a in first.items() if a >= 22)
    w = sys.stdout.write
    w("/* 生成物：tools/gen-abi-intro.py（python3 -I）。NDK %s，API %d..%d，LL-NDK 桩库 -> 符号首次可用 API（只含 >= 22）。勿手改。 */\n" % (ver, apis[0], apis[-1]))
    w("#define GA_INTRO_NDK \"%s\"\n" % ver)
    w("static const char *const GA_LLNAMES[%d] = {" % len(LIBS) + ", ".join('"%s"' % l for l in LIBS) + "};\n")
    w("struct ga_intro {\n\tconst char *name;\n\tunsigned char api, lib;\n};\n")
    w("static const struct ga_intro GA_INTRO[] = {\n")
    for n, a, li in rows:
        w('\t{ "%s", %d, %d },\n' % (n, a, li))
    w("};\n#define GA_INTRO_N %d\n" % len(rows))
    return 0


sys.exit(main())
