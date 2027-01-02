#!/bin/bash
# 安全密钥服务和门卫（tee.h、vmkeys.c、vmgk.c，见 docs/tee.md）的离线测试，不启动虚拟机。要 root（在自己的挂载空间里试绑定）、libssl-dev。
# 用法：tee-test.sh [vendor.img [libcrypto.so [aidl 目录]]]
#   vendor.img    底座的：用真的 keymint 和库来改，核对每个名字都接得上
#   libcrypto.so  底座用的那份（system 的 com.android.vndk.current.apex 里 lib64/ 下），核对要的函数都有
#   aidl 目录     aidl/ 下是 AOSP（Apache 2.0）的 gatekeeper、keymint、secureclock 接口，ndk/android/ 下同 vmvib-test.sh（要安卓 16 起的头文件，旧的编不过）：拿官方 aidl 工具生成的客户端来对
# MUTATE=1       再把几处关键的地方故意写坏，每一处都要被抓到
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_HOME:-/opt/android-sdk}"
NDK="$(ls -d "$SDK"/ndk/*/toolchains/llvm/prebuilt/linux-x86_64 | tail -1)"
V="${1:-}"; CRYPTO="${2:-}"; A="${3:-}"
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
SRC="$HERE"
mkdir -p "$T/inc/android" "$T/keys"
for h in binder_ibinder binder_parcel binder_status; do cp "$NDK/sysroot/usr/include/android/$h.h" "$T/inc/android/"; done
F=(-O1 -g -D_GNU_SOURCE -Wall -Wextra -Wno-nullability-completeness -I"$T/inc" "-D__INTRODUCED_IN(x)=" "-D__INTRODUCED_IN_LLNDK(x)=")
GF=(-O1 -g -D_GNU_SOURCE -Wall -Wextra) SAN=(-fsanitize=address,undefined -fno-sanitize-recover=all)   # gcc：这台机器的 clang 没带 asan
G=()
if [ -n "$A" ]; then
  A="$(cd "$A" && pwd)"
  "$(ls -d "$SDK"/build-tools/* | tail -1)/aidl" --lang=ndk --structured --stability vintf -v 1 --hash d877e8a1608a00fd9068bcd7e69ea480a7ea17f0 \
    --min_sdk_version 30 -I "$A/aidl" -o "$T/gen" -h "$T/gen/include" $(find "$A/aidl" -name '*.aidl')
  cp "$A"/ndk/android/*.h "$T/inc/android/"
  for h in ibinder parcel; do   # 平台的头文件里用到的只有这两个（用完清掉缓冲，和编解码无关）
    [ -e "$T/inc/android/binder_${h}_platform.h" ] || printf '#pragma once\n#include <android/binder_%s.h>\n#ifndef VM_PF\n#define VM_PF\nenum { FLAG_CLEAR_BUF = 0x20 };\nstatic inline void AParcel_markSensitive(const AParcel *) {}\n#endif\n' $h > "$T/inc/android/binder_${h}_platform.h"
  done
  G=(-DAIDL -I"$T/gen/include" $(find "$T/gen" -name '*.cpp'))
fi
# 冒充 App 包好的证书那份，和 TeeKeys.java 一个格式
python3 -I - "$T/keys" <<'P'
import ctypes, ctypes.util, os, struct, sys
d = sys.argv[1]
open(d + "/km", "wb").write(b"01234567890123456789012345678901" + b"A" * 32)
open(d + "/gk", "wb").write(b"G" * 32)
body = b"".join(struct.pack(">I", len(x)) + x for x in (b"rk", b"rc", b"eckey", b"eccert", b"root"))
c = ctypes.CDLL(ctypes.util.find_library("crypto"))
for n in ("EVP_CIPHER_CTX_new", "EVP_aes_256_gcm"): getattr(c, n).restype = ctypes.c_void_p
x, iv, out, n, tag = ctypes.c_void_p(c.EVP_CIPHER_CTX_new()), os.urandom(12), ctypes.create_string_buffer(len(body)), ctypes.c_int(), ctypes.create_string_buffer(16)
assert c.EVP_EncryptInit_ex(x, ctypes.c_void_p(c.EVP_aes_256_gcm()), None, b"A" * 32, iv)
assert c.EVP_EncryptUpdate(x, None, ctypes.byref(n), b"VMA\1", 4) and c.EVP_EncryptUpdate(x, out, ctypes.byref(n), body, len(body))
assert c.EVP_EncryptFinal_ex(x, ctypes.create_string_buffer(16), ctypes.byref(n)) and c.EVP_CIPHER_CTX_ctrl(x, 16, 16, tag)
open(d + "/att", "wb").write(b"VMA\1" + iv + out.raw + tag.raw)
P

keys() {
  gcc "${GF[@]}" "${SAN[@]}" -DVMKEYS_DIR="\"$T/keys\"" -I"$SRC" -c -o "$T/k.o" "$SRC/vmkeys-test.c" && g++ "${SAN[@]}" -o "$T/k" "$T/k.o" -lcrypto && "$T/k" || return 1
  for f in km att; do   # 读不到、坏了的：进程直接退出，不往下走
    cp "$T/keys/$f" "$T/save"; for how in none cut flip; do
      case $how in none) rm "$T/keys/$f";; cut) head -c 40 "$T/save" > "$T/keys/$f";; flip) [ $f = km ] && continue; python3 -I -c 'import sys;b=bytearray(open(sys.argv[1],"rb").read());b[30]^=1;open(sys.argv[2],"wb").write(b)' "$T/save" "$T/keys/$f";; esac
      if "$T/k" >"$T/o" 2>&1 || grep -q . <(grep -v "读不出来" "$T/o"); then echo "失败 $f $how：还在跑"; cp "$T/save" "$T/keys/$f"; return 1; fi
    done; cp "$T/save" "$T/keys/$f"; done
  echo "  ok   密钥读不到、坏了：不起"
}
gk() {
  cat > "$T/g.c" <<'C'
extern unsigned long vm_now;
static const char *fail_file;
#define CLOCK_MS vm_now
#define FAIL_FILE fail_file
#define main vmgk_main
#include "vmgk.c"
#undef main
__attribute__((constructor)) static void first(void) { fail_file = getenv("FAIL"); }
void vmgk_restart(int lose) {
    if (fail_fd >= 0) close(fail_fd);
    fail_fd = -1;
    memset(fails, 0, sizeof fails);
    boot++;
    vm_now = 5000;
    if (lose) fail_file = "/nonexistent/x";
}
C
  clang "${F[@]}" -I"$SRC" -DVMKEYS_DIR="\"$T/keys\"" -c -o "$T/g.o" "$T/g.c" &&
    clang++ -std=c++17 "${F[@]}" -Wno-unused-parameter -rdynamic -o "$T/g" "$HERE/vmgk-test.cpp" "$T/g.o" ${G[@]+"${G[@]}"} -lcrypto -lpthread -ldl && rm -f "$T/fail" && FAIL="$T/fail" "$T/g"
}
vin() {
  clang -O1 -g -Wall -Wno-unused-function -Wno-return-type -I"$SRC" -I"$HERE/../../bench/native" -DNEWROOT='"/mnt"' -DCMDLINE_PATH="\"$T/cmdline\"" -DTEE_DIR="\"$T/tee\"" -DVMKEYS_SO="\"$T/vmkeys.so\"" \
    -DVMGK_PROG="\"$T/vmgk\"" -DDEV_DIR="\"$T/dev\"" -o "$T/v" "$SRC/tee-test.c" -lutil || return 1
  mkdir -p "$T/dev" "$T/at"; rm -rf "$T/tee"
  truncate -s 32M "$T/data.img"; mke2fs -q -F -t ext4 "$T/data.img"
  R=()
  if [ -n "$V" ]; then
    debugfs -R "cat /lib64/libpuresoftkeymasterdevice.so" "$V" 2>/dev/null > "$T/real.so"; debugfs -R "cat /bin/hw/android.hardware.security.keymint-service" "$V" 2>/dev/null > "$T/real.bin"
    R=("$T/real.so" "$T/real.bin")
  fi
  DATA_IMG="$T/data.img" T="$T" unshare -m bash -ec '
    mount --make-rprivate /
    L=$(losetup -f --show "$DATA_IMG"); trap "losetup -d $L" EXIT
    mkdir -p "$T/newdev/pts"; mount -t tmpfs tmpfs "$T/newdev"; mkdir "$T/newdev/pts"; mount --bind /dev/pts "$T/newdev/pts"   # /dev 换成没有 kmsg 的，vinit 就把话写到标准输出
    ln -s pts/ptmx "$T/newdev/ptmx"; cp -a /dev/null /dev/urandom "$L" "$T/newdev/"; mount --move "$T/newdev" /dev
    ln -sf "$L" "$T/dev/ubdc"
    d="$T/at"; mount "$L" "$d"
    mkdir -p "$d"/system/users/0 "$d"/system_de/0/spblob "$d"/misc/keystore/user_0 "$d"/misc/gatekeeper "$d"/vendor/vmgk "$d"/app/a "$d"/media/0
    touch "$d"/system/{locksettings.db,locksettings.db-wal,packages.xml,gatekeeper.password.key,password.key} "$d"/system_de/0/spblob/x.pwd "$d"/misc/keystore/{persistent.sqlite,user_0/k} "$d"/misc/gatekeeper/.coldboot \
      "$d"/vendor/vmgk/fail "$d"/app/a/base.apk "$d"/media/0/photo.jpg
    umount "$d"
    "$T/v" "$@"
    while umount -l /mnt 2>/dev/null; do :; done
    mount -o ro "$L" "$d"; (cd "$d" && find . -type f | sort | tr "\n" " "; find . -type d | sort | tr "\n" " ") > "$T/left"; umount "$d"' sh ${R[@]+"${R[@]}"} || return 1
  local want="./app/a/base.apk ./media/0/photo.jpg ./system/packages.xml . ./app ./app/a ./lost+found ./media ./media/0 ./misc ./misc/gatekeeper ./misc/keystore ./system ./system/users ./system/users/0 ./system_de ./system_de/0 ./system_de/0/spblob ./vendor ./vendor/vmgk "
  [ "$(cat "$T/left")" = "$want" ] && echo "  ok   只清了锁屏和旧密钥，应用、照片、别的设置都在" || { echo "失败 清错了：$(cat "$T/left")"; return 1; }
}
links() {   # 名字都接得上：真的编一遍 arm64 的
  local cc="$NDK/bin/aarch64-linux-android30-clang" nm="$NDK/bin/llvm-nm" rel="$NDK/bin/llvm-readelf"
  "$HERE/tee-stub.sh" "$cc" "$T/stub"
  grep -A99 "tee-stub.sh\" \"" "$HERE/../build-app.sh" | grep -B99 -m1 'R/vmgk"' | sed 1d > "$T/build"   # 就用打包那几行
  (set -e; HERE="$T/h" NB="$NDK/bin" R="$T"; mkdir -p "$T/h/.work"; ln -sfn "$SRC" "$T/h/vinit"; ln -sfn "$T/stub" "$T/h/.work/teestub"; . "$T/build") || return 1
  "$rel" -d "$T/vmkeys.so" | grep -q 'soname: \[libsoft_attestation_cert.so\]' || { echo "失败 soname"; return 1; }
  "$nm" -D --defined-only "$T/vmkeys.so" | awk '{print $3}' | sort > "$T/have"
  [ "$(wc -l < "$T/have")" = 5 ] || { echo "失败 vmkeys.so 给出的名字：$(cat "$T/have")"; return 1; }
  echo "  ok   两个程序编得过，vmkeys.so 正好给出五个名字"
  [ -n "$V" ] || return 0
  for f in libkeymaster_portable.so libsoft_attestation_cert.so; do debugfs -R "cat /lib64/$f" "$V" 2>/dev/null > "$T/$f"; done
  sed 's/IntegrityAssuredBlobE/IntegrityAssuredVlobE/;s/FullUpgradeSoftKeyBlobE/FullUpgradeSoftKeyVlobE/' <("$nm" -D --undefined-only "$T/real.so" | awk '{print $2}') | sort > "$T/need"
  [ -z "$(comm -13 "$T/need" "$T/have")" ] && [ "$(grep -c Vlob "$T/need")" = 3 ] || { echo "失败 有没人要的名字"; return 1; }
  [ -z "$(comm -23 <("$nm" -D --defined-only "$T/libsoft_attestation_cert.so" | awk '{print $3}' | grep -v __cfi_check | sort) "$T/have")" ] || { echo "失败 原来那个库给的，我们没给全"; return 1; }
  { "$nm" -D --defined-only "$T/libkeymaster_portable.so"; [ -z "$CRYPTO" ] || "$nm" -D --defined-only "$CRYPTO"; } | awk '{print $3}' | sed 's/@.*//' | sort -u > "$T/given"
  for p in vmkeys.so vmgk; do
    miss="$(comm -23 <("$nm" -D --undefined-only "$T/$p" | awk '{print $2}' | grep -E '^(_ZN9keymaster|EVP_|RAND_|HMAC)' | sort) "$T/given")"
    [ -n "$CRYPTO" ] || miss="$(grep -v -E '^(EVP_|RAND_|HMAC)' <<< "$miss" || true)"
    [ -z "$miss" ] || { echo "失败 $p 要的底座里没有：$miss"; return 1; }
  done
  echo "  ok   和真的底座对过：要的都有，给的都有人要"
}
echo "vmkeys："; keys; echo "vmgk："; gk; echo "vinit："; vin; echo "连接："; links
if [ "${MUTATE:-}" = 1 ]; then
  echo "故意写坏："
  n=0
  mut() {   # 哪一组 文件 原文 改成
    rm -rf "$T/m"; mkdir "$T/m"; cp "$HERE"/*.h "$HERE"/*.c "$T/m/"
    python3 -I - "$T/m/$2" "$3" "$4" <<'P'
import sys
p, a, b = sys.argv[1:]
s = open(p).read()
assert s.count(a) == 1, (s.count(a), a)
open(p, "w").write(s.replace(a, b))
P
    sed -i 's#"\.\./\.\./bench/native/#"'"$HERE"'/../../bench/native/#;s#"\.\./gpu/#"'"$HERE"'/../gpu/#' "$T/m/vinit.c"
    SRC="$T/m"; cp "$HERE/vmkeys-test.c" "$HERE/tee-test.c" "$T/m/"
    if ("$1") > "$T/mo" 2>&1; then echo "失败 没抓到：$3 → $4"; exit 1; fi
    grep -q "error:" "$T/mo" && { echo "失败 是编不过，不算抓到："; grep error: "$T/mo"; exit 1; }
    n=$((n + 1)); SRC="$HERE"
  }
  mut keys vmkeys.c 'if (n < 0) return INVALID_KEY_BLOB;' 'if (n < 0) { b.p = malloc(in->n); memcpy(b.p, in->p, n = in->n); }'
  mut keys vmkeys.c 'if (!r) return;' 'return;'
  mut keys vmkeys.c 'return sealed(real_up(key, os, patch, vendor, boot, params, out), out);' 'return real_up(key, os, patch, vendor, boot, params, out);'
  mut keys vmcrypt.h 'EVP_DecryptFinal_ex(c, b + len, &e) == 1' '(EVP_DecryptFinal_ex(c, b + len, &e), 1)'
  mut gk vmgk.c 'if (f->count < UINT32_MAX) f->count++;' ''
  mut gk vmgk.c 'if (w && (f->boot != boot || now < f->last)) {' 'if (w && f->boot != boot) return 0; if (0) {'
  mut gk vmgk.c 'if (w && now < f->last + w) return (uint32_t)(f->last + w - now);' ''
  mut gk vmgk.c 'return !d;' 'return 1;'
  mut gk vmgk.c 'same(soft, h->signature) ? GK_REENROLL : GK_FAIL' 'GK_FAIL'
  mut gk vmgk.c 'int ok = code >= 0;' 'int ok = code == GK_OK;'
  mut gk vmgk.c 'pwrite(fail_fd, f, sizeof *f, at) != sizeof *f' '0'
  mut gk vmgk.c 'h.user_id = o.user_id;' 'h.user_id = 5;'
  mut vin tee.h 't.c_lflag &= ~(ECHO | ECHOE | ECHOK | ECHONL);' ''
  mut vin tee.h 'if (!memcmp(sum, want, 4)) r = 1;' 'r = 1;'
  mut vin tee.h 'if (r < 0) tee_fail(why ? "unsupported" : "no key");' 'if (r < 0) return;'
  mut vin tee.h 'if (!at || memmem(at + 1' 'if (!at) return 0; if (0 && memmem(at + 1'
  mut vin tee.h 'chmod(p, 0400)' 'chmod(p, 0444)'
  mut vin tee.h 'if (!part) bad |= rmdir(path) < 0;' ''
  mut vin tee.h '{"/system", "locksettings.db"}, ' ''
  mut vin tee.h $'if (!why) {\n        memcpy(b + TEE' $'if (b) {\n        memcpy(b + TEE'
  echo "  ok   $n 处都抓到了"
fi
echo 全部通过
