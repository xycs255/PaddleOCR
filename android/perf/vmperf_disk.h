// 磁盘加密测速：vmperf --disk <原来的盘> <合并读写的盘> <加密盘>，由 vmperf.c 包含。设计见 android/docs/disk-crypt.md。
//
// 只在 App 的「磁盘加密测速」里用：那次开机没有安卓、没有虚拟机的盘，三个盘都是 App 刚建的 256 MB 空文件。
// **会把三个盘写满**，所以先看大小，再看开头和结尾各 1 MB 是不是全零；不是就一个字节也不写。
//
// 三个盘同一轮里挨着测、顺序轮换（六种排法各两遍），这样手机忽快忽慢对三个盘是一样的。全程 O_DIRECT，不经过虚拟机自己的页缓存。
// 两种情况：warm = 数据在手机的页缓存里（对加密最不利，磁盘本身几乎不花时间）；cold = 每轮先请 App 把页缓存清掉（vmperf --drop）。
// 数字、对错都由 App 判断（DiskCheck.java），改下面这些行时要一起改：
//   DISK-BEGIN rounds <n> size <字节>
//   DISK-R <warm|cold> <项> <第几轮> <原来> <合并> <加密>      每次操作的平均 ns
//   DISK-DATA <盘> ok|bad …                                  数据核对
//   DISK-AES <warm|cold> <项> <字节> <加解密 ns> <整段 ns>     只有加密盘，内核有计数才打
//   DISK-CACHE <n>                                           每轮 warm 前后问 App：测读的那一段还有百分之几在页缓存里，App 回 "disk-cache <n> <数>"
//   DISK-CACHED <n> <数>                                     App 答的（三个盘里最少的那个，-1 = 看不出来），记进日志
//   DISK-DROP <n>                                            请 App 清页缓存，App 从控制台回 "disk-drop <n> ok|no"
//   DISK-MARK <位置> <长度> <gen>                             最后留在盘上的图样，App 直接到镜像文件里核对
//   DISK-ERR cold：<原因>                                     第二种情况没测或者没测完；别的 DISK-ERR <哪一步> <盘> … 都是读写出错
//   DISK-STAT <内核计数原文>   DISK-SUM …（给人看的）   DISK-DONE ok|bad
#include <linux/aio_abi.h>
#include <linux/falloc.h>
#include <linux/fs.h>
#include <poll.h>
#include <sys/ioctl.h>
#include <sys/stat.h>

#define DK_MB (1ull << 20)
#define DK_SEC 512u
#define DK_MAGIC 0x314b534944424d56ull  // 每个扇区开头的 "VMBDISK1"
#define DK_QD 16
#define DK_ROUNDS 12
#define DK_IOMAX (1u << 20)

// 盘的分区：测写、测读（冷的时候再分四块，互不重叠）、数据核对、最后留给 App 看的图样
enum { DK_WR = 0, DK_RD = 64, DK_CK = 224, DK_MK = 252, DK_END = 256 };

static const char *const DK_NAME[3] = {"plain", "merged", "enc"};
static int dk_fd[3], dk_reg[3];
static uint8_t *dk_buf, *dk_exp;  // 各 DK_QD 块，每块 DK_IOMAX + 一页
static aio_context_t dk_ctx;
static uint64_t dk_rng;
static int dk_slot_ms = 100, dk_rounds = DK_ROUNDS, dk_data_ms = 3000, dk_cold_ms = 78000;

static uint64_t dk_rnd(void) {
  dk_rng ^= dk_rng << 13;
  dk_rng ^= dk_rng >> 7;
  dk_rng ^= dk_rng << 17;
  return dk_rng;
}

static uint8_t *dk_slot(uint8_t *base, int i) { return base + (size_t)i * (DK_IOMAX + 4096); }

// 一个扇区的内容只由扇区号和 gen 决定，App 那边（DiskCheck.pattern）按同样的算法核对。gen 0 = 全零
static void dk_pat(uint8_t *p, uint64_t sec, uint32_t gen) {
  uint64_t q[DK_SEC / 8], x = sec ^ (uint64_t)gen << 32;
  if (!gen) {
    memset(p, 0, DK_SEC);
    return;
  }
  q[0] = DK_MAGIC;
  q[1] = sec;
  q[2] = gen;
  for (size_t i = 3; i < DK_SEC / 8; i++) {
    uint64_t z = x += 0x9e3779b97f4a7c15ull;
    z = (z ^ z >> 30) * 0xbf58476d1ce4e5b9ull;
    z = (z ^ z >> 27) * 0x94d049bb133111ebull;
    q[i] = z ^ z >> 31;
  }
  memcpy(p, q, DK_SEC);
}

