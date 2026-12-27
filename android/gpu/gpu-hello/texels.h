/* 图里的内容会不会坏：对照表（matrix.h）只看渲染通道写到屏幕的位置对不对，这里看「画之前先写好、再采样」的两种图。
     glyph：界面画文字的样子。一张 1024x1024 单通道的字形图加一张小的彩色图，每帧两百来次小块上传（行距、起点都不对齐，内容每帧不同），
            马上按小块画到 1296x2852。三种帧轮着来：整屏重画；读回来只重画不对齐的一条；画到一半再上传、再接着画。
     layer：离屏的透明层。同一块内存反复换着用（先留下别的垃圾），建一张宽度不对齐、高六十来行的图，清成透明、只画一小条，再贴到底图上。
            整个和部分 renderArea，loadOp 的 CLEAR、LOAD、DONT_CARE 都有，只用规范说结果是确定的组合。
   两种都在分块和不分块下各跑一遍，和 CPU 自己合成的底稿逐像素比。坏了就地弄清是图写坏了（where=atlas / layer）还是读的时候出的错
   （where=sample）、还是没让画的地方被盖了（where=outside），再原样重跑、逐个开调试选项重跑。只报情况，没有 FAIL。
   只由 gpu-hello.c 包含，在 matrix.h 后面。

   这是偶尔才出的毛病：全对只能说「这样用、这么久没坏」。哪个选项有用也一样要小心，见 tx_need。

   进程和对照表一样：管事的加载驱动之前就 fork 好，每一项另 fork 一个干活的。 */

enum { TX_W = 1296, TX_H = 2852, ATLAS = 1024, SMALL = 256, TX_RUNS = 16 };
enum { K_GLYPH, K_LAYER };

struct txrun {
	struct mxrun m;
	int kind, gm;   /* gm：强制分块，否则强制不分块 */
	int frames;     /* 画了几帧；坏了就停在那一帧 */
	int64_t until;
	/* 重跑的：好几次合起来算。坏了几次、跑了几次、要画够几帧不坏才算有用 */
	bool retry;
	int hits, runs, need;
};
static struct tx {
	atomic_int n, done;
	int64_t t0;
	struct txrun r[TX_RUNS], tmp; /* tmp：重跑的一次，跑完并进 r 里那一项 */
} *tx;
static struct { pid_t pid; int go; } txp = { -1, -1 };

static int64_t tx_wait_ns(void) { return (int64_t)(opt_glyph_ms / 3 < 750 ? 750 : opt_glyph_ms / 3 > 3000 ? 3000 : opt_glyph_ms / 3) * 1000000; }

/* ---- 伪随机：同样的帧号恒得同样的东西 ---- */
static uint32_t rnd_s;
static uint32_t rnd(uint32_t n)
{
	rnd_s ^= rnd_s << 13, rnd_s ^= rnd_s >> 17, rnd_s ^= rnd_s << 5;
	return (uint32_t)(((uint64_t)rnd_s * n) >> 32);
}
static uint32_t mix(uint32_t v) { v = (v ^ (v >> 15)) * 2246822519u; return v ^ (v >> 13); }

/* ---- 画方块，CPU 那份底稿同时画 ---- */
struct qpush { float dst[4], src[4], screen[2], tex[2]; uint32_t mode; };
/* 给人采样的图，now = 里面现在应该是什么 */
struct tex { struct img im; uint32_t bpp; uint8_t *now; VkDescriptorSet ds; };
/* x0..y1：在屏幕上真画了的那部分（扣掉裁剪范围）；nu：画它的时候这一帧传过几块了 */
struct quad { struct tex *t; int x, y, sx, sy, x0, y0, x1, y1, nu; };
static struct txw {
	VkPipelineLayout pl;
	VkPipeline opaque, over;
	VkRenderPass rp_keep, rp_dc; /* 清成一种颜色但区域以外留着；不管原来的内容 */
	VkDescriptorPool pool;
	/* 画一种颜色时绑的 1x1 小图：着色器总会采样一次，绑正在画的那张就成了边画边读自己，规范不许 */
	struct img blank;
	VkDescriptorSet blank_ds;
	struct img im[MAXI];
	struct buf b[MAXI];
	VkSubresourceLayout sl[MAXI];
	uint32_t *scr[MAXI]; /* 底稿 */
	VkCommandBuffer cb[MAXI], look;
	VkFence fence[MAXI];
	/* 正在录的 */
	VkCommandBuffer c;
	uint32_t *px, pw, ph;
	VkRect2D clip;
	/* 这一帧画了哪些方块，坏了要查是哪个 */
	struct quad q[MAXI][600];
	int nq[MAXI], nu, slot;
	VkRect2D area[MAXI]; /* 这一帧让画的范围，外面的不该动 */
} T;

static uint32_t texel(const struct tex *t, const uint8_t *d, int x, int y)
{
	uint32_t v;
	if (t->bpp == 1)
		return d[(size_t)y * t->im.w + (size_t)x] * 0x010101u | 0xFF000000u;
	memcpy(&v, d + ((size_t)y * t->im.w + (size_t)x) * 4, 4);
	return v;
}

/* t = NULL：一种颜色。over：按透明度叠上去（只用全透明和不透明，结果是准的） */
static void quad(struct tex *t, bool over, int x, int y, int w, int h, int sx, int sy, uint32_t color)
{
	struct qpush p = { { (float)x, (float)y, (float)w, (float)h }, { (float)sx, (float)sy, (float)w, (float)h }, { (float)T.pw, (float)T.ph }, { 1, 1 }, 2 };
	const int x0 = x > T.clip.offset.x ? x : T.clip.offset.x, y0 = y > T.clip.offset.y ? y : T.clip.offset.y,
		  cx = T.clip.offset.x + (int)T.clip.extent.width, cy = T.clip.offset.y + (int)T.clip.extent.height, x1 = x + w < cx ? x + w : cx, y1 = y + h < cy ? y + h : cy;
	if (t)
		p.tex[0] = (float)t->im.w, p.tex[1] = (float)t->im.h, p.mode = t->bpp == 1 ? 0 : 1;
	else
		for (int i = 0; i < 4; i++)
			p.src[i] = (float)(color >> i * 8 & 255) / 255.0f;
	if (x0 >= x1 || y0 >= y1)
		return;
	vkCmdBindPipeline(T.c, VK_PIPELINE_BIND_POINT_GRAPHICS, over ? T.over : T.opaque);
	vkCmdBindDescriptorSets(T.c, VK_PIPELINE_BIND_POINT_GRAPHICS, T.pl, 0, 1, t ? &t->ds : &T.blank_ds, 0, NULL);
	vkCmdPushConstants(T.c, T.pl, VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT, 0, sizeof(p), &p);
	vkCmdDraw(T.c, 6, 1, 0, 0);
	if (T.px == T.scr[T.slot] && T.nq[T.slot] < (int)ARRAY(T.q[0]))
		T.q[T.slot][T.nq[T.slot]++] = (struct quad){ t, x, y, sx, sy, x0, y0, x1, y1, T.nu };
	for (int j = y0; j < y1; j++) {
		uint32_t *d = T.px + (size_t)j * T.pw;
		for (int i = x0; i < x1; i++) {
			const uint32_t v = t ? texel(t, t->now, sx + i - x, sy + j - y) : color;
			if (!over || v >> 24)
				d[i] = v;
		}
	}
}

static uint32_t paint(uint32_t w, uint32_t h, VkRect2D a, uint32_t v)
{
	for (uint32_t y = (uint32_t)a.offset.y; y < (uint32_t)a.offset.y + a.extent.height && y < h; y++)
		for (uint32_t x = (uint32_t)a.offset.x; x < (uint32_t)a.offset.x + a.extent.width && x < w; x++)
			T.px[(size_t)y * w + x] = v;
	return v;
}

/* 开一个渲染通道；load 是 CLEAR 的，底稿那一块也清 */
static void pass_begin(VkRenderPass rp, struct img *im, uint32_t *px, VkRect2D a, uint32_t clear)
{
	VkClearValue cv = { .color.float32 = { (float)(clear & 255) / 255.0f, (float)(clear >> 8 & 255) / 255.0f, (float)(clear >> 16 & 255) / 255.0f, (float)(clear >> 24) / 255.0f } };
	VkRenderPassBeginInfo bi = { .sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO, .renderPass = rp, .framebuffer = im->fb, .renderArea = a, .clearValueCount = 1, .pClearValues = &cv };
	VkViewport vp = { 0, 0, (float)im->w, (float)im->h, 0, 1 };
	T.px = px, T.pw = im->w, T.ph = im->h, T.clip = a;
	if (rp == g.rp || rp == T.rp_keep)
		paint(im->w, im->h, a, clear);
	vkCmdBeginRenderPass(T.c, &bi, VK_SUBPASS_CONTENTS_INLINE);
	vkCmdSetViewport(T.c, 0, 1, &vp);
	vkCmdSetScissor(T.c, 0, 1, &a);
}
static VkRect2D whole(const struct img *im) { return (VkRect2D){ { 0, 0 }, { im->w, im->h } }; }

