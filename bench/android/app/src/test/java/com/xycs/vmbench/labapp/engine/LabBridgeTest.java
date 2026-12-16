package com.xycs.vmbench.labapp.engine;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.xycs.vmbench.lab.ActionRegistry;
import com.xycs.vmbench.lab.ActionSpec;
import com.xycs.vmbench.lab.EngineLink;
import com.xycs.vmbench.lab.Params;
import com.xycs.vmbench.labapp.LabProtocol;
import com.xycs.vmbench.labapp.LabWire;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** LabBridge：档位门、互斥、前台门、异常不外泄、文字门、输出限额、会话清理。处理器和引擎都是假的；金丝雀都是编的。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {35})
public class LabBridgeTest {
  static final String CANARY = "CANARY-9f3a71-do-not-leak";

  private FakeFacade fake;
  private final Map<String, ActionHandler> handlers = new LinkedHashMap<String, ActionHandler>();

  @Before
  public void setUp() {
    fake = new FakeFacade();
    LabFg.forTest = Boolean.TRUE;
  }

  @After
  public void tearDown() {
    LabFg.forTest = null;
  }

  private LabBridge bridge() {
    return LabBridge.forTest(RuntimeEnvironment.getApplication(), handlers, fake.facade());
  }

  private static LabBridge.Origin origin(boolean text, String... tiers) {
    LabWire.Hello h = new LabWire.Hello();
    h.session = "s-0a0b0c";
    h.tiers = new HashSet<String>(Arrays.asList(tiers));
    h.textReturn = text;
    return LabBridge.Origin.remote(h);
  }

  private static Params params(String action, Object... kv) {
    ActionSpec spec = ActionRegistry.get(action);
    Map<String, Object> raw = new LinkedHashMap<String, Object>();
    for (int i = 0; i + 1 < kv.length; i += 2) raw.put((String) kv[i], kv[i + 1]);
    try {
      return Params.validate(spec, raw);
    } catch (Params.Bad e) {
      throw new IllegalStateException(e.detail);
    }
  }

  private EngineLink.Result run(LabBridge b, String id, String action, LabBridge.Origin o, Object... kv) {
    return b.run(id, ActionRegistry.get(action), params(action, kv), o, new EngineLink.Cancel());
  }

  private static EngineLink.Result ok() {
    return EngineLink.Result.done(Collections.<String, Object>singletonMap("n", Integer.valueOf(1)), null);
  }

  @Test
  public void catalogCoversEveryNonLocalActionExactlyOnce() {
    Map<String, ActionHandler> cat = HandlerCatalog.build();
    // A 的处理器还没接进来时（目录为空）跳过；接进来之后这条自动生效
    Assume.assumeFalse("HandlerCatalog 还是桩（A 未完成）", cat.isEmpty());
    Set<String> want = new HashSet<String>();
    for (ActionSpec s : ActionRegistry.all()) if (!LabProtocol.PROC_LOCAL.contains(s.name)) want.add(s.name);
    assertEquals(want, cat.keySet());
  }

  @Test
  public void tierGateRefusesBeforeTheHandlerRuns() {
    final int[] ran = {0};
    handlers.put("gpu.g0c", (p, c) -> {
      ran[0]++;
      return ok();
    });
    EngineLink.Result r = run(bridge(), "20261215T031500Z-000001", "gpu.g0c", origin(false, "T0", "T1"));
    assertEquals("failed", r.state);
    assertEquals(LabProtocol.B_TIER, r.code);
    assertEquals(0, ran[0]);
  }

  @Test
  public void procLocalAndUnknownActionsNeverReachHandlers() {
    handlers.put("history.list", (p, c) -> ok());
    EngineLink.Result r = run(bridge(), "20261215T031500Z-000002", "history.list", origin(false, "T0"));
    assertEquals("bad_action", r.code);
    LabBridge b = bridge();
    EngineLink.Result r2 = b.run("20261215T031500Z-000003", null, null, origin(false, "T0"), new EngineLink.Cancel());
    assertEquals("bad_action", r2.code);
  }

  @Test
  public void noHandlerIsAFailureNotACrash() {
    EngineLink.Result r = run(bridge(), "20261215T031500Z-000004", "engine.status", origin(false, "T0"));
    assertEquals("no_handler", r.code);
  }

