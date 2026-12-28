/* 图里的内容会不会坏：对照表（matrix.h）只看渲染通道写到屏幕的位置对不对，这里看「画之前先写好、再采样」的两种图。
     glyph：界面画文字的样子。一张 1024x1024 单通道的字形图加一张小的彩色图，每帧两百来次小块上传（行距、起点都不对齐，内容每帧不同），
            马上按小块画到 1296x2852。三种帧轮着来：整屏重画；读回来只重画不对齐的一条；画到一半再上传、再接着画。
     layer：离屏的透明层。同一块内存反复换着用（先留下别的垃圾），建一张宽度不对齐、高六十来行的图，清成透明、只画一小条，再贴到底图上。
            整个和部分 renderArea，loadOp 的 CLEAR、LOAD、DONT_CARE 都有，只用规范说结果是确定的组合。
   两种都在分块和不分块下各跑一遍，和 CPU 自己合成的底稿逐像素比。坏了就地弄清是图写坏了（where=atlas / layer）还是读的时候出的错
   （where=sample）、还是没让画的地方被盖了（where=outside），再原样重跑、逐个开调试选项重跑。只报情况，没有 FAIL。
   坏了不停下：先照固定的次序把这一帧查一遍（tx_look：是等早了、数据来晚了、CPU 看到旧的、还是真的画错了），修好了接着画。
   只测它的时候（--glyph-only）后一半不一样：旁边没有别的驱动在画，每隔几帧停 1、5、100 毫秒再交，看是不是和抢占、掉电有关。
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
	/* 怎么跑：旁边原厂的驱动也在画；几帧停一下；画完多睡 5 毫秒再看；屏幕那张图用不带缓存的内存；另有一个进程用高优先级的队列插队 */
	bool beside, pause, sleep, plain, high;
	/* 重跑的：好几次合起来算。坏了几次（连着交的几帧算一次）、跑了几次、要画够几帧不坏才算有用 */
	bool retry;
	int hits, runs, need;
	uint32_t worst;      /* 一帧最多坏了多少像素 */
	char say[8];         /* 最近一次坏了查出来像什么，连着几次都是它 */
	int same;
	int early;           /* 画对了的帧里，栅栏说完了、可是再问它又说没完，或者尾标记没到的 */
	int bare, bare_hits; /* 每四次提交有一次不写标记：写标记本身多等一下，怕它把毛病盖住 */
	int first_at;        /* 头一次坏的时候画了几帧（算上那一批） */
	int look_ms;         /* 当场查花了多久，不算画画的时间 */
};
/* 坏了一次，当场看到的。查一步写一步：查到一半干活的卡死、崩了，前面看到的还在。step：正在做哪一步；写完了 st 才变 1（2 = 正在收尾） */
struct txhit { atomic_int st, step; char line[3][200]; };
enum { AT_PIX, AT_WAIT, AT_INVAL, AT_IDLE, AT_GPU, AT_CPU2, AT_WHERE, AT_REDRAW };
static struct tx {
	atomic_int n, done, nhit, high, high_stop;
	int mains, beside; /* 一共几格；旁边的驱动一共画了几帧（不算正在画的那个） */
	struct txhit hit[6];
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
enum { SCR_SIZE = TX_W * TX_H * 4 };
static struct txw {
	uint32_t n; /* 几张屏幕那样的图 */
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
	uint32_t *scr[MAXI], *prev[MAXI]; /* 底稿；画这一帧以前图里是什么 */
	uint32_t *keep;                   /* 坏了的那一帧的底稿，留着和重算的比 */
	uint8_t *shot;                    /* 坏了的那一帧，刚看到时的样子；shot_on：screen_px 读它，不读屏幕 */
	bool shot_on;
	int row[3];                       /* 头一个坏的那一行坏了几个：头一眼、马上重读、只刷这一行的 CPU 缓存以后。-1：没刷成 */
	VkCommandBuffer cb[MAXI], look;
	VkFence fence[MAXI];
	/* 每次提交一头一尾让 GPU 往一小块内存里写这次的编号。这块内存 CPU 不缓存。编号 0 = 这次没写 */
	struct buf mk;
	bool mark;
	uint32_t tag[MAXI], tags;
	struct { int ms, fence; bool head, tail; } seen[MAXI]; /* 等到以后、看画面以前记下的 */
	bool unready;                     /* 有栅栏还没真完，不能重置 */
	struct buf out;                   /* 让 GPU 把屏幕那张图抄过来、抄回去 */
	uint32_t bg[MAXI];
	int mode[MAXI];
	bool fresh[MAXI];                 /* 这张图上次坏了：下一帧整张重画，不许读回来接着画 */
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
	T.n = (uint32_t)n;
	for (int i = 0; i < n; i++) {
		if (new_linear(&T.im[i], &T.b[i], &T.sl[i], TX_W, TX_H, VK_IMAGE_LAYOUT_UNDEFINED) || new_fence(&T.fence[i]))
			goto out;
		if (plain_mem == 1 && T.b[i].cached)
			FAILF("reason=no_plain_memory");
		if (!(T.scr[i] = calloc(TX_W * 4, TX_H)) || !(T.prev[i] = calloc(TX_W * 4, TX_H)))
			FAILF("err=host_oom");
	}
	plain_mem = 0;
	if (!(T.keep = malloc(SCR_SIZE)) || !(T.shot = malloc(T.sl[0].offset + T.sl[0].rowPitch * TX_H)))
		FAILF("err=host_oom");
	if (new_buf(&T.out, SCR_SIZE, VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT))
		goto out;
	if (g.marker) {
		plain_mem = 1;
		if (new_buf(&T.mk, 64, VK_BUFFER_USAGE_TRANSFER_DST_BIT))
			goto out;
		plain_mem = 0;
		g.marker = T.mk.coherent;
		memset(T.mk.p, 0, 64);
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

/* 第 i 张图这次提交的头、尾标记到了没有 */
static bool marked(int i, int tail) { return T.tag[i] && atomic_load((_Atomic uint32_t *)T.mk.p + i * 2 + tail) == T.tag[i]; }
/* 开始录第 i 张图的一帧 */
static int tx_begin(int i)
{
	T.c = T.cb[i], T.slot = i, T.nq[i] = 0;
	T.tag[i] = T.mark ? ++T.tags : 0;
	if (begin(T.c))
		return -1;
	if (T.tag[i])
		vkCmdWriteBufferMarkerAMD(T.c, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, T.mk.b, (VkDeviceSize)i * 8, T.tag[i]);
	return 0;
}
/* 录完、交出去；等它。1 = 等不到 */
static int tx_go(int i)
{
	to_host(T.c, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT);
	if (T.tag[i])
		vkCmdWriteBufferMarkerAMD(T.c, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, T.mk.b, (VkDeviceSize)i * 8 + 4, T.tag[i]);
	TRY(vkEndCommandBuffer(T.c));
	return submit(T.c, 0, NULL, 0, NULL, T.fence[i]);
out:
	return -1;
}
static int tx_wait(struct txrun *r, int i)
{
	const int64_t t0 = now_ns();
	VkResult s = vkWaitForFences(g.dev, 1, &T.fence[i], VK_TRUE, (uint64_t)tx_wait_ns());
	if (s == VK_TIMEOUT)
		return 1;
	TRY(s);
	/* 先记下来再看画面：反过来的话，看画面花的几毫秒里标记可能刚好到了 */
	T.seen[i].tail = marked(i, 1), T.seen[i].head = marked(i, 0);
	T.seen[i].fence = vkGetFenceStatus(g.dev, T.fence[i]);
	T.seen[i].ms = (int)ms_since(t0);
	if (T.seen[i].fence == VK_SUCCESS)
		TRY(vkResetFences(g.dev, 1, &T.fence[i]));
	else
		T.unready = true;
	atomic_store(&r->m.t0, now_ns());
	return for_cpu(&T.b[i]);
out:
	return -1;
}
/* 真的等到都完了 */
static int tx_idle(void)
{
	TRY(vkDeviceWaitIdle(g.dev));
	if (T.unready)
		TRY(vkResetFences(g.dev, T.n, T.fence));
	T.unready = false;
	return 0;
out:
	return -1;
}

static const uint8_t *screen_row(int i, int y) { return (T.shot_on ? T.shot : (uint8_t *)T.b[i].p) + T.sl[i].offset + (size_t)y * T.sl[i].rowPitch; }
static uint32_t screen_px(int i, int x, int y)
{
	uint32_t v;
	memcpy(&v, screen_row(i, y) + (size_t)x * 4, 4);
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
		if (!memcmp(screen_row(i, y) + (size_t)a.offset.x * 4, T.scr[i] + (size_t)y * TX_W + a.offset.x, a.extent.width * 4))
			continue;
		for (int x = a.offset.x; x < a.offset.x + (int)a.extent.width; x++)
			if (bad_px(i, x, y) && !bad++)
				*bx = x, *by = y;
	}
	return bad;
}

static int row_odd(const void *d, const uint32_t *want)
{
	int n = 0;
	atomic_thread_fence(memory_order_seq_cst); /* 每次都真的去读，不许编译器拿上一次读到的顶 */
	for (int x = 0; x < TX_W; x++)
		n += ((const uint32_t *)d)[x] != want[x];
	return n;
}
/* 有没有坏的。一碰到坏的那一行，先只动这一行：重读、刷它的 CPU 缓存、再读，三次只隔几微秒。不能先抄整张图：
   一抄就是十几 MB，CPU 缓存里旧的那几行会被挤出去，旧缓存就看成「过一会自己好了」。
   然后把整张抄下来（T.shot），再在抄下来的那份上慢慢数：过几毫秒它可能就自己好了 */
static uint32_t snap(int i, int *bx, int *by)
{
	enum { ATOM = 256 }; /* nonCoherentAtomSize 规范里最大是它 */
	VkMappedMemoryRange m = { .sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE, .memory = T.b[i].m, .size = VK_WHOLE_SIZE };
	const VkDeviceSize size = T.sl[i].offset + T.sl[i].rowPitch * TX_H;
	const uint32_t *want;
	uint32_t line[TX_W + 2 * ATOM / 4];
	VkDeviceSize at, end;
	uint32_t bad;
	int y = 0;
	while (y < TX_H && !memcmp(screen_row(i, y), T.scr[i] + (size_t)y * TX_W, TX_W * 4))
		y++;
	if (y == TX_H)
		return 0;
	want = T.scr[i] + (size_t)y * TX_W;
	at = T.sl[i].offset + (VkDeviceSize)y * T.sl[i].rowPitch;
	m.offset = at / ATOM * ATOM, end = (at + TX_W * 4 + ATOM - 1) / ATOM * ATOM;
	if (end < T.b[i].size)
		m.size = end - m.offset;
	end = end < size ? end : size;
	memcpy(line, (uint8_t *)T.b[i].p + m.offset, end - m.offset);
	T.row[0] = row_odd(line + (at - m.offset) / 4, want), T.row[1] = row_odd(screen_row(i, y), want);
	T.row[2] = vkInvalidateMappedMemoryRanges(g.dev, 1, &m) == VK_SUCCESS ? row_odd(screen_row(i, y), want) : -1;
	memcpy(T.shot, T.b[i].p, size);
	memcpy(T.shot + m.offset, line, end - m.offset); /* 这一段可能刷好了，留头一眼的 */
	*bx = 0, *by = y;
	T.shot_on = true;
	bad = differ(i, whole(&T.im[i]), bx, by);
	T.shot_on = false;
	return bad ? bad : 1; /* 抄的这一下里就全好了 */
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
	bool reload; /* 图里可能已经坏了：下一帧先把整张照 now 重新传一遍 */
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
	if (G.reload && half != 2) {
		for (int i = 0; i < 2; i++) {
			const size_t size = (size_t)ts[i]->im.w * ts[i]->im.h * ts[i]->bpp;
			const VkBufferImageCopy all = { .bufferOffset = G.off = (G.off + 3) & ~(size_t)3, .imageSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 }, .imageExtent = { ts[i]->im.w, ts[i]->im.h, 1 } };
			memcpy((uint8_t *)G.up[slot].p + G.off, ts[i]->now, size);
			G.off += size;
			vkCmdCopyBufferToImage(T.c, G.up[slot].b, ts[i]->im.i, VK_IMAGE_LAYOUT_GENERAL, 1, &all);
			img_barrier(T.c, ts[i]->im.i, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
				    VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);
		}
		G.reload = false;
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
/* 新的一帧：现在的底稿变成「以前是什么」。整张重画的不用抄。again：同一帧重画，以前的样子不变 */
static void turn_page(int slot, bool strip, bool again)
{
	uint32_t *t = T.scr[slot];
	if (strip)
		memcpy(again ? T.scr[slot] : T.prev[slot], again ? T.prev[slot] : T.scr[slot], SCR_SIZE);
	else if (!again)
		T.scr[slot] = T.prev[slot], T.prev[slot] = t;
}
static int glyph_frame(int slot, uint32_t frame, bool again)
{
	const uint32_t bg = T.bg[slot] = 0xFF503010u | (frame & 63) << 8;
	const int mode = again ? T.mode[slot] : frame < MAXI || T.fresh[slot] ? 0 : (int)((frame + frame / 3) % 3), at = (int)(frame * 37 % 532);
	VkRect2D a = whole(&T.im[slot]);
	int n;
	rnd_s = mix(frame + 1) | 1;
	T.mode[slot] = mode, T.fresh[slot] = false, G.nu[slot] = 0, G.off = UP_SLACK;
	turn_page(slot, mode == 1, again);
	memcpy(G.a0[slot], G.a.now, ATLAS * ATLAS), memcpy(G.s0[slot], G.s.now, SMALL * SMALL * 4);
	if (tx_begin(slot))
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

/* 第一个坏点落在底色上，贴上去的图坏没坏就没人看过。让 GPU 把图抄出来，和现在该有的样子比。返回坏了几个像素，-1：没抄成 */
static int64_t pics_bad(struct tex *const *t, int n)
{
	int64_t bad = 0;
	if (begin(T.look))
		return -1;
	for (int i = 0; i < n; i++) {
		const VkBufferImageCopy c = { .bufferOffset = (VkDeviceSize)i << 20, .imageSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 }, .imageExtent = { t[i]->im.w, t[i]->im.h, 1 } };
		img_barrier(T.look, t[i]->im.i, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_ACCESS_MEMORY_WRITE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
			    VK_ACCESS_TRANSFER_READ_BIT);
		vkCmdCopyImageToBuffer(T.look, t[i]->im.i, VK_IMAGE_LAYOUT_GENERAL, T.out.b, 1, &c);
	}
	to_host(T.look, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);
	if (run(T.look, NULL) || for_cpu(&T.out))
		return -1;
	for (int i = 0; i < n; i++) {
		const uint8_t *const d = (const uint8_t *)T.out.p + ((size_t)i << 20);
		for (uint32_t k = 0; k < t[i]->im.w * t[i]->im.h; k++)
			bad += memcmp(d + (size_t)k * t[i]->bpp, t[i]->now + (size_t)k * t[i]->bpp, t[i]->bpp) != 0;
	}
	return bad;
}
static const char *pics(char *b, int64_t bad) { return bad < 0 ? "none" : !bad ? "ok" : (sprintf(b, "%lld", (long long)bad), b); }

/* 坏了：屏幕第一个坏点是哪个方块、图里的哪一块、像什么；图现在是不是坏的（抄出来看一次，用着色器再读一次）。写进 why。
   和底稿（T.scr）比，不和图比：画到一半再上传的那种帧，前一半画的方块里本来就该是上传以前的内容 */
static void glyph_autopsy(int slot, uint32_t bad, int bx, int by)
{
	const char *const mode = modes[T.mode[slot]];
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
		snprintf(why, sizeof(why), "where=screen bad=%u at=%d:%d pics=%s mode=%s", bad, bx, by, pics(shift, pics_bad((struct tex *const[]){ &G.a, &G.s }, 2)), mode);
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
			T.c = T.look, T.slot = slot, T.shot_on = false;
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
#define LAYER_BG(frame) (0xFF604020u | ((frame) & 31))
static void layer_compose(uint32_t frame)
{
	pass_begin(g.rp, &T.im[0], T.scr[0], whole(&T.im[0]), LAYER_BG(frame));
	quad(NULL, false, 0, 700, TX_W, 1100, 0, 0, 0xFF207050u);
	for (int i = 0; i < NLAYER; i++)
		quad(&L.t[i], true, L.x[i], L.y[i], (int)L.t[i].im.w, (int)L.t[i].im.h, 0, 0, 0);
	vkCmdEndRenderPass(T.c);
}

static int layer_frame(uint32_t frame, bool again)
{
	struct tex *const junk = L.junk;
	rnd_s = mix(frame + 77) | 1;
	T.mode[0] = 0, T.bg[0] = LAYER_BG(frame);
	turn_page(0, false, again);
	TRY(vkResetDescriptorPool(g.dev, T.pool, 0));
	if (tx_begin(0))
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
	struct tex *all[NLAYER];
	char num[24];
	for (int i = 0; i < NLAYER; i++)
		all[i] = &L.t[i];
	for (int i = 0; i < NLAYER; i++)
		if (bx >= L.x[i] && by >= L.y[i] && bx < L.x[i] + (int)L.t[i].im.w && by < L.y[i] + (int)L.t[i].im.h)
			k = i;
	if (k < 0) {
		snprintf(why, sizeof(why), "where=screen bad=%u at=%d:%d pics=%s", bad, bx, by, pics(num, pics_bad(all, NLAYER)));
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
	if (n && x16 * 10 >= nx * 9 && y4 * 10 >= ny * 9)
		grid = y16 * 10 >= ny * 9 ? "16x16" : "16x4";
	/* 层还在：原样再贴一次。还是坏的 = 层里就是坏的 */
	if (!begin(T.look)) {
		T.c = T.look, T.shot_on = false;
		layer_compose(frame);
		to_host(T.c, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT);
		if (!run(T.look, NULL) && !for_cpu(&T.b[0]))
			where = differ(0, (VkRect2D){ { L.x[k], L.y[k] }, { L.t[k].im.w, L.t[k].im.h } }, &ax, &ay) ? "layer" : "sample";
	}
	snprintf(why, sizeof(why), "where=%s grid=%s colors=%u%s way=%s size=%ux%u bad=%u in=%d:%d+%dx%d", where, grid, ncol, ncol == ARRAY(col) ? "+" : "", ways[L.how[k]], L.t[k].im.w,
		 L.t[k].im.h, n, x0, y0, x1 - x0 + 1, y1 - y0 + 1);
}

/* ---- 坏了当场取证 ---- */
/* 坏了的这一帧：坏在哪几行，坏的像素像什么。都和留下的那份底稿（T.keep）比，读的是刚看到时抄下的样子（T.shot）。
   一个像素可能同时像几样，按这个次序只算一样：上一帧同一个位置的 / 全 0 / 这一帧的底色 / 隔一块同一个位置的 / 都不像 */
struct pix { uint32_t bad, up, low, prev, zero, clear, bin, other, map, got, want; int x, y, last; };
enum { BIN_H = 1440 }; /* 强制分块时 Turnip 在 A830 上给这个大小分的两块，上面那块 1440 行 */
static struct pix pix_of(int i)
{
	struct pix p = { 0 };
	for (int y = 0; y < TX_H; y++) {
		const uint32_t *d = (const uint32_t *)(const void *)(T.shot + T.sl[i].offset + (size_t)y * T.sl[i].rowPitch), *k = T.keep + (size_t)y * TX_W, *o = T.prev[i] + (size_t)y * TX_W,
			       *b = y >= BIN_H ? k - (size_t)BIN_H * TX_W : y + BIN_H < TX_H ? k + (size_t)BIN_H * TX_W : NULL;
		if (!memcmp(d, k, TX_W * 4))
			continue;
		for (int x = 0; x < TX_W; x++) {
			if (d[x] == k[x])
				continue;
			if (!p.bad++)
				p.x = x, p.y = y, p.got = d[x], p.want = k[x];
			++*(y < BIN_H ? &p.up : &p.low);
			++*(d[x] == o[x] ? &p.prev : !d[x] ? &p.zero : d[x] == T.bg[i] ? &p.clear : b && d[x] == b[x] ? &p.bin : &p.other);
			p.last = y, p.map |= 1u << y * 32 / TX_H;
		}
	}
	return p;
}

/* GPU 自己把屏幕那张图抄到另一块内存里，再看坏了几个。-1：没抄成 */
static int64_t gpu_sees(int i)
{
	int64_t n = 0;
	if (begin(T.look))
		return -1;
	copy_out(T.look, &T.im[i], T.out.b, 0);
	if (run(T.look, NULL) || for_cpu(&T.out))
		return -1;
	for (int k = 0; k < TX_W * TX_H; k++)
		n += ((uint32_t *)T.out.p)[k] != T.keep[k];
	return n;
}

/* 同一帧从头再来一遍：底稿重新算（同样的帧号，用当时的字形图），再画一次。返回同 tx_wait */
static int redo(struct txrun *r, int i, uint32_t frame)
{
	if (r->kind == K_LAYER) {
		layer_free();
		return layer_frame(frame, true) ? -1 : tx_wait(r, i);
	}
	memcpy(G.a.now, G.a0[i], ATLAS * ATLAS), memcpy(G.s.now, G.s0[i], SMALL * SMALL * 4);
	G.reload = true;
	if (T.mode[i] == 1) {
		/* 只重画一条的：先把它以外的恢复成画之前的样子 */
		const VkBufferImageCopy c = { .imageSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 }, .imageExtent = { TX_W, TX_H, 1 } };
		const VkMappedMemoryRange m = { .sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE, .memory = T.out.m, .size = VK_WHOLE_SIZE };
		memcpy(T.out.p, T.prev[i], SCR_SIZE);
		if (!T.out.coherent)
			TRY(vkFlushMappedMemoryRanges(g.dev, 1, &m));
		if (begin(T.look))
			goto out;
		img_barrier(T.look, T.im[i].i, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
			    VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);
		vkCmdCopyBufferToImage(T.look, T.out.b, T.im[i].i, VK_IMAGE_LAYOUT_GENERAL, 1, &c);
		img_barrier(T.look, T.im[i].i, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
			    VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, VK_ACCESS_COLOR_ATTACHMENT_READ_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT);
		if (run(T.look, NULL))
			goto out;
	}
	return glyph_frame(i, frame, true) ? -1 : tx_wait(r, i);
out:
	return -1;
}

/* 当场查的一份。各步还坏几个像素，-1 = 没做到那一步 */
struct look {
	const char *cell, *mode, *say;
	int gm, slot, batch, also, wait, fence;
	uint32_t frame, bad;
	bool has, head;
	int tail[4]; /* 写没写标记（has）；尾标记到没到：头一眼、5、50 毫秒后、全停以后。-1 = 没做到那一步 */
	int64_t now, soon, later, inval, idle, gpu, cpu2, ref, again;
};
static const char *num(char *b, int64_t v) { return v < 0 ? "none" : (sprintf(b, "%lld", (long long)v), b); }
static const char *arrived(bool has, int yes) { return !has || yes < 0 ? "none" : yes ? "ok" : "no"; }
static void look_head(struct txhit *o, const struct look *k)
{
	snprintf(o->line[0], sizeof(o->line[0]), "info=corrupt cell=%s gmem=%d frame=%u slot=%d batch=%d also=%d mode=%s say=%s fence=%s wait=%d head=%s tail=%s", k->cell, k->gm, k->frame, k->slot, k->batch,
		 k->also, k->mode, k->say, k->fence == VK_SUCCESS ? "ready" : k->fence == VK_NOT_READY ? "busy" : "error", k->wait, arrived(k->has, k->head), arrived(k->has, k->tail[0]));
}
/* 做完一步写一次，next = 接着做哪一步。全是最大的数时也放得下一行（199 个字符，前头占 25 个） */
static void look_step(struct txhit *o, const struct look *k, int next)
{
	char b[10][24], tails[24] = "none";
	if (!o)
		return;
	if (k->has)
		snprintf(tails, sizeof(tails), "%s/%s/%s/%s", arrived(true, k->tail[0]), arrived(true, k->tail[1]), arrived(true, k->tail[2]), arrived(true, k->tail[3]));
	snprintf(o->line[2], sizeof(o->line[2]), "first=%u row=%d/%d/%s now=%s soon=%s later=%s inval=%s idle=%s gpu=%s cpu2=%s ref=%s redraw=%s tails=%s", k->bad, T.row[0], T.row[1], num(b[0], T.row[2]),
		 num(b[1], k->now), num(b[2], k->soon), num(b[3], k->later), num(b[4], k->inval), num(b[5], k->idle), num(b[6], k->gpu), num(b[7], k->cpu2),
		 k->ref < 0 ? "none" : k->ref ? "diff" : "same", num(b[8], k->again), tails);
	atomic_store(&o->step, next);
}

/* 第 i 张图的这一帧坏了 bad 个像素，第一个在 (x,y)。交上去的都等到了，这里不再交新的，先看：
     1. 等到它的时候栅栏、头尾标记是什么（tx_wait 里、看画面以前记的）；头一个坏的那一行马上重读、刷了 CPU 缓存再读（snap 里做完了）；
     2. 坏的像素；3. 过 5、50 毫秒再读；4. 刷掉 CPU 的缓存再读；5. 真的等到设备空了再读；
     6. 让 GPU 抄一份出来看，抄完 CPU 再看一次原来那张：抄之前 GPU 要把自己缓存里的写回内存，这一写可能就把它治好了；
   再画：7. 查坏在哪张图里（glyph_autopsy、layer_autopsy，写进 why）；8. 底稿重算一遍、同一帧重画一遍。
   前几步有先后：后一步变好，也可能只是时间更久了，所以要几次都一样才算数。
   say = 像什么：ref 底稿自己变了；early 尾标记没到（或者栅栏自己又说没完）、过一会好了；cache 不刷还坏、一刷 CPU 缓存就好；
   late 尾标记到了、刷了也还坏、过一会才好；healed 没有标记可看、过一会好了；idle 等到设备空了才好；flush GPU 又动了一次那张图，CPU 才看到对的；
   map GPU 抄出来的是好的，抄完 CPU 看着还是坏的；cut 尾标记始终没到，画面也没好；wrote GPU 抄出来的也坏、重画就好；
   draw 重画还坏；unsure 查到一半出错了。false：后面没法接着画了 */
static bool tx_look(struct txrun *r, int i, uint32_t frame, int n, int also, uint32_t bad, int x, int y)
{
	static const char *const cells[] = { "glyph", "layer" };
	const int64_t t0 = now_ns();
	const VkRect2D all = whole(&T.im[i]);
	const VkMappedMemoryRange m = { .sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE, .memory = T.b[i].m, .size = VK_WHOLE_SIZE };
	const bool has = T.tag[i] != 0, first = T.seen[i].tail;
	struct look k = { .cell = r->m.name[0] ? r->m.name : cells[r->kind], .mode = r->kind == K_GLYPH ? modes[T.mode[i]] : "layer", .say = "unsure", .gm = r->gm, .slot = i, .batch = n, .also = also,
		.wait = T.seen[i].ms, .fence = T.seen[i].fence, .frame = frame, .bad = bad, .has = has, .head = T.seen[i].head, .tail = { first, -1, -1, -1 },
		.now = -1, .soon = -1, .later = -1, .inval = -1, .idle = -1, .gpu = -1, .cpu2 = -1, .ref = -1, .again = -1 };
	bool ok = false;
	struct txhit *o = NULL;
	struct pix p;
	int ax, ay;
#define GONE(v) ((v) >= 0 && (v) <= bad / 50) /* 好了：剩下的不到五十分之一 */
	/* 每格最多占三个位置，别让一格把六个都用光 */
	if (r->hits <= 3) {
		const int at = atomic_fetch_add(&tx->nhit, 1);
		if (at < (int)ARRAY(tx->hit))
			o = &tx->hit[at], look_head(o, &k), look_step(o, &k, AT_PIX);
	}
	memcpy(T.keep, T.scr[i], SCR_SIZE);
	k.now = differ(i, all, &ax, &ay);
	p = pix_of(i);
	if (o)
		snprintf(o->line[1], sizeof(o->line[1]), "bad=%u up=%u low=%u rows=%d-%d map=%08x prev=%u zero=%u clear=%u bin=%u other=%u at=%d:%d got=%08x want=%08x", p.bad, p.up, p.low, p.y, p.last, p.map,
			 p.prev, p.zero, p.clear, p.bin, p.other, p.x, p.y, p.got, p.want);
	look_step(o, &k, AT_WAIT);
	if (now_ns() - t0 < 5000000)
		usleep((useconds_t)((5000000 - (now_ns() - t0)) / 1000));
	k.tail[1] = marked(i, 1), k.soon = differ(i, all, &ax, &ay);
	if (now_ns() - t0 < 50000000)
		usleep((useconds_t)((50000000 - (now_ns() - t0)) / 1000));
	k.tail[2] = marked(i, 1), k.later = differ(i, all, &ax, &ay);
	atomic_store(&r->m.t0, now_ns());
	look_step(o, &k, AT_INVAL);
	if (vkInvalidateMappedMemoryRanges(g.dev, 1, &m) == VK_SUCCESS)
		k.inval = differ(i, all, &ax, &ay);
	look_step(o, &k, AT_IDLE);
	if (!tx_idle() && !for_cpu(&T.b[i])) {
		k.tail[3] = marked(i, 1), k.idle = differ(i, all, &ax, &ay);
		look_step(o, &k, AT_GPU);
		k.gpu = gpu_sees(i);
		look_step(o, &k, AT_CPU2);
		if (k.gpu >= 0 && vkInvalidateMappedMemoryRanges(g.dev, 1, &m) == VK_SUCCESS)
			k.cpu2 = differ(i, all, &ax, &ay);
		atomic_store(&r->m.t0, now_ns());
		look_step(o, &k, AT_WHERE);
		why[0] = 0;
		T.shot_on = true;
		if (r->kind == K_GLYPH)
			glyph_autopsy(i, bad, x, y);
		else
			layer_autopsy(frame, bad, x, y);
		T.shot_on = false;
		if (!r->m.txt[0])
			snprintf(r->m.txt, sizeof(r->m.txt), "%.149s", why);
		look_step(o, &k, AT_REDRAW);
		if (k.gpu >= 0 && !redo(r, i, frame)) {
			k.ref = 0;
			for (int j = 0; j < TX_W * TX_H; j++)
				k.ref += T.scr[i][j] != T.keep[j];
			k.again = differ(i, all, &ax, &ay);
			ok = true;
		}
	}
	if (k.ref > 0)
		k.say = "ref";
	else if (((has && !first) || k.fence == VK_NOT_READY) && (GONE(k.now) || GONE(k.soon) || GONE(k.later) || GONE(k.inval) || GONE(k.idle)))
		k.say = "early";
	else if (has && !first && k.tail[2] < 1 && k.tail[3] < 1)
		k.say = "cut";
	else if (T.row[1] > 0 && T.row[2] >= 0 && T.row[2] <= T.row[0] / 50)
		k.say = "cache";
	else if (GONE(k.now) || GONE(k.soon) || GONE(k.later))
		k.say = has ? "late" : "healed";
	else if (GONE(k.inval))
		k.say = "cache";
	else if (GONE(k.idle))
		k.say = "idle";
	else if (GONE(k.cpu2))
		k.say = "flush";
	else if (GONE(k.gpu))
		k.say = "map";
	else if (ok)
		k.say = GONE(k.again) ? "wrote" : "draw";
#undef GONE
	/* 没写标记的那次说不出是早还是晚，和前面的不一样也不算推翻 */
	if (has || !r->say[0] || !strcmp(r->say, k.say)) {
		r->same = strcmp(r->say, k.say) ? 1 : r->same + 1;
		snprintf(r->say, sizeof(r->say), "%s", k.say);
	}
	if (o) {
		look_head(o, &k), look_step(o, &k, AT_REDRAW);
		atomic_store(&o->st, 1);
	}
	r->look_ms += (int)ms_since(t0);
	return ok;
}

/* ---- 干活的 ---- */
static void tx_run(struct txrun *r)
{
	static const int rest[] = { 0, 1, 5, 100 };
	int n = r->kind == K_GLYPH ? MAXI : 1; /* 字形图：三帧连着交、中间不等，和只交一帧（坏了能马上看图里是不是坏的）轮着来 */
	const int64_t t0 = now_ns();
	int ver = V_FAILED, h = 0, f = 0;
	bool more = true;
	why[0] = 0;
	if (r->kind == K_GLYPH ? glyph_up() : layer_up()) {
		if (!strncmp(why, "reason=", 7))
			ver = V_SKIP;
		goto out;
	}
	/* 至少每种帧、每种写法各一次。坏了接着画；连着三次查出来都一样，就不再跑这一格，省下的时间拿去换选项 */
	for (unsigned k = 0; more && (f < (r->kind == K_GLYPH ? MAXI * 2 : 2) || now_ns() < r->until); k++) {
		uint32_t bad[MAXI] = { 0 };
		int x[MAXI] = { 0 }, y[MAXI] = { 0 }, first = -1, also = 0;
		if (r->pause && rest[k / 4 % 4])
			usleep((useconds_t)rest[k / 4 % 4] * 1000);
		atomic_store(&r->m.t0, now_ns());
		/* 不写标记的那四分之一：连着的两批（字形图是交三帧、交一帧各一批），位置每轮挪一挪，和停多久、画哪种都错开。
		   不然比的就不只是「写没写标记」了。头几批都写：v173 在虚拟机里第一批就坏过 */
		T.mark = g.marker && k / 2 % 4 != (k / 8 + 2) % 4;
		for (int i = 0; i < n; i++)
			if (r->kind == K_GLYPH ? glyph_frame(i, (uint32_t)(f + i), false) : layer_frame((uint32_t)f, false))
				goto out;
		for (int i = 0; i < n; i++)
			if ((h = tx_wait(r, i)))
				goto stuck;
		if (r->sleep)
			usleep(5000);
		log_lay = 0;
		if (r->kind == K_LAYER)
			log_w = L.t[0].im.w, log_h = L.t[0].im.h;
		log_take(&r->m, TX_W, TX_H);
		if (r->kind == K_LAYER && log_lay)
			r->m.lay = log_lay;
		for (int i = 0; i < n; i++) {
			if ((bad[i] = first < 0 ? snap(i, &x[i], &y[i]) : differ(i, whole(&T.im[i]), &x[i], &y[i]))) {
				first < 0 ? (void)(first = i) : (void)also++;
				r->worst = bad[i] > r->worst ? bad[i] : r->worst;
			} else if (T.seen[i].fence != VK_SUCCESS || (T.tag[i] && !T.seen[i].tail)) {
				r->early++;
			}
		}
		r->bare += T.mark ? 0 : n, r->bare_hits += !T.mark && first >= 0;
		r->frames = f + n;
		if (first >= 0) {
			if (!r->hits++)
				r->first_at = r->frames;
			more = r->hits <= 6 ? tx_look(r, first, (uint32_t)(f + first), n, also, bad[first], x[first], y[first]) && r->same < 3 : true;
			if (r->retry && !r->high)
				more = false;
			/* 下一帧起从头来：图全都整张重画，字形图整张重传 */
			for (int i = 0; i < MAXI; i++)
				T.fresh[i] = true;
			G.reload = true;
		}
		if (T.unready && tx_idle())
			goto out;
		f += n;
		if (r->kind == K_LAYER && more)
			layer_free();
		else if (r->kind == K_GLYPH)
			n = MAXI + 1 - n;
	}
	why[0] = 0, h = 0;
	ver = V_CLEAN;
	if (r->gm && r->m.bw < 0)
		ver = V_SYSMEM; /* 要它分块，它没分 */
	else if (!r->retry && r->kind == K_LAYER && r->m.lay && r->m.lay != 'u' && !strstr(r->m.tu, "noubwc"))
		ver = V_SKIP, h = snprintf(why, sizeof(why), "reason=not_ubwc");
	if (r->kind == K_GLYPH)
		snprintf(why + h, sizeof(why) - (size_t)h, "%suploads=%ld", h ? " " : "", G.ups);
	goto out;
stuck:
	if (h > 0)
		ver = V_HANG, snprintf(why, sizeof(why), "wait_ms=%d", (int)(tx_wait_ns() / 1000000));
out:
	if (r->hits)
		ver = V_CORRUPT; /* 坏过就是坏过，后面怎么停下的不管 */
	else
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
	plain_mem = r->plain;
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

/* 旁边画着的两种：原厂的驱动；自己的驱动、高优先级的队列，每毫秒插一次队。要它在就起，不要就停 */
static pid_t pid_other = -1, pid_high = -1;
static void leave(pid_t *p, atomic_int *stop)
{
	atomic_store(stop, 1);
	for (int k = 0; *p > 0 && k < 50 && waitpid(*p, NULL, WNOHANG) != *p; k++) {
		usleep(2000);
		if (k == 48)
			kill(*p, SIGKILL);
	}
	*p = -1;
}
static void high_main(const char *path) __attribute__((noreturn));
static void high_main(const char *path)
{
	struct img im;
	VkCommandBuffer cb;
	quiet();
	set_tu("hiprio", " gmem sysmem rplog a2djunk "); /* 补丁 0015：kgsl 上这个词才真的有高优先级 */
	if (open_driver(path) || new_img(&im, 256, 256) || new_cmds(&cb, 1))
		_exit(0);
	for (uint32_t n = 0; !atomic_load(&tx->high_stop); n++) {
		if (begin(cb))
			break;
		draw(cb, &im, 0, n, VK_NULL_HANDLE);
		if (run(cb, NULL))
			break;
		atomic_fetch_add(&tx->high, 1);
		usleep(1000);
	}
	_exit(0);
}
static void beside(const char *path, bool other, bool high)
{
	if (other && pid_other < 0) {
		atomic_store(&mx->other, 0), atomic_store(&mx->stop, 0);
		mx->otherr[0] = 0;
		if (!(pid_other = fork()))
			other_main(opt_other, false, opt_glyph_ms);
	} else if (!other && pid_other > 0) {
		leave(&pid_other, &mx->stop);
		tx->beside += atomic_exchange(&mx->other, 0);
	}
	if (high && pid_high < 0) {
		atomic_store(&tx->high_stop, 0);
		if (!(pid_high = fork()))
			high_main(path);
	} else if (!high && pid_high > 0) {
		leave(&pid_high, &tx->high_stop);
	}
}

/* 干活的自己没能说完就没了。坏过的还是算坏了 */
static void tx_gone(struct txrun *r, int ver, const char *fmt, int x)
{
	const size_t n = strlen(r->m.txt);
	if (!r->hits) {
		give_up(&r->m, ver, fmt, x);
		return;
	}
	snprintf(r->m.txt + n, sizeof(r->m.txt) - n, "%sthen=%s", n ? " " : "", verdicts[ver]);
	atomic_store(&r->m.verdict, V_CORRUPT);
	atomic_store(&r->m.st, 2);
}

/* 干活的没了，它查到一半的那几份：标上停在哪一步，前面看到的照样报 */
static void tx_close(void)
{
	static const char *const at[] = { "pix", "wait", "inval", "idle", "gpu", "cpu2", "where", "redraw" };
	for (int k = 0; k < (int)ARRAY(tx->hit) && k < atomic_load(&tx->nhit); k++) {
		struct txhit *o = &tx->hit[k];
		int open = 0;
		if (atomic_compare_exchange_strong(&o->st, &open, 2)) {
			const size_t n = strlen(o->line[0]);
			snprintf(o->line[0] + n, sizeof(o->line[0]) - n, "%scut_at=%s", n ? " " : "", at[atomic_load(&o->step)]);
			atomic_store(&o->st, 1);
		}
	}
}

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
	beside(path, r->beside, r->high);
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
				tx_gone(r, V_CRASH, "signal=%d", WIFSIGNALED(s) ? WTERMSIG(s) : 0), stuck++;
			else
				stuck += atomic_load(&r->m.verdict) == V_HANG;
			for (int k = 0; !dead && k < 100 && waitpid(w, NULL, WNOHANG) != w; k++)
				usleep(2000);
			tx_close();
			return;
		}
		if (atomic_load(&r->m.t0) > mark)
			mark = atomic_load(&r->m.t0);
		if (now_ns() - mark > tx_wait_ns() * 2 || now_ns() > tx_at(100)) {
			const bool slow = now_ns() - mark < tx_wait_ns();
			kill(w, SIGKILL);
			tx_gone(r, slow ? V_SKIP : V_HANG, slow ? "reason=time" : "wait_ms=%d", (int)((now_ns() - mark) / 1000000));
			stuck += !slow;
			for (int k = 0; k < 100 && waitpid(w, NULL, WNOHANG) != w; k++) /* 等它真的没了：它可能正写着当场查的那几行 */
				usleep(2000);
			tx_close();
			return;
		}
		usleep(2000);
	}
}

/* ---- 坏了以后重跑 ---- */
/* 换的开关。mode = 换成另一种（分块 / 不分块）。坏得多（一帧二十分之一以上）的和坏几个小块的，要问的不一样：
   前一种问的是写回内存、等待、CPU 缓存、被插队；后一种问的是压缩格式和上传 */
enum { BIG = 1, SMALL_ONLY = 2, SYSMEM = 4, MODE = 8, SLEEP = 16, PLAIN = 32, HIGH = 64 };
static const struct { const char *name, *tu; int f; } tries[] = {
	{ "mode", "", MODE },
	{ "storesync", "storesync", BIG },
	{ "sleep", "", BIG | SLEEP },
	{ "uncached", "", BIG | PLAIN },
	{ "hiprio", "", BIG | HIGH }, /* 不是修法，是故意让它被插队：比原样坏得勤才说明问题 */
	{ "noubwc", "noubwc", SMALL_ONLY },
	{ "a2dregs", "a2dregs", SMALL_ONLY },
	{ "sync", "flushall,syncdraw", SMALL_ONLY },
	{ "clearsync", "clearsync", SMALL_ONLY | SYSMEM }, /* 只管不分块时的清除 */
};

/* 毛病是碰运气出的，没用的开关也会碰巧不坏。原样画了 frames 帧、坏了 hits 次，带着开关要画多少帧都不坏才算它有用？
   假定每帧出错的机会一样，没用的开关撑过 need 帧的机会是 (frames / (frames + need))^hits，要它不到百分之一：
   need = frames * (100^(1/hits) - 1)。表里是括号里那个数的一千倍，第一个对应坏了一次。
   前后变了（热了、别的程序停了）也骗不过去：每一轮后面都再原样跑，不坏的话 frames 变大，need 跟着变大。
   可是「机会一样」不一定成立：也许有的进程总坏、有的总不坏（每次启动分到的内存不同）。所以一个进程里坏几次都只算一次，
   只算到它头一次坏的那一帧。这样还是会偶尔说错（电脑上模拟过，这种情形不到百分之二） */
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
	const int high = atomic_load(&tx->high);
	int v;
	memset(t, 0, sizeof(*t));
	memcpy(t->m.name, x->m.name, sizeof(t->m.name));
	memcpy(t->m.tu, x->m.tu, sizeof(t->m.tu));
	t->kind = x->kind, t->gm = x->gm, t->retry = true;
	t->beside = x->beside, t->pause = x->pause, t->sleep = x->sleep, t->plain = x->plain, t->high = x->high;
	tx_one(path, t, until);
	v = atomic_load(&t->m.verdict);
	if (v == V_SKIP) {
		if (strcmp(t->m.txt, "reason=time")) /* 不是没时间，是这个开关在这里没法试 */
			memcpy(x->m.txt, t->m.txt, sizeof(x->m.txt)), atomic_store(&x->m.verdict, v);
		return false;
	}
	if (x->high && atomic_load(&tx->high) == high) {
		snprintf(x->m.txt, sizeof(x->m.txt), "reason=no_high_context");
		atomic_store(&x->m.verdict, V_SKIP);
		return false;
	}
	x->runs++, x->frames += t->frames, x->early += t->early, x->look_ms += t->look_ms;
	atomic_fetch_add(&x->m.ms, atomic_load(&t->m.ms));
	if (t->m.bw)
		x->m.bw = t->m.bw, x->m.bh = t->m.bh;
	if (v == V_CORRUPT && !x->hits)
		memcpy(x->m.txt, t->m.txt, sizeof(x->m.txt));
	if (t->say[0])
		x->same = t->same + (strcmp(x->say, t->say) ? 0 : x->same), memcpy(x->say, t->say, sizeof(x->say));
	x->hits += t->hits;
	if (v == V_CLEAN || v == V_CORRUPT)
		return true;
	if (!x->hits) {
		memcpy(x->m.txt, t->m.txt, sizeof(x->m.txt));
		atomic_store(&x->m.verdict, v);
	}
	return false;
}

/* 一轮轮换着开关跑，每轮前后都再原样跑：原样的加起来最多用三分之一的时间（v173 那次原样的把时间全用完了，开关一个也没轮到）。
   坏了多少次、画了多少帧，连同先前那一格的一起算。一直跑到时间用完，坏过的开关不再跑；帧数不够的只说没跑够。
   坏得稀时，时间平分给几个开关，哪个都画不够：照坏的快慢估一下够试几个，只试排在前头的；一个都不够就不试，全拿去原样再跑，
   多抓几次现场（当场查的那几行比「没跑够」有用） */
static void tx_retry(const char *path, const struct txrun *bad, int64_t end)
{
	const int64_t t0 = now_ns(), cap = (end - t0) / 3;
	const bool big = bad->worst >= TX_W * TX_H / 20;
	struct txrun *again = tx_add("retry.again", bad->kind, bad->gm, ""), *x[ARRAY(tries)];
	int64_t spent;
	int n = 0, live, rounds, need;
	bool ok = true, moved = true;
	again->beside = bad->beside, again->pause = bad->pause;
	while (ok && again->hits + 1 < 6 && now_ns() < t0 + cap / 2)
		ok = tx_more(path, again, t0 + cap / 2);
	for (size_t i = 0; i < ARRAY(tries); i++) {
		char nm[24];
		if (((tries[i].f & SYSMEM) && bad->gm) || ((tries[i].f & BIG) && !big) || ((tries[i].f & SMALL_ONLY) && big))
			continue;
		snprintf(nm, sizeof(nm), "retry.%s", tries[i].f & MODE ? bad->gm ? "sysmem" : "gmem" : tries[i].name);
		x[n] = tx_add(nm, bad->kind, tries[i].f & MODE ? !bad->gm : bad->gm, tries[i].tu);
		x[n]->beside = bad->beside, x[n]->pause = bad->pause, x[n]->sleep = tries[i].f & SLEEP, x[n]->plain = tries[i].f & PLAIN, x[n]->high = tries[i].f & HIGH;
		n++;
	}
	{
		/* 原样的以后也会再坏，坏到六次时 need 约是「平均几帧坏一次」的七倍，拿它估。没用的开关平均画一次的帧数就坏了，
		   早早让出时间，所以头一个按七倍算，再多一个只加三倍 */
		const int64_t frames = bad->frames + again->frames, ms = atomic_load(&bad->m.ms) + atomic_load(&again->m.ms) - bad->look_ms - again->look_ms,
			      one = 7 * (int64_t)(bad->first_at + again->frames) / (1 + again->hits), room = (end - now_ns()) / 1000000 * frames / (ms > 0 ? ms : 1), fit = room < one ? 0 : 1 + (room - one) * 7 / (one * 3 + 1);
		live = fit < n ? (int)fit : n;
		for (int i = live; i < n; i++) {
			snprintf(x[i]->m.txt, sizeof(x[i]->m.txt), "reason=too_rare");
			atomic_store(&x[i]->m.verdict, V_SKIP);
		}
	}
	/* 起一次驱动要几十到一百毫秒：一次至少跑一秒半，才值得多分几轮。坏得早的省下了时间，就再加一轮，直到用完 */
	rounds = (int)((end - now_ns()) / 1500000000 / (live + 1));
	rounds = rounds < 1 ? 1 : rounds > 3 ? 3 : rounds;
	moved = live;
	spent = now_ns() - t0;
#define OVER(x) (atomic_load(&(x)->m.verdict) || ((x)->hits && !(x)->high))
	for (int k = 0; live && moved; k++) {
		const int more = k + 1 < rounds ? rounds - 1 - k : 0; /* 后面还打算跑几轮 */
		int todo = live; /* 这一轮还有几个开关没跑 */
		moved = false;
		for (int i = 0; i < n; i++) {
			if (OVER(x[i]))
				continue;
			moved |= tx_more(path, x[i], now_ns() + (end - now_ns()) / (todo + 1 + more * (live + 1)));
			todo--;
			if (OVER(x[i]))
				live--;
		}
		if (live && spent < cap) {
			const int64_t t = now_ns(), share = (end - t) / (1 + more * (live + 1));
			moved |= tx_more(path, again, t + (share < cap - spent ? share : cap - spent));
			spent += now_ns() - t;
		}
	}
#undef OVER
	/* 开关都不用试了（坏得太稀，或者都坏过了）：剩下的时间全给原样的，现场够六份了就停 */
	while (ok && atomic_load(&tx->nhit) < (int)ARRAY(tx->hit) && tx_more(path, again, end))
		;
	need = tx_need(bad->first_at + again->frames, 1 + again->hits);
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
	/* 各占总时间的百分之几，启动一次驱动要几十毫秒，算在里面。前面有坏了的，后面的减半，留给重跑。
	   只测它的时候是 full 那张：分块的占三分之二，两种图、分块不分块轮着来；后两格旁边没有别的驱动、帧与帧之间停一停
	   （虚拟机里旁边本来就没有，只多了停顿） */
	static const struct { const char *name, *vm; int kind, gm, pct, full; bool alone; } mains[] = {
		{ "layer", "layer", K_LAYER, 1, 25, 17, false }, { "glyph", "glyph", K_GLYPH, 1, 25, 17, false },
		{ "layer.sysmem", "layer.sysmem", K_LAYER, 0, 16, 13, false }, { "glyph.sysmem", "glyph.sysmem", K_GLYPH, 0, 16, 13, false },
		{ "layer.alone", "layer.pause", K_LAYER, 1, 0, 16, true }, { "glyph.alone", "glyph.pause", K_GLYPH, 1, 0, 16, true } };
	struct txrun *bad = NULL;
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
	tx->mains = opt_glyph_only ? 6 : 4;
	for (int i = 0; i < tx->mains; i++) {
		struct txrun *x = tx_add(opt_vmbuf ? mains[i].vm : mains[i].name, mains[i].kind, mains[i].gm, "");
		/* 手机上旁边总有原厂的驱动在合成画面；虚拟机里没有它，宿主自己就在旁边画 */
		x->beside = !opt_vmbuf && !mains[i].alone, x->pause = mains[i].alone;
		tx_one(path, x, now_ns() + (int64_t)opt_glyph_ms * 10000 * (opt_glyph_only ? mains[i].full : mains[i].pct) / (bad ? 2 : 1));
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
	beside(path, false, false);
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
	enum { BADL, ERRL, LEFT, FIXED, UNTRIED, NLIST };
	static const char *const key[NLIST] = { "bad", "err", "left", "fix", "untried" };
	struct names l[NLIST] = { 0 };
	const char *alt[NLIST] = { 0 };
	const char *again = NULL, *junk = NULL, *info, *reason = NULL, *p;
	char where[12] = "", like[8] = "";
	int shown = 0, hits = 0, ran = 0, ok = 0, tried = 0, early = 0, same = 0, ms = opt_glyph_ms;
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
		if (last)
			tx_close();
		for (; hits < (int)ARRAY(tx->hit) && atomic_load(&tx->hit[hits].st) == 1; hits++)
			for (int k = 0; k < 3; k++) {
				static const char *const part[] = { "", ".pix", ".look" };
				char nm[24];
				if (!tx->hit[hits].line[k][0])
					continue;
				snprintf(nm, sizeof(nm), "tiles.hit%d%s", hits + 1, part[k]);
				say(nm, "SKIP", "%s", tx->hit[hits].line[k]);
			}
		for (; shown < atomic_load(&tx->n); shown++) {
			struct txrun *r = &tx->r[shown];
			const bool retry = !strncmp(r->m.name, "retry.", 6);
			const char *nm = r->m.name;
			char full[40], bins[48] = "", more[80] = "", line[400];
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
				snprintf(bins + strlen(bins), sizeof(bins) - strlen(bins), "cell=%s ", l[BADL].n ? l[BADL].v[0] : "none");
				snprintf(more, sizeof(more), "hits=%d runs=%d ", r->hits, r->runs);
				if (r->need)
					snprintf(more + strlen(more), sizeof(more) - strlen(more), "need=%d ", r->need);
			} else if (r->hits) {
				snprintf(more, sizeof(more), "hits=%d ", r->hits);
			}
			if (r->say[0])
				snprintf(more + strlen(more), sizeof(more) - strlen(more), "say=%s:%d ", r->say, r->same);
			if (r->same > same && strcmp(nm, "junk"))
				same = r->same, memcpy(like, r->say, sizeof(like));
			early += r->early;
			/* 一行最多 199 个字符：放不下就从后面整项地丢 */
			k = snprintf(line, sizeof(line), "info=%s %sframes=%d ms=%d %s%s", verdicts[v], bins, r->frames, atomic_load(&r->m.ms), more, r->m.txt);
			while (k && line[k - 1] == ' ')
				line[--k] = 0;
			if (r->early)
				k += snprintf(line + k, sizeof(line) - (size_t)k, " early=%d", r->early);
			if (r->hits && r->bare && !retry)
				k += snprintf(line + k, sizeof(line) - (size_t)k, " bare=%d/%d", r->bare_hits, r->bare);
			for (const int room = 199 - 10 - (int)strlen(full); k > room; line[k] = 0)
				while (k > 0 && line[--k] != ' ')
					;
			say(full, v == V_CLEAN ? "PASS" : "SKIP", "%s", line);
			if (!strcmp(nm, "junk")) {
				junk = verdicts[v];
			} else if (retry) {
				if (!strcmp(nm + 6, "again")) {
					again = verdicts[v];
				} else if (r->high && (v == V_CLEAN || v == V_CORRUPT)) {
					; /* 不是修法：是故意让它更容易坏，看那一行的次数 */
				} else if (v == V_CLEAN || v == V_CORRUPT) {
					tried++;
					if (v == V_CLEAN)
						add_name(&l[FIXED], nm + 6);
				} else {
					add_name(&l[UNTRIED], nm + 6);
				}
			} else if (v == V_SKIP || v == V_SYSMEM) {
				add_name(&l[LEFT], nm); /* 没轮到；或者要它分块，它没分 */
			} else {
				ran++, ok += v == V_CLEAN;
				if (v == V_CORRUPT)
					add_name(&l[BADL], nm);
				else if (v != V_CLEAN)
					add_name(&l[ERRL], nm);
			}
		}
		if (!last)
			usleep(5000);
	}
	kill(txp.pid, SIGKILL);
	waitpid(txp.pid, NULL, WNOHANG);
	info = l[BADL].n ? "corrupt" : l[ERRL].n ? "failed" : l[LEFT].n || ran < tx->mains ? "partial" : "clean";
	n = (size_t)snprintf(b, sizeof(b), "info=%s ok=%d/%d ms=%.0f", info, ok, ran, ms_since(t0));
	if (!opt_vmbuf)
		n += (size_t)snprintf(b + n, sizeof(b) - n, " beside=%d", tx->beside + atomic_load(&mx->other));
	if (early)
		n += (size_t)snprintf(b + n, sizeof(b) - n, " early=%d", early);
	if (junk)
		n += (size_t)snprintf(b + n, sizeof(b) - n, " junk=%s", junk);
	if (again)
		n += (size_t)snprintf(b + n, sizeof(b) - n, " again=%s", again);
	if (like[0])
		n += (size_t)snprintf(b + n, sizeof(b) - n, " say=%s:%d", like, same);
	if (where[0])
		n += (size_t)snprintf(b + n, sizeof(b) - n, " where=%s", where);
	if (l[BADL].n && again && !strcmp(again, "clean"))
		alt[FIXED] = "unsure"; /* 原样也没再坏 */
	else if (l[BADL].n && !l[FIXED].n)
		alt[FIXED] = tried ? "none" : "untested";
	put_lists(b, n, 199 - strlen("GPU tiles.texels SKIP "), NLIST, key, l, alt);
	report(S_TEXELS, !strcmp(info, "clean") ? "PASS" : "SKIP", "%s", b);
	return 0;
}
