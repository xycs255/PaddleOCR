// 厂商整套系统（v156）：分区比谷歌的多十来个（/my_product 这些），怎么挂由 App 写在 initramfs 的 /rom/plan 里，这里照着做。
// 没有这个文件时，下面的函数除了找一次文件什么也不做。由 vinit.c 包含，离线测试 rom-test.sh。
//
//   vmrom 1                                第一行，版本
//   layout standard                        只能是第二行。标准布局：没有 my_* 的都是。换一套做法，见下面
//   disk <名字> /mnt/vendor/my_X           这块盘不在 main() 的循环里挂（那时 /mnt 还没有，挂上也会被盖住），之后只读挂到这里
//   empty /mnt/vendor/my_X                 建个空目录
//   bind /mnt/vendor/my_X /my_Y
//   part <名字> <到哪> must|may             别的系统分区（小米 mi_ext、三星 prism……）：和 disk 一样先不挂，之后只读挂到这里，见 rom_spot()。
//                                          must 的挂不上和 disk 一样停机；may 的（它自己的挂载表写着 nofail，或者表里没提）只记一行，接着开机
//   link <从哪> <到哪>                       把挂好的那几处绑到根目录下本来就有的一个目录。来源只能在前面 part、link 写过的地方里
//   overlay <到哪> <来源:来源…>              只读叠加，先写的在上层。来源不在的去掉；到哪不在就不挂。路径里有链接的不做。
//                                          只写系统自己的 init 不会叠的：它看到 /product/lib64 已经挂了就整组不叠，见 App 的 RomMounts
//   apex <盘> <盘里的文件> <目录> <文件名>    给 /system_ext/apex 或 /system/apex 添一个文件，盘用完就卸
//   vendor-ndk <版本>                      /system_ext 的 VINTF 清单里没有就补
//   prop <名字>=<值>                       写进 my_company 的 build.prop：init 最后才读它，盖得过别的分区
//   file /mnt/vendor/my_company/<路径> <内容>  放一个一行的小文件，上面的目录没有就建。包里真有 my_company 时不放（那是只读的盘）
//   blank <路径>                           把一个文件换成空的，只能是 /system_ext/etc 下面的，和 rom_blankable() 里写死的两个。没有这个文件就不管
//   feature-off <那份配置> <名字>            画面合成的功能表（只认 ROM_FEATURES 这一份）里的这一项关掉。表里没有、本来就关着的不动
//   haptics <波形表> <功能> <功能> <功能>     登记厂商的触感功能（只认 ROM_WAVES 和 ROM_LMOTOR 起的三个）。换上了 vmvib 才登记，见 rom_waves()；
//                                          这一行不算在 rom done 里，结果在 vmvib rom 那一行
//   hapfiles <目录> <后缀> <名字,名字…>        只有标准布局能写。放一个厂商找波形文件的目录，见 hapfile.h；也不算在 rom done 里
//   disable <脚本.rc> <服务>                 开机脚本里的这个服务不自动起，被起来了退出也不再重来。没有这个文件就不管
//   group <一行> / passwd <一行>            接到 /vendor/etc 的同名文件后面
//   give <目录>                             厂商系统会读、底座没有的配置，App 从刷机包的 odm 里原样取的，在 /rom/give<目录> 里。只读放到原路径，
//                                          目录写死在 rom_gives()。现在只有相机这一组，这次开着相机才放，见 rom_do_give()
//   app-back <包名>                         开机时把这个包给 0 号用户放回去（App 停过它，停了以后更糟，或者用户按了放回），见 rom_back()
//   end                                    最后一行，没有就是文件不全
//
// 标准布局（rom_std）和上面不同的：
//   · disk、empty、bind、blank、feature-off、haptics 都是给 OPLUS 的，写了就算计划不对。
//   · prop 没有 my_company 可写，接在 /product/etc/build.prop 的一份拷贝后面，再绑回去。安卓 13 到 16 的 init（PropertyLoadBootDefaults）
//     把各分区的 build.prop 依次读进一张表再一起设，同名的后读的算，ro.* 也一样；顺序是 system → system_ext → vendor → odm → product，
//     product 最后。没有这个文件就往 /product/etc 里添一个（老式的 /product/default.prop、/product/build.prop 先抄进来：有了新的，init 就不读它们）。
//   · file 只能是 /product、/system_ext、/system 的 etc/sysconfig 里我们自己的 com.vm.*.xml，用 rom_add() 往那个目录里添。
//   · 不做亮度补丁、性能库替身、sysrq、opex、romsoc、触感：都是照 OPLUS 的代码定的。后台只用一半的核照做。
//   绑上去的不会再被盖掉：第一阶段的活是我们自己干的，后面跑的是 init selinux_setup，它的 MountMissingSystemPartitions() 看到 /proc/mounts 里
//   已经有 /product、/system_ext 就跳过；第二阶段只在 /vendor 上叠（fs_mgr_vendor_overlay_mount_all），读属性在这以后。SELinux 严格时
//   sel.h 按挂载表给绑上去的文件写上原来那个文件（新添的跟着目录）的标签，都是 system_file。
//
// 计划有一点不对就停机，那时什么都还没挂。disk、must 的 part 挂不上：别的照做、都打出来，再停机（少几个分区开进去，
// 包管理会把找不到的系统应用连数据一起删掉）。其余的失败只记一行。
// App 要认的日志：rom plan lines=（要做的条数）、rom bg cpus=、rom soc 、rom perf （ok、off、skipped；undone 是 zygote 起不来，init 把它撤了）、rom ok|warn <动词> <到哪> …（hidl、svc 不是计划里的，见 rom_lack()）、rom fail disk|part <名字> <原因>、rom done ok= warn= fail=
//
// 镜像不可信：新根里的路径都用 openat2(RESOLVE_IN_ROOT) 打开，再从 /proc/self/fd/N 挂。这时还没 chroot，
// 直接用 NEWROOT 拼路径的话，镜像里一个绝对链接就能让挂载或写文件落到 initramfs 上。
#include <linux/openat2.h>
#include <sys/syscall.h>
#ifndef ROM_PLAN
#define ROM_PLAN "/rom/plan"
#endif
#ifndef ROM_DISK    // 盘先挂在这里，认好了再挪走
#define ROM_DISK "/rom/disk"
#endif
#ifndef ROM_DIR     // 重做目录用的 tmpfs，做好了再挪走
#define ROM_DIR "/rom/dir"
#endif
#ifndef ROM_GIVE    // App 放配置的地方；ROM_GIVEN 是拷过去的那份内存盘
#define ROM_GIVE "/rom/give"
#endif
#ifndef ROM_GIVEN
#define ROM_GIVEN "/rom/given"
#endif
#ifndef ROM_SYSRQ
#define ROM_SYSRQ "/proc/sysrq-trigger"
#endif
#ifndef ROM_NCPU
#define ROM_NCPU rom_ncpu()
#endif
#define ROM_EMPTY "/debug_ramdisk/rom-empty"
#define ROM_LINES 256            // 连头尾、空行和注释一起算
#define ROM_BYTES (64 * 1024)
#define ROM_LAYERS 32            // 一处最多叠几层
#define COMPANY "/mnt/vendor/my_company"
#define PRODUCT_PROP "/product/etc/build.prop"
#define ROM_FEATURES "/my_product/vendor/etc/multimedia_display_feature_config.xml"
#define ROM_WAVES "/my_product/etc/vibrator/effect_waveform.xml"
#define ROM_WAVES_MORE "/my_product/etc/vibrator/effect_waveform_override.xml"   // 系统自己也读：有的话盖过上面那份
#define ROM_LMOTOR "oplus.software.vibrator_lmvibrator"
#define ROM_QMOTOR "oplus.software.vibrator_qcom_lmvibrator"
#define ROM_XMOTOR "oplus.hardware.vibrator_xlinear_type"
#define ROM_DECLARES "/my_product/etc/permissions/com.oppo.features_allnet_android.xml"
#define ROM_MOTOR_XML COMPANY "/etc/extension/com.vm.vibrator.xml"
#ifndef QPERF_SHIM
#define QPERF_SHIM "/vmqperf.so"
#endif

struct rom_line { char *verb, *w[4]; };   // prop、group、passwd 后面的整段都在 w[0]
static struct rom_line rom[ROM_LINES];
static int rom_std;   // 标准布局
static int rom_on, rom_n, rom_ok, rom_warn, rom_fail, rom_root = -1;

// 标准布局留着「有指纹」这条功能声明，原版、GSI 和一加的那份照旧换掉（一加的 my_stock 另有一份，换了也删不掉）。
//
// 为什么留：vinit 在 /vendor 里把功能声明成不可用，标准布局上真的删得掉，系统就不注册 fingerprint，FingerprintManager 是 null，
// 厂商的程序不检查就用。魅族 22 的 Flyme 走到开机引导的指纹那页就崩，设置的开机广播也崩（v171 真机日志）。
// 留着以后指纹服务照常起来，问「录过没有」答没有，和一加的系统一样。不伪造已经录入的指纹。
//
// 指纹 HAL 和它在 VINTF 里的声明都不动，要留就一起留：
//   空转早就在 App 那头治好了。它要连宿主的 qemud:fingerprintlisten，以前我们一连上就断，它马上再连，占满一个核；
//   现在渲染器接着、什么都不说（vmgfx.cpp 的 isQemudService），它停在 epoll_wait 里，每 250 毫秒醒一次。
//   一加的系统一直这样跑：v168、v169 的三份日志里它报出「一个都没录」以后再没有出过声，也不在内核采样到的程序里。
//   停掉 HAL、留着声明：指纹服务用 waitForDeclaredService 等它，没有超时，每秒还去拉它一次。
//   连声明也去掉：安卓 16 的指纹服务总会再加一个 virtual 的实例，只剩它时怎么走没有真机日志，不碰。
// 附加内核参数 vm.rom.fp=0 退回 v171 的样子。
static int rom_keeps_fp(void) {
    char v[8];
    if (!rom_std || (cmdline_get("vm.rom.fp", v, sizeof v) && !strcmp(v, "0"))) return 0;
    say("rom fingerprint 标准布局：功能声明留着（没有录入）");
    return 1;
}

// ---- 蓝牙：有适配器，状态是关（标准布局） ----
// 虚拟机没有蓝牙芯片。以前把两条功能声明都删掉，系统就没有 bluetooth_manager，BluetoothAdapter.getDefaultAdapter() 是 null，厂商的程序
// 不检查就用：Flyme 的 com.upuphone.starrynet 每秒崩三次多（v173 真机日志，两分钟 395 次），「设置」的首页也因此打不开。
// 标准布局上现在留着声明，蓝牙管理服务照常起来，状态一直是「关」。不起 com.android.bluetooth，不连任何设备，也不读手机自己的蓝牙。
// v174 在魅族 22 的 Flyme（安卓 16）上：starrynet 只起了一次，没再反复崩，「设置」也没因此崩（一份三分多钟的真机日志，用户也这么说）。
//
// com.android.bluetooth 起来就断言失败（以前的日志里每 40 秒崩一次）；安卓 14–17 的蓝牙管理服务会重试到 6 次为止，再有人请求又来一轮。
// 所以两道门都关着，各挡各的路，在系统服务刚起来时同时去关，谁也不等谁：
//   vm-btoff：用户限制 no_bluetooth。蓝牙管理服务在开机阶段看到它就不去绑蓝牙进程；用户点开关，enable() 直接回 false，打不开，不会一遍遍重试。
//   vm-btset：全局设置 bluetooth_on=0。关掉飞行模式的那条路不看限制，只看它。
// 挡不住的两处（看代码知道的，没在手机上看过），都是蓝牙程序崩几次、到上限停下，重开虚拟机就好：
//   安卓 14 和 15 的头一版，关飞行模式看的是 mEnableExternal，只在蓝牙管理服务构造时照当时的 bluetooth_on 定一次，默认是开。头一次开机
//   /data 里还没有 0，vm-btset 多半赶不上构造（v173 的 Flyme 日志里只有约 0.2 秒），那次开机里关一次飞行模式就会去起。第二次开机起没有这回事；
//   15 的后续版到 17 看的是当时的 bluetooth_on，挡得住。
//   恢复系统的设置备份，备份里开关是开：系统直接去开，两道门都不看。
// 和真手机还有一处不一样：真手机开过一次蓝牙就存着名字和地址，这里从来没开过，getName() 是 null，有权限的程序拿 getAddress() 也是 null。
// 不编造地址。v174 那份日志里没有谁因此空指针；只看过这一份，别的厂商不知道。
// 两样都存在 /data 里，每次开机再写一遍，一样的值没有别的影响。哪天真要接蓝牙，得先 pm set-user-restriction --user 0 no_bluetooth 0。
// 这是用户自己的基本限制，不是冒充设备管理员的策略；界面上怎么说由系统决定（可能写着「由管理员停用」），没在手机上看过。
//
// 没进桌面就死了 zygote：把声明改回「没有」再起，和 v173 一样（日志 rom bluetooth undone）。功能声明在系统服务起来时才读，来得及。
// 进了桌面以后不撤：那时候系统服务再死，不是它的事。
//
// 只有标准布局默认开。原版、GSI 没见过因为没有蓝牙适配器而崩的；一加的已经按组件停好了（App 的 RomSlot）。附加内核参数：
//   vm.rom.bt=0 退回 v173 的样子；vm.rom.bt=1 不管哪种系统都留（安卓 10–13 的底座除外），给手工试的
static int rom_keeps_bt(void) {
    static int keep = -1;
    char v[8];
    if (keep >= 0) return keep;
    int set = cmdline_get("vm.rom.bt", v, sizeof v) != 0;
    keep = !old_api && (set && (!strcmp(v, "0") || !strcmp(v, "1")) ? v[0] == '1' : rom_std);
    if (keep) say("rom bluetooth %s：功能声明留着，状态是关", rom_std ? "标准布局" : "vm.rom.bt=1");
    return keep;
}

