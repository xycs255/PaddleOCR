# vmgfx：gfxstream 主机端渲染器 + goldfish pipe 服务。
#   云端：cmake -S android/gfx -B <build> -DGFXSTREAM_SRC=<gfxstream 源码> -DVMGFX_MAIN=ON   → 独立程序 vmgfx
#   手机：同样用 NDK 工具链编，得到 libvmgfx.so（App 用 JNI 调）
cmake_minimum_required(VERSION 3.20)
project(vmgfx C CXX)
set(CMAKE_CXX_STANDARD 20)
set(GFXSTREAM_SRC "" CACHE PATH "gfxstream 源码目录（build.sh 会钉住版本并下载）")
option(VMGFX_MAIN "编成独立程序（云端测试用）" OFF)

if(ANDROID)
  include_directories(BEFORE SYSTEM ${CMAKE_CURRENT_SOURCE_DIR}/shim)
  # bionic 的 libc 自带 pthread 和 rt，gfxstream 按桌面 Linux 写的 -lpthread -lrt 换成空目标
  add_library(rt INTERFACE)
  # 有的地方直接写了 -lpthread：给链接器一个空的 libpthread.a
  set(VMGFX_STUBLIB ${CMAKE_CURRENT_BINARY_DIR}/stublib)
  file(MAKE_DIRECTORY ${VMGFX_STUBLIB})
  execute_process(COMMAND ${CMAKE_AR} rc ${VMGFX_STUBLIB}/libpthread.a)
  link_directories(${VMGFX_STUBLIB})
endif()
add_subdirectory(${GFXSTREAM_SRC} gfxstream EXCLUDE_FROM_ALL)

if(VMGFX_MAIN)
  add_executable(vmgfx vmgfx.cpp ${GFXSTREAM_SRC}/host/render_api.cpp)
  target_compile_definitions(vmgfx PRIVATE VMGFX_MAIN)
else()
  add_library(vmgfx SHARED vmgfx.cpp vmgfx_jni.cpp ${GFXSTREAM_SRC}/host/render_api.cpp)
  target_link_libraries(vmgfx PRIVATE log android)
endif()
target_link_libraries(vmgfx PRIVATE gfxstream_backend_static)
