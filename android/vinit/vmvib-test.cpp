// vmvib.c 的离线测试，见 vmvib-test.sh。libbinder_ndk 是假的：同一个进程里直接调过去，数据的样子（一格 4 字节、字符串、数组、
// 对象）照真的来。带 -DAIDL 时另外用官方 aidl 工具生成的客户端说一遍，核对手写的编解码和调用编号
#include <android/binder_ibinder.h>
#include <android/binder_parcel.h>
#include <android/binder_status.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <unistd.h>
#include <atomic>
#include <functional>
#include <map>
#include <string>
#include <vector>
#ifdef AIDL
#include <aidl/android/hardware/vibrator/BnVibratorCallback.h>
#include <aidl/android/hardware/vibrator/IVibrator.h>
#include <aidl/android/hardware/vibrator/IVibratorManager.h>
namespace gen = aidl::android::hardware::vibrator;
#endif

// ---- 假的 libbinder_ndk ----
struct AIBinder_Class { std::string name; AIBinder_Class_onCreate create; AIBinder_Class_onDestroy destroy; AIBinder_Class_onTransact call; };
struct AIBinder { const AIBinder_Class *c; void *data; std::atomic<int> refs{1}; const AIBinder_Class *as = nullptr; bool vintf = false; };
struct AParcel { std::string b; mutable size_t at = 0; std::vector<AIBinder *> o; };
struct AStatus { int e; };
static std::map<std::string, AIBinder *> services;
static std::atomic<int> lastFlags{0};
static bool noService;
extern "C" {
AIBinder_Class *AIBinder_Class_define(const char *n, AIBinder_Class_onCreate c, AIBinder_Class_onDestroy d, AIBinder_Class_onTransact t) { return new AIBinder_Class{n, c, d, t}; }
AIBinder *AIBinder_new(const AIBinder_Class *c, void *a) { auto b = new AIBinder; b->c = c; b->data = c->create(a); return b; }
void AIBinder_incStrong(AIBinder *b) { b->refs++; }
void AIBinder_decStrong(AIBinder *b) { if (b && --b->refs == 0) b->c->destroy(b->data); }   // 不收内存：弱引用还要看它
bool AIBinder_associateClass(AIBinder *b, const AIBinder_Class *c) { b->as = c; return b->c->name == c->name; }
const AIBinder_Class *AIBinder_getClass(AIBinder *) { return nullptr; }   // 都当成别的进程的
void *AIBinder_getUserData(AIBinder *b) { return b->data; }
bool AIBinder_isRemote(const AIBinder *) { return true; }
binder_status_t AIBinder_prepareTransaction(AIBinder *b, AParcel **p) { if (!b->as) return STATUS_INVALID_OPERATION; *p = new AParcel; return STATUS_OK; }
binder_status_t AIBinder_transact(AIBinder *b, transaction_code_t code, AParcel **in, AParcel **out, binder_flags_t f) {
    lastFlags = f;
    AParcel *i = *in, *o = new AParcel;
    *in = nullptr;
    i->at = 0;
    binder_status_t r = b->c->call(b, code, i, o);
    if (r == STATUS_OK && (o->b.empty() || !memcmp(o->b.data(), "\0\0\0", 4)) && i->at != i->b.size()) { printf("失败 调用 %d 只读了 %zu / %zu 字节\n", code, i->at, i->b.size()); exit(1); }
    delete i;
    o->at = 0;
    *out = o;
    return r;
}
struct AIBinder_Weak { AIBinder *b; };
AIBinder_Weak *AIBinder_Weak_new(AIBinder *b) { return b ? new AIBinder_Weak{b} : nullptr; }
void AIBinder_Weak_delete(AIBinder_Weak *w) { delete w; }
AIBinder *AIBinder_Weak_promote(AIBinder_Weak *w) { if (!w || w->b->refs <= 0) return nullptr; w->b->refs++; return w->b; }
const char *AIBinder_Class_getDescriptor(const AIBinder_Class *c) { return c->name.c_str(); }
void AIBinder_Class_setOnDump(AIBinder_Class *, AIBinder_onDump) {}
void AIBinder_Class_setTransactionCodeToFunctionNameMap(AIBinder_Class *, const char *const *, size_t) {}
binder_status_t AIBinder_dump(AIBinder *, int, const char **, uint32_t) { return STATUS_OK; }
void AParcel_delete(AParcel *p) { delete p; }
int32_t AParcel_getDataPosition(const AParcel *p) { return p->at; }
binder_status_t AParcel_setDataPosition(const AParcel *p, int32_t at) { p->at = at; return STATUS_OK; }
static binder_status_t put4(AParcel *p, const void *v) {
    if (p->at < p->b.size()) p->b.replace(p->at, 4, (const char *)v, 4);
    else p->b.append((const char *)v, 4);
    p->at += 4;
    return STATUS_OK;
}
static binder_status_t get4(const AParcel *p, void *v) { if (p->at + 4 > p->b.size()) return STATUS_NOT_ENOUGH_DATA; memcpy(v, &p->b[p->at], 4); p->at += 4; return STATUS_OK; }
binder_status_t AParcel_writeInt32(AParcel *p, int32_t v) { return put4(p, &v); }
binder_status_t AParcel_writeFloat(AParcel *p, float v) { return put4(p, &v); }
binder_status_t AParcel_writeByte(AParcel *p, int8_t v) { int32_t i = v; return put4(p, &i); }
binder_status_t AParcel_writeBool(AParcel *p, bool v) { int32_t i = v; return put4(p, &i); }
binder_status_t AParcel_readInt32(const AParcel *p, int32_t *v) { return get4(p, v); }
binder_status_t AParcel_readFloat(const AParcel *p, float *v) { return get4(p, v); }
binder_status_t AParcel_readByte(const AParcel *p, int8_t *v) { int32_t i; auto r = get4(p, &i); if (r == STATUS_OK) *v = i; return r; }
binder_status_t AParcel_readBool(const AParcel *p, bool *v) { int32_t i; auto r = get4(p, &i); if (r == STATUS_OK) *v = i; return r; }
binder_status_t AParcel_writeStrongBinder(AParcel *p, AIBinder *b) { p->o.push_back(b); if (b) b->refs++; return AParcel_writeInt32(p, p->o.size() - 1); }
binder_status_t AParcel_readStrongBinder(const AParcel *p, AIBinder **b) { int32_t i; auto r = get4(p, &i); if (r != STATUS_OK) return r; *b = p->o.at(i); if (*b) (*b)->refs++; return r; }
binder_status_t AParcel_writeInt32Array(AParcel *p, const int32_t *v, int32_t n) { AParcel_writeInt32(p, n); for (int i = 0; i < n; i++) put4(p, &v[i]); return STATUS_OK; }
binder_status_t AParcel_readInt32Array(const AParcel *p, void *d, AParcel_int32ArrayAllocator a) {
    int32_t n, *v; auto r = get4(p, &n); if (r != STATUS_OK || !a(d, n, &v)) return STATUS_BAD_VALUE;
    for (int i = 0; i < n; i++) get4(p, &v[i]);
    return r;
}
binder_status_t AParcel_writeFloatArray(AParcel *p, const float *v, int32_t n) { AParcel_writeInt32(p, n); for (int i = 0; i < n; i++) put4(p, &v[i]); return STATUS_OK; }
binder_status_t AParcel_readFloatArray(const AParcel *, void *, AParcel_floatArrayAllocator) { return STATUS_BAD_VALUE; }
binder_status_t AParcel_writeString(AParcel *p, const char *s, int32_t n) { AParcel_writeInt32(p, n); for (int i = 0; i < n; i++) AParcel_writeInt32(p, s[i]); return STATUS_OK; }
binder_status_t AParcel_readString(const AParcel *p, void *d, AParcel_stringAllocator a) {
    int32_t n, c; char *s; auto r = get4(p, &n); if (r != STATUS_OK || !a(d, n + 1, &s)) return STATUS_BAD_VALUE;
    for (int i = 0; i < n; i++) { get4(p, &c); s[i] = c; }
    s[n] = 0;
    return r;
}
binder_status_t AParcel_writeParcelableArray(AParcel *p, const void *d, int32_t n, AParcel_writeParcelableElement w) { AParcel_writeInt32(p, n); for (int i = 0; i < n; i++) w(p, d, i); return STATUS_OK; }
binder_status_t AParcel_readParcelableArray(const AParcel *, void *, AParcel_parcelableArrayAllocator, AParcel_readParcelableElement) { return STATUS_BAD_VALUE; }
AStatus *AStatus_newOk() { return new AStatus{0}; }
AStatus *AStatus_fromExceptionCode(binder_exception_t e) { return new AStatus{e}; }
AStatus *AStatus_fromStatus(binder_status_t s) { return new AStatus{s ? -129 : 0}; }
bool AStatus_isOk(const AStatus *s) { return !s->e; }
binder_exception_t AStatus_getExceptionCode(const AStatus *s) { return s->e; }
void AStatus_delete(AStatus *s) { delete s; }
binder_status_t AParcel_writeStatusHeader(AParcel *p, const AStatus *s) { AParcel_writeInt32(p, s->e); if (s->e) { AParcel_writeInt32(p, -1); AParcel_writeInt32(p, 0); } return STATUS_OK; }
binder_status_t AParcel_readStatusHeader(const AParcel *p, AStatus **s) { int32_t e, x; auto r = get4(p, &e); if (r == STATUS_OK && e) get4(p, &x), get4(p, &x); *s = new AStatus{e}; return r; }
// 只有 vendor 的程序用得到的
__attribute__((visibility("default"))) void AIBinder_markVintfStability(AIBinder *b) { b->vintf = true; }
__attribute__((visibility("default"))) int AServiceManager_addService(AIBinder *b, const char *n) { if (noService) return -1; services[n] = b; return 0; }
static std::atomic<bool> up;
__attribute__((visibility("default"))) void ABinderProcess_joinThreadPool() { up = true; for (;;) pause(); }

// ---- 通道：另一头在我们手里 ----
static int far_ = -1;
static std::atomic<bool> cut;
int vib_open(const char *path, int) {
    if (cut || strcmp(path, "/dev/goldfish_pipe")) return -1;   // 头一个名字没有：安卓 11 那样
    int s[2];
    socketpair(AF_UNIX, SOCK_STREAM, 0, s);
    far_ = s[1];
    return s[0];
}
int vmvib_main(int, char **);
}

