// The host's system calls that ubd makes, as host.c lets them happen (the linker's --wrap puts it in between)
#pragma once
#include <stddef.h>
#include <stdio.h>
#include <sys/types.h>
extern FILE *host_log;		// every call, one line each, if set
struct host_plan {
	int err;		// this errno instead of the call
	int skip;		// ... after this many calls
	long cut;		// > 0: transfer at most this much (each call, or once)
	int once;
	int eintr;		// this many EINTR first
	int zero;		// a write that writes nothing and says 0
};
extern struct host_plan plan_rw, plan_falloc;
extern int host_calls;		// reads and writes and fallocate() so far
extern long host_bytes;		// asked for with them
extern void (*host_seen)(int write, const char *p, size_t n);	// what goes over the border
int host_opened(const char *path);	// how often was it
