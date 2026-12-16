package com.xycs.vmbench.labapp.engine;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Message;
import android.os.Messenger;
import com.xycs.vmbench.VmEngine;
import com.xycs.vmbench.lab.ActionRegistry;
import com.xycs.vmbench.lab.ActionSpec;
import com.xycs.vmbench.lab.EngineLink;
import com.xycs.vmbench.lab.Params;
import com.xycs.vmbench.labapp.LabProtocol;
import com.xycs.vmbench.labapp.LabWire;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** EngineCommandService：HELLO/CALL/CANCEL/END 的 Messenger 往返（假处理器、假引擎，没有真虚拟机）。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {35})
public class EngineCommandServiceTest {
  private final Map<String, ActionHandler> handlers = new LinkedHashMap<String, ActionHandler>();
  private FakeFacade fake;
  private EngineCommandService svc;
  private Messenger toService;
  private HandlerThread rt;
  private Messenger replyTo;
  private final BlockingQueue<Message> inbox = new LinkedBlockingQueue<Message>();
  private int seq;

  @Before
  public void setUp() throws Exception {
    // VmEngine 是进程内单例，别的测试可能留下实例：清掉，才能证明服务的 onCreate 不会把它建出来
    java.lang.reflect.Field f = VmEngine.class.getDeclaredField("inst");
    f.setAccessible(true);
    f.set(null, null);
    LabFg.forTest = Boolean.TRUE;
    fake = new FakeFacade();
    EngineCommandService.bridgeForTest = LabBridge.forTest(RuntimeEnvironment.getApplication(), handlers, fake.facade());
    svc = Robolectric.buildService(EngineCommandService.class).create().get();
    IBinder b = svc.onBind(new Intent());
    toService = new Messenger(b);
    rt = new HandlerThread("test-reply");
    rt.start();
    replyTo = new Messenger(new Handler(rt.getLooper(), m -> {
      Message c = Message.obtain(m);
      inbox.add(c);
      return true;
    }));
  }

  @After
  public void tearDown() {
    EngineCommandService.bridgeForTest = null;
    LabFg.forTest = null;
    rt.quitSafely();
    svc.onDestroy();
  }

  private String id() {
    return String.format("20261215T031500Z-%06x", ++seq);
  }

  private void send(int what, Bundle b) throws Exception {
    Message m = Message.obtain(null, what);
    m.setData(b);
    m.replyTo = replyTo;
    toService.send(m);
  }

  private Message take(int what) throws Exception {
    long end = System.nanoTime() + 5_000_000_000L;
    while (System.nanoTime() < end) {
      Message m = inbox.poll(100, TimeUnit.MILLISECONDS);
      if (m == null) continue;
      if (m.what == what) return m;
    }
    return null;
  }

  private void hello(String... tiers) throws Exception {
    LabWire.Hello h = new LabWire.Hello();
    h.session = "s-0a0b0c";
    h.tiers = new HashSet<String>(Arrays.asList(tiers));
    h.textReturn = true;
    send(LabProtocol.C_HELLO, LabWire.hello(h));
    assertNotNull("HELLO 之后立刻有一份状态", take(LabProtocol.S_STATE));
  }

  private Bundle call(String id, String action, Object... kv) throws Exception {
    ActionSpec spec = ActionRegistry.get(action);
    Map<String, Object> raw = new LinkedHashMap<String, Object>();
    for (int i = 0; i + 1 < kv.length; i += 2) raw.put((String) kv[i], kv[i + 1]);
    return LabWire.call(new EngineLink.Request(id, spec, Params.validate(spec, raw)));
  }

  private static EngineLink.Result ok() {
    return EngineLink.Result.done(Collections.<String, Object>singletonMap("n", Integer.valueOf(7)), "hi");
  }

  @Test
  public void onCreateDoesNotCreateTheEngine() {
    assertFalse("onCreate 不该建 VmEngine", VmEngine.exists());
  }

  @Test
  public void helloThenStateWithoutTouchingTheEngine() throws Exception {
    hello("T0");
    assertFalse(VmEngine.exists());
  }

