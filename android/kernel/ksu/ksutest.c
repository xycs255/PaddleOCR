// KSU 自检（云端测试用）：走 KernelSU 管理器的同一条路——reboot(0xDEADBEEF, 0xCAFEBABE, 0, &fd)
// 拿到 KSU 的驱动句柄，再 ioctl(KSU_IOCTL_GET_INFO) 读版本号。能读到说明 reboot 钩子、
// task_work 回填句柄、supercall 分发都通了。
//   ksutest        读版本号（默认）：打印 ksutest: version=…，能读到退出码 0
//   ksutest su     变成 shell（uid/gid 2000）再 ioctl(KSU_IOCTL_GRANT_ROOT)：模块参数 allow_shell=1 时 shell 可以 su，
//                  打印提权前后的 uid、/proc/self/attr/current、能不能打开 /data/adb（root 700）；变成 uid 0 退出码 0，
//                  被拒绝（没开 allow_shell，ioctl 返回 -EPERM 或拿不到句柄）退出码 2，其他异常退出码 1。
//                  走的是 su 的内核一侧：reboot 钩子的 task_work、escape_with_root_profile（凭证、seccomp、SELinux 域），
//                  不需要 ksud 和管理器。
// 不依赖 libc（直接发系统调用），编出来几 KB，方便经控制台 base64 传进虚拟机。
//   clang --target=aarch64-linux-gnu -nostdlib -static -Os -fno-stack-protector -fuse-ld=lld -o ksutest ksutest.c
//   （kernel/ksu/build-guest-tools.sh 一起编 ksutest 和 kpmtest）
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

static long rd(const char *path, char *buf, long n)
{
	long fd = sc(56 /* openat */, -100, (long)path, 0 /* O_RDONLY */, 0), r;

	if (fd < 0)
		return fd;
	r = sc(63 /* read */, fd, (long)buf, n - 1, 0);
	sc(57 /* close */, fd, 0, 0, 0);
	if (r < 0)
		return r;
	buf[r] = 0;
	while (r > 0 && (buf[r - 1] == '\n' || buf[r - 1] == 0))
		buf[--r] = 0;
	return r;
}

/* 接着 out 打一行字符串（带换行） */
static void line(const char *k, const char *v)
{
	out(k);
	out(v);
	out("\n");
}

static long open_adb(void)
{
	/* /data/adb 在安卓里是 root:root 0700：能打开说明真的有 root 的 DAC 权限（SELinux 在云端是 permissive，不起作用） */
	long fd = sc(56, -100, (long)"/data/adb", 0x4000 /* O_RDONLY|O_DIRECTORY（arm64 是 040000） */, 0);

	if (fd >= 0)
		sc(57, fd, 0, 0, 0);
	return fd;
}

static int get_fd(void)
{
	int fd = -1;
	long r = sc(142 /* reboot */, 0xDEADBEEF, 0xCAFEBABE, 0, (long)&fd);

	num("ksutest: reboot ret=", r);
	num("ksutest: fd=", fd);
	return fd;
}

static int do_su(void)
{
	char b[160];
	long r;
	int fd;

	/* 控制台上的 shell 是 root（vinit 的 console 服务），先降成 shell 用户：gid 再 uid（顺序反了 setresgid 就没权限了） */
	r = sc(149 /* setresgid */, 2000, 2000, 2000, 0);
	num("ksutest: su setresgid ret=", r);
	r = sc(147 /* setresuid */, 2000, 2000, 2000, 0);
	num("ksutest: su setresuid ret=", r);
	num("ksutest: su before uid=", sc(174 /* getuid */, 0, 0, 0, 0));
	num("ksutest: su before euid=", sc(175 /* geteuid */, 0, 0, 0, 0));
	num("ksutest: su before open /data/adb=", open_adb());
	if (rd("/proc/self/attr/current", b, sizeof(b)) >= 0)
		line("ksutest: su before attr=", b);
	fd = get_fd();
	if (fd < 0) {
		out("ksutest: su refused: no driver fd\n");
		return 2;
	}
	r = sc(29 /* ioctl */, fd, 0x4b01 /* KSU_IOCTL_GRANT_ROOT = _IO('K', 1) */, 0, 0);
	num("ksutest: su grant_root ret=", r);
	num("ksutest: su uid=", sc(174, 0, 0, 0, 0));
	num("ksutest: su euid=", sc(175, 0, 0, 0, 0));
	num("ksutest: su gid=", sc(176 /* getgid */, 0, 0, 0, 0));
	num("ksutest: su open /data/adb=", open_adb());
	if (rd("/proc/self/attr/current", b, sizeof(b)) >= 0)
		line("ksutest: su attr=", b);
	if (r == 0 && sc(174, 0, 0, 0, 0) == 0 && sc(175, 0, 0, 0, 0) == 0) {
		out("ksutest: su granted\n");
		return 0;
	}
	out(r == -1 ? "ksutest: su refused (EPERM)\n" : "ksutest: su failed\n");
	return r == -1 ? 2 : 1;
}

static int do_info(void)
{
	struct ksu_get_info_cmd info = { 0 };
	long r;
	int fd = get_fd();

	if (fd >= 0) {
		r = sc(29 /* ioctl */, fd, IOR('K', 2, sizeof(info)), (long)&info, 0);
		num("ksutest: get_info ret=", r);
		num("ksutest: version=", info.version);
		num("ksutest: flags=", info.flags);
		num("ksutest: features=", info.features);
		num("ksutest: uapi=", info.uapi_version);
	}
	num("ksutest: uid=", sc(174 /* getuid */, 0, 0, 0, 0));
	return fd >= 0 && info.version ? 0 : 1;
}

/* argc/argv 在进入时的栈上（没有 libc 的 crt1）。_start 只把 sp 交给 C 函数 */
static void start_c(long *sp)
{
	long argc = sp[0];
	const char *a1 = argc > 1 ? (const char *)sp[2] : "";

	sc(93 /* exit */, a1[0] == 's' && a1[1] == 'u' && !a1[2] ? do_su() : do_info(), 0, 0, 0);
}

__attribute__((naked)) void _start(void)
{
	__asm__ volatile("mov x0, sp\n\tbl %0" ::"S"(start_c));
}
