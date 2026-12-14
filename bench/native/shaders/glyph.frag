#version 450
layout(set = 0, binding = 0) uniform sampler2D t;
layout(push_constant) uniform PC { vec4 rect; vec4 tint; vec4 p2; } pc;
layout(location = 0) in vec2 v_uv;
layout(location = 0) out vec4 c;
void main() { c = vec4(pc.tint.rgb, pc.tint.a * texture(t, v_uv).r); }
