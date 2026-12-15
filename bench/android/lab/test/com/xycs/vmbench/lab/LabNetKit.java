package com.xycs.vmbench.lab;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** 通道 / 端到端测试的公用小件（文件名不匹配 Lab*Test，不会被当成测试运行）。令牌和密钥都是编出来的测试常量。 */
final class LabNetKit {
    /** 手机令牌金丝雀：任何日志、异常、结果、仓库内容里都不许出现。 */
    static final String PHONE_TOKEN = "github_pat_TESTCANARY0phone1A2b3C4d5E6f7G8";
    static final String ASSISTANT_TOKEN = "github_pat_TESTCANARY0assistant9Z8y7X6w";
    static final String OWNER = "lab-owner", REPO = "vmlab-channel";

    private LabNetKit() {}

    /** 记日志的假 LabLog。 */
    static final class MemLog implements LabLog {
        final List<String> lines = new CopyOnWriteArrayList<String>();

        @Override
        public void log(String line) {
            lines.add(line);
        }
    }

    /** 虚拟时间：sleep 只推进时间不真等，记录每次睡了多久。 */
    static final class VSleeper implements LabSleeper {
        private long now = 1000000;
        final List<Long> sleeps = new CopyOnWriteArrayList<Long>();

        @Override
        public synchronized void sleep(long ms) {
            sleeps.add(Long.valueOf(ms));
            if (ms > 0) now += ms;
        }

        @Override
        public synchronized long nowMs() {
            return now;
        }

        synchronized void advance(long ms) {
            now += ms;
        }
    }

    /** 计数的 LabHold。 */
    static final class CountingHold implements LabHold {
        volatile int acquired, released;

        @Override
        public synchronized void acquire() {
            acquired++;
        }

        @Override
        public synchronized void release() {
            released++;
        }
    }

    static int threadsNamed(String prefix) {
        int n = 0;
        for (Thread t : Thread.getAllStackTraces().keySet()) if (t.isAlive() && t.getName().startsWith(prefix)) n++;
        return n;
    }

    static boolean contains(Iterable<String> lines, String needle) {
        for (String s : lines) if (s.contains(needle)) return true;
        return false;
    }
}