  @Test
  public void mutexGroupIsSharedAndReleased() throws Exception {
    final CountDownLatch in = new CountDownLatch(1), go = new CountDownLatch(1);
    handlers.put("bench.m0", (p, c) -> {
      in.countDown();
      go.await(5, TimeUnit.SECONDS);
      return ok();
    });
    handlers.put("vm.stop", (p, c) -> ok());
    final LabBridge b = bridge();
    final AtomicReference<EngineLink.Result> first = new AtomicReference<EngineLink.Result>();
    Thread t = new Thread(() -> first.set(run(b, "20261215T031500Z-000005", "bench.m0", origin(false, "T0", "T1"))));
    t.start();
    assertTrue(in.await(5, TimeUnit.SECONDS));
    assertEquals("20261215T031500Z-000005", b.ownerOf("vm"));
    EngineLink.Result second = run(b, "20261215T031500Z-000006", "vm.stop", origin(false, "T0", "T1"));
    assertEquals(LabProtocol.B_BUSY, second.code);
    // 占着的是 lab 自己：busyGroup 不把它当「界面在忙」
    assertNull(b.busyGroup("vm"));
    go.countDown();
    t.join(5000);
    assertEquals("done", first.get().state);
    assertNull(b.ownerOf("vm"));
    assertEquals("done", run(b, "20261215T031500Z-000007", "vm.stop", origin(false, "T0", "T1")).state);
  }

  @Test
  public void foregroundActionsAreRefusedInTheBackground() {
    final int[] ran = {0};
    handlers.put("vm.smooth", (p, c) -> {
      ran[0]++;
      return ok();
    });
    LabFg.forTest = Boolean.FALSE;
    EngineLink.Result r = run(bridge(), "20261215T031500Z-000008", "vm.smooth", origin(false, "T0", "T1"));
    assertEquals(LabProtocol.B_FG, r.code);
    assertEquals(0, ran[0]);
    LabFg.forTest = Boolean.TRUE;
    assertEquals("done", run(bridge(), "20261215T031500Z-000009", "vm.smooth", origin(false, "T0", "T1")).state);
    assertEquals(1, ran[0]);
  }

  @Test
  public void handlerExceptionsDoNotLeakTheirMessage() {
    handlers.put("engine.status", (p, c) -> {
      throw new IllegalStateException(CANARY);
    });
    EngineLink.Result r = run(bridge(), "20261215T031500Z-00000a", "engine.status", origin(false, "T0"));
    assertEquals("failed", r.state);
    assertEquals("handler_error", r.code);
    assertEquals("IllegalStateException", r.detail);
    assertFalse(String.valueOf(r.detail + r.code + r.digestText).contains(CANARY));
  }

  @Test
  public void interruptedHandlerBecomesCancelled() {
    handlers.put("engine.status", (p, c) -> {
      throw new InterruptedException();
    });
    EngineLink.Result r = run(bridge(), "20261215T031500Z-00000b", "engine.status", origin(false, "T0"));
    assertEquals("cancelled", r.state);
    Thread.interrupted();
  }

  @Test
  public void textGateDropsLogTextWhenTextReturnIsOff() {
    handlers.put("digest.collect", (p, c) -> EngineLink.Result.done(new LinkedHashMap<String, Object>(), "line " + CANARY));
    handlers.put("log.tail", (p, c) -> EngineLink.Result.done(new LinkedHashMap<String, Object>(), "x"));
    handlers.put("vm.boot", (p, c) -> EngineLink.Result.done(new LinkedHashMap<String, Object>(), "boot text"));
    handlers.put("gpu.g0a", (p, c) -> EngineLink.Result.done(new LinkedHashMap<String, Object>(), "G0 PASS ok"));
    LabBridge b = bridge();
    EngineLink.Result r = run(b, "20261215T031500Z-00000c", "digest.collect", origin(false, "T0", "T1"));
    assertNull(r.digestText);
    assertEquals(Integer.valueOf(1), r.metrics.get("text_off"));
    assertNull(run(b, "20261215T031500Z-00000d", "log.tail", origin(false, "T0")).digestText);
    // vm.boot：digest=true 才算文字回传
    assertNull(run(b, "20261215T031500Z-00000e", "vm.boot", origin(false, "T0", "T1"), "digest", Boolean.TRUE).digestText);
    assertEquals("boot text", run(b, "20261215T031500Z-00000f", "vm.boot", origin(false, "T0", "T1"), "digest", Boolean.FALSE).digestText);
    // GPU 探针文件是工具生成的结构化记录，不受文字门管
    assertEquals("G0 PASS ok", run(b, "20261215T031500Z-000010", "gpu.g0a", origin(false, "T0", "T1")).digestText);
    // 文字回传打开：原样放行
    assertEquals("line " + CANARY, run(b, "20261215T031500Z-000011", "digest.collect", origin(true, "T0", "T1")).digestText);
  }

