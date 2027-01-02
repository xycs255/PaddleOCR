// 厂商系统的严格模式（v189）：哪些域只记录、不拦。由 sel.h 包含，只有按厂商系统开机（rom_on）又选了严格才跑，原版和 GSI 不进这里。
//
// 为什么要有：一加、Flyme 的系统策略是照它们自己手机的 vendor 写的，系统服务要用的一大批规则和标签（服务名、属性、HAL）都在那份 vendor 策略里。
// 我们的底座是安卓 14 模拟器的 vendor，没有它们。宽容时日志里一次开机有一千多种「该拦的」，几乎全是系统服务和 HAL 在碰自己的东西。
// 逐条补要每个系统、每次更新都补一遍，漏一条就可能开不了机；所以按类处理：
//   应用和用户命令能待的域：真的拦（总开关是 Enforcing，getenforce 也这么答）。
//   其余的域（系统服务、厂商服务、HAL、init）：typepermissive，违反的照样记在日志里，但放行。
//
// 名单每次开机从策略里算，不写死：拿 init 要编的那几份 .cil，
//   拦的 = appdomain 里的全部 + 能变成应用域的启动器（runas、app_zygote…，zygote 和 init 除外）+ 从这些域出发、按「process transition」规则能走到的全部。
//   只记录的 = domain 里剩下的。
// 第二条和第三条是为了不留后门：应用、shell 能自己进去的域，一个都不能不拦。算不出来就一个也不标，和以前一样整个都拦。
//
// 应用照拦以后还差一样：厂商自带的系统应用（电话、系统界面、uid 1000 的）会去问厂商的服务，标签在它们的 vendor 里，到这里全成了「没有名字的服务」。
// 宽容时问不到就是没有；严格时 servicemanager 的 isDeclared 回的是「没有权限」，Java 里是 SecurityException，电话这类常驻应用可能反复崩（推算）。
// 所以给系统自带的应用域一条：可以查没有名字的服务。system_app（uid 1000、平台签名）另外能设没有名字的属性和 sys.lmk.*（设不成一样抛异常，
// Flyme 的日志里有）。普通应用、隔离进程、SDK 沙盒、shell 不在里面，见 sf_outsiders()。
//
// App 要认的行：VMSEL begin（开始算了，往后没开成就怪严格）；VMSEL soft=<只记录的域数> hard=<拦的域数>；算不出来是 VMSEL soft=0 <原因>

#include <stdint.h>

struct sf_name { const char *s; int len, type, alias; struct sf_set *sets; uint64_t *bits; int state; };   // type：是类型时它在位图里的号，不是 -1；state 1 正在算、2 算好了
struct sf_set { const char *expr; struct sf_set *next; };
struct sf_rule { const char *src, *dst; int dyn; };
#define SF_SLOTS 65536
#define SF_RULES 4096
static struct sf_name *sf_tab;
static int *sf_type;   // 位图的号 → sf_tab 里的位置
static struct sf_rule *sf_rules;
static int sf_types, sf_names, sf_rule_n, sf_words, sf_depth;
static const char *sf_err;

static int sf_sep(char c) { return c <= ' ' || c == '(' || c == ')' || c == ';' || c == '"'; }   // 包括结尾的 0
static const char *sf_skip(const char *p) {
    for (;;) {
        while (*p && *p <= ' ') p++;
        if (*p != ';') return p;
        p += strcspn(p, "\n");
    }
}
static int sf_len(const char *p) { int n = 0; while (!sf_sep(p[n])) n++; return n; }
static int sf_is(const char *p, const char *w) { int n = sf_len(p); return n == (int)strlen(w) && !memcmp(p, w, n); }

static struct sf_name *sf_get(const char *p, int n, int add) {
    uint32_t h = 2166136261u;
    for (int i = 0; i < n; i++) h = (h ^ (unsigned char)p[i]) * 16777619u;
    for (h %= SF_SLOTS;; h = (h + 1) % SF_SLOTS) {
        struct sf_name *e = &sf_tab[h];
        if (!e->s) {
            if (!add || !n || sf_names > SF_SLOTS / 2) { if (add) sf_err = "names"; return NULL; }
            sf_names++;
            *e = (struct sf_name){ .s = p, .len = n, .type = -1, .alias = -1 };
            return e;
        }
        if (e->len == n && !memcmp(e->s, p, n)) return e;
    }
}