static int sel_on(void);   // sel.h
#define ROM_BT_XML "/vendor/etc/permissions/android.hardware.bluetooth.xml"
// 要比 bt_gone() 的短：init 的 write 不保证先截断
#define ROM_BT_HAVE "<permissions><feature name=\"android.hardware.bluetooth\"/><feature name=\"android.hardware.bluetooth_le\"/></permissions>\n"
#define ROM_BT_GONE(q) "<permissions><unavailable-feature name=" q "android.hardware.bluetooth" q " /><unavailable-feature name=" q "android.hardware.bluetooth_le" q " /></permissions>"
#define ROM_30 "for i in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20 21 22 23 24 25 26 27 28 29 30; do "   // 脚本里不能有美元符号，init 会当成属性去展开

static void rom_bt(void) {
    cover_file(ROM_BT_XML, "bluetooth.xml", ROM_BT_HAVE);   // 没有这个文件也要关那两道门：别的文件里可能声明了
    char rc[3200];
    int strict = sel_on();
    // 严格的 SELinux 下 init 自己写不了 /vendor 里的文件，换控制台那个域去写。exec 会等它写完
    const char *dom = strict ? "vm_ctl" : "shell";
    int n = snprintf(rc, sizeof rc,
        "service vm-btset /system/bin/sh -c \""
        ROM_30 "/system/bin/cmd -w settings put global bluetooth_on 0 && log -t vmbt 'setting ok' && break; sleep 0.2; done\"\n"
        "    user root\n    group root\n    disabled\n    oneshot\n    seclabel u:r:%s:s0\n"
        "\nservice vm-btoff /system/bin/sh -c \""
        ROM_30 "/system/bin/cmd -w package set-user-restriction --user 0 no_bluetooth 1 && log -t vmbt 'restrict ok' && break; sleep 0.2; done\"\n"
        "    user root\n    group root\n    disabled\n    oneshot\n    seclabel u:r:%s:s0\n"
        "\non property:init.svc.zygote=running\n    start vm-btset\n    start vm-btoff\n"
        "\non early-init\n    setprop vm.bt 1\n\non property:sys.boot_completed=1\n    setprop vm.bt 0\n"
        "\non property:init.svc.zygote=restarting && property:vm.bt=1\n    setprop vm.bt 2\n%s"
        "    write /dev/kmsg \"vinit: rom bluetooth undone\"\n",
        dom, dom,
        strict ? "    exec u:r:vm_ctl:s0 root root -- /system/bin/sh -c \"echo '" ROM_BT_GONE("'\\''") "' > " ROM_BT_XML "\"\n"
               : "    write " ROM_BT_XML " \"" ROM_BT_GONE("'") "\"\n");
    _Static_assert(sizeof ROM_BT_GONE("'") > sizeof ROM_BT_HAVE, "要比原来的长");
    if (n < 0 || (size_t)n >= sizeof rc) die("rom bluetooth rc 太长");
    append_file(init_rc(), "init-bt.rc", rc, n);
}

// ---- 读计划 ----

static int rom_chars(const char *s, const char *more, size_t max) {
    size_t n = strlen(s);
    char set[96];
    snprintf(set, sizeof set, "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_%s", more);
    return n && n <= max && strspn(s, set) == n;
}

// |top| 后面只剩一个名字：/my_product 算，/my_product/app、/my_.. 不算
static int rom_my(const char *p, const char *top) {
    size_t n = strlen(top);
    return !strncmp(p, top, n) && rom_chars(p + n, "", 60);
}

// 盘里的路径：绝对的，没有空的、. 和 .. 这几种段
static int rom_path(const char *p) {
    if (*p != '/' || !rom_chars(p, "./@+-", 200)) return 0;
    for (; p; p = strchr(p + 1, '/')) {
        size_t n = strcspn(p + 1, "/");
        if (!n || (p[1] == '.' && (n == 1 || (n == 2 && p[2] == '.')))) return 0;
    }
    return 1;
}

// 能换成空文件的。配置文件都行；程序和库只许这两个，一个个写死，不放开整个目录
static int rom_blankable(const char *p) {
    static const char *const ALSO[] = {
        "/system/lib64/lib_oplus_security.so",   // 系统服务第二次起来时，主线程经它去等加密引擎 5 秒；加载不了只打一行日志
        "/system_ext/bin/minidumpreader",        // 等一个没有的服务 5 秒，然后空指针崩溃
    };
    if (!strncmp(p, "/system_ext/etc/", 16)) return rom_path(p);
    for (size_t i = 0; i < sizeof ALSO / sizeof *ALSO; i++) if (!strcmp(p, ALSO[i])) return 1;
    return 0;
}

static int rom_in(const char *p, const char *top) { size_t n = strlen(top); return !strncmp(p, top, n) && (!p[n] || p[n] == '/'); }

// 叠加能碰的地方：product、system_ext 和各个 my_*，整个或者里面的目录；system 只能是里面的目录
static int rom_part(const char *p) {
    return rom_path(p) && (rom_in(p, "/product") || rom_in(p, "/system_ext") || !strncmp(p, "/system/", 8) || (!strncmp(p, "/my_", 4) && p[4] && p[4] != '/'));
}

// part 能挂的地方：/mnt/vendor 下面一个目录（没有就建）、根目录下本来就有的一个目录、系统那三个分区里面的目录。
// KEEP 是系统自己要用的，和 App 的 RomKnow.ROOT_KEEP 一样，改了两边一起改
static int rom_spot(const char *p, int top) {
    static const char *const KEEP[] = { "system", "vendor", "product", "system_ext", "odm", "vendor_dlkm", "odm_dlkm", "system_dlkm", "data", "data_mirror", "metadata",
        "dev", "proc", "sys", "config", "apex", "bootstrap_apex", "linkerconfig", "mnt", "storage", "sdcard", "etc", "bin", "lib", "lib64", "init", "cache", "tmp", "d", "acct",
        "debug_ramdisk", "postinstall", "second_stage_resources", "rom" };
    if (!top && rom_my(p, "/mnt/vendor/")) return 1;
    if (!top && rom_path(p) && (!strncmp(p, "/system/", 8) || !strncmp(p, "/product/", 9) || !strncmp(p, "/system_ext/", 12))) return 1;
    if (!rom_my(p, "/")) return 0;
    for (size_t i = 0; i < sizeof KEEP / sizeof *KEEP; i++) if (!strcmp(p + 1, KEEP[i])) return 0;
    return 1;
}

// 在 |end| 以前的 part、link 写过的地方里
static int rom_placed(const char *p, const struct rom_line *end) {
    for (const struct rom_line *l = rom; rom_path(p) && l < end; l++)
        if ((!strcmp(l->verb, "part") || !strcmp(l->verb, "link")) && rom_in(p, l->w[1])) return 1;
    return 0;
}

// 来源还可以写成 /mnt/vendor/my_X，或者前面 part、link 写过的地方里。空的一段不算
static int rom_layers(const char *s, const struct rom_line *end) {
    int n = 0;
    for (;; s++) {
        char p[202];
        size_t k = strcspn(s, ":");
        if (k >= sizeof p || ++n > ROM_LAYERS) return 0;
        snprintf(p, sizeof p, "%.*s", (int)k, s);
        if (!rom_part(p) && !(rom_path(p) && !strncmp(p, "/mnt/vendor/my_", 15) && p[15] && p[15] != '/') && !rom_placed(p, end)) return 0;
        s += k;
        if (!*s) return 1;
    }
}

// 系统这一边的开机脚本
static int rom_script(const char *p) {
    const char *at = strstr(p, "/etc/init/");
    size_t n = strlen(p);
    return at && rom_part(p) && !memchr(p + 1, '/', at - p - 1) && n > 3 && !strcmp(p + n - 3, ".rc");
}

// 这几块盘 main() 要自己挂或者留给第二阶段，计划不能拿走
static int rom_name(const char *s) {
    static const char *const OURS[] = { "system", "vendor", "product", "system_ext", "system_dlkm", "metadata", "userdata", "init_boot", "boot", "misc", "parts" };
    for (size_t i = 0; i < sizeof OURS / sizeof OURS[0]; i++) if (!strcmp(s, OURS[i])) return 0;
    return rom_chars(s, "", 60);
}

// 标准布局能添的小文件：安卓自己读的那几个目录，名字是我们的，不会和系统带的撞上
static int rom_sysconfig(const char *p) {
    static const char *const DIRS[] = { "/product/etc/sysconfig/", "/system_ext/etc/sysconfig/", "/system/etc/sysconfig/" };
    size_t n = strlen(p);
    for (size_t i = 0; i < sizeof DIRS / sizeof *DIRS; i++) {
        size_t k = strlen(DIRS[i]);
        if (!strncmp(p, DIRS[i], k)) return !strncmp(p + k, "com.vm.", 7) && !strchr(p + k, '/') && rom_path(p) && n > k + 11 && !strcmp(p + n - 4, ".xml");
    }
    return 0;
}

// give 能放的目录，要多放一组就在这里加一个（App 那边是 RomGive.FILES）。只许 /odm/etc 下面的，父目录底座里可以没有
static int rom_gives(const char *p) { return !strcmp(p, "/odm/etc/camera"); }

