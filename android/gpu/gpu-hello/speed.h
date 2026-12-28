/* 分块画（gmem）和直接画到内存（sysmem）谁快（--speed-only，App 里叫「分块快不快」）。只由 gpu-hello.c 包含，在 texels.h 后面。
   只量快慢，不看画面对不对：分块花不花屏由 texels.h 管。也不量电，这里没有地方读得到。

   画三样，都照真的安卓界面来，画到一张和虚拟机屏幕缓冲一样的线性图里：
     list：列表滑动。大底色、十几张卡片，每张一张小图、三行字、一个半透明按钮；上下各一条半透明的栏
     shade：半透明叠很多层。壁纸、应用、压暗、毛玻璃、通知一张叠一张
     blur：模糊。一张大图缩到四分之一、八分之一、十六分之一再放大回来，五个小通道，最后贴回整屏
   每样两种节奏：busy = 不停地交；paced = 一秒 120 帧，画完就歇着，跟真的界面一样。

   怎么比：两种画法各起一个进程（TU_DEBUG 驱动只读一次，用户填的调试词一个也不带，见 sp_worker），一直开着，轮流画，同一时刻只有一个在画。每样每种节奏先后各画一段，
   下一轮先后对调，共 SP_ROUNDS 轮：发热、降频、别的 App 偶尔插进来，两边摊得差不多。每段去掉开头几帧（显卡刚从空闲提速）。
   用时是显卡自己的时间戳：等前面的都完了写一个，画完、缓存也写回内存以后再写一个，不含 CPU。中间要是别的 App 的画面插进来，也算在里面，所以看中位数。
   每帧要画的事先录好，几帧轮着交：两边交的一模一样，CPU 快慢也不掺进来。

   下结论（sp_judge）：每轮各算一次「分块省了百分之几」，各轮最多差几个点就是 noise。noise 不比两种的差别小，就是 unsure，不许说谁快。
   不够 SP_FEWEST 轮就不下结论：轮数少，两边一样快也会碰巧每轮都偏一头（算过，三轮约百分之九，五轮不到百分之一）。
   显卡会变频：按 120 帧画的时候，活少的那种会降频，看着差别变小，甚至反过来。所以总的结论用 busy 的；paced 反过来而且作准的，写 split。 */

enum { SP_ROUNDS = 6, SP_FEWEST = 5, SP_SCENES = 3, SP_SET = 6, SP_FLY = 2, SP_DROP = 8, SP_KEEP = 5, SP_MAXF = 1500, SP_EVEN = 5 };
enum { SP_GMEM, SP_SYSMEM };
enum { SP_BUSY, SP_PACED };
enum { SAY_FEW, SAY_UNSURE, SAY_SAME, SAY_FAST, SAY_SLOW, SAY_SPLIT };
static const char *const sp_says[] = { "few", "unsure", "same", "fast", "slow", "split" };
static const char *const sp_modes[] = { "gmem", "sysmem" }, *const sp_paces[] = { "busy", "paced" }, *const sp_names[] = { "list", "shade", "blur" };
#define SP_PERIOD 8333333 /* 120 Hz，纳秒 */

static int opt_speed, opt_speed_ms = 60000;

/* ---- 统计。这几个函数不碰驱动，test/speed-test.c 单独测 ---- */
static int by_size(const void *a, const void *b) { return (*(const float *)a > *(const float *)b) - (*(const float *)a < *(const float *)b); }
/* 第 pct 百分位，会把 v 排好序 */
static float sp_pct(float *v, int n, int pct)
{
	int k = (n * pct + 99) / 100 - 1;
	if (n < 1)
		return 0;
	qsort(v, (size_t)n, sizeof(*v), by_size);
	return v[k < 0 ? 0 : k];
}
static float sp_median(float *v, int n)
{
	const float hi = sp_pct(v, n, 50);
	return n > 0 && n % 2 == 0 ? (hi + v[n / 2]) / 2 : hi;
}

