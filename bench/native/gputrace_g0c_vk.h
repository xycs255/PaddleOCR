/*
 * gputrace_g0c_vk.h - G0C 的 Vulkan 场景（离屏，无 swapchain；60 帧 sync + 60 帧 pipe；每帧 22 次 draw）。只被 gputrace_g0c.h 包含。
 * 设备建在被追踪的工作线程里（建设备本身的 kgsl 调用算 setup）；实例由协调线程的枚举留下（K.inst / K.pd）。
 * 与计划的差别（交接文档里写明）：静态索引缓冲 / 单位方块顶点放在主机可见内存（不再单独 device-local + 暂存上传）；
 * 图集 / 照片只上传暂存缓冲大小（1 MB）的前几行，其余清零（图像本身仍是全尺寸，BO 大小不变）。
 */
#ifndef GPUTRACE_G0C_VK_H
#define GPUTRACE_G0C_VK_H

#define VS_HB_S 0u                       /* 暂存：1 MB（每帧槽 128 KB 的字形上传区另用 S + 0x100000 之前的区域，见 VS_GLYPH_OFF） */
#define VS_HB_VB (1u << 20)              /* 3 x 64 KB 动态顶点环 */
#define VS_HB_STAT (VS_HB_VB + 3u * 65536u) /* 静态：单位方块 @0（64 B），索引 @256（7200 B） */
#define VS_HB_RB (VS_HB_STAT + 16384u)   /* 读回 4x4 RGBA = 64 B */
#define VS_HB_SIZE (VS_HB_RB + 4096u)
#define VS_GLYPH_OFF(s) ((uint32_t)(s) * 0x20000u + 0x80000u) /* 每槽 128 KB 的字形暂存，从 512 KB 起（前 512 KB 留给 setup 的图集 / 照片填充） */

struct g0c_vks {
	VkImage T[3], P[3], L, Ia, Ip, Ig;
	VkDeviceMemory Tm[3], Pm[3], Lm, Iam, Ipm, Igm, HBm;
	VkImageView Tv[3], Lv, Iav, Ipv, Igv;
	VkFramebuffer Tfb[3], Lfb;
	AHardwareBuffer *Pa[3];
	int nP;
	VkRenderPass rpT, rpL;
	VkSampler smp;
	VkDescriptorSetLayout dsl;
	VkDescriptorPool dpool;
	VkDescriptorSet ds[4];
	VkPipelineLayout pl;
	VkPipeline pipe[3];
	VkShaderModule sm[5];
	VkBuffer HB;
	uint8_t *hb;
	VkCommandPool cp;
	VkCommandBuffer cb[4];
	VkFence fence[4];
	VkSemaphore sem[3];
	int sem_ok, fdq[3], sem_export_fail;
};
static struct g0c_vks VS;

static int vk_mem_find(uint32_t bits, VkMemoryPropertyFlags want)
{
	uint32_t i;
	for (i = 0; i < K.mp.memoryTypeCount; i++)
		if ((bits & (1u << i)) && (K.mp.memoryTypes[i].propertyFlags & want) == want)
			return (int)i;
	return -1;
}

static void vk_fail(struct gt_g0c_api *a, const char *nm, int r)
{
	char b[40];
	if (a->reason[0])
		return;
	snprintf(b, sizeof(b), "vk_%.14s_%d", nm, r);
	set_str(a->reason, sizeof(a->reason), b);
}
#define VKR(call, nm) \
	do { \
		VkResult r_ = (call); \
		if (r_ != VK_SUCCESS) { \
			vk_fail(a, nm, (int)r_); \
			goto out; \
		} \
	} while (0)

