package com.xycs.vmbench

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 读文件、问系统（binder）在哪个线程做；单测里换成 Dispatchers.Unconfined，一画就有结果 */
object UiIo {
  var dispatcher: CoroutineContext = Dispatchers.IO
}

/**
 * 组合里要用、但得读文件或问系统的东西：在后台算，算好了再重画。keys 变了重算（跟着引擎走的把 AppState.tick 也放进 keys），
 * 重算时先留着上一次的结果。还没算好、算的时候出错都是 initial。不要在组合里直接读文件、stat、列目录、调系统服务。
 */
@Composable
fun <T> rememberOff(initial: T, vararg keys: Any?, load: () -> T): T {
  var v by remember { mutableStateOf(initial) }
  LaunchedEffect(*keys) {
    v = withContext(UiIo.dispatcher) {
      try {
        load()
      } catch (e: Exception) {  // 文件刚被删、系统不答：当作还不知道
        initial
      }
    }
  }
  return v
}
