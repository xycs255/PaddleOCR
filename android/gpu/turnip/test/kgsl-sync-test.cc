// tu_kgsl_sync.h（补丁里从 tu_knl_kgsl.cc 拆出来的合并 / 等待逻辑）的主机测试。
// kgsl、sync_file 都是假的：时间戳是一个计数，栅栏是 eventfd（「已信号」= 可读），合并出来的 fd 由假内核在依赖都信号后点亮。
// 假内核能按次数注入错误，每个用例结束都查：没有漏 fd、没有重复关 fd。
// 编译和运行见 ../check.sh

#include <assert.h>
#include <pthread.h>
#include <signal.h>
#include <stdarg.h>
#include <stdio.h>
#include <sys/eventfd.h>
#include <sys/ioctl.h>
#include <sys/time.h>
#include <time.h>

#include <map>
#include <set>
#include <thread>
#include <vector>

/* ---- 被测代码用到的驱动类型，只留它碰的成员 ---- */
#define TU_DEVICE_H
#define TU_QUEUE_H
typedef enum VkResult {
	VK_SUCCESS = 0,
	VK_NOT_READY = 1,
	VK_TIMEOUT = 2,
	VK_ERROR_OUT_OF_HOST_MEMORY = -1,
	VK_ERROR_DEVICE_LOST = -4,
	VK_ERROR_TOO_MANY_OBJECTS = -10,
} VkResult;
struct vk_object_base { int unused; };
struct vk_device { volatile int lost; };
struct tu_device {
	struct vk_device vk;
	int fd;
	pthread_mutex_t submit_mutex;
	pthread_cond_t timeline_cond;
};
struct tu_queue {
	struct tu_device *device;
	uint32_t msm_queue_id;
};
static bool vk_device_is_lost_no_report(struct vk_device *d) { return d->lost != 0; }
static VkResult vk_device_set_lost(struct vk_device *d, const char *, ...)
{
	d->lost = 1;
	return VK_ERROR_DEVICE_LOST;
}

/* ---- 假内核 ---- */
static int fake_ioctl(int fd, unsigned long req, void *arg);
static int fake_sync_wait(int fd, int timeout_ms);
static int fake_sync_merge(const char *name, int a, int b);
static int fake_dup(int fd);
static int fake_close(int fd);
#include "util/libsync.h"
#include "util/os_file.h"
#include "util/os_time.h"
#include "util/timespec.h"
#include "util/log.h"
#define ioctl(fd, req, arg) fake_ioctl(fd, req, arg)
#define sync_wait fake_sync_wait
#define sync_merge fake_sync_merge
#define os_dupfd_cloexec fake_dup
#define close fake_close
#include "tu_kgsl_sync.h"
#undef ioctl
#undef close
#undef sync_wait
#undef sync_merge
#undef os_dupfd_cloexec

extern "C" void mesa_log(enum mesa_log_level, const char *, const char *, ...) {}
extern "C" int64_t os_time_get_nano(void)
{
	struct timespec t;
	clock_gettime(CLOCK_MONOTONIC, &t);
	return t.tv_sec * 1000000000ll + t.tv_nsec;
}

struct cond { int ctx; uint32_t ts; }; /* ctx < 0：外来栅栏，编号 = ts */
static pthread_mutex_t K = PTHREAD_MUTEX_INITIALIZER; /* 递归不需要：入口处加锁，内部函数不加 */
static std::map<int, uint32_t> retired;               /* 上下文 → 已退休的时间戳 */
static std::set<uint32_t> foreign_done;
static std::map<int, std::set<std::pair<int, uint32_t>>> fence; /* 活着的 fd → 它等的条件 */
static int fail_event, fail_dup, fail_merge, fail_wait_errno, fail_read, eintr_wait, infinite_wait_seen;
static int n_event, n_merge;
static unsigned last_wait_ms;

