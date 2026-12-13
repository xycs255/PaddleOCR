/* SPDX-License-Identifier: GPL-2.0 WITH Linux-syscall-note */
/*
 * kgsl_uapi_min.h - 只含 G0A 探针用到的 KGSL（Adreno 内核驱动）用户态接口的最小子集。
 *
 * 来源：OnePlus sm8475 的 5.10 内核树 include/uapi/linux/msm_kgsl.h（Qualcomm 原文，
 *   Copyright (c) 2018-2021, The Linux Foundation. All rights reserved.
 *   Copyright (c) 2022 Qualcomm Innovation Center, Inc. All rights reserved.
 *   License: GPL-2.0 WITH Linux-syscall-note），只摘了用到的常量和结构，字段顺序 / 宽度一字不改。
 * NDK 的 sysroot 没有 <linux/msm_kgsl.h>，所以自带这一份。
 *
 * 云端核对（host gcc 对着 kgsl510.h 与 6.6 头 kgsl66.h 编出的表）：每个 ioctl 号和结构大小都用
 * 文件末尾的 _Static_assert 钉死；手机内核是 6.6（G0A 真机 6.6.89-android15），已核对 6.6 头：
 * 旧编号 / 结构大小 / 字段偏移都不变，仅新增 nr 0x60 READ_CALIBRATED_TIMESTAMPS 与 GETPROPERTY
 * 类型 0x2C-0x32（G0B 补在本文件里）。我们总是「前缀结构 + 清零」。
 *
 * 本文件另有「命令号禁止清单」(KP_FORBIDDEN_NRS)：任何会提交命令、注册事件、建对象的 kgsl ioctl
 * 都不允许从探针发出，两个探针发 kgsl ioctl 前都必须过 kp_nr_forbidden()。G0B 起放行是「按检查」的：
 * 只有 kgsl.sync / kgsl.wait 两项能（通过 kp_nr_forbidden_ex 的 permit 参数）发 0x40/0x42/0x43
 * （SYNCSOURCE_*）与 0x58-0x5c（TIMELINE_*）；全局默认清单不改。
 */
#ifndef KGSL_UAPI_MIN_H
#define KGSL_UAPI_MIN_H

#include <stddef.h>
#include <linux/types.h>
#include <linux/ioctl.h>

#define KGSL_IOC_TYPE 0x09

/* --- context flags --- */
#define KGSL_CONTEXT_NO_GMEM_ALLOC  0x00000002
#define KGSL_CONTEXT_PREAMBLE       0x00000010
#define KGSL_CONTEXT_TYPE_SHIFT     20
#define KGSL_CONTEXT_TYPE_GL        1
#define KGSL_CONTEXT_TYPE_VK        5

/* --- memory flags (struct kgsl_gpumem_alloc_id.flags 是 32 位) --- */
#define KGSL_CACHEMODE_SHIFT        26
#define KGSL_CACHEMODE_WRITECOMBINE 0
#define KGSL_CACHEMODE_UNCACHED     1
#define KGSL_CACHEMODE_WRITETHROUGH 2
#define KGSL_CACHEMODE_WRITEBACK    3
#define KGSL_MEMFLAGS_USE_CPU_MAP   (1ULL << 28)
#define KGSL_MEMTYPE_SHIFT          8
#define KGSL_MEMTYPE_OBJECTANY      0

/* GPUOBJ_IMPORT 的 type（KGSL_USER_MEM_TYPE_DMABUF == ION == 3） */
#define KGSL_USER_MEM_TYPE_ADDR     2   /* USEADDR：blob 若用它，转发层要另做规则（G0B trace.verdict useaddr） */
#define KGSL_USER_MEM_TYPE_DMABUF   3

#define KGSL_UBWC_5_0               5

#define KGSL_GPUMEM_CACHE_CLEAN     (1 << 0)

