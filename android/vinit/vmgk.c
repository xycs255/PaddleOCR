// 锁屏密码的核对（android/docs/tee.md）：有自己密钥的虚拟机用它顶替底座的 android.hardware.gatekeeper@1.0-service.software。
//
// 底座那份有两处不行：密码的校验值只用公开的盐算，拿到 /data 就能离线一个个试；输错的次数记在内存里，重启就没了。
// 这里：校验值 = HMAC(这台的密钥, scrypt(密码, 盐))，没有密钥试不了；次数先写盘、再核对。输错几次等多久和 AOSP 一样。
// 校验值的样子也和 AOSP 一样（password_handle_t），系统直接从里面读用户号。hardware_backed 照实写 0。
// 认证令牌的签名和底座一样是 32 个 0：底座的 keymint 不查它。
//
// 接口是 AIDL IGatekeeper 第 1 版（安卓 14 起的系统先找它），编解码照 .aidl（Apache 2.0）手写，离线测试 tee-test.sh 拿官方 aidl 工具
// 生成的客户端来对。不能起不来就换回底座那份：它不认这里的校验值，那样机主就进不去了。
#define VMTAG "vmgk"
#include "vmcrypt.h"
#include <android/binder_ibinder.h>
#include <android/binder_parcel.h>
#include <android/binder_status.h>
#include <dlfcn.h>
#include <pthread.h>
#include <sys/stat.h>
#include <time.h>

#define IFACE "android.hardware.gatekeeper.IGatekeeper"
#define HASH "d877e8a1608a00fd9068bcd7e69ea480a7ea17f0"   // 第 1 版接口冻结时的
#ifndef FAIL_FILE
#define FAIL_FILE "/data/vendor/vmgk/fail"
#endif
#ifndef BOOT_ID
#define BOOT_ID "/proc/sys/kernel/random/boot_id"
#endif

extern int EVP_PBE_scrypt(const char *pass, size_t pass_len, const uint8_t *salt, size_t salt_len, uint64_t N, uint64_t r, uint64_t p, uint64_t max_mem, uint8_t *out, size_t out_len);
extern uint8_t *HMAC(const VM_MD *, const void *key, int key_len, const uint8_t *data, size_t n, uint8_t *out, unsigned *out_len);
extern const VM_MD *EVP_sha256(void);

enum { GK_REENROLL = 1, GK_OK = 0, GK_FAIL = -1, GK_RETRY = -2, GK_NOT_IMPLEMENTED = -3 };
enum { PW_MAX = 4096, HANDLE_VERSION = 2, AUTH_PASSWORD = 1 };

struct __attribute__((packed)) handle {   // system/gatekeeper 的 password_handle_t
    uint8_t version;
    uint64_t user_id, flags, salt;
    uint8_t signature[32];
    uint8_t hardware_backed;
};
_Static_assert(sizeof(struct handle) == 58, "password_handle_t");

static uint8_t key[32];
static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static uint64_t boot;   // 这次开机的编号：换了就说明重启过

static uint64_t clock_ms(void) {
#ifdef CLOCK_MS
    return CLOCK_MS;
#else
    struct timespec t;
    clock_gettime(CLOCK_BOOTTIME, &t);
    return t.tv_sec * 1000ull + t.tv_nsec / 1000000;
#endif
}

// ---- 输错的次数 ----
// 一共 64 格，每格 64 字节，原地改写：不跨扇区，/data 写满了也改得动。写不进去（第一次就没有地方）时记在内存里，照样核对，不把机主关在外面。

struct fail { uint32_t used, uid; uint64_t sid, last, boot; uint32_t count, sum; uint8_t pad[24]; };
_Static_assert(sizeof(struct fail) == 64, "fail");
enum { SLOTS = 64 };
static struct fail fails[SLOTS];
static int fail_fd = -1;

