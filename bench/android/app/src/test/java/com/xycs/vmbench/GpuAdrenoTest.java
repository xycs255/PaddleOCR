package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** 手机自带的驱动：开机前看文件、开机时听包装驱动说话。文件是自己拼的，只有头和动态段 */
public class GpuAdrenoTest {
  @Rule public final TemporaryFolder tmp = new TemporaryFolder();

  /** 拼一个最小的 64 位 ARM 动态库；动态段里写的是内存地址（比文件位置多 0x10000），id 是 build-id */
  static byte[] elf(String soname, int id, String... needed) {
    ByteArrayOutputStream names = new ByteArrayOutputStream();
    names.write(0);
    long[] at = new long[needed.length + 1];
    for (int i = 0; i <= needed.length; i++) {
      at[i] = names.size();
      byte[] n = ((i == 0 ? soname : needed[i - 1]) + "\0").getBytes(StandardCharsets.UTF_8);
      names.write(n, 0, n.length);
    }
    int dyn = 64 + 3 * 56, str = dyn + 16 * (needed.length + 4), note = str + names.size() + 3 & ~3, len = note + 20;
    ByteBuffer b = ByteBuffer.allocate(len).order(ByteOrder.LITTLE_ENDIAN);
    b.putInt(0, 0x464c457f).put(4, (byte) 2).put(5, (byte) 1).putShort(16, (short) 3).putShort(18, (short) 183).putLong(32, 64).putShort(54, (short) 56).putShort(56, (short) 3);
    long[][] ph = {{1, 0, 0x10000, len}, {2, dyn, 0x10000 + dyn, str - dyn}, {4, note, 0x10000 + note, 20}};
    for (int i = 0; i < 3; i++) b.putInt(64 + i * 56, (int) ph[i][0]).putLong(72 + i * 56, ph[i][1]).putLong(80 + i * 56, ph[i][2]).putLong(96 + i * 56, ph[i][3]);
    int p = dyn;
    for (int i = 1; i <= needed.length; i++, p += 16) b.putLong(p, 1).putLong(p + 8, at[i]);
    b.putLong(p, 5).putLong(p + 8, 0x10000 + str).putLong(p + 16, 10).putLong(p + 24, names.size()).putLong(p + 32, 14).putLong(p + 40, at[0]);
    b.position(str);
    b.put(names.toByteArray());
    b.putInt(note, 4).putInt(note + 4, 4).putInt(note + 8, 3).putInt(note + 12, 0x554e47).putInt(note + 16, id);
    return b.array();
  }

  /** 像一部能用的手机：/vendor/lib64 */
  static File phone(File dir, int id) throws Exception {
    new File(dir, "hw").mkdirs();
    for (String f : GpuAdreno.FILES) {
      String n = new File(f).getName();
      Files.write(new File(dir, f).toPath(), n.startsWith("vulkan") ? elf(n, id, "libgsl.so", "libadreno_utils.so", "libllvm-glnext.so", "libc++.so", "libc.so", "vendor.qti.hardware.display.mapper@4.0.so") : elf(n, id, "libc.so"));
    }
    return dir;
  }

