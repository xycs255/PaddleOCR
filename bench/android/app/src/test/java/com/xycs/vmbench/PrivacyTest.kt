package com.xycs.vmbench

import android.Manifest
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.hardware.Sensor
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationManager
import android.os.Looper
import android.view.View
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSensor
import java.io.File
import java.io.FileOutputStream
import java.time.Duration

/** 「隐私权限」这一页：选了才问手机、不允许就不变、真的用上手机的传感器和定位；图在 app/build/ui-shots，privacy- 开头 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "+w411dp-h891dp-xxhdpi")
class PrivacyTest {
  @get:org.junit.Rule val close = CloseScreens()
  private lateinit var a: VmActivity
  private lateinit var c: VmConfig
  private val app get() = RuntimeEnvironment.getApplication()

  private fun set(o: Any, f: String, v: Any?) = o.javaClass.getDeclaredField(f).run { isAccessible = true; set(o, v) }

  @Before fun setUp() {
    freshCompose()
    for (k in listOf(VmEngine::class.java, VmStore::class.java)) k.getDeclaredField("inst").apply { isAccessible = true }.set(null, null)
    val sm = shadowOf(app.getSystemService(SensorManager::class.java))
    for (t in listOf(Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_GYROSCOPE, Sensor.TYPE_LIGHT)) sm.addSensor(ShadowSensor.newInstance(t))
    a = Robolectric.buildActivity(VmActivity::class.java).setup().get()
    c = store.create("主力机")
    AppState.reset(Route.Privacy(c.id))
  }

  private fun idle() {
    for (i in 0 until 6) {
      androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
      shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
    }
  }

  private fun shot(name: String, w: Int = 411, h: Int = 891) {
    AppState.refresh()
    idle()
    val root = a.window.decorView
    root.measure(View.MeasureSpec.makeMeasureSpec(w * 3, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h * 3, View.MeasureSpec.EXACTLY))
    root.layout(0, 0, w * 3, h * 3)
    val bmp = Bitmap.createBitmap(w * 3, h * 3, Bitmap.Config.ARGB_8888)
    root.draw(Canvas(bmp))
    val out = File("build/ui-shots").apply { mkdirs() }
    FileOutputStream(File(out, "privacy-$name.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
  }

  private val fakeProcess = object : Process() {
    override fun getOutputStream() = null
    override fun getInputStream() = null
    override fun getErrorStream() = null
    override fun waitFor() = 0
    override fun exitValue() = 0
    override fun destroy() {}
  }

  private fun running() {
    set(engine, "vm", fakeProcess)
    engine.current = c
    engine.stage = VmEngine.DONE
    engine.dev.start(c, 0, engine.dev.maskFor(c))
  }

  private fun devLooper() = PhoneDevicesLooper.of(engine)

  @Test fun askingThePhone() {
    var got = -1
    a.askLocation(true) { got = it }
    val r = shadowOf(a).lastRequestedPermission
    assertEquals("只在选了的时候问，准的连大致的一起问", setOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION), r.requestedPermissions.toSet())
    a.onRequestPermissionsResult(r.requestCode, r.requestedPermissions, IntArray(2) { -1 })
    assertEquals("不允许", DevHub.NONE, got)
    org.robolectric.util.ReflectionHelpers.setField(android.app.Activity::class.java, a, "mHasCurrentPermissionsRequest", false)  // 真机上由系统收尾
    a.askLocation(false) { got = it }
    val q = shadowOf(a).lastRequestedPermission
    assertEquals(listOf(Manifest.permission.ACCESS_COARSE_LOCATION), q.requestedPermissions.toList())
    shadowOf(app).grantPermissions(Manifest.permission.ACCESS_COARSE_LOCATION)
    a.onRequestPermissionsResult(q.requestCode, q.requestedPermissions, IntArray(1))
    assertEquals(DevHub.COARSE, got)
    got = -1
    a.askLocation(false) { got = it }
    assertEquals("允许过了不再问", DevHub.COARSE, got)
  }

  @Test fun theForegroundServiceSaysLocationOnlyWhenNeeded() {
    running()
    assertFalse(engine.wantsLocation())
    engine.setLocation(c, DevHub.REAL, 0.0, 0.0)
    assertFalse("手机没允许", engine.wantsLocation())
    shadowOf(app).grantPermissions(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)
    assertTrue(engine.wantsLocation())
    val s = Robolectric.buildService(VmService::class.java).create()
    s.startCommand(0, 1)
    val special = android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
    assertEquals(special or android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION, s.get().foregroundServiceType)
    engine.setLocation(c, DevHub.FIXED, 1.0, 2.0)
    s.startCommand(0, 2)
    assertEquals("指定位置用不着", special, s.get().foregroundServiceType)
    s.destroy()
  }

  @Test fun thePhoneSideStartsAndStops() {
    val lm = app.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    shadowOf(lm).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
    shadowOf(lm).setProviderEnabled(LocationManager.NETWORK_PROVIDER, true)
    shadowOf(lm).setLocationEnabled(true)
    val sm = shadowOf(app.getSystemService(SensorManager::class.java))
    c.sensors = DevHub.REAL
    c.location = DevHub.REAL
    running()
    val d = engine.dev
    d.on(1, DevHub.OPEN, "vmsens")
    d.on(2, DevHub.OPEN, "sensors")
    devLooper().idle()
    assertEquals(0b1000011, d.mask)
    assertTrue(sm.listeners.isEmpty())
    d.on(1, DevHub.MSG, "on:0:20")
    d.on(5, DevHub.OPEN, "gps")
    devLooper().idle()
    assertEquals(1, sm.listeners.size)
    assertEquals(DevHub.Trouble.NOT_EXACT, d.locationProblem())
    shot("4-refused")
    shadowOf(app).grantPermissions(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)
    d.apply()
    devLooper().idle()
    assertNull(d.locationProblem())
    for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) assertEquals(p, 1, shadowOf(lm).getLocationUpdateListeners(p).size)
    shadowOf(lm).simulateLocation(Location(LocationManager.GPS_PROVIDER).apply { latitude = 1.0; longitude = 2.0; time = 1 })
    devLooper().idle()
    assertEquals("加速度计 50 次/秒、真实位置", privacyNow(c))
    shot("3-using")
    AppState.reset(Route.Detail(c.id))
    shot("6-detail")
    assertTrue(labels(), labels().contains("正在使用位置和传感器"))
    AppState.reset(Route.Privacy(c.id))
    shot("6-reading")
    labels().let { t -> assertEquals("位置、传感器两张卡都写着正在使用\n$t", 2, t.lines().count { it == "正在使用 · 刚刚" }) }
    // 具体是哪几样写在使用记录里；又多用一样马上写出来
    AppState.reset(Route.Usage(c.id))
    shot("u1-usage")
    labels().let { t -> for (w in listOf("今天", "精确 · ", "加速度计 50 次/秒 · ", "清除记录")) assertTrue(w + t, t.contains(w)) }
    d.on(1, DevHub.MSG, "on:1:20")
    devLooper().idle()
    AppState.refresh()
    idle()
    assertTrue(d.sensorsNow().contains("、"))
    assertTrue(labels(), labels().contains(d.sensorsNow()))
    AppState.reset(Route.Privacy(c.id))
    d.on(1, DevHub.MSG, "off:1")
    d.on(1, DevHub.MSG, "off:0")
    d.on(5, DevHub.CLOSE, "gps")
    devLooper().idle()
    assertTrue("不用了马上停", sm.listeners.isEmpty())
    assertEquals(0, shadowOf(lm).locationUpdateListeners.size)
    assertEquals("", privacyNow(c))
    done()
  }

  /** 屏幕上写着的字 */
  private fun labels(): String {
    val r = StringBuilder()
    fun walk(n: androidx.compose.ui.semantics.SemanticsNode) {
      for (e in n.config) (e.value as? List<*>)?.forEach { r.append(it).append('\n') }
      n.children.forEach(::walk)
    }
    fun views(v: View) {
      if (v is androidx.compose.ui.node.RootForTest) walk(v.semanticsOwner.unmergedRootSemanticsNode)
      if (v is android.view.ViewGroup) for (i in 0 until v.childCount) views(v.getChildAt(i))
    }
    views(a.window.decorView)
    return r.toString()
  }

  private val lm get() = app.getSystemService(Context.LOCATION_SERVICE) as LocationManager

  /** 安卓动了定位开关以后做的事；人一直在 App 里，没有 onStop */
  private fun phoneLocation(on: Boolean) {
    for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) shadowOf(lm).setProviderEnabled(p, on)
    shadowOf(lm).setLocationEnabled(on)
    app.sendBroadcast(android.content.Intent(LocationManager.MODE_CHANGED_ACTION))
    app.sendBroadcast(android.content.Intent(LocationManager.PROVIDERS_CHANGED_ACTION))
    idle()
    devLooper().idle()
  }

  private fun asked(p: String) = shadowOf(lm).getLocationUpdateListeners(p).size
  private fun watching() = shadowOf(app).registeredReceivers.count { it.intentFilter.hasAction(LocationManager.MODE_CHANGED_ACTION) }

  @Test fun theLocationSwitchIsFollowed() {
    val gps = LocationManager.GPS_PROVIDER
    val net = LocationManager.NETWORK_PROVIDER
    shadowOf(app).grantPermissions(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)
    phoneLocation(false)
    c.location = DevHub.REAL
    running()
    val d = engine.dev
    devLooper().idle()
    val none = watching()
    d.on(5, DevHub.OPEN, "gps")
    devLooper().idle()
    assertEquals(none + 1, watching())
    assertEquals(DevHub.Trouble.SWITCH_OFF, d.locationProblem())
    shot("8-switch-off")
    assertTrue(labels(), labels().contains("本机定位已关闭"))
    // 关着 → 开 → 关 → 开
    for (on in listOf(true, false, true)) {
      phoneLocation(on)
      assertEquals(if (on) null else DevHub.Trouble.SWITCH_OFF, d.locationProblem())
      assertEquals(if (on) "真实位置" else "", d.locationNow())
      assertEquals(if (on) 1 else 0, asked(gps))
      assertEquals(if (on) 1 else 0, asked(net))
    }
    phoneLocation(false)
    d.on(5, DevHub.CLOSE, "gps")
    devLooper().idle()
    assertEquals("不要了就不留意", none, watching())
    phoneLocation(true)
    assertEquals(0, asked(gps) + asked(net))
    done()
  }

  /** 有卫星的位置时不让手机白找基站和 Wi-Fi；卫星断了 10 秒再问回来 */
  @Test fun theNetworkRestsWhileThereIsGps() {
    val gps = LocationManager.GPS_PROVIDER
    val net = LocationManager.NETWORK_PROVIDER
    shadowOf(app).grantPermissions(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)
    phoneLocation(true)
    c.location = DevHub.REAL
    running()
    engine.dev.on(5, DevHub.OPEN, "gps")
    devLooper().idle()
    assertEquals("还没有卫星的：两个都要", 2, asked(gps) + asked(net))
    for (i in 0 until 40) {
      shadowOf(lm).simulateLocation(Location(gps).apply { latitude = 1.0; longitude = 2.0; time = 1L + i; elapsedRealtimeNanos = android.os.SystemClock.elapsedRealtimeNanos() })
      devLooper().idleFor(Duration.ofSeconds(1))
      assertEquals("第 $i 秒", 0, asked(net))
      assertEquals(1, asked(gps))
    }
    devLooper().idleFor(Duration.ofSeconds(8))
    assertEquals(0, asked(net))
    devLooper().idleFor(Duration.ofSeconds(2))
    assertEquals("卫星断了 10 秒", 1, asked(net))
    shadowOf(lm).simulateLocation(Location(gps).apply { latitude = 1.0; longitude = 2.0; time = 99; elapsedRealtimeNanos = android.os.SystemClock.elapsedRealtimeNanos() })
    devLooper().idle()
    assertEquals(0, asked(net))
    engine.dev.on(5, DevHub.CLOSE, "gps")
    devLooper().idleFor(Duration.ofSeconds(30))
    assertEquals("不要了也不会自己回来", 0, asked(gps) + asked(net))
    done()
  }

  /** 去设置：带到真能解决的那一页，解决不了的没有按钮 */
  @Test fun theButtonGoesWhereItHelps() {
    val to = DevHub.Trouble.values().associateWith { t ->
      wayOut(t)?.let { it(); shadowOf(a).nextStartedActivity.action }
    }
    val info = android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS
    assertEquals(mapOf(
      DevHub.Trouble.NO_HARDWARE to null, DevHub.Trouble.NOT_ALLOWED to info, DevHub.Trouble.NOT_EXACT to info,
      DevHub.Trouble.SWITCH_OFF to android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS, DevHub.Trouble.NOT_NOW to null), to)
  }

  /** 选之前就说清楚会怎样 */
  @Test fun theConsequencesAreSaid() {
    shot("0-foot")
    turnSensors(c, true)
    assertEquals(DevHub.REAL, c.sensors)
    assertTrue(AppState.dialog!!.message!!.contains("自动旋转"))
    AppState.dialog = null
    turnSensors(c, false)
    assertNull(AppState.dialog)
    running()
    engine.dev.mask = 1
    turnSensors(c, true)
    assertNull("开机时就带着：早关过了", AppState.dialog)
    for ((how, say) in listOf(DevHub.REAL to "与本机定位一致", DevHub.FUZZY to "误差约 3 公里")) {
      engine.setLocation(c, how, 0.0, 0.0)
      for (on in listOf(true, false)) {
        store.prefs().edit().putBoolean("fgService", on).commit()
        shot("7-$how-$on")
        assertTrue(labels(), labels().lines().contains(say))
        assertEquals(labels(), !on, labels().lines().contains("“后台运行”已关闭，切到后台时停止"))
      }
    }
    store.prefs().edit().remove("fgService").commit()
    done()
  }

  private fun phoneCamera() = CamHub::class.java.getDeclaredField("phone").run { isAccessible = true; get(engine.cam) } as PhoneCamera

  private fun camLooper(f: String = "handler") =
    shadowOf((PhoneCamera::class.java.getDeclaredMethod(f).run { isAccessible = true; invoke(phoneCamera()) } as android.os.Handler).looper)!!

  private fun startCamera() {
    engine.cam.start(c, engine.cam.lensFor(c, 0))
    camLooper().idle()
  }

  @Test fun camera() {
    VmGfx.setForTest(0, null)
    val cm = app.getSystemService(android.hardware.camera2.CameraManager::class.java)
    for ((id, facing) in listOf("0" to 1, "1" to 0)) {
      val ch = org.robolectric.shadows.ShadowCameraCharacteristics.newCameraCharacteristics()
      shadowOf(ch).set(android.hardware.camera2.CameraCharacteristics.LENS_FACING, facing)
      // 后置的能开；前置的没有尺寸表，当作打不开
      if (facing == 1) shadowOf(ch).set(android.hardware.camera2.CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP,
        org.robolectric.shadows.StreamConfigurationMapBuilder.newBuilder().addOutputSize(android.graphics.ImageFormat.YUV_420_888, android.util.Size(1280, 960)).build())
      shadowOf(cm).addCamera(id, ch)
    }
    // 选「真实」：先问手机，不允许就不变
    chooseCamera(c, CamHub.REAL)
    idle()
    val r = shadowOf(a).lastRequestedPermission
    assertEquals(listOf(Manifest.permission.CAMERA), r.requestedPermissions.toList())
    a.onRequestPermissionsResult(r.requestCode, r.requestedPermissions, IntArray(1) { -1 })
    idle()
    assertEquals(CamHub.OFF, c.camera)
    assertEquals("未获得权限", AppState.dialog!!.title)
    shot("c1-refused")
    AppState.dialog = null
    org.robolectric.util.ReflectionHelpers.setField(android.app.Activity::class.java, a, "mHasCurrentPermissionsRequest", false)
    running()
    shadowOf(app).grantPermissions(Manifest.permission.CAMERA)
    chooseCamera(c, CamHub.REAL)
    idle()
    assertEquals(CamHub.REAL, c.camera)
    assertTrue("开机时没带上", engine.cameraStale(c))
    assertEquals("位置 关闭 · 相机 摄像头 · 传感器 关闭", privacyLine(c, 34))
    shot("c2-restart")
    startCamera()
    assertEquals(3, engine.cam.lens)
    assertFalse(engine.cameraStale(c))
    val cam = engine.cam
    cam.on(1, DevHub.OPEN, "camera")
    cam.on(1, DevHub.MSG, "list")
    cam.on(2, DevHub.OPEN, "camera:name=back")
    cam.on(2, DevHub.MSG, "start")
    camLooper().idle()
    camLooper("io").idle()
    PhoneCamera::class.java.getDeclaredField("shot").apply { isAccessible = true }.get(phoneCamera()).let { set(it, "got", 1) }  // 当作已经有画面了，截图时钟会往前走
    camLooper().idle()
    assertTrue(cam.ready)
    assertEquals("后置相机", privacyNow(c))
    shot("c3-using")
    AppState.reset(Route.Detail(c.id))
    shot("c4-detail")
    AppState.reset(Route.Privacy(c.id))
    camLooper("io").idle()
    camLooper().idle()
    assertNull("开着，没出错", cam.problem())
    assertEquals("后置相机", privacyNow(c))
    val shot = PhoneCamera::class.java.getDeclaredField("shot").apply { isAccessible = true }
    val phone = CamHub::class.java.getDeclaredField("phone").run { isAccessible = true; get(cam) }
    val back = shot.get(phone)!!
    val dev = back.javaClass.getDeclaredField("dev").apply { isAccessible = true }
    assertTrue("真的打开了", dev.get(back) != null)
    cam.on(2, DevHub.MSG, "stop")
    camLooper().idle()
    camLooper("io").idle()
    assertNull("不用了马上关", dev.get(back))
    assertNull(shot.get(phone))
    cam.on(3, DevHub.OPEN, "camera:name=front")
    cam.on(3, DevHub.MSG, "start")
    camLooper().idle()
    camLooper("io").idle()
    camLooper().idle()
    assertEquals("手机的相机给不了画面", cam.problem())
    assertEquals("", privacyNow(c))
    shot("c5-problem")
    // 换成图片：马上生效
    chooseCamera(c, CamHub.PICTURE)
    idle()
    assertEquals("更换图片", AppState.dialog!!.title)
    AppState.dialog!!.onPick(1)
    AppState.dialog = null
    for (i in 0 until 50) if (c.camera != CamHub.PICTURE) { Thread.sleep(20); idle() }
    camLooper().idle()
    assertEquals(CamHub.PICTURE, c.camera)
    assertNull(cam.problem())
    assertEquals("图片代替相机", privacyNow(c))
    AppState.reset(Route.Detail(c.id))
    shot("c8-detail-picture")
    assertFalse("没在用手机的相机", labels().contains("使用中"))
    AppState.reset(Route.Privacy(c.id))
    shot("c9-picture-now")
    assertTrue(labels(), labels().contains("用测试画面代替拍摄画面"))
    assertFalse("没在用手机的相机", labels().contains("正在使用"))
    assertEquals(CamHub.PICTURE, VmConfig.load(c.dir).camera)
    shot("c6-picture")
    chooseCamera(c, CamHub.OFF)
    idle()
    assertTrue("虚拟机里还有相机", engine.cameraStale(c))
    shot("c7-off")
    cam.gone()
    camLooper().idle()
    VmGfx.setForTest(null, null)
    done()
  }

  private fun addBackCamera() {
    val ch = org.robolectric.shadows.ShadowCameraCharacteristics.newCameraCharacteristics()
    shadowOf(ch).set(android.hardware.camera2.CameraCharacteristics.LENS_FACING, 1)
    shadowOf(ch).set(android.hardware.camera2.CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP,
      org.robolectric.shadows.StreamConfigurationMapBuilder.newBuilder().addOutputSize(android.graphics.ImageFormat.YUV_420_888, android.util.Size(1280, 960)).build())
    shadowOf(app.getSystemService(android.hardware.camera2.CameraManager::class.java)).addCamera("0", ch)
  }

  /** 手机的相机开了两秒一张都没有：说出来，关掉，过一会儿再开；画面页和隐私页都写着为什么 */
  @Test fun theCameraOpensButGivesNothing() {
    VmGfx.setForTest(0, null)
    addBackCamera()
    shadowOf(app).grantPermissions(Manifest.permission.CAMERA)
    c.camera = CamHub.REAL
    running()
    startCamera()
    val cam = engine.cam
    val field = PhoneCamera::class.java.getDeclaredField("shot").apply { isAccessible = true }
    fun dev(s: Any) = s.javaClass.getDeclaredField("dev").run { isAccessible = true; get(s) }
    fun idleCam() = repeat(3) { camLooper().idle(); camLooper("io").idle() }
    cam.on(2, DevHub.OPEN, "camera:name=back")
    cam.on(2, DevHub.MSG, "start")
    idleCam()
    val first = field.get(phoneCamera())!!
    assertTrue("真的打开了", dev(first) != null)
    camLooper("io").idleFor(Duration.ofMillis(PhoneCamera.NO_IMAGE_MS - 100))
    idleCam()
    assertNull(cam.problem())
    assertTrue("还没有画面也说在读", cam.real())
    camLooper("io").idleFor(Duration.ofMillis(200))
    idleCam()
    val why = "手机的相机开了，可是一直没有画面"
    assertEquals(why, cam.problem())
    assertNull("关了", dev(first))
    assertFalse(cam.real())
    camLooper().idleFor(Duration.ofMillis(CamHub.RETRY_MS))
    idleCam()
    val next = field.get(phoneCamera())!!
    assertTrue("又开了一次", next !== first && dev(next) != null)
    assertTrue("又开着了就说在读", cam.real())
    assertEquals("原因还写着", why, cam.problem())
    // 慢的手机：第二次多等一倍，第三秒才来的画面不能当成没有
    camLooper("io").idleFor(Duration.ofMillis(PhoneCamera.NO_IMAGE_MS + 1000))
    idleCam()
    assertTrue("还开着", field.get(phoneCamera()) === next && dev(next) != null)
    set(next, "got", 1)  // 截图时钟会往前走；先不告诉 CamHub，原因还要看一眼
    val d = engine.digestNow(c)
    assertTrue(d, d.contains("==相机==\n设置 真实；给了后置") && d.contains("去开 2 次，打开 2 次") && d.contains("一张都没收到；最近的失败：$why") && d.length <= LogDigest.MAX_CHARS)
    assertEquals("渲染器的库没加载，不会崩", "", VmGfx.camStats())
    assertTrue(d, d.contains("\n渲染器：没有相机的统计\n"))
    assertTrue("在声音后面、里程碑前面", d.indexOf("==声音==") in 0 until d.indexOf("==相机==") && d.indexOf("==相机==") < d.indexOf("==里程碑=="))
    shot("c10-no-image")
    assertTrue(labels(), labels().contains("相机无法使用"))
    AppState.reset(Route.Detail(c.id), Route.Screen(c.id))
    shot("c11-screen")
    assertTrue(labels(), labels().contains("相机无法使用"))
    AppState.reset(Route.Privacy(c.id))
    cam.got(next.javaClass.getDeclaredField("turn").run { isAccessible = true; getInt(next) })
    camLooper("io").idleFor(Duration.ofMillis(PhoneCamera.NO_IMAGE_MS * 8))
    idleCam()
    assertTrue("有画面了就不再看着", field.get(phoneCamera()) === next && dev(next) != null)
    assertNull(cam.problem())
    assertEquals("后置相机", cam.now())
    // 虚拟机关了再开：记得这部手机慢，一开始就多等；还是没有才说
    cam.on(2, DevHub.MSG, "stop")
    idleCam()
    cam.on(2, DevHub.MSG, "start")
    idleCam()
    camLooper("io").idleFor(Duration.ofMillis(PhoneCamera.NO_IMAGE_MS * 2 - 100))
    idleCam()
    assertNull(cam.problem())
    camLooper("io").idleFor(Duration.ofMillis(200))
    idleCam()
    assertEquals(why, cam.problem())
    AppState.reset(Route.Detail(c.id), Route.Screen(c.id))
    cam.on(2, DevHub.MSG, "stop")
    idleCam()
    shot("c12-screen-after")
    assertFalse("不要相机了就不写", labels().contains("相机无法使用"))
    AppState.reset(Route.Privacy(c.id))
    idle()
    cam.gone()
    idleCam()
    assertTrue("停了以后还看得到这次的", engine.digestNow(c).contains("最近的失败：$why"))
    VmGfx.setForTest(null, null)
    done()
  }

  /** 选过真实，可是「仅此一次」的权限过期了：虚拟机开相机时再问一次；不允许就说清楚，不反复弹 */
  @Test fun theOneTimePermissionIsGone() {
    VmGfx.setForTest(0, null)
    addBackCamera()
    fun asked() = shadowOf(a).lastRequestedPermission
    fun current(on: Boolean) = org.robolectric.util.ReflectionHelpers.setField(android.app.Activity::class.java, a, "mHasCurrentPermissionsRequest", on)
    c.camera = CamHub.REAL
    running()
    startCamera()
    idle()
    val before = asked()
    // 在后台时虚拟机开了相机：不弹
    a.javaClass.getDeclaredField("front").apply { isAccessible = true }.set(a, false)
    engine.cam.on(2, DevHub.OPEN, "camera:name=back")
    engine.cam.on(2, DevHub.MSG, "start")
    camLooper().idle()
    idle()
    assertTrue(asked() === before)
    // 回来：问一次
    a.javaClass.getDeclaredField("front").apply { isAccessible = true }.set(a, true)
    engine.changed()
    idle()
    val r = asked()
    assertTrue(r !== before)
    assertEquals(listOf(Manifest.permission.CAMERA), r.requestedPermissions.toList())
    a.onRequestPermissionsResult(r.requestCode, r.requestedPermissions, IntArray(1) { -1 })
    current(false)
    idle()
    assertEquals("未获得权限", AppState.dialog!!.title)
    assertEquals("选的不变", CamHub.REAL, c.camera)
    AppState.dialog = null
    for (i in 0 until 3) {
      engine.cam.on(2, DevHub.MSG, "stop")
      engine.cam.on(2, DevHub.MSG, "start")
      camLooper().idle()
      engine.changed()
      idle()
    }
    assertTrue("不反复弹", asked() === r)
    assertNull(AppState.dialog)
    shot("c13-expired")
    assertTrue(labels(), labels().contains("未授予相机权限"))
    // 用户到设置里打开了，回来马上接着给
    shadowOf(app).grantPermissions(Manifest.permission.CAMERA)
    engine.cam.visible(true)
    camLooper().idle()
    assertNull(engine.cam.problem())
    assertTrue(engine.cam.real())
    engine.cam.gone()
    camLooper().idle()
    camLooper("io").idle()
    VmGfx.setForTest(null, null)
    done()
  }

  /** 选了真实以后的整页，再加几种屏幕 */
  private fun full(name: String, w: Int = 411, h: Int = 891) {
    engine.setLocation(c, DevHub.FUZZY, 0.0, 0.0)
    engine.setCamera(c, CamHub.PICTURE)
    engine.setSensors(c, true)
    shot(name, w, h)
    for (e in listOf("位置", "相机", "传感器", "全部关闭")) assertTrue(e + labels(), labels().lines().contains(e))
  }

  @Test fun look() = full("n1", 411, 1000)

  @Test @Config(qualifiers = "+night") fun lookDark() = full("n2-dark", 411, 1000)

  @Test @Config(qualifiers = "+w320dp-h640dp-xxhdpi", fontScale = 1.5f) fun lookNarrowBig() = full("n3-big", 320, 1900)

  @Test @Config(qualifiers = "+w891dp-h411dp-land-xxhdpi") fun lookLandscape() = full("n4-land", 891, 411)

  @Test @Config(qualifiers = "+en") fun lookEnglish() {
    engine.setLocation(c, DevHub.FUZZY, 0.0, 0.0)
    shot("n5-en")
    for (e in listOf("Location", "Camera", "Sensors", "Turn all off")) assertTrue(e + labels(), labels().lines().contains(e))
    AppState.reset(Route.Usage(c.id))
    shot("u2-empty-en")
  }

  /** 全部关闭：三样一起关，关完按钮按不动 */
  @Test fun allOff() {
    full("n6", 411, 1000)
    fun button(): androidx.compose.ui.semantics.SemanticsNode {
      var r: androidx.compose.ui.semantics.SemanticsNode? = null
      fun walk(n: androidx.compose.ui.semantics.SemanticsNode) {
        if (n.config.contains(androidx.compose.ui.semantics.SemanticsActions.OnClick) && n.config.any { (it.value as? List<*>)?.any { t -> "$t" == "全部关闭" } == true }) r = n
        n.children.forEach(::walk)
      }
      fun views(v: View) {
        if (v is androidx.compose.ui.node.RootForTest) walk(v.semanticsOwner.rootSemanticsNode)
        if (v is android.view.ViewGroup) for (i in 0 until v.childCount) views(v.getChildAt(i))
      }
      views(a.window.decorView)
      return r!!
    }
    assertFalse(button().config.contains(androidx.compose.ui.semantics.SemanticsProperties.Disabled))
    button().config[androidx.compose.ui.semantics.SemanticsActions.OnClick].action!!()
    shot("n7-off", 411, 1000)
    assertEquals(listOf(DevHub.OFF, CamHub.OFF, DevHub.OFF), listOf(c.location, c.camera, c.sensors))
    assertTrue(button().config.contains(androidx.compose.ui.semantics.SemanticsProperties.Disabled))
  }

  @Test fun pages() {
    shot("1-default")
    assertEquals("位置 关闭 · 相机 关闭 · 传感器 关闭", privacyLine(c, 34))
    running()
    engine.setSensors(c, true)
    engine.setLocation(c, DevHub.FIXED, 39.90872, 116.39748)
    assertTrue("开机时没带上", engine.sensorsStale(c))
    assertEquals("位置 指定 · 相机 关闭 · 传感器 开启", privacyLine(c, 34))
    assertEquals("厂商系统先不给相机和传感器", "位置 指定 · 相机 关闭 · 传感器 关闭", privacyLine(c, 34, true))
    assertEquals("旧系统给不了的不写成给了", "位置 关闭 · 相机 关闭 · 传感器 开启", privacyLine(c, 33))
    shot("2-restart")
    AppState.reset(Route.VmSettings(c.id))
    shot("5-settings")
    done()
  }

  private fun hidden(): Boolean {
    AppState.refresh()
    idle()
    return a.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE != 0
  }

  @Test fun hidingFromScreenshotsIsAChoice() {
    assertFalse("默认不挡", c.noCapture)
    running()
    assertFalse(hidden())
    engine.setNoCapture(store.find(c.id)!!, true)
    assertTrue("马上生效", hidden())
    shot("7-no-capture")
    for (r in listOf(Route.Home, Route.Detail(c.id), Route.Screen(c.id), Route.Log(c.id))) {
      AppState.reset(r)
      assertTrue("哪一页都挡：$r", hidden())
    }
    AppState.reset(Route.Privacy(c.id))
    assertTrue("记住了", VmConfig.load(c.dir).noCapture)
    done()
    assertFalse("关机后放开", hidden())
    running()
    assertTrue("再开机又挡上", hidden())
    engine.setNoCapture(c, false)
    assertFalse(hidden())
    done()
  }

  @Test fun anotherPhoneWithoutTheChoiceIsNotHidden() {
    engine.setNoCapture(c, true)
    c = store.create("测试机")
    running()
    assertFalse(hidden())
    done()
  }

  private fun done() {
    set(engine, "vm", null)
    engine.current = null
  }
}

/** 传感器、定位那条线程的 looper：测试里要自己推着走 */
private object PhoneDevicesLooper {
  fun of(e: VmEngine) = shadowOf(DevHub::class.java.getDeclaredField("phone").run { isAccessible = true; get(e.dev) }.let { p ->
    (PhoneDevices::class.java.getDeclaredMethod("handler").run { isAccessible = true; invoke(p) } as android.os.Handler).looper
  })!!
}
