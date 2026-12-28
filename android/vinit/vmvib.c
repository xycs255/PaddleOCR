// 虚拟机里的振动服务：顶替底座自带的样品（android.hardware.vibrator-service.example，收到什么都只记一行日志），
// 把系统要的每一下经 qemud 通道 vmvib 说给 App，由 App 让手机的马达去振（VibHub.java）。
//
// 说的话（ASCII，前面是 qemud 的 4 位十六进制长度）：
//   on:<毫秒>:<强弱 1-255>   off:<已经振了多少毫秒>   amp:<强弱>   fx:<效果编号>:<毫秒>   mix:<先等毫秒>,<触感编号>,<强弱百分比>;…
// 编号就是 AIDL 的 Effect、CompositePrimitive，和安卓公开接口（VibrationEffect）的数一样。
// 厂商系统（见下面「厂商的波形」）还有两句：rom:<波形编号>;<上面的一句> 是厂商的一下换成了什么，编号前有 + 是同一下还没完；
// odd:<波形编号> 是要了一个表里没有的，没有振。另有厂商不走这个接口、自己去读波形文件的，那是 own: 开头的，见 vmvib-hapfile.h。
//
// 手机的马达会什么由启动参数告诉它（vinit 从 vm.vib= 抄进 .rc，格式见 parse()），照实报给系统：不会的系统自己换成一段段的 on。
// 「振完了」的回调在这里按时间给，不等手机答；服务先注册、再连通道，连不上只是不振，不拖慢开机。
// 直接用 libbinder_ndk 的 C 接口，编解码照 IVibrator.aidl 第 2 版（Apache 2.0）手写，离线测试 vmvib-test.sh 拿官方 aidl 工具
// 生成的客户端来对。起不来就退出，init 会换回样品（见 vinit.c 的 vibrator()）。
#include <android/binder_ibinder.h>
#include <android/binder_parcel.h>
#include <android/binder_status.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <signal.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>
#ifdef __ANDROID__
#include <android/log.h>
#define LOG(...) __android_log_print(ANDROID_LOG_INFO, "vmvib", __VA_ARGS__)
#else
#define LOG(...) (printf(__VA_ARGS__), putchar('\n'))
#endif

#ifndef VIB_PIPES   // 安卓 12 起是 dprctd，11 是 goldfish_pipe / qemu_pipe
#define VIB_PIPES { "/dev/goldfish_pipe_dprctd", "/dev/goldfish_pipe", "/dev/qemu_pipe" }
#endif
#define IFACE "android.hardware.vibrator.IVibrator"
#define MANAGER "android.hardware.vibrator.IVibratorManager"
#define CALLBACK "android.hardware.vibrator.IVibratorCallback"
#define HASH "ea8742d6993e1a82917da38b9938e537aa7fcb54"   // 第 2 版接口冻结时的

enum { CAP_ON_CB = 1, CAP_PERFORM_CB = 2, CAP_AMPLITUDE = 4, CAP_COMPOSE = 32 };
enum { PRIMS = 9, DELAY_MAX = 1000, MIX_MAX = 48, MSG_MAX = 800, QUEUE = 16 };
enum { VENDOR_FLAG = 0x10000000 };   // binder_stability.h 的 FLAG_PRIVATE_VENDOR：从 vendor 里往外调的都要带
enum { STALE_MS = 150, RETRY_MS = 1000, AMP_WAIT_MS = 8 };

// ---- 手机的马达会什么 ----

static int has_amp;
static uint32_t effects;                    // 第几位 = 哪个 Effect
static int prim_ms[PRIMS] = { 0, -1, -1, -1, -1, -1, -1, -1, -1 };   // -1 = 不会；0 号是「什么都不做」

// <能调强弱 0|1>,<效果的位，十六进制>,<触感编号>:<毫秒>.<触感编号>:<毫秒>…
static void parse(const char *s) {
    char *e;
    has_amp = *s == '1';
    if (!(s = strchr(s, ','))) return;
    effects = strtoul(s + 1, &e, 16);
    while (*e == ',' || *e == '.') {
        long p = strtol(e + 1, &e, 10);
        if (*e != ':') return;
        long ms = strtol(e + 1, &e, 10);
        if (p > 0 && p < PRIMS && ms > 0 && ms <= 1000) prim_ms[p] = ms;
    }
}

