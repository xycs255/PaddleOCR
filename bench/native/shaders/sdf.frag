#version 450
// 圆角矩形：rect.zw = 尺寸（像素），p2.x = 圆角半径
layout(push_constant) uniform PC { vec4 rect; vec4 tint; vec4 p2; } pc;
layout(location = 0) in vec2 v_uv;
layout(location = 0) out vec4 c;
void main() {
    vec2 p = (v_uv - 0.5) * pc.rect.zw;
    vec2 q = abs(p) - 0.5 * pc.rect.zw + vec2(pc.p2.x);
    float d = length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - pc.p2.x;
    c = vec4(pc.tint.rgb, pc.tint.a * clamp(0.5 - d, 0.0, 1.0));
}
