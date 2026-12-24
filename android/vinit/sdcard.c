// 安卓 10 的 /system/bin/sdcard 的替身：把 /data/media 变成 /mnt/runtime/{default,read,write,full}/<标签>（/sdcard）。
//
// 原来那个只会挂 sdcardfs，那是手机厂商内核里的东西，App 的内核没有，于是安卓 10 没有内部存储。安卓 11 起改用标准的 FUSE，不归它管。
// 这里也用标准的 FUSE：每个视图一个进程，单线程，路径一一对应，归属和权限按 sdcardfs 的规矩现算，不改底下的文件。
// vinit 只在安卓 10 上把它绑到原来那个文件上。测试：vinit/sdcard-test.sh。
//
// vold 是这么起它的：sdcard -u 1023 -g 1023 -m -w -G -i -o /data/media emulated，然后等 /mnt/runtime/full/<标签> 的设备号变掉（最多 5 秒）。
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/fuse.h>
#include <signal.h>
#include <stdarg.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <sys/fsuid.h>
#include <sys/mount.h>
#include <sys/stat.h>
#include <sys/statfs.h>
#include <sys/syscall.h>
#include <sys/uio.h>
#include <sys/wait.h>
#include <unistd.h>

#ifndef RUNTIME
#define RUNTIME "/mnt/runtime"
#define PACKAGES "/data/system/packages.list"
#endif

enum { AID_MEDIA_RW = 1023, AID_SDCARD_RW = 1015, AID_EVERYBODY = 9997, PER_USER = 100000 };
#define MAX_WRITE (128 * 1024)

// 目录在哪一层：最上面（各用户）、某个用户的根、Android、Android/{data,obb,media}、里面的应用目录及以下
enum { TOP, ROOT, ANDROID, APPS, OTHER };

typedef struct handle {
    int fd;
    DIR *dir;
    struct handle *next;  // 同一个文件的下一个
} Handle;

typedef struct node {
    struct node *parent, *next;  // next：同一个桶里的下一个
    uint64_t refs;               // 内核记着的次数 + 每个孩子一次
    Handle *open;
    int gone;  // 已经删掉（还开着的话照样能读写）
    int perm, under_android;
    uint32_t user, uid;
    char *name;
} Node;

static const char *source, *label;
static uint32_t view_gid;
static mode_t view_mask;
static Node *root, *bucket[4096];
static int dev;

static void die(const char *what) {
    dprintf(2, "sdcard: %s: %s\n", what, strerror(errno));
    int k = open("/dev/kmsg", O_WRONLY | O_CLOEXEC);
    if (k >= 0) dprintf(k, "sdcard: %s: %s\n", what, strerror(errno));
    exit(1);
}

// ---- 节点 ----

static Node **slot(const Node *parent, const char *name) {
    uint64_t h = (uintptr_t)parent >> 4;
    for (; *name; name++) h = h * 31 + (unsigned char)*name;
    return &bucket[(h ^ h >> 12) % 4096];
}

static void unhash(Node *n) {
    for (Node **p = slot(n->parent, n->name); *p; p = &(*p)->next)
        if (*p == n) { *p = n->next; n->next = NULL; return; }
}

static void put_node(Node *n, uint64_t k) {
    while (n && n != root) {
        n->refs = n->refs > k ? n->refs - k : 0;
        if (n->refs || n->open) return;
        Node *up = n->parent;
        if (!n->gone) unhash(n);
        free(n->name);
        free(n);
        n = up;
        k = 1;
    }
}