static int tex_set(struct tex *t)
{
	const VkDescriptorPool keep = g.dpool;
	int r;
	g.dpool = T.pool;
	r = new_set(&t->ds, g.dsl_tex, t->im.v, VK_NULL_HANDLE);
	g.dpool = keep;
	return r;
}

static int tx_pass(VkAttachmentLoadOp load, VkRenderPass *rp)
{
	VkAttachmentDescription ad = { .format = VK_FORMAT_R8G8B8A8_UNORM, .samples = VK_SAMPLE_COUNT_1_BIT, .loadOp = load, .storeOp = VK_ATTACHMENT_STORE_OP_STORE,
		.stencilLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE, .stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE, .initialLayout = VK_IMAGE_LAYOUT_GENERAL,
		.finalLayout = VK_IMAGE_LAYOUT_GENERAL };
	VkAttachmentReference ar = { 0, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL };
	VkSubpassDescription sd = { .pipelineBindPoint = VK_PIPELINE_BIND_POINT_GRAPHICS, .colorAttachmentCount = 1, .pColorAttachments = &ar };
	VkSubpassDependency dep[2] = {
		{ VK_SUBPASS_EXTERNAL, 0, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, VK_ACCESS_MEMORY_WRITE_BIT,
		  VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_COLOR_ATTACHMENT_READ_BIT, 0 },
		{ 0, VK_SUBPASS_EXTERNAL, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT,
		  VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_TRANSFER_READ_BIT, 0 },
	};
	VkRenderPassCreateInfo ri = { .sType = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO, .attachmentCount = 1, .pAttachments = &ad, .subpassCount = 1, .pSubpasses = &sd,
		.dependencyCount = 2, .pDependencies = dep };
	TRY(vkCreateRenderPass(g.dev, &ri, NULL, rp));
	return 0;
out:
	return -1;
}

static int tx_up(int n)
{
	VkShaderModule vs = shader(spv_glyph_vert, sizeof(spv_glyph_vert)), fs = shader(spv_glyph_frag, sizeof(spv_glyph_frag));
	VkPushConstantRange pr = { VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT, 0, sizeof(struct qpush) };
	VkPipelineLayoutCreateInfo pi = { .sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO, .setLayoutCount = 1, .pSetLayouts = &g.dsl_tex, .pushConstantRangeCount = 1,
		.pPushConstantRanges = &pr };
	VkDescriptorPoolSize ps = { VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 16 };
	/* 能单个释放、又整个重置的池子：不带补丁 0010 的 Turnip 重置以后会分出错开 32 字节的描述符集 */
	VkDescriptorPoolCreateInfo dp = { .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO, .flags = VK_DESCRIPTOR_POOL_CREATE_FREE_DESCRIPTOR_SET_BIT,
		.maxSets = 16, .poolSizeCount = 1, .pPoolSizes = &ps };
	struct pipe_opt po = { .samples = VK_SAMPLE_COUNT_1_BIT };
	if (!vs || !fs)
		goto out;
	if (!linear_ok(TX_W, TX_H))
		FAILF("reason=no_linear_target");
	TRY(vkCreatePipelineLayout(g.dev, &pi, NULL, &T.pl));
	TRY(vkCreateDescriptorPool(g.dev, &dp, NULL, &T.pool));
	if (tx_pass(VK_ATTACHMENT_LOAD_OP_CLEAR, &T.rp_keep) || tx_pass(VK_ATTACHMENT_LOAD_OP_DONT_CARE, &T.rp_dc) || gfx_pipe(g.rp, T.pl, vs, fs, &po, &T.opaque))
		goto out;
	po.over = true;
	if (gfx_pipe(g.rp, T.pl, vs, fs, &po, &T.over) || new_cmds(T.cb, MAXI) || new_cmds(&T.look, 1))
		goto out;
	for (int i = 0; i < n; i++) {
		if (new_linear(&T.im[i], &T.b[i], &T.sl[i], TX_W, TX_H, VK_IMAGE_LAYOUT_UNDEFINED) || new_fence(&T.fence[i]))
			goto out;
		if (!(T.scr[i] = calloc(TX_W * 4, TX_H)))
			FAILF("err=host_oom");
	}
	if (new_img(&T.blank, 1, 1) || new_set(&T.blank_ds, g.dsl_tex, T.blank.v, VK_NULL_HANDLE) || begin(T.look))
		goto out;
	{
		const VkClearColorValue z = { { 0 } };
		const VkImageSubresourceRange r = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 };
		img_barrier(T.look, T.blank.i, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_GENERAL, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, 0, VK_PIPELINE_STAGE_TRANSFER_BIT,
			    VK_ACCESS_TRANSFER_WRITE_BIT);
		vkCmdClearColorImage(T.look, T.blank.i, VK_IMAGE_LAYOUT_GENERAL, &z, 1, &r);
		img_barrier(T.look, T.blank.i, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
			    VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
	}
	return run(T.look, NULL);
out:
	return -1;
}

/* 录完、交出去；等它。1 = 等不到 */
static int tx_go(int i)
{
	to_host(T.c, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT);
	TRY(vkEndCommandBuffer(T.c));
	return submit(T.c, 0, NULL, 0, NULL, T.fence[i]);
out:
	return -1;
}
static int tx_wait(struct txrun *r, int i)
{
	VkResult s = vkWaitForFences(g.dev, 1, &T.fence[i], VK_TRUE, (uint64_t)tx_wait_ns());
	if (s == VK_TIMEOUT)
		return 1;
	TRY(s);
	TRY(vkResetFences(g.dev, 1, &T.fence[i]));
	atomic_store(&r->m.t0, now_ns());
	return for_cpu(&T.b[i]);
out:
	return -1;
}

static uint32_t screen_px(int i, int x, int y)
{
	uint32_t v;
	memcpy(&v, (uint8_t *)T.b[i].p + T.sl[i].offset + (size_t)y * T.sl[i].rowPitch + (size_t)x * 4, 4);
	return v;
}
static bool bad_px(int i, int x, int y) { return screen_px(i, x, y) != T.scr[i][(size_t)y * TX_W + (size_t)x]; }
static bool inside(VkRect2D a, int x, int y)
{
	return x >= a.offset.x && y >= a.offset.y && x < a.offset.x + (int)a.extent.width && y < a.offset.y + (int)a.extent.height;
}
/* 和底稿比 a 这一块。返回坏了几个，第一个在哪 */
static uint32_t differ(int i, VkRect2D a, int *bx, int *by)
{
	uint32_t bad = 0;
	for (int y = a.offset.y; y < a.offset.y + (int)a.extent.height; y++) {
		if (!memcmp((uint8_t *)T.b[i].p + T.sl[i].offset + (size_t)y * T.sl[i].rowPitch + (size_t)a.offset.x * 4, T.scr[i] + (size_t)y * TX_W + a.offset.x, a.extent.width * 4))
			continue;
		for (int x = a.offset.x; x < a.offset.x + (int)a.extent.width; x++)
			if (bad_px(i, x, y) && !bad++)
				*bx = x, *by = y;
	}
	return bad;
}

/* ---- 字形图 ---- */
struct urect { struct tex *t; int x, y, w, h; };
static struct glyphs {
	struct tex a, s;
	uint8_t *a0[MAXI], *a1[MAXI], *s0[MAXI], *s1[MAXI]; /* 每一帧上传以前、以后的样子 */
	struct buf up[MAXI], out;
	size_t off;
	struct urect u[MAXI][300];
	int nu[MAXI];
	long ups;
} G;
/* 上传用的缓冲两头都留空：起点偏几行几列的错读到的还是这块里的，不会让 GPU 报错 */
enum { UP_SLACK = 65536, UP_SIZE = 4 << 20 };

static int new_atlas(struct tex *t, VkFormat f, uint32_t bpp, uint32_t side)
{
	VkImageCreateInfo ci = { .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, .imageType = VK_IMAGE_TYPE_2D, .format = f, .extent = { side, side, 1 }, .mipLevels = 1,
		.arrayLayers = 1, .samples = VK_SAMPLE_COUNT_1_BIT, .tiling = VK_IMAGE_TILING_OPTIMAL,
		.usage = VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT };
	VkImageViewCreateInfo vi = { .sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO, .viewType = VK_IMAGE_VIEW_TYPE_2D, .format = f,
		.subresourceRange = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 } };
	VkMemoryAllocateInfo ai = { .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO };
	VkMemoryRequirements mr;
	int m;
	t->bpp = bpp, t->im.w = t->im.h = side;
	if (!(t->now = calloc(side * bpp, side)))
		FAILF("err=host_oom");
	TRY(vkCreateImage(g.dev, &ci, NULL, &t->im.i));
	vkGetImageMemoryRequirements(g.dev, t->im.i, &mr);
	m = mem_type(mr.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT, VK_MEMORY_PROPERTY_LAZILY_ALLOCATED_BIT);
	if (m < 0)
		FAILF("err=no_device_local_memory");
	ai.allocationSize = mr.size, ai.memoryTypeIndex = (uint32_t)m;
	TRY(vkAllocateMemory(g.dev, &ai, NULL, &t->im.m));
	TRY(vkBindImageMemory(g.dev, t->im.i, t->im.m, 0));
	vi.image = t->im.i;
	TRY(vkCreateImageView(g.dev, &vi, NULL, &t->im.v));
	return tex_set(t);