// 一条规则的开头。只认最外层的：optional 里的不一定生效
static void sf_stmt(const char *p) {
    int n = sf_len(p);
    const char *a = sf_skip(p + n);
    if (sf_is(p, "type") || sf_is(p, "typepermissive") || sf_is(p, "typealiasactual") || sf_is(p, "typeattributeset")) {
        struct sf_name *e = sf_get(a, sf_len(a), 1);
        if (!e) return;
        if (n == 4) { if (e->type < 0) e->type = sf_types++; }
        else if (p[4] == 'p') e->state = -1;   // 本来就是只记录的：它能进别的域不算后门，也不用再标一次
        else if (p[5] == 'l') {
            const char *b = sf_skip(a + e->len);
            struct sf_name *to = sf_get(b, sf_len(b), 1);
            if (to) e->alias = (int)(to - sf_tab);
        } else if (p[5] == 't') {
            struct sf_set *s = calloc(1, sizeof *s);
            if (!s) { sf_err = "memory"; return; }
            s->expr = sf_skip(a + e->len);
            s->next = e->sets;
            e->sets = s;
        }
    } else if (sf_is(p, "allow")) {
        const char *b = sf_skip(a + sf_len(a)), *c = sf_skip(b + sf_len(b));
        if (*c != '(' || !sf_is(c = sf_skip(c + 1), "process")) return;
        int tr = 0, dyn = 0;
        for (c = sf_skip(c + 7); *c == '(' || *c > ' '; c = sf_skip(c + (sf_len(c) ? sf_len(c) : 1))) {
            if (*c == ')') break;
            tr |= sf_is(c, "transition"), dyn |= sf_is(c, "dyntransition");
        }
        if (!(tr || dyn) || sf_is(b, "self")) return;
        if (sf_rule_n == SF_RULES) { sf_err = "rules"; return; }
        sf_rules[sf_rule_n++] = (struct sf_rule){ a, b, dyn };
    }
}

static void sf_scan(const char *p) {
    int d = 0;
    for (; *p; p++) {
        if (*p == ';') { p += strcspn(p, "\n"); if (!*p) break; }
        else if (*p == '"') { p = strchr(p + 1, '"'); if (!p) { sf_err = "quote"; return; } }
        else if (*p == '(') { if (d++ == 0) sf_stmt(sf_skip(p + 1)); }
        else if (*p == ')' && --d < 0) break;
    }
    if (d) sf_err = "parens";
}

static uint64_t *sf_bits(void) {
    uint64_t *b = calloc(sf_words, sizeof *b);
    if (!b) sf_err = "memory";
    return b;
}

// 一个名字代表哪些类型
static const char *sf_expr(const char *p, uint64_t *out);
static void sf_eval(const char *p, int n, uint64_t *out) {
    struct sf_name *e = sf_get(p, n, 0);
    if (e && e->alias >= 0) e = &sf_tab[e->alias];
    if (!e) return;
    if (e->type >= 0) { out[e->type / 64] |= 1ull << e->type % 64; return; }
    if (e->state == 1) return;
    if (e->state != 2) {
        e->state = 1;
        uint64_t *b = sf_bits();
        for (struct sf_set *s = e->sets; b && s && !sf_err; s = s->next) sf_expr(s->expr, b);
        e->bits = b;
        e->state = 2;
    }
    for (int i = 0; e->bits && i < sf_words; i++) out[i] |= e->bits[i];
}

// (and A B)、(or A B)、(xor A B)、(not A)、(all)，或者一串名字。结果加进 out，返回它后面的位置
static const char *sf_expr(const char *p, uint64_t *out) {
    p = sf_skip(p);
    if (*p != '(') { int n = sf_len(p); if (!n) { sf_err = "expr"; return p; } sf_eval(p, n, out); return p + n; }
    p = sf_skip(p + 1);
    int op = sf_is(p, "and") ? '&' : sf_is(p, "or") ? '|' : sf_is(p, "xor") ? '^' : sf_is(p, "not") ? '!' : sf_is(p, "all") ? '*' : 0;
    if (++sf_depth > 200) sf_err = "deep";
    if (op) p += sf_len(p);
    uint64_t *a = op ? sf_bits() : NULL, *b = op ? sf_bits() : NULL;
    for (int k = 0; !sf_err && *(p = sf_skip(p)) != ')'; k++) {
        if (!*p || (op && k > 1)) { sf_err = "expr"; break; }
        p = sf_expr(p, !op ? out : k ? b : a);
    }
    for (int i = 0; op && !sf_err && i < sf_words; i++) out[i] |= op == '&' ? a[i] & b[i] : op == '|' ? a[i] | b[i] : op == '^' ? a[i] ^ b[i] : op == '!' ? ~a[i] : ~0ull;
    free(a), free(b);
    sf_depth--;
    return *p == ')' ? p + 1 : p;
}

static int sf_has(const uint64_t *b, int i) { return b[i / 64] >> i % 64 & 1; }
static int sf_meet(const uint64_t *a, const uint64_t *b) { for (int i = 0; i < sf_words; i++) if (a[i] & b[i]) return 1; return 0; }

