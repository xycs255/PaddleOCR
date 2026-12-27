/*
 * 仓库文件的检查（asm/um_direct_store.h，真代码）。
 *  store_test fuzz            自己造一份仓库：好的要收；每处改一个字节、截短、加长都不收；
 *                             校验和重新算对、但内容不通的（越界、乱序、重叠的表……）也不收
 *  store_test sample <目录>   App 那边生成的样例：和原镜像、expect.txt 一条一条对
 */
#include "mock.h"
#include "store.inc"

static u8 *buf; static size_t len;
static struct um_ds_header *H;
#define IM ((struct um_ds_image *) (buf + H->image_off))
#define FI ((struct um_ds_file *) (buf + H->file_off))
#define CR ((u32 *) (buf + H->crc_off))

static const char *check(size_t n) { const char *w = um_ds_check_header((void *) buf, n); return w ? w : um_ds_check_tables(buf); }
static void seal(void)
{
	H->image_crc = um_ds_crc(IM, H->image_count * 256); H->file_crc = um_ds_crc(FI, H->file_count * 64);
	H->crc_crc = um_ds_crc(CR, H->page_count * 4); H->header_crc = um_ds_crc(H, 4092);
}
static void make(void)
{
	static const int npages[] = { 3, 1, 5, 2, 4 };
	unsigned i, at = 0, pages = 15;

	free(buf); len = 8192 + pages * 4096; buf = aligned_alloc(4096, len); memset(buf, 0, len); H = (void *) buf;
	memcpy(H->magic, "UMDSTORE", 8); H->version = 1; H->header_size = H->page_size = 4096; H->total_size = len;
	H->image_count = 2; H->file_count = 5; H->image_off = 4096; H->file_off = 4096 + 512; H->crc_off = H->file_off + 320;
	H->page_count = pages; H->data_off = 8192;
	for (i = 0; i < 2; i++) { IM[i].fs_type = 1 + i; IM[i].flags = !i; IM[i].first_file = i ? 3 : 0; IM[i].file_count = i ? 2 : 3; IM[i].fs_size = 1 << 20; memset(IM[i].id, 7 + i, 32); strcpy(IM[i].name, i ? "b" : "a"); }
	for (i = 0; i < 5; i++) { FI[i].ino = 100 + i * 3; FI[i].size = npages[i] * 4096 - i * 10; FI[i].data_off = 8192 + at * 4096; at += npages[i]; }
	for (i = 0; i < pages; i++) { for (int k = 0; k < 4096; k++) buf[8192 + i * 4096 + k] = i * 31 + k; CR[i] = um_ds_crc(buf + 8192 + i * 4096, 4096); }
	seal();
}
static void no(const char *what) { seal(); if (!check(len)) die("收了一份坏仓库：%s", what); make(); }