// 应用目录归谁：packages.list 每行是「包名 uid …」
static uint32_t package_uid(const char *pkg) {
    static struct timespec at;
    static char *text;
    struct stat st;
    setfsuid(0);
    setfsgid(0);
    if (!stat(PACKAGES, &st) && (!text || st.st_mtim.tv_sec != at.tv_sec || st.st_mtim.tv_nsec != at.tv_nsec)) {
        int fd = open(PACKAGES, O_RDONLY | O_CLOEXEC);
        char *b = fd < 0 ? NULL : malloc(st.st_size + 1);
        ssize_t n = b ? read(fd, b, st.st_size) : -1;
        if (n >= 0) { b[n] = 0; free(text); text = b; at = st.st_mtim; } else free(b);
        if (fd >= 0) close(fd);
    }
    setfsuid(AID_MEDIA_RW);
    setfsgid(AID_MEDIA_RW);
    size_t l = strlen(pkg);
    for (const char *p = text; p && *p; p = strchr(p, '\n'), p = p ? p + 1 : NULL)
        if (!strncmp(p, pkg, l) && p[l] == ' ') return strtoul(p + l, NULL, 10) % PER_USER;
    return 0;
}

static void derive(Node *n) {
    const Node *p = n->parent;
    n->user = p->user;
    n->uid = p->uid;
    n->under_android = p->under_android;
    n->perm = OTHER;
    if (p->perm == TOP) {
        n->perm = ROOT;
        n->user = strtoul(n->name, NULL, 10);
    } else if (p->perm == ROOT && !strcasecmp(n->name, "Android")) {
        n->perm = ANDROID;
        n->under_android = 1;
    } else if (p->perm == ANDROID && (!strcasecmp(n->name, "data") || !strcasecmp(n->name, "obb") || !strcasecmp(n->name, "media"))) {
        n->perm = APPS;
    } else if (p->perm == APPS) {
        uint32_t app = package_uid(n->name);
        if (app) n->uid = n->user * PER_USER + app;
    }
}

static Node *find(Node *parent, const char *name) {
    for (Node *n = *slot(parent, name); n; n = n->next)
        if (n->parent == parent && !strcmp(n->name, name)) return n;
    return NULL;
}

static Node *get_node(Node *parent, const char *name) {
    Node *n = find(parent, name);
    if (!n) {
        if (!(n = calloc(1, sizeof *n))) return NULL;
        if (!(n->name = strdup(name))) { free(n); return NULL; }
        n->parent = parent;
        parent->refs++;
        Node **s = slot(parent, name);
        n->next = *s;
        *s = n;
    }
    derive(n);  // 应用可能刚装上，每次重算
    n->refs++;
    return n;
}

// n 在 /data/media 里的路径，可以再接一个名字
static int path_of(const Node *n, const char *name, char out[PATH_MAX]) {
    size_t at = PATH_MAX - 1;
    out[at] = 0;
    if (name) {
        size_t l = strlen(name);
        if (l + 1 > at) return -ENAMETOOLONG;
        memcpy(out + (at -= l), name, l);
        out[--at] = '/';
    }
    for (; n != root; n = n->parent) {
        if (n->gone) return -ENOENT;
        size_t l = strlen(n->name);
        if (l + 1 > at) return -ENAMETOOLONG;
        memcpy(out + (at -= l), n->name, l);
        out[--at] = '/';
    }
    size_t l = strlen(source);
    if (l > at) return -ENAMETOOLONG;
    memcpy(out + (at -= l), source, l);
    memmove(out, out + at, PATH_MAX - at);
    return 0;
}

// 名字不分大小写（sdcardfs 也是）：照原样找不到时，在目录里找一个只差大小写的，写回 name
static int resolve(const Node *parent, char name[NAME_MAX + 1], char path[PATH_MAX], struct stat *st) {
    int e = path_of(parent, name, path);
    if (e) return e;
    if (!lstat(path, st)) return 0;
    if (errno != ENOENT) return -errno;
    char up[PATH_MAX];
    if ((e = path_of(parent, NULL, up))) return e;
    DIR *d = opendir(up);
    if (!d) return -errno;
    e = -ENOENT;
    for (struct dirent *x; (x = readdir(d));)
        if (!strcasecmp(x->d_name, name)) {
            strcpy(name, x->d_name);
            e = path_of(parent, name, path);
            if (!e && lstat(path, st)) e = -errno;
            break;
        }
    closedir(d);
    return e;
}

