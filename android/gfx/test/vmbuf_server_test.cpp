// 缓冲服务协议的单元测试：假的缓冲来源（memfd），真的 socket。由 check-vmbuf.sh 编译运行。
#include <errno.h>
#include <dirent.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <unistd.h>
#include <zlib.h>

#include <atomic>
#include <functional>
#include <map>
#include <random>
#include <thread>

#include "../vmbuf_server.h"

static int gFail = 0, gPass = 0;
#define CHECK(c)                                                                \
    do {                                                                        \
        if (c) gPass++;                                                         \
        else { gFail++; fprintf(stderr, "失败 %s:%d  %s\n", __FILE__, __LINE__, #c); } \
    } while (0)

static std::atomic<int> gLiveBufs{0};

// 行距比宽度大、行尾塞了垃圾的缓冲
struct FakeBuf : VmbufBuffer {
    uint32_t w, h, bpp, stride, fourcc;
    std::vector<uint8_t> mem;
    int exportErr = 0;
    bool bgra = false;
    FakeBuf(uint32_t w, uint32_t h, uint32_t bpp, uint32_t fourcc)
        : w(w), h(h), bpp(bpp), stride((w * bpp + 255) & ~255u), fourcc(fourcc), mem((size_t)stride * h) {
        for (size_t i = 0; i < mem.size(); i++) mem[i] = (uint8_t)(i * 31 + (i >> 8));
        gLiveBufs++;
    }
    ~FakeBuf() override { gLiveBufs--; }
    VmbufInfo describe() override { return {w, h, stride, fourcc, 0, 0}; }
    int exportFd(VmbufInfo* i) override {
        if (exportErr) return exportErr;
        int fd = memfd_create("fake", MFD_CLOEXEC);
        if (fd < 0 || write(fd, mem.data(), mem.size()) != (ssize_t)mem.size()) abort();
        *i = describe();
        i->size = mem.size();
        return fd;
    }
    void markBgra() override { bgra = true; }
    int crc(uint32_t* out) override { return *out = expectCrc(), 0; }
    uint32_t expectCrc() const {
        uLong c = crc32(0, nullptr, 0);
        for (uint32_t y = 0; y < h; y++) c = crc32(c, &mem[(size_t)y * stride], w * bpp);
        return (uint32_t)c;
    }
};

struct FakeProvider : VmbufProvider {
    std::map<uint32_t, std::shared_ptr<FakeBuf>> cbs;
    std::shared_ptr<FakeBuf> lastTest;
    std::vector<int> fences;
    int fence(int fd) override {
        if (fences.size() >= 2) return -EOPNOTSUPP;
        return fences.push_back(fd), 0;
    }
    int find(uint32_t cb, std::shared_ptr<VmbufBuffer>* out) override {
        if (cb == 50) return -EOPNOTSUPP;
        if (cb == 51) return -ENOMEM;  // 协议里没有的错误码
        auto it = cbs.find(cb);
        if (it == cbs.end()) return -ENOENT;
        *out = it->second;
        return 0;
    }
    int testAlloc(uint32_t w, uint32_t h, uint32_t fourcc, std::shared_ptr<VmbufBuffer>* out) override {
        if (!w || !h || w > 8192 || h > 8192) return -EINVAL;
        if (w == 666) return -ENOMEM;
        *out = lastTest = std::make_shared<FakeBuf>(w, h, 4, fourcc);
        lastTest.reset();
        return 0;
    }
};

static int fdCount() {
    int n = 0;
    DIR* d = opendir("/proc/self/fd");
    while (readdir(d)) n++;
    closedir(d);
    return n;
}

struct Cli {
    int fd = -1;
    uint32_t seq = 100;
    int lastFds = 0;
    explicit Cli(const std::string& path) {
        fd = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
        sockaddr_un sun{};
        sun.sun_family = AF_UNIX;
        memcpy(sun.sun_path, path.data(), path.size());
        if (path[0] == '@') sun.sun_path[0] = 0;
        if (connect(fd, (sockaddr*)&sun, offsetof(sockaddr_un, sun_path) + path.size())) {
            close(fd);
            fd = -1;
            return;
        }
        timeval tv = {5, 0};
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    }
    ~Cli() { if (fd >= 0) close(fd); }
    bool raw(const void* p, size_t n, VmbufRep* r, int* got = nullptr) {
        if (send(fd, p, n, MSG_NOSIGNAL) != (ssize_t)n) return false;
        return recvRep(r, got);
    }
    bool recvRep(VmbufRep* r, int* got = nullptr) {
        alignas(cmsghdr) char ctl[CMSG_SPACE(8 * sizeof(int))];
        char buf[128];
        iovec iov = {buf, sizeof(buf)};
        msghdr mh{};
        mh.msg_iov = &iov;
        mh.msg_iovlen = 1;
        mh.msg_control = ctl;
        mh.msg_controllen = sizeof(ctl);
        ssize_t n = recvmsg(fd, &mh, MSG_CMSG_CLOEXEC);
        if (n != sizeof(VmbufRep)) return false;
        memcpy(r, buf, sizeof(*r));
        lastFds = 0;
        for (cmsghdr* cm = CMSG_FIRSTHDR(&mh); cm; cm = CMSG_NXTHDR(&mh, cm)) {
            int k = (cm->cmsg_len - CMSG_LEN(0)) / sizeof(int);
            for (int i = 0; i < k; i++) {
                int f;
                memcpy(&f, CMSG_DATA(cm) + i * sizeof(int), sizeof(f));
                if (got && lastFds == 0) *got = f;
                else close(f);
                lastFds++;
            }
        }
        return true;
    }
    VmbufRep call(uint32_t op, uint32_t cb, uint32_t w = 0, uint32_t h = 0, uint32_t f = 0, int* got = nullptr) {
        VmbufReq q{kVmbufMagic, op, ++seq, cb, w, h, f, 0};
        VmbufRep r{};
        CHECK(raw(&q, sizeof(q), &r, got));
        CHECK(r.magic == kVmbufMagic && r.op == op && r.seq == seq);
        CHECK(r.err <= 0);
        CHECK(r.err == 0 || lastFds == 0);
        return r;
    }
};

static bool waitFor(const std::function<bool()>& f) {
    for (int i = 0; i < 300; i++) {
        if (f()) return true;
        usleep(10000);
    }
    return false;
}

constexpr uint32_t AB24 = 0x34324241;

int main() {
    char dir[] = "/tmp/vmbufXXXXXX";
    if (!mkdtemp(dir)) return 1;
    const std::string path = std::string(dir) + "/s";
    FakeProvider prov;
    prov.cbs[7] = std::make_shared<FakeBuf>(67, 9, 4, AB24);
    prov.cbs[8] = std::make_shared<FakeBuf>(10, 10, 2, 0x36314752);
    prov.cbs[8]->exportErr = -EMFILE;
    auto s = std::make_unique<VmbufServer>(&prov, [](const char* m) { if (getenv("V")) fprintf(stderr, "%s\n", m); });
    const int fd0 = fdCount();

    // 起停的失败情形
    CHECK(s->start("") == -EINVAL);
    CHECK(s->start(nullptr) == -EINVAL);
    CHECK(s->start(std::string(200, 'x').c_str()) == -EINVAL);
    CHECK(s->start("/no/such/dir/s") == -ENOENT);
    {
        FILE* f = fopen(path.c_str(), "w");
        fputs("别删我", f);
        fclose(f);
        CHECK(s->start(path.c_str()) == -EADDRINUSE);
        struct stat st;
        CHECK(stat(path.c_str(), &st) == 0 && S_ISREG(st.st_mode));
        unlink(path.c_str());
    }
    s->stop();
    s->stop();
    CHECK(fdCount() == fd0);

    CHECK(s->start(path.c_str()) == 0);
    {
        Cli c(path);
        CHECK(c.fd >= 0);
        // GET
        int fd = -1;
        VmbufRep r = c.call(kVmbufGet, 7, 0, 0, 0, &fd);
        CHECK(r.err == 0 && c.lastFds == 1 && fd >= 0);
        CHECK(r.cb == 7 && r.width == 67 && r.height == 9 && r.stride == 512 && r.fourcc == AB24 && r.modifier == 0);
        CHECK(r.size == 512u * 9);
        std::vector<uint8_t> b(r.size);
        CHECK(pread(fd, b.data(), b.size(), 0) == (ssize_t)b.size() && b == prov.cbs[7]->mem);
        close(fd);
        // 编号里带 BGRA 记号：还是那一块，并且在取 fd 之前就告诉了它；不带的不许误认
        CHECK(!prov.cbs[7]->bgra);
        r = c.call(kVmbufGet, 7 | kVmbufCbBgra);
        CHECK(r.err == 0 && r.width == 67 && c.lastFds == 1 && prov.cbs[7]->bgra);
        CHECK(c.call(kVmbufGet, 999 | kVmbufCbBgra).err == -ENOENT);
        CHECK(c.call(kVmbufGet, 50 | kVmbufCbBgra).err == -EOPNOTSUPP);
        CHECK(c.call(kVmbufGet, 7 | 0xC0000000u).err == -ENOENT);
        CHECK(c.call(kVmbufGet, 7 | 0x80000000u).err == -ENOENT);
        CHECK(!vmbufIsBgra(kVmbufTestBase) && !vmbufIsBgra(0xFFFFFFFFu) && !vmbufIsBgra(1));
        // 错误
        CHECK(c.call(kVmbufGet, 999).err == -ENOENT);
        CHECK(c.call(kVmbufGet, 0).err == -ENOENT);
        CHECK(c.call(kVmbufGet, 50).err == -EOPNOTSUPP);
        CHECK(c.call(kVmbufGet, 51).err == -EIO);
        CHECK(c.call(kVmbufGet, 8).err == -EIO);
        CHECK(c.call(0, 7).err == -EINVAL);
        CHECK(c.call(0x13, 7).err == -EINVAL);
        CHECK(c.call(0xFFFFFFFF, 7).err == -EINVAL);
        // 坏报文：有回话、连接还能用
        VmbufReq q{0x12345678, 1, 5, 7, 0, 0, 0, 0};
        CHECK(c.raw(&q, sizeof(q), &r) && r.err == -EINVAL && r.magic == kVmbufMagic && r.seq == 5 && c.lastFds == 0);
        q.magic = kVmbufMagic;
        for (size_t n : {1, 4, 11, 31}) CHECK(c.raw(&q, n, &r) && r.err == -EINVAL && c.lastFds == 0);
        char big[4096] = {};
        memcpy(big, &q, sizeof(q));
        for (size_t n : {33, 64, 65, 4096}) CHECK(c.raw(big, n, &r) && r.err == -EINVAL && c.lastFds == 0);
        CHECK(c.call(kVmbufGet, 7).err == 0);
        // 请求里夹带 fd：不能漏在服务这边
        const int before = fdCount();
        for (int i = 0; i < 20; i++) {
            alignas(cmsghdr) char ctl[CMSG_SPACE(sizeof(int))] = {};
            iovec iov = {&q, sizeof(q)};
            msghdr mh{};
            mh.msg_iov = &iov;
            mh.msg_iovlen = 1;
            mh.msg_control = ctl;
            mh.msg_controllen = sizeof(ctl);
            cmsghdr* cm = CMSG_FIRSTHDR(&mh);
            cm->cmsg_level = SOL_SOCKET;
            cm->cmsg_type = SCM_RIGHTS;
            cm->cmsg_len = CMSG_LEN(sizeof(int));
            int one = 1;
            memcpy(CMSG_DATA(cm), &one, sizeof(one));
            CHECK(sendmsg(c.fd, &mh, 0) == sizeof(q));
            CHECK(c.recvRep(&r) && r.err == 0);
        }
        CHECK(waitFor([&] { return fdCount() == before; }));  // 服务发完回话才关它自己那份

        // 测试缓冲
        CHECK(c.call(kVmbufTestAlloc, 0, 0, 5, AB24).err == -EINVAL);
        CHECK(c.call(kVmbufTestAlloc, 0, 9000, 5, AB24).err == -EINVAL);
        CHECK(c.call(kVmbufTestAlloc, 0, 666, 5, AB24).err == -EIO);
        CHECK(c.call(kVmbufTestCheck, 12345).err == -ENOENT);
        CHECK(c.call(kVmbufTestCheck, 7).err == -ENOENT);  // 普通 ColorBuffer 不能当测试缓冲
        CHECK(c.call(kVmbufTestFree, 7).err == -ENOENT);
        std::vector<uint32_t> cbs;
        for (int i = 0; i < 16; i++) {
            r = c.call(kVmbufTestAlloc, 0, 33 + i, 7, AB24);
            CHECK(r.err == 0 && r.cb >= kVmbufTestBase && r.width == 33u + i && r.stride >= r.width * 4);
            for (uint32_t o : cbs) CHECK(o != r.cb);
            cbs.push_back(r.cb);
        }
        CHECK(c.call(kVmbufTestAlloc, 0, 33, 7, AB24).err == -ENOSPC);
        FakeBuf ref(35, 7, 4, AB24);
        r = c.call(kVmbufTestCheck, cbs[2]);
        CHECK(r.err == 0 && r.crc == ref.expectCrc());
        r = c.call(kVmbufGet, cbs[2], 0, 0, 0, &fd);
        CHECK(r.err == 0 && r.width == 35 && c.lastFds == 1);
        close(fd);
        CHECK(c.call(kVmbufTestFree, cbs[2]).err == 0);
        CHECK(c.call(kVmbufTestFree, cbs[2]).err == -ENOENT);
        CHECK(c.call(kVmbufGet, cbs[2]).err == -ENOENT);
        CHECK(c.call(kVmbufTestAlloc, 0, 33, 7, AB24).err == 0);
        CHECK(gLiveBufs == 2 + 16 + 1);
        // 别的连接看得到；它断开不影响这些缓冲
        { Cli d(path); CHECK(d.call(kVmbufTestCheck, cbs[3]).err == 0); }
        CHECK(c.call(kVmbufTestCheck, cbs[3]).err == 0);
    }
    // 断开就释放
    CHECK(waitFor([] { return gLiveBufs == 2; }));
    CHECK(waitFor([&] { return s->stats().find("conn=0 ") != std::string::npos; }));
    CHECK(s->stats().find("test_live=0") != std::string::npos);

    // 不收回话的客户：被关掉，不拖累别人
    {
        Cli bad(path), good(path);
        VmbufReq q{kVmbufMagic, kVmbufGet, 1, 999, 0, 0, 0, 0};
        timeval tv = {1, 0};
        setsockopt(bad.fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));
        int sent = 0;
        while (sent < 200000 && send(bad.fd, &q, sizeof(q), MSG_NOSIGNAL) == sizeof(q)) sent++;
        CHECK(sent > 0 && sent < 200000 && (errno == EPIPE || errno == ECONNRESET));
        CHECK(good.call(kVmbufGet, 7).err == 0);
    }
    // 超过 4 条连接：第 5 条要等，有人走了就轮到它
    {
        std::vector<std::unique_ptr<Cli>> v;
        for (int i = 0; i < 4; i++) {
            v.push_back(std::make_unique<Cli>(path));
            CHECK(v.back()->call(kVmbufGet, 7).err == 0);
        }
        Cli fifth(path);
        VmbufReq q{kVmbufMagic, kVmbufGet, 1, 7, 0, 0, 0, 0};
        CHECK(send(fifth.fd, &q, sizeof(q), 0) == sizeof(q));
        VmbufRep r;
        usleep(50000);
        CHECK(recv(fifth.fd, &r, sizeof(r), MSG_DONTWAIT) < 0 && errno == EAGAIN);
        v.pop_back();
        CHECK(fifth.recvRep(&r) && r.err == 0);
    }
    // 两条连接同时问 + 乱报文
    {
        std::vector<std::thread> t;
        for (int k = 0; k < 3; k++)
            t.emplace_back([&, k] {
                Cli c(path);
                std::mt19937 rng(k);
                VmbufRep r;
                for (int i = 0; i < 3000; i++) {
                    uint32_t w[16];
                    for (auto& x : w) x = rng() % 4 ? rng() % 70 : rng();
                    if (rng() % 8) w[0] = kVmbufMagic;
                    if (rng() % 2) w[1] = (uint32_t[]){1, 0x10, 0x11, 0x12}[rng() % 4];
                    if (!c.raw(w, rng() % 8 ? 32 : 1 + rng() % 64, &r) || r.magic != kVmbufMagic || r.err > 0) {
                        fprintf(stderr, "乱报文 %d/%d 出错 errno=%d\n", k, i, errno);
                        gFail++;
                        break;
                    }
                }
            });
        for (auto& x : t) x.join();
    }
    // FENCE：正好一个 fd 才收；不收的、多的、别的请求夹带的都关掉
    {
        auto count = [&](const char* k) { return atoi(strstr(s->stats().c_str(), k) + strlen(k)); };
        const int before = fdCount(), no = count(" fence_no=");
        Cli c(path);
        int p[2];
        CHECK(pipe(p) == 0);
        auto give = [&](uint32_t op, int n) {
            VmbufReq q{kVmbufMagic, op, 9, 7, 0, 0, 0, 0};
            alignas(cmsghdr) char ctl[CMSG_SPACE(8 * sizeof(int))] = {};
            iovec iov = {&q, sizeof(q)};
            msghdr mh{};
            mh.msg_iov = &iov, mh.msg_iovlen = 1;
            if (n) {
                mh.msg_control = ctl, mh.msg_controllen = CMSG_SPACE(n * sizeof(int));
                cmsghdr* cm = CMSG_FIRSTHDR(&mh);
                cm->cmsg_level = SOL_SOCKET, cm->cmsg_type = SCM_RIGHTS, cm->cmsg_len = CMSG_LEN(n * sizeof(int));
                for (int i = 0; i < n; i++) memcpy(CMSG_DATA(cm) + i * sizeof(int), &p[0], sizeof(int));
            }
            VmbufRep r{};
            CHECK(sendmsg(c.fd, &mh, 0) == sizeof(q) && recv(c.fd, &r, sizeof(r), 0) == sizeof(r) && r.seq == 9);
            return r.err;
        };
        CHECK(give(kVmbufFence, 0) == -EINVAL && give(kVmbufFence, 2) == -EINVAL && give(kVmbufFence, 8) == -EINVAL);
        CHECK(give(kVmbufFence, 1) == 0 && give(kVmbufFence, 1) == 0 && give(kVmbufFence, 1) == -EOPNOTSUPP);
        CHECK(give(kVmbufGet, 1) == 0 && give(kVmbufTestCheck, 3) == -ENOENT);
        CHECK(prov.fences.size() == 2);
        for (int f : prov.fences) { CHECK(fcntl(f, F_GETFD) == FD_CLOEXEC); close(f); }
        prov.fences.clear();
        CHECK(count(" fence=") == 2 && count(" fence_no=") - no == 4);
        close(p[0]), close(p[1]), close(c.fd), c.fd = -1;
        for (int i = 0; i < 200 && fdCount() > before; i++) usleep(1000);
        CHECK(fdCount() == before);
    }
    // 有连接、有测试缓冲时重来和停
    {
        Cli c(path);
        CHECK(c.call(kVmbufTestAlloc, 0, 8, 8, AB24).err == 0);
        CHECK(s->start(path.c_str()) == 0);
        CHECK(gLiveBufs == 2);
        char x;
        CHECK(recv(c.fd, &x, 1, 0) == 0);  // 老连接被关掉
        Cli d(path);
        CHECK(d.call(kVmbufGet, 7).err == 0);
        s->stop();
        CHECK(recv(d.fd, &x, 1, 0) == 0);
        CHECK(Cli(path).fd < 0);
        CHECK(access(path.c_str(), F_OK) != 0);
        CHECK(s->stats().find("listen=0 conn=0 ") == 0);
    }
    // 上次异常退出留下的 socket 文件
    {
        int f = socket(AF_UNIX, SOCK_SEQPACKET, 0);
        sockaddr_un sun{};
        sun.sun_family = AF_UNIX;
        strcpy(sun.sun_path, path.c_str());
        CHECK(bind(f, (sockaddr*)&sun, sizeof(sun)) == 0);
        close(f);
        CHECK(s->start(path.c_str()) == 0);
        CHECK(Cli(path).call(kVmbufGet, 7).err == 0);
        s->stop();
    }
    // 抽象名；反复起停
    const std::string abs = "@vmbuf-test-" + std::to_string(getpid());
    for (int i = 0; i < 50; i++) {
        CHECK(s->start(abs.c_str()) == 0);
        if (i % 2) CHECK(Cli(abs).call(kVmbufGet, 7).err == 0);
        if (i % 3) s->stop();
    }
    s.reset();
    CHECK(gLiveBufs == 2);
    CHECK(fdCount() == fd0);
    rmdir(dir);
    printf("vmbuf 协议：通过 %d，失败 %d\n", gPass, gFail);
    return gFail ? 1 : 0;
}