  @Test public void whatIsOnThePhone() throws Exception {
    File d = phone(tmp.newFolder(), 0x04030201);
    GpuAdreno.Check c = GpuAdreno.check(d, true);
    assertNull(c.why, c.why);
    assertEquals("01020304,01020304,01020304,01020304,01020304", c.build);
    assertEquals(5, c.files.size());
    assertEquals(new File(d, "hw/vulkan.adreno.so"), c.files.get("gpu/adreno/vulkan.adreno.so"));
    assertFalse(c.build.equals(GpuAdreno.check(phone(tmp.newFolder(), 9), true).build));
    assertTrue(GpuAdreno.check(d, false).why.contains("安装包里没有"));
    assertEquals("手机里没有高通的 Vulkan 驱动", GpuAdreno.check(tmp.newFolder(), true).why);
    File vk = new File(d, "hw/vulkan.adreno.so");
    byte[] good = Files.readAllBytes(vk.toPath());
    assertEquals("", c.oddText());
    // 没见过的库不挡，全列出来
    File gsl = new File(d, "libgsl.so");
    byte[] goodGsl = Files.readAllBytes(gsl.toPath());
    Files.write(vk.toPath(), elf("vulkan.adreno.so", 1, "libc.so", "libbrandnew.so", "libtwo.so"));
    Files.write(gsl.toPath(), elf("libgsl.so", 1, "libtwo.so", "libthree.so"));
    c = GpuAdreno.check(d, true);
    assertNull(c.why, c.why);
    assertEquals(5, c.files.size());
    assertEquals("（要的库里没见过：libbrandnew.so（vulkan.adreno.so）、libtwo.so（vulkan.adreno.so、libgsl.so）、libthree.so（libgsl.so））", c.oddText());
    Files.write(gsl.toPath(), goodGsl);
    Files.write(vk.toPath(), elf("other.so", 1, "libc.so"));
    assertTrue(GpuAdreno.check(d, true).why.contains("名字对不上"));
    byte[] arm32 = good.clone();
    arm32[4] = 1;
    Files.write(vk.toPath(), arm32);
    assertTrue(GpuAdreno.check(d, true).why.contains("不是 64 位 ARM"));
    // 截断的、每个字节被改坏的：只会说用不了，不会抛别的
    for (int n = 0; n < good.length; n++) {
      Files.write(vk.toPath(), Arrays.copyOf(good, n));
      assertNotNull("截到 " + n, GpuAdreno.check(d, true).why);
    }
    for (int i = 0; i < 400 && i < good.length; i++) {
      byte[] bad = good.clone();
      bad[i] ^= (byte) 0xff;
      Files.write(vk.toPath(), bad);
      GpuAdreno.check(d, true);
    }
    new File(d, "libgsl.so").delete();
    Files.write(vk.toPath(), good);
    assertEquals("手机里没有 libgsl.so", GpuAdreno.check(d, true).why);
  }

  static String said(String s) {
    return "kgslpt: note of pid 512 (surfaceflinger) of 512: vmadreno: " + s;
  }

  @Test public void allTheWay() {
    GpuAdreno.Progress p = new GpuAdreno.Progress();
    assertEquals("手机自带驱动：加载…", p.summary(null));
    assertNull(p.line(said("surfaceflinger ok=all v=512.800.72 api=1.3 device=Adreno (TM) 830"), 20));
    assertEquals("手机自带驱动：加载✓ 实例✓ 设备✓ 20.0s 缓冲…；Adreno (TM) 830，驱动 512.800.72", p.summary(null));
    assertNull(p.line(said("surfaceflinger buf 1080x2376 fmt=1 stride=1088"), 21));
    assertEquals("手机自带驱动：加载✓ 实例✓ 设备✓ 20.0s 缓冲✓ 21.0s 第一帧✗（图形服务退出了）；Adreno (TM) 830，驱动 512.800.72", p.summary("图形服务退出了"));
    assertNull(p.line(said("surfaceflinger firstframe"), 22));
    GpuAdreno.Progress q = new GpuAdreno.Progress();
    for (String s : new String[] {"ok=all v=1 api=1.3 device=Adreno", "buf 1x1 fmt=1 stride=1", "firstframe", "submit r=-3"}) q.line(said("surfaceflinger " + s), s.startsWith("submit") ? 300 : 20);
    assertTrue(q.summary(null), q.summary(null).contains("第一帧✓ 20.0s 后来✗ 300.0s（图形服务交给显卡的画面没被收下"));
    assertNull(p.line(said("com.a.b ok=cxx fail=gsl r=0 why=x"), 23));
    assertEquals("手机自带驱动：加载✓ 实例✓ 设备✓ 20.0s 缓冲✓ 21.0s 第一帧✓ 22.0s；Adreno (TM) 830，驱动 512.800.72；1 个程序自己换成了 Turnip", p.summary(null));
  }