static uint32_t fail_sum(const struct fail *f) {
    const uint8_t *p = (const uint8_t *)f;
    uint32_t h = 2166136261u;
    for (size_t i = 0; i < offsetof(struct fail, sum); i++) h = (h ^ p[i]) * 16777619u;
    return h;
}

static void fail_open(void) {
    if (fail_fd >= 0) return;
    fail_fd = open(FAIL_FILE, O_RDWR | O_CREAT | O_CLOEXEC, 0600);
    if (fail_fd < 0) { LOG("输错的次数存不进去（%s），这次只记在内存里", strerror(errno)); return; }
    struct fail old[SLOTS];
    ssize_t n = pread(fail_fd, old, sizeof old, 0);
    int bad = n != (ssize_t)sizeof old;
    for (int i = 0; i < SLOTS && n >= (ssize_t)((i + 1) * sizeof *old); i++)
        if (old[i].used == 1 && old[i].sum == fail_sum(&old[i])) fails[i] = old[i];
    if (bad && (pwrite(fail_fd, fails, sizeof fails, 0) != (ssize_t)sizeof fails || fsync(fail_fd) < 0)) LOG("输错的次数的文件没建好（%s）", strerror(errno));
}

static void fail_save(struct fail *f) {
    f->sum = fail_sum(f);
    off_t at = (f - fails) * (off_t)sizeof *f;
    if (fail_fd >= 0 && (pwrite(fail_fd, f, sizeof *f, at) != sizeof *f || fdatasync(fail_fd) < 0)) LOG("输错的次数没存进去（%s）", strerror(errno));
}

// 这个人的那一格。密码换过（sid 不一样）的从头数；满了就用次数最少的
static struct fail *fail_of(uint32_t uid, uint64_t sid) {
    fail_open();
    struct fail *f = NULL, *spare = NULL;
    for (int i = 0; i < SLOTS && !f; i++) {
        if (fails[i].used && fails[i].uid == uid) f = &fails[i];
        else if (!spare || (spare->used && (!fails[i].used || fails[i].count < spare->count))) spare = &fails[i];
    }
    if (!f) f = spare;
    if (!f->used || f->uid != uid || f->sid != sid) *f = (struct fail){ .used = 1, .uid = uid, .sid = sid, .boot = boot };
    return f;
}

static void fail_drop(int all, uint32_t uid) {
    fail_open();
    for (int i = 0; i < SLOTS; i++)
        if (fails[i].used && (all || fails[i].uid == uid)) {
            memset(&fails[i], 0, sizeof fails[i]);
            if (fail_fd >= 0 && pwrite(fail_fd, &fails[i], sizeof fails[i], i * (off_t)sizeof fails[i]) < 0) LOG("清不掉（%s）", strerror(errno));
        }
    if (fail_fd >= 0) fdatasync(fail_fd);
}

// 错了这么多次以后要等多久（AOSP 的 ComputeRetryTimeout）
static uint32_t wait_ms(uint32_t n) {
    if (!n) return 0;
    if (n <= 10) return n % 5 ? 0 : 30000;
    if (n < 30) return 30000;
    if (n < 140) return 30000u << ((n - 30) / 10);
    return 86400000;
}

// 还在等就返回还要等多久；不用等就先记上一次错，核对过了再清
static uint32_t try_one(struct fail *f) {
    uint64_t now = clock_ms();
    uint32_t w = wait_ms(f->count);
    if (w && (f->boot != boot || now < f->last)) {   // 重启过：时钟从头走了，从现在起重新等一遍
        f->last = now;
        f->boot = boot;
        fail_save(f);
        return w;
    }
    if (w && now < f->last + w) return (uint32_t)(f->last + w - now);
    f->last = now;
    f->boot = boot;
    if (f->count < UINT32_MAX) f->count++;
    fail_save(f);
    return 0;
}

static void passed(struct fail *f) {
    f->count = 0;
    fail_save(f);
}