/* gain：分块每帧少用百分之几，负的是多用；noise：各轮的 gain 最多差几个点 */
struct sp_sum { int say, rounds, n[2], over[2]; float gain, noise, med[2], p90[2], by[2][SP_ROUNDS]; };
/* by：每轮的中位数，头 rounds 轮两边都有 */
static void sp_judge(struct sp_sum *s)
{
	float t[SP_ROUNDS], lo = 1e9f, hi = -1e9f, size;
	s->say = SAY_FEW, s->gain = s->noise = 0;
	for (int m = 0; m < 2; m++) {
		memcpy(t, s->by[m], sizeof(t));
		s->med[m] = sp_median(t, s->rounds);
	}
	if (s->rounds < 1 || s->med[SP_SYSMEM] <= 0)
		return;
	s->gain = (1 - s->med[SP_GMEM] / s->med[SP_SYSMEM]) * 100;
	for (int k = 0; k < s->rounds; k++) {
		const float d = (1 - s->by[SP_GMEM][k] / s->by[SP_SYSMEM][k]) * 100;
		lo = d < lo ? d : lo, hi = d > hi ? d : hi;
	}
	s->noise = hi - lo;
	size = s->gain < 0 ? -s->gain : s->gain;
	if (s->rounds < SP_FEWEST)
		return;
	if (size + s->noise < SP_EVEN)
		s->say = SAY_SAME; /* 差别小，而且准 */
	else if (s->noise >= size || s->gain < lo || s->gain > hi)
		s->say = SAY_UNSURE;
	else
		s->say = s->gain > 0 ? SAY_FAST : SAY_SLOW;
}
/* 一格：n[画法][第几轮] 帧，f 里是每帧几毫秒。哪边没画够的那一轮不算 */
static void sp_sum_up(struct sp_sum *s, const float f[2][SP_ROUNDS][SP_MAXF], const int n[2][SP_ROUNDS])
{
	static float t[SP_ROUNDS * SP_MAXF];
	memset(s, 0, sizeof(*s));
	for (int k = 0; k < SP_ROUNDS; k++) {
		if (n[0][k] < SP_KEEP || n[1][k] < SP_KEEP)
			continue;
		for (int m = 0; m < 2; m++) {
			memcpy(t, f[m][k], (size_t)n[m][k] * sizeof(*t));
			s->by[m][s->rounds] = sp_median(t, n[m][k]);
		}
		s->rounds++;
	}
	for (int m = 0; m < 2; m++) {
		for (int k = 0; k < SP_ROUNDS; k++) {
			if (n[0][k] < SP_KEEP || n[1][k] < SP_KEEP)
				continue;
			for (int i = 0; i < n[m][k]; i++) {
				s->over[m] += f[m][k][i] * 1e6f > SP_PERIOD;
				t[s->n[m]++] = f[m][k][i];
			}
		}
		s->p90[m] = sp_pct(t, s->n[m], 90);
	}
	sp_judge(s);
}
/* 两种节奏合起来说一句：见开头 */
static int sp_join(int busy, int paced)
{
	return (busy == SAY_FAST && paced == SAY_SLOW) || (busy == SAY_SLOW && paced == SAY_FAST) ? SAY_SPLIT : busy;
}

/* ---- 两个进程共用的 ---- */
static struct sp {
	struct { atomic_int st; _Atomic int64_t beat; pid_t pid; char err[120]; int gm, sys, bw, bh; bool linear; } w[2]; /* st：1 准备好了，2 不行。gm、sys：几个通道分块、几个没分 */
	atomic_int want, done; /* 叫谁画第几段，画完了第几段 */
	struct { int mode, scene, pace, round, ms; } job;
	int n[SP_SCENES][2][2][SP_ROUNDS];
	float mhz[SP_SCENES][2][2][SP_ROUNDS]; /* 显卡频率，读不到是 0 */
	float f[SP_SCENES][2][2][SP_ROUNDS][SP_MAXF];
} *sp;

/* ---- 画 ---- */
#define SP_FNS(X) X(CreateQueryPool) X(CmdResetQueryPool) X(CmdWriteTimestamp) X(GetQueryPoolResults)
#define DECL(n) static PFN_vk##n sp_##n;
SP_FNS(DECL)
#undef DECL
struct sp_push { float dst[4], src[4], screen[2], tex[2]; uint32_t mode, pad[3]; float tint[4]; };
static struct {
	float u, h;         /* 一个单位几个像素：都按 1440 宽来写；屏幕高多少单位 */
	VkPipelineLayout pl;
	VkPipeline opaque, over, p; /* p：现在绑的 */
	VkDescriptorSet ds;
	struct img screen[MAXI], small[3];
	struct buf mem[MAXI];
	struct tex text, photo, wall, half[3]; /* wall：先画好的一张整屏的图；half：small 当图来采样 */
	struct buf word;
	VkDescriptorSet word_ds;
	VkCommandBuffer cb[SP_SCENES][SP_SET], c;
	VkFence fence[SP_SET];
	VkQueryPool q;
	uint64_t mask;
	uint32_t w, hh;     /* 正在画的那张多大 */
} P;

