/*
 * 两头对接：内核的 vmbuf_user.c 直接问渲染器的 vmbuf_server.cpp（真的 socket，缓冲是 memfd 顶替的）。
 * 两边各有自己的单元测试，这里只看它们说的是不是同一种话。
 */
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>

#include <string>

#include "vmbuf_server.h"
extern "C" {
#define _Static_assert static_assert
#include "vmbuf.h"
}

#define CHECK(c) do { if (!(c)) { printf("FAIL %s:%d: %s\n", __FILE__, __LINE__, #c); exit(1); } } while (0)

static constexpr uint32_t AB24 = 0x34324241;

struct Buf : VmbufBuffer {
    uint32_t w, h;
    Buf(uint32_t w, uint32_t h) : w(w), h(h) {}
    VmbufInfo describe() override { return {w, h, (w * 4 + 63) & ~63u, AB24, 0, 0}; }
    int exportFd(VmbufInfo* i) override {
        *i = describe();
        i->size = (uint64_t)i->stride * h;
        int fd = memfd_create("interop", MFD_CLOEXEC);
        CHECK(fd >= 0 && !ftruncate(fd, i->size));
        return fd;
    }
    int crc(uint32_t* out) override { return *out = w * 1000 + h, 0; }
};

static int gFence = -1;

struct Provider : VmbufProvider {
    int find(uint32_t cb, std::shared_ptr<VmbufBuffer>* out) override {
        if (cb == 50) return -EOPNOTSUPP;
        if (cb == 51) return -ENOMEM;
        if (cb != 1) return -ENOENT;
        *out = std::make_shared<Buf>(1440, 3200);
        return 0;
    }
    int testAlloc(uint32_t w, uint32_t h, uint32_t f, std::shared_ptr<VmbufBuffer>* out) override {
        if (!w || !h || f != AB24) return -EINVAL;
        *out = std::make_shared<Buf>(w, h);
        return 0;
    }
    int fence(int f) override {
        if (gFence >= 0) return -EOPNOTSUPP;
        return gFence = f, 0;
    }
};

static void relax() { usleep(100); }

static vmbuf_rep rep;
static int fd;

static int ask(uint32_t op, uint32_t cb, uint32_t w = 0, uint32_t h = 0, uint32_t f = 0, int give = -1) {
    vmbuf_req q{};
    q.op = op;
    q.cb = cb;
    q.width = w;
    q.height = h;
    q.fourcc = f;
    int err = vmbuf_user_call(&q, give, &rep, &fd, relax);
    CHECK(err <= 0);
    CHECK((err || rep.err || op != VMBUF_OP_GET) == (fd < 0));
    return err ? err : rep.err;
}

int main() {
    const char* tmp = getenv("TMPDIR");
    std::string path = std::string(tmp ? tmp : "/tmp") + "/vmbuf-interop-" + std::to_string(getpid());
    Provider p;
    VmbufServer s(&p, [](const char*) {});

    CHECK(!vmbuf_user_init(path.c_str()));
    CHECK(!s.start(path.c_str()));

    CHECK(ask(VMBUF_OP_GET, 1) == 0);
    CHECK(rep.cb == 1 && rep.width == 1440 && rep.height == 3200 && rep.stride == 5760 && rep.fourcc == AB24);
    CHECK(rep.size == 5760u * 3200 && lseek(fd, 0, SEEK_END) == (off_t)rep.size);
    CHECK(fcntl(fd, F_GETFD) & FD_CLOEXEC);
    close(fd);
    CHECK(ask(VMBUF_OP_GET, 2) == -ENOENT);
    CHECK(ask(VMBUF_OP_GET, 50) == -EOPNOTSUPP);
    CHECK(ask(VMBUF_OP_GET, 51) == -EIO);

    CHECK(ask(VMBUF_OP_TEST_ALLOC, 0, 0, 5, AB24) == -EINVAL);
    CHECK(ask(VMBUF_OP_TEST_ALLOC, 0, 64, 48, AB24) == 0);
    uint32_t cb = rep.cb;
    CHECK(cb);
    CHECK(ask(VMBUF_OP_GET, cb) == 0 && rep.width == 64 && rep.height == 48);
    close(fd);
    CHECK(ask(VMBUF_OP_TEST_CHECK, cb) == 0 && rep.crc == 64048);
    CHECK(ask(VMBUF_OP_TEST_FREE, cb) == 0);
    CHECK(ask(VMBUF_OP_TEST_CHECK, cb) == -ENOENT);
    CHECK(ask(VMBUF_OP_TEST_FREE, cb) == -ENOENT);
    for (int i = 0; i < kVmbufMaxTests; i++) CHECK(ask(VMBUF_OP_TEST_ALLOC, 0, 8, 8, AB24) == 0);
    CHECK(ask(VMBUF_OP_TEST_ALLOC, 0, 8, 8, AB24) == -ENOSPC);

    /* 栅栏：交过去的是同一个文件，自己那份还在；不收就说不收，没带是参数错 */
    int pp[2];
    char c;
    CHECK(!pipe(pp));
    CHECK(ask(VMBUF_OP_FENCE, 0, 0, 0, 0, pp[1]) == 0 && gFence >= 0);
    CHECK(write(gFence, "a", 1) == 1 && read(pp[0], &c, 1) == 1 && c == 'a');
    CHECK(ask(VMBUF_OP_FENCE, 0, 0, 0, 0, pp[1]) == -EOPNOTSUPP);
    CHECK(ask(VMBUF_OP_FENCE, 0) == -EINVAL);
    CHECK(write(pp[1], "b", 1) == 1);
    close(pp[0]), close(pp[1]), close(gFence);

    /* 渲染器重启：下一问自己重连，测试缓冲跟着旧连接没了 */
    s.stop();
    int err = ask(VMBUF_OP_GET, 1);
    CHECK(err == -ENOENT || err == -ECONNREFUSED);
    CHECK(!s.start(path.c_str()));
    CHECK(ask(VMBUF_OP_GET, 1) == 0);
    close(fd);
    CHECK(ask(VMBUF_OP_TEST_CHECK, cb) == -ENOENT);
    s.stop();
    unlink(path.c_str());
    printf("ok: 和 android/gfx/vmbuf_server.cpp 对接\n");
    return 0;
}