  @Test
  public void oversizeAndMalformedResultsAreReplacedNotSent() {
    final Map<String, Object> many = new LinkedHashMap<String, Object>();
    for (int i = 0; i < 25; i++) many.put("m" + i, Integer.valueOf(i));
    handlers.put("engine.status", (p, c) -> EngineLink.Result.done(many, null));
    handlers.put("device.facts", (p, c) -> EngineLink.Result.done(Collections.<String, Object>singletonMap("Bad-Key", Integer.valueOf(1)), null));
    handlers.put("log.tail", (p, c) -> EngineLink.Result.done(Collections.<String, Object>singletonMap("n", Long.valueOf(1)), null));
    handlers.put("frame.stats", (p, c) -> EngineLink.Result.done(Collections.<String, Object>singletonMap("s", "café"), null));
    LabBridge b = bridge();
    for (String a : new String[] {"engine.status", "device.facts", "log.tail", "frame.stats"}) {
      EngineLink.Result r = run(b, "20261215T031500Z-0000" + (a.length() + 20), a, origin(true, "T0"));
      assertEquals(a, "failed", r.state);
      assertEquals(a, "bad_result", r.code);
    }
  }

  @Test
  public void invalidStateIsTurnedIntoFailedAndLongDigestIsCut() {
    handlers.put("engine.status", (p, c) -> new EngineLink.Result("blocked", "blocked:needs_foreground", "", null, null));
    char[] big = new char[LabProtocol.MAX_DIGEST_CHARS + 500];
    Arrays.fill(big, 'x');
    handlers.put("device.facts", (p, c) -> EngineLink.Result.done(null, new String(big)));
    LabBridge b = bridge();
    EngineLink.Result r = run(b, "20261215T031500Z-000030", "engine.status", origin(true, "T0"));
    assertEquals("failed", r.state);
    assertEquals("blocked:needs_foreground", r.code);
    assertEquals(LabProtocol.MAX_DIGEST_CHARS, run(b, "20261215T031500Z-000031", "device.facts", origin(true, "T0")).digestText.length());
  }

  @Test
  public void alreadyCancelledCallsDoNotStartTheHandler() {
    final int[] ran = {0};
    handlers.put("engine.status", (p, c) -> {
      ran[0]++;
      return ok();
    });
    EngineLink.Cancel c = new EngineLink.Cancel();
    c.request("user");
    EngineLink.Result r = bridge().run("20261215T031500Z-000032", ActionRegistry.get("engine.status"), params("engine.status"), origin(false, "T0"), c);
    assertEquals("cancelled", r.state);
    assertEquals(0, ran[0]);
  }

  @Test
  public void endSessionRunsCleanupsNewestFirstAndOnlyClosesAVmTheLabStarted() {
    final List<String> order = new ArrayList<String>();
    final LabBridge b = bridge();
    handlers.put("vm.boot", (p, c) -> {
      c.onSessionEnd(() -> order.add("a"));
      c.onSessionEnd(() -> {
        throw new IllegalStateException("boom");
      });
      c.onSessionEnd(() -> order.add("b"));
      c.markVmStartedByLab();
      return ok();
    });
    run(b, "20261215T031500Z-000040", "vm.boot", origin(false, "T0", "T1"));
    fake.snap = snap(true);
    b.endSession("user_off");
    assertEquals(Arrays.asList("b", "a"), order);  // 后登记的先跑；中间那个抛异常不挡住别的
    assertTrue(fake.calls.contains("shutdown"));
    // 第二次结束：什么都不再做
    fake.calls.clear();
    b.endSession("again");
    assertFalse(fake.calls.contains("shutdown"));
  }

  @Test
  public void aVmTheUserStartedIsNotShutDown() {
    LabBridge b = bridge();
    handlers.put("vm.stop", (p, c) -> ok());
    run(b, "20261215T031500Z-000041", "vm.stop", origin(false, "T0", "T1"));
    fake.snap = snap(true);
    b.endSession("user_off");
    assertFalse(fake.calls.contains("shutdown"));
  }

  @Test
  public void busyGroupReportsUiActivityOnly() {
    LabBridge b = bridge();
    assertNull(b.busyGroup("vm"));
    EngineFacade.Snap.Builder sb = new EngineFacade.Snap.Builder();
    sb.perfBusy = true;
    fake.snap = sb.build();
    assertEquals("perf", b.busyGroup("vm"));
    assertNull(b.busyGroup("gpu"));
    sb = new EngineFacade.Snap.Builder();
    sb.gpuBusy = true;
    fake.snap = sb.build();
    assertEquals("gpu_run", b.busyGroup("gpu"));
    // 虚拟机开着本身不是「活动」
    sb = new EngineFacade.Snap.Builder();
    sb.running = true;
    sb.booted = true;
    fake.snap = sb.build();
    assertNull(b.busyGroup("vm"));
    assertNull(b.busyGroup("gpu"));
    assertNotNull(describeSanity());
  }

  private static String describeSanity() {
    return LabBridge.describeBusy(EngineFacade.Snap.idle(), "vm");
  }

  private static EngineFacade.Snap snap(boolean running) {
    EngineFacade.Snap.Builder sb = new EngineFacade.Snap.Builder();
    sb.running = running;
    return sb.build();
  }
}