enum { INK, PIC, FILL, BLUR };
static struct sp_push sp_look(int mode, const struct tex *t, uint32_t argb)
{
	const float a = (float)(argb >> 24) / 255.0f;
	return (struct sp_push){ .mode = (uint32_t)mode, .screen = { (float)P.w, (float)P.hh }, .tex = { (float)t->im.w, (float)t->im.h }, .src = { 0, 0, (float)t->im.w, (float)t->im.h },
		.tint = { (float)(argb >> 16 & 255) / 255.0f * a, (float)(argb >> 8 & 255) / 255.0f * a, (float)(argb & 255) / 255.0f * a, a } };
}
/* 位置已经是像素 */
static void sp_put(const struct tex *t, const struct sp_push *p, bool over)
{
	const VkPipeline want = over ? P.over : P.opaque;
	if (P.p != want)
		vkCmdBindPipeline(P.c, VK_PIPELINE_BIND_POINT_GRAPHICS, P.p = want);
	if (P.ds != t->ds)
		vkCmdBindDescriptorSets(P.c, VK_PIPELINE_BIND_POINT_GRAPHICS, P.pl, 0, 1, &t->ds, 0, NULL), P.ds = t->ds;
	vkCmdPushConstants(P.c, P.pl, VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT, 0, sizeof(*p), p);
	vkCmdDraw(P.c, 6, 1, 0, 0);
}
static void sp_at(struct sp_push *p, float x, float y, float w, float h)
{
	p->dst[0] = x * P.u, p->dst[1] = y * P.u, p->dst[2] = w * P.u, p->dst[3] = h * P.u;
}
/* 一块颜色，0xAARRGGBB；半透明的才混合 */
static void sp_box(float x, float y, float w, float h, uint32_t argb)
{
	struct sp_push p = sp_look(FILL, &P.photo, argb);
	sp_at(&p, x, y, w, h);
	sp_put(&P.photo, &p, argb >> 24 < 255);
}
/* 一行字：界面也是一行一次画出来的 */
static void sp_text(float x, float y, float w, float h, uint32_t line, uint32_t argb)
{
	struct sp_push p = sp_look(INK, &P.text, argb);
	sp_at(&p, x, y, w, h);
	p.src[1] = (float)(line % 16 * 64), p.src[2] = w * 64 / h < 1024 ? w * 64 / h : 1024, p.src[3] = 64;
	sp_put(&P.text, &p, true);
}
static void sp_pic(const struct tex *t, float x, float y, float w, float h, uint32_t argb)
{
	struct sp_push p = sp_look(PIC, t, argb);
	sp_at(&p, x, y, w, h);
	sp_put(t, &p, argb >> 24 < 255);
}
static void sp_open(struct img *im, uint32_t rgb)
{
	const VkClearValue cv = { .color.float32 = { (float)(rgb >> 16 & 255) / 255.0f, (float)(rgb >> 8 & 255) / 255.0f, (float)(rgb & 255) / 255.0f, 1 } };
	const VkRenderPassBeginInfo bi = { .sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO, .renderPass = g.rp, .framebuffer = im->fb, .renderArea = whole(im), .clearValueCount = 1, .pClearValues = &cv };
	const VkViewport vp = { 0, 0, (float)im->w, (float)im->h, 0, 1 };
	P.p = VK_NULL_HANDLE, P.ds = VK_NULL_HANDLE, P.w = im->w, P.hh = im->h;
	vkCmdBeginRenderPass(P.c, &bi, VK_SUBPASS_CONTENTS_INLINE);
	vkCmdSetViewport(P.c, 0, 1, &vp);
	vkCmdSetScissor(P.c, 0, 1, &bi.renderArea);
}

/* 列表里的一张卡片 */
static void sp_card(float y, uint32_t i)
{
	sp_box(40, y, 1360, 256, 0xFFFFFFFF);
	sp_pic(&P.photo, 72, y + 40, 176, 176, 0xFFFFFFFF);
	sp_text(288, y + 40, 700, 60, i * 3, 0xFF202124);
	sp_text(288, y + 112, 860, 44, i * 3 + 1, 0xFF5F6368);
	sp_text(288, y + 168, 620, 44, i * 3 + 2, 0xFF5F6368);
	sp_box(1160, y + 88, 200, 80, 0x331A73E8);
	sp_text(1190, y + 104, 140, 48, i, 0xFF1A73E8);
}
static void sp_list(struct img *im, int frame)
{
	const float off = (float)(frame * 46 % 280);
	sp_open(im, 0xF1F3F4);
	for (uint32_t i = 0; (float)i * 280 - off < P.h; i++)
		sp_card((float)i * 280 - off, i);
	sp_box(0, 0, 1440, 300, 0xE6F1F3F4);
	sp_text(72, 40, 200, 44, 3, 0xFF202124), sp_text(1100, 40, 260, 44, 4, 0xFF202124), sp_text(72, 160, 600, 88, 5, 0xFF202124);
	sp_box(0, P.h - 260, 1440, 260, 0xE6E8EAED);
	for (int i = 0; i < 4; i++)
		sp_pic(&P.photo, (float)(130 + i * 340), P.h - 220, 96, 96, 0xFFFFFFFF), sp_text((float)(110 + i * 340), P.h - 108, 140, 40, (uint32_t)i + 6, 0xFF202124);
	vkCmdEndRenderPass(P.c);
}
static void sp_shade(struct img *im, int frame)
{
	const float in = (float)(frame * 20);
	sp_open(im, 0);
	sp_pic(&P.wall, 0, 0, 1440, P.h, 0xFFFFFFFF);
	for (uint32_t i = 0; i < 6; i++)
		sp_card(260 + (float)i * 300, i);
	sp_box(0, 0, 1440, P.h, 0x80000000);         /* 压暗 */
	sp_pic(&P.half[0], 0, 0, 1440, P.h, 0xD9FFFFFF); /* 毛玻璃 */
	sp_box(0, 0, 1440, P.h, 0x4DFFFFFF);
	sp_box(0, 0, 1440, P.h, 0x26101418);
	for (uint32_t i = 0; i < 8; i++) { /* 快捷开关 */
		const float x = 48 + (float)(i % 2) * 684, y = 200 + in + (float)(i / 2) * 208;
		sp_box(x, y, 660, 184, i % 3 ? 0x66FFFFFF : 0xB31A73E8);
		sp_pic(&P.photo, x + 40, y + 48, 88, 88, 0xCCFFFFFF);
		sp_text(x + 160, y + 40, 360, 56, i, 0xFF202124), sp_text(x + 160, y + 104, 240, 40, i + 4, 0x99202124);
	}
	for (uint32_t i = 0; 1080 + in + (float)i * 330 < P.h; i++) { /* 通知：影子、底、高光各一层 */
		const float y = 1080 + in + (float)i * 330;
		sp_box(24, y - 12, 1392, 336, 0x1A000000);
		sp_box(48, y, 1344, 306, 0xB3FFFFFF);
		sp_box(48, y, 1344, 100, 0x33FFFFFF);
		sp_pic(&P.photo, 88, y + 40, 96, 96, 0xE6FFFFFF);
		sp_text(220, y + 36, 760, 56, i * 2, 0xFF202124), sp_text(220, y + 110, 1000, 44, i * 2 + 1, 0xCC202124), sp_text(220, y + 170, 900, 44, i * 2 + 7, 0xCC202124);
	}
	vkCmdEndRenderPass(P.c);
}
/* 模糊的一小步：from 整张画到 to */
static void sp_step(const struct tex *from, struct img *to)
{
	struct sp_push p;
	sp_open(to, 0);
	p = sp_look(BLUR, from, 0);
	p.dst[2] = (float)to->w, p.dst[3] = (float)to->h;
	p.tint[0] = 1.5f / (float)from->im.w, p.tint[1] = 1.5f / (float)from->im.h;
	sp_put(from, &p, false);
	vkCmdEndRenderPass(P.c);
}
static void sp_blurs(void)
{
	sp_step(&P.wall, &P.small[0]), sp_step(&P.half[0], &P.small[1]), sp_step(&P.half[1], &P.small[2]);
	sp_step(&P.half[2], &P.small[1]), sp_step(&P.half[1], &P.small[0]);
}
static void sp_blur(struct img *im, int frame)
{
	const float in = (float)(frame * 12);
	sp_blurs();
	sp_open(im, 0);
	sp_pic(&P.half[0], 0, 0, 1440, P.h, 0xFFFFFFFF);
	sp_box(0, 0, 1440, P.h, 0x33FFFFFF);
	for (uint32_t i = 0; i < 12; i++) /* 图标和名字 */
		sp_pic(&P.photo, 120 + (float)(i % 4) * 330, 420 + in + (float)(i / 4) * 380, 200, 200, 0xFFFFFFFF),
			sp_text(120 + (float)(i % 4) * 330, 640 + in + (float)(i / 4) * 380, 200, 44, i, 0xFF202124);
	vkCmdEndRenderPass(P.c);
}

