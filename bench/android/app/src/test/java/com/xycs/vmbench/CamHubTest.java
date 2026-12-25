package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.util.Range;
import android.util.Size;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

/** 虚拟机的相机驱动说的每一句怎么答、什么时候开关手机的相机、画面转多少。驱动的话照它的源码写 */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = 35)
public class CamHubTest {
  @Rule public TemporaryFolder tmp = new TemporaryFolder();

  private int lenses = 3;
  private boolean allowed = true, land;
  private int phoneTurn = 90;
  private boolean hasFrame = true;
  private int turn;
  private final List<String> did = new ArrayList<>(), said = new ArrayList<>(), frames = new ArrayList<>();
  private final ArrayDeque<Runnable> todo = new ArrayDeque<>();
  private Runnable later;
  private int changes;
  private CamHub hub;
  private VmConfig c;

  @Before public void setUp() throws Exception {
    c = new VmConfig("vm1", tmp.newFolder("vm1"));
    hub = new CamHub(new CamHub.Phone() {
      @Override public int lenses() { return lenses; }
      @Override public boolean allowed() { return allowed; }
      @Override public void open(boolean front, int t) { turn = t; did.add(front ? "open front" : "open back"); }
      @Override public void close() { did.add("close"); }
      @Override public boolean latest(CamHub.Use u) {
        if (!hasFrame) return false;
        CamHub.Pic p = new CamHub.Pic();
        p.w = 1280;
        p.h = 960;
        p.rotate = phoneTurn;
        return u.with(p);
      }
      @Override public void post(Runnable r, long ms) {
        if (ms > 0) later = r;
        else todo.add(r);
      }
      @Override public void cancel(Runnable r) { if (later == r) later = null; }
    }, new CamHub.Out() {
      @Override public boolean send(int id, byte[] d, int n) { return said.add(id + " " + new String(d, 0, n)); }
      @Override public boolean frame(int id, long at, int w, int h, boolean rgba, CamHub.Pic p) {
        frames.add(id + "@" + at + " " + w + "x" + h + (rgba ? " rgba " : " yuv ") + (p == null ? "black" : p.w + "x" + p.h + (p.fit ? " fit " : " fill ") + p.rotate));
        return true;
      }
    }, () -> land, () -> changes++);
  }

  @After public void nothingLeft() {
    run();
  }

  private void run() {
    while (!todo.isEmpty()) todo.poll().run();
  }

  private void on(int id, int what, String t) {
    assertTrue(t, hub.on(id, what, t));
    run();
  }

  private String ask(int id, String t) {
    said.clear();
    on(id, DevHub.MSG, t);
    assertEquals("每句答一次：" + t, 1, said.size());
    return said.get(0).substring((id + " ").length());
  }

  private String frame(int id, int w, int h, boolean rgba) {
    frames.clear();
    assertEquals("ok", ask(id, "frame dim=" + w + "x" + h + " pix=" + (rgba ? 876758866 : 842093913) + " offset=4096 whiteb=1,1,1 expcomp=1 time=0"));
    assertEquals(1, frames.size());
    return frames.get(0);
  }

  private void boot(String how) {
    c.camera = how;
    hub.start(c, hub.lensFor(c, 0));
    run();
  }

  /** 打开一个相机，照驱动的顺序 */
  private void openCam(int id, String name) {
    on(id, DevHub.OPEN, "camera:name=" + name);
    assertEquals("ok", ask(id, "connect"));
    assertEquals("ok", ask(id, "start"));
  }

  private void closeCam(int id) {
    assertEquals("ok", ask(id, "stop"));
    assertEquals("ok", ask(id, "disconnect"));
    on(id, DevHub.CLOSE, "camera:name=x");
  }

  private String did() {
    String s = String.join(", ", did);
    did.clear();
    return s;
  }

