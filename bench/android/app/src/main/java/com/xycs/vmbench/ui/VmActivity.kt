package com.xycs.vmbench

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.KeyEvent
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect

/**
 * 虚拟机管理器（v83 起的唯一入口）：虚拟手机列表、新建、详情、画面、设置。界面是 Compose（新样稿），
 * 运行虚拟机的部分在 {@link VmEngine}。
 */
class VmActivity : ComponentActivity(), Host, VmEngine.Listener {

  private var pickCb: ((Uri) -> Unit)? = null
  private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
    val cb = pickCb
    pickCb = null
    if (uri != null && cb != null) cb(uri)
  }
  private var pickManyCb: ((List<Uri>) -> Unit)? = null
  private val pickerMany = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
    val cb = pickManyCb
    pickManyCb = null
    if (uris.isNotEmpty() && cb != null) cb(uris)
  }
  private var createCb: ((Uri) -> Unit)? = null
  // 类型写死 octet-stream：写成 zip 之类，有的文件管理器会自作主张给名字补后缀
  private val creator = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
    val cb = createCb
    createCb = null
    if (uri != null && cb != null) cb(uri)
  }
  private val notifPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

  override fun onCreate(state: Bundle?) {
    CrashLog.install(this)
    enableEdgeToEdge()
    super.onCreate(state)
    // 上次被杀时远程实验室没还原的三个选项在这里回滚（没有日志就什么也不做）
    com.xycs.vmbench.labapp.engine.PrefGuard.recover(applicationContext)
    engine = VmEngine.get(this)
    // 记下这部手机的屏幕（客户机尺寸跟着它走）：必须在 startRoute 之前，那里可能马上开机
    VmStore.recordDisplay(this)
    AppState.host = this
    AppState.loadTheme(engine.store.prefs().getInt("theme", 0))
    engine.addListener(this)
    if (state == null) startRoute(intent)
    applyKeepOn()
    setContent { Root() }
    if (state == null) CrashLog.showIfAny(this)
  }

  /** 旋转 / 换显示大小：不重建 Activity（manifest 的 configChanges）。重新记一下屏幕（渲染器起了之后只写 prefs，下个进程才生效） */
  override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
    super.onConfigurationChanged(newConfig)
    VmStore.recordDisplay(this)
  }

  /** 第一次打开（没有虚拟手机）→ 欢迎页；重开 App 带着要开机的那台；设了「打开时自动开机」的那台 */
  private fun startRoute(i: Intent?) {
    val store = engine.store
    val boot = i?.getStringExtra("boot")
    when {
      boot != null -> store.find(boot)?.let { c ->
        AppState.reset(Route.Detail(c.id))
        AppState.autoEnterOnce = null
        engine.start(c)
      }
      store.list().isEmpty() && !engine.running() -> AppState.reset(Route.Welcome)
      engine.running() && engine.current != null -> AppState.reset(Route.Detail(engine.current.id))
      else -> store.autoBootVm()?.let { c ->
        if (engine.cannotStart(c) == null && !engine.needsRelaunch(c)) {
          AppState.reset(Route.Detail(c.id))
          AppState.autoEnterOnce = null
          engine.start(c)
        }
      }
    }
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    if (intent.getStringExtra("boot") != null) startRoute(intent)
  }

  @Composable
  private fun Root() {
    val dark = when (AppState.theme) {
      1 -> false
      2 -> true
      else -> isSystemInDarkTheme()
    }
    LaunchedEffect(dark) {
      val c = window.insetsController ?: return@LaunchedEffect
      if (Build.VERSION.SDK_INT >= 30) {
        val light = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
          android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        c.setSystemBarsAppearance(if (dark) 0 else light, light)
      }
    }
    AppTheme(dark) {
      // 外面这层 miuix 的 Scaffold 只给还没换掉的旧页面（下拉、弹出层要有它）；新页面和弹窗都不用，旧页面全换掉后可以去掉
      top.yukonga.miuix.kmp.basic.Scaffold(containerColor = LocalPal.current.bg) {
        BackHandler(enabled = AppState.stack.size > 1) { AppState.back() }
        Pages()
        DialogHost()
      }
    }
  }

  // ---- VmEngine.Listener ----

  override fun onChange() {
    AppState.refresh()
    applyKeepOn()
  }

  /** 虚拟机开着（且设置里没关）就保持亮屏；GPU 探路在跑时也保持（G0B 要一两分钟，中途灭屏会让后面的全屏出图环路拿不到 Surface）。
   *  窗口重建（改字体大小、语言等）后新窗口没有这个标志，所以 onCreate / onResume 也要调 */
  internal fun applyKeepOn() {
    val keep = (engine.running() && engine.store.prefs().getBoolean("keepOn", true)) || engine.gpuBusy || com.xycs.vmbench.labapp.engine.LabFg.keepScreenOn
    if (keep) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
  }

  override fun onResume() {
    super.onResume()
    applyKeepOn()
  }

  /** 手机剪贴板只有这个窗口有焦点时才读得到；远程测试那几页除外（人正把令牌贴进来） */
  override fun onWindowFocusChanged(hasFocus: Boolean) {
    super.onWindowFocusChanged(hasFocus)
    val lab = AppState.top == Route.RemoteLab || AppState.top == Route.RemoteLabSecrets
    engine.phoneClip.focus(hasFocus && !lab)
  }

  override fun onToast(msg: String) = toast(msg)

  override fun onResult(title: String, text: String) {
    AppState.dialog = DialogSpec(title, text, "复制", cancel = "关闭", onConfirm = { copy(text) })
  }

  override fun onBooted(c: VmConfig) {
    val top = AppState.top
    // 开机中页的「开好后自动进入画面」只管这一次；没碰过就用这台自己的设置
    val enter = AppState.autoEnterOnce ?: c.autoEnter
    AppState.autoEnterOnce = null
    if (enter && (top == Route.Detail(c.id) || top == Route.Preparing)) AppState.reset(Route.Detail(c.id), Route.Screen(c.id))
  }

  /** 虚拟机开着时手机的音量键给虚拟机（调虚拟机音量；开机时连按三下音量下 = KernelSU 安全模式） */
  override fun dispatchKeyEvent(e: KeyEvent): Boolean {
    val code = e.keyCode
    if (engine.running() && (code == KeyEvent.KEYCODE_VOLUME_DOWN || code == KeyEvent.KEYCODE_VOLUME_UP) &&
      engine.store.prefs().getBoolean("volKeys", true)) {
      val k = if (code == KeyEvent.KEYCODE_VOLUME_DOWN) VmScreen.KEY_VOLUMEDOWN else VmScreen.KEY_VOLUMEUP
      if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) VmScreen.key(k, true)
      else if (e.action == KeyEvent.ACTION_UP) VmScreen.key(k, false)
      return true
    }
    return super.dispatchKeyEvent(e)
  }

  override fun onDestroy() {
    engine.removeListener(this)
    super.onDestroy()
  }

  // ---- Host ----

  override fun pick(mimes: Array<String>, cb: (Uri) -> Unit) {
    pickCb = cb
    try {
      picker.launch(mimes)
    } catch (e: Exception) {
      toast("打不开文件选择器：${e.message}")
    }
  }

  override fun pickMany(mimes: Array<String>, cb: (List<Uri>) -> Unit) {
    pickManyCb = cb
    try {
      pickerMany.launch(mimes)
    } catch (e: Exception) {
      toast("打不开文件选择器：${e.message}")
    }
  }

  override fun createDoc(name: String, cb: (Uri) -> Unit) {
    createCb = cb
    try {
      creator.launch(name)
    } catch (e: Exception) {
      toast("打不开文件选择器：${e.message}")
    }
  }

  override fun share(text: String, title: String) {
    val i = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
    startActivity(Intent.createChooser(i, title))
  }

  override fun copy(text: String) {
    (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("vm", text))
    toast("已复制")
  }

  override fun saveText(name: String, text: String): Uri? = saveFile(name) { it.write(text.toByteArray(Charsets.UTF_8)) }

  /** 存到 Download（MediaStore，不用存储权限）。可以在后台线程调：提示都切回界面线程 */
  override fun saveFile(name: String, mime: String, subDir: String?, write: (java.io.OutputStream) -> Unit): Uri? {
    if (Build.VERSION.SDK_INT < 29) {
      runOnUiThread { toast("安卓 10 以下存不了文件，请用「复制摘要」") }
      return null
    }
    var uri: Uri? = null
    return try {
      val v = android.content.ContentValues().apply {
        put(MediaStore.Downloads.DISPLAY_NAME, name)
        put(MediaStore.Downloads.MIME_TYPE, mime)
        if (subDir != null) put(MediaStore.Downloads.RELATIVE_PATH, "Download/$subDir")
        put(MediaStore.Downloads.IS_PENDING, 1)
      }
      uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) ?: throw Exception("Download 不让写")
      (contentResolver.openOutputStream(uri) ?: throw Exception("Download 不让写")).use { o ->
        java.io.BufferedOutputStream(o, 1 shl 16).use { write(it) }
      }
      contentResolver.update(uri, android.content.ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
      uri
    } catch (e: Exception) {
      try {
        if (uri != null) contentResolver.delete(uri, null, null)
      } catch (ignored: Exception) {
      }
      if (e is GuestShell.Cancelled) throw e  // 取消不是出错，让调用方去说
      runOnUiThread { toast("存文件失败：${e.message}") }
      null
    }
  }

  override fun shareFile(uri: Uri, title: String, mime: String) {
    try {
      val i = Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
      i.clipData = ClipData.newRawUri(title, uri)
      startActivity(Intent.createChooser(i, title).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    } catch (e: Exception) {
      toast("分享不了：${e.message}")
    }
  }

  override fun toast(msg: String) {
    Toast.makeText(this, msg, if (msg.length > 20) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
  }

  /** 重开 App（换分辨率、换渲染方式要重开渲染器）：先停虚拟机，再拉起新的进程；bootId 不为空就让那台开机 */
  override fun relaunch(bootId: String?) {
    engine.forceStop()
    val i = Intent(this, VmActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
    if (bootId != null) i.putExtra("boot", bootId)
    val pi = android.app.PendingIntent.getActivity(this, 0, i,
      android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_CANCEL_CURRENT)
    val am = getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager
    am.set(android.app.AlarmManager.RTC, System.currentTimeMillis() + 600, pi)
    finishAffinity()
    Handler(Looper.getMainLooper()).postDelayed({ System.exit(0) }, 300)
  }

  override fun openUrl(url: String) {
    try {
      startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    } catch (e: Exception) {
      toast("打不开：$url")
    }
  }

  override fun requestNotifications() {
    if (Build.VERSION.SDK_INT >= 33) notifPerm.launch(android.Manifest.permission.POST_NOTIFICATIONS)
  }

  override fun openDevSettings() {
    try {
      startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
    } catch (e: Exception) {
      toast("打不开开发者选项：先在「关于手机」里连点版本号打开它")
    }
  }

  /** 截虚拟机画面（PixelCopy 读 SurfaceView），存到相册的 Pictures/虚拟安卓 */
  override fun screenshot(view: android.view.View?) {
    val sv = view as? SurfaceView
    if (sv == null || sv.width == 0 || Build.VERSION.SDK_INT < 24) {
      toast("现在截不了：先进入画面")
      return
    }
    val bmp = Bitmap.createBitmap(sv.width, sv.height, Bitmap.Config.ARGB_8888)
    PixelCopy.request(sv, bmp, { r ->
      if (r != PixelCopy.SUCCESS) {
        toast("截图失败（$r）")
        return@request
      }
      Thread {
        try {
          val name = "vm-" + java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.ROOT).format(java.util.Date()) + ".png"
          val v = android.content.ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            if (Build.VERSION.SDK_INT >= 29) put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/虚拟安卓")
          }
          val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v) ?: throw Exception("相册不让写")
          contentResolver.openOutputStream(uri)?.use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
          runOnUiThread { toast("已存到相册：Pictures/虚拟安卓/$name") }
        } catch (e: Exception) {
          runOnUiThread { toast("截图保存失败：${e.message}") }
        }
      }.start()
    }, Handler(Looper.getMainLooper()))
  }

  override fun setLandscape(on: Boolean?) {
    requestedOrientation = when (on) {
      true -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
      false -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
      null -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }
  }
}
