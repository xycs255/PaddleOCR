#include "vmbuf_server.h"

#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <stdarg.h>
#include <stddef.h>
#include <stdio.h>
#include <string.h>
#include <sys/eventfd.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <unistd.h>

namespace {

// 内核那边只有一条连接，断了会重连一次；多留几条是给旧连接还没收到关闭通知、自检程序直连用的
constexpr size_t kMaxClients = 4;

int listenUnix(const char* path) {
    const size_t n = path ? strlen(path) : 0;
    sockaddr_un sun{};
    sun.sun_family = AF_UNIX;
    if (n < 2 || n >= sizeof(sun.sun_path)) return -EINVAL;
    memcpy(sun.sun_path, path, n);
    if (path[0] == '@') {
        sun.sun_path[0] = '\0';
    } else {
        // 上次没删掉的 socket；别的东西不动，让 bind 报错
        struct stat st;
        if (lstat(path, &st) == 0 && S_ISSOCK(st.st_mode)) unlink(path);
    }
    int fd = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
    if (fd < 0) return -errno;
    if (bind(fd, (sockaddr*)&sun, offsetof(sockaddr_un, sun_path) + n) < 0 || listen(fd, 4) < 0) {
        int err = -errno;
        close(fd);
        return err;
    }
    return fd;
}

}  // namespace

void VmbufServer::logf(const char* fmt, ...) {
    char msg[512];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(msg, sizeof(msg), fmt, ap);
    va_end(ap);
    if (mLog) mLog(msg);
}

int VmbufServer::start(const char* path) {
    std::lock_guard<std::mutex> lock(mLock);
    stopLocked();
    int lfd = listenUnix(path);
    if (lfd < 0) {
        logf("vmbuf：监听 %s 失败：%s", path ? path : "(空)", strerror(-lfd));
        return lfd;
    }
    int wake = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
    if (wake < 0) {
        int err = -errno;
        close(lfd);
        return err;
    }
    mPath = path;
    mWakeFd = wake;
    mListening = true;
    try {
        mThread = std::thread([this, lfd, wake] { run(lfd, wake); });
    } catch (...) {  // 线程数到上限：当成启动失败，不能让异常把 App 带走
        close(lfd);
        close(wake);
        mWakeFd = -1;
        mListening = false;
        if (path[0] != '@') unlink(path);
        return -EAGAIN;
    }
    logf("vmbuf：在 %s 等虚拟机内核连接", path);
    return 0;
}

void VmbufServer::stop() {
    std::lock_guard<std::mutex> lock(mLock);
    stopLocked();
}

void VmbufServer::stopLocked() {
    if (!mThread.joinable()) return;
    uint64_t one = 1;
    while (write(mWakeFd, &one, sizeof(one)) < 0 && errno == EINTR) {}
    mThread.join();
    close(mWakeFd);
    mWakeFd = -1;
    if (mPath[0] != '@') unlink(mPath.c_str());
    logf("vmbuf：已停");
}

void VmbufServer::run(int listenFd, int wakeFd) {
    pthread_setname_np(pthread_self(), "vmgfx-vmbuf");
    std::vector<Client> clients;
    while (true) {
        std::vector<pollfd> p;
        p.push_back({wakeFd, POLLIN, 0});
        // 连满了就先不收，等有人断开
        p.push_back({clients.size() < kMaxClients ? listenFd : -1, POLLIN, 0});
        for (const Client& c : clients) p.push_back({c.fd, POLLIN, 0});
        if (poll(p.data(), p.size(), -1) < 0) {
            if (errno == EINTR) continue;
            logf("vmbuf：poll 失败：%s", strerror(errno));
            break;
        }
        if (p[0].revents) break;
        // 先处理老连接再收新的：下标和 p 对得上
        for (size_t i = clients.size(); i-- > 0;) {
            if (!p[2 + i].revents || serveOne(clients[i], clients)) continue;
            close(clients[i].fd);
            mTests -= clients[i].tests.size();
            const size_t freed = clients[i].tests.size();
            clients.erase(clients.begin() + i);  // 测试缓冲随它释放
            mConnected--;
            logf("vmbuf：连接断开（剩 %zu 条，释放测试缓冲 %zu 块）", clients.size(), freed);
        }
        if (p[1].revents & (POLLERR | POLLNVAL)) break;
        if (p[1].revents) acceptOne(listenFd, clients);
    }
    for (Client& c : clients) {
        close(c.fd);
        mTests -= c.tests.size();
        mConnected--;
    }
    close(listenFd);
    mListening = false;
}