static int bad;
#define CHECK(c, what) do { bool ok = (c); bad += !ok; printf("%s%s\n", ok ? "  ok   " : "失败 ", what); } while (0)

/** 收到的话，空格隔开；一直等到 ms 毫秒没有新的 */
static std::string heard(int ms = 60) {
    std::string in, out;
    char b[4096];
    for (pollfd p{far_, POLLIN, 0}; poll(&p, 1, ms) > 0;) { ssize_t n = read(far_, b, sizeof b); if (n <= 0) break; in.append(b, n); }
    if (in.compare(0, 18, std::string("pipe:qemud:vmvib\0", 17) + "0") == 0 || in == std::string("pipe:qemud:vmvib\0", 17)) in.erase(0, 17), out = "[连上] ";
    for (size_t n; in.size() >= 4; in.erase(0, 4 + n)) { n = strtoul(in.substr(0, 4).c_str(), nullptr, 16); out += in.substr(4, n) + " "; }
    return out;
}
static int64_t ms() { timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec * 1000LL + t.tv_nsec / 1000000; }

// ---- 手写的客户端 ----
static AIBinder *vib;
static std::atomic<int> done;
static std::atomic<int64_t> doneAt;
static binder_status_t onDone(AIBinder *, transaction_code_t c, const AParcel *, AParcel *) { if (c == 1) { doneAt = ms(); done++; } return STATUS_OK; }
static AIBinder_Class *cbClass;
static AIBinder *cb() { return AIBinder_new(cbClass, nullptr); }
/** 返回异常编号；ok 时 got 里是回来的数 */
static std::vector<int32_t> got;
static int call(AIBinder *b, int code, std::function<void(AParcel *)> args = nullptr) {
    AParcel *in = new AParcel, *out = nullptr;
    if (args) args(in);
    AIBinder_transact(b, code, &in, &out, 0);
    int32_t v, e = -99;

    AParcel_readInt32(out, &e);
    got.clear();
    while (AParcel_readInt32(out, &v) == STATUS_OK) got.push_back(v);
    delete out;
    return e;
}
static std::string list() { std::string s; for (int v : got) s += std::to_string(v) + " "; return s; }
static int on(int t, bool tell = false) {
    AIBinder *c = tell ? cb() : nullptr;
    int r = call(vib, 3, [&](AParcel *p) { AParcel_writeInt32(p, t); AParcel_writeStrongBinder(p, c); });
    if (c) AIBinder_decStrong(c);
    return r;
}
static int off() { return call(vib, 2); }
static int amp(float f) { return call(vib, 6, [&](AParcel *p) { AParcel_writeFloat(p, f); }); }
static int fx(int e, bool tell = false) {
    AIBinder *c = tell ? cb() : nullptr;
    int r = call(vib, 4, [&](AParcel *p) { AParcel_writeInt32(p, e); AParcel_writeByte(p, 1); AParcel_writeStrongBinder(p, c); });
    if (c) AIBinder_decStrong(c);
    return r;
}
struct Part { int delay, prim; float scale; };
static int mix(std::vector<Part> l, bool tell = false, int extra = 0) {
    AIBinder *c = tell ? cb() : nullptr;
    int r = call(vib, 12, [&](AParcel *p) {
        AParcel_writeInt32(p, l.size());
        for (auto &x : l) {
            AParcel_writeInt32(p, 1); AParcel_writeInt32(p, 16 + 4 * extra);
            AParcel_writeInt32(p, x.delay); AParcel_writeInt32(p, x.prim); AParcel_writeFloat(p, x.scale);
            for (int i = 0; i < extra; i++) AParcel_writeInt32(p, 77);
        }
        AParcel_writeStrongBinder(p, c);
    });
    if (c) AIBinder_decStrong(c);
    return r;
}
static bool waitDone(int n, int t) { for (int64_t end = ms() + t; done < n && ms() < end;) usleep(500); return done == n; }

