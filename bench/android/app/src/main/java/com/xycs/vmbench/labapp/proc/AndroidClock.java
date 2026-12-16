package com.xycs.vmbench.labapp.proc;

import android.os.SystemClock;
import com.xycs.vmbench.lab.LabClock;

/** 真机时钟：会话计时用 elapsedRealtime（改手机时间延不了会话，深度休眠也照走）。 */
public final class AndroidClock implements LabClock {
    @Override
    public long wallSec() {
        return System.currentTimeMillis() / 1000L;
    }

    @Override
    public long elapsedMs() {
        return SystemClock.elapsedRealtime();
    }
}