  @Test public void whichCameras() {
    c.camera = CamHub.OFF;
    assertEquals(0, hub.lensFor(c, 0));
    c.camera = CamHub.REAL;
    assertEquals(3, hub.lensFor(c, 34));
    assertEquals("13 的驱动不一样", 0, hub.lensFor(c, 33));
    lenses = CamHub.FRONT;
    assertEquals(CamHub.FRONT, hub.lensFor(c, 36));
    assertFalse(hub.none(c));
    lenses = 0;
    assertTrue(hub.none(c));
    c.camera = CamHub.PICTURE;
    assertEquals("图片不用手机的相机", 3, hub.lensFor(c, 0));
    assertEquals("vm.camera=both vm.camera=back vm.camera=front", CamHub.arg(3) + " " + CamHub.arg(1) + " " + CamHub.arg(2));
    // 驱动的解析：一行一个，按空格切，name、dir、framedims 都要有
    String[] l = CamHub.list(3).split("\n", -1);
    assertEquals(3, l.length);
    assertEquals("name=back channel=0 pix=876758866 dir=back framedims=" + CamHub.SIZES, l[0]);
    assertTrue(l[1], l[1].startsWith("name=front ") && l[1].contains(" dir=front "));
    for (String d : CamHub.SIZES.split(",")) assertTrue(d, d.matches("\\d+x\\d+"));
    assertTrue("一次发得完", CamHub.list(3).length() < 1000);
  }

  @Test public void aSession() {
    boot(CamHub.REAL);
    assertFalse(hub.ready);
    on(1, DevHub.OPEN, "camera");
    assertEquals("ok:" + CamHub.list(3), ask(1, "list"));
    on(1, DevHub.CLOSE, "camera");
    assertTrue(hub.ready);
    assertEquals("开机时问一下不用动手机的相机", "", did());
    hasFrame = false;
    openCam(2, "back");
    assertEquals("open back", did());
    assertTrue(hub.asked());
    assertEquals("还没拍到时给黑的，不让它等", "2@4096 640x480 rgba black", frame(2, 640, 480, true));
    hasFrame = true;
    assertEquals("2@4096 640x480 rgba 1280x960 fill 0", frame(2, 640, 480, true));
    assertEquals("2@4096 1280x720 yuv 1280x960 fill 0", frame(2, 1280, 720, false));
    assertEquals("后置相机", hub.now());
    closeCam(2);
    assertEquals("close", did());
    assertEquals("", hub.now());
    assertFalse(hub.asked());
    openCam(3, "front");
    assertEquals("open front", did());
    assertEquals("前置相机", hub.now());
    on(3, DevHub.CLOSE, "camera:name=front");  // 没说 stop 就没了
    assertEquals("close", did());
  }

  @Test public void badQueriesAreAnsweredToo() {
    boot(CamHub.PICTURE);
    openCam(2, "back");
    frames.clear();
    for (String q : new String[] {"frame ", "frame dim=640 pix=1 offset=0", "frame dim=640x480 pix=1 offset=0", "frame dim=640x480 pix=876758866 offset=-1",
        "frame dim=99999x480 pix=876758866 offset=0", "frame dim=640x480 pix=876758866", "frame dim=axb pix=876758866 offset=0", "frame dim=1x1 pix=876758866 offset=0"})
      assertEquals(q, "ko:frame", ask(2, q));
    assertEquals("ko:what", ask(2, "zoom"));
    assertTrue(frames.isEmpty());
    // 没开始就要画面、不认识的连接
    on(9, DevHub.OPEN, "camera:name=back");
    assertTrue(frame(9, 640, 480, true).endsWith("black"));
    assertFalse("不是相机的", hub.on(77, DevHub.MSG, "frame "));
    assertFalse(hub.on(78, DevHub.OPEN, "gps"));
  }

  /** 摆正：手机相机的画面顺时针转 90 是正的（多数手机），虚拟机里的 App 也会这么转 */
  @Test public void rotation() {
    boot(CamHub.REAL);
    openCam(2, "back");
    assertEquals("竖着：原样", 0, turnOf(2));
    land = true;
    phoneTurn = 0;  // 手机横过来，后置 90 - 90
    assertEquals("两边都横着：还是原样", 0, turnOf(2));
    phoneTurn = 180;  // 往另一边横
    assertEquals(180, turnOf(2));
    land = false;
    phoneTurn = 270;  // 装反了的相机
    assertEquals(180, turnOf(2));
    closeCam(2);
    openCam(3, "front");
    phoneTurn = 270;  // 多数手机的前置
    assertEquals(180, turnOf(3));
    land = true;
    phoneTurn = 0;  // 270 + 90
    assertEquals(180, turnOf(3));
    closeCam(3);
    c.camera = CamHub.PICTURE;
    hub.apply();
    run();
    land = false;
    openCam(4, "back");
    assertEquals("图片要倒着转，那边转回来才是正的", 270, turnOf(4));
    land = true;
    assertEquals(0, turnOf(4));
    openCam(5, "front");
    assertEquals(180, turnOf(5));
    land = false;
    assertEquals(270, turnOf(5));
  }

