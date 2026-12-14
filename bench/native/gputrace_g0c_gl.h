/*
 * gputrace_g0c_gl.h - G0C 的 GL 场景（GLES 3.0，60 帧 sync + 60 帧 pipe；每帧 22 次 draw）。只被 gputrace_g0c.h 包含。
 * 渲染目标：3 个 AHB 做的 EGLImage 纹理 FBO（模拟 swapchain）；AHB / EGLImage 不可用就退回单个 1080x2376 纹理 FBO（target=tex）。
 */
#ifndef GPUTRACE_G0C_GL_H
#define GPUTRACE_G0C_GL_H

#define GLS_VQ \
	"#version 300 es\n" \
	"layout(location=0) in vec2 pos; layout(location=1) in vec2 uv;\n" \
	"uniform vec4 u_rect; uniform vec2 u_view; out vec2 v_uv;\n" \
	"void main(){ vec2 p=(u_rect.xy+pos*u_rect.zw)/u_view; gl_Position=vec4(p.x*2.0-1.0, 1.0-p.y*2.0, 0.0, 1.0); v_uv=uv; }\n"
#define GLS_VPX \
	"#version 300 es\n" \
	"layout(location=0) in vec2 pos; layout(location=1) in vec2 uv; uniform vec2 u_view; out vec2 v_uv;\n" \
	"void main(){ gl_Position=vec4(pos.x/u_view.x*2.0-1.0, 1.0-pos.y/u_view.y*2.0, 0.0, 1.0); v_uv=uv; }\n"
#define GLS_FTEX \
	"#version 300 es\nprecision mediump float;\n" \
	"in vec2 v_uv; uniform sampler2D t; uniform vec4 u_tint; uniform vec4 u_uvr; out vec4 c;\n" \
	"void main(){ c = texture(t, u_uvr.xy + v_uv*u_uvr.zw) * u_tint; }\n"
#define GLS_FGLYPH \
	"#version 300 es\nprecision mediump float;\n" \
	"in vec2 v_uv; uniform sampler2D t; uniform vec4 u_tint; out vec4 c;\n" \
	"void main(){ c = vec4(u_tint.rgb, u_tint.a * texture(t, v_uv).r); }\n"
#define GLS_FSDF \
	"#version 300 es\nprecision highp float;\n" \
	"in vec2 v_uv; uniform vec4 u_rect; uniform float u_rad; uniform vec4 u_tint; out vec4 c;\n" \
	"void main(){ vec2 p=(v_uv-0.5)*u_rect.zw; vec2 q=abs(p)-0.5*u_rect.zw+vec2(u_rad); float d=length(max(q,0.0))+min(max(q.x,q.y),0.0)-u_rad; c=vec4(u_tint.rgb, u_tint.a*clamp(0.5-d,0.0,1.0)); }\n"

struct g0c_gl {
	GLuint prog[3];
	GLint u_rect[3], u_view[3], u_tint[3], u_uvr[3], u_rad[3];
	GLuint vao_q, vao_t, vbo_q, vbo_t, ibo_t;
	GLuint t_photo, t_atlas, t_glyph, t_layer, fbo_layer;
	GLuint fbo[3], ftex[3];
	AHardwareBuffer *ahb[3];
	EGLImageKHR img[3];
	int nt, use_ahb, cur_prog;
	int nfd[3];
	GLsync sy[3];
};
static struct g0c_gl GLS;

static void gl_clear_err(void)
{
	int k;
	for (k = 0; k < 8 && G.glGetError() != 0; k++)
		;
}

static int gl_prog(struct g0c_gl *g, int idx, const char *vs, const char *fs)
{
	GLuint p = make_prog(vs, fs);
	if (!p)
		return 0;
	g->prog[idx] = p;
	g->u_rect[idx] = G.glGetUniformLocation(p, "u_rect");
	g->u_view[idx] = G.glGetUniformLocation(p, "u_view");
	g->u_tint[idx] = G.glGetUniformLocation(p, "u_tint");
	g->u_uvr[idx] = G.glGetUniformLocation(p, "u_uvr");
	g->u_rad[idx] = G.glGetUniformLocation(p, "u_rad");
	G.glUseProgram(p);
	{
		GLint t = G.glGetUniformLocation(p, "t");
		if (t >= 0)
			G.glUniform1i(t, 0);
	}
	return 1;
}

