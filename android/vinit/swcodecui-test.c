// swcodecui-test.sh 用的小程序：
//   rc          对 NEWROOT 里的系统跑 vinit.c 的 swcodec_ui_rc()，退出码 0 = 加了，3 = 没加
//   map 文件    按可执行映射、一直拿着（模拟正在用这份库的服务），映射好了打印一行
#define main vinit_main
#include "vinit.c"
#undef main
#include <sys/mman.h>
int main(int argc, char **argv) {
    if (argc == 2 && !strcmp(argv[1], "rc")) return swcodec_ui_rc() ? 0 : 3;
    if (argc != 3 || strcmp(argv[1], "map")) return 2;
    int fd = open(argv[2], O_RDONLY);
    if (mmap(0, 4096, PROT_READ | PROT_EXEC, MAP_PRIVATE, fd, 0) == MAP_FAILED) { perror("mmap"); return 1; }
    close(fd);
    puts("mapped");
    fflush(stdout);
    pause();
    return 0;
}
