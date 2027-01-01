// App 里调 vmgfx 的 JNI 接口（com.xycs.vmbench.VmGfx）。
#include <android/native_window_jni.h>
#include <errno.h>
#include <jni.h>
#include <stdint.h>
#include <string.h>

#include "vmgfx.h"

// 虚拟机的传感器、定位驱动说的话交给 VmGfx.onDev。都发生在调 run() 的那个 Java 线程里
static JNIEnv* gDevEnv;
static jclass gDevClass;
static jmethodID gOnDev;
static void onDev(int id, int what, const char* text) {
    char s[1024];  // 虚拟机里来的，不能信：只留可见的 ASCII（NewStringUTF 收到别的会中止），长的截断
    size_t n = 0;
    for (; *text && n < sizeof(s) - 1; text++)
        if (*text >= 32 && *text < 127) s[n++] = *text;
    s[n] = 0;
    jstring t = gDevEnv->NewStringUTF(s);
    if (t) gDevEnv->CallStaticVoidMethod(gDevClass, gOnDev, id, what, t);
    if (gDevEnv->ExceptionCheck()) gDevEnv->ExceptionClear();
    if (t) gDevEnv->DeleteLocalRef(t);  // run() 不返回，不删会越攒越多
}

extern "C" JNIEXPORT jint JNICALL Java_com_xycs_vmbench_VmGfx_run(JNIEnv* env, jclass cls, jstring addr,
                                                                 jint width, jint height) {
    gDevEnv = env;
    gDevClass = cls;
    gOnDev = env->GetStaticMethodID(cls, "onDev", "(IILjava/lang/String;)V");
    if (gOnDev) vmgfx_dev_listen(onDev);
    else env->ExceptionClear();
    const char* a = env->GetStringUTFChars(addr, nullptr);
    int r = vmgfx_run(a, width, height);
    vmgfx_dev_listen(nullptr);
    env->ReleaseStringUTFChars(addr, a);
    return r;
}

extern "C" JNIEXPORT void JNICALL Java_com_xycs_vmbench_VmGfx_nativeDevSensors(JNIEnv*, jclass, jint mask) {
    vmgfx_dev_sensors(mask);
}

extern "C" JNIEXPORT jint JNICALL Java_com_xycs_vmbench_VmGfx_nativeDevSend(JNIEnv* env, jclass, jint id, jbyteArray data,
                                                                           jint len) {
    char b[1024];
    if (!data || len <= 0 || len > (jint)sizeof(b) || env->GetArrayLength(data) < len) return -1;
    env->GetByteArrayRegion(data, 0, len, (jbyte*)b);
    return vmgfx_dev_send(id, b, len);
}

// 平面要是 direct 的 ByteBuffer（ImageReader 给的就是），尺寸和步长在这里核对：越界读会崩掉整个 App。y 为 null = 黑的
extern "C" JNIEXPORT jint JNICALL Java_com_xycs_vmbench_VmGfx_nativeCamFrame(
    JNIEnv* env, jclass, jint id, jlong offset, jint w, jint h, jboolean rgba, jobject y, jobject u, jobject v, jint sw, jint sh,
    jint yStride, jint uvStride, jint uvStep, jint rotate, jboolean fit) {
    if (!y) return vmgfx_cam_frame(id, (uint64_t)offset, w, h, rgba, nullptr);
    if (sw < 2 || sh < 2 || sw > 8192 || sh > 8192 || yStride < sw || uvStep < 1 || uvStep > 4 || uvStride < (sw / 2 - 1) * uvStep + 1) return -1;
    auto plane = [&](jobject b, jlong need) -> const unsigned char* {
        void* p = b ? env->GetDirectBufferAddress(b) : nullptr;
        return p && env->GetDirectBufferCapacity(b) >= need ? (const unsigned char*)p : nullptr;
    };
    const jlong uvNeed = (jlong)uvStride * (sh / 2 - 1) + (jlong)(sw / 2 - 1) * uvStep + 1;
    const vmgfx_picture pic = {plane(y, (jlong)yStride * (sh - 1) + sw), plane(u, uvNeed), plane(v, uvNeed),
                               sw, sh, yStride, uvStride, uvStep, rotate, fit};
    return vmgfx_cam_frame(id, (uint64_t)offset, w, h, rgba, &pic);
}