static GLuint gl_tex2d(GLenum ifmt, int w, int h)
{
	GLuint t = 0;
	G.glGenTextures(1, &t);
	G.glBindTexture(GL_TEXTURE_2D, t);
	G.glTexStorage2D(GL_TEXTURE_2D, 1, ifmt, w, h);
	G.glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
	G.glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
	G.glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, 0x812F);
	G.glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, 0x812F);
	return t;
}

static void gl_use(struct g0c_gl *g, int idx)
{
	if (g->cur_prog != idx) {
		G.glUseProgram(g->prog[idx]);
		g->cur_prog = idx;
	}
}

static void gl_draw_q(struct g0c_gl *g, const struct g0c_qd *q, struct gt_g0c_api *a)
{
	int pi = q->kind == 1 ? 1 : 0;
	gl_use(g, pi);
	G.glBindVertexArray(g->vao_q);
	G.glUniform4f(g->u_rect[pi], q->r[0], q->r[1], q->r[2], q->r[3]);
	G.glUniform2f(g->u_view[pi], (float)G0C_W, (float)G0C_H);
	G.glUniform4f(g->u_tint[pi], q->tint[0], q->tint[1], q->tint[2], q->tint[3]);
	if (pi == 0) {
		GLuint t = q->img == GQ_PHOTO ? g->t_photo : (q->img == GQ_LAYER ? g->t_layer : g->t_atlas);
		G.glActiveTexture(GL_TEXTURE0);
		G.glBindTexture(GL_TEXTURE_2D, t);
		G.glUniform4f(g->u_uvr[pi], q->uv[0], q->uv[1], q->uv[2], q->uv[3]);
	} else {
		G.glUniform1f(g->u_rad[pi], q->rad);
	}
	G.glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
	a->draws++;
}

static void gl_teardown(struct g0c_gl *g)
{
	int k;
	G.glBindFramebuffer(GL_FRAMEBUFFER, 0);
	G.glBindVertexArray(0);
	G.glUseProgram(0);
	for (k = 0; k < 3; k++) {
		if (g->sy[k]) {
			G.glDeleteSync(g->sy[k]);
			g->sy[k] = 0;
		}
		if (g->nfd[k] > 0)
			close(g->nfd[k]);
		g->nfd[k] = -1;
	}
	if (g->fbo_layer)
		G.glDeleteFramebuffers(1, &g->fbo_layer);
	for (k = 0; k < 3; k++) {
		if (g->fbo[k])
			G.glDeleteFramebuffers(1, &g->fbo[k]);
		if (g->ftex[k])
			G.glDeleteTextures(1, &g->ftex[k]);
		if (g->img[k] && G.eglDestroyImageKHR)
			G.eglDestroyImageKHR(E.dpy, g->img[k]);
		if (g->ahb[k] && G.AHardwareBuffer_release)
			G.AHardwareBuffer_release(g->ahb[k]);
		if (g->prog[k])
			G.glDeleteProgram(g->prog[k]);
	}
	if (g->t_photo)
		G.glDeleteTextures(1, &g->t_photo);
	if (g->t_atlas)
		G.glDeleteTextures(1, &g->t_atlas);
	if (g->t_glyph)
		G.glDeleteTextures(1, &g->t_glyph);
	if (g->t_layer)
		G.glDeleteTextures(1, &g->t_layer);
	if (g->vbo_q)
		G.glDeleteBuffers(1, &g->vbo_q);
	if (g->vbo_t)
		G.glDeleteBuffers(1, &g->vbo_t);
	if (g->ibo_t)
		G.glDeleteBuffers(1, &g->ibo_t);
	if (g->vao_q)
		G.glDeleteVertexArrays(1, &g->vao_q);
	if (g->vao_t)
		G.glDeleteVertexArrays(1, &g->vao_t);
	G.glFinish();
	memset(g, 0, sizeof(*g));
}

