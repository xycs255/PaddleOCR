plugins {
  id("com.android.application") version "9.5.3" apply false
  // AGP 9 自带 Kotlin 支持，这里只是把 Kotlin 插件版本定下来（和 miuix 0.9.5 用的 2.5.0 一致）
  id("org.jetbrains.kotlin.android") version "2.5.0" apply false
  id("org.jetbrains.kotlin.plugin.compose") version "2.5.0" apply false
}
