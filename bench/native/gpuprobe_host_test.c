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

int main(int argc, char **argv)
{
	struct JNINativeInterface ni;
	JNIEnv env = &ni; /* C 语言里 JNIEnv 本身就是 const struct JNINativeInterface* */
	int rounds = argc > 2 ? atoi(argv[2]) : 1, i;
	memset(&ni, 0, sizeof(ni));
	ni.NewStringUTF = fake_NewStringUTF;
	ni.GetStringUTFChars = fake_GetStringUTFChars;
	ni.ReleaseStringUTFChars = fake_ReleaseStringUTFChars;
	for (i = 0; i < rounds; i++)
		Java_com_xycs_vmbench_GpuProbeNative_run(&env, NULL, (jstring)(void *)(argc > 1 ? argv[1] : "."), 1264, 2780, 8000);
	return Java_com_xycs_vmbench_GpuProbeNative_abi(&env, NULL) == 1 ? 0 : 1;
}
