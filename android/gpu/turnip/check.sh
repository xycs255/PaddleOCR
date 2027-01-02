#!/bin/bash
# GPU 直通客户机一侧（Turnip 补丁、gpu-hello）的云端自检：只编译、在 x86 上跑，不开虚拟机。
#   1) kgsl 同步对象（patches/0002、0014 的 tu_kgsl_sync.h）：假 ioctl / poll 跑合并、等待、导出，对结果、fd 不漏不重复关；
#      一条线程提交一条线程等，用 TSan 看
#   2) u_gralloc_vm（patches/0001）：假 /dev/vmbuf，合法句柄和各种坏句柄、坏回答
#   2.5) 补丁 0004、0009、0016–0019：各种芯片和 TU_DEBUG 的词，默认走哪种渲染、每块开头、写回之前、抢占回来写不写那三个寄存器（把那几个函数从源码里剪出来跑）；
#      补丁 0025：命令流的地址跨 4 GB 时换一块
#      补丁 0026：只上传一次的图，写回、作废、等待的先后，哪些图不压缩
#      补丁 0027：分块写回会不会写到别人给的缓冲外面
#   3) gpu-hello：在 lavapipe 上真的画、真的核对；再逐个注入错误，看它是不是在该报的那一步报 FAIL（分块渲染的只报情况，不算 FAIL）
# 都不能代替手机：真的 Adreno、kgsl、gralloc 只有真机有。
#
# 用法：check.sh [输出目录]      默认 mktemp -d
# 环境变量：NDK、MESA_TARBALL（见 build.sh）；LAVAPIPE=<libvulkan_lvp.so>（apt 包 mesa-vulkan-drivers），没有就跳过第 3 步
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
HELLO="$HERE/../gpu-hello"
NDK="${NDK:-${ANDROID_HOME:-/opt/android-sdk}/ndk/30.0.16248370}"
SYSROOT="$NDK/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/include"
LAVAPIPE="${LAVAPIPE:-/usr/lib/x86_64-linux-gnu/libvulkan_lvp.so}"
OUT="${1:-$(mktemp -d)}"
mkdir -p "$OUT"
FAILED=0
ok() { echo "ok: $*"; }
fail() { echo "FAIL: $*" >&2; FAILED=1; }
echo "输出目录：$OUT"
M="$("$HERE/build.sh" source | tail -1)"
CF=(-g -O1 -Wall -Wno-unused-function -DHAVE_PTHREAD -DHAVE_STRUCT_TIMESPEC -DHAVE_TIMESPEC_GET -DHAVE_ENDIAN_H -DUSE_GCC_ATOMIC_BUILTINS -I"$M/include" -I"$M/src")
SAN=(-fsanitize=address,undefined -fno-sanitize-recover=undefined)

# ---------- 1) 同步对象 ----------
g++ -std=c++20 "${CF[@]}" "${SAN[@]}" -I"$M/src/freedreno/vulkan" -o "$OUT/kgsl-sync-test" "$HERE/test/kgsl-sync-test.cc" -lpthread
"$OUT/kgsl-sync-test" 2>"$OUT/sync.err" && ok kgsl-sync-test || { fail kgsl-sync-test; tail -20 "$OUT/sync.err" >&2; }

# 补丁 0014：一条线程提交、一条线程等，用 TSan 看顺序。再把写状态那句改回上游的先后，它必须报得出来，不然这个用例等于没测
race() { # <标签> <有没有 tu_kgsl_sync.h 的目录>
  g++ -std=c++20 "${CF[@]}" -fsanitize=thread -I"$2" -I"$M/src/freedreno/vulkan" -o "$OUT/kgsl-race-$1" "$HERE/test/kgsl-sync-test.cc" -lpthread &&
    TSAN_OPTIONS=halt_on_error=1 setarch "$(uname -m)" -R "$OUT/kgsl-race-$1" --race >"$OUT/race-$1.txt" 2>&1
}
race fixed "$M/src/freedreno/vulkan" && ok kgsl-sync-race || { fail kgsl-sync-race; tail -30 "$OUT/race-fixed.txt" >&2; }
mkdir -p "$OUT/upstream-order"
sed 's/^   p_atomic_set(&s->state, state);$/   s->state = state;/; s/^   return p_atomic_read(&s->state);$/   return s->state;/' \
  "$M/src/freedreno/vulkan/tu_kgsl_sync.h" >"$OUT/upstream-order/tu_kgsl_sync.h"
if race upstream "$OUT/upstream-order" || ! grep -q 'data race' "$OUT/race-upstream.txt"; then fail "kgsl-sync-race：不管顺序的那份没被发现"
else ok "kgsl-sync-race：不管顺序的那份报得出来"; fi

# ---------- 2) u_gralloc_vm ----------
gcc -std=gnu11 -D_GNU_SOURCE "${CF[@]}" "${SAN[@]}" -I"$M/include/android_stub" -o "$OUT/u-gralloc-vm-test" \
  "$HERE/test/u-gralloc-vm-test.c" "$M/src/util/u_gralloc/u_gralloc_internal.c" -ldl
"$OUT/u-gralloc-vm-test" 2>"$OUT/gralloc.err" && ok u-gralloc-vm-test || { fail u-gralloc-vm-test; tail -20 "$OUT/gralloc.err" >&2; }

# ---------- 2.5) 哪种芯片默认分块渲染、每块写不写那个寄存器 ----------
snip() { # <文件> <函数名…>：把这几个函数原样剪出来（返回类型在上一行，写在第一列的 } 结束）
  local f="$1"; shift
  awk -v names="$*" 'BEGIN { n = split(names, a, " "); for (i = 1; i <= n; i++) want[a[i]] = 1 }
    on { print; if (/^}/) { on = 0; print "" } next }
    { split($0, p, "("); if (p[1] in want) { print prev; print; on = 1; got++ } prev = $0 }
    END { exit got != n }' "$f"
}
if snip "$M/src/freedreno/vulkan/tu_cmd_buffer.cc" tu8_has_sliced_gmem tu8_gmem_by_default tu8_emit_resolve_cntl4 tu8_emit_resolve_regs tu8_restores_resolve_regs tu8_emit_leftover_regs tu8_emit_resolve_amble use_sysmem_rendering >"$OUT/gmem-default.inc" &&
  { echo '#define BITFIELD64_BIT(b) (1ull << (b))'; sed -n '/^enum tu_debug_flags/,/^};/p' "$M/src/freedreno/vulkan/tu_util.h"; } >"$OUT/tu_debug.inc" &&
  { echo '#include <stdlib.h>'; sed -n '/^#define TU_RB_POKES/,/^};/p' "$M/src/freedreno/vulkan/tu_util.h"; sed -n '/^struct tu_rb_poke tu_rb_poke/,/^unsigned tu_rb_poke_count/p' "$M/src/freedreno/vulkan/tu_util.cc"
    snip "$M/src/freedreno/vulkan/tu_util.cc" tu_rb_poke_init; } >"$OUT/rb-poke.inc" &&
  g++ -std=c++20 -g -O1 -Wall -Wextra "${SAN[@]}" -I"$OUT" -o "$OUT/gmem-default-test" "$HERE/test/gmem-default-test.cc" && "$OUT/gmem-default-test"; then ok gmem-default-test
else fail gmem-default-test; fi
# 改成按系列放开、交给 autotune 挑、不认 sysmem，它必须报得出来
badgmem() { # <哪儿改坏了> <sed 的写法>
  local d="$OUT/badgmem"
  rm -rf "$d"; mkdir -p "$d"
  sed "$2" "$OUT/gmem-default.inc" >"$d/gmem-default.inc"
  ! cmp -s "$OUT/gmem-default.inc" "$d/gmem-default.inc" || { fail "gmem-default-test：找不到要改坏的地方（$1）"; return; }
  g++ -std=c++20 -w -I"$d" -I"$OUT" -o "$d/t" "$HERE/test/gmem-default-test.cc" || { fail "gmem-default-test：改坏了编不过（$1）"; return; }
  ! "$d/t" >"$d/out.txt" 2>&1 && grep -q '^不对：' "$d/out.txt" && ok "gmem-default-test：$1，报得出来" || fail "gmem-default-test：$1，没报出来"
}
badgmem "按系列放开" 's/chip_id == 0x44050001;/chip_id >> 8 == 0x440500;/'
badgmem "交给 autotune 挑" '/if (tu8_gmem_by_default(/,/return false;/d; s/^   if (tu8_has_sliced_gmem(cmd->device->physical_device)) {/   if (tu8_has_sliced_gmem(cmd->device->physical_device) \&\& !tu8_gmem_by_default(cmd->device->physical_device)) {/'
badgmem "不认 sysmem" 's/if (TU_DEBUG(SYSMEM)) {/if (0) {/'
badgmem "写回之前漏写 0x8816" '/^tu8_emit_resolve_regs/,/^}/{/0x8816/s/^.*$/         ;/}'
badgmem "填了 sysmem 抢占回来还写" 's/!TU_DEBUG(SYSMEM) &&/true \&\&/'
badgmem "没放开的型号抢占回来也写" 's/(tu8_gmem_by_default(phys_dev) || TU_DEBUG(GMEM))/true/'
# 补丁 0019：三处都真的接上了（命令缓冲开头、两种 amble），计时用的那段里也有
for p in 'tu_init_hw tu8_emit_resolve_regs(cs);' 'tu_init_hw &dev->resolve_amble_entry);' 'tu_emit_bin_preamble tu8_emit_resolve_regs(cs);' 'tu_init_bin_preamble device->resolve_amble_entry = tu_cs_end_sub_stream('; do
  snip "$M/src/freedreno/vulkan/tu_cmd_buffer.cc" "${p%% *}" | grep -F "${p#* }" >/dev/null || fail "补丁 0019：${p%% *} 里没有 ${p#* }"