static int has_prims(void) {
    for (int i = 1; i < PRIMS; i++) if (prim_ms[i] > 0) return 1;
    return 0;
}

// 公开接口问不到一个效果有多长，按常见的马达估：只用来定什么时候说「振完了」
static int effect_ms(int fx) { return fx == 1 ? 140 : fx == 5 ? 30 : 20; }

// ---- 厂商的波形 ----
// 一加的系统（OPLUS）登记了 vibrator_lmvibrator 和 vibrator_qcom_lmvibrator 以后，触感、开关、选择器、来电、通知大多不用安卓的标准效果，
// 而是用这同一个接口说它自己的：先 setAmplitude(1 + 强度/2400)，紧接着 perform(波形编号)，返回什么它都不看，自己按那份波形表里的时长数时间，
// 到点叫 off()；振着的时候改强弱也是 setAmplitude(1–2)。编号和安卓的 Effect 重着（都有 0–21），只能靠前面那一句分。
// 表在系统的包里，vinit 开机时读出「编号:毫秒」给我们（argv[2]），没有这一项就和平常的系统一样。波形的样子不去管，只照长短换成手机会的。
enum { WAVES = 1024, WAVE_MAX_MS = 60000, WAVE_FULL = 2400, ARMED_MS = 300, TICK_MS = 30, TAP_MS = 80, LONG_MS = 1200, PULSE_MS = 500, PULSE_EVERY = 1000 };
enum { PRIM_CLICK = 1, PRIM_TICK = 7, FX_CLICK = 0, FX_TICK = 2 };
static int maker, wave_ms[WAVES];            // 0 = 表里没有

// <编号>:<毫秒>.<编号>:<毫秒>…
static void parse_waves(const char *s) {
    char *e = (char *)s;
    for (;; e++) {
        long id = strtol(e, &e, 10);
        if (*e != ':') return;
        long ms = strtol(e + 1, &e, 10);
        if (id >= 0 && id < WAVES && ms > 0 && ms <= WAVE_MAX_MS) wave_ms[id] = ms, maker = 1;
        if (*e != '.') return;
    }
}

// ---- 往外说 ----

struct msg { int64_t at; int start, on; char s[MSG_MAX]; };   // on：普通的一下振多久，还能改强弱；-1 = 改强弱，后面紧跟着新的一下就不用说；0 = 别的
static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t more, due_cond;
static struct msg queue[QUEUE];
static int head, count, amp = 255;
static int64_t began, until;                // 正在振的这一下：从什么时候到什么时候；until = 0 没在振
static AIBinder *waiting;                   // 振完了要告诉谁
static int64_t due;
static int wave = -1;                       // 正在振的是厂商的哪个波形，-1 = 不是
static int64_t pulse;                       // 长的：下一段什么时候振；0 = 没有
static int strength;                        // 厂商刚说的强度 1–2400，等着 perform 来用
static int64_t armed;
static int64_t tapped = -1000;              // 上一次走这个接口振是什么时候
static int mute;                            // 正在「振」的这一下没有说给手机：厂商读波形文件的那条路刚振过

static int64_t now_ms(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1000LL + t.tv_nsec / 1000000;
}

// 拿着锁调。排不下 = App 那边卡住了：攒着的都过时了，只留一句「停」，返回 NULL
static struct msg *put(int start, const char *fmt, ...) {
    va_list ap;
    int full = count == QUEUE;
    if (full) count = 0;
    struct msg *m = &queue[(head + count++) % QUEUE];
    m->at = now_ms();
    m->start = start && !full;
    m->on = 0;
    va_start(ap, fmt);
    if (full) snprintf(m->s, sizeof m->s, "off:0");
    else vsnprintf(m->s, sizeof m->s, fmt, ap);
    va_end(ap);
    pthread_cond_signal(&more);
    return full ? NULL : m;
}

