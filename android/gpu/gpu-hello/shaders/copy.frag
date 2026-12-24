#version 450
// 原样取上一遍渲染出来的图，三个颜色分量转一格：能分清「真的采样了」和「看到的还是旧内容」
layout(set = 0, binding = 0) uniform sampler2D t;
layout(location = 0) out vec4 o;
void main()
{
	o = vec4(texelFetch(t, ivec2(gl_FragCoord.xy), 0).gbr, 1.0);
}