done
[ "$(snip "$M/src/freedreno/vulkan/tu_cmd_buffer.cc" tu_init_bin_preamble | grep -cF 'tu8_emit_resolve_amble(&preamble_cs);')" = 2 ] || fail "补丁 0019：两种 amble 里应该都写"
# 抢占回来跑的那段，地址记在环上，kgsl 不清：设了就要在命令缓冲末尾拿掉，不然会留给同一个环上的下一个程序。只给 BR，末尾才拿得干净
snip "$M/src/freedreno/vulkan/tu_cmd_buffer.cc" tu_EndCommandBuffer | awk '/tu8_set_preamble_amble\(&cmd_buffer->cs, NULL\);/ { w = NR } /tu_cs_end\(&cmd_buffer->cs\);/ { e = NR } END { exit !(w && e && w < e) }' || fail "补丁 0019：命令缓冲末尾没有拿掉抢占回来跑的那段"
snip "$M/src/freedreno/vulkan/tu_cmd_buffer.cc" tu_init_hw | awk '/tu8_set_preamble_amble\(cs, NULL\);/ { z = NR } /CP_COND_REG_EXEC_0_BR\);/ { b = NR } /tu8_set_preamble_amble\(cs, track_preempt_latency/ { s = NR } END { exit !(z && z < b && b < s) }' || fail "补丁 0019：抢占回来跑的那段应该先清掉、只给 BR"
# 每一块都要经过它：分块的 tu6_emit_tile_select → tu6_emit_bin_size_gmem → tu6_emit_bin_size → tu8_emit_leftover_regs，在读回、画、写回之前
for p in 'tu6_emit_bin_size tu8_emit_leftover_regs(cs,' 'tu6_emit_bin_size_gmem tu6_emit_bin_size<CHIP>(' 'tu6_emit_tile_select tu6_emit_bin_size_gmem<CHIP>(cmd, cs, tile->gmem_extent, BUFFERS_IN_GMEM' 'tu6_render_tile tu6_emit_tile_select<CHIP>('; do
  snip "$M/src/freedreno/vulkan/tu_cmd_buffer.cc" "${p%% *}" | grep -F "${p#* }" >/dev/null || fail "补丁 0009：${p%% *} 里没有 ${p#* }"
