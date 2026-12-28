/* 分块渲染（GMEM）对照表：同一张整屏的图，每格只多一样东西，看是哪一样让分块画错地方；有画错的，再逐个开驱动里默认关着的
   修法（../turnip/patches/0008，TU_DEBUG 的词）重画那一格。只报情况，没有 FAIL。只由 gpu-hello.c 包含。

   进程：主进程加载驱动之前 fork 出「管事的」，它从不碰驱动；每换一套 TU_DEBUG（驱动只读一次）由它另 fork 一个干活的。
   干活的卡死、崩溃：杀掉，那一格记 hang / crash，从下一格接着来。结果放共享内存，管事的没了主进程也读得到。 */

enum {
	C_LOAD = 1 << 0,     /* loadOp：读回原来的内容，再画几块 */
	C_DC = 1 << 1,       /* loadOp：不管原来的内容 */
	C_S8 = 1 << 2,       /* 带模板 */
	C_D24S8 = 1 << 3,    /* 带深度模板 */
	C_DSKEEP = 1 << 4,   /* 模板也写回内存 */
	C_CLEARATT = 1 << 5, /* 渲染中途 vkCmdClearAttachments */
	C_BLEND = 1 << 6,
	C_SECOND = 1 << 7,   /* 二级命令缓冲 */
	C_TEX = 1 << 8,      /* 先离屏画一张，再采样 */
	C_PRE = 1 << 9,      /* 前面有上传、清图、小图渲染 */
	C_MSAA = 1 << 10,    /* 4 倍采样再解析 */
	C_BURST = 1 << 11,   /* 三张图轮着连续提交，中间不等 */
	C_VMBUF = 1 << 12,   /* 画进宿主的缓冲 */
	C_OTHER = 1 << 13,   /* 同时有另一个驱动在画 */
	C_TALL = 1 << 14,    /* 高度不减 */
	C_PROOF = 1 << 15,   /* storeOp 不写回：内存没变 = 真的画在分块内存里 */
	C_TWIN = 1 << 16,    /* 跟 C_OTHER 一起：旁边画的是同一个驱动，也分块 */
	/* 主力机真界面的样子（v169 开机时 rpnote 说的，Adreno 830）：驱动会分成 1x2 块，每块 1344x1440 */
	C_UI = 1 << 17,      /* 1296x2852 */
	C_PART = 1 << 18,    /* 跟 C_UI | C_LOAD 一起：只重画第二块里的一条，别处原样留着 */
	C_UBWC = 1 << 19,    /* 1344x2880，不是线性图：驱动自己会压缩。抄出来核对 */
	C_DEF = 1 << 20,     /* 不强制分块，由驱动自己挑：装出去就是这样（多片的 A8xx，Adreno 830 在内，是直接画进内存） */
};
#define UI_PART ((VkRect2D){ { 96, 2520 }, { 1104, 152 } })

static const struct cell { const char *name; unsigned f; const char *tu; } cells[] = {
	{ "proof", C_PROOF, "" },
	{ "base", 0, "" },
	/* 最像真界面，最可能只有它画错：排在前面，时间不够也轮得到，后面还来得及试修法 */
	{ "mixed", C_DC | C_S8 | C_CLEARATT | C_BLEND | C_SECOND | C_TEX | C_PRE | C_BURST, "" },
	{ "default", C_DEF | C_UI | C_BURST, "" },
	{ "ui", C_UI, "" },
	{ "part", C_UI | C_LOAD | C_PART, "" },
	{ "ubwc", C_UBWC, "" },
	{ "tall", C_TALL, "" },
	{ "load", C_LOAD, "" },
	{ "dontcare", C_DC, "" },
	{ "clearatt", C_CLEARATT, "" },
	{ "burst", C_BURST, "" },
	{ "s8", C_S8, "" },
	{ "s8keep", C_S8 | C_DSKEEP, "" },
	{ "d24s8", C_D24S8, "" },
	{ "msaa", C_MSAA, "" },
	{ "blend", C_BLEND, "" },
	{ "tex", C_TEX, "" }, /* 离屏那张也核对：唯一不是线性的目标 */
	{ "pre", C_PRE, "" },
	{ "second", C_SECOND, "" },
	{ "vmbuf", C_VMBUF, "" },
	{ "twin", C_OTHER | C_TWIN | C_DC, "" },
	{ "other", C_OTHER | C_DC, "" },
	/* 下面两格是对照，在修法后面跑，不计入结论 */
	/* 和 ui 只差一样：不写补丁 0009 分块时每块写 0 的那个寄存器。它画错 = 那个写真的有用；没画错不说明没用 */
	{ "old", C_UI, "noresolvecntl" },
	/* 反过来试：故意把「整张都在分块内存里」那一位设成 1，看是不是就成了手机上那个样子 */
	{ "full", 0, "resolvefull" },
};
#define CELLS ARRAY(cells)
#define CELL_OLD (CELLS - 2)
#define CELL_FULL (CELLS - 1)
#define CELL_MIXED 2

/* 最可疑的先试，时间不够也轮得到它。sticky：改了寄存器，值可能留给后来的进程，见 mx_main 里的复查 */
static const struct { const char *name, *tu; bool sticky; } fixes[] = {
	{ "resolvecntl", "resolvecntl", true },
	{ "plainstore", "plainstore", false },
	{ "storesync", "storesync", false },
	{ "rewindow", "rewindow", false },
	{ "unaligned", "unaligned_store", false },
	{ "foveat0", "foveat0", true },
	{ "resolvedim", "resolvedim", true },
	{ "all", "plainstore,storesync,rewindow,foveat0,resolvedim,resolvecntl", true },
};

enum { V_NONE, V_CLEAN, V_CORRUPT, V_SYSMEM, V_FAILED, V_HANG, V_CRASH, V_SKIP };
static const char *const verdicts[] = { "none", "clean", "corrupt", "sysmem", "failed", "hang", "crash", "skip" };

struct mxrun {
	char name[24];
	unsigned cell;
	char tu[80];
	atomic_int st;           /* 0 没轮到，1 在跑，2 完了 */
	_Atomic int64_t t0;      /* 开始、或者最近画完一帧的时刻：一格要画好几帧，慢不等于卡死 */
	atomic_int verdict;
	atomic_int ms;           /* 花了多久 */
	int after;               /* 改寄存器的修法：之后不带它再跑一次的结果 */
	int bw, bh, tw, th;      /* 驱动自己说的：几列几行、每块多大。bw = -1：直接画进内存；0 = 没说 */
	char lay;                /* 也是它说的，第一个附件：l 线性、t 铺块、u 压缩；0 = 没说 */
	char txt[150];
};
static struct mx {
	atomic_int n, done;
	atomic_int cells;       /* 前这么多项是平常的格，后面是原样再跑、修法、full */
	atomic_int other, stop; /* 旁边那个画了几帧；叫它停 */
	char otherr[64];
	int64_t t0;
	struct mxrun r[64];
} *mx;
static struct { pid_t pid; int go; } mxp = { -1, -1 };

static int opt_matrix_ms = 4500, matrix_used_ms;
static const char *opt_other = "libvulkan.so";
/* 一次提交最多等多久；两倍这么久一帧都没画完算卡死。整个对照表很慢的时候（云端软件渲染）跟着放宽 */
static int64_t wait_ns(void) { return (int64_t)(opt_matrix_ms ? opt_matrix_ms : 4500) * 1000000 / 6; } /* 0：不跑对照表，字形图旁边那个驱动还要用 */

/* ---- 一格要用的东西 ---- */
enum { MAXI = 3 };
struct rig {
	unsigned f;
	uint32_t w, h;
	int n;
	struct img im[MAXI], tex, tiny;
	struct buf b[MAXI], up, texb; /* texb：不是线性的那张（离屏的、ubwc 的）抄出来给 CPU 看 */
	VkSubresourceLayout sl[MAXI];
	VkFramebuffer fb[MAXI];
	VkRenderPass rp;
	VkPipeline tile, blend, copy;
	VkDescriptorSet ds;
	VkCommandBuffer cb[MAXI], sec[MAXI], texcb;
	VkFence fence[MAXI];
	bool fresh[MAXI]; /* 还没画过：布局是建图时的 */
	bool linear;      /* 建图时是 PREINITIALIZED，CPU 写的内容要留着 */
};

