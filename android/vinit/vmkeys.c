// 每台虚拟机自己的密钥（android/docs/tee.md）：顶替底座的 libsoft_attestation_cert.so，只有 libpuresoftkeymasterdevice.so 用它。
//
// 底座的 keymint 把私钥明文写进密钥文件，只有一个写死的公开常量做校验。算法和权限检查都不动，只在外面再包一层 AES-256-GCM：
// vinit 把 libpuresoftkeymasterdevice.so 里要的三个名字各改一个字母（TEE_NAMES，见 tee.h），于是它们只有这个库里有。
// 少了这个库，keymint 根本链接不上，所以不会有「悄悄写成明文」这回事；读不到密钥也是直接退出。
//
// 认证用的证书链也由这里给：App 建这台时随机生成，名字写的是 Numen Software Attestation。它不是谷歌或厂商的，也不冒充；
// 安全级别（SOFTWARE）、引导状态（未验证、未锁）都由 keymint 自己照实写，这里碰不到。
#define VMTAG "vmkeys"
#include "vmcrypt.h"

struct blob { uint8_t *p; size_t n; };                 // KeymasterKeyBlob、keymaster_blob_t：同样的两个字段，没有虚表
struct chain { struct blob *entries; size_t count; };  // CertificateChain
enum { OK = 0, INVALID_KEY_BLOB = -33, UNSUPPORTED_ALGORITHM = -4, UNKNOWN = -1000, RSA = 1, EC = 3 };

#define BLOB "RKNS_14TKeymasterBlobI20keymaster_key_blob_tEE"
#define KEY_ "RKNSt3__110unique_ptrINS_3KeyENS0_14default_deleteIS2_EEEE"
#define ASM(s) __asm__(s)
#define EXPORT __attribute__((visibility("default")))
// 原来的，在 libkeymaster_portable.so 里
extern int real_ser(const struct blob *, const void *, const void *, const void *, struct blob *)
    ASM("_ZN9keymaster29SerializeIntegrityAssuredBlobE" BLOB "RKNS_16AuthorizationSetES7_S7_PS2_");
extern int real_de(const struct blob *, const void *, struct blob *, void *, void *)
    ASM("_ZN9keymaster31DeserializeIntegrityAssuredBlobE" BLOB "RKNS_16AuthorizationSetEPS2_PS5_S9_");
// 两个 std::optional<uint32_t> 各占一个寄存器，原样传过去
extern int real_up(const void *, uint32_t, uint32_t, uint64_t, uint64_t, const void *, struct blob *)
    ASM("_ZN9keymaster22FullUpgradeSoftKeyBlobE" KEY_ "jjNS0_8optionalIjEES9_RKNS_16AuthorizationSetEPNS_14TKeymasterBlobI20keymaster_key_blob_tEE");
// 改过一个字母的（Blob → Vlob），libpuresoftkeymasterdevice.so 现在要的是它们
EXPORT int vm_ser(const struct blob *, const void *, const void *, const void *, struct blob *)
    ASM("_ZN9keymaster29SerializeIntegrityAssuredVlobE" BLOB "RKNS_16AuthorizationSetES7_S7_PS2_");
EXPORT int vm_de(const struct blob *, const void *, struct blob *, void *, void *)
    ASM("_ZN9keymaster31DeserializeIntegrityAssuredVlobE" BLOB "RKNS_16AuthorizationSetEPS2_PS5_S9_");
EXPORT int vm_up(const void *, uint32_t, uint32_t, uint64_t, uint64_t, const void *, struct blob *)
    ASM("_ZN9keymaster22FullUpgradeSoftKeyVlobE" KEY_ "jjNS0_8optionalIjEES9_RKNS_16AuthorizationSetEPNS_14TKeymasterBlobI20keymaster_key_blob_tEE");
EXPORT const struct blob *get_key(int alg, int *err) ASM("_ZN9keymaster17getAttestationKeyE21keymaster_algorithm_tP17keymaster_error_t");

extern void *new_(size_t) ASM("_Znam");   // operator new[]、delete[]：进出的几块都是 keymaster 用它们分、用它们还的
extern void delete_(void *) ASM("_ZdaPv");

static const char KEY_MAGIC[4] = {'V', 'M', 'K', 1}, ATT_MAGIC[4] = {'V', 'M', 'A', 1};   // 明文的第一个字节是版本号 0，认不混
static uint8_t blob_key[32];
enum { A_RSA_KEY, A_RSA_CERT, A_EC_KEY, A_EC_CERT, A_ROOT, A_ALL };
static struct blob att[A_ALL];

