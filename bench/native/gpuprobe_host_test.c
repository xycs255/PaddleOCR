/*
 * gpuprobe_host_test.c - 云端自检：在 x86 host 上把 gpuprobe_jni.c 当普通 C 文件编进来，
 * 用假的 JNIEnv 调 run()，配合 -DGP_SELFTEST 和环境变量 GP_FAULT 证明守卫能拦下 SIGSEGV / SIGABRT / SIGSYS
 * 并让后面的步骤照常（SKIP guard_tripped）、输出格式 / 上限正确。host 上没有 EGL / Vulkan / AHB，
 * 所以那些步骤只会报 FAIL/SKIP，这正是要测的「失败路径不崩」。只由 check-gpuprobe.sh 使用，不进 APK。
 */
#include "gpuprobe_jni.c"

static jstring JNICALL fake_NewStringUTF(JNIEnv *e, const char *s)
{
	(void)e;
	fputs(s, stdout);
	return (jstring)(void *)1;
}
static const char *JNICALL fake_GetStringUTFChars(JNIEnv *e, jstring s, jboolean *c)
{
	(void)e;
	(void)c;
	return (const char *)(void *)s;
}
static void JNICALL fake_ReleaseStringUTFChars(JNIEnv *e, jstring s, const char *c)
{
	(void)e;
	(void)s;
	(void)c;
}

int __system_property_get(const char *k, char *v)
{
	(void)k;
	strcpy(v, "34");
	return 2;
}
int __android_log_print(int prio, const char *tag, const char *fmt, ...)
{
	(void)prio;
	(void)tag;
	(void)fmt;
	return 0;
}

/* surf.loop 统计的合成数据：120 Hz、300 帧，第 100 帧起有一次 25 ms 的卡顿；release 比提交晚 24 ms */
static int surf_stats_test(void)
{
	struct sl_out o;
	int i;
	long long t = 1000000000LL;
	memset(&g_sl, 0, sizeof(g_sl));
	g_sl.frames = 300;
	g_sl.use_rel = 1;
	for (i = 0; i < 300; i++) {
		g_sl.sub_ns[i] = t;
		g_sl.vs_ns[g_sl.nvs++] = t;
		t += i == 100 ? 25000000LL : 8333333LL;
		g_sl.lat_ns[g_sl.nlat++] = t + 4000000LL;
		g_sl.p2r_ns[g_sl.np2r++] = 24000000LL;
	}
	g_sl.submitted = g_sl.completes = 300;
	g_sl.releases = 298;
	sl_summarize(&g_sl, &o);
	P("PASS", "surf.loop", "default=ok");
	sl_report("default", &g_sl, &o, "na", 0, 2600);
	/* 空数据：不除零、不崩 */
	memset(&g_sl, 0, sizeof(g_sl));
	sl_summarize(&g_sl, &o);
	sl_report("fps60", &g_sl, &o, "0", 1, 0);
	fputs(g_buf, stdout);
	return 0;
}

/* sl_fill 的 fence 所有权：假 a_lock 像 AOSP 那样「消费」fence（若收到 >=0 的 fd 就 close 它）。
 * 断言：lock 收到的永远是 -1（sl_fill 自己先等并关掉了 fence），且每个 fence 只被关一次（再 close 必须 EBADF）。 */
static int ft_lock_calls, ft_lock_fence_seen = -2, ft_lock_double;
static char ft_pix[64 * 4 * 4];
static int ft_a_lock(AHardwareBuffer *b, uint64_t u, int32_t fence, const ARect *r, void **out)
{
	(void)b;
	(void)u;
	(void)r;
	ft_lock_calls++;
	ft_lock_fence_seen = fence;
	if (fence >= 0 && close(fence) != 0)
		ft_lock_double++;
	*out = ft_pix;
	return 0;
}
static int ft_a_unlock(AHardwareBuffer *b, int32_t *f)
{
	(void)b;
	if (f)
		*f = -1;
	return 0;
}
static int fence_own_test(void)
{
	int p[2], bad = 0, i, fd2;
	memset(&g_sl, 0, sizeof(g_sl));
	g_sl.w = 16;
	g_sl.h = 4;
	g_sl.stride = 16;
	a_lock = ft_a_lock;
	a_unlock = ft_a_unlock;
	for (i = 0; i < 3; i++) { /* 0：无 fence；1：已 signal 的 fence；2：没 signal（等 500 ms 超时后仍要关） */
		int fence = -1;
		ft_lock_fence_seen = -2;
		if (i > 0) {
			if (pipe(p) != 0)
				return 2;
			fence = p[0];
			if (i == 1 && write(p[1], "x", 1) != 1)
				return 2;
		}
		if (sl_fill((AHardwareBuffer *)(void *)ft_pix, fence, i) != 0)
			bad++;
		if (ft_lock_fence_seen != -1)
			bad++;
		if (i > 0) {
			errno = 0;
			if (close(fence) == 0 || errno != EBADF) /* 若 sl_fill 没关就会成功 close -> 泄漏 */
				bad++;
			close(p[1]);
		}
	}
	/* 关掉之后 fd 号被新 fd 复用，sl_fill 不能再碰它 */
	if (pipe(p) != 0)
		return 2;
	fd2 = p[0];
	if (write(p[1], "x", 1) != 1)
		return 2;
	sl_fill((AHardwareBuffer *)(void *)ft_pix, fd2, 5);
	{
		int q[2];
		if (pipe(q) != 0)
			return 2;
		if (q[0] != fd2 && q[1] != fd2)
			bad++; /* 号应已被释放并复用 */
		if (ft_lock_double || fcntl(q[0], F_GETFD) < 0 || fcntl(q[1], F_GETFD) < 0)
			bad++;
		close(q[0]);
		close(q[1]);
	}
	close(p[1]);
	if (ft_lock_double || ft_lock_calls != 4)
		bad++;
	if (bad) {
		printf("fence_own FAIL bad=%d\n", bad);
		return 1;
	}
	puts("fence_own ok");
	return 0;
}

int main(int argc, char **argv)
{
	struct JNINativeInterface ni;
	JNIEnv env = &ni; /* C 语言里 JNIEnv 本身就是 const struct JNINativeInterface* */
	int rounds = argc > 2 ? atoi(argv[2]) : 1, i;
	memset(&ni, 0, sizeof(ni));
	ni.NewStringUTF = fake_NewStringUTF;
	ni.GetStringUTFChars = fake_GetStringUTFChars;
	ni.ReleaseStringUTFChars = fake_ReleaseStringUTFChars;
	if (argc > 1 && strcmp(argv[1], "--surf-stats") == 0)
		return surf_stats_test();
	if (argc > 1 && strcmp(argv[1], "--fence-own") == 0)
		return fence_own_test();
	if (argc > 1 && strcmp(argv[1], "--surf-loop") == 0) { /* host 没有 libandroid.so：mode 0 SKIP、mode 1 fps60=na，都不崩 */
		for (i = 0; i < 2; i++)
			Java_com_xycs_vmbench_GpuProbeNative_surfLoop(&env, NULL, NULL, 1080, 2400, i, 300, 12000, (jstring)(void *)".");
		return 0;
	}
	for (i = 0; i < rounds; i++)
		Java_com_xycs_vmbench_GpuProbeNative_run(&env, NULL, (jstring)(void *)(argc > 1 ? argv[1] : "."), 1264, 2780, 8000);
	return Java_com_xycs_vmbench_GpuProbeNative_abi(&env, NULL) == 1 ? 0 : 1;
}