/* ---- 准备 ---- */
/* 填好 now 以后传上去 */
static int sp_upload(struct tex *t, struct buf *b)
{
	const VkBufferImageCopy r = { .imageSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 }, .imageExtent = { t->im.w, t->im.h, 1 } };
	if (new_buf(b, (VkDeviceSize)t->im.w * t->im.h * t->bpp, VK_BUFFER_USAGE_TRANSFER_SRC_BIT))
		return -1;
	memcpy(b->p, t->now, (size_t)t->im.w * t->im.h * t->bpp);
	if (!b->coherent) {
		const VkMappedMemoryRange mr = { .sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE, .memory = b->m, .size = VK_WHOLE_SIZE };
		TRY(vkFlushMappedMemoryRanges(g.dev, 1, &mr));
	}
	img_barrier(P.c, t->im.i, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_GENERAL, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, 0, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);
	vkCmdCopyBufferToImage(P.c, b->b, t->im.i, VK_IMAGE_LAYOUT_GENERAL, 1, &r);
	img_barrier(P.c, t->im.i, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
		    VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
	return 0;
out:
	return -1;
}
static void sp_ink(void)
{
	/* 字：一个字格 40 宽，横竖几笔，一行里长短不一；小图：慢慢变的颜色上面有点细碎 */
	for (uint32_t y = 0; y < 1024; y++)
		for (uint32_t x = 0; x < 1024; x++) {
			const uint32_t s = mix((y / 64 + 1) * 977u + x / 40 * 131u), cx = x % 40, cy = y % 64;
			const bool on = cx > 3 && cx < 36 && cy > 8 && cy < 56 && s % 9 && ((s >> (4 + cy / 10) & 1 && cy % 10 < 5) || (s >> (12 + cx / 9) & 1 && cx % 9 < 4));
			P.text.now[y * 1024 + x] = on ? 255 : 0;
		}
	for (uint32_t y = 0; y < 256; y++)
		for (uint32_t x = 0; x < 256; x++) {
			const uint32_t n = mix(y * 256 + x + 7) >> 28;
			const uint8_t c[4] = { (uint8_t)(40 + x / 2 + n), (uint8_t)(90 + y / 2 + n), (uint8_t)(210 - (x + y) / 4 - n), 255 };
			memcpy(P.photo.now + (y * 256 + x) * 4, c, 4);
		}
}
/* 一张能画的图拿来采样 */
static int sp_sample(struct tex *t, const struct img *im)
{
	t->im = *im, t->bpp = 4;
	return tex_set(t);
}
static int sp_layout(void)
{
	const VkPushConstantRange pr = { VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT, 0, sizeof(struct sp_push) };
	const VkPipelineLayoutCreateInfo pi = { .sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO, .setLayoutCount = 1, .pSetLayouts = &g.dsl_tex, .pushConstantRangeCount = 1, .pPushConstantRanges = &pr };
	/* 模糊、放大要插值 */
	const VkSamplerCreateInfo si = { .sType = VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO, .magFilter = VK_FILTER_LINEAR, .minFilter = VK_FILTER_LINEAR,
		.addressModeU = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE, .addressModeV = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE };
	const VkShaderModule vs = shader(spv_glyph_vert, sizeof(spv_glyph_vert)), fs = shader(spv_speed_frag, sizeof(spv_speed_frag));
	struct pipe_opt po = { .samples = VK_SAMPLE_COUNT_1_BIT };
	if (!vs || !fs)
		goto out;
	TRY(vkCreateSampler(g.dev, &si, NULL, &g.sampler));
	TRY(vkCreatePipelineLayout(g.dev, &pi, NULL, &P.pl));
	if (gfx_pipe(g.rp, P.pl, vs, fs, &po, &P.opaque))
		goto out;
	po.over = true;
	return gfx_pipe(g.rp, P.pl, vs, fs, &po, &P.over);
out:
	return -1;
}
static int sp_clock(void)
{
	VkQueryPoolCreateInfo qi = { .sType = VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO, .queryType = VK_QUERY_TYPE_TIMESTAMP, .queryCount = SP_SCENES * SP_SET * 2 };
	VkQueueFamilyProperties qf[16];
	uint32_t nq = 16;
#define LOAD(n) if (!(sp_##n = (PFN_vk##n)vkGetDeviceProcAddr(g.dev, "vk" #n))) FAILF("err=missing_vk" #n);
	SP_FNS(LOAD)
#undef LOAD
	vkGetPhysicalDeviceQueueFamilyProperties(g.pdev, &nq, qf);
	if (!qf[g.qfam].timestampValidBits || g.props.properties.limits.timestampPeriod <= 0)
		FAILF("reason=no_timestamp");
	P.mask = qf[g.qfam].timestampValidBits >= 64 ? ~0ull : (1ull << qf[g.qfam].timestampValidBits) - 1;
	TRY(sp_CreateQueryPool(g.dev, &qi, NULL, &P.q));
	return 0;
out:
	return -1;
}
/* 录好第 i 帧。不带「只交一次」：要反复交 */
static int sp_record(int scene, int i)
{
	static void (*const how[])(struct img *, int) = { sp_list, sp_shade, sp_blur };
	const VkCommandBufferBeginInfo bi = { .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO };
	const VkMemoryBarrier all = { .sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER, .srcAccessMask = VK_ACCESS_MEMORY_WRITE_BIT, .dstAccessMask = VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT };
	const uint32_t q = (uint32_t)(scene * SP_SET + i) * 2;
	P.c = P.cb[scene][i];
	TRY(vkBeginCommandBuffer(P.c, &bi));
	sp_CmdResetQueryPool(P.c, P.q, q, 2);
	/* 上一帧（可能还在画）完了才开始计时 */
	vkCmdPipelineBarrier(P.c, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, 1, &all, 0, NULL, 0, NULL);
	sp_CmdWriteTimestamp(P.c, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, P.q, q);
	how[scene](&P.screen[i % MAXI], i);
	/* 屏障在 Turnip 里要等到下一个真的活才刷缓存。直接画到内存的，这时还有一些在颜色缓存里没写出去，不算进来就便宜了它：
	   跟一个只写一个数的小活，把它们逼出去，再写时间。两种画法都一样多这一下 */
	vkCmdPipelineBarrier(P.c, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, 1, &all, 0, NULL, 0, NULL);
	fill(P.c, P.word_ds, (struct cpush){ 0, 1, 1, 1 });
	sp_CmdWriteTimestamp(P.c, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, P.q, q + 1);
	TRY(vkEndCommandBuffer(P.c));
	return 0;
out:
	return -1;
}
static int sp_up(int me)
{
	const uint32_t w = opt_w, h = opt_h;
	struct buf up[2] = { { 0 }, { 0 } };
	VkCommandBuffer first;
	P.u = (float)w / 1440, P.h = (float)h / P.u;
	T.pool = g.dpool; /* new_atlas、tex_set 从它里面拿 */
	if (sp_clock() || sp_layout() || new_cmds(&first, 1) || begin(first) || new_atlas(&P.text, VK_FORMAT_R8_UNORM, 1, 1024) || new_atlas(&P.photo, VK_FORMAT_R8G8B8A8_UNORM, 4, 256))
		return -1;
	P.c = first;
	sp_ink();
	if (sp_upload(&P.text, &up[0]) || sp_upload(&P.photo, &up[1]) || new_img(&P.wall.im, w, h) || sp_sample(&P.wall, &P.wall.im) || new_buf(&P.word, 256, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT) ||
	    new_set(&P.word_ds, g.dsl_buf, VK_NULL_HANDLE, P.word.b))
		return -1;
	for (int i = 0; i < 3; i++) {
		const uint32_t sw = w >> (i + 2), sh = h >> (i + 2);
		if (new_img(&P.small[i], sw, sh) || sp_sample(&P.half[i], &P.small[i]))
			return -1;
	}
	sp->w[me].linear = linear_ok(w, h);
	for (int i = 0; i < MAXI; i++) {
		VkSubresourceLayout sl;
		if (sp->w[me].linear ? new_linear(&P.screen[i], &P.mem[i], &sl, w, h, VK_IMAGE_LAYOUT_UNDEFINED) : new_img(&P.screen[i], w, h))
			return -1;
	}
	/* 壁纸和它模糊好的样子，shade 要用 */
	sp_open(&P.wall.im, 0x203040);
	sp_pic(&P.photo, 0, 0, 1440, P.h, 0xFFFFFFFF);
	for (uint32_t i = 0; i < 24; i++)
		sp_box((float)(mix(i) % 1300), (float)(mix(i + 99) % (uint32_t)P.h), 300, 260, 0x60000000u | (mix(i + 7) & 0xFFFFFF));
	vkCmdEndRenderPass(P.c);
	sp_blurs();
	if (run(first, NULL))
		return -1;
	free_buf(&up[0]), free_buf(&up[1]);
	for (int i = 0; i < SP_SET; i++)
		if (new_fence(&P.fence[i]))
			return -1;
	for (int s = 0; s < SP_SCENES; s++) {
		if (new_cmds(P.cb[s], SP_SET))
			return -1;
		for (int i = 0; i < SP_SET; i++)
			if (sp_record(s, i))
				return -1;
	}
	return 0;
}