  @Test public void whereItStopped() {
    GpuAdreno.Progress p = new GpuAdreno.Progress();
    String why = p.line(said("surfaceflinger ok=cxx,gsl,utils fail=glnext r=0 why=cannot locate symbol \"foo\""), 20);
    assertEquals("驱动在虚拟机里加载不了（glnext cannot locate symbol \"foo\"）", why);
    assertEquals("手机自带驱动：加载✗ 20.0s（" + why + "），已改用 Turnip", p.summary(null));
    assertFalse(p.lost());
    p = new GpuAdreno.Progress();
    assertNull(p.line("kgslpt: qcom refused cmd=0xc0400946 GPU_COMMAND why=flags err=-22 flags=0x10 arg=0x0 list=0x20 aux=0x0 pid=512 surfaceflinger", 19));
    why = p.line(said("surfaceflinger ok=cxx,gsl,utils,glnext,qgl,stub,mapper,adreno,hmi,instance fail=create r=-3 why=vkCreateDevice"), 20);
    assertTrue(why, why.startsWith("驱动打不开显卡（create r=-3 vkCreateDevice）；内核没放行 cmd=0xc0400946 GPU_COMMAND why=flags"));
    assertTrue(p.summary(null), p.summary(null).startsWith("手机自带驱动：加载✓ 实例✓ 设备✗ 20.0s（"));
    // 起不来的那一步是实例本身
    p = new GpuAdreno.Progress();
    p.line(said("surfaceflinger ok=cxx,gsl,utils,glnext,qgl,stub,mapper,adreno,hmi fail=instance r=-9 why=x"), 20);
    assertTrue(p.summary(null), p.summary(null).startsWith("手机自带驱动：加载✓ 实例✗ 20.0s（驱动起不来"));
  }

  private static String refused(String cmd, String name, String why, String flags, int pid) {
    return "[   19.0] kgslpt: qcom refused cmd=" + cmd + " " + name + " why=" + why + " err=-22 flags=" + flags + " arg=0x0 list=0x0 aux=0x0 pid=" + pid + " surfaceflinger";
  }

  /** 没放行的一种不落；原因里说的是要紧的那条，不是碰巧最先的 */
  @Test public void everyRefusalIsKept() {
    GpuAdreno.Progress p = new GpuAdreno.Progress();
    assertEquals("", p.details());
    assertFalse(p.takeNews());
    assertNull(p.line(refused("0x40180932", "?", "unknown", "0x0", 512), 19));
    assertTrue(p.takeNews());
    assertFalse(p.takeNews());
    assertNull(p.line(refused("0xc040094a", "GPU_COMMAND", "pre", "0x8", 512), 20));
    assertNull(p.line(refused("0xc040094a", "GPU_COMMAND", "pre", "0x8", 600), 20));
    assertNull(p.line(refused("0xc040094a", "GPU_COMMAND", "pre", "0xc", 600), 20));
    assertNull(p.line(refused("0xc0200999", "SYNCSOURCE", "pre", "0x1", 600), 20));
    String why = p.line(said("surfaceflinger ok=cxx,gsl,utils,glnext,qgl,stub,mapper,adreno,hmi,instance fail=create r=-3 why=x"), 21);
    assertTrue(why, why.endsWith("；内核没放行 cmd=0xc040094a GPU_COMMAND why=pre flags=0xc surfaceflinger"));
    assertEquals("\n内核没放行的 4 种：\n  cmd=0xc040094a GPU_COMMAND why=pre：flags=0x8 surfaceflinger；flags=0xc surfaceflinger"
        + "\n  cmd=0x40180932 ? why=unknown：flags=0x0 surfaceflinger\n  cmd=0xc0200999 SYNCSOURCE why=pre：flags=0x1 surfaceflinger", p.details());
    // 虚拟机里乱写也撑不爆：种数、字数都有数
    for (int i = 0; i < 500; i++) p.line(refused("0xc040094a", "GPU_COMMAND", "pre", "0x" + i + "00000000000000000000000000000000000", 1), 22);
    assertTrue(p.details(), p.details().length() < 2700 && p.details().startsWith("\n内核没放行的 64 种：") && p.details().matches("(?s).*还有 \\d+ 种没列"));
  }

