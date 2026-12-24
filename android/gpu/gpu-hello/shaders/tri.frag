#version 450
// 颜色只由像素坐标和 seed 决定，CPU 侧 expect_px() 是同一条公式：整数 / 255 转 UNORM8 没有舍入余地，可以逐字节比
layout(push_constant) uniform P { vec2 size; float side; uint seed; } p;
layout(location = 0) out vec4 o;
void main()
{
	uvec2 c = uvec2(gl_FragCoord.xy);
	uvec3 v = uvec3(c.x ^ p.seed, c.y + p.seed, (c.x >> 4) + (c.y >> 4) * 3u + p.seed) & 255u;
	o = vec4(vec3(v) / 255.0, 1.0);
}
