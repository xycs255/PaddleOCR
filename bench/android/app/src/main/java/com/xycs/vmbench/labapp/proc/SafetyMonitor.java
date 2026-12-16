package com.xycs.vmbench.labapp.proc;

import com.xycs.vmbench.lab.LabClock;
import com.xycs.vmbench.lab.LabSession;

/**
 * 安全监控（纯函数 + 注入读数）：由 WakeableSleeper 每个切片调用一次。
 * 电量 < 20% 且没在充电 -> LOW_BATTERY；热状态 >= SEVERE -> THERMAL；通知被关（每 30 秒查一次）-> ERROR + notif_off。
 * 返回要结束会话的原因（null 表示一切正常）；真正的结束走 SessionController.requestEnd。
 */
public final class SafetyMonitor {
    /** PowerManager.THERMAL_STATUS_*：MODERATE=2，SEVERE=3。 */
    public static final int THERMAL_MODERATE = 2, THERMAL_SEVERE = 3;
    public static final int LOW_BATTERY_PCT = 20;
    public static final long NOTIF_CHECK_MS = 30000;

    public interface Source {
        /** 0-100；读不到返回 -1（不据此结束）。 */
        int batteryPct();

        boolean charging();

        /** PowerManager 热状态，读不到返回 0。 */
        int thermalStatus();

        /** 通知权限 + 总开关 + 渠道都没被屏蔽。 */
        boolean notificationsOk();
    }

    public static final class Verdict {
        public final LabSession.EndReason reason;
        public final String lastError;

        Verdict(LabSession.EndReason reason, String lastError) {
            this.reason = reason;
            this.lastError = lastError;
        }
    }

    private final Source src;
    private final LabClock clock;
    private long lastNotifCheckMs = Long.MIN_VALUE / 2;

    public SafetyMonitor(Source src, LabClock clock) {
        this.src = src;
        this.clock = clock;
    }

    public static boolean lowBattery(int pct, boolean charging) {
        return pct >= 0 && pct < LOW_BATTERY_PCT && !charging;
    }

    public static boolean thermalSevere(int status) {
        return status >= THERMAL_SEVERE;
    }

    public static boolean thermalModerate(int status) {
        return status >= THERMAL_MODERATE;
    }

    /** 重型（T2）动作的守卫：热状态 >= MODERATE 就不跑。 */
    public static boolean blocksHeavy(int thermalStatus) {
        return thermalModerate(thermalStatus);
    }

    public Verdict check() {
        if (lowBattery(src.batteryPct(), src.charging())) return new Verdict(LabSession.EndReason.LOW_BATTERY, "low_battery");
        if (thermalSevere(src.thermalStatus())) return new Verdict(LabSession.EndReason.THERMAL, "thermal");
        long now = clock.elapsedMs();
        if (now - lastNotifCheckMs >= NOTIF_CHECK_MS) {
            lastNotifCheckMs = now;
            if (!src.notificationsOk()) return new Verdict(LabSession.EndReason.ERROR, "notif_off");
        }
        return null;
    }
}
