// 声卡 vmsnd 宿主半边（补丁 0080 的 arch/um/drivers/vmsnd_user.c）的收发测试，在编译机上直接跑，不碰虚拟机。
// 用法见 check-vmsnd.sh。要守住的是：App 不收、不在、中途没了，这几个函数都马上返回，不等、不出 SIGPIPE。
#include <errno.h>
#include <stddef.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <unistd.h>
#include "vmsnd.h"

// App（VmSound.Player）按这些位置读，两边要一致
_Static_assert(sizeof(struct vmsnd_hdr) == 16 && offsetof(struct vmsnd_hdr, type) == 4 &&
               offsetof(struct vmsnd_hdr, len) == 8 && offsetof(struct vmsnd_hdr, seq) == 12, "hdr");
_Static_assert(offsetof(struct vmsnd_config, capture) == 16 && offsetof(struct vmsnd_config, rate) == 20 &&
               offsetof(struct vmsnd_config, channels) == 24 && sizeof(struct vmsnd_config) == 36, "config");
_Static_assert(VMSND_MAGIC == 0x31444e53 && VMSND_CONFIG == 1 && VMSND_DATA == 2, "types");
_Static_assert(sizeof(struct vmsnd_hdr) + VMSND_MAX_DATA == 8192 && VMSND_MAX_DATA % 4 == 0, "size");

static int bad;
#define CHECK(what, cond, val) do { \
    int ok_ = (cond); \
    printf("%s  %s（%d）\n", ok_ ? "ok  " : "FAIL", what, (int) (val)); \
    bad += !ok_; \
  } while (0)

int main(int argc, char **argv) {
  if (argc != 2) return 2;
  alarm(20);  // 哪里堵住了就在这里死，不会一直挂着
  struct sockaddr_un sa = {.sun_family = AF_UNIX};
  char longpath[200];
  memset(longpath, 'a', sizeof longpath - 1);
  longpath[sizeof longpath - 1] = 0;
  int r = vmsnd_user_init("");
  CHECK("空路径", r == -EINVAL, r);
  r = vmsnd_user_init(longpath);
  CHECK("路径太长", r == -EINVAL, r);
  r = vmsnd_user_init(argv[1]);
  CHECK("路径", r == 0, r);
  r = vmsnd_user_connect();
  CHECK("App 没在听：ENOENT", r == -ENOENT, r);

  int l = socket(AF_UNIX, SOCK_SEQPACKET, 0);
  snprintf(sa.sun_path, sizeof sa.sun_path, "%s", argv[1]);
  if (bind(l, (void *) &sa, sizeof sa) || listen(l, 2)) { perror("listen"); return 2; }
  int c = vmsnd_user_connect(), a = accept(l, 0, 0);
  CHECK("连上", c >= 0 && a >= 0, c);

  static struct { struct vmsnd_hdr h; char d[VMSND_MAX_DATA]; } m;
  static char b[VMSND_MAX_DATA + 64];
  m.h = (struct vmsnd_hdr){VMSND_MAGIC, VMSND_DATA, VMSND_MAX_DATA, 7};
  memset(m.d, 0x5a, sizeof m.d);
  r = vmsnd_user_send(c, &m, sizeof m);
  int n = read(a, b, sizeof b);
  CHECK("最大的一包整包到", r == sizeof m && n == r && !memcmp(b, &m, n), n);
  vmsnd_user_send(c, &m, 16 + 100);
  vmsnd_user_send(c, &m, 16 + 200);
  n = read(a, b, sizeof b);
  r = read(a, b, sizeof b);
  CHECK("两条消息不粘在一起", n == 116 && r == 216, n);

  int k = 0;
  while ((r = vmsnd_user_send(c, &m, 16 + 2176)) > 0 && k < 100000) k++;
  CHECK("App 不收：满了就 EAGAIN，不等", r == -EAGAIN && k > 0, r);
  printf("      （积了 %d 包，48 kHz 立体声约 %.0f 毫秒）\n", k, k * 544 / 48.0);
  int whole = 0;
  while ((n = recv(a, b, sizeof b, MSG_DONTWAIT)) > 0) whole += n == 16 + 2176;
  CHECK("积下的都是整包", whole == k, whole);
  r = vmsnd_user_send(c, &m, 116);
  CHECK("收走以后又能送", r == 116, r);

  // 关流时宿主上还有别的进程拿着这个 fd 的拷贝：App 也要马上看到结束，前面送的一包不能丢
  int go[2];
  if (pipe(go)) return 2;
  pid_t p = fork();
  if (!p) { close(go[1]); read(go[0], b, 1); _exit(0); }
  close(go[0]);
  vmsnd_user_close(c);
  n = read(a, b, sizeof b);
  r = read(a, b, sizeof b);
  CHECK("关流：先读到剩下的，再读到结束", n == 116 && r == 0, r);
  close(go[1]);
  waitpid(p, 0, 0);
  close(a);

  c = vmsnd_user_connect();
  a = accept(l, 0, 0);
  close(a);
  r = vmsnd_user_send(c, &m, 116);
  CHECK("App 断开后再送：出错返回，没有 SIGPIPE", r == -EPIPE || r == -ECONNRESET, r);
  vmsnd_user_close(c);

  int i;
  for (i = 0; i < 20 && (r = vmsnd_user_connect()) >= 0; i++) ;
  CHECK("App 不 accept：队列满了就 EAGAIN，不等", r == -EAGAIN && i < 20, r);
  close(l);
  r = vmsnd_user_connect();
  CHECK("App 没了、socket 文件还在：ECONNREFUSED", r == -ECONNREFUSED, r);
  printf("%s\n", bad ? "FAIL" : "全部通过");
  return bad != 0;
}