done
# 补丁 0016 的 rbnote：写回的前后各抄一份，抄的那几句和写回之间不许插别的
snip "$M/src/freedreno/vulkan/tu_cmd_buffer.cc" tu6_render_tile | tr -d '\n ' | grep -F 'tu8_emit_rbnote(cmd,cs,2,tile_idx);tu_cs_emit_call(cs,&cmd->tile_store_cs);tu8_emit_rbnote(cmd,cs,3,tile_idx);' >/dev/null || fail "补丁 0016：写回前后没有抄寄存器"
# 补丁 0017、0019：写回、解析都在 tu6_emit_gmem_stores 里，它一进去就写那三个寄存器。别的地方多出一条写回的路，这里要报
V="$M/src/freedreno/vulkan"
snip "$V/tu_cmd_buffer.cc" tu6_emit_gmem_stores | awk '/tu8_emit_resolve_regs\(cs\);/ { w = NR } /tu6_emit_gmem_resolves<CHIP>\(|tu_store_gmem_attachment<CHIP>\(/ { n++; if (!w) exit 1 } END { exit !(w && n == 2) }' || fail "补丁 0019：写回之前没有写那三个寄存器"
calls() { cat "$V"/*.cc | grep -cF "$1<CHIP>("; }
[ "$(calls tu_store_gmem_attachment) $(calls tu6_emit_gmem_resolves) $(calls tu6_emit_gmem_stores)" = "2 1 2" ] || fail "补丁 0017：写回多了别的路"
snip "$V/tu_cmd_buffer.cc" tu6_emit_gmem_resolves | grep -F 'tu_store_gmem_attachment<CHIP>(' >/dev/null || fail "补丁 0017：解析换了地方"

# 补丁 0025：命令流跨了 4 GB 就换一块（假 ioctl）
K="$OUT/ib-4gb"; mkdir -p "$K"
ib4gb() { g++ -std=c++20 -Wall -D__user= -I"$1" -I"$M/include" -I"$M/src/freedreno/vulkan" -o "$1/t" "$HERE/test/ib-4gb-test.cc" && "$1/t"; }
if snip "$M/src/freedreno/vulkan/tu_knl_kgsl.cc" kgsl_crosses_4gb kgsl_stay_within_4gb >"$K/ib-4gb.inc" && ib4gb "$K"; then ok ib-4gb-test; else fail ib-4gb-test; fi
badib() { # <哪儿改坏了> <sed 的写法>
  local d="$OUT/badib"
  rm -rf "$d"; mkdir -p "$d"
  sed "$2" "$K/ib-4gb.inc" >"$d/ib-4gb.inc"
  ! cmp -s "$K/ib-4gb.inc" "$d/ib-4gb.inc" || { fail "ib-4gb-test：找不到要改坏的地方（$1）"; return; }
  ! ib4gb "$d" >"$d/out.txt" 2>&1 && grep -q '^不对：' "$d/out.txt" && ok "ib-4gb-test：$1，报得出来" || fail "ib-4gb-test：$1，没报出来"
}
badib "正好挨着边的也算跨" 's/size - 1/size/'
badib "换了不还" 's/IOCTL_KGSL_GPUMEM_FREE_ID/0/'
snip "$M/src/freedreno/vulkan/tu_knl_kgsl.cc" kgsl_bo_init | grep -F 'kgsl_stay_within_4gb(' >/dev/null || fail "补丁 0025：分配时没有用上"
snip "$M/src/freedreno/vulkan/tu_cs.cc" tu_cs_add_bo | grep -F TU_BO_ALLOC_ALLOW_DUMP >/dev/null || fail "补丁 0025：命令流不再带 ALLOW_DUMP，认不出来了"

# 补丁 0026：只上传一次的图，缓存怎么清、先后对不对；别的芯片、olduploads、渲染通道里面和上游一样
U="$OUT/careful"; mkdir -p "$U"
careful() { g++ -std=c++20 -Wall -Wno-unused-function "${SAN[@]}" -I"$1" -I"$OUT" -I"$M/include" -o "$1/t" "$HERE/test/careful-uploads-test.cc" && "$1/t"; }
if { snip "$V/tu_device.h" tu8_careful_uploads; echo 'template <chip CHIP>'; snip "$V/tu_cmd_buffer.cc" tu6_emit_flushes; } >"$U/careful.inc" && snip "$V/tu_image.cc" tu_usage_is_upload_only >"$U/usage.inc" &&
  { echo 'template <chip CHIP>'; snip "$V/tu_cmd_buffer.cc" tu_emit_cache_flush_ccu; } >"$U/ccu.inc" &&
  sed -n '/^enum tu_cmd_flush_bits {/,/^};/p; /^enum tu_cmd_ccu_state {/,/^};/p; /^struct tu_cache_state {/,/^};/p' "$V/tu_cmd_buffer.h" >"$U/flush-bits.inc" && careful "$U"; then ok careful-uploads-test; else fail careful-uploads-test; fi
badcareful() { # <哪儿改坏了> <sed 的写法>
  local d="$OUT/badcareful" n
  rm -rf "$d"; mkdir -p "$d"
  for n in careful usage ccu flush-bits; do sed "$2" "$U/$n.inc" >"$d/$n.inc"; done
  ! diff -rq "$U" "$d" -x t >/dev/null || { fail "careful-uploads-test：找不到要改坏的地方（$1）"; return; }
  ! careful "$d" >"$d/out.txt" 2>&1 && grep -q '^不对：' "$d/out.txt" && ok "careful-uploads-test：$1，报得出来" || fail "careful-uploads-test：$1，没报出来"
}
badcareful "没等写回就作废" '/if (careful && (flushes & TU_CMD_FLAG_CACHE_INVALIDATE))/,+1d'
badcareful "CCHE 靠 UCHE 顺带" 's/if (careful ||/if (false ||/'
badcareful "不认 olduploads" 's/ && !TU_DEBUG(OLD_UPLOADS)//'
badcareful "按系列放开" 's/chip_id == 0x44050001/chip_id != 0/'
badcareful "没人读就分块画也不等" 's/if (CHIP >= A8XX && cmd_buffer->state.unread_uploads)/if (false)/'
badcareful "第一次读没写全" 's/flushes |= TU_CMD_FLAG_CCU_CLEAN_COLOR | TU_CMD_FLAG_CACHE_CLEAN |/flushes |= TU_CMD_FLAG_CACHE_CLEAN |/'
badcareful "渲染通道里也改" 's/ && cs == &cmd_buffer->cs//'
badcareful "画得上去的图也算" 's/!(usage & ~(/!(usage \& ~(VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | /'
# 都真的接上了：定要不要压缩的地方（UBWC 的 modifier 排在后面，还能要回来）、上传以后、命令缓冲开头和末尾
snip "$V/tu_image.cc" tu_image_init | awk '/tu_usage_is_upload_only\(/ { u = NR } /modifier == DRM_FORMAT_MOD_QCOM_COMPRESSED/ { q = NR } END { exit !(u && u < q) }' || fail "补丁 0026：定压缩的地方没接上"
snip "$V/tu_clear_blit.cc" tu_CmdCopyBufferToImage2 | tr -d '\n ' | grep -F '{tu_emit_event_write<CHIP>(cmd,&cmd->cs,FD_CCU_CLEAN_COLOR);cmd->state.unread_uploads=true;}' >/dev/null || fail "补丁 0026：上传以后没有马上写回"
snip "$V/tu_cmd_buffer.cc" tu_init_hw | tr -d '\n ' | grep -F 'tu8_careful_uploads(phys_dev)){tu_cs_emit_wfi(cs);tu_cs_emit_pkt7(cs,CP_CCHE_INVALIDATE,0);}' >/dev/null || fail "补丁 0026：命令缓冲开头没有作废 CCHE"
snip "$V/tu_cmd_buffer.cc" tu_EndCommandBuffer | tr -d '\n ' | grep -F 'if(cmd_buffer->state.unread_uploads)cmd_buffer->state.cache.flush_bits|=TU_CMD_FLAG_WAIT_FOR_IDLE;tu_emit_cache_flush<CHIP>(cmd_buffer);' >/dev/null || fail "补丁 0026：命令缓冲末尾没有等"

snip "$V/tu_cmd_buffer.cc" tu_CmdExecuteCommands | grep -F 'cmd->state.unread_uploads |= secondary->state.unread_uploads;' >/dev/null || fail "补丁 0026：二级命令缓冲里的上传没有记到外面"

# 补丁 0027：分块写回按 4 行取整，别写到窗口缓冲外面去（后面紧挨着别的图）
S="$OUT/store"; mkdir -p "$S"
store() { g++ -std=c++20 -Wall -Wno-sign-compare "${SAN[@]}" -I"$1" -I"$OUT" -I"$M/include" -o "$1/t" "$HERE/test/store-overrun-test.cc" && "$1/t"; }
if snip "$V/tu_clear_blit.cc" tu8_store_overrun tu_attachment_store_unaligned >"$S/store.inc" && store "$S"; then ok store-overrun-test; else fail store-overrun-test; fi
badstore() { # <哪儿改坏了> <sed 的写法>
  local d="$OUT/badstore"
  rm -rf "$d"; mkdir -p "$d"
  sed "$2" "$S/store.inc" >"$d/store.inc"
  ! cmp -s "$S/store.inc" "$d/store.inc" || { fail "store-overrun-test：找不到要改坏的地方（$1）"; return; }
  ! store "$d" >"$d/out.txt" 2>&1 && grep -q '^不对：' "$d/out.txt" && ok "store-overrun-test：$1，报得出来" || fail "store-overrun-test：$1，没报出来"
}
badstore "不看写不写得出去" 's/^         tu8_store_overrun(phys_dev, iview);/         false;/'
badstore "凡是别的高度都走慢的路" 's/return end > bo->iova + bo->size ? .*$/return rows != iview->view.height;/'
badstore "按系列放开" 's/chip_id != 0x44050001/chip_id == 0/'
badstore "不认 oldstores" 's/ || TU_DEBUG(OLD_STORES)//'
# 挑 GMEM 怎么分和真的写回，要看同一个函数，不然会撞上断言
[ "$(snip "$V/tu_clear_blit.cc" tu_choose_gmem_layout tu_store_gmem_attachment | grep -cF 'tu_attachment_store_unaligned(cmd, ')" = 2 ] || fail "补丁 0027：有一处没看写不写得出去"

# ---------- 3) gpu-hello ----------
"$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android30-clang" -std=gnu11 -O2 -Wall -Wextra -Werror -o "$OUT/gpu-hello.arm64" \
  "$HELLO/gpu-hello.c" -ldl && ok "gpu-hello 用 NDK 编过"
if [ ! -f "$LAVAPIPE" ]; then
  echo "跳过：没有 $LAVAPIPE（装 mesa-vulkan-drivers）"
  exit "$FAILED"
fi
# 主机没有 Vulkan 头，借 NDK 的；只把 vulkan 目录露出来，不然会混进 bionic 的头
mkdir -p "$OUT/inc"
ln -sfn "$SYSROOT/vulkan" "$OUT/inc/vulkan"
ln -sfn "$SYSROOT/vk_video" "$OUT/inc/vk_video"
HC=(-std=gnu11 -g -O1 -Wall -Wextra -Werror -I"$OUT/inc")
gcc "${HC[@]}" "${SAN[@]}" -o "$OUT/gpu-hello.asan" "$HELLO/gpu-hello.c" -ldl -lpthread
gcc "${HC[@]}" -o "$OUT/gpu-hello" "$HELLO/gpu-hello.c" -ldl -lpthread
gcc "${HC[@]}" -fPIC -shared -I"$M/include/android_stub" -o "$OUT/fake.so" "$HELLO/test/fake-hal.c" -ldl
# 「字形图三分钟」的结论（texels.h 的 plant_of、other_of）：不画画，直接填好看到的，看它怎么说
gcc "${HC[@]}" "${SAN[@]}" -Wno-unused-function -o "$OUT/texels-test" "$HELLO/test/texels-test.c" -ldl -lpthread && "$OUT/texels-test" && ok texels-test || fail texels-test
# 「分块快不快」（speed.h）怎么算、怎么下结论；再把三样各画一帧，看有没有真画上东西
gcc "${HC[@]}" "${SAN[@]}" -Wno-unused-function -o "$OUT/speed-test" "$HELLO/test/speed-test.c" -ldl -lpthread && ASAN_OPTIONS=detect_leaks=0 "$OUT/speed-test" "$LAVAPIPE" "$OUT" && ok speed-test || fail speed-test
# 这几处改坏了，它必须报得出来
badspeed() { # <哪儿改坏了> <原来的> <改成>
  local d="$OUT/badspeed"
  rm -rf "$d"; mkdir -p "$d"; cp -r "$HELLO" "$HELLO/../include" "$d/"
  python3 -I - "$d/gpu-hello/speed.h" "$2" "$3" <<'PY' || { fail "speed-test：找不到要改坏的地方（$1）"; return; }
import sys
f, a, b = sys.argv[1:]
s = open(f, encoding="utf-8").read()
if a not in s: sys.exit(1)
open(f, "w", encoding="utf-8").write(s.replace(a, b))
PY
  gcc -std=gnu11 -O1 -w -I"$OUT/inc" -o "$OUT/speed-test-bad" "$d/gpu-hello/test/speed-test.c" -ldl -lpthread || { fail "speed-test：改坏了编不过（$1）"; return; }
  ! "$OUT/speed-test-bad" >"$OUT/badspeed.txt" 2>&1 && grep -q '^FAIL ' "$OUT/badspeed.txt" && ok "speed-test：$1，报得出来" || fail "speed-test：$1，没报出来"
}
badspeed "不看各轮差多少" 's->noise >= size || ' ''
badspeed "快慢说反" 's->gain > 0 ? SAY_FAST' 's->gain < 0 ? SAY_FAST'
badspeed "没画够的也算" 'n[0][k] < SP_KEEP || n[1][k] < SP_KEEP' 'n[0][k] < 1 || n[1][k] < 1'
badspeed "90 分位差一位" '(n * pct + 99) / 100 - 1' 'n * pct / 100'
badspeed "各轮不配对" '(1 - s->by[SP_GMEM][k] / s->by[SP_SYSMEM][k])' '(1 - s->by[SP_GMEM][k] / s->by[SP_SYSMEM][0])'
badspeed "三轮就下结论" 'SP_FEWEST = 5' 'SP_FEWEST = 3'
badspeed "晃得厉害也说差不多" 'size + s->noise < SP_EVEN' 'size < SP_EVEN'
rm -rf "$OUT/badspeed"
echo 'int x;' | gcc -shared -fPIC -xc - -o "$OUT/empty.so"

LINE='^GPU (load|instance|device|info|clear|triangle|compute|fence|syncmerge|stress|tiles|cb\.import|cb\.render|cb\.check|tiles\.[a-z0-9.]+|speed(\.[a-z0-9.]+)?) (PASS|FAIL|SKIP)( [a-z_0-9.]+=[A-Za-z0-9_.:/+,>-]*)+$'
# 每行格式、长度，末行 done 且计数对得上
check_format() { # <输出> <标签> <步骤数>
  local bad p f s c m
  bad="$(grep -vE "$LINE|^GPU done " "$1" || true)"
  [ -z "$bad" ] || fail "$2：格式不对：$bad"
  awk 'length($0) > 199 { exit 1 }' "$1" || fail "$2：有超长行"
  p=$(grep -cE '^GPU [a-z0-9.]+ PASS' "$1" || true); f=$(grep -cE '^GPU [a-z0-9.]+ FAIL' "$1" || true); s=$(grep -cE '^GPU [a-z0-9.]+ SKIP' "$1" || true)
  [ "$(tail -1 "$1")" = "GPU done pass=$p fail=$f skip=$s" ] || fail "$2：done 行不对：$(tail -1 "$1")"
  # tiles.<格>、speed.<哪样> 有几行看情况，只数固定的步骤
  c=$(grep -cE '^GPU (tiles|speed)\.' "$1" || true); m=$(grep -cE '^GPU tiles\.(gmem|matrix|texels) ' "$1" || true)
  [ $((p + f + s - c + m)) = "$3" ] || fail "$2：步骤数 $((p + f + s - c + m))，应为 $3"
}
# run <标签> <期望退出码> <期望出现的行（正则，空 = 不该有 FAIL）> <步骤数> <命令…>
run() {
  local tag="$1" rc=0 want="$2" re="$3" n="$4" o="$OUT/$1.txt"
  shift 4
  timeout 120 "$@" >"$o" 2>"$OUT/$tag.err" || rc=$?
  check_format "$o" "$tag" "$n"
  if [ "$rc" != "$want" ]; then fail "$tag：退出码 $rc，应为 $want"; cat "$o" >&2; return; fi
  if [ -z "$re" ]; then
    ! grep -q ' FAIL ' "$o" || { fail "$tag：有 FAIL"; return; }
  else
    grep -qE "$re" "$o" || { fail "$tag：没有 /$re/"; cat "$o" >&2; return; }
  fi
  ok "$tag：$(grep -E "${re:-^GPU done}" "$o" | head -1)"
}
HAL=(env LD_PRELOAD="$OUT/fake.so" GH_REAL="$LAVAPIPE" "$OUT/gpu-hello" "$OUT/fake.so" --timeout 10)
FULL=("${HAL[@]}" --vmbuf --frames 30)
fault() { local f="$1"; shift; run "fault-$f" "$1" "$2" 17 env GH_FAKE="$f" "${FULL[@]}"; }

run lavapipe 0 "" 14 env ASAN_OPTIONS=detect_leaks=0 "$OUT/gpu-hello.asan" "$LAVAPIPE" --frames 30
run full 0 "" 17 "${FULL[@]}"
grep -q '^GPU cb.import PASS .*as=image' "$OUT/full.txt" || fail "full：没走线性图导入"
fault nomodifier 0 '^GPU cb.import PASS .*as=buffer'
run no-such-file 1 '^GPU load FAIL err=.*' 14 "$OUT/gpu-hello" "$OUT/nothere.so"
run not-a-driver 1 '^GPU load FAIL err=no_entry_point' 17 "$OUT/gpu-hello" "$OUT/empty.so" --vmbuf
run not-elf 1 '^GPU load FAIL err=.*' 14 "$OUT/gpu-hello" "$HERE/check.sh"
fault nodevice 1 '^GPU device FAIL .*init_failed'
fault badclear 1 '^GPU clear FAIL bad=33153/33153 .*got=ffa25612 want=ffa25512'
fault badpush 1 '^GPU triangle FAIL .*what=sample'
fault badcompute 1 '^GPU compute FAIL bad=100 .*first=999903'
fault pollblocks 1 '^GPU fence FAIL err=poll_blocks'
fault anytimeout 1 '^GPU syncmerge FAIL .*err=timeout'
fault staleframe 1 '^GPU stress FAIL .*what=frame'
fault fdleak 1 '^GPU stress FAIL err=fd_leak'
fault lost 1 '^GPU compute FAIL .*device_lost'
fault hang 2 '^GPU compute FAIL hang=1'
fault crash 2 '^GPU compute FAIL signal=11'
fault novmbuf 1 '^GPU cb.import FAIL err=open_vmbuf errno=2'
fault noalloc 1 '^GPU cb.import FAIL err=TEST_ALLOC errno=5'
fault smallbuf 1 '^GPU cb.import FAIL err=bad_reply'
fault stalehost 1 '^GPU cb.check FAIL bad=crc'
# 分块渲染画错地方：平时就这样 → 失败；只在强制分块时这样 → 只报情况，退出码 0
WRONG='strip=32 period=3 move1=[-+0-9]+:[-+0-9]+ .*rows=0-2399 '
fault strips 1 "^GPU tiles FAIL bad=[0-9]+/2592000 frame=0 $WRONG"
export GH_TURNIP=1
fault gmemstrips 0 "^GPU tiles.gmem SKIP info=corrupt bad=[0-9]+/2592000 frame=0 $WRONG"
fault gmemclean 0 '^GPU tiles.gmem PASS info=clean size=1080x2400'
fault gmemhang 0 '^GPU tiles.gmem SKIP info=(failed step=tiles hang=1|hang)$'
run gmem-over-sysmem 0 "^GPU tiles.gmem SKIP info=corrupt .*$WRONG" 17 env GH_FAKE=gmemstrips TU_DEBUG=sysmem,noubwc "${FULL[@]}"
run no-gmem 0 '^GPU tiles.gmem SKIP reason=not_asked' 17 env GH_FAKE=gmemstrips "${FULL[@]}" --no-gmem
# 对照表（matrix.h）。云端软件渲染慢，时限放宽；看时限的几项用默认的 4.5 秒
matrix() { # <标签> <GH_FAKE> <GH_FIX> <期望的 tiles.matrix 行> <命令…>
  local tag="matrix-$1" f="$2" fix="$3" re="$4"
  shift 4
  run "$tag" 0 "^GPU tiles.matrix $re" 14 env GH_FAKE="$f" ${fix:+GH_FIX="$fix"} "$@"
}
has() { grep -qE "$2" "$OUT/matrix-$1.txt" || { fail "matrix-$1：没有 /$2/"; cat "$OUT/matrix-$1.txt" >&2; }; }
in_time() { # 对照表自己说的用时
  local ms; ms="$(sed -n 's/^GPU tiles\.matrix .* ms=\([0-9]*\) .*/\1/p' "$OUT/matrix-$1.txt")"
  [ -n "$ms" ] && [ "$ms" -lt 5000 ] || fail "matrix-$1：用了 ${ms:-?} 毫秒"
}
SLOW=("${HAL[@]}" --glyph-ms 0 --frames 5 --other "$LAVAPIPE" --matrix-ms 40000)
matrix clean none "" 'PASS info=clean mode=gmem ok=21/21 ms=[0-9]+ def=sysmem old=clean full=clean$' "${SLOW[@]}"
has clean '^GPU tiles.base PASS info=clean bins=1x2 tile=1152x1216 frames=3 '
grep -A1 '^GPU tiles.base ' "$OUT/matrix-clean.txt" | grep -q '^GPU tiles.mixed PASS info=clean ' || fail "matrix-clean：mixed 没有紧跟着 base 跑"
has clean '^GPU tiles.default SKIP info=sysmem '
has clean '^GPU tiles.ui PASS info=clean bins=1x2 tile=1344x1440 frames=3 '
has clean '^GPU tiles.part PASS info=clean bins=1x2 tile=1344x1440 frames=3 '
has clean '^GPU tiles.ubwc PASS info=clean bins=1x2 tile=1344x1440 frames=3 '
has clean '^GPU tiles.old PASS info=clean bins=1x2 tile=1344x1440 frames=3 '
has clean '^GPU tiles.d24s8 PASS info=clean bins=1x3 tile=1152x800 '
has clean '^GPU tiles.msaa PASS info=clean bins=1x5 tile=1152x480 '
has clean '^GPU tiles.other PASS info=clean bins=1x2 frames=[0-9]+/[1-9]'
matrix asan store0 storesync 'SKIP info=corrupt mode=gmem ok=1/21 ' env LD_PRELOAD="$(gcc -print-file-name=libasan.so) $OUT/fake.so" GH_REAL="$LAVAPIPE" \
  ASAN_OPTIONS=detect_leaks=0 "$OUT/gpu-hello.asan" "$OUT/fake.so" --glyph-ms 0 --frames 5 --timeout 10 --other "$LAVAPIPE" --matrix-ms 60000