/* 只在分块内存里待着的附件：模板、多重采样 */
static int new_att(VkFormat fmt, VkSampleCountFlagBits n, VkImageUsageFlags use, VkImageAspectFlags as, uint32_t w, uint32_t h, VkImageView *v)
{
	VkImageCreateInfo ci = { .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, .imageType = VK_IMAGE_TYPE_2D, .format = fmt, .extent = { w, h, 1 }, .mipLevels = 1,
		.arrayLayers = 1, .samples = n, .tiling = VK_IMAGE_TILING_OPTIMAL, .usage = use };
	VkImageViewCreateInfo vi = { .sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO, .viewType = VK_IMAGE_VIEW_TYPE_2D, .format = fmt, .subresourceRange = { as, 0, 1, 0, 1 } };
	VkMemoryAllocateInfo ai = { .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO };
	VkMemoryRequirements mr;
	VkDeviceMemory m;
	int t;
	TRY(vkCreateImage(g.dev, &ci, NULL, &vi.image));
	vkGetImageMemoryRequirements(g.dev, vi.image, &mr);
	t = mem_type(mr.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT, VK_MEMORY_PROPERTY_LAZILY_ALLOCATED_BIT);
	if (t < 0)
		FAILF("err=no_device_local_memory");
	ai.allocationSize = mr.size, ai.memoryTypeIndex = (uint32_t)t;
	TRY(vkAllocateMemory(g.dev, &ai, NULL, &m));
	TRY(vkBindImageMemory(g.dev, vi.image, m, 0));
	TRY(vkCreateImageView(g.dev, &vi, NULL, v));
	return 0;
out:
	return -1;
}

static bool format_ok(VkFormat fmt, VkImageUsageFlags use)
{
	VkPhysicalDeviceImageFormatInfo2 fi = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_IMAGE_FORMAT_INFO_2, .format = fmt, .type = VK_IMAGE_TYPE_2D,
		.tiling = VK_IMAGE_TILING_OPTIMAL, .usage = use };
	VkImageFormatProperties2 fp = { .sType = VK_STRUCTURE_TYPE_IMAGE_FORMAT_PROPERTIES_2 };
	return vkGetPhysicalDeviceImageFormatProperties2(g.pdev, &fi, &fp) == VK_SUCCESS;
}

static int rig_pass(struct rig *r, VkFormat dsf)
{
	const VkAttachmentLoadOp load = r->f & C_LOAD ? VK_ATTACHMENT_LOAD_OP_LOAD : r->f & C_DC ? VK_ATTACHMENT_LOAD_OP_DONT_CARE : VK_ATTACHMENT_LOAD_OP_CLEAR;
	const bool ms = r->f & C_MSAA;
	VkAttachmentDescription ad[3] = {
		{ .format = VK_FORMAT_R8G8B8A8_UNORM, .samples = VK_SAMPLE_COUNT_1_BIT, .loadOp = load,
		  .storeOp = r->f & C_PROOF ? VK_ATTACHMENT_STORE_OP_DONT_CARE : VK_ATTACHMENT_STORE_OP_STORE, .stencilLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE,
		  .stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE, .initialLayout = VK_IMAGE_LAYOUT_GENERAL, .finalLayout = VK_IMAGE_LAYOUT_GENERAL } };
	VkAttachmentReference col = { 0, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL }, res = { 1, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL },
			      ds = { 0, VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL };
	VkSubpassDescription sd = { .pipelineBindPoint = VK_PIPELINE_BIND_POINT_GRAPHICS, .colorAttachmentCount = 1, .pColorAttachments = &col };
	const VkPipelineStageFlags at = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT | VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT;
	const VkAccessFlags wr = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT;
	VkSubpassDependency dep[2] = {
		{ VK_SUBPASS_EXTERNAL, 0, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, at, VK_ACCESS_MEMORY_WRITE_BIT,
		  wr | VK_ACCESS_COLOR_ATTACHMENT_READ_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT, 0 },
		{ 0, VK_SUBPASS_EXTERNAL, at, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, wr, VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT, 0 },
	};
	VkRenderPassCreateInfo ri = { .sType = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO, .attachmentCount = 1, .pAttachments = ad, .subpassCount = 1, .pSubpasses = &sd,
		.dependencyCount = 2, .pDependencies = dep };
	VkFramebufferCreateInfo fi = { .sType = VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO, .width = r->w, .height = r->h, .layers = 1 };
	VkImageView v[3];
	int own = 0; /* 自己的图在第几个附件 */
	if (ms) {
		ad[1] = ad[0];
		ad[1].loadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE;
		ad[0].samples = VK_SAMPLE_COUNT_4_BIT, ad[0].storeOp = VK_ATTACHMENT_STORE_OP_DONT_CARE, ad[0].initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
		sd.pResolveAttachments = &res;
		ri.attachmentCount = 2, own = 1;
		if (new_att(VK_FORMAT_R8G8B8A8_UNORM, VK_SAMPLE_COUNT_4_BIT, VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT, VK_IMAGE_ASPECT_COLOR_BIT, r->w, r->h, &v[0]))
			goto out;
	}
	if (dsf) {
		const VkAttachmentStoreOp st = r->f & C_DSKEEP ? VK_ATTACHMENT_STORE_OP_STORE : VK_ATTACHMENT_STORE_OP_DONT_CARE;
		ds.attachment = ri.attachmentCount;
		ad[ri.attachmentCount++] = (VkAttachmentDescription){ .format = dsf, .samples = ad[0].samples, .loadOp = VK_ATTACHMENT_LOAD_OP_CLEAR, .storeOp = st,
			.stencilLoadOp = VK_ATTACHMENT_LOAD_OP_CLEAR, .stencilStoreOp = st, .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED,
			.finalLayout = VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL };
		sd.pDepthStencilAttachment = &ds;
		if (new_att(dsf, ad[0].samples, VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT,
			    VK_IMAGE_ASPECT_STENCIL_BIT | (dsf == VK_FORMAT_S8_UINT ? 0 : VK_IMAGE_ASPECT_DEPTH_BIT), r->w, r->h, &v[ds.attachment]))
			goto out;
	}
	TRY(vkCreateRenderPass(g.dev, &ri, NULL, &r->rp));
	fi.renderPass = r->rp, fi.attachmentCount = ri.attachmentCount, fi.pAttachments = v;
	for (int i = 0; i < r->n; i++) {
		v[own] = r->im[i].v;
		TRY(vkCreateFramebuffer(g.dev, &fi, NULL, &r->fb[i]));
	}
	return 0;
out:
	return -1;
}

