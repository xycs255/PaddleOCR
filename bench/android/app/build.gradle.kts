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

// 性能探针（开发者选项）：可执行，经 ProcessBuilder 起；电脑上的检查是 bench/native/check-kperf.sh。
// api 29：线程变量要用真的 TLS（内核里也是），再低的 clang 会换成函数调用，量出来的不对；App 里安卓 10 以下不给用
val buildKperf =
  tasks.register<Exec>("buildKperf") {
    val src = rootProject.file("../native/kperf.c")
    val out = jniOut.get().file("arm64-v8a/libkperf.so").asFile
    inputs.files(src)
    outputs.file(out)
    doFirst { out.parentFile.mkdirs() }
    commandLine(ndkClang(29), "-O2", "-Wall", "-Wextra", "-fPIE", "-pie", "-s", "-o", out.path, src.path)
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

// 虚拟机里的剪贴板助手（../vmclip，跑在客户机的 app_process 里，不是 App 的一部分）：javac → d8 → assets/vmclip.jar
val androidJar = "$sdkDir/platforms/android-36/android.jar"
val vmclipOut = layout.buildDirectory.dir("generated/vmclip-assets")

val compileVmclip =
  tasks.register<JavaCompile>("compileVmclip") {
    source(rootProject.fileTree("vmclip/src") { include("**/*.java") })
    classpath = files(androidJar)
    destinationDirectory.set(layout.buildDirectory.dir("vmclip/classes"))
    sourceCompatibility = "11"
    targetCompatibility = "11"
    options.encoding = "UTF-8"
    options.compilerArgs.add("-Xlint:-options")
  }

val buildVmclip =
  tasks.register<JavaExec>("buildVmclip") {
    // 直接跑 d8.jar，不用 build-tools 里的 d8 脚本：那个要 PATH 里有 java
    val tools = File(sdkDir, "build-tools").listFiles().orEmpty().filter { File(it, "lib/d8.jar").exists() && it.name.substringBefore('.').toIntOrNull() != null }
    val d8 = tools.maxByOrNull { it.name.substringBefore('.').toInt() }
    val classes = files(compileVmclip.flatMap { it.destinationDirectory }).asFileTree.matching { include("**/*.class") }
    val out = vmclipOut.get().file("vmclip.jar").asFile
    inputs.files(classes)
    outputs.file(out)
    classpath = files(listOfNotNull(d8).map { File(it, "lib/d8.jar") })
    mainClass.set("com.android.tools.r8.D8")
    argumentProviders.add(CommandLineArgumentProvider {
      listOf("--release", "--min-api", "26", "--lib", androidJar, "--output", out.path) + classes.files.map { it.path }.sorted()
    })
    doFirst { out.parentFile.mkdirs() }
  }

android {
  namespace = "com.xycs.vmbench"
  // miuix 0.9.5 的 aar 写着最低要 37.2
  compileSdk { version = release(37) { minorApiLevel = 2 } }
  ndkVersion = ndkVersion

  defaultConfig {
    applicationId = "com.xycs.vmbench"
    minSdk = 24
    targetSdk = 36
    versionCode = 180
    versionName = "180"
    ndk { abiFilters += "arm64-v8a" }
  }

  // src/uml/ 由 ../uml/build.sh 生成（用户态内核 libuml.so 和虚拟机磁盘），没生成时 App 里「启动虚拟机内核」会提示缺文件
  sourceSets {
    getByName("main") {
      jniLibs.directories.add(jniOut.get().asFile.path)
      jniLibs.directories.add("src/uml/jniLibs")
      assets.directories.add("src/uml/assets")
      assets.directories.add(vmclipOut.get().asFile.path)
      // 远程实验室核心（纯 JDK，package com.xycs.vmbench.lab）：和 bench/android/lab/check-lab.sh 编的是同一份源码
      java.srcDir("../lab/src")
      // 「和真机对比」的测试界面：装进虚拟机的 near.apk（near/build.sh）编的是同一份
      java.srcDir("../near/src")
    }
    // 剪贴板助手的逻辑在 JVM 里测（不进 APK）
    getByName("test") { java.srcDir("../vmclip/src") }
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
  // 界面（v181 起）：Compose + miuix 的玻璃组件。怎么用见 android/docs/ui.md。
  // blur 的 minSdk 是 33（AndroidManifest 里 overrideLibrary）：安卓 13 以下一律走实底，见 ui/Glass.kt 的 canBlur
  val miuix = "0.9.5-rc08"
  implementation("top.yukonga.miuix.kmp:miuix-ui-android:$miuix")
  implementation("top.yukonga.miuix.kmp:miuix-preference-android:$miuix")
  implementation("top.yukonga.miuix.kmp:miuix-glass-android:$miuix")
  implementation("top.yukonga.miuix.kmp:miuix-blur-android:$miuix")
  implementation("top.yukonga.miuix.kmp:miuix-squircle-android:$miuix")
  implementation("androidx.activity:activity-compose:1.13.1")
  // 界面截图测试（Robolectric 原生绘图，云端没有能跑 arm64 安卓的模拟器）：./gradlew testDebugUnitTest，图在 app/build/ui-shots
  testImplementation("junit:junit:4.13.2")
  testImplementation("org.robolectric:robolectric:4.16.1")
}

tasks.named("preBuild") { dependsOn(buildVmbench, buildKgslprobe, buildGpuprobe, buildGputrace, buildGpuabi, buildGpuqti, buildKperf, buildVmclip) }
