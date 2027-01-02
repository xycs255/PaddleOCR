// Just enough of the kernel around arch/um/drivers/ubd_kern.c to run the whole file in user space: the block layer hands
// over one request at a time and gets it back, everything else is a name. Every call to the host goes through the
// wrappers in host.c, which can note it, cut it short or let it fail.
#pragma once
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include <ctype.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/uio.h>
#include <unistd.h>
#include <asm/types.h>
#include "host.h"

typedef __u64 u64;
typedef __u32 u32;
typedef __u16 u16;
typedef long long time64_t;
typedef unsigned blk_mode_t;
typedef unsigned umode_t;
typedef int irqreturn_t;

#define PAGE_SIZE 4096ul
#define SECTOR_SHIFT 9
#define SECTOR_SIZE 512
#define UBD_MAJOR 98
#define ENOTSUPP 524
#define __user
#define __force
#define __init
#undef __initcall
#undef __setup
#undef __uml_help
#define __setup(s, f)
#define __uml_help(f, h...)
#define __uml_exitcall(f) static void *exit_##f __attribute__((unused)) = f
#define __initcall(f) static void *init_##f __attribute__((unused)) = f
#define device_initcall(f)
#define late_initcall(f)
#define fallthrough __attribute__((__fallthrough__))
#define READ_ONCE(x) (*(volatile __typeof__(x) *)&(x))
#define ARRAY_SIZE(a) (sizeof(a) / sizeof((a)[0]))
#define module_param_named(n, v, t, p) static void *param_##n __attribute__((unused)) = &v
#define DIV_ROUND_UP(a, b) (((a) + (b) - 1) / (b))
#define KERN_ERR ""
#define KERN_INFO ""
#define KERN_WARNING ""
void klog(const char *fmt, ...) __attribute__((format(printf, 1, 2)));
#define printk(...) klog(__VA_ARGS__)
#define pr_err(...) klog(__VA_ARGS__)
#define pr_warn(...) klog(__VA_ARGS__)
#define panic(...) do { klog(__VA_ARGS__); abort(); } while (0)
#define BUG_ON(c) do { if (c) { printf("BUG_ON %s\n", #c); abort(); } } while (0)
#define WARN(c, ...) ({ if (c) { printf("WARN %s\n", #c); abort(); } 0; })
#define WARN_ON_ONCE(c) ({ if (c) { printf("WARN_ON %s\n", #c); abort(); } 0; })

#define DEFINE_MUTEX(m) pthread_mutex_t m = PTHREAD_MUTEX_INITIALIZER
#define mutex_lock pthread_mutex_lock
#define mutex_unlock pthread_mutex_unlock
typedef struct { int none; } spinlock_t;
#define __SPIN_LOCK_UNLOCKED(x) { 0 }
#define spin_lock_irq(l) (void)(l)
#define spin_unlock_irq(l) (void)(l)

#define GFP_KERNEL 0
#define GFP_ATOMIC 1
#define kmalloc(n, g) malloc(n)
#define kmalloc_objs(t, n) malloc(sizeof(t) * (n))
#define kstrdup(s, g) strdup(s)
void kfree(const void *p);
#define vmalloc(n) malloc(n)
#define vfree(p) free(p)
#define simple_strtoul strtoul

struct module;
#define THIS_MODULE ((struct module *)0)
struct device { void (*release)(struct device *); void *data; };
struct device_attribute { struct attribute { const char *name; umode_t mode; } attr; };
struct kobject { int none; };
struct attribute_group { struct attribute **attrs; umode_t (*is_visible)(struct kobject *, struct attribute *, int); };
#define DEVICE_ATTR_RO(n) struct device_attribute dev_attr_##n = { { #n, 0444 } }; static void *show_##n __attribute__((unused)) = n##_show
#define dev_set_drvdata(d, p) ((d)->data = (p))
#define container_of(p, t, m) ((t *)((char *)(p) - offsetof(t, m)))
struct platform_device { int id; const char *name; struct device dev; };
struct platform_driver { struct { const char *name; } driver; };
#define platform_device_register(p) (void)(p)
#define platform_device_unregister(p) (p)->dev.release(&(p)->dev)
#define platform_driver_register(p) (void)(p)

struct list_head { struct list_head *next, *prev; };
#define LIST_HEAD_INIT(n) { &(n), &(n) }