#ifdef AIDL
struct Cb : gen::BnVibratorCallback { std::atomic<int> n{0}; ndk::ScopedAStatus onComplete() override { n++; return ndk::ScopedAStatus::ok(); } };
static void generated() {
    puts("官方 aidl 生成的客户端：");
    auto m = gen::IVibratorManager::fromBinder(ndk::SpAIBinder(services["android.hardware.vibrator.IVibratorManager/default"]));
    int32_t c = -1, v = 0;
    std::vector<int32_t> ids;
    CHECK(m && m->getCapabilities(&c).isOk() && c == 0 && m->getVibratorIds(&ids).isOk() && ids == std::vector<int32_t>{1} && m->cancelSynced().isOk(), "振动管理");
    std::shared_ptr<gen::IVibrator> b, none;
    CHECK(m->getVibrator(1, &b).isOk() && b && m->getVibrator(2, &none).getExceptionCode() == EX_ILLEGAL_ARGUMENT, "拿到马达");
    std::string h;
    CHECK(b->getInterfaceVersion(&v).isOk() && v == gen::IVibrator::version && b->getInterfaceHash(&h).isOk() && h == gen::IVibrator::hash, "接口的版本、校验值");
    using B = gen::IVibrator;
    CHECK(b->getCapabilities(&c).isOk() && c == (B::CAP_ON_CALLBACK | B::CAP_PERFORM_CALLBACK | B::CAP_AMPLITUDE_CONTROL | B::CAP_COMPOSE_EFFECTS), "能力位");
    std::vector<gen::Effect> e;
    std::vector<gen::CompositePrimitive> p;
    using E = gen::Effect;
    using P = gen::CompositePrimitive;
    CHECK(b->getSupportedEffects(&e).isOk() && e == (std::vector<E>{E::CLICK, E::DOUBLE_CLICK, E::TICK, E::HEAVY_CLICK}), "支持的效果");
    CHECK(b->getSupportedPrimitives(&p).isOk() && p == (std::vector<P>{P::NOOP, P::CLICK, P::QUICK_RISE, P::LIGHT_TICK}), "支持的触感");
    CHECK(b->getPrimitiveDuration(P::QUICK_RISE, &v).isOk() && v == 150 && b->getPrimitiveDuration(P::SPIN, &v).getExceptionCode() == EX_UNSUPPORTED_OPERATION, "触感多长");
    float f;
    CHECK(b->getQFactor(&f).getExceptionCode() == EX_UNSUPPORTED_OPERATION && b->setExternalControl(true).getExceptionCode() == EX_UNSUPPORTED_OPERATION &&
              b->composePwle({}, nullptr).getExceptionCode() == EX_UNSUPPORTED_OPERATION, "没报的能力照实说不支持");
    heard();
    auto k = ndk::SharedRefBase::make<Cb>();
    b->setAmplitude(1.0f);
    b->on(40, k);
    b->setAmplitude(0.5f);
    CHECK(heard(80) == "on:40:128 " && k->n == 1, "on、setAmplitude 和回调");
    b->perform(E::TICK, gen::EffectStrength::STRONG, k, &v);
    CHECK(v == 20 && heard(80) == "fx:2:20 " && k->n == 2, "perform");
    gen::CompositeEffect x, y;
    x.primitive = P::CLICK, x.scale = 1;
    y.primitive = P::LIGHT_TICK, y.scale = 0.25f, y.delayMs = 30;
    CHECK(b->compose({x, y}, k).isOk() && heard(100) == "mix:0,1,100;30,7,25; " && k->n == 3, "compose");
    b->on(5000, k);
    b->off();
    CHECK(heard() == "on:5000:128 off:0 " && k->n == 3, "on 之后马上 off");
}
#endif