void VmbufServer::acceptOne(int listenFd, std::vector<Client>& clients) {
    int fd = accept4(listenFd, nullptr, nullptr, SOCK_CLOEXEC | SOCK_NONBLOCK);
    if (fd < 0) return;  // 对方已经走了，或者 fd 用完（下一轮再试）
    // 抽象名谁都能连：只认同一个用户（虚拟机的进程就是本 App 起的）
    ucred cred{};
    socklen_t len = sizeof(cred);
    if (getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &cred, &len) < 0 || cred.uid != getuid()) {
        logf("vmbuf：拒绝用户 %d 的连接", (int)cred.uid);
        close(fd);
        return;
    }
    clients.push_back({fd, {}});
    mAccepted++;
    mConnected++;
    logf("vmbuf：第 %u 条连接（pid %d）", mAccepted.load(), (int)cred.pid);
}

// 收一条、回一条。返回 false = 关掉这条连接
bool VmbufServer::serveOne(Client& c, std::vector<Client>& all) {
    // 比请求大一点的缓冲：过长的报文要认得出来。fd 只有 FENCE 带，正好一个；多出来的内核会替我们丢掉（MSG_CTRUNC）
    alignas(8) char buf[64] = {};
    alignas(cmsghdr) char got[CMSG_SPACE(2 * sizeof(int))] = {};
    iovec iov = {buf, sizeof(buf)};
    msghdr mh{};
    mh.msg_iov = &iov;
    mh.msg_iovlen = 1;
    mh.msg_control = got;
    mh.msg_controllen = sizeof(got);
    ssize_t n = recvmsg(c.fd, &mh, MSG_DONTWAIT | MSG_CMSG_CLOEXEC);
    if (n < 0) return errno == EINTR || errno == EAGAIN;
    int sent = -1, nsent = 0;
    for (cmsghdr* cm = CMSG_FIRSTHDR(&mh); cm; cm = CMSG_NXTHDR(&mh, cm)) {
        if (cm->cmsg_level != SOL_SOCKET || cm->cmsg_type != SCM_RIGHTS) continue;
        for (size_t i = 0; i + sizeof(int) <= cm->cmsg_len - CMSG_LEN(0); i += sizeof(int)) {
            int f;
            memcpy(&f, CMSG_DATA(cm) + i, sizeof(f));
            if (nsent++) close(f);
            else sent = f;
        }
    }
    if (n == 0) return false;

    VmbufReq q{};
    memcpy(&q, buf, n < (ssize_t)sizeof(q) ? n : sizeof(q));
    VmbufRep r{};
    r.magic = kVmbufMagic;
    r.op = q.op;
    r.seq = q.seq;
    int fd = -1;
    if (n != (ssize_t)sizeof(q) || (mh.msg_flags & MSG_TRUNC) || q.magic != kVmbufMagic) {
        r.err = -EINVAL;
    } else if (q.op == kVmbufFence) {
        r.err = nsent != 1 || (mh.msg_flags & MSG_CTRUNC) ? -EINVAL : mProvider->fence(sent);
        if (!r.err) sent = -1;
        (r.err ? mFenceNo : mFence)++;
    } else {
        r.err = handle(c, all, q, &r, &fd);
    }
    if (sent >= 0) close(sent);
    switch (q.op == kVmbufFence && r.err != -EINVAL ? 0 : r.err) {  // 不收栅栏不是出错
        case 0: break;
        case -ENOENT: mNoEnt++; break;
        case -EOPNOTSUPP: mNotAhb++; break;
        case -EINVAL: mInval++; break;
        case -ENOSPC: mNoSpace++; break;
        default: mIo++; break;
    }
    if (r.err && (q.op != kVmbufFence || r.err == -EINVAL)) {
        // 前几次和之后每 1000 次记一条，免得被打爆
        uint64_t total = mNoEnt + mNotAhb + mInval + mNoSpace + mIo;
        if (total <= 8 || total % 1000 == 0) {
            logf("vmbuf：拒绝第 %llu 次：op=0x%x cb=%u %ux%u fourcc=0x%x → %s", (unsigned long long)total,
                 q.op, q.cb, q.width, q.height, q.fourcc, strerror(-r.err));
        }
    }

    alignas(cmsghdr) char ctl[CMSG_SPACE(sizeof(int))] = {};
    iov = {&r, sizeof(r)};
    mh = {};
    mh.msg_iov = &iov;
    mh.msg_iovlen = 1;
    if (fd >= 0) {
        mh.msg_control = ctl;
        mh.msg_controllen = sizeof(ctl);
        cmsghdr* cm = CMSG_FIRSTHDR(&mh);
        cm->cmsg_level = SOL_SOCKET;
        cm->cmsg_type = SCM_RIGHTS;
        cm->cmsg_len = CMSG_LEN(sizeof(int));
        memcpy(CMSG_DATA(cm), &fd, sizeof(int));
    }
    ssize_t w;
    do {
        // 不等：一问一答，对方不收就是它坏了，不能让别的连接陪着卡住
        w = sendmsg(c.fd, &mh, MSG_NOSIGNAL | MSG_DONTWAIT);
    } while (w < 0 && errno == EINTR);
    const int sendErr = w < 0 ? errno : 0;
    if (fd >= 0) close(fd);
    if (w != (ssize_t)sizeof(r)) {
        logf("vmbuf：回话发不出去（%s），关掉这条连接", strerror(sendErr));
        return false;
    }
    return true;
}

