package com.xycs.vmbench.labapp.engine.handlers;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.xycs.vmbench.lab.EngineLink;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** T0 只读动作：不改引擎状态、文字闸门关着就不读日志、frame.stats 不碰流畅度测量。 */
public class ReadHandlersTest {
  @Rule public TemporaryFolder tmp = new TemporaryFolder();

  @Test
  public void deviceFactsKeepsOnlyWhitelistedTypedFields() throws Exception {
    TestCtx c = new TestCtx();
    c.fake.facts.put("sdk", "37");
    c.fake.facts.put("charging", "true");
    c.fake.facts.put("soc", "SM8550");
    c.fake.facts.put("battery_pct", "not-a-number");  // 类型不对：丢
    c.fake.facts.put("imei", "CANARY-IMEI-123");      // 白名单外：丢
    c.fake.facts.put("serial", "CANARY-SERIAL");
    EngineLink.Result r = c.run("device.facts");
    TestCtx.assertShape(r);
    assertEquals("done", r.state);
    assertEquals(Integer.valueOf(37), r.metrics.get("sdk"));
    assertEquals(Boolean.TRUE, r.metrics.get("charging"));
    assertEquals("SM8550", r.metrics.get("soc"));
    assertFalse(r.metrics.containsKey("battery_pct"));
    assertFalse(r.metrics.containsKey("imei"));
    assertFalse(r.digestText.contains("CANARY"));
    assertTrue(c.fake.untouched());
  }

  @Test
  public void engineStatusHasNoText() throws Exception {
    TestCtx c = new TestCtx();
    c.fake.s.running = true;
    c.fake.s.booted = true;
    c.fake.s.thermal = "2";
    c.fake.s.serviceNote = "前台服务在运行";
    c.fake.s.bootTag = "seccomp";
    EngineLink.Result r = c.run("engine.status");
    TestCtx.assertShape(r);
    assertNull(r.digestText);
    assertEquals(Boolean.TRUE, r.metrics.get("booted"));
    assertEquals(Integer.valueOf(2), r.metrics.get("thermal"));
    assertEquals("ok", r.metrics.get("fgs"));
    assertEquals("seccomp", r.metrics.get("boot_tag"));
    assertTrue(c.fake.untouched());
  }

  @Test
  public void digestCollectIsOffWhenTextReturnIsOff() throws Exception {
    TestCtx c = new TestCtx();
    c.text = false;
    EngineLink.Result r = c.run("digest.collect");
    assertEquals("done", r.state);
    assertNull(r.digestText);
    assertEquals(Integer.valueOf(1), r.metrics.get("text_off"));
    assertFalse("文字关着时不许去生成摘要", c.fake.calls.toString().contains("digestNow"));
  }

  @Test
  public void digestCollectCutsAndCleans() throws Exception {
    TestCtx c = new TestCtx();
    StringBuilder sb = new StringBuilder("头\u001b[31m红\n");
    for (int i = 0; i < 5000; i++) sb.append("行").append(i).append('\n');
    c.fake.digest = sb.toString();
    EngineLink.Result r = c.run("digest.collect", "maxChars", 2000);
    TestCtx.assertShape(r);
    assertEquals(Boolean.TRUE, r.metrics.get("cut"));
    assertTrue(r.digestText.length() <= 2000);
    assertFalse(r.digestText.contains("\u001b"));
  }

  @Test
  public void digestCollectVmScopeNeedsAVm() throws Exception {
    TestCtx c = new TestCtx();
    c.fake.noVm = true;
    EngineLink.Result r = c.run("digest.collect", "scope", "vm");
    assertEquals("blocked:no_vm", r.code);
  }

  @Test
  public void logTailRespectsTextGateAndLineCount() throws Exception {
    TestCtx c = new TestCtx();
    c.fake.console = Arrays.asList("a", "b", "c", "d");
    EngineLink.Result r = c.run("log.tail", "source", "console", "lines", 2);
    assertEquals("done", r.state);
    assertEquals("c\nd", r.digestText.trim());
    c.text = false;
    r = c.run("log.tail", "source", "console");
    assertNull(r.digestText);
    assertEquals(Integer.valueOf(1), r.metrics.get("text_off"));
  }

  @Test
  public void logTailFileSourcesReadOnlyTheTail() throws Exception {
    TestCtx c = new TestCtx();
    File f = tmp.newFile("boot-digest.txt");
    try (FileOutputStream o = new FileOutputStream(f)) {
      byte[] big = new byte[40 * 1024];
      Arrays.fill(big, (byte) 'x');
      o.write(big);
      o.write("\nTAIL-LINE\n".getBytes(StandardCharsets.UTF_8));
    }
    c.fake.bootDigests = Arrays.asList(f);
    EngineLink.Result r = c.run("log.tail", "source", "boot_digest", "lines", 1);
    assertEquals("done", r.state);
    assertEquals("TAIL-LINE", r.digestText.trim());
    c.fake.noVm = true;
    assertEquals("blocked:no_vm", c.run("log.tail", "source", "last_fail").code);
  }

  @Test
  public void logTailFileSourceWithNoFileIsNotFound() throws Exception {
    TestCtx c = new TestCtx();
    EngineLink.Result r = c.run("log.tail", "source", "last_fail");
    assertEquals("done", r.state);
    assertEquals(Boolean.FALSE, r.metrics.get("found"));
  }

  @Test
  public void frameStatsRefusals() throws Exception {
    TestCtx c = new TestCtx();
    assertEquals("blocked:no_renderer", c.run("frame.stats").code);
    assertTrue(c.fake.untouched());
    c.fake.s.gfxLoaded = true;
    c.fake.s.smoothBusy = true;
    assertEquals("blocked:smooth_busy", c.run("frame.stats").code);
    assertTrue("流畅度测量在用统计：一次都不许取/清零", c.fake.untouched());
  }

  @Test
  public void frameStatsWaitsTheWindowAndReadsTwice() throws Exception {
    TestCtx c = new TestCtx();
    c.fake.s.gfxLoaded = true;
    long t0 = c.world.now;
    EngineLink.Result r = c.run("frame.stats", "windowSec", 5);
    TestCtx.assertShape(r);
    assertEquals("done", r.state);
    assertEquals(2, c.fake.count("gfxStatsAndReset"));
    assertTrue(c.world.now - t0 >= 5000);
    assertTrue(c.world.maxSlice <= 500);
    assertEquals(Integer.valueOf(5), r.metrics.get("window_s"));
  }

  @Test
  public void frameStatsStopsWhenSmoothStartsInTheWindow() throws Exception {
    TestCtx c = new TestCtx();
    c.fake.s.gfxLoaded = true;
    c.world.at(2000, new Runnable() {
      @Override
      public void run() {
        c.fake.s.smoothBusy = true;
      }
    });
    EngineLink.Result r = c.run("frame.stats", "windowSec", 5);
    assertEquals("blocked:smooth_busy", r.code);
    assertEquals("只有开头那一次清零", 1, c.fake.count("gfxStatsAndReset"));
  }

  @Test
  public void frameStatsCancelReturnsWithinHalfASecond() throws Exception {
    TestCtx c = new TestCtx();
    c.fake.s.gfxLoaded = true;
    long t0 = c.world.now;
    c.cancelAt = t0 + 1200;
    EngineLink.Result r = c.run("frame.stats", "windowSec", 30);
    assertEquals("cancelled", r.state);
    assertTrue(c.world.now - t0 <= 1200 + 500);
  }
}
