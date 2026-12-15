package com.xycs.vmbench.lab;

/**
 * 可注入的时钟。wallSec 是墙钟秒（用来和命令里的 created/expires 比较），
 * elapsedMs 是单调时钟毫秒（真机上用 SystemClock.elapsedRealtime，改手机时间延不了会话）。
 */
public interface LabClock {
    long wallSec();

    long elapsedMs();

    /**
     * 仅供 JVM 里的测试/工具用。System.nanoTime 在 Android 设备深度休眠时不走，会让会话比 60 分钟活得久；
     * 真机上的 LabService 必须注入基于 SystemClock.elapsedRealtime 的实现，不要用这个默认值。
     */
    LabClock SYSTEM = new LabClock() {
        @Override
        public long wallSec() {
            return System.currentTimeMillis() / 1000L;
        }

        @Override
        public long elapsedMs() {
            return System.nanoTime() / 1000000L;
        }
    };
}
