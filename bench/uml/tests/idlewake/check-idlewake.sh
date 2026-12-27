#!/bin/bash
# check-idlewake.sh - host unit test of um_idle_sig (patch 0203): how an idle CPU sleeps in the host, and who else a signal to it wakes.
# Cloud only, never boots anything. The code of arch/um/os-Linux for interrupts off and on, the handlers, IPIs and the idle sleep is
# cut out as it is and runs in 8 host threads with the machine's real signals and timers; idlewake_test.c says what is checked.
# Then ways to break it, each of which must be noticed.
#
# Not covered: borrowers and CPUs that change hands (tests/softipi, which sleeps this way too), arm64's memory order, a phone's
# scheduler and power management.
#
# usage: bash bench/uml/tests/idlewake/check-idlewake.sh [outdir]     (default: a mktemp -d); about two minutes
# env:   KSRC=<kernel tree>, default: bench/uml/.work/src, where build.sh puts the patches on
#        N=<signals in each of the race tests>, default 200000
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
S="${KSRC:-$HERE/../../.work/src}/arch/um"
OUT="${1:-$(mktemp -d)}"
N="${N:-200000}"
mkdir -p "$OUT"
[ "$(uname -m)" = x86_64 ] || { echo "FAIL: written for an x86-64 machine" >&2; exit 1; }
grep -q '^int um_idle_sig' "$S/os-Linux/time.c" || { echo "FAIL: $S has no um_idle_sig (KSRC= names a kernel tree)" >&2; exit 1; }
fn() { # fn <file> <first line's pattern>...   the functions, each up to its closing brace
	local f=$1 p; shift
	for p in "$@"; do
		sed -n "/^$p/,/^}/p" "$S/$f" > "$OUT/one"
		[ -s "$OUT/one" ] || { echo "FAIL: $f has no '$p' where it was" >&2; exit 1; }
		cat "$OUT/one"
	done
}
{
	sed -n '/^enum os_idle_why/p' "$S/include/shared/os.h"
	sed -n '/^#define IRQ_WAITS_/p' "$S/os-Linux/internal.h"
	sed -n '/^struct os_cpu_thread {/,/^}/p' "$S/include/shared/cohost_prof.h"
	sed -n '/^#define SIGIO_BIT/,/^#define SIGCHLD_MASK/p' "$S/os-Linux/signal.c"
	echo '__thread int signals_enabled; static __thread unsigned int signals_pending, signals_active;'
	echo 'static __thread unsigned long long defer_since; static __thread int defer_lent; long um_idle_poll_us;'
	sed -n '/^int um_soft_ipi;/,/^__thread int ipi_noted;/p' "$S/os-Linux/signal.c"
	fn os-Linux/signal.c 'static inline void __block_signals' 'static inline void __unblock_signals' 'static inline void note_irqoff' \
		'void block_signals(void)' 'void unblock_signals(void)' 'void os_signals_thread_reset' 'int um_set_signals_trace' \
		'static void irq_defer(' 'static void sig_handler(' 'static void timer_real_alarm_handler' 'static void timer_alarm_handler' \
		'int irq_signals_pending' 'int irq_signals_which' 'static void hard_handler'
	echo 'static int cpu_tids[NCPU]; static unsigned int ipi_pending[NCPU]; static int ipi_polling[NCPU];'
	fn os-Linux/smp.c 'static int ipi_signal' 'int os_send_ipi' 'void os_ipi_recheck' 'void os_ipi_poll_start' 'int os_ipi_waiting' \
		'int os_ipi_poll_end' 'static void __local_ipi_set' 'void os_local_ipi_enable' 'void os_local_ipi_disable' 'static void ipi_drain'
	sed -n '/^static unsigned long soft_noted/p' "$S/os-Linux/smp.c"
	fn os-Linux/smp.c 'static void ipi_sig_handler' 'void os_ipi_run_noted' 'void os_ipi_check_open' 'void os_soft_ipi_stats'
	echo 'static __thread int wake_signals; static __thread struct os_spin_hist idle_hist;'
	grep '^#define IDLE_WAKE_US' "$S/os-Linux/time.c"
	sed -n '/^int um_idle_sig/p; /^static struct {/,/^} __attribute__((aligned(64))) idle_sleeps/p' "$S/os-Linux/time.c"
	fn os-Linux/time.c 'void os_idle_stats' 'void os_idle_prepare' 'static int idle_wait_signal' 'static int idle_block' \
		'static int idle_poll_sleep' 'int os_idle_sleep'
	fn os-Linux/smp.c 'int os_cpu_tid'
	fn os-Linux/cohost.c 'static int prof_thread_read' 'int os_prof_cpu_thread'
	fn kernel/cohost_prof.c 'static void prof_put_idle'
} > "$OUT/raw.inc"
sed -e 's/struct siginfo \*/siginfo_t */g' \
	-e 's/^void os_\(ipi_run_noted\|ipi_check_open\|local_ipi_enable\|local_ipi_disable\)/static &/' "$OUT/raw.inc" > "$OUT/cut.inc"