static void fuzz(void)
{
	size_t i, tables;
	const char *w;

	if (um_ds_crc(memset(malloc(4096), 0, 4096), 4096) != 0xc71c0011U) die("零页的 CRC");
	make(); w = check(len); if (w) die("不收一份好仓库：%s", w);
	tables = H->crc_off + H->page_count * 4;
	for (i = 0; i < tables; i++) {
		buf[i] ^= 1 << rnd(8);
		if (!check(len)) die("头和表里改了第 %zu 字节，没发现", i);
		make();
	}
	for (i = 0; i < len; i += 1 + rnd(97)) if (!check(i)) die("截到 %zu 字节还收", i);
	if (!check(len + 4096)) die("后面多一页还收");
	/* 校验和都对，内容不通 */
	H->version = 2; no("版本"); H->flags = 1; no("头的 flags"); H->page_size = 16384; no("页大小");
	H->zero[2000] = 1; no("头的空处"); H->image_count = 257; no("镜像数"); 
	H->file_count = 6; no("文件数比镜像说的多"); H->page_count = 14; no("页数"); H->page_count = ~0ULL; H->header_crc = um_ds_crc(H, 4092); if (!check(len)) die("页数绕回去"); make();
	H->data_off = 4096; no("数据压着表"); H->crc_off = H->file_off; no("表重叠"); H->file_off += 4; no("没对齐");
	H->image_off = ~0ULL - 255; H->header_crc = um_ds_crc(H, 4092); if (!check(len)) die("偏移绕回去"); make();
	IM[0].fs_type = 3; no("文件系统"); IM[1].flags = 4; no("镜像 flags"); IM[1].name[63] = 'x'; no("名字没结尾");
	IM[0].zero1[100] = 1; no("镜像的空处"); IM[1].first_file = 2; no("镜像不相接"); IM[1].file_count = 1; no("剩下一个文件"); IM[1].file_count = ~0U; no("文件数绕回去");
	FI[1].ino = FI[0].ino; no("inode 号重复"); FI[2].ino = 1; no("inode 号乱序"); FI[4].size += 4096; no("文件越过末尾"); FI[4].size = ~0ULL; no("大小绕回去");
	FI[0].size = 0; no("空文件"); FI[3].data_off += 512; no("数据没对齐"); FI[3].data_off = 4096; no("数据指着表"); FI[3].data_off = len; no("数据在末尾外"); FI[0].flags = 1; no("文件 flags");
	/* 另一个镜像里可以有更小的 inode 号；两个文件可以共用数据 */
	FI[3].ino = 1; FI[1].data_off = FI[0].data_off; seal(); w = check(len); if (w) die("不收一份好仓库（共用数据）：%s", w); make();
	/* 找镜像 */
	u8 id[32]; memset(id, 7, 32);
	if (um_ds_find_image(buf, 1, id, 1 << 20) != 0) die("找不到镜像");
	if (um_ds_find_image(buf, 2, id, 1 << 20) != -1 || um_ds_find_image(buf, 1, id, 1 << 19) != -1) die("认错镜像");
	id[31] ^= 1; if (um_ds_find_image(buf, 1, id, 1 << 20) != -1) die("认错镜像（id）"); id[31] ^= 1;
	IM[1] = IM[0]; if (um_ds_find_image(buf, 1, id, 1 << 20) != -2) die("两个一样的镜像，挑了一个"); make();
	/* 系统调用指令 */
	u32 *p = calloc(1, 4096);
	for (i = 0; i < 1024; i++) { p[i] = 0xd4000001; if (!um_ds_has_svc(p)) die("第 %zu 个字是 svc，没看见", i); p[i] = 0xd4000021; if (um_ds_has_svc(p)) die("svc #1 当成了 svc #0"); p[i] = 0; }
	((u8 *) p)[2] = 1; ((u8 *) p)[5] = 0xd4; if (um_ds_has_svc(p)) die("没对齐的不算");
	puts("ok   仓库检查：改字节、截短、内容不通的都不收");
}

static u8 *slurp(const char *d, const char *n, size_t *l)
{
	char p[600]; struct stat st; int fd; u8 *b;

	snprintf(p, sizeof(p), "%s/%s", d, n); fd = open(p, O_RDONLY);
	if (fd < 0 || fstat(fd, &st)) return NULL;
	b = aligned_alloc(4096, ALIGN(st.st_size + 4096, 4096)); memset(b, 0, ALIGN(st.st_size + 4096, 4096));
	if (read(fd, b, st.st_size) != st.st_size) die("读 %s", p);
	close(fd); *l = st.st_size; return b;
}