static void *service(void *a) { char **v = (char **)a; vmvib_main(!v[2] ? 2 : !v[3] ? 3 : 4, v); return nullptr; }

/** 厂商系统说一下的样子（PerformOplusPrebakedStep）：强度 0–2400，紧接着编号；返回什么它不看 */
static int wave(int id, int strength, bool tell = false) { amp(strength / 2400.f + 1); return fx(id, tell); }

/** 厂商的波形。each = 这台手机会什么 */
static int maker(const char *kind) {
    static char name[] = "vmvib", all[] = "1,27,1:12.7:5", few[] = "1,27", none[] = "0,0",
        table[] = "1:35.2:45.3:110.7:30.13:30.105:66.133:1140.199:2400.1023:36.5000:20.9:x";
    static char *argv[] = {name, *kind == 'a' ? all : *kind == 'f' ? few : none, table, nullptr};
    printf("厂商的波形，手机的马达 %s：\n", argv[1]);
    pthread_t t;
    pthread_create(&t, nullptr, service, argv);
    while (!up) usleep(1000);
    vib = services["android.hardware.vibrator.IVibrator/default"];
    cbClass = AIBinder_Class_define("android.hardware.vibrator.IVibratorCallback", [](void *a) { return a; }, [](void *) {}, onDone);
    usleep(20000);
    heard();
    CHECK(call(vib, 1) == 0 && (got[0] & 4), "总是报能调强弱：不报的话厂商不说强度");
    if (*kind == 'n') {
        CHECK(!wave(2, 2000) && got[0] == 45 && heard() == "rom:2;on:45:255 ", "什么也不会的马达：照时长振，强弱不管");
        off();
        CHECK(amp(0.5f) == 0 && fx(0) == EX_UNSUPPORTED_OPERATION && heard() == "", "标准的那些照旧");
        return bad != 0;
    }
    if (*kind == 'f') {
        CHECK(!wave(2, 2000) && heard() == "rom:2;fx:0:20 ", "只会效果的马达：短的是点按");
        CHECK(!wave(7, 2000) && heard() == "rom:7;fx:2:20 ", "很短的是轻点");
        CHECK(!wave(1, 2000) && heard() == "rom:1;fx:0:20 ", "1 号就是系统替安卓的点按换上的：换回点按");
        return bad != 0;
    }
    int64_t a = ms();
    CHECK(!wave(2, 2000, true) && got[0] == 45 && waitDone(1, 300) && doneAt - a >= 45 && doneAt - a < 80, "点按：时长照表，按时回话");
    CHECK(off() == 0 && heard() == "rom:2;mix:0,1,84; ", "换成基本触感，带着强度；它自己到点叫的 off 不用说");
    CHECK(!wave(7, 1200) && !wave(1023, 2400) && heard() == "rom:7;mix:0,7,50; rom:1023;mix:0,1,100; ", "30 毫秒以内是轻点，再长是点按");
    usleep(40000);
    CHECK(!wave(3, 2400) && got[0] == 110 && heard() == "rom:3;on:110:255 ", "长一点的照时长振");
    CHECK(!wave(105, 1200) && heard() == "rom:105;mix:0,1,50; ", "拖动条的一格：点一下，不是嗡 66 毫秒");
    usleep(80000);
    // 编号和安卓的重着：前面没有那一句的就是安卓的
    CHECK(!fx(2) && got[0] == 20 && heard() == "fx:2:20 ", "没说强度的是安卓的效果 2，不是厂商的 2 号");
    CHECK(amp(10000) == 0 && amp(10001) == 0 && !fx(2) && heard() == "fx:2:20 ", "触感的风格：收下，不管");
    amp(1.5f); usleep(330000);
    CHECK(!fx(2) && heard() == "fx:2:20 ", "很久以前的强度不算");
    amp(1.5f); on(30); amp(1);
    CHECK(heard() == "on:30:255 " && !fx(2) && heard() == "fx:2:20 ", "中间隔了别的也不算");
    usleep(60000);
    CHECK(!wave(2, 0) && heard() == "rom:2;mix:0,1,1; ", "强度 0（渐强的开头）也是厂商的，不会当成安卓的效果 2");
    CHECK(amp(0) == EX_ILLEGAL_ARGUMENT && amp(-1) == EX_ILLEGAL_ARGUMENT, "乱给的数");
    done = 0;
    CHECK(wave(500, 2000, true) == EX_UNSUPPORTED_OPERATION && wave(1024, 2000) == EX_UNSUPPORTED_OPERATION && wave(-3, 2000) == EX_UNSUPPORTED_OPERATION &&
              heard() == "odd:500 odd:1024 odd:-3 ", "表里没有的：不振，说出编号");
    CHECK(done == 0, "也不回话");
    // 振着的时候来新的一下：说的强度是新的那一下的
    wave(3, 2400); usleep(20000); wave(3, 1200);
    CHECK(heard() == "rom:3;on:110:255 rom:3;on:110:128 ", "叠着来：强度不会算到前一下头上");
    usleep(120000);
    // 铃声、通知：分段，渐强，停
    done = 0;
    wave(199, 1200, true); usleep(100000); amp(1); usleep(30000); amp(1.75f);
    std::string s = heard(1100);
    // 最后一段是按真的时间算还剩多少：机器忙时会少几毫秒
    int left = 0, end = 0;
    CHECK(sscanf(s.c_str(), "rom:199;on:500:128 amp:1 amp:192 rom:+199;on:500:192 rom:+199;on:%d:192 %n", &left, &end) == 1 && end == (int)s.size() && left > 370 && left <= 400, s.c_str());
    CHECK(waitDone(1, 600), "振完一整个才回话");
    usleep(100000);
    CHECK(heard(1100) == "", "完了就没有下一段");
    wave(199, 2400); usleep(1200000); off();
    s = heard(1100);
    int ran = 0;
    CHECK(sscanf(s.c_str(), "rom:199;on:500:255 rom:+199;on:500:255 off:%d", &ran) == 1 && ran >= 190 && ran < 260, "停：从这一段开始数振了多久，后面不再有");
    on(40, true); amp(1);
    CHECK(heard() == "on:40:255 ", "平常的 on 照旧");
    return bad != 0;
}