/* 一帧：返回 0。set 0 = sync，1 = pipe */
static void gl_frame(struct g0c_gl *g, int i, int set, struct gt_g0c_api *a, uint8_t *glyph, float *tv)
{
	struct g0c_qd q[16];
	float bg[4];
	int n, k, s = i % 3;
	(void)set;
	/* layer pass */
	G.glBindFramebuffer(GL_FRAMEBUFFER, g->fbo_layer);
	G.glViewport(0, 0, G0C_LW, G0C_LH);
	G.glClearColor(0, 0, 0, 0);
	G.glClear(GL_COLOR_BUFFER_BIT);
	G.glEnable(GL_BLEND);
	G.glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);
	n = g0c_layer_draws(i, q);
	for (k = 0; k < n; k++)
		gl_draw_q(g, &q[k], a);
	/* 主 pass */
	G.glBindFramebuffer(GL_FRAMEBUFFER, g->fbo[g->nt == 3 ? s : 0]);
	G.glViewport(0, 0, G0C_W, G0C_H);
	g0c_bg(i, bg);
	G.glClearColor(bg[0], bg[1], bg[2], bg[3]);
	G.glClear(GL_COLOR_BUFFER_BIT);
	n = g0c_main_draws(i, 0, q);
	for (k = 0; k < n; k++)
		gl_draw_q(g, &q[k], a);
	/* 文字批 */
	gl_use(g, 2);
	G.glBindVertexArray(g->vao_t);
	G.glUniform2f(g->u_view[2], (float)G0C_W, (float)G0C_H);
	G.glUniform4f(g->u_tint[2], 1.0f, 1.0f, 1.0f, 0.9f);
	G.glActiveTexture(GL_TEXTURE0);
	G.glBindTexture(GL_TEXTURE_2D, g->t_glyph);
	g0c_text_verts(i, tv);
	G.glBindBuffer(GL_ARRAY_BUFFER, g->vbo_t);
	G.glBufferData(GL_ARRAY_BUFFER, G0C_TEXT_BYTES, NULL, GL_STREAM_DRAW);
	G.glBufferSubData(GL_ARRAY_BUFFER, 0, G0C_TEXT_BYTES, tv);
	G.glDrawElements(GL_TRIANGLES, G0C_NCH * 6, GL_UNSIGNED_SHORT, NULL);
	a->draws++;
	/* 每帧字形图集上传 */
	g0c_fill(glyph, 256 * 64, (uint32_t)i + 1u);
	G.glTexSubImage2D(GL_TEXTURE_2D, 0, (i * 256) % 1024, ((i / 4) * 64) % 1024, 256, 64, GL_RED, GL_UNSIGNED_BYTE, glyph);
	a->uploads++;
	if (i % 10 == 0) {
		g0c_fill(glyph, 512 * 128, (uint32_t)i + 77u);
		G.glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 512, 512, 128, GL_RED, GL_UNSIGNED_BYTE, glyph);
		a->uploads++;
	}
	n = g0c_main_draws(i, 1, q);
	for (k = 0; k < n; k++)
		gl_draw_q(g, &q[k], a);
}

/* 帧尾栅栏。返回本帧「已确认完成」的帧数（0 或 1）；pipe 套返回 i-2 帧的确认结果（i>=2）。 */
static int gl_fence_end(struct g0c_gl *g, int i, int set)
{
	int s = i % 3, done = 0;
	if (E.has_nfence) {
		EGLSyncKHR sk = G.eglCreateSyncKHR(E.dpy, EGL_SYNC_NATIVE_FENCE_ANDROID, NULL);
		int fd = -1;
		G.glFlush();
		if (sk != EGL_NO_SYNC_KHR) {
			fd = G.eglDupNativeFenceFDANDROID(E.dpy, sk);
			G.eglDestroySyncKHR(E.dpy, sk);
		}
		if (sk == EGL_NO_SYNC_KHR || fd < 0) {
			G.glFinish(); /* 驱动没给 fd（已完成 / 不支持）：退回 glFinish */
			if (set == 0)
				return 1;
			g->nfd[s] = -1;
		} else if (set == 0) {
			done = g0c_poll_fd(fd, 500);
			close(fd);
			return done;
		} else {
			g->nfd[s] = fd;
		}
		if (set == 1 && i >= 2) {
			int w = (i - 2) % 3;
			done = g->nfd[w] < 0 ? 1 : g0c_poll_fd(g->nfd[w], 200);
			if (g->nfd[w] > 0)
				close(g->nfd[w]);
			g->nfd[w] = -1;
			return done;
		}
		return 0;
	}
	if (set == 0) {
		G.glFinish();
		return 1;
	}
	g->sy[s] = G.glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
	G.glFlush();
	if (i >= 2) {
		int w = (i - 2) % 3;
		if (g->sy[w]) {
			GLenum r = G.glClientWaitSync(g->sy[w], GL_SYNC_FLUSH_COMMANDS_BIT, 200000000ULL);
			done = (r == GL_ALREADY_SIGNALED || r == GL_CONDITION_SATISFIED);
			G.glDeleteSync(g->sy[w]);
			g->sy[w] = 0;
		}
		return done;
	}
	return 0;
}

