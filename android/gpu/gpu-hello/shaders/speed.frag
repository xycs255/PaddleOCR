#version 450
// 「分块快不快」（speed.h）用的，顶点那头还是 glyph.vert。颜色都是先乘过透明度的。
// mode：0 = 单通道的字，染成 tint；1 = 图，乘 tint；2 = 一种颜色（tint）；3 = 模糊的一小步：当中和四角各采一次，tint.xy 是隔多远
layout(push_constant) uniform P { vec4 dst, src; vec2 screen, tex; uint mode; layout(offset = 64) vec4 tint; } p;
layout(set = 0, binding = 0) uniform sampler2D t;
layout(location = 0) in vec2 uv;
layout(location = 0) out vec4 o;
void main()
{
	if (p.mode == 2u) {
		o = p.tint;
	} else if (p.mode == 3u) {
		vec2 d = p.tint.xy;
		o = texture(t, uv) * 0.5 + (texture(t, uv + d) + texture(t, uv - d) + texture(t, uv + vec2(d.x, -d.y)) + texture(t, uv + vec2(-d.x, d.y))) * 0.125;
	} else {
		vec4 c = texture(t, uv);
		o = p.mode == 0u ? p.tint * c.r : c * p.tint;
	}
}
