#!/bin/bash
# check-ubdqueue.sh - host unit test of the disk when things take long, cloud only: the pipe to the I/O thread is full (patch 0233), and FLUSH
# is an fdatasync() by a thread of its own (patch 0235). ubd_kern.c, ubd_user.c, file.c and helper.c of arch/um as they are, with their real
# threads and pipes, on real files: ubdq_test.c. At the end a power cut after each of 2000 FLUSHes on plain, merged, encrypted and COW disks. Then ways to break them, each of which must be noticed. Never boots anything.
# What a phone needs for an fdatasync() is not tested here. The disk's other halves (merged requests, encryption): ../ubdcrypt.
#
# usage: bash bench/uml/tests/ubdqueue/check-ubdqueue.sh [outdir]     (default: a mktemp -d); two minutes
# env:   KSRC=<kernel tree>, default: bench/uml/.work/src, where build.sh puts the patches on
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
S="${KSRC:-$HERE/../../.work/src}"
OUT="${1:-$(mktemp -d)}"; mkdir -p "$OUT/gen"/{generated,linux,sysdep} "$OUT/files"; OUT="$(cd "$OUT" && pwd)"
C="$HERE/../ubdcrypt"	# kshim.h: the kernel around ubd_kern.c
grep -q ubd_flush "$S/arch/um/drivers/ubd_kern.c" || { echo "FAIL: $S has no ubd.flush (KSRC= names a kernel tree)" >&2; exit 1; }
# the user-space half is compiled with UML's own headers; these few are made by a kernel build
printf '#pragma once\n#define UM_KERN_PAGE_SIZE 4096\n#define UM_GFP_KERNEL 0\n#define UM_GFP_ATOMIC 1\n#define KERNEL_MADV_REMOVE 9\n' > "$OUT/gen/generated/asm-offsets.h"
: > "$OUT/gen/generated/autoconf.h"
printf '#pragma once\nstruct uml_pt_regs { long none; };\nstruct faultinfo { long none; };\n' > "$OUT/gen/sysdep/ptrace.h"
echo '#pragma once' > "$OUT/gen/sysdep/faultinfo.h"
printf '#pragma once\ntypedef long jmp_buf[32];\n' > "$OUT/gen/sysdep/archsetjmp.h"
printf '#pragma once\n#define __section(s) __attribute__((__section__(s)))\n#undef __used\n#define __used __attribute__((__used__))\n#define __cold\n#define __latent_entropy\n#define __noinitretpoline\n#define __force\n#define __user\n' > "$OUT/gen/linux/compiler_types.h"
cat > "$OUT/rest.c" <<'R'
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
void klog(const char *f, ...) { }
int _printk(const char *f, ...) { return 0; }
void os_warn(const char *f, ...) { }
void (panic)(const char *f, ...) { puts(f); abort(); }
void kfree(const void *p) { free((void *)p); }
void *uml_kmalloc(int n, int g) { return malloc(n); }
char *uml_strdup(const char *s) { return strdup(s); }
char *kernel_strrchr(const char *s, int c) { return strrchr(s, c); }
int __uml_cant_sleep(void) { return 0; }
unsigned long alloc_stack(int o, int a) { abort(); }
void free_stack(unsigned long s, int o) { abort(); }
int execvp_noalloc(char *b, const char *f, char *const a[]) { abort(); }
int os_kernel_pid(void) { return getpid(); }
void os_cohost_pin_wide(void) { }
R
rm -rf "$OUT/src"; mkdir -p "$OUT/src/kern/inc" "$OUT/src/user"
cp "$S"/arch/um/drivers/{ubd_kern.c,ubd.h,cow.h} "$OUT/src/kern/"
cp "$S"/arch/um/drivers/{ubd_user.c,ubd.h,cow.h,cow_sys.h,cow_user.c} "$S"/arch/um/os-Linux/{file.c,helper.c} "$OUT/src/user/"
sed -n 's/^#include <\(linux\/.*\)>$/\1/p' "$OUT/src/kern/ubd_kern.c" | while read -r h; do mkdir -p "$OUT/src/kern/inc/$(dirname "$h")"; echo '#pragma once' > "$OUT/src/kern/inc/$h"; done
for h in kern_util.h irq_kern.h init.h; do echo '#pragma once' > "$OUT/src/kern/inc/$h"; done
echo '#pragma once' > "$OUT/src/kern/mconsole_kern.h"
SH="$S/arch/um/include/shared"
build() { # build <dir> <options...>: <dir>/t
	local d=$1 f w=() o; shift
	o=(-std=gnu11 -g -Wall -Werror -Wno-misleading-indentation -Wno-unused-function -Wno-unused-variable -Wno-unused-but-set-variable -Wno-pointer-sign -Wno-unused-result -fno-strict-aliasing
		-D_GNU_SOURCE -D__UM_HOST__ -DCONFIG_64BIT=1 -DCONFIG_BLK_DEV_UBD=1 "$@")
	for f in "$d"/user/*.c; do
		gcc "${o[@]}" -D__KERNEL__ -DCONFIG_PRINTK=1 -I"$OUT/gen" -I"$d/user" -I"$SH" -I"$SH/skas" -idirafter "$S/include" -include "$S/include/linux/kconfig.h" \
			-include "$S/include/linux/kern_levels.h" -include user.h -c -o "${f%.c}.o" "$f"
	done
	gcc "${o[@]}" '-DIS_ENABLED(x)=0' -I"$d/kern" -I"$d/kern/inc" -I"$OUT/gen" -I"$SH" -I"$SH/skas" -I"$C" -c -o "$d/test.o" "$HERE/ubdq_test.c"
	for f in pwrite pwritev fdatasync sync_file_range; do w+=("-Wl,--wrap=$f"); done
	gcc "$@" "${w[@]}" '-Wl,--defsym=__real_pread=pread' -pthread -o "$d/t" "$d"/user/*.o "$d/test.o" "$OUT/rest.c"
}
build "$OUT/src" -O1 -fsanitize=address,undefined -fno-sanitize-recover=all
export ASAN_OPTIONS=detect_leaks=0
timeout 120 "$OUT/src/t" "$OUT/files"
timeout 120 "$OUT/src/t" "$OUT/files" off
n=0
while IFS='|' read -r f how m; do
	n=$((n + 1))
	rm -rf "$OUT/bad"; cp -r "$OUT/src" "$OUT/bad"
	sed "$m" "$OUT/src/$f" > "$OUT/bad/$f"
	cmp -s "$OUT/src/$f" "$OUT/bad/$f" && { echo "FAIL: nothing to break: $m"; exit 1; }
	build "$OUT/bad" -O1
	# shellcheck disable=SC2086
	timeout 40 "$OUT/bad/t" "$OUT/files" $how > "$OUT/neg.out" 2>&1 && { echo "FAIL: not noticed: $m"; exit 1; }
	[ -z "${V:-}" ] || echo "     $m: $(grep -m1 FAIL "$OUT/neg.out" || echo 'crash or stuck')"
done <<'M'
kern/ubd_kern.c||s/res = BLK_STS_RESOURCE;/res = 13;/
kern/ubd_kern.c||s/^			fd = flush_fd;/			;/
kern/ubd_kern.c||s/os_sync_file(req->fds\[1\])/os_sync_file(req->fds[0])/
kern/ubd_kern.c||s/^			req->error = map_error(-err);/			;/
kern/ubd_kern.c||s/while (err == -EINTR);/while (0);/
kern/ubd_kern.c||s/^#define UBD_WRITEBACK .*/#define UBD_WRITEBACK (160UL << 20)/
kern/ubd_kern.c||s/^#define UBD_WRITEBACK .*/#define UBD_WRITEBACK (8UL << 20)/
kern/ubd_kern.c||s/^		\*req->unsynced = 0;/		;/
kern/ubd_kern.c||s/req_op(req->req) == REQ_OP_WRITE)$/1)/
kern/ubd_kern.c||s/req->error = update_bitmap(req, desc);/;/
kern/ubd_kern.c||s/^		os_kill_helper_thread(flush_td);/		;/
kern/ubd_kern.c|off|s/^	if (!ubd_flush)$/	if (0)/
user/ubd_user.c||s/SYNC_FILE_RANGE_WRITE/SYNC_FILE_RANGE_WAIT_AFTER/
user/ubd_user.c||/^int ubd_flush_poll/,/^}/s/flush_pollfd/kernel_pollfd/
M
rm -rf "$OUT/files" "$OUT/bad"
echo "ok: $n broken versions are noticed"