struct dk_op {
  int wr;
  uint64_t off;
  uint32_t len;
  uint8_t *buf;
};

#ifndef DISK_FAULT
#define DISK_FAULT 0  // 只给 check-vmperf.sh 用：故意弄坏一部分写，证明核对查得出来
#endif

static void dk_fault(struct dk_op *o) {
  static int n;
  if (!DISK_FAULT || !o->wr || o->off < DK_CK * DK_MB || ++n % 37) return;
  if (DISK_FAULT == 1) o->off += DK_SEC;                      // 写歪一个扇区
  if (DISK_FAULT == 2 && o->len > DK_SEC) o->len -= DK_SEC;   // 少写一个扇区，却说写完了
  if (DISK_FAULT == 3) o->buf[o->len / 2] ^= 1;               // 坏一位
}

static int dk_err(const char *what, int dev, const struct dk_op *o, long r) {
  printf("DISK-ERR %s %s %s off=%llu len=%u：%s\n", what, DK_NAME[dev], o->wr ? "write" : "read", (unsigned long long)o->off, o->len,
         r < 0 ? strerror((int)-r) : "没做满");
  fflush(stdout);
  return -1;
}

static int dk_one(int dev, struct dk_op o) {
  uint32_t len = o.len;
  dk_fault(&o);
  long r = o.wr ? pwrite(dk_fd[dev], o.buf, o.len, (off_t)o.off) : pread(dk_fd[dev], o.buf, o.len, (off_t)o.off);
  if (r == (long)o.len) return 0;
  o.len = len;
  return dk_err("io", dev, &o, r < 0 ? -errno : r);
}

// 几个操作一次全交上去，等都做完。盘号之外的东西互不重叠由调用的人保证
static int dk_batch(int dev, const struct dk_op *ops, int n) {
  struct iocb cb[DK_QD], *pp[DK_QD];
  struct io_event ev[DK_QD];
  struct dk_op f[DK_QD];
  int bad = 0;
  memset(cb, 0, sizeof cb);
  for (int i = 0; i < n; i++) {
    f[i] = ops[i];
    dk_fault(&f[i]);
    cb[i].aio_fildes = (uint32_t)dk_fd[dev];
    cb[i].aio_lio_opcode = f[i].wr ? IOCB_CMD_PWRITE : IOCB_CMD_PREAD;
    cb[i].aio_buf = (uint64_t)(uintptr_t)f[i].buf;
    cb[i].aio_nbytes = f[i].len;
    cb[i].aio_offset = (int64_t)f[i].off;
    cb[i].aio_data = (uint64_t)i;
    pp[i] = &cb[i];
  }
  int sent = 0, got = 0;
  while (sent < n) {
    long r = syscall(SYS_io_submit, dk_ctx, (long)(n - sent), pp + sent);
    if (r <= 0) {
      if (r < 0 && errno == EINTR) continue;
      bad = dk_err("io_submit", dev, &f[sent], r < 0 ? -errno : 0);
      break;
    }
    sent += (int)r;
  }
  while (got < sent) {
    long r = syscall(SYS_io_getevents, dk_ctx, 1L, (long)DK_QD, ev, NULL);
    if (r < 0 && errno == EINTR) continue;
    if (r <= 0) return dk_err("io_getevents", dev, &f[0], r < 0 ? -errno : 0);
    for (long k = 0; k < r; k++)
      if (ev[k].res != (int64_t)f[ev[k].data].len) bad = dk_err("aio", dev, &f[ev[k].data], (long)ev[k].res);
    got += (int)r;
  }
  return bad;
}

// 清零（discard = 0）或者丢弃一段；返回 0 做了，1 这个盘不支持，-1 出错
static int dk_hole(int dev, int discard, uint64_t off, uint64_t len) {
  uint64_t r[2] = {off, len};
  int e = dk_reg[dev] ? fallocate(dk_fd[dev], (discard ? FALLOC_FL_PUNCH_HOLE : FALLOC_FL_ZERO_RANGE) | FALLOC_FL_KEEP_SIZE, (off_t)off, (off_t)len)
                      : ioctl(dk_fd[dev], discard ? BLKDISCARD : BLKZEROOUT, r);
  if (!e) return 0;
  if (errno == EOPNOTSUPP) return 1;
  printf("DISK-ERR %s %s off=%llu len=%llu：%s\n", discard ? "discard" : "zeroout", DK_NAME[dev], (unsigned long long)off, (unsigned long long)len,
         strerror(errno));
  return -1;
}

// ---- 数据核对 ----