/** 厂商自己读波形文件：真的目录、真的 inotify。kind = 这台手机会什么，dir = 一个空目录 */
static int files(const std::string &kind, const char *dir) {
    static char name[] = "vmvib", all[] = "1,27,1:12.7:5", few[] = "1,27", none[] = "1,0", none0[] = "0,0", dash[] = "-";
    static char *argv[] = {name, kind == "all" ? all : kind == "few" ? few : kind == "none" ? none : none0, dash, strdup(dir), nullptr};
    printf("厂商读波形文件，手机的马达 %s：\n", argv[1]);
    bool gone = kind == "gone";
    auto at = [&](const std::string &n) { return std::string(dir) + "/" + n + ".he"; };
    // 和系统里 Java 打开的一样：打开是成的，读不了
    auto open1 = [&](const std::string &n) { int f = open(at(n).c_str(), O_RDONLY | O_CLOEXEC); char c; bool dir = f >= 0 && read(f, &c, 1) < 0; close(f); return dir; };
    if (!gone) for (const char *n : {"10_back", "A_simple_password", "D_click", "LongPress", "2_long", "belonging", "E_scroll", "x1", "x2", "x3", "x4", "x5", "vm_try"}) mkdir(at(n).c_str(), 0755);
    pthread_t t;
    pthread_create(&t, nullptr, service, argv);
    while (!up) usleep(1000);
    vib = services["android.hardware.vibrator.IVibrator/default"];
    cbClass = AIBinder_Class_define("android.hardware.vibrator.IVibratorCallback", [](void *a) { return a; }, [](void *) {}, onDone);
    usleep(20000);
    std::string s = heard();
    if (gone) {
        CHECK(s == "[连上] own:;0;no:No such file or directory ", s.c_str());
        CHECK(fx(0) == EX_UNSUPPORTED_OPERATION && !on(20) && heard() == "on:20:255 ", "没有这个目录：平常那条路照旧");
        return bad != 0;
    }
    CHECK(s == "[连上] own:;0;on ", s.c_str());
    CHECK(call(vib, 1) == 0 && (kind == "bare" || (got[0] & 4)), "能力照旧");
    auto one = [&](const char *n, const char *want) { usleep(70000); bool opened = open1(n); s = heard(); CHECK(opened && s == want, s.c_str()); };
    if (kind == "few") {
        one("10_back", "own:10_back;1;fx:0:20 ");
        one("LongPress", "own:LongPress;1;fx:5:30 ");
        one("2_long", "own:2_long;1;fx:5:30 ");
        one("belonging", "own:belonging;1;fx:0:20 ");
        one("E_scroll", "own:E_scroll;1;fx:2:20 ");
        return bad != 0;
    }
    if (kind != "all") {
        one("D_click", kind == "none" ? "own:D_click;1;on:20:160 " : "own:D_click;1;on:20:255 ");
        one("2_long", "own:2_long;1;on:35:255 ");
        return bad != 0;
    }
    one("10_back", "own:10_back;1;mix:0,1,60; ");
    one("A_simple_password", "own:A_simple_password;1;mix:0,1,60; ");
    one("LongPress", "own:LongPress;1;mix:0,1,100; ");
    one("E_scroll", "own:E_scroll;1;mix:0,7,60; ");
    usleep(70000);
    struct stat st;
    CHECK(!stat(at("10_back").c_str(), &st) && !access(at("10_back").c_str(), R_OK) && open(dir, O_RDONLY) >= 0 && heard() == "", "只是看看有没有、列目录：不算");
    CHECK(!open1("nothere") && heard() == "", "没有的名字：不知道，也不振");
    mkdir(at("late").c_str(), 0755);
    CHECK(open1("late") && heard() == "own:late;1;mix:0,1,60; ", "开着机添进来的也认");
    mkdir((std::string(dir) + "/坏 名;字.he").c_str(), 0755);
    usleep(70000);
    CHECK(open1("坏 名;字") && heard() == "", "名字里有别的字：不理");

    usleep(70000);
    for (int i = 0; i < 6; i++) { open1("D_click"); usleep(12000); }
    s = heard();
    int n = 0, m = 0, k = 0;
    for (size_t p = 0; (p = s.find("own:D_click;", p)) != std::string::npos; p++, m++) n += atoi(s.c_str() + p + 12);
    CHECK(m >= 2 && m <= 3 && n <= 6, "连着来：隔开了才振");
    usleep(70000); open1("D_click"); s = heard();
    CHECK(sscanf(s.c_str(), "own:D_click;%d;mix:0,1,60;", &k) == 1 && n + k == 7, "没振的次数记在后一句里，一次也不少");

    puts("  试震动：");
    usleep(70000); open1("vm_try");
    CHECK(heard() == "own:vm_try;0;mix:0,1,60; ", "照样振，不算进次数");
    open1("D_click"); open1("vm_try"); usleep(70000); open1("vm_try"); s = heard();
    CHECK(s == "own:D_click;1;no:busy own:vm_try;0;mix:0,1,60; " || s == "own:D_click;1;mix:0,1,60; own:vm_try;0;mix:0,1,60; ", s.c_str());

    puts("  和平常那条路撞在一起：");
    usleep(150000);
    on(200, true); usleep(20000); open1("10_back");
    CHECK(heard() == "on:200:255 own:10_back;1;no:busy ", "正在振别的：不打断");
    usleep(250000);
    fx(0); usleep(30000); open1("10_back");
    CHECK(heard() == "fx:0:20 own:10_back;1;no:busy ", "同一下系统已经振过：不再来一下");
    usleep(150000);
    done = 0;
    open1("10_back"); usleep(15000); fx(0, true);
    CHECK(waitDone(1, 300) && heard() == "own:10_back;1;mix:0,1,60; ", "倒过来：不多振一下，回话照给");
    usleep(100000);
    open1("10_back"); usleep(15000); amp(1); on(20, true); amp(0.3f); off();
    CHECK(heard() == "own:10_back;1;mix:0,1,60; ", "on、强弱、off 也一样，不会切掉刚才那一下");
    usleep(100000);
    open1("10_back"); usleep(15000); on(400); amp(1);
    CHECK(heard() == "own:10_back;1;mix:0,1,60; on:400:255 ", "长的是别的事：照振");
    off(); heard(); usleep(100000);
    fx(0);
    CHECK(heard() == "fx:0:20 ", "没有撞上的照旧");
    // on 压着等强弱的 8 毫秒里打开了一个文件：on 照样和强弱并成一句。上一下是最强，这一下要很轻
    for (int i = 0; i < 5; i++) {
        usleep(100000);
        on(30); amp(1); heard(); usleep(100000);
        on(200); usleep(1500); open1("D_click"); usleep(1500); amp(0.1f); s = heard();
        off(); heard();
        if (s.find("on:") != std::string::npos && s.find("amp:") == std::string::npos) break;   // 机器太忙时这几毫秒会被拖长，再来
    }
    CHECK(s == "own:D_click;1;no:busy on:200:26 ", s.c_str());
    usleep(100000);
    amp(1); on(200); usleep(1500); open1("D_click"); s = heard();
    CHECK(s == "own:D_click;1;no:busy on:200:255 " || s == "on:200:255 own:D_click;1;no:busy ", "没有人说强弱：on 等够了照样出去，一句不少");
    off(); heard();

    puts("  翻目录：");
    usleep(250000);
    for (const char *x : {"x1", "x2", "x3", "x4", "x5", "10_back", "D_click"}) open1(x);
    CHECK(heard() == "own:x1;1;mix:0,1,60; own:x4;3;no:scan ", "一下打开一串的：头一下以后都不振");
    usleep(100000); open1("10_back");
    CHECK(heard() == "", "安静一会儿");
    usleep(500000);
    open1("10_back");
    CHECK(heard() == "own:10_back;5;mix:0,1,60; ", "过了又认，次数一起说");
    // 翻完接着输密码：安静的时间不会被一下一下地往后推
    usleep(250000);
    for (const char *x : {"x1", "x2", "x3", "x4", "x5"}) open1(x);
    heard();
    int buzz = 0;
    for (int i = 0; i < 6; i++) { usleep(250000); open1("A_simple_password"); buzz += heard(20).find("mix:") != std::string::npos; }
    CHECK(buzz >= 4, "接着按的：顶多头一两下不振");
    // 翻得慢、翻得久的：一直在翻就一直不振
    usleep(700000);
    for (int i = 0; i < 12; i++) for (const char *x : {"x1", "x2", "x3", "x4", "x5"}) { open1(x); usleep(15000); }
    s = heard();
    n = 0;
    for (size_t p = 0; (p = s.find("mix:", p)) != std::string::npos; p++) n++;
    CHECK(n >= 1 && n <= 2 && s.find("no:scan") != std::string::npos, s.c_str());
    return bad != 0;
}

