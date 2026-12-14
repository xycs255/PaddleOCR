#!/bin/bash
# gen-spv.sh - 从 shaders/*.{vert,frag} 生成 gputrace_spv.h（NDK 的 glslc；生成物提交，check-gpuprobe.sh 重新生成并 diff）
# 用法：bash tools/gen-spv.sh [输出文件，默认 ../gputrace_spv.h]
set -euo pipefail
HERE="$(cd "$(dirname "$0")/.." && pwd)"
NDK="${NDK:-${ANDROID_HOME:-/opt/android-sdk}/ndk/30.0.16248370}"
GLSLC="$NDK/shader-tools/linux-x86_64/glslc"
OUT="${1:-$HERE/gputrace_spv.h}"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
{
  echo "/* gputrace_spv.h - 由 tools/gen-spv.sh 从 shaders/ 生成（glslc --target-env=vulkan1.0 -O），不要手改 */"
  echo "#ifndef GPUTRACE_SPV_H"
  echo "#define GPUTRACE_SPV_H"
  echo "#include <stdint.h>"
  for n in quad.vert text.vert tex.frag glyph.frag sdf.frag; do
    "$GLSLC" --target-env=vulkan1.0 -O -mfmt=c -o "$TMP/$n.txt" "$HERE/shaders/$n"
    id="spv_$(echo "$n" | tr '.' '_')"
    echo "static const uint32_t ${id}[] = $(cat "$TMP/$n.txt");"
  done
  echo "#endif"
} > "$OUT"