static void fill_attr(const Node *n, const struct stat *st, struct fuse_attr *a) {
    memset(a, 0, sizeof *a);
    a->ino = st->st_ino;
    a->size = st->st_size;
    a->blocks = st->st_blocks;
    a->atime = st->st_atim.tv_sec;
    a->atimensec = st->st_atim.tv_nsec;
    a->mtime = st->st_mtim.tv_sec;
    a->mtimensec = st->st_mtim.tv_nsec;
    a->ctime = st->st_ctim.tv_sec;
    a->ctimensec = st->st_ctim.tv_nsec;
    a->nlink = st->st_nlink;
    a->blksize = st->st_blksize;
    a->uid = n->uid;
    a->gid = view_gid == AID_SDCARD_RW ? view_gid : n->user * PER_USER + view_gid;
    mode_t see = 0775 & ~view_mask, own = st->st_mode & 0700;
    if (n->perm == TOP) see = 0711;  // 别的用户也要能从这里走进去
    else if (n->under_android) see &= view_gid == AID_SDCARD_RW ? ~0006 : ~0007;
    a->mode = (st->st_mode & S_IFMT) | (see & (own | own >> 3 | own >> 6));
}

// ---- 回话 ----

static void reply(uint64_t id, int err, const void *b, size_t n) {
    struct fuse_out_header h = {.len = sizeof h + (err ? 0 : n), .error = err, .unique = id};
    struct iovec v[2] = {{&h, sizeof h}, {(void *)b, n}};
    if (writev(dev, v, err || !n ? 1 : 2) < 0 && errno == ENODEV) exit(0);
}

static int entry(Node *parent, const char *name, const struct stat *st, struct fuse_entry_out *o) {
    Node *n = get_node(parent, name);
    if (!n) return -ENOMEM;
    memset(o, 0, sizeof *o);  // 有效期都是 0：四个视图看的是同一批文件，谁都不能缓存
    o->nodeid = (uintptr_t)n;
    fill_attr(n, st, &o->attr);
    return 0;
}

static void reply_entry(uint64_t id, Node *parent, const char *name) {
    struct fuse_entry_out o;
    struct stat st;
    char real[NAME_MAX + 1], path[PATH_MAX];
    if (strlen(name) > NAME_MAX) return reply(id, -ENAMETOOLONG, NULL, 0);
    strcpy(real, name);
    int e = resolve(parent, real, path, &st);
    if (!e) e = entry(parent, real, &st, &o);
    reply(id, e, &o, sizeof o);
}

static int stat_node(const Node *n, struct stat *st) {
    char path[PATH_MAX];
    if (n->gone) return n->open ? (fstat(n->open->fd, st) ? -errno : 0) : -ENOENT;
    int e = path_of(n, NULL, path);
    return e ? e : lstat(path, st) ? -errno : 0;
}

static void reply_attr(uint64_t id, const Node *n) {
    struct fuse_attr_out o = {0};
    struct stat st;
    int e = stat_node(n, &st);
    if (!e) fill_attr(n, &st, &o.attr);
    reply(id, e, &o, sizeof o);
}

static Handle *opened(Node *n, int fd, DIR *d) {
    Handle *h = calloc(1, sizeof *h);
    if (!h) return NULL;
    h->fd = fd;
    h->dir = d;
    h->next = n->open;
    n->open = h;
    return h;
}

static void released(Node *n, Handle *h) {
    for (Handle **p = &n->open; *p; p = &(*p)->next)
        if (*p == h) { *p = h->next; break; }
    if (h->dir) closedir(h->dir); else close(h->fd);
    free(h);
    put_node(n, 0);
}

// ---- 各个请求 ----

