package com.xycs.vmbench.labapp.proc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
import com.xycs.vmbench.lab.ActionRegistry;
import com.xycs.vmbench.lab.ActionSpec;
import com.xycs.vmbench.lab.EngineDiedException;
import com.xycs.vmbench.lab.EngineLink;
import com.xycs.vmbench.lab.Params;
import com.xycs.vmbench.labapp.LabProtocol;
import com.xycs.vmbench.labapp.LabWire;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** :lab 一侧的 Messenger 连接，对着一个假的引擎服务（单独线程里的 Handler）。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {35})
public class MessengerEngineLinkTest {
    /** 假引擎：按 mode 决定怎么回应 C_CALL。 */
    static final class FakeEngine {
        final HandlerThread thread = new HandlerThread("fake-engine");
        final Handler handler;
        final Messenger messenger;
        final List<Integer> whats = Collections.synchronizedList(new ArrayList<Integer>());
        final List<String> cancelIds = Collections.synchronizedList(new ArrayList<String>());
        final List<Bundle> hellos = Collections.synchronizedList(new ArrayList<Bundle>());
        volatile String mode = "ok";
        volatile Messenger lastReply;
        volatile LabWire.Call lastCall;
        final CountDownLatch gotCall = new CountDownLatch(1);

        FakeEngine() {
            thread.start();
            handler = new Handler(thread.getLooper()) {
                @Override
                public void handleMessage(Message m) {
                    onMsg(m);
                }
            };
            messenger = new Messenger(handler);
        }

        void onMsg(Message m) {
            whats.add(m.what);
            Messenger to = m.replyTo;
            if (to != null) lastReply = to;
            Bundle b = m.getData();
            try {
                switch (m.what) {
                    case LabProtocol.C_PING:
                        reply(to, LabProtocol.S_PONG, new Bundle());
                        break;
                    case LabProtocol.C_HELLO:
                        hellos.add(new Bundle(b));
                        break;
                    case LabProtocol.C_CANCEL:
                        cancelIds.add(b.getString(LabProtocol.K_CID));
                        if ("hang_until_cancel".equals(mode)) {
                            reply(to, LabProtocol.S_RESULT, LabWire.result(b.getString(LabProtocol.K_CID), new EngineLink.Result("cancelled", "cancelled", "", null, null)));
                        }
                        break;
                    case LabProtocol.C_CALL: {
                        LabWire.Call c = LabWire.call(b);
                        lastCall = c;
                        gotCall.countDown();
                        if ("silent".equals(mode)) break;
                        if (!"no_started".equals(mode)) reply(to, LabProtocol.S_STARTED, started(c.id));
                        if ("ok".equals(mode)) {
                            Map<String, Object> met = new LinkedHashMap<String, Object>();
                            met.put("n", Integer.valueOf(7));
                            met.put("flag", Boolean.TRUE);
                            met.put("tag", "abc");
                            reply(to, LabProtocol.S_RESULT, LabWire.result(c.id, EngineLink.Result.done(met, "digest 中文")));
                        } else if ("busy".equals(mode)) {
                            Bundle e = new Bundle();
                            e.putString(LabProtocol.K_CID, c.id);
                            e.putString(LabProtocol.K_ERR, "busy_calls");
                            reply(to, LabProtocol.S_ERROR, e);
                        } else if ("bad_result".equals(mode)) {
                            Bundle r = new Bundle();
                            r.putString(LabProtocol.K_CID, c.id);
                            r.putString(LabProtocol.K_STATE, "weird");
                            r.putString(LabProtocol.K_CODE, "ok");
                            reply(to, LabProtocol.S_RESULT, r);
                        }
                        break;
                    }
                    default:
                        break;
                }
            } catch (LabWire.ProtocolException | RemoteException e) {
                throw new RuntimeException(e);
            }
        }

        static Bundle started(String id) {
            Bundle b = new Bundle();
            b.putString(LabProtocol.K_CID, id);
            return b;
        }

        void reply(Messenger to, int what, Bundle data) throws RemoteException {
            if (to == null) return;
            Message m = Message.obtain(null, what);
            m.setData(data);
            to.send(m);
        }

        void pushState(boolean fg, boolean interactive, String busyVm, String busyGpu) throws RemoteException {
            LabWire.EngineState s = new LabWire.EngineState();
            s.fg = fg;
            s.interactive = interactive;
            s.uiBusyVm = busyVm;
            s.uiBusyGpu = busyGpu;
            s.ts = 1;
            reply(lastReply, LabProtocol.S_STATE, LabWire.state(s));
        }

        void quit() {
            thread.quitSafely();
        }
    }

    FakeEngine engine;
    MessengerEngineLink link;
    TestSupport.FakeClock clock;

    @Before
    public void setUp() throws Exception {
        engine = new FakeEngine();
        clock = new TestSupport.FakeClock();
        link = new MessengerEngineLink(RuntimeEnvironment.getApplication(), clock);
        link.onConnected(engine.messenger.getBinder());
        awaitTrue(new Check() { @Override public boolean ok() { return engine.lastReply != null; } });
    }

