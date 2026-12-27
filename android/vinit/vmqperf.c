// 厂商系统里高通性能库的替身：没有性能服务时，框架里 com.qualcomm.qti.Performance 的本地函数由它来答。编成 /vmqperf.so，由 rom.h 的
// rom_qperf() 顶在 /system/lib64/libcompiler_rt.so 的位置上（zygote 预加载时一定会载入它，v168 日志里有）；原来的 compiler_rt 挪到
// /system_ext/lib64/libqti_performance.so，它是我们的依赖，里面的函数照样找得到。
//
// 为什么没有实现：框架只在 ro.boot.hardware 以 qcom 开头时才载入 libqti_performance.so（Build.isQcomPlatform），我们是 ranchu，
// 类在、库在、没有人载入。多数调用是反射来的，接得住；com.qualcomm.qti.Performance$SendGameLaunchBroadcast 自己开线程直接调，
// 抛出来没有人接，system_server 就死了（v168 真机日志 18:20:35）。
//
// 老实答：int 都是 -1（失败），取属性给调用者自己的默认值，字串给 null，版本给 Java 那边查不到时自己用的 2.2（到 2.3 会打开另一批功能）。
// 不装作有性能服务，不碰授权、付费的东西。
//
// 一个函数一个函数地登记：别的版本里没有、或者参数不一样的，登记不上就清掉异常跳过，那几个和今天一样。JNI_OnLoad 从不失败：
// 载入 compiler_rt 出错 zygote 就起不来。离线测试 vmqperf-test.sh
#include <jni.h>
#include <stddef.h>

#define JSTR "Ljava/lang/String;"

static jint none(JNIEnv *e, jobject o, ...) { (void)e; (void)o; return -1; }
static void nothing(JNIEnv *e, jobject o, ...) { (void)e; (void)o; }
static jstring no_text(JNIEnv *e, jobject o, ...) { (void)e; (void)o; return NULL; }
static jdouble hal_ver(JNIEnv *e, jobject o) { (void)e; (void)o; return 2.2f; }   // Java 那边写的就是 float 的 2.2
static jstring get_prop(JNIEnv *e, jobject o, jstring name, jstring def) { (void)e; (void)o; (void)name; return def; }

static const JNINativeMethod M[] = {
    { "native_perf_lock_acq", "(II[I)I", (void *)none },
    { "native_perf_lock_rel", "(I)I", (void *)none },
    { "native_perf_lock_acq_rel", "(IIII[I)I", (void *)none },
    { "native_perf_hint", "(I" JSTR "II)I", (void *)none },
    { "native_perf_hint_rel", "(I)I", (void *)none },
    { "native_perf_hint_acq_rel", "(II" JSTR "III[I)I", (void *)none },
    { "native_perf_hint_renew", "(II" JSTR "III[I)I", (void *)none },
    { "native_perf_get_feedback", "(I" JSTR ")I", (void *)none },
    { "native_perf_get_feedback_extn", "(I" JSTR "I[I)I", (void *)none },
    { "native_perf_event", "(I" JSTR "I[I)V", (void *)nothing },
    { "native_perf_get_hal_ver", "()D", (void *)hal_ver },
    { "native_perf_get_prop", "(" JSTR JSTR ")" JSTR, (void *)get_prop },
    { "native_perf_io_prefetch_start", "(I" JSTR JSTR ")I", (void *)none },
    { "native_perf_io_prefetch_stop", "()I", (void *)none },
    { "native_perf_sync_request", "(I)" JSTR, (void *)no_text },
    { "native_perf_uxEngine_events", "(II" JSTR "I)I", (void *)none },
    { "native_perf_uxEngine_trigger", "(I)" JSTR, (void *)no_text },
};

__attribute__((visibility("default"))) jint JNI_OnLoad(JavaVM *vm, void *reserved) {
    JNIEnv *e = NULL;
    (void)reserved;
    if ((*vm)->GetEnv(vm, (void **)&e, JNI_VERSION_1_6) != JNI_OK || !e) return JNI_VERSION_1_6;
    jclass c = (*e)->FindClass(e, "com/qualcomm/qti/Performance");
    if (c) {
        for (size_t i = 0; i < sizeof M / sizeof *M; i++) if ((*e)->RegisterNatives(e, c, &M[i], 1) != JNI_OK) (*e)->ExceptionClear(e);
        (*e)->DeleteLocalRef(e, c);
    } else (*e)->ExceptionClear(e);
    return JNI_VERSION_1_6;
}
