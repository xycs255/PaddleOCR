// 测试程序本身（vmbench.c）用 NDK 编成可执行文件，改名 libvmbench.so 放进 APK：
// 安卓只允许 App 执行自己 native 库目录里的文件，虚拟机内核将来也是这样启动的。

import java.util.Properties

plugins { id("com.android.application") }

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
    versionCode = 1
    versionName = "1"
    ndk { abiFilters += "arm64-v8a" }
  }

  sourceSets { getByName("main") { jniLibs.directories.add(jniOut.get().asFile.path) } }

  // 解压到 nativeLibraryDir，才能当程序执行
  packaging { jniLibs { useLegacyPackaging = true } }

  lint { checkReleaseBuilds = false }

  buildTypes { release { isMinifyEnabled = false; signingConfig = signingConfigs.getByName("debug") } }
}

tasks.named("preBuild") { dependsOn(buildVmbench) }
