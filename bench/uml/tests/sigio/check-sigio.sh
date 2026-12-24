#!/bin/bash
# check-sigio.sh - host unit test of the loop over a SIGIO's events in arch/um (kernel/irq.c and
# os-Linux/irq.c), cloud only: the kernel's own code, unchanged, runs in a process on the real
# epoll of the machine, under ASan + UBSan and at -O2. Never boots anything.
#
# usage: bash bench/uml/tests/sigio/check-sigio.sh [outdir]     (default: a mktemp -d)
# env:   KSRC=<kernel tree>, default: bench/uml/.work/src, where build.sh puts the patches on
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../../../.." && pwd)"
S="${KSRC:-$REPO/bench/uml/.work/src}"
OUT="${1:-$(mktemp -d)}"
mkdir -p "$OUT/inc"
OUT="$(cd "$OUT" && pwd)"
for f in kernel/irq.c os-Linux/irq.c; do
	[ -s "$S/arch/um/$f" ] || { echo "FAIL: no $S/arch/um/$f (KSRC= names a kernel tree)" >&2; exit 1; }
done
echo "out dir: $OUT, sources from $S"

# 1) the part of kernel/irq.c, and as much of the headers as os-Linux/irq.c needs
K="$S/arch/um/kernel/irq.c"
{
	sed -n '/^struct irq_reg {$/,/^void sigio_handler(/p' "$K" | sed '$d'
	sed -n '/^void sigio_handler(/,/^}$/p' "$K"
	sed -n '/^unsigned int do_IRQ(/,/^}$/p' "$K"
} > "$OUT/inc/irq_part.inc"
for f in 'struct irq_entry {' 'static void irq_io_loop(' 'static void sigio_reg_handler(' \
	 'static void _sigio_handler(' 'void sigio_handler(' 'unsigned int do_IRQ('; do
	grep -qF "$f" "$OUT/inc/irq_part.inc" || { echo "FAIL: kernel/irq.c has no '$f' where it was" >&2; exit 1; }
done
cat > "$OUT/inc/irq_user.h" <<'E'
#pragma once
enum um_irq_type { IRQ_READ, IRQ_WRITE, NUM_IRQ_TYPES };
struct siginfo;
struct uml_pt_regs;
void sigio_handler(int sig, struct siginfo *si, struct uml_pt_regs *regs, void *mc);
E
cat > "$OUT/inc/os.h" <<'E'
#pragma once
#include <stdio.h>
#define UM_KERN_ERR ""
#define printk printf
void *os_epoll_get_data_pointer(int index);
int os_epoll_triggered(int index, int events);
int os_event_mask(enum um_irq_type irq_type);
int os_setup_epoll(void);
int os_waiting_for_events_epoll(void);
int os_add_epoll_fd(int events, int fd, void *data);
int os_mod_epoll_fd(int events, int fd, void *data);
int os_del_epoll_fd(int fd);
void os_set_ioignore(void);
void os_close_epoll_fd(void);
void os_close_file(int fd);
E
: > "$OUT/inc/um_malloc.h"
echo 'void os_close_file(int fd); int close(int); void os_close_file(int fd) { close(fd); }' > "$OUT/inc/close.c"

# 2) build and run
build() { # build <suffix> <options...>
	local x=$1; shift
	gcc -std=gnu11 -g -Wall -Wextra -Werror -Wno-unused-parameter -Wno-sign-compare "$@" -I"$OUT/inc" \
		-o "$OUT/sigio_test$x" "$HERE/sigio_test.c" "$S/arch/um/os-Linux/irq.c" "$OUT/inc/close.c"
}
build -san -O1 -fsanitize=address,undefined -fno-sanitize-recover=all
build -o2 -O2
export UBSAN_OPTIONS=print_stacktrace=1
for x in -san -o2; do "$OUT/sigio_test$x" | sed "s/^/[$x] /"; done
echo "all sigio checks passed"
