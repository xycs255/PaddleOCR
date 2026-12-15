package com.xycs.vmbench.lab;

/** 引擎进程在动作执行中死了（连接断开 / 进程被杀）。Executor 据此写 engine_died 并继续处理队列里的下一条。 */
public final class EngineDiedException extends Exception {
    private static final long serialVersionUID = 1L;

    public EngineDiedException(String why) {
        super(why);
    }
}
