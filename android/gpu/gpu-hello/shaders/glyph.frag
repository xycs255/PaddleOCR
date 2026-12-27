#version 450
// mode：0 = 单通道的字形图，当灰度画出来；1 = 原样；2 = 一种颜色（src 里的）
layout(push_constant) uniform P { vec4 dst, src; vec2 screen, tex; uint mode; } p;
layout(set = 0, binding = 0) uniform sampler2D t;
layout(location = 0) in vec2 uv;
layout(location = 0) out vec4 o;
void main()
{
	vec4 c = texture(t, uv);
	o = p.mode == 0u ? vec4(c.rrr, 1.0) : p.mode == 1u ? c : p.src;
}