/* ---- 量一段 ---- */
/* 显卡现在几兆赫。App 不一定读得到 */
static float sp_mhz(void)
{
	static const struct { const char *path; float div; } from[] = { { "/sys/class/kgsl/kgsl-3d0/gpuclk", 1e6f }, { "/sys/class/kgsl/kgsl-3d0/clock_mhz", 1 }, { "/sys/class/kgsl/kgsl-3d0/devfreq/cur_freq", 1e6f } };
	static int fd = -1, k;
	char b[24] = "";
	for (; fd < 0 && k < (int)ARRAY(from); k += fd < 0)
		if ((fd = open(from[k].path, O_RDONLY | O_CLOEXEC)) >= 0 && pread(fd, b, sizeof(b) - 1, 0) <= 0)
			close(fd), fd = -1;
	return fd >= 0 && pread(fd, b, sizeof(b) - 1, 0) > 0 ? strtof(b, NULL) / from[k].div : 0;
}
/* 第 i 帧画完了：几毫秒。小于 0：出错 */
static float sp_took(int scene, int i)
{
	uint64_t t[2] = { 0, 0 };
	TRY(vkWaitForFences(g.dev, 1, &P.fence[i], VK_TRUE, UINT64_MAX));
	TRY(vkResetFences(g.dev, 1, &P.fence[i]));
	TRY(sp_GetQueryPoolResults(g.dev, P.q, (uint32_t)(scene * SP_SET + i) * 2, 2, sizeof(t), t, 8, VK_QUERY_RESULT_64_BIT | VK_QUERY_RESULT_WAIT_BIT));
	return (float)((double)((t[1] - t[0]) & P.mask) * (double)g.props.properties.limits.timestampPeriod / 1e6);
out:
	return -1;
}
static int sp_segment(int me)
{
	const int s = sp->job.scene, p = sp->job.pace, k = sp->job.round;
	const int64_t t0 = now_ns(), len = (int64_t)sp->job.ms * 1000000;
	int64_t next = t0;
	int sent = 0, seen = 0, n = 0, nf = 0;
	float mhz = 0;
	for (;;) {
		const int64_t now = now_ns();
		/* 时间到了就停；画得慢、还没几帧作数的多画一会，最多四倍 */
		const bool stop = now - t0 >= len && (n >= SP_KEEP || now - t0 >= len * 4);
		if (stop && seen == sent)
			break;
		if (stop || sent - seen == SP_FLY) {
			const float ms = sp_took(s, seen % SP_SET);
			if (ms < 0)
				return -1;
			/* 头几帧、头八分之一不算：显卡刚从空闲提速 */
			if (seen++ >= SP_DROP && now - t0 >= len / 8 && n < SP_MAXF) {
				sp->f[s][p][me][k][n++] = ms;
				if (n % 8 == 1) {
					const float f = sp_mhz();
					mhz += f, nf += f > 0;
				}
			}
			atomic_store(&sp->w[me].beat, now_ns());
			continue;
		}
		if (p == SP_PACED) {
			const struct timespec at = { next / 1000000000, next % 1000000000 };
			if (now < next)
				clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &at, NULL);
			else if (now - next > SP_PERIOD)
				next = now; /* 画不过来，漏掉的那几拍不补 */
			next += SP_PERIOD;
		}
		if (submit(P.cb[s][sent % SP_SET], 0, NULL, 0, NULL, P.fence[sent % SP_SET]))
			return -1;
		sent++;
	}
	sp->n[s][p][me][k] = n;
	sp->mhz[s][p][me][k] = nf ? mhz / (float)nf : 0;
	return 0;
}

