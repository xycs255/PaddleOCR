#version 450
// G0C 场景：文字批，位置已是像素
layout(location = 0) in vec2 pos;
layout(location = 1) in vec2 uv;
layout(push_constant) uniform PC { vec4 rect; vec4 tint; vec4 p2; } pc;
layout(location = 0) out vec2 v_uv;
void main() {
    vec2 p = pos / vec2(1080.0, 2376.0);
    gl_Position = vec4(p.x * 2.0 - 1.0, p.y * 2.0 - 1.0, 0.0, 1.0);
    v_uv = uv;
}