static int rig_up(struct rig *r, unsigned f, bool optimal)
{
	VkFormat dsf = f & C_S8 ? VK_FORMAT_S8_UINT : f & C_D24S8 ? VK_FORMAT_D24_UNORM_S8_UINT : VK_FORMAT_UNDEFINED;
	VkShaderModule vs = VK_NULL_HANDLE, ft = VK_NULL_HANDLE, fc = VK_NULL_HANDLE;
	VkCommandBufferAllocateInfo ai = { .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO, .commandPool = g.pool, .level = VK_COMMAND_BUFFER_LEVEL_SECONDARY };
	struct pipe_opt lk = { .samples = f & C_MSAA ? VK_SAMPLE_COUNT_4_BIT : VK_SAMPLE_COUNT_1_BIT, .stencil = dsf != VK_FORMAT_UNDEFINED };
	int ret = -1;
	memset(r, 0, sizeof(*r));
	optimal |= (f & C_UBWC) != 0;
	r->f = f, r->n = f & C_BURST ? MAXI : 1, r->linear = !optimal && !(f & C_VMBUF);
	r->w = opt_w, r->h = f & C_TALL ? opt_h : opt_h * 99 / 100; /* 2400 → 2376：客户机屏幕的高度 */
	if (f & (C_UI | C_UBWC))
		r->w = f & C_UI ? 1296 : 1344, r->h = f & C_UI ? 2852 : 2880;
	if (dsf && !format_ok(dsf, VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT))
		FAILF("reason=no_format");
	for (int i = 0; i < r->n; i++) {
		r->fresh[i] = true;
		if (f & C_VMBUF) {
			const unsigned keep = opt_h;
			int bad;
			opt_h = r->h, bad = st_import(), opt_h = keep;
			if (bad)
				goto out;
			if (v.as_buffer)
				FAILF("reason=no_image_import");
			r->im[i] = v.im, r->sl[i].rowPitch = v.i.stride;
			r->b[i].p = mmap(NULL, v.i.size, PROT_READ | PROT_WRITE, MAP_SHARED, v.i.fd, 0);
			if (r->b[i].p == MAP_FAILED)
				FAILF("err=mmap errno=%d", errno);
			r->b[i].coherent = true;
		} else if (optimal ? new_img(&r->im[i], r->w, r->h) : new_linear(&r->im[i], &r->b[i], &r->sl[i], r->w, r->h, VK_IMAGE_LAYOUT_PREINITIALIZED)) {
			goto out;
		}
	}
	if (rig_pass(r, dsf) || new_cmds(r->cb, (uint32_t)r->n))
		goto out;
	for (int i = 0; i < r->n; i++)
		if (new_fence(&r->fence[i]))
			goto out;
	ai.commandBufferCount = (uint32_t)r->n;
	TRY(vkAllocateCommandBuffers(g.dev, &ai, r->sec));
	if ((f & C_TEX) && (new_img(&r->tex, r->w, r->h) || new_set(&r->ds, g.dsl_tex, r->tex.v, VK_NULL_HANDLE)))
		goto out;
	if ((f & (C_TEX | C_UBWC)) && (new_buf(&r->texb, r->w * r->h * 4, VK_BUFFER_USAGE_TRANSFER_DST_BIT) || new_cmds(&r->texcb, 1)))
		goto out;
	if ((f & C_PRE) && (new_img(&r->tiny, 300, 260) || new_buf(&r->up, 300 * 260 * 4, VK_BUFFER_USAGE_TRANSFER_SRC_BIT)))
		goto out;
	vs = shader(spv_tri_vert, sizeof(spv_tri_vert)), ft = shader(spv_tile_frag, sizeof(spv_tile_frag)), fc = shader(spv_copy_frag, sizeof(spv_copy_frag));
	if (!vs || !ft || !fc || gfx_pipe(r->rp, g.pl_draw, vs, ft, &lk, &r->tile) || gfx_pipe(r->rp, g.pl_copy, vs, fc, &lk, &r->copy))
		goto out;
	lk.blend = true;
	if (gfx_pipe(r->rp, g.pl_draw, vs, ft, &lk, &r->blend))
		goto out;
	ret = 0;
out:
	vkDestroyShaderModule(g.dev, vs, NULL);
	vkDestroyShaderModule(g.dev, ft, NULL);
	vkDestroyShaderModule(g.dev, fc, NULL);
	return ret;
}

/* 每一格都自己申请：上一格的不还掉，十几张整屏的图要几百兆。跟着设备走的小东西（附件、管线）等进程退出 */
static void rig_down(struct rig *r)
{
	for (int i = 0; i < r->n; i++) {
		if (r->fb[i])
			vkDestroyFramebuffer(g.dev, r->fb[i], NULL);
		if (r->f & C_VMBUF) {
			if (r->b[i].p && r->b[i].p != MAP_FAILED)
				munmap(r->b[i].p, v.i.size);
			vmbuf_done();
		} else {
			free_img(&r->im[i]);
		}
	}
	if (r->tex.i)
		free_img(&r->tex);
	if (r->tiny.i)
		free_img(&r->tiny);
	if (r->up.b)
		free_buf(&r->up);
	if (r->texb.b)
		free_buf(&r->texb);
}

#define JUNK 0xFFu
/* tag：最后留下的那一层；RECTS 的几块是 tag + 1 */
static void rig_draws(struct rig *r, VkCommandBuffer cb, uint32_t tag)
{
	VkViewport vp = { 0, 0, (float)r->w, (float)r->h, 0, 1 };
	VkRect2D sc = { { 0, 0 }, { r->w, r->h } };
	struct push pc = { (float)r->w, (float)r->h, 0, JUNK };
	const VkShaderStageFlags ss = VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT;
	vkCmdSetViewport(cb, 0, 1, &vp);
	vkCmdSetScissor(cb, 0, 1, &sc);
	if (r->f & C_CLEARATT) {
		VkClearAttachment ca[2] = { { .aspectMask = VK_IMAGE_ASPECT_COLOR_BIT, .clearValue.color.float32 = { 1, 0, 1, 1 } },
					    { .aspectMask = VK_IMAGE_ASPECT_STENCIL_BIT, .clearValue.depthStencil.stencil = 5 } };
		VkClearRect cr = { { { 0, 0 }, { r->w, r->h } }, 0, 1 }, part = { { { 100, 50 }, { r->w / 2, r->h - 60 } }, 0, 1 };
		vkCmdClearAttachments(cb, r->f & (C_S8 | C_D24S8) ? 2 : 1, ca, 1, &cr);
		vkCmdClearAttachments(cb, 1, ca, 1, &part);
	}
	if (r->f & C_PART) {
		sc = UI_PART;
		vkCmdSetScissor(cb, 0, 1, &sc);
		vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_GRAPHICS, r->tile);
		for (int i = 0; i < 3; i++) {
			pc.seed = i == 2 ? tag + 1 : JUNK;
			vkCmdPushConstants(cb, g.pl_draw, ss, 0, sizeof(pc), &pc);
			vkCmdDraw(cb, 3, 1, 0, 0);
		}
		return;
	}
	if (r->f & C_LOAD) {
		vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_GRAPHICS, r->tile);
		for (uint32_t i = 0; i < TILE_RECTS; i++) {
			sc = tile_rect(r->w, r->h, 1, i);
			pc.seed = tag + 1;
			vkCmdSetScissor(cb, 0, 1, &sc);
			vkCmdPushConstants(cb, g.pl_draw, ss, 0, sizeof(pc), &pc);
			vkCmdDraw(cb, 3, 1, 0, 0);
		}
		return;
	}
	if (r->f & C_TEX) {
		vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_GRAPHICS, r->copy);
		vkCmdBindDescriptorSets(cb, VK_PIPELINE_BIND_POINT_GRAPHICS, g.pl_copy, 0, 1, &r->ds, 0, NULL);
		vkCmdPushConstants(cb, g.pl_copy, ss, 0, sizeof(pc), &pc);
		vkCmdDraw(cb, 3, 1, 0, 0);
	}
	vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_GRAPHICS, r->tile);
	for (int i = 0; i < 4; i++) {
		pc.seed = i == 3 ? tag : JUNK;
		vkCmdPushConstants(cb, g.pl_draw, ss, 0, sizeof(pc), &pc);
		vkCmdDraw(cb, 3, 1, 0, 0);
	}
	if (r->f & C_BLEND) {
		/* 系数 0 和 1：要读出原来的颜色，但不改它 */
		pc.seed = JUNK;
		vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_GRAPHICS, r->blend);
		vkCmdPushConstants(cb, g.pl_draw, ss, 0, sizeof(pc), &pc);
		vkCmdDraw(cb, 3, 1, 0, 0);
	}
}

