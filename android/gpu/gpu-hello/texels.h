/* 图里的内容会不会坏：对照表（matrix.h）只看渲染通道写到屏幕的位置对不对，这里看「画之前先写好、再采样」的两种图。
     glyph：界面画文字的样子。一张 1024x1024 单通道的字形图加一张小的彩色图，每帧两百来次小块上传（行距、起点都不对齐，内容每帧不同），
            马上按小块画到 1296x2852。三种帧轮着来：整屏重画；读回来只重画不对齐的一条；画到一半再上传、再接着画。
     layer：离屏的透明层。同一块内存反复换着用（先留下别的垃圾），建一张宽度不对齐、高六十来行的图，清成透明、只画一小条，再贴到底图上。
            整个和部分 renderArea，loadOp 的 CLEAR、LOAD、DONT_CARE 都有，只用规范说结果是确定的组合。
   两种都在分块和不分块下各跑一遍，和 CPU 自己合成的底稿逐像素比。坏了就地弄清是图写坏了（where=atlas / layer）还是读的时候出的错
   （where=sample）、还是没让画的地方被盖了（where=outside），再原样重跑、逐个开调试选项重跑。只报情况，没有 FAIL。
   坏了不停下：先照固定的次序把这一帧查一遍（tx_look：是等早了、数据来晚了、CPU 看到旧的、还是真的画错了），修好了接着画。
   只测它的时候（--glyph-only）走另一套安排（tx_plan）：查分块写回为什么漏掉「清屏以后没画到过的 32x8 小块」，是不是 RB_RESOLVE_CR_CNTL
   （0x8816，Turnip 从来不写）里留着别人的值。旁边没有别的驱动在画，每隔几批停 0、5、20、80 毫秒。坏得稀，不靠「跑久了没坏」，靠三样：
   坏帧和好帧读到的寄存器哪个不一样；故意写 0、写 1 哪个每帧都坏；写了就退出，下一个什么都不写的进程跟不跟着坏。
   后两样只说明「它能弄坏」，平时那几帧是不是它弄坏的，要看第一样（cause_of）。
   只由 gpu-hello.c 包含，在 matrix.h 后面。

   这是偶尔才出的毛病：全对只能说「这样用、这么久没坏」。哪个选项有用也一样要小心，见 tx_need。

   进程和对照表一样：管事的加载驱动之前就 fork 好，每一项另 fork 一个干活的。 */

enum { TX_W = 1296, TX_H = 2852, ATLAS = 1024, SMALL = 256, TX_RUNS = 24 };
enum { K_GLYPH, K_LAYER };
/* 补丁 0016 的 rbnote：一份 64 个数，第一个是「哪种 << 16 | 第几块」（1 = 命令开头、2 = 写回前、3 = 写回后），后面依次是 note_reg 里的寄存器 */
enum { POKE_LEN = 96 /* 补丁 0016 最多认六项，每项最长 14 个字符 */, NOTES = 48, NOTE_DW = 64, NOTE_REGS = 37, NOTE_ASK = 0x524e4f00, W_8816 = 7, W_88F1 = 35 };
/* 每种停顿（毫秒）连着几批 */
static const struct { int ms, n; } rests[] = { { 0, 4 }, { 5, 4 }, { 20, 2 }, { 80, 1 } };
/* 读到 val（或者停了 val 毫秒）的一共几帧，坏了几帧 */
struct tally { uint32_t val; int bad, all; };
/* 坏帧和好帧不一样的寄存器：坏帧的值、好帧的值，几帧是这样 */
struct diff { uint16_t reg; uint32_t bad, good; int n; };
/* 好帧里读到过的值。n 比 v 多：放不下了 */
struct vals { uint32_t v[4]; int n; };
/* 一批抄多少寄存器。NOTE_ALL 在每一块写回前后各多等一次，可能正好把毛病盖住，所以原样的只有四分之一的批这样抄 */
enum { NOTE_NO, NOTE_HEAD, NOTE_ALL };
enum { RD_NONE, RD_OK, RD_BAD }; /* 抄来的寄存器可不可信 */
static const char *const reads[] = { "none", "ok", "bad" };

struct txrun {
	struct mxrun m;
	int kind, gm;   /* gm：强制分块，否则强制不分块 */
	int frames;     /* 画了几帧；坏了就停在那一帧 */
	int64_t until;
	/* 怎么跑：旁边原厂的驱动也在画；旁边我们自己的驱动也在画（只直接画到内存）；几批停一下；抄寄存器；坏了只数、不查；每帧都整张重画 */
	bool beside, busy, rest, note, quiet, whole;
	bool back;           /* 把寄存器写回去的那一次：前面卡死过几回也要跑 */
	char poke[POKE_LEN]; /* TU_RB_POKE：每一块之前故意写的寄存器 */
	/* 好几个进程合起来算（many）；坏了就停，不接着画（retry，换选项重跑的） */
	bool many, retry;
	/* 坏了几次（连着坏的算一次：中间隔不到 20 张好的）、一共坏了几帧、跑了几个进程、其中几个坏过、要画够几帧、多久不坏才算有用 */
	int hits, bad_frames, runs, bad_runs, need, need_ms;
	int upto, upto_ms, first_ms; /* 每个进程画到头一次坏为止（没坏就是全部）的帧数、毫秒，加起来；头一次坏的时候画了多久 */
	int looks, slots;    /* 完整查过几次；占了几份现场 */
	int since;           /* 上次坏了以后又画对了几张 */
	int bad_kind;        /* 头一次坏的是哪种图 */
	uint32_t worst;      /* 一帧最多坏了多少像素 */
	char say[8];         /* 最近一次坏了查出来像什么，连着几次都是它 */
	int same;
	int early;           /* 画对了的帧里，栅栏说完了、可是再问它又说没完，或者尾标记没到的 */
	int bare, bare_hits; /* 每四次提交有一次不写标记：写标记本身多等一下，怕它把毛病盖住 */
	int first_at;        /* 头一次坏的时候画了几帧（算上那一批） */
	int look_ms;         /* 当场查花了多久，不算画画的时间 */
	/* 坏法：有没画到的小块、看得出写没写回的有几帧；其中正好坏在那些小块上的；坏了但不是那种坏法的 */
	int due, skips, odd;
	int read;            /* RD_*；rd_*：核对了几次、对上几次 */
	int rd_try, rd_ok, rd_miss;
	struct tally cr[6], rests[ARRAY(rests)]; /* 0x8816 是什么（cr_seen，只算漏了看得出来的帧）；停了多久 */
	struct tally lv[3];  /* 不抄、只抄开头、都抄的各画了几帧，坏了几帧 */
	struct diff diff[12];
	struct vals good[NOTE_REGS + 1]; /* 好帧里每个寄存器读到过什么。只记和坏帧比的那几处 */
	int cmp;             /* 有几次坏了和好帧比过：连着坏的只比头一张 */
	int lead, lead_ms;   /* 一上来连着坏了几帧，过了多久才有一张好的（-1：一直没好） */
};
/* 坏了一次，当场看到的。查一步写一步：查到一半干活的卡死、崩了，前面看到的还在。step：正在做哪一步；写完了 st 才变 1（2 = 正在收尾） */
struct txhit { atomic_int st, step; char line[4][200]; };
enum { AT_PIX, AT_WAIT, AT_INVAL, AT_IDLE, AT_GPU, AT_CPU2, AT_WHERE, AT_REDRAW };
static struct tx {
	atomic_int n, done, nhit, busy, busy_stop, full; /* busy：旁边我们自己那个一共画了几帧；full：完整查过几次 */
	int mains, beside; /* 一共几格；旁边的驱动一共画了几帧（不算正在画的那个） */
	struct txhit hit[6];
	int64_t t0;
	struct txrun r[TX_RUNS], tmp; /* tmp：重跑的一次，跑完并进 r 里那一项 */
	/* 故意写 0、写 1；写完退出以后、什么都不写的进程。st 变 1 就能报了 */
	struct txrun flip[2], leave[2], aux;
	atomic_int flip_st, leave_st;
	uint32_t orig[NOTE_REGS + 1]; /* 好帧的命令开头是什么：试完别的寄存器照它写回去 */
	bool has_orig;
	atomic_int back; /* 写过别的寄存器，写回去没有：BK_*。没来得及说的算没写回 */
} *tx;
enum { BK_NONE, BK_LEFT, BK_OK };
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
	int note;                         /* NOTE_*：还让驱动把写回用的寄存器抄到这块内存的后面 */
	uint32_t tag[MAXI], tags;
	uint32_t notes[MAXI][NOTES][NOTE_DW], good[MAXI][NOTES][NOTE_DW]; /* 抄过来的；每种帧最近一张好帧的 */
	int cnt[MAXI], good_n[MAXI];
	int small[MAXI], big[MAXI];       /* 这一帧有几个只有一块的通道、几个画屏幕的通道 */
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
	int nq[MAXI], nq1[MAXI], nu, slot; /* nq1：读回来再接着画以前有几个 */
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
	++*(im->h == TX_H ? &T.big[T.slot] : &T.small[T.slot]);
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