out:
	return -1;
}

/* 内容：一半是看不出规律的（错一个像素也看得出），一半是大片同色的笔画（会被压缩的那种） */
static uint32_t ink(uint32_t seed, uint32_t x, uint32_t y)
{
	if (seed & 1)
		return mix((x + 1) * 2654435761u ^ (y + 1) * 40503u ^ seed);
	return ((x + (seed >> 8 & 7)) / 5 + (y + (seed >> 12 & 7)) / 7) & 1 ? 0xFFFFFFFFu - (seed >> 24) % 3 * 0x01010101u : 0;
}

/* 往 t 的 (x,y) 传一块 */
static VkBufferImageCopy put(int slot, struct tex *t, int x, int y, int w, int h, uint32_t frame)
{
	const uint32_t row = (uint32_t)w + rnd(20), seed = mix(frame * 65537u + (uint32_t)(y * 1024 + x) + t->bpp);
	VkBufferImageCopy c = { .bufferRowLength = row, .imageSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 }, .imageOffset = { x, y, 0 }, .imageExtent = { (uint32_t)w, (uint32_t)h, 1 } };
	G.off = (G.off + 1 + rnd(9) + t->bpp - 1) / t->bpp * t->bpp;
	c.bufferOffset = G.off;
	for (int j = 0; j < h; j++) {
		uint8_t *d = (uint8_t *)G.up[slot].p + G.off + (size_t)j * row * t->bpp, *s = t->now + ((size_t)(y + j) * t->im.w + (size_t)x) * t->bpp;
		if (t->bpp == 1) {
			for (int i = 0; i < w; i++)
				s[i] = (uint8_t)(ink(seed, (uint32_t)i, (uint32_t)j) >> 24);
		} else {
			for (int i = 0; i < w; i++) {
				const uint32_t v = ink(seed, (uint32_t)i, (uint32_t)j) | 0xFF000000u;
				memcpy(s + i * 4, &v, 4);
			}
		}
		memcpy(d, s, (size_t)w * t->bpp);
	}
	G.off += (size_t)row * (size_t)h * t->bpp;
	G.u[slot][G.nu[slot]++] = (struct urect){ t, x, y, w, h };
	G.ups++;
	return c;
}

/* 这一帧的上传。half：0 = 全部；1、2 = 前一半、后一半（隔一格一个）。一次传里的几块互不重叠 */
static void uploads(int slot, uint32_t frame, int half, bool first)
{
	VkBufferImageCopy c[8];
	const VkImageLayout from = first ? VK_IMAGE_LAYOUT_UNDEFINED : VK_IMAGE_LAYOUT_GENERAL;
	struct tex *const ts[2] = { &G.a, &G.s };
	struct tex *cur = &G.a;
	uint32_t n = 0, group = 1;
	for (int i = 0; i < 2; i++)
		img_barrier(T.c, ts[i]->im.i, from, VK_IMAGE_LAYOUT_GENERAL, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT,
			    VK_ACCESS_TRANSFER_WRITE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);
	if (first) {
		const VkClearColorValue z = { { 0 } };
		const VkImageSubresourceRange r = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 };
		for (int i = 0; i < 2; i++) {
			vkCmdClearColorImage(T.c, ts[i]->im.i, VK_IMAGE_LAYOUT_GENERAL, &z, 1, &r);
			img_barrier(T.c, ts[i]->im.i, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
				    VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);
		}
	}
	/* 字形图：上面 16x14 格每格最多一块，最底下两行放八块宽的；小图 4x4 格 */
	for (int k = 0; k < 224 + 8 + 16; k++) {
		struct tex *t = k < 232 ? &G.a : &G.s;
		int x, y, w, h, cw = 64;
		if (half && (k & 1) != half - 1)
			continue;
		if (k < 224) {
			w = 5 + (int)rnd(56), h = 5 + (int)rnd(56), x = k % 16 * 64, y = k / 16 * 64;
			if (rnd(8) == 0)
				continue; /* 有的格这一帧不动 */
		} else if (k < 232) {
			cw = 256, w = 200 + (int)rnd(57), h = 20 + (int)rnd(45), x = (k - 224) % 4 * 256, y = 896 + (k - 224) / 4 * 64;
		} else {
			w = 5 + (int)rnd(56), h = 5 + (int)rnd(56), x = (k - 232) % 4 * 64, y = (k - 232) / 4 * 64;
		}
		if (n && (n == group || t != cur)) {
			vkCmdCopyBufferToImage(T.c, G.up[slot].b, cur->im.i, VK_IMAGE_LAYOUT_GENERAL, n, c);
			n = 0, group = rnd(4) ? 1 : 2 + rnd(6); /* 大多一次传一块，有时几块一起 */
		}
		cur = t;
		c[n++] = put(slot, t, x + (int)rnd((uint32_t)(cw - w) + 1), y + (int)rnd((uint32_t)(64 - h) + 1), w, h, frame);
	}
	if (n)
		vkCmdCopyBufferToImage(T.c, G.up[slot].b, cur->im.i, VK_IMAGE_LAYOUT_GENERAL, n, c);
	for (int i = 0; i < 2; i++)
		img_barrier(T.c, ts[i]->im.i, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
			    VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
}

/* 屏幕上半：刚传的每一块各画一次，像一行行的字；下半：整张字形图和小图 */
enum { TEXT_H = 1824 };
static void text(int slot, int from, int at)
{
	for (int i = from; i < G.nu[slot]; i++) {
		const struct urect *u = &G.u[slot][i];
		const int k = (at + i) % 532;
		quad(u->t, false, 1 + k % 19 * 65 + i % 3, k / 19 * 65 + i % 5, u->w > 192 ? 192 : u->w, u->h, u->x, u->y, 0);
	}
}
static void sheets(void)
{
	quad(&G.a, false, 3, TEXT_H + 2, ATLAS, ATLAS, 0, 0, 0);
	quad(&G.s, false, 1035, TEXT_H + 11, SMALL, SMALL, 0, 0, 0);
}

static const char *const modes[] = { "full", "strip", "pause" };
static int glyph_frame(int slot, uint32_t frame)
{
	const uint32_t bg = 0xFF503010u | (frame & 63) << 8;
	const int mode = frame < MAXI ? 0 : (int)((frame + frame / 3) % 3), at = (int)(frame * 37 % 532);
	VkRect2D a = whole(&T.im[slot]);
	int n;
	rnd_s = mix(frame + 1) | 1;
	T.c = T.cb[slot], T.slot = slot, T.nq[slot] = 0, G.nu[slot] = 0, G.off = UP_SLACK;
	memcpy(G.a0[slot], G.a.now, ATLAS * ATLAS), memcpy(G.s0[slot], G.s.now, SMALL * SMALL * 4);
	if (begin(T.c))
		return -1;
	uploads(slot, frame, mode == 2 ? 1 : 0, !frame);
	T.nu = G.nu[slot], T.area[slot] = a;
	if (mode == 1) {
		a = (VkRect2D){ { 1 + (int)rnd(200), (int)rnd(TX_H - 700) }, { 700 + rnd(390), 101 + rnd(500) } };
		T.area[slot] = a;
		pass_begin(g.rp_load, &T.im[slot], T.scr[slot], a, 0);
		quad(NULL, false, 0, 0, TX_W, TX_H, 0, 0, bg);
	} else {
		pass_begin(g.rp, &T.im[slot], T.scr[slot], a, bg);
	}
	text(slot, 0, at);
	sheets();
	vkCmdEndRenderPass(T.c);
	if (mode == 2) {
		n = G.nu[slot];
		uploads(slot, frame, 2, false);
		T.nu = G.nu[slot];
		pass_begin(g.rp_load, &T.im[slot], T.scr[slot], a, 0);
		text(slot, n, at);
		vkCmdEndRenderPass(T.c);
	}
	memcpy(G.a1[slot], G.a.now, ATLAS * ATLAS), memcpy(G.s1[slot], G.s.now, SMALL * SMALL * 4);
	if (!G.up[slot].coherent) {
		VkMappedMemoryRange m = { .sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE, .memory = G.up[slot].m, .size = VK_WHOLE_SIZE };
		TRY(vkFlushMappedMemoryRanges(g.dev, 1, &m));
	}
	return tx_go(slot);
out:
	return -1;
}