/* 创建 image + dedicated 设备内存 + view（view 可为 NULL） */
static VkResult vk_mkimg(uint32_t w, uint32_t h, VkFormat f, VkImageUsageFlags u, VkImage *im, VkDeviceMemory *mem, VkImageView *view)
{
	VkImageCreateInfo ci;
	VkMemoryRequirements mr;
	VkMemoryAllocateInfo mi;
	VkMemoryDedicatedAllocateInfo di;
	VkResult r;
	int mt;
	memset(&ci, 0, sizeof(ci));
	ci.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
	ci.imageType = VK_IMAGE_TYPE_2D;
	ci.format = f;
	ci.extent.width = w;
	ci.extent.height = h;
	ci.extent.depth = 1;
	ci.mipLevels = ci.arrayLayers = 1;
	ci.samples = VK_SAMPLE_COUNT_1_BIT;
	ci.tiling = VK_IMAGE_TILING_OPTIMAL;
	ci.usage = u;
	ci.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
	r = K.vkCreateImage(K.dev, &ci, NULL, im);
	if (r != VK_SUCCESS)
		return r;
	K.vkGetImageMemoryRequirements(K.dev, *im, &mr);
	mt = vk_mem_find(mr.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
	if (mt < 0)
		mt = vk_mem_find(mr.memoryTypeBits, 0);
	if (mt < 0)
		return VK_ERROR_OUT_OF_DEVICE_MEMORY;
	memset(&di, 0, sizeof(di));
	di.sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO;
	di.image = *im;
	memset(&mi, 0, sizeof(mi));
	mi.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
	mi.pNext = &di;
	mi.allocationSize = mr.size;
	mi.memoryTypeIndex = (uint32_t)mt;
	r = K.vkAllocateMemory(K.dev, &mi, NULL, mem);
	if (r != VK_SUCCESS)
		return r;
	r = K.vkBindImageMemory(K.dev, *im, *mem, 0);
	if (r != VK_SUCCESS)
		return r;
	if (view) {
		VkImageViewCreateInfo vi;
		memset(&vi, 0, sizeof(vi));
		vi.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO;
		vi.image = *im;
		vi.viewType = VK_IMAGE_VIEW_TYPE_2D;
		vi.format = f;
		vi.subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
		vi.subresourceRange.levelCount = vi.subresourceRange.layerCount = 1;
		r = K.vkCreateImageView(K.dev, &vi, NULL, view);
	}
	return r;
}

static void vk_bar(VkCommandBuffer cb, VkImage im, VkImageLayout o, VkImageLayout n, VkPipelineStageFlags ss, VkPipelineStageFlags ds, VkAccessFlags sa, VkAccessFlags da, uint32_t sq, uint32_t dq)
{
	VkImageMemoryBarrier b;
	memset(&b, 0, sizeof(b));
	b.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
	b.srcAccessMask = sa;
	b.dstAccessMask = da;
	b.oldLayout = o;
	b.newLayout = n;
	b.srcQueueFamilyIndex = sq;
	b.dstQueueFamilyIndex = dq;
	b.image = im;
	b.subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
	b.subresourceRange.levelCount = b.subresourceRange.layerCount = 1;
	K.vkCmdPipelineBarrier(cb, ss, ds, 0, 0, NULL, 0, NULL, 1, &b);
}
#define VKB(cb, im, o, n, ss, ds, sa, da) vk_bar(cb, im, o, n, ss, ds, sa, da, VK_QUEUE_FAMILY_IGNORED, VK_QUEUE_FAMILY_IGNORED)

static VkRenderPass vk_mkrp(VkImageLayout fin, VkResult *r)
{
	VkAttachmentDescription ad;
	VkAttachmentReference ar;
	VkSubpassDescription sp;
	VkSubpassDependency dp[2];
	VkRenderPassCreateInfo ci;
	VkRenderPass rp = VK_NULL_HANDLE;
	memset(&ad, 0, sizeof(ad));
	ad.format = VK_FORMAT_R8G8B8A8_UNORM;
	ad.samples = VK_SAMPLE_COUNT_1_BIT;
	ad.loadOp = VK_ATTACHMENT_LOAD_OP_CLEAR;
	ad.storeOp = VK_ATTACHMENT_STORE_OP_STORE;
	ad.stencilLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE;
	ad.stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE;
	ad.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
	ad.finalLayout = fin;
	ar.attachment = 0;
	ar.layout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
	memset(&sp, 0, sizeof(sp));
	sp.pipelineBindPoint = VK_PIPELINE_BIND_POINT_GRAPHICS;
	sp.colorAttachmentCount = 1;
	sp.pColorAttachments = &ar;
	memset(dp, 0, sizeof(dp));
	dp[0].srcSubpass = VK_SUBPASS_EXTERNAL;
	dp[0].dstSubpass = 0;
	dp[0].srcStageMask = VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT | VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
	dp[0].dstStageMask = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
	dp[0].dstAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;
	dp[1].srcSubpass = 0;
	dp[1].dstSubpass = VK_SUBPASS_EXTERNAL;
	dp[1].srcStageMask = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
	dp[1].dstStageMask = VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT;
	dp[1].srcAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;
	dp[1].dstAccessMask = VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_TRANSFER_READ_BIT;
	memset(&ci, 0, sizeof(ci));
	ci.sType = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO;
	ci.attachmentCount = 1;
	ci.pAttachments = &ad;
	ci.subpassCount = 1;
	ci.pSubpasses = &sp;
	ci.dependencyCount = 2;
	ci.pDependencies = dp;
	*r = K.vkCreateRenderPass(K.dev, &ci, NULL, &rp);
	return rp;
}

static VkResult vk_mkpipe(struct g0c_vks *v, int idx, VkShaderModule vs, VkShaderModule fs, VkPrimitiveTopology topo)
{
	VkPipelineShaderStageCreateInfo st[2];
	VkVertexInputBindingDescription vb;
	VkVertexInputAttributeDescription va[2];
	VkPipelineVertexInputStateCreateInfo vi;
	VkPipelineInputAssemblyStateCreateInfo ia;
	VkPipelineViewportStateCreateInfo vp;
	VkPipelineRasterizationStateCreateInfo rs;
	VkPipelineMultisampleStateCreateInfo ms;
	VkPipelineColorBlendAttachmentState ba;
	VkPipelineColorBlendStateCreateInfo cb;
	VkDynamicState dyn[2] = { VK_DYNAMIC_STATE_VIEWPORT, VK_DYNAMIC_STATE_SCISSOR };
	VkPipelineDynamicStateCreateInfo ds;
	VkGraphicsPipelineCreateInfo gi;
	memset(st, 0, sizeof(st));
	st[0].sType = st[1].sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
	st[0].stage = VK_SHADER_STAGE_VERTEX_BIT;
	st[0].module = vs;
	st[0].pName = "main";
	st[1].stage = VK_SHADER_STAGE_FRAGMENT_BIT;
	st[1].module = fs;
	st[1].pName = "main";
	vb.binding = 0;
	vb.stride = 16;
	vb.inputRate = VK_VERTEX_INPUT_RATE_VERTEX;
	va[0].location = 0;
	va[0].binding = 0;
	va[0].format = VK_FORMAT_R32G32_SFLOAT;
	va[0].offset = 0;
	va[1].location = 1;
	va[1].binding = 0;
	va[1].format = VK_FORMAT_R32G32_SFLOAT;
	va[1].offset = 8;
	memset(&vi, 0, sizeof(vi));
	vi.sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO;
	vi.vertexBindingDescriptionCount = 1;
	vi.pVertexBindingDescriptions = &vb;
	vi.vertexAttributeDescriptionCount = 2;
	vi.pVertexAttributeDescriptions = va;
	memset(&ia, 0, sizeof(ia));
	ia.sType = VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO;
	ia.topology = topo;
	memset(&vp, 0, sizeof(vp));
	vp.sType = VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO;
	vp.viewportCount = vp.scissorCount = 1;
	memset(&rs, 0, sizeof(rs));
	rs.sType = VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO;
	rs.polygonMode = VK_POLYGON_MODE_FILL;
	rs.cullMode = VK_CULL_MODE_NONE;
	rs.frontFace = VK_FRONT_FACE_COUNTER_CLOCKWISE;
	rs.lineWidth = 1.0f;
	memset(&ms, 0, sizeof(ms));
	ms.sType = VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO;
	ms.rasterizationSamples = VK_SAMPLE_COUNT_1_BIT;
	memset(&ba, 0, sizeof(ba));
	ba.blendEnable = VK_TRUE;
	ba.srcColorBlendFactor = VK_BLEND_FACTOR_SRC_ALPHA;
	ba.dstColorBlendFactor = VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA;
	ba.colorBlendOp = VK_BLEND_OP_ADD;
	ba.srcAlphaBlendFactor = VK_BLEND_FACTOR_ONE;
	ba.dstAlphaBlendFactor = VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA;
	ba.alphaBlendOp = VK_BLEND_OP_ADD;
	ba.colorWriteMask = 0xf;
	memset(&cb, 0, sizeof(cb));
	cb.sType = VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO;
	cb.attachmentCount = 1;
	cb.pAttachments = &ba;
	memset(&ds, 0, sizeof(ds));
	ds.sType = VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO;
	ds.dynamicStateCount = 2;
	ds.pDynamicStates = dyn;
	memset(&gi, 0, sizeof(gi));
	gi.sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO;
	gi.stageCount = 2;
	gi.pStages = st;
	gi.pVertexInputState = &vi;
	gi.pInputAssemblyState = &ia;
	gi.pViewportState = &vp;
	gi.pRasterizationState = &rs;
	gi.pMultisampleState = &ms;
	gi.pColorBlendState = &cb;
	gi.pDynamicState = &ds;
	gi.layout = v->pl;
	gi.renderPass = v->rpT;
	return K.vkCreateGraphicsPipelines(K.dev, VK_NULL_HANDLE, 1, &gi, NULL, &v->pipe[idx]);
}

struct vk_pc {
	float rect[4], tint[4], p2[4];
};
static void vk_dq(struct g0c_vks *v, VkCommandBuffer cb, const struct g0c_qd *q, struct gt_g0c_api *a)
{
	struct vk_pc pc;
	VkDeviceSize off = VS_HB_STAT;
	int pi = q->kind == 1 ? 1 : 0;
	static const int SETOF[4] = { 1, 0, 0, 3 };
	memcpy(pc.rect, q->r, sizeof(pc.rect));
	memcpy(pc.tint, q->tint, sizeof(pc.tint));
	if (pi == 0) {
		memcpy(pc.p2, q->uv, sizeof(pc.p2));
		K.vkCmdBindDescriptorSets(cb, VK_PIPELINE_BIND_POINT_GRAPHICS, v->pl, 0, 1, &v->ds[SETOF[q->img]], 0, NULL);
	} else {
		pc.p2[0] = q->rad;
		pc.p2[1] = pc.p2[2] = pc.p2[3] = 0;
	}
	K.vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_GRAPHICS, v->pipe[pi]);
	K.vkCmdBindVertexBuffers(cb, 0, 1, &v->HB, &off);
	K.vkCmdPushConstants(cb, v->pl, VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT, 0, sizeof(pc), &pc);
	K.vkCmdDraw(cb, 4, 1, 0, 0);
	a->draws++;
}

static void vk_pass_begin(struct g0c_vks *v, VkCommandBuffer cb, VkRenderPass rp, VkFramebuffer fb, uint32_t w, uint32_t h, const float *clr)
{
	VkRenderPassBeginInfo bi;
	VkClearValue cv;
	VkViewport vp;
	VkRect2D sc;
	(void)v;
	memset(&cv, 0, sizeof(cv));
	memcpy(cv.color.float32, clr, 16);
	memset(&bi, 0, sizeof(bi));
	bi.sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO;
	bi.renderPass = rp;
	bi.framebuffer = fb;
	bi.renderArea.extent.width = w;
	bi.renderArea.extent.height = h;
	bi.clearValueCount = 1;
	bi.pClearValues = &cv;
	K.vkCmdBeginRenderPass(cb, &bi, VK_SUBPASS_CONTENTS_INLINE);
	vp.x = vp.y = 0;
	vp.width = (float)w;
	vp.height = (float)h;
	vp.minDepth = 0;
	vp.maxDepth = 1;
	sc.offset.x = sc.offset.y = 0;
	sc.extent.width = w;
	sc.extent.height = h;
	K.vkCmdSetViewport(cb, 0, 1, &vp);
	K.vkCmdSetScissor(cb, 0, 1, &sc);
}