! grep -qE 'AddressSanitizer|runtime error' "$OUT/matrix-asan.err" || fail "matrix-asan：$(grep -m1 -E 'AddressSanitizer|runtime error' "$OUT/matrix-asan.err")"
# 照片上的样子：第一块以下没人写（blank），块数不是二的也认得出来
matrix store0 store0 storesync 'SKIP info=corrupt mode=gmem ok=1/21 .* def=sysmem old=store0 full=store0 again=corrupt sig=store0 bad=base/mixed/.*\+[0-9]+ fix=storesync/all$' "${SLOW[@]}"
has store0 '^GPU tiles.base SKIP info=corrupt bins=1x2 tile=1152x1216 sig=store0 bad=2477760 rows=0-2375 move=\+32:\+1216 n=[0-9]+ blank=1252800 '
has store0 '^GPU tiles.load SKIP info=corrupt bins=1x2 sig=store0 bad=[0-9]+ '
has store0 '^GPU tiles.d24s8 SKIP info=corrupt bins=1x3 tile=1152x800 sig=store0 .* move=\+32:\+1600 '
has store0 '^GPU tiles.msaa SKIP info=corrupt bins=1x5 tile=1152x480 sig=store0 .* move=\+0:\+1920 '
has store0 '^GPU tiles.mixed SKIP info=corrupt bins=1x2 sig=store0 '
has store0 '^GPU tiles.fix.plainstore SKIP info=corrupt cell=base '
matrix bins binsstore0 resolvecntl 'SKIP info=corrupt .* full=clean again=corrupt sig=store0 bad=d24s8/msaa fix=resolvecntl/all$' "${SLOW[@]}"
# mixed 先跑到，修法还是用只多一样的 dontcare 试
matrix dontcare dcstore0 resolvecntl 'SKIP info=corrupt .* full=clean again=corrupt sig=store0 bad=mixed/dontcare/twin/other fix=resolvecntl/all$' "${SLOW[@]}"
has dontcare '^GPU tiles.fix.resolvecntl PASS info=clean cell=dontcare after=corrupt '
# 只有不是线性的图画错
matrix tex texstore0 "" 'SKIP info=corrupt .* full=clean again=corrupt sig=store0 bad=mixed/ubwc/tex fix=none$' "${SLOW[@]}"
has tex '^GPU tiles.tex SKIP info=corrupt bins=1x2 at=tex sig=store0 bad=2477760 '
matrix full fullstore0 "" 'PASS info=clean .* full=store0$' "${SLOW[@]}"
matrix row0 row0 "" 'SKIP info=corrupt .* full=row0 again=corrupt sig=row0 bad=base/' "${SLOW[@]}"
matrix other-pattern gmemstrips "" 'SKIP info=corrupt .* full=corrupt again=corrupt bad=base/' "${SLOW[@]}"
# 真界面的大小：整张、只重画一条、压缩的；只有它们画错时，修法拿 ui 试
matrix ui uistore0 resolvecntl 'SKIP info=corrupt .* def=sysmem old=store0 full=clean again=corrupt sig=store0 bad=ui/part/ubwc fix=resolvecntl/all$' "${SLOW[@]}"
has ui '^GPU tiles.ui SKIP info=corrupt bins=1x2 tile=1344x1440 sig=store0 bad=3659904 .* move=\+0:\+1440 '
has ui '^GPU tiles.part SKIP info=corrupt bins=1x2 tile=1344x1440 sig=store0 bad=335616 rows=1080-2671 move=\+0:\+1440 n=167808 layer=167808 '
has ui '^GPU tiles.ubwc SKIP info=corrupt bins=1x2 tile=1344x1440 at=ubwc sig=store0 '
has ui '^GPU tiles.fix.resolvecntl PASS info=clean cell=ui after=corrupt '
matrix part partstore0 "" 'SKIP info=corrupt .* def=sysmem old=clean full=clean again=corrupt sig=store0 bad=part fix=none$' "${SLOW[@]}"
# 不写那个寄存器才画错：不算画错，只在 old= 里说。用户填着 resolvecntl / noresolvecntl 时，两格对照照样是对照
matrix old oldstore0,fullstore0 "" 'PASS info=clean .* ok=21/21 .* def=sysmem old=store0 full=store0$' env TU_DEBUG=gmem,resolvecntl "${SLOW[@]}"
matrix old-user oldstore0 "" 'PASS info=clean .* def=sysmem old=store0 full=clean$' env TU_DEBUG=sysmem,noresolvecntl "${SLOW[@]}"
# 默认就分块的芯片（A830 从补丁 0018 起是这样）：default 那格算数；它画错了，修法还是用更简单的 ui 试
matrix def-gmem defgmem "" 'PASS info=clean mode=gmem ok=22/22 .* def=clean old=clean full=clean$' "${SLOW[@]}"
has def-gmem '^GPU tiles.default PASS info=clean bins=1x2 tile=1344x1440 frames=9 '
matrix def-ui defgmem,uistore0 resolvecntl 'SKIP info=corrupt .* def=corrupt old=store0 full=clean again=corrupt sig=store0 bad=default/ui/part/ubwc fix=resolvecntl/all$' "${SLOW[@]}"
has def-ui '^GPU tiles.fix.resolvecntl PASS info=clean cell=ui after=corrupt '
matrix noubwc noubwc "" 'SKIP info=partial .* ok=20/20 .* left=ubwc$' "${SLOW[@]}"
# 改过一次寄存器就一直好了：后面的修法试了也说明不了什么，不试，写明没试
rm -f "$OUT/cured"
matrix cured dcstore0 resolvecntl 'SKIP info=corrupt .* again=corrupt sig=store0 bad=mixed/dontcare/twin/other fix=resolvecntl untried=plainstore/' env GH_CURE="$OUT/cured" "${SLOW[@]}"
has cured '^GPU tiles.fix.resolvecntl PASS info=clean cell=dontcare after=clean '
has cured '^GPU tiles.fix.all SKIP info=skip cell=dontcare reason=cured'
matrix sysmem nogmem "" 'SKIP info=no_gmem mode=sysmem ok=0/20 .* def=sysmem .* left=other$' "${HAL[@]}" --glyph-ms 0 --frames 5 --other "$OUT/nothere.so" --matrix-ms 30000
has sysmem '^GPU tiles.proof SKIP info=sysmem store=written '
has sysmem '^GPU tiles.other SKIP info=skip reason=no_other at=load '
QUICK=("${HAL[@]}" --glyph-ms 0 --frames 5 --other "$LAVAPIPE")
matrix hang mxhang "" 'SKIP info=failed .* err=mixed(/s8[a-z0-9/]*)? left=' "${QUICK[@]}"
in_time hang
# 慢的机器：时间不够，没轮到的要写出来，不能说 clean；一开始就有画错的，最可疑的修法轮得到
matrix slow none "" 'SKIP info=partial mode=gmem ok=([0-9]+)/\1 ms=[0-9]+ (def=sysmem )?(old=clean )?(full=clean )?left=[a-z0-9/]+(\+[0-9]+)?$' env GH_SLOW=250 "${QUICK[@]}"
in_time slow
matrix slow-fix store0 resolvecntl 'SKIP info=corrupt .* again=corrupt sig=store0 bad=base.* left=.* fix=resolvecntl untried=[a-z0-9/]+(\+[0-9]+)?$' env GH_SLOW=250 "${QUICK[@]}"
in_time slow-fix
has slow-fix '^GPU tiles.burst SKIP info=skip reason=time'
# 只有 mixed 画错（真界面最像它），默认时限：原样再跑、最可疑的修法、它的复查都要轮得到
matrix mixed mixstore0 resolvecntl 'SKIP info=corrupt .* again=corrupt sig=store0 bad=mixed .*fix=resolvecntl' "${QUICK[@]}"
in_time mixed
has mixed '^GPU tiles.fix.resolvecntl PASS info=clean cell=mixed after=corrupt '
# 时间过了一半才有画错的，不管是哪一格：同样要轮得到
late() { # <标签> <毫秒> <期望的 tiles.matrix 行>
  rm -f "$OUT/$1.start"
  matrix "$1" latestore0 resolvecntl "$3" env GH_LATE="$OUT/$1.start" GH_LATE_MS="$2" GH_SLOW=50 "${QUICK[@]}"
  in_time "$1"
}
late late 2400 'SKIP info=corrupt .* again=corrupt sig=store0 bad=[a-z0-9/]+ left=.* fix=resolvecntl untried='
has late '^GPU tiles.fix.resolvecntl PASS info=clean cell=[a-z0-9]+ after=corrupt '
# 再晚就来不及了：那时不该还在开新的格（没碰上画错的，写 partial）。正好碰上了，修法和它的复查一样不能少
late later 3300 'SKIP info=(partial .* left=|corrupt .* again=corrupt .* fix=resolvecntl )'
has later '^GPU tiles.(matrix SKIP info=partial|fix.resolvecntl PASS info=clean cell=[a-z0-9]+ after=corrupt) '
# 崩了三次就不再试：修法一个也没试，不能写成 none
matrix untested store0,stcrash "" 'SKIP info=corrupt .* again=skip sig=store0 bad=base.* err=mixed/s8/s8keep left=d24s8/.* fix=untested$' "${SLOW[@]}"
matrix crash mxcrash "" 'SKIP info=failed .* err=mixed/clearatt$' "${SLOW[@]}"
has crash '^GPU tiles.clearatt SKIP info=crash signal=11'
has crash '^GPU tiles.burst PASS '
matrix timeout mxtimeout "" 'SKIP info=failed .* err=msaa$' "${SLOW[@]}"
has timeout '^GPU tiles.blend PASS '
matrix allhang gmemhang "" 'SKIP info=failed .* err=base/' "${QUICK[@]}"
in_time allhang
run matrix-vmbuf 0 '^GPU tiles.vmbuf PASS info=clean bins=1x2 ' 17 env GH_FAKE=none "${SLOW[@]}" --vmbuf
grep -q '^GPU tiles.other SKIP info=skip reason=vm' "$OUT/matrix-vmbuf.txt" || fail "matrix-vmbuf：虚拟机里不该找原厂驱动"
# 图里的内容（texels.h）。先是平时那一遍走的路（时间放宽）：图传错、层坏了这些，分得清是哪种，换选项重跑说得对
short() { # <标签> <GH_FAKE> <GH_FIX> <期望的 tiles.texels 行> [参数…]
  local tag="texels-$1" f="$2" fix="$3" re="$4"
  shift 4
  run "$tag" 0 "^GPU tiles.texels $re" 14 env GH_FAKE="$f" ${fix:+GH_FIX="$fix"} "${HAL[@]}" --frames 5 --matrix-ms 0 --glyph-ms 24000 --other "$OUT/nothere.so" "$@"
}
hast() { grep -qE "$2" "$OUT/texels-$1.txt" || { fail "texels-$1：没有 /$2/"; cat "$OUT/texels-$1.txt" >&2; }; }
short clean none "" 'PASS info=clean ok=4/4 ms=[0-9]+ beside=0 junk=clean$'
hast clean '^GPU tiles.layer PASS info=clean bins=1x2 frames=[0-9]+ '
hast clean '^GPU tiles.glyph PASS info=clean bins=1x2 frames=[0-9]+ ms=[0-9]+ uploads=[0-9]{4,}$'
hast clean '^GPU tiles.glyph.sysmem PASS info=clean frames='
# 丢一块、错开几个像素、采样读到上一次的：都要报，还要分得清是图坏了还是读的时候错
short drop updrop a2dregs 'SKIP info=corrupt ok=2/4 .* again=corrupt say=[a-z]+:[0-9]+ where=atlas bad=glyph/glyph.sysmem fix=a2dregs$'
hast drop '^GPU tiles.glyph SKIP info=corrupt .* why=stale tex=r8 '
hast drop '^GPU tiles.retry.again SKIP info=corrupt .* hits=([3-9]|1[0-9]) runs='
hast drop '^GPU tiles.retry.a2dregs PASS info=clean .*cell=glyph frames=[0-9]+ .* hits=0 runs=[0-9]+ need=[0-9]+$'
short shift upshift syncdraw 'SKIP info=corrupt ok=2/4 .* again=corrupt say=[a-z]+:[0-9]+ where=atlas bad=glyph/glyph.sysmem fix=sync$'
hast shift '^GPU tiles.glyph SKIP info=corrupt .* why=shift shift=\+3:\+0 '
short late uplate "" 'SKIP info=corrupt ok=2/4 .* again=corrupt say=[a-z]+:[0-9]+ where=sample bad=glyph/glyph.sysmem fix=none$'
hast late '^GPU tiles.glyph SKIP info=corrupt .* why=stale '
# 条外面被盖了一小块：不能说成采样错。只坏了 16x4 一小块，那里后一半才传：周围是对的，不能说成「还是旧内容」
short spill spill "" 'SKIP info=corrupt ok=[23]/4 .* say=draw:[0-9]+ where=outside bad=glyph[a-z./]* fix=(none|untested|unsure)( untried=.*)?$'
hast spill '^GPU tiles.glyph[.a-z]* SKIP info=corrupt .* where=outside bad=192 out=192 .* mode=strip( bare=[0-9/]+)?$'
short half half "" 'SKIP info=corrupt ok=2/4 .* bad=glyph/glyph.sysmem fix=none$'
hast half '^GPU tiles.glyph SKIP info=corrupt .* why=idle tex=r8 bad=64 part=64 .* mode=pause( bare=[0-9/]+)?$'
# 用户截图里的样子：16x4、16x16 的坏块
short layer4 layer4 noubwc 'SKIP info=corrupt ok=2/4 .* again=corrupt say=[a-z]+:[0-9]+ where=layer bad=layer/layer.sysmem fix=noubwc$'
hast layer4 '^GPU tiles.layer SKIP info=corrupt .* where=layer grid=16x4 colors=3 '
short layer16 layer16 "" 'SKIP info=corrupt .* where=layer bad=layer/layer.sysmem fix=none$'
hast layer16 '^GPU tiles.layer SKIP info=corrupt .* grid=16x16 '
short layergm layergm "" 'SKIP info=corrupt ok=3/4 .* bad=layer fix=sysmem$'
# 反向试验只说明残值会不会弄坏，不算进结论；没压缩、没分块的不能说 clean
short junk junkshift "" 'PASS info=clean ok=4/4 .* junk=corrupt( |$)'
short noubwc noubwc "" 'SKIP info=partial ok=2/2 .* left=layer/layer.sysmem$'
short sysmem nogmem "" 'SKIP info=partial ok=2/2 .* left=layer/glyph$'
# 碰运气才出、什么开关都治不好的错：不能说哪个有用。每个进程的运气不同，但每次做都一样（GH_SEED，每次一个新文件）
luck() { # <标签> <结论> <环境变量…>
  run "texels-$1" 0 "$2" 14 env GH_SEED="$(mktemp "$OUT/seed.XXXXXX")" "${@:3}" "${HAL[@]}" --frames 5 --matrix-ms 0 --glyph-ms 12000 --other "$OUT/nothere.so"
}
luck rand '^GPU tiles.texels SKIP info=corrupt .* again=corrupt say=[a-z]+:[0-9]+ where=[a-z]+ bad=glyph.* fix=(none|untested)( untried=.*)?$' GH_FAKE=uprand GH_RAND=2500
luck rare '^GPU tiles.texels SKIP info=corrupt .* fix=(none|untested|unsure)( untried=.*)?$' GH_FAKE=uprand GH_RAND=12000
# 先坏过几次，后来自己好了：同样不能说换的开关有用。原样重跑一次也没再坏：写 unsure
luck cured '^GPU tiles.texels SKIP info=corrupt .* again=corrupt say=[a-z]+:[0-9]+ where=atlas bad=glyph/glyph.sysmem fix=(none|untested)( untried=[a-z0-9/]+)?$' GH_FAKE=uponce GH_ONCE=7
luck once '^GPU tiles.texels SKIP info=corrupt .* again=clean say=wrote:[0-9]+ where=atlas bad=glyph[a-z./]* fix=unsure( untried=.*)?$' GH_FAKE=uponce GH_ONCE=2