int VmbufServer::handle(Client& c, std::vector<Client>& all, const VmbufReq& q, VmbufRep* r, int* fd) {
    auto fill = [r](uint32_t cb, const VmbufInfo& i) {
        r->cb = cb;
        r->width = i.width;
        r->height = i.height;
        r->stride = i.stride;
        r->fourcc = i.fourcc;
        r->modifier = i.modifier;
        r->size = i.size;
    };
    // 协议里没有的错误码（分配失败、锁不上……）一律 -EIO，真正的原因记日志
    auto io = [this](const char* what, uint32_t cb, int err) {
        logf("vmbuf：%s（cb=%u）失败：%s", what, cb, strerror(-err));
        return -EIO;
    };
    // 测试缓冲谁建的都能用：虚拟机里几个进程共用内核的一条连接，本来就分不开
    auto findTest = [&all](uint32_t cb) -> std::shared_ptr<VmbufBuffer> {
        for (Client& k : all)
            for (Client::Test& t : k.tests)
                if (t.cb == cb) return t.buffer;
        return nullptr;
    };

    switch (q.op) {
        case kVmbufGet: {
            const bool bgra = vmbufIsBgra(q.cb);
            const uint32_t cb = bgra ? q.cb & ~kVmbufCbBgra : q.cb;
            std::shared_ptr<VmbufBuffer> b = findTest(cb);
            if (!b) {
                int err = mProvider->find(cb, &b);
                if (err == -ENOENT || err == -EOPNOTSUPP) return err;
                if (err || !b) return io("查找", cb, err ? err : -EIO);
            }
            if (bgra) b->markBgra();
            VmbufInfo info;
            int got = b->exportFd(&info);
            if (got < 0) return io("取 dma-buf", cb, got);
            *fd = got;
            fill(q.cb, info);
            mGet++;
            return 0;
        }
        case kVmbufTestAlloc: {
            if (mTests >= (uint32_t)kVmbufMaxTests) return -ENOSPC;
            std::shared_ptr<VmbufBuffer> b;
            int err = mProvider->testAlloc(q.width, q.height, q.fourcc, &b);
            if (err == -EINVAL) return err;
            if (err || !b) return io("分配测试缓冲", 0, err ? err : -EIO);
            uint32_t cb;
            do {
                cb = kVmbufTestBase + (mNextTest++ & 0xFFFF);
            } while (findTest(cb));
            c.tests.push_back({cb, b});
            mTests++;
            fill(cb, b->describe());
            mTestAlloc++;
            return 0;
        }
        case kVmbufTestCheck: {
            auto b = findTest(q.cb);
            if (!b) return -ENOENT;
            int err = b->crc(&r->crc);
            if (err) return io("读测试缓冲", q.cb, err);
            fill(q.cb, b->describe());
            mTestCheck++;
            return 0;
        }
        case kVmbufTestFree: {
            for (Client& k : all) {
                for (size_t i = 0; i < k.tests.size(); i++) {
                    if (k.tests[i].cb != q.cb) continue;
                    k.tests.erase(k.tests.begin() + i);
                    mTests--;
                    r->cb = q.cb;
                    mTestFree++;
                    return 0;
                }
            }
            return -ENOENT;
        }
        default:
            return -EINVAL;
    }
}

std::string VmbufServer::stats() const {
    char b[512];
    snprintf(b, sizeof(b),
             "listen=%d conn=%u conns=%u get=%llu enoent=%llu notahb=%llu einval=%llu eio=%llu enospc=%llu "
             "test_alloc=%llu test_check=%llu test_free=%llu test_live=%u fence=%llu fence_no=%llu",
             mListening.load() ? 1 : 0, mConnected.load(), mAccepted.load(), (unsigned long long)mGet.load(),
             (unsigned long long)mNoEnt.load(), (unsigned long long)mNotAhb.load(),
             (unsigned long long)mInval.load(), (unsigned long long)mIo.load(),
             (unsigned long long)mNoSpace.load(), (unsigned long long)mTestAlloc.load(),
             (unsigned long long)mTestCheck.load(), (unsigned long long)mTestFree.load(), mTests.load(), (unsigned long long)mFence.load(),
             (unsigned long long)mFenceNo.load());
    return b;
}