// 装的应用、隔离进程、SDK 沙盒、shell：不给任何放行。属性管厂商自己起名的，名字管老系统里还没有这个属性的
static void sf_outsiders(uint64_t *out) {
    static const char *const SETS[] = { "untrusted_app_all", "isolated_app_all", "sdk_sandbox_all" };
    static const char *const NAMES[] = { "untrusted", "isolated", "ephemeral", "shell", "runas", "simpleperf" };
    for (size_t k = 0; k < sizeof SETS / sizeof *SETS; k++) sf_eval(SETS[k], strlen(SETS[k]), out);
    for (int i = 0; i < sf_types; i++)
        for (size_t k = 0; k < sizeof NAMES / sizeof *NAMES; k++)
            if (!strncmp(sf_tab[sf_type[i]].s, NAMES[k], strlen(NAMES[k])) || memmem(sf_tab[sf_type[i]].s, sf_tab[sf_type[i]].len, "sandbox", 7)) out[i / 64] |= 1ull << i % 64;   // oplus_sandbox 里跑的也是装的应用
}

// out = 要接在 vendor_sepolicy.cil 后面的几行。返回只记录的域数，0 = 算不出来
static int sf_list(FILE *out, int *hard_n) {
    sf_words = (sf_types + 63) / 64;
    uint64_t *dom = sf_bits(), *app = sf_bits(), *hard = sf_bits(), *skip = sf_bits(), *root = sf_bits(), *user = sf_bits();
    uint64_t *s = sf_err ? NULL : calloc(sf_rule_n * 2 + 1, sf_words * sizeof *s);
    if (!s) { if (!sf_err) sf_err = "memory"; return 0; }
    for (int i = 0; i < SF_SLOTS; i++) if (sf_tab[i].s && sf_tab[i].type >= 0) {
        int t = sf_tab[i].type;
        sf_type[t] = i;
        if (sf_tab[i].state == -1) skip[t / 64] |= 1ull << t % 64;
    }
    sf_eval("domain", 6, dom);
    sf_eval("appdomain", 9, app);
    sf_eval("zygote", 6, root);
    sf_eval("init", 4, root);
    for (int r = 0; r < sf_rule_n && !sf_err; r++) sf_expr(sf_rules[r].src, s + r * 2 * sf_words), sf_expr(sf_rules[r].dst, s + (r * 2 + 1) * sf_words);
    int an = 0;
    for (int i = 0; i < sf_words; i++) app[i] &= dom[i] & ~skip[i], hard[i] = app[i], an += __builtin_popcountll(app[i]);
    if (sf_err || an < 8) { if (!sf_err) sf_err = "appdomain"; return 0; }
    for (int pass = 0, more = 1; more; pass++) {
        more = 0;
        for (int r = 0; r < sf_rule_n; r++) {
            const uint64_t *from = s + r * 2 * sf_words, *to = from + sf_words, *add = NULL;
            if (!pass && sf_rules[r].dyn && sf_meet(to, app)) add = from;       // 启动器
            if (add) for (int i = 0; i < sf_words; i++) hard[i] |= add[i] & dom[i] & ~skip[i] & ~root[i], more = 1;
            if (!sf_meet(from, hard)) continue;
            for (int i = 0; i < sf_words; i++) {
                uint64_t n = to[i] & dom[i] & ~skip[i] & ~root[i] & ~hard[i];
                if (n) hard[i] |= n, more = 1;
            }
        }
    }
    int soft = 0;
    *hard_n = 0;
    for (int i = 0; i < sf_types; i++) {
        if (!sf_has(dom, i) || sf_has(skip, i)) continue;
        if (sf_has(hard, i)) { ++*hard_n; continue; }
        // 包一层 optional：万一哪个类型在这里没有，只是少标一个，不会让整份策略编不过
        fprintf(out, "(optional vm_soft_%d (typepermissive %.*s))\n", soft++, sf_tab[sf_type[i]].len, sf_tab[sf_type[i]].s);
    }
    sf_outsiders(user);
    if (sf_err) return 0;
    fputs("(typeattribute vm_sysapp)\n", out);
    for (int i = 0, n = 0; i < sf_types; i++)
        if (sf_has(app, i) && !sf_has(user, i)) fprintf(out, "(optional vm_sysapp_%d (typeattributeset vm_sysapp (%.*s)))\n", n++, sf_tab[sf_type[i]].len, sf_tab[sf_type[i]].s);
    fputs("(optional vm_sysapp_find (allow vm_sysapp default_android_service (service_manager (find))))\n"
          "(optional vm_sysapp_hwfind (allow vm_sysapp default_android_hwservice (hwservice_manager (find))))\n"
          "(optional vm_sysapp_prop (allow system_app default_prop (property_service (set))))\n"
          "(optional vm_sysapp_lmk (allow system_app system_lmk_prop (property_service (set))))\n", out);
    free(dom), free(app), free(hard), free(skip), free(root), free(user), free(s);
    return soft;
}