# --glyph-only：App 里「字形图三分钟」走的路（tx_plan）
LONG=("${HAL[@]}" --glyph-only --other "$OUT/nothere.so" --glyph-ms)
long() { # <标签> <GH_FAKE> <毫秒> <期望的 tiles.texels 行> [参数…]
  local tag="texels-$1" f="$2" ms="$3" re="$4"
  shift 4
  run "$tag" 0 "^GPU tiles.texels $re" 5 env GH_FAKE="$f" "${LONG[@]}" "$ms" "$@"
}
# 没有假寄存器：读不到，改没改好说不出，别的照查
long gclean none 16000 'SKIP info=partial ok=3/3 ms=[0-9]+ busy=[1-9][0-9]* cause=unknown fix=untested other=none$'
hast gclean '^GPU tiles.plant SKIP info=unread raw=0/0 fix=0/0 '
hast gclean '^GPU tiles.long PASS info=clean bins=1x2 frames=[0-9]+ ms=[0-9]+ runs=[2-9] '
hast gclean '^GPU tiles.back SKIP info=failed read=none '
# 坏大半屏、可是坏法不一样：不赖那个寄存器
long gbig bigwrote 16000 'SKIP info=corrupt .* say=wrote:[0-9]+ where=screen cause=unknown fix=untested other=odd bad=[a-z./]*long'
hast gbig '^GPU tiles.hit1.reg SKIP hole=0/[0-9]+ spill=[0-9]+ store=none read=none$'
# 只坏一小块：不是要查的那种，换选项重跑
long gdrop updrop 20000 'SKIP info=corrupt .* again=corrupt say=[a-z]+:[0-9]+ where=atlas cause=[a-z]+ fix=untested other=odd bad=[a-z./]*long.* cured=none( untried=.*)?$'
long gsysmem nogmem 8000 'SKIP info=partial ok=0/0 .* cause=untested .* left=plant.fix/long.busy/long$'
hast gsysmem '^GPU tiles.plant SKIP info=skip reason=sysmem '
long hang gmemhang 8000 'SKIP info=(failed|partial) ok=0/[012] .* cause=untested fix=untested other=untested '
run texels-asan 0 '^GPU tiles.texels SKIP info=corrupt .* where=atlas .*bad=[a-z./]*long.* cured=none' 5 env LD_PRELOAD="$(gcc -print-file-name=libasan.so) $OUT/fake.so" \
  GH_REAL="$LAVAPIPE" GH_REG="$(mktemp "$OUT/regs.XXXXXX")" GH_BAD=88f0:1 GH_FAKE=upshift ASAN_OPTIONS=detect_leaks=0 "$OUT/gpu-hello.asan" "$OUT/fake.so" --glyph-only --glyph-ms 40000 --other "$OUT/nothere.so"
