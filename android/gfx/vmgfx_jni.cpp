// App 里调 vmgfx 的 JNI 接口（com.xycs.vmbench.VmGfx）。
#include <android/native_window_jni.h>
#include <jni.h>
#include <stdint.h>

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

extern "C" JNIEXPORT void JNICALL Java_com_xycs_vmbench_VmGfx_setSurfaceNative(JNIEnv* env, jclass, jobject surface,
                                                                        jint width, jint height) {
    ANativeWindow* win = surface ? ANativeWindow_fromSurface(env, surface) : nullptr;
    vmgfx_set_window(win, width, height);
    if (win) ANativeWindow_release(win);  // vmgfx_set_window 自己 acquire 了一份
}

// events：每个事件 3 个 int（type, code, value）
extern "C" JNIEXPORT jint JNICALL Java_com_xycs_vmbench_VmGfx_inputNative(JNIEnv* env, jclass, jintArray events,
                                                                         jint count) {
    if (count <= 0 || count > 512 || env->GetArrayLength(events) < count * 3) return -1;
    jint* e = env->GetIntArrayElements(events, nullptr);
    struct __attribute__((packed)) Ev {
        uint16_t type, code;
        int32_t value;
    } buf[512];
    for (int i = 0; i < count; i++) buf[i] = {(uint16_t)e[i * 3], (uint16_t)e[i * 3 + 1], e[i * 3 + 2]};
    env->ReleaseIntArrayElements(events, e, JNI_ABORT);
    return vmgfx_input(buf, count);
}

extern "C" JNIEXPORT jstring JNICALL Java_com_xycs_vmbench_VmGfx_statsNative(JNIEnv* env, jclass) {
    static char buf[4096];
    vmgfx_stats(buf, sizeof(buf));
    return env->NewStringUTF(buf);
}
