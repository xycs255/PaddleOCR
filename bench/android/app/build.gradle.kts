// 测试程序本身（vmbench.c）用 NDK 编成可执行文件，改名 libvmbench.so 放进 APK：
// 安卓只允许 App 执行自己 native 库目录里的文件，虚拟机内核将来也是这样启动的。

import java.util.Properties

plugins {
  id("com.android.application")
  id("org.jetbrains.kotlin.plugin.compose")
}

val sdkDir: String =
  System.getenv("ANDROID_HOME")
    ?: Properties()
      .apply { rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) } }
      .getProperty("sdk.dir")
    ?: "/opt/android-sdk"
val ndkVersion = "30.0.16248370"
val jniOut = layout.buildDirectory.dir("generated/vmbench-jni")

val buildVmbench =
  tasks.register<Exec>("buildVmbench") {
    val src = rootProject.file("../native/vmbench.c")
    val host = if (System.getProperty("os.name").startsWith("Mac")) "darwin-x86_64" else "linux-x86_64"
    val clang = "$sdkDir/ndk/$ndkVersion/toolchains/llvm/prebuilt/$host/bin/aarch64-linux-android23-clang"
    val out = jniOut.get().file("arm64-v8a/libvmbench.so").asFile
    inputs.file(src)
    outputs.file(out)
    doFirst { out.parentFile.mkdirs() }
    commandLine(clang, "-O2", "-Wall", "-Wno-missing-field-initializers", "-fPIE", "-pie", "-s", "-o", out.path, src.path)
  }

// GPU 直通 G0A 探路（docs/gpu-passthrough.md 第 14 节）：子进程探针（可执行文件，同 vmbench 的做法）和进程内探针（JNI 库）。
// 源文件没有时跳过（onlyIf），Java 侧容忍二进制不存在。这里不加 -Werror：NDK 升级后新警告不该让整个构建挂掉；-Werror 只在 bench/native/check-gpuprobe.sh 里
fun ndkClang(api: Int): String {
  val host = if (System.getProperty("os.name").startsWith("Mac")) "darwin-x86_64" else "linux-x86_64"
  return "$sdkDir/ndk/$ndkVersion/toolchains/llvm/prebuilt/$host/bin/aarch64-linux-android$api-clang"
}

val buildKgslprobe =
  tasks.register<Exec>("buildKgslprobe") {
    val src = rootProject.file("../native/kgslprobe.c")
    val hdr = rootProject.file("../native/kgsl_uapi_min.h")
    val out = jniOut.get().file("arm64-v8a/libkgslprobe.so").asFile
    onlyIf { src.exists() }
    inputs.files(src, hdr)
    outputs.file(out)
    doFirst { out.parentFile.mkdirs() }
    commandLine(ndkClang(23), "-O2", "-Wall", "-Wextra", "-fPIE", "-pie", "-s", "-o", out.path, src.path)
  }

val buildGpuprobe =
  tasks.register<Exec>("buildGpuprobe") {
    val src = rootProject.file("../native/gpuprobe_jni.c")
    val hdr = rootProject.file("../native/kgsl_uapi_min.h")
    val out = jniOut.get().file("arm64-v8a/libgpuprobe.so").asFile
    onlyIf { src.exists() }
    inputs.files(src, hdr)
    outputs.file(out)
    doFirst { out.parentFile.mkdirs() }
    commandLine(ndkClang(29), "-O2", "-Wall", "-Wextra", "-shared", "-fPIC", "-fvisibility=hidden", "-s", "-o", out.path, src.path, "-llog", "-ldl")
  }

val buildGputrace =
  tasks.register<Exec>("buildGputrace") {
    val src = rootProject.file("../native/gputrace_jni.c")
    val core = rootProject.file("../native/gputrace_core.h")
    val hdr = rootProject.file("../native/kgsl_uapi_min.h")
    val g0c = listOf("gputrace_g0c.h", "gputrace_g0c_gl.h", "gputrace_g0c_vk.h", "gputrace_spv.h").map { rootProject.file("../native/$it") }
    val out = jniOut.get().file("arm64-v8a/libgputrace.so").asFile
    onlyIf { src.exists() }
    inputs.files(src, core, hdr)
    inputs.files(g0c)
    outputs.file(out)
    doFirst { out.parentFile.mkdirs() }
    commandLine(ndkClang(29), "-O2", "-Wall", "-Wextra", "-shared", "-fPIC", "-fvisibility=hidden", "-s", "-o", out.path, src.path, "-llog", "-ldl")
  }