static bool cond_done(const std::pair<int, uint32_t> &c)
{
	return c.first < 0 ? foreign_done.count(c.second) != 0 : (int32_t)(retired[c.first] - c.second) >= 0;
}
static bool fence_done(int fd)
{
	for (auto &c : fence.at(fd))
		if (!cond_done(c))
			return false;
	return true;
}
static void light(void)
{
	for (auto &f : fence)
		if (fence_done(f.first)) {
			uint64_t one = 1;
			struct pollfd p = { f.first, POLLIN, 0 };
			if (poll(&p, 1, 0) == 0)
				assert(write(f.first, &one, 8) == 8);
		}
}
static int new_fence(const std::set<std::pair<int, uint32_t>> &conds)
{
	int fd = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
	assert(fd >= 0);
	fence[fd] = conds;
	light();
	return fd;
}
static int foreign_fence(uint32_t id)
{
	pthread_mutex_lock(&K);
	int fd = new_fence({ { -1, id } });
	pthread_mutex_unlock(&K);
	return fd;
}
static void retire(int ctx, uint32_t ts)
{
	pthread_mutex_lock(&K);
	retired[ctx] = ts;
	light();
	pthread_mutex_unlock(&K);
}
static void signal_foreign(uint32_t id)
{
	pthread_mutex_lock(&K);
	foreign_done.insert(id);
	light();
	pthread_mutex_unlock(&K);
}

static int err(int e) { errno = e; return -1; }

static int fake_ioctl(int, unsigned long req, void *arg)
{
	if (req == IOCTL_KGSL_TIMESTAMP_EVENT) {
		auto *e = (struct kgsl_timestamp_event *)arg;
		assert(e->type == KGSL_TIMESTAMP_EVENT_FENCE && e->len == 4);
		n_event++;
		if (fail_event && fail_event-- > 0)
			return err(EMFILE); /* 注意：不写 *priv，跟内核一样 */
		pthread_mutex_lock(&K);
		*(int *)e->priv = new_fence({ { (int)e->context_id, e->timestamp } });
		pthread_mutex_unlock(&K);
		return 0;
	}
	if (req == IOCTL_KGSL_CMDSTREAM_READTIMESTAMP_CTXTID) {
		auto *r = (struct kgsl_cmdstream_readtimestamp_ctxtid *)arg;
		if (fail_read)
			return err(ENOTTY);
		assert(r->type == KGSL_TIMESTAMP_RETIRED);
		pthread_mutex_lock(&K);
		r->timestamp = retired[r->context_id];
		pthread_mutex_unlock(&K);
		return 0;
	}
	if (req == IOCTL_KGSL_DEVICE_WAITTIMESTAMP_CTXTID) {
		auto *w = (struct kgsl_device_waittimestamp_ctxtid *)arg;
		last_wait_ms = w->timeout;
		if (fail_wait_errno)
			return err(fail_wait_errno);
		if (eintr_wait && eintr_wait-- > 0)
			return err(EINTR);
		if (w->timeout == 0 || w->timeout > INT_MAX)
			infinite_wait_seen++; /* 真内核里 0 也是无限等 */
		int64_t end = w->timeout == 0 || w->timeout > INT_MAX ? INT64_MAX : os_time_get_nano() + w->timeout * 1000000ll;
		for (;;) {
			pthread_mutex_lock(&K);
			bool ok = cond_done({ (int)w->context_id, w->timestamp });
			pthread_mutex_unlock(&K);
			if (ok)
				return 0;
			if (os_time_get_nano() >= end)
				return err(ETIMEDOUT);
			usleep(200);
		}
	}
	assert(!"没想到的 ioctl");
	return -1;
}
static int fake_sync_wait(int fd, int timeout_ms)
{
	struct pollfd p = { fd, POLLIN, 0 };
	int r;
	do {
		r = poll(&p, 1, timeout_ms);
	} while (r < 0 && errno == EINTR);
	if (r > 0 && (p.revents & (POLLERR | POLLNVAL)))
		return err(EINVAL);
	return r > 0 ? 0 : err(r == 0 ? ETIME : errno);
}
static int fake_sync_merge(const char *, int a, int b)
{
	n_merge++;
	if (fail_merge && fail_merge-- > 0)
		return err(ENOMEM);
	pthread_mutex_lock(&K);
	int r;
	if (!fence.count(a) || !fence.count(b)) {
		r = err(EBADF);
	} else {
		auto c = fence[a];
		c.insert(fence[b].begin(), fence[b].end());
		r = new_fence(c);
	}
	pthread_mutex_unlock(&K);
	return r;
}
static int fake_dup(int fd)
{
	if (fail_dup && fail_dup-- > 0)
		return err(EMFILE);
	pthread_mutex_lock(&K);
	int r = fence.count(fd) ? new_fence(fence[fd]) : err(EBADF);
	pthread_mutex_unlock(&K);
	return r;
}
static int fake_close(int fd)
{
	pthread_mutex_lock(&K);
	size_t n = fence.erase(fd);
	pthread_mutex_unlock(&K);
	if (!n) {
		fprintf(stderr, "关了不属于自己的 fd %d\n", fd);
		abort();
	}
	return close(fd);
}