// 拿着锁调。安卓每次都是先 on、紧接着 setAmplitude（SetAmplitudeVibratorStep.play()），所以 on 说的是上一下的强弱。
// 先压着等它一小会儿，两句并成一句：不然每一下开头都用上一下的强弱，几十毫秒的触感整个都不对
static void start_on(int ms) {
    struct msg *m = put(1, "on:%d:%d", ms, amp);
    if (m && has_amp) m->on = ms;
}

// 拿着锁调。厂商的一下换成手机会的：滚动选择那样的一格（30 毫秒以内）是「嗒」；1 号（35 毫秒）往上是「点」：系统自己就是把安卓的「点」换成 1 号的，
// 手机也是一加时换回去正好还是它。短的是「点」（拖音量条时每一格 66 毫秒，照时长振就连成一片了），别的照时长振；长的是铃声、通知，有节奏的，
// 一直振着不像，又费电，分成一段一段。more = 同一下的后面几段
static void play_wave(int id, int more) {
    int64_t rest = until - now_ms();
    int ms = wave_ms[id], tick = ms <= TICK_MS, a = has_amp ? amp : 255;
    if (ms <= TAP_MS) {
        int p = tick && prim_ms[PRIM_TICK] > 0 ? PRIM_TICK : prim_ms[PRIM_CLICK] > 0 ? PRIM_CLICK : 0, fx = tick ? FX_TICK : FX_CLICK;
        if (p) { put(1, "rom:%d;mix:0,%d,%d;", id, p, amp < 2 ? 1 : (amp * 100 + 127) / 255); return; }
        if (effects >> fx & 1) { put(1, "rom:%d;fx:%d:%d", id, fx, effect_ms(fx)); return; }
    }
    if (ms > LONG_MS) {
        pulse = rest > PULSE_EVERY ? now_ms() + PULSE_EVERY : 0;
        if (rest < ms) ms = rest;
        if (ms > PULSE_MS) ms = PULSE_MS;
        if (more) began = now_ms();   // App 那边是从这一段开始数的
    }
    if (ms > 0) put(1, "rom:%s%d;on:%d:%d", more ? "+" : "", id, ms, a);
}

#include "vmvib-hapfile.h"

static int chan = -1;
static int64_t tried = -RETRY_MS;

static int say(const char *s) {
    char b[MSG_MAX + 8];
    int n = snprintf(b, sizeof b, "%04zx%s", strlen(s), s);
    if (write(chan, b, n) == n) return 1;
    close(chan);
    chan = -1;
    return 0;
}

static int dial(void) {
    static const char *const P[] = VIB_PIPES;
    static const char NAME[] = "pipe:qemud:vmvib";
    int64_t t = now_ms();
    if (t - tried < RETRY_MS) return 0;
    tried = t;
    for (size_t i = 0; i < sizeof P / sizeof *P && chan < 0; i++) chan = open(P[i], O_RDWR | O_CLOEXEC);
    if (chan < 0) return 0;
    if (write(chan, NAME, sizeof NAME) == sizeof NAME) return 1;   // 连同结尾的 NUL
    close(chan);
    chan = -1;
    return 0;
}

static void *sender(void *u) {
    static struct msg m;
    dial();   // 先连上：App 靠它知道这边接上了
    for (;;) {
        pthread_mutex_lock(&lock);
        for (;;) {
            struct msg *q = &queue[head];
            int64_t t = q->at + AMP_WAIT_MS;
            if (count && !(q->on && count == 1 && now_ms() < t)) break;
            struct timespec ts = { t / 1000, t % 1000 * 1000000 };
            if (count) pthread_cond_timedwait(&more, &lock, &ts);
            else pthread_cond_wait(&more, &lock);
        }
        m = queue[head];
        head = (head + 1) % QUEUE;
        count--;
        pthread_mutex_unlock(&lock);
        if (m.start && now_ms() - m.at > STALE_MS) continue;   // 卡过一阵：晚了的不如不振。「停」一定要说
        if (chan >= 0 && say(m.s)) continue;
        if (dial()) say(m.s);   // 断过：重连，这一句再说一遍；连不上就丢掉
    }
    return u;
}

