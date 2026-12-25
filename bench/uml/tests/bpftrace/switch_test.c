/* um_bpf_trace: which program types are there, and whether perf_event_open() is */
#include <stdbool.h>
#include <stdio.h>
#include <string.h>
#include <linux/bpf.h>

#define READ_ONCE(x) (*(volatile __typeof__(x) *)&(x))
static const char *param;
static unsigned int perm;
static bool *var;
#define core_param(name, v, type, p) \
	static __attribute__((constructor)) void reg_##name(void) { param = #name; var = &v; perm = p; }
#include "switch.inc"

int main(void)
{
	int bad = 0, on, t;

	bad += strcmp(param, "um_bpf_trace") || perm != 0644;	/* the App and vinit know it by that name */
	bad += *var;						/* off by default */
	for (on = 0; on < 2; on++) {
		*var = on;
		for (t = 0; t < __MAX_BPF_PROG_TYPE; t++) {
			bool tracing = t == BPF_PROG_TYPE_TRACEPOINT || t == BPF_PROG_TYPE_RAW_TRACEPOINT ||
				       t == BPF_PROG_TYPE_RAW_TRACEPOINT_WRITABLE ||
				       t == BPF_PROG_TYPE_PERF_EVENT || t == BPF_PROG_TYPE_TRACING;

			bad += bpf_arch_prog_type_hidden(t) != (tracing && !on);
		}
		bad += arch_perf_event_open_hidden() != !on;
	}
	printf(bad ? "FAIL: switch\n" : "switch: ok\n");
	return bad != 0;
}