/* 坏了：屏幕第一个坏点是哪个方块、图里的哪一块、像什么；图现在是不是坏的（抄出来看一次，用着色器再读一次）。写进 why。
   和底稿（T.scr）比，不和图比：画到一半再上传的那种帧，前一半画的方块里本来就该是上传以前的内容 */
static void glyph_autopsy(int slot, uint32_t frame, uint32_t bad, int bx, int by)
{
	const char *const mode = modes[frame < MAXI ? 0 : (frame + frame / 3) % 3];
	const VkRect2D area = T.area[slot];
	const struct quad *q = NULL;
	const struct urect *u = NULL;
	const char *where = "unknown", *how = "other";
	const uint8_t *old, *cur, *now;
	char shift[32] = "";
	int sx, sy, x0, y0, x1, y1, ix, iy, dx = 0, dy = 0, l = TX_W, t = TX_H, r = 0, b = 0;
	uint32_t n = 0, stale = 0, best = 0, best_n = 1, out = 0;
	/* 只重画一条的：条以外的不该动。那里坏了是写回（或者清除）盖过了头，和图、采样都没关系 */
	for (int y = 0; y < TX_H; y++)
		for (int x = 0; x < TX_W; x++)
			if (!inside(area, x, y) && bad_px(slot, x, y) && !out++)
				bx = x, by = y;
	if (out) {
		snprintf(why, sizeof(why), "where=outside bad=%u out=%u at=%d:%d area=%d:%d+%ux%u mode=%s", bad, out, bx, by, area.offset.x, area.offset.y, area.extent.width, area.extent.height, mode);
		return;
	}
	for (int i = T.nq[slot]; i-- > 0 && !q;)
		if (bx >= T.q[slot][i].x0 && by >= T.q[slot][i].y0 && bx < T.q[slot][i].x1 && by < T.q[slot][i].y1)
			q = &T.q[slot][i];
	if (!q || !q->t) {
		snprintf(why, sizeof(why), "where=screen bad=%u at=%d:%d mode=%s", bad, bx, by, mode);
		return;
	}
	old = q->t == &G.a ? G.a0[slot] : G.s0[slot], cur = q->t == &G.a ? G.a1[slot] : G.s1[slot], now = q->t->now;
	/* 屏幕坐标加上它就是图里的坐标 */
	ix = q->sx - q->x, iy = q->sy - q->y;
	sx = bx + ix, sy = by + iy;
	for (int i = 0; i < q->nu && !u; i++)
		if (G.u[slot][i].t == q->t && sx >= G.u[slot][i].x && sy >= G.u[slot][i].y && sx < G.u[slot][i].x + G.u[slot][i].w && sy < G.u[slot][i].y + G.u[slot][i].h)
			u = &G.u[slot][i];
	/* 只看这一块（画之前没传过的地方：坏点周围 32x32）里真画了的那部分，屏幕坐标 */
	x0 = u ? u->x - ix : bx, y0 = u ? u->y - iy : by, x1 = x0 + (u ? u->w : 32), y1 = y0 + (u ? u->h : 32);
	x0 = x0 < q->x0 ? q->x0 : x0, y0 = y0 < q->y0 ? q->y0 : y0, x1 = x1 > q->x1 ? q->x1 : x1, y1 = y1 > q->y1 ? q->y1 : y1;
	for (int y = y0; y < y1; y++)
		for (int x = x0; x < x1; x++)
			if (bad_px(slot, x, y)) {
				n++, stale += screen_px(slot, x, y) == texel(q->t, old, x + ix, y + iy);
				l = x < l ? x : l, t = y < t ? y : t, r = x >= r ? x + 1 : r, b = y >= b ? y + 1 : b;
			}
	/* 整块错开：坏的那一片里，连碰巧对的像素也要能用同一个错位说通 */
	for (int j = -12; j <= 12 && u; j++)
		for (int i = -12; i <= 12; i++) {
			uint32_t hit = 0, all = 0;
			for (int y = t; y < b; y++)
				for (int x = l; x < r; x++)
					if (x + i >= x0 && x + i < x1 && y + j >= y0 && y + j < y1)
						all++, hit += screen_px(slot, x, y) == T.scr[slot][(size_t)(y + j) * TX_W + (size_t)(x + i)];
			if ((i || j) && all >= 32 && (uint64_t)hit * best_n > (uint64_t)best * all)
				best = hit, best_n = all, dx = i, dy = j;
		}
	if (n && stale * 10 >= n * 9)
		how = "stale"; /* 就是这次上传以前的内容 */
	else if (best * 10 >= best_n * 9)
		how = "shift", snprintf(shift, sizeof(shift), " shift=%+d:%+d", dx, dy);
	else if (!u)
		how = "idle"; /* 这一帧到画它为止，没人往这里传 */
	/* 下面都是图里的坐标 */
	x0 += ix, x1 += ix, y0 += iy, y1 += iy;
	{
		/* 画完它以后又有人传过这里（这一帧的后一半，或者后面的帧），就说不准了 */
		bool same = true;
		for (int i = q->nu; i < G.nu[slot]; i++) {
			const struct urect *v = &G.u[slot][i];
			same = same && (v->t != q->t || v->x >= x1 || v->y >= y1 || v->x + v->w <= x0 || v->y + v->h <= y0);
		}
		for (int y = y0; y < y1 && same; y++)
			for (int x = x0; x < x1 && same; x++)
				same = texel(q->t, cur, x, y) == texel(q->t, now, x, y);
		if (same && !begin(T.look)) {
			struct tex *tex = q->t;
			VkBufferImageCopy c = { .imageSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 }, .imageExtent = { tex->im.w, tex->im.h, 1 } };
			const VkRect2D part = { { x0, y0 }, { (uint32_t)(x1 - x0), (uint32_t)(y1 - y0) } };
			bool copy_bad = false, read_bad = false;
			int ax, ay;
			/* 图不大于屏幕：贴在左上角，屏幕坐标就是图的坐标。底稿也这么画，所以要先看完屏幕 */
			T.c = T.look, T.slot = slot;
			pass_begin(g.rp, &T.im[slot], T.scr[slot], whole(&T.im[slot]), 0);
			quad(tex, false, 0, 0, (int)tex->im.w, (int)tex->im.h, 0, 0, 0);
			vkCmdEndRenderPass(T.c);
			to_host(T.c, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT);
			img_barrier(T.c, tex->im.i, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, 0, VK_PIPELINE_STAGE_TRANSFER_BIT,
				    VK_ACCESS_TRANSFER_READ_BIT);
			vkCmdCopyImageToBuffer(T.c, tex->im.i, VK_IMAGE_LAYOUT_GENERAL, G.out.b, 1, &c);
			to_host(T.c, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);
			if (!run(T.look, NULL) && !for_cpu(&G.out) && !for_cpu(&T.b[slot])) {
				read_bad = differ(slot, part, &ax, &ay) != 0;
				for (int y = y0; y < y1 && !copy_bad; y++)
					for (int x = x0; x < x1 && !copy_bad; x++)
						copy_bad = texel(tex, G.out.p, x, y) != texel(tex, now, x, y);
				where = read_bad && copy_bad ? "atlas" : read_bad ? "read" : copy_bad ? "copy" : "sample";
			}
		}
	}
	snprintf(why, sizeof(why), "where=%s why=%s%s tex=%s bad=%u part=%u at=%d:%d in=%d:%d+%dx%d mode=%s", where, how, shift, q->t == &G.a ? "r8" : "rgba", bad, n, bx, by, x0, y0, x1 - x0,
		 y1 - y0, mode);
}

static int glyph_up(void)
{
	if (tx_up(MAXI) || new_atlas(&G.a, VK_FORMAT_R8_UNORM, 1, ATLAS) || new_atlas(&G.s, VK_FORMAT_R8G8B8A8_UNORM, 4, SMALL) ||
	    new_buf(&G.out, ATLAS * ATLAS, VK_BUFFER_USAGE_TRANSFER_DST_BIT))
		return -1;
	for (int i = 0; i < MAXI; i++) {
		if (new_buf(&G.up[i], UP_SIZE, VK_BUFFER_USAGE_TRANSFER_SRC_BIT))
			return -1;
		memset(G.up[i].p, 0xA5, UP_SIZE);
		G.a0[i] = malloc(ATLAS * ATLAS), G.a1[i] = malloc(ATLAS * ATLAS), G.s0[i] = malloc(SMALL * SMALL * 4), G.s1[i] = malloc(SMALL * SMALL * 4);
		if (!G.a0[i] || !G.a1[i] || !G.s0[i] || !G.s1[i])
			FAILF("err=host_oom");
	}
	return 0;
out:
	return -1;
}