// G0C：lib.abi 静态分析（可执行，经 ProcessBuilder 起）
val buildGpuabi =
  tasks.register<Exec>("buildGpuabi") {
    val src = rootProject.file("../native/gpuabi.c")
    val hdr = rootProject.file("../native/abi_intro.h")
    val out = jniOut.get().file("arm64-v8a/libgpuabi.so").asFile
    onlyIf { src.exists() }
    inputs.files(src, hdr)
    outputs.file(out)
    doFirst { out.parentFile.mkdirs() }
    commandLine(ndkClang(23), "-O2", "-Wall", "-Wextra", "-fPIE", "-pie", "-s", "-o", out.path, src.path)
  }

// G0C：QTI mapper handle 序列化 / 变异 / 导入（JNI，:gpuqti 进程里加载）
val buildGpuqti =
  tasks.register<Exec>("buildGpuqti") {
    val src = rootProject.file("../native/gpuqti_jni.c")
    val core = rootProject.file("../native/gpuqti_core.h")
    val out = jniOut.get().file("arm64-v8a/libgpuqti.so").asFile
    onlyIf { src.exists() }
    inputs.files(src, core)
    outputs.file(out)
    doFirst { out.parentFile.mkdirs() }
    commandLine(ndkClang(29), "-O2", "-Wall", "-Wextra", "-shared", "-fPIC", "-fvisibility=hidden", "-s", "-o", out.path, src.path, "-llog", "-ldl")
  }

android {
  namespace = "com.xycs.vmbench"
  compileSdk = 36
  ndkVersion = ndkVersion

  defaultConfig {
    applicationId = "com.xycs.vmbench"
    minSdk = 23
    targetSdk = 36
    versionCode = 124
    versionName = "124"
    ndk { abiFilters += "arm64-v8a" }
  }

  // src/uml/ 由 ../uml/build.sh 生成（用户态内核 libuml.so 和虚拟机磁盘），没生成时 App 里「启动虚拟机内核」会提示缺文件
  sourceSets {
    getByName("main") {
      jniLibs.directories.add(jniOut.get().asFile.path)
      jniLibs.directories.add("src/uml/jniLibs")
      assets.directories.add("src/uml/assets")
      // 远程实验室核心（纯 JDK，package com.xycs.vmbench.lab）：和 bench/android/lab/check-lab.sh 编的是同一份源码
      java.srcDir("../lab/src")
    }
  }

  // 解压到 nativeLibraryDir，才能当程序执行
  packaging { jniLibs { useLegacyPackaging = true } }

  buildFeatures { compose = true }

  lint { checkReleaseBuilds = false }

  testOptions { unitTests { isIncludeAndroidResources = true } }

  buildTypes { release { isMinifyEnabled = false; signingConfig = signingConfigs.getByName("debug") } }
}

// 导入系统镜像时解 .xz（GSI 常见的压缩格式；安卓自带 zip 和 gzip，没有 xz）
dependencies {
  implementation("org.tukaani:xz:1.10")
  // 导入 .7z / .tar / .lz4 / .bz2 的 GSI（7z 里的 LZMA2 也靠上面的 xz 解）
  implementation("org.apache.commons:commons-compress:1.27.1")
  // 界面（v83 起）：Compose + miuix（HyperOS 风格的组件库）
  implementation("top.yukonga.miuix.kmp:miuix-android:0.8.8")
  implementation("androidx.activity:activity-compose:1.12.2")
  // 界面截图测试（Robolectric 原生绘图，云端没有能跑 arm64 安卓的模拟器）：./gradlew testDebugUnitTest，图在 app/build/ui-shots
  testImplementation("junit:junit:4.13.2")
  testImplementation("org.robolectric:robolectric:4.16.1")
}

tasks.named("preBuild") { dependsOn(buildVmbench, buildKgslprobe, buildGpuprobe, buildGputrace, buildGpuabi, buildGpuqti) }