/* pipe 套结束后收尾：等还没确认的最后两帧（outside 窗口）。返回确认数 */
static int gl_drain(struct g0c_gl *g, int nframes)
{
	int done = 0, i;
	for (i = nframes - 2; i < nframes; i++) {
		int w = i % 3;
		if (i < 0)
			continue;
		if (g->nfd[w] > 0 || E.has_nfence) {
			done += g->nfd[w] < 0 ? 1 : g0c_poll_fd(g->nfd[w], 500);
			if (g->nfd[w] > 0)
				close(g->nfd[w]);
			g->nfd[w] = -1;
		} else if (g->sy[w]) {
			GLenum r = G.glClientWaitSync(g->sy[w], GL_SYNC_FLUSH_COMMANDS_BIT, 500000000ULL);
			done += (r == GL_ALREADY_SIGNALED || r == GL_CONDITION_SATISFIED);
			G.glDeleteSync(g->sy[w]);
			g->sy[w] = 0;
		}
	}
	return done;
}

static int gl_check_px(struct g0c_gl *g, int frames_done, struct gt_g0c_api *a)
{
	uint8_t px[4] = { 0, 0, 0, 0 };
	int last = (frames_done > 0 ? frames_done - 1 : 0) % 3;
	G.glFinish();
	G.glBindFramebuffer(GL_FRAMEBUFFER, g->fbo[g->nt == 3 ? last : 0]);
	G.glReadPixels(10, G0C_H - 10, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, px);
	a->csum = fnv(a->csum ? a->csum : 2166136261u, px, 4);
	return g0c_px_ok(px);
}

