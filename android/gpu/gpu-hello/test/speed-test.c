/* speed.h（分块快不快）里算数、下结论的那几个函数：不碰驱动，直接填好每帧几毫秒，看它怎么说。check.sh 编了就跑。
   speed-test <驱动> [目录]：另外把三样各画一帧，看是不是真画上了东西；给了目录就存成 PPM，给人看像不像界面。 */
#define main gpu_hello_main
#include "../gpu-hello.c"
#undef main

static int bad_n;
#define CHECK(x, ...) do { if (!(x)) bad_n++, printf("FAIL %s：", #x), printf(__VA_ARGS__), puts(""); } while (0)
static float F[2][SP_ROUNDS][SP_MAXF];
static int N[2][SP_ROUNDS];

/* 每轮各画 n 帧，那一轮都是这么多毫秒 */
static void fill_in(const float *gm, const float *sys, int n)
{
	for (int m = 0; m < 2; m++)
		for (int k = 0; k < SP_ROUNDS; k++) {
			N[m][k] = n;
			for (int i = 0; i < n; i++)
				F[m][k][i] = (m == SP_GMEM ? gm : sys)[k];
		}
}
static struct sp_sum sum(void)
{
	struct sp_sum s;
	sp_sum_up(&s, (const float(*)[SP_ROUNDS][SP_MAXF])F, (const int(*)[SP_ROUNDS])N);
	return s;
}
static void want(const char *what, int say, int gain, int noise, const float *gm, const float *sys)
{
	struct sp_sum s;
	fill_in(gm, sys, 50);
	s = sum();
	CHECK(s.say == say && sp_round(s.gain) == gain && sp_round(s.noise) == noise, "%s：say=%s gain=%.1f noise=%.1f，应为 %s %d %d", what, sp_says[s.say], s.gain, s.noise,
	      sp_says[say], gain, noise);
}

static void numbers(void)
{
	float v[11] = { 9, 1, 8, 2, 7, 3, 6, 4, 5, 10, 100 };
	struct sp_sum s;
	CHECK(sp_median(v, 9) == 5, "九个数的中位数 %.1f", sp_median(v, 9));
	CHECK(sp_median(v, 10) == 5.5f, "十个数的中位数 %.2f", sp_median(v, 10));
	CHECK(sp_pct(v, 10, 90) == 9, "十个数的 90 分位 %.1f", sp_pct(v, 10, 90));
	CHECK(sp_pct(v, 11, 90) == 10 && sp_pct(v, 11, 100) == 100, "十一个数的 90 分位 %.1f：最大的那个不该挤进来", sp_pct(v, 11, 90));
	CHECK(sp_pct(v, 1, 90) == 1 && sp_median(v, 1) == 1 && sp_pct(v, 0, 90) == 0 && sp_median(v, 0) == 0, "一个数、没有数");

	want("明显快", SAY_FAST, 30, 3, (float[]){ 7, 7.1f, 6.9f, 7, 7.2f, 6.9f }, (float[]){ 10, 10, 10, 10, 10, 10 });
	want("明显慢", SAY_SLOW, -20, 4, (float[]){ 12, 12.2f, 11.8f, 12, 12, 12 }, (float[]){ 10, 10, 10, 10, 10, 10 });
	want("一样", SAY_SAME, 1, 2, (float[]){ 9.9f, 10, 9.8f, 9.9f, 9.9f, 9.9f }, (float[]){ 10, 10, 10, 10, 10, 10 });
	/* 快一成，可是各轮之间差两成：不许说快 */
	want("晃得比差别大", SAY_UNSURE, 10, 20, (float[]){ 8, 10, 9, 9, 8, 10 }, (float[]){ 10, 10, 10, 10, 10, 10 });
	/* 中位数差不多，可是晃得厉害：不能说「差不多」 */
	want("差别小但是晃", SAY_UNSURE, 0, 20, (float[]){ 9, 11, 10, 10, 9, 11 }, (float[]){ 10, 10, 10, 10, 10, 10 });
	/* 越测越热，两种一起变慢一半：每轮自己比，还是看得出快三成 */
	want("一起变慢", SAY_FAST, 30, 0, (float[]){ 7, 7.7f, 8.4f, 9.1f, 9.8f, 10.5f }, (float[]){ 10, 11, 12, 13, 14, 15 });
	/* 六轮里有一轮反过来 */
	want("有一轮反过来", SAY_UNSURE, 20, 30, (float[]){ 8, 8, 8, 11, 8, 8 }, (float[]){ 10, 10, 10, 10, 10, 10 });

	/* 一帧特别慢的（别的 App 插进来）不影响中位数，90 分位也不影响；一成多的帧慢就要在 90 分位里看到 */
	fill_in((float[]){ 7, 7, 7, 7, 7, 7 }, (float[]){ 10, 10, 10, 10, 10, 10 }, 50);
	F[SP_GMEM][2][7] = 200;
	s = sum();
	CHECK(s.say == SAY_FAST && s.med[SP_GMEM] == 7 && s.p90[SP_GMEM] == 7 && s.over[SP_GMEM] == 1 && s.over[SP_SYSMEM] == 300, "一帧慢：p90=%.1f over=%d/%d", s.p90[SP_GMEM], s.over[0], s.over[1]);
	for (int i = 0; i < 40; i++)
		F[SP_GMEM][i % 6][i / 6] = 9;
	s = sum();
	CHECK(s.med[SP_GMEM] == 7 && s.p90[SP_GMEM] == 9, "一成多的帧慢：med=%.1f p90=%.1f", s.med[SP_GMEM], s.p90[SP_GMEM]);

	/* 一边没画够的那一轮两边都不算；不到五轮不下结论，差得再多也不下 */
	for (int bad = 0; bad < 2; bad++) {
		fill_in((float[]){ 7, 7, 1, 7, 7, 7 }, (float[]){ 10, 10, 10, 10, 10, 10 }, 50);
		N[bad][2] = bad ? 0 : SP_KEEP - 1;
		s = sum();
		CHECK(s.say == SAY_FAST && s.rounds == 5 && s.n[0] == 250 && s.n[1] == 250 && s.med[SP_GMEM] == 7, "五轮：rounds=%d n=%d/%d", s.rounds, s.n[0], s.n[1]);
	}
	N[SP_SYSMEM][0] = 0;
	s = sum();
	CHECK(s.say == SAY_FEW && s.rounds == 4 && sp_round(s.gain) == 30, "四轮：say=%s", sp_says[s.say]);
	memset(N, 0, sizeof(N));
	s = sum();
	CHECK(s.say == SAY_FEW && s.rounds == 0 && s.n[0] == 0 && s.p90[0] == 0, "一帧也没有");

	CHECK(sp_join(SAY_FAST, SAY_SLOW) == SAY_SPLIT && sp_join(SAY_SLOW, SAY_FAST) == SAY_SPLIT, "两种节奏反过来");
	CHECK(sp_join(SAY_FAST, SAY_UNSURE) == SAY_FAST && sp_join(SAY_SLOW, SAY_SAME) == SAY_SLOW, "按 120 帧的说不准，用不停画的");
	CHECK(sp_join(SAY_UNSURE, SAY_FAST) == SAY_UNSURE && sp_join(SAY_FEW, SAY_FAST) == SAY_FEW, "不停画的说不准，就是说不准");
}