/* 记录并提交一帧；返回 VkResult */
static VkResult vk_frame(struct g0c_vks *v, int i, struct gt_g0c_api *a, int *fd_out)
{
	int s = i % 3, k, n;
	VkCommandBuffer cb = v->cb[s];
	VkCommandBufferBeginInfo bi;
	struct g0c_qd q[16];
	float bg[4], zero[4] = { 0, 0, 0, 0 };
	VkSubmitInfo si;
	VkResult r;
	uint8_t *gs = v->hb + VS_GLYPH_OFF(s);
	VkBufferImageCopy rg[2];
	uint32_t nrg = 1;
	VkDeviceSize off;
	struct vk_pc pc;
	*fd_out = -1;
	K.vkResetCommandBuffer(cb, 0);
	memset(&bi, 0, sizeof(bi));
	bi.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
	bi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
	r = K.vkBeginCommandBuffer(cb, &bi);
	if (r != VK_SUCCESS)
		return r;
	/* 1 字形上传 */
	g0c_fill(gs, 256 * 64, (uint32_t)i + 1u);
	memset(rg, 0, sizeof(rg));
	rg[0].bufferOffset = VS_GLYPH_OFF(s);
	rg[0].imageSubresource.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
	rg[0].imageSubresource.layerCount = 1;
	rg[0].imageOffset.x = (i * 256) % 1024;
	rg[0].imageOffset.y = ((i / 4) * 64) % 1024;
	rg[0].imageExtent.width = 256;
	rg[0].imageExtent.height = 64;
	rg[0].imageExtent.depth = 1;
	if (i % 10 == 0) {
		g0c_fill(gs + 16384, 512 * 128, (uint32_t)i + 77u);
		rg[1] = rg[0];
		rg[1].bufferOffset = VS_GLYPH_OFF(s) + 16384;
		rg[1].imageOffset.x = 0;
		rg[1].imageOffset.y = 512;
		rg[1].imageExtent.width = 512;
		rg[1].imageExtent.height = 128;
		nrg = 2;
	}
	VKB(cb, v->Ig, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0,
	    VK_ACCESS_TRANSFER_WRITE_BIT);
	K.vkCmdCopyBufferToImage(cb, v->HB, v->Ig, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, nrg, rg);
	VKB(cb, v->Ig, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
	    VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
	a->uploads += (int)nrg;
	/* 2 layer pass */
	vk_pass_begin(v, cb, v->rpL, v->Lfb, G0C_LW, G0C_LH, zero);
	n = g0c_layer_draws(i, q);
	for (k = 0; k < n; k++)
		vk_dq(v, cb, &q[k], a);
	K.vkCmdEndRenderPass(cb);
	/* 3 主 pass */
	g0c_bg(i, bg);
	vk_pass_begin(v, cb, v->rpT, v->Tfb[s], G0C_W, G0C_H, bg);
	n = g0c_main_draws(i, 0, q);
	for (k = 0; k < n; k++)
		vk_dq(v, cb, &q[k], a);
	g0c_text_verts(i, (float *)(void *)(v->hb + VS_HB_VB + (uint32_t)s * 65536u));
	off = VS_HB_VB + (VkDeviceSize)s * 65536u;
	memset(&pc, 0, sizeof(pc));
	pc.tint[0] = pc.tint[1] = pc.tint[2] = 1.0f;
	pc.tint[3] = 0.9f;
	K.vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_GRAPHICS, v->pipe[2]);
	K.vkCmdBindDescriptorSets(cb, VK_PIPELINE_BIND_POINT_GRAPHICS, v->pl, 0, 1, &v->ds[2], 0, NULL);
	K.vkCmdBindVertexBuffers(cb, 0, 1, &v->HB, &off);
	K.vkCmdBindIndexBuffer(cb, v->HB, VS_HB_STAT + 256u, VK_INDEX_TYPE_UINT16);
	K.vkCmdPushConstants(cb, v->pl, VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT, 0, sizeof(pc), &pc);
	K.vkCmdDrawIndexed(cb, G0C_NCH * 6, 1, 0, 0, 0);
	a->draws++;
	n = g0c_main_draws(i, 1, q);
	for (k = 0; k < n; k++)
		vk_dq(v, cb, &q[k], a);
	K.vkCmdEndRenderPass(cb);
	/* 4 拷贝到 swapchain 代理 */
	if (v->nP) {
		VkImageCopy ic;
		VKB(cb, v->P[s], VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, VK_ACCESS_TRANSFER_WRITE_BIT);
		memset(&ic, 0, sizeof(ic));
		ic.srcSubresource.aspectMask = ic.dstSubresource.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
		ic.srcSubresource.layerCount = ic.dstSubresource.layerCount = 1;
		ic.extent.width = G0C_W;
		ic.extent.height = G0C_H;
		ic.extent.depth = 1;
		K.vkCmdCopyImage(cb, v->T[s], VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, v->P[s], VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &ic);
		if (K.e_foreign)
			vk_bar(cb, v->P[s], VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
			       VK_ACCESS_TRANSFER_WRITE_BIT, 0, K.qf, VK_QUEUE_FAMILY_FOREIGN_EXT);
	}
	r = K.vkEndCommandBuffer(cb);
	if (r != VK_SUCCESS)
		return r;
	memset(&si, 0, sizeof(si));
	si.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
	si.commandBufferCount = 1;
	si.pCommandBuffers = &cb;
	if (v->sem_ok) {
		si.signalSemaphoreCount = 1;
		si.pSignalSemaphores = &v->sem[s];
	}
	r = K.vkQueueSubmit(K.q, 1, &si, v->fence[s]);
	if (r != VK_SUCCESS)
		return r;
	if (v->sem_ok) {
		VkSemaphoreGetFdInfoKHR gi;
		int fd = -1;
		memset(&gi, 0, sizeof(gi));
		gi.sType = VK_STRUCTURE_TYPE_SEMAPHORE_GET_FD_INFO_KHR;
		gi.semaphore = v->sem[s];
		gi.handleType = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT;
		if (K.vkGetSemaphoreFdKHR(K.dev, &gi, &fd) == VK_SUCCESS)
			*fd_out = fd;
		else {
			/* 导出失败：这个二进制信号量一直处于已 signal 状态，没人 wait；同一个信号量 3 帧后再 signal 是非法用法，可能挂 / 丢设备。
			 * 从下一帧起不再用信号量（sem_ok=0），并记下 export=fail */
			v->sem_ok = 0;
			v->sem_export_fail++;
		}
	}
	return VK_SUCCESS;
}

static int vk_wait_fence(struct g0c_vks *v, int s)
{
	VkResult r = K.vkWaitForFences(K.dev, 1, &v->fence[s], VK_TRUE, 2000000000ULL);
	if (r == VK_SUCCESS)
		K.vkResetFences(K.dev, 1, &v->fence[s]);
	return r == VK_SUCCESS;
}

/* 读 T[(frames-1)%3] 的 (8,8) 起 4x4，像素 (10,10) 应是状态栏色 */
static int vk_check_px(struct g0c_vks *v, int frames_done, struct gt_g0c_api *a)
{
	int last = (frames_done > 0 ? frames_done - 1 : 0) % 3;
	VkCommandBuffer cb = v->cb[3];
	VkCommandBufferBeginInfo bi;
	VkBufferImageCopy bc;
	VkMemoryBarrier mb;
	VkSubmitInfo si;
	uint8_t px[4];
	K.vkQueueWaitIdle(K.q);
	memset(&bi, 0, sizeof(bi));
	bi.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
	bi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
	K.vkResetCommandBuffer(cb, 0);
	if (K.vkBeginCommandBuffer(cb, &bi) != VK_SUCCESS)
		return 0;
	memset(&bc, 0, sizeof(bc));
	bc.bufferOffset = VS_HB_RB;
	bc.imageSubresource.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
	bc.imageSubresource.layerCount = 1;
	bc.imageOffset.x = bc.imageOffset.y = 8;
	bc.imageExtent.width = bc.imageExtent.height = 4;
	bc.imageExtent.depth = 1;
	memset(v->hb + VS_HB_RB, 0xAA, 64);
	K.vkCmdCopyImageToBuffer(cb, v->T[last], VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, v->HB, 1, &bc);
	memset(&mb, 0, sizeof(mb));
	mb.sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER;
	mb.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
	mb.dstAccessMask = VK_ACCESS_HOST_READ_BIT;
	K.vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT, 0, 1, &mb, 0, NULL, 0, NULL);
	if (K.vkEndCommandBuffer(cb) != VK_SUCCESS)
		return 0;
	memset(&si, 0, sizeof(si));
	si.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
	si.commandBufferCount = 1;
	si.pCommandBuffers = &cb;
	if (K.vkQueueSubmit(K.q, 1, &si, v->fence[3]) != VK_SUCCESS)
		return 0;
	if (K.vkWaitForFences(K.dev, 1, &v->fence[3], VK_TRUE, 2000000000ULL) != VK_SUCCESS)
		return 0;
	K.vkResetFences(K.dev, 1, &v->fence[3]);
	memcpy(px, v->hb + VS_HB_RB + (2u * 4u + 2u) * 4u, 4);
	a->csum = fnv(a->csum ? a->csum : 2166136261u, px, 4);
	return g0c_px_ok(px);
}

