// 厂商自己读波形文件的触感（vinit 的 hapfile.h 放好目录，把它当第三个参数给 vmvib）：谁打开了里面的哪一个，内核就告诉我们，按名字振一下。
// v174 在魅族 22 的 Flyme 上会振（真机日志：打开 23 次，当成振动的 22 次，都转给了手机）。
// 波形的内容我们没有也不去读，只分轻重。App 那边不认识的名字也振，给轻的一下：漏掉比轻一点更难受。
//
// 说给 App 的话：own:<名字>;<从上一句到这一句一共打开了几次>;<振什么，和平常一样的一句 | no:<原因>>
//   名字是 HAP_TRY 的是「试震动」自己打开的，照样振，不算进次数（所以次数可以是 0）
//   原因：busy 正在振别的，或者同一下系统已经走平常的路振过了；scan 一下打开一大串，是有人在翻目录。名字空着的是说自己：on 看上了，no:<为什么> 没看上。
// 开机那一阵系统可能先把它们都读一遍，App 等到了桌面才让手机振。用户在系统里关掉触感时，照理系统自己就不去打开了。
#include <sys/inotify.h>
enum { HAP_GAP_MS = 40, HAP_SAME_MS = 60, HAP_SHORT_MS = 100, HAP_SCAN = 4, HAP_SCAN_MS = 150, HAP_QUIET_MS = 500, HAP_NAME = 60 };
#define HAP_TRY "vm_try"   // 和 hapfile.h、HapFiles.TRY 一样

// 名字里有没有这些词。词是用 _ - . 和大小写、数字隔开的一段：long 认得 LongPress、10_long，不认 belong
static int hap_word(const char *name, const char *words) {
    char w[HAP_NAME + 3];
    for (const char *s = name; *s;) {
        size_t n = 0;
        w[n++] = ' ';
        while (*s && !((*s | 32) >= 'a' && (*s | 32) <= 'z')) s++;
        while ((*s | 32) >= 'a' && (*s | 32) <= 'z' && n <= HAP_NAME) {
            w[n++] = *s | 32;
            s++;
            if (*s >= 'A' && *s <= 'Z' && s[-1] >= 'a') break;
        }
        w[n++] = ' ';
        w[n] = 0;
        if (n > 2 && strstr(words, w)) return 1;
    }
    return 0;
}

// 名字 → 手机会的一下。有触感编号的先用触感（能调轻重），没有就用标准效果，再没有就短短一段
static void hap_pick(const char *name, char *s, size_t n) {
    int strong = hap_word(name, " long heavy strong hard deep error wrong fail failed warn warning alarm unlock success confirm ");
    int faint = !strong && hap_word(name, " tick scroll slide wheel picker seek seekbar scale ");
    int p = faint && prim_ms[PRIM_TICK] > 0 ? PRIM_TICK : prim_ms[PRIM_CLICK] > 0 ? PRIM_CLICK : 0;
    int fx = strong ? 5 /* HEAVY_CLICK */ : faint ? FX_TICK : FX_CLICK;
    if (!(effects >> fx & 1)) fx = FX_CLICK;
    if (p) snprintf(s, n, "mix:0,%d,%d;", p, strong ? 100 : 60);
    else if (effects >> fx & 1) snprintf(s, n, "fx:%d:%d", fx, effect_ms(fx));
    else snprintf(s, n, "on:%d:%d", strong ? 35 : faint ? 12 : 20, !has_amp || strong ? 255 : 160);
}

static int64_t hap_last = -HAP_QUIET_MS, hap_quiet;   // 上一次按名字振是什么时候；翻目录的，安静到什么时候
static int hap_opened;                                 // 打开了几次还没说

// 拿着锁调。平常那条路要振的这一下，刚才是不是已经按名字振过了
static int hap_same(int ms) { return ms > 0 && ms <= HAP_SHORT_MS && now_ms() - hap_last < HAP_SAME_MS; }

// 打开了一个
static void hap_open(const char *name) {
    static struct { char s[HAP_NAME + 1]; int64_t at; } seen[HAP_SCAN];   // 最近的几个不同的名字
    int64_t t = now_ms();
    int fresh = 0, slot = 0;
    char s[80];
    if (strcmp(name, HAP_TRY)) hap_opened++;
    for (int i = 0; i < HAP_SCAN; i++) {
        if (!strcmp(seen[i].s, name)) { slot = i; break; }
        if (seen[i].at < seen[slot].at) slot = i;
    }
    snprintf(seen[slot].s, sizeof seen[slot].s, "%s", name);
    seen[slot].at = t;
    for (int i = 0; i < HAP_SCAN; i++) fresh += seen[i].at && t - seen[i].at < HAP_SCAN_MS;
    // 还在翻就往后顺延；翻完了只再安静这么久。人接着按的是一个两个名字，不会让它一直安静下去
    int quiet = t < hap_quiet;
    if (fresh == HAP_SCAN) hap_quiet = t + HAP_QUIET_MS;
    if (quiet) return;
    hap_pick(name, s, sizeof s);
    pthread_mutex_lock(&lock);
    if (fresh == HAP_SCAN) snprintf(s, sizeof s, "no:scan");
    else if (t < until || t - tapped < HAP_SAME_MS) snprintf(s, sizeof s, "no:busy");
    else if (t - hap_last < HAP_GAP_MS) *s = 0;
    else hap_last = t;
    if (*s) {
        struct msg *m = put(s[0] != 'n', "own:%s;%d;%s", name, hap_opened, s), *on = &queue[(head + count + QUEUE - 2) % QUEUE];
        hap_opened = 0;
        // 前面那句 on 还压着等强弱（见 start_on()）：不振的这句插到它前头。夹在后面，on 就等不到强弱，带着上一下的先出去了
        if (m && s[0] == 'n' && count > 1 && on->on > 0) {
            struct msg held = *on;
            *on = *m;
            *m = held;
        }
    }
    pthread_mutex_unlock(&lock);
}

static void hap_say(const char *s) {
    pthread_mutex_lock(&lock);
    put(0, "own:;0;%s", s);
    pthread_mutex_unlock(&lock);
}

static void *hap_watch(void *dir) {
    static char b[8192] __attribute__((aligned(8)));
    char why[60];
    ssize_t n = -1;
    int fd = inotify_init1(IN_CLOEXEC);
    // 只要名字，不去打开这个目录里的东西，自己不会惊动自己。目录本身被打开（ls）来的一条没有名字，不算
    if (fd >= 0 && inotify_add_watch(fd, dir, IN_OPEN | IN_ONLYDIR) >= 0) {
        LOG("看着 %s", (char *)dir);
        hap_say("on");
        while ((n = read(fd, b, sizeof b)) > 0 || (n < 0 && errno == EINTR))
            for (char *p = b; p < b + n;) {
                struct inotify_event *e = (struct inotify_event *)p;
                p += sizeof *e + e->len;
                if (!(e->mask & IN_OPEN) || !e->len) continue;
                char *dot = strrchr(e->name, '.');
                if (dot) *dot = 0;
                size_t k = strlen(e->name);
                if (k && k <= HAP_NAME && strspn(e->name, "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_.-") == k) hap_open(e->name);
            }
    }
    snprintf(why, sizeof why, "no:%s", strerror(errno));
    LOG("看不了 %s：%s", (char *)dir, why + 3);
    hap_say(why);
    if (fd >= 0) close(fd);
    return NULL;
}
