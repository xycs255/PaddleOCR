// 同址内核 M1：入口和出口（arm64）。说明见 m1.c 开头。
//
// 被改写的系统调用点：  svc #0   →   b tramp_N
// 每个改写点一个小跳板（离改写点 ±128MB 以内）：
//   tramp_N:  stp x29, x30, [sp, #-16]!   // 跳板要用 x29/x30，先存在客户栈上（arm64 没有红区，sp 以下本来就可以用）
//             ldr x30, =cohost_entry      // 入口的绝对地址（跳板末尾的 8 字节）
//             adr x29, site_N             // 系统调用点的地址（内核里当 pc 用）
//             blr x30
//             ldp x29, x30, [sp], #16
//             b   site_N + 4
//
// cohost_entry 做的事和真内核入口一样：全部寄存器存进 pt_regs、切到内核栈、切 TLS（tpidr_el0）、
// 置「在内核里」软标志（代替真的屏蔽信号）、查表调用处理函数、出口检查待处理工作（信号、调度）、全部恢复。

#include "m1_layout.h"

    .text
    .p2align 4
    .globl cohost_entry
cohost_entry:
    str     x9, [sp, #-16]!                 // 腾出 x9 放内核数据指针
    adrp    x9, kstate
    add     x9, x9, :lo12:kstate
    stp     x0, x1,   [x9, #KS_REGS + 0*8]
    stp     x2, x3,   [x9, #KS_REGS + 2*8]
    stp     x4, x5,   [x9, #KS_REGS + 4*8]
    stp     x6, x7,   [x9, #KS_REGS + 6*8]
    str     x8,       [x9, #KS_REGS + 8*8]
    stp     x10, x11, [x9, #KS_REGS + 10*8]
    stp     x12, x13, [x9, #KS_REGS + 12*8]
    stp     x14, x15, [x9, #KS_REGS + 14*8]
    stp     x16, x17, [x9, #KS_REGS + 16*8]
    stp     x18, x19, [x9, #KS_REGS + 18*8]
    stp     x20, x21, [x9, #KS_REGS + 20*8]
    stp     x22, x23, [x9, #KS_REGS + 22*8]
    stp     x24, x25, [x9, #KS_REGS + 24*8]
    stp     x26, x27, [x9, #KS_REGS + 26*8]
    str     x28,      [x9, #KS_REGS + 28*8]
    str     x30,      [x9, #KS_RET]          // 回跳板的地址
    str     x29,      [x9, #KS_REGS + 32*8]  // pc = 系统调用点
    ldr     x10, [sp], #16                   // 客户的 x9
    str     x10,      [x9, #KS_REGS + 9*8]
    ldp     x10, x11, [sp]                   // 跳板存的客户 x29、x30
    stp     x10, x11, [x9, #KS_REGS + 29*8]
    add     x10, sp, #16
    str     x10,      [x9, #KS_REGS + 31*8]  // 客户 sp（系统调用那一刻的）
    // 切 TLS、切栈、置软标志
    mrs     x10, tpidr_el0
    str     x10, [x9, #KS_GUEST_TLS]
    ldr     x10, [x9, #KS_KERN_TLS]
    msr     tpidr_el0, x10
    ldr     x10, [x9, #KS_KSTACK]
    mov     sp, x10
    mov     w10, #1
    str     w10, [x9, #KS_IN_KERNEL]
    add     x0, x9, #KS_REGS
    bl      cohost_syscall                   // C：查表、处理，结果写回 regs->x[0]
    adrp    x30, kstate
    add     x30, x30, :lo12:kstate
.Lexit:
    ldr     w9, [x30, #KS_PENDING]           // 出口：有待处理工作（信号、调度）就走慢路径
    cbnz    w9, .Lslow
    str     wzr, [x30, #KS_IN_KERNEL]
    ldr     x9, [x30, #KS_GUEST_TLS]
    msr     tpidr_el0, x9
    ldr     x9, [x30, #KS_REGS + 31*8]
    sub     x9, x9, #16
    mov     sp, x9                           // 回到跳板的栈帧
    ldp     x10, x11, [x30, #KS_REGS + 29*8] // 内核可能改了 x29/x30（比如递送信号），写回跳板的存档
    stp     x10, x11, [sp]
    ldp     x0, x1,   [x30, #KS_REGS + 0*8]
    ldp     x2, x3,   [x30, #KS_REGS + 2*8]
    ldp     x4, x5,   [x30, #KS_REGS + 4*8]
    ldp     x6, x7,   [x30, #KS_REGS + 6*8]
    ldp     x8, x9,   [x30, #KS_REGS + 8*8]
    ldp     x10, x11, [x30, #KS_REGS + 10*8]
    ldp     x12, x13, [x30, #KS_REGS + 12*8]
    ldp     x14, x15, [x30, #KS_REGS + 14*8]
    ldp     x16, x17, [x30, #KS_REGS + 16*8]
    ldp     x18, x19, [x30, #KS_REGS + 18*8]
    ldp     x20, x21, [x30, #KS_REGS + 20*8]
    ldp     x22, x23, [x30, #KS_REGS + 22*8]
    ldp     x24, x25, [x30, #KS_REGS + 24*8]
    ldp     x26, x27, [x30, #KS_REGS + 26*8]
    ldr     x28,      [x30, #KS_REGS + 28*8]
    ldr     x30,      [x30, #KS_RET]
    ret
.Lslow:
    add     x0, x30, #KS_REGS
    bl      cohost_exit_work
    adrp    x30, kstate
    add     x30, x30, :lo12:kstate
    b       .Lexit

// 同一个入口，但用真的 rt_sigprocmask 屏蔽/恢复信号（对照：说明为什么用软标志）
    .p2align 4
    .globl cohost_entry_sigmask
cohost_entry_sigmask:
    stp     x0, x1, [sp, #-64]!
    stp     x2, x3, [sp, #16]
    stp     x8, x30, [sp, #32]
    mov     x0, #0                           // SIG_BLOCK
    adrp    x1, kstate
    add     x1, x1, :lo12:kstate
    add     x2, x1, #KS_OLDMASK
    add     x1, x1, #KS_ALLMASK
    mov     x3, #8
    mov     x8, #135                         // rt_sigprocmask
    svc     #0
    ldp     x2, x3, [sp, #16]
    ldp     x8, x30, [sp, #32]
    ldp     x0, x1, [sp], #64
    str     x30, [sp, #-16]!
    bl      cohost_entry
    ldr     x30, [sp], #16
    stp     x0, x1, [sp, #-64]!
    stp     x2, x3, [sp, #16]
    stp     x8, x30, [sp, #32]
    mov     x0, #2                           // SIG_SETMASK
    adrp    x1, kstate
    add     x1, x1, :lo12:kstate
    add     x1, x1, #KS_OLDMASK
    mov     x2, #0
    mov     x3, #8
    mov     x8, #135
    svc     #0
    ldp     x2, x3, [sp, #16]
    ldp     x8, x30, [sp, #32]
    ldp     x0, x1, [sp], #64
    ret

// bionic 系统调用桩的样子（libc 里 getppid 就是这几条），拷到可执行页里改写。出错分支在模板内部，拷到哪都对。
    .p2align 4
    .globl stub_template, stub_template_end
stub_template:
    mov     x8, #173                         // __NR_getppid
    svc     #0
    cmn     x0, #4095
    cneg    x0, x0, hi
    b.hi    1f
    ret
1:  mov     x0, #-1
    ret
stub_template_end:

// 跳板模板：跳板挨着改写点（b 的 ±128MB 以内），入口可以在任何地方（绝对地址 + blr）。
// 待填：adr 的目标（系统调用点）、b 的目标（系统调用点 + 4）、末尾 8 字节的入口地址
    .p2align 4
    .globl tramp_template, tramp_template_end
tramp_template:
    stp     x29, x30, [sp, #-16]!
    ldr     x30, 1f
    adr     x29, .
    blr     x30
    ldp     x29, x30, [sp], #16
    b       .
1:  .quad   0
tramp_template_end:
