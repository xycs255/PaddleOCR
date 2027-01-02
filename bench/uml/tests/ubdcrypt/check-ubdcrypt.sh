#!/bin/bash
# check-ubdcrypt.sh - host tests of the disk with merged requests (patch 0141) and the encrypted one (0142), cloud only.
# Never boots anything.
#  cipher    bench/native/vmxts.c against OpenSSL, the kernel's generic AES and testmgr.h, a disk model, and as arm64
#            machine code, built as the App and as the kernel build it, run instruction by instruction (a64.py)
#  one file  the kernel's copy of vmxts.{c,h} is bench/native's
#  ubd       all of ubd_kern.c with its user-space half and its thread, under made-up requests (ubd_test.c)
#  as before a disk without the new flags makes the same host calls and has the same limits as before the two patches
#  key       the frame on standard input, everything that can be wrong with it, and where the key is in memory (keyframe.py)
#  broken    each of these must be noticed: see the end
# Not covered: a real block layer, bionic, arm64's real AES unit and speed. For those there is `vmperf --disk` on the phone.
#
# usage: bash bench/uml/tests/ubdcrypt/check-ubdcrypt.sh [outdir]     (default: a mktemp -d); about a quarter of an hour
# env:   KSRC=<kernel tree>, default: bench/uml/.work/src, where build.sh puts the patches on
#        KOBJ=<its build directory>: also take the vmxts.o the kernel's own build made
# needs: libssl-dev, the NDK
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="${REPO:-$(cd "$HERE/../../../.." && pwd)}"
S="${KSRC:-$REPO/bench/uml/.work/src}"
OUT="${1:-$(mktemp -d)}"
N="$REPO/bench/native"
mkdir -p "$OUT"; OUT="$(cd "$OUT" && pwd)"
[ "$(uname -m)" = x86_64 ] || { echo "FAIL: written for an x86-64 machine" >&2; exit 1; }
for f in drivers/ubd_kern.c drivers/ubd_user.c drivers/ubd_crypt_user.c drivers/vmxts.c drivers/cow_user.c os-Linux/file.c os-Linux/helper.c os-Linux/crash.c kernel/um_arch.c; do
	[ -s "$S/arch/um/$f" ] || { echo "FAIL: no $S/arch/um/$f (KSRC= names a kernel tree)" >&2; exit 1; }
done
NB="${NDK:-${ANDROID_HOME:-/opt/android-sdk}/ndk/30.0.16248370}/toolchains/llvm/prebuilt/linux-x86_64/bin"
echo "out dir: $OUT, sources from $S"

# ---- one file
for x in c h; do
	cmp "$N/vmxts.$x" "$S/arch/um/drivers/vmxts.$x" || { echo "FAIL: the kernel's vmxts.$x is not bench/native's" >&2; exit 1; }
done
# and what the patch in the repository brings, whatever tree this is
mkdir -p "$OUT/frompatch"; (cd "$OUT/frompatch" && rm -rf arch && git -c core.autocrlf=false apply --unsafe-paths --include='arch/um/drivers/vmxts.*' "$REPO"/bench/uml/patches/0142-*.patch)
for x in c h; do cmp "$N/vmxts.$x" "$OUT/frompatch/arch/um/drivers/vmxts.$x" || { echo "FAIL: patch 0142 brings another vmxts.$x" >&2; exit 1; }; done
echo "ok: vmxts.c and vmxts.h are the same in bench/native, the patch and the kernel tree"