static uint32_t *dk_gen;   // 核对区每个扇区现在应该是哪一代
static char dk_last[160];  // 出错时说一声刚做了什么
#define DK_NSEC ((uint32_t)((DK_MK - DK_CK) * DK_MB / DK_SEC))
#define DK_CKSEC (DK_CK * DK_MB / DK_SEC)

// buf 里是从 sec 起的 n 个扇区；gens 为空时全是 one 这一代
static int dk_verify(int dev, const uint8_t *buf, uint64_t sec, uint32_t n, const uint32_t *gens, uint32_t one) {
  uint8_t want[DK_SEC];
  for (uint32_t i = 0; i < n; i++) {
    uint32_t g = gens ? gens[i] : one;
    dk_pat(want, sec + i, g);
    if (!memcmp(want, buf + (size_t)i * DK_SEC, DK_SEC)) continue;
    uint64_t q[3];
    memcpy(q, buf + (size_t)i * DK_SEC, sizeof q);
    printf("DISK-DATA %s bad sector %llu want gen %u got %s sector %llu gen %llu after %s\n", DK_NAME[dev], (unsigned long long)(sec + i), g,
           q[0] == DK_MAGIC ? "pattern" : !q[0] && !q[1] && !q[2] ? "zero" : "garbage", (unsigned long long)q[1], (unsigned long long)q[2], dk_last);
    fflush(stdout);
    return -1;
  }
  return 0;
}

static int dk_read_verify(int dev, uint32_t at, uint32_t n) {
  struct dk_op o = {0, (DK_CKSEC + at) * DK_SEC, n * DK_SEC, dk_buf + dk_rnd() % 8 * DK_SEC};
  return dk_one(dev, o) || dk_verify(dev, o.buf, DK_CKSEC + at, n, dk_gen + at, 0) ? -1 : 0;
}

// 半个 4 KB、跨 4 KB、旧路径的 255 扇区上限、合并以后的 512 扇区上限，两边都要踩到
static uint32_t dk_len(void) {
  static const uint16_t E[] = {7, 8, 9, 15, 16, 17, 254, 255, 256, 257, 510, 511, 512, 513, 1023, 1024, 1025, 2047, 2048};
  uint32_t r = dk_rnd() % 100;
  if (r < 40) return 1 + dk_rnd() % 16;
  if (r < 65) return 1 + dk_rnd() % 256;
  if (r < 90) return E[dk_rnd() % (sizeof E / sizeof E[0])];
  return 1 + dk_rnd() % 2048;
}