/* 驱动自己说的（rplog）：几个通道分了块。时间都在录的时候花掉，量的时候它不说话 */
static void sp_log(int me)
{
	static char t[65536];
	size_t n = 0;
	ssize_t r;
	char *l, *e;
	if (log_in < 0)
		return;
	while (n < sizeof(t) - 1 && (r = read(log_in, t + n, sizeof(t) - 1 - n)) > 0)
		n += (size_t)r;
	t[n] = 0;
	dup2(log_out, 2);
	for (l = t; *l; l = e) {
		const char *p;
		int a, b;
		e = strchr(l, '\n');
		e = e ? (*e = 0, e + 1) : l + strlen(l);
		if (!(p = strstr(l, "rp mode="))) {
			dprintf(2, "%s\n", l);
		} else if (strncmp(p + 8, "gmem", 4)) {
			sp->w[me].sys++;
		} else {
			sp->w[me].gm++;
			if (sscanf(p, "rp mode=gmem bins=%dx%d", &a, &b) == 2 && a * b > sp->w[me].bw * sp->w[me].bh)
				sp->w[me].bw = a, sp->w[me].bh = b;
		}
	}
}

static void sp_worker(const char *path, int me) __attribute__((noreturn));
static void sp_worker(const char *path, int me)
{
	int seen = 0;
	char tu[24];
	quiet();
	unsetenv("TU_RB_POKE");
	/* 用户填的词不带：flushall、syncdraw、noubwc 这些对两种画法的影响不一样，忘了清就会量出一个看着很准的错数 */
	snprintf(tu, sizeof(tu), "%s,rplog", sp_modes[me]);
	setenv("TU_DEBUG", tu, 1);
	log_pipe();
	if (open_driver(path) || (g.drv.driverID != VK_DRIVER_ID_MESA_TURNIP && snprintf(why, sizeof(why), "reason=not_turnip") > 0) || sp_up(me)) {
		sp_log(me);
		snprintf(sp->w[me].err, sizeof(sp->w[me].err), "%.119s", why[0] ? why : g.inst ? "err=device" : gipa ? "err=instance" : "err=load");
		atomic_store(&sp->w[me].st, 2);
		_exit(0);
	}
	sp_log(me);
	atomic_store(&sp->w[me].st, 1);
	for (;;) {
		const int want = atomic_load(&sp->want);
		if (want == seen) {
			usleep(500);
			continue;
		}
		seen = want;
		if (sp->job.mode != me)
			continue;
		if (sp_segment(me)) {
			snprintf(sp->w[me].err, sizeof(sp->w[me].err), "%.119s", why);
			atomic_store(&sp->w[me].st, 2);
			_exit(0);
		}
		atomic_store(&sp->done, seen);
	}
}