// ---- 振完了 ----

static AIBinder_Class *callback_class;

static void finished(AIBinder *cb) {
    AParcel *in = NULL, *out = NULL;
    if (AIBinder_associateClass(cb, callback_class) && AIBinder_prepareTransaction(cb, &in) == STATUS_OK)
        AIBinder_transact(cb, 1 /* onComplete */, &in, &out, FLAG_ONEWAY | VENDOR_FLAG);
    AParcel_delete(out);
}

static void *timer(void *u) {
    pthread_mutex_lock(&lock);
    for (;;) {
        if (pulse && now_ms() >= pulse) { pulse = 0; play_wave(wave, 1); }
        if (!waiting && !pulse) { pthread_cond_wait(&due_cond, &lock); continue; }
        int64_t at = !waiting || (pulse && pulse < due) ? pulse : due;
        if (now_ms() < at) {
            struct timespec t = { at / 1000, at % 1000 * 1000000 };
            pthread_cond_timedwait(&due_cond, &lock, &t);
            continue;
        }
        if (at == pulse) continue;
        AIBinder *cb = waiting;
        waiting = NULL;
        pthread_mutex_unlock(&lock);
        finished(cb);
        AIBinder_decStrong(cb);
        pthread_mutex_lock(&lock);
    }
    return u;
}

// 拿着锁调。换一下新的：前一下的回调不给了（和真的驱动一样，停掉的不算振完）
static void swap(int ms, AIBinder *cb) {
    AIBinder *old = waiting;
    began = now_ms();
    until = ms > 0 ? began + ms : 0;
    waiting = cb;
    due = until;
    wave = -1;
    pulse = 0;
    armed = 0;
    mute = 0;
    if (ms > 0) tapped = began;
    pthread_cond_signal(&due_cond);
    if (old) AIBinder_decStrong(old);
}

// 拿着锁调。自己振完了的不用说：晚到的「停」会把手机上的尾巴切掉
static void halt(void) {
    int64_t t = now_ms();
    if (t < until && !mute) put(0, "off:%d", (int)(t - began));
}

// 拿着锁调。厂商的 perform。返回多少毫秒，-1 = 表里没有
static int start_wave(int id, AIBinder *cb) {
    int ms = id >= 0 && id < WAVES ? wave_ms[id] : 0;
    if (count && queue[(head + count - 1) % QUEUE].on < 0) count--;   // 刚才那句强弱说的是这一下，不是前一下
    amp = (strength * 255 + WAVE_FULL - 1) / WAVE_FULL;
    if (!ms) {
        halt();   // 厂商那边当它在振，前一下已经不算了
        swap(0, NULL);
        put(0, "odd:%d", id);
        return -1;
    }
    swap(ms, cb);
    wave = id;
    play_wave(id, 0);
    return ms;
}

static void stop(void) {
    pthread_mutex_lock(&lock);
    halt();
    swap(0, NULL);
    pthread_mutex_unlock(&lock);
}

// ---- IVibrator ----

static binder_status_t answer(AParcel *out, binder_exception_t e) {
    AStatus *s = e == EX_NONE ? AStatus_newOk() : AStatus_fromExceptionCode(e);
    binder_status_t r = AParcel_writeStatusHeader(out, s);
    AStatus_delete(s);
    return r;
}

static binder_status_t answer_int(AParcel *out, int32_t v) {
    binder_status_t r = answer(out, EX_NONE);
    return r != STATUS_OK ? r : AParcel_writeInt32(out, v);
}

static binder_status_t answer_ints(AParcel *out, const int32_t *v, int n) {
    binder_status_t r = answer(out, EX_NONE);
    return r != STATUS_OK ? r : AParcel_writeInt32Array(out, v, n);
}