static int dk_data(int dev) {
  uint64_t t0 = now_ns(), end = t0 + (uint64_t)dk_data_ms * 1000000ull, bytes = 0;
  uint32_t ops = 0, zeros = 0, kept = 0, nosup = 0, gen = 100;
  memset(dk_gen, 0, DK_NSEC * sizeof *dk_gen);
  snprintf(dk_last, sizeof dk_last, "start");
  dk_rng = 0x5eed0000u + 7;  // 三个盘做一样的事
  while (now_ns() < end || ops < 200) {
    uint32_t n = dk_len(), at = (uint32_t)(dk_rnd() % (DK_NSEC - n + 1)), kind = dk_rnd() % 100;
    if (dk_rnd() % 2) at &= ~7u;
    gen++;
    ops++;
    if (kind < 50) {  // 写一段；十次里有一次写的是零（加密盘上零也要加密，读回来还得是零）
      uint32_t g = kind < 5 ? 0 : gen;
      struct dk_op o = {1, (DK_CKSEC + at) * DK_SEC, n * DK_SEC, dk_buf + dk_rnd() % 8 * DK_SEC};
      for (uint32_t i = 0; i < n; i++) dk_pat(o.buf + (size_t)i * DK_SEC, DK_CKSEC + at + i, dk_gen[at + i] = g);
      snprintf(dk_last, sizeof dk_last, "op %u write sector %llu count %u", ops, (unsigned long long)(DK_CKSEC + at), n);
      if (dk_one(dev, o)) return -1;
      bytes += o.len;
    } else if (kind < 75) {  // 一串挨着的小段同时交上去，有读有写：块层会合并，同一个 4 KB 里也会又读又写
      struct dk_op o[DK_QD];
      uint32_t from[DK_QD], k = 0, p = (uint32_t)(dk_rnd() % (DK_NSEC - DK_QD * 256));
      for (; k < DK_QD; k++) {
        uint32_t m = dk_rnd() % 4 ? 1 + dk_rnd() % 12 : 1 + dk_rnd() % 256;
        from[k] = p;
        o[k] = (struct dk_op){dk_rnd() % 4 != 0, (DK_CKSEC + p) * DK_SEC, m * DK_SEC, dk_slot(dk_buf, (int)k) + dk_rnd() % 8 * DK_SEC};
        if (o[k].wr)
          for (uint32_t i = 0; i < m; i++) dk_pat(o[k].buf + (size_t)i * DK_SEC, DK_CKSEC + p + i, dk_gen[p + i] = gen);
        p += m;
      }
      snprintf(dk_last, sizeof dk_last, "op %u batch sector %llu count %u", ops, (unsigned long long)(DK_CKSEC + from[0]), p - from[0]);
      if (dk_batch(dev, o, DK_QD)) return -1;
      for (k = 0; k < DK_QD; k++) {
        bytes += o[k].len;
        if (!o[k].wr && dk_verify(dev, o[k].buf, DK_CKSEC + from[k], o[k].len / DK_SEC, dk_gen + from[k], 0)) return -1;
      }
      at = from[0];
      n = p - at;
    } else if (kind < 90) {  // 挖洞
      int discard = kind < 83, r = dk_hole(dev, discard, (DK_CKSEC + at) * DK_SEC, (uint64_t)n * DK_SEC);
      snprintf(dk_last, sizeof dk_last, "op %u %s sector %llu count %u", ops, discard ? "discard" : "zeroout", (unsigned long long)(DK_CKSEC + at), n);
      if (r < 0) return -1;
      if (r) {
        nosup++;
      } else if (!discard) {
        memset(dk_gen + at, 0, n * sizeof *dk_gen);
        zeros++;
      } else {
        // 丢弃只是一个建议：每个扇区要么还是原来的，要么是零，不能是别的
        struct dk_op o = {0, (DK_CKSEC + at) * DK_SEC, n * DK_SEC, dk_buf};
        if (dk_one(dev, o)) return -1;
        for (uint32_t i = 0; i < n; i++) {
          uint8_t z[DK_SEC] = {0};
          if (!memcmp(z, dk_buf + (size_t)i * DK_SEC, DK_SEC)) dk_gen[at + i] = 0;
          else kept++;
        }
        if (dk_verify(dev, dk_buf, DK_CKSEC + at, n, dk_gen + at, 0)) return -1;
        zeros++;
      }
    } else if (dk_read_verify(dev, at, n)) {
      return -1;
    }
    if (n > 2048 - 16) n = 2048 - 16;
    if (dk_rnd() % 3 == 0) {  // 连着两边的邻居一起读回来：旁边的扇区不能被带坏
      uint32_t a = at > 8 ? at - 8 : 0, b = at + n + 8 < DK_NSEC ? at + n + 8 : DK_NSEC;
      if (dk_read_verify(dev, a, b - a)) return -1;
    }
  }
  for (uint32_t at = 0, n; at < DK_NSEC; at += n) {  // 整个区再读一遍，大小随便
    n = dk_len();
    if (n > DK_NSEC - at) n = DK_NSEC - at;
    if (dk_read_verify(dev, at, n)) return -1;
  }
  printf("DISK-DATA %s ok ops %u mb %llu holes %u kept %u unsupported %u ms %llu\n", DK_NAME[dev], ops, (unsigned long long)(bytes / DK_MB), zeros, kept,
         nosup, (unsigned long long)((now_ns() - t0) / 1000000));
  fflush(stdout);
  return 0;
}

// 测读的那一大片从头到尾没人写过：现在还得是一开始填的样子（写歪了、写到别处去了就在这里露出来）
static int dk_untouched(int dev) {
  snprintf(dk_last, sizeof dk_last, "the whole run");
  for (uint64_t mb = DK_RD; mb < DK_CK; mb++) {
    struct dk_op o = {0, mb * DK_MB, DK_IOMAX, dk_buf};
    if (dk_one(dev, o) || dk_verify(dev, o.buf, mb * DK_MB / DK_SEC, DK_IOMAX / DK_SEC, NULL, 1)) return -1;
  }
  return 0;
}

// ---- 速度 ----

struct dk_item {
  const char *name;
  int wr, rnd, qd;
  uint32_t size;
  uint32_t cold_at, cold_mb, cold_n;  // 清掉页缓存以后读哪一段（MB）、读几次；写不看页缓存，只测一种
};
static const struct dk_item DK_ITEM[] = {
  {"rand_read_4k_q1", 0, 1, 1, 4096, 128, 48, 256},   {"rand_read_4k_q16", 0, 1, DK_QD, 4096, 176, 48, 1024},
  {"rand_write_4k_q1", 1, 1, 1, 4096, 0, 0, 0},       {"rand_write_4k_q16", 1, 1, DK_QD, 4096, 0, 0, 0},
  {"seq_read_128k", 0, 0, 1, 128u << 10, 64, 32, 256}, {"seq_write_128k", 1, 0, 1, 128u << 10, 0, 0, 0},
  {"seq_read_1m", 0, 0, 1, 1u << 20, 96, 32, 32},     {"seq_write_1m", 1, 0, 1, 1u << 20, 0, 0, 0}};
