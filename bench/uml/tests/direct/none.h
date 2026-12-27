/*
 * um_direct 关着时内核里的样子（arch/um/include/asm/um_direct.h、linux/um_direct.h 里没编进去的那一半），给别的测试的
 * 替身用：它们剪的代码里有这些名字，那里没有一页是仓库的。直接映射本身由这个目录的测试管。没有这个功能的内核树用不着，也不碍事。
 */
#define um_direct_mode 0
#define um_direct_live() 0
#define um_direct_pfn(pfn) 0
#define um_direct_pte(pte) 0
#define um_direct_prot(prot, w, x) (prot)
#define um_direct_kaddr(pfn) NULL
#define um_direct_touch(pfn) 0
#define um_direct_drop(mm, addr) 0
#define um_direct_count(what, n) ((void) 0)
#define um_direct_exec_fault(mm, addr) ((void) 0)