static binder_status_t about(transaction_code_t code, AParcel *out) {   // 接口的版本、校验值
    if (code == 16777215) return answer_int(out, 2);
    if (code != 16777214) return STATUS_UNKNOWN_TRANSACTION;
    binder_status_t r = answer(out, EX_NONE);
    return r != STATUS_OK ? r : AParcel_writeString(out, HASH, sizeof HASH - 1);
}

#define TRY(x) do { binder_status_t r_ = (x); if (r_ != STATUS_OK) return r_; } while (0)

static binder_status_t mix(const AParcel *in, AParcel *out) {
    char s[MSG_MAX];
    int32_t n, total = 0;
    size_t len = snprintf(s, sizeof s, "mix:");
    TRY(AParcel_readInt32(in, &n));
    if (n < 0 || n > MIX_MAX) return answer(out, EX_ILLEGAL_ARGUMENT);
    binder_exception_t bad = EX_NONE;
    for (int i = 0; i < n; i++) {   // CompositeEffect：有没有、多长、三项；以后的版本多出来的按长度跳过
        int32_t there, size, delay, p;
        float scale;
        TRY(AParcel_readInt32(in, &there));
        if (!there) return STATUS_UNEXPECTED_NULL;
        int32_t at = AParcel_getDataPosition(in);
        TRY(AParcel_readInt32(in, &size));
        TRY(AParcel_readInt32(in, &delay));
        TRY(AParcel_readInt32(in, &p));
        TRY(AParcel_readFloat(in, &scale));
        if (size < 16 || size > 4096) return STATUS_BAD_VALUE;
        TRY(AParcel_setDataPosition(in, at + size));
        if (delay < 0 || delay > DELAY_MAX || !(scale >= 0 && scale <= 1)) bad = EX_ILLEGAL_ARGUMENT;
        else if (p < 0 || p >= PRIMS || prim_ms[p] < 0) bad = EX_UNSUPPORTED_OPERATION;
        else {
            total += delay + prim_ms[p];
            len += snprintf(s + len, sizeof s - len, "%d,%d,%d;", delay, p, (int)(scale * 100 + 0.5f));
        }
    }
    AIBinder *cb = NULL;
    TRY(AParcel_readStrongBinder(in, &cb));
    if (!has_prims()) bad = EX_UNSUPPORTED_OPERATION;
    if (bad != EX_NONE) {
        if (cb) AIBinder_decStrong(cb);
        return answer(out, bad);
    }
    pthread_mutex_lock(&lock);
    int same = hap_same(total);
    if (!same) put(1, "%s", s);
    swap(total, cb);
    mute = same;
    pthread_mutex_unlock(&lock);
    return answer(out, EX_NONE);
}