#define DK_NITEM (sizeof DK_ITEM / sizeof DK_ITEM[0])

static uint64_t dk_off(const struct dk_item *it, uint64_t base, uint64_t span, uint32_t i) {
  uint64_t slots = span / it->size;
  return base + (it->rnd ? dk_rnd() % slots : i % slots) * it->size;
}

// 做 n 次，返回每次平均 ns；出错 -1。缓冲区事先填好、不看读回来的内容，只算收发
static double dk_run(int dev, const struct dk_item *it, uint64_t base, uint64_t span, uint32_t n, uint64_t seed) {
  dk_rng = seed;
  uint64_t t0 = now_ns();
  if (it->qd == 1) {
    for (uint32_t i = 0; i < n; i++) {
      struct dk_op o = {it->wr, dk_off(it, base, span, i), it->size, it->wr ? dk_exp : dk_buf};
      if (dk_one(dev, o)) return -1;
    }
    return (double)(now_ns() - t0) / n;
  }
  struct iocb cb[DK_QD], *pp[DK_QD];
  struct io_event ev[DK_QD];
  uint32_t sent = 0, done = 0;
  int fill = 0, bad = 0;
  memset(cb, 0, sizeof cb);
  for (int i = 0; i < DK_QD; i++) {
    cb[i].aio_fildes = (uint32_t)dk_fd[dev];
    cb[i].aio_lio_opcode = it->wr ? IOCB_CMD_PWRITE : IOCB_CMD_PREAD;
    cb[i].aio_buf = (uint64_t)(uintptr_t)dk_slot(it->wr ? dk_exp : dk_buf, i);
    cb[i].aio_nbytes = it->size;
    cb[i].aio_data = (uint64_t)i;
    pp[fill++] = &cb[i];
  }
  while (done < n) {
    int k = fill;
    if ((uint32_t)k > n - sent) k = (int)(n - sent);
    for (int i = 0; i < k; i++) pp[i]->aio_offset = (int64_t)dk_off(it, base, span, sent + (uint32_t)i);
    for (int s = 0; s < k;) {
      long r = syscall(SYS_io_submit, dk_ctx, (long)(k - s), pp + s);
      if (r < 0 && errno == EINTR) continue;
      if (r <= 0) {
        printf("DISK-ERR io_submit %s %s：%s\n", DK_NAME[dev], it->name, r < 0 ? strerror(errno) : "0");
        n = sent += (uint32_t)s;  // 已经交上去的还得等回来
        k = s;
        bad = 1;
        break;
      }
      s += (int)r;
    }
    if (!bad) sent += (uint32_t)k;
    fill = 0;
    if (done >= sent) break;
    long r = syscall(SYS_io_getevents, dk_ctx, 1L, (long)DK_QD, ev, NULL);
    if (r < 0 && errno == EINTR) continue;
    if (r <= 0) return -1;
    for (long e = 0; e < r; e++) {
      if (ev[e].res != (int64_t)it->size) {
        printf("DISK-ERR aio %s %s：%s\n", DK_NAME[dev], it->name, ev[e].res < 0 ? strerror((int)-ev[e].res) : "没做满");
        bad = 1;
      }
      pp[fill++] = &cb[ev[e].data];
    }
    done += (uint32_t)r;
    if (bad) n = sent;
  }
  return bad ? -1 : (double)(now_ns() - t0) / n;
}

// 内核的加解密计数：/proc/umlstat 里的「ubd_crypt enc|dec bytes B runs R ns N」；没有返回 -1，测速照样做
static int dk_aes(uint64_t *bytes, uint64_t *ns) {
  FILE *f = fopen("/proc/umlstat", "re");
  if (!f) return -1;
  char l[640], *w[48];
  int ok = -1;
  *bytes = *ns = 0;
  while (fgets(l, sizeof l, f)) {
    int n = split_words(l, w, 48);
    unsigned long long b, t;
    if (n < 2 || strcmp(w[0], "ubd_crypt") || !word_u64(w, n, "bytes", 1, &b) || !word_u64(w, n, "ns", 1, &t)) continue;
    *bytes += b;
    *ns += t;
    ok = 0;
  }
  fclose(f);
  return ok;
}

static void dk_stat(const char *tag) {
  FILE *f = fopen("/proc/umlstat", "re");
  char l[400];
  if (!f) return;
  while (fgets(l, sizeof l, f))
    if (!strncmp(l, "ubd", 3)) printf("DISK-STAT %s %s", tag, l);
  fclose(f);
  fflush(stdout);
}

