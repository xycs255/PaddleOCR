// struct kstate 的布局，汇编和 C 共用（m1.c 里有 _Static_assert 核对）
#define KS_REGS       0      // u64 x[31], sp, pc  → 33 个
#define KS_RET        264
#define KS_GUEST_TLS  272
#define KS_KERN_TLS   280
#define KS_KSTACK     288
#define KS_IN_KERNEL  296
#define KS_PENDING    300
#define KS_ALLMASK    304
#define KS_OLDMASK    312