static int rig_submit(struct rig *r, int i, uint32_t tag)
{
	VkClearValue cv[3] = { { .color.float32 = { 0, 0, 0, 0 } } };
	VkCommandBuffer cb = r->cb[i];
	VkRenderPassBeginInfo bi = { .sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO, .renderPass = r->rp, .framebuffer = r->fb[i],
		.renderArea = { { 0, 0 }, { r->w, r->h } }, .clearValueCount = 3, .pClearValues = cv };
	if (r->f & C_PART)
		bi.renderArea = UI_PART;
	if (begin(cb))
		return -1;
	img_barrier(cb, r->im[i].i, !r->fresh[i] ? VK_IMAGE_LAYOUT_GENERAL : r->linear ? VK_IMAGE_LAYOUT_PREINITIALIZED : VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_GENERAL,
		    VK_PIPELINE_STAGE_HOST_BIT | VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_ACCESS_HOST_WRITE_BIT | VK_ACCESS_MEMORY_WRITE_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
		    VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
	r->fresh[i] = false;
	if (r->f & C_PRE) {
		VkBufferImageCopy c = { .imageSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 }, .imageExtent = { r->tiny.w, r->tiny.h, 1 } };
		VkImageSubresourceRange sr = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 };
		VkClearColorValue cc = { .float32 = { 0, 1, 0, 1 } };
		img_barrier(cb, r->tiny.i, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_GENERAL, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_ACCESS_MEMORY_WRITE_BIT,
			    VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);
		vkCmdClearColorImage(cb, r->tiny.i, VK_IMAGE_LAYOUT_GENERAL, &cc, 1, &sr);
		img_barrier(cb, r->tiny.i, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
			    VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);
		vkCmdCopyBufferToImage(cb, r->up.b, r->tiny.i, VK_IMAGE_LAYOUT_GENERAL, 1, &c);
		draw(cb, &r->tiny, 200.5f, tag, VK_NULL_HANDLE);
	}
	if (r->f & C_TEX)
		tile_pass(cb, &r->tex, (int)(tag - 0x40) / 4, 0); /* 也带坐标，标记同样是 tag */
	if (r->f & C_SECOND) {
		VkCommandBufferInheritanceInfo ii = { .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_INHERITANCE_INFO, .renderPass = r->rp, .framebuffer = r->fb[i] };
		VkCommandBufferBeginInfo si = { .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
			.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT | VK_COMMAND_BUFFER_USAGE_RENDER_PASS_CONTINUE_BIT, .pInheritanceInfo = &ii };
		TRY(vkBeginCommandBuffer(r->sec[i], &si));
		rig_draws(r, r->sec[i], tag);
		TRY(vkEndCommandBuffer(r->sec[i]));
	}
	vkCmdBeginRenderPass(cb, &bi, r->f & C_SECOND ? VK_SUBPASS_CONTENTS_SECONDARY_COMMAND_BUFFERS : VK_SUBPASS_CONTENTS_INLINE);
	if (r->f & C_SECOND)
		vkCmdExecuteCommands(cb, 1, &r->sec[i]);
	else
		rig_draws(r, cb, tag);
	vkCmdEndRenderPass(cb);
	to_host(cb, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT);
	TRY(vkEndCommandBuffer(cb));
	return submit(cb, 0, NULL, 0, NULL, r->fence[i]);
out:
	return -1;
}

/* 1 = 等不到（卡死）。m 可以是 NULL */
static int rig_wait(struct rig *r, int i, struct mxrun *m)
{
	VkResult s = vkWaitForFences(g.dev, 1, &r->fence[i], VK_TRUE, (uint64_t)wait_ns());
	if (s == VK_TIMEOUT)
		return 1;
	TRY(s);
	TRY(vkResetFences(g.dev, 1, &r->fence[i]));
	if (m)
		atomic_store(&m->t0, now_ns());
	return 0;
out:
	return -1;
}

/* CPU 写满：tag = 0 → 0x5A，否则是带坐标的内容 */
static int rig_fill(struct rig *r, int i, uint32_t tag)
{
	VkMappedMemoryRange m = { .sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE, .memory = r->b[i].m, .size = VK_WHOLE_SIZE };
	if ((r->f & C_VMBUF) && sync_buf(DMA_BUF_SYNC_START | DMA_BUF_SYNC_WRITE))
		FAILF("err=DMA_BUF_SYNC errno=%d", errno);
	for (uint32_t y = 0; y < r->h; y++) {
		uint32_t *d = (uint32_t *)((uint8_t *)r->b[i].p + r->sl[i].offset + y * r->sl[i].rowPitch);
		for (uint32_t x = 0; x < r->w; x++)
			d[x] = tag ? x | y << 12 | tag << 24 : 0x5A5A5A5Au;
	}
	if (r->f & C_VMBUF) {
		if (sync_buf(DMA_BUF_SYNC_END | DMA_BUF_SYNC_WRITE))
			FAILF("err=DMA_BUF_SYNC errno=%d", errno);
	} else if (!r->b[i].coherent) {
		TRY(vkFlushMappedMemoryRanges(g.dev, 1, &m));
	}
	return 0;
out:
	return -1;
}

/* 核对一张图（at = NULL：r->im[i]；否则是抄出来的离屏图）。0 = 对；1 = 不对，txt 里写坏了多少、sig、错位最多的一种。
   sig 只看认得出坐标的像素：每一块都写回到第一块的位置时，最后一块盖在上面，第一块以下从来没人写，占了坏像素的一多半（blank）。
     store0 = 手机上那个样子：内容来自下面的某一块（低了整数块），并且 32 像素一条地按「从第 0 行算起」的分片次序打乱
     row0   = 也是低了整数块，但竖条的次序不是上面那种
   分片：(x/32 + y/32) % 3，同一片里的列号不变，所以错开几条由那一块的起始行决定（1216 行的块：1、2、0；起始行是 96 的倍数就不错开）。
   只在 1216 上和照片对过，别的块高是推的 */
static int rig_look(struct rig *r, int i, const char *at, uint32_t tag, int th, char *txt, size_t cap)
{
	enum { NMOVE = 16 };
	struct { int dx, dy; uint32_t n; } mv[NMOVE];
	size_t len;
	const uint8_t *px = at ? r->texb.p : (uint8_t *)r->b[i].p + r->sl[i].offset;
	const size_t pitch = at ? r->w * 4 : r->sl[i].rowPitch;
	uint32_t row[4096], want[4096], nmv = 0, bad = 0, blank = 0, layer = 0, s0 = 0, r0 = 0, y0 = 0, y1 = 0, best = 0, known, least;
	if (!at && (r->f & C_VMBUF))
		sync_buf(DMA_BUF_SYNC_START | DMA_BUF_SYNC_READ);
	else if (for_cpu(at ? &r->texb : &r->b[i]))
		return -1;
	for (uint32_t y = 0; y < r->h; y++) {
		memcpy(row, px + y * pitch, r->w * 4);
		for (uint32_t x = 0; x < r->w; x++)
			want[x] = x | y << 12 | tag << 24;
		for (uint32_t k = 0; (r->f & C_LOAD) && k < (r->f & C_PART ? 1u : TILE_RECTS); k++) {
			VkRect2D a = r->f & C_PART ? UI_PART : tile_rect(r->w, r->h, 1, k);
			if (y - (uint32_t)a.offset.y < a.extent.height)
				for (uint32_t x = 0; x < a.extent.width; x++)
					want[(uint32_t)a.offset.x + x] = (want[(uint32_t)a.offset.x + x] & 0xFFFFFF) | (tag + 1) << 24;
		}
		if (!memcmp(row, want, r->w * 4))
			continue;
		for (uint32_t x = 0; x < r->w; x++) {
			uint32_t p = row[x], vx = p & 4095, vy = p >> 12 & 4095, k = x / 32, j = 0;
			int dx = (int)vx - (int)x, dy = (int)vy - (int)y;
			if (p == want[x])
				continue;
			if (!bad++)
				y0 = y;
			y1 = y;
			if (((p ^ want[x]) >> 24) > 1 || vx >= r->w || vy >= r->h) { /* 别的帧、没画到 */
				blank++;
				continue;
			}
			if (!dx && !dy) {
				layer++;
				continue;
			}
			if (dy > 0 && dy % th == 0) {
				r0++;
				s0 += vx % 32 == x % 32 && vx / 32 == k / 3 * 3 + (k % 3 + 3 - (uint32_t)dy / 32 % 3) % 3;
			}
			while (j < nmv && (mv[j].dx != dx || mv[j].dy != dy))
				j++;
			if (j == nmv && nmv < NMOVE)
				mv[nmv].dx = dx, mv[nmv].dy = dy, mv[nmv++].n = 0;
			if (j < nmv)
				mv[j].n++;
		}
	}
	if (!at && (r->f & C_VMBUF))
		sync_buf(DMA_BUF_SYNC_END | DMA_BUF_SYNC_READ);
	if (!bad)
		return 0;
	for (uint32_t j = 1; j < nmv; j++)
		if (mv[j].n > mv[best].n)
			best = j;
	/* 八成对得上，并且至少有第一块（只重画一条的：那一条）的三分之一那么多：零星几个像素说明不了什么 */
	known = (bad - blank - layer) / 10 * 8;
	least = (r->f & C_PART ? UI_PART.extent.width * UI_PART.extent.height : r->w * ((uint32_t)th < r->h ? (uint32_t)th : r->h)) / 3;
	len = (size_t)snprintf(txt, cap, "%s%ssig=%s bad=%u rows=%u-%u", at ? "at=" : "", at ? at : "",
			       s0 >= known && s0 >= least ? "store0" : r0 >= known && r0 >= least ? "row0" : "other", bad, y0, y1);
	if (nmv)
		len += (size_t)snprintf(txt + len, cap - len, " move=%+d:%+d n=%u", mv[best].dx, mv[best].dy, mv[best].n);
	if (blank)
		len += (size_t)snprintf(txt + len, cap - len, " blank=%u", blank);
	if (layer)
		snprintf(txt + len, cap - len, " layer=%u", layer);
	return 1;
}

