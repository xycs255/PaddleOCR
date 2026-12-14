/*
 * gpuabi_mkelf.c - host 自检用：造极小的 ELF64 / aarch64 共享库夹具（gpuabi 的 -DGA_SELFTEST 测试用）。
 * 用法：gpuabi_mkelf <输出文件> [键=值 ...]
 *   und=a,b      强未定义符号          weak=a,b     弱未定义符号        def=a,b   已定义（GLOBAL FUNC）
 *   fill=N       再加 N 个已定义符号 fillN_i          needed=libx.so,liby.so    soname=libz.so
 *   ver=NAME:s1+s2   给未定义符号 s1、s2 标 verneed 版本 NAME（可重复，最多 4 个；vn_file 固定 libc.so）
 *   api=N        .note.android.ident 的 api          tls=1   加 PT_TLS         align=N   PT_LOAD p_align（默认 4096）
 *   relr=s|a|p   DT_RELR / DT_ANDROID_RELR / DT_ANDROID_REL                  bindnow=1  DT_FLAGS BIND_NOW   flags1=1 DT_FLAGS_1 NOW
 *   sect=0|1     有没有节头（默认 1）   hash=dt|gnu|none  DT_HASH / DT_GNU_HASH（默认 dt；sect=1 时 none 也行）
 *   mach=x86     e_machine 改成 62
 *   坏夹具：bad=trunc:N（截到 N 字节）| zero:N（N 字节全零）| phnum:N | strsz:N | symoff | name:K（第 K 个符号的 st_name 越界）
 *           | huge（节头里 dynsym 大小 100000 项）| dynoff | shnum:N | nofile（不写文件，退出 0）
 */
#define _GNU_SOURCE
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

typedef uint64_t u64;
typedef uint32_t u32;

static unsigned char B[1 << 20];
static size_t N;
static char str[1 << 16];
static size_t NS = 1;

static size_t addstr(const char *s)
{
	size_t o = NS;
	size_t l = strlen(s) + 1;
	memcpy(str + NS, s, l);
	NS += l;
	return o;
}
static void w16(size_t o, unsigned v) { B[o] = (unsigned char)v; B[o + 1] = (unsigned char)(v >> 8); }
static void w32(size_t o, u32 v) { memcpy(B + o, &v, 4); }
static void w64(size_t o, u64 v) { memcpy(B + o, &v, 8); }
static size_t al8(size_t x) { return (x + 7) & ~(size_t)7; }

struct sy {
	char name[64];
	int kind; /* 0 und 1 weak 2 def */
	int ver;  /* 0 无，1.. = ver 组号 */
};
static struct sy S[4096];
static int nS = 1;

static void addlist(const char *list, int kind)
{
	char *c = strdup(list), *p, *sv;
	for (p = strtok_r(c, ",", &sv); p; p = strtok_r(NULL, ",", &sv)) {
		snprintf(S[nS].name, sizeof(S[nS].name), "%s", p);
		S[nS].kind = kind;
		nS++;
	}
	free(c);
}