static binder_status_t vibrator(AIBinder *me, transaction_code_t code, const AParcel *in, AParcel *out) {
    (void)me;
    int32_t a, list[32], n = 0;
    int same;
    int8_t level;
    float f;
    AIBinder *cb = NULL;
    switch (code) {
    case 1:   // getCapabilities。厂商的系统总要报能调强弱：不报它就不说那一句，也就分不出是谁的编号
        return answer_int(out, CAP_ON_CB | CAP_PERFORM_CB | (has_amp || maker ? CAP_AMPLITUDE : 0) | (has_prims() ? CAP_COMPOSE : 0));
    case 2:   // off
        stop();
        return answer(out, EX_NONE);
    case 3:   // on
        TRY(AParcel_readInt32(in, &a));
        TRY(AParcel_readStrongBinder(in, &cb));
        pthread_mutex_lock(&lock);
        same = hap_same(a);
        if (a > 0 && !same) start_on(a);
        else if (a <= 0) halt();
        swap(a, cb);
        mute = same;
        pthread_mutex_unlock(&lock);
        return answer(out, EX_NONE);
    case 4:   // perform。level 用不上：安卓没有给应用按档次振的接口
        TRY(AParcel_readInt32(in, &a));
        TRY(AParcel_readByte(in, &level));
        TRY(AParcel_readStrongBinder(in, &cb));
        pthread_mutex_lock(&lock);
        if (maker && armed && now_ms() - armed <= ARMED_MS) {
            n = start_wave(a, cb);
            pthread_mutex_unlock(&lock);
            if (n > 0) return answer_int(out, n);
            if (cb) AIBinder_decStrong(cb);
            return answer(out, EX_UNSUPPORTED_OPERATION);
        }
        pthread_mutex_unlock(&lock);
        if (a < 0 || a >= 32 || !(effects >> a & 1)) {
            if (cb) AIBinder_decStrong(cb);
            return answer(out, EX_UNSUPPORTED_OPERATION);
        }
        pthread_mutex_lock(&lock);
        same = hap_same(effect_ms(a));
        if (!same) put(1, "fx:%d:%d", a, effect_ms(a));
        swap(effect_ms(a), cb);
        mute = same;
        pthread_mutex_unlock(&lock);
        return answer_int(out, effect_ms(a));
    case 5:   // getSupportedEffects
        for (int i = 0; i < 32; i++) if (effects >> i & 1) list[n++] = i;
        return answer_ints(out, list, n);
    case 6:   // setAmplitude
        TRY(AParcel_readFloat(in, &f));
        if (!has_amp && !maker) return answer(out, EX_UNSUPPORTED_OPERATION);
        if (maker && f > 2) return answer(out, EX_NONE);   // 10000、10001：触感的风格，手机没有这回事
        if (!(f > 0 && (f <= 1 || maker))) return answer(out, EX_ILLEGAL_ARGUMENT);
        pthread_mutex_lock(&lock);
        struct msg *m = count ? &queue[(head + count - 1) % QUEUE] : NULL;
        // 厂商的强度。正好是 1 的分两种：正在振着安卓的 on，是安卓的最强；不然是厂商的 0，铃声从最轻的渐强就从它开始
        if (f > 1 || (maker && f == 1 && (wave >= 0 || now_ms() >= until))) {
            strength = (int)((f - 1) * WAVE_FULL + 0.5f);
            if (strength < 1) strength = 1;
            armed = now_ms();
            a = (strength * 255 + WAVE_FULL - 1) / WAVE_FULL;
            if (has_amp && wave >= 0 && a != amp && armed < until) {
                if (m && m->on < 0) count--;
                if ((m = put(0, "amp:%d", a))) m->on = -1;
                amp = a;
            }
            pthread_mutex_unlock(&lock);
            return answer(out, EX_NONE);
        }
        if (!has_amp) { pthread_mutex_unlock(&lock); return answer(out, EX_NONE); }
        a = f * 255 < 1 ? 1 : (int)(f * 255 + 0.5f);
        if (m && m->on > 0) {   // 那句 on 还没说出去：直接改它
            snprintf(m->s, sizeof m->s, "on:%d:%d", m->on, a);
            m->on = 0;
            pthread_cond_signal(&more);
        } else if (a != amp && now_ms() < until && !mute) put(0, "amp:%d", a);
        amp = a;
        pthread_mutex_unlock(&lock);
        return answer(out, EX_NONE);
    case 8:   // getCompositionDelayMax
        return has_prims() ? answer_int(out, DELAY_MAX) : answer(out, EX_UNSUPPORTED_OPERATION);
    case 9:   // getCompositionSizeMax
        return has_prims() ? answer_int(out, MIX_MAX) : answer(out, EX_UNSUPPORTED_OPERATION);
    case 10:  // getSupportedPrimitives
        for (int i = 0; has_prims() && i < PRIMS; i++) if (prim_ms[i] >= 0) list[n++] = i;
        return answer_ints(out, list, n);
    case 11:  // getPrimitiveDuration
        TRY(AParcel_readInt32(in, &a));
        return a < 0 || a >= PRIMS || prim_ms[a] < 0 ? answer(out, EX_UNSUPPORTED_OPERATION) : answer_int(out, prim_ms[a]);
    case 12:  // compose
        return mix(in, out);
    }
    // 声音带着振、一直开着的触感、按频率振：安卓的公开接口都做不到，能力位里也没报
    return code >= 7 && code <= 24 ? answer(out, EX_UNSUPPORTED_OPERATION) : about(code, out);
}