// 媒体库不该去扫应用自己的目录
static void nomedia(const Node *parent, const char *name, const char *path) {
    if (parent->perm != ANDROID || (strcasecmp(name, "data") && strcasecmp(name, "obb"))) return;
    char f[PATH_MAX + 16];
    snprintf(f, sizeof f, "%s/.nomedia", path);
    int fd = open(f, O_CREAT | O_WRONLY | O_CLOEXEC, 0664);
    if (fd >= 0) close(fd);
}

// 名字已经有了（不分大小写）就是 EEXIST
static int fresh(const Node *parent, const char *name, char path[PATH_MAX]) {
    char real[NAME_MAX + 1];
    struct stat st;
    if (strlen(name) > NAME_MAX) return -ENAMETOOLONG;
    strcpy(real, name);
    int e = resolve(parent, real, path, &st);
    if (!e) return -EEXIST;
    return e == -ENOENT ? path_of(parent, name, path) : e;
}

static void forget_name(Node *parent, const char *name) {
    Node *n = find(parent, name);
    if (!n) return;
    unhash(n);
    n->gone = 1;
}

static int do_remove(Node *parent, const char *name, int dir) {
    char real[NAME_MAX + 1], path[PATH_MAX];
    struct stat st;
    if (strlen(name) > NAME_MAX) return -ENAMETOOLONG;
    strcpy(real, name);
    int e = resolve(parent, real, path, &st);
    if (e) return e;
    if (dir ? rmdir(path) : unlink(path)) return -errno;
    forget_name(parent, real);
    return 0;
}

static int do_rename(Node *from, const char *name, Node *to, const char *newname, uint32_t flags) {
    char a[NAME_MAX + 1], b[NAME_MAX + 1], pa[PATH_MAX], pb[PATH_MAX];
    struct stat sa, sb;
    if (flags & ~1u) return -EINVAL;  // 只认 RENAME_NOREPLACE
    if (strlen(name) > NAME_MAX || strlen(newname) > NAME_MAX) return -ENAMETOOLONG;
    strcpy(a, name);
    strcpy(b, newname);
    int e = resolve(from, a, pa, &sa);
    if (e) return e;
    e = resolve(to, b, pb, &sb);
    // 只改大小写的改名走不到这里：内核看两个名字是同一个文件，直接当作成功（名字不变）
    if (e == -ENOENT) e = path_of(to, b, pb);
    else if (!e && (flags & 1)) e = -EEXIST;
    if (e) return e;
    Node *n = find(from, a);
    char *copy = n ? strdup(b) : NULL;
    if (n && !copy) return -ENOMEM;
    if (rename(pa, pb)) { e = -errno; free(copy); return e; }
    if (from == to && !strcmp(a, b)) { free(copy); return 0; }
    forget_name(to, b);
    if (!n) return 0;
    unhash(n);
    free(n->name);
    n->name = copy;
    n->parent = to;
    to->refs++;
    Node **s = slot(to, b);
    n->next = *s;
    *s = n;
    derive(n);
    put_node(from, 1);
    return 0;
}

static int set_attr(Node *n, const struct fuse_setattr_in *in) {
    char path[PATH_MAX];
    int fd = (in->valid & FATTR_FH) ? ((Handle *)(uintptr_t)in->fh)->fd : n->gone && n->open ? n->open->fd : -1;
    if (fd < 0) {
        int e = path_of(n, NULL, path);
        if (e) return e;
    }
    // 权限和归属是算出来的，改不了，当作成功
    if ((in->valid & FATTR_SIZE) && (fd >= 0 ? ftruncate64(fd, in->size) : truncate64(path, in->size))) return -errno;
    if (in->valid & (FATTR_ATIME | FATTR_MTIME)) {
        struct timespec t[2] = {{.tv_nsec = UTIME_OMIT}, {.tv_nsec = UTIME_OMIT}};
        if (in->valid & FATTR_ATIME_NOW) t[0].tv_nsec = UTIME_NOW;
        else if (in->valid & FATTR_ATIME) t[0] = (struct timespec){in->atime, in->atimensec};
        if (in->valid & FATTR_MTIME_NOW) t[1].tv_nsec = UTIME_NOW;
        else if (in->valid & FATTR_MTIME) t[1] = (struct timespec){in->mtime, in->mtimensec};
        if (fd >= 0 ? futimens(fd, t) : utimensat(AT_FDCWD, path, t, AT_SYMLINK_NOFOLLOW)) return -errno;
    }
    return 0;
}

