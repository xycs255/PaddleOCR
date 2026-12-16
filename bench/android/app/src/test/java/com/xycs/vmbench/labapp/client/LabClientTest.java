package com.xycs.vmbench.labapp.client;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.content.ComponentName;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import com.xycs.vmbench.labapp.LabControl;
import com.xycs.vmbench.labapp.LabProtocol;
import com.xycs.vmbench.labapp.LabSettings;
import com.xycs.vmbench.labapp.LabWire;
import com.xycs.vmbench.labapp.SessionInfo;
import com.xycs.vmbench.labapp.UiWire;
import com.xycs.vmbench.labapp.proc.LabService;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

/** :lab 的假身：跑在主线程 Looper 上的 Messenger，记录收到的消息，由测试决定何时、怎样回。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {35})
public class LabClientTest {
    static final class Got {
        final int what;
        final Bundle data;
        final Messenger replyTo;

        Got(Message m) {
            what = m.what;
            data = new Bundle(m.getData());
            replyTo = m.replyTo;
        }
    }

    Application app;
    final List<Got> got = new ArrayList<Got>();
    Messenger fake;
    LabClient client;

    @Before
    public void setUp() {
        app = RuntimeEnvironment.getApplication();
        fake = new Messenger(new Handler(Looper.getMainLooper()) {
            @Override
            public void handleMessage(Message m) {
                got.add(new Got(m));
            }
        });
        shadowOf(app).setComponentNameAndServiceForBindService(new ComponentName(app, LabService.class), fake.getBinder());
        client = LabClient.forTest(app);
    }

    private void idle() {
        shadowOf(Looper.getMainLooper()).idle();
    }

    private Got last(int what) {
        for (int i = got.size() - 1; i >= 0; i--) if (got.get(i).what == what) return got.get(i);
        return null;
    }

    private void replyTo(Got g, int what, Bundle b) throws Exception {
        Message m = Message.obtain(null, what);
        m.setData(b);
        g.replyTo.send(m);
        idle();
    }

    private Bundle reply(Got req, String err) {
        Bundle b = new Bundle();
        b.putInt(LabProtocol.K_REQ, req.data.getInt(LabProtocol.K_REQ));
        if (err != null) b.putString(LabProtocol.K_ERR, err);
        return b;
    }

    private static final class Rec<T> implements LabControl.Callback<T> {
        final List<T> values = new ArrayList<T>();
        final List<String> errs = new ArrayList<String>();
        final List<Boolean> onMain = new ArrayList<Boolean>();

        @Override
        public void done(T v, String e) {
            values.add(v);
            errs.add(e);
            onMain.add(Looper.myLooper() == Looper.getMainLooper());
        }
    }

    @Test
    public void connectRegistersAndStatePushUpdates() throws Exception {
        client.connect(app);
        idle();
        Got reg = last(LabProtocol.U_REGISTER);
        assertNotNull("连上就登记", reg);
        final AtomicInteger heard = new AtomicInteger();
        client.addListener(new LabControl.Listener() {
            @Override public void onState(SessionInfo s) { heard.incrementAndGet(); }
        });
        SessionInfo.Builder sb = new SessionInfo.Builder();
        sb.phase = SessionInfo.Phase.ON;
        sb.sessionId = "s-000001";
        sb.handled = 4;
        sb.tiers = new LinkedHashSet<String>(Arrays.asList("T0", "T1"));
        Bundle b = LabWire.sessionInfo(sb.build());
        LabSettings ls = LabSettings.defaults().withRepo("me", "lab");
        UiWire.putSettings(b, ls);
        replyTo(reg, LabProtocol.L_STATE, b);
        assertEquals(SessionInfo.Phase.ON, client.state().phase);
        assertEquals(4, client.state().handled);
        assertEquals(ls, client.settings());
        assertEquals(1, heard.get());
    }

    @Test
    public void stateWithoutSettingsKeepsOldSettings() throws Exception {
        client.connect(app);
        idle();
        Got reg = last(LabProtocol.U_REGISTER);
        Bundle b = LabWire.sessionInfo(SessionInfo.off());
        UiWire.putSettings(b, LabSettings.defaults().withRepo("a", "b"));
        replyTo(reg, LabProtocol.L_STATE, b);
        replyTo(reg, LabProtocol.L_STATE, LabWire.sessionInfo(SessionInfo.off()));
        assertEquals("a", client.settings().owner);
    }

    @Test
    public void outOfOrderRepliesAreCorrelated() throws Exception {
        client.connect(app);
        idle();
        Rec<String> key = new Rec<String>();
        Rec<LabControl.TestReport> pre = new Rec<LabControl.TestReport>();
        client.generateKey(key);
        client.preflight(pre);
        idle();
        Got gk = last(LabProtocol.U_GEN_KEY);
        Got gp = last(LabProtocol.U_PREFLIGHT);
        assertTrue(gk.data.getInt(LabProtocol.K_REQ) != gp.data.getInt(LabProtocol.K_REQ));
        Bundle r2 = reply(gp, null);
        UiWire.putReport(r2, new LabControl.TestReport(new ArrayList<LabControl.Check>(
                Arrays.asList(new LabControl.Check("battery", false, "low_battery")))));
        replyTo(gp, LabProtocol.L_REPLY, r2);
        assertEquals(1, pre.values.size());
        assertEquals(0, key.values.size());
        assertEquals("low_battery", pre.values.get(0).checks.get(0).code);
        Bundle r1 = reply(gk, null);
        r1.putString(UiWire.V, "k2");
        replyTo(gk, LabProtocol.L_REPLY, r1);
        assertEquals("k2", key.values.get(0));
        assertNull(key.errs.get(0));
        assertTrue(key.onMain.get(0) && pre.onMain.get(0));
    }

    @Test
    public void errorCodesPassThrough() throws Exception {
        client.connect(app);
        idle();
        Rec<String> r = new Rec<String>();
        client.saveToken("x", r);
        idle();
        Got g = last(LabProtocol.U_SET_TOKEN);
        assertEquals("x", g.data.getString(UiWire.K_TOKEN));
        replyTo(g, LabProtocol.L_REPLY, reply(g, "bad_prefix"));
        assertEquals("bad_prefix", r.errs.get(0));
        assertNull(r.values.get(0));
    }

    @Test
    public void unknownOrStaleRepliesAreIgnored() throws Exception {
        client.connect(app);
        idle();
        Got reg = last(LabProtocol.U_REGISTER);
        Bundle b = new Bundle();
        b.putInt(LabProtocol.K_REQ, 999);
        replyTo(reg, LabProtocol.L_REPLY, b);
        replyTo(reg, LabProtocol.L_REPLY, new Bundle());
        replyTo(reg, 12345, new Bundle());
        assertEquals(SessionInfo.Phase.OFF, client.state().phase);
    }

    @Test
    public void timeoutAfterTenSeconds() throws Exception {
        client.connect(app);
        idle();
        Rec<Void> r = new Rec<Void>();
        client.clearKey(r);
        idle();
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(LabClient.TIMEOUT_MS - 1));
        assertEquals(0, r.errs.size());
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(2));
        assertEquals(Arrays.asList("timeout"), r.errs);
        // 迟到的应答不会二次回调
        Got g = last(LabProtocol.U_CLEAR_KEY);
        replyTo(g, LabProtocol.L_REPLY, reply(g, null));
        assertEquals(1, r.errs.size());
    }

    @Test
    public void disconnectFailsPendingAndReconnectReRegisters() throws Exception {
        client.connect(app);
        idle();
        Rec<Void> r = new Rec<Void>();
        client.clearHistory(r);
        idle();
        ComponentName cn = new ComponentName(app, LabService.class);
        // 服务端意外断开
        shadowOf(app).getBoundServiceConnections().get(0).onServiceDisconnected(cn);
        idle();
        assertEquals(Arrays.asList("disconnected"), r.errs);
        assertEquals(SessionInfo.Phase.OFF, client.state().phase);
        int regs = 0;
        for (Got g : got) if (g.what == LabProtocol.U_REGISTER) regs++;
        shadowOf(app).getBoundServiceConnections().get(0).onServiceConnected(cn, fake.getBinder());
        idle();
        int regs2 = 0;
        for (Got g : got) if (g.what == LabProtocol.U_REGISTER) regs2++;
        assertEquals(regs + 1, regs2);
    }

    @Test
    public void requestsBeforeConnectedAreQueuedThenSent() throws Exception {
        // 没有 setComponentName...：先拿掉假服务，请求排队
        LabClient c2 = LabClient.forTest(app);
        Rec<String> r = new Rec<String>();
        c2.selfCheck(r);   // 内部会 connect
        idle();
        Got g = last(LabProtocol.U_SELF_CHECK);
        assertNotNull(g);
        Bundle b = reply(g, null);
        b.putString(UiWire.V, "ok");
        replyTo(g, LabProtocol.L_REPLY, b);
        assertEquals("ok", r.values.get(0));
    }

    @Test
    public void startUsesForegroundServiceWithOnlyThreeExtras() {
        Rec<Void> r = new Rec<Void>();
        client.start(30, new LinkedHashSet<String>(Arrays.asList("T0", "T2")), true, r);
        Intent i = shadowOf(app).getNextStartedService();
        assertNotNull(i);
        assertEquals(LabService.class.getName(), i.getComponent().getClassName());
        assertEquals(LabProtocol.ACTION_START, i.getAction());
        assertEquals(new java.util.TreeSet<String>(Arrays.asList(LabProtocol.EXTRA_MINUTES, LabProtocol.EXTRA_TIERS, LabProtocol.EXTRA_RAMP)),
                new java.util.TreeSet<String>(i.getExtras().keySet()));
        assertEquals(30, i.getIntExtra(LabProtocol.EXTRA_MINUTES, 0));
        assertArrayEquals(new String[] {"T0", "T2"}, i.getStringArrayExtra(LabProtocol.EXTRA_TIERS));
        assertTrue(i.getBooleanExtra(LabProtocol.EXTRA_RAMP, false));
        assertEquals(Arrays.asList((String) null), r.errs);
    }

    @Test
    public void stopSendsUStopWhenConnectedElseServiceIntent() {
        client.connect(app);
        idle();
        client.stop();
        idle();
        assertNotNull(last(LabProtocol.U_STOP));
        Intent stray;
        while ((stray = shadowOf(app).getNextStartedService()) != null) {
            assertFalse("已连接时不该走 startService 的 STOP", LabProtocol.ACTION_STOP.equals(stray.getAction()));
        }

        // 未连接：用一个没有假服务可绑的 Context 不方便，所以直接断开再 stop
        client.disconnect();
        client.stop();
        Intent i = shadowOf(app).getNextStartedService();
        assertNotNull(i);
        assertEquals(LabProtocol.ACTION_STOP, i.getAction());
        assertNull(i.getExtras());
    }

    @Test
    public void watchIsPassiveAndConnectUpgradesIt() {
        client.watch(app);
        idle();
        assertNotNull("旁观连上也要登记，才收得到状态", last(LabProtocol.U_REGISTER));
        got.clear();
        client.watch(app);   // 幂等
        idle();
        assertTrue(got.isEmpty());
        client.connect(app);   // 旁观 -> 正式：先注销再重新登记
        idle();
        assertNotNull(last(LabProtocol.U_UNREGISTER));
        assertNotNull(last(LabProtocol.U_REGISTER));
        got.clear();
        client.watch(app);   // 已经是正式连接：不动
        idle();
        assertTrue(got.isEmpty());
        client.disconnect();
    }

    @Test
    public void singletonDoesNotConnectOnItsOwn() {
        LabControl c = LabClient.get(app);
        idle();
        assertNotNull(c);
        assertNull("取单例不该拉起 :lab", last(LabProtocol.U_REGISTER));
    }

    @Test
    public void listenersCanBeRemovedAndSingletonIsStable() throws Exception {
        client.connect(app);
        idle();
        final AtomicInteger n = new AtomicInteger();
        LabControl.Listener l = new LabControl.Listener() {
            @Override public void onState(SessionInfo s) { n.incrementAndGet(); }
        };
        client.addListener(l);
        client.addListener(l);
        Got reg = last(LabProtocol.U_REGISTER);
        replyTo(reg, LabProtocol.L_STATE, LabWire.sessionInfo(SessionInfo.off()));
        assertEquals("同一个监听器只登记一次", 1, n.get());
        client.removeListener(l);
        replyTo(reg, LabProtocol.L_STATE, LabWire.sessionInfo(SessionInfo.off()));
        assertEquals(1, n.get());
        assertSame(LabClient.get(app), LabClient.get(app));
    }
}
