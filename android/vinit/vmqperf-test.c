// vmqperf.c 的本机测试：冒充 JNI 环境，一个个登记、一个个叫。由 vmqperf-test.sh 编译和运行，不启动虚拟机
#include <dlfcn.h>
#include <stdarg.h>
#include <stdio.h>
#include <string.h>
#include "vmqperf.c"

static int fails;
#define CHECK(c, ...) do { int ok_ = !!(c); if (!ok_) fails++; printf("  %s %s", ok_ ? "ok  " : "FAIL", #c); if (!ok_) { printf("  "); printf(__VA_ARGS__); } printf("\n"); } while (0)

static int no_env, no_class, pending, bad_call, got;
static const char *refuse;   // 这个版本里没有的那一个
static struct { char name[60], sig[90]; void *fn; } R[40];
static int klass;

#define ALONE() do { if (pending) bad_call++; } while (0)   // 有异常没清就接着叫别的，ART 会当场中止
static jclass find(JNIEnv *e, const char *n) { (void)e; ALONE(); if (no_class || strcmp(n, "com/qualcomm/qti/Performance")) { pending = 1; return NULL; } return (jclass)&klass; }
static jint reg(JNIEnv *e, jclass c, const JNINativeMethod *m, jint n) {
    (void)e; ALONE();
    if (c != (jclass)&klass || n != 1) bad_call++;
    if (refuse && !strcmp(refuse, m->name)) { pending = 1; return JNI_ERR; }
    snprintf(R[got].name, sizeof R[got].name, "%s", m->name);
    snprintf(R[got].sig, sizeof R[got].sig, "%s", m->signature);
    R[got++].fn = m->fnPtr;
    return JNI_OK;
}
static void clear(JNIEnv *e) { (void)e; pending = 0; }
static void unref(JNIEnv *e, jobject o) { (void)e; (void)o; ALONE(); }
static struct JNINativeInterface T;
static JNIEnv env = &T;
static jint get_env(JavaVM *vm, void **e, jint v) { (void)vm; if (no_env || v != JNI_VERSION_1_6) return JNI_EDETACHED; *e = &env; return JNI_OK; }
static struct JNIInvokeInterface V;
static JavaVM vm = &V;

static int load(void) { got = pending = bad_call = 0; return JNI_OnLoad(&vm, NULL) == JNI_VERSION_1_6 && !pending && !bad_call; }

int main(void) {
    T.FindClass = find; T.RegisterNatives = reg; T.ExceptionClear = clear; T.DeleteLocalRef = unref; V.GetEnv = get_env;
    CHECK(load() && got == 17, "%d", got);
    int x, y;
    jobject o = (jobject)&x, s = (jobject)&y;
    for (int i = 0; i < got; i++) {
        const char *r = strrchr(R[i].sig, ')') + 1;
        int others = 0;
        for (int k = 0; k < got; k++) others += !strcmp(R[i].name, R[k].name);
        CHECK(others == 1 && !strncmp(R[i].name, "native_perf_", 12) && R[i].sig[0] == '(', "%s", R[i].name);
        if (!strcmp(R[i].name, "native_perf_get_prop")) CHECK(((jstring (*)(JNIEnv *, jobject, jstring, jstring))R[i].fn)(&env, o, (jstring)o, (jstring)s) == s, "默认值");
        else if (*r == 'I') CHECK(((jint (*)(JNIEnv *, jobject, jint, jobject, jint, jobject, jint, jint, jint))R[i].fn)(&env, o, 1, s, 2, s, 3, 4, 5) == -1, "%s", R[i].name);
        else if (*r == 'V') ((void (*)(JNIEnv *, jobject, jint, jobject, jint, jobject))R[i].fn)(&env, o, 1, s, 2, s);
        else if (*r == 'D') { double d = ((jdouble (*)(JNIEnv *, jobject))R[i].fn)(&env, o); CHECK(d == (double)2.2f && d < 2.3, "%f", d); }
        else CHECK(!((jstring (*)(JNIEnv *, jobject, jint))R[i].fn)(&env, o, 1), "%s", R[i].name);
    }
    CHECK(!bad_call && !pending, "答的时候不该再叫虚拟机");
    for (size_t i = 0; i < sizeof M / sizeof *M; i++) { refuse = M[i].name; int ok = load() && got == 16; if (!ok) CHECK(0, "少了 %s 时别的登记不上", refuse); }
    refuse = NULL;
    no_class = 1; CHECK(load() && !got, "没有这个类"); no_class = 0;
    no_env = 1; CHECK(load() && !got, "拿不到环境");
    return fails != 0;
}
