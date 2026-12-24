#version 450
// 不用顶点缓冲：0-2 是左上角直角三角形（直角边 side 像素），或者盖住整个画面的大三角形（side = 0）
layout(push_constant) uniform P { vec2 size; float side; uint seed; } p;
void main()
{
	vec2 c = vec2(gl_VertexIndex == 1 ? 1.0 : 0.0, gl_VertexIndex == 2 ? 1.0 : 0.0);
	gl_Position = vec4(p.side > 0.0 ? c * p.side * 2.0 / p.size - 1.0 : c * 4.0 - 1.0, 0.0, 1.0);
}