  private int turnOf(int id) {
    String f = frame(id, 640, 480, true);
    return Integer.parseInt(f.substring(f.lastIndexOf(' ') + 1));
  }

  @Test public void takenByAnotherApp() {
    boot(CamHub.REAL);
    openCam(2, "back");
    int first = turn;
    hub.failed(first, "手机的相机正被别的 App 用着");
    run();
    assertEquals("open back, close", did());
    assertEquals("手机的相机正被别的 App 用着", hub.problem());
    assertEquals("", hub.now());
    assertTrue(frame(2, 640, 480, true).endsWith("black"));
    hub.failed(first, "晚到的");
    run();
    assertEquals("手机的相机正被别的 App 用着", hub.problem());
    Runnable r = later;
    r.run();
    assertEquals("过一会儿再试", "open back", did());
    assertEquals("试的时候不闪", "手机的相机正被别的 App 用着", hub.problem());
    hub.failed(first, "上一次的，晚到了");
    run();
    assertEquals("", did());
    assertTrue(frame(2, 640, 480, true).endsWith("fill 0"));
    assertNull("有画面了", hub.problem());
    assertEquals("后置相机", hub.now());
    hub.failed(turn, "手机的相机出错了");
    run();
    closeCam(2);
    assertNull("没人用了就不再试", later);
    assertNull(hub.problem());
  }

  @Test public void background() {
    boot(CamHub.REAL);
    openCam(2, "back");
    did();
    hub.visible(false);
    run();
    assertEquals("close", did());
    assertEquals("", hub.now());
    assertTrue(frame(2, 640, 480, true).endsWith("black"));
    closeCam(2);
    openCam(3, "front");
    assertEquals("后台里不开", "", did());
    hub.visible(true);
    run();
    assertEquals("回来接着给", "open front", did());
    hub.failed(turn, "手机的相机打不开");
    run();
    hub.visible(false);
    run();
    assertNull("后台里不试", later);
    did();
    hub.visible(true);
    run();
    assertEquals("open front", did());
  }

  @Test public void permissionAndMissingLens() {
    allowed = false;
    boot(CamHub.REAL);
    openCam(2, "back");
    assertEquals("", did());
    assertEquals("手机没允许这个 App 用相机", hub.problem());
    assertTrue(frame(2, 640, 480, true).endsWith("black"));
    allowed = true;
    hub.visible(true);
    run();
    assertEquals("open back", did());
    frame(2, 640, 480, true);
    assertNull(hub.problem());
    lenses = CamHub.BACK;
    closeCam(2);
    did();
    openCam(3, "front");
    assertEquals("", did());
    assertEquals("这部手机没有前置相机", hub.problem());
  }

  @Test public void switchingWhileRunning() {
    boot(CamHub.REAL);
    openCam(2, "back");
    did();
    c.camera = CamHub.PICTURE;
    hub.apply();
    run();
    assertEquals("换成图片：手机的马上关", "close", did());
    assertEquals("图片代替相机", hub.now());
    assertEquals("2@4096 640x480 rgba 720x960 fit 270", frame(2, 640, 480, true));
    c.camera = CamHub.OFF;
    hub.apply();
    run();
    assertTrue(frame(2, 640, 480, true).endsWith("black"));
    assertEquals("", hub.now());
    c.camera = CamHub.REAL;
    hub.apply();
    run();
    assertEquals("open back", did());
    hub.gone();
    run();
    assertEquals("虚拟机没了", "close", did());
    assertEquals(0, hub.lens);
    assertFalse(hub.ready);
    boot(CamHub.OFF);
    hub.apply();
    hub.visible(true);
    assertTrue("关着时什么也不做", todo.isEmpty());
  }

