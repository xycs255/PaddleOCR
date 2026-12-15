package com.xycs.vmbench.lab;

/**
 * 「有活在干」的持有器：真机上包一层 PARTIAL_WAKE_LOCK，纯 Java 这边只认接口。
 * Executor 在空闲 -> 忙碌时 acquire，回到空闲或关闭时 release；两者次数必须一一对应（测试断言）。
 */
public interface LabHold {
    void acquire();

    void release();

    LabHold NONE = new LabHold() {
        @Override
        public void acquire() {}

        @Override
        public void release() {}
    };
}
