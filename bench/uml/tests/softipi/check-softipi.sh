#!/bin/bash
# check-softipi.sh - host unit test of um_soft_ipi (patch 0130) and of why an idle CPU woke up (0131), cloud only:
# arch/um/os-Linux's own code for turning interrupts off and on, IPIs, the idle sleep and all of a borrower's entries and
# ways out, cut out as it is, runs in host threads with the machine's real signals and timers (softipi_test.c says around
# what). Then ways to break it, each of which must be noticed. Never boots anything.
#
# Not covered: the assembly of cohost_svc= (a C function stands for it, the C code it calls is here), how a new borrower or
# host thread starts, the shootdown and watchdog signals, arm64's own memory order, a real guest. For those there is
# um_soft_ipi=2 on the phone. How an idle CPU sleeps (um_idle_sig, 0203) is tried both ways here; more of that in tests/idlewake. Nor what the compiler makes of TPIDR_EL0: read_tp() and write_tp() stand for it here, and v146
# did not boot for that very reason (patch 0138). android/tools/check-entry-tls.sh looks at the compiled code.
#
# usage: bash bench/uml/tests/softipi/check-softipi.sh [outdir]     (default: a mktemp -d); a minute and a half
# env:   KSRC=<kernel tree>, default: bench/uml/.work/src, where build.sh puts the patches on
#        RUN_MS=<how long each run takes>, default 1500; ROUNDS=<of all runs>, default 1
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../../../.." && pwd)"
S="${KSRC:-$REPO/bench/uml/.work/src}/arch/um/os-Linux"
OUT="${1:-$(mktemp -d)}"
mkdir -p "$OUT"
[ "$(uname -m)" = x86_64 ] || { echo "FAIL: written for an x86-64 machine" >&2; exit 1; }
for f in signal.c smp.c time.c cohost.c; do [ -s "$S/$f" ] || { echo "FAIL: no $S/$f (KSRC= names a kernel tree)" >&2; exit 1; }; done
fn() { # fn <file> <first line's pattern>...   the functions, each up to its closing brace
	local f=$1 p; shift
	for p in "$@"; do
		sed -n "/^$p/,/^}/p" "$S/$f" > "$OUT/one"
		[ -s "$OUT/one" ] || { echo "FAIL: $f has no '$p' where it was" >&2; exit 1; }
		cat "$OUT/one"
	done
}
{
	sed -n '/^enum os_idle_why/p' "$S/../include/shared/os.h"
	sed -n '/^#define IRQ_WAITS_/p' "$S/internal.h"
	sed -n '/^#define SIGIO_BIT/,/^#define SIGCHLD_MASK/p' "$S/signal.c"
	echo '__thread int signals_enabled; static __thread unsigned int signals_pending, signals_active;'
	echo 'static __thread unsigned long long defer_since; static __thread int defer_lent; long um_idle_poll_us;'
	sed -n '/^int um_soft_ipi;/,/^__thread int ipi_noted;/p' "$S/signal.c"
	fn signal.c 'static inline void __block_signals' 'static inline void __unblock_signals' 'static inline void note_irqoff' \
		'void block_signals(void)' 'void unblock_signals(void)' 'int um_get_signals' 'void os_signals_thread_reset' \
		'int um_set_signals(int' 'int um_set_signals_trace' 'static void timer_real_alarm_handler' \
		'static void timer_alarm_handler' 'int irq_signals_pending' 'int irq_signals_which' 'static void hard_handler'
	echo 'static int cpu_tids[NCPU]; static unsigned int ipi_pending[NCPU]; static int ipi_polling[NCPU];'
	fn smp.c 'static int ipi_signal' 'int os_send_ipi' 'void os_ipi_recheck' 'void os_ipi_self' 'void os_ipi_poll_start' 'int os_ipi_waiting' \
		'int os_ipi_poll_end' 'static void __local_ipi_set' 'void os_local_ipi_enable' 'void os_local_ipi_disable' \
		'static void ipi_drain'
	sed -n '/^static unsigned long soft_noted/p' "$S/smp.c"
	fn smp.c 'static void ipi_sig_handler' 'void os_ipi_run_noted' 'void os_ipi_check_open' 'void os_soft_ipi_stats'
	echo 'static __thread int wake_signals; static __thread struct os_spin_hist idle_hist;'
	grep '^#define IDLE_WAKE_US' "$S/time.c"
	sed -n '/^int um_idle_sig/p; /^static struct {/,/^} __attribute__((aligned(64))) idle_sleeps/p' "$S/time.c"
	fn time.c 'void os_idle_stats' 'void os_idle_prepare' 'static int idle_wait_signal' 'static int idle_block' 'static int idle_poll_sleep' 'int os_idle_sleep'
	echo 'static struct sigaction cohost_chain[_NSIG];'
	fn cohost.c '.*inline void async_mask' '.*void entry_ipi(' 'static noinline void cohost_async(' \
		'static noinline void cohost_async_after_irq' 'static unsigned long cohost_svc_finish(' \
		'unsigned long __attribute__((used)) cohost_svc_enter(' 'cohost_kernel_fault(' 'cohost_entry_handler(' \
		'static noinline void cohost_async_kernel(' 'cohost_async_handler(' 'static int cohost_bus_is_guests(' 'cohost_fault_entry(' 'cohost_relay_entry(' \
		'cohost_enter_handler(' 'long os_cohost_run_guest(' 'long os_cohost_guard(' 'void os_cohost_leave('
} > "$OUT/raw.inc"
# the return types stand on a line of their own in cohost.c; TPIDR_EL0 and the pc are the test's
sed -e 's/^cohost_kernel_fault(/static int &/' -e 's/^cohost_\(\(entry\|async\|enter\)_handler\|\(fault\|relay\)_entry\)(/static void &/' \
	-e 's/uc->uc_mcontext\.pc >= pp->guest_top/!in_guest(uc->uc_mcontext.pc)/' \
	-e 's/asm volatile("mrs %0, tpidr_el0" : "=r" (\([a-z_]*\)));/\1 = read_tp();/' \
	-e 's/asm volatile("msr tpidr_el0, %0" : : "r" (\(.*\)) : "memory");/write_tp(\1);/' \
	-e 's/struct siginfo \*/siginfo_t */g' -e 's/uc_mcontext\.pc/uc_mcontext.gregs[REG_RIP]/g' -e 's/mc->pc/mc->gregs[REG_RIP]/g' \
	-e 's/^void os_\(ipi_run_noted\|ipi_check_open\|local_ipi_enable\|local_ipi_disable\)/static &/' "$OUT/raw.inc" > "$OUT/cut.inc"