  /** 两个一起开着：手机一次只开一个，给后开的；关掉它以后还给前一个 */
  @Test public void twoAtOnce() {
    boot(CamHub.REAL);
    openCam(2, "back");
    openCam(3, "front");
    assertEquals("open back, close, open front", did());
    assertTrue(frame(2, 640, 480, true).endsWith("black"));
    assertFalse(frame(3, 640, 480, true).endsWith("black"));
    closeCam(3);
    assertEquals("close, open back", did());
    assertFalse(frame(2, 640, 480, true).endsWith("black"));
  }

  @Test public void thePicture() throws Exception {
    CamHub.Pic t = CamPicture.load(c.dir);
    assertEquals("没选就是测试画面", "720x960", t.w + "x" + t.h);
    assertTrue(t.y.isDirect() && t.y.capacity() == 720 * 960 && t.u.capacity() == 720 * 960 / 4 && t.v.capacity() == t.u.capacity());
    assertEquals(255, t.y.get(300 * 720) & 255);       // 最左边那条是白的
    assertEquals(29, t.y.get(300 * 720 + 600) & 255);  // 第七条是蓝的
    assertEquals(255, t.u.get(150 * 360 + 300) & 255, 1);

    // 一张大的：左红右绿，缩小存下来
    Bitmap b = Bitmap.createBitmap(3000, 1500, Bitmap.Config.ARGB_8888);
    b.eraseColor(Color.RED);
    for (int x = 1500; x < 3000; x += 100) for (int y = 0; y < 1500; y += 100) b.setPixels(green(), 0, 100, x, y, 100, 100);
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    b.compress(Bitmap.CompressFormat.PNG, 100, o);
    Uri u = Uri.parse("content://x/1");
    Shadows.shadowOf(RuntimeEnvironment.getApplication().getContentResolver()).registerInputStreamSupplier(u, () -> new ByteArrayInputStream(o.toByteArray()));
    CamPicture.save(RuntimeEnvironment.getApplication(), u, c.dir);
    CamHub.Pic p = CamPicture.load(c.dir);
    assertEquals("1280x640", p.w + "x" + p.h);
    assertEquals(76, p.y.get(320 * 1280 + 200) & 255, 3);
    assertEquals(150, p.y.get(320 * 1280 + 1100) & 255, 3);
    assertEquals(255, p.v.get(160 * 640 + 100) & 255, 3);

    Uri bad = Uri.parse("content://x/2");
    Shadows.shadowOf(RuntimeEnvironment.getApplication().getContentResolver()).registerInputStreamSupplier(bad, () -> new ByteArrayInputStream(new byte[] {1, 2, 3}));
    try {
      CamPicture.save(RuntimeEnvironment.getApplication(), bad, c.dir);
      throw new AssertionError("不是图片");
    } catch (IOException e) {
      assertEquals("打不开这张图片", e.getMessage());
    }
    assertEquals("原来那张还在", "1280x640", CamPicture.load(c.dir).w + "x" + CamPicture.load(c.dir).h);
    assertEquals("没留下半个文件", 1, new File(c.dir, ".").list().length);
  }

  private static int[] green() {
    int[] g = new int[100 * 100];
    java.util.Arrays.fill(g, Color.GREEN);
    return g;
  }

  private static String size(String all) {
    Size[] s = java.util.Arrays.stream(all.split(" ")).map(x -> new Size(Integer.parseInt(x.split("x")[0]), Integer.parseInt(x.split("x")[1]))).collect(Collectors.toList()).toArray(new Size[0]);
    return String.valueOf(PhoneCamera.pick(s));
  }

  @Test @SuppressWarnings("unchecked") public void whatThePhoneCameraGives() {
    assertEquals("1280x960", size("4000x3000 1920x1080 1280x960 1280x720 640x480"));
    assertEquals("1440x1080", size("4000x3000 1920x1080 1440x1080 1280x720"));
    assertEquals("没有合适的 4:3", "1920x1080", size("1920x1080 3840x2160 1280x720 640x480"));
    assertEquals("都不够大", "1280x720", size("640x480 1280x720 800x600"));
    assertNull(PhoneCamera.pick(null));
    assertEquals("[15, 30]", String.valueOf(PhoneCamera.fps(new Range[] {new Range<>(30, 30), new Range<>(15, 30), new Range<>(30, 60), new Range<>(24, 24)})));
    assertEquals("[15, 15]", String.valueOf(PhoneCamera.fps(new Range[] {new Range<>(15, 15)})));
    assertNull(PhoneCamera.fps(null));
  }
}
