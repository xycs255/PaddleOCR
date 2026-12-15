package com.xycs.vmbench.lab;

/** 可注入的睡眠与单调时间（毫秒）。通道的写间隔、退避都走它，测试里换成虚拟时间，不用真等。 */
public interface LabSleeper {
    void sleep(long ms) throws InterruptedException;

    long nowMs();

    LabSleeper SYSTEM = new LabSleeper() {
        @Override
        public void sleep(long ms) throws InterruptedException {
            if (ms > 0) Thread.sleep(ms);
        }

        @Override
        public long nowMs() {
            return System.nanoTime() / 1000000L;
        }
    };
}