/* --- GETPROPERTY 的 type --- */
#define KGSL_PROP_DEVICE_INFO            0x1
#define KGSL_PROP_MMU_ENABLE             0x6
#define KGSL_PROP_VERSION                0x8
#define KGSL_PROP_UCHE_GMEM_VADDR        0x13
#define KGSL_PROP_HIGHEST_BANK_BIT       0x17
#define KGSL_PROP_DEVICE_BITNESS         0x18
#define KGSL_PROP_MIN_ACCESS_LENGTH      0x1A
#define KGSL_PROP_UBWC_MODE              0x1B
#define KGSL_PROP_DEVICE_QTIMER          0x20
#define KGSL_PROP_SECURE_BUFFER_ALIGNMENT 0x23
#define KGSL_PROP_SECURE_CTXT_SUPPORT    0x24
#define KGSL_PROP_SPEED_BIN              0x25
#define KGSL_PROP_GAMING_BIN             0x26
#define KGSL_PROP_GPU_MODEL              0x29
#define KGSL_PROP_VK_DEVICE_ID           0x2A
/* 6.6 新增（G0B 补）：sizebytes 必须恰好等于各自的值大小，否则 -EINVAL */
#define KGSL_PROP_GPU_VA64_SIZE          0x2C   /* u64：非 SVM VA 大小，预期 0x4000000000 */
#define KGSL_PROP_IS_RAYTRACING_ENABLED  0x2D
#define KGSL_PROP_IS_FASTBLEND_ENABLED   0x2E
#define KGSL_PROP_UCHE_TRAP_BASE         0x2F   /* u64 */
#define KGSL_PROP_IS_AQE_ENABLED         0x30
#define KGSL_PROP_GPU_SECURE_VA_SIZE     0x31   /* u64 */
#define KGSL_PROP_GPU_SECURE_VA_INUSE    0x32   /* u64 */

struct kgsl_devinfo {
	unsigned int device_id;
	unsigned int chip_id;
	unsigned int mmu_enabled;
	unsigned long gmem_gpubaseaddr;
	unsigned int gpu_id;
	__kernel_size_t gmem_sizebytes;
};

struct kgsl_version {
	unsigned int drv_major;
	unsigned int drv_minor;
	unsigned int dev_major;
	unsigned int dev_minor;
};

struct kgsl_device_getproperty {
	unsigned int type;
	void *value;
	__kernel_size_t sizebytes;
};

struct kgsl_device_waittimestamp_ctxtid {
	unsigned int context_id;
	unsigned int timestamp;
	unsigned int timeout;
};

struct kgsl_drawctxt_create {
	unsigned int flags;
	unsigned int drawctxt_id; /* output */
};

struct kgsl_drawctxt_destroy {
	unsigned int drawctxt_id;
};

struct kgsl_cmdstream_readtimestamp_ctxtid {
	unsigned int context_id;
	unsigned int type;
	unsigned int timestamp; /* output */
};

struct kgsl_gpumem_alloc_id {
	unsigned int id;
	unsigned int flags;
	__kernel_size_t size;
	__kernel_size_t mmapsize;
	unsigned long gpuaddr;
	unsigned long __pad[2];
};

struct kgsl_gpumem_free_id {
	unsigned int id;
	unsigned int __pad;
};

struct kgsl_gpumem_get_info {
	unsigned long gpuaddr;
	unsigned int id;
	unsigned int flags;
	__kernel_size_t size;
	__kernel_size_t mmapsize;
	unsigned long useraddr;
	unsigned long __pad[4];
};

struct kgsl_gpumem_sync_cache {
	unsigned long gpuaddr;
	unsigned int id;
	unsigned int op;
	__kernel_size_t offset;
	__kernel_size_t length;
};

struct kgsl_perfcounter_query {
	unsigned int groupid;
	unsigned int *countables;
	unsigned int count;
	unsigned int max_counters;
	unsigned int __pad[2];
};

struct kgsl_syncsource_destroy {
	unsigned int id;
	unsigned int __pad[3];
};

struct kgsl_gpuobj_free {
	__u64 flags;
	__u64 priv;
	unsigned int id;
	unsigned int type;
	unsigned int len;
};

struct kgsl_gpuobj_info {
	__u64 gpuaddr;
	__u64 flags;
	__u64 size;
	__u64 va_len;
	__u64 va_addr;
	unsigned int id;
};

struct kgsl_gpuobj_import {
	__u64 priv;
	__u64 priv_len;
	__u64 flags;
	unsigned int type;
	unsigned int id;
};