  /** 别的程序换成 Turnip、提交没成：说得出几种原因，不算图形服务的错 */
  @Test public void whyOthersSwitched() {
    GpuAdreno.Progress p = new GpuAdreno.Progress();
    for (String a : new String[] {"com.a", "com.b"}) assertNull(p.line(said(a + " ok=cxx fail=gsl r=0 why=no such file"), 30));
    assertNull(p.line(said("com.c submit r=5"), 31));
    assertNull(p.line(said("com.c device r=-3"), 31));
    assertNull(p.line(said("com.d ok=cxx fail=qgl r=0 why=y"), 32));
    assertEquals("\n别的程序出的错（前 3 种）：\n  com.a：gsl r=0 no such file\n  com.c：submit r=5\n  com.c：device r=-3", p.details());
    assertTrue(p.summary(null), p.summary(null).endsWith("；3 个程序自己换成了 Turnip"));
    assertNull(p.dead());
  }

  /** 接手以后图形服务的提交、建设备没成：自己换不回 Turnip，要马上重启 */
  @Test public void submitFailed() {
    for (String s : new String[] {"submit r=5", "device r=-3"}) {
      GpuAdreno.Progress p = new GpuAdreno.Progress();
      p.line(said("surfaceflinger ok=all v=512.800.72 api=1.3 device=Adreno (TM) 830"), 20);
      p.line(refused("0xc040094a", "GPU_COMMAND", "pre", "0x8", 512), 20);
      String why = p.line(said("surfaceflinger " + s), 21.25);
      assertTrue(why, why.contains("（" + s + "）；内核没放行 cmd=0xc040094a GPU_COMMAND why=pre flags=0x8"));
      assertEquals(why, p.dead());
      assertFalse(p.lost());
      assertTrue(p.summary(null), p.summary(null).startsWith("手机自带驱动：加载✓ 实例✓ 设备✓ 20.0s 缓冲✗ 21.3s（" + why));
      assertFalse(p.summary(null), p.summary(null).contains("已改用 Turnip"));
    }
    assertNull(new GpuAdreno.Progress().line(said("surfaceflinger device r=0"), 1));
  }

  /** 图形服务丢一次显卡就算；别的程序要短时间里好几次；不是包装驱动说的不认 */
  @Test public void lostDevices() {
    GpuAdreno.Progress p = new GpuAdreno.Progress();
    assertNotNull(p.line(said("surfaceflinger lost at=QueueSubmit"), 50));
    assertTrue(p.lost());
    p = new GpuAdreno.Progress();
    assertNull(p.line(said("com.a lost at=QueueSubmit"), 50));
    assertNull(p.line(said("com.b lost at=QueueSubmit"), 60));
    assertNull("隔得久", p.line(said("com.c lost at=QueueSubmit"), 2000));
    assertNull(p.line(said("com.d lost at=QueueSubmit"), 2001));
    assertNotNull(p.line(said("com.e lost at=QueueSubmit"), 2002));
    p = new GpuAdreno.Progress();
    assertNull(p.line("logd: vmadreno: surfaceflinger lost at=QueueSubmit", 1));
    assertNull("认不出某种缓冲，只记下", p.line(said("surfaceflinger ahb 16x16 r=-3 fmt=54"), 1));
    assertTrue(p.summary(null), p.summary(null).contains("ahb 16x16 r=-3 fmt=54"));
    assertNotNull(p.line(said("surfaceflinger image 1080x2376 r=-3 mapper=0 fmt=1"), 2));
  }