/* ---- 管事的：自己从不碰驱动 ---- */
/* 等干活的那个：准备好（seq = 0），或者画完第 seq 段。不行：原因写进 err，返回 false */
static bool sp_wait(int m, int seq, char *err, size_t cap)
{
	atomic_store(&sp->w[m].beat, now_ns());
	for (;;) {
		int s = 0;
		/* 先看它还在不在，再看它说了什么：反过来的话，它刚说完就退出会当成崩了 */
		const bool dead = waitpid(sp->w[m].pid, &s, WNOHANG) == sp->w[m].pid;
		if (seq ? atomic_load(&sp->done) == seq : atomic_load(&sp->w[m].st) == 1)
			return true;
		if (atomic_load(&sp->w[m].st) == 2)
			snprintf(err, cap, "%s", sp->w[m].err);
		else if (dead)
			snprintf(err, cap, "err=crash signal=%d", WIFSIGNALED(s) ? WTERMSIG(s) : 0);
		else if (now_ns() - atomic_load(&sp->w[m].beat) > (int64_t)opt_timeout * 1000000000)
			snprintf(err, cap, "err=hang");
		else {
			usleep(500);
			continue;
		}
		return false;
	}
}
static float sp_mean(const float *v)
{
	float s = 0;
	int n = 0;
	for (int k = 0; k < SP_ROUNDS; k++)
		s += v[k], n += v[k] > 0;
	return n ? s / (float)n : 0;
}
static int sp_round(float v) { return (int)(v + (v < 0 ? -0.5f : 0.5f)); } /* %.0f 会写出 -0 */
static size_t sp_list_of(char *b, size_t cap, const float *v, int n)
{
	size_t k = 0;
	for (int i = 0; i < n && k < cap; i++)
		k += (size_t)snprintf(b + k, cap - k, "%s%.2f", i ? "," : "", v[i]);
	return k;
}
/* 打出每一格，再把每样的结论接成一行 */
static int sp_report(char *b, size_t cap)
{
	int sure = 0;
	size_t n = 0;
	b[0] = 0;
	for (int s = 0; s < SP_SCENES; s++) {
		struct sp_sum r[2];
		int say_it;
		for (int p = 0; p < 2; p++) {
			char nm[32], hz[40] = "", by[2][80] = { "", "" };
			const float gf = sp_mean(sp->mhz[s][p][SP_GMEM]), sf = sp_mean(sp->mhz[s][p][SP_SYSMEM]);
			sp_sum_up(&r[p], (const float(*)[SP_ROUNDS][SP_MAXF])sp->f[s][p], (const int(*)[SP_ROUNDS])sp->n[s][p]);
			if (gf > 0 && sf > 0)
				snprintf(hz, sizeof(hz), " mhz=%.0f/%.0f", gf, sf);
			snprintf(nm, sizeof(nm), "speed.%s.%s", sp_names[s], sp_paces[p]);
			say(nm, r[p].say == SAY_FEW ? "SKIP" : "PASS", "say=%s gain=%d noise=%d gm=%.2f/%.2f sys=%.2f/%.2f frames=%d/%d over=%d/%d rounds=%d%s", sp_says[r[p].say], sp_round(r[p].gain), sp_round(r[p].noise),
			    r[p].med[SP_GMEM], r[p].p90[SP_GMEM], r[p].med[SP_SYSMEM], r[p].p90[SP_SYSMEM], r[p].n[0], r[p].n[1], r[p].over[0], r[p].over[1], r[p].rounds, hz);
			if (!r[p].rounds)
				continue;
			for (int m = 0; m < 2; m++)
				sp_list_of(by[m], sizeof(by[m]), r[p].by[m], r[p].rounds);
			strcat(nm, ".by"); /* 每轮的中位数 */
			say(nm, "PASS", "gm=%s sys=%s", by[SP_GMEM], by[SP_SYSMEM]);
		}
		say_it = sp_join(r[SP_BUSY].say, r[SP_PACED].say);
		sure += say_it != SAY_FEW;
		n += (size_t)snprintf(b + n, cap - n, "%s%s=%s", n ? " " : "", sp_names[s], sp_says[say_it]);
		if (say_it == SAY_FAST || say_it == SAY_SLOW)
			n += (size_t)snprintf(b + n, cap - n, ":%d", abs(sp_round(r[SP_BUSY].gain)));
	}
	return sure;
}
static int speed_main(const char *path)
{
	const int64_t t0 = now_ns(), end = t0 + (int64_t)opt_speed_ms * 1000000;
	char err[160] = "", b[160];
	int seq = 0, rounds = 0, sure;
	bool mixed = false;
	sp = mmap(NULL, sizeof(*sp), PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
	if (sp == MAP_FAILED) {
		say("speed", "FAIL", "err=mmap");
		done_line();
		return 1;
	}
	for (int m = 0; m < 2 && !err[0]; m++) {
		const pid_t pid = fork(); /* 别直接写进共用的那块：子进程那头是 0 */
		if (!pid)
			sp_worker(path, m);
		sp->w[m].pid = pid;
		if (sp->w[m].pid < 0)
			snprintf(err, sizeof(err), "err=fork errno=%d", errno);
		else if (sp_wait(m, 0, err, sizeof(err)) && !(m == SP_GMEM ? sp->w[m].gm : sp->w[m].sys))
			snprintf(err, sizeof(err), "reason=not_%s", sp_modes[m]); /* 驱动没照着做，比不了 */
		if (err[0])
			snprintf(err + strlen(err), sizeof(err) - strlen(err), " mode=%s", sp_modes[m]);
		/* 只有一部分照着做：每格的数照样量、照样写，可是不下结论 */
		mixed |= m == SP_GMEM ? sp->w[m].sys > 0 : sp->w[m].gm > 0;
	}
	for (int k = 0; k < SP_ROUNDS && !err[0]; k++) {
		/* 剩下的时间平分；一轮里每段一样长 */
		const int64_t left = end - now_ns(), one = left / ((SP_ROUNDS - k) * SP_SCENES * 4);
		if (k >= SP_FEWEST && left <= 0)
			break;
		for (int i = 0; i < SP_SCENES * 4 && !err[0]; i++) {
			const int s = i / 4, p = i / 2 % 2, m = (i + k + s) % 2; /* 谁先画，换着来 */
			sp->job.mode = m, sp->job.scene = s, sp->job.pace = p, sp->job.round = k, sp->job.ms = one < 50000000 ? 50 : (int)(one / 1000000);
			atomic_store(&sp->want, ++seq);
			if (!sp_wait(m, seq, err, sizeof(err)))
				snprintf(err + strlen(err), sizeof(err) - strlen(err), " mode=%s when=%s.%s", sp_modes[m], sp_names[s], sp_paces[p]);
		}
		rounds += !err[0];
	}
	for (int m = 0; m < 2; m++)
		if (sp->w[m].pid > 0)
			kill(sp->w[m].pid, SIGKILL), waitpid(sp->w[m].pid, NULL, WNOHANG); /* 可能卡在内核里，不等 */
	sure = seq ? sp_report(b, sizeof(b)) : 0;
	if (err[0])
		say("speed", strncmp(err, "reason=", 7) ? "FAIL" : "SKIP", "%s%s%s", err, sure ? " " : "", sure ? b : ""); /* 出事之前量够了的照样说 */
	else if (mixed) /* 分块的那个进程：分了几个、没分几个；然后是不分块的那个 */
		say("speed", "SKIP", "reason=mixed pass=%d/%d,%d/%d rounds=%d ms=%.0f", sp->w[SP_GMEM].gm, sp->w[SP_GMEM].sys, sp->w[SP_SYSMEM].gm, sp->w[SP_SYSMEM].sys, rounds, ms_since(t0));
	else
		say("speed", sure ? "PASS" : "SKIP", "info=%s %s size=%ux%u target=%s bins=%dx%d pass=%d/%d rounds=%d ms=%.0f", sure == SP_SCENES ? "ok" : sure ? "partial" : "few", b, opt_w, opt_h,
		    sp->w[SP_GMEM].linear ? "linear" : "optimal", sp->w[SP_GMEM].bw, sp->w[SP_GMEM].bh, sp->w[SP_GMEM].gm, sp->w[SP_GMEM].sys, rounds, ms_since(t0));
	done_line();
	return atomic_load(&n_fail) ? 1 : 0;
}
