// vmgk.c 的离线测试，见 tee-test.sh。libbinder_ndk 是假的（同一个进程直接调过去）。带 -DAIDL 时用官方 aidl 工具生成的客户端说
#include <android/binder_ibinder.h>
#include <android/binder_parcel.h>
#include <android/binder_status.h>
#include <errno.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <atomic>
#include <map>
#include <string>
#include <vector>
extern "C" int EVP_PBE_scrypt(const char *, size_t, const uint8_t *, size_t, uint64_t, uint64_t, uint64_t, uint64_t, uint8_t *, size_t);
#ifdef AIDL
#include <aidl/android/hardware/gatekeeper/IGatekeeper.h>
namespace gk = aidl::android::hardware::gatekeeper;
#endif
struct AIBinder_Class { std::string name; AIBinder_Class_onCreate create; AIBinder_Class_onDestroy destroy; AIBinder_Class_onTransact call; };
struct AIBinder { const AIBinder_Class *c; void *data; const AIBinder_Class *as = nullptr; bool vintf = false; };
struct AParcel { std::string b; mutable size_t at = 0; };
struct AStatus { int e, s; };
static std::map<std::string, AIBinder *> services;
static std::atomic<bool> up;
extern "C" {
uint64_t vm_now = 1000;
AIBinder_Class *AIBinder_Class_define(const char *n, AIBinder_Class_onCreate c, AIBinder_Class_onDestroy d, AIBinder_Class_onTransact t) { return new AIBinder_Class{n, c, d, t}; }
AIBinder *AIBinder_new(const AIBinder_Class *c, void *a) { return new AIBinder{c, c->create(a)}; }
void AIBinder_incStrong(AIBinder *) {}
void AIBinder_decStrong(AIBinder *) {}
bool AIBinder_associateClass(AIBinder *b, const AIBinder_Class *c) { b->as = c; return b->c->name == c->name; }
const AIBinder_Class *AIBinder_getClass(AIBinder *) { return nullptr; }
void *AIBinder_getUserData(AIBinder *b) { return b->data; }
bool AIBinder_isRemote(const AIBinder *) { return true; }
const char *AIBinder_Class_getDescriptor(const AIBinder_Class *c) { return c->name.c_str(); }
void AIBinder_Class_setOnDump(AIBinder_Class *, AIBinder_onDump) {}
void AIBinder_Class_setTransactionCodeToFunctionNameMap(AIBinder_Class *, const char *const *, size_t) {}
binder_status_t AIBinder_dump(AIBinder *, int, const char **, uint32_t) { return STATUS_OK; }
struct AIBinder_Weak { AIBinder *b; };
AIBinder_Weak *AIBinder_Weak_new(AIBinder *b) { return b ? new AIBinder_Weak{b} : nullptr; }
void AIBinder_Weak_delete(AIBinder_Weak *w) { delete w; }
AIBinder *AIBinder_Weak_promote(AIBinder_Weak *w) { return w ? w->b : nullptr; }
binder_status_t AIBinder_prepareTransaction(AIBinder *, AParcel **p) { *p = new AParcel; return STATUS_OK; }
binder_status_t AIBinder_transact(AIBinder *b, transaction_code_t code, AParcel **in, AParcel **out, binder_flags_t) {
    AParcel *i = *in, *o = new AParcel;
    *in = nullptr;
    i->at = 0;
    binder_status_t r = b->c->call(b, code, i, o);
    if (r == STATUS_OK && i->at != i->b.size()) { printf("失败 调用 %d 只读了 %zu / %zu 字节\n", code, i->at, i->b.size()); exit(1); }
    delete i;
    o->at = 0;
    *out = o;
    return r;
}
void AParcel_delete(AParcel *p) { delete p; }
int32_t AParcel_getDataPosition(const AParcel *p) { return p->at; }
binder_status_t AParcel_setDataPosition(const AParcel *p, int32_t at) { p->at = at; return STATUS_OK; }
static binder_status_t put(AParcel *p, const void *v, size_t n) {
    size_t pad = (n + 3) / 4 * 4;
    if (p->at + pad > p->b.size()) p->b.resize(p->at + pad);
    memcpy(&p->b[p->at], v, n);
    p->at += pad;
    return STATUS_OK;
}
static binder_status_t get(const AParcel *p, void *v, size_t n) { size_t pad = (n + 3) / 4 * 4; if (p->at + pad > p->b.size()) return STATUS_NOT_ENOUGH_DATA; memcpy(v, &p->b[p->at], n); p->at += pad; return STATUS_OK; }
binder_status_t AParcel_writeInt32(AParcel *p, int32_t v) { return put(p, &v, 4); }
binder_status_t AParcel_writeInt64(AParcel *p, int64_t v) { return put(p, &v, 8); }
binder_status_t AParcel_readInt32(const AParcel *p, int32_t *v) { return get(p, v, 4); }
binder_status_t AParcel_readInt64(const AParcel *p, int64_t *v) { return get(p, v, 8); }
binder_status_t AParcel_writeByteArray(AParcel *p, const int8_t *v, int32_t n) { AParcel_writeInt32(p, v ? n : -1); return n > 0 ? put(p, v, n) : STATUS_OK; }
binder_status_t AParcel_readByteArray(const AParcel *p, void *d, AParcel_byteArrayAllocator a) {
    int32_t n; int8_t *v = nullptr; auto r = get(p, &n, 4);
    if (r != STATUS_OK || !a(d, n, &v)) return STATUS_UNEXPECTED_NULL;
    return n > 0 ? get(p, v, n) : STATUS_OK;
}
binder_status_t AParcel_writeString(AParcel *p, const char *s, int32_t n) { AParcel_writeInt32(p, n); std::string w; for (int i = 0; i <= n; i++) { w += i < n ? s[i] : 0; w += '\0'; } return put(p, w.data(), w.size()); }
binder_status_t AParcel_readString(const AParcel *p, void *d, AParcel_stringAllocator a) {
    int32_t n; char *s; auto r = get(p, &n, 4); if (r != STATUS_OK || !a(d, n + 1, &s)) return STATUS_BAD_VALUE;
    std::string w((n + 1) * 2, 0); r = get(p, &w[0], w.size());
    for (int i = 0; i <= n; i++) s[i] = w[i * 2];
    return r;
}
binder_status_t AParcel_writeStrongBinder(AParcel *, AIBinder *) { return STATUS_BAD_VALUE; }
binder_status_t AParcel_readStrongBinder(const AParcel *, AIBinder **) { return STATUS_BAD_VALUE; }
AStatus *AStatus_newOk() { return new AStatus{0, 0}; }
AStatus *AStatus_fromStatus(binder_status_t s) { return new AStatus{s ? -129 : 0, s}; }
AStatus *AStatus_fromServiceSpecificError(int32_t s) { return new AStatus{-8, s}; }
bool AStatus_isOk(const AStatus *s) { return !s->e; }
binder_exception_t AStatus_getExceptionCode(const AStatus *s) { return s->e; }
int32_t AStatus_getServiceSpecificError(const AStatus *s) { return s->s; }
void AStatus_delete(AStatus *s) { delete s; }
binder_status_t AParcel_writeStatusHeader(AParcel *p, const AStatus *s) { AParcel_writeInt32(p, s->e); if (s->e) { AParcel_writeInt32(p, -1); AParcel_writeInt32(p, 0); AParcel_writeInt32(p, s->s); } return STATUS_OK; }
binder_status_t AParcel_readStatusHeader(const AParcel *p, AStatus **s) { int32_t e, x, v = 0; auto r = get(p, &e, 4); if (r == STATUS_OK && e) get(p, &x, 4), get(p, &x, 4), get(p, &v, 4); *s = new AStatus{e, v}; return r; }
__attribute__((visibility("default"))) void AIBinder_markVintfStability(AIBinder *b) { b->vintf = true; }
__attribute__((visibility("default"))) int AServiceManager_addService(AIBinder *b, const char *n) { services[n] = b; return 0; }
__attribute__((visibility("default"))) void ABinderProcess_joinThreadPool() { up = true; for (;;) pause(); }
int vmgk_main(void);
}
static int bad;
#define CHECK(c, ...) do { bool ok_ = (c); bad += !ok_; printf("%s", ok_ ? "  ok   " : "失败 "); printf(__VA_ARGS__); puts(""); } while (0)