// ---- 校验值 ----

// soft 不是空的：顺便给出底座那份会算出来的样子（没有密钥的那种，就是 scrypt 本身）
static int sign(struct handle *h, const uint8_t *pass, size_t n, uint8_t *soft) {
    uint8_t say[17 + PW_MAX], mid[32];
    unsigned len = 0;
    memcpy(say, h, 17);   // version、user_id、flags
    memcpy(say + 17, pass, n);
    int ok = EVP_PBE_scrypt((const char *)say, 17 + n, (const uint8_t *)&h->salt, sizeof h->salt, 16384, 8, 1, 0, mid, sizeof mid) == 1 &&
             HMAC(EVP_sha256(), key, sizeof key, mid, sizeof mid, h->signature, &len) && len == 32;
    if (soft) memcpy(soft, mid, sizeof mid);
    vm_wipe(say, sizeof say);
    vm_wipe(mid, sizeof mid);
    return ok ? 0 : -1;
}

static int same(const uint8_t *a, const uint8_t *b) {
    uint8_t d = 0;
    for (int i = 0; i < 32; i++) d |= a[i] ^ b[i];
    return !d;
}

// 安卓 13 的系统用的是底座那份门卫；这台换成 14 以后，以前设的锁屏密码也要认，对上了就让系统按新样子重新存一份
static int matches(const struct handle *h, const uint8_t *pass, size_t n) {
    struct handle x = *h;
    uint8_t soft[32];
    if (sign(&x, pass, n, soft)) return GK_FAIL;
    int r = same(x.signature, h->signature) ? GK_OK : same(soft, h->signature) ? GK_REENROLL : GK_FAIL;
    vm_wipe(soft, sizeof soft);
    return r;
}

static int read_handle(struct handle *h, const uint8_t *p, size_t n) {
    if (n != sizeof *h) return -1;
    memcpy(h, p, sizeof *h);
    return h->version == HANDLE_VERSION ? 0 : -1;
}

// 核对一次。返回 GK_OK、GK_REENROLL（也是对的）、GK_FAIL、GK_RETRY（*wait = 还要等多久）
static int check(uint32_t uid, const struct handle *h, const uint8_t *pass, size_t n, uint32_t *wait) {
    struct fail *f = fail_of(uid, h->user_id);
    if ((*wait = try_one(f))) return GK_RETRY;
    int r = matches(h, pass, n);
    if (r != GK_FAIL) { passed(f); return r; }
    return (*wait = wait_ms(f->count)) ? GK_RETRY : GK_FAIL;
}

static int enroll(uint32_t uid, const uint8_t *old, size_t old_n, const uint8_t *cur, size_t cur_n, const uint8_t *neu, size_t n, struct handle *out, uint32_t *wait) {
    *wait = 0;
    if (!n || n > PW_MAX || cur_n > PW_MAX) return GK_FAIL;
    struct handle h = { .version = HANDLE_VERSION };
    if (old_n) {
        struct handle o;
        if (read_handle(&o, old, old_n)) return GK_FAIL;
        int r = check(uid, &o, cur, cur_n, wait);
        if (r < 0) return r;
        h.user_id = o.user_id;
    } else {
        do if (RAND_bytes((uint8_t *)&h.user_id, sizeof h.user_id) != 1) return GK_FAIL;
        while (!h.user_id);
    }
    if (RAND_bytes((uint8_t *)&h.salt, sizeof h.salt) != 1 || sign(&h, neu, n, NULL)) return GK_FAIL;
    passed(fail_of(uid, h.user_id));
    *out = h;
    return GK_OK;
}

static int verify(uint32_t uid, const uint8_t *hp, size_t hn, const uint8_t *pass, size_t n, uint64_t *sid, uint32_t *wait) {
    struct handle h;
    *wait = 0;
    if (!n || n > PW_MAX || read_handle(&h, hp, hn)) return GK_FAIL;
    *sid = h.user_id;
    return check(uid, &h, pass, n, wait);
}

