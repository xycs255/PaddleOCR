package com.xycs.vmbench.labapp.engine;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.xycs.vmbench.lab.EngineLink;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** LocalRun：本机试跑经 Executor + Command.local + InProcessEngineLink + LabBridge；预览文字经脱敏；金丝雀都是编的。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {35})
public class LocalRunTest {
  // 编的令牌/地址：格式像，值不是真的
  static final String FAKE_TOKEN = "github_pat_CANARY0123456789abcdefABCDEF_zzzz";
  static final String FAKE_MAC = "a4:12:34:56:78:9a";
  static final String FAKE_IP = "203.0.113.77";

  private final Map<String, ActionHandler> handlers = new HashMap<String, ActionHandler>();
  private LocalRun run;

  @Before
  public void setUp() {
    LabFg.forTest = Boolean.TRUE;
    LabBridge b = LabBridge.forTest(RuntimeEnvironment.getApplication(), handlers, new FakeFacade().facade());
    run = LocalRun.forTest(RuntimeEnvironment.getApplication(), new InProcessEngineLink(RuntimeEnvironment.getApplication(), b));
  }

  @After
  public void tearDown() {
    run.close();
    LabFg.forTest = null;
  }

  private LocalRun.Entry await(String id) throws Exception {
    long end = System.nanoTime() + 5_000_000_000L;
    while (System.nanoTime() < end) {
      for (LocalRun.Entry e : run.recent()) if (e.id.equals(id) && !"running".equals(e.state)) return e;
      Thread.sleep(10);
    }
    fail("等不到结果 " + id);
    return null;
  }

  @Test
  public void aWhitelistedActionRunsThroughTheSamePath() throws Exception {
    handlers.put("engine.status", (p, c) -> EngineLink.Result.done(Collections.<String, Object>singletonMap("running", Boolean.FALSE), null));
    String id = run.submit("engine.status", Collections.<String, Object>emptyMap());
    LocalRun.Entry e = await(id);
    assertEquals("done", e.state);
    assertEquals("ok", e.code);
    assertEquals(Boolean.FALSE, e.metrics.get("running"));
    assertTrue(id.matches("[0-9]{8}T[0-9]{6}Z-[0-9a-f]{6}"));
  }

  @Test
  public void pingIsAnsweredInProcess() throws Exception {
    LocalRun.Entry e = await(run.submit("lab.ping", Collections.<String, Object>emptyMap()));
    assertEquals("done", e.state);
    assertEquals(Integer.valueOf(1), e.metrics.get("pong"));
  }

  @Test
  public void invalidSubmissionsAreRejectedBeforeAnythingRuns() {
    handlers.put("log.tail", (p, c) -> {
      throw new IllegalStateException("不该被调用");
    });
    String[][] bad = {{"shell.run", "bad_action"}, {"history.list", "local_unavailable"}, {"root.virt", "local_unavailable"}, {"lab.off", "local_unavailable"}};
    for (String[] b : bad) {
      try {
        run.submit(b[0], Collections.<String, Object>emptyMap());
        fail(b[0]);
      } catch (IllegalArgumentException e) {
        assertEquals(b[1], e.getMessage());
      }
    }
    Map<String, Object> p = new LinkedHashMap<String, Object>();
    p.put("lines", Integer.valueOf(99999));
    try {
      run.submit("log.tail", p);
      fail("越界参数");
    } catch (IllegalArgumentException e) {
      assertEquals("bad_param:lines:range", e.getMessage());
    }
    p.clear();
    p.put("nope", Integer.valueOf(1));
    try {
      run.submit("log.tail", p);
      fail("未知参数");
    } catch (IllegalArgumentException e) {
      assertTrue(e.getMessage().startsWith("bad_param:"));
    }
    assertTrue(run.recent().isEmpty());
  }

  @Test
  public void previewIsRedactedAndKeepsStructuredLines() throws Exception {
    final String text = "G0 PASS gate=ok\nuser token " + FAKE_TOKEN + "\nmac " + FAKE_MAC + " ip " + FAKE_IP + "\n";
    handlers.put("digest.collect", (p, c) -> EngineLink.Result.done(null, text));
    LocalRun.Entry e = await(run.submit("digest.collect", Collections.<String, Object>singletonMap("scope", "none")));
    assertEquals("done", e.state);
    assertEquals(text, e.rawText);
    assertNotNull(e.previewText);
    assertTrue(e.previewText.contains("G0 PASS gate=ok"));
    assertFalse(e.previewText.contains(FAKE_TOKEN));
    assertFalse(e.previewText.contains(FAKE_MAC));
    assertFalse(e.previewText.contains(FAKE_IP));
    assertTrue(e.redactions >= 3);
    assertTrue(e.redactKinds.contains("token"));
    assertTrue(e.redactKinds.contains("mac"));
    assertTrue(e.redactKinds.contains("ip"));
    assertTrue("远程时这条文字会被文字门丢掉", e.textGatedOff);
  }

  @Test
  public void structuredGpuTextIsNotMarkedAsTextGated() throws Exception {
    handlers.put("gpu.g0a", (p, c) -> EngineLink.Result.done(null, "G0 PASS ok"));
    LocalRun.Entry e = await(run.submit("gpu.g0a", Collections.<String, Object>emptyMap()));
    assertFalse(e.textGatedOff);
    assertEquals("G0 PASS ok", e.previewText);
  }

  @Test
  public void aBusyGroupIsSharedWithRemoteCommands() throws Exception {
    final java.util.concurrent.CountDownLatch in = new java.util.concurrent.CountDownLatch(1), go = new java.util.concurrent.CountDownLatch(1);
    handlers.put("bench.m0", (p, c) -> {
      in.countDown();
      go.await(5, java.util.concurrent.TimeUnit.SECONDS);
      return EngineLink.Result.done(null, null);
    });
    handlers.put("vm.stop", (p, c) -> EngineLink.Result.done(null, null));
    String a = run.submit("bench.m0", Collections.<String, Object>emptyMap());
    assertTrue(in.await(5, java.util.concurrent.TimeUnit.SECONDS));
    String b = run.submit("vm.stop", Collections.<String, Object>emptyMap());
    go.countDown();
    assertEquals("done", await(a).state);
    // 第二条在 Executor 里排队等第一条，所以两条都能跑完（不会同时碰引擎）
    assertEquals("done", await(b).state);
  }

  @Test
  public void handlerFailureSurfacesAsFailedWithoutTheMessage() throws Exception {
    handlers.put("engine.status", (p, c) -> {
      throw new IllegalStateException("CANARY-should-not-show");
    });
    LocalRun.Entry e = await(run.submit("engine.status", Collections.<String, Object>emptyMap()));
    assertEquals("failed", e.state);
    assertEquals("handler_error", e.code);
    assertFalse(e.detail.contains("CANARY"));
  }
}
