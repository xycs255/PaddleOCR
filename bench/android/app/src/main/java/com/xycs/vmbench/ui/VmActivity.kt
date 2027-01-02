package com.xycs.vmbench

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics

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
  private var pickTreeCb: ((Uri) -> Unit)? = null
  private val pickerTree = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
    val cb = pickTreeCb
    pickTreeCb = null
    if (uri != null && cb != null) cb(uri)
  }
  private var createCb: ((Uri) -> Unit)? = null
  // 类型写死 octet-stream：写成 zip 之类，有的文件管理器会自作主张给名字补后缀
  private val creator = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
    val cb = createCb
    createCb = null
    if (uri == null || cb == null) return@registerForActivityResult
    // 选了一个已有的文件：不碰它。没做成时会删掉目标文件，不能把别人的好备份删了
    val size = try {
      contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)?.use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else 0L } ?: 0L
    } catch (e: Exception) {
      0L
    }
    if (size > 0) AppState.alert(Words.get(R.string.phone_doc_full), Words.get(R.string.phone_doc_full_sub)) else cb(uri)
  }
  private val notifPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
  private var locationCb: ((Int) -> Unit)? = null
  private val locationPerm = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
    val cb = locationCb
    locationCb = null
    cb?.invoke(PhoneDevices.allowed(this))
  }

  private var cameraCb: ((Boolean) -> Unit)? = null
  private val cameraPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
    val cb = cameraCb
    cameraCb = null
    cb?.invoke(PhoneCamera.allowed(this))
  }

  override fun attachBaseContext(base: Context) {
    super.attachBaseContext(base)
    Words.attach(this, base)  // 安卓 12 及以下自己换语言
  }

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
    AccentState.load(AccentState.saved(engine.store.prefs()))
    Setup.load()  // 被系统杀掉后从最近任务回来时 state 不为空，也要读
    engine.addListener(this)
    Readings.watch(engine)
    Readings.sample()
    val list = engine.store.list()
    Thread({  // 首页要读文件才知道的先算好，第一眼就有
      try {
        val f = HomeFacts.load(list)
        runOnUiThread { HomeFacts.set(f) }
      } catch (e: Exception) {  // 首页自己还会再算
      }
      Say.warm()  // 对照表有两千多条，先在这里建好，第一次用到时界面不顿
    }, "home-facts").start()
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
    // 只认一次：不拿掉的话，以后从最近任务回来、旋转重建会又开一次机。从最近任务打开时系统给的是旧 intent，也不认
    val old = i != null && i.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
    val boot = if (old) null else i?.getStringExtra("boot")
    val to = if (old) null else i?.getStringExtra(VmService.EXTRA_OPEN)
    i?.removeExtra("boot")
    i?.removeExtra(VmService.EXTRA_OPEN)
    when {
      to == VmService.OPEN_GAP -> if (AppState.top != Route.Gap) AppState.reset(Route.Developer, Route.Gap)
      to == VmService.OPEN_SCREEN && engine.running() && engine.current != null -> openScreen(engine.current)
      boot != null -> store.find(boot)?.let { c ->
        AppState.reset(Route.Detail(c.id))
        AppState.autoEnterOnce = null
        startOnOpen(c)
      }
      store.list().isEmpty() && !engine.running() && !Setup.pending && !engine.downloading && engine.gsi.entry == null -> AppState.reset(Route.Welcome)
      engine.running() && engine.current != null -> AppState.reset(Route.Detail(engine.current.id))
      else -> store.autoBootVm()?.let { c ->
        if (engine.takeGpuHold(c)) {  // 手机可能刚因为它重启过：别一打开 App 又来一次
          AppState.reset(Route.Detail(c.id))
          toast(Words.get(R.string.phone_gpu_hold))
        } else if (engine.cannotStart(c) == null && !engine.needsRelaunch(c)) {
          AppState.reset(Route.Detail(c.id))
          AppState.autoEnterOnce = null
          startOnOpen(c)
        }
      }
    }
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    val open = intent.getStringExtra(VmService.EXTRA_OPEN)
    // 通知是旧的、虚拟机已经关了：留在当前页就好
    if (intent.getStringExtra("boot") != null || open == VmService.OPEN_GAP || (open != null && engine.running())) startRoute(intent)
  }

  /** 通知上的「进入画面」：开好了进画面，没开好到详情页看进度 */
  private fun openScreen(c: VmConfig) {
    if (!engine.booted() || engine.trialOn(c)) AppState.reset(Route.Detail(c.id))  // 正在自己试的不进画面，看进度
    else if (AppState.top != Route.Screen(c.id)) AppState.reset(Route.Detail(c.id), Route.Screen(c.id))
  }

  @Composable
  private fun Root() {
    val dark = when (AppState.theme) {
      1 -> false
      2 -> true
      else -> isSystemInDarkTheme()
    }
    LaunchedEffect(dark) {
      // 用兼容库：window.insetsController 安卓 11 才有，以前写在版本判断前面，安卓 6–10 一打开就闪退
      androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).run {
        isAppearanceLightStatusBars = !dark
        isAppearanceLightNavigationBars = !dark
      }
    }
    AppTheme(dark) {
      Box(Modifier.fillMaxSize()) {
        // 面板开着时，下面的页面读屏读不到
        Box(if (AppState.sheet == null) Modifier else Modifier.clearAndSetSemantics { }) { Pages() }
        SheetHost()
        MakeWatch()
        DialogHost()
      }
    }
  }

  // ---- VmEngine.Listener ----

  override fun onChange() {
    AppState.refresh()
    LauncherIcon.look()
    applyKeepOn()
    askCameraIfNeeded()
  }

  /** 虚拟机里开了相机、选的是真实，可是手机的权限没了：再问一次，每次开机只问一次。在后台时不弹，回来再问 */
  private fun askCameraIfNeeded() {
    val c = engine.current ?: return
    if (front && cameraCb == null && engine.isRunning(c) && engine.cam.takeAsk()) askCameraAgain(c)
  }

  /** 虚拟机开着（且设置里没关）就保持亮屏；GPU 探路在跑时也保持（G0B 要一两分钟，中途灭屏会让后面的全屏出图环路拿不到 Surface）；
   *  磁盘加密测速、性能探针也是（灭屏以后手机会降速，前后几轮就没得比了）。
   *  厂商系统自己试的时候也是：灭屏就算切走了，它会停在两次开机中间等着。
   *  窗口重建（改字体大小、语言等）后新窗口没有这个标志，所以 onCreate / onResume 也要调 */
  internal fun applyKeepOn() {
    val keep = ((engine.running() || engine.retrying()) && engine.store.prefs().getBoolean("keepOn", true)) || engine.active().let { it != null && engine.trialOn(it) } || engine.gpuBusy || engine.diskCheckBusy || engine.kperf.busy || engine.gap.busy || com.xycs.vmbench.labapp.engine.LabFg.keepScreenOn
    if (keep) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
  }

  /** 看得见（小窗也算）才给虚拟机传感器数据、相机画面 */
  override fun onStart() {
    super.onStart()
    VmService.visible = true
    LauncherIcon.back()
    engine.dev.visible(true)
    engine.cam.visible(true)
  }

  override fun onStop() {
    VmService.visible = false
    engine.dev.visible(false)
    engine.cam.visible(false)
    engine.vib.look()
    LauncherIcon.left()
    super.onStop()
  }

  override fun onResume() {
    super.onResume()
    front = true
    applyKeepOn()
    VmService.update(this)  // 在后台没能起来的前台服务，回来时补上
    VmSound.onForeground()
    askCameraIfNeeded()
    pendingRelaunch?.let {
      pendingRelaunch = null
      relaunch(it)
    }
  }

  override fun onPause() {
    front = false
    super.onPause()
  }

  /** 手机剪贴板只有这个窗口有焦点时才读得到；远程测试那几页除外（人正把令牌贴进来） */
  override fun onWindowFocusChanged(hasFocus: Boolean) {
    super.onWindowFocusChanged(hasFocus)
    val lab = AppState.top == Route.RemoteLab || AppState.top == Route.RemoteLabSecrets
    engine.phoneClip.focus(hasFocus && !lab)
  }

  override fun onToast(msg: String) = toast(Say.of(msg))

  override fun onResult(title: String, text: String) {
    AppState.dialog = DialogSpec(Say.of(title), text, Words.get(R.string.phone_fail_copy), cancel = Words.get(R.string.base_close), onConfirm = { copy(text) })
  }

  override fun onBooted(c: VmConfig) {
    val top = AppState.top
    // 开机中页的「开好后自动进入画面」只管这一次；没碰过就用这台自己的设置
    val enter = AppState.autoEnterOnce ?: c.autoEnter
    AppState.autoEnterOnce = null
    if (engine.trialOver(c)) return  // 自己试完的：先看结果，不直接进画面
    if (enter && (top == Route.Detail(c.id) || top == Route.Preparing)) AppState.reset(Route.Detail(c.id), Route.Screen(c.id))
  }

  private var front = false
  /** 「关掉并开这台」要换进程，但 App 正好在后台（后台不让开界面）：等回到前台再重开 */
  private var pendingRelaunch: String? = null

  override fun onNeedRelaunch(c: VmConfig) {
    if (front) relaunch(c.id) else pendingRelaunch = c.id
  }

  /** 按下时给了虚拟机的音量键：抬起也要给它，哪怕中间换了页，不然虚拟机里一直按着 */
  private val volDown = HashSet<Int>()

  /** 手机的音量键给虚拟机：只在画面页，和开机中的详情页（那时连按三下音量下 = KernelSU 安全模式）；别的页照常调手机 */
  override fun dispatchKeyEvent(e: KeyEvent): Boolean {
    val code = e.keyCode
    if (code != KeyEvent.KEYCODE_VOLUME_DOWN && code != KeyEvent.KEYCODE_VOLUME_UP) return super.dispatchKeyEvent(e)
    val k = if (code == KeyEvent.KEYCODE_VOLUME_DOWN) VmScreen.KEY_VOLUMEDOWN else VmScreen.KEY_VOLUMEUP
    if (e.action == KeyEvent.ACTION_UP) {
      if (!volDown.remove(code)) return super.dispatchKeyEvent(e)
      VmScreen.key(k, false)
      return true
    }
    if (code in volDown) return true  // 按住不放的重复
    if (e.repeatCount > 0 || !volKeysToVm()) return super.dispatchKeyEvent(e)
    volDown += code
    VmScreen.key(k, true)
    return true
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
      toast(Words.get(R.string.phone_picker_bad))
    }
  }

  override fun pickMany(mimes: Array<String>, cb: (List<Uri>) -> Unit) {
    pickManyCb = cb
    try {
      pickerMany.launch(mimes)
    } catch (e: Exception) {
      toast(Words.get(R.string.phone_picker_bad))
    }
  }

  override fun pickTree(cb: (Uri) -> Unit) {
    pickTreeCb = cb
    try {
      pickerTree.launch(null)
    } catch (e: Exception) {
      toast(Words.get(R.string.phone_picker_bad))
    }
  }

  override fun createDoc(name: String, cb: (Uri) -> Unit) {
    createCb = cb
    try {
      creator.launch(name)
    } catch (e: Exception) {
      toast(Words.get(R.string.phone_picker_bad))
    }
  }

  override fun share(text: String, title: String) {
    // 跨进程传的东西有 1 MB 上限，整段日志塞进去会直接闪退：太长就存成文件再分享
    if (text.length > MAX_TEXT && Build.VERSION.SDK_INT >= 29) {
      toast(Words.get(R.string.phone_share_file))
      Thread({
        val name = "vmlab-" + java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.ROOT).format(java.util.Date()) + ".txt"
        val uri = saveText(name, text) ?: return@Thread  // 存不了的原因已经提示了
        runOnUiThread { shareFile(uri, title, "text/plain") }
      }, "share-text").start()
      return
    }
    if (text.length > MAX_TEXT) toast(Words.get(R.string.phone_share_tail))
    try {
      val i = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, textTail(text))
      startActivity(Intent.createChooser(i, title))
    } catch (e: Exception) {
      toast(Words.get(R.string.phone_share_bad))
    }
  }

  override fun copy(text: String) {
    try {
      (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("vm", textTail(text)))
      toast(Words.get(if (text.length > MAX_TEXT) R.string.phone_copied_tail else R.string.phone_copied))
    } catch (e: Exception) {
      toast(Words.get(R.string.phone_copy_bad))
    }
  }

  override fun saveText(name: String, text: String): Uri? = saveFile(name) { it.write(text.toByteArray(Charsets.UTF_8)) }

  /** 存到 Download（MediaStore，不用存储权限）。可以在后台线程调：提示都切回界面线程 */
  override fun saveFile(name: String, mime: String, subDir: String?, write: (java.io.OutputStream) -> Unit): Uri? {
    if (Build.VERSION.SDK_INT < 29) {
      runOnUiThread { toast(Words.get(R.string.phone_save_old)) }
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
      uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) ?: throw Exception(Words.get(R.string.system_ib_save))
      (contentResolver.openOutputStream(uri) ?: throw Exception(Words.get(R.string.system_ib_save))).use { o ->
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
      runOnUiThread { toast(Words.get(R.string.phone_save_bad, engineText(e.message ?: e.javaClass.simpleName))) }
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
      toast(Words.get(R.string.phone_share_bad))
    }
  }

  override fun toast(msg: String) {
    Toast.makeText(this, msg, if (msg.length > 20) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
  }

  private var relaunching = false

  /**
   * 重开 App（换分辨率、换渲染方式要重开渲染器）：先停虚拟机，再交给跳板页（RelaunchActivity）换进程；
   * bootId 不为空就让那台开机。等虚拟机停好再走，不然失败记录、摘要来不及存。
   */
  override fun relaunch(bootId: String?) {
    if (relaunching || relaunchBlocked()) return
    relaunching = true
    toast(Words.get(R.string.phone_reopening))
    if (engine.running() || engine.busy) engine.forceStop()
    val h = Handler(Looper.getMainLooper())
    val t0 = android.os.SystemClock.elapsedRealtime()
    val go = Runnable {
      relaunching = false
      if (relaunchBlocked()) return@Runnable  // 等的时候又开始了别的活
      // 等的时候切走了：后台不让开界面，回到前台再来一次
      if (front) {
        AppExit.relaunching(engine.store.prefs())
        startActivity(RelaunchActivity.intent(this, android.os.Process.myPid(), bootId))
      } else {
        pendingRelaunch = bootId
        if (bootId == null) toast(Words.get(R.string.phone_reopen_later))
      }
    }
    h.post(object : Runnable {
      override fun run() {
        val waited = android.os.SystemClock.elapsedRealtime() - t0
        if ((engine.running() || engine.busy) && waited < 8000) h.postDelayed(this, 100)
        else h.postDelayed(go, 300)
      }
    })
  }

  override fun openUrl(url: String) {
    try {
      startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    } catch (e: Exception) {
      toast(Words.get(R.string.phone_url_bad, url))
    }
  }

  override fun requestNotifications() {
    if (Build.VERSION.SDK_INT < 33 || isDestroyed) return  // 后台建好时这一页可能已经关了，再弹会闪退；下次再问
    notifPerm.launch(android.Manifest.permission.POST_NOTIFICATIONS)
  }

  override fun askLocation(fine: Boolean, cb: (Int) -> Unit) {
    val have = PhoneDevices.allowed(this)
    if (have == DevHub.FINE || !fine && have != DevHub.NONE) return cb(have)
    if (isDestroyed) return
    locationCb = cb
    val coarse = android.Manifest.permission.ACCESS_COARSE_LOCATION
    // 要准的也得一起问大致的：安卓 12 起只问准的那一个会被忽略
    locationPerm.launch(if (fine) arrayOf(coarse, android.Manifest.permission.ACCESS_FINE_LOCATION) else arrayOf(coarse))
  }

  override fun askCamera(cb: (Boolean) -> Unit) {
    if (PhoneCamera.allowed(this)) return cb(true)
    if (isDestroyed) return
    cameraCb = cb
    cameraPerm.launch(android.Manifest.permission.CAMERA)
  }

  override fun openAppInfo() {
    try {
      startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.fromParts("package", packageName, null)))
    } catch (e: Exception) {
      toast(Words.get(R.string.phone_set_bad))
    }
  }

  override fun openLocationSettings() {
    try {
      startActivity(Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS))
    } catch (e: Exception) {
      toast(Words.get(R.string.phone_set_bad))
    }
  }

  override fun openDevSettings() {
    try {
      startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
    } catch (e: Exception) {
      toast(Words.get(R.string.phone_dev_bad))
    }
  }

  override fun screenshot(view: android.view.View?) = Shots.take(this, view, ::toast)

  override fun pipBlocked(): String? = when {
    Build.VERSION.SDK_INT < 26 -> Words.get(R.string.phone_pip_old)
    !packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE) -> Words.get(R.string.phone_pip_none)
    else -> null
  }

  override fun enterPip(w: Int, h: Int): Boolean {
    if (Build.VERSION.SDK_INT < 26 || pipBlocked() != null) return false
    val r = GuestGeometry.pipRatio(w, h)
    val b = android.app.PictureInPictureParams.Builder().setAspectRatio(android.util.Rational(r[0], r[1]))
    val from = android.graphics.Rect()
    if (liveView()?.getGlobalVisibleRect(from) == true) b.setSourceRectHint(from)  // 缩小动画从画面那块开始
    return try {
      enterPictureInPictureMode(b.build())
    } catch (e: RuntimeException) {  // 已经不在前台、比例不收
      false
    }
  }

  @androidx.annotation.RequiresApi(26)
  override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: android.content.res.Configuration) {
    super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
    AppState.inPip = isInPictureInPictureMode
  }

  override fun setLandscape(on: Boolean?) {
    requestedOrientation = when (on) {
      true -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
      false -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
      null -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }
  }
}

/** 分享 / 复制的文字最多这么长（每个字 2 字节，离 1 MB 的上限留足余量） */
internal const val MAX_TEXT = 100_000

/** 太长就只留最后一段（日志有用的在后面），从整行开始 */
internal fun textTail(s: String): String {
  if (s.length <= MAX_TEXT) return s
  val t = s.substring(s.length - MAX_TEXT)
  return "（太长，前面的省略了）\n" + t.substring(t.indexOf('\n') + 1)
}

/** 现在按音量键该给虚拟机吗 */
internal fun volKeysToVm(): Boolean {
  val e = engine
  if (!e.running() || !store.prefs().getBoolean("volKeys", true)) return false
  val id = e.current?.id ?: return false
  return AppState.top == Route.Screen(id) || (AppState.top == Route.Detail(id) && !e.booted())
}