static int hapf_line(char *const w[]);   // 见 hapfile.h
// 把一行拆开放进 l。返回 NULL 表示没问题，否则是哪里不对
static const char *rom_parse(char *s, struct rom_line *l) {
    static const struct { const char *verb; int words, oplus; } V[] = {   // words：0 = 后面整段算一个；oplus：1 = 标准布局不认，-1 = 只有标准布局认
        { "disk", 2, 1 }, { "part", 3, 0 }, { "link", 2, 0 }, { "empty", 1, 1 }, { "bind", 2, 1 }, { "overlay", 2, 0 }, { "disable", 2, 0 }, { "apex", 4, 0 }, { "app-back", 1, 0 }, { "vendor-ndk", 1, 0 }, { "prop", 0, 0 },
        { "file", 0, 0 }, { "blank", 1, 1 }, { "feature-off", 2, 1 }, { "haptics", 4, 1 }, { "hapfiles", 3, -1 }, { "give", 1, 0 }, { "group", 0, 0 }, { "passwd", 0, 0 },
    };
    size_t i = 0;
    int n = 0;
    l->verb = strsep(&s, " ");
    while (i < sizeof V / sizeof V[0] && strcmp(l->verb, V[i].verb)) i++;
    if (i == sizeof V / sizeof V[0]) return "不认识的动词";
    if (!V[i].words && s) l->w[n++] = s;
    while (V[i].words && s && n < 4) l->w[n++] = strsep(&s, " ");
    if (n != (V[i].words ? V[i].words : 1) || (V[i].words && s)) return "字数不对";
    if (rom_std && V[i].oplus > 0) return "标准布局没有这一行";
    if (!rom_std && V[i].oplus < 0) return "只有标准布局有这一行";
    char **w = l->w;
    int good;
    switch (l->verb[0]) {
    // my_company 上面不叠：属性和小文件都写在它里面
    case 'o': good = rom_part(w[0]) && !rom_in(w[0], "/my_company") && rom_layers(w[1], l); break;
    case 'l': good = rom_placed(w[0], l) && rom_spot(w[1], 1); break;
    case 'd': good = l->verb[3] != 'k' ? rom_script(w[0]) && rom_chars(w[1], ".-", 100) : rom_name(w[0]) && rom_my(w[1], "/mnt/vendor/my_"); break;
    case 'e': good = rom_my(w[0], "/mnt/vendor/my_"); break;
    case 'b': good = l->verb[1] == 'l' ? rom_blankable(w[0]) : rom_my(w[0], "/mnt/vendor/my_") && rom_my(w[1], "/my_"); break;
    case 'a': if (l->verb[2] == 'p') { good = 1; break; }   // app-back，在下面看
              good = rom_name(w[0]) && rom_path(w[1]) && (!strcmp(w[2], "/system_ext/apex") || !strcmp(w[2], "/system/apex")) &&
                     w[3][0] != '.' && rom_chars(w[3], ".@+-", 100); break;
    case 'g': good = l->verb[1] == 'r' ? w[0][0] && w[0][0] != ' ' : rom_gives(w[0]); break;
    case 'h': good = l->verb[3] == 'f' ? hapf_line(w) : !strcmp(w[0], ROM_WAVES) && !strcmp(w[1], ROM_LMOTOR) && !strcmp(w[2], ROM_QMOTOR) && !strcmp(w[3], ROM_XMOTOR); break;
    case 'v': good = strspn(w[0], "0123456789") == strlen(w[0]) && w[0][0] && strlen(w[0]) < 5; break;
    default: good = w[0][0] && w[0][0] != ' ';
    }
    if (!strcmp(l->verb, "prop") && good) {
        char *eq = strchr(w[0], '=');
        if (eq) *eq = 0;
        good = eq && rom_chars(w[0], ".:@-", 200);
        if (eq) *eq = '=';
    }
    if (!strcmp(l->verb, "part")) good = rom_name(w[0]) && rom_spot(w[1], 0) && (!strcmp(w[2], "must") || !strcmp(w[2], "may"));
    if (!strcmp(l->verb, "app-back")) good = rom_chars(w[0], ".", 150) && strchr(w[0], '.');
    if (!strcmp(l->verb, "feature-off")) good = !strcmp(w[0], ROM_FEATURES) && rom_chars(w[1], "", 60);
    if (!strcmp(l->verb, "file") && good) {
        w[1] = strchr(w[0], ' ');
        if (!w[1] || !w[1][1]) return "字数不对";
        *w[1]++ = 0;
        good = rom_std ? rom_sysconfig(w[0]) : !strncmp(w[0], COMPANY "/", sizeof COMPANY) && rom_path(w[0]) && strcmp(w[0], COMPANY "/build.prop");
    }
    return good ? NULL : "不在允许的范围";
}

// main() 挂分区之前调
static void rom_load(void) {
    static char text[ROM_BYTES + 2];
    ssize_t n = slurp(ROM_PLAN, text, sizeof text);
    if (n == -1 && errno == ENOENT) return;
    errno = 0;
    if (n < 0) die("rom plan 读不了、是空的或者超过 %d 字节", ROM_BYTES);
    for (ssize_t i = 0; i < n; i++)
        if (text[i] != '\n' && (text[i] < ' ' || text[i] > '~')) die("rom plan 第 %zd 个字节不是普通的 ASCII", i + 1);
    char *s = text;
    int no = 0, end = 0;
    for (char *eol; (eol = strchr(s, '\n')); s = eol + 1) {
        *eol = 0;
        const char *why = ++no > ROM_LINES ? "太多行" : end ? "end 后面还有东西" : NULL;
        if (!why && no == 1) why = strcmp(s, "vmrom 1") ? "版本不认识" : NULL;
        else if (!why && !strcmp(s, "end")) end = 1;
        else if (!why && no == 2 && !strcmp(s, "layout standard")) rom_std = 1;
        else if (!why && *s && *s != '#') {
            char copy[120];   // rom_parse 会把空格换掉
            snprintf(copy, sizeof copy, "%.119s", s);
            if ((why = rom_parse(s, &rom[rom_n++]))) die("rom plan 第 %d 行：%s：%s", no, why, copy);
        }
        if (why) die("rom plan 第 %d 行：%s：%.120s", no, why, s);
    }
    if (!end || *s) die("rom plan 没有 end，文件不全（%d 行）", no);
    rom_on = 1;
    say("rom plan lines=%d", rom_n);
    if (rom_std) say("rom layout standard（只给一加、OPPO、realme 的几处改动不做）");
}

static int rom_is(int i, const char *verb) { return !strcmp(rom[i].verb, verb); }

// 这块盘归计划管，main() 的循环不要挂。vndksrc 计划里可以没有提到：只为了 rom_hidl() 挂的时候
static int rom_takes(const char *name) {
    if (rom_on && !strcmp(name, "vndksrc")) return 1;
    for (int i = 0; i < rom_n; i++)
        if ((rom_is(i, "disk") || rom_is(i, "part") || rom_is(i, "apex")) && !strcmp(rom[i].w[0], name)) return 1;
    return 0;
}

// ---- 照着做 ----

static void rom_good(const char *verb, const char *where, const char *note) {
    rom_ok++;
    say("rom ok %s %s%s%s", verb, where, *note ? " " : "", note);
}

// e 是 errno，0 表示不是系统调用出的错
static void rom_bad(const char *verb, const char *where, const char *why, int e) {
    rom_warn++;
    say(e ? "rom warn %s %s %s（%s）" : "rom warn %s %s %s", verb, where, why, strerror(e));
}

static int rom_openat2(int root, const char *path, int flags, int resolve) {
    struct open_how how = { .flags = flags | O_CLOEXEC, .mode = flags & O_CREAT ? 0644 : 0, .resolve = RESOLVE_IN_ROOT | resolve };
    return syscall(SYS_openat2, root, path, &how, sizeof how);
}

static int rom_openat(int root, const char *path, int flags) { return rom_openat2(root, path, flags, 0); }

static int rom_open(const char *path, int flags) { return rom_openat(rom_root, path, flags); }

static int rom_dir(const char *path) { return rom_open(path, O_PATH | O_DIRECTORY); }

// 哪一段是链接都不行（ELOOP）：白名单只看得到字面，镜像里一个链接就能把 /product/x 变成 /vendor/etc
static int rom_plain(const char *path, int flags) { return rom_openat2(rom_root, path, O_PATH | flags, RESOLVE_NO_SYMLINKS | RESOLVE_NO_MAGICLINKS); }

// 只要普通文件：打开管道会一直等
static int rom_file(int root, const char *path) {
    struct stat st;
    int fd = rom_openat(root, path, O_PATH);
    if (fd < 0 || (!fstat(fd, &st) && S_ISREG(st.st_mode))) return fd;
    close(fd);
    errno = EINVAL;
    return -1;
}

static const char *rom_fd(int fd, char p[32]) { snprintf(p, 32, "/proc/self/fd/%d", fd); return p; }

// 用完把 to 关上。from、to 是负数时当作失败，errno 不动
static int rom_mount(int from, int to) {
    char a[32], b[32];
    int r = from < 0 || to < 0 ? -1 : mount(rom_fd(from, a), rom_fd(to, b), NULL, MS_BIND | MS_REC, NULL), e = errno;
    if (to >= 0) close(to);
    errno = e;
    return r;
}

// 把一块盘只读挂到 ROM_DISK。返回文件系统类型；不成返回 NULL，原因写进 why
static const char *rom_attach(const char *name, char *const names[], int nnames, char *why, size_t sz) {
    char dev[64];
    int i = 0;
    while (i < nnames && strcmp(names[i], name)) i++;
    if (i == nnames) { snprintf(why, sz, "vm.disks 里没有这块盘"); return NULL; }
    snprintf(dev, sizeof dev, DEV_DIR "/ubd%c", 'a' + i);
    mkdir(ROM_DISK, 0755);
    errno = 0;
    const char *type = detect_fs_try(dev, why, sz);
    if (!type || mount(dev, ROM_DISK, type, MS_RDONLY, NULL) == 0) return type;
    snprintf(why, sz, "挂不上 %s（%s，%s）", dev, type, strerror(errno));
    return NULL;
}

// |from| 的内容（-1 = 没有）后面接上 text，写成新根里的 |to|。末尾没有换行的先补一个，不多加别的：bionic 读 group 时不认空行和注释
static int rom_write(const char *to, int from, const char *text, size_t n) {
    char buf[8192], p[32], last = '\n';
    int in = from < 0 ? -1 : open(rom_fd(from, p), O_RDONLY | O_CLOEXEC);
    int out = from >= 0 && in < 0 ? -1 : rom_open(to, O_WRONLY | O_CREAT | O_TRUNC);
    int bad = out < 0;
    ssize_t r = 0;
    while (!bad && in >= 0 && (r = read(in, buf, sizeof buf)) > 0) {
        bad = write(out, buf, r) != r;
        last = buf[r - 1];
    }
    bad = bad || r < 0 || (last != '\n' && write(out, "\n", 1) != 1) || write(out, text, n) != (ssize_t)n;
    int e = errno;
    if (in >= 0) close(in);
    if (out >= 0) close(out);
    errno = e;
    return bad ? -1 : 0;
}

// 往只读的目录里添几样（是目录就添一个目录）：换成 tmpfs，原来的每一项各绑回去，再绑上新的。文件还是原来文件系统里的那个，
// apexd 照样能在它上面开循环设备，也不占内存。全做好了才挪过去盖住，中间出错（包括本来就有同名的）时原来的目录没有动过
struct rom_new { const char *name; int file; };
static int rom_adds(const char *dir, const struct rom_new *add, int n_add) {
    char q[32], link[256];
    struct stat st;
    int d = rom_open(dir, O_RDONLY | O_DIRECTORY);
    DIR *l = d < 0 ? NULL : fdopendir(d);
    if (!l) return -1;
    mkdir(ROM_DIR, 0755);
    if (mount("tmpfs", ROM_DIR, "tmpfs", MS_NOSUID | MS_NODEV, "mode=0755,size=1m") < 0) { int e = errno; closedir(l); errno = e; return -1; }
    int t = open(ROM_DIR, O_RDONLY | O_DIRECTORY | O_CLOEXEC), bad = t < 0;
    while (!bad) {
        errno = 0;
        struct dirent *e = readdir(l);
        if (!e) { bad = errno != 0; break; }
        const char *n = e->d_name;
        if (!strcmp(n, ".") || !strcmp(n, "..")) continue;
        int f = openat(d, n, O_PATH | O_NOFOLLOW | O_CLOEXEC);
        bad = f < 0 || fstat(f, &st) < 0;
        if (!bad && S_ISLNK(st.st_mode)) {
            ssize_t k = readlinkat(d, n, link, sizeof link - 1);
            link[k > 0 ? k : 0] = 0;
            bad = k <= 0 || k == sizeof link - 1 || symlinkat(link, t, n) < 0;
        } else if (!bad) {
            bad = (S_ISDIR(st.st_mode) ? mkdirat(t, n, 0755) : mknodat(t, n, S_IFREG | 0644, 0)) < 0 ||
                  rom_mount(f, openat(t, n, O_PATH | O_NOFOLLOW | O_CLOEXEC)) < 0;
        }
        int err = errno;
        if (f >= 0) close(f);
        errno = err;
    }
    for (int i = 0; i < n_add && !bad; i++)
        bad = fstat(add[i].file, &st) < 0 || (S_ISDIR(st.st_mode) ? mkdirat(t, add[i].name, 0755) : mknodat(t, add[i].name, S_IFREG | 0644, 0)) < 0 ||
              rom_mount(add[i].file, openat(t, add[i].name, O_PATH | O_NOFOLLOW | O_CLOEXEC)) < 0;
    bad = bad || mount(NULL, ROM_DIR, NULL, MS_REMOUNT | MS_RDONLY | MS_NOSUID | MS_NODEV, NULL) < 0 ||
          mount(ROM_DIR, rom_fd(d, q), NULL, MS_MOVE, NULL) < 0;
    int e = errno;
    if (bad) umount2(ROM_DIR, MNT_DETACH);
    if (t >= 0) close(t);
    closedir(l);
    errno = e;
    return bad ? -1 : 0;
}

