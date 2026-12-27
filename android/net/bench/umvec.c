// umvec：不开虚拟机，在电脑上顶替「虚拟机里的网卡」，给 vmnet 测速用（bench.sh 起它）。要 root 和 /dev/net/tun。
//
//   umvec <vmnet 的 socket> <程序> [参数…]
//
// 自己进一个新的网络命名空间，里面一块 tap 网卡（192.168.127.2，地址和 App 默认的一样）当虚拟机的 eth1，
// 命名空间里的 Linux 协议栈当虚拟机的协议栈；然后在里面跑「程序」（vmgap --net …），跑完打一行 UMVEC 计数就退出。
// tap 和 vmnet 的 SEQPACKET socket 之间照 UML 的 vector 驱动（arch/um/drivers/vector_kern.c、arch/um/kernel/irq.c）搬：
//   * 收：socket 开 O_ASYNC，每来一帧对方给我们发一次 SIGIO；信号处理里 epoll_wait（EPOLLET）到空，再像 vector_poll 那样
//     recvmmsg(depth) → 逐帧交给协议栈 → 再收，到收不到为止。处理的时候又来的 SIGIO 只记一笔「还要再收一轮」。
//   * 发：协议栈回的 ACK 当场发；程序自己发的由另一个线程 sendmmsg。
// 手机上信号、唤醒、协议栈都比电脑贵得多，用环境变量加上去（都是占着 CPU 空转，不是睡）：
//   SIG_NS   每次进信号处理多花多少纳秒        FRAME_NS  每收一帧多花多少
//   WAKE_US  空闲时被叫醒要多久（睡，不占 CPU）   DEPTH     一次收几帧（vec0 的 depth，默认 64）
//   MTU      网卡的 MTU（默认 1500）            VNET=1    帧前面带 virtio_net_hdr（补丁 0191 的 vnet=1）
//   QUIET=1  忙的时候关掉 SIGIO，歇之前再打开（只用来量它值多少，内核里没有做）
//   DROP     每一千帧丢几帧，收、发都丢（看重传对不对，平时没有丢帧）
//   RMEM     tcp_rmem（默认是安卓给以太网的 "524288 1048576 3145728"）
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/if_tun.h>
#include <linux/virtio_net.h>
#include <net/if.h>
#include <net/if_arp.h>
#include <net/route.h>
#include <poll.h>
#include <pthread.h>
#include <sched.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/epoll.h>
#include <sys/ioctl.h>
#include <sys/mount.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#define BUF 66000
#define MAXD 256
#define HELLO "UMVNET1\n"  // offload_patch.go 的 vnetHello，内核补丁 0191 里也有一份

static int g_tap, g_sock, g_ep, g_depth = 64, g_vnet, g_quiet;
static uint64_t g_sig_ns, g_frame_ns, g_wake_us;
static volatile int g_in, g_missed;
static uint64_t n_sig, n_poll, n_rx, n_rxb, n_max, n_ack, n_err, n_drop;
static unsigned g_drop;
static char *g_rx, *g_tx, *g_tx2;
static struct mmsghdr g_m[MAXD];
static struct iovec g_v[MAXD];

static void die(const char *w) {
  fprintf(stderr, "umvec: %s: %s\n", w, strerror(errno));
  exit(1);
}

static uint64_t now(void) {
  struct timespec t;
  clock_gettime(CLOCK_MONOTONIC, &t);
  return (uint64_t)t.tv_sec * 1000000000ull + (uint64_t)t.tv_nsec;
}

static void burn(uint64_t ns) {
  if (!ns) return;
  for (uint64_t e = now() + ns; now() < e;) {
  }
}

static uint64_t env(const char *k, uint64_t d) {
  const char *s = getenv(k);
  return s && *s ? strtoull(s, NULL, 10) : d;
}

static int lose(unsigned *seed) {
  if (!g_drop || (unsigned)rand_r(seed) % 1000 >= g_drop) return 0;
  __atomic_fetch_add(&n_drop, 1, __ATOMIC_RELAXED);
  return 1;
}

