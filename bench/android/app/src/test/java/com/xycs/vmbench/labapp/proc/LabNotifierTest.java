package com.xycs.vmbench.labapp.proc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import com.xycs.vmbench.labapp.LabProtocol;
import com.xycs.vmbench.labapp.SessionInfo;
import java.util.Arrays;
import java.util.LinkedHashSet;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowPendingIntent;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {35})
public class LabNotifierTest {
    Context app;
    NotificationManager nm;
    LabNotifier notifier;

    @Before
    public void setUp() {
        app = RuntimeEnvironment.getApplication();
        nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
        LabNotifier.ensureChannels(app);
        notifier = new LabNotifier(app);
    }

    private static SessionInfo on(String... tiers) {
        SessionInfo.Builder b = new SessionInfo.Builder();
        b.phase = SessionInfo.Phase.ON;
        b.sessionId = "s-000001";
        b.tiers = new LinkedHashSet<String>(Arrays.asList(tiers));
        b.remainingMs = 47 * 60_000L - 1000;
        b.handled = 6;
        b.currentAction = "gpu.g0c";
        b.engineLinked = true;
        return b.build();
    }

    @Test
    public void channelsHaveTheRightImportance() {
        NotificationChannel s = nm.getNotificationChannel(LabProtocol.CH_SESSION);
        assertEquals(NotificationManager.IMPORTANCE_LOW, s.getImportance());
        assertFalse(s.canShowBadge());
        assertNull(s.getSound());
        NotificationChannel e = nm.getNotificationChannel(LabProtocol.CH_ENDED);
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, e.getImportance());
    }

    @Test
    public void sessionNotificationIsOngoingWithAnImmutableStopButton() {
        Notification n = notifier.buildSession(on("T0", "T1"));
        assertTrue((n.flags & Notification.FLAG_ONGOING_EVENT) != 0);
        assertEquals(LabProtocol.CH_SESSION, n.getChannelId());
        assertEquals("远程测试已开启", n.extras.getCharSequence(Notification.EXTRA_TITLE).toString());
        assertEquals("剩余 47 分钟 · 已执行 6 条 · 正在执行 gpu.g0c", n.extras.getCharSequence(Notification.EXTRA_TEXT).toString());
        assertEquals(1, n.actions.length);
        assertEquals("关闭", n.actions[0].title.toString());
        PendingIntent pi = n.actions[0].actionIntent;
        ShadowPendingIntent sp = shadowOf(pi);
        assertTrue(sp.isServiceIntent());
        Intent i = sp.getSavedIntent();
        assertEquals(LabService.class.getName(), i.getComponent().getClassName());
        assertEquals(LabProtocol.ACTION_STOP, i.getAction());
        assertNull("按钮 Intent 不带任何额外参数", i.getExtras());
        assertTrue((sp.getFlags() & PendingIntent.FLAG_IMMUTABLE) != 0);
        assertEquals(0, sp.getFlags() & PendingIntent.FLAG_MUTABLE);
    }

    @Test
    @Config(qualifiers = "+en")
    public void englishOnPhonesInOtherLanguages() {
        Notification n = notifier.buildSession(on("T0", "TR"));
        String t = n.extras.getCharSequence(Notification.EXTRA_TITLE) + "|" + n.extras.getCharSequence(Notification.EXTRA_TEXT) + "|" + n.actions[0].title;
        assertFalse(t, t.matches("(?s).*[\\u4e00-\\u9fff].*"));
        for (String id : Arrays.asList(LabProtocol.CH_SESSION, LabProtocol.CH_ENDED)) {
            String name = nm.getNotificationChannel(id).getName().toString();
            assertFalse(name, name.matches("(?s).*[\\u4e00-\\u9fff].*"));
        }
    }

    @Test
    public void rootTierAddsRedWarning() {
        Notification n = notifier.buildSession(on("T0", "TR"));
        CharSequence t = n.extras.getCharSequence(Notification.EXTRA_TEXT);
        assertTrue(t.toString().endsWith("root 只读（最长 15 分钟）"));
        assertTrue(t instanceof Spanned);
        ForegroundColorSpan[] spans = ((Spanned) t).getSpans(0, t.length(), ForegroundColorSpan.class);
        assertEquals(1, spans.length);
        assertEquals(Color.RED, spans[0].getForegroundColor());
        Notification plain = notifier.buildSession(on("T0", "T1"));
        assertFalse(plain.extras.getCharSequence(Notification.EXTRA_TEXT) instanceof Spanned);
    }

    @Test
    public void startingAndEndingTexts() {
        SessionInfo.Builder b = new SessionInfo.Builder();
        b.phase = SessionInfo.Phase.STARTING;
        assertEquals("正在检查并连接", LabNotifier.body(b.build()).toString());
        b.phase = SessionInfo.Phase.ENDING;
        assertEquals("正在关闭", LabNotifier.body(b.build()).toString());
        SessionInfo.Builder o = new SessionInfo.Builder();
        o.phase = SessionInfo.Phase.ON;
        o.remainingMs = 59_000;
        assertTrue(LabNotifier.body(o.build()).toString().contains("剩余 1 分钟"));
        assertTrue(LabNotifier.body(o.build()).toString().contains("引擎未连接"));
    }

    @Test
    public void endedNotificationIsDismissibleWithReason() {
        Notification n = notifier.buildEnded("expired", "");
        assertEquals(0, n.flags & Notification.FLAG_ONGOING_EVENT);
        assertTrue((n.flags & Notification.FLAG_AUTO_CANCEL) != 0);
        assertEquals(LabProtocol.CH_ENDED, n.getChannelId());
        assertEquals("远程测试已结束", n.extras.getCharSequence(Notification.EXTRA_TITLE).toString());
        assertEquals("已到时间，自动关闭", n.extras.getCharSequence(Notification.EXTRA_TEXT).toString());
        Notification d = notifier.buildEnded("fgs_failed", "ForegroundServiceStartNotAllowedException");
        assertTrue(d.extras.getCharSequence(Notification.EXTRA_TEXT).toString().contains("ForegroundServiceStartNotAllowedException"));
    }

    @Test
    public void updateReusesTheSameIdAndIsThrottled() {
        SessionInfo s = on("T0");
        notifier.update(s, false, 1_000);
        assertEquals(1, shadowOf(nm).size());
        assertNotNull(shadowOf(nm).getNotification(LabProtocol.NOTIF_SESSION));
        Notification first = shadowOf(nm).getNotification(LabProtocol.NOTIF_SESSION);
        SessionInfo.Builder b = new SessionInfo.Builder();
        b.phase = SessionInfo.Phase.ON;
        b.tiers = s.tiers;
        b.handled = 9;
        b.remainingMs = 10 * 60_000L;
        notifier.update(b.build(), false, 10_000);   // 限速：不重发
        assertEquals(first.extras.getCharSequence(Notification.EXTRA_TEXT).toString(),
                shadowOf(nm).getNotification(LabProtocol.NOTIF_SESSION).extras.getCharSequence(Notification.EXTRA_TEXT).toString());
        notifier.update(b.build(), false, 1_000 + LabNotifier.REPOST_MS);   // 30 秒到了：重发
        assertTrue(shadowOf(nm).getNotification(LabProtocol.NOTIF_SESSION).extras.getCharSequence(Notification.EXTRA_TEXT).toString().contains("已执行 9 条"));
        assertEquals(1, shadowOf(nm).size());
    }

    @Test
    public void phaseChangeAndForceBypassTheThrottle() {
        notifier.update(on("T0"), false, 1_000);
        SessionInfo.Builder b = new SessionInfo.Builder();
        b.phase = SessionInfo.Phase.ENDING;
        notifier.update(b.build(), false, 1_500);
        assertEquals("正在关闭", shadowOf(nm).getNotification(LabProtocol.NOTIF_SESSION).extras.getCharSequence(Notification.EXTRA_TEXT).toString());
        b.phase = SessionInfo.Phase.ON;
        b.handled = 3;
        notifier.update(b.build(), true, 1_600);
        assertTrue(shadowOf(nm).getNotification(LabProtocol.NOTIF_SESSION).extras.getCharSequence(Notification.EXTRA_TEXT).toString().contains("已执行 3 条"));
    }

    @Test
    public void postEndedUsesItsOwnId() {
        notifier.postEnded("user_off", "");
        assertNotNull(shadowOf(nm).getNotification(LabProtocol.NOTIF_ENDED));
        assertNull(shadowOf(nm).getNotification(LabProtocol.NOTIF_SESSION));
    }
}
