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
# vmshader.h 挂在翻译层的函数表（GLDispatch）上，它的头文件不在 gfxstream 对外的目录里
include_directories(${GFXSTREAM_SRC}/host/gl/glestranslator/common/include ${GFXSTREAM_SRC}/host/gl/OpenGLESDispatch/include)

set(MEDIA mediadec.cpp mediacodec.cpp mediapaint.cpp)  # 视频硬件解码
if(VMGFX_MAIN)
  add_executable(vmgfx vmgfx.cpp camframe.cpp modem_at.cpp vmbuf_server.cpp vmbuf_ahb.cpp ${MEDIA} ${GFXSTREAM_SRC}/host/render_api.cpp)
  target_compile_definitions(vmgfx PRIVATE VMGFX_MAIN)
else()
  add_library(vmgfx SHARED vmgfx.cpp vmgfx_jni.cpp camframe.cpp modem_at.cpp vmbuf_server.cpp vmbuf_ahb.cpp ${MEDIA} ${GFXSTREAM_SRC}/host/render_api.cpp)
  target_link_libraries(vmgfx PRIVATE log android mediandk)
endif()
target_link_libraries(vmgfx PRIVATE gfxstream_backend_static)
# AhbStorage（补丁加的，只有它的头文件不在 gfxstream 对外的目录里）
target_include_directories(vmgfx PRIVATE ${GFXSTREAM_SRC}/host/gl)

