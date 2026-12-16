package com.xycs.vmbench.labapp.proc;

import android.util.Log;
import com.xycs.vmbench.lab.LabLog;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * 核心日志的落点：内存环形缓冲（200 行）+ logcat。整个 labapp 里只有这个类写系统日志。
 * 核心保证不把令牌、请求头、响应正文交给 LabLog；这里再清一遍控制字符、限长。
 */
public final class LabLogSink implements LabLog {
    public static final int MAX_LINES = 200, MAX_LINE = 200;
    private static final String TAG = "VmLab";

    private final boolean toLogcat;
    private final ArrayDeque<String> ring = new ArrayDeque<String>();

    public LabLogSink() {
        this(true);
    }

    public LabLogSink(boolean toLogcat) {
        this.toLogcat = toLogcat;
    }

    @Override
    public void log(String line) {
        String s = clean(line);
        synchronized (ring) {
            ring.addLast(s);
            while (ring.size() > MAX_LINES) ring.removeFirst();
        }
        if (toLogcat) {
            try {
                Log.i(TAG, s);
            } catch (RuntimeException e) {
                // 没有 logcat（单元测试）：忽略
            }
        }
    }

    static String clean(String line) {
        if (line == null) return "";
        StringBuilder b = new StringBuilder(Math.min(line.length(), MAX_LINE));
        for (int i = 0; i < line.length() && b.length() < MAX_LINE; i++) {
            char c = line.charAt(i);
            b.append(c < 0x20 || c == 0x7f ? '?' : c);
        }
        return b.toString();
    }

    public List<String> lines() {
        synchronized (ring) {
            return new ArrayList<String>(ring);
        }
    }
}