/* 连续提交时，轮到再用这张之前先抽几行看一眼，很快，不打乱节奏。真 = 肯定有不对的 */
static bool rig_peek(struct rig *r, int i, uint32_t tag)
{
	uint32_t row[4096];
	if (for_cpu(&r->b[i]))
		return false;
	for (uint32_t y = 0; y < r->h; y += 149) {
		memcpy(row, (uint8_t *)r->b[i].p + r->sl[i].offset + y * r->sl[i].rowPitch, r->w * 4);
		for (uint32_t x = 0; x < r->w; x++)
			if (row[x] != (x | y << 12 | tag << 24))
				return true;
	}
	return false;
}

/* 不是线性的那张（离屏的；没有离屏的就是画的这张本身）：另外提交一次抄出来看，不改这一格本来的命令 */
static int rig_look_tex(struct rig *r, uint32_t tag, int th, char *txt, size_t cap)
{
	if (begin(r->texcb))
		return -1;
	copy_out(r->texcb, r->f & C_TEX ? &r->tex : &r->im[0], r->texb.b, 0);
	if (run(r->texcb, NULL))
		return -1;
	return rig_look(r, 0, r->f & C_TEX ? "tex " : "ubwc ", tag, th, txt, cap);
}

/* ---- 驱动的说法（TU_DEBUG=rplog，每个渲染通道一行）---- */
static int log_in = -1, log_out = -1;
/* texels.h 另外要知道一张离屏图的说法：多大，附件是哪种 */
static uint32_t log_w, log_h;
static char log_lay;
/* 驱动的日志先收下来，挑出 rplog 的行 */
static void log_pipe(void)
{
	int p[2];
	if (!pipe2(p, O_NONBLOCK | O_CLOEXEC)) {
		log_in = p[0], log_out = fcntl(2, F_DUPFD_CLOEXEC, 3);
		dup2(p[1], 2);
	}
}
static void log_take(struct mxrun *m, uint32_t w, uint32_t h)
{
	static char t[65536];
	char fb[32], fb2[32], *l, *e;
	size_t n = 0;
	ssize_t k;
	if (log_in < 0)
		return;
	while (n < sizeof(t) - 1 && (k = read(log_in, t + n, sizeof(t) - 1 - n)) > 0)
		n += (size_t)k;
	t[n] = 0;
	snprintf(fb, sizeof(fb), " fb=%ux%u ", w, h);
	snprintf(fb2, sizeof(fb2), " fb=%ux%u ", log_w, log_h);
	for (l = t; *l; l = e) {
		char *p, mode[8];
		int a, b, c, d;
		e = strchr(l, '\n');
		e = e ? (*e = 0, e + 1) : l + strlen(l);
		if (!(p = strstr(l, "rp mode="))) {
			dprintf(log_out, "%s\n", l); /* 不是给我们的，照旧 */
			continue;
		}
		if (strstr(p, fb) && sscanf(p, "rp mode=%7s bins=%dx%d tile=%dx%d", mode, &a, &b, &c, &d) == 5) {
			bool gm = !strcmp(mode, "gmem");
			m->bw = gm ? a : -1, m->bh = gm ? b : 0, m->tw = c, m->th = d;
			if ((p = strstr(p, " att=")))
				sscanf(p, " att=%*dx%*d%c", &m->lay);
		} else if (log_w && strstr(p, fb2) && (p = strstr(p, " att="))) {
			sscanf(p, " att=%*dx%*d%c", &log_lay);
		}
	}
}

/* ---- 时间 ---- */
/* 到这个百分比就不再开新的一项。
   平常的格：还没有画错的也只到 T_CELLS，最后一格才画错时，后面「原样再跑、最可疑的修法、它的复查」这三样（T_FIRST）还来得及。
   已经有画错的：T_CELLS_BAD 就停，正在跑的到 T_CUT_BAD 也停掉；画错的那一格自己就慢的，再早点停，见 bad_pct。
   两格对照（old、full）最后 */
enum { T_CELLS = 60, T_CELLS_BAD = 45, T_CUT_BAD = 55, T_FIXES = 78, T_FULL = 90, T_FIRST = 92 };
static bool before_pct(int pct) { return now_ns() - mx->t0 < (int64_t)opt_matrix_ms * 10000 * pct; }
/* 第 i 项是平常的格，而且前面已经有画错的：最多到百分之几（不超过 most）；否则 0。
   那三样大约要画错的那一格的四倍时间：画错的一看到就停，修好的要画完，算两倍 */
static int bad_pct(int i, int most)
{
	int ms = -1;
	for (int k = 0; k < i && i < atomic_load(&mx->cells); k++)
		if (atomic_load(&mx->r[k].verdict) == V_CORRUPT && atomic_load(&mx->r[k].ms) > ms)
			ms = atomic_load(&mx->r[k].ms);
	if (ms < 0)
		return 0;
	ms = 88 - (int)((int64_t)ms * 400 / opt_matrix_ms);
	return ms < 1 ? 1 : ms < most ? ms : most;
}
static bool time_left(int i)
{
	const struct mxrun *m = &mx->r[i];
	int pct;
	if (m->cell >= CELL_OLD)
		return before_pct(T_FULL);
	if (i >= atomic_load(&mx->cells)) /* 没有 tu 的：原样再跑、复查 */
		return before_pct(!m->tu[0] || !strcmp(m->tu, fixes[0].tu) ? T_FIRST : T_FIXES);
	pct = bad_pct(i, T_CELLS_BAD);
	return before_pct(pct ? pct : T_CELLS);
}

static void give_up(struct mxrun *m, int ver, const char *fmt, int x)
{
	snprintf(m->txt, sizeof(m->txt), fmt, x);
	atomic_store(&m->verdict, ver);
	atomic_store(&m->st, 2);
}