! grep -qE 'AddressSanitizer|runtime error' "$OUT/texels-asan.err" || fail "texels-asan：$(grep -m1 -E 'AddressSanitizer|runtime error' "$OUT/texels-asan.err")"

# 漏了没画到的小块、寄存器（fake-hal.c 的 GH_REG，每次一个新文件）：0x88f0 是 1 就漏，和手机上一样
regs() { # <标签> <毫秒> <期望的 tiles.texels 行> <环境变量…>
  run "texels-$1" 0 "^GPU tiles.texels $3" 5 env GH_REG="$(mktemp "$OUT/regs.XXXXXX")" GH_BAD=88f0:1 "${@:4}" "${LONG[@]}" "$2" "${MORE[@]}"
}
MORE=()
CURED='cause=cntl4 fix=cntl4 proof=planted'
# 改好了：没改过的帧帧坏、改过的一帧不坏；1 写回去了
regs cured 16000 "PASS info=clean ok=3/3 ms=[0-9]+ busy=[1-9][0-9]* $CURED other=none\$"
hast cured '^GPU tiles.plant PASS info=proven raw=([0-9]+)/\1 fix=0/[1-9][0-9]+ lost=0/0 odd=0/0 runs=3/3 read=ok/ok$'
hast cured '^GPU tiles.plant.raw SKIP info=corrupt .* held=([0-9]+) skip=\1 lost=0 c4=1:\1/\1 note='
hast cured '^GPU tiles.long.busy PASS info=clean .* mid=0/[1-9][0-9]* c4=1:0/[0-9]+ '
hast cured '^GPU tiles.back PASS info=ok read=ok poke=88f0:0$'
# 一块画到一半时被别的程序改成 1：写回之前又写了一次，顶得住
regs midbin 16000 "PASS info=clean ok=3/3 .* $CURED other=none\$" GH_FAKE=midbin
hast midbin '^GPU tiles.long.busy PASS info=clean .* mid=[1-9][0-9]*/[1-9][0-9]* '
hast midbin '^GPU tiles.regs SKIP .* mid=[1-9][0-9]*/[1-9][0-9]* late=0/[1-9][0-9]* '
# 改坏了要看得出来：补丁没写；只在每块开头写，写回之前没写
regs nopatch 16000 'SKIP info=corrupt .* say=skip:[0-9]+ where=screen cause=cntl4 fix=none other=[a-z]+ bad=plant.fix' GH_FAKE=nopatch
hast nopatch '^GPU tiles.plant SKIP info=useless raw=([0-9]+)/\1 fix=([0-9]+)/\2 '
hast nopatch '^GPU tiles.hit1.reg SKIP hole=([0-9]+)/\1 spill=0 store=(([0-9]+)/\3|none) read=ok c4=1'
regs headonly 16000 'SKIP info=corrupt .* say=skip:[0-9]+ where=screen cause=cntl4 fix=(none|partly) other=[a-z]+ bad=plant.fix' GH_FAKE=headonly,midbin
hast headonly '^GPU tiles.plant SKIP info=(useless|partly) raw=([0-9]+)/\2 fix=[1-9][0-9]*/[0-9]+ '
# 显卡空下来一会就断电，留的 1 没了（手机上多半是这样）：旁边那个不停地画，照样要分出胜负
regs idle 16000 "PASS info=clean ok=3/3 .* $CURED other=none\$" GH_IDLE=300
hast idle '^GPU tiles.plant PASS info=proven raw=([1-9][0-9]+)/\1 fix=0/[1-9][0-9]+ '
regs idlebad 16000 'SKIP info=corrupt .* cause=cntl4 fix=none ' GH_IDLE=300 GH_FAKE=nopatch
# 最后一次写 0 以后、写回以前又被高优先级的改成 1：改过的顶住了开头的 1，可是没有全好。要说得出是这一点空当
regs late 16000 "SKIP info=corrupt ok=2/3 .* $CURED other=gap bad=long.busy\$" GH_FAKE=late
hast late '^GPU tiles.long.busy SKIP info=corrupt .* mid=0/[1-9][0-9]* '
# 留的 1 自己变回去了：没改过的、改过的都没坏，不能当成改好了
regs heals 16000 'SKIP info=partial ok=3/3 .* cause=healed fix=untested other=none$' GH_FAKE=heals
hast heals '^GPU tiles.plant SKIP info=healed raw=0/0 fix=0/0 lost=[1-9][0-9]*/[1-9][0-9]* '
regs heals3 16000 "SKIP info=partial ok=3/3 .* cause=healed fix=untested other=none\$|^GPU tiles.texels PASS info=clean .* $CURED" GH_FAKE=heals3
hast heals3 '^GPU tiles.plant (SKIP info=healed|PASS info=proven) raw=([0-9]+)/\2 fix=0/[0-9]+ lost=[1-9]'
# 留着 1 也不坏（坏的是另一个寄存器，平时没人动它）
regs harmless 16000 'SKIP info=partial ok=3/3 .* cause=not_cntl4 fix=untested other=none$' GH_BAD=8999:1
# 抄来的不对、驱动不认得抄寄存器的编号：说不出，不能算改好
regs badnote 16000 'SKIP info=partial .* cause=unknown fix=untested other=none$' GH_FAKE=badnote
regs nonote 16000 'SKIP info=partial .* cause=unknown fix=untested other=none$' GH_FAKE=nonote
hast nonote '^GPU tiles.regs SKIP read=none .*cmp=0$'
# 漏的时候还弄坏了画过的：不是那种坏法，对照不成立
regs odd 16000 'SKIP info=partial .* cause=mixed fix=untested other=none$' GH_FAKE=skipodd
# 改好了，可是写回去以后自己画还坏：另有原因。看得出是哪个寄存器就说，看不出就不说
regs other 20000 "SKIP info=corrupt ok=2/3 .* say=skip:[0-9]+ where=screen $CURED other=(reg:8815|unknown) bad=long\$" GH_BAD=8815:5,88f0:1 GH_LEAK=30
hast other '^GPU tiles.regs SKIP read=ok .* diff=8815:5>0:[0-9]+$'
# 有个寄存器碰巧一起变：说不出是哪个
regs chance 20000 "SKIP info=corrupt ok=2/3 .* $CURED other=unknown bad=long\$" GH_BAD=8815:5,88f0:1 GH_ALSO=88e8:5 GH_LEAK=30
regs again 20000 "SKIP info=corrupt ok=2/3 .* $CURED other=unknown bad=long\$" GH_SKIP=30
hast again '^GPU tiles.back PASS info=ok '
# 留 1 的那个、没改过的那个、写回 0 的那个卡死：别的照测；没写回去的要说
regs planthang 16000 'SKIP info=partial .* cause=untested fix=untested other=none left=plant.fix/long.busy$' GH_FAKE=planthang
hast planthang '^GPU tiles.plant SKIP info=skip reason=no_planter '
regs rawhang 16000 'SKIP info=partial .* cause=untested fix=untested other=none left=plant.fix$' GH_FAKE=rawhang
hast rawhang '^GPU tiles.plant SKIP info=skip reason=raw_stopped '
hast rawhang '^GPU tiles.back PASS info=ok '
regs pokestuck 16000 "PASS info=clean .* $CURED other=none\$" GH_FAKE=pokestuck
hast pokestuck '^GPU tiles.back SKIP info=failed '
MORE=(--vmbuf)
regs vmside 16000 "PASS info=clean ok=3/3 .* $CURED other=none\$"