build() { # build <name> <dir with cut.inc>
	gcc -std=gnu11 -O2 -g -U_FORTIFY_SOURCE -Wall -Wextra -Werror -Wno-unused -Wno-unused-parameter -Wno-sign-compare -I"$2" -I"$HERE" \
		-pthread -o "$OUT/$1" "$HERE/idlewake_test.c"
}
build idlewake "$OUT"
timeout 600 "$OUT/idlewake" "$N"

# broken on purpose: <name>, a sed script on cut.inc
broken() { # broken <name> <sed script> [race: only the signals at any time, whether they alone see it]
	mkdir -p "$OUT/$1"
	sed "$2" "$OUT/cut.inc" > "$OUT/$1/cut.inc"
	cmp -s "$OUT/cut.inc" "$OUT/$1/cut.inc" && { echo "FAIL: '$1' changes nothing" >&2; exit 1; }
	build "bad-$1" "$OUT/$1"
	if timeout 120 "$OUT/bad-$1" 20000 ${3:-} > "$OUT/$1/log" 2>&1; then
		echo "FAIL: '$1' is not noticed" >&2; exit 1
	fi
	grep -q FAIL "$OUT/$1/log" || { echo "FAIL: '$1' ends without a word" >&2; exit 1; }
	echo "ok: noticed, $1: $(grep -m1 FAIL "$OUT/$1/log")"
}
B='/^static int idle_block/,/^}/' W='/^static int idle_wait_signal/,/^}/'
broken signals-not-blocked "${B}s/sigprocmask(SIG_BLOCK, &set, &old);/sigprocmask(SIG_BLOCK, by_sig ? NULL : \&set, \&old);/"
broken signals-not-blocked-any-time "${B}s/sigprocmask(SIG_BLOCK, &set, &old);/sigprocmask(SIG_BLOCK, by_sig ? NULL : \&set, \&old);/" race
broken ipi-not-blocked "${B}s/^\tif (soft)\$/\tif (soft \&\& !by_sig)/"
broken no-look-at-the-word "${B}s/by_sig && os_ipi_waiting(cpu)/0/"
broken no-note "${B}s/^\t\tos_ipi_recheck(cpu);//"
broken no-look-at-the-notes "${B}s/ || irq_signals_pending()/ || (!by_sig \&\& irq_signals_pending())/"
broken two-steps "${W}s/ppoll(NULL, 0, NULL, asleep);/sigprocmask(SIG_SETMASK, asleep, NULL); poll(NULL, 0, -1);/"
broken still-blocked "${W}s/ppoll(NULL, 0, NULL, asleep);/ppoll(NULL, 0, NULL, NULL);/"
broken io-shut-out "${W}s/ppoll(NULL, 0, NULL, asleep);/{ sigset_t s = *asleep; sigaddset(\&s, SIGIO); ppoll(NULL, 0, NULL, \&s); }/"
broken ipi-stays-blocked "${B}s/^\tsigprocmask(SIG_UNBLOCK, &set, NULL);/\tsigdelset(\&set, IPI_SIGNAL);&/"
broken timer-before-ipi "${W}s/if (os_ipi_waiting(cpu))/if (os_ipi_waiting(cpu) \&\& !irq_signals_which())/"
broken empty-not-counted "${W}s/if (!which && /if (0 \&\& /"
broken which-takes-it '/^int irq_signals_which/,/^}/s/^\treturn /\tsignals_pending = 0; return /'
broken off-does-not-switch "${B}s/int by_sig = soft && .*/int by_sig = soft;/"
broken always-the-signalfd "${B}s/int by_sig = soft && .*/int by_sig = 0;/"
broken handler-does-the-work '/^static void ipi_sig_handler/,/^}/s/^\tif (!signals_enabled) {/\tif (0) {/'
broken voluntary-is-the-other '/^int os_prof_cpu_thread/,/^}/s/\\nvoluntary/\\nnonvoluntary/'
broken window-is-all '/^static void prof_put_idle/,/^}/s/^\tmemcpy(was, s, sizeof(was));//'
echo "all idlewake checks passed"
