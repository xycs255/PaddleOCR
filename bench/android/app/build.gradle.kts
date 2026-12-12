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

android {
  namespace = "com.xycs.vmbench"
  compileSdk = 36
  ndkVersion = ndkVersion

  defaultConfig {
    applicationId = "com.xycs.vmbench"
    minSdk = 23
    targetSdk = 36
    versionCode = 102
    versionName = "102"
    ndk { abiFilters += "arm64-v8a" }
  }

  // src/uml/ 由 ../uml/build.sh 生成（用户态内核 libuml.so 和虚拟机磁盘），没生成时 App 里「启动虚拟机内核」会提示缺文件
  sourceSets {
    getByName("main") {
      jniLibs.directories.add(jniOut.get().asFile.path)
      jniLibs.directories.add("src/uml/jniLibs")
      assets.directories.add("src/uml/assets")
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

tasks.named("preBuild") { dependsOn(buildVmbench) }