static size_t list(Handle *h, uint64_t off, char *out, size_t room) {
    size_t at = 0;
    if (!off) rewinddir(h->dir);
    else seekdir(h->dir, off);
    for (struct dirent *x; (x = readdir(h->dir));) {
        size_t l = strlen(x->d_name), need = FUSE_DIRENT_ALIGN(FUSE_NAME_OFFSET + l);
        if (at + need > room) break;
        struct fuse_dirent *d = (void *)(out + at);
        memset(d, 0, need);
        d->ino = x->d_ino;
        d->off = telldir(h->dir);
        d->namelen = l;
        d->type = x->d_type;
        memcpy(d->name, x->d_name, l);
        at += need;
    }
    return at;
}

static void handle(const struct fuse_in_header *h, char *b, size_t n) {
    static char data[MAX_WRITE] __attribute__((aligned(8)));
    Node *node = h->nodeid == FUSE_ROOT_ID ? root : (Node *)(uintptr_t)h->nodeid;
    uint64_t id = h->unique;
    char path[PATH_MAX];
    int e = 0, fd;
    switch (h->opcode) {
    case FUSE_INIT: {
        const struct fuse_init_in *in = (void *)b;
        struct fuse_init_out o = {.major = FUSE_KERNEL_VERSION, .minor = 23, .max_readahead = in->max_readahead, .flags = in->flags & FUSE_BIG_WRITES,
                                  .max_background = 32, .congestion_threshold = 32, .max_write = MAX_WRITE, .time_gran = 1};
        return reply(id, 0, &o, sizeof o);
    }
    case FUSE_LOOKUP: return reply_entry(id, node, b);
    case FUSE_FORGET: return put_node(node, ((struct fuse_forget_in *)b)->nlookup);
    case FUSE_BATCH_FORGET: {
        const struct fuse_batch_forget_in *in = (void *)b;
        const struct fuse_forget_one *one = (void *)(in + 1);
        for (uint32_t i = 0; i < in->count; i++)
            if (one[i].nodeid != FUSE_ROOT_ID) put_node((Node *)(uintptr_t)one[i].nodeid, one[i].nlookup);
        return;
    }
    case FUSE_INTERRUPT: return;
    case FUSE_DESTROY: exit(0);
    case FUSE_GETATTR: return reply_attr(id, node);
    case FUSE_SETATTR:
        if ((e = set_attr(node, (void *)b))) return reply(id, e, NULL, 0);
        return reply_attr(id, node);
    case FUSE_MKNOD: {
        const struct fuse_mknod_in *in = (void *)b;
        const char *name = b + sizeof *in;
        if (!S_ISREG(in->mode)) e = -EPERM;
        else if (!(e = fresh(node, name, path))) {
            if ((fd = open(path, O_CREAT | O_EXCL | O_WRONLY | O_CLOEXEC, 0664)) < 0) e = -errno;
            else close(fd);
        }
        return e ? reply(id, e, NULL, 0) : reply_entry(id, node, name);
    }
    case FUSE_MKDIR: {
        const char *name = b + sizeof(struct fuse_mkdir_in);
        if (!(e = fresh(node, name, path)) && mkdir(path, 0775)) e = -errno;
        if (!e) nomedia(node, name, path);
        return e ? reply(id, e, NULL, 0) : reply_entry(id, node, name);
    }
    case FUSE_UNLINK: return reply(id, do_remove(node, b, 0), NULL, 0);
    case FUSE_RMDIR: return reply(id, do_remove(node, b, 1), NULL, 0);
    case FUSE_RENAME: {
        const struct fuse_rename_in *in = (void *)b;
        const char *name = b + sizeof *in;
        Node *to = in->newdir == FUSE_ROOT_ID ? root : (Node *)(uintptr_t)in->newdir;
        return reply(id, do_rename(node, name, to, name + strlen(name) + 1, 0), NULL, 0);
    }
    case FUSE_RENAME2: {
        const struct fuse_rename2_in *in = (void *)b;
        const char *name = b + sizeof *in;
        Node *to = in->newdir == FUSE_ROOT_ID ? root : (Node *)(uintptr_t)in->newdir;
        return reply(id, do_rename(node, name, to, name + strlen(name) + 1, in->flags), NULL, 0);
    }
    case FUSE_OPEN:
    case FUSE_CREATE: {
        uint32_t flags = ((struct fuse_open_in *)b)->flags & ~(O_CREAT | O_EXCL | O_NOCTTY | O_APPEND | O_DIRECT);
        const char *name = b + sizeof(struct fuse_create_in);
        struct {
            struct fuse_entry_out e;
            struct fuse_open_out o;
        } o;
        memset(&o, 0, sizeof o);
        Node *n = node;
        int create = h->opcode == FUSE_CREATE;
        if (create) {
            e = fresh(node, name, path);
            fd = e ? -1 : open(path, flags | O_CREAT | O_EXCL | O_CLOEXEC | O_NOFOLLOW, 0664);
        } else {
            e = path_of(node, NULL, path);
            fd = e ? -1 : open(path, flags | O_CLOEXEC | O_NOFOLLOW);
        }
        if (!e && fd < 0) e = -errno;
        struct stat st;
        if (!e && create) {
            if (fstat(fd, &st)) e = -errno;
            else if (!(e = entry(node, name, &st, &o.e))) n = (Node *)(uintptr_t)o.e.nodeid;
        }
        Handle *x = e ? NULL : opened(n, fd, NULL);
        if (!e && !x) e = -ENOMEM;
        if (e && fd >= 0) close(fd);
        o.o.fh = (uintptr_t)x;
        return create ? reply(id, e, &o, sizeof o) : reply(id, e, &o.o, sizeof o.o);
    }
    case FUSE_OPENDIR: {
        struct fuse_open_out o = {0};
        DIR *d = NULL;
        if (!(e = path_of(node, NULL, path)) && !(d = opendir(path))) e = -errno;
        Handle *x = d ? opened(node, dirfd(d), d) : NULL;
        if (d && !x) { closedir(d); e = -ENOMEM; }
        o.fh = (uintptr_t)x;
        return reply(id, e, &o, sizeof o);
    }
    case FUSE_READ:
    case FUSE_READDIR: {
        const struct fuse_read_in *in = (void *)b;
        Handle *x = (Handle *)(uintptr_t)in->fh;
        size_t want = in->size < sizeof data ? in->size : sizeof data;
        ssize_t got = h->opcode == FUSE_READ ? pread64(x->fd, data, want, in->offset) : (ssize_t)list(x, in->offset, data, want);
        return reply(id, got < 0 ? -errno : 0, data, got < 0 ? 0 : got);
    }
    case FUSE_WRITE: {
        const struct fuse_write_in *in = (void *)b;
        if (n < sizeof *in + in->size) return reply(id, -EINVAL, NULL, 0);
        ssize_t put = pwrite64(((Handle *)(uintptr_t)in->fh)->fd, b + sizeof *in, in->size, in->offset);
        struct fuse_write_out o = {.size = put < 0 ? 0 : put};
        return reply(id, put < 0 ? -errno : 0, &o, sizeof o);
    }
    case FUSE_RELEASE:
    case FUSE_RELEASEDIR:
        released(node, (Handle *)(uintptr_t)((struct fuse_release_in *)b)->fh);
        return reply(id, 0, NULL, 0);
    case FUSE_FLUSH: return reply(id, 0, NULL, 0);
    case FUSE_FSYNC:
    case FUSE_FSYNCDIR: {
        const struct fuse_fsync_in *in = (void *)b;
        fd = ((Handle *)(uintptr_t)in->fh)->fd;
        return reply(id, ((in->fsync_flags & 1) ? fdatasync(fd) : fsync(fd)) ? -errno : 0, NULL, 0);
    }
    case FUSE_FALLOCATE: {
        const struct fuse_fallocate_in *in = (void *)b;
        return reply(id, fallocate64(((Handle *)(uintptr_t)in->fh)->fd, in->mode, in->offset, in->length) ? -errno : 0, NULL, 0);
    }
    case FUSE_STATFS: {
        struct statfs s;
        struct fuse_statfs_out o = {0};
        if (statfs(source, &s)) return reply(id, -errno, NULL, 0);
        o.st = (struct fuse_kstatfs){.blocks = s.f_blocks, .bfree = s.f_bfree, .bavail = s.f_bavail, .files = s.f_files, .ffree = s.f_ffree,
                                     .bsize = s.f_bsize, .namelen = s.f_namelen, .frsize = s.f_frsize};
        return reply(id, 0, &o, sizeof o);
    }
    case FUSE_SYMLINK:
    case FUSE_LINK: return reply(id, -EPERM, NULL, 0);
    case FUSE_IOCTL: return reply(id, -ENOTTY, NULL, 0);
    }
    reply(id, -ENOSYS, NULL, 0);  // 扩展属性、锁这些：内核收到这个就不再问，或者自己处理
}