static char *sf_read(const char *path) {
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    struct stat st;
    char *b = NULL;
    ssize_t n, at = 0;
    if (fd < 0) return NULL;
    if (fstat(fd, &st) == 0 && st.st_size < 64 << 20 && (b = malloc(st.st_size + 1))) {
        while (at < st.st_size && (n = read(fd, b + at, st.st_size - at)) > 0) at += n;
        b[at] = 0;
        if (at != st.st_size) { free(b); b = NULL; }
    }
    if (!b) sf_err = "read";
    close(fd);
    return b;
}

// init 现编时用的那几份（和 init 的 OpenSplitPolicy 一样），再加我们自己的 more[]。没有要接的是 NULL
static char *sel_soft(const char *const *more) {
    static const char *const F[] = {
        "/system/etc/selinux/plat_sepolicy.cil", "/system/etc/selinux/mapping/%s.cil", "/system/etc/selinux/mapping/%s.compat.cil",
        "/system_ext/etc/selinux/system_ext_sepolicy.cil", "/system_ext/etc/selinux/mapping/%s.cil", "/system_ext/etc/selinux/mapping/%s.compat.cil",
        "/product/etc/selinux/product_sepolicy.cil", "/product/etc/selinux/mapping/%s.cil",
        "/vendor/etc/selinux/plat_pub_versioned.cil", "/vendor/etc/selinux/vendor_sepolicy.cil", "/odm/etc/selinux/odm_sepolicy.cil",
    };
    enum { FN = sizeof F / sizeof *F };
    char vers[32] = "", p[160], *file[FN + 4] = { 0 }, *tail = NULL;
    size_t size = 0;
    int fn = 0, hard = 0, soft = 0;
    struct timespec t0, t1;
    clock_gettime(CLOCK_MONOTONIC, &t0);
    say("VMSEL begin");   // 万一下面 vinit 自己崩了（内核跟着停），App 也要知道是严格这一段，下次才会换宽容
    slurp(NEWROOT "/vendor/etc/selinux/plat_sepolicy_vers.txt", vers, sizeof vers);
    vers[strcspn(vers, " \r\n")] = 0;
    sf_tab = calloc(SF_SLOTS, sizeof *sf_tab);
    sf_type = calloc(SF_SLOTS, sizeof *sf_type);
    sf_rules = calloc(SF_RULES, sizeof *sf_rules);
    if (!sf_tab || !sf_type || !sf_rules) sf_err = "memory";
    for (int i = 0; i < FN && !sf_err; i++) {
        int n = snprintf(p, sizeof p, NEWROOT);
        snprintf(p + n, sizeof p - n, F[i], vers);
        if (access(p, F_OK) < 0) {   // 没有单独分区的：/system_ext 是指到 /system/system_ext 的链接，在这里跟过去就走错了根
            n = snprintf(p, sizeof p, NEWROOT "/system");
            snprintf(p + n, sizeof p - n, F[i], vers);
        }
        if (access(p, F_OK) == 0 && (file[fn] = sf_read(p))) sf_scan(file[fn++]);
    }
    for (; *more && fn < FN + 4 && !sf_err; more++) if ((file[fn] = sf_read(*more))) sf_scan(file[fn++]);
    FILE *out = sf_err ? NULL : open_memstream(&tail, &size);
    if (out) {
        fputs("; 虚拟安卓：厂商系统里只记录不拦的域（sel_soft.h 算的）\n", out);
        soft = sf_list(out, &hard);
        if (fclose(out) != 0) soft = 0;
    }
    clock_gettime(CLOCK_MONOTONIC, &t1);
    if (soft) say("VMSEL soft=%d hard=%d ms=%ld", soft, hard, (t1.tv_sec - t0.tv_sec) * 1000L + (t1.tv_nsec - t0.tv_nsec) / 1000000);
    else say("VMSEL soft=0 %s", sf_err ? sf_err : "output");
    for (int i = 0; sf_tab && i < SF_SLOTS; i++) {
        free(sf_tab[i].bits);
        for (struct sf_set *s = sf_tab[i].sets, *k; s; s = k) k = s->next, free(s);
    }
    for (int i = 0; i < fn; i++) free(file[i]);
    free(sf_tab), free(sf_type), free(sf_rules);
    if (soft) return tail;
    free(tail);
    return NULL;
}