static double dk_ns[2][DK_NITEM][DK_ROUNDS][3];
static int dk_done[2];
static struct { uint64_t bytes, ns; double all; } dk_aes_sum[2][DK_NITEM];
static const char *const DK_PHASE[2] = {"warm", "cold"};

// 一轮：每一项三个盘挨着测，三个盘的先后每轮换一种排法
static int dk_round(int cold, int round, const uint32_t *count) {
  static const uint8_t P[6][3] = {{0, 1, 2}, {2, 1, 0}, {1, 2, 0}, {0, 2, 1}, {2, 0, 1}, {1, 0, 2}};
  for (size_t i = 0; i < DK_NITEM; i++) {
    const struct dk_item *it = &DK_ITEM[i];
    if (cold && !it->cold_n) continue;
    uint64_t base = (cold ? it->cold_at : it->wr ? DK_WR : DK_RD) * DK_MB;
    uint64_t span = (cold ? it->cold_mb : it->wr ? DK_RD - DK_WR : DK_CK - DK_RD) * DK_MB;
    double *v = dk_ns[cold][i][round];
    for (int k = 0; k < 3; k++) {
      int dev = P[round % 6][k];
      uint32_t n = cold ? it->cold_n : count[i];
      uint64_t b0, t0, b1, t1;
      int aes = dev == 2 && !dk_aes(&b0, &t0);
      v[dev] = dk_run(dev, it, base, span, n, 0x9e3779b97f4a7c15ull ^ (uint64_t)(round * 100 + (int)i + 1));
      if (v[dev] < 0) return -1;
      if (aes && !dk_aes(&b1, &t1)) {
        dk_aes_sum[cold][i].bytes += b1 - b0;
        dk_aes_sum[cold][i].ns += t1 - t0;
        dk_aes_sum[cold][i].all += v[dev] * n;
      }
    }
    printf("DISK-R %s %s %d %.0f %.0f %.0f\n", DK_PHASE[cold], it->name, round, v[0], v[1], v[2]);
  }
  fflush(stdout);
  dk_done[cold] = round + 1;
  return 0;
}

// 请 App 做一件要在手机上做的事，等它从控制台回话，答案放进 ans；没人回（不在 App 里跑）返回 -1
static int dk_ask(const char *say, const char *hear, int n, char *ans, size_t size) {
  char want[32], line[128];
  size_t used = 0;
  snprintf(want, sizeof want, "%s %d ", hear, n);
  printf("%s %d\n", say, n);
  fflush(stdout);
  uint64_t end = now_ns() + 20000000000ull;
  for (uint64_t t; (t = now_ns()) < end;) {
    struct pollfd p = {0, POLLIN, 0};
    char c;
    if (poll(&p, 1, (int)((end - t) / 1000000) + 1) <= 0) continue;
    if (read(0, &c, 1) != 1) return -1;
    if (c != '\n' && c != '\r') {
      if (used < sizeof line - 1) line[used++] = c;
      continue;
    }
    line[used] = 0;
    used = 0;
    char *s = strstr(line, want);
    if (s) {
      snprintf(ans, size, "%s", s + strlen(want));
      return 0;
    }
  }
  return -1;
}

static int dk_drop(int n) {
  char a[8];
  return dk_ask("DISK-DROP", "disk-drop", n, a, sizeof a) || strncmp(a, "ok", 2) ? -1 : 0;
}

// warm 说的是「数据在手机的页缓存里」：手机内存紧张时会被系统赶走一部分，那就不是这种情况了，由 App 判断。返回要不要接着问
static int dk_cached(int n) {
  char a[16];
  if (dk_ask("DISK-CACHE", "disk-cache", n, a, sizeof a)) return 0;
  printf("DISK-CACHED %d %d\n", n, atoi(a));
  fflush(stdout);
  return atoi(a) >= 0;
}

static void dk_sum(void) {
  for (int c = 0; c < 2; c++)
    for (size_t i = 0; i < DK_NITEM; i++) {
      double s[DK_ROUNDS];
      int n = dk_done[c];
      if (!n || (c && !DK_ITEM[i].cold_n)) continue;
      printf("DISK-SUM %s %-17s", DK_PHASE[c], DK_ITEM[i].name);
      for (int d = 0; d < 3; d++) {
        for (int r = 0; r < n; r++) s[r] = dk_ns[c][i][r][d];
        qsort(s, (size_t)n, sizeof s[0], cmp_dbl);
        double m = (s[(n - 1) / 2] + s[n / 2]) / 2;
        printf("  %s %.1f us（%.1f–%.1f）%.0f MB/s", DK_NAME[d], m / 1e3, s[0] / 1e3, s[n - 1] / 1e3, DK_ITEM[i].size / 1048576.0 / (m / 1e9));
      }
      printf("\n");
      if (dk_aes_sum[c][i].bytes)
        printf("DISK-AES %s %s %llu %llu %.0f\n", DK_PHASE[c], DK_ITEM[i].name, (unsigned long long)dk_aes_sum[c][i].bytes,
               (unsigned long long)dk_aes_sum[c][i].ns, dk_aes_sum[c][i].all);
    }
  fflush(stdout);
}