extern "C" JNIEXPORT jstring JNICALL Java_com_xycs_vmbench_VmGfx_nativeCamStats(JNIEnv* env, jclass) {
    char buf[512];  // 最长约 230 字节（六个数各 20 位）
    return env->NewStringUTF(vmgfx_cam_stats(buf, sizeof(buf)) < 0 ? "" : buf);
}

// 视频硬件解码，见 vmgfx.h
extern "C" JNIEXPORT jint JNICALL Java_com_xycs_vmbench_VmGfx_nativeMediaSet(JNIEnv* env, jclass, jstring list) {
    const char* s = list ? env->GetStringUTFChars(list, nullptr) : nullptr;
    const int r = vmgfx_media_set(s);
    if (s) env->ReleaseStringUTFChars(list, s);
    return r;
}

extern "C" JNIEXPORT jstring JNICALL Java_com_xycs_vmbench_VmGfx_nativeMediaState(JNIEnv* env, jclass) {
    char buf[16384];  // 每种两行最长约 700 字节，每个开着的一行（名字最长 128）
    return env->NewStringUTF(vmgfx_media_state(buf, sizeof(buf)) < 0 ? "" : buf);
}

extern "C" JNIEXPORT void JNICALL Java_com_xycs_vmbench_VmGfx_nativeMediaLive(JNIEnv* env, jclass, jstring path) {
    const char* s = path ? env->GetStringUTFChars(path, nullptr) : nullptr;
    vmgfx_media_live(s);
    if (s) env->ReleaseStringUTFChars(path, s);
}

extern "C" JNIEXPORT jstring JNICALL Java_com_xycs_vmbench_VmGfx_nativeShaderStats(JNIEnv* env, jclass) {
    char buf[2048];  // 两份，每份最长约 700 字节
    return env->NewStringUTF(vmgfx_shader_stats(buf, sizeof(buf)) < 0 ? "" : buf);
}

