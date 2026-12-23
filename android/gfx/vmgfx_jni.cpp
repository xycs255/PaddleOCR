// App 里调 vmgfx 的 JNI 接口（com.xycs.vmbench.VmGfx）。
#include <android/native_window_jni.h>
#include <jni.h>
#include <stdint.h>
#include <string.h>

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

extern "C" JNIEXPORT jlong JNICALL Java_com_xycs_vmbench_VmGfx_setRecordSurfaceNative(JNIEnv* env, jclass,
                                                                                 jobject surface, jint width,
                                                                                 jint height) {
    ANativeWindow* win = surface ? ANativeWindow_fromSurface(env, surface) : nullptr;
    if (surface && !win) return -2;
    jlong r = vmgfx_set_record_window(win, width, height);
    if (win) ANativeWindow_release(win);  // vmgfx_set_record_window 自己 acquire 了一份
    return r;
}

extern "C" JNIEXPORT jint JNICALL Java_com_xycs_vmbench_VmGfx_capsNative(JNIEnv*, jclass) { return vmgfx_caps(); }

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
    // 最坏约 3 KB（中文每字 3 字节）；放在栈上，不共用静态缓冲。写满被截断时退回到最后一个完整的 UTF-8 字符，
    // 否则 NewStringUTF 收到半个字符（CheckJNI 下直接中止）
    char buf[8192];
    buf[0] = 0;
    vmgfx_stats(buf, sizeof(buf));
    buf[sizeof(buf) - 1] = 0;
    size_t len = strlen(buf), i = len;
    while (i > 0 && ((unsigned char)buf[i - 1] & 0xC0) == 0x80) i--;  // 退到最后一个字符的首字节
    if (i > 0) {
        unsigned char lead = (unsigned char)buf[i - 1];
        size_t need = lead >= 0xF0 ? 4 : lead >= 0xE0 ? 3 : lead >= 0xC0 ? 2 : 1;
        if (len - (i - 1) < need) buf[i - 1] = 0;  // 最后一个字符不完整：去掉
    }
    return env->NewStringUTF(buf);
}