  @Test
  public void callGoesStartedThenResult() throws Exception {
    handlers.put("engine.status", (p, c) -> ok());
    hello("T0", "T1");
    String id = id();
    send(LabProtocol.C_CALL, call(id, "engine.status"));
    Message st = take(LabProtocol.S_STARTED);
    assertNotNull(st);
    assertEquals(id, st.getData().getString(LabProtocol.K_CID));
    Message rs = take(LabProtocol.S_RESULT);
    assertNotNull(rs);
    assertEquals(id, LabWire.callId(rs.getData()));
    EngineLink.Result r = LabWire.result(rs.getData());
    assertEquals("done", r.state);
    assertEquals(Integer.valueOf(7), r.metrics.get("n"));
  }

  @Test
  public void badMessagesGetAnErrorNotAHandlerCall() throws Exception {
    final AtomicInteger ran = new AtomicInteger();
    handlers.put("engine.status", (p, c) -> {
      ran.incrementAndGet();
      return ok();
    });
    hello("T0");
    // 未知动作
    Bundle b = call(id(), "engine.status");
    b.putString(LabProtocol.K_ACTION, "shell.run");
    send(LabProtocol.C_CALL, b);
    Message e = take(LabProtocol.S_ERROR);
    assertNotNull(e);
    assertEquals("call:unknown_action", e.getData().getString(LabProtocol.K_ERR));
    // 非法参数
    b = call(id(), "log.tail");
    b.putStringArray(LabProtocol.K_PKEYS, new String[] {"lines"});
    b.putStringArray(LabProtocol.K_PTYPES, new String[] {"i"});
    b.putStringArray(LabProtocol.K_PVALS, new String[] {"99999"});
    send(LabProtocol.C_CALL, b);
    e = take(LabProtocol.S_ERROR);
    assertNotNull(e);
    assertTrue(e.getData().getString(LabProtocol.K_ERR).startsWith("call:"));
    assertEquals(0, ran.get());
  }

  @Test
  public void callBeforeHelloIsRefused() throws Exception {
    handlers.put("engine.status", (p, c) -> ok());
    send(LabProtocol.C_CALL, call(id(), "engine.status"));
    Message e = take(LabProtocol.S_ERROR);
    assertNotNull(e);
    assertEquals("no_hello", e.getData().getString(LabProtocol.K_ERR));
  }

  @Test
  public void tierGateAnswersWithAResultNotAnError() throws Exception {
    handlers.put("gpu.g0c", (p, c) -> ok());
    hello("T0", "T1");
    send(LabProtocol.C_CALL, call(id(), "gpu.g0c"));
    Message rs = take(LabProtocol.S_RESULT);
    assertNotNull(rs);
    assertEquals(LabProtocol.B_TIER, LabWire.result(rs.getData()).code);
  }

  @Test
  public void helloTiersAreFixedForTheSession() throws Exception {
    hello("T0", "T1");
    LabWire.Hello h = new LabWire.Hello();
    h.session = "s-0a0b0c";
    h.tiers = new HashSet<String>(Arrays.asList("T0", "T1", "T2"));
    send(LabProtocol.C_HELLO, LabWire.hello(h));
    Message e = take(LabProtocol.S_ERROR);
    assertNotNull(e);
    assertEquals("hello_tiers", e.getData().getString(LabProtocol.K_ERR));
  }

  @Test
  public void cancelDuringTheCallReachesTheHandler() throws Exception {
    final CountDownLatch in = new CountDownLatch(1);
    handlers.put("bench.m0", (p, c) -> {
      in.countDown();
      long end = System.nanoTime() + 5_000_000_000L;
      while (!c.cancelled() && System.nanoTime() < end) Thread.sleep(10);
      return c.cancelled() ? new EngineLink.Result("cancelled", "user", "", null, null) : ok();
    });
    hello("T0", "T1");
    String id = id();
    send(LabProtocol.C_CALL, call(id, "bench.m0"));
    assertTrue(in.await(5, TimeUnit.SECONDS));
    Bundle cb = new Bundle();
    cb.putString(LabProtocol.K_CID, id);
    send(LabProtocol.C_CANCEL, cb);
    EngineLink.Result r = LabWire.result(take(LabProtocol.S_RESULT).getData());
    assertEquals("cancelled", r.state);
  }

  @Test
  public void cancelThatArrivesBeforeTheCallWins() throws Exception {
    final AtomicInteger ran = new AtomicInteger();
    handlers.put("bench.m0", (p, c) -> {
      ran.incrementAndGet();
      return ok();
    });
    hello("T0", "T1");
    String id = id();
    Bundle cb = new Bundle();
    cb.putString(LabProtocol.K_CID, id);
    send(LabProtocol.C_CANCEL, cb);
    send(LabProtocol.C_CALL, call(id, "bench.m0"));
    EngineLink.Result r = LabWire.result(take(LabProtocol.S_RESULT).getData());
    assertEquals("cancelled", r.state);
    assertEquals(0, ran.get());
  }