// ---- IVibratorManager：只有一个马达，编号和样品一样 ----

static AIBinder *motor;

static binder_status_t manager(AIBinder *me, transaction_code_t code, const AParcel *in, AParcel *out) {
    (void)me;
    int32_t id = 1;
    switch (code) {
    case 1: return answer_int(out, 0);          // getCapabilities：没有几个马达一起振这回事
    case 2: return answer_ints(out, &id, 1);    // getVibratorIds
    case 3:                                     // getVibrator
        TRY(AParcel_readInt32(in, &id));
        if (id != 1) return answer(out, EX_ILLEGAL_ARGUMENT);
        TRY(answer(out, EX_NONE));
        return AParcel_writeStrongBinder(out, motor);
    case 4: case 5: return answer(out, EX_UNSUPPORTED_OPERATION);   // prepareSynced、triggerSynced
    case 6: return answer(out, EX_NONE);        // cancelSynced：系统服务一起来就会叫一次
    }
    return about(code, out);
}

static void *made(void *arg) { return arg; }
static void gone(void *data) { (void)data; }
static binder_status_t deaf(AIBinder *b, transaction_code_t c, const AParcel *in, AParcel *out) {
    (void)b, (void)c, (void)in, (void)out;
    return STATUS_UNKNOWN_TRANSACTION;
}

int main(int argc, char **argv) {
    // 这几个不在给应用的那份头文件里，vendor 的程序可以用（LLNDK）
    void (*vintf)(AIBinder *) = (void (*)(AIBinder *))dlsym(RTLD_DEFAULT, "AIBinder_markVintfStability");
    int (*add)(AIBinder *, const char *) = (int (*)(AIBinder *, const char *))dlsym(RTLD_DEFAULT, "AServiceManager_addService");
    int (*declared)(const char *) = (int (*)(const char *))dlsym(RTLD_DEFAULT, "AServiceManager_isDeclared");   // 安卓 12 起；返回的是 bool
    void (*join)(void) = (void (*)(void))dlsym(RTLD_DEFAULT, "ABinderProcess_joinThreadPool");
    AIBinder_Class *v = AIBinder_Class_define(IFACE, made, gone, vibrator), *m = AIBinder_Class_define(MANAGER, made, gone, manager);
    callback_class = AIBinder_Class_define(CALLBACK, made, gone, deaf);
    if (!vintf || !add || !join || !v || !m || !callback_class) { LOG("这个系统的 libbinder_ndk 少东西"); return 1; }
    if (argc > 1) parse(argv[1]);
    if (argc > 2) parse_waves(argv[2]);
    signal(SIGPIPE, SIG_IGN);
    pthread_condattr_t ca;
    pthread_condattr_init(&ca);
    pthread_condattr_setclock(&ca, CLOCK_MONOTONIC);
    pthread_cond_init(&more, &ca);
    pthread_cond_init(&due_cond, &ca);

    motor = AIBinder_new(v, NULL);
    vintf(motor);
    int r = add(motor, IFACE "/default");
    if (r != STATUS_OK) { LOG("注册不上（%d）", r); return 1; }
    if (!declared || (declared(MANAGER "/default") & 0xff)) {   // 安卓 11 的清单里没有它，那时注册不上也不要紧
        AIBinder *all = AIBinder_new(m, NULL);
        vintf(all);
        LOG("振动管理：%d", add(all, MANAGER "/default"));
    }
    pthread_t t;
    if (pthread_create(&t, NULL, sender, NULL) || pthread_create(&t, NULL, timer, NULL)) return 1;
    if (argc > 3) pthread_create(&t, NULL, hap_watch, argv[3]);   // 起不来只是少这一样
    LOG("起来了：%s%s", argc > 1 ? argv[1] : "-", maker ? "，认厂商的波形" : "");
    join();
    return 1;
}