/* ---- 干活的 ---- */
static void run_cell(struct mxrun *m)
{
	const unsigned f = cells[m->cell].f;
	struct rig r;
	int ver = V_FAILED, th = f & (C_UI | C_UBWC) ? 1440 : opt_h >= 2400 ? 1216 : (int)opt_h / 2, bad = 0, h, n = f & C_BURST ? MAXI * 3 : f & C_OTHER ? 1000 : f & C_PROOF ? 1 : 3, k;
	const int64_t t0 = now_ns();
	why[0] = 0;
	if (rig_up(&r, f, false)) {
		if (!strncmp(why, "reason=", 7))
			ver = V_SKIP;
		goto out;
	}
	for (int i = 0; i < r.n && !(f & C_UBWC); i++)
		if (rig_fill(&r, i, f & C_LOAD ? 0x40 : 0))
			goto out;
	if (f & C_OTHER) {
		int seen;
		while (!atomic_load(&mx->other) && !mx->otherr[0] && now_ns() - t0 < wait_ns() / 2)
			usleep(5000);
		if (!(seen = atomic_load(&mx->other))) {
			snprintf(why, sizeof(why), "reason=no_other %s", mx->otherr);
			ver = V_SKIP;
			goto out;
		}
	}
	for (k = 0; k < n && !bad; k++) {
		const int i = k % r.n;
		/* LOAD 每帧在上一帧的内容上接着画：底下一直是 0x40，几块是 0x41 */
		const uint32_t tag = f & C_LOAD ? 0x40 : 0x40 + (uint32_t)(k & 31) * 4;
		if (k >= r.n && (f & C_BURST)) {
			const uint32_t was = 0x40 + (uint32_t)(k - r.n) * 4;
			if ((h = rig_wait(&r, i, m)))
				goto stuck;
			if (rig_peek(&r, i, was)) { /* 已经画错了，不用画完：省下的时间给修法 */
				log_take(m, r.w, r.h);
				if (m->th > 0)
					th = m->th;
				if ((bad = rig_look(&r, i, NULL, was, th, why, sizeof(why))))
					break;
			}
		}
		if (rig_submit(&r, i, tag))
			goto out;
		if (f & C_BURST)
			continue;
		if ((h = rig_wait(&r, i, m)))
			goto stuck;
		if (f & C_PROOF) {
			uint32_t kept = 0;
			for_cpu(&r.b[0]);
			for (uint32_t y = 0; y < r.h; y += 8)
				for (uint32_t x = 0; x < r.w; x += 8)
					kept += *(uint32_t *)((uint8_t *)r.b[0].p + r.sl[0].offset + y * r.sl[0].rowPitch + x * 4) == 0x5A5A5A5Au;
			log_take(m, r.w, r.h);
			ver = kept > r.w * r.h / 64 / 10 * 9 ? V_CLEAN : V_SYSMEM;
			snprintf(why, sizeof(why), "store=%s", ver == V_CLEAN ? "skipped" : "written");
			goto out;
		}
		log_take(m, r.w, r.h);
		if (m->th > 0)
			th = m->th;
		bad = f & C_UBWC ? 0 : rig_look(&r, i, NULL, tag, th, why, sizeof(why));
		if (!bad && (f & (C_TEX | C_UBWC)))
			bad = rig_look_tex(&r, tag, th, why, sizeof(why));
		if ((f & C_OTHER) && now_ns() - t0 > (int64_t)opt_matrix_ms * 1000000 / 9)
			n = k + 1;
	}
	if ((f & C_BURST) && !bad) {
		for (int i = 0; i < r.n; i++)
			if ((h = rig_wait(&r, i, m)))
				goto stuck;
		log_take(m, r.w, r.h);
		if (m->th > 0)
			th = m->th;
		for (int i = 0; i < r.n && !bad; i++)
			bad = rig_look(&r, i, NULL, 0x40 + (uint32_t)(n - r.n + i) * 4, th, why, sizeof(why));
		if (!bad && (f & C_TEX))
			bad = rig_look_tex(&r, 0x40 + (uint32_t)(n - 1) * 4, th, why, sizeof(why));
	}
	if (bad < 0)
		goto out;
	ver = bad ? V_CORRUPT : m->bw < 0 ? V_SYSMEM : V_CLEAN;
	if (ver == V_CLEAN && m->bw * m->bh == 1) {
		ver = V_SKIP; /* 只有一块，说明不了第二块对不对 */
		snprintf(why, sizeof(why), "reason=one_bin");
	} else if (ver == V_CLEAN && (f & C_UBWC) && m->lay && m->lay != 'u') {
		ver = V_SKIP; /* 没压缩（比如选项里有 noubwc）：要测的没测到 */
		snprintf(why, sizeof(why), "reason=not_ubwc");
	} else {
		char t[24];
		if (f & C_OTHER)
			snprintf(t, sizeof(t), "/%d", atomic_load(&mx->other));
		snprintf(why + strlen(why), sizeof(why) - strlen(why), "%sframes=%d%s", bad ? " " : "", k, f & C_OTHER ? t : "");
	}
	goto out;
stuck:
	if (h > 0)
		ver = V_HANG, snprintf(why, sizeof(why), "wait_ms=%d", (int)(wait_ns() / 1000000));
out:
	log_take(m, r.w, r.h);
	if (!g.lost && ver != V_HANG) {
		vkDeviceWaitIdle(g.dev);
		rig_down(&r);
	}
	snprintf(m->txt, sizeof(m->txt), "%.120s%sms=%.0f", why, why[0] ? " " : "", ms_since(t0));
	atomic_store(&m->ms, (int)ms_since(t0));
	atomic_store(&m->verdict, ver);
	atomic_store(&m->st, 2);
	if (ver == V_HANG || g.lost)
		_exit(0); /* 这个进程不能再用了 */
}

static void quiet(void)
{
	int fd = open("/dev/null", O_WRONLY | O_CLOEXEC);
	prctl(PR_SET_PDEATHSIG, SIGKILL);
	out_fd = fd; /* 复用的那些步骤自己会打行 */
}

static int open_driver(const char *path) { return st_load(path) || st_instance() || st_device(); }

/* 强制分块（C_DEF 的不强制）；管那个寄存器的词由各格自己定，用户填的去掉，不然 full、old 这两格对照就不是对照了 */
static void mx_env(unsigned f)
{
	set_tu(f & C_DEF ? "" : "gmem", " gmem sysmem resolvecntl noresolvecntl resolvefull ");
}

static void worker(const char *path, int from, int to) __attribute__((noreturn));
static void worker(const char *path, int from, int to)
{
	char tu[300];
	quiet();
	mx_env(cells[mx->r[from].cell].f);
	snprintf(tu, sizeof(tu), "%s,rplog%s%s", getenv("TU_DEBUG"), mx->r[from].tu[0] ? "," : "", mx->r[from].tu);
	setenv("TU_DEBUG", tu, 1);
	if (strstr(tu, "unaligned_store"))
		setenv("TU_GMEM", "11534336", 0); /* 这个写法用另一种摆放，整屏只剩一块；少给点内存，还是两块 */
	log_pipe();
	if (open_driver(path)) {
		snprintf(mx->r[from].txt, sizeof(mx->r[from].txt), "at=device %.100s", why);
		atomic_store(&mx->r[from].verdict, V_FAILED);
		atomic_store(&mx->r[from].st, 2);
		_exit(0);
	}
	for (int i = from; i < to; i++) {
		if (!time_left(i)) {
			give_up(&mx->r[i], V_SKIP, "reason=time", 0);
			continue;
		}
		atomic_store(&mx->r[i].t0, now_ns());
		atomic_store(&mx->r[i].st, 1);
		run_cell(&mx->r[i]);
	}
	_exit(0);
}

/* 旁边另一个进程一直画，两边轮着用同一块 GPU。真实界面旁边总有别人：手机原厂的驱动（送显的合成）、客户机里别的进程 */
static void other_main(const char *path, bool twin, int ms) __attribute__((noreturn));
static void other_main(const char *path, bool twin, int ms)
{
	static struct rig a, b;
	const int64_t end = now_ns() + (int64_t)ms * 1000000;
	int n = 0;
	quiet();
	if (twin)
		mx_env(0);
	else
		unsetenv("TU_DEBUG");
	if (open_driver(path)) {
		snprintf(mx->otherr, sizeof(mx->otherr), "at=%s", g.inst ? "device" : gipa ? "instance" : "load");
		_exit(0);
	}
	if (rig_up(&a, C_BLEND, true) || rig_up(&b, C_MSAA, true)) {
		snprintf(mx->otherr, sizeof(mx->otherr), "%.60s", why);
		_exit(0);
	}
	while (!atomic_load(&mx->stop) && now_ns() < end) {
		struct rig *r = n & 1 ? &b : &a;
		if (rig_submit(r, 0, JUNK) || rig_wait(r, 0, NULL))
			_exit(0);
		atomic_store(&mx->other, ++n);
	}
	_exit(0);
}

/* ---- 管事的 ---- */
static int add_run(const char *name, unsigned cell, const char *tu)
{
	int k = atomic_load(&mx->n);
	struct mxrun *m = &mx->r[k];
	snprintf(m->name, sizeof(m->name), "%s", name);
	snprintf(m->tu, sizeof(m->tu), "%s", tu);
	m->cell = cell;
	atomic_store(&mx->n, k + 1);
	return k;
}