# ---- cipher
WARN=(-Wall -Wextra -Werror -Wno-sign-compare -Wno-unused-parameter -Wno-unused-function)
sed -e '/^#include/d' -e '/^#if IS_ENABLED(CONFIG_CRYPTO_LIB_AES_CBC_MACS)/,$d' "$S/lib/crypto/aes.c" > "$OUT/kaes_cut.inc"
{
	echo 'struct cipher_testvec { const char *key, *iv, *iv_out, *ptext, *ctext; unsigned char wk; unsigned short klen; unsigned int len; _Bool fips_skip; int setkey_error, crypt_error; };'
	sed -n '/^static const struct cipher_testvec aes_xts_tv_template\[\]/,/^};/p' "$S/crypto/testmgr.h"
} > "$OUT/vectors.inc"
cipher() { # cipher <name> <vmxts.c> <options...>
	local o=$1 c=$2; shift 2
	gcc -std=gnu11 -g "${WARN[@]}" "$@" -DVMX_TEST_NEON='"neon.h"' -I"$HERE" -I"$N" -I"$OUT" -o "$OUT/$o" "$HERE/cipher_test.c" "$c" -lcrypto
}
cipher cipher_test "$N/vmxts.c" -O2
cipher cipher_ubsan "$N/vmxts.c" -O1 -fsanitize=address,undefined -fno-sanitize=shift-base -fno-sanitize-recover=all	# shift-base: aes.c of the kernel
"$OUT/cipher_test"
"$OUT/cipher_test" --shared "$N/testdata/vmxts.txt"
"$OUT/cipher_ubsan" | tail -1
"$OUT/cipher_test" --make "$OUT/vmxts.txt"; cmp "$OUT/vmxts.txt" "$N/testdata/vmxts.txt"

"$OUT/cipher_test" --cases "$OUT/cases.txt"
arm64() { # arm64 <what> <vmxts.o>
	bash "$HERE/a64link.sh" "$2" "$OUT/a64"
	echo -n "$1: "
	python3 -I -B "$HERE/a64.py" "$OUT/a64.dis" "$OUT/a64.bin" 0x10000 "$OUT/cases.txt" "$N/testdata/vmxts.txt"
}
CC64=("$NB/aarch64-linux-android30-clang" -march=armv8-a+aes "${WARN[@]}")
"${CC64[@]}" -O2 -fPIC -c -o "$OUT/app.o" "$N/vmxts.c"; arm64 "as the App builds it" "$OUT/app.o"
"${CC64[@]}" -Os -O2 -fno-strict-aliasing -fno-PIE -fno-omit-frame-pointer -fno-optimize-sibling-calls -ftrivial-auto-var-init=zero -fshort-wchar -funsigned-char \
	-c -o "$OUT/kernel.o" "$N/vmxts.c"; arm64 "with the kernel's options" "$OUT/kernel.o"
[ -z "${KOBJ:-}" ] || arm64 "out of the kernel's build" "$KOBJ/arch/um/drivers/vmxts.o"

# ---- ubd
rm -rf "$OUT/gen" "$OUT/new" "$OUT/old"
mkdir -p "$OUT/gen/generated" "$OUT/gen/linux" "$OUT/gen/sysdep"
# the user-space half is compiled with UML's own headers; these few are made by a kernel build, or are the host's registers
printf '#pragma once\n#define UM_KERN_PAGE_SIZE 4096\n#define UM_GFP_KERNEL 0\n#define UM_GFP_ATOMIC 1\n#define KERNEL_MADV_REMOVE 9\n' > "$OUT/gen/generated/asm-offsets.h"
: > "$OUT/gen/generated/autoconf.h"
printf '#pragma once\nstruct uml_pt_regs { long none; };\nstruct faultinfo { long none; };\n' > "$OUT/gen/sysdep/ptrace.h"
echo '#pragma once' > "$OUT/gen/sysdep/faultinfo.h"
printf '#pragma once\ntypedef long jmp_buf[32];\n' > "$OUT/gen/sysdep/archsetjmp.h"
printf '#pragma once\n#define __section(s) __attribute__((__section__(s)))\n#undef __used\n#define __used __attribute__((__used__))\n#define __cold\n#define __latent_entropy\n#define __noinitretpoline\n#define __force\n#define __user\n' > "$OUT/gen/linux/compiler_types.h"
# where the linker puts __uml_setup()'s table
printf 'SECTIONS { .uml.setup.init : { __uml_setup_start = .; KEEP(*(.uml.setup.init)) __uml_setup_end = .; } } INSERT AFTER .data;\n' > "$OUT/setup.ld"
cut_fn() { # cut_fn <file> <first line's pattern>     a function up to its closing brace
	sed -n "/^$2/,/^}/p" "$1" > "$OUT/one"
	[ -s "$OUT/one" ] || { echo "FAIL: $1 has no '$2' where it was" >&2; exit 1; }
	cat "$OUT/one"
}
cut_fn "$S/block/blk-merge.c" 'static inline unsigned get_max_io_size' > "$OUT/split.inc"
{
	printf 'struct uml_param { const char *str; int (*setup_func)(char *, int *); };\nextern struct uml_param __uml_setup_start, __uml_setup_end;\n'
	cut_fn "$S/arch/um/kernel/um_arch.c" 'static void __init uml_checksetup('
} > "$OUT/checksetup.inc"
{	# the I/O thread's signal stack, as it is
	printf '#include <signal.h>\n#include <sys/mman.h>\n#include <sys/syscall.h>\n#include <unistd.h>\n#define sys(n, a, b, c, d) syscall(n, a, b, c, d)\n'
	printf 'static __thread const char *thread_name;\nstatic __thread int thread_tid, thread_keep;\nvoid os_crash_thread(const char *, int);\n'
	sed -n '/^#define CRASH_THREAD_STACK/p;/^static const int fault_sigs\[\]/p' "$S/arch/um/os-Linux/crash.c"
	cut_fn "$S/arch/um/os-Linux/crash.c" 'void os_crash_thread_mask('
	cut_fn "$S/arch/um/os-Linux/crash.c" 'void os_crash_thread('
} > "$OUT/crash_cut.c"
# the frame is taken where nothing of the guest runs: right after the checks of the host, before memory is set up
cut_fn "$S/arch/um/kernel/um_arch.c" 'int __init linux_main(' | grep -v '^$' | grep -A2 'os_early_checks();' | tail -1 | grep -q 'ubd_crypt_boot(argc, argv);' ||
	{ echo "FAIL: linux_main() does not take the key right after os_early_checks()" >&2; exit 1; }