// ---- IGatekeeper ----

#define TRY(x) do { binder_status_t r_ = (x); if (r_ != STATUS_OK) return r_; } while (0)

struct bytes { int8_t *p; int32_t n; };
static bool take(void *u, int32_t n, int8_t **out) {
    struct bytes *b = u;
    if (n < 0) { b->n = 0; return true; }
    if (n > 65536 || !(b->p = malloc(n + 1))) return false;
    b->n = n;
    *out = b->p;
    return true;
}
static void drop(struct bytes *b, int k) {
    for (int i = 0; i < k; i++) { if (b[i].p) vm_wipe(b[i].p, b[i].n); free(b[i].p); }
}

static binder_status_t answer(AParcel *out, int service_error) {
    AStatus *s = service_error ? AStatus_fromServiceSpecificError(service_error) : AStatus_newOk();
    binder_status_t r = AParcel_writeStatusHeader(out, s);
    AStatus_delete(s);
    return r;
}

// 结构体：有没有、多长（连同自己），后面是里面的各项。begin 返回长度要写在哪
static binder_status_t begin(AParcel *out, int32_t *at) {
    TRY(AParcel_writeInt32(out, 1));
    *at = AParcel_getDataPosition(out);
    return AParcel_writeInt32(out, 0);
}
static binder_status_t end(AParcel *out, int32_t at) {
    int32_t now = AParcel_getDataPosition(out);
    TRY(AParcel_setDataPosition(out, at));
    TRY(AParcel_writeInt32(out, now - at));
    return AParcel_setDataPosition(out, now);
}

static binder_status_t answer_enroll(AParcel *out, int code, uint32_t wait, const struct handle *h) {
    int32_t at;
    if (code == GK_FAIL) return answer(out, code);
    TRY(answer(out, 0));
    TRY(begin(out, &at));
    TRY(AParcel_writeInt32(out, code));
    TRY(AParcel_writeInt32(out, code == GK_RETRY ? (int32_t)wait : 0));
    TRY(AParcel_writeInt64(out, code == GK_OK ? (int64_t)h->user_id : 0));
    TRY(AParcel_writeByteArray(out, (const int8_t *)h, code == GK_OK ? (int32_t)sizeof *h : 0));
    return end(out, at);
}

static binder_status_t answer_verify(AParcel *out, int code, uint32_t wait, int64_t challenge, uint64_t sid) {
    static const int8_t MAC[32];
    int32_t at, token, time;
    int ok = code >= 0;
    if (code == GK_FAIL) return answer(out, code);
    TRY(answer(out, 0));
    TRY(begin(out, &at));
    TRY(AParcel_writeInt32(out, code));
    TRY(AParcel_writeInt32(out, code == GK_RETRY ? (int32_t)wait : 0));
    TRY(begin(out, &token));   // HardwareAuthToken
    TRY(AParcel_writeInt64(out, ok ? challenge : 0));
    TRY(AParcel_writeInt64(out, ok ? (int64_t)sid : 0));
    TRY(AParcel_writeInt64(out, 0));
    TRY(AParcel_writeInt32(out, ok ? AUTH_PASSWORD : 0));
    TRY(begin(out, &time));
    TRY(AParcel_writeInt64(out, ok ? (int64_t)clock_ms() : 0));
    TRY(end(out, time));
    TRY(AParcel_writeByteArray(out, MAC, ok ? 32 : 0));
    TRY(end(out, token));
    return end(out, at);
}