// 协议栈交给网卡的帧，读空为止。两个线程都会来：拿着锁，不然一条连接的帧会乱序
static int drain(char *b, int wait) {
  static pthread_mutex_t mu = PTHREAD_MUTEX_INITIALIZER;
  int c = 0;
  ssize_t n;
  if (wait) pthread_mutex_lock(&mu);
  else if (pthread_mutex_trylock(&mu)) return 0;  // 另一个正在发，它会读到空
  static unsigned seed = 1;
  while ((n = read(g_tap, b, BUF)) > 0) {
    if (lose(&seed)) continue;
    while (send(g_sock, b, (size_t)n, MSG_NOSIGNAL) < 0) {
      if (errno != EAGAIN && errno != EINTR) break;
      struct pollfd p = {g_sock, POLLOUT, 0};
      poll(&p, 1, 100);
    }
    c++;
  }
  pthread_mutex_unlock(&mu);
  return c;
}

static void napi(void) {
  int n, quiet = 0;
again:
  g_in = 1;
  do {
    g_missed = 0;
    n_poll++;
    for (int i = 0; i < g_depth; i++) g_v[i].iov_len = BUF;
    n = recvmmsg(g_sock, g_m, (unsigned)g_depth, MSG_DONTWAIT, NULL);
    for (int i = 0; i < n; i++) {
      if (!g_m[i].msg_len) _exit(3);  // vmnet 没了
      burn(g_frame_ns);
      static unsigned seed = 2;
      if (lose(&seed)) continue;
      while (write(g_tap, g_v[i].iov_base, g_m[i].msg_len) < 0)
        if (errno != EINTR) {
          n_err++;
          break;
        }
      n_rxb += g_m[i].msg_len;
      n_ack += (uint64_t)drain(g_tx, 0);
    }
    if (n > 0) n_rx += (uint64_t)n;
    if (n > 0 && (uint64_t)n > n_max) n_max = (uint64_t)n;
    if (n > 0 && g_quiet && !quiet) {  // 正忙：先别再发信号，反正收完会再看一眼
      quiet = 1;
      fcntl(g_sock, F_SETFL, O_NONBLOCK);
    }
    if (n <= 0 && quiet) {  // 要歇了：先把信号打开，再看一眼，免得漏掉这中间来的
      quiet = 0;
      fcntl(g_sock, F_SETFL, O_NONBLOCK | O_ASYNC);
      n = 1;
    }
  } while (n > 0 || g_missed);
  g_in = 0;
  if (g_missed) goto again;  // 上一行之前刚好来了信号
}

static void on_sigio(int s) {
  (void)s;
  int e = errno, hit = 0;
  struct epoll_event ev[64];
  n_sig++;
  burn(g_sig_ns);
  while (epoll_wait(g_ep, ev, 64, 0) > 0) hit = 1;
  if (hit) {
    if (g_in) g_missed = 1;
    else napi();
  }
  errno = e;
}

static void *tx_thread(void *u) {
  (void)u;
  struct pollfd p = {g_tap, POLLIN, 0};
  for (;;)
    if (poll(&p, 1, -1) > 0) drain(g_tx2, 1);
  return NULL;
}

static void put(const char *f, const char *v) {
  int fd = open(f, O_WRONLY);
  if (fd < 0 || write(fd, v, strlen(v)) < 0) die(f);
  close(fd);
}

