// 安卓 17 放视频：媒体模块 com.android.media.swcodec 里的 libui 不认我们 vendor 的 gralloc 3，软件解码一要缓冲就中止
// （断言「gralloc-mapper is missing」），media.swcodec 崩掉，视频放不了。这里照 vinit.c 的 libui_patch() 把那个判断改掉（libui.h）。
//
// 模块由 apexd 挂好以后才有，init 在 post-fs-data 的末尾起它并等它结束，见 vinit.c 的 swcodec_ui_rc()。只看 /apex 里正在用的那一份，
// 所以压缩的模块（解到 /data 里的）、被更新过的模块都一样。镜像不改：拷一份放在临时的内存盘里，改好盖在原文件上，属主、权限、标签照抄。
// 认不出就一处也不改。总是退出 0，只往内核日志写一行。模拟器和 App 只有 64 位进程，模块里 32 位的那份不用管。
// 用法：swcodecui <系统的 API 级别> | undo（关机时摘掉）。编译时的 ROOT 只有离线测试 swcodecui-test.sh 用
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mount.h>
#include <sys/stat.h>
#include <sys/xattr.h>
#include <unistd.h>
#include "libui.h"
#ifndef ROOT
#define ROOT ""
#endif
#define MODULE ROOT "/apex/com.android.media.swcodec"
#define LIB MODULE "/lib64/libui.so"
#define TMP ROOT "/dev/.swcodecui"   // /dev 是内存盘，哪个系统都能写；自己再挂一层，改好就摘掉，/dev 里什么也不留
#define COPY TMP "/libui.so"
#define LABEL "security.selinux"

static void say(const char *fmt, ...) {
    char s[200];
    va_list ap;
    va_start(ap, fmt);
    int n = vsnprintf(s, sizeof s - 1, fmt, ap), k = open(ROOT "/dev/kmsg", O_WRONLY | O_CLOEXEC | O_APPEND);
    va_end(ap);
    if (n > (int)sizeof s - 2) n = sizeof s - 2;
    s[n++] = '\n';
    if (k >= 0 && write(k, s, n) < 0) return;   // 写不了日志也不算失败
}
#define SKIP(...) (say("vinit: swcodec libui patch skipped (" __VA_ARGS__), 0)

static int put(const unsigned char *b, size_t n, const struct stat *st) {
    char label[256];
    int out = open(COPY, O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, 0600), ok = out >= 0;
    for (size_t done = 0; ok && done < n;) {
        ssize_t w = write(out, b + done, n - done);
        if (w <= 0) ok = 0; else done += w;
    }
    // 先改属主再改权限。标签：策略早就加载了，直接写；没有标签的系统（离线测试）跳过
    ok = ok && fchown(out, st->st_uid, st->st_gid) == 0 && fchmod(out, st->st_mode & 07777) == 0;
    ssize_t l = ok ? getxattr(LIB, LABEL, label, sizeof label) : -1;
    if (l > 0) ok = fsetxattr(out, LABEL, label, l, 0) == 0;
    int e = errno;
    if (out >= 0) close(out);
    errno = e;
    return ok;
}

static int patch(int sdk) {
    struct stat st;
    int in = open(LIB, O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (in < 0) return SKIP("%s, errno %d)", access(MODULE, F_OK) < 0 ? "no module" : "no libui", errno);
    if (fstat(in, &st) < 0 || !S_ISREG(st.st_mode) || st.st_size < 16 || st.st_size > 8 << 20) return SKIP("odd file)");
    size_t n = st.st_size, got = 0;
    unsigned char *b = malloc(n);
    for (ssize_t r; b && got < n && (r = read(in, b + got, n - got)) > 0;) got += r;
    close(in);
    if (got != n) return SKIP("read, errno %d)", errno);
    int r = libui_fix(b, n);
    // 16 时代的模块里有开关的名字但没打开，判断不在，本来就能用。17 起还找不到判断，就是编译出来的样子变了
    if (r < 0 || (r == 0 && sdk > 36 && memmem(b, n, LIBUI_FLAG, sizeof LIBUI_FLAG - 1))) return SKIP("unknown code)");
    if (r == 0) return SKIP("no check, nothing to do)");

    mkdir(TMP, 0700);
    int ok = mount("tmpfs", TMP, "tmpfs", MS_NODEV, "mode=0755,size=9m") == 0;
    if (ok) {
        ok = put(b, n, &st) && mount(COPY, LIB, NULL, MS_BIND, NULL) == 0;
        int e = errno;
        umount2(TMP, MNT_DETACH);
        errno = e;
    }
    int e = errno;
    rmdir(TMP);
    if (!ok) return SKIP("errno %d)", e);
    say("vinit: swcodec libui patch ok (%d)", r);
    return 0;
}

int main(int argc, char **argv) {
    if (argc != 2) return 0;
    if (strcmp(argv[1], "undo")) return patch(atoi(argv[1]));
    umount2(LIB, MNT_DETACH | UMOUNT_NOFOLLOW);   // 没盖过就是 EINVAL，不用管
    return 0;
}