int main(int argc, char **argv_) {
    setvbuf(stdout, nullptr, _IOLBF, 0);
    if (argc > 2) return files(argv_[1], argv_[2]);
    if (argc > 1) return maker(argv_[1]);
    char caps[] = "1,27,1:12.4:150.7:5.9:5.3:x", name[] = "vmvib";
    static char *argv[] = {name, caps, nullptr};
    noService = true;
    CHECK(vmvib_main(2, argv) == 1, "注册不上就退出（init 换回样品）");
    noService = false;
    pthread_t t;
    pthread_create(&t, nullptr, service, argv);
    while (!up) usleep(1000);
    vib = services["android.hardware.vibrator.IVibrator/default"];
    CHECK(vib && vib->vintf && services["android.hardware.vibrator.IVibratorManager/default"], "两个服务都注册了");
    cbClass = AIBinder_Class_define("android.hardware.vibrator.IVibratorCallback", [](void *a) { return a; }, [](void *) {}, onDone);
    usleep(20000);
    CHECK(heard() == "[连上] ", "一起来就连上 App");

    puts("能力：");
    CHECK(call(vib, 1) == 0 && got[0] == (1 | 2 | 4 | 32), "能力位");
    CHECK(call(vib, 5) == 0 && list() == "4 0 1 2 5 ", "效果：只有手机会的四个");
    CHECK(call(vib, 10) == 0 && list() == "4 0 1 4 7 ", "触感：写错的几个不算");
    CHECK(call(vib, 9) == 0 && got[0] == 48, "一次最多拼几个");
    CHECK(fx(3) == EX_UNSUPPORTED_OPERATION && mix({{0, 2, 1}}) == EX_UNSUPPORTED_OPERATION && mix({{0, 40, 1}}) == EX_UNSUPPORTED_OPERATION, "不会的照实说");
    CHECK(amp(0) == EX_ILLEGAL_ARGUMENT && amp(1.5f) == EX_ILLEGAL_ARGUMENT && mix({{0, 1, 2}}) == EX_ILLEGAL_ARGUMENT && mix({{5000, 1, 1}}) == EX_ILLEGAL_ARGUMENT, "乱给的数");
    CHECK(mix(std::vector<Part>(49, Part{0, 1, 1})) == EX_ILLEGAL_ARGUMENT, "太长的一串");
    CHECK(heard() == "", "没做成的一句都不说");

    puts("时序：");
    int64_t a = ms();
    on(80, true);
    CHECK(waitDone(1, 500) && doneAt - a >= 80 && doneAt - a < 110, "振完按时回话");
    CHECK((lastFlags & (FLAG_ONEWAY | 0x10000000)) == (FLAG_ONEWAY | 0x10000000), "回话不等对方，带着 vendor 的记号");
    CHECK(off() == 0 && heard() == "on:80:255 ", "自己振完了：再 off 不用说");
    on(300, true); off();
    std::string both = heard();
    int buzzed = -1, tail = 0;
    CHECK(sscanf(both.c_str(), "on:300:255 off:%d %n", &buzzed, &tail) == 1 && tail == (int)both.size() && buzzed >= 0 && buzzed < 30, "on 之后马上 off：两句都在");
    usleep(320000);
    CHECK(done == 1, "停掉的不回话");
    on(200, true); usleep(30000); on(40, true);
    CHECK(waitDone(2, 500) && heard() == "on:200:255 on:40:255 ", "叠着来：后一下顶掉前一下，只回一次");
    usleep(200000);
    CHECK(done == 2, "前一下的时间到了也不多回");
    on(200); usleep(50000); off();
    std::string s = heard();
    int ran = 0;
    CHECK(sscanf(s.c_str(), "on:200:255 off:%d", &ran) == 1 && ran >= 50 && ran < 90, "停的时候说振了多久");
    fx(1, true);
    CHECK(got.size() == 1 && got[0] == 140 && waitDone(3, 400) && heard() == "fx:1:140 ", "效果");
    CHECK(mix({{0, 1, 0.5f}, {20, 0, 0}, {0, 7, 1}}, true, 2) == 0 && waitDone(4, 300) && heard() == "mix:0,1,50;20,0,0;0,7,100; ", "基本触感（带着以后版本多出来的项）");
    amp(0.2f);
    CHECK(heard() == "", "没在振时调强弱先记着");
    on(50); amp(0.2f); amp(1);
    CHECK(heard(80) == "on:50:51 amp:255 ", "下一次就用它；一样的不重复说");
    amp(1); on(20); amp(0.2f);
    CHECK(heard(80) == "on:20:51 ", "安卓先 on 再说强弱：并成一句，短的触感不会用上一下的强弱");
    on(20); off(); amp(1);
    CHECK(heard(80) == "on:20:51 off:0 ", "off 不等强弱");
    on(60); usleep(25000); amp(0.2f);
    CHECK(heard(80) == "on:60:255 amp:51 ", "强弱来晚了：先振着，再改");
    amp(1); on(500); usleep(20000); on(0);
    s = heard(80);
    CHECK(s.compare(0, 15, "on:500:255 off:") == 0, "振着时说振 0 毫秒：当停");
    for (int i = 0; i < 5; i++) { on(15); usleep(20000); off(); }
    CHECK(heard() == "on:15:255 on:15:255 on:15:255 on:15:255 on:15:255 ", "拆成一段段的波形，每段都在");

    puts("断线：");
    close(far_);
    on(30);
    usleep(20000);  // 等它换好新的一条
    s = heard();
    CHECK(s == "[连上] on:30:255 ", "断了马上重连，这一句不丢");
    cut = true;
    close(far_);
    a = ms();
    for (int i = 0; i < 200; i++) { on(30); off(); }
    CHECK(ms() - a < 200, "连不上时不堵着系统");
    cut = false;
    usleep(1050000);
    on(30); usleep(20000);
    s = heard();
    CHECK(s == "[连上] on:30:255 ", "又能连了：只说新的，攒着的旧话不补");

    // App 不收：把 socket 塞满，写的那个线程会停在 write 里
    int before = 0;
    a = ms();
    for (; before < 20000; before++) on(1000);
    CHECK(ms() - a < 2000, "App 卡住时照样马上回系统");
    usleep(200000);
    off();
    s = heard(300);
    CHECK(s.size() > 6 && s.find("off:") != std::string::npos && s.rfind("on:") < s.rfind("off:"), "通了以后最后一句是停");
#ifdef AIDL
    generated();
#endif
    puts(bad ? "没全过" : "全部通过");
    return bad != 0;
}
