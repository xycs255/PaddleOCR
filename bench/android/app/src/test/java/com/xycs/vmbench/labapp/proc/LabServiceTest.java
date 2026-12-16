package com.xycs.vmbench.labapp.proc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Notification;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import com.xycs.vmbench.labapp.LabProtocol;
import com.xycs.vmbench.labapp.LabWire;
import com.xycs.vmbench.labapp.SessionInfo;
import java.util.ArrayList;
import java.util.List;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;

/**
 * 只测外壳接线：没有 token / 密钥时开会话一定在预检失败，所以这里不会真的联网或起会话循环。
 * 前台服务在 Android 17 真机上的行为、通知权限与 Keystore 都不是 Robolectric 能代替的。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {35})
public class LabServiceTest {
    ServiceController<LabService> sc;
    LabService svc;

    @Before
    public void setUp() {
        LabService.testKeyProvider = new TestSupport.SoftKeyProvider();
        sc = Robolectric.buildService(LabService.class);
        svc = sc.create().get();
    }

    @After
    public void tearDown() {
        LabService.testKeyProvider = null;
        try {
            sc.destroy();
        } catch (RuntimeException e) {
            // 已销毁
        }
    }

    private Intent start() {
        return new Intent(RuntimeEnvironment.getApplication(), LabService.class).setAction(LabProtocol.ACTION_START)
                .putExtra(LabProtocol.EXTRA_MINUTES, 15).putExtra(LabProtocol.EXTRA_TIERS, new String[] {"T0"}).putExtra(LabProtocol.EXTRA_RAMP, false);
    }

    private static void pump(long ms) throws Exception {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) {
            shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(20);
        }
    }

    @Test
    public void fgsTimeoutWhileIdleJustStopsTheService() {
        svc.onTimeout(1, 0);
        assertTrue(shadowOf(svc).isStoppedBySelf());
    }

    @Test
    public void startActionPromotesToForegroundFirstThenFailsPrecheckCleanly() throws Exception {
        sc.destroy();
        sc = Robolectric.buildService(LabService.class, start());
        svc = sc.create().startCommand(0, 1).get();
        Notification fg = shadowOf(svc).getLastForegroundNotification();
        assertNotNull("START 必须先 startForeground", fg);
        assertEquals(LabProtocol.CH_SESSION, fg.getChannelId());
        pump(1500);
        NotificationManager nm = (NotificationManager) svc.getSystemService(Context.NOTIFICATION_SERVICE);
        Notification ended = shadowOf(nm).getNotification(LabProtocol.NOTIF_ENDED);
        assertNotNull("预检失败要给一条结束通知", ended);
        assertEquals(LabProtocol.CH_ENDED, ended.getChannelId());
        assertTrue(shadowOf(svc).isStoppedBySelf());
    }

    @Test
    public void nullIntentAndUnknownActionDoNothingAndStop() {
        sc.startCommand(0, 1);
        assertTrue(shadowOf(svc).isStoppedBySelf());
        assertNull(shadowOf(svc).getLastForegroundNotification());
    }

    @Test
    public void stopActionWithoutSessionJustStops() {
        sc = Robolectric.buildService(LabService.class, new Intent(RuntimeEnvironment.getApplication(), LabService.class).setAction(LabProtocol.ACTION_STOP));
        svc = sc.create().get();
        sc.startCommand(0, 1);
        assertTrue(shadowOf(svc).isStoppedBySelf());
        assertNull(shadowOf(svc).getLastForegroundNotification());
    }

    @Test
    public void startCommandIsNotSticky() {
        int r = svc.onStartCommand(null, 0, 1);
        assertEquals(android.app.Service.START_NOT_STICKY, r);
    }

    @Test
    public void registerGetsAStatePushAndRepliesToMiscRequests() throws Exception {
        IBinder b = svc.onBind(new Intent());
        assertNotNull(b);
        final List<Message> in = new ArrayList<Message>();
        Messenger me = new Messenger(new Handler(Looper.getMainLooper()) {
            @Override
            public void handleMessage(Message m) {
                Message c = Message.obtain(m);
                in.add(c);
            }
        });
        Messenger svcM = new Messenger(b);
        Message reg = Message.obtain(null, LabProtocol.U_REGISTER);
        reg.replyTo = me;
        svcM.send(reg);
        Message hist = Message.obtain(null, LabProtocol.U_HISTORY);
        Bundle hb = new Bundle();
        hb.putInt(LabProtocol.K_REQ, 7);
        hist.setData(hb);
        hist.replyTo = me;
        svcM.send(hist);
        pump(1500);
        Message state = null, rep = null;
        for (Message m : in) {
            if (m.what == LabProtocol.L_STATE) state = m;
            if (m.what == LabProtocol.L_REPLY) rep = m;
        }
        assertNotNull(state);
        SessionInfo s = LabWire.sessionInfo(state.getData());
        assertEquals(SessionInfo.Phase.OFF, s.phase);
        assertFalse(s.tokenSet);
        assertFalse(s.keySet);
        assertNotNull(rep);
        assertEquals(7, rep.getData().getInt(LabProtocol.K_REQ));
        assertNull(rep.getData().getString(LabProtocol.K_ERR));
    }
}