int main(int argc, char **argv)
{
	const char *out = argv[1], *needed = NULL, *soname = NULL, *hash = "dt";
	char vername[4][32];
	char *vsyms[4];
	int nver = 0, api = -1, tls = 0, sect = 1, bindnow = 0, flags1 = 0, mach = 183, fill = 0;
	char relr = 0;
	u64 align = 4096;
	long trunc_to = -1, zero_n = -1, strsz_ov = -1, phnum_ov = -1, name_bad = -1, shnum_ov = -1;
	int symoff = 0, huge = 0, dynoff = 0, i;
	size_t o, off_phdr, nph, off_note = 0, off_str, off_sym, off_vsym, off_vneed, off_hash = 0, off_relr = 0, off_dyn, off_sh, total;
	size_t sym_n, ndyn = 0, dsz;
	int ndef_first;
	char *nl[64];
	int nnl = 0;

	if (argc < 2)
		return 2;
	for (i = 2; i < argc; i++) {
		char *k = argv[i], *v = strchr(k, '=');
		if (!v)
			continue;
		*v++ = 0;
		if (!strcmp(k, "und")) addlist(v, 0);
		else if (!strcmp(k, "weak")) addlist(v, 1);
		else if (!strcmp(k, "def")) addlist(v, 2);
		else if (!strcmp(k, "fill")) fill = atoi(v);
		else if (!strcmp(k, "needed")) needed = v;
		else if (!strcmp(k, "soname")) soname = v;
		else if (!strcmp(k, "ver") && nver < 4) {
			char *c = strchr(v, ':');
			if (c) {
				*c++ = 0;
				snprintf(vername[nver], sizeof(vername[0]), "%s", v);
				vsyms[nver++] = c;
			}
		} else if (!strcmp(k, "api")) api = atoi(v);
		else if (!strcmp(k, "tls")) tls = atoi(v);
		else if (!strcmp(k, "align")) align = (u64)strtoull(v, NULL, 10);
		else if (!strcmp(k, "relr")) relr = v[0];
		else if (!strcmp(k, "bindnow")) bindnow = atoi(v);
		else if (!strcmp(k, "flags1")) flags1 = atoi(v);
		else if (!strcmp(k, "sect")) sect = atoi(v);
		else if (!strcmp(k, "hash")) hash = v;
		else if (!strcmp(k, "mach")) mach = strcmp(v, "x86") ? 183 : 62;
		else if (!strcmp(k, "bad")) {
			char *c = strchr(v, ':');
			long n = c ? atol(c + 1) : 0;
			if (c) *c = 0;
			if (!strcmp(v, "trunc")) trunc_to = n;
			else if (!strcmp(v, "zero")) zero_n = n;
			else if (!strcmp(v, "phnum")) phnum_ov = n;
			else if (!strcmp(v, "strsz")) strsz_ov = n;
			else if (!strcmp(v, "symoff")) symoff = 1;
			else if (!strcmp(v, "name")) name_bad = n;
			else if (!strcmp(v, "huge")) huge = 1;
			else if (!strcmp(v, "dynoff")) dynoff = 1;
			else if (!strcmp(v, "shnum")) shnum_ov = n;
		}
	}
	/* ver 标记：S 里按名字找，标 ver 组号（从 1 起） */
	for (i = 0; i < nver; i++) {
		char *c = strdup(vsyms[i]), *p, *sv;
		for (p = strtok_r(c, "+", &sv); p; p = strtok_r(NULL, "+", &sv)) {
			int j;
			for (j = 1; j < nS; j++)
				if (S[j].kind != 2 && !strcmp(S[j].name, p))
					S[j].ver = i + 1;
		}
		free(c);
	}
	for (i = 0; i < fill && nS < 4000; i++) {
		snprintf(S[nS].name, sizeof(S[nS].name), "fill_%d", i);
		S[nS].kind = 2;
		nS++;
	}
	/* 未定义在前、已定义在后 */
	{
		struct sy T[4096];
		int n = 1, kind;
		T[0] = S[0];
		for (kind = 0; kind < 3; kind++)
			for (i = 1; i < nS; i++)
				if (S[i].kind == kind || (kind == 0 && 0))
					T[n++] = S[i];
		memcpy(S, T, sizeof(struct sy) * (size_t)n);
		ndef_first = 1;
		for (i = 1; i < nS; i++)
			if (S[i].kind == 2) {
				ndef_first = i;
				break;
			}
		if (i == nS)
			ndef_first = nS;
	}
	sym_n = (size_t)nS;
	nph = 2 + (api >= 0) + (tls != 0);
	off_phdr = 64;
	o = al8(off_phdr + nph * 56);
	if (api >= 0) {
		off_note = o;
		o += 24;
	}
	/* 字符串 */
	{
		size_t nm_off[4096];
		for (i = 1; i < nS; i++)
			nm_off[i] = addstr(S[i].name);
		size_t nd_off[64];
		size_t so_off = 0, vf_off = 0, vn_off[4] = { 0, 0, 0, 0 };
		if (needed) {
			char *c = strdup(needed), *p, *sv;
			for (p = strtok_r(c, ",", &sv); p && nnl < 64; p = strtok_r(NULL, ",", &sv)) {
				nl[nnl] = strdup(p);
				nd_off[nnl] = addstr(p);
				nnl++;
			}
			free(c);
		}
		if (soname)
			so_off = addstr(soname);
		if (nver) {
			vf_off = addstr("libc.so");
			for (i = 0; i < nver; i++)
				vn_off[i] = addstr(vername[i]);
		}
		off_str = o;
		memcpy(B + o, str, NS);
		o = al8(o + NS);
		off_sym = o;
		for (i = 1; i < nS; i++) {
			size_t e = off_sym + (size_t)i * 24;
			u32 nm = (u32)nm_off[i];
			if (name_bad == i)
				nm = 0x7ffffff0u;
			w32(e, nm);
			B[e + 4] = (unsigned char)((S[i].kind == 1 ? 2 : 1) << 4 | 2);
			w16(e + 6, S[i].kind == 2 ? 1 : 0);
			if (S[i].kind == 2)
				w64(e + 8, 0x1000 + (u64)i * 16);
		}
		o = al8(off_sym + sym_n * 24);
		off_vsym = o;
		off_vneed = 0;
		if (nver) {
			for (i = 1; i < nS; i++)
				w16(off_vsym + (size_t)i * 2, S[i].ver ? (unsigned)(S[i].ver + 1) : 1u);
			o = al8(off_vsym + sym_n * 2);
			off_vneed = o;
			/* 一个 Verneed，vn_cnt = nver 个 Vernaux */
			w16(o, 1);
			w16(o + 2, (unsigned)nver);
			w32(o + 4, (u32)vf_off);
			w32(o + 8, 16);
			w32(o + 12, 0);
			for (i = 0; i < nver; i++) {
				size_t a = o + 16 + (size_t)i * 16;
				w32(a, 0x1234u + (u32)i);
				w16(a + 6, (unsigned)(i + 2));
				w32(a + 8, (u32)vn_off[i]);
				w32(a + 12, i + 1 < nver ? 16 : 0);
			}
			o = al8(o + 16 + (size_t)nver * 16);
		}
		if (!strcmp(hash, "dt")) {
			off_hash = o;
			w32(o, 1);
			w32(o + 4, (u32)sym_n);
			o = al8(o + 12 + sym_n * 4);
		} else if (!strcmp(hash, "gnu")) {
			size_t nd = sym_n - (size_t)ndef_first;
			off_hash = o;
			w32(o, 1);                      /* nbuckets */
			w32(o + 4, (u32)ndef_first);    /* symoffset */
			w32(o + 8, 1);                  /* bloom_size */
			w32(o + 12, 0);                 /* bloom_shift */
			w64(o + 16, ~0ULL);             /* bloom */
			w32(o + 24, nd ? (u32)ndef_first : 0u);
			for (i = 0; (size_t)i < nd; i++)
				w32(o + 28 + (size_t)i * 4, (size_t)i + 1 == nd ? 1u : 0u);
			o = al8(o + 28 + nd * 4);
		}
		if (relr) {
			off_relr = o;
			o += 8;
		}
		off_dyn = o;
		{
			size_t d = off_dyn;
#define DY(t, v) do { w64(d, (u64)(t)); w64(d + 8, (u64)(v)); d += 16; ndyn++; } while (0)
			for (i = 0; i < nnl; i++)
				DY(1, nd_off[i]);
			if (soname)
				DY(14, so_off);
			DY(5, off_str);
			DY(6, symoff ? 0x40000000u : off_sym);
			DY(10, strsz_ov >= 0 ? (u64)strsz_ov : NS);
			if (!strcmp(hash, "dt"))
				DY(4, off_hash);
			else if (!strcmp(hash, "gnu"))
				DY(0x6ffffef5, off_hash);
			if (nver) {
				DY(0x6ffffff0, off_vsym);
				DY(0x6ffffffe, off_vneed);
				DY(0x6fffffff, 1);
			}
			if (relr == 's') {
				DY(36, off_relr);
				DY(35, 8);
				DY(37, 8);
			} else if (relr == 'a') {
				DY(0x6fffe000, off_relr);
				DY(0x6fffe001, 8);
			} else if (relr == 'p') {
				DY(0x6000000f, off_relr);
				DY(0x60000010, 8);
			}
			if (bindnow)
				DY(30, 8);
			if (flags1)
				DY(0x6ffffffb, 1);
			DY(0, 0);
#undef DY
			dsz = d - off_dyn;
			o = d;
		}
	}
	total = al8(o);
	off_sh = total;
	/* 节头：null, .dynsym, .dynstr */
	if (sect) {
		unsigned char *s1 = B + off_sh + 64, *s2 = B + off_sh + 128;
		w32((size_t)(s1 - B), 0);
		w32((size_t)(s1 - B) + 4, 11);
		w64((size_t)(s1 - B) + 16, off_sym);
		w64((size_t)(s1 - B) + 24, off_sym);
		w64((size_t)(s1 - B) + 32, huge ? 100000ULL * 24 : sym_n * 24);
		w64((size_t)(s1 - B) + 56, 24);
		w32((size_t)(s2 - B) + 4, 3);
		w64((size_t)(s2 - B) + 24, off_str);
		w64((size_t)(s2 - B) + 32, NS);
		o = off_sh + 192;
	}
	/* ELF 头 */
	memcpy(B, "\177ELF", 4);
	B[4] = 2;
	B[5] = 1;
	B[6] = 1;
	w16(16, 3);
	w16(18, (unsigned)mach);
	w32(20, 1);
	w64(32, off_phdr);
	w64(40, sect ? off_sh : 0);
	w16(52, 64);
	w16(54, 56);
	w16(56, phnum_ov >= 0 ? (unsigned)phnum_ov : (unsigned)nph);
	w16(58, 64);
	w16(60, sect ? (unsigned)(shnum_ov >= 0 ? shnum_ov : 3) : 0);
	/* 程序头 */
	{
		size_t p = off_phdr;
		w32(p, 1); w32(p + 4, 5); w64(p + 8, 0); w64(p + 16, 0); w64(p + 24, 0); w64(p + 32, total); w64(p + 40, total); w64(p + 48, align);
		p += 56;
		w32(p, 2); w32(p + 4, 6); w64(p + 8, dynoff ? 0x7fff0000u : off_dyn); w64(p + 16, off_dyn); w64(p + 24, off_dyn); w64(p + 32, dsz); w64(p + 40, dsz); w64(p + 48, 8);
		p += 56;
		if (api >= 0) {
			w32(p, 4); w32(p + 4, 4); w64(p + 8, off_note); w64(p + 16, off_note); w64(p + 24, off_note); w64(p + 32, 24); w64(p + 40, 24); w64(p + 48, 4);
			p += 56;
		}
		if (tls) {
			w32(p, 7); w32(p + 4, 4); w64(p + 8, 0); w64(p + 16, 0); w64(p + 24, 0); w64(p + 32, 0); w64(p + 40, 16); w64(p + 48, 8);
		}
	}
	if (api >= 0) {
		w32(off_note, 8);
		w32(off_note + 4, 4);
		w32(off_note + 8, 1);
		memcpy(B + off_note + 12, "Android\0", 8);
		w32(off_note + 20, (u32)api);
	}
	N = sect ? o : total;
	if (zero_n >= 0) {
		memset(B, 0, (size_t)zero_n);
		N = (size_t)zero_n;
	}
	if (trunc_to >= 0 && (size_t)trunc_to < N)
		N = (size_t)trunc_to;
	{
		FILE *f = fopen(out, "wb");
		if (!f)
			return 1;
		fwrite(B, 1, N, f);
		fclose(f);
	}
	for (i = 0; i < nnl; i++)
		free(nl[i]);
	return 0;
}