struct kgsl_gpuobj_import_dma_buf {
	int fd;
};

struct kgsl_gpuobj_sync_obj {
	__u64 offset;
	__u64 length;
	unsigned int id;
	unsigned int op;
};

struct kgsl_gpuobj_sync {
	__u64 objs;
	unsigned int obj_len;
	unsigned int count;
};

struct kgsl_fault_report {
	__u64 faultlist;
	__u32 faultnents;
	__u32 faultsize;
	__u32 context_id;
	__u32 padding;
};

/* ---- G0B：syncsource / timeline / calibrated timestamps（6.6 头原样） ---- */
struct kgsl_syncsource_create {
	unsigned int id;
	unsigned int __pad[3];
};

struct kgsl_syncsource_create_fence {
	unsigned int id;
	int fence_fd;
	unsigned int __pad[4];
};

struct kgsl_syncsource_signal_fence {
	unsigned int id;
	int fence_fd;
	unsigned int __pad[4];
};

struct kgsl_timeline_create {
	__u64 seqno;
	__u32 id;
	__u32 padding;
};

struct kgsl_timeline_val {
	__u64 seqno;
	__u32 timeline;
	__u32 padding;
};

#define KGSL_TIMELINE_WAIT_ALL 1
#define KGSL_TIMELINE_WAIT_ANY 2

struct kgsl_timeline_wait {
	__s64 tv_sec;
	__s64 tv_nsec;
	__u64 timelines;
	__u32 count;
	__u32 timelines_size;
	__u32 flags;
	__u32 padding;
};

struct kgsl_timeline_signal {
	__u64 timelines;
	__u32 count;
	__u32 timelines_size;
};

struct kgsl_timeline_fence_get {
	__u64 seqno;
	__u32 timeline;
	int handle;
};

struct kgsl_read_calibrated_timestamps {
	__u64 sources;
	__u64 ts;
	__u64 deviation;
	__u32 count;
	__u32 padding;
};