static void vk_teardown_scene(struct g0c_vks *v)
{
	int k;
	if (!K.dev)
		return;
	K.vkDeviceWaitIdle(K.dev);
	for (k = 0; k < 3; k++) {
		if (v->fdq[k] > 0)
			close(v->fdq[k]);
		v->fdq[k] = -1;
		if (v->sem[k])
			K.vkDestroySemaphore(K.dev, v->sem[k], NULL);
		if (v->pipe[k])
			K.vkDestroyPipeline(K.dev, v->pipe[k], NULL);
		if (v->Tfb[k])
			K.vkDestroyFramebuffer(K.dev, v->Tfb[k], NULL);
		if (v->Tv[k])
			K.vkDestroyImageView(K.dev, v->Tv[k], NULL);
		if (v->T[k])
			K.vkDestroyImage(K.dev, v->T[k], NULL);
		if (v->Tm[k])
			K.vkFreeMemory(K.dev, v->Tm[k], NULL);
		if (v->P[k])
			K.vkDestroyImage(K.dev, v->P[k], NULL);
		if (v->Pm[k])
			K.vkFreeMemory(K.dev, v->Pm[k], NULL);
		if (v->Pa[k] && G.AHardwareBuffer_release)
			G.AHardwareBuffer_release(v->Pa[k]);
	}
	for (k = 0; k < 4; k++)
		if (v->fence[k])
			K.vkDestroyFence(K.dev, v->fence[k], NULL);
	if (v->cp)
		K.vkDestroyCommandPool(K.dev, v->cp, NULL);
	if (v->dpool)
		K.vkDestroyDescriptorPool(K.dev, v->dpool, NULL);
	if (v->dsl)
		K.vkDestroyDescriptorSetLayout(K.dev, v->dsl, NULL);
	if (v->pl)
		K.vkDestroyPipelineLayout(K.dev, v->pl, NULL);
	for (k = 0; k < 5; k++)
		if (v->sm[k])
			K.vkDestroyShaderModule(K.dev, v->sm[k], NULL);
	if (v->smp)
		K.vkDestroySampler(K.dev, v->smp, NULL);
	if (v->Lfb)
		K.vkDestroyFramebuffer(K.dev, v->Lfb, NULL);
	if (v->rpT)
		K.vkDestroyRenderPass(K.dev, v->rpT, NULL);
	if (v->rpL)
		K.vkDestroyRenderPass(K.dev, v->rpL, NULL);
	if (v->Lv)
		K.vkDestroyImageView(K.dev, v->Lv, NULL);
	if (v->Iav)
		K.vkDestroyImageView(K.dev, v->Iav, NULL);
	if (v->Ipv)
		K.vkDestroyImageView(K.dev, v->Ipv, NULL);
	if (v->Igv)
		K.vkDestroyImageView(K.dev, v->Igv, NULL);
	if (v->L)
		K.vkDestroyImage(K.dev, v->L, NULL);
	if (v->Ia)
		K.vkDestroyImage(K.dev, v->Ia, NULL);
	if (v->Ip)
		K.vkDestroyImage(K.dev, v->Ip, NULL);
	if (v->Ig)
		K.vkDestroyImage(K.dev, v->Ig, NULL);
	if (v->Lm)
		K.vkFreeMemory(K.dev, v->Lm, NULL);
	if (v->Iam)
		K.vkFreeMemory(K.dev, v->Iam, NULL);
	if (v->Ipm)
		K.vkFreeMemory(K.dev, v->Ipm, NULL);
	if (v->Igm)
		K.vkFreeMemory(K.dev, v->Igm, NULL);
	if (v->hb && v->HBm)
		K.vkUnmapMemory(K.dev, v->HBm);
	if (v->HB)
		K.vkDestroyBuffer(K.dev, v->HB, NULL);
	if (v->HBm)
		K.vkFreeMemory(K.dev, v->HBm, NULL);
	memset(v, 0, sizeof(*v));
}

/* 可导入 AHB 的图像 + 内存（P 代理 / ahb.import 共用）。ret: 0 ok，否则 VkResult 或 -1000 ext_format / -1001 无 AHB。
 * 成功时 *ahb 持有一块新 AHB（调用方释放），*im / *mem 已绑定。 */
static int vk_import_ahb(AHardwareBuffer **ahb, VkImage *im, VkDeviceMemory *mem, VkImageUsageFlags usage, VkAndroidHardwareBufferPropertiesANDROID *pr_out,
			 VkAndroidHardwareBufferFormatPropertiesANDROID *fp_out)
{
	AHardwareBuffer_Desc d;
	VkAndroidHardwareBufferFormatPropertiesANDROID fp;
	VkAndroidHardwareBufferPropertiesANDROID pr;
	VkExternalMemoryImageCreateInfo ei;
	VkImageCreateInfo ci;
	VkMemoryRequirements mr;
	VkMemoryAllocateInfo mi;
	VkImportAndroidHardwareBufferInfoANDROID imp;
	VkMemoryDedicatedAllocateInfo di;
	VkResult r;
	uint32_t bits;
	int mt;
	memset(&d, 0, sizeof(d));
	d.width = G0C_W;
	d.height = G0C_H;
	d.layers = 1;
	d.format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM;
	d.usage = AHARDWAREBUFFER_USAGE_GPU_FRAMEBUFFER | AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE | AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY;
	if (G.AHardwareBuffer_allocate(&d, ahb) != 0 || !*ahb) {
		*ahb = NULL;
		return -1001;
	}
	memset(&fp, 0, sizeof(fp));
	fp.sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_FORMAT_PROPERTIES_ANDROID;
	memset(&pr, 0, sizeof(pr));
	pr.sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_PROPERTIES_ANDROID;
	pr.pNext = &fp;
	r = K.vkGetAndroidHardwareBufferPropertiesANDROID(K.dev, *ahb, &pr);
	if (pr_out)
		*pr_out = pr;
	if (fp_out)
		*fp_out = fp;
	if (r != VK_SUCCESS)
		return (int)r;
	if (fp.format == VK_FORMAT_UNDEFINED)
		return -1000;
	memset(&ei, 0, sizeof(ei));
	ei.sType = VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO;
	ei.handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID;
	memset(&ci, 0, sizeof(ci));
	ci.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
	ci.pNext = &ei;
	ci.imageType = VK_IMAGE_TYPE_2D;
	ci.format = fp.format;
	ci.extent.width = G0C_W;
	ci.extent.height = G0C_H;
	ci.extent.depth = 1;
	ci.mipLevels = ci.arrayLayers = 1;
	ci.samples = VK_SAMPLE_COUNT_1_BIT;
	ci.tiling = VK_IMAGE_TILING_OPTIMAL;
	ci.usage = usage;
	ci.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
	r = K.vkCreateImage(K.dev, &ci, NULL, im);
	if (r != VK_SUCCESS)
		return (int)r;
	K.vkGetImageMemoryRequirements(K.dev, *im, &mr);
	bits = pr.memoryTypeBits & mr.memoryTypeBits;
	mt = vk_mem_find(bits, 0);
	if (mt < 0)
		return (int)VK_ERROR_OUT_OF_DEVICE_MEMORY;
	memset(&di, 0, sizeof(di));
	di.sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO;
	di.image = *im;
	memset(&imp, 0, sizeof(imp));
	imp.sType = VK_STRUCTURE_TYPE_IMPORT_ANDROID_HARDWARE_BUFFER_INFO_ANDROID;
	imp.pNext = &di;
	imp.buffer = *ahb;
	memset(&mi, 0, sizeof(mi));
	mi.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
	mi.pNext = &imp;
	mi.allocationSize = pr.allocationSize;
	mi.memoryTypeIndex = (uint32_t)mt;
	r = K.vkAllocateMemory(K.dev, &mi, NULL, mem);
	if (r != VK_SUCCESS)
		return (int)r;
	r = K.vkBindImageMemory(K.dev, *im, *mem, 0);
	return (int)r;
}