// 里面的换成包好的
static int seal(struct blob *b) {
    uint8_t *o = new_(b->n + SEAL_MORE);
    if (vm_seal(blob_key, KEY_MAGIC, b->p, b->n, o)) { delete_(o); return UNKNOWN; }
    vm_wipe(b->p, b->n);
    delete_(b->p);
    b->p = o;
    b->n += SEAL_MORE;
    return OK;
}

// 包不成也不能把明文交出去
static int sealed(int err, struct blob *b) {
    if (err == OK && b->p && (err = seal(b)) != OK) {
        vm_wipe(b->p, b->n);
        delete_(b->p);
        b->p = NULL;
        b->n = 0;
    }
    return err;
}

int vm_ser(const struct blob *key, const void *hidden, const void *hw, const void *sw, struct blob *out) {
    return sealed(real_ser(key, hidden, hw, sw, out), out);
}

int vm_up(const void *key, uint32_t os, uint32_t patch, uint64_t vendor, uint64_t boot, const void *params, struct blob *out) {
    return sealed(real_up(key, os, patch, vendor, boot, params, out), out);   // 不用升级时 out 是空的
}

int vm_de(const struct blob *in, const void *hidden, struct blob *key, void *hw, void *sw) {
    struct blob b;
    long n = vm_open(blob_key, KEY_MAGIC, in->p, in->n, &b.p);
    if (n < 0) return INVALID_KEY_BLOB;
    b.n = n;
    int r = real_de(&b, hidden, key, hw, sw);
    vm_wipe(b.p, b.n);
    free(b.p);
    return r;
}

const struct blob *get_key(int alg, int *err) {
    const struct blob *b = alg == RSA ? &att[A_RSA_KEY] : alg == EC ? &att[A_EC_KEY] : NULL;
    if (err) *err = b ? OK : UNSUPPORTED_ALGORITHM;
    return b;
}

// CertificateChain getAttestationChain(alg, err)：有析构函数的类按 x8 指的地方返回，C 里写不出来，下面一小段汇编把它当成第三个参数
__attribute__((used)) void vm_chain(int alg, int *err, struct chain *out) {
    const struct blob *from[2] = { alg == RSA ? &att[A_RSA_CERT] : &att[A_EC_CERT], &att[A_ROOT] };
    memset(out, 0, sizeof *out);
    if (err) *err = UNSUPPORTED_ALGORITHM;
    if (alg != RSA && alg != EC) return;
    struct blob *e = new_(2 * sizeof *e);
    for (int i = 0; i < 2; i++) memcpy(e[i].p = new_(from[i]->n), from[i]->p, e[i].n = from[i]->n);
    if (err) *err = OK;
    *out = (struct chain){ e, 2 };
}
#ifdef __aarch64__
#define CHAIN "_ZN9keymaster19getAttestationChainE21keymaster_algorithm_tP17keymaster_error_t"
__asm__(".text\n.p2align 2\n.globl " CHAIN "\n.type " CHAIN ", %function\n" CHAIN ":\n\thint #34\n\tmov x2, x8\n\tb vm_chain\n.size " CHAIN ", .-" CHAIN "\n");
#endif

// 认证用的那几样：每样前面四个字节是长度（大端），整个包着
static int load_att(const uint8_t key[32]) {
    static uint8_t raw[65536];
    int fd = open(VMKEYS_DIR "/att", O_RDONLY | O_CLOEXEC);
    size_t n = 0;
    ssize_t r;
    if (fd < 0) return -1;
    while (n < sizeof raw && (r = read(fd, raw + n, sizeof raw - n)) > 0) n += r;
    close(fd);
    uint8_t *b;
    long len = vm_open(key, ATT_MAGIC, raw, n, &b);
    if (len < 0) return -1;
    long at = 0;
    for (int i = 0; i < A_ALL; i++) {
        if (len - at < 4) return -1;
        uint32_t k = (uint32_t)b[at] << 24 | b[at + 1] << 16 | b[at + 2] << 8 | b[at + 3];
        at += 4;
        if (!k || k > (size_t)(len - at)) return -1;
        att[i] = (struct blob){ b + at, k };
        at += k;
    }
    return at == len ? 0 : -1;
}

static int load(void) {
    uint8_t k[64];
    int r = vm_read(VMKEYS_DIR "/km", k, sizeof k) ? 1 : load_att(k + 32) ? 2 : 0;
    memcpy(blob_key, k, sizeof blob_key);
    vm_wipe(k, sizeof k);
    return r;
}

__attribute__((constructor)) static void start(void) {
    int r = load();
    if (!r) return;
    LOG("这台的密钥读不出来（%s），keymint 不起", r == 1 ? "km" : "att");
    _exit(1);
}