#define IOCTL_KGSL_DEVICE_GETPROPERTY          _IOWR(KGSL_IOC_TYPE, 0x2,  struct kgsl_device_getproperty)
#define IOCTL_KGSL_DEVICE_WAITTIMESTAMP_CTXTID _IOW(KGSL_IOC_TYPE, 0x7,   struct kgsl_device_waittimestamp_ctxtid)
#define IOCTL_KGSL_DRAWCTXT_CREATE             _IOWR(KGSL_IOC_TYPE, 0x13, struct kgsl_drawctxt_create)
#define IOCTL_KGSL_DRAWCTXT_DESTROY            _IOW(KGSL_IOC_TYPE, 0x14,  struct kgsl_drawctxt_destroy)
#define IOCTL_KGSL_CMDSTREAM_READTIMESTAMP_CTXTID _IOWR(KGSL_IOC_TYPE, 0x16, struct kgsl_cmdstream_readtimestamp_ctxtid)
#define IOCTL_KGSL_GPUMEM_ALLOC_ID             _IOWR(KGSL_IOC_TYPE, 0x34, struct kgsl_gpumem_alloc_id)
#define IOCTL_KGSL_GPUMEM_FREE_ID              _IOWR(KGSL_IOC_TYPE, 0x35, struct kgsl_gpumem_free_id)
#define IOCTL_KGSL_GPUMEM_GET_INFO             _IOWR(KGSL_IOC_TYPE, 0x36, struct kgsl_gpumem_get_info)
#define IOCTL_KGSL_GPUMEM_SYNC_CACHE           _IOW(KGSL_IOC_TYPE, 0x37,  struct kgsl_gpumem_sync_cache)
#define IOCTL_KGSL_PERFCOUNTER_QUERY           _IOWR(KGSL_IOC_TYPE, 0x3A, struct kgsl_perfcounter_query)
#define IOCTL_KGSL_SYNCSOURCE_CREATE           _IOWR(KGSL_IOC_TYPE, 0x40, struct kgsl_syncsource_create)
#define IOCTL_KGSL_SYNCSOURCE_DESTROY          _IOWR(KGSL_IOC_TYPE, 0x41, struct kgsl_syncsource_destroy)
#define IOCTL_KGSL_SYNCSOURCE_CREATE_FENCE     _IOWR(KGSL_IOC_TYPE, 0x42, struct kgsl_syncsource_create_fence)
#define IOCTL_KGSL_SYNCSOURCE_SIGNAL_FENCE     _IOWR(KGSL_IOC_TYPE, 0x43, struct kgsl_syncsource_signal_fence)
#define IOCTL_KGSL_GPUOBJ_FREE                 _IOW(KGSL_IOC_TYPE, 0x46,  struct kgsl_gpuobj_free)
#define IOCTL_KGSL_GPUOBJ_INFO                 _IOWR(KGSL_IOC_TYPE, 0x47, struct kgsl_gpuobj_info)
#define IOCTL_KGSL_GPUOBJ_IMPORT               _IOWR(KGSL_IOC_TYPE, 0x48, struct kgsl_gpuobj_import)
#define IOCTL_KGSL_GPUOBJ_SYNC                 _IOW(KGSL_IOC_TYPE, 0x49,  struct kgsl_gpuobj_sync)
#define IOCTL_KGSL_TIMELINE_CREATE             _IOWR(KGSL_IOC_TYPE, 0x58, struct kgsl_timeline_create)
#define IOCTL_KGSL_TIMELINE_WAIT               _IOW(KGSL_IOC_TYPE, 0x59,  struct kgsl_timeline_wait)
#define IOCTL_KGSL_TIMELINE_QUERY              _IOWR(KGSL_IOC_TYPE, 0x5A, struct kgsl_timeline_val)
#define IOCTL_KGSL_TIMELINE_SIGNAL             _IOW(KGSL_IOC_TYPE, 0x5B,  struct kgsl_timeline_signal)
#define IOCTL_KGSL_TIMELINE_FENCE_GET          _IOWR(KGSL_IOC_TYPE, 0x5C, struct kgsl_timeline_fence_get)
#define IOCTL_KGSL_TIMELINE_DESTROY            _IOW(KGSL_IOC_TYPE, 0x5D,  __u32)
#define IOCTL_KGSL_GET_FAULT_REPORT            _IOWR(KGSL_IOC_TYPE, 0x5E, struct kgsl_fault_report)
#define IOCTL_KGSL_READ_CALIBRATED_TIMESTAMPS  _IOWR(KGSL_IOC_TYPE, 0x60, struct kgsl_read_calibrated_timestamps) /* 6.6 新增 */

/*
 * 禁止清单（G0A 起，G0B 沿用）：这些命令号不管参数多无效，探针都不许发（命令提交 / 事件注册 / 建对象 / 稀疏绑定 / 计数器申请）。
 *   0x32 SETPROPERTY  0x33 TIMESTAMP_EVENT  0x38 PERFCOUNTER_GET  0x3d SUBMIT_COMMANDS
 *   0x40 SYNCSOURCE_CREATE  0x42 SYNCSOURCE_CREATE_FENCE  0x43 SYNCSOURCE_SIGNAL_FENCE
 *   0x45 GPUOBJ_ALLOC  0x4a GPU_COMMAND  0x5f RECURRING_COMMAND
 *   0x54-0x5c  sparse / bind / aux / timeline 创建、等待、查询、信号、fence_get
 * （0x5D TIMELINE_DESTROY 与 0x5E GET_FAULT_REPORT 只用无效参数且只读，不在清单内；
 *  0x07 WAITTIMESTAMP_CTXTID 不再发：老式路径对无效上下文可能触发内核 WARN。）
 *
 * G0B：按检查放行（kp_nr_forbidden_ex 的 permit 参数，调用点显式传，默认 0 = 全禁）：
 *   KP_PERMIT_SYNCSRC  放行 0x40 / 0x42 / 0x43（SYNCSOURCE_CREATE / CREATE_FENCE / SIGNAL_FENCE，纯软件 sync_file）
 *   KP_PERMIT_TIMELINE 放行 0x58-0x5c（TIMELINE_CREATE / WAIT / QUERY / SIGNAL / FENCE_GET，纯软件 timeline）
 *   只有 kgsl.sync / kgsl.wait 两项会传；0x54-0x57（sparse / bind / aux）、0x5f 等永远禁止。
 */