if(VMGFX_MAIN)
  # 云端测试（test/check-gfx.sh）：假的 AHardwareBuffer + 真的渲染器
  add_library(fake_ahb SHARED EXCLUDE_FROM_ALL test/fake_ahb.cpp test/fake_sc.cpp)
  target_link_libraries(fake_ahb PRIVATE -Wl,--no-as-needed -l:libEGL.so.1 -l:libGLESv2.so.2 dl)
  target_include_directories(fake_ahb PRIVATE ${GFXSTREAM_SRC}/third_party/opengl/include)
  add_executable(ahb_gl_test EXCLUDE_FROM_ALL test/ahb_gl_test.cpp vmgfx.cpp camframe.cpp modem_at.cpp vmbuf_server.cpp vmbuf_ahb.cpp ${MEDIA}
                 ${GFXSTREAM_SRC}/host/render_api.cpp)
  target_link_libraries(ahb_gl_test PRIVATE gfxstream_backend_static z)
  target_include_directories(ahb_gl_test PRIVATE ${GFXSTREAM_SRC}/host/gl
    $<TARGET_PROPERTY:gfxstream_backend_static,INCLUDE_DIRECTORIES>
    $<TARGET_PROPERTY:gfxstream-gl-server,INCLUDE_DIRECTORIES>)
  target_compile_definitions(ahb_gl_test PRIVATE $<TARGET_PROPERTY:gfxstream_backend_static,COMPILE_DEFINITIONS>)
  # 直接送手机的合成器：假的 ASurfaceControl，和真的 X 窗口（Xvfb）里老路画出来的比。没有 X 的开发包就没有这个目标
  find_package(X11)
  if(X11_FOUND)
    # 另外两份带检查工具：我们的文件，加上 gfxstream 里送显那两个（自己编一份，排在库的前面）
    foreach(san "" address,undefined thread)
      string(REGEX REPLACE "^(.).*" "_\\1san" name "${san}")  # _asan、_tsan
      set(name present_gl_test${name})
      add_executable(${name} EXCLUDE_FROM_ALL test/present_gl_test.cpp vmgfx.cpp camframe.cpp modem_at.cpp vmbuf_server.cpp vmbuf_ahb.cpp ${MEDIA}
                     ${GFXSTREAM_SRC}/host/render_api.cpp)
      target_link_libraries(${name} PRIVATE gfxstream_backend_static z ${X11_LIBRARIES} dl)
      target_include_directories(${name} PRIVATE ${GFXSTREAM_SRC}/host/gl ${GFXSTREAM_SRC}/host/renderControl_dec
        $<TARGET_PROPERTY:gfxstream_backend_static,INCLUDE_DIRECTORIES>
        $<TARGET_PROPERTY:gfxstream-gl-server,INCLUDE_DIRECTORIES>)
      target_compile_definitions(${name} PRIVATE VMGFX_WINDOW $<TARGET_PROPERTY:gfxstream_backend_static,COMPILE_DEFINITIONS>)
      if(san)
        target_sources(${name} PRIVATE ${GFXSTREAM_SRC}/host/gl/direct_present.cpp ${GFXSTREAM_SRC}/host/gl/post_async.cpp)
        target_compile_options(${name} PRIVATE -g -O1 -fsanitize=${san} -fno-sanitize-recover=all)
        target_link_options(${name} PRIVATE -fsanitize=${san})
      endif()
    endforeach()
  endif()
  # 显示模式表（刷新率）
  add_executable(modes_test EXCLUDE_FROM_ALL test/modes_test.cpp vmgfx.cpp camframe.cpp modem_at.cpp vmbuf_server.cpp vmbuf_ahb.cpp ${MEDIA}
                 ${GFXSTREAM_SRC}/host/render_api.cpp)
  target_link_libraries(modes_test PRIVATE gfxstream_backend_static)
  target_include_directories(modes_test PRIVATE ${GFXSTREAM_SRC}/host/gl ${GFXSTREAM_SRC}/host/renderControl_dec
    $<TARGET_PROPERTY:gfxstream_backend_static,INCLUDE_DIRECTORIES>
    $<TARGET_PROPERTY:gfxstream-gl-server,INCLUDE_DIRECTORIES>)
  target_compile_definitions(modes_test PRIVATE $<TARGET_PROPERTY:gfxstream_backend_static,COMPILE_DEFINITIONS>)
  # 传感器、定位的服务
  add_executable(dev_test EXCLUDE_FROM_ALL test/dev_test.cpp vmgfx.cpp camframe.cpp modem_at.cpp vmbuf_server.cpp vmbuf_ahb.cpp ${MEDIA}
                 ${GFXSTREAM_SRC}/host/render_api.cpp)
  target_link_libraries(dev_test PRIVATE gfxstream_backend_static)
  target_include_directories(dev_test PRIVATE ${GFXSTREAM_SRC}/host/gl
    $<TARGET_PROPERTY:gfxstream_backend_static,INCLUDE_DIRECTORIES>
    $<TARGET_PROPERTY:gfxstream-gl-server,INCLUDE_DIRECTORIES>)
  target_compile_definitions(dev_test PRIVATE $<TARGET_PROPERTY:gfxstream_backend_static,COMPILE_DEFINITIONS>)
  # 手机建不出图形上下文、切不过去、上下文用完：假的 libEGL.so（只在这几个函数上装成手机）+ 真的渲染器（ctx_gl_test，在下面和相机的一起）
  add_library(fake_egl SHARED EXCLUDE_FROM_ALL test/fake_egl.cpp)
  target_link_libraries(fake_egl PRIVATE -Wl,--no-as-needed -l:libEGL.so.1 dl)
  target_include_directories(fake_egl PRIVATE ${GFXSTREAM_SRC}/third_party/opengl/include)
  # 相机的画面、CPU 画的缓冲从虚拟机到显示出来；另外两份带检查工具（只查我们自己的文件，gfxstream 的库没有重编）
  foreach(test cam_gl_test fetch_gl_test ctx_gl_test shader_gl_test)
    foreach(san "" address,undefined thread)
      string(REGEX REPLACE "^(.).*" "_\\1san" name "${san}")  # _asan、_tsan
      set(name ${test}${name})
      add_executable(${name} EXCLUDE_FROM_ALL test/${test}.cpp vmgfx.cpp camframe.cpp modem_at.cpp vmbuf_server.cpp vmbuf_ahb.cpp ${MEDIA}
                     ${GFXSTREAM_SRC}/host/render_api.cpp)
      target_link_libraries(${name} PRIVATE gfxstream_backend_static dl)
      target_include_directories(${name} PRIVATE ${GFXSTREAM_SRC}/host/gl ${GFXSTREAM_SRC}/host/gl/gles2_dec ${GFXSTREAM_SRC}/host/renderControl_dec
        $<TARGET_PROPERTY:gfxstream_backend_static,INCLUDE_DIRECTORIES>
        $<TARGET_PROPERTY:gfxstream-gl-server,INCLUDE_DIRECTORIES>)
      target_compile_definitions(${name} PRIVATE $<TARGET_PROPERTY:gfxstream_backend_static,COMPILE_DEFINITIONS>)
      if(san)
        target_compile_options(${name} PRIVATE -g -O1 -fsanitize=${san} -fno-sanitize-recover=all)
        target_link_options(${name} PRIVATE -fsanitize=${san})
      endif()
    endforeach()
  endforeach()
endif()