static void serve(void) {
    static char buf[MAX_WRITE + 8192] __attribute__((aligned(8)));
    root = calloc(1, sizeof *root);
    if (!root) die("内存不够");
    root->perm = TOP;
    umask(0);
    setfsgid(AID_MEDIA_RW);
    setfsuid(AID_MEDIA_RW);
    for (;;) {
        ssize_t n = read(dev, buf, sizeof buf - 1);
        if (n < 0) {
            if (errno == ENODEV) exit(0);  // 卸掉了
            if (errno == EINTR || errno == ENOENT || errno == EAGAIN) continue;
            die("读 /dev/fuse");
        }
        const struct fuse_in_header *h = (void *)buf;
        if (n < (ssize_t)sizeof *h || h->len != (uint32_t)n) die("请求不完整");
        buf[n] = 0;
        handle(h, buf + sizeof *h, n - sizeof *h);
    }
}

int main(int argc, char **argv) {
    for (int o; (o = getopt(argc, argv, "u:g:U:mwGio")) != -1;)
        if (o == '?') return 1;
    if (argc - optind != 2) { errno = EINVAL; die("用法：sdcard [选项] 目录 标签"); }
    source = argv[optind];
    label = argv[optind + 1];
    static const struct { const char *name; uint32_t gid; mode_t mask; } V[] = {
        {"default", AID_SDCARD_RW, 0006}, {"read", AID_EVERYBODY, 0027}, {"write", AID_EVERYBODY, 0007}, {"full", AID_EVERYBODY, 0007}};
    signal(SIGPIPE, SIG_IGN);
    for (int i = 0; i < 4; i++) {
        char at[PATH_MAX], opt[128];
        snprintf(at, sizeof at, RUNTIME "/%s/%s", V[i].name, label);
        if ((dev = open("/dev/fuse", O_RDWR | O_CLOEXEC)) < 0) die("/dev/fuse");
        snprintf(opt, sizeof opt, "fd=%d,rootmode=40000,default_permissions,allow_other,user_id=0,group_id=0", dev);
        if (mount("/dev/fuse", at, "fuse", MS_NOSUID | MS_NODEV | MS_NOEXEC | MS_NOATIME, opt)) die(at);
        pid_t p = fork();
        if (p < 0) die("fork");
        if (!p) {
            view_gid = V[i].gid;
            view_mask = V[i].mask;
            serve();
        }
        close(dev);
    }
    return 0;
}
