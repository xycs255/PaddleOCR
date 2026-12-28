#!/bin/bash
# 重新生成 shaders.h（SPIR-V 编进程序里）。改了 shaders/ 才要跑；要 glslang 和 python3。
set -euo pipefail
cd "$(dirname "$0")"
T="$(mktemp -d)"; trap 'rm -rf "$T"' EXIT
for s in tri.vert tri.frag tile.frag copy.frag fill.comp glyph.vert glyph.frag speed.frag; do
  glslang -V --target-env vulkan1.1 -g0 -o "$T/$s.spv" "shaders/$s" >/dev/null
  if command -v spirv-val >/dev/null; then spirv-val --target-env vulkan1.1 "$T/$s.spv"; fi
done
python3 -I - "$T" > shaders.h <<'PY'
import struct, sys
print("/* gen-shaders.sh 从 shaders/ 生成，不要手改 */")
for s in ("tri.vert", "tri.frag", "tile.frag", "copy.frag", "fill.comp", "glyph.vert", "glyph.frag", "speed.frag"):
    b = open(f"{sys.argv[1]}/{s}.spv", "rb").read()
    w = struct.unpack(f"<{len(b) // 4}I", b)
    print(f"static const uint32_t spv_{s.replace('.', '_')}[] = {{")
    for i in range(0, len(w), 8):
        print("\t" + " ".join(f"0x{x:08x}," for x in w[i:i + 8]))
    print("};")
PY
ls -l shaders.h
