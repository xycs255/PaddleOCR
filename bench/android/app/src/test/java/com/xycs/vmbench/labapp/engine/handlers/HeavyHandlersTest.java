package com.xycs.vmbench.labapp.engine.handlers;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.xycs.vmbench.lab.EngineLink;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** T2 动作：没有 T2 档位一个入口都不碰；斜坡要单独放行；前台门；GPU 探路卡住 / 虚拟机在跑的拒绝码。 */
public class HeavyHandlersTest {
  @Rule public TemporaryFolder tmp = new TemporaryFolder();

  private File file(String name, String body) throws Exception {
    File f = tmp.newFile(name);
    try (FileOutputStream o = new FileOutputStream(f)) {
      o.write(body.getBytes(StandardCharsets.UTF_8));
    }
    return f;
  }

  private static void probeRuns(final TestCtx c, String hook, final long ms) {
    c.fake.hooks.put(hook, new Runnable() {
      @Override
      public void run() {
        c.fake.s.gpuBusy = true;
        c.world.at(ms, new Runnable() {
          @Override
          public void run() {
            c.fake.s.gpuBusy = false;
          }
        });
      }
    });
  }

  @Test
  public void withoutT2NothingIsTouched() throws Exception {
    for (String a : new String[] {"gpu.g0b", "gpu.g0c", "gpu.qti"}) {
      TestCtx c = new TestCtx();
      c.tiers = new HashSet<String>(Arrays.asList("T0", "T1"));
      assertEquals(a, "blocked:tier_off", c.run(a).code);
      assertTrue(a, c.fake.untouched());
    }
  }

  @Test
  public void g0bRefusals() throws Exception {
    TestCtx c = new TestCtx();
    c.fg = false;
    assertEquals("blocked:needs_foreground", c.run("gpu.g0b").code);
    assertTrue(c.fake.untouched());

    c = new TestCtx();
    c.ramp = false;
    assertEquals("blocked:ramp_off", c.run("gpu.g0b", "ramp", true).code);
    assertFalse("没放行斜坡：连 setGpuRamp 都不许调", c.fake.called("setGpuRamp:true"));
    assertTrue(c.fake.untouched());

    c = new TestCtx();
    c.fake.s.gpuBlocked = "先停掉虚拟机";
    assertEquals("blocked:vm_running", c.run("gpu.g0b").code);
    c.fake.s.gpuBlocked = "上次 GPU 探路卡住了";
    assertEquals("blocked:engine_busy", c.run("gpu.g0b").code);
    assertTrue(c.fake.untouched());
  }

  @Test
  public void g0bRampCommandIsExplicitAndTheUiValueIsRestored() throws Exception {
    TestCtx c = new TestCtx();
    c.fake.gpuRamp = true;  // 界面上开着，但命令没要斜坡
    c.fake.newestProbe = file("p.txt", "G0 PASS a.b ok\nG0 INFO verdict gate=X\n");
    c.fake.newestTrace = file("t.txt", "ioctl 0x1 \u001b[0m 中文\n");
    probeRuns(c, "gpuProbeRun:true", 30_000);
    EngineLink.Result r = c.run("gpu.g0b");
    TestCtx.assertShape(r);
    assertEquals("done", r.state);
    assertEquals(Boolean.FALSE, r.metrics.get("ramp"));
    assertEquals(Boolean.TRUE, r.metrics.get("trace"));
    assertTrue(c.fake.calls.indexOf("setGpuRamp:false") < c.fake.calls.indexOf("gpuProbeRun:true"));
    assertTrue(c.fake.gpuRamp);  // 还原
    assertTrue(r.digestText.contains("# trace"));
    assertFalse(r.digestText.contains("\u001b"));
  }

  @Test
  public void g0bWithAuthorizedRamp() throws Exception {
    TestCtx c = new TestCtx();
    c.fake.newestProbe = file("p2.txt", "G0 PASS a.b ok\n");
    probeRuns(c, "gpuProbeRun:true", 10_000);
    EngineLink.Result r = c.run("gpu.g0b", "ramp", true);
    assertEquals("done", r.state);
    assertEquals(Boolean.TRUE, r.metrics.get("ramp"));
    assertFalse(c.fake.gpuRamp);
  }

  @Test
  public void g0bCancelWhileProbingRestoresRampAndDeadlineIsReported() throws Exception {
    TestCtx c = new TestCtx();
    c.fake.gpuRamp = true;
    probeRuns(c, "gpuProbeRun:true", 10_000_000);
    c.cancelAt = c.world.now + 5000;
    assertEquals("cancelled", c.run("gpu.g0b").state);
    assertTrue(c.fake.gpuRamp);

    TestCtx d = new TestCtx();
    probeRuns(d, "gpuProbeRun:true", 10_000_000);
    d.deadline = d.world.now + 20_000;
    assertEquals("timeout_inner", d.run("gpu.g0b").code);
    assertEquals("engine_refused", new TestCtx().run("gpu.g0b").code);
  }

  @Test
  public void g0cAndQtiUseTheirOwnLogPrefixes() throws Exception {
    TestCtx c = new TestCtx();
    c.fake.newestG0c = file("c.txt", "G0 PASS c.one ok\nG0 FAIL c.two bad\n");
    probeRuns(c, "gpuProbeRunC", 20_000);
    EngineLink.Result r = c.run("gpu.g0c");
    assertEquals("done", r.state);
    assertEquals("gpu-g0c-", c.fake.lastNewestPrefix);
    assertEquals(Integer.valueOf(1), r.metrics.get("g0_fail"));

    TestCtx d = new TestCtx();
    d.fake.newestQti = file("q.txt", "G0 PASS qti.open ok\n");
    probeRuns(d, "gpuProbeRunCQti", 20_000);
    r = d.run("gpu.qti");
    assertEquals("done", r.state);
    assertEquals("gpu-g0cq-", d.fake.lastNewestPrefix);
    assertEquals(Boolean.TRUE, r.metrics.get("qti_ran"));

    TestCtx e = new TestCtx();
    e.fake.newestQti = file("q2.txt", "G0 PASS other.x ok\n");
    probeRuns(e, "gpuProbeRunCQti", 20_000);
    assertEquals(Boolean.FALSE, e.run("gpu.qti").metrics.get("qti_ran"));
  }

  @Test
  public void probeWithoutFreshLogFails() throws Exception {
    TestCtx c = new TestCtx();
    probeRuns(c, "gpuProbeRunC", 5000);
    assertEquals("probe_nolog", c.run("gpu.g0c").code);
    assertNotNull(c);
  }
}