  /** 试画画错了：图形服务自己换了，别的程序没换，要马上重启；错几个点、没试成只写下来 */
  @Test public void triedToDraw() {
    String all = "surfaceflinger ok=cxx,gsl,utils,glnext,qgl,stub,mapper,adreno,hmi,instance fail=";
    for (String s : new String[] {"pitch r=0 why=600x400 pitch=0/2560 off=0", "draw r=2 why=timeout"}) {
      GpuGuard g = new GpuGuard(true);
      assertEquals(GpuGuard.FAIL, g.line(said(all + s), 7, false));
      assertTrue(g.why(), g.dead());
      assertTrue(g.why(), g.why().contains(s.startsWith("pitch") ? "行距弄错了（pitch 600x400 pitch=0/2560 off=0）" : "画出来不对（draw r=2 timeout）"));
    }
    GpuAdreno.Progress p = new GpuAdreno.Progress();
    assertNull(p.line(said("surfaceflinger ok=all v=512.800.67 api=1.3 draw=ok device=Adreno (TM) 830"), 7));
    assertEquals("手机自带驱动：加载✓ 实例✓ 设备✓ 7.0s 缓冲…；Adreno (TM) 830，驱动 512.800.67", p.summary(null));
    p = new GpuAdreno.Progress();
    assertNull(p.line(said("surfaceflinger ok=all v=512.800.67 api=1.3 draw=skip:sync:13 device=Adreno (TM) 830"), 7));
    assertTrue(p.summary(null), p.summary(null).endsWith("，驱动 512.800.67；试画：skip:sync:13"));
  }

  /** 每种缓冲的形状写进摘要；和真的不一样的：图形服务的要重启，别的程序的只记下 */
  @Test public void shapes() {
    GpuAdreno.Progress p = new GpuAdreno.Progress();
    p.line(said("surfaceflinger ok=all v=1 api=1.3 draw=ok device=Adreno"), 7);
    assertNull(p.line(said("surfaceflinger buf 1440x3168 fmt=1 stride=1472 pitch=5888/5888 off=0 size=18653184"), 7));
    assertNull(p.line(said("surfaceflinger shape 64x64 fmt=22 stride=64 pitch=512/512 off=0 size=32768"), 8));
    assertEquals("\n画面缓冲（行距是 驱动定的/真正的）：1440x3168 fmt=1 stride=1472 pitch=5888/5888 off=0 size=18653184；64x64 fmt=22 stride=64 pitch=512/512 off=0 size=32768", p.details());
    String bad = "badshape 1440x3168 fmt=1 stride=1472 pitch=0/5888 off=0 size=0";
    assertNull(p.line(said("com.a " + bad), 9));
    assertTrue(p.details(), p.details().endsWith("\n  com.a：" + bad));
    assertNull(p.dead());
    String why = p.line(said("surfaceflinger " + bad), 10);
    assertTrue(why, why.contains("行距和真的不一样") && why.contains("pitch=0/5888"));
    assertEquals(why, p.dead());
  }

  /** 到了桌面可是全黑（v182 的真机）：换回 Turnip 重启一次。不黑的只写进摘要；图形服务早就是 Turnip 在画的不怪它 */
  @Test public void blackScreen() {
    String ready = said("surfaceflinger ok=all v=512.800.67 api=1.3 draw=ok device=Adreno (TM) 830");
    String black = "[   40.1] kgslpt: note of pid 2100 (sh) of 2100: vmadreno: screen black", ok = black.replace("black", "ok");
    GpuGuard g = new GpuGuard(true);
    g.line(ready, 7, false);
    g.booted();
    assertEquals(GpuGuard.FAIL, g.line(black, 40, false));
    assertTrue(g.retry());
    assertEquals("到了桌面，可是画面一直是全黑的", g.why());
    assertTrue(g.adreno.summary(g.why()), g.adreno.summary(g.why()).contains("40.0s（到了桌面，可是画面一直是全黑的）"));
    assertEquals(GpuGuard.NONE, g.line(black, 41, false));
    // 先有一次提交没成、没重启，后来看到是黑的：还是要重启
    g = new GpuGuard(true);
    g.line(ready, 7, false);
    g.booted();
    g.line(said("surfaceflinger submit r=-3"), 20, false);
    assertFalse(g.retry());
    assertEquals(GpuGuard.FAIL, g.line(black, 40, false));
    assertTrue(g.retry());
    g = new GpuGuard(true);
    g.line(ready, 7, false);
    g.booted();
    assertEquals(GpuGuard.NONE, g.line(ok, 30, false));
    assertFalse(g.failed());
    assertTrue(g.adreno.summary(null), g.adreno.summary(null).endsWith("；到桌面后看过，不是全黑"));
    g = new GpuGuard(true);
    g.line(said("surfaceflinger ok=cxx fail=gsl r=0 why=x"), 7, false);
    g.booted();
    assertEquals(GpuGuard.NONE, g.line(black, 40, false));
    assertFalse(g.retry());
  }

