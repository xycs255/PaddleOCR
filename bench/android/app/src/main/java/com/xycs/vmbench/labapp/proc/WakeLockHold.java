package com.xycs.vmbench.labapp.proc;

import android.content.Context;
import android.os.PowerManager;
import com.xycs.vmbench.lab.LabHold;

/** 核心 Executor 的「有活在干」持有器：忙的时候持有一把带超时的 PARTIAL_WAKE_LOCK（超时是兜底，正常由 release 释放）。 */
public final class WakeLockHold implements LabHold {
    private final PowerManager.WakeLock lock;
    private final long timeoutMs;
    private boolean held;

    public WakeLockHold(Context app, String tag, long timeoutMs) {
        PowerManager pm = (PowerManager) app.getApplicationContext().getSystemService(Context.POWER_SERVICE);
        this.lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, tag);
        this.lock.setReferenceCounted(false);
        this.timeoutMs = timeoutMs;
    }

    @Override
    public synchronized void acquire() {
        if (held) return;
        held = true;
        try {
            lock.acquire(timeoutMs);
        } catch (RuntimeException e) {
            held = false;
        }
    }

    @Override
    public synchronized void release() {
        if (!held) return;
        held = false;
        try {
            if (lock.isHeld()) lock.release();
        } catch (RuntimeException e) {
            // 已经超时释放了
        }
    }
}