static void sample(const char *dir)
{
	unsigned i, k, lines = 0, strong = 0, shared = 0, exact = 0, big = 0, ino32 = 0, ino64 = 0;
	const char *w;
	char *txt, *s;
	size_t n;

	buf = slurp(dir, "store.bin", &len); if (!buf) die("没有 %s/store.bin", dir);
	H = (void *) buf; w = check(len); if (w) die("样例的仓库：%s", w);
	for (i = 0; i < H->page_count; i++) if (um_ds_crc(buf + H->data_off + i * 4096UL, 4096) != CR[i]) die("第 %u 页的 CRC", i);
	for (i = 0; i < H->image_count; i++) {
		char name[40]; u8 *img, id[32]; u64 size; size_t l;

		snprintf(name, sizeof(name), "img%u.%s", i, IM[i].fs_type == 1 ? "erofs" : "ext4");
		img = slurp(dir, name, &l); if (!img) die("没有 %s", name);
		sha256(img, 4096, id);
		if (IM[i].fs_type == 1) size = (u64) *(u32 *) (img + 1024 + 36) << img[1024 + 12];
		else size = ((u64) *(u32 *) (img + 1024 + 4) | (u64) *(u32 *) (img + 1024 + 0x150) << 32) << (10 + *(u32 *) (img + 1024 + 24));
		int at = um_ds_find_image(buf, IM[i].fs_type, id, size);
		if (at != (int) i && at != -2) die("%s：按内核的算法认成 %d（大小 %llu）", name, at, (unsigned long long) size);
		printf("     %s：%s，%s，%u 个文件\n", name, IM[i].name, at == -2 ? "和别的分不清，内核不用" : IM[i].flags & 1 ? "strong" : "weak", IM[i].file_count);
		strong |= 1 << (IM[i].flags & 1);
		for (k = IM[i].first_file; k < IM[i].first_file + IM[i].file_count; k++) {
			if (IM[i].fs_type == 1) {	/* 磁盘上的 inode：fs/erofs/data.c 的 erofs_um_direct_crc() 算的就是它 */
				u8 *d = img + ((u64) *(u32 *) (img + 1024 + 40) << img[1024 + 12]) + FI[k].ino * 32;
				unsigned isz = d[0] & 1 ? 64 : 32;
				u64 fsz = isz == 64 ? *(u64 *) (d + 8) : *(u32 *) (d + 8);

				if (um_ds_crc(d, isz) != FI[k].inode_crc) die("%s 的 nid %llu：inode 的 CRC", name, (unsigned long long) FI[k].ino);
				if (fsz != FI[k].size) die("%s 的 nid %llu：大小", name, (unsigned long long) FI[k].ino);
				if (isz == 64) ino64++; else ino32++;
			}
			for (unsigned j = 0; j < k; j++) shared += FI[j].data_off == FI[k].data_off;
			exact += !(FI[k].size % 4096); big += FI[k].size >= 1 << 20;
			if (!um_ds_zero(buf + FI[k].data_off + FI[k].size, -FI[k].size & 4095)) die("末页 EOF 之后不是零");
		}
		free(img);
	}
	txt = (char *) slurp(dir, "expect.txt", &n); if (!txt) die("没有 expect.txt");
	for (s = strtok(txt, "\n"); s; s = strtok(NULL, "\n")) {
		unsigned im; unsigned long long ino, size, off; char hex[65]; u8 d[32]; char got[65];

		if (*s == '#') continue;
		if (sscanf(s, "%u %llu %llu %llu %64s", &im, &ino, &size, &off, hex) != 5) die("expect.txt：%s", s);
		if (im >= H->image_count) die("expect.txt 的镜像 %u", im);
		for (k = IM[im].first_file; k < IM[im].first_file + IM[im].file_count && FI[k].ino != ino; k++) ;
		if (k == IM[im].first_file + IM[im].file_count) die("仓库里没有：%s", s);
		sha256(buf + FI[k].data_off, FI[k].size, d);
		for (i = 0; i < 32; i++) sprintf(got + 2 * i, "%02x", d[i]);
		if (FI[k].size != size || FI[k].data_off != off || strcasecmp(got, hex)) die("对不上：%s", s);
		lines++;
	}
	if (lines != H->file_count) die("expect.txt 有 %u 行，仓库有 %u 个文件", lines, H->file_count);
	printf("ok   样例：%u 个文件、%llu 页都对；整页大小的 %u，共用数据的 %u，1 MB 以上的 %u，32/64 字节 inode %u/%u，strong+weak %s\n",
	       lines, (unsigned long long) H->page_count, exact, shared, big, ino32, ino64, strong == 3 ? "都有" : "只有一种");
}

int main(int c, char **v) { if (c == 3) sample(v[2]); else fuzz(); return 0; }