# 大半屏坏：坏了当场查的，每一种毛病要落在该落的那一行（texels.h 的 tx_look；毛病见 fake-hal.c 的 big*）
big() { # <毛病> <期望的 say> <期望的 .look 行> [期望的第一行]
  run "texels-$1" 0 "^GPU tiles.texels SKIP info=corrupt .* say=$2:[0-9]+ where=" 5 env GH_FAKE="$1" "${LONG[@]}" 20000
  hast "$1" "^GPU tiles.hit1 SKIP info=corrupt cell=[a-z.]+ .* say=($2) ${4:-fence=ready wait=[0-9]+ head=ok tail=ok$}"
  hast "$1" "^GPU tiles.hit1.look SKIP $3$"
}
B=1866240 # 1296x1440：上面那一整块
R=row=1296/1296/1296 # 头一个坏的那一行：头一眼 / 马上重读 / 只刷这一行的 CPU 缓存以后
big bigwrote wrote "first=$B $R now=$B soon=$B later=$B inval=$B idle=$B gpu=$B cpu2=$B ref=same redraw=0 tails=ok/ok/ok/ok"
hast bigwrote "^GPU tiles.hit1.pix SKIP bad=$B up=$B low=0 rows=0-1439 map=0001ffff prev=0 zero=$B clear=0 bin=0 other=0 at=0:0 got=00000000 want=ff[0-9a-f]{6}$"
hast bigwrote '^GPU tiles.(plant.fix|long|long.busy) SKIP info=corrupt .* hits=[1-9][0-9]* bad_frames=[1-9][0-9]* .*say=wrote:[1-9][0-9]* .*where=screen .* pics=ok'
big biglate late "first=$B $R now=[0-9]+ soon=[0-9]+ later=0 inval=0 idle=0 gpu=0 cpu2=0 ref=same redraw=0 tails=ok/ok/ok/ok"
C=$((B - 1296 - 48)) # 只刷了一行（刷的长度凑成 256 字节的整倍数，多带了 48 个像素），别的还是旧的
big bigcache cache "first=$B row=1296/1296/0 now=$C soon=$C later=$C inval=0 idle=0 gpu=0 cpu2=0 ref=same redraw=0 tails=ok/ok/ok/ok"
# 旧缓存被测试自己抄图挤掉了：马上就好，也不能说成「数据晚到」
big bigevict cache "first=$B row=1296/1296/0 now=0 soon=0 later=0 inval=0 idle=0 gpu=0 cpu2=0 ref=same redraw=0 tails=ok/ok/ok/ok"
big bigidle idle "first=$B $R now=$B soon=$B later=$B inval=$B idle=0 gpu=0 cpu2=0 ref=same redraw=0 tails=ok/ok/ok/ok"
# GPU 抄出来是好的：抄完 CPU 看着还坏才是映射，也好了就是那一抄把它写到了内存
big bigmap map "first=$B $R now=$B soon=$B later=$B inval=$B idle=$B gpu=0 cpu2=$B ref=same redraw=0 tails=ok/ok/ok/ok"
big bigflush flush "first=$B $R now=$B soon=$B later=$B inval=$B idle=$B gpu=0 cpu2=0 ref=same redraw=0 tails=ok/ok/ok/ok"
big bigcut cut "first=$B $R now=$B soon=$B later=$B inval=$B idle=$B gpu=$B cpu2=$B ref=same redraw=0 tails=no/no/no/no" 'fence=ready wait=[0-9]+ head=ok tail=no$'
big bigdraw draw "first=$B $R now=$B soon=$B later=$B inval=$B idle=$B gpu=$B cpu2=$B ref=same redraw=$B tails=ok/ok/ok/ok"
big bigref ref "first=$B $R now=$B soon=$B later=$B inval=$B idle=$B gpu=$B cpu2=$B ref=diff redraw=0 tails=ok/ok/ok/ok"
big bigearly early 'first=[0-9]+ .* idle=0 gpu=0 cpu2=0 ref=same redraw=0 tails=no/.*/ok' 'fence=busy wait=[0-9]+ head=(ok|no) tail=no$'
# 只有不写标记的那些批坏：现场全是没写标记的
big bigbare '[a-z]+' "first=$B $R .*tails=none" 'fence=ready wait=[0-9]+ head=none tail=none$'
! grep -qE '^GPU tiles.hit[1-6] .* head=(ok|no) ' "$OUT/texels-bigbare.txt" || fail "texels-bigbare：写了标记的也算坏了"
# 第一个坏点在底色上，图也坏了：不能说图是好的
run texels-bigpics 0 '^GPU tiles.(plant.fix|long|long.busy) SKIP info=corrupt .* where=screen .* pics=[1-9][0-9]*' 5 env GH_FAKE=bigpics "${LONG[@]}" 20000
# 查到一半卡死：前面看到的照样要报，还要说停在哪一步
# 时间给长些：到第 7 帧才坏，机器忙的时候 20 秒里每轮只够画 6 帧
run texels-bighang 0 '^GPU tiles.texels SKIP info=corrupt ' 5 env GH_FAKE=bighang "${LONG[@]}" 32000
hast bighang '^GPU tiles.hit1 SKIP info=corrupt cell=plant.fix .* say=unsure .* tail=ok cut_at=idle$'
hast bighang "^GPU tiles.hit1.pix SKIP bad=$B "
hast bighang "^GPU tiles.hit1.look SKIP first=$B $R now=$B soon=$B later=$B inval=$B idle=none gpu=none cpu2=none ref=none redraw=none tails=ok/ok/ok/none$"
hast bighang '^GPU tiles.plant.fix SKIP info=corrupt .* then=(hang|skip)'
# 只坏一次：查得出，不许说改法有用
run texels-bigonce 0 '^GPU tiles.texels SKIP info=corrupt ok=2/3 .* say=wrote:1 where=screen cause=unknown fix=untested other=(none|odd) bad=[a-z.]+$' 5 env GH_SEED="$(mktemp "$OUT/seed.XXXXXX")" GH_FAKE=bigonce "${LONG[@]}" 20000
# 画面是对的，尾标记没到：不算坏，但要数出来
long bigtail bigtail 20000 'SKIP info=partial ok=3/3 .* early=[1-9][0-9]* '
# 驱动没有写标记的扩展：照样查，说不出是早还是晚
long nomarker biglate,nomarker 20000 'SKIP info=corrupt .* say=healed:[0-9]+ where='
hast nomarker '^GPU tiles.hit1 SKIP .* head=none tail=none$'

