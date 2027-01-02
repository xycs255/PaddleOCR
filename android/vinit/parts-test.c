// 底层分区（parts.h）的离线测试，由 parts-test.sh 调：parts-test <盘名,盘名,…>
// 照 main() 的先后把 parts.h 的几个函数跑一遍，挂载和文件由脚本查。日志在标准输出。
#define main vinit_main
#include VINIT
#undef main

int main(int argc, char **argv) {
    char *names[20];
    int n = 0;
    if (argc < 2) return 2;
    for (char *s = strtok(argv[1], ","); s && n < 20; s = strtok(NULL, ",")) names[n++] = s;
    setvbuf(stdout, NULL, _IONBF, 0);
    int has = parts_mount(names, n);
    parts_nodes();
    parts_rules();
    char out[256] = "a=1\n", ctx[400] = "";
    parts_props(out, sizeof out, 4);
    parts_contexts(ctx, sizeof ctx);
    printf("HAS %d\nPROPS %sCTX %s\nFSTAB %s\n", has, out, ctx, parts_fstab());
    return 0;
}
