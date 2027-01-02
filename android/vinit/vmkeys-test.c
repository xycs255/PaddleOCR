// vmkeys.c 的离线测试，见 tee-test.sh。libkeymaster_portable 是假的：照样子交出明文，看外面那层包得对不对
#include "vmkeys.c"
#include <sys/wait.h>
#define CHECK(c, ...) do { int ok_ = !!(c); bad += !ok_; printf("%s", ok_ ? "  ok   " : "失败 "); printf(__VA_ARGS__); puts(""); } while (0)
static int bad, real_err;
static size_t got_n;
static uint8_t got[256];
int real_ser(const struct blob *k, const void *h, const void *hw, const void *sw, struct blob *o) {
    (void)h, (void)hw, (void)sw;
    if (real_err) return real_err;
    o->p = new_(k->n + 1);
    o->p[0] = 0;
    memcpy(o->p + 1, k->p, k->n);
    o->n = k->n + 1;
    return 0;
}
int real_de(const struct blob *b, const void *h, struct blob *k, void *hw, void *sw) {
    (void)h, (void)k, (void)hw, (void)sw;
    memcpy(got, b->p, got_n = b->n);
    return real_err;
}
static uint64_t up3, up4;
int real_up(const void *k, uint32_t os, uint32_t pl, uint64_t v, uint64_t b, const void *p, struct blob *o) {
    (void)p;
    up3 = v, up4 = b;
    return os == 1 && pl == 2 ? real_ser(k, 0, 0, 0, o) : 0;
}
static int has(const uint8_t *p, size_t n, const char *what) { return memmem(p, n, what, strlen(what)) != NULL; }

static void drop(struct chain *c) {
    for (size_t i = 0; i < c->count; i++) delete_(c->entries[i].p);
    delete_(c->entries);
}

int main(void) {
    setvbuf(stdout, NULL, _IONBF, 0);
    CHECK(!memcmp(blob_key, "01234567890123456789012345678901", 32), "密钥读进来了");
    const char S[] = "PRIVATE-KEY-MATERIAL";
    struct blob in = { (uint8_t *)S, sizeof S }, out = {0}, out2 = {0};
    CHECK(vm_ser(&in, 0, 0, 0, &out) == 0 && out.n == sizeof S + 1 + 32 && !memcmp(out.p, "VMK\1", 4), "写出去的是包好的");
    CHECK(!has(out.p, out.n, "PRIVATE"), "里面找不到明文");
    vm_ser(&in, 0, 0, 0, &out2);
    CHECK(memcmp(out.p, out2.p, out.n), "每次的随机数不一样");
    CHECK(vm_de(&out, 0, &in, 0, 0) == 0 && got_n == sizeof S + 1 && !memcmp(got + 1, S, sizeof S), "读回来一样");
    int caught = 0;
    for (size_t i = 0; i < out.n; i++) { out.p[i] ^= 1; caught += vm_de(&out, 0, &in, 0, 0) == INVALID_KEY_BLOB; out.p[i] ^= 1; }
    CHECK(caught == (int)out.n, "改任意一个字节都不认（%d / %zu）", caught, out.n);
    struct blob cut = { out.p, out.n - 1 }, tiny = { out.p, 31 }, raw = { (uint8_t *)"\0plain", 6 };
    CHECK(vm_de(&cut, 0, &in, 0, 0) == INVALID_KEY_BLOB && vm_de(&tiny, 0, &in, 0, 0) == INVALID_KEY_BLOB, "短了不认");
    CHECK(vm_de(&raw, 0, &in, 0, 0) == INVALID_KEY_BLOB, "没包过的明文不认");
    blob_key[0] ^= 1;
    CHECK(vm_de(&out, 0, &in, 0, 0) == INVALID_KEY_BLOB, "别的虚拟机的密钥打不开");
    blob_key[0] ^= 1;
    real_err = -33;
    CHECK(vm_de(&out, 0, &in, 0, 0) == -33, "里面报的错照样传出来");
    struct blob none = {0};
    CHECK(vm_ser(&in, 0, 0, 0, &none) == -33 && !none.p, "里面没成：不包");
    real_err = 0;
    CHECK(vm_up(&in, 1, 2, 0x100000003ull, 0x100000004ull, 0, &none) == 0 && !memcmp(none.p, "VMK\1", 4) && up3 == 0x100000003ull && up4 == 0x100000004ull, "升级出来的也包，参数原样传过去");
    struct blob keep = {0};
    CHECK(vm_up(&in, 9, 9, 0, 0, 0, &keep) == 0 && !keep.p && !keep.n, "不用升级：空的还是空的");
    int e = 1;
    const struct blob *k = get_key(RSA, &e);
    CHECK(k && e == 0 && k->n == 2 && !memcmp(k->p, "rk", 2) && (k = get_key(EC, &e)) && !memcmp(k->p, "eckey", 5) && !get_key(7, &e) && e == UNSUPPORTED_ALGORITHM, "认证私钥");
    struct chain c;
    vm_chain(EC, &e, &c);
    CHECK(e == 0 && c.count == 2 && !memcmp(c.entries[0].p, "eccert", 6) && c.entries[1].n == 4 && !memcmp(c.entries[1].p, "root", 4), "证书链：中间的、根");
    drop(&c);
    vm_chain(RSA, &e, &c);
    CHECK(e == 0 && c.count == 2 && !memcmp(c.entries[0].p, "rc", 2), "RSA 的证书链");
    drop(&c);
    vm_chain(9, &e, &c);
    CHECK(e == UNSUPPORTED_ALGORITHM && !c.count && !c.entries, "别的算法没有");
    delete_(out.p), delete_(out2.p), delete_(none.p);   // 漏的由 asan 报
    return bad != 0;
}