/* ---- 离屏的透明层 ---- */
enum { NLAYER = 8, SLOT_MB = 2 };
static struct layers {
	VkDeviceMemory m;
	struct buf all; /* 整块内存当缓冲看，只借它写垃圾 */
	VkDescriptorSet ds;
	struct tex t[NLAYER], junk[NLAYER];
	int x[NLAYER], y[NLAYER], how[NLAYER];
	uint32_t *px[NLAYER];
} L;
/* 都是规范里结果确定的写法 */
static const char *const ways[] = { "clear", "clear+load", "dontcare", "image+load", "image+clear", "image+dontcare", "attachment", "clear" };

static int layer_img(struct tex *t, uint32_t w, uint32_t h, int slot, bool front)
{
	VkImageCreateInfo ci = { .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, .imageType = VK_IMAGE_TYPE_2D, .format = VK_FORMAT_R8G8B8A8_UNORM, .extent = { w, h, 1 }, .mipLevels = 1,
		.arrayLayers = 1, .samples = VK_SAMPLE_COUNT_1_BIT, .tiling = VK_IMAGE_TILING_OPTIMAL, .usage = IMG_USAGE };
	VkMemoryRequirements mr;
	VkDeviceSize off, room = (VkDeviceSize)SLOT_MB << 20;
	t->bpp = 4, t->im.w = w, t->im.h = h;
	TRY(vkCreateImage(g.dev, &ci, NULL, &t->im.i));
	vkGetImageMemoryRequirements(g.dev, t->im.i, &mr);
	if (mr.size > room)
		FAILF("err=layer_too_big size=%llu", (unsigned long long)mr.size);
	/* 位置每次不同：压缩的说明落在上一张图的像素上，像素落在它的说明上 */
	off = front ? 0 : (VkDeviceSize)rnd((uint32_t)((room - mr.size) / mr.alignment) + 1) * mr.alignment;
	TRY(vkBindImageMemory(g.dev, t->im.i, L.m, (VkDeviceSize)slot * room + off));
	return img_views(&t->im);
out:
	return -1;
}

static int layer_up(void)
{
	const VkDeviceSize size = (VkDeviceSize)NLAYER * SLOT_MB << 20;
	VkBufferCreateInfo bi = { .sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO, .size = size, .usage = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT };
	VkImageCreateInfo ci = { .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, .imageType = VK_IMAGE_TYPE_2D, .format = VK_FORMAT_R8G8B8A8_UNORM, .extent = { TX_W, 256, 1 }, .mipLevels = 1,
		.arrayLayers = 1, .samples = VK_SAMPLE_COUNT_1_BIT, .tiling = VK_IMAGE_TILING_OPTIMAL, .usage = IMG_USAGE };
	VkMemoryAllocateInfo ai = { .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, .allocationSize = size };
	VkMemoryRequirements mb, mi;
	VkImage probe;
	int t;
	if (tx_up(1))
		goto out;
	TRY(vkCreateBuffer(g.dev, &bi, NULL, &L.all.b));
	vkGetBufferMemoryRequirements(g.dev, L.all.b, &mb);
	TRY(vkCreateImage(g.dev, &ci, NULL, &probe));
	vkGetImageMemoryRequirements(g.dev, probe, &mi);
	vkDestroyImage(g.dev, probe, NULL);
	t = mem_type(mb.memoryTypeBits & mi.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT, VK_MEMORY_PROPERTY_LAZILY_ALLOCATED_BIT);
	if (t < 0)
		FAILF("reason=no_shared_memory_type");
	ai.allocationSize = mb.size > size ? mb.size : size, ai.memoryTypeIndex = (uint32_t)t;
	TRY(vkAllocateMemory(g.dev, &ai, NULL, &L.m));
	TRY(vkBindBufferMemory(g.dev, L.all.b, L.m, 0));
	for (int i = 0; i < NLAYER; i++)
		if (!(L.px[i] = malloc(TX_W * 256 * 4)))
			FAILF("err=host_oom");
	return new_set(&L.ds, g.dsl_buf, VK_NULL_HANDLE, L.all.b);
out:
	return -1;
}

static void all_barrier(void)
{
	VkMemoryBarrier b = { .sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER, .srcAccessMask = VK_ACCESS_MEMORY_WRITE_BIT, .dstAccessMask = VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT };
	vkCmdPipelineBarrier(T.c, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, 1, &b, 0, NULL, 0, NULL);
}

/* 往这张层里画一小条和两个小块，都落在 a 里 */
static void layer_ink(VkRect2D a)
{
	const int w = (int)a.extent.width, h = (int)a.extent.height, x = a.offset.x, y = a.offset.y;
	quad(NULL, false, x + w / 3, y + h / 3, 40 + (int)rnd(200), 3 + (int)rnd(9), 0, 0, 0xFF000000u | mix(rnd(1u << 24)) >> 8);
	quad(NULL, false, x + (int)rnd((uint32_t)w - 20), y + (int)rnd((uint32_t)h - 12), 17, 11, 0, 0, 0xFFFFFFFFu);
	quad(NULL, false, x + 1, y + 1, 5, 7, 0, 0, 0xFF2040E0u);
}

static void layer_make(int i, uint32_t frame)
{
	struct tex *t = &L.t[i];
	const VkClearColorValue z = { { 0 } };
	const VkImageSubresourceRange r = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 };
	const VkRect2D all = whole(&t->im), part = { { 1 + (int)rnd(90), 1 + (int)rnd(5) }, { t->im.w - 100 - rnd(400), t->im.h - 9 - rnd(t->im.h / 4) } };
	const int how = L.how[i] = (int)((frame + (uint32_t)i) % ARRAY(ways));
	t->now = (uint8_t *)L.px[i];
	img_barrier(T.c, t->im.i, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_GENERAL, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_ACCESS_MEMORY_WRITE_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
		    VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
	if (how >= 3 && how <= 5) {
		vkCmdClearColorImage(T.c, t->im.i, VK_IMAGE_LAYOUT_GENERAL, &z, 1, &r);
		memset(L.px[i], 0, (size_t)t->im.w * t->im.h * 4);
		img_barrier(T.c, t->im.i, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
			    VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, VK_ACCESS_COLOR_ATTACHMENT_READ_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT);
	}
	switch (how) {
	case 0: /* 最像出事的那种：整张清成透明，画一小条 */
	case 7:
		pass_begin(g.rp, &t->im, L.px[i], all, 0);
		break;
	case 1: /* 先整张清一遍、什么也不画，再读回来画一部分 */
		pass_begin(g.rp, &t->im, L.px[i], all, 0);
		vkCmdEndRenderPass(T.c);
		pass_begin(g.rp_load, &t->im, L.px[i], part, 0);
		break;
	case 2: /* 不管原来的，自己把整张画成透明 */
		pass_begin(T.rp_dc, &t->im, L.px[i], all, 0);
		quad(NULL, false, 0, 0, (int)t->im.w, (int)t->im.h, 0, 0, 0);
		break;
	case 3:
		pass_begin(g.rp_load, &t->im, L.px[i], part, 0);
		break;
	case 4: /* 部分区域清成透明 */
		pass_begin(T.rp_keep, &t->im, L.px[i], part, 0);
		break;
	case 5:
		pass_begin(T.rp_dc, &t->im, L.px[i], part, 0);
		quad(NULL, false, part.offset.x, part.offset.y, (int)part.extent.width, (int)part.extent.height, 0, 0, 0);
		break;
	default: { /* 渲染中途清 */
		VkClearAttachment ca = { .aspectMask = VK_IMAGE_ASPECT_COLOR_BIT };
		VkClearRect cr = { all, 0, 1 };
		pass_begin(T.rp_dc, &t->im, L.px[i], all, 0);
		vkCmdClearAttachments(T.c, 1, &ca, 1, &cr);
		paint(t->im.w, t->im.h, all, 0);
	}
	}
	layer_ink(T.clip);
	vkCmdEndRenderPass(T.c);
}

/* 底图加上所有的层 */
static void layer_compose(uint32_t frame)
{
	pass_begin(g.rp, &T.im[0], T.scr[0], whole(&T.im[0]), 0xFF604020u | (frame & 31));
	quad(NULL, false, 0, 700, TX_W, 1100, 0, 0, 0xFF207050u);
	for (int i = 0; i < NLAYER; i++)
		quad(&L.t[i], true, L.x[i], L.y[i], (int)L.t[i].im.w, (int)L.t[i].im.h, 0, 0, 0);
	vkCmdEndRenderPass(T.c);
}

