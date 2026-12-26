// 厂商系统开完机后，把属性 ro.soc.model 的最后一个字母改掉（vsoc_arm64 → vsoc_arm6x）；zygote 重来时再改回去。
//
// 起因（推断，待真机日志确认）：我们写 ro.soc.model=vsoc_arm64，是为了走厂商给虚拟机（Cuttlefish）留的那几条路，系统服务启动时要它。
// 可是厂商的 Zygote.specializeAppProcess 见到这个值就去遍历应用的用户组，没有先看是不是空的；隔离进程（浏览器内核的渲染进程、
// 各种 isolated 服务）的用户组就是空的，照代码会在 fork 出来、还没改名时空指针，和 v160 那次 webview_zygote 反复死的样子对得上。
// 没有直接证据：手上的日志里没有那个空指针（那次只留下摘要），代码看的是公开包 16.0.10，手机是 16.0.7。
// 确认的办法：打开同一个网页，默认和 vm.rom.soc=0 各开机一次，看系统日志里有没有 ZygoteServer 报 Zygote.specializeAppProcess 空指针。
// 应用自己的 zygote（v161 里反复死的 com.android.chrome_zygote）也是这一条：它由主 zygote 走原生 fork 起来，不经过那个函数，所以自己没事；
// 它再替系统服务 fork 隔离进程时才走到，死的是那些子进程。它读到的和主 zygote 是同一份共享内存（MAP_SHARED，fork 时带过去，没有重新加载过；
// 换成兼容用的另一份属性只有普通应用才会，ZygoteProcess.startChildZygote 里写死了不换），所以这里改了，已经起来的也马上看到新值。
// 每次 fork 都现读属性，所以开完机改掉就够了。系统服务里要它的几处都在启动时读，看门狗读到别的值会走原版的只重启系统服务；
// zygote 预加载的类也读（FingerprintManager 的静态常量，以后所有应用都继承），所以要赶在 zygote 重来以前改回，等系统服务起来就晚了。
//
// ro. 开头的属性 setprop 改不了，直接改属性的共享内存：一个字节，长度不变，读的一方不会看到半截。
// 只改「名字、值、长度都对得上」的那一处，别的样子一概不动；总是退出 0，往内核日志写一行。谁来起它：rom.h 的 rom_soc()。
// 用法：romsoc hide|show [属性目录]（目录只有离线测试 romsoc-test.sh 用，那时日志写到标准输出）
#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

#define NAME "ro.soc.model"
#define SHOWN "vsoc_arm64"
#define HIDDEN "vsoc_arm6x"
#define LEN (sizeof SHOWN - 1)
// bionic 的 prop_info：4 字节 serial（最高字节是值的长度，1 << 16 是「长属性」，那时值不在这里）、92 字节的值、名字
#define VALUE 4
#define NAMED 96
#define LONG (1u << 16)
_Static_assert(sizeof HIDDEN == sizeof SHOWN, "长度要一样");

// 找到并改好 1，本来就是 0，没有 -1，值不认识 -2
static int poke(uint8_t *m, size_t n, const char *from, const char *to) {
    for (size_t at = NAMED; at + sizeof NAME <= n; at += 4) {
        uint32_t serial;
        uint8_t *info = m + at - NAMED, *v = info + VALUE;
        if (memcmp(m + at, NAME, sizeof NAME)) continue;
        memcpy(&serial, info, 4);
        if (serial >> 24 != LEN || serial & LONG) return -2;
        if (!memcmp(v, to, LEN + 1)) return 0;
        if (memcmp(v, from, LEN + 1)) return -2;
        __atomic_store_n(v + LEN - 1, (uint8_t)to[LEN - 1], __ATOMIC_RELEASE);
        return 1;
    }
    return -1;
}

int main(int argc, char **argv) {
    const char *dir = argc > 2 ? argv[2] : "/dev/__properties__", *say;
    int hide = argc > 1 && !strcmp(argv[1], "hide");
    char path[256], line[200];
    struct stat st;
    if (!hide && (argc < 2 || strcmp(argv[1], "show"))) return 0;
    snprintf(path, sizeof path, "%s/u:object_r:soc_prop:s0", dir);
    int fd = open(path, O_RDWR | O_NOFOLLOW | O_CLOEXEC), rc = -1, e = 0;
    uint8_t *m = MAP_FAILED;
    if (fd < 0 || fstat(fd, &st) || !S_ISREG(st.st_mode) || st.st_size < NAMED || st.st_size > 16 << 20 ||
        (m = mmap(NULL, st.st_size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0)) == MAP_FAILED) e = errno ? errno : EINVAL;
    else rc = poke(m, st.st_size, hide ? SHOWN : HIDDEN, hide ? HIDDEN : SHOWN);
    say = rc == 1 ? "改好了" : rc == 0 ? "本来就是" : rc == -2 ? "值不认识，没动" : e ? "打不开" : "没找到";
    snprintf(line, sizeof line, "vinit: rom soc %s：%s%s", hide ? HIDDEN : SHOWN, say, e ? "" : "\n");
    if (e) snprintf(line + strlen(line), sizeof line - strlen(line), "（errno %d）\n", e);
    int k = argc > 2 ? 1 : open("/dev/kmsg", O_WRONLY | O_CLOEXEC);
    if (k < 0 || write(k, line, strlen(line)) < 0) return 0;   // 写不了日志也不算失败
    return 0;
}
