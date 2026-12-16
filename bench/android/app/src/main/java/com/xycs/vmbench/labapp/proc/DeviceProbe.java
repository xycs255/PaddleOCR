package com.xycs.vmbench.labapp.proc;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.PowerManager;
import com.xycs.vmbench.lab.EngineLink;

/**
 * :lab 进程里读设备电量 / 温度 / 热状态 / 亮屏（纯本地、不阻塞、读不到就给保守值）。
 * 同时是 {@link SafetyMonitor.Source}。不读任何标识类信息。
 */
public final class DeviceProbe implements SafetyMonitor.Source {
    private final Context app;

    public DeviceProbe(Context app) {
        this.app = app.getApplicationContext();
    }

    private Intent battery() {
        try {
            return app.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        } catch (RuntimeException e) {
            return null;
        }
    }

    @Override
    public int batteryPct() {
        Intent b = battery();
        if (b == null) return -1;
        int level = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1), scale = b.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
        if (level < 0 || scale <= 0) return -1;
        return Math.max(0, Math.min(100, level * 100 / scale));
    }

    @Override
    public boolean charging() {
        Intent b = battery();
        if (b == null) return false;
        int s = b.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
        return s == BatteryManager.BATTERY_STATUS_CHARGING || s == BatteryManager.BATTERY_STATUS_FULL
                || b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0;
    }

    @Override
    public int thermalStatus() {
        if (Build.VERSION.SDK_INT < 29) return 0;
        try {
            PowerManager pm = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
            return pm == null ? 0 : pm.getCurrentThermalStatus();
        } catch (RuntimeException e) {
            return 0;
        }
    }

    public boolean interactive() {
        try {
            PowerManager pm = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isInteractive();
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** 通知权限（Android 13+）、总开关、会话通知渠道都没被屏蔽。拿不到状态一律当作「没开」。 */
    @Override
    public boolean notificationsOk() {
        try {
            if (Build.VERSION.SDK_INT >= 33
                    && app.checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) return false;
            NotificationManager nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null || !nm.areNotificationsEnabled()) return false;
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = nm.getNotificationChannel(com.xycs.vmbench.labapp.LabProtocol.CH_SESSION);
                if (ch != null && ch.getImportance() == NotificationManager.IMPORTANCE_NONE) return false;
            }
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** 进结果 device 字段的摘要；温度取电池温度（0.1 摄氏度）。 */
    public EngineLink.Device read() {
        Intent b = battery();
        int temp = b == null ? 0 : b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0);
        return new EngineLink.Device(batteryPct(), temp, thermalStatus(), interactive() ? "on" : "off");
    }
}
