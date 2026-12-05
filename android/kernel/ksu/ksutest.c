// KSU 自检（云端测试用）：走 KernelSU 管理器的同一条路——reboot(0xDEADBEEF, 0xCAFEBABE, 0, &fd)
// 拿到 KSU 的驱动句柄，再 ioctl(KSU_IOCTL_GET_INFO) 读版本号。能读到说明 reboot 钩子、
// task_work 回填句柄、supercall 分发都通了。
// 不依赖 libc（直接发系统调用），编出来几 KB，方便经控制台 base64 传进虚拟机。
//   clang --target=aarch64-linux-gnu -nostdlib -static -Os -fno-stack-protector -o ksutest ksutest.c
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

static void out(const char *s)
{
	long n = 0;
	while (s[n])
		n++;
	sc(64, 1, (long)s, n, 0);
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

struct ksu_get_info_cmd {
	u32 version, flags, features, uapi_version;
};

#define IOR(t, nr, sz) ((2u << 30) | ((u32)(sz) << 16) | ((u32)(t) << 8) | (nr))

void _start(void)
{
	int fd = -1;
	struct ksu_get_info_cmd info = { 0 };
	long r;

	r = sc(142 /* reboot */, 0xDEADBEEF, 0xCAFEBABE, 0, (long)&fd);
	num("ksutest: reboot ret=", r);
	num("ksutest: fd=", fd);
	if (fd >= 0) {
		r = sc(29 /* ioctl */, fd, IOR('K', 2, sizeof(info)), (long)&info, 0);
		num("ksutest: get_info ret=", r);
		num("ksutest: version=", info.version);
		num("ksutest: flags=", info.flags);
		num("ksutest: features=", info.features);
	}
	num("ksutest: uid=", sc(174 /* getuid */, 0, 0, 0, 0));
	sc(93 /* exit */, fd >= 0 && info.version ? 0 : 1, 0, 0, 0);
}