# 平时那一遍：和对照表合起来不超过它那 4.5 秒
run texels-default 0 '^GPU tiles.texels (PASS info=clean ok=4/4|SKIP info=partial|SKIP reason=time)' 14 env GH_FAKE=none "${HAL[@]}" --frames 5 --other "$LAVAPIPE"
awk '/^GPU tiles.(matrix|texels) /{ for (i = 4; i <= NF; i++) if ($i ~ /^ms=/) t += substr($i, 4) } END { exit t > 5200 }' "$OUT/texels-default.txt" || fail "texels-default：对照表加字形图超时"
# 分块快不快（speed.h，--speed-only）：时间戳由假驱动说了算（GH_SPEED，微秒），看它报的对不对。真快真慢这里量不出来
SPEED=("${HAL[@]}" --timeout 5 --speed-only --size 180x396 --speed-ms)
hasp() { grep -qE "$2" "$OUT/speed-$1.txt" || { fail "speed-$1：没有 /$2/"; cat "$OUT/speed-$1.txt" >&2; }; }
# 机器忙的时候画不满六轮，五轮以上就够。两边每轮都更慢（越测越热）：每轮自己比，还是看得出来
run speed-heat 0 '^GPU speed PASS info=ok list=fast:(29|30|31) shade=same blur=slow:(19|20|21) size=180x396 target=linear bins=1x1 pass=54/0 rounds=[56] ' 1 \
  env GH_SPEED=7000:10000,6000:6100,1200:1000 GH_HEAT=5 GH_MHZ=700:900 "${SPEED[@]}" 6000
hasp heat '^GPU speed.list.busy PASS say=fast gain=(29|30|31) noise=[0-3] gm=7\.[0-9]+/[78]\.[0-9]+ sys=1[01]\.[0-9]+/1[12]\.[0-9]+ frames=[0-9]+/[0-9]+ over=[0-9]+/[1-9][0-9]* rounds=[56] mhz=700/900$'
hasp heat '^GPU speed.list.busy.by PASS gm=7\.0[0-9],[0-9.,]+ sys=10\.[0-9]+,[0-9.,]+$'
hasp heat '^GPU speed.blur.paced PASS say=slow gain=-(19|20|21) '
# 分块的一轮快一轮慢，晃得比差别大：不许说谁快。差别够大的照样说
run speed-swing 0 '^GPU speed PASS info=ok list=unsure shade=fast:[0-9]+ blur=' 1 env GH_SPEED=10000:10000,6000:10000,1200:1000 GH_SWING=12 "${SPEED[@]}" 6000
! grep -q mhz= "$OUT/speed-swing.txt" || fail "speed-swing：读不到频率还写了 mhz"
# 用户填的调试词一个也不带。时间戳是软件渲染真跑的：只看走得完，不看谁快。带 ASan，调试词填得特别长
run speed-real 0 '^GPU speed PASS info=(ok|partial) ' 1 env TU_DEBUG="$(printf 'nobin,%.0s' {1..60})" LD_PRELOAD="$(gcc -print-file-name=libasan.so) $OUT/fake.so" GH_REAL="$LAVAPIPE" ASAN_OPTIONS=detect_leaks=0 \
  "$OUT/gpu-hello.asan" "$OUT/fake.so" --speed-only --size 180x396 --speed-ms 6000
# 用户填着的词不许带进去：填了 sysmem、flushall 这些也和没填一样（speedenv = 谁带了就崩）
run speed-user 0 '^GPU speed PASS info=ok list=fast:(29|30|31) .* pass=54/0 ' 1 env TU_DEBUG=sysmem,flushall,syncdraw,noubwc,nocntl4 TU_RB_POKE=88f0:1 GH_FAKE=speedenv GH_SPEED=7000:10000,6000:6100,1200:1000 "${SPEED[@]}" 6000
# 比不了的：说清为什么，不算 FAIL
run speed-mixed 0 '^GPU speed SKIP reason=mixed pass=[1-9][0-9]*/[1-9][0-9]*,0/54 rounds=[56] ms=[0-9]+$' 1 env GH_FAKE=speedmixed GH_SPEED=7000:10000,6000:6100,1200:1000 "${SPEED[@]}" 6000
hasp mixed '^GPU speed.list.busy PASS say=fast '
run speed-nots 0 '^GPU speed SKIP reason=no_timestamp mode=gmem$' 1 env GH_FAKE=speednots "${SPEED[@]}" 2000
run speed-nogmem 0 '^GPU speed SKIP reason=not_gmem mode=gmem$' 1 env GH_FAKE=nogmem "${SPEED[@]}" 2000
run speed-other 0 '^GPU speed SKIP reason=not_turnip mode=gmem$' 1 "$OUT/gpu-hello" "$LAVAPIPE" --speed-only --speed-ms 2000
run speed-nodevice 1 '^GPU speed FAIL .*err=init_failed mode=gmem$' 1 env GH_FAKE=nodevice "${SPEED[@]}" 2000
run speed-nofile 1 '^GPU speed FAIL err=[^ ]+ mode=gmem$' 1 "$OUT/gpu-hello" "$OUT/nothere.so" --speed-only
# 画到一半出事：说清是哪种画法、画到哪，已经量到的照样写
run speed-hang 1 '^GPU speed FAIL err=hang mode=gmem when=[a-z]+\.(busy|paced)( list=[a-z:0-9]+ shade=[a-z:0-9]+ blur=[a-z:0-9]+)?$' 1 env GH_FAKE=speedhang "${SPEED[@]}" 4000
run speed-crash 1 '^GPU speed FAIL err=crash signal=11 mode=gmem when=[a-z]+\.(busy|paced)( list=[a-z:0-9]+ shade=[a-z:0-9]+ blur=[a-z:0-9]+)?$' 1 env GH_FAKE=speedcrash "${SPEED[@]}" 4000
run speed-lost 1 '^GPU speed FAIL .*err=device_lost mode=gmem when=[a-z]+\.(busy|paced)( list=[a-z:0-9]+ shade=[a-z:0-9]+ blur=[a-z:0-9]+)?$' 1 env GH_FAKE=speedlost "${SPEED[@]}" 4000
hasp hang '^GPU speed.list.busy (SKIP say=few|PASS say=[a-z]+) '
unset GH_TURNIP
for a in "" "--frames 0 x.so" "x.so --frames" "x.so y.so" "x.so --what" "x.so --size 10x10" "x.so --speed-ms 5"; do
  rc=0
  # shellcheck disable=SC2086
  "$OUT/gpu-hello" $a >"$OUT/usage.txt" 2>/dev/null || rc=$?
  [ "$rc" = 64 ] && [ ! -s "$OUT/usage.txt" ] || fail "参数「$a」：退出码 $rc，应为 64"
done
[ "$FAILED" = 0 ] && echo "全部通过" || echo "有失败" >&2
exit "$FAILED"
