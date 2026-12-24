#version 450
// 每个像素把自己的坐标写在颜色里（RGB = x | y << 12），alpha = seed（哪一帧哪一层）。画错地方的像素自己说得出本来该在哪。
// CPU 侧的解码在 gpu-hello.c 的 look_tiles()
layout(push_constant) uniform P { vec2 size; float side; uint seed; } p;
layout(location = 0) out vec4 o;
void main()
{
	uvec2 c = uvec2(gl_FragCoord.xy);
	uint v = c.x | c.y << 12;
	o = vec4(uvec4(v, v >> 8, v >> 16, p.seed) & 255u) / 255.0;
}