// 打开并确认是刚建的空盘
static int dk_open(int dev, const char *path) {
  struct stat st;
  uint64_t size = 0;
  int fd = dk_fd[dev] = open(path, O_RDWR | O_DIRECT | O_CLOEXEC | O_EXCL);
  if (fd < 0 || fstat(fd, &st)) {
    printf("DISK-ERR open %s %s：%s\n", DK_NAME[dev], path, strerror(errno));
    return -1;
  }
  dk_reg[dev] = S_ISREG(st.st_mode);
  if (dk_reg[dev]) size = (uint64_t)st.st_size;
  else if (!S_ISBLK(st.st_mode) || ioctl(fd, BLKGETSIZE64, &size)) size = 0;
  if (size != DK_END * DK_MB) {
    printf("DISK-ERR size %s：%llu 字节，不是测速用的盘，什么都没写\n", DK_NAME[dev], (unsigned long long)size);
    return -1;
  }
  for (int k = 0; k < 2; k++) {
    struct dk_op o = {0, k ? size - DK_IOMAX : 0, DK_IOMAX, dk_buf};
    if (dk_one(dev, o)) return -1;
    for (uint32_t i = 0; i < DK_IOMAX; i++)
      if (dk_buf[i]) {
        printf("DISK-ERR notempty %s：盘上有东西，什么都没写\n", DK_NAME[dev]);
        return -1;
      }
  }
  return 0;
}