static int layer_frame(uint32_t frame)
{
	struct tex *const junk = L.junk;
	rnd_s = mix(frame + 77) | 1;
	T.c = T.cb[0], T.slot = 0, T.nq[0] = 0;
	TRY(vkResetDescriptorPool(g.dev, T.pool, 0));
	if (begin(T.c))
		goto out;
	/* 先留下垃圾：一帧是看不出规律的字，一帧是画满的别的图（盖住同一段内存） */
	if (frame & 1) {
		for (int i = 0; i < NLAYER; i++) {
			if (layer_img(&junk[i], 1100 + rnd(196), 200 + rnd(56), i, true))
				goto out;
			img_barrier(T.c, junk[i].im.i, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_GENERAL, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_ACCESS_MEMORY_WRITE_BIT,
				    VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
			draw(T.c, &junk[i].im, 0, frame * 8 + (uint32_t)i, VK_NULL_HANDLE);
		}
	} else {
		fill(T.c, L.ds, (struct cpush){ 0, ((uint32_t)NLAYER * SLOT_MB << 18) - 64, frame * 7919 + 13, 1 }); /* 减 64：一次最多 65535 组 */
	}
	all_barrier();
	for (int i = 0; i < NLAYER; i++) {
		/* 1276 宽的那种占一半，其余宽高各变 */
		const uint32_t w = i & 1 ? 1200 + rnd(97) : 1276, h = i & 1 ? 40 + rnd(120) : 60 + rnd(9);
		if (layer_img(&L.t[i], w, h, i, false) || tex_set(&L.t[i]))
			goto out;
		L.x[i] = (int)rnd(TX_W - w + 1), L.y[i] = 20 + i * 350 + (int)rnd(150);
		layer_make(i, frame);
	}
	layer_compose(frame);
	return tx_go(0);
out:
	return -1;
}
/* 画完了才能还 */
static void layer_free(void)
{
	for (int i = 0; i < NLAYER; i++) {
		free_img(&L.junk[i].im);
		free_img(&L.t[i].im);
	}
}

/* 坏块像不像压缩格式的格子：看颜色在哪里变。16x4 是 RGBA8 一个压缩块的大小 */
static void layer_autopsy(uint32_t frame, uint32_t bad, int bx, int by)
{
	int k = -1, x0 = TX_W, y0 = TX_H, x1 = 0, y1 = 0, ax, ay;
	uint32_t nx = 0, ny = 0, x16 = 0, y4 = 0, y16 = 0, n = 0, ncol = 0, col[16];
	const char *grid = "other", *where = "unknown";
	for (int i = 0; i < NLAYER; i++)
		if (bx >= L.x[i] && by >= L.y[i] && bx < L.x[i] + (int)L.t[i].im.w && by < L.y[i] + (int)L.t[i].im.h)
			k = i;
	if (k < 0) {
		snprintf(why, sizeof(why), "where=screen bad=%u at=%d:%d", bad, bx, by);
		return;
	}
	for (int y = L.y[k]; y < L.y[k] + (int)L.t[k].im.h; y++)
		for (int x = L.x[k]; x < L.x[k] + (int)L.t[k].im.w; x++) {
			const uint32_t v = screen_px(0, x, y);
			const int lx = x - L.x[k], ly = y - L.y[k];
			uint32_t c = 0;
			if (v == T.scr[0][(size_t)y * TX_W + (size_t)x])
				continue;
			n++;
			x0 = lx < x0 ? lx : x0, y0 = ly < y0 ? ly : y0, x1 = lx > x1 ? lx : x1, y1 = ly > y1 ? ly : y1;
			while (c < ncol && col[c] != v)
				c++;
			if (c == ncol && ncol < ARRAY(col))
				col[ncol++] = v;
			if (lx && screen_px(0, x - 1, y) != v)
				nx++, x16 += lx % 16 == 0;
			if (ly && screen_px(0, x, y - 1) != v)
				ny++, y4 += ly % 4 == 0, y16 += ly % 16 == 0;
		}
	if (x16 * 10 >= nx * 9 && y4 * 10 >= ny * 9)
		grid = y16 * 10 >= ny * 9 ? "16x16" : "16x4";
	/* 层还在：原样再贴一次。还是坏的 = 层里就是坏的 */
	if (!begin(T.look)) {
		T.c = T.look;
		layer_compose(frame);
		to_host(T.c, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT);
		if (!run(T.look, NULL) && !for_cpu(&T.b[0]))
			where = differ(0, (VkRect2D){ { L.x[k], L.y[k] }, { L.t[k].im.w, L.t[k].im.h } }, &ax, &ay) ? "layer" : "sample";
	}
	snprintf(why, sizeof(why), "where=%s grid=%s colors=%u%s way=%s size=%ux%u bad=%u in=%d:%d+%dx%d", where, grid, ncol, ncol == ARRAY(col) ? "+" : "", ways[L.how[k]], L.t[k].im.w,
		 L.t[k].im.h, n, x0, y0, x1 - x0 + 1, y1 - y0 + 1);
}

/* ---- 干活的 ---- */
static void tx_run(struct txrun *r)
{
	int n = r->kind == K_GLYPH ? MAXI : 1; /* 字形图：三帧连着交、中间不等，和只交一帧（坏了能马上看图里是不是坏的）轮着来 */
	const int64_t t0 = now_ns();
	int ver = V_FAILED, h = 0, f = 0, x = 0, y = 0;
	uint32_t bad = 0;
	why[0] = 0;
	if (r->kind == K_GLYPH ? glyph_up() : layer_up()) {
		if (!strncmp(why, "reason=", 7))
			ver = V_SKIP;
		goto out;
	}
	/* 至少每种帧、每种写法各一次 */
	while (!bad && (f < (r->kind == K_GLYPH ? MAXI * 2 : 2) || now_ns() < r->until)) {
		for (int i = 0; i < n; i++)
			if (r->kind == K_GLYPH ? glyph_frame(i, (uint32_t)(f + i)) : layer_frame((uint32_t)f))
				goto out;
		for (int i = 0; i < n; i++)
			if ((h = tx_wait(r, i)))
				goto stuck;
		log_lay = 0;
		if (r->kind == K_LAYER)
			log_w = L.t[0].im.w, log_h = L.t[0].im.h;
		log_take(&r->m, TX_W, TX_H);
		if (r->kind == K_LAYER && log_lay)
			r->m.lay = log_lay;
		for (int i = 0; i < n && !bad; i++) {
			f++;
			if ((bad = differ(i, whole(&T.im[i]), &x, &y))) {
				if (r->kind == K_GLYPH)
					glyph_autopsy(i, (uint32_t)f - 1, bad, x, y);
				else
					layer_autopsy((uint32_t)f - 1, bad, x, y);
			}
		}
		r->frames = f;
		if (r->kind == K_LAYER && !bad)
			layer_free();
		else if (r->kind == K_GLYPH)
			n = MAXI + 1 - n;
	}
	ver = bad ? V_CORRUPT : V_CLEAN;
	h = (int)strlen(why);
	if (ver == V_CLEAN && r->gm && r->m.bw < 0)
		ver = V_SYSMEM; /* 要它分块，它没分 */
	else if (ver == V_CLEAN && !r->retry && r->kind == K_LAYER && r->m.lay && r->m.lay != 'u' && !strstr(r->m.tu, "noubwc"))
		ver = V_SKIP, h = snprintf(why, sizeof(why), "reason=not_ubwc");
	if (r->kind == K_GLYPH && !bad)
		h += snprintf(why + h, sizeof(why) - (size_t)h, "%suploads=%ld", h ? " " : "", G.ups);
	goto out;
stuck:
	if (h > 0)
		ver = V_HANG, snprintf(why, sizeof(why), "wait_ms=%d", (int)(tx_wait_ns() / 1000000));
out:
	snprintf(r->m.txt, sizeof(r->m.txt), "%.149s", why);
	atomic_store(&r->m.ms, (int)ms_since(t0));
	atomic_store(&r->m.verdict, ver);
	atomic_store(&r->m.st, 2);
	_exit(0); /* 图、内存跟着进程走 */
}

static void tx_worker(const char *path, struct txrun *r) __attribute__((noreturn));
static void tx_worker(const char *path, struct txrun *r)
{
	char tu[400];
	quiet();
	/* 用户填的词留着：要测的就是他现在这样用 */
	set_tu(r->gm ? "gmem" : "sysmem", " gmem sysmem a2djunk ");
	snprintf(tu, sizeof(tu), "%s,rplog%s%s", getenv("TU_DEBUG"), r->m.tu[0] ? "," : "", r->m.tu);
	setenv("TU_DEBUG", tu, 1);
	log_pipe();
	why[0] = 0;
	if (open_driver(path)) {
		snprintf(r->m.txt, sizeof(r->m.txt), "at=device %.100s", why);
		atomic_store(&r->m.verdict, V_FAILED);
		atomic_store(&r->m.st, 2);
		_exit(0);
	}
	tx_run(r);
	_exit(0);
}

/* ---- 管事的 ---- */
static struct txrun *tx_add(const char *name, int kind, int gm, const char *tu)
{
	const int k = atomic_load(&tx->n);
	struct txrun *r = &tx->r[k];
	snprintf(r->m.name, sizeof(r->m.name), "%s", name);
	snprintf(r->m.tu, sizeof(r->m.tu), "%s", tu);
	r->kind = kind, r->gm = gm;
	atomic_store(&tx->n, k + 1);
	return r;
}
static int64_t tx_at(int pct) { return tx->t0 + (int64_t)opt_glyph_ms * 10000 * pct; }

/* 跑一项，最多到 until；卡住了到 tx_at(100) 也要回来 */
static void tx_one(const char *path, struct txrun *r, int64_t until)
{
	static int stuck;
	pid_t w;
	int64_t mark = now_ns();
	r->until = until;
	if (stuck >= 2 || until - mark < (int64_t)(opt_glyph_ms / 50 < 300 ? opt_glyph_ms / 50 : 300) * 1000000) {
		give_up(&r->m, V_SKIP, stuck >= 2 ? "reason=too_many_hangs" : "reason=time", 0);
		return;
	}
	atomic_store(&r->m.t0, mark);
	atomic_store(&r->m.st, 1);
	if (!(w = fork()))
		tx_worker(path, r);
	if (w < 0) {
		give_up(&r->m, V_FAILED, "err=fork errno=%d", errno);
		return;
	}
	for (;;) {
		int s = 0;
		const bool dead = waitpid(w, &s, WNOHANG) == w;
		if (dead || atomic_load(&r->m.st) == 2) {
			if (atomic_load(&r->m.st) != 2)
				give_up(&r->m, V_CRASH, "signal=%d", WIFSIGNALED(s) ? WTERMSIG(s) : 0);
			stuck += atomic_load(&r->m.verdict) == V_HANG || atomic_load(&r->m.verdict) == V_CRASH;
			for (int k = 0; !dead && k < 100 && waitpid(w, NULL, WNOHANG) != w; k++)
				usleep(2000);
			return;
		}
		if (atomic_load(&r->m.t0) > mark)
			mark = atomic_load(&r->m.t0);
		if (now_ns() - mark > tx_wait_ns() * 2 || now_ns() > tx_at(100)) {
			const bool slow = now_ns() - mark < tx_wait_ns();
			kill(w, SIGKILL);
			give_up(&r->m, slow ? V_SKIP : V_HANG, slow ? "reason=time" : "wait_ms=%d", (int)((now_ns() - mark) / 1000000));
			stuck += !slow;
			return;
		}
		usleep(2000);
	}
}

/* ---- 坏了以后重跑 ---- */
/* 换的开关。mode = 换成另一种（分块 / 不分块） */
static const struct { const char *name, *tu; bool mode, sysmem_only; } tries[] = {
	{ "mode", "", true, false },
	{ "noubwc", "noubwc", false, false },
	{ "a2dregs", "a2dregs", false, false },
	{ "sync", "flushall,syncdraw", false, false },
	{ "clearsync", "clearsync", false, true }, /* 只管不分块时的清除 */
};

/* 毛病是碰运气出的，没用的开关也会碰巧不坏。原样重跑画了 frames 帧、坏了 hits 次，带着开关要画多少帧都不坏才算它有用？
   每帧出错的机会一样时，没用的开关撑过 need 帧的机会是 (frames / (frames + need))^hits，要它不到百分之一：
   need = frames * (100^(1/hits) - 1)。表里是括号里那个数的一千倍，第一个对应坏了一次。
   前后变了（热了、别的程序停了）也骗不过去：每一轮后面都再原样跑，不坏的话 frames 变大，need 跟着变大 */
static int tx_need(int frames, int hits)
{
	static const int k[] = { 99000, 9000, 3642, 2163, 1512, 1155, 931, 779, 669, 585 };
	const int64_t n = hits < 1 ? 0 : ((int64_t)frames * k[(hits < (int)ARRAY(k) ? hits : (int)ARRAY(k)) - 1] + 999) / 1000;
	return n < 9 ? 9 : n > 1000000000 ? 1000000000 : (int)n;
}

/* 再跑一次，并进 x。false：没跑成（没时间，或者卡死、崩溃：结果已经写进 x） */
static bool tx_more(const char *path, struct txrun *x, int64_t until)
{
	struct txrun *t = &tx->tmp;
	int v;
	memset(t, 0, sizeof(*t));
	memcpy(t->m.name, x->m.name, sizeof(t->m.name));
	memcpy(t->m.tu, x->m.tu, sizeof(t->m.tu));
	t->kind = x->kind, t->gm = x->gm, t->retry = true;
	tx_one(path, t, until);
	v = atomic_load(&t->m.verdict);
	if (v == V_SKIP)
		return false;
	x->runs++, x->frames += t->frames;
	atomic_fetch_add(&x->m.ms, atomic_load(&t->m.ms));
	if (t->m.bw)
		x->m.bw = t->m.bw, x->m.bh = t->m.bh;
	if (v == V_CORRUPT && !x->hits++)
		memcpy(x->m.txt, t->m.txt, sizeof(x->m.txt));
	if (v == V_CLEAN || v == V_CORRUPT)
		return true;
	if (!x->hits) {
		memcpy(x->m.txt, t->m.txt, sizeof(x->m.txt));
		atomic_store(&x->m.verdict, v);
	}
	return false;
}

/* 原样先坏够几次（不然不知道多久坏一次），再一轮轮换着开关跑，每轮后面再原样跑一次。一直跑到时间用完，坏过的开关不再跑 */
static void tx_retry(const char *path, const struct txrun *bad, int64_t end)
{
	const int64_t t0 = now_ns(), first = t0 + (end - t0) / 4;
	struct txrun *again = tx_add("retry.again", bad->kind, bad->gm, ""), *x[ARRAY(tries)];
	int n = 0, live, rounds, need;
	bool ok = true, moved = true;
	while (ok && again->hits < 6 && now_ns() < (again->hits < 3 ? end : first))
		ok = tx_more(path, again, again->hits < 3 ? end : first);
	/* 原样不再坏：换什么都会「没坏」，说明不了什么，时间都已经用来原样跑了 */
	for (size_t i = 0; i < ARRAY(tries) && again->hits; i++) {
		char nm[24];
		if (tries[i].sysmem_only && bad->gm)
			continue;
		snprintf(nm, sizeof(nm), "retry.%s", tries[i].mode ? bad->gm ? "sysmem" : "gmem" : tries[i].name);
		x[n++] = tx_add(nm, bad->kind, tries[i].mode ? !bad->gm : bad->gm, tries[i].tu);
	}
	/* 起一次驱动要几十到一百毫秒：一次至少跑一秒半，才值得多分几轮。坏得早的省下了时间，就再加一轮，直到用完 */
	rounds = (int)((end - now_ns()) / 1500000000 / (n + 1));
	rounds = rounds < 1 ? 1 : rounds > 3 ? 3 : rounds;
	live = n;
	for (int k = 0; live && moved; k++) {
		const int more = k + 1 < rounds ? rounds - 1 - k : 0; /* 后面还打算跑几轮 */
		int todo = live; /* 这一轮还有几个开关没跑 */
		moved = false;
		for (int i = 0; i < n; i++) {
			if (atomic_load(&x[i]->m.verdict) || x[i]->hits)
				continue;
			moved |= tx_more(path, x[i], now_ns() + (end - now_ns()) / (todo + 1 + more * (live + 1)));
			todo--;
			if (atomic_load(&x[i]->m.verdict) || x[i]->hits)
				live--;
		}
		if (live)
			moved |= tx_more(path, again, now_ns() + (end - now_ns()) / (1 + more * (live + 1)));
	}
	need = tx_need(again->frames, again->hits);
	for (int i = 0; i < n; i++) {
		if (!atomic_load(&x[i]->m.verdict) && !x[i]->hits) {
			x[i]->need = need;
			if (x[i]->frames < need)
				snprintf(x[i]->m.txt, sizeof(x[i]->m.txt), "reason=%s", x[i]->frames ? "too_short" : "time");
			atomic_store(&x[i]->m.verdict, x[i]->frames < need ? V_SKIP : V_CLEAN);
		} else if (x[i]->hits) {
			atomic_store(&x[i]->m.verdict, V_CORRUPT);
		}
	}
	if (again->hits || !atomic_load(&again->m.verdict)) {
		if (!again->runs)
			snprintf(again->m.txt, sizeof(again->m.txt), "reason=time");
		atomic_store(&again->m.verdict, again->hits ? V_CORRUPT : again->runs ? V_CLEAN : V_SKIP);
	}
	atomic_store(&again->m.st, 2);
	for (int i = 0; i < n; i++)
		atomic_store(&x[i]->m.st, 2);
}

static void tx_main(const char *path, int go) __attribute__((noreturn));
static void tx_main(const char *path, int go)
{
	/* 各占总时间的百分之几，启动一次驱动要几十毫秒，算在里面。前面有坏了的，后面的减半，留给重跑 */
	static const struct { const char *name; int kind, gm, pct; } mains[] = {
		{ "layer", K_LAYER, 1, 25 }, { "glyph", K_GLYPH, 1, 25 }, { "layer.sysmem", K_LAYER, 0, 16 }, { "glyph.sysmem", K_GLYPH, 0, 16 } };
	struct txrun *bad = NULL;
	pid_t o = -1;
	ssize_t r;
	int ms;
	prctl(PR_SET_PDEATHSIG, SIGKILL);
	do
		r = read(go, &ms, sizeof(ms));
	while (r < 0 && errno == EINTR);
	if (r != sizeof(ms))
		_exit(0);
	opt_glyph_ms = ms;
	tx->t0 = now_ns();
	/* 手机上旁边总有原厂的驱动在合成画面；虚拟机里没有它，宿主自己就在旁边画 */
	atomic_store(&mx->other, 0), atomic_store(&mx->stop, 0);
	mx->otherr[0] = 0;
	if (!opt_vmbuf && !(o = fork()))
		other_main(opt_other, false, opt_glyph_ms);
	for (size_t i = 0; i < ARRAY(mains); i++) {
		struct txrun *x = tx_add(mains[i].name, mains[i].kind, mains[i].gm, "");
		tx_one(path, x, now_ns() + (int64_t)opt_glyph_ms * 10000 * mains[i].pct / (bad ? 2 : 1));
		if (!bad && atomic_load(&x->m.verdict) == V_CORRUPT)
			bad = x;
	}
	if (bad)
		tx_retry(path, bad, tx_at(93));
	/* 反过来试：故意在那几个寄存器里留下别的值再上传。画错了 = 残值真会弄坏字形图，这一格也看得出来 */
	{
		const int64_t t = now_ns() + (int64_t)opt_glyph_ms * 10000 * 6;
		tx_one(path, tx_add("junk", K_GLYPH, 1, "a2djunk"), t < tx_at(98) ? t : tx_at(98));
	}
	atomic_store(&mx->stop, 1);
	for (int k = 0; o > 0 && k < 50 && waitpid(o, NULL, WNOHANG) != o; k++) {
		usleep(2000);
		if (k == 48)
			kill(o, SIGKILL);
	}
	atomic_store(&tx->done, 1);
	_exit(0);
}

static void tx_fork(const char *path)
{
	int a[2];
	if (!mx) /* 只测字形图：对照表没开，旁边那个驱动要用它的几个字段 */
		mx = mmap(NULL, sizeof(*mx), PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
	tx = mmap(NULL, sizeof(*tx), PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
	if (mx == MAP_FAILED || tx == MAP_FAILED || pipe2(a, O_CLOEXEC))
		return;
	txp.pid = fork();
	if (!txp.pid) {
		close(a[1]);
		tx_main(path, a[0]);
	}
	close(a[0]);
	txp.go = a[1];
}

static int st_texels(void)
{
	struct names badl = { 0 }, err = { 0 }, left = { 0 }, fix = { 0 }, un = { 0 };
	const struct { const char *key; const struct names *l; } lists[] = { { "bad", &badl }, { "err", &err }, { "left", &left }, { "fix", &fix }, { "untried", &un } };
	const char *again = NULL, *junk = NULL, *info, *reason = NULL, *p;
	char where[12] = "";
	int shown = 0, ran = 0, ok = 0, tried = 0, ms = opt_glyph_ms;
	const int64_t t0 = now_ns();
	int64_t end;
	char b[200];
	size_t n;
	/* 平时和对照表共用它那份时间：它用剩多少算多少 */
	if (!opt_glyph_only && opt_gmem && mx && mx != MAP_FAILED && mx->t0 && matrix_used_ms + ms > opt_matrix_ms)
		ms = opt_matrix_ms - matrix_used_ms;
	if (!opt_gmem || !opt_glyph_ms)
		reason = "not_asked";
	else if (txp.pid < 0)
		reason = "no_fork";
	else if (g.drv.driverID != VK_DRIVER_ID_MESA_TURNIP)
		reason = "not_turnip";
	else if (ms < opt_glyph_ms / 4)
		reason = "time"; /* 对照表用光了：它自己有画错的，这里也说明不了什么 */
	if (reason) {
		report(S_TEXELS, "SKIP", "reason=%s", reason);
		return 0;
	}
	(void)!write(txp.go, &ms, sizeof(ms));
	end = now_ns() + ((int64_t)ms + 300) * 1000000;
	for (bool last = false; !last;) {
		last = atomic_load(&tx->done) || now_ns() > end;
		for (; shown < atomic_load(&tx->n); shown++) {
			struct txrun *r = &tx->r[shown];
			const bool retry = !strncmp(r->m.name, "retry.", 6);
			const char *nm = r->m.name;
			char full[40], bins[48] = "", more[48] = "", line[320];
			int v, k;
			if (atomic_load(&r->m.st) != 2) {
				if (!last)
					break;
				give_up(&r->m, V_SKIP, "reason=time", 0);
			}
			v = atomic_load(&r->m.verdict);
			/* 连着交的说不准，后面几次里有说得准的就用它 */
			if (v == V_CORRUPT && strcmp(nm, "junk") && (!where[0] || !strcmp(where, "unknown")) && (p = strstr(r->m.txt, "where=")))
				sscanf(p, "where=%11[a-z]", where);
			if (r->m.bw > 0)
				snprintf(bins, sizeof(bins), "bins=%dx%d ", r->m.bw, r->m.bh);
			snprintf(full, sizeof(full), "tiles.%s", nm);
			if (retry) {
				snprintf(bins + strlen(bins), sizeof(bins) - strlen(bins), "cell=%s ", badl.n ? badl.v[0] : "none");
				snprintf(more, sizeof(more), "hits=%d runs=%d ", r->hits, r->runs);
				if (r->need)
					snprintf(more + strlen(more), sizeof(more) - strlen(more), "need=%d ", r->need);
			}
			/* 一行最多 199 个字符：放不下就从后面整项地丢 */
			k = snprintf(line, sizeof(line), "info=%s %sframes=%d ms=%d %s%s", verdicts[v], bins, r->frames, atomic_load(&r->m.ms), more, r->m.txt);
			for (const int room = 199 - 10 - (int)strlen(full); k > room; line[k] = 0)
				while (k > 0 && line[--k] != ' ')
					;
			say(full, v == V_CLEAN ? "PASS" : "SKIP", "%s", line);
			if (!strcmp(nm, "junk")) {
				junk = verdicts[v];
			} else if (retry) {
				if (!strcmp(nm + 6, "again")) {
					again = verdicts[v];
				} else if (v == V_CLEAN || v == V_CORRUPT) {
					tried++;
					if (v == V_CLEAN)
						add_name(&fix, nm + 6);
				} else {
					add_name(&un, nm + 6);
				}
			} else if (v == V_SKIP || v == V_SYSMEM) {
				add_name(&left, nm); /* 没轮到；或者要它分块，它没分 */
			} else {
				ran++, ok += v == V_CLEAN;
				if (v == V_CORRUPT)
					add_name(&badl, nm);
				else if (v != V_CLEAN)
					add_name(&err, nm);
			}
		}
		if (!last)
			usleep(5000);
	}
	kill(txp.pid, SIGKILL);
	waitpid(txp.pid, NULL, WNOHANG);
	info = badl.n ? "corrupt" : err.n ? "failed" : left.n || ran < 4 ? "partial" : "clean";
	n = (size_t)snprintf(b, sizeof(b), "info=%s ok=%d/%d ms=%.0f", info, ok, ran, ms_since(t0));
	if (!opt_vmbuf)
		n += (size_t)snprintf(b + n, sizeof(b) - n, " beside=%d", atomic_load(&mx->other));
	if (junk)
		n += (size_t)snprintf(b + n, sizeof(b) - n, " junk=%s", junk);
	if (again)
		n += (size_t)snprintf(b + n, sizeof(b) - n, " again=%s", again);
	if (where[0])
		n += (size_t)snprintf(b + n, sizeof(b) - n, " where=%s", where);
	for (size_t i = 0; i < ARRAY(lists); i++)
		if (lists[i].l->n || (lists[i].l == &fix && badl.n)) {
			n += (size_t)snprintf(b + n, sizeof(b) - n, " %s=", lists[i].key);
			if (lists[i].l->n)
				n += put_names(b + n, sizeof(b) - n, lists[i].l);
			else
				n += (size_t)snprintf(b + n, sizeof(b) - n, "%s", again && !strcmp(again, "clean") ? "unsure" : tried ? "none" : "untested"); /* unsure：原样也没再坏 */
		}
	report(S_TEXELS, !strcmp(info, "clean") ? "PASS" : "SKIP", "%s", b);
	return 0;
}