static int rom_add(const char *dir, const char *name, int file) { return rom_adds(dir, &(struct rom_new){ name, file }, 1); }

// disk 和 part。要去的地方里有链接的不挂：镜像里一个链接就能挂到别处去
static int rom_do_disk(const struct rom_line *l, char *const names[], int nnames) {
    char why[300], q[32];
    const char *to = l->w[1], *type = rom_attach(l->w[0], names, nnames, why, sizeof why);
    if (type) {
        int up = strncmp(to, "/mnt/vendor/", 12) ? -1 : rom_dir("/mnt/vendor");
        if (up >= 0) mkdirat(up, strrchr(to, '/') + 1, 0755);
        int fd = rom_plain(to, O_DIRECTORY);
        int bad = fd < 0 || mount(ROM_DISK, rom_fd(fd, q), NULL, MS_MOVE, NULL) < 0, e = errno;
        if (fd >= 0) close(fd);
        if (up >= 0) close(up);
        if (!bad) { rom_good(l->verb, to, type); return 0; }
        umount2(ROM_DISK, MNT_DETACH);
        snprintf(why, sizeof why, "挂不到 %s（%s）", to, strerror(e));
    }
    if (l->w[2] && !strcmp(l->w[2], "may")) { rom_bad(l->verb, l->w[0], why, 0); return 0; }
    rom_fail++;
    say("rom fail %s %s %s", l->verb, l->w[0], why);
    return -1;
}

static void rom_do_empty(const char *path) {
    int up = rom_dir("/mnt/vendor");
    int bad = up < 0 || (mkdirat(up, strrchr(path, '/') + 1, 0755) < 0 && errno != EEXIST), e = errno;
    if (up >= 0) close(up);
    if (bad) rom_bad("empty", path, "建不了", e);
    else rom_good("empty", path, "");
}

// bind 和 link
static void rom_do_bind(const char *verb, const char *from, const char *to) {
    int link = *verb == 'l', a = link ? rom_plain(from, O_DIRECTORY) : rom_dir(from);
    if (a < 0) { rom_bad(verb, to, "打不开来源", errno); return; }
    int b = link ? rom_plain(to, O_DIRECTORY) : rom_dir(to);
    if (b < 0) rom_bad(verb, to, "没有这个目录", errno);
    else if (rom_mount(a, b) < 0) rom_bad(verb, to, "绑定不了", errno);
    else rom_good(verb, to, "");
    close(a);
}

// 不在的来源去掉，要叠的地方不在就不挂。只剩一层时叠加挂不成，那一层要是别处的就绑过来。
// lowerdir 要写真的路径，不能写 /proc/self/fd/N：厂商的包管理到 /proc/mounts 里找 /product/priv-app 那行的 my_X 字样，
// 没有的就当没叠上，把 /my_X 里的应用再扫一遍。路径里没有链接（rom_plain），所以前面直接加 NEWROOT 就是打开的那个目录。
// 来源名（第一个参数）不能以 overlay 开头，别处替系统叠的也一样：安卓 16 QPR 起 init 加载 SELinux 时翻 /proc/mounts，有一行这样开头就当成
// adb remount 改过的调试系统，去复制 /system/xbin/overlay_remounter；正式版没有这个文件，init 当场中止
static void rom_do_overlay(const char *to, char *layers) {
    int fd[ROM_LAYERS], n = 0, own = 0, e = 0;
    struct stat t = { 0 }, st[ROM_LAYERS];
    char opt[4096] = "redirect_dir=nofollow,userxattr,lowerdir=", lost[240] = "", note[300], q[32];   // 内核最多收一页
    const char *why = NULL;
    int b = rom_plain(to, O_DIRECTORY);
    if (b < 0 && errno == ENOENT) { rom_good("overlay", to, "没有这个目录，不用挂"); return; }
    if (b < 0 || fstat(b, &t) < 0) { rom_bad("overlay", to, "打不开", errno); return; }
    for (char *p; !why && (p = strsep(&layers, ":"));) {
        int f = rom_plain(p, O_DIRECTORY), k = 0;
        size_t used = strlen(lost);
        if (f < 0 && errno == ENOENT) { snprintf(lost + used, sizeof lost - used, " %s", p); continue; }
        if (f < 0 || fstat(f, &st[n]) < 0) { why = "打不开来源"; e = errno; if (f >= 0) close(f); break; }
        while (k < n && (st[k].st_dev != st[n].st_dev || st[k].st_ino != st[n].st_ino)) k++;
        if (k < n) { close(f); continue; }   // 写了两次的只算上面那个
        own |= st[n].st_dev == t.st_dev && st[n].st_ino == t.st_ino;
        used = strlen(opt);
        fd[n++] = f;
        if ((size_t)snprintf(opt + used, sizeof opt - used, "%s" NEWROOT "%s", n > 1 ? ":" : "", p) >= sizeof opt - used) why = "来源加起来太长";
    }
    snprintf(note, sizeof note, "%d 层%s%s", n, *lost ? "，没有" : "", lost);
    if (why) rom_bad("overlay", to, why, e);
    else if (n == own) { snprintf(note, sizeof note, "%s，不用挂", own ? "只有它自己" : "来源都没有"); rom_good("overlay", to, note); }
    else if ((n > 1 ? mount("vm", rom_fd(b, q), "overlay", MS_RDONLY, opt) : rom_mount(fd[0], dup(b))) < 0) rom_bad("overlay", to, n > 1 ? "叠不上" : "绑定不了", errno);
    else rom_good("overlay", to, note);
    while (n) close(fd[--n]);
    close(b);
}

static void rom_do_apex(const struct rom_line *l, char *const names[], int nnames) {
    char why[300], where[200];
    snprintf(where, sizeof where, "%s/%s", l->w[2], l->w[3]);
    const char *type = rom_attach(l->w[0], names, nnames, why, sizeof why);
    if (!type) { rom_bad("apex", where, why, 0); return; }
    int base = open(ROM_DISK, O_PATH | O_DIRECTORY | O_CLOEXEC), f = base < 0 ? -1 : rom_file(base, l->w[1]);
    if (f < 0) rom_bad("apex", where, "盘里没有要的文件", errno);
    else if (rom_add(l->w[2], l->w[3], f) == 0) rom_good("apex", where, type);
    else if (errno == EEXIST) rom_bad("apex", where, "本来就有同名的，没有动", 0);
    else rom_bad("apex", where, "添不进去", errno);
    if (f >= 0) close(f);
    if (base >= 0) close(base);
    if (umount2(ROM_DISK, MNT_DETACH) < 0) rom_bad("apex", where, "用完的盘卸不掉", errno);
}

// 清单里声明过这个版本的 VNDK 没有（注释里的不算）
static int rom_has_ndk(const char *xml, const char *ver) {
    for (const char *v = xml; (v = xml_elem(v, "vendor-ndk")); v++) {
        const char *e = strstr(v, "</vendor-ndk>");
        for (const char *p = v; e && (p = xml_elem(p + 1, "version")) && p < e;) {
            const char *s = strchr(p, '>');
            if (!s) return 0;
            s += 1 + strspn(s + 1, " \t\r\n");
            size_t n = strspn(s, "0123456789");
            if (n == strlen(ver) && !strncmp(s, ver, n)) return 1;
        }
    }
    return 0;
}

static void rom_do_ndk(const char *ver) {
    static const char XML[] = "/system_ext/etc/vintf/manifest.xml", COPY[] = "/debug_ramdisk/rom-manifest.xml";
    static char buf[256 * 1024];
    char p[32], line[100], note[40];
    int f = rom_file(rom_root, XML);
    if (f < 0) { rom_bad("vendor-ndk", XML, "打不开", errno); return; }
    ssize_t n = slurp(rom_fd(f, p), buf, sizeof buf - sizeof line);
    size_t len = n;
    const char *at = NULL;
    snprintf(line, sizeof line, "    <vendor-ndk>\n        <version>%s</version>\n    </vendor-ndk>\n", ver);
    snprintf(note, sizeof note, "加了 %s", ver);
    for (const char *q = n < 0 ? NULL : buf; q && (q = strstr(q, "</manifest>")); q++) at = q;
    if (n < 0) rom_bad("vendor-ndk", XML, "读不了或太大", 0);
    else if (rom_has_ndk(buf, ver)) { snprintf(note, sizeof note, "本来就有 %s", ver); rom_good("vendor-ndk", XML, note); }
    else if (!at || !insert_line_before(buf, &len, sizeof buf, at, line)) rom_bad("vendor-ndk", XML, "不像预期的清单，没有动", 0);
    else {
        int c = rom_write(COPY, -1, buf, len) < 0 ? -1 : rom_open(COPY, O_PATH);
        if (rom_mount(c, rom_open(XML, O_PATH)) < 0) rom_bad("vendor-ndk", XML, "写或绑定不了", errno);
        else rom_good("vendor-ndk", XML, note);
        if (c >= 0) close(c);
    }
    close(f);
}

static int rom_company(void) {   // 包里真有 my_company 这个分区
    for (int i = 0; i < rom_n; i++) if (rom_is(i, "disk") && !strcmp(rom[i].w[1], COMPANY)) return 1;
    return 0;
}

static int rom_put(const char *path, const char *text) {
    char p[256];
    snprintf(p, sizeof p, "%s", path);
    int bad = 0;
    for (char *s = p + sizeof COMPANY; !bad && (s = strchr(s, '/')); s++) {   // 一层层建
        *s = 0;
        char *name = strrchr(p, '/');
        *name = 0;
        int up = rom_dir(p);
        *name = '/';
        bad = up < 0 || (mkdirat(up, name + 1, 0755) < 0 && errno != EEXIST);
        int e = errno;
        if (up >= 0) close(up);
        errno = e;
        *s = '/';
    }
    return bad || rom_write(path, -1, text, strlen(text)) < 0 ? -1 : 0;
}

// 标准布局：文件写在 /debug_ramdisk 里，再往只读的目录里添。目录要本来就有
static void rom_do_file_std(const char *path, const char *text) {
    static int turn;
    char copy[60], dir[204], *name;
    snprintf(copy, sizeof copy, "/debug_ramdisk/rom-file%d", turn++);
    snprintf(dir, sizeof dir, "%s", path);
    *(name = strrchr(dir, '/')) = 0;
    int c = rom_write(copy, -1, text, strlen(text)) < 0 ? -1 : rom_open(copy, O_PATH);
    if (c < 0) rom_bad("file", path, "写不了", errno);
    else if (rom_add(dir, name + 1, c) == 0) rom_good("file", path, "");
    else if (errno == EEXIST) rom_bad("file", path, "本来就有同名的，没有动", 0);
    else rom_bad("file", path, "添不进去", errno);
    if (c >= 0) close(c);
}

static void rom_do_file(const char *path, const char *text) {
    if (rom_std) rom_do_file_std(path, text);
    else if (rom_company()) rom_bad("file", path, "包里有 my_company，没有放", 0);
    else if (rom_put(path, text) < 0) rom_bad("file", path, "写不了", errno);
    else rom_good("file", path, "");
}

// 目录拷一份，只要普通文件和一层子目录。返回几个文件，-1 是没拷成
static int rom_give_copy(int from, int to, int depth) {
    int d = openat(from, ".", O_RDONLY | O_DIRECTORY | O_CLOEXEC), k = 0, bad = 0;
    DIR *l = d < 0 ? NULL : fdopendir(d);
    if (!l) return -1;
    for (struct dirent *e; !bad && (e = readdir(l));) {
        struct stat st;
        const char *n = e->d_name;
        if (!strcmp(n, ".") || !strcmp(n, "..")) continue;
        int f = openat(d, n, O_RDONLY | O_NOFOLLOW | O_NONBLOCK | O_CLOEXEC), o = -1;
        bad = f < 0 || fstat(f, &st) < 0;
        if (!bad && S_ISDIR(st.st_mode) && depth) {
            int r = mkdirat(to, n, 0755) < 0 || (o = openat(to, n, O_RDONLY | O_DIRECTORY | O_CLOEXEC)) < 0 ? -1 : rom_give_copy(f, o, depth - 1);
            bad = r < 0;
            k += bad ? 0 : r;
        } else if (!bad && S_ISREG(st.st_mode)) {
            char b[8192];
            ssize_t r = 0;
            o = openat(to, n, O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, 0644);
            bad = o < 0;
            while (!bad && (r = read(f, b, sizeof b)) > 0) bad = write(o, b, r) != r;
            bad |= r < 0;
            k += !bad;
        }
        int err = errno;
        if (o >= 0) close(o);
        if (f >= 0) close(f);
        errno = err;
    }
    int err = errno;
    closedir(l);
    errno = err;
    return bad ? -1 : k;
}