using Bytes = std::vector<uint8_t>;
static AIBinder *svc;
struct Ans { int code = -99; int wait = 0; int64_t sid = 0; Bytes h; int64_t challenge = 0, when = 0; Bytes mac; int type = 0; };
static Bytes B(const char *s) { return Bytes(s, s + strlen(s)); }
#ifdef AIDL
static std::shared_ptr<gk::IGatekeeper> api;
static Ans enroll(int uid, Bytes h, Bytes cur, Bytes neu) { gk::GatekeeperEnrollResponse r; auto s = api->enroll(uid, h, cur, neu, &r); Ans a; if (!s.isOk()) { a.code = s.getServiceSpecificError(); return a; } a.code = r.statusCode; a.wait = r.timeoutMs; a.sid = r.secureUserId; a.h = r.data; return a; }
static Ans verify(int uid, Bytes h, Bytes p, int64_t ch = 0) { gk::GatekeeperVerifyResponse r; auto s = api->verify(uid, ch, h, p, &r); Ans a; if (!s.isOk()) { a.code = s.getServiceSpecificError(); return a; } a.code = r.statusCode; a.wait = r.timeoutMs; auto &t = r.hardwareAuthToken; a.sid = t.userId; a.challenge = t.challenge; a.type = (int)t.authenticatorType; a.when = t.timestamp.milliSeconds; a.mac = t.mac; return a; }
static void forget(int uid) { uid < 0 ? api->deleteAllUsers() : api->deleteUser(uid); }
#else
static AParcel *call(int code, AParcel *p) { AParcel *o; if (AIBinder_transact(svc, code, &p, &o, 0) != STATUS_OK) { printf("失败 调用 %d\n", code); exit(1); } return o; }
static void wr(AParcel *p, const Bytes &b) { AParcel_writeByteArray(p, (const int8_t *)(b.empty() ? (const uint8_t *)"" : b.data()), b.size()); }
static Bytes rd(AParcel *p) { int32_t n = 0; get(p, &n, 4); Bytes b(n); if (n) get(p, b.data(), n); return b; }
static int i4(AParcel *p) { int32_t v = -98; get(p, &v, 4); return v; }
static int64_t i8(AParcel *p) { int64_t v = -98; get(p, &v, 8); return v; }
static bool ok(AParcel *o, Ans &a) { if (!i4(o)) return true; i4(o), i4(o), a.code = i4(o); return false; }
static Ans enroll(int uid, Bytes h, Bytes cur, Bytes neu) { auto p = new AParcel; AParcel_writeInt32(p, uid); wr(p, h), wr(p, cur), wr(p, neu); auto o = call(3, p); Ans a; if (ok(o, a)) { i4(o), i4(o), a.code = i4(o), a.wait = i4(o), a.sid = i8(o), a.h = rd(o); } return a; }
static Ans verify(int uid, Bytes h, Bytes pw, int64_t ch = 0) { auto p = new AParcel; AParcel_writeInt32(p, uid), AParcel_writeInt64(p, ch); wr(p, h), wr(p, pw); auto o = call(4, p); Ans a; if (ok(o, a)) { i4(o), i4(o), a.code = i4(o), a.wait = i4(o); i4(o), i4(o), a.challenge = i8(o), a.sid = i8(o), i8(o), a.type = i4(o), i4(o), i4(o), a.when = i8(o), a.mac = rd(o); } return a; }
static void forget(int uid) { auto p = new AParcel; if (uid >= 0) AParcel_writeInt32(p, uid); call(uid < 0 ? 1 : 2, p); }
#endif
static void *service(void *) { exit(vmgk_main()); }
extern "C" void vmgk_restart(int lose_file);
static void wait(int ms) { vm_now += ms; }