    @After
    public void tearDown() {
        link.disconnect();
        engine.quit();
    }

    interface Check { boolean ok(); }

    static void awaitTrue(Check c) throws Exception {
        for (int i = 0; i < 400 && !c.ok(); i++) Thread.sleep(10);
        assertTrue(c.ok());
    }

    private static EngineLink.Request req(String action, Object... kv) throws Exception {
        ActionSpec spec = ActionRegistry.get(action);
        Map<String, Object> raw = new HashMap<String, Object>();
        for (int i = 0; i < kv.length; i += 2) raw.put((String) kv[i], kv[i + 1]);
        return new EngineLink.Request("20260101T000000Z-" + String.format("%06x", Math.abs(action.hashCode()) & 0xffffff), spec, Params.validate(spec, raw));
    }

    private static final class Outcome {
        volatile EngineLink.Result result;
        volatile Throwable error;
        volatile Thread t;
        final CountDownLatch done = new CountDownLatch(1);
    }

    private Outcome runAsync(final EngineLink.Request r, final EngineLink.Cancel c) {
        final Outcome o = new Outcome();
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    o.result = link.run(r, c);
                } catch (Throwable e) {
                    o.error = e;
                } finally {
                    o.done.countDown();
                }
            }
        }, "test-run");
        t.start();
        o.t = t;
        return o;
    }

    @Test
    public void callResultRoundTrip() throws Exception {
        EngineLink.Result r = link.run(req("vm.boot", "vm", "abcd12", "waitSec", 60), new EngineLink.Cancel());
        assertEquals("done", r.state);
        assertEquals("ok", r.code);
        assertEquals(Integer.valueOf(7), r.metrics.get("n"));
        assertEquals(Boolean.TRUE, r.metrics.get("flag"));
        assertEquals("abc", r.metrics.get("tag"));
        assertEquals("digest 中文", r.digestText);
        assertEquals("abcd12", engine.lastCall.params.getStr("vm"));
        assertEquals(60, engine.lastCall.params.getInt("waitSec"));
        assertEquals("vm.boot", engine.lastCall.spec.name);
    }

    @Test
    public void helloIsForwardedAndResentOnReconnect() throws Exception {
        LabWire.Hello h = new LabWire.Hello();
        h.session = "s-0abc12";
        h.tiers = new java.util.LinkedHashSet<String>(java.util.Arrays.asList("T0", "T1"));
        h.textReturn = true;
        link.hello(h);
        awaitTrue(new Check() { @Override public boolean ok() { return engine.hellos.size() == 1; } });
        assertEquals("s-0abc12", engine.hellos.get(0).getString(LabProtocol.K_SESSION));
        link.onLost();
        link.onConnected(engine.messenger.getBinder());
        awaitTrue(new Check() { @Override public boolean ok() { return engine.hellos.size() == 2; } });
        link.sessionEnd("user_off");
        awaitTrue(new Check() { @Override public boolean ok() { return engine.whats.contains(LabProtocol.C_SESSION_END); } });
        link.disconnect();
        link.onConnected(engine.messenger.getBinder());   // disconnect 之后不再带旧 HELLO
        Thread.sleep(100);
        assertEquals(2, engine.hellos.size());
    }

    @Test
    public void cancelSendsOneCancelAndKeepsWaiting() throws Exception {
        engine.mode = "hang_until_cancel";
        EngineLink.Cancel c = new EngineLink.Cancel();
        Outcome o = runAsync(req("vm.stop"), c);
        assertTrue(engine.gotCall.await(5, TimeUnit.SECONDS));
        assertFalse(o.done.await(300, TimeUnit.MILLISECONDS));
        c.request("timeout");
        assertTrue(o.done.await(5, TimeUnit.SECONDS));
        assertNull(o.error);
        assertEquals("cancelled", o.result.state);
        Thread.sleep(300);
        assertEquals(1, engine.cancelIds.size());
        assertEquals(engine.lastCall.id, engine.cancelIds.get(0));
    }

    @Test
    public void alreadyCancelledNeverSends() throws Exception {
        EngineLink.Cancel c = new EngineLink.Cancel();
        c.request("session_end");
        EngineLink.Result r = link.run(req("vm.stop"), c);
        assertEquals("cancelled", r.state);
        Thread.sleep(100);
        assertFalse(engine.whats.contains(LabProtocol.C_CALL));
    }

    @Test
    public void bindingDeathRaisesEngineDied() throws Exception {
        engine.mode = "silent";
        Outcome o = runAsync(req("vm.stop"), new EngineLink.Cancel());
        assertTrue(engine.gotCall.await(5, TimeUnit.SECONDS));
        link.onLost();
        assertTrue(o.done.await(5, TimeUnit.SECONDS));
        assertTrue(String.valueOf(o.error), o.error instanceof EngineDiedException);
        assertEquals("binder_died", o.error.getMessage());
        assertNull(o.result);
        assertEquals("连接没了以后再 run 直接报", "not_connected", runExpectDied(req("vm.stop")));
    }

    private String runExpectDied(EngineLink.Request r) throws Exception {
        try {
            link.run(r, new EngineLink.Cancel());
            fail("应抛 EngineDiedException");
            return null;
        } catch (EngineDiedException e) {
            return e.getMessage();
        }
    }

    @Test
    public void noStartedWithinGraceMeansNoReply() throws Exception {
        engine.mode = "silent";
        Outcome o = runAsync(req("vm.stop"), new EngineLink.Cancel());
        assertTrue(engine.gotCall.await(5, TimeUnit.SECONDS));
        Thread.sleep(300);
        assertFalse(o.done.await(100, TimeUnit.MILLISECONDS));
        clock.advance(LabProtocol.CALL_NO_REPLY_GRACE_MS + 1);
        assertTrue(o.done.await(5, TimeUnit.SECONDS));
        assertTrue(o.error instanceof EngineDiedException);
        assertEquals("no_reply", o.error.getMessage());
    }

    @Test
    public void startedButNeverFinishedMeansNoReplyAfterTimeoutPlusGrace() throws Exception {
        engine.mode = "no_result";   // 回 S_STARTED，不回结果
        EngineLink.Request r = req("vm.stop");
        Outcome o = runAsync(r, new EngineLink.Cancel());
        assertTrue(engine.gotCall.await(5, TimeUnit.SECONDS));
        Thread.sleep(300);
        clock.advance(LabProtocol.CALL_NO_REPLY_GRACE_MS + 1);
        Thread.sleep(500);
        assertFalse("已经开始的动作可以跑到 timeoutS", o.done.getCount() == 0);
        clock.advance(r.spec.timeoutS * 1000L);
        assertTrue(o.done.await(5, TimeUnit.SECONDS));
        assertEquals("no_reply", o.error.getMessage());
    }

    @Test
    public void errorRepliesMapToFailedResults() throws Exception {
        engine.mode = "busy";
        EngineLink.Result r = link.run(req("vm.stop"), new EngineLink.Cancel());
        assertEquals("failed", r.state);
        assertEquals(LabProtocol.B_BUSY, r.code);
    }

    @Test
    public void badResultBundleBecomesBadResult() throws Exception {
        engine.mode = "bad_result";
        EngineLink.Result r = link.run(req("vm.stop"), new EngineLink.Cancel());
        assertEquals("failed", r.state);
        assertEquals("bad_result", r.code);
        assertEquals("result:state", r.detail);
    }

    @Test
    public void interruptSendsCancelAndRethrows() throws Exception {
        engine.mode = "silent";
        Outcome o = runAsync(req("vm.stop"), new EngineLink.Cancel());
        assertTrue(engine.gotCall.await(5, TimeUnit.SECONDS));
        o.t.interrupt();
        assertTrue(o.done.await(5, TimeUnit.SECONDS));
        assertTrue(o.error instanceof InterruptedException);
        awaitTrue(new Check() { @Override public boolean ok() { return engine.cancelIds.size() == 1; } });
    }

    @Test
    public void foregroundAndMutexUseTheCachedState() throws Exception {
        assertFalse("没收到状态：默认拒绝", link.foreground());
        assertEquals(MessengerEngineLink.UNREACHABLE, link.mutexBusy("vm"));
        assertEquals(MessengerEngineLink.UNREACHABLE, link.mutexBusy("gpu"));
        assertNull(link.mutexBusy("root"));
        assertNull(link.mutexBusy("none"));
        engine.pushState(true, true, null, "ui_gpu");
        awaitTrue(new Check() { @Override public boolean ok() { return link.cachedState() != null; } });
        assertTrue(link.foreground());
        assertTrue(link.isLinked());
        assertNull(link.mutexBusy("vm"));
        assertEquals("ui_gpu", link.mutexBusy("gpu"));
        engine.pushState(true, false, "ui_vm", null);   // 亮屏没亮：不算前台
        awaitTrue(new Check() { @Override public boolean ok() { return !link.foreground(); } });
        assertEquals("ui_vm", link.mutexBusy("vm"));
        engine.pushState(true, true, null, null);
        awaitTrue(new Check() { @Override public boolean ok() { return link.foreground(); } });
        clock.advance(LabProtocol.STATE_STALE_MS + 1);
        assertFalse("状态过期", link.foreground());
        assertFalse(link.isLinked());
        assertEquals(MessengerEngineLink.UNREACHABLE, link.mutexBusy("vm"));
        link.onLost();
        assertFalse(link.foreground());
    }

    @Test
    public void deviceIsNotFetchedFromEngine() {
        assertNull(link.device());
    }

    @Test
    public void cancelNeverThrowsEvenWhenDisconnected() {
        link.onLost();
        link.cancel("20260101T000000Z-abcdef");
        link.sessionEnd("x");
    }
}