if grep -n 'asm volatile("m[rs][rs]\|guest_top)' "$OUT/cut.inc" | grep -v cohost_bad_sigsys; then echo "FAIL: an access to TPIDR_EL0 or a look at the pc the test does not know" >&2; exit 1; fi
build() { # build <name> <dir with cut.inc> <options...>
	local o=$1 d=$2; shift 2
	gcc -std=gnu11 -g -U_FORTIFY_SOURCE -Wall -Wextra -Werror -Wno-unused -Wno-unused-parameter -Wno-sign-compare "$@" -I"$d" -I"$HERE" \
		-pthread -o "$OUT/$o" "$HERE/softipi_test.c"
}
build softipi "$OUT" -O2
for i in $(seq "${ROUNDS:-1}"); do timeout 300 "$OUT/softipi" "${RUN_MS:-1500}"; done

# broken on purpose: <name>, a sed script on cut.inc
broken() {
	mkdir -p "$OUT/$1"
	sed "$2" "$OUT/cut.inc" > "$OUT/$1/cut.inc"
	cmp -s "$OUT/cut.inc" "$OUT/$1/cut.inc" && { echo "FAIL: '$1' changes nothing" >&2; exit 1; }
	build "bad-$1" "$OUT/$1" -O2
	if timeout 120 "$OUT/bad-$1" "${RUN_MS:-1500}" > "$OUT/$1/log" 2>&1; then
		echo "FAIL: '$1' is not noticed" >&2; exit 1
	fi
	echo "ok: noticed, $1: $(grep -m1 FAIL "$OUT/$1/log" || echo "stuck")"
}
broken handler-says-open '/^static void ipi_sig_handler/,/^}/s/^\tipi_open = 0;.*//'
broken handler-forgets-note '/^static void ipi_sig_handler/,/^}/s/while (__atomic_load_n(&ipi_noted.*/while (0);/'
broken unblock-forgets-note '/^void unblock_signals/,/^}/s/if (__atomic_load_n(&ipi_noted, __ATOMIC_RELAXED))/if (0)/'
broken idle-lets-it-in '/^static int idle_block/,/^}/s/int soft = ipi_open, /int soft = 0, /'
broken borrower-irq-says-open '/^static noinline void cohost_async_kernel(/,/^}/s/^\tipi_open = 0;//'
broken take-without-look '/^void os_ipi_recheck/,/^}/s/^\tif (!__atomic.*/\tif (1)/'
broken self-does-not-look '/^void os_ipi_self/,/^}/s/^\tos_ipi_recheck.*//'
broken both-out-at-once '/^static void ipi_drain/,/^}/s/ipi_noted, 1,/ipi_noted, 0,/'
broken block-says-so-late '/^static inline void __block_signals/,/^}/{s/^\t\tipi_open = 0;.*//;s/^\t\tos_local_ipi_disable();/&ipi_open = 0;/}'
# all the places where a borrower comes in or goes out say what is so, one by one
for f in entry_handler async_handler fault_entry relay_entry; do
	broken "$f-says-open" "/cohost_$f(/,/^}/s/^\tentry_ipi(pp, 0);//"
done
for f in entry_handler async_handler fault_entry relay_entry; do		# enter_handler's says what is so already
	broken "$f-forgets-open" "/cohost_$f(/,/^}/s/^\tentry_ipi(pp, 1);//"
done
broken kernel-fault-says-open '/cohost_kernel_fault(/,/^}/s/^\t\tipi_open = 0;.*//'
broken kernel-fault-forgets-open '/cohost_kernel_fault(/,/^}/s/^\t\tipi_open = open;.*//'
broken run-guest-says-open '/^long os_cohost_run_guest/,/^}/s/^\t\tipi_open = 0;.*//'
broken guard-says-open '/^long os_cohost_guard/,/^}/s/^\t\tipi_open = 0;.*//'
broken tick-leaves-its-own '/^static void hard_handler/,/^}/s/^\tipi_open = open;.*//'
echo "all soft_ipi checks passed"