tree() { # tree <dir> <kernel tree>     the sources of one build
	mkdir -p "$1/kern/inc" "$1/shared"
	cp "$2"/arch/um/drivers/{ubd_kern.c,ubd.h,cow.h} "$1/kern/"
	mkdir -p "$1/user"; cp "$2"/arch/um/drivers/{ubd.h,cow.h,cow_sys.h,ubd_user.c,cow_user.c} "$2"/arch/um/os-Linux/{file.c,helper.c} "$1/user/"
	cp -r "$2"/arch/um/include/shared/. "$1/shared/"
	for f in ubd_crypt_user.c vmxts.c vmxts.h; do [ ! -e "$2/arch/um/drivers/$f" ] || cp "$2/arch/um/drivers/$f" "$1/user/"; done
	# the kernel's own headers are empty for ubd_kern.c, kshim.h has what is needed
	sed -n 's/^#include <\(linux\/.*\)>$/\1/p' "$1/kern/ubd_kern.c" | while read -r h; do mkdir -p "$1/kern/inc/$(dirname "$h")"; echo '#pragma once' > "$1/kern/inc/$h"; done
	for h in kern_util.h irq_kern.h init.h; do echo '#pragma once' > "$1/kern/inc/$h"; done
	echo '#pragma once' > "$1/kern/mconsole_kern.h"
}
build() { # build <out> <dir of tree()> <options...>
	local o=$1 d=$2 f wrap=() ; shift 2
	local common=(-std=gnu11 -g -Wall -Werror -Wno-misleading-indentation -Wno-unused-function -Wno-pointer-sign -Wno-unused-result -fno-strict-aliasing -D_GNU_SOURCE -D__UM_HOST__ -DCONFIG_64BIT=1 -DCONFIG_BLK_DEV_UBD=1 "$@")
	mkdir -p "$d/obj"
	for f in "$d"/user/*.c; do
		gcc "${common[@]}" -D__KERNEL__ -DCONFIG_PRINTK=1 -DVMX_TEST_NEON='"neon.h"' -I"$OUT/gen" -I"$d/user" -I"$d/shared" -I"$d/shared/skas" -idirafter "$S/include" -I"$HERE" \
			-include "$S/include/linux/kconfig.h" -include "$S/include/linux/kern_levels.h" -include user.h -c -o "$d/obj/$(basename "$f" .c).o" "$f"
	done
	gcc "${common[@]}" '-DIS_ENABLED(x)=0' -I"$d/kern" -I"$d/kern/inc" -I"$OUT/gen" -I"$d/shared" -I"$d/shared/skas" -I"$OUT" -I"$HERE" -c -o "$d/obj/test.o" "$HERE/ubd_test.c"
	gcc "${common[@]}" -Wno-unused-parameter -I"$HERE" -c -o "$d/obj/host.o" "$HERE/host.c"
	gcc "${common[@]}" -c -o "$d/obj/crash.o" "$OUT/crash_cut.c"
	for f in pread pwrite preadv pwritev fallocate fdatasync open open64 lseek64 vmx_usable; do wrap+=("-Wl,--wrap=$f"); done
	gcc "$@" "${wrap[@]}" -Wl,-T,"$OUT/setup.ld" -pthread -o "$OUT/$o" "$d"/obj/*.o -lcrypto
}
DISKS="$OUT/disks"; mkdir -p "$DISKS"
tree "$OUT/new" "$S"
build ubd_test "$OUT/new" -O1
timeout 300 "$OUT/ubd_test" "$DISKS"
build ubd_ubsan "$OUT/new" -O1 -fsanitize=undefined,address -fno-sanitize-recover=all
ASAN_OPTIONS=detect_leaks=0:use_sigaltstack=0 timeout 300 "$OUT/ubd_ubsan" "$DISKS" | tail -1

# ---- as before
mkdir -p "$OUT/was"; rm -rf "$OUT/was/arch"
(cd "$S" && cp --parents -r arch/um/drivers arch/um/os-Linux arch/um/include/shared arch/um/kernel/um_arch.c arch/um/kernel/umlstat.c "$OUT/was/")
# first what came after them: patches 0235 and 0233, ubd=merge, and cohost_pin's calls in helper.c
for p in "$REPO"/bench/uml/patches/0235-*.patch "$REPO"/bench/uml/patches/0233-*.patch; do (cd "$OUT/was" && patch -R -p1 -s --no-backup-if-mismatch < "$p"); done
python3 -I - "$OUT/was/arch/um" <<'PY'
import re, sys
p = sys.argv[1] + '/drivers/ubd_kern.c'; s = open(p).read()
for a, b in ((r'static bool global_merged;.*\n', ''), (r'\t\tif \(!strcmp\(str, "merge"\)\) \{\n.*\n.*\n\t\t\}\n', ''),
             (r'\tif \(global_merged && .*\n.*\n.*\n\t\}\n', ''), (r"(It includes 'd'\.\\n)\"\n\"    ubd=merge gives .*\\n\\n\"", r'\1\\n"')):
    s, n = re.subn(a, b, s); assert n == 1, a
open(p, 'w').write(s)
p = sys.argv[1] + '/os-Linux/helper.c'; s = open(p).read()
open(p, 'w').write(s.replace('\tos_cohost_pin_wide();\n', ''))
PY
for p in "$REPO"/bench/uml/patches/0142-*.patch "$REPO"/bench/uml/patches/0141-*.patch; do (cd "$OUT/was" && patch -R -p1 -s --no-backup-if-mismatch < "$p"); done
! grep -q "ubd_rw_iov\|ubd_crypt" -r "$OUT/was/arch/um/drivers" || { echo "FAIL: that is not how ubd was before" >&2; exit 1; }
tree "$OUT/old" "$OUT/was"
build ubd_old "$OUT/old" -O1 -DOLD
for f in "" r s c t sct cow d rd; do
	for w in old test; do "$OUT/ubd_$w" --trace "$f" "$DISKS" > "$OUT/trace.$w" || { tail -3 "$OUT/trace.$w"; echo "FAIL: --trace '$f'"; exit 1; }; done
	if [[ $f == *d ]]; then
		# the one difference: it no longer looks for a COW header to learn the size (open, reads, seeks before the disk is there)
		cmp -s "$OUT/trace.old" "$OUT/trace.test" && { echo "FAIL: 'd' still looks for a COW header"; exit 1; }
		for w in old test; do sed -n '/^.*: cap /,$p' "$OUT/trace.$w" | sed 's/fd[0-9]*//' > "$OUT/trace.$w.2"; done
		cmp "$OUT/trace.old.2" "$OUT/trace.test.2"
	else
		cmp "$OUT/trace.old" "$OUT/trace.test" || { echo "FAIL: a disk with '$f' does something else than before"; exit 1; }
	fi
	[ "$(wc -l < "$OUT/trace.test")" -gt 100 ] || { echo "FAIL: nothing in the trace of '$f'"; exit 1; }
	echo "ok: flags '$f': the same $(wc -l < "$OUT/trace.test") host calls and limits as before the patches"
done

# ---- ubd=merge
rm -rf "$OUT/mrg"; cp -r "$OUT/new" "$OUT/mrg"
sed 's/^static bool global_merged;/static bool global_merged = true;/' "$OUT/new/kern/ubd_kern.c" > "$OUT/mrg/kern/ubd_kern.c"
cmp -s "$OUT/new/kern/ubd_kern.c" "$OUT/mrg/kern/ubd_kern.c" && { echo "FAIL: ubd_kern.c has no global_merged where it was"; exit 1; }
build ubd_merge "$OUT/mrg" -O1
for f in "" r c cow; do		# what the disk is called in the trace is the only thing that may differ
	m="m$f"; [ "$f" != cow ] || m=cow
	"$OUT/ubd_test" --trace "$m" "$DISKS" | sed "s/^$m:/:/" > "$OUT/trace.m"; "$OUT/ubd_merge" --trace "$f" "$DISKS" | sed "s/^$f:/:/" > "$OUT/trace.all"
	cmp "$OUT/trace.m" "$OUT/trace.all" || { echo "FAIL: ubd=merge with '$f' is not '$m'"; exit 1; }
	"$OUT/ubd_test" --trace "$f" "$DISKS" | sed "s/^$f:/:/" | cmp -s - "$OUT/trace.all" && [ "$f" != cow ] && { echo "FAIL: ubd=merge changes nothing for '$f'"; exit 1; }
	echo "ok: ubd=merge: a disk with '$f' is as with '$m'"
done

# ---- key
python3 -I -B -u "$HERE/keyframe.py" "$HERE" "$OUT/ubd_test" "$OUT/cipher_test" "$DISKS"

# ---- broken on purpose
bad_cipher() { # bad_cipher <name> <sed script>
	sed "$2" "$N/vmxts.c" > "$OUT/bad_vmxts.c"
	cmp -s "$N/vmxts.c" "$OUT/bad_vmxts.c" && { echo "FAIL: '$1' changes nothing" >&2; exit 1; }
	cipher bad_cipher "$OUT/bad_vmxts.c" -O2
	for how in "" "--shared $N/testdata/vmxts.txt"; do
		# shellcheck disable=SC2086
		if "$OUT/bad_cipher" $how > "$OUT/bad.log"; then
			# that file has no holes, so it cannot see these; cipher_test itself, just before, has to
			[ -n "$how" ] && [[ $1 == *zero-rule* ]] && continue
			echo "FAIL: '$1' is not noticed ($how)" >&2; exit 1
		fi
	done
	echo "ok: noticed, $1"
}
bad_cipher tweak-of-the-unit-for-all-sectors 's/i < sector \* (VMX_SECTOR \/ 16)/i < 0 * sector/'
bad_cipher key-halves-swapped 's/expand(k->enc, key);/expand(k->twk, key);/;s/expand(k->twk, key + VMX_KEY \/ 2);/expand(k->enc, key + VMX_KEY \/ 2);/'
bad_cipher unit-number-off-by-one 's/tweak(k, off \/ VMX_UNIT,/tweak(k, off \/ VMX_UNIT + 1,/'
bad_cipher unit-number-32-bit 's/vcreate_u64(unit)/vcreate_u64((uint32_t) unit)/'
bad_cipher no-zero-rule 's/if (is_zero(s)) {/if (0) {/;s/run < n \&\& !is_zero(s + run)/run < n/'
bad_cipher zero-rule-for-the-first-sector-only 's/run < n \&\& !is_zero(s + run)/run < n/'
bad_cipher wrong-doubling 's/vcreate_u64(0x87)/vcreate_u64(0x86)/'
bad_cipher check-value-of-another-unit 's/tweak(k, ~0ULL, 0)/tweak(k, 0, 0)/'

bad_ubd() { # bad_ubd <name> <file under new/> <sed script>
	rm -rf "$OUT/bad"; cp -r "$OUT/new" "$OUT/bad"
	sed "$3" "$OUT/new/$2" > "$OUT/bad/$2"
	cmp -s "$OUT/new/$2" "$OUT/bad/$2" && { echo "FAIL: '$1' changes nothing" >&2; exit 1; }
	build bad_ubd "$OUT/bad" -O1 -Wno-unused-variable -Wno-unused-but-set-variable
	if [ "${KEYFRAME:-}" ]; then
		if timeout 200 python3 -I -B -u "$HERE/keyframe.py" "$HERE" "$OUT/bad_ubd" "$OUT/cipher_test" "$DISKS" > "$OUT/bad.log" 2>&1; then echo "FAIL: '$1' is not noticed" >&2; exit 1; fi
	elif FIRST=1 timeout 120 "$OUT/bad_ubd" "$DISKS" > "$OUT/bad.log" 2>&1; then echo "FAIL: '$1' is not noticed" >&2; exit 1; fi
	echo "ok: noticed, $1: $(grep -m1 FAIL "$OUT/bad.log" || echo "crash or stuck")"
}
U=user/ubd_user.c C=user/ubd_crypt_user.c K=kern/ubd_kern.c
bad_ubd short-read-goes-on-at-the-old-place $U 's/^\t\toff += n;$//'
bad_ubd end-of-file-not-zeroed $U 's/^\t\t\t\tmemset(v->iov_base, 0, v->iov_len);/\t\t\t\t;/'
bad_ubd error-is-lost $U 's/^\t\t\treturn -errno;/\t\t\treturn 0;/'
bad_ubd nothing-written-is-fine $U 's/if (!n \&\& write)/if (0)/'
bad_ubd encrypting-in-place $C 's/vmx_crypt(&secret->key, secret->bounce + done,/vmx_crypt(\&secret->key, (char *) at.v->iov_base + at.done,/'
bad_ubd every-page-the-first $C 's/for (i = 0; i < cnt; off += iov\[i\].iov_len, i++)/for (i = 0; i < cnt; i++)/'
bad_ubd odd-pieces-as-they-are $C 's/odd |= iov\[i\].iov_len % VMX_SECTOR;/;/'
bad_ubd e-forgotten $K 's/io_req->crypt = dev->crypt;/io_req->crypt = 0;/'
bad_ubd e-without-key $K 's/if (ubd_dev->crypt \&\& !ubd_crypt_ready())/if (0)/'
bad_ubd size-from-a-cow-header $K 's/^\tif (ubd_dev->no_cow) {/\tif (0) {/'
bad_ubd m-without-d $K '/case .m.:/,/break;/s/ubd_dev->no_cow = 1;//'
bad_ubd m-stays $K '/not what a line before/,/crypt = 0/s/ubd_dev->merged = 0;//'
bad_ubd e-stays $K '/not what a line before/,/crypt = 0/s/ubd_dev->[a-z]* = 0;//'
bad_ubd old-limits $K 's/lim.physical_block_size = UBD_MERGED_BLOCK;//'
bad_ubd key-in-every-copy $C 's/madvise(p, len, MADV_DONTFORK)/0/'
bad_ubd signal-stack-in-every-copy $C 's/madvise(ss.ss_sp, ss.ss_size, MADV_DONTFORK);//'
bad_ubd thread-on-any-stack $U 's/if (!ubd_crypt_stack(&stack, &size))/if (1)/'
export KEYFRAME=1
bad_ubd plain-start-with-e-and-no-key $C 's/else if (want)/else if (0)/'
bad_ubd two-disks-with-one-key $C 's/if (want > 1)/if (want > 9)/'
bad_ubd check-value-ignored $C 's/return diff ?/return 0 ?/'
bad_ubd frame-left-in-memory $C 's/vmx_wipe(secret->frame, sizeof(secret->frame));/;/'
bad_ubd reads-more-than-the-frame $C 's/read(0, frame + got, UBD_KEY_FRAME - got)/read(0, frame + got, UBD_KEY_FRAME - got + 3)/'
bad_ubd another-exit-code $C 's/exit(UBD_KEY_EXITCODE)/exit(1)/'
bad_ubd ten-seconds-for-each-byte $C 's/^\t\tgot += n;/\t\tgot += n; end = now_ns() + UBD_KEY_SECONDS * 1000000000LL;/'
bad_ubd key-in-a-core-dump $C 's/madvise(p, len, MADV_DONTDUMP)/0/'
unset KEYFRAME
rm -rf "$DISKS" "$OUT/bad"
echo "all ubdcrypt checks passed"
