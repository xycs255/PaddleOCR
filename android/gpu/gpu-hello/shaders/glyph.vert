#version 450
// 一个方块（两个三角形，六个点）：屏幕上的位置和图里的坐标都由这里算好传下去，跟界面画文字一样
layout(push_constant) uniform P { vec4 dst, src; vec2 screen, tex; uint mode; } p;
layout(location = 0) out vec2 uv;
void main()
{
	vec2 c = vec2(gl_VertexIndex == 1 || gl_VertexIndex >= 4 ? 1.0 : 0.0, gl_VertexIndex == 2 || gl_VertexIndex == 3 || gl_VertexIndex == 5 ? 1.0 : 0.0);
	uv = (p.src.xy + c * p.src.zw) / p.tex;
	gl_Position = vec4((p.dst.xy + c * p.dst.zw) / p.screen * 2.0 - 1.0, 0.0, 1.0);
}