  @Test
  public void duplicateCallIdWhileRunningIsAnError() throws Exception {
    final CountDownLatch in = new CountDownLatch(1), go = new CountDownLatch(1);
    handlers.put("engine.status", (p, c) -> {
      in.countDown();
      go.await(5, TimeUnit.SECONDS);
      return ok();
    });
    hello("T0");
    String id = id();
    send(LabProtocol.C_CALL, call(id, "engine.status"));
    assertTrue(in.await(5, TimeUnit.SECONDS));
    send(LabProtocol.C_CALL, call(id, "engine.status"));
    Message e = take(LabProtocol.S_ERROR);
    assertNotNull(e);
    assertEquals("dup_call", e.getData().getString(LabProtocol.K_ERR));
    go.countDown();
    assertNotNull(take(LabProtocol.S_RESULT));
  }

  @Test
  public void aThirdConcurrentCallIsRefusedAsBusyCalls() throws Exception {
    final CountDownLatch in = new CountDownLatch(2), go = new CountDownLatch(1);
    ActionHandler block = (p, c) -> {
      in.countDown();
      go.await(8, TimeUnit.SECONDS);
      return ok();
    };
    handlers.put("engine.status", block);
    handlers.put("device.facts", block);
    handlers.put("frame.stats", block);
    hello("T0");
    send(LabProtocol.C_CALL, call(id(), "engine.status"));
    send(LabProtocol.C_CALL, call(id(), "device.facts"));
    assertTrue(in.await(5, TimeUnit.SECONDS));
    send(LabProtocol.C_CALL, call(id(), "frame.stats"));
    Message e = take(LabProtocol.S_ERROR);
    assertNotNull(e);
    assertEquals("busy_calls", e.getData().getString(LabProtocol.K_ERR));
    go.countDown();
  }

  @Test
  public void sessionEndCancelsRunningCallsAndRunsCleanups() throws Exception {
    final CountDownLatch in = new CountDownLatch(1);
    final CountDownLatch cleaned = new CountDownLatch(1);
    handlers.put("bench.m0", (p, c) -> {
      c.onSessionEnd(cleaned::countDown);
      in.countDown();
      long end = System.nanoTime() + 5_000_000_000L;
      while (!c.cancelled() && System.nanoTime() < end) Thread.sleep(10);
      return new EngineLink.Result("cancelled", "session_end", "", null, null);
    });
    hello("T0", "T1");
    send(LabProtocol.C_CALL, call(id(), "bench.m0"));
    assertTrue(in.await(5, TimeUnit.SECONDS));
    Bundle eb = new Bundle();
    eb.putString(LabProtocol.K_REASON, "user_off");
    send(LabProtocol.C_SESSION_END, eb);
    assertTrue("清理被执行", cleaned.await(5, TimeUnit.SECONDS));
    assertEquals("cancelled", LabWire.result(take(LabProtocol.S_RESULT).getData()).state);
  }

  @Test
  public void unbindMeansTheSessionIsOver() throws Exception {
    final CountDownLatch cleaned = new CountDownLatch(1);
    handlers.put("engine.status", (p, c) -> {
      c.onSessionEnd(cleaned::countDown);
      return ok();
    });
    hello("T0");
    send(LabProtocol.C_CALL, call(id(), "engine.status"));
    assertNotNull(take(LabProtocol.S_RESULT));
    svc.onUnbind(new Intent());
    assertTrue(cleaned.await(5, TimeUnit.SECONDS));
    // 之后再发调用：没有 HELLO，被拒
    send(LabProtocol.C_CALL, call(id(), "engine.status"));
    Message e = take(LabProtocol.S_ERROR);
    assertNotNull(e);
    assertEquals("no_hello", e.getData().getString(LabProtocol.K_ERR));
  }

  @Test
  public void pingGetsAPong() throws Exception {
    send(LabProtocol.C_PING, new Bundle());
    assertNotNull(take(LabProtocol.S_PONG));
    assertNull(take(LabProtocol.S_ERROR));
  }
}