  @Test public void whoDrewTheDesktop() {
    assertEquals("桌面是手机自带的驱动画的\n", GpuAdreno.drawnBy("x\n GLES: Google (Qualcomm), ANGLE (Qualcomm, Vulkan 1.1.0 (Adreno (TM) 830), 1.1)"));
    assertEquals("桌面不是手机自带的驱动画的\n", GpuAdreno.drawnBy("GLES: Google, ANGLE (Vulkan 1.3 (Turnip Adreno (TM) 830))"));
    assertEquals("", GpuAdreno.drawnBy(null));
  }

  /** 虚拟机报的两个新代码；不行时说的是换 Turnip */
  @Test public void guard() {
    GpuGuard g = new GpuGuard(true);
    assertEquals(GpuGuard.FAIL, g.line("vinit: VMGPU FAIL alib libgsl.so", 1, false));
    assertEquals("手机的驱动没带全（alib libgsl.so）", g.why());
    assertTrue(g.retry());
    String t = GpuGuard.failText("甲", g.why(), true, true);
    assertTrue(t, t.contains("换回 Turnip") && !t.contains("兼容图形"));
    g = new GpuGuard(true);
    assertEquals(GpuGuard.FAIL, g.line(said("surfaceflinger ok= fail=cxx r=0 why=x"), 1, false));
    assertFalse("这次已经是 Turnip 在画，不用重启", g.retry());
    assertEquals(GpuGuard.NONE, new GpuGuard().line(said("surfaceflinger ok= fail=cxx r=0 why=x"), 1, false));
    // 到了桌面以后提交没成只记下，接着看：图形服务反复崩、丢了显卡，都要重启
    String ready = said("surfaceflinger ok=all v=512.800.72 api=1.3 device=Adreno (TM) 830"), submit = said("surfaceflinger submit r=-3");
    for (boolean crash : new boolean[] {true, false}) {
      g = new GpuGuard(true);
      g.line(ready, 20, false);
      g.booted();
      assertEquals(GpuGuard.FAIL, g.line(submit, 300, false));
      assertEquals(GpuGuard.NONE, g.line(submit, 301, false));
      assertFalse(g.retry());
      int last = GpuGuard.NONE;
      if (crash) for (int i = 0; i < GpuGuard.LATE; i++) {
        assertEquals(GpuGuard.NONE, last);
        last = g.line("init: Service 'surfaceflinger' (pid " + (500 + i) + ") received signal 6", 310 + i, false);
      } else last = g.line(said("surfaceflinger lost at=QueueSubmit"), 310, false);
      assertEquals(GpuGuard.FAIL, last);
      assertTrue(g.retry());
      assertEquals("只再记一次", GpuGuard.NONE, g.line(said("surfaceflinger lost at=QueueSubmit"), 320, false));
      if (!crash) assertTrue(g.adreno.summary(g.why()), g.adreno.summary(g.why()).contains("显卡出错") && !g.adreno.summary(g.why()).contains("submit"));
    }
    // 本来就没加载成、已经是 Turnip 在画的：照旧，不再重启
    g = new GpuGuard(true);
    g.line(said("surfaceflinger ok= fail=cxx r=0 why=x"), 1, false);
    g.booted();
    for (int i = 0; i < 9; i++) assertEquals(GpuGuard.NONE, g.line(said("com.a lost at=QueueSubmit"), 300 + i, false));
  }
}