// ---- the block layer
typedef int blk_status_t;
enum { BLK_STS_OK, BLK_STS_NOTSUPP, BLK_STS_NOSPC = 3, BLK_STS_RESOURCE = 9, BLK_STS_IOERR = 10, BLK_STS_DEV_RESOURCE = 13 };
enum req_op { REQ_OP_READ, REQ_OP_WRITE, REQ_OP_FLUSH, REQ_OP_DISCARD, REQ_OP_WRITE_ZEROES = 9 };
#define BLK_FEAT_WRITE_CACHE 1
struct queue_limits {
	unsigned long features, seg_boundary_mask;
	unsigned int max_hw_sectors, max_sectors, physical_block_size, logical_block_size, max_hw_discard_sectors, max_write_zeroes_sectors;
	unsigned short max_segments;
};
struct request_queue { void *queuedata; struct queue_limits lim; int no_discard, no_zeroes; };
struct bio_vec { char *p; unsigned int bv_len; };
struct request { enum req_op op; u64 pos; int nr; unsigned int bytes; struct bio_vec bv[64]; struct request_queue *q; int done, status; };
struct req_iterator { int i; };
struct block_device { struct gendisk *bd_disk; };
struct hd_geometry { int heads, sectors, cylinders; };
struct block_device_operations { struct module *owner; int (*ioctl)(struct block_device *, blk_mode_t, unsigned int, unsigned long);
	void *compat_ioctl; int (*getgeo)(struct gendisk *, struct hd_geometry *); };
struct gendisk { int major, first_minor, minors; const struct block_device_operations *fops; char disk_name[32]; void *private_data; u64 cap; int ro; struct request_queue *q; };
struct blk_mq_hw_ctx { struct request_queue *queue; };
struct blk_mq_queue_data { struct request *rq; };
struct blk_mq_ops { blk_status_t (*queue_rq)(struct blk_mq_hw_ctx *, const struct blk_mq_queue_data *); };
struct blk_mq_tag_set { const struct blk_mq_ops *ops; int queue_depth, numa_node, nr_hw_queues; void *driver_data; };
#define NUMA_NO_NODE (-1)
#define req_op(r) ((r)->op)
#define blk_rq_bytes(r) ((r)->bytes)
#define blk_rq_pos(r) ((r)->pos)
#define blk_rq_nr_phys_segments(r) ((r)->nr)
#define bvec_virt(b) ((b)->p)
#define rq_for_each_segment(b, r, it) for ((it).i = 0; (it).i < (r)->nr && ((b) = (r)->bv[(it).i], 1); (it).i++)
#define blk_mq_start_request(r) (void)(r)
#define blk_mq_end_request(r, s) do { (r)->status = (s); (r)->done++; } while (0)
#define blk_queue_disable_discard(q) ((q)->no_discard++)
#define blk_queue_disable_write_zeroes(q) ((q)->no_zeroes++)
#define blk_mq_alloc_tag_set(t) 0
#define blk_mq_free_tag_set(t) (void)(t)
#define IS_ERR(p) ((p) == NULL)
#define PTR_ERR(p) (-ENOMEM)
#define blkdev_compat_ptr_ioctl NULL
#define disk_openers(d) 0
#define del_gendisk(d) (void)(d)
#define put_disk(d) (void)(d)
#define set_capacity(d, n) ((d)->cap = (n))
#define set_disk_ro(d, r) ((d)->ro = (r))
#define device_add_disk(p, d, g) ((void)(g), 0)
#define dev_to_disk(d) ((struct gendisk *)0)
#define register_blkdev(m, n) 0
static inline struct gendisk *alloc_disk(const struct queue_limits *l, void *data)
{
	struct gendisk *d = calloc(1, sizeof(*d));

	d->q = calloc(1, sizeof(*d->q));
	d->q->lim = *l;
	d->q->queuedata = data;
	return d;
}
#define blk_mq_alloc_disk(set, l, data) alloc_disk(l, data)

#define ATA_ID_WORDS 256
enum { ATA_ID_CYLS = 1, ATA_ID_HEADS = 3, ATA_ID_SECTORS = 6 };
#define HDIO_GET_IDENTITY 0x030d
#define CDROMVOLREAD 0x5313
struct cdrom_volctrl { unsigned char channel0, channel1, channel2, channel3; };
#define copy_to_user(d, s, n) (memcpy(d, s, n), 0)
#define copy_from_user(d, s, n) (memcpy(d, s, n), 0)

struct mc_device { struct list_head list; char *name; int (*config)(char *, char **); int (*get_config)(char *, char *, int, char **);
	int (*id)(char **, int *, int *); int (*remove)(int, char **); };
#define mconsole_register_dev(d) (void)(d)
#define CONFIG_CHUNK(str, size, current, chunk, end) ((void)(str), (void)(current))

#define IRQ_HANDLED 1
#define UBD_IRQ 4
#define UM_IRQ_ALLOC -1
// the I/O thread's pipe, and that of the thread for FLUSH (patch 0235)
extern int irq_fd, flush_irq_fd;
extern irqreturn_t (*irq_handler)(int, void *), (*flush_irq_handler)(int, void *);
#define um_request_irq(irq, fd, type, fn, flags, name, dev) ((irq) == UBD_IRQ ? (irq_fd = (fd), irq_handler = (fn), 0) : (flush_irq_fd = (fd), flush_irq_handler = (fn), 0))
