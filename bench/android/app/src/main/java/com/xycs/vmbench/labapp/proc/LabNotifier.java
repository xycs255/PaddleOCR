package com.xycs.vmbench.labapp.proc;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.os.Build;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import com.xycs.vmbench.lab.ActionRegistry;
import com.xycs.vmbench.labapp.LabProtocol;
import com.xycs.vmbench.labapp.SessionInfo;

/**
 * 通知：会话开着时一条常驻通知（带「立即关闭」按钮），结束后一条普通通知写原因。
 * 按钮的 PendingIntent 是显式组件、FLAG_IMMUTABLE、没有任何额外参数；通知每 30 秒重发一次同一个 id
 * （用户划掉前台服务通知后服务仍在跑，重发能让它回来）。
 */
public final class LabNotifier {
    public static final long REPOST_MS = 30_000;
    static final int REQ_STOP = 7101, REQ_OPEN = 7102;

    private final Context app;
    private long lastPostMs = Long.MIN_VALUE / 2;
    private SessionInfo.Phase lastPhase;

    public LabNotifier(Context app) {
        this.app = app.getApplicationContext();
    }

    public static void ensureChannels(Context c) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm == null) return;
        NotificationChannel s = new NotificationChannel(LabProtocol.CH_SESSION, "远程测试进行中", NotificationManager.IMPORTANCE_LOW);
        s.setShowBadge(false);
        s.setSound(null, null);
        s.enableVibration(false);
        nm.createNotificationChannel(s);
        NotificationChannel e = new NotificationChannel(LabProtocol.CH_ENDED, "远程测试已结束", NotificationManager.IMPORTANCE_DEFAULT);
        e.setShowBadge(false);
        nm.createNotificationChannel(e);
    }

    private Notification.Builder builder(String channel) {
        return Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(app, channel) : new Notification.Builder(app);
    }

    private PendingIntent openApp() {
        Intent i = app.getPackageManager().getLaunchIntentForPackage(app.getPackageName());
        if (i == null) return null;
        return PendingIntent.getActivity(app, REQ_OPEN, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    PendingIntent stopIntent() {
        Intent i = new Intent(app, LabService.class).setAction(LabProtocol.ACTION_STOP);
        return PendingIntent.getService(app, REQ_STOP, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    /** 正文：「剩余 47 分钟 · 已执行 6 条 · 正在跑 gpu.g0c」；含 root 档时追加红字提醒。 */
    static CharSequence body(SessionInfo s) {
        StringBuilder b = new StringBuilder();
        if (s.phase == SessionInfo.Phase.STARTING) {
            b.append("正在检查并连接…");
        } else if (s.phase == SessionInfo.Phase.ENDING) {
            b.append("正在关闭…");
        } else {
            long min = (s.remainingMs + 59_999) / 60_000;
            b.append("剩余 ").append(min).append(" 分钟 · 已执行 ").append(s.handled).append(" 条");
            if (!s.currentAction.isEmpty()) b.append(" · 正在跑 ").append(s.currentAction);
            if (!s.engineLinked) b.append(" · 引擎未连上");
        }
        boolean root = s.tiers.contains(ActionRegistry.TR);
        if (!root) return b.toString();
        String warn = "root 只读（最长 15 分钟）";
        SpannableString sp = new SpannableString(b + "\n" + warn);
        int from = b.length() + 1;
        sp.setSpan(new ForegroundColorSpan(Color.RED), from, from + warn.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return sp;
    }

    public Notification buildSession(SessionInfo s) {
        Notification.Builder b = builder(LabProtocol.CH_SESSION)
                .setSmallIcon(com.xycs.vmbench.R.drawable.ic_stat_vm)
                .setContentTitle("远程测试已开启")
                .setContentText(body(s))
                .setOngoing(true)
                .setVisibility(Notification.VISIBILITY_PRIVATE)   // 锁屏上不显示正文（动作名等）
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "立即关闭", stopIntent());
        if (Build.VERSION.SDK_INT >= 21) b.setCategory(Notification.CATEGORY_SERVICE);
        PendingIntent open = openApp();
        if (open != null) b.setContentIntent(open);
        if (s.tiers.contains(ActionRegistry.TR)) b.setStyle(new Notification.BigTextStyle().bigText(body(s)));
        return b.build();
    }

    public Notification buildEnded(String code, String detail) {
        String text = EndText.of(code) + (detail == null || detail.isEmpty() ? "" : "（" + detail + "）");
        Notification.Builder b = builder(LabProtocol.CH_ENDED)
                .setSmallIcon(com.xycs.vmbench.R.drawable.ic_stat_vm)
                .setContentTitle("远程测试已结束")
                .setContentText(text)
                .setOngoing(false)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setAutoCancel(true);
        PendingIntent open = openApp();
        if (open != null) b.setContentIntent(open);
        return b.build();
    }

    /** 会话中重发常驻通知（限速 30 秒；force 立即发）。 */
    public void update(SessionInfo s, boolean force, long nowMs) {
        boolean changed = s.phase != lastPhase;
        if (!force && !changed && nowMs - lastPostMs < REPOST_MS) return;
        lastPostMs = nowMs;
        lastPhase = s.phase;
        try {
            NotificationManager nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(LabProtocol.NOTIF_SESSION, buildSession(s));
        } catch (RuntimeException e) {
            // 通知出错不影响会话（通知被关由安全监控处理）
        }
    }

    public void postEnded(String code, String detail) {
        try {
            NotificationManager nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(LabProtocol.NOTIF_ENDED, buildEnded(code, detail));
        } catch (RuntimeException e) {
            // 同上
        }
    }
}