/* P1：AHB 导入 / 导出可行性。设备还活着；不在任何 API 阶段里（BO 统计不计，ring 里计一个 vk_ahb 阶段）。只写 INFO 行 */
static void g0c_vk_ahb_phase(struct g0c_vks *v)
{
	AHardwareBuffer *ahb = NULL, *ahb2 = NULL;
	VkImage im = VK_NULL_HANDLE, im2 = VK_NULL_HANDLE;
	VkDeviceMemory mem = VK_NULL_HANDLE, mem2 = VK_NULL_HANDLE;
	VkAndroidHardwareBufferPropertiesANDROID pr;
	VkAndroidHardwareBufferFormatPropertiesANDROID fp;
	int rc, clear_rc = -1, bind_rc = 0;
	char imp[24] = "na", cl[24] = "na", props[24] = "na";
	memset(&pr, 0, sizeof(pr));
	memset(&fp, 0, sizeof(fp));
	if (!K.e_ahb || !K.vkGetAndroidHardwareBufferPropertiesANDROID || !G.have_ahb || !K.dev) {
		gt_q(1, "SKIP", "vk.ahb.import", "reason=%s", !K.e_ahb ? "no_ahb_ext" : (!G.have_ahb ? "no_ahb_lib" : "no_dev"));
		gt_q(1, "SKIP", "vk.ahb.export", "reason=%s", !K.e_ahb ? "no_ahb_ext" : (!G.have_ahb ? "no_ahb_lib" : "no_dev"));
		return;
	}
	gt_phase_set(PH_VK_AHB);
	rc = vk_import_ahb(&ahb, &im, &mem, VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT, &pr, &fp);
	if (rc == -1001) {
		snprintf(props, sizeof(props), "alloc_fail");
	} else if (rc == -1000) {
		snprintf(props, sizeof(props), "ok");
		snprintf(imp, sizeof(imp), "skip_extfmt");
	} else {
		snprintf(props, sizeof(props), pr.allocationSize ? "ok" : "%d", rc);
		snprintf(imp, sizeof(imp), rc == 0 ? "ok" : "%d", rc);
		bind_rc = rc;
		if (rc == 0) { /* 清屏提交 + 等待 */
			VkCommandBuffer cb = v->cb[3];
			VkCommandBufferBeginInfo bi;
			VkClearColorValue cc;
			VkImageSubresourceRange rg;
			VkSubmitInfo si;
			memset(&bi, 0, sizeof(bi));
			bi.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
			bi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
			memset(&cc, 0, sizeof(cc));
			cc.float32[1] = 1.0f;
			cc.float32[3] = 1.0f;
			memset(&rg, 0, sizeof(rg));
			rg.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
			rg.levelCount = rg.layerCount = 1;
			K.vkResetCommandBuffer(cb, 0);
			if (K.vkBeginCommandBuffer(cb, &bi) == VK_SUCCESS) {
				VKB(cb, im, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, VK_ACCESS_TRANSFER_WRITE_BIT);
				K.vkCmdClearColorImage(cb, im, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, &cc, 1, &rg);
				if (K.vkEndCommandBuffer(cb) == VK_SUCCESS) {
					memset(&si, 0, sizeof(si));
					si.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
					si.commandBufferCount = 1;
					si.pCommandBuffers = &cb;
					clear_rc = (int)K.vkQueueSubmit(K.q, 1, &si, v->fence[3]);
					if (clear_rc == 0) {
						clear_rc = K.vkWaitForFences(K.dev, 1, &v->fence[3], VK_TRUE, 2000000000ULL) == VK_SUCCESS ? 0 : -2;
						K.vkResetFences(K.dev, 1, &v->fence[3]);
					}
				}
			}
			snprintf(cl, sizeof(cl), clear_rc == 0 ? "ok" : "%d", clear_rc);
		}
	}
	gt_q(1, "INFO", "vk.ahb.import", "props=%s alloc_mb=%.1f memtype_bits=0x%x vkformat=%d ext_format=0x%llx feat=0x%x import=%s bind=%s clear=%s err=%d", props,
	     (double)pr.allocationSize / 1048576.0, pr.memoryTypeBits, (int)fp.format, (unsigned long long)fp.externalFormat, fp.formatFeatures, imp, bind_rc == 0 && rc == 0 ? "ok" : "na", cl,
	     rc > 0 ? rc : 0);
	if (im)
		K.vkDestroyImage(K.dev, im, NULL);
	if (mem)
		K.vkFreeMemory(K.dev, mem, NULL);
	if (ahb)
		G.AHardwareBuffer_release(ahb);
	/* 导出：dedicated + VkExportMemoryAllocateInfo(AHB) -> vkGetMemoryAndroidHardwareBufferANDROID */
	if (!K.vkGetMemoryAndroidHardwareBufferANDROID) {
		gt_q(1, "SKIP", "vk.ahb.export", "reason=no_fn");
	} else {
		VkExternalMemoryImageCreateInfo ei;
		VkImageCreateInfo ci;
		VkMemoryRequirements mr;
		VkExportMemoryAllocateInfo ex;
		VkMemoryDedicatedAllocateInfo di;
		VkMemoryAllocateInfo mi;
		VkMemoryGetAndroidHardwareBufferInfoANDROID gi;
		VkResult r;
		char al[16] = "na", ge[16] = "na", de[16] = "na";
		AHardwareBuffer_Desc dd;
		int err = 0, mt;
		memset(&dd, 0, sizeof(dd));
		memset(&ei, 0, sizeof(ei));
		ei.sType = VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO;
		ei.handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID;
		memset(&ci, 0, sizeof(ci));
		ci.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
		ci.pNext = &ei;
		ci.imageType = VK_IMAGE_TYPE_2D;
		ci.format = VK_FORMAT_R8G8B8A8_UNORM;
		ci.extent.width = G0C_W;
		ci.extent.height = G0C_H;
		ci.extent.depth = 1;
		ci.mipLevels = ci.arrayLayers = 1;
		ci.samples = VK_SAMPLE_COUNT_1_BIT;
		ci.tiling = VK_IMAGE_TILING_OPTIMAL;
		ci.usage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
		ci.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
		r = K.vkCreateImage(K.dev, &ci, NULL, &im2);
		if (r == VK_SUCCESS) {
			K.vkGetImageMemoryRequirements(K.dev, im2, &mr);
			mt = vk_mem_find(mr.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
			if (mt < 0)
				mt = vk_mem_find(mr.memoryTypeBits, 0);
			memset(&di, 0, sizeof(di));
			di.sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO;
			di.image = im2;
			memset(&ex, 0, sizeof(ex));
			ex.sType = VK_STRUCTURE_TYPE_EXPORT_MEMORY_ALLOCATE_INFO;
			ex.pNext = &di;
			ex.handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID;
			memset(&mi, 0, sizeof(mi));
			mi.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
			mi.pNext = &ex;
			mi.allocationSize = mr.size;
			mi.memoryTypeIndex = mt < 0 ? 0u : (uint32_t)mt;
			r = mt < 0 ? VK_ERROR_OUT_OF_DEVICE_MEMORY : K.vkAllocateMemory(K.dev, &mi, NULL, &mem2);
		}
		if (r == VK_SUCCESS) {
			snprintf(al, sizeof(al), "ok");
			K.vkBindImageMemory(K.dev, im2, mem2, 0);
			memset(&gi, 0, sizeof(gi));
			gi.sType = VK_STRUCTURE_TYPE_MEMORY_GET_ANDROID_HARDWARE_BUFFER_INFO_ANDROID;
			gi.memory = mem2;
			r = K.vkGetMemoryAndroidHardwareBufferANDROID(K.dev, &gi, &ahb2);
			if (r == VK_SUCCESS && ahb2) {
				snprintf(ge, sizeof(ge), "ok");
				G.AHardwareBuffer_describe(ahb2, &dd);
				snprintf(de, sizeof(de), "ok");
			} else {
				err = (int)r;
				snprintf(ge, sizeof(ge), "%d", err);
			}
		} else {
			err = (int)r;
			snprintf(al, sizeof(al), "%d", err);
		}
		gt_q(1, "INFO", "vk.ahb.export", "alloc=%s get=%s describe=%s w=%u h=%u err=%d", al, ge, de, dd.width, dd.height, err);
		if (ahb2)
			G.AHardwareBuffer_release(ahb2);
		if (im2)
			K.vkDestroyImage(K.dev, im2, NULL);
		if (mem2)
			K.vkFreeMemory(K.dev, mem2, NULL);
	}
	gt_phase_set(PH_SETUP);
}

static void g0c_run_vk(void)
{
	struct gt_g0c_api *a = &g_g0c.api[1];
	struct g0c_vks *v = &VS;
	uint64_t t0 = nowns(), t_run0, dl = t0 + g0c_dl_vk;
	int set, i, k, ok_all = 1, bad_px = 0, dev_made = 0;
	const char *kmiss = NULL;
	a->ran = 1;
	gt_gc_api_begin(1);
	gt_phase_set(PH_G0C_VK_SETUP);
	gt_frame_begin(1, 2, 0);
	for (k = 0; k < 3; k++)
		v->fdq[k] = -1;
	set_str(a->ver, sizeof(a->ver), K.name[0] ? K.name : "na");
	set_str(a->vkapi, sizeof(a->vkapi), K.vkapi[0] ? K.vkapi : "na");
	set_str(a->devext, sizeof(a->devext), K.devext);
	if (!K.ready || !K.inst || !K.pd) {
		char b[40];
		snprintf(b, sizeof(b), "vk_%s", K.err[0] ? K.err : "no_dev");
		set_str(a->reason, sizeof(a->reason), b);
		goto out;
	}
	if (K.dev_api < VK_API_VERSION_1_1 || K.inst_ver < VK_API_VERSION_1_1) {
		set_str(a->reason, sizeof(a->reason), "vk_api_lt_1_1");
		goto out;
	}
	/* 设备 */
	{
		VkDeviceQueueCreateInfo qi;
		VkDeviceCreateInfo di;
		float prio = 1.0f;
		const char *en[12];
		uint32_t ne = 0;
		VkResult r;
		if (K.e_extmem)
			en[ne++] = "VK_KHR_external_memory";
		if (K.e_memfd)
			en[ne++] = "VK_KHR_external_memory_fd";
		if (K.e_dma)
			en[ne++] = "VK_EXT_external_memory_dma_buf";
		if (K.e_ahb) {
			if (K.e_ycbcr && K.dev_api < VK_API_VERSION_1_1)
				en[ne++] = "VK_KHR_sampler_ycbcr_conversion";
			if (K.e_foreign)
				en[ne++] = "VK_EXT_queue_family_foreign";
			en[ne++] = "VK_ANDROID_external_memory_android_hardware_buffer";
		} else if (K.e_foreign) {
			en[ne++] = "VK_EXT_queue_family_foreign";
		}
		if (K.e_extsem)
			en[ne++] = "VK_KHR_external_semaphore";
		if (K.e_semfd)
			en[ne++] = "VK_KHR_external_semaphore_fd";
		if (K.e_extfence)
			en[ne++] = "VK_KHR_external_fence";
		if (K.e_fencefd)
			en[ne++] = "VK_KHR_external_fence_fd";
		memset(&qi, 0, sizeof(qi));
		qi.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
		qi.queueFamilyIndex = K.qf;
		qi.queueCount = 1;
		qi.pQueuePriorities = &prio;
		memset(&di, 0, sizeof(di));
		di.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
		di.queueCreateInfoCount = 1;
		di.pQueueCreateInfos = &qi;
		di.enabledExtensionCount = ne;
		di.ppEnabledExtensionNames = en;
		r = K.vkCreateDevice(K.pd, &di, NULL, &K.dev);
		if (r != VK_SUCCESS) {
			K.dev = VK_NULL_HANDLE;
			vk_fail(a, "CreateDevice", (int)r);
			goto out;
		}
		dev_made = 1;
	}
	{
		KD_LIST(KLOAD_D_)
	}
	if (kmiss) {
		char b[40];
		snprintf(b, sizeof(b), "vk_no_%.20s", kmiss);
		set_str(a->reason, sizeof(a->reason), b);
		goto out;
	}
	K.vkGetSemaphoreFdKHR = K.e_semfd ? (PFN_vkGetSemaphoreFdKHR)K.vkGetDeviceProcAddr(K.dev, "vkGetSemaphoreFdKHR") : NULL;
	K.vkGetAndroidHardwareBufferPropertiesANDROID =
		K.e_ahb ? (PFN_vkGetAndroidHardwareBufferPropertiesANDROID)K.vkGetDeviceProcAddr(K.dev, "vkGetAndroidHardwareBufferPropertiesANDROID") : NULL;
	K.vkGetMemoryAndroidHardwareBufferANDROID = K.e_ahb ? (PFN_vkGetMemoryAndroidHardwareBufferANDROID)K.vkGetDeviceProcAddr(K.dev, "vkGetMemoryAndroidHardwareBufferANDROID") : NULL;
	K.vkGetDeviceQueue(K.dev, K.qf, 0, &K.q);
	/* 命令池 / 缓冲 / 栅栏 / 信号量 */
	{
		VkCommandPoolCreateInfo pi;
		VkCommandBufferAllocateInfo ci;
		VkFenceCreateInfo fi;
		memset(&pi, 0, sizeof(pi));
		pi.sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO;
		pi.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
		pi.queueFamilyIndex = K.qf;
		VKR(K.vkCreateCommandPool(K.dev, &pi, NULL, &v->cp), "CreateCmdPool");
		memset(&ci, 0, sizeof(ci));
		ci.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
		ci.commandPool = v->cp;
		ci.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
		ci.commandBufferCount = 4;
		VKR(K.vkAllocateCommandBuffers(K.dev, &ci, v->cb), "AllocCmdBufs");
		memset(&fi, 0, sizeof(fi));
		fi.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
		for (k = 0; k < 4; k++)
			VKR(K.vkCreateFence(K.dev, &fi, NULL, &v->fence[k]), "CreateFence");
		if (K.e_semfd && K.vkGetSemaphoreFdKHR) {
			VkExportSemaphoreCreateInfo ex;
			VkSemaphoreCreateInfo sc;
			int okk = 1;
			memset(&ex, 0, sizeof(ex));
			ex.sType = VK_STRUCTURE_TYPE_EXPORT_SEMAPHORE_CREATE_INFO;
			ex.handleTypes = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT;
			memset(&sc, 0, sizeof(sc));
			sc.sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO;
			sc.pNext = &ex;
			for (k = 0; k < 3 && okk; k++)
				if (K.vkCreateSemaphore(K.dev, &sc, NULL, &v->sem[k]) != VK_SUCCESS) {
					v->sem[k] = VK_NULL_HANDLE;
					okk = 0;
				}
			if (!okk) {
				for (k = 0; k < 3; k++)
					if (v->sem[k]) {
						K.vkDestroySemaphore(K.dev, v->sem[k], NULL);
						v->sem[k] = VK_NULL_HANDLE;
					}
			}
			v->sem_ok = okk;
		}
	}
	/* 缓冲：一块主机可见 + 一致 + 持久映射 */
	{
		VkBufferCreateInfo bi;
		VkMemoryRequirements mr;
		VkMemoryAllocateInfo mi;
		int mt;
		void *mp = NULL;
		memset(&bi, 0, sizeof(bi));
		bi.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
		bi.size = VS_HB_SIZE;
		bi.usage = VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT | VK_BUFFER_USAGE_VERTEX_BUFFER_BIT | VK_BUFFER_USAGE_INDEX_BUFFER_BIT;
		VKR(K.vkCreateBuffer(K.dev, &bi, NULL, &v->HB), "CreateBuffer");
		K.vkGetBufferMemoryRequirements(K.dev, v->HB, &mr);
		mt = vk_mem_find(mr.memoryTypeBits, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
		if (mt < 0) {
			set_str(a->reason, sizeof(a->reason), "vk_no_host_mem");
			goto out;
		}
		memset(&mi, 0, sizeof(mi));
		mi.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
		mi.allocationSize = mr.size;
		mi.memoryTypeIndex = (uint32_t)mt;
		VKR(K.vkAllocateMemory(K.dev, &mi, NULL, &v->HBm), "AllocMemory");
		VKR(K.vkBindBufferMemory(K.dev, v->HB, v->HBm, 0), "BindBuffer");
		VKR(K.vkMapMemory(K.dev, v->HBm, 0, VK_WHOLE_SIZE, 0, &mp), "MapMemory");
		v->hb = (uint8_t *)mp;
		memset(v->hb, 0, VS_HB_SIZE);
		g0c_fill(v->hb + VS_HB_S, 1u << 19, 5);
		{
			static const float QV[16] = { 0, 0, 0, 0, 1, 0, 1, 0, 0, 1, 0, 1, 1, 1, 1, 1 };
			memcpy(v->hb + VS_HB_STAT, QV, sizeof(QV));
			g0c_text_idx((uint16_t *)(void *)(v->hb + VS_HB_STAT + 256));
		}
		for (k = 0; k < 8; k++) /* 图集左上 8x8 白块（暂存里前 8 行的前 8 个像素） */
			memset(v->hb + (size_t)k * 2048u * 4u, 0xff, 32);
	}
	/* 图像 */
	{
		VkResult r;
		for (k = 0; k < 3; k++) {
			r = vk_mkimg(G0C_W, G0C_H, VK_FORMAT_R8G8B8A8_UNORM,
				     VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT, &v->T[k], &v->Tm[k], &v->Tv[k]);
			VKR(r, "CreateTarget");
		}
		VKR(vk_mkimg(G0C_LW, G0C_LH, VK_FORMAT_R8G8B8A8_UNORM, VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT, &v->L, &v->Lm, &v->Lv), "CreateLayer");
		VKR(vk_mkimg(2048, 2048, VK_FORMAT_R8G8B8A8_UNORM, VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT, &v->Ia, &v->Iam, &v->Iav), "CreateAtlas");
		VKR(vk_mkimg(1080, 540, VK_FORMAT_R8G8B8A8_UNORM, VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT, &v->Ip, &v->Ipm, &v->Ipv), "CreatePhoto");
		VKR(vk_mkimg(1024, 1024, VK_FORMAT_R8_UNORM, VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT, &v->Ig, &v->Igm, &v->Igv), "CreateGlyph");
	}
	/* swapchain 代理 P[3]（有 AHB 扩展才做） */
	set_str(a->proxy, sizeof(a->proxy), "na");
	if (K.e_ahb && K.vkGetAndroidHardwareBufferPropertiesANDROID && G.have_ahb) {
		int rc = 0, np = 0;
		for (k = 0; k < 3 && rc == 0; k++) {
			rc = vk_import_ahb(&v->Pa[k], &v->P[k], &v->Pm[k], VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT, NULL, NULL);
			if (rc == 0)
				np++;
		}
		if (rc == 0) {
			v->nP = 3;
			set_str(a->proxy, sizeof(a->proxy), "ok");
		} else { /* 清掉半成品，继续无代理 */
			char b[16];
			for (k = 0; k < 3; k++) {
				if (v->P[k])
					K.vkDestroyImage(K.dev, v->P[k], NULL);
				if (v->Pm[k])
					K.vkFreeMemory(K.dev, v->Pm[k], NULL);
				if (v->Pa[k])
					G.AHardwareBuffer_release(v->Pa[k]);
				v->P[k] = VK_NULL_HANDLE;
				v->Pm[k] = VK_NULL_HANDLE;
				v->Pa[k] = NULL;
			}
			if (rc == -1000)
				set_str(a->proxy, sizeof(a->proxy), "ext_format");
			else if (rc == -1001)
				set_str(a->proxy, sizeof(a->proxy), "alloc_fail");
			else {
				snprintf(b, sizeof(b), "err_%d", rc);
				set_str(a->proxy, sizeof(a->proxy), b);
			}
			v->nP = 0;
		}
		(void)np;
	}
	/* 渲染通道 / 帧缓冲 */
	{
		VkResult r;
		VkFramebufferCreateInfo fi;
		v->rpT = vk_mkrp(VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, &r);
		VKR(r, "CreateRenderPass");
		v->rpL = vk_mkrp(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, &r);
		VKR(r, "CreateRenderPass");
		memset(&fi, 0, sizeof(fi));
		fi.sType = VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO;
		fi.renderPass = v->rpT;
		fi.attachmentCount = 1;
		fi.width = G0C_W;
		fi.height = G0C_H;
		fi.layers = 1;
		for (k = 0; k < 3; k++) {
			fi.pAttachments = &v->Tv[k];
			VKR(K.vkCreateFramebuffer(K.dev, &fi, NULL, &v->Tfb[k]), "CreateFramebuf");
		}
		fi.renderPass = v->rpL;
		fi.pAttachments = &v->Lv;
		fi.width = G0C_LW;
		fi.height = G0C_LH;
		VKR(K.vkCreateFramebuffer(K.dev, &fi, NULL, &v->Lfb), "CreateFramebuf");
	}
	/* 采样器 / 描述符 / 管线 */
	{
		VkSamplerCreateInfo sci;
		VkDescriptorSetLayoutBinding lb;
		VkDescriptorSetLayoutCreateInfo lci;
		VkDescriptorPoolSize ps;
		VkDescriptorPoolCreateInfo pci;
		VkDescriptorSetAllocateInfo dai;
		VkDescriptorSetLayout ls[4];
		VkPushConstantRange pcr;
		VkPipelineLayoutCreateInfo pli;
		VkShaderModuleCreateInfo smi;
		VkDescriptorImageInfo dii[4];
		VkWriteDescriptorSet wr[4];
		VkImageView views[4];
		static const struct {
			const uint32_t *w;
			size_t n;
		} SPV[5] = { { spv_quad_vert, sizeof(spv_quad_vert) }, { spv_text_vert, sizeof(spv_text_vert) }, { spv_tex_frag, sizeof(spv_tex_frag) },
			     { spv_glyph_frag, sizeof(spv_glyph_frag) }, { spv_sdf_frag, sizeof(spv_sdf_frag) } };
		memset(&sci, 0, sizeof(sci));
		sci.sType = VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO;
		sci.magFilter = sci.minFilter = VK_FILTER_NEAREST;
		sci.addressModeU = sci.addressModeV = sci.addressModeW = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
		VKR(K.vkCreateSampler(K.dev, &sci, NULL, &v->smp), "CreateSampler");
		memset(&lb, 0, sizeof(lb));
		lb.binding = 0;
		lb.descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
		lb.descriptorCount = 1;
		lb.stageFlags = VK_SHADER_STAGE_FRAGMENT_BIT;
		memset(&lci, 0, sizeof(lci));
		lci.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO;
		lci.bindingCount = 1;
		lci.pBindings = &lb;
		VKR(K.vkCreateDescriptorSetLayout(K.dev, &lci, NULL, &v->dsl), "CreateDescLayout");
		ps.type = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
		ps.descriptorCount = 4;
		memset(&pci, 0, sizeof(pci));
		pci.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO;
		pci.maxSets = 4;
		pci.poolSizeCount = 1;
		pci.pPoolSizes = &ps;
		VKR(K.vkCreateDescriptorPool(K.dev, &pci, NULL, &v->dpool), "CreateDescPool");
		for (k = 0; k < 4; k++)
			ls[k] = v->dsl;
		memset(&dai, 0, sizeof(dai));
		dai.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO;
		dai.descriptorPool = v->dpool;
		dai.descriptorSetCount = 4;
		dai.pSetLayouts = ls;
		VKR(K.vkAllocateDescriptorSets(K.dev, &dai, v->ds), "AllocDescSets");
		views[0] = v->Iav;
		views[1] = v->Ipv;
		views[2] = v->Igv;
		views[3] = v->Lv;
		memset(wr, 0, sizeof(wr));
		for (k = 0; k < 4; k++) {
			dii[k].sampler = v->smp;
			dii[k].imageView = views[k];
			dii[k].imageLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
			wr[k].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
			wr[k].dstSet = v->ds[k];
			wr[k].descriptorCount = 1;
			wr[k].descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
			wr[k].pImageInfo = &dii[k];
		}
		K.vkUpdateDescriptorSets(K.dev, 4, wr, 0, NULL);
		pcr.stageFlags = VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT;
		pcr.offset = 0;
		pcr.size = sizeof(struct vk_pc);
		memset(&pli, 0, sizeof(pli));
		pli.sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO;
		pli.setLayoutCount = 1;
		pli.pSetLayouts = &v->dsl;
		pli.pushConstantRangeCount = 1;
		pli.pPushConstantRanges = &pcr;
		VKR(K.vkCreatePipelineLayout(K.dev, &pli, NULL, &v->pl), "CreatePipeLayout");
		for (k = 0; k < 5; k++) {
			memset(&smi, 0, sizeof(smi));
			smi.sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO;
			smi.codeSize = SPV[k].n;
			smi.pCode = SPV[k].w;
			VKR(K.vkCreateShaderModule(K.dev, &smi, NULL, &v->sm[k]), "CreateShader");
		}
		/* sm: 0 quad_vert 1 text_vert 2 tex_frag 3 glyph_frag 4 sdf_frag */
		VKR(vk_mkpipe(v, 0, v->sm[0], v->sm[2], VK_PRIMITIVE_TOPOLOGY_TRIANGLE_STRIP), "CreatePipeline");
		VKR(vk_mkpipe(v, 1, v->sm[0], v->sm[4], VK_PRIMITIVE_TOPOLOGY_TRIANGLE_STRIP), "CreatePipeline");
		VKR(vk_mkpipe(v, 2, v->sm[1], v->sm[3], VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST), "CreatePipeline");
	}
	/* 一次性上传：清零 + 填前几行 */
	{
		VkCommandBuffer cb = v->cb[3];
		VkCommandBufferBeginInfo bi;
		VkClearColorValue cc;
		VkImageSubresourceRange rg;
		VkBufferImageCopy bc;
		VkMemoryBarrier mb;
		VkSubmitInfo si;
		VkImage ims[3];
		memset(&bi, 0, sizeof(bi));
		bi.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
		bi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
		memset(&cc, 0, sizeof(cc));
		memset(&rg, 0, sizeof(rg));
		rg.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
		rg.levelCount = rg.layerCount = 1;
		ims[0] = v->Ia;
		ims[1] = v->Ip;
		ims[2] = v->Ig;
		VKR(K.vkBeginCommandBuffer(cb, &bi), "BeginCmdBuffer");
		for (k = 0; k < 3; k++) {
			VKB(cb, ims[k], VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, VK_ACCESS_TRANSFER_WRITE_BIT);
			K.vkCmdClearColorImage(cb, ims[k], VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, &cc, 1, &rg);
		}
		memset(&mb, 0, sizeof(mb));
		mb.sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER;
		mb.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
		mb.dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
		K.vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 1, &mb, 0, NULL, 0, NULL);
		memset(&bc, 0, sizeof(bc));
		bc.imageSubresource.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
		bc.imageSubresource.layerCount = 1;
		bc.imageExtent.width = 2048;
		bc.imageExtent.height = 64; /* 2048*4*64 = 512 KB = 暂存前半 */
		bc.imageExtent.depth = 1;
		K.vkCmdCopyBufferToImage(cb, v->HB, v->Ia, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &bc);
		bc.imageExtent.width = 1080;
		bc.imageExtent.height = 100; /* 1080*4*100 = 432 KB */
		K.vkCmdCopyBufferToImage(cb, v->HB, v->Ip, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &bc);
		for (k = 0; k < 3; k++)
			VKB(cb, ims[k], VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
			    VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
		VKR(K.vkEndCommandBuffer(cb), "EndCmdBuffer");
		memset(&si, 0, sizeof(si));
		si.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
		si.commandBufferCount = 1;
		si.pCommandBuffers = &cb;
		VKR(K.vkQueueSubmit(K.q, 1, &si, v->fence[3]), "QueueSubmit");
		if (K.vkWaitForFences(K.dev, 1, &v->fence[3], VK_TRUE, 5000000000ULL) != VK_SUCCESS) {
			set_str(a->reason, sizeof(a->reason), "timeout");
			goto out;
		}
		K.vkResetFences(K.dev, 1, &v->fence[3]);
	}
	if (v->nP)
		set_str(a->target, sizeof(a->target), "t3+p3");
	else
		set_str(a->target, sizeof(a->target), "t3");
	gt_frame_end();
	a->setup_ms = (long)((nowns() - t0) / 1000000ULL);
	t_run0 = nowns();
	/* VK 帧复用 PH_G0C_GL 阶段（阶段只做分类） */
	gt_phase_set(PH_G0C_GL);
	for (set = 0; set < 2 && ok_all; set++) {
		int confirmed = 0, done_frames = 0;
		for (i = 0; i < G0C_NFR; i++) {
			int fd = -1, s = i % 3;
			VkResult r;
			if (nowns() >= dl || g_stop) {
				set_str(a->reason, sizeof(a->reason), "timeout");
				ok_all = 0;
				break;
			}
			if (__atomic_load_n(&g_gc.mem_cap, __ATOMIC_RELAXED)) {
				set_str(a->reason, sizeof(a->reason), "mem_cap");
				ok_all = 0;
				break;
			}
			gt_frame_begin(1, set, i);
			r = vk_frame(v, i, a, &fd);
			if (r != VK_SUCCESS) {
				vk_fail(a, "frame", (int)r);
				if (fd > 0)
					close(fd);
				ok_all = 0;
				break;
			}
			done_frames++;
			if (set == 0) {
				int w = vk_wait_fence(v, s);
				if (fd >= 0) {
					g0c_poll_fd(fd, 500);
					close(fd);
				}
				confirmed += w;
				gt_frame_end();
			} else {
				v->fdq[s] = fd;
				if (i >= 2) {
					int w2 = (i - 2) % 3;
					confirmed += vk_wait_fence(v, w2);
					if (v->fdq[w2] >= 0) {
						g0c_poll_fd(v->fdq[w2], 200);
						close(v->fdq[w2]);
					}
					v->fdq[w2] = -1;
				}
			}
		}
		gt_frame_end();
		if (set == 1) { /* 把最后还在飞的两帧收掉（窗口外） */
			for (i = done_frames - 2; i < done_frames; i++) {
				int w2;
				if (i < 0)
					continue;
				w2 = i % 3;
				confirmed += vk_wait_fence(v, w2);
				if (v->fdq[w2] >= 0) {
					g0c_poll_fd(v->fdq[w2], 500);
					close(v->fdq[w2]);
				}
				v->fdq[w2] = -1;
			}
		}
		a->frames_ok += confirmed;
		if (done_frames > 0) {
			if (vk_check_px(v, done_frames, a)) {
				if (a->readback != 2)
					a->readback = 1;
			} else {
				a->readback = 2;
				bad_px = 1;
			}
		}
	}
	a->run_ms = (long)((nowns() - t_run0) / 1000000ULL);
	if (bad_px && !a->reason[0])
		set_str(a->reason, sizeof(a->reason), "readback");
	a->ok = ok_all && !bad_px && a->frames_ok == 2 * G0C_NFR && !a->reason[0];
out:
	gt_frame_end();
	gt_phase_set(PH_SETUP);
	{
		VkCommandPool cp = v->cp;
		VkCommandBuffer cb3 = v->cb[3];
		VkFence f3 = v->fence[3];
		v->cp = VK_NULL_HANDLE; /* 命令池 / 第 4 个栅栏留给 AHB 阶段，场景对象先全部销毁，再量 live_end */
		v->fence[3] = VK_NULL_HANDLE;
		gt_q(2, "INFO", "vk.sem", "sync_fd_export=%s fails=%d", v->sem_export_fail ? "fail" : (v->sem_ok ? "ok" : "off"), v->sem_export_fail);
		vk_teardown_scene(v);
		if (!a->setup_ms)
			a->setup_ms = (long)((nowns() - t0) / 1000000ULL);
		gt_gc_api_end(1);
		if (!a->ok && !a->reason[0])
			set_str(a->reason, sizeof(a->reason), "incomplete");
		if (dev_made && K.dev) {
			if (cp && f3 && K.q) {
				struct g0c_vks tmp;
				memset(&tmp, 0, sizeof(tmp));
				tmp.cb[3] = cb3;
				tmp.fence[3] = f3;
				g0c_vk_ahb_phase(&tmp);
			}
			K.vkDeviceWaitIdle(K.dev);
			if (f3)
				K.vkDestroyFence(K.dev, f3, NULL);
			if (cp)
				K.vkDestroyCommandPool(K.dev, cp, NULL);
			K.vkDestroyDevice(K.dev, NULL);
			K.dev = VK_NULL_HANDLE;
		}
	}
	g0c_vk_close_instance();
}

#endif /* GPUTRACE_G0C_VK_H */
