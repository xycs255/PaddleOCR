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
import com.xycs.vmbench.R;
import com.xycs.vmbench.Say;
import com.xycs.vmbench.Words;
import com.xycs.vmbench.lab.ActionRegistry;
import com.xycs.vmbench.labapp.LabProtocol;
import com.xycs.vmbench.labapp.SessionInfo;

/**
 * 通知：会话开着时一条常驻通知（带「关闭」按钮），结束后一条普通通知写原因。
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
        Words.init(this.app);  // :lab 进程里没有 VmStore
    }

    public static void ensureChannels(Context c) {
        if (Build.VERSION.SDK_INT < 26) return;
        Words.init(c);
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm == null) return;
        NotificationChannel s = new NotificationChannel(LabProtocol.CH_SESSION, Words.get(R.string.engine_ch_lab), NotificationManager.IMPORTANCE_LOW);
        s.setShowBadge(false);
        s.setSound(null, null);
        s.enableVibration(false);
        nm.createNotificationChannel(s);
        NotificationChannel e = new NotificationChannel(LabProtocol.CH_ENDED, Words.get(R.string.engine_ch_lab_ended), NotificationManager.IMPORTANCE_DEFAULT);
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

    /** 正文：「剩余 47 分钟 · 已执行 6 条 · 正在执行 gpu.g0c」；含 root 档时追加红字提醒。 */
    static CharSequence body(SessionInfo s) {
        StringBuilder b = new StringBuilder();
        if (s.phase == SessionInfo.Phase.STARTING) {
            b.append(Words.get(R.string.engine_lab_checking));
        } else if (s.phase == SessionInfo.Phase.ENDING) {
            b.append(Words.get(R.string.engine_lab_closing));
        } else {
            long min = (s.remainingMs + 59_999) / 60_000;
            b.append(Words.get(R.string.engine_lab_left, String.valueOf(min), String.valueOf(s.handled)));
            if (!s.currentAction.isEmpty()) b.append(" · ").append(Words.get(R.string.engine_lab_running, s.currentAction));
            if (!s.engineLinked) b.append(" · ").append(Words.get(R.string.engine_lab_no_engine));
        }
        boolean root = s.tiers.contains(ActionRegistry.TR);
        if (!root) return b.toString();
        String warn = Words.get(R.string.engine_lab_root);
        SpannableString sp = new SpannableString(b + "\n" + warn);
        int from = b.length() + 1;
        sp.setSpan(new ForegroundColorSpan(Color.RED), from, from + warn.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return sp;
    }

    public Notification buildSession(SessionInfo s) {
        Notification.Builder b = builder(LabProtocol.CH_SESSION)
                .setSmallIcon(R.drawable.ic_stat_vm)
                .setContentTitle(Words.get(R.string.engine_lab_on))
                .setContentText(body(s))
                .setOngoing(true)
                .setVisibility(Notification.VISIBILITY_PRIVATE)   // 锁屏上不显示正文（动作名等）
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, Words.get(R.string.engine_lab_off), stopIntent());
        if (Build.VERSION.SDK_INT >= 21) b.setCategory(Notification.CATEGORY_SERVICE);
        PendingIntent open = openApp();
        if (open != null) b.setContentIntent(open);
        if (s.tiers.contains(ActionRegistry.TR)) b.setStyle(new Notification.BigTextStyle().bigText(body(s)));
        return b.build();
    }

    public Notification buildEnded(String code, String detail) {
        String text = Say.of(EndText.of(code));
        if (detail != null && !detail.isEmpty()) text += Words.zh() ? "（" + detail + "）" : " (" + detail + ")";
        Notification.Builder b = builder(LabProtocol.CH_ENDED)
                .setSmallIcon(R.drawable.ic_stat_vm)
                .setContentTitle(Words.get(R.string.engine_ch_lab_ended))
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