static const unsigned char KP_FORBIDDEN_NRS[] = {
	0x32, 0x33, 0x38, 0x3d, 0x40, 0x42, 0x43, 0x45, 0x4a, 0x5f
};
#define KP_FORBIDDEN_LO 0x54
#define KP_FORBIDDEN_HI 0x5c
#define KP_PERMIT_SYNCSRC  0x1u
#define KP_PERMIT_TIMELINE 0x2u

static inline int kp_nr_forbidden(unsigned int nr)
{
	unsigned int i;
	if (nr >= KP_FORBIDDEN_LO && nr <= KP_FORBIDDEN_HI)
		return 1;
	for (i = 0; i < sizeof(KP_FORBIDDEN_NRS); i++)
		if (KP_FORBIDDEN_NRS[i] == nr)
			return 1;
	return 0;
}

/* 带 permit 的版本：permit=0 时与 kp_nr_forbidden 完全一致 */
static inline int kp_nr_forbidden_ex(unsigned int nr, unsigned int permit)
{
	if ((permit & KP_PERMIT_SYNCSRC) && (nr == 0x40 || nr == 0x42 || nr == 0x43))
		return 0;
	if ((permit & KP_PERMIT_TIMELINE) && nr >= 0x58 && nr <= 0x5c)
		return 0;
	return kp_nr_forbidden(nr);
}

