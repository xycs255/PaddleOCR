// 有的厂商不用安卓的振动接口：系统服务打开自己目录里的一个波形文件，读出来再交给自己的驱动。魅族的 Flyme 就是：
// RealityTapManager 打开 /vendor/etc/awa/<名字>.he，再交给 vendor.awa.reality.IRealityTap。底座里目录和驱动都没有，打不开就写一行日志完事，
// 不退回标准振动，所以一下也不振（v171、v173 真机日志）。
//
// 做法：放一个这样的目录，里面每个名字都是一个**空目录**，不是文件。
//   · 打开目录是成的，内核会告诉看着它的人（inotify 的 IN_OPEN，带名字）：vmvib 就知道系统想振哪一个，见 vmvib-hapfile.h。
//   · Java 打开以后先看是不是目录，是就当打不开（IoBridge.open 抛 FileNotFoundException，EISDIR），和没有这个文件时抛的是同一种、
//     从同一行抛出来，厂商自己接得住（日志里看得到它接住了）。放一个读得懂的波形文件，它就会接着去叫那个不在的驱动，
//     在系统服务的主线程里，云端没有它的代码，不知道会不会崩；放目录就走不到那一步，也用不着写波形的内容。
//
// 由 vinit.c 的 vibrator() 在换上 vmvib 时调。只有标准布局的清单里有这一行才做（App 在系统里找到了这套东西才写，见 HapFiles.java）：
//   hapfiles <目录> <后缀> <名字,名字…>
// 目录只能是 /vendor/etc 下面的一个，底座里本来就有的不动。附加内核参数 vm.vib_files=0 不做。
// 开着机还能往里添：App 从系统日志里学到新名字，root 直接 mkdir 就行，所以这里不挂成只读（里面没有内容，改了也没有用处）。
//
// 另外总有一个 HAPF_TRY：「试震动」打开的是它，真的系统不会要这个名字，次数就不会和系统自己打开的混在一起。不算在 <几个名字> 里。
//
// App 要认的日志：vmvib files ok <几个名字> <目录>、vmvib files skipped（<原因>）
#define HAPF_COPY "/debug_ramdisk/hapfiles"
#define HAPF_TRY "vm_try"   // 和 vmvib-hapfile.h、HapFiles.TRY 一样

// 清单里的名字，逗号隔开
static int hapf_names(const char *s) {
    for (;; s++) {
        size_t n = strcspn(s, ",");
        if (!n || n > 60 || *s == '.') return 0;
        s += n;
        if (!*s) return 1;
    }
}

static int hapf_line(char *const w[]) {
    static const char ETC[] = "/vendor/etc/";
    return !strncmp(w[0], ETC, sizeof ETC - 1) && rom_chars(w[0] + sizeof ETC - 1, "", 30) &&
           w[1][0] == '.' && rom_chars(w[1] + 1, "", 10) && rom_chars(w[2], ".,-", 30000) && hapf_names(w[2]);
}

// 放好了返回那个目录，给 vmvib 当参数；不做、没做成返回 NULL
static const char *hapf_lay(void) {
    char v[8] = "", p[200];
    int i = 0, k = 0, fd = -1;
    while (i < rom_n && !rom_is(i, "hapfiles")) i++;
    if (i == rom_n) return NULL;
    const char *dir = rom[i].w[0], *why = NULL;
    cmdline_get("vm.vib_files", v, sizeof v);
    if (!strcmp(v, "0")) why = "启动参数说不要";
    else if ((fd = rom_open(dir, O_PATH)) >= 0) why = "底座里本来就有";
    else if (errno != ENOENT) why = strerror(errno);
    if (fd >= 0) close(fd);
    fd = -1;
    if (!why) {
        // 这时还没切换根目录，/debug_ramdisk 是我们自己挂的内存盘，里面没有镜像的东西
        snprintf(p, sizeof p, NEWROOT HAPF_COPY "/" HAPF_TRY "%s", rom[i].w[1]);
        if (mkdir(NEWROOT HAPF_COPY, 0755) < 0 || chmod(NEWROOT HAPF_COPY, 0755) < 0 || mkdir(p, 0755) < 0 || chmod(p, 0755) < 0) why = strerror(errno);
        for (const char *s = rom[i].w[2]; !why; s++) {
            size_t n = strcspn(s, ",");
            snprintf(p, sizeof p, NEWROOT HAPF_COPY "/%.*s%s", (int)n, s, rom[i].w[1]);
            if (mkdir(p, 0755) == 0 && chmod(p, 0755) == 0) k++;
            else if (errno != EEXIST) why = strerror(errno);
            s += n;
            if (!*s) break;
        }
    }
    if (!why) {
        fd = rom_open(HAPF_COPY, O_PATH | O_DIRECTORY);
        if (fd < 0 || rom_add("/vendor/etc", dir + sizeof "/vendor/etc/" - 1, fd) < 0) why = strerror(errno);
        if (fd >= 0) close(fd);
    }
    if (why) { say("vmvib files skipped（%s）：厂商自己的触感不会振", why); return NULL; }
    say("vmvib files ok %d %s", k, dir);
    return dir;
}