// 一加的相机先查 /odm/etc/camera/config 里的名单，打不开就当没授权，初始化没做完就崩（日志 config file not exist）。底座没有 odm。
// 系统里的 /odm 是真目录，里面的 etc 是指到 /vendor/odm/etc 的链接；底座里可能没有那个 etc，就连它一起添进 /vendor/odm。
// 内容拷到一块单独的只读内存盘，不连着 initramfs；目录 0755、文件 0644，SELinux 严格时的标签见 sel.h（vendor_configs_file，哪个域都能读）。
// 只在这次开着相机时放：相机关着没有镜头可开，放了只会让系统多走几步；相机因为开机不成被放下时，这份也跟着放下。
// 附加内核参数 vm.rom.give=0 不放
static int camera_lens(void);   // 见 vinit.c
static void rom_do_give(const char *path) {
    char v[16] = "", p[200], note[40];
    const char *why = NULL, *name = strrchr(path, '/') + 1;
    int e = 0, k = 0, c = -1;
    cmdline_get("vm.rom.give", v, sizeof v);
    if (!strcmp(v, "0")) { rom_good("give", path, "启动参数说不放"); return; }
    if (!camera_lens()) { rom_good("give", path, "这次没开相机，不放"); return; }
    int have = rom_open(path, O_PATH);
    if (have >= 0) { close(have); rom_bad("give", path, "本来就有，没有动", 0); return; }
    snprintf(p, sizeof p, ROM_GIVE "%s", path);
    int from = open(p, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    mkdir(ROM_GIVEN, 0755);
    if (from < 0) why = "没带来";
    else if (mount("tmpfs", ROM_GIVEN, "tmpfs", MS_NOEXEC | MS_NOSUID | MS_NODEV, "mode=0755,size=2m") < 0) why = "挂不上内存盘";
    if (why) { rom_bad("give", path, why, errno); if (from >= 0) close(from); return; }
    snprintf(p, sizeof p, ROM_GIVEN "/etc/%s", name);
    mode_t um = umask(0);
    if (mkdir(ROM_GIVEN "/etc", 0755) < 0 || mkdir(p, 0755) < 0 || (c = open(p, O_RDONLY | O_DIRECTORY | O_CLOEXEC)) < 0 || (k = rom_give_copy(from, c, 1)) < 0 ||
        mount(NULL, ROM_GIVEN, NULL, MS_REMOUNT | MS_RDONLY | MS_NOEXEC | MS_NOSUID | MS_NODEV, NULL) < 0) { why = "拷不过去"; e = errno; }
    umask(um);
    if (!why && rom_add("/odm/etc", name, c) < 0) {
        int etc = errno == ENOENT ? open(ROM_GIVEN "/etc", O_PATH | O_DIRECTORY | O_CLOEXEC) : -1;   // 底座的 /vendor/odm 里没有 etc
        if (etc < 0 || rom_add("/vendor/odm", "etc", etc) < 0) { why = "添不进去"; e = errno; }
        if (etc >= 0) close(etc);
    }
    if (!why && (have = rom_dir(path)) < 0) { why = "放好了，系统的路径走不到"; e = errno; }
    if (!why) close(have);
    if (c >= 0) close(c);
    close(from);
    umount2(ROM_GIVEN, MNT_DETACH);
    snprintf(note, sizeof note, "%d 个文件", k);
    if (why) rom_bad("give", path, why, e);
    else rom_good("give", path, note);
}

static void rom_do_blank(const char *path) {
    int old = rom_file(rom_root, path), c;
    if (old < 0 && errno == ENOENT) { rom_good("blank", path, "没有，不用换"); return; }
    if (old < 0) { rom_bad("blank", path, "打不开", errno); return; }
    close(old);
    c = rom_write(ROM_EMPTY, -1, "", 0) < 0 ? -1 : rom_open(ROM_EMPTY, O_PATH);
    if (rom_mount(c, rom_open(path, O_PATH)) < 0) rom_bad("blank", path, "写或绑定不了", errno);
    else rom_good("blank", path, "");
    if (c >= 0) close(c);
}

// 32 位的服务起不来，每 5 秒重来一次，有的还会连带别的服务重启。标成 disabled，按类启动时就跳过它；加 oneshot，
// 就算被别的脚本点名起来、有程序来要它的接口，退出以后也不再重来，不算「反复崩溃」，也不连带别人
static void rom_do_disable(const char *rc, const char *name) {
    static char buf[256 * 1024];
    static int turn;
    char p[32], copy[60], where[320];
    snprintf(where, sizeof where, "%s %s", rc, name);
    struct stat st;
    int f = rom_plain(rc, 0);
    if (f < 0 && errno == ENOENT) { rom_good("disable", where, "没有，不用停"); return; }
    ssize_t n = f < 0 || fstat(f, &st) < 0 || !S_ISREG(st.st_mode) ? -1 : slurp(rom_fd(f, p), buf, sizeof buf);
    if (n < 0) { rom_bad("disable", where, "打不开、是空的或太大", 0); if (f >= 0) close(f); return; }
    close(f);
    char *at = buf, *eol = NULL;
    for (; at && !eol; at = strchr(at, '\n'), at += !!at) {
        char *s = at + strspn(at, " \t");
        size_t k = strlen(name);
        if (strncmp(s, "service", 7) || !(s[7] == ' ' || s[7] == '\t')) continue;
        s += 7 + strspn(s + 7, " \t");
        if (strncmp(s, name, k) || !(s[k] == ' ' || s[k] == '\t')) continue;
        eol = strchrnul(s, '\n');
        while (*eol && eol[-1] == '\\') eol = strchrnul(eol + 1, '\n');   // 一行没写完，接着下一行
    }
    if (!eol) { rom_bad("disable", where, "脚本里没有这个服务", 0); return; }
    snprintf(copy, sizeof copy, "/debug_ramdisk/rom-rc%d", turn++);
    static const char ADD[] = "\n    disabled\n    oneshot";
    char *rest = strdup(eol);
    int c = -1;
    if (rest && (size_t)n + sizeof ADD <= sizeof buf) {
        snprintf(eol, sizeof buf - (eol - buf), "%s%s", ADD, rest);
        if (rom_write(copy, -1, buf, strlen(buf)) == 0) c = rom_open(copy, O_PATH);
    }
    free(rest);
    if (rom_mount(c, rom_open(rc, O_PATH)) < 0) rom_bad("disable", where, "写或绑定不了", errno);
    else rom_good("disable", where, "");
    if (c >= 0) close(c);
}

// <feature …> 这个标签（[s, end)）里 |key|="…" 的值从哪里开始，没有是 NULL。前后都要有空白，别的属性名字的尾巴不算
static char *rom_attr(char *s, const char *end, const char *key) {
    size_t k = strlen(key);
    for (char *p = s; (p = memmem(p, end - p, key, k)); p += k)
        if (strchr(" \t\r\n", p[-1]) && end - p > (ptrdiff_t)k + 2 && p[k] == '=' && p[k + 1] == '"') return p + k + 2;
    return NULL;
}

// 画面合成照这份表决定装哪些功能，enable="0" 的什么也不做。只改那一个字符，别的一个字节不动。注释里的不算
// 附加内核参数 vm.rom.feature=0 不关
static void rom_do_feature(const char *path, const char *name) {
    enum { MAX = 1 << 20 };
    static int turn;
    char p[32], copy[60], where[200], v[8] = "";
    size_t k = strlen(name);
    int f = rom_file(rom_root, path), found = 0, did = 0, c = -1;
    snprintf(where, sizeof where, "%s %s", path, name);
    if (f < 0 && errno == ENOENT) { rom_good("feature-off", where, "没有这份表，不用关"); return; }
    char *buf = f < 0 ? NULL : malloc(MAX);
    ssize_t n = buf ? slurp(rom_fd(f, p), buf, MAX) : -1;
    if (f >= 0) close(f);
    if (n < 0) { rom_bad("feature-off", where, "打不开、是空的或太大", 0); free(buf); return; }
    for (char *s = buf, *end; (s = strchr(s, '<')); s = end) {
        if (!strncmp(s, "<!--", 4)) { if (!(end = strstr(s + 4, "-->"))) break; continue; }
        if (!(end = strchr(s, '>'))) break;
        if (strncmp(s, "<feature", 8) || !strchr(" \t\r\n", s[8])) continue;
        char *a = rom_attr(s + 8, end, "name"), *on = rom_attr(s + 8, end, "enable");
        if (!a || strncmp(a, name, k) || a[k] != '"') continue;
        found++;
        if (on && !strncmp(on, "1\"", 2)) { *on = '0'; did++; }
        else if (!on || strncmp(on, "0\"", 2)) found = -1000;   // 没见过的写法
    }
    cmdline_get("vm.rom.feature", v, sizeof v);
    if (!strcmp(v, "0")) rom_good("feature-off", where, "启动参数说不关");
    else if (found < 0) rom_bad("feature-off", where, "写法不认识，没有动", 0);
    else if (!did) rom_good("feature-off", where, found ? "本来就关着" : "表里没有，不用关");
    else {
        snprintf(copy, sizeof copy, "/debug_ramdisk/rom-feature%d", turn++);
        if (rom_write(copy, -1, buf, n) == 0) c = rom_open(copy, O_PATH);
        if (rom_mount(c, rom_open(path, O_PATH)) < 0) rom_bad("feature-off", where, "写或绑定不了", errno);
        else rom_good("feature-off", where, "");
        if (c >= 0) close(c);
    }
    free(buf);
}

// ---- 厂商的触感 ----
// 一加的系统里，选择器、开关、音量条、返回手势、来电、通知的振动大多不走安卓的标准效果，走它自己的「线性马达」服务。要登记这几个功能才有：
// lmvibrator 是有这种马达（本来写在 odm 里，我们没有 odm；没登记时那些触感整个不发，日志是 vibration absent for constant 307），
// qcom_lmvibrator 是经安卓的振动接口去叫它（系统自己写在 ROM_DECLARES 里，可是那份文件的格式 Java 那边不认，等于没登记）。
// xlinear_type 只有 SystemUI 看：没有它，音量条、亮度条拖动时不发那三个触感。
// 只登记第一个会去找厂商自己的接口，一样不振；都登记，vmvib 就要认它的波形编号（见 vmvib.c）。所以三样绑在一起：
// 换上了 vmvib、系统自己说是这一种、波形表读得懂，才登记；缺一样就都不做，和原来一样。附加内核参数 vm.vib_rom=0 不做。

// 表里的一份读进 ms[]。返回读懂了几条，-1 = 没有或不认识。同一个编号有两条的，RAM（马达里存好的短触感）说了算
static int rom_waves_read(const char *path, int ms[1024]) {
    enum { MAX = 1 << 20 };
    static char ram[1024];
    char p[32];
    int f = rom_file(rom_root, path), k = 0;
    char *buf = f < 0 ? NULL : malloc(MAX);
    ssize_t n = buf ? slurp(rom_fd(f, p), buf, MAX) : -1;
    if (f >= 0) close(f);
    if (n < 0 || !strstr(buf, "<vibration_effect_map")) { free(buf); return -1; }
    for (char *s = buf, *end; (s = strchr(s, '<')); s = end) {
        if (!strncmp(s, "<!--", 4)) { if (!(end = strstr(s + 4, "-->"))) break; continue; }
        if (!(end = strchr(s, '>'))) break;
        if (strncmp(s, "<effect", 7) || !strchr(" \t\r\n", s[7])) continue;
        char *w = rom_attr(s + 7, end, "waveform_id"), *d = rom_attr(s + 7, end, "duration"), *t = rom_attr(s + 7, end, "type"), *e;
        if (!w || !d) continue;
        long id = strtol(w, &e, 10), v = *e == '"' ? strtol(d, &e, 10) : -1;
        if (*e != '"' || id < 0 || id >= 1024 || v <= 0 || v > 60000) continue;
        int short_ = t && !strncmp(t, "RAM\"", 4);
        if (ram[id] && !short_) continue;
        ms[id] = v;
        ram[id] = short_;
        k++;
    }
    free(buf);
    return k;
}

// 换上 vmvib 之前问：厂商的波形表，「编号:毫秒.编号:毫秒…」；空的 = 不登记，原因已经打出来了
static void rom_waves(char *out, size_t sz) {
    static int ms[1024];
    char v[8] = "", p[32], decl[65536];
    int i = 0, k;
    size_t n = 0;
    *out = 0;
    while (i < rom_n && !rom_is(i, "haptics")) i++;
    if (i == rom_n) return;
    cmdline_get("vm.vib_rom", v, sizeof v);
    int f = rom_file(rom_root, ROM_DECLARES);
    ssize_t d = f < 0 ? -1 : slurp(rom_fd(f, p), decl, sizeof decl);
    if (f >= 0) close(f);
    const char *says = d > 0 ? strstr(decl, ROM_QMOTOR) : NULL, *why = !strcmp(v, "0") ? "启动参数说不要" : rom_company() ? "包里有 my_company"
        : !says || !strchr("\"'", says[sizeof ROM_QMOTOR - 1]) ? "系统没说是这一种马达" : NULL;
    if (!why && (k = rom_waves_read(ROM_WAVES, ms)) < 0) why = "没有波形表，或者不认识";
    else if (!why && (!ms[1] || !ms[2])) why = "波形表里没有最常用的两个";   // 点按、轻点
    if (why) { say("vmvib rom skipped（%s）：厂商自己的触感不会振", why); return; }
    rom_waves_read(ROM_WAVES_MORE, ms);
    for (i = k = 0; i < 1024; i++) if (ms[i] && n < sz) n += snprintf(out + n, sz - n, "%s%d:%d", n ? "." : "", i, ms[i]), k++;
    if (n >= sz) { *out = 0; say("vmvib rom skipped（波形表太长）：厂商自己的触感不会振"); return; }
    say("vmvib rom waves=%d", k);
}

// 换上了以后：登记那几个功能。我们的以后起不来，init 换回样品时把它也拿掉
static void rom_waves_on(void) {
    static const char XML[] = "<oplus-config><oplus-feature name=\"" ROM_LMOTOR "\"/><oplus-feature name=\"" ROM_QMOTOR "\"/><oplus-feature name=\"" ROM_XMOTOR "\"/></oplus-config>\n";
    static const char BACK[] = "\non property:init.svc.vendor.vibrator-default=restarting\n    rm " ROM_MOTOR_XML "\n";
    if (rom_put(ROM_MOTOR_XML, XML) < 0) { say("vmvib rom skipped（写不了 " ROM_MOTOR_XML "，%s）：厂商自己的触感不会振", strerror(errno)); return; }
    append_file(init_rc(), "init-vibrom.rc", BACK, sizeof BACK - 1);
    say("vmvib rom ok");
}

// 高通性能库的替身（见 vmqperf.c）。只在框架里有那个类、两个库都在的系统上做；没有那个类的（联发科等）一个字都不提。
// 先把原来的 compiler_rt 挪到没有人载入的 libqti_performance.so 上，再把替身盖在 compiler_rt 上。两步都成才算，不成就撤掉，和原来一样。
// config.disable_renderscript 开着时 zygote 不载入 compiler_rt，替身没有用，不做。
// 它万一让 zygote 起不来，手机上就停在开机动画：所以还没进过桌面时 zygote 一死就由 rom_rc() 的几行撤掉，init 再起它时和没做过一样。
// 附加内核参数 vm.rom.perf=0 不做。返回做没做
#define QPERF_RT "/system/lib64/libcompiler_rt.so"
#define QPERF_QTI "/system_ext/lib64/libqti_performance.so"
static int rom_qperf(void) {
    static const char RT[] = QPERF_RT, QTI[] = QPERF_QTI;
    static const char *const PROPS[] = { "/system/build.prop", "/system_ext/etc/build.prop", "/product/etc/build.prop", "/vendor/build.prop", "/my_manifest/build.prop", "/my_product/build.prop" };
    static char buf[128 * 1024];
    char v[8] = "", p[32];
    const char *why = NULL;
    int jar = rom_file(rom_root, "/system/framework/QPerformance.jar");
    if (jar < 0) return 0;
    close(jar);
    cmdline_get("vm.rom.perf", v, sizeof v);
    if (!strcmp(v, "0")) { say("rom perf off"); return 0; }
    for (size_t i = 0; i < sizeof PROPS / sizeof *PROPS; i++) {
        int f = rom_file(rom_root, PROPS[i]);
        if (f >= 0 && slurp(rom_fd(f, p), buf, sizeof buf) > 0 && (strstr(buf, "config.disable_renderscript=1") || strstr(buf, "config.disable_renderscript=true"))) why = "这个系统不载入 compiler_rt";
        if (f >= 0) close(f);
    }
    int rt = rom_file(rom_root, RT), qti = rom_file(rom_root, QTI), shim = open(QPERF_SHIM, O_PATH | O_CLOEXEC);
    if (!why) why = shim < 0 ? "没带 vmqperf.so" : rt < 0 ? "没有 libcompiler_rt.so" : qti < 0 ? "没有 libqti_performance.so" : NULL;
    chmod(QPERF_SHIM, 0644);
    if (!why && rom_mount(rt, rom_open(QTI, O_PATH)) < 0) why = strerror(errno);
    else if (!why && rom_mount(shim, rom_open(RT, O_PATH)) < 0) {
        why = strerror(errno);
        int back = rom_open(QTI, O_PATH);
        if (back >= 0) { umount2(rom_fd(back, p), MNT_DETACH); close(back); }
    }
    if (rt >= 0) close(rt);
    if (qti >= 0) close(qti);
    if (shim >= 0) close(shim);
    if (why) say("rom perf skipped（%s）：没有性能库的替身，冷启动应用时系统服务可能崩", why);
    else say("rom perf ok");
    return !why;
}

static void rom_done(void) { say("rom done ok=%d warn=%d fail=%d", rom_ok, rom_warn, rom_fail); }

// 开着几个核。不用 sysconf：它要读 /sys，这时外面还没有挂
static int rom_ncpu(void) {
    unsigned char set[128] = { 0 };
    long n = syscall(SYS_sched_getaffinity, 0, sizeof set, set);
    int k = 0;
    for (long i = 0; i < n; i++) k += __builtin_popcount(set[i]);
    return k;
}

// 后台的应用只用前一半的核。init.rc 把每一组都抄成全部的核，真机上由厂商 vendor 里的脚本收窄，我们没有那个 vendor，
// 开机和切应用时后台那几十个进程就和桌面抢。写在 on boot：这些组在 on init 里才建好、抄成全部的核，早了会被盖掉。
// 不碰 system-background（画面合成服务在里面）和 top-app；l-background、h-background 开完机由厂商的系统服务自己收。
// 只收核、不降权重：后台进程可能正拿着前台在等的锁，两样一起压会让它排不上，总有一半的核可用就不会饿死。
// 附加内核参数 vm.rom.bg=0 不收，=2 再加降权重（对照用）
static size_t rom_bg(char *out, size_t sz) {
    char v[8] = "";
    int n = ROM_NCPU;
    cmdline_get("vm.rom.bg", v, sizeof v);
    if (n < 4 || !strcmp(v, "0")) { say("rom bg cpus=all（%d 个核）", n); return 0; }
    int two = !strcmp(v, "2");
    say("rom bg cpus=0-%d%s", n / 2 - 1, two ? " shares=256" : "");
    return snprintf(out, sz, "\non boot\n    write /dev/cpuset/background/cpus 0-%d\n    write /dev/cpuset/restricted/cpus 0-%d\n%s",
                    n / 2 - 1, n / 2 - 1, two ? "    write /dev/cpuctl/background/cpu.shares 256\n" : "");
}

// 开完机后改掉 ro.soc.model 的一个字母，不然浏览器内核和隔离进程多半起不来（推断，待真机日志确认），为什么见 romsoc.c。只在计划里写了那个值时做。
// 重来时先改回去：zygote 预加载和系统服务启动都要看到原来的值。要在 zygote 刚死、init 还没再起它时就动手：v159 日志里
// 预加载完（47.1 秒）过了快一秒才有 start_count:2。那一条留着兜底，本来就是的话什么也不做。
// 画面合成也是开头读，它死了会带着系统服务一起重来，这里跟着改，赶不赶得上看先后。
// 附加内核参数 vm.rom.soc=0 不做（和 v161 一样）
// 在哪个 SELinux 域里跑：宽容时借 bpfloader 的（哪个系统都有）。严格时系统策略只让 init 写属性的共享内存，bpfloader 写不了，
// 改用控制台的 vm_ctl（见 sel.h）：不用为它给别的域加规则
#define ROM_SOC "    exec_background u:r:%s:s0 root root -- /postinstall/romsoc"
static size_t rom_soc(char *out, size_t sz) {
    char v[8] = "";
    int i = 0;
    while (i < rom_n && !(rom_is(i, "prop") && !strcmp(rom[i].w[0], "ro.soc.model=vsoc_arm64"))) i++;
    if (i == rom_n) return 0;
    cmdline_get("vm.rom.soc", v, sizeof v);
    if (!strcmp(v, "0")) { say("rom soc off"); return 0; }
    // 和 bpfmaps 同一个目录。后面 bpf_maps_rc() 还会再绑一次，叠着没关系
    if (access(BPF_DIR "/romsoc", X_OK) < 0 || mount(BPF_DIR, NEWROOT "/postinstall", NULL, MS_BIND, NULL) < 0) {
        say("rom soc 放不了程序（errno %d），没加", errno);
        return 0;
    }
    say("rom soc on");
    const char *d = sel_on() ? "vm_ctl" : "bpfloader";
    return snprintf(out, sz, "\non property:sys.boot_completed=1\n" ROM_SOC " hide\n"
                    "\non property:init.svc.zygote=restarting\n" ROM_SOC " show\n"
                    "\non property:sys.system_server.start_count=*\n" ROM_SOC " show\n"
                    "\non property:init.svc.surfaceflinger=restarting\n" ROM_SOC " show\n", d, d, d, d);
}

static void rom_rc(int qperf) {
    // opex 是 OPLUS 单独更新的小包。上次装过哪些记在 /metadata 里，我们的是内存盘，关机就没了，所以每次开机它都写下「刚更新过」，
    // 包管理就照系统升级来一遍：清所有应用的代码缓存、重收证书、重新编译。包管理读它之前删掉。
    // 它先设 opex.done 再写，写齐了才设 opex.finish；属性触发要等 init 走到 late-init 末尾，实际都在写完以后。两处都删，不赌先后
    static const char RC[] = "on shutdown\n    umount " ROM_SYSRQ "\n\non property:oplus.opex.done=1\n    rm /cache/recovery/opex_update\n"
        "\non property:oplus.opex.finish=1\n    rm /cache/recovery/opex_update\n";
    // 替身的退路，见 rom_qperf()。替身撤两次：SELinux 严格时 sel_rebind() 又盖了一层，没有那层时第二次只多一行报错。
    // 进了桌面就不撤了：那以后系统服务再死，不是它的事，撤掉反而又会因为缺本地函数死
    static const char UNDO[] = "\non early-init\n    setprop vm.qperf 0\n\non property:sys.boot_completed=1\n    setprop vm.qperf 1\n"
        "\non property:init.svc.zygote=restarting && property:vm.qperf=0\n    umount " QPERF_RT "\n    umount " QPERF_RT "\n    umount " QPERF_QTI "\n"
        "    setprop vm.qperf 2\n    write /dev/kmsg \"vinit: rom perf undone\"\n";
    char rc[sizeof RC + sizeof UNDO + 1000];
    if (rom_std) {
        size_t k = rom_bg(rc, sizeof rc);
        if (k) append_file("/system/etc/init/hw/init.rc", "init-rom.rc", rc, k);
        return;
    }
    memcpy(rc, RC, sizeof RC);
    size_t n = sizeof RC - 1;
    if (qperf) { memcpy(rc + n, UNDO, sizeof UNDO); n += sizeof UNDO - 1; }
    n += rom_bg(rc + n, sizeof rc - n);
    n += rom_soc(rc + n, sizeof rc - n);
    cover_file_try(ROM_SYSRQ, "sysrq", "");
    append_file("/system/etc/init/hw/init.rc", "init-rom.rc", rc, n);
}

// App 停过一整个反复崩的系统程序（pm uninstall -k --user 0，数据留着），停了以后更糟，或者用户按了放回。
// 上次没进得去桌面的，等桌面再放就晚了，所以系统服务一起来就放。已经在的再放一遍没有影响。常驻的程序要到下次开机才会自己起来
#define ROM_BACK 8
static void rom_back(void) {
    char rc[ROM_BACK * 520 + 400];
    size_t n = snprintf(rc, sizeof rc, "service vm-appback /system/bin/sh -c \"");
    int k = 0;
    for (int i = 0; i < rom_n; i++) {
        if (!rom_is(i, "app-back")) continue;
        if (k == ROM_BACK) { rom_bad("app-back", rom[i].w[0], "太多了", 0); continue; }
        k++;
        n += snprintf(rc + n, sizeof rc - n, "%s" ROM_30 "/system/bin/cmd -w package install-existing --user 0 %s && log -t vmback '%s' && break; sleep 0.2; done",
                      k > 1 ? "; " : "", rom[i].w[0], rom[i].w[0]);
        if (n >= sizeof rc) die("app-back 太长");
        rom_good("app-back", rom[i].w[0], "");
    }
    if (!k) return;
    n += snprintf(rc + n, sizeof rc - n, "\"\n    user root\n    group root\n    disabled\n    oneshot\n    seclabel u:r:%s:s0\n"
                  "\non property:init.svc.zygote=running\n    start vm-appback\n", sel_on() ? "vm_ctl" : "shell");
    if (n >= sizeof rc) die("app-back 太长");
    append_file(init_rc(), "init-back.rc", rc, n);
}

// ---- 系统里没有、而我们这套底座离不开的 ----
// 附加内核参数 vm.rom.lack=0：下面两样都不做，和 v187 一样。

// 硬件服务管理器 hwservicemanager（v188）。安卓 16 的新机型可以整个不带它（硬件接口全换成 AIDL 的了），我们的底座是安卓 14 模拟器的 vendor，
// 显存、声音、温度这些都还是老接口（HIDL）。没有它，系统的 libhidlbase（isHidlSupported()）就当这台机器没有老接口，登记一律失败：
// 显存服务退出 → 合成器「Failed to load matching allocator for mapper version 3」中止 → SurfaceFlinger 起不来，到不了桌面。
// 有没有只看文件，就是 isHidlSupported() 看的那三处；有一处就什么也不做，一个字也不多打。所以以前导入的不用重新导入。
//
// 程序从用户手机上安卓 14 原版的 system 里取（vndksrc 那块盘，补 VNDK 本来就要挂），我们不带。它得用自己那版的库（系统的 libvintf、
// libhidlbase 版本不同，混用不了）：整个 lib64 目录绑到它旁边，用 LD_LIBRARY_PATH 指过去，只有它看得到。
// 放在 /system_ext/bin：15 起原版也在这里。底座的程序用的是 VNDK 34 那份旧的 libhidlbase，它只看 /system/bin/hwservicemanager 这一处，
// 15 起原版在那里留了个链接（hwservicemanager_compat_symlink）；程序没带的系统多半还留着它，放好以后就通了。连链接也没有的，那里也放一个。
// 链接器对这个目录里的程序用的是系统那一段配置。那个 lib64 里的 libc 这几个是指到 /apex/com.android.runtime 的链接，所以 bionic 还是系统自己的。
// 服务照 14 原版的写，只少一个 critical：它要是起不来，宁可没有画面也别让 init 反复重启整台机器。
// 严格模式另外要一条规则（sel/hidl.cil，用上了才加），不然换域时链接器不认 LD_LIBRARY_PATH。
#define HIDL_DIR "/system_ext/bin"
#define HIDL_CTX "/system/etc/selinux/plat_hwservice_contexts"

// 给它的系统清单（v188.1）。哪个老接口服务登记得了、找得到，它都照清单办，连它自己（android.hidl.manager）也是。系统那份它读不了：
// 安卓 14 的 libvintf 只认到 7.0，15 起写的是 8.0、9.0。读不成就当什么都没有，WifiService 和 audioserver 一找它就崩。
// 所以给一份自己的，只有它去读。没有写 max-level：有它的系统里，这几样对我们这份底座（target-level 7）也都是开着的（对过安卓 16 QPR2 的 GSI）。
// 列了而没人登记的，来找的人会一直等，所以只列真会来登记的：manager、token 是它自己；解码（media.swcodec，不登记就没有软件解码）和
// 企业 Wi-Fi 的证书（wificond）是系统自己的程序。memory 是直接加载的库，不用等。
// 没有列的一律答「没有」，来找的人马上拿到空的，不等。真机没有这个程序时，libhidlbase 的替身（NoHwServiceManager::getTransport）除了管理器自己
// 也一律这样答，所以这种系统自己的代码走的是真机走过的路；管理器自己它答「有」，这就是 manager 非列不可的原因（Wi-Fi、USB、收音机那几处都不接这个异常）。
// netd、相机的老接口登记不成只打一行字，接着起；传感器的先问再登记，没列就跳过，列了却登记不成反而让 system_server 中止（LOG_ALWAYS_FATAL）。
// 这份底座也没人用这三样。stats、displayservice、suspend，GSI 上也不给；
// allocator（音效的内存，系统里没有这个程序，音效用不了，声音不受影响）。
#define HIDL_XML "/system_ext/bin/.xml"
#define HIDL_ONE(name, transport, fq) "    <hal format=\"hidl\">\n        <name>" name "</name>\n        " transport "\n        <fqname>" fq "</fqname>\n    </hal>\n"
#define HIDL_HW "<transport>hwbinder</transport>"
static const char HIDL_LIST[] = "<manifest version=\"1.0\" type=\"framework\">\n"
    HIDL_ONE("android.hidl.manager", HIDL_HW, "@1.2::IServiceManager/default")
    HIDL_ONE("android.hidl.token", HIDL_HW, "@1.0::ITokenManager/default")
    HIDL_ONE("android.hidl.memory", "<transport arch=\"32+64\">passthrough</transport>", "@1.0::IMapper/ashmem")
    HIDL_ONE("android.hardware.media.c2", HIDL_HW, "@1.2::IComponentStore/software")
    HIDL_ONE("android.system.wifi.keystore", HIDL_HW, "@1.0::IKeystore/default")
    "</manifest>\n";

// 让它读上面那份：改它自己那份 libvintf 里的两处路径。系统的清单改成没有的名字，它就去读老位置，老位置改成 HIDL_XML。
// 老位置只读这一个文件，不看碎片目录、product、system_ext 的，那些版本新了也不碍事。
// 名字这么怪是因为编译器把 20 个字的后 4 个写在指令里，只有前 16 个从这里读：结尾还得是 .xml【用真的 libvintf 14 跑过】。
// 字符串不是刚好各有一处就不改，返回 -1
static int rom_hidl_lib(void) {
    static const char LIB[] = HIDL_DIR "/vmhidl/libvintf.so", COPY[] = ROM_DIR "/libvintf.so";
    static const char TO[][2][32] = { { "/system/etc/vintf/manifest.xml", "/system/etc/vintf/-anifest.xml" }, { "/system/manifest.xml", HIDL_XML } };
    static char b[2 << 20];
    char p[32];
    struct stat st;
    int f = rom_file(rom_root, LIB), ok = 0;
    ssize_t n = f < 0 || fstat(f, &st) < 0 ? -1 : slurp(rom_fd(f, p), b, sizeof b);
    if (f >= 0) close(f);
    for (int i = 0; i < 2 && n > 0; i++) {
        size_t k = strlen(TO[i][0]) + 1;   // 连结尾的 0
        char *at = memmem(b, n, TO[i][0], k);
        if (!at || at == b || at[-1] || memmem(at + 1, b + n - at - 1, TO[i][0], k)) return -1;
        memcpy(at, TO[i][1], k);
    }
    if (n <= 0 || mount("tmpfs", ROM_DIR, "tmpfs", MS_NOSUID | MS_NODEV, "mode=0755,size=3m") < 0) return -1;   // /debug_ramdisk 是 noexec
    int c = open(COPY, O_RDWR | O_CREAT | O_EXCL | O_CLOEXEC, 0644);
    if (c >= 0) ok = write(c, b, n) == n && !fchown(c, st.st_uid, st.st_gid) && !fchmod(c, st.st_mode & 07777) && !rom_mount(c, rom_open(LIB, O_PATH));
    if (c >= 0) close(c);
    umount2(ROM_DIR, MNT_DETACH);
    return ok ? 0 : -1;
}

static int rom_hidl_on;   // 补上了。sel.h 要看
static void rom_hidl(char *const names[], int nnames) {
    static const char *const AT[] = { HIDL_DIR "/hwservicemanager", "/system/system_ext/bin/hwservicemanager", "/system/bin/hwservicemanager" };
    static const char XML[] = "/debug_ramdisk/rom-hidl.xml", RC[] = "\nservice hwservicemanager " HIDL_DIR "/hwservicemanager\n    class animation\n    user system\n    group system readproc\n    disabled\n"
        "    seclabel u:r:hwservicemanager:s0\n    setenv LD_LIBRARY_PATH " HIDL_DIR "/vmhidl\n"
        "    onrestart setprop hwservicemanager.ready false\n    onrestart class_restart --only-enabled main\n"
        "    onrestart class_restart --only-enabled hal\n    onrestart class_restart --only-enabled early_hal\n"
        "    task_profiles ServiceCapacityLow HighPerformance\n    shutdown critical\n"
        "\non init\n    start hwservicemanager\n";   // 系统的 init.rc 里多半也有这一句，已经在跑就没有影响
    for (size_t i = 0; i < 3; i++) {
        int f = rom_open(AT[i], O_PATH);
        if (f >= 0) { close(f); return; }
    }
    char why[300];
    const char *type = rom_attach("vndksrc", names, nnames, why, sizeof why);
    if (!type) { rom_bad("hidl", AT[0], why, 0); return; }
    int base = open(ROM_DISK, O_PATH | O_DIRECTORY | O_CLOEXEC);
    struct rom_new add[] = { { "hwservicemanager", base < 0 ? -1 : rom_file(base, "/system/bin/hwservicemanager") },
                             { "vmhidl", base < 0 ? -1 : rom_openat(base, "/system/lib64", O_PATH | O_DIRECTORY) }, { strrchr(HIDL_XML, '/') + 1, -1 } };
    if (add[0].file < 0 || add[1].file < 0) rom_bad("hidl", AT[0], "盘里没有要的文件", errno);
    else if (rom_write(XML, -1, HIDL_LIST, sizeof HIDL_LIST - 1) < 0 || (add[2].file = rom_open(XML, O_PATH)) < 0) rom_bad("hidl", AT[0], "写不了清单", errno);
    else if (rom_adds(HIDL_DIR, add, 3) < 0) rom_bad("hidl", AT[0], "添不进去", errno);
    else {
        // 哪个服务是什么标签的表，没有它谁都登记不了（宽容也一样）。系统自己的优先，连这个也删了的才添 14 的
        int c = rom_open(HIDL_CTX, O_PATH), b = c < 0 ? rom_file(base, HIDL_CTX) : -1;
        if (c < 0 && (b < 0 || rom_add("/system/etc/selinux", strrchr(HIDL_CTX, '/') + 1, b) < 0)) rom_bad("hidl", HIDL_CTX, "没有，也添不进去", errno);
        if (c >= 0) close(c);
        if (b >= 0) close(b);
        int old = rom_open(AT[2], O_PATH);
        if (old < 0 && rom_add("/system/bin", "hwservicemanager", add[0].file) < 0) rom_bad("hidl", AT[2], "没有，也添不进去", errno);
        if (old >= 0) close(old);
        append_file(init_rc(), "init-hidl.rc", RC, sizeof RC - 1);
        rom_hidl_on = 1;
        // 改不了的（不是我们认识的那份 14），清单就放在它本来要找的老位置。只有它读：系统自己的新位置读得到，不会去看那里
        int lib = rom_hidl_lib(), none = lib < 0 && rom_add("/system", "manifest.xml", add[2].file) < 0;
        if (none) rom_bad("hidl", "/system/manifest.xml", "清单放不进去", errno);
        rom_good("hidl", AT[0], none ? "系统里没有，用安卓 14 原版的，没有清单" : lib < 0 ? "系统里没有，用安卓 14 原版的，清单在 /system" : "系统里没有，用安卓 14 原版的，带了清单");
    }
    for (int i = 0; i < 3; i++) if (add[i].file >= 0) close(add[i].file);
    if (base >= 0) close(base);
    if (umount2(ROM_DISK, MNT_DETACH) < 0) rom_bad("hidl", AT[0], "用完的盘卸不掉", errno);
}

// 厂商自己的服务里有照它那颗处理器编的，用了这部手机的处理器没有的指令，一起来就 SIGILL，init 每 5 秒再起一次，没完没了（比如 TPU 的服务）。
// 换多少次都一样，所以同一个服务第二次这样死就停掉它。不按名字：看内核日志里 init 自己写的那一行，并且它得是写在 /system_ext、/product 的
// 开机脚本里的，安卓自己的和底座的一概不碰。别的死法（SIGABRT、空指针）可能再起就好了，不管。
// 每次开机重新看，不记盘；zygote 起来以后看 5 分钟（开头从已有的日志看起），停了又被别人叫起来的，再死就再停。
// 只在上面补过 hwservicemanager 的系统里接：见过的只有这一个，别的系统（Flyme、一加这些已经能开的）开机脚本一个字不变。$$ 是 init 的写法，就是一个 $；
// 安卓的 sh 不认花括号里带单个圆括号的写法
#define ROM_ILL "s=; timeout 300 dmesg -w | while read -r l; do case $$l in *init:\\ Service*received\\ SIGILL*) n=$${l#*Service ?}; n=$${n%% *}; n=$${n%?}; " \
    "case $$s in *\\ $$n\\ *) grep -qsF 'service '$$n' ' /system_ext/etc/init/*.rc /product/etc/init/*.rc && setprop ctl.stop $$n && " \
    "echo 'vinit: rom ok svc '$$n' 一直崩（SIGILL，这颗处理器没有它要的指令），停掉了' > /dev/kmsg;; *) s=$$s\\ $$n\\ ;; esac;; esac; done"
static void rom_ill(void) {
    char rc[1200];
    int n = snprintf(rc, sizeof rc, "\nservice vm-sigill /system/bin/sh -c \"%s\"\n    user root\n    group root\n    disabled\n    oneshot\n    seclabel u:r:%s:s0\n"
                     "\non property:init.svc.zygote=running\n    start vm-sigill\n", ROM_ILL, sel_on() ? "vm_ctl" : "shell");
    if (n < 0 || (size_t)n >= sizeof rc) die("rom svc rc 太长");
    append_file(init_rc(), "init-ill.rc", rc, n);
}

// 同一类系统里还有两样，都是照原来那部手机的硬件来的，在这里只会一直白转：
// 1. PixelDisplayService：管 Pixel 那块屏幕的常驻程序，里面的库用了别的处理器没有的指令，一起来就 SIGILL；常驻的程序系统会马上再起，
//    每秒一次。底座没有那块屏幕的驱动，起得来也没有用。安装包换成空的，包管理就当没有它，界面本来就没等到过它。
// 2. 双卡：没有基带时，PhoneSwitcher 换上网的卡失败就马上再换一次，没有间隔，一个核一直占满（日志里一秒七万行）。只有一个卡槽时它不换。
//    用户开了虚拟基带就不归这里管。
#define ROM_PIXEL_DISPLAY "/system_ext/priv-app/PixelDisplayService/PixelDisplayService.apk"
static void rom_pixel(void) {
    static const char RC[] = "\non property:ro.persistent_properties.ready=true\n    setprop persist.radio.multisim.config ssss\n";
    int f = rom_file(rom_root, ROM_PIXEL_DISPLAY);
    if (f >= 0) { close(f); rom_do_blank(ROM_PIXEL_DISPLAY); }
    if (with_modem) return;
    append_file(init_rc(), "init-sim.rc", RC, sizeof RC - 1);
    say("rom sim 没有基带，只留一个卡槽");
}

static void rom_lack(char *const names[], int nnames) {
    char v[8] = "";
    cmdline_get("vm.rom.lack", v, sizeof v);
    if (!strcmp(v, "0")) { say("rom lack off"); return; }
    rom_hidl(names, nnames);
    if (rom_hidl_on) rom_ill(), rom_pixel();
}

// /mnt/vendor 和 /debug_ramdisk 都挂好以后、setup_root() 之前调
static void rom_run(char *const names[], int nnames) {
    if (!rom_on) return;
    char lost[300] = "";
    rom_root = open(NEWROOT, O_PATH | O_DIRECTORY | O_CLOEXEC);
    if (rom_root < 0) die("打开 " NEWROOT);
    for (int i = 0; i < rom_n; i++) {
        struct rom_line *l = &rom[i];
        size_t k = strlen(lost);
        if (rom_is(i, "disk") || rom_is(i, "part")) { if (rom_do_disk(l, names, nnames) < 0) snprintf(lost + k, sizeof lost - k, " %s", l->w[0]); }
        else if (rom_is(i, "empty")) rom_do_empty(l->w[0]);
        else if (rom_is(i, "bind") || rom_is(i, "link")) rom_do_bind(l->verb, l->w[0], l->w[1]);
        else if (rom_is(i, "overlay")) rom_do_overlay(l->w[0], l->w[1]);
        else if (rom_is(i, "disable")) rom_do_disable(l->w[0], l->w[1]);
        else if (rom_is(i, "apex")) rom_do_apex(l, names, nnames);
        else if (rom_is(i, "vendor-ndk")) rom_do_ndk(l->w[0]);
        else if (rom_is(i, "blank")) rom_do_blank(l->w[0]);
        else if (rom_is(i, "feature-off")) rom_do_feature(l->w[0], l->w[1]);
        else if (rom_is(i, "file")) rom_do_file(l->w[0], l->w[1]);
        else if (rom_is(i, "give")) rom_do_give(l->w[0]);
    }
    // 我们写了 ro.soc.model=vsoc_arm64，厂商的看门狗发现系统服务卡死时就不是只重启它，而是往这里写 b 把整台虚拟机当场重启，
    // 现场和没落盘的数据都没了。盖成普通文件，写了没有用，看门狗接着照原版的办法只重启系统服务。
    // 不能绑 /dev/null：init.rc 会改这个路径的属主和权限
    // 关机时拿掉：/data 卸不下来时，init 自己要往这里写 e、i 清场再卸一次
    if (!rom_fail) rom_rc(!rom_std && rom_qperf()), rom_lack(names, nnames), rom_back();
    if (!rom_fail) return;   // 还有 prop、group、passwd，在 setup_root() 里做完再打总数
    rom_done();
    errno = 0;
    die("厂商系统有 %d 个分区没挂上：%s", rom_fail, lost);
}

// 把计划里同一个动词的几行拼起来，每行一个换行。返回条数
static int rom_collect(const char *verb, char *out, size_t *n) {
    int k = 0;
    *n = 0;
    for (int i = 0; i < rom_n; i++) if (rom_is(i, verb)) *n += sprintf(out + *n, "%s\n", rom[i].w[0]), k++;   // 总长不会超过计划本身
    return k;
}

// 标准布局：接在 product 的 build.prop 后面，见开头
static void rom_props_std(const char *text, size_t n, const char *note) {
    static const char COPY[] = "/debug_ramdisk/rom-product.prop", *const OLD[] = { "/product/default.prop", "/product/build.prop" };
    static char all[256 * 1024];
    char p[32];
    int old = rom_file(rom_root, PRODUCT_PROP), c = -1;
    if (old < 0 && errno != ENOENT) { rom_bad("prop", PRODUCT_PROP, "打不开", errno); return; }
    if (old >= 0) {
        if (rom_write(COPY, old, text, n) == 0) c = rom_open(COPY, O_PATH);
        if (rom_mount(c, rom_open(PRODUCT_PROP, O_PATH)) < 0) rom_bad("prop", PRODUCT_PROP, "盖不上", errno);
        else rom_good("prop", PRODUCT_PROP, note);
        close(old);
    } else {
        size_t k = 0;
        for (size_t i = 0; i < 2; i++) {
            int f = rom_file(rom_root, OLD[i]);
            ssize_t r = f < 0 ? -1 : slurp(rom_fd(f, p), all + k, sizeof all - k - n - 2);
            if (f >= 0) close(f);
            if (r > 0) { k += r; all[k++] = '\n'; }
        }
        memcpy(all + k, text, n);
        if (rom_write(COPY, -1, all, k + n) == 0) c = rom_open(COPY, O_PATH);
        char more[80];
        snprintf(more, sizeof more, "%s，本来没有这个文件", note);
        if (c < 0 || rom_add("/product/etc", "build.prop", c) < 0) rom_bad("prop", PRODUCT_PROP, "添不进去", errno);
        else rom_good("prop", PRODUCT_PROP, more);
    }
    if (c >= 0) close(c);
}

// prop_overrides() 拼好它那一段以后调。计划里的在前，那一段在后：同名的后写的算，用户用 vm.prop 给的要能盖过我们的
static void rom_props(const char *extra, size_t used) {
    static char text[ROM_BYTES + 4096];
    static const char COPY[] = "/debug_ramdisk/rom-company.prop";
    char note[40], where[64];
    size_t n;
    int k = rom_collect("prop", text, &n);
    if (!k) return;
    if (used > sizeof text - n) die("vm.prop 太多");
    memcpy(text + n, extra, used);
    n += used;
    snprintf(note, sizeof note, "%d 条", k);
    if (rom_std) { rom_props_std(text, n, note); return; }
    if (!rom_company()) {   // 包里没有这个分区，/mnt 的 tmpfs 里是我们建的空目录：直接写
        if (rom_write(COMPANY "/build.prop", -1, text, n) < 0) rom_bad("prop", COMPANY "/build.prop", "写不了", errno);
        else rom_good("prop", COMPANY "/build.prop", note);
        return;
    }
    int old = rom_file(rom_root, COMPANY "/build.prop"), c = rom_write(COPY, old, text, n) < 0 ? -1 : rom_open(COPY, O_PATH);
    for (int i = 0; i < 2; i++) {   // 两处是各自的挂载，要分别盖。分区里本来没有这个文件就添一个
        const char *dir = i ? "/my_company" : COMPANY;
        snprintf(where, sizeof where, "%s/build.prop", dir);
        int bad = c < 0 || (old >= 0 ? rom_mount(c, rom_open(where, O_PATH)) : rom_add(dir, "build.prop", c)) < 0;
        if (bad) rom_bad("prop", where, "盖不上", errno);
        else rom_good("prop", where, note);
    }
    if (c >= 0) close(c);
    if (old >= 0) close(old);
}

// setup_root() 里调：group、passwd，然后是总数
static void rom_users(void) {
    static char text[ROM_BYTES];
    static const char *const VERB[] = { "group", "passwd" };
    char path[40], copy[40], note[40];
    size_t n;
    if (!rom_on) return;
    for (int i = 0; i < 2; i++) {
        int k = rom_collect(VERB[i], text, &n);
        if (!k) continue;
        snprintf(path, sizeof path, "/vendor/etc/%s", VERB[i]);
        snprintf(copy, sizeof copy, "/debug_ramdisk/rom-%s", VERB[i]);
        snprintf(note, sizeof note, "%d 行", k);
        int old = rom_file(rom_root, path);
        if (old < 0) { rom_bad(VERB[i], path, "打不开", errno); continue; }
        int c = rom_write(copy, old, text, n) < 0 ? -1 : rom_open(copy, O_PATH);
        if (rom_mount(c, rom_open(path, O_PATH)) < 0) rom_bad(VERB[i], path, "写或绑定不了", errno);
        else rom_good(VERB[i], path, note);
        if (c >= 0) close(c);
        close(old);
    }
    rom_done();
}