/* 跑 [i, to)，TU_DEBUG 相同的一段 */
static void run_range(const char *path, int i, int to)
{
	static int stuck;
	while (i < to) {
		const int first = i;
		int pct;
		pid_t w, o = -1;
		int64_t mark = now_ns();
		if (stuck >= 3 || !time_left(i)) {
			give_up(&mx->r[i++], V_SKIP, stuck >= 3 ? "reason=too_many_hangs" : "reason=time", 0);
			continue;
		}
		if (cells[mx->r[i].cell].f & C_OTHER) {
			atomic_store(&mx->other, 0), atomic_store(&mx->stop, 0);
			mx->otherr[0] = 0;
			if (!(o = fork()))
				other_main(cells[mx->r[i].cell].f & C_TWIN ? path : opt_other, cells[mx->r[i].cell].f & C_TWIN, opt_matrix_ms);
		}
		if (!(w = fork()))
			worker(path, i, to);
		if (w < 0) {
			give_up(&mx->r[i++], V_FAILED, "err=fork errno=%d", errno);
			continue;
		}
		for (;;) {
			int s = 0;
			const bool dead = waitpid(w, &s, WNOHANG) == w;
			while (i < to && atomic_load(&mx->r[i].st) == 2)
				i++, mark = now_ns();
			if (dead) {
				if (i < to && (WIFSIGNALED(s) || i == first || atomic_load(&mx->r[i].st) == 1))
					give_up(&mx->r[i++], V_CRASH, "signal=%d", WIFSIGNALED(s) ? WTERMSIG(s) : 0), stuck++;
				else if (i < to || atomic_load(&mx->r[i - 1].verdict) == V_HANG)
					stuck++; /* 等不到、设备丢了：它记好那一格自己退的 */
				break;
			}
			if (i < to && atomic_load(&mx->r[i].t0) > mark)
				mark = atomic_load(&mx->r[i].t0);
			if (i < to && now_ns() - mark > wait_ns() * 2) {
				/* 提交自己有时限，走到这里是卡在别处。可能杀不掉（卡在内核里），不等它 */
				kill(w, SIGKILL);
				give_up(&mx->r[i++], V_HANG, "wait_ms=%d", (int)(wait_ns() * 2 / 1000000));
				stuck++;
				break;
			}
			if (i < to && (pct = bad_pct(i, T_CUT_BAD)) && !before_pct(pct)) {
				kill(w, SIGKILL);
				for (int k = 0; k < 25 && waitpid(w, NULL, WNOHANG) != w; k++)
					usleep(2000);
				if (atomic_load(&mx->r[i].st) != 2)
					give_up(&mx->r[i], V_SKIP, "reason=time", 0); /* 慢，不算卡死 */
				i++;
				break;
			}
			usleep(2000);
		}
		if (o > 0) {
			/* 让它画完手上的自己走，不行再杀 */
			atomic_store(&mx->stop, 1);
			for (int k = 0; k < 50 && waitpid(o, NULL, WNOHANG) != o; k++) {
				usleep(2000);
				if (k == 48)
					kill(o, SIGKILL);
			}
		}
	}
}

/* 跑 [i, to)，TU_DEBUG 不一样的分开跑 */
static void run_cells(const char *path, int i, int to)
{
	for (int j; i < to; i = j) {
		const struct mxrun *m = &mx->r[i];
		for (j = i + 1; j < to && !strcmp(mx->r[j].tu, m->tu) && !((cells[mx->r[j].cell].f ^ cells[m->cell].f) & C_DEF);)
			j++;
		run_range(path, i, j);
	}
}

/* 拿哪一格试修法：越小越合适。mixed 一次多了很多样；default 是连着提交的 ui，ui 自己也画错就用 ui */
static int complexity(unsigned cell)
{
	return cells[cell].f & (C_VMBUF | C_OTHER) ? 3 : cell == CELL_MIXED ? 2 : cells[cell].f & C_DEF ? 1 : 0;
}

static void mx_main(const char *path, int go) __attribute__((noreturn));
static void mx_main(const char *path, int go)
{
	int n, bad = -1;
	char c;
	ssize_t r;
	prctl(PR_SET_PDEATHSIG, SIGKILL);
	do
		r = read(go, &c, 1);
	while (r < 0 && errno == EINTR);
	if (r != 1)
		_exit(0);
	mx->t0 = now_ns();
	for (unsigned i = 0; i < CELL_OLD; i++)
		if (!(cells[i].f & C_VMBUF) || opt_vmbuf)
			add_run(cells[i].name, i, cells[i].tu);
	n = atomic_load(&mx->n);
	atomic_store(&mx->cells, n);
	if (opt_vmbuf)
		give_up(&mx->r[n - 1], V_SKIP, "reason=vm", 0); /* 客户机里没有原厂驱动；宿主自己就在旁边合成 */
	run_cells(path, 0, n - 2);
	run_range(path, n - 2, n - 1);
	if (!opt_vmbuf)
		run_range(path, n - 1, n);
	/* 拿最简单的一格试修法，一样简单的用第一个 */
	for (int i = 0; i < n; i++)
		if (atomic_load(&mx->r[i].verdict) == V_CORRUPT && (bad < 0 || complexity(mx->r[i].cell) < complexity(mx->r[bad].cell)))
			bad = i;
	if (bad >= 0) {
		const unsigned cell = mx->r[bad].cell;
		bool cured = false;
		int k = add_run("again", cell, "");
		run_range(path, k, k + 1);
		for (size_t i = 0; i < ARRAY(fixes); i++) {
			char nm[24];
			snprintf(nm, sizeof(nm), "fix.%s", fixes[i].name);
			k = add_run(nm, cell, fixes[i].tu);
			if (cured) {
				give_up(&mx->r[k], V_SKIP, "reason=cured", 0);
				continue;
			}
			run_range(path, k, k + 1);
			if (fixes[i].sticky && atomic_load(&mx->r[k].verdict) == V_CLEAN) {
				/* 不带它再跑一次：也好了 = 就是这个寄存器里留着别人的值，现在已经改掉了。那样后面的修法怎么试都是好的，
				   说明不了什么，不再试 */
				int j = atomic_load(&mx->n);
				struct mxrun *m = &mx->r[j];
				memset(m, 0, sizeof(*m)); /* 不加进 n，不打出来 */
				m->cell = cell;
				run_range(path, j, j + 1);
				mx->r[k].after = atomic_load(&m->verdict);
				cured = mx->r[k].after == V_CLEAN;
				memset(m, 0, sizeof(*m));
			}
		}
	}
	for (unsigned c = CELL_OLD; c < CELLS; c++) {
		n = add_run(cells[c].name, c, cells[c].tu);
		run_range(path, n, n + 1);
	}
	atomic_store(&mx->done, 1);
	_exit(0);
}