#if defined(__LP64__)
/* ioctl 号：对着 kgsl510.h（host gcc，LP64）核过 */
_Static_assert(IOCTL_KGSL_DEVICE_GETPROPERTY == 0xc0180902u, "GETPROPERTY");
_Static_assert(IOCTL_KGSL_DEVICE_WAITTIMESTAMP_CTXTID == 0x400c0907u, "WAITTIMESTAMP_CTXTID");
_Static_assert(IOCTL_KGSL_DRAWCTXT_CREATE == 0xc0080913u, "DRAWCTXT_CREATE");
_Static_assert(IOCTL_KGSL_DRAWCTXT_DESTROY == 0x40040914u, "DRAWCTXT_DESTROY");
_Static_assert(IOCTL_KGSL_CMDSTREAM_READTIMESTAMP_CTXTID == 0xc00c0916u, "READTIMESTAMP_CTXTID");
_Static_assert(IOCTL_KGSL_GPUMEM_ALLOC_ID == 0xc0300934u, "GPUMEM_ALLOC_ID");
_Static_assert(IOCTL_KGSL_GPUMEM_FREE_ID == 0xc0080935u, "GPUMEM_FREE_ID");
_Static_assert(IOCTL_KGSL_GPUMEM_GET_INFO == 0xc0480936u, "GPUMEM_GET_INFO");
_Static_assert(IOCTL_KGSL_GPUMEM_SYNC_CACHE == 0x40200937u, "GPUMEM_SYNC_CACHE");
_Static_assert(IOCTL_KGSL_PERFCOUNTER_QUERY == 0xc020093au, "PERFCOUNTER_QUERY");
_Static_assert(IOCTL_KGSL_SYNCSOURCE_DESTROY == 0xc0100941u, "SYNCSOURCE_DESTROY");
_Static_assert(IOCTL_KGSL_GPUOBJ_FREE == 0x40200946u, "GPUOBJ_FREE");
_Static_assert(IOCTL_KGSL_GPUOBJ_INFO == 0xc0300947u, "GPUOBJ_INFO");
_Static_assert(IOCTL_KGSL_GPUOBJ_IMPORT == 0xc0200948u, "GPUOBJ_IMPORT");
_Static_assert(IOCTL_KGSL_GPUOBJ_SYNC == 0x40100949u, "GPUOBJ_SYNC");
_Static_assert(IOCTL_KGSL_TIMELINE_DESTROY == 0x4004095du, "TIMELINE_DESTROY");
_Static_assert(IOCTL_KGSL_SYNCSOURCE_CREATE == 0xc0100940u, "SYNCSOURCE_CREATE");
_Static_assert(IOCTL_KGSL_SYNCSOURCE_CREATE_FENCE == 0xc0180942u, "SYNCSOURCE_CREATE_FENCE");
_Static_assert(IOCTL_KGSL_SYNCSOURCE_SIGNAL_FENCE == 0xc0180943u, "SYNCSOURCE_SIGNAL_FENCE");
_Static_assert(IOCTL_KGSL_TIMELINE_CREATE == 0xc0100958u, "TIMELINE_CREATE");
_Static_assert(IOCTL_KGSL_TIMELINE_WAIT == 0x40280959u, "TIMELINE_WAIT");
_Static_assert(IOCTL_KGSL_TIMELINE_QUERY == 0xc010095au, "TIMELINE_QUERY");
_Static_assert(IOCTL_KGSL_TIMELINE_SIGNAL == 0x4010095bu, "TIMELINE_SIGNAL");
_Static_assert(IOCTL_KGSL_TIMELINE_FENCE_GET == 0xc010095cu, "TIMELINE_FENCE_GET");
_Static_assert(IOCTL_KGSL_READ_CALIBRATED_TIMESTAMPS == 0xc0200960u, "READ_CALIBRATED_TIMESTAMPS");
_Static_assert(IOCTL_KGSL_GET_FAULT_REPORT == 0xc018095eu, "GET_FAULT_REPORT");
/* 结构大小 / 字段偏移 */
_Static_assert(sizeof(struct kgsl_devinfo) == 40, "devinfo");
_Static_assert(sizeof(struct kgsl_version) == 16, "version");
_Static_assert(sizeof(struct kgsl_gpumem_alloc_id) == 48, "alloc_id");
_Static_assert(sizeof(struct kgsl_gpumem_get_info) == 72, "get_info");
_Static_assert(sizeof(struct kgsl_gpuobj_info) == 48, "gpuobj_info");
_Static_assert(offsetof(struct kgsl_gpuobj_info, id) == 40, "gpuobj_info.id");
_Static_assert(sizeof(struct kgsl_gpuobj_import) == 32, "gpuobj_import");
_Static_assert(sizeof(struct kgsl_gpuobj_sync_obj) == 24, "sync_obj");
_Static_assert(offsetof(struct kgsl_gpuobj_free, id) == 16, "gpuobj_free.id");
_Static_assert(offsetof(struct kgsl_gpumem_get_info, id) == 8, "get_info.id");
_Static_assert(offsetof(struct kgsl_gpumem_sync_cache, id) == 8, "sync_cache.id");
_Static_assert(offsetof(struct kgsl_perfcounter_query, count) == 16, "perf.count");
_Static_assert(offsetof(struct kgsl_fault_report, context_id) == 16, "fault.context_id");
/* 6.6 头（tab66）：timeline / syncsource / calibrated 结构大小 */
_Static_assert(sizeof(struct kgsl_syncsource_create) == 16, "syncsource_create");
_Static_assert(sizeof(struct kgsl_syncsource_create_fence) == 24, "syncsource_create_fence");
_Static_assert(sizeof(struct kgsl_syncsource_signal_fence) == 24, "syncsource_signal_fence");
_Static_assert(sizeof(struct kgsl_timeline_create) == 16, "timeline_create");
_Static_assert(sizeof(struct kgsl_timeline_val) == 16, "timeline_val");
_Static_assert(sizeof(struct kgsl_timeline_wait) == 40, "timeline_wait");
_Static_assert(sizeof(struct kgsl_timeline_signal) == 16, "timeline_signal");
_Static_assert(sizeof(struct kgsl_timeline_fence_get) == 16, "timeline_fence_get");
_Static_assert(sizeof(struct kgsl_read_calibrated_timestamps) == 32, "read_calibrated_timestamps");
_Static_assert(offsetof(struct kgsl_timeline_wait, timelines) == 16, "timeline_wait.timelines");
_Static_assert(offsetof(struct kgsl_timeline_wait, flags) == 32, "timeline_wait.flags");
_Static_assert(offsetof(struct kgsl_timeline_fence_get, handle) == 12, "timeline_fence_get.handle");
_Static_assert(offsetof(struct kgsl_syncsource_create_fence, fence_fd) == 4, "create_fence.fence_fd");
#endif

#endif /* KGSL_UAPI_MIN_H */