static void nic(int mtu) {
  struct ifreq r;
  int s = socket(AF_INET, SOCK_DGRAM, 0);
  g_tap = open("/dev/net/tun", O_RDWR | O_NONBLOCK);
  if (g_tap < 0) die("/dev/net/tun");
  memset(&r, 0, sizeof r);
  strcpy(r.ifr_name, "eth1");
  r.ifr_flags = (short)(IFF_TAP | IFF_NO_PI | IFF_NAPI | (g_vnet ? IFF_VNET_HDR : 0));
  if (ioctl(g_tap, TUNSETIFF, &r)) die("TUNSETIFF");
  if (g_vnet && ioctl(g_tap, TUNSETOFFLOAD, TUN_F_CSUM | TUN_F_TSO4)) die("TUNSETOFFLOAD");
  unsigned char mac[] = {0x5a, 0x94, 0xef, 0xe4, 0x0c, 0xee};
  r.ifr_hwaddr.sa_family = ARPHRD_ETHER;
  memcpy(r.ifr_hwaddr.sa_data, mac, 6);
  if (ioctl(s, SIOCSIFHWADDR, &r)) die("mac");
  r.ifr_mtu = mtu;
  if (ioctl(s, SIOCSIFMTU, &r)) die("mtu");
  struct sockaddr_in *a = (struct sockaddr_in *)&r.ifr_addr;
  memset(a, 0, sizeof *a);
  a->sin_family = AF_INET;
  inet_pton(AF_INET, "192.168.127.2", &a->sin_addr);
  if (ioctl(s, SIOCSIFADDR, &r)) die("addr");
  inet_pton(AF_INET, "255.255.255.0", &a->sin_addr);
  if (ioctl(s, SIOCSIFNETMASK, &r)) die("mask");
  strcpy(r.ifr_name, "eth1");
  r.ifr_flags = IFF_UP | IFF_RUNNING;
  if (ioctl(s, SIOCSIFFLAGS, &r)) die("up");
  struct rtentry rt;
  memset(&rt, 0, sizeof rt);
  ((struct sockaddr_in *)&rt.rt_dst)->sin_family = AF_INET;
  ((struct sockaddr_in *)&rt.rt_genmask)->sin_family = AF_INET;
  struct sockaddr_in *g = (struct sockaddr_in *)&rt.rt_gateway;
  g->sin_family = AF_INET;
  inet_pton(AF_INET, "192.168.127.1", &g->sin_addr);
  rt.rt_flags = RTF_UP | RTF_GATEWAY;
  if (ioctl(s, SIOCADDRT, &rt)) die("route");
  close(s);
}