static void mx_fork(const char *path)
{
	int a[2];
	mx = mmap(NULL, sizeof(*mx), PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
	if (mx == MAP_FAILED || pipe2(a, O_CLOEXEC))
		return;
	mxp.pid = fork();
	if (!mxp.pid) {
		close(a[1]);
		mx_main(path, a[0]);
	}
	close(a[0]);
	mxp.go = a[1];
}

/* 一串名字，a/b/c；超过 cap 就少写几个，结尾 +还剩几个 */
struct names { const char *v[CELLS]; int n; };
static size_t put_names(char *b, size_t cap, const struct names *l)
{
	size_t n = 0, all = 0;
	for (int i = 0; i < l->n; i++)
		all += strlen(l->v[i]) + (i ? 1 : 0);
	b[0] = 0;
	for (int i = 0; i < l->n; i++) {
		const size_t more = strlen(l->v[i]) + (i ? 1 : 0);
		if (all >= cap && n + more + 4 >= cap)
			return n + (size_t)snprintf(b + n, cap - n, "%s+%d", n ? "/" : "", l->n - i);
		n += (size_t)snprintf(b + n, cap - n, "%s%s", i ? "/" : "", l->v[i]);
	}
	return n;
}
static void add_name(struct names *l, const char *s)
{
	if (l->n < (int)ARRAY(l->v))
		l->v[l->n++] = s;
}

/* 往 b（写了 n 个字符）后面接几串名单，一共不超过 max 个字符：地方不够先截最长的。alt[i]：不写名单，写这个词；都没有就不写这一串 */
static void put_lists(char *b, size_t n, size_t max, int lists, const char *const *key, const struct names *l, const char *const *alt)
{
	size_t cap[8] = { 0 };
	int room = (int)max - (int)n;
	for (int i = 0; i < lists; i++) {
		char t[300];
		if (!l[i].n && !alt[i])
			continue;
		cap[i] = (alt[i] ? strlen(alt[i]) : put_names(t, sizeof(t), &l[i])) + 1;
		room -= (int)strlen(key[i]) + 2;
	}
	for (;;) {
		int sum = 0, most = 0;
		for (int i = 0; i < lists; i++) {
			sum += cap[i] ? (int)cap[i] - 1 : 0;
			if (cap[i] > cap[most])
				most = i;
		}
		if (sum <= room || cap[most] <= 6)
			break;
		cap[most]--;
	}
	for (int i = 0; i < lists; i++)
		if (cap[i]) {
			n += (size_t)sprintf(b + n, " %s=", key[i]);
			if (alt[i])
				n += (size_t)sprintf(b + n, "%s", alt[i]);
			else
				n += put_names(b + n, cap[i], &l[i]);
		}
}

static int st_matrix(void)
{
	/* 结论里的几串名单：画错的格、没跑成的格、没轮到的格、有用的修法、没试成的修法 */
	enum { BAD, ERR, LEFT, FIX, UNTRIED, LISTS };
	static const char *const key[LISTS] = { "bad", "err", "left", "fix", "untried" };
	struct names l[LISTS] = { 0 };
	int64_t end;
	int shown = 0, ran = 0, clean_n = 0, sys = 0, again = 0, proof = 0, bt = 0, bh = 0;
	uint32_t tried = 0, seen = 0; /* 有了结果的修法、格（按表里的号） */
	const char *full = NULL, *old = NULL, *def = NULL, *sig = NULL, *info;
	char b[200];
	const char *alt[LISTS];
	size_t n;
	if (!opt_gmem || mxp.pid < 0) {
		report(S_MATRIX, "SKIP", "reason=%s", opt_gmem && opt_matrix_ms ? "no_fork" : "not_asked");
		return 0;
	}
	if (g.drv.driverID != VK_DRIVER_ID_MESA_TURNIP) {
		report(S_MATRIX, "SKIP", "reason=not_turnip");
		return 0;
	}
	(void)!write(mxp.go, "g", 1);
	end = now_ns() + (int64_t)opt_matrix_ms * 1000000;
	for (bool last = false; !last;) {
		last = atomic_load(&mx->done) || now_ns() > end;
		for (; shown < atomic_load(&mx->n); shown++) {
			struct mxrun *m = &mx->r[shown];
			const bool isfix = !strncmp(m->name, "fix.", 4);
			char nm[32], bi[40] = "", c[48] = "";
			const char *sg;
			int v;
			/* 改寄存器的修法要等复查的结果：下一项出来了才算完 */
			if (atomic_load(&m->st) != 2 || (isfix && shown + 1 == atomic_load(&mx->n) && !atomic_load(&mx->done))) {
				if (!last)
					break;
				if (atomic_load(&m->st) != 2)
					give_up(m, atomic_load(&m->st) && now_ns() - atomic_load(&m->t0) > wait_ns() * 2 ? V_HANG : V_SKIP, "reason=time", 0);
			}
			v = atomic_load(&m->verdict);
			snprintf(nm, sizeof(nm), "tiles.%s", m->name);
			if (m->bw > 0) {
				int k = snprintf(bi, sizeof(bi), "bins=%dx%d ", m->bw, m->bh);
				/* 每块多大：base 的写，和它不一样的也写 */
				if (m->cell && (m->tw != bt || m->th != bh))
					snprintf(bi + k, sizeof(bi) - (size_t)k, "tile=%dx%d ", m->tw, m->th);
				if (m->cell == 1 && !bt)
					bt = m->tw, bh = m->th;
			}
			if (isfix || !strcmp(m->name, "again"))
				snprintf(c, sizeof(c), "cell=%s ", cells[m->cell].name);
			if (m->after)
				snprintf(c + strlen(c), sizeof(c) - strlen(c), "after=%s ", verdicts[m->after]);
			say(nm, v == V_CLEAN ? "PASS" : "SKIP", "info=%s %s%s%s", verdicts[v], c, bi, m->txt);
			sg = v != V_CORRUPT ? NULL : strstr(m->txt, "sig=store0") ? "store0" : strstr(m->txt, "sig=row0") ? "row0" : NULL;
			if (!strcmp(m->name, "again")) {
				again = v;
				continue;
			}
			if (isfix) {
				for (size_t i = 0; i < ARRAY(fixes); i++)
					if (v != V_SKIP && !strcmp(fixes[i].name, m->name + 4)) {
						tried |= 1u << i;
						if (v == V_CLEAN)
							add_name(&l[FIX], fixes[i].name);
					}
				continue;
			}
			if (v == V_SKIP) {
				if (strstr(m->txt, "reason=vm"))
					seen |= 1u << m->cell; /* 本来就不该跑 */
				continue;
			}
			seen |= 1u << m->cell;
			if (m->cell >= CELL_OLD) {
				*(m->cell == CELL_FULL ? &full : &old) = sg ? sg : verdicts[v];
				continue;
			}
			if (cells[m->cell].f & C_DEF) {
				def = verdicts[v];
				if (v == V_SYSMEM)
					continue; /* 驱动自己不挑分块，不算错（多片的 A8xx 默认就是这样） */
			}
			ran++;
			clean_n += v == V_CLEAN;
			if (m->cell == 0)
				proof = v;
			sys |= v == V_SYSMEM && m->cell <= 1; /* 最简单的两格都没走分块 */
			if (v == V_CORRUPT) {
				if (!sig)
					sig = sg; /* 第一个画错的格的说法为准：块高是 96 的倍数时（四倍采样）store0 和 row0 是同一个样子 */
				add_name(&l[BAD], cells[m->cell].name);
			} else if (v == V_HANG || v == V_CRASH || v == V_FAILED || (v == V_SYSMEM && !sys)) {
				add_name(&l[ERR], cells[m->cell].name);
			}
		}
		if (!last)
			usleep(5000);
	}
	matrix_used_ms = (int)ms_since(end - (int64_t)opt_matrix_ms * 1000000);
	kill(mxp.pid, SIGKILL); /* 它的孩子跟着死 */
	waitpid(mxp.pid, NULL, WNOHANG);
	/* 没结果的按表数，不按打出来的行数：管事的可能还没排到就到点了 */
	for (size_t i = 0; i < CELLS; i++)
		if (!(seen >> i & 1) && (!(cells[i].f & C_VMBUF) || opt_vmbuf))
			add_name(&l[LEFT], cells[i].name);
	for (size_t i = 0; i < ARRAY(fixes) && l[BAD].n && tried; i++) /* 一个都没试：下面写 fix=untested */
		if (!(tried >> i & 1))
			add_name(&l[UNTRIED], fixes[i].name);
	/* 有一格没跑就不说 clean */
	info = l[BAD].n ? "corrupt" : sys ? "no_gmem" : l[ERR].n ? "failed" : l[LEFT].n ? "partial" : "clean";
	n = (size_t)snprintf(b, sizeof(b), "info=%s mode=%s ok=%d/%d ms=%.0f", info, sys ? "sysmem" : proof == V_CLEAN ? "gmem" : "unknown", clean_n, ran,
			     ms_since(end - (int64_t)opt_matrix_ms * 1000000));
	if (def)
		n += (size_t)snprintf(b + n, sizeof(b) - n, " def=%s", def);
	if (old)
		n += (size_t)snprintf(b + n, sizeof(b) - n, " old=%s", old);
	if (full)
		n += (size_t)snprintf(b + n, sizeof(b) - n, " full=%s", full);
	if (l[BAD].n)
		n += (size_t)snprintf(b + n, sizeof(b) - n, " again=%s%s%s", verdicts[again], sig ? " sig=" : "", sig ? sig : "");
	/* 一行不能超过 199 字节 */
	for (int i = 0; i < LISTS; i++)
		alt[i] = i == FIX && l[BAD].n && !l[FIX].n ? tried ? "none" : "untested" : NULL;
	put_lists(b, n, 199 - strlen("GPU tiles.matrix SKIP "), LISTS, key, l, alt);
	report(S_MATRIX, !strcmp(info, "clean") ? "PASS" : "SKIP", "%s", b);
	return 0;
}
