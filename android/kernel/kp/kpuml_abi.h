/* SPDX-License-Identifier: GPL-2.0-or-later */
/*
 * KernelPatch（KP）在 UML 内核里的接口：内核这边（kernel/kpuml.c，按 Linux 头文件编译）和 KP 那边
 * （kpside/uml_start.c + KP 源码，按 KP 自己的头文件独立编译成 kp_blob.o）只靠这个头文件对接。
 *
 * 真手机上 KP 是开机前修补进内核镜像的，自己找符号、改页表、读特权寄存器；UML 内核跑在宿主的用户态，
 * 这些都做不了，也不用做：内核在启动时把需要的东西（符号查找、可执行内存、改代码、结构体偏移……）
 * 通过 kpuml_ops 一次交给 KP。
 *
 * 只用基本类型，两边各自的头文件都能编。
 */
#ifndef _KPUML_ABI_H_
#define _KPUML_ABI_H_

#define KPUML_ABI_VERSION 1

/* task_struct / cred / mm_struct 的字段偏移，内核这边用 offsetof 填，KP 那边拷进它自己的偏移表。
 * 没有的字段填 -1（和 KP 的默认值一样）。 */
struct kpuml_offsets {
	short task_pid, task_tgid, task_thread_pid, task_ptracer_cred, task_real_cred, task_cred, task_comm, task_fs,
		task_files, task_loginuid, task_sessionid, task_seccomp, task_security, task_stack, task_tasks,
		task_mm, task_active_mm;
	short cred_usage, cred_uid, cred_gid, cred_suid, cred_sgid, cred_euid, cred_egid, cred_fsuid, cred_fsgid,
		cred_securebits, cred_cap_inheritable, cred_cap_permitted, cred_cap_effective, cred_cap_bset,
		cred_cap_ambient, cred_user, cred_user_ns, cred_ucounts, cred_group_info, cred_session_keyring,
		cred_process_keyring, cred_thread_keyring, cred_request_key_auth, cred_security, cred_rcu;
	short mm_mmap_base, mm_task_size, mm_pgd, mm_map_count, mm_total_vm, mm_locked_vm, mm_pinned_vm,
		mm_data_vm, mm_exec_vm, mm_stack_vm, mm_start_code, mm_end_code, mm_start_data, mm_end_data,
		mm_start_brk, mm_brk, mm_start_stack, mm_arg_start, mm_arg_end, mm_env_start, mm_env_end;
	int thread_size;
	int stack_end_offset; /* end_of_stack() 相对 task->stack 的偏移（栈向下长：0） */
};

struct kpuml_ops {
	int abi_version;
	unsigned int kver; /* LINUX_VERSION_CODE */

	/* 内核符号 */
	unsigned long (*kallsyms_lookup_name)(const char *name);
	int (*kallsyms_on_each_symbol)(int (*fn)(void *, const char *, unsigned long), void *data);
	void (*printk)(const char *fmt, ...); /* _printk */
	int (*vsnprintf)(char *buf, unsigned long size, const char *fmt, __builtin_va_list args);

	/* 当前任务（UML 的 current 不在 sp_el0 里）和关中断（UML 的「中断」是宿主信号） */
	void *(*get_current_task)(void);
	void (*set_current_task)(void *task); /* KP 的 override_current：临时以别的任务身份运行 */
	unsigned long (*irq_save)(void);          /* 返回值 bit7 = 原来是关着的（和 DAIF.I 一样） */
	void (*irq_restore)(unsigned long flags); /* 按 bit7 恢复 */

	/* 改代码：一组 4 字节写入（地址可以在内核代码段、只读数据段或普通内存），写完刷指令缓存。
	 * 多核时停住其他 CPU 再写。返回 0 成功。 */
	int (*patch_text)(void *addrs[], const unsigned int values[], int cnt);
	void (*flush_icache)(unsigned long start, unsigned long end);

	/* 可读写可执行的内存（KPM 模块的代码和数据、inline hook 的跳板），KP 用 tlsf 自己分 */
	void *pool;
	unsigned long pool_size;

	/* 内核镜像范围（KP 的 kconfig 读取按「相对 kernel_va 的偏移」找 IKCONFIG 数据） */
	unsigned long kernel_va, kernel_size;
	unsigned long kconfig_gz, kconfig_gz_size; /* kernel_config_data（CONFIG_IKCONFIG），没有就 0 */

	struct kpuml_offsets off;
};

/* KP 那边的入口（kp_blob.o 里的符号都加了 kpumlkp_ 前缀） */
int kpumlkp_kpuml_entry(const struct kpuml_ops *ops);
/* SukiSU 的 KPM 桥（和真机上 KP 的 truncate supercall 同一个分发函数）：op 和参数见 SukiSU 的 bridge.h */
long kpumlkp_kpuml_sukisu_call(unsigned long op, unsigned long a1, unsigned long a2, unsigned long a3,
			       unsigned long a4);

#endif
