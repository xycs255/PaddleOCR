// App 里调 vmgfx 的 JNI 接口（com.xycs.vmbench.VmGfx）。
#include <jni.h>

#include "vmgfx.h"

extern "C" JNIEXPORT jint JNICALL Java_com_xycs_vmbench_VmGfx_run(JNIEnv* env, jclass, jstring addr,
                                                                 jint width, jint height) {
    const char* a = env->GetStringUTFChars(addr, nullptr);
    int r = vmgfx_run(a, width, height);
    env->ReleaseStringUTFChars(addr, a);
    return r;
}

extern "C" JNIEXPORT void JNICALL Java_com_xycs_vmbench_VmGfx_stop(JNIEnv*, jclass) { vmgfx_stop(); }

extern "C" JNIEXPORT void JNICALL Java_com_xycs_vmbench_VmGfx_logFile(JNIEnv* env, jclass, jstring path) {
    const char* p = env->GetStringUTFChars(path, nullptr);
    vmgfx_log_file(p);
    env->ReleaseStringUTFChars(path, p);
}