/* 三样各画一帧：颜色够多、上下左右都有东西 */
static void pictures(const char *path, const char *dir)
{
	opt_w = 720, opt_h = 1584; /* 1440x3168 的一半：软件渲染要快些 */
	sp = calloc(1, sizeof(*sp));
	if (open_driver(path) || sp_up(0)) {
		CHECK(0, "准备不好：%s", why);
		return;
	}
	for (int s = 0; s < SP_SCENES; s++) {
		static uint8_t seen[1 << 15];
		const int i = 1; /* 不是第 0 帧：动过一点 */
		int colors = 0, flat = 0;
		const uint8_t *px;
		size_t row;
		VkSubresourceLayout l;
		const VkImageSubresource sr = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0 };
		float ms = -1;
		vkGetImageSubresourceLayout(g.dev, P.screen[i].i, &sr, &l);
		if (submit(P.cb[s][i], 0, NULL, 0, NULL, P.fence[i]) || (ms = sp_took(s, i)) <= 0 || for_cpu(&P.mem[i])) {
			CHECK(0, "%s 画不出来：ms=%.3f %s", sp_names[s], ms, why);
			return;
		}
		px = (const uint8_t *)P.mem[i].p + l.offset, row = l.rowPitch;
		memset(seen, 0, sizeof(seen));
		for (unsigned y = 0; y < opt_h; y++)
			for (unsigned x = 0; x < opt_w; x++) {
				const uint8_t *c = px + y * row + x * 4;
				uint8_t *k = &seen[(c[0] >> 3) << 10 | (c[1] >> 3) << 5 | c[2] >> 3];
				colors += !*k, *k = 1;
			}
		/* 分成 8x16 格，一格里全是一种颜色的不能太多 */
		for (unsigned b = 0; b < 128; b++) {
			const unsigned bw = opt_w / 8, bh = opt_h / 16;
			const uint8_t *a = px + b / 8 * bh * row + b % 8 * bw * 4;
			bool same = true;
			for (unsigned y = 0; y < bh && same; y++)
				for (unsigned x = 0; x < bw && same; x++)
					same = !memcmp(a, a + y * row + x * 4, 4);
			flat += same;
		}
		CHECK(colors >= 200 && flat <= 32, "%s 画得太空：%d 种颜色，128 格里 %d 格是一种颜色", sp_names[s], colors, flat);
		if (dir) {
			char f[300];
			FILE *o;
			snprintf(f, sizeof(f), "%s/speed-%s.ppm", dir, sp_names[s]);
			if (!(o = fopen(f, "wb")))
				continue;
			fprintf(o, "P6 %u %u 255\n", opt_w, opt_h);
			for (unsigned y = 0; y < opt_h; y++)
				for (unsigned x = 0; x < opt_w; x++)
					fwrite(px + y * row + x * 4, 1, 3, o);
			fclose(o);
		}
	}
	vkDeviceWaitIdle(g.dev);
}

int main(int argc, char **argv)
{
	numbers();
	if (argc > 1) {
		out_fd = open("/dev/null", O_WRONLY | O_CLOEXEC);
		pictures(argv[1], argc > 2 ? argv[2] : NULL);
	}
	fflush(stdout);
	_exit(bad_n ? 1 : 0); /* 不走驱动的析构 */
}