int main() {
    pthread_t t;
    pthread_create(&t, nullptr, service, nullptr);
    for (int i = 0; !up && i < 3000; i++) usleep(1000);
    svc = services["android.hardware.gatekeeper.IGatekeeper/default"];
    CHECK(svc && svc->vintf, "登记上了");
    if (!svc) return 1;
#ifdef AIDL
    puts("  （官方 aidl 工具生成的客户端）");
    api = gk::IGatekeeper::fromBinder(ndk::SpAIBinder(svc));
    int ver = 0; std::string hash;
    api->getInterfaceVersion(&ver), api->getInterfaceHash(&hash);
    CHECK(ver == 1 && hash == gk::IGatekeeper::hash, "接口版本和哈希");
#endif
    Ans a = enroll(0, {}, {}, B("1234"));
    CHECK(a.code == 0 && a.h.size() == 58 && a.h[0] == 2 && a.h[57] == 0 && a.sid != 0 && !memcmp(&a.h[1], &a.sid, 8), "第一次设密码：样子和 AOSP 一样，没有硬件照实写 0");
    Ans v = verify(0, a.h, B("1234"), 77);
    CHECK(v.code == 0 && v.sid == a.sid && v.challenge == 77 && v.type == 1 && v.when == (int64_t)vm_now && v.mac == Bytes(32, 0), "对了：认证令牌");
    CHECK(verify(0, a.h, B("1235")).code == -1 && verify(0, a.h, {}).code == -1, "错了、空的：不行");
    int caught = 0;
    for (size_t i = 0; i < 57; i++) { forget(-1); Bytes h = a.h; h[i] ^= 1; caught += verify(0, h, B("1234")).code != 0; }
    forget(-1);
    CHECK(caught == 57, "校验值改一位就不认（%d / 57）", caught);
    CHECK(verify(0, Bytes(a.h.begin(), a.h.end() - 1), B("1234")).code == -1 && verify(0, Bytes(4000, 2), B("1234")).code == -1, "长度不对：不行");
    // 安卓 13 那会儿底座设的：校验值 = scrypt（SoftGateKeeper.h），没有密钥
    Bytes o = a.h, say(a.h.begin(), a.h.begin() + 17);
    for (char c : std::string("1234")) say.push_back(c);
    EVP_PBE_scrypt((const char *)say.data(), say.size(), (const uint8_t *)&o[17], 8, 16384, 8, 1, 0, (uint8_t *)&o[25], 32);
    v = verify(0, o, B("1234"), 78);
    CHECK(o != a.h && v.code == 1 && v.sid == a.sid && v.challenge == 78 && v.type == 1 && verify(0, o, B("1235")).code == -1, "换系统以前设的密码：认，让系统重新存一份");
    v = enroll(0, o, B("1234"), B("1234"));
    CHECK(v.code == 0 && v.sid == a.sid && verify(0, v.h, B("1234")).code == 0 && enroll(0, o, B("1235"), B("1")).code == -1, "重新存的是新样子");
    Ans b = enroll(0, a.h, B("1234"), B("abcdef"));
    CHECK(b.code == 0 && b.sid == a.sid && b.h != a.h && verify(0, b.h, B("abcdef")).code == 0 && verify(0, b.h, B("1234")).code == -1, "改密码：旧的对才行，人还是那个人");
    CHECK(enroll(0, b.h, B("nope"), B("zzzz")).code == -1 && enroll(0, {}, {}, {}).code == -1, "旧密码不对、新密码是空的：不改");
    Ans c = enroll(0, {}, {}, B("abcdef"));
    CHECK(c.sid != b.sid, "没有旧密码的重设：换一个人");

    puts("  输错：");
    forget(-1);
    std::string seen;
    for (int i = 1; i <= 11; i++) { Ans r = verify(0, b.h, B("bad")); seen += r.code == -1 ? "." : r.code == -2 && r.wait == 30000 ? "W" : "?"; if (r.code == -2) wait(30000); }
    CHECK(seen == "....W....WW", "第 5、10 次以后等 30 秒，再往后每次都等：%s", seen.c_str());
    CHECK(verify(0, b.h, B("abcdef")).code == 0 && verify(0, b.h, B("bad")).code == -1, "等够了对一次就清零");
    for (int i = 0; i < 4; i++) v = verify(0, b.h, B("bad"));
    wait(10000);
    v = verify(0, b.h, B("abcdef"));
    CHECK(v.code == -2 && v.wait == 20000, "还在等的时候，对的也不看（还剩 %d）", v.wait);
    CHECK(enroll(0, b.h, B("abcdef"), B("q")).code == -2, "改密码也一样要等");
    vmgk_restart(0);
    v = verify(0, b.h, B("abcdef"));
    CHECK(v.code == -2 && v.wait == 30000, "重启了也还要等，从头等一遍（%d）", v.wait);
    wait(29000);
    v = verify(0, b.h, B("abcdef"));
    CHECK(v.code == -2 && v.wait == 1000, "在走（%d）", v.wait);
    CHECK(verify(10, c.h, B("abcdef")).code == 0, "别的用户不受影响");
    wait(1000);
    CHECK(verify(0, b.h, B("abcdef")).code == 0, "等够了机主进得去");
    for (int i = 0; i < 3; i++) verify(0, b.h, B("bad"));
    vmgk_restart(0);
    verify(0, b.h, B("bad"));
    CHECK(verify(0, b.h, B("bad")).code == -2, "次数跨重启接着数");
    forget(0);
    CHECK(verify(0, b.h, B("abcdef")).code == 0, "删掉这个人：次数一起清");
    for (int i = 0; i < 30; i++) { v = verify(0, b.h, B("bad")); if (v.code == -2) wait(v.wait); }
    CHECK(v.code == -2 && v.wait == 30000, "第 30 次 30 秒（%d）", v.wait);
    for (int i = 0; i < 10; i++) { v = verify(0, b.h, B("bad")); wait(v.wait); }
    CHECK(v.wait == 60000, "第 40 次 60 秒（%d）", v.wait);
    vmgk_restart(1);
    CHECK(verify(0, b.h, B("bad")).code == -1 && verify(0, b.h, B("abcdef")).code == 0, "记次数的地方写不进去：照样核对，不把机主关在外面");
    return bad != 0;
}