static binder_status_t gatekeeper(AIBinder *me, transaction_code_t code, const AParcel *in, AParcel *out) {
    (void)me;
    int32_t uid;
    int64_t challenge;
    uint32_t wait;
    struct bytes b[3] = {{0}};
    binder_status_t r;
    int g;
    switch (code) {
    case 1:   // deleteAllUsers：恢复出厂后第一次设密码时叫
        pthread_mutex_lock(&lock);
        fail_drop(1, 0);
        pthread_mutex_unlock(&lock);
        return answer(out, 0);
    case 2:   // deleteUser
        TRY(AParcel_readInt32(in, &uid));
        pthread_mutex_lock(&lock);
        fail_drop(0, uid);
        pthread_mutex_unlock(&lock);
        return answer(out, 0);
    case 3: {   // enroll
        struct handle h = {0};
        TRY(AParcel_readInt32(in, &uid));
        for (int i = 0; i < 3; i++)
            if ((r = AParcel_readByteArray(in, &b[i], take)) != STATUS_OK) { drop(b, 3); return r; }
        pthread_mutex_lock(&lock);
        g = enroll(uid, (uint8_t *)b[0].p, b[0].n, (uint8_t *)b[1].p, b[1].n, (uint8_t *)b[2].p, b[2].n, &h, &wait);
        pthread_mutex_unlock(&lock);
        drop(b, 3);
        return answer_enroll(out, g, wait, &h);
    }
    case 4: {   // verify
        uint64_t sid = 0;
        TRY(AParcel_readInt32(in, &uid));
        TRY(AParcel_readInt64(in, &challenge));
        for (int i = 0; i < 2; i++)
            if ((r = AParcel_readByteArray(in, &b[i], take)) != STATUS_OK) { drop(b, 2); return r; }
        pthread_mutex_lock(&lock);
        g = verify(uid, (uint8_t *)b[0].p, b[0].n, (uint8_t *)b[1].p, b[1].n, &sid, &wait);
        pthread_mutex_unlock(&lock);
        drop(b, 2);
        return answer_verify(out, g, wait, challenge, sid);
    }
    case 16777215:   // 接口的版本
        TRY(answer(out, 0));
        return AParcel_writeInt32(out, 1);
    case 16777214:
        TRY(answer(out, 0));
        return AParcel_writeString(out, HASH, sizeof HASH - 1);
    }
    return STATUS_UNKNOWN_TRANSACTION;
}

static uint64_t boot_now(void) {
    char id[64] = "";
    int fd = open(BOOT_ID, O_RDONLY | O_CLOEXEC);
    if (fd >= 0) { if (read(fd, id, sizeof id - 1) < 0) id[0] = 0; close(fd); }
    uint64_t h = 14695981039346656037ull;
    for (const char *p = id; *p && *p != '\n'; p++) h = (h ^ (uint8_t)*p) * 1099511628211ull;
    return h;
}

static int ready(void) {
    boot = boot_now();
    return vm_read(VMKEYS_DIR "/gk", key, sizeof key);
}

static void *made(void *arg) { return arg; }
static void gone(void *data) { (void)data; }

int main(void) {
    // 这几个不在给应用的那份头文件里，vendor 的程序可以用（LLNDK）
    void (*vintf)(AIBinder *) = (void (*)(AIBinder *))dlsym(RTLD_DEFAULT, "AIBinder_markVintfStability");
    int (*add)(AIBinder *, const char *) = (int (*)(AIBinder *, const char *))dlsym(RTLD_DEFAULT, "AServiceManager_addService");
    void (*join)(void) = (void (*)(void))dlsym(RTLD_DEFAULT, "ABinderProcess_joinThreadPool");
    AIBinder_Class *c = AIBinder_Class_define(IFACE, made, gone, gatekeeper);
    if (!vintf || !add || !join || !c) { LOG("这个系统的 libbinder_ndk 少东西"); return 1; }
    if (ready()) { LOG("这台的密钥读不出来，不起"); return 1; }
    AIBinder *b = AIBinder_new(c, NULL);
    vintf(b);
    int r = add(b, IFACE "/default");
    if (r != STATUS_OK) { LOG("注册不上（%d）", r); return 1; }
    join();
    return 1;
}
