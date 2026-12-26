#!/bin/bash
# 改 ro.soc.model（romsoc.c）的离线测试：照 bionic 的样子做几份假的属性文件，看改了哪几个字节。不要 root，几秒。
# 最后把 romsoc.c 故意改坏几处再跑一遍，每一处都要被抓到。
#
# 用法：romsoc-test.sh
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
T="$(mktemp -d)"; trap 'rm -rf "$T"' EXIT
CF=(-std=gnu11 -Wall -Wextra -Werror -g -O1 -fsanitize=address,undefined -fno-sanitize-recover=all)
export ASAN_OPTIONS=detect_leaks=0
cat > "$T/t.py" <<'PY'
import mmap, os, struct, subprocess, sys
exe, d = sys.argv[1], sys.argv[2]
P = os.path.join(d, "u:object_r:soc_prop:s0")
N, A, B = b"ro.soc.model", b"vsoc_arm64", b"vsoc_arm6x"
def info(name, value, serial=None):
    s = struct.pack("<I", len(value) << 24 if serial is None else serial) + value.ljust(92, b"\0") + name + b"\0"
    return s + b"\0" * (-len(s) % 4)
def put(*parts, size=4096):
    b = b"\0" * 128 + b"".join(parts)          # 前面是区的头，别的属性夹在前后
    with open(P, "wb") as f: f.write(b.ljust(size, b"\0"))
    return b.ljust(size, b"\0")
def run(how):
    r = subprocess.run([exe, how, d], capture_output=True, text=True)
    assert r.returncode == 0 and not r.stderr, r
    return r.stdout, (open(P, "rb").read() if os.path.isfile(P) else None)
near = info(b"ro.soc.manufacturer", b"x"), info(b"ro.soc.model.x", A), info(b"no.ro.soc.model", A)
b = put(*near, info(N, A), info(b"ro.soc.z", A))
with open(P, "r+b") as f:                       # 别的进程早就映射好了，要立刻看得见
    seen = mmap.mmap(f.fileno(), 0, prot=mmap.PROT_READ)
    o, a = run("hide")
    want = b.replace(info(N, A), info(N, B))
    assert want != b and a == want and seen[:] == want and "vsoc_arm6x：改好了" in o, o
    assert sum(x != y for x, y in zip(a, b)) == 1
    o, a = run("hide"); assert a == want and "本来就是" in o, o
    o, a = run("show"); assert a == b and seen[:] == b and "vsoc_arm64：改好了" in o, o
    o, a = run("show"); assert a == b and "本来就是" in o, o
for what, parts in {
    "用户自己给了别的值": info(N, b"SM8850"), "一样长的别的值": info(N, b"vsoc_x8664"), "更长的值": info(N, A + b"_x"),
    "长度对不上": info(N, A, 9 << 24), "长属性": info(N, A, len(A) << 24 | 1 << 16)}.items():
    b = put(*near, parts)
    for how in "hide", "show":
        o, a = run(how); assert a == b and "没动" in o, (what, o)
b = put(*near); o, a = run("hide"); assert a == b and "没找到" in o, o
b = put(info(b"a", A), size=128); o, a = run("hide"); assert "没找到" in o, o          # 名字正好贴着文件末尾也不越界
open(P, "wb").write((b"\0" * 32 + info(N, A))[:32 + 96 + 12]); o, _ = run("hide"); assert "没找到" in o, o
for how in "", "off": o, a = run(how); assert o == "", o
os.unlink(P); o, _ = run("hide"); assert "打不开（errno 2）" in o, o
open(P, "wb").close(); o, _ = run("hide"); assert "打不开" in o, o
os.unlink(P); open(d + "/real", "wb").write(b); os.symlink("real", P); o, _ = run("hide"); assert "打不开（errno 40）" in o, o   # 不跟链接走
os.unlink(P)
PY
mkdir "$T/d"
gcc "${CF[@]}" -o "$T/romsoc" "$HERE/romsoc.c"
python3 -I "$T/t.py" "$T/romsoc" "$T/d"
echo "ok   只改那一个字节，已经映射的立刻看得见，别的样子都不动"
n=0
while IFS= read -r s; do
    sed "$s" "$HERE/romsoc.c" > "$T/bad.c"
    ! cmp -s "$T/bad.c" "$HERE/romsoc.c" || { echo "FAIL 改坏的写法没对上：$s"; exit 1; }
    gcc "${CF[@]}" -Wno-error -w -o "$T/bad" "$T/bad.c"
    rm -rf "$T/d"; mkdir "$T/d"
    if python3 -I "$T/t.py" "$T/bad" "$T/d" > /dev/null 2>&1; then echo "FAIL 改坏了没发现：$s"; exit 1; fi
    n=$((n + 1))
done <<'M'
s/MAP_SHARED/MAP_PRIVATE/
s/#define NAMED 96/#define NAMED 92/
s/ || serial & LONG//
s/serial >> 24 != LEN || //
s/if (memcmp(v, from, LEN + 1)) return -2;//
s/at + sizeof NAME <= n/at < n/
s/memcmp(m + at, NAME, sizeof NAME)/memcmp(m + at, NAME, sizeof NAME - 1)/
s/ | O_NOFOLLOW//
s/LEN - 1, (uint8_t)to\[LEN - 1\]/LEN - 2, (uint8_t)to[LEN - 1]/
M
echo "ok   故意改坏 $n 处，都抓到了"
NDK="${NDK:-$(ls -d "${ANDROID_HOME:-/opt/android-sdk}"/ndk/* 2>/dev/null | tail -1)}"
CC="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android30-clang"
if [ -x "$CC" ]; then "$CC" -static -O2 -Wall -Wextra -Werror -s -o "$T/arm64" "$HERE/romsoc.c"; echo "ok   手机用的能编（只编不跑），$(stat -c %s "$T/arm64") 字节"; fi