extern "C" JNIEXPORT jint JNICALL Java_com_xycs_vmbench_VmGfx_nativeSetModem(JNIEnv* env, jclass, jstring imei) {
    const char* s = imei ? env->GetStringUTFChars(imei, nullptr) : nullptr;
    const int r = vmgfx_set_modem(s);
    if (s) env->ReleaseStringUTFChars(imei, s);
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

extern "C" JNIEXPORT jint JNICALL Java_com_xycs_vmbench_VmGfx_nativeTune(JNIEnv* env, jclass, jstring key, jint value) {
    const char* k = key ? env->GetStringUTFChars(key, nullptr) : nullptr;
    if (!k) return -1;
    const int r = vmgfx_tune(k, value);
    env->ReleaseStringUTFChars(key, k);
    return r;
}

extern "C" JNIEXPORT jint JNICALL Java_com_xycs_vmbench_VmGfx_nativeSetDisplayModes(JNIEnv* env, jclass, jint width,
                                                                                    jint height, jintArray fps,
                                                                                    jboolean now) {
    jint list[17];
    jsize n = fps ? env->GetArrayLength(fps) : 0;
    if (n < 1 || n > 16) return -EINVAL;
    env->GetIntArrayRegion(fps, 0, n, list);
    return vmgfx_set_display_modes(width, height, list, n, now ? 1 : 0);
}

extern "C" JNIEXPORT void JNICALL Java_com_xycs_vmbench_VmGfx_nativeSetVsync(JNIEnv*, jclass, jint hz) {
    vmgfx_set_vsync(hz);
}

namespace {
struct __attribute__((packed)) Ev {
    uint16_t type, code;
    int32_t value;
};

// events：每个事件 3 个 int（type, code, value）
bool toEvents(JNIEnv* env, jintArray events, jint count, Ev (&buf)[512]) {
    if (count <= 0 || count > 512 || env->GetArrayLength(events) < count * 3) return false;
    jint* e = env->GetIntArrayElements(events, nullptr);
    if (!e) return false;
    for (int i = 0; i < count; i++) buf[i] = {(uint16_t)e[i * 3], (uint16_t)e[i * 3 + 1], e[i * 3 + 2]};
    env->ReleaseIntArrayElements(events, e, JNI_ABORT);
    return true;
}
}  // namespace

extern "C" JNIEXPORT jint JNICALL Java_com_xycs_vmbench_VmGfx_inputNative(JNIEnv* env, jclass, jintArray events,
                                                                         jint count) {
    Ev buf[512];
    return toEvents(env, events, count, buf) ? vmgfx_input(buf, count) : -1;
}

// 「和真机对比」的触摸那一项：最多等 timeoutMs，不能在界面线程调
extern "C" JNIEXPORT jlong JNICALL Java_com_xycs_vmbench_VmGfx_inputProbeNative(JNIEnv* env, jclass, jintArray events, jint count,
                                                                               jint quietMs, jint timeoutMs) {
    Ev buf[512];
    return toEvents(env, events, count, buf) ? vmgfx_input_probe(buf, count, quietMs, timeoutMs) : -2;
}

extern "C" JNIEXPORT jint JNICALL Java_com_xycs_vmbench_VmGfx_nativeVsync(JNIEnv*, jclass, jlong deadline, jlong period, jlong lead) {
    return vmgfx_vsync(deadline, period, lead);
}

extern "C" JNIEXPORT void JNICALL Java_com_xycs_vmbench_VmGfx_nativeSlideOn(JNIEnv*, jclass, jint on, jint phone, jint guest) {
    vmgfx_slide_on(on, phone, guest);
}

extern "C" JNIEXPORT jstring JNICALL Java_com_xycs_vmbench_VmGfx_nativeSlides(JNIEnv* env, jclass) {
    char buf[32768];  // 只有 ASCII；一行最长约 1.2 KB
    vmgfx_slides(buf, sizeof(buf));
    return env->NewStringUTF(buf);
}

// 第一个字符是 vmgfx_ctx_wait 返回的数，后面是它填的
extern "C" JNIEXPORT jstring JNICALL Java_com_xycs_vmbench_VmGfx_nativeCtxWait(JNIEnv* env, jclass, jint timeoutMs) {
    char buf[8192];  // 只有 ASCII；一个进程一行，不到 60 字节
    buf[0] = (char)('0' + vmgfx_ctx_wait(timeoutMs, buf + 1, sizeof(buf) - 1));
    return env->NewStringUTF(buf);
}

extern "C" JNIEXPORT jint JNICALL Java_com_xycs_vmbench_VmGfx_nativePaintWindow(JNIEnv*, jclass) { return vmgfx_paint_window(); }

// 缓冲服务（/dev/vmbuf 的宿主一端），见 vmgfx.h
extern "C" JNIEXPORT jint JNICALL Java_com_xycs_vmbench_VmGfx_nativeVmbufListen(JNIEnv* env, jclass, jstring path) {
    if (!path) return -EINVAL;
    const char* p = env->GetStringUTFChars(path, nullptr);
    if (!p) return -ENOMEM;
    int r = vmgfx_vmbuf_listen(p);
    env->ReleaseStringUTFChars(path, p);
    return r;
}

extern "C" JNIEXPORT void JNICALL Java_com_xycs_vmbench_VmGfx_nativeVmbufStop(JNIEnv*, jclass) { vmgfx_vmbuf_stop(); }

extern "C" JNIEXPORT jstring JNICALL Java_com_xycs_vmbench_VmGfx_nativeVmbufStats(JNIEnv* env, jclass) {
    // 最长约 1 KB（计数各 20 位、自检和退回原因各几项），放得下，不会截断在半个汉字上
    char buf[4096];
    buf[0] = 0;
    vmgfx_vmbuf_stats(buf, sizeof(buf));
    return env->NewStringUTF(buf);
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