int main(int argc, char **argv) {
  if (argc < 3) return 2;
  g_depth = (int)env("DEPTH", 64);
  if (g_depth < 1 || g_depth > MAXD) return 2;
  g_vnet = (int)env("VNET", 0);
  g_quiet = (int)env("QUIET", 0);
  g_sig_ns = env("SIG_NS", 0);
  g_frame_ns = env("FRAME_NS", 0);
  g_wake_us = env("WAKE_US", 0);
  g_drop = (unsigned)env("DROP", 0);
  if (unshare(CLONE_NEWNET | CLONE_NEWNS)) die("unshare");
  nic((int)env("MTU", 1500));
  // GRO：UML 的驱动一轮收进来的帧一起过 napi_gro_receive。tap 每写一次就算一轮，合不起来；让它在 GRO 里多留 GRO_NS（默认 20 微秒）
  mount("", "/", NULL, MS_REC | MS_PRIVATE, NULL);
  if (mount("sysfs", "/sys", "sysfs", 0, NULL)) die("sysfs");
  put("/sys/class/net/eth1/gro_flush_timeout", getenv("GRO_NS") ? getenv("GRO_NS") : "20000");
  put("/proc/sys/net/ipv4/tcp_rmem", getenv("RMEM") ? getenv("RMEM") : "524288 1048576 3145728");
  put("/proc/sys/net/ipv4/tcp_wmem", "524288 1048576 2097152");
  g_rx = malloc((size_t)BUF * MAXD);
  g_tx = malloc(BUF);
  g_tx2 = malloc(BUF);
  for (int i = 0; i < MAXD; i++) {
    g_v[i].iov_base = g_rx + (size_t)i * BUF;
    g_m[i].msg_hdr = (struct msghdr){.msg_iov = &g_v[i], .msg_iovlen = 1};
  }
  struct sockaddr_un u = {.sun_family = AF_UNIX};
  strncpy(u.sun_path, argv[1], sizeof u.sun_path - 1);
  g_sock = socket(AF_UNIX, SOCK_SEQPACKET, 0);
  if (g_sock < 0 || connect(g_sock, (struct sockaddr *)&u, sizeof u)) die(argv[1]);
  if (g_vnet) {
    char b[64];
    struct pollfd p = {g_sock, POLLIN, 0};
    if (send(g_sock, HELLO, strlen(HELLO), MSG_NOSIGNAL) < 0 || poll(&p, 1, 1000) != 1 || recv(g_sock, b, sizeof b, 0) != (ssize_t)strlen(HELLO) ||
        memcmp(b, HELLO, strlen(HELLO))) {
      fprintf(stderr, "umvec: 对面不肯用 vnet\n");
      return 1;
    }
  }

  sigset_t io, old;
  sigemptyset(&io);
  sigaddset(&io, SIGIO);
  sigprocmask(SIG_BLOCK, &io, &old);
  pid_t kid = fork();
  if (kid < 0) die("fork");
  if (!kid) {
    sigprocmask(SIG_SETMASK, &old, NULL);
    execv(argv[2], argv + 2);
    die(argv[2]);
  }
  pthread_t t;
  pthread_create(&t, NULL, tx_thread, NULL);  // 它也挡着 SIGIO：信号只给主线程，像 UML 只给 CPU 0

  struct sigaction sa = {.sa_handler = on_sigio, .sa_flags = SA_NODEFER | SA_RESTART};
  sigaction(SIGIO, &sa, NULL);
  signal(SIGCHLD, SIG_DFL);
  g_ep = epoll_create1(0);
  struct epoll_event ev = {.events = EPOLLIN | EPOLLPRI | EPOLLERR | EPOLLHUP | EPOLLRDHUP | EPOLLOUT | EPOLLET};
  if (epoll_ctl(g_ep, EPOLL_CTL_ADD, g_sock, &ev)) die("epoll");
  fcntl(g_sock, F_SETOWN, getpid());
  fcntl(g_sock, F_SETFL, O_NONBLOCK | O_ASYNC);

  int st;
  struct timespec w = {0, 50000000};
  while (waitpid(kid, &st, WNOHANG) != kid) {
    // 空闲：睡到有信号。WAKE_US 是「信号到了，核醒过来」要的时间
    siginfo_t si;
    if (sigtimedwait(&io, &si, &w) == SIGIO) {
      if (g_wake_us) usleep((useconds_t)g_wake_us);
      sigprocmask(SIG_UNBLOCK, &io, NULL);
      on_sigio(SIGIO);
      sigprocmask(SIG_BLOCK, &io, NULL);
    }
  }
  if (getenv("SNMP")) {
    char b[8192];
    for (const char **f = (const char *[]){"/proc/net/snmp", "/proc/net/netstat", NULL}; *f; f++) {
      FILE *h = fopen(*f, "r"), *g;
      (void)g;
      static char names[8192];
      while (h && fgets(names, sizeof names, h) && fgets(b, sizeof b, h)) {
        char *x, *y, *p = strtok_r(names, " \n", &x), *q = strtok_r(b, " \n", &y);
        while (p && q) {
          if (strcmp(q, "0")) fprintf(stderr, "%s=%s ", p, q);
          p = strtok_r(NULL, " \n", &x);
          q = strtok_r(NULL, " \n", &y);
        }
      }
      if (h) fclose(h);
    }
    fprintf(stderr, "\n");
  }
  printf("UMVEC 信号=%llu 收轮=%llu 收帧=%llu 平均帧=%llu 一轮最多=%llu 当场回=%llu 写错=%llu 丢掉=%llu\n", (unsigned long long)n_sig, (unsigned long long)n_poll,
         (unsigned long long)n_rx, (unsigned long long)(n_rx ? n_rxb / n_rx : 0), (unsigned long long)n_max, (unsigned long long)n_ack, (unsigned long long)n_err,
         (unsigned long long)n_drop);
  return WIFEXITED(st) ? WEXITSTATUS(st) : 1;
}
