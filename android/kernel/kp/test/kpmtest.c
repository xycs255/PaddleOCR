// KPM 自检（云端测试用）：走 SukiSU 管理器（ksud kpm …）的同一条路——reboot supercall 拿 KSU 驱动句柄，
// 再 ioctl(KSU_IOCTL_EXTENSION, id=KPM, op=IO) 发 ksu_kpm_cmd。用法（要 root）：
//   kpmtest get                 KPM 是否可用（extension GET 的 value）
//   kpmtest ver                 KernelPatch 版本
//   kpmtest load <路径> [参数]   加载 .kpm
//   kpmtest num | list
//   kpmtest info <名字>
//   kpmtest ctl <名字> <参数>
//   kpmtest unload <名字>
//   kpmtest spoof <cpu> <midr>   CPU 伪装（Nova 的 CPU_SPOOF 扩展，bogomips 38.40，hwcap 不变）
// 不依赖 libc，编法同 ksutest.c：
//   clang --target=aarch64-linux-gnu -nostdlib -static -Os -fno-stack-protector -o kpmtest kpmtest.c
typedef unsigned long u64;
typedef unsigned int u32;

static long sc(long n, long a, long b, long c, long d)
{
	register long x8 __asm__("x8") = n;
	register long x0 __asm__("x0") = a;
	register long x1 __asm__("x1") = b;
	register long x2 __asm__("x2") = c;
	register long x3 __asm__("x3") = d;
	__asm__ volatile("svc #0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2), "r"(x3) : "memory");
	return x0;
}

static long slen(const char *s)
{
	long n = 0;
	while (s[n])
		n++;
	return n;
}

static int seq(const char *a, const char *b)
{
	while (*a && *a == *b)
		a++, b++;
	return *a == *b;
}

static void out(const char *s)
{
	sc(64, 1, (long)s, slen(s), 0);
}

static void num(const char *k, long v)
{
	char b[24];
	int i = sizeof(b);
	int neg = v < 0;
	unsigned long u = neg ? -v : v;
	b[--i] = 0;
	b[--i] = '\n';
	do {
		b[--i] = '0' + u % 10;
		u /= 10;
	} while (u);
	if (neg)
		b[--i] = '-';
	out(k);
	out(b + i);
}

struct ksu_extension_cmd {
	u32 id, op, supported, api_version;
	u64 value, user_ptr;
};

struct ksu_kpm_cmd {
	u64 control_code, arg1, arg2, result_code;
};

#define IOC(dir, t, nr, sz) (((u32)(dir) << 30) | ((u32)(sz) << 16) | ((u32)(t) << 8) | (nr))
#define KSU_IOCTL_EXTENSION IOC(3, 'K', 300, sizeof(struct ksu_extension_cmd))
#define EXT_GET 1
#define EXT_IO 3

static int fd = -1;

static u32 ext_id = 0; /* KSU_EXTENSION_KPM */

static long ext(u32 op, u64 *value, void *ptr)
{
	struct ksu_extension_cmd c = { .id = ext_id, .op = op, .api_version = 2, .user_ptr = (u64)ptr };
	long r = sc(29 /* ioctl */, fd, KSU_IOCTL_EXTENSION, (long)&c, 0);
	if (value)
		*value = c.value;
	return r;
}

static long kpm(u64 code, const void *a1, u64 a2, int *result)
{
	struct ksu_kpm_cmd c = { .control_code = code, .arg1 = (u64)a1, .arg2 = a2, .result_code = (u64)result };
	*result = -99999;
	return ext(EXT_IO, 0, &c);
}

static char buf[4096];

static unsigned long parse(const char *s)
{
	unsigned long v = 0, base = 10;
	if (s[0] == '0' && (s[1] == 'x' || s[1] == 'X'))
		base = 16, s += 2;
	for (; *s; s++) {
		int d = *s >= '0' && *s <= '9' ? *s - '0' : (*s | 32) >= 'a' && (*s | 32) <= 'f' ? (*s | 32) - 'a' + 10 : 99;
		if (d >= (int)base)
			break;
		v = v * base + d;
	}
	return v;
}

struct ksu_set_spoof_cpu_cmd {
	u32 cpu_index, midr, bogomips;
	u64 hwcap, hwcap2;
};

static long cmain(long argc, char **argv)
{
	int res;
	long r;
	u64 v = 0;
	const char *cmd = argc > 1 ? argv[1] : "get";
	const char *a = argc > 2 ? argv[2] : 0;
	const char *b = argc > 3 ? argv[3] : "";

	sc(142 /* reboot */, 0xDEADBEEF, 0xCAFEBABE, 0, (long)&fd);
	if (fd < 0) {
		out("kpmtest: 拿不到 KSU 句柄（不是 root 或 KSU 没加载）\n");
		return 2;
	}
	if (seq(cmd, "get")) {
		r = ext(EXT_GET, &v, 0);
		num("kpmtest: get ret=", r);
		num("kpmtest: kpm=", v);
		return r || !v;
	}
	if (seq(cmd, "ver") || seq(cmd, "list")) {
		r = kpm(seq(cmd, "ver") ? 7 : 4, buf, sizeof(buf), &res);
		num("kpmtest: ioctl=", r);
		num("kpmtest: result=", res);
		if (!r && res >= 0) {
			out(buf);
			out("\n");
		}
		return r || res < 0;
	}
	if (seq(cmd, "num")) {
		r = kpm(3, 0, 0, &res);
		num("kpmtest: ioctl=", r);
		num("kpmtest: num=", res);
		return r || res < 0;
	}
	if (!a) {
		out("kpmtest: 缺参数\n");
		return 2;
	}
	if (seq(cmd, "spoof")) {
		/* hwcap 取当前进程的 AT_HWCAP（不改），见 auxv */
		struct ksu_set_spoof_cpu_cmd c = { .cpu_index = parse(a), .midr = parse(b), .bogomips = 3840 };
		long *p = (long *)argv;
		while (*p++) /* argv */
			;
		while (*p++) /* envp */
			;
		for (; p[0]; p += 2) {
			if (p[0] == 16 /* AT_HWCAP */)
				c.hwcap = p[1];
			if (p[0] == 26 /* AT_HWCAP2 */)
				c.hwcap2 = p[1];
		}
		ext_id = 1; /* KSU_EXTENSION_CPU_SPOOF */
		r = ext(EXT_IO, 0, &c);
		num("kpmtest: spoof ret=", r);
		return r != 0;
	}
	if (seq(cmd, "load"))
		r = kpm(1, a, (u64)b, &res);
	else if (seq(cmd, "ctl"))
		r = kpm(6, a, (u64)b, &res);
	else if (seq(cmd, "unload"))
		r = kpm(2, a, 0, &res);
	else if (seq(cmd, "info")) {
		buf[0] = 0;
		r = kpm(5, a, (u64)buf, &res);
		out(buf);
		out("\n");
	} else {
		out("kpmtest: 不认识的命令\n");
		return 2;
	}
	num("kpmtest: ioctl=", r);
	num("kpmtest: result=", res);
	return r || res < 0;
}

void cstart(long *sp)
{
	sc(93 /* exit */, cmain(sp[0], (char **)(sp + 1)), 0, 0, 0);
}

__asm__(".globl _start\n_start:\n\tmov x0, sp\n\tbl cstart\n");
