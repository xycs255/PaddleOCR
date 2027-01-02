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
    Files.write(vk.toPath(), elf("vulkan.adreno.so", 1, "libc.so", "libbrandnew.so"));
    assertEquals("这个版本的驱动还要 libbrandnew.so，还没适配", GpuAdreno.check(d, true).why);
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
    assertEquals("手机自带驱动：加载✓ 实例✓ 设备✓ 缓冲…；Adreno (TM) 830，驱动 512.800.72", p.summary(null));
    assertNull(p.line(said("surfaceflinger buf 1080x2376 fmt=1 stride=1088"), 21));
    assertEquals("手机自带驱动：加载✓ 实例✓ 设备✓ 缓冲✓ 第一帧✗（图形服务退出了）；Adreno (TM) 830，驱动 512.800.72", p.summary("图形服务退出了"));
    assertNull(p.line(said("surfaceflinger firstframe"), 22));
    assertNull(p.line(said("com.a.b ok=cxx fail=gsl r=0 why=x"), 23));
    assertEquals("手机自带驱动：加载✓ 实例✓ 设备✓ 缓冲✓ 第一帧✓；Adreno (TM) 830，驱动 512.800.72；1 个程序自己换成了 Turnip", p.summary(null));
  }

  @Test public void whereItStopped() {
    GpuAdreno.Progress p = new GpuAdreno.Progress();
    String why = p.line(said("surfaceflinger ok=cxx,gsl,utils fail=glnext r=0 why=cannot locate symbol \"foo\""), 20);
    assertEquals("驱动在虚拟机里加载不了（glnext cannot locate symbol \"foo\"）", why);
    assertEquals("手机自带驱动：加载✗（" + why + "），已改用 Turnip", p.summary(null));
    assertFalse(p.lost());
    p = new GpuAdreno.Progress();
    assertNull(p.line("kgslpt: qcom refused cmd=0xc0400946 GPU_COMMAND why=flags err=-22 flags=0x10 arg=0x0 list=0x20 aux=0x0 pid=512 surfaceflinger", 19));
    why = p.line(said("surfaceflinger ok=cxx,gsl,utils,glnext,qgl,stub,mapper,adreno,hmi,instance fail=create r=-3 why=vkCreateDevice"), 20);
    assertTrue(why, why.startsWith("驱动打不开显卡（create r=-3 vkCreateDevice）；内核没放行 cmd=0xc0400946 GPU_COMMAND why=flags"));
    assertTrue(p.summary(null), p.summary(null).startsWith("手机自带驱动：加载✓ 实例✓ 设备✗（"));
    // 起不来的那一步是实例本身
    p = new GpuAdreno.Progress();
    p.line(said("surfaceflinger ok=cxx,gsl,utils,glnext,qgl,stub,mapper,adreno,hmi fail=instance r=-9 why=x"), 20);
    assertTrue(p.summary(null), p.summary(null).startsWith("手机自带驱动：加载✓ 实例✗（驱动起不来"));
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
  }
}