static void g0c_run_gl(void)
{
	struct gt_g0c_api *a = &g_g0c.api[0];
	struct g0c_gl *g = &GLS;
	uint64_t t0 = nowns(), t_run0, dl = t0 + g0c_dl_gl;
	uint8_t *glyph = NULL, *big = NULL;
	float *tv = NULL;
	uint16_t *ix = NULL;
	int i, set, k, ok_all = 1, bad_px = 0;
	GLenum st;
	a->ran = 1;
	gt_gc_api_begin(0);
	gt_phase_set(PH_G0C_GL_SETUP);
	gt_frame_begin(0, 2, 0);
	if (!egl_ready()) {
		set_str(a->reason, sizeof(a->reason), E.err[0] ? E.err : "egl");
		goto out;
	}
	set_str(a->ver, sizeof(a->ver), E.ver);
	gl_clear_err();
	glyph = (uint8_t *)malloc(512 * 128);
	tv = (float *)malloc(G0C_TEXT_BYTES);
	ix = (uint16_t *)malloc(G0C_NCH * 6 * sizeof(uint16_t));
	big = (uint8_t *)malloc(2048u * 2048u * 4u);
	if (!glyph || !tv || !ix || !big) {
		set_str(a->reason, sizeof(a->reason), "oom");
		goto out;
	}
	g->cur_prog = -1;
	for (k = 0; k < 3; k++)
		g->nfd[k] = -1;
	if (!gl_prog(g, 0, GLS_VQ, GLS_FTEX) || !gl_prog(g, 1, GLS_VQ, GLS_FSDF) || !gl_prog(g, 2, GLS_VPX, GLS_FGLYPH)) {
		set_str(a->reason, sizeof(a->reason), "shader");
		goto out;
	}
	/* 缓冲 + VAO */
	{
		static const float QV[16] = { 0, 0, 0, 0, 1, 0, 1, 0, 0, 1, 0, 1, 1, 1, 1, 1 };
		g0c_text_idx(ix);
		G.glGenVertexArrays(1, &g->vao_q);
		G.glGenBuffers(1, &g->vbo_q);
		G.glBindVertexArray(g->vao_q);
		G.glBindBuffer(GL_ARRAY_BUFFER, g->vbo_q);
		G.glBufferData(GL_ARRAY_BUFFER, sizeof(QV), QV, GL_STATIC_DRAW);
		G.glEnableVertexAttribArray(0);
		G.glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 16, (const void *)0);
		G.glEnableVertexAttribArray(1);
		G.glVertexAttribPointer(1, 2, GL_FLOAT, GL_FALSE, 16, (const void *)8);
		G.glGenVertexArrays(1, &g->vao_t);
		G.glGenBuffers(1, &g->vbo_t);
		G.glGenBuffers(1, &g->ibo_t);
		G.glBindVertexArray(g->vao_t);
		G.glBindBuffer(GL_ARRAY_BUFFER, g->vbo_t);
		G.glBufferData(GL_ARRAY_BUFFER, G0C_TEXT_BYTES, NULL, GL_STREAM_DRAW);
		G.glEnableVertexAttribArray(0);
		G.glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 16, (const void *)0);
		G.glEnableVertexAttribArray(1);
		G.glVertexAttribPointer(1, 2, GL_FLOAT, GL_FALSE, 16, (const void *)8);
		G.glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, g->ibo_t);
		G.glBufferData(GL_ELEMENT_ARRAY_BUFFER, G0C_NCH * 6 * (GLsizeiptr)sizeof(uint16_t), ix, GL_STATIC_DRAW);
		G.glBindVertexArray(0);
	}
	G.glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
	/* 纹理 */
	g->t_atlas = gl_tex2d(GL_RGBA8, 2048, 2048);
	g0c_fill(big, 2048u * 2048u * 4u, 11);
	{
		int r, c;
		for (r = 0; r < 8; r++)
			for (c = 0; c < 8; c++)
				memset(big + ((size_t)r * 2048 + (size_t)c) * 4, 0xff, 4);
	}
	G.glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, 2048, 2048, GL_RGBA, GL_UNSIGNED_BYTE, big);
	g->t_photo = gl_tex2d(GL_RGBA8, 1080, 540);
	g0c_fill(big, 1080u * 540u * 4u, 23);
	G.glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, 1080, 540, GL_RGBA, GL_UNSIGNED_BYTE, big);
	g->t_glyph = gl_tex2d(GL_R8, 1024, 1024);
	g->t_layer = gl_tex2d(GL_RGBA8, G0C_LW, G0C_LH);
	G.glGenFramebuffers(1, &g->fbo_layer);
	G.glBindFramebuffer(GL_FRAMEBUFFER, g->fbo_layer);
	G.glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, g->t_layer, 0);
	st = G.glCheckFramebufferStatus(GL_FRAMEBUFFER);
	if (st != GL_FRAMEBUFFER_COMPLETE) {
		set_str(a->reason, sizeof(a->reason), "fbo_layer");
		goto out;
	}
	/* 渲染目标：3 个 AHB，失败就退回纹理 */
	g->nt = 0;
	if (G.have_ahb && E.has_img) {
		int okc = 1;
		for (k = 0; k < 3 && okc; k++) {
			AHardwareBuffer_Desc d;
			EGLint at[] = { EGL_IMAGE_PRESERVED_KHR, EGL_TRUE, EGL_NONE };
			memset(&d, 0, sizeof(d));
			d.width = G0C_W;
			d.height = G0C_H;
			d.layers = 1;
			d.format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM;
			d.usage = AHARDWAREBUFFER_USAGE_GPU_FRAMEBUFFER | AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE | AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY;
			if (G.AHardwareBuffer_allocate(&d, &g->ahb[k]) != 0 || !g->ahb[k]) {
				g->ahb[k] = NULL;
				okc = 0;
				break;
			}
			g->img[k] = G.eglCreateImageKHR(E.dpy, EGL_NO_CONTEXT, EGL_NATIVE_BUFFER_ANDROID, G.eglGetNativeClientBufferANDROID(g->ahb[k]), at);
			if (g->img[k] == EGL_NO_IMAGE_KHR) {
				g->img[k] = NULL;
				okc = 0;
				break;
			}
			G.glGenTextures(1, &g->ftex[k]);
			G.glBindTexture(GL_TEXTURE_2D, g->ftex[k]);
			G.glEGLImageTargetTexture2DOES(GL_TEXTURE_2D, (GLeglImageOES)g->img[k]);
			G.glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
			G.glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
			G.glGenFramebuffers(1, &g->fbo[k]);
			G.glBindFramebuffer(GL_FRAMEBUFFER, g->fbo[k]);
			G.glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, g->ftex[k], 0);
			if (G.glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE || G.glGetError() != 0)
				okc = 0;
		}
		if (okc) {
			g->nt = 3;
			g->use_ahb = 1;
		} else { /* 清掉这 3 个再退回纹理 */
			for (k = 0; k < 3; k++) {
				if (g->fbo[k])
					G.glDeleteFramebuffers(1, &g->fbo[k]);
				if (g->ftex[k])
					G.glDeleteTextures(1, &g->ftex[k]);
				if (g->img[k])
					G.eglDestroyImageKHR(E.dpy, g->img[k]);
				if (g->ahb[k])
					G.AHardwareBuffer_release(g->ahb[k]);
				g->fbo[k] = g->ftex[k] = 0;
				g->img[k] = NULL;
				g->ahb[k] = NULL;
			}
			gl_clear_err();
		}
	}
	if (!g->nt) {
		g->ftex[0] = gl_tex2d(GL_RGBA8, G0C_W, G0C_H);
		G.glGenFramebuffers(1, &g->fbo[0]);
		G.glBindFramebuffer(GL_FRAMEBUFFER, g->fbo[0]);
		G.glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, g->ftex[0], 0);
		if (G.glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) {
			set_str(a->reason, sizeof(a->reason), "fbo_target");
			goto out;
		}
		g->nt = 1;
	}
	set_str(a->target, sizeof(a->target), g->use_ahb ? "ahb3" : "tex");
	G.glFinish();
	if (G.glGetError() != 0) {
		set_str(a->reason, sizeof(a->reason), "gl_error");
		goto out;
	}
	gt_frame_end();
	a->setup_ms = (long)((nowns() - t0) / 1000000ULL);
	t_run0 = nowns();
	gt_phase_set(PH_G0C_GL);
	/* 两套：sync / pipe */
	for (set = 0; set < 2 && ok_all; set++) {
		int confirmed = 0, done_frames = 0;
		for (i = 0; i < G0C_NFR; i++) {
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
			gt_frame_begin(0, set, i);
			gl_frame(g, i, set, a, glyph, tv);
			confirmed += gl_fence_end(g, i, set);
			done_frames++;
			if (set == 0)
				gt_frame_end();
		}
		gt_frame_end();
		if (set == 1)
			confirmed += gl_drain(g, done_frames);
		if (G.glGetError() != 0 && ok_all) {
			set_str(a->reason, sizeof(a->reason), "gl_error");
			ok_all = 0;
		}
		a->frames_ok += confirmed;
		if (done_frames > 0) {
			if (gl_check_px(g, done_frames, a)) {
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
	if (E.ready) {
		gl_teardown(g);
		gl_clear_err();
	}
	free(glyph);
	free(tv);
	free(ix);
	free(big);
	if (!a->setup_ms)
		a->setup_ms = (long)((nowns() - t0) / 1000000ULL);
	gt_gc_api_end(0);
	if (!a->ok && !a->reason[0])
		set_str(a->reason, sizeof(a->reason), "incomplete");
}

#endif /* GPUTRACE_G0C_GL_H */