/* ---- 用例 ---- */
static struct tu_device dev = { { 0 }, 99, PTHREAD_MUTEX_INITIALIZER, {} };
static struct tu_queue q1 = { &dev, 1 }, q2 = { &dev, 2 };
static int fails, checks;
#define CHECK(x)                                                              \
	do {                                                                  \
		checks++;                                                     \
		if (!(x)) {                                                   \
			fails++;                                              \
			fprintf(stderr, "%s:%d 不对：%s\n", cur, __LINE__, #x); \
		}                                                             \
	} while (0)
static const char *cur = "";

static struct kgsl_syncobj TS(struct tu_queue *q, uint32_t t)
{
	struct kgsl_syncobj s = {};
	kgsl_syncobj_init(&s, true);
	s.state = KGSL_SYNCOBJ_STATE_TS;
	s.queue = q;
	s.timestamp = t;
	return s;
}
static struct kgsl_syncobj FD(uint32_t id)
{
	struct kgsl_syncobj s = {};
	kgsl_syncobj_init(&s, false);
	kgsl_syncobj_import(&s, foreign_fence(id));
	return s;
}
static struct kgsl_syncobj ST(bool sig)
{
	struct kgsl_syncobj s = {};
	kgsl_syncobj_init(&s, sig);
	return s;
}
static uint64_t in_ms(int ms) { return os_time_get_nano() + ms * 1000000ull; }
static double ms_since(int64_t t) { return (os_time_get_nano() - t) / 1e6; }

struct Case {
	std::vector<struct kgsl_syncobj> v;
	Case(const char *name, std::vector<struct kgsl_syncobj> o) : v(o)
	{
		cur = name;
		reset();
	}
	static void reset()
	{
		fail_event = fail_dup = fail_merge = fail_wait_errno = fail_read = eintr_wait = 0;
		infinite_wait_seen = n_event = n_merge = 0;
		dev.vk.lost = 0;
	}
	struct kgsl_syncobj merge()
	{
		std::vector<const struct kgsl_syncobj *> p;
		for (auto &s : v)
			p.push_back(&s);
		return kgsl_syncobj_merge(&dev, p.data(), p.size());
	}
	VkResult any(uint64_t abs)
	{
		std::vector<struct kgsl_syncobj *> p;
		for (auto &s : v)
			p.push_back(&s);
		return kgsl_syncobj_wait_any(&dev, p.data(), p.size(), abs);
	}
	~Case()
	{
		for (auto &s : v)
			kgsl_syncobj_destroy(&s);
		if (!fence.empty()) {
			fails++;
			fprintf(stderr, "%s 漏了 %zu 个 fd\n", cur, fence.size());
			for (auto &f : fence)
				close(f.first);
			fence.clear();
		}
		checks++;
		pthread_mutex_lock(&K);
		retired.clear();
		foreign_done.clear();
		pthread_mutex_unlock(&K);
	}
};

static bool signaled(struct kgsl_syncobj *s) { return kgsl_syncobj_wait(&dev, s, 0) == VK_SUCCESS; }

static void test_merge()
{
	{
		Case c("merge: 空", {});
		auto m = c.merge();
		CHECK(m.state == KGSL_SYNCOBJ_STATE_SIGNALED);
	}
	{
		Case c("merge: 同队列取最晚（含回绕）", { TS(&q1, 0xfffffff0u), ST(true), TS(&q1, 5), TS(&q1, 0xffffffffu) });
		auto m = c.merge();
		CHECK(m.state == KGSL_SYNCOBJ_STATE_TS && m.timestamp == 5 && m.queue == &q1);
		CHECK(n_event == 0 && n_merge == 0);
	}
	/* 上游在这几种组合里把 -1 或别人的 fd 交给 sync_merge，或者把 FD 对象当时间戳转 */
	for (int order = 0; order < 3; order++) {
		std::vector<struct kgsl_syncobj> v;
		if (order == 0)
			v = { TS(&q1, 3), TS(&q2, 4) };
		else if (order == 1)
			v = { TS(&q1, 3), FD(7) };
		else
			v = { FD(7), TS(&q1, 3) };
		Case c(order == 0 ? "merge: 两个队列" : order == 1 ? "merge: TS+FD" : "merge: FD+TS", v);
		auto m = c.merge();
		CHECK(m.state == KGSL_SYNCOBJ_STATE_FD && m.fd >= 0);
		CHECK(!signaled(&m));
		retire(1, 3);
		CHECK(!signaled(&m)); /* 只有一半完了 */
		retire(2, 4);
		signal_foreign(7);
		CHECK(signaled(&m));
		kgsl_syncobj_destroy(&m);
	}
	{
		Case c("merge: 混合很多个", { FD(1), TS(&q1, 9), FD(2), ST(true), TS(&q2, 1), TS(&q1, 8), FD(3) });
		auto m = c.merge();
		CHECK(m.state == KGSL_SYNCOBJ_STATE_FD);
		signal_foreign(1), signal_foreign(2), retire(1, 9), retire(2, 1);
		CHECK(!signaled(&m));
		signal_foreign(3);
		CHECK(signaled(&m));
		kgsl_syncobj_destroy(&m);
	}
	{
		Case c("merge: 单个 FD 必须是自己的副本", { FD(1) });
		auto m = c.merge();
		CHECK(m.state == KGSL_SYNCOBJ_STATE_FD && m.fd != c.v[0].fd);
		kgsl_syncobj_destroy(&m);
	}
	{
		Case c("merge: 没有负载的不算（上游断言）", { ST(false), TS(&q1, 3) });
		auto m = c.merge();
		CHECK(m.state == KGSL_SYNCOBJ_STATE_TS && m.timestamp == 3);
	}
	/* 出错时改成在 CPU 上等：返回时那一半必须真的完了 */
	for (int mode = 0; mode < 4; mode++) {
		static const char *names[] = { "merge 失败", "取栅栏失败（已有的一边）", "取栅栏失败（新来的一边）", "dup 失败" };
		std::vector<struct kgsl_syncobj> v;
		if (mode == 0)
			v = { FD(1), FD(2) };
		else if (mode == 1)
			v = { TS(&q1, 3), FD(2) };
		else if (mode == 2)
			v = { FD(2), TS(&q1, 3) };
		else
			v = { FD(1) };
		Case c(names[mode], v);
		fail_merge = mode == 0;
		fail_event = mode == 1 || mode == 2;
		fail_dup = mode == 3;
		std::thread t([&] { usleep(30000); signal_foreign(mode == 0 ? 2 : 1); retire(1, 3); });
		int64_t t0 = os_time_get_nano();
		auto m = c.merge();
		CHECK(ms_since(t0) >= 25);
		t.join();
		if (mode == 3) {
			CHECK(m.state == KGSL_SYNCOBJ_STATE_SIGNALED);
		} else {
			CHECK(m.state == KGSL_SYNCOBJ_STATE_FD && !signaled(&m)); /* 剩下的一半还在 */
			signal_foreign(1), signal_foreign(2);
			CHECK(signaled(&m));
		}
		CHECK(!dev.vk.lost);
		kgsl_syncobj_destroy(&m);
	}
}

static void test_wait()
{
	{
		Case c("wait: 轮询不能阻塞", { TS(&q1, 5) });
		int64_t t0 = os_time_get_nano();
		CHECK(kgsl_syncobj_wait(&dev, &c.v[0], 0) == VK_TIMEOUT);
		CHECK(ms_since(t0) < 20 && infinite_wait_seen == 0);
		fail_read = 1; /* 内核不认 READTIMESTAMP：退回 1 ms 的等 */
		CHECK(kgsl_syncobj_wait(&dev, &c.v[0], 0) == VK_TIMEOUT);
		CHECK(infinite_wait_seen == 0 && last_wait_ms == 1);
		retire(1, 5);
		CHECK(kgsl_syncobj_wait(&dev, &c.v[0], 0) == VK_SUCCESS);
	}
	{
		Case c("wait: 短超时向上取整", { TS(&q1, 5), FD(1) });
		CHECK(kgsl_syncobj_wait(&dev, &c.v[0], os_time_get_nano() + 300000) == VK_TIMEOUT);
		CHECK(infinite_wait_seen == 0);
		int64_t t0 = os_time_get_nano();
		CHECK(kgsl_syncobj_wait(&dev, &c.v[1], in_ms(20)) == VK_TIMEOUT);
		CHECK(ms_since(t0) >= 20 && ms_since(t0) < 200);
	}
	{
		Case c("wait: 无限等 + 被信号打断", { TS(&q1, 5) });
		eintr_wait = 3;
		std::thread t([&] { usleep(20000); retire(1, 5); });
		CHECK(kgsl_syncobj_wait(&dev, &c.v[0], UINT64_MAX) == VK_SUCCESS);
		CHECK(infinite_wait_seen == 1);
		t.join();
	}
	{
		Case c("wait: 上下文被杀 = 丢设备，不是超时", { TS(&q1, 5) });
		fail_wait_errno = EDEADLK;
		CHECK(kgsl_syncobj_wait(&dev, &c.v[0], in_ms(50)) == VK_ERROR_DEVICE_LOST && dev.vk.lost);
	}
	{
		Case c("wait: EPROTO = 退休了", { TS(&q1, 5) });
		fail_wait_errno = EPROTO;
		CHECK(kgsl_syncobj_wait(&dev, &c.v[0], in_ms(50)) == VK_SUCCESS && !dev.vk.lost);
	}
	{
		Case c("wait: 坏 fd = 丢设备", {});
		struct kgsl_syncobj s = ST(true);
		s.state = KGSL_SYNCOBJ_STATE_FD, s.fd = 12345;
		CHECK(kgsl_syncobj_wait(&dev, &s, in_ms(50)) == VK_ERROR_DEVICE_LOST);
	}
	{
		Case c("wait: 先等后提交，没有广播", { ST(false) });
		CHECK(kgsl_syncobj_wait(&dev, &c.v[0], 0) == VK_TIMEOUT);
		CHECK(kgsl_syncobj_wait(&dev, &c.v[0], in_ms(20)) == VK_TIMEOUT);
		std::thread t([&] {
			usleep(20000);
			pthread_mutex_lock(&dev.submit_mutex);
			c.v[0] = TS(&q1, 2);
			pthread_mutex_unlock(&dev.submit_mutex);
			usleep(20000);
			retire(1, 2);
		});
		int64_t t0 = os_time_get_nano();
		CHECK(kgsl_syncobj_wait(&dev, &c.v[0], UINT64_MAX) == VK_SUCCESS);
		CHECK(ms_since(t0) >= 35);
		t.join();
	}
	{
		Case c("wait: 等提交时丢了设备要醒", { ST(false) });
		std::thread t([&] { usleep(20000); dev.vk.lost = 1; });
		CHECK(kgsl_syncobj_wait(&dev, &c.v[0], UINT64_MAX) == VK_ERROR_DEVICE_LOST);
		t.join();
	}
	{
		Case c("pending: 全部 / 任一", { ST(false), TS(&q1, 9) });
		struct kgsl_syncobj *p[2] = { &c.v[0], &c.v[1] };
		CHECK(kgsl_syncobj_wait_pending(&dev, p, 2, true, 0) == VK_SUCCESS);
		CHECK(kgsl_syncobj_wait_pending(&dev, p, 2, false, 0) == VK_TIMEOUT);
	}
}

static void test_any()
{
	{
		Case c("any: 有一个已信号", { TS(&q1, 5), ST(true) });
		CHECK(c.any(UINT64_MAX) == VK_SUCCESS);
	}
	{
		Case c("any: 同队列要等最早的（上游等最晚的）", { TS(&q1, 9), TS(&q1, 4) });
		std::thread t([&] { usleep(20000); retire(1, 4); });
		int64_t t0 = os_time_get_nano();
		CHECK(c.any(in_ms(2000)) == VK_SUCCESS);
		CHECK(ms_since(t0) < 1000 && n_event == 0);
		t.join();
	}
	for (int k = 0; k < 3; k++) {
		Case c("any: 两个队列加外来栅栏（上游成功当超时）", { TS(&q1, 9), TS(&q2, 4), FD(1), TS(&q1, 7) });
		std::thread t([&] { usleep(20000); k == 0 ? retire(1, 7) : k == 1 ? retire(2, 4) : signal_foreign(1); });
		CHECK(c.any(in_ms(2000)) == VK_SUCCESS);
		CHECK(n_event == 2 && !dev.vk.lost);
		t.join();
	}
	{
		Case c("any: 都没完就是超时", { TS(&q1, 9), TS(&q2, 4), FD(1) });
		int64_t t0 = os_time_get_nano();
		CHECK(c.any(in_ms(30)) == VK_TIMEOUT);
		CHECK(ms_since(t0) >= 30 && ms_since(t0) < 500);
		CHECK(c.any(os_time_get_nano()) == VK_TIMEOUT);
	}
	{
		Case c("any: 取不到栅栏 fd 也得等到", { TS(&q1, 9), TS(&q2, 4) });
		fail_event = 1000;
		std::thread t([&] { usleep(20000); retire(2, 4); });
		CHECK(c.any(in_ms(2000)) == VK_SUCCESS);
		t.join();
	}
	{
		Case c("any: 没负载的后来才提交", { ST(false), FD(1) });
		std::thread t([&] {
			usleep(20000);
			pthread_mutex_lock(&dev.submit_mutex);
			c.v[0] = TS(&q1, 2);
			pthread_mutex_unlock(&dev.submit_mutex);
			retire(1, 2);
		});
		CHECK(c.any(in_ms(2000)) == VK_SUCCESS);
		t.join();
	}
	{
		Case c("any: 全都没负载", { ST(false), ST(false) });
		CHECK(c.any(in_ms(20)) == VK_TIMEOUT);
	}
	{
		Case c("any: 坏 fd = 丢设备", { TS(&q1, 9) });
		struct kgsl_syncobj s = ST(true);
		s.state = KGSL_SYNCOBJ_STATE_FD, s.fd = 12345;
		struct kgsl_syncobj *p[2] = { &c.v[0], &s };
		CHECK(kgsl_syncobj_wait_any(&dev, p, 2, in_ms(50)) == VK_ERROR_DEVICE_LOST);
	}
}

static void test_export()
{
	int fd = 77;
	{
		Case c("export: 已信号给 -1", { ST(true) });
		CHECK(kgsl_syncobj_export(&dev, &c.v[0], &fd) == VK_SUCCESS && fd == -1);
	}
	{
		Case c("export: TS 和 FD 都给新 fd", { TS(&q1, 3), FD(1) });
		for (auto &s : c.v) {
			CHECK(kgsl_syncobj_export(&dev, &s, &fd) == VK_SUCCESS && fd >= 0 && fd != s.fd);
			CHECK((fcntl(fd, F_GETFD) & FD_CLOEXEC) != 0);
			fake_close(fd);
		}
	}
	for (int k = 0; k < 2; k++) {
		Case c("export: 拿不到 fd 时 -1 必须是真的完了（上游直接说完了）", { k ? FD(1) : TS(&q1, 3) });
		fail_event = !k, fail_dup = k;
		std::thread t([&] { usleep(30000); retire(1, 3); signal_foreign(1); });
		int64_t t0 = os_time_get_nano();
		CHECK(kgsl_syncobj_export(&dev, &c.v[0], &fd) == VK_SUCCESS && fd == -1);
		CHECK(ms_since(t0) >= 25);
		t.join();
	}
	{
		Case c("export: 上下文没了要报错", { TS(&q1, 3) });
		fail_event = 1, fail_wait_errno = EDEADLK;
		CHECK(kgsl_syncobj_export(&dev, &c.v[0], &fd) == VK_ERROR_DEVICE_LOST && fd == -1);
	}
	{
		Case c("import: 覆盖旧的、负数 = 已信号", { FD(1) });
		kgsl_syncobj_import(&c.v[0], foreign_fence(2));
		CHECK(fence.size() == 1);
		kgsl_syncobj_import(&c.v[0], -1);
		CHECK(c.v[0].state == KGSL_SYNCOBJ_STATE_SIGNALED && fence.empty());
	}
	{
		Case c("dup: 副本独立；dup 失败先等完", { FD(1) });
		auto d = kgsl_syncobj_dup(&dev, &c.v[0]);
		CHECK(d.state == KGSL_SYNCOBJ_STATE_FD && d.fd != c.v[0].fd);
		kgsl_syncobj_destroy(&d);
		fail_dup = 1;
		signal_foreign(1);
		d = kgsl_syncobj_dup(&dev, &c.v[0]);
		CHECK(d.state == KGSL_SYNCOBJ_STATE_SIGNALED);
	}
	{
		Case c("相对超时的边界", {});
		CHECK(get_relative_ms(UINT64_MAX) == -1 && get_relative_ms(INT64_MAX) == -1);
		CHECK(get_relative_ms(0) == 0);
		CHECK(get_relative_ms(os_time_get_nano() + 500) <= 1);
		CHECK(get_relative_ms(os_time_get_nano() + 5000000000000000ull) == INT_MAX);
		CHECK(kgsl_abs_timeout(~0ull) == UINT64_MAX && kgsl_abs_timeout(INT64_MAX) == UINT64_MAX);
	}
}

/* 补丁 0014：一条线程提交（写时间戳、最后才写「有时间戳了」），另一条不拿锁就在等。上游先写状态：等的一方会看到「有时间戳了」
 * 却读到空的队列。单线程照样要对；--race 用 -fsanitize=thread 编，顺序没人管的话它会报（check.sh 也拿改回去的代码试过它报得出来）。
 * 编出来的机器上两次写挨得很近，x86 又不会乱序，光靠碰运气看不到，所以要靠 TSan */
static void test_race(int rounds)
{
	cur = "race: 提交和等在两条线程";
	Case::reset();
	pthread_mutex_lock(&K);
	retired[1] = 1u << 30;
	pthread_mutex_unlock(&K);
	std::vector<struct kgsl_syncobj> v(rounds);
	for (auto &s : v)
		kgsl_syncobj_init(&s, false);
	int bad = 0;
	std::thread t([&] {
		for (int i = 0; i < rounds; i++) {
			VkResult r;
			/* 轮询（vkGetFenceStatus）和真的等，都不拿锁 */
			while ((r = kgsl_syncobj_wait(&dev, &v[i], i & 1 ? 0 : in_ms(1))) == VK_TIMEOUT)
				sched_yield();
			bad += r != VK_SUCCESS || v[i].queue != &q1 || v[i].timestamp != (uint32_t)i + 1;
		}
	});
	for (int i = 0; i < rounds; i++) {
		pthread_mutex_lock(&dev.submit_mutex);
		kgsl_syncobj_set_timestamp(&v[i], &q1, i + 1);
		pthread_cond_broadcast(&dev.timeline_cond);
		pthread_mutex_unlock(&dev.submit_mutex);
		if (i % 16 == 0)
			usleep(50);
	}
	t.join();
	CHECK(bad == 0);
	pthread_mutex_lock(&K);
	retired.clear();
	pthread_mutex_unlock(&K);
}

int main(int argc, char **argv)
{
	alarm(60);
	pthread_condattr_t a;
	pthread_condattr_init(&a);
	pthread_condattr_setclock(&a, CLOCK_MONOTONIC);
	pthread_cond_init(&dev.timeline_cond, &a);
	if (argc > 1 && !strcmp(argv[1], "--race")) {
		test_race(4000);
	} else {
		test_merge();
		test_wait();
		test_any();
		test_export();
		test_race(200);
	}
	printf("kgsl-sync-test: %d 项检查，%d 项不对\n", checks, fails);
	return fails != 0;
}