/* 标记那块内存：头 256 字节是头尾标记，后面每张图留 NOTES 份寄存器 */
#define NOTE_AT(i) (256 + (VkDeviceSize)(i) * NOTES * NOTE_DW * 4)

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
		if (!(T.scr[i] = calloc(TX_W * 4, TX_H)) || !(T.prev[i] = calloc(TX_W * 4, TX_H)))
			FAILF("err=host_oom");
	}
	if (!(T.keep = malloc(SCR_SIZE)) || !(T.shot = malloc(T.sl[0].offset + T.sl[0].rowPitch * TX_H)))
		FAILF("err=host_oom");
	if (new_buf(&T.out, SCR_SIZE, VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT))
		goto out;
	if (g.marker) {
		plain_mem = true;
		if (new_buf(&T.mk, NOTE_AT(MAXI), VK_BUFFER_USAGE_TRANSFER_DST_BIT))
			goto out;
		plain_mem = false;
		g.marker = T.mk.coherent;
		memset(T.mk.p, 0, NOTE_AT(MAXI));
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
	T.c = T.cb[i], T.slot = i, T.nq[i] = 0, T.nq1[i] = (int)ARRAY(T.q[0]), T.small[i] = T.big[i] = 0;
	T.tag[i] = T.mark ? ++T.tags : 0;
	if (begin(T.c))
		return -1;
	/* 第一件事就抄：上一次提交（不管是谁的）留下的是什么。驱动不认得这个编号的话，只会把编号写在第一个数里 */
	if (T.tag[i] && T.note) {
		for (int k = 0; k < NOTES; k++)
			atomic_store((_Atomic uint32_t *)((uint8_t *)T.mk.p + NOTE_AT(i)) + k * NOTE_DW, 0);
		vkCmdWriteBufferMarkerAMD(T.c, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, T.mk.b, NOTE_AT(i), NOTE_ASK | (T.note == NOTE_ALL ? NOTES : 1)); /* 只要一份：驱动抄完开头就不再抄 */
	}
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
		T.nq1[slot] = T.nq[slot];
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
			T.small[0]++;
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

/* 坏的是不是正好是「清屏以后没有任何东西画到的 32x8 小块」（RGBA8 一块 1 KB）。
   due：该坏的像素：没画到、而且画之前内存里是别的内容；hole：其中真坏了、留着的就是以前的内容；spill：别的坏像素。
   读回来接着画的帧只看读回以前画的（读回来的都算写过），后一遍画过的像素不算。离屏层贴的地方不看：层里的旧内容说不准 */
struct shape { uint32_t hole, due, spill; bool skip; };
static bool in_quad(const struct quad *q, int x, int y) { return x >= q->x0 && y >= q->y0 && x < q->x1 && y < q->y1; }
static struct shape shape_of(const struct txrun *r, int i)
{
	enum { BW = 32, BH = 8, HIT = 1, LATER = 2, SKIN = 4 };
	static uint8_t blk[(TX_H + BH - 1) / BH][(TX_W + BW - 1) / BW];
	struct shape s = { 0 };
	const bool all = T.mode[i] == 1 && r->kind == K_GLYPH; /* 只重画一条的：整张都读回来过 */
	memset(blk, all ? HIT : 0, sizeof(blk));
	for (int k = 0; k < T.nq[i]; k++) {
		const struct quad *q = &T.q[i][k];
		const int f = (k < T.nq1[i] ? HIT : LATER) | (r->kind == K_LAYER && q->t ? SKIN : 0);
		for (int y = q->y0 / BH; y <= (q->y1 - 1) / BH; y++)
			for (int x = q->x0 / BW; x <= (q->x1 - 1) / BW; x++)
				blk[y][x] |= (uint8_t)f;
	}
	for (int y = 0; y < TX_H; y++) {
		const uint32_t *d = (const uint32_t *)(const void *)screen_row(i, y), *k = T.scr[i] + (size_t)y * TX_W, *o = T.prev[i] + (size_t)y * TX_W;
		for (int b = 0; b < (int)ARRAY(blk[0]); b++) {
			const int f = blk[y / BH][b], x0 = b * BW, x1 = x0 + BW < TX_W ? x0 + BW : TX_W;
			const bool same = !memcmp(d + x0, k + x0, (size_t)(x1 - x0) * 4);
			if (f & HIT && same)
				continue;
			for (int x = x0; x < x1; x++) {
				bool drawn = f & HIT, skin = false;
				for (int j = 0; j < T.nq[i] && (f & (LATER | SKIN)) && !skin; j++)
					if (in_quad(&T.q[i][j], x, y))
						drawn |= j >= T.nq1[i], skin = f & SKIN && T.q[i][j].t;
				if (skin)
					continue;
				if (!drawn && o[x] != k[x])
					s.due++, s.hole += d[x] != k[x] && d[x] == o[x], s.spill += d[x] != k[x] && d[x] != o[x];
				else
					s.spill += d[x] != k[x];
			}
		}
	}
	s.skip = s.due && s.hole >= s.due - s.due / 200 && s.spill <= s.due / 200;
	return s;
}

static uint16_t note_reg(int w)
{
	static const struct { uint16_t reg, count; } regs[] = { { 0x8810, 7 }, { 0x88d0, 23 }, { 0x88e8, 3 }, { 0x88f0, 2 }, { 0x8927, 2 } };
	for (size_t i = 0; w > 0 && i < ARRAY(regs); w -= regs[i++].count)
		if (w <= regs[i].count)
			return (uint16_t)(regs[i].reg + w - 1);
	return 0;
}
static int note_word(unsigned reg)
{
	for (int w = 1; w <= NOTE_REGS; w++)
		if (note_reg(w) == reg)
			return w;
	return 0;
}
/* 把第 i 张图这一帧抄出来的几份拿过来。返回几份；驱动不认得那个编号：0 */
static int notes_take(int i)
{
	const uint32_t *p = (const uint32_t *)(const void *)((uint8_t *)T.mk.p + NOTE_AT(i));
	int n = 0;
	if (!T.tag[i] || !T.note)
		return 0;
	for (; n < NOTES; n++) {
		const uint32_t w = atomic_load((const _Atomic uint32_t *)p + n * NOTE_DW);
		if (w >> 16 != 1 && (!n || (w >> 16 != 2 && w >> 16 != 3)))
			break;
		memcpy(T.notes[i][n], p + n * NOTE_DW, NOTE_DW * 4);
	}
	return n;
}
static void tally(struct tally *t, int n, uint32_t val, bool bad, int by)
{
	int k = 0;
	while (k < n - 1 && t[k].all && t[k].val != val)
		k++;
	if (t[k].all && t[k].val != val)
		return; /* 值太多，放不下了 */
	t[k].val = val, t[k].all += by, t[k].bad += bad ? by : 0;
}
static int note_kinds(uint32_t (*e)[NOTE_DW], int n, uint32_t kind)
{
	int c = 0;
	for (int k = 0; k < n; k++)
		c += e[k][0] >> 16 == kind;
	return c;
}
/* 从后往前数第 back 份「写回前」的 */
static const uint32_t *store_note(uint32_t (*e)[NOTE_DW], int n, int back)
{
	while (n-- > 0)
		if (e[n][0] >> 16 == 2 && !back--)
			return e[n];
	return NULL;
}
static int frame_kind(const struct txrun *r, int i) { return r->kind == K_GLYPH ? T.mode[i] : 0; }
/* 抄来的可不可信：故意写了什么，写回前就得读到什么；没故意写的，好帧里 0x88f1 该是 1（Turnip 每个上下文都写） */
static void notes_check(struct txrun *r, int i, bool bad)
{
	for (int k = 0; k < T.cnt[i]; k++) {
		const uint32_t *e = T.notes[i][k];
		unsigned reg, val;
		int used;
		if (e[0] >> 16 != 2)
			continue;
		if (!r->poke[0]) {
			if (!bad)
				r->rd_try++, r->rd_ok += e[W_88F1] == 1;
			continue;
		}
		for (const char *p = r->poke; sscanf(p, "%x:%x%n", &reg, &val, &used) == 2; p++) {
			r->rd_try++, *(e[note_word(reg)] == val ? &r->rd_ok : &r->rd_miss) += 1;
			if (*(p += used) != ',')
				break;
		}
	}
	r->read = !r->rd_try ? RD_NONE : r->rd_miss || (!r->rd_ok && r->rd_try >= 3) ? RD_BAD : r->rd_ok ? RD_OK : RD_NONE;
}
static void add_diff(struct txrun *r, uint16_t reg, uint32_t bad, uint32_t good, int n)
{
	for (size_t k = 0; k < ARRAY(r->diff); k++)
		if (!r->diff[k].n || (r->diff[k].reg == reg && r->diff[k].bad == bad)) {
			r->diff[k] = (struct diff){ reg, bad, good, r->diff[k].n + n };
			return;
		}
}
/* 拿来比的是哪几处。back：-1 命令开头，只看 Turnip 自己不写、或者不是每次都写的那几个（别的本来就随上一帧变）；
   0 起是从后往前数第几份写回前的，除了地址和清屏色（0x88d8–0x88e2，每帧不同）全看 */
static bool note_look(int back, uint16_t reg)
{
	static const uint16_t quiet_regs[] = { 0x8813, 0x8814, 0x8815, 0x8816, 0x88e6, 0x88e8, 0x88e9, 0x88ea, 0x88f0 };
	bool head = false;
	for (size_t k = 0; k < ARRAY(quiet_regs); k++)
		head |= quiet_regs[k] == reg;
	return back < 0 ? head : reg < 0x88d8 || reg > 0x88e2;
}
static int note_bins(const struct txrun *r) { return r->m.bw > 0 ? r->m.bw * r->m.bh : 1; }
static void add_val(struct vals *g, uint32_t v)
{
	for (int k = 0; k < g->n && k < (int)ARRAY(g->v); k++)
		if (g->v[k] == v)
			return;
	if (g->n < (int)ARRAY(g->v))
		g->v[g->n] = v;
	g->n = g->n <= (int)ARRAY(g->v) ? g->n + 1 : g->n;
}
/* 好帧里读到过 v 没有。值太多记不下的，当成读到过 */
static bool had_val(const struct vals *g, uint32_t v)
{
	bool had = g->n > (int)ARRAY(g->v);
	for (int k = 0; k < g->n && !had; k++)
		had = g->v[k] == v;
	return had;
}
/* 分块里抄寄存器要多等几下，可能正好把毛病盖住：这样的帧没坏，不说明读到的值没问题。
   所以命令开头看得到的那几个，只认「只抄开头」的好帧；别的只有写回前才看得到，没有办法 */
static void notes_good(struct txrun *r, int i)
{
	for (int back = -1; back < note_bins(r); back++) {
		const uint32_t *x = back < 0 ? T.notes[i][0] : store_note(T.notes[i], T.cnt[i], back);
		for (int w = 1; x && w <= NOTE_REGS; w++)
			if (note_look(back, note_reg(w)) && (back < 0 ? T.note == NOTE_HEAD : !note_look(-1, note_reg(w))))
				add_val(&r->good[w], x[w]);
	}
}
/* 坏帧和最近一张同样的好帧比，写进 b。同一个寄存器只写一次 */
static void notes_diff(struct txrun *r, int i, char *b, size_t cap)
{
	const int m = frame_kind(r, i);
	bool seen[NOTE_REGS + 1] = { false };
	const char *at = "none";
	size_t n = 0;
	char l[200] = "";
	if (!T.cnt[i] || r->read == RD_BAD) {
		snprintf(b, cap, "read=%s", T.cnt[i] ? "bad" : "none");
		return;
	}
	if (!T.good_n[m]) {
		snprintf(b, cap, "read=ok cr=%x at=none diff=no_good_frame", T.notes[i][0][W_8816]);
		return;
	}
	r->cmp++;
	for (int back = -1; back < note_bins(r); back++) {
		const uint32_t *x = back < 0 ? T.notes[i][0] : store_note(T.notes[i], T.cnt[i], back), *y = back < 0 ? T.good[m][0] : store_note(T.good[m], T.good_n[m], back);
		for (int w = 1; x && y && w <= NOTE_REGS; w++) {
			const uint16_t reg = note_reg(w);
			if (!note_look(back, reg) || x[w] == y[w] || seen[w])
				continue;
			seen[w] = true;
			add_diff(r, reg, x[w], y[w], 1);
			if (!l[0])
				at = back < 0 ? "head" : "store";
			if (n < sizeof(l))
				n += (size_t)snprintf(l + n, sizeof(l) - n, "%s%x:%x>%x", n ? "/" : "", reg, x[w], y[w]);
		}
	}
	{
		const uint32_t *last = store_note(T.notes[i], T.cnt[i], 0);
		char last_s[12] = "none";
		if (last)
			snprintf(last_s, sizeof(last_s), "%x", last[W_8816]);
		snprintf(b, cap, "read=ok cr=%x/%s at=%s diff=%.150s", T.notes[i][0][W_8816], last_s, at, l[0] ? l : "none");
	}
}
/* 坏了的那一帧在内存里真正是什么样，就当它是「画之前」的样子：没重画过的话，下一帧没写到的小块里留着的是它，不是底稿 */
static void adopt(int i)
{
	for (int y = 0; y < TX_H; y++)
		memcpy(T.scr[i] + (size_t)y * TX_W, screen_row(i, y), TX_W * 4);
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

static void reg_line(struct txhit *o, const char *fmt, ...) __attribute__((format(printf, 2, 3)));
static void reg_line(struct txhit *o, const char *fmt, ...)
{
	enum { ROOM = 199 - 24 }; /* 一行 199 个字符，前头占 24 个。放不下就截到最后一个 / */
	char b[400];
	va_list ap;
	va_start(ap, fmt);
	vsnprintf(b, sizeof(b), fmt, ap);
	va_end(ap);
	if (strlen(b) > ROOM) {
		b[ROOM] = 0;
		*strrchr(b, '/') = 0;
	}
	memcpy(o->line[3], b, strlen(b) + 1);
}

/* 第 i 张图的这一帧坏了 bad 个像素，第一个在 (x,y)。交上去的都等到了，这里不再交新的，先看：
     1. 等到它的时候栅栏、头尾标记是什么（tx_wait 里、看画面以前记的）；头一个坏的那一行马上重读、刷了 CPU 缓存再读（snap 里做完了）；
     2. 坏的像素；3. 过 5、50 毫秒再读；4. 刷掉 CPU 的缓存再读；5. 真的等到设备空了再读；
     6. 让 GPU 抄一份出来看，抄完 CPU 再看一次原来那张：抄之前 GPU 要把自己缓存里的写回内存，这一写可能就把它治好了；
   再画：7. 查坏在哪张图里（glyph_autopsy、layer_autopsy，写进 why）；8. 底稿重算一遍、同一帧重画一遍。
   前几步有先后：后一步变好，也可能只是时间更久了，所以要几次都一样才算数。
   先算坏法对不对得上（shape_of）、抄来的寄存器和好帧比（notes_diff），写进 .reg 那一行。full = false：只做到这里，几毫秒，图也不修。
   say = 像什么：skip 过多久都不会好，坏的正好是清屏以后没画到过的 32x8 小块；ref 底稿自己变了；early 尾标记没到（或者栅栏自己又说没完）、过一会好了；cache 不刷还坏、一刷 CPU 缓存就好；
   late 尾标记到了、刷了也还坏、过一会才好；healed 没有标记可看、过一会好了；idle 等到设备空了才好；flush GPU 又动了一次那张图，CPU 才看到对的；
   map GPU 抄出来的是好的，抄完 CPU 看着还是坏的；cut 尾标记始终没到，画面也没好；wrote GPU 抄出来的也坏、重画就好；
   draw 重画还坏；unsure 查到一半出错了。false：后面没法接着画了 */
static bool tx_look(struct txrun *r, int i, uint32_t frame, int n, int also, uint32_t bad, int x, int y, struct shape s, bool full)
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
	/* 每个进程最多占两个位置（平时那一遍三个），原样的合起来最多四个：带着修法还坏的那一次最要紧，得留着位置 */
	if (r->slots < (opt_glyph_only ? 2 : 3) && atomic_load(&tx->nhit) < (int)ARRAY(tx->hit) - (opt_glyph_only && strstr(r->m.tu, "nocrcntl") && !r->retry ? 2 : 0)) {
		o = &tx->hit[atomic_fetch_add(&tx->nhit, 1)], r->slots++;
		look_head(o, &k);
		if (full)
			look_step(o, &k, AT_PIX);
	}
	memcpy(T.keep, T.scr[i], SCR_SIZE);
	k.now = differ(i, all, &ax, &ay);
	p = pix_of(i);
	if (o)
		snprintf(o->line[1], sizeof(o->line[1]), "bad=%u up=%u low=%u rows=%d-%d map=%08x prev=%u zero=%u clear=%u bin=%u other=%u at=%d:%d got=%08x want=%08x", p.bad, p.up, p.low, p.y, p.last, p.map,
			 p.prev, p.zero, p.clear, p.bin, p.other, p.x, p.y, p.got, p.want);
	{
		const int want = r->m.bw > 0 ? T.small[i] + T.big[i] * r->m.bw * r->m.bh : 0;
		char d[200], st[32] = "none";
		if (T.note)
			notes_diff(r, i, d, sizeof(d));
		if (T.note == NOTE_ALL && T.cnt[i] && want)
			snprintf(st, sizeof(st), "%d/%d", note_kinds(T.notes[i], T.cnt[i], 2) + note_kinds(T.notes[i], T.cnt[i], 3), want * 2);
		if (o)
			reg_line(o, "hole=%u/%u spill=%u%s%s%s%s", s.hole, s.due, s.spill, T.note ? " store=" : "", T.note ? st : "", T.note ? " " : "", T.note ? d : "");
	}
	if (!full) {
		k.say = s.skip ? "skip" : "unsure", ok = true; /* 别的坏法不做完整的查就说不出是什么 */
		goto told;
	}
	r->looks++, atomic_fetch_add(&tx->full, 1);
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
	else if (s.skip)
		k.say = "skip";
	else if (ok)
		k.say = GONE(k.again) ? "wrote" : "draw";
#undef GONE
told:
	/* 没写标记的那次说不出是早还是晚，和前面的不一样也不算推翻 */
	if ((full || s.skip) && (has || !r->say[0] || !strcmp(r->say, k.say))) {
		r->same = strcmp(r->say, k.say) ? 1 : r->same + 1;
		snprintf(r->say, sizeof(r->say), "%s", k.say);
	}
	if (o) {
		look_head(o, &k);
		if (full)
			look_step(o, &k, AT_REDRAW);
		atomic_store(&o->st, 1);
	}
	r->look_ms += (int)ms_since(t0);
	return ok;
}

/* ---- 干活的 ---- */
/* 这一帧里 0x8816 是什么：命令开头的。没人写它的那几格，哪一块写回前变了（画到一半别的程序插进来）就算变了的那个 */
static uint32_t cr_seen(const struct txrun *r, int i)
{
	const uint32_t head = T.notes[i][0][W_8816];
	for (int k = 1; k < T.cnt[i] && strstr(r->m.tu, "nocrcntl") && !r->poke[0]; k++)
		if (T.notes[i][k][0] >> 16 == 2 && T.notes[i][k][W_8816] != head)
			return T.notes[i][k][W_8816];
	return head;
}
/* 等到了的一帧：坏法、寄存器、连着坏的算一次，都记下来。返回是不是新的一次 */
static bool tx_count(struct txrun *r, int i, bool bad, struct shape s, int rest, int64_t t0)
{
	bool fresh = false;
	r->due += s.due > 0, r->skips += bad && s.skip, r->odd += bad && !s.skip;
	if (bad) {
		fresh = !r->hits || r->since >= 20;
		r->hits += fresh, r->bad_frames++, r->since = 0;
	} else {
		r->since++;
	}
	if (r->lead_ms < 0 && s.due) {
		if (bad)
			r->lead++;
		else
			r->lead_ms = (int)ms_since(t0);
	}
	if (rest >= 0)
		tally(&r->rests[rest], 1, (uint32_t)rests[rest].ms, bad, 1);
	if (r->note)
		tally(&r->lv[T.note], 1, (uint32_t)T.note, bad, 1);
	if (!T.cnt[i])
		return fresh;
	notes_check(r, i, bad);
	/* 只重画一条的整张都读回来过，漏了也看不出来：不算。都抄了的好帧也不算，见 notes_good */
	if (frame_kind(r, i) != 1 && (bad || r->quiet || T.note == NOTE_HEAD))
		tally(r->cr, ARRAY(r->cr), cr_seen(r, i), bad, 1);
	if (!bad) {
		const int m = frame_kind(r, i);
		/* 只抄了开头的：只换开头那一份，写回前的留着上一张都抄了的 */
		if (T.note == NOTE_ALL)
			memcpy(T.good[m], T.notes[i], sizeof(T.good[m])), T.good_n[m] = T.cnt[i];
		else
			memcpy(T.good[m][0], T.notes[i][0], sizeof(T.good[m][0])), T.good_n[m] += !T.good_n[m];
		if (m != 1)
			notes_good(r, i);
		/* 最前面那两格原样跑的时候，寄存器还没被我们动过：头一张好帧就是原来的样子。以后读到的不算 */
		if (!tx->has_orig && r->read == RD_OK && !r->quiet && !atomic_load(&tx->flip_st))
			memcpy(tx->orig, T.notes[i][0], sizeof(tx->orig)), tx->has_orig = true;
	}
	return fresh;
}
/* 第 k 批以前停第几种 */
static int rest_of(unsigned k)
{
	int all = 0, i = 0;
	for (size_t j = 0; j < ARRAY(rests); j++)
		all += rests[j].n;
	for (int at = (int)(k % (unsigned)all); at >= rests[i].n; i++)
		at -= rests[i].n;
	return i;
}

static void tx_run(struct txrun *r)
{
	int n = r->kind == K_GLYPH ? MAXI : 1; /* 字形图：三帧连着交、中间不等，和只交一帧（坏了能马上看图里是不是坏的）轮着来 */
	const int64_t t0 = now_ns();
	int64_t from;
	int ver = V_FAILED, h = 0, f = 0;
	bool more = true;
	why[0] = 0;
	if (r->kind == K_GLYPH ? glyph_up() : layer_up()) {
		if (!strncmp(why, "reason=", 7))
			ver = V_SKIP;
		goto out;
	}
	r->lead_ms = -1, from = now_ns();
	/* 至少每种帧、每种写法各一次。坏了接着画 */
	for (unsigned k = 0; more && (f < (r->kind == K_GLYPH ? MAXI * 2 : 2) || now_ns() < r->until); k++) {
		uint32_t bad[MAXI] = { 0 };
		struct shape s[MAXI] = { { 0 } };
		const int rest = r->rest ? rest_of(k) : -1;
		int x[MAXI] = { 0 }, y[MAXI] = { 0 }, first = -1, also = 0;
		bool fresh = false;
		if (rest >= 0 && rests[rest].ms)
			usleep((useconds_t)rests[rest].ms * 1000);
		atomic_store(&r->m.t0, now_ns());
		/* 不写标记的那四分之一：连着的两批（字形图是交三帧、交一帧各一批），位置每轮挪一挪，和停多久、画哪种都错开。
		   不然比的就不只是「写没写标记」了。头几批都写：v173 在虚拟机里第一批就坏过 */
		{
			const unsigned p = (k / 2 % 4 + 8 - (k / 8 + 2) % 4) % 4;
			T.mark = g.marker && p;
			/* 故意写的那几格要读回来核对，都抄。原样的和修法的：四批里一批什么也不写、两批只抄开头、一批都抄，
			   坏的只落在前两种里，就是都抄把毛病盖住了（note=） */
			T.note = !r->note || !T.mark ? NOTE_NO : r->quiet || p == 2 ? NOTE_ALL : NOTE_HEAD;
		}
		for (int i = 0; i < MAXI && r->whole; i++)
			T.fresh[i] = true;
		for (int i = 0; i < n; i++)
			if (r->kind == K_GLYPH ? glyph_frame(i, (uint32_t)(f + i), false) : layer_frame((uint32_t)f, false))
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
		for (int i = 0; i < n; i++) {
			if ((bad[i] = first < 0 ? snap(i, &x[i], &y[i]) : differ(i, whole(&T.im[i]), &x[i], &y[i]))) {
				first < 0 ? (void)(first = i) : (void)also++;
				r->worst = bad[i] > r->worst ? bad[i] : r->worst;
			} else if (T.seen[i].fence != VK_SUCCESS || (T.tag[i] && !T.seen[i].tail)) {
				r->early++;
			}
			T.cnt[i] = notes_take(i);
		}
		for (int i = 0; i < n; i++) {
			T.shot_on = i == first;
			if (bad[i] || r->quiet)
				s[i] = shape_of(r, i);
			T.shot_on = false;
			fresh |= tx_count(r, i, bad[i], s[i], rest, from) && i == first;
		}
		r->bare += T.mark ? 0 : n, r->bare_hits += !T.mark && first >= 0;
		r->frames = f + n;
		if (first >= 0) {
			const bool skip = s[first].skip, full = !r->quiet && (skip ? fresh && atomic_load(&tx->full) < 2 : r->looks < 6);
			if (!r->first_at)
				r->first_at = r->frames, r->first_ms = (int)ms_since(t0);
			/* 坏法认得的（漏了没画到的小块）：头两次完整地查，以后只在新的一次开头抄寄存器。别的坏法照旧每次都查，
			   连着三次查出来都一样就不再跑这一格，省下的时间拿去换选项 */
			if (!r->quiet && (fresh || full))
				more = tx_look(r, first, (uint32_t)(f + first), n, also, bad[first], x[first], y[first], s[first], full) && (r->same < 3 || (skip && opt_glyph_only));
			if (r->retry)
				more = false;
			for (int i = 0; i < n && more; i++)
				if (bad[i])
					adopt(i);
			/* 查过、重画过的，下一帧起从头来：图全都整张重画，字形图整张重传 */
			for (int i = 0; i < MAXI && (full || !skip); i++)
				T.fresh[i] = true;
			G.reload |= full || !skip;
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
	else if (!r->many && r->kind == K_LAYER && r->m.lay && r->m.lay != 'u' && !strstr(r->m.tu, "noubwc"))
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
	set_tu(r->gm ? "gmem" : "sysmem", " gmem sysmem a2djunk nocrcntl rbnote ");
	snprintf(tu, sizeof(tu), "%s,rplog%s%s", getenv("TU_DEBUG"), r->m.tu[0] ? "," : "", r->m.tu);
	setenv("TU_DEBUG", tu, 1);
	log_pipe();
	if (r->poke[0])
		setenv("TU_RB_POKE", r->poke, 1);
	else
		unsetenv("TU_RB_POKE");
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

/* 旁边画着的两种：原厂的驱动；我们自己的驱动，另一个进程，只直接画到内存，不停地画一张小图：让 GPU 空不下来、不停换上下文，
   又不碰写回用的那几个寄存器。要它在就起，不要就停 */
static pid_t pid_other = -1, pid_busy = -1;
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
static void busy_main(const char *path) __attribute__((noreturn));
static void busy_main(const char *path)
{
	struct img im;
	VkCommandBuffer cb;
	quiet();
	set_tu("sysmem", " gmem sysmem rplog a2djunk nocrcntl rbnote ");
	unsetenv("TU_RB_POKE");
	if (open_driver(path) || new_img(&im, 256, 256) || new_cmds(&cb, 1))
		_exit(0);
	for (uint32_t n = 0; !atomic_load(&tx->busy_stop); n++) {
		if (begin(cb))
			break;
		draw(cb, &im, 0, n, VK_NULL_HANDLE);
		if (run(cb, NULL))
			break;
		atomic_fetch_add(&tx->busy, 1);
	}
	_exit(0);
}
static void beside(const char *path, bool other, bool busy)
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
	if (busy && pid_busy < 0) {
		atomic_store(&tx->busy_stop, 0);
		if (!(pid_busy = fork()))
			busy_main(path);
	} else if (!busy && pid_busy > 0) {
		leave(&pid_busy, &tx->busy_stop);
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
	if ((stuck >= 2 && !r->back) || until - mark < (int64_t)(opt_glyph_ms / 50 < 300 ? opt_glyph_ms / 50 : 300) * 1000000) {
		give_up(&r->m, V_SKIP, stuck >= 2 ? "reason=too_many_hangs" : "reason=time", 0);
		return;
	}
	beside(path, r->beside, r->busy);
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
/* 换的开关：问的是压缩格式、上传、清除。mode = 换成另一种（分块 / 不分块），坏得多（一帧二十分之一以上）时只试它：
   坏大半屏的另有一套查法，见 tx_plan。crcntl = 写补丁 0016 的那个寄存器（原样的那几格是不写的） */
enum { SMALL_ONLY = 2, SYSMEM = 4, MODE = 8, CR = 16 };
static const struct { const char *name, *tu; int f; } tries[] = {
	{ "mode", "", MODE },
	{ "crcntl", "", SMALL_ONLY | CR },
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

/* 一个进程跑完了：自己算一份「几个进程」，后面好加起来 */
static void one_run(struct txrun *r)
{
	r->runs = 1, r->bad_runs = r->hits > 0;
	r->upto = r->hits ? r->first_at : r->frames, r->upto_ms = r->hits ? r->first_ms : atomic_load(&r->m.ms);
}
static void tx_merge(struct txrun *x, const struct txrun *t)
{
	const int v = atomic_load(&t->m.verdict);
	x->runs += t->runs, x->bad_runs += t->bad_runs, x->upto += t->upto, x->upto_ms += t->upto_ms, x->early += t->early, x->look_ms += t->look_ms;
	atomic_fetch_add(&x->m.ms, atomic_load(&t->m.ms));
	if (t->m.bw)
		x->m.bw = t->m.bw, x->m.bh = t->m.bh;
	if (t->hits && !x->hits)
		memcpy(x->m.txt, t->m.txt, sizeof(x->m.txt)), x->first_at = x->frames + t->first_at, x->bad_kind = t->kind;
	x->frames += t->frames, x->bare += t->bare, x->bare_hits += t->bare_hits;
	if (t->say[0])
		x->same = t->same + (strcmp(x->say, t->say) ? 0 : x->same), memcpy(x->say, t->say, sizeof(x->say));
	x->hits += t->hits, x->bad_frames += t->bad_frames;
	x->worst = t->worst > x->worst ? t->worst : x->worst;
	x->due += t->due, x->skips += t->skips, x->odd += t->odd, x->cmp += t->cmp;
	x->read = t->read > x->read ? t->read : x->read;
	for (size_t k = 0; k < ARRAY(t->cr); k++) {
		const struct tally c = t->cr[k];
		if (c.all)
			tally(x->cr, ARRAY(x->cr), c.val, true, c.bad), tally(x->cr, ARRAY(x->cr), c.val, false, c.all - c.bad);
	}
	for (size_t k = 0; k < ARRAY(t->rests); k++)
		x->rests[k].val = (uint32_t)rests[k].ms, x->rests[k].bad += t->rests[k].bad, x->rests[k].all += t->rests[k].all;
	for (size_t k = 0; k < ARRAY(t->lv); k++)
		x->lv[k].val = (uint32_t)k, x->lv[k].bad += t->lv[k].bad, x->lv[k].all += t->lv[k].all;
	for (size_t w = 0; w < ARRAY(t->good); w++) {
		for (int k = 0; k < t->good[w].n && k < (int)ARRAY(t->good[w].v); k++)
			add_val(&x->good[w], t->good[w].v[k]);
		if (t->good[w].n > (int)ARRAY(t->good[w].v))
			x->good[w].n = t->good[w].n;
	}
	for (size_t k = 0; k < ARRAY(t->diff) && t->diff[k].n; k++)
		add_diff(x, t->diff[k].reg, t->diff[k].bad, t->diff[k].good, t->diff[k].n);
	if (x->runs == 1)
		x->lead = t->lead, x->lead_ms = t->lead_ms;
	if (v != V_CLEAN && v != V_CORRUPT && !x->hits) {
		memcpy(x->m.txt, t->m.txt, sizeof(x->m.txt));
		atomic_store(&x->m.verdict, v);
	}
}

/* 再跑一次，并进 x。false：没跑成（没时间，或者卡死、崩溃：结果已经写进 x） */
static bool tx_more(const char *path, struct txrun *x, int64_t until)
{
	struct txrun *t = &tx->tmp;
	const int busy = atomic_load(&tx->busy);
	int v;
	memset(t, 0, sizeof(*t));
	memcpy(t->m.name, x->m.name, sizeof(t->m.name));
	memcpy(t->m.tu, x->m.tu, sizeof(t->m.tu));
	memcpy(t->poke, x->poke, sizeof(t->poke));
	t->kind = x->kind, t->gm = x->gm, t->retry = x->retry, t->many = true;
	t->beside = x->beside, t->busy = x->busy, t->rest = x->rest, t->note = x->note, t->quiet = x->quiet, t->whole = x->whole, t->back = x->back;
	tx_one(path, t, until);
	v = atomic_load(&t->m.verdict);
	if (v == V_SKIP) {
		if (!x->runs && strcmp(t->m.txt, "reason=time")) /* 不是没时间，是这样在这里没法试 */
			memcpy(x->m.txt, t->m.txt, sizeof(x->m.txt)), atomic_store(&x->m.verdict, v);
		return false;
	}
	if (x->busy && atomic_load(&tx->busy) == busy) {
		snprintf(x->m.txt, sizeof(x->m.txt), "reason=no_busy_driver");
		atomic_store(&x->m.verdict, V_SKIP);
		return false;
	}
	one_run(t);
	tx_merge(x, t);
	return v == V_CLEAN || v == V_CORRUPT;
}
/* 好几次合起来的一项，不再跑了：写结论 */
static void tx_finish(struct txrun *x)
{
	const int v = atomic_load(&x->m.verdict);
	if (x->hits)
		atomic_store(&x->m.verdict, V_CORRUPT);
	else if (!v && !x->runs)
		snprintf(x->m.txt, sizeof(x->m.txt), "reason=time"), atomic_store(&x->m.verdict, V_SKIP);
	else if (!v)
		atomic_store(&x->m.verdict, V_CLEAN);
	atomic_store(&x->m.st, 2);
}

/* 一轮轮换着开关跑，每轮前后都再原样跑：原样的加起来最多用三分之一的时间（v173 那次原样的把时间全用完了，开关一个也没轮到）。
   坏了多少次、画了多少帧，连同先前那一格的一起算。一直跑到时间用完，坏过的开关不再跑；帧数不够的只说没跑够。
   坏得稀时，时间平分给几个开关，哪个都画不够：照坏的快慢估一下够试几个，只试排在前头的；一个都不够就不试，全拿去原样再跑，
   多抓几次现场（当场查的那几行比「没跑够」有用） */
static void tx_retry(const char *path, const struct txrun *bad, int64_t end)
{
	const int64_t t0 = now_ns(), cap = (end - t0) / 3;
	const bool big = bad->worst >= TX_W * TX_H / 20;
	struct txrun *again = tx_add("retry.again", bad->many ? bad->bad_kind : bad->kind, bad->gm, bad->m.tu), *x[ARRAY(tries)];
	int64_t spent;
	int n = 0, live, rounds, need;
	bool ok = true, moved = true;
	again->beside = bad->beside, again->retry = true;
	while (ok && again->hits + 1 < 6 && now_ns() < t0 + cap / 2)
		ok = tx_more(path, again, t0 + cap / 2);
	for (size_t i = 0; i < ARRAY(tries); i++) {
		const bool cr = tries[i].f & CR, raw = strstr(bad->m.tu, "nocrcntl");
		char nm[24], tu[80];
		if (((tries[i].f & SYSMEM) && bad->gm) || ((tries[i].f & SMALL_ONLY) && big) || (cr && (!raw || !bad->gm)))
			continue;
		snprintf(tu, sizeof(tu), "%.40s%s%s", cr ? "" : bad->m.tu, !cr && bad->m.tu[0] && tries[i].tu[0] ? "," : "", tries[i].tu);
		snprintf(nm, sizeof(nm), "retry.%s", tries[i].f & MODE ? bad->gm ? "sysmem" : "gmem" : tries[i].name);
		x[n] = tx_add(nm, again->kind, tries[i].f & MODE ? !bad->gm : bad->gm, tu);
		x[n]->beside = bad->beside, x[n]->retry = true;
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
#define OVER(x) (atomic_load(&(x)->m.verdict) || (x)->hits)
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

/* ---- 只测它的时候：分块写回为什么漏掉没画到的小块（v175）---- */
/* 各占总时间的千分之几。手机一共 200 秒，虚拟机 100 秒：
     raw 原样（nocrcntl），离屏层、字形图各一次。放最前，寄存器还没被我们动过。和 v174 差在抄寄存器：四分之一的批一样，
       一半只在命令开头抄，四分之一在每块写回前后也抄；
     flip 故意写 0、1、0、1；poke / watch 写一下就退出，再看下一个什么都不写的进程；
     round 轮着跑：原样、修法（驱动默认，写 1）、旁边有我们自己的驱动在画（只有手机）、不分块；
     probe 前面没弄坏、又读得到原来的值时，逐个写别的寄存器（只有手机） */
struct shares { int raw, flip, poke, watch, rounds, r_raw, r_fix, r_busy, r_sys, probe; };
static const struct shares phone_plan = { 75, 10, 5, 25, 4, 50, 60, 25, 20, 8 }, vm_plan = { 150, 20, 10, 30, 3, 55, 85, 0, 28, 0 };
enum { F_SKIP, F_ZERO, F_ONE, F_NONE, F_ODD };
static const char *const flips[] = { "skip", "zero", "one", "none", "odd" };
/* 每帧都坏、而且就是那种坏法 / 没怎么坏：毛病要是和写的没关系，写着它也照样偶尔碰上，而且一碰上常是连着三帧，
   所以不到四分之一都算没怎么坏。看得出来的至少 6 帧才算 */
static bool all_bad(const struct txrun *r) { return r->due >= 6 && r->skips * 10 >= r->due * 9 && r->odd * 10 <= r->due; }
static bool few_bad(const struct txrun *r) { return r->due >= 6 && r->bad_frames * 4 <= r->due; }
/* 故意写 0、写 1 差多少。弄坏了可是坏法不是那一种的（odd）不算：乱写寄存器也能弄坏画面 */
static int flip_of(void)
{
	const struct txrun *a = &tx->flip[0], *b = &tx->flip[1];
	return a->due < 6 || b->due < 6 || a->m.bw < 0 || b->m.bw < 0 ? F_SKIP : all_bad(a) && few_bad(b) ? F_ZERO : few_bad(a) && all_bad(b) ? F_ONE : few_bad(a) && few_bad(b) ? F_NONE : F_ODD;
}
/* 什么都不写的那几格（名字以 raw、busy 结尾）合起来 */
static void natural(struct txrun *all, bool busy)
{
	memset(all, 0, sizeof(*all));
	for (int i = 0; i < atomic_load(&tx->n); i++)
		if (strstr(tx->r[i].m.name, ".raw") || (busy && strstr(tx->r[i].m.name, ".busy")))
			tx_merge(all, &tx->r[i]);
}
/* 照原样的坏法，x 要画多少才算「不坏」。也许有的进程总坏、有的总不坏，所以和 tx_retry 一样按进程算：
   一个进程坏几次都只算一次，只算到它头一次坏。帧数和时间都要够。原样的没坏过：没法说，假 */
static bool enough(struct txrun *x)
{
	struct txrun all;
	natural(&all, false);
	x->need = all.bad_runs ? tx_need(all.upto, all.bad_runs) : 0;
	x->need_ms = all.bad_runs ? tx_need(all.upto_ms, all.bad_runs) : 0;
	return all.bad_runs && !x->hits && x->frames >= x->need && atomic_load(&x->m.ms) >= x->need_ms;
}
/* 坏不坏要是跟着进程走，x 没用、坏的那几个进程也会碰巧全落在原样那边。机会不到百分之一才算不是碰巧 */
static bool not_luck(const struct txrun *x)
{
	struct txrun all;
	double p = 1;
	natural(&all, false);
	for (int k = 0; k < all.bad_runs; k++)
		p *= (double)(all.runs - k) / (all.runs + x->runs - k);
	return p < 0.01;
}
/* 0x8816 和平时的坏帧对不对得上。>0：坏帧读到的都是同一个值（*val），好帧一次也没读到过它（2 = 好帧确实读到了别的）；
   -1：坏帧和好帧读到过一样的，或者坏帧自己就不一样；0：坏帧一张也没抄到 */
static int cr_says(const struct txrun *all, uint32_t *val)
{
	int bad = 0, good = 0;
	if (all->cr[ARRAY(all->cr) - 1].all)
		return -1; /* 值太多，可能有没记下的 */
	for (size_t k = 0; k < ARRAY(all->cr); k++) {
		const struct tally c = all->cr[k];
		if (c.bad && c.bad != c.all)
			return -1;
		bad += c.bad > 0, good += c.all && !c.bad;
		*val = c.bad ? c.val : *val;
	}
	return !bad ? 0 : bad > 1 ? -1 : good ? 2 : 1;
}
/* 每次坏了都和好帧不一样、好帧里从来没读到过那个值的寄存器，而且只有它一个：返回它的值写在哪；没有：NULL */
static const struct diff *only_diff(const struct txrun *all)
{
	const struct diff *d = NULL;
	if (all->read != RD_OK || !all->cmp || all->diff[ARRAY(all->diff) - 1].n)
		return NULL;
	for (size_t k = 0; k < ARRAY(all->diff); k++)
		if (all->diff[k].n == all->cmp && !had_val(&all->good[note_word(all->diff[k].reg)], all->diff[k].bad)) {
			if (d)
				return NULL;
			d = &all->diff[k];
		}
	return d;
}
/* 后来故意把坏帧里的这个值写进这个寄存器：1 每帧都那样坏，-1 不是（每一块都写了，真是它就该每帧都坏），0 没试成 */
static int tried(unsigned reg, uint32_t val)
{
	for (int i = 0; i < atomic_load(&tx->n); i++) {
		const struct txrun *r = &tx->r[i];
		unsigned a, v;
		if (!strncmp(r->m.name, "probe.", 6) && sscanf(r->poke, "%x:%x", &a, &v) == 2 && a == reg && v == val && r->read != RD_BAD)
			return all_bad(r) ? 1 : r->due >= 6 ? -1 : 0;
	}
	return 0;
}
/* 平时那几帧是不是 0x8816 弄坏的。故意写它能弄坏、和平时就是它弄坏的，是两回事：后一句要平时坏的那几帧自己读到了会坏的值，
   好帧又从来没读到过。词的意思见 turnip/README.md */
static const char *cause_of(char *b, size_t cap)
{
	struct txrun all;
	const int f = flip_of();
	const uint32_t want = f == F_ONE;
	unsigned can = f == F_ZERO || f == F_ONE ? 0x8816 : 0;
	uint32_t val = 0;
	const struct diff *d;
	int cr, t;
	natural(&all, true);
	for (int i = 0; i < atomic_load(&tx->n) && !can; i++)
		if (!strncmp(tx->r[i].m.name, "probe.", 6) && tx->r[i].read != RD_BAD && all_bad(&tx->r[i]))
			can = (unsigned)strtoul(tx->r[i].m.name + 6, NULL, 16);
	snprintf(b, cap, "can_break:%x", can);
	if (!all.bad_frames)
		return can ? b : all.frames ? "none" : "unknown"; /* 一张也没画成：不能说没坏 */
	if (all.skips * 2 < all.bad_frames)
		return "other"; /* 坏法和这里查的不是一回事，寄存器说明不了什么 */
	if (all.read != RD_OK)
		return can ? b : "unknown"; /* 寄存器读不到或者不可信 */
	cr = cr_says(&all, &val), d = only_diff(&all);
	if (!cr && !all.cmp)
		return can ? b : "not_caught"; /* 读得到，可是坏的那几帧正好没抄 */
	if (d && d->reg != 0x8816) {
		if ((t = tried(d->reg, d->bad)) < 0)
			return "mixed";
		if (!t && all.cmp < 2)
			return "once"; /* 只有一次，碰巧哪个不一样都有可能 */
		snprintf(b, cap, "reg:%x", d->reg);
		return b;
	}
	if (cr <= 0)
		return can || all.diff[0].n ? "mixed" : "unread";
	if (f == F_ZERO || f == F_ONE)
		return val == want ? "cr_cntl" : "mixed";
	if (f == F_ODD || (f == F_NONE && val < 2) || (t = tried(0x8816, val)) < 0)
		return "mixed";
	return t || (cr == 2 && all.cmp >= 2) ? "cr_cntl" : "once";
}
/* 驱动现在的写法（写 1）有没有用。没坏还不够：要画够了，而且
     flip：平时坏的就是读到 0 的那几帧，故意写 0 每帧坏、写 1 一帧不坏；
     frames：故意写也对得上（或者平时坏的读到的是 0、1 以外的值），坏的进程也不像碰巧全落在原样那边。
   原因对不上的（mixed、other、别的寄存器……）没坏也不算数 */
static const char *fix_of(struct txrun *fix, const char *cause)
{
	const int f = flip_of();
	const bool cr = !strcmp(cause, "cr_cntl"), quite = fix && fix->frames && enough(fix);
	if (fix && fix->hits)
		return "none";
	if (quite && cr && f == F_ZERO && !tx->flip[1].bad_frames)
		return "crcntl proof=flip";
	if (quite && (cr || !strcmp(cause, "can_break:8816")) && f != F_ONE && not_luck(fix))
		return "crcntl proof=frames";
	return "untested";
}

/* 逐个写别的寄存器：坏帧里读到的、和好帧不一样的排在前面，再是快照表里挨着的那几个。没人知道这些值的意思，可能卡死，所以放最后。
   前面写过的顺手写回原来的值，不然说不清是谁弄坏的。有一个能弄坏就停。完了再写回去一次，读一遍确认。
   不知道原来是几的不能写：写过的会留给别的程序、留给后面虚拟机那一步 */
static void tx_probe(const char *path, int64_t share, int64_t end)
{
	static const uint16_t allowed[] = { 0x8815, 0x8816, 0x88e6, 0x88e8, 0x88e9, 0x88ea, 0x88f0 }; /* 补丁 0016 只认这几个 */
	struct { uint16_t reg; uint32_t val; } c[6] = { { 0 } };
	struct txrun all;
	int n = 0, did = 0;
	char back[POKE_LEN] = "";
	natural(&all, true);
	for (size_t k = 0; k < ARRAY(all.diff) && n < 3; k++)
		for (size_t j = 0; j < ARRAY(allowed) && all.diff[k].n; j++)
			if (allowed[j] == all.diff[k].reg && !(allowed[j] == 0x8816 && all.diff[k].bad < 2))
				c[n].reg = allowed[j], c[n++].val = all.diff[k].bad;
	{
		static const struct { uint16_t reg; uint32_t val; } more[] = { { 0x88f0, 1 }, { 0x88e8, 1 }, { 0x88e9, 1 }, { 0x88ea, 1 }, { 0x8815, 0 } };
		for (size_t k = 0; k < ARRAY(more) && n < (int)ARRAY(c); k++) {
			bool had = false;
			for (int j = 0; j < n; j++)
				had |= c[j].reg == more[k].reg;
			if (!had)
				c[n].reg = more[k].reg, c[n++].val = more[k].val;
		}
	}
	/* 剩下的时间要容得下卡死一次、再写回去，不然不开始写 */
	for (bool found = false; did < n && !found && now_ns() + 2 * tx_wait_ns() + 2 * share < tx_at(100); did++) {
		char nm[24];
		struct txrun *x;
		const int64_t t = now_ns() + share;
		snprintf(nm, sizeof(nm), "probe.%x", c[did].reg);
		x = tx_add(nm, K_GLYPH, 1, "rbnote");
		/* c 最多六个，放得下；要是放不下，宁可不写，不能截半个数写进去 */
		if (snprintf(x->poke, sizeof(x->poke), "%x:%x%s", c[did].reg, c[did].val, back) >= (int)sizeof(x->poke)) {
			x->poke[0] = 0;
			give_up(&x->m, V_SKIP, "reason=too_long", 0);
			break;
		}
		x->many = x->note = x->quiet = x->whole = true;
		atomic_store(&tx->back, BK_LEFT);
		tx_more(path, x, t < end ? t : end);
		tx_finish(x);
		found = all_bad(x);
		snprintf(back + strlen(back), sizeof(back) - strlen(back), ",%x:%x", c[did].reg, tx->orig[note_word(c[did].reg)]);
	}
	if (back[0]) {
		tx->aux = (struct txrun){ .kind = K_GLYPH, .gm = 1, .note = true, .quiet = true, .whole = true, .back = true };
		snprintf(tx->aux.m.tu, sizeof(tx->aux.m.tu), "nocrcntl,rbnote"), snprintf(tx->aux.poke, sizeof(tx->aux.poke), "%s", back + 1);
		if (tx_more(path, &tx->aux, now_ns() + share) && tx->aux.read == RD_OK)
			atomic_store(&tx->back, BK_OK);
	}
}

static void tx_plan(const char *path)
{
	const struct shares *const p = opt_vmbuf ? &vm_plan : &phone_plan;
	int64_t end = tx_at(98);
	struct txrun *raw[2], *mix[4], *bad = NULL;
	int f;
	bool shown, done = false;
/* 太短的那几段（云端试的时候总时间短）至少半秒 */
#define SHARE(x) ((int64_t)opt_glyph_ms * 1000 * (x) > 500000000 ? (int64_t)opt_glyph_ms * 1000 * (x) : 500000000)
#define UNTIL(x) (now_ns() + SHARE(x) < end ? now_ns() + SHARE(x) : end)
/* 和要查的不是一回事，走换选项重跑那条老路：只坏几个小块的；不分块也坏的 */
#define STRANGE(x) ((x)->hits && strcmp((x)->say, "skip") && ((x)->worst < TX_W * TX_H / 20 || !(x)->gm))
	tx->mains = 2 + (p->r_busy ? 4 : 3);
	for (int i = 0; i < 2; i++) {
		raw[i] = tx_add(i ? "glyph.raw" : "layer.raw", i ? K_GLYPH : K_LAYER, 1, "nocrcntl,rbnote");
		raw[i]->rest = raw[i]->note = true;
		tx_one(path, raw[i], UNTIL(p->raw));
		if (raw[i]->frames)
			one_run(raw[i]);
		if (!bad && STRANGE(raw[i]))
			bad = raw[i];
	}
	for (int i = 0; i < 2; i++) {
		struct txrun *x = &tx->flip[i], *l = &tx->leave[i];
		*x = (struct txrun){ .kind = K_GLYPH, .gm = 1, .note = true, .quiet = true, .whole = true };
		snprintf(x->m.tu, sizeof(x->m.tu), "nocrcntl,rbnote"), snprintf(x->poke, sizeof(x->poke), "8816:%d", i);
		*l = *x, l->poke[0] = 0;
	}
	for (int k = 0; k < 4 && !bad; k++)
		tx_more(path, &tx->flip[k & 1], UNTIL(p->flip));
	atomic_store(&tx->flip_st, 1);
	f = flip_of(), shown = f == F_ZERO || f == F_ONE;
	for (int k = 0; k < 2 && shown; k++) {
		const int v = f == F_ZERO ? k : !k; /* 会弄坏的那个值先写，最后留下的是好的 */
		tx->aux = tx->flip[v], tx->aux.runs = 0;
		if (tx_more(path, &tx->aux, UNTIL(p->poke)))
			tx_more(path, &tx->leave[v], UNTIL(p->watch));
	}
	atomic_store(&tx->leave_st, 1);
	/* 前面没弄坏，后面要逐个写别的寄存器：先给它留出时间（六个，加上写回去的；还要容得下一次卡死，不然来不及写回去） */
	if (p->probe && f == F_NONE && tx->has_orig)
		end -= 7 * SHARE(p->probe) + 2 * tx_wait_ns();
	if (!bad) {
		static const char *const names[] = { "mix.raw", "mix.fix", "mix.busy", "mix.sysmem" };
		static const char *const tus[] = { "nocrcntl,rbnote", "rbnote", "nocrcntl,rbnote", "rbnote" };
		for (int j = 0; j < 4; j++) {
			mix[j] = NULL;
			if (j == 2 && !p->r_busy)
				continue;
			mix[j] = tx_add(names[j], K_GLYPH, j != 3, tus[j]);
			mix[j]->many = mix[j]->rest = mix[j]->note = true, mix[j]->busy = j == 2;
		}
		for (int i = 0; i < p->rounds && !done && !bad; i++) {
			/* 故意写的已经说明问题了：后一半不要旁边陪画的，时间给原样（还没自己坏过）或者修法。不分块的本来就短，照留 */
			const bool two = shown && i >= p->rounds / 2, seen = raw[0]->hits || raw[1]->hits || mix[0]->hits;
			const int ms[] = { p->r_raw + (two && !seen ? p->r_busy : 0), p->r_fix + (two && seen ? p->r_busy : 0), two ? 0 : p->r_busy, p->r_sys };
			for (int j = 0; j < 4 && !bad; j++) {
				if (!ms[j] || !mix[j] || (atomic_load(&mix[j]->m.verdict) && !mix[j]->runs))
					continue;
				mix[j]->kind = i & 1 ? K_LAYER : K_GLYPH;
				tx_more(path, mix[j], UNTIL(ms[j]));
				if (STRANGE(mix[j]))
					bad = mix[j];
			}
			done = enough(mix[1]) && shown;
		}
		/* 剩下的机动时间：原样一次也没自己坏过，就接着跑原样（不然比不出什么）；坏过了就跑修法，凑够帧数 */
		while (shown && !done && !bad && !mix[1]->hits && now_ns() + SHARE(p->r_fix) / 2 < end) {
			struct txrun *const x = mix[1]->need ? mix[1] : mix[0];
			x->kind = x->kind == K_GLYPH ? K_LAYER : K_GLYPH;
			if (!tx_more(path, x, UNTIL(p->r_fix)))
				break;
			if (STRANGE(x))
				bad = x;
			done = enough(mix[1]);
		}
		/* 不分块的只画一小会：照原样的坏法算，不够就写明，别当成「不分块测过了，没问题」 */
		if (!enough(mix[3]) && mix[3]->need && mix[3]->frames && !mix[3]->hits && !atomic_load(&mix[3]->m.verdict))
			snprintf(mix[3]->m.txt, sizeof(mix[3]->m.txt), "reason=too_short");
		for (int j = 0; j < 4; j++)
			if (mix[j])
				tx_finish(mix[j]);
		if (p->probe && f == F_NONE && !bad && tx->has_orig)
			tx_probe(path, SHARE(p->probe), tx_at(98) - SHARE(p->probe));
		else if (p->probe && f == F_NONE && !bad)
			give_up(&tx_add("probe", K_GLYPH, 1, "")->m, V_SKIP, "reason=no_original", 0);
	}
	if (bad)
		tx_retry(path, bad, tx_at(98));
#undef STRANGE
#undef UNTIL
#undef SHARE
}

static void tx_main(const char *path, int go) __attribute__((noreturn));
static void tx_main(const char *path, int go)
{
	/* 平常那一遍，两秒：各占总时间的百分之几，启动一次驱动要几十毫秒，算在里面。前面有坏了的，后面的减半，留给重跑。
	   用的是驱动现在的样子（分块时写 0x8816） */
	static const struct { const char *name; int kind, gm, pct; } mains[] = {
		{ "layer", K_LAYER, 1, 25 }, { "glyph", K_GLYPH, 1, 25 }, { "layer.sysmem", K_LAYER, 0, 16 }, { "glyph.sysmem", K_GLYPH, 0, 16 } };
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
	if (opt_glyph_only) {
		tx_plan(path);
		beside(path, false, false);
		atomic_store(&tx->done, 1);
		_exit(0);
	}
	tx->mains = ARRAY(mains);
	for (int i = 0; i < tx->mains; i++) {
		struct txrun *x = tx_add(mains[i].name, mains[i].kind, mains[i].gm, "");
		/* 手机上旁边总有原厂的驱动在合成画面；虚拟机里没有它，宿主自己就在旁边画 */
		x->beside = !opt_vmbuf;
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

/* 「值:坏了几帧/一共几帧」接在 b 后面 */
static void put_tally(char *b, size_t cap, const char *key, const struct tally *t, size_t n, bool hex)
{
	size_t k = strlen(b);
	bool any = false;
	for (size_t i = 0; i < n; i++) {
		if (!t[i].all || k >= cap)
			continue;
		k += (size_t)snprintf(b + k, cap - k, "%s%s", any ? "," : key, any ? "" : "=");
		k += k < cap ? (size_t)snprintf(b + k, cap - k, hex ? "%x:%d/%d" : "%u:%d/%d", t[i].val, t[i].bad, t[i].all) : 0;
		any = true;
	}
	if (any && k < cap - 1)
		strcat(b, " ");
}
static void say_flip(void)
{
	const struct txrun *a = &tx->flip[0], *b = &tx->flip[1];
	const int f = flip_of();
	if (f == F_SKIP) {
		say("tiles.flip", "SKIP", "info=skip reason=%s", atomic_load(&a->m.verdict) == V_HANG || atomic_load(&b->m.verdict) == V_HANG ? "hang" : a->m.bw < 0 || b->m.bw < 0 ? "sysmem" : "too_few");
		return;
	}
	/* zero / one：写 0 / 写 1 的那几帧，按那种坏法坏了几帧 / 看得出来的几帧；odd：坏了但不是那种坏法 */
	say("tiles.flip", "SKIP", "info=%s zero=%d/%d one=%d/%d odd=%d/%d read=%s ms=%d", flips[f], a->skips, a->due, b->skips, b->due, a->odd, b->odd,
	    reads[a->read > b->read ? a->read : b->read], atomic_load(&a->m.ms) + atomic_load(&b->m.ms));
}
static void say_leave(void)
{
	const struct txrun *a = &tx->leave[0], *b = &tx->leave[1], *x = flip_of() == F_ONE ? b : a, *y = x == a ? b : a;
	char s[2][24], heal[40] = "";
	if (!a->runs || !b->runs) {
		say("tiles.leave", "SKIP", "info=skip reason=%s", flip_of() == F_NONE ? "no_effect" : "not_run");
		return;
	}
	if (x->lead && x->lead_ms >= 0)
		snprintf(heal, sizeof(heal), " heal=%d heal_ms=%d", x->lead, x->lead_ms);
	else if (x->lead)
		snprintf(heal, sizeof(heal), " heal=never");
	snprintf(s[0], sizeof(s[0]), "%d/%d", a->bad_frames, a->frames), snprintf(s[1], sizeof(s[1]), "%d/%d", b->bad_frames, b->frames);
	say("tiles.leave", "SKIP", "info=%s after0=%s after1=%s%s", x->lead && !y->lead ? "follows" : x->bad_frames || y->bad_frames ? "odd" : "no", s[0], s[1], heal);
}
/* 什么都不写的那几格，合起来 */
static void say_regs(void)
{
	struct txrun all;
	char b[200] = "";
	size_t n;
	natural(&all, true);
	put_tally(b, sizeof(b), "note", all.lv, ARRAY(all.lv), false);
	put_tally(b, sizeof(b), "cr", all.cr, ARRAY(all.cr), true);
	n = strlen(b);
	n += (size_t)snprintf(b + n, sizeof(b) - n, "cmp=%d", all.cmp);
	/* 寄存器:坏帧的值>好帧的值:几张坏帧是这样 */
	for (size_t k = 0; k < ARRAY(all.diff) && all.diff[k].n && n < 140; k++)
		n += (size_t)snprintf(b + n, sizeof(b) - n, "%s%x:%x>%x:%d", k ? "/" : " diff=", all.diff[k].reg, all.diff[k].bad, all.diff[k].good, all.diff[k].n);
	say("tiles.regs", "SKIP", "read=%s %s", reads[all.read], b);
}
/* 逐个写过别的寄存器：写回去没有 */
static void say_back(void)
{
	const int b = atomic_load(&tx->back);
	if (b != BK_NONE)
		say("tiles.back", b == BK_OK ? "PASS" : "SKIP", "info=%s read=%s poke=%s", b == BK_OK ? "ok" : "failed", reads[tx->aux.read], tx->aux.poke[0] ? tx->aux.poke : "none");
}

static int st_texels(void)
{
	enum { BADL, ERRL, LEFT, FIXED, UNTRIED, NLIST };
	static const char *const key[NLIST] = { "bad", "err", "left", "fix", "untried" };
	struct names l[NLIST] = { 0 };
	const char *alt[NLIST] = { 0 };
	const char *again = NULL, *junk = NULL, *info, *reason = NULL, *cause = NULL, *p;
	char where[12] = "", like[8] = "", c[24];
	int shown = 0, hits = 0, ran = 0, ok = 0, tried = 0, early = 0, same = 0, ms = opt_glyph_ms, told = 0;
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
			for (int k = 0; k < 4; k++) {
				static const char *const part[] = { "", ".pix", ".look", ".reg" };
				char nm[24];
				if (!tx->hit[hits].line[k][0])
					continue;
				snprintf(nm, sizeof(nm), "tiles.hit%d%s", hits + 1, part[k]);
				say(nm, "SKIP", "%s", tx->hit[hits].line[k]);
			}
		if (told == 0 && opt_glyph_only && shown >= 2 && atomic_load(&tx->flip_st))
			say_flip(), told++;
		if (told == 1 && atomic_load(&tx->leave_st))
			say_leave(), told++;
		for (; shown < atomic_load(&tx->n); shown++) {
			struct txrun *r = &tx->r[shown];
			const bool retry = !strncmp(r->m.name, "retry.", 6);
			const char *nm = r->m.name;
			char full[40], bins[48] = "", more[300] = "", line[600];
			int v, k;
			if (atomic_load(&r->m.st) != 2) {
				if (!last)
					break;
				if (r->many)
					tx_finish(r);
				else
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
			if (opt_glyph_only && !retry) {
				if (r->bad_frames)
					snprintf(more + strlen(more), sizeof(more) - strlen(more), "bad_frames=%d ", r->bad_frames);
				if (r->many)
					snprintf(more + strlen(more), sizeof(more) - strlen(more), "runs=%d ", r->runs);
				if (r->need)
					snprintf(more + strlen(more), sizeof(more) - strlen(more), "need=%d need_ms=%d ", r->need, r->need_ms);
			}
			if (r->say[0])
				snprintf(more + strlen(more), sizeof(more) - strlen(more), "say=%s:%d ", r->say, r->same);
			if (r->poke[0])
				snprintf(more + strlen(more), sizeof(more) - strlen(more), "poke=%.*s skip=%d/%d ", (int)strcspn(r->poke, ","), r->poke, r->skips, r->due);
			if (r->read == RD_BAD)
				snprintf(more + strlen(more), sizeof(more) - strlen(more), "read=bad ");
			else if (!retry && !r->poke[0])
				put_tally(more, sizeof(more), "cr", r->cr, ARRAY(r->cr), true);
			if (!retry)
				put_tally(more, sizeof(more), "rest", r->rests, ARRAY(r->rests), false);
			if (r->same > same && strcmp(nm, "junk"))
				same = r->same, memcpy(like, r->say, sizeof(like));
			early += r->early;
			/* 一行最多 199 个字符：放不下就从后面整项地丢 */
			k = snprintf(line, sizeof(line), "info=%s %sframes=%d ms=%d %s%s", verdicts[v], bins, r->frames, atomic_load(&r->m.ms), more, r->m.txt);
			while (k && line[k - 1] == ' ')
				line[--k] = 0;
			if (r->early)
				k += snprintf(line + k, sizeof(line) - (size_t)k, " early=%d", r->early);
			if (r->hits && r->note && !retry) {
				char lv[64] = "";
				put_tally(lv, sizeof(lv), "note", r->lv, ARRAY(r->lv), false);
				k += snprintf(line + k, sizeof(line) - (size_t)k, " %.*s", (int)strcspn(lv, " "), lv);
			} else if (r->hits && r->bare && !retry) {
				k += snprintf(line + k, sizeof(line) - (size_t)k, " bare=%d/%d", r->bare_hits, r->bare);
			}
			for (const int room = 199 - 10 - (int)strlen(full); k > room; line[k] = 0)
				while (k > 0 && line[--k] != ' ')
					;
			say(full, v == V_CLEAN ? "PASS" : "SKIP", "%s", line);
			if (!strncmp(nm, "probe", 5)) {
				; /* 故意写坏的，不算 */
			} else if (!strcmp(nm, "junk")) {
				junk = verdicts[v];
			} else if (retry) {
				if (!strcmp(nm + 6, "again")) {
					again = verdicts[v];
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
	if (opt_glyph_only) {
		if (told < 1)
			say_flip();
		if (told < 2)
			say_leave();
		say_back();
		say_regs();
	}
	info = l[BADL].n ? "corrupt" : l[ERRL].n ? "failed" : l[LEFT].n || ran < tx->mains ? "partial" : "clean";
	n = (size_t)snprintf(b, sizeof(b), "info=%s ok=%d/%d ms=%.0f", info, ok, ran, ms_since(t0));
	if (!opt_vmbuf && opt_glyph_only)
		n += (size_t)snprintf(b + n, sizeof(b) - n, " busy=%d", atomic_load(&tx->busy));
	else if (!opt_vmbuf)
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
	if (opt_glyph_only)
		n += (size_t)snprintf(b + n, sizeof(b) - n, " cause=%s", cause = cause_of(c, sizeof(c)));
	if (l[BADL].n && again && !strcmp(again, "clean")) {
		alt[FIXED] = "unsure"; /* 原样也没再坏 */
	} else if (opt_glyph_only && !again) {
		struct txrun *fix = NULL;
		for (int i = 0; i < atomic_load(&tx->n); i++)
			if (!strcmp(tx->r[i].m.name, "mix.fix"))
				fix = &tx->r[i];
		if (l[BADL].n)
			alt[FIXED] = fix_of(fix, cause);
	} else if (l[BADL].n && !l[FIXED].n) {
		alt[FIXED] = tried ? "none" : "untested";
	}
	put_lists(b, n, 199 - strlen("GPU tiles.texels SKIP "), NLIST, key, l, alt);
	report(S_TEXELS, !strcmp(info, "clean") ? "PASS" : "SKIP", "%s", b);
	return 0;
}