static int disk_main(char **path) {
  uint64_t t0 = now_ns();
  uint32_t count[DK_NITEM];
  int bad = 0, dead = 0, ask = 1;
  const char *quick = getenv("VMPERF_QUICK");  // check-vmperf.sh 只看格式和核对；nocold = 当作没时间测第二种情况
  if (quick) {
    if (!strcmp(quick, "nocold")) dk_cold_ms = 0;
    dk_slot_ms = 3;
    dk_rounds = 3;
    dk_data_ms = 300;
  }
  size_t sz = DK_QD * (size_t)(DK_IOMAX + 4096);
  dk_buf = mmap(NULL, sz, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_POPULATE, -1, 0);
  dk_exp = mmap(NULL, sz, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_POPULATE, -1, 0);
  dk_gen = calloc(DK_NSEC, sizeof *dk_gen);
  if (dk_buf == MAP_FAILED || dk_exp == MAP_FAILED || !dk_gen || syscall(SYS_io_setup, DK_QD, &dk_ctx)) {
    printf("DISK-ERR setup：%s\n", strerror(errno));
    return 1;
  }
  for (int d = 0; d < 3; d++)
    if (dk_open(d, path[d])) return 1;
  printf("DISK-BEGIN rounds %d size %llu\n", dk_rounds, DK_END * DK_MB);
  fflush(stdout);
  // 先全部填满：测读时文件里要真的有数据，不能是洞（加密盘的洞不用解密）。核对区和最后那段留空
  for (uint64_t mb = 0; mb < DK_CK; mb++) {
    for (uint32_t i = 0; i < DK_IOMAX / DK_SEC; i++) dk_pat(dk_exp + (size_t)i * DK_SEC, mb * DK_MB / DK_SEC + i, 1);
    for (int d = 0; d < 3; d++) {
      struct dk_op o = {1, mb * DK_MB, DK_IOMAX, dk_exp};
      if (dk_one(d, o)) return 1;
    }
  }
  for (int q = 0; q < DK_QD; q++)
    for (uint32_t i = 0; i < DK_IOMAX / DK_SEC; i++) dk_pat(dk_slot(dk_exp, q) + (size_t)i * DK_SEC, i, 2);
  // 每项做几次：按原来的盘定，三个盘一样多。写的有上限，少磨一点手机的存储
  for (size_t i = 0; i < DK_NITEM; i++) {
    const struct dk_item *it = &DK_ITEM[i];
    uint32_t most = (uint32_t)((it->wr ? DK_RD - DK_WR : DK_CK - DK_RD) * DK_MB / it->size), least = it->qd > 1 ? 64 : 8;
    double v = dk_run(0, it, (it->wr ? DK_WR : DK_RD) * DK_MB, 64 * DK_MB, least * 4, 1);
    if (v <= 0) return 1;
    v = dk_slot_ms * 1e6 / v;
    count[i] = v < least ? least : v > most ? most : (uint32_t)v;
  }
  dk_stat("begin");
  // 总时间有上限：手机很慢就少测几轮，由 App 说轮数不够
  for (int r = 0; r < dk_rounds && !dead && now_ns() - t0 < 50000000000ull; r++) {
    if (ask) ask = dk_cached(r);
    dead = dk_round(0, r, count);
  }
  if (ask && !dead) dk_cached(dk_done[0]);
  dk_stat("warm");
  for (int d = 0; d < 3; d++) bad |= dk_data(d);
  for (int r = 0; r < dk_rounds && !dead && !bad; r++) {
    int late = now_ns() - t0 >= (uint64_t)dk_cold_ms * 1000000ull;
    if (late || dk_drop(r)) {
      printf("DISK-ERR cold：%s\n", late ? "手机太慢，时间不够" : "手机没让清掉缓存");
      break;
    }
    dead = dk_round(1, r, count);
  }
  dk_stat("end");
  for (int d = 0; d < 3 && !bad; d++) {
    int u = dk_untouched(d);
    if (!u) printf("DISK-DATA %s kept\n", DK_NAME[d]);
    bad |= u;
  }
  // 最后留一段图样给 App 到镜像文件里看，也用零碎的大小写
  dk_rng = 99;
  for (int d = 0; d < 3 && !bad; d++)
    for (uint32_t at = 0, n, all = (DK_END - DK_MK) * DK_MB / DK_SEC; at < all && !bad; at += n) {
      if ((n = dk_len()) > all - at) n = all - at;
      struct dk_op o = {1, DK_MK * DK_MB + (uint64_t)at * DK_SEC, n * DK_SEC, dk_buf};
      for (uint32_t i = 0; i < n; i++) dk_pat(dk_buf + (size_t)i * DK_SEC, o.off / DK_SEC + i, 3);
      bad = dk_one(d, o);
    }
  for (int d = 0; d < 3; d++) fsync(dk_fd[d]);
  if (!bad) printf("DISK-MARK %llu %llu 3\n", DK_MK * DK_MB, (DK_END - DK_MK) * DK_MB);
  dk_sum();
  printf("DISK-DONE %s ms %llu\n", bad || dead ? "bad" : "ok", (unsigned long long)((now_ns() - t0) / 1000000));
  fflush(stdout);
  return bad || dead ? 1 : 0;
}

// 文件的这一段有百分之几在手机的页缓存里；看不出来是 -1
static int dk_incore(int fd, uint64_t off, size_t len) {
  size_t pg = (size_t)sysconf(_SC_PAGESIZE), pages = (len + pg - 1) / pg, in = 0;
  unsigned char *v = malloc(pages + 1);
  void *m = mmap(NULL, len, PROT_READ, MAP_SHARED, fd, (off_t)off);
  int ok = v && m != MAP_FAILED && !mincore(m, len, v);
  for (size_t i = 0; ok && i < pages; i++) in += v[i] & 1;
  if (m != MAP_FAILED) munmap(m, len);
  free(v);
  return ok && pages ? (int)(in * 100 / pages) : -1;
}

// 在手机上跑：只看不动，每个文件测读的那一段还有百分之几在页缓存里
static int cached_main(char **path) {
  for (; *path; path++) {
    int fd = open(*path, O_RDONLY | O_CLOEXEC);
    printf("CACHED %d\n", fd < 0 ? -1 : dk_incore(fd, DK_RD * DK_MB, (DK_CK - DK_RD) * DK_MB));
    if (fd >= 0) close(fd);
  }
  return 0;
}

// 在手机上跑（不是虚拟机里）：把这几个文件写到存储里，再从手机的页缓存里赶出去；说出还剩百分之几没赶走
static int drop_main(char **path) {
  int rc = 0;
  for (; *path; path++) {
    struct stat st;
    int fd = open(*path, O_RDONLY | O_CLOEXEC);
    if (fd < 0 || fstat(fd, &st) || fdatasync(fd) || posix_fadvise(fd, 0, 0, POSIX_FADV_DONTNEED)) {
      printf("DROP fail %s\n", strerror(errno));
      return 1;
    }
    int left = dk_incore(fd, 0, (size_t)st.st_size);
    printf("DROP left %d\n", left);
    if (left >= 10) rc = 1;
    close(fd);
  }
  return rc;
}
